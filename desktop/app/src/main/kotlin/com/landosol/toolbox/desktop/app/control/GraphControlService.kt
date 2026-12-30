package com.landosol.toolbox.desktop.app.control

import com.landosol.toolbox.account.*
import com.landosol.toolbox.desktop.app.DesktopAppGraph
import com.landosol.toolbox.desktop.app.UserLogLine
import com.landosol.toolbox.desktop.app.UserLogKind
import com.landosol.toolbox.desktop.app.adapters.storage.DesktopGoal
import com.landosol.toolbox.desktop.app.adapters.storage.DesktopPreferences
import com.landosol.toolbox.desktop.app.strategy.BattleModelHealth
import com.landosol.toolbox.desktop.app.ui.DesktopTask
import com.landosol.toolbox.desktop.device.*
import com.landosol.toolbox.desktop.platform.*
import com.landosol.toolbox.desktop.shared.AtomicFiles
import com.landosol.toolbox.desktop.shared.CaptchaSession
import com.landosol.toolbox.labyrinth.*
import com.landosol.toolbox.labyrinth.batch.*
import com.landosol.toolbox.protocol.bilibili.GameServer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.awt.Desktop
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Owns one existing graph in its worker JVM. This class performs no transport or tab routing. */
class GraphControlService(
    private val graph: DesktopAppGraph,
    private val profileId: String,
    private val profileName: String,
    private val leases: UserResourceLeases = UserResourceLeases(),
    private val accountAdmissionDirectory: Path = UserRuntimeDirectory.resolve(),
) : WorkerDomain {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val commands = Mutex()
    private val shutdownLock = Mutex()
    private val epoch = AtomicLong()
    private val revoked = AtomicBoolean()
    private val closing = AtomicBoolean()
    private val stopping = AtomicBoolean()
    private val admission = Any()
    private var commandActive = false
    private var activeCommand: Deferred<JsonObject>? = null
    private var accountLease: ResourceLease? = null
    private var accountStartLease: AccountStartLease? = null
    private var leasedIdentity: Pair<String, Long>? = null
    private val authenticatedAccounts = mutableMapOf<Long, Pair<String, Long>>()
    private val bindingFile = graph.dataDirectory.resolve("settings/instance-binding.json")
    @Volatile private var binding = readBinding()
    private var captchaKey: AccountCaptchaState? = null
    private var captchaSession: CaptchaSession? = null
    private var captchaTicket: String? = null
    private var captchaGeneration: Long? = null
    @Volatile private var rosterCaptcha: AccountCaptchaState? = null
    @Volatile private var rosterCaptchaWorking = false
    private var rosterSyncInProgress = false
    private var previewTimestamp: Long? = null
    private var previewJpeg: String? = null
    private val catalogJson = RoleCatalogJson()
    // Snapshot construction is confined to Main; StateFlow values are immutable.
    private val encoded = HashMap<String, Pair<Any?, JsonElement>>()
    private var historyRevision = 0L
    private var logRevision = 0L
    private inline fun <reified T> cachedModel(name: String, source: T) = cached(name, source) { model(source) }
    private fun cached(name: String, source: Any?, encode: () -> JsonElement): JsonElement {
        encoded[name]?.let { if (it.first === source || it.first == source) return it.second }
        return encode().also { encoded[name] = source to it }
    }

    init {
        graph.bindSharedRuntime(profileId, profileName)
        graph.authenticatedAccountGuard = ::guardAuthenticatedAccount
        // Upstream view models stop observing their repositories without a subscriber.
        scope.launch { graph.accounts.uiState.collect {} }
        scope.launch { graph.labyrinthController.uiState.collect {} }
    }

    override suspend fun snapshot(includePreview: Boolean): JsonObject = withContext(Dispatchers.Main) {
        graph.setPreviewRequested(includePreview)
        if (!includePreview) { previewTimestamp = null; previewJpeg = null }
        releaseAccountIfIdle()
        refreshCaptcha()
        val accounts = graph.accounts.uiState.value
        val entry = graph.labyrinthEntryRecognitionSession.state.value
        // Keep local-only evidence out of the snapshot cache key as well as the wire payload.
        val sanitizedLastResult = entry.lastResult?.let { last ->
            last.copy(
                nodeViewportPixels = null,
                eventChoiceSelection = last.eventChoiceSelection?.copy(sourceCatalog = null),
            )
        }
        val console = graph.ux.console.value.copy(task = graph.labyrinthController.uiState.value,
            entry = entry.copy(lastResult = sanitizedLastResult, nodeBindings = null), batch = graph.labyrinthBatchController.state.value,
            halt = graph.labyrinthBatchController.haltReason.value, overlay = graph.automationOverlayCoordinator.state.value,
            device = graph.device.state.value, busy = graph.busy || rosterSyncInProgress || rosterCaptcha != null || stopping.get(),
            starting = graph.taskStarting.value, stopping = graph.taskStopping.value || stopping.get())
        val records = graph.ux.history.records.value
        val logs = graph.log.lines.value
        val historyJson = cached("history", records) { historyRevision++; model(records.takeLast(50)) }
        val logsJson = cached("logs", logs) { logRevision++; model(logs.snapshotTail(50)) }
        val preview = if (includePreview) previewDocument() else JsonNull
        buildJsonObject {
            put("version", ControlSnapshot.VERSION)
            put("profileId", profileId)
            put("title", profileName)
            put("console", cachedModel("console", console))
            put("settings", cachedModel("settings", graph.settings.state.value))
            put("preferences", cachedModel("preferences", graph.ux.preferences.state.value))
            put("accounts", cached("accounts", accounts) { model(accounts.copy(editor = accounts.editor?.copy(password = ""))) })
            put("strategy", cachedModel("strategy", graph.labyrinthStrategySettings.state.value))
            put("globalRules", cachedModel("globalRules", graph.labyrinthStrategySettings.globalRules.value))
            if (graph.sharedData == null) put("strategyLibrary", cachedModel("strategyLibrary", graph.labyrinthStrategySettings.library.value))
            put("catalog", catalogJson.encode(graph.ux.catalog.value))
            put("resolution", cachedModel("resolution", graph.resolutionGuard.status.value))
            put("ocr", cachedModel("ocr", graph.ocr.status.value))
            put("ocrTelemetry", cachedModel("ocrTelemetry", graph.ocr.telemetry()))
            put("battleModel", cachedModel("battleModel", graph.battleModelStatus.value))
            put("appUpdate", cachedModel("appUpdate", graph.appUpdate.value))
            put("credentials", cachedModel("credentials", graph.ux.credentials.value))
            put("identity", cachedModel("identity", graph.identityStore.current()))
            put("gameClient", cachedModel("gameClient", graph.gameClientResolution))
            put("database", graph.ux.database.value)
            put("foreground", graph.device.foregroundPackage)
            put("connectionActivity", graph.deviceConnection.activity.value)
            put("connectionMessage", graph.deviceConnection.message.value)
            put("devices", cachedModel("devices", graph.deviceConnection.devices.value))
            put("history", historyJson)
            put("historyRevision", historyRevision)
            put("historyTotal", graph.ux.history.records.value.size)
            put("logs", logsJson)
            put("keyLogs", cached("keyLogs", logs) { cachedModel("keyTail", logs.snapshotTail(100, keyOnly = true)) })
            put("logRevision", logRevision)
            put("logTotal", graph.log.lines.value.size)
            put("dataDirectory", graph.dataDirectory.toString())
            put("incidentCount", graph.incidentCount)
            put("preview", preview)
            put("notices", cachedModel("notices", graph.notices.value))
            put("binding", binding)
            put("dataOnly", graph.dataOnly)
            put("strategyRevision", graph.strategyRevision.value)
            put("requiresAccountRead", false)
            put("accountVerified", synchronized(admission) { console.task.selectedAccount?.id in authenticatedAccounts })
            put("accountReminder", "助手绑定只选择任务凭据，不会切换 PCR 登录账号；请人工确认此模拟器登录的是同一账号。")
            put("captcha", captchaDocument())
            put("accountRoleBlockSummary", cachedModel("accountRoleBlockSummary", graph.currentAccountRoleBlockSummary()))
        }
    }

    override suspend fun execute(op: String, args: JsonObject): JsonObject {
        if (graph.dataOnly && op in DATA_ROLE_FORBIDDEN) error("全局数据服务不执行设备任务，请使用对应设备的运行页")
        if (op == ControlOps.STOP) return stop(args.string("reason") ?: "用户停止任务")
        if (op == ControlOps.DEVICE_CANCEL) {
            epoch.incrementAndGet()
            graph.deviceConnection.cancel()
            return accepted()
        }
        return executeCommand { dispatch(op, args) }
    }

    private suspend fun executeCommand(action: suspend () -> JsonObject): JsonObject {
        val ticket = epoch.get()
        return commands.withLock {
            val work = scope.async(Dispatchers.Main, start = CoroutineStart.LAZY) { action() }
            synchronized(admission) {
                check(!revoked.get() && !closing.get()) { "控制连接已结束，不能启动新操作" }
                check(!stopping.get() && ticket == epoch.get()) { "操作已被停止，请重新操作" }
                commandActive = true
                activeCommand = work
            }
            try {
                work.await()
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                error("操作已停止")
            } finally {
                withContext(NonCancellable) { work.cancelAndJoin() }
                synchronized(admission) { commandActive = false; activeCommand = null }
                releaseAccountIfIdle()
            }
        }
    }

    private suspend fun dispatch(op: String, args: JsonObject): JsonObject {
        if (graph.sharedData != null && op in GLOBAL_EDITS) error("请在全局账号、策略或设置页修改共享数据")
        when (op) {
            ControlOps.START -> startTask(args)
            SYNC_ACCOUNT_ROSTER -> syncAccountRoster(args["accountId"]?.jsonPrimitive?.longOrNull)
            ControlOps.PAUSE -> graph.setTaskPaused(args["paused"]?.jsonPrimitive?.booleanOrNull)
            ControlOps.DISMISS_MESSAGE -> graph.labyrinthController.dismissMessage()
            ControlOps.SAVE_REROLL -> saveReroll(
                decode(args.required("value")),
                args["accountId"]?.jsonPrimitive?.longOrNull,
            )
            ControlOps.SAVE_SETUP -> {
                requireIdle()
                val settings: LabyrinthRerollSettings = decode(args.required("settings"))
                val goals: List<DesktopGoal> = decode(args.required("goals"))
                val expectedAccountId = args["accountId"]?.jsonPrimitive?.longOrNull
                validateGoals(goals)
                settings.validationError()?.let { error(it) }
                // The original quick form can save goals before an account is selected.
                // Unchanged account settings must also keep an explicitly read opening reusable.
                val currentSettings = graph.labyrinthController.uiState.value.rerollSettings()
                if (settings != currentSettings) {
                    saveReroll(settings, expectedAccountId)
                } else if (expectedAccountId != null && graph.labyrinthController.uiState.value.selectedAccount?.id != expectedAccountId) {
                    error("当前账号已切换，请重新核对后再保存")
                }
                graph.markRuntimePreferencesEdited()
                withContext(Dispatchers.IO) { graph.ux.preferences.update { it.copy(goals = goals) } }
            }
            ControlOps.PREFS_PATCH -> withContext(Dispatchers.IO) {
                val value: DesktopPreferences = decode(patch(model(graph.ux.preferences.state.value), args))
                validateGoals(value.goals)
                if (args.keys.any { it == "goals" || it == "selectedTask" }) graph.markRuntimePreferencesEdited()
                graph.ux.preferences.update { value }
            }
            ControlOps.SETTINGS_PATCH -> {
                if (args.keys.any { it in setOf("adbPath", "lastDevice", "touchMode") }) requireIdle()
                check("adbPath" !in args && "lastDevice" !in args) { "请通过设备连接或 ADB 配置操作修改设备绑定" }
                val value: DesktopSettings = decode(patch(model(graph.settings.state.value), args))
                withContext(Dispatchers.IO) {
                    graph.settings.save(value)
                    graph.refreshBattleModelStatus()
                }
            }
            ControlOps.BATTLE_MODEL_CHECK -> {
                if (!graph.dataOnly && graph.busy) {
                    return message(if (graph.settings.state.value.battleOnnxEnabled) "请先停止当前任务后再重载模型"
                        else "模型开关已关闭，下局使用规则编组")
                }
                val status = withContext(Dispatchers.IO) {
                    if (graph.sharedData != null) graph.refreshSharedSettings()
                    graph.refreshBattleModelStatus(forceReload = true)
                }
                return message(when (status.health) {
                    BattleModelHealth.DISABLED, BattleModelHealth.FAILED, BattleModelHealth.FALLBACK ->
                        status.detail ?: status.health.label
                    BattleModelHealth.READY -> "战斗模型校验通过：${status.bundleId}"
                    BattleModelHealth.LOADED -> "战斗模型已校验并重载：${status.bundleId}"
                })
            }
            ControlOps.ACCOUNT_NEW -> { requireIdle(); graph.accounts.openNewAccount() }
            ControlOps.ACCOUNT_EDIT -> {
                requireIdle()
                val id = args.long("id")
                accountOperation({ graph.accounts.openEditAccount(id) }) { it.editor?.id == id }
                return buildJsonObject { put("editor", model(graph.accounts.uiState.value.editor?.copy(password = ""))) }
            }
            ControlOps.ACCOUNT_SAVE -> saveAccount(decode(args.required("editor")))
            ControlOps.ACCOUNT_SELECT -> {
                requireIdle()
                if (graph.sharedData != null) {
                    val id = args["id"]?.jsonPrimitive?.longOrNull
                    releaseAccount()
                    if (id == null) {
                        graph.clearSharedBinding(); saveBinding(binding - "accountId")
                    } else {
                        graph.prepareSharedAccount(id)
                        synchronized(admission) { authenticatedAccounts.remove(id) }
                        saveBinding(binding + ("accountId" to JsonPrimitive(id)))
                    }
                    return accepted()
                }
                val id = args.long("id")
                accountOperation({ graph.accounts.selectAccount(id) }) { it.accounts.any { row -> row.id == id && row.isSelected } }
                graph.clearAccountRoleBlockCache()
                withTimeout(10_000) { graph.labyrinthController.uiState.first { it.selectedAccount?.id == id && it.settingsReady } }
                releaseAccount()
                saveBinding(binding + ("accountId" to JsonPrimitive(id)))
            }
            ControlOps.ACCOUNT_DELETE -> {
                requireIdle()
                val id = args.long("id")
                val row = graph.accounts.uiState.value.accounts.firstOrNull { it.id == id } ?: error("账号不存在")
                graph.accounts.requestDelete(row)
                accountOperation({ graph.accounts.confirmDelete() }) { it.accounts.none { row -> row.id == id } }
                if (!graph.dataOnly) {
                    withContext(Dispatchers.IO) { graph.accountRoleBlockStore.delete(id) }
                    if (graph.currentAccountRoleBlockSummary()?.accountId == id) graph.clearAccountRoleBlockCache()
                }
                synchronized(admission) { authenticatedAccounts.remove(id) }
                if (binding["accountId"]?.jsonPrimitive?.longOrNull == id) {
                    releaseAccount(); saveBinding(binding - "accountId")
                }
            }
            ControlOps.ACCOUNT_DISMISS -> {
                graph.accounts.dismissEditor(); graph.accounts.dismissDelete(); graph.accounts.dismissMessage()
            }
            ControlOps.STRATEGY_SAVE -> graph.labyrinthStrategySettings.save(decode(args.required("value")))
            ControlOps.GLOBAL_RULES_SAVE -> graph.labyrinthStrategySettings.saveGlobalRules(decode(args.required("value")))
            ControlOps.STRATEGY_ADD -> {
                val id = graph.labyrinthStrategySettings.add(args.requiredString("name"), args.string("note").orEmpty(),
                    args["value"]?.let { decode<LabyrinthStrategySettings>(it) } ?: LabyrinthStrategySettings())
                return buildJsonObject { put("id", id) }
            }
            ControlOps.STRATEGY_EDIT -> graph.labyrinthStrategySettings.edit(args.requiredString("id"), args.long("revision"),
                args.requiredString("name"), args.string("note").orEmpty(), decode(args.required("value")))
            ControlOps.STRATEGY_ACTIVATE -> graph.labyrinthStrategySettings.activate(args.requiredString("id"))
            ControlOps.STRATEGY_DELETE -> graph.labyrinthStrategySettings.delete(args.requiredString("id"))
            ControlOps.STRATEGY_IMPORT -> {
                val imported = com.landosol.toolbox.desktop.app.adapters.storage.StrategyShareCodec.decode(args.requiredString("code"))
                val id = graph.labyrinthStrategySettings.add(imported.name, imported.note, imported.settings.withNormalRulesOnly())
                return buildJsonObject { put("id", id) }
            }
            ControlOps.CONFIG_IMPORT -> {
                val configuration = com.landosol.toolbox.labyrinth.LabyrinthConfigShareCodec.decode(args.requiredString("code"))
                val modules = decode<Set<com.landosol.toolbox.labyrinth.LabyrinthConfigModule>>(args.required("modules"))
                val accountId = args["accountId"]?.jsonPrimitive?.longOrNull
                if (com.landosol.toolbox.labyrinth.LabyrinthConfigModule.REROLL in modules) {
                    check(accountId != null && graph.database.accountDao().getById(accountId) != null) { "请选择有效的本机账号" }
                }
                graph.labyrinthStrategySettings.importConfiguration(configuration, modules, args.requiredString("profileId"),
                    accountId, args.boolean("confirmEmptyScores"), args.long("revision"))
                refreshLocalRerollSettings()
            }
            ControlOps.CONFIG_UNDO -> {
                graph.labyrinthStrategySettings.undoImport(args.long("revision"))
                refreshLocalRerollSettings()
            }
            ControlOps.CATALOG -> return buildJsonObject { put("items", model(graph.loadLabyrinthRoleRatings())) }
            ControlOps.DEVICE_DISCOVER -> {
                requireIdle()
                check(graph.deviceConnection.discover(args.boolean("force", true))) {
                    graph.deviceConnection.message.value ?: "设备检测未完成，请稍后重试"
                }
                return buildJsonObject { put("devices", model(graph.deviceConnection.devices.value)) }
            }
            SharedSupervisorOps.DEVICE_RESOLVE -> {
                requireIdle()
                return buildJsonObject { put("device", model(graph.device.resolveDevice(args.requiredString("serial")))) }
            }
            ControlOps.DEVICE_CONNECT -> {
                requireIdle()
                graph.refreshSharedSettings()
                graph.connectDevice(args.requiredString("serial"), args.boolean("reconnect"))
                val ready = (graph.device.state.value as? DeviceConnectionState.Ready)?.device
                    ?: error(graph.deviceConnection.message.value ?: "设备尚未连接")
                saveBinding(binding + ("serial" to JsonPrimitive(ready.serial)))
            }
            ControlOps.DEVICE_DISCONNECT -> { requireIdle(); graph.disconnectDevice() }
            ControlOps.ADB_CONFIGURE -> {
                requireIdle()
                var location: AdbLocation? = null
                graph.deviceConnection.configure {
                    withContext(Dispatchers.IO) { graph.settings.update { it.copy(adbPath = args.requiredString("path").trim()) } }
                    location = graph.checkAdb()
                }
                return buildJsonObject { put("location", model(checkNotNull(location) { graph.deviceConnection.message.value ?: "ADB 配置失败" })) }
            }
            ControlOps.ADB_DOWNLOAD -> {
                requireIdle()
                var location: AdbLocation? = null
                graph.deviceConnection.configure {
                    location = withContext(Dispatchers.IO) { AdbLocator.downloadPlatformTools(graph.dataDirectory) }
                    withContext(Dispatchers.IO) { graph.settings.update { it.copy(adbPath = checkNotNull(location).path) } }
                    graph.checkAdb()
                }
                return buildJsonObject { put("location", model(checkNotNull(location) { graph.deviceConnection.message.value ?: "ADB 下载失败" })) }
            }
            ControlOps.DEVICE_TEST -> testTap()
            ControlOps.REFRESH -> {
                requireIdle()
                if (graph.device.state.value is DeviceConnectionState.Ready) {
                    graph.recheckResolution(); graph.ux.refreshForeground()
                }
                graph.ux.refreshDatabase()
            }
            ControlOps.FOREGROUND -> return buildJsonObject { put("value", graph.device.queryForeground()) }
            ControlOps.PREVIEW -> { check(!revoked.get()); graph.startPreview() }
            ControlOps.CAPTURE_STOP -> graph.captureService.stopAndJoin("用户停止截图")
            ControlOps.DATABASE_UPDATE -> {
                val message = withContext(Dispatchers.IO) {
                    when (val result = graph.labyrinthCnDatabaseRepository.updateIfNeeded()) {
                        is LabyrinthCnDatabaseUpdateResult.Updated -> "国服数据库已更新：${result.metadata.version}"
                        is LabyrinthCnDatabaseUpdateResult.UpToDate -> "已经是最新版本：${result.metadata.version}"
                        is LabyrinthCnDatabaseUpdateResult.Failed -> result.reason
                    }
                }
                graph.ux.refreshDatabase()
                return message(message)
            }
            ControlOps.UPDATE_CHECK -> graph.requestAppUpdateCheck(manual = true)
            ControlOps.NETWORK_TEST -> return message(withContext(Dispatchers.IO) {
                OkHttpClient.Builder().callTimeout(10, java.util.concurrent.TimeUnit.SECONDS).build()
                    .newCall(Request.Builder().url("https://line1-sdk-center-login-sh.biligame.net/").head().build())
                    .execute().use { "SDK 主机可连接（HTTP ${it.code}）" }
            })
            ControlOps.ENCRYPTION_TEST -> return message(withContext(Dispatchers.IO) {
                val fixture = "desktop-self-check".toByteArray(); val entropy = "fixture".toByteArray()
                check(WindowsDpapi.unprotect(WindowsDpapi.protect(fixture, entropy), entropy).contentEquals(fixture))
                "DPAPI 当前用户自检通过"
            })
            ControlOps.HISTORY_LOAD -> return buildJsonObject { put("items", model(graph.ux.history.records.value)) }
            ControlOps.LOG_LOAD -> return buildJsonObject { put("items", model(graph.log.lines.value)) }
            ControlOps.CRASHES_LOAD -> {
                val names = withContext(Dispatchers.IO) { crashNames() }
                return buildJsonObject { put("items", model(names)) }
            }
            ControlOps.LOG_CLEAR -> graph.log.clear()
            ControlOps.LOG_ADD -> graph.log.add(args.requiredString("text"), kind = enumValueOf(args.string("kind") ?: "NORMAL"))
            ControlOps.DIAGNOSTICS_EXPORT -> {
                val target = Path.of(args.requiredString("path")).toAbsolutePath().normalize()
                withContext(Dispatchers.IO) { AtomicFiles.write(target, graph.exportDiagnosticZip()) }
            }
            ControlOps.REPLAYS_STATS -> {
                val stats = graph.replayStats()
                return buildJsonObject {
                    put("episodes", stats.episodes)
                    put("battleSamples", stats.battleSamples)
                }
            }
            ControlOps.REPLAYS_EXPORT -> {
                val target = Path.of(args.requiredString("path")).toAbsolutePath().normalize()
                val stats = graph.exportReplays(target)
                return buildJsonObject {
                    put("exported", stats.episodes)
                    put("battleSamples", stats.battleSamples)
                    put("message", "已导出 ${stats.episodes} 局路线与 ${stats.battleSamples} 条战斗样本到 ${target.fileName}")
                }
            }
            ControlOps.NOTICES_DISMISS -> graph.dismissNotices()
            ControlOps.OPEN_DATA -> openFolder(graph.dataDirectory)
            ControlOps.OPEN_LOGS -> openFolder(graph.logsDirectory)
            ControlOps.OPEN_CRASH -> withContext(Dispatchers.IO) {
                val name = args.requiredString("name")
                require(name in crashNames()) { "崩溃记录不存在" }
                Desktop.getDesktop().open(graph.logsDirectory.resolve(name).toFile())
            }
            ControlOps.CAPTCHA_CANCEL -> {
                check(args.requiredString("ticketId") == captchaTicket) { "验证码已失效，请使用当前实例的验证" }
                check(!captchaWorking()) { "验证正在提交，请稍候；需要中止时请停止任务" }
                if (rosterCaptcha != null) cancelRosterCaptcha() else graph.labyrinthController.cancelCaptcha()
                closeCaptcha()
            }
            else -> error("不支持的控制操作：$op")
        }
        return accepted()
    }

    private suspend fun syncAccountRoster(expectedAccountId: Long?) {
        requireIdle()
        val id = binding["accountId"]?.jsonPrimitive?.longOrNull
            ?: graph.labyrinthController.uiState.value.selectedAccount?.id
            ?: error("请先绑定账号")
        check(expectedAccountId == null || expectedAccountId == id) { "设备绑定的账号已变更，请重新同步" }
        rosterSyncInProgress = true
        try {
            prepareProtocolAccount(id)
            rosterCaptcha = graph.syncAccountRoster(id)
        } finally {
            rosterSyncInProgress = false
        }
    }

    private suspend fun prepareProtocolAccount(id: Long) {
        synchronized(admission) {
            if (accountStartLease == null) accountStartLease = AccountStartLease.acquire(accountAdmissionDirectory,
                graph.sharedData?.authorityId ?: AccountStartLease.authority(graph.dataDirectory), id)
        }
        val data = graph.sharedData?.let { graph.prepareSharedAccount(id) }
        val material = graph.accountRepository.loadLoginMaterial(id)
        if (data == null) {
            graph.prepareLocalAccountRoleBlock(id, material.server)
        } else {
            synchronized(admission) {
                authenticatedAccounts.remove(id)
                data.authenticatedUid?.let { authenticatedAccounts[id] = accountServerKey(material.server) to it }
            }
        }
        val session = graph.gameSessionRegistry.read(id)
        val known = synchronized(admission) { authenticatedAccounts[id] }
            ?: session?.profile?.viewerId?.let { accountServerKey(material.server) to it }
        if (known != null) guardAuthenticatedAccount(material.server, known.second)
    }

    private suspend fun startTask(args: JsonObject) {
        requireIdle()
        refreshLocalRerollSettings()
        val task = enumValueOf<DesktopTask>(args.requiredString("task"))
        val configuredId = binding["accountId"]?.jsonPrimitive?.longOrNull
            ?: graph.labyrinthController.uiState.value.selectedAccount?.id
        if (graph.sharedData != null) {
            if (task != DesktopTask.RECOGNIZE) prepareProtocolAccount(checkNotNull(configuredId) { "请先在设备管理中绑定一个共享账号" })
            else if (configuredId != null) graph.prepareSharedAccount(configuredId)
        }
        val account = graph.labyrinthController.uiState.value.selectedAccount
        if (task in setOf(DesktopTask.READ, DesktopTask.REROLL, DesktopTask.BATCH)) {
            check(graph.labyrinthController.uiState.value.settingsReady) { "账号配置尚未加载，请稍后重试" }
        }
        if (task != DesktopTask.RECOGNIZE) {
            val id = account?.id ?: error("请先选择此实例的账号")
            binding["accountId"]?.jsonPrimitive?.longOrNull?.let { check(it == id) { "账号与实例绑定不同，请重新选择账号" } }
            saveBinding(binding + ("accountId" to JsonPrimitive(id)))
            if (graph.sharedData == null) prepareProtocolAccount(id)
        }
        if (task in setOf(DesktopTask.BATCH, DesktopTask.ENTRY, DesktopTask.RECOGNIZE)) {
            val ready = (graph.device.state.value as? DeviceConnectionState.Ready)?.device ?: error("请先连接此实例的模拟器")
            binding.string("serial")?.let { check(it == ready.serial) { "模拟器与实例绑定不同，请重新连接" } }
        }
        graph.ux.expect(task)
        when (task) {
            DesktopTask.BATCH -> {
                val goals = args["goals"]?.let { decode<List<LabyrinthBatchGoal>>(it) }
                    ?: graph.ux.preferences.state.value.goals.map {
                        LabyrinthBatchGoal(it.guildId, it.count, if (it.clears) LabyrinthBatchGoalMode.CLEARS else LabyrinthBatchGoalMode.ATTEMPTS)
                    }
                check(graph.startLabyrinthAutoRun(account?.id, goals, args.string("restartKey"))) { "自动执行未启动，请检查账号、设备、触控和 OCR" }
            }
            DesktopTask.REROLL -> {
                val confirmed = args.boolean("retreatConfirmed")
                check(!graph.labyrinthController.uiState.value.retireExisting || confirmed) { "请先确认允许撤退现有开局" }
                graph.labyrinthController.start(confirmed, args["guildId"]?.jsonPrimitive?.intOrNull)
            }
            DesktopTask.READ -> graph.labyrinthController.checkStatus()
            DesktopTask.RECOGNIZE -> {
                graph.refreshSharedSettings()
                graph.startRecognition(true)
            }
            DesktopTask.ENTRY -> graph.startRecognition(false)
        }
        yield()
    }

    private suspend fun saveReroll(value: LabyrinthRerollSettings, expectedAccountId: Long? = null) {
        requireIdle()
        val state = graph.labyrinthController.uiState.value
        check(state.settingsReady) { "请先选择账号，等待配置加载" }
        val currentAccountId = state.selectedAccount?.id
        if (expectedAccountId != null) {
            check(currentAccountId == expectedAccountId) { "当前账号已切换，请重新核对后再保存" }
        }
        value.validationError()?.let { error(it) }
        check(value.difficulty in state.availableDifficulties) { "所选难度尚未解锁" }
        val shared = graph.sharedData
        if (shared != null) {
            val id = checkNotNull(currentAccountId) { "请先绑定共享账号" }
            shared.saveReroll(id, value)
            graph.labyrinthController.saveSettingsChecked(value)?.let { err ->
                error("共享配置已写入，但当前会话未应用：$err")
            }
        } else {
            graph.labyrinthController.saveSettingsChecked(value)?.let(::error)
        }
    }

    private fun refreshLocalRerollSettings() {
        if (graph.sharedData != null || graph.busy) return
        val state = graph.labyrinthController.uiState.value
        val accountId = state.selectedAccount?.id ?: return
        if (!state.settingsReady) return
        val saved = graph.labyrinthStrategySettings.load(accountId)
        if (state.rerollSettings() != saved) graph.labyrinthController.onConfigurationImported(accountId, saved)
    }

    private suspend fun saveAccount(editor: AccountEditorState) {
        requireIdle()
        val id = editor.id
        val authoritative = id?.let { withContext(Dispatchers.IO) { graph.accountRepository.loadEditor(it) } }
        if (id == null) graph.accounts.openNewAccount()
        else accountOperation({ graph.accounts.openEditAccount(id) }) { it.editor?.id == id }
        graph.accounts.updateEditor { editor.copy(savedServerId = authoritative?.savedServerId) }
        if (!graph.dataOnly) graph.invalidateAccountRoleBlockForEdit(editor)
        accountOperation({ graph.accounts.saveEditor() }) { it.editor == null }
        editor.id?.let { synchronized(admission) { authenticatedAccounts.remove(it) } }
        releaseAccount()
    }

    private suspend fun accountOperation(action: () -> Unit, done: (AccountUiState) -> Boolean) {
        action(); yield()
        val state = withTimeout(10_000) { graph.accounts.uiState.first { !it.isWorking && (it.message != null || done(it)) } }
        state.message?.let { error(it) }
    }

    private suspend fun testTap() {
        requireIdle()
        check(graph.device.state.value is DeviceConnectionState.Ready) { "请先连接设备" }
        val foreground = graph.device.queryForeground() ?: error("无法确定前台应用，未执行点击")
        check(GameServer.entries.none { it.packageName == foreground }) { "测试点击只能在非游戏前台页面进行" }
        val frame = graph.device.capture()
        currentCoroutineContext().ensureActive()
        check(!revoked.get() && !stopping.get()) { "测试点击已停止" }
        when (val result = graph.device.tap(frame.width / 2f, frame.height / 2f, foreground)) {
            TouchResult.Completed -> graph.log.add("已在非游戏前台页面中央执行一次测试点击")
            is TouchResult.Rejected -> error(result.reason)
        }
    }

    private suspend fun stop(reason: String): JsonObject {
        epoch.incrementAndGet()
        stopping.set(true)
        synchronized(admission) { activeCommand?.cancel() }
        val job = graph.stopAll(reason)
        try {
            graph.deviceConnection.cancel()
            job.join()
            commands.withLock { withContext(Dispatchers.Main) { cancelRosterCaptcha(); closeCaptcha() } }
            releaseAccount()
        } finally { stopping.set(false) }
        return accepted()
    }

    override fun revokeActions(reason: String) {
        revoked.set(true)
        epoch.incrementAndGet()
        synchronized(admission) { activeCommand?.cancel() }
        graph.resolutionGuard.disarm()
        graph.stopAll(reason)
    }

    override suspend fun shutdown() = shutdownLock.withLock {
        if (!closing.compareAndSet(false, true)) return@withLock
        revokeActions("控制实例退出，任务已停止")
        try {
            withContext(NonCancellable) {
                graph.deviceConnection.cancel()
                commands.withLock {
                    withContext(Dispatchers.Main) { cancelRosterCaptcha(); closeCaptcha() }
                    graph.shutdown()
                }
            }
        } finally {
            releaseAccount()
            scope.cancel()
        }
    }

    private fun requireIdle() {
        check(!revoked.get() && !stopping.get()) { "控制连接已停止" }
        check(!graph.busy && rosterCaptcha == null) { "请先停止当前任务，再修改账号、设备或任务配置" }
    }

    private fun guardAuthenticatedAccount(server: GameServer, uid: Long) = synchronized(admission) {
        check(!revoked.get() && !closing.get()) { "控制连接已停止，禁止新的账号操作" }
        if (stopping.get()) throw CancellationException("任务正在停止，已取消账号操作")
        check(uid > 0) { "服务端 UID 无效" }
        // All channel clients use the same game-server account namespace.
        val key = accountServerKey(server) to uid
        graph.labyrinthController.uiState.value.selectedAccount?.id?.let { id ->
            authenticatedAccounts[id]?.let { check(it == key) { "服务端账号身份已变化，请停止后重新读取账号" } }
        }
        if (leasedIdentity != key || accountLease?.isValid != true) {
            check(accountLease == null) { "服务端账号身份已变化，任务已禁止继续" }
            accountLease = leases.acquireAccount(key.first, uid.toString())
            leasedIdentity = key
        }
        graph.labyrinthController.uiState.value.selectedAccount?.id?.let { authenticatedAccounts[it] = key }
    }

    private fun releaseAccountIfIdle() = synchronized(admission) {
        if (!commandActive && !graph.busy && rosterCaptcha == null && !stopping.get()) releaseAccount()
    }

    private fun releaseAccount() = synchronized(admission) {
        try { accountLease?.close() }
        finally {
            accountLease = null; leasedIdentity = null
            accountStartLease?.close(); accountStartLease = null
        }
    }

    private fun readBinding(): JsonObject = try {
        if (Files.exists(bindingFile)) Json.parseToJsonElement(Files.readString(bindingFile)).jsonObject
        else buildJsonObject { graph.settings.state.value.lastDevice.takeIf(String::isNotBlank)?.let { put("serial", it) } }
    } catch (_: Exception) { graph.addNotice("实例绑定无法读取，请重新选择账号和设备。"); JsonObject(emptyMap()) }

    private fun saveBinding(fields: Map<String, JsonElement>) {
        val next = JsonObject(fields)
        AtomicFiles.write(bindingFile, next.toString().toByteArray(Charsets.UTF_8))
        binding = next
    }

    private fun refreshCaptcha() {
        val manual = rosterCaptcha != null
        val current = activeCaptcha()
        if (current == null || revoked.get() || stopping.get()) { closeCaptcha(); return }
        // A solved page is consumed while native login is still using this challenge.
        // Do not mint a second page until that submission completes or changes the challenge.
        if (captchaWorking()) return
        if (captchaKey?.accountId == current.accountId && captchaKey?.challenge == current.challenge && captchaGeneration == epoch.get() &&
            captchaSession != null) return
        closeCaptcha()
        val ticket = UUID.randomUUID().toString()
        val generation = epoch.get()
        captchaKey = current; captchaTicket = ticket; captchaGeneration = generation
        captchaSession = graph.captchaHost.open(current.challenge,
            onSolved = { result ->
                synchronized(admission) {
                    if (captchaCallbackAllowed(ticket, generation, current)) {
                        if (manual) resumeRosterCaptcha(ticket, generation, current, result)
                        else { graph.labyrinthController.submitCaptcha(result); closeCaptcha() }
                    }
                }
            },
            onError = { message ->
                synchronized(admission) {
                    if (captchaCallbackAllowed(ticket, generation, current)) {
                        val terminal = message == com.landosol.toolbox.desktop.app.adapters.captcha.LoopbackCaptchaHost.TIMEOUT_MESSAGE
                        if (manual) handleRosterCaptchaError(ticket, generation, current, message, terminal)
                        else {
                            graph.labyrinthController.reportCaptchaError(message, terminal = terminal)
                            if (terminal) closeCaptcha()
                        }
                    }
                }
            })
    }

    private fun captchaCallbackAllowed(ticket: String, generation: Long, expected: AccountCaptchaState): Boolean {
        return !revoked.get() && !closing.get() && !stopping.get() && epoch.get() == generation && captchaTicket == ticket &&
            !captchaWorking() && activeCaptcha()?.let { it.accountId == expected.accountId && it.challenge == expected.challenge } == true
    }

    private fun activeCaptcha() = rosterCaptcha ?: graph.labyrinthController.uiState.value.captcha
    private fun captchaWorking() = if (rosterCaptcha != null) rosterCaptchaWorking else graph.labyrinthController.uiState.value.isWorking

    private suspend fun cancelRosterCaptcha() {
        val current = rosterCaptcha ?: return
        graph.bilibiliNativeLoginCoordinator.cancel(current.accountId)
        rosterCaptcha = null
    }

    private fun resumeRosterCaptcha(ticket: String, generation: Long, current: AccountCaptchaState, proof: String) {
        handleRosterCaptcha(ticket, generation, current) {
            closeCaptcha()
            rosterCaptchaWorking = true
            try {
                rosterCaptcha = graph.resumeAccountRosterCaptcha(current.accountId, proof)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                cancelRosterCaptcha()
                throw failure
            } finally {
                rosterCaptchaWorking = false
            }
        }
    }

    private fun handleRosterCaptchaError(ticket: String, generation: Long, current: AccountCaptchaState, message: String, terminal: Boolean) {
        handleRosterCaptcha(ticket, generation, current) {
            if (terminal) {
                cancelRosterCaptcha()
                closeCaptcha()
                graph.log.add(message, true)
            } else rosterCaptcha = current.copy(error = message)
        }
    }

    private fun handleRosterCaptcha(ticket: String, generation: Long, current: AccountCaptchaState, action: suspend () -> Unit) {
        scope.launch {
            try {
                executeCommand {
                    if (captchaCallbackAllowed(ticket, generation, current)) action()
                    accepted()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (generation == epoch.get()) graph.log.add(failure.message ?: "角色同步验证失败", true)
            }
        }
    }

    private fun closeCaptcha() {
        captchaSession?.close(); captchaSession = null; captchaKey = null; captchaTicket = null; captchaGeneration = null
    }

    private fun captchaDocument(): JsonElement {
        val current = activeCaptcha() ?: return JsonNull
        val session = captchaSession ?: return JsonNull
        return buildJsonObject {
            put("ticketId", captchaTicket); put("url", session.url)
            put("accountAlias", current.accountAlias); put("error", current.error)
            put("working", captchaWorking())
        }
    }

    private suspend fun previewDocument(): JsonElement {
        val frame = graph.preview.value ?: return JsonNull
        if (previewTimestamp != frame.timestampMillis) {
            previewJpeg = withContext(Dispatchers.Default) {
                encodePreviewJpeg(frame)
            }
            previewTimestamp = frame.timestampMillis
        }
        return buildJsonObject { put("jpeg", previewJpeg); put("timestampMillis", frame.timestampMillis) }
    }

    private fun crashNames(): List<String> = graph.logsDirectory.toFile().listFiles()
        ?.filter { it.isFile && it.name.startsWith("crash-") }
        ?.sortedWith(compareByDescending<java.io.File> { it.lastModified() }.thenByDescending { it.name })
        ?.map { it.name }.orEmpty()

    private suspend fun openFolder(path: Path) = withContext(Dispatchers.IO) {
        Desktop.getDesktop().open(Files.createDirectories(path).toFile())
    }

    private fun validateGoals(goals: List<DesktopGoal>) {
        require(goals.map { it.guildId }.distinct().size == goals.size) { "公会目标不能重复" }
        require(goals.all { goal -> goal.count in 1..99 && LabyrinthRerollOptions.guilds.any { it.guildId == goal.guildId } }) { "请选择有效公会，次数须为 1–99" }
    }

    private inline fun <reified T> model(value: T): JsonElement = ControlModelCodec.encode(value)
    private inline fun <reified T> decode(value: JsonElement): T = ControlModelCodec.decode(value)
    private fun patch(current: JsonElement, fields: JsonObject) = JsonObject(current.jsonObject + fields)
    private fun accepted() = buildJsonObject { put("accepted", true) }
    private fun message(text: String) = buildJsonObject { put("message", text) }
    private fun JsonObject.required(name: String): JsonElement = this[name] ?: error("缺少参数：$name")
    private fun JsonObject.requiredString(name: String): String = string(name) ?: error("缺少参数：$name")
    private fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.long(name: String): Long = (this[name] as? JsonPrimitive)?.longOrNull ?: error("参数无效：$name")
    private fun JsonObject.boolean(name: String, default: Boolean = false): Boolean = (this[name] as? JsonPrimitive)?.booleanOrNull ?: default

    private companion object {
        val GLOBAL_EDITS = setOf(ControlOps.ACCOUNT_NEW, ControlOps.ACCOUNT_EDIT, ControlOps.ACCOUNT_SAVE,
            ControlOps.ACCOUNT_DELETE, ControlOps.STRATEGY_SAVE, ControlOps.GLOBAL_RULES_SAVE, ControlOps.STRATEGY_ADD, ControlOps.STRATEGY_EDIT,
            ControlOps.STRATEGY_ACTIVATE, ControlOps.STRATEGY_DELETE, ControlOps.STRATEGY_IMPORT, ControlOps.CONFIG_IMPORT, ControlOps.CONFIG_UNDO,
            ControlOps.SETTINGS_PATCH, ControlOps.ADB_CONFIGURE, ControlOps.ADB_DOWNLOAD, ControlOps.UPDATE_CHECK)
        val DATA_ROLE_FORBIDDEN = setOf(ControlOps.START, SYNC_ACCOUNT_ROSTER, ControlOps.STOP, ControlOps.PAUSE, ControlOps.PREVIEW,
            ControlOps.DEVICE_CONNECT, ControlOps.DEVICE_DISCONNECT, ControlOps.DEVICE_TEST, ControlOps.CAPTURE_STOP)
    }
}

// At most 64 Ki UTF-16 units per tail, even before JSON escaping.
internal fun List<UserLogLine>.snapshotTail(limit: Int, keyOnly: Boolean = false): List<UserLogLine> {
    val tail = ArrayList<UserLogLine>(limit)
    var chars = 0
    for (line in asReversed()) {
        if (keyOnly && line.kind == UserLogKind.NORMAL) continue
        chars += line.text.length
        if (chars > 64 * 1024) break
        tail.add(line)
        if (tail.size == limit) break
    }
    tail.reverse()
    return tail
}

package com.landosol.toolbox.desktop.app

import com.landosol.toolbox.core.AppContext
import com.landosol.toolbox.core.MonotonicClock
import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.core.logging.CrashLogWriter
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import com.landosol.toolbox.AppVersion
import com.landosol.toolbox.desktop.shared.*
import com.landosol.toolbox.desktop.device.*
import com.landosol.toolbox.desktop.ocr.*
import com.landosol.toolbox.desktop.platform.*
import com.landosol.toolbox.desktop.app.adapters.storage.*
import com.landosol.toolbox.desktop.app.adapters.score.RunScoreSidecar
import com.landosol.toolbox.desktop.app.adapters.captcha.*
import com.landosol.toolbox.desktop.app.adapters.cndb.*
import com.landosol.toolbox.desktop.app.adapters.device.*
import com.landosol.toolbox.desktop.app.control.*
import com.landosol.toolbox.desktop.app.strategy.BattleModelStatus
import com.landosol.toolbox.desktop.app.strategy.DesktopBattleModelLifecycle
import com.landosol.toolbox.desktop.app.strategy.PathBDecisionLogObserver
import com.landosol.toolbox.desktop.app.ui.batchFailureSummary
import com.landosol.toolbox.desktop.app.update.AppUpdateChecker
import com.landosol.toolbox.desktop.app.update.AppUpdateState
import com.landosol.toolbox.desktop.app.update.AppUpdateStatus
import com.landosol.toolbox.desktop.app.adapters.storage.RunHistoryStore
import com.landosol.toolbox.desktop.app.adapters.storage.DesktopRunRecord
import com.landosol.toolbox.security.CredentialStore
import com.landosol.toolbox.security.InMemoryCredentialStore
import com.landosol.toolbox.security.AccountCredentials
import com.landosol.toolbox.security.InMemorySdkSessionStore
import com.landosol.toolbox.protocol.bilibili.SdkSessionStore
import com.landosol.toolbox.data.local.AccountEntity
import com.landosol.toolbox.labyrinth.LabyrinthRerollSettingsStore
import com.landosol.toolbox.labyrinth.rerollSettings
import kotlinx.coroutines.channels.Channel
import com.landosol.toolbox.protocol.bilibili.BilibiliSdkGateway
import com.landosol.toolbox.automation.session.ChannelPromptNode
import com.landosol.toolbox.automation.session.ChannelPromptWindow
import com.landosol.toolbox.automation.session.ChannelPromptBounds
import com.landosol.toolbox.labyrinth.labyrinthRerollStatusText
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import com.landosol.toolbox.account.AccountRepository
import com.landosol.toolbox.account.AccountCaptchaState
import com.landosol.toolbox.account.AccountEditorState
import com.landosol.toolbox.account.AccountInputValidator
import com.landosol.toolbox.account.AccountValidationResult
import com.landosol.toolbox.account.AccountViewModel
import com.landosol.toolbox.account.SelectedAccountServer
import com.landosol.toolbox.automation.AutomationAction
import com.landosol.toolbox.automation.AutomationMode
import com.landosol.toolbox.automation.AutomationSessionManager
import com.landosol.toolbox.automation.GameLaunchDecision
import com.landosol.toolbox.automation.GameClientLaunchGate
import com.landosol.toolbox.automation.GameClientResolution
import com.landosol.toolbox.automation.GameClientResolver
import com.landosol.toolbox.automation.ScreenPoint
import com.landosol.toolbox.automation.SessionBoundActionExecutor
import com.landosol.toolbox.automation.capture.CaptureFrameBus
import com.landosol.toolbox.automation.capture.CaptureRotationPolicy
import com.landosol.toolbox.automation.capture.CapturedFrame
import com.landosol.toolbox.automation.capture.CaptureStateRegistry
import com.landosol.toolbox.automation.session.AccessibilityForegroundPresenceObserver
import com.landosol.toolbox.automation.session.ChannelSdkTraits
import com.landosol.toolbox.automation.session.CompositeSessionResetBackend
import com.landosol.toolbox.automation.session.GameClientRelaunchResult
import com.landosol.toolbox.automation.session.GameSessionResetStartResult
import com.landosol.toolbox.automation.session.GameSessionResetStatus
import com.landosol.toolbox.automation.session.GameSessionResetStage
import com.landosol.toolbox.automation.session.GameSessionResetWorkflow
import com.landosol.toolbox.automation.session.Relauncher
import com.landosol.toolbox.automation.session.SessionBlockClassifier
import com.landosol.toolbox.automation.session.SessionBlockKind
import com.landosol.toolbox.automation.session.SessionExpiryFrameTracker
import com.landosol.toolbox.automation.session.SessionExpiryTerminator
import com.landosol.toolbox.automation.session.toSessionBlockScores
import com.landosol.toolbox.automation.capture.CaptureState
import com.landosol.toolbox.automation.overlay.AutomationOverlayCoordinator
import com.landosol.toolbox.data.local.AppDatabase
import com.landosol.toolbox.labyrinth.LabyrinthEntryActionPlanner
import com.landosol.toolbox.labyrinth.AccountRosterSyncResult
import com.landosol.toolbox.labyrinth.AccountRosterSyncStatus
import com.landosol.toolbox.labyrinth.LabyrinthAccountBlockPolicy
import com.landosol.toolbox.labyrinth.LabyrinthEntryActionPlannerConfig
import com.landosol.toolbox.labyrinth.LabyrinthRoleDecisionDataLoader
import com.landosol.toolbox.labyrinth.LabyrinthCnDatabaseUpdateResult
import com.landosol.toolbox.labyrinth.LabyrinthNpcCatalogLoader
import com.landosol.toolbox.labyrinth.LabyrinthRoleDecisionDataResult
import com.landosol.toolbox.labyrinth.RoomLabyrinthRunStateStore
import com.landosol.toolbox.labyrinth.RoomLabyrinthRouteStore
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchResumeRunResult
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTemplateLoader
import com.landosol.toolbox.labyrinth.vision.DesktopLabyrinthEntryFrameProcessor
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryFrameResult
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.labyrinth.vision.EntryAnchorId
import com.landosol.toolbox.protocol.bilibili.BilibiliLoginCoordinator
import com.landosol.toolbox.protocol.bilibili.BilibiliGameGateway
import com.landosol.toolbox.protocol.bilibili.BilibiliGameGatewayFactory
import com.landosol.toolbox.protocol.bilibili.BilibiliGameProtocolGateway
import com.landosol.toolbox.protocol.bilibili.BilibiliGameSession
import com.landosol.toolbox.protocol.bilibili.CaptchaProof
import com.landosol.toolbox.protocol.bilibili.DesktopGameProtocolProfileFactory
import com.landosol.toolbox.protocol.bilibili.GameAccountProfile
import com.landosol.toolbox.protocol.bilibili.LoginFailureKind
import com.landosol.toolbox.protocol.bilibili.NativeLoginResult
import com.landosol.toolbox.protocol.bilibili.GameServer
import com.landosol.toolbox.protocol.bilibili.BilibiliNativeLoginCoordinator
import com.landosol.toolbox.protocol.bilibili.BilibiliSdkGatewayFactory
import com.landosol.toolbox.protocol.bilibili.InMemoryGameSessionRegistry
import com.landosol.toolbox.security.EncryptedCredentialStore
import com.landosol.toolbox.security.EncryptedSdkSessionStore
import com.landosol.toolbox.labyrinth.LabyrinthEntryRecognitionSession
import com.landosol.toolbox.labyrinth.LabyrinthEntryRecognitionStatus
import com.landosol.toolbox.labyrinth.debug.LabyrinthDiagnosticsRecorder
import com.landosol.toolbox.labyrinth.kernel.KernelRuntime
import com.landosol.toolbox.labyrinth.LabyrinthEntryRecognitionStartResult
import com.landosol.toolbox.labyrinth.LabyrinthAutoRunConfig
import com.landosol.toolbox.labyrinth.LabyrinthAutoRunWorkflow
import com.landosol.toolbox.labyrinth.LabyrinthAutoRunRoundOutcome
import com.landosol.toolbox.labyrinth.LabyrinthExecutionGateResult
import com.landosol.toolbox.labyrinth.validateLabyrinthExecution
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

class DesktopAppGraph(
    val dataDirectory: Path,
    private val openedDatabase: AppDatabase? = null,
    suppliedDevice: DeviceService? = null,
    private val startupUpdates: Boolean = true,
    val sharedData: SharedDataAccess? = null,
    val dataOnly: Boolean = false,
    private val suppliedGameGateway: ((GameServer) -> BilibiliGameGateway)? = null,
    private val onFatalError: ((Throwable) -> Unit)? = null,
    private val suppliedSdkGateway: BilibiliSdkGateway? = null,
) : AutoCloseable {
    @Volatile private var activeTraceId: String? = null
    @Volatile private var latestTraceId: String? = null
    val log = UserLog { activeTraceId }

    private fun clearRunTrace(traceId: String) {
        if (activeTraceId == traceId) activeTraceId = null
        AppLogger.clearTrace(traceId)
    }

    val ux by lazy { com.landosol.toolbox.desktop.app.ui.DesktopUxController(this) }
    private val noticeState = MutableStateFlow<List<String>>(emptyList())
    val notices = noticeState.asStateFlow()
    fun addNotice(message: String) { noticeState.update { it.takeLast(31) + message.take(4096) }; log.add(message, true) }
    fun dismissNotices() { noticeState.value = emptyList() }
    val logsDirectory: Path = if (dataOnly) {
        val runTabsLogs = dataDirectory.resolveSibling(dataDirectory.fileName.toString() + "-run-tabs").resolve("logs")
        if (Files.isDirectory(runTabsLogs)) runTabsLogs else dataDirectory.resolve("logs")
    } else {
        dataDirectory.resolve("logs")
    }
    private val failures = CoroutineExceptionHandler { _, failure ->
        val fatal = try {
            AppLogger.e("DesktopTask", "后台任务异常", failure)
            CrashLogWriter.write(logsDirectory, "DesktopTask", failure)
            log.add("任务发生异常：${failure.message ?: failure.javaClass.simpleName}。请查看诊断日志。", true)
            if (!closed) stopAll("后台任务异常，已停止当前任务")
            failure as? VirtualMachineError
        } catch (secondFailure: Throwable) {
            (secondFailure as? VirtualMachineError) ?: (failure as? VirtualMachineError)
        }
        if (fatal != null) onFatalError?.invoke(fatal)
    }
    val context = AppContext(dataDirectory.toFile()) { addNotice("配置损坏，已使用默认值并保留备份：${it.absolutePath}") }
    private val filesDir get() = context.filesDir
    private val cacheDir get() = context.cacheDir
    private val assets get() = context.assets
    private val appConfig = AppConfigStore(dataDirectory) { addNotice("配置损坏，原文件已备份为 ${it.fileName}") }
    val settings = DesktopSettingsStore(appConfig)
    val preferences = DesktopPreferencesStore(appConfig)
    private val battleModel = DesktopBattleModelLifecycle(dataDirectory, settings.state, log, ephemeralCheck = dataOnly)
    val battleModelStatus: StateFlow<BattleModelStatus> get() = battleModel.status

    fun refreshBattleModelStatus(forceReload: Boolean = false): BattleModelStatus = synchronized(startLock) {
        // Preserve the estimator already selected for the current recognition run.
        if (closed || (!dataOnly && (taskStarting.value || labyrinthEntryRecognitionSession.state.value.running))) {
            return@synchronized battleModelStatus.value
        }
        battleModel.inspect(forceReload)
    }

    private var inheritTaskDefaults = sharedData != null && !appConfig.state.value.uiPreferencesSaved
    fun markRuntimePreferencesEdited() { inheritTaskDefaults = false }
    private val network = NetworkProxyController().also { it.setMode(settings.state.value.networkMode) }
    private val power = PowerSaveController()
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main + failures)
    private val recognitionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + failures)
    private val resetScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + failures)
    val identityStore = FileDeviceIdentityStore(dataDirectory) { log.add(it, true) }
    val captchaHost = LoopbackCaptchaHost()

    // The shared host exposes device discovery. The worker owns capture, input, and inference.
    val device: DeviceService = (suppliedDevice ?: ManagedDeviceService(dataDirectory, { settings.state.value.adbPath },
        onEvent = { log.add(it, domain = "Device") },
        onLost = { reason -> AppLogger.w("Device", reason); stopAll(reason) }))
        .let { if (dataOnly) DiscoveryOnlyDevice(it) else it }
    val ocr: OcrEngine = if (dataOnly) DataOnlyOcr() else OnnxOcrEngine(warn = { text, error -> AppLogger.w("OcrEngine", text, error) })
    private val scoreSidecar = if (dataOnly) null else RunScoreSidecar(
        save = { id, score ->
            handleSidecarSettledScore(id, score, runHistory, labyrinthEntryRecognitionSession, log)
        },
        notice = { log.add(it) },
        minFrameSpanMillis = 250L,
    )

    private val sharedIdentity = MutableStateFlow<Pair<String, String>?>(null)
    private val sharedHistoryEvents = Channel<Unit>(Channel.CONFLATED)
    private val pendingRecords = linkedMapOf<String, Pair<DesktopRunRecord, Boolean>>()
    private val historySync = Mutex()
    private val sharedHistoryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sharedHistoryForwarder by lazy {
        sharedHistoryScope.launch {
            sharedIdentity.filterNotNull().first()
            for (signal in sharedHistoryEvents) {
                try { flushSharedRecords() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* The flush reported the failure; retry on the next update. */ }
            }
        }
    }

    private fun queueSharedRecord(record: DesktopRunRecord, scoreOnly: Boolean) {
        if (sharedData == null) return
        synchronized(pendingRecords) {
            val previous = pendingRecords.remove(record.id)
            pendingRecords[record.id] = record to (scoreOnly && previous?.second != false)
            // Mirror the local history's 5000-record retention while disconnected.
            if (pendingRecords.size > 5000) pendingRecords.remove(pendingRecords.keys.first())
        }
        sharedHistoryEvents.trySend(Unit)
    }

    val runHistory by lazy {
        RunHistoryStore(dataDirectory, ::addNotice, decorate = { record ->
            if (sharedData == null) record else record.copy(deviceId = record.deviceId ?: sharedIdentity.value?.first,
                deviceName = record.deviceName ?: sharedIdentity.value?.second,
                accountId = record.accountId ?: labyrinthController.uiState.value.selectedAccount?.id)
        }, onRecord = { queueSharedRecord(it, scoreOnly = false) },
            onScoreRecord = { queueSharedRecord(it, scoreOnly = true) })
    }
    private val strategyRevisionState = MutableStateFlow<Long?>(null)
    val strategyRevision = strategyRevisionState.asStateFlow()
    private val sharedRerollCache = SharedRerollCache()
    private var cachedMaterial: com.landosol.toolbox.protocol.bilibili.AccountLoginMaterial? = null
    private var cachedMaterialGeneration = 0L
    @Volatile private var sharedRoleCatalogDatabase: File? = null

    internal val accountRoleBlockStore by lazy {
        check(sharedData == null) { "共享角色配置由数据服务管理" }
        AccountRoleBlockStore(dataDirectory,
            databaseFile = { labyrinthCnDatabaseRepository.currentDatabaseFile() },
            databaseVersion = ::localRoleCatalogDatabaseVersion,
            onRecovered = { addNotice("账号角色配置损坏，原文件已备份为 ${it.fileName}") },
        )
    }

    private fun localRoleCatalogDatabaseVersion(): String? =
        try { labyrinthCnDatabaseRepository.currentMetadata()?.version }
        catch (_: java.io.IOException) { null }
        catch (_: IllegalArgumentException) { null }

    private class RoleBlockBinding(val accountId: Long, val generation: Long, val server: GameServer)
    private data class RoleBlockCache(
        val binding: RoleBlockBinding,
        val policy: LabyrinthAccountBlockPolicy,
        val summary: AccountRoleBlockSnapshotSummary,
    )

    private val roleBlockLock = Any()
    @Volatile private var roleBlockCache: RoleBlockCache? = null

    fun currentAccountRoleBlockPolicy(accountId: Long?): LabyrinthAccountBlockPolicy =
        roleBlockCache?.takeIf { accountId != null && it.binding.accountId == accountId }?.policy
            ?: LabyrinthAccountBlockPolicy.EMPTY

    fun currentAccountRoleBlockSummary(): AccountRoleBlockSnapshotSummary? = roleBlockCache?.summary

    internal fun clearAccountRoleBlockCache() = synchronized(roleBlockLock) { roleBlockCache = null }

    private fun seedAccountRoleBlock(
        summary: AccountRoleBlockSnapshotSummary,
        policy: LabyrinthAccountBlockPolicy,
        server: GameServer,
    ) = synchronized(roleBlockLock) {
        val current = roleBlockCache?.takeIf { it.binding.accountId == summary.accountId && it.binding.server == server }
        if (current != null && (summary.identityGeneration < current.binding.generation ||
                (summary.identityGeneration == current.binding.generation && summary.revision < current.summary.revision))) {
            return@synchronized
        }
        val binding = current?.binding?.takeIf { it.generation == summary.identityGeneration }
            ?: RoleBlockBinding(summary.accountId, summary.identityGeneration, server)
        roleBlockCache = RoleBlockCache(binding, policy, summary)
    }

    internal suspend fun prepareLocalAccountRoleBlock(accountId: Long, server: GameServer) {
        check(sharedData == null)
        val snapshot = withContext(Dispatchers.IO) { accountRoleBlockStore.snapshot(accountId) }
        seedAccountRoleBlock(snapshot.summary, snapshot.policy, server)
    }

    private suspend fun refreshAccountRoleBlockForRun(accountId: Long) {
        val binding = roleBlockCache?.binding?.takeIf { it.accountId == accountId }
        val snapshot = sharedData?.loadAccountRoleBlockSnapshot(accountId)
            ?: withContext(Dispatchers.IO) { accountRoleBlockStore.snapshot(accountId) }
        check(snapshot.summary.accountId == accountId) { "角色配置账号不匹配" }
        val server = binding?.server ?: withContext(Dispatchers.IO) {
            val serverId = database.accountDao().getById(accountId)?.serverId
            checkNotNull(serverId?.let(GameServer::fromStorageId)) { "找不到当前账号的服务器，请重新绑定账号" }
        }
        synchronized(roleBlockLock) {
            // The current login material and session still belong to the prepared generation.
            check(binding == null || (roleBlockCache?.binding === binding && binding.generation == snapshot.summary.identityGeneration)) {
                "账号凭证已变更，请重新启动任务以验证账号"
            }
            seedAccountRoleBlock(snapshot.summary, snapshot.policy, server)
        }
    }

    /** Use the same normalized input and blank-password semantics as AccountRepository. */
    internal suspend fun invalidateAccountRoleBlockForEdit(editor: AccountEditorState): Boolean = withContext(Dispatchers.IO) {
        val id = editor.id ?: return@withContext false
        val server = editor.server ?: return@withContext false
        val existing = database.accountDao().getById(id) ?: return@withContext false
        val serverChanged = existing.serverId != server.storageId
        val input = (AccountInputValidator.validate(editor.alias, editor.loginId, editor.password, editor.gameUid,
            passwordRequired = serverChanged, server = server) as? AccountValidationResult.Valid)?.value
            ?: return@withContext false
        val changed = serverChanged || accountRepository.loadLoginMaterial(id).let { material ->
            input.loginId != material.loginId || (input.password.isNotEmpty() && input.password != material.password)
        }
        if (!changed) return@withContext false
        val aliasOwner = database.accountDao().findByAlias(server.storageId, input.alias)
        if (aliasOwner != null && aliasOwner.id != id) return@withContext false
        accountRoleBlockStore.requireReverification(id)
        synchronized(roleBlockLock) {
            if (roleBlockCache?.binding?.accountId == id) roleBlockCache = null
        }
        true
    }

    fun bindSharedRuntime(sessionId: String, name: String) {
        if (sharedData == null) return
        sharedIdentity.value = sessionId to name
        sharedHistoryForwarder
    }

    suspend fun refreshSharedSettings() = withContext(Dispatchers.IO) {
        sharedData?.settings()?.let { global ->
            val current = settings.state.value
            val next = global.copy(lastDevice = current.lastDevice)
            if (next != current) settings.save(next)
        }
        refreshBattleModelStatus()
        Unit
    }

    suspend fun flushSharedRecords() {
        val shared = sharedData ?: return
        val origin = sharedIdentity.value ?: return
        historySync.withLock {
            val batch = synchronized(pendingRecords) { pendingRecords.values.toList() }
            for (pending in batch) {
                val (record, scoreOnly) = pending
                try {
                    shared.putRecord(origin.first, origin.second, record.accountId, record)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    log.add("运行记录尚未同步，已保留本地任务日志：${failure.message}", true)
                    if (!scoreOnly) stopAll("共享数据连接失败，已停止当前设备任务")
                    throw failure
                }
                synchronized(pendingRecords) {
                    if (pendingRecords[record.id] === pending) pendingRecords.remove(record.id)
                }
            }
        }
    }

    /** Install a single shared account projection; credentials and SDK sessions are RAM-only. */
    suspend fun prepareSharedAccount(accountId: Long): SharedTaskData {
        check(!busy) { "请先停止任务，再更新设备的账号快照" }
        val shared = checkNotNull(sharedData) { "当前不是共享数据运行会话" }
        val snapshot = shared.taskData(accountId)
        if (inheritTaskDefaults) {
            ux.preferences.update { it.copy(goals = snapshot.taskDefaults.goals, selectedTask = snapshot.taskDefaults.selectedTask) }
            inheritTaskDefaults = false
        }
        val account = snapshot.account
        check(account.id == accountId) { "共享账号身份不匹配" }
        val key = "shared-account-$accountId"
        val material = com.landosol.toolbox.protocol.bilibili.AccountLoginMaterial(accountId, key, snapshot.loginId, snapshot.password,
            requireNotNull(GameServer.fromStorageId(account.serverId)) { "共享账号服务器无法识别" })
        val previous = cachedMaterial
        val roleSummary = snapshot.accountRoleBlockSummary ?: AccountRoleBlockSnapshotSummary(accountId)
        check(roleSummary.accountId == accountId) { "共享角色配置账号不匹配" }
        if (previous != null && (previous.accountId != accountId || previous.server != material.server ||
                previous.loginId != material.loginId || previous.password != material.password ||
                cachedMaterialGeneration != roleSummary.identityGeneration)) {
            clearAccountRoleBlockCache()
            sessionStore.delete(previous.credentialKey); gameSessionRegistry.delete(previous.accountId)
            credentialStore.delete(previous.credentialKey)
        }
        credentialStore.save(key, AccountCredentials(material.loginId, material.password))
        cachedMaterial = material
        cachedMaterialGeneration = roleSummary.identityGeneration
        sharedRoleCatalogDatabase = snapshot.accountRoleCatalogDatabasePath?.let(::File)
        sharedRerollCache.save(accountId, snapshot.reroll)
        withContext(Dispatchers.IO) {
            val row = AccountEntity(id = accountId, alias = account.alias, serverId = account.serverId, gameUid = account.gameUid,
                credentialKey = key, isSelected = true, createdAt = account.updatedAt, updatedAt = account.updatedAt)
            database.accountDao().bindSharedProjection(row)
            settings.save(snapshot.settings.copy(lastDevice = settings.state.value.lastDevice))
        }
        if (!stoppingState.value) seedAccountRoleBlock(roleSummary, snapshot.accountRoleBlockPolicy, material.server)
        withTimeout(10_000) { labyrinthController.uiState.first { it.selectedAccount?.id == accountId && it.settingsReady } }
        withContext(Dispatchers.Main) {
            if (labyrinthController.uiState.value.rerollSettings() != snapshot.reroll) labyrinthController.saveSettings(snapshot.reroll)
        }
        val effectiveStrategy = snapshot.globalRules?.let { snapshot.strategy.withGlobalRules(it) } ?: snapshot.strategy
        labyrinthStrategySettings.save(effectiveStrategy)
        sharedStrategyIdentity = snapshot.strategyIdentity
        strategyRevisionState.value = snapshot.strategyRevision
        return snapshot
    }

    suspend fun clearSharedBinding() {
        check(sharedData != null && !busy) { "请先停止设备任务" }
        clearAccountRoleBlockCache()
        cachedMaterial?.let { credentialStore.delete(it.credentialKey); sessionStore.delete(it.credentialKey); gameSessionRegistry.delete(it.accountId) }
        cachedMaterial = null
        cachedMaterialGeneration = 0L
        sharedRoleCatalogDatabase = null
        database.accountDao().clearSelection()
        withTimeout(10_000) { labyrinthController.uiState.first { it.selectedAccount == null } }
        sharedStrategyIdentity = null
        taskStrategy = null
        strategyRevisionState.value = null
    }
    val resolutionGuard = VisualResolutionGuard(device)
    private val actionDevice: DeviceService = ResolutionGuardedDevice(device, resolutionGuard)
    val deviceConnection = DeviceConnectionActions(device, { settings.state.value.adbPath }, { log.add(it, true) })
    private val previewState = MutableStateFlow<CapturePixels?>(null)
    private val previewLock = Any()
    private val previewDemand = MutableStateFlow(true)
    private val previewRequested get() = previewDemand.value
    @Volatile private var lastCapturedFrameMillis = 0L
    @Volatile private var lastObservedPageState: com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState? = null
    val preview = previewState.asStateFlow()

    private fun isFastCaptureActive(): Boolean {
        val ready = (device.state.value as? DeviceConnectionState.Ready)?.device ?: return false
        if (ready.selectedMode.isRenderer) return true
        val p95 = ready.timing.firstOrNull { it.mode == ready.selectedMode }?.p95Millis ?: return false
        return p95 in 1L..60L
    }

    private fun adaptiveCaptureIntervalMillis(): Long {
        if (CaptureFrameBus.currentOwner() == null) {
            lastObservedPageState = null
            return 350L
        }
        val activeSession = automationSessionManager.currentSnapshot()
        val activeMode = activeSession?.mode
        if (activeMode != null && activeMode != com.landosol.toolbox.automation.AutomationMode.LABYRINTH) {
            lastObservedPageState = null
        }
        if (activeSession?.mode == com.landosol.toolbox.automation.AutomationMode.LABYRINTH &&
            !activeSession.dryRun
        ) {
            val target = gamePackageName
            if (target != null && device.foregroundPackage != target) {
                return 500L
            }
        }
        if (lastObservedPageState == com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState.BATTLE_IN_PROGRESS) {
            return 350L
        }
        return if (isFastCaptureActive()) 100L else 250L
    }

    private fun needsCapture(): Boolean {
        if (previewRequested) return true
        if (automationOverlayCoordinator.state.value?.paused == true) return false
        if (CaptureFrameBus.currentOwner() != null) return true
        return when (labyrinthBatchController.state.value?.stage) {
            com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage.INVALIDATING_OLD_CLIENT_SESSION,
            com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage.RUNNING_LABYRINTH -> true
            else -> false
        }
    }

    val captureService = DesktopCaptureService(
        source = { device.capture().let {
            lastCapturedFrameMillis = it.timestampMillis
            // The built-in Raw and PNG decoders allocate each frame; injected devices may reuse buffers.
            CapturePixels(it.width, it.height, it.pixels, it.timestampMillis, ownsPixels = suppliedDevice == null)
        } },
        preview = { synchronized(previewLock) { if (previewRequested) previewState.value = it } },
        onWarning = { log.add(it, true) }, onLost = { stopAll(it) },
        deferFrame = { resolutionGuard.deferTransitionFrame(it.width, it.height) },
        previewEnabled = { previewRequested },
        captureSuspended = { !needsCapture() },
        dispatchSuspended = { automationOverlayCoordinator.state.value?.paused == true },
        targetIntervalMillis = ::adaptiveCaptureIntervalMillis,
        awaitDemand = {
            // Direct frame consumers can register without an overlay or batch state change.
            val owner = flow {
                while (true) {
                    emit(CaptureFrameBus.currentOwner())
                    delay(100)
                }
            }.distinctUntilChanged()
            combine(previewDemand, automationOverlayCoordinator.state, labyrinthBatchController.state, owner) { _, _, _, _ ->
                needsCapture()
            }.first { it }
        },
    )
    fun setPreviewRequested(requested: Boolean) = synchronized(previewLock) {
        previewDemand.value = requested
        if (!requested) previewState.value = null
    }
    private val accountViewModel = lazy { AccountViewModel(accountRepository) }
    val accounts by accountViewModel
    private val diagnostics by lazy { com.landosol.toolbox.labyrinth.debug.LabyrinthRuntimeDiagnostics(context).also { diagnostics ->
        diagnostics.environmentDetails = {
            val ready = (device.state.value as? DeviceConnectionState.Ready)?.device
            buildJsonObject {
                put("connectionState", device.state.value.javaClass.simpleName)
                put("model", ready?.identity?.model ?: "unknown")
                put("width", ready?.width ?: 0)
                put("height", ready?.height ?: 0)
                put("captureMode", ready?.selectedMode?.name ?: "none")
                put("captureRunning", CaptureStateRegistry.isActive())
                put("touchReady", ready?.touchReady ?: false)
                put("awake", ready?.awake ?: false)
                put("foregroundPackage", device.foregroundPackage)
                put("targetPackage", gamePackageName)
                put("lastFrameMillis", lastCapturedFrameMillis)
                put("screenshotP95Millis", ready?.timing?.firstOrNull { it.mode == ready.selectedMode }?.p95Millis ?: 0)
            }
        }
    } }
    val incidentCount: Int get() = diagnosticsRecorder.incidentCount()
    fun exportDiagnosticZip(): ByteArray = diagnosticsRecorder.exportDiagnosticZip()

    data class ReplayExportStats(val episodes: Int, val battleSamples: Int)

    private val replayExport = DesktopReplayExportService(
        dataDirectory = dataDirectory,
        routeDao = { database.labyrinthRouteDao() },
        log = log,
        sessionsDirectory = if (dataOnly) {
            dataDirectory.resolveSibling(dataDirectory.fileName.toString() + "-run-tabs").resolve("sessions")
        } else {
            null
        },
    )

    suspend fun replayStats(): ReplayExportStats = replayExport.replayStats().let {
        ReplayExportStats(it.episodes, it.battleSamples)
    }

    suspend fun exportReplays(target: Path): ReplayExportStats = replayExport.exportReplays(target).let {
        ReplayExportStats(it.episodes, it.battleSamples)
    }
    private var rerollHostJob: Job? = null
    @Volatile private var closed = false
    private val shutdownLock = Mutex()
    private val ocrPort = object : OcrPort {
        override fun submit(width: Int, height: Int, pixels: IntArray, onResult: (String?) -> Unit) =
            ocr.submit(width, height, pixels, OcrMode.AUTO_DETECT, onResult)
        override fun submitDirectLine(width: Int, height: Int, pixels: IntArray, onResult: (String?) -> Unit) =
            ocr.submit(width, height, pixels, OcrMode.SINGLE_LINE_DIRECT, onResult)
        override fun submitBoxes(
            width: Int,
            height: Int,
            pixels: IntArray,
            onResult: (List<com.landosol.toolbox.desktop.shared.OcrRecognizedBox>?) -> Unit,
        ) = ocr.submitBoxes(width, height, pixels) { boxes ->
            onResult(
                boxes?.map { box ->
                    com.landosol.toolbox.desktop.shared.OcrRecognizedBox(
                        left = box.left,
                        top = box.top,
                        right = box.right,
                        bottom = box.bottom,
                        text = box.text,
                        confidence = box.confidence,
                    )
                },
            )
        }
    }
    private val installedServices = DesktopServices(ocrPort, WindowsSecretProtector(), identityStore, captchaHost, AppLogger::snapshot)
    init {
        if (!dataOnly) AppLogger.initialize(dataDirectory.resolve("logs"))
        DesktopBindings.install(installedServices)
    }

    private val databaseUpdateScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + failures)
    private val accountServerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + failures)
    private val appUpdateChecker by lazy { AppUpdateChecker() }
    private val appUpdateState = MutableStateFlow(AppUpdateState())
    val appUpdate: StateFlow<AppUpdateState> = appUpdateState.asStateFlow()
    private val appUpdateLock = Mutex()
    private val promoteUpdateCheckToManual = java.util.concurrent.atomic.AtomicBoolean(false)

    fun requestAppUpdateCheck(manual: Boolean = true) {
        if (closed) return
        if (!manual && !settings.state.value.autoCheckUpdates) return
        if (manual) {
            promoteUpdateCheckToManual.set(true)
            val previous = appUpdateState.value
            if (previous.status != AppUpdateStatus.CHECKING) {
                appUpdateState.value = previous.copy(status = AppUpdateStatus.CHECKING, message = "正在检查更新…")
            }
        }
        if (appUpdateLock.isLocked) return
        databaseUpdateScope.launch {
            performAppUpdateCheck(manual)
        }
    }

    private suspend fun performAppUpdateCheck(manual: Boolean) = appUpdateLock.withLock {
        if (closed) return@withLock
        var isManual = manual || promoteUpdateCheckToManual.getAndSet(false)
        val currentSettings = settings.state.value
        if (!isManual && !currentSettings.autoCheckUpdates) return@withLock
        val previous = appUpdateState.value
        val fallbackState = if (previous.status == AppUpdateStatus.CHECKING) AppUpdateState() else previous
        if (isManual && appUpdateState.value.status != AppUpdateStatus.CHECKING) {
            appUpdateState.value = fallbackState.copy(status = AppUpdateStatus.CHECKING, message = "正在检查更新…")
        }
        val result = try {
            appUpdateChecker.check(
                source = currentSettings.updateSource,
                includePrerelease = currentSettings.includePrereleaseUpdates,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AppUpdateState(
                status = AppUpdateStatus.FAILED,
                message = "更新检查失败：${failure.message ?: failure.javaClass.simpleName}",
                checkedAtMillis = System.currentTimeMillis(),
            )
        }
        isManual = isManual || promoteUpdateCheckToManual.getAndSet(false)
        if (result.status == AppUpdateStatus.FAILED) {
            AppLogger.w(APP_UPDATE_LOG_TAG, result.message ?: "更新检查失败")
            appUpdateState.value = if (isManual) result else fallbackState
        } else {
            AppLogger.i(
                APP_UPDATE_LOG_TAG,
                buildString {
                    append(result.message ?: result.status.name)
                    result.fallbackDetail?.let { append("（回退详情：$it）") }
                },
            )
            appUpdateState.value = result
        }
    }

    private fun start() {
        // First line of every process log, so a diagnostic bundle always names the build it came
        // from even when the interesting part of the run happened much later.
        AppLogger.i(APP_LOG_TAG, "黎明界助手启动：${AppVersion.display}")
        logGameClient()
        // 自动化操作的客户端跟随选中账号的服务器；切换账号即切换目标包。
        accountServerScope.launch {
            accountRepository.observeSelectedServer().collect { server ->
                selectedServer = server
                logGameClient()
            }
        }
        accountServerScope.launch { device.state.collect { state ->
            if (state is DeviceConnectionState.Ready) persistIdentity(state.device)
            else resolutionGuard.disarm(clearStatus = true)
        } }
        diagnostics.start()
        autoRunScope.launch { settings.state.collect { network.setMode(it.networkMode) } }
        autoRunScope.launch {
            combine(CaptureStateRegistry.observe(), labyrinthController.uiState) { capture, state ->
                when { capture is CaptureState.Running -> PowerMode.VISUAL; state.isWorking -> PowerMode.NETWORK; else -> PowerMode.IDLE }
            }.distinctUntilChanged().collect { power.setMode(it) }
        }
        autoRunScope.launch {
            labyrinthController.uiState
                .mapNotNull { it.progress ?: it.message }
                .distinctUntilChanged()
                .collect { message ->
                    val kind = if ("已保留当前开局" in message && "刷到" in message) UserLogKind.KEY else UserLogKind.NORMAL
                    log.add(message, kind = kind)
                }
        }
        autoRunScope.launch {
            automationOverlayCoordinator.state
                .map { presentation -> presentation?.let { Triple(it.sessionId, it.status, it.paused) } }
                .distinctUntilChanged()
                .collect { transition ->
                    if (transition != null) log.add(transition.second)
                }
        }
        if (startupUpdates) databaseUpdateScope.launch {
            when (val result = labyrinthCnDatabaseRepository.updateIfNeeded()) {
                is LabyrinthCnDatabaseUpdateResult.UpToDate ->
                    AppLogger.i(DATABASE_UPDATE_LOG_TAG, "CN database is current: ${result.metadata.version}")
                is LabyrinthCnDatabaseUpdateResult.Updated ->
                    AppLogger.i(DATABASE_UPDATE_LOG_TAG, "CN database updated: ${result.metadata.version}")
                is LabyrinthCnDatabaseUpdateResult.Failed ->
                    AppLogger.w(DATABASE_UPDATE_LOG_TAG, result.reason)
            }
            ux.refreshDatabase()
        }
        if (startupUpdates && dataOnly && settings.state.value.autoCheckUpdates) {
            databaseUpdateScope.launch {
                delay(2_500)
                performAppUpdateCheck(manual = false)
            }
        }
        refreshBattleModelStatus()
        if (dataOnly) {
            autoRunScope.launch { battleModel.observeSharedSettings { refreshBattleModelStatus() } }
        } else {
            startDeviceRuntimeObservers()
        }
    }

    private fun startDeviceRuntimeObservers() {
        autoRunScope.launch {
            device.state.first { it is DeviceConnectionState.Ready }
            ocr.warmUp()
        }
        autoRunScope.launch {
            battleModel.observeRuntimeSettings(labyrinthEntryRecognitionSession.state, taskStarting) {
                refreshBattleModelStatus()
            }
        }
        autoRunScope.launch {
            battleModel.observeRecommendations(labyrinthEntryRecognitionSession.state)
        }
        autoRunScope.launch {
            PathBDecisionLogObserver(log, APP_LOG_TAG).observe(labyrinthEntryRecognitionSession.state)
        }
        autoRunScope.launch {
            var lastPage: LabyrinthEntryPageState? = null
            var lastActionCount = -1
            var lastMessage: String? = null
            var waitingForForeground = false
            labyrinthEntryRecognitionSession.state.collect { state ->
                val page = state.lastResult?.observation?.state
                if (state.running && page != null && page != lastPage) {
                    lastPage = page
                    log.add("页面切换：${page.name}")
                } else if (!state.running) {
                    lastPage = null
                }
                if (state.actionCount > 0 && state.actionCount != lastActionCount) {
                    lastActionCount = state.actionCount
                    val label = state.lastActionLabel?.takeIf { it.isNotBlank() }
                    if (label != null) log.add("执行操作：$label")
                } else if (state.actionCount == 0) {
                    lastActionCount = 0
                }
                val isWaitingForForeground = state.running && !state.paused &&
                    state.message == "游戏不在前台，保持会话并等待返回"
                if (isWaitingForForeground && !waitingForForeground) {
                    waitingForForeground = true
                    val actual = device.foregroundPackage ?: "未检测到"
                    val expected = gamePackageName ?: "未知"
                    log.add(
                        "游戏不在前台（当前前台：$actual，目标：$expected），保持会话并等待返回",
                        kind = UserLogKind.WARNING,
                    )
                } else if (!isWaitingForForeground && waitingForForeground) {
                    waitingForForeground = false
                    val expected = gamePackageName
                    if (state.running && !state.paused && expected != null && device.foregroundPackage == expected) {
                        log.add("游戏已返回前台，恢复识别与执行", kind = UserLogKind.KEY)
                    }
                }
                val message = state.message?.takeIf { it.isNotBlank() }
                if (message != null && message != lastMessage) {
                    lastMessage = message
                    val isError = state.status == LabyrinthEntryRecognitionStatus.ERROR
                    if (isError || state.status == LabyrinthEntryRecognitionStatus.STOPPED) {
                        log.add(message, error = isError)
                    }
                } else if (message == null) {
                    lastMessage = null
                }
            }
        }
    }

    private fun logGameClient() {
        val selected = selectedServer
        AppLogger.i(
            APP_LOG_TAG,
            "游戏客户端：${gameClientResolution}；选中账号服务器=$selected；" +
                "APP-VER=${gameClientVersionName ?: "未知"}；登录模式=" +
                when (selected) {
                    SelectedAccountServer.NoAccount -> "未选账号"
                    is SelectedAccountServer.Unknown -> "服务器未知，不登录"
                    is SelectedAccountServer.Known ->
                        if (selected.server.isChannelServer) "渠道服凭据直通（账号=uid，密码=access_key）"
                        else "B 服 SDK 登录"
                },
        )
    }

    val automationSessionManager by lazy { AutomationSessionManager() }
    val taskHost = DesktopTaskHost()
    val automationOverlayCoordinator by lazy {
        AutomationOverlayCoordinator(taskHost)
    }
    @Volatile
    private var selectedServer: SelectedAccountServer = SelectedAccountServer.NoAccount

    private val installedGamePackages get() = identityStore.current()?.packages?.keys.orEmpty()

    val gameClientResolution: GameClientResolution
        get() = GameClientResolver.resolve(selectedServer, installedGamePackages)

    val selectedGameServer: GameServer?
        get() = (gameClientResolution as? GameClientResolution.Available)?.server

    private fun channelLoginPromptAssistant(logTag: String) =
        com.landosol.toolbox.automation.session.ChannelLoginPromptAssistant(
            screen = DesktopChannelPromptScreen(
                readWindows = { runBlocking(Dispatchers.IO) { device.uiTree().map { ChannelPromptWindow(it.packageName, it.toPromptNode()) } } },
                foreground = { device.foregroundPackage },
                tap = { x, y, pkg -> actionDevice.tap(x, y, pkg) == TouchResult.Completed },
            ),
            rules = { com.landosol.toolbox.automation.session.ChannelLoginPromptRules.forServer(selectedGameServer) },
            trace = { step -> AppLogger.i(logTag, step) },
        )

    private val gamePackageName: String?
        get() = (gameClientResolution as? GameClientResolution.Available)?.server?.packageName

    private val gameClientVersionName get() = gamePackageName?.let { identityStore.current()?.packages?.get(it)?.versionName }

    private val actionTargetPackageName: String
        get() = gamePackageName ?: NO_GAME_CLIENT_SENTINEL

    private val accessibilityActionBackend by lazy {
        DeviceActionBackend(actionDevice) { actionTargetPackageName }
    }
    val automationActionExecutor by lazy {
        SessionBoundActionExecutor(automationSessionManager, accessibilityActionBackend)
    }
    private val labyrinthRoleDecisionData by lazy {
        LabyrinthRoleDecisionDataLoader(context).load()
    }
    internal val accountRoleBlockCharacterNames by lazy {
        (labyrinthRoleDecisionData as? LabyrinthRoleDecisionDataResult.Ready)?.runtime?.document
            ?.characters.orEmpty().associate { it.characterId to it.displayName }
    }
    val labyrinthStrategySettings by lazy {
        DesktopStrategyStore(context, transient = sharedData != null, notice = ::addNotice)
    }
    @Volatile private var sharedStrategyIdentity: com.landosol.toolbox.desktop.app.adapters.storage.StrategyIdentity? = null
    @Volatile private var taskStrategy: com.landosol.toolbox.desktop.app.adapters.storage.StrategyProfile? = null
    val taskStrategyIdentity get() = taskStrategy?.identity
    private fun freezeTaskStrategy() {
        val library = labyrinthStrategySettings.library.value
        val composed = library.active.copy(settings = library.effectiveActiveSettings)
        taskStrategy = if (sharedData == null) composed else sharedStrategyIdentity?.let {
            composed.copy(id = it.id, name = it.name, revision = it.revision)
        }
    }
    suspend fun loadLabyrinthRoleRatings(): List<com.landosol.toolbox.labyrinth.LabyrinthRoleRatingItem> =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val data = labyrinthRoleDecisionData
            val document = (data as? LabyrinthRoleDecisionDataResult.Ready)?.runtime?.document
                ?: error((data as? LabyrinthRoleDecisionDataResult.Unavailable)?.reason ?: "角色资料不可用")
            val icons = try {
                assets.open("resource-packs/cn-bilibili/icons.json").bufferedReader().use {
                    ROLE_RATING_JSON
                        .decodeFromString<com.landosol.toolbox.gamedata.GameIconPackDocument>(it.readText())
                }
            } catch (_: Exception) { null }
            com.landosol.toolbox.labyrinth.labyrinthRoleRatingCatalog(document, icons)
        }
    val labyrinthCnDatabaseRepository by lazy {
        DesktopLabyrinthCnDatabaseRepository(context, onNotice = { log.add(it) })
    }
    private val diagnosticsRecorder: LabyrinthDiagnosticsRecorder by lazy {
        LabyrinthDiagnosticsRecorder(
            runtimeDiagnostics = diagnostics,
            userLogSource = { log.text().encodeToByteArray() },
            traceIdProvider = { latestTraceId },
        ).also { recorder ->
            recorder.attachOcrHealthSource {
                val t = ocr.telemetry()
                mapOf(
                    "status" to ocr.status.value.javaClass.simpleName,
                    "submitted" to t.submitted,
                    "queueDrops" to t.queueDrops,
                    "nullFailures" to t.nullFailures,
                    "consecutiveFailures" to t.consecutiveFailures,
                )
            }
        }
    }

    val labyrinthEntryRecognitionSession: LabyrinthEntryRecognitionSession by lazy {
        val roleDecisionRuntime = (labyrinthRoleDecisionData as? LabyrinthRoleDecisionDataResult.Ready)?.runtime
        val roleDecisionUnavailableReason =
            (labyrinthRoleDecisionData as? LabyrinthRoleDecisionDataResult.Unavailable)?.reason
        val characterAttributes = roleDecisionRuntime?.profiles
            ?.mapValues { (_, profile) -> profile.attribute }
            .orEmpty()
        LabyrinthEntryRecognitionSession(
            kernelRuntime = KernelRuntime(onTraceChanged = { traceId ->
                activeTraceId = traceId
                latestTraceId = traceId
                AppLogger.bindTrace(traceId)
            }),
            onKernelTraceStopped = ::clearRunTrace,
            eventPackProvider = {
                com.landosol.toolbox.labyrinth.kernel.event.EventPackRepository(dataDirectory.resolve("event-packs").toFile()) {
                    com.landosol.toolbox.labyrinth.vision.LabyrinthEventRecognitionDataLoader(context).load().events
                }.loadCompiled()
            },
            journalDirectoryProvider = { dataDirectory.resolve("kernel-journals").toFile() },
            strategyProvider = {
                val settings = taskStrategy?.settings ?: labyrinthStrategySettings.state.value
                val desktopSettings = this.settings.state.value
                com.landosol.toolbox.labyrinth.LabyrinthStrategySnapshot(
                    settings,
                    roleDecisionRuntime?.document?.let { document ->
                        val runtime = com.landosol.toolbox.labyrinth.LabyrinthRoleDecisionDataParser.createRuntime(
                            settings.applyTo(document), settings,
                        )
                        runtime.withBattleValueEstimator(
                            battleModel.select(desktopSettings.battleOnnxEnabled, runtime.battleValueEstimator),
                        )
                    },
                    pathBPlanningEnabled = desktopSettings.pathBPlanningEnabled,
                    battleModelStyle = com.landosol.toolbox.labyrinth.LabyrinthBattleModelStyle.fromStoredName(
                        desktopSettings.battleModelStyle,
                    ),
                )
            },
            rerollRequester = { accountId ->
                // A batch-owned run does not reroll from inside the run: the batch controller
                // receives FailedMaxRetry and performs the reroll itself.
                if (labyrinthBatchController.state.value?.stage ==
                    com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage.RUNNING_LABYRINTH
                ) {
                    true
                } else {
                    labyrinthController.startAfterBattleFailureReroll(accountId)
                }
            },
            runTerminalListener = { event ->
                (event as? com.landosol.toolbox.labyrinth.batch.LabyrinthRunTerminalEvent.Cleared)?.summary
                    ?.let { log.add(it.description(), kind = UserLogKind.KEY) }
                (event as? com.landosol.toolbox.labyrinth.batch.LabyrinthRunTerminalEvent.RetiredScoreTarget)?.reason
                    ?.let { log.add("未达刷分目标撤退：$it", kind = UserLogKind.KEY) }
                labyrinthBatchController.onRunTerminal(event)
            },
            externalRunScoreProvider = { runId, sessionId ->
                val recordId = runId?.let { "run:$it" } ?: "recognition:$sessionId"
                runHistory.scoreFor(recordId)
            },
            rerollSettingsProvider = { accountId ->
                val store: LabyrinthRerollSettingsStore = if (sharedData == null) labyrinthStrategySettings else sharedRerollCache
                accountId?.let(store::load)
            },
            scoreRetireRerollRequester = { accountId, reason ->
                val stage = labyrinthBatchController.state.value?.stage
                if (stage in setOf(
                        com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage.REROLLING,
                        com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage.INVALIDATING_OLD_CLIENT_SESSION,
                        com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage.RUNNING_LABYRINTH,
                        com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage.RECORDING_RESULT,
                    )
                ) {
                    true
                } else {
                    labyrinthController.startAfterScoreTargetRetireReroll(accountId, reason)
                }
            },
            channelPrompts = channelLoginPromptAssistant("LabyrinthEntry"),
            sessionManager = automationSessionManager,
            processorFactory = { finalBossOnly ->
                DesktopLabyrinthEntryFrameProcessor.create(
                    context = context,
                    characterAttributes = characterAttributes,
                    finalBossOnly = {
                        com.landosol.toolbox.labyrinth.LabyrinthBalancedVisionContext.current()?.finalBossOnly ?: finalBossOnly()
                    },
                    skipJoinedCharacters = {
                        com.landosol.toolbox.labyrinth.LabyrinthBalancedVisionContext.current()?.skipJoinedCharacters
                            ?: labyrinthEntryRecognitionSession.skipRoleRewardJoinedRecognition
                    },
                    relicEvidenceVersion = {
                        com.landosol.toolbox.labyrinth.LabyrinthBalancedVisionContext.current()?.relicEvidenceVersion
                            ?: labyrinthEntryRecognitionSession.relicEvidenceVersion
                    },
                    shopEvidenceVersion = {
                        com.landosol.toolbox.labyrinth.LabyrinthBalancedVisionContext.current()?.shopEvidenceVersion
                            ?: labyrinthEntryRecognitionSession.shopEvidenceVersion
                    },
                    relicVerificationMarks = {
                        com.landosol.toolbox.labyrinth.LabyrinthBalancedVisionContext.current()?.relicVerificationMarks
                            ?: labyrinthEntryRecognitionSession.relicVerificationMarks
                    },
                    nodeSearchHint = {
                        val snapshot = com.landosol.toolbox.labyrinth.LabyrinthBalancedVisionContext.current()
                        if (snapshot != null) snapshot.nodeSearchHint else labyrinthEntryRecognitionSession.currentNodeSearchHint()
                    },
                    nodeScanRequested = { labyrinthEntryRecognitionSession.nodeScanRequested() },
                    nodeScanConsumable = { labyrinthEntryRecognitionSession.nodeScanConsumable() },
                    rosterCharacterIds = {
                        com.landosol.toolbox.labyrinth.LabyrinthBalancedVisionContext.current()?.rosterCharacterIds
                            ?: labyrinthEntryRecognitionSession.rosterCharacterIds()
                    },
                    committedBossCharacterIds = labyrinthEntryRecognitionSession::committedBossCharacterIds,
                    readResultScore = false,
                    captureFrameSize = com.landosol.toolbox.automation.capture.CaptureStateRegistry::captureSize,
                    eventChoiceOverrides = labyrinthEntryRecognitionSession.eventChoiceOverridesSnapshot,
                    eventCatalogSource = labyrinthEntryRecognitionSession::eventCatalogFor,
                    readUnknownOptionText = labyrinthEntryRecognitionSession::needsUnknownOptionText,
                    eventCustomizationEnabled = labyrinthEntryRecognitionSession.eventCustomizationEnabledSnapshot,
                    allowInitial1088GeometryRefinement = {
                        val snapshot = com.landosol.toolbox.labyrinth.LabyrinthBalancedVisionContext.current()
                        com.landosol.toolbox.labyrinth.LabyrinthBalancedVisionContext.currentInitial1088RefinementContext()?.allowed
                            ?: snapshot?.allowInitial1088GeometryRefinement
                            ?: labyrinthEntryRecognitionSession.allowInitial1088GeometryRefinement()
                    },
                    allowUnknownDifficultyExOcr = { labyrinthEntryRecognitionSession.isActiveCombatContextEx() },
                    isShopRefreshPending = labyrinthEntryRecognitionSession::isShopRefreshPending,
                    allowEntryRedundancyOcr = labyrinthEntryRecognitionSession::isEntryRedundancyOcrEligible,
                    entryActionGeneration = labyrinthEntryRecognitionSession::entryActionGeneration,
                )::processDesktopFrame
            },
            fastProcessorFactory = {
                com.landosol.toolbox.labyrinth.vision.DesktopLabyrinthFastFrameObserver.create(
                    context, com.landosol.toolbox.automation.capture.CaptureStateRegistry::captureSize,
                )::process
            },
            fastFramePublisher = { fast, state ->
                lastObservedPageState = fast.observation.state
                diagnosticsRecorder.publishFastFrame(fast, state)
            },
            captureStop = { captureService.stop() },
            overlayCoordinator = automationOverlayCoordinator,
            actionExecutor = automationActionExecutor,
            actionsAvailable = ::actionsAvailable,
            actionTargetReady = {
                val target = gamePackageName
                target != null && device.foregroundPackage == target
            },
            actionPlannerFactory = {
                LabyrinthEntryActionPlanner(
                    LabyrinthEntryActionPlannerConfig(
                        manualCharacterSelection = false,
                        requireConfiguredOpeningRoster = true,
                        midRunNodeSelectionMinElapsedMillis = 1_500L,
                    ),
                )
            },
            roleRewardChoicePlanner = roleDecisionRuntime?.rewardChoicePlanner,
            roleRewardChoiceUnavailableReason = roleDecisionUnavailableReason,
            eventChoicePlanner = roleDecisionRuntime?.eventChoicePlanner,
            battleTeamRecommendationPlanner = roleDecisionRuntime?.battleTeamRecommendationPlanner,
            battleTeamRecommendationUnavailableReason = roleDecisionUnavailableReason,
            battleTeamSelectionPlanner = roleDecisionRuntime?.battleTeamSelectionPlanner,
            runStateStore = labyrinthRunStateStore,
            openingRelicCatalog = com.landosol.toolbox.labyrinth.LabyrinthOpeningRelicCatalog(
                com.landosol.toolbox.labyrinth.vision.LabyrinthRelicTemplateLoader(context).loadRelics(),
            ),
            routeLoader = { accountId ->
                accountId?.let { labyrinthRouteStore.loadLatest(it) }
            },
            routeProgressSaver = { accountId, enterId, currentBlockId ->
                labyrinthRouteStore.updateCurrentBlock(accountId, enterId, currentBlockId)
            },
            routeReplanSaver = { accountId, enterId, nodes, currentBlockId ->
                labyrinthRouteStore.updatePlannedRoute(accountId, enterId, nodes, currentBlockId)
            },
            routeExecutionGate = ::validateLabyrinthExecutionForAccount,
            nodeTemplateLoader = { LabyrinthNodeTemplateLoader(context).load() },
            debugFramePublisher = { frame, state, result, presentation ->
                val recordId = if (state.dryRun || state.sessionId == null) null
                    else state.runId?.let { "run:$it" } ?: "recognition:${state.sessionId}"
                scoreSidecar?.observe(recordId, result.observation.state, frame.bitmap, frame.timestampMillis)
                diagnosticsRecorder.publish(
                    bitmap = frame.bitmap,
                    state = state,
                    result = result,
                    presentation = presentation,
                    nowMillis = frame.timestampMillis,
                )
            },
            incidentCapture = { reason, frame, state, result, presentation ->
                diagnosticsRecorder.captureIncident(
                    reason = reason,
                    bitmap = frame.bitmap,
                    state = state,
                    result = result,
                    presentation = presentation,
                    nowMillis = frame.timestampMillis,
                )
            },
            actionScope = recognitionScope,
            gameLauncher = gameLauncher@{
                val target = gamePackageName ?: return@gameLauncher false
                requestGameLaunch(target)
            },
            fastCaptureActive = ::isFastCaptureActive,
            accountBlockPolicyProvider = ::currentAccountRoleBlockPolicy,
        ).also { diagnosticsRecorder.attachKernelEventSource(it.kernelRuntime.log) }
    }

    val database: AppDatabase by lazy { openedDatabase ?: AppDatabase.create(context) }
    val labyrinthRunStateStore by lazy { RoomLabyrinthRunStateStore(database) }
    val labyrinthRouteStore by lazy { RoomLabyrinthRouteStore(database) }
    private val credentialStore: CredentialStore by lazy { if (sharedData == null) EncryptedCredentialStore(context) else InMemoryCredentialStore() }
    private val sessionStore: SdkSessionStore by lazy { if (sharedData == null) EncryptedSdkSessionStore(context) else InMemorySdkSessionStore() }
    val gameSessionRegistry by lazy { InMemoryGameSessionRegistry() }
    private var sdkCache: Triple<DeviceIdentitySnapshot, BilibiliSdkGateway, BilibiliLoginCoordinator>? = null
    @Synchronized private fun sdkPair(): Pair<BilibiliSdkGateway, BilibiliLoginCoordinator> {
        val identity = DesktopBindings.identity()
        val cached = sdkCache
        if (cached != null && cached.first == identity) return cached.second to cached.third
        val gateway = suppliedSdkGateway ?: BilibiliSdkGatewayFactory.create(context)
        val coordinator = BilibiliLoginCoordinator(gateway, sessionStore)
        sdkCache = Triple(identity, gateway, coordinator)
        return gateway to coordinator
    }
    val bilibiliNativeLoginCoordinator: BilibiliNativeLoginCoordinator by lazy {
        BilibiliNativeLoginCoordinator(
            sdkCoordinatorProvider = { sdkPair().second },
            sdkGatewayProvider = { sdkPair().first },
            sessionStore = sessionStore,
            gameGatewayFor = ::gameGatewayFor,
            gameSessionRegistry = gameSessionRegistry,
            onLoginSucceeded = ::onAccountLoginSucceeded,
        )
    }

    private class VerifiedGameSession(
        val binding: RoleBlockBinding?,
        private val delegate: BilibiliGameSession,
        private val guard: () -> Unit,
    ) : BilibiliGameSession {
        override val profile = delegate.profile
        override suspend fun request(path: String, fields: LinkedHashMap<String, Any?>):
            com.landosol.toolbox.protocol.bilibili.GameSessionResult {
            guard()
            return delegate.request(path, fields)
        }
    }

    private suspend fun onAccountLoginSucceeded(accountId: Long, profile: GameAccountProfile, rosterSync: AccountRosterSyncResult?) {
        val session = gameSessionRegistry.read(accountId) as? VerifiedGameSession ?: return
        val binding = session.binding?.takeIf { it.accountId == accountId } ?: return
        writeAccountRosterSync(binding, profile.viewerId, rosterSync ?: AccountRosterSyncResult(AccountRosterSyncStatus.ABSENT))
    }

    private suspend fun writeAccountRosterSync(
        binding: RoleBlockBinding,
        viewerId: Long,
        rosterSync: AccountRosterSyncResult,
    ): Boolean {
        if (roleBlockCache?.binding !== binding) return false
        val value = rosterSync.forRoleBlockWriteback(viewerId)
        val ack = sharedData?.reportAccountRosterSync(binding.accountId, binding.generation, binding.server.storageId,
            viewerId.toString(), value) ?: withContext(Dispatchers.IO) {
            accountRoleBlockStore.reportSync(binding.accountId, binding.generation, binding.server.storageId, viewerId.toString(), value)
        }
        synchronized(roleBlockLock) {
            if (roleBlockCache?.binding === binding && ack.summary.accountId == binding.accountId) {
                seedAccountRoleBlock(ack.summary, ack.policy, binding.server)
            }
        }
        return ack.accepted
    }

    /** A manual refresh either uses the live session or pauses at the same native captcha coordinator. */
    internal suspend fun syncAccountRoster(accountId: Long): AccountCaptchaState? {
        val binding = checkNotNull(roleBlockCache?.binding?.takeIf { it.accountId == accountId }) { "请先绑定账号" }
        val session = gameSessionRegistry.read(accountId)
        if (session != null) {
            authenticatedAccountGuard?.invoke(binding.server, session.profile.viewerId)
            val result = gameGatewayFor(binding.server).fetchAccountRoster(session)
            check(writeAccountRosterSync(binding, session.profile.viewerId, result)) { "账号身份已变更，请重新登录后同步" }
            return null
        }
        val material = accountRepository.loadLoginMaterial(accountId)
        val revision = currentAccountRoleBlockSummary()?.revision
        return finishManualRosterLogin(accountId, revision, bilibiliNativeLoginCoordinator.start(material))
    }

    internal suspend fun resumeAccountRosterCaptcha(accountId: Long, proof: String): AccountCaptchaState? {
        val revision = currentAccountRoleBlockSummary()?.revision
        return finishManualRosterLogin(accountId, revision, bilibiliNativeLoginCoordinator.completeCaptcha(accountId, CaptchaProof.parse(proof)))
    }

    private suspend fun finishManualRosterLogin(
        accountId: Long,
        previousRevision: Long?,
        result: NativeLoginResult,
    ): AccountCaptchaState? = when (result) {
        is NativeLoginResult.Success -> {
            val summary = currentAccountRoleBlockSummary()
            check(summary?.accountId == accountId && summary.revision != previousRevision &&
                !summary.reverificationRequired && summary.activeViewerId == result.profile.viewerId.toString()) {
                "登录成功，角色同步结果未能保存，请重试同步"
            }
            accountRepository.updateGameUid(accountId, result.profile.viewerId.toString())
            null
        }
        is NativeLoginResult.CaptchaRequired -> AccountCaptchaState(
            accountId, labyrinthController.uiState.value.selectedAccount?.alias.orEmpty(), result.challenge,
        )
        is NativeLoginResult.Failure -> error(when (result.kind) {
            LoginFailureKind.InvalidState -> "同步练度的登录验证已失效，请重新同步"
            LoginFailureKind.Rejected -> "同步练度时登录被拒绝，请核对账号凭证后重试"
            LoginFailureKind.Network -> "同步练度时无法连接登录服务，请检查网络后重试"
            LoginFailureKind.Protocol -> "同步练度时登录响应异常，请稍后重试"
        })
    }

    private val gameGateways = ConcurrentHashMap<Pair<GameServer, DeviceIdentitySnapshot>, BilibiliGameGateway>()
    private val suppliedGameGateways = ConcurrentHashMap<GameServer, BilibiliGameGateway>()

    /** Worker control installs its account lease guard before accepting commands. */
    @Volatile
    var authenticatedAccountGuard: ((GameServer, Long) -> Unit)? = null

    private fun gameGatewayFor(server: GameServer): BilibiliGameGateway {
        suppliedGameGateway?.let { supplied -> return suppliedGameGateways.computeIfAbsent(server) { guardedGameGateway(server, supplied(server)) } }
        return gameGateways.computeIfAbsent(server to DesktopBindings.identity()) {
            check(server.packageName in installedGamePackages) {
                "未安装${server.displayName}客户端（${server.packageName}），无法登录该账号"
            }
            val endpoint = if (server.isChannelServer) {
                BilibiliGameGatewayFactory.ChannelEndpoint.CHANNEL_UO
            } else {
                BilibiliGameGatewayFactory.ChannelEndpoint.BILIBILI
            }
            val delegate = BilibiliGameProtocolGateway(
                client = OkHttpClient.Builder()
                    .connectTimeout(20, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .writeTimeout(20, TimeUnit.SECONDS)
                    .callTimeout(60, TimeUnit.SECONDS)
                    .retryOnConnectionFailure(false)
                    .build(),
                bootstrapEndpoint = endpoint.bootstrap.toHttpUrl(),
                profile = DesktopGameProtocolProfileFactory(context, server.packageName, endpoint.resKey, endpoint.platformId).create(),
                npcCatalogProvider = {
                    val sharedFile = sharedRoleCatalogDatabase
                    LabyrinthNpcCatalogLoader.loadWithOptionalSqliteOverlay(
                        sharedFile ?: labyrinthCnDatabaseRepository.currentDatabaseFile(),
                        if (sharedFile == null) localRoleCatalogDatabaseVersion() else null,
                    )
                },
            )
            guardedGameGateway(server, delegate)
        }
    }

    private fun guardedGameGateway(server: GameServer, delegate: BilibiliGameGateway): BilibiliGameGateway =
            object : BilibiliGameGateway {
                override suspend fun loginAndLoadProfile(
                    sdkSession: com.landosol.toolbox.protocol.bilibili.SdkSession,
                    deviceSeed: String,
                    captcha: com.landosol.toolbox.protocol.bilibili.CaptchaSolution?,
                ): com.landosol.toolbox.protocol.bilibili.GameLoginResult {
                    if (sharedData == null && roleBlockCache == null && !stoppingState.value) {
                        database.accountDao().getSelected()?.takeIf { it.serverId == server.storageId }
                            ?.let { prepareLocalAccountRoleBlock(it.id, server) }
                    }
                    // Capture before the request. A late success cannot borrow a newer binding's generation.
                    val binding = roleBlockCache?.binding?.takeIf { it.server == server }
                    val result = delegate.loginAndLoadProfile(sdkSession, deviceSeed, captcha)
                    if (result !is com.landosol.toolbox.protocol.bilibili.GameLoginResult.Success) return result
                    val uid = result.profile.viewerId
                    authenticatedAccountGuard?.invoke(server, uid)
                    return result.copy(session = VerifiedGameSession(binding, result.session) { authenticatedAccountGuard?.invoke(server, uid) })
                }

                override suspend fun fetchAccountRoster(session: BilibiliGameSession): AccountRosterSyncResult =
                    delegate.fetchAccountRoster(session)
            }
    val accountRepository: AccountRepository by lazy {
        AccountRepository(database, credentialStore, sessionStore, gameSessionRegistry,
            onGameUidUpdated = { id, uid ->
                sharedData?.let { shared ->
                    val binding = (gameSessionRegistry.read(id) as? VerifiedGameSession)?.binding
                    if (binding == null) shared.updateGameUid(id, uid)
                    else shared.updateGameUid(id, uid, binding.generation)
                }
            })
    }
    val labyrinthController by lazy {
        com.landosol.toolbox.labyrinth.LabyrinthController(
            accountRepository, gameSessionRegistry, database, { bilibiliNativeLoginCoordinator },
            if (sharedData == null) labyrinthStrategySettings else sharedRerollCache,
            launchForeground = ::startRerollHost,
            shopPlanningPolicy = { useTaskStrategy ->
                val frozen = if (useTaskStrategy) taskStrategy?.settings else null
                (frozen ?: labyrinthStrategySettings.state.value).shopPlanningPolicy()
            },
            scope = mainScope,
            beforeRerollLogin = { accountId, automaticRetire ->
                withContext(Dispatchers.IO) { hardCloseChannelClientBeforeReroll(accountId, automaticRetire) }
            },
            clientClosedForReroll = { gameClientHardCloseLedger.hasPendingClose },
            afterStandaloneReroll = { accountId -> coldStartChannelClientAfterReroll(accountId) },
        )
    }

    private val gameClientHardCloseLedger = com.landosol.toolbox.automation.session.GameClientHardCloseLedger()
    // Retained through reusable-opening validation and its stale-opening reroll fallback;
    // consumed only when the first client synchronization begins, never on later batch cycles.
    @Volatile private var batchPreparedClient: Pair<Long, String>? = null

    private val gameClientHardCloser by lazy {
        com.landosol.toolbox.automation.session.GameClientHardCloser(
            foregroundPackage = { device.foregroundPackage },
            pressHome = { actionDevice.home() },
            killBackgroundProcesses = { packageName -> check(actionDevice.forceStop(packageName)) { "无法强制停止客户端" } },
            canKillOtherApps = true,
            trace = { step -> AppLogger.i(CLIENT_LOG_TAG, step) },
        )
    }

    private suspend fun hardCloseChannelClientBeforeReroll(accountId: Long, automaticRetire: Boolean): String? {
        val batch = labyrinthBatchController.state.value
        val isBatch = batch?.stage in ACTIVE_BATCH_STAGES
        val server = selectedGameServer
        if ((isBatch || batch?.awaitingRunRecovery == true) && batchPreparedClient == (accountId to server?.packageName)) {
            return resolutionGuard.beforeClientReset()
        }
        // A previous reroll's ticket cannot authorize this reroll.
        gameClientHardCloseLedger.clear()
        val actionsReady = actionsAvailable()
        val closesClient = com.landosol.toolbox.automation.session.ChannelSdkTraits.closesClientBeforeReroll(server)
        if (!isBatch && !closesClient && !(automaticRetire && actionsReady)) return null
        if (server == null) return "刷开局前无法确定要大退的游戏客户端"
        val targetPackage = server.packageName
        if (!actionsReady) {
            return "${server.displayName}刷开局前需要先大退游戏，但设备未连接或触控不可用"
        }
        if (!isBatch) {
            try { checkVisualStart(targetPackage) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { return failure.message ?: "截图尺寸检查失败，请到设备页重新检查" }
        }
        resolutionGuard.beforeClientReset()?.let { return it }
        return when (val result = gameClientHardCloser.close(targetPackage)) {
            com.landosol.toolbox.automation.session.GameClientHardCloseResult.KillRequested -> {
                // Only a request: the cold start that follows must still prove the process died.
                gameClientHardCloseLedger.issue(accountId, targetPackage)
                AppLogger.i(CLIENT_LOG_TAG, "刷开局前已请求大退 $targetPackage（账号 $accountId）")
                null
            }
            is com.landosol.toolbox.automation.session.GameClientHardCloseResult.Failed ->
                "${server.displayName}刷开局前大退游戏失败：${result.reason}"
        }
    }

    internal suspend fun requestGameLaunch(
        target: String,
        launcher: DeviceService = actionDevice,
        beforeLaunch: (suspend () -> Boolean)? = null,
    ): Boolean {
        var foreground = device.queryForeground()
        // Window focus can briefly disappear after force-stop or during a launcher transition.
        var retries = 0
        while (foreground.isNullOrBlank() && retries < 12) {
            if (beforeLaunch?.invoke() == false) return false
            delay(250L)
            foreground = device.queryForeground()
            retries++
        }
        val decision = GameClientLaunchGate.decide(target, foreground)
        currentCoroutineContext().ensureActive()
        if (beforeLaunch?.invoke() == false) return false
        return when (decision) {
            GameLaunchDecision.ALREADY_FOREGROUND -> {
                log.add("已确认游戏在前台：$target")
                true
            }
            GameLaunchDecision.BLOCKED -> {
                log.add("无法确认模拟器前台应用，启动请求暂缓", true)
                false
            }
            GameLaunchDecision.LAUNCH_GAME -> launcher.launch(target).also { sent ->
                log.add(if (sent) "已发送游戏启动命令，等待游戏回到前台" else "游戏启动命令发送失败", !sent)
            }
        }
    }

    internal suspend fun relaunchResetClient(): GameClientRelaunchResult {
        val manager = automationSessionManager
        val sessionId = manager.currentSnapshot()?.takeIf { it.mode == AutomationMode.SESSION_RESET }?.id
            ?: return GameClientRelaunchResult.LAUNCH_UNAVAILABLE
        while (true) {
            val session = manager.currentSnapshot()?.takeIf { it.id == sessionId }
                ?: return GameClientRelaunchResult.LAUNCH_UNAVAILABLE
            if (session.paused) {
                delay(250L)
                continue
            }
            val target = gamePackageName ?: return GameClientRelaunchResult.LAUNCH_UNAVAILABLE
            var pausedDuringCheck = false
            val launched = requestGameLaunch(target) {
                val current = manager.currentSnapshot()
                if (current?.id != sessionId) return@requestGameLaunch false
                pausedDuringCheck = current.paused
                !pausedDuringCheck
            }
            if (pausedDuringCheck) continue
            return if (launched) GameClientRelaunchResult.LAUNCH_REQUESTED else GameClientRelaunchResult.LAUNCH_UNAVAILABLE
        }
    }

    private suspend fun checkVisualStart(target: String?, beforeLaunch: suspend () -> Unit = {}) {
        resolutionGuard.checkForStart(target) {
            beforeLaunch()
            requestGameLaunch(it, launcher = device)
        }
    }

    private suspend fun coldStartChannelClientAfterReroll(accountId: Long) {
        val target = gamePackageName
        if (!consumeGameClientHardClosed(accountId, target) || target == null) return
        // The controller publishes the reroll result separately, including exhaustion or cancellation.
        requestGameLaunch(target)
    }

    private fun consumeGameClientHardClosed(accountId: Long?, packageName: String?): Boolean {
        batchPreparedClient = null
        val matched = gameClientHardCloseLedger.consume(accountId, packageName)
        AppLogger.i(CLIENT_LOG_TAG, "大退凭证 账号=$accountId 包=$packageName 有效=$matched")
        return matched
    }

    private suspend fun validateLabyrinthExecutionForAccount(
        accountId: Long?,
    ): LabyrinthExecutionGateResult {
        val id = accountId
            ?: return LabyrinthExecutionGateResult.Blocked("未选择账号，已禁止执行保存路线")
        val route = labyrinthRouteStore.loadLatest(id)
        val checkpoint = com.landosol.toolbox.labyrinth.RoomLabyrinthRerollCheckpointStore(database).load(id)
        // Batch runs always prepare a fresh opening and synchronize the client first. The route
        // gate only needs to verify that the persisted route/checkpoint pair is internally sound.
        return validateLabyrinthExecution(route, checkpoint, top = null)
    }

    val gameSessionResetWorkflow: GameSessionResetWorkflow by lazy {
        val frameTracker = SessionExpiryFrameTracker()
        val presence = AccessibilityForegroundPresenceObserver(
            gamePackageName = { actionTargetPackageName },
            foregroundPackage = { device.foregroundPackage },
            queryLiveForeground = { device.queryForeground() },
        )
        // After a server-side reroll the client still holds the previous run's local state.
        // Tapping 进入黎明界 there opens the unrecognised guild-selection page and never
        // triggers the expiry popup; the bottom 主页 tab requests home data immediately and
        // is rejected by the server, which is the popup we want (labyrinth-full-automation §5.1).
        val terminator = com.landosol.toolbox.automation.session.AnchorTriggerSessionExpiryTerminator(
            onTap = { point ->
                var outcome: Boolean? = null
                while (outcome == null) {
                    val session = automationSessionManager.current()
                        ?.takeIf { it.mode == com.landosol.toolbox.automation.AutomationMode.SESSION_RESET }
                    if (session == null) {
                        outcome = false
                    } else if (session.paused) {
                        kotlinx.coroutines.delay(250L)
                    } else {
                        when (automationActionExecutor.execute(session.id, AutomationAction.Tap(point))) {
                            is com.landosol.toolbox.automation.AutomationActionResult.Executed,
                            is com.landosol.toolbox.automation.AutomationActionResult.DryRun,
                            -> outcome = true
                            com.landosol.toolbox.automation.AutomationActionResult.Paused ->
                                kotlinx.coroutines.delay(250L)
                            else -> outcome = false
                        }
                    }
                }
                outcome
            },
            triggerPoint = { frameTracker.sessionInvalidationTrigger },
            returnTitlePoint = SESSION_RETURN_TITLE_POINT,
            popupVisible = { frameTracker.popupVisible },
            titleReached = { frameTracker.titleReached },
            synchronizedWithoutExpiry = { frameTracker.clientSynchronizedWithoutExpiry },
            frameSize = { frameTracker.frameSize },
            available = ::actionsAvailable,
            returnTitleAnchorPoint = { frameTracker.sessionConfirmAnchorPoint },
            trace = { step -> AppLogger.d("LabyrinthReset", "trigger-terminator $step") },
            isPaused = {
                automationSessionManager.current()?.let {
                    it.mode == com.landosol.toolbox.automation.AutomationMode.SESSION_RESET && it.paused
                } == true || automationOverlayCoordinator.state.value?.paused == true
            },
            isCancelled = {
                automationSessionManager.current()?.mode != com.landosol.toolbox.automation.AutomationMode.SESSION_RESET ||
                    automationOverlayCoordinator.state.value == null
            },
        )
        GameSessionResetWorkflow(
            actionScope = resetScope,
            sessionManager = automationSessionManager,
            backend = CompositeSessionResetBackend(
                terminator = terminator,
                relauncher = Relauncher(::relaunchResetClient),
            ),
            captureActive = CaptureStateRegistry::isActive,
            processorFactory = {
                frameTracker.reset()
                // The reset only needs page/dialog anchors. 2026-09-18 live: with the default
                // map-node scan on, one map frame behind the expiry popup took 6.9 s, the frame
                // tracker saw nothing for 10 s and the terminator timed out on a visible popup.
                val processor = DesktopLabyrinthEntryFrameProcessor.create(
                    context,
                    nodeScanRequested = { false },
                    readSessionExpiryDialog = { gameSessionResetWorkflow.state.value.running },
                    allowEntryRedundancyOcr = gameSessionResetWorkflow::isEntryRedundancyOcrEligible,
                    entryActionGeneration = gameSessionResetWorkflow::entryActionGeneration,
                )
                val processFrame: (CapturedFrame) -> LabyrinthEntryFrameResult = { frame ->
                    frameTracker.trackFrame(frame.bitmap.width, frame.bitmap.height)
                    processor.processDesktopFrame(frame).also(frameTracker::record)
                }
                processFrame
            },
            blockClassifier = { result ->
                if (result.shopRefreshDialog?.isErrorPrompt == true &&
                    result.entryRedundancy?.kind != com.landosol.toolbox.labyrinth.vision.LabyrinthEntryRedundancyKind.DOWNLOAD_RETRY_PROMPT
                ) {
                    SessionBlockKind.RECONNECT_PROMPTED
                } else if (
                    result.entryRedundancy?.kind ==
                        com.landosol.toolbox.labyrinth.vision.LabyrinthEntryRedundancyKind.DOWNLOAD_RETRY_PROMPT &&
                    result.observation.anchorScores[EntryAnchorId.SESSION_RETURN_TITLE] < 0.45
                ) {
                    SessionBlockKind.NONE
                } else {
                    SessionBlockClassifier().classify(
                        scores = result.observation.anchorScores.toSessionBlockScores(),
                        pageTitleScore = result.observation.stateScores[LabyrinthEntryPageState.TITLE_WAITING_TAP] ?: 0.0,
                    )
                }
            },
            overlayCoordinator = automationOverlayCoordinator,
            presence = presence,
            actionExecutor = automationActionExecutor,
            entryActionPlannerFactory = { LabyrinthEntryActionPlanner() },
            channelPrompts = channelLoginPromptAssistant("LabyrinthReset"),
            debugFramePublisher = { frame, resetState, result, presentation ->
                diagnosticsRecorder.publishReset(frame.bitmap, resetState, result, presentation, frame.timestampMillis)
            },
            incidentCapture = { reason, frame, resetState, result, presentation ->
                diagnosticsRecorder.captureResetIncident(
                    reason = reason,
                    bitmap = frame.bitmap,
                    state = resetState,
                    result = result,
                    presentation = presentation,
                    nowMillis = frame.timestampMillis,
                )
            },
        )
    }

    val labyrinthBatchCheckpointStore by lazy {
        com.landosol.toolbox.labyrinth.batch.DesktopLabyrinthBatchCheckpointStore(context)
    }

    val labyrinthBatchController by lazy {
        com.landosol.toolbox.labyrinth.batch.LabyrinthBatchController(
            ports = object : com.landosol.toolbox.labyrinth.batch.LabyrinthBatchPorts {
                override suspend fun reroll(accountId: Long, guildId: Int, difficulty: Int) =
                    labyrinthController.rerollForBatch(accountId, guildId, difficulty)

                override suspend fun verifyReusableOpening(
                    accountId: Long,
                    opening: com.landosol.toolbox.labyrinth.batch.LabyrinthBatchReusableOpening,
                ) = labyrinthController.verifyReusableOpeningForBatch(accountId, opening)

                override suspend fun verifyResumableRun(
                    accountId: Long,
                    opening: com.landosol.toolbox.labyrinth.batch.LabyrinthBatchReusableOpening,
                ) = labyrinthController.verifyResumableRunForBatch(accountId, opening)

                override suspend fun invalidateClientSessionAndReturn(accountId: Long):
                    com.landosol.toolbox.labyrinth.batch.LabyrinthBatchInvalidationResult {
                    fun failure(detail: String) =
                        com.landosol.toolbox.labyrinth.batch.LabyrinthBatchInvalidationResult.Failure(detail).also {
                            log.add("会话重置失败：$detail", kind = UserLogKind.WARNING)
                        }

                    // Spend the ticket before anything can fail, so it never outlives this sync.
                    val targetPackage = gamePackageName
                    val hardClosed = consumeGameClientHardClosed(accountId, targetPackage)
                    if (!CaptureStateRegistry.isActive()) {
                        return failure(
                            "屏幕捕获已停止" + (CaptureStateRegistry.lastStopReason()?.let { "（$it）" } ?: ""),
                        )
                    }
                    if (!hardClosed) {
                        if (targetPackage == null || !actionsAvailable()) {
                            return failure("无法大退游戏：游戏客户端未确定或触控不可用")
                        }
                        resolutionGuard.beforeClientReset()?.let { return failure(it) }
                        val result = gameClientHardCloser.close(targetPackage)
                        if (result is com.landosol.toolbox.automation.session.GameClientHardCloseResult.Failed) {
                            return failure(result.reason)
                        }
                    }
                    return when (val started = gameSessionResetWorkflow.start(clientHardClosed = true)) {
                        is GameSessionResetStartResult.Started -> {
                            val final = gameSessionResetWorkflow.state.first { !it.running }
                            val ok = final.status == GameSessionResetStatus.STOPPED &&
                                final.stage == com.landosol.toolbox.automation.session.GameSessionResetStage.READY_FOR_NEXT_ROUND &&
                                final.lastBlock == SessionBlockKind.NONE
                            if (ok) {
                                com.landosol.toolbox.labyrinth.batch.LabyrinthBatchInvalidationResult.Success(
                                    "hard-close-cold-start",
                                )
                            } else {
                                failure(
                                    "重置流程 ${final.stage.name}/${final.status.name}" +
                                        (final.message?.let { "：$it" } ?: "") +
                                        (final.lastBlock.takeIf { it != SessionBlockKind.NONE }?.let { "，阻塞 $it" } ?: ""),
                                )
                            }
                        }
                        is GameSessionResetStartResult.Blocked ->
                            failure(started.reason)
                        is GameSessionResetStartResult.AlreadyRunning ->
                            failure("会话重置已在运行")
                    }
                }

                override suspend fun startRun(accountId: Long, guildId: Int, runId: String): Boolean {
                    refreshSharedSettings()
                    val result = startLabyrinthRun(accountId, runId)
                    if (result is LabyrinthEntryRecognitionStartResult.Blocked) log.add(result.reason, true)
                    return result is LabyrinthEntryRecognitionStartResult.Started
                }

                override suspend fun stopRun(reason: String) {
                    labyrinthEntryRecognitionSession.stop(reason, releaseCapture = false)
                }

                override suspend fun saveCheckpoint(
                    checkpoint: com.landosol.toolbox.labyrinth.batch.LabyrinthBatchCheckpoint,
                ) = labyrinthBatchCheckpointStore.save(checkpoint)
            },
        ).also { controller ->
            // Surface terminal batch outcomes to UserLog / process.log so halted rerolls are never silent.
            autoRunScope.launch {
                var lastTerminal: Triple<String, com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage, String>? = null
                controller.state.collect { checkpoint ->
                    if (checkpoint == null) {
                        lastTerminal = null
                        return@collect
                    }
                    val stage = checkpoint.stage
                    val detail = checkpoint.message?.takeIf { it.isNotBlank() } ?: stage.name
                    val key = Triple(checkpoint.batchId, stage, detail)
                    if (key == lastTerminal) return@collect
                    when (stage) {
                        com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage.FAILED -> {
                            lastTerminal = key
                            val halt = controller.haltReason.value
                            val summary = batchFailureSummary(detail)
                            AppLogger.w("LabyrinthBatch", "batch=${checkpoint.batchId} stage=FAILED halt=$halt message=$summary")
                            log.add("批量任务已停止：$summary", error = true)
                        }
                        com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage.PAUSED -> {
                            lastTerminal = key
                            val halt = controller.haltReason.value
                            if (halt != com.landosol.toolbox.labyrinth.batch.LabyrinthBatchHaltReason.USER_STOPPED) {
                                AppLogger.w("LabyrinthBatch", "batch=${checkpoint.batchId} stage=PAUSED halt=$halt message=$detail")
                                log.add("批量任务已暂停：$detail", kind = UserLogKind.WARNING)
                            }
                        }
                        com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage.COMPLETED -> {
                            lastTerminal = key
                            log.add("批量任务已完成：$detail", kind = UserLogKind.KEY)
                        }
                        else -> Unit
                    }
                }
            }
            // Environment loss must pause the batch without widening any action (§18).
            autoRunScope.launch {
                CaptureStateRegistry.observe().collect { state ->
                    if (state !is CaptureState.Running && controller.state.value?.stage in ACTIVE_BATCH_STAGES) {
                        controller.haltForEnvironment(
                            com.landosol.toolbox.labyrinth.batch.LabyrinthBatchHaltReason.CAPTURE_LOST,
                            "屏幕捕获已停止" + (CaptureStateRegistry.lastStopReason()?.let { "：$it" } ?: ""),
                        )
                    }
                }
            }
        }
    }

    val labyrinthAutoRunWorkflow by lazy {
        LabyrinthAutoRunWorkflow(
            startRun = { accountId ->
                refreshSharedSettings()
                startLabyrinthRun(accountId) is
                    LabyrinthEntryRecognitionStartResult.Started
            },
            awaitRunFinished = {
                labyrinthEntryRecognitionSession.state.first { it.running }
                val final = labyrinthEntryRecognitionSession.state.first { !it.running }
                if (final.routeProgress?.complete == true) {
                    LabyrinthAutoRunRoundOutcome.Completed
                } else {
                    LabyrinthAutoRunRoundOutcome.Aborted(final.message ?: "路线执行提前结束")
                }
            },
            resetSession = {
                when (gameSessionResetWorkflow.start()) {
                    is GameSessionResetStartResult.Started -> {
                        gameSessionResetWorkflow.state.first { it.running }
                        val final = gameSessionResetWorkflow.state.first { !it.running }
                        final.status == GameSessionResetStatus.STOPPED &&
                            final.stage == com.landosol.toolbox.automation.session.GameSessionResetStage.READY_FOR_NEXT_ROUND &&
                            final.lastBlock == SessionBlockKind.NONE
                    }

                    else -> false
                }
            },
            resetFailureReason = { gameSessionResetWorkflow.state.value.message },
        )
    }

    private val autoRunScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + failures)

    @Volatile
    private var autoRunJob: Job? = null
    private val startLock = Any()
    private val startingState = MutableStateFlow(false)
    val taskStarting = startingState.asStateFlow()
    private val stoppingState = MutableStateFlow(false)
    val taskStopping = stoppingState.asStateFlow()
    private var stopJob: Job? = null

    fun startLabyrinthAutoRun(
        accountId: Long?,
        goals: List<com.landosol.toolbox.labyrinth.batch.LabyrinthBatchGoal>,
        restartKey: String? = null,
    ): Boolean = synchronized(startLock) {
        val id = accountId ?: return false
        if (goals.isEmpty() || stoppingState.value || !actionsAvailable() || ocr.status.value !is OcrEngineStatus.Ready || gameClientResolution !is GameClientResolution.Available) return false
        if (autoRunJob?.isActive == true) return false
        // The launch job ends after start() hands control to the recognition session. The batch
        // stage remains the authoritative lock for the rest of that run.
        if (labyrinthBatchController.state.value?.stage in ACTIVE_BATCH_STAGES) return false
        val ui = labyrinthController.uiState.value
        if (ui.selectedAccount?.id != id || ui.isWorking || ui.captcha != null || labyrinthEntryRecognitionSession.state.value.running) {
            return false
        }
        freezeTaskStrategy()
        val frozenPackage = (gameClientResolution as GameClientResolution.Available).server.packageName
        startingState.value = true
        autoRunJob = autoRunScope.launch {
          try {
            suspend fun verifyBatchClient() {
                val selectedPackage = accountRepository.loadLoginMaterial(id).server.packageName
                check(labyrinthController.uiState.value.selectedAccount?.id == id &&
                    frozenPackage == selectedPackage && gamePackageName == selectedPackage) {
                    "账号服务器与游戏客户端尚未同步，请重新启动批量任务"
                }
            }
            checkVisualStart(frozenPackage, ::verifyBatchClient)
            captureService.start()
            // Only a checked startup can consume the one-shot opening or clear task state.
            resolutionGuard.actionRejection()?.let { error(it) }
            check(ui.settingsReady) { "账号配置尚未加载完成" }
            check(goals.all { goal -> com.landosol.toolbox.labyrinth.LabyrinthRerollOptions.guilds.any { it.guildId == goal.guildId } }) { "请选择有效公会" }
            check(ui.selectedDifficulty in ui.availableDifficulties) { "请选择已解锁的有效难度" }
            check((ui.maxAttempts.toIntOrNull() ?: 0) in 1..com.landosol.toolbox.labyrinth.LabyrinthRerollOptions.MAX_ATTEMPTS) { "最大尝试次数无效" }
            verifyBatchClient()
            // Resolve the interrupted run before closing the game. F5 must never silently abandon it.
            val interrupted = labyrinthBatchController.interruptedRunForStart(id, labyrinthBatchCheckpointStore)
            if (restartKey != null) {
                check(interrupted?.recoveryKey == restartKey) { "待恢复对局已变化，请重新确认是否筛图" }
            }
            val resumeGuildId = interrupted?.takeIf { restartKey == null }?.let { saved ->
                val goal = saved.activeGoal
                check(goal != null && !goal.isSatisfied && goal.guildId == saved.currentGuildId &&
                    (saved.currentEnterId ?: 0L) > 0L) { "暂停对局的公会或对局信息不完整，已保留进度" }
                check(saved.currentDifficulty == ui.selectedDifficulty &&
                    saved.goals.map { it.copy(completedCount = 0, failedCount = 0) } == goals) {
                    "批量目标或难度已变化，请恢复原配置后继续，或明确选择重新筛图"
                }
                goal.guildId
            }
            val targetPackage = frozenPackage
            resolutionGuard.beforeClientReset()?.let { error(it) }
            val wasRunning = prepareBatchClient(actionDevice, targetPackage)
            currentCoroutineContext().ensureActive()
            resolutionGuard.beforeClientReset()?.let { error(it) }
            log.add(if (wasRunning) "批量启动前已关闭 PCR：$targetPackage" else "PCR 未运行，继续准备批量任务：$targetPackage", kind = UserLogKind.KEY)
            gameClientHardCloseLedger.clear()
            gameClientHardCloseLedger.issue(id, targetPackage)
            batchPreparedClient = id to targetPackage
            if (resumeGuildId != null) {
                when (val resumed = labyrinthBatchController.resumePausedRun(id, resumeGuildId, ui.selectedDifficulty)) {
                    LabyrinthBatchResumeRunResult.Resumed -> {
                        log.add("已核对原对局，继续执行公会 $resumeGuildId 的当前进度", kind = UserLogKind.KEY)
                        return@launch
                    }
                    is LabyrinthBatchResumeRunResult.Stale -> error("对局核对未通过，已保留暂停进度：${resumed.reason}")
                    is LabyrinthBatchResumeRunResult.Failed -> error("恢复对局失败，已保留暂停进度：${resumed.reason}")
                }
            }
            val reusableOpening = labyrinthController.consumeReusableOpeningForBatch(
                expectedGuildId = goals.first().guildId,
                expectedDifficulty = ui.selectedDifficulty,
            )
            val batchId = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT).format(java.util.Date())
            check(labyrinthBatchController.start(
                batchId = batchId,
                accountId = id,
                goals = goals,
                difficulty = ui.selectedDifficulty,
                reusableOpening = reusableOpening,
                restartKey = restartKey,
            )) { "批量进度已变化，请重新确认" }
            val settledBatch = labyrinthBatchController.state.value
            if (settledBatch?.stage !in ACTIVE_BATCH_STAGES) {
                resolutionGuard.disarm()
                batchPreparedClient = null
                gameClientHardCloseLedger.clear()
                val stopReason = settledBatch?.message?.takeIf { it.isNotBlank() }?.let { "批量任务未进入执行状态：$it" }
                    ?: "批量任务未进入执行状态"
                captureService.stop(stopReason)
            }
          } catch (cancelled: CancellationException) {
              if (batchPreparedClient != null) gameClientHardCloseLedger.clear()
              resolutionGuard.disarm(); batchPreparedClient = null
              throw cancelled
          }
          catch (failure: Exception) {
              if (batchPreparedClient != null) gameClientHardCloseLedger.clear()
              batchPreparedClient = null
              resolutionGuard.disarm()
              val reason = failure.message ?: "自动执行启动失败"
              log.add(reason, true); labyrinthController.reportMessage(reason); captureService.stop()
          }
          finally { startingState.value = false }
        }
        return true
    }

    fun stopLabyrinthAutoRun() {
        stopAll("用户停止自动执行")
    }

    fun actionsAvailable() = (device.state.value as? DeviceConnectionState.Ready)?.device?.let { it.touchReady && it.awake } == true
    val busy: Boolean get() = startingState.value || stoppingState.value || autoRunJob?.isActive == true || accounts.uiState.value.isWorking || labyrinthBatchController.state.value?.stage in ACTIVE_BATCH_STAGES || labyrinthController.isBusy || labyrinthEntryRecognitionSession.state.value.running || gameSessionResetWorkflow.state.value.running

    suspend fun connectDevice(serial: String, reconnect: Boolean = false) {
        check(!dataOnly) { "请通过设备运行会话连接模拟器" }
        check(!busy) { "请先停止当前任务，再切换设备" }
        deviceConnection.connect(serial.trim(), if (settings.state.value.touchMode == PreferredTouchMode.COMPATIBILITY) TouchMode.Compatibility else TouchMode.MaaTouch,
            reconnect = reconnect, beforeConnect = { resolutionGuard.disarm(clearStatus = true); captureService.stopAndJoin("切换设备") }, onReady = { ready ->
                persistIdentity(ready)
                settings.update { it.copy(lastDevice = ready.serial) }
                log.add("设备已就绪：${ready.label}",kind=UserLogKind.KEY)
            })
        if (device.state.value is DeviceConnectionState.Ready) {
            try { recheckResolution() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { log.add("连接成功，实际截图尺寸待检查：${failure.message}", true) }
        }
    }

    suspend fun checkAdb(): AdbLocation = (device as? ManagedDeviceService)?.prepare()
        ?: checkNotNull(AdbLocator.find(settings.state.value.adbPath, dataDirectory.resolve("tools/platform-tools"))) { "未找到有效 ADB，请检查路径" }

    @Synchronized private fun persistIdentity(ready: DeviceReady) {
        val identity = ready.identity
        val snapshot = DeviceIdentitySnapshot(identity.deviceKey, identity.brand, identity.model, identity.release, identity.sdkInt,
            identity.supportedAbis, identity.androidId, identity.displayWidth, identity.displayHeight,
            identity.packages.mapValues { (_, item) -> GamePackageIdentity(item.versionName, item.versionCode, item.certificateMd5, item.lastUpdateTime) }, identity.capturedAtMillis)
        if (identityStore.current() != snapshot) {
            identityStore.save(snapshot)
            gameGateways.clear(); sdkCache = null
        }
    }

    suspend fun disconnectDevice() { check(!busy) { "请先停止任务" }; resolutionGuard.disarm(clearStatus = true); deviceConnection.disconnect { captureService.stopAndJoin("断开设备") }; previewState.value = null; lastCapturedFrameMillis = 0L }
    suspend fun recheckResolution(): VisualResolutionStatus {
        check(!busy) { "请先停止任务，再重新检查画面尺寸" }
        return resolutionGuard.recheck().also { log.add(it.message, !it.supported) }
    }
    suspend fun startPreview() { captureService.start() }

    private suspend fun startLabyrinthRun(
        accountId: Long?,
        runId: String? = null,
        dryRun: Boolean = false,
    ): LabyrinthEntryRecognitionStartResult {
        if (accountId != null) {
            try {
                refreshAccountRoleBlockForRun(accountId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                return LabyrinthEntryRecognitionStartResult.Blocked("读取本局角色屏蔽设置失败：${failure.message ?: "请重试"}")
            }
        }
        return labyrinthEntryRecognitionSession.start(dryRun, accountId, runId)
    }

    fun startRecognition(dryRun: Boolean): Job = synchronized(startLock) {
        if (busy) { log.add("请先停止当前任务", true); return Job().apply { complete() } }
        freezeTaskStrategy()
        startingState.value = true
        autoRunScope.launch {
        try {
            check(device.state.value is DeviceConnectionState.Ready) { "请先在设备页连接模拟器" }
            check((device.state.value as? DeviceConnectionState.Ready)?.device?.awake == true) { "模拟器屏幕正在休眠，请先手动唤醒，再启动任务" }
            if (!dryRun) checkVisualStart(gamePackageName)
            (device.state.value as? DeviceConnectionState.Ready)?.device?.let(::persistIdentity)
            check(gameClientResolution is GameClientResolution.Available) { "无法确定游戏客户端，请检查账号服务器与模拟器中安装的客户端" }
            check(ocr.status.value is OcrEngineStatus.Ready) { "OCR 尚未就绪，请查看设置与环境" }
            check(dryRun || actionsAvailable()) { "触控服务未就绪，请在设备页重新连接" }
            captureService.start()
            when (val result = startLabyrinthRun(labyrinthController.uiState.value.selectedAccount?.id, dryRun = dryRun)) {
                is LabyrinthEntryRecognitionStartResult.Blocked -> { resolutionGuard.disarm(); log.add(result.reason, true); captureService.stop() }
                else -> Unit
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { resolutionGuard.disarm(); val reason = failure.message ?: "启动失败"; log.add(reason, true); labyrinthController.reportMessage(reason) }
        finally { startingState.value = false }
        }.also { autoRunJob = it }
    }
    private val pauseLock = Mutex()
    suspend fun setTaskPaused(paused: Boolean? = null): Boolean = pauseLock.withLock {
        val current = automationOverlayCoordinator.state.value ?: return@withLock false
        val target = paused ?: !current.paused
        if (current.paused == target) return@withLock true
        automationOverlayCoordinator.setPaused(current.sessionId, target)
    }
    fun pauseTask() { autoRunScope.launch { setTaskPaused(null) } }
    fun stopAll(reason: String = "用户停止任务"): Job = synchronized(startLock) {
        batchPreparedClient = null
        resolutionGuard.disarm()
        stopJob?.takeIf { it.isActive }?.let { return it }
        stoppingState.value = true
        clearAccountRoleBlockCache()
        log.add(reason,kind=UserLogKind.KEY)
        labyrinthController.stopWithReason(reason)
        gameClientHardCloseLedger.clear()
        val starting = autoRunJob
        starting?.cancel()
        autoRunScope.launch {
            try {
                starting?.join()
                // Shutting down the worker must not turn an interrupted run into an explicit F7 stop.
                if (closed) labyrinthBatchController.pause(reason) else labyrinthBatchController.stop(reason)
                gameSessionResetWorkflow.stop(reason)
                labyrinthEntryRecognitionSession.stop(reason)
                labyrinthController.uiState.first { !it.isWorking && it.captcha == null }
            } finally {
                withContext(NonCancellable) { captureService.stopAndJoin(reason) }
                autoRunJob = null
                startingState.value = false
                stoppingState.value = false
            }
        }.also { stopJob = it }
    }
    private fun startRerollHost() {
        val accepted = labyrinthController.startFromService()
        if (rerollHostJob?.isActive == true || (!accepted && !labyrinthController.hasActiveReroll)) return
        rerollHostJob = autoRunScope.launch {
            yield()
            val deadline = MonotonicClock.elapsedRealtime() + (5 * 60 + 55) * 60_000L
            while (labyrinthController.hasActiveReroll) {
                log.add(labyrinthRerollStatusText(labyrinthController.uiState.value))
                if (MonotonicClock.elapsedRealtime() >= deadline) {
                    labyrinthController.stopWithReason("后台运行达到系统/安全时限，已停止；返回应用读取现有开局后继续"); break
                }
                delay(2_000)
            }
        }
    }

    suspend fun shutdown(): Unit = shutdownLock.withLock {
        if (closed) return@withLock
        closed = true
        var firstFailure: Throwable? = null
        suspend fun release(stage: suspend () -> Unit) {
            try {
                stage()
            } catch (failure: Throwable) {
                val first = firstFailure
                if (first == null) firstFailure = failure
                else if (first !== failure) first.addSuppressed(failure)
            }
        }
        release {
            val stopped = withTimeoutOrNull(10_000) {
                stopAll("应用退出").join()
                true
            }
            if (stopped != true) AppLogger.w(APP_LOG_TAG, "等待任务停止超过 10 秒，继续释放桌面资源")
        }
        withContext(NonCancellable) {
            release { activeTraceId?.let(::clearRunTrace) }
            release { deviceConnection.closeAndJoin() }
            release { ux.closeAndJoin() }
            release { scoreSidecar?.closeAndJoin() }
            release { withTimeoutOrNull(5_000) { flushSharedRecords() } }
            release { sharedHistoryScope.cancel() }
            release { if (accountViewModel.isInitialized()) accounts.close() }
            release { databaseUpdateScope.cancel() }
            release { accountServerScope.cancel() }
            release { autoRunScope.cancel() }
            release { mainScope.cancel() }
            release { recognitionScope.cancel() }
            release { resetScope.cancel() }
            release { captureService.close() }
            release { rotationPolicyRegistration.close() }
            release { device.close() }
            release { ocr.close() }
            release { battleModel.close() }
            release { captchaHost.close() }
            release { diagnosticsRecorder.close() }
            release { diagnostics.close() }
            release { database.close() }
            release { power.close() }
            release { network.close() }
            release { DesktopBindings.release(installedServices) }
            release { setPreviewRequested(false) }
            lastCapturedFrameMillis = 0L
            firstFailure?.let { throw it }
        }
    }
    override fun close() { runBlocking { shutdown() } }

    private fun UiNode.toPromptNode(): ChannelPromptNode = ChannelPromptNode(text, description, clickable,
        ChannelPromptBounds(bounds.left, bounds.top, bounds.right, bounds.bottom), children.map { it.toPromptNode() })

    init { start(); ux.start() }

    // 只有登录时会临时转竖屏的渠道才容忍旋转。
    private val rotationPolicyRegistration = CaptureRotationPolicy.register {
        ChannelSdkTraits.toleratesTransientRotation(selectedGameServer)
    }

    private companion object {
        val ROLE_RATING_JSON = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val ACTIVE_BATCH_STAGES = setOf(
            com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage.REROLLING,
            com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage.INVALIDATING_OLD_CLIENT_SESSION,
            com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage.RUNNING_LABYRINTH,
            com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage.RECORDING_RESULT,
        )
        const val APP_LOG_TAG = "LandosolToolbox"
        const val CLIENT_LOG_TAG = "LandosolClient"
        const val DATABASE_UPDATE_LOG_TAG = "LabyrinthCnDatabase"
        const val APP_UPDATE_LOG_TAG = "AppUpdate"

            const val NO_GAME_CLIENT_SENTINEL = "com.landosol.toolbox.no-game-client"
            @Suppress("unused")
        val SESSION_EXPIRY_TRIGGER_POINT = ScreenPoint(1735f, 805f)
            val SESSION_RETURN_TITLE_POINT = ScreenPoint(961f, 739f)
    }
}

internal fun handleSidecarSettledScore(
    recordId: String,
    score: Long,
    runHistory: RunHistoryStore,
    session: LabyrinthEntryRecognitionSession,
    log: UserLog,
) {
    if (score <= 0L) return
    val patchedHistory = runHistory.supplementScore(recordId, score)
    // Always backfill ledger END and live UI even when runHistory queued the score before the row existed.
    session.supplementSettledScoreForRecord(recordId, score)
    if (patchedHistory) {
        log.add("本局分数已补记：$score", kind = UserLogKind.KEY)
    }
}

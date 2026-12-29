package com.landosol.toolbox.desktop.app.control

import com.landosol.toolbox.account.AccountEditorState
import com.landosol.toolbox.account.AccountUiState
import com.landosol.toolbox.desktop.app.DesktopAppGraph
import com.landosol.toolbox.desktop.app.adapters.storage.*
import com.landosol.toolbox.desktop.app.ux.UiTestNoIoDevice
import com.landosol.toolbox.desktop.device.*
import com.landosol.toolbox.desktop.platform.DesktopSettings
import com.landosol.toolbox.desktop.platform.UserResourceLeases
import com.landosol.toolbox.desktop.shared.CapturePixels
import com.landosol.toolbox.desktop.shared.DesktopCaptureService
import com.landosol.toolbox.desktop.shared.DeviceIdentitySnapshot
import com.landosol.toolbox.desktop.shared.GamePackageIdentity
import com.landosol.toolbox.labyrinth.*
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchPorts
import com.landosol.toolbox.protocol.bilibili.*
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import com.landosol.toolbox.protocol.labyrinth.LabyrinthRoute
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Temporary stores and synthetic protocol sessions only. Never connects a device or game server. */
class SharedDataIntegrationTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun roleBlockingRoundTripsFromAnotherJvmAndSurvivesOnlyTheCorrectIdentity() = runBlocking {
        val root = directory.root.toPath().resolve("role-host")
        val host = SharedDataHost.start(root, startupUpdates = false)
        try {
            val editor = AccountEditorState(alias = "role-synthetic", loginId = "synthetic-login", password = "synthetic-password",
                server = GameServer.CN_BILIBILI)
            val id = addAccount(host, editor)
            val client = SharedDataClient(host.endpoint)
            assertEquals(0L, client.taskData(id).accountRoleBlockSummary!!.identityGeneration)

            runFixture(host, RoleBlockRpcFixture::class.java.name, id.toString())

            val original = client.loadAccountRoleBlockDetail(id)
            val rename = editor.copy(id = id, alias = "renamed", password = "", gameUid = "41")
            saveAccount(host, rename)
            assertEquals(41L, client.taskData(id).authenticatedUid)
            assertEquals(original, client.loadAccountRoleBlockDetail(id))
            saveAccount(host, rename.copy(password = "changed-password"))
            val paused = client.taskData(id)
            assertNull(paused.authenticatedUid)
            assertEquals(1L, paused.accountRoleBlockSummary!!.identityGeneration)
            assertTrue(paused.accountRoleBlockSummary.reverificationRequired)
            assertTrue(paused.accountRoleBlockPolicy.blockedCharacterIds.isEmpty())
            val stale = client.reportAccountRosterSync(id, 0, "cn-bilibili", "41", integrationRoster(41, "1003"))
            assertFalse(stale.accepted)
            assertEquals(paused.accountRoleBlockSummary, stale.summary)
            assertTrue(runCatching { client.updateGameUid(id, "41", 0) }.isFailure)

            val absent = AccountRosterSyncResult(AccountRosterSyncStatus.ABSENT)
            val restored = client.reportAccountRosterSync(id, 1, "cn-bilibili", "41", absent)
            assertTrue(restored.accepted)
            assertEquals(original.rosterSummary, client.loadAccountRoleBlockDetail(id).rosterSummary)
            assertEquals(original.policy.blockedCharacterIds, restored.policy.blockedCharacterIds)
            assertTrue(client.reportAccountRosterSync(id, 1, "cn-bilibili", "42", absent).accepted)
            val newIdentity = client.loadAccountRoleBlockDetail(id)
            assertTrue(newIdentity.manualOverrides.isEmpty())
            assertNull(newIdentity.rosterSummary)
            val rejectedSave = runCatching {
                client.updateAccountRoleBlockConfig(id, original.thresholds, original.manualOverrides,
                    restored.summary.identityGeneration, restored.summary.activeNamespace, restored.summary.activeViewerId)
            }.exceptionOrNull()
            assertEquals("账号身份已变更，请重新核对角色屏蔽设置后再保存", rejectedSave?.message)
            assertEquals(newIdentity, client.loadAccountRoleBlockDetail(id))
            saveAccount(host, rename.copy(server = GameServer.CN_XIAOMI, password = "synthetic-access-key"))
            assertNull(client.taskData(id).authenticatedUid)
            assertEquals(2L, client.taskData(id).accountRoleBlockSummary!!.identityGeneration)
            assertFalse(client.reportAccountRosterSync(id, 2, "cn-bilibili", "41", absent).accepted)
            assertTrue(client.reportAccountRosterSync(id, 2, "cn-xiaomi", "41", absent).policy.blockedCharacterIds.isEmpty())

            val file = root.resolve("account-role-blocking/account-$id.json")
            assertTrue(Files.exists(file))
            host.control.request(ControlOps.ACCOUNT_DELETE, buildJsonObject { put("id", id) })
            assertFalse(Files.exists(file))
            assertTrue(runCatching { client.loadAccountRoleBlockDetail(id) }.isFailure)
        } finally { host.shutdown() }
    }

    @Test fun manualSyncWritesBackAndLaterBatchRunsRefreshPolicyWithoutRelogin() = runBlocking {
        val host = SharedDataHost.start(directory.root.toPath().resolve("login-host"), startupUpdates = false)
        try {
            val id = addAccount(host, AccountEditorState(alias = "sync-one", loginId = "fake-sdk-uid",
                password = "fake-access-key", server = GameServer.CN_XIAOMI))
            val other = addAccount(host, AccountEditorState(alias = "sync-two", loginId = "other-sdk-uid",
                password = "fake-access-key", server = GameServer.CN_XIAOMI))
            runFixture(host, RoleBlockWorkerFixture::class.java.name, id.toString(), other.toString(), directory.root.absolutePath)
        } finally { host.shutdown() }
    }

    private fun runFixture(host: SharedDataHost, mainClass: String, vararg args: String) {
        val log = directory.newFile()
        val probe = ProcessBuilder(workerFixtureCommand(mainClass) + args)
            .redirectErrorStream(true).redirectOutput(log).apply {
                environment()[SharedDataEndpoint.PORT_ENV] = host.endpoint.port.toString()
                environment()[SharedDataEndpoint.TOKEN_ENV] = host.endpoint.token
                environment()[SharedDataEndpoint.AUTHORITY_ENV] = host.endpoint.authorityId
            }.start()
        try {
            assertTrue("Roster test child timed out", probe.waitFor(45, TimeUnit.SECONDS))
            assertEquals(log.readText(), 0, probe.exitValue())
        } finally { if (probe.isAlive) probe.destroyForcibly() }
    }

    object RoleBlockWorkerFixture {
        @JvmStatic fun main(args: Array<String>) = runBlocking {
            val id = args[0].toLong()
            val other = args[1].toLong()
            val root = java.nio.file.Path.of(args[2])
            val profile = GameAccountProfile(51, "synthetic", 100, "synthetic")
            val requests = mutableListOf<String>()
            var logins = 0
            val session = object : BilibiliGameSession {
                override val profile = profile
                override suspend fun request(path: String, fields: LinkedHashMap<String, Any?>): GameSessionResult {
                    requests += path
                    check(path == "load/index")
                    return GameSessionResult.Success(mapOf("unit_list" to listOf(mapOf("id" to 100201L, "unit_level" to 95))))
                }
            }
            val gateway = object : BilibiliGameGateway {
                override suspend fun loginAndLoadProfile(
                    sdkSession: SdkSession, deviceSeed: String, captcha: CaptchaSolution?,
                ): GameLoginResult {
                    logins++
                    return GameLoginResult.Success(profile, session, integrationRoster(51))
                }
            }
            val client = SharedDataClient(SharedDataEndpoint.fromEnvironment())
            client.updateAccountRoleBlockConfig(id, AccountRoleAutoBlockThresholds(minLevel = 80), emptyMap())
            val beforeLogin = client.taskData(id)
            var delayedSnapshot: SharedTaskData? = null
            val workerData = object : SharedDataAccess by client {
                override suspend fun taskData(accountId: Long) =
                    delayedSnapshot?.takeIf { it.account.id == accountId } ?: client.taskData(accountId)
            }
            val device = UiTestNoIoDevice()
            val gamePackage = GameServer.CN_XIAOMI.packageName
            val foregroundDevice = object : DeviceService by device {
                override suspend fun queryForeground() = gamePackage
            }
            val graph = DesktopAppGraph(root.resolve("login-worker"), suppliedDevice = foregroundDevice,
                startupUpdates = false, sharedData = workerData, suppliedGameGateway = { gateway })
            val leaseRoot = root.resolve("login-leases")
            val service = GraphControlService(graph, "login-worker", "测试设备", UserResourceLeases(leaseRoot), leaseRoot)
            try {
                service.execute(ControlOps.ACCOUNT_SELECT, buildJsonObject { put("id", id) })
                UserResourceLeases(leaseRoot).acquireAccount("cn-channel", "51").use {
                    assertTrue(runCatching { service.execute(SYNC_ACCOUNT_ROSTER, buildJsonObject {}) }.isFailure)
                    assertNull(client.loadAccountRoleBlockDetail(id).rosterSummary)
                    assertNull(graph.gameSessionRegistry.read(id))
                }
                service.execute(SYNC_ACCOUNT_ROSTER, buildJsonObject {})
                val afterLogin = graph.currentAccountRoleBlockSummary()!!
                assertEquals(2, logins)
                assertTrue(requests.isEmpty())
                assertEquals(setOf("1002"), graph.currentAccountRoleBlockPolicy(id).blockedCharacterIds)
                assertEquals(LabyrinthAccountBlockPolicy.EMPTY, graph.currentAccountRoleBlockPolicy(other))
                assertEquals(afterLogin, ControlSnapshot(service.snapshot(false)).accountRoleBlockSummary)
                delayedSnapshot = beforeLogin
                graph.prepareSharedAccount(id)
                assertEquals(afterLogin, graph.currentAccountRoleBlockSummary())
                assertTrue(graph.currentAccountRoleBlockPolicy(id).isBlocked("1002"))
                delayedSnapshot = null

                service.execute(SYNC_ACCOUNT_ROSTER, buildJsonObject { put("accountId", id) })
                assertEquals(2, logins)
                assertEquals(listOf("load/index"), requests)
                val afterSync = ControlSnapshot(service.snapshot(false)).accountRoleBlockSummary!!
                assertTrue(afterSync.revision > afterLogin.revision)
                assertEquals(0, afterSync.effectiveBlockedCount)
                assertEquals(afterSync, client.taskData(id).accountRoleBlockSummary)
                assertFalse(service.snapshot(false).getValue("accountRoleBlockSummary").toString().contains("ownedUnits"))

                verifyBatchRolePolicyRefresh(graph, device, gamePackage, client, id)
                assertEquals(2, logins)
                assertEquals(listOf("load/index"), requests)

                service.execute(ControlOps.ACCOUNT_SELECT, buildJsonObject { put("id", other) })
                assertEquals(other, graph.currentAccountRoleBlockSummary()!!.accountId)
                assertEquals(LabyrinthAccountBlockPolicy.EMPTY, graph.currentAccountRoleBlockPolicy(id))
                service.execute(ControlOps.ACCOUNT_SELECT, buildJsonObject { put("id", JsonNull) })
                assertNull(ControlSnapshot(service.snapshot(false)).accountRoleBlockSummary)
                service.execute(ControlOps.ACCOUNT_SELECT, buildJsonObject { put("id", id) })
                service.execute(ControlOps.STOP, buildJsonObject {})
                assertNull(ControlSnapshot(service.snapshot(false)).accountRoleBlockSummary)
                assertEquals(LabyrinthAccountBlockPolicy.EMPTY, graph.currentAccountRoleBlockPolicy(id))
            } finally { service.shutdown() }
        }

        private suspend fun verifyBatchRolePolicyRefresh(
            graph: DesktopAppGraph,
            device: UiTestNoIoDevice,
            gamePackage: String,
            client: SharedDataClient,
            id: Long,
        ) {
            val pkg = InstalledPackage(gamePackage, "synthetic", 1, "0".repeat(32), "")
            val identity = DeviceIdentity("fixture", "fixture", "fixture", "12", 31, emptyList(), "", 1280, 720,
                mapOf(gamePackage to pkg), 1)
            device.state.value = DeviceConnectionState.Ready(
                DeviceReady("fixture", "fixture", 1280, 720, emptyList(), CaptureMode.Raw, true, true, identity),
            )
            graph.identityStore.save(DeviceIdentitySnapshot(identity.deviceKey, identity.brand, identity.model, identity.release,
                identity.sdkInt, identity.supportedAbis, identity.androidId, identity.displayWidth, identity.displayHeight,
                mapOf(gamePackage to GamePackageIdentity(pkg.versionName, pkg.versionCode, pkg.certificateMd5, pkg.lastUpdateTime)), 1))
            withTimeout(5_000) { while (graph.selectedGameServer != GameServer.CN_XIAOMI) delay(10) }

            val node = LabyrinthMapNode(1, 1, 1, 10101, 1, null, emptyList(), false)
            val config = LabyrinthRerollConfig(id, 1, 1, maxAttempts = 1, retireExisting = false)
            val route = LabyrinthRoute(11, listOf(node))
            graph.labyrinthRouteStore.save(config, route, attempt = 1, allNodes = route.nodes)
            RoomLabyrinthRerollCheckpointStore(graph.database).save(
                LabyrinthRerollCheckpoint(id, 1, route.enterId, config.guildId, config.difficulty,
                    config.routePolicy, LabyrinthRouteVerdict.TARGET, null, 1),
            )
            val controller = graph.labyrinthBatchController
            val ports = controller.javaClass.getDeclaredField("ports").apply { isAccessible = true }.get(controller) as LabyrinthBatchPorts
            val recognition = graph.labyrinthEntryRecognitionSession
            val policyField = recognition.javaClass.getDeclaredField("activeAccountBlockPolicy").apply { isAccessible = true }
            val session = checkNotNull(graph.gameSessionRegistry.read(id))
            val frame = CapturePixels(1280, 720, IntArray(1280 * 720), 1)
            val capture = DesktopCaptureService(source = { frame }, previewEnabled = { false }, captureSuspended = { true })
            try {
                withTimeout(5_000) { capture.start() }
                assertTrue(graph.log.text(), ports.startRun(id, config.guildId, "round-1"))
                val first = graph.currentAccountRoleBlockPolicy(id)
                assertEquals(first, policyField.get(recognition))
                assertTrue(first.blockedCharacterIds.isEmpty())
                val updated = client.updateAccountRoleBlockConfig(id, AccountRoleAutoBlockThresholds(),
                    mapOf("1002" to AccountRoleManualOverride.FORCE_BLOCK))
                assertEquals(first, policyField.get(recognition))

                ports.stopRun("fixture round finished")
                assertTrue(graph.log.text(), ports.startRun(id, config.guildId, "round-2"))
                assertEquals(updated.policy, policyField.get(recognition))
                assertEquals(updated.summary, graph.currentAccountRoleBlockSummary())
                assertSame(session, graph.gameSessionRegistry.read(id))
            } finally {
                ports.stopRun("fixture finished")
                capture.stopAndJoin("fixture finished")
                capture.close()
                device.state.value = DeviceConnectionState.Disconnected
            }
        }
    }

    private suspend fun saveAccount(host: SharedDataHost, editor: AccountEditorState) {
        host.control.request(ControlOps.ACCOUNT_SAVE, controlArgs("editor" to ControlModelCodec.encode(editor)))
    }

    private suspend fun addAccount(host: SharedDataHost, editor: AccountEditorState): Long {
        saveAccount(host, editor)
        return withTimeout(10_000) {
            host.control.snapshots.first { raw ->
                raw["accounts"]?.let { ControlModelCodec.decode<AccountUiState>(it).accounts.any { it.alias == editor.alias } } == true
            }.getValue("accounts").let { ControlModelCodec.decode<AccountUiState>(it).accounts.single { it.alias == editor.alias }.id }
        }
    }

    @Test fun soleDataOwnerAuthenticatesRpcAndUnifiesAccountsStrategyOptionsAndRecords() = runBlocking {
        val host = SharedDataHost.start(directory.root.toPath().resolve("authority"), startupUpdates = false)
        try {
            val port = host.control
            port.request(ControlOps.ACCOUNT_NEW)
            val editor = AccountEditorState(alias = "shared-synthetic", loginId = "synthetic-login", password = "unused-shared-secret",
                server = GameServer.CN_BILIBILI, gameUid = "99999")
            port.request(ControlOps.ACCOUNT_SAVE, controlArgs("editor" to ControlModelCodec.encode(editor)))
            val document = withTimeout(10_000) { port.snapshots.first { raw ->
                raw["accounts"]?.let { ControlModelCodec.decode<AccountUiState>(it).accounts.isNotEmpty() } == true
            } }
            val id = ControlModelCodec.decode<AccountUiState>(document.getValue("accounts")).accounts.single().id
            assertFalse(document.toString().contains("unused-shared-secret"))
            assertFalse(document.toString().contains(host.endpoint.token))
            val client = SharedDataClient(host.endpoint)
            val first = client.taskData(id)
            assertEquals("unused-shared-secret", first.password)
            assertNull(first.authenticatedUid)

            val strategy = LabyrinthStrategySettings(playerWeight = 61)
            port.request(ControlOps.STRATEGY_SAVE, controlArgs("value" to ControlModelCodec.encode(strategy)))
            val reroll = LabyrinthRerollSettings(difficulty = 2, maxAttempts = "17", rerollUntilFound = false)
            client.saveReroll(id, reroll)
            port.request(ControlOps.PREFS_PATCH, buildJsonObject {
                put("goals", ControlModelCodec.encode(listOf(DesktopGoal(1, 3))))
                put("selectedTask", "REROLL")
            })
            client.updateGameUid(id, "1234567")
            val next = client.taskData(id)
            assertEquals(strategy, next.strategy)
            assertTrue(next.strategyRevision > first.strategyRevision)
            assertEquals(reroll, next.reroll)
            assertEquals(1234567L, next.authenticatedUid)
            assertEquals(listOf(DesktopGoal(1, 3)), next.taskDefaults.goals)
            assertEquals("REROLL", next.taskDefaults.selectedTask)

            val record = DesktopRunRecord("same-batch-id", System.currentTimeMillis(), "shared-synthetic", "离线测试", "目标")
            client.putRecord("device-one", "设备 1", id, record)
            client.putRecord("device-two", "设备 2", id, record)
            val records = withTimeout(10_000) { port.snapshots.first { (it["history"] as? JsonArray)?.size == 2 } }
                .getValue("history").let { ControlModelCodec.decode<List<DesktopRunRecord>>(it) }
            assertEquals(2, records.map { it.id }.distinct().size)
            assertEquals(setOf("device-one", "device-two"), records.map { it.deviceId }.toSet())
            assertTrue(records.all { it.accountId == id })

            assertTrue(runCatching { port.request(ControlOps.START, buildJsonObject { put("task", "REROLL") }) }.isFailure)
            assertTrue(runCatching { SharedDataClient(host.endpoint.copy(token = "invalid-token-value-that-is-long-enough")).taskData(id) }.isFailure)
            port.request(ControlOps.ACCOUNT_SAVE, controlArgs("editor" to ControlModelCodec.encode(editor.copy(id = id, password = "replacement-unused-secret"))))
            assertNull(client.taskData(id).authenticatedUid)
        } finally { host.shutdown() }
    }

    @Test fun globalRulesSaveSyncsViaSharedDataBumpsRevisionAndIsolatesProfileSwitchAndImport() = runBlocking {
        val customGlobal = LabyrinthGlobalRules(
            bossTeamMode = LabyrinthBossTeamMode.SINGLE_TEAM,
            singleBossRetryCountBeforeMulti = 4,
            buyRelics = true,
            refreshShop = false,
            refreshFromArea = 2,
            specialEquipmentMode = LabyrinthSpecialEquipmentMode.AUTO_EQUIP,
            specialEquipmentKinds = setOf(LabyrinthCombatKind.BOSS),
            responseIntervalMillis = RESPONSE_INTERVAL_STANDARD,
        )
        val host = SharedDataHost.start(directory.root.toPath().resolve("global-rules-authority"), startupUpdates = false)
        val hostAuthorityId = host.endpoint.authorityId
        val (accountId, afterImport) = try {
            val port = host.control
            port.request(ControlOps.ACCOUNT_NEW)
            val editor = AccountEditorState(alias = "global-synthetic", loginId = "synthetic-login", password = "unused-shared-secret",
                server = GameServer.CN_BILIBILI, gameUid = "88888")
            port.request(ControlOps.ACCOUNT_SAVE, controlArgs("editor" to ControlModelCodec.encode(editor)))
            val id = withTimeout(10_000) {
                port.snapshots.first { raw -> raw["accounts"]?.let { ControlModelCodec.decode<AccountUiState>(it).accounts.isNotEmpty() } == true }
            }.getValue("accounts").let { ControlModelCodec.decode<AccountUiState>(it).accounts.single().id }

            val client = SharedDataClient(host.endpoint)
            val before = client.taskData(id)

            port.request(ControlOps.GLOBAL_RULES_SAVE, controlArgs("value" to ControlModelCodec.encode(customGlobal)))
            val afterGlobal = client.taskData(id)
            assertEquals(customGlobal, afterGlobal.globalRules)
            assertEquals(customGlobal, afterGlobal.strategy.extractGlobalRules())
            assertTrue(afterGlobal.strategyRevision > before.strategyRevision)

            // Adding and activating a normal-rule profile must preserve saved global rules in composed taskData.
            val secondId = port.request(ControlOps.STRATEGY_ADD, buildJsonObject {
                put("name", "普通规则 B")
                put("value", ControlModelCodec.encode(LabyrinthStrategySettings(playerWeight = 42)))
            }).getValue("id").jsonPrimitive.content
            port.request(ControlOps.STRATEGY_ACTIVATE, buildJsonObject { put("id", secondId) })
            val afterSwitch = client.taskData(id)
            assertEquals(42, afterSwitch.strategy.playerWeight)
            assertEquals(customGlobal, afterSwitch.globalRules)
            assertEquals(customGlobal, afterSwitch.strategy.extractGlobalRules())

            // Importing an LMJ1: code with different global rules must not overwrite host global rules.
            val lmj1 = StrategyShareCodec.encode(StrategyProfile("ext", "导入普通方案", settings = LabyrinthStrategySettings(
                playerWeight = 31, bossTeamMode = LabyrinthBossTeamMode.MULTI_TEAM, refreshShop = true, responseIntervalMillis = RESPONSE_INTERVAL_FAST,
            )))
            val importedId = port.request(ControlOps.STRATEGY_IMPORT, buildJsonObject { put("code", lmj1) }).getValue("id").jsonPrimitive.content
            port.request(ControlOps.STRATEGY_ACTIVATE, buildJsonObject { put("id", importedId) })
            val importedSnapshot = client.taskData(id)
            assertEquals(31, importedSnapshot.strategy.playerWeight)
            assertEquals(customGlobal, importedSnapshot.globalRules)
            assertEquals(customGlobal, importedSnapshot.strategy.extractGlobalRules())
            id to importedSnapshot
        } finally { host.shutdown() }

        // Host has shut down and released per-JVM DesktopBindings; replay its SharedTaskData into a worker graph.
        val replayedSharedData = object : SharedDataAccess {
            override val authorityId = hostAuthorityId
            override suspend fun taskData(accountId: Long) = afterImport
            override suspend fun settings() = afterImport.settings
            override suspend fun updateGameUid(accountId: Long, uid: String) = Unit
            override suspend fun saveReroll(accountId: Long, value: LabyrinthRerollSettings) = Unit
            override suspend fun putRecord(sessionId: String, deviceName: String, accountId: Long?, record: DesktopRunRecord) = Unit
        }
        val workerGraph = DesktopAppGraph(directory.root.toPath().resolve("global-rules-worker"),
            suppliedDevice = UiTestNoIoDevice(), startupUpdates = false, sharedData = replayedSharedData)
        val leaseRoot = directory.root.toPath().resolve("global-rules-leases")
        val workerService = GraphControlService(workerGraph, "worker-1", "设备 1", UserResourceLeases(leaseRoot), leaseRoot)
        try {
            assertTrue(runCatching {
                workerService.execute(ControlOps.GLOBAL_RULES_SAVE, controlArgs("value" to ControlModelCodec.encode(LabyrinthGlobalRules())))
            }.isFailure)
            workerGraph.prepareSharedAccount(accountId)
            assertEquals(31, workerGraph.labyrinthStrategySettings.state.value.playerWeight)
            assertEquals(customGlobal, workerGraph.labyrinthStrategySettings.globalRules.value)
            assertEquals(customGlobal, workerGraph.labyrinthStrategySettings.state.value.extractGlobalRules())
        } finally { workerService.shutdown() }
    }

    @Test fun runtimeUsesMemoryCredentialsAndFreezesStrategyUntilItsNextNormalStart() = runBlocking {
        val shared = SyntheticSharedData()
        val requests = Channel<Unit>(Channel.UNLIMITED)
        val authenticatedProfile = GameAccountProfile(2345678, "synthetic", 100, "synthetic")
        val protocolSession = object : BilibiliGameSession {
            override val profile = authenticatedProfile
            override suspend fun request(path: String, fields: LinkedHashMap<String, Any?>): GameSessionResult {
                requests.send(Unit); awaitCancellation()
            }
        }
        val gateway = object : BilibiliGameGateway {
            override suspend fun loginAndLoadProfile(sdkSession: SdkSession, deviceSeed: String, captcha: CaptchaSolution?) =
                GameLoginResult.Success(authenticatedProfile, protocolSession)
        }
        val data = directory.root.toPath().resolve("runtime")
        val device = UiTestNoIoDevice()
        val graph = DesktopAppGraph(data, suppliedDevice = device, startupUpdates = false, sharedData = shared, suppliedGameGateway = { gateway })
        val leaseRoot = directory.root.toPath().resolve("leases")
        val service = GraphControlService(graph, "runtime-one", "设备 1", UserResourceLeases(leaseRoot), leaseRoot)
        try {
            service.execute(ControlOps.ACCOUNT_SELECT, buildJsonObject { put("id", 5) })
            assertEquals(listOf(DesktopGoal(1, 3)), graph.ux.preferences.state.value.goals)
            assertEquals("REROLL", graph.ux.preferences.state.value.selectedTask)
            service.execute(ControlOps.PREFS_PATCH, buildJsonObject { put("goals", ControlModelCodec.encode(listOf(DesktopGoal(2, 7)))) })
            assertTrue(runCatching { service.execute(ControlOps.STRATEGY_SAVE, controlArgs("value" to ControlModelCodec.encode(LabyrinthStrategySettings()))) }.isFailure)

            service.execute(ControlOps.START, buildJsonObject { put("task", "REROLL"); put("retreatConfirmed", true) })
            withTimeout(10_000) { requests.receive() }
            assertEquals(2345678L, shared.verifiedUid)
            val firstStrategy = graph.labyrinthStrategySettings.state.value
            shared.currentStrategy = firstStrategy.copy(playerWeight = 29); shared.revision = 2
            shared.defaults = shared.defaults.copy(goals = listOf(DesktopGoal(3, 9)))
            assertEquals(firstStrategy, graph.labyrinthStrategySettings.state.value)
            assertEquals(1L, graph.strategyRevision.value)
            service.execute(ControlOps.STOP, JsonObject(emptyMap()))

            service.execute(ControlOps.START, buildJsonObject { put("task", "REROLL"); put("retreatConfirmed", true) })
            withTimeout(10_000) { requests.receive() }
            assertEquals(29, graph.labyrinthStrategySettings.state.value.playerWeight)
            assertEquals(2L, graph.strategyRevision.value)
            assertEquals(listOf(DesktopGoal(2, 7)), graph.ux.preferences.state.value.goals)
            service.execute(ControlOps.STOP, JsonObject(emptyMap()))
            service.execute(ControlOps.ACCOUNT_SELECT, buildJsonObject { put("id", JsonNull) })
            assertNull(graph.labyrinthController.uiState.value.selectedAccount)
            assertEquals(0, device.attemptedIo.get())
            Files.walk(data).use { paths -> assertFalse(paths.anyMatch { it.fileName.toString().contains("credential", ignoreCase = true) || it.fileName.toString().contains("sdk-session", ignoreCase = true) }) }
        } finally { service.shutdown() }
    }

    @Test fun runtimeRebindsReusedAliasWithoutLosingAccountRecords() = runBlocking {
        val shared = SyntheticSharedData()
        val graph = DesktopAppGraph(directory.root.toPath(), suppliedDevice = UiTestNoIoDevice(),
            startupUpdates = false, sharedData = shared)
        try {
            graph.prepareSharedAccount(5)
            val dao = graph.database.accountDao()
            val original = dao.getById(5)!!
            graph.database.seedRelatedRecordsForTest(5)
            dao.insert(original.copy(id = 9, alias = "synthetic（旧绑定 #5）", credentialKey = "synthetic-unused-9", isSelected = false))
            graph.clearSharedBinding()
            shared.updatedAt = 2
            graph.prepareSharedAccount(6)
            assertEquals(6L, dao.getSelected()!!.id)
            assertEquals("synthetic", dao.getSelected()!!.alias)
            assertEquals("synthetic（旧绑定 #5）·", dao.getById(5)!!.alias)
            assertEquals(1, graph.database.labyrinthRouteDao().countForAccount(5))
            assertEquals(1, graph.database.featureProfileDao().countForAccount(5))
            assertEquals(0, graph.database.labyrinthRouteDao().countForAccount(6))

            graph.prepareSharedAccount(5)
            assertEquals(5L, dao.getSelected()!!.id)
            assertEquals("synthetic", dao.getSelected()!!.alias)
            assertEquals(original.createdAt, dao.getSelected()!!.createdAt)
            assertEquals(1, graph.database.labyrinthRouteDao().countForAccount(5))
        } finally { graph.shutdown() }
    }

    @Test fun pendingHistoryKeepsLatestVersionOfEachRecordAndNoticesHaveABoundedTail() = runBlocking {
        val shared = SyntheticSharedData()
        val graph = DesktopAppGraph(directory.root.toPath(), suppliedDevice = UiTestNoIoDevice(),
            startupUpdates = false, sharedData = shared)
        try {
            val first = DesktopRunRecord("first", System.currentTimeMillis(), "a", "task", "goal")
            graph.runHistory.put(first)
            graph.runHistory.put(first.copy(id = "second"))
            graph.runHistory.put(first.copy(result = "完成"))
            graph.bindSharedRuntime("session", "device")
            graph.flushSharedRecords()
            assertEquals(setOf("first", "second"), shared.records.map { it.id }.toSet())
            assertEquals("完成", shared.records.single { it.id == "first" }.result)
            repeat(40) { graph.addNotice("notice $it") }
            assertEquals((8 until 40).map { "notice $it" }, graph.notices.value)
        } finally { graph.shutdown() }
    }

    private class SyntheticSharedData : SharedDataAccess {
        override val authorityId = "synthetic-authority"
        var currentStrategy = LabyrinthStrategySettings(playerWeight = 63)
        var revision = 1L
        var updatedAt = 1L
        var verifiedUid: Long? = null
        var options = LabyrinthRerollSettings()
        var defaults = DesktopPreferences(goals = listOf(DesktopGoal(1, 3)), selectedTask = "REROLL")
        val records = CopyOnWriteArrayList<DesktopRunRecord>()
        override suspend fun taskData(accountId: Long) = SharedTaskData(
            SharedAccountMetadata(accountId, "synthetic", GameServer.CN_XIAOMI.storageId, null, updatedAt), "unused-uid", "unused-memory-secret",
            options, currentStrategy, revision, DesktopSettings(), verifiedUid, defaults)
        override suspend fun settings() = DesktopSettings()
        override suspend fun updateGameUid(accountId: Long, uid: String) { verifiedUid = uid.toLong() }
        override suspend fun saveReroll(accountId: Long, value: LabyrinthRerollSettings) { options = value }
        override suspend fun putRecord(sessionId: String, deviceName: String, accountId: Long?, record: DesktopRunRecord) { records += record }
    }
}

private fun integrationRoster(viewerId: Long, id: String = "1002") = AccountRosterSyncResult(
    AccountRosterSyncStatus.SYNCED,
    AccountRosterSummary(viewerId = viewerId, complete = true, ownedUnits = mapOf(id to AccountOwnedUnitSummary(id, level = 50))),
)

object RoleBlockRpcFixture {
    @JvmStatic fun main(args: Array<String>) = runBlocking {
        val client = SharedDataClient(SharedDataEndpoint.fromEnvironment())
        val id = args.single().toLong()
        val unsynced = client.loadAccountRoleBlockDetail(id).summary
        val sync = client.reportAccountRosterSync(id, 0, "cn-bilibili", "41", integrationRoster(41))
        check(sync.accepted && sync.summary.ownedCount == 1)
        check(sync.summary.activeNamespace == "cn-bilibili")
        check(runCatching {
            client.updateAccountRoleBlockConfig(id, AccountRoleAutoBlockThresholds(), emptyMap(),
                unsynced.identityGeneration, unsynced.activeNamespace, unsynced.activeViewerId)
        }.exceptionOrNull()?.message == "账号身份已变更，请重新核对角色屏蔽设置后再保存")
        val detail = client.updateAccountRoleBlockConfig(id, AccountRoleAutoBlockThresholds(),
            mapOf("1002" to AccountRoleManualOverride.FORCE_BLOCK),
            sync.summary.identityGeneration, sync.summary.activeNamespace, sync.summary.activeViewerId)
        check(detail == client.loadAccountRoleBlockDetail(id))
        check(detail.catalogUnitCount > 0 && detail.evaluation.detailsByCharacterId.getValue("1002").effectiveBlocked)
        check(client.loadAccountEffectiveRoleBlockPolicy(id) == detail.policy)
        val task = client.taskData(id)
        check(task.accountRoleBlockSummary == detail.summary && task.accountRoleBlockPolicy == detail.policy)
    }
}

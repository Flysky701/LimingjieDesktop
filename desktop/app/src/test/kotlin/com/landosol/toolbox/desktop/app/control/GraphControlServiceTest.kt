package com.landosol.toolbox.desktop.app.control

import com.landosol.toolbox.account.AccountEditorState
import com.landosol.toolbox.account.AccountUiState
import com.landosol.toolbox.automation.AutomationSessionId
import com.landosol.toolbox.automation.GameClientResolution
import com.landosol.toolbox.vision.PixelImage
import com.landosol.toolbox.desktop.app.DesktopAppGraph
import com.landosol.toolbox.desktop.app.UserLogKind
import com.landosol.toolbox.desktop.app.UserLogLine
import com.landosol.toolbox.desktop.app.adapters.device.VisualResolutionStatus
import com.landosol.toolbox.desktop.app.adapters.storage.DesktopGoal
import com.landosol.toolbox.desktop.app.adapters.storage.DesktopPreferences
import com.landosol.toolbox.desktop.app.adapters.storage.DesktopRunRecord
import com.landosol.toolbox.desktop.app.adapters.storage.StrategyLibrary
import com.landosol.toolbox.desktop.app.ui.RunConsoleState
import com.landosol.toolbox.desktop.device.*
import com.landosol.toolbox.desktop.ocr.OcrEngineStatus
import com.landosol.toolbox.desktop.platform.DesktopSettings
import com.landosol.toolbox.desktop.platform.AppConfig
import com.landosol.toolbox.desktop.platform.UserResourceLeases
import com.landosol.toolbox.desktop.shared.DeviceIdentitySnapshot
import com.landosol.toolbox.desktop.shared.GamePackageIdentity
import com.landosol.toolbox.gamedata.EventChoiceResource
import com.landosol.toolbox.gamedata.EventResource
import com.landosol.toolbox.labyrinth.*
import com.landosol.toolbox.labyrinth.kernel.event.GameEventCatalogRegistry
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleConfidenceTier
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleModelAssessment
import com.landosol.toolbox.labyrinth.node.NodeClassification
import com.landosol.toolbox.labyrinth.node.NodeColumnKey
import com.landosol.toolbox.labyrinth.node.NodeMatchResult
import com.landosol.toolbox.labyrinth.node.NodeViewportPixels
import com.landosol.toolbox.labyrinth.vision.*
import com.landosol.toolbox.protocol.bilibili.GameServer
import com.landosol.toolbox.protocol.bilibili.BilibiliGameSession
import com.landosol.toolbox.protocol.bilibili.GameAccountProfile
import com.landosol.toolbox.protocol.bilibili.GameSessionResult
import com.landosol.toolbox.protocol.bilibili.GameLoginResult
import com.landosol.toolbox.protocol.bilibili.BilibiliGameGateway
import com.landosol.toolbox.protocol.bilibili.BilibiliSdkGateway
import com.landosol.toolbox.protocol.bilibili.CaptchaChallenge
import com.landosol.toolbox.protocol.bilibili.SdkSession
import com.landosol.toolbox.protocol.bilibili.SdkCaptchaResult
import com.landosol.toolbox.protocol.bilibili.SdkLoginCredentials
import com.landosol.toolbox.protocol.bilibili.SdkLoginResult
import com.landosol.toolbox.protocol.bilibili.CaptchaSolution
import com.landosol.toolbox.account.NormalizedAccountInput
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

/** Synthetic local data only. Device calls fail unless a test explicitly supplies a fake result. */
class GraphControlServiceTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun keySnapshotTailBoundsEscapedLogTextAndKeepsLatestEntriesInOrder() {
        val logs = List(200) { index -> UserLogLine("time", "$index" + "\u0001".repeat(4092),
            false, if (index % 2 == 0) UserLogKind.NORMAL else UserLogKind.KEY) }
        val keys = logs.snapshotTail(100, keyOnly = true)
        assertTrue(keys.sumOf { it.text.length } <= 64 * 1024)
        assertEquals(logs.filter { it.kind == UserLogKind.KEY }.takeLast(keys.size), keys)
        assertEquals(logs.last(), keys.last())
    }

    @Test fun battleAssessmentRoundTripsAndDecodesOlderSnapshots() {
        val old = BattleModelAssessment(BattleConfidenceTier.SAFE, .9, .6, .8, 12, adopted = true)
        val legacy = Json.parseToJsonElement(
            """{"_type":"BattleModelAssessment","tier":"SAFE","pWin":0.9,"winRemTime":0.6,"damageMean":0.8,"evaluatedCandidates":12,"adopted":true}"""
        )
        assertEquals(old, ControlModelCodec.decode<BattleModelAssessment>(legacy))
        val current = old.copy(firstTeamKillProbability = .9, expectedGold = 2600.0, expectedRealTimeSec = 22.5,
            rankingReason = "预计首队击杀率 90%", conservativePWin = .87, pWinEpistemicStd = .08,
            winRemTimeStd = .1, clusterWinProbs = listOf(.9, .8, .7, .6))
        assertEquals(current, ControlModelCodec.decode<BattleModelAssessment>(ControlModelCodec.encode(current)))
    }

    @Test fun generatedSerializersMatchTheConstructorBasedWireFormat() {
        val legacyJson = Json { encodeDefaults = true }
        val goal = DesktopGoal(4, 2, clears = false)
        val config = AppConfig(DesktopSettings(windowY = -10), DesktopPreferences(goals = listOf(goal)), true)
        val strategy = LabyrinthStrategySettings(personalRoleScores = mapOf("_type" to 3),
            openingRosters = mapOf(4 to listOf(listOf("101"))))
        val identity = DeviceIdentitySnapshot("test", "brand", "model", "14", 34, listOf("x86"), "id", 1920, 1080,
            mapOf("_type" to GamePackageIdentity("v", 12, "test")), 15L)
        val reroll = LabyrinthRerollSettings()

        val goalWire = tagged("DesktopGoal", legacyJson.encodeToJsonElement(goal))
        val settingsWire = tagged("DesktopSettings", legacyJson.encodeToJsonElement(config.environment))
        val preferencesWire = tagged("DesktopPreferences", legacyJson.encodeToJsonElement(config.ui),
            "goals" to JsonArray(listOf(goalWire)))
        assertWire(goalWire, goal)
        assertWire(settingsWire, config.environment)
        assertWire(preferencesWire, config.ui)
        assertWire(tagged("AppConfig", legacyJson.encodeToJsonElement(config),
            "environment" to settingsWire, "ui" to preferencesWire), config)
        assertWire(tagged("LabyrinthStrategySettings", legacyJson.encodeToJsonElement(strategy)), strategy)
        val nodePlan = tagged("LabyrinthCustomNodePlan", legacyJson.encodeToJsonElement(reroll.customNodePlan))
        assertWire(tagged("LabyrinthRerollSettings", legacyJson.encodeToJsonElement(reroll),
            "customNodePlan" to nodePlan), reroll)
        val packageInfo = tagged("GamePackageIdentity", legacyJson.encodeToJsonElement(identity.packages.getValue("_type")))
        assertWire(tagged("DeviceIdentitySnapshot", legacyJson.encodeToJsonElement(identity),
            "packages" to JsonObject(mapOf("_type" to packageInfo))), identity)

        val entries = Json.parseToJsonElement("""{"personalRoleScores":[{"_k":"101","_v":4}]}""")
        assertEquals(mapOf("101" to 4), ControlModelCodec.decode<LabyrinthStrategySettings>(entries).personalRoleScores)
    }

    @Test fun compactSnapshotsKeepFullRecordsAvailableAndRefreshFinishedRows() = runBlocking {
        val graph = DesktopAppGraph(directory.root.toPath(), suppliedDevice = NoIoDevice(), startupUpdates = false, dataOnly = true)
        val service = GraphControlService(graph, "compact", "离线测试")
        try {
            val now = System.currentTimeMillis()
            graph.log.add("synthetic-key", kind = UserLogKind.KEY)
            val beforeFlood = service.snapshot(false)
            repeat(60) { i ->
                graph.ux.history.put(com.landosol.toolbox.desktop.app.adapters.storage.DesktopRunRecord(
                    "run-$i", now + i, "synthetic", "test", "test"))
                graph.log.add("synthetic-line-$i")
            }
            val first = service.snapshot(false)
            val unchanged = service.snapshot(false)
            assertEquals(50, first.getValue("history").jsonArray.size)
            assertEquals(60, first.getValue("historyTotal").jsonPrimitive.int)
            assertEquals(50, first.getValue("logs").jsonArray.size)
            val keyLogs = ControlModelCodec.decode<List<UserLogLine>>(first.getValue("keyLogs"))
            assertEquals(UserLogKind.KEY, keyLogs.single { it.text == "synthetic-key" }.kind)
            assertSame(beforeFlood["keyLogs"], first["keyLogs"])
            assertSame(first["history"], unchanged["history"])
            assertSame(first["settings"], unchanged["settings"])
            assertFalse(first.containsKey("crashes"))
            assertEquals(60, service.execute(ControlOps.HISTORY_LOAD, emptyArgs()).getValue("items").jsonArray.size)
            assertEquals(graph.log.lines.value.size, service.execute(ControlOps.LOG_LOAD, emptyArgs()).getValue("items").jsonArray.size)
            // Completion can update an older row without changing list length or the last 50.
            graph.ux.history.finish("run-0", "完成", "合成数据")
            val completed = service.snapshot(false)
            assertEquals(first["history"], completed["history"])
            assertNotEquals(first["historyRevision"], completed["historyRevision"])
            val all = service.execute(ControlOps.HISTORY_LOAD, emptyArgs()).getValue("items").jsonArray
            assertEquals("完成", all.first().jsonObject.getValue("result").jsonPrimitive.content)
        } finally { service.shutdown() }
    }

    @Test fun discoveryFailureCannotBeReturnedAsAValidEmptyInventory() = runBlocking {
        val fake = com.landosol.toolbox.desktop.app.adapters.device.ConnectionFixture()
        val graph = DesktopAppGraph(directory.root.toPath(), suppliedDevice = fake, startupUpdates = false, dataOnly = true)
        val service = GraphControlService(graph, "discovery", "检测")
        try {
            assertEquals(1, service.execute(ControlOps.DEVICE_DISCOVER, emptyArgs()).getValue("devices").jsonArray.size)
            fake.onDiscover = { error("ADB 检测失败") }
            assertEquals("ADB 检测失败", runCatching { service.execute(ControlOps.DEVICE_DISCOVER, emptyArgs()) }.exceptionOrNull()?.message)
            assertTrue(runCatching { service.execute(ControlOps.DEVICE_DISCOVER, buildJsonObject { put("force", false) }) }.isFailure)
            fake.onDiscover = {}
            fake.descriptors = emptyList()
            assertTrue(service.execute(ControlOps.DEVICE_DISCOVER, emptyArgs()).getValue("devices").jsonArray.isEmpty())
        } finally { service.shutdown() }
    }

    @Test fun formsUseOriginalValidationAndSnapshotsNeverPublishEditorPasswords() = runBlocking {
        val fake = NoIoDevice()
        val graph = DesktopAppGraph(directory.root.toPath().resolve("data"), suppliedDevice = fake, startupUpdates = false)
        val runtime = directory.root.toPath().resolve("runtime")
        val leases = UserResourceLeases(runtime)
        val service = GraphControlService(graph, "synthetic-profile", "离线测试", leases, runtime)
        try {
            val earlyGoals = listOf(DesktopGoal(1, 1))
            service.execute(ControlOps.SAVE_SETUP, controlArgs(
                "settings" to ControlModelCodec.encode(LabyrinthRerollSettings()), "goals" to ControlModelCodec.encode(earlyGoals)))
            assertEquals(earlyGoals, graph.ux.preferences.state.value.goals)
            service.execute(ControlOps.ACCOUNT_NEW, emptyArgs())
            val editor = AccountEditorState(alias = "synthetic-account", loginId = "unused-login", password = "synthetic-password-unused",
                server = GameServer.CN_BILIBILI, gameUid = "99999")
            service.execute(ControlOps.ACCOUNT_SAVE, controlArgs("editor" to ControlModelCodec.encode(editor)))
            val row = withTimeout(10_000) { graph.accounts.uiState.first { it.accounts.size == 1 } }.accounts.single()
            service.execute(ControlOps.ACCOUNT_SELECT, controlArgs("id" to JsonPrimitive(row.id)))
            service.execute(ControlOps.ACCOUNT_EDIT, controlArgs("id" to JsonPrimitive(row.id)))
            withContext(Dispatchers.Main) { graph.accounts.updateEditor { it.copy(password = "never-publish-this-draft") } }
            val opened = service.snapshot(false)
            assertFalse(opened.toString().contains("never-publish-this-draft"))
            val accountState = ControlModelCodec.decode<AccountUiState>(opened.getValue("accounts"))
            assertEquals("", accountState.editor?.password)
            assertEquals("unused-login", accountState.editor?.loginId)
            service.execute(ControlOps.ACCOUNT_DISMISS, emptyArgs())

            val strategy = LabyrinthStrategySettings(bossTeamMode = LabyrinthBossTeamMode.SINGLE_TEAM,
                personalRoleScores = mapOf("100101" to 83), specialEquipmentMode = LabyrinthSpecialEquipmentMode.AUTO_EQUIP,
                specialEquipmentKinds = setOf(LabyrinthCombatKind.EX))
            service.execute(ControlOps.STRATEGY_SAVE, controlArgs("value" to ControlModelCodec.encode(strategy)))
            assertEquals(strategy, graph.labyrinthStrategySettings.state.value)
            val invalid = strategy.copy(playerWeight = 101)
            val rejected = runCatching { service.execute(ControlOps.STRATEGY_SAVE, controlArgs("value" to ControlModelCodec.encode(invalid))) }.exceptionOrNull()
            assertNotNull(rejected)
            assertEquals(strategy, graph.labyrinthStrategySettings.state.value)

            val reroll = graph.labyrinthController.uiState.value.rerollSettings().copy(difficulty = 2, maxAttempts = "19", rerollUntilFound = false)
            val goals = listOf(DesktopGoal(1, 2, false))
            service.execute(ControlOps.SAVE_SETUP, controlArgs("settings" to ControlModelCodec.encode(reroll), "goals" to ControlModelCodec.encode(goals)))
            assertEquals(goals, graph.ux.preferences.state.value.goals)
            withTimeout(5_000) { graph.labyrinthController.uiState.first { it.maxAttempts == "19" } }
            val snapshot = service.snapshot(false)
            assertEquals(reroll, ControlModelCodec.decode<RunConsoleState>(snapshot.getValue("console")).task.rerollSettings())
            assertEquals(JsonNull, snapshot["preview"])
            assertFalse(snapshot.getValue("accountVerified").jsonPrimitive.boolean)
            verifyNonEmptyRecognitionSnapshot(service, graph)

            // A manually entered UID is informational; normal task startup no longer requires a manual read.
            assertEquals(0, fake.ioCalls.get())

            // Simulate the gateway's successful authentication callback, without any request.
            graph.authenticatedAccountGuard!!.invoke(GameServer.CN_BILIBILI, 1234567)
            assertThrows(IllegalStateException::class.java) { leases.acquireAccount("cn-bilibili", "1234567") }
            service.execute(ControlOps.STOP, emptyArgs())
            leases.acquireAccount("cn-bilibili", "1234567").close()

            // An authenticated new account can then reach the original protocol workflow.
            // The synthetic session returns one offline failure before any write request.
            val requested = CompletableDeferred<String>()
            graph.gameSessionRegistry.save(row.id, object : BilibiliGameSession {
                override val profile = GameAccountProfile(1234567, "synthetic", 100, "synthetic")
                override suspend fun request(path: String, fields: LinkedHashMap<String, Any?>): GameSessionResult {
                    requested.complete(path)
                    return GameSessionResult.ProtocolFailure("synthetic-protocol-stop")
                }
            })
            service.execute(ControlOps.START, controlArgs("task" to JsonPrimitive("REROLL"), "retreatConfirmed" to JsonPrimitive(true)))
            assertTrue(withTimeout(5_000) { requested.await() }.contains("labyrinth"))
            withTimeout(5_000) { graph.labyrinthController.uiState.first { !it.isWorking && it.message.orEmpty().contains("synthetic-protocol-stop") } }
            service.revokeActions("synthetic disconnect")
            assertNotNull(runCatching { service.execute(ControlOps.ACCOUNT_NEW, emptyArgs()) }.exceptionOrNull())
        } finally { withTimeout(15_000) {
            coroutineScope { listOf(async { service.shutdown() }, async { service.shutdown() }, async { graph.shutdown() }).awaitAll() }
        } }
        assertEquals(0, fake.ioCalls.get())
        assertEquals(1, fake.closeCalls.get())
    }

    @Test fun stopPreemptsAnInFlightDiscoveryInsteadOfWaitingForTheCommandMutex() = runBlocking {
        val fake = NoIoDevice().apply { discoveryMayWait = true }
        val graph = DesktopAppGraph(directory.root.toPath().resolve("data"), suppliedDevice = fake, startupUpdates = false)
        val runtime = directory.root.toPath().resolve("runtime")
        val service = GraphControlService(graph, "stop-profile", "停止测试", UserResourceLeases(runtime), runtime)
        try {
            val pending = async { runCatching { service.execute(ControlOps.DEVICE_DISCOVER, emptyArgs()) } }
            withTimeout(5_000) { fake.discoveryStarted.await() }
            withTimeout(5_000) { service.execute(ControlOps.STOP, emptyArgs()) }
            assertTrue(withTimeout(5_000) { pending.await() }.isFailure)
            assertFalse(graph.busy)
            assertNull(graph.deviceConnection.activity.value)
            assertEquals(1, fake.ioCalls.get())
        } finally { withTimeout(15_000) { service.shutdown() } }
    }

    @Test fun accountRowStartupLockAllowsOtherAccountsAndReleasesOnClose() {
        val runtime = directory.root.toPath().resolve("runtime")
        AccountStartLease.acquire(runtime, "synthetic-authority", 1).use {
            assertThrows(IllegalStateException::class.java) { AccountStartLease.acquire(runtime, "synthetic-authority", 1) }
            AccountStartLease.acquire(runtime, "synthetic-authority", 2).close()
            AccountStartLease.acquire(runtime, "another-authority", 1).close()
        }
        AccountStartLease.acquire(runtime, "synthetic-authority", 1).close()
    }

    @Test fun unknownUidStartsNormallyAndAcquiresUidLeaseAfterAuthenticatedLogin() = runBlocking {
        val runtime = directory.root.toPath().resolve("runtime")
        val data = directory.root.toPath().resolve("normal-start")
        val leases = UserResourceLeases(runtime)
        val requestSeen = CompletableDeferred<Unit>()
        var accountId = 0L
        val authenticatedProfile = GameAccountProfile(7654321, "synthetic-channel", 100, "synthetic")
        val session = object : BilibiliGameSession {
            override val profile = authenticatedProfile
            override suspend fun request(path: String, fields: LinkedHashMap<String, Any?>): GameSessionResult {
                assertThrows(IllegalStateException::class.java) { leases.acquireAccount("cn-channel", "7654321") }
                requestSeen.complete(Unit)
                return GameSessionResult.ProtocolFailure("synthetic-normal-start-stop")
            }
        }
        val gateway = object : BilibiliGameGateway {
            override suspend fun loginAndLoadProfile(sdkSession: SdkSession, deviceSeed: String, captcha: CaptchaSolution?): GameLoginResult {
                assertThrows(IllegalStateException::class.java) { AccountStartLease.acquire(runtime, AccountStartLease.authority(data), accountId) }
                // The UID lease is not guessed from loginId or a manually filled UID.
                leases.acquireAccount("cn-channel", "7654321").close()
                return GameLoginResult.Success(authenticatedProfile, session)
            }
        }
        val fake = NoIoDevice()
        val graph = DesktopAppGraph(data, suppliedDevice = fake, startupUpdates = false, suppliedGameGateway = { gateway })
        val service = GraphControlService(graph, "normal-start", "离线正常启动", leases, runtime)
        try {
            accountId = graph.accountRepository.create(NormalizedAccountInput("synthetic-channel", "unused-uid", "unused-access-key", null, GameServer.CN_XIAOMI))
            withTimeout(10_000) { graph.labyrinthController.uiState.first { it.selectedAccount?.id == accountId && it.settingsReady } }
            service.execute(ControlOps.START, controlArgs("task" to JsonPrimitive("REROLL"), "retreatConfirmed" to JsonPrimitive(true)))
            withTimeout(5_000) { requestSeen.await() }
            withTimeout(5_000) { graph.labyrinthController.uiState.first { !it.isWorking && it.message.orEmpty().contains("synthetic-normal-start-stop") } }
            service.execute(ControlOps.STOP, emptyArgs())
            AccountStartLease.acquire(runtime, AccountStartLease.authority(data), accountId).close()
            leases.acquireAccount("cn-channel", "7654321").close()
            assertEquals(0, fake.ioCalls.get())
        } finally { service.shutdown() }
    }

    @Test fun manualRosterLoginRejectionKeepsBareSidOutOfExceptionsWorkerRepliesAndLogs() = runBlocking {
        val bareSid = "fixture-sdk-response-sid"
        val safeMessage = "同步练度时登录被拒绝，请核对账号凭证后重试"
        val needsCaptcha = AtomicBoolean(false)
        val gateway = object : BilibiliGameGateway {
            override suspend fun loginAndLoadProfile(sdkSession: SdkSession, deviceSeed: String, captcha: CaptchaSolution?) =
                if (needsCaptcha.get() && captcha == null) GameLoginResult.RiskRequired
                else GameLoginResult.SessionRejected("Server rejected values $bareSid")
        }
        val sdk = object : BilibiliSdkGateway {
            override suspend fun login(credentials: SdkLoginCredentials, captcha: CaptchaSolution?) =
                SdkLoginResult.Success(SdkSession("sdk-uid", "synthetic-access-key"))

            override suspend fun startCaptcha() =
                SdkCaptchaResult.Ready(CaptchaChallenge("fixture-gt", "fixture-challenge", "fixture-user", "1"))
        }
        val root = directory.root.toPath()
        val graph = DesktopAppGraph(root.resolve("roster-rejection"), suppliedDevice = NoIoDevice(), startupUpdates = false,
            suppliedGameGateway = { gateway }, suppliedSdkGateway = sdk)
        val leaseRoot = root.resolve("roster-leases")
        val service = GraphControlService(graph, "roster", "离线同步", UserResourceLeases(leaseRoot), leaseRoot)
        try {
            graph.identityStore.save(DeviceIdentitySnapshot("fixture", "fixture", "fixture", "12", 31,
                emptyList(), "", 1280, 720, emptyMap(), 1))
            val accountId = graph.accountRepository.create(
                NormalizedAccountInput("fixture", "fixture-login", "fixture-password", null, GameServer.CN_BILIBILI),
            )
            withTimeout(5_000) { graph.labyrinthController.uiState.first { it.selectedAccount?.id == accountId } }
            val initial = runCatching { service.execute(SYNC_ACCOUNT_ROSTER, emptyArgs()) }.exceptionOrNull()
            assertEquals(safeMessage, initial?.message)
            assertFalse(initial!!.stackTraceToString().contains(bareSid))

            needsCaptcha.set(true)
            assertNotNull(graph.syncAccountRoster(accountId))
            val resumed = runCatching { graph.resumeAccountRosterCaptcha(accountId, "fixture-proof") }.exceptionOrNull()
            assertEquals(safeMessage, resumed?.message)
            assertFalse(resumed!!.stackTraceToString().contains(bareSid))
            needsCaptcha.set(false)

            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                val worker = async(Dispatchers.IO) { runWorkerTransport(server.localPort, "fixture", "roster", "run", service) }
                try {
                    withContext(Dispatchers.IO) {
                        server.soTimeout = 5_000
                        WorkerWire(server.accept().apply { soTimeout = 5_000 }).use { peer ->
                            assertEquals("hello", peer.read().wireString("kind"))
                            peer.write(wireMessage("hello.ok", "roster", "run"))
                            fun request(id: String, op: String): JsonObject {
                                peer.write(wireMessage("request", "roster", "run") { put("requestId", id); put("op", op) })
                                while (true) {
                                    val response = peer.read()
                                    assertFalse(response.toString().contains(bareSid))
                                    if (response.wireString("requestId") == id) return response
                                }
                            }
                            assertEquals(safeMessage, request("initial", SYNC_ACCOUNT_ROSTER).wireString("error"))

                            needsCaptcha.set(true)
                            assertNull(request("captcha", SYNC_ACCOUNT_ROSTER).wireString("error"))
                            val captcha = service.snapshot(false).getValue("captcha").jsonObject
                            val url = URI.create(captcha.getValue("url").jsonPrimitive.content)
                            val proof = HttpRequest.newBuilder(URI.create("${url}/solved"))
                                .header("Origin", "${url.scheme}://${url.authority}")
                                .timeout(Duration.ofSeconds(5))
                                .POST(HttpRequest.BodyPublishers.ofString("fixture-proof"))
                                .build()
                            assertEquals(200, HttpClient.newHttpClient().send(proof, HttpResponse.BodyHandlers.discarding()).statusCode())
                            withTimeout(5_000) { graph.log.lines.first { lines -> lines.any { it.error && it.text == safeMessage } } }
                            assertFalse(graph.log.text().contains(bareSid))
                            assertTrue(request("logs", ControlOps.LOG_LOAD).getValue("result").toString().contains(safeMessage))
                        }
                    }
                } finally {
                    withTimeout(10_000) { worker.await() }
                }
            }
        } finally { service.shutdown() }
    }

    @Test fun saveSetupRejectsAccountMismatchAndControllerRejectionWhilePreservingGoalsOnly() = runBlocking {
        val fake = NoIoDevice()
        val graph = DesktopAppGraph(directory.root.toPath().resolve("save-guard"), suppliedDevice = fake, startupUpdates = false)
        val service = GraphControlService(graph, "save-guard", "保存守卫")
        try {
            val earlyGoals = listOf(DesktopGoal(3, 5))
            service.execute(ControlOps.SAVE_SETUP, controlArgs(
                "settings" to ControlModelCodec.encode(LabyrinthRerollSettings()),
                "goals" to ControlModelCodec.encode(earlyGoals),
            ))
            assertEquals(earlyGoals, graph.ux.preferences.state.value.goals)

            val accountId = graph.accountRepository.create(NormalizedAccountInput("guard-account", "uid-1", "pw", null, GameServer.CN_BILIBILI))
            withTimeout(10_000) { graph.labyrinthController.uiState.first { it.selectedAccount?.id == accountId && it.settingsReady } }

            // Account mismatch must reject before persisting.
            val mismatchError = runCatching {
                service.execute(ControlOps.SAVE_SETUP, buildJsonObject {
                    put("settings", ControlModelCodec.encode(graph.labyrinthController.uiState.value.rerollSettings().copy(targetScore = 50_000L)))
                    put("goals", ControlModelCodec.encode(earlyGoals))
                    put("accountId", accountId + 999)
                })
            }.exceptionOrNull()
            assertTrue(mismatchError?.message.orEmpty().contains("当前账号已切换"))
            assertEquals(0L, graph.labyrinthController.uiState.value.targetScore)

            // Valid save persists targetScore and includes it in the controller confirmation message.
            val updated = graph.labyrinthController.uiState.value.rerollSettings().copy(targetScore = 50_000L)
            service.execute(ControlOps.SAVE_REROLL, buildJsonObject {
                put("value", ControlModelCodec.encode(updated))
                put("accountId", accountId)
            })
            val refreshed = withTimeout(5_000) { graph.labyrinthController.uiState.first { it.targetScore == 50_000L } }
            assertTrue(refreshed.message.orEmpty().contains("50000"))

            // Controller-level rejection (e.g. working) must surface instead of returning accepted.
            val activeField = graph.labyrinthController.javaClass.getDeclaredField("chrome").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val chrome = activeField.get(graph.labyrinthController) as MutableStateFlow<*>
            assertNull(graph.labyrinthController.saveSettingsChecked(updated.copy(targetScore = 52_000L)))
            assertNotNull(chrome.value)
            val err = graph.labyrinthController.saveSettingsChecked(updated.copy(targetScore = -1L))
            assertTrue(err.orEmpty().contains("刷分目标无效"))
        } finally {
            service.shutdown()
        }
    }

    @Test fun manualStopCancelsAuthenticatedRequestWithoutRevocationErrorWhileRevokeDenies() = runBlocking {
        val runtime = directory.root.toPath().resolve("stop-guard-runtime")
        val data = directory.root.toPath().resolve("stop-guard-data")
        val leases = UserResourceLeases(runtime)
        val fake = NoIoDevice()
        val graph = DesktopAppGraph(data, suppliedDevice = fake, startupUpdates = false)
        val service = GraphControlService(graph, "stop-guard", "停止守卫", leases, runtime)
        try {
            val guard = checkNotNull(graph.authenticatedAccountGuard)
            val stoppingField = service.javaClass.getDeclaredField("stopping").apply { isAccessible = true }
            val stoppingFlag = stoppingField.get(service) as java.util.concurrent.atomic.AtomicBoolean
            stoppingFlag.set(true)
            val stopFailure = runCatching { guard(GameServer.CN_BILIBILI, 987654L) }.exceptionOrNull()
            assertTrue("Expected CancellationException during manual stop, got $stopFailure", stopFailure is CancellationException)
            // Must not have acquired a UID lease.
            leases.acquireAccount("cn-bilibili", "987654").close()

            stoppingFlag.set(false)
            service.revokeActions("synthetic revoke")
            val revokeFailure = runCatching { guard(GameServer.CN_BILIBILI, 987654L) }.exceptionOrNull()
            assertTrue("Expected IllegalStateException after revoke, got $revokeFailure", revokeFailure is IllegalStateException)
            assertTrue(revokeFailure?.message.orEmpty().contains("控制连接已停止"))
        } finally {
            service.shutdown()
        }
    }

    private fun emptyArgs() = JsonObject(emptyMap())

    @Suppress("UNCHECKED_CAST")
    private suspend fun verifyNonEmptyRecognitionSnapshot(service: GraphControlService, graph: DesktopAppGraph) {
        val pixels = NodeViewportPixels.sample(PixelImage(1920, 1080, IntArray(1920 * 1080)))
        val rect = EntryPixelRect(100, 200, 120, 80)
        val choice = EventChoiceResource(id = "choice-1", name = "示例选项", slot = 1, description = "获得金币")
        val event = EventResource(id = "event-1", name = "示例事件", area = 3, choices = listOf(choice))
        val catalog = GameEventCatalogRegistry(listOf(event))
        val eventObservation = LabyrinthEventChoiceObservation(
            event = event,
            choices = listOf(LabyrinthEventChoiceVisual(choice, rect, 0.95, 0.92)),
            rawText = "事件标题",
            confidence = 0.96,
            rivalMargin = 0.25,
            stableFrames = 2,
            trusted = true,
            catalogMatched = true,
            sourceCatalog = catalog,
        )
        val result = LabyrinthEntryFrameResult(
            observation = LabyrinthEntryPageObservation(LabyrinthEntryPageState.NODE_MAP_VIEW, .98,
                mapOf(LabyrinthEntryPageState.NODE_MAP_VIEW to .98, LabyrinthEntryPageState.SHOP to .12),
                LabyrinthAnchorScores(mapOf(EntryAnchorId.NODE_HEADER to .97))),
            matchedFeatures = listOf("synthetic-map"), elapsedMillis = 8,
            anchorMatches = mapOf("synthetic" to EntryAnchorMatch(.97, rect)),
            nodeClassifications = listOf(NodeClassification(2, 1, 1, .97, true, rect)),
            characterMatches = listOf(LabyrinthCharacterMatch("joined-1", "100101", "示例角色", .99, rect)),
            eventChoiceSelection = eventObservation,
            relicChoiceSelection = LabyrinthRelicChoiceObservation(listOf(
                LabyrinthRelicMatch("choice-1", "1", "示例遗物", "火", "+1", "示例效果", .95, rect, iconRect = rect))),
            frameWidth = 1920, frameHeight = 1080, stageMillis = mapOf("nodes" to 7L),
            nodeSearchMode = "typed", nodeSearchWindowCount = 12, nodeViewportSignature = "synthetic", nodeViewportPixels = pixels,
            shopRefreshDialog = LabyrinthShopRefreshDialog(LabyrinthShopRefreshDialogKind.REFRESH, fee = 300, confirmed = true),
        )
        val member = LabyrinthRecommendedTeamMember("100101", "示例角色")
        val nodeBindings = NodeMatchResult(
            currentNodeId = 30101L,
            currentNodeType = 1,
            nextNode = null,
            visibleNodes = emptyList(),
            isComplete = false,
            columnNodeCounts = mapOf(NodeColumnKey(3, 2) to 3),
        )
        val bindingsWire = ControlModelCodec.encode(nodeBindings)
        assertEquals(
            Json.parseToJsonElement("""[{"_k":{"_type":"NodeColumnKey","area":3,"column":2},"_v":3}]"""),
            bindingsWire.jsonObject.getValue("columnNodeCounts"),
        )
        assertEquals(nodeBindings, ControlModelCodec.decode<NodeMatchResult>(bindingsWire))
        val state = LabyrinthEntryRecognitionSessionState(status = LabyrinthEntryRecognitionStatus.RUNNING,
            sessionId = AutomationSessionId(17L), dryRun = true, paused = true, receivedFrameCount = 7, frameCount = 5,
            lastResult = result, joinedCharacters = listOf(LabyrinthJoinedCharacter("100101", "示例角色", 0, .99, 1, 2)),
            observedRelics = listOf(LabyrinthObservedRelic("1", "示例遗物", "火", "+1", "效果", .95, 1, 2)),
            routeProgress = LabyrinthRouteProgress(2, 4, 21, "下个节点", rect),
            combatContext = LabyrinthCombatContext(LabyrinthCombatKind.EX, 1, 3),
            battleTeamRecommendation = LabyrinthBattleTeamRecommendation(listOf(member), LabyrinthTeamDamageType.PHYSICAL,
                83.5, member, null, listOf("示例推荐原因"), 4, 3),
            pathBDecisionSummary = LabyrinthPathBDecisionSummary("PathB-NN", "节点", "普通战斗", "test"),
            nodeBindings = nodeBindings,
            alphaRupeeBalance = 120,
            frameTrace = LabyrinthFrameTrace(listOf("NODE_MAP_VIEW"), actionRejectReason = "已暂停", nodeTargetBlockId = 123L,
                nodeSearchWindowCount = 12, nodeTrackerReliable = true, nodeTrackerWorldLeft = 16.5))
        // A complete synthetic session state exercises the real snapshot path without starting capture.
        val field = graph.labyrinthEntryRecognitionSession.javaClass.getDeclaredField("_state").apply { isAccessible = true }
        val mutable = field.get(graph.labyrinthEntryRecognitionSession) as MutableStateFlow<LabyrinthEntryRecognitionSessionState>
        val original = mutable.value
        try {
            mutable.value = state
            val document = service.snapshot(false)
            val lastResult = document.getValue("console").jsonObject.getValue("entry").jsonObject.getValue("lastResult").jsonObject
            assertEquals("LabyrinthShopRefreshDialog",
                lastResult.getValue("shopRefreshDialog").jsonObject.getValue("_type").jsonPrimitive.content)
            val restored = ControlModelCodec.decode<RunConsoleState>(document.getValue("console"))
            assertEquals(state.copy(lastResult = result.copy(
                nodeViewportPixels = null,
                eventChoiceSelection = eventObservation.copy(sourceCatalog = null),
            ), nodeBindings = null), restored.entry)
            assertTrue(restored.busy)
            assertNull(restored.entry.lastResult?.nodeViewportPixels)
            assertNull(restored.entry.lastResult?.eventChoiceSelection?.sourceCatalog)
            assertNull(restored.entry.nodeBindings)
            assertSame(pixels, mutable.value.lastResult?.nodeViewportPixels)
            assertSame(catalog, mutable.value.lastResult?.eventChoiceSelection?.sourceCatalog)
            assertSame(nodeBindings, mutable.value.nodeBindings)
            assertTrue("snapshot must not contain raw viewport buffers", document.toString().length < 500_000)
        } finally { mutable.value = original }
    }

    @Test fun controlModelsReadLegacySealedTagsAndKeepTheirWireShape() {
        assertWire<DeviceConnectionState>(
            Json.parseToJsonElement("""{"_type":"Verifying","serial":"test-device","detail":"正在核验"}"""),
            DeviceConnectionState.Verifying("test-device", "正在核验"),
        )
        assertWire<OcrEngineStatus>(Json.parseToJsonElement("""{"_type":"Ready"}"""), OcrEngineStatus.Ready)
        assertWire<GameClientResolution>(
            Json.parseToJsonElement("""{"_type":"Available","server":"CN_BILIBILI"}"""),
            GameClientResolution.Available(GameServer.CN_BILIBILI),
        )
        assertWire(Json.parseToJsonElement("""{"_type":"AutomationSessionId","value":17}"""), AutomationSessionId(17))
        assertWire(JsonPrimitive("Infinity"), Double.POSITIVE_INFINITY)

        val legacy = Json.parseToJsonElement("""{"device":{"_type":"Disconnected"},"futureField":true}""")
        assertEquals(RunConsoleState(), ControlModelCodec.decode<RunConsoleState>(legacy))
    }

    private fun tagged(name: String, value: JsonElement, vararg fields: Pair<String, JsonElement>): JsonObject =
        JsonObject(mapOf("_type" to JsonPrimitive(name)) + value.jsonObject + fields)

    private inline fun <reified T> assertWire(wire: JsonElement, value: T) {
        assertEquals(wire.toString(), ControlModelCodec.encode(value).toString())
        assertEquals(value, ControlModelCodec.decode<T>(wire))
    }

    @Test fun noticesDismissAndReplayExportAndOverwriteDiagnosticsWork() = runBlocking {
        val graph = DesktopAppGraph(directory.root.toPath().resolve("data"), suppliedDevice = NoIoDevice(), startupUpdates = false)
        val service = GraphControlService(graph, "diag-replay", "诊断导出测试")
        try {
            graph.addNotice("配置损坏恢复测试通知")
            assertEquals(listOf("配置损坏恢复测试通知"), service.snapshot(false).getValue("notices").jsonArray.map { it.jsonPrimitive.content })
            service.execute(ControlOps.NOTICES_DISMISS, emptyArgs())
            assertTrue(service.snapshot(false).getValue("notices").jsonArray.isEmpty())

            val diagTarget = directory.root.toPath().resolve("existing-debug.zip")
            java.nio.file.Files.writeString(diagTarget, "old-content")
            service.execute(ControlOps.DIAGNOSTICS_EXPORT, buildJsonObject { put("path", diagTarget.toString()) })
            ZipFile(diagTarget.toFile()).use { zip ->
                fun entry(name: String) = zip.getInputStream(checkNotNull(zip.getEntry(name))).bufferedReader().use { it.readText() }
                assertTrue(Json.parseToJsonElement(entry("manifest.json")).jsonObject.containsKey("traceId"))
                assertEquals("waiting", Json.parseToJsonElement(entry("latest-snapshot.json")).jsonObject.getValue("status").jsonPrimitive.content)
                assertEquals("", entry("state-history.jsonl"))
                assertNotNull(zip.getEntry("process.log"))
            }

            val stats = service.execute(ControlOps.REPLAYS_STATS, emptyArgs())
            assertEquals(0, stats.getValue("episodes").jsonPrimitive.int)
            val replayTarget = directory.root.toPath().resolve("replays.jsonl")
            val exported = service.execute(ControlOps.REPLAYS_EXPORT, buildJsonObject { put("path", replayTarget.toString()) })
            assertEquals(0, exported.getValue("exported").jsonPrimitive.int)
            assertTrue(java.nio.file.Files.exists(replayTarget))
        } finally {
            service.shutdown()
        }
    }

    private class NoIoDevice : DeviceService {
        override val state = MutableStateFlow<DeviceConnectionState>(DeviceConnectionState.Disconnected)
        override val foregroundPackage: String? = null
        val ioCalls = AtomicInteger()
        val closeCalls = AtomicInteger()
        val discoveryStarted = CompletableDeferred<Unit>()
        var discoveryMayWait = false
        override suspend fun discover(): List<DeviceDescriptor> {
            ioCalls.incrementAndGet()
            check(discoveryMayWait) { "Unexpected device discovery" }
            discoveryStarted.complete(Unit)
            awaitCancellation()
        }
        private fun unexpected(): Nothing { ioCalls.incrementAndGet(); error("No device I/O allowed") }
        override suspend fun connect(serial: String, touchMode: TouchMode) = unexpected()
        override suspend fun disconnect() { state.value = DeviceConnectionState.Disconnected }
        override suspend fun capture(): DeviceFrame = unexpected()
        override suspend fun queryForeground(): String? = unexpected()
        override suspend fun tap(x: Float, y: Float, expectedPackage: String): TouchResult = unexpected()
        override suspend fun swipe(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMillis: Long, holdMillis: Long, expectedPackage: String): TouchResult = unexpected()
        override suspend fun back(expectedPackage: String): TouchResult = unexpected()
        override suspend fun home(): Boolean = unexpected()
        override suspend fun launch(packageName: String): Boolean = unexpected()
        override suspend fun forceStop(packageName: String): Boolean = unexpected()
        override suspend fun uiTree(): List<UiNode> = unexpected()
        override fun close() { closeCalls.incrementAndGet() }
    }
}

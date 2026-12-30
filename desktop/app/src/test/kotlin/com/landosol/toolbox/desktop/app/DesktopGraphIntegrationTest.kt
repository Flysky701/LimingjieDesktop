package com.landosol.toolbox.desktop.app

import com.landosol.toolbox.automation.*
import com.landosol.toolbox.automation.session.GameClientRelaunchResult
import com.landosol.toolbox.automation.capture.CaptureFrameBus
import com.landosol.toolbox.automation.capture.CaptureFrameRegistrationResult
import com.landosol.toolbox.automation.capture.CaptureRotationPolicy
import com.landosol.toolbox.automation.capture.CaptureStateRegistry
import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.data.local.AccountEntity
import com.landosol.toolbox.data.local.AppDatabase
import com.landosol.toolbox.desktop.device.*
import com.landosol.toolbox.desktop.ocr.OcrEngineStatus
import com.landosol.toolbox.desktop.platform.PowerMode
import com.landosol.toolbox.desktop.shared.DesktopBindings
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchInvalidationResult
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchPorts
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchCheckpoint
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchGoal
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchGoalMode
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage
import com.landosol.toolbox.labyrinth.batch.LabyrinthRunOutcome
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.labyrinth.*
import com.landosol.toolbox.protocol.labyrinth.*
import com.landosol.toolbox.protocol.bilibili.CaptchaChallenge
import com.landosol.toolbox.protocol.bilibili.GameServer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipInputStream
import javax.imageio.ImageIO

/** Only device I/O is substituted. OCR, classifiers, templates, Room and application wiring are real. */
class DesktopGraphIntegrationTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun launchWaitsForWindowFocusAndDispatchesOnlyWhenNeeded() = runTest {
        val target = GameServer.CN_BILIBILI.packageName
        val fake = FixtureDevice(1280, 720, IntArray(1280 * 720))
        val readings = ArrayDeque<String?>()
        val device = object : DeviceService by fake {
            override suspend fun queryForeground() = readings.removeFirst()
        }
        DesktopAppGraph(directory.root.toPath(), suppliedDevice = device, startupUpdates = false).use { graph ->
            fake.reconnect()
            graph.resolutionGuard.checkForStart()

            readings.addAll(listOf(null, " ", "com.android.launcher"))
            assertTrue(graph.requestGameLaunch(target))
            assertEquals(listOf("launch:$target"), fake.processEvents)

            readings.addAll(listOf(null, target))
            assertTrue(graph.requestGameLaunch(target))
            assertEquals(listOf("launch:$target"), fake.processEvents)

            readings.addAll(List(13) { null })
            assertFalse(graph.requestGameLaunch(target))
            assertTrue(readings.isEmpty())
            assertEquals(listOf("launch:$target"), fake.processEvents)

            readings.add(null)
            val pending = async(start = CoroutineStart.UNDISPATCHED) { graph.requestGameLaunch(target) }
            assertTrue(readings.isEmpty())
            pending.cancelAndJoin()
            assertTrue(pending.isCancelled)
            assertEquals(listOf("launch:$target"), fake.processEvents)
        }
    }

    @Test fun resetRelaunchRechecksForegroundAfterPauseAndAbortsOnStop() = runTest {
        val target = GameServer.CN_BILIBILI.packageName
        val fake = FixtureDevice(1280, 720, IntArray(1280 * 720))
        DesktopAppGraph(directory.root.toPath(), suppliedDevice = fake, startupUpdates = false).use { graph ->
            graph.connectDevice("fixture-only")
            graph.resolutionGuard.checkForStart()
            val manager = graph.automationSessionManager
            val session = (manager.start(AutomationMode.SESSION_RESET, false) as AutomationSessionStartResult.Started).session
            suspend fun pauseDuringSettle(): Deferred<GameClientRelaunchResult> {
                fake.foreground = null
                val launches = fake.processEvents.size
                val pending = async(start = CoroutineStart.UNDISPATCHED) { graph.relaunchResetClient() }
                assertTrue(manager.setPaused(session.id, true))
                fake.foreground = "com.android.launcher"
                testScheduler.advanceTimeBy(1_000L)
                assertTrue(pending.isActive)
                assertEquals(launches, fake.processEvents.size)
                return pending
            }

            val openedManually = pauseDuringSettle()
            fake.foreground = target
            assertTrue(manager.setPaused(session.id, false))
            assertEquals(GameClientRelaunchResult.LAUNCH_REQUESTED, openedManually.await())
            assertTrue(fake.processEvents.isEmpty())

            val resumed = pauseDuringSettle()
            assertTrue(manager.setPaused(session.id, false))
            assertEquals(GameClientRelaunchResult.LAUNCH_REQUESTED, resumed.await())
            assertEquals(listOf("launch:$target"), fake.processEvents)

            val stopped = pauseDuringSettle()
            assertTrue(manager.stop(session.id))
            assertEquals(GameClientRelaunchResult.LAUNCH_UNAVAILABLE, stopped.await())
            assertEquals(listOf("launch:$target"), fake.processEvents)
        }
    }

    @Test fun closingGraphRemovesOnlyItsRotationPolicy() {
        CaptureRotationPolicy.register { true }.use {
            DesktopAppGraph(
                directory.root.toPath().resolve("rotation-policy"),
                suppliedDevice = FixtureDevice(2, 1, IntArray(2)),
                startupUpdates = false,
                dataOnly = true,
            ).use { graph ->
                assertFalse(CaptureRotationPolicy.toleratesTransientRotation())
                CaptureRotationPolicy.register { true }.use {
                    graph.close()
                    assertTrue(CaptureRotationPolicy.toleratesTransientRotation())
                }
                assertTrue(CaptureRotationPolicy.toleratesTransientRotation())
            }
        }
        assertFalse(CaptureRotationPolicy.toleratesTransientRotation())
    }

    @Test fun realGraphRecognizesUpstreamFixturePausesStopsAndReleasesResources() = runBlocking {
        val existingThreads = ownedThreads().map { it.threadId() }.toSet()
        val root = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.exists(it.resolve("desktop/core/src/test/resources/shop/shop.png")) }
        val fixture = ImageIO.read(root.resolve("desktop/core/src/test/resources/shop/shop.png").toFile())
        // Same fixture and expectation as upstream LabyrinthEntryFrameProcessorTest.
        val fake = FixtureDevice(fixture.width, fixture.height, fixture.getRGB(0, 0, fixture.width, fixture.height, null, 0, fixture.width))
        val data = directory.root.toPath().resolve("graph")
        val graph = DesktopAppGraph(data, suppliedDevice = fake, startupUpdates = false)
        fake.onLost = { graph.stopAll(it) }
        var captchaPort = 0
        try {
            graph.connectDevice("fixture-only")
            val ocr = withTimeout(60_000) { graph.ocr.status.first { it is OcrEngineStatus.Ready || it is OcrEngineStatus.Failed } }
            assertTrue("real OCR failed to initialize: $ocr", ocr is OcrEngineStatus.Ready)
            assertEquals(GameServer.CN_BILIBILI, graph.selectedGameServer)
            val id = graph.database.accountDao().insert(AccountEntity(alias = "offline-integration", serverId = GameServer.CN_BILIBILI.storageId,
                gameUid = null, credentialKey = "synthetic-unused", isSelected = false, createdAt = 1, updatedAt = 1))
            assertEquals("offline-integration", graph.database.accountDao().getById(id)?.alias)
            graph.captchaHost.open(CaptchaChallenge("synthetic", "synthetic", "synthetic", "geetest"), {}, {}).use {
                captchaPort = URI(it.url).port
            }

            withTimeout(30_000) { graph.startRecognition(dryRun = true).join() }
            assertTrue(graph.log.text() + "\n" + graph.labyrinthEntryRecognitionSession.state.value, graph.labyrinthEntryRecognitionSession.state.value.running)
            val traceId = graph.labyrinthEntryRecognitionSession.kernelRuntime.traceId
            assertEquals(traceId, AppLogger.currentTraceId())
            graph.log.add("integration diagnostics token=graph-fixture", kind = UserLogKind.KEY)
            val recognized = withTimeout(30_000) { graph.labyrinthEntryRecognitionSession.state.first { it.frameCount > 0 } }
            assertTrue(recognized.running); assertTrue(recognized.dryRun)
            assertEquals(LabyrinthEntryPageState.SHOP, recognized.lastResult?.observation?.state)
            assertNotNull(graph.preview.value); assertNotNull(CaptureFrameBus.currentOwner())
            val previewBeforeHide = graph.preview.value!!.timestampMillis
            graph.setPreviewRequested(false)
            assertNull(graph.preview.value)
            withTimeout(5_000) { graph.labyrinthEntryRecognitionSession.state.first { it.frameCount > recognized.frameCount } }
            assertNull("Recognition must not repopulate a hidden preview", graph.preview.value)
            graph.setPreviewRequested(true)
            withTimeout(3_000) { graph.preview.first { it != null && it.timestampMillis > previewBeforeHide } }
            withTimeout(3000) { while (powerMode(graph) != PowerMode.VISUAL) delay(10) }
            assertEquals(0, fake.acceptedActions.get())
            val sessionId = checkNotNull(recognized.sessionId)
            assertTrue(graph.automationActionExecutor.execute(sessionId, AutomationAction.Tap(ScreenPoint(10f, 20f))) is AutomationActionResult.DryRun)
            graph.pauseTask()
            withTimeout(3000) { graph.automationOverlayCoordinator.state.first { it?.paused == true } }
            assertTrue(graph.labyrinthEntryRecognitionSession.state.value.paused)
            assertEquals(AutomationActionResult.Paused, graph.automationActionExecutor.execute(sessionId, AutomationAction.Back))
            // Explicit idempotent pause must not unpause; hiding preview while paused suspends capture without dropping CaptureState.
            assertTrue(graph.setTaskPaused(true))
            assertTrue(graph.labyrinthEntryRecognitionSession.state.value.paused)
            graph.setPreviewRequested(false)
            delay(350)
            val pausedCaptures = fake.captures.get()
            delay(700)
            assertEquals("paused capture with hidden preview must not keep polling", pausedCaptures, fake.captures.get())
            assertTrue("paused capture must keep CaptureState active", CaptureStateRegistry.isActive())
            graph.setPreviewRequested(true)
            assertTrue(graph.setTaskPaused(false))
            withTimeout(3000) { graph.automationOverlayCoordinator.state.first { it?.paused == false } }
            assertFalse(graph.labyrinthEntryRecognitionSession.state.value.paused)
            withTimeout(3000) { while (fake.captures.get() == pausedCaptures) delay(20) }
            withTimeout(5000) { graph.stopAll("integration stop").join() }
            assertFalse(graph.labyrinthEntryRecognitionSession.state.value.running)
            assertNull(AppLogger.currentTraceId())
            val entries = ZipInputStream(graph.exportDiagnosticZip().inputStream()).use { zip ->
                buildMap {
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        put(entry.name, zip.readBytes())
                    }
                }
            }
            assertEquals(traceId, Json.parseToJsonElement(entries.getValue("manifest.json").decodeToString()).jsonObject.getValue("traceId").jsonPrimitive.content)
            val diagnosticLine = "integration diagnostics token=<redacted>"
            assertTrue(entries.getValue("user-console.log").decodeToString().contains(diagnosticLine))
            assertTrue(entries.getValue("process.log").decodeToString().contains("[trace=$traceId] UserLog: $diagnosticLine"))
            assertTrue(entries.getValue("kernel/events.ndjson").decodeToString().contains(traceId))
            assertNull(CaptureFrameBus.currentOwner()); assertFalse(CaptureStateRegistry.isActive())
            assertEquals(AutomationActionResult.StaleSession, graph.automationActionExecutor.execute(sessionId, AutomationAction.Back))
            withTimeout(3000) {
                while (powerMode(graph) != PowerMode.IDLE || taskJobs(graph).any { !it.isCompleted }) delay(10)
            }
            val capturesAfterStop = fake.captures.get()
            delay(650)
            assertEquals("stopped capture must not keep polling", capturesAfterStop, fake.captures.get())

            val foregroundSession = graph.automationSessionManager.start(AutomationMode.LABYRINTH, dryRun = false) as AutomationSessionStartResult.Started
            fake.foreground = null
            val rejected = graph.automationActionExecutor.execute(foregroundSession.session.id, AutomationAction.Back)
            // A caller cannot bypass resolution checks by creating a session directly.
            assertTrue(rejected.toString(), rejected is AutomationActionResult.Rejected)
            assertEquals(0, fake.acceptedActions.get())
            graph.automationSessionManager.stop(foregroundSession.session.id)
            fake.foreground = GameServer.CN_BILIBILI.packageName

            withTimeout(30_000) { graph.startRecognition(dryRun = true).join() }
            assertTrue(graph.labyrinthEntryRecognitionSession.state.value.running)
            fake.lose()
            withTimeout(5000) { graph.taskStopping.first { !it }; graph.labyrinthEntryRecognitionSession.state.first { !it.running } }
            assertNull(CaptureFrameBus.currentOwner()); assertFalse(CaptureStateRegistry.isActive())
            val capturedAtStop = fake.captures.get()
            fake.reconnect()
            delay(650)
            assertFalse(graph.labyrinthEntryRecognitionSession.state.value.running)
            assertEquals(capturedAtStop, fake.captures.get())

            // Stop during the three-frame startup gate must not leave a late task or frame owner.
            val starting = graph.startRecognition(dryRun = true)
            withTimeout(5000) { graph.stopAll("startup cancellation").join(); starting.join() }
            assertFalse(graph.busy); assertNull(CaptureFrameBus.currentOwner()); assertFalse(CaptureStateRegistry.isActive())
        } finally {
            val began = System.nanoTime()
            withTimeout(5000) {
                graph.shutdown()
                while (ownedScopes(graph).any { it.coroutineContext[Job]?.isCompleted == false } ||
                    ownedThreads().any { it.threadId() !in existingThreads }) delay(10)
            }
            val elapsedMillis = (System.nanoTime() - began) / 1_000_000
            assertTrue("shutdown and owned workers took ${elapsedMillis}ms", elapsedMillis <= 5000)
            println("GRAPH_LIFECYCLE shutdownMillis=$elapsedMillis graphJobs=0 ownedThreads=0 power=${powerMode(graph)}")
        }
        assertTrue(fake.closed)
        assertEquals(PowerMode.IDLE, powerMode(graph))
        assertNull(graph.preview.value); assertNull(CaptureFrameBus.currentOwner())
        assertThrows(IllegalStateException::class.java) { DesktopBindings.services }
        if (captchaPort > 0) ServerSocket().use { socket ->
            socket.reuseAddress = false; socket.bind(InetSocketAddress("127.0.0.1", captchaPort))
        }
        val database = data.resolve("databases/${AppDatabase.FILE_NAME}")
        val moved = database.resolveSibling("closed-database.db")
        Files.move(database, moved); Files.move(moved, database)
        // A second real graph proves bindings and the persisted database can be reopened in one JVM.
        val reopened = DesktopAppGraph(data, suppliedDevice = FixtureDevice(fixture.width, fixture.height, intArrayOf()), startupUpdates = false)
        try { assertEquals(1, reopened.database.accountDao().count()) }
        finally { withTimeout(15_000) { reopened.shutdown() } }
    }

    /** Observe real owners instead of substituting lifecycle collaborators in the graph. */
    private fun ownedScopes(owner: Any): List<CoroutineScope> = owner.javaClass.declaredFields
        .filter { CoroutineScope::class.java.isAssignableFrom(it.type) }
        .map { it.isAccessible = true; it.get(owner) as CoroutineScope }

    private fun taskJobs(graph: DesktopAppGraph): List<Job> = listOf("recognitionScope", "resetScope")
        .flatMap { name ->
            val field = graph.javaClass.getDeclaredField(name).apply { isAccessible = true }
            (field.get(graph) as CoroutineScope).coroutineContext[Job]!!.children.toList()
        } + ownedScopes(graph.captureService).flatMap { it.coroutineContext[Job]!!.children.toList() }

    private fun powerMode(graph: DesktopAppGraph): PowerMode {
        val power = graph.javaClass.getDeclaredField("power").apply { isAccessible = true }.get(graph)
        return power.javaClass.getDeclaredField("mode").apply { isAccessible = true }.get(power) as PowerMode
    }

    private fun ownedThreads(): Set<Thread> = Thread.getAllStackTraces().keys.filterTo(mutableSetOf()) {
        it.isAlive && (it.name in setOf("desktop-capture", "landosol-ocr", "desktop-power-state",
            "desktop-runtime-diagnostics") ||
            it.name.startsWith("desktop-captcha-"))
    }

    @Test fun upstreamRerollPersistsAndActionReplayUsesRealGraph() = runBlocking {
        val root = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.exists(it.resolve("desktop/core/src/test/resources/shop/exit_confirmation.png")) }
        val original = ImageIO.read(root.resolve("desktop/core/src/test/resources/shop/exit_confirmation.png").toFile())
        val fixture = java.awt.image.BufferedImage(1280,720,java.awt.image.BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().apply {
                drawImage(original, 0, 0, width, height, null)
                // The 480-pixel-wide thumbnail has seven-pixel glyphs. Restore its original exit
                // sentence at device resolution so the real OCR can verify the action.
                color = java.awt.Color(getRGB(530, 296))
                fillRect(526, 283, 232, 45)
                font = java.awt.Font("Microsoft YaHei", java.awt.Font.PLAIN, 26)
                color = java.awt.Color.DARK_GRAY
                setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                drawString("将退出商店。", 566, 321)
                dispose()
            }
        }
        val fake = FixtureDevice(fixture.width, fixture.height, fixture.getRGB(0, 0, fixture.width, fixture.height, null, 0, fixture.width))
        val data = directory.root.toPath().resolve("reroll")
        val graph = DesktopAppGraph(data, suppliedDevice = fake, startupUpdates = false)
        val settings = LabyrinthRerollSettings(guildId = 1, difficulty = 2, maxAttempts = "1", rerollUntilFound = true,
            routeEvaluationMode = LabyrinthRouteEvaluationMode.LEGACY_TEMPLATE)
        var accountId = 0L
        try {
            accountId = graph.database.accountDao().insert(AccountEntity(alias = "offline-reroll", serverId = GameServer.CN_BILIBILI.storageId,
                gameUid = null, credentialKey = "synthetic-unused", isSelected = true, createdAt = 1, updatedAt = 1))
            graph.labyrinthStrategySettings.save(accountId, settings)
            val api = RerollApi()
            // Upstream LabyrinthRerollWorkflowTest: retires unmatched map; reroll-until-found ignores maxAttempts=1.
            val result = LabyrinthRerollWorkflow(api, graph.labyrinthRouteStore,
                checkpointStore = RoomLabyrinthRerollCheckpointStore(graph.database)).run(settings.toConfig(accountId))
            assertTrue(result.toString(), result is LabyrinthRerollResult.Success)
            assertEquals(2, (result as LabyrinthRerollResult.Success).attempt)
            assertEquals(listOf(1L), api.retired)
            assertEquals(2L, graph.labyrinthRouteStore.loadLatest(accountId)?.enterId)
            assertEquals(LabyrinthRouteVerdict.TARGET, RoomLabyrinthRerollCheckpointStore(graph.database).load(accountId)?.verdict)

            graph.connectDevice("fixture-only")
            val ocr = withTimeout(60_000) { graph.ocr.status.first { it is OcrEngineStatus.Ready || it is OcrEngineStatus.Failed } }
            assertTrue(ocr.toString(), ocr is OcrEngineStatus.Ready)
            withTimeout(5000) { graph.labyrinthController.uiState.first { it.selectedAccount?.id == accountId } }
            withTimeout(30_000) { graph.startRecognition(dryRun = false).join() }
            assertTrue(graph.log.text(), graph.labyrinthEntryRecognitionSession.state.value.running)
            val acted = withTimeoutOrNull(15_000) {
                while (fake.actions.isEmpty()) delay(20)
                true
            }
            if (acted != true) {
                val reads = AppLogger.snapshot().decodeToString().lineSequence()
                    .filter { "LabyrinthShopRefresh" in it }.take(5).joinToString("\n")
                fail("${graph.labyrinthEntryRecognitionSession.state.value.message}\n$reads")
            }
            // The capture stream still stops inconsistent frame geometry, without an action-time screenshot.
            fake.nextSize = 1920 to 1080
            withTimeout(5000) { while (graph.busy || CaptureStateRegistry.isActive()) delay(10) }
            assertTrue(graph.log.text().contains("1920x1080"))
            // Real fixture classification: LabyrinthEntryFrameProcessorTest:1035.
            // The 1080p reference rect (980,706,400,80) maps to (653,471,267,53) at 720p.
            // The session taps the recognized anchor's centre; no handwritten action is submitted.
            assertEquals(listOf(AutomationAction.Tap(ScreenPoint(786.5f, 497.5f))), fake.actions.toList())
        } finally { withTimeout(15_000) { graph.shutdown() } }
        val reopened = DesktopAppGraph(data, suppliedDevice = FixtureDevice(480, 270, intArrayOf()), startupUpdates = false)
        try {
            assertEquals(settings, reopened.labyrinthStrategySettings.load(accountId))
            assertEquals(2L, reopened.labyrinthRouteStore.loadLatest(accountId)?.enterId)
            val checkpoint = RoomLabyrinthRerollCheckpointStore(reopened.database).load(accountId)
            assertEquals(2L, checkpoint?.enterId); assertEquals(2, checkpoint?.attempt)
            assertEquals(LabyrinthRouteVerdict.TARGET, checkpoint?.verdict)
        } finally { withTimeout(15_000) { reopened.shutdown() } }
    }

    @Test fun hiddenUnownedRerollingSuspendsCaptureWithoutStoppingRegistryAndResumesOnPreviewOrNextStage() = runBlocking {
        val fake = FixtureDevice(1920, 1080, IntArray(1920 * 1080))
        val graph = DesktopAppGraph(directory.root.toPath().resolve("reroll-capture-suspend"), suppliedDevice = fake, startupUpdates = false)
        try {
            graph.connectDevice("fixture-only")
            graph.setPreviewRequested(false)
            graph.captureService.start()
            assertTrue(CaptureStateRegistry.isActive())
            withTimeout(3_000) { while (fake.captures.get() < 2) delay(20) }

            val stateField = graph.labyrinthBatchController.javaClass.getDeclaredField("_state").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val batchState = stateField.get(graph.labyrinthBatchController) as MutableStateFlow<com.landosol.toolbox.labyrinth.batch.LabyrinthBatchCheckpoint?>
            val baseCheckpoint = com.landosol.toolbox.labyrinth.batch.LabyrinthBatchCheckpoint(
                batchId = "suspend-test",
                accountId = 1L,
                goals = listOf(com.landosol.toolbox.labyrinth.batch.LabyrinthBatchGoal(3, 1, com.landosol.toolbox.labyrinth.batch.LabyrinthBatchGoalMode.CLEARS)),
                stage = com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage.REROLLING,
                currentDifficulty = 5,
                updatedAt = 1L,
            )
            batchState.value = baseCheckpoint
            delay(350)
            val suspendedCount = fake.captures.get()
            delay(700)
            assertEquals("hidden unowned REROLLING must suspend frame acquisition", suspendedCount, fake.captures.get())
            assertTrue("capture registry must stay active while suspended", CaptureStateRegistry.isActive())

            // Expanding preview wakes capture immediately.
            graph.setPreviewRequested(true)
            withTimeout(3_000) { while (fake.captures.get() == suspendedCount) delay(20) }
            graph.setPreviewRequested(false)
            delay(350)
            val reSuspendedCount = fake.captures.get()
            delay(650)
            assertEquals(reSuspendedCount, fake.captures.get())

            // A direct consumer has no overlay transition to notify the graph.
            val delivered = CompletableDeferred<Unit>()
            val registration = CaptureFrameBus.register("hidden-consumer") { frame ->
                frame.bitmap.recycle()
                delivered.complete(Unit)
            } as CaptureFrameRegistrationResult.Registered
            try {
                withTimeout(1500) { delivered.await() }
            } finally {
                CaptureFrameBus.unregister(registration.lease)
            }
            val afterConsumer = fake.captures.get()
            // Transitioning out of REROLLING resumes capture automatically even while preview is hidden.
            batchState.value = baseCheckpoint.copy(stage = com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage.INVALIDATING_OLD_CLIENT_SESSION)
            withTimeout(3_000) { while (fake.captures.get() == afterConsumer) delay(20) }
        } finally {
            withTimeout(15_000) { graph.shutdown() }
        }
    }

    @Test fun unsupportedResolutionBlocksRealGraphBeforeBatchMutationAndEntryActions() = runBlocking {
        val fake = FixtureDevice(960,540,IntArray(960*540))
        val graph = DesktopAppGraph(directory.root.toPath().resolve("resolution"),suppliedDevice=fake,startupUpdates=false)
        try {
            val accountId=graph.database.accountDao().insert(AccountEntity(alias="resolution-test",serverId=GameServer.CN_BILIBILI.storageId,
                gameUid=null,credentialKey="synthetic-unused",isSelected=true,createdAt=1,updatedAt=1))
            graph.connectDevice("fixture-only")
            withTimeout(60_000) { graph.ocr.status.first { it is OcrEngineStatus.Ready } }
            withTimeout(5000) { graph.labyrinthController.uiState.first { it.selectedAccount?.id==accountId } }
            val ledger=graph.javaClass.getDeclaredField("gameClientHardCloseLedger").apply { isAccessible=true }.get(graph)
                as com.landosol.toolbox.automation.session.GameClientHardCloseLedger
            ledger.issue(accountId,GameServer.CN_BILIBILI.packageName)
            assertTrue(graph.startLabyrinthAutoRun(accountId,listOf(com.landosol.toolbox.labyrinth.batch.LabyrinthBatchGoal(
                1,1,com.landosol.toolbox.labyrinth.batch.LabyrinthBatchGoalMode.ATTEMPTS))))
            withTimeout(5000) { graph.taskStarting.first { !it } }
            assertNull("batch controller was never started",graph.labyrinthBatchController.state.value)
            assertTrue("rejected startup must not clear the ledger",ledger.consume(accountId,GameServer.CN_BILIBILI.packageName))
            assertTrue(graph.log.text().contains("960 × 540"))
            assertFalse(graph.labyrinthController.uiState.value.isWorking)
            graph.startRecognition(dryRun=false).join()
            assertFalse(graph.labyrinthEntryRecognitionSession.state.value.running)
            assertEquals(0,fake.acceptedActions.get())
            assertEquals(0,fake.lifecycleActions.get())
            assertFalse(CaptureStateRegistry.isActive())
        } finally { withTimeout(15_000) { graph.shutdown() } }
    }

    @Test fun batchProcessPreflightPrecedesRealBusinessAndDoesNotRepeatOnReusableFallback() = runBlocking {
        for (mode in listOf("query-failure","stop-failure","user-stop","running","absent","reuse-stale","resume-stale")) {
            val fake=FixtureDevice(1920,1080,IntArray(1920*1080)).apply {
                packageRunning=mode!="absent"
                processQueryFails=mode=="query-failure"
                processQueryWaits=mode=="user-stop"
                forceStopSucceeds=mode!="stop-failure"
                rotateOnStop=true
            }
            val graph=DesktopAppGraph(directory.root.toPath().resolve(mode),suppliedDevice=fake,startupUpdates=false)
            try {
                val accountId=graph.database.accountDao().insert(AccountEntity(alias="offline-preflight",serverId=GameServer.CN_BILIBILI.storageId,
                    gameUid=null,credentialKey="synthetic-preflight",isSelected=true,createdAt=1,updatedAt=1))
                com.landosol.toolbox.security.EncryptedCredentialStore(graph.context).save("synthetic-preflight",
                    com.landosol.toolbox.security.AccountCredentials("synthetic","synthetic"))
                graph.connectDevice("fixture-only")
                withTimeout(60_000) { graph.ocr.status.first { it is OcrEngineStatus.Ready } }
                val ui=withTimeout(5000) { graph.labyrinthController.uiState.first { it.selectedAccount?.id==accountId && it.settingsReady } }
                var businessCalls=0
                graph.gameSessionRegistry.save(accountId,object:com.landosol.toolbox.protocol.bilibili.BilibiliGameSession {
                    override val profile=com.landosol.toolbox.protocol.bilibili.GameAccountProfile(1,"synthetic",1,"synthetic")
                    override suspend fun request(path:String,fields:LinkedHashMap<String,Any?>):com.landosol.toolbox.protocol.bilibili.GameSessionResult {
                        fake.processEvents+="business:$path"
                        businessCalls++
                        // A stale reusable opening falls back to reroll and invokes the login hook again.
                        return if(mode.endsWith("-stale") && businessCalls==1)
                            com.landosol.toolbox.protocol.bilibili.GameSessionResult.Success(mapOf("enter_id" to 0L))
                        else com.landosol.toolbox.protocol.bilibili.GameSessionResult.NetworkFailure("offline test stops here")
                    }
                })
                val candidateField=graph.labyrinthController.javaClass.getDeclaredField("explicitlyReadInitialOpening").apply { isAccessible=true }
                val candidate=com.landosol.toolbox.labyrinth.batch.LabyrinthBatchReusableOpening(1,1,ui.selectedDifficulty)
                if (mode == "resume-stale") {
                    val goals = listOf(1, 2).map { LabyrinthBatchGoal(it, 1, LabyrinthBatchGoalMode.ATTEMPTS) }
                    val saved = LabyrinthBatchCheckpoint("b22", accountId,
                        listOf(goals.first().copy(completedCount = 1), goals.last()), activeGoalIndex = 1,
                        stage = LabyrinthBatchStage.PAUSED, currentRunId = "b22-run002", currentEnterId = 999L,
                        currentGuildId = 2, currentDifficulty = ui.selectedDifficulty, runsStarted = 2,
                        currentRunOutcome = LabyrinthRunOutcome.ABORTED_UNKNOWN, updatedAt = 1L)
                    graph.labyrinthBatchCheckpointStore.save(saved)
                    candidateField.set(graph.labyrinthController, candidate)
                    // Neither changed goals nor an obsolete confirmation can close the game or start a new batch.
                    for (key in listOf(null, "obsolete")) {
                        assertTrue(graph.startLabyrinthAutoRun(accountId, goals.take(1), key))
                        withTimeout(10_000) { graph.taskStarting.first { !it } }
                        assertTrue(fake.processEvents.isEmpty())
                        assertEquals(saved, graph.labyrinthBatchController.state.value)
                    }
                    assertTrue(graph.startLabyrinthAutoRun(accountId, goals))
                    withTimeout(10_000) { graph.taskStarting.first { !it } }
                    val held = requireNotNull(graph.labyrinthBatchController.state.value)
                    assertTrue(held.awaitingRunRecovery)
                    assertEquals(saved.recoveryKey, held.recoveryKey)
                    assertEquals(saved.goals, held.goals)
                    assertEquals(held, graph.labyrinthBatchCheckpointStore.load(accountId))
                    assertEquals(1, businessCalls)
                    assertEquals(1, fake.processEvents.count { it.startsWith("stop:") })
                    assertTrue(held.message.orEmpty().contains("服务端当前没有进行中的迷宫对局"))
                    assertEquals(candidate, candidateField.get(graph.labyrinthController))
                    assertEquals(0, fake.acceptedActions.get())
                    assertNotNull(graph.resolutionGuard.actionRejection())
                    // The first preflight left the simulated launcher in portrait. Restore landscape
                    // before the user's separate, explicitly confirmed new batch.
                    fake.nextSize = null
                    assertTrue(graph.startLabyrinthAutoRun(accountId, goals, held.recoveryKey))
                    withTimeout(10_000) { graph.taskStarting.first { !it } }
                    val fresh = requireNotNull(graph.labyrinthBatchController.state.value)
                    assertNotEquals(saved.batchId, fresh.batchId)
                    assertEquals(0, fresh.activeGoalIndex)
                    assertEquals(goals, fresh.goals)
                    assertNull(candidateField.get(graph.labyrinthController))
                    assertTrue(businessCalls > 1)
                    continue
                }
                if(mode.endsWith("failure") || mode=="user-stop" || mode=="reuse-stale") candidateField.set(graph.labyrinthController,candidate)
                assertTrue(mode,graph.startLabyrinthAutoRun(accountId,listOf(com.landosol.toolbox.labyrinth.batch.LabyrinthBatchGoal(
                    1,1,com.landosol.toolbox.labyrinth.batch.LabyrinthBatchGoalMode.ATTEMPTS))))
                if(mode=="user-stop") {
                    withTimeout(5000) { while(fake.processEvents.isEmpty()) delay(10) }
                    withTimeout(5000) { graph.stopAll().join() }
                }
                withTimeout(10_000) { graph.taskStarting.first { !it } }
                val pkg=GameServer.CN_BILIBILI.packageName
                assertEquals(mode, "query:$pkg",fake.processEvents.first())
                if(mode.endsWith("failure") || mode=="user-stop") {
                    if(mode!="user-stop") assertNull(mode,graph.labyrinthBatchController.state.value)
                    assertEquals(mode,0,businessCalls)
                    if(mode.endsWith("failure")) assertEquals(candidate,candidateField.get(graph.labyrinthController))
                } else {
                    assertTrue(mode,businessCalls >= if(mode=="reuse-stale") 2 else 1)
                    assertEquals(mode,if(mode=="absent") 0 else 1,fake.processEvents.count { it=="stop:$pkg" })
                    val businessIndex=fake.processEvents.indexOfFirst { it.startsWith("business:") }
                    assertEquals(mode,if(mode=="absent") listOf("query:$pkg") else listOf("query:$pkg","stop:$pkg"),fake.processEvents.take(businessIndex))
                }
                assertNotNull("failed startup must revoke actions",graph.resolutionGuard.actionRejection())
                assertEquals(0,fake.acceptedActions.get())
            } finally { withTimeout(15_000) { graph.shutdown() } }
        }
    }

    @Test fun batchBilibiliResetWithoutHardCloseTicketForceStopsAndRequiresColdStartTitle() = runBlocking {
        val root = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.exists(it.resolve("desktop/core/src/test/resources/shop/shop.png")) }
        val original = ImageIO.read(root.resolve("desktop/core/src/test/resources/shop/shop.png").toFile())
        val fixture = java.awt.image.BufferedImage(1280, 720, java.awt.image.BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().apply {
                drawImage(original, 0, 0, width, height, null)
                dispose()
            }
        }
        val pixels = fixture.getRGB(0, 0, fixture.width, fixture.height, null, 0, fixture.width)
        // The fake keeps showing the in-game page after launch, as a surviving process would.
        val fake = FixtureDevice(fixture.width, fixture.height, pixels).apply { packageRunning = true; staleForegroundAfterStop = true }
        val graph = DesktopAppGraph(directory.root.toPath().resolve("batch-cold-start"), suppliedDevice = fake, startupUpdates = false)
        try {
            val server = GameServer.CN_BILIBILI
            val accountId = graph.database.accountDao().insert(AccountEntity(
                alias = "offline-cold-start", serverId = server.storageId, gameUid = null,
                credentialKey = "synthetic-unused", isSelected = true, createdAt = 1, updatedAt = 1,
            ))
            graph.connectDevice("fixture-only")
            withTimeout(5_000) { graph.labyrinthController.uiState.first { it.selectedAccount?.id == accountId } }
            withTimeout(5_000) { while (graph.selectedGameServer != server) delay(10) }
            graph.resolutionGuard.checkForStart()
            graph.captureService.start()
            val controller = graph.labyrinthBatchController
            val ports = controller.javaClass.getDeclaredField("ports").apply { isAccessible = true }
                .get(controller) as LabyrinthBatchPorts

            val outcome = withTimeout(15_000) { ports.invalidateClientSessionAndReturn(accountId) }

            assertEquals(listOf("stop:${server.packageName}", "launch:${server.packageName}"), fake.processEvents.toList())
            assertTrue(outcome.toString(), outcome is LabyrinthBatchInvalidationResult.Failure &&
                outcome.message.contains("大退未生效：冷启动后先出现 SHOP"))
            assertEquals(0, fake.acceptedActions.get())
        } finally { withTimeout(15_000) { graph.shutdown() } }
    }

    @Test fun rerollForBatchRethrowsOutOfMemoryErrorInsteadOfSwallowingIt() = runBlocking {
        val fake = FixtureDevice(1920, 1080, IntArray(1920 * 1080))
        val graph = DesktopAppGraph(directory.root.toPath().resolve("oom-rethrow"), suppliedDevice = fake, startupUpdates = false)
        try {
            val accountId = graph.database.accountDao().insert(AccountEntity(
                alias = "oom-test", serverId = GameServer.CN_BILIBILI.storageId,
                gameUid = null, credentialKey = "synthetic-oom", isSelected = true, createdAt = 1, updatedAt = 1,
            ))
            val ui = withTimeout(5_000) {
                graph.labyrinthController.uiState.first { it.selectedAccount?.id == accountId && it.settingsReady }
            }
            graph.gameSessionRegistry.save(accountId, object : com.landosol.toolbox.protocol.bilibili.BilibiliGameSession {
                override val profile = com.landosol.toolbox.protocol.bilibili.GameAccountProfile(1, "synthetic", 1, "synthetic")
                override suspend fun request(path: String, fields: LinkedHashMap<String, Any?>): com.landosol.toolbox.protocol.bilibili.GameSessionResult {
                    throw OutOfMemoryError("synthetic heap exhaustion")
                }
            })
            val thrown = runCatching {
                graph.labyrinthController.rerollForBatch(accountId, 3, ui.selectedDifficulty)
            }.exceptionOrNull()
            assertTrue("Expected OutOfMemoryError to propagate, got $thrown", thrown is OutOfMemoryError)
        } finally {
            withTimeout(15_000) { graph.shutdown() }
        }
    }

    @Test fun batchRejectsStaleServerCacheBeforeProcessQueryOrOpeningMutation() = runBlocking {
        val fake=FixtureDevice(1920,1080,IntArray(1920*1080)).apply {
            packageRunning=true
            processQueryFails=true // Even a regression must stop at fake I/O, without attempting login.
        }
        val graph=DesktopAppGraph(directory.root.toPath().resolve("server-lag"),suppliedDevice=fake,startupUpdates=false)
        try {
            val accountId=graph.database.accountDao().insert(AccountEntity(alias="new-xiaomi-account",serverId=GameServer.CN_XIAOMI.storageId,
                gameUid=null,credentialKey="synthetic-lag",isSelected=true,createdAt=1,updatedAt=1))
            com.landosol.toolbox.security.EncryptedCredentialStore(graph.context).save("synthetic-lag",
                com.landosol.toolbox.security.AccountCredentials("synthetic","synthetic"))
            graph.connectDevice("fixture-only")
            withTimeout(60_000) { graph.ocr.status.first { it is OcrEngineStatus.Ready } }
            val ui=withTimeout(5000) { graph.labyrinthController.uiState.first { it.selectedAccount?.id==accountId && it.settingsReady } }
            // Freeze only the asynchronous cache observer, then install the previous server value.
            // The database and ready UI remain on the new account, making the race deterministic.
            val observer=graph.javaClass.getDeclaredField("accountServerScope").apply { isAccessible=true }.get(graph) as CoroutineScope
            observer.coroutineContext[Job]!!.cancelAndJoin()
            graph.javaClass.getDeclaredField("selectedServer").apply { isAccessible=true }.set(graph,
                com.landosol.toolbox.account.SelectedAccountServer.Known(GameServer.CN_BILIBILI))
            assertEquals(GameServer.CN_BILIBILI,(graph.gameClientResolution as GameClientResolution.Available).server)
            val candidateField=graph.labyrinthController.javaClass.getDeclaredField("explicitlyReadInitialOpening").apply { isAccessible=true }
            val candidate=com.landosol.toolbox.labyrinth.batch.LabyrinthBatchReusableOpening(1,1,ui.selectedDifficulty)
            candidateField.set(graph.labyrinthController,candidate)
            val ledger=graph.javaClass.getDeclaredField("gameClientHardCloseLedger").apply { isAccessible=true }.get(graph)
                as com.landosol.toolbox.automation.session.GameClientHardCloseLedger
            ledger.issue(accountId,GameServer.CN_XIAOMI.packageName)

            assertTrue(graph.startLabyrinthAutoRun(accountId,listOf(com.landosol.toolbox.labyrinth.batch.LabyrinthBatchGoal(
                1,1,com.landosol.toolbox.labyrinth.batch.LabyrinthBatchGoalMode.ATTEMPTS))))
            withTimeout(5000) { graph.taskStarting.first { !it } }
            assertTrue(graph.log.text(),graph.log.text().contains("账号服务器与游戏客户端尚未同步"))
            assertTrue("must not query or close either package",fake.processEvents.isEmpty())
            assertEquals(0,fake.lifecycleActions.get())
            assertEquals(0,fake.acceptedActions.get())
            assertNull(graph.labyrinthBatchController.state.value)
            assertEquals(candidate,candidateField.get(graph.labyrinthController))
            assertTrue("preflight must preserve the existing ledger",ledger.consume(accountId,GameServer.CN_XIAOMI.packageName))
            assertNotNull(graph.resolutionGuard.actionRejection())
        } finally { withTimeout(15_000) { graph.shutdown() } }
    }

    @Test fun batchFailureSurfacesToUserLogAndForegroundLossExposesDiagnosticsAndBackoff() = runBlocking {
        val fake = FixtureDevice(1920, 1080, IntArray(1920 * 1080))
        val graph = DesktopAppGraph(directory.root.toPath().resolve("observability"), suppliedDevice = fake, startupUpdates = false)
        try {
            graph.connectDevice("fixture-only")
            graph.database.accountDao().insert(
                AccountEntity(
                    alias = "obs-account",
                    serverId = GameServer.CN_BILIBILI.storageId,
                    gameUid = null,
                    credentialKey = "synthetic-obs",
                    isSelected = true,
                    createdAt = 1,
                    updatedAt = 1,
                ),
            )
            withTimeout(5_000) {
                while (graph.selectedGameServer != GameServer.CN_BILIBILI) delay(20)
            }

            // 1. Batch FAILED outcome must be logged to UserLog instead of halting silently.
            val stateField = graph.labyrinthBatchController.javaClass.getDeclaredField("_state").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val batchState = stateField.get(graph.labyrinthBatchController)
                as MutableStateFlow<com.landosol.toolbox.labyrinth.batch.LabyrinthBatchCheckpoint?>
            batchState.value = com.landosol.toolbox.labyrinth.batch.LabyrinthBatchCheckpoint(
                batchId = "fail-log-test",
                accountId = 1L,
                goals = listOf(com.landosol.toolbox.labyrinth.batch.LabyrinthBatchGoal(6, 1, com.landosol.toolbox.labyrinth.batch.LabyrinthBatchGoalMode.CLEARS)),
                stage = com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage.FAILED,
                currentDifficulty = 5,
                message = "状态预算超限，保留当前开局",
                updatedAt = 1L,
            )
            withTimeout(3_000) {
                while (!graph.log.text().contains("批量任务已停止：状态预算超限，保留当前开局")) delay(20)
            }

            // 2. Foreground loss must be reflected in environment.json and back off capture interval to 500ms.
            fake.foreground = "com.android.launcher3"
            val envJson = ZipInputStream(graph.exportDiagnosticZip().inputStream()).use { zip ->
                var content: String? = null
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.name == "environment.json") {
                        content = zip.readBytes().decodeToString()
                        break
                    }
                }
                requireNotNull(content)
            }
            val env = Json.parseToJsonElement(envJson).jsonObject.getValue("desktop").jsonObject
            assertEquals("com.android.launcher3", env.getValue("foregroundPackage").jsonPrimitive.content)
            assertEquals(GameServer.CN_BILIBILI.packageName, env.getValue("targetPackage").jsonPrimitive.content)

            val session = graph.automationSessionManager.start(AutomationMode.LABYRINTH, dryRun = false) as AutomationSessionStartResult.Started
            val registered = CaptureFrameBus.register("obs-test") { }
                as com.landosol.toolbox.automation.capture.CaptureFrameRegistrationResult.Registered
            try {
                val intervalMethod = graph.javaClass.getDeclaredMethod("adaptiveCaptureIntervalMillis").apply { isAccessible = true }
                assertEquals(500L, intervalMethod.invoke(graph))
                fake.foreground = GameServer.CN_BILIBILI.packageName
                assertNotEquals(500L, intervalMethod.invoke(graph))
            } finally {
                CaptureFrameBus.unregister(registered.lease)
                graph.automationSessionManager.stop(session.session.id)
            }
        } finally {
            withTimeout(15_000) { graph.shutdown() }
        }
    }

    /** Map and expected route copied from the upstream workflow test; only network I/O is fake. */
    private class RerollApi : LabyrinthApi {
        val retired = mutableListOf<Long>()
        private var nextId = 0L
        override suspend fun top() = LabyrinthOperationResult.Success(LabyrinthTop(null, null, null, listOf(ClearedDifficulty(1, 1))))
        override suspend fun enter(request: LabyrinthEnterRequest): LabyrinthOperationResult<LabyrinthEnter> {
            val id = ++nextId
            val nodes = LabyrinthRoutePolicy.AREA_REQUIREMENTS.flatMap { (area, requirements) ->
                requirements.map { (column, blockType) ->
                    val blockId = area * 100L + column
                    val lastColumn = requirements.keys.max()
                    LabyrinthMapNode(area = area, column = column, row = 1, blockId = blockId, blockType = blockType,
                        questId = when (area) { 3 -> (if (id == 1L) 770330101 else 770330401).takeIf { column == lastColumn }
                            5 -> (if (id == 1L) 770530101 else 770530301).takeIf { column == lastColumn }; else -> null },
                        nextBlockIds = if (column == lastColumn) emptyList() else listOf(blockId + 1), isAreaLastPoint = column == lastColumn)
                }
            }
            return LabyrinthOperationResult.Success(LabyrinthEnter(id, nodes))
        }
        override suspend fun resume(enterId: Long): LabyrinthOperationResult<LabyrinthResume> = error("fixture does not resume")
        override suspend fun retire(enterId: Long): LabyrinthOperationResult<Unit> { retired += enterId; return LabyrinthOperationResult.Success(Unit) }
    }

    private class FixtureDevice(private val width: Int, private val height: Int, private val pixels: IntArray) : DeviceService {
        override val state = MutableStateFlow<DeviceConnectionState>(DeviceConnectionState.Disconnected)
        var onLost: (String) -> Unit = {}
        @Volatile var foreground: String? = GameServer.CN_BILIBILI.packageName
        var staleForegroundAfterStop = false
        override val foregroundPackage get() = if (staleForegroundAfterStop && processEvents.any { it.startsWith("stop:") })
            GameServer.CN_BILIBILI.packageName else foreground
        val captures = AtomicInteger()
        @Volatile var nextSize: Pair<Int,Int>? = null
        val acceptedActions = AtomicInteger()
        val lifecycleActions = AtomicInteger()
        var packageRunning=false
        var processQueryFails=false
        var processQueryWaits=false
        var forceStopSucceeds=true
        var rotateOnStop=false
        val processEvents=CopyOnWriteArrayList<String>()
        val actions = CopyOnWriteArrayList<AutomationAction>()
        var closed = false
        private val ready = DeviceReady("fixture-only", "upstream shop fixture", width, height, emptyList(), CaptureMode.Raw, true, true,
            DeviceIdentity("synthetic-device", "synthetic", "synthetic", "12", 31, listOf("x86_64"), "", width, height,
                mapOf(GameServer.CN_BILIBILI.packageName to InstalledPackage(GameServer.CN_BILIBILI.packageName, "synthetic", 1, "0".repeat(32), "synthetic")), 1))
        override suspend fun discover() = listOf(DeviceDescriptor(ready.serial, ready.label, "device"))
        override suspend fun connect(serial: String, touchMode: TouchMode) { reconnect() }
        override suspend fun disconnect() { state.value = DeviceConnectionState.Disconnected }
        override suspend fun capture(): DeviceFrame {
            check(state.value is DeviceConnectionState.Ready) { "synthetic lost connection" }
            captures.incrementAndGet()
            nextSize?.let { (w,h) -> return DeviceFrame(w,h,IntArray(w*h),System.currentTimeMillis()) }
            return DeviceFrame(width, height, pixels.copyOf(), System.currentTimeMillis())
        }
        fun lose() { state.value = DeviceConnectionState.Lost("synthetic device loss"); onLost("synthetic device loss") }
        fun reconnect() { state.value = DeviceConnectionState.Ready(ready) }
        override suspend fun queryForeground() = foreground
        private fun action(expectedPackage: String): TouchResult = if (foreground != expectedPackage) TouchResult.Rejected("游戏不在前台") else TouchResult.Completed.also { acceptedActions.incrementAndGet() }
        override suspend fun tap(x: Float, y: Float, expectedPackage: String) = action(expectedPackage).also { if (it is TouchResult.Completed) actions += AutomationAction.Tap(ScreenPoint(x, y)) }
        override suspend fun swipe(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMillis: Long, holdMillis: Long, expectedPackage: String) = action(expectedPackage).also { if (it is TouchResult.Completed) actions += AutomationAction.Swipe(ScreenPoint(fromX, fromY), ScreenPoint(toX, toY), durationMillis, holdMillis) }
        override suspend fun back(expectedPackage: String) = action(expectedPackage).also { if (it is TouchResult.Completed) actions += AutomationAction.Back }
        override suspend fun home(): Boolean {
            lifecycleActions.incrementAndGet()
            foreground = "com.android.launcher"
            return true
        }
        override suspend fun launch(packageName: String): Boolean {
            lifecycleActions.incrementAndGet()
            processEvents += "launch:$packageName"
            foreground = packageName
            return true
        }
        override suspend fun isPackageRunning(packageName:String):Boolean {
            processEvents+="query:$packageName"
            check(!processQueryFails) { "synthetic query failure" }
            if(processQueryWaits) kotlinx.coroutines.awaitCancellation()
            return packageRunning
        }
        override suspend fun forceStop(packageName: String):Boolean {
            lifecycleActions.incrementAndGet();processEvents+="stop:$packageName"
            if(!forceStopSucceeds)return false
            packageRunning=false
            if(rotateOnStop)nextSize=1080 to 1920
            return true
        }
        override suspend fun uiTree() = emptyList<UiNode>()
        override fun close() { closed = true; state.value = DeviceConnectionState.Disconnected }
    }
}

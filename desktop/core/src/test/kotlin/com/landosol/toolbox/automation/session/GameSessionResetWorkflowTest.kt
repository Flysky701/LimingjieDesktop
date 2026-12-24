package com.landosol.toolbox.automation.session

import com.landosol.toolbox.automation.AutomationBackendResult
import com.landosol.toolbox.automation.AutomationMode
import com.landosol.toolbox.automation.AutomationSessionId
import com.landosol.toolbox.automation.AutomationSessionManager
import com.landosol.toolbox.automation.SessionBoundActionExecutor
import com.landosol.toolbox.labyrinth.LabyrinthAutoRunConfig
import com.landosol.toolbox.labyrinth.LabyrinthAutoRunRoundOutcome
import com.landosol.toolbox.labyrinth.LabyrinthAutoRunResult
import com.landosol.toolbox.labyrinth.LabyrinthAutoRunWorkflow
import com.landosol.toolbox.labyrinth.LabyrinthEntryActionPlanner
import com.landosol.toolbox.labyrinth.LabyrinthEntryActionPlannerConfig
import com.landosol.toolbox.labyrinth.vision.EntryAnchorId
import com.landosol.toolbox.labyrinth.vision.EntryAnchorMatch
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthAnchorScores
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryFrameResult
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryRedundancyKind
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryRedundancyObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthEventOcrDiagnostics
import com.landosol.toolbox.protocol.bilibili.GameServer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameSessionResetWorkflowTest {
    private class FakeBackend(
        private val supported: Boolean = true,
        override val kind: ClientTerminationKind = ClientTerminationKind.FORCE_STOP,
    ) : GameSessionResetBackend {
        var terminateCalls = 0
        var relaunchCalls = 0
        var terminateResult = ClientTerminationResult.TERMINATED
        var relaunchResult = GameClientRelaunchResult.LAUNCH_REQUESTED

        override suspend fun terminateClient(): ClientTerminationResult {
            terminateCalls++
            return terminateResult
        }

        override suspend fun relaunchClient(): GameClientRelaunchResult {
            relaunchCalls++
            return relaunchResult
        }

        override fun isSupported(): Boolean = supported
    }

    private fun workflow(
        manager: AutomationSessionManager = AutomationSessionManager(),
        backend: FakeBackend = FakeBackend(),
        captureActive: () -> Boolean = { true },
        onNextRoundReady: suspend (AutomationSessionId) -> Unit = {},
    ) = GameSessionResetWorkflow(
        sessionManager = manager,
        backend = backend,
        captureActive = captureActive,
        processorFactory = { { error("test does not dispatch frames") } },
        blockClassifier = { _: LabyrinthEntryFrameResult -> SessionBlockKind.NONE },
        onNextRoundReady = onNextRoundReady,
        presence = FixedGameClientPresenceObserver(foreground = true),
    )

    private fun invokeObservation(
        session: GameSessionResetWorkflow,
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
        planner: LabyrinthEntryActionPlanner,
        block: SessionBlockKind = SessionBlockKind.NONE,
    ) {
        // Feed observations without a bitmap, recording the classification as onFrame does.
        @Suppress("UNCHECKED_CAST")
        val state = GameSessionResetWorkflow::class.java.getDeclaredField("_state")
            .apply { isAccessible = true }
            .get(session) as MutableStateFlow<GameSessionResetState>
        state.value = state.value.copy(lastBlock = block)
        val handleObservation = GameSessionResetWorkflow::class.java.declaredMethods
            .single { it.name.startsWith("handleObservation") && it.parameterCount == 7 }
            .apply { isAccessible = true }
        val idArg: Any = if (handleObservation.parameterTypes[0].name == "long") sessionId.value else sessionId
        val epoch = GameSessionResetWorkflow::class.java.getDeclaredField("observationEpoch")
            .apply { isAccessible = true }
            .getLong(session)
        handleObservation.invoke(session, idArg, result, block, 1920, 1080, planner, epoch)
    }

    private fun frame(state: LabyrinthEntryPageState) = LabyrinthEntryFrameResult(
        observation = LabyrinthEntryPageObservation(
            state = state,
            confidence = 0.95,
            stateScores = mapOf(state to 0.95),
            anchorScores = LabyrinthAnchorScores(EntryAnchorId.required.associateWith { 0.0 }),
            reason = null,
        ),
        matchedFeatures = emptyList(),
        elapsedMillis = 1L,
        frameWidth = 1920,
        frameHeight = 1080,
    )

    private fun verificationFrame() = frame(LabyrinthEntryPageState.UNKNOWN).copy(
        entryRedundancy = LabyrinthEntryRedundancyObservation(
            kind = LabyrinthEntryRedundancyKind.MANUAL_VERIFICATION,
            label = "检测到登录验证界面",
            signature = "manual-verification",
        ),
    )

    private class LoginForeground(private val server: GameServer, var observed: String) : GameClientPresenceObserver {
        override suspend fun isGameForeground() = observed == server.packageName
        override suspend fun observeForeground() = GameClientForegroundObservation(isGameForeground(), server.packageName, observed)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.expiryWorkflow(
        backend: FakeBackend,
        planner: LabyrinthEntryActionPlanner,
        presence: GameClientPresenceObserver = FixedGameClientPresenceObserver(foreground = true),
        onBlocked: suspend (AutomationSessionId, SessionBlockKind) -> Unit = { _, _ -> },
        debugLog: (String) -> Unit = {},
        onAction: () -> Unit = {},
    ): GameSessionResetWorkflow {
        val manager = AutomationSessionManager()
        return GameSessionResetWorkflow(
            sessionManager = manager,
            backend = backend,
            captureActive = { true },
            processorFactory = { { error("unused") } },
            blockClassifier = { error("unused") },
            presence = presence,
            clock = { testScheduler.currentTime },
            actionScope = this,
            actionExecutor = SessionBoundActionExecutor(manager) {
                onAction()
                AutomationBackendResult.Completed
            },
            entryActionPlannerFactory = { planner },
            onBlocked = onBlocked,
            debugLog = debugLog,
        )
    }

    @Test
    fun `entry OCR diagnostics omit pending pre-title and manual login text`() = runTest {
        val planner = LabyrinthEntryActionPlanner()
        val session = expiryWorkflow(FakeBackend(), planner)
        val result = frame(LabyrinthEntryPageState.UNKNOWN).copy(entryRedundancy = LabyrinthEntryRedundancyObservation(
            kind = LabyrinthEntryRedundancyKind.NO_ACTIONABLE_BUTTON, label = "未找到按钮", ocrSummary = "492817",
        ))
        val extract = GameSessionResetWorkflow::class.java
            .getDeclaredMethod("extractDiagnosticOcrSnippet", LabyrinthEntryFrameResult::class.java)
            .apply { isAccessible = true }
        try {
            session.start()
            assertEquals(GameSessionResetStage.PENDING, session.state.value.stage)
            assertNull(extract.invoke(session, result))
            session.stop()

            val started = session.start(clientHardClosed = true) as GameSessionResetStartResult.Started
            testScheduler.runCurrent()
            assertEquals(GameSessionResetStage.WAITING_LOGIN, session.state.value.stage)
            assertNull(extract.invoke(session, result))

            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.TITLE_WAITING_TAP), planner)
            testScheduler.runCurrent()
            assertEquals("492817", extract.invoke(session, result))
            invokeObservation(session, started.sessionId, verificationFrame(), planner)
            testScheduler.runCurrent()
            assertNull(extract.invoke(session, result))
        } finally { session.stop() }
    }

    @Test
    fun `start owns session mode session-reset and stop releases everything`() = runTest {
        val manager = AutomationSessionManager()
        val session = workflow(manager = manager)

        val result = session.start()

        assertTrue(result is GameSessionResetStartResult.Started)
        assertTrue(session.state.value.running)
        assertEquals(AutomationMode.SESSION_RESET, manager.current()?.mode)

        assertTrue(session.stop())
        assertFalse(session.state.value.running)
        assertNull(manager.current())
        assertEquals(GameSessionResetStatus.STOPPED, session.state.value.status)
    }

    @Test
    fun `blocks when capture is unavailable`() = runTest {
        val manager = AutomationSessionManager()
        val session = workflow(manager = manager, captureActive = { false })

        val result = session.start()

        assertTrue(result is GameSessionResetStartResult.Blocked)
        assertNull(manager.current())
        assertEquals(GameSessionResetStatus.ERROR, session.state.value.status)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `cancelled save releases the session for the next reset`() = runTest {
        val backend = FakeBackend()
        val session = expiryWorkflow(backend, LabyrinthEntryActionPlanner())
        try {
            assertTrue(session.runOnceAfterRound { throw CancellationException("cancelled save") })
            testScheduler.runCurrent()
            assertEquals(GameSessionResetStatus.STOPPED, session.state.value.status)
            assertNull(session.state.value.sessionId)
            assertEquals(0, backend.terminateCalls)
            assertTrue(session.start() is GameSessionResetStartResult.Started)
        } finally {
            session.stop()
        }
    }

    @Test
    fun `blocks when no termination backend is supported`() = runTest {
        val manager = AutomationSessionManager()
        val session = workflow(manager = manager, backend = FakeBackend(supported = false))

        val result = session.start()

        assertTrue(result is GameSessionResetStartResult.Blocked)
        assertNull(manager.current())
    }

    @Test
    fun `blocks when another automation session already runs`() = runTest {
        val manager = AutomationSessionManager()
        manager.start(AutomationMode.LABYRINTH, dryRun = true)
        val session = workflow(manager = manager)

        val result = session.start()

        assertTrue(result is GameSessionResetStartResult.Blocked)
        assertEquals(AutomationMode.LABYRINTH, manager.current()?.mode)
    }

    @Test
    fun `runOnceAfterRound saves result and returns true`() = runTest {
        val manager = AutomationSessionManager()
        val saves = AtomicInteger(0)
        val session = workflow(
            manager = manager,
            onNextRoundReady = {},
        )

        try {
            val started = session.runOnceAfterRound(saveResult = { saves.incrementAndGet() })

            assertTrue(started)
            // The workflow does this work on real dispatchers, but runTest's delay/withTimeout
            // run on virtual time and complete instantly. Waiting in virtual time therefore
            // burned the whole 2 s budget before the real callback could land, and the test
            // failed whenever the machine was busy — which is exactly when a full suite runs.
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(2_000L) {
                    while (saves.get() == 0) delay(10L)
                }
                assertEquals(1, saves.get())
                // A real pause, so a duplicate callback has an actual chance to arrive.
                delay(50L)
            }
            assertEquals("保存回调不能重复执行", 1, saves.get())
            assertTrue(session.state.value.running)
        } finally {
            session.stop()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `pending expiry popup with no foreground still terminates without waiting for presence`() = runTest {
        val backend = FakeBackend(kind = ClientTerminationKind.SESSION_EXPIRY)
        val planner = LabyrinthEntryActionPlanner()
        var foreground = false
        val session = expiryWorkflow(
            backend, planner,
            presence = object : GameClientPresenceObserver {
                override suspend fun isGameForeground(): Boolean = foreground
            },
        )

        try {
            val started = session.start(clientHardClosed = false) as GameSessionResetStartResult.Started
            testScheduler.runCurrent()
            assertEquals(GameSessionResetStage.PENDING, session.state.value.stage)

            invokeObservation(
                session, started.sessionId, frame(LabyrinthEntryPageState.UNKNOWN), planner,
                SessionBlockKind.RECONNECT_PROMPTED,
            )
            testScheduler.runCurrent()
            assertEquals(GameSessionResetStage.PENDING, session.state.value.stage)

            testScheduler.advanceTimeBy(500L)
            assertEquals(1, backend.terminateCalls)
            assertEquals(0, backend.relaunchCalls)
            assertEquals(GameSessionResetStage.WAITING_LOGIN, session.state.value.stage)

            foreground = true
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE), planner)
            testScheduler.advanceTimeBy(250L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE), planner)
            testScheduler.advanceUntilIdle()
            assertEquals(GameSessionResetStage.READY_FOR_NEXT_ROUND, session.state.value.stage)
            assertEquals(GameSessionResetStatus.STOPPED, session.state.value.status)
        } finally {
            session.stop()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `unresolved foreground blocks taps and logs a throttled wait until live recovery`() = runTest {
        val game = "com.bilibili.priconne"
        var observed: String? = null
        val logs = mutableListOf<String>()
        val planner = LabyrinthEntryActionPlanner(LabyrinthEntryActionPlannerConfig(stableFrames = 1))
        val session = expiryWorkflow(
            FakeBackend(kind = ClientTerminationKind.SESSION_EXPIRY),
            planner,
            presence = AccessibilityForegroundPresenceObserver(
                gamePackageName = { game },
                foregroundPackage = { null },
                queryLiveForeground = { observed },
                monotonicMillis = { testScheduler.currentTime },
            ),
            debugLog = logs::add,
        )
        val title = frame(LabyrinthEntryPageState.TITLE_WAITING_TAP)
        try {
            val started = session.start(clientHardClosed = true) as GameSessionResetStartResult.Started
            testScheduler.runCurrent()
            assertEquals(GameSessionResetStage.WAITING_LOGIN, session.state.value.stage)
            repeat(3) {
                invokeObservation(session, started.sessionId, title, planner)
                testScheduler.runCurrent()
                testScheduler.advanceTimeBy(250)
            }
            assertEquals(0, session.state.value.actionCount)
            assertEquals(listOf("foreground wait stage=WAITING_LOGIN expected=$game observed=null"),
                logs.filter { it.startsWith("foreground wait") })

            testScheduler.advanceTimeBy(5_000)
            invokeObservation(session, started.sessionId, title, planner)
            testScheduler.runCurrent()
            assertEquals(2, logs.count { it.startsWith("foreground wait") })
            assertEquals(0, session.state.value.actionCount)

            observed = game
            testScheduler.advanceTimeBy(1_000)
            invokeObservation(session, started.sessionId, title, planner)
            testScheduler.runCurrent()
            assertEquals(1, session.state.value.actionCount)
            assertTrue(logs.any { it.startsWith("foreground ready") && "observed=$game" in it })
        } finally {
            session.stop()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a foreground query finishing after pause or replacement cannot update the workflow`() = runTest {
        val game = "com.bilibili.priconne"
        val planner = LabyrinthEntryActionPlanner(LabyrinthEntryActionPlannerConfig(stableFrames = 1))
        val title = frame(LabyrinthEntryPageState.TITLE_WAITING_TAP)
        for (pause in listOf(true, false)) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<String?>()
            val exited = CompletableDeferred<Unit>()
            val session = expiryWorkflow(
                FakeBackend(kind = ClientTerminationKind.SESSION_EXPIRY),
                planner,
                presence = AccessibilityForegroundPresenceObserver(
                    gamePackageName = { game },
                    foregroundPackage = { null },
                    queryLiveForeground = {
                        entered.complete(Unit)
                        try {
                            release.await()
                        } finally {
                            exited.complete(Unit)
                        }
                    },
                ),
            )
            try {
                val started = session.start(clientHardClosed = true) as GameSessionResetStartResult.Started
                testScheduler.runCurrent()
                invokeObservation(session, started.sessionId, title, planner)
                entered.await()
                if (pause) {
                    assertTrue(session.setPaused(true))
                } else {
                    assertTrue(session.stop())
                    testScheduler.runCurrent()
                    assertTrue(exited.isCompleted)
                    val replacement = session.start(clientHardClosed = true) as GameSessionResetStartResult.Started
                    assertFalse(started.sessionId == replacement.sessionId)
                    testScheduler.runCurrent()
                }
                val before = session.state.value
                release.complete(null)
                testScheduler.runCurrent()
                assertEquals(before, session.state.value)
                assertEquals(0, session.state.value.actionCount)
            } finally {
                release.complete(null)
                session.stop()
            }
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `pause and resume discard the frame waiting for a foreground probe`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Boolean>()
        val planner = LabyrinthEntryActionPlanner(LabyrinthEntryActionPlannerConfig(stableFrames = 1))
        var actions = 0
        val session = expiryWorkflow(
            FakeBackend(kind = ClientTerminationKind.SESSION_EXPIRY),
            planner,
            presence = object : GameClientPresenceObserver {
                override suspend fun isGameForeground(): Boolean {
                    entered.complete(Unit)
                    return release.await()
                }
            },
            onAction = { actions++ },
        )
        val title = frame(LabyrinthEntryPageState.TITLE_WAITING_TAP)
        try {
            val started = session.start(clientHardClosed = true) as GameSessionResetStartResult.Started
            testScheduler.runCurrent()
            assertEquals(GameSessionResetStage.WAITING_LOGIN, session.state.value.stage)
            invokeObservation(session, started.sessionId, title, planner)
            entered.await()

            assertTrue(session.setPaused(true))
            assertTrue(session.setPaused(false))
            release.complete(true)
            testScheduler.runCurrent()
            assertEquals(0, actions)
            assertEquals(0, session.state.value.actionCount)

            invokeObservation(session, started.sessionId, title, planner)
            testScheduler.runCurrent()
            assertEquals(1, actions)
            assertEquals(1, session.state.value.actionCount)
        } finally {
            session.stop()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `expiry popup after skipping termination returns to title and resumes login`() = runTest {
        val backend = FakeBackend(kind = ClientTerminationKind.SESSION_EXPIRY)
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(stableFrames = 1, maxPageActionAttempts = 1),
        )
        val session = expiryWorkflow(backend, planner)
        val title = frame(LabyrinthEntryPageState.TITLE_WAITING_TAP)

        try {
            val started = session.start() as GameSessionResetStartResult.Started
            invokeObservation(session, started.sessionId, title, planner)
            testScheduler.advanceTimeBy(500L)
            assertEquals(GameSessionResetStage.WAITING_LOGIN, session.state.value.stage)
            assertEquals(0, backend.terminateCalls)

            invokeObservation(session, started.sessionId, title, planner)
            testScheduler.runCurrent()
            assertEquals(1, session.state.value.actionCount)
            repeat(3) {
                invokeObservation(session, started.sessionId, title, planner, SessionBlockKind.RECONNECT_PROMPTED)
                testScheduler.advanceTimeBy(100L)
                assertEquals(0, backend.terminateCalls)
            }
            invokeObservation(session, started.sessionId, title, planner, SessionBlockKind.RECONNECT_PROMPTED)
            testScheduler.advanceTimeBy(500L)
            assertEquals(1, backend.terminateCalls)
            assertEquals(0, backend.relaunchCalls)
            assertEquals(GameSessionResetStage.WAITING_LOGIN, session.state.value.stage)
            assertEquals(1, session.state.value.actionCount)

            invokeObservation(session, started.sessionId, title, planner)
            testScheduler.runCurrent()
            assertEquals(2, session.state.value.actionCount)
            val dawn = frame(LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE)
            repeat(3) {
                invokeObservation(session, started.sessionId, dawn, planner)
                testScheduler.advanceTimeBy(100L)
                assertEquals(GameSessionResetStage.WAITING_LOGIN, session.state.value.stage)
                assertEquals(2, session.state.value.actionCount)
            }
            invokeObservation(session, started.sessionId, dawn, planner)
            testScheduler.advanceUntilIdle()
            assertEquals(GameSessionResetStage.READY_FOR_NEXT_ROUND, session.state.value.stage)
            assertEquals(GameSessionResetStatus.STOPPED, session.state.value.status)
        } finally {
            session.stop()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `third expiry popup after two recovery attempts blocks the reset`() = runTest {
        val backend = FakeBackend(kind = ClientTerminationKind.SESSION_EXPIRY)
        val planner = LabyrinthEntryActionPlanner()
        val blocks = mutableListOf<SessionBlockKind>()
        val session = expiryWorkflow(backend, planner, onBlocked = { _, block -> blocks.add(block) })
        val reconnect = SessionBlockKind.RECONNECT_PROMPTED

        try {
            val started = session.start() as GameSessionResetStartResult.Started
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.TITLE_WAITING_TAP), planner)
            testScheduler.advanceTimeBy(500L)
            assertEquals(GameSessionResetStage.WAITING_LOGIN, session.state.value.stage)
            assertEquals(0, backend.terminateCalls)

            repeat(2) { attempt ->
                invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.UNKNOWN), planner, reconnect)
                testScheduler.advanceTimeBy(250L)
                invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.UNKNOWN), planner, reconnect)
                testScheduler.advanceTimeBy(500L)
                assertEquals(attempt + 1, backend.terminateCalls)
                assertEquals(GameSessionResetStage.WAITING_LOGIN, session.state.value.stage)
                invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.HOME), planner)
                testScheduler.runCurrent()
                assertEquals(GameSessionResetStage.NAVIGATING_HOME, session.state.value.stage)
            }

            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.UNKNOWN), planner, reconnect)
            testScheduler.runCurrent()
            assertEquals(GameSessionResetStage.SESSION_BLOCKED, session.state.value.stage)
            testScheduler.advanceTimeBy(500L)
            assertEquals(GameSessionResetStatus.ERROR, session.state.value.status)
            assertEquals(listOf(reconnect), blocks)
            assertEquals(2, backend.terminateCalls)
            assertEquals(0, backend.relaunchCalls)
        } finally {
            session.stop()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `expiry popup after a reported hard close blocks without terminating`() = runTest {
        val backend = FakeBackend(kind = ClientTerminationKind.SESSION_EXPIRY)
        val planner = LabyrinthEntryActionPlanner()
        val session = expiryWorkflow(backend, planner)
        val reconnect = SessionBlockKind.RECONNECT_PROMPTED

        try {
            val started = session.start(clientHardClosed = true) as GameSessionResetStartResult.Started
            testScheduler.advanceTimeBy(1L)
            assertEquals(GameSessionResetStage.WAITING_LOGIN, session.state.value.stage)

            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.UNKNOWN), planner, reconnect)
            testScheduler.runCurrent()
            assertEquals(GameSessionResetStage.SESSION_BLOCKED, session.state.value.stage)
            testScheduler.advanceTimeBy(500L)
            assertEquals(GameSessionResetStatus.ERROR, session.state.value.status)
            assertEquals(reconnect, session.state.value.lastBlock)
            assertEquals(0, backend.terminateCalls)
            assertEquals(1, backend.relaunchCalls)
        } finally {
            session.stop()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `pending relogin block fails promptly without terminating or relaunching`() = runTest {
        val backend = FakeBackend(kind = ClientTerminationKind.SESSION_EXPIRY)
        val planner = LabyrinthEntryActionPlanner()
        val session = expiryWorkflow(
            backend, planner,
            presence = FixedGameClientPresenceObserver(foreground = false),
        )
        val relogin = SessionBlockKind.RELOGIN_REQUIRED

        try {
            val started = session.start() as GameSessionResetStartResult.Started
            testScheduler.runCurrent()
            assertEquals(GameSessionResetStage.PENDING, session.state.value.stage)

            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.UNKNOWN), planner, relogin)
            testScheduler.runCurrent()
            assertEquals(GameSessionResetStage.SESSION_BLOCKED, session.state.value.stage)
            testScheduler.advanceTimeBy(500L)

            assertEquals(GameSessionResetStatus.ERROR, session.state.value.status)
            assertEquals(GameSessionResetStage.FAILED, session.state.value.stage)
            assertTrue(session.state.value.message.orEmpty().contains("会话被阻塞：RELOGIN_REQUIRED"))
            assertEquals(0, backend.terminateCalls)
            assertEquals(0, backend.relaunchCalls)
        } finally {
            session.stop()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `planner failure reason is preserved through reset workflow and auto run failure`() = runTest {
        val manager = AutomationSessionManager()
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                preAnnouncementTimeoutMillis = 100L,
                preAnnouncementLoadingTimeoutMillis = 200L,
                totalTimeoutMillis = 120_000L,
            ),
        )
        val session = GameSessionResetWorkflow(
            sessionManager = manager,
            backend = FakeBackend(),
            captureActive = { true },
            processorFactory = { { error("unused") } },
            blockClassifier = { SessionBlockKind.NONE },
            presence = FixedGameClientPresenceObserver(foreground = true),
            clock = { testScheduler.currentTime },
            actionScope = this,
            actionExecutor = SessionBoundActionExecutor(manager) { AutomationBackendResult.Completed },
            debugLog = {},
            entryActionPlannerFactory = { planner },
        )
        try {
            val started = session.start(clientHardClosed = true) as GameSessionResetStartResult.Started
            testScheduler.runCurrent()
            assertEquals(GameSessionResetStage.WAITING_LOGIN, session.state.value.stage)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.TITLE_WAITING_TAP), planner)
            testScheduler.runCurrent()
            assertEquals(1, session.state.value.actionCount)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.GAME_LOADING_PROGRESS), planner)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(201L) // Cross the planner's 200 ms loading deadline.
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.GAME_LOADING_PROGRESS), planner)
            testScheduler.advanceUntilIdle()

            assertEquals(GameSessionResetStatus.ERROR, session.state.value.status)
            assertEquals(GameSessionResetStage.FAILED, session.state.value.stage)
            val resetMessage = session.state.value.message.orEmpty()
            assertTrue("unexpected message: $resetMessage", resetMessage.contains("启动加载页面（GAME_LOADING_PROGRESS）等待超时"))
            assertFalse("generic double-prefix regressed: $resetMessage", resetMessage.contains("会话重置失败：会话重置失败"))

            val autoRun = LabyrinthAutoRunWorkflow(
                startRun = { true },
                awaitRunFinished = { LabyrinthAutoRunRoundOutcome.Completed },
                resetSession = { false },
                resetFailureReason = { session.state.value.message },
            )
            val failure = autoRun.run(LabyrinthAutoRunConfig(accountId = 1L, targetRuns = 2)) as LabyrinthAutoRunResult.Failure
            assertEquals(resetMessage, failure.message)
        } finally {
            session.stop()
        }
    }

    @Test
    fun `pause blocks terminate and relaunch, preserves paused against frames, and stop cancels active flow`() = runBlocking {
        val manager = AutomationSessionManager()
        val backend = FakeBackend(kind = ClientTerminationKind.FORCE_STOP)
        val clock = AtomicLong(1_000L)
        val saveEntered = CompletableDeferred<Unit>()
        val releaseSave = CompletableDeferred<Unit>()
        val readyCalls = AtomicInteger(0)
        val session = GameSessionResetWorkflow(
            sessionManager = manager,
            backend = backend,
            captureActive = { true },
            processorFactory = { { error("unused") } },
            blockClassifier = { SessionBlockKind.NONE },
            presence = FixedGameClientPresenceObserver(foreground = true),
            clock = clock::get,
            totalTimeoutMillis = 5_000L,
            onNextRoundReady = { readyCalls.incrementAndGet() },
            debugLog = {},
        )
        val planner = LabyrinthEntryActionPlanner()
        fun idleFrame() = LabyrinthEntryFrameResult(
            observation = LabyrinthEntryPageObservation(
                state = LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE,
                confidence = 0.95,
                stateScores = mapOf(LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE to 0.95),
                anchorScores = LabyrinthAnchorScores(EntryAnchorId.required.associateWith { 0.0 }),
                reason = null,
            ),
            matchedFeatures = emptyList(),
            elapsedMillis = 1L,
            frameWidth = 1920,
            frameHeight = 1080,
        )

        try {
            assertTrue(session.runOnceAfterRound(saveResult = {
                saveEntered.complete(Unit)
                releaseSave.await()
            }))
            withTimeout(2_000L) { saveEntered.await() }
            assertTrue(session.setPaused(true))
            releaseSave.complete(Unit)
            // Advance clock far past totalTimeoutMillis while paused; flow must stay paused without advancing or timing out.
            clock.addAndGet(30_000L)
            delay(400L)

            assertTrue(session.state.value.running)
            assertTrue(session.state.value.paused)
            assertEquals(0, backend.terminateCalls)
            assertEquals(0, backend.relaunchCalls)
            assertEquals(0, readyCalls.get())

            // Simulate a late frame observation while paused; paused must not be overwritten or reach READY.
            val sessionId = requireNotNull(session.state.value.sessionId)
            invokeObservation(session, sessionId, idleFrame(), planner)
            delay(100L)
            assertTrue(session.state.value.paused)
            assertEquals(0, readyCalls.get())
            assertFalse(session.state.value.stage == GameSessionResetStage.READY_FOR_NEXT_ROUND)

            assertTrue(session.stop("用户停止"))
            assertFalse(session.state.value.running)
            assertFalse(session.state.value.paused)
            assertEquals(GameSessionResetStatus.STOPPED, session.state.value.status)
            assertEquals(0, backend.terminateCalls)
            assertEquals(0, backend.relaunchCalls)
        } finally {
            releaseSave.complete(Unit)
            session.stop()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `cold start holds pre title loading without arming clicks and rejects non ready completion pages`() = runTest {
        val logs = mutableListOf<String>()
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                pageActionIntervalMillis = 100L,
                preAnnouncementClickIntervalMillis = 100L,
                maxPreAnnouncementClicks = 2,
            ),
        )
        val session = expiryWorkflow(
            backend = FakeBackend(kind = ClientTerminationKind.FORCE_STOP),
            planner = planner,
            debugLog = logs::add,
        )
        try {
            val started = session.start(clientHardClosed = true) as GameSessionResetStartResult.Started
            testScheduler.runCurrent()
            assertEquals(GameSessionResetStage.WAITING_LOGIN, session.state.value.stage)

            // Pre-title GAME_LOADING_PROGRESS must not arm pre-announcement clicks or drive the planner.
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.GAME_LOADING_PROGRESS), planner)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(200L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.UNKNOWN), planner)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(200L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.UNKNOWN), planner)
            testScheduler.runCurrent()
            assertEquals(0, session.state.value.actionCount)

            // Title confirms cold start and executes TITLE_CONTINUE.
            testScheduler.advanceTimeBy(200L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.TITLE_WAITING_TAP), planner)
            testScheduler.runCurrent()
            assertEquals(1, session.state.value.actionCount)
            assertTrue(logs.any { it.contains("cold-start confirmed") })

            // BATTLE_FAILED and mid-run Complete pages must never prematurely complete a cold-start reset.
            testScheduler.advanceTimeBy(200L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.BATTLE_FAILED), planner)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(300L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.BATTLE_FAILED), planner)
            testScheduler.runCurrent()
            assertTrue(session.state.value.running)
            assertFalse(session.state.value.stage == GameSessionResetStage.READY_FOR_NEXT_ROUND)

            testScheduler.advanceTimeBy(200L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.EVENT_CHOICE), planner)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(300L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.EVENT_CHOICE), planner)
            testScheduler.runCurrent()
            assertTrue(session.state.value.running)
            assertFalse(session.state.value.stage == GameSessionResetStage.READY_FOR_NEXT_ROUND)
            assertTrue(session.state.value.message.orEmpty().contains("会话重置忽略非目标完成页：EVENT_CHOICE"))

            // Reaching Dawn Realm home still completes the reset normally.
            testScheduler.advanceTimeBy(200L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE), planner)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(300L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE), planner)
            testScheduler.advanceUntilIdle()
            assertEquals(GameSessionResetStage.READY_FOR_NEXT_ROUND, session.state.value.stage)
            assertEquals(GameSessionResetStatus.STOPPED, session.state.value.status)
        } finally {
            session.stop()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `cold start resets planner timeout on title arrival and logs redacted ocr diagnostics on failure`() = runTest {
        val logs = mutableListOf<String>()
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                pageActionIntervalMillis = 100L,
                titleTapIntervalMillis = 100L,
                preAnnouncementTimeoutMillis = 500L,
                preAnnouncementLoadingTimeoutMillis = 500L,
                characterAcquisitionTimeoutMillis = 500L,
                totalTimeoutMillis = 1_000L,
            ),
        )
        val session = expiryWorkflow(
            backend = FakeBackend(kind = ClientTerminationKind.FORCE_STOP),
            planner = planner,
            debugLog = logs::add,
        )
        try {
            val started = session.start(clientHardClosed = true) as GameSessionResetStartResult.Started
            testScheduler.runCurrent()

            // Slow cold boot far past planner.totalTimeoutMillis (1_000ms) must not fail once title appears.
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.UNKNOWN), planner)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(25_000L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.TITLE_WAITING_TAP), planner)
            testScheduler.runCurrent()
            assertTrue(session.state.value.running)
            assertEquals(1, session.state.value.actionCount)

            // Disarm pre-announcement clicks via stable announcement close.
            testScheduler.advanceTimeBy(100L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.HOME_ANNOUNCEMENT), planner)
            testScheduler.runCurrent()
            assertEquals(2, session.state.value.actionCount)

            // Unrecognized popup carries OCR text with a secret token; timeout frame has null OCR.
            testScheduler.advanceTimeBy(100L)
            val unknownWithOcr = frame(LabyrinthEntryPageState.UNKNOWN).copy(
                observation = LabyrinthEntryPageObservation(
                    state = LabyrinthEntryPageState.UNKNOWN,
                    confidence = 0.0,
                    stateScores = mapOf(LabyrinthEntryPageState.HOME_ANNOUNCEMENT to 0.32),
                    anchorScores = LabyrinthAnchorScores(EntryAnchorId.required.associateWith { 0.0 }),
                    reason = "entry-page-untrusted",
                ),
                eventOcrDiagnostics = LabyrinthEventOcrDiagnostics(
                    status = "NO_CATALOG_MATCH",
                    rawText = "每日登录弹窗\ntoken=secret123 确认关闭",
                ),
            )
            invokeObservation(session, started.sessionId, unknownWithOcr, planner)
            testScheduler.runCurrent()

            testScheduler.advanceTimeBy(900L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.UNKNOWN), planner)
            testScheduler.advanceUntilIdle()

            assertEquals(GameSessionResetStatus.ERROR, session.state.value.status)
            assertEquals(GameSessionResetStage.FAILED, session.state.value.stage)
            assertTrue(session.state.value.message.orEmpty().contains("入口流程超过总超时"))
            assertTrue(
                "wait log missing redacted OCR: $logs",
                logs.any {
                    it.startsWith("wait ") &&
                        it.contains("HOME_ANNOUNCEMENT:0.32") &&
                        it.contains("ocrStatus=NO_CATALOG_MATCH") &&
                        it.contains("每日登录弹窗 token=<redacted> 确认关闭")
                },
            )
            assertTrue(
                "failed log should retain last redacted OCR: $logs",
                logs.any {
                    it.startsWith("failed ") &&
                        it.contains("入口流程超过总超时") &&
                        it.contains("每日登录弹窗 token=<redacted> 确认关闭")
                },
            )
            assertFalse("secret token leaked in reset logs: $logs", logs.any { it.contains("secret123") })
        } finally {
            session.stop()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `waiting login relaunches client every 60s up to max attempts while unobserved and stops once observed`() = runTest {
        val backend = FakeBackend(kind = ClientTerminationKind.FORCE_STOP)
        var foreground = false
        val logs = mutableListOf<String>()
        val planner = LabyrinthEntryActionPlanner(LabyrinthEntryActionPlannerConfig(stableFrames = 1))
        val session = expiryWorkflow(
            backend = backend,
            planner = planner,
            debugLog = logs::add,
            presence = object : GameClientPresenceObserver {
                override suspend fun isGameForeground() = foreground
                override suspend fun observeForeground() = GameClientForegroundObservation(foreground, "game", if (foreground) "game" else "launcher")
            },
        )
        try {
            val started = session.start(clientHardClosed = true) as GameSessionResetStartResult.Started
            testScheduler.runCurrent()
            assertEquals(GameSessionResetStage.WAITING_LOGIN, session.state.value.stage)
            // Initial cold start triggered 1 relaunch; 59s later no retry yet.
            assertEquals(1, backend.relaunchCalls)
            testScheduler.advanceTimeBy(59_000L)
            assertEquals(1, backend.relaunchCalls)

            // Crossing 60s triggers retry #1.
            testScheduler.advanceTimeBy(2_000L)
            assertEquals(2, backend.relaunchCalls)
            assertTrue(logs.any { it.startsWith("login-relaunch attempt=1") })

            // A foreground interval resets the timer. A later loss starts a fresh 60-second wait.
            foreground = true
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.TITLE_WAITING_TAP), planner)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(40_000L)
            assertEquals(2, backend.relaunchCalls)
            foreground = false
            testScheduler.advanceTimeBy(59_000L)
            assertEquals(2, backend.relaunchCalls)
            testScheduler.advanceTimeBy(4_000L)
            assertEquals(3, backend.relaunchCalls)
            testScheduler.advanceTimeBy(20_000L)
            val timeout = session.state.value.message.orEmpty()
            assertTrue(timeout, "超时" in timeout && "WAITING_LOGIN" in timeout && "launcher" in timeout)
        } finally {
            session.stop()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `foreign verification frames keep the original deadline and allow relaunch from pending`() = runTest {
        val backend = FakeBackend()
        val planner = LabyrinthEntryActionPlanner()
        // Xiaomi Account is an authenticator for a different server.
        val presence = LoginForeground(GameServer.CN_HUAWEI, "com.xiaomi.account")
        val session = expiryWorkflow(backend, planner, presence)
        try {
            val started = session.start() as GameSessionResetStartResult.Started
            for (time in listOf(1_000L, 30_000L, 90_000L, 150_000L, 179_000L)) {
                testScheduler.advanceTimeBy(time - testScheduler.currentTime)
                invokeObservation(session, started.sessionId, verificationFrame(), planner)
                testScheduler.runCurrent()
                assertEquals("等待公主连结回到前台", session.state.value.message)
                assertEquals(0, session.state.value.actionCount)
            }
            assertEquals(3, backend.relaunchCalls)
            testScheduler.advanceTimeBy(1_250L)
            assertEquals(GameSessionResetStage.FAILED, session.state.value.stage)
            assertTrue(session.state.value.message.orEmpty().contains("超时"))
        } finally { session.stop() }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `polling resumes bounded login recovery when the authenticator loses foreground without another frame`() = runTest {
        val backend = FakeBackend()
        val planner = LabyrinthEntryActionPlanner()
        val presence = LoginForeground(GameServer.CN_XIAOMI, "com.xiaomi.account")
        val session = expiryWorkflow(backend, planner, presence)
        try {
            val started = session.start(clientHardClosed = true) as GameSessionResetStartResult.Started
            testScheduler.runCurrent()
            invokeObservation(session, started.sessionId, verificationFrame(), planner)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(65_000L)
            assertEquals("请在模拟器完成验证，完成后会自动继续", session.state.value.message)
            assertEquals(1, backend.relaunchCalls)

            presence.observed = "com.android.launcher"
            testScheduler.advanceTimeBy(3_000L)
            assertEquals("等待公主连结回到前台", session.state.value.message)
            testScheduler.advanceTimeBy(60_000L)
            assertEquals(2, backend.relaunchCalls)
            testScheduler.advanceUntilIdle()
            assertEquals(GameSessionResetStage.FAILED, session.state.value.stage)
            assertTrue(session.state.value.message.orEmpty().contains("超时"))
        } finally { session.stop() }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `cold start holds manual login without taps then recovers a post-title disconnect`() = runTest {
        val backend = FakeBackend(kind = ClientTerminationKind.SESSION_EXPIRY)
        val planner = LabyrinthEntryActionPlanner(LabyrinthEntryActionPlannerConfig(stableFrames = 1))
        val server = GameServer.CN_XIAOMI
        val presence = LoginForeground(server, server.packageName)
        val session = expiryWorkflow(backend, planner, presence)
        try {
            val started = session.start(clientHardClosed = true) as GameSessionResetStartResult.Started
            testScheduler.runCurrent()
            val unknown = frame(LabyrinthEntryPageState.UNKNOWN)
            for (foreground in listOf(server.packageName, "com.xiaomi.account")) {
                presence.observed = foreground
                invokeObservation(session, started.sessionId, verificationFrame(), planner)
                testScheduler.runCurrent()
                assertEquals("请在模拟器完成验证，完成后会自动继续", session.state.value.message)
                assertEquals(0, session.state.value.actionCount)
            }
            presence.observed = server.packageName
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.TITLE_WAITING_TAP), planner)
            testScheduler.runCurrent()
            assertTrue(session.state.value.actionCount > 0)
            repeat(2) {
                invokeObservation(session, started.sessionId, unknown, planner, SessionBlockKind.RECONNECT_PROMPTED)
                testScheduler.runCurrent()
                testScheduler.advanceTimeBy(1000)
            }
            assertEquals(1, backend.terminateCalls)
            assertEquals(GameSessionResetStage.WAITING_LOGIN, session.state.value.stage)
        } finally { session.stop() }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `cold start date change popup after title confirms and reuses game start flow to dawn realm`() = runTest {
        val backend = FakeBackend(kind = ClientTerminationKind.SESSION_EXPIRY)
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                pageActionIntervalMillis = 1L,
                titleTapIntervalMillis = 1L,
            ),
        )
        val taps = mutableListOf<com.landosol.toolbox.automation.AutomationAction>()
        val manager = AutomationSessionManager()
        val session = GameSessionResetWorkflow(
            sessionManager = manager,
            backend = backend,
            captureActive = { true },
            processorFactory = { { error("unused") } },
            blockClassifier = { SessionBlockKind.NONE },
            presence = FixedGameClientPresenceObserver(foreground = true),
            clock = { testScheduler.currentTime },
            actionScope = this,
            actionExecutor = SessionBoundActionExecutor(manager) { action ->
                taps += action
                AutomationBackendResult.Completed
            },
            entryActionPlannerFactory = { planner },
            debugLog = {},
        )
        val confirmRect = EntryPixelRect(750, 690, 415, 102)
        val dateChangeFrame = LabyrinthEntryFrameResult(
            observation = LabyrinthEntryPageObservation(
                state = LabyrinthEntryPageState.UNKNOWN,
                confidence = 0.0,
                stateScores = emptyMap(),
                anchorScores = LabyrinthAnchorScores(
                    mapOf(
                        EntryAnchorId.SESSION_DATE_CHANGE_TITLE to 0.94,
                        EntryAnchorId.SESSION_DATE_CHANGE_CONFIRM to 0.92,
                    ),
                ),
            ),
            matchedFeatures = emptyList(),
            elapsedMillis = 1L,
            anchorMatches = mapOf(
                EntryAnchorId.SESSION_DATE_CHANGE_CONFIRM to EntryAnchorMatch(0.92, confirmRect),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )

        try {
            val started = session.start(clientHardClosed = true) as GameSessionResetStartResult.Started
            testScheduler.runCurrent()
            assertEquals(GameSessionResetStage.WAITING_LOGIN, session.state.value.stage)

            // Cold start confirms TITLE and enters HOME.
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.TITLE_WAITING_TAP), planner)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(250L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.HOME), planner)
            testScheduler.runCurrent()
            assertEquals(GameSessionResetStage.NAVIGATING_HOME, session.state.value.stage)
            assertEquals(2, taps.size)

            // 5:00 AM daily reset popup appears over HOME: wait for stability, then confirm and return to WAITING_LOGIN.
            testScheduler.advanceTimeBy(100L)
            invokeObservation(session, started.sessionId, dateChangeFrame, planner)
            testScheduler.runCurrent()
            assertEquals(2, taps.size)
            testScheduler.advanceTimeBy(250L)
            invokeObservation(session, started.sessionId, dateChangeFrame, planner)
            testScheduler.runCurrent()
            assertEquals(3, taps.size)
            val confirmTap = taps.last() as com.landosol.toolbox.automation.AutomationAction.Tap
            assertEquals(957.5f, confirmTap.point.x, 0.01f)
            assertEquals(741f, confirmTap.point.y, 0.01f)
            assertEquals(GameSessionResetStage.WAITING_LOGIN, session.state.value.stage)

            // After confirmation, game returns to TITLE -> HOME -> ADVENTURE -> DAWN_REALM_HOME_IDLE.
            testScheduler.advanceTimeBy(250L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.TITLE_WAITING_TAP), planner)
            testScheduler.runCurrent()
            assertEquals(4, taps.size)
            testScheduler.advanceTimeBy(250L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.HOME), planner)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(250L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.ADVENTURE), planner)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(250L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE), planner)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(250L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE), planner)
            testScheduler.advanceUntilIdle()

            assertEquals(GameSessionResetStatus.STOPPED, session.state.value.status)
            assertEquals(GameSessionResetStage.READY_FOR_NEXT_ROUND, session.state.value.stage)
            assertEquals(SessionBlockKind.NONE, session.state.value.lastBlock)
        } finally {
            session.stop()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `cold start date change popup before title still fails as surviving process`() = runTest {
        val backend = FakeBackend(kind = ClientTerminationKind.SESSION_EXPIRY)
        val planner = LabyrinthEntryActionPlanner(LabyrinthEntryActionPlannerConfig(stableFrames = 1))
        val session = expiryWorkflow(backend, planner)
        val confirmRect = EntryPixelRect(750, 690, 415, 102)
        val dateChangeFrame = LabyrinthEntryFrameResult(
            observation = LabyrinthEntryPageObservation(
                state = LabyrinthEntryPageState.UNKNOWN,
                confidence = 0.0,
                stateScores = emptyMap(),
                anchorScores = LabyrinthAnchorScores(
                    mapOf(
                        EntryAnchorId.SESSION_DATE_CHANGE_TITLE to 0.94,
                        EntryAnchorId.SESSION_DATE_CHANGE_CONFIRM to 0.92,
                    ),
                ),
            ),
            matchedFeatures = emptyList(),
            elapsedMillis = 1L,
            anchorMatches = mapOf(
                EntryAnchorId.SESSION_DATE_CHANGE_CONFIRM to EntryAnchorMatch(0.92, confirmRect),
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )
        try {
            val started = session.start(clientHardClosed = true) as GameSessionResetStartResult.Started
            testScheduler.runCurrent()
            invokeObservation(session, started.sessionId, dateChangeFrame, planner)
            testScheduler.advanceUntilIdle()

            assertEquals(GameSessionResetStatus.ERROR, session.state.value.status)
            assertEquals(GameSessionResetStage.FAILED, session.state.value.stage)
            assertTrue(session.state.value.message.orEmpty().contains("大退未生效"))
        } finally {
            session.stop()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `returning directly to title from navigating home resets planner and completes reset`() = runTest {
        val backend = FakeBackend(kind = ClientTerminationKind.SESSION_EXPIRY)
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                pageActionIntervalMillis = 1L,
                titleTapIntervalMillis = 1L,
                preAnnouncementTimeoutMillis = 5_000L,
                characterAcquisitionTimeoutMillis = 5_000L,
                totalTimeoutMillis = 10_000L,
            ),
        )
        val actionCount = AtomicInteger()
        val session = expiryWorkflow(backend, planner, onAction = { actionCount.incrementAndGet() })
        try {
            val started = session.start(clientHardClosed = true) as GameSessionResetStartResult.Started
            testScheduler.runCurrent()
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.TITLE_WAITING_TAP), planner)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(250L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.HOME), planner)
            testScheduler.runCurrent()
            assertEquals(GameSessionResetStage.NAVIGATING_HOME, session.state.value.stage)

            // Game jumps straight back to TITLE_WAITING_TAP after 8s; resetting planner refreshes its budget.
            testScheduler.advanceTimeBy(8_000L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.TITLE_WAITING_TAP), planner)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(250L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.TITLE_WAITING_TAP), planner)
            testScheduler.runCurrent()
            assertEquals(GameSessionResetStage.WAITING_LOGIN, session.state.value.stage)
            assertEquals(3, actionCount.get())

            testScheduler.advanceTimeBy(3_000L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE), planner)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(250L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE), planner)
            testScheduler.advanceUntilIdle()

            assertEquals(GameSessionResetStatus.STOPPED, session.state.value.status)
            assertEquals(GameSessionResetStage.READY_FOR_NEXT_ROUND, session.state.value.stage)
        } finally {
            session.stop()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `cold start download prompt and long download progress extend reset deadline cleanly`() = runTest {
        val backend = FakeBackend(kind = ClientTerminationKind.FORCE_STOP)
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                pageActionIntervalMillis = 1L,
                titleTapIntervalMillis = 1L,
                entryRedundancyActionIntervalMillis = 100L,
                preAnnouncementTimeoutMillis = 5_000L,
                preAnnouncementLoadingTimeoutMillis = 10_000L,
                characterAcquisitionTimeoutMillis = 5_000L,
                totalTimeoutMillis = 20_000L,
                downloadStallTimeoutMillis = 30_000L,
                maxDownloadTotalMillis = 120_000L,
            ),
        )
        val actionCount = AtomicInteger()
        val manager = AutomationSessionManager()
        val session = GameSessionResetWorkflow(
            sessionManager = manager,
            backend = backend,
            captureActive = { true },
            processorFactory = { { error("unused") } },
            blockClassifier = { error("unused") },
            presence = FixedGameClientPresenceObserver(foreground = true),
            clock = { testScheduler.currentTime },
            actionScope = this,
            actionExecutor = SessionBoundActionExecutor(manager) {
                actionCount.incrementAndGet()
                AutomationBackendResult.Completed
            },
            entryActionPlannerFactory = { planner },
            totalTimeoutMillis = 20_000L,
        )
        try {
            val started = session.start(clientHardClosed = true) as GameSessionResetStartResult.Started
            testScheduler.runCurrent()
            // Confirm cold start on title screen and tap title.
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.TITLE_WAITING_TAP), planner)
            testScheduler.runCurrent()
            assertEquals(1, actionCount.get())

            // Data download dialog appears -> clicks no-voice / confirm.
            testScheduler.advanceTimeBy(500L)
            val downloadPromptFrame = frame(LabyrinthEntryPageState.UNKNOWN).copy(
                entryRedundancy = LabyrinthEntryRedundancyObservation(
                    kind = LabyrinthEntryRedundancyKind.DOWNLOAD_PROMPT,
                    label = "数据下载弹窗：优先选择「无语音」",
                    targetRect = EntryPixelRect(1100, 520, 180, 60),
                    targetText = "无语音",
                    capturedAtMillis = testScheduler.currentTime,
                    evidenceId = 1L,
                ),
            )
            invokeObservation(session, started.sessionId, downloadPromptFrame, planner)
            testScheduler.runCurrent()
            assertEquals(2, actionCount.get())

            // Download lasts 35s (beyond the 20s reset totalTimeoutMillis!) while making progress.
            var evidence = 2L
            for (pct in listOf("10%", "30%", "55%", "80%", "99%")) {
                testScheduler.advanceTimeBy(7_000L)
                val progressFrame = frame(LabyrinthEntryPageState.GAME_LOADING_PROGRESS).copy(
                    entryRedundancy = LabyrinthEntryRedundancyObservation(
                        kind = LabyrinthEntryRedundancyKind.DOWNLOAD_IN_PROGRESS,
                        label = "正在下载游戏数据（$pct）",
                        progressText = pct,
                        capturedAtMillis = testScheduler.currentTime,
                        evidenceId = evidence++,
                    ),
                )
                invokeObservation(session, started.sessionId, progressFrame, planner)
                testScheduler.runCurrent()
                assertTrue("session should remain running during download at $pct", session.state.value.running)
            }

            // Download completes and reaches Dawn Realm home -> READY_FOR_NEXT_ROUND!
            testScheduler.advanceTimeBy(1_000L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE), planner)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(300L)
            invokeObservation(session, started.sessionId, frame(LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE), planner)
            testScheduler.advanceUntilIdle()

            assertEquals(GameSessionResetStatus.STOPPED, session.state.value.status)
            assertEquals(GameSessionResetStage.READY_FOR_NEXT_ROUND, session.state.value.stage)
        } finally {
            session.stop()
        }
    }
}

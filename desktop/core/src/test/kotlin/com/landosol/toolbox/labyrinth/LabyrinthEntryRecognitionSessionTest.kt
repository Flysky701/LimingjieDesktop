package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.automation.AutomationSessionManager
import com.landosol.toolbox.automation.AutomationSessionId
import com.landosol.toolbox.automation.AutomationMode
import com.landosol.toolbox.automation.AutomationBackendResult
import com.landosol.toolbox.automation.SessionBoundActionExecutor
import com.landosol.toolbox.automation.TaskConfigurationGate
import com.landosol.toolbox.automation.capture.CaptureFrameBus
import com.landosol.toolbox.labyrinth.batch.LabyrinthRunTerminalEvent
import com.landosol.toolbox.labyrinth.kernel.planning.ModelBattlePassEstimator
import com.landosol.toolbox.labyrinth.kernel.planning.OfficialRouteSolverBudgetExceededException
import com.landosol.toolbox.labyrinth.kernel.planning.ScoreTargetEvaluation
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValue
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueContext
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueEstimate
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueSource
import com.landosol.toolbox.labyrinth.kernel.strategy.ContextualBattleValueEstimator
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeSession
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.labyrinth.node.NodeTemplateSet
import com.landosol.toolbox.labyrinth.vision.EntryAnchorId
import com.landosol.toolbox.labyrinth.vision.EntryAnchorMatch
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthArenaEvent
import com.landosol.toolbox.labyrinth.vision.LabyrinthAnchorScores
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryFrameResult
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.labyrinth.vision.LabyrinthEventChoiceObservation
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import com.landosol.toolbox.protocol.labyrinth.LabyrinthOpeningRelicState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

class LabyrinthEntryRecognitionSessionTest {
    @Test fun persistentReconnectPromptPausesUntilManuallyResumed() = kotlinx.coroutines.runBlocking {
        val fixture = Batch2SessionFixture()
        try {
            fixture.start()
            val prompt = LabyrinthEntryFrameResult(LabyrinthEntryPageObservation(LabyrinthEntryPageState.UNKNOWN,
                0.0, emptyMap(), LabyrinthAnchorScores(mapOf(EntryAnchorId.SESSION_ERROR_TITLE to 0.95))),
                emptyList(), 0, frameWidth = 1920, frameHeight = 1080)
            fixture.feed(prompt, 100)
            fixture.feed(prompt, 10_099)
            assertFalse(fixture.session.state.value.paused)
            fixture.feed(prompt, 10_100)
            assertTrue(fixture.session.state.value.paused)
            assertTrue(fixture.session.state.value.message.orEmpty().contains("设备预览"))
            assertTrue(fixture.session.setPaused(false))
            val withButton = prompt.copy(anchorMatches = mapOf(EntryAnchorId.SESSION_RETURN_TITLE to
                EntryAnchorMatch(0.95, EntryPixelRect(756, 692, 410, 94))))
            var at = 11_000L
            repeat(34) {
                if (!fixture.session.state.value.paused) {
                    fixture.feed(withButton, at)
                    fixture.awaitActions()
                    at += 2_000L
                }
            }
            assertEquals(6, fixture.calls.get())
            assertTrue(fixture.session.state.value.paused)
        } finally { fixture.close() }
    }


    @Test fun `fork review waits for a meaningful change and shares its score gate`() = runTest {
        fun node(id: Long, column: Int, type: Int, vararg next: Long) =
            LabyrinthMapNode(1, column, if (id < 10) 1 else 2, id, type, null, next.toList(), next.isEmpty())
        val start = node(1, 1, Node.START, 2, 12)
        val normal = node(2, 2, Node.NORMAL_BATTLE, 3)
        val fork = node(3, 3, Node.NORMAL_BATTLE, 4, 14)
        val planned = node(4, 4, Node.NORMAL_BATTLE, 5, 15)
        val deviation = node(14, 4, Node.NORMAL_BATTLE, 5, 15)
        val routeNodes = listOf(start, normal, fork, planned, node(5, 5, Node.NORMAL_BATTLE))
        val fullMap = routeNodes + listOf(node(12, 2, Node.NORMAL_BATTLE, 3), deviation, node(15, 5, Node.NORMAL_BATTLE))
        val nodeSession = LabyrinthNodeSession().apply { initialize(fullMap, routeNodes, NodeTemplateSet(emptyMap())) }
        val host = LabyrinthEntryRecognitionSession(sessionManager = AutomationSessionManager(),
            actionScope = this, captureActive = { true }, captureStop = {}, processorFactory = { { error("offline fixture") } })
        fun field(name: String) = host.javaClass.getDeclaredField(name).apply { isAccessible = true }
        fun call(name: String, vararg args: Any) = host.javaClass.declaredMethods.single {
            it.name.substringBefore('-') == name
        }.apply { isAccessible = true }.invoke(host, *args)
        fun review() { call("maybeDynamicReplanAtFork", 1L, nodeSession, nodeSession.getState()) }
        val route = LabyrinthRouteJson(1, 1, 1, 1, false, false, LabyrinthThirdBlockChoice.EITHER.name,
            emptyList(), emptyList(), routeNodes.map { it.toLabyrinthNodeJson() }, fullMap.map { it.toLabyrinthNodeJson() },
            routeEvaluationMode = LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP.name)
        try {
            field("validatedRoute").set(host, route)
            field("nodeSession").set(host, nodeSession)
            field("activeRunTargetScore").setLong(host, 500L)
            field("openingRelicBaselineKnown").setBoolean(host, true)
            val roster = (1001..1005).map(Int::toString)
            @Suppress("UNCHECKED_CAST")
            (field("pendingAcquiredCharacterIds").get(host) as MutableSet<String>).addAll(roster)
            (field("alphaRupeeLedger").get(host) as LabyrinthAlphaRupeeLedger)
                .onAssetsConfirmed(roster, emptyList(), 0L, blockId = null)
            val dirty = field("forkReviewDirty").get(host) as AtomicBoolean
            val cache = field("lastCeilingEvaluation")

            review()
            nodeSession.afterClick(normal.blockId)
            call("recordBattleVictory", 100L, LabyrinthCombatKind.NORMAL, false)
            nodeSession.afterClick(fork.blockId)
            repeat(2) { review() }
            assertFalse(dirty.get())
            assertNull(cache.get(host))

            field("eventCompletionPendingSettle").setBoolean(host, true)
            call("synchronizeKernelEncounter", LabyrinthEntryPageState.NODE_SELECTION, 1000L)
            call("synchronizeKernelEncounter", LabyrinthEntryPageState.NODE_SELECTION, 4000L)
            assertTrue(dirty.get())
            review()
            assertFalse(dirty.get())
            val reviewedGate = requireNotNull(cache.get(host))
            call("evaluateMidRunScoreTargetIfNeeded", 1L, nodeSession.getState())
            review()
            assertSame(reviewedGate, cache.get(host))

            val purchase = host.javaClass.declaredClasses.single { it.simpleName == "LedgerPurchase" }
                .declaredConstructors.single().apply { isAccessible = true }.newInstance("offline-purchase", "40001", false, false)
            field("ledgerPurchase").set(host, purchase)
            call("commitLedgerPurchase", 5000L)
            assertTrue(dirty.get())
            review()
            assertFalse(dirty.get())

            call("completeLedgerAttempt", 1, 6000L)
            assertTrue(dirty.get())
            review()
            assertFalse(dirty.get())

            field("pendingNodeTransition").set(host, PendingNodeTransition(deviation.blockId, deviation.blockType,
                "普通战", 7000L, confirmationDispatchedAtMillis = 7100L))
            call("confirmPendingNodeTransition", 1L, LabyrinthEntryPageState.BATTLE_CHALLENGE, 7200L)
            assertEquals(deviation.blockId, nodeSession.getState().currentNodeId)
            assertTrue(dirty.get())
            review()
            assertFalse(dirty.get())
            assertEquals(listOf(1L, 2L, 3L, 14L), nodeSession.plannedRoute.take(4).map { it.blockId })
            assertTrue(nodeSession.currentRouteTarget()?.blockId in deviation.nextBlockIds)
        } finally { host.stop() }
    }

    @Test fun `fork replanning preserves six map EX wins only on difficulty five`() = runTest {
        fun node(id: Long, column: Int, type: Int, vararg next: Long, row: Int = 1) =
            LabyrinthMapNode(5, column, row, id, type, null, next.toList(), next.isEmpty())
        val start = node(1, 1, Node.START, 2)
        val clearedEx = (2L..5L).map { node(it, it.toInt(), Node.EX_BATTLE, it + 1) } +
            node(6, 6, Node.EX_BATTLE, 7, 8)
        val fork = node(7, 7, Node.LINK, 8, 9)
        val finalEx = node(8, 8, Node.EX_BATTLE)
        val relicBranch = (9L..12L).map { node(it, it.toInt() - 1, Node.RELIC, it + 1, row = 2) } +
            node(13, 12, Node.RELIC, row = 2)
        val routeNodes = listOf(start) + clearedEx + finalEx
        val fullMap = routeNodes + fork + relicBranch
        val route = LabyrinthRouteJson(1, 1, 5, 1, false, false, LabyrinthThirdBlockChoice.EITHER.name,
            emptyList(), emptyList(), routeNodes.map { it.toLabyrinthNodeJson() }, fullMap.map { it.toLabyrinthNodeJson() },
            routeEvaluationMode = LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP.name)
        val nodeSession = LabyrinthNodeSession().apply { initialize(fullMap, routeNodes, NodeTemplateSet(emptyMap())) }
        val host = LabyrinthEntryRecognitionSession(sessionManager = AutomationSessionManager(),
            actionScope = this, captureActive = { true }, processorFactory = { { error("offline fixture") } })
        fun field(name: String) = host.javaClass.getDeclaredField(name).apply { isAccessible = true }
        val replan = host.javaClass.declaredMethods.single { it.name.substringBefore('-') == "maybeDynamicReplanAtFork" }
            .apply { isAccessible = true }
        try {
            field("validatedRoute").set(host, route)
            field("nodeSession").set(host, nodeSession)
            val ledger = field("alphaRupeeLedger").get(host) as LabyrinthAlphaRupeeLedger
            for (ex in clearedEx) {
                nodeSession.afterClick(ex.blockId)
                ledger.onBattleWon(ex.blockId, ex.area, LabyrinthCombatKind.EX, timestampMillis = ex.blockId)
            }
            nodeSession.afterClick(fork.blockId)
            (field("forkReviewDirty").get(host) as AtomicBoolean).set(true)

            replan.invoke(host, 1L, nodeSession, nodeSession.getState())

            assertEquals(finalEx.blockId, nodeSession.currentRouteTarget()?.blockId)

            field("validatedRoute").set(host, route.copy(difficulty = 4))
            (field("forkReviewDirty").get(host) as AtomicBoolean).set(true)
            replan.invoke(host, 1L, nodeSession, nodeSession.getState())
            assertEquals(relicBranch.first().blockId, nodeSession.currentRouteTarget()?.blockId)
        } finally { host.stop() }
    }

    @Test fun `transfer refuses vision startup before capture and strategy reads`() = runTest {
        val gate = TaskConfigurationGate()
        val manager = AutomationSessionManager()
        val held = gate.beginTransfer { true }
        var captureChecks = 0
        var strategyCalls = 0
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager, configurationGate = gate,
            captureActive = { captureChecks++; true }, captureStop = {},
            strategyProvider = { strategyCalls++; LabyrinthStrategySnapshot(LabyrinthStrategySettings(), null) },
            processorFactory = { { error("no frames") } },
        )
        try {
            assertEquals(LabyrinthEntryRecognitionStartResult.Blocked(TaskConfigurationGate.TRANSFER_MESSAGE), session.start())
            assertEquals(0, captureChecks)
            assertEquals(0, strategyCalls)
            assertNull(manager.current())
            assertFalse(session.state.value.running)
        } finally {
            try { session.stop() } finally { held.close() }
        }
    }

    @Test fun `startup admission covers synchronous strategy initialization and releases on failure`() = runTest {
        val gate = TaskConfigurationGate()
        val manager = AutomationSessionManager()
        var strategyCalls = 0
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager, configurationGate = gate,
            captureActive = { true }, captureStop = {},
            strategyProvider = {
                strategyCalls++
                assertEquals(1, gate.state.value.admissions)
                assertThrows(IllegalStateException::class.java) { gate.beginTransfer { true }.close() }
                error("unavailable strategy")
            },
            processorFactory = { { error("no frames") } },
        )
        try {
            val result = session.start()
            assertEquals("strategy initialization must actually run", 1, strategyCalls)
            assertTrue(result is LabyrinthEntryRecognitionStartResult.Blocked)
            assertTrue((result as LabyrinthEntryRecognitionStartResult.Blocked).reason.contains("unavailable strategy"))
            assertNull(manager.current())
            assertFalse(session.state.value.running)
            assertEquals(TaskConfigurationGate.State(), gate.state.value)
            gate.beginTransfer { true }.close()
        } finally { session.stop() }
    }

    @Test fun `battle switches are captured once per run and saved changes apply after restart`() = runTest {
        var saved = LabyrinthStrategySettings()
        var strategyReads = 0
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = AutomationSessionManager(),
            captureActive = { true }, captureStop = {},
            strategyProvider = {
                strategyReads++
                LabyrinthStrategySnapshot(saved, null)
            },
            processorFactory = { { error("test does not dispatch frames") } },
        )
        val snapshotField = LabyrinthEntryRecognitionSession::class.java
            .getDeclaredField("battleStrategySettingsSnapshot").apply { isAccessible = true }
        fun captured() = snapshotField.get(session) as LabyrinthStrategySettings
        fun assertSwitches(expected: Boolean) {
            assertEquals(expected, captured().frontlineSurvivalGateEnabled)
            assertEquals(expected, captured().normalBattleSkipTeamSelectionEnabled)
            assertEquals(expected, labyrinthRequestsCurrentNormalBattleTeam(captured(), LabyrinthCombatKind.NORMAL, 0))
            assertFalse(labyrinthRequestsCurrentNormalBattleTeam(captured(), LabyrinthCombatKind.NORMAL, 1))
        }
        try {
            assertTrue(session.start() is LabyrinthEntryRecognitionStartResult.Started)
            assertSwitches(false)
            saved = LabyrinthStrategySettingsCodec.decode(LabyrinthStrategySettingsCodec.encode(
                saved.copy(frontlineSurvivalGateEnabled = true, normalBattleSkipTeamSelectionEnabled = true),
            ))
            assertSwitches(false)
            assertEquals(1, strategyReads)

            assertTrue(session.stop(releaseCapture = false))
            assertTrue(session.start() is LabyrinthEntryRecognitionStartResult.Started)
            assertSwitches(true)
            assertEquals(2, strategyReads)
            saved = LabyrinthStrategySettings() // Restore defaults for the next run only.
            assertSwitches(true)

            assertTrue(session.stop(releaseCapture = false))
            assertTrue(session.start() is LabyrinthEntryRecognitionStartResult.Started)
            assertSwitches(false)
            assertEquals(3, strategyReads)
        } finally { session.stop() }
    }

    @Test
    fun `result without a route does not end the run even after score timeout`() = runTest {
        val manager = AutomationSessionManager()
        val events = mutableListOf<LabyrinthRunTerminalEvent>()
        var now = 1_000L
        var taps = 0
        var captureStops = 0
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager, captureActive = { true }, captureStop = { captureStops++ },
            processorFactory = { { error("no capture needed") } }, clock = { now },
            actionExecutor = SessionBoundActionExecutor(manager) { taps++; AutomationBackendResult.Completed },
            actionsAvailable = { true }, runTerminalListener = { events += it }, actionScope = this,
        )
        assertTrue(session.startAutomation(accountId = 1L, runId = "result-run") is LabyrinthEntryRecognitionStartResult.Started)
        try {
        val sessionId = session.state.value.sessionId!!
        val method = session.javaClass.declaredMethods.single { it.name.startsWith("processFrameResult") }.apply { isAccessible = true }
        suspend fun feed(page: com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState, time: Long, score: Long? = null) {
            now = time
            val result = com.landosol.toolbox.labyrinth.vision.LabyrinthEntryFrameResult(
                observation = com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageObservation(
                    page, 1.0, mapOf(page to 1.0), com.landosol.toolbox.labyrinth.vision.LabyrinthAnchorScores(emptyMap())),
                matchedFeatures = emptyList(), elapsedMillis = 0, frameWidth = 1920, frameHeight = 1080, runResultScore = score,
            )
            suspendCoroutine { continuation: Continuation<Unit> ->
                try {
                    val value = method.invoke(session, sessionId.value, result, 1920, 1080, time, continuation)
                    if (value !== COROUTINE_SUSPENDED) continuation.resume(Unit)
                } catch (failure: InvocationTargetException) {
                    continuation.resumeWithException(failure.targetException)
                }
            }
        }
        val resultPage = com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState.RUN_CLEAR_RESULT
        feed(resultPage, 61_000)
        feed(resultPage, 61_500)
        feed(resultPage, 62_500, 46_000)
        feed(resultPage, 63_500, 46_000)
        runCurrent()
        feed(resultPage, 70_000, 46_000)
        runCurrent()
        assertTrue(events.isEmpty())
        assertTrue(session.state.value.running)
        org.junit.Assert.assertNull(session.state.value.runSummary)
        org.junit.Assert.assertEquals(0, taps)
        org.junit.Assert.assertEquals(0, captureStops)
        } finally { session.stop() }
    }
    @Test
    fun `starts dry run and releases the shared automation session`() = runTest {
        val manager = AutomationSessionManager()
        var captureStopCalls = 0
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager,
            captureActive = { true },
            captureStop = { captureStopCalls++ },
            processorFactory = { { error("test does not dispatch frames") } },
        )

        val result = session.start()

        assertTrue(result is LabyrinthEntryRecognitionStartResult.Started)
        assertTrue(session.state.value.running)
        assertTrue(manager.current()?.mode == AutomationMode.LABYRINTH)
        assertTrue(manager.current()?.dryRun == true)

        assertTrue(session.stop())
        assertFalse(session.state.value.running)
        assertTrue(manager.current() == null)
        assertTrue(captureStopCalls == 1)
    }

    @Test
    fun `stop can end the run while keeping the capture session for the next run`() = runTest {
        val manager = AutomationSessionManager()
        var captureStopCalls = 0
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager,
            captureActive = { true },
            captureStop = { captureStopCalls++ },
            processorFactory = { { error("test does not dispatch frames") } },
        )

        assertTrue(session.start() is LabyrinthEntryRecognitionStartResult.Started)
        assertTrue(session.stop("handing off to reroll", releaseCapture = false))

        // Run lifetime ended: shared automation session and frame ownership are released.
        assertFalse(session.state.value.running)
        assertTrue(manager.current() == null)
        assertTrue(CaptureFrameBus.currentOwner() == null)
        // Capture lifetime continues: the projection is untouched.
        assertTrue(captureStopCalls == 0)

        // A second run can start on the same capture without a new authorization.
        assertTrue(session.start() is LabyrinthEntryRecognitionStartResult.Started)
        assertTrue(session.stop())
        assertTrue(captureStopCalls == 1)
    }

    @Test
    fun `stop without an active run still honours the capture flag`() = runTest {
        var captureStopCalls = 0
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = AutomationSessionManager(),
            captureActive = { true },
            captureStop = { captureStopCalls++ },
            processorFactory = { { error("test does not dispatch frames") } },
        )

        assertFalse(session.stop(releaseCapture = false))
        assertTrue(captureStopCalls == 0)
        assertFalse(session.stop())
        assertTrue(captureStopCalls == 1)
    }

    @Test
    fun `run logic stops keep capture alive while a batch owns the run`() = runTest {
        val manager = AutomationSessionManager()
        var captureStopCalls = 0
        val events = mutableListOf<LabyrinthRunTerminalEvent>()
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager,
            captureActive = { true },
            captureStop = { captureStopCalls++ },
            processorFactory = { { error("test does not dispatch frames") } },
            actionExecutor = SessionBoundActionExecutor(manager) { AutomationBackendResult.Completed },
            actionsAvailable = { true },
            runTerminalListener = { events += it },
        )

        // Batch-owned: a planner/terminal-page stop must not touch capture.
        assertTrue(session.startAutomation(accountId = 1L, runId = "b1-run001") is LabyrinthEntryRecognitionStartResult.Started)
        assertTrue(session.stopFromRunLogic("已完成最终结算并返回黎明界主页"))
        awaitEvent(events)
        assertTrue(captureStopCalls == 0)
        assertTrue(manager.current() == null)
        assertTrue(events.single().runId == "b1-run001")

        // Interactive: the same stop releases capture as before.
        events.clear()
        assertTrue(session.startAutomation(accountId = 1L) is LabyrinthEntryRecognitionStartResult.Started)
        assertTrue(session.stopFromRunLogic("点击被拒绝：test"))
        settle()
        assertTrue(captureStopCalls == 1)
        assertTrue(events.isEmpty())
    }

    @Test
    fun `batch run reports a formal terminal event and an interactive run reports none`() = runTest {
        val manager = AutomationSessionManager()
        val events = mutableListOf<LabyrinthRunTerminalEvent>()
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager,
            captureActive = { true },
            processorFactory = { { error("test does not dispatch frames") } },
            actionExecutor = SessionBoundActionExecutor(manager) { AutomationBackendResult.Completed },
            actionsAvailable = { true },
            runTerminalListener = { events += it },
        )

        // Batch-owned run stopped by the user (capture released, no explicit outcome).
        assertTrue(session.startAutomation(accountId = 1L, runId = "b1-run001") is LabyrinthEntryRecognitionStartResult.Started)
        assertTrue(session.stop("用户停止"))
        awaitEvent(events)
        assertTrue(events.single() is LabyrinthRunTerminalEvent.UserStopped)
        assertTrue(events.single().runId == "b1-run001")

        // Batch-owned run stopped for the reroll handoff: capture retained, no explicit outcome
        // set by the test path, so it is an unexplained stop the batch must not count.
        events.clear()
        assertTrue(session.startAutomation(accountId = 1L, runId = "b1-run002") is LabyrinthEntryRecognitionStartResult.Started)
        assertTrue(session.stop("环境异常", releaseCapture = false))
        awaitEvent(events)
        assertTrue(events.single() is LabyrinthRunTerminalEvent.FatalUnknown)

        // Interactive run: no run id, no event.
        events.clear()
        assertTrue(session.startAutomation(accountId = 1L) is LabyrinthEntryRecognitionStartResult.Started)
        assertTrue(session.stop())
        settle()
        assertTrue(events.isEmpty())
    }

    @Test
    fun `blocks before loading templates when capture is unavailable`() = runTest {
        var factoryCalled = false
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = AutomationSessionManager(),
            captureActive = { false },
            processorFactory = {
                factoryCalled = true
                error("must not load")
            },
        )

        val result = session.start()

        assertTrue(result is LabyrinthEntryRecognitionStartResult.Blocked)
        assertFalse(factoryCalled)
        assertTrue(session.state.value.message.orEmpty().contains("横屏"))
        assertTrue(session.state.value.status == LabyrinthEntryRecognitionStatus.ERROR)
    }

    @Test
    fun `live mode blocks before templates when accessibility is unavailable`() = runTest {
        var factoryCalled = false
        val manager = AutomationSessionManager()
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager,
            captureActive = { true },
            processorFactory = {
                factoryCalled = true
                error("must not load")
            },
            actionExecutor = SessionBoundActionExecutor(manager) { AutomationBackendResult.Completed },
            actionsAvailable = { false },
        )

        val result = session.startAutomation()

        assertTrue(result is LabyrinthEntryRecognitionStartResult.Blocked)
        assertFalse(factoryCalled)
        assertTrue(manager.current() == null)
    }

    @Test
    fun `live mode checks desktop touch connection before capture`() = runTest {
        var captureChecked = false
        val manager = AutomationSessionManager()
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager,
            captureActive = {
                captureChecked = true
                false
            },
            processorFactory = { error("must not load") },
            actionExecutor = SessionBoundActionExecutor(manager) { AutomationBackendResult.Completed },
            actionsAvailable = { false },
        )

        val result = session.startAutomation()

        assertTrue(result is LabyrinthEntryRecognitionStartResult.Blocked)
        assertFalse(captureChecked)
        assertTrue(session.state.value.message?.contains("触控服务未就绪") == true)
    }

    @Test
    fun `live mode owns a non dry run session and launches the game`() = runTest {
        var launchCalls = 0
        val manager = AutomationSessionManager()
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager,
            captureActive = { true },
            processorFactory = { { error("test does not dispatch frames") } },
            actionExecutor = SessionBoundActionExecutor(manager) { AutomationBackendResult.Completed },
            actionsAvailable = { true },
            gameLauncher = { launchCalls++; true },
        )

        val result = session.startAutomation()

        assertTrue(result is LabyrinthEntryRecognitionStartResult.Started)
        assertFalse(session.state.value.dryRun)
        assertFalse(manager.current()!!.dryRun)
        assertTrue(launchCalls == 1)
        assertTrue(session.stop())
    }

    @Test
    fun `cancelling a suspended game launch releases startup resources and propagates cancellation`() = runTest {
        val manager = AutomationSessionManager()
        var captureStops = 0
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager,
            captureActive = { true },
            captureStop = { captureStops++ },
            processorFactory = { { error("unused") } },
            actionExecutor = SessionBoundActionExecutor(manager) { AutomationBackendResult.Completed },
            actionsAvailable = { true },
            gameLauncher = { assertNotNull(manager.current()); awaitCancellation() },
        )

        assertNull(withTimeoutOrNull(100L) { session.startAutomation(runId = "cancelled-start") })
        assertEquals(LabyrinthEntryRecognitionStatus.STOPPED, session.state.value.status)
        assertNull(session.state.value.sessionId)
        assertNull(manager.current())
        assertNull(CaptureFrameBus.currentOwner())
        assertEquals(1, captureStops)
    }

    @Test
    fun `failed game launch releases capture and shared session`() = runTest {
        val manager = AutomationSessionManager()
        var captureStopCalls = 0
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager,
            captureActive = { true },
            captureStop = { captureStopCalls++ },
            processorFactory = { { error("test does not dispatch frames") } },
            actionExecutor = SessionBoundActionExecutor(manager) { AutomationBackendResult.Completed },
            actionsAvailable = { true },
            gameLauncher = { false },
        )

        val result = session.startAutomation()

        assertTrue(result is LabyrinthEntryRecognitionStartResult.Blocked)
        assertTrue(manager.current() == null)
        assertTrue(CaptureFrameBus.currentOwner() == null)
        assertTrue(captureStopCalls == 1)
    }

    @Test fun `session starting on a saved node has partial time but next fresh run with F6 does not`() = runTest {
        val manager = AutomationSessionManager()
        val boss = LabyrinthMapNode(1, 2, 1, 10201L, Node.BOSS, null, emptyList(), true)
        var route = LabyrinthRouteJson(
            enterId = 500, guildId = 1, difficulty = 1, attempt = 1, rerollUntilFound = false,
            perfectStart = false, thirdBlockChoice = "", area3BossIds = emptyList(), area5BossIds = emptyList(),
            nodes = listOf(boss.toLabyrinthNodeJson()), allNodes = listOf(boss.toLabyrinthNodeJson()),
            currentBlockId = boss.blockId,
        )
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager, actionScope = this,
            actionExecutor = SessionBoundActionExecutor(manager) { AutomationBackendResult.Completed },
            captureActive = { true }, captureStop = {}, processorFactory = { { error("offline fixture") } },
            routeLoader = { route }, nodeTemplateLoader = { NodeTemplateSet(emptyMap()) },
            routeExecutionGate = { LabyrinthExecutionGateResult.Allowed(route, "offline fixture") },
            externalRunScoreProvider = { _, _ -> 52_000L },
        )
        val clear = session.javaClass.declaredMethods.single { it.name.startsWith("markRunCleared") }
            .apply { isAccessible = true }
        try {
            for (runId in listOf(null, "batch-run001-resume1", "batch-run002")) {
                if (runId == "batch-run002") route = route.copy(enterId = 501, currentBlockId = null)
                assertTrue(session.startAutomation(1L, runId) is LabyrinthEntryRecognitionStartResult.Started)
                val id = requireNotNull(manager.current()).id
                assertTrue(session.setPaused(true))
                assertTrue(session.state.value.running)
                assertTrue(session.setPaused(false))
                clear.invoke(session, id.value)
                runCurrent()
                val summary = requireNotNull(session.state.value.runSummary)
                assertEquals(52_000L, summary.score)
                assertEquals(route.currentBlockId != null, summary.startedMidRun)
                assertEquals(summary.startedMidRun, summary.description().contains("耗时不完整"))
            }
        } finally {
            session.stop()
        }
    }

    @Test
    fun `markRunCleared reconciles terminal scoreTargetStatus to settled score`() = runTest {
        val manager = AutomationSessionManager()
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager,
            actionScope = this,
            captureActive = { true },
            captureStop = {},
            processorFactory = { { error("offline fixture") } },
            externalRunScoreProvider = { _, _ -> 52_000L },
        )
        fun field(name: String) = session.javaClass.getDeclaredField(name).apply { isAccessible = true }
        try {
            assertTrue(session.start() is LabyrinthEntryRecognitionStartResult.Started)
            val sessionId = requireNotNull(manager.current()).id
            val route = LabyrinthRouteJson(
                enterId = 7L,
                guildId = 1,
                difficulty = 5,
                attempt = 1,
                rerollUntilFound = false,
                perfectStart = false,
                thirdBlockChoice = LabyrinthThirdBlockChoice.EITHER.name,
                area3BossIds = emptyList(),
                area5BossIds = emptyList(),
                nodes = emptyList(),
                targetScore = 50_000L,
            )
            field("validatedRoute").set(session, route)
            field("activeRunTargetScore").setLong(session, 50_000L)
            val ledger = field("alphaRupeeLedger").get(session) as LabyrinthAlphaRupeeLedger
            ledger.onAssetsConfirmed((1001..1005).map(Int::toString), listOf("40001"), 100L, blockId = null)
            ledger.onBlockCleared(508L, 5, Node.BOSS, areaEnd = true, timestampMillis = 200L)
            ledger.onBattleWon(508L, 5, LabyrinthCombatKind.BOSS, timestampMillis = 210L, isFinalBoss = true)
            // Seed a pre-settlement scoreTargetStatus so we verify expectedScore & hardUpperBound are preserved.
            val stateFlow = field("_state").get(session) as kotlinx.coroutines.flow.MutableStateFlow<LabyrinthEntryRecognitionSessionState>
            stateFlow.value = stateFlow.value.copy(
                scoreTargetStatus = LabyrinthScoreTargetStatus(
                    targetScore = 50_000L,
                    confirmedPts = 40_000L,
                    expectedScore = 51_200L,
                    hardUpperBound = 54_800L,
                    probReachTarget = 0.72,
                    willRetire = false,
                    usedModel = true,
                    reason = "pre-clear",
                ),
            )

            val markCleared = session.javaClass.declaredMethods.single { it.name.startsWith("markRunCleared") }
                .apply { isAccessible = true }
            markCleared.invoke(session, sessionId.value)
            runCurrent()
            // Reconciled terminal status must survive the stop() initiated by markRunCleared.
            assertEquals(LabyrinthEntryRecognitionStatus.STOPPED, session.state.value.status)

            val status = requireNotNull(session.state.value.scoreTargetStatus)
            val expectedConfirmed = com.landosol.toolbox.labyrinth.kernel.planning.computeFinalScore(
                com.landosol.toolbox.labyrinth.kernel.planning.ScoreSettings.currentOfficial(),
                5,
                ledger.confirmedCounts(),
            )
            assertEquals(50_000L, status.targetScore)
            assertEquals(expectedConfirmed, status.confirmedPts)
            assertEquals(52_000L, status.settledScore)
            assertEquals(51_200L, status.expectedScore)
            assertEquals(54_800L, status.hardUpperBound)
            assertEquals(1.0, requireNotNull(status.probReachTarget), 0.0)
            assertFalse(status.willRetire)
            assertTrue(status.reason, status.reason.contains("实得 52000") && status.reason.contains("账本 $expectedConfirmed"))

            // When settled score OCR is unavailable at clear time, ledger-only status has settledScore = null,
            // and later async sidecar backfill populates BOTH scoreTargetStatus.settledScore AND runSummary.score
            // (even when targetScore == 0L).
            val estimateSession = LabyrinthEntryRecognitionSession(
                sessionManager = manager,
                actionScope = this,
                actionExecutor = SessionBoundActionExecutor(manager) { AutomationBackendResult.Completed },
                actionsAvailable = { true },
                captureActive = { true },
                captureStop = {},
                processorFactory = { { error("offline fixture") } },
            )
            try {
                assertTrue(estimateSession.startAutomation(runId = "late-sidecar") is LabyrinthEntryRecognitionStartResult.Started)
                val estId = requireNotNull(manager.current()).id
                field("validatedRoute").set(estimateSession, route.copy(targetScore = 0L))
                field("activeRunTargetScore").setLong(estimateSession, 0L)
                val estLedger = field("alphaRupeeLedger").get(estimateSession) as LabyrinthAlphaRupeeLedger
                estLedger.onAssetsConfirmed((1001..1005).map(Int::toString), listOf("40001"), 100L, blockId = null)
                val estState = field("_state").get(estimateSession) as kotlinx.coroutines.flow.MutableStateFlow<LabyrinthEntryRecognitionSessionState>
                estState.value = estState.value.copy(
                    scoreTargetStatus = LabyrinthScoreTargetStatus(
                        targetScore = 0L,
                        confirmedPts = 10_000L,
                        expectedScore = 47_500L,
                        hardUpperBound = 53_000L,
                        probReachTarget = null,
                        willRetire = false,
                        usedModel = false,
                        reason = "刷分目标未开启",
                    ),
                )
                markCleared.invoke(estimateSession, estId.value)
                runCurrent()
                assertEquals(LabyrinthEntryRecognitionStatus.STOPPED, estimateSession.state.value.status)
                val estStatus = requireNotNull(estimateSession.state.value.scoreTargetStatus)
                assertEquals(0L, estStatus.targetScore)
                assertNull(estStatus.settledScore)
                assertNull(estStatus.probReachTarget)
                assertEquals(47_500L, estStatus.expectedScore)
                assertEquals(53_000L, estStatus.hardUpperBound)
                assertNull(estimateSession.state.value.runSummary?.score)

                // Async sidecar backfill arrives after stop: updates ledger END, runSummary.score, and settledScore.
                estimateSession.supplementSettledScoreForRecord("run:late-sidecar", 49_300L)
                val backfilledStatus = requireNotNull(estimateSession.state.value.scoreTargetStatus)
                assertEquals(49_300L, backfilledStatus.settledScore)
                assertEquals(47_500L, backfilledStatus.expectedScore)
                assertEquals(53_000L, backfilledStatus.hardUpperBound)
                assertNull(backfilledStatus.probReachTarget)
                assertEquals(49_300L, estimateSession.state.value.runSummary?.score)
                assertEquals(49_300L, estLedger.entries.single { it.kind == LedgerKind.END }.settledScore)
            } finally {
                estimateSession.stop()
            }

            // Concurrent sidecar backfill firing during stopOnControl cleanup must NOT be clobbered
            // by a stale pre-cleanup scoreTargetStatus snapshot.
            lateinit var raceSession: LabyrinthEntryRecognitionSession
            var raceRecordId = ""
            var backfillInvokedDuringStop = false
            raceSession = LabyrinthEntryRecognitionSession(
                sessionManager = manager,
                actionScope = this,
                actionExecutor = SessionBoundActionExecutor(manager) { AutomationBackendResult.Completed },
                actionsAvailable = { true },
                captureActive = { true },
                captureStop = {
                    if (raceRecordId.isNotEmpty() && !backfillInvokedDuringStop) {
                        backfillInvokedDuringStop = true
                        raceSession.supplementSettledScoreForRecord(raceRecordId, 58_400L)
                    }
                },
                processorFactory = { { error("offline fixture") } },
            )
            try {
                assertTrue(raceSession.startAutomation() is LabyrinthEntryRecognitionStartResult.Started)
                val raceId = requireNotNull(manager.current()).id
                raceRecordId = "recognition:$raceId"
                field("validatedRoute").set(raceSession, route.copy(targetScore = 50_000L))
                field("activeRunTargetScore").setLong(raceSession, 50_000L)
                val raceLedger = field("alphaRupeeLedger").get(raceSession) as LabyrinthAlphaRupeeLedger
                raceLedger.onAssetsConfirmed((1001..1005).map(Int::toString), listOf("40001"), 100L, blockId = null)
                val raceState = field("_state").get(raceSession) as kotlinx.coroutines.flow.MutableStateFlow<LabyrinthEntryRecognitionSessionState>
                raceState.value = raceState.value.copy(
                    scoreTargetStatus = LabyrinthScoreTargetStatus(
                        targetScore = 50_000L,
                        confirmedPts = 42_000L,
                        expectedScore = 54_000L,
                        hardUpperBound = 60_000L,
                        probReachTarget = 0.8,
                        willRetire = false,
                        usedModel = true,
                        reason = "pre-clear",
                    ),
                )
                markCleared.invoke(raceSession, raceId.value)
                runCurrent()
                assertTrue("captureStop hook must fire during stopOnControl", backfillInvokedDuringStop)
                assertEquals(LabyrinthEntryRecognitionStatus.STOPPED, raceSession.state.value.status)
                val raceStatus = requireNotNull(raceSession.state.value.scoreTargetStatus)
                assertEquals(58_400L, raceStatus.settledScore)
                assertEquals(58_400L, raceSession.state.value.runSummary?.score)
                assertEquals(1.0, requireNotNull(raceStatus.probReachTarget), 0.0)
                assertEquals(58_400L, raceLedger.entries.single { it.kind == LedgerKind.END }.settledScore)
            } finally {
                raceSession.stop()
            }
        } finally {
            session.stop()
        }
    }

    @Test
    fun `arena title fast-match maps numeric pendingEventId and eventExam rejects stale EX strategy`() = runTest {
        val manager = AutomationSessionManager()
        val host = LabyrinthEntryRecognitionSession(
            sessionManager = manager,
            actionScope = this,
            captureActive = { true },
            captureStop = {},
            processorFactory = { { error("offline fixture") } },
        )
        fun field(name: String) = host.javaClass.getDeclaredField(name).apply { isAccessible = true }
        val buildSnapshot = host.javaClass.declaredMethods.single { it.name == "buildMidRunPlanningSnapshot" }
            .apply { isAccessible = true }
        val buildPlanning = host.javaClass.declaredMethods.single { it.name == "buildRunPlanningContext" }
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val stateFlow = field("_state").get(host) as kotlinx.coroutines.flow.MutableStateFlow<LabyrinthEntryRecognitionSessionState>
        val arenaFrame = LabyrinthEntryFrameResult(
            observation = LabyrinthEntryPageObservation(
                LabyrinthEntryPageState.EVENT_CHOICE, 1.0, mapOf(LabyrinthEntryPageState.EVENT_CHOICE to 1.0),
                LabyrinthAnchorScores(emptyMap()),
            ),
            matchedFeatures = emptyList(),
            elapsedMillis = 0,
            eventChoiceSelection = LabyrinthEventChoiceObservation(
                event = LabyrinthArenaEvent.event,
                choices = emptyList(),
                rawText = LabyrinthArenaEvent.NAME,
                confidence = 0.99,
                rivalMargin = 0.5,
                stableFrames = 2,
                trusted = true,
            ),
            frameWidth = 1920,
            frameHeight = 1080,
        )
        try {
            field("pathBPlanningEnabled").setBoolean(host, true)
            val roster = (1001..1005).map(Int::toString)
            @Suppress("UNCHECKED_CAST")
            (field("pendingAcquiredCharacterIds").get(host) as MutableSet<String>).addAll(roster)
            (field("alphaRupeeLedger").get(host) as LabyrinthAlphaRupeeLedger)
                .onAssetsConfirmed(roster, emptyList(), 0L, blockId = null)

            for ((area, expectedEventId) in listOf(1 to 1105, 2 to 1109, 3 to 1113, 4 to 1117, 5 to 1117)) {
                val eventNode = LabyrinthMapNode(area, 2, 1, area * 10000L + 201, Node.EVENT, null, listOf(area * 10000L + 301), false)
                val nextNode = LabyrinthMapNode(area, 3, 1, area * 10000L + 301, Node.NORMAL_BATTLE, null, emptyList(), true)
                val routeNodes = listOf(eventNode, nextNode)
                val nodeSession = LabyrinthNodeSession().apply { initialize(routeNodes, routeNodes, NodeTemplateSet(emptyMap())) }
                val route = LabyrinthRouteJson(1, 1, 5, 1, false, false, LabyrinthThirdBlockChoice.EITHER.name,
                    emptyList(), emptyList(), routeNodes.map { it.toLabyrinthNodeJson() }, routeNodes.map { it.toLabyrinthNodeJson() },
                    routeEvaluationMode = LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP.name)
                field("validatedRoute").set(host, route)
                field("ledgerNode").set(host, eventNode)
                field("activeNodeArea").set(host, area)
                stateFlow.value = stateFlow.value.copy(lastResult = arenaFrame)

                val snapshot = requireNotNull(buildSnapshot.invoke(host, route, nodeSession.getState(), 0L))
                val planningState = snapshot.javaClass.getDeclaredField("planningState").apply { isAccessible = true }
                    .get(snapshot) as com.landosol.toolbox.labyrinth.kernel.planning.PlanningState
                assertEquals("area $area arena pendingEventId", expectedEventId, planningState.pendingEventId)
            }

            // Stale exEncounter.strategy from a prior EX node in the same area (30401) must NOT leak into EVENT 30501.
            val area3Event = LabyrinthMapNode(3, 5, 1, 30501L, Node.EVENT, null, listOf(30601L), false)
            val area3Next = LabyrinthMapNode(3, 6, 1, 30601L, Node.BOSS, null, emptyList(), true)
            val area3Route = LabyrinthRouteJson(1, 1, 5, 1, false, false, LabyrinthThirdBlockChoice.EITHER.name,
                emptyList(), emptyList(), listOf(area3Event, area3Next).map { it.toLabyrinthNodeJson() },
                listOf(area3Event, area3Next).map { it.toLabyrinthNodeJson() },
                routeEvaluationMode = LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP.name)
            field("validatedRoute").set(host, area3Route)
            field("ledgerNode").set(host, area3Event)
            field("activeNodeArea").set(host, 3)
            stateFlow.value = stateFlow.value.copy(lastResult = arenaFrame)

            val exEncounter = field("exEncounter").get(host)
            val strategyField = LabyrinthSessionExEncounter::class.java.getDeclaredField("strategy").apply { isAccessible = true }
            val area3Strategy = LabyrinthExEncounterCatalog.all.first { LabyrinthExEncounterCatalog.questIdFor(3, it) != null }
            strategyField.set(exEncounter, area3Strategy)
            field("exEncounterStrategyBlockId").set(host, 30401L) // Prior EX node in Area 3!

            val leakedCtx = requireNotNull(buildPlanning.invoke(host, false) as com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthRunPlanningContext?)
            assertNull("Prior EX strategy from 30401 must not leak into EVENT 30501", leakedCtx.eventExam)

            // When exEncounterStrategyBlockId matches the current EVENT block, eventExam populates accurate eventAward.
            field("exEncounterStrategyBlockId").set(host, 30501L)
            val boundCtx = requireNotNull(buildPlanning.invoke(host, false) as com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthRunPlanningContext?)
            val exam = requireNotNull(boundCtx.eventExam)
            assertEquals(600, exam.eventAward)
            assertEquals(30501L, exam.blockId)

            // With relic 40009, Area 3 arena EX award is 600 * 7 / 10 = 420.
            stateFlow.value = stateFlow.value.copy(observedRelics = listOf(
                LabyrinthObservedRelic("40009", "relic", "特殊", "0", "", 1.0, 1, 1),
            ))
            val bound40009Ctx = requireNotNull(buildPlanning.invoke(host, false) as com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthRunPlanningContext?)
            assertEquals(420, requireNotNull(bound40009Ctx.eventExam).eventAward)
        } finally {
            host.stop()
        }
    }

    @Test
    fun `buildRunPlanningContext forShop updates cacheFingerprint on live state changes`() = runTest {
        val host = LabyrinthEntryRecognitionSession(
            sessionManager = AutomationSessionManager(),
            actionScope = this,
            captureActive = { true },
            captureStop = {},
            processorFactory = { { error("offline fixture") } },
        )
        fun field(name: String) = host.javaClass.getDeclaredField(name).apply { isAccessible = true }
        val buildPlanning = host.javaClass.declaredMethods.single { it.name == "buildRunPlanningContext" }
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val stateFlow = field("_state").get(host) as kotlinx.coroutines.flow.MutableStateFlow<LabyrinthEntryRecognitionSessionState>
        try {
            val shopNode = LabyrinthMapNode(4, 8, 1, 40801L, Node.SHOP, null, listOf(50101L), true)
            val nextStart = LabyrinthMapNode(5, 1, 1, 50101L, Node.START, null, emptyList(), true)
            val route = LabyrinthRouteJson(7, 1, 5, 1, false, false, LabyrinthThirdBlockChoice.EITHER.name,
                emptyList(), emptyList(), listOf(shopNode, nextStart).map { it.toLabyrinthNodeJson() },
                listOf(shopNode, nextStart).map { it.toLabyrinthNodeJson() },
                routeEvaluationMode = LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP.name)
            field("pathBPlanningEnabled").setBoolean(host, true)
            field("validatedRoute").set(host, route)
            field("ledgerNode").set(host, shopNode)
            field("activeNodeType").set(host, Node.SHOP)
            field("activeNodeArea").set(host, 4)
            val ledger = field("alphaRupeeLedger").get(host) as LabyrinthAlphaRupeeLedger
            ledger.onShopCoinsObserved(3000, confirmed = true, timestampMillis = 100L, blockId = 40801L)

            val ctx1 = requireNotNull(buildPlanning.invoke(host, true) as com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthRunPlanningContext?)
            // Mutate wallet balance -> cacheFingerprint MUST change.
            ledger.onShopCoinsObserved(5200, confirmed = true, timestampMillis = 200L, blockId = 40801L)
            val ctx2 = requireNotNull(buildPlanning.invoke(host, true) as com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthRunPlanningContext?)
            assertNotEquals(ctx1.cacheFingerprint, ctx2.cacheFingerprint)

            // Mutate targetScore -> cacheFingerprint MUST change.
            field("activeRunTargetScore").setLong(host, 48_000L)
            val ctx3 = requireNotNull(buildPlanning.invoke(host, true) as com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthRunPlanningContext?)
            assertNotEquals(ctx2.cacheFingerprint, ctx3.cacheFingerprint)

            // Mutate observedRelics / confirmedPts -> cacheFingerprint MUST change.
            ledger.onAssetsConfirmed(emptyList(), listOf("20001"), 300L, blockId = 40801L)
            stateFlow.value = stateFlow.value.copy(observedRelics = listOf(
                LabyrinthObservedRelic("20001", "遗物", "加速", "1", "", 1.0, 1, 1),
            ))
            val ctx4 = requireNotNull(buildPlanning.invoke(host, true) as com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthRunPlanningContext?)
            assertNotEquals(ctx3.cacheFingerprint, ctx4.cacheFingerprint)
        } finally {
            host.stop()
        }
    }

    @Test
    fun `evaluateMidRunScoreTargetIfNeeded publishes scoreTargetStatus when targetScore is zero`() = runTest {
        val fixture = ScoreTargetFixture(this, targetScore = 0L)
        try {
            repeat(3) {
                fixture.scheduleMapFrame()
                assertFalse(fixture.evaluateGate())
            }
            assertEquals(0L, fixture.executor.taskCount)
            val status = fixture.status
            assertEquals(0L, status.targetScore)
            assertTrue(status.confirmedPts > 0L)
            assertEquals(0L, status.hardUpperBound)
            assertNull(status.expectedScore)
            assertNull(status.probReachTarget)
            assertFalse(status.willRetire)
        } finally {
            fixture.stop()
        }
    }

    @Test fun `background timeout and budget exhaustion each submit only once until the wallet changes`() = runTest {
        for (timeout in listOf(false, true)) {
            val fixture = ScoreTargetFixture(this) { call ->
                if (timeout && call == 1) Thread.sleep(3_100)
                else throw OfficialRouteSolverBudgetExceededException(states = 2, budget = 1)
            }
            try {
                fixture.scheduleMapFrame()
                fixture.awaitBackground()
                val exhausted = fixture.status
                assertTrue(exhausted.reason, exhausted.reason.contains(if (timeout) "超时" else "超出状态预算"))
                assertNull(exhausted.expectedScore)
                assertNull(exhausted.probReachTarget)
                assertTrue(exhausted.hardUpperBound >= exhausted.targetScore)
                assertFalse(exhausted.willRetire)

                repeat(4) {
                    fixture.scheduleMapFrame()
                    assertFalse(fixture.evaluateGate())
                }
                assertEquals(exhausted, fixture.status)
                assertEquals(1L, fixture.executor.taskCount)

                fixture.observeCoins(100)
                fixture.scheduleMapFrame()
                fixture.awaitBackground()
                assertEquals(2L, fixture.executor.taskCount)
                assertEquals(2, fixture.modelCalls.get())
            } finally {
                fixture.stop()
            }
        }
    }

    @Test fun `strict ceiling is shared across foreground and background without model inference`() = runTest {
        val fixture = ScoreTargetFixture(this, targetScore = 100_000L)
        try {
            fixture.scheduleMapFrame()
            fixture.awaitBackground()
            val first = fixture.ceiling
            assertTrue(first.second.hardUpperBound < fixture.status.targetScore)
            repeat(4) {
                assertFalse(fixture.evaluateGate())
                fixture.scheduleMapFrame()
            }
            assertSame(first, fixture.ceiling)
            assertEquals(1L, fixture.executor.taskCount)

            fixture.observeCoins(100)
            assertFalse(fixture.evaluateGate())
            val second = fixture.ceiling
            assertNotEquals(first.first, second.first)
            fixture.scheduleMapFrame()
            assertSame(second, fixture.ceiling)
            assertEquals(1L, fixture.executor.taskCount)
            assertFalse(fixture.status.usedModel)
            assertEquals(0, fixture.modelCalls.get())
        } finally {
            fixture.stop()
        }
    }

    @Test fun `background scoring replaces its queued snapshot while a full evaluation is running`() = runTest {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fixture = ScoreTargetFixture(this) { call ->
            if (call == 1) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        try {
            fixture.scheduleMapFrame()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            fixture.observeCoins(100)
            fixture.scheduleMapFrame()
            val replaced = fixture.future
            fixture.observeCoins(200)
            fixture.scheduleMapFrame()
            assertTrue(replaced.isCancelled)
            assertEquals(listOf(fixture.future), fixture.executor.queue.toList())

            release.countDown()
            fixture.awaitBackground()
            assertEquals(2, fixture.modelCalls.get())
            assertTrue(fixture.status.usedModel)
            assertNotNull(fixture.status.expectedScore)
        } finally {
            release.countDown()
            fixture.stop()
        }
    }

    private class ScoreTargetFixture(
        scope: CoroutineScope,
        targetScore: Long = 600L,
        beforeModelEstimate: (Int) -> Unit = {},
    ) {
        private val nodes = listOf(
            LabyrinthMapNode(1, 1, 1, 1, Node.START, null, listOf(2), false),
            LabyrinthMapNode(1, 2, 1, 2, Node.NORMAL_BATTLE, 10001, listOf(3), false),
            LabyrinthMapNode(1, 3, 1, 3, Node.BOSS, null, emptyList(), true),
        )
        private val nodeSession = LabyrinthNodeSession().apply { initialize(nodes, nodes, NodeTemplateSet(emptyMap())) }
        private val route = LabyrinthRouteJson(1, 1, 1, 1, false, false, LabyrinthThirdBlockChoice.EITHER.name,
            emptyList(), emptyList(), nodes.map { it.toLabyrinthNodeJson() }, nodes.map { it.toLabyrinthNodeJson() },
            routeEvaluationMode = LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP.name,
            openingRelics = LabyrinthOpeningRelicState(1, emptySet()), targetScore = targetScore)
        private val host = LabyrinthEntryRecognitionSession(sessionManager = AutomationSessionManager(),
            actionScope = scope, captureActive = { true }, processorFactory = { { error("offline fixture") } })
        private val ledger = field("alphaRupeeLedger").get(host) as LabyrinthAlphaRupeeLedger
        val modelCalls = AtomicInteger()

        init {
            val roster = (1001..1005).associate { it.toString() to LabyrinthRoleProfile(it.toString(), it.toString()) }
            val model = object : ContextualBattleValueEstimator {
                override fun estimateWithSource(context: BattleValueContext, candidates: List<List<Int>>): BattleValueEstimate {
                    beforeModelEstimate(modelCalls.incrementAndGet())
                    return BattleValueEstimate(candidates.map { BattleValue(.95, .02, .03, 0.0, 0.0, .5) }, BattleValueSource.MODEL)
                }
            }
            field("activeSessionId").set(host, AutomationSessionId(1L))
            field("validatedRoute").set(host, route)
            field("nodeSession").set(host, nodeSession)
            field("activeRunTargetScore").setLong(host, targetScore)
            field("openingRelicBaselineKnown").setBoolean(host, true)
            field("strictProbabilityScreening").setBoolean(host, true)
            field("planningEstimator").set(host, ModelBattlePassEstimator(model, roster, requireLeadVanguard = false))
            @Suppress("UNCHECKED_CAST")
            (field("pendingAcquiredCharacterIds").get(host) as MutableSet<String>).addAll(roster.keys)
            ledger.onAssetsConfirmed(roster.keys, emptyList(), 0L, blockId = null)
            observeCoins(0)
        }

        val status get() = requireNotNull(host.state.value.scoreTargetStatus)
        val future get() = field("scoreBackgroundFuture").get(host) as Future<*>
        val executor get() = call("getScoreBackgroundExecutor") as ThreadPoolExecutor
        @Suppress("UNCHECKED_CAST")
        val ceiling get() = field("lastCeilingEvaluation").get(host) as Pair<String, ScoreTargetEvaluation>

        fun scheduleMapFrame() {
            call("scheduleBackgroundScoreEvaluationIfReady", AutomationSessionId(1L), route, nodeSession.getState(), false)
        }
        fun evaluateGate() = call("evaluateMidRunScoreTargetIfNeeded", 1L, nodeSession.getState()) as Boolean
        fun observeCoins(coins: Int) = ledger.onMapCoinsObserved(coins, 1L + coins, 1L, emptySet(), emptySet())
        fun awaitBackground() { future.get(6, TimeUnit.SECONDS) }
        suspend fun stop() {
            host.stop()
            executor.shutdownNow()
        }
        private fun field(name: String) = host.javaClass.getDeclaredField(name).apply { isAccessible = true }
        private fun call(name: String, vararg args: Any) = host.javaClass.declaredMethods.single {
            it.name.substringBefore('-') == name && it.parameterCount == args.size
        }.apply { isAccessible = true }.invoke(host, *args)
    }

    /**
     * Terminal events are delivered from the session's own Dispatchers.Default scope, so runTest's
     * virtual-time delay proves nothing about them; wait on the wall clock instead.
     */
    private suspend fun awaitEvent(events: List<LabyrinthRunTerminalEvent>) =
        withContext(Dispatchers.Default) {
            withTimeout(5_000L) { while (events.isEmpty()) delay(10L) }
        }

    @Test fun `battle failed hands off to route execution instead of stopping entry without incident`() = runTest {
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = AutomationSessionManager(),
            actionScope = this,
            captureActive = { true },
            captureStop = {},
            processorFactory = { { error("offline fixture") } },
            routeLoader = { null },
            nodeTemplateLoader = { NodeTemplateSet(emptyMap()) },
        )
        val shouldHandOff = session.javaClass.getDeclaredMethod(
            "shouldHandOffToRouteExecution",
            LabyrinthEntryPageState::class.java,
        ).apply { isAccessible = true }

        assertTrue(shouldHandOff.invoke(session, LabyrinthEntryPageState.BATTLE_FAILED) as Boolean)
        assertTrue(shouldHandOff.invoke(session, LabyrinthEntryPageState.BATTLE_IN_PROGRESS) as Boolean)
        assertTrue(shouldHandOff.invoke(session, LabyrinthEntryPageState.BATTLE_RESULT) as Boolean)
        assertFalse(shouldHandOff.invoke(session, LabyrinthEntryPageState.UNKNOWN) as Boolean)
        assertFalse(shouldHandOff.invoke(session, LabyrinthEntryPageState.TITLE_WAITING_TAP) as Boolean)
    }

    @Test fun `normal and EX battles ignore committed boss exclusions and empty roster falls back to last known`() {
        val committed = setOf("1001", "1002", "1003", "1004", "1005")
        assertEquals(emptySet<String>(), labyrinthBattleCommittedExclusions(LabyrinthCombatKind.NORMAL, committed))
        assertEquals(emptySet<String>(), labyrinthBattleCommittedExclusions(LabyrinthCombatKind.EX, committed))
        assertEquals(emptySet<String>(), labyrinthBattleCommittedExclusions(null, committed))
        assertEquals(committed, labyrinthBattleCommittedExclusions(LabyrinthCombatKind.BOSS, committed))

        val remembered = listOf(
            LabyrinthJoinedCharacter(
                characterId = "1001",
                displayName = "日和莉",
                confidence = 0.95,
                firstSeenAt = 1L,
                lastSeenAt = 1L,
                orderIndex = 0,
            ),
        )
        assertEquals(remembered, labyrinthBattlePlanningRoster(emptyList(), remembered))
        val live = listOf(
            LabyrinthJoinedCharacter(
                characterId = "1002",
                displayName = "优衣",
                confidence = 0.95,
                firstSeenAt = 2L,
                lastSeenAt = 2L,
                orderIndex = 0,
            ),
        )
        assertEquals(live, labyrinthBattlePlanningRoster(live, remembered))
    }

    @Test fun `mid run date change popup clears transient state and reuses game start flow to resume route`() = runTest {
        val manager = AutomationSessionManager()
        var now = 10_000L
        val taps = mutableListOf<com.landosol.toolbox.automation.AutomationAction>()
        val startNode = LabyrinthMapNode(1, 1, 1, 10101L, Node.START, null, listOf(10201L), false)
        val battleNode = LabyrinthMapNode(1, 2, 1, 10201L, Node.NORMAL_BATTLE, null, listOf(10301L), false)
        val nextNode = LabyrinthMapNode(1, 3, 1, 10301L, Node.NORMAL_BATTLE, null, emptyList(), true)
        val route = LabyrinthRouteJson(
            enterId = 500, guildId = 1, difficulty = 1, attempt = 1, rerollUntilFound = false,
            perfectStart = false, thirdBlockChoice = "", area3BossIds = emptyList(), area5BossIds = emptyList(),
            nodes = listOf(startNode, battleNode, nextNode).map { it.toLabyrinthNodeJson() },
            allNodes = listOf(startNode, battleNode, nextNode).map { it.toLabyrinthNodeJson() },
        )
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager,
            captureActive = { true },
            captureStop = {},
            processorFactory = { { error("offline fixture") } },
            actionExecutor = SessionBoundActionExecutor(manager) { action ->
                taps += action
                AutomationBackendResult.Completed
            },
            actionPlannerFactory = {
                LabyrinthEntryActionPlanner(
                    LabyrinthEntryActionPlannerConfig(
                        stableFrames = 1,
                        pageActionIntervalMillis = 1L,
                        titleTapIntervalMillis = 1L,
                        dawnRealmActionIntervalMillis = 1L,
                    ),
                )
            },
            routeLoader = { route },
            nodeTemplateLoader = { NodeTemplateSet(emptyMap()) },
            routeExecutionGate = { LabyrinthExecutionGateResult.Allowed(route, "offline fixture") },
            actionScope = this,
            clock = { now },
        )
        fun field(name: String) = session.javaClass.getDeclaredField(name).apply { isAccessible = true }
        val processFrameResult = session.javaClass.declaredMethods.single {
            it.name.substringBefore('-') == "processFrameResult"
        }.apply { isAccessible = true }
        fun frame(
            state: LabyrinthEntryPageState,
            anchors: Map<String, EntryAnchorMatch> = emptyMap(),
            extraScores: Map<String, Double> = emptyMap(),
        ) = LabyrinthEntryFrameResult(
            observation = LabyrinthEntryPageObservation(
                state = state,
                confidence = if (state == LabyrinthEntryPageState.UNKNOWN) 0.0 else 0.95,
                stateScores = if (state == LabyrinthEntryPageState.UNKNOWN) emptyMap() else mapOf(state to 0.95),
                anchorScores = LabyrinthAnchorScores(anchors.mapValues { it.value.score } + extraScores),
            ),
            matchedFeatures = emptyList(),
            elapsedMillis = 1L,
            anchorMatches = anchors,
            frameWidth = 1920,
            frameHeight = 1080,
        )
        suspend fun feed(result: LabyrinthEntryFrameResult, stepMillis: Long = 250L) {
            now += stepMillis
            val sid = manager.current()!!.id.value
            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                processFrameResult.invoke(session, sid, result, 1920, 1080, now, cont)
            }
            testScheduler.runCurrent()
        }
        try {
            assertTrue(session.startAutomation(1L) is LabyrinthEntryRecognitionStartResult.Started)
            val nodeSession = LabyrinthNodeSession().apply {
                initialize(listOf(startNode, battleNode, nextNode), listOf(startNode, battleNode, nextNode), NodeTemplateSet(emptyMap()))
                afterClick(battleNode.blockId)
            }
            field("nodeSession").set(session, nodeSession)
            field("entryPhaseComplete").setBoolean(session, true)
            field("specialEquipmentFlowStage").set(session, LabyrinthSpecialEquipmentFlowStage.AWAIT_MAIN_DIALOG)
            field("relicChoiceCommitted").setBoolean(session, true)
            field("postBossStage").set(session, LabyrinthPostBossStage.NONE)

            val confirmRect = EntryPixelRect(750, 690, 415, 102)
            val dateChange = frame(
                LabyrinthEntryPageState.BATTLE_RESULT,
                anchors = mapOf(EntryAnchorId.SESSION_DATE_CHANGE_CONFIRM to EntryAnchorMatch(0.92, confirmRect)),
                extraScores = mapOf(EntryAnchorId.SESSION_DATE_CHANGE_TITLE to 0.95),
            )
            feed(dateChange)
            assertEquals(0, taps.size)
            feed(dateChange)
            assertEquals(1, taps.size)
            assertFalse("entry phase must reopen for game-start flow", field("entryPhaseComplete").getBoolean(session))
            assertEquals(LabyrinthSpecialEquipmentFlowStage.INACTIVE, field("specialEquipmentFlowStage").get(session))
            assertFalse(field("relicChoiceCommitted").getBoolean(session))
            assertTrue(field("reentryRequiresActiveRun").getBoolean(session))

            // Game returns to TITLE -> HOME -> ADVENTURE -> DAWN_REALM_HOME_ACTIVE -> NODE_SELECTION.
            feed(frame(LabyrinthEntryPageState.TITLE_WAITING_TAP))
            assertEquals(2, taps.size)
            feed(frame(LabyrinthEntryPageState.HOME))
            assertEquals(3, taps.size)
            feed(frame(LabyrinthEntryPageState.ADVENTURE))
            assertEquals(4, taps.size)
            feed(frame(LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE))
            assertEquals(5, taps.size)
            feed(frame(LabyrinthEntryPageState.NODE_SELECTION))
            assertTrue("route execution must resume cleanly after relogin", field("entryPhaseComplete").getBoolean(session))
            assertFalse(field("reentryRequiresActiveRun").getBoolean(session))
            assertEquals(LabyrinthEntryRecognitionStatus.RUNNING, session.state.value.status)
        } finally {
            session.stop()
        }
    }

    @Test fun `mid run directly observing title switches back to start flow and idle dawn home never taps fresh start`() = runTest {
        val manager = AutomationSessionManager()
        var now = 20_000L
        val taps = mutableListOf<com.landosol.toolbox.automation.AutomationAction>()
        val events = mutableListOf<LabyrinthRunTerminalEvent>()
        val startNode = LabyrinthMapNode(1, 1, 1, 10101L, Node.START, null, listOf(10201L), false)
        val battleNode = LabyrinthMapNode(1, 2, 1, 10201L, Node.NORMAL_BATTLE, null, emptyList(), true)
        val route = LabyrinthRouteJson(
            enterId = 501, guildId = 1, difficulty = 1, attempt = 1, rerollUntilFound = false,
            perfectStart = false, thirdBlockChoice = "", area3BossIds = emptyList(), area5BossIds = emptyList(),
            nodes = listOf(startNode, battleNode).map { it.toLabyrinthNodeJson() },
            allNodes = listOf(startNode, battleNode).map { it.toLabyrinthNodeJson() },
        )
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager,
            captureActive = { true },
            captureStop = {},
            processorFactory = { { error("offline fixture") } },
            actionExecutor = SessionBoundActionExecutor(manager) { action ->
                taps += action
                AutomationBackendResult.Completed
            },
            actionPlannerFactory = {
                LabyrinthEntryActionPlanner(
                    LabyrinthEntryActionPlannerConfig(
                        stableFrames = 1,
                        pageActionIntervalMillis = 1L,
                        titleTapIntervalMillis = 1L,
                        dawnRealmActionIntervalMillis = 1L,
                    ),
                )
            },
            routeLoader = { route },
            nodeTemplateLoader = { NodeTemplateSet(emptyMap()) },
            routeExecutionGate = { LabyrinthExecutionGateResult.Allowed(route, "offline fixture") },
            runTerminalListener = { events += it },
            actionScope = this,
            clock = { now },
        )
        fun field(name: String) = session.javaClass.getDeclaredField(name).apply { isAccessible = true }
        val processFrameResult = session.javaClass.declaredMethods.single {
            it.name.substringBefore('-') == "processFrameResult"
        }.apply { isAccessible = true }
        fun frame(state: LabyrinthEntryPageState) = LabyrinthEntryFrameResult(
            observation = LabyrinthEntryPageObservation(
                state = state,
                confidence = 0.95,
                stateScores = mapOf(state to 0.95),
                anchorScores = LabyrinthAnchorScores(emptyMap()),
            ),
            matchedFeatures = emptyList(),
            elapsedMillis = 1L,
            frameWidth = 1920,
            frameHeight = 1080,
        )
        suspend fun feed(state: LabyrinthEntryPageState, stepMillis: Long = 250L) {
            now += stepMillis
            val sid = manager.current()!!.id.value
            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                processFrameResult.invoke(session, sid, frame(state), 1920, 1080, now, cont)
            }
            testScheduler.runCurrent()
        }
        try {
            assertTrue(session.startAutomation(1L, "run-5am") is LabyrinthEntryRecognitionStartResult.Started)
            val nodeSession = LabyrinthNodeSession().apply {
                initialize(listOf(startNode, battleNode), listOf(startNode, battleNode), NodeTemplateSet(emptyMap()))
                afterClick(battleNode.blockId)
            }
            field("nodeSession").set(session, nodeSession)
            field("entryPhaseComplete").setBoolean(session, true)
            field("postBossStage").set(session, LabyrinthPostBossStage.SCORE_RESULT)

            // Two stable TITLE frames switch back to entry planner without waiting 120s.
            feed(LabyrinthEntryPageState.TITLE_WAITING_TAP)
            assertTrue(field("entryPhaseComplete").getBoolean(session))
            feed(LabyrinthEntryPageState.TITLE_WAITING_TAP)
            assertFalse(field("entryPhaseComplete").getBoolean(session))
            assertTrue(field("reentryInterruptedInFinalSettlement").getBoolean(session))

            // Entry planner walks TITLE -> HOME -> ADVENTURE -> DAWN_REALM_HOME_IDLE.
            feed(LabyrinthEntryPageState.TITLE_WAITING_TAP)
            feed(LabyrinthEntryPageState.HOME)
            feed(LabyrinthEntryPageState.ADVENTURE)
            val tapsBeforeIdle = taps.size
            assertEquals(3, tapsBeforeIdle)
            feed(LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE)
            testScheduler.advanceUntilIdle()

            // Must complete the cleared run without tapping "出发" on DAWN_REALM_HOME_IDLE.
            assertEquals(tapsBeforeIdle, taps.size)
            assertTrue(events.singleOrNull() is LabyrinthRunTerminalEvent.Cleared)
        } finally {
            session.stop()
        }
    }

    @Test fun `mid run non settlement reentry stops safely on idle dawn home without tapping fresh start`() = runTest {
        val manager = AutomationSessionManager()
        var now = 30_000L
        val taps = mutableListOf<com.landosol.toolbox.automation.AutomationAction>()
        val events = mutableListOf<LabyrinthRunTerminalEvent>()
        val startNode = LabyrinthMapNode(1, 1, 1, 10101L, Node.START, null, listOf(10201L), false)
        val battleNode = LabyrinthMapNode(1, 2, 1, 10201L, Node.NORMAL_BATTLE, null, emptyList(), true)
        val route = LabyrinthRouteJson(
            enterId = 502, guildId = 1, difficulty = 1, attempt = 1, rerollUntilFound = false,
            perfectStart = false, thirdBlockChoice = "", area3BossIds = emptyList(), area5BossIds = emptyList(),
            nodes = listOf(startNode, battleNode).map { it.toLabyrinthNodeJson() },
            allNodes = listOf(startNode, battleNode).map { it.toLabyrinthNodeJson() },
        )
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager,
            captureActive = { true },
            captureStop = {},
            processorFactory = { { error("offline fixture") } },
            actionExecutor = SessionBoundActionExecutor(manager) { action ->
                taps += action
                AutomationBackendResult.Completed
            },
            actionPlannerFactory = {
                LabyrinthEntryActionPlanner(
                    LabyrinthEntryActionPlannerConfig(
                        stableFrames = 1,
                        pageActionIntervalMillis = 1L,
                        titleTapIntervalMillis = 1L,
                        dawnRealmActionIntervalMillis = 1L,
                    ),
                )
            },
            routeLoader = { route },
            nodeTemplateLoader = { NodeTemplateSet(emptyMap()) },
            routeExecutionGate = { LabyrinthExecutionGateResult.Allowed(route, "offline fixture") },
            runTerminalListener = { events += it },
            actionScope = this,
            clock = { now },
        )
        fun field(name: String) = session.javaClass.getDeclaredField(name).apply { isAccessible = true }
        val processFrameResult = session.javaClass.declaredMethods.single {
            it.name.substringBefore('-') == "processFrameResult"
        }.apply { isAccessible = true }
        fun frame(state: LabyrinthEntryPageState) = LabyrinthEntryFrameResult(
            observation = LabyrinthEntryPageObservation(
                state = state,
                confidence = 0.95,
                stateScores = mapOf(state to 0.95),
                anchorScores = LabyrinthAnchorScores(emptyMap()),
            ),
            matchedFeatures = emptyList(),
            elapsedMillis = 1L,
            frameWidth = 1920,
            frameHeight = 1080,
        )
        suspend fun feed(state: LabyrinthEntryPageState, stepMillis: Long = 250L) {
            now += stepMillis
            val sid = manager.current()!!.id.value
            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                processFrameResult.invoke(session, sid, frame(state), 1920, 1080, now, cont)
            }
            testScheduler.runCurrent()
        }
        try {
            assertTrue(session.startAutomation(1L, "run-5am-gone") is LabyrinthEntryRecognitionStartResult.Started)
            val nodeSession = LabyrinthNodeSession().apply {
                initialize(listOf(startNode, battleNode), listOf(startNode, battleNode), NodeTemplateSet(emptyMap()))
                afterClick(battleNode.blockId)
            }
            field("nodeSession").set(session, nodeSession)
            field("entryPhaseComplete").setBoolean(session, true)
            field("postBossStage").set(session, LabyrinthPostBossStage.NONE)

            feed(LabyrinthEntryPageState.TITLE_WAITING_TAP)
            feed(LabyrinthEntryPageState.TITLE_WAITING_TAP)
            assertFalse(field("entryPhaseComplete").getBoolean(session))

            feed(LabyrinthEntryPageState.TITLE_WAITING_TAP)
            feed(LabyrinthEntryPageState.HOME)
            feed(LabyrinthEntryPageState.ADVENTURE)
            val tapsBeforeIdle = taps.size
            assertEquals(3, tapsBeforeIdle)
            feed(LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE)
            testScheduler.advanceUntilIdle()

            // Must stop safely without tapping "出发" and without falsely marking the run cleared.
            assertEquals(tapsBeforeIdle, taps.size)
            assertTrue(events.singleOrNull() is LabyrinthRunTerminalEvent.FatalUnknown)
            assertTrue(session.state.value.message.orEmpty().contains("黎明界处于出发页"))
        } finally {
            session.stop()
        }
    }

    private suspend fun settle() = withContext(Dispatchers.Default) { delay(200L) }
}

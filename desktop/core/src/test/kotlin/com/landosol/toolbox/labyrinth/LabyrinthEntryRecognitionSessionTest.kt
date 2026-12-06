package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.automation.AutomationSessionManager
import com.landosol.toolbox.automation.AutomationMode
import com.landosol.toolbox.automation.AutomationBackendResult
import com.landosol.toolbox.automation.SessionBoundActionExecutor
import com.landosol.toolbox.automation.TaskConfigurationGate
import com.landosol.toolbox.automation.capture.CaptureFrameBus
import com.landosol.toolbox.labyrinth.batch.LabyrinthRunTerminalEvent
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeSession
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.labyrinth.node.NodeTemplateSet
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

class LabyrinthEntryRecognitionSessionTest {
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
            val cache = field("lastScoreTargetEvaluation")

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
    fun `live mode checks accessibility before capture`() = runTest {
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
        assertTrue(session.state.value.message?.contains("无障碍服务未连接") == true)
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
            assertEquals(52_000L, status.hardUpperBound)
            assertEquals(52_000L, status.expectedScore)
            assertEquals(1.0, requireNotNull(status.probReachTarget), 0.0)
            assertFalse(status.willRetire)
            assertTrue(status.reason, status.reason.contains("实得 52000") && status.reason.contains("账本 $expectedConfirmed"))

            // When settled score OCR is unavailable, ledger-only fallback must not claim definite hit/miss.
            val estimateSession = LabyrinthEntryRecognitionSession(
                sessionManager = manager,
                actionScope = this,
                captureActive = { true },
                captureStop = {},
                processorFactory = { { error("offline fixture") } },
            )
            try {
                assertTrue(estimateSession.start() is LabyrinthEntryRecognitionStartResult.Started)
                val estId = requireNotNull(manager.current()).id
                field("validatedRoute").set(estimateSession, route)
                field("activeRunTargetScore").setLong(estimateSession, 50_000L)
                val estLedger = field("alphaRupeeLedger").get(estimateSession) as LabyrinthAlphaRupeeLedger
                estLedger.onAssetsConfirmed((1001..1005).map(Int::toString), listOf("40001"), 100L, blockId = null)
                markCleared.invoke(estimateSession, estId.value)
                runCurrent()
                assertEquals(LabyrinthEntryRecognitionStatus.STOPPED, estimateSession.state.value.status)
                val estStatus = requireNotNull(estimateSession.state.value.scoreTargetStatus)
                assertNull(estStatus.probReachTarget)
                assertEquals(estStatus.confirmedPts, estStatus.hardUpperBound)
            } finally {
                estimateSession.stop()
            }
        } finally {
            session.stop()
        }
    }

    /**
     * Terminal events are delivered from the session's own Dispatchers.Default scope, so runTest's
     * virtual-time delay proves nothing about them; wait on the wall clock instead.
     */
    private suspend fun awaitEvent(events: List<LabyrinthRunTerminalEvent>) =
        withContext(Dispatchers.Default) {
            withTimeout(5_000L) { while (events.isEmpty()) delay(10L) }
        }

    private suspend fun settle() = withContext(Dispatchers.Default) { delay(200L) }
}

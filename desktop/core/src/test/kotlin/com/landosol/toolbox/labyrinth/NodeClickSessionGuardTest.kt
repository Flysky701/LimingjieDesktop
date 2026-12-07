package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.automation.*
import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.labyrinth.concurrent.LabyrinthFourThreadRuntime
import com.landosol.toolbox.labyrinth.node.*
import com.landosol.toolbox.labyrinth.vision.*
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

/** Actual Session -> node matcher/planner -> queued action -> executor, with synthetic vision input. */
class NodeClickSessionGuardTest {
    private class Fixture(
        val type: Int = LabyrinthNodeTypes.NORMAL_BATTLE,
        val boss: Boolean = false,
        val balanced: Boolean = true,
        private val blockNative: Boolean = false,
        val route: LabyrinthRouteJson = route(type, boss),
    ) {
        val manager = AutomationSessionManager()
        val clock = AtomicLong(System.currentTimeMillis())
        val calls = AtomicInteger()
        val nativeEntries = AtomicInteger()
        val lastAction = AtomicReference<AutomationAction>()
        val enteredAction = AtomicReference<AutomationAction>()
        val nativePermit = AtomicReference<(() -> Boolean)>()
        val nativeEntered = CompletableDeferred<Unit>()
        val nativeRelease = CompletableDeferred<Unit>()
        val rect = EntryPixelRect(540, 140, 186, 233)
        val bossLabel = EntryPixelRect(720, 400, 81, 31)
        // The first detailed frame must be captured strictly after session startup.
        private var issuedAt = clock.get()
        private var sequence = 0L
        var lastAcceptedAt = 0L
            private set
        val savedCursors = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val savedRoutes = java.util.concurrent.CopyOnWriteArrayList<List<Long>>()
        val nodes = LabyrinthNodeSession()
        val backend = object : AutomationActionBackend {
            override suspend fun execute(action: AutomationAction): AutomationBackendResult {
                calls.incrementAndGet()
                lastAction.set(action)
                return AutomationBackendResult.Completed
            }
            override suspend fun executeGuarded(action: AutomationAction, permit: () -> Boolean): AutomationBackendResult {
                nativeEntries.incrementAndGet()
                enteredAction.set(action)
                nativePermit.set(permit)
                nativeEntered.complete(Unit)
                if (blockNative) nativeRelease.await()
                return if (permit()) execute(action)
                    else AutomationBackendResult.Rejected(AUTOMATION_PRE_DISPATCH_SUPPRESSED_REASON)
            }
        }
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager,
            captureActive = { true },
            processorFactory = { { error("synthetic detail fixture never processes Bitmap") } },
            fastProcessorFactory = if (balanced) ({ { error("synthetic fast fixture never processes Bitmap") } }) else null,
            actionExecutor = SessionBoundActionExecutor(manager, backend),
            actionsAvailable = { true },
            clock = { clock.get() },
            routeLoader = { route },
            routeProgressSaver = { _, _, cursor -> savedCursors.add(cursor) },
            routeReplanSaver = { _, _, nodes, cursor ->
                savedRoutes.add(nodes.map(LabyrinthNodeJson::blockId))
                savedCursors.add(cursor)
            },
            routeExecutionGate = { LabyrinthExecutionGateResult.Allowed(route, "synthetic route admitted") },
            nodeTemplateLoader = { NodeTemplateSet(emptyMap()) },
            nodeSessionFactory = { nodes },
        )
        val id get() = requireNotNull(session.state.value.sessionId)
        val evidence get() = get("nodeActionEvidence") as LabyrinthNodeActionEvidence
        fun field(name: String) = session.javaClass.getDeclaredField(name).apply { isAccessible = true }
        fun get(name: String): Any? = field(name).get(session)
        fun set(name: String, value: Any?) = field(name).set(session, value)
        private fun adapt(types: Array<Class<*>>, args: Array<out Any?>) = types.mapIndexed { index, klass ->
            val value = args[index]
            when (klass.name) {
                "long" -> (value as? AutomationSessionId)?.value ?: (value as Number).toLong()
                "int" -> (value as Number).toInt()
                else -> value
            }
        }.toTypedArray()
        fun invoke(name: String, vararg args: Any?): Any? {
            val method = session.javaClass.declaredMethods.first {
                it.name.startsWith(name) && !it.name.contains('$') && it.parameterCount == args.size
            }.apply { isAccessible = true }
            return try { method.invoke(session, *adapt(method.parameterTypes, args)) }
                catch (error: InvocationTargetException) { throw error.targetException }
        }
        suspend fun start() {
            assertTrue(session.startAutomation(accountId = 1L) is LabyrinthEntryRecognitionStartResult.Started)
            withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                nodes.initialize(route.toFullMap(), route.toLabyrinthRoute().nodes,
                    NodeTemplateSet(emptyMap()), route.currentBlockId)
                set("nodeSession", nodes)
                set("routeNodeCount", route.nodes.size)
                set("entryPhaseComplete", true)
                if (balanced) fast(LabyrinthEntryPageState.NODE_SELECTION, 1280, 720, clock.get())
            }
        }
        fun frame(
            source: NodeFrameEvidenceSource = if (boss) NodeFrameEvidenceSource.FINAL_BOSS_PLATFORM else NodeFrameEvidenceSource.SEARCH,
            candidateRect: EntryPixelRect = rect,
            mode: String = if (boss) "final-boss-platform" else "full",
            windowCount: Int = if (boss) 0 else 1,
            page: LabyrinthEntryPageState = LabyrinthEntryPageState.NODE_SELECTION,
        ): LabyrinthEntryFrameResult = LabyrinthEntryFrameResult(
            observation = LabyrinthEntryPageObservation(page, 1.0, emptyMap(), LabyrinthAnchorScores(emptyMap())),
            matchedFeatures = emptyList(), elapsedMillis = 0L,
            nodeClassifications = if (boss) emptyList() else listOf(NodeClassification(
                column = 2, row = 1, blockType = type, confidence = 0.95,
                isClickable = true, screenRect = candidateRect,
                cyanGlowScore = 0.4, cyanGlowRowCoverage = 0.8,
                purpleGlowScore = if (type == LabyrinthNodeTypes.EX_BATTLE) 0.4 else 0.0,
                purpleGlowRowCoverage = 0.8, purpleGlowSideScore = 0.4,
                purpleGlowLowerScore = 0.4, colorRoiScore = 0.95, typeConfidence = 0.95,
            )),
            finalBossPlatforms = if (boss) listOf(FinalBossPlatformMatch(
                labelRect = bossLabel, confidence = 0.95, colorScore = 1.0, purpleActivationScore = 0.5,
            )) else emptyList(),
            frameWidth = 1280, frameHeight = 720,
            nodeSearchMode = mode, nodeSearchWindowCount = windowCount,
            nodeEvidenceSource = source,
            nodeRevalidationCount = if (source == NodeFrameEvidenceSource.MEMO_REVALIDATED) 1 else 0,
            nodeViewportSignature = "synthetic-current-viewport",
        )
        suspend fun nextCapture(): Long {
            var now = System.currentTimeMillis()
            while (now <= issuedAt) {
                delay(2L)
                now = System.currentTimeMillis()
            }
            issuedAt = now
            return now
        }
        suspend fun feedFull(
            result: LabyrinthEntryFrameResult = frame(),
            at: Long? = null,
            callbackWidth: Int = 1280,
            callbackHeight: Int = 720,
        ) {
            val capturedAt = at ?: nextCapture()
            withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                clock.set(capturedAt)
                lastAcceptedAt = capturedAt
                set("balancedDetailCapturedAt", capturedAt)
                set("balancedDetailSequence", ++sequence)
                set("balancedDetailWidth", callbackWidth)
                set("balancedDetailHeight", callbackHeight)
                set("balancedDetailEpoch", get("balancedSceneEpoch"))
                suspendCoroutine<Unit> { continuation ->
                    val method = session.javaClass.declaredMethods.first {
                        it.name.startsWith("processFrameResult") && it.parameterCount == 6
                    }.apply { isAccessible = true }
                    val args = arrayOf<Any?>(id, result, callbackWidth, callbackHeight, capturedAt, continuation)
                    try {
                        if (method.invoke(session, *adapt(method.parameterTypes, args)) !== COROUTINE_SUSPENDED) {
                            continuation.resume(Unit)
                        }
                    } catch (error: InvocationTargetException) {
                        continuation.resumeWithException(error.targetException)
                    }
                }
            }
        }
        suspend fun freshFrames(result: LabyrinthEntryFrameResult = frame(), count: Int = 3): Long {
            repeat(count) { feedFull(result) }
            return lastAcceptedAt
        }
        fun fast(page: LabyrinthEntryPageState, width: Int, height: Int, at: Long) {
            invoke("observeBalancedFast", id, LabyrinthFastFrameObservation(
                LabyrinthEntryPageObservation(page, 1.0, emptyMap(), LabyrinthAnchorScores(emptyMap())),
                ++sequence, at, width, height, 0L,
            ))
        }
        suspend fun awaitNative() = withTimeout(5_000L) { nativeEntered.await() }
        suspend fun awaitActions() = withTimeout(5_000L) {
            while (withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                (get("actionInFlight") as AtomicBoolean).get()
            }) delay(2L)
        }
        suspend fun close() = withContext(NonCancellable) {
            // The executor holds the session-manager mutex across executeGuarded. Always release
            // our artificial native barrier before asking the manager to stop, even after timeout.
            nativeRelease.complete(Unit)
            withTimeout(5_000L) {
                awaitActions()
                session.stop("node evidence fixture complete")
            }
            Unit
        }
        companion object {
            private fun route(type: Int, boss: Boolean): LabyrinthRouteJson {
                val specs = if (boss) listOf(
                    Triple(30601L, 3, LabyrinthNodeTypes.SHOP),
                    Triple(30701L, 3, LabyrinthNodeTypes.BOSS),
                    Triple(40101L, 4, LabyrinthNodeTypes.START),
                ) else listOf(
                    Triple(10101L, 1, LabyrinthNodeTypes.START), Triple(10201L, 1, type),
                )
                val nodes = specs.mapIndexed { index, spec -> LabyrinthNodeJson(
                    area = spec.second, column = (spec.first / 100 % 100).toInt(), row = 1,
                    blockId = spec.first, blockType = spec.third, questId = null,
                    nextBlockIds = specs.getOrNull(index + 1)?.let { listOf(it.first) }.orEmpty(),
                    isAreaLastPoint = false,
                ) }
                return LabyrinthRouteJson(
                    enterId = 1L, guildId = 1, difficulty = 1, attempt = 1,
                    rerollUntilFound = false, perfectStart = false, thirdBlockChoice = "fixture",
                    area3BossIds = emptyList(), area5BossIds = emptyList(),
                    nodes = nodes, allNodes = nodes, currentBlockId = nodes.first().blockId,
                )
            }
        }
    }

    private fun areaFourRoute(cursor: Long): LabyrinthRouteJson {
        fun node(id: Long, type: Int, vararg next: Long) = LabyrinthNodeJson(4, (id / 100 % 100).toInt(),
            (id % 100).toInt(), id, type, null, next.toList(), false)
        val nodes = listOf(node(40302, LabyrinthNodeTypes.EX_BATTLE, 40402),
            node(40402, LabyrinthNodeTypes.EVENT, 40501, 40502), node(40501, LabyrinthNodeTypes.NORMAL_BATTLE))
        return LabyrinthRouteJson(1, 1, 5, 1, false, false, "fixture", emptyList(), emptyList(),
            nodes, nodes + listOf(node(40301, LabyrinthNodeTypes.LINK), node(40401, LabyrinthNodeTypes.SHOP),
                node(40502, LabyrinthNodeTypes.LINK)), currentBlockId = cursor)
    }

    private fun eventForkRoute(vararg reachable: Long): LabyrinthRouteJson {
        fun node(id: Long, type: Int, vararg next: Long) = LabyrinthNodeJson(
            3, (id / 100 % 100).toInt(), (id % 100).toInt(), id, type, null, next.toList(), false,
        )
        val source = node(30303, LabyrinthNodeTypes.EVENT, *reachable)
        val target = node(30402, LabyrinthNodeTypes.LINK, 30502)
        val planned = listOf(source, target, node(30502, LabyrinthNodeTypes.NORMAL_BATTLE, 30601),
            node(30601, LabyrinthNodeTypes.SHOP))
        val others = listOf(node(30301, LabyrinthNodeTypes.EVENT), node(30302, LabyrinthNodeTypes.RELIC),
            node(30401, LabyrinthNodeTypes.EVENT, 30501), node(30403, LabyrinthNodeTypes.EVENT, 30503),
            node(30501, LabyrinthNodeTypes.NORMAL_BATTLE, 30601), node(30503, LabyrinthNodeTypes.EX_BATTLE, 30601))
        return LabyrinthRouteJson(1, 1, 5, 1, false, false, "fixture", emptyList(), emptyList(),
            planned, planned + others, currentBlockId = source.blockId)
    }

    private suspend fun Fixture.confirmForkMove() {
        val upper = NodeClassification(2, 1, LabyrinthNodeTypes.EVENT, 0.85, true, rect.copy(top = 58))
        val middle = upper.copy(row = 2, blockType = LabyrinthNodeTypes.LINK, screenRect = rect.copy(top = 237))
        val lower = upper.copy(row = 3, isClickable = false, screenRect = rect.copy(top = 420))
        val map = frame().copy(nodeClassifications = listOf(upper, middle, lower))
        repeat(3) { feedFull(map, clock.get() + 200L) }
        awaitActions()
        assertEquals(30402L, (get("pendingNodeTransition") as PendingNodeTransition).blockId)
        val dialog = map.copy(nodeMoveConfirmation = LabyrinthNodeMoveConfirmationObservation(1.0, rect, rect.copy(left = 200)))
        repeat(2) { feedFull(dialog, clock.get() + 1_500L) }
        awaitActions()
        assertNotNull((get("pendingNodeTransition") as PendingNodeTransition).confirmationDispatchedAtMillis)
    }

    @Test fun confirmedEventDetourRejoinsTheRouteAndTargetsTheReachableExOnMapReturn() = runBlocking {
        val f = Fixture(balanced = false, route = eventForkRoute(30402, 30403))
        try {
            f.start()
            f.confirmForkMove()
            val event = f.frame(page = LabyrinthEntryPageState.EVENT_CHOICE)
            f.feedFull(event, f.clock.get() + 200L)
            assertEquals(30303L, f.nodes.currentNode()?.blockId)
            f.feedFull(f.frame(page = LabyrinthEntryPageState.UNKNOWN), f.clock.get() + 100L)
            // Page-local proposals may be lost during the transition. The fresh move receipt survives.
            f.set("pendingNodeTransition", null)
            repeat(2) { f.feedFull(event, f.clock.get() + 250L) }
            assertEquals(30303L, f.nodes.currentNode()?.blockId)
            f.feedFull(event, f.clock.get() + 250L)
            val corrected = listOf(30303L, 30403L, 30503L, 30601L)
            assertEquals(listOf(30303L, 30403L), f.nodes.getState().visitedNodes)
            assertEquals(corrected, f.nodes.plannedRoute.map { it.blockId })
            withTimeout(2_000L) { while (f.savedCursors.isEmpty()) yield() }
            assertEquals(listOf(30403L), f.savedCursors)
            assertEquals(corrected, f.savedRoutes.single())
            val ledger = f.get("alphaRupeeLedger") as LabyrinthAlphaRupeeLedger
            assertEquals(30303L, ledger.entries.single { it.txKey == "enter:30403" }.fromBlockId)
            assertFalse(ledger.entries.any { it.blockId == 30402L })

            // Incident 135 saw the active EX and the inactive bottom battle, missing the middle row.
            val ex = NodeClassification(2, 1, LabyrinthNodeTypes.EX_BATTLE, 0.725, true, f.rect.copy(left = 451, top = 58))
            val normal = NodeClassification(2, 2, LabyrinthNodeTypes.NORMAL_BATTLE, 0.651, false, f.rect.copy(left = 451, top = 420))
            val map = f.frame().copy(nodeClassifications = listOf(ex, normal))
            f.feedFull(map, f.clock.get() + 100L)
            f.feedFull(map, f.clock.get() + 3_000L)
            repeat(2) { f.feedFull(map, f.clock.get() + 250L) }
            f.awaitActions()
            assertEquals(30503L, (f.get("pendingNodeTransition") as PendingNodeTransition).blockId)
        } finally { f.close() }
    }

    @Test fun ambiguousEventOrMapWithoutADestinationStopsTheConfirmedMove() = runBlocking {
        for (page in listOf(LabyrinthEntryPageState.EVENT_CHOICE, LabyrinthEntryPageState.NODE_SELECTION)) {
            val f = Fixture(balanced = false, route = eventForkRoute(30401, 30402, 30403))
            try {
                f.start()
                f.confirmForkMove()
                val frame = f.frame(page = page)
                if (page == LabyrinthEntryPageState.NODE_SELECTION) f.set("pendingNodeTransition", null)
                f.feedFull(frame, f.clock.get() + 250L)
                if (page == LabyrinthEntryPageState.EVENT_CHOICE) f.feedFull(frame, f.clock.get() + 250L)
                val wait = if (page == LabyrinthEntryPageState.EVENT_CHOICE) 250L else 6_000L
                f.feedFull(frame, f.clock.get() + wait)
                withTimeout(2_000L) { while (f.session.state.value.status != LabyrinthEntryRecognitionStatus.STOPPED) yield() }
                assertEquals(2, f.calls.get())
                assertTrue(f.savedCursors.isEmpty())
                assertEquals(30303L, f.nodes.currentNode()?.blockId)
            } finally { f.close() }
        }
    }

    @Test fun tapsWithoutAMoveDialogStopAfterOneRelocationAndRetry() = runBlocking {
        val f = Fixture(balanced = false)
        try {
            f.start()
            val map = f.frame()
            repeat(6) { attempt ->
                repeat(3) { f.feedFull(map, f.clock.get() + 1_000L) }
                f.awaitActions()
                assertEquals(10201L, (f.get("pendingNodeTransition") as PendingNodeTransition).blockId)
                f.feedFull(map, f.clock.get() + 100L)
                f.feedFull(map, f.clock.get() + 6_000L)
                f.awaitActions()
                if (attempt == 2) assertTrue(f.lastAction.get() is AutomationAction.Swipe)
            }
            withTimeout(2_000L) { while (f.session.state.value.status != LabyrinthEntryRecognitionStatus.STOPPED) yield() }
            assertEquals(7, f.calls.get())
            assertTrue(f.savedCursors.isEmpty())
        } finally { f.close() }
    }

    @Test fun delayedExRewardDiscardsTheUnconfirmedEventTapBeforeSavingAndAllowsRetry() = runBlocking {
        val f = Fixture(type = LabyrinthNodeTypes.EVENT, balanced = false, route = areaFourRoute(40302))
        try {
            f.start()
            var at = f.clock.get()
            val base = f.frame()
            val map = base.copy(nodeClassifications = base.nodeClassifications.map { it.copy(column = 2, row = 1) })
            suspend fun feed(frame: LabyrinthEntryFrameResult, elapsed: Long = 100) {
                at += elapsed
                f.feedFull(frame, at)
                f.awaitActions()
            }
            feed(f.frame(page = LabyrinthEntryPageState.BATTLE_RESULT))
            assertEquals(true, f.get("battleCompletionPendingSettle"))
            val emptyMap = map.copy(nodeClassifications = emptyList())
            feed(emptyMap)
            // Noisy BATTLE_RESULT flicker must NOT reset the monotonic grace timer once NODE_SELECTION started.
            feed(f.frame(page = LabyrinthEntryPageState.BATTLE_RESULT), 500)
            feed(emptyMap, 1_999)
            assertEquals(true, f.get("battleCompletionPendingSettle"))
            feed(emptyMap, 1)
            assertEquals(false, f.get("battleCompletionPendingSettle"))
            feed(f.frame(page = LabyrinthEntryPageState.BATTLE_RESULT))
            feed(map, 2_500)
            repeat(2) { feed(map) }
            assertEquals(false, f.get("battleCompletionPendingSettle"))
            val tapped = requireNotNull(f.get("pendingNodeTransition") as? PendingNodeTransition) {
                "${f.session.state.value.message} ${f.session.state.value.frameTrace}\n" +
                    AppLogger.snapshot().decodeToString().lines().takeLast(15).joinToString("\n")
            }
            assertEquals(40402L, tapped.blockId)
            assertEquals(LabyrinthNodeTypes.EX_BATTLE, tapped.confirmedSourceBlockType)
            assertEquals(0, tapped.confirmationAttempts)

            // A single noisy RELIC_CHOICE frame must NOT prematurely erase the pending transition.
            feed(f.frame(page = LabyrinthEntryPageState.RELIC_CHOICE), 100)
            assertNotNull(f.get("pendingNodeTransition"))
            // Sustained RELIC_CHOICE across multi-frame stability (>= 3 frames & >= 450ms) cancels the unconfirmed tap.
            feed(f.frame(page = LabyrinthEntryPageState.RELIC_CHOICE), 250)
            feed(f.frame(page = LabyrinthEntryPageState.RELIC_CHOICE), 250)
            assertNull(f.get("pendingNodeTransition"))
            assertEquals(40302L, f.nodes.currentNode()?.blockId)
            assertEquals(LabyrinthNodeTypes.EX_BATTLE, f.get("activeNodeType"))
            assertEquals(LabyrinthCombatKind.EX, f.session.state.value.combatContext?.kind)
            assertTrue(f.savedCursors.isEmpty())
            feed(map, 2_500)
            repeat(2) { feed(map) }
            assertEquals(40402L, (f.get("pendingNodeTransition") as PendingNodeTransition).blockId)
            val dialog = map.copy(nodeMoveConfirmation = LabyrinthNodeMoveConfirmationObservation(1.0,
                f.rect, f.rect.copy(left = 200)))
            repeat(2) { feed(dialog, 1_500) }
            assertEquals(1, (f.get("pendingNodeTransition") as PendingNodeTransition).confirmationAttempts)
            feed(f.frame(page = LabyrinthEntryPageState.EVENT_CHOICE))
            assertEquals(40402L, f.nodes.currentNode()?.blockId)
            withTimeout(2_000L) { while (f.savedCursors.isEmpty()) yield() }
            assertEquals(listOf(40402L), f.savedCursors)
        } finally { f.close() }
    }

    @Test fun offscreenTargetRequestsAScrollWithoutAccumulatingClickStability() = runBlocking {
        val f = Fixture(balanced = false)
        try {
            f.start()
            val empty = f.frame().copy(nodeClassifications = emptyList())
            val at = f.clock.get()
            val before = AppLogger.snapshot().decodeToString().lineSequence().lastOrNull { it.isNotBlank() }
            repeat(5) { f.feedFull(empty, at + (it + 1) * 400L) }
            f.awaitActions()
            assertTrue(f.session.state.value.message, f.lastAction.get() is AutomationAction.Swipe)
            assertEquals(0, f.get("pendingNodeClickStableFrames"))
            val snapshot = AppLogger.snapshot().decodeToString()
            val logs = before?.let { snapshot.substringAfterLast(it) } ?: snapshot
            assertTrue(logs.contains("node-target-offscreen"))
            assertTrue(logs.contains("node-scroll-request"))
            assertFalse(logs.contains("node-target-invalid"))
        } finally { f.close() }
    }

    @Test fun siblingConflictFlickerKeepsTheVisibleTargetWaitUntilTheCameraNudges() = runBlocking {
        fun node(id: Long, type: Int, vararg next: Long) = LabyrinthNodeJson(
            2, (id / 100 % 100).toInt(), (id % 100).toInt(), id, type, null, next.toList(), false,
        )
        val current = node(20502, LabyrinthNodeTypes.EX_BATTLE, 20601, 20602, 20603)
        val target = node(20602, LabyrinthNodeTypes.LINK)
        val route = LabyrinthRouteJson(1, 1, 5, 1, false, false, "fixture", emptyList(), emptyList(),
            listOf(current, target), listOf(current, target, node(20601, LabyrinthNodeTypes.EVENT),
                node(20603, LabyrinthNodeTypes.EVENT)), currentBlockId = current.blockId)
        val f = Fixture(balanced = false, route = route)
        try {
            f.start()
            val upper = NodeClassification(2, 1, LabyrinthNodeTypes.EVENT, 0.70, true, EntryPixelRect(535, 48, 186, 233))
            val lower = upper.copy(row = 2, screenRect = EntryPixelRect(535, 410, 186, 234))
            val changed = upper.copy(blockType = LabyrinthNodeTypes.SHOP, screenRect = EntryPixelRect(547, 48, 186, 233))
            var at = f.clock.get()
            for (direction in listOf(LabyrinthMapScanDirection.BACKWARD, LabyrinthMapScanDirection.FORWARD)) {
                for (frame in 1..13) {
                    val top = if (frame % 2 == 0) changed else upper
                    at += 500L
                    f.feedFull(f.frame().copy(nodeClassifications = listOf(top, lower)), at)
                    if (frame <= 12) {
                        assertEquals(frame, f.get("pendingNodeScrollStableFrames"))
                        assertEquals(frame % 2 == 0, f.nodes.getLastMatchResult()!!.conflicts.any { it.blockId == 20603L })
                    }
                }
                f.awaitActions()
                assertEquals(labyrinthMapNudge(1280, 720, direction, listOf(upper.screenRect!!, lower.screenRect!!)), f.lastAction.get())
                assertEquals(0, f.get("pendingNodeScrollStableFrames"))
            }
            assertEquals(2, f.calls.get())
            val missing = f.frame().copy(nodeClassifications = listOf(upper, lower))
            f.feedFull(missing, at + 500L)
            assertEquals(1, f.get("pendingNodeScrollStableFrames"))
            val middle = upper.copy(row = 2, blockType = target.blockType, screenRect = EntryPixelRect(535, 233, 186, 234))
            val found = missing.copy(nodeClassifications = listOf(upper, middle, lower.copy(row = 3)))
            repeat(3) { f.feedFull(found, at + (it + 1) * 1000L) }
            f.awaitActions()
            assertTrue(f.lastAction.get() is AutomationAction.Tap)
            assertEquals(0, f.get("pendingNodeScrollStableFrames"))
        } finally { f.close() }
    }

    @Test fun inactiveEventConflictWithAnActiveSiblingRollsBackOneStepOnlyThenRearmsAScan() = runBlocking {
        val f = Fixture(balanced = false, route = areaFourRoute(40402))
        try {
            f.start()
            val target = requireNotNull(f.nodes.currentRouteTarget())
            val conflict = NodePositionConflict(target.blockId, target.blockType, LabyrinthNodeTypes.EVENT,
                visualColumn = 2, visualRow = 1, confidence = 0.95, sourceClickable = false)
            val match = NodeMatchResult(40402, LabyrinthNodeTypes.EVENT, target, emptyList(), isComplete = false,
                conflicts = listOf(conflict, conflict.copy(blockId = 40502, expectedBlockType = LabyrinthNodeTypes.LINK,
                    visualRow = 2, sourceClickable = true)))
            fun nudge() = f.invoke("requestNodeMapNudge", f.id, "target", target.blockId, 1280, 720, f.clock.get(),
                "", emptyList<EntryPixelRect>(), "route-target-visible-but-not-active")
            fun exhaust() {
                f.nodes.javaClass.getDeclaredField("lastMatchResult").apply { isAccessible = true }.set(f.nodes, match)
                f.set("nodeRecoveryNudgeBlockId", target.blockId)
                f.set("nodeRecoveryNudgeCount", MAX_NODE_RECOVERY_NUDGES)
                nudge()
            }
            val ledger = f.get("alphaRupeeLedger") as LabyrinthAlphaRupeeLedger
            ledger.onBlockCleared(40402L, 4, LabyrinthNodeTypes.EVENT, areaEnd = false, timestampMillis = f.clock.get())
            assertTrue(ledger.entries.any { it.txKey == "clear:40402" })
            assertEquals(NodeAction.WaitForLoad, LabyrinthNodeActionPlanner().planAction(match))
            exhaust()
            assertEquals(40302L, f.nodes.currentNode()?.blockId)
            assertEquals(40402L, f.nodes.currentRouteTarget()?.blockId)
            assertFalse("rollback must retract optimistic clear for unplayed 40402",
                ledger.entries.any { it.txKey == "clear:40402" })
            f.nodes.afterClick(40402)
            exhaust()
            assertEquals(40402L, f.nodes.currentNode()?.blockId)
            nudge()
            f.awaitActions()
            assertTrue(f.lastAction.get() is AutomationAction.Swipe)
            assertEquals(1, f.get("nodeScrollAttempts"))
            assertEquals(0, f.get("nodeRecoveryNudgeCount"))
            assertEquals(listOf(40302L), f.savedCursors)
        } finally { f.close() }
    }

    @Test fun allSixOrdinaryNodeTypesUseTheActualSharedClickPath() = runBlocking {
        for (type in listOf(LabyrinthNodeTypes.NORMAL_BATTLE, LabyrinthNodeTypes.EX_BATTLE,
            LabyrinthNodeTypes.LINK, LabyrinthNodeTypes.EVENT, LabyrinthNodeTypes.RELIC, LabyrinthNodeTypes.SHOP)) {
            val f = Fixture(type = type)
            try {
                f.start()
                f.freshFrames(count = 2)
                assertEquals("must wait for three current frames: " + type, 0, f.calls.get())
                f.feedFull()
                f.awaitActions()
                assertEquals("shared node path did not dispatch: " + type + " / " + f.session.state.value.message,
                    1, f.calls.get())
                assertEquals(1, f.nativeEntries.get())
                val tap = f.lastAction.get() as AutomationAction.Tap
                val expected = LabyrinthNodeActionPlanner().getBaseClickPosition(f.rect)
                assertEquals(expected.first.toFloat(), tap.point.x, 0f)
                assertEquals(expected.second.toFloat(), tap.point.y, 0f)
                assertEquals(1, f.get("nodeTapAttempts"))
                assertNotNull(f.get("pendingNodeTransition"))
                assertEquals(10101L, f.nodes.getState().currentNodeId)
            } finally { f.close() }
        }
    }

    @Test fun trackedAndMemoRevalidatedSourcesProvideCurrentFrameProof() = runBlocking {
        for (source in listOf(NodeFrameEvidenceSource.TRACKED, NodeFrameEvidenceSource.MEMO_REVALIDATED)) {
            val f = Fixture()
            try {
                f.start()
                f.freshFrames(f.frame(source = source, windowCount = 0))
                f.awaitActions()
                assertEquals(source.name, 1, f.calls.get())
            } finally { f.close() }
        }
    }

    @Test fun noneOrDeferredEvidenceCannotBorrowVisibleCandidateOrWindowCount() = runBlocking {
        val f = Fixture()
        try {
            f.start()
            f.freshFrames(count = 2)
            f.freshFrames(f.frame(source = NodeFrameEvidenceSource.NONE, mode = "deferred", windowCount = 0), count = 3)
            f.freshFrames(f.frame(source = NodeFrameEvidenceSource.NONE, mode = "full", windowCount = 999), count = 9)
            assertEquals(0, f.calls.get())
            assertEquals(0, f.nativeEntries.get())
            withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                assertFalse(f.evidence.isCurrentFrame(f.lastAcceptedAt))
                assertEquals(0, f.get("pendingNodeClickStableFrames"))
            }
            f.freshFrames()
            f.awaitActions()
            assertEquals(1, f.calls.get())
        } finally { f.close() }
    }

    @Test fun duplicateCaptureTimestampResetsStabilityInsteadOfCountingNewVision() = runBlocking {
        val f = Fixture()
        try {
            f.start()
            val repeated = f.freshFrames(count = 2)
            repeat(12) { f.feedFull(at = repeated) }
            assertEquals(0, f.calls.get())
            withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                assertFalse(f.evidence.isCurrentFrame(repeated))
                assertEquals(0, f.get("pendingNodeClickStableFrames"))
            }
            f.freshFrames()
            f.awaitActions()
            assertEquals(1, f.calls.get())
        } finally { f.close() }
    }

    @Test fun mismatchedDetailDimensionsNeverAuthorizeCurrentNodeCoordinates() = runBlocking {
        val f = Fixture()
        try {
            f.start()
            repeat(3) { f.feedFull(f.frame().copy(frameWidth = 1920, frameHeight = 1080)) }
            assertEquals(0, f.calls.get())
            withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                assertFalse(f.evidence.isCurrentFrame(f.lastAcceptedAt))
            }
            f.freshFrames()
            f.awaitActions()
            assertEquals(1, f.calls.get())
        } finally { f.close() }
    }

    @Test fun dedicatedBossLocatorWithZeroOrdinaryWindowsStillGetsSharedProtection() = runBlocking {
        val f = Fixture(boss = true)
        try {
            f.start()
            assertEquals(30701L, f.nodes.directFinalBossTarget()?.blockId)
            f.freshFrames(f.frame(source = NodeFrameEvidenceSource.NONE))
            assertEquals(0, f.calls.get())
            f.freshFrames()
            f.awaitActions()
            assertEquals(1, f.calls.get())
            assertEquals(1, f.nativeEntries.get())
            val expectedRect = requireNotNull(finalBossPlatformClickRect(f.frame().finalBossPlatforms, 1280, 720, null))
            val expected = LabyrinthNodeActionPlanner().getBaseClickPosition(expectedRect)
            val tap = f.lastAction.get() as AutomationAction.Tap
            assertEquals(expected.first.toFloat(), tap.point.x, 0f)
            assertEquals(expected.second.toFloat(), tap.point.y, 0f)
        } finally { f.close() }
    }

    @Test fun nextUnverifiedDetailInSameControlTurnCancelsQueuedNodeTap() = runBlocking {
        val f = Fixture()
        try {
            f.start(); f.freshFrames(count = 2)
            val third = f.nextCapture()
            val fourth = f.nextCapture()
            withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                f.feedFull(at = third)
                f.feedFull(f.frame(source = NodeFrameEvidenceSource.NONE, mode = "deferred"), fourth)
            }
            f.awaitActions()
            assertEquals(0, f.calls.get())
            assertEquals(0, f.nativeEntries.get())
            assertEquals(0, f.get("nodeTapAttempts"))
            assertEquals(0, f.session.state.value.actionCount)
            assertEquals(Long.MIN_VALUE, f.get("lastNodeActionAt"))
        } finally { f.close() }
    }

    @Test fun newTrustedRectangleCannotLoanItsEvidenceToOldQueuedCoordinates() = runBlocking {
        val f = Fixture()
        try {
            f.start(); f.freshFrames(count = 2)
            val third = f.nextCapture()
            val fourth = f.nextCapture()
            val newRect = f.rect.copy(left = f.rect.left + 200)
            withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                f.feedFull(at = third)
                f.feedFull(f.frame(candidateRect = newRect), fourth)
            }
            f.awaitActions()
            assertEquals(0, f.calls.get())
            assertEquals(0, f.nativeEntries.get())
            f.freshFrames(f.frame(candidateRect = newRect))
            f.awaitActions()
            assertEquals(1, f.calls.get())
            assertEquals((newRect.left + newRect.width / 2).toFloat(),
                (f.lastAction.get() as AutomationAction.Tap).point.x, 0f)
        } finally { f.close() }
    }

    @Test fun acceptedDetailEarlyReturnRevokesNodeAlreadyWaitingAtNativeBoundary() = runBlocking {
        val f = Fixture(blockNative = true)
        try {
            f.start(); f.freshFrames(); f.awaitNative()
            assertTrue(requireNotNull(f.nativePermit.get()).invoke())
            withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                f.set("channelPromptVisibleUntil", System.currentTimeMillis() + 5_000L)
            }
            f.feedFull(f.frame())
            assertFalse(requireNotNull(f.nativePermit.get()).invoke())
            f.nativeRelease.complete(Unit); f.awaitActions()
            assertEquals(1, f.nativeEntries.get())
            assertEquals(0, f.calls.get())
            assertEquals(0, f.get("nodeTapAttempts"))
        } finally { f.close() }
    }

    @Test fun resizeRevokesNativeTokenWithoutRequiringAnotherAcceptedDetail() = runBlocking {
        val f = Fixture(blockNative = true)
        try {
            f.start(); f.freshFrames(); f.awaitNative()
            withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                f.fast(LabyrinthEntryPageState.NODE_SELECTION, 1920, 1080, System.currentTimeMillis())
            }
            assertFalse(requireNotNull(f.nativePermit.get()).invoke())
            f.nativeRelease.complete(Unit); f.awaitActions()
            assertEquals(0, f.calls.get())
        } finally { f.close() }
    }

    @Test fun firstDifferentPositiveFastRevokesNativeNodeBeforeSceneConfirmation() = runBlocking {
        val f = Fixture(blockNative = true)
        try {
            withTimeout(5_000L) {
                f.start(); f.freshFrames(); f.awaitNative()
                withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                    val oldScene = f.get("balancedSceneEpoch")
                    val oldCapture = f.lastAcceptedAt
                    val oldDetail = f.session.state.value.lastResult
                    val oldPermit = requireNotNull(f.nativePermit.get())
                    assertTrue(oldPermit())
                    f.fast(LabyrinthEntryPageState.SHOP, 1280, 720, System.currentTimeMillis())
                    assertEquals(LabyrinthEntryPageState.SHOP, f.get("balancedPendingPositivePage"))
                    assertEquals(LabyrinthEntryPageState.NODE_SELECTION, f.get("balancedPositivePage"))
                    assertEquals("one fast page must not yet advance the scene", oldScene, f.get("balancedSceneEpoch"))
                    assertEquals(oldCapture, f.lastAcceptedAt)
                    assertSame("no new detail was accepted", oldDetail, f.session.state.value.lastResult)
                    assertFalse("the provisional positive page must already fence native input", oldPermit())
                }
                f.nativeRelease.complete(Unit); f.awaitActions()
                assertEquals(1, f.nativeEntries.get())
                assertEquals(0, f.calls.get())
                assertEquals(0, f.get("nodeTapAttempts"))
            }
        } finally { f.close() }
    }

    @Test fun legacySelfConsistentResizeStartsNewStabilityEvenForTheSameRectangle() = runBlocking {
        val f = Fixture(balanced = false)
        try {
            withTimeout(5_000L) {
                f.start(); f.freshFrames(count = 2); f.awaitActions()
                assertEquals(0, f.calls.get())
                assertEquals(2, f.get("pendingNodeClickStableFrames"))
                val resized = f.frame().copy(frameWidth = 1920, frameHeight = 1080)
                // Exact same rect defeats the old geometric tolerance gate. Only size history
                // can prevent this third capture from inheriting the old two stable observations.
                assertEquals(f.rect, resized.nodeClassifications.single().screenRect)
                f.feedFull(resized, callbackWidth = 1920, callbackHeight = 1080)
                f.awaitActions()
                withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                    assertTrue("the resized frame is valid, not a callback/result mismatch",
                        f.evidence.isCurrentFrame(f.lastAcceptedAt))
                    assertEquals(1, f.get("pendingNodeClickStableFrames"))
                }
                assertEquals(0, f.calls.get())
                assertEquals(0, f.nativeEntries.get())
                f.feedFull(resized, callbackWidth = 1920, callbackHeight = 1080)
                f.awaitActions()
                assertEquals(0, f.calls.get())
                f.feedFull(resized, callbackWidth = 1920, callbackHeight = 1080)
                f.awaitActions()
                assertEquals(1, f.calls.get())
                assertEquals(1, f.nativeEntries.get())
            }
        } finally { f.close() }
    }

    @Test fun confirmedFastSceneChangeRevokesNodeWaitingForNativeDispatch() = runBlocking {
        val f = Fixture(blockNative = true)
        try {
            f.start(); f.freshFrames(); f.awaitNative()
            withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                val at = System.currentTimeMillis()
                f.fast(LabyrinthEntryPageState.SHOP, 1280, 720, at)
                f.fast(LabyrinthEntryPageState.SHOP, 1280, 720, at + 301L)
            }
            assertFalse(requireNotNull(f.nativePermit.get()).invoke())
            f.nativeRelease.complete(Unit); f.awaitActions()
            assertEquals(0, f.calls.get())
        } finally { f.close() }
    }

    @Test fun balancedPauseRevokesNativeInputBeforeAcknowledgementWithoutFixtureDeadlock() = runBlocking {
        val f = Fixture(blockNative = true)
        try {
            withTimeout(5_000L) {
                f.start(); f.freshFrames(); f.awaitNative()
                val originalPermit = requireNotNull(f.nativePermit.get())
                assertTrue(originalPermit())
                // setPaused publishes its atomics before waiting for the manager mutex held by
                // executeGuarded. Do not await its acknowledgement before releasing that holder.
                val pause = async(start = CoroutineStart.UNDISPATCHED) { f.session.setPaused(true) }
                assertFalse(originalPermit())
                assertFalse(pause.isCompleted)
                f.nativeRelease.complete(Unit)
                assertTrue(pause.await())
                f.awaitActions()
                assertTrue(f.session.setPaused(false))
                assertFalse("resume must not revive the pre-pause native permit", originalPermit())
                assertEquals(1, f.nativeEntries.get())
                assertEquals(0, f.calls.get())
                assertEquals(0, f.get("nodeTapAttempts"))
            }
        } finally { f.close() }
    }

    @Test fun legacyPauseResumeRevokesOldFrameProofAndRestartsNodeStability() = runBlocking {
        val f = Fixture(balanced = false)
        try {
            withTimeout(5_000L) {
                f.start(); f.freshFrames(count = 2); f.awaitActions()
                assertEquals(0, f.calls.get())
                assertEquals(2, f.get("pendingNodeClickStableFrames"))
                val oldToken = withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                    requireNotNull(f.evidence.capture(f.lastAcceptedAt))
                }
                assertTrue(oldToken.isCurrent())
                // No in-flight manager lock: verify completed legacy lifecycle changes, not
                // preemption that its serialized pause API does not promise.
                assertTrue(f.session.setPaused(true))
                assertFalse(oldToken.isCurrent())
                assertTrue(f.session.setPaused(false))
                assertFalse(oldToken.isCurrent())
                assertEquals(0, f.get("pendingNodeClickStableFrames"))
                assertEquals(0, f.calls.get())
                f.freshFrames(count = 2); f.awaitActions()
                assertEquals(0, f.calls.get())
                f.feedFull(); f.awaitActions()
                assertEquals(1, f.calls.get())
                assertEquals(1, f.nativeEntries.get())
                assertFalse(oldToken.isCurrent())
            }
        } finally { f.close() }
    }

    @Test fun nodeExecutionResetRevokesOldNativeInputEvenWhileSessionIdIsUnchanged() = runBlocking {
        val f = Fixture(blockNative = true)
        try {
            f.start(); f.freshFrames(); f.awaitNative()
            val originalId = f.id
            withContext(LabyrinthFourThreadRuntime.controlDispatcher) { f.invoke("resetNodeExecutionState") }
            assertEquals(originalId, f.id)
            assertFalse(requireNotNull(f.nativePermit.get()).invoke())
            f.nativeRelease.complete(Unit); f.awaitActions()
            assertEquals(0, f.calls.get())
        } finally { f.close() }
    }

    @Test fun nativeDelayCannotUseEvidencePastItsOriginalCaptureDeadline() = runBlocking {
        val f = Fixture(blockNative = true)
        try {
            f.start(); val capturedAt = f.freshFrames(); f.awaitNative()
            val remaining = (capturedAt + LabyrinthBalancedEvidence.MAX_ACTION_EVIDENCE_AGE_MILLIS + 30L -
                System.currentTimeMillis()).coerceAtLeast(0L)
            delay(remaining)
            withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                // No new frame/revision: this must be the age check, not a replacement-frame veto.
                assertTrue(f.evidence.isCurrentFrame(capturedAt))
            }
            assertFalse(requireNotNull(f.nativePermit.get()).invoke())
            f.nativeRelease.complete(Unit); f.awaitActions()
            assertEquals(0, f.calls.get())
        } finally { f.close() }
    }

    @Test fun existingNonNodeLegacyEventDispatchDoesNotRequireNodeEvidence() = runBlocking {
        val f = Fixture()
        try {
            f.start()
            val at = f.nextCapture()
            f.feedFull(f.frame(source = NodeFrameEvidenceSource.NONE, page = LabyrinthEntryPageState.EVENT_CHOICE), at)
            withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                assertNull(f.evidence.capture(at))
                f.invoke("dispatchPostEntryTap", f.id, LabyrinthPostEntryActionKind.SELECT_EVENT,
                    "legacy single event selection", EntryPixelRect(500, 540, 200, 100), at,
                    null, null, null, null, null, false, emptyList<String>())
            }
            f.awaitActions()
            assertEquals(1, f.calls.get())
        } finally { f.close() }
    }

    @Test fun strongBindingWatchdogResetsContradictionHoldWithinMemoryWindow() = runBlocking {
        val f = Fixture()
        try {
            f.start()
            val at = f.nextCapture()
            // Run one frame on NODE_SELECTION so nodeActionEvidence considers `at` fresh.
            f.feedFull(f.frame(source = NodeFrameEvidenceSource.SEARCH), at)
            withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                val contradictoryStrongRect = EntryPixelRect(200, 140, 186, 233)
                f.set("strongRouteTargetBindingBlockId", 10201L)
                f.set("strongRouteTargetBindingRect", contradictoryStrongRect)
                f.set("strongRouteTargetBindingAtMillis", at)
                f.set("pendingNodeClickStableFrames", 0)
                val action = NodeAction.ClickNode(10201L, LabyrinthNodeTypes.NORMAL_BATTLE, f.rect)
                // Keep `timestampMillis == at` so nodeActionEvidence.isCurrentFrame remains verified across holds.
                // First 19 weak contradictions within 8_000ms hold the click and keep stability at 0.
                repeat(19) { step ->
                    f.invoke("onNodeClickPlanned", f.id, f.nodes, action, 1280, 720, at, "v")
                    assertEquals(step + 1, f.get("strongBindingContradictionCount"))
                    assertEquals(0, f.get("pendingNodeClickStableFrames"))
                    assertNotNull(f.get("strongRouteTargetBindingRect"))
                }
                // 20th contradiction trips the watchdog even while strong memory is still active (< 8_000ms).
                f.invoke("onNodeClickPlanned", f.id, f.nodes, action, 1280, 720, at, "v")
                assertEquals(0, f.get("strongBindingContradictionCount"))
                assertNull(f.get("strongRouteTargetBindingRect"))
                assertEquals(1, f.get("pendingNodeClickStableFrames"))
            }
        } finally { f.close() }
    }
}

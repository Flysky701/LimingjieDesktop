package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.automation.capture.RefCountedFrameLease
import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthRunPlanningContext
import com.landosol.toolbox.labyrinth.kernel.planning.ShopStockVersion
import com.landosol.toolbox.labyrinth.concurrent.LabyrinthFourThreadRuntime
import com.landosol.toolbox.labyrinth.concurrent.LabyrinthHelpingExecutor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class Batch5PlanningAndDiagnosticTest {
    private val control = LabyrinthFourThreadRuntime.controlDispatcher
    private val scope = CoroutineScope(SupervisorJob() + control)
    private suspend fun awaitCondition(test: () -> Boolean) = withTimeout(4_000) {
        while (!withContext(control) { test() }) delay(2)
    }

    @Test fun `long CPU leaves control counter moving and running cancel does not start next body early`() = runBlocking {
        val entered = CountDownLatch(1)
        val exit = CountDownLatch(1)
        val nextBodies = AtomicInteger()
        val ticks = AtomicInteger()
        val slot = LabyrinthBalancedPlanningSlot<String, String>(scope, { 1000L }) {
            assertTrue(LabyrinthFourThreadRuntime.isControlThread())
        }
        try {
            withContext(control) { assertNull(slot.request("old") { entered.countDown(); exit.await(); "old-result" }) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            repeat(12) { withContext(control) { ticks.incrementAndGet() } }
            assertEquals(12, ticks.get())
            withContext(control) {
                assertNull(slot.request("new") { nextBodies.incrementAndGet(); "new-result" })
                assertTrue(slot.busy)
            }
            assertEquals("cancelled future is not quiescence", 0, nextBodies.get())
            exit.countDown()
            awaitCondition { !slot.busy }
            withContext(control) {
                assertEquals("new-result", slot.request("new") { error("must use ready") })
                assertEquals(1L, slot.discarded)
            }
            assertEquals(1, nextBodies.get())
        } finally {
            exit.countDown()
            withContext(control) { slot.invalidate() }
            awaitCondition { !slot.busy }
        }
    }

    @Test fun `failure clears single flight and same semantic key retries instead of poisoning cache`() = runBlocking {
        val attempts = AtomicInteger()
        val slot = LabyrinthBalancedPlanningSlot<String, String>(scope, { 1000L }, {})
        try {
            withContext(control) { slot.request("same") { attempts.incrementAndGet(); error("transient") } }
            awaitCondition { !slot.busy }
            withContext(control) { assertNull(slot.request("same") { attempts.incrementAndGet(); "ok" }) }
            awaitCondition { !slot.busy }
            withContext(control) { assertEquals("ok", slot.request("same") { error("cached") }) }
            assertEquals(2, attempts.get())
        } finally { withContext(control) { slot.invalidate() }; awaitCondition { !slot.busy } }
    }

    @Test fun `timed out request publishes current fallback while the obsolete worker quiesces`() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slot = LabyrinthBalancedPlanningSlot<String, String>(scope, { 1234L }, {})
        try {
            withContext(control) {
                slot.request("before", 60_000, { error("unexpected recovery") }) {
                    entered.countDown()
                    release.await()
                    "obsolete"
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            withContext(control) {
                val decision = slot.request("latest", 0, { failure ->
                    assertTrue(failure is java.util.concurrent.TimeoutException)
                    "local"
                }) { error("queued after deadline") }
                assertEquals("local", decision)
                assertTrue(slot.busy)
                assertEquals(1234L, slot.readyAt)
            }
            release.countDown()
            awaitCondition { !slot.busy }
            withContext(control) {
                assertEquals("local", slot.request("latest") { error("late worker replaced recovery") })
                assertEquals(1L, slot.submittedCount)
            }
        } finally { release.countDown(); withContext(control) { slot.invalidate() }; awaitCondition { !slot.busy } }
    }

    @Test fun alternatingUnconsumedCompletionsFallBackAtThreeSecondsWithoutCancellation() = runBlocking(control) {
        var millis = 0L
        val slot = LabyrinthBalancedPlanningSlot<Int, String>(this, { millis }, {}, { TimeUnit.MILLISECONDS.toNanos(millis) })
        fun poll(key: Int) = slot.request(key, 3_000, { failure ->
            assertTrue(failure is java.util.concurrent.TimeoutException)
            "fallback-$key"
        }) { "ready-$key" }

        repeat(60) { frame ->
            assertNull(poll(frame % 2))
            withTimeout(2_000) { while (slot.busy) yield() }
            millis += 50
        }
        assertEquals("fallback-0", poll(0))
        assertEquals("fallback-0", poll(0))
        assertEquals(60L, slot.completedCount)
        assertEquals(0L, slot.cancelledCount)
        slot.confirmConsumed(0)
        assertNull(poll(1))
        withTimeout(2_000) { while (slot.busy) yield() }
        assertEquals("ready-1", poll(1))
    }

    @Test fun staleReadyReadsAndUnconsumedFallbacksKeepTheOriginalDeadline() = runBlocking(control) {
        var millis = 0L
        var adopted = 0
        val slot = LabyrinthBalancedPlanningSlot<Int, String>(this, { millis }, {}, { millis * 1_000_000 })
        fun poll(key: Int) = slot.request(key, 3_000, { "fallback-$key" }, { adopted++ }) { "ready-$key" }
        repeat(6) { index ->
            val key = index % 2
            assertNull(poll(key))
            withTimeout(2_000) { while (slot.busy) yield() }
            assertEquals("ready-$key", poll(key))
            assertEquals(millis, slot.readyAt) // Captured at completion; the caller cannot adopt this frame.
            millis += 500
        }
        assertEquals("fallback-0", poll(0))
        slot.confirmConsumed(1) // An obsolete reader cannot consume the fallback.
        assertEquals("fallback-1", poll(1))
        assertEquals(6L, slot.submittedCount)
        assertEquals(0, adopted)
        millis++
        assertEquals("fallback-1", poll(1))
        slot.confirmConsumed(1)
        slot.confirmConsumed(1)
        assertEquals(1, adopted)
        assertNull(poll(0))
        withTimeout(2_000) { while (slot.busy) yield() }
    }

    @Test fun degradedShopGenerationsPublishLocallyAfterInvalidationAndLogOneStackPerVisit() = runBlocking(control) {
        for (area in listOf(2, 4)) {
            val failure = IllegalStateException("shop-generation-test-$area")
            val policy = LabyrinthShopPolicy(planningNanoTime = { throw failure })
            var now = 1000L
            val slot = LabyrinthBalancedPlanningSlot<List<Any?>, LabyrinthShopDecision>(this, { now }, {})
            policy.planningSlot = slot
            val ctx = LabyrinthRunPlanningContext(true, 5, area, emptyList(), 1, false, false,
                emptySet(), emptyMap(), 1000, passEstimator = null, cacheFingerprint = "")
            fun poll(generation: Long) = policy.decide(area, emptyList(), emptyList(), refreshAvailable = false,
                planningContext = ctx, stockVersion = ShopStockVersion(83, generation))
            if (area == 4) {
                repeat(4) { assertTrue(poll(it.toLong()) is LabyrinthShopDecision.Close) }
                assertEquals(0L, slot.submittedCount)
                assertNull(policy.requestedPlanningKey)
                continue
            }
            assertTrue(poll(0) is LabyrinthShopDecision.Wait)
            withTimeout(2000) { while (slot.busy) yield() }
            assertTrue(poll(0) is LabyrinthShopDecision.Close)
            slot.confirmConsumed(requireNotNull(policy.requestedPlanningKey))
            for (generation in 1L..3L) {
                slot.invalidate()
                now++
                assertTrue(poll(generation) is LabyrinthShopDecision.Close)
                val key = requireNotNull(policy.requestedPlanningKey)
                assertTrue(slot.isReadyFor(key))
                assertEquals(now, slot.readyAt)
                slot.confirmConsumed(key)
                assertFalse(slot.busy)
            }
            assertEquals(1L, slot.submittedCount)
            val lines = AppLogger.snapshot().decodeToString().lines()
            assertEquals(1, lines.count { it == failure.toString() })
            assertTrue(lines.count { "W PathB: 区域${area}商店 访次=83" in it } >= 4)
        }
    }

    @Test fun failedRecoveryIsTerminalForItsKeyOnCompletionAndTimeout() = runBlocking(control) {
        for (timeout in listOf(3_000L, 0L)) {
            val slot = LabyrinthBalancedPlanningSlot<String, String>(this, { 100L }, {})
            var recoveries = 0
            fun request(key: String) = slot.request(key, timeout, {
                recoveries++
                error("recovery detail")
            }) { error("planner detail") }
            assertNull(request("A"))
            withTimeout(2_000) { while (slot.busy) yield() }
            repeat(3) {
                assertNull(request("A"))
                assertTrue(slot.terminalFailureMessage.orEmpty().contains("recovery detail"))
                assertFalse(slot.hasReady)
            }
            assertEquals(1, recoveries)
            assertEquals(if (timeout == 0L) 0L else 1L, slot.submittedCount)
            assertNull(slot.request("B") { "new key" })
            withTimeout(2_000) { while (slot.busy) yield() }
            assertNull(slot.terminalFailureMessage)
            assertEquals("new key", slot.request("B") { error("resubmitted") })
            assertNull(request("A"))
            withTimeout(2_000) { while (slot.busy) yield() }
            slot.invalidate()
            assertNull(slot.terminalFailureMessage)
            assertNull(slot.request("A") { "reset" })
            withTimeout(2_000) { while (slot.busy) yield() }
            assertEquals("reset", slot.request("A") { error("resubmitted") })
        }
    }

    @Test fun assertionErrorIsRecoveredOnceForTheCurrentKey() = runBlocking(control) {
        val slot = LabyrinthBalancedPlanningSlot<String, String>(this, { 1234L }, {})
        val failure = AssertionError("model assertion")
        var recoveries = 0
        assertNull(slot.request("same", 3_000, {
            assertSame(failure, it)
            recoveries++
            "local"
        }) { throw failure })
        withTimeout(2_000) { while (slot.busy) yield() }
        repeat(3) { assertEquals("local", slot.request("same") { error("resubmitted") }) }
        assertEquals(1, recoveries)
        assertEquals(1L, slot.submittedCount)
    }

    @Test fun errorWithoutRecoveryIsSurfacedWithoutRetryingTheSameKey() = runBlocking(control) {
        val slot = LabyrinthBalancedPlanningSlot<String, String>(this, { 1234L }, {})
        val failure = LinkageError("unavailable model")
        assertNull(slot.request("same") { throw failure })
        withTimeout(2_000) { while (slot.busy) yield() }
        repeat(3) {
            assertSame(failure, runCatching { slot.request("same") { "resubmitted" } }.exceptionOrNull())
        }
        assertEquals(1L, slot.submittedCount)
        slot.invalidate()
        assertNull(slot.request("same") { "reloaded" })
        withTimeout(2_000) { while (slot.busy) yield() }
        assertEquals("reloaded", slot.request("same") { error("resubmitted") })
    }

    @Test fun fullQueueRecoversTheRejectionCauseWithoutRetrying() = runBlocking(control) {
        val pool = LabyrinthFourThreadRuntime.computeExecutor as LabyrinthHelpingExecutor
        val entered = CountDownLatch(pool.workerCount)
        val release = CountDownLatch(1)
        val queued = mutableListOf<Future<*>>()
        val slot = LabyrinthBalancedPlanningSlot<String, String>(this, { 1234L }, {})
        try {
            repeat(pool.workerCount) { pool.execute { entered.countDown(); release.await() } }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            repeat(pool.queueCapacity) { queued += pool.submit {} }
            assertNull(slot.request("same", 3_000, { failure ->
                assertTrue(failure is RejectedExecutionException)
                assertTrue(failure.message.orEmpty().contains("capacity="))
                "local"
            }) { error("queue full") })
            assertFalse(slot.busy)
            assertEquals("local", slot.request("same") { error("resubmitted") })
            assertEquals(1L, slot.submittedCount)
        } finally {
            queued.forEach { it.cancel(false) }
            release.countDown()
        }
    }

    @Test fun `pause invalidation discards old completion and cannot clear resumed new slot`() = runBlocking {
        val entered = CountDownLatch(1); val exit = CountDownLatch(1)
        val slot = LabyrinthBalancedPlanningSlot<String, String>(scope, { 1000L }, {})
        try {
            withContext(control) { slot.request("before-pause") { entered.countDown(); exit.await(); "old" } }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            withContext(control) {
                slot.invalidate()
                slot.request("after-resume") { "fresh" }
            }
            exit.countDown(); awaitCondition { !slot.busy }
            withContext(control) { assertEquals("fresh", slot.request("after-resume") { error("not cached") }) }
        } finally { exit.countDown(); withContext(control) { slot.invalidate() }; awaitCondition { !slot.busy } }
    }

    @Test fun `diagnostic lane active plus latest pending releases running lease only after exit`() = runBlocking {
        val entered = CountDownLatch(1); val exit = CountDownLatch(1)
        val disposed = AtomicInteger(); val invoked = AtomicInteger()
        val lane = LabyrinthBalancedDiagnosticLane(scope) { assertTrue(LabyrinthFourThreadRuntime.isControlThread()) }
        val active = RefCountedFrameLease.create("active") { disposed.incrementAndGet() }
        try {
            withContext(control) { lane.offer({ active.close() }) { entered.countDown(); exit.await(); active.value; invoked.incrementAndGet() } }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            withContext(control) {
                repeat(20) { index ->
                    val pending = RefCountedFrameLease.create("pending-$index") { disposed.incrementAndGet() }
                    lane.offer({ pending.close() }) { pending.value; invoked.incrementAndGet() }
                }
                assertTrue(lane.busy); assertTrue(lane.hasPending)
                assertEquals(19L, lane.replacements)
                assertEquals(19, disposed.get())
                lane.clear()
                assertTrue(lane.busy)
                assertFalse(active.isClosed)
                assertEquals(20, disposed.get())
            }
            exit.countDown(); awaitCondition { !lane.busy }
            assertTrue(active.isClosed)
            assertEquals(21, disposed.get())
            assertEquals(1, invoked.get())
        } finally { exit.countDown(); withContext(control) { lane.clear() }; awaitCondition { !lane.busy } }
    }

    @Test fun `qualification order roster context round and planner identity are semantic key inputs`() {
        fun planner() = LabyrinthRoleRewardChoicePlanner(emptyMap(), LabyrinthRoleChoicePolicy(
            LabyrinthTeamOptimizer(LabyrinthTeamScorer(LabyrinthTeamScoringConfig(attributeDamageBonus = (1..5).associateWith { 0.0 })))))
        val p = planner()
        val two = listOf(LabyrinthBalancedRoleCandidateKey("left", "r1", "一", true),
            LabyrinthBalancedRoleCandidateKey("center", "r2", "二", true),
            LabyrinthBalancedRoleCandidateKey("right", "r3", "三", false))
        val key = LabyrinthBalancedRolePlanningKey("session", 1, 2, 3, p, two, listOf("r5", "r4"),
            LabyrinthRoleDecisionContext(4))
        assertEquals(key, key.copy(candidates = two.toList()))
        assertNotEquals(key, key.copy(candidates = two.dropLast(1) + two.last().copy(qualified = true)))
        assertNotEquals(key, key.copy(candidates = two.reversed()))
        assertNotEquals(key, key.copy(acquiredIds = key.acquiredIds.reversed()))
        assertNotEquals(key, key.copy(context = key.context.copy(defenseMarkStacks = 5)))
        assertNotEquals(key, key.copy(round = 3))
        assertNotEquals(key, key.copy(generation = 2))
        assertNotEquals(key, key.copy(planner = planner()))
    }
}

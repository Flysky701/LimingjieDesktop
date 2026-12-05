package com.landosol.toolbox.automation.session

import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameSessionResetPresenceTest {
    @Test fun `cached game is immediate and missing or mismatched cache probes at most once a second`() = runTest {
        val game = "com.bilibili.priconne"
        val launcher = "com.android.launcher"
        var cached: String? = game
        var live: String? = launcher
        var now = 0L
        var queries = 0
        val observer = AccessibilityForegroundPresenceObserver(
            gamePackageName = { game },
            foregroundPackage = { cached },
            queryLiveForeground = { queries++; live },
            monotonicMillis = { now },
        )
        assertTrue(observer.isGameForeground())
        assertEquals(0, queries)
        cached = launcher
        assertEquals(GameClientForegroundObservation(false, game, launcher), observer.observeForeground())
        repeat(3) { assertFalse(observer.isGameForeground()) }
        assertEquals(1, queries)

        cached = null
        live = game
        now = 999
        assertFalse(observer.isGameForeground())
        now = 1_000
        assertEquals(GameClientForegroundObservation(true, game, game), observer.observeForeground())
        assertEquals(2, queries)
    }

    @Test fun `concurrent foreground observers share one live refresh`() = runTest {
        val game = "com.bilibili.priconne"
        val release = CompletableDeferred<Unit>()
        var cached: String? = null
        var queries = 0
        val observer = AccessibilityForegroundPresenceObserver(
            gamePackageName = { game },
            foregroundPackage = { cached },
            queryLiveForeground = {
                queries++
                release.await()
                game.also { cached = it }
            },
        )
        val first = async(start = CoroutineStart.UNDISPATCHED) { observer.isGameForeground() }
        val second = async(start = CoroutineStart.UNDISPATCHED) { observer.isGameForeground() }
        assertEquals(1, queries)
        release.complete(Unit)
        assertTrue(first.await())
        assertTrue(second.await())
        assertEquals(1, queries)
    }

    @Test fun `a round that never sees the client has no session to invalidate`() {
        // 2026-09-19 bundle 192858: a batch round began while the game was still opening. Every
        // frame was the portrait launcher, so the observation handler never read a page and the
        // peek stayed on its initial UNKNOWN. UNKNOWN otherwise means a labyrinth page that failed
        // to classify, so the reset tried to invalidate a session that was not there and failed
        // the whole batch with CLIENT_INVALIDATION_FAILED.
        assertTrue(
            gameSessionResetSkipsTermination(LabyrinthEntryPageState.UNKNOWN, clientObserved = false),
        )
        assertTrue(
            gameSessionResetSkipsTermination(LabyrinthEntryPageState.NODE_SELECTION, clientObserved = false),
        )
    }

    @Test fun `an unclassified page on a visible client still gets invalidated`() {
        assertFalse(
            gameSessionResetSkipsTermination(LabyrinthEntryPageState.UNKNOWN, clientObserved = true),
        )
        assertFalse(
            gameSessionResetSkipsTermination(LabyrinthEntryPageState.NODE_SELECTION, clientObserved = true),
        )
    }

    @Test fun `pre-labyrinth pages keep skipping as before`() {
        listOf(
            LabyrinthEntryPageState.TITLE_WAITING_TAP,
            LabyrinthEntryPageState.PRE_HOME_DATA_LOADING,
            LabyrinthEntryPageState.HOME_ANNOUNCEMENT,
            LabyrinthEntryPageState.HOME,
            LabyrinthEntryPageState.ADVENTURE,
        ).forEach { page ->
            assertTrue("$page", gameSessionResetSkipsTermination(page, clientObserved = true))
            assertTrue("$page", gameSessionResetSkipsTermination(page))
        }
    }
}

package com.landosol.toolbox.desktop.app.adapters.score

import com.landosol.toolbox.automation.AutomationBackendResult
import com.landosol.toolbox.automation.AutomationSessionManager
import com.landosol.toolbox.automation.SessionBoundActionExecutor
import com.landosol.toolbox.desktop.app.UserLog
import com.landosol.toolbox.desktop.app.adapters.storage.DesktopRunRecord
import com.landosol.toolbox.desktop.app.adapters.storage.RunHistoryStore
import com.landosol.toolbox.desktop.app.handleSidecarSettledScore
import com.landosol.toolbox.labyrinth.LabyrinthAlphaRupeeLedger
import com.landosol.toolbox.labyrinth.LabyrinthEntryRecognitionSession
import com.landosol.toolbox.labyrinth.LabyrinthEntryRecognitionSessionState
import com.landosol.toolbox.labyrinth.LabyrinthEntryRecognitionStartResult
import com.landosol.toolbox.labyrinth.LabyrinthRouteJson
import com.landosol.toolbox.labyrinth.LabyrinthScoreTargetStatus
import com.landosol.toolbox.labyrinth.LedgerKind
import com.landosol.toolbox.vision.NativeBitmap
import com.landosol.toolbox.desktop.ocr.OcrEngine
import com.landosol.toolbox.desktop.ocr.OcrEngineStatus
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO

class RunScoreSidecarTest {
    private fun fixture(name: String): NativeBitmap {
        val image = ImageIO.read(File("../core/src/test/resources/labyrinth/$name"))
        return NativeBitmap.create(image.getRGB(0, 0, image.width, image.height, null, 0, image.width), image.width, image.height)
    }

    private fun capture(sidecar: RunScoreSidecar, id: String, bitmap: NativeBitmap, time: Long = 1) {
        sidecar.observe(id, LabyrinthEntryPageState.RUN_CLEAR_RESULT, bitmap, time)
        sidecar.observe(id, LabyrinthEntryPageState.RUN_CLEAR_RESULT, bitmap, time + 1)
        sidecar.observe(id, LabyrinthEntryPageState.UNKNOWN, bitmap, time + 2)
    }

    @Test fun recordedDetailsAreReadAfterSourceIsRecycledAndSummaryIsRejected() = runBlocking {
        val values = mutableListOf<Pair<String, Long>>()
        val notices = mutableListOf<String>()
        val sidecar = RunScoreSidecar({ id, score -> values += id to score }, notices::add)
        val details = fixture("run-clear-20260917/t0.5.jpg")
        val summary = fixture("run-result-next-button-20260920.jpg")
        try {
            capture(sidecar, "run:details", details)
            details.recycle()
            capture(sidecar, "run:summary", summary)
            summary.recycle()
        } finally { sidecar.closeAndJoin() }
        assertEquals(notices.toString(), listOf("run:details" to 46_000L), values)
    }

    @Test fun slowOcrDoesNotHoldFramesAndLateResultKeepsItsOriginalRun() = runBlocking {
        val requested = CountDownLatch(1)
        val delayed = CompletableFuture<(String?) -> Unit>()
        val result = CompletableFuture<Pair<String, Long>>()
        val engine = object : FakeEngine() {
            var first = true
            override fun submit(width: Int, height: Int, pixels: IntArray, onResult: (String?) -> Unit) {
                if (first) { first = false; delayed.complete(onResult); requested.countDown() }
                else super.submit(width, height, pixels, onResult)
            }
        }
        val sidecar = RunScoreSidecar({ id, score -> result.complete(id to score) }, {}, { engine })
        val bitmap = NativeBitmap.create(1920, 1080)
        try {
            capture(sidecar, "run:old", bitmap)
            assertTrue(requested.await(3, TimeUnit.SECONDS))
            sidecar.observe("run:new", LabyrinthEntryPageState.UNKNOWN, bitmap, 4)
            bitmap.recycle()
            assertFalse(result.isDone)
            delayed.get().invoke("分数明细")
            assertEquals("run:old" to 46_000L, result.get(3, TimeUnit.SECONDS))
        } finally { sidecar.closeAndJoin() }
    }

    @Test fun changingTotalsDuplicateFramesAndSaveFailureNeverProduceAFalseScore() = runBlocking {
        var totalReads = 0
        val notices = mutableListOf<String>()
        val saved = mutableListOf<String>()
        val engine = object : FakeEngine() {
            override fun submit(width: Int, height: Int, pixels: IntArray, onResult: (String?) -> Unit) {
                if (width == 460) onResult(if (++totalReads == 1) "46,000" else if (totalReads == 2) "38,000" else "46,000")
                else onResult("分数明细")
            }
        }
        val sidecar = RunScoreSidecar({ id, _ -> if (id == "broken") error("storage unavailable") else saved += id }, notices::add, { engine })
        val bitmap = NativeBitmap.create(1920, 1080)
        try {
            capture(sidecar, "counting", bitmap)
            sidecar.observe("duplicate", LabyrinthEntryPageState.RUN_CLEAR_RESULT, bitmap, 1)
            sidecar.observe("duplicate", LabyrinthEntryPageState.RUN_CLEAR_RESULT, bitmap, 1)
            sidecar.observe("duplicate", LabyrinthEntryPageState.UNKNOWN, bitmap, 2)
            capture(sidecar, "broken", bitmap)
            capture(sidecar, "next", bitmap)
        } finally { bitmap.recycle(); sidecar.closeAndJoin() }
        assertEquals(listOf("next"), saved)
        assertEquals(1, notices.size)
    }

    @Test fun idleReleasesOnlyBetweenCandidatesAndTheNextScoreReopensTheModel() = runBlocking {
        val firstRead = CompletableDeferred<(String?) -> Unit>()
        val firstClose = CompletableDeferred<Unit>()
        val opened = AtomicInteger()
        val closed = AtomicInteger()
        val delayFirst = AtomicBoolean(true)
        val saved = mutableListOf<Pair<String, Long>>()
        val sidecar = RunScoreSidecar({ id, value -> saved += id to value }, {}, engineFactory = {
            val instance = opened.incrementAndGet()
            object : FakeEngine() {
                override fun submit(width: Int, height: Int, pixels: IntArray, onResult: (String?) -> Unit) {
                    if (delayFirst.getAndSet(false)) firstRead.complete(onResult)
                    else super.submit(width, height, pixels, onResult)
                }
                override fun close() {
                    closed.incrementAndGet()
                    if (instance == 1) firstClose.complete(Unit)
                }
            }
        }, modelIdleMillis = 50)
        val image = NativeBitmap.create(1920, 1080)
        try {
            capture(sidecar, "first", image)
            val resume = withTimeout(3_000) { firstRead.await() }
            capture(sidecar, "queued", image)
            delay(150)
            assertEquals(0, closed.get())
            resume("分数明细")
            withTimeout(3_000) { firstClose.await() }
            assertEquals(1, opened.get())
            capture(sidecar, "reopened", image)
        } finally {
            sidecar.closeAndJoin()
            image.recycle()
        }
        assertEquals(listOf("first", "queued", "reopened").map { it to 46_000L }, saved)
        assertEquals(2, opened.get())
        assertEquals(opened.get(), closed.get())
    }

    @Test fun timedOutNativeReadKeepsItsEngineUntilTheLateCallbackReturns() = runBlocking {
        val callback = CompletableDeferred<(String?) -> Unit>()
        val nextScore = CompletableDeferred<Long>()
        val released = CompletableDeferred<Unit>()
        val opened = AtomicInteger()
        val holdFirst = AtomicBoolean(true)
        val saved = mutableListOf<String>()
        val sidecar = RunScoreSidecar({ id, score ->
            saved += id
            if (id == "next") nextScore.complete(score)
        }, {}, engineFactory = {
            opened.incrementAndGet()
            object : FakeEngine() {
                override fun submit(width: Int, height: Int, pixels: IntArray, onResult: (String?) -> Unit) {
                    if (holdFirst.getAndSet(false)) callback.complete(onResult)
                    else super.submit(width, height, pixels, onResult)
                }
                override fun close() { released.complete(Unit) }
            }
        }, modelIdleMillis = 40, readTimeoutMillis = 60)
        val image = NativeBitmap.create(1920, 1080)
        try {
            capture(sidecar, "timed-out", image)
            val late = withTimeout(3_000) { callback.await() }
            capture(sidecar, "next", image)
            assertEquals(46_000L, withTimeout(3_000) { nextScore.await() })
            delay(120)
            assertFalse(released.isCompleted)
            assertEquals(1, opened.get())
            late("分数明细")
            late("分数明细")
            withTimeout(3_000) { released.await() }
        } finally {
            sidecar.closeAndJoin()
            image.recycle()
        }
        assertEquals(listOf("next"), saved)
    }

    @Test fun parserAcceptsOnlyPositiveWholeTotalsAndDetailsTitle() {
        assertEquals(46_000L, parseSidecarScore(" 46，000 "))
        assertEquals(46_000L, parseSidecarScore("46000"))
        listOf(null, "", "0", "-1", "46,00", "46.000", "46000 4600", "分数46000").forEach { assertNull(it, parseSidecarScore(it)) }
        assertTrue(isScoreDetailsTitle(" 分数 明细\n"))
        assertFalse(isScoreDetailsTitle("加入的角色"))
        assertFalse(isScoreDetailsTitle("RESULT"))
    }

    @Test fun minFrameSpanRejectsShortCountUpPlateauAndAcceptsSpacedFrames() = runBlocking {
        val saved = mutableListOf<Pair<String, Long>>()
        val sidecar = RunScoreSidecar(
            save = { id, value -> saved += id to value },
            notice = {},
            engineFactory = { FakeEngine() },
            minFrameSpanMillis = 250L,
        )
        val image = NativeBitmap.create(1920, 1080)
        try {
            // Only 100 ms apart -> rejected to avoid committing a count-up plateau.
            sidecar.observe("short-span", LabyrinthEntryPageState.RUN_CLEAR_RESULT, image, 1_000L)
            sidecar.observe("short-span", LabyrinthEntryPageState.RUN_CLEAR_RESULT, image, 1_100L)
            sidecar.observe("short-span", LabyrinthEntryPageState.UNKNOWN, image, 1_200L)

            // >= 250 ms span across 100 ms frames -> accepted.
            sidecar.observe("valid-span", LabyrinthEntryPageState.RUN_CLEAR_RESULT, image, 2_000L)
            sidecar.observe("valid-span", LabyrinthEntryPageState.RUN_CLEAR_RESULT, image, 2_100L)
            sidecar.observe("valid-span", LabyrinthEntryPageState.RUN_CLEAR_RESULT, image, 2_200L)
            sidecar.observe("valid-span", LabyrinthEntryPageState.RUN_CLEAR_RESULT, image, 2_300L)
            sidecar.observe("valid-span", LabyrinthEntryPageState.UNKNOWN, image, 2_400L)
        } finally {
            sidecar.closeAndJoin()
            image.recycle()
        }
        assertEquals(listOf("valid-span" to 46_000L), saved)
    }

    @Test fun highFps30And120FpsCaptureAcrossMinFrameSpanReliablySealsScore() = runBlocking {
        val saved = mutableListOf<Pair<String, Long>>()
        val engine = object : FakeEngine() {
            override fun submit(width: Int, height: Int, pixels: IntArray, onResult: (String?) -> Unit) {
                if (width == 165) {
                    onResult("分数明细")
                } else {
                    // Encode score in first pixel so early count-up frames differ from settled frames.
                    val encoded = pixels[0] and 0xFFFFFF
                    onResult(encoded.toString())
                }
            }
        }
        val sidecar = RunScoreSidecar(
            save = { id, value -> saved += id to value },
            notice = {},
            engineFactory = { engine },
            minFrameSpanMillis = 250L,
        )
        fun bitmapWithScore(score: Int): NativeBitmap {
            val pixels = IntArray(1920 * 1080) { 0xff000000.toInt() or score }
            return NativeBitmap.create(pixels, 1920, 1080)
        }
        val settledBitmap = bitmapWithScore(48_200)
        val countingBitmap = bitmapWithScore(12_000)
        try {
            // 30fps (33 ms/frame) for 12 frames = 363 ms (>6 frames, >=250 ms) -> MUST capture!
            for (i in 0 until 12) {
                sidecar.observe("run-30fps-short", LabyrinthEntryPageState.RUN_CLEAR_RESULT, settledBitmap, 1_000L + i * 33L)
            }
            sidecar.observe("run-30fps-short", LabyrinthEntryPageState.UNKNOWN, settledBitmap, 1_500L)

            // 30fps for 45 frames (~1.5s): first 10 frames counting up, next 35 frames settled -> slides past count-up & seals!
            for (i in 0 until 45) {
                val bmp = if (i < 10) countingBitmap else settledBitmap
                sidecar.observe("run-30fps-long", LabyrinthEntryPageState.RUN_CLEAR_RESULT, bmp, 5_000L + i * 33L)
            }
            sidecar.observe("run-30fps-long", LabyrinthEntryPageState.UNKNOWN, settledBitmap, 7_000L)

            // 120fps (8 ms/frame) for 45 frames = 352 ms (>30 frames, >=250 ms) -> anchor thinning retains >=250 ms span!
            for (i in 0 until 45) {
                sidecar.observe("run-120fps", LabyrinthEntryPageState.RUN_CLEAR_RESULT, settledBitmap, 10_000L + i * 8L)
            }
            sidecar.observe("run-120fps", LabyrinthEntryPageState.UNKNOWN, settledBitmap, 11_000L)

            // 30fps for only 6 frames = 165 ms (< 250 ms) -> still rejected!
            for (i in 0 until 6) {
                sidecar.observe("run-30fps-too-short", LabyrinthEntryPageState.RUN_CLEAR_RESULT, settledBitmap, 20_000L + i * 33L)
            }
            sidecar.observe("run-30fps-too-short", LabyrinthEntryPageState.UNKNOWN, settledBitmap, 20_300L)
        } finally {
            sidecar.closeAndJoin()
            settledBitmap.recycle()
            countingBitmap.recycle()
        }
        assertEquals(
            listOf("run-30fps-short" to 48_200L, "run-30fps-long" to 48_200L, "run-120fps" to 48_200L),
            saved,
        )
    }

    @Test fun sidecarCallbackBackfillsSessionAndLedgerEvenWhenHistoryQueuesScore() = runBlocking {
        val dir = Files.createTempDirectory("sidecar-backfill-test")
        try {
            val runHistory = RunHistoryStore(dir, {})
            val log = UserLog()
            val manager = AutomationSessionManager()
            val session = LabyrinthEntryRecognitionSession(
                sessionManager = manager,
                actionExecutor = SessionBoundActionExecutor(manager) { AutomationBackendResult.Completed },
                actionsAvailable = { true },
                captureActive = { true },
                captureStop = {},
                processorFactory = { { error("offline") } },
                journalDirectoryProvider = { dir.toFile() },
            )
            fun field(name: String) = session.javaClass.getDeclaredField(name).apply { isAccessible = true }
            val route = LabyrinthRouteJson(7, 1, 5, 1, false, false, "", emptyList(), emptyList(), emptyList())
            try {
                assertTrue(session.startAutomation(runId = "queued-run") is LabyrinthEntryRecognitionStartResult.Started)
                field("validatedRoute").set(session, route)
                session.javaClass.declaredMethods.single { it.name.substringBefore('-') == "bindLedger" }
                    .apply { isAccessible = true }.invoke(session, route, false, false)
                @Suppress("UNCHECKED_CAST")
                val stateFlow = field("_state").get(session) as MutableStateFlow<LabyrinthEntryRecognitionSessionState>
                stateFlow.value = stateFlow.value.copy(
                    scoreTargetStatus = LabyrinthScoreTargetStatus(
                        targetScore = 0L,
                        confirmedPts = 41_000L,
                        expectedScore = 47_000L,
                        hardUpperBound = 51_000L,
                        probReachTarget = null,
                        willRetire = false,
                        usedModel = false,
                        reason = "刷分目标未开启",
                    ),
                )

                // History has NO row for "run:queued-run" yet -> runHistory.supplementScore returns false (queued).
                handleSidecarSettledScore("run:queued-run", 48_600L, runHistory, session, log)

                // Queued score is stored in runHistory AND session ledger END + live scoreTargetStatus are updated!
                assertEquals(48_600L, runHistory.scoreFor("run:queued-run"))
                val ledger = field("alphaRupeeLedger").get(session) as LabyrinthAlphaRupeeLedger
                assertEquals(48_600L, ledger.entries.single { it.kind == LedgerKind.END }.settledScore)
                assertEquals(48_600L, session.state.value.scoreTargetStatus?.settledScore)
                assertEquals(47_000L, session.state.value.scoreTargetStatus?.expectedScore)
                assertEquals(51_000L, session.state.value.scoreTargetStatus?.hardUpperBound)

                // Once the run row exists without a score, a late sidecar callback patches history + logs + live UI.
                runHistory.put(DesktopRunRecord("run:after-finish", 1_000L, "acc", "labyrinth", "1", singleRun = true))
                handleSidecarSettledScore("run:after-finish", 49_100L, runHistory, session, log)
                assertEquals(49_100L, runHistory.scoreFor("run:after-finish"))
            } finally {
                session.stop()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private open class FakeEngine : OcrEngine {
        override val status = MutableStateFlow<OcrEngineStatus>(OcrEngineStatus.Ready)
        override fun warmUp() {}
        override fun close() {}
        override fun submit(width: Int, height: Int, pixels: IntArray, onResult: (String?) -> Unit) {
            onResult(if (width == 165) "分数明细" else "46,000")
        }
    }
}

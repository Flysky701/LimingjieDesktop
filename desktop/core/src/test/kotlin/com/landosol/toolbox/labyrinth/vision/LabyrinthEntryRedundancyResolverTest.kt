package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.desktop.shared.OcrRecognizedBox
import com.landosol.toolbox.vision.NativeBitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class LabyrinthEntryRedundancyResolverTest {
    private fun solidBitmap(width: Int, height: Int, rgb: Int): NativeBitmap =
        NativeBitmap.fromOwnedPixels(IntArray(width * height) { (0xff shl 24) or (rgb and 0xffffff) }, width, height)

    private fun frameResult(state: LabyrinthEntryPageState, width: Int, height: Int) = LabyrinthEntryFrameResult(
        observation = LabyrinthEntryPageObservation(
            state = state,
            confidence = if (state == LabyrinthEntryPageState.UNKNOWN) 0.0 else 0.9,
            stateScores = emptyMap(),
            anchorScores = LabyrinthAnchorScores(emptyMap()),
        ),
        matchedFeatures = emptyList(),
        elapsedMillis = 1L,
        frameWidth = width,
        frameHeight = height,
    )

    @Test
    fun `disabled resolver submits no OCR and downscale maps boxes back to original 1080p pixels`() {
        val submits = AtomicInteger(0)
        val submittedSizes = mutableListOf<Pair<Int, Int>>()
        val now = AtomicLong(1_000L)
        var enabled = false
        val resolver = LabyrinthEntryRedundancyResolver(
            submitBoxesRead = { bmp, cb ->
                submits.incrementAndGet()
                submittedSizes += bmp.width to bmp.height
                // 1280x720 box representing (1060..1310, 710..780) at 1920x1080.
                cb(
                    listOf(
                        OcrRecognizedBox(573, 177, 707, 210, "数据下载", 0.96f),
                        OcrRecognizedBox(707, 473, 873, 520, "确认", 0.96f),
                    ),
                )
            },
            shouldInspect = { enabled },
            clock = now::get,
        )

        val bmp = solidBitmap(1920, 1080, 0x303030)
        try {
            val disabledResult = resolver.resolve(bmp, frameResult(LabyrinthEntryPageState.UNKNOWN, 1920, 1080), 1_000L)
            assertNull(disabledResult.entryRedundancy)
            assertEquals(0, submits.get())

            enabled = true
            // First resolve kicks off async OCR (returns null before completion in real async,
            // here callback completes synchronously inside submitBoxesRead, so next frame sees it).
            resolver.resolve(bmp, frameResult(LabyrinthEntryPageState.UNKNOWN, 1920, 1080), 1_000L)
            val resolved = resolver.resolve(bmp, frameResult(LabyrinthEntryPageState.UNKNOWN, 1920, 1080), 1_100L)
            assertEquals(1, submits.get())
            assertEquals(1280 to 720, submittedSizes.single())
            val obs = resolved.entryRedundancy
            assertNotNull(obs)
            assertEquals(LabyrinthEntryRedundancyKind.DOWNLOAD_PROMPT, obs?.kind)
            assertEquals("确认", obs?.targetText)
            assertEquals(1061, obs?.targetRect?.left)
            assertEquals(710, obs?.targetRect?.top)
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun `minor background jitter keeps cached button while major scene change invalidates it immediately`() {
        val submits = AtomicInteger(0)
        val now = AtomicLong(1_000L)
        var pendingCallback: ((List<OcrRecognizedBox>?) -> Unit)? = null
        val resolver = LabyrinthEntryRedundancyResolver(
            submitBoxesRead = { _, cb ->
                submits.incrementAndGet()
                pendingCallback = cb
            },
            shouldInspect = { true },
            clock = now::get,
            minIntervalMillis = 400L,
        )

        val base = solidBitmap(1280, 720, 0x404040)
        val slightJitter = solidBitmap(1280, 720, 0x444444) // MAD = 4 <= 10
        val newScene = solidBitmap(1280, 720, 0xC0C0C0) // MAD = 128 > 10
        try {
            val f0 = resolver.resolve(base, frameResult(LabyrinthEntryPageState.UNKNOWN, 1280, 720), 1_000L)
            assertNull(f0.entryRedundancy)
            assertEquals(1, submits.get())

            pendingCallback!!.invoke(
                listOf(
                    OcrRecognizedBox(560, 180, 720, 220, "公告", 0.95f),
                    OcrRecognizedBox(540, 600, 740, 650, "关闭", 0.95f),
                ),
            )
            pendingCallback = null

            now.set(1_200L)
            val jitterResult = resolver.resolve(slightJitter, frameResult(LabyrinthEntryPageState.UNKNOWN, 1280, 720), 1_200L)
            assertEquals(LabyrinthEntryRedundancyKind.SAFE_DIALOG_DISMISS, jitterResult.entryRedundancy?.kind)
            assertEquals(1, submits.get())

            now.set(1_500L)
            val changedResult = resolver.resolve(newScene, frameResult(LabyrinthEntryPageState.UNKNOWN, 1280, 720), 1_500L)
            assertNull("scene change must immediately discard stale clickable button", changedResult.entryRedundancy)
            assertEquals(2, submits.get())
        } finally {
            base.recycle()
            slightJitter.recycle()
            newScene.recycle()
        }
    }

    @Test
    fun `action generation bump triggers post-action OCR refresh on the same visual scene`() {
        val submits = AtomicInteger(0)
        val now = AtomicLong(1_000L)
        val actionGen = AtomicLong(0L)
        val resolver = LabyrinthEntryRedundancyResolver(
            submitBoxesRead = { _, cb ->
                val count = submits.incrementAndGet()
                cb(
                    listOf(
                        OcrRecognizedBox(560, 180, 720, 220, "数据下载", 0.95f),
                        OcrRecognizedBox(700, 480, 860, 520, if (count == 1) "无语音" else "确认", 0.95f),
                    ),
                )
            },
            shouldInspect = { true },
            entryActionGeneration = actionGen::get,
            clock = now::get,
            refreshSameSceneMillis = 10_000L,
            postActionRefreshDelayMillis = 450L,
        )

        val bmp = solidBitmap(1280, 720, 0x505050)
        try {
            resolver.resolve(bmp, frameResult(LabyrinthEntryPageState.UNKNOWN, 1280, 720), 1_000L)
            assertEquals(1, submits.get())
            assertEquals(false, bmp.isRecycled)

            // Planner clicks once -> actionGen increments at t=1100.
            actionGen.set(1L)
            now.set(1_100L)
            resolver.resolve(bmp, frameResult(LabyrinthEntryPageState.UNKNOWN, 1280, 720), 1_100L)
            assertEquals(1, submits.get())

            // Before 450ms post-action settle -> still 1.
            now.set(1_400L)
            resolver.resolve(bmp, frameResult(LabyrinthEntryPageState.UNKNOWN, 1280, 720), 1_400L)
            assertEquals(1, submits.get())

            // After 450ms post-action settle -> immediately refreshes OCR without waiting 10s!
            now.set(1_600L)
            resolver.resolve(bmp, frameResult(LabyrinthEntryPageState.UNKNOWN, 1280, 720), 1_600L)
            assertEquals(2, submits.get())
            val fresh = resolver.resolve(bmp, frameResult(LabyrinthEntryPageState.UNKNOWN, 1280, 720), 1_650L)
            assertEquals(2L, fresh.entryRedundancy?.evidenceId)
            assertEquals("确认", fresh.entryRedundancy?.targetText)
        } finally {
            bmp.recycle()
        }
    }
}

package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.automation.AutomationAction
import com.landosol.toolbox.labyrinth.LabyrinthEntryActionDecision
import com.landosol.toolbox.labyrinth.LabyrinthEntryActionPlanner
import com.landosol.toolbox.desktop.shared.OcrRecognizedBox
import com.landosol.toolbox.vision.NativeBitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class LabyrinthEntryRedundancyResolverTest {
    @Test fun birthdayNoticeYieldsOnlyProvisionalSeriesHoldToAnEntryEdgeTap() {
        val pixels = IntArray(1920 * 1080) { 0xff202020.toInt() }
        for ((x, y) in listOf(500 to 160, 1420 to 160, 520 to 880, 1395 to 880)) pixels[y * 1920 + x] = -1
        for (x in listOf(560, 1360)) pixels[75 * 1920 + x] = 0xff2277ff.toInt()
        val bitmap = NativeBitmap.fromOwnedPixels(pixels, 1920, 1080)
        try {
            val unknown = LabyrinthEntryPageState.UNKNOWN
            val original = frameResult(unknown, 1920, 1080)
            val held = LabyrinthRelicDetailResolver { _, done -> done(null) }.resolve(bitmap, original, 1000)
            assertTrue(labyrinthRelicDetailHoldsFrame(held, entering = true))
            fun read(text: String, extra: String = ""): LabyrinthEntryFrameResult {
                val frame = held.copy(eventOcrDiagnostics = LabyrinthEventOcrDiagnostics("NO_CATALOG_MATCH", rawText = text))
                val resolver = LabyrinthEntryRedundancyResolver(
                    submitBoxesRead = { _, done -> done(listOf(OcrRecognizedBox(400, 200, 820, 250, extra, 0.99f))) },
                    shouldInspect = { true })
                resolver.resolve(bitmap, frame, 2000)
                return resolver.resolve(bitmap, frame, 2100)
            }
            val notice = "新的生日剧情已解锁"
            val birthday = read(notice)
            assertFalse(labyrinthRelicDetailHoldsFrame(birthday, entering = true))
            assertTrue(labyrinthRelicDetailHoldsFrame(birthday))
            assertTrue(labyrinthRelicDetailHoldsFrame(birthday.copy(relicDetailObservation =
                LabyrinthRelicDetailObservation(true)), entering = true))
            assertTrue(labyrinthRelicDetailHoldsFrame(read("未知通知"), entering = true))
            for (unsafe in listOf("消耗300金币", "购买", "特别装备", "系列效果一览")) {
                assertTrue(labyrinthRelicDetailHoldsFrame(read(notice, unsafe), entering = true))
            }
            val planner = LabyrinthEntryActionPlanner()
            fun next(now: Long) = planner.decide(unknown, 1920, 1080, now, entryRedundancy = birthday.entryRedundancy)
            assertTrue(next(100) is LabyrinthEntryActionDecision.Wait)
            assertTrue(next(200) is LabyrinthEntryActionDecision.Wait)
            planner.decide(LabyrinthEntryPageState.HOME_ANNOUNCEMENT, 1920, 1080, 500)
            planner.decide(LabyrinthEntryPageState.HOME, 1920, 1080, 600)
            planner.decide(LabyrinthEntryPageState.HOME, 1920, 1080, 700)
            assertTrue(next(2100) is LabyrinthEntryActionDecision.Wait)
            val tap = (next(2300) as LabyrinthEntryActionDecision.Execute).action as AutomationAction.Tap
            assertEquals(36f, tap.point.x, 1f)
            assertEquals(540f, tap.point.y, 1f)
            assertTrue(next(4000) is LabyrinthEntryActionDecision.Wait)
        } finally { bitmap.recycle() }
    }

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
    fun `verification screens expose no OCR text or click target in observations or resolver logs`() {
        val bitmap = solidBitmap(640, 360, 0x303030)
        val frame = frameResult(LabyrinthEntryPageState.UNKNOWN, bitmap.width, bitmap.height)
        val phone = "13800138000"
        val code = "492817"
        try {
            for (prompt in listOf("输入密码", "重新输入密码", "密码登录", "短信验证", "手机验证",
                "滑动验证", "滑块验证", "拖动滑块", "安全验证", "输入验证码")) {
                val resolver = LabyrinthEntryRedundancyResolver(
                    submitBoxesRead = { _, callback -> callback(listOf(
                        OcrRecognizedBox(200, 50, 440, 80, "实名认证 $prompt", 0.95f),
                        OcrRecognizedBox(200, 100, 440, 130, phone, 0.95f),
                        OcrRecognizedBox(200, 150, 440, 180, code, 0.95f),
                        OcrRecognizedBox(260, 230, 380, 260, "确认", 0.95f),
                    )) },
                    shouldInspect = { true },
                    clock = { 1_000L },
                )
                resolver.resolve(bitmap, frame, 1_000L)
                val observation = requireNotNull(resolver.resolve(bitmap, frame, 1_100L).entryRedundancy)
                assertEquals(prompt, LabyrinthEntryRedundancyObservation(
                    kind = LabyrinthEntryRedundancyKind.MANUAL_VERIFICATION,
                    label = "检测到登录验证界面",
                    signature = "manual-verification",
                    capturedAtMillis = 1_000L,
                    evidenceId = 1L,
                ), observation)
            }
            val logs = AppLogger.snapshot().decodeToString().lineSequence().filter { "EntryRedundancy:" in it }
            assertTrue(logs.any { "kind=MANUAL_VERIFICATION" in it })
            assertFalse(logs.any { phone in it || code in it })
        } finally { bitmap.recycle() }
    }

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
                        OcrRecognizedBox(400, 260, 880, 290, "下载批次482615", 0.96f),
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
            assertTrue("下载批次482615" in requireNotNull(obs?.ocrSummary))
            val log = AppLogger.snapshot().decodeToString().lineSequence().last { "EntryRedundancy: kind=DOWNLOAD_PROMPT" in it }
            assertTrue("evidenceId=${obs.evidenceId}" in log)
            assertFalse("下载批次482615" in log)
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

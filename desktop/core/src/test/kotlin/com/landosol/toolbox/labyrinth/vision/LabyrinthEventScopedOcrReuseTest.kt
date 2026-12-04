package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.gamedata.EventChoiceResource
import com.landosol.toolbox.gamedata.EventResource
import com.landosol.toolbox.gamedata.LabyrinthEventOcrDocument
import com.landosol.toolbox.labyrinth.LabyrinthEventChoiceDecision
import com.landosol.toolbox.labyrinth.LabyrinthEventChoicePlanner
import com.landosol.toolbox.labyrinth.LabyrinthRoleDecisionContext
import com.landosol.toolbox.labyrinth.LabyrinthTeamOptimizer
import com.landosol.toolbox.labyrinth.LabyrinthTeamScorer
import com.landosol.toolbox.labyrinth.LabyrinthTeamScoringConfig
import com.landosol.toolbox.vision.NativeBitmap
import java.io.File
import kotlin.math.roundToInt
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LabyrinthEventScopedOcrReuseTest {
    private val crop = EntryPixelRect(150, 95, 1620, 750)
    private val requestKey = LabyrinthEventOcrCache.Key(TITLE_A, crop, TITLE_A)

    @Test
    fun `only requested targets accept zero through eight crop bits with the same request title`() {
        for (eventId in listOf("arena", "2316", "3316")) {
            for (distance in listOf(0, 1, 2, 3, 8)) {
                val lookup = lookupWithDistance(distance)
                assertEquals("HIT", lookup.diagnostics.status)
                assertEquals(distance, lookup.diagnostics.fingerprintDistance)
                assertTrue("event=$eventId distance=$distance", canReuse(lookup, eventId))
            }
        }
    }

    @Test
    fun `nine crop bits still exceed the existing cache policy`() {
        val lookup = lookupWithDistance(9)
        assertEquals("FINGERPRINT_CHANGED", lookup.diagnostics.status)
        assertNull(lookup.text)
        for (eventId in listOf("arena", "2316", "3316")) assertFalse(canReuse(lookup, eventId))
    }

    @Test
    fun `new stage title rejects previous text even when crop dHash is unchanged`() {
        val cache = populatedCache()
        // Both crops have dHash zero; only the independently stored title changed.
        val stageThreeKey = requestKey.copy(fingerprint = TITLE_B, titleFingerprint = TITLE_B)
        val oldText = cache.lookup(stageThreeKey, 200L)
        assertEquals("HIT", oldText.diagnostics.status)
        assertEquals(3, oldText.diagnostics.fingerprintDistance)
        assertEquals(TITLE_A, oldText.requestTitleFingerprint)
        assertFalse(canReuse(oldText, "2316", TITLE_B))

        val nextRequest = requireNotNull(cache.begin(stageThreeKey, 300L))
        assertTrue(cache.complete(nextRequest, "最后一发！", 400L))
        val newText = cache.lookup(stageThreeKey, 401L)
        assertEquals(TITLE_B, newText.requestTitleFingerprint)
        assertTrue(canReuse(newText, "3316", TITLE_B))
    }

    @Test
    fun `equal XOR fingerprints cannot hide a different source title`() {
        val cache = populatedCache()
        // A changed title and crop can cancel in XOR. Comparing only that hash is insufficient.
        val lookup = cache.lookup(requestKey.copy(titleFingerprint = TITLE_B), 200L)
        assertEquals("HIT", lookup.diagnostics.status)
        assertEquals(0, lookup.diagnostics.fingerprintDistance)
        assertEquals(TITLE_A, lookup.requestTitleFingerprint)
        assertFalse(canReuse(lookup, "2316", TITLE_B))
    }

    @Test
    fun `current lookup or consecutive current frames never replace the request source title`() {
        val cache = populatedCache()
        val currentKey = requestKey.copy(titleFingerprint = TITLE_B)
        repeat(2) { frame ->
            val lookup = cache.lookup(currentKey, 200L + frame)
            assertEquals(TITLE_A, lookup.requestTitleFingerprint)
            assertFalse(canReuse(lookup, "2316", TITLE_B))
        }
    }

    @Test
    fun `missing source or current title evidence cannot open target reuse`() {
        val noSourceTitle = lookupWithDistance(0, requestTitle = null)
        assertEquals("HIT", noSourceTitle.diagnostics.status)
        assertNull(noSourceTitle.requestTitleFingerprint)
        assertFalse(canReuse(noSourceTitle))
        assertFalse(canReuse(lookupWithDistance(0), currentTitle = null))
        assertFalse(canReuse(lookupWithDistance(0, requestTitle = null), currentTitle = null))
    }

    @Test
    fun `cooking and other custom titles tolerate at most two title bits and reject wider crop jitter`() {
        for (eventId in listOf("2315", "3315", "1108", "1111", "1112", "1101", "unrelated")) {
            for (distance in listOf(0, 1, 2)) {
                assertTrue("event=$eventId distance=$distance", canReuse(lookupWithDistance(distance), eventId))
            }
            for (distance in listOf(3, 8)) {
                assertFalse("event=$eventId distance=$distance", canReuse(lookupWithDistance(distance), eventId))
            }
        }
    }

    @Test
    fun `source title metadata does not add a new gate to non target events`() {
        val lookup = populatedCache().lookup(requestKey.copy(titleFingerprint = TITLE_B), 200L)
        assertEquals("HIT", lookup.diagnostics.status)
        assertTrue(canReuse(lookup, "2315", TITLE_B))
        assertTrue(canReuse(lookup, "3315", TITLE_B))
    }

    @Test
    fun `single choice cooking and generic OCR keep their original cache tolerance`() {
        val cache = LabyrinthEventOcrCache()
        val genericKey = LabyrinthEventOcrCache.Key(0L, crop)
        assertTrue(cache.complete(requireNotNull(cache.begin(genericKey, 0L)), "料理第一段", 100L))
        val lookup = cache.lookup(genericKey.copy(fingerprint = 255L), 200L)
        assertEquals("HIT", lookup.diagnostics.status)
        assertTrue(canReuseLabyrinthEventOcrText(lookup, false, null, null))
        assertTrue(canReuseLabyrinthEventOcrText(lookup, false, null, match("1315")))
    }

    @Test
    fun `untrusted missing and ambiguous title matches cannot enable wide animated reuse`() {
        val wideLookup = lookupWithDistance(3)
        assertFalse(canReuseLabyrinthEventOcrText(wideLookup, true, TITLE_A, match("2316", trusted = false)))
        assertFalse(canReuseLabyrinthEventOcrText(wideLookup, true, TITLE_A, null))
        assertFalse(canReuseLabyrinthEventOcrText(wideLookup, true, TITLE_A, match("2316").copy(event = null)))

        // Within <=2 title-signature noise bits on the same title, non-custom title probes can reuse
        // cached text so titleOnly reaches TITLE_FALLBACK instead of trapping in TITLE_WAITING_OCR.
        val titleJitter = lookupWithDistance(2, currentTitle = TITLE_A xor 0x3L)
        assertTrue(canReuseLabyrinthEventOcrText(titleJitter, true, TITLE_A xor 0x3L, match("2316").copy(event = null)))
        assertTrue(canReuseLabyrinthEventOcrText(titleJitter, true, TITLE_A xor 0x3L, match("2316")))
    }

    @Test
    fun `expired and clock rollback results never become reusable text`() {
        val cache = populatedCache()
        val expired = cache.lookup(requestKey, 5_100L)
        assertEquals("EXPIRED", expired.diagnostics.status)
        assertNull(expired.text)
        assertFalse(canReuse(expired))
        val rollback = cache.lookup(requestKey, 99L)
        assertEquals("CLOCK_ROLLBACK", rollback.diagnostics.status)
        assertFalse(canReuse(rollback))
    }

    @Test
    fun `crop changes including title probe to full OCR retain cache invalidation`() {
        val changed = populatedCache().lookup(requestKey.copy(rect = crop.copy(left = 151)), 200L)
        assertEquals("CROP_CHANGED", changed.diagnostics.status)
        assertFalse(canReuse(changed))

        val cache = LabyrinthEventOcrCache()
        val titleCropKey = requestKey.copy(rect = EntryPixelRect(281, 72, 717, 86))
        cache.complete(requireNotNull(cache.begin(titleCropKey, 0L)), "再较量一次！", 100L)
        val fullCropKey = titleCropKey.copy(rect = EntryPixelRect(217, 72, 845, 489))
        val fallback = cache.lookup(fullCropKey, 200L)
        assertEquals("CROP_CHANGED", fallback.diagnostics.status)
        assertFalse(canReuse(fallback))
    }

    @Test
    fun `page clear and late callbacks cannot attach an old title to the new request`() {
        val cache = LabyrinthEventOcrCache()
        val oldRequest = requireNotNull(cache.begin(requestKey, 0L))
        cache.clear()
        val newKey = requestKey.copy(fingerprint = TITLE_B, titleFingerprint = TITLE_B)
        val newRequest = requireNotNull(cache.begin(newKey, 10L))
        assertFalse(cache.complete(oldRequest, "再较量一次！", 20L))
        val pending = cache.lookup(newKey, 21L)
        assertNull(pending.text)
        assertNull(pending.requestTitleFingerprint)
        assertEquals(newRequest, pending.diagnostics.pendingRequestId)
        assertTrue(cache.complete(newRequest, "最后一发！", 30L))
        val current = cache.lookup(newKey, 31L)
        assertEquals(TITLE_B, current.requestTitleFingerprint)
        assertTrue(canReuse(current, "3316", TITLE_B))
        cache.clear()
        assertNull(cache.lookup(newKey, 32L).requestTitleFingerprint)
    }

    @Test
    fun `timed out callbacks cannot replace the fresh request title`() {
        val cache = LabyrinthEventOcrCache()
        val oldRequest = requireNotNull(cache.begin(requestKey, 0L))
        val newKey = requestKey.copy(fingerprint = TITLE_B, titleFingerprint = TITLE_B)
        val newRequest = requireNotNull(cache.begin(newKey, 5_000L))
        assertFalse(cache.complete(oldRequest, "再较量一次！", 5_100L))
        assertTrue(cache.complete(newRequest, "最后一发！", 5_200L))
        val current = cache.lookup(newKey, 5_201L)
        assertEquals(TITLE_B, current.requestTitleFingerprint)
        assertTrue(canReuse(current, "3316", TITLE_B))
    }

    @Test
    fun `empty or failed OCR produces no reusable text or source title`() {
        for (text in listOf<String?>(null, "", "   ")) {
            val cache = LabyrinthEventOcrCache()
            cache.complete(requireNotNull(cache.begin(requestKey, 0L)), text, 100L)
            val lookup = cache.lookup(requestKey, 200L)
            assertNull(lookup.text)
            assertNull(lookup.requestTitleFingerprint)
            assertFalse(canReuse(lookup))
        }
    }

    @Test
    fun `a newer pending request cannot replace the title of the text still in cache`() {
        val cache = populatedCache()
        val newKey = requestKey.copy(fingerprint = TITLE_B, titleFingerprint = TITLE_B)
        val newRequest = requireNotNull(cache.begin(newKey, 300L))
        // The new request has started but not completed; cached text is still the old A request.
        val lookup = cache.lookup(newKey, 301L)
        assertEquals("再较量一次！", lookup.text)
        assertEquals(TITLE_A, lookup.requestTitleFingerprint)
        assertEquals(newRequest, lookup.diagnostics.pendingRequestId)
        assertFalse(canReuse(lookup, "3316", TITLE_B))
    }

    @Test
    fun `event stability requires independent OCR after similar crops and submission`() {
        val ocr = Json.decodeFromString<LabyrinthEventOcrDocument>(
            File("src/main/resources/assets/resource-packs/cn-bilibili/labyrinth-event-ocr.json").readText(),
        )
        val mapper = LabyrinthEventLayoutMapper(ocr.layouts)
        val width = 640
        val height = 360
        val pixels = IntArray(width * height) { -1 }
        fun paint(rect: EntryPixelRect, color: Int) {
            for (y in rect.top until rect.top + rect.height) {
                pixels.fill(color, y * width + rect.left, y * width + rect.left + rect.width)
            }
        }
        mapper.buttonRects(2, width, height).forEach { paint(it, 0xff63a6f7.toInt()) }
        val fullCrop = requireNotNull(mapper.ocrBounds(2, width, height))
        // Paint a high-contrast left-to-right gradient in the crop so shifting one sample column changes dHash.
        for (y in fullCrop.top + 80 until fullCrop.top + 120) {
            for (x in fullCrop.left until fullCrop.left + fullCrop.width) {
                val gray = ((x - fullCrop.left) * 255 / fullCrop.width.coerceAtLeast(1)).coerceIn(0, 255)
                pixels[y * width + x] = (0xff shl 24) or (gray shl 16) or (gray shl 8) or gray
            }
        }

        val event3315 = EventResource(
            id = "3315",
            name = "完美！不过食材还有很多哦！",
            choices = listOf(
                EventChoiceResource("33152", "这么多 根本吃不完吧！", 1, "随机职能的 选择印记×2"),
                EventChoiceResource("33151", "诶嘿嘿～ 再一下就好……", 2, "有50％的概率获得全体选择印记×２"),
            ),
        )
        val event1108 = EventResource(
            id = "1108",
            name = "在地下城迷路了！要走哪边？",
            choices = listOf(
                EventChoiceResource("11081", "难道不是左边吗？", 1, "阿尔法金币×1000"),
                EventChoiceResource("11082", "当然是右边啊！", 2, "50％概率获得★1迷宫遗物×1 50％概率获得随机职能的 随机印记×2"),
            ),
        )
        var holdPending = false
        var deferredDone: ((String?) -> Unit)? = null
        val fullText3315 = "完美！不过食材还有很多哦！\n" +
            "这么多 根本吃不完吧！随机职能的 选择印记×2\n" +
            "诶嘿嘿～ 再一下就好……有50％的概率获得全体选择印记×２"
        var now = 0L
        val resolver = LabyrinthEventChoiceResolver(
            elapsedMillis = { now },
            data = LabyrinthEventRecognitionData(listOf(event3315, event1108), ocr),
            submitTextRead = { _, done ->
                if (holdPending) {
                    deferredDone = done
                } else {
                    done(fullText3315)
                }
            },
            eventChoiceOverrides = mapOf("在地下城迷路了！要走哪边？" to "难道不是左边吗？"),
            eventCustomizationEnabled = true,
        )
        val unknownFrame = LabyrinthEntryFrameResult(
            LabyrinthEntryPageObservation(LabyrinthEntryPageState.UNKNOWN, 1.0, emptyMap(), LabyrinthAnchorScores(emptyMap())),
            emptyList(),
            0,
            frameWidth = width,
            frameHeight = height,
        )
        val eventPageFrame = LabyrinthEntryFrameResult(
            LabyrinthEntryPageObservation(
                LabyrinthEntryPageState.EVENT_CHOICE,
                1.0,
                mapOf(LabyrinthEntryPageState.EVENT_CHOICE to 1.0),
                LabyrinthAnchorScores(emptyMap()),
            ),
            emptyList(),
            0,
            frameWidth = width,
            frameHeight = height,
        )
        val bitmapA = NativeBitmap.create(pixels, width, height)
        val sampleY2 = fullCrop.top + ((2.0 * (fullCrop.height - 1)) / 7.0).toInt()
        val sampleX4 = fullCrop.left + ((4.0 * (fullCrop.width - 1)) / 8.0).toInt()
        val pixelsChangedOnce = pixels.copyOf().also { copy ->
            for (y in (sampleY2 - 4).coerceAtLeast(fullCrop.top)..(sampleY2 + 4).coerceAtMost(fullCrop.top + fullCrop.height - 1)) {
                copy.fill(
                    0xff000000.toInt(),
                    y * width + (sampleX4 - 4).coerceAtLeast(fullCrop.left),
                    y * width + (sampleX4 + 4).coerceAtMost(fullCrop.left + fullCrop.width),
                )
            }
        }
        val bitmapSmallJitter = NativeBitmap.create(pixelsChangedOnce, width, height)
        val title = requireNotNull(mapper.titleBounds(2, width, height))
        val cornerSparkle = NativeBitmap.create(pixels.copyOf().apply {
            // Outer top corner overlaps animated cavern/banner pixels outside the title text pill.
            this[(title.top + 2) * width + title.left + 4] = 0xff000000.toInt()
        }, width, height)
        val nextTitle = NativeBitmap.create(pixels.copyOf().apply {
            // Paints distinct dark title glyph blocks inside the inner title pill band.
            val bandTop = title.top + (title.height * 0.35).roundToInt()
            val bandBottom = title.top + (title.height * 0.72).roundToInt()
            for (glyph in 0 until 5) {
                val x0 = title.left + (title.width * (0.20 + glyph * 0.12)).roundToInt()
                val x1 = (x0 + (title.width * 0.06).roundToInt()).coerceAtMost(title.left + title.width - 1)
                for (y in bandTop until bandBottom) {
                    fill(0xff101010.toInt(), y * width + x0, y * width + x1)
                }
            }
        }, width, height)
        try {
            assertEquals("TITLE_WAITING_OCR", resolver.resolve(bitmapA, unknownFrame).eventOcrDiagnostics?.status)
            assertEquals("TITLE_FALLBACK", resolver.resolve(bitmapA, unknownFrame).eventOcrDiagnostics?.status)
            now += 1_500L
            assertEquals("WAITING_OCR", resolver.resolve(bitmapA, unknownFrame).eventOcrDiagnostics?.status)
            holdPending = true
            now += 1_500L
            val firstMatch = resolver.resolve(bitmapA, unknownFrame)
            assertEquals("CANDIDATE_MATCH", firstMatch.eventOcrDiagnostics?.status)
            assertEquals("3315", firstMatch.eventChoiceSelection?.event?.id)
            assertEquals(1, firstMatch.eventChoiceSelection?.stableFrames)
            assertEquals(1, resolver.resolve(bitmapA, eventPageFrame).eventChoiceSelection?.stableFrames)

            // Animated jitter within <=8-bit HIT cannot double-count the first OCR into trusted=true.
            val jitterBeforeSecond = resolver.resolve(bitmapSmallJitter, eventPageFrame)
            assertEquals("HIT", jitterBeforeSecond.eventOcrDiagnostics?.cache?.status)
            assertTrue(jitterBeforeSecond.eventOcrDiagnostics?.cache?.fingerprintDistance in 1..8)
            assertEquals(1, jitterBeforeSecond.eventChoiceSelection?.stableFrames)
            assertFalse(requireNotNull(jitterBeforeSecond.eventChoiceSelection).trusted)

            // Completing the second OCR confirms trusted=true even while the Chibi frame stays jittered.
            requireNotNull(deferredDone)(fullText3315)
            val confirmedOnJitter = resolver.resolve(bitmapSmallJitter, eventPageFrame)
            assertTrue(confirmedOnJitter.eventChoiceSelection?.trusted == true)
            assertEquals(2, confirmedOnJitter.eventChoiceSelection?.stableFrames)

            // A stray dark pixel in the translucent top corner must not wipe page stability.
            assertTrue(resolver.resolve(cornerSparkle, eventPageFrame).eventChoiceSelection?.trusted == true)

            now += 1_500L
            val switched = resolver.resolve(nextTitle, eventPageFrame)
            assertEquals("TITLE_WAITING_OCR", switched.eventOcrDiagnostics?.status)
            assertNull(switched.eventChoiceSelection)
            val oldRequest = requireNotNull(deferredDone)
            fun afterSubmit(capturedAt: Long = 101L) = resolver.resolve(
                bitmapA, eventPageFrame, submittedAt = 100L, capturedAt = capturedAt,
            )
            assertEquals("PRE_SUBMISSION_FRAME", afterSubmit(capturedAt = 100L).eventOcrDiagnostics?.status)
            oldRequest(fullText3315)
            holdPending = false
            now += 1_500L
            assertEquals("TITLE_WAITING_OCR", afterSubmit().eventOcrDiagnostics?.status)
            assertEquals("TITLE_FALLBACK", afterSubmit(102L).eventOcrDiagnostics?.status)
            now += 1_500L
            assertNull(afterSubmit(103L).eventChoiceSelection)
            holdPending = true
            now += 1_500L
            assertEquals(1, afterSubmit(104L).eventChoiceSelection?.stableFrames)
            val reused = requireNotNull(afterSubmit(105L).eventChoiceSelection)
            assertEquals(1, reused.stableFrames)
            assertFalse(reused.trusted)
            requireNotNull(deferredDone)(fullText3315)
            assertTrue(afterSubmit(106L).eventChoiceSelection?.trusted == true)

            val otherPage = eventPageFrame.copy(
                observation = eventPageFrame.observation.copy(state = LabyrinthEntryPageState.NODE_SELECTION),
            )
            resolver.resolve(bitmapA, otherPage, submittedAt = 100L, capturedAt = 107L)
            holdPending = false
            assertNull(afterSubmit(108L).eventChoiceSelection)
        } finally {
            bitmapA.recycle()
            bitmapSmallJitter.recycle()
            cornerSparkle.recycle()
            nextTitle.recycle()
        }
    }

    @Test
    fun `three choice animated event reaches trusted across chibi motion and anchor flips`() {
        val ocr = Json.decodeFromString<LabyrinthEventOcrDocument>(
            File("src/main/resources/assets/resource-packs/cn-bilibili/labyrinth-event-ocr.json").readText(),
        )
        val mapper = LabyrinthEventLayoutMapper(ocr.layouts)
        val width = 640
        val height = 360
        val basePixels = IntArray(width * height) { -1 }
        val buttons = mapper.buttonRects(3, width, height)
        for (rect in buttons) {
            for (y in rect.top until rect.top + rect.height) {
                basePixels.fill(0xff63a6f7.toInt(), y * width + rect.left, y * width + rect.left + rect.width)
            }
        }
        val title = requireNotNull(mapper.titleBounds(3, width, height))
        val bandTop = title.top + (title.height * 0.35).roundToInt()
        val bandBottom = title.top + (title.height * 0.72).roundToInt()
        for (glyph in 0 until 6) {
            val x0 = title.left + (title.width * (0.18 + glyph * 0.10)).roundToInt()
            val x1 = (x0 + (title.width * 0.05).roundToInt()).coerceAtMost(title.left + title.width - 1)
            for (y in bandTop until bandBottom) {
                basePixels.fill(0xff202020.toInt(), y * width + x0, y * width + x1)
            }
        }
        val fullCrop = requireNotNull(mapper.ocrBounds(3, width, height))
        fun animatedFrame(shiftCol: Int, sparkleCorner: Boolean = false): NativeBitmap {
            val copy = basePixels.copyOf()
            val sampleY = fullCrop.top + ((3.0 * (fullCrop.height - 1)) / 7.0).roundToInt()
            val sampleX = fullCrop.left + ((shiftCol.toDouble() * (fullCrop.width - 1)) / 8.0).roundToInt()
            for (y in (sampleY - 5).coerceAtLeast(fullCrop.top)..(sampleY + 5).coerceAtMost(fullCrop.top + fullCrop.height - 1)) {
                copy.fill(
                    0xff101010.toInt(),
                    y * width + (sampleX - 5).coerceAtLeast(fullCrop.left),
                    y * width + (sampleX + 5).coerceAtMost(fullCrop.left + fullCrop.width),
                )
            }
            if (sparkleCorner) {
                copy[(title.top + 1) * width + title.left + 3] = 0xff000000.toInt()
            }
            return NativeBitmap.create(copy, width, height)
        }
        val event1107 = EventResource(
            id = "1107",
            name = "发现了不可思议的石板！要怎么办？",
            choices = listOf(
                EventChoiceResource("11073", "摸一下 应该没关系吧？", 1, "有50％的概率获得阿尔法金币×1500 有50％的概率获得阿尔法金币×2000"),
                EventChoiceResource("11072", "噗吉 全力挥～击☆", 2, "有50％的概率获得随机职能的 选择印记×1 有50％的概率获得全体选择印记×1"),
                EventChoiceResource("11071", "靠近的时候可得小心点", 3, "有50％的概率获得★2迷宫遗物×1 有50％的概率获得★3迷宫遗物×1"),
            ),
        )
        val ocrText = "发现了不可思议的石板！要怎么办？\n" +
            "摸一下 应该没关系吧？ 50%概率获得阿尔法金币×1500 50%概率获得阿尔法金币×2000\n" +
            "噗吉 全力挥～击☆ 50%概率获得随机职能的选择印记×1 50%概率获得全体选择印记×1\n" +
            "靠近的时候可得小心点 50%概率获得★2迷宫遗物×1 50%概率获得★3迷宫遗物×1"
        val centerAnchorFrame = LabyrinthEntryFrameResult(
            LabyrinthEntryPageObservation(
                LabyrinthEntryPageState.EVENT_CHOICE,
                1.0,
                mapOf(LabyrinthEntryPageState.EVENT_CHOICE to 1.0),
                LabyrinthAnchorScores(emptyMap()),
            ),
            emptyList(),
            0,
            frameWidth = width,
            frameHeight = height,
            anchorMatches = mapOf(
                EntryAnchorId.EVENT_SINGLE_CHOICE_SELECT_BUTTON to EntryAnchorMatch(0.95, buttons[1]),
            ),
        )
        val sideAnchorFrame = centerAnchorFrame.copy(
            anchorMatches = mapOf(
                EntryAnchorId.EVENT_SINGLE_CHOICE_SELECT_BUTTON to EntryAnchorMatch(0.95, buttons[0]),
            ),
        )
        var now = 0L
        val pendingCallbacks = mutableListOf<(String?) -> Unit>()
        val resolver = LabyrinthEventChoiceResolver(
            data = LabyrinthEventRecognitionData(listOf(event1107), ocr),
            submitTextRead = { _, done -> pendingCallbacks += done },
            elapsedMillis = { now },
        )
        val frame1 = animatedFrame(shiftCol = 3)
        val frame2 = animatedFrame(shiftCol = 4, sparkleCorner = true)
        val frame3 = animatedFrame(shiftCol = 5)
        try {
            assertEquals("WAITING_OCR", resolver.resolve(frame1, centerAnchorFrame).eventOcrDiagnostics?.status)
            assertEquals(1, pendingCallbacks.size)
            now += 380L
            pendingCallbacks.removeAt(0)(ocrText)
            now += 60L
            val first = resolver.resolve(frame2, sideAnchorFrame)
            assertEquals("CANDIDATE_MATCH", first.eventOcrDiagnostics?.status)
            assertTrue(first.eventOcrDiagnostics?.cache?.fingerprintDistance in 1..8)
            assertEquals("1107", first.eventChoiceSelection?.event?.id)
            assertEquals(1, first.eventChoiceSelection?.stableFrames)
            assertFalse(requireNotNull(first.eventChoiceSelection).trusted)

            // Same OCR result cannot advance stability on subsequent frames before retry interval.
            now += 400L
            val repeated = resolver.resolve(frame3, centerAnchorFrame)
            assertEquals(1, repeated.eventChoiceSelection?.stableFrames)
            assertFalse(requireNotNull(repeated.eventChoiceSelection).trusted)

            // Second independent OCR completes while Chibi pixels move again -> trusted=true.
            now += 1_200L
            resolver.resolve(frame2, centerAnchorFrame)
            assertEquals(1, pendingCallbacks.size)
            now += 390L
            pendingCallbacks.removeAt(0)(ocrText)
            now += 60L
            val confirmed = resolver.resolve(frame3, sideAnchorFrame)
            assertEquals("TRUSTED_MATCH", confirmed.eventOcrDiagnostics?.status)
            assertEquals("1107", confirmed.eventChoiceSelection?.event?.id)
            assertEquals(2, confirmed.eventChoiceSelection?.stableFrames)
            assertTrue(requireNotNull(confirmed.eventChoiceSelection).trusted)
        } finally {
            frame1.recycle()
            frame2.recycle()
            frame3.recycle()
        }
    }

    @Test fun singleChoiceSurvivesAnimatedBackgroundAndObsoleteRequestsCannotFloodTheQueue() {
        val ocr = Json.decodeFromString<LabyrinthEventOcrDocument>(
            File("src/main/resources/assets/resource-packs/cn-bilibili/labyrinth-event-ocr.json").readText())
        val mapper = LabyrinthEventLayoutMapper(ocr.layouts)
        val width = 640
        val height = 360
        val pixels = IntArray(width * height) { -1 }
        val buttons = mapper.buttonRects(3, width, height)
        // Blue scenery in both side ROIs makes the measured layout three even on this single card.
        for (rect in buttons) for (y in rect.top until rect.top + rect.height)
            pixels.fill(0xff63a6f7.toInt(), y * width + rect.left, y * width + rect.left + rect.width)
        val crop = requireNotNull(mapper.ocrBounds(3, width, height))
        val still = NativeBitmap.create(pixels, width, height)
        val y = crop.top + ((crop.height - 1) * 4.0 / 7).roundToInt()
        val x = crop.left + ((crop.width - 1) * 4.0 / 8).roundToInt()
        for (dy in -1..1) pixels.fill(0xff000000.toInt(), (y + dy) * width + x - 1, (y + dy) * width + x + 2)
        val moving = NativeBitmap.create(pixels, width, height)
        val choice = EventChoiceResource("13141", "悠闲地 钓鱼吧", 1, "有50％的概率获得★1迷宫遗物×1 并进入下一个事件")
        val event = EventResource(id = "1314", name = "发现了钓鱼地点！", choices = listOf(choice))
        val text = event.name + choice.name + choice.description
        val frame = LabyrinthEntryFrameResult(LabyrinthEntryPageObservation(LabyrinthEntryPageState.EVENT_CHOICE,
            1.0, emptyMap(), LabyrinthAnchorScores(mapOf(EntryAnchorId.EVENT_SINGLE_CHOICE_TRIGGER_TITLE to 0.95))),
            emptyList(), 0, frameWidth = width, frameHeight = height, anchorMatches = mapOf(
                EntryAnchorId.EVENT_SINGLE_CHOICE_SELECT_BUTTON to EntryAnchorMatch(0.95, buttons[1])))
        var now = 0L
        val callbacks = mutableListOf<(String?) -> Unit>()
        val resolver = LabyrinthEventChoiceResolver(LabyrinthEventRecognitionData(listOf(event), ocr),
            submitTextRead = { _, done -> callbacks += done }, elapsedMillis = { now })
        try {
            resolver.resolve(still, frame)
            repeat(12) { i ->
                now += 140
                resolver.resolve(moving, frame, sceneEpoch = i + 1L)
            }
            assertEquals(1, callbacks.size)
            callbacks.single()(text) // obsolete scene
            val empty = resolver.resolve(still, frame, sceneEpoch = 12L)
            assertNull(empty.eventChoiceSelection)
            callbacks.last()(null) // queue rejection
            repeat(10) { now += 100; resolver.resolve(moving, frame, sceneEpoch = 12L) }
            assertEquals(2, callbacks.size)
            now += 500
            resolver.resolve(still, frame, sceneEpoch = 12L)
            callbacks.last()(text)
            val first = resolver.resolve(moving, frame, sceneEpoch = 12L)
            assertEquals(3, first.eventOcrDiagnostics?.completeLayoutCount)
            assertEquals(1, first.eventOcrDiagnostics?.cache?.fingerprintDistance)
            assertEquals(first.eventOcrDiagnostics.toString(), 1, first.eventChoiceSelection?.stableFrames)
            assertFalse(requireNotNull(first.eventChoiceSelection).trusted)
            now += 1_500
            resolver.resolve(moving, frame, sceneEpoch = 12L)
            callbacks.last()(text)
            val confirmed = requireNotNull(resolver.resolve(still, frame, sceneEpoch = 12L).eventChoiceSelection)
            assertTrue(confirmed.trusted)
            val planner = LabyrinthEventChoicePlanner(emptyMap(), LabyrinthTeamOptimizer(LabyrinthTeamScorer(
                LabyrinthTeamScoringConfig(attributeDamageBonus = mapOf(1 to 0.0, 2 to 0.08, 3 to 0.16, 4 to 0.25, 5 to 0.75)))))
            val select = planner.decide(confirmed, emptySet(), LabyrinthRoleDecisionContext(defenseMarkStacks = 0),
                emptyMap()) as LabyrinthEventChoiceDecision.Select
            assertTrue(select.actionSafe)
            assertEquals("13141", select.choiceId)
            assertEquals(buttons[1], select.buttonRect)
            assertEquals(4, callbacks.size)
            // This template also matches side buttons. Moving it off center invalidates
            // the single-choice exception even with the same title and only one changed bit.
            val sideButton = frame.copy(anchorMatches = mapOf(
                EntryAnchorId.EVENT_SINGLE_CHOICE_SELECT_BUTTON to EntryAnchorMatch(0.95, buttons.first())))
            assertNull(resolver.resolve(still, sideButton, sceneEpoch = 12L).eventChoiceSelection)
            assertNull(resolver.resolve(still, frame, sceneEpoch = 13L).eventChoiceSelection)
        } finally {
            still.recycle()
            moving.recycle()
        }
    }

    @Test
    fun `single choice layout one without center anchor cannot reuse jittered OCR`() {
        val ocr = Json.decodeFromString<LabyrinthEventOcrDocument>(
            File("src/main/resources/assets/resource-packs/cn-bilibili/labyrinth-event-ocr.json").readText(),
        )
        val mapper = LabyrinthEventLayoutMapper(ocr.layouts)
        val width = 640
        val height = 360
        val pixels = IntArray(width * height) { -1 }
        val centerButton = mapper.buttonRects(1, width, height).single()
        // Paint the inner button body (matching real button proportions) so it stays uniquely layout 1
        // without bleeding into the adjacent two-choice button ROIs.
        val insetX = (centerButton.width * 0.22).roundToInt()
        for (y in centerButton.top until centerButton.top + centerButton.height) {
            pixels.fill(
                0xff63a6f7.toInt(),
                y * width + centerButton.left + insetX,
                y * width + centerButton.left + centerButton.width - insetX,
            )
        }
        val still = NativeBitmap.create(pixels, width, height)
        var moving: NativeBitmap? = null
        val choice = EventChoiceResource("13141", "悠闲地 钓鱼吧", 1, "有50％的概率获得★1迷宫遗物×1 并进入下一个事件")
        val event = EventResource(id = "1314", name = "发现了钓鱼地点！", choices = listOf(choice))
        val text = event.name + choice.name + choice.description
        // Layout 1 with NO single-choice center anchor evidence (e.g. UNKNOWN frame or missing anchor).
        val unanchoredFrame = LabyrinthEntryFrameResult(
            LabyrinthEntryPageObservation(LabyrinthEntryPageState.EVENT_CHOICE, 1.0, emptyMap(), LabyrinthAnchorScores(emptyMap())),
            emptyList(),
            0,
            frameWidth = width,
            frameHeight = height,
        )
        var now = 0L
        val callbacks = mutableListOf<(String?) -> Unit>()
        val resolver = LabyrinthEventChoiceResolver(
            LabyrinthEventRecognitionData(listOf(event), ocr),
            submitTextRead = { _, done -> callbacks += done },
            elapsedMillis = { now },
        )
        try {
            val firstDiag = requireNotNull(resolver.resolve(still, unanchoredFrame).eventOcrDiagnostics)
            assertEquals("WAITING_OCR", firstDiag.status)
            assertEquals(1, firstDiag.completeLayoutCount)
            assertEquals(1, callbacks.size)
            val crop = requireNotNull(firstDiag.cropRect)
            val y = crop.top + ((crop.height - 1) * 4.0 / 7).roundToInt()
            val x = crop.left + ((crop.width - 1) * 4.0 / 8).roundToInt()
            val movingPixels = pixels.copyOf().apply {
                for (dy in -1..1) fill(0xff000000.toInt(), (y + dy) * width + x - 1, (y + dy) * width + x + 2)
            }
            moving = NativeBitmap.create(movingPixels, width, height)
            now += 350L
            callbacks.removeAt(0)(text)
            now += 50L
            val jittered = resolver.resolve(moving, unanchoredFrame)
            assertEquals(1, jittered.eventOcrDiagnostics?.completeLayoutCount)
            assertTrue(jittered.eventOcrDiagnostics?.cache?.fingerprintDistance in 1..8)
            assertEquals("WAITING_OCR", jittered.eventOcrDiagnostics?.status)
            assertEquals("SINGLE_CHOICE_ANCHOR_REQUIRED", jittered.eventOcrDiagnostics?.reuseRejectReason)
            assertEquals("1314", jittered.eventOcrDiagnostics?.candidateEventId)
            assertNotNull(jittered.eventOcrDiagnostics?.rawText)
            assertNull(jittered.eventChoiceSelection)
        } finally {
            still.recycle()
            moving?.recycle()
        }
    }

    @Test
    fun `two choice event with blue scenery layout three succeeds on still and animated frames`() {
        val ocr = Json.decodeFromString<LabyrinthEventOcrDocument>(
            File("src/main/resources/assets/resource-packs/cn-bilibili/labyrinth-event-ocr.json").readText(),
        )
        val mapper = LabyrinthEventLayoutMapper(ocr.layouts)
        val width = 640
        val height = 360
        val pixels = IntArray(width * height) { -1 }
        // Paint BOTH 2-choice and 3-choice button slots blue so completeLayoutCount resolves to 3.
        (mapper.buttonRects(2, width, height) + mapper.buttonRects(3, width, height)).forEach { rect ->
            for (y in rect.top until rect.top + rect.height) {
                pixels.fill(0xff63a6f7.toInt(), y * width + rect.left, y * width + rect.left + rect.width)
            }
        }
        val still = NativeBitmap.create(pixels, width, height)
        val fullCrop = requireNotNull(mapper.ocrBounds(3, width, height))
        val sampleY = fullCrop.top + ((4.0 * (fullCrop.height - 1)) / 7.0).roundToInt()
        val sampleX = fullCrop.left + ((4.0 * (fullCrop.width - 1)) / 8.0).roundToInt()
        val movingPixels = pixels.copyOf().apply {
            for (dy in -1..1) fill(0xff000000.toInt(), (sampleY + dy) * width + sampleX - 1, (sampleY + dy) * width + sampleX + 2)
        }
        val moving = NativeBitmap.create(movingPixels, width, height)
        val event1108 = EventResource(
            id = "1108",
            name = "在地下城迷路了！要走哪边？",
            choices = listOf(
                EventChoiceResource("11082", "难道不是左边吗？", 1, "阿尔法金币×1000"),
                EventChoiceResource("11081", "当然是右边啊！", 2, "有50％的概率获得★1迷宫遗物×1 有50％的概率获得随机职能的 随机印记×2"),
            ),
        )
        val text = "在地下城迷路了！要走哪边？\n难道不是左边吗？阿尔法金币×1000\n当然是右边啊！有50％的概率获得★1迷宫遗物×1 有50％的概率获得随机职能的 随机印记×2"
        val frame = LabyrinthEntryFrameResult(
            LabyrinthEntryPageObservation(LabyrinthEntryPageState.EVENT_CHOICE, 1.0, emptyMap(), LabyrinthAnchorScores(emptyMap())),
            emptyList(),
            0,
            frameWidth = width,
            frameHeight = height,
        )
        var now = 0L
        val callbacks = mutableListOf<(String?) -> Unit>()
        val resolver = LabyrinthEventChoiceResolver(
            LabyrinthEventRecognitionData(listOf(event1108), ocr),
            submitTextRead = { _, done -> callbacks += done },
            elapsedMillis = { now },
        )
        try {
            assertEquals("WAITING_OCR", resolver.resolve(still, frame).eventOcrDiagnostics?.status)
            assertEquals(1, callbacks.size)
            now += 200L
            callbacks.removeAt(0)(text)
            now += 50L
            // Still frame (sameInput=true) succeeds despite completeLayoutCount == 3 for 2-choice event.
            val first = resolver.resolve(still, frame)
            assertEquals(3, first.eventOcrDiagnostics?.completeLayoutCount)
            assertEquals("CANDIDATE_MATCH", first.eventOcrDiagnostics?.status)
            assertNull(first.eventOcrDiagnostics?.reuseRejectReason)
            assertEquals("1108", first.eventChoiceSelection?.event?.id)

            // Animated frame also succeeds because 2-choice button evidence is supported.
            now += 1_500L
            resolver.resolve(moving, frame)
            assertEquals(1, callbacks.size)
            now += 200L
            callbacks.removeAt(0)(text)
            now += 50L
            val confirmed = resolver.resolve(still, frame)
            assertEquals("TRUSTED_MATCH", confirmed.eventOcrDiagnostics?.status)
            assertTrue(confirmed.eventChoiceSelection?.trusted == true)
        } finally {
            still.recycle()
            moving.recycle()
        }
    }

    @Test
    fun `incomplete layout on EVENT_CHOICE and title baseline drift reuse cached OCR instead of looping`() {
        val ocr = Json.decodeFromString<LabyrinthEventOcrDocument>(
            File("src/main/resources/assets/resource-packs/cn-bilibili/labyrinth-event-ocr.json").readText(),
        )
        val mapper = LabyrinthEventLayoutMapper(ocr.layouts)
        val width = 640
        val height = 360
        // Paint ONLY the left slot of 2-choice blue (not the center or right) so completeLayoutCount == null,
        // while hasAnyEventButtonEvidence == true.
        val pixels = IntArray(width * height) { -1 }
        val leftTwo = mapper.buttonRects(2, width, height).first()
        val insetX = (leftTwo.width * 0.2).roundToInt()
        for (y in leftTwo.top until leftTwo.top + leftTwo.height) {
            pixels.fill(0xff63a6f7.toInt(), y * width + leftTwo.left + insetX, y * width + leftTwo.left + leftTwo.width - insetX)
        }
        val title = requireNotNull(mapper.titleBounds(3, width, height))
        fun paintTitleCell(buf: IntArray, cellCol: Int) {
            val insetLeft = title.left + (title.width * 0.06).roundToInt()
            val insetRight = title.left + title.width - (title.width * 0.06).roundToInt()
            val insetTop = title.top + (title.height * 0.22).roundToInt()
            val insetBottom = title.top + title.height - (title.height * 0.12).roundToInt()
            val w = insetRight - insetLeft
            val h = insetBottom - insetTop
            val x0 = insetLeft + cellCol * w / 33
            val x1 = (insetLeft + (cellCol + 1) * w / 33).coerceAtLeast(x0 + 1).coerceAtMost(insetRight)
            val y0 = insetTop
            val y1 = (insetTop + h / 2).coerceAtLeast(y0 + 1)
            for (y in y0 until y1) buf.fill(0xff101010.toInt(), y * width + x0, y * width + x1)
        }
        // Baseline T0 has a blank title; T1 flips 2 bits (cols 4 & 8, dist=2 from T0),
        // T2 flips 2 other bits (cols 14 & 18, dist=2 from T0, dist=4 from T1).
        val base = NativeBitmap.create(pixels, width, height)
        val t1Pixels = pixels.copyOf().also { paintTitleCell(it, 4); paintTitleCell(it, 8) }
        val t2Pixels = pixels.copyOf().also { paintTitleCell(it, 14); paintTitleCell(it, 18) }
        val t1 = NativeBitmap.create(t1Pixels, width, height)
        val t2 = NativeBitmap.create(t2Pixels, width, height)
        val event1108 = EventResource(
            id = "1108",
            name = "在地下城迷路了！要走哪边？",
            choices = listOf(
                EventChoiceResource("11082", "难道不是左边吗？", 1, "阿尔法金币×1000"),
                EventChoiceResource("11081", "当然是右边啊！", 2, "有50％的概率获得★1迷宫遗物×1 有50％的概率获得随机职能的 随机印记×2"),
            ),
        )
        val text = "在地下城迷路了！要走哪边？\n难道不是左边吗？阿尔法金币×1000\n当然是右边啊！有50％的概率获得★1迷宫遗物×1 有50％的概率获得随机职能的 随机印记×2"
        val frame = LabyrinthEntryFrameResult(
            LabyrinthEntryPageObservation(LabyrinthEntryPageState.EVENT_CHOICE, 1.0, emptyMap(), LabyrinthAnchorScores(emptyMap())),
            emptyList(),
            0,
            frameWidth = width,
            frameHeight = height,
        )
        var now = 0L
        val callbacks = mutableListOf<(String?) -> Unit>()
        val resolver = LabyrinthEventChoiceResolver(
            LabyrinthEventRecognitionData(listOf(event1108), ocr),
            submitTextRead = { _, done -> callbacks += done },
            elapsedMillis = { now },
        )
        try {
            // Establish page baseline T0.
            assertEquals("WAITING_OCR", resolver.resolve(base, frame).eventOcrDiagnostics?.status)
            assertNull(resolver.resolve(base, frame).eventOcrDiagnostics?.completeLayoutCount)
            assertEquals(1, callbacks.size)
            now += 100L
            callbacks.removeAt(0)(null) // discard initial read so T1 owns the cached OCR request
            now += 1_500L
            // Request OCR on T1 (2 bits from baseline T0).
            val t1Diag = requireNotNull(resolver.resolve(t1, frame).eventOcrDiagnostics)
            assertEquals(1, callbacks.size)
            now += 200L
            callbacks.removeAt(0)(text)
            now += 50L
            // Lookup on T2 (2 bits from T0, 4 bits from T1) must still match via page baseline.
            val matched = resolver.resolve(t2, frame)
            val t1Hash = java.lang.Long.parseUnsignedLong(requireNotNull(t1Diag.titleFingerprint), 16)
            val t2Hash = java.lang.Long.parseUnsignedLong(requireNotNull(matched.eventOcrDiagnostics?.titleFingerprint), 16)
            assertEquals(4, java.lang.Long.bitCount(t1Hash xor t2Hash))
            assertEquals("CANDIDATE_MATCH", matched.eventOcrDiagnostics?.status)
            assertNull(matched.eventOcrDiagnostics?.reuseRejectReason)
            assertEquals("1108", matched.eventChoiceSelection?.event?.id)
        } finally {
            base.recycle()
            t1.recycle()
            t2.recycle()
        }
    }

    @Test
    fun `titleOnly two choice event with one bit title jitter reaches fallback and custom match`() {
        val ocr = Json.decodeFromString<LabyrinthEventOcrDocument>(
            File("src/main/resources/assets/resource-packs/cn-bilibili/labyrinth-event-ocr.json").readText(),
        )
        val mapper = LabyrinthEventLayoutMapper(ocr.layouts)
        val width = 640
        val height = 360
        val pixels = IntArray(width * height) { -1 }
        mapper.buttonRects(2, width, height).forEach { rect ->
            val insetX = (rect.width * 0.15).roundToInt()
            for (y in rect.top until rect.top + rect.height) {
                pixels.fill(0xff63a6f7.toInt(), y * width + rect.left + insetX, y * width + rect.left + rect.width - insetX)
            }
        }
        val title = requireNotNull(mapper.titleBounds(2, width, height))
        val jitteredPixels = pixels.copyOf().also { buf ->
            val insetLeft = title.left + (title.width * 0.06).roundToInt()
            val insetRight = title.left + title.width - (title.width * 0.06).roundToInt()
            val insetTop = title.top + (title.height * 0.22).roundToInt()
            val insetBottom = title.top + title.height - (title.height * 0.12).roundToInt()
            val w = insetRight - insetLeft
            val h = insetBottom - insetTop
            val x0 = insetLeft + 5 * w / 33
            val x1 = (insetLeft + 6 * w / 33).coerceAtLeast(x0 + 1).coerceAtMost(insetRight)
            for (y in insetTop until (insetTop + h / 2).coerceAtLeast(insetTop + 1)) {
                buf.fill(0xff101010.toInt(), y * width + x0, y * width + x1)
            }
        }
        val still = NativeBitmap.create(pixels, width, height)
        val jittered = NativeBitmap.create(jitteredPixels, width, height)
        val event1108 = EventResource(
            id = "1108",
            name = "在地下城迷路了！要走哪边？",
            choices = listOf(
                EventChoiceResource("11082", "难道不是左边吗？", 1, "阿尔法金币×1000"),
                EventChoiceResource("11081", "当然是右边啊！", 2, "有50％的概率获得★1迷宫遗物×1"),
            ),
        )
        val event3315 = EventResource(
            id = "3315",
            name = "完美！不过食材还有很多哦！",
            choices = listOf(
                EventChoiceResource("33152", "这么多 根本吃不完吧！", 1, "随机职能的 选择印记×2"),
                EventChoiceResource("33151", "诶嘿嘿～ 再一下就好……", 2, "有50％的概率获得全体选择印记×２"),
            ),
        )
        val frame = LabyrinthEntryFrameResult(
            LabyrinthEntryPageObservation(LabyrinthEntryPageState.EVENT_CHOICE, 1.0, emptyMap(), LabyrinthAnchorScores(emptyMap())),
            emptyList(),
            0,
            frameWidth = width,
            frameHeight = height,
        )
        var now = 0L
        val callbacks = mutableListOf<(String?) -> Unit>()
        val resolver = LabyrinthEventChoiceResolver(
            LabyrinthEventRecognitionData(listOf(event1108, event3315), ocr),
            submitTextRead = { _, done -> callbacks += done },
            eventChoiceOverrides = mapOf("在地下城迷路了！要走哪边？" to "难道不是左边吗？"),
            eventCustomizationEnabled = true,
            elapsedMillis = { now },
        )
        try {
            // Non-custom 2-choice event (3315) with 1-bit title jitter must reach TITLE_FALLBACK instead of stalling.
            assertEquals("TITLE_WAITING_OCR", resolver.resolve(still, frame).eventOcrDiagnostics?.status)
            assertEquals(1, callbacks.size)
            now += 150L
            callbacks.removeAt(0)("完美！不过食材还有很多哦！")
            now += 50L
            val fallback = resolver.resolve(jittered, frame)
            assertEquals("TITLE_FALLBACK", fallback.eventOcrDiagnostics?.status)
            assertEquals(1, fallback.eventOcrDiagnostics?.cache?.fingerprintDistance)
            assertNull(fallback.eventOcrDiagnostics?.reuseRejectReason)

            // Custom 2-choice event (1108) with 1-bit title jitter reaches TITLE_CANDIDATE_MATCH.
            now += 1_500L
            assertEquals("TITLE_WAITING_OCR", resolver.resolve(still, frame, sceneEpoch = 2L).eventOcrDiagnostics?.status)
            assertEquals(1, callbacks.size)
            now += 150L
            callbacks.removeAt(0)("在地下城迷路了！要走哪边？")
            now += 50L
            val customMatch = resolver.resolve(jittered, frame, sceneEpoch = 2L)
            assertEquals("TITLE_CANDIDATE_MATCH", customMatch.eventOcrDiagnostics?.status)
            assertEquals("1108", customMatch.eventChoiceSelection?.event?.id)
            assertNull(customMatch.eventOcrDiagnostics?.reuseRejectReason)
        } finally {
            still.recycle()
            jittered.recycle()
        }
    }

    @Test
    fun `anchored single choice with untrusted OCR emits candidate match on animated frame instead of stalling`() {
        val ocr = Json.decodeFromString<LabyrinthEventOcrDocument>(
            File("src/main/resources/assets/resource-packs/cn-bilibili/labyrinth-event-ocr.json").readText(),
        )
        val mapper = LabyrinthEventLayoutMapper(ocr.layouts)
        val width = 640
        val height = 360
        val pixels = IntArray(width * height) { -1 }
        val centerButton = mapper.buttonRects(1, width, height).single()
        for (y in centerButton.top until centerButton.top + centerButton.height) {
            pixels.fill(0xff63a6f7.toInt(), y * width + centerButton.left, y * width + centerButton.left + centerButton.width)
        }
        val crop = requireNotNull(mapper.ocrBounds(3, width, height))
        val still = NativeBitmap.create(pixels, width, height)
        val y = crop.top + ((crop.height - 1) * 4.0 / 7).roundToInt()
        val x = crop.left + ((crop.width - 1) * 4.0 / 8).roundToInt()
        val movingPixels = pixels.copyOf().apply {
            for (dy in -1..1) fill(0xff000000.toInt(), (y + dy) * width + x - 1, (y + dy) * width + x + 2)
        }
        val moving = NativeBitmap.create(movingPixels, width, height)
        // Two single-choice events with identical titles make catalogMatch.trusted == false (rival margin == 0).
        val e1 = EventResource(id = "1314", name = "发现了钓鱼地点！", choices = listOf(EventChoiceResource("13141", "悠闲地 钓鱼吧", 1, "获得★1迷宫遗物×1")))
        val e2 = EventResource(id = "1314b", name = "发现了钓鱼地点！", choices = listOf(EventChoiceResource("13142", "悠闲地 钓鱼吧", 1, "获得★1迷宫遗物×1")))
        val frame = LabyrinthEntryFrameResult(
            LabyrinthEntryPageObservation(
                LabyrinthEntryPageState.EVENT_CHOICE,
                1.0,
                emptyMap(),
                LabyrinthAnchorScores(mapOf(EntryAnchorId.EVENT_SINGLE_CHOICE_TRIGGER_TITLE to 0.95)),
            ),
            emptyList(),
            0,
            frameWidth = width,
            frameHeight = height,
            anchorMatches = mapOf(
                EntryAnchorId.EVENT_SINGLE_CHOICE_SELECT_BUTTON to EntryAnchorMatch(0.95, centerButton),
            ),
        )
        var now = 0L
        val callbacks = mutableListOf<(String?) -> Unit>()
        val resolver = LabyrinthEventChoiceResolver(
            LabyrinthEventRecognitionData(listOf(e1, e2), ocr),
            submitTextRead = { _, done -> callbacks += done },
            elapsedMillis = { now },
        )
        try {
            assertEquals("WAITING_OCR", resolver.resolve(still, frame).eventOcrDiagnostics?.status)
            assertEquals(1, callbacks.size)
            now += 200L
            callbacks.removeAt(0)("发现了钓鱼地点！悠闲地 钓鱼吧 获得★1迷宫遗物×1")
            now += 50L
            val candidate = resolver.resolve(moving, frame)
            assertEquals("CANDIDATE_MATCH", candidate.eventOcrDiagnostics?.status)
            assertNull(candidate.eventOcrDiagnostics?.reuseRejectReason)
            assertNotNull(candidate.eventChoiceSelection)
            assertFalse(requireNotNull(candidate.eventChoiceSelection).trusted)
        } finally {
            still.recycle()
            moving.recycle()
        }
    }

    private fun populatedCache(): LabyrinthEventOcrCache = LabyrinthEventOcrCache().also { cache ->
        assertTrue(cache.complete(requireNotNull(cache.begin(requestKey, 0L)), "再较量一次！", 100L))
    }

    private fun lookupWithDistance(
        distance: Int,
        requestTitle: Long? = TITLE_A,
        currentTitle: Long? = TITLE_A,
    ): LabyrinthEventOcrCache.Lookup {
        val cache = LabyrinthEventOcrCache()
        val key = requestKey.copy(titleFingerprint = requestTitle)
        cache.complete(requireNotNull(cache.begin(key, 0L)), "再较量一次！", 100L)
        val mask = (1L shl distance) - 1L
        return cache.lookup(key.copy(fingerprint = key.fingerprint xor mask, titleFingerprint = currentTitle), 200L)
    }

    private fun canReuse(
        lookup: LabyrinthEventOcrCache.Lookup,
        eventId: String = "2316",
        currentTitle: Long? = TITLE_A,
    ): Boolean = canReuseLabyrinthEventOcrText(lookup, true, currentTitle, match(eventId))

    private fun match(eventId: String, trusted: Boolean = true) = LabyrinthEventTextMatch(
        event = EventResource(id = eventId, name = eventId),
        score = 1.0,
        margin = 1.0,
        titleScore = 1.0,
        choiceScore = 0.0,
        trusted = trusted,
    )

    private companion object {
        const val TITLE_A = 0x123456789abcdef0L
        const val TITLE_B = 0x123456789abcdef7L
    }
}

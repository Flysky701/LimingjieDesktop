package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.labyrinth.LabyrinthRelicMark
import com.landosol.toolbox.labyrinth.LabyrinthRelicStackLedger
import com.landosol.toolbox.labyrinth.LabyrinthRelicStackSource
import com.landosol.toolbox.vision.DigitMatchResult
import com.landosol.toolbox.vision.NativeBitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LabyrinthNodeRelicStackResolverTest {
    private val resolver = LabyrinthNodeRelicStackResolver(submitTextRead = { _, callback -> callback("") })

    @Test
    fun `parses one visible stack counter`() {
        assertEquals(1, resolver.parseStacks("1"))
        assertEquals(15, resolver.parseStacks("15"))
    }

    @Test
    fun `rejects ambiguous or implausible counter text`() {
        assertNull(resolver.parseStacks("1 3"))
        assertNull(resolver.parseStacks("99"))
        assertNull(resolver.parseStacks(""))
        assertNull(resolver.parseStacks("1\n3"))
        assertNull(resolver.parseStacks("100"))
    }

    @Test
    fun `maps live badge hues to relic marks`() {
        assertEquals("强化", resolver.classifyHue(16.0))
        assertEquals("会心", resolver.classifyHue(50.0))
        assertEquals("守备", resolver.classifyHue(112.0))
        assertEquals("加速", resolver.classifyHue(200.0))
        assertEquals("弱体", resolver.classifyHue(285.0))
    }

    @Test
    fun `accepts only separated structural digit matches`() {
        assertEquals(2, resolver.acceptTemplateStack(match(digit = 2, score = 0.496, margin = 0.293)))
        assertEquals(1, resolver.acceptTemplateStack(match(digit = 1, score = 0.4375, margin = 0.108)))
        assertNull(resolver.acceptTemplateStack(match(digit = 1, score = 0.399, margin = 0.20)))
        assertNull(resolver.acceptTemplateStack(match(digit = 1, score = 0.60, margin = 0.079)))
        assertNull(resolver.acceptTemplateStack(match(digit = 4, score = 0.80, margin = 0.30)))
    }

    @Test
    fun `conflicting single digit evidence waits but preserves larger OCR values`() {
        assertNull(resolver.resolveStackValue(ocr = 2, template = 1))
        assertEquals(1, resolver.resolveStackValue(ocr = null, template = 1))
        assertEquals(4, resolver.resolveStackValue(ocr = 4, template = 1))
        assertEquals(12, resolver.resolveStackValue(ocr = 12, template = 1))
        assertNull(resolver.resolveStackValue(ocr = null, template = null))
    }

    @Test
    fun `template match never bypasses OCR or manufactures evidenceId for higher counters`() {
        val fixture = generateSequence(java.io.File(".").canonicalFile, java.io.File::getParentFile)
            .map { java.io.File(it, "desktop/core/src/test/resources/labyrinth/final-boss-active-20260909.jpg") }
            .firstOrNull { it.isFile }
        assertNotNull("Expected tracked fixture final-boss-active-20260909.jpg", fixture)
        val image = javax.imageio.ImageIO.read(fixture!!)
        val pixels = IntArray(image.width * image.height)
        image.getRGB(0, 0, image.width, image.height, pixels, 0, image.width)
        val bitmap = NativeBitmap.create(pixels, image.width, image.height)
        try {
            var ocrCalls = 0
            val pendingResolver = LabyrinthNodeRelicStackResolver(submitTextRead = { _, _ -> ocrCalls++ })
            val mapFrame = LabyrinthEntryFrameResult(
                observation = LabyrinthEntryPageObservation(
                    LabyrinthEntryPageState.NODE_SELECTION, 0.95, emptyMap(), LabyrinthAnchorScores(emptyMap()),
                ),
                matchedFeatures = emptyList(),
                elapsedMillis = 1L,
            )
            val unresolved = pendingResolver.resolve(bitmap, mapFrame, capturedAtMillis = 1_000L)
            assertTrue("Expected OCR to be requested rather than bypassed by 3-digit template", ocrCalls >= 1)
            val entries = requireNotNull(unresolved.nodeRelicStackObservation).entries
            assertTrue("Without completed OCR, no slot may emit a commit-ready evidenceId", entries.all { it.evidenceId == null })
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun `two malformed map-boss-1 reads cannot certify the template digit for the four-stack badge`() {
        val frame = Batch5FrameFixtures.fixture("final-boss-active-20260909.jpg")
        val bitmap = NativeBitmap.create(frame.pixels, frame.width, frame.height)
        val map = LabyrinthEntryFrameResult(
            observation = LabyrinthEntryPageObservation(
                LabyrinthEntryPageState.NODE_SELECTION, 0.95, emptyMap(), LabyrinthAnchorScores(emptyMap()),
            ),
            matchedFeatures = emptyList(), elapsedMillis = 1L,
        )
        var now = 1_000L
        val replies = ArrayDeque(listOf("?", "1 4", "4"))
        val reader = LabyrinthNodeRelicStackResolver(RelicRoiOcr(
            submit = { _, done -> done(replies.removeFirst()) }, maximumAttempts = 3, clock = { now },
        ))
        val ledger = LabyrinthRelicStackLedger()
        val mark = LabyrinthRelicMark.ACCELERATION
        fun read() = requireNotNull(reader.resolve(bitmap, map, now, priorityMarks = setOf(mark.label))
            .nodeRelicStackObservation).entries.single()
        try {
            read() // Dispatch the first read. Each frame observes the preceding completion.
            repeat(2) {
                now += 400
                val entry = read()
                assertEquals("node_relic_mark_2", entry.slotId)
                assertEquals(1, entry.stacks)
                assertNull(entry.evidenceId)
                assertEquals(Long.MIN_VALUE, entry.capturedAtMillis)
                ledger.observe(mark, entry.stacks, LabyrinthRelicStackSource.MAP, entry.slotId,
                    entry.evidenceId, entry.capturedAtMillis)
            }
            assertTrue(ledger.stacks.isEmpty())
            assertTrue(replies.isEmpty())
            val valid = read()
            assertEquals(4, valid.stacks)
            assertNotNull(valid.evidenceId)
            assertEquals(now, valid.capturedAtMillis)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun `full frame ROI at scale 1 never recycles caller bitmap`() {
        val bitmap = NativeBitmap.create(32, 16)
        try {
            val ocr = RelicRoiOcr(submit = { _, done -> done("123") }, clock = { 1_000L })
            ocr.read(bitmap, "full", EntryPixelRect(0, 0, 32, 16), scale = 1)
            assertFalse("Caller bitmap must not be recycled by RelicRoiOcr", bitmap.isRecycled)
            assertEquals(0, bitmap.getPixel(0, 0))
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun match(digit: Int, score: Double, margin: Double) = DigitMatchResult(
        digit = digit,
        score = score,
        confidence = 0.0,
        margin = margin,
        secondDigit = (digit + 1) % 10,
        secondScore = score - margin,
        thirdDigit = (digit + 2) % 10,
        thirdScore = score - margin - 0.01,
    )
}

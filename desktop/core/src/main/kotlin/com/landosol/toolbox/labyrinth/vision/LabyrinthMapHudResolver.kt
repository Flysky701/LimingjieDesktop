package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.core.MonotonicClock
import com.landosol.toolbox.vision.NativeBitmap
import com.landosol.toolbox.vision.PixelImage
import kotlinx.serialization.Serializable

/**
 * Map-page HUD counters read while [LabyrinthEntryPageState.NODE_SELECTION] is unobstructed:
 * - bottom-left 「角色 N」 ([unitCount])
 * - bottom-left 「迷宫遗物 N」 ([relicCount])
 * - top-right α coin balance ([coinBalance])
 *
 * Each counter requires cross-frame agreement before its `*Confirmed` flag is set so transition
 * frames or transient OCR glitches never corrupt the score ledger or wallet anchor.
 */
@Serializable
data class LabyrinthMapHudObservation(
    val unitCount: Int? = null,
    val unitCountConfirmed: Boolean = false,
    val relicCount: Int? = null,
    val relicCountConfirmed: Boolean = false,
    val coinBalance: Int? = null,
    val coinBalanceConfirmed: Boolean = false,
)

class LabyrinthMapHudResolver(
    submitTextRead: (NativeBitmap, (String?) -> Unit) -> Unit = DesktopChineseRoleNameOcr::readSingleLineAsync,
    clock: () -> Long = MonotonicClock::elapsedRealtime,
) {
    private val ocr = RelicRoiOcr(submitTextRead, maximumAttempts = 2, clock = clock)
    private val unitStability = CounterStability()
    private val relicStability = CounterStability()
    private val coinStability = CounterStability()

    @Synchronized
    fun clear() {
        ocr.clear()
        unitStability.reset()
        relicStability.reset()
        coinStability.reset()
    }

    @Synchronized
    fun resolve(
        bitmap: NativeBitmap,
        result: LabyrinthEntryFrameResult,
        capturedAtMillis: Long = Long.MIN_VALUE,
    ): LabyrinthEntryFrameResult {
        if (result.observation.state != LabyrinthEntryPageState.NODE_SELECTION ||
            result.nodeMoveConfirmation != null
        ) {
            clear()
            return result
        }

        val unitRect = ReferenceFitMapper.map(
            frameWidth = bitmap.width,
            frameHeight = bitmap.height,
            referenceSize = STANDARD_REFERENCE,
            referenceRect = UNIT_COUNT_ROI,
        )
        val relicRect = ReferenceFitMapper.map(
            frameWidth = bitmap.width,
            frameHeight = bitmap.height,
            referenceSize = STANDARD_REFERENCE,
            referenceRect = RELIC_COUNT_ROI,
        )
        val rawCoinRect = ReferenceFitMapper.map(
            frameWidth = bitmap.width,
            frameHeight = bitmap.height,
            referenceSize = STANDARD_REFERENCE,
            referenceRect = COIN_ROI,
        )

        val unitRaw = unitRect?.let { rect ->
            parseCounter(ocr.read(bitmap, "map-hud-units", rect, COUNTER_OCR_SCALE, capturedAtMillis)?.text, VALID_UNIT_RANGE)
        }
        val relicRaw = relicRect?.let { rect ->
            parseCounter(ocr.read(bitmap, "map-hud-relics", rect, COUNTER_OCR_SCALE, capturedAtMillis)?.text, VALID_RELIC_RANGE)
        }
        val coinRaw = rawCoinRect?.let { raw ->
            readCoinBalance(bitmap, raw, capturedAtMillis)
        }

        val (unitCount, unitConfirmed) = unitStability.observe(unitRaw, capturedAtMillis)
        val (relicCount, relicConfirmed) = relicStability.observe(relicRaw, capturedAtMillis)
        val (coinBalance, coinConfirmed) = coinStability.observe(coinRaw, capturedAtMillis)

        if (unitCount == null && relicCount == null && coinBalance == null) return result
        return result.copy(
            mapHudObservation = LabyrinthMapHudObservation(
                unitCount = unitCount,
                unitCountConfirmed = unitConfirmed,
                relicCount = relicCount,
                relicCountConfirmed = relicConfirmed,
                coinBalance = coinBalance,
                coinBalanceConfirmed = coinConfirmed,
            ),
        )
    }

    private fun readCoinBalance(bitmap: NativeBitmap, rawRect: EntryPixelRect, capturedAtMillis: Long): Int? {
        val rect = tightenToInk(bitmap, rawRect)
        val crossCheckRect = padded(rect, bitmap, 2)
        val read1 = ocr.read(bitmap, "map-hud-coin-primary", rect, COIN_OCR_SCALE, capturedAtMillis)
        val val1 = parseCoinBalance(read1?.text)
        val read2 = if (read1 != null && crossCheckRect != rect) {
            ocr.read(bitmap, "map-hud-coin-cross", crossCheckRect, COIN_OCR_SCALE, capturedAtMillis)
        } else null
        val val2 = parseCoinBalance(read2?.text)
        if (val1 != null && val2 == val1) return val1
        if (read1 != null && read2 != null) {
            val tieBreakRect = padded(rect, bitmap, 4)
            if (tieBreakRect != rect && tieBreakRect != crossCheckRect) {
                val val3 = parseCoinBalance(
                    ocr.read(bitmap, "map-hud-coin-tie", tieBreakRect, COIN_OCR_SCALE, capturedAtMillis)?.text,
                )
                return listOfNotNull(val1, val2, val3)
                    .groupingBy { it }.eachCount()
                    .entries.firstOrNull { it.value >= 2 }?.key
            }
        }
        return if (crossCheckRect == rect) val1 else null
    }

    private fun padded(rect: EntryPixelRect, bitmap: NativeBitmap, margin: Int): EntryPixelRect {
        val left = (rect.left - margin).coerceAtLeast(0)
        val top = (rect.top - margin).coerceAtLeast(0)
        val right = (rect.left + rect.width + margin).coerceAtMost(bitmap.width)
        val bottom = (rect.top + rect.height + margin).coerceAtMost(bitmap.height)
        return EntryPixelRect(left, top, right - left, bottom - top)
    }

    private fun tightenToInk(bitmap: NativeBitmap, rect: EntryPixelRect): EntryPixelRect {
        if (rect.width <= 0 || rect.height <= 0) return rect
        val pixels = IntArray(rect.width * rect.height)
        bitmap.getPixels(pixels, 0, rect.width, rect.left, rect.top, rect.width, rect.height)
        val ink = labyrinthOcrInkBounds(PixelImage(rect.width, rect.height, pixels)) ?: return rect
        return EntryPixelRect(rect.left + ink.left, rect.top + ink.top, ink.width, ink.height)
    }

    private class CounterStability {
        private var lastValue: Int? = null
        private var lastCapturedAt: Long = Long.MIN_VALUE
        private var stableFrames: Int = 0

        fun reset() {
            lastValue = null
            lastCapturedAt = Long.MIN_VALUE
            stableFrames = 0
        }

        fun observe(value: Int?, capturedAtMillis: Long): Pair<Int?, Boolean> {
            if (value == null) return null to false
            if (value == lastValue) {
                if (capturedAtMillis == Long.MIN_VALUE || capturedAtMillis != lastCapturedAt) {
                    stableFrames++
                    lastCapturedAt = capturedAtMillis
                }
            } else {
                lastValue = value
                lastCapturedAt = capturedAtMillis
                stableFrames = 1
            }
            return value to (stableFrames >= REQUIRED_STABLE_FRAMES)
        }
    }

    internal companion object {
        val STANDARD_REFERENCE = EntryReferenceSize(1920, 1080)

        /** Bottom-left 「角色」 badge numeric counter (1..2 digits, right-aligned above label). */
        val UNIT_COUNT_ROI = EntryReferenceRect(114, 974, 48, 38)

        /** Bottom-left 「迷宫遗物」 badge numeric counter (1..2 digits, right-aligned above label). */
        val RELIC_COUNT_ROI = EntryReferenceRect(256, 974, 48, 38)

        /** Top-right α coin white pill right of the blue coin icon (supports 1..7 digits). */
        val COIN_ROI = EntryReferenceRect(1545, 25, 200, 48)

        const val COUNTER_OCR_SCALE = 4
        const val COIN_OCR_SCALE = 2
        const val REQUIRED_STABLE_FRAMES = 2
        val VALID_UNIT_RANGE = 1..99
        val VALID_RELIC_RANGE = 0..99

        fun parseCounter(text: String?, range: IntRange): Int? {
            if (text.isNullOrBlank()) return null
            val digits = text.trim()
            if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return null
            return digits.toIntOrNull()?.takeIf { it in range }
        }

        fun parseCoinBalance(text: String?): Int? {
            if (text.isNullOrBlank()) return null
            val sb = StringBuilder()
            for (c in text) {
                when {
                    c in '0'..'9' -> sb.append(c)
                    c == ',' || c == '\uFF0C' || c.isWhitespace() -> {}
                    else -> return null
                }
            }
            if (sb.isEmpty()) return null
            val value = sb.toString().toLongOrNull() ?: return null
            if (value !in 0L..999_999L) return null
            return value.toInt()
        }
    }
}

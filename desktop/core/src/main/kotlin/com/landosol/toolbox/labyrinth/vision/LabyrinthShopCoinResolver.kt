package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.core.MonotonicClock
import com.landosol.toolbox.vision.NativeBitmap

/**
 * Reads the wallet balance shown at the shop bottom bar (「持有阿尔法金币 <N>」).
 *
 * The balance gates every purchase/refresh decision, so a single noisy OCR read must never be
 * trusted: this resolver only reports [LabyrinthShopObservation.coinBalanceConfirmed] once
 * OCR reads of two differently padded crops agree.
 */
class LabyrinthShopCoinResolver(
    submitTextRead: (NativeBitmap, (String?) -> Unit) -> Unit = DesktopChineseRoleNameOcr::readSingleLineAsync,
    clock: () -> Long = MonotonicClock::elapsedRealtime,
) {
    private val ocr = RelicRoiOcr(submitTextRead, maximumAttempts = 2, clock = clock)

    @Synchronized
    fun clear() {
        ocr.clear()
    }

    @Synchronized
    fun resolve(bitmap: NativeBitmap, result: LabyrinthEntryFrameResult): LabyrinthEntryFrameResult {
        val shop = result.shopObservation
        if (result.observation.state != LabyrinthEntryPageState.SHOP ||
            shop == null ||
            shop.dialogState != LabyrinthShopDialogState.NONE
        ) {
            clear()
            return result
        }
        val rawRect = ReferenceFitMapper.map(
            frameWidth = bitmap.width,
            frameHeight = bitmap.height,
            referenceSize = STANDARD_REFERENCE,
            referenceRect = COIN_ROI,
        ) ?: return result
        val rect = tightenToInk(bitmap, rawRect)
        val crossCheckRect = padded(rect, bitmap, 2)
        val read1 = ocr.read(bitmap, "shop-coin-primary", rect)
        val val1 = parseCoinBalance(read1?.text)
        val read2 = if (read1 != null && crossCheckRect != rect) {
            ocr.read(bitmap, "shop-coin-cross-check", crossCheckRect)
        } else null
        val val2 = parseCoinBalance(read2?.text)
        if (val1 != null && val2 == val1) {
            return result.copy(
                shopObservation = shop.copy(coinBalance = val1, coinBalanceConfirmed = true),
            )
        }
        val read3 = if (read1 != null && read2 != null) {
            val tieBreakRect = padded(rect, bitmap, 4)
            if (tieBreakRect != rect && tieBreakRect != crossCheckRect) {
                ocr.read(bitmap, "shop-coin-tie-break", tieBreakRect)
            } else null
        } else null
        val val3 = parseCoinBalance(read3?.text)
        val agreed = listOfNotNull(val1, val2, val3)
            .groupingBy { it }.eachCount()
            .entries.firstOrNull { it.value >= 2 }?.key
        val candidate = agreed ?: val3 ?: val2 ?: val1
        return result.copy(
            shopObservation = shop.copy(
                coinBalance = candidate,
                coinBalanceConfirmed = agreed != null,
            ),
        )
    }

    private fun padded(rect: EntryPixelRect, bitmap: NativeBitmap, margin: Int): EntryPixelRect {
        val left = (rect.left - margin).coerceAtLeast(0)
        val top = (rect.top - margin).coerceAtLeast(0)
        val right = (rect.left + rect.width + margin).coerceAtMost(bitmap.width)
        val bottom = (rect.top + rect.height + margin).coerceAtMost(bitmap.height)
        return EntryPixelRect(left, top, right - left, bottom - top)
    }

    private fun tightenToInk(bitmap: NativeBitmap, rect: EntryPixelRect): EntryPixelRect {
        val pixels = IntArray(rect.width * rect.height)
        bitmap.getPixels(pixels, 0, rect.width, rect.left, rect.top, rect.width, rect.height)
        val ink = labyrinthOcrInkBounds(com.landosol.toolbox.vision.PixelImage(rect.width, rect.height, pixels)) ?: return rect
        return EntryPixelRect(rect.left + ink.left, rect.top + ink.top, ink.width, ink.height)
    }

    private companion object {
        val STANDARD_REFERENCE = EntryReferenceSize(1920, 1080)

        /** Wallet value right of 「持有阿尔法金币」, widened for 5-digit balances. */
        val COIN_ROI = EntryReferenceRect(1215, 942, 210, 72)

        /** Accepts only a pure digit/separator amount (e.g. 6,685 / 6685 / 12,345). */
        fun parseCoinBalance(text: String?): Int? {
            if (text.isNullOrBlank()) return null
            val sb = StringBuilder()
            for (c in text) {
                when {
                    c in '0'..'9' -> sb.append(c)
                    c == ',' || c == '\uFF0C' -> {}
                    c.isWhitespace() -> {}
                    else -> return null
                }
            }
            if (sb.isEmpty()) return null
            val value = sb.toString().toLongOrNull() ?: return null
            if (value < 0L || value > 999_999_999L) return null
            return value.toInt()
        }
    }
}

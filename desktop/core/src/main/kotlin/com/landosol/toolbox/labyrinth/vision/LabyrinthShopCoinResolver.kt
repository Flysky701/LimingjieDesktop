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
        val crops = listOf(
            "shop-coin-primary" to rect,
            "shop-coin-cross-check" to padded(rect, bitmap, 2),
            "shop-coin-tie-break" to padded(rect, bitmap, 4),
        ).distinctBy { it.second }
        val amounts = mutableListOf<Int>()
        for ((slot, crop) in crops) {
            val fingerprint = relicRoiFingerprint(bitmap, crop)
            val read = ocr.read(bitmap, slot, crop, fingerprint = fingerprint)
            // A null callback never becomes a cached Read. Once retries run out, let the
            // remaining crops establish agreement without counting the failed crop as a vote.
            if (read == null && !ocr.isExhaustedWithoutRead(slot, fingerprint)) break
            val amount = parseCoinBalance(read?.text) ?: continue
            if (amount in amounts) {
                return result.copy(shopObservation = shop.copy(coinBalance = amount, coinBalanceConfirmed = true))
            }
            amounts += amount
        }
        return result.copy(
            shopObservation = shop.copy(coinBalance = amounts.lastOrNull(), coinBalanceConfirmed = false),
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

package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.core.MonotonicClock
import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.labyrinth.LabyrinthBalancedEvidence
import com.landosol.toolbox.vision.NativeBitmap

/** Uses the existing OCR callback owner; no additional OCR engine or request queue. */
class LabyrinthShopRefreshResolver(
    submitTextRead: (NativeBitmap, (String?) -> Unit) -> Unit = DesktopChineseRoleNameOcr::readAsync,
    private val readSessionExpiryDialog: () -> Boolean = { false },
    submitFeeRead: (NativeBitmap, (String?) -> Unit) -> Unit = submitTextRead,
    private val isShopRefreshPending: () -> Boolean = { false },
    clock: () -> Long = MonotonicClock::elapsedRealtime,
) {
    private val ocr = RelicRoiOcr(submitTextRead, maximumAttempts = 6, clock = clock)
    // Separate crop ownership on the same submitter/engine; neither field can starve the other.
    private val feeOcr = RelicRoiOcr(submitFeeRead, maximumAttempts = 6, clock = clock)

    @Synchronized
    fun clear() { ocr.clear(); feeOcr.clear() }

    @Synchronized
    fun resolve(bitmap: NativeBitmap, result: LabyrinthEntryFrameResult, capturedAtMillis: Long): LabyrinthEntryFrameResult {
        if (result.nodeMoveConfirmation == null && result.observation.state != LabyrinthEntryPageState.SHOP_EXIT_CONFIRMATION) {
            clear()
            return result.copy(shopRefreshDialog = null)
        }
        val shopDialog = when (result.observation.state) {
            LabyrinthEntryPageState.SHOP, LabyrinthEntryPageState.SHOP_EXIT_CONFIRMATION -> true
            // A refresh modal can obscure the shop anchors or be classified as an exit modal.
            else -> result.observation.state.canShowShopRefresh() && isShopRefreshPending()
        }
        if (!shopDialog && !readSessionExpiryDialog()) {
            clear()
            return result.copy(shopRefreshDialog = null)
        }
        val rect = ReferenceFitMapper.map(
            frameWidth = bitmap.width,
            frameHeight = bitmap.height,
            referenceSize = STANDARD_REFERENCE,
            referenceRect = TITLE_AND_BODY_ROI,
        ) ?: return result.copy(shopRefreshDialog = LabyrinthShopRefreshDialog().takeIf { shopDialog })
        val slot = if (shopDialog) "shop-refresh-dialog" else "session-expiry-dialog"
        val read = ocr.read(bitmap, slot, rect, scale = 2, capturedAtMillis = capturedAtMillis)
        val semantic = LabyrinthShopRefreshDialogText.parse(read?.text, read?.confirmations ?: 0)
        if (!shopDialog) {
            return result.copy(shopRefreshDialog = semantic.takeIf { it.isErrorPrompt })
        }
        // Only refresh modals carry a refresh fee.
        val feeRead = if (semantic.kind == LabyrinthShopRefreshDialogKind.REFRESH) {
            val rawFeeRect = ReferenceFitMapper.map(bitmap.width, bitmap.height, STANDARD_REFERENCE, REQUIRED_FEE_ROI)
                ?: return result.copy(shopRefreshDialog = LabyrinthShopRefreshDialog())
            val feeRect = tightenToInk(bitmap, rawFeeRect)
            feeOcr.read(bitmap, "shop-refresh-required-fee", feeRect, scale = 1, capturedAtMillis = capturedAtMillis)
        } else {
            feeOcr.clear()
            null
        }
        val parsed = LabyrinthShopRefreshDialogText.parseRegions(
            read?.text, read?.confirmations ?: 0, feeRead?.text, feeRead?.confirmations ?: 0,
        )
        val observedAt = if (parsed.kind == LabyrinthShopRefreshDialogKind.REFRESH)
            minOf(read?.capturedAtMillis ?: Long.MIN_VALUE, feeRead?.capturedAtMillis ?: Long.MIN_VALUE)
        else read?.capturedAtMillis ?: Long.MIN_VALUE
        // Refresh both cached crops together. Never relabel a cached OCR result with a later frame time.
        val stale = observedAt >= 0 && capturedAtMillis - observedAt > LabyrinthBalancedEvidence.MAX_ACTION_EVIDENCE_AGE_MILLIS
        if (stale) clear()
        val dialog = parsed.copy(
            confirmed = parsed.confirmed && !stale && observedAt >= 0 && observedAt <= capturedAtMillis &&
                (read?.capturedAtMillis ?: Long.MAX_VALUE) <= capturedAtMillis &&
                (feeRead?.capturedAtMillis ?: Long.MIN_VALUE) <= capturedAtMillis,
            evidenceId = feeRead?.id,
            capturedAtMillis = observedAt,
            titleCapturedAtMillis = read?.capturedAtMillis ?: Long.MIN_VALUE,
            feeCapturedAtMillis = feeRead?.capturedAtMillis ?: Long.MIN_VALUE,
        )
        if (read != null || feeRead != null) AppLogger.d("LabyrinthShopRefresh",
            "kind=" + dialog.kind + " fee=" + dialog.fee + " ready=" + dialog.confirmed +
                " textReads=" + (read?.confirmations ?: 0) + " feeReads=" + (feeRead?.confirmations ?: 0) +
                " page=${result.observation.state} frameAt=$capturedAtMillis titleAt=${read?.capturedAtMillis}" +
                " feeAt=${feeRead?.capturedAtMillis} stale=$stale button=${result.nodeMoveConfirmation != null}")
        return result.copy(shopRefreshDialog = dialog)
    }

    private fun tightenToInk(bitmap: NativeBitmap, rect: EntryPixelRect): EntryPixelRect {
        val pixels = IntArray(rect.width * rect.height)
        bitmap.getPixels(pixels, 0, rect.width, rect.left, rect.top, rect.width, rect.height)
        val ink = labyrinthOcrInkBounds(com.landosol.toolbox.vision.PixelImage(rect.width, rect.height, pixels)) ?: return rect
        return EntryPixelRect(rect.left + ink.left, rect.top + ink.top, ink.width, ink.height)
    }

    private companion object {
        val STANDARD_REFERENCE = EntryReferenceSize(1920, 1080)
        // Modal title/question only: excludes both amount rows, buttons and rounded outer corners.
        val TITLE_AND_BODY_ROI = EntryReferenceRect(690, 270, 540, 225)
        // 1280x720: x820..930, y356..400. Includes required 300/600, excludes held amount at y416.
        val REQUIRED_FEE_ROI = EntryReferenceRect(1230, 534, 165, 66)
    }
}

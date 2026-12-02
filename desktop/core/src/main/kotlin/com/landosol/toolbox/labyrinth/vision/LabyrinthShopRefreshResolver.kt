package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.vision.NativeBitmap

/** Uses the existing OCR callback owner; no additional OCR engine or request queue. */
class LabyrinthShopRefreshResolver(
    submitTextRead: (NativeBitmap, (String?) -> Unit) -> Unit = DesktopChineseRoleNameOcr::readAsync,
    private val allowMapMoveDialogOcr: () -> Boolean = { true },
    submitFeeRead: (NativeBitmap, (String?) -> Unit) -> Unit = submitTextRead,
) {
    private val ocr = RelicRoiOcr(submitTextRead, maximumAttempts = 6)
    // Separate crop ownership on the same submitter/engine; neither field can starve the other.
    private val feeOcr = RelicRoiOcr(submitFeeRead, maximumAttempts = 6)

    @Synchronized
    fun clear() { ocr.clear(); feeOcr.clear() }

    @Synchronized
    fun resolve(bitmap: NativeBitmap, result: LabyrinthEntryFrameResult, capturedAtMillis: Long): LabyrinthEntryFrameResult {
        // The common modal detector is the structural gate. Do not OCR every shop/map page,
        // and do not depend on SHOP: the legacy classifier sometimes calls this modal EXIT.
        if (result.nodeMoveConfirmation == null) {
            clear()
            return result.copy(shopRefreshDialog = null)
        }
        if (shouldSkipMapMoveDialogOcr(result)) {
            clear()
            return result.copy(shopRefreshDialog = null)
        }
        val rect = ReferenceFitMapper.map(
            frameWidth = bitmap.width,
            frameHeight = bitmap.height,
            referenceSize = STANDARD_REFERENCE,
            referenceRect = TITLE_AND_BODY_ROI,
        ) ?: return result.copy(shopRefreshDialog = LabyrinthShopRefreshDialog())
        val read = ocr.read(bitmap, "shop-refresh-dialog", rect, scale = 2, capturedAtMillis = capturedAtMillis)
        val semantic = LabyrinthShopRefreshDialogText.parse(read?.text, read?.confirmations ?: 0)
        // Only refresh modals carry a refresh fee; never waste fee OCR on exit, move, or error modals.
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
        val dialog = parsed.copy(
            confirmed = parsed.confirmed && observedAt >= 0 && observedAt <= capturedAtMillis,
            evidenceId = feeRead?.id,
            capturedAtMillis = observedAt,
        )
        if (read != null || feeRead != null) AppLogger.d("LabyrinthShopRefresh",
            "kind=" + dialog.kind + " fee=" + dialog.fee + " ready=" + dialog.confirmed +
                " textReads=" + (read?.confirmations ?: 0) + " feeReads=" + (feeRead?.confirmations ?: 0) +
                " text=" + read?.text + " feeText=" + feeRead?.text)
        return result.copy(shopRefreshDialog = dialog)
    }

    private fun shouldSkipMapMoveDialogOcr(result: LabyrinthEntryFrameResult): Boolean {
        if (allowMapMoveDialogOcr()) return false
        if (result.observation.state != LabyrinthEntryPageState.NODE_SELECTION || result.shopObservation != null) return false
        val anchors = result.observation.anchorScores
        return maxOf(
            anchors[EntryAnchorId.SESSION_ERROR_TITLE],
            anchors[EntryAnchorId.SESSION_RETURN_TITLE],
            anchors[EntryAnchorId.SHOP_TITLE],
            anchors[EntryAnchorId.SHOP_EXIT_CONFIRMATION_TITLE],
        ) < MAP_MODAL_OCR_HINT_MIN_SCORE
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
        const val MAP_MODAL_OCR_HINT_MIN_SCORE = 0.30
    }
}

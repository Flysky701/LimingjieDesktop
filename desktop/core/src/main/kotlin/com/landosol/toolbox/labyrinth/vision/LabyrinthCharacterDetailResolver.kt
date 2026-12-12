package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.core.MonotonicClock
import com.landosol.toolbox.vision.NativeBitmap

/** A roster long press opens 角色详情. Its 确认 button is also used by the final chest. */
internal class LabyrinthCharacterDetailResolver(
    submitTextRead: (NativeBitmap, (String?) -> Unit) -> Unit = DesktopChineseRoleNameOcr::readSingleLineAsync,
    clock: () -> Long = MonotonicClock::elapsedRealtime,
) {
    private val ocr = RelicRoiOcr(submitTextRead, clock = clock)

    fun confirmRect(bitmap: NativeBitmap, result: LabyrinthEntryFrameResult): EntryPixelRect? {
        val button = result.anchorMatches[EntryAnchorId.RUN_CLEAR_CHEST_CONFIRM_BUTTON]
        if (result.observation.state != LabyrinthEntryPageState.UNKNOWN ||
            button == null || button.score < 0.90 || result.specialEquipment?.stage != null ||
            result.nodeMoveConfirmation != null || result.battleEndConfirmation != null
        ) {
            ocr.clear()
            return null
        }
        val title = ReferenceFitMapper.map(bitmap.width, bitmap.height,
            EntryReferenceSize(1920, 1080), EntryReferenceRect(860, 53, 210, 65)) ?: return null
        val read = ocr.read(bitmap, "character-detail-title", title) ?: return null
        return button.rect.takeIf { read.confirmations >= 2 && read.text == "角色详情" }
    }
}

package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.vision.NativeBitmap

/** Read-only support for the manually opened series panel. Never swipes, opens or closes it. */
class LabyrinthRelicDetailResolver private constructor(
    submitTextRead: (NativeBitmap, (String?) -> Unit) -> Unit,
    private val readSeriesColumn: (NativeBitmap, (String?) -> Unit) -> Unit,
) {
    constructor() : this(DesktopChineseRoleNameOcr::readAsync, DesktopChineseRoleNameOcr::readSeriesAsync)
    constructor(submitTextRead: (NativeBitmap, (String?) -> Unit) -> Unit) : this(submitTextRead, submitTextRead)

    private val ocr = RelicRoiOcr(submitTextRead)
    private var evidenceVersion = Long.MIN_VALUE

    fun resolve(bitmap: NativeBitmap, result: LabyrinthEntryFrameResult,
        capturedAtMillis: Long = Long.MIN_VALUE, version: Long = 0): LabyrinthEntryFrameResult {
        if (evidenceVersion != version) { ocr.clear(); evidenceVersion = version }
        // 「特别装备设定 / 自动特别装备设定」也是白色面板加蓝色标题带，只凭面板外观（四个白角）
        // 就会被当成系列面板把帧抢走；这类帧已由特别装备识别器给出 stage，直接交还：不 hold、不 OCR。
        if (labyrinthSpecialEquipmentOwnsFrame(result)) {
            ocr.clear()
            return result
        }
        if (result.observation.state !in setOf(LabyrinthEntryPageState.UNKNOWN,
                LabyrinthEntryPageState.NODE_SELECTION, LabyrinthEntryPageState.NODE_MAP_VIEW) ||
            !looksLikeSeriesPanel(bitmap)) {
            ocr.clear()
            return result
        }
        val titleRect = map(bitmap, EntryReferenceRect(490, 50, 940, 70)) ?: return result
        val title = ocr.read(bitmap, "series-title", titleRect, capturedAtMillis = capturedAtMillis)
        // While title is being checked, hold UNKNOWN-page fallback taps on this modal.
        if (title?.text == null) return holdModal(result, LabyrinthRelicDetailObservation(false))
        if (!LabyrinthRelicDetailText.isSeriesTitle(title.text)) return result
        val listRect = map(bitmap, EntryReferenceRect(532, 150, 120, 713)) ?: return result
        val read = ocr.read(bitmap, "series-visible", listRect, scale = 2, capturedAtMillis = capturedAtMillis, readText = readSeriesColumn)
        return holdModal(result, LabyrinthRelicDetailObservation(
            titleConfirmed = true,
            entries = read?.text?.let(LabyrinthRelicDetailText::parseVisibleSeries).orEmpty(),
            evidenceId = read?.id,
            capturedAtMillis = read?.capturedAtMillis ?: Long.MIN_VALUE,
        ))
    }

    private fun holdModal(result: LabyrinthEntryFrameResult, detail: LabyrinthRelicDetailObservation) = result.copy(
        observation = result.observation.copy(state = LabyrinthEntryPageState.UNKNOWN,
            reason = "系列详情弹窗禁止点击背景地图"),
        nodeClassifications = emptyList(),
        relicDetailObservation = detail,
    )

    private fun map(bitmap: NativeBitmap, rect: EntryReferenceRect) =
        ReferenceFitMapper.map(bitmap.width, bitmap.height, EntryReferenceSize(1920, 1080), rect)

    private fun looksLikeSeriesPanel(bitmap: NativeBitmap): Boolean {
        // Sample both white sides outside the list, the blue modal header bar, and a dimmed outer
        // backdrop so unrelated bright/white transitions cannot trigger series-title OCR and hold UNKNOWN.
        val whiteBody = listOf(EntryReferenceRect(500, 160, 8, 8), EntryReferenceRect(1420, 160, 8, 8),
            EntryReferenceRect(520, 880, 8, 8), EntryReferenceRect(1395, 880, 8, 8)).all { reference ->
            val rect = map(bitmap, reference) ?: return@all false
            val color = bitmap.getPixel(rect.left, rect.top)
            val r = color ushr 16 and 255
            val g = color ushr 8 and 255
            val b = color and 255
            minOf(r, g, b) >= 205 && maxOf(r, g, b) - minOf(r, g, b) < 35
        }
        if (!whiteBody) return false
        val blueHeader = listOf(EntryReferenceRect(560, 75, 8, 8), EntryReferenceRect(1360, 75, 8, 8)).all { reference ->
            val rect = map(bitmap, reference) ?: return@all false
            val color = bitmap.getPixel(rect.left, rect.top)
            val r = color ushr 16 and 255
            val g = color ushr 8 and 255
            val b = color and 255
            b >= 145 && b - r >= 40 && b - g >= 20
        }
        if (!blueHeader) return false
        return listOf(EntryReferenceRect(120, 540, 8, 8), EntryReferenceRect(1800, 540, 8, 8)).all { reference ->
            val rect = map(bitmap, reference) ?: return@all false
            val color = bitmap.getPixel(rect.left, rect.top)
            val r = color ushr 16 and 255
            val g = color ushr 8 and 255
            val b = color and 255
            minOf(r, g, b) < 200
        }
    }
}

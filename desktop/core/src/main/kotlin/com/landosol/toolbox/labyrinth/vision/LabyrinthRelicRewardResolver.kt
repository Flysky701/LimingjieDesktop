package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.vision.NativeBitmap
import com.landosol.toolbox.vision.PixelImage

/** A confirmed receipt stays held until its full list is recorded. */
class LabyrinthRelicRewardResolver internal constructor(
    private val recognizer: LabyrinthRelicRewardRecognizer,
    submitTextRead: (NativeBitmap, (String?) -> Unit) -> Unit,
    clock: () -> Long,
) {
    constructor(recognizer: LabyrinthRelicRewardRecognizer,
                submitTextRead: (NativeBitmap, (String?) -> Unit) -> Unit = DesktopChineseRoleNameOcr::readSingleLineAsync) :
        this(recognizer, submitTextRead, com.landosol.toolbox.core.MonotonicClock::elapsedRealtime)

    private val ocr = RelicRoiOcr(submitTextRead, maximumAttempts = 3, clock = clock)
    private data class NameRead(val fingerprint: Long, val id: Long, val name: String?, val confirmed: Boolean)
    private val nameReads = mutableMapOf<String, NameRead>()
    private var lastKind: LabyrinthRelicRewardKind? = null
    private var missingFrames = 0
    private var missingAt = Long.MIN_VALUE

    fun resolve(bitmap: NativeBitmap, frame: PixelImage, result: LabyrinthEntryFrameResult,
        capturedAtMillis: Long): LabyrinthEntryFrameResult {
        // Exact-pixel content-name reads belong to this popup and use its own read epoch.
        // Recording these relics invalidates map counters; the receipt is read once.
        if (labyrinthSpecialEquipmentOwnsFrame(result) || result.relicDetailObservation != null) {
            clearReads(); lastKind = null; missingFrames = 0
            return result
        }
        val kind = when {
            recognizer.candidate(frame, result) -> LabyrinthRelicRewardKind.RELIC_EFFECT
            recognizer.ordinaryCandidate(frame, result) -> LabyrinthRelicRewardKind.ITEM_REWARD
            else -> null
        }
        if (kind == null) {
            if (capturedAtMillis > missingAt) { missingFrames++; missingAt = capturedAtMillis }
            val effectTitle = result.observation.anchorScores[EntryAnchorId.RELIC_EFFECT_TITLE]
            val otherTitle = maxOf(result.observation.anchorScores[EntryAnchorId.ITEM_REWARD_TITLE],
                result.observation.anchorScores[EntryAnchorId.RELIC_EFFECT_RESULT_TITLE])
            val otherReward = otherTitle >= 0.80 && otherTitle >= effectTitle
            val itemRewardPage = result.observation.state == LabyrinthEntryPageState.ITEM_REWARD
            val effectPage = itemRewardPage && effectTitle > otherTitle
            // Page classification can still own this popup below the content-proof threshold.
            // Keep its receipt held across weak frames; only a clear other reward releases it.
            if (lastKind == LabyrinthRelicRewardKind.ITEM_REWARD && itemRewardPage &&
                effectTitle < 0.80 && result.observation.anchorScores[EntryAnchorId.RELIC_EFFECT_RESULT_TITLE] < 0.80) {
                return hold(result, LabyrinthRelicRewardObservation(kind = lastKind, capturedAtMillis = capturedAtMillis))
            }
            if (!otherReward && (effectTitle >= 0.80 || effectPage ||
                    lastKind == LabyrinthRelicRewardKind.RELIC_EFFECT && (itemRewardPage || missingFrames < 2))) {
                lastKind = LabyrinthRelicRewardKind.RELIC_EFFECT
                return hold(result, LabyrinthRelicRewardObservation(capturedAtMillis = capturedAtMillis))
            }
            clearReads()
            lastKind = null
            return result
        }
        if (lastKind != kind) clearReads()
        lastKind = kind
        missingFrames = 0
        val ordinary = kind == LabyrinthRelicRewardKind.ITEM_REWARD
        if (ordinary) {
            val title = ReferenceFitMapper.map(frame.width, frame.height, EntryReferenceSize(1920, 1080),
                EntryReferenceRect(720, 50, 480, 70))
            if (title != null && LabyrinthRelicRewardText.seriesTitle(
                    ocr.read(bitmap, "item-title", title, capturedAtMillis = capturedAtMillis)?.text)) {
                return result.copy(observation = result.observation.copy(state = LabyrinthEntryPageState.UNKNOWN),
                    relicDetailObservation = LabyrinthRelicDetailObservation(true))
            }
        }
        val layout = recognizer.recognize(frame)
        var complete = layout.complete
        val unknown = mutableSetOf<String>()
        val pendingNames = mutableSetOf<String>()
        val relics = layout.rows.mapNotNull { row ->
            val effectDetail = !ordinary && row.hasDetailButton
            if (effectDetail && row.match.recognized) return@mapNotNull row.match
            val rect = tightenToInk(bitmap, row.nameRect)
            val slot = if (effectDetail) "$kind-detail-name:${row.match.slotId}" else "$kind-name:${row.match.slotId}"
            val fingerprint = relicRoiFingerprint(bitmap, rect)
            val read = ocr.read(bitmap, slot, rect, capturedAtMillis = capturedAtMillis, fingerprint = fingerprint)
            val confirmedName = confirmedText(slot, fingerprint, read, row.hasDetailButton && !row.match.recognized)
            if (!effectDetail && excludesRelic(confirmedName, row, ordinary)) return@mapNotNull null
            if (row.hasDetailButton && !row.match.recognized) {
                row.confirmRelicName(confirmedName)?.let { return@mapNotNull it }
                if (effectDetail) {
                    complete = false
                    return@mapNotNull row.match
                }
            }
            if (ordinary && !row.match.recognized && (confirmedName != null || row.hasDetailButton)) unknown += row.match.slotId
            if (confirmedName == null) {
                complete = false
                if (ordinary) {
                    pendingNames += row.match.slotId
                    // Keep voting on the icon while OCR runs. Even a provisional coin read
                    // vetoes the icon if the ordinary popup reaches its bounded deadline.
                    if (!excludesRelic(read?.text, row, ordinary = true)) return@mapNotNull row.match
                }
                return@mapNotNull row.match.copy(relicId = null, displayName = null, attribute = null, attributeBonus = null)
            }
            row.match
        }
        return hold(result, LabyrinthRelicRewardObservation(kind, true, relics, capturedAtMillis,
            complete && (ordinary || relics.all { it.recognized }), layout.rows.map { it.match.slotId }.toSet(), unknown, pendingNames))
    }

    private fun confirmedText(slot: String, fingerprint: Long, read: RelicOcrScheduler.Read?, detailName: Boolean): String? {
        val previous = nameReads[slot]?.takeIf { it.fingerprint == fingerprint }
        if (previous == null) nameReads.remove(slot)
        if (read == null) return null
        val name = if (detailName) LabyrinthRelicRewardText.extractRelicName(read.text)
            else LabyrinthRelicRewardText.normalized(read.text)?.takeIf(String::isNotEmpty)
        val confirmed = name != null && (read.confirmations >= 2 ||
            previous?.let { it.name == name && (it.id != read.id || it.confirmed) } == true)
        nameReads[slot] = NameRead(fingerprint, read.id, name, confirmed)
        return read.text?.takeIf { confirmed }
    }

    private fun excludesRelic(text: String?, row: LabyrinthRelicRewardRow, ordinary: Boolean): Boolean =
        LabyrinthRelicRewardText.nonRelicGoldRow(text, row.hasGoldRowStructure) ||
            (ordinary && LabyrinthRelicRewardText.nonRelicItemReward(text))

    private fun clearReads() {
        ocr.clear()
        nameReads.clear()
    }

    private fun tightenToInk(bitmap: NativeBitmap, rect: EntryPixelRect): EntryPixelRect {
        val pixels = IntArray(rect.width * rect.height)
        bitmap.getPixels(pixels, 0, rect.width, rect.left, rect.top, rect.width, rect.height)
        val ink = labyrinthOcrInkBounds(PixelImage(rect.width, rect.height, pixels)) ?: return rect
        return EntryPixelRect(rect.left + ink.left, rect.top + ink.top, ink.width, ink.height)
    }

    private fun hold(result: LabyrinthEntryFrameResult, receipt: LabyrinthRelicRewardObservation) = result.copy(
        observation = result.observation.copy(state = LabyrinthEntryPageState.ITEM_REWARD,
            reason = if (receipt.titleConfirmed) "奖励结果弹窗" else "正在确认奖励标题"),
        relicRewardObservation = receipt,
        nodeClassifications = emptyList(), nodeMoveConfirmation = null,
        relicDetailObservation = null, nodeRelicStackObservation = null,
    )
}

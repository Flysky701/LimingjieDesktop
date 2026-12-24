package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.vision.PixelImage
import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

@Serializable
enum class LabyrinthRelicRewardKind { RELIC_EFFECT, ITEM_REWARD }

/** Relic-effect rewards already granted by the panel. */
@Serializable
data class LabyrinthRelicRewardObservation(
    val kind: LabyrinthRelicRewardKind? = null,
    val titleConfirmed: Boolean = false,
    val relics: List<LabyrinthRelicMatch> = emptyList(),
    val capturedAtMillis: Long = Long.MIN_VALUE,
    val layoutComplete: Boolean = false,
    val rowSlots: Set<String> = emptySet(),
    val unrecognizedCandidateSlots: Set<String> = emptySet(),
    val pendingNameSlots: Set<String> = emptySet(),
)

internal object LabyrinthRelicRewardText {
    private val currencyNames = setOf("阿尔法金币", "阿爾法金幣", "阿尔法卢比", "阿爾法盧比")
    private val goldCharacterVariants = listOf("阿啊", "尔尓耳爾", "法去注", "金全", "币市巾布幣")
    private val optionalAmount = Regex("(?:×?[0-9]+)?")
    private val truncatedGold = Regex("(?:[尔爾]法|法)?(?:金币|金幣|金市|全币|卢比|盧比)×?([0-9]+)")
    private val thousandsSeparator = Regex("(?<=[0-9])[,，](?=[0-9]{3}(?:[,，]|$))")
    private val quantitySuffix = Regex("×[0-9]+$")

    fun normalized(text: String?): String? = text?.filterNot(Char::isWhitespace)?.map { char ->
        when (char) {
            in '０'..'９' -> '0' + (char - '０')
            'x', 'X', '*', '✕', '✖', '╳', '＊' -> '×'
            else -> char
        }
    }?.joinToString("")?.replace(thousandsSeparator, "")

    fun kind(text: String?): LabyrinthRelicRewardKind? = when (normalized(text)) {
        "迷宫遗物效果" -> LabyrinthRelicRewardKind.RELIC_EFFECT
        else -> null
    }
    fun ordinaryTitle(text: String?): Boolean = normalized(text) == "获得道具"
    fun seriesTitle(text: String?): Boolean = normalized(text) == "系列效果一览"
    private val ordinaryConsumable = Regex("(?:玛那|宝石|扫荡券|.*记忆碎片|.*经验药水|装备(?:碎片|设计图)?)(?:×?[0-9,]+)?")
    fun nonRelicItemReward(text: String?): Boolean = nonRelic(text) ||
        normalized(text)?.matches(ordinaryConsumable) == true

    fun nonRelic(text: String?): Boolean {
        val value = normalized(text) ?: return false
        if ("选择印记" in value || "随机印记" in value) return true
        if (value.length < 5 || !optionalAmount.matches(value.substring(5))) return false
        val name = value.take(5)
        return name in currencyNames || (name.indices.all { name[it] in goldCharacterVariants[it] } &&
            name.indices.count { name[it] != "阿尔法金币"[it] } <= 1)
    }

    fun nonRelicGoldRow(text: String?, hasGoldRowStructure: Boolean): Boolean {
        if (nonRelic(text)) return true
        if (!hasGoldRowStructure) return false
        val amount = normalized(text)?.let(truncatedGold::matchEntire)?.groupValues?.get(1)
        return amount?.any { it != '0' } == true
    }

    fun extractRelicName(text: String?): String? = normalized(text)?.replace(quantitySuffix, "")?.takeIf(String::isNotEmpty)
}

data class LabyrinthRelicIconCandidate(val template: LabyrinthRelicTemplate, val score: Double)

data class LabyrinthRelicRewardRow(
    val match: LabyrinthRelicMatch,
    val hasDetailButton: Boolean,
    val nameRect: EntryPixelRect,
    val iconCandidates: List<LabyrinthRelicIconCandidate> = emptyList(),
    val hasGoldRowStructure: Boolean = false,
) {
    internal fun confirmRelicName(text: String?): LabyrinthRelicMatch? {
        val name = LabyrinthRelicRewardText.extractRelicName(text) ?: return null
        val candidate = iconCandidates.singleOrNull { (template, score) ->
            score >= MIN_ICON_CANDIDATE_SCORE &&
                (name == LabyrinthRelicRewardText.extractRelicName(template.displayName) ||
                    (template.relicId == "21001" && name == "流烈耳饰"))
        } ?: return null
        val template = candidate.template
        return match.copy(relicId = template.relicId, displayName = template.displayName, attribute = template.attribute,
            attributeBonus = template.attributeBonus, effect = template.effect, rarity = template.rarity, confidence = candidate.score,
            suspectedRelicId = template.relicId, suspectedDisplayName = template.displayName, suspectedAttribute = template.attribute)
    }
}
data class LabyrinthRelicRewardLayout(val rows: List<LabyrinthRelicRewardRow>, val complete: Boolean)

private const val MIN_ICON_CANDIDATE_SCORE = 0.50
private const val MAX_ICON_CANDIDATES = 5
private const val MAX_ICON_CANDIDATE_GAP = 0.15

/** Scans the icon column independently of detail buttons, including rows without one. */
class LabyrinthRelicRewardRecognizer(private val templates: List<LabyrinthRelicTemplate>) {
    private val matcher = AlignedRgbRelicMatcher()

    /** Same title/instruction/close template proof as the classifier; no guild-specific OCR route. */
    fun templateConfirmed(result: LabyrinthEntryFrameResult): Boolean =
        !labyrinthSpecialEquipmentOwnsFrame(result) && listOf(EntryAnchorId.RELIC_EFFECT_TITLE,
            EntryAnchorId.RELIC_EFFECT_INSTRUCTION, EntryAnchorId.ITEM_REWARD_CLOSE)
            .all { result.observation.anchorScores[it] >= 0.80 }

    fun candidate(frame: PixelImage, result: LabyrinthEntryFrameResult): Boolean {
        if (!templateConfirmed(result)) return false
        if (labyrinthSpecialEquipmentOwnsFrame(result)) return false
        if (result.observation.state !in setOf(LabyrinthEntryPageState.UNKNOWN,
                LabyrinthEntryPageState.ITEM_REWARD, LabyrinthEntryPageState.NODE_SELECTION,
                LabyrinthEntryPageState.NODE_MAP_VIEW)) return false
        if (result.observation.anchorScores[EntryAnchorId.ITEM_REWARD_CLOSE] < 0.55) return false
        return hasPanel(frame)
    }

    fun ordinaryCandidate(frame: PixelImage, result: LabyrinthEntryFrameResult): Boolean {
        val scores = result.observation.anchorScores
        if (labyrinthSpecialEquipmentOwnsFrame(result) || result.relicDetailObservation != null ||
            scores[EntryAnchorId.RELIC_EFFECT_TITLE] >= 0.80 || scores[EntryAnchorId.RELIC_EFFECT_RESULT_TITLE] >= 0.80 ||
            scores[EntryAnchorId.ITEM_REWARD_TITLE] < 0.80 || scores[EntryAnchorId.ITEM_REWARD_CLOSE] < 0.80) return false
        return result.observation.state == LabyrinthEntryPageState.ITEM_REWARD ||
            (result.observation.state in setOf(LabyrinthEntryPageState.UNKNOWN, LabyrinthEntryPageState.NODE_SELECTION,
                LabyrinthEntryPageState.NODE_MAP_VIEW) && hasPanel(frame))
    }

    private fun hasPanel(frame: PixelImage): Boolean {
        if (!listOf(600, 1320).all { x ->
                val rect = map(frame, EntryReferenceRect(x, 75, 8, 8)) ?: return@all false
                blue(frame[rect.left, rect.top])
            }) return false
        return listOf(EntryReferenceRect(500, 230, 8, 8), EntryReferenceRect(1400, 230, 8, 8),
            EntryReferenceRect(500, 865, 8, 8), EntryReferenceRect(1400, 865, 8, 8)).all { reference ->
            val rect = map(frame, reference) ?: return@all false
            val color = frame[rect.left, rect.top]
            val channels = listOf(color ushr 16 and 255, color ushr 8 and 255, color and 255)
            channels.min() >= 205 && channels.max() - channels.min() < 35
        }
    }

    fun recognize(frame: PixelImage): LabyrinthRelicRewardLayout {
        val column = map(frame, EntryReferenceRect(550, 270, 110, 565))
            ?: return LabyrinthRelicRewardLayout(emptyList(), false)
        val scale = column.width / 110.0
        val occupied = (column.top until column.top + column.height).filter { y ->
            (column.left until column.left + column.width).count { x ->
                val p = frame[x, y]
                minOf(p ushr 16 and 255, p ushr 8 and 255, p and 255) < 195
            } >= maxOf(3, (8 * scale).roundToInt())
        }
        val groups = mutableListOf<IntRange>()
        var start: Int? = null
        var previous = 0
        for (y in occupied) {
            if (start == null) start = y
            else if (y - previous > maxOf(2, (5 * scale).roundToInt())) {
                groups += start..previous
                start = y
            }
            previous = y
        }
        if (start != null) groups += start..previous
        // Thin separator lines are skipped; a clipped or obstructed icon marks the list incomplete.
        val spans = groups.filter { (it.last - it.first + 1) / scale >= 20 }
        val full = spans.filter { (it.last - it.first + 1) / scale in 110.0..136.0 &&
            it.first > column.top && it.last < column.top + column.height - 1 }
        val rows = full.map { span ->
            // Score a fixed-size square aligned to each visible edge;
            // the catalog ranking picks the fit.
            val referenceIcon = requireNotNull(map(frame, EntryReferenceRect(545, 270, 123, 123)))
            val candidates = listOf(span.first, span.last + 1 - referenceIcon.height).distinct().map { top ->
                EntryPixelRect(referenceIcon.left, top, referenceIcon.width, referenceIcon.height)
            }
            val ranked = candidates.flatMap { rect -> matcher.rank(frame, rect, templates).map { (template, score) ->
                Triple(template, score, rect)
            } }.groupBy { it.first.relicId }.values.map { matches -> matches.maxBy { it.second } }.sortedByDescending { it.second }
            val best = ranked.firstOrNull()
            val icon = best?.third ?: candidates.first()
            val centerY = icon.top + icon.height / 2
            val detailColumn = requireNotNull(map(frame, EntryReferenceRect(1292, 270, 64, 565)))
            val radius = (30 * scale).roundToInt()
            val detailPixels = (maxOf(column.top, centerY - radius)..minOf(column.top + column.height - 1, centerY + radius)).sumOf { y ->
                (detailColumn.left until detailColumn.left + detailColumn.width).count { x -> blue(frame[x, y]) }
            }
            val nameColumn = requireNotNull(map(frame, EntryReferenceRect(680, 270, 580, 565)))
            val nameRect = EntryPixelRect(nameColumn.left, maxOf(column.top, centerY - radius), nameColumn.width, radius * 2)
            val rival = ranked.getOrNull(1)?.second ?: 0.0
            val score = best?.second ?: 0.0
            val template = best?.first?.takeIf { score >= 0.80 && score - rival >= 0.06 }
            val hasDetailButton = detailPixels >= (40 * scale * scale).roundToInt()
            val iconCandidates = ranked.take(MAX_ICON_CANDIDATES).takeWhile {
                it.second >= MIN_ICON_CANDIDATE_SCORE && score - it.second <= MAX_ICON_CANDIDATE_GAP
            }.map { LabyrinthRelicIconCandidate(it.first, it.second) }
            LabyrinthRelicRewardRow(LabyrinthRelicMatch(
                slotId = "reward_${rowsPosition(centerY, column.top, scale)}",
                relicId = template?.relicId, displayName = template?.displayName,
                attribute = template?.attribute, attributeBonus = template?.attributeBonus,
                effect = template?.effect, confidence = score, screenRect = icon, iconRect = icon,
                rarity = template?.rarity ?: 0, suspectedRelicId = best?.first?.relicId,
                suspectedDisplayName = best?.first?.displayName, suspectedAttribute = best?.first?.attribute,
                rivalConfidence = rival, rivalMargin = score - rival,
            ), hasDetailButton, nameRect, iconCandidates,
                hasGoldRowStructure = !hasDetailButton && template == null && hasOrangeQuantityInk(frame, nameRect, scale))
        }
        return LabyrinthRelicRewardLayout(rows, rows.isNotEmpty() && full.size == spans.size)
    }

    private fun rowsPosition(centerY: Int, top: Int, scale: Double) = ((centerY - top) / scale / 15).roundToInt()
    private fun hasOrangeQuantityInk(frame: PixelImage, rect: EntryPixelRect, scale: Double): Boolean {
        val minimum = (12 * scale * scale).roundToInt().coerceAtLeast(4)
        var count = 0
        for (y in rect.top until rect.top + rect.height) for (x in rect.left until rect.left + rect.width) {
            val pixel = frame[x, y]
            val r = pixel ushr 16 and 255
            val g = pixel ushr 8 and 255
            val b = pixel and 255
            if (r >= 180 && g in 80..190 && b <= 70 && r - b >= 120 && ++count >= minimum) return true
        }
        return false
    }
    private fun blue(pixel: Int): Boolean {
        val r = pixel ushr 16 and 255
        val g = pixel ushr 8 and 255
        val b = pixel and 255
        return b > 130 && b - r > 25 && g - r > 5
    }
    private fun map(frame: PixelImage, rect: EntryReferenceRect) =
        ReferenceFitMapper.map(frame.width, frame.height, EntryReferenceSize(1920, 1080), rect)
}

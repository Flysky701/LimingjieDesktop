package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.automation.overlay.AutomationOverlayBox
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryFrameResult
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.labyrinth.vision.LabyrinthRelicMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemStatus
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeActionPlanner
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes
import com.landosol.toolbox.labyrinth.node.NodeMatchResult

internal class LabyrinthSessionOverlayBuilder(
    private val nodeActionPlanner: LabyrinthNodeActionPlanner,
    private val lastNodeMatch: () -> NodeMatchResult?,
) {
    fun buildPageOwnedOverlayBoxes(
        owner: LabyrinthPageUiOwner,
        current: LabyrinthEntryRecognitionSessionState,
        result: LabyrinthEntryFrameResult?,
    ): List<AutomationOverlayBox> = when (owner) {
        LabyrinthPageUiOwner.NODE_SELECTION ->
            buildNextNodeOverlayBoxes(current, result) + buildPausedNodeDiagnosticsBoxes(current, result)
        LabyrinthPageUiOwner.CHARACTER_SELECTION,
        LabyrinthPageUiOwner.CHARACTER_JOINED,
        -> buildCharacterPageOverlayBoxes(current, result)
        LabyrinthPageUiOwner.BATTLE_TEAM_SELECTION -> buildBattleTeamOverlayBoxes(current, result)
        LabyrinthPageUiOwner.LINK_CHOICE -> buildLinkChoiceOverlayBoxes(result)
        LabyrinthPageUiOwner.RELIC_CHOICE -> buildRelicChoiceOverlayBoxes(result)
        LabyrinthPageUiOwner.SHOP -> buildShopOverlayBoxes(result)
        LabyrinthPageUiOwner.EVENT_CHOICE -> buildEventChoiceOverlayBoxes(current, result)
        else -> emptyList()
    }

    private fun buildEventChoiceOverlayBoxes(
        current: LabyrinthEntryRecognitionSessionState,
        result: LabyrinthEntryFrameResult?,
    ): List<AutomationOverlayBox> {
        val event = result?.eventChoiceSelection ?: return emptyList()
        val frameWidth = result.frameWidth.takeIf { it > 0 } ?: return emptyList()
        val frameHeight = result.frameHeight.takeIf { it > 0 } ?: return emptyList()
        val selectedChoiceId = (current.eventChoiceDecision as? LabyrinthEventChoiceDecision.Select)?.choiceId
        return event.choices.mapNotNull { visual ->
            val rect = visual.buttonRect
            val left = (rect.left.toFloat() / frameWidth).coerceIn(0f, 1f)
            val top = (rect.top.toFloat() / frameHeight).coerceIn(0f, 1f)
            val width = (rect.width.toFloat() / frameWidth).coerceAtMost(1f - left)
            val height = (rect.height.toFloat() / frameHeight).coerceAtMost(1f - top)
            if (width <= 0f || height <= 0f) return@mapNotNull null
            val selected = visual.choice.id == selectedChoiceId
            AutomationOverlayBox(
                left = left,
                top = top,
                width = width,
                height = height,
                label = buildString {
                    append(if (selected) "推荐 " else "事件 ")
                    append(visual.choice.id)
                    append(' ')
                    append(visual.choice.name)
                    append(" / 蓝${"%.2f".format(visual.buttonConfidence)}")
                    append(" / 亮蓝${"%.2f".format(visual.enabledConfidence)}")
                },
                recognized = event.trusted && visual.enabledConfidence >= 0.35,
                selected = selected,
                labelAbove = true,
            )
        }
    }

    private fun buildCharacterPageOverlayBoxes(
        current: LabyrinthEntryRecognitionSessionState,
        result: LabyrinthEntryFrameResult?,
    ): List<AutomationOverlayBox> {
        result ?: return emptyList()
        val frameWidth = result.frameWidth.takeIf { it > 0 } ?: 1920
        val frameHeight = result.frameHeight.takeIf { it > 0 } ?: 1080
        val chosenId = (current.roleRewardChoiceDecision as? LabyrinthRoleRewardChoiceDecision.Select)
            ?.characterId
            ?.let(::canonicalLabyrinthRoleId)
        val roleMatches = result.characterMatches.map { match ->
            CharacterOverlaySource(
                characterId = match.characterId,
                suspectedId = match.suspectedCharacterId,
                displayName = match.displayName ?: match.suspectedDisplayName,
                confidence = match.confidence,
                rivalMargin = match.rivalMargin,
                // The reward page has a stricter irreversible-action gate than the shared icon
                // matcher.  Reflect that in the overlay too: a weak shared "trusted" match must
                // still be shown as tentative until the icon is strong or name OCR confirms it.
                trusted = labyrinthRoleRewardIdentityIsActionSafe(match),
                selected = match.characterId?.let(::canonicalLabyrinthRoleId) == chosenId,
                rect = match.screenRect,
                nameEvidenceText = match.nameEvidenceText,
                nameEvidenceScore = match.nameEvidenceScore,
                nameEvidenceMargin = match.nameEvidenceMargin,
                nameAssisted = match.nameAssisted,
            )
        }
        val openingMatches = result.openingCharacterMatches.map { match ->
            CharacterOverlaySource(
                characterId = match.characterId,
                suspectedId = match.suspectedCharacterId,
                displayName = match.displayName ?: match.suspectedDisplayName,
                confidence = match.confidence,
                rivalMargin = match.rivalMargin,
                trusted = match.trusted,
                selected = match.selected,
                rect = match.screenRect,
            )
        }
        return (roleMatches + openingMatches).mapNotNull { source ->
            val rect = source.rect
            val left = (rect.left.toFloat() / frameWidth).coerceIn(0f, 1f)
            val top = (rect.top.toFloat() / frameHeight).coerceIn(0f, 1f)
            val width = (rect.width.toFloat() / frameWidth).coerceAtMost(1f - left)
            val height = (rect.height.toFloat() / frameHeight).coerceAtMost(1f - top)
            if (width <= 0f || height <= 0f) return@mapNotNull null
            val identity = source.displayName ?: source.suspectedId ?: "未识别"
            val nameEvidence = source.nameEvidenceText
                ?.replace("\n", "")
                ?.replace("\r", "")
                ?.take(8)
                ?.takeIf(String::isNotBlank)
                ?.let { text ->
                    " / 字${"%.2f".format(source.nameEvidenceScore)}" +
                        " 差${"%.2f".format(source.nameEvidenceMargin)}[$text]"
                }
                .orEmpty()
            AutomationOverlayBox(
                left = left,
                top = top,
                width = width,
                height = height,
                label = if (source.trusted) {
                    buildString {
                        append(identity)
                        if (source.nameAssisted) append(" ✓字")
                        append(" ${"%.2f".format(source.confidence)} / 差${"%.2f".format(source.rivalMargin)}")
                        append(nameEvidence)
                    }
                } else {
                    "疑似$identity，不点击 ${"%.2f".format(source.confidence)} / 差${"%.2f".format(source.rivalMargin)}$nameEvidence"
                },
                recognized = source.trusted,
                selected = source.selected,
                labelAbove = true,
            )
        }
    }

    private data class CharacterOverlaySource(
        val characterId: String?,
        val suspectedId: String?,
        val displayName: String?,
        val confidence: Double,
        val rivalMargin: Double,
        val trusted: Boolean,
        val selected: Boolean,
        val rect: EntryPixelRect,
        val nameEvidenceText: String? = null,
        val nameEvidenceScore: Double = 0.0,
        val nameAssisted: Boolean = false,
        val nameEvidenceMargin: Double = 0.0,
    )

    /**
     * Show enlarged node diagnostics only after the user pauses the session. The annotation layer
     * is visible to MediaProjection, so drawing these boxes while recognition is running would
     * make the boxes themselves possible node candidates.
     */
    private fun buildPausedNodeDiagnosticsBoxes(
        current: LabyrinthEntryRecognitionSessionState,
        result: LabyrinthEntryFrameResult?,
    ): List<AutomationOverlayBox> {
        if (!labyrinthShowsPausedNodeDiagnostics(current.paused)) return emptyList()
        if (result?.observation?.state != LabyrinthEntryPageState.NODE_SELECTION) return emptyList()

        val frameWidth = result.frameWidth.takeIf { it > 0 } ?: 1920
        val frameHeight = result.frameHeight.takeIf { it > 0 } ?: 1080
        val matchResult = lastNodeMatch()
        val boxes = mutableListOf<AutomationOverlayBox>()
        result.nodeClassifications.forEach { classification ->
            val sourceRect = classification.screenRect ?: return@forEach
            val rect = expandNodeDiagnosticsRect(sourceRect, frameWidth, frameHeight) ?: return@forEach
            val mapping = matchResult?.visibleNodes?.firstOrNull { it.screenRect == sourceRect }
            val conflict = matchResult?.conflicts?.firstOrNull { it.screenRect == sourceRect }
            val topology = matchResult?.topologyMappings?.firstOrNull { it.screenRect == sourceRect }
            val mappingLabel = when {
                conflict != null -> " → TYPE_CONFLICT ${conflict.blockId} " +
                    "路线=${LabyrinthNodeTypes.labelOf(conflict.expectedBlockType)}"
                topology != null -> " → 拓扑 ${topology.blockId} " +
                    "${LabyrinthNodeTypes.labelOf(topology.expectedBlockType)} " +
                    "T=${"%.2f".format(topology.topologyConfidence)}"
                mapping != null -> " → ${mapping.blockId} ${LabyrinthNodeTypes.labelOf(mapping.blockType)}"
                else -> " → 未映射"
            }
            toNodeDiagnosticsOverlayBox(
                rect = rect,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                label = "候选 ${classification.column}/${classification.row} 视觉=" +
                    "${LabyrinthNodeTypes.labelOf(classification.blockType)} " +
                    "类别${"%.2f".format(classification.typeConfidence)} " +
                    "结构${"%.2f".format(classification.confidence)}" +
                    (if (classification.isClickable) " 可点" else " 不可点") +
                    mappingLabel,
                recognized = classification.isClickable,
                selected = conflict != null,
            )?.let(boxes::add)
        }

        matchResult?.conflicts
            ?.filter { conflict ->
                conflict.screenRect != null &&
                    result.nodeClassifications.none { it.screenRect == conflict.screenRect }
            }
            ?.forEach { conflict ->
                val sourceRect = conflict.screenRect ?: return@forEach
                val rect = expandNodeDiagnosticsRect(sourceRect, frameWidth, frameHeight) ?: return@forEach
                toNodeDiagnosticsOverlayBox(
                    rect = rect,
                    frameWidth = frameWidth,
                    frameHeight = frameHeight,
                    label = "TYPE_CONFLICT ${conflict.blockId} " +
                        "视觉=${LabyrinthNodeTypes.labelOf(conflict.detectedBlockType)} " +
                        "路线=${LabyrinthNodeTypes.labelOf(conflict.expectedBlockType)}",
                    recognized = true,
                    selected = true,
                )?.let(boxes::add)
            }

        val targetRect = current.routeProgress?.nextNodeRect
        val targetLabel = current.routeProgress?.nextNodeLabel
        if (targetRect != null && targetLabel != null) {
            expandNodeDiagnosticsRect(targetRect, frameWidth, frameHeight)?.let { rect ->
                toNodeDiagnosticsOverlayBox(
                    rect = rect,
                    frameWidth = frameWidth,
                    frameHeight = frameHeight,
                    label = "目标 $targetLabel",
                    recognized = true,
                    selected = true,
                )?.let(boxes::add)
            }

            val (clickX, clickY) = nodeActionPlanner.getBaseClickPosition(targetRect)
            val markerSize = minOf(DEBUG_CLICK_MARKER_SIZE_PX, frameWidth, frameHeight)
            if (markerSize > 0) {
                val marker = EntryPixelRect(
                    left = (clickX - markerSize / 2).coerceIn(0, frameWidth - markerSize),
                    top = (clickY - markerSize / 2).coerceIn(0, frameHeight - markerSize),
                    width = markerSize,
                    height = markerSize,
                )
                toNodeDiagnosticsOverlayBox(
                    rect = marker,
                    frameWidth = frameWidth,
                    frameHeight = frameHeight,
                    label = "点击点 $clickX,$clickY",
                    recognized = true,
                    selected = true,
                )?.let(boxes::add)
            }
        }
        return boxes
    }

    private fun expandNodeDiagnosticsRect(
        rect: EntryPixelRect,
        frameWidth: Int,
        frameHeight: Int,
    ): EntryPixelRect? {
        if (frameWidth <= 0 || frameHeight <= 0) return null
        val left = (rect.left - DEBUG_NODE_BOX_MARGIN_X_PX).coerceAtLeast(0)
        val top = (rect.top - DEBUG_NODE_BOX_MARGIN_Y_PX).coerceAtLeast(0)
        val right = (rect.left + rect.width + DEBUG_NODE_BOX_MARGIN_X_PX).coerceAtMost(frameWidth)
        val bottom = (rect.top + rect.height + DEBUG_NODE_BOX_MARGIN_Y_PX).coerceAtMost(frameHeight)
        if (right <= left || bottom <= top) return null
        return EntryPixelRect(left, top, right - left, bottom - top)
    }

    private fun toNodeDiagnosticsOverlayBox(
        rect: EntryPixelRect,
        frameWidth: Int,
        frameHeight: Int,
        label: String,
        recognized: Boolean,
        selected: Boolean,
    ): AutomationOverlayBox? {
        val left = (rect.left.toFloat() / frameWidth).coerceIn(0f, 1f)
        val top = (rect.top.toFloat() / frameHeight).coerceIn(0f, 1f)
        val width = (rect.width.toFloat() / frameWidth).coerceAtMost(1f - left)
        val height = (rect.height.toFloat() / frameHeight).coerceAtMost(1f - top)
        if (width <= 0f || height <= 0f) return null
        return AutomationOverlayBox(
            left = left,
            top = top,
            width = width,
            height = height,
            label = label,
            recognized = recognized,
            selected = selected,
        )
    }

    private fun buildNextNodeOverlayBoxes(
        current: LabyrinthEntryRecognitionSessionState,
        result: LabyrinthEntryFrameResult?,
    ): List<AutomationOverlayBox> {
        // MediaProjection includes this overlay in later frames. During execution a cyan target
        // rectangle would therefore become new node-recognition input and reinforce a bad match.
        if (!labyrinthShowsNextNodeOverlayBox(current.dryRun)) return emptyList()
        val progress = current.routeProgress ?: return emptyList()
        val rect = progress.nextNodeRect ?: return emptyList()
        val label = progress.nextNodeLabel ?: return emptyList()
        val frameWidth = result?.frameWidth?.takeIf { it > 0 } ?: 1920
        val frameHeight = result?.frameHeight?.takeIf { it > 0 } ?: 1080
        val left = (rect.left.toFloat() / frameWidth).coerceIn(0f, 1f)
        val top = (rect.top.toFloat() / frameHeight).coerceIn(0f, 1f)
        val width = (rect.width.toFloat() / frameWidth).coerceAtMost(1f - left)
        val height = (rect.height.toFloat() / frameHeight).coerceAtMost(1f - top)
        if (width <= 0f || height <= 0f) return emptyList()
        return listOf(
            AutomationOverlayBox(
                left = left,
                top = top,
                width = width,
                height = height,
                label = if (current.dryRun) "将点击：$label" else "下一节点：$label",
                recognized = true,
                selected = true,
            ),
        )
    }

    private fun buildBattleTeamOverlayBoxes(
        current: LabyrinthEntryRecognitionSessionState,
        result: LabyrinthEntryFrameResult?,
    ): List<AutomationOverlayBox> {
        val team = result?.battleTeamSelection ?: return emptyList()
        val frameWidth = result.frameWidth.takeIf { it > 0 } ?: 1920
        val frameHeight = result.frameHeight.takeIf { it > 0 } ?: 1080
        val plan = current.battleTeamSelectionPlan
        return (team.visibleCharacters + team.selectedCharacters).mapNotNull { character ->
            val rect = character.screenRect
            val left = (rect.left.toFloat() / frameWidth).coerceIn(0f, 1f)
            val top = (rect.top.toFloat() / frameHeight).coerceIn(0f, 1f)
            val width = (rect.width.toFloat() / frameWidth).coerceAtMost(1f - left)
            val height = (rect.height.toFloat() / frameHeight).coerceAtMost(1f - top)
            if (width <= 0f || height <= 0f) {
                null
            } else {
                val selectTarget = plan?.visibleSelectTargets?.firstOrNull { it.slotId == character.slotId }
                val deselectTarget = plan?.visibleDeselectTargets?.firstOrNull { it.slotId == character.slotId }
                val unsafeTarget = plan?.unsafeVisibleMatches?.firstOrNull { it.slotId == character.slotId }
                AutomationOverlayBox(
                    left = left,
                    top = top,
                    width = width,
                    height = height,
                    label = when {
                        selectTarget != null -> "将选择：${selectTarget.displayName}"
                        deselectTarget != null -> "将取消：${deselectTarget.displayName}"
                        unsafeTarget != null -> "低置信度，不点击：${unsafeTarget.displayName}"
                        else -> character.displayName ?: buildString {
                            append("未确认")
                            character.suspectedDisplayName?.let { append("（疑似$it）") }
                            append(" ${"%.2f".format(character.confidence)} / 差${"%.2f".format(character.rivalMargin)}")
                        }
                    },
                    recognized = character.characterId != null,
                    selected = character.selected,
                    labelAbove = true,
                )
            }
        }
    }

    private fun buildLinkChoiceOverlayBoxes(
        result: LabyrinthEntryFrameResult?,
    ): List<AutomationOverlayBox> {
        val link = result?.linkChoiceSelection ?: return emptyList()
        val frameWidth = result.frameWidth.takeIf { it > 0 } ?: 1920
        val frameHeight = result.frameHeight.takeIf { it > 0 } ?: 1080
        return link.choices.mapNotNull { choice ->
            // Show the same lower selection button that the action executor will tap. The card
            // and badge remain available in the recognition result for diagnostics.
            val rect = choice.selectionButtonRect
            val left = (rect.left.toFloat() / frameWidth).coerceIn(0f, 1f)
            val top = (rect.top.toFloat() / frameHeight).coerceIn(0f, 1f)
            val width = (rect.width.toFloat() / frameWidth).coerceAtMost(1f - left)
            val height = (rect.height.toFloat() / frameHeight).coerceAtMost(1f - top)
            if (width <= 0f || height <= 0f) {
                null
            } else {
                val rank = choice.priorityRank.takeIf { it != Int.MAX_VALUE }?.let { "优先$it" } ?: "未识别"
                AutomationOverlayBox(
                    left = left,
                    top = top,
                    width = width,
                    height = height,
                    label = "${choice.element.label} · $rank · ${"%.2f".format(choice.confidence)}",
                    recognized = choice.recognized,
                    selected = false,
                )
            }
        }
    }

    private fun buildRelicChoiceOverlayBoxes(
        result: LabyrinthEntryFrameResult?,
    ): List<AutomationOverlayBox> {
        val relics = result?.relicChoiceSelection ?: return emptyList()
        val frameWidth = result.frameWidth.takeIf { it > 0 } ?: 1920
        val frameHeight = result.frameHeight.takeIf { it > 0 } ?: 1080
        return relics.choices.mapNotNull { relic ->
            val rect = relic.screenRect
            val left = (rect.left.toFloat() / frameWidth).coerceIn(0f, 1f)
            val top = (rect.top.toFloat() / frameHeight).coerceIn(0f, 1f)
            val width = (rect.width.toFloat() / frameWidth).coerceAtMost(1f - left)
            val height = (rect.height.toFloat() / frameHeight).coerceAtMost(1f - top)
            if (width <= 0f || height <= 0f) {
                null
            } else {
                val identity = relic.displayName ?: relic.suspectedDisplayName ?: "未确认"
                val attribute = relic.attribute ?: relic.suspectedAttribute ?: "未知属性"
                val currentStacks = relic.currentMarkStacks?.let { " · 当前$it" }.orEmpty()
                AutomationOverlayBox(
                    left = left,
                    top = top,
                    width = width,
                    height = height,
                    label = if (relic.recognized) {
                        "$identity · $attribute$currentStacks · ${"%.2f".format(relic.confidence)} / 差${"%.2f".format(relic.rivalMargin)}"
                    } else {
                        "疑似$identity · $attribute$currentStacks · ${"%.2f".format(relic.confidence)} / 差${"%.2f".format(relic.rivalMargin)}"
                    },
                    recognized = relic.recognized,
                    selected = false,
                )
            }
        }
    }

    private fun buildShopOverlayBoxes(
        result: LabyrinthEntryFrameResult?,
    ): List<AutomationOverlayBox> {
        val shop = result?.shopObservation ?: return emptyList()
        val frameWidth = result.frameWidth.takeIf { it > 0 } ?: 1920
        val frameHeight = result.frameHeight.takeIf { it > 0 } ?: 1080
        return shop.items.mapNotNull { item ->
            val rect = item.screenRect
            val left = (rect.left.toFloat() / frameWidth).coerceIn(0f, 1f)
            val top = (rect.top.toFloat() / frameHeight).coerceIn(0f, 1f)
            val width = (rect.width.toFloat() / frameWidth).coerceAtMost(1f - left)
            val height = (rect.height.toFloat() / frameHeight).coerceAtMost(1f - top)
            if (width <= 0f || height <= 0f) {
                null
            } else {
                val status = when (item.status) {
                    LabyrinthShopItemStatus.AVAILABLE -> "可购买"
                    LabyrinthShopItemStatus.DISABLED -> "不可购买/余额不足"
                    LabyrinthShopItemStatus.UNKNOWN -> "按钮未确认"
                    LabyrinthShopItemStatus.UNCONFIRMED -> "按钮复采仍未确认，跳过"
                }
                val relic = item.relicMatch?.takeIf(LabyrinthRelicMatch::recognized)
                val relicLabel = relic?.displayName?.let { " · $it" }.orEmpty()
                AutomationOverlayBox(
                    left = left,
                    top = top,
                    width = width,
                    height = height,
                    label = "${item.slotId.removePrefix("shop_item_")}号商品$relicLabel · $status · " +
                        "模板${"%.2f".format(item.buyButtonScore)} / 可用态${"%.2f".format(item.buyButtonEnabledEvidence)}",
                    recognized = item.purchasable,
                    selected = false,
                )
            }
        }
    }
}

private const val DEBUG_NODE_BOX_MARGIN_X_PX = 36
private const val DEBUG_NODE_BOX_MARGIN_Y_PX = 48
private const val DEBUG_CLICK_MARKER_SIZE_PX = 56

package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.labyrinth.node.FinalBossPlatformLocator
import com.landosol.toolbox.labyrinth.node.FinalBossPlatformMatch

import com.landosol.toolbox.vision.PixelImage
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeClassifier
import com.landosol.toolbox.labyrinth.node.NodeSearchHint
import com.landosol.toolbox.labyrinth.node.NodeClassification
import com.landosol.toolbox.labyrinth.node.NodeTemplateSet
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.system.measureNanoTime

object EntryAnchorId {
    const val TITLE_LOGO = "entry.title.logo"
    const val TITLE_TAP_PROMPT = "entry.title.tap_prompt"
    const val LOADING_NOTICE = "entry.loading.notice"
    const val LOADING_NOTICE_STANDARD = "entry.loading.notice_standard"
    const val LOADING_PROGRESS = "entry.loading.progress"
    const val DATA_CONNECTING = "entry.data.connecting"
    const val LOADING_INDICATOR = "entry.loading.indicator"
    const val ANNOUNCEMENT_HEADER = "entry.announcement.header"
    const val ANNOUNCEMENT_CLOSE = "entry.announcement.close"
    const val HOME_LEVEL = "entry.home.level"
    const val HOME_ADVENTURE = "home.adventure"
    const val ADVENTURE_HEADER = "entry.adventure.header"
    const val ADVENTURE_HEADER_STANDARD = "entry.adventure.header_standard"
    const val LABYRINTH_ENTRY = "entry.adventure.labyrinth"
    const val DAWN_START = "entry.dawn.start"
    const val DAWN_START_STANDARD = "entry.dawn.start_standard"
    const val DAWN_ACTIVE = "entry.dawn.active"
    const val DAWN_ACTIVE_STANDARD = "entry.dawn.active_standard"
    const val DAWN_TICKET_LABEL = "entry.dawn.ticket_label"
    const val DAWN_TICKET_LABEL_STANDARD = "entry.dawn.ticket_label_standard"
    const val SELECTION_HEADER = "entry.selection.header"
    const val SELECTION_HEADER_STANDARD = "entry.selection.header_standard"
    const val SELECTION_COUNT_NONE = "entry.selection.count_none"
    const val SELECTION_COUNT_NONE_STANDARD = "entry.selection.count_none_standard"
    const val SELECTION_COUNT_COMPLETE = "entry.selection.count_complete"
    const val SELECTION_COUNT_COMPLETE_STANDARD = "entry.selection.count_complete_standard"
    const val INVITE_DISABLED = "entry.selection.invite_disabled"
    const val INVITE_DISABLED_STANDARD = "entry.selection.invite_disabled_standard"
    const val INVITE_ENABLED = "entry.selection.invite_enabled"
    const val INVITE_ENABLED_STANDARD = "entry.selection.invite_enabled_standard"
    const val ROLE_REWARD_TITLE = "entry.selection.role_reward.title"
    const val ROLE_REWARD_INSTRUCTION = "entry.selection.role_reward.instruction"
    const val ROLE_REWARD_SELECT_BUTTON = "entry.selection.role_reward.select_button"
    const val EVENT_CHOICE_TITLE = "entry.event_choice.title"
    const val EVENT_CHOICE_INSTRUCTION = "entry.event_choice.instruction"
    const val EVENT_CHOICE_OPTION = "entry.event_choice.option"
    const val EVENT_SINGLE_CHOICE_TRIGGER_TITLE = "entry.event_choice.single.trigger_title"
    const val EVENT_SINGLE_CHOICE_SELECT_BUTTON = "entry.event_choice.single.select_button"
    const val EVENT_ANIMATION_TITLE = "entry.event_animation.title"
    const val EVENT_ANIMATION_SKIP = "entry.event_animation.skip"
    const val LINK_CHOICE_TITLE = "entry.link_choice.title"
    const val LINK_CHOICE_INSTRUCTION = "entry.link_choice.instruction"
    const val LINK_CHOICE_REMAINING = "entry.link_choice.remaining"
    const val LINK_CHOICE_CARD_SIGNATURE = "entry.link_choice.card_signature"
    const val RELIC_CHOICE_INSTRUCTION = "entry.relic_choice.instruction"
    const val ITEM_REWARD_TITLE = "entry.item_reward.title"
    const val ITEM_REWARD_INSTRUCTION = "entry.item_reward.instruction"
    const val ITEM_REWARD_CLOSE = "entry.item_reward.close"
    const val SHOP_TITLE = "entry.shop.title"
    const val SHOP_INSTRUCTION = "entry.shop.instruction"
    const val SHOP_CLOSE = "entry.shop.close"
    const val SHOP_BUY_BUTTON = "entry.shop.buy_button"
    const val SHOP_REFRESH_BUTTON = "entry.shop.refresh_button"
    const val SHOP_PURCHASE_CONFIRMATION_TITLE = "entry.shop.purchase_confirmation.title"
    const val SHOP_PURCHASE_COMPLETE_TITLE = "entry.shop.purchase_complete.title"
    const val SHOP_EXIT_CONFIRMATION_TITLE = "entry.shop.exit_confirmation.title"
    const val SHOP_EXIT_CONFIRM_BUTTON = "entry.shop.exit_confirm_button"
    const val JOINED_HEADER = "entry.joined.header"
    const val JOINED_HEADER_STANDARD = "entry.joined.header_standard"
    const val JOINED_CLOSE = "entry.joined.close"
    const val JOINED_CLOSE_STANDARD = "entry.joined.close_standard"
    const val NODE_HEADER = "entry.node.header"
    const val NODE_HEADER_STANDARD = "entry.node.header_standard"
    const val NODE_CHARACTERS = "entry.node.characters"
    const val NODE_CHARACTERS_STANDARD = "entry.node.characters_standard"
    const val NODE_RELICS = "entry.node.relics"
    const val NODE_RELICS_STANDARD = "entry.node.relics_standard"
    const val NODE_RETREAT = "entry.node.retreat"
    const val NODE_RETREAT_STANDARD = "entry.node.retreat_standard"
    const val NODE_RETURN = "entry.node.return"
    const val NODE_RETURN_STANDARD = "entry.node.return_standard"
    const val BATTLE_CHALLENGE_HEADER_NORMAL = "entry.battle_challenge.header.normal"
    const val BATTLE_CHALLENGE_SUFFIX_NORMAL = "entry.battle_challenge.suffix.normal"
    const val BATTLE_CHALLENGE_SUFFIX_EXTREME = "entry.battle_challenge.suffix.extreme"
    /** Alternative 极难 template for the light-green title banner; matched together with the original. */
    const val BATTLE_CHALLENGE_SUFFIX_EXTREME_ALT = "entry.battle_challenge.suffix.extreme_alt"
    const val BATTLE_CHALLENGE_BUTTON = "entry.battle_challenge.button"
    const val BATTLE_CHALLENGE_VIEW_MAP_BUTTON = "entry.battle_challenge.view_map_button"
    const val BATTLE_TEAM_HEADER = "entry.battle_team.header"
    const val BATTLE_TEAM_FILTER_BAR = "entry.battle_team.filter_bar"
    const val BATTLE_TEAM_CURRENT_MEMBERS_SUMMARY = "entry.battle_team.current_members_summary"
    const val BATTLE_TEAM_CANCEL_BUTTON = "entry.battle_team.cancel_button"
    const val BATTLE_TEAM_START_BUTTON = "entry.battle_team.start_button"
    /** 「未搜索到该角色。」 in the roster area: the current filter (e.g. 有效效果) lists nobody. */
    const val BATTLE_TEAM_ROSTER_EMPTY_NOTICE = "entry.battle_team.roster_empty_notice"
    /**
     * 编组页最底行那个白色圆形「特别装备」入口按钮，在白色「取消」左侧、同处一条白底按钮带。
     *
 * 入口按钮只在基准图 team-homare-eriko-20261002.png 上完整露出（圆心 (1227, 906)、
 * 直径约 97 px，与「取消」中心 y 差 2 px）；弹窗打开时该行被完全遮住，
     * 被完全遮住，所以入口几何以基准图为准，实机帧上只由模板匹配负责确认「它还在不在原位」。
     */
    const val BATTLE_TEAM_SPECIAL_EQUIPMENT_BUTTON = "entry.battle_team.special_equipment_button"
    /**
     * 「特别装备设定」弹窗（弹窗1）左上角部：标题带左端从 (49,45) 斜切到 (72,60)，整条标题横幅
     * 会把黑色斜角混进模板，所以这个角部小图只作粗筛。弹窗身份由 [SPECIAL_EQUIPMENT_DIALOG_TITLE]
     * 的标题文字与正文中部「自动装备」、右下蓝「装备确定」两态模板共同确定。
     */
    const val SPECIAL_EQUIPMENT_DIALOG_ANCHOR = "entry.special_equipment.dialog_anchor"
    /**
     * 「特别装备设定」的标题文字本体：只取标题带中段、避开左右两端斜角。
     *
     * 这是弹窗1 的内容类独有特征——「系列效果一览」面板同样是白色面板、蓝色标题带与白色页脚，
     * 面板外观（角部金饰、标题带底色、页脚）两边共用，不能用来判身份；只有标题文字能分开
     * 「特别装备设定」与「系列效果一览」。
     */
    const val SPECIAL_EQUIPMENT_DIALOG_TITLE = "entry.special_equipment.dialog_title"
    /** 弹窗1 正文中部的白色「自动装备」按钮。 */
    const val SPECIAL_EQUIPMENT_AUTO_BUTTON = "entry.special_equipment.auto_button"
    /** 弹窗1 右下蓝「装备确定」：可点击态（更亮）。 */
    const val SPECIAL_EQUIPMENT_EQUIP_CONFIRM_ENABLED = "entry.special_equipment.equip_confirm_enabled"
    /** 弹窗1 右下蓝「装备确定」：不可点击态（被压暗）。两态共用同一 ROI。 */
    const val SPECIAL_EQUIPMENT_EQUIP_CONFIRM_DISABLED = "entry.special_equipment.equip_confirm_disabled"
    /** 「自动特别装备设定」弹窗（弹窗2）标题带中心区，不含左右两端斜角。 */
    const val SPECIAL_EQUIPMENT_AUTO_DIALOG_ANCHOR = "entry.special_equipment.auto_dialog_anchor"
    /** 弹窗2 右侧蓝「确认」。 */
    const val SPECIAL_EQUIPMENT_AUTO_DIALOG_CONFIRM_BUTTON =
        "entry.special_equipment.auto_dialog_confirm_button"
    const val SESSION_ERROR_TITLE = "session.error.title"
    const val SESSION_RETURN_TITLE = "session.return.title"
    const val SESSION_DATE_CHANGE_TITLE = "session.date_change.title"
    const val SESSION_DATE_CHANGE_CONFIRM = "session.date_change.confirm"
    const val BATTLE_IN_PROGRESS_MENU_BUTTON = "battle.in_progress.menu_button"
    const val BATTLE_RESULT_REWARD_BANNER = "battle.result.reward_banner"
    const val BATTLE_RESULT_NEXT_BUTTON = "battle.result.next_button"
    const val BATTLE_RESULT_BOSS_SUMMARY_NEXT_BUTTON = "battle.result.boss_summary.next_button"
    const val RUN_RESULT_LOGO = "run.result.logo"
    const val RUN_RESULT_CLOSE_BUTTON = "run.result.close_button"
    const val RUN_CLEAR_CONGRATULATIONS_TITLE = "run.clear.congratulations.title"
    const val RUN_CLEAR_CHARACTER_SUMMARY_TITLE = "run.clear.character_summary.title"
    const val RUN_CLEAR_NEXT_BUTTON = "run.clear.next_button"
    const val RUN_CLEAR_REWARD_ANIMATION_TITLE = "run.clear.reward_animation.title"
    const val RUN_CLEAR_CHEST_ANIMATION_TITLE = "run.clear.chest_animation.title"
    const val RUN_CLEAR_CHEST_RESULT_TITLE = "run.clear.chest_result.title"
    const val RUN_CLEAR_CHEST_CONFIRM_BUTTON = "run.clear.chest_confirm_button"
    /**
     * 黎明界主页底栏最左的「我的主页」标签；会话失效触发点，只在识别到时点击。
     * 2026-09-17 实测：点当前已选中的「冒险」标签不联网，不会触发返回标题；「我的主页」会。
     */
    const val DAWN_HOME_MY_HOME_TAB = "dawn.home.my_home_tab"
    /** 主页面板顶部的「迷宫遗物效果」标题（迷宫大师开局赠送遗物弹窗）。 */
    const val RELIC_EFFECT_TITLE = "entry.relic_effect.title"
    const val RELIC_EFFECT_INSTRUCTION = "entry.relic_effect.instruction"
    /**
     * 「遗物效果结果」 -- a relic turned a lost battle into a won one.
     *
     * A third popup on the same 关闭-button family, but a *small centred dialog* rather than the
     * full-height 获得道具 / 迷宫遗物效果 shell: its title sits at reference y 252 instead of 50 and
     * its button at y 700 instead of 895, so neither existing anchor pair can see it. Unrecognised,
     * it left the map visible behind itself and the run had no rule that could close it.
     */
    const val RELIC_EFFECT_RESULT_TITLE = "entry.relic_effect_result.title"
    const val RELIC_EFFECT_RESULT_CLOSE = "entry.relic_effect_result.close"

    val required = setOf(
        TITLE_LOGO,
        TITLE_TAP_PROMPT,
        LOADING_NOTICE,
        LOADING_NOTICE_STANDARD,
        LOADING_PROGRESS,
        DATA_CONNECTING,
        LOADING_INDICATOR,
        ANNOUNCEMENT_HEADER,
        ANNOUNCEMENT_CLOSE,
        HOME_LEVEL,
        HOME_ADVENTURE,
        ADVENTURE_HEADER,
        ADVENTURE_HEADER_STANDARD,
        LABYRINTH_ENTRY,
        DAWN_START,
        DAWN_START_STANDARD,
        DAWN_ACTIVE,
        DAWN_ACTIVE_STANDARD,
        DAWN_TICKET_LABEL,
        DAWN_TICKET_LABEL_STANDARD,
        SELECTION_HEADER,
        SELECTION_HEADER_STANDARD,
        SELECTION_COUNT_NONE,
        SELECTION_COUNT_NONE_STANDARD,
        SELECTION_COUNT_COMPLETE,
        SELECTION_COUNT_COMPLETE_STANDARD,
        INVITE_DISABLED,
        INVITE_DISABLED_STANDARD,
        INVITE_ENABLED,
        INVITE_ENABLED_STANDARD,
        ROLE_REWARD_TITLE,
        ROLE_REWARD_INSTRUCTION,
        ROLE_REWARD_SELECT_BUTTON,
        LINK_CHOICE_TITLE,
        LINK_CHOICE_INSTRUCTION,
        LINK_CHOICE_REMAINING,
        LINK_CHOICE_CARD_SIGNATURE,
        RELIC_CHOICE_INSTRUCTION,
        ITEM_REWARD_TITLE,
        ITEM_REWARD_INSTRUCTION,
        ITEM_REWARD_CLOSE,
        RELIC_EFFECT_RESULT_TITLE,
        RELIC_EFFECT_RESULT_CLOSE,
        SHOP_TITLE,
        SHOP_INSTRUCTION,
        SHOP_CLOSE,
        SHOP_BUY_BUTTON,
        SHOP_REFRESH_BUTTON,
        SHOP_PURCHASE_CONFIRMATION_TITLE,
        SHOP_PURCHASE_COMPLETE_TITLE,
        SHOP_EXIT_CONFIRMATION_TITLE,
        SHOP_EXIT_CONFIRM_BUTTON,
        JOINED_HEADER,
        JOINED_HEADER_STANDARD,
        JOINED_CLOSE,
        JOINED_CLOSE_STANDARD,
        NODE_HEADER,
        NODE_HEADER_STANDARD,
        NODE_CHARACTERS,
        NODE_CHARACTERS_STANDARD,
        NODE_RELICS,
        NODE_RELICS_STANDARD,
        NODE_RETREAT,
        NODE_RETREAT_STANDARD,
        NODE_RETURN,
        NODE_RETURN_STANDARD,
        BATTLE_CHALLENGE_HEADER_NORMAL,
        BATTLE_CHALLENGE_SUFFIX_NORMAL,
        BATTLE_CHALLENGE_SUFFIX_EXTREME,
        BATTLE_CHALLENGE_BUTTON,
        BATTLE_CHALLENGE_VIEW_MAP_BUTTON,
        BATTLE_TEAM_HEADER,
        BATTLE_TEAM_FILTER_BAR,
        BATTLE_TEAM_CURRENT_MEMBERS_SUMMARY,
        BATTLE_TEAM_CANCEL_BUTTON,
        BATTLE_TEAM_START_BUTTON,
        BATTLE_TEAM_SPECIAL_EQUIPMENT_BUTTON,
        SPECIAL_EQUIPMENT_DIALOG_ANCHOR,
        SPECIAL_EQUIPMENT_DIALOG_TITLE,
        SPECIAL_EQUIPMENT_AUTO_BUTTON,
        SPECIAL_EQUIPMENT_EQUIP_CONFIRM_ENABLED,
        SPECIAL_EQUIPMENT_EQUIP_CONFIRM_DISABLED,
        SPECIAL_EQUIPMENT_AUTO_DIALOG_ANCHOR,
        SPECIAL_EQUIPMENT_AUTO_DIALOG_CONFIRM_BUTTON,
        SESSION_ERROR_TITLE,
        SESSION_RETURN_TITLE,
        SESSION_DATE_CHANGE_TITLE,
        SESSION_DATE_CHANGE_CONFIRM,
        BATTLE_IN_PROGRESS_MENU_BUTTON,
        BATTLE_RESULT_REWARD_BANNER,
        BATTLE_RESULT_NEXT_BUTTON,
        RUN_RESULT_LOGO,
        RUN_RESULT_CLOSE_BUTTON,
    )

    /** Optional anchors are loaded only when a resource pack provides them. */
    val optional = setOf(
        EVENT_CHOICE_TITLE,
        EVENT_CHOICE_INSTRUCTION,
        EVENT_CHOICE_OPTION,
        EVENT_SINGLE_CHOICE_TRIGGER_TITLE,
        EVENT_SINGLE_CHOICE_SELECT_BUTTON,
        EVENT_ANIMATION_TITLE,
        EVENT_ANIMATION_SKIP,
        RUN_CLEAR_CONGRATULATIONS_TITLE,
        RUN_CLEAR_CHARACTER_SUMMARY_TITLE,
        RUN_CLEAR_NEXT_BUTTON,
        RUN_CLEAR_REWARD_ANIMATION_TITLE,
        RUN_CLEAR_CHEST_ANIMATION_TITLE,
        RUN_CLEAR_CHEST_RESULT_TITLE,
        RUN_CLEAR_CHEST_CONFIRM_BUTTON,
        BATTLE_RESULT_BOSS_SUMMARY_NEXT_BUTTON,
    )
}

/**
 * INITIAL_CHARACTER_SELECTION is shared by the fresh opening roster and later role-reward
 * three-choice pages. The opening roster owns the frame whenever its own persistent shell is
 * visible, even if role-reward title/instruction templates spuriously match the same frame.
 */
internal fun labyrinthOpeningRosterOwnsInitialSelection(
    anchorScores: LabyrinthAnchorScores,
    minimumScore: Double = 0.45,
): Boolean {
    val header = maxOf(
        anchorScores[EntryAnchorId.SELECTION_HEADER],
        anchorScores[EntryAnchorId.SELECTION_HEADER_STANDARD],
    )
    val invite = maxOf(
        anchorScores[EntryAnchorId.INVITE_DISABLED],
        anchorScores[EntryAnchorId.INVITE_DISABLED_STANDARD],
        anchorScores[EntryAnchorId.INVITE_ENABLED],
        anchorScores[EntryAnchorId.INVITE_ENABLED_STANDARD],
    )
    val count = maxOf(
        anchorScores[EntryAnchorId.SELECTION_COUNT_NONE],
        anchorScores[EntryAnchorId.SELECTION_COUNT_NONE_STANDARD],
        anchorScores[EntryAnchorId.SELECTION_COUNT_COMPLETE],
        anchorScores[EntryAnchorId.SELECTION_COUNT_COMPLETE_STANDARD],
    )
    return header >= minimumScore && maxOf(invite, count) >= minimumScore
}

internal fun labyrinthRoleRewardOwnsInitialSelection(
    anchorScores: LabyrinthAnchorScores,
    minimumScore: Double = 0.45,
): Boolean = !labyrinthOpeningRosterOwnsInitialSelection(anchorScores, minimumScore) &&
    minOf(
        anchorScores[EntryAnchorId.ROLE_REWARD_TITLE],
        anchorScores[EntryAnchorId.ROLE_REWARD_INSTRUCTION],
    ) >= minimumScore

data class EntryReferenceSize(val width: Int, val height: Int) {
    init {
        require(width > 0 && height > 0)
    }
}

data class EntryReferenceRect(val x: Int, val y: Int, val width: Int, val height: Int) {
    init {
        require(x >= 0 && y >= 0 && width > 0 && height > 0)
    }
}

enum class EntryReferenceMapping {
    COVER,
    FIT,
}

@Serializable
data class EntryPixelRect(val left: Int, val top: Int, val width: Int, val height: Int) {
    init {
        require(left >= 0 && top >= 0 && width > 0 && height > 0)
    }
}

data class EntryAnchorDefinition(
    val id: String,
    val referenceSize: EntryReferenceSize,
    val referenceRect: EntryReferenceRect,
    val mapping: EntryReferenceMapping = EntryReferenceMapping.COVER,
)

data class LabyrinthEntryTemplateSet(val values: Map<String, PixelImage>) {
    init {
        require(values.keys.containsAll(EntryAnchorId.required)) {
            "Missing entry templates: ${EntryAnchorId.required - values.keys}"
        }
    }

    // The top 18 of 75 reference rows show merchandise behind the exit dialog.
    // Mask before scaling so both observers ignore that strip and its gradient edge.
    private val exitTitle = values[EntryAnchorId.SHOP_EXIT_CONFIRMATION_TITLE]?.let { image ->
        val pixels = image.pixels.copyOf()
        pixels.fill(0, 0, image.width * (image.height * 18 / 75))
        PixelImage(image.width, image.height, pixels)
    }

    internal fun matchingTemplate(id: String): PixelImage? =
        if (id == EntryAnchorId.SHOP_EXIT_CONFIRMATION_TITLE) exitTitle else values[id]

    operator fun get(id: String): PixelImage = requireNotNull(values[id]) { "Missing entry template: $id" }
}

@Serializable
data class LabyrinthEntryFrameResult(
    val observation: LabyrinthEntryPageObservation,
    val matchedFeatures: List<String>,
    val elapsedMillis: Long,
    val anchorMatches: Map<String, EntryAnchorMatch> = emptyMap(),
    val nodeClassifications: List<NodeClassification> = emptyList(),
    val characterMatches: List<LabyrinthCharacterMatch> = emptyList(),
    val openingCharacterMatches: List<LabyrinthBattleCharacterMatch> = emptyList(),
    val openingCharacterSelection: LabyrinthBattleTeamObservation? = null,
    val battleTeamSelection: LabyrinthBattleTeamObservation? = null,
    val linkChoiceSelection: LabyrinthLinkChoiceObservation? = null,
    val relicChoiceSelection: LabyrinthRelicChoiceObservation? = null,
    val relicEvidenceVersion: Long = 0,
    val eventChoiceSelection: LabyrinthEventChoiceObservation? = null,
    val eventOcrDiagnostics: LabyrinthEventOcrDiagnostics? = null,
    val nodeRelicStackObservation: LabyrinthNodeRelicStackObservation? = null,
    val mapHudObservation: LabyrinthMapHudObservation? = null,
    val relicDetailObservation: LabyrinthRelicDetailObservation? = null,
    val relicRewardObservation: LabyrinthRelicRewardObservation? = null,
    val shopObservation: LabyrinthShopObservation? = null,
    val nodeMoveConfirmation: LabyrinthNodeMoveConfirmationObservation? = null,
    val battleFailure: LabyrinthBattleFailureObservation? = null,
    /** 结束确认 dialog over the failure page; non-null only while such a dialog is open. */
    val battleEndConfirmation: LabyrinthBattleEndConfirmationObservation? = null,
    val exChallenge: LabyrinthExChallengeObservation? = null,
    val exEncounter: LabyrinthExEncounterObservation? = null,
    /**
     * 「特别装备」两弹窗与编组页入口的观测。stage 为 null 表示本帧不是特别装备弹窗；整体为
     * null 表示这一帧既不是特别装备弹窗、也没在编组页上（上层据此知道「与特别装备无关」）。
     */
    val specialEquipment: LabyrinthSpecialEquipmentObservation? = null,
    /** The shared bottom button is only a character-detail close after title verification. */
    @Transient val characterDetailConfirmRect: EntryPixelRect? = null,
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val stageMillis: Map<String, Long> = emptyMap(),
    val nodeSearchMode: String = "none",
    /** Candidate windows the node classifier scored on this frame; 0 when no node scan ran. */
    val nodeSearchWindowCount: Int = 0,
    /** Explicit current-frame proof; no implicit trust from a search mode or cached windows. */
    val nodeEvidenceSource: com.landosol.toolbox.labyrinth.node.NodeFrameEvidenceSource =
        com.landosol.toolbox.labyrinth.node.NodeFrameEvidenceSource.NONE,
    val nodeRevalidationCount: Int = 0,
    /** Pixel-only map viewport signature, independent from successful node classification. */
    val nodeViewportSignature: String = "",
    @Transient val nodeViewportPixels: com.landosol.toolbox.labyrinth.node.NodeViewportPixels? = null,
    val finalBossPlatforms: List<FinalBossPlatformMatch> = emptyList(),
    val finalBossPlatformCandidates: List<FinalBossPlatformMatch> = emptyList(),
    val runResultScore: Long? = null,
    /** Quantized top-HUD digest sampled only on BATTLE_IN_PROGRESS frames for stall/progress bounds. */
    val battleHudDigest: Long? = null,
    /** Dual-OCR semantic refresh/exit evidence, separate from legacy shop dialog classification. */
    @Serializable(with = ShopRefreshDialogSerializer::class)
    val shopRefreshDialog: LabyrinthShopRefreshDialog? = null,
    /** Exact request context, attached by the session after recognition; diagnostic only. */
    val initial1088RefinementContext: com.landosol.toolbox.labyrinth.LabyrinthInitial1088RefinementContext? = null,
    /** Pre-home entry redundancy OCR observation (download prompts, popups, cutscenes); null outside entry. */
    val entryRedundancy: LabyrinthEntryRedundancyObservation? = null,
)

/** Keeps the dialog's IPC shape alongside the frame serializer. */
@Serializable
@SerialName("LabyrinthShopRefreshDialog")
private data class ShopRefreshDialogWire(
    val kind: LabyrinthShopRefreshDialogKind = LabyrinthShopRefreshDialogKind.UNKNOWN,
    val fee: Int? = null,
    val confirmed: Boolean = false,
    val text: String? = null,
    val evidenceId: Long? = null,
    val capturedAtMillis: Long = Long.MIN_VALUE,
    val isErrorPrompt: Boolean = false,
)

private object ShopRefreshDialogSerializer : KSerializer<LabyrinthShopRefreshDialog> {
    private val wire = ShopRefreshDialogWire.serializer()
    override val descriptor = wire.descriptor

    override fun serialize(encoder: Encoder, value: LabyrinthShopRefreshDialog) {
        val (kind, fee, confirmed, text, evidenceId, capturedAtMillis, isErrorPrompt) = value
        wire.serialize(encoder, ShopRefreshDialogWire(kind, fee, confirmed, text, evidenceId, capturedAtMillis, isErrorPrompt))
    }

    override fun deserialize(decoder: Decoder): LabyrinthShopRefreshDialog {
        val (kind, fee, confirmed, text, evidenceId, capturedAtMillis, isErrorPrompt) = wire.deserialize(decoder)
        return LabyrinthShopRefreshDialog(kind, fee, confirmed, text, evidenceId, capturedAtMillis, isErrorPrompt)
    }
}

@Serializable
data class EntryAnchorMatch(
    val score: Double,
    val rect: EntryPixelRect,
)

/** Measures every stable entry-flow anchor but never produces an action. */
/** [LabyrinthEntryFrameResult.nodeSearchMode] of a node-page frame whose map scan was skipped. */
const val NODE_SEARCH_MODE_DEFERRED = "deferred"

class LabyrinthEntryFrameProcessor(
    private val templates: LabyrinthEntryTemplateSet,
    private val classifier: LabyrinthEntryPageClassifier = LabyrinthEntryPageClassifier(),
    private val matcher: GradientTemplateMatcher = GradientTemplateMatcher(),
    /**
     * Borrows the luminance/gradient maps that [matcher] prepares for the page anchors, so the
     * map-node scan does not build a second full-frame map for an identical answer. Only the
     * frame features are shared; the classifier keeps its own, more coarsely sampled matcher.
     */
    private val nodeClassifier: LabyrinthNodeClassifier = LabyrinthNodeClassifier(sharedFrameFeatures = matcher),
    private val nodeTemplates: NodeTemplateSet = NodeTemplateSet(emptyMap()),
    private val characterRecognizer: LabyrinthCharacterRecognizer = LabyrinthCharacterRecognizer(),
    private val battleTeamRecognizer: LabyrinthBattleTeamRecognizer = LabyrinthBattleTeamRecognizer(),
    private val linkChoiceRecognizer: LabyrinthLinkChoiceRecognizer = LabyrinthLinkChoiceRecognizer(),
    private val relicChoiceRecognizer: LabyrinthRelicRecognizer = LabyrinthRelicRecognizer(),
    private val shopRecognizer: LabyrinthShopRecognizer = LabyrinthShopRecognizer(),
    private val nodeMoveConfirmationDetector: LabyrinthNodeMoveConfirmationDetector =
        LabyrinthNodeMoveConfirmationDetector(),
    private val battleFailureDetector: LabyrinthBattleFailureDetector = LabyrinthBattleFailureDetector(),
    private val battleEndConfirmationDetector: LabyrinthBattleEndConfirmationDetector =
        LabyrinthBattleEndConfirmationDetector(),
    private val exChallengeDetector: LabyrinthExChallengeDetector = LabyrinthExChallengeDetector(),
    /** 「特别装备」两弹窗与编组页入口；只读锚点分数与两个固定 ROI，不产生动作。 */
    private val specialEquipmentRecognizer: LabyrinthSpecialEquipmentRecognizer =
        LabyrinthSpecialEquipmentRecognizer(),
    private val finalBossOnly: () -> Boolean = { false },
    private val nodeSearchHint: () -> NodeSearchHint? = { null },
    /** Roles this run has acquired; the only ones a team page can show. Empty means "unknown". */
    private val rosterCharacterIds: () -> Set<String> = { emptySet() },
    private val committedBossCharacterIds: () -> Set<String> = { emptySet() },
    /**
     * Whether a map-node scan can be consumed right now. Before the route session exists the
     * session cannot bind or act on any classification, so the scan is pure waste; on a slow host
     * that wasted first frame took 49 s in the 2026-09-15 20:58 bundle.
     */
    private val nodeScanRequested: () -> Boolean = { true },
    /**
     * Whether the session would act on a map-node scan produced right now. False while the session
     * is only waiting: for the map to settle after a popup close, or for the game to leave the map
     * after a confirmed node tap. Those frames are returned unread — the session bails out before
     * it touches the classifications — yet each one still paid for a scan. In the 2026-09-20
     * 22:52 bundle that was 42 of 55 node frames and 75 s of the 130 s node budget: a run whose
     * ten hops each waited ~2 s for the map to settle spent 4-8 s per hop scanning frames it had
     * already decided to ignore.
     *
     * A deferred frame keeps every cheap, page-level result (page state, dialogs, anchors); only
     * the node classification is skipped and the classifier's viewport tracking is preserved, so
     * the first consumed frame still benefits from a stable-viewport fast path.
     */
    private val nodeScanConsumable: () -> Boolean = { true },
    /**
     * Entry templates already scaled to each definition's rect for one concrete capture size,
     * or null to keep the original per-score mapping.
     *
     * Built once at session start (see [EntryTemplatePrescaler]). Scoring with a template whose
     * size equals its rect turns [GradientTemplateMatcher]'s coordinate mapping into the identity,
     * which is what a non-1920x1080 capture needs; a table whose size does not match the frame is
     * ignored rather than used, so a stale copy can never be scored.
     */
    private val preScaledTemplates: PreScaledEntryTemplates? = null,
    /** Route context distinguishes real opening from the event/shop picker with the same shell. */
    private val allowInitial1088GeometryRefinement: () -> Boolean = { false },
) {
    private val finalBossPlatformLocator = FinalBossPlatformLocator(
        nodeTemplates.templates["node.boss.platform"],
    )
    fun process(
        frame: PixelImage,
        deferRoleRewardPortraits: Boolean = false,
        skipJoinedCharacters: Boolean = false,
        precomputedFast: LabyrinthFastFrameObservation? = null,
    ): LabyrinthEntryFrameResult {
        if (frame.width <= frame.height) return unsupportedOrientation(frame)
        val reusableFast = precomputedFast?.takeIf {
            it.anchorScores != null && it.width == frame.width && it.height == frame.height
        }
        // The frame-wide luminance/gradient maps cost one pass over the frame and are then read by
        // every anchor score below and by the map-node/relic scans. When T2 already measured the
        // exact same physical frame's page anchors and modals, defer prepareFrame() lazily so
        // non-node/non-relic pages pay zero full-frame gradient work on T3.
        try {
            if (reusableFast == null) matcher.prepareFrame(frame)
            return processPrepared(frame, deferRoleRewardPortraits, skipJoinedCharacters, reusableFast)
        } finally {
            matcher.clearPreparedFrame()
        }
    }

    private fun processPrepared(
        frame: PixelImage,
        deferRoleRewardPortraits: Boolean,
        skipJoinedCharacters: Boolean,
        reusableFast: LabyrinthFastFrameObservation?,
    ): LabyrinthEntryFrameResult {
        fun ensurePreparedFrame() {
            if (!matcher.hasPreparedFrame(frame)) matcher.prepareFrame(frame)
        }
        lateinit var observation: LabyrinthEntryPageObservation
        var matchedFeatures = emptyList<String>()
        var anchorMatches = emptyMap<String, EntryAnchorMatch>()
        var nodeClassifications = emptyList<NodeClassification>()
        var finalBossPlatforms = emptyList<FinalBossPlatformMatch>()
        var finalBossPlatformCandidates = emptyList<FinalBossPlatformMatch>()
        var characterMatches = emptyList<LabyrinthCharacterMatch>()
        var openingCharacterMatches = emptyList<LabyrinthBattleCharacterMatch>()
        var openingCharacterSelection: LabyrinthBattleTeamObservation? = null
        var battleTeamSelection: LabyrinthBattleTeamObservation? = null
        var linkChoiceSelection: LabyrinthLinkChoiceObservation? = null
        var relicChoiceSelection: LabyrinthRelicChoiceObservation? = null
        var shopObservation: LabyrinthShopObservation? = null
        var nodeMoveConfirmation: LabyrinthNodeMoveConfirmationObservation? = null
        var battleFailure: LabyrinthBattleFailureObservation? = null
        var battleEndConfirmation: LabyrinthBattleEndConfirmationObservation? = null
        var exChallenge: LabyrinthExChallengeObservation? = null
        var specialEquipment: LabyrinthSpecialEquipmentObservation? = null
        var nodesNanos = 0L
        var bossPlatformNanos = 0L
        var battleTeamNanos = 0L
        var nodeSearchMode = "none"
        var nodeSearchWindowCount = 0
        var nodeEvidenceSource = com.landosol.toolbox.labyrinth.node.NodeFrameEvidenceSource.NONE
        var nodeRevalidationCount = 0
        var nodeViewportSignature = ""
        var nodeViewportPixels: com.landosol.toolbox.labyrinth.node.NodeViewportPixels? = null
        var battleHudDigest: Long? = null
        val elapsedNanos = measureNanoTime {
            val anchorScores: LabyrinthAnchorScores
            val scores: Map<String, Double>
            if (reusableFast != null) {
                anchorScores = requireNotNull(reusableFast.anchorScores)
                scores = anchorScores.values
                anchorMatches = reusableFast.anchorMatches
                observation = reusableFast.observation
                battleFailure = reusableFast.battleFailure
                battleEndConfirmation = reusableFast.battleEndConfirmation
                specialEquipment = reusableFast.specialEquipment
                exChallenge = reusableFast.exChallenge
                nodeMoveConfirmation = reusableFast.nodeMoveConfirmation
            } else {
                val measurements = measureLabyrinthEntryAnchors(frame, templates, matcher, preScaledTemplates)
                scores = measurements.mapValues { (_, measurement) -> measurement?.score ?: 0.0 }
                anchorMatches = measurements.mapNotNull { (id, measurement) ->
                    measurement?.let { id to it }
                }.toMap()
                anchorScores = LabyrinthAnchorScores(scores)
                val classified = classifier.classify(anchorScores)
                val resolvedFailure = resolveLabyrinthBattleFailureAndEndConfirmation(
                    frame = frame,
                    classified = classified,
                    anchorScores = anchorScores,
                    battleFailureDetector = battleFailureDetector,
                    battleEndConfirmationDetector = battleEndConfirmationDetector,
                )
                battleFailure = resolvedFailure.first
                battleEndConfirmation = resolvedFailure.second
                observation = battleFailure?.let { failure ->
                    classified.copy(
                        state = LabyrinthEntryPageState.BATTLE_FAILED,
                        confidence = failure.confidence,
                        stateScores = classified.stateScores +
                            (LabyrinthEntryPageState.BATTLE_FAILED to failure.confidence),
                        reason = null,
                    )
                } ?: classified
                // 「特别装备」：先判弹窗2、再判弹窗1（弹窗2 打开时弹窗1 的按钮仍在屏幕上但被压暗，
                // 含弹窗2 的帧不得当作「弹窗1 + 装备确定」解读）。编组页上即使入口按钮没被认出也会
                // 返回观测，好让上层拿到「找不到入口按钮」这一可诊断结论而不是「没有观测」。
                specialEquipment = specialEquipmentRecognizer.recognize(
                    frame = frame,
                    anchorScores = anchorScores,
                    onBattleTeamSelectionPage =
                        observation.state == LabyrinthEntryPageState.BATTLE_TEAM_SELECTION,
                )
                exChallenge = exChallengeDetector.detect(frame, observation.state)
                nodeMoveConfirmation = nodeMoveConfirmationDetector.detect(frame)
            }
            if (
                observation.state == LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION &&
                    labyrinthRoleRewardOwnsInitialSelection(
                        anchorScores = anchorScores,
                        minimumScore = MATCHED_FEATURE_MIN_SCORE,
                    )
            ) {
                characterMatches = if (deferRoleRewardPortraits) characterRecognizer.roleRewardSlots(frame)
                    else characterRecognizer.recognizeRoleRewardChoices(frame)
            } else if (observation.state == LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION) {
                battleTeamNanos = measureNanoTime {
                    openingCharacterSelection = battleTeamRecognizer.recognizeOpening(
                        frame,
                        allowInitial1088GeometryRefinement = allowInitial1088GeometryRefinement() &&
                            labyrinthOpeningRosterOwnsInitialSelection(anchorScores, MATCHED_FEATURE_MIN_SCORE),
                    )
                }
                openingCharacterMatches = openingCharacterSelection?.visibleCharacters.orEmpty()
            }
            if (
                observation.state == LabyrinthEntryPageState.CHARACTER_JOINED &&
                    maxOf(
                        anchorScores[EntryAnchorId.JOINED_HEADER],
                        anchorScores[EntryAnchorId.JOINED_HEADER_STANDARD],
                    ) >= MATCHED_FEATURE_MIN_SCORE &&
                    maxOf(
                        anchorScores[EntryAnchorId.JOINED_CLOSE],
                        anchorScores[EntryAnchorId.JOINED_CLOSE_STANDARD],
                    ) >= MATCHED_FEATURE_MIN_SCORE
            ) {
                val shopBackground = listOf(EntryAnchorId.SHOP_TITLE, EntryAnchorId.SHOP_INSTRUCTION,
                    EntryAnchorId.SHOP_REFRESH_BUTTON, EntryAnchorId.SHOP_CLOSE)
                    .count { anchorScores[it] >= 0.65 } >= 2
                if (!skipJoinedCharacters || shopBackground) {
                    characterMatches = characterRecognizer.recognizeJoinedCharacters(frame)
                }
            }
            if (
                observation.state == LabyrinthEntryPageState.NODE_SELECTION &&
                    // A movement dialog leaves the map visible behind it, so the generic page
                    // classifier can still report NODE_SELECTION. The dialog has priority and
                    // does not need the expensive map-node classification pass.
                    nodeMoveConfirmation == null &&
                    nodeTemplates.templates.isNotEmpty() &&
                    nodeScanRequested()
            ) {
                if (!nodeScanConsumable()) {
                    // The session will not read this frame's classifications, so do not compute
                    // them. Keep the tracker state intact: the map behind a fading popup is the
                    // same map the next consumed frame will see.
                    nodeSearchMode = NODE_SEARCH_MODE_DEFERRED
                } else {
                    nodeViewportSignature = nodeClassifier.viewportSignatureKey(frame)
                    nodeViewportPixels = com.landosol.toolbox.labyrinth.node.NodeViewportPixels.sample(frame)
                    // The two halves of this branch are the same question: is the route's only
                    // remaining destination the final Boss? When it is, the ordinary node scan is
                    // pointless and the platform locator is what produces the click rect. When it is
                    // not, the reverse holds — and the platform locator's result is read by nobody.
                    //
                    // It used to run on every node frame regardless: 2026-09-20 bundle 192445 spent
                    // 25.1 s of 458 s (189 ms per node frame, 8.3% of all recognition) hunting for a
                    // Boss while the run was in area 3. The locator keeps no state across frames, so
                    // skipping it changes nothing but the bill.
                    if (finalBossOnly()) {
                        // Animated scenery must not force an expensive ordinary-node scan; do not
                        // reuse its old viewport evidence either.
                        nodeClassifier.resetTracking()
                        nodeSearchMode = "final-boss-platform"
                        ensurePreparedFrame()
                        bossPlatformNanos = measureNanoTime {
                            finalBossPlatforms = finalBossPlatformLocator.locate(frame, sharedFrameFeatures = matcher)
                            finalBossPlatformCandidates = finalBossPlatformLocator.lastCandidates
                        }
                        nodeEvidenceSource = com.landosol.toolbox.labyrinth.node.NodeFrameEvidenceSource.FINAL_BOSS_PLATFORM
                    } else {
                        ensurePreparedFrame()
                        nodesNanos = measureNanoTime {
                            nodeClassifications = nodeClassifier.classifyMapNodes(
                                frame = frame,
                                templates = nodeTemplates,
                                searchHint = nodeSearchHint(),
                            )
                        }
                        nodeSearchMode = nodeClassifier.lastSearchMode
                        nodeSearchWindowCount = nodeClassifier.lastSearchWindowCount
                        nodeEvidenceSource = nodeClassifier.lastEvidenceSource
                        nodeRevalidationCount = nodeClassifier.lastRevalidationCount
                    }
                }
            } else {
                nodeClassifier.resetTracking()
            }
            if (observation.state == LabyrinthEntryPageState.BATTLE_TEAM_SELECTION) {
                battleTeamNanos = measureNanoTime {
                    battleTeamSelection = battleTeamRecognizer.recognize(
                        frame = frame,
                        rosterCharacterIds = rosterCharacterIds(),
                        committedBossCharacterIds = committedBossCharacterIds(),
                    )
                }
            } else if (
                observation.state != LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION ||
                    openingCharacterSelection == null
            ) {
                battleTeamRecognizer.reset()
            }
            if (observation.state == LabyrinthEntryPageState.LINK_CHOICE) {
                linkChoiceSelection = linkChoiceRecognizer.recognize(frame)
            }
            if (observation.state == LabyrinthEntryPageState.RELIC_CHOICE) {
                ensurePreparedFrame()
                relicChoiceSelection = relicChoiceRecognizer.recognize(frame, sharedFrameFeatures = matcher)
            }
            if (
                observation.state == LabyrinthEntryPageState.SHOP ||
                    observation.state == LabyrinthEntryPageState.SHOP_PURCHASE_CONFIRMATION ||
                    observation.state == LabyrinthEntryPageState.SHOP_PURCHASE_COMPLETE ||
                    observation.state == LabyrinthEntryPageState.SHOP_EXIT_CONFIRMATION
            ) {
                shopObservation = shopRecognizer.recognize(
                    frame = frame,
                    dialogState = observation.state.toShopDialogState(),
                )
            }
            if (observation.state == LabyrinthEntryPageState.BATTLE_IN_PROGRESS) {
                battleHudDigest = computeBattleHudDigest(frame)
            }
            matchedFeatures = scores.entries
                .filter { it.value >= MATCHED_FEATURE_MIN_SCORE }
                .sortedByDescending(Map.Entry<String, Double>::value)
                .map(Map.Entry<String, Double>::key)
                .let { features ->
                    if (battleFailure != null) listOf("battle.failure.visual") + features else features
                }
        }
        return LabyrinthEntryFrameResult(
            observation = observation,
            matchedFeatures = matchedFeatures,
            elapsedMillis = elapsedNanos / 1_000_000,
            // Keep the buckets disjoint: battle-team recognition is the second largest consumer
            // after the node scan (18% of run wall-clock across the 2026-09 bundles) and used to
            // be invisible inside "pageAndOther" together with page classification.
            stageMillis = mapOf("nodes" to nodesNanos / 1_000_000,
                "bossPlatform" to bossPlatformNanos / 1_000_000,
                "battleTeam" to battleTeamNanos / 1_000_000,
                "pageAndOther" to
                    (elapsedNanos - nodesNanos - bossPlatformNanos - battleTeamNanos) / 1_000_000),
            nodeSearchMode = nodeSearchMode,
            nodeSearchWindowCount = nodeSearchWindowCount,
            nodeEvidenceSource = nodeEvidenceSource,
            nodeRevalidationCount = nodeRevalidationCount,
            nodeViewportSignature = nodeViewportSignature,
            nodeViewportPixels = nodeViewportPixels,
            anchorMatches = anchorMatches,
            nodeClassifications = nodeClassifications,
            finalBossPlatforms = finalBossPlatforms,
            finalBossPlatformCandidates = finalBossPlatformCandidates,
            characterMatches = characterMatches,
            openingCharacterMatches = openingCharacterMatches,
            openingCharacterSelection = openingCharacterSelection,
            battleTeamSelection = battleTeamSelection,
            linkChoiceSelection = linkChoiceSelection,
            relicChoiceSelection = relicChoiceSelection,
            shopObservation = shopObservation,
            nodeMoveConfirmation = nodeMoveConfirmation,
            battleFailure = battleFailure,
            battleEndConfirmation = battleEndConfirmation,
            exChallenge = exChallenge,
            specialEquipment = specialEquipment,
            frameWidth = frame.width,
            frameHeight = frame.height,
            battleHudDigest = battleHudDigest,
        )
    }

    private fun unsupportedOrientation(frame: PixelImage): LabyrinthEntryFrameResult {
        val scores = LabyrinthAnchorScores(EntryAnchorId.required.associateWith { 0.0 })
        return LabyrinthEntryFrameResult(
            observation = LabyrinthEntryPageObservation(
                state = LabyrinthEntryPageState.UNKNOWN,
                confidence = 0.0,
                stateScores = emptyMap(),
                anchorScores = scores,
                reason = "entry-frame-not-landscape",
            ),
            matchedFeatures = emptyList(),
            elapsedMillis = 0,
            anchorMatches = emptyMap(),
            shopObservation = null,
            frameWidth = frame.width,
            frameHeight = frame.height,
        )
    }

    internal companion object {
        const val MATCHED_FEATURE_MIN_SCORE = 0.45
        val WIDE_REFERENCE = EntryReferenceSize(2780, 1264)
        val STANDARD_REFERENCE = EntryReferenceSize(1920, 1080)
        /** Covers Boss/enemy HP bar and battle countdown timer to the left of the MENU button. */
        val BATTLE_HUD_REFERENCE_RECT = EntryReferenceRect(240, 24, 1440, 84)

        fun wide(id: String, x: Int, y: Int, width: Int, height: Int) =
            EntryAnchorDefinition(id, WIDE_REFERENCE, EntryReferenceRect(x, y, width, height))

        fun standard(id: String, x: Int, y: Int, width: Int, height: Int) =
            EntryAnchorDefinition(
                id,
                STANDARD_REFERENCE,
                EntryReferenceRect(x, y, width, height),
                EntryReferenceMapping.FIT,
            )

        val DEFINITIONS = listOf(
            wide(EntryAnchorId.TITLE_LOGO, 952, 754, 847, 323),
            wide(EntryAnchorId.TITLE_TAP_PROMPT, 1152, 1129, 478, 70),
            standard(EntryAnchorId.TITLE_LOGO, 586, 644, 723, 276),
            standard(EntryAnchorId.TITLE_TAP_PROMPT, 757, 965, 408, 59),
            wide(EntryAnchorId.LOADING_NOTICE, 1089, 1118, 455, 43),
            standard(EntryAnchorId.LOADING_NOTICE_STANDARD, 704, 947, 410, 45),
            wide(EntryAnchorId.LOADING_PROGRESS, 897, 1160, 997, 35),
            wide(EntryAnchorId.DATA_CONNECTING, 2142, 55, 426, 65),
            wide(EntryAnchorId.LOADING_INDICATOR, 2194, 1115, 178, 72),
            wide(EntryAnchorId.ANNOUNCEMENT_HEADER, 311, 61, 2157, 175),
            wide(EntryAnchorId.ANNOUNCEMENT_CLOSE, 1162, 1059, 475, 132),
            standard(EntryAnchorId.HOME_LEVEL, 40, 53, 99, 35),
            standard(EntryAnchorId.HOME_ADVENTURE, 1013, 940, 129, 134),
            wide(EntryAnchorId.HOME_LEVEL, 68, 62, 114, 40),
            wide(EntryAnchorId.HOME_ADVENTURE, 1453, 1102, 148, 154),
            wide(EntryAnchorId.ADVENTURE_HEADER, 120, 15, 420, 115),
            standard(EntryAnchorId.ADVENTURE_HEADER_STANDARD, 0, 0, 294, 110),
            wide(EntryAnchorId.ADVENTURE_HEADER_STANDARD, 23, 2, 338, 126),
            wide(EntryAnchorId.LABYRINTH_ENTRY, 2304, 988, 223, 56),
            standard(EntryAnchorId.LABYRINTH_ENTRY, 1640, 840, 190, 55),
            wide(EntryAnchorId.LABYRINTH_ENTRY, 2431, 988, 223, 56),
            wide(EntryAnchorId.DAWN_START, 1694, 673, 140, 68),
            standard(EntryAnchorId.DAWN_START_STANDARD, 1118, 578, 130, 58),
            wide(EntryAnchorId.DAWN_START, 1826, 677, 127, 62),
            wide(EntryAnchorId.DAWN_ACTIVE, 1698, 619, 118, 48),
            standard(EntryAnchorId.DAWN_ACTIVE_STANDARD, 1114, 528, 126, 45),
            wide(EntryAnchorId.DAWN_ACTIVE, 1828, 620, 110, 45),
            wide(EntryAnchorId.DAWN_TICKET_LABEL, 1540, 765, 314, 47),
            standard(EntryAnchorId.DAWN_TICKET_LABEL_STANDARD, 989, 655, 266, 45),
            wide(EntryAnchorId.DAWN_TICKET_LABEL, 1672, 767, 285, 43),
            wide(EntryAnchorId.SELECTION_HEADER, 325, 58, 2249, 86),
            standard(EntryAnchorId.SELECTION_HEADER_STANDARD, 50, 55, 1820, 65),
            wide(EntryAnchorId.SELECTION_COUNT_NONE, 2065, 158, 376, 56),
            standard(EntryAnchorId.SELECTION_COUNT_NONE_STANDARD, 1534, 137, 321, 50),
            wide(EntryAnchorId.SELECTION_COUNT_COMPLETE, 2063, 161, 372, 47),
            standard(EntryAnchorId.SELECTION_COUNT_COMPLETE_STANDARD, 1534, 137, 321, 50),
            wide(EntryAnchorId.INVITE_DISABLED, 1941, 1052, 482, 117),
            standard(EntryAnchorId.INVITE_DISABLED_STANDARD, 1427, 899, 415, 95),
            wide(EntryAnchorId.INVITE_ENABLED, 1938, 1051, 467, 119),
            standard(EntryAnchorId.INVITE_ENABLED_STANDARD, 1427, 899, 415, 95),
            standard(EntryAnchorId.ROLE_REWARD_TITLE, 680, 35, 580, 120),
            standard(EntryAnchorId.ROLE_REWARD_INSTRUCTION, 680, 150, 570, 75),
            standard(EntryAnchorId.ROLE_REWARD_SELECT_BUTTON, 260, 810, 290, 155),
            standard(EntryAnchorId.ROLE_REWARD_SELECT_BUTTON, 815, 810, 290, 155),
            standard(EntryAnchorId.ROLE_REWARD_SELECT_BUTTON, 1370, 810, 290, 155),
            standard(EntryAnchorId.EVENT_CHOICE_TITLE, 635, 40, 650, 110),
            standard(EntryAnchorId.EVENT_CHOICE_INSTRUCTION, 650, 135, 620, 90),
            standard(EntryAnchorId.EVENT_CHOICE_OPTION, 260, 810, 1400, 155),
            // Current one-choice event popup (for example "发现了钓鱼地点！").  Keep these
            // deliberately tight so the underlying node-map controls cannot impersonate the
            // event layer while its translucent backdrop remains visible.
            standard(EntryAnchorId.EVENT_SINGLE_CHOICE_TRIGGER_TITLE, 720, 35, 480, 120),
            standard(EntryAnchorId.EVENT_SINGLE_CHOICE_SELECT_BUTTON, 820, 805, 295, 145),
            // The same select-button artwork is used by the two-choice event overlay.
            standard(EntryAnchorId.EVENT_SINGLE_CHOICE_SELECT_BUTTON, 545, 805, 295, 145),
            standard(EntryAnchorId.EVENT_SINGLE_CHOICE_SELECT_BUTTON, 1100, 805, 295, 145),
            standard(EntryAnchorId.EVENT_ANIMATION_TITLE, 650, 80, 620, 120),
            standard(EntryAnchorId.EVENT_ANIMATION_SKIP, 760, 850, 400, 120),
            standard(EntryAnchorId.LINK_CHOICE_TITLE, 635, 40, 650, 110),
            standard(EntryAnchorId.LINK_CHOICE_INSTRUCTION, 650, 135, 620, 90),
            standard(EntryAnchorId.LINK_CHOICE_REMAINING, 845, 210, 230, 70),
            standard(EntryAnchorId.LINK_CHOICE_CARD_SIGNATURE, 330, 385, 160, 190),
            standard(EntryAnchorId.RELIC_CHOICE_INSTRUCTION, 650, 135, 620, 90),
            standard(EntryAnchorId.ITEM_REWARD_TITLE, 760, 50, 400, 75),
            standard(EntryAnchorId.ITEM_REWARD_INSTRUCTION, 800, 130, 360, 70),
            standard(EntryAnchorId.ITEM_REWARD_CLOSE, 745, 895, 430, 140),
            standard(EntryAnchorId.SHOP_TITLE, 850, 50, 220, 75),
            standard(EntryAnchorId.SHOP_INSTRUCTION, 700, 130, 520, 75),
            standard(EntryAnchorId.SHOP_CLOSE, 1420, 900, 430, 115),
            standard(EntryAnchorId.SHOP_BUY_BUTTON, 350, 480, 290, 90),
            standard(EntryAnchorId.SHOP_REFRESH_BUTTON, 500, 930, 350, 85),
            // Older recorded shop footage places this modal title at y=125, while the
            // current 1920x1080 client renders the same title 8 px lower. Keep both fixed
            // candidates instead of widening the ROI (which would rescale the template).
            standard(EntryAnchorId.SHOP_PURCHASE_CONFIRMATION_TITLE, 750, 125, 420, 75),
            standard(EntryAnchorId.SHOP_PURCHASE_CONFIRMATION_TITLE, 750, 133, 420, 75),
            standard(EntryAnchorId.SHOP_PURCHASE_COMPLETE_TITLE, 750, 258, 420, 75),
            standard(EntryAnchorId.SHOP_EXIT_CONFIRMATION_TITLE, 750, 240, 420, 75),
            standard(EntryAnchorId.SHOP_EXIT_CONFIRM_BUTTON, 980, 706, 400, 80),
            // Current purchase-confirmation modal renders the same blue "确认" button lower.
            // Keep both fixed geometries and let the stronger template match win.
            standard(EntryAnchorId.SHOP_EXIT_CONFIRM_BUTTON, 979, 832, 400, 80),
            wide(EntryAnchorId.JOINED_HEADER, 1282, 176, 212, 62),
            standard(EntryAnchorId.JOINED_HEADER_STANDARD, 855, 145, 210, 55),
            wide(EntryAnchorId.JOINED_CLOSE, 1326, 988, 122, 61),
            standard(EntryAnchorId.JOINED_CLOSE_STANDARD, 900, 840, 120, 60),
            wide(EntryAnchorId.NODE_HEADER, 183, 41, 393, 73),
            standard(EntryAnchorId.NODE_HEADER_STANDARD, 120, 25, 295, 70),
            wide(EntryAnchorId.NODE_CHARACTERS, 216, 1100, 72, 125),
            standard(EntryAnchorId.NODE_CHARACTERS_STANDARD, 37, 927, 115, 126),
            wide(EntryAnchorId.NODE_RELICS, 354, 1108, 123, 111),
            standard(EntryAnchorId.NODE_RELICS_STANDARD, 170, 927, 135, 126),
            wide(EntryAnchorId.NODE_RETREAT, 1815, 1109, 247, 76),
            standard(EntryAnchorId.NODE_RETREAT_STANDARD, 1200, 928, 323, 95),
            wide(EntryAnchorId.NODE_RETURN, 2222, 1100, 242, 84),
            standard(EntryAnchorId.NODE_RETURN_STANDARD, 1550, 928, 320, 95),
            standard(EntryAnchorId.BATTLE_CHALLENGE_HEADER_NORMAL, 60, 60, 620, 100),
            standard(EntryAnchorId.BATTLE_CHALLENGE_SUFFIX_NORMAL, 305, 85, 135, 60),
            standard(EntryAnchorId.BATTLE_CHALLENGE_SUFFIX_EXTREME, 305, 85, 135, 60),
            standard(EntryAnchorId.BATTLE_CHALLENGE_SUFFIX_EXTREME_ALT, 305, 85, 135, 60),
            standard(EntryAnchorId.BATTLE_CHALLENGE_VIEW_MAP_BUTTON, 975, 850, 440, 125),
            standard(EntryAnchorId.BATTLE_CHALLENGE_BUTTON, 1420, 850, 440, 125),
            standard(EntryAnchorId.BATTLE_TEAM_HEADER, 40, 35, 1840, 90),
            standard(EntryAnchorId.BATTLE_TEAM_FILTER_BAR, 70, 140, 1040, 80),
            standard(EntryAnchorId.BATTLE_TEAM_CURRENT_MEMBERS_SUMMARY, 75, 748, 1100, 60),
            standard(EntryAnchorId.BATTLE_TEAM_CANCEL_BUTTON, 1285, 850, 270, 110),
            standard(EntryAnchorId.BATTLE_TEAM_START_BUTTON, 1565, 850, 270, 110),
            // 未搜索到该角色 notice, centred in the empty roster area (2026-09-18 screenshot).
            standard(EntryAnchorId.BATTLE_TEAM_ROSTER_EMPTY_NOTICE, 802, 527, 297, 38),
 // 特别装备：入口几何量自基准图 team-homare-eriko-20261002.png，两个弹窗量自 1920x1080 实机帧；
 // 几何、参考系与两态实测值见 213bad3:android/docs/special-equipment.md（本机逐帧标定记录不入库）。
 // 两个「装备确定」模板共用同一 ROI —— 不可点击态只是同一按钮被压暗，
            // 形状不变，只有像素亮度能分开两态。
            standard(EntryAnchorId.BATTLE_TEAM_SPECIAL_EQUIPMENT_BUTTON, 1180, 858, 97, 97),
            standard(EntryAnchorId.SPECIAL_EQUIPMENT_DIALOG_ANCHOR, 46, 42, 50, 58),
            standard(EntryAnchorId.SPECIAL_EQUIPMENT_DIALOG_TITLE, 835, 59, 264, 54),
            standard(EntryAnchorId.SPECIAL_EQUIPMENT_AUTO_BUTTON, 995, 922, 387, 71),
            standard(EntryAnchorId.SPECIAL_EQUIPMENT_EQUIP_CONFIRM_ENABLED, 1428, 917, 396, 81),
            standard(EntryAnchorId.SPECIAL_EQUIPMENT_EQUIP_CONFIRM_DISABLED, 1428, 917, 396, 81),
            standard(EntryAnchorId.SPECIAL_EQUIPMENT_AUTO_DIALOG_ANCHOR, 760, 56, 400, 58),
            standard(EntryAnchorId.SPECIAL_EQUIPMENT_AUTO_DIALOG_CONFIRM_BUTTON, 982, 917, 396, 91),
            // 只框「错误提示」四个字。原先框住整条 948x66 蓝标题（文字仅占 10% 面积），
            // 与商店「购买完毕」的同款蓝条区分不开：实测该模板在购买完毕弹窗上得 0.729，
            // 超过 0.55 的会话门槛，每次购买都被判成掉线。裁到文字后同一张图只有 0.179。
            standard(EntryAnchorId.SESSION_ERROR_TITLE, 859, 272, 200, 44),
            standard(EntryAnchorId.SESSION_RETURN_TITLE, 756, 692, 410, 94),
            standard(EntryAnchorId.SESSION_DATE_CHANGE_TITLE, 790, 258, 340, 70),
            // Current client renders the same date-change title 3 px right/down. Keep both
            // fixed ROIs instead of lowering the semantic threshold: a tiny translation can
            // otherwise collapse the direct template score even though the popup is identical.
            standard(EntryAnchorId.SESSION_DATE_CHANGE_TITLE, 793, 261, 340, 70),
            standard(EntryAnchorId.SESSION_DATE_CHANGE_CONFIRM, 750, 690, 415, 102),
            // Same current-client drift for the date-change confirmation button.
            standard(EntryAnchorId.SESSION_DATE_CHANGE_CONFIRM, 753, 691, 415, 102),
            standard(EntryAnchorId.BATTLE_IN_PROGRESS_MENU_BUTTON, 1700, 36, 192, 50),
            standard(EntryAnchorId.BATTLE_RESULT_REWARD_BANNER, 700, 270, 540, 82),
            standard(EntryAnchorId.BATTLE_RESULT_NEXT_BUTTON, 1452, 946, 388, 92),
            // Current 1920x1080 client Boss settlement pages place the same "下一步" button
            // about 40 px left and 20 px lower, with a slightly wider frame. Keep both fixed
            // candidates instead of widening one ROI so the template is not distorted.
            standard(EntryAnchorId.BATTLE_RESULT_NEXT_BUTTON, 1412, 966, 414, 92),
            // Boss three-team WIN summary uses a visually different blue Next button from the
            // ordinary battle result. Keep a dedicated template/anchor instead of weakening the
            // generic result threshold.
            standard(EntryAnchorId.BATTLE_RESULT_BOSS_SUMMARY_NEXT_BUTTON, 1412, 966, 414, 92),
            standard(EntryAnchorId.RUN_RESULT_LOGO, 768, 68, 380, 104),
            standard(EntryAnchorId.RUN_RESULT_CLOSE_BUTTON, 752, 948, 416, 92),
            standard(EntryAnchorId.RUN_CLEAR_CONGRATULATIONS_TITLE, 430, 280, 1060, 330),
            standard(EntryAnchorId.RUN_CLEAR_CHARACTER_SUMMARY_TITLE, 650, 80, 620, 110),
            standard(EntryAnchorId.RUN_CLEAR_NEXT_BUTTON, 1452, 946, 388, 92),
            standard(EntryAnchorId.RUN_CLEAR_REWARD_ANIMATION_TITLE, 650, 80, 620, 120),
            standard(EntryAnchorId.RUN_CLEAR_CHEST_ANIMATION_TITLE, 650, 80, 620, 120),
            // 宝箱开封结果 title bar: blue band y 60..112 on the 2026-09-17 recording; crop matches this rect exactly.
            standard(EntryAnchorId.RUN_CLEAR_CHEST_RESULT_TITLE, 650, 52, 620, 60),
            // 宝箱开封结果 is a centred modal; its 确认 sits bottom-centre like 获得道具's 关闭.
            standard(EntryAnchorId.RUN_CLEAR_CHEST_CONFIRM_BUTTON, 745, 910, 430, 110),
            // 我的主页 tab on the labyrinth home bottom bar (2026-09-17 recording t10.5). The
            // selected 冒险 tab is not used: tapping the active tab makes no server request.
            standard(EntryAnchorId.DAWN_HOME_MY_HOME_TAB, 85, 945, 175, 125),
            // 迷宫遗物效果 popup (迷宫大师 opening relic). Same modal shell as 获得道具, but the
            // title and the two-line instruction differ; the close button is shared.
            standard(EntryAnchorId.RELIC_EFFECT_TITLE, 760, 50, 400, 75),
            // Shared fixed second line only: excludes the effect-source name for every guild.
            standard(EntryAnchorId.RELIC_EFFECT_INSTRUCTION, 819, 186, 264, 36),
            // Centred dialog: both rects are centred on x=960, measured off the 2026-09-22 report.
            standard(EntryAnchorId.RELIC_EFFECT_RESULT_TITLE, 810, 262, 300, 62),
            standard(EntryAnchorId.RELIC_EFFECT_RESULT_CLOSE, 750, 690, 415, 102),
        )
        val DEFINITIONS_BY_ID = DEFINITIONS.groupBy(EntryAnchorDefinition::id)
    }
}

internal fun computeBattleHudDigest(frame: PixelImage): Long? {
    val rect = ReferenceFitMapper.map(
        frameWidth = frame.width,
        frameHeight = frame.height,
        referenceSize = LabyrinthEntryFrameProcessor.STANDARD_REFERENCE,
        referenceRect = LabyrinthEntryFrameProcessor.BATTLE_HUD_REFERENCE_RECT,
    ) ?: return null
    val cols = 24
    val rows = 6
    var hash = -3750763034362895579L
    for (row in 0 until rows) {
        val y = rect.top + ((row * 2 + 1) * rect.height) / (rows * 2)
        val rowOffset = y * frame.width
        for (col in 0 until cols) {
            val x = rect.left + ((col * 2 + 1) * rect.width) / (cols * 2)
            val argb = frame.pixels[rowOffset + x]
            val quantized = ((argb ushr 20) and 0x0f shl 8) or
                ((argb ushr 12) and 0x0f shl 4) or
                ((argb ushr 4) and 0x0f)
            hash = (hash xor quantized.toLong()) * 1099511628211L
        }
    }
    return hash
}

/**
 * The original page-anchor measurement loop, shared without changing scoring / mapping math.
 * Caller owns an independent matcher and clears its prepared frame in finally.
 */
internal fun measureLabyrinthEntryAnchors(
    frame: PixelImage,
    templates: LabyrinthEntryTemplateSet,
    matcher: GradientTemplateMatcher,
    preScaledTemplates: PreScaledEntryTemplates?,
): Map<String, EntryAnchorMatch?> {
    val preScaled = preScaledTemplates
        ?.takeIf { it.frameWidth == frame.width && it.frameHeight == frame.height }
    return LabyrinthEntryFrameProcessor.DEFINITIONS_BY_ID.mapValues { (id, definitions) ->
        val template = templates.matchingTemplate(id)
            ?: return@mapValues null
        definitions.mapNotNull { definition ->
            val mapped = when (definition.mapping) {
                EntryReferenceMapping.COVER -> ReferenceCoverMapper.map(
                    frameWidth = frame.width,
                    frameHeight = frame.height,
                    referenceSize = definition.referenceSize,
                    referenceRect = definition.referenceRect,
                )
                EntryReferenceMapping.FIT -> ReferenceFitMapper.map(
                    frameWidth = frame.width,
                    frameHeight = frame.height,
                    referenceSize = definition.referenceSize,
                    referenceRect = definition.referenceRect,
                )
            }
            mapped?.let { rect ->
                EntryAnchorMatch(
                    score = matcher.score(
                        frame,
                        rect,
                        preScaled?.templates?.get(definition) ?: template,
                    ),
                    rect = rect,
                )
            }
        }.maxByOrNull(EntryAnchorMatch::score)
    }
}

object ReferenceCoverMapper {
    fun map(
        frameWidth: Int,
        frameHeight: Int,
        referenceSize: EntryReferenceSize,
        referenceRect: EntryReferenceRect,
    ): EntryPixelRect? {
        require(frameWidth > 0 && frameHeight > 0)
        val scale = max(
            frameWidth.toDouble() / referenceSize.width,
            frameHeight.toDouble() / referenceSize.height,
        )
        val offsetX = (frameWidth - referenceSize.width * scale) / 2.0
        val offsetY = (frameHeight - referenceSize.height * scale) / 2.0
        val left = (offsetX + referenceRect.x * scale).roundToInt()
        val top = (offsetY + referenceRect.y * scale).roundToInt()
        val right = (offsetX + (referenceRect.x + referenceRect.width) * scale).roundToInt()
        val bottom = (offsetY + (referenceRect.y + referenceRect.height) * scale).roundToInt()
        if (left < 0 || top < 0 || right > frameWidth || bottom > frameHeight) return null
        if (right - left < 3 || bottom - top < 3) return null
        return EntryPixelRect(left, top, right - left, bottom - top)
    }
}

/** Maps a reference canvas into the largest centered viewport that fits the frame. */
object ReferenceFitMapper {
    fun map(
        frameWidth: Int,
        frameHeight: Int,
        referenceSize: EntryReferenceSize,
        referenceRect: EntryReferenceRect,
    ): EntryPixelRect? {
        require(frameWidth > 0 && frameHeight > 0)
        val scale = minOf(
            frameWidth.toDouble() / referenceSize.width,
            frameHeight.toDouble() / referenceSize.height,
        )
        val offsetX = (frameWidth - referenceSize.width * scale) / 2.0
        val offsetY = (frameHeight - referenceSize.height * scale) / 2.0
        val left = (offsetX + referenceRect.x * scale).roundToInt()
        val top = (offsetY + referenceRect.y * scale).roundToInt()
        val right = (offsetX + (referenceRect.x + referenceRect.width) * scale).roundToInt()
        val bottom = (offsetY + (referenceRect.y + referenceRect.height) * scale).roundToInt()
        if (left < 0 || top < 0 || right > frameWidth || bottom > frameHeight) return null
        if (right - left < 3 || bottom - top < 3) return null
        return EntryPixelRect(left, top, right - left, bottom - top)
    }
}

/**
 * Gradient correlation ignores changing backgrounds and animated colors while retaining the
 * outlines of fixed labels and controls. Sampling bounds the cost of very wide templates.
 */
class GradientTemplateMatcher(
    private val maxSamples: Int = 25_000,
) {
    private class TemplateStats(
        val points: IntArray,
        /**
         * Template gradients with the mean already subtracted, and template luminances with
         * `luminanceMean` already subtracted.
         *
         * The correlation below multiplies every sample by `template - mean`, so that subtraction
         * used to be redone for each of the ~2 000 samples of every window. Hoisting it is a pure
         * move of the same IEEE operation, so the score keeps its exact bits, and it replaces the
         * raw arrays rather than adding to them, so the resident template cache does not grow.
         */
        val centeredGradients: DoubleArray,
        val denominator: Double,
        val centeredLuminances: DoubleArray,
        val luminanceDenominator: Double,
        val mapping: SampleMapping,
    )

    /** Bounded per template. Axis tables are overwritten when the scale changes. A streamed
     * page anchor needs only those tables; translated search windows also reuse per-point offsets.
     * Scoring holds this matcher's monitor while it reads or updates them.
     */
    private class SampleMapping(sourceWidth: Int, sourceHeight: Int) {
        val xs = IntArray(sourceWidth)
        val rows = IntArray(sourceHeight)
        private var targetWidth = 0
        private var targetHeight = 0
        private var stride = 0
        private var firstBase = 0
        private var offsets: IntArray? = null
        private var offsetsReady = false

        fun update(points: IntArray, rect: EntryPixelRect, frameWidth: Int, base: Int): IntArray? {
            if (targetWidth != rect.width || targetHeight != rect.height || stride != frameWidth) {
                if (targetWidth != rect.width) {
                    for (x in xs.indices) xs[x] = map(x, xs.size, rect.width)
                }
                if (targetHeight != rect.height || stride != frameWidth) {
                    for (y in rows.indices) rows[y] = map(y, rows.size, rect.height) * frameWidth
                }
                targetWidth = rect.width
                targetHeight = rect.height
                stride = frameWidth
                firstBase = base
                offsetsReady = false
            }
            if (!offsetsReady && firstBase != base) {
                val result = offsets ?: IntArray(points.size).also { offsets = it }
                for (i in points.indices) {
                    val point = points[i]
                    result[i] = rows[point and 0xffff] + xs[point ushr 16]
                }
                offsetsReady = true
            }
            return if (offsetsReady) offsets else null
        }

        private fun map(value: Int, sourceSize: Int, targetSize: Int): Int =
            (value.toLong() * (targetSize - 1) / (sourceSize - 1)).toInt().coerceIn(1, targetSize - 2)
    }

    private val cache = IdentityHashMap<PixelImage, TemplateStats>()

    /** A borrower keeps its snapshot even if the owner clears it or prepares the next frame. */
    private class FrameBuffers(size: Int) {
        val lights = ByteArray(size)
        val gradients = ShortArray(size)
        val users = java.util.concurrent.atomic.AtomicInteger()
    }
    private class FrameStats(val frame: PixelImage, val buffers: FrameBuffers)
    private var preparedFrame: FrameStats? = null
    private var reusableBuffers: FrameBuffers? = null

    @Synchronized
    fun prepareFrame(frame: PixelImage) {
        clearPreparedFrame()
        val size = frame.pixels.size
        val buffers = reusableBuffers?.takeIf { it.lights.size == size && it.users.get() == 0 }
            ?: FrameBuffers(size).also { reusableBuffers = it }
        val lights = buffers.lights
        val gradients = buffers.gradients
        fillLuminances(frame.pixels, lights)
        fillGradients(lights, gradients, frame.width, frame.height)
        buffers.users.incrementAndGet()
        preparedFrame = FrameStats(frame, buffers)
    }

    private fun fillLuminances(source: IntArray, lights: ByteArray) {
        for (i in source.indices) lights[i] = luminance(source[i]).toByte()
    }

    private fun fillGradients(lights: ByteArray, gradients: ShortArray, width: Int, height: Int) {
        java.util.Arrays.fill(gradients, 0.toShort())
        for (y in 1 until height - 1) {
            if ((y and 31) == 0) com.landosol.toolbox.labyrinth.concurrent.LabyrinthFourThreadRuntime.checkpoint()
            for (x in 1 until width - 1) {
                val at = y * width + x
                gradients[at] = (abs((lights[at + 1].toInt() and 255) - (lights[at - 1].toInt() and 255)) +
                    abs((lights[at + width].toInt() and 255) - (lights[at - width].toInt() and 255))).toShort()
            }
        }
    }

    @Synchronized
    private fun borrowFrame() = preparedFrame?.also { it.buffers.users.incrementAndGet() }

    fun sharePreparedFrame(other: GradientTemplateMatcher) {
        if (other === this) return
        val borrowed = other.borrowFrame()
        synchronized(this) {
            clearPreparedFrame()
            preparedFrame = borrowed
        }
    }

    @Synchronized
    fun clearPreparedFrame() {
        preparedFrame?.buffers?.users?.decrementAndGet()
        preparedFrame = null
    }

    @Synchronized
    fun hasPreparedFrame(frame: PixelImage): Boolean = preparedFrame?.frame === frame

    @Synchronized
    fun score(
        frame: PixelImage,
        rect: EntryPixelRect,
        template: PixelImage,
        minimumChannelScore: Double = 0.0,
    ): Double {
        com.landosol.toolbox.labyrinth.concurrent.LabyrinthFourThreadRuntime.cooperate()
        if (rect.width < 3 || rect.height < 3 || template.width < 3 || template.height < 3) return 0.0
        val stats = stats(template)
        if (stats.points.isEmpty()) return 0.0
        val features = preparedFrame?.takeIf { it.frame === frame }?.buffers
        val rectBase = rect.top * frame.width + rect.left
        val points = stats.points
        val mapping = stats.mapping
        val offsets = mapping.update(points, rect, frame.width, rectBase)
        val xs = mapping.xs
        val rows = mapping.rows
        val centeredGradients = stats.centeredGradients
        val centeredLuminances = stats.centeredLuminances
        var observedSum = 0.0
        var observedSquares = 0.0
        var gradientProduct = 0.0
        var luminanceSum = 0.0
        var luminanceSquares = 0.0
        var luminanceProduct = 0.0
        val count = points.size
        var index = 0
        if (features != null) {
            val featureGradients = features.gradients
            val featureLights = features.lights
            if (offsets != null) {
                while (index < count) {
                    val at = rectBase + offsets[index]
                    val gradient = featureGradients[at].toDouble()
                    val light = (featureLights[at].toInt() and 255).toDouble()
                    observedSum += gradient
                    observedSquares += gradient * gradient
                    gradientProduct += gradient * centeredGradients[index]
                    luminanceSum += light
                    luminanceSquares += light * light
                    luminanceProduct += light * centeredLuminances[index]
                    index++
                }
            } else {
                while (index < count) {
                    val point = points[index]
                    val at = rectBase + rows[point and 0xffff] + xs[point ushr 16]
                    val gradient = featureGradients[at].toDouble()
                    val light = (featureLights[at].toInt() and 255).toDouble()
                    observedSum += gradient
                    observedSquares += gradient * gradient
                    gradientProduct += gradient * centeredGradients[index]
                    luminanceSum += light
                    luminanceSquares += light * light
                    luminanceProduct += light * centeredLuminances[index]
                    index++
                }
            }
        } else {
            val pixels = frame.pixels
            val frameWidth = frame.width
            if (offsets != null) {
                while (index < count) {
                    val at = rectBase + offsets[index]
                    val gradient = (abs(luminance(pixels[at + 1]) - luminance(pixels[at - 1])) +
                        abs(luminance(pixels[at + frameWidth]) - luminance(pixels[at - frameWidth]))).toDouble()
                    val light = luminance(pixels[at]).toDouble()
                    observedSum += gradient
                    observedSquares += gradient * gradient
                    gradientProduct += gradient * centeredGradients[index]
                    luminanceSum += light
                    luminanceSquares += light * light
                    luminanceProduct += light * centeredLuminances[index]
                    index++
                }
            } else {
                while (index < count) {
                    val point = points[index]
                    val at = rectBase + rows[point and 0xffff] + xs[point ushr 16]
                    val gradient = (abs(luminance(pixels[at + 1]) - luminance(pixels[at - 1])) +
                        abs(luminance(pixels[at + frameWidth]) - luminance(pixels[at - frameWidth]))).toDouble()
                    val light = luminance(pixels[at]).toDouble()
                    observedSum += gradient
                    observedSquares += gradient * gradient
                    gradientProduct += gradient * centeredGradients[index]
                    luminanceSum += light
                    luminanceSquares += light * light
                    luminanceProduct += light * centeredLuminances[index]
                    index++
                }
            }
        }
        fun normalized(product: Double, sum: Double, squares: Double, denominator: Double): Double {
            val variance = squares - sum * sum / count
            return if (variance <= 0.0 || denominator <= 0.0) 0.0 else product / sqrt(variance * denominator)
        }
        val gradientVariance = observedSquares - observedSum * observedSum / count
        val gradientScore = normalized(gradientProduct, observedSum, observedSquares, stats.denominator)
        val luminanceScore = normalized(luminanceProduct, luminanceSum, luminanceSquares, stats.luminanceDenominator)
        if (minOf(gradientScore, luminanceScore) < minimumChannelScore) return 0.0
        // An edge-rich template matched against a flat/dimmed black crop (zero gradient variance)
        // must not claim >0.80 solely from residual smooth luminance shading.
        if (gradientVariance <= 1e-6 && stats.denominator > 10.0 * count) {
            return minOf(gradientScore, luminanceScore).coerceIn(0.0, 1.0)
        }
        return maxOf(gradientScore, luminanceScore).coerceIn(0.0, 1.0)
    }

    private fun stats(template: PixelImage): TemplateStats = cache[template] ?: run {
        val step = max(1, ceil(sqrt(template.width.toDouble() * template.height / maxSamples)).toInt())
        val capacity = (1 + (template.width - 3) / step) * (1 + (template.height - 3) / step)
        val points = IntArray(capacity)
        val gradients = DoubleArray(capacity)
        val luminances = DoubleArray(capacity)
        var count = 0
        var gradientSum = 0.0
        var luminanceSum = 0.0
        var y = 1
        while (y < template.height - 1) {
            com.landosol.toolbox.labyrinth.concurrent.LabyrinthFourThreadRuntime.checkpoint()
            var x = 1
            while (x < template.width - 1) {
                // Ignore transparent node backgrounds and their artificial mask edges.
                if (isOpaqueInterior(template, x, y)) {
                    points[count] = (x shl 16) or y
                    val gradient = gradient(template, x, y, null)
                    val light = luminance(template[x, y]).toDouble()
                    gradients[count] = gradient
                    luminances[count] = light
                    gradientSum += gradient
                    luminanceSum += light
                    count++
                }
                x += step
            }
            y += step
        }
        val mean = gradientSum / count
        val luminanceMean = luminanceSum / count
        var denominator = 0.0
        var luminanceDenominator = 0.0
        for (i in 0 until count) {
            gradients[i] -= mean
            luminances[i] -= luminanceMean
            denominator += gradients[i] * gradients[i]
            luminanceDenominator += luminances[i] * luminances[i]
        }
        TemplateStats(
            points = if (count == capacity) points else points.copyOf(count),
            centeredGradients = if (count == capacity) gradients else gradients.copyOf(count),
            denominator = denominator,
            centeredLuminances = if (count == capacity) luminances else luminances.copyOf(count),
            luminanceDenominator = luminanceDenominator,
            mapping = SampleMapping(template.width, template.height),
        ).also { cache[template] = it }
    }

    private fun gradient(image: PixelImage, x: Int, y: Int, bounds: EntryPixelRect?): Double {
        val minimumX = bounds?.left ?: 0
        val maximumX = bounds?.let { it.left + it.width - 1 } ?: (image.width - 1)
        val minimumY = bounds?.top ?: 0
        val maximumY = bounds?.let { it.top + it.height - 1 } ?: (image.height - 1)
        val left = (x - 1).coerceAtLeast(minimumX)
        val right = (x + 1).coerceAtMost(maximumX)
        val top = (y - 1).coerceAtLeast(minimumY)
        val bottom = (y + 1).coerceAtMost(maximumY)
        return abs(luminance(image[right, y]) - luminance(image[left, y])).toDouble() +
            abs(luminance(image[x, bottom]) - luminance(image[x, top])).toDouble()
    }

    private fun luminance(color: Int): Int {
        val red = color ushr 16 and 0xff
        val green = color ushr 8 and 0xff
        val blue = color and 0xff
        return (red * 299 + green * 587 + blue * 114 + 500) / 1000
    }

    private fun isOpaqueInterior(image: PixelImage, x: Int, y: Int): Boolean {
        return alpha(image[x, y]) >= MASK_ALPHA &&
            alpha(image[x - 1, y]) >= MASK_ALPHA &&
            alpha(image[x + 1, y]) >= MASK_ALPHA &&
            alpha(image[x, y - 1]) >= MASK_ALPHA &&
            alpha(image[x, y + 1]) >= MASK_ALPHA
    }

    private fun alpha(color: Int): Int = color ushr 24 and 0xff

    private companion object {
        const val MASK_ALPHA = 128
    }
}

private const val BATTLE_FAILURE_OVERRIDE_MAX_PAGE_CONFIDENCE = 0.75
private const val BATTLE_RESULT_PROTECT_SCORE = 0.75
private const val BATTLE_IN_PROGRESS_PROTECT_SCORE = 0.85
private const val BATTLE_FAILURE_TWO_BUTTON_REJECT_ANCHOR_SCORE = 0.70
private const val TITLE_LOGO_BATTLE_FAILURE_VETO_SCORE = 0.65
private const val ENTRY_PAGE_DEFAULT_MIN_SCORE = 0.45 // LabyrinthEntryPageClassifier's default minScore.
private const val NON_RETREAT_DIALOG_REJECT_SCORE = 0.55

/** Shared by full processor and fast observer so failure/modal redundancy stays bit-identical. */
internal fun resolveLabyrinthBattleFailureAndEndConfirmation(
    frame: PixelImage,
    classified: LabyrinthEntryPageObservation,
    anchorScores: LabyrinthAnchorScores,
    battleFailureDetector: LabyrinthBattleFailureDetector,
    battleEndConfirmationDetector: LabyrinthBattleEndConfirmationDetector,
): Pair<LabyrinthBattleFailureObservation?, LabyrinthBattleEndConfirmationObservation?> {
    // An accepted title owns the frame even when its prompt score is below the override limit.
    if (classified.state == LabyrinthEntryPageState.TITLE_WAITING_TAP) return null to null

    // A fading prompt can leave the title UNKNOWN. The 0.65 logo veto covers observed title
    // scores near 0.69, below the 0.70 two-button dialog veto.
    if (
        classified.state == LabyrinthEntryPageState.UNKNOWN &&
        anchorScores[EntryAnchorId.TITLE_LOGO] >= TITLE_LOGO_BATTLE_FAILURE_VETO_SCORE &&
        classified.stateScores.none { (state, score) ->
            state != LabyrinthEntryPageState.TITLE_WAITING_TAP &&
                state != LabyrinthEntryPageState.UNKNOWN &&
                score >= ENTRY_PAGE_DEFAULT_MIN_SCORE
        }
    ) return null to null

    val detectedFailure = battleFailureDetector.detect(frame)
    val failureCanOwnFrame = detectedFailure != null && (
        classified.state == LabyrinthEntryPageState.UNKNOWN ||
            classified.state == LabyrinthEntryPageState.BATTLE_FAILED ||
            classified.state == LabyrinthEntryPageState.BATTLE_IN_PROGRESS ||
            classified.confidence < BATTLE_FAILURE_OVERRIDE_MAX_PAGE_CONFIDENCE
        ) && !(
        classified.state == LabyrinthEntryPageState.BATTLE_RESULT &&
            anchorScores[EntryAnchorId.BATTLE_RESULT_NEXT_BUTTON] >= BATTLE_RESULT_PROTECT_SCORE
        ) && !(
        classified.state == LabyrinthEntryPageState.BATTLE_IN_PROGRESS &&
            anchorScores[EntryAnchorId.BATTLE_IN_PROGRESS_MENU_BUTTON] >= BATTLE_IN_PROGRESS_PROTECT_SCORE
        ) && !(
        detectedFailure.layout == LabyrinthBattleFailureLayout.TWO_BUTTON &&
            maxOf(
                anchorScores[EntryAnchorId.BATTLE_RESULT_NEXT_BUTTON],
                anchorScores[EntryAnchorId.RUN_CLEAR_CHARACTER_SUMMARY_TITLE],
                anchorScores[EntryAnchorId.SESSION_ERROR_TITLE],
                anchorScores[EntryAnchorId.SESSION_DATE_CHANGE_TITLE],
                anchorScores[EntryAnchorId.SHOP_EXIT_CONFIRMATION_TITLE],
            ) >= BATTLE_FAILURE_TWO_BUTTON_REJECT_ANCHOR_SCORE
        )
    val battleFailure = if (failureCanOwnFrame) detectedFailure else null
    val nonRetreatDialogScore = maxOf(
        anchorScores[EntryAnchorId.SESSION_ERROR_TITLE],
        anchorScores[EntryAnchorId.SESSION_DATE_CHANGE_TITLE],
        anchorScores[EntryAnchorId.SHOP_EXIT_CONFIRMATION_TITLE],
        anchorScores[EntryAnchorId.SHOP_PURCHASE_CONFIRMATION_TITLE],
    )
    val battleEndConfirmation = if (
        (battleFailure != null || classified.state == LabyrinthEntryPageState.UNKNOWN) &&
        nonRetreatDialogScore < NON_RETREAT_DIALOG_REJECT_SCORE
    ) {
        battleEndConfirmationDetector.detect(frame)
    } else {
        null
    }
    return battleFailure to battleEndConfirmation
}

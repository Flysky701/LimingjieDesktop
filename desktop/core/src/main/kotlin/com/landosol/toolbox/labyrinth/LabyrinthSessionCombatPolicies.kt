package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.labyrinth.kernel.strategy.BATTLE_MODEL_GOLD_CAP
import com.landosol.toolbox.labyrinth.kernel.planning.BattleExam
import com.landosol.toolbox.labyrinth.kernel.planning.BattleEncounterOrigin
import com.landosol.toolbox.labyrinth.kernel.planning.ModelBattlePassEstimator
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleModelDecisionStatus
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleModelTrace
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueContext
import com.landosol.toolbox.labyrinth.kernel.strategy.ContextualBattleValueEstimator
import com.landosol.toolbox.labyrinth.kernel.strategy.LabyrinthBattleValueEstimator
import com.landosol.toolbox.labyrinth.kernel.strategy.buildBattleValueContext
import com.landosol.toolbox.labyrinth.vision.LABYRINTH_BATTLE_CHARACTER_SAFE_CONFIDENCE
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleFailureLayout
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleFailureObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleTeamObservation
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes

internal data class LabyrinthEffectiveScanFrameEvidence(
    val confirmedCharacterIds: Set<String>,
    val unsafeVisibleCharacters: List<com.landosol.toolbox.labyrinth.vision.LabyrinthBattleCharacterMatch>,
    val toleratedSelectedDimmedCount: Int,
)

/**
 * Selected roster cards are rendered dimmed by the game. Their portrait match can therefore fall
 * below the normal safety threshold even though the yellow checkmark and the authoritative current
 * member strip prove that this is an already-selected card. Such a dimmed card must not deadlock
 * the official "有效效果" scan. We only assign an identity when its id/suspected id reconciles to
 * a member that is independently present in the bottom strip; otherwise it is tolerated but not
 * added to the effective-role set.
 */
internal fun labyrinthEffectiveScanFrameEvidence(
    observation: com.landosol.toolbox.labyrinth.vision.LabyrinthBattleTeamObservation,
): LabyrinthEffectiveScanFrameEvidence {
    val selectedMemberIds = observation.selectedCharacters.mapNotNull { match ->
        match.characterId?.let(::canonicalLabyrinthRoleId)
    }.toSet()
    val hasAuthoritativeSelectedMembers = observation.selectedCharacters.isNotEmpty()
    val confirmed = linkedSetOf<String>()
    val unsafe = mutableListOf<com.landosol.toolbox.labyrinth.vision.LabyrinthBattleCharacterMatch>()
    var toleratedSelectedDimmedCount = 0

    observation.visibleCharacters.forEach { match ->
        val id = match.characterId?.let(::canonicalLabyrinthRoleId)
        val safelyIdentified = id != null && match.trusted &&
            match.confidence >= LABYRINTH_BATTLE_CHARACTER_SAFE_CONFIDENCE
        if (safelyIdentified) {
            confirmed += requireNotNull(id)
            return@forEach
        }
        if (match.selected && hasAuthoritativeSelectedMembers) {
            toleratedSelectedDimmedCount++
            val reconciledId = sequenceOf(match.characterId, match.suspectedCharacterId)
                .filterNotNull()
                .map(::canonicalLabyrinthRoleId)
                .firstOrNull { it in selectedMemberIds }
            if (reconciledId != null) confirmed += reconciledId
            return@forEach
        }

        unsafe += match
    }

    return LabyrinthEffectiveScanFrameEvidence(
        confirmedCharacterIds = confirmed,
        unsafeVisibleCharacters = unsafe,
        toleratedSelectedDimmedCount = toleratedSelectedDimmedCount,
    )
}

fun labyrinthActiveBattleQuestId(
    combatKind: LabyrinthCombatKind?,
    route: LabyrinthRouteJson?,
    area: Int? = null,
    exEncounterStrategy: LabyrinthExEncounterStrategy? = null,
): Int? = when (combatKind) {
    LabyrinthCombatKind.BOSS -> labyrinthPersistedBossNode(route)?.questId
    LabyrinthCombatKind.NORMAL -> labyrinthPersistedCurrentNode(route)?.questId
    LabyrinthCombatKind.EX -> labyrinthPersistedCurrentNode(route).let { node ->
        node?.questId ?: LabyrinthExEncounterCatalog.questIdFor(area ?: node?.area, exEncounterStrategy)
    }
    null -> null
}

/** The active battle can remain on an area Boss after the saved cursor advances to the next START. */
internal fun labyrinthBattleTeamArea(
    activeNodeArea: Int?,
    combatKind: LabyrinthCombatKind?,
    route: LabyrinthRouteJson?,
    progressArea: Int?,
): Int? = activeNodeArea
    ?: (if (combatKind == LabyrinthCombatKind.BOSS) labyrinthPersistedBossNode(route)?.area else null)
    ?: labyrinthPersistedCurrentNode(route)?.area
    ?: progressArea

internal data class BattleModelInputs(
    val questId: Int?,
    val difficulty: Int?,
    val relicIds: List<Int>,
    val markStacks: Map<LabyrinthRelicMark, Int>,
    val reviveAvailable: Boolean,
    val estimator: LabyrinthBattleValueEstimator?,
    val exEncounterId: String? = null,
    val alphaRupee: Int? = null,
    val strategyStyle: LabyrinthBattleModelStyle = LabyrinthBattleModelStyle.BALANCED,
    val isBossBattle: Boolean = false,
    val isExBattle: Boolean = false,
    val origin: BattleEncounterOrigin = BattleEncounterOrigin.MAP,
    val enhanceNodeIds: Set<Int>? = null,
    val combatKind: LabyrinthCombatKind? = null,
) {
    val modelCacheKey: BattleModelInputs get() =
        if (alphaRupee != null && alphaRupee > BATTLE_MODEL_GOLD_CAP) copy(alphaRupee = BATTLE_MODEL_GOLD_CAP) else this

    private fun modelQuestId(kind: LabyrinthCombatKind?) = questId ?: BattleExam.UNRECOGNIZED_QUEST.takeIf {
        kind == LabyrinthCombatKind.NORMAL && (estimator as? ContextualBattleValueEstimator)?.supportsUnknownNormal == true
    }

    fun valueContext(
        acquiredCharacterIds: List<String>,
        profiles: Map<String, LabyrinthRoleProfile>,
        ruleContext: LabyrinthRoleDecisionContext,
        requireModelEstimator: Boolean = true,
        kind: LabyrinthCombatKind? = combatKind,
    ): BattleValueContext? {
        if ((requireModelEstimator && estimator !is ContextualBattleValueEstimator) || acquiredCharacterIds.isEmpty()) return null
        return buildBattleValueContext(
            acquiredCharacterIds = acquiredCharacterIds,
            profiles = profiles,
            questId = modelQuestId(kind) ?: return null,
            area = ruleContext.currentArea ?: return null,
            difficulty = difficulty ?: return null,
            ruleContext = ruleContext,
            relicIds = relicIds,
            markStacksByMark = markStacks,
            alphaRupee = alphaRupee,
            reviveAvailable = reviveAvailable,
            strategyStyle = strategyStyle,
            isBossBattle = isBossBattle,
            isExBattle = isExBattle, isFinalBoss = isBossBattle && ruleContext.currentArea == (if (difficulty == 1) 3 else 5),
            origin = origin, enhanceNodeIds = enhanceNodeIds,
        )
    }

    fun skipTrace(
        combatKind: LabyrinthCombatKind?,
        area: Int?,
        acquiredCharacterIds: List<String>,
        profiles: Map<String, LabyrinthRoleProfile>,
        ruleContext: LabyrinthRoleDecisionContext,
    ): BattleModelTrace? {
        if (estimator !is ContextualBattleValueEstimator) {
            return BattleModelTrace(BattleModelDecisionStatus.MODEL_DISABLED, questId)
        }
        val modelQuestId = modelQuestId(combatKind)
        if (modelQuestId == null) {
            val detail = when (combatKind) {
                LabyrinthCombatKind.NORMAL -> "普通战节点缺少 questId"
                LabyrinthCombatKind.BOSS -> "Boss 节点缺少 questId"
                LabyrinthCombatKind.EX -> if (exEncounterId == null) "EX 遭遇未识别，无法确定 questId"
                else "EX 遭遇 $exEncounterId 在${area?.let { "第${it}层" } ?: "未知层数"}没有 questId 映射"
                null -> return BattleModelTrace(BattleModelDecisionStatus.CONTEXT_UNAVAILABLE, detail = "未确认战斗类型")
            }
            return BattleModelTrace(BattleModelDecisionStatus.NO_QUEST_ID, detail = detail)
        }
        val detail = when {
            area == null || ruleContext.currentArea == null -> "缺少战斗所在层数"
            difficulty == null -> "缺少迷宫难度"
            acquiredCharacterIds.isEmpty() -> "没有已获得的角色"
            valueContext(acquiredCharacterIds, profiles, ruleContext, kind = combatKind) == null -> "已获得角色无法匹配模型角色 ID"
            else -> return null
        }
        return BattleModelTrace(BattleModelDecisionStatus.CONTEXT_UNAVAILABLE, modelQuestId, detail)
    }
}

internal fun labyrinthBossEncounterStrategy(route: LabyrinthRouteJson?): LabyrinthExEncounterStrategy? {
    val boss = labyrinthPersistedBossNode(route) ?: return null
    val unitId = LabyrinthBossCatalog.unitIdForQuest(boss.area, boss.questId)
    return LabyrinthBossEncounterCatalog.forUnitId(unitId)
}

internal fun labyrinthBattleRetryLimit(kind: LabyrinthCombatKind): Int = when (kind) {
    LabyrinthCombatKind.BOSS -> 1
    LabyrinthCombatKind.NORMAL,
    LabyrinthCombatKind.EX,
    -> 2
}

/**
 * Whether the retry-context stop conditions apply to a recognised battle-failure page.
 *
 * The blue "重新挑战" button of the three-button layout consumes the run's retry budget, so the
 * reroll-after-three-failures stop and the retry-limit / batch-limit stops belong to it. The
 * two-button layout's lower-right button reads "下一步": it advances the relic-revive chain, and
 * rerolling or ending the run there would throw away the run that was just revived. See
 * `213bad3:android/docs/relic-revive-battle-failure-audit.md`, section 「3. 实现级设计」.
 */
internal fun labyrinthBattleFailureUsesRetryBudget(layout: LabyrinthBattleFailureLayout): Boolean =
    layout != LabyrinthBattleFailureLayout.TWO_BUTTON

/**
 * The post-entry tap a recognised battle-failure page offers.
 *
 * Both layouts expose the same lower-right blue button and therefore the same rect; only the kind
 * differs, and with it the accounting in `dispatchPostEntryTap`. Extracted so both layouts stay
 * pinned by tests instead of by reading the plan branch.
 */
internal fun labyrinthBattleFailureTapPlan(
    failure: LabyrinthBattleFailureObservation,
    pendingSingleBossFallbackToMulti: Boolean,
): LabyrinthPostEntryTapPlan = when (failure.layout) {
    LabyrinthBattleFailureLayout.TWO_BUTTON -> LabyrinthPostEntryTapPlan(
        LabyrinthPostEntryActionKind.BATTLE_FAILURE_NEXT,
        "战斗失败页(遗物复活)：下一步",
        failure.retryButtonRect,
    )
    LabyrinthBattleFailureLayout.THREE_BUTTON -> if (pendingSingleBossFallbackToMulti) {
        LabyrinthPostEntryTapPlan(
            LabyrinthPostEntryActionKind.BATTLE_RETRY_SWITCH_MULTI,
            "Boss单队达到设定重试次数：切换多队重新挑战",
            failure.retryButtonRect,
        )
    } else {
        LabyrinthPostEntryTapPlan(
            LabyrinthPostEntryActionKind.BATTLE_RETRY,
            "战斗失败：重新挑战",
            failure.retryButtonRect,
        )
    }
}

/** Number of automatic retry taps allowed before the current failed page becomes terminal. */
internal fun labyrinthEffectiveBattleRetryLimit(
    kind: LabyrinthCombatKind,
    rerollAfterThreeFailures: Boolean,
    singleBossFallbackRetryCount: Int? = null,
): Int = maxOf(
    labyrinthBattleRetryLimit(kind),
    if (rerollAfterThreeFailures) 2 else 0,
    if (kind == LabyrinthCombatKind.BOSS) singleBossFallbackRetryCount ?: 0 else 0,
)

/** battleRetryCount counts successful "重新挑战" taps; retryCount=2 means the third attempt failed. */
internal fun labyrinthShouldSwitchSingleBossToMulti(
    enabled: Boolean,
    kind: LabyrinthCombatKind,
    mode: LabyrinthBossTeamMode,
    battleRetryCount: Int,
    retryCountBeforeMulti: Int = 2,
): Boolean = enabled &&
    kind == LabyrinthCombatKind.BOSS &&
    mode == LabyrinthBossTeamMode.SINGLE_TEAM &&
    battleRetryCount >= retryCountBeforeMulti

internal fun labyrinthShouldRerollAfterBattleFailure(
    rerollAfterThreeFailures: Boolean,
    battleRetryCount: Int,
): Boolean = rerollAfterThreeFailures && battleRetryCount >= 2

/**
 * A batch-owned run that exhausts its retries is a formal FAILED_MAX_RETRY, never a stop on the
 * failure page. 2026-09-17 live (batch 20260917-031313 run001): 「刷开局」 was off in the
 * strategy, so the EX retry limit fell into the interactive "保留在失败页" stop, the batch
 * received FatalUnknown and halted FAILED with the game parked on 战斗失败. The batch owns
 * the reroll and the failure-page invalidation, so the run only has to end with the right
 * outcome; the strategy toggle governs interactive runs alone.
 */
internal fun labyrinthBatchOwnedRunEndsAtRetryLimit(
    batchOwnsRun: Boolean,
    battleRetryCount: Int,
    retryLimit: Int,
): Boolean = batchOwnsRun && battleRetryCount >= retryLimit

internal fun labyrinthBattleKindLabel(kind: LabyrinthCombatKind): String = when (kind) {
    LabyrinthCombatKind.NORMAL -> "普通战"
    LabyrinthCombatKind.EX -> "EX战"
    LabyrinthCombatKind.BOSS -> "Boss战"
}

/**
 * 编组页两次动作之间的点击防抖间隔，本会话内**任意**两次点击（特别装备流程与编组/开战共用）都受它约束。
 *
 * 取值 600 ms：识别节拍是 300 ms，600 ms 正好是一帧，不必再空等两帧；同时仍能把「弹窗关闭动画还没收完
 * 就点下一处」这类插队挡在间隔之外。真正的兜底是动作被吞之后的回收重试，间隔只负责降低吞点击的概率。
 */
internal const val BATTLE_TEAM_ACTION_INTERVAL_MILLIS = 300L

/**
 * Whether the completed "有效效果" roster sweep of the node being left is still the answer for the
 * node being entered. The sweep is a property of the encounter, which an EX fight and its Boss
 * share; any other transition is a different encounter or no encounter at all.
 */
internal fun labyrinthKeepsEffectiveScanAcrossNodes(previousNodeType: Int?, nextNodeType: Int): Boolean =
    previousNodeType == LabyrinthNodeTypes.EX_BATTLE && nextNodeType == LabyrinthNodeTypes.BOSS

/**
 * Order-independent fingerprint of the owned roster. The filtered list only shows owned roles, so
 * a sweep taken before a role joined can be stale even though the encounter is unchanged.
 */
internal fun labyrinthEffectiveScanRosterStamp(characterIds: Collection<String>): Long =
    characterIds.map(::canonicalLabyrinthRoleId).sorted().fold(characterIds.size.toLong()) { acc, id ->
        acc * 1_000_003L + id.hashCode()
    }

/**
 * 连续多少帧落在非编组页才算「稳定地离开编组页」。
 *
 * 取 2 与 `POST_ENTRY_STABLE_FRAMES` / `SESSION_BLOCK_STABLE_FRAMES` 同量级：弹窗关合动画、Boss 切队、
 * 战斗结算过渡都会插进来一两帧误分类，而 UNKNOWN 根本不累计。
 */
internal const val SPECIAL_EQUIPMENT_LEAVE_STABLE_FRAMES = 2

/** 超限逃生点击（点弹窗1「取消」）之后等弹窗关闭的上限；超期仍未关就停机并保留诊断。 */
internal const val SPECIAL_EQUIPMENT_ESCAPE_TIMEOUT_MILLIS = 8_000L

/** Planning estimators run synchronously on T2, so rule seeding must stay single-threaded (`searchThreads = 1`). */
internal fun createPlanningBattlePassEstimator(
    estimator: LabyrinthBattleValueEstimator?,
    profiles: Map<String, LabyrinthRoleProfile>,
    scoring: LabyrinthTeamScoringConfig?,
    requireLeadVanguard: Boolean,
): ModelBattlePassEstimator? {
    val contextual = estimator as? ContextualBattleValueEstimator ?: return null
    val optimizer = scoring?.let { LabyrinthTeamOptimizer(LabyrinthTeamScorer(it), searchThreads = 1) }
    return ModelBattlePassEstimator(contextual, profiles, optimizer, requireLeadVanguard = requireLeadVanguard)
}

package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.labyrinth.kernel.planning.OfficialRouteSolverBudgetExceededException
import com.landosol.toolbox.labyrinth.kernel.planning.degradation
import com.landosol.toolbox.labyrinth.kernel.planning.walletCurve
import com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthRunPlanningContext
import com.landosol.toolbox.labyrinth.kernel.planning.PlanningState
import com.landosol.toolbox.labyrinth.kernel.planning.REVIVE_RELIC_ID
import com.landosol.toolbox.labyrinth.kernel.planning.RoleChoiceEval
import com.landosol.toolbox.labyrinth.kernel.planning.canonicalRoleIds
import com.landosol.toolbox.labyrinth.kernel.planning.evaluateRoleChoices
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.EntryReferenceRect
import com.landosol.toolbox.labyrinth.vision.EntryReferenceSize
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleCharacterMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthCharacterMatch
import com.landosol.toolbox.labyrinth.vision.ReferenceFitMapper
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs

internal fun LabyrinthRunPlanningContext.planningState(
    acquiredIds: Set<String>,
    blockedCharacterIds: Set<String> = this.blockedCharacterIds,
) = PlanningState(
    difficulty, currentArea, acquiredIds, observedRelicIds, markStacks, remainingShops,
    enhanceNode21, reviveAvailable, alphaRupee, targetScore = targetScore, enhanceNodeIds = enhanceNodeIds,
    confirmedAreaIds = confirmedAreaIds, walletEvidence = walletEvidence, cursorBlockId = cursorBlockId, openShop = openShop,
    confirmedPts = confirmedPts, scoreRemainder = scoreRemainder, guildId = guildId,
    reviveUsed = maxOf(reviveUsed, if (!reviveAvailable && REVIVE_RELIC_ID in observedRelicIds) 1 else 0),
    openingRandomRelicObserved = openingRandomRelicObserved, blockedCharacterIds = blockedCharacterIds,
)

internal fun pathBSource(usedModel: Boolean) = if (usedModel) "PathB-NN" else "PathB-官方分"

internal fun <T> tryPathB(onBudget: (OfficialRouteSolverBudgetExceededException) -> Unit = { throw it }, evaluate: () -> T): T? = try {
    evaluate()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (limit: OfficialRouteSolverBudgetExceededException) {
    onBudget(limit)
    null
} catch (_: Exception) {
    null
}

/**
 * Role-reward cards are large, stationary portraits with a visible name row.  Do not inherit the
 * deliberately permissive full-roster icon floor here: a barely-separated icon match is useful as
 * an OCR candidate, but it is not safe enough to drive an irreversible three-choice tap by itself.
 */
internal const val ROLE_REWARD_STRONG_ICON_CONFIDENCE = 0.50
internal const val ROLE_REWARD_STRONG_ICON_RIVAL_MARGIN = 0.10

internal fun labyrinthRoleRewardIdentityIsActionSafe(match: LabyrinthCharacterMatch): Boolean =
    match.trusted && (
        match.nameAssisted ||
            (match.confidence >= ROLE_REWARD_STRONG_ICON_CONFIDENCE &&
                match.rivalMargin >= ROLE_REWARD_STRONG_ICON_RIVAL_MARGIN)
        )

/** Weak-but-trusted icon matches still deserve the page's name OCR second pass. */
internal fun labyrinthRoleRewardNeedsNameVerification(match: LabyrinthCharacterMatch): Boolean =
    !match.nameAssisted && !labyrinthRoleRewardIdentityIsActionSafe(match)

@Serializable
sealed interface LabyrinthRoleRewardChoiceDecision {
    @Serializable
    @SerialName("Select")
    data class Select(
        val characterId: String,
        val displayName: String,
        val buttonRect: EntryPixelRect,
        val explanation: List<String>,
        /** False means this is a visible recommendation only; live mode must not tap it. */
        val actionSafe: Boolean = true,
        val safetyNote: String? = null,
        val planningSource: String? = null,
        val allConfidentCandidatesBlocked: Boolean = false,
        val chosenCandidateBlocked: Boolean = false,
    ) : LabyrinthRoleRewardChoiceDecision

    @Serializable
    @SerialName("Wait")
    data class Wait(
        val reason: String,
    ) : LabyrinthRoleRewardChoiceDecision
}

/**
 * Safety adapter between visual recognition and role scoring. Normally all three candidates are
 * scored. If exactly one portrait remains unsafe, the two independently safe cards can still be
 * compared and tapped; the unknown card is never clicked or assigned a guessed identity.
 */
class LabyrinthRoleRewardChoicePlanner(
    private val profiles: Map<String, LabyrinthRoleProfile>,
    private val roleChoicePolicy: LabyrinthRoleChoicePolicy,
) {
    internal fun imprintChoicePool(label: String): Set<String> {
        val roleClass = when (label.substringBefore("型")) {
            "坦克" -> "掩护者"
            "治疗" -> "治疗者"
            "强化" -> "增幅者"
            "增益" -> "增益者"
            "减益" -> "减益者"
            "干扰" -> "妨碍者"
            "攻击" -> "攻击者"
            "破防" -> "破防者"
            else -> null
        }
        return profiles.values.filter {
            (roleClass != null && roleClass == it.roleClass) || label == "全体选择印记"
        }.mapTo(sortedSetOf()) { it.characterId }
    }

    init {
        require(profiles.keys.all { it.isNotBlank() })
        require(profiles.all { (id, profile) -> id == profile.characterId })
    }

    fun decide(
        candidates: List<LabyrinthCharacterMatch>,
        acquiredCharacterIds: Set<String>,
        context: LabyrinthRoleDecisionContext,
        frameWidth: Int,
        frameHeight: Int,
        planningContext: LabyrinthRunPlanningContext? = null,
        blockedCharacterIds: Set<String> = emptySet(),
    ): LabyrinthRoleRewardChoiceDecision {
        val bySlot = candidates.associateBy(LabyrinthCharacterMatch::slotId)
        val ordered = SLOT_IDS.mapNotNull(bySlot::get)
        if (ordered.size != SLOT_IDS.size || candidates.count { it.slotId in SLOT_IDS } != SLOT_IDS.size) {
            return LabyrinthRoleRewardChoiceDecision.Wait("角色三选一画面尚未稳定识别三个槽位")
        }
        val weak = ordered.filter {
            it.characterId.isNullOrBlank() ||
                it.displayName.isNullOrBlank() ||
                !labyrinthRoleRewardIdentityIsActionSafe(it)
        }
        if (weak.size >= 2) {
            return LabyrinthRoleRewardChoiceDecision.Wait(
                "角色头像识别未可信：${weak.joinToString { match ->
                    "${match.slotId}=${formatConfidence(match.confidence)}/差${formatConfidence(match.rivalMargin)}"
                }}",
            )
        }
        val safeCandidates = ordered.filterNot(weak::contains)
        val confidentIds = safeCandidates.map { canonicalLabyrinthRoleId(requireNotNull(it.characterId)) }
        if (confidentIds.distinct().size != safeCandidates.size) {
            return LabyrinthRoleRewardChoiceDecision.Wait("可靠候选被识别成重复角色，拒绝点击")
        }
        val blocked = (blockedCharacterIds + planningContext?.blockedCharacterIds.orEmpty()).canonicalRoleIds()
        val unblocked = confidentIds.filterNot(blocked::contains)
        val allBlocked = unblocked.isEmpty()
        val candidateIds = unblocked.ifEmpty { confidentIds }
        val canonicalAcquiredIds = acquiredCharacterIds.canonicalRoleIds()
        val ruleOwned = canonicalAcquiredIds - blocked
        val knownProfiles = profiles.withKnownRoleIdentities(candidateIds + ruleOwned,
            safeCandidates.associate {
                canonicalLabyrinthRoleId(requireNotNull(it.characterId)) to requireNotNull(it.displayName)
            })
        val incompleteIds = (candidateIds + ruleOwned).distinct()
            .filterNot { knownProfiles.getValue(it).isStrictDecisionReady }.sorted()
        val choice = roleChoicePolicy.chooseOneRole(
            candidateIds = candidateIds,
            acquiredCharacterIds = ruleOwned,
            profiles = knownProfiles,
            context = context,
            requireStrictProfiles = false,
        )
        if (choice is LabyrinthOneRoleDecision.Unavailable && !allBlocked) {
            return LabyrinthRoleRewardChoiceDecision.Wait(choice.reason)
        }
        val ready = choice as? LabyrinthOneRoleDecision.Ready
        val ruleOrder = ready?.rankings?.map { it.characterId } ?: candidateIds
        var degraded: String? = null
        // With a policy, keep the complete collection ledger for duplicate rewards and relic headcount.
        val pathBOwned = if (blocked.isEmpty()) canonicalAcquiredIds - candidateIds.toSet() else canonicalAcquiredIds
        val best = pathBChoice(planningContext, pathBOwned, ruleOrder, blocked) { degraded = it.degradation("选角") }
        val ruleReasons = if (allBlocked) listOf("可靠候选均已屏蔽，仍可领取角色收集分") else ready?.reasons.orEmpty()
        return toSelection(
            chosen = knownProfiles.getValue(best?.characterId ?: ruleOrder.first()),
            reasons = best?.let {
                listOf(it.explain()) + ruleReasons.filter { reason -> reason.startsWith("画面候选") }
            } ?: listOfNotNull(degraded) + ruleReasons,
            planningSource = degraded ?: best?.let { pathBSource(it.usedModel) } ?: "规则回退",
            candidates = safeCandidates, frameWidth = frameWidth, frameHeight = frameHeight,
            actionSafe = true, allBlocked = allBlocked,
            safetyNote = buildList {
                weak.singleOrNull()?.let { add("${it.slotId}头像未达到安全线，已忽略该卡并在剩余2个可靠候选中选择") }
                if (incompleteIds.isNotEmpty()) add("部分角色资料不完整，按已有信息评分：${incompleteIds.joinToString()}")
            }.takeIf { it.isNotEmpty() }?.joinToString("；"),
        )
    }

    /**
     * Some EVENT nodes open the full roster selector and allow exactly one free recruit.  The
     * screen shell is almost identical to the initial 3-character selector, so the session uses
     * route context to enter this method instead of the opening-roster policy.
     *
     * Only stable/trusted visible identities are considered.  Unlike the three-card reward page,
     * one weak sibling does not block a safely recognized candidate; this page can contain dozens
     * of cards and the action is anchored to the chosen card's own add button.
     */
    fun decideFreeVisibleRole(
        candidates: List<LabyrinthBattleCharacterMatch>,
        acquiredCharacterIds: Set<String>,
        context: LabyrinthRoleDecisionContext,
        planningContext: LabyrinthRunPlanningContext? = null,
        preferredCharacterId: String? = null,
        blockedCharacterIds: Set<String> = emptySet(),
    ): LabyrinthRoleRewardChoiceDecision {
        val owned = acquiredCharacterIds.mapTo(hashSetOf(), ::canonicalLabyrinthRoleId)
        val trusted = candidates
            .asSequence()
            .filter { match ->
                match.trusted &&
                    !match.selected &&
                    !match.characterId.isNullOrBlank() &&
                    canonicalLabyrinthRoleId(requireNotNull(match.characterId)) !in owned &&
                    match.screenRect.width > 0 && match.screenRect.height > 0
            }
            .distinctBy { canonicalLabyrinthRoleId(requireNotNull(it.characterId)) }
            .toList()
        if (trusted.isEmpty()) {
            return LabyrinthRoleRewardChoiceDecision.Wait("事件自由选角：当前视口没有可靠且未获得的角色")
        }

        val blocked = (blockedCharacterIds + planningContext?.blockedCharacterIds.orEmpty()).canonicalRoleIds()
        val unblocked = trusted.filterNot { canonicalLabyrinthRoleId(requireNotNull(it.characterId)) in blocked }
        val allBlocked = unblocked.isEmpty()
        val eligible = unblocked.ifEmpty { trusted }
        val ranked = eligible.mapNotNull { match ->
            val id = canonicalLabyrinthRoleId(requireNotNull(match.characterId))
            val profile = profiles[id] ?: if (allBlocked) {
                LabyrinthRoleProfile(id, match.displayName?.takeIf(String::isNotBlank) ?: id)
            } else return@mapNotNull null
            RankedVisibleRole(match, profile, profile.effectiveUserScore)
        }.sortedWith(compareByDescending<RankedVisibleRole> { it.score }
            .thenBy { it.match.screenRect.top }.thenBy { it.match.screenRect.left }.thenBy { it.profile.characterId })
        val scorable = ranked.filter { it.score != null }
        val preferredId = preferredCharacterId?.let(::canonicalLabyrinthRoleId)
        val preferred = ranked.firstOrNull { it.profile.characterId == preferredId }
        var degraded: String? = null
        val pathB = if (preferred == null) pathBChoice(planningContext, owned, ranked.map { it.profile.characterId }, blocked) {
            degraded = it.degradation("自由选角")
        } else null
        val best = preferred ?: pathB?.let { result -> ranked.first { it.profile.characterId == result.characterId } }
            ?: scorable.firstOrNull() ?: ranked.firstOrNull()?.takeIf { allBlocked }
        if (best == null) {
            return LabyrinthRoleRewardChoiceDecision.Wait("事件自由选角：当前可靠角色均缺少评分资料")
        }
        val card = best.match.screenRect
        val addRect = EntryPixelRect(
            left = card.left + (card.width * 0.05f).toInt(),
            top = card.top + (card.height * 0.72f).toInt(),
            width = (card.width * 0.22f).toInt().coerceAtLeast(4),
            height = (card.height * 0.24f).toInt().coerceAtLeast(4),
        )
        val runnerUp = scorable.firstOrNull { it !== best }
        return LabyrinthRoleRewardChoiceDecision.Select(
            characterId = requireNotNull(best.match.characterId),
            displayName = best.profile.displayName,
            buttonRect = addRect,
            explanation = pathB?.let { listOf(it.explain(), "本页可识别未获得角色${trusted.size}名") } ?: listOfNotNull(
                degraded, when {
                    preferred != null -> "优先选择${best.profile.displayName}"
                    best.score != null -> "当前页最高分：${best.profile.displayName} ${"%.1f".format(best.score)}"
                    else -> "可靠候选均已屏蔽，按画面顺序领取${best.profile.displayName}"
                },
                runnerUp?.let { "次选${it.profile.displayName} ${"%.1f".format(it.score)}" },
                "本页可识别未获得角色${trusted.size}名",
            ),
            actionSafe = true,
            safetyNote = null,
            planningSource = degraded ?: pathB?.let { pathBSource(it.usedModel) } ?: "规则回退",
            allConfidentCandidatesBlocked = allBlocked, chosenCandidateBlocked = allBlocked,
        )
    }

    private data class RankedVisibleRole(
        val match: LabyrinthBattleCharacterMatch,
        val profile: LabyrinthRoleProfile,
        val score: Double?,
    )

    private fun pathBChoice(
        planningContext: LabyrinthRunPlanningContext?,
        owned: Set<String>,
        ruleOrder: List<String>,
        blocked: Set<String> = emptySet(),
        onBudget: (OfficialRouteSolverBudgetExceededException) -> Unit,
    ): RoleChoiceEval? {
        val planning = planningContext?.takeIf { it.enabled } ?: return null
        if (ruleOrder.isEmpty()) return null
        val ruleRank = ruleOrder.withIndex().associate { it.value to it.index }
        val ranked = tryPathB(onBudget) {
            evaluateRoleChoices(planning.planningState(owned, blocked), ruleOrder, planning.selectedExams,
                planning.passEstimator, planning.scoreSettings,
                shopCurve = planning.walletCurve()::value)
        }?.takeIf { results ->
            results.all { it.totalScore.isFinite() } &&
                (results.all { it.usedModel } || results.none { it.usedModel })
        } ?: return null
        val best = ranked.firstOrNull() ?: return null
        val contenders = ranked.takeWhile { abs(best.totalScore - it.totalScore) < 1e-6 }
        if (contenders.size == ranked.size && contenders.size > 1 && !best.isBlockedCandidate) return null
        return contenders.minByOrNull { ruleRank.getValue(it.characterId) }
    }

    private fun RoleChoiceEval.explain(): String {
        val boss = if (usedModel) "，Boss通率 ${"%.0f".format(beforePassProb * 100)}%→${"%.0f".format(afterPassProb * 100)}%" else ""
        return "${if (usedModel) "PathB(NN)" else "PathB(官方分)"}：预计总收益 ${"%+.1f".format(totalScore)} 分" +
            "（收集 ${"%+.1f".format(collectionDeltaPts)} 分，战力 ${"%+.1f".format(combatDeltaPts)} 分，" +
            "人数遗物（50001/50010）${"%+.1f".format(headcountRelicDeltaPts)} 分$boss）"
    }

    private fun toSelection(
        chosen: LabyrinthRoleProfile,
        reasons: List<String>,
        planningSource: String,
        candidates: List<LabyrinthCharacterMatch>,
        frameWidth: Int,
        frameHeight: Int,
        actionSafe: Boolean,
        safetyNote: String? = null,
        allBlocked: Boolean = false,
    ): LabyrinthRoleRewardChoiceDecision {
        val chosenMatch = candidates.firstOrNull { match ->
            match.characterId?.let(::canonicalLabyrinthRoleId) == chosen.characterId
        } ?: return LabyrinthRoleRewardChoiceDecision.Wait("推荐角色不在当前可靠候选中")
        val slotIndex = SLOT_IDS.indexOf(chosenMatch.slotId)
        if (slotIndex < 0) return LabyrinthRoleRewardChoiceDecision.Wait("推荐角色槽位无法映射到选择按钮")
        val buttonRect = ReferenceFitMapper.map(
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            referenceSize = STANDARD_REFERENCE,
            referenceRect = BUTTON_RECTS[slotIndex],
        ) ?: return LabyrinthRoleRewardChoiceDecision.Wait("角色选择按钮无法映射到当前画面")
        return LabyrinthRoleRewardChoiceDecision.Select(
            characterId = chosen.characterId,
            displayName = chosen.displayName,
            buttonRect = buttonRect,
            explanation = reasons,
            actionSafe = actionSafe,
            safetyNote = safetyNote,
            planningSource = planningSource,
            allConfidentCandidatesBlocked = allBlocked, chosenCandidateBlocked = allBlocked,
        )
    }

    internal companion object {
        fun selectionButtonRect(slotId: String, frameWidth: Int, frameHeight: Int): EntryPixelRect? {
            val index = SLOT_IDS.indexOf(slotId)
            if (index < 0) return null
            return ReferenceFitMapper.map(frameWidth, frameHeight, STANDARD_REFERENCE, BUTTON_RECTS[index])
        }
        private val STANDARD_REFERENCE = EntryReferenceSize(1920, 1080)
        val SLOT_IDS = listOf("role_reward_left", "role_reward_center", "role_reward_right")
        val BUTTON_RECTS = listOf(
            EntryReferenceRect(260, 810, 290, 155),
            EntryReferenceRect(815, 810, 290, 155),
            EntryReferenceRect(1370, 810, 290, 155),
        )
    }
}

private val COMBINED_MEMBER_TO_CANONICAL_ROLE = mapOf(
    "1183" to "1807",
    "1184" to "1807",
    "1204" to "1808",
    "1205" to "1808",
    "1206" to "1808",
    "1217" to "1809",
    "1218" to "1809",
    "1243" to "1810",
    "1244" to "1810",
    "1281" to "1811",
    "1282" to "1811",
)

internal fun canonicalLabyrinthRoleId(characterId: String): String =
    COMBINED_MEMBER_TO_CANONICAL_ROLE[characterId] ?: characterId

private fun formatConfidence(value: Double): String = "%.3f".format(value)

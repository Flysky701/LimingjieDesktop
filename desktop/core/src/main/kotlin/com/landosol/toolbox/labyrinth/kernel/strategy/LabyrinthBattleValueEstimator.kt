package com.landosol.toolbox.labyrinth.kernel.strategy

import com.landosol.toolbox.labyrinth.LabyrinthBattleModelStyle
import com.landosol.toolbox.labyrinth.LabyrinthCharacterAttribute
import com.landosol.toolbox.labyrinth.LabyrinthRelicMark
import com.landosol.toolbox.labyrinth.LabyrinthRoleDecisionContext
import com.landosol.toolbox.labyrinth.LabyrinthRoleProfile
import com.landosol.toolbox.labyrinth.LabyrinthTeamScorer
import com.landosol.toolbox.labyrinth.canonicalLabyrinthRoleId
import com.landosol.toolbox.labyrinth.formatBattleWinProbability
import com.landosol.toolbox.labyrinth.kernel.planning.BattleEncounterOrigin
import com.landosol.toolbox.labyrinth.kernel.planning.BattleExam
import com.landosol.toolbox.labyrinth.kernel.planning.BattleIncomeRules
import com.landosol.toolbox.labyrinth.kernel.planning.BattleOutcome
import com.landosol.toolbox.labyrinth.kernel.planning.BattleOutcomeResult
import com.landosol.toolbox.labyrinth.kernel.planning.BattleTimingModel
import com.landosol.toolbox.labyrinth.kernel.planning.EnhancementEffects
import com.landosol.toolbox.labyrinth.kernel.planning.PassEstimate
import com.landosol.toolbox.labyrinth.kernel.planning.remainingGameSeconds
import com.landosol.toolbox.labyrinth.withKnownRoleIdentities
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

const val BATTLE_MODEL_GOLD_CAP = 10_000

/** Database unit_id is the catalog key. The existing scorer uses the supplied character profile. */
data class BattleRosterUnit(
    val unitId: Int,
    val profile: LabyrinthRoleProfile,
    val roleId: Int = 0,
    val talentId: Int = 0,
)

data class BattleValueContext(
    val questId: Int,
    val area: Int,
    val difficulty: Int,
    val ownedUnits: List<BattleRosterUnit>,
    val ruleContext: LabyrinthRoleDecisionContext,
    val relicIds: List<Int> = emptyList(),
    val markStacks: List<Int> = emptyList(),
    val alphaRupee: Int? = null,
    val reviveAvailable: Boolean = false,
    /** Optional observed wave, in catalog slot order. */
    val enemyIds: List<Int>? = null,
    val strategyStyle: LabyrinthBattleModelStyle = LabyrinthBattleModelStyle.BALANCED,
    val isBossBattle: Boolean = false,
    val isExBattle: Boolean = false,
    val isFinalBoss: Boolean = false,
    val origin: BattleEncounterOrigin = BattleEncounterOrigin.MAP,
    val enhanceNodeIds: Set<Int>? = null,
    val startingTeamIndex: Int = 1,
    val blockedCharacterIds: Set<String> = emptySet(),
    val totalJoinedUnitCount: Int? = null,
) {
    val canonicalBlockedCharacterIds: Set<String> = blockedCharacterIds.mapTo(mutableSetOf(), ::canonicalLabyrinthRoleId)
    val combatOwnedUnits = if (canonicalBlockedCharacterIds.isEmpty()) ownedUnits else ownedUnits.filterNot {
        canonicalLabyrinthRoleId(it.profile.characterId) in canonicalBlockedCharacterIds
    }
    val effectiveTotalJoinedUnitCount = totalJoinedUnitCount ?: ownedUnits.size

    init {
        require(effectiveTotalJoinedUnitCount >= combatOwnedUnits.size)
        require(ownedUnits.all { it.unitId > 0 } && ownedUnits.distinctBy { it.unitId }.size == ownedUnits.size)
        require(ownedUnits.distinctBy { it.profile.characterId }.size == ownedUnits.size)
    }

    fun roleCounts() = (1..8).map { role -> combatOwnedUnits.count { it.roleId == role } }
    fun talentCounts() = (1..5).map { talent -> combatOwnedUnits.count { it.talentId == talent } }
}

data class BattleValue(
    val pWin: Double, val pTimeout: Double, val pWipe: Double,
    val damageMean: Double, val damageLogStd: Double, val winRemTime: Double,
    val winRemTimeStd: Double? = null,
    val pWinEpistemicStd: Double? = null,
    val clusterWinProbs: List<Double> = emptyList(),
)

internal fun BattleValue.conservativeWinProbability(questId: Int? = null): Double {
    // Ignore the first two points of spread, then subtract half the excess, capped at five points.
    val penalty = (((pWinEpistemicStd ?: 0.0) - 0.02) * 0.5).coerceIn(0.0, 0.05)
    val adjusted = pWin - penalty
    val floor = if (questId == BattleExam.UNRECOGNIZED_QUEST && clusterWinProbs.size == 4) clusterWinProbs.min() else adjusted
    return minOf(adjusted, floor).coerceIn(0.0, 1.0)
}

internal fun battleTeamUtility(
    value: BattleValue,
    style: LabyrinthBattleModelStyle,
    isBossBattle: Boolean,
    reviveAvailable: Boolean,
    questId: Int? = null,
): Double {
    val p = value.conservativeWinProbability(questId)
    val beta = if (!isBossBattle && reviveAvailable) {
        style.speedUtilityWeight * style.reviveSpeedMultiplier
    } else style.speedUtilityWeight
    return ln(maxOf(p, 1e-6)) + beta * p * value.winRemTime.coerceIn(0.0, 1.0)
}

internal fun combinedMultiTeamPassProb(values: List<BattleValue>, questId: Int? = null): Double {
    if (values.isEmpty()) return 0.0
    if (values.size == 1) return values[0].conservativeWinProbability(questId)
    val pIndep = 1.0 - values.fold(1.0) { miss, value -> miss * (1.0 - value.conservativeWinProbability(questId)) }
    val totalDamage = values.sumOf { it.damageMean.coerceIn(0.0, 1.0) }
    val totalVar = values.sumOf {
        val std = exp(it.damageLogStd).coerceIn(0.15, 0.35)
        std * std
    }
    val rawDamage = if (totalDamage <= 0.0) 0.0
        else normalCdf((totalDamage - 1.15) / sqrt(totalVar)).coerceAtMost(0.98)
    val pDamage = if (values.size == 2 && values.maxOf { it.conservativeWinProbability(questId) } < 0.20) {
        rawDamage.coerceAtMost(0.68)
    } else rawDamage
    return maxOf(pIndep, pDamage).coerceIn(0.0, 1.0)
}

private fun normalCdf(z: Double): Double {
    // Abramowitz & Stegun 7.1.26, with absolute erf error below 1.5e-7.
    val x = abs(z) / sqrt(2.0)
    val t = 1.0 / (1.0 + 0.3275911 * x)
    val polynomial =
        (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t
    val tail = polynomial * exp(-x * x) / 2.0
    return if (z < 0.0) tail else 1.0 - tail
}

internal const val PASS_RATE_CLOSE_BAND = 0.02

internal data class EvaluatedTeam(val unitIds: List<Int>, val value: BattleValue, val utility: Double = 0.0)

/** IDs within a candidate are already sorted by both generators. */
internal val battleTeamIdOrder = Comparator<EvaluatedTeam> { a, b ->
    for (i in 0 until minOf(a.unitIds.size, b.unitIds.size)) {
        val order = a.unitIds[i].compareTo(b.unitIds[i])
        if (order != 0) return@Comparator order
    }
    a.unitIds.size.compareTo(b.unitIds.size)
}

internal class OrderedBattlePackEvaluator(
    private val exam: BattleExam,
    private val effects: EnhancementEffects,
    private val timing: BattleTimingModel = BattleTimingModel(),
    // The ONNX timer is conditional on a full-HP solo win. No continuation label is available.
    private val continuationWinRemRatio: Double = 0.5,
    private val startingTeamIndex: Int = 1,
) {
    private val coinPriority = exam.area == 3 && exam.isBoss && !exam.isFinalBoss

    fun evaluate(teams: List<EvaluatedTeam>): PassEstimate {
        val values = teams.map { it.value }
        val outcomes = mutableListOf<BattleOutcome>()
        var passed = 0.0
        var expectedTeams = 0.0
        var priorPlaySec = 0.0
        for ((index, value) in values.withIndex()) {
            val count = index + 1
            expectedTeams += 1.0 - passed
            val cumulative = maxOf(passed, combinedMultiTeamPassProb(values.subList(0, count), exam.questId))
            val teamIndex = startingTeamIndex + index
            val ratio = (if (teamIndex == 1) value.winRemTime else continuationWinRemRatio).coerceIn(0.0, 1.0)
            val seconds = remainingGameSeconds(ratio, exam.limitSeconds)
            val gold = BattleIncomeRules.goldOnWin(exam.kind, teamIndex, seconds, exam.isFinalBoss, effects, exam.origin, exam.eventAward)
            fun outcome(mass: Double, result: BattleOutcomeResult) {
                val win = result == BattleOutcomeResult.WIN
                if (mass > 0.0) outcomes += BattleOutcome(
                    mass, result, count, teamIndex.takeIf { win }, ratio.takeIf { win }, seconds.takeIf { win },
                    if (win) gold else 0, timing.realElapsedSec(result, count, exam.limitSeconds, seconds, priorPlaySec),
                )
            }
            outcome(cumulative - passed, BattleOutcomeResult.WIN)
            passed = cumulative
            // Split residual failures using the timeout/wipe head conditional on a loss.
            val loss = value.pTimeout + value.pWipe
            val timeoutShare = if (loss > 0.0) (value.pTimeout / loss).coerceIn(0.0, 1.0) else 1.0
            if (count == values.size) {
                val failure = 1.0 - passed
                outcome(failure * timeoutShare, BattleOutcomeResult.TIMEOUT)
                outcome(failure * (1.0 - timeoutShare), BattleOutcomeResult.WIPE)
            } else {
                priorPlaySec += timeoutShare * timing.playSeconds(BattleOutcomeResult.TIMEOUT, exam.limitSeconds) +
                    (1.0 - timeoutShare) * timing.playSeconds(BattleOutcomeResult.WIPE, exam.limitSeconds)
            }
        }
        return PassEstimate(
            passed, expectedTeams, values.map { it.pWin }, teams.map { it.unitIds }, source = BattleValueSource.MODEL,
            firstTeamKillProb = if (startingTeamIndex == 1) values.first().conservativeWinProbability(exam.questId) else 0.0,
            predictedWinRemRatio = if (startingTeamIndex == 1) values.first().winRemTime.coerceIn(0.0, 1.0) else continuationWinRemRatio,
            predictedWinRemRatioStd = if (startingTeamIndex == 1) values.first().winRemTimeStd else null,
            outcomes = outcomes,
            expectedGold = outcomes.sumOf { it.probability * (it.goldEstimate ?: 0) },
            expectedRealTimeSec = outcomes.sumOf { it.probability * it.realElapsedSec }, retryOverheadSec = timing.retrySec,
        )
    }

    /** Enumerate legal orders over the caller's bounded shortlist. Find pBest before breaking ties. */
    fun select(
        pool: List<EvaluatedTeam>, maxTeams: Int, legalLeads: Set<List<Int>>? = null,
        withinTier: Boolean = true,
        checkCancelled: (() -> Unit)? = null,
    ): PassEstimate? {
        if (pool.isEmpty() || maxTeams < 1) return null
        val ordered = pool.sortedWith(battleTeamIdOrder)
        val conflicts = Array(if (maxTeams == 1) 0 else ordered.size) { i ->
            BooleanArray(ordered.size) { j -> ordered[i].unitIds.any { it in ordered[j].unitIds } }
        }
        val chosen = IntArray(maxTeams)
        val values = ArrayList<BattleValue>(maxTeams)
        fun visit(previous: Double, consume: (Double) -> Unit) {
            com.landosol.toolbox.labyrinth.kernel.planning.checkPlanningCancellation(checkCancelled)
            val depth = values.size
            for ((index, candidate) in ordered.withIndex()) {
                if (depth == 0 && legalLeads != null && candidate.unitIds !in legalLeads) continue
                if ((0 until depth).any { conflicts[index][chosen[it]] }) continue
                chosen[depth] = index
                values += candidate.value
                val passed = maxOf(previous, combinedMultiTeamPassProb(values, exam.questId))
                consume(passed)
                if (values.size < maxTeams) visit(passed, consume)
                values.removeAt(depth)
            }
        }
        var pBest = 0.0
        visit(0.0) { pBest = maxOf(pBest, it) }
        val bestTier = BattleConfidenceTier.classify(pBest)
        var best: PassEstimate? = null
        var bestDamage = 0.0
        visit(0.0) { passed ->
            if (passed < pBest - PASS_RATE_CLOSE_BAND || (withinTier && BattleConfidenceTier.classify(passed) != bestTier)) return@visit
            val estimate = evaluate(List(values.size) { ordered[chosen[it]] })
            val damage = values.sumOf { it.damageMean }
            val incumbent = best
            val preference = when {
                incumbent == null -> 1
                coinPriority -> compareValuesBy(estimate, incumbent, { it.firstTeamKillProb }, { it.expectedGold }, { -it.expectedRealTimeSec })
                else -> compareValuesBy(estimate, incumbent, { it.predictedWinRemRatio }, { -it.expectedRealTimeSec })
                    .takeIf { it != 0 } ?: damage.compareTo(bestDamage)
            }
            // Depth-first traversal is lexicographic, including shorter equal prefixes.
            if (preference > 0) {
                best = estimate
                bestDamage = damage
            }
        }
        return best?.let { it.copy(selectionReason = reason(it, pBest)) }
    }

    fun reason(estimate: PassEstimate, pBest: Double? = null): String = buildString {
        append("通关率 ").append(formatBattleWinProbability(estimate.pPass))
        if (pBest != null) {
            append("（最高 ").append(formatBattleWinProbability(pBest)).append("，接近范围 2 个百分点）")
            append(if (coinPriority) "，优先首队击杀与金币" else "，优先速杀与耗时")
        }
        append("，首队击杀 ").append(formatBattleWinProbability(estimate.firstTeamKillProb))
        if (estimate.outcomes.all { it.goldEstimate != null }) {
            append("，预计 ").append(estimate.expectedGold.roundToInt()).append(" 币")
        } else append("，事件奖励待确认")
        append("，现实耗时 ").append(estimate.expectedRealTimeSec.roundToInt()).append(" 秒")
    }
}

fun interface LabyrinthBattleValueEstimator {
    /** One result per candidate in input order. A team has 1–5 distinct owned database unit IDs. */
    fun estimate(context: BattleValueContext, candidates: List<List<Int>>): List<BattleValue>
}

enum class BattleValueSource { RULE, MODEL }

@Serializable
enum class BattleConfidenceTier(val label: String) {
    SAFE("稳妥推荐"),
    MARGINAL("边缘尝试"),
    UNSAFE("无稳过队"),
    ;

    companion object {
        const val SAFE_THRESHOLD = 0.70
        const val MARGINAL_THRESHOLD = 0.50

        fun classify(pWin: Double): BattleConfidenceTier = when {
            pWin >= SAFE_THRESHOLD -> SAFE
            pWin >= MARGINAL_THRESHOLD -> MARGINAL
            else -> UNSAFE
        }
    }
}

@Serializable
enum class BattleModelDecisionStatus(val label: String) {
    ADOPTED("NN选队"),
    LOW_CONFIDENCE_FALLBACK("NN低胜率回退"),
    NO_QUEST_ID("缺关卡ID"),
    CONTEXT_UNAVAILABLE("上下文不完整"),
    MODEL_DISABLED("模型未启用"),
    LOAD_OR_INFERENCE_FAILED("模型异常回退"),
    NO_ELIGIBLE_CANDIDATE("无合法候选"),
}

@Serializable
data class BattleModelTrace(
    val status: BattleModelDecisionStatus,
    val questId: Int? = null,
    val detail: String? = null,
)

data class BattleQuestCatalogMeta(
    val bucket: String,
    val canonicalWaveSig: String,
    val dbVersion: String = "",
)

@Serializable
data class BattleModelAssessment(
    val tier: BattleConfidenceTier,
    val pWin: Double,
    val winRemTime: Double,
    val damageMean: Double,
    val evaluatedCandidates: Int,
    val adopted: Boolean,
    val jointWinProbability: Double? = null,
    val plannedTeams: List<List<String>> = emptyList(),
    val teamWinProbabilities: List<Double> = emptyList(),
    val autoDowngradedToMultiTeam: Boolean = false,
    val adoptionNote: String? = null,
    val ruleLeadWinProbability: Double? = null,
    val firstTeamKillProbability: Double? = null,
    val expectedGold: Double? = null,
    val expectedRealTimeSec: Double? = null,
    val rankingReason: String? = null,
    val conservativePWin: Double? = null,
    val pWinEpistemicStd: Double? = null,
    val winRemTimeStd: Double? = null,
    val clusterWinProbs: List<Double> = emptyList(),
)

data class BattleValueEstimate(
    val values: List<BattleValue>,
    val source: BattleValueSource,
    val fallbackReason: String? = null,
)

interface ContextualBattleValueEstimator : LabyrinthBattleValueEstimator {
    val supportsUnknownNormal: Boolean get() = false
    fun estimateWithSource(context: BattleValueContext, candidates: List<List<Int>>): BattleValueEstimate
    fun unitAffinities(context: BattleValueContext): Map<Int, Double>? = null
    fun unitSpeedAffinities(context: BattleValueContext): Map<Int, Double>? = null
    fun stateValue(context: BattleValueContext): Double? = null
    fun stateValueRemTime(context: BattleValueContext): Double? = null
    fun questCatalogMeta(questId: Int): BattleQuestCatalogMeta? = null
    override fun estimate(context: BattleValueContext, candidates: List<List<Int>>): List<BattleValue> =
        estimateWithSource(context, candidates).values
}

internal fun labyrinthCharacterIdToUnitId(characterId: String): Int? =
    canonicalLabyrinthRoleId(characterId).toIntOrNull()?.takeIf { it > 0 }?.let { it * 100 + 1 }

internal fun labyrinthRoleClassToId(roleClass: String?): Int = when (roleClass) {
    "攻击者" -> 1
    "破防者" -> 2
    "增益者" -> 3
    "减益者" -> 4
    "增幅者" -> 5
    "治疗者" -> 6
    "掩护者" -> 7
    "妨碍者" -> 8
    else -> 0
}

internal fun labyrinthAttributeToTalentId(attribute: LabyrinthCharacterAttribute?): Int = when (attribute) {
    LabyrinthCharacterAttribute.FIRE -> 1
    LabyrinthCharacterAttribute.WATER -> 2
    LabyrinthCharacterAttribute.WIND -> 3
    LabyrinthCharacterAttribute.LIGHT -> 4
    LabyrinthCharacterAttribute.DARK -> 5
    else -> 0
}

internal fun labyrinthMarkStacksForModel(markStacks: Map<LabyrinthRelicMark, Int>): List<Int> = listOf(
    LabyrinthRelicMark.ACCELERATION,
    LabyrinthRelicMark.DEBUFF,
    LabyrinthRelicMark.CRITICAL,
    LabyrinthRelicMark.ENHANCEMENT,
    LabyrinthRelicMark.DEFENSE,
).map { markStacks[it] ?: 0 }

internal fun buildBattleValueContext(
    acquiredCharacterIds: Collection<String>,
    profiles: Map<String, LabyrinthRoleProfile>,
    questId: Int,
    area: Int,
    difficulty: Int,
    ruleContext: LabyrinthRoleDecisionContext,
    relicIds: List<Int>,
    markStacksByMark: Map<LabyrinthRelicMark, Int>,
    alphaRupee: Int?,
    reviveAvailable: Boolean,
    strategyStyle: LabyrinthBattleModelStyle = LabyrinthBattleModelStyle.BALANCED,
    isBossBattle: Boolean = false,
    isExBattle: Boolean = false,
    isFinalBoss: Boolean = false,
    origin: BattleEncounterOrigin = BattleEncounterOrigin.MAP,
    enhanceNodeIds: Set<Int>? = null,
    blockedCharacterIds: Set<String> = emptySet(),
    totalJoinedUnitCount: Int? = null,
): BattleValueContext? {
    val canonicalIds = acquiredCharacterIds.map(::canonicalLabyrinthRoleId).distinct()
    val knownProfiles = profiles.withKnownRoleIdentities(canonicalIds)
    val seenUnitIds = hashSetOf<Int>()
    val ownedUnits = canonicalIds.map { id ->
        val unitId = labyrinthCharacterIdToUnitId(id)?.takeIf { it > 0 } ?: return null
        if (unitId / 100 != id.toIntOrNull() || !seenUnitIds.add(unitId)) return null
        val profile = knownProfiles.getValue(id)
        if (canonicalLabyrinthRoleId(profile.characterId) != id) return null
        BattleRosterUnit(
            unitId,
            if (profile.characterId == id) profile else profile.copy(characterId = id),
            labyrinthRoleClassToId(profile.roleClass),
            labyrinthAttributeToTalentId(profile.attribute),
        )
    }
    return BattleValueContext(
        questId = questId, area = area, difficulty = difficulty, ownedUnits = ownedUnits, ruleContext = ruleContext,
        relicIds = relicIds, markStacks = labyrinthMarkStacksForModel(markStacksByMark),
        alphaRupee = alphaRupee, reviveAvailable = reviveAvailable,
        strategyStyle = strategyStyle, isBossBattle = isBossBattle,
        isExBattle = isExBattle, isFinalBoss = isFinalBoss, origin = origin, enhanceNodeIds = enhanceNodeIds,
        blockedCharacterIds = blockedCharacterIds, totalJoinedUnitCount = totalJoinedUnitCount,
    )
}

/** Heuristic approximation: map the nonnegative formation score s to s/(s+50), including scores
 * above 100. Use this ratio for win, damage and remaining time, split losses evenly and assume
 * a fixed damage standard deviation of 0.25. The planner keeps its original score and gates.
 */
class RuleBattleValueEstimator(private val scorer: LabyrinthTeamScorer) : LabyrinthBattleValueEstimator {
    override fun estimate(context: BattleValueContext, candidates: List<List<Int>>): List<BattleValue> {
        val profiles = context.ownedUnits.associate { it.unitId to it.profile }
        return candidates.map { ids ->
            val evaluation = scorer.evaluate(ids.map(profiles::getValue), context.ruleContext)
            val win = evaluation.score / (evaluation.score + 50.0)
            val loss = (1.0 - win) / 2
            BattleValue(win, loss, loss, win, ln(0.25), win)
        }
    }
}

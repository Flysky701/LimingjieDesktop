package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.LabyrinthBossCatalog
import com.landosol.toolbox.labyrinth.LabyrinthBossEncounterCatalog
import com.landosol.toolbox.labyrinth.LabyrinthRelicMark
import com.landosol.toolbox.labyrinth.LabyrinthRoleDecisionContext
import com.landosol.toolbox.labyrinth.LabyrinthRoleProfile
import com.landosol.toolbox.labyrinth.LabyrinthTeamOptimizer
import com.landosol.toolbox.labyrinth.hasEligibleVanguardAtActualFront
import com.landosol.toolbox.labyrinth.isEligibleBattleVanguard
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleRosterUnit
import com.landosol.toolbox.labyrinth.kernel.strategy.BATTLE_MODEL_GOLD_CAP
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValue
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueContext
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueSource
import com.landosol.toolbox.labyrinth.kernel.strategy.ContextualBattleValueEstimator
import com.landosol.toolbox.labyrinth.kernel.strategy.EvaluatedTeam
import com.landosol.toolbox.labyrinth.kernel.strategy.OrderedBattlePackEvaluator
import com.landosol.toolbox.labyrinth.kernel.strategy.battleTeamIdOrder
import com.landosol.toolbox.labyrinth.kernel.strategy.buildBattleValueContext
import com.landosol.toolbox.labyrinth.kernel.strategy.conservativeWinProbability

class ModelBattlePassEstimator(
    private val estimator: ContextualBattleValueEstimator,
    private val profiles: Map<String, LabyrinthRoleProfile>,
    private val optimizer: LabyrinthTeamOptimizer? = null,
    private val requireLeadVanguard: Boolean = true,
    private val timing: BattleTimingModel = BattleTimingModel(),
) : SeedAwareBattlePassEstimator {
    override val supportsUnknownNormal: Boolean get() = estimator.supportsUnknownNormal

    private data class EstimateCacheKey(
        val routeStateOnly: Boolean,
        val questId: Int,
        val area: Int,
        val difficulty: Int,
        val isBoss: Boolean,
        val isEx: Boolean,
        val isFinalBoss: Boolean,
        val maxTeams: Int,
        val origin: BattleEncounterOrigin,
        val eventAward: Int?,
        val owned: List<String>,
        val blocked: List<String>,
        val gold: Int?,
        val limitSeconds: Double,
        val relics: List<Int>,
        val marks: Map<LabyrinthRelicMark, Int>,
        val enhanceNodeIds: Set<Int>?,
        val reviveAvailable: Boolean,
        val supportsUnknownNormal: Boolean,
        val seedTeams: List<List<Int>>,
    )

    private val estimateCacheLock = Any()
    private val estimateCache = object : LinkedHashMap<EstimateCacheKey, PassEstimate?>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<EstimateCacheKey, PassEstimate?>): Boolean =
            size > MAX_ESTIMATE_CACHE_ENTRIES
    }

    private fun cacheKey(
        routeStateOnly: Boolean,
        state: PlanningState,
        exam: BattleExam,
        seedTeams: List<List<Int>> = emptyList(),
    ): EstimateCacheKey = EstimateCacheKey(
        routeStateOnly = routeStateOnly,
        questId = exam.questId,
        area = exam.area,
        difficulty = state.difficulty,
        isBoss = exam.isBoss,
        isEx = exam.isEx,
        isFinalBoss = exam.isFinalBoss,
        maxTeams = exam.maxTeams,
        origin = exam.origin,
        eventAward = exam.eventAward,
        owned = state.ownedCharacterIds.canonicalRoleIds().toList(),
        blocked = state.canonicalBlockedCharacterIds.toList(),
        gold = state.alphaRupee?.coerceIn(0, BATTLE_MODEL_GOLD_CAP),
        limitSeconds = exam.limitSeconds,
        relics = state.relicIds.sorted(),
        marks = state.markStacks,
        enhanceNodeIds = state.enhanceNodeIds,
        reviveAvailable = state.reviveAvailable,
        supportsUnknownNormal = supportsUnknownNormal,
        seedTeams = seedTeams,
    )

    internal fun clearCache() = synchronized(estimateCacheLock) { estimateCache.clear() }

    internal fun cachedEstimate(state: PlanningState, exam: BattleExam, routeStateOnly: Boolean = false): PassEstimate? {
        if (routeStateOnly && state.blockedPolicyActive) return null
        val key = cacheKey(routeStateOnly, state, exam)
        return synchronized(estimateCacheLock) { estimateCache[key] }
    }

    /** Zero-latency view that returns only previously computed NN estimates without invoking ONNX. */
    fun cacheOnlyView(): BattlePassEstimator = object : BattlePassEstimator {
        override val supportsUnknownNormal: Boolean get() = this@ModelBattlePassEstimator.supportsUnknownNormal
        override fun estimate(state: PlanningState, exam: BattleExam): PassEstimate? =
            cachedEstimate(state, exam, routeStateOnly = false)
                ?: cachedEstimate(state, exam, routeStateOnly = true)
    }

    private fun context(state: PlanningState, exam: BattleExam, fullOwned: List<String>): BattleValueContext? {
        checkPlanningCancellation(state.checkCancelled)
        val combatOwned = fullOwned.filterNot(state.canonicalBlockedCharacterIds::contains)
        val unknownNormal = exam.questId == BattleExam.UNRECOGNIZED_QUEST && !exam.isBoss && !exam.isEx && supportsUnknownNormal
        if (combatOwned.size < (if (unknownNormal) 1 else TEAM_SIZE) || combatOwned.any { it !in profiles } || exam.maxTeams < 1) return null
        val encounter = if (exam.isBoss) {
            LabyrinthBossEncounterCatalog.forUnitId(LabyrinthBossCatalog.unitIdForQuest(exam.area, exam.questId))
        } else null
        val defense = state.markStacks[LabyrinthRelicMark.DEFENSE] ?: 0
        if (defense < 0) return null
        val baseRule = LabyrinthRoleDecisionContext(
            defenseMarkStacks = defense,
            targetCount = encounter?.targetCount ?: 1,
            optimizeBossVanguardSynergy = exam.isBoss,
            encounterStrategy = encounter,
            currentArea = exam.area,
            frontlineSurvivalGateEnabled = requireLeadVanguard,
        )
        val gate = optimizer?.scoringConfig?.vanguardGate(baseRule)
        val poolHasVanguard = combatOwned.any { profiles.getValue(it).isEligibleBattleVanguard(baseRule, gate) }
        val rule = baseRule.copy(
            frontlineSurvivalGateEnabled = requireLeadVanguard &&
                (!unknownNormal || (combatOwned.size > TEAM_SIZE && poolHasVanguard)),
        )
        return buildBattleValueContext(
            combatOwned, profiles, exam.questId, exam.area, state.difficulty, rule,
            state.relicIds.sorted(), state.markStacks, state.alphaRupee, state.reviveAvailable,
            isBossBattle = exam.isBoss, isExBattle = exam.isEx, isFinalBoss = exam.isFinalBoss,
            origin = exam.origin, enhanceNodeIds = state.enhanceNodeIds,
            blockedCharacterIds = state.canonicalBlockedCharacterIds, totalJoinedUnitCount = fullOwned.size,
        )
    }

    /** Cheap state-only estimate for ordinary route battles, where no formation is selected. */
    internal fun estimateRouteState(state: PlanningState, exam: BattleExam): PassEstimate? {
        if (state.blockedPolicyActive || exam.isBoss || exam.isEx || exam.origin != BattleEncounterOrigin.MAP ||
            (exam.questId == BattleExam.UNRECOGNIZED_QUEST && !supportsUnknownNormal)
        ) return null
        val key = cacheKey(routeStateOnly = true, state, exam)
        synchronized(estimateCacheLock) {
            if (key in estimateCache) return estimateCache[key]
        }
        val context = context(state, exam, key.owned) ?: return null
        if (context.ownedUnits.size <= TEAM_SIZE) return null
        val remainingRatio = estimator.stateValueRemTime(context)?.takeIf { it in 0.0..1.0 } ?: return null
        val pWin = estimator.stateValue(context)?.takeIf { it in 0.0..1.0 } ?: return null
        if (requireLeadVanguard && candidates(context.ownedUnits, context.ruleContext, 1, emptySet()).isEmpty()) return null

        // The state heads have no timeout/wipe split. Use the route solver's wipe prior for a loss.
        val value = BattleValue(pWin, 0.0, 1.0 - pWin, 0.0, 0.0, remainingRatio)
        return packEvaluator(state, exam).evaluate(listOf(EvaluatedTeam(emptyList(), value))).copy(selectedTeams = emptyList()).also { result ->
            synchronized(estimateCacheLock) { estimateCache[key] = result }
        }
    }

    override fun estimate(state: PlanningState, exam: BattleExam, seedTeams: List<List<Int>>): PassEstimate? {
        val key = cacheKey(routeStateOnly = false, state, exam, seedTeams)
        synchronized(estimateCacheLock) {
            if (key in estimateCache) return estimateCache[key]
        }
        val context = context(state, exam, key.owned) ?: return null
        val rule = context.ruleContext
        val affinities = estimator.unitAffinities(context).orEmpty()
        var remaining = context.ownedUnits.sortedWith(
            compareByDescending<BattleRosterUnit> { affinities[it.unitId] ?: Double.NEGATIVE_INFINITY }
                .thenBy { it.unitId },
        )
        val teamCount = if (exam.isBoss) minOf(exam.maxTeams, (remaining.size / TEAM_SIZE).coerceAtLeast(1), 3) else 1
        val evaluated = linkedMapOf<List<Int>, EvaluatedTeam>()
        val byId = context.ownedUnits.associateBy { it.unitId }
        val evaluator = packEvaluator(state, exam)
        // Reserve inference budget for disjoint continuations; the provisional lead only seeds the next round.
        for (index in 0 until teamCount) {
            checkPlanningCancellation(state.checkCancelled)
            val roundRule = rule.copy(frontlineSurvivalGateEnabled = index == 0 && rule.frontlineSurvivalGateEnabled)
            val budget = (MAX_CANDIDATES - evaluated.size) / (teamCount - index)
            val teams = candidates(remaining, roundRule, budget, evaluated.keys, seedTeams)
            if (teams.isNotEmpty()) {
                val estimate = estimator.estimateWithSource(context, teams)
                if (estimate.source != BattleValueSource.MODEL || estimate.values.size != teams.size ||
                    estimate.values.any { it.pWin !in 0.0..1.0 }
                ) return null
                teams.zip(estimate.values).forEach { (team, value) -> evaluated[team] = EvaluatedTeam(team, value) }
            }
            val available = remaining.mapTo(hashSetOf()) { it.unitId }
            val best = evaluated.values.filter { team -> team.unitIds.all { it in available } }.minWithOrNull(
                compareByDescending<EvaluatedTeam> { it.value.conservativeWinProbability(exam.questId) }.thenByDescending { it.value.winRemTime }
                    .thenByDescending { it.value.damageMean }.then(battleTeamIdOrder),
            ) ?: return null
            val selected = best.unitIds.toSet()
            remaining = remaining.filterNot { it.unitId in selected }
        }
        val gate = optimizer?.scoringConfig?.vanguardGate(rule)
        val legalLeads = if (rule.frontlineSurvivalGateEnabled) evaluated.keys.filterTo(hashSetOf()) { ids ->
            ids.map { byId.getValue(it).profile }.hasEligibleVanguardAtActualFront(rule, gate)
        } else null
        return evaluator.select(evaluated.values.toList(), teamCount, legalLeads, withinTier = false, checkCancelled = state.checkCancelled).also { result ->
            if (result != null) synchronized(estimateCacheLock) { estimateCache[key] = result }
        }
    }

    private fun packEvaluator(state: PlanningState, exam: BattleExam) =
        OrderedBattlePackEvaluator(exam, EnhancementEffects(state.enhanceNodeIds, state.relicIds), timing)

    private fun candidates(
        ranked: List<BattleRosterUnit>,
        rule: LabyrinthRoleDecisionContext,
        budget: Int,
        evaluated: Set<List<Int>>,
        seedTeams: List<List<Int>> = emptyList(),
    ): List<List<Int>> {
        val gate = optimizer?.scoringConfig?.vanguardGate(rule)
        fun legal(team: List<BattleRosterUnit>) = !rule.frontlineSurvivalGateEnabled ||
            team.map { it.profile }.hasEligibleVanguardAtActualFront(rule, gate)

        val byUnitId = ranked.associateBy { it.unitId }
        val legalSeedRosters = seedTeams.mapNotNull { team ->
            if (team.size == TEAM_SIZE && team.distinct().size == TEAM_SIZE && team.all { it in byUnitId }) {
                team.map { byUnitId.getValue(it) }
            } else null
        }.filter(::legal)

        val vanguardSeeds = sequence {
            if (rule.frontlineSurvivalGateEnabled) {
                for (front in ranked) {
                    val position = front.profile.position ?: continue
                    if (!front.profile.isEligibleBattleVanguard(rule, gate)) continue
                    val followers = ranked.asSequence().filter {
                        val other = it.profile.position
                        it != front && other != null &&
                            (other > position || (other == position && it.profile.isEligibleBattleVanguard(rule, gate)))
                    }.take(TEAM_SIZE - 1).toList()
                    if (followers.size == TEAM_SIZE - 1) yield(listOf(front) + followers)
                }
            }
        }
        val lead = ranked.take(TEAM_SIZE).takeIf(::legal) ?: vanguardSeeds.firstOrNull() ?: legalSeedRosters.firstOrNull() ?: return emptyList()
        val seeds = sequence {
            yieldAll(legalSeedRosters)
            yield(lead)
            if (optimizer != null) {
                val shortlist = (lead + ranked).distinct().take(RULE_SEED_ROSTER_SIZE)
                val byCharacter = shortlist.associateBy { it.profile.characterId }
                val formations = optimizer.rankedBattleFormations(shortlist.map { it.profile }, rule)
                for (formation in formations.take(MAX_RULE_SEEDS)) {
                    yield(formation.members.map { byCharacter.getValue(it.characterId) })
                }
            }
            yieldAll(ranked.chunked(TEAM_SIZE).asSequence().filter { it.size == TEAM_SIZE })
            yieldAll(vanguardSeeds)
            val byRuleScore = ranked.sortedByDescending { (_, profile) ->
                profile.effectiveUserScore ?: maxOf(profile.physicalDamagePotential ?: 0.0, profile.magicDamagePotential ?: 0.0)
            }
            yield(byRuleScore.take(TEAM_SIZE))
            for (order in listOf(ranked, byRuleScore)) {
                val (magic, physical) = order.partition { (_, profile) ->
                    (profile.magicDamagePotential ?: 0.0) > (profile.physicalDamagePotential ?: 0.0)
                }
                yield((magic + physical).take(TEAM_SIZE))
                yield((physical + magic).take(TEAM_SIZE))
            }
            for (talent in ranked.map { it.talentId }.distinct().filter { it in 1..5 }) {
                val (same, other) = ranked.partition { it.talentId == talent }
                yield((same + other).take(TEAM_SIZE))
                val (sameByScore, otherByScore) = byRuleScore.partition { it.talentId == talent }
                yield((sameByScore + otherByScore).take(TEAM_SIZE))
            }
            for (incoming in ranked) {
                if (incoming in lead) continue
                for (outgoing in lead.asReversed()) yield(lead - outgoing + incoming)
            }
        }
        return seeds.filter(::legal).map { team -> team.map { it.unitId }.sorted() }
            .filterNot { it in evaluated }.distinct().take(budget).toList()
    }

    private companion object {
        const val TEAM_SIZE = 5
        const val MAX_CANDIDATES = 48
        const val MAX_RULE_SEEDS = 6
        const val RULE_SEED_ROSTER_SIZE = 12
        const val MAX_ESTIMATE_CACHE_ENTRIES = 128
    }
}

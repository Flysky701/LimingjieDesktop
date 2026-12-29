package com.landosol.toolbox.labyrinth.kernel.strategy

import com.landosol.toolbox.labyrinth.LabyrinthBattleBlockConstraint
import com.landosol.toolbox.labyrinth.LabyrinthRoleProfile
import com.landosol.toolbox.labyrinth.LabyrinthTeamOptimizer
import com.landosol.toolbox.labyrinth.canonicalLabyrinthRoleId
import com.landosol.toolbox.labyrinth.formatBattleWinProbability
import com.landosol.toolbox.labyrinth.hasEligibleVanguardAtActualFront
import com.landosol.toolbox.labyrinth.isEligibleBattleVanguard
import com.landosol.toolbox.labyrinth.kernel.planning.BattleExam
import com.landosol.toolbox.labyrinth.kernel.planning.EnhancementEffects
import com.landosol.toolbox.labyrinth.kernel.planning.PassEstimate
import com.landosol.toolbox.labyrinth.labyrinthBattleTeamSignature

internal class ModelGuidedBattleTeamSearcher(
    private val estimator: ContextualBattleValueEstimator,
    private val optimizer: LabyrinthTeamOptimizer?,
) {
    data class Result(
        val teams: List<List<LabyrinthRoleProfile>>,
        val assessment: BattleModelAssessment,
    )

    sealed interface Outcome {
        data class Resolved(val result: Result) : Outcome
        data class Fallback(val status: BattleModelDecisionStatus, val reason: String?) : Outcome
    }

    fun search(
        valueContext: BattleValueContext,
        eligibleProfiles: List<LabyrinthRoleProfile>,
        ruleTeams: List<List<String>>,
        failedTeamSignatures: Set<String>,
        requestedBossTeamCount: Int,
        supplementLead: Boolean,
        blockedCharacterIds: Set<String> = emptySet(),
    ): Result? = (searchOutcome(
        valueContext, eligibleProfiles, ruleTeams, failedTeamSignatures, requestedBossTeamCount, supplementLead,
        blockedCharacterIds = blockedCharacterIds,
    ) as? Outcome.Resolved)?.result

    fun searchOutcome(
        valueContext: BattleValueContext,
        eligibleProfiles: List<LabyrinthRoleProfile>,
        ruleTeams: List<List<String>>,
        failedTeamSignatures: Set<String>,
        requestedBossTeamCount: Int,
        supplementLead: Boolean,
        autoDowngradeBossMaxTeams: Int = 1,
        blockedCharacterIds: Set<String> = emptySet(),
    ): Outcome {
        val noEligibleCandidate = Outcome.Fallback(
            BattleModelDecisionStatus.NO_ELIGIBLE_CANDIDATE, "无满足前排与排除约束的合法候选队",
        )
        val constraint = if (blockedCharacterIds.isEmpty()) null else LabyrinthBattleBlockConstraint(
            eligibleProfiles.map(LabyrinthRoleProfile::characterId), blockedCharacterIds,
        )
        val teamSize = constraint?.targetTeamSize ?: minOf(TEAM_SIZE, eligibleProfiles.size)
        if (teamSize == 0) return noEligibleCandidate
        val bossTeamCap = constraint?.bossTeamCap(3, valueContext.startingTeamIndex) ?: 3
        if (bossTeamCap == 0) return noEligibleCandidate
        fun searchId(id: String): String = if (constraint == null) id else canonicalLabyrinthRoleId(id)
        val ownedByCharacter = valueContext.ownedUnits.associateBy { searchId(it.profile.characterId) }
        val candidates = if (constraint == null) eligibleProfiles else eligibleProfiles.mapNotNull { role ->
            val id = searchId(role.characterId)
            when {
                id !in constraint.candidatePoolIds -> null
                id == role.characterId -> role
                else -> role.copy(characterId = id)
            }
        }.distinctBy(LabyrinthRoleProfile::characterId)
        val eligibleByUnitId = candidates.associateBy {
            ownedByCharacter[it.characterId]?.unitId ?: return Outcome.Fallback(
                BattleModelDecisionStatus.CONTEXT_UNAVAILABLE, "模型上下文缺少可用角色 ${it.characterId}",
            )
        }
        val lockedUnitIds = constraint?.lockedCharacterIds.orEmpty().mapTo(hashSetOf()) {
            ownedByCharacter.getValue(it).unitId
        }
        val unblockedUnitIds = eligibleByUnitId.filterValues {
            constraint == null || it.characterId in constraint.unblockedIds
        }.keys
        val context = valueContext.ruleContext
        val isBoss = valueContext.isBossBattle || requestedBossTeamCount > 1 || context.optimizeBossVanguardSynergy
        val questId = valueContext.questId
        val unknownNormal = questId == BattleExam.UNRECOGNIZED_QUEST && !isBoss && !valueContext.isExBattle && estimator.supportsUnknownNormal
        val exam = BattleExam(valueContext.questId, valueContext.area, isBoss, isEx = valueContext.isExBattle,
            isFinalBoss = valueContext.isFinalBoss, origin = valueContext.origin)
        val evaluator = OrderedBattlePackEvaluator(exam, EnhancementEffects(valueContext.enhanceNodeIds, valueContext.relicIds),
            startingTeamIndex = valueContext.startingTeamIndex)
        val teamPriority = compareByDescending<EvaluatedTeam> { it.utility }
            .thenByDescending { it.value.conservativeWinProbability(questId) }
            .thenByDescending { it.value.damageMean }
            .thenByDescending { it.value.winRemTime }
            .then(battleTeamIdOrder)
        val requireVanguard = context.frontlineSurvivalGateEnabled && !supplementLead
        val vanguardGate = optimizer?.scoringConfig?.vanguardGate(context)
        val positionOrder = compareBy<Int> { eligibleByUnitId.getValue(it).position ?: Int.MAX_VALUE }
            .thenBy { eligibleByUnitId.getValue(it).characterId }
        val affinities = estimator.unitAffinities(valueContext).orEmpty()
        val affinityOrder = compareByDescending<Int> { affinities[it] ?: Double.NEGATIVE_INFINITY }.thenBy { it }
        val speedAffinities = estimator.unitSpeedAffinities(valueContext).orEmpty()
        val speedOrder = compareByDescending<Int> { speedAffinities.getValue(it) }.then(affinityOrder)
        val talentByUnitId = valueContext.ownedUnits.associate { it.unitId to it.talentId }
        val canonicalOwnedByChar = valueContext.ownedUnits.associate {
            canonicalLabyrinthRoleId(it.profile.characterId) to it.unitId
        }
        val failedUnitIdSets = failedTeamSignatures.mapNotNull { signature ->
            val unitSet = signature.split(',').mapNotNull { canonicalOwnedByChar[it.trim()] }.toSet()
            unitSet.takeIf { it.isNotEmpty() }
        }
        fun maxFailedOverlap(ids: List<Int>): Int =
            if (failedUnitIdSets.isEmpty()) 0 else failedUnitIdSets.maxOf { failed -> ids.count { it in failed } }
        val ruleSeeds = ruleTeams.mapNotNull { team ->
            if (constraint != null && !constraint.isLegalTeam(team)) return@mapNotNull null
            team.map { ownedByCharacter[searchId(it)]?.unitId ?: return@mapNotNull null }.sorted()
        }

        fun rankCandidates(
            availableIds: Set<Int>,
            enforceVanguard: Boolean,
            ruleSeeds: List<List<Int>>,
            evaluated: MutableMap<List<Int>, EvaluatedTeam>,
            lockedIds: Set<Int> = emptySet(),
        ): Outcome.Fallback? {
            val selectableIds = availableIds - lockedIds
            val lockedTeam = lockedIds.toList()
            val choiceSize = teamSize - lockedIds.size
            val byPosition = selectableIds.sortedWith(positionOrder)
            val byAffinity = selectableIds.sortedWith(affinityOrder)
            val bySpeed = selectableIds.filter { it in speedAffinities }.sortedWith(speedOrder)
            val byRuleScore = byAffinity.sortedByDescending {
                val profile = eligibleByUnitId.getValue(it)
                profile.effectiveUserScore ?: maxOf(profile.physicalDamagePotential ?: 0.0, profile.magicDamagePotential ?: 0.0)
            }

            fun evaluate(candidates: Sequence<List<Int>>, budget: Int): Outcome.Fallback? {
                val pending = linkedSetOf<List<Int>>()
                for (candidate in candidates) {
                    if (candidate.size != teamSize || candidate.distinct().size != teamSize) continue
                    if (candidate.any { it !in availableIds } || !candidate.containsAll(lockedIds)) continue
                    val ids = candidate.sorted()
                    if (ids in evaluated || ids in pending) continue
                    val candidateProfiles = ids.map(eligibleByUnitId::getValue)
                    if (enforceVanguard && !candidateProfiles.hasEligibleVanguardAtActualFront(context, vanguardGate)) continue
                    if (failedTeamSignatures.isNotEmpty() &&
                        labyrinthBattleTeamSignature(candidateProfiles.map { it.characterId }) in failedTeamSignatures
                    ) continue
                    pending += ids
                    if (pending.size == budget) break
                }
                for (batch in pending.chunked(BATCH_SIZE)) {
                    val estimate = estimator.estimateWithSource(valueContext, batch)
                    if (estimate.source != BattleValueSource.MODEL) {
                        return Outcome.Fallback(BattleModelDecisionStatus.LOAD_OR_INFERENCE_FAILED, estimate.fallbackReason)
                    }
                    if (estimate.values.size != batch.size) {
                        return Outcome.Fallback(BattleModelDecisionStatus.LOAD_OR_INFERENCE_FAILED, "模型返回的胜率数量与候选队数不一致")
                    }
                    batch.zip(estimate.values).forEach { (ids, value) ->
                        val utility = battleTeamUtility(value, valueContext.strategyStyle, isBoss, valueContext.reviveAvailable, questId)
                        evaluated[ids] = EvaluatedTeam(ids, value, utility)
                    }
                }
                return null
            }

            val choiceSeeds = sequence {
                if (choiceSize == 0) {
                    yield(emptyList())
                    return@sequence
                }
                yieldAll(byAffinity.chunked(choiceSize).asSequence().filter { it.size == choiceSize })
                val seedOrders = listOf(byAffinity, byRuleScore)
                for (talent in 1..5) {
                    for (order in seedOrders) {
                        val (same, other) = order.partition { talentByUnitId[it] == talent }
                        if (same.isNotEmpty()) yield((same + other).take(choiceSize))
                    }
                }
                for (order in seedOrders) {
                    val (magic, physical) = order.partition {
                        val profile = eligibleByUnitId.getValue(it)
                        (profile.magicDamagePotential ?: 0.0) > (profile.physicalDamagePotential ?: 0.0)
                    }
                    if (magic.isNotEmpty()) yield((magic + physical).take(choiceSize))
                    if (physical.isNotEmpty()) yield((physical + magic).take(choiceSize))
                }
                val front = byPosition.take(maxOf(1, byPosition.size / 3)).toSet()
                val (vanguard, rear) = byAffinity.partition { it in front }
                for (count in 1..2) {
                    yield((vanguard.take(count) + rear + vanguard.drop(count)).take(choiceSize))
                }
                if (failedUnitIdSets.isNotEmpty() && selectableIds.size >= choiceSize + 2) {
                    val latestFailed = failedUnitIdSets.last()
                    val nonFailedByAffinity = byAffinity.filter { it !in latestFailed }
                    if (nonFailedByAffinity.size >= choiceSize) {
                        yield(nonFailedByAffinity.take(choiceSize))
                    }
                    for (order in seedOrders) {
                        val retained = order.filter { it in latestFailed }
                        val fresh = order.filter { it !in latestFailed }
                        if (fresh.size >= 2) {
                            yield((retained.take((choiceSize - 2).coerceAtLeast(0)) + fresh).take(choiceSize))
                        }
                        if (fresh.size >= 3) {
                            yield((retained.take((choiceSize - 3).coerceAtLeast(0)) + fresh).take(choiceSize))
                        }
                    }
                    val latestFailedList = byAffinity.filter { it in latestFailed }
                    for (removedPair in combinations(latestFailedList, minOf(2, latestFailedList.size))) {
                        val kept = latestFailedList.filterNot { it in removedPair }
                        if (kept.size + nonFailedByAffinity.size >= choiceSize) {
                            yield((kept + nonFailedByAffinity).take(choiceSize))
                        }
                    }
                }
            }
            val seeds = sequence {
                yieldAll(ruleSeeds)
                val optimizerContext = context.copy(frontlineSurvivalGateEnabled = enforceVanguard)
                val optimizerSeeds = optimizer?.rankedBattleFormations(
                    availableIds.map(eligibleByUnitId::getValue), optimizerContext, failedTeamSignatures, blockedCharacterIds,
                ).orEmpty()
                for (team in optimizerSeeds.take(MAX_RULE_SEEDS)) {
                    yield(team.members.map { ownedByCharacter.getValue(it.characterId).unitId })
                }
                yieldAll(choiceSeeds.map { lockedTeam + it })
            }
            evaluate(seeds, MAX_CANDIDATES)?.let { return it }
            if (evaluated.isEmpty()) {
                val fallback = if (enforceVanguard && lockedIds.isEmpty()) sequence {
                    val knownPositions = byPosition.filter { eligibleByUnitId.getValue(it).position != null }
                    for ((index, frontId) in knownPositions.withIndex()) {
                        val front = eligibleByUnitId.getValue(frontId)
                        if (!front.isEligibleBattleVanguard(context, vanguardGate)) continue
                        val followers = knownPositions.drop(index + 1).filter { id ->
                            val profile = eligibleByUnitId.getValue(id)
                            profile.position != front.position || profile.isEligibleBattleVanguard(context, vanguardGate)
                        }
                        yieldAll(combinations(followers, teamSize - 1).map { listOf(frontId) + it })
                    }
                } else combinations(byAffinity, choiceSize).map { lockedTeam + it }
                evaluate(fallback, 1)?.let { return it }
                if (evaluated.isEmpty()) return null
            }

            if (bySpeed.isNotEmpty() && evaluated.size < MAX_CANDIDATES) {
                val anchor = evaluated.values.minWith(teamPriority).unitIds
                val speedSeeds = sequence {
                    if (bySpeed.size >= choiceSize) yield(lockedTeam + bySpeed.take(choiceSize))
                    yield(lockedTeam + (bySpeed.take(2) + byAffinity).distinct().take(choiceSize))
                    yieldAll(swaps(anchor, bySpeed, 1, lockedIds))
                }
                evaluate(speedSeeds, minOf(8, MAX_CANDIDATES - evaluated.size))?.let { return it }
            }

            for (round in 0 until SEARCH_ROUNDS) {
                val remaining = MAX_CANDIDATES - evaluated.size
                if (remaining == 0) break
                val roundBudget = maxOf(1, remaining / (SEARCH_ROUNDS - round))
                val beam = evaluated.values.sortedWith(teamPriority).take(BEAM_SIZE)
                val before = evaluated.size
                if (failedUnitIdSets.isNotEmpty() && selectableIds.size >= choiceSize + 2) {
                    val diverseNeighbors = sequence {
                        val streams = ArrayDeque(beam.map { team ->
                            swaps(team.unitIds, byAffinity, 2, lockedIds).filter { maxFailedOverlap(it) <= 3 }.iterator()
                        })
                        while (streams.isNotEmpty()) {
                            val stream = streams.removeFirst()
                            if (stream.hasNext()) {
                                yield(stream.next())
                                streams.addLast(stream)
                            }
                        }
                    }
                    val diverseBudget = minOf(roundBudget, maxOf(12, roundBudget / 2))
                    evaluate(diverseNeighbors, diverseBudget)?.let { return it }
                }
                val stillRemaining = MAX_CANDIDATES - evaluated.size
                if (stillRemaining == 0) break
                val normalBudget = maxOf(1, (roundBudget - (evaluated.size - before)).coerceAtLeast(1))
                val speedBudget = minOf(stillRemaining, normalBudget) / 8
                val beforeSpeed = evaluated.size
                if (bySpeed.isNotEmpty() && speedBudget > 0) {
                    evaluate(beam.asSequence().flatMap { swaps(it.unitIds, bySpeed, 1, lockedIds) }, speedBudget)?.let { return it }
                }
                val neighbors = sequence {
                    val streams = ArrayDeque(beam.flatMap { team ->
                        (1..2).map { swaps(team.unitIds, byAffinity, it, lockedIds).iterator() }
                    })
                    while (streams.isNotEmpty()) {
                        val stream = streams.removeFirst()
                        if (stream.hasNext()) {
                            yield(stream.next())
                            streams.addLast(stream)
                        }
                    }
                }
                evaluate(neighbors, minOf(stillRemaining, normalBudget) - (evaluated.size - beforeSpeed))?.let { return it }
                if (evaluated.size == before) break
            }
            return null
        }

        val evaluated = linkedMapOf<List<Int>, EvaluatedTeam>()
        rankCandidates(eligibleByUnitId.keys, requireVanguard, ruleSeeds, evaluated, lockedUnitIds)?.let { return it }
        if (evaluated.isEmpty()) return noEligibleCandidate

        val ranked = evaluated.values.sortedWith(teamPriority)
        val bossSoloEstimate = if (exam.isBoss && exam.area == 3 && !exam.isFinalBoss && requestedBossTeamCount == 1)
            evaluator.select(ranked, 1) else null
        val rawLeadSolo = bossSoloEstimate?.selectedTeams?.single()?.let(evaluated::getValue) ?: ranked.first()
        val unblockedFullTeamSlots = unblockedUnitIds.size / TEAM_SIZE
        val autoDowngraded = requestedBossTeamCount == 1 && autoDowngradeBossMaxTeams > 1 &&
            rawLeadSolo.value.conservativeWinProbability() < valueContext.strategyStyle.bossSoloMinPWin &&
            unblockedFullTeamSlots >= 2 && bossTeamCap >= 2
        val effectiveTeamCount = minOf(
            if (autoDowngraded) autoDowngradeBossMaxTeams else requestedBossTeamCount,
            unblockedFullTeamSlots.coerceAtLeast(1),
            bossTeamCap,
        )
        val leadSolo = if (effectiveTeamCount == 1 && failedUnitIdSets.isNotEmpty() && maxFailedOverlap(rawLeadSolo.unitIds) >= 4) {
            val bestDiverse = ranked.firstOrNull { maxFailedOverlap(it.unitIds) <= 3 }
            val leadProbability = rawLeadSolo.value.conservativeWinProbability(questId)
            val diverseProbability = bestDiverse?.value?.conservativeWinProbability(questId) ?: 0.0
            val acceptDiverse = bestDiverse != null && when {
                failedUnitIdSets.size >= 2 ->
                    diverseProbability >= BattleConfidenceTier.MARGINAL_THRESHOLD || leadProbability - diverseProbability <= 0.20
                else ->
                    leadProbability - diverseProbability <= 0.08
            }
            if (acceptDiverse) requireNotNull(bestDiverse) else rawLeadSolo
        } else {
            rawLeadSolo
        }
        // Multi-team capacity implies a full unblocked lead pool, so every team in the packing
        // input, including the lead, contains only unblocked units.
        var estimate = if (effectiveTeamCount > 1) {
            packTeams(evaluator, effectiveTeamCount, evaluated)
        } else if (leadSolo == rawLeadSolo && bossSoloEstimate != null) bossSoloEstimate
        else evaluator.evaluate(listOf(leadSolo))
        val supplements = linkedMapOf<List<Int>, EvaluatedTeam>()
        if (estimate.selectedTeams.size < effectiveTeamCount) {
            val remainingIds = unblockedUnitIds - estimate.selectedTeams.flatten().toSet()
            if (remainingIds.size >= TEAM_SIZE) {
                rankCandidates(remainingIds, enforceVanguard = false, ruleSeeds = emptyList(), evaluated = supplements)
                    ?.let { return it }
                if (supplements.isNotEmpty()) {
                    estimate = packTeams(evaluator, effectiveTeamCount, evaluated, supplements)
                }
            }
        }
        val packing = estimate.selectedTeams.map { evaluated[it] ?: supplements.getValue(it) }
        val joint = estimate.pPass.takeIf { packing.size >= 2 }
        val lead = packing.first().value
        val effectiveProb = estimate.pPass
        val tier = BattleConfidenceTier.classify(effectiveProb)
        val ruleValues = mutableListOf<BattleValue>()
        if (ruleSeeds.isNotEmpty()) {
            val usedRuleUnits = hashSetOf<Int>()
            val ruleTeamLimit = effectiveTeamCount.coerceAtLeast(1)
            for (ids in ruleSeeds) {
                if (ruleValues.size == ruleTeamLimit) break
                val team = evaluated[ids] ?: supplements[ids] ?: continue
                if (ids.any { it in usedRuleUnits }) continue
                usedRuleUnits += ids
                ruleValues += team.value
            }
        }
        val ruleLeadProb = ruleValues.firstOrNull()?.pWin
        val adoptionNote = if (tier == BattleConfidenceTier.UNSAFE && !unknownNormal && ruleValues.isNotEmpty()) {
            val ruleProb = combinedMultiTeamPassProb(ruleValues, questId)
            val ruleTotalDamage = ruleValues.sumOf { it.damageMean }
            val nnTotalDamage = packing.sumOf { it.value.damageMean }
            if (effectiveProb >= ruleProb + 0.15 ||
                (packing.size >= 2 && nnTotalDamage >= ruleTotalDamage + 0.25)) {
                "NN低胜率优选（${formatBattleWinProbability(effectiveProb)} 优于规则队 ${formatBattleWinProbability(ruleProb)}）"
            } else null
        } else null
        val teams = packing.map { team -> team.unitIds.sortedWith(positionOrder).map(eligibleByUnitId::getValue) }
        return Outcome.Resolved(Result(
            teams,
            BattleModelAssessment(
                tier, lead.pWin, lead.winRemTime, lead.damageMean, evaluated.size + supplements.size,
                // A rule fallback would discard the matchup floor used to select this formation.
                adopted = tier != BattleConfidenceTier.UNSAFE || adoptionNote != null || unknownNormal && lead.clusterWinProbs.size == 4,
                jointWinProbability = joint,
                plannedTeams = teams.map { team -> team.map(LabyrinthRoleProfile::characterId) },
                teamWinProbabilities = packing.map { it.value.pWin },
                autoDowngradedToMultiTeam = autoDowngraded,
                adoptionNote = adoptionNote,
                ruleLeadWinProbability = ruleLeadProb,
                firstTeamKillProbability = estimate.firstTeamKillProb,
                expectedGold = estimate.expectedGold.takeIf { estimate.outcomes.all { outcome -> outcome.goldEstimate != null } },
                expectedRealTimeSec = estimate.expectedRealTimeSec,
                rankingReason = estimate.selectionReason ?: evaluator.reason(estimate),
                conservativePWin = lead.conservativeWinProbability(questId).takeIf {
                    lead.pWinEpistemicStd != null || unknownNormal && lead.clusterWinProbs.size == 4
                },
                pWinEpistemicStd = lead.pWinEpistemicStd,
                winRemTimeStd = lead.winRemTimeStd,
                clusterWinProbs = lead.clusterWinProbs,
            ),
        ))
    }

    private fun swaps(team: List<Int>, order: List<Int>, count: Int, lockedIds: Set<Int>): Sequence<List<Int>> = sequence {
        val available = order.filterNot { it in team }
        val outgoing = combinations(team.filterNot(lockedIds::contains), count).toList()
        for (incoming in combinations(available, count)) {
            for (removed in outgoing) yield(team.filterNot { it in removed } + incoming)
        }
    }

    private fun combinations(ids: List<Int>, count: Int, start: Int = 0): Sequence<List<Int>> = sequence {
        if (count == 0) {
            yield(emptyList())
        } else {
            for (index in start..(ids.size - count)) {
                yieldAll(combinations(ids, count - 1, index + 1).map { listOf(ids[index]) + it })
            }
        }
    }

    private fun packTeams(
        evaluator: OrderedBattlePackEvaluator, maxTeams: Int, leads: Map<List<Int>, EvaluatedTeam>,
        supplements: Map<List<Int>, EvaluatedTeam> = emptyMap(),
    ): PassEstimate {
        val byPass = compareByDescending<EvaluatedTeam> { it.value.conservativeWinProbability() }
            .thenByDescending { it.utility }.then(battleTeamIdOrder)
        val byDamage = compareByDescending<EvaluatedTeam> { it.value.damageMean }.then(byPass)
        fun shortlist(pool: Collection<EvaluatedTeam>) =
            pool.sortedWith(byPass).take(PACK_POOL_LIMIT) + pool.sortedWith(byDamage).take(PACK_POOL_LIMIT)
        val pool = (shortlist(leads.values) + shortlist(supplements.values)).distinctBy { it.unitIds }
        return requireNotNull(evaluator.select(pool, maxTeams, legalLeads = leads.keys))
    }

    private companion object {
        const val TEAM_SIZE = 5
        const val MAX_CANDIDATES = 384
        const val MAX_RULE_SEEDS = 32
        const val BATCH_SIZE = 64
        const val BEAM_SIZE = 8
        const val SEARCH_ROUNDS = 3
        const val PACK_POOL_LIMIT = 48
    }
}

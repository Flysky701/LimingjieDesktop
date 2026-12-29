package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.automation.AutomationSessionId
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleModelDecisionStatus
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleRosterUnit
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValue
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueContext
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueEstimate
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueSource
import com.landosol.toolbox.labyrinth.kernel.strategy.ContextualBattleValueEstimator
import com.landosol.toolbox.labyrinth.kernel.strategy.ModelGuidedBattleTeamSearcher
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleCharacterMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleElementFilter
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleScrollbarObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleTeamObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleTeamRecognitionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LabyrinthBlockedTeamSelectionTest {
    private val context = LabyrinthRoleDecisionContext(0, frontlineSurvivalGateEnabled = false)
    private val scorer = LabyrinthTeamScorer(LabyrinthTeamScoringConfig((1..5).associateWith { 0.0 }))
    private val optimizer = LabyrinthTeamOptimizer(scorer, searchThreads = 1)
    private val rules = LabyrinthTeamPlanSearcher(
        optimizer, LabyrinthTeamPlanSearchConfig(70.0, 60.0, 40.0, 100.0, 50.0, 30.0, 110.0),
    )

    @Test fun sharedConstraintCanonicalizesEligibilityAndBlocks() {
        val constraint = LabyrinthBattleBlockConstraint(listOf("1183", "1184", "r1", "r2", "r3", "r4"), setOf("1184", "r4"))
        assertEquals(setOf("1807", "r1", "r2", "r3", "r4"), constraint.eligibleIds)
        assertEquals(setOf("r1", "r2", "r3"), constraint.lockedCharacterIds)
        assertEquals(setOf("1807", "r4"), constraint.backfillPoolIds)
        assertEquals(2, constraint.requiredBackfillCount)
        assertTrue(constraint.isLegalTeam(listOf("1184", "r1", "r2", "r3", "r4")))
        assertFalse(constraint.isLegalTeam(listOf("1184", "1183", "r1", "r2", "r3")))
        val empty = LabyrinthBattleBlockConstraint(emptyList(), setOf("r1"))
        assertFalse(empty.isLegalTeam(emptyList()))
        assertEquals(0, empty.bossTeamCap(3))
    }

    @Test fun constrainedRuleAndModelCandidatesShareTheSameTeamSizeAndBackfillMatrix() {
        for ((unblockedCount, blockedCount) in listOf(4 to 4, 5 to 4, 2 to 2)) {
            val (roster, blocked) = roster(unblockedCount, blockedCount)
            val expectedUnblocked = roster.take(unblockedCount).map { it.characterId }.toSet()
            val expectedSize = minOf(5, roster.size)
            val estimator = FakeEstimator(blocked)
            val valueContext = modelContext(roster)
            val illegalRuleSeed = roster.takeLast(5).map { it.characterId }
            val model = requireNotNull(ModelGuidedBattleTeamSearcher(estimator, optimizer).search(
                valueContext, roster, listOf(illegalRuleSeed), emptySet(), 1, false, blocked,
            ))
            val rule = rules.search(roster, context, blocked)
            val formations = optimizer.rankedFormations(roster, context, blockedCharacterIds = blocked)
            for (team in listOf(rule.teams.single().members, model.teams.single()) + formations.map { it.members }) {
                val ids = team.map { it.characterId }.toSet()
                assertEquals(expectedSize, ids.size)
                assertEquals(expectedUnblocked, ids - blocked)
            }
            assertTrue(estimator.evaluated.isNotEmpty())
            estimator.evaluated.forEach { ids ->
                assertEquals(expectedSize, ids.size)
                assertEquals(expectedUnblocked, ids - blocked)
            }
        }
    }

    @Test fun actualFrontIncludesLockedMembersDuringRuleAndModelSearch() {
        val (base, blocked) = roster(4, 2)
        val roster = base.mapIndexed { index, role ->
            when (index) {
                0 -> role.copy(position = 2, roleClass = "掩护者", functions = LabyrinthRoleFunctions(reliableVanguard = 100.0))
                4 -> role.copy(position = 1)
                else -> role.copy(position = index + 2)
            }
        }
        val gated = context.copy(frontlineSurvivalGateEnabled = true)
        val expected = (roster.take(4) + roster.last()).map { it.characterId }.toSet()
        val rule = rules.initialSearch(roster, gated, blocked).teams.single()
        assertEquals(expected, rule.members.map { it.characterId }.toSet())
        // With no optimizer, model seed ranking and fallback must apply the same front gate.
        val estimator = FakeEstimator(blocked)
        val model = requireNotNull(ModelGuidedBattleTeamSearcher(estimator, null).search(
            modelContext(roster).copy(ruleContext = gated), roster, emptyList(), emptySet(), 1, false, blocked,
        ))
        assertEquals(expected, model.teams.single().map { it.characterId }.toSet())
        assertEquals(listOf(expected), estimator.evaluated)
    }

    @Test fun veryAggressiveFallsBackWhenItsLegalPoolNeedsAProtector() {
        val aggressive = LabyrinthFrontlineSurvivalMode.VERY_AGGRESSIVE
        for (unblockedCount in listOf(4, 5)) {
            val (base, blocked) = roster(unblockedCount, 4)
            val roster = listOf(base.first().copy(roleClass = "掩护者")) + base.drop(1)
            val ids = roster.map { it.characterId }
            val rulePlanner = planner(roster)
            val selection = rulePlanner.formationCandidateSelection(ids, aggressive, blocked, blockedPolicyRevision = 3L)
            assertEquals(LabyrinthFrontlineSurvivalMode.STABLE, selection.effectiveMode)
            assertEquals(LabyrinthBattleFormationFallbackReason.INSUFFICIENT_NON_PROTECTORS, selection.fallbackReason)
            assertEquals(ids, selection.characterIds)
            assertEquals(3L, selection.blockedPolicyRevision)
            val first = ready(rulePlanner.initialRecommendation(
                ids, context.copy(frontlineSurvivalMode = aggressive), blockedCharacterIds = blocked,
            ))
            val firstIds = first.members.map { it.characterId }
            assertEquals(LabyrinthFrontlineSurvivalMode.STABLE, first.formationMode)
            assertEquals(selection.fallbackReason, first.formationFallbackReason)
            assertTrue(ids.first() in firstIds)
            assertEquals(5 - unblockedCount, firstIds.count { it in blocked })
            val estimator = FakeEstimator(blocked)
            val modeled = ready(planner(roster, estimator).initialRecommendation(
                ids, context.copy(frontlineSurvivalMode = aggressive), battleValueContext = modelContext(roster),
                blockedCharacterIds = blocked,
            ))
            assertEquals(BattleModelDecisionStatus.ADOPTED, modeled.modelTrace?.status)
            assertEquals(selection.effectiveMode, modeled.formationMode)
            assertEquals(selection.fallbackReason, modeled.formationFallbackReason)
            assertTrue(estimator.evaluated.all { ids.first() in it && it.count(blocked::contains) == 5 - unblockedCount })
            val failed = labyrinthBattleTeamSignature(firstIds)
            val retry = rulePlanner.retryRecommendation(
                ids, context.copy(frontlineSurvivalMode = aggressive), setOf(failed), blockedCharacterIds = blocked,
            )
            if (unblockedCount == 5) {
                assertTrue(retry is LabyrinthBattleTeamRecommendationResult.Unavailable)
            } else {
                val retried = ready(retry)
                assertEquals(ids.take(4).toSet(), retried.members.map { it.characterId }.toSet() - blocked)
                assertFalse(failed == labyrinthBattleTeamSignature(retried.members.map { it.characterId }))
            }
        }
    }

    @Test fun veryAggressiveFiltersOnlyOptionalBackfillProtectors() {
        val (base, blocked) = roster(4, 2)
        val roster = base.mapIndexed { i, role -> if (i == 4) role.copy(roleClass = "掩护者") else role }
        val planner = planner(roster)
        val selection = planner.formationCandidateSelection(
            roster.map { it.characterId }, LabyrinthFrontlineSurvivalMode.VERY_AGGRESSIVE, blocked,
        )
        assertEquals(LabyrinthFrontlineSurvivalMode.VERY_AGGRESSIVE, selection.effectiveMode)
        assertEquals((roster.take(4) + roster.last()).map { it.characterId }, selection.characterIds)
        assertEquals(LabyrinthBattleFormationFallbackReason.INSUFFICIENT_NON_PROTECTORS,
            planner.formationCandidateSelection(
                roster.dropLast(1).map { it.characterId }, LabyrinthFrontlineSurvivalMode.VERY_AGGRESSIVE, blocked,
            ).fallbackReason,
        )
        val failed = labyrinthBattleTeamSignature(selection.characterIds)
        val retry = ready(planner.retryRecommendation(
            roster.map { it.characterId }, context.copy(frontlineSurvivalMode = LabyrinthFrontlineSurvivalMode.VERY_AGGRESSIVE),
            setOf(failed), blockedCharacterIds = blocked,
        ))
        assertEquals(LabyrinthBattleFormationFallbackReason.NO_UNFAILED_FORMATION, retry.formationFallbackReason)
        assertEquals((roster.take(4) + roster[4]).map { it.characterId }.toSet(), retry.members.map { it.characterId }.toSet())
    }

    @Test fun retrySwapsOnlyBackfillAndStopsWhenEveryLegalTeamFailed() {
        val (roster, blocked) = roster(4, 2)
        val locked = roster.take(4).map { it.characterId }
        val candidates = blocked.map { locked + it }
        val failed = candidates.map(::labyrinthBattleTeamSignature).toSet()
        val initialFailure = setOf(failed.first())
        val estimator = FakeEstimator(blocked)
        val searcher = ModelGuidedBattleTeamSearcher(estimator, null)
        val next = rules.fallbackSearch(roster, context, initialFailure, blocked).teams.single()
        val remaining = candidates.last().toSet()
        assertEquals(remaining, next.members.map { it.characterId }.toSet())
        val model = requireNotNull(searcher.search(modelContext(roster), roster, candidates, initialFailure, 1, false, blocked))
        assertEquals(remaining, model.teams.single().map { it.characterId }.toSet())
        assertEquals(listOf(remaining), estimator.evaluated)
        assertTrue(rules.fallbackSearch(roster, context, failed, blocked).teams.isEmpty())
        assertNull(searcher.search(modelContext(roster), roster, candidates, failed, 1, false, blocked))
    }

    @Test fun exSecondFailureHealerRecoveryRespectsBothBlockCases() {
        val ex = context.copy(encounterStrategy = LabyrinthExEncounterStrategy(
            id = "test", identityName = "测试", targetCount = 1,
            requirements = listOf(LabyrinthEncounterRequirement(setOf(LabyrinthEncounterCapability.DOT), label = "持续伤害")),
        ))
        for (unblockedCount in listOf(4, 6)) {
            val (base, blocked) = roster(unblockedCount, 2)
            val expectedHealer = base[5].characterId
            val roster = base.mapIndexed { index, role ->
                if (index == 5 || index == base.lastIndex) {
                    role.copy(roleClass = "治疗者", functions = LabyrinthRoleFunctions(healing = if (index == 5) 80.0 else 100.0))
                } else role
            }
            val ids = roster.map { it.characterId }
            val failed = labyrinthBattleTeamSignature(ids.take(5))
            val retry = ready(planner(roster).retryRecommendation(
                ids, ex, setOf(failed), retryNumber = 2, lastFailedTeamSignature = failed, blockedCharacterIds = blocked,
            ))
            val retryIds = retry.members.map { it.characterId }.toSet()
            assertTrue(retry.reasons.any { it.contains("EX第二次失败生存兜底") })
            assertTrue(expectedHealer in retryIds)
            if (unblockedCount == 4) assertEquals(ids.take(4).toSet(), retryIds - blocked)
            else assertTrue(retryIds.intersect(blocked).isEmpty())
        }
    }

    @Test fun bossCapacityUsesFullUnblockedTeamsInRulesModelAndFormationState() {
        val aggressive = LabyrinthFrontlineSurvivalMode.VERY_AGGRESSIVE
        for ((unblockedCount, expectedTeams) in listOf(9 to 1, 10 to 2, 14 to 2, 15 to 3)) {
            val (roster, blocked) = roster(unblockedCount, 7)
            val ids = roster.map { it.characterId }
            val rule = rules.bossMultiTeamSearch(roster, context, blockedCharacterIds = blocked)
            assertUnblockedBossPack(rule.teams.map { team -> team.members.map { it.characterId } }, blocked, expectedTeams)
            val rec = ready(planner(roster).initialRecommendation(
                ids, context, requestedBossTeamCount = 3, blockedCharacterIds = blocked, blockedPolicyRevision = 12L,
            ))
            assertEquals(expectedTeams, rec.plannedBossTeamCount)
            assertEquals(12L, rec.blockedPolicyRevision)
            for (requested in listOf(1, 3)) {
                val estimator = FakeEstimator(blocked, win = 0.55, preferBossGroups = true)
                val model = ModelGuidedBattleTeamSearcher(estimator, null).searchOutcome(
                    modelContext(roster, boss = true), roster, emptyList(), emptySet(), requested, false,
                    autoDowngradeBossMaxTeams = 3, blockedCharacterIds = blocked,
                ) as ModelGuidedBattleTeamSearcher.Outcome.Resolved
                assertUnblockedBossPack(model.result.assessment.plannedTeams, blocked, expectedTeams)
                assertTrue(estimator.evaluated.all { it.intersect(blocked).isEmpty() })
                assertEquals(requested == 1 && expectedTeams > 1, model.result.assessment.autoDowngradedToMultiTeam)
            }
            assertEquals(expectedTeams, labyrinthAggressiveBossPlannedRemainingTeams(
                aggressive, true, 3, ids.size, 1, unblockedRemainingCount = unblockedCount,
            ))
            assertEquals(expectedTeams, labyrinthAggressiveBossPlannedRemainingTeams(
                LabyrinthFrontlineSurvivalMode.STABLE, true, 3, ids.size, 3, unblockedRemainingCount = unblockedCount,
            ))
        }
    }

    @Test fun laterBossSlotsNeverBackfillAndCanShrinkEvenInStableMode() {
        val (roster, blocked) = roster(4, 6)
        val ids = roster.map { it.characterId }
        val planner = planner(roster)
        val first = rules.bossMultiTeamSearch(roster, context, blockedCharacterIds = blocked)
        assertEquals(1, first.teams.size)
        assertEquals(1, first.teams.single().members.count { it.characterId in blocked })
        val (short, shortBlocked) = roster(2, 2)
        assertEquals(4, rules.bossMultiTeamSearch(short, context, blockedCharacterIds = shortBlocked).teams.single().members.size)
        for (index in 2..3) {
            assertTrue(rules.bossMultiTeamSearch(roster, context, blockedCharacterIds = blocked, teamIndex = index).teams.isEmpty())
            val modelContext = modelContext(roster, boss = true).copy(startingTeamIndex = index)
            val estimator = FakeEstimator(blocked)
            val search = ModelGuidedBattleTeamSearcher(estimator, optimizer).searchOutcome(
                modelContext, roster, emptyList(), emptySet(), 1, true, blockedCharacterIds = blocked,
            )
            assertEquals(BattleModelDecisionStatus.NO_ELIGIBLE_CANDIDATE, (search as ModelGuidedBattleTeamSearcher.Outcome.Fallback).status)
            assertTrue(estimator.evaluated.isEmpty())
            assertTrue(planner.initialRecommendation(
                ids, context, battleValueContext = modelContext, blockedCharacterIds = blocked,
            ) is LabyrinthBattleTeamRecommendationResult.Unavailable)
            assertTrue(planner.retryRecommendation(
                ids, context, emptySet(), allowSupplementLead = true, blockedCharacterIds = blocked, bossTeamIndex = index,
            ) is LabyrinthBattleTeamRecommendationResult.Unavailable)
            assertEquals(1, ready(planner.initialRecommendation(ids, context, allowSupplementLead = true)).plannedBossTeamCount)
            for (mode in listOf(LabyrinthFrontlineSurvivalMode.STABLE, LabyrinthFrontlineSurvivalMode.VERY_AGGRESSIVE)) {
                assertEquals(index - 1, labyrinthAggressiveBossRemainingTeamTarget(
                    mode, true, index, ids.size, (index - 1) * 5, unblockedRemainingCount = 4,
                ))
                assertNull(labyrinthAggressiveBossRemainingTeamTarget(
                    mode, true, index, ids.size, (index - 1) * 5, unblockedRemainingCount = 5,
                ))
            }
        }
    }

    @Test fun cachedBossTeamsAreRecheckedAgainstTheCurrentBlocksAndStamped() {
        val (roster, blocked) = roster(10, 2)
        val ids = roster.map { it.characterId }
        val planner = planner(roster, FakeEstimator(blocked, win = 0.55, preferBossGroups = true))
        val initial = ready(planner.initialRecommendation(
            ids, context, requestedBossTeamCount = 2, battleValueContext = modelContext(roster, boss = true),
            blockedCharacterIds = blocked, blockedPolicyRevision = 31L,
        ))
        assertEquals(31L, initial.blockedPolicyRevision)
        val assessment = requireNotNull(initial.modelAssessment)
        val teams = assessment.plannedTeams
        val second = teams[1]
        val remaining = ids - teams.first().toSet()
        val cached = planner.plannedBossRecommendation(teams, assessment, 2, 301, remaining, emptySet(), context, blocked, 32L)
        assertEquals(32L, cached?.recommendation?.blockedPolicyRevision)
        assertNull(planner.plannedBossRecommendation(
            teams, assessment, 2, 301, remaining, emptySet(), context, blocked + second.first(),
        ))
        assertNull(planner.plannedBossRecommendation(
            teams.take(1), assessment, 1, 301, ids, emptySet(), context, blocked + teams.first().first(),
        ))
        val leadWithBackfill = listOf(teams.first())
        val allButFourBlocked = (ids - teams.first().take(4).toSet()).toSet()
        assertTrue(planner.plannedBossRecommendation(
            leadWithBackfill, assessment, 1, 301, ids, emptySet(), context, allButFourBlocked,
        ) != null)
    }

    @Test fun modelFallbackKeepsTheConstrainedRecommendationAndRevision() {
        val (roster, blocked) = roster(5, 2)
        for ((estimator, status) in listOf(
            FakeEstimator(blocked, source = BattleValueSource.RULE) to BattleModelDecisionStatus.LOAD_OR_INFERENCE_FAILED,
            FakeEstimator(blocked, win = 0.1) to BattleModelDecisionStatus.LOW_CONFIDENCE_FALLBACK,
        )) {
            val rec = ready(planner(roster, estimator).initialRecommendation(
                roster.map { it.characterId }, context, battleValueContext = modelContext(roster),
                blockedCharacterIds = blocked, blockedPolicyRevision = 7L,
            ))
            assertEquals(status, rec.modelTrace?.status)
            assertEquals(7L, rec.blockedPolicyRevision)
            assertEquals(roster.take(5).map { it.characterId }.toSet(), rec.members.map { it.characterId }.toSet())
        }
    }

    @Test fun skipTeamRequiresFiveDistinctVerifiedUnblockedRawSlotsAtPlanAndClickTime() {
        val ids = listOf("r1", "r2", "r3", "r4", "1807")
        val selected = observation(ids.take(4) + "1183")
        val session = AutomationSessionId(1L)
        val selector = LabyrinthBattleTeamSelectionPlanner(emptyMap())
        val held = selector.plan(session, null, selected, holdCurrentTeamRequested = true, blockedPolicyRevision = 2L)
        assertTrue(held.teamReady && held.holdCurrentTeam)
        assertEquals(ids, held.recommendedIds)
        val rect = EntryPixelRect(500, 400, 30, 20)
        assertEquals(LabyrinthBattleTeamExecutionKind.START_BATTLE,
            labyrinthBattleTeamExecutionStep(held, session, null, selected, rect, 1920, 1080)?.kind)
        val strip = selected.selectedCharacters
        val invalidFrames = listOf(
            selected.copy(selectedCharacters = strip.dropLast(1) + strip.last().copy(characterId = null)),
            selected.copy(selectedCharacters = strip.dropLast(1) + strip.last().copy(confidence = 0.1)),
            observation(listOf("r1", "r2", "r3", "1183", "1184")),
            observation(ids + "1184"),
            selected.copy(recognitionState = LabyrinthBattleTeamRecognitionState.WAITING_FOR_STABILITY),
        )
        for (frame in invalidFrames) {
            assertFalse(selector.plan(session, null, frame, holdCurrentTeamRequested = true).holdCurrentTeam)
            assertFalse(held.isStillValid(session, null, frame))
        }
        assertFalse(held.isStillValid(session, null, selected, currentBlockedCharacterIds = setOf("1184")))
        assertNull(labyrinthBattleTeamExecutionStep(
            held, session, null, selected, rect, 1920, 1080, currentBlockedPolicyRevision = 3L,
        ))
    }

    @Test fun blockedCurrentTeamUsesRecommendationDiffAndPolicyRevision() {
        val (base, blocked) = roster(4, 2)
        val roster = base.dropLast(1) + base.last().copy(characterId = "1807")
        val policy = blocked - base.last().characterId + "1184"
        val eligible = roster.dropLast(1)
        val recommendation = ready(planner(roster).initialRecommendation(
            eligible.map { it.characterId }, context, blockedCharacterIds = policy, blockedPolicyRevision = 9L,
        ))
        val session = AutomationSessionId(1L)
        val selector = LabyrinthBattleTeamSelectionPlanner(roster.associateBy { it.characterId })
        val frame = observation(roster.take(4).map { it.characterId } + "1183")
            .copy(visibleCharacters = listOf(match(8, eligible.last().characterId, selected = false)))
        val plan = selector.plan(session, recommendation, frame, holdCurrentTeamRequested = true,
            blockedCharacterIds = policy, blockedPolicyRevision = 9L)
        assertFalse(plan.holdCurrentTeam)
        assertEquals(listOf("1807"), plan.needDeselectIds)
        assertEquals(listOf(eligible.last().characterId), plan.needSelectIds)
        assertEquals(LabyrinthBattleTeamExecutionKind.DESELECT_CHARACTER,
            labyrinthBattleTeamExecutionStep(plan, session, recommendation, frame, null, 1920, 1080)?.kind)
        assertTrue(plan.isStillValid(session, recommendation, frame, currentBlockedCharacterIds = policy - "1184" + "1183"))
        assertFalse(plan.isStillValid(session, recommendation, frame, currentBlockedCharacterIds = emptySet()))
        assertFalse(plan.isStillValid(session, recommendation.copy(blockedPolicyRevision = 8L), frame))
        val mismatched = selector.plan(session, recommendation, frame, blockedCharacterIds = policy, blockedPolicyRevision = 10L)
        assertFalse(mismatched.readyToExecute)
        assertTrue(mismatched.blockedReason.orEmpty().contains("封禁策略版本"))
        val backfilled = selector.plan(
            session, recommendation, observation(eligible.map { it.characterId }), holdCurrentTeamRequested = true,
            blockedCharacterIds = policy, blockedPolicyRevision = 9L,
        )
        assertFalse(backfilled.holdCurrentTeam)
        assertTrue(backfilled.teamReady)
        assertTrue(backfilled.needDeselectIds.isEmpty())
    }

    private fun roster(unblockedCount: Int, blockedCount: Int): Pair<List<LabyrinthRoleProfile>, Set<String>> {
        val roster = List(unblockedCount + blockedCount) { index ->
            val score = if (index < unblockedCount) 70.0 + index else 99.0
            LabyrinthRoleProfile("r${index + 1}", "角色${index + 1}", roleClass = "攻击者",
                damageType = LabyrinthRoleDamageType.PHYSICAL, position = index + 1,
                userScore = score, physicalDamagePotential = score)
        }
        return roster to roster.drop(unblockedCount).map { it.characterId }.toSet()
    }

    private fun planner(roster: List<LabyrinthRoleProfile>, estimator: ContextualBattleValueEstimator? = null) =
        LabyrinthBattleTeamRecommendationPlanner(roster.associateBy { it.characterId }, rules, scorer, estimator)

    private fun modelContext(roster: List<LabyrinthRoleProfile>, boss: Boolean = false) = BattleValueContext(
        301, 3, 1, roster.mapIndexed { index, role -> BattleRosterUnit(index + 1, role) }, context, isBossBattle = boss,
    )

    private fun ready(result: LabyrinthBattleTeamRecommendationResult): LabyrinthBattleTeamRecommendation =
        (result as LabyrinthBattleTeamRecommendationResult.Ready).recommendation

    private fun assertUnblockedBossPack(teams: List<List<String>>, blocked: Set<String>, count: Int) {
        assertEquals(count, teams.size)
        assertTrue(teams.all { it.size == 5 })
        assertEquals(count * 5, teams.flatten().toSet().size)
        assertTrue(teams.flatten().none { it in blocked })
    }

    private fun observation(ids: List<String>) = LabyrinthBattleTeamObservation(
        LabyrinthBattleElementFilter.ALL, emptyList(), emptyList(),
        ids.mapIndexed { index, id -> match(index, id, selected = true) },
        LabyrinthBattleScrollbarObservation(EntryPixelRect(1800, 200, 20, 500), null, false, false, 0.0),
    )

    private fun match(index: Int, id: String, selected: Boolean) = LabyrinthBattleCharacterMatch(
        "slot-$index", id, id, "test", 0.99, EntryPixelRect(index * 20, 100, 16, 16), selected,
    )

    private class FakeEstimator(
        private val blocked: Set<String>,
        private val win: Double = 0.75,
        private val source: BattleValueSource = BattleValueSource.MODEL,
        private val preferBossGroups: Boolean = false,
    ) : ContextualBattleValueEstimator {
        val evaluated = mutableListOf<Set<String>>()

        override fun unitAffinities(context: BattleValueContext): Map<Int, Double> =
            context.ownedUnits.associate { it.unitId to if (it.profile.characterId in blocked) 100.0 else -it.unitId.toDouble() }

        override fun unitSpeedAffinities(context: BattleValueContext): Map<Int, Double> = unitAffinities(context)

        override fun estimateWithSource(context: BattleValueContext, candidates: List<List<Int>>): BattleValueEstimate {
            val characters = context.ownedUnits.associate { it.unitId to it.profile.characterId }
            val values = candidates.map { team ->
                val ids = team.mapTo(linkedSetOf(), characters::getValue)
                evaluated += ids
                val blockedAdvantage = ids.count { it in blocked } * 0.04
                val sameGroup = team.map { (it - 1) / 5 }.distinct().size == 1
                val baseline = if (preferBossGroups && !sameGroup) 0.15 else win
                val probability = (baseline + blockedAdvantage).coerceAtMost(0.99)
                BattleValue(probability, 0.0, 1.0 - probability, probability, 0.0, 0.0)
            }
            return BattleValueEstimate(values, source)
        }
    }
}

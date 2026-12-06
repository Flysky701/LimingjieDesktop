package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.LabyrinthCombatKind
import com.landosol.toolbox.labyrinth.LabyrinthRoleDecisionContext
import com.landosol.toolbox.labyrinth.LabyrinthRoleProfile
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValue
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueContext
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueEstimate
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueSource
import com.landosol.toolbox.labyrinth.kernel.strategy.ContextualBattleValueEstimator
import com.landosol.toolbox.labyrinth.kernel.strategy.EvaluatedTeam
import com.landosol.toolbox.labyrinth.kernel.strategy.ModelGuidedBattleTeamSearcher
import com.landosol.toolbox.labyrinth.kernel.strategy.OrderedBattlePackEvaluator
import com.landosol.toolbox.labyrinth.kernel.strategy.buildBattleValueContext
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import org.junit.Assert.*
import org.junit.Test

class BattleOutcomePlanningTest {
    private val boss = BattleExam(42, 3, isBoss = true, maxTeams = 2, expectedTimeSec = 60.0)
    private val none = EnhancementEffects(emptySet())
    private val state = PlanningState(5, 3, emptySet(), emptySet(), emptyMap(), 0, false, false)

    @Test fun enhancementKnowledgeAndEligibleReceipts() {
        val unknown = EnhancementEffects(null)
        val all = EnhancementEffects(setOf(11, 21, 31, 41), setOf(40009))
        assertNull(unknown.hasBattleGoldBonus)
        assertNull(unknown.shopDiscountPct)
        assertEquals(false, none.hasBattleGoldBonus)
        assertEquals(0, none.shopDiscountPct)
        assertEquals(25, all.shopDiscountPct)
        assertEquals(true, all.hasOpeningGoldBonus)
        assertEquals(true, all.hasExtraGuildRelic)
        assertEquals(4000, all.openingGoldBonus)
        val bonus = EnhancementEffects(setOf(41))
        val guild9 = EnhancementEffects(emptySet(), setOf(40009))
        assertEquals(3000, guild9.openingGoldBonus)
        fun gold(kind: LabyrinthCombatKind, team: Int, seconds: Double, effects: EnhancementEffects) =
            BattleIncomeRules.goldOnWin(kind, team, seconds, false, effects)

        val cases = listOf(
            Triple(LabyrinthCombatKind.NORMAL, 1, 40.0) to 400,
            Triple(LabyrinthCombatKind.EX, 1, 40.0) to 700,
            Triple(LabyrinthCombatKind.BOSS, 1, 40.0) to 2700,
            Triple(LabyrinthCombatKind.BOSS, 2, 20.0) to 1600,
            Triple(LabyrinthCombatKind.BOSS, 3, 20.0) to 200,
        )
        for ((inputs, base) in cases) {
            val (kind, team, sec) = inputs
            assertEquals(base, gold(kind, team, sec, none))
            assertEquals(base * 3 / 2, gold(kind, team, sec, bonus))
            assertEquals(base * 7 / 10, gold(kind, team, sec, guild9))
            assertEquals(base * 3 / 2 * 7 / 10, gold(kind, team, sec, all))
        }
        assertEquals(3, gold(LabyrinthCombatKind.NORMAL, 1, 0.59, guild9))
        assertEquals(4, gold(LabyrinthCombatKind.NORMAL, 1, 0.59, all))
        assertEquals(0, BattleIncomeRules.goldOnWin(LabyrinthCombatKind.BOSS, null, null, true, all))
        assertNull(BattleIncomeRules.goldOnWin(LabyrinthCombatKind.BOSS, null, 40.0, false, none))
        assertNull(BattleIncomeRules.goldOnWin(LabyrinthCombatKind.NORMAL, 1, null, false, none))
        assertEquals(1735, BattleIncomeRules.goldOnWin(LabyrinthCombatKind.EX, 1, 40.0, false, all,
            BattleEncounterOrigin.EVENT, eventAward = 1000))
    }

    private fun team(id: Int, win: Double, timer: Double) =
        EvaluatedTeam(listOf(id), BattleValue(win, (1 - win) / 2, (1 - win) / 2, 0.0, 0.0, timer))

    @Test fun prefixMassesAndClocksUseDifferentEvidence() {
        val teams = listOf(team(1, .70, .60), team(2, 1 - .08 / .30, .01))
        val timing = BattleTimingModel()
        fun estimate(model: BattleTimingModel) = OrderedBattlePackEvaluator(boss, none, model).evaluate(teams)
        val first = estimate(timing)
        val slower = estimate(timing.copy(loadSec = timing.loadSec + 10))
        val (lead, continuation) = first.outcomes.filter { it.result == BattleOutcomeResult.WIN }
        assertEquals(.70, lead.probability, 1e-12)
        assertEquals(.22, continuation.probability, 1e-12)
        assertEquals(2, continuation.winningTeamIndex)
        assertNotEquals(teams.last().value.winRemTime, continuation.winRemRatio)
        assertEquals(.08, first.outcomes.filter { it.result != BattleOutcomeResult.WIN }.sumOf { it.probability }, 1e-12)
        assertEquals(.92, first.pPass, 1e-12)
        assertEquals(1.30, first.expectedTeams, 1e-12)
        assertEquals(54.0, lead.gameRemainingSec!!, 1e-12)
        assertEquals(0.0, remainingGameSeconds(-.1), 0.0)
        assertEquals(60.0, remainingGameSeconds(1.1, 60.0), 0.0)
        val timeout = first.outcomes.single { it.result == BattleOutcomeResult.TIMEOUT }
        val wipe = first.outcomes.single { it.result == BattleOutcomeResult.WIPE }
        assertTrue(timeout.realElapsedSec > wipe.realElapsedSec)
        assertEquals(first.expectedGold, slower.expectedGold, 0.0)
        assertEquals(first.outcomes.map { it.gameRemainingSec }, slower.outcomes.map { it.gameRemainingSec })
        fun profileTime(pass: PassEstimate) = passProfile(state, listOf(boss), BattlePassEstimator { _, _ -> pass })!!.expectedTimeSec
        assertEquals(13.0, profileTime(slower) - profileTime(first), 1e-12)
        assertEquals(60.0, profileTime(first.copy(outcomes = emptyList())), 0.0)
        assertEquals(60.0, profileTime(first.copy(expectedRealTimeSec = 0.0)), 0.0)
        val normal = boss.copy(isBoss = false)
        val oneAttempt = OrderedBattlePackEvaluator(normal, none, timing).evaluate(teams.take(1))
        val withRetry = passProfile(state.copy(reviveAvailable = true), listOf(normal), BattlePassEstimator { _, _ -> oneAttempt })!!
        assertEquals(1.3 * oneAttempt.expectedRealTimeSec + .3 * timing.retrySec, withRetry.expectedTimeSec, 1e-12)
    }

    @Test fun freshEstimateOnSecondBossTeamUsesContinuationTimerAndReceipt() {
        val evaluator = OrderedBattlePackEvaluator(boss, none, startingTeamIndex = 2)
        val estimate = evaluator.evaluate(listOf(team(2, .8, .01)))
        val win = estimate.outcomes.single { it.result == BattleOutcomeResult.WIN }
        assertEquals(2, win.winningTeamIndex)
        assertEquals(45.0, win.gameRemainingSec!!, 0.0)
        assertEquals(1850, win.goldEstimate)
        assertEquals(0.0, estimate.firstTeamKillProb, 0.0)
    }

    @Test fun bandUsesTheBestProbabilityAndRespectsLiveAdoptionTiers() {
        val evaluator = OrderedBattlePackEvaluator(boss.copy(isBoss = false), none)
        val candidates = listOf(team(1, .960, .1), team(2, .945, .5), team(3, .930, .9))
        for (pool in listOf(candidates, candidates.reversed())) {
            assertEquals(.945, evaluator.select(pool, 1)!!.pPass, 0.0)
        }
        val acrossTiers = listOf(team(1, .700, .1), team(2, .695, .9))
        assertEquals(.700, evaluator.select(acrossTiers, 1)!!.pPass, 0.0)
        assertEquals(.695, evaluator.select(acrossTiers, 1, withinTier = false)!!.pPass, 0.0)
    }

    @Test fun planningAndLivePackingPreferPassRateOutsideBand() = checkPackChoice(close = false)

    @Test fun planningAndLivePackingExplainOneTeamBossKillInsideBand() = checkPackChoice(close = true)

    @Test fun routeStateUsesBothHeadsWithoutScoringTeamsAndFullEstimateDiscountsUncertainty() {
        val roster = (6001..6006).associate { id -> id.toString() to LabyrinthRoleProfile(id.toString(), id.toString()) }
        val owned = state.copy(ownedCharacterIds = roster.keys)
        val ordinary = boss.copy(isBoss = false, maxTeams = 1, limitSeconds = 60.0)
        var timer: Double? = .75
        var scored = 0
        var unknownNormal = false
        val model = object : ContextualBattleValueEstimator {
            override val supportsUnknownNormal get() = unknownNormal
            override fun stateValue(context: BattleValueContext) = .80
            override fun stateValueRemTime(context: BattleValueContext) = timer
            override fun estimateWithSource(context: BattleValueContext, candidates: List<List<Int>>): BattleValueEstimate {
                scored += candidates.size
                val value = team(0, .90, .50).value.copy(pWinEpistemicStd = .08)
                return BattleValueEstimate(candidates.map { value }, BattleValueSource.MODEL)
            }
        }
        val estimator = ModelBattlePassEstimator(model, roster, requireLeadVanguard = false)
        val fast = requireNotNull(estimator.estimateRouteState(owned, ordinary))
        assertEquals(0, scored)
        assertTrue(fast.selectedTeams.isEmpty())
        assertEquals(.80, fast.pPass, 0.0)
        assertEquals(.75, fast.predictedWinRemRatio!!, 0.0)
        val win = fast.outcomes.single { it.result == BattleOutcomeResult.WIN }
        assertEquals(45.0, win.gameRemainingSec!!, 0.0)
        assertEquals(450, win.goldEstimate)
        assertEquals(14.0, win.realElapsedSec, 0.0)
        val unknown = ordinary.copy(questId = BattleExam.UNRECOGNIZED_QUEST)
        assertNull(estimator.estimateRouteState(owned, unknown))
        unknownNormal = true
        assertEquals(fast, estimator.estimateRouteState(owned, unknown))
        assertEquals(0, scored)
        assertNull(estimator.estimateRouteState(owned, boss))
        assertNull(estimator.estimateRouteState(owned, ordinary.copy(isEx = true)))
        timer = null
        estimator.clearCache()
        assertNull(estimator.estimateRouteState(owned, ordinary))
        val full = requireNotNull(estimator.estimate(owned.copy(ownedCharacterIds = roster.keys - "6006"), ordinary))
        assertEquals(1, scored)
        assertEquals(.87, full.pPass, 1e-12)
        assertEquals(.50, full.predictedWinRemRatio!!, 0.0)
    }

    @Test fun routeScoresTheOnlyFiveUnitTeamWithTheFullModel() {
        val roster = (6001..6005).associate { id -> id.toString() to LabyrinthRoleProfile(id.toString(), id.toString()) }
        val owned = state.copy(ownedCharacterIds = roster.keys, enhanceNodeIds = emptySet())
        val candidate = roster.keys.map { it.toInt() * 100 + 1 }
        val scored = mutableListOf<List<Int>>()
        val model = object : ContextualBattleValueEstimator {
            override fun stateValue(context: BattleValueContext) = error("Unexpected route state win estimate")
            override fun stateValueRemTime(context: BattleValueContext) = error("Unexpected route state time estimate")
            override fun estimateWithSource(context: BattleValueContext, candidates: List<List<Int>>): BattleValueEstimate {
                scored += candidates
                return BattleValueEstimate(candidates.map { team(0, .20, .40).value }, BattleValueSource.MODEL)
            }
        }
        val estimator = ModelBattlePassEstimator(model, roster, requireLeadVanguard = false)
        val ordinary = boss.copy(isBoss = false, maxTeams = 1)
        assertNull(estimator.estimateRouteState(owned, ordinary))
        assertNull(estimator.estimateRouteState(owned.copy(ownedCharacterIds = roster.keys - "6005"), ordinary))

        val node = LabyrinthMapNode(ordinary.area, 1, 1, 1L, LabyrinthNodeTypes.NORMAL_BATTLE,
            ordinary.questId, emptyList(), true)
        val result = evaluateOfficialScoreRoute(listOf(node).toPlanningRouteGraph(), owned.difficulty,
            planningState = owned, passEstimator = estimator)
        assertTrue(result.usedModel)
        assertEquals(listOf(candidate), scored)
        assertEquals(.20, result.dp.clearProb, 1e-12)
    }

    private fun checkPackChoice(close: Boolean) {
        val roster = (6001..6010).map { LabyrinthRoleProfile(it.toString(), it.toString(), position = it) }
        val profiles = roster.associateBy { it.characterId }
        val ctx = buildBattleValueContext(profiles.keys, profiles, boss.questId, boss.area, 5,
            LabyrinthRoleDecisionContext(0, currentArea = 3), emptyList(), emptyMap(), null, false, isBossBattle = true)!!
        val ids = ctx.ownedUnits.map { it.unitId }
        val (a, b) = ids.chunked(5)
        val c = ids.filterIndexed { i, _ -> i % 2 == 0 }
        val d = ids - c.toSet()
        // Exactly two disjoint partitions. The stronger opening formation belongs to A+B.
        val wins = if (close) mapOf(a to .90, b to .50, c to .80, d to .78)
            else mapOf(a to .88, b to (1.0 / 6), c to .80, d to .80)
        val model = object : ContextualBattleValueEstimator {
            override fun estimateWithSource(context: BattleValueContext, candidates: List<List<Int>>) =
                BattleValueEstimate(candidates.map { team(0, wins[it] ?: 0.0, .60).value }, BattleValueSource.MODEL)
        }
        val planning = ModelBattlePassEstimator(model, profiles, requireLeadVanguard = false)
        val live = ModelGuidedBattleTeamSearcher(model, optimizer = null)
        val expected = if (close) listOf(a, b) else listOf(c, d)
        val expectedPass = if (close) .950 else .960
        val seeds = listOf(a, b, c, d)
        for (order in listOf(seeds, seeds.reversed())) {
            val plan = planning.estimate(state.copy(ownedCharacterIds = profiles.keys), boss, order)!!
            val ruleSeeds = order.map { idsInTeam -> idsInTeam.map { (it / 100).toString() } }
            val assessment = live.search(ctx, roster, ruleSeeds, emptySet(), 2, supplementLead = false)!!.assessment
            assertEquals(expected, plan.selectedTeams)
            assertEquals(expected.map { formation -> formation.map { (it / 100).toString() } }, assessment.plannedTeams)
            assertEquals(expectedPass, plan.pPass, 1e-12)
            assertEquals(plan.pPass, assessment.jointWinProbability!!, 1e-12)
            assertEquals(plan.firstTeamKillProb, assessment.firstTeamKillProbability!!, 1e-12)
            assertEquals(plan.expectedGold, assessment.expectedGold!!, 1e-12)
            assertEquals(plan.expectedRealTimeSec, assessment.expectedRealTimeSec!!, 1e-12)
            assertEquals(BattleValueSource.MODEL, plan.source)
            assertEquals(plan.selectionReason, assessment.rankingReason)
            if (close) {
                val otherGold = .80 * 2840 + (.956 - .80) * 1850
                assertTrue(plan.expectedGold > otherGold)
                for (detail in listOf("95.6%", "95.0%", "90.0%", "币", "秒")) assertTrue(detail in plan.selectionReason!!)
            }
        }
    }
}

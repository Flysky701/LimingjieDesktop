package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.LabyrinthOpeningRouteMatcher
import com.landosol.toolbox.labyrinth.LabyrinthRouteEvaluationMode
import com.landosol.toolbox.labyrinth.LabyrinthRoutePolicy
import com.landosol.toolbox.labyrinth.RouteSearchResult
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialRouteSolverRegressionTest {
    private fun route(vararg types: Int): List<LabyrinthMapNode> = types.mapIndexed { i, type ->
        LabyrinthMapNode(1, i + 1, 1, i + 1L, type, null,
            if (i < types.lastIndex) listOf(i + 2L) else emptyList(), i == types.lastIndex)
    }

    private val link = route(Node.LINK, Node.CLEAR).toPlanningRouteGraph()
    private val emptyShelf = ShopShelfModel(listOf(1.0 to emptyList()))

    @Test fun confirmedTargetStaysHitAtClearAfterLinkPointsAreStripped() {
        for (target in listOf(800L, 900L, 1000L)) {
            val dp = evaluateOfficialScoreRoute(link, 1, enhanceNodeIds = emptySet(), confirmedPts = 1000,
                targetScore = target, includeDistribution = false).dp
            assertEquals("target=$target", 1.0, dp.probReachTarget, 1e-12)
        }
    }

    @Test fun openingGateUsesTheRelativeTailWithoutRequestingADistribution() {
        // Opening 700 + block 100 + area 500 + LINK 100/200/300/400.
        for ((target, probability) in mapOf(800L to 1.0, 900L to 1.0, 1500L to .9)) {
            val evaluation = evaluateOpeningScoreTarget(link, 1, target, enhanceNodeIds = emptySet())
            assertEquals("target=$target", probability, evaluation.probReachTarget, 1e-12)
            assertEquals(1550.0, evaluation.expectedScore, 1e-9)
        }
    }

    @Test fun shiftedLinkTailMatchesInclusiveAbsoluteTargetsWithOrWithoutDistribution() {
        val points = mapOf(1700L to .1, 1800L to .4, 1900L to .4, 2000L to .1)
        for ((target, probability) in mapOf(1700L to 1.0, 1800L to .9, 1900L to .5)) {
            for (collect in listOf(false, true)) {
                val dp = evaluateOfficialScoreRoute(link, 1, enhanceNodeIds = emptySet(), confirmedPts = 1000,
                    targetScore = target, includeDistribution = collect, shelfModel = emptyShelf).dp
                assertEquals("target=$target collect=$collect", probability, dp.probReachTarget, 1e-12)
                assertEquals(1850.0, dp.expectedScore, 1e-9)
                assertEquals(listOf(1L, 2L), dp.bestRoute.map { it.blockId })
                assertEquals(if (collect) points else emptyMap(), dp.scoreDistribution)
            }
        }
    }

    @Test fun contractedBattleTailKeepsWipesAtZeroAndCountsHitsEvenWhenTheOuterShiftIsZero() {
        val graph = route(Node.START, Node.NORMAL_BATTLE, Node.CLEAR).toPlanningRouteGraph()
        for (confirmed in listOf(0L, 1000L)) {
            val dp = evaluateOfficialScoreRoute(graph, 1, enhanceNodeIds = emptySet(),
                config = ScoreTargetGateConfig(openingNormalWinProb = .5), confirmedPts = confirmed,
                scoreRemainder = 1, targetScore = confirmed + 800).dp
            // On a win the battle settles at 700/800/900 above the confirmed points, with weights .6/.3/.1.
            assertEquals(.2, dp.probReachTarget, 1e-12)
            assertEquals(375.0 + .5 * confirmed, dp.expectedScore, 1e-9)
            assertEquals(mapOf(0L to .5, confirmed + 700 to .3, confirmed + 800 to .15, confirmed + 900 to .05),
                dp.scoreDistribution)
            assertEquals(listOf(1L, 2L, 3L), dp.bestRoute.map { it.blockId })
        }
    }

    @Test fun budgetCountsRecursiveMissesAndAllowsHitsAtCapacity() {
        fun solve(graph: RouteGraph, budget: Int) = evaluateOfficialScoreRoute(graph, 1,
            enhanceNodeIds = emptySet(), targetScore = 1, shelfModel = emptyShelf, maxStates = budget).dp

        val error = assertThrows(OfficialRouteSolverBudgetExceededException::class.java) { solve(link, 1) }
        assertEquals(2, error.nodeStates)
        assertEquals(0, error.visitStates)
        // All four LINK outcomes reuse the second node at exactly two occupied slots.
        assertEquals(1.0, solve(link, 2).probReachTarget, 1e-12)

        val shop = route(Node.SHOP).toPlanningRouteGraph()
        val shopError = assertThrows(OfficialRouteSolverBudgetExceededException::class.java) { solve(shop, 1) }
        assertEquals(1, shopError.nodeStates)
        assertEquals(1, shopError.visitStates)
        assertEquals(1.0, solve(shop, 2).probReachTarget, 1e-12)
    }

    @Test fun overBudgetDagPreservesRunAndOnlyMissingGraphReturnsNull() {
        val nodes = route(Node.START, Node.LINK)
        val state = PlanningState(1, 1, emptySet(), emptySet(), emptyMap(), 0, false, false,
            alphaRupee = 0, enhanceNodeIds = emptySet())
        fun evaluate(current: Long) = evaluateMidRunScoreTargetOnDag(nodes, current, ScoreCounts(units = 10),
            1, 1900, state, maxStates = 1)

        val result = requireNotNull(evaluate(1))
        assertEquals(ScoreTargetStage.MID_RUN, result.stage)
        assertEquals(1000L, result.confirmedPts)
        assertEquals(1900L, result.targetScore)
        assertEquals(2000L, result.hardUpperBound)
        assertEquals(PlanningDecision.ACCEPT, result.gate.decision)
        assertFalse(result.shouldRetire)
        assertFalse(result.retireLive(dryRun = false))
        assertTrue(result.bestRoute.isEmpty())
        assertNull(evaluate(99))
    }

    @Test fun valueRouteBudgetExhaustionPreservesTheOpeningAndCancellationPropagates() {
        val nodes = (1..3).map { area ->
            LabyrinthMapNode(area, 1, 1, area.toLong(), Node.LINK, null, emptyList(), true)
        }
        val matcher = LabyrinthOpeningRouteMatcher()
        val policy = LabyrinthRoutePolicy(evaluationMode = LabyrinthRouteEvaluationMode.VALUE_ROUTE,
            area3BossIds = emptySet(), targetScore = 901)
        fun search(cancel: (() -> Unit)? = null) = matcher.search(7, nodes, 1, policy,
            enhanceNodeIds = emptySet(), maxOfficialStates = 1, checkCancelled = cancel)

        assertEquals(RouteSearchResult.Rejected("刷分路线评估超出状态预算，保留当前开局", fatal = true), search())
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            search { throw kotlinx.coroutines.CancellationException("cancel") }
        }
    }
}

package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.LabyrinthOpeningRouteMatcher
import com.landosol.toolbox.labyrinth.LabyrinthRouteEvaluationMode
import com.landosol.toolbox.labyrinth.LabyrinthRoutePolicy
import com.landosol.toolbox.labyrinth.LabyrinthRouteJson
import com.landosol.toolbox.labyrinth.toLabyrinthNodeJson
import com.landosol.toolbox.labyrinth.RouteSearchResult
import com.landosol.toolbox.labyrinth.planningState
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

    @Test fun shopContinuationFollowsSavedRouteUnlessTheRunCanReplanAtForks() {
        val (shop, chosen, end) = route(Node.SHOP, Node.LINK, Node.BOSS)
            .map { it.copy(area = 3).toLabyrinthNodeJson() }
        val fork = shop.copy(nextBlockIds = listOf(chosen.blockId, 42L))
        val offRoute = chosen.copy(blockId = 42L, blockType = Node.SHOP)
        val selected = listOf(fork, chosen, end)
        val saved = LabyrinthRouteJson(1, 3, 5, 1, false, false, "", emptyList(), emptyList(),
            selected, selected + offRoute, currentBlockId = fork.blockId)
        fun context(mode: LabyrinthRouteEvaluationMode) = LabyrinthRunPlanningContext.fromRoute(
            true, saved.copy(routeEvaluationMode = mode.name), currentArea = 3, observedRelicIds = emptySet(),
            markStacks = emptyMap(), reviveAvailable = false, alphaRupee = 9605, passEstimator = null, forShop = true)
        val fixed = context(LabyrinthRouteEvaluationMode.VALUE_ROUTE)
        assertEquals(listOf(chosen.blockId), fixed.remainingGraph!!.children.getValue(fork.blockId))
        assertEquals(listOf(fork.blockId), fixed.reachableShops.map { it.blockId })
        val event = fork.copy(blockType = Node.EVENT)
        val eventRoute = saved.copy(nodes = listOf(event, chosen, end),
            allNodes = listOf(event, chosen, end, offRoute), routeEvaluationMode = LabyrinthRouteEvaluationMode.VALUE_ROUTE.name)
        val eventPlanning = LabyrinthRunPlanningContext.fromRoute(true, eventRoute, currentArea = 3,
            observedRelicIds = emptySet(), markStacks = emptyMap(), reviveAvailable = false, alphaRupee = 1000,
            passEstimator = null)
        assertTrue(eventPlanning.reachableShops.isEmpty())
        assertEquals(listOf(chosen.blockId), eventPlanning.remainingGraph!!.children.getValue(fork.blockId))
        val dynamic = context(LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP)
        assertEquals(setOf(chosen.blockId, offRoute.blockId), dynamic.remainingGraph!!.children.getValue(fork.blockId).toSet())
        assertTrue(requireNotNull(dynamic.shopProjection(emptySet())).shops.isEmpty())
    }

    @Test fun executableFourStarBanLeavesTheRetirementCeilingOptimistic() {
        val graph = route(Node.SHOP).map { it.copy(area = 4) }.toPlanningRouteGraph()
        for (item in listOf(ShopItem("cheap", ShopItemKind.RELIC_4STAR, 1),
                ShopItem("capstone", ShopItemKind.RELIC_3STAR, 1, relicId = 35006),
                ShopItem("price", ShopItemKind.RELIC_2STAR, 9999))) {
            val stock = ShopShelfModel(listOf(1.0 to listOf(item)))
            val plan = evaluateOfficialScoreRoute(graph, 1, enhanceNodeIds = emptySet(), initialGold = 10_000,
                shelfModel = stock, config = ScoreTargetGateConfig(shopPolicy = ShopPlanningPolicy(refreshEnabled = false))).dp
            assertEquals(1300.0, plan.expectedScore, 0.0)
            assertEquals(1500L, plan.hardUpperBound)
        }
    }

    @Test fun anonymousContinuationSharesEquivalentBasketsButKeepsDiscountRelics() {
        val graph = route(Node.SHOP, Node.SHOP).map { it.copy(area = 3) }.toPlanningRouteGraph()
        val future = ShopShelfModel(listOf(1.0 to listOf(ShopItem("future", ShopItemKind.RELIC_1STAR, 1800))))
        val context = LabyrinthRunPlanningContext(true, 5, 3, emptyList(), 2, false, false,
            emptySet(), emptyMap(), 1620, passEstimator = null, cacheFingerprint = "shop",
            enhanceNodeIds = emptySet(), cursorBlockId = 1L, remainingGraph = graph, regularShopShelfModel = future)
        val evaluate = requireNotNull(officialShopContinuation(context, context.planningState(emptySet()),
            ScoreTargetGateConfig(), maxStates = 8))
        val base = ShopExitState(1620, 0, emptySet(), emptySet(), emptyMap(), false)
        val skip = evaluate(base)
        repeat(20) { id ->
            assertEquals(skip, evaluate(base.copy(roles = setOf("unit-$id"), relics = setOf(15000 + id))))
        }
        assertTrue(evaluate(base.copy(relics = setOf(40003))).expectedScore > skip.expectedScore)
    }

    @Test fun openingGateAndScoreOnlyRouteUseTheSamePerVisitRefreshLimit() {
        val graph = listOf(route(Node.SHOP).single().copy(area = 4)).toPlanningRouteGraph()
        val shelf = ShopShelfModel(listOf(1.0 to listOf(ShopItem("imprint", ShopItemKind.ROLE_IMPRINT, 10))))
        val policy = ShopPlanningPolicy(refreshFromArea = 4, area4ShelfModel = shelf)
        val settings = ScoreSettings.currentOfficial()
        // Opening + block + clear = 1,300. Enhancement 11 funds both official refresh fees.
        fun check(policy: ShopPlanningPolicy, refreshes: Int, scores: ScoreSettings = settings) {
            val config = ScoreTargetGateConfig(shopPolicy = policy)
            val score = 1400L + 100 * refreshes
            val route = evaluateOfficialScoreRoute(graph, 1, scores, enhanceNodeIds = setOf(11), config = config).dp
            assertEquals(score.toDouble(), route.expectedScore, 0.0)
            assertEquals(score, route.hardUpperBound)
            assertEquals(14.0 + 3 * refreshes, route.expectedTimeSec, 0.0)
            val gate = evaluateOpeningScoreTarget(graph, 1, 1500, scores, enhanceNodeIds = setOf(11),
                config = config.copy(strictProbabilityScreening = true))
            assertEquals(score, gate.hardUpperBound)
            assertEquals(refreshes == 0, gate.shouldRetire)
            assertEquals(if (refreshes > 0) 1.0 else 0.0, requireNotNull(gate.probReachTarget), 0.0)
        }
        check(policy, 2)
        check(policy.copy(refreshEnabled = false), 0)
        check(policy.copy(refreshFromArea = 5), 0)
        check(policy.copy(maxRefreshes = 1), 1)
        check(policy.copy(refreshLimitsByArea = mapOf(4 to 0)), 0)
        check(policy, 1, settings.copy(shopRefreshCosts = listOf(300)))
    }

    @Test fun areaFourShelfAndPurchaseTimesIsolateCachedOpeningValuesAndMatchLiveBaskets() {
        val graph = listOf(route(Node.SHOP).single().copy(area = 4)).toPlanningRouteGraph()
        val ordinary = ShopItem("ordinary", ShopItemKind.ROLE_IMPRINT, 20)
        val choice = ShopItem("choice", ShopItemKind.ROLE_CHOICE_IMPRINT, 10)
        val offers = listOf(choice, ordinary)
        val shelf = ShopShelfModel(listOf(1.0 to offers))
        val policy = ShopPlanningPolicy(area4ShelfModel = shelf)
        fun check(policy: ShopPlanningPolicy, target: Long, points: Long, seconds: Double) {
            val config = ScoreTargetGateConfig(shopPolicy = policy)
            val route = evaluateOfficialScoreRoute(graph, 1, enhanceNodeIds = setOf(11), config = config, targetScore = target).dp
            assertEquals(points.toDouble(), route.expectedScore, 0.0)
            assertEquals(12.0 + seconds, route.expectedTimeSec, 0.0)
            val stock = policy.area4Stock()
            val live = planGlobalShopVisit(stock.shelves.single().second,
                ShopExitState(1000, 1300 * 100L, emptySet(), emptySet(), emptyMap(), false),
                ScoreSettings.currentOfficial(), 1, { ShopDiscountModel() }, stock, ShopStockVersion(1, 0),
                used = 0, isLastReachableShop = true, area = 4, refreshButtonEnabled = true, targetScore = target, config = config)
            assertEquals(route.expectedScore, live.value.expectedScore, 0.0)
            assertEquals(seconds, live.value.timeSeconds, 0.0)
        }
        check(policy, 0, 1500, 6.0)
        check(policy.copy(area4ShelfModel = emptyShelf), 0, 1300, 0.0)
        // The cheaper choice imprint scores equally, but the ordinary imprint reaches the target sooner.
        check(policy, 1400, 1400, 2.0)
        check(policy.copy(purchaseSeconds = 7.0), 1400, 1400, 4.0)
        check(policy.copy(choiceImprintSeconds = 1.0), 1400, 1400, 1.0)
        val stock = ShopShelfModel.unseenArea4
        assertEquals((0..3).toList(), stock.shelves.map { (_, items) -> items.count { it.isRelic } })
        assertTrue(stock.shelves.all { (p, items) -> p > 0 && items.size == 9 })
        assertEquals(stock.feasibleShelves.toSet(), stock.shelves.map { it.second }.toSet())
        val unseen = evaluateOfficialScoreRoute(graph, 1, enhanceNodeIds = emptySet(), initialGold = 20_000).dp
        assertEquals(2500L, unseen.hardUpperBound)
        assertEquals(unseen.hardUpperBound, unseen.scoreDistribution.keys.max())
        assertEquals(2350.0, unseen.expectedScore, 1e-8)
        assertEquals(30.0, unseen.expectedTimeSec, 1e-8)
        val floorFive = listOf(route(Node.SHOP).single().copy(area = 5)).toPlanningRouteGraph()
        val regular = evaluateOfficialScoreRoute(floorFive, 1, enhanceNodeIds = setOf(11),
            shelfModel = emptyShelf, config = ScoreTargetGateConfig(shopPolicy = policy)).dp
        assertEquals(1300.0, regular.expectedScore, 0.0)
    }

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
            val evaluation = evaluateOpeningScoreTarget(link, 1, target, enhanceNodeIds = emptySet(),
                config = ScoreTargetGateConfig(strictProbabilityScreening = true))
            assertEquals("target=$target", probability, requireNotNull(evaluation.probReachTarget), 1e-12)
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
        fun solve(graph: RouteGraph, budget: Int, distribution: Boolean = false) = evaluateOfficialScoreRoute(graph, 1,
            enhanceNodeIds = emptySet(), targetScore = 1, shelfModel = emptyShelf, maxStates = budget, includeDistribution = distribution).dp

        val error = assertThrows(OfficialRouteSolverBudgetExceededException::class.java) { solve(link, 1) }
        assertEquals(2, error.nodeStates)
        assertEquals(0, error.visitStates)
        // All four LINK outcomes reuse the second node at exactly two occupied slots.
        assertEquals(1.0, solve(link, 2).probReachTarget, 1e-12)

        val pmfError = assertThrows(OfficialRouteSolverBudgetExceededException::class.java) {
            solve(link, 2, distribution = true)
        }
        assertTrue(pmfError.states > pmfError.budget)

        val shop = route(Node.SHOP).toPlanningRouteGraph()
        val shopError = assertThrows(OfficialRouteSolverBudgetExceededException::class.java) { solve(shop, 1) }
        assertEquals(1, shopError.nodeStates)
        assertEquals(1, shopError.visitStates)
        assertEquals(1.0, solve(shop, 2).probReachTarget, 1e-12)
    }

    @Test fun unknownArenaSupportsTheCeilingWithTheSameMassInSegmentsAndPolicyReplay() {
        // Opening 700 + event block 100 + area clear 500 + arena EX 1000.
        val config = ScoreTargetGateConfig(openingExWinProb = .4)
        val linear = route(Node.EVENT, Node.CLEAR)
        val fork = listOf(linear.first().copy(nextBlockIds = listOf(2, 3)), linear.last(), linear.last().copy(blockId = 3))
        for (nodes in listOf(linear, fork, route(Node.START, Node.EVENT, Node.CLEAR))) {
            val dp = evaluateOfficialScoreRoute(nodes.toPlanningRouteGraph(), 1, enhanceNodeIds = emptySet(),
                targetScore = 2300, config = config).dp
            assertEquals(2300L, dp.hardUpperBound)
            assertEquals(.4 / 5, dp.probReachTarget, 1e-12)
            assertEquals(dp.probReachTarget, dp.scoreDistribution.getValue(2300), 1e-12)
            assertEquals(1.0, dp.scoreDistribution.values.sum(), 1e-12)
        }
    }

    @Test fun reducedEventReceiptsKeepSlotStakesAtFaceValue() {
        val pool = UnknownEventPool(ScoreSettings.currentOfficial(), .98)
        fun maxGold(wallet: Int) = pool.outcomes(5, true, wallet).keys.maxOf { it.coins }
        assertEquals(1400, maxGold(599))
        assertEquals(2200, maxGold(600))
        assertEquals(2200, maxGold(1799))
        assertEquals(3800, maxGold(1800))
        assertEquals(8000, pool.outcomes(5, false, 0).keys.maxOf { it.coins })
        assertTrue(pool.outcomes(5, true, 0).any { (o, p) -> o.base == 1000L && o.coins == 525 && p > 0 })
        assertTrue(pool.outcomes(4, false, 0).any { (o, p) -> o.base == 600L && o.collection && p > 0 })
        assertTrue(pool.outcomes(3, false, 0).any { (o, p) -> o.base == 500L && o.collection && p > 0 })
    }

    @Test fun disabledPurchasingClosesEvenAnObservedShopAndKeepsTheWallet() {
        val policy = com.landosol.toolbox.labyrinth.LabyrinthStrategySettings(buyRelics = false).shopPlanningPolicy()
        val config = ScoreTargetGateConfig(shopPolicy = policy)
        val graph = route(Node.SHOP).map { it.copy(area = 4) }.toPlanningRouteGraph()
        val items = ShopShelfModel.unseenArea4.feasibleShelves.last()
        val state = PlanningState(1, 4, emptySet(), emptySet(), emptyMap(), 1, false, false,
            alphaRupee = 20_000, enhanceNodeIds = emptySet(), openShop = ShopVisitState(1, 0, items))
        for (s in listOf(null, state)) {
            val dp = evaluateOfficialScoreRoute(graph, 1, enhanceNodeIds = emptySet(), planningState = s,
                initialGold = 20_000, confirmedPts = 700, targetScore = 1400, config = config).dp
            assertEquals(1300L, dp.hardUpperBound)
            assertEquals(mapOf(1300L to 1.0), dp.scoreDistribution)
            assertEquals(0.0, dp.probReachTarget, 0.0)
        }
        val start = ShopExitState(20_000, 130000, emptySet(), emptySet(), emptyMap(), false)
        val plan = planGlobalShopVisit(items, start, ScoreSettings.currentOfficial(), 1, { ShopDiscountModel() },
            ShopShelfModel.unseenArea4, ShopStockVersion(1, 0), 0, true, 4, true, 1400, config)
        assertEquals(ShopFirstAction.Exit, plan.firstAction)
        assertEquals(setOf(start), plan.exitStates.value)
        assertEquals(0.0, plan.value.timeSeconds, 0.0)
    }

    @Test fun fixedRouteBudgetExhaustionKeepsTheCurrentRun() {
        val state = PlanningState(1, 1, emptySet(), emptySet(), emptyMap(), 0, false, false,
            alphaRupee = 0, enhanceNodeIds = emptySet())
        val result = evaluateMidRunScoreTarget(route(Node.START, Node.LINK), ScoreCounts(units = 10), 1, 1900,
            state, config = ScoreTargetGateConfig(strictProbabilityScreening = true), maxStates = 1)
        assertEquals(2000L, result.hardUpperBound)
        assertEquals(PlanningDecision.ACCEPT, result.gate.decision)
        assertTrue(result.gate.reason, "超出状态预算" in result.gate.reason)
    }

    @Test fun ceilingOnlyDagIgnoresPolicyBudgetAndOnlyMissingGraphReturnsNull() {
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
        assertTrue(result.expectedScore.isNaN())
        assertTrue(result.gate.reason.contains("已达到目标"))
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

        assertEquals(nodes.map { it.blockId }, (search() as RouteSearchResult.Found).route.blockIds)
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            search { throw kotlinx.coroutines.CancellationException("cancel") }
        }
    }
}

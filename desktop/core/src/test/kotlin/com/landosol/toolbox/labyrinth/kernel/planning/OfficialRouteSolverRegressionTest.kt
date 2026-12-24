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

    @Test fun executableFourStarBanKeepsCeilingConsistentWithLiveAutomation() {
        val graph = route(Node.SHOP).map { it.copy(area = 4) }.toPlanningRouteGraph()
        for (item in listOf(ShopItem("cheap", ShopItemKind.RELIC_4STAR, 1),
                ShopItem("capstone", ShopItemKind.RELIC_3STAR, 1, relicId = 35006),
                ShopItem("price", ShopItemKind.RELIC_2STAR, 9999))) {
            val stock = ShopShelfModel(listOf(1.0 to listOf(item)))
            val plan = evaluateOfficialScoreRoute(graph, 1, enhanceNodeIds = emptySet(), initialGold = 10_000,
                shelfModel = stock, config = ScoreTargetGateConfig(shopPolicy = ShopPlanningPolicy(refreshEnabled = false))).dp
            assertEquals(1100.0, plan.expectedScore, 0.0)
            assertEquals(1100L, plan.hardUpperBound)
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
        // Opening + block + clear = 1,100. Enhancement 11 funds both official refresh fees.
        fun check(policy: ShopPlanningPolicy, refreshes: Int, scores: ScoreSettings = settings) {
            val config = ScoreTargetGateConfig(shopPolicy = policy)
            val score = 1200L + 100 * refreshes
            val route = evaluateOfficialScoreRoute(graph, 1, scores, enhanceNodeIds = setOf(11), config = config).dp
            assertEquals(score.toDouble(), route.expectedScore, 0.0)
            assertEquals(score, route.hardUpperBound)
            assertEquals(14.0 + 3 * refreshes, route.expectedTimeSec, 0.0)
            val gate = evaluateOpeningScoreTarget(graph, 1, 1300, scores, enhanceNodeIds = setOf(11),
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
            val route = evaluateOfficialScoreRoute(graph, 1, enhanceNodeIds = setOf(11), confirmedPts = 700, config = config, targetScore = target).dp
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
        check(policy, 0, 1400, 2.0)
        check(policy.copy(area4ShelfModel = emptyShelf), 0, 1300, 0.0)
        // Only the random imprint contributes to the reachable score and purchase time.
        check(policy, 1400, 1400, 2.0)
        check(policy.copy(purchaseSeconds = 7.0), 1400, 1400, 7.0)
        check(policy.copy(choiceImprintSeconds = 1.0), 1400, 1400, 2.0)
        val stock = ShopShelfModel.unseenArea4
        val items = stock.shelves.single().second
        assertEquals(5, items.count { it.bannedEconomicOffer })
        assertEquals(1, items.count { it.relicId == 30001 })
        assertEquals(2, items.count { it.kind == ShopItemKind.ROLE_IMPRINT })
        assertEquals(0, items.count { it.kind == ShopItemKind.ROLE_CHOICE_IMPRINT })
        assertFalse(policy.copy(area4ShelfModel = null).area4Stock(ownedRelicIds = setOf(30001))
            .shelves.single().second.any { it.relicId == 30001 })
        assertTrue(stock.shelves.all { (p, items) -> p > 0 && items.size == 8 })
        val ceilingItems = stock.feasibleShelves.single()
        assertEquals(0, ceilingItems.count { it.bannedEconomicOffer })
        assertEquals(6, ceilingItems.count { it.kind == ShopItemKind.RELIC_3STAR })
        assertEquals(1, ceilingItems.count { it.relicId == 30001 })
        assertEquals(2, ceilingItems.count { it.kind == ShopItemKind.ROLE_IMPRINT })
        assertEquals(0, ceilingItems.count { it.kind == ShopItemKind.ROLE_CHOICE_IMPRINT })
        val unseen = evaluateOfficialScoreRoute(graph, 1, enhanceNodeIds = emptySet(), initialGold = 20_000).dp
        assertEquals(2100L, unseen.hardUpperBound)
        val unseenP90 = evaluateOfficialScoreRoute(graph, 1, enhanceNodeIds = emptySet(), initialGold = 20_000,
            config = ScoreTargetGateConfig(ceilingQuantile = 0.90, fallbackCeilingRemainingSec = 75.0)).dp
        assertEquals(1500L, unseenP90.hardUpperBound)
        assertEquals(mapOf(1500L to 1.0), unseen.scoreDistribution)
        assertEquals(1500.0, unseen.expectedScore, 1e-8)
        assertEquals(18.0, unseen.expectedTimeSec, 1e-8)
        val floorFive = listOf(route(Node.SHOP).single().copy(area = 5)).toPlanningRouteGraph()
        val regular = evaluateOfficialScoreRoute(floorFive, 1, enhanceNodeIds = setOf(11),
            shelfModel = emptyShelf, config = ScoreTargetGateConfig(shopPolicy = policy)).dp
        assertEquals(1100.0, regular.expectedScore, 0.0)
    }

    @Test fun observedDiscountRelicRepricesTheRemainingBasketAndCeiling() {
        val graph = route(Node.SHOP).map { it.copy(area = 3) }.toPlanningRouteGraph()
        val discount = ShopItem("discount", ShopItemKind.RELIC_2STAR, 2800, relicId = 40003, observedPrice = 100)
        val relic = ShopItem("relic", ShopItemKind.RELIC_1STAR, 1800, relicId = 11001)
        val state = PlanningState(5, 3, emptySet(), emptySet(), emptyMap(), 1, false, false, alphaRupee = 1720,
            enhanceNodeIds = emptySet(), openShop = ShopVisitState(1, shelf = listOf(relic, discount)))
        fun forecast(s: PlanningState, confirmed: Long) = evaluateOfficialScoreRoute(graph, 5, planningState = s,
            confirmedPts = confirmed, zeroRewardNodeIds = setOf(1), targetScore = 1800).dp
        val before = forecast(state, 1000)
        val after = forecast(state.copy(alphaRupee = 1620, relicIds = setOf(40003),
            openShop = ShopVisitState(1, shelf = listOf(relic))), 1400)
        assertEquals(1800L, before.hardUpperBound)
        assertEquals(before.hardUpperBound, after.hardUpperBound)
        assertEquals(1800.0, before.expectedScore, 0.0)
        assertEquals(1.0, before.probReachTarget, 0.0)

        val picker = ShopItem("pick", ShopItemKind.ROLE_CHOICE_IMPRINT, 100, choicePool = setOf("1047"))
        val overlapping = forecast(state.copy(openShop = ShopVisitState(1, shelf = listOf(picker, picker.copy(itemId = "other")))), 1000)
        assertEquals(1000L, overlapping.hardUpperBound)
        assertEquals(1000.0, overlapping.expectedScore, 0.0)
    }

    @Test fun clearConditionedExpectationDoesNotDiluteHigherScoringBattleFork() {
        val start = route(Node.START).single().copy(nextBlockIds = listOf(2, 3), isAreaLastPoint = false)
        val safe = start.copy(blockId = 2, column = 2, blockType = Node.LINK, nextBlockIds = emptyList(), isAreaLastPoint = true)
        val risky = safe.copy(blockId = 3, row = 2, blockType = Node.EX_BATTLE)
        val graph = listOf(start, safe, risky).toPlanningRouteGraph()
        fun solve(confirmed: Long) = evaluateOfficialScoreRoute(graph, 1, enhanceNodeIds = emptySet(), confirmedPts = confirmed,
            targetScore = 100_000, config = ScoreTargetGateConfig(openingExWinProb = .5)).dp
        assertEquals(3L, solve(1).bestRoute.last().blockId)
        val high = solve(1000)
        assertEquals(3L, high.bestRoute.last().blockId)
        assertEquals(2900.0, high.expectedScore, 0.0)
        assertEquals(.5, high.clearProb, 1e-12)
    }

    @Test fun confirmedTargetStaysHitAtClearAfterLinkPointsAreStripped() {
        for (target in listOf(800L, 900L, 1000L)) {
            val dp = evaluateOfficialScoreRoute(link, 1, enhanceNodeIds = emptySet(), confirmedPts = 1000,
                targetScore = target, includeDistribution = false).dp
            assertEquals("target=$target", 1.0, dp.probReachTarget, 1e-12)
        }
    }

    @Test fun openingGateUsesTheRelativeTailWithoutRequestingADistribution() {
        // Three opening units and one relic, block, area clear and three LINK units.
        for ((target, probability) in mapOf(800L to 1.0, 900L to 1.0, 1400L to 1.0)) {
            val evaluation = evaluateOpeningScoreTarget(link, 1, target, enhanceNodeIds = emptySet(),
                config = ScoreTargetGateConfig(strictProbabilityScreening = true))
            assertEquals("target=$target", probability, requireNotNull(evaluation.probReachTarget), 1e-12)
            assertEquals(1400.0, evaluation.expectedScore, 1e-9)
        }
    }

    @Test fun shiftedLinkTailMatchesInclusiveAbsoluteTargetsWithOrWithoutDistribution() {
        val points = mapOf(1900L to 1.0)
        for ((target, probability) in mapOf(1800L to 1.0, 1900L to 1.0, 1901L to 0.0)) {
            for (collect in listOf(false, true)) {
                val dp = evaluateOfficialScoreRoute(link, 1, enhanceNodeIds = emptySet(), confirmedPts = 1000,
                    targetScore = target, includeDistribution = collect, shelfModel = emptyShelf).dp
                assertEquals("target=$target collect=$collect", probability, dp.probReachTarget, 1e-12)
                assertEquals(1900.0, dp.expectedScore, 1e-9)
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
            assertEquals(.5, dp.probReachTarget, 1e-12)
            assertEquals((confirmed + 800).toDouble(), dp.expectedScore, 1e-9)
            assertEquals(mapOf(0L to .5, confirmed + 800 to .5), dp.scoreDistribution)
            assertEquals(listOf(1L, 2L, 3L), dp.bestRoute.map { it.blockId })
        }
    }

    @Test fun budgetCountsRecursiveMissesAndAllowsHitsAtCapacity() {
        fun solve(graph: RouteGraph, budget: Int, distribution: Boolean = false) = evaluateOfficialScoreRoute(graph, 1,
            enhanceNodeIds = emptySet(), targetScore = 1, shelfModel = emptyShelf, maxStates = budget, includeDistribution = distribution).dp

        val error = assertThrows(OfficialRouteSolverBudgetExceededException::class.java) { solve(link, 1) }
        assertEquals(2, error.nodeStates)
        assertEquals(0, error.visitStates)
        // The deterministic LINK drop reaches the second node at exactly two occupied slots.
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
        // Opening 500 + event block 100 + area clear 500 + arena EX collection 300.
        val config = ScoreTargetGateConfig(openingExWinProb = .4)
        val linear = route(Node.EVENT, Node.CLEAR)
        val fork = listOf(linear.first().copy(nextBlockIds = listOf(2, 3)), linear.last(), linear.last().copy(blockId = 3))
        for (nodes in listOf(linear, fork, route(Node.START, Node.EVENT, Node.CLEAR))) {
            val dp = evaluateOfficialScoreRoute(nodes.toPlanningRouteGraph(), 1, enhanceNodeIds = emptySet(),
                targetScore = 1400, config = config).dp
            assertEquals(1400L, dp.hardUpperBound)
            assertEquals(.4 / 5, dp.probReachTarget, 1e-12)
            assertEquals(dp.probReachTarget, dp.scoreDistribution.getValue(1400), 1e-12)
            assertEquals(1.0, dp.scoreDistribution.values.sum(), 1e-12)
        }
    }

    @Test fun unknownArenaRetriesTheDrawnFightWithItsOnlyRevive() {
        val graph = route(Node.START, Node.EVENT, Node.CLEAR).toPlanningRouteGraph()
        val state = PlanningState(1, 1, emptySet(), emptySet(), emptyMap(), 0, false, true, enhanceNodeIds = emptySet())
        val dp = evaluateOfficialScoreRoute(graph, 1, planningState = state, confirmedPts = 500, targetScore = 1400,
            config = ScoreTargetGateConfig(midRunExWinProb = .4)).dp
        assertEquals(.64 / 5, dp.probReachTarget, 1e-12)
        assertEquals(.36 / 5, dp.scoreDistribution.getValue(0), 1e-12)
        assertEquals(1.0 - .36 / 5, dp.clearProb, 1e-12)
    }

    @Test fun reducedEventReceiptsKeepSlotStakesAtFaceValue() {
        val pool = UnknownEventPool(ScoreSettings.currentOfficial(), .98)
        fun maxGold(wallet: Int) = pool.outcomes(5, true, wallet).keys.maxOf { it.coins }
        assertEquals(1400, maxGold(599))
        assertEquals(2200, maxGold(600))
        assertEquals(2200, maxGold(1799))
        assertEquals(3800, maxGold(1800))
        assertEquals(8000, pool.outcomes(5, false, 0).keys.maxOf { it.coins })
        assertTrue(pool.outcomes(5, true, 0).any { (o, p) -> o.base == 300L && o.coins == 1113 && p > 0 })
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
        assertEquals(1900L, result.hardUpperBound)
        assertEquals(PlanningDecision.ACCEPT, result.gate.decision)
        assertTrue(result.expectedScore.isNaN())
        assertTrue(result.gate.reason, "超出状态预算" in result.gate.reason)
    }

    @Test fun nonStrictDagComputesExpectedScoreAndZeroBudgetFallsBackToCeilingOnly() {
        val nodes = route(Node.START, Node.LINK)
        val state = PlanningState(1, 1, emptySet(), emptySet(), emptyMap(), 0, false, false,
            alphaRupee = 0, enhanceNodeIds = emptySet())
        fun evaluate(current: Long, budget: Int) = evaluateMidRunScoreTargetOnDag(nodes, current, ScoreCounts(units = 10),
            1, 1900, state, maxStates = budget)

        val solved = requireNotNull(evaluate(1, 2))
        assertEquals(ScoreTargetStage.MID_RUN, solved.stage)
        assertEquals(1000L, solved.confirmedPts)
        assertEquals(1900L, solved.targetScore)
        assertEquals(1900L, solved.hardUpperBound)
        assertEquals(1900.0, solved.expectedScore, 1e-9)
        assertEquals(listOf(1L, 2L), solved.bestRoute.map { it.blockId })
        assertEquals(PlanningDecision.ACCEPT, solved.gate.decision)
        assertFalse(solved.shouldRetire)
        assertFalse(solved.retireLive(dryRun = false))
        assertTrue(solved.gate.reason.contains("已达到目标"))

        val ceilingFallback = requireNotNull(evaluate(1, 1))
        assertEquals(1900L, ceilingFallback.hardUpperBound)
        assertEquals(PlanningDecision.ACCEPT, ceilingFallback.gate.decision)
        assertTrue(ceilingFallback.expectedScore.isNaN())
        assertTrue(ceilingFallback.gate.reason.contains("已达到目标"))
        assertNull(evaluate(99, 2))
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

    @Test fun ceilingConvergesMonotonicallyAcrossAreaFiveSuffixAndCoincidesWithSettledScore() {
        val settings = ScoreSettings.currentOfficial()
        val ex = LabyrinthMapNode(5, 6, 1, 506L, Node.EX_BATTLE, 770520101, listOf(507L), false)
        val shop = LabyrinthMapNode(5, 7, 1, 507L, Node.SHOP, null, listOf(508L), false)
        val boss = LabyrinthMapNode(5, 8, 1, 508L, Node.BOSS, 770530301, emptyList(), true)
        val map = listOf(ex, shop, boss)
        val shelf = ShopShelfModel(listOf(1.0 to listOf(ShopItem("relic-1", ShopItemKind.RELIC_1STAR, 1800, relicId = 11001))))

        val ledger = com.landosol.toolbox.labyrinth.LabyrinthAlphaRupeeLedger()
        ledger.onShopCoinsObserved(1500, confirmed = true, timestampMillis = 100L)
        ledger.onAssetsConfirmed((1001..1005).map(Int::toString), listOf("40001"), timestampMillis = 110L, blockId = null)

        fun eval(remaining: List<LabyrinthMapNode>, relics: Set<Int>, gold: Int) = evaluateMidRunScoreTarget(
            remainingRouteNodes = remaining,
            confirmedCounts = ledger.confirmedCounts(),
            difficulty = 5,
            targetScore = 1L,
            planningState = PlanningState(5, 5, (1001..1005).map(Int::toString).toSet(), relics, emptyMap(),
                remaining.count { it.blockType == Node.SHOP }, false, false, alphaRupee = gold,
                enhanceNodeIds = emptySet(), guildId = 1),
            settings = settings,
            config = ScoreTargetGateConfig(shopPolicy = ShopPlanningPolicy(refreshEnabled = false)),
            shelfModel = shelf,
        )

        val beforeEx = eval(map, setOf(40001), 1500)

        // Win EX with 50s remaining (+800g -> 2300g), dropping 1 relic + 1 unit.
        ledger.onBlockCleared(506L, 5, Node.EX_BATTLE, areaEnd = false, timestampMillis = 200L)
        ledger.onBattleWon(506L, 5, com.landosol.toolbox.labyrinth.LabyrinthCombatKind.EX, 200L,
            observedGold = 800, enhanceNodeIds = emptySet(), relicIds = setOf(40001))
        ledger.onAssetsConfirmed(listOf("1006"), listOf("11002"), timestampMillis = 210L, blockId = 506L)
        val beforeShop = eval(listOf(shop, boss), setOf(40001, 11002), 2300)

        // Buy 1-star relic at shop (-1800g -> 500g), leaving only final Boss.
        ledger.onBlockCleared(507L, 5, Node.SHOP, areaEnd = false, timestampMillis = 300L)
        ledger.onShopPurchaseCommitted(1800, timestampMillis = 310L, blockId = 507L)
        ledger.onAssetsConfirmed(emptyList(), listOf("11001"), timestampMillis = 320L, blockId = 507L)
        val beforeBoss = eval(listOf(boss), setOf(40001, 11002, 11001), 500)

        // Clear Area 5 final Boss (+100 block +500 area +1500 boss = +2100 base = +4200 final).
        ledger.onBlockCleared(508L, 5, Node.BOSS, areaEnd = true, timestampMillis = 400L)
        ledger.onBattleWon(508L, 5, com.landosol.toolbox.labyrinth.LabyrinthCombatKind.BOSS, 400L,
            enhanceNodeIds = emptySet(), isFinalBoss = true)
        val settled = computeFinalScore(settings, 5, ledger.confirmedCounts())

        assertTrue("U0=${beforeEx.hardUpperBound} >= U1=${beforeShop.hardUpperBound}", beforeEx.hardUpperBound >= beforeShop.hardUpperBound)
        assertTrue("U1=${beforeShop.hardUpperBound} >= U2=${beforeBoss.hardUpperBound}", beforeShop.hardUpperBound >= beforeBoss.hardUpperBound)
        assertEquals(beforeBoss.confirmedPts + 4200L, beforeBoss.hardUpperBound)
        assertEquals(settled, beforeBoss.hardUpperBound)
    }

    @Test fun difficultyOneAreaThreeBossIsFinalBossWithZeroDropsAndZeroBattleCoins() {
        val boss = LabyrinthMapNode(3, 7, 1, 307L, Node.BOSS, 770330401, emptyList(), true)
        val diff1 = evaluateOfficialScoreRoute(listOf(boss).toPlanningRouteGraph(), difficulty = 1,
            enhanceNodeIds = emptySet(), confirmedPts = 1000L).dp
        // Area 3 final boss on difficulty 1 (100%): block 100 + area 500 + boss 1500 = 2100 (0 drops).
        assertEquals(3100L, diff1.hardUpperBound)
        assertEquals(3100.0, diff1.expectedScore, 1e-9)
        assertEquals(ScoreTargetGateConfig().openingBossWinProb, diff1.clearProb, 1e-12)

        val diff5 = evaluateOfficialScoreRoute(listOf(boss).toPlanningRouteGraph(), difficulty = 5,
            enhanceNodeIds = emptySet(), confirmedPts = 1000L).dp
        // Area 3 boss on difficulty 5 (200%) is NOT final: +2100 base + up to (200 relic + 200 units) = +5000.
        assertEquals(6000L, diff5.hardUpperBound)
    }

    @Test fun guildFiveOpeningRandomRelicStaysContinuousAcrossObservation() {
        val boss = listOf(LabyrinthMapNode(5, 8, 1, 508L, Node.BOSS, 770530301, emptyList(), true)).toPlanningRouteGraph()
        val opening = evaluateOfficialScoreRoute(boss, difficulty = 5, guildId = 5, enhanceNodeIds = setOf(31)).dp
        // 4 units (400) + 40005/50005/random 1-star (600) + final boss (2100) = 3100 base -> 6200 at diff 5.
        assertEquals(6200L, opening.hardUpperBound)

        val beforeEffectState = PlanningState(5, 5, (1001..1005).map(Int::toString).toSet(),
            setOf(40005, 50005), emptyMap(), 0, false, false, alphaRupee = 0, enhanceNodeIds = setOf(31), guildId = 5,
            openingRandomRelicObserved = false)
        val beforeEffect = evaluateOfficialScoreRoute(boss, difficulty = 5, guildId = 5,
            planningState = beforeEffectState, confirmedPts = 1600L).dp
        val confirmed = evaluateOfficialScoreRoute(boss, difficulty = 5, guildId = 5,
            planningState = beforeEffectState, confirmedPts = 1600L)
        assertEquals(1600L, confirmed.confirmedPts)
        val afterEffectState = beforeEffectState.copy(relicIds = setOf(40005, 50005, 11001), openingRandomRelicObserved = true)
        val afterEffect = evaluateOfficialScoreRoute(boss, difficulty = 5, guildId = 5,
            planningState = afterEffectState, confirmedPts = 2000L).dp
        // If opening RELIC_EFFECT was missed, buying a later 1-star shop relic must not erase the opening credit.
        val afterShopOnlyState = beforeEffectState.copy(relicIds = setOf(40005, 50005, 11002), openingRandomRelicObserved = false)
        val afterShopOnly = evaluateOfficialScoreRoute(boss, difficulty = 5, guildId = 5,
            planningState = afterShopOnlyState, confirmedPts = 2000L).dp

        assertEquals(opening.hardUpperBound, beforeEffect.hardUpperBound)
        assertEquals(opening.hardUpperBound, afterEffect.hardUpperBound)
        assertEquals(opening.hardUpperBound + 400L, afterShopOnly.hardUpperBound)
    }

    @Test fun pendingEvents1108To1112AndCustomSettingsCeilingOutcomesStaySound() {
        val eventNode = LabyrinthMapNode(3, 3, 1, 303L, Node.EVENT, null, emptyList(), true)
        val state1112 = PlanningState(1, 3, emptySet(), emptySet(), emptyMap(), 0, false, false,
            alphaRupee = 0, enhanceNodeIds = emptySet(), cursorBlockId = 303L, pendingEventId = 1112)
        val resolvedEvent = evaluateOfficialScoreRoute(listOf(eventNode).toPlanningRouteGraph(), difficulty = 1,
            planningState = state1112, confirmedPts = 1000L, zeroRewardNodeIds = setOf(303L)).dp
        // Pending 1112 on an already-entered node must not be skipped: 11122 yields up to 5 units (+500).
        assertEquals(1500L, resolvedEvent.hardUpperBound)
        val ownsJun = state1112.copy(ownedCharacterIds = setOf("1047"))
        val deduplicated = evaluateOfficialScoreRoute(listOf(eventNode).toPlanningRouteGraph(), 1,
            planningState = ownsJun, confirmedPts = 1000, zeroRewardNodeIds = setOf(303)).dp
        assertEquals(1400L, deduplicated.hardUpperBound)
        assertEquals(1300.0, deduplicated.expectedScore, 1e-9)
        val ordinary = UnknownEventPool(ScoreSettings.currentOfficial(), .98)
        fun mean(shop: Boolean, owned: Set<String>) = ordinary.outcomes(3, false, 0, shop, owned)
            .entries.sumOf { (o, p) -> o.base * p }
        assertEquals(200.0 / 6, mean(false, emptySet()) - mean(true, emptySet()), 1e-9)
        assertEquals(100.0 / 6, mean(false, emptySet()) - mean(false, setOf("1047")), 1e-9)

        val highRelic = ScoreSettings.currentOfficial().copy(relicPts = 1200, exPts = 1000)
        val pool = UnknownEventPool(highRelic, 0.98)
        assertEquals(1300L, pool.ceilingOutcomes(3, reduced = false, wallet = 0).maxOf { it.base })

        val highUnit = ScoreSettings.currentOfficial().copy(unitPts = 150, relicPts = 100)
        val normal = listOf(LabyrinthMapNode(1, 2, 1, 102L, Node.NORMAL_BATTLE, null, emptyList(), true)).toPlanningRouteGraph()
        val normalEval = evaluateOfficialScoreRoute(normal, difficulty = 1, settings = highUnit,
            enhanceNodeIds = emptySet(), confirmedPts = 1000L).dp
        assertTrue("ceiling ${normalEval.hardUpperBound} >= dp max ${normalEval.scoreDistribution.keys.max()}",
            normalEval.hardUpperBound >= normalEval.scoreDistribution.keys.max())
    }

    @Test fun arenaCeilingUsesNinetySecondBattleTimerWhileExpectedDpUsesFiftyFour() {
        val settings = ScoreSettings.currentOfficial()
        val pool = UnknownEventPool(settings, 0.98)
        assertTrue(pool.ceilingOutcomes(5, false, 0).any { it.base == 300L && it.coins == 1950 })
        assertTrue(pool.outcomes(5, false, 0).keys.any { it.base == 300L && it.coins == 1590 })

        val graph = listOf(
            LabyrinthMapNode(5, 1, 1, 501L, Node.EVENT, null, listOf(502L), false),
            LabyrinthMapNode(5, 2, 1, 502L, Node.SHOP, null, emptyList(), true),
        ).toPlanningRouteGraph()
        val shelf = ShopShelfModel(listOf(1.0 to listOf(ShopItem("r1", ShopItemKind.RELIC_1STAR, 1800))))
        val state = PlanningState(5, 5, emptySet(), emptySet(), emptyMap(), 1, false, false,
            alphaRupee = 0, enhanceNodeIds = emptySet(), cursorBlockId = 501L, pendingEventId = 1117)
        val result = evaluateOfficialScoreRoute(graph, difficulty = 5, settings = settings, planningState = state,
            config = ScoreTargetGateConfig(shopPolicy = ShopPlanningPolicy(refreshEnabled = false)),
            zeroRewardNodeIds = setOf(501L), confirmedPts = 1000L, shelfModel = shelf).dp
        // Pending 11172 at 90s pays 1950g (affording the 1800g 1-star relic, +400 d5); expected DP at 54s pays 1590g.
        assertEquals(3200L, result.hardUpperBound)
        assertEquals(2800L, result.scoreDistribution.keys.max())
        assertEquals(2800.0, result.expectedScore, 1e-6)
        assertEquals(0.98, result.clearProb, 1e-12)
    }

    @Test fun unbuyableSelectorsDoNotChangeJunOwnershipBeforeEvent1112() {
        val graph = listOf(
            LabyrinthMapNode(3, 1, 1, 301L, Node.SHOP, null, listOf(302L), false),
            LabyrinthMapNode(3, 2, 1, 302L, Node.EVENT, null, emptyList(), true),
        ).toPlanningRouteGraph()
        val config = ScoreTargetGateConfig(shopPolicy = ShopPlanningPolicy(refreshEnabled = false))
        fun eval(pool: Set<String>): RouteDpResult {
            val offer = ShopItem("choice", ShopItemKind.ROLE_CHOICE_IMPRINT, 1000, choicePool = pool)
            val state = PlanningState(5, 3, emptySet(), emptySet(), emptyMap(), 1, false, false,
                alphaRupee = 1000, enhanceNodeIds = emptySet(), cursorBlockId = 301L,
                openShop = ShopVisitState(301L, shelf = listOf(offer)))
            return evaluateOfficialScoreRoute(graph, difficulty = 5, planningState = state, config = config,
                zeroRewardNodeIds = setOf(301L), confirmedPts = 1000L).dp
        }
        val withJunAndOthers = eval(setOf("1047", "1002", "1003"))
        val withoutJun = eval(setOf("1002", "1003"))
        val junOnly = eval(setOf("1047"))
        assertEquals(withoutJun.hardUpperBound, withJunAndOthers.hardUpperBound)
        assertEquals(withoutJun.expectedScore, withJunAndOthers.expectedScore, 1e-9)
        assertEquals(withoutJun.hardUpperBound, junOnly.hardUpperBound)
    }

    @Test fun nonFinalBossTeamCountDistributionWeightsDownstreamShopExpectation() {
        val boss = LabyrinthMapNode(3, 6, 1, 306L, Node.BOSS, 770330401, listOf(401L), true)
        val shop = LabyrinthMapNode(4, 1, 1, 401L, Node.SHOP, null, emptyList(), true)
        val graph = listOf(boss, shop).toPlanningRouteGraph()
        // Area 3 non-final Boss at D5 (no enhance):
        // team 1 @ 54s -> 675 + 2300 = 2975g (affords 2500g relic);
        // team 2 @ 45s -> 600 + 1400 = 2000g (cannot afford 2500g relic);
        // team 3 @ 45s -> 600 + 0 = 600g (cannot afford 2500g relic).
        val shelf = ShopShelfModel(listOf(1.0 to listOf(ShopItem("relic-mid", ShopItemKind.RELIC_2STAR, 2500))))
        val config = ScoreTargetGateConfig(shopPolicy = ShopPlanningPolicy(refreshEnabled = false, area4ShelfModel = shelf))
        val state = PlanningState(5, 3, (1001..1005).map(Int::toString).toSet(), emptySet(), emptyMap(),
            1, false, false, alphaRupee = 0, enhanceNodeIds = emptySet())

        // Without estimator, fallback uses 1/2/3-team priors (0.65 team 1 -> buys 2500g relic for +400 d5, 0.35 team 2/3 -> 0).
        val fallback = evaluateOfficialScoreRoute(graph, 5, planningState = state, config = config, shelfModel = shelf).dp
        val team1Only = evaluateOfficialScoreRoute(graph, 5, planningState = state, config = config, shelfModel = shelf,
            passEstimator = BattlePassEstimator { _, _ ->
                PassEstimate(0.5, 1.0, outcomes = listOf(
                    BattleOutcome(0.5, BattleOutcomeResult.WIN, 1, 1, null, 54.0, null, 20.0),
                    BattleOutcome(0.5, BattleOutcomeResult.WIPE, 1, null, null, null, null, 20.0),
                ))
            }).dp
        val halfTeam1HalfTeam3 = evaluateOfficialScoreRoute(graph, 5, planningState = state, config = config, shelfModel = shelf,
            passEstimator = BattlePassEstimator { _, _ ->
                PassEstimate(0.8, 2.0, outcomes = listOf(
                    BattleOutcome(0.4, BattleOutcomeResult.WIN, 1, 1, null, 54.0, null, 20.0),
                    BattleOutcome(0.4, BattleOutcomeResult.WIN, 3, 3, null, 45.0, null, 60.0),
                    BattleOutcome(0.2, BattleOutcomeResult.WIPE, 3, null, null, null, null, 90.0),
                ))
            }).dp
        // Team-1-only buys the 2500g relic (+400 d5) 100% of clears (unaffected by 0.5 wipe rate).
        assertEquals(team1Only.expectedScore - 0.35 * 400.0, fallback.expectedScore, 1e-6)
        // 50% team-1 / 50% team-3 on clears buys the 2500g relic 50% of clears -> -200 pts vs team-1-only.
        assertEquals(team1Only.expectedScore - 200.0, halfTeam1HalfTeam3.expectedScore, 1e-6)
        assertEquals(0.8, halfTeam1HalfTeam3.clearProb, 1e-12)
    }

    @Test fun initCashPruningMatchesCeilingAtNinetySecondArenaTimer() {
        val ev = LabyrinthMapNode(5, 1, 1, 501L, Node.EVENT, null, listOf(502L), false)
        val shop = LabyrinthMapNode(5, 2, 1, 502L, Node.SHOP, null, emptyList(), true)
        val graph = listOf(ev, shop).toPlanningRouteGraph()
        // At Area 5 EVENT (1117 EX), 54s yields 1590g (< 1800g relic), while 90s yields 1950g (>= 1800g relic).
        // With targetScore = 3200 (only reachable at 90s), init cash upper bound must agree with ceiling() and never falsely prune!
        val shelf = ShopShelfModel(listOf(1.0 to listOf(ShopItem("r1", ShopItemKind.RELIC_1STAR, 1800))))
        val state = PlanningState(5, 5, emptySet(), emptySet(), emptyMap(), 1, false, false,
            alphaRupee = 0, enhanceNodeIds = emptySet(), cursorBlockId = 501L, pendingEventId = 1117)
        val eval = evaluateOfficialScoreRoute(graph, 5, planningState = state, confirmedPts = 1000L,
            zeroRewardNodeIds = setOf(501L), targetScore = 3200L, shelfModel = shelf,
            config = ScoreTargetGateConfig(shopPolicy = ShopPlanningPolicy(refreshEnabled = false)))
        assertEquals(3200L, eval.dp.hardUpperBound)
        assertEquals(2800.0, eval.dp.expectedScore, 1e-6)
    }
}

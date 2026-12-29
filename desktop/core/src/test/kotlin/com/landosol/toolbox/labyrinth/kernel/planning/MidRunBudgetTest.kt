package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.gamedata.EventChoiceResource
import com.landosol.toolbox.gamedata.EventResource
import com.landosol.toolbox.labyrinth.*
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthEventChoiceObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthEventChoiceVisual
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import org.junit.Assert.*
import org.junit.Test

class MidRunBudgetTest {
    private val roles = (1001..1006).map(Int::toString).toSet()
    private val enhancements = setOf(11, 21, 31, 41)
    private val relics = OpeningEconomy.from(1, enhancements).relicIds
    private val estimator = object : BattlePassEstimator {
        override val supportsUnknownNormal = true
        override fun estimate(state: PlanningState, exam: BattleExam) =
            PassEstimate(if (state.alphaRupee!! >= 2500) .93 else .82, 1.0, predictedWinRemRatio = .63)
    }

    // Four shops and reconverging columns. IDs 1, 14, 20, 46 and 50 leave 70, 57, 51, 25 and 21 tiles.
    private val map = buildList {
        var first = 1L
        for (area in 1..5) {
            val widths = when (area) {
                2 -> listOf(1, 2, 2, 1, 2, 2, 3, 1)
                4 -> listOf(1, 2, 1, 2, 1, 1, 2, 3, 1)
                else -> listOf(1, 2, 2, 2, 2, 2, 2, 1)
            }
            for ((col, width) in widths.withIndex()) {
                val next = (0 until (widths.getOrNull(col + 1) ?: 0)).map { first + width + it }
                repeat(width) { row ->
                    val type = when {
                        col == 0 -> Node.START
                        col == widths.lastIndex && area in listOf(3, 5) -> Node.BOSS
                        area in 2..5 && col == widths.lastIndex - 1 && row == 0 -> Node.SHOP
                        col == 3 && row == 0 -> Node.EVENT
                        col == 2 && row == 0 || col == 5 && area >= 4 -> Node.EX_BATTLE
                        col == 1 && row == 0 || col == 4 && row == 0 -> Node.NORMAL_BATTLE
                        row == 0 -> Node.LINK
                        else -> Node.RELIC
                    }
                    val quest = when (type) {
                        Node.BOSS -> if (area == 3) 770330401 else 770530301
                        Node.EX_BATTLE -> 77000000 + area * 10000 + col * 100 + 1
                        else -> null
                    }
                    add(LabyrinthMapNode(area, col + 1, row + 1, first + row, type, quest, next, next.isEmpty()))
                }
                first += width
            }
        }
    }

    private fun graph(id: Long) = requireNotNull(buildForwardReachableGraph(map, id)).also {
        assertEquals(71 - id, it.order.size.toLong())
    }
    private fun state(area: Int) = PlanningState(5, area, roles, relics, emptyMap(), 4, true, false,
        alphaRupee = 3400, targetScore = 50_000, enhanceNodeIds = enhancements, guildId = 1)

    private fun measure(label: String, evaluate: () -> Unit) {
        val started = System.nanoTime()
        evaluate()
        val millis = (System.nanoTime() - started) / 1_000_000
        println("$label: ${millis}ms")
        assertTrue("$label took ${millis}ms", millis < 1500)
    }

    @Test fun full70() = full(1)
    @Test fun full57() = full(14)
    private fun full(id: Long) {
        val graph = graph(id)
        measure("full ${graph.order.size}") {
            val eval = evaluateOfficialScoreRoute(graph, 5, planningState = state(graph.nodes.getValue(id).area),
                passEstimator = estimator, targetScore = 50_000, confirmedPts = 12_000,
                zeroRewardNodeIds = setOf(id), includeDistribution = false, maxStates = 65_000)
            // The pre-folding solver's mass at or above 50,000 matches the clear probability
            // to rounding precision on both maps. Its route and time resolve the score ties.
            val whole = id == 1L
            val clear = if (whole) .7431607093879691 else .8231167675601125
            assertEquals(if (whole) 66788.48960175458 else 58142.488523889246, eval.dp.expectedScore, 1e-7)
            assertEquals(clear, eval.dp.clearProb, 1e-10)
            assertEquals(clear, eval.dp.probReachTarget, 1e-10)
            assertEquals(if (whole) 465.6088137614498 else 422.4432711396194, eval.dp.expectedTimeSec, 1e-8)
            assertEquals(if (whole) 71800L else 62800L, eval.dp.hardUpperBound)
            assertEquals(referenceRoute(id), eval.dp.bestRoute.map { it.blockId })
            if (whole) assertTrue(eval.usedModel)
        }
    }

    private fun referenceRoute(id: Long): List<Long> {
        val route = listOf(1L, 2, 4, 6, 8, 10, 12, 14, 15, 16, 18, 20, 21, 23, if (id == 1L) 25L else 26L,
            28, 29, 30, 32, 34, 36, 38, 40, 42, 43, 44, 46, 47, 49, 50, 51, 54, 56, 57, 58, 60, 62, 64, 66, 68, 70)
        return route.dropWhile { it != id }
    }

    @Test fun fork51() = fork(20)
    @Test fun fork25() = fork(46)
    @Test fun fork21() = fork(50)
    private fun fork(id: Long) {
        val area = map.single { it.blockId == id }.area
        measure("fork ${graph(id).order.size}") {
            val counts = ScoreCounts(areasCleared = AreaClears.Count(area - 1), units = 8 * area,
                blocksCleared = BlockClears.Count(6 * area), relics = 5 * area, normalWins = area * 2, exWins = area * 2)
            val result = replanMidRunRouteFromCurrentNode(map, null, id, counts, 5, 50_000, state(area), estimator)
            assertNotNull(result)
            val score = when (id) {
                20L -> 61089.33328060404
                46L -> 61402.74505311003
                else -> 56815.99707860584
            }
            assertEquals(score, result!!.expectedScore, 1e-7)
            assertEquals(referenceRoute(id), result.bestRemainingRoute.map { it.blockId })
        }
    }

    @Test fun aShopAndAnAnonymousDropPreserveTheNextCoinRelicBoundary() {
        val nodes = listOf(
            LabyrinthMapNode(4, 1, 1, 1, Node.SHOP, null, listOf(2), true),
            LabyrinthMapNode(5, 1, 1, 2, Node.NORMAL_BATTLE, 42, listOf(3), false),
            LabyrinthMapNode(5, 2, 1, 3, Node.BOSS, 43, emptyList(), true),
        ).toPlanningRouteGraph()
        val item = ShopItem("imprint", ShopItemKind.ROLE_IMPRINT, 500, observedPrice = 500)
        val shelf = ShopShelfModel(listOf(.5 to listOf(item), .5 to emptyList()))
        val config = ScoreTargetGateConfig(strictProbabilityScreening = true,
            shopPolicy = ShopPlanningPolicy(refreshEnabled = false))
        for (coinRelic in listOf(50003, 50009)) for (gold in listOf(1498, 1499)) {
            val run = state(4).copy(alphaRupee = gold, relicIds = relics + coinRelic, blockedCharacterIds = setOf("1006"))
            val model = BattlePassEstimator { s, exam ->
                assertEquals(roles, s.ownedCharacterIds)
                assertEquals(roles - "1006", s.combatOwnedCharacterIds)
                val p = if (!exam.isBoss) 1.0 else if (s.alphaRupee!! >= 1500) .9 else .2
                PassEstimate(p, 1.0, outcomes = listOf(
                    BattleOutcome(p, BattleOutcomeResult.WIN, 1, 1, .6, 54.0, if (exam.isBoss) 0 else 501,
                        if (exam.isBoss) 8.0 else 6.0),
                    BattleOutcome(1 - p, BattleOutcomeResult.WIPE, 1, null, null, null, 0, 12.0)))
            }
            val dp = evaluateOfficialScoreRoute(nodes, 5, planningState = run, passEstimator = model,
                config = config, confirmedPts = 45000, targetScore = 51200, shelfModel = shelf, includeDistribution = true).dp
            // Buying the imprint makes 998/999 coins. The next battle pays 501 on a win.
            val hit = .5 * (if (gold == 1499) .9 else .2)
            val clear = hit + .5 * .9
            assertEquals(51100.0, dp.expectedScore, 1e-9)
            assertEquals(clear, dp.clearProb, 1e-12)
            assertEquals(hit, dp.probReachTarget, 1e-12)
            assertEquals(31 - 4 * clear, dp.expectedTimeSec, 1e-9)
            assertEquals(setOf(0L, 51000L, 51200L), dp.scoreDistribution.keys)
            assertEquals(hit, dp.scoreDistribution.getValue(51200L), 1e-12)
            assertEquals(1 - clear, dp.scoreDistribution.getValue(0L), 1e-12)
        }
    }

    @Test fun junCanEnableFutureInferenceAfterAnAnonymousEventDrop() {
        val graph = listOf(LabyrinthMapNode(3, 1, 1, 1, Node.EVENT, null, listOf(2), true),
            LabyrinthMapNode(4, 1, 1, 2, Node.EX_BATTLE, 42, emptyList(), true)).toPlanningRouteGraph()
        val four = roles.take(4).toSet()
        for (blocked in listOf(emptySet(), setOf("1047"))) {
            val run = state(3).copy(ownedCharacterIds = four, concreteAssets = false,
                relicIds = relics + 50009, blockedCharacterIds = blocked)
            val model = BattlePassEstimator { s, _ ->
                assertEquals(four + "1047", s.combatOwnedCharacterIds)
                PassEstimate(.5, 1.0)
            }
            val result = evaluateOfficialScoreRoute(graph, 5, planningState = run, passEstimator = model)
            assertEquals(blocked.isEmpty(), result.usedModel)
        }
    }

    @Test fun mixedModelWipesKeepAbsoluteScoreAndExactCurrentAreaGold() {
        val graph = listOf(LabyrinthMapNode(5, 1, 1, 1, Node.SHOP, null, listOf(2), false),
            LabyrinthMapNode(5, 2, 1, 2, Node.BOSS, 43, emptyList(), true)).toPlanningRouteGraph()
        val item = ShopItem("30001", ShopItemKind.RELIC_3STAR, 500, relicId = 30001, observedPrice = 500)
        val shelf = ShopShelfModel(listOf(.5 to listOf(item), .5 to emptyList()))
        val balances = mutableSetOf<Int>()
        val model = BattlePassEstimator { s, _ ->
            balances += s.alphaRupee!!
            if (s.alphaRupee == 999) PassEstimate(1.0, 1.0)
            else PassEstimate(0.0, 1.0, outcomes = listOf(
                BattleOutcome(1.0, BattleOutcomeResult.WIPE, 1, null, null, null, 0, 8.0)))
        }
        val dp = evaluateOfficialScoreRoute(graph, 5, planningState = state(5).copy(alphaRupee = 1499),
            passEstimator = model, shelfModel = shelf, confirmedPts = 45123, targetScore = 0,
            config = ScoreTargetGateConfig(shopPolicy = ShopPlanningPolicy(refreshEnabled = false))).dp
        assertEquals(setOf(999, 1499), balances)
        assertEquals(.5, dp.clearProb, 1e-12)
        assertEquals((45123 + 4800) * .5, dp.expectedScore, 1e-9)
        assertEquals(mapOf(0L to .5, 49923L to .5), dp.scoreDistribution)
    }

    @Test fun guildEvent1104() = event(1104)
    @Test fun slateEvent1107() = event(1107)
    private fun event(eventId: Int) {
        val id = 20L
        val profiles = (1001..1010).associate { n ->
            n.toString() to LabyrinthRoleProfile(characterId = n.toString(), displayName = n.toString(),
                roleClass = if (n % 2 == 0) "攻击者" else "破防者", position = 400,
                attribute = LabyrinthCharacterAttribute.FIRE, damageType = LabyrinthRoleDamageType.PHYSICAL)
        }
        val planner = LabyrinthEventChoicePlanner(profiles, LabyrinthTeamOptimizer(
            LabyrinthTeamScorer(LabyrinthTeamScoringConfig(attributeDamageBonus = (1..5).associateWith { 0.0 })), searchThreads = 1))
        val choices = officialEventTree(.9, .8, false).getValue(eventId).map {
            val i = it.choiceId % 10
            EventChoiceResource(it.choiceId.toString(), "选项$i", if (eventId == 1107) 4 - i else i, "")
        }
        val rect = EntryPixelRect(40, 50, 100, 120)
        val obs = LabyrinthEventChoiceObservation(EventResource(id = eventId.toString(), name = "事件", choices = choices),
            choices.map { LabyrinthEventChoiceVisual(it, rect, .9) }, "", .9, .2, 2, true)
        val ctx = LabyrinthRunPlanningContext(true, 5, 2, emptyList(), 4, true, false, relics, emptyMap(),
            3400, passEstimator = estimator, cacheFingerprint = "event-$eventId", targetScore = 50_000,
            enhanceNodeIds = enhancements, cursorBlockId = id, guildId = 1, confirmedPts = 12_000, remainingGraph = graph(id))
        measure("event $eventId") {
            val chosen = planner.decide(obs, roles, LabyrinthRoleDecisionContext(0), emptyMap(), planningContext = ctx)
            assertTrue(chosen is LabyrinthEventChoiceDecision.Select)
            chosen as LabyrinthEventChoiceDecision.Select
            assertTrue(chosen.explanation, chosen.utilityEstimated && "降级" !in chosen.explanation)
            assertEquals(if (eventId == 1104) "11041" else "11073", chosen.choiceId)
            assertEquals(if (eventId == 1104) 42094.00122394264 else 42210.48883725938, chosen.utility, 1e-7)
        }
    }
}

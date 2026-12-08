package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.labyrinth.kernel.planning.ScoreTargetGateConfig
import com.landosol.toolbox.labyrinth.kernel.planning.ShopPlanningPolicy
import com.landosol.toolbox.labyrinth.kernel.planning.ShopShelfModel
import com.landosol.toolbox.labyrinth.kernel.planning.evaluateOfficialScoreRoute
import com.landosol.toolbox.labyrinth.kernel.planning.toPlanningRouteGraph
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpeningMapBudgetTest {
    private val floors = listOf(
        listOf(Node.START, Node.NORMAL_BATTLE, Node.EVENT, Node.EX_BATTLE, Node.LINK, Node.RELIC),
        listOf(Node.START, Node.EVENT, Node.NORMAL_BATTLE, Node.RELIC, Node.EX_BATTLE, Node.SHOP, Node.RELIC),
        listOf(Node.START, Node.NORMAL_BATTLE, Node.EVENT, Node.LINK, Node.EX_BATTLE, Node.SHOP, Node.BOSS),
        listOf(Node.START, Node.LINK, Node.EX_BATTLE, Node.EVENT, Node.EX_BATTLE, Node.NORMAL_BATTLE, Node.LINK, Node.SHOP),
        listOf(Node.START, Node.NORMAL_BATTLE, Node.RELIC, Node.EX_BATTLE, Node.EVENT, Node.EX_BATTLE, Node.SHOP, Node.BOSS),
    )

    private fun map(offset: Long): List<LabyrinthMapNode> = floors.flatMapIndexed { index, types ->
        val area = index + 1
        val fork = listOf(4, 3, 3, 5, 4)[index]
        val other = listOf(Node.NORMAL_BATTLE, Node.LINK, Node.RELIC, Node.NORMAL_BATTLE, Node.NORMAL_BATTLE)[index]
        fun id(col: Int, row: Int) = offset + area * 100 + col * 10 + row
        types.flatMapIndexed { i, type ->
            val col = i + 1
            val next = when (col) {
                types.size -> emptyList()
                fork - 1 -> listOf(id(col + 1, 1), id(col + 1, 2))
                else -> listOf(id(col + 1, 1))
            }
            (if (col == fork) listOf(type, other) else listOf(type)).mapIndexed { row, kind ->
                val quest = if (kind != Node.BOSS) null else if (area == 3) 770330401 else 770530301
                LabyrinthMapNode(area, col, row + 1, id(col, row + 1), kind, quest, next, next.isEmpty())
            }
        }
    }

    @Test fun foldedWalletsMatchExactReceiptsAtForksAndRefreshedShelves() {
        val nodes = listOf(
            LabyrinthMapNode(3, 1, 1, 1, Node.START, null, listOf(2, 3), false),
            LabyrinthMapNode(3, 2, 1, 2, Node.EVENT, null, listOf(4), false),
            LabyrinthMapNode(3, 2, 2, 3, Node.LINK, null, listOf(4), false),
            LabyrinthMapNode(3, 3, 1, 4, Node.SHOP, null, listOf(5), false),
            LabyrinthMapNode(3, 4, 1, 5, Node.BOSS, null, emptyList(), true),
            LabyrinthMapNode(4, 1, 1, 6, Node.EVENT, null, listOf(7), false),
            LabyrinthMapNode(4, 2, 1, 7, Node.SHOP, null, emptyList(), true),
            LabyrinthMapNode(5, 1, 1, 8, Node.EX_BATTLE, null, listOf(9), false),
            LabyrinthMapNode(5, 2, 1, 9, Node.SHOP, null, listOf(10), false),
            LabyrinthMapNode(5, 3, 1, 10, Node.BOSS, null, emptyList(), true),
        ).toPlanningRouteGraph()
        val config = ScoreTargetGateConfig(strictProbabilityScreening = true, shopPolicy = ShopPlanningPolicy(refreshFromArea = 3))
        for (guild in listOf(2, 9)) {
            fun solve(explicitStock: Boolean, target: Long) = evaluateOfficialScoreRoute(nodes, 5, guildId = guild,
                enhanceNodeIds = (1..41).toSet(), targetScore = target, includeDistribution = false,
                config = if (explicitStock) config.copy(shopPolicy = config.shopPolicy.copy(area4ShelfModel = ShopShelfModel.unseenArea4)) else config,
                shelfModel = if (explicitStock) ShopShelfModel.forOwnedRelics(emptySet()) else null).dp
            val target = solve(true, 0).expectedScore.toLong()
            val reference = solve(true, target)
            val projected = solve(false, target)
            assertTrue(reference.probReachTarget > 0.0 && reference.probReachTarget < reference.clearProb)
            assertEquals(reference.bestRoute, projected.bestRoute)
            assertEquals(reference.hardUpperBound, projected.hardUpperBound)
            assertEquals(reference.expectedScore, projected.expectedScore, 1e-8)
            assertEquals(reference.probReachTarget, projected.probReachTarget, 1e-10)
            assertEquals(reference.clearProb, projected.clearProb, 1e-10)
            assertEquals(reference.expectedTimeSec, projected.expectedTimeSec, 1e-8)
        }
    }

    @Test fun exhaustedScoreRankingKeepsALegalSixExClearAndWarns() {
        val nodes = map(0)
        val policy = LabyrinthRoutePolicy(evaluationMode = LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP,
            shopPolicy = ShopPlanningPolicy(refreshFromArea = 3))
        val result = LabyrinthOpeningRouteMatcher().search(7, nodes, 5, policy, guildId = 9,
            enhanceNodeIds = (1..41).toSet(), maxOfficialStates = 0)
        assertTrue(result is RouteSearchResult.Found)
        val route = (result as RouteSearchResult.Found).route.nodes
        assertEquals(36, route.size)
        assertTrue(route.count { it.blockType == Node.EX_BATTLE } >= 6)
        assertTrue(route.zipWithNext().all { (a, b) -> a.area != b.area || b.blockId in a.nextBlockIds })
        assertTrue(AppLogger.snapshot().decodeToString().lineSequence().any { " W" in it && " PathB:" in it && "无目标分" in it && "公会 9" in it })
    }

    @Test fun fiveFloorOpeningsFinishWithinThePolicyBudget() {
        val matcher = LabyrinthOpeningRouteMatcher()
        val priorLog = AppLogger.snapshot().decodeToString()
        var sample = 0L
        for (guild in listOf(6, 9, 2)) for (enhancements in listOf((1..41).toSet(), null)) {
            for (target in listOf(0L, 48_000L)) for (strict in listOf(false, true)) {
                // Different block IDs also force a result-cache miss on every opening.
                val nodes = map(++sample * 1_000)
                val policy = LabyrinthRoutePolicy(evaluationMode = LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP,
                    shopPolicy = ShopPlanningPolicy(refreshFromArea = 3), targetScore = target, strictProbabilityScreening = strict)
                val start = System.nanoTime()
                val result = matcher.search(7, nodes, 5, policy, guildId = guild,
                    enhanceNodeIds = enhancements, maxOfficialStates = 180_000)
                val elapsedMs = (System.nanoTime() - start) / 1_000_000
                val case = "guild=$guild known=${enhancements != null} target=$target strict=$strict"
                assertTrue("$case $result", result is RouteSearchResult.Found)
                val route = (result as RouteSearchResult.Found).route.nodes
                assertEquals(case, 36, route.size)
                assertTrue(case, route.count { it.blockType == Node.EX_BATTLE } >= 6)
                assertTrue(case, route.zipWithNext().all { (a, b) -> a.area != b.area || b.blockId in a.nextBlockIds })
                assertTrue("$case took $elapsedMs ms", elapsedMs < 2_500)
            }
        }
        val warnings = AppLogger.snapshot().decodeToString().removePrefix(priorLog).lineSequence().filter {
            " PathB:" in it && ("上限" in it || "超预算" in it)
        }.toList()
        assertTrue(warnings.joinToString("\n"), warnings.isEmpty())
    }
}

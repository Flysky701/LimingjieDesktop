package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.labyrinth.kernel.planning.toPlanningRouteGraph

import com.landosol.toolbox.labyrinth.kernel.planning.ScoreTargetGateConfig
import com.landosol.toolbox.labyrinth.kernel.planning.ShopPlanningPolicy
import com.landosol.toolbox.labyrinth.kernel.planning.evaluateOfficialScoreRoute
import com.landosol.toolbox.labyrinth.kernel.planning.evaluateOpeningScoreTarget
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import kotlinx.serialization.json.Json
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteSearchOfficialDpTest {
    private val policy = LabyrinthRoutePolicy(
        evaluationMode = LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP,
        perfectStart = true,
    )

    @Test
    fun `boss lists remove higher scoring paths in both boss areas`() {
        val map = fiveAreaMap()
        val unrestricted = found(
            search(map, policy.copy(area3BossIds = emptySet(), area5BossIds = emptySet())),
        )
        assertTrue(unrestricted.nodes.filter { it.blockType == Node.BOSS }.all { it.row == 2 })

        val restricted = found(search(map, policy.copy(area5BossIds = setOf(310103))))
        val bosses = restricted.nodes.filter { it.blockType == Node.BOSS }
        assertEquals(listOf(3, 5), bosses.map { it.area })
        assertEquals(listOf(312505, 310103), bosses.map { LabyrinthBossCatalog.unitIdForQuest(it.area, it.questId) })
        assertEquals(RouteSearchResult.NoRoute, search(map, policy.copy(area3BossIds = setOf(301206))))
        assertEquals(RouteSearchResult.NoRoute, search(map, policy.copy(area5BossIds = setOf(319401))))
    }

    @Test
    fun `third block choice constrains both areas and cannot be bypassed by an edge`() {
        val map = fiveAreaMap()
        val expected = mapOf(
            LabyrinthThirdBlockChoice.RELIC to Node.RELIC,
            LabyrinthThirdBlockChoice.EVENT to Node.EVENT,
            LabyrinthThirdBlockChoice.EITHER to Node.RELIC,
        )
        for ((choice, type) in expected) {
            val route = found(search(map, policy.copy(thirdBlockChoice = choice)))
            assertEquals(listOf(type, type), route.nodes
                .filter { it.area in setOf(3, 5) && it.column == 3 }
                .map { it.blockType })
        }

        val bypass = map.map { node ->
            if (node.blockId == 302L) node.copy(nextBlockIds = listOf(304)) else node
        }
        assertEquals(RouteSearchResult.NoRoute, search(bypass))
        val eventOnly = map.filterNot { it.blockId == 503L }
        val relic = policy.copy(thirdBlockChoice = LabyrinthThirdBlockChoice.RELIC)
        val either = policy.copy(thirdBlockChoice = LabyrinthThirdBlockChoice.EITHER)
        assertEquals(RouteSearchResult.NoRoute, search(eventOnly, relic))
        assertTrue(search(eventOnly, either) is RouteSearchResult.Found)
    }

    @Test
    fun `resume includes the current block and rejects a conflicting third block`() {
        val map = fiveAreaMap()
        val matcher = LabyrinthOpeningRouteMatcher()
        val relic = policy.copy(thirdBlockChoice = LabyrinthThirdBlockChoice.RELIC)
        assertEquals(
            RouteSearchResult.NoRoute,
            matcher.search(7, map, policy = relic, currentBlockId = 313),
        )
        val resumed = found(matcher.search(7, map, difficulty = 1, policy = policy, currentBlockId = 313))
        assertEquals(setOf(3), resumed.nodes.map { it.area }.toSet())
        assertTrue(313L in resumed.blockIds)
        val aboveCeiling = policy.copy(targetScore = 100_000, strictProbabilityScreening = true)
        assertTrue(313L in found(matcher.search(7, map, difficulty = 1, policy = aboveCeiling, currentBlockId = 313)).blockIds)
    }

    @Test
    fun `official score favors EX over normal and relic without double counting rewards`() {
        val map = scoreFork()
        val score = scoreRouteOfficialDp(map)
        assertEquals(listOf(101L, 112L, 113L, 104L, 105L, 106L), score.bestRoute.map { it.blockId })
        assertEquals(7200.0, score.expectedScore, 0.0)
        assertEquals(7200L, score.hardUpperBound)
        assertEquals(mapOf(3600L to 1.0), scoreRouteOfficialDp(map, difficulty = 1).scoreDistribution)

        val route = found(LabyrinthOpeningRouteMatcher().search(7, map + basicArea(2) + bossArea(3), 1, policy))
        assertEquals(score.bestRoute, route.nodes.filter { it.area == 1 })
        assertFalse(route.nodes.any { it.area > 3 })
    }

    @Test
    fun `additional required node types can select a lower scoring branch`() {
        val map = scoreFork() + basicArea(2) + bossArea(3)
        val choice = policy.copy(
            thirdBlockChoice = LabyrinthThirdBlockChoice.EVENT,
            requiredBlockTypes = setOf(Node.RELIC),
        )
        val route = found(LabyrinthOpeningRouteMatcher().search(7, map, 1, choice))
        assertTrue(103L in route.blockIds)
        assertFalse(112L in route.blockIds)
    }

    @Test
    fun `settings and shared config round trip the official mode and summarize the third block`() {
        val settings = LabyrinthRerollSettings(
            difficulty = 1,
            routeEvaluationMode = LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP,
            thirdBlockChoice = LabyrinthThirdBlockChoice.EVENT,
        )
        val saved = Json.encodeToString(LabyrinthRerollSettings.serializer(), settings)
        val decoded = Json.decodeFromString(LabyrinthRerollSettings.serializer(), saved)
        assertEquals(settings, decoded)
        assertEquals(1, decoded.toConfig(7).difficulty)
        assertEquals(policy.evaluationMode, decoded.toConfig(7).routePolicy.evaluationMode)

        val share = LabyrinthSharedConfiguration(appVersion = "test", exportedAtMillis = 0, reroll = settings)
        val imported = LabyrinthConfigShareCodec.decode(LabyrinthConfigShareCodec.encode(share))
        assertEquals(settings, imported.reroll)
        val baseline = LabyrinthConfigurationValues(
            rerolls = mapOf(7L to LabyrinthRerollSettings(routeEvaluationMode = LabyrinthRouteEvaluationMode.VALUE_ROUTE)),
        )
        val summary = LabyrinthConfigImportPlan(imported, imported.modules, 7, baseline).changeSummary()
        assertTrue(summary.any { it.contains("官方高分路线") })
        assertTrue(summary.any { it.contains("区域 3 / 5 第三格（硬条件）") && it.contains("必须事件") })
    }

    @Test
    fun `route snapshot preview scores the saved path at its saved difficulty`() {
        val map = scoreFork()
        val snapshot = LabyrinthRouteJson(
            enterId = 7,
            guildId = 1,
            difficulty = 1,
            attempt = 1,
            rerollUntilFound = true,
            perfectStart = true,
            thirdBlockChoice = policy.thirdBlockChoice.name,
            area3BossIds = emptyList(),
            area5BossIds = emptyList(),
            nodes = map.filter { it.row == 1 }.map(::snapshotNode),
            shopPolicy = ShopPlanningPolicy(refreshFromArea = 1),
            allNodes = map.map(::snapshotNode),
            routeEvaluationMode = policy.evaluationMode.name,
        )
        val serialized = Json.encodeToString(LabyrinthRouteJson.serializer(), snapshot)
        val decoded = Json.decodeFromString(LabyrinthRouteJson.serializer(), serialized)
        val preview = LabyrinthRoutePreviewBuilder.build(decoded)

        assertEquals(policy.evaluationMode, decoded.evaluationMode)
        assertEquals("官方高分路线", preview.modeLabel)
        assertTrue(preview.issues.toString(), preview.topologyVerified)
        assertEquals(snapshot.shopPolicy, decoded.shopPolicy)
        val path = map.filter { it.row == 1 }.map { node -> node.copy(nextBlockIds = node.nextBlockIds.filter { it in decoded.blockIds }) }
        val expected = evaluateOfficialScoreRoute(path.toPlanningRouteGraph(), 1, guildId = 1,
            config = ScoreTargetGateConfig(shopPolicy = snapshot.shopPolicy)).dp
        assertEquals(expected.expectedScore, requireNotNull(preview.expectedScore), 1e-9)
        assertEquals(expected.hardUpperBound, preview.hardUpperBound)
        assertTrue(preview.note.contains(expected.expectedScore.toLong().toString()))
        assertFalse(preview.note.contains("通关期望"))
        val forged = decoded.copy(allNodes = decoded.allNodes.map {
            if (it.blockId == decoded.blockIds.first()) it.copy(nextBlockIds = emptyList()) else it
        })
        assertFalse(LabyrinthRoutePreviewBuilder.build(forged).topologyVerified)
        val key = LabyrinthRoutePreviewCache.keyOf(decoded)
        assertNotEquals(key, LabyrinthRoutePreviewCache.keyOf(decoded.copy(targetScore = 100)))
        assertNotEquals(key, LabyrinthRoutePreviewCache.keyOf(decoded.copy(difficulty = 5)))
        assertNotEquals(key, LabyrinthRoutePreviewCache.keyOf(decoded.copy(nodes = decoded.nodes.dropLast(1))))
    }

    @Test
    fun `opening matcher rejects routes that cannot reach configured targetScore`() {
        val map = fiveAreaMap()
        val matcher = LabyrinthOpeningRouteMatcher()
        val officialReject = matcher.search(
            enterId = 7L,
            nodes = map,
            difficulty = 5,
            policy = policy.copy(targetScore = 50_000L),
            guildId = 1,
        )
        assertTrue(officialReject is RouteSearchResult.Rejected)
        assertFalse((officialReject as RouteSearchResult.Rejected).fatal)

        val valueReject = matcher.search(
            enterId = 7L,
            nodes = map,
            difficulty = 5,
            policy = LabyrinthRoutePolicy(
                evaluationMode = LabyrinthRouteEvaluationMode.VALUE_ROUTE,
                valueAllowance = 3,
                targetScore = 50_000L,
            ),
            guildId = 1,
        )
        assertTrue(valueReject is RouteSearchResult.Rejected)
        assertFalse((valueReject as RouteSearchResult.Rejected).fatal)
    }

    @Test
    fun `official score DP without perfectStart and with EITHER allows EX at Area 3 and 5 column 3`() {
        val map = fiveAreaMap()
        val relaxed = policy.copy(perfectStart = false, thirdBlockChoice = LabyrinthThirdBlockChoice.EITHER)
        val route = found(search(map, relaxed))
        val col3Types = route.nodes.filter { it.area in setOf(3, 5) && it.column == 3 }.map { it.blockType }
        assertEquals(listOf(Node.EX_BATTLE, Node.EX_BATTLE), col3Types)

        // Explicit thirdBlockChoice = RELIC still constrains column 3 even when perfectStart = false.
        val relicOnly = policy.copy(perfectStart = false, thirdBlockChoice = LabyrinthThirdBlockChoice.RELIC)
        val relicRoute = found(search(map, relicOnly))
        assertEquals(listOf(Node.RELIC, Node.RELIC), relicRoute.nodes.filter { it.area in setOf(3, 5) && it.column == 3 }.map { it.blockType })
    }

    @Test
    fun `official score DP without targetScore values EVENT plus SHOP conversion via walletModel`() {
        val fork = listOf(
            node(1, 1, Node.START, 2, 12),
            node(1, 2, Node.NORMAL_BATTLE, 3),
            node(1, 3, Node.NORMAL_BATTLE, 4),
            node(1, 12, Node.EVENT, 13),
            node(1, 13, Node.SHOP, 4),
            node(1, 4, Node.BOSS),
        )
        val full = fork + basicArea(2) + bossArea(3) + basicArea(4) + bossArea(5)
        val relaxed = policy.copy(perfectStart = false, thirdBlockChoice = LabyrinthThirdBlockChoice.EITHER, targetScore = 0L)
        val route = found(LabyrinthOpeningRouteMatcher().search(7, full, difficulty = 5, policy = relaxed, guildId = 1, enhanceNodeIds = setOf(11, 21)))
        assertTrue("Expected EVENT->SHOP branch, got ${route.blockIds}", 112L in route.blockIds && 113L in route.blockIds)
    }

    @Test
    fun `six EX opening with three rare arena wins uses the selected gate`() {
        val map = (1..5).flatMap { area ->
            val types = listOf(Node.START) + List(if (area == 4) 2 else 1) { Node.EX_BATTLE } +
                List(4) { if (area == 1 && it < 3) Node.EVENT else Node.LINK } + listOfNotNull(Node.BOSS.takeIf { area == 3 || area == 5 })
            types.mapIndexed { i, type ->
                val next = if (i < types.lastIndex) intArrayOf(i + 2) else intArrayOf()
                node(area, i + 1, type, *next, questId = if (type != Node.BOSS) null else if (area == 3) 770330401 else 770530301)
            }
        }
        val settings = LabyrinthRerollSettings(routeEvaluationMode = LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP,
            thirdBlockChoice = LabyrinthThirdBlockChoice.EITHER, perfectStart = false, difficulty = 5, targetScore = 46_000)
        fun match(strict: Boolean) = LabyrinthOpeningRouteMatcher().search(7, map, 5,
            settings.copy(strictProbabilityScreening = strict).toConfig(1).routePolicy, guildId = 1, enhanceNodeIds = emptySet())
        // Each event must draw the arena and win EX to equal the three replaced LINK rewards.
        val accepted = match(false)
        assertTrue(accepted.toString(), accepted is RouteSearchResult.Found)
        assertEquals(6, found(accepted).nodes.count { it.blockType == Node.EX_BATTLE })
        val strict = match(true) as RouteSearchResult.Rejected
        assertFalse(strict.fatal)
        assertTrue(strict.message, strict.message.contains("概率"))
    }

    @Test
    fun `both opening modes accept the 36 node map with eight unknown events and six EX`() {
        val eventBlocks = setOf(103L, 202L, 204L, 303L, 402L, 404L, 503L, 505L)
        val map = LabyrinthRoutePolicy.AREA_REQUIREMENTS.flatMap { (area, columns) ->
            columns.map { (col, type) ->
                val id = area * 100L + col
                val next = if (col < columns.size) intArrayOf(col + 1) else intArrayOf()
                node(area, col, if (id in eventBlocks) Node.EVENT else type, *next,
                    questId = if (type != Node.BOSS) null else if (area == 3) 770330401 else 770530301)
            }
        }
        assertEquals(36, map.size)
        assertEquals(8, map.count { it.blockType == Node.EVENT })
        val enhancements = setOf(11, 21, 31, 41)
        val strictBound = evaluateOpeningScoreTarget(map.toPlanningRouteGraph(), 5, 52_000, guildId = 3,
            enhanceNodeIds = enhancements, maxStates = 0)
        assertEquals(56_400L, strictBound.hardUpperBound)
        assertEquals(map.map { it.blockId }, strictBound.bestRoute.map { it.blockId })
        val practicalBound = evaluateOpeningScoreTarget(map.toPlanningRouteGraph(), 5, 52_000, guildId = 3,
            enhanceNodeIds = enhancements, config = ScoreTargetGateConfig(ceilingQuantile = 0.90, fallbackCeilingRemainingSec = 75.0), maxStates = 0)
        assertEquals(53_000L, practicalBound.hardUpperBound)
        for (mode in listOf(LabyrinthRouteEvaluationMode.VALUE_ROUTE, LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP)) {
            val result = LabyrinthOpeningRouteMatcher().search(7, map, 5,
                policy.copy(evaluationMode = mode, targetScore = 52_000, perfectStart = false),
                guildId = 3, enhanceNodeIds = enhancements)
            assertTrue("$mode $result", result is RouteSearchResult.Found)
            val route = found(result)
            assertEquals(map.map { it.blockId }, route.nodes.map { it.blockId })
            assertEquals(6, route.nodes.count { it.blockType == Node.EX_BATTLE })
        }
    }

    @Test
    fun `six EX must share one legal clear including the explicit cross-floor connector`() {
        fun tile(area: Int, col: Int, id: Long, type: Int, vararg next: Long, quest: Int? = null) =
            LabyrinthMapNode(area, col, 1, id, type, quest, next.toList(), false)
        val map = listOf(
            tile(1, 1, 101, Node.START, 102, 112),
            tile(1, 2, 102, Node.EX_BATTLE, 104), tile(1, 2, 112, Node.EX_BATTLE, 113),
            tile(1, 3, 113, Node.EVENT, 114), tile(1, 4, 114, Node.LINK, 115),
            tile(1, 5, 115, Node.RELIC, 116), tile(1, 6, 116, Node.LINK, 117),
            tile(1, 7, 117, Node.RELIC, 118), tile(1, 8, 118, Node.LINK, 119), tile(1, 9, 119, Node.START, 211),
            tile(1, 9, 104, Node.START, 201, 211),
            tile(2, 1, 201, Node.EX_BATTLE, 202), tile(2, 1, 211, Node.EVENT, 212),
            tile(2, 2, 202, Node.EX_BATTLE, 301), tile(2, 2, 212, Node.EX_BATTLE, 301),
            tile(3, 1, 301, Node.EX_BATTLE, 303), tile(3, 3, 303, Node.EVENT, 304),
            tile(3, 4, 304, Node.BOSS, 401, quest = 770330401),
            tile(4, 1, 401, Node.EX_BATTLE, 501),
            tile(5, 1, 501, Node.EX_BATTLE, 503), tile(5, 3, 503, Node.EVENT, 504),
            tile(5, 4, 504, Node.BOSS, quest = 770530301),
        ).map { if (it.blockId == 104L) it.copy(nextBlockIds = listOf(201)) else it }
        val unrestricted = com.landosol.toolbox.labyrinth.kernel.planning.evaluateOfficialScoreRoute(
            map.toPlanningRouteGraph(), 5, guildId = 1, enhanceNodeIds = emptySet()).dp
        assertEquals(5, unrestricted.bestRoute.count { it.blockType == Node.EX_BATTLE })
        val constraints = policy.copy(requiredBlockTypes = setOf(Node.EVENT), thirdBlockChoice = LabyrinthThirdBlockChoice.EVENT)
        for (target in listOf(0L, 1000L)) {
            val p = constraints.copy(targetScore = target)
            val route = found(search(map, p))
            assertEquals(6, route.nodes.count { it.blockType == Node.EX_BATTLE })
            assertTrue(201L in route.blockIds && 211L !in route.blockIds)
            val split = map.map { if (it.blockId == 104L) it.copy(nextBlockIds = listOf(211)) else it }
            val lowerDifficulty = LabyrinthOpeningRouteMatcher().search(7, split, difficulty = 4, policy = p)
            assertTrue("Difficulty 4 accepts this five-EX clear: $lowerDifficulty", lowerDifficulty is RouteSearchResult.Found)
            val rejected = search(split, p) as RouteSearchResult.Rejected
            assertFalse(rejected.fatal)
            assertTrue(rejected.message, rejected.message.contains("5"))
            val blocked = search(map.map { if (it.blockId == 104L) it.copy(nextBlockIds = listOf(201,211)) else it },
                p.copy(forbiddenBlockIds = setOf(201))) as RouteSearchResult.Rejected
            assertFalse(blocked.fatal)
            assertTrue(blocked.message.contains("5"))
            val noClear = search(map, p.copy(forbiddenBlockIds = setOf(504))) as RouteSearchResult.Rejected
            assertFalse(noClear.fatal)
            assertTrue(noClear.message, noClear.message.contains("0"))
        }
    }

    @Test
    fun `strict official score route search preserves opening on state budget overflow`() {
        val map = fiveAreaMap()
        val result = LabyrinthOpeningRouteMatcher().search(
            enterId = 7L,
            nodes = map,
            difficulty = 5,
            policy = policy.copy(targetScore = 1L, strictProbabilityScreening = true),
            guildId = 3,
            maxOfficialStates = 2,
        )
        assertTrue(result is RouteSearchResult.Rejected)
        val rejected = result as RouteSearchResult.Rejected
        assertTrue(rejected.fatal)
        assertTrue(rejected.message, rejected.message.contains("上限"))
    }

    @Test
    fun `official score route search aborts immediately when cancellation signal triggers`() {
        val map = fiveAreaMap()
        var cancelled = false
        var calls = 0
        val error = kotlin.runCatching {
            LabyrinthOpeningRouteMatcher().search(
                enterId = 7L,
                nodes = map,
                difficulty = 5,
                policy = policy.copy(targetScore = 1L),
                guildId = 3,
                checkCancelled = {
                    calls++
                    if (calls >= 2) {
                        cancelled = true
                        throw kotlinx.coroutines.CancellationException("用户停止任务")
                    }
                },
            )
        }.exceptionOrNull()
        assertTrue(cancelled)
        assertTrue(error is kotlinx.coroutines.CancellationException)
    }

    @Test
    fun `resumed route search and preview maximize clear-conditioned expectedScore regardless of targetScore`() {
        val map = scoreFork() + basicArea(2) + bossArea(3) + basicArea(4) + bossArea(5)
        val highTarget = policy.copy(perfectStart = false, area3BossIds = emptySet(), area5BossIds = emptySet(),
            targetScore = 99_999L, strictProbabilityScreening = true)
        val resumed = found(LabyrinthOpeningRouteMatcher().search(7, map, difficulty = 5, policy = highTarget, currentBlockId = 101L))
        // Must pick higher-expected EX branch (112 -> 113) even when targetScore is unreachable.
        assertTrue("Expected EX branch 112 in resumed route ${resumed.blockIds}", 112L in resumed.blockIds)

        val snapshot = LabyrinthRouteJson(
            enterId = 7, guildId = 1, difficulty = 5, attempt = 1, rerollUntilFound = true, perfectStart = false,
            thirdBlockChoice = policy.thirdBlockChoice.name, area3BossIds = emptyList(), area5BossIds = emptyList(),
            nodes = scoreFork().filter { it.row == 1 }.map(::snapshotNode),
            allNodes = scoreFork().map(::snapshotNode),
            routeEvaluationMode = policy.evaluationMode.name,
            targetScore = 99_999L,
        )
        val preview = LabyrinthRoutePreviewBuilder.build(snapshot)
        val previewZeroTarget = LabyrinthRoutePreviewBuilder.build(snapshot.copy(targetScore = 0L))
        assertEquals(requireNotNull(previewZeroTarget.expectedScore), requireNotNull(preview.expectedScore), 1e-9)
        assertTrue(preview.hardUpperBound == previewZeroTarget.hardUpperBound)
    }

    private fun search(nodes: List<LabyrinthMapNode>, policy: LabyrinthRoutePolicy = this.policy): RouteSearchResult =
        LabyrinthOpeningRouteMatcher().search(7, nodes, policy = policy)

    private fun found(result: RouteSearchResult) = (result as RouteSearchResult.Found).route

    private fun fiveAreaMap() = basicArea(1) + basicArea(2) + bossArea(3) + basicArea(4) + bossArea(5)

    private fun basicArea(area: Int) = listOf(
        node(area, 1, Node.START, 2),
        node(area, 2, Node.NORMAL_BATTLE),
    )

    private fun bossArea(area: Int) = listOf(
        node(area, 1, Node.START, 2),
        node(area, 2, Node.NORMAL_BATTLE, 3, 13, 23),
        node(area, 3, Node.RELIC, 4, 14),
        node(area, 13, Node.EVENT, 4, 14),
        node(area, 23, Node.EX_BATTLE, 4, 14),
        node(area, 4, Node.NORMAL_BATTLE, 5),
        node(area, 14, Node.EX_BATTLE, 15),
        node(area, 5, Node.BOSS, questId = if (area == 3) 770330401 else 770530301),
        node(area, 15, Node.BOSS, questId = if (area == 3) 770330501 else 770530101),
    )

    private fun scoreFork() = listOf(
        node(1, 1, Node.START, 2, 12),
        node(1, 2, Node.NORMAL_BATTLE, 3),
        node(1, 3, Node.RELIC, 4),
        node(1, 12, Node.EX_BATTLE, 13),
        node(1, 13, Node.EVENT, 4),
        node(1, 4, Node.LINK, 5),
        node(1, 5, Node.SHOP, 6),
        node(1, 6, Node.BOSS),
    )

    private fun node(area: Int, id: Int, type: Int, vararg next: Int, questId: Int? = null) = LabyrinthMapNode(
        area = area,
        column = id % 10,
        row = id / 10 + 1,
        blockId = area * 100L + id,
        blockType = type,
        questId = questId,
        nextBlockIds = next.map { area * 100L + it },
        isAreaLastPoint = next.isEmpty(),
    )

    private fun snapshotNode(node: LabyrinthMapNode) = LabyrinthNodeJson(
        area = node.area,
        column = node.column,
        row = node.row,
        blockId = node.blockId,
        blockType = node.blockType,
        questId = node.questId,
        nextBlockIds = node.nextBlockIds,
        isAreaLastPoint = node.isAreaLastPoint,
    )
}

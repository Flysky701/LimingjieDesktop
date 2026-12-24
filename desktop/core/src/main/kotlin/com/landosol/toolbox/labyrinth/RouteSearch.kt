package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.labyrinth.kernel.planning.ShopPlanningPolicy
import com.landosol.toolbox.labyrinth.kernel.planning.DEFAULT_MAX_DP_STATES
import com.landosol.toolbox.labyrinth.kernel.planning.OfficialRouteSolverBudgetExceededException
import com.landosol.toolbox.labyrinth.kernel.planning.RouteDpResult
import com.landosol.toolbox.labyrinth.kernel.planning.withOpeningRequirements
import com.landosol.toolbox.labyrinth.kernel.planning.RouteGraph
import com.landosol.toolbox.labyrinth.kernel.planning.ScoreTargetGateConfig
import com.landosol.toolbox.labyrinth.kernel.planning.ScoreSettings
import com.landosol.toolbox.labyrinth.kernel.planning.evaluateOfficialScoreRoute
import com.landosol.toolbox.labyrinth.kernel.planning.evaluateOpeningScoreTarget
import com.landosol.toolbox.labyrinth.kernel.planning.solveRouteDp
import com.landosol.toolbox.labyrinth.kernel.planning.toPlanningRouteGraph
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import com.landosol.toolbox.protocol.labyrinth.LabyrinthRoute

data class RouteConstraints(
    val maxNodes: Int = 100,
    val isGoal: (LabyrinthMapNode) -> Boolean,
    val acceptRoute: (List<LabyrinthMapNode>) -> Boolean = { true },
    /** Optional explicit start filter; the original labyrinth matcher starts from column 1. */
    val startPredicate: ((LabyrinthMapNode) -> Boolean)? = null,
)

/**
 * 可解释的路线筛选条件。它只负责“接受/拒绝”路线，不改变服务端地图拓扑，
 * 便于以后把真实策略数据替换进来而不改搜索器。
 */
data class LabyrinthRoutePolicy(
    // 通用条件保留用于后续路线扩展；当前页面使用下面的原版开局条件。
    val requiredBlockIds: Set<Long> = emptySet(),
    val forbiddenBlockIds: Set<Long> = emptySet(),
    val requiredBlockTypes: Set<Int> = emptySet(),
    val forbiddenBlockTypes: Set<Int> = emptySet(),
    val requiredAreas: Set<Int> = emptySet(),
    val perfectStart: Boolean = false,
    val evaluationMode: LabyrinthRouteEvaluationMode = LabyrinthRouteEvaluationMode.LEGACY_TEMPLATE,
    val valueAllowance: Int = 0,
    val thirdBlockChoice: LabyrinthThirdBlockChoice = LabyrinthThirdBlockChoice.EITHER,
    val area3BossIds: Set<Int> = LabyrinthRerollOptions.defaultArea3BossIds,
    val area5BossIds: Set<Int> = LabyrinthRerollOptions.defaultArea5BossIds,
    val customNodePlan: LabyrinthCustomNodePlan = LabyrinthCustomNodePlan(),
    val targetScore: Long = 0L,
    val shopPolicy: ShopPlanningPolicy = ShopPlanningPolicy(),
    val strictProbabilityScreening: Boolean = false,
) {
    fun targetAreas(difficulty: Int): List<Int> = if (difficulty == 1) listOf(1, 2, 3) else AREA_REQUIREMENTS.keys.toList()

    fun accepts(area: Int, route: List<LabyrinthMapNode>): Boolean {
        if (route.isEmpty()) return false
        if (!acceptsGeneric(route)) return false
        if (evaluationMode == LabyrinthRouteEvaluationMode.CUSTOM_NODES) {
            if (customNodePlan.validationError() != null || !customNodePlan.accepts(area, route)) return false
        } else if (evaluationMode == LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP) {
            return acceptsOfficialThirdBlock(area, route.firstOrNull { it.column == 3 }?.blockType) &&
                bossMatches(area, route.last())
        } else if (perfectStart) {
            val requiredColumns = AREA_REQUIREMENTS[area]?.keys ?: return false
            if (route.mapTo(mutableSetOf(), LabyrinthMapNode::column) != requiredColumns) return false
            if (route.any { node -> node.blockType !in expectedTypes(area, node.column) }) return false
        }
        return bossMatches(area, route)
    }

    /** Compatibility overload for callers that only use generic route conditions. */
    fun accepts(route: List<LabyrinthMapNode>): Boolean = route.isNotEmpty() && acceptsGeneric(route)

    internal fun acceptsGeneric(route: List<LabyrinthMapNode>): Boolean {
        val blockIds = route.mapTo(mutableSetOf(), LabyrinthMapNode::blockId)
        val blockTypes = route.mapTo(mutableSetOf(), LabyrinthMapNode::blockType)
        val areas = route.mapTo(mutableSetOf(), LabyrinthMapNode::area)
        return requiredBlockIds.all(blockIds::contains) &&
            forbiddenBlockIds.none(blockIds::contains) &&
            requiredBlockTypes.all(blockTypes::contains) &&
            forbiddenBlockTypes.none(blockTypes::contains) &&
            requiredAreas.all(areas::contains)
    }

    fun lastColumn(area: Int): Int? = AREA_REQUIREMENTS[area]?.keys?.maxOrNull()

    internal fun enforcesOfficialThirdBlock(area: Int): Boolean =
        (area == 3 || area == 5) && (thirdBlockChoice != LabyrinthThirdBlockChoice.EITHER || perfectStart)

    internal fun acceptsOfficialThirdBlock(area: Int, blockType: Int?): Boolean =
        !enforcesOfficialThirdBlock(area) || blockType in expectedTypes(area, 3)

    internal fun bossMatches(area: Int, route: List<LabyrinthMapNode>): Boolean =
        bossMatches(area, route.lastOrNull { it.blockType == BOSS_BLOCK_TYPE })

    internal fun bossMatches(area: Int, boss: LabyrinthMapNode?): Boolean {
        val selectedBosses = when (area) {
            3 -> area3BossIds
            5 -> area5BossIds
            else -> return true
        }
        if (selectedBosses.isEmpty()) return true
        return boss?.blockType == BOSS_BLOCK_TYPE &&
            LabyrinthBossCatalog.unitIdForQuest(area, boss.questId) in selectedBosses
    }

    private fun expectedTypes(area: Int, column: Int): Set<Int> {
        if (area in setOf(3, 5) && column == 3) {
            return when (thirdBlockChoice) {
                LabyrinthThirdBlockChoice.RELIC -> setOf(RELIC_BLOCK_TYPE)
                LabyrinthThirdBlockChoice.EVENT -> setOf(EVENT_BLOCK_TYPE)
                LabyrinthThirdBlockChoice.EITHER -> setOf(RELIC_BLOCK_TYPE, EVENT_BLOCK_TYPE)
            }
        }
        return setOfNotNull(AREA_REQUIREMENTS[area]?.get(column))
    }

    companion object {
        const val EVENT_BLOCK_TYPE = 5
        const val RELIC_BLOCK_TYPE = 6
        const val BOSS_BLOCK_TYPE = 8

        val AREA_REQUIREMENTS: Map<Int, Map<Int, Int>> = linkedMapOf(
            1 to mapOf(1 to 1, 2 to 2, 3 to 4, 4 to 2, 5 to 4, 6 to 6),
            2 to mapOf(1 to 1, 2 to 4, 3 to 2, 4 to 6, 5 to 3, 6 to 4, 7 to 6),
            3 to mapOf(1 to 1, 2 to 2, 3 to 6, 4 to 4, 5 to 3, 6 to 7, 7 to 8),
            4 to mapOf(1 to 1, 2 to 4, 3 to 3, 4 to 5, 5 to 3, 6 to 2, 7 to 4, 8 to 7),
            5 to mapOf(1 to 1, 2 to 2, 3 to 6, 4 to 3, 5 to 6, 6 to 3, 7 to 7, 8 to 8),
        )
    }
}

internal data class LabyrinthValueRouteResult(
    val route: List<LabyrinthMapNode>,
    val score: Int,
    val upperBound: Int,
) {
    val shortfall: Int get() = upperBound - score
}

/**
 * Value-route v2: derive the useful-node upper bound from the map itself, then find the
 * highest-value path through the real nextBlockIds DAG.  This deliberately does not bind
 * EX/character/relic/shop to fixed columns, so harmless generator layout shifts do not make
 * an otherwise good opening look invalid.
 */
internal class LabyrinthValueRouteEvaluator(
    private val policy: LabyrinthRoutePolicy,
) {
    fun best(
        area: Int,
        nodes: List<LabyrinthMapNode>,
        requiredBlockId: Long? = null,
    ): LabyrinthValueRouteResult? {
        if (nodes.isEmpty()) return null
        val byId = nodes.associateBy(LabyrinthMapNode::blockId)
        if (byId.size != nodes.size) return null
        val byColumn = nodes.groupBy(LabyrinthMapNode::column)
        val lastColumn = nodes.maxOfOrNull(LabyrinthMapNode::column) ?: return null
        if ((1..lastColumn).any { it !in byColumn }) return null
        if (requiredBlockId != null && requiredBlockId !in byId) return null

        val valuable = valuableTypesByColumn(area, nodes)
        val upperBound = valuable.values.count { it.isNotEmpty() }
        val memo = mutableMapOf<Pair<Long, Boolean>, ScoredPath?>()
        val inProgress = mutableSetOf<Pair<Long, Boolean>>()

        fun walk(node: LabyrinthMapNode, seenRequiredBefore: Boolean): ScoredPath? {
            val seenRequired = seenRequiredBefore || node.blockId == requiredBlockId
            val key = node.blockId to seenRequired
            if (key in memo) return memo[key]
            if (!inProgress.add(key)) return null

            val gain = if (node.blockType in valuable[node.column].orEmpty()) 1 else 0
            val preference = tieBreakPreference(area, node)
            var best: ScoredPath? = null
            if (node.column == lastColumn) {
                val candidateRoute = listOf(node)
                if ((requiredBlockId == null || seenRequired) &&
                    policy.bossMatches(area, candidateRoute)
                ) {
                    best = ScoredPath(gain, preference, candidateRoute)
                }
            } else {
                val children = node.nextBlockIds.asSequence()
                    .mapNotNull(byId::get)
                    .filter { it.area == area && it.column > node.column }
                    .sortedWith(compareBy(LabyrinthMapNode::column, LabyrinthMapNode::row, LabyrinthMapNode::blockId))
                    .toList()
                for (child in children) {
                    val suffix = walk(child, seenRequired) ?: continue
                    val candidateRoute = listOf(node) + suffix.route
                    val candidate = ScoredPath(
                        score = gain + suffix.score,
                        preference = preference + suffix.preference,
                        route = candidateRoute,
                    )
                    if (best == null || candidate.betterThan(best!!)) best = candidate
                }
            }
            inProgress.remove(key)
            memo[key] = best
            return best
        }

        var best: ScoredPath? = null
        for (start in byColumn[1].orEmpty().sortedWith(compareBy(LabyrinthMapNode::row, LabyrinthMapNode::blockId))) {
            val candidate = walk(start, false) ?: continue
            if (!policy.acceptsGeneric(candidate.route) || !policy.bossMatches(area, candidate.route)) continue
            if (best == null || candidate.betterThan(best!!)) best = candidate
        }
        val winner = best ?: return null
        return LabyrinthValueRouteResult(winner.route, winner.score, upperBound)
    }

    private fun valuableTypesByColumn(
        area: Int,
        nodes: List<LabyrinthMapNode>,
    ): Map<Int, Set<Int>> = nodes.groupBy(LabyrinthMapNode::column).mapValues { (_, columnNodes) ->
        val present = columnNodes.mapTo(linkedSetOf(), LabyrinthMapNode::blockType)
        val valuable = present.filterTo(linkedSetOf()) { it in BASE_VALUABLE_TYPES }

        // Match the v2 defaults from the open implementation: when these valuable types
        // compete in the same column, character beats relic and relic beats shop.
        if (CHARACTER_BLOCK_TYPE in present && RELIC_BLOCK_TYPE in present) {
            valuable.remove(RELIC_BLOCK_TYPE)
            valuable.add(CHARACTER_BLOCK_TYPE)
        }
        if (RELIC_BLOCK_TYPE in present && SHOP_BLOCK_TYPE in present) {
            valuable.remove(SHOP_BLOCK_TYPE)
            valuable.add(RELIC_BLOCK_TYPE)
        }

        // Existing UI already exposes the area 3/5 relic-vs-event preference. Under EITHER
        // both count toward the upper bound, so accepting either never makes reroll harder.
        if (area in setOf(3, 5) && RELIC_BLOCK_TYPE in present && EVENT_BLOCK_TYPE in present) {
            when (policy.thirdBlockChoice) {
                LabyrinthThirdBlockChoice.RELIC -> {
                    valuable.remove(EVENT_BLOCK_TYPE)
                    valuable.add(RELIC_BLOCK_TYPE)
                }
                LabyrinthThirdBlockChoice.EVENT -> {
                    valuable.remove(RELIC_BLOCK_TYPE)
                    valuable.add(EVENT_BLOCK_TYPE)
                }
                LabyrinthThirdBlockChoice.EITHER -> {
                    valuable.add(RELIC_BLOCK_TYPE)
                    valuable.add(EVENT_BLOCK_TYPE)
                }
            }
        }
        valuable
    }

    private fun tieBreakPreference(area: Int, node: LabyrinthMapNode): Int = when {
        area in setOf(3, 5) && policy.thirdBlockChoice == LabyrinthThirdBlockChoice.EITHER &&
            node.blockType == RELIC_BLOCK_TYPE -> 1
        else -> 0
    }

    private data class ScoredPath(
        val score: Int,
        val preference: Int,
        val route: List<LabyrinthMapNode>,
    ) {
        fun betterThan(other: ScoredPath): Boolean =
            score > other.score || (score == other.score && preference > other.preference)
    }

    companion object {
        private const val EX_BLOCK_TYPE = 3
        private const val CHARACTER_BLOCK_TYPE = 4
        private const val EVENT_BLOCK_TYPE = 5
        private const val RELIC_BLOCK_TYPE = 6
        private const val SHOP_BLOCK_TYPE = 7
        private val BASE_VALUABLE_TYPES = setOf(
            EX_BLOCK_TYPE,
            CHARACTER_BLOCK_TYPE,
            RELIC_BLOCK_TYPE,
            SHOP_BLOCK_TYPE,
        )
    }
}

/**
 * Uses the kernel's default outcomes for opening maps: battles are assumed won, LINK and RELIC
 * grant their modeled rewards, and EVENT and SHOP grant the block points. The kernel also credits
 * area clears and applies the difficulty multiplier with a single final score floor.
 */
fun scoreRouteOfficialDp(
    nodes: List<LabyrinthMapNode>,
    difficulty: Int = LabyrinthRerollOptions.DEFAULT_DIFFICULTY,
    settings: ScoreSettings = ScoreSettings.currentOfficial(),
): RouteDpResult = solveRouteDp(nodes.toPlanningRouteGraph(), settings, difficulty)

class LabyrinthOpeningRouteMatcher(
    private val searcher: LabyrinthRouteSearcher = LabyrinthRouteSearcher(),
) {
    fun search(
        enterId: Long,
        nodes: List<LabyrinthMapNode>,
        difficulty: Int = LabyrinthRerollOptions.DEFAULT_DIFFICULTY,
        policy: LabyrinthRoutePolicy,
        currentBlockId: Long? = null,
        guildId: Int = 0,
        enhanceNodeIds: Set<Int>? = null,
        checkCancelled: (() -> Unit)? = null,
        maxOfficialStates: Int = DEFAULT_MAX_DP_STATES,
    ): RouteSearchResult {
        val initial = when (policy.evaluationMode) {
            LabyrinthRouteEvaluationMode.CUSTOM_NODES ->
                LabyrinthCustomNodeRouteEvaluator(policy).search(enterId, nodes, difficulty, currentBlockId)
            LabyrinthRouteEvaluationMode.VALUE_ROUTE ->
                searchValueRoute(enterId, nodes, difficulty, policy, currentBlockId)
            LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP ->
                return searchOfficialScoreRoute(
                    enterId, nodes, difficulty, policy, currentBlockId, guildId, enhanceNodeIds,
                    checkCancelled, maxOfficialStates,
                )
            LabyrinthRouteEvaluationMode.LEGACY_TEMPLATE ->
                searchLegacyTemplate(enterId, nodes, difficulty, policy, currentBlockId)
        }
        if (initial !is RouteSearchResult.Found || policy.targetScore <= 0L || currentBlockId != null) {
            return initial
        }
        val settings = ScoreSettings.currentOfficial()
        if (difficulty !in settings.scoreRates) return initial
        val evaluation = try {
            evaluateOpeningScoreTarget(
                graph = linearScoreTargetGraph(initial.route.nodes),
                difficulty = difficulty,
                targetScore = policy.targetScore,
                settings = settings,
                guildId = guildId,
                enhanceNodeIds = enhanceNodeIds,
                config = ScoreTargetGateConfig(shopPolicy = policy.shopPolicy, strictProbabilityScreening = policy.strictProbabilityScreening),
                maxStates = maxOfficialStates,
                checkCancelled = checkCancelled,
            )
        } catch (error: OfficialRouteSolverBudgetExceededException) {
            return RouteSearchResult.Rejected("${error.message}，保留当前开局", fatal = true)
        }
        return if (evaluation.shouldRetire) {
            RouteSearchResult.Rejected(evaluation.gate.reason, fatal = false)
        } else {
            initial
        }
    }

    private fun linearScoreTargetGraph(nodes: List<LabyrinthMapNode>): RouteGraph {
        val linear = nodes.mapIndexed { index, node ->
            val next = nodes.getOrNull(index + 1)
            node.copy(
                nextBlockIds = listOfNotNull(next?.blockId),
                isAreaLastPoint = next?.area != node.area,
            )
        }
        return linear.toPlanningRouteGraph()
    }

    private fun searchOfficialScoreRoute(
        enterId: Long,
        nodes: List<LabyrinthMapNode>,
        difficulty: Int,
        policy: LabyrinthRoutePolicy,
        currentBlockId: Long?,
        guildId: Int,
        enhanceNodeIds: Set<Int>?,
        checkCancelled: (() -> Unit)? = null,
        maxOfficialStates: Int = DEFAULT_MAX_DP_STATES,
    ): RouteSearchResult {
        val settings = ScoreSettings.currentOfficial()
        if (difficulty !in settings.scoreRates) return RouteSearchResult.NoRoute
        val byId = nodes.associateBy(LabyrinthMapNode::blockId)
        if (byId.size != nodes.size) return RouteSearchResult.NoRoute
        val current = currentBlockId?.let { byId[it] ?: return RouteSearchResult.NoRoute }
        val areas = policy.targetAreas(difficulty).filter { current == null || it >= current.area }
        if (areas.isEmpty() || !areas.containsAll(policy.requiredAreas)) return RouteSearchResult.NoRoute
        // The production layout has the five official floor lengths. Small partial fixtures can
        // exercise the same screen when they explicitly supply six candidate map EX encounters.
        val screenSix = difficulty == 5 && current == null && areas == (1..5).toList() &&
            (nodes.count { it.blockType == LabyrinthNodeTypes.EX_BATTLE } >= 6 || areas.all { area ->
                nodes.any { it.area == area && it.column >= requireNotNull(policy.lastColumn(area)) }
            })
        val graph = officialRouteGraph(nodes.filter { it.area in areas }, areas, policy, current)
            ?: return if (screenSix) RouteSearchResult.Rejected("没有满足约束的通关路线，可随通关达成的地图 EX 为 0 个")
                else RouteSearchResult.NoRoute
        val enforceTarget = policy.targetScore > 0L && currentBlockId == null
        val result = try {
            scoreWithRequiredBlockTypes(
                graph, settings, difficulty, policy.requiredBlockTypes,
                policy.targetScore, guildId, enhanceNodeIds,
                if (screenSix) 6 else 0, policy, checkCancelled, maxOfficialStates, enforceTarget,
            ) ?: return RouteSearchResult.NoRoute
        } catch (error: OfficialRouteSolverBudgetExceededException) {
            return RouteSearchResult.Rejected(
                "${error.message}，已保留当前开局待人工确认",
                fatal = true,
            )
        }
        result.rejectedReason?.let { return RouteSearchResult.Rejected(it) }
        val best = result.route
        return RouteSearchResult.Found(LabyrinthRoute(enterId, best.map { byId.getValue(it.blockId) }))
    }

    private fun officialRouteGraph(
        nodes: List<LabyrinthMapNode>,
        areas: List<Int>,
        policy: LabyrinthRoutePolicy,
        current: LabyrinthMapNode?,
    ): RouteGraph? {
        val playable = nodes.filter {
            it.blockType != LabyrinthNodeTypes.CLEAR && it.blockType != LabyrinthNodeTypes.UNKNOWN
        }
        val floors = playable.groupBy(LabyrinthMapNode::area)
        if (floors.keys != areas.toSet()) return null
        val lastColumns = floors.mapValues { (_, floor) -> floor.maxOf(LabyrinthMapNode::column) }
        if (lastColumns.any { (area, column) -> area in setOf(3, 5) && column < 3 }) return null

        val ids = playable.mapTo(mutableSetOf(), LabyrinthMapNode::blockId)
        val requiredIds = policy.requiredBlockIds + listOfNotNull(current?.blockId)
        if (!ids.containsAll(requiredIds)) return null
        val requiredByColumn = playable.filter { it.blockId in requiredIds }.groupBy { it.area to it.column }
        if (requiredByColumn.values.any { it.size > 1 }) return null
        val requiredColumns = floors.mapValues { (area, _) ->
            requiredByColumn.keys.filter { it.first == area }.map { it.second } +
                listOfNotNull(3.takeIf { policy.enforcesOfficialThirdBlock(area) })
        }
        val graph = try {
            playable.map { node ->
                node.copy(nextBlockIds = node.nextBlockIds.filter(ids::contains))
            }.toPlanningRouteGraph()
        } catch (_: IllegalArgumentException) {
            return null
        }

        // Work backwards from valid ends so pruning cannot turn a dead branch into a floor end.
        val children = mutableMapOf<Long, List<Long>>()
        val ends = mutableSetOf<Long>()
        for (id in graph.order.asReversed()) {
            val node = graph.nodes.getValue(id)
            val area = node.area
            val column = node.column
            val lastColumn = lastColumns.getValue(area)
            val atEnd = column == lastColumn
            val required = requiredByColumn[area to column]?.single()
            if ((required != null && required.blockId != id) ||
                id in policy.forbiddenBlockIds || node.blockType in policy.forbiddenBlockTypes ||
                (column == 3 && !policy.acceptsOfficialThirdBlock(area, node.blockType)) ||
                (atEnd && !policy.bossMatches(area, node))
            ) continue

            val nextRequiredColumn = requiredColumns.getValue(area).filter { it > column }.minOrNull() ?: lastColumn
            val successors = graph.children.getValue(id).filter { childId ->
                val child = graph.nodes.getValue(childId)
                childId in children && if (atEnd) {
                    child.area == area + 1 && child.column == 1
                } else {
                    child.area == area && child.column in (column + 1)..nextRequiredColumn
                }
            }
            val clears = atEnd && area == areas.last() && id in graph.clearEnds
            if (!clears && successors.isEmpty()) continue
            children[id] = successors
            if (atEnd) ends += id
        }
        val starts = graph.starts.filter { it in children && graph.nodes.getValue(it).column == 1 }
        if (starts.isEmpty()) return null
        return RouteGraph(
            graph.nodes.filterKeys(children::containsKey),
            children,
            starts,
            graph.order.filter(children::containsKey),
            ends,
            graph.clearEnds.intersect(ends),
        )
    }

    private data class RequiredBlockScoreResult(
        val route: List<LabyrinthMapNode>,
        val rejectedReason: String? = null,
    )

    private fun scoreWithRequiredBlockTypes(
        graph: RouteGraph,
        settings: ScoreSettings,
        difficulty: Int,
        requiredTypes: Set<Int>,
        targetScore: Long = 0L,
        guildId: Int = 0,
        enhanceNodeIds: Set<Int>? = null,
        requiredEx: Int,
        policy: LabyrinthRoutePolicy,
        checkCancelled: (() -> Unit)? = null,
        maxOfficialStates: Int = DEFAULT_MAX_DP_STATES,
        enforceTarget: Boolean = targetScore > 0L,
    ): RequiredBlockScoreResult? {
        val eligible = graph.withOpeningRequirements(requiredTypes, requiredEx)
        val expanded = eligible.graph ?: return when {
            eligible.attainable >= 0 -> RequiredBlockScoreResult(emptyList(),
                "符合路线条件的单条通关路径最多经过 ${eligible.attainable} 个地图 EX，需要 ${requiredEx} 个")
            requiredEx > 0 -> RequiredBlockScoreResult(emptyList(), "没有满足约束的通关路线，可随通关达成的地图 EX 为 0 个")
            else -> null
        }
        if (enforceTarget) {
            val evaluation = evaluateOpeningScoreTarget(
                graph = expanded,
                difficulty = difficulty,
                targetScore = targetScore,
                settings = settings,
                guildId = guildId,
                enhanceNodeIds = enhanceNodeIds,
                config = ScoreTargetGateConfig(shopPolicy = policy.shopPolicy, strictProbabilityScreening = policy.strictProbabilityScreening),
                maxStates = maxOfficialStates,
                checkCancelled = checkCancelled,
            )
            return if (evaluation.shouldRetire) {
                RequiredBlockScoreResult(emptyList(), evaluation.gate.reason)
            } else {
                RequiredBlockScoreResult(evaluation.bestRoute)
            }
        }
        val route = try {
            evaluateOfficialScoreRoute(
                graph = expanded,
                difficulty = difficulty,
                settings = settings,
                guildId = guildId,
                enhanceNodeIds = enhanceNodeIds,
                config = ScoreTargetGateConfig(shopPolicy = policy.shopPolicy, strictProbabilityScreening = policy.strictProbabilityScreening),
                maxStates = maxOfficialStates,
                checkCancelled = checkCancelled,
                includeDistribution = false,
                targetScore = 0L,
            ).dp.bestRoute
        } catch (error: OfficialRouteSolverBudgetExceededException) {
            // Every retained edge leads to a clear satisfying the same boss, block and EX constraints.
            AppLogger.w("PathB", "无目标分的路线排序超预算，采用满足筛图条件的通关路线（公会 $guildId，难度 $difficulty，" +
                "需要 $requiredEx 个地图 EX，${error.resource} ${error.states}/${error.budget}）")
            generateSequence(expanded.starts.first()) { expanded.children.getValue(it).firstOrNull() }
                .map(expanded.nodes::getValue).toList()
        }
        return RequiredBlockScoreResult(route)
    }

    private fun searchLegacyTemplate(
        enterId: Long,
        nodes: List<LabyrinthMapNode>,
        difficulty: Int,
        policy: LabyrinthRoutePolicy,
        currentBlockId: Long?,
    ): RouteSearchResult {
        val currentNode = currentBlockId?.let { id ->
            nodes.firstOrNull { it.blockId == id } ?: return RouteSearchResult.NoRoute
        }
        val matchedNodes = mutableListOf<LabyrinthMapNode>()
        val targetAreas = policy.targetAreas(difficulty)
            .filter { area -> currentNode == null || area >= currentNode.area }
        if (targetAreas.isEmpty()) return RouteSearchResult.NoRoute
        for (area in targetAreas) {
            val areaNodes = nodes.filter { it.area == area }
            val lastColumn = policy.lastColumn(area) ?: return RouteSearchResult.NoRoute
            val requiredCurrentBlockId = currentNode?.takeIf { it.area == area }?.blockId
            if ((1..lastColumn).any { column -> areaNodes.none { it.column == column } }) {
                return RouteSearchResult.NoRoute
            }
            val result = searcher.search(
                enterId = enterId,
                nodes = areaNodes,
                constraints = RouteConstraints(
                    maxNodes = lastColumn,
                    isGoal = { it.column == lastColumn },
                    acceptRoute = { route ->
                        policy.accepts(area, route) &&
                            (requiredCurrentBlockId == null || route.any { it.blockId == requiredCurrentBlockId })
                    },
                    startPredicate = { it.column == 1 },
                ),
            )
            if (result !is RouteSearchResult.Found) return RouteSearchResult.NoRoute
            matchedNodes += result.route.nodes
        }
        return RouteSearchResult.Found(LabyrinthRoute(enterId, matchedNodes))
    }

    private fun searchValueRoute(
        enterId: Long,
        nodes: List<LabyrinthMapNode>,
        difficulty: Int,
        policy: LabyrinthRoutePolicy,
        currentBlockId: Long?,
    ): RouteSearchResult {
        if (policy.valueAllowance !in 0..LabyrinthRerollOptions.MAX_VALUE_ALLOWANCE) {
            return RouteSearchResult.NoRoute
        }
        val currentNode = currentBlockId?.let { id ->
            nodes.firstOrNull { it.blockId == id } ?: return RouteSearchResult.NoRoute
        }
        val evaluator = LabyrinthValueRouteEvaluator(policy)
        val matchedNodes = mutableListOf<LabyrinthMapNode>()
        val targetAreas = policy.targetAreas(difficulty)
            .filter { area -> currentNode == null || area >= currentNode.area }
        if (targetAreas.isEmpty()) return RouteSearchResult.NoRoute
        for (area in targetAreas) {
            val areaNodes = nodes.filter { it.area == area }
            val requiredCurrentBlockId = currentNode?.takeIf { it.area == area }?.blockId
            val best = evaluator.best(area, areaNodes, requiredCurrentBlockId) ?: return RouteSearchResult.NoRoute
            if (best.shortfall > policy.valueAllowance) return RouteSearchResult.NoRoute
            matchedNodes += best.route
        }
        return RouteSearchResult.Found(LabyrinthRoute(enterId, matchedNodes))
    }
}

sealed interface RouteSearchResult {
    data class Found(val route: LabyrinthRoute) : RouteSearchResult
    data object NoRoute : RouteSearchResult
    /** 新模式的具体拒绝原因；布局/配置异常必须保留现场而不是无限重刷。 */
    data class Rejected(val message: String, val fatal: Boolean = false) : RouteSearchResult
}

class LabyrinthRouteSearcher {
    fun search(
        enterId: Long,
        nodes: List<LabyrinthMapNode>,
        constraints: RouteConstraints,
    ): RouteSearchResult {
        require(constraints.maxNodes > 0) { "最大节点数必须大于 0" }
        val byId = nodes.associateBy(LabyrinthMapNode::blockId)
        if (byId.size != nodes.size) return RouteSearchResult.NoRoute
        val starts = constraints.startPredicate?.let(nodes::filter)
            ?: nodes.filter { node -> nodes.none { node.blockId in it.nextBlockIds } }
                .ifEmpty { nodes.filter { it.area == nodes.minOfOrNull(LabyrinthMapNode::area) } }
        for (start in starts.sortedWith(compareBy(LabyrinthMapNode::area, LabyrinthMapNode::column, LabyrinthMapNode::row))) {
            val result = depthFirst(start, byId, constraints, linkedSetOf(), emptyList())
            if (result != null) return RouteSearchResult.Found(LabyrinthRoute(enterId, result))
        }
        return RouteSearchResult.NoRoute
    }

    private fun depthFirst(
        current: LabyrinthMapNode,
        byId: Map<Long, LabyrinthMapNode>,
        constraints: RouteConstraints,
        visited: LinkedHashSet<Long>,
        path: List<LabyrinthMapNode>,
    ): List<LabyrinthMapNode>? {
        if (!visited.add(current.blockId)) return null
        val nextPath = path + current
        if (constraints.isGoal(current) && constraints.acceptRoute(nextPath)) return nextPath
        if (nextPath.size >= constraints.maxNodes) return null
        val result = current.nextBlockIds.asSequence()
            .mapNotNull(byId::get)
            .sortedWith(compareBy(LabyrinthMapNode::area, LabyrinthMapNode::column, LabyrinthMapNode::row))
            .mapNotNull { child ->
                depthFirst(child, byId, constraints, LinkedHashSet(visited), nextPath)
            }
            .firstOrNull()
        return result
    }
}

package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.LabyrinthCombatKind
import com.landosol.toolbox.labyrinth.canonicalLabyrinthRoleId
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import kotlinx.coroutines.CancellationException

internal class OfficialRouteSolverBudgetExceededException(
    val states: Int,
    val budget: Int,
    val nodeStates: Int = states,
    val visitStates: Int = 0,
) : RuntimeException("官方高分路线规划状态数超过安全上限（$states > $budget，nodes=$nodeStates，visits=$visitStates）") {
    var hardUpperBound: Long? = null
}

private inline fun <T> withKnownCeiling(upperBound: Long?, evaluate: () -> T): T = try {
    evaluate()
} catch (e: OfficialRouteSolverBudgetExceededException) {
    e.hardUpperBound = upperBound
    throw e
}

internal const val DEFAULT_MAX_DP_STATES = 600_000
internal const val DEFAULT_MAX_CEILING_FRONTIER_SIZE = 50_000

data class OfficialScoreRouteEval(
    val dp: RouteDpResult, val usedModel: Boolean, val confirmedPts: Long,
    val alternatives: List<RouteDpResult> = emptyList(),
)

private data class Assets(val roles: Set<String>, val relics: Set<Int>, val concrete: Boolean,
    val marks: Map<com.landosol.toolbox.labyrinth.LabyrinthRelicMark, Int> = emptyMap())
private data class Position(val ticks: Long, val gold: Int, val revive: Boolean, val assets: Assets, val reviveUsed: Int = 0)
private data class Action(val price: Int, val base: Long, val assets: Assets)
private data class Eval(
    val score: Double,
    val hit: Double,
    val clear: Double,
    val time: Double,
    val nextId: Long = -1L,
    val nextPos: Position? = null,
    val hasRoute: Boolean = false,
    val tailPmf: Map<Long, Double>? = null,
    val nextMode: Int = -1,
)
private data class ShopDecision(val prob: Double, val bought: Position, val refreshed: Boolean, val fee: Int)
/** Collection-only priors from the no-downstream-shop settlement model. Units are
 * pre-multiplier 100-point steps. Cash is accounted for separately at every visit. */
private val normalDrops = mapOf(0 to .60, 1 to .30, 2 to .10)
private val exDrops = mapOf(2 to .50, 3 to .35, 4 to .15)
private val bossDrops = mapOf(3 to .65, 4 to .35)
private val linkDrops = mapOf(1 to .10, 2 to .40, 3 to .40, 4 to .10)
private val relicDrops = mapOf(2 to .80, 3 to .15, 4 to .05)
private val wipe = Eval(0.0, 0.0, 0.0, 0.0)
private val wipeWithPmf = Eval(0.0, 0.0, 0.0, 0.0, tailPmf = mapOf(0L to 1.0))
// Whole points are relative throughout this decision-free suffix. Only its caller knows the absolute score.
private const val RELATIVE_TAIL = 3

// Bound the three-row shelf by pricing every imprint and relic at its cheapest tier.
private val area4CeilingShelves = (0..3).map { relicSlots ->
    List(relicSlots) { ShopItem("area4-relic-$it", ShopItemKind.RELIC_1STAR, 1800) } +
        List(9 - relicSlots) { ShopItem("area4-imprint-$it", ShopItemKind.ROLE_IMPRINT, 1200) }
}

private fun enhancementAlternatives(known: Set<Int>?, state: PlanningState?): List<Set<Int>> =
    OpeningEconomy.alternatives(known).filter { ids ->
        state == null || known != null || ((!state.enhanceNode21 || 21 in ids) &&
            (state.relicIds.none { it in 50001..50010 } || 31 in ids))
    }

private fun canInferRevive(state: PlanningState?, relics: Set<Int>): Boolean =
    REVIVE_RELIC_ID in relics && (state == null || (state.reviveUsed == 0 && REVIVE_RELIC_ID !in state.relicIds))

private fun mix(values: List<Pair<Double, Eval>>, computeTailPmf: Boolean = false): Eval {
    if (values.size == 1 && values[0].first == 1.0) return values[0].second
    var score = 0.0
    var hit = 0.0
    var clear = 0.0
    var time = 0.0
    var weight = -1.0
    var nextId = -1L
    var nextPos: Position? = null
    var nextMode = -1
    var hasRoute = false
    for ((p, v) in values) {
        if (p <= 0) continue
        score += p * v.score
        hit += p * v.hit
        clear += p * v.clear
        time += p * v.time
        if (v.hasRoute && p * v.clear > weight) {
            nextId = v.nextId
            nextPos = v.nextPos
            nextMode = v.nextMode
            hasRoute = true
            weight = p * v.clear
        }
    }
    val pmf = if (!computeTailPmf) null else {
        val merged = mutableMapOf<Long, Double>()
        for ((p, v) in values) {
            if (p <= 0) continue
            for ((points, mass) in requireNotNull(v.tailPmf)) {
                merged[points] = merged.getOrDefault(points, 0.0) + p * mass
            }
        }
        merged
    }
    return Eval(score, hit, clear, time, nextId, nextPos, hasRoute, pmf, nextMode)
}

/** A shelf is observed before choosing a basket. Only baskets with the same future assets and
 * no advantage in either collection or remaining coins can be discarded. */
private class ShopBaskets(val settings: ScoreSettings, val discount: ShopDiscountModel) {
    private val cache = mutableMapOf<Pair<List<ShopItem>, Assets>, List<Action>>()
    fun on(shelf: List<ShopItem>, owned: Assets): List<Action> = cache.getOrPut(shelf to owned) {
        var baskets = listOf(Action(0, 0, owned))
        for (item in shelf) {
            val price = discount.price(item.basePrice)
            baskets = (baskets + baskets.map { prior ->
                val role = item.characterId?.let(::canonicalLabyrinthRoleId)
                val relic = item.relicId
                val assets = prior.assets
                val duplicate = if (item.isRelic) relic != null && relic in assets.relics else role != null && role in assets.roles
                val count = (item.collectionCount - if (duplicate) 1 else 0).coerceAtLeast(0)
                val after = if (count == 0) assets else assets.copy(
                    roles = if (role == null) assets.roles else assets.roles + role,
                    relics = if (relic == null) assets.relics else assets.relics + relic,
                    marks = item.markAward?.takeIf { relic != null && relic !in assets.relics }?.let {
                        assets.marks + (it.mark to (assets.marks.getOrDefault(it.mark, 0) + it.count))
                    } ?: assets.marks,
                    concrete = assets.concrete && count == 1 && (role != null || relic != null))
                Action(prior.price + price, prior.base + count.toLong() *
                    (if (item.isRelic) settings.relicPts else settings.unitPts), after)
            }).groupBy(Action::assets).values.flatMap { alternatives ->
                var best = -1L
                alternatives.sortedWith(compareBy<Action> { it.price }.thenByDescending { it.base }).filter {
                    val improves = it.base > best
                    if (improves) best = it.base
                    improves
                }
            }
        }
        baskets
    }
}

private class OfficialRouteSolver(
    val graph: RouteGraph, val settings: ScoreSettings, val difficulty: Int, val target: Long,
    val config: ScoreTargetGateConfig, val state: PlanningState?, val enhancements: Set<Int>,
    val estimator: BattlePassEstimator?, val shelves: ShopShelfModel, val resolved: Set<Long>,
    private val refreshAllowedInArea: (area: Int, used: Int) -> Boolean = { _, _ -> true },
    private val floorSpecificShelves: Boolean = false,
    private val useOfficialShelfSupport: Boolean = false,
    private val maxStates: Int = DEFAULT_MAX_DP_STATES,
    private val checkCancelled: (() -> Unit)? = null,
    private val collectDistribution: Boolean = true,
) {
    private var stepCounter = 0

    private fun checkStep(force: Boolean = false, newState: StateCache<*>? = null) {
        if (newState != null && nodes.size + visits.size >= maxStates) {
            val nodeCount = nodes.size + if (newState === nodes) 1 else 0
            val visitCount = visits.size + if (newState === visits) 1 else 0
            throw OfficialRouteSolverBudgetExceededException(nodeCount + visitCount, maxStates, nodeCount, visitCount)
        }
        if (!force && (stepCounter++ and 0x3F) != 0) return
        if (Thread.currentThread().isInterrupted) throw CancellationException("路线规划已取消")
        checkCancelled?.invoke()
    }

    private fun shelvesAt(id: Long): ShopShelfModel =
        if (floorSpecificShelves && graph.nodes.getValue(id).area == 4) ShopShelfModel.unseenArea4 else shelves

    private fun feeAt(id: Long, used: Int): Int? =
        settings.refreshFeeOrNull(used)?.takeIf { refreshAllowedInArea(graph.nodes.getValue(id).area, used) }
    val rate = settings.scoreRates.getValue(difficulty)
    private val currentRoles = state?.ownedCharacterIds?.mapTo(sortedSetOf(), ::canonicalLabyrinthRoleId)
    private val currentRelics = state?.let { it.relicIds + OpeningEconomy.from(it.guildId, enhancements).relicIds }
    private val cashNeeded = mutableSetOf<Long>().apply {
        for (id in graph.order.asReversed()) if ((graph.nodes.getValue(id).blockType == Node.SHOP || pendingEvent(graph.nodes.getValue(id)) != null) ||
            graph.children.getValue(id).any(::contains)) add(id)
    }
    // With no remaining forks, no inference and anonymous shelves, spending and collection
    // cannot change survival. Ordinary-score policies are invariant to accumulated whole points.
    private val linear = mutableSetOf<Long>().apply {
        for (id in graph.order.asReversed()) {
            val children = graph.children.getValue(id)
            if (children.isEmpty() || (children.size == 1 && children.first() in this)) add(id)
        }
    }
    private val anonymousStock = shelves.shelves.all { (_, items) -> items.all { it.characterId == null && it.relicId == null } } &&
        state?.openShop?.shelf == null
    private fun shiftPmf(pmf: Map<Long, Double>, clear: Double, by: Long): Map<Long, Double> {
        if (by == 0L) return pmf
        val shifted = mutableMapOf<Long, Double>()
        val fail = 1.0 - clear
        for ((pts, mass) in pmf) {
            val alive = if (pts == 0L) (mass - fail).coerceAtLeast(0.0) else mass
            if (alive > 0) shifted[pts + by] = alive
        }
        if (fail > 0) shifted[0] = shifted.getOrDefault(0, 0.0) + fail
        return shifted
    }

    private fun shift(v: Eval, by: Long, mode: Int, inheritedMode: Int): Eval {
        val score = v.score + by * v.clear
        if (mode != RELATIVE_TAIL) return if (by == 0L) v else v.copy(score = score)
        val pmf = shiftPmf(requireNotNull(v.tailPmf), v.clear, by)
        val hit = if (inheritedMode == 0) pmf.entries.sumOf { (pts, mass) -> if (pts >= target) mass else 0.0 } else v.hit
        return v.copy(score = score, hit = hit, tailPmf = pmf)
    }
    private data class NodeKey(val id: Long, val pos: Position, val mode: Int)
    private data class VisitKey(val id: Long, val pos: Position, val used: Int, val mode: Int)

    private data class SegmentOutcome(val deltaTicks: Long, val deltaGold: Int, val prob: Double)
    private data class Segment(
        val nodesInChain: List<Long>,
        val anchorId: Long,
        val outcomes: List<SegmentOutcome>,
        val wipeProb: Double,
        val expectedTime: Double,
    )
    private class ShopThresholdTable(val singleVisit: IntArray, val withRefresh: Array<IntArray>)
    private data class ShopLookupState(
        val discount: ShopDiscountModel,
        val fee: Int?,
        val skipRefresh: Boolean,
        val noFutureCash: Boolean,
        val effectivePos: Position,
        val effectiveMode: Int,
        val shiftBy: Long,
    )

    private val timing = BattleTimingModel()
    private inner class StateCache<K> {
        private val entries = mutableMapOf<K, Eval>()
        private var pending = 0
        val size: Int get() = entries.size + pending

        fun getValue(key: K): Eval = entries.getValue(key)

        inline fun getOrCompute(key: K, compute: () -> Eval): Eval {
            entries[key]?.let { return it }
            checkStep(newState = this)
            // Reserve this slot while recursive calls populate the same two caches.
            pending++
            try {
                return compute().also { entries[key] = it }
            } finally {
                pending--
            }
        }
    }

    private val nodes = StateCache<NodeKey>()
    private val visits = StateCache<VisitKey>()
    private val afterChoices = mutableMapOf<NodeKey, Long>()
    private val shopChoices = mutableMapOf<VisitKey, List<ShopDecision>>()
    private val eventChoices = mutableMapOf<Triple<Long, Int, Position>, EventOptionSpec>()
    private val contracted = mutableMapOf<NodeKey, Segment>()
    private val segments = mutableMapOf<Pair<Long, Boolean>, Segment?>()
    private val shopThresholdTables = mutableMapOf<Pair<Long, ShopDiscountModel>, ShopThresholdTable>()
    private val baskets = mutableMapOf<ShopDiscountModel, ShopBaskets>()
    private val estimates = mutableMapOf<Pair<BattleExam, Position>, PassEstimate?>()
    var usedModel = false
        private set

    private val hasPendingEvent: Set<Long>
    private val maxNonShopTicks: Map<Long, Long>
    private val maxAfterNonShopTicks: Map<Long, Long>
    private val maxNonShopGoldNo40009: Map<Long, Int>
    private val maxNonShopGoldWith40009: Map<Long, Int>
    private val maxAfterNonShopGoldNo40009: Map<Long, Int>
    private val maxAfterNonShopGoldWith40009: Map<Long, Int>
    private val maxAllShopBase: Map<Long, Long>
    private val maxAfterShopBase: Map<Long, Long>
    private val minTimeClearUniform: Set<Long>
    private val maxClearTimeUniform: Set<Long>
    private val minGoldPerBasePtNo40003: Double
    private val minGoldPerBasePtWith40003: Double
    private val simulatedMaxShelfBaseVal: Long
    private val area4MaxShelfBaseVal: Long

    init {
        val pendingSet = mutableSetOf<Long>()
        val ticksMap = mutableMapOf<Long, Long>()
        val afterTicksMap = mutableMapOf<Long, Long>()
        val goldMapNo40009 = mutableMapOf<Long, Int>()
        val goldMapWith40009 = mutableMapOf<Long, Int>()
        val afterGoldMapNo40009 = mutableMapOf<Long, Int>()
        val afterGoldMapWith40009 = mutableMapOf<Long, Int>()
        val shopBaseMap = mutableMapOf<Long, Long>()
        val afterShopBaseMap = mutableMapOf<Long, Long>()
        val minTimeSet = mutableSetOf<Long>()
        val maxValSet = mutableSetOf<Long>()
        val minTimeData = mutableMapOf<Long, Pair<Double, Double>>() // time to clear
        val maxValData = mutableMapOf<Long, Triple<Double, Double, Double>>() // val (clear - lambda*time), time, clear

        val unit = settings.unitPts.toLong()
        val relic = settings.relicPts.toLong()
        val effectsNo40009 = EnhancementEffects(enhancements, emptySet())
        val effectsWith40009 = EnhancementEffects(enhancements, setOf(40009))
        val simulatedMaxShelfBase = shelves.shelves.maxOfOrNull { (_, items) ->
            items.sumOf { it.collectionCount.toLong() * (if (it.isRelic) relic else unit) }
        } ?: 0L
        val area4MaxShelfBase = if (floorSpecificShelves) {
            ShopShelfModel.unseenArea4.shelves.maxOfOrNull { (_, items) ->
                items.sumOf { it.collectionCount.toLong() * (if (it.isRelic) relic else unit) }
            } ?: 0L
        } else simulatedMaxShelfBase
        simulatedMaxShelfBaseVal = simulatedMaxShelfBase
        area4MaxShelfBaseVal = area4MaxShelfBase

        fun minCostPerPt(relic40003: Boolean): Double {
            val discount = ShopDiscountModel(21 in enhancements, relic40003)
            var minRatio = Double.POSITIVE_INFINITY
            val allShelves = sequence {
                yieldAll(shelves.shelves.asSequence().map { it.second })
                if (floorSpecificShelves) yieldAll(ShopShelfModel.unseenArea4.shelves.asSequence().map { it.second })
                state?.openShop?.shelf?.let { yield(it) }
            }
            for (shelf in allShelves) {
                for (item in shelf) {
                    if (item.collectionCount <= 0) continue
                    val itemBase = item.collectionCount.toDouble() * (if (item.isRelic) relic else unit)
                    val price = discount.price(item.basePrice).toDouble()
                    if (price <= 0.0) return 0.0
                    minRatio = minOf(minRatio, price / itemBase)
                }
            }
            return minRatio
        }
        minGoldPerBasePtNo40003 = minCostPerPt(false)
        minGoldPerBasePtWith40003 = minCostPerPt(true)

        for (id in graph.order.asReversed()) {
            val n = graph.nodes.getValue(id)
            val children = graph.children.getValue(id)
            if (pendingEvent(n) != null || children.any { it in pendingSet }) {
                pendingSet += id
            }
            val skip = n.blockId in resolved
            val scored = !skip && n.blockType !in listOf(Node.CLEAR, Node.UNKNOWN, Node.START)
            val baseTicks = if (!scored) 0L else blockBase(n, id) * rate
            val extraBase = if (!scored) 0L else when (n.blockType) {
                Node.NORMAL_BATTLE -> settings.normalPts.toLong() + 2L * unit
                Node.EX_BATTLE -> settings.exPts.toLong() + relic + 2L * unit
                Node.BOSS -> settings.bossPts.toLong() + if (n.area == 5) 0L else relic + 2L * unit
                Node.LINK -> 4L * unit
                Node.RELIC -> relic + 2L * unit
                Node.EVENT -> 2L * unit
                else -> 0L
            }
            val selfTicks = baseTicks + extraBase * rate
            val selfGoldNo40009 = if (!scored) 0 else when (n.blockType) {
                Node.NORMAL_BATTLE -> BattleIncomeRules.goldOnWin(LabyrinthCombatKind.NORMAL, 1, 54.0, false, effectsNo40009) ?: 0
                Node.EX_BATTLE -> BattleIncomeRules.goldOnWin(LabyrinthCombatKind.EX, 1, 54.0, false, effectsNo40009) ?: 0
                Node.BOSS -> BattleIncomeRules.goldOnWin(LabyrinthCombatKind.BOSS, 1, 54.0, n.area == 5, effectsNo40009) ?: 0
                Node.EVENT -> 2000
                else -> 0
            }
            val selfGoldWith40009 = if (!scored) 0 else when (n.blockType) {
                Node.NORMAL_BATTLE -> BattleIncomeRules.goldOnWin(LabyrinthCombatKind.NORMAL, 1, 54.0, false, effectsWith40009) ?: 0
                Node.EX_BATTLE -> BattleIncomeRules.goldOnWin(LabyrinthCombatKind.EX, 1, 54.0, false, effectsWith40009) ?: 0
                Node.BOSS -> BattleIncomeRules.goldOnWin(LabyrinthCombatKind.BOSS, 1, 54.0, n.area == 5, effectsWith40009) ?: 0
                Node.EVENT -> 2000 * 7 / 10
                else -> 0
            }
            val selfShopBase = if (n.blockType == Node.SHOP && (!skip || state?.openShop?.blockId == n.blockId)) {
                val open = state?.openShop?.takeIf { it.blockId == n.blockId }
                val startUsed = (open?.refreshesUsed ?: 0).coerceAtMost(settings.maxShopRefreshes)
                var totalShop = 0L
                for (used in startUsed..settings.maxShopRefreshes) {
                    val shelfBase = if (open != null && used == open.refreshesUsed && open.shelf != null) {
                        open.shelf.sumOf { it.collectionCount.toLong() * (if (it.isRelic) relic else unit) }
                    } else if (n.area == 4) area4MaxShelfBase else simulatedMaxShelfBase
                    totalShop += shelfBase
                    if (feeAt(id, used) == null) break
                }
                totalShop
            } else 0L

            val childTicks = children.maxOfOrNull { ticksMap.getValue(it) } ?: 0L
            val childGoldNo40009 = children.maxOfOrNull { goldMapNo40009.getValue(it) } ?: 0
            val childGoldWith40009 = children.maxOfOrNull { goldMapWith40009.getValue(it) } ?: 0
            val childShopBase = children.maxOfOrNull { shopBaseMap.getValue(it) } ?: 0L

            afterTicksMap[id] = childTicks
            afterGoldMapNo40009[id] = childGoldNo40009
            afterGoldMapWith40009[id] = childGoldWith40009
            afterShopBaseMap[id] = childShopBase
            ticksMap[id] = selfTicks + childTicks
            goldMapNo40009[id] = selfGoldNo40009 + childGoldNo40009
            goldMapWith40009[id] = selfGoldWith40009 + childGoldWith40009
            shopBaseMap[id] = selfShopBase + childShopBase

            // Uniform-clear check for non-revive paths (deterministic node clear/time per node).
            val (nodeClear, nodeTime) = if (!scored) {
                1.0 to 0.0
            } else when (n.blockType) {
                Node.NORMAL_BATTLE, Node.EX_BATTLE, Node.BOSS -> {
                    val boss = n.blockType == Node.BOSS
                    val ex = n.blockType == Node.EX_BATTLE
                    val p = when {
                        boss -> if (state == null) config.openingBossWinProb else config.midRunBossWinProb
                        ex -> if (state == null) config.openingExWinProb else config.midRunExWinProb
                        else -> if (state == null) config.openingNormalWinProb else config.midRunNormalWinProb
                    }
                    val t = p * timing.realElapsedSec(BattleOutcomeResult.WIN, 1, 90.0, 54.0, 0.0) +
                        (1.0 - p) * timing.realElapsedSec(BattleOutcomeResult.WIPE, 1, 90.0, priorTeamsPlaySec = 0.0)
                    p to t
                }
                Node.SHOP -> 1.0 to 12.0
                else -> 1.0 to 4.0
            }
            if (children.isEmpty()) {
                val c = if (id in graph.clearEnds) nodeClear else 0.0
                val t = nodeTime
                minTimeData[id] = t to c
                maxValData[id] = Triple(c - config.lambdaRate * t, t, c)
                minTimeSet += id
                maxValSet += id
            } else {
                var bestMinTime = Double.POSITIVE_INFINITY
                var minTimeClear = -1.0
                var minUniform = true
                var bestMaxVal = Double.NEGATIVE_INFINITY
                var maxValTime = 0.0
                var maxValClear = -1.0
                var maxUniform = true
                for (child in children) {
                    val (ct, cc) = minTimeData.getValue(child)
                    val totalT = nodeTime + nodeClear * ct
                    val totalC = nodeClear * cc
                    if (totalT < bestMinTime - 1e-12) {
                        bestMinTime = totalT
                        minTimeClear = totalC
                        minUniform = child in minTimeSet
                    } else if (kotlin.math.abs(totalT - bestMinTime) <= 1e-12) {
                        if (child !in minTimeSet || kotlin.math.abs(totalC - minTimeClear) > 1e-12) minUniform = false
                    }
                    val (cv, cvt, cvc) = maxValData.getValue(child)
                    val totalValT = nodeTime + nodeClear * cvt
                    val totalValC = nodeClear * cvc
                    val totalVal = totalValC - config.lambdaRate * totalValT
                    if (totalVal > bestMaxVal + 1e-12) {
                        bestMaxVal = totalVal
                        maxValTime = totalValT
                        maxValClear = totalValC
                        maxUniform = child in maxValSet
                    } else if (kotlin.math.abs(totalVal - bestMaxVal) <= 1e-12) {
                        if (child !in maxValSet || kotlin.math.abs(totalValC - maxValClear) > 1e-12) maxUniform = false
                    }
                }
                minTimeData[id] = bestMinTime to minTimeClear
                maxValData[id] = Triple(bestMaxVal, maxValTime, maxValClear)
                if (minUniform) minTimeSet += id
                if (maxUniform) maxValSet += id
            }
        }
        hasPendingEvent = pendingSet
        maxNonShopTicks = ticksMap
        maxAfterNonShopTicks = afterTicksMap
        maxNonShopGoldNo40009 = goldMapNo40009
        maxNonShopGoldWith40009 = goldMapWith40009
        maxAfterNonShopGoldNo40009 = afterGoldMapNo40009
        maxAfterNonShopGoldWith40009 = afterGoldMapWith40009
        maxAllShopBase = shopBaseMap
        maxAfterShopBase = afterShopBaseMap
        minTimeClearUniform = minTimeSet
        maxClearTimeUniform = maxValSet
    }

    private fun maxShelfBaseAt(id: Long, used: Int): Long {
        val n = graph.nodes.getValue(id)
        val open = state?.openShop?.takeIf { it.blockId == n.blockId }
        val unit = settings.unitPts.toLong()
        val relic = settings.relicPts.toLong()
        if (open != null && used == open.refreshesUsed && open.shelf != null) {
            return open.shelf.sumOf { it.collectionCount.toLong() * (if (it.isRelic) relic else unit) }
        }
        return if (n.area == 4) area4MaxShelfBaseVal else simulatedMaxShelfBaseVal
    }

    private fun upperTicksFrom(id: Long, pos: Position): Long {
        val allShop = maxAllShopBase.getValue(id)
        val costPerPt = if (40003 in pos.assets.relics) minGoldPerBasePtWith40003 else minGoldPerBasePtNo40003
        val nonShopGold = if (40009 in pos.assets.relics) maxNonShopGoldWith40009.getValue(id) else maxNonShopGoldNo40009.getValue(id)
        val shopBase = if (allShop == 0L) 0L
        else if (costPerPt <= 0.0 || !costPerPt.isFinite()) allShop
        else minOf(allShop, kotlin.math.floor((pos.gold.toDouble() + nonShopGold) / costPerPt).toLong())
        return pos.ticks + maxNonShopTicks.getValue(id) + shopBase * rate
    }

    private fun upperTicksAtShop(id: Long, entered: Position, used: Int): Long {
        val n = graph.nodes.getValue(id)
        val skip = n.blockId in resolved
        val open = state?.openShop?.takeIf { it.blockId == n.blockId }
        val afterNonShopTicks = maxAfterNonShopTicks.getValue(id)
        val afterGold = if (40009 in entered.assets.relics) maxAfterNonShopGoldWith40009.getValue(id) else maxAfterNonShopGoldNo40009.getValue(id)
        val afterShop = maxAfterShopBase.getValue(id)
        var selfRemainingShopBase = 0L
        if (!skip || open != null) {
            for (u in used..settings.maxShopRefreshes) {
                selfRemainingShopBase += maxShelfBaseAt(id, u)
                if (feeAt(id, u) == null) break
            }
        }
        val totalRemainingShopBase = selfRemainingShopBase + afterShop
        val shopBase = if (totalRemainingShopBase == 0L) {
            0L
        } else if (afterShop == 0L && feeAt(id, used) == null && anonymousStock && (estimator == null || !entered.assets.concrete)) {
            val discount = ShopDiscountModel(21 in enhancements, 40003 in entered.assets.relics)
            val menu = baskets.getOrPut(discount) { ShopBaskets(settings, discount) }
            val stock = open?.takeIf { it.refreshesUsed == used }?.shelf?.let { listOf(1.0 to it) } ?: shelvesAt(id).shelves
            stock.asSequence().filter { it.first > 0.0 }.maxOfOrNull { (_, shelf) ->
                menu.on(shelf, entered.assets).filter { it.price <= entered.gold }.maxOfOrNull { it.base } ?: 0L
            } ?: 0L
        } else {
            val costPerPt = if (40003 in entered.assets.relics) minGoldPerBasePtWith40003 else minGoldPerBasePtNo40003
            if (costPerPt <= 0.0 || !costPerPt.isFinite()) {
                totalRemainingShopBase
            } else {
                minOf(totalRemainingShopBase, kotlin.math.floor((entered.gold.toDouble() + afterGold) / costPerPt).toLong())
            }
        }
        return entered.ticks + afterNonShopTicks + shopBase * rate
    }

    private fun value(v: Eval) = if (target <= 0) v.score else v.hit - config.lambdaRate * v.time
    private fun better(a: Eval, b: Eval): Boolean {
        val av = value(a)
        val bv = value(b)
        return av > bv || (av == bv && (a.score > b.score || (a.score == b.score && a.time < b.time)))
    }

    /** Propagate the feasible support independently of pass probabilities and the selected policy.
     * At a merge, only an otherwise identical position with both more money and more points dominates. */
    fun ceiling(initial: Position): Long {
        fun frontier(values: List<Position>): List<Position> {
            val result = values.groupBy { it.assets }.values.flatMap { group ->
                var best = -1L
                group.sortedWith(compareByDescending<Position> { it.gold }.thenByDescending { it.ticks }).filter {
                    if (it.ticks <= best) false else { best = it.ticks; true }
                }
            }
            if (result.size > DEFAULT_MAX_CEILING_FRONTIER_SIZE) {
                throw OfficialRouteSolverBudgetExceededException(result.size, DEFAULT_MAX_CEILING_FRONTIER_SIZE)
            }
            return result
        }
        val incoming = mutableMapOf<Long, MutableList<Position>>()
        graph.starts.forEach { incoming[it] = mutableListOf(initial) }
        var best = 0L
        for (id in graph.order) {
            checkStep(force = true)
            val n = graph.nodes.getValue(id)
            val skip = n.blockId in resolved || n.blockType in listOf(Node.START, Node.CLEAR, Node.UNKNOWN)
            val at = frontier(incoming.remove(id).orEmpty()).map { before ->
                if (skip) before else reward(before, blockBase(n, id))
            }
            val exits = when {
                n.blockType == Node.SHOP && (!skip || state?.openShop?.blockId == n.blockId) -> {
                    val open = state?.openShop?.takeIf { it.blockId == graph.nodes.getValue(id).blockId }
                    val feasibleShelves = if (useOfficialShelfSupport && n.area == 4)
                        shelvesAt(id).feasibleShelves + area4CeilingShelves else shelvesAt(id).feasibleShelves
                    var fresh = at
                    val leave = mutableListOf<Position>()
                    for (used in (open?.refreshesUsed ?: 0).coerceAtMost(settings.maxShopRefreshes)..settings.maxShopRefreshes) {
                        checkStep(force = true)
                        val stock = open?.shelf?.takeIf { used == open.refreshesUsed }?.let(::listOf)
                            ?: feasibleShelves
                        val bought = fresh.asSequence().flatMap { pos ->
                            checkStep()
                            val discount = ShopDiscountModel(21 in enhancements, 40003 in pos.assets.relics)
                            val menu = baskets.getOrPut(discount) { ShopBaskets(settings, discount) }
                            stock.asSequence().flatMap { menu.on(it, pos.assets) }.distinct().filter { it.price <= pos.gold }.map {
                                reward(pos.copy(assets = it.assets), it.base, -it.price)
                            }
                        }.chunked(DEFAULT_MAX_CEILING_FRONTIER_SIZE).fold(emptyList<Position>()) { kept, batch ->
                            frontier(kept + batch)
                        }
                        leave += bought
                        val fee = feeAt(id, used) ?: break
                        fresh = bought.filter { it.gold >= fee }.map { it.copy(gold = it.gold - fee) }
                        if (fresh.isEmpty()) break
                    }
                    frontier(leave)
                }
                pendingEvent(n)?.let { it in events } == true -> at.flatMap { eventSupport(requireNotNull(pendingEvent(n)), it) }
                skip -> at
                else -> at.flatMap { pos ->
                    val unit = settings.unitPts.toLong()
                    val relic = settings.relicPts.toLong()
                    when (n.blockType) {
                        Node.LINK -> listOf(reward(pos, 4 * unit))
                        Node.RELIC -> listOf(reward(pos, relic + 2 * unit))
                        Node.EVENT -> {
                            // Mutually exclusive outcomes: three successful fishing stages, Jun with
                            // four imprints, the area's arena challenge or a legal slot cash-out.
                            fun coins(base: Int) = if (40009 in pos.assets.relics) base * 7 / 10 else base
                            val first = coins(2000)
                            val second = if (pos.gold + first >= 2000) first - 2000 + coins(4000) else first
                            val prize = if (pos.gold + second >= 4000) second - 4000 + coins(8000) else second
                            val arena = when (n.area) { 1 -> 300; 2 -> 450; 3 -> 600; else -> 750 }
                            listOf(reward(pos, 0, maxOf(prize, coins(3000))), reward(pos, 2 * unit, coins(200)),
                                reward(pos, 5 * unit), reward(pos, 3 * relic), reward(pos, 2 * relic, coins(500)),
                                reward(pos, settings.exPts.toLong(), coins(arena)))
                        }
                        Node.NORMAL_BATTLE, Node.EX_BATTLE, Node.BOSS -> {
                            val final = n.blockType == Node.BOSS && n.area == 5
                            val kind = when (n.blockType) {
                                Node.BOSS -> LabyrinthCombatKind.BOSS
                                Node.EX_BATTLE -> LabyrinthCombatKind.EX
                                else -> LabyrinthCombatKind.NORMAL
                            }
                            val coins = BattleIncomeRules.goldOnWin(kind, 1, 90.0, final,
                                EnhancementEffects(enhancements, pos.assets.relics)) ?: 0
                            val pts = when (kind) {
                                LabyrinthCombatKind.NORMAL -> settings.normalPts + relic
                                LabyrinthCombatKind.EX -> settings.exPts + relic + 2 * unit
                                LabyrinthCombatKind.BOSS -> settings.bossPts + if (final) 0L else relic + 2 * unit
                            }
                            listOf(reward(pos, pts, coins))
                        }
                        else -> listOf(pos)
                    }
                }
            }
            if (id in graph.clearEnds) best = maxOf(best, exits.maxOfOrNull { it.ticks / 100 } ?: 0)
            for (child in graph.children.getValue(id)) incoming.getOrPut(child) { mutableListOf() }.addAll(exits)
        }
        return best
    }

    private fun blockBase(n: LabyrinthMapNode, id: Long): Long = settings.blockPts.getValue(n.area).toLong() +
        (if (id in graph.areaEnds && n.area !in state?.confirmedAreaIds.orEmpty()) settings.areaClearPts.getValue(n.area) else 0)

    data class SolvedStart(
        val score: Double,
        val clear: Double,
        val hit: Double,
        val time: Double,
        val route: List<LabyrinthMapNode>,
        val distribution: Map<Long, Double>,
    )

    fun start(pos: Position): SolvedStart {
        val (bestId, bestEval) = bestChildChoice(graph.starts, pos, inheritedMode = 0)
        val route = if (bestId < 0L) emptyList() else traceRoute(bestId, pos)
        val distribution = if (!collectDistribution || bestId < 0L) {
            emptyMap()
        } else {
            collectPolicyDistribution(bestId, pos)
        }
        return SolvedStart(bestEval.score, bestEval.clear, bestEval.hit, bestEval.time, route, distribution)
    }

    fun continueAfterShop(id: Long, pos: Position): Eval = after(id, pos, needTailPmf = false, mode = 0)

    private fun bestChildChoice(ids: List<Long>, pos: Position, inheritedMode: Int): Pair<Long, Eval> {
        var bestId = -1L
        var best: Eval? = null
        for (id in ids) {
            val v = node(id, pos, inheritedMode)
            if (best == null || better(v, best)) {
                bestId = id
                best = v
            }
        }
        return bestId to (best ?: wipe)
    }

    private fun after(id: Long, pos: Position, needTailPmf: Boolean, mode: Int): Eval {
        val children = graph.children.getValue(id)
        if (children.isNotEmpty()) {
            val (bestId, best) = bestChildChoice(children, pos, mode)
            if (bestId < 0L) return if (needTailPmf) wipeWithPmf else wipe
            if (collectDistribution && children.size > 1) afterChoices[NodeKey(id, pos, mode)] = bestId
            return best.copy(nextId = bestId, nextPos = pos, nextMode = mode, hasRoute = true)
        }
        if (id !in graph.clearEnds) return if (needTailPmf) wipeWithPmf else wipe
        val pts = Math.floorDiv(pos.ticks, 100)
        val hit = when (mode) {
            1, RELATIVE_TAIL -> 0.0
            2 -> 1.0
            else -> if (pts >= target) 1.0 else 0.0
        }
        return Eval(
            score = pts.toDouble(),
            hit = hit,
            clear = 1.0,
            time = 0.0,
            tailPmf = if (needTailPmf) mapOf(pts to 1.0) else null,
        )
    }

    private fun reward(pos: Position, base: Long, gold: Int = 0, anonymous: Boolean = false) =
        pos.copy(ticks = pos.ticks + base * rate, gold = pos.gold + gold,
            assets = if (anonymous && pos.assets.concrete) pos.assets.copy(concrete = false) else pos.assets)

    private fun floorThreshold(sorted: IntArray, gold: Int): Int {
        if (sorted.isEmpty()) return 0
        val idx = sorted.binarySearch(gold)
        if (idx >= 0) return sorted[idx]
        val insertion = -idx - 1
        return if (insertion <= 0) 0 else sorted[insertion - 1]
    }

    private fun shopThresholdTable(id: Long, discount: ShopDiscountModel): ShopThresholdTable =
        shopThresholdTables.getOrPut(id to discount) {
            val emptyAssets = Assets(emptySet(), emptySet(), concrete = false)
            val menu = baskets.getOrPut(discount) { ShopBaskets(settings, discount) }
            val prices = sortedSetOf(0)
            for ((p, shelf) in shelvesAt(id).shelves) {
                if (p <= 0.0) continue
                for (action in menu.on(shelf, emptyAssets)) prices += action.price
            }
            val singleVisit = prices.toIntArray()
            val maxUsed = settings.maxShopRefreshes
            val withRefresh = Array(maxUsed + 1) { singleVisit }
            for (u in maxUsed downTo 0) {
                val fee = feeAt(id, u)
                if (fee == null || u >= maxUsed) {
                    withRefresh[u] = singleVisit
                } else {
                    val combined = sortedSetOf<Int>()
                    combined.addAll(prices)
                    val next = withRefresh[u + 1]
                    for (p in singleVisit) {
                        for (t in next) {
                            val total = p.toLong() + fee + t
                            if (total <= Int.MAX_VALUE) combined += total.toInt()
                        }
                    }
                    withRefresh[u] = combined.toIntArray()
                }
            }
            ShopThresholdTable(singleVisit, withRefresh)
        }

    private fun shopLookupState(id: Long, pos: Position, used: Int, mode: Int): ShopLookupState {
        val fixedAssets = estimator == null || !pos.assets.concrete
        val discount = ShopDiscountModel(21 in enhancements, 40003 in pos.assets.relics)
        val fee = feeAt(id, used)
        val canPruneByTarget = config.lambdaRate > 0.0 && fixedAssets && anonymousStock && id !in hasPendingEvent
        var workingPos = pos
        var effMode = mode
        var shiftBy = 0L
        var cachedUpper = -1L
        fun upperAtShop(): Long {
            if (cachedUpper < 0L) cachedUpper = upperTicksAtShop(id, pos, used)
            return cachedUpper
        }
        if (target > 0 && fixedAssets && anonymousStock && id !in hasPendingEvent) {
            val hopeless = mode == 1 || (mode == 0 && upperAtShop() < target * 100L)
            if (hopeless && (id in linear || (!pos.revive && id in minTimeClearUniform))) {
                shiftBy = pos.ticks / 100
                workingPos = pos.copy(ticks = pos.ticks % 100)
                effMode = 1
            } else {
                val alreadyHit = mode == 2 || (mode == 0 && pos.ticks >= target * 100L)
                if (alreadyHit && (id in linear || (!pos.revive && id in maxClearTimeUniform))) {
                    shiftBy = pos.ticks / 100
                    workingPos = pos.copy(ticks = pos.ticks % 100)
                    effMode = 2
                }
            }
        }
        val skipRefresh = fee == null || (canPruneByTarget &&
            (effMode != 0 || upperAtShop() < target * 100L || pos.ticks >= target * 100L))
        val noFutureCash = graph.children.getValue(id).none { it in cashNeeded } && fixedAssets && anonymousStock
        val effPos = if (!noFutureCash) {
            workingPos
        } else {
            val table = shopThresholdTable(id, discount)
            val thresholds = if (skipRefresh || used >= table.withRefresh.size) {
                table.singleVisit
            } else {
                table.withRefresh[used]
            }
            val floored = floorThreshold(thresholds, workingPos.gold)
            if (floored == workingPos.gold) workingPos else workingPos.copy(gold = floored)
        }
        return ShopLookupState(discount, fee, skipRefresh, noFutureCash, effPos, effMode, shiftBy)
    }

    private fun shop(id: Long, pos: Position, used: Int, mode: Int, cacheVisit: Boolean = true): Eval {
        val st = shopLookupState(id, pos, used, mode)
        val visitKey = VisitKey(id, st.effectivePos, used, st.effectiveMode)
        val result = if (cacheVisit || st.noFutureCash || st.shiftBy != 0L) {
            visits.getOrCompute(visitKey) { resolveShop(visitKey, st) }
        } else {
            checkStep()
            resolveShop(visitKey, st)
        }
        return shift(result, st.shiftBy, st.effectiveMode, mode)
    }

    private fun resolveShop(visitKey: VisitKey, st: ShopLookupState): Eval {
        val (id, effPos, used, effMode) = visitKey
        val (discount, fee, skipRefresh, noFutureCash) = st
        val menu = baskets.getOrPut(discount) { ShopBaskets(settings, discount) }
        val open = state?.openShop?.takeIf { it.blockId == graph.nodes.getValue(id).blockId && it.refreshesUsed == used }
        val stock = open?.shelf?.let { listOf(1.0 to it) } ?: shelvesAt(id).shelves
        val actions = mutableMapOf<Action, Pair<Eval, ShopDecision>>()
        fun evaluate(basket: Action): Pair<Eval, ShopDecision> = actions.getOrPut(basket) {
            val bought = reward(effPos.copy(assets = basket.assets,
                revive = effPos.revive || (effPos.reviveUsed == 0 && REVIVE_RELIC_ID in basket.assets.relics && REVIVE_RELIC_ID !in effPos.assets.relics)),
                basket.base, -basket.price)
            val exit = after(id, bought, needTailPmf = false, mode = effMode)
            if (skipRefresh || bought.gold < fee!!) {
                exit to ShopDecision(0.0, bought, refreshed = false, fee = 0)
            } else {
                val refresh = shop(id, bought.copy(gold = bought.gold - fee), used + 1, effMode, cacheVisit = true)
                val timed = refresh.copy(time = refresh.time + 1.0)
                if (better(timed, exit)) {
                    timed to ShopDecision(0.0, bought, refreshed = true, fee = fee)
                } else {
                    exit to ShopDecision(0.0, bought, refreshed = false, fee = 0)
                }
            }
        }
        val decisions = if (collectDistribution) mutableListOf<ShopDecision>() else null
        val uniformRepeatShelf = anonymousStock && (estimator == null || !effPos.assets.concrete) &&
            stock.size == 1 && shelvesAt(id).shelves.size == 1 && open == null &&
            stock[0].second.let { shelf ->
                shelf.isNotEmpty() && shelf.all {
                    it.basePrice == shelf[0].basePrice && it.collectionCount == shelf[0].collectionCount &&
                        it.isRelic == shelf[0].isRelic && it.extraBattlePts == 0.0
                }
            }
        val fullUniformBasketPrice = if (uniformRepeatShelf) {
            menu.on(stock[0].second, effPos.assets).maxByOrNull { it.base }?.price
        } else null
        val outcomes = stock.filter { it.first > 0 }.map { (p, shelf) ->
            var bestEval: Eval? = null
            var bestDecision: ShopDecision? = null
            val affordable = menu.on(shelf, effPos.assets).filter { it.price <= effPos.gold }
            val candidates = if (!noFutureCash) {
                affordable
            } else if (skipRefresh) {
                listOfNotNull(affordable.maxByOrNull { it.base })
            } else {
                val refreshable = affordable.filter { effPos.gold - it.price >= fee!! }
                val bestExitOnly = affordable.filter { effPos.gold - it.price < fee!! }.maxByOrNull { it.base }
                if (bestExitOnly == null) refreshable else refreshable + bestExitOnly
            }
            for (basket in candidates) {
                val allowRefreshForBasket = !skipRefresh &&
                    (fullUniformBasketPrice == null || basket.price == fullUniformBasketPrice)
                val (v, d) = if (allowRefreshForBasket) {
                    evaluate(basket)
                } else {
                    actions.getOrPut(basket) {
                        val bought = reward(effPos.copy(assets = basket.assets,
                            revive = effPos.revive || (effPos.reviveUsed == 0 && REVIVE_RELIC_ID in basket.assets.relics && REVIVE_RELIC_ID !in effPos.assets.relics)),
                            basket.base, -basket.price)
                        after(id, bought, needTailPmf = false, mode = effMode) to ShopDecision(0.0, bought, refreshed = false, fee = 0)
                    }
                }
                if (bestEval == null || better(v, bestEval)) {
                    bestEval = v
                    bestDecision = d
                }
            }
            val chosen = requireNotNull(bestEval)
            decisions?.add(requireNotNull(bestDecision).copy(prob = p))
            p to chosen
        }
        if (decisions != null) shopChoices[visitKey] = decisions
        return mix(outcomes, computeTailPmf = false)
    }

    private data class NormalizedNodeKey(val by: Long, val key: Position, val mode: Int)

    private fun isTerminalAnonymousShop(id: Long): Boolean {
        val n = graph.nodes.getValue(id)
        val skip = n.blockId in resolved
        if (n.blockType != Node.SHOP || (skip && state?.openShop?.blockId != n.blockId)) return false
        if (state?.openShop?.blockId == n.blockId) return false
        return anonymousStock && graph.children.getValue(id).none { it in cashNeeded }
    }

    private fun normalizeTerminalShopGold(id: Long, pos: Position): Position {
        val fixedAssets = estimator == null || !pos.assets.concrete
        if (!fixedAssets || !anonymousStock) return pos
        val discount = ShopDiscountModel(21 in enhancements, 40003 in pos.assets.relics)
        if (isTerminalAnonymousShop(id)) {
            val table = shopThresholdTable(id, discount)
            val floored = floorThreshold(table.withRefresh[0], pos.gold)
            return if (floored == pos.gold) pos else pos.copy(gold = floored)
        }
        if (!pos.revive) {
            val seg = segmentFor(id, 40009 in pos.assets.relics)
            if (seg != null && isTerminalAnonymousShop(seg.anchorId) && seg.outcomes.isNotEmpty()) {
                val firstGold = seg.outcomes[0].deltaGold
                if (seg.outcomes.all { it.deltaGold == firstGold }) {
                    val table = shopThresholdTable(seg.anchorId, discount)
                    val targetSpend = floorThreshold(table.withRefresh[0], pos.gold + firstGold)
                    val effGold = (targetSpend - firstGold).coerceAtLeast(0)
                    return if (effGold >= pos.gold) pos else pos.copy(gold = effGold)
                }
            }
        }
        return pos
    }

    private fun normalizeNodeKey(id: Long, incoming: Position, inheritedMode: Int): NormalizedNodeKey {
        var pos = if (incoming.gold != 0 && id !in cashNeeded && (estimator == null || !incoming.assets.concrete))
            incoming.copy(gold = 0) else incoming
        if (estimator == null && pos.assets.concrete) {
            pos = pos.copy(assets = pos.assets.copy(concrete = false))
        }
        pos = normalizeTerminalShopGold(id, pos)
        val fixedAssets = estimator == null || !pos.assets.concrete
        if (target > 0 && fixedAssets && anonymousStock && id !in hasPendingEvent) {
            val hopeless = inheritedMode == 1 || (inheritedMode == 0 && upperTicksFrom(id, pos) < target * 100L)
            if (hopeless) {
                if (id in linear || (!pos.revive && id in minTimeClearUniform)) {
                    return NormalizedNodeKey(pos.ticks / 100, pos.copy(ticks = pos.ticks % 100), 1)
                }
            } else {
                val alreadyHit = inheritedMode == 2 || (inheritedMode == 0 && pos.ticks >= target * 100L)
                if (alreadyHit && (id in linear || (!pos.revive && id in maxClearTimeUniform))) {
                    return NormalizedNodeKey(pos.ticks / 100, pos.copy(ticks = pos.ticks % 100), 2)
                }
            }
        }
        val noDecisions = id in linear && id !in cashNeeded && fixedAssets
        val affine = target <= 0 && id in linear && fixedAssets && anonymousStock
        val by = if (noDecisions || affine) pos.ticks / 100 else 0L
        val key = if (by == 0L) pos else pos.copy(ticks = pos.ticks % 100)
        val mode = if (inheritedMode == 0 && target > 0 && noDecisions) RELATIVE_TAIL else inheritedMode
        return NormalizedNodeKey(by, key, mode)
    }

    private fun node(id: Long, incoming: Position, inheritedMode: Int): Eval {
        val (by, key, mode) = normalizeNodeKey(id, incoming, inheritedMode)
        val nodeKey = NodeKey(id, key, mode)
        val result = nodes.getOrCompute(nodeKey) {
            resolveNode(id, key, needTailPmf = mode == RELATIVE_TAIL, mode = mode)
        }
        return shift(result, by, mode, inheritedMode)
    }

    private fun isSegmentEligibleNode(id: Long): Boolean {
        val n = graph.nodes.getValue(id)
        val skip = n.blockId in resolved
        if (n.blockType == Node.SHOP && (!skip || state?.openShop?.blockId == n.blockId)) return false
        if (pendingEvent(n)?.let { it in events } == true) return false
        return graph.children.getValue(id).size == 1
    }

    private fun segmentFor(startId: Long, hasRelic40009: Boolean): Segment? =
        segments.getOrPut(startId to hasRelic40009) {
            val chain = mutableListOf<Long>()
            var cur = startId
            while (isSegmentEligibleNode(cur)) {
                chain += cur
                cur = graph.children.getValue(cur)[0]
            }
            if (chain.size < 2) return@getOrPut null
            val anchorId = cur
            val keepGold = anchorId in cashNeeded
            var dist = mapOf((0L to 0) to 1.0)
            var survProb = 1.0
            var expectedTime = 0.0
            val effects = EnhancementEffects(enhancements, if (hasRelic40009) setOf(40009) else emptySet())
            val u = settings.unitPts.toLong()
            val r = settings.relicPts.toLong()
            for (nodeId in chain) {
                checkStep()
                val n = graph.nodes.getValue(nodeId)
                val skip = n.blockId in resolved
                val scored = !skip && n.blockType !in listOf(Node.CLEAR, Node.UNKNOWN, Node.START)
                if (!scored) continue
                val baseTicks = blockBase(n, nodeId) * rate
                val nodeSurvProb: Double
                val nodeTime: Double
                val branches: List<Pair<Pair<Long, Int>, Double>>
                if (n.blockType in listOf(Node.NORMAL_BATTLE, Node.EX_BATTLE, Node.BOSS)) {
                    val boss = n.blockType == Node.BOSS
                    val ex = n.blockType == Node.EX_BATTLE
                    val final = boss && n.area == 5
                    val kind = if (boss) LabyrinthCombatKind.BOSS else if (ex) LabyrinthCombatKind.EX else LabyrinthCombatKind.NORMAL
                    val p = when {
                        boss -> if (state == null) config.openingBossWinProb else config.midRunBossWinProb
                        ex -> if (state == null) config.openingExWinProb else config.midRunExWinProb
                        else -> if (state == null) config.openingNormalWinProb else config.midRunNormalWinProb
                    }
                    val tWin = timing.realElapsedSec(BattleOutcomeResult.WIN, 1, 90.0, 54.0, 0.0)
                    val tWipe = timing.realElapsedSec(BattleOutcomeResult.WIPE, 1, 90.0, priorTeamsPlaySec = 0.0)
                    val pWin = if (p > 0.0) p else 0.0
                    val pWipe = if (1.0 - p > 0.0) 1.0 - p else 0.0
                    nodeSurvProb = pWin
                    nodeTime = pWin * tWin + pWipe * tWipe
                    val coins = if (keepGold) (BattleIncomeRules.goldOnWin(kind, 1, 54.0, final, effects) ?: 0) else 0
                    val winPts = if (boss) settings.bossPts else if (ex) settings.exPts else settings.normalPts
                    val drops = when {
                        final -> mapOf(0 to 1.0)
                        boss -> bossDrops
                        ex -> exDrops
                        else -> normalDrops
                    }
                    branches = drops.entries.filter { it.value > 0.0 && pWin > 0.0 }.map { (steps, chance) ->
                        val dropBase = if (steps >= 2 && (boss || ex)) settings.relicPts + (steps - 2) * settings.unitPts
                        else steps * settings.unitPts
                        (baseTicks + (winPts + dropBase).toLong() * rate to coins) to (pWin * chance)
                    }
                } else {
                    nodeSurvProb = 1.0
                    nodeTime = 4.0
                    branches = when (n.blockType) {
                        Node.LINK -> linkDrops.map { (count, p) -> ((baseTicks + count * u * rate) to 0) to p }
                        Node.RELIC -> relicDrops.map { (steps, p) -> ((baseTicks + (r + (steps - 2) * u) * rate) to 0) to p }
                        Node.EVENT -> {
                            fun coins(amount: Int) = if (!keepGold) 0 else if (hasRelic40009) amount * 7 / 10 else amount
                            listOf(
                                (baseTicks to coins(1500)) to 0.25,
                                (baseTicks to coins(2000)) to 0.25,
                                ((baseTicks + 2 * u * rate) to coins(200)) to 0.50,
                            )
                        }
                        else -> listOf((baseTicks to 0) to 1.0)
                    }
                }
                expectedTime += survProb * nodeTime
                survProb *= nodeSurvProb
                val nextDist = mutableMapOf<Pair<Long, Int>, Double>()
                for ((stateKey, pState) in dist) {
                    checkStep()
                    if (pState <= 0.0) continue
                    for ((delta, pBranch) in branches) {
                        if (pBranch <= 0.0) continue
                        val key = (stateKey.first + delta.first) to (stateKey.second + delta.second)
                        nextDist[key] = nextDist.getOrDefault(key, 0.0) + pState * pBranch
                        if (nextDist.size > DEFAULT_MAX_CEILING_FRONTIER_SIZE) {
                            throw OfficialRouteSolverBudgetExceededException(nextDist.size, DEFAULT_MAX_CEILING_FRONTIER_SIZE)
                        }
                    }
                }
                dist = nextDist
            }
            val outcomes = dist.entries.filter { it.value > 0.0 }.map { (k, p) -> SegmentOutcome(k.first, k.second, p) }
            val wipeProb = (1.0 - survProb).coerceAtLeast(0.0)
            Segment(chain, anchorId, outcomes, wipeProb, expectedTime)
        }

    private fun resolveNode(id: Long, pos: Position, needTailPmf: Boolean, mode: Int): Eval {
        val fixedAssets = estimator == null || !pos.assets.concrete
        if (fixedAssets && anonymousStock && !pos.revive) {
            segmentFor(id, 40009 in pos.assets.relics)?.let { seg ->
                contracted[NodeKey(id, pos, mode)] = seg
                val outcomes = seg.outcomes.map { o ->
                    val nextPos = pos.copy(ticks = pos.ticks + o.deltaTicks, gold = pos.gold + o.deltaGold)
                    val ev = node(seg.anchorId, nextPos, mode)
                    o.prob to ev.copy(nextId = seg.anchorId, nextPos = nextPos, nextMode = mode, hasRoute = true)
                }
                val values = if (seg.wipeProb > 0.0) {
                    outcomes + (seg.wipeProb to if (needTailPmf) wipeWithPmf else wipe)
                } else {
                    outcomes
                }
                val mixed = mix(values, needTailPmf)
                return mixed.copy(time = mixed.time + seg.expectedTime, hasRoute = true)
            }
        }
        val n = graph.nodes.getValue(id)
        val skip = n.blockId in resolved
        val scored = !skip && n.blockType !in listOf(Node.CLEAR, Node.UNKNOWN, Node.START)
        val base = if (!scored) 0L else blockBase(n, id)
        val entered = reward(pos, base)
        val v = when {
            n.blockType == Node.SHOP && (!skip || state?.openShop?.blockId == n.blockId) ->
                shop(id, entered, state?.openShop?.takeIf { it.blockId == n.blockId }?.refreshesUsed ?: 0, mode, cacheVisit = false).let {
                    it.copy(time = it.time + if (skip) 0.0 else 12.0)
                }
            pendingEvent(n)?.let { it in events } == true -> event(id, requireNotNull(pendingEvent(n)), entered, mode)
            !scored -> after(id, entered, needTailPmf, mode)
            n.blockType in listOf(Node.NORMAL_BATTLE, Node.EX_BATTLE, Node.BOSS) -> battle(id, n, entered, needTailPmf, mode)
            else -> {
                val u = settings.unitPts.toLong()
                val r = settings.relicPts.toLong()
                fun gain(base: Long, coins: Int = 0) = after(id, reward(entered, base, coins, base != 0L), needTailPmf, mode)
                val result = when (n.blockType) {
                    Node.LINK -> mix(linkDrops.map { (count, p) -> p to gain(count * u) }, needTailPmf)
                    Node.RELIC -> mix(relicDrops.map { (steps, p) -> p to gain(r + (steps - 2) * u) }, needTailPmf)
                    Node.EVENT -> {
                        fun coins(amount: Int) = if (40009 in pos.assets.relics) amount * 7 / 10 else amount
                        mix(listOf(.25 to gain(0, coins(1500)), .25 to gain(0, coins(2000)), .5 to gain(2 * u, coins(200))), needTailPmf)
                    }
                    else -> gain(0)
                }
                result.copy(time = result.time + 4.0)
            }
        }
        return v.copy(hasRoute = true)
    }

    private fun traceRoute(startId: Long, startPos: Position): List<LabyrinthMapNode> {
        val route = mutableListOf<LabyrinthMapNode>()
        var curId: Long? = startId
        var curPos: Position? = startPos
        var curMode = 0
        while (curId != null && curId >= 0L && curPos != null) {
            route += graph.nodes.getValue(curId)
            val (_, key, mode) = normalizeNodeKey(curId, curPos, curMode)
            val nodeKey = NodeKey(curId, key, mode)
            contracted[nodeKey]?.let { seg ->
                for (i in 1 until seg.nodesInChain.size) {
                    route += graph.nodes.getValue(seg.nodesInChain[i])
                }
            }
            val ev = nodes.getValue(nodeKey)
            curId = ev.nextId.takeIf { it >= 0L }
            curPos = ev.nextPos
            curMode = if (ev.nextMode >= 0) ev.nextMode else mode
        }
        return route
    }

    private fun collectPolicyDistribution(startId: Long, startPos: Position): Map<Long, Double> {
        val memo = mutableMapOf<NodeKey, Map<Long, Double>>()
        fun mixPmf(parts: List<Pair<Double, Map<Long, Double>>>): Map<Long, Double> {
            if (parts.size == 1 && parts[0].first == 1.0) return parts[0].second
            val out = mutableMapOf<Long, Double>()
            for ((p, sub) in parts) {
                if (p <= 0) continue
                for ((pts, mass) in sub) out[pts] = out.getOrDefault(pts, 0.0) + p * mass
            }
            return out
        }
        lateinit var resolveDistFn: (Long, Position, Int) -> Map<Long, Double>
        fun nodeDist(id: Long, incoming: Position, inheritedMode: Int): Map<Long, Double> {
            val (by, key, mode) = normalizeNodeKey(id, incoming, inheritedMode)
            val nodeKey = NodeKey(id, key, mode)
            val basePmf = memo.getOrPut(nodeKey) {
                if (mode == RELATIVE_TAIL) {
                    requireNotNull(nodes.getValue(nodeKey).tailPmf)
                } else {
                    resolveDistFn(id, key, mode)
                }
            }
            return if (by == 0L) basePmf else shiftPmf(basePmf, nodes.getValue(nodeKey).clear, by)
        }
        fun afterDist(id: Long, pos: Position, mode: Int): Map<Long, Double> {
            val children = graph.children.getValue(id)
            if (children.isNotEmpty()) {
                val next = if (children.size == 1) children[0] else afterChoices.getValue(NodeKey(id, pos, mode))
                return nodeDist(next, pos, mode)
            }
            return if (id !in graph.clearEnds) mapOf(0L to 1.0) else mapOf(Math.floorDiv(pos.ticks, 100) to 1.0)
        }
        fun shopDist(id: Long, pos: Position, used: Int, mode: Int): Map<Long, Double> {
            val st = shopLookupState(id, pos, used, mode)
            val visitKey = VisitKey(id, st.effectivePos, used, st.effectiveMode)
            val decisions = shopChoices.getValue(visitKey)
            val pmf = mixPmf(decisions.map { d ->
                val sub = if (!d.refreshed) afterDist(id, d.bought, st.effectiveMode)
                else shopDist(id, d.bought.copy(gold = d.bought.gold - d.fee), used + 1, st.effectiveMode)
                d.prob to sub
            })
            return if (st.shiftBy == 0L) pmf else shiftPmf(pmf, visits.getValue(visitKey).clear, st.shiftBy)
        }
        fun eventDist(id: Long, stage: Int, pos: Position, mode: Int): Map<Long, Double> {
            val option = eventChoices[Triple(id, stage, pos)] ?: return afterDist(id, pos, mode)
            return mixPmf(eventBranches(pos, option).mapIndexed { i, (p, next) ->
                val branch = option.branches[i]
                p to (branch.nextEventId?.let { eventDist(id, it, next, mode) } ?: afterDist(id, next, mode))
            })
        }
        fun battleDist(id: Long, n: LabyrinthMapNode, pos: Position, mode: Int): Map<Long, Double> {
            val boss = n.blockType == Node.BOSS
            val ex = n.blockType == Node.EX_BATTLE
            val final = boss && n.area == 5
            val kind = if (boss) LabyrinthCombatKind.BOSS else if (ex) LabyrinthCombatKind.EX else LabyrinthCombatKind.NORMAL
            val effects = EnhancementEffects(enhancements, pos.assets.relics)
            val exam = n.questId?.let { BattleExam(it, n.area, boss, isEx = ex, maxTeams = if (boss) 3 else 1, isFinalBoss = final) }
            val canEstimate = state != null && pos.assets.concrete && pos.assets.roles.size >= 5 &&
                (state.currentArea == n.area || pos.assets.roles != currentRoles)
            val estimate = if (estimator != null && exam != null && canEstimate) estimates[exam to pos.copy(ticks = 0)] else null
            val fallbackP = when {
                boss -> if (state == null) config.openingBossWinProb else config.midRunBossWinProb
                ex -> if (state == null) config.openingExWinProb else config.midRunExWinProb
                else -> if (state == null) config.openingNormalWinProb else config.midRunNormalWinProb
            }
            val seconds = 54.0
            val p = estimate?.pPass ?: fallbackP
            fun payout(team: Int?, sec: Double?) = BattleIncomeRules.goldOnWin(kind, team, sec, final, effects)
            val outcomes = estimate?.outcomes?.takeIf { it.isNotEmpty() } ?: listOf(
                BattleOutcome(p, BattleOutcomeResult.WIN, 1, 1, null, seconds, payout(1, seconds),
                    timing.realElapsedSec(BattleOutcomeResult.WIN, 1, 90.0, seconds, 0.0)),
                BattleOutcome(1 - p, BattleOutcomeResult.WIPE, 1, null, null, null, 0,
                    timing.realElapsedSec(BattleOutcomeResult.WIPE, 1, 90.0, priorTeamsPlaySec = 0.0)))
            val winPts = if (boss) settings.bossPts else if (ex) settings.exPts else settings.normalPts
            val drops = when {
                final -> mapOf(0 to 1.0)
                boss -> bossDrops
                ex -> exDrops
                else -> normalDrops
            }
            fun attemptDist(start: Position, retry: Boolean): Map<Long, Double> =
                mixPmf(outcomes.filter { it.probability > 0 }.map { o ->
                    val sub = if (o.result == BattleOutcomeResult.WIN) {
                        val coins = o.goldEstimate ?: payout(o.winningTeamIndex, o.gameRemainingSec) ?: 0
                        mixPmf(drops.map { (steps, chance) ->
                            val base = if (steps >= 2 && (boss || ex)) settings.relicPts + (steps - 2) * settings.unitPts
                            else steps * settings.unitPts
                            chance to afterDist(id, reward(start, (winPts + base).toLong(), coins, !final), mode)
                        })
                    } else if (retry) {
                        attemptDist(start.copy(revive = false, reviveUsed = start.reviveUsed + 1), false)
                    } else mapOf(0L to 1.0)
                    o.probability to sub
                })
            return attemptDist(pos, pos.revive && !boss)
        }
        fun resolveDist(id: Long, pos: Position, mode: Int): Map<Long, Double> {
            contracted[NodeKey(id, pos, mode)]?.let { seg ->
                val parts = buildList {
                    for (o in seg.outcomes) {
                        add(o.prob to nodeDist(seg.anchorId, pos.copy(ticks = pos.ticks + o.deltaTicks, gold = pos.gold + o.deltaGold), mode))
                    }
                    if (seg.wipeProb > 0.0) add(seg.wipeProb to mapOf(0L to 1.0))
                }
                return mixPmf(parts)
            }
            val n = graph.nodes.getValue(id)
            val skip = n.blockId in resolved
            val scored = !skip && n.blockType !in listOf(Node.CLEAR, Node.UNKNOWN, Node.START)
            val base = if (!scored) 0L else blockBase(n, id)
            val entered = reward(pos, base)
            return when {
                n.blockType == Node.SHOP && (!skip || state?.openShop?.blockId == n.blockId) ->
                    shopDist(id, entered, state?.openShop?.takeIf { it.blockId == n.blockId }?.refreshesUsed ?: 0, mode)
                pendingEvent(n)?.let { it in events } == true -> eventDist(id, requireNotNull(pendingEvent(n)), entered, mode)
                !scored -> afterDist(id, entered, mode)
                n.blockType in listOf(Node.NORMAL_BATTLE, Node.EX_BATTLE, Node.BOSS) -> battleDist(id, n, entered, mode)
                else -> {
                    val u = settings.unitPts.toLong()
                    val r = settings.relicPts.toLong()
                    fun gain(base: Long, coins: Int = 0) = afterDist(id, reward(entered, base, coins, base != 0L), mode)
                    when (n.blockType) {
                        Node.LINK -> mixPmf(linkDrops.map { (count, p) -> p to gain(count * u) })
                        Node.RELIC -> mixPmf(relicDrops.map { (steps, p) -> p to gain(r + (steps - 2) * u) })
                        Node.EVENT -> {
                            fun coins(amount: Int) = if (40009 in pos.assets.relics) amount * 7 / 10 else amount
                            mixPmf(listOf(.25 to gain(0, coins(1500)), .25 to gain(0, coins(2000)), .5 to gain(2 * u, coins(200))))
                        }
                        else -> gain(0)
                    }
                }
            }
        }
        resolveDistFn = ::resolveDist
        return nodeDist(startId, startPos, 0)
    }

    private fun pendingEvent(n: LabyrinthMapNode): Int? =
        state?.pendingEventId?.takeIf { n.blockType == Node.EVENT && n.blockId == state.cursorBlockId }

    /** Convert each realized branch back into the same wallet/asset/score state as map nodes. */
    private fun eventBranches(pos: Position, option: EventOptionSpec): List<Pair<Double, Position>> {
        val s = requireNotNull(state).copy(ownedCharacterIds = pos.assets.roles, relicIds = pos.assets.relics,
            markStacks = pos.assets.marks, reviveUsed = pos.reviveUsed, reviveAvailable = pos.revive,
            confirmedPts = pos.ticks / 100, scoreRemainder = (pos.ticks % 100).toInt(), alphaRupee = pos.gold)
        return option.branches.map { branch ->
            val next = applyEventBranch(s, option.conditionValue, branch, settings)
            val assets = Assets(next.ownedCharacterIds, next.relicIds,
                pos.assets.concrete && branch.newUnits == 0 && branch.newRelics == 0, next.markStacks)
            branch.probability to Position(next.confirmedPts * 100 + next.scoreRemainder, requireNotNull(next.alphaRupee),
                next.reviveAvailable, assets, next.reviveUsed)
        }
    }

    private val events by lazy { officialEventTree(config.midRunNormalWinProb, config.midRunExWinProb, 40009 in currentRelics.orEmpty()) }
    private fun event(id: Long, stage: Int, pos: Position, mode: Int): Eval {
        checkStep()
        var best: Eval? = null
        var bestOption: EventOptionSpec? = null
        for (option in events.getValue(stage).filter { it.conditionValue <= pos.gold }) {
            val branches = eventBranches(pos, option).mapIndexed { i, (p, next) ->
                val branch = option.branches[i]
                val v = branch.nextEventId?.let { event(id, it, next, mode) } ?: after(id, next, needTailPmf = false, mode = mode)
                p to v.copy(time = v.time + option.timeSec + branch.elapsedSec)
            }
            val v = mix(branches, computeTailPmf = false)
            if (best == null || better(v, best)) {
                best = v
                bestOption = option
            }
        }
        if (collectDistribution && bestOption != null) {
            eventChoices[Triple(id, stage, pos)] = bestOption
        }
        return best ?: after(id, pos, needTailPmf = false, mode = mode)
    }

    private fun eventSupport(stage: Int, pos: Position): List<Position> =
        events.getValue(stage).filter { it.conditionValue <= pos.gold }.flatMap { option ->
            eventBranches(pos, option).flatMapIndexed { i, (_, next) ->
                option.branches[i].nextEventId?.let { eventSupport(it, next) } ?: listOf(next)
            }
        }.ifEmpty { listOf(pos) }

    private fun battle(id: Long, n: LabyrinthMapNode, pos: Position, needTailPmf: Boolean, mode: Int): Eval {
        val boss = n.blockType == Node.BOSS
        val ex = n.blockType == Node.EX_BATTLE
        val final = boss && n.area == 5
        val kind = if (boss) LabyrinthCombatKind.BOSS else if (ex) LabyrinthCombatKind.EX else LabyrinthCombatKind.NORMAL
        val effects = EnhancementEffects(enhancements, pos.assets.relics)
        val exam = n.questId?.let { BattleExam(it, n.area, boss, isEx = ex, maxTeams = if (boss) 3 else 1, isFinalBoss = final) }
        val canEstimate = state != null && pos.assets.concrete && pos.assets.roles.size >= 5 &&
            (state.currentArea == n.area || pos.assets.roles != currentRoles)
        val estimate = if (estimator != null && exam != null && canEstimate) {
            val key = exam to pos.copy(ticks = 0)
            if (key !in estimates) estimates[key] = estimator.estimate(requireNotNull(state).copy(
                currentArea = n.area, ownedCharacterIds = pos.assets.roles, relicIds = pos.assets.relics,
                alphaRupee = pos.gold, enhanceNodeIds = enhancements, reviveAvailable = pos.revive, reviveUsed = pos.reviveUsed, markStacks = pos.assets.marks), exam)
            estimates[key]?.also { usedModel = true }
        } else null
        val fallbackP = when {
            boss -> if (state == null) config.openingBossWinProb else config.midRunBossWinProb
            ex -> if (state == null) config.openingExWinProb else config.midRunExWinProb
            else -> if (state == null) config.openingNormalWinProb else config.midRunNormalWinProb
        }
        val seconds = 54.0
        val p = estimate?.pPass ?: fallbackP
        fun payout(team: Int?, sec: Double?) = BattleIncomeRules.goldOnWin(kind, team, sec, final, effects)
        val outcomes = estimate?.outcomes?.takeIf { it.isNotEmpty() } ?: listOf(
            BattleOutcome(p, BattleOutcomeResult.WIN, 1, 1, null, seconds, payout(1, seconds),
                timing.realElapsedSec(BattleOutcomeResult.WIN, 1, 90.0, seconds, 0.0)),
            BattleOutcome(1-p, BattleOutcomeResult.WIPE, 1, null, null, null, 0,
                timing.realElapsedSec(BattleOutcomeResult.WIPE, 1, 90.0, priorTeamsPlaySec = 0.0)))
        val winPts = if (boss) settings.bossPts else if (ex) settings.exPts else settings.normalPts
        // Anonymous drops can add collection score, but do not provide an identity for inference.
        val drops = when {
            final -> mapOf(0 to 1.0)
            boss -> bossDrops
            ex -> exDrops
            else -> normalDrops
        }
        fun attempt(start: Position, retry: Boolean): Eval {
            val branches = outcomes.filter { it.probability > 0 }.map { o ->
                val result = if (o.result == BattleOutcomeResult.WIN) {
                    val coins = o.goldEstimate ?: payout(o.winningTeamIndex, o.gameRemainingSec) ?: 0
                    mix(drops.map { (steps, chance) ->
                        val base = if (steps >= 2 && (boss || ex)) settings.relicPts + (steps - 2) * settings.unitPts
                            else steps * settings.unitPts
                        chance to after(id, reward(start, (winPts + base).toLong(), coins, !final), needTailPmf, mode)
                    }, needTailPmf)
                } else if (retry) {
                    val again = attempt(start.copy(revive = false, reviveUsed = start.reviveUsed + 1), false)
                    again.copy(time = again.time + (estimate?.retryOverheadSec ?: timing.retrySec))
                } else if (needTailPmf) wipeWithPmf else wipe
                o.probability to result.copy(time = result.time + o.realElapsedSec)
            }
            return mix(branches, needTailPmf)
        }
        return attempt(pos, pos.revive && !boss)
    }
}

/** Reuse the same route memo across all candidate wallets and assets from the open shelf. */
internal fun officialShopContinuation(
    planning: LabyrinthRunPlanningContext,
    state: PlanningState,
    config: ScoreTargetGateConfig,
    maxStates: Int = DEFAULT_MAX_DP_STATES,
    checkCancelled: (() -> Unit)? = null,
    refreshAllowedInArea: (area: Int, used: Int) -> Boolean,
): ((ShopExitState) -> ShopContinuation)? {
    val graph = planning.remainingGraph ?: return null
    val block = planning.openShop?.blockId ?: planning.cursorBlockId ?: return null
    val id = graph.starts.singleOrNull { graph.nodes.getValue(it).blockId == block } ?: return null
    val node = graph.nodes.getValue(id)
    if (node.blockType != Node.SHOP) return null
    val settings = planning.scoreSettings
    val shelves = planning.regularShopShelfModel ?: ShopShelfModel.forOwnedRelics(planning.observedRelicIds)
    val alternatives = enhancementAlternatives(planning.enhanceNodeIds, state).map { ids ->
        val openingRelics = OpeningEconomy.from(planning.guildId, ids).relicIds
        openingRelics to OfficialRouteSolver(graph, settings, planning.difficulty, planning.targetScore, config,
            state.copy(openShop = null), ids, planning.passEstimator, shelves,
            emptySet(), refreshAllowedInArea, floorSpecificShelves = true,
            maxStates = maxStates, checkCancelled = checkCancelled, collectDistribution = false)
    }
    val blockPts = if (block in planning.confirmedBlockIds) 0 else settings.blockPts.getValue(node.area)
    val areaPts = if (id in graph.areaEnds && node.area !in state.confirmedAreaIds)
        settings.areaClearPts.getValue(node.area) else 0
    return { exit ->
        val forecasts = alternatives.map { (openingRelics, solver) ->
            val relics = exit.relics + openingRelics
            val inferredPts = (openingRelics - exit.relics).size.toLong() * settings.relicPts
            val newTicks = (blockPts.toLong() + areaPts + inferredPts) * solver.rate
            solver.continueAfterShop(id, Position(exit.scoreTicks + newTicks, exit.gold,
                exit.reviveAvailable || canInferRevive(state, relics),
                Assets(exit.roles, relics, exit.concreteAssets, exit.marks), state.reviveUsed))
        }
        // As in the route evaluator, missing enhancement ownership has no calibrated prior.
        val forecast = forecasts.minBy {
            if (planning.targetScore > 0) it.hit - config.lambdaRate * it.time else it.score
        }
        ShopContinuation(forecast.score, forecast.hit, forecast.time, alternatives.any { (_, solver) -> solver.usedModel })
    }
}

/** Reused when a preview, reroll gate and route witness request the same immutable graph. */
private data class OpeningKey(val nodes: Map<Long, LabyrinthMapNode>, val edges: Map<Long, List<Long>>,
    val starts: List<Long>, val ends: Set<Long>, val clear: Set<Long>, val settings: ScoreSettings,
    val difficulty: Int, val gold: Int, val ticks: Long, val discount: Int, val boost: Boolean,
    val reducedIncome: Boolean, val revive: Boolean, val target: Long, val config: ScoreTargetGateConfig,
    val includeDistribution: Boolean = true)

private val openingResults = object : LinkedHashMap<OpeningKey, RouteDpResult>(64, .75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<OpeningKey, RouteDpResult>?) = size > 64
}

fun evaluateOfficialScoreRoute(
    graph: RouteGraph, difficulty: Int, settings: ScoreSettings = ScoreSettings.currentOfficial(),
    guildId: Int = 0, enhanceNodeIds: Set<Int>? = null, planningState: PlanningState? = null,
    passEstimator: BattlePassEstimator? = null, config: ScoreTargetGateConfig = ScoreTargetGateConfig(),
    initialGold: Int? = null, zeroRewardNodeIds: Set<Long> = emptySet(), confirmedPts: Long = 0L,
    scoreRemainder: Int = 0, shelfModel: ShopShelfModel? = null, targetScore: Long = 0,
    maxStates: Int = DEFAULT_MAX_DP_STATES,
    checkCancelled: (() -> Unit)? = null,
    allowCeilingShortCircuit: Boolean = false,
    includeDistribution: Boolean = true,
): OfficialScoreRouteEval {
    val state = planningState
    val known = state?.enhanceNodeIds ?: enhanceNodeIds
    val alternatives = enhancementAlternatives(known, state)
    var model = false
    var confirmed = Long.MAX_VALUE
    val results = mutableListOf<RouteDpResult>()
    val projections = mutableListOf<RouteDpResult>()
    data class EconomyKey(val position: Position, val discount: Boolean, val boost: Boolean, val modelNodes: Set<Int>?)
    val evaluated = mutableMapOf<EconomyKey, RouteDpResult>()
    val officialShelves = ShopShelfModel.forOwnedRelics(state?.relicIds.orEmpty())
    val shelves = shelfModel ?: officialShelves
    val supports = state?.walletEvidence?.enhancementBalances.orEmpty().takeIf { support ->
        alternatives.any { OpeningEconomy.mask(it) in support }
    }.orEmpty()

    fun newSolver(ids: Set<Int>) = OfficialRouteSolver(
        graph, settings, difficulty, targetScore, config, state, ids, passEstimator, shelves, zeroRewardNodeIds,
        useOfficialShelfSupport = shelves === officialShelves, maxStates = maxStates,
        checkCancelled = checkCancelled, collectDistribution = includeDistribution,
    )

    data class BalancePlan(
        val gold: Int,
        val pos: Position,
        val key: OpeningKey?,
        val economics: EconomyKey,
        val ids: Set<Int>,
        var cached: RouteDpResult?,
        var ceilingBound: Long? = null,
    )
    data class AlternativePlan(
        val masses: Map<Int, Double>?,
        val balances: List<BalancePlan>,
    )

    val plans = mutableListOf<AlternativePlan>()
    for (ids in alternatives) {
        val supported = supports[OpeningEconomy.mask(ids)]
        if (supports.isNotEmpty() && supported == null) continue
        val opening = OpeningEconomy.from(state?.guildId ?: guildId, ids)
        val assets = Assets(state?.ownedCharacterIds.orEmpty().mapTo(sortedSetOf(), ::canonicalLabyrinthRoleId),
            state?.relicIds.orEmpty() + opening.relicIds, true, state?.markStacks.orEmpty())
        val inferredRelics = if (state == null) 0 else (opening.relicIds - state.relicIds).size
        val startTicks = if (state != null || confirmedPts != 0L || scoreRemainder != 0)
            confirmedPts * 100 + scoreRemainder + inferredRelics.toLong() * settings.relicPts * settings.scoreRates.getValue(difficulty) else
            (5L * settings.unitPts + (if (31 in ids) 2 else 1) * settings.relicPts) * settings.scoreRates.getValue(difficulty)
        confirmed = minOf(confirmed, startTicks / 100)
        val evidence = state?.walletEvidence
        val exact = initialGold ?: state?.alphaRupee
        val masses = evidence?.masses?.filter { (gold, p) -> p > 0 && (supported == null || gold in supported) }
            ?.takeIf { exact == null && it.isNotEmpty() }
        val balances = (masses?.keys?.toList() ?: listOfNotNull(exact)).ifEmpty {
            listOfNotNull(supported?.first ?: evidence?.minBalance, supported?.last ?: evidence?.maxBalance).distinct().ifEmpty { listOf(opening.gold) }
        }
        val balancePlans = balances.map { gold ->
            val revive = state?.reviveAvailable == true || canInferRevive(state, assets.relics)
            val pos = Position(startTicks, gold, revive, assets, state?.reviveUsed ?: 0)
            val key = if (state == null && zeroRewardNodeIds.isEmpty() && shelfModel == null)
                OpeningKey(graph.nodes, graph.children, graph.starts, graph.areaEnds, graph.clearEnds, settings,
                    difficulty, gold, startTicks, (if (21 in ids) 25 else 0) + (if (40003 in assets.relics) 10 else 0), 41 in ids,
                    40009 in assets.relics, pos.revive, targetScore, config, includeDistribution) else null
            val economics = EconomyKey(pos, 21 in ids, 41 in ids, ids.takeIf { passEstimator != null })
            val cached = evaluated[economics] ?: key?.let { k ->
                synchronized(openingResults) {
                    openingResults[k] ?: if (!includeDistribution) openingResults[k.copy(includeDistribution = true)] else null
                }
            }
            BalancePlan(gold, pos, key, economics, ids, cached, cached?.hardUpperBound)
        }
        plans += AlternativePlan(masses, balancePlans)
    }

    val buckets = scoreGcd(settings, difficulty).toDouble()
    var fullCeiling: Long? = null
    if (allowCeilingShortCircuit && targetScore > 0L) {
        val ceilingCache = mutableMapOf<EconomyKey, Long>()
        var maxBound = 0L
        for (plan in plans) {
            for (bp in plan.balances) {
                if (Thread.currentThread().isInterrupted) throw CancellationException("路线规划已取消")
                checkCancelled?.invoke()
                val bound = bp.ceilingBound ?: ceilingCache.getOrPut(bp.economics) {
                    newSolver(bp.ids).ceiling(bp.pos)
                }
                bp.ceilingBound = bound
                maxBound = maxOf(maxBound, bound)
            }
        }
        fullCeiling = maxBound
        if (maxBound < targetScore) {
            for (plan in plans) {
                val conditional = mutableMapOf<Int, RouteDpResult>()
                for (bp in plan.balances) {
                    val result = bp.cached ?: RouteDpResult(
                        emptyList(), emptyMap(), 0.0, 0.0, 0.0, 0.0,
                        requireNotNull(bp.ceilingBound), 300, buckets, emptyMap(),
                    )
                    conditional[bp.gold] = result
                    results += result
                }
                if (plan.masses == null) projections += conditional.values else {
                    val total = plan.masses.values.sum()
                    val weights = conditional.map { (gold, result) -> plan.masses.getValue(gold) / total to result }
                    projections += weights.maxBy { it.first }.second.copy(
                        scoreDistribution = emptyMap(),
                        expectedScore = weights.sumOf { it.first * it.second.expectedScore },
                        expectedTimeSec = weights.sumOf { it.first * it.second.expectedTimeSec },
                        probReachTarget = weights.sumOf { it.first * it.second.probReachTarget },
                        clearProb = weights.sumOf { it.first * it.second.clearProb },
                    )
                }
            }
            val low = projections.minBy { it.probReachTarget - config.lambdaRate * it.expectedTimeSec }
            return OfficialScoreRouteEval(low.copy(hardUpperBound = maxBound), model, confirmed, results)
        }
    }

    for (plan in plans) {
        val conditional = mutableMapOf<Int, RouteDpResult>()
        for (bp in plan.balances) {
            if (Thread.currentThread().isInterrupted) throw CancellationException("路线规划已取消")
            checkCancelled?.invoke()
            val cached = bp.cached ?: evaluated[bp.economics] ?: bp.key?.let { k ->
                synchronized(openingResults) {
                    openingResults[k] ?: if (!includeDistribution) openingResults[k.copy(includeDistribution = true)] else null
                }
            }
            if (cached != null) {
                conditional[bp.gold] = cached
                results += cached
                continue
            }
            val policy = newSolver(bp.ids)
            val bound = bp.ceilingBound ?: policy.ceiling(bp.pos)
            val v = withKnownCeiling(fullCeiling) { policy.start(bp.pos) }
            model = model || policy.usedModel
            val result = RouteDpResult(v.route, v.distribution, v.score, v.clear, v.hit, v.time,
                bound, 300, buckets, emptyMap())
            conditional[bp.gold] = result
            results += result
            evaluated[bp.economics] = result
            if (bp.key != null) synchronized(openingResults) { openingResults[bp.key] = result }
        }
        if (plan.masses == null) projections += conditional.values else {
            val total = plan.masses.values.sum()
            val weights = conditional.map { (gold, result) -> plan.masses.getValue(gold) / total to result }
            val pmf = mutableMapOf<Long, Double>()
            if (includeDistribution) {
                for ((p, route) in weights) for ((pts, mass) in route.scoreDistribution)
                    pmf[pts] = pmf.getOrDefault(pts, 0.0) + p * mass
            }
            projections += weights.maxBy { it.first }.second.copy(scoreDistribution = pmf,
                expectedScore = weights.sumOf { it.first * it.second.expectedScore },
                expectedTimeSec = weights.sumOf { it.first * it.second.expectedTimeSec },
                probReachTarget = weights.sumOf { it.first * it.second.probReachTarget },
                clearProb = weights.sumOf { it.first * it.second.clearProb })
        }
    }
    // Missing ownership has no calibrated prior. Report the conservative policy projection and
    // test the gate across supported alternatives, keeping the largest feasible ceiling.
    fun objective(v: RouteDpResult) = if (targetScore > 0) v.probReachTarget - config.lambdaRate * v.expectedTimeSec else v.expectedScore
    val low = projections.minBy(::objective)
    val bound = results.maxOf { it.hardUpperBound }
    // At the first actionable fork all still-hidden scenarios must select the same exit.
    // A shop shelf, battle result or collection opens a new observation/decision epoch.
    if (results.size > 1) {
        var parent: Long? = null
        var exits = graph.starts
        var depth = 0
        while (exits.size == 1) {
            val id = exits.single()
            val n = graph.nodes.getValue(id)
            if (n.blockId == state?.openShop?.blockId || (n.blockType == Node.EVENT && state?.pendingEventId != null) ||
                (n.blockId !in zeroRewardNodeIds && n.blockType !in listOf(Node.START, Node.UNKNOWN, Node.CLEAR))) break
            parent = id
            exits = graph.children.getValue(id)
            depth++
        }
        if (exits.size > 1 && results.map { it.bestRoute.getOrNull(depth)?.blockId }.distinct().size > 1) {
            val common = exits.map { exit ->
                val choices = listOf(exit)
                val restricted = RouteGraph(graph.nodes, parent?.let { graph.children + (it to choices) } ?: graph.children,
                    if (parent == null) choices else graph.starts, graph.order, graph.areaEnds, graph.clearEnds)
                withKnownCeiling(bound) {
                    evaluateOfficialScoreRoute(restricted, difficulty, settings, guildId, enhanceNodeIds, state, passEstimator,
                        config, initialGold, zeroRewardNodeIds, confirmedPts, scoreRemainder, shelfModel, targetScore,
                        maxStates, checkCancelled, allowCeilingShortCircuit, includeDistribution)
                }
            }.maxWith(compareBy<OfficialScoreRouteEval> { objective(it.dp) }.thenBy { it.dp.expectedScore })
            return common.copy(dp = common.dp.copy(hardUpperBound = bound),
                alternatives = common.alternatives.zip(results) { chosen, legal -> chosen.copy(hardUpperBound = legal.hardUpperBound) })
        }
    }
    return OfficialScoreRouteEval(low.copy(hardUpperBound = bound), model, confirmed, results)
}

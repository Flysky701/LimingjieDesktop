package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.labyrinth.kernel.strategy.BATTLE_MODEL_GOLD_CAP
import com.landosol.toolbox.labyrinth.LabyrinthCombatKind
import com.landosol.toolbox.labyrinth.canonicalLabyrinthRoleId
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeoutException
import java.util.concurrent.TimeUnit

internal class OfficialRouteSolverBudgetExceededException(
    val states: Int,
    val budget: Int,
    val nodeStates: Int = states,
    val visitStates: Int = 0,
    val resource: String = "状态",
) : RuntimeException("官方高分路线规划${resource}超过安全上限（$states > $budget，nodes=$nodeStates，visits=$visitStates）") {
    var hardUpperBound: Long? = null
}

internal fun checkPlanningCancellation(checkCancelled: (() -> Unit)? = null) {
    if (Thread.currentThread().isInterrupted) throw CancellationException("规划已取消")
    checkCancelled?.invoke()
    com.landosol.toolbox.labyrinth.concurrent.LabyrinthFourThreadRuntime.checkpoint()
}

internal const val SHOP_PLANNING_TIMEOUT_MS = 3_000L
internal const val SHOP_MODEL_ESTIMATE_LIMIT = 64

internal fun quantizePlanningGold(gold: Int): Int = gold.coerceIn(0, BATTLE_MODEL_GOLD_CAP) / 500 * 500

class PlanningBudget internal constructor(
    val limit: Int,
    val checkCancelled: (() -> Unit)? = null,
    private val modelLimit: Int = Int.MAX_VALUE,
    private val scope: String = "官方高分规划",
) {
    @Volatile var estimates = 0
        private set

    fun reserveEstimate() {
        reserve()
        if (++estimates > modelLimit) {
            exceeded(estimates, modelLimit, resource = "模型估算")
        }
    }

    fun metered(estimator: BattlePassEstimator) = object : SeedAwareBattlePassEstimator {
        override val supportsUnknownNormal = estimator.supportsUnknownNormal
        override fun estimate(state: PlanningState, exam: BattleExam, seedTeams: List<List<Int>>): PassEstimate? {
            reserveEstimate()
            return if (estimator is SeedAwareBattlePassEstimator) estimator.estimate(state, exam, seedTeams)
                else estimator.estimate(state, exam)
        }
    }

    internal companion object {
        fun forShop(limit: Int, nanoTime: (() -> Long)?, cancelled: (() -> Unit)?, modelLimit: Int = SHOP_MODEL_ESTIMATE_LIMIT): PlanningBudget {
            if (nanoTime == null) return PlanningBudget(limit, cancelled, modelLimit)
            val start = nanoTime()
            return PlanningBudget(limit, {
                cancelled?.invoke()
                if (nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(SHOP_PLANNING_TIMEOUT_MS)) {
                    throw TimeoutException("整店规划超过 ${SHOP_PLANNING_TIMEOUT_MS}ms")
                }
            }, modelLimit)
        }
    }

    @Volatile var used = 0
        private set
    private var nodeStates = 0
    private var shopVisits = 0

    internal fun reserveRouteState(visit: Boolean) {
        if (visit) shopVisits++ else nodeStates++
        reserve()
    }

    fun reserve(count: Int = 1, nodes: Int = nodeStates, visits: Int = shopVisits) {
        checkPlanningCancellation(checkCancelled)
        used += count
        if (used > limit) exceeded(used, limit, nodes, visits)
    }

    internal fun exceeded(count: Int, limit: Int, nodes: Int = nodeStates, visits: Int = shopVisits, resource: String = "状态"): Nothing {
        val error = OfficialRouteSolverBudgetExceededException(count, limit, nodes, visits, resource)
        AppLogger.w("PathB", "$scope，${error.message}")
        throw error
    }
}

internal val OfficialRouteSolverBudgetExceededException.degradationReason: String
    get() = if (resource == "状态") "超预算降级（$states/$budget）" else "${resource}超预算降级（$states/$budget）"

internal fun OfficialRouteSolverBudgetExceededException.degradation(scope: String): String =
    degradationReason.also { com.landosol.toolbox.core.logging.AppLogger.w("PathB", "$scope：$it", this) }

internal const val DEFAULT_MAX_DP_STATES = 600_000
internal const val DEFAULT_MAX_CEILING_FRONTIER_SIZE = 50_000

data class OfficialScoreRouteEval(
    val dp: RouteDpResult, val usedModel: Boolean, val confirmedPts: Long,
    val alternatives: List<RouteDpResult> = emptyList(),
)

private data class Assets(val roles: Set<String>, val relics: Set<Int>, val concrete: Boolean,
    val marks: Map<com.landosol.toolbox.labyrinth.LabyrinthRelicMark, Int> = emptyMap()) {
    // Many wallet positions share these immutable sets. Hash them once per asset snapshot.
    private val hash = 31 * (31 * (31 * roles.hashCode() + relics.hashCode()) + concrete.hashCode()) + marks.hashCode()
    override fun hashCode(): Int = hash
}
private fun Set<Int>.hasCoinBattleRelic() = 50003 in this || 50009 in this

private data class Position(val ticks: Long, val gold: Int, val revive: Boolean, val assets: Assets, val reviveUsed: Int = 0)
private data class FeasibleCeiling(val score: Long, val route: List<LabyrinthMapNode>)
private class CeilingPath(val node: LabyrinthMapNode, val parent: CeilingPath?)
private data class Action(val price: Int, val base: Long, val assets: Assets, val seconds: Double)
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
    val usedModel: Boolean = false,
    val reachesClear: Boolean = clear > 0.0,
)
private data class WeightedEval(val massProb: Double, val scoreProb: Double, val eval: Eval)
private data class ShopDecision(val prob: Double, val bought: Position, val refreshed: Boolean, val fee: Int)
internal fun ScoreSettings.nodeDropBase(type: Int, final: Boolean = false): Long = when (type) {
    Node.NORMAL_BATTLE -> unitPts.toLong()
    Node.EX_BATTLE -> unitPts.toLong() + relicPts
    Node.BOSS -> if (final) 0L else 2L * unitPts + relicPts
    Node.LINK -> 3L * unitPts
    Node.RELIC -> relicPts.toLong()
    else -> 0L
}

private fun evalOrder(): Comparator<Eval> = Comparator { a, b ->
    val scoreDiff = a.score - b.score
    if (kotlin.math.abs(scoreDiff) > 1e-9) return@Comparator scoreDiff.compareTo(0.0)
    val hitDiff = a.hit - b.hit
    if (kotlin.math.abs(hitDiff) > 1e-9) return@Comparator hitDiff.compareTo(0.0)
    val timeDiff = b.time - a.time
    if (kotlin.math.abs(timeDiff) > 1e-9) return@Comparator timeDiff.compareTo(0.0)
    0
}

private fun pendingOpeningRandomRelic(state: PlanningState, opening: Set<Int>): Int =
    if (50005 in opening && !(state.openingRandomRelicObserved ?: state.relicIds.any { it in 10_000..19_999 })) 1 else 0

private val wipe = Eval(0.0, 0.0, 0.0, 0.0, reachesClear = false)
private val wipeWithPmf = Eval(0.0, 0.0, 0.0, 0.0, tailPmf = mapOf(0L to 1.0), reachesClear = false)
// Whole points are relative throughout this decision-free suffix. Only its caller knows the absolute score.
private const val RELATIVE_TAIL = 3

private fun enhancementAlternatives(known: Set<Int>?, state: PlanningState?): List<Set<Int>> =
    OpeningEconomy.alternatives(known).filter { ids ->
        state == null || known != null || ((!state.enhanceNode21 || 21 in ids) &&
            (state.relicIds.none { it in 50001..50010 } || 31 in ids))
    }

private fun canInferRevive(state: PlanningState?, relics: Set<Int>): Boolean =
    REVIVE_RELIC_ID in relics && (state == null || (state.reviveUsed == 0 && REVIVE_RELIC_ID !in state.relicIds))

private fun mix(values: List<Pair<Double, Eval>>, computeTailPmf: Boolean = false): Eval =
    mixWeighted(values.map { WeightedEval(it.first, it.first, it.second) }, computeTailPmf)

private fun mixWeighted(values: List<WeightedEval>, computeTailPmf: Boolean = false): Eval {
    if (values.size == 1 && values[0].massProb == 1.0 && values[0].scoreProb == 1.0) return values[0].eval
    var score = 0.0
    var hit = 0.0
    var clear = 0.0
    var time = 0.0
    var weight = -1.0
    var nextId = -1L
    var nextPos: Position? = null
    var nextMode = -1
    var hasRoute = false
    var usedModel = false
    var reachesClear = false
    for ((mp, sp, v) in values) {
        if (sp > 0.0) {
            score += sp * v.score
            if (v.usedModel) usedModel = true
            if (v.reachesClear) reachesClear = true
        }
        if (mp > 0.0) {
            hit += mp * v.hit
            clear += mp * v.clear
            time += mp * v.time
            if (v.usedModel) usedModel = true
            if (v.reachesClear) reachesClear = true
        }
        val routeWeight = if (mp > 0.0 && v.clear > 0.0) mp * v.clear else if (sp > 0.0 && v.reachesClear) sp * 1e-12 else -1.0
        if (v.hasRoute && (mp > 0.0 || sp > 0.0) && routeWeight > weight) {
            nextId = v.nextId
            nextPos = v.nextPos
            nextMode = v.nextMode
            hasRoute = true
            weight = routeWeight
        }
    }
    val pmf = if (!computeTailPmf) null else {
        val merged = mutableMapOf<Long, Double>()
        for ((mp, _, v) in values) {
            if (mp <= 0.0) continue
            for ((points, mass) in requireNotNull(v.tailPmf)) {
                merged[points] = merged.getOrDefault(points, 0.0) + mp * mass
            }
        }
        merged
    }
    return Eval(score, hit, clear, time, nextId, nextPos, hasRoute, pmf, nextMode, usedModel, reachesClear)
}

/** A shelf is observed before choosing a basket. Only baskets with the same future assets and
 * no advantage in collection, remaining coins or purchase time can be discarded. */
private class ShopBaskets(val settings: ScoreSettings, val discount: ShopDiscountModel, val policy: ShopPlanningPolicy) {
    private val cache = mutableMapOf<Triple<List<ShopItem>, Assets, Boolean>, List<Action>>()
    fun on(shelf: List<ShopItem>, owned: Assets, keepAllRoles: Boolean = false): List<Action> = cache.getOrPut(Triple(shelf, owned, keepAllRoles)) {
        fun prune(values: List<Action>): List<Action> = values.groupBy(Action::assets).values.flatMap { alternatives ->
            val kept = mutableListOf<Action>()
            for (basket in alternatives.sortedWith(compareBy<Action> { it.price }.thenByDescending { it.base }.thenBy { it.seconds })) {
                if (kept.none { it.base >= basket.base && it.seconds <= basket.seconds }) kept += basket
            }
            kept
        }
        val choiceSlots = shelf.count { it.choicePool.isNotEmpty() || it.characterId != null }
        var baskets = listOf(Action(0, 0, owned, 0.0))
        for (item in shelf.sortedByDescending { it.relicId == 40003 }) {
            baskets = prune(baskets + baskets.flatMap { prior ->
                val assets = prior.assets
                val price = if (!discount.relic40003 && 40003 in assets.relics)
                    // A cheaper displayed offer can be taken before buying 40003.
                    minOf(item.observedPrice ?: Int.MAX_VALUE, discount.copy(relic40003 = true).price(item.basePrice))
                else item.observedPrice ?: discount.price(item.basePrice)
                val roles = if (item.choicePool.isEmpty()) listOf(item.characterId?.let(::canonicalLabyrinthRoleId))
                    else item.choicePool.map(::canonicalLabyrinthRoleId).distinct().filterNot(assets.roles::contains)
                        .let { pool -> if (keepAllRoles || pool.size <= choiceSlots) pool else pool.sortedBy { it == "1047" }.take(choiceSlots) }
                roles.map { role ->
                    val relic = item.relicId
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
                        (if (item.isRelic) settings.relicPts else settings.unitPts), after, prior.seconds + policy.purchaseTime(item))
                }
            })
        }
        if (keepAllRoles || choiceSlots == 0) baskets else prune(baskets.map { action ->
            val extra = action.assets.roles - owned.roles
            if (extra.isEmpty() || extra == setOf("1047")) action else {
                val keptRoles = if ("1047" in extra) owned.roles + "1047" else owned.roles
                action.copy(assets = action.assets.copy(roles = keptRoles, concrete = false))
            }
        })
    }
}

private class OfficialRouteSolver(
    val graph: RouteGraph, val settings: ScoreSettings, val difficulty: Int, val target: Long,
    val config: ScoreTargetGateConfig, val state: PlanningState?, val enhancements: Set<Int>,
    val estimator: BattlePassEstimator?, val shelves: ShopShelfModel, val resolved: Set<Long>,
    private val area4Shelves: ShopShelfModel,
    private val maxStates: Int = DEFAULT_MAX_DP_STATES,
    private val checkCancelled: (() -> Unit)? = null,
    private val collectDistribution: Boolean = true,
    val budget: PlanningBudget = PlanningBudget(maxStates, checkCancelled),
    private val estimates: MutableMap<Pair<BattleExam, Position>, PassEstimate?> = mutableMapOf(),
    private val openingEconomy: OpeningEconomy? = null,
    private val unrestricted: OfficialRouteSolver? = null,
    private val baskets: MutableMap<ShopDiscountModel, ShopBaskets> = mutableMapOf(),
    eventPool: UnknownEventPool? = null,
) {
    // Forcing an opening prefix leaves every Bellman decision in the identical suffix intact.
    private val sharedSuffix = buildSet<Long> {
        if (unrestricted != null) for (id in graph.order.asReversed()) {
            val next = graph.children.getValue(id)
            if (next == unrestricted.graph.children[id] && next.all(::contains)) add(id)
        }
    }
    private var stepCounter = 0

    private fun checkStep(force: Boolean = false) {
        if (!force && (stepCounter++ and 0x3F) != 0) return
        checkPlanningCancellation(checkCancelled)
    }

    private val observedArea4 = (state?.openShop?.initialShelf ?: state?.openShop?.shelf)?.takeIf { it.isNotEmpty() }?.let(ShopShelfModel::forArea4)

    private fun shelvesAt(id: Long): ShopShelfModel {
        val node = graph.nodes.getValue(id)
        if (node.area != 4) return shelves
        return if (node.blockId == state?.openShop?.blockId) observedArea4 ?: area4Shelves else area4Shelves
    }

    // Both executable forecasts and feasible ceilings apply the Area 3-5 ban on 9,999g capstones (31006..35006).
    private fun executableShelf(id: Long, shelf: List<ShopItem>) =
        if (graph.nodes.getValue(id).area in 3..5 && shelf.any { it.bannedEconomicOffer })
            shelf.filterNot { it.bannedEconomicOffer } else shelf

    private fun canShop(n: LabyrinthMapNode, skip: Boolean) = config.shopPolicy.buyRelics &&
        n.blockType == Node.SHOP && (!skip || state?.openShop?.blockId == n.blockId)

    private fun refreshLimit(id: Long) = config.shopPolicy.refreshLimit(graph.nodes.getValue(id).area, settings)

    // A visible shelf remains available even if the configured limit has since been reduced.
    private fun remainingRounds(id: Long, used: Int) = used..maxOf(used, refreshLimit(id))

    private fun feeAt(id: Long, used: Int): Int? =
        settings.refreshFeeOrNull(used)?.takeIf { used < refreshLimit(id) }
    val rate = settings.scoreRates.getValue(difficulty)
    private val finalArea = if (difficulty == 1) 3 else 5
    private val currentRoles = state?.ownedCharacterIds.orEmpty().canonicalRoleIds()
    private val blocked = state?.canonicalBlockedCharacterIds.orEmpty()
    private fun combatRoles(roles: Set<String>) = if (blocked.isEmpty()) roles else roles - blocked
    private val currentCombatRoles = combatRoles(currentRoles)
    private val currentRelics = state?.let { it.relicIds + OpeningEconomy.from(it.guildId, enhancements).relicIds }
    private val cashNeeded = mutableSetOf<Long>().apply {
        for (id in graph.order.asReversed()) {
            val node = graph.nodes.getValue(id)
            if (canShop(node, node.blockId in resolved) || pendingEvent(node) != null || graph.children.getValue(id).any(::contains)) add(id)
        }
    }
    private val linear = mutableSetOf<Long>().apply {
        for (id in graph.order.asReversed()) {
            val children = graph.children.getValue(id)
            if (children.isEmpty() || (children.size == 1 && children.first() in this)) add(id)
        }
    }
    private val anonymousStock = listOfNotNull(shelves, area4Shelves.takeIf { graph.nodes.values.any { it.area == 4 && it.blockType == Node.SHOP } }).all { model ->
        model.shelves.all { (_, items) -> items.all { it.characterId == null && (it.relicId == null || it.relicId == 30001) && it.choicePool.isEmpty() } }
    } &&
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
        val score = if (v.reachesClear) v.score + by else 0.0
        if (mode != RELATIVE_TAIL) return if (by == 0L) v else v.copy(score = score)
        val pmf = shiftPmf(requireNotNull(v.tailPmf), v.clear, by)
        val hit = if (inheritedMode == 0) pmf.entries.sumOf { (pts, mass) -> if (pts >= target) mass else 0.0 } else v.hit
        return v.copy(score = score, hit = hit, tailPmf = pmf)
    }
    private data class NodeKey(val id: Long, val pos: Position, val mode: Int)
    private data class VisitKey(val id: Long, val pos: Position, val used: Int, val mode: Int)

    private data class SegmentOutcome(val deltaTicks: Long, val deltaGold: Int, val prob: Double, val clearProb: Double)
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

        fun getValue(key: K): Eval = entries.getValue(key)

        inline fun getOrCompute(key: K, compute: () -> Eval): Eval {
            entries[key]?.let { return it }
            // Charge the miss before recursion, including work shared with a forced route prefix.
            budget.reserveRouteState(this === visits)
            return compute().also { value ->
                value.tailPmf?.let { budget.reserve(it.size) }
                entries[key] = value
            }
        }
    }

    private val nodes = StateCache<NodeKey>()
    private val visits = StateCache<VisitKey>()
    private val afterChoices = mutableMapOf<NodeKey, Long>()
    private val shopChoices = mutableMapOf<VisitKey, List<ShopDecision>>()
    private val eventChoices = mutableMapOf<Triple<Long, Int, Position>, EventOptionSpec>()
    private val segments = mutableMapOf<Triple<Long, Boolean, Boolean>, Segment?>()
    private val openingBattleOutcomes = mutableMapOf<Int, List<BattleOutcome>>()
    private val shopThresholdTables = mutableMapOf<Pair<Long, ShopDiscountModel>, ShopThresholdTable>()
    private val ceilingMenus = mutableMapOf<Triple<Long, Boolean, Assets>, List<Action>>()
    private var lastCeilingStart: Position? = null
    private val lastCeilingPrefix = mutableListOf<Pair<Long, List<Position>>>()
    var usedModel = false
        private set

    private val unknownEvents = eventPool ?: UnknownEventPool(settings,
        if (state == null) config.openingExWinProb else config.midRunExWinProb, 41 in enhancements)
    private val hasPendingEvent: Set<Long>
    private val minClearTicks = mutableMapOf<Long, Long>()
    private val maxNonShopTicks: Map<Long, Long>
    private val maxAfterNonShopTicks: Map<Long, Long>
    private val maxNonShopGoldNo40009: Map<Long, Int>
    private val maxNonShopGoldWith40009: Map<Long, Int>
    private val maxAfterNonShopGoldNo40009: Map<Long, Int>
    private val maxAfterNonShopGoldWith40009: Map<Long, Int>
    private val maxAllShopBase: Map<Long, Long>
    private val maxAfterShopBase: Map<Long, Long>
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

        val unit = settings.unitPts.toLong()
        val relic = settings.relicPts.toLong()
        val effectsNo40009 = EnhancementEffects(enhancements, emptySet())
        val effectsWith40009 = EnhancementEffects(enhancements, setOf(40009))
        val simulatedMaxShelfBase = (shelves.shelves.asSequence().map { it.second } + shelves.feasibleShelves.asSequence())
            .maxOfOrNull { items ->
                items.filterNot { it.bannedEconomicOffer }
                    .sumOf { it.collectionCount.toLong() * (if (it.isRelic) relic else unit) }
            } ?: 0L
        val area4MaxShelfBase = listOfNotNull(area4Shelves, observedArea4).maxOf { model ->
            (model.shelves.asSequence().map { it.second } + model.feasibleShelves.asSequence()).maxOfOrNull { items ->
                items.filterNot { it.bannedEconomicOffer }
                    .sumOf { it.collectionCount.toLong() * (if (it.isRelic) relic else unit) }
            } ?: 0L
        }
        simulatedMaxShelfBaseVal = simulatedMaxShelfBase
        area4MaxShelfBaseVal = area4MaxShelfBase

        fun minCostPerPt(relic40003: Boolean): Double {
            val discount = ShopDiscountModel(21 in enhancements, relic40003)
            var minRatio = Double.POSITIVE_INFINITY
            val allShelves = sequence {
                yieldAll(shelves.shelves.asSequence().map { it.second })
                yieldAll(shelves.feasibleShelves.asSequence())
                yieldAll(area4Shelves.shelves.asSequence().map { it.second })
                yieldAll(area4Shelves.feasibleShelves.asSequence())
                state?.openShop?.shelf?.let { yield(it) }
            }
            for (shelf in allShelves) {
                for (item in shelf) {
                    if (item.collectionCount <= 0 || item.bannedEconomicOffer) continue
                    val itemBase = item.collectionCount.toDouble() * (if (item.isRelic) relic else unit)
                    val price = minOf(item.observedPrice ?: Int.MAX_VALUE, discount.price(item.basePrice)).toDouble()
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
                Node.NORMAL_BATTLE -> settings.normalPts + settings.nodeDropBase(n.blockType)
                Node.EX_BATTLE -> settings.exPts + settings.nodeDropBase(n.blockType)
                Node.BOSS -> settings.bossPts + settings.nodeDropBase(n.blockType, n.area == finalArea)
                Node.LINK, Node.RELIC -> settings.nodeDropBase(n.blockType)
                Node.EVENT -> unknownEvents.ceilingOutcomes(n.area, false, 2000).maxOf { it.base }
                else -> 0L
            }
            val selfTicks = baseTicks + extraBase * rate
            // Every clearing outcome receives these points, before any collection or shop spending.
            val winBase = if (!scored) 0 else when (n.blockType) {
                Node.NORMAL_BATTLE -> settings.normalPts
                Node.EX_BATTLE -> settings.exPts
                Node.BOSS -> settings.bossPts
                else -> 0
            }
            minClearTicks[id] = baseTicks + winBase.toLong() * rate + minChildClearTicks(id)
            // Keep pruning gold upper bounds synchronized with ceiling() (90s battles + ceilingOutcomes).
            val selfGoldNo40009 = if (!scored) 0 else when (n.blockType) {
                Node.NORMAL_BATTLE -> BattleIncomeRules.goldOnWin(LabyrinthCombatKind.NORMAL, 1, 90.0, false, effectsNo40009) ?: 0
                Node.EX_BATTLE -> BattleIncomeRules.goldOnWin(LabyrinthCombatKind.EX, 1, 90.0, false, effectsNo40009) ?: 0
                Node.BOSS -> BattleIncomeRules.goldOnWin(LabyrinthCombatKind.BOSS, 1, 90.0, n.area == finalArea, effectsNo40009) ?: 0
                Node.EVENT -> unknownEvents.ceilingOutcomes(n.area, false, 2000).maxOf { it.coins }.coerceAtLeast(0)
                else -> 0
            }
            val selfGoldWith40009 = if (!scored) 0 else when (n.blockType) {
                Node.NORMAL_BATTLE -> BattleIncomeRules.goldOnWin(LabyrinthCombatKind.NORMAL, 1, 90.0, false, effectsWith40009) ?: 0
                Node.EX_BATTLE -> BattleIncomeRules.goldOnWin(LabyrinthCombatKind.EX, 1, 90.0, false, effectsWith40009) ?: 0
                Node.BOSS -> BattleIncomeRules.goldOnWin(LabyrinthCombatKind.BOSS, 1, 90.0, n.area == finalArea, effectsWith40009) ?: 0
                Node.EVENT -> unknownEvents.ceilingOutcomes(n.area, true, 2000).maxOf { it.coins }.coerceAtLeast(0)
                else -> 0
            }
            val selfShopBase = if (canShop(n, skip)) {
                val open = state?.openShop?.takeIf { it.blockId == n.blockId }
                var totalShop = 0L
                for (used in remainingRounds(id, open?.refreshesUsed ?: 0)) {
                    val shelfBase = if (open != null && used == open.refreshesUsed && open.shelf != null) {
                        executableShelf(id, open.shelf).sumOf { it.collectionCount.toLong() * (if (it.isRelic) relic else unit) }
                    } else if (n.area == 4) area4MaxShelfBase else simulatedMaxShelfBase
                    totalShop += shelfBase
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
    }

    private fun maxShelfBaseAt(id: Long, used: Int): Long {
        val n = graph.nodes.getValue(id)
        val open = state?.openShop?.takeIf { it.blockId == n.blockId }
        val unit = settings.unitPts.toLong()
        val relic = settings.relicPts.toLong()
        if (open != null && used == open.refreshesUsed && open.shelf != null) {
            return executableShelf(id, open.shelf).sumOf { it.collectionCount.toLong() * (if (it.isRelic) relic else unit) }
        }
        return if (n.area == 4) area4MaxShelfBaseVal else simulatedMaxShelfBaseVal
    }

    private fun minChildClearTicks(id: Long) = graph.children.getValue(id).minOfOrNull(minClearTicks::getValue) ?: 0L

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
            for (u in remainingRounds(id, used)) {
                selfRemainingShopBase += maxShelfBaseAt(id, u)
            }
        }
        val totalRemainingShopBase = selfRemainingShopBase + afterShop
        val shopBase = if (totalRemainingShopBase == 0L) {
            0L
        } else if (afterShop == 0L && feeAt(id, used) == null && !needsAssets(id, entered.assets)) {
            val discount = ShopDiscountModel(21 in enhancements, 40003 in entered.assets.relics)
            val menu = baskets.getOrPut(discount) { ShopBaskets(settings, discount, config.shopPolicy) }
            val stock = open?.takeIf { it.refreshesUsed == used }?.shelf?.let { listOf(1.0 to it) } ?: shelvesAt(id).shelves
            stock.asSequence().filter { it.first > 0.0 }.maxOfOrNull { (_, shelf) ->
                menu.on(executableShelf(id, shelf), entered.assets).filter { it.price <= entered.gold }.maxOfOrNull { it.base } ?: 0L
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

    private val order = evalOrder()
    private fun better(a: Eval, b: Eval) = order.compare(a, b) > 0

    /** Propagate the feasible support independently of pass probabilities and the selected policy.
     * At a merge, only an otherwise identical position with both more money and more points dominates. */
    fun ceiling(initial: Position, recordRoute: Boolean = false, dag: RouteGraph = graph): FeasibleCeiling {
        fun frontier(values: List<Position>): List<Position> {
            val result = values.groupBy { it.assets }.values.flatMap { group ->
                var best = -1L
                group.sortedWith(compareByDescending<Position> { it.gold }.thenByDescending { it.ticks }).filter {
                    if (it.ticks <= best) false else { best = it.ticks; true }
                }
            }
            if (result.size > DEFAULT_MAX_CEILING_FRONTIER_SIZE) {
                budget.exceeded(result.size, DEFAULT_MAX_CEILING_FRONTIER_SIZE, resource = "上界前沿")
            }
            return result
        }
        fun exits(id: Long, positions: List<Position>): List<Position> {
            val n = graph.nodes.getValue(id)
            val skip = n.blockId in resolved || n.blockType in listOf(Node.START, Node.CLEAR, Node.UNKNOWN)
            val at = positions.map { before ->
                if (skip) before else reward(before, blockBase(n, id))
            }
            return when {
                canShop(n, skip) -> {
                    val open = state?.openShop?.takeIf { it.blockId == graph.nodes.getValue(id).blockId }
                    val feasibleShelves = shelvesAt(id).ceilingShelves(config.ceilingQuantile)
                    var fresh = at
                    val leave = mutableListOf<Position>()
                    for (used in remainingRounds(id, open?.refreshesUsed ?: 0)) {
                        checkStep(force = true)
                        val visible = open?.shelf?.takeIf { used == open.refreshesUsed }
                        val bought = fresh.asSequence().flatMap { pos ->
                            checkStep()
                            val actions = ceilingMenus.getOrPut(Triple(id, visible != null, pos.assets)) {
                                val discount = ShopDiscountModel(21 in enhancements, 40003 in pos.assets.relics)
                                val menu = baskets.getOrPut(discount) { ShopBaskets(settings, discount, config.shopPolicy) }
                                // The ceiling can realize any supported shelf and has no time tie-break.
                                // With identical resulting assets, a cheaper basket scoring at least as much dominates.
                                (visible?.let(::listOf) ?: feasibleShelves).flatMap { menu.on(executableShelf(id, it), pos.assets) }
                                    .groupBy(Action::assets).values.flatMap { group ->
                                        var bestBase = Long.MIN_VALUE
                                        group.sortedWith(compareBy<Action> { it.price }.thenByDescending { it.base }).filter {
                                            if (it.base <= bestBase) false else { bestBase = it.base; true }
                                        }
                                    }
                            }
                            actions.asSequence().filter { it.price <= pos.gold }.map {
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
                        Node.LINK, Node.RELIC -> listOf(reward(pos, settings.nodeDropBase(n.blockType), anonymous = true))
                        Node.EVENT -> unknownEvents.ceilingOutcomes(
                            n.area,
                            40009 in pos.assets.relics,
                            pos.gold,
                            pos.assets.roles,
                            ceilingQuantile = config.ceilingQuantile,
                            battleRemainingSec = if (config.ceilingQuantile >= 1.0) 90.0 else config.fallbackCeilingRemainingSec,
                        ).map {
                            eventReward(pos, it)
                        }
                        Node.NORMAL_BATTLE, Node.EX_BATTLE, Node.BOSS -> {
                            val final = n.blockType == Node.BOSS && n.area == finalArea
                            val kind = when (n.blockType) {
                                Node.BOSS -> LabyrinthCombatKind.BOSS
                                Node.EX_BATTLE -> LabyrinthCombatKind.EX
                                else -> LabyrinthCombatKind.NORMAL
                            }
                            val battleEstimate = if (config.ceilingQuantile < 1.0 && !final) {
                                battleEstimate(n, pos)
                            } else null
                            val coins = BattleIncomeRules.ceilingGoldOnWin(
                                kind = kind,
                                isFinalBoss = final,
                                effects = EnhancementEffects(enhancements, pos.assets.relics),
                                ceilingQuantile = config.ceilingQuantile,
                                fallbackRemainingSec = config.fallbackCeilingRemainingSec,
                                estimate = battleEstimate,
                            )
                            val pts = when (kind) {
                                LabyrinthCombatKind.NORMAL -> settings.normalPts + unit
                                LabyrinthCombatKind.EX -> settings.exPts + relic + unit
                                LabyrinthCombatKind.BOSS -> settings.bossPts + if (final) 0L else relic + 2 * unit
                            }
                            listOf(reward(pos, pts, coins, anonymous = !final))
                        }
                        else -> listOf(pos)
                    }
                }
            }
        }

        // Equal positions can share one predecessor. Prune at merges before expanding any shelf.
        val incoming = mutableMapOf<Long, MutableMap<Position, CeilingPath?>>()
        if (!recordRoute && openingEconomy != null && dag.starts.size == 1) {
            // Sibling partitions repeatedly fix the same prefix. Its feasible receipts do not
            // depend on which edge is forced later. Retain at most the last prefix for this start.
            if (lastCeilingStart != initial) {
                lastCeilingPrefix.clear()
                lastCeilingStart = initial
            }
            var id = dag.starts.single()
            var arrivals = listOf(initial)
            var depth = 0
            while (true) {
                checkStep(force = true)
                val cached = lastCeilingPrefix.getOrNull(depth)
                arrivals = if (cached?.first == id) cached.second else {
                    lastCeilingPrefix.subList(depth, lastCeilingPrefix.size).clear()
                    frontier(exits(id, arrivals)).also { lastCeilingPrefix += id to it }
                }
                val next = dag.children.getValue(id)
                if (next.size != 1) {
                    if (next.isEmpty()) return FeasibleCeiling(
                        if (id in dag.clearEnds) arrivals.maxOfOrNull { it.ticks / 100 } ?: 0L else 0L, emptyList())
                    for (child in next) incoming[child] = arrivals.associateWithTo(mutableMapOf()) { null }
                    break
                }
                id = next.single()
                depth++
            }
        } else dag.starts.forEach { incoming[it] = mutableMapOf(initial to null) }
        var best = -1L
        var witness: CeilingPath? = null
        for (id in dag.order) {
            checkStep(force = true)
            val arrivals = incoming.remove(id) ?: continue
            for ((parent, positions) in frontier(arrivals.keys.toList()).groupBy(arrivals::getValue)) {
                val path = if (recordRoute) CeilingPath(graph.nodes.getValue(id), parent) else null
                val outgoing = exits(id, positions)
                if (id in dag.clearEnds) {
                    val score = outgoing.maxOfOrNull { it.ticks / 100 } ?: continue
                    if (score > best) {
                        best = score
                        witness = path
                    }
                }
                for (child in dag.children.getValue(id)) {
                    val next = incoming.getOrPut(child) { mutableMapOf() }
                    for (pos in outgoing) next[pos] = path
                }
            }
        }
        return FeasibleCeiling(best.coerceAtLeast(0L), generateSequence(witness) { it.parent }.map { it.node }.toList().asReversed())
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
        val routeIds: List<Long> = emptyList(),
    )

    fun start(pos: Position): SolvedStart {
        val (bestId, bestEval) = bestChildChoice(graph.starts, pos, inheritedMode = 0)
        val routeIds = if (bestId < 0L) emptyList() else traceRouteIds(bestId, pos)
        val route = routeIds.map { graph.nodes.getValue(it) }
        val distribution = if (!collectDistribution || bestId < 0L) {
            emptyMap()
        } else {
            collectPolicyDistribution(bestId, pos)
        }
        return SolvedStart(bestEval.score, bestEval.clear, bestEval.hit, bestEval.time, route, distribution, routeIds)
    }

    fun openingExpectedScore(pos: Position): Double? = openingWallets?.let { wallet ->
        pos.ticks / 100 + graph.starts.maxOf { wallet.nodeScore(it, pos.gold, pos.assets.walletMask()) }
    }

    fun fixedOpeningMissesTarget(pos: Position): Boolean {
        if (openingEconomy == null || graph.starts.size != 1 || graph.children.values.any { it.size > 1 }) return false
        val remaining = requireNotNull(openingWallets).nodeRange(graph.starts.single(), pos.gold, pos.assets.walletMask())
        return (pos.ticks + remaining.last * rate) / 100 < target
    }

    fun continueAfterShop(id: Long, pos: Position): Eval = after(id, pos, needTailPmf = false, mode = 0)

    internal val isAnonymousStock: Boolean get() = anonymousStock
    internal fun hasNoPendingEventAfter(id: Long): Boolean = graph.children.getValue(id).none { it in hasPendingEvent }
    internal fun hasNoFutureCashAfter(id: Long): Boolean = graph.children.getValue(id).none { it in cashNeeded }
    internal fun hasNoDownstreamShopsAfter(id: Long): Boolean = maxAfterShopBase.getValue(id) == 0L
    internal fun isLinearAfter(id: Long): Boolean {
        val children = graph.children.getValue(id)
        return children.isEmpty() || (children.size == 1 && children[0] in linear)
    }
    internal fun nonShopMaxAfterTicks(id: Long): Long? =
        if (hasNoDownstreamShopsAfter(id) && hasNoPendingEventAfter(id)) maxAfterNonShopTicks.getValue(id) else null

    private fun bestChildChoice(ids: List<Long>, pos: Position, inheritedMode: Int): Pair<Long, Eval> {
        var bestId = -1L
        var best: Eval? = null
        val wallet = if (ids.size > 1 && useWalletScore) walletAt(ids.first(), pos)?.takeIf { w ->
            ids.drop(1).all { walletAt(it, pos) === w }
        } else null
        val options = if (wallet != null) {
            val candidates = if (state != null && 40009 !in pos.assets.relics) economicChildren[ids] ?: ids else ids
            val scores = candidates.map { wallet.nodeScore(it, pos.gold, pos.assets.walletMask()) }
            val max = scores.max()
            candidates.filterIndexed { i, _ -> scores[i] >= max - 1e-9 }
        } else ids
        for (id in options) {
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
            val menu = baskets.getOrPut(discount) { ShopBaskets(settings, discount, config.shopPolicy) }
            val prices = sortedSetOf(0)
            for ((p, shelf) in shelvesAt(id).shelves) {
                if (p <= 0.0) continue
                for (action in menu.on(executableShelf(id, shelf), emptyAssets)) prices += action.price
            }
            val singleVisit = prices.toIntArray()
            val maxUsed = refreshLimit(id)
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

    private val openingWallets by lazy { openingEconomy?.let { createWallet(graph, it) } }

    private fun createWallet(dag: RouteGraph, economy: OpeningEconomy): OpeningWalletPolicy {
        val discount = ShopDiscountModel(21 in enhancements, 40003 in economy.relicIds)
        val menu = baskets.getOrPut(discount) { ShopBaskets(settings, discount, config.shopPolicy) }
        return OpeningWalletPolicy(dag, settings, difficulty, config.shopPolicy, economy,
            unknownEvents, { id -> blockBase(graph.nodes.getValue(id), id) }, { !hasNoDownstreamShopsAfter(it) },
            stock = { id, owns ->
                val assets = Assets(emptySet(), if (owns) setOf(30001) else emptySet(), concrete = false)
                shelvesAt(id).shelves.filter { it.first > 0.0 }.map { (p, shelf) ->
                    p to menu.on(executableShelf(id, shelf), assets).map {
                        OpeningPurchase(it.price, it.base, !owns && 30001 in it.assets.relics, it.seconds)
                    }
                }
            }, reserve = budget::reserveRouteState,
            checkCancelled = { checkStep(force = true) }, unrestricted = unrestricted?.openingWallets,
            sharedSuffix = sharedSuffix)
    }

    // The opening tables also describe a mid-run suffix once only anonymous receipts remain.
    // Seed every possible entry, including event branches which enter below the graph start.
    // Above the table's certified entry balance the ordinary exact-wallet DP remains available.
    private val walletGraph by lazy {
        val order = graph.order.filter { !suffixes.getValue(it).observedAssets && suffixes.getValue(it).clears }
        val nodes = order.associateWith { id ->
            val n = graph.nodes.getValue(id)
            if (n.blockId in resolved) n.copy(blockType = Node.START) else n
        }
        graph.copy(nodes = nodes, children = order.associateWith(graph.children::getValue), starts = order, order = order)
    }
    // Siblings that reconverge immediately have the same continuation. Without the
    // reduced-income slot event, surplus gold can always be left unspent. A strictly
    // larger guaranteed receipt then wins on primary score before either tie-break.
    private val economicChildren by lazy {
        val receipts = walletGraph.nodes.mapValues { (id, n) ->
            val base = if (n.blockType in listOf(Node.CLEAR, Node.UNKNOWN, Node.START)) 0L else blockBase(n, id)
            when (n.blockType) {
                Node.EVENT, Node.SHOP, Node.BOSS -> null
                Node.NORMAL_BATTLE, Node.EX_BATTLE -> {
                    val ex = n.blockType == Node.EX_BATTLE
                    val kind = if (ex) LabyrinthCombatKind.EX else LabyrinthCombatKind.NORMAL
                    val gold = requireNotNull(BattleIncomeRules.goldOnWin(kind, 1, BattleIncomeRules.DEFAULT_WIN_REMAINING_SEC,
                        false, EnhancementEffects(enhancements)))
                    (base + (if (ex) settings.exPts else settings.normalPts) + settings.nodeDropBase(n.blockType)) to gold
                }
                else -> (base + settings.nodeDropBase(n.blockType)) to 0
            }
        }
        walletGraph.children.values.distinct().associateWith { ids ->
            ids.filter { id ->
                val receipt = receipts[id]
                receipt == null || ids.none { other ->
                    val higher = receipts[other]
                    higher != null && higher.first > receipt.first && higher.second >= receipt.second &&
                        graph.children.getValue(id) == graph.children.getValue(other)
                }
            }
        }
    }

    private val primaryGraph by lazy {
        walletGraph.copy(children = walletGraph.children.mapValues { economicChildren.getValue(it.value) })
    }

    private val walletEntryLimit by lazy {
        val funds = state?.alphaRupee ?: state?.walletEvidence?.maxBalance ?: 0
        // Bound the backward threshold bitsets even for an unusually large observed wallet.
        (funds.toLong() + (maxNonShopGoldNo40009.values.maxOrNull() ?: 0)).coerceIn(0L, 65_535L).toInt()
    }
    private val suffixWallets = mutableMapOf<Pair<Boolean, Boolean>, OpeningWalletPolicy>()
    private fun walletAt(id: Long, pos: Position): OpeningWalletPolicy? {
        openingWallets?.let { return it }
        if (state == null || pos.gold > walletEntryLimit || !suffixes.getValue(id).clears ||
            needsAssets(id, pos.assets)) return null
        val discount = 40003 in pos.assets.relics
        val reduced = 40009 in pos.assets.relics
        return suffixWallets.getOrPut(discount to reduced) {
            val economy = OpeningEconomy(pos.assets.relics, EnhancementEffects(enhancements, pos.assets.relics), walletEntryLimit)
            createWallet(if (useWalletScore && !reduced) primaryGraph else walletGraph, economy)
        }
    }

    // A named shelf or a pending choice can change model inputs. Ordinary drops instead lose
    // their identity. Only coin relics allow inference to continue past such a drop.
    private data class Suffix(
        val observedAssets: Boolean, val battles: Int, val concreteBattles: Int,
        val battlesAfterJun: Int, val clears: Boolean,
    )

    // Bit pairs describe known and unrecognized exams, in this area and in other areas.
    private fun examBit(exam: BattleExam) = (if (exam.area == state?.currentArea) 1 else 4) *
        (if (exam.questId == BattleExam.UNRECOGNIZED_QUEST) 2 else 1)

    private val suffixes by lazy {
        val result = HashMap<Long, Suffix>()
        for (id in graph.order.asReversed()) {
            val n = graph.nodes.getValue(id)
            val children = graph.children.getValue(id).map(result::getValue)
            val skip = n.blockId in resolved
            val battle = !skip && n.blockType in listOf(Node.NORMAL_BATTLE, Node.EX_BATTLE, Node.BOSS)
            val exam = if (battle && estimator != null) battleExam(n) else null
            val self = exam?.let(::examBit) ?: 0
            val later = children.fold(0) { bits, s -> bits or s.battles }
            val drops = !skip && settings.nodeDropBase(n.blockType, n.blockType == Node.BOSS && n.area == finalArea) > 0
            val namedShop = canShop(n, skip) && (n.blockId == state?.openShop?.blockId ||
                shelvesAt(id).shelves.any { (_, shelf) -> executableShelf(id, shelf).any {
                    it.characterId != null || it.choicePool.isNotEmpty() || (it.relicId != null && it.relicId != 30001)
                } })
            val jun = !skip && n.blockType == Node.EVENT && n.area in 3..4
            result[id] = Suffix(
                namedShop || pendingEvent(n) != null || children.any { it.observedAssets },
                self or later,
                if (drops) self else children.fold(self) { bits, s -> bits or s.concreteBattles },
                if (jun) later else children.fold(0) { bits, s -> bits or s.battlesAfterJun },
                if (children.isEmpty()) id in graph.clearEnds else children.all { it.clears },
            )
        }
        result
    }

    private fun needsAssets(id: Long, assets: Assets): Boolean {
        val suffix = suffixes.getValue(id)
        if (suffix.observedAssets) return true
        if (estimator == null || suffix.battles == 0) return false
        val coin = assets.relics.hasCoinBattleRelic()
        val reachable = if (coin && combatRoles(assets.roles).size >= 5) suffix.battles else suffix.concreteBattles
        if (reachable and eligibleExams(assets) != 0) return true
        if (suffix.battlesAfterJun == 0 || "1047" in assets.roles || (!coin && settings.unitPts != 0)) return false
        val withJun = assets.copy(roles = assets.roles + "1047", concrete = assets.concrete && settings.unitPts == 0)
        return suffix.battlesAfterJun and eligibleExams(withJun) != 0
    }

    private fun eligibleExams(assets: Assets): Int {
        if (state == null || estimator == null) return 0
        val coin = assets.relics.hasCoinBattleRelic()
        if (!assets.concrete && !coin) return 0
        val roles = combatRoles(assets.roles)
        val here = when {
            roles.size >= 5 -> 3
            roles.isNotEmpty() && assets.concrete -> 2
            else -> 0
        }
        val headcountChanged = assets.roles.size != currentRoles.size && assets.relics.any(HEADCOUNT_RELIC_IDS::contains)
        return if (coin || roles != currentCombatRoles || headcountChanged) here or (here shl 2) else here
    }

    // The economic Bellman table ranks raw base points. Fractional final-score rounding
    // and arbitrary model payouts stay in the full evaluator. Distribution replay uses
    // the recorded full shop decisions, including purchases tied on expected points.
    private val useWalletScore = !collectDistribution && (openingEconomy != null ||
        (rate > 0 && rate % 100 == 0 && config.midRunBossWinProb > 0))
    private fun Assets.walletMask() = OpeningWalletPolicy.assets(roles, relics)

    private fun battleExam(node: LabyrinthMapNode): BattleExam? {
        val boss = node.blockType == Node.BOSS
        val questId = node.questId ?: BattleExam.UNRECOGNIZED_QUEST.takeIf {
            node.blockType == Node.NORMAL_BATTLE && estimator?.supportsUnknownNormal == true
        } ?: return null
        return BattleExam(questId, node.area, boss, isEx = node.blockType == Node.EX_BATTLE,
            maxTeams = if (boss) 3 else 1, isFinalBoss = boss && node.area == finalArea)
    }

    private fun canEstimateBattle(exam: BattleExam, pos: Position) = eligibleExams(pos.assets) and examBit(exam) != 0

    // Collection certainty controls admission to inference, but is not an input to the estimate.
    private fun estimateKey(exam: BattleExam, pos: Position): Pair<BattleExam, Position> {
        val gold = when {
            pos.assets.relics.hasCoinBattleRelic() -> quantizePlanningGold(pos.gold)
            exam.area != state?.currentArea -> quantizePlanningGold(pos.gold)
            else -> pos.gold.coerceIn(0, BATTLE_MODEL_GOLD_CAP)
        }
        return exam to pos.copy(ticks = 0, gold = gold,
            assets = if (pos.assets.concrete) pos.assets.copy(concrete = false) else pos.assets)
    }

    private fun shopLookupState(id: Long, pos: Position, used: Int, mode: Int): ShopLookupState {
        val discount = ShopDiscountModel(21 in enhancements, 40003 in pos.assets.relics)
        val fee = feeAt(id, used)
        val affine = suffixes.getValue(id).clears && !needsAssets(id, pos.assets)
        val wallet = walletAt(id, pos)
        val effMode = when {
            target <= 0 || !affine || mode != 0 -> mode
            (pos.ticks + minChildClearTicks(id)) / 100 >= target -> 2
            upperTicksAtShop(id, pos, used) / 100 < target -> 1
            else -> {
                val range = if (useWalletScore) wallet?.visitRange(id, used, pos.gold, pos.assets.walletMask()) else null
                when {
                    range == null -> mode
                    (pos.ticks + range.last * rate) / 100 < target -> 1
                    (pos.ticks + range.first * rate) / 100 >= target -> 2
                    else -> mode
                }
            }
        }
        // Every clear-conditioned branch in this suffix carries the same whole-point offset.
        // A model may emit only wipes on some branches, so reachesClear alone is insufficient.
        val shiftBy = if (affine && (target <= 0 || effMode in 1..2)) pos.ticks / 100 else 0L
        val workingPos = if (shiftBy == 0L) pos else pos.copy(ticks = pos.ticks % 100)
        val skipRefresh = fee == null
        val noFutureCash = hasNoFutureCashAfter(id) && affine
        val effPos = if (wallet != null) {
            workingPos.copy(gold = wallet.visitGold(id, used, workingPos.gold))
        } else if (!noFutureCash) {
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

    private fun openingShop(key: VisitKey, wallet: OpeningWalletPolicy): Eval {
        val (id, pos, used, mode) = key
        val evaluated = mutableMapOf<OpeningShopChoice, Eval>()
        fun evaluate(choice: OpeningShopChoice): Eval = evaluated.getOrPut(choice) {
            val purchase = choice.purchase
            val assets = if (purchase.grants30001) pos.assets.copy(relics = pos.assets.relics + 30001) else pos.assets
            val bought = reward(pos.copy(assets = assets), purchase.points, -purchase.price)
            val exit = if (choice.exit) after(id, bought, needTailPmf = false, mode) else null
            val result = if (choice.refresh) {
                val next = shop(id, bought.copy(gold = bought.gold - requireNotNull(feeAt(id, used))), used + 1, mode)
                val refreshed = next.copy(time = next.time + 1.0)
                if (exit == null || better(refreshed, exit)) refreshed else exit
            } else requireNotNull(exit)
            result.copy(time = result.time + purchase.seconds)
        }
        return mix(wallet.choices(id, used, pos.gold, pos.assets.walletMask()).map { (p, choices) ->
            p to evaluate(choices.maxWith { a, b -> order.compare(evaluate(a), evaluate(b)) })
        })
    }

    private fun resolveShop(visitKey: VisitKey, st: ShopLookupState): Eval {
        if (useWalletScore) walletAt(visitKey.id, visitKey.pos)?.let { return openingShop(visitKey, it) }
        val (id, effPos, used, effMode) = visitKey
        val (discount, fee, skipRefresh, noFutureCash) = st
        val menu = baskets.getOrPut(discount) { ShopBaskets(settings, discount, config.shopPolicy) }
        val open = state?.openShop?.takeIf { it.blockId == graph.nodes.getValue(id).blockId && it.refreshesUsed == used }
        val stock = open?.shelf?.let { listOf(1.0 to it) } ?: shelvesAt(id).shelves
        val actions = mutableMapOf<Action, Pair<Eval, ShopDecision>>()
        fun evaluate(basket: Action, allowRefresh: Boolean): Pair<Eval, ShopDecision> = actions.getOrPut(basket) {
            val bought = reward(effPos.copy(assets = basket.assets,
                revive = effPos.revive || (effPos.reviveUsed == 0 && REVIVE_RELIC_ID in basket.assets.relics && REVIVE_RELIC_ID !in effPos.assets.relics)),
                basket.base, -basket.price)
            val exit = after(id, bought, needTailPmf = false, mode = effMode)
            val decision = if (!allowRefresh || bought.gold < fee!!) {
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
            decision.first.copy(time = decision.first.time + basket.seconds) to decision.second
        }
        val decisions = if (collectDistribution) mutableListOf<ShopDecision>() else null
        val uniformRepeatShelf = !needsAssets(id, effPos.assets) &&
            stock.size == 1 && shelvesAt(id).shelves.size == 1 && open == null &&
            stock[0].second.let { shelf ->
                shelf.isNotEmpty() && shelf.all {
                    it.relicId == null && it.basePrice == shelf[0].basePrice && it.observedPrice == shelf[0].observedPrice &&
                        it.collectionCount == shelf[0].collectionCount &&
                        it.isRelic == shelf[0].isRelic && it.extraBattlePts == 0.0 &&
                        config.shopPolicy.purchaseTime(it) == config.shopPolicy.purchaseTime(shelf[0])
                }
            }
        val fullUniformBasketPrice = if (uniformRepeatShelf) {
            menu.on(executableShelf(id, stock[0].second), effPos.assets).maxByOrNull { it.base }?.price
        } else null
        val outcomes = stock.filter { it.first > 0 }.map { (p, shelf) ->
            var bestEval: Eval? = null
            var bestDecision: ShopDecision? = null
            val affordable = menu.on(executableShelf(id, shelf), effPos.assets, needsAssets(id, effPos.assets)).filter { it.price <= effPos.gold }
            val bestExit = compareBy<Action> { it.base }.thenByDescending { it.seconds }
            val candidates = if (!noFutureCash || (target > 0 && effMode !in 1..2)) {
                affordable
            } else if (skipRefresh) {
                listOf(affordable.maxWith(bestExit))
            } else {
                val refreshable = affordable.filter { effPos.gold - it.price >= fee!! }
                val bestExitOnly = affordable.filter { effPos.gold - it.price < fee!! }.maxWithOrNull(bestExit)
                if (bestExitOnly == null) refreshable else refreshable + bestExitOnly
            }
            for (basket in candidates) {
                val allowRefreshForBasket = !skipRefresh &&
                    (fullUniformBasketPrice == null || basket.price == fullUniformBasketPrice)
                val (v, d) = evaluate(basket, allowRefreshForBasket)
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
        if (!canShop(n, skip)) return false
        if (state?.openShop?.blockId == n.blockId) return false
        return anonymousStock && graph.children.getValue(id).none { it in cashNeeded }
    }

    private fun normalizeTerminalShopGold(id: Long, pos: Position): Position {
        if (needsAssets(id, pos.assets) || !anonymousStock) return pos
        val discount = ShopDiscountModel(21 in enhancements, 40003 in pos.assets.relics)
        if (isTerminalAnonymousShop(id)) {
            val table = shopThresholdTable(id, discount)
            val floored = floorThreshold(table.withRefresh[0], pos.gold)
            return if (floored == pos.gold) pos else pos.copy(gold = floored)
        }
        if (!pos.revive) {
            val seg = segmentFor(id, 40009 in pos.assets.relics, "1047" in pos.assets.roles)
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

    private val economicAssets = Array(16) { mask ->
        Assets(if (mask and 8 != 0) setOf("1047") else emptySet(), buildSet {
            if (mask and 1 != 0) add(40003)
            if (mask and 2 != 0) add(40009)
            if (mask and 4 != 0) add(30001)
        }, concrete = false)
    }

    private fun fixedTargetKey(pos: Position, mode: Int): NormalizedNodeKey =
        NormalizedNodeKey(pos.ticks / 100, pos.copy(ticks = pos.ticks % 100), mode)

    private fun normalizeNodeKey(id: Long, incoming: Position, inheritedMode: Int): NormalizedNodeKey {
        val fixedAssets = !needsAssets(id, incoming.assets)
        val wallet = walletAt(id, incoming)
        var pos = if (incoming.gold != 0 && id !in cashNeeded && fixedAssets)
            incoming.copy(gold = 0) else incoming
        if (fixedAssets) {
            val mask = wallet?.assetsAt(id, pos.assets.roles, pos.assets.relics) ?: pos.assets.walletMask()
            val index = (if (40003 in pos.assets.relics) 1 else 0) + (if (40009 in pos.assets.relics) 2 else 0) +
                (if (mask and OpeningWalletPolicy.RELIC != 0) 4 else 0) + (if (mask and OpeningWalletPolicy.JUN != 0) 8 else 0)
            if (pos.assets !== economicAssets[index]) pos = pos.copy(assets = economicAssets[index])
            if (wallet != null && pos.reviveUsed != 0) pos = pos.copy(reviveUsed = 0)
        } else if (estimator == null && pos.assets.concrete) {
            pos = pos.copy(assets = pos.assets.copy(concrete = false))
        }
        pos = if (wallet == null) normalizeTerminalShopGold(id, pos) else pos.copy(gold = wallet.nodeGold(id, pos.gold))
        val shiftable = fixedAssets && suffixes.getValue(id).clears
        if (target > 0 && shiftable) {
            if (inheritedMode in 1..2) return fixedTargetKey(pos, inheritedMode)
            if (inheritedMode == 0) {
                if ((pos.ticks + minClearTicks.getValue(id)) / 100 >= target) return fixedTargetKey(pos, 2)
                if (upperTicksFrom(id, pos) / 100 < target) return fixedTargetKey(pos, 1)
                val range = if (useWalletScore) wallet?.nodeRange(id, pos.gold, pos.assets.walletMask()) else null
                if (range != null) {
                    if ((pos.ticks + range.last * rate) / 100 < target) return fixedTargetKey(pos, 1)
                    if ((pos.ticks + range.first * rate) / 100 >= target) return fixedTargetKey(pos, 2)
                }
            }
        }
        // Clear-conditioned expectedScore shifts additively by whole points even across forks when target <= 0.
        val noDecisions = shiftable && id in linear && id !in cashNeeded
        val affine = target <= 0 && shiftable
        val by = if (noDecisions || affine) pos.ticks / 100 else 0L
        val key = if (by == 0L) pos else pos.copy(ticks = pos.ticks % 100)
        val mode = if (inheritedMode == 0 && target > 0 && noDecisions) RELATIVE_TAIL else inheritedMode
        return NormalizedNodeKey(by, key, mode)
    }

    private fun node(id: Long, incoming: Position, inheritedMode: Int): Eval {
        if (id in sharedSuffix) return requireNotNull(unrestricted).node(id, incoming, inheritedMode)
        val (by, key, mode) = normalizeNodeKey(id, incoming, inheritedMode)
        val nodeKey = NodeKey(id, key, mode)
        val result = nodes.getOrCompute(nodeKey) {
            resolveNode(id, key, needTailPmf = mode == RELATIVE_TAIL, mode = mode)
        }
        return shift(result, by, mode, inheritedMode)
    }

    private fun isSegmentEligibleNode(id: Long, reducedCoins: Boolean, ownsJun: Boolean): Boolean {
        val n = graph.nodes.getValue(id)
        val skip = n.blockId in resolved
        if (canShop(n, skip)) return false
        // Preserve the per-encounter route witness when different receipts reach a fork.
        if (state != null && !skip && (n.blockType == Node.EVENT ||
                (n.blockType == Node.BOSS && n.area != finalArea && id in cashNeeded))) return false
        if (!skip && n.blockType == Node.EVENT &&
            ((!ownsJun && n.area in 3..4) || (id in cashNeeded && unknownEvents.walletDependent(n.area, reducedCoins)))) return false
        if (pendingEvent(n)?.let { it in events } == true) return false
        return graph.children.getValue(id).size == 1
    }

    private fun segmentFor(startId: Long, hasRelic40009: Boolean, ownsJun: Boolean): Segment? {
        val key = Triple(startId, hasRelic40009, ownsJun)
        if (key in segments) return segments[key]
        return segments.getOrPut(key) {
            val chain = mutableListOf<Long>()
            var cur = startId
            while (isSegmentEligibleNode(cur, hasRelic40009, ownsJun)) {
                chain += cur
                cur = graph.children.getValue(cur)[0]
            }
            if (chain.size < 2) return@getOrPut null
            val anchorId = cur
            val keepGold = anchorId in cashNeeded
            var dist = mapOf((0L to 0) to 1.0)
            var clearDist = mapOf((0L to 0) to 1.0)
            var survProb = 1.0
            var expectedTime = 0.0
            val effects = EnhancementEffects(enhancements, if (hasRelic40009) setOf(40009) else emptySet())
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
                val clearBranches: List<Pair<Pair<Long, Int>, Double>>
                if (n.blockType in listOf(Node.NORMAL_BATTLE, Node.EX_BATTLE, Node.BOSS)) {
                    val boss = n.blockType == Node.BOSS
                    val ex = n.blockType == Node.EX_BATTLE
                    val final = boss && n.area == finalArea
                    val kind = if (boss) LabyrinthCombatKind.BOSS else if (ex) LabyrinthCombatKind.EX else LabyrinthCombatKind.NORMAL
                    val p = when {
                        boss -> if (state == null) config.openingBossWinProb else config.midRunBossWinProb
                        ex -> if (state == null) config.openingExWinProb else config.midRunExWinProb
                        else -> if (state == null) config.openingNormalWinProb else config.midRunNormalWinProb
                    }
                    val battleOutcomes = BattleIncomeRules.fallbackBattleOutcomes(kind, final, effects, p, timing)
                    val winOutcomes = battleOutcomes.filter { it.result == BattleOutcomeResult.WIN }
                    val winSum = winOutcomes.sumOf { it.probability }
                    nodeSurvProb = winSum.coerceIn(0.0, 1.0)
                    nodeTime = battleOutcomes.sumOf { it.probability * it.realElapsedSec }
                    val winPts = if (boss) settings.bossPts else if (ex) settings.exPts else settings.normalPts
                    val base = winPts + settings.nodeDropBase(n.blockType, final)
                    val deltaTicks = baseTicks + base * rate
                    val rawBranches = mutableMapOf<Pair<Long, Int>, Double>()
                    val rawClear = mutableMapOf<Pair<Long, Int>, Double>()
                    val priors = BattleIncomeRules.fallbackClearPriors(kind, final)
                    for ((idx, o) in winOutcomes.withIndex()) {
                        val coins = if (keepGold) (o.goldEstimate ?: 0) else 0
                        val key = deltaTicks to coins
                        if (o.probability > 0.0) rawBranches[key] = rawBranches.getOrDefault(key, 0.0) + o.probability
                        val clearW = if (winSum > 0.0) o.probability / winSum else priors[idx].weight
                        if (clearW > 0.0) rawClear[key] = rawClear.getOrDefault(key, 0.0) + clearW
                    }
                    branches = rawBranches.entries.map { it.key to it.value }
                    clearBranches = rawClear.entries.map { it.key to it.value }
                } else {
                    nodeTime = if (n.blockType == Node.SHOP) 12.0 else 4.0
                    when (n.blockType) {
                        Node.LINK, Node.RELIC -> {
                            val b = listOf((baseTicks + settings.nodeDropBase(n.blockType) * rate to 0) to 1.0)
                            branches = b
                            clearBranches = b
                        }
                        Node.EVENT -> {
                            val hasShop = !hasNoDownstreamShopsAfter(nodeId)
                            val roles = if (ownsJun) setOf("1047") else emptySet()
                            branches = unknownEvents.outcomes(n.area, hasRelic40009, 0, hasShop, roles)
                                .filterKeys { !it.wipe }.map { (outcome, p) ->
                                    (baseTicks + outcome.base * rate to if (keepGold) outcome.coins else 0) to p
                                }
                            clearBranches = unknownEvents.clearOutcomes(n.area, hasRelic40009, 0, hasShop, roles)
                                .map { (outcome, p) ->
                                    (baseTicks + outcome.base * rate to if (keepGold) outcome.coins else 0) to p
                                }
                        }
                        else -> {
                            val b = listOf((baseTicks to 0) to 1.0)
                            branches = b
                            clearBranches = b
                        }
                    }
                    nodeSurvProb = branches.sumOf { it.second }.coerceAtMost(1.0)
                }
                expectedTime += survProb * nodeTime
                survProb *= nodeSurvProb
                fun convolve(
                    prior: Map<Pair<Long, Int>, Double>,
                    step: List<Pair<Pair<Long, Int>, Double>>,
                ): Map<Pair<Long, Int>, Double> {
                    val next = mutableMapOf<Pair<Long, Int>, Double>()
                    for ((stateKey, pState) in prior) {
                        checkStep()
                        if (pState <= 0.0) continue
                        for ((delta, pBranch) in step) {
                            if (pBranch <= 0.0) continue
                            val key = (stateKey.first + delta.first) to (stateKey.second + delta.second)
                            next[key] = next.getOrDefault(key, 0.0) + pState * pBranch
                            if (next.size > DEFAULT_MAX_CEILING_FRONTIER_SIZE) {
                                budget.exceeded(next.size, DEFAULT_MAX_CEILING_FRONTIER_SIZE, resource = "线性段收益分布")
                            }
                        }
                    }
                    return next
                }
                dist = convolve(dist, branches)
                clearDist = convolve(clearDist, clearBranches)
            }
            val keys = (dist.keys + clearDist.keys)
            val outcomes = keys.mapNotNull { k ->
                val p = dist[k] ?: 0.0
                val cp = clearDist[k] ?: 0.0
                if (p > 0.0 || cp > 0.0) SegmentOutcome(k.first, k.second, p, cp) else null
            }
            val wipeProb = (1.0 - survProb).coerceAtLeast(0.0)
            budget.reserve(outcomes.size)
            Segment(chain, anchorId, outcomes, wipeProb, expectedTime)
        }
    }

    private fun contractedSegment(id: Long, pos: Position): Segment? =
        if (!pos.revive && !needsAssets(id, pos.assets))
            segmentFor(id, 40009 in pos.assets.relics, "1047" in pos.assets.roles) else null

    private fun resolveNode(id: Long, pos: Position, needTailPmf: Boolean, mode: Int): Eval {
        contractedSegment(id, pos)?.let { seg ->
            val outcomes = seg.outcomes.map { o ->
                val nextPos = pos.copy(ticks = pos.ticks + o.deltaTicks, gold = pos.gold + o.deltaGold)
                val ev = node(seg.anchorId, nextPos, mode)
                WeightedEval(o.prob, o.clearProb, ev.copy(nextId = seg.anchorId, nextPos = nextPos, nextMode = mode, hasRoute = true))
            }
            val values = if (seg.wipeProb > 0.0) {
                outcomes + WeightedEval(seg.wipeProb, 0.0, if (needTailPmf) wipeWithPmf else wipe)
            } else {
                outcomes
            }
            val mixed = mixWeighted(values, needTailPmf)
            return mixed.copy(time = mixed.time + seg.expectedTime, hasRoute = true)
        }
        val n = graph.nodes.getValue(id)
        val skip = n.blockId in resolved
        val scored = !skip && n.blockType !in listOf(Node.CLEAR, Node.UNKNOWN, Node.START)
        val base = if (!scored) 0L else blockBase(n, id)
        val entered = reward(pos, base)
        val v = when {
            canShop(n, skip) ->
                shop(id, entered, state?.openShop?.takeIf { it.blockId == n.blockId }?.refreshesUsed ?: 0, mode, cacheVisit = false).let {
                    it.copy(time = it.time + if (skip) 0.0 else 12.0)
                }
            pendingEvent(n)?.let { it in events } == true -> event(id, requireNotNull(pendingEvent(n)), entered, mode)
            !scored -> after(id, entered, needTailPmf, mode)
            n.blockType in listOf(Node.NORMAL_BATTLE, Node.EX_BATTLE, Node.BOSS) -> battle(id, n, entered, needTailPmf, mode)
            else -> {
                fun gain(base: Long, coins: Int = 0) = after(id, reward(entered, base, coins, base != 0L), needTailPmf, mode)
                val result = when (n.blockType) {
                    Node.LINK, Node.RELIC -> gain(settings.nodeDropBase(n.blockType))
                    Node.EVENT -> {
                        val raw = eventOutcomes(id, entered)
                        val clearOnly = clearEventOutcomes(id, entered)
                        val evaluated = mutableMapOf<Position, Eval>()
                        fun tailFor(o: UnknownEventReward): Eval {
                            val nextPos = eventReward(entered, o)
                            return evaluated.getOrPut(nextPos) { after(id, nextPos, needTailPmf, mode) }
                        }
                        val weighted = buildList {
                            for ((o, p) in raw) {
                                if (p <= 0.0) continue
                                val tail = if (o.wipe) (if (needTailPmf) wipeWithPmf else wipe) else tailFor(o)
                                add(WeightedEval(p, 0.0, tail.copy(time = tail.time + o.extraSeconds)))
                            }
                            for ((o, q) in clearOnly) {
                                if (q <= 0.0) continue
                                add(WeightedEval(0.0, q, tailFor(o)))
                            }
                        }
                        mixWeighted(weighted, needTailPmf)
                    }
                    else -> gain(0)
                }
                result.copy(time = result.time + if (n.blockType == Node.SHOP) 12.0 else 4.0)
            }
        }
        return v.copy(hasRoute = true)
    }

    private fun traceRouteIds(startId: Long, startPos: Position, startMode: Int = 0): List<Long> {
        val route = mutableListOf<Long>()
        var curId: Long? = startId
        var curPos: Position? = startPos
        var curMode = startMode
        while (curId != null && curId >= 0L && curPos != null) {
            if (curId in sharedSuffix) {
                route += requireNotNull(unrestricted).traceRouteIds(curId, curPos, curMode)
                break
            }
            route += curId
            val (_, key, mode) = normalizeNodeKey(curId, curPos, curMode)
            val nodeKey = NodeKey(curId, key, mode)
            contractedSegment(curId, key)?.let { seg ->
                for (i in 1 until seg.nodesInChain.size) {
                    route += seg.nodesInChain[i]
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
                for ((pts, mass) in sub) {
                    checkStep()
                    out[pts] = out.getOrDefault(pts, 0.0) + p * mass
                }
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
                    resolveDistFn(id, key, mode).also { budget.reserve(it.size) }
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
            return mixPmf(eventBranches(pos, option).map { (branch, next) ->
                branch.probability to (if (branch.terminalWipe) mapOf(0L to 1.0) else branch.nextEventId?.let { eventDist(id, it, next, mode) } ?: afterDist(id, next, mode))
            })
        }
        fun battleDist(id: Long, n: LabyrinthMapNode, pos: Position, mode: Int): Map<Long, Double> {
            val boss = n.blockType == Node.BOSS
            val ex = n.blockType == Node.EX_BATTLE
            val final = boss && n.area == finalArea
            val kind = if (boss) LabyrinthCombatKind.BOSS else if (ex) LabyrinthCombatKind.EX else LabyrinthCombatKind.NORMAL
            val effects = EnhancementEffects(enhancements, pos.assets.relics)
            val exam = battleExam(n)
            val estimate = if (exam != null && canEstimateBattle(exam, pos)) estimates[estimateKey(exam, pos)] else null
            val fallbackP = when {
                boss -> if (state == null) config.openingBossWinProb else config.midRunBossWinProb
                ex -> if (state == null) config.openingExWinProb else config.midRunExWinProb
                else -> if (state == null) config.openingNormalWinProb else config.midRunNormalWinProb
            }
            val p = estimate?.pPass ?: fallbackP
            fun payout(team: Int?, sec: Double?) = BattleIncomeRules.goldOnWin(kind, team, sec, final, effects)
            val outcomes = estimate?.outcomes?.takeIf { it.isNotEmpty() }
                ?: BattleIncomeRules.fallbackBattleOutcomes(kind, final, effects, p, timing, estimate)
            val winPts = if (boss) settings.bossPts else if (ex) settings.exPts else settings.normalPts
            val drop = settings.nodeDropBase(n.blockType, final)
            fun attemptDist(start: Position, retry: Boolean): Map<Long, Double> =
                mixPmf(outcomes.filter { it.probability > 0 }.map { o ->
                    val sub = if (o.result == BattleOutcomeResult.WIN) {
                        val coins = o.goldEstimate ?: payout(o.winningTeamIndex, o.gameRemainingSec) ?: 0
                        afterDist(id, reward(start, winPts + drop, coins, anonymous = !final && drop > 0), mode)
                    } else if (retry) {
                        attemptDist(start.copy(revive = false, reviveUsed = start.reviveUsed + 1), false)
                    } else mapOf(0L to 1.0)
                    o.probability to sub
                })
            return attemptDist(pos, pos.revive && !boss)
        }
        fun resolveDist(id: Long, pos: Position, mode: Int): Map<Long, Double> {
            contractedSegment(id, pos)?.let { seg ->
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
                canShop(n, skip) ->
                    shopDist(id, entered, state?.openShop?.takeIf { it.blockId == n.blockId }?.refreshesUsed ?: 0, mode)
                pendingEvent(n)?.let { it in events } == true -> eventDist(id, requireNotNull(pendingEvent(n)), entered, mode)
                !scored -> afterDist(id, entered, mode)
                n.blockType in listOf(Node.NORMAL_BATTLE, Node.EX_BATTLE, Node.BOSS) -> battleDist(id, n, entered, mode)
                else -> {
                    fun gain(base: Long, coins: Int = 0) = afterDist(id, reward(entered, base, coins, base != 0L), mode)
                    when (n.blockType) {
                        Node.LINK, Node.RELIC -> gain(settings.nodeDropBase(n.blockType))
                        Node.EVENT -> mixPmf(eventOutcomes(id, entered).map { (o, p) ->
                            p to if (o.wipe) mapOf(0L to 1.0) else afterDist(id, eventReward(entered, o), mode)
                        })
                        else -> gain(0)
                    }
                }
            }
        }
        resolveDistFn = ::resolveDist
        return nodeDist(startId, startPos, 0)
    }

    private fun eventOutcomes(id: Long, pos: Position) = unknownEvents.outcomes(graph.nodes.getValue(id).area,
        40009 in pos.assets.relics, pos.gold, !hasNoDownstreamShopsAfter(id), pos.assets.roles, pos.revive)

    private fun clearEventOutcomes(id: Long, pos: Position) = unknownEvents.clearOutcomes(graph.nodes.getValue(id).area,
        40009 in pos.assets.relics, pos.gold, !hasNoDownstreamShopsAfter(id), pos.assets.roles)

    private fun eventReward(pos: Position, o: UnknownEventReward): Position {
        var next = reward(pos, o.base, o.coins, o.collection)
        if (o.usedRevive) next = next.copy(revive = false, reviveUsed = next.reviveUsed + 1)
        if (o.addsJun) next = next.copy(assets = next.assets.copy(roles = next.assets.roles + "1047"))
        return next
    }

    private fun pendingEvent(n: LabyrinthMapNode): Int? =
        state?.pendingEventId?.takeIf { n.blockType == Node.EVENT && n.blockId == state.cursorBlockId }

    /** Convert each realized branch back into the same wallet/asset/score state as map nodes. */
    private fun eventBranches(pos: Position, option: EventOptionSpec): List<Pair<EventBranchSpec, Position>> {
        val s = requireNotNull(state).copy(ownedCharacterIds = pos.assets.roles, relicIds = pos.assets.relics,
            markStacks = pos.assets.marks, reviveUsed = pos.reviveUsed, reviveAvailable = pos.revive,
            confirmedPts = pos.ticks / 100, scoreRemainder = (pos.ticks % 100).toInt(), alphaRupee = pos.gold)
        return option.attempts(pos.revive).map { branch ->
            val next = applyEventBranch(s, option.conditionValue, branch, settings)
            val assets = Assets(next.ownedCharacterIds, next.relicIds,
                pos.assets.concrete && branch.newUnits == 0 && branch.newRelics == 0, next.markStacks)
            branch to Position(next.confirmedPts * 100 + next.scoreRemainder, requireNotNull(next.alphaRupee),
                next.reviveAvailable, assets, next.reviveUsed)
        }
    }

    private val events by lazy { officialEventTree(config.midRunNormalWinProb, config.midRunExWinProb, 40009 in currentRelics.orEmpty(), 41 in enhancements) }
    private val ceilingEvents by lazy {
        val sec = if (config.ceilingQuantile >= 1.0) 90.0 else config.fallbackCeilingRemainingSec
        officialEventTree(1.0, 1.0, 40009 in currentRelics.orEmpty(), 41 in enhancements, battleRemainingSec = sec)
    }

    private fun battleEstimate(n: LabyrinthMapNode, pos: Position): PassEstimate? {
        val est = estimator ?: return null
        val exam = battleExam(n) ?: return null
        if (!canEstimateBattle(exam, pos)) return null
        val key = estimateKey(exam, pos)
        if (key !in estimates) {
            budget.reserveEstimate()
            val battleState = requireNotNull(state).copy(
                currentArea = n.area,
                ownedCharacterIds = pos.assets.roles,
                relicIds = pos.assets.relics,
                alphaRupee = key.second.gold,
                enhanceNodeIds = enhancements,
                reviveAvailable = pos.revive,
                reviveUsed = pos.reviveUsed,
                markStacks = pos.assets.marks,
                checkCancelled = checkCancelled,
            )
            val routeEstimate = if (est is ModelBattlePassEstimator && !battleState.blockedPolicyActive)
                est.estimateRouteState(battleState, exam) else null
            estimates[key] = routeEstimate ?: est.estimate(battleState, exam)
        }
        return estimates[key]?.also { usedModel = true }
    }
    private fun event(id: Long, stage: Int, pos: Position, mode: Int): Eval {
        checkStep()
        var best: Eval? = null
        var bestOption: EventOptionSpec? = null
        for (option in events.getValue(stage).filter { it.conditionValue <= pos.gold }) {
            val hasBattleWipe = option.branches.any { it.terminalWipe }
            val v = if (!hasBattleWipe) {
                val branches = eventBranches(pos, option).map { (branch, next) ->
                    val sub = branch.nextEventId?.let { event(id, it, next, mode) } ?: after(id, next, needTailPmf = false, mode = mode)
                    branch.probability to sub.copy(time = sub.time + option.timeSec + branch.elapsedSec)
                }
                mix(branches, computeTailPmf = false)
            } else {
                val evaluated = mutableMapOf<Pair<Int?, Position>, Eval>()
                fun evalBranch(branch: EventBranchSpec, next: Position): Eval =
                    if (branch.terminalWipe) wipe
                    else evaluated.getOrPut(branch.nextEventId to next) {
                        branch.nextEventId?.let { event(id, it, next, mode) } ?: after(id, next, needTailPmf = false, mode = mode)
                    }
                val weighted = mutableListOf<WeightedEval>()
                for ((branch, next) in eventBranches(pos, option)) {
                    if (branch.probability <= 0.0) continue
                    val sub = evalBranch(branch, next)
                    weighted += WeightedEval(branch.probability, 0.0, sub.copy(time = sub.time + option.timeSec + branch.elapsedSec))
                }
                val firstTryNonWipe = eventBranches(pos.copy(revive = false), option).filterNot { it.first.terminalWipe }
                val winMass = firstTryNonWipe.sumOf { it.first.probability }
                for ((branch, next) in firstTryNonWipe) {
                    val q = if (winMass > 0.0) branch.probability / winMass else 1.0 / firstTryNonWipe.size
                    val nextWithRevive = next.copy(revive = pos.revive, reviveUsed = pos.reviveUsed)
                    weighted += WeightedEval(0.0, q, evalBranch(branch, nextWithRevive))
                }
                mixWeighted(weighted, computeTailPmf = false)
            }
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
        ceilingEvents.getValue(stage).filter { it.conditionValue <= pos.gold }.flatMap { option ->
            eventBranches(pos, option).flatMap { (branch, next) ->
                if (branch.terminalWipe) emptyList() else branch.nextEventId?.let { eventSupport(it, next) } ?: listOf(next)
            }
        }.ifEmpty { listOf(pos) }

    private fun battle(id: Long, n: LabyrinthMapNode, pos: Position, needTailPmf: Boolean, mode: Int): Eval {
        val boss = n.blockType == Node.BOSS
        val ex = n.blockType == Node.EX_BATTLE
        val final = boss && n.area == finalArea
        val kind = if (boss) LabyrinthCombatKind.BOSS else if (ex) LabyrinthCombatKind.EX else LabyrinthCombatKind.NORMAL
        val effects = EnhancementEffects(enhancements, pos.assets.relics)
        val estimate = battleEstimate(n, pos)
        val fallbackP = when {
            boss -> if (state == null) config.openingBossWinProb else config.midRunBossWinProb
            ex -> if (state == null) config.openingExWinProb else config.midRunExWinProb
            else -> if (state == null) config.openingNormalWinProb else config.midRunNormalWinProb
        }
        val p = estimate?.pPass ?: fallbackP
        fun payout(team: Int?, sec: Double?) = BattleIncomeRules.goldOnWin(kind, team, sec, final, effects)
        val outcomes = if (openingEconomy != null) openingBattleOutcomes.getOrPut(if (final) -n.blockType else n.blockType) {
            BattleIncomeRules.fallbackBattleOutcomes(kind, final, effects, p, timing)
        } else estimate?.outcomes?.takeIf { it.isNotEmpty() }
            ?: BattleIncomeRules.fallbackBattleOutcomes(kind, final, effects, p, timing, estimate)
        val winPts = if (boss) settings.bossPts else if (ex) settings.exPts else settings.normalPts
        // Anonymous drops can add collection score, but do not provide an identity for inference.
        val drop = settings.nodeDropBase(n.blockType, final)
        val winOutcomes = outcomes.filter { it.result == BattleOutcomeResult.WIN }
        val firstTryWinEvals = mutableMapOf<Int, Eval>()
        fun winAfter(start: Position, o: BattleOutcome): Eval {
            val coins = o.goldEstimate ?: payout(o.winningTeamIndex, o.gameRemainingSec) ?: 0
            return after(id, reward(start, winPts + drop, coins, anonymous = !final && drop > 0), needTailPmf, mode)
        }
        fun attempt(start: Position, retry: Boolean, firstTry: Boolean): Eval {
            val branches = outcomes.mapIndexedNotNull { index, o ->
                if (o.probability <= 0.0) return@mapIndexedNotNull null
                val result = if (o.result == BattleOutcomeResult.WIN) {
                    winAfter(start, o).also { if (firstTry) firstTryWinEvals[index] = it }
                } else if (retry) {
                    val again = attempt(start.copy(revive = false, reviveUsed = start.reviveUsed + 1), retry = false, firstTry = false)
                    again.copy(time = again.time + (estimate?.retryOverheadSec ?: timing.retrySec))
                } else if (needTailPmf) wipeWithPmf else wipe
                o.probability to result.copy(time = result.time + o.realElapsedSec)
            }
            return mix(branches, needTailPmf)
        }
        val attemptResult = attempt(pos, pos.revive && !boss, firstTry = true)
        val winMass = winOutcomes.sumOf { it.probability }
        var clearScore = 0.0
        var reachesClear = false
        var bestWinEval: Eval? = null
        var bestWinWeight = -1.0
        for ((index, o) in outcomes.withIndex()) {
            if (o.result != BattleOutcomeResult.WIN) continue
            val q = if (winMass > 0.0) o.probability / winMass else 1.0 / winOutcomes.size
            if (q <= 0.0) continue
            val winEval = firstTryWinEvals[index] ?: winAfter(pos, o)
            clearScore += q * winEval.score
            if (winEval.reachesClear) reachesClear = true
            if (winEval.hasRoute && q > bestWinWeight) {
                bestWinWeight = q
                bestWinEval = winEval
            }
        }
        val withScore = if (!attemptResult.hasRoute && bestWinEval != null) {
            attemptResult.copy(
                score = clearScore,
                reachesClear = reachesClear,
                nextId = bestWinEval.nextId,
                nextPos = bestWinEval.nextPos,
                nextMode = bestWinEval.nextMode,
                hasRoute = true,
            )
        } else {
            attemptResult.copy(score = clearScore, reachesClear = reachesClear)
        }
        return if (estimate != null) withScore.copy(usedModel = true) else withScore
    }
}

internal data class OfficialShopContinuationModel(
    val evaluate: (ShopExitState) -> ShopContinuation,
    val support: ShopContinuationSupport,
)

/** Event branches have already resolved the current event. Add only its outstanding fixed
 * reward and enter the children with the observed branch assets and wallet. */
internal fun officialEventContinuation(
    planning: LabyrinthRunPlanningContext, initial: PlanningState, budget: PlanningBudget,
): ((PlanningState) -> RouteDpResult)? {
    val graph = planning.remainingGraph ?: return null
    val block = planning.cursorBlockId ?: return null
    val id = graph.starts.singleOrNull { graph.nodes.getValue(it).blockId == block } ?: return null
    val node = graph.nodes.getValue(id)
    if (node.blockType != Node.EVENT) return null
    val settings = planning.scoreSettings
    val config = ScoreTargetGateConfig(shopPolicy = planning.shopPolicy)
    val shelves = planning.regularShopShelfModel ?: ShopShelfModel.forOwnedRelics(initial.relicIds)
    val alternatives = enhancementAlternatives(planning.enhanceNodeIds, initial).associateWith { ids ->
        OfficialRouteSolver(graph, settings, initial.difficulty, initial.targetScore, config,
            initial.copy(openShop = null, pendingEventId = null, blockedCharacterIds = initial.blockedCharacterIds + planning.blockedCharacterIds),
            ids, planning.passEstimator, shelves,
            emptySet(), planning.shopPolicy.area4Stock(ownedRelicIds = initial.relicIds), checkCancelled = budget.checkCancelled,
            collectDistribution = false, budget = budget)
    }
    val blockPts = if (block in planning.confirmedBlockIds) 0 else settings.blockPts.getValue(node.area)
    val areaPts = if (id in graph.areaEnds && node.area !in planning.confirmedAreaIds)
        settings.areaClearPts.getValue(node.area) else 0
    val order = evalOrder()
    return { after ->
        val evidence = after.walletEvidence.takeIf { after.alphaRupee == null }
        val support = evidence?.enhancementBalances.orEmpty()
        val possible = alternatives.filterKeys { OpeningEconomy.mask(it) in support }.ifEmpty { alternatives }
        val forecasts = possible.map { (ids, solver) ->
            val opening = OpeningEconomy.from(after.guildId, ids)
            val range = support[OpeningEconomy.mask(ids)]
            val masses = evidence?.masses.orEmpty().filter { (gold, p) -> p > 0 && (range == null || gold in range) }
            val balances = listOfNotNull(after.alphaRupee).ifEmpty { masses.keys.toList() }.ifEmpty {
                listOfNotNull(range?.first ?: evidence?.minBalance, range?.last ?: evidence?.maxBalance)
                    .distinct().ifEmpty { listOf(opening.gold) }
            }
            val assets = Assets(after.ownedCharacterIds.canonicalRoleIds(), after.relicIds + opening.relicIds, after.concreteAssets, after.markStacks)
            val inferred = ((opening.relicIds - after.relicIds).size + pendingOpeningRandomRelic(initial, opening.relicIds)).toLong() * settings.relicPts
            val ticks = after.confirmedPts * 100 + after.scoreRemainder + (inferred + blockPts + areaPts) * solver.rate
            val values = balances.map { gold ->
                val pos = Position(ticks, gold, after.reviveAvailable || canInferRevive(after, assets.relics), assets, after.reviveUsed)
                solver.continueAfterShop(id, pos)
            }
            if (masses.isEmpty()) values.minWith(order) else {
                val total = masses.values.sum()
                mix(balances.zip(values).map { (gold, value) -> masses.getValue(gold) / total to value })
            }
        }
        val v = forecasts.minWith(order)
        RouteDpResult(emptyList(), emptyMap(), v.score, v.clear, v.hit, v.time, 0, 0, 0.0, emptyMap(), forecasts.any { it.usedModel })
    }
}

/** Reuse the same route memo across all candidate wallets and assets from the open shelf. */
internal fun officialShopContinuationModel(
    planning: LabyrinthRunPlanningContext,
    state: PlanningState,
    config: ScoreTargetGateConfig,
    maxStates: Int = DEFAULT_MAX_DP_STATES,
    checkCancelled: (() -> Unit)? = null,
    budget: PlanningBudget = PlanningBudget(maxStates, checkCancelled),
): OfficialShopContinuationModel? {
    val graph = planning.remainingGraph ?: return null
    val block = planning.openShop?.blockId ?: planning.cursorBlockId ?: return null
    val id = graph.starts.singleOrNull { graph.nodes.getValue(it).blockId == block } ?: return null
    val node = graph.nodes.getValue(id)
    if (node.blockType != Node.SHOP) return null
    val settings = planning.scoreSettings
    val shelves = planning.regularShopShelfModel ?: ShopShelfModel.forOwnedRelics(planning.observedRelicIds)
    val enhancements = enhancementAlternatives(planning.enhanceNodeIds, state)
    val estimates = enhancements.associateWith { mutableMapOf<Pair<BattleExam, Position>, PassEstimate?>() }
    fun solvers(policy: ScoreTargetGateConfig) = enhancements.map { ids ->
        OpeningEconomy.from(planning.guildId, ids).relicIds to OfficialRouteSolver(graph, settings, planning.difficulty, planning.targetScore, policy,
            state.copy(openShop = null, blockedCharacterIds = state.blockedCharacterIds + planning.blockedCharacterIds),
            ids, planning.passEstimator, shelves,
            emptySet(), config.shopPolicy.area4Stock(ownedRelicIds = state.relicIds),
            maxStates = maxStates, checkCancelled = checkCancelled, collectDistribution = false, budget = budget,
            estimates = estimates.getValue(ids))
    }
    val alternatives = solvers(config)
    val blockPts = if (block in planning.confirmedBlockIds) 0 else settings.blockPts.getValue(node.area)
    val areaPts = if (id in graph.areaEnds && node.area !in state.confirmedAreaIds)
        settings.areaClearPts.getValue(node.area) else 0
    fun evaluate(exit: ShopExitState, solvers: List<Pair<Set<Int>, OfficialRouteSolver>>): ShopContinuation {
        val forecasts = solvers.map { (openingRelics, solver) ->
            val relics = exit.relics + openingRelics
            val inferredPts = ((openingRelics - exit.relics).size + pendingOpeningRandomRelic(state, openingRelics)).toLong() * settings.relicPts
            val newTicks = (blockPts.toLong() + areaPts + inferredPts) * solver.rate
            solver.continueAfterShop(id, Position(exit.scoreTicks + newTicks, exit.gold,
                exit.reviveAvailable || canInferRevive(state, relics),
                Assets(exit.roles.canonicalRoleIds(), relics, exit.concreteAssets, exit.marks), state.reviveUsed))
        }
        // As in the route evaluator, missing enhancement ownership has no calibrated prior.
        val forecast = forecasts.minWith(evalOrder())
        return ShopContinuation(forecast.score, forecast.hit, forecast.time, solvers.any { (_, solver) -> solver.usedModel })
    }

    val allAnonymousStock = alternatives.all { (_, solver) -> solver.isAnonymousStock }
    val noPendingEvent = alternatives.all { (_, solver) -> solver.hasNoPendingEventAfter(id) }
    val noFutureCash = alternatives.all { (_, solver) -> solver.hasNoFutureCashAfter(id) }
    val relevantRelics = buildSet {
        add(30001)
        add(40003)
        add(40009)
        add(REVIVE_RELIC_ID)
        for ((openingRelics, _) in alternatives) addAll(openingRelics)
    }.sorted()
    val internedRelics = HashMap<Int, Set<Int>>()
    fun filterRelevantRelics(relics: Set<Int>): Set<Int> {
        var mask = 0
        for (i in relevantRelics.indices) {
            if (relevantRelics[i] in relics) mask = mask or (1 shl i)
        }
        return internedRelics.getOrPut(mask) {
            if (mask == 0) emptySet()
            else buildSet { for (i in relevantRelics.indices) if ((mask and (1 shl i)) != 0) add(relevantRelics[i]) }
        }
    }
    val coinBattleModel = planning.passEstimator != null && alternatives.any { (opening, _) ->
        (state.relicIds + opening).hasCoinBattleRelic()
    }
    val canonicalizeShopState: ((ShopExitState) -> ShopExitState)? = if (allAnonymousStock && noPendingEvent) {
        { exit ->
            if (exit.concreteAssets || coinBattleModel || (planning.passEstimator != null && exit.relics.hasCoinBattleRelic())) exit
            else {
                val filtered = filterRelevantRelics(exit.relics)
                val roles = exit.roles.intersect(setOf("1047"))
                if (exit.roles == roles && exit.marks.isEmpty() && exit.relics === filtered) exit
                else exit.copy(roles = roles, relics = filtered, marks = emptyMap())
            }
        }
    } else null
    val canonicalizeExit: ((ShopExitState) -> ShopExitState)? = if (canonicalizeShopState != null) {
        { exit ->
            val base = canonicalizeShopState(exit)
            if (!base.concreteAssets && !coinBattleModel && !base.relics.hasCoinBattleRelic() && noFutureCash && base.gold != 0) base.copy(gold = 0) else base
        }
    } else null

    val clearProbsByRevive = arrayOfNulls<Double?>(2)
    val clearProbsComputed = BooleanArray(2)
    val affineAnonymousClearProb: ((ShopExitState) -> Double?)? =
        if (!coinBattleModel && planning.targetScore <= 0L && allAnonymousStock && noPendingEvent &&
            alternatives.all { (_, solver) -> solver.isLinearAfter(id) }
        ) {
            { exit ->
                val revives = alternatives.map { (openingRelics, _) ->
                    exit.reviveAvailable || canInferRevive(state, exit.relics + openingRelics)
                }
                if (revives.distinct().size != 1) {
                    null
                } else {
                    val revive = revives[0]
                    val idx = if (revive) 1 else 0
                    if (!clearProbsComputed[idx]) {
                        val slopes = alternatives.map { (_, solver) ->
                            val probe = Position(0L, 0, revive, Assets(emptySet(), emptySet(), concrete = false), state.reviveUsed)
                            if (solver.continueAfterShop(id, probe).reachesClear) 1.0 else 0.0
                        }
                        clearProbsByRevive[idx] = if (slopes.distinct().size == 1) slopes[0] else null
                        clearProbsComputed[idx] = true
                    }
                    clearProbsByRevive[idx]
                }
            }
        } else null

    val nonShopAfterBounds = alternatives.map { (openingRelics, solver) ->
        Triple(openingRelics, solver.rate, solver.nonShopMaxAfterTicks(id))
    }
    val exitUpperBound: ((ShopExitState, Double) -> Double?)? =
        if (nonShopAfterBounds.all { it.third != null }) {
            { exit, extraTimeSeconds ->
                var bound = Double.POSITIVE_INFINITY
                for ((openingRelics, solverRate, afterTicks) in nonShopAfterBounds) {
                    val inferredPts = ((openingRelics - exit.relics).size + pendingOpeningRandomRelic(state, openingRelics)).toLong() * settings.relicPts
                    val newTicks = (blockPts.toLong() + areaPts + inferredPts) * solverRate
                    val maxTicks = exit.scoreTicks + newTicks + requireNotNull(afterTicks)
                    val maxPts = Math.floorDiv(maxTicks, 100L)
                    val altBound = maxPts.toDouble()
                    if (altBound < bound) bound = altBound
                }
                bound
            }
        } else null

    // Exiting later shops is a feasible policy on the same route. Price it before expanding
    // their baskets so even a long wallet-sensitive route can publish a completed decision.
    val exitLaterShops by lazy { solvers(config.copy(shopPolicy = config.shopPolicy.copy(buyRelics = false))) }
    val support = ShopContinuationSupport(
        boundedExit = if (coinBattleModel && alternatives.any { !it.second.hasNoDownstreamShopsAfter(id) })
            { exit -> evaluate(exit, exitLaterShops) } else null,
        canonicalizeAnonymousShopState = canonicalizeShopState,
        canonicalizeAnonymousExit = canonicalizeExit,
        affineAnonymousClearProb = affineAnonymousClearProb,
        rolesMatterForConcreteExit = planning.passEstimator != null,
        rolesMatterForAnonymousExit = coinBattleModel,
        exitUpperBound = exitUpperBound,
    )
    return OfficialShopContinuationModel({ exit -> evaluate(exit, alternatives) }, support)
}

/** Reuse the same route memo across all candidate wallets and assets from the open shelf. */
internal fun officialShopContinuation(
    planning: LabyrinthRunPlanningContext,
    state: PlanningState,
    config: ScoreTargetGateConfig,
    maxStates: Int = DEFAULT_MAX_DP_STATES,
    checkCancelled: (() -> Unit)? = null,
): ((ShopExitState) -> ShopContinuation)? =
    officialShopContinuationModel(planning, state, config, maxStates, checkCancelled)?.evaluate

/** Reused when a preview, reroll gate and route witness request the same immutable graph. */
private data class OpeningKey(val nodes: Map<Long, LabyrinthMapNode>, val edges: Map<Long, List<Long>>,
    val starts: List<Long>, val ends: Set<Long>, val clear: Set<Long>, val settings: ScoreSettings,
    val difficulty: Int, val gold: Int, val ticks: Long, val discount: Int, val boost: Boolean,
    val reducedIncome: Boolean, val revive: Boolean, val target: Long, val config: ScoreTargetGateConfig,
    val ownedShelfRelics: Set<Int>, val includeDistribution: Boolean, val hardGateOnly: Boolean)

private val openingResults = object : LinkedHashMap<OpeningKey, RouteDpResult>(64, .75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<OpeningKey, RouteDpResult>?) = size > 64
}

/** Follow the original edges, including the product states used to enforce the opening EX count. */
private fun RouteGraph.fixedClearRoute(route: List<LabyrinthMapNode>): RouteGraph? {
    val ids = mutableListOf<Long>()
    var next = starts
    for (node in route) {
        val id = next.firstOrNull { nodes.getValue(it).blockId == node.blockId } ?: return null
        ids += id
        next = children.getValue(id)
    }
    return fixedClearRouteIds(ids)
}

private fun RouteGraph.fixedClearRouteIds(ids: List<Long>): RouteGraph? {
    if (ids.isEmpty() || ids.last() !in clearEnds) return null
    val selected = ids.toSet()
    return RouteGraph(nodes.filterKeys(selected::contains), ids.mapIndexed { i, id -> id to listOfNotNull(ids.getOrNull(i + 1)) }.toMap(),
        listOf(ids.first()), ids, areaEnds.intersect(selected), setOf(ids.last()))
}

private fun RouteGraph.withForcedPrefixAndEdge(prefixIds: List<Long>, forcedNextId: Long): RouteGraph {
    val updatedChildren = children.toMutableMap()
    for (i in 0 until prefixIds.lastIndex) {
        updatedChildren[prefixIds[i]] = listOf(prefixIds[i + 1])
    }
    if (prefixIds.isNotEmpty()) updatedChildren[prefixIds.last()] = listOf(forcedNextId)
    val start = prefixIds.firstOrNull() ?: forcedNextId
    val reachable = mutableSetOf(start)
    for (id in order) if (id in reachable) reachable.addAll(updatedChildren.getValue(id))
    return RouteGraph(nodes.filterKeys(reachable::contains), updatedChildren.filterKeys(reachable::contains), listOf(start),
        order.filter(reachable::contains), areaEnds.intersect(reachable), clearEnds.intersect(reachable))
}

private const val MAX_FEASIBLE_SEARCH_EXPANSIONS = 64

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
    ceilingOnly: Boolean = false,
): OfficialScoreRouteEval {
    val hardGateOnly = !ceilingOnly && allowCeilingShortCircuit && targetScore > 0L &&
        !config.strictProbabilityScreening && !includeDistribution
    val policyTarget = if (hardGateOnly) 0L else targetScore
    val estimator = passEstimator.takeUnless { ceilingOnly && config.ceilingQuantile >= 1.0 }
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
    val anonymousOpening = state == null && estimator == null && zeroRewardNodeIds.isEmpty() && !includeDistribution &&
        shelfModel == null && config.shopPolicy.area4ShelfModel == null && settings == ScoreSettings.currentOfficial() &&
        config.openingBossWinProb > 0.0 && graph.order.all { it in graph.clearEnds || graph.children.getValue(it).isNotEmpty() }
    val openingEvents = mutableMapOf<Boolean, UnknownEventPool>()
    val menus = mutableMapOf<ShopDiscountModel, ShopBaskets>()

    fun newSolver(ids: Set<Int>, routeGraph: RouteGraph = graph, unrestricted: OfficialRouteSolver? = null) = OfficialRouteSolver(
        routeGraph, settings, difficulty, policyTarget, config, state, ids, estimator, shelves, zeroRewardNodeIds,
        // An explicitly supplied uniform shelf remains usable by offline fixtures.
        area4Shelves = config.shopPolicy.area4ShelfModel ?: shelfModel ?: ShopShelfModel.unseenArea4(state?.relicIds.orEmpty()), maxStates = maxStates,
        checkCancelled = checkCancelled, collectDistribution = includeDistribution,
        budget = unrestricted?.takeIf { anonymousOpening }?.budget ?: PlanningBudget(maxStates, checkCancelled, scope = "公会 ${state?.guildId ?: guildId}，难度 $difficulty，目标 $targetScore，" +
            "严格筛选 ${config.strictProbabilityScreening}，图节点 ${routeGraph.order.size}，强化掩码 ${OpeningEconomy.mask(ids)}"),
        openingEconomy = if (anonymousOpening) OpeningEconomy.from(guildId, ids,
            openingTotal = initialGold ?: OpeningEconomy.from(guildId, known ?: setOf(11)).gold) else null,
        unrestricted = unrestricted.takeIf { anonymousOpening },
        baskets = menus,
        eventPool = if (anonymousOpening) openingEvents.getOrPut(41 in ids) {
            UnknownEventPool(settings, config.openingExWinProb, 41 in ids)
        } else null,
    )

    data class BalancePlan(
        val gold: Int,
        val pos: Position,
        val key: OpeningKey?,
        val economics: EconomyKey,
        val ids: Set<Int>,
        var cached: RouteDpResult?,
        var ceiling: FeasibleCeiling? = null,
    ) {
        val upperBound get() = cached?.hardUpperBound ?: requireNotNull(ceiling).score
    }
    data class AlternativePlan(
        val masses: Map<Int, Double>?,
        val balances: List<BalancePlan>,
    )

    val plans = mutableListOf<AlternativePlan>()
    for (ids in alternatives) {
        val supported = supports[OpeningEconomy.mask(ids)]
        if (supports.isNotEmpty() && supported == null) continue
        val opening = OpeningEconomy.from(state?.guildId ?: guildId, ids)
        val assets = Assets(state?.ownedCharacterIds.orEmpty().canonicalRoleIds(),
            state?.relicIds.orEmpty() + opening.relicIds, state?.concreteAssets ?: true, state?.markStacks.orEmpty())
        val openingRandomRelic = if (50005 in opening.relicIds) 1 else 0
        val inferredRelics = if (state == null) 0 else (opening.relicIds - state.relicIds).size + pendingOpeningRandomRelic(state, opening.relicIds)
        val fromLedger = state != null || confirmedPts != 0L || scoreRemainder != 0
        val openingUnits = if ((state?.guildId ?: guildId) == 5) 4L else 3L
        val startTicks = if (fromLedger)
            confirmedPts * 100 + scoreRemainder + inferredRelics.toLong() * settings.relicPts * settings.scoreRates.getValue(difficulty) else
            (openingUnits * settings.unitPts + ((if (31 in ids) 2 else 1) + openingRandomRelic) * settings.relicPts) * settings.scoreRates.getValue(difficulty)
        confirmed = minOf(confirmed, if (fromLedger) confirmedPts else startTicks / 100)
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
            // Only anonymous openings may share results across runs. Every account policy has a state.
            val key = if (!ceilingOnly && state == null && zeroRewardNodeIds.isEmpty() && shelfModel == null)
                OpeningKey(graph.nodes, graph.children, graph.starts, graph.areaEnds, graph.clearEnds, settings,
                    difficulty, gold, startTicks, (if (21 in ids) 25 else 0) + (if (40003 in assets.relics) 10 else 0), 41 in ids,
                    40009 in assets.relics, pos.revive, targetScore, config,
                    if (config.shopPolicy.area4ShelfModel == null) emptySet() else assets.relics, includeDistribution, hardGateOnly) else null
            val economics = EconomyKey(pos, 21 in ids, 41 in ids, ids.takeIf { estimator != null })
            val cached = evaluated[economics] ?: key?.let { k ->
                synchronized(openingResults) {
                    openingResults[k] ?: if (!includeDistribution) openingResults[k.copy(includeDistribution = true)] else null
                }
            }
            BalancePlan(gold, pos, key, economics, ids, cached)
        }
        plans += AlternativePlan(masses, balancePlans)
    }

    val order = Comparator<RouteDpResult> { a, b ->
        val aScore = a.expectedScore.takeIf { it.isFinite() } ?: Double.NEGATIVE_INFINITY
        val bScore = b.expectedScore.takeIf { it.isFinite() } ?: Double.NEGATIVE_INFINITY
        val scoreDiff = aScore - bScore
        if (kotlin.math.abs(scoreDiff) > 1e-9) return@Comparator scoreDiff.compareTo(0.0)
        val aHit = a.probReachTarget.takeIf { it.isFinite() } ?: Double.NEGATIVE_INFINITY
        val bHit = b.probReachTarget.takeIf { it.isFinite() } ?: Double.NEGATIVE_INFINITY
        val hitDiff = aHit - bHit
        if (kotlin.math.abs(hitDiff) > 1e-9) return@Comparator hitDiff.compareTo(0.0)
        val timeDiff = b.expectedTimeSec - a.expectedTimeSec
        if (kotlin.math.abs(timeDiff) > 1e-9) return@Comparator timeDiff.compareTo(0.0)
        0
    }
    val minReachProb = if (state == null) config.minOpeningReachProb else config.minMidRunReachProb
    val buckets = scoreGcd(settings, difficulty).toDouble()
    val openingSolvers = mutableMapOf<Pair<Boolean, Boolean>, OfficialRouteSolver>()
    val restrictedSolvers = mutableMapOf<Pair<Boolean, Boolean>, MutableMap<RouteGraph, OfficialRouteSolver>>()
    fun transitionKey(ids: Set<Int>) = (21 in ids) to (41 in ids)
    val lastOpeningPlan = if (anonymousOpening) plans.associateBy { transitionKey(it.balances.first().ids) } else emptyMap()
    fun policyFor(ids: Set<Int>) = if (anonymousOpening && alternatives.size > 1) {
        // Node 11 sets the initial balance and node 31 the initial receipts/revive. Both are
        // arguments to start(). Only the discount and battle income change the transitions.
        openingSolvers.getOrPut(transitionKey(ids)) { newSolver(ids) }
    } else newSolver(ids)
    data class CeilingKey(val graph: RouteGraph, val gold: Int, val remainder: Long,
        val discount: Boolean, val boost: Boolean, val witness: Boolean)
    val openingCeilings = mutableMapOf<CeilingKey, FeasibleCeiling>()
    fun ceilingFor(bp: BalancePlan, dag: RouteGraph, witness: Boolean, solver: () -> OfficialRouteSolver): FeasibleCeiling {
        if (!anonymousOpening || alternatives.size == 1) return solver().ceiling(bp.pos, witness, dag)
        // Opening upper bounds ignore survival and shift by the already collected whole points.
        val key = CeilingKey(dag, bp.gold, bp.pos.ticks % 100, 21 in bp.ids, 41 in bp.ids, witness)
        val relative = openingCeilings.getOrPut(key) { solver().ceiling(bp.pos.copy(ticks = key.remainder), witness, dag) }
        return relative.copy(score = relative.score + bp.pos.ticks / 100)
    }
    var fullCeiling: Long? = null
    if (ceilingOnly || (allowCeilingShortCircuit && targetScore > 0L)) {
        val ceilingCache = mutableMapOf<EconomyKey, FeasibleCeiling>()
        var maxBound = 0L
        for (plan in plans) {
            for (bp in plan.balances) {
                if (Thread.currentThread().isInterrupted) throw CancellationException("路线规划已取消")
                checkCancelled?.invoke()
                val bound = bp.cached?.hardUpperBound ?: ceilingCache.getOrPut(bp.economics) {
                    val solver = policyFor(bp.ids)
                    ceilingFor(bp, graph, !ceilingOnly && !config.strictProbabilityScreening && targetScore > 0L) { solver }
                        .also { if (solver.usedModel) model = true }
                }.let {
                    bp.ceiling = it
                    it.score
                }
                maxBound = maxOf(maxBound, bound)
            }
        }
        fullCeiling = maxBound
        if (ceilingOnly) {
            val bounds = plans.flatMap { plan -> plan.balances.map { bp ->
                RouteDpResult(emptyList(), emptyMap(), Double.NaN, 0.0, Double.NaN, 0.0,
                    bp.upperBound, 300, buckets, emptyMap())
            } }
            return OfficialScoreRouteEval(bounds.maxBy { it.hardUpperBound }, model, confirmed, bounds)
        }
        if (maxBound < targetScore) {
            for (plan in plans) {
                val conditional = mutableMapOf<Int, RouteDpResult>()
                for (bp in plan.balances) {
                    val result = RouteDpResult(
                        emptyList(), emptyMap(), Double.NaN, 0.0, 0.0, 0.0,
                        bp.upperBound, 300, buckets, emptyMap(),
                    )
                    conditional[bp.gold] = result
                    results += result
                }
                if (plan.masses == null) projections += conditional.values else {
                    val total = plan.masses.values.sum()
                    val weights = conditional.map { (gold, result) -> plan.masses.getValue(gold) / total to result }
                    projections += weights.maxBy { it.first }.second.copy(
                        hardUpperBound = weights.maxOf { it.second.hardUpperBound },
                        scoreDistribution = emptyMap(),
                        expectedScore = weights.sumOf { it.first * it.second.expectedScore },
                        expectedTimeSec = weights.sumOf { it.first * it.second.expectedTimeSec },
                        probReachTarget = weights.sumOf { it.first * it.second.probReachTarget },
                        clearProb = weights.sumOf { it.first * it.second.clearProb },
                    )
                }
            }
            val low = projections.minWith(order)
            return OfficialScoreRouteEval(low.copy(hardUpperBound = maxBound), model, confirmed,
                if (config.strictProbabilityScreening) projections else results)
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
            val policy = policyFor(bp.ids)
            val ceiling = bp.ceiling ?: ceilingFor(bp, graph, targetScore > 0L) { policy }
            fun passesTargetFloor(routeGraph: RouteGraph, solved: OfficialRouteSolver.SolvedStart, bound: FeasibleCeiling): Boolean {
                if (targetScore <= 0L) return true
                if (config.strictProbabilityScreening && solved.hit < minReachProb) return false
                val fixed = routeGraph.fixedClearRouteIds(solved.routeIds) ?: return false
                val routeCeil = if (solved.route == bound.route || fixed == routeGraph) bound.score
                else ceilingFor(bp, fixed, false) { if (anonymousOpening) policy else newSolver(bp.ids, fixed) }.score
                if (routeCeil < targetScore) return false
                return !config.strictProbabilityScreening || solved.hit >= minReachProb
            }
            fun selectBestFeasible(initialSolved: OfficialRouteSolver.SolvedStart): OfficialRouteSolver.SolvedStart {
                if (targetScore <= 0L || ceiling.score < targetScore || passesTargetFloor(graph, initialSolved, ceiling)) {
                    return initialSolved
                }
                class Partition(
                    val subGraph: RouteGraph,
                    val fixedLen: Int,
                    val subCeiling: FeasibleCeiling,
                    val solver: OfficialRouteSolver,
                ) {
                    val solved by lazy { solver.start(bp.pos).also { model = model || solver.usedModel } }
                    val score = solver.openingExpectedScore(bp.pos) ?: solved.score
                }
                val queue = java.util.PriorityQueue<Partition> { a, b ->
                    val scoreDiff = b.score - a.score
                    if (kotlin.math.abs(scoreDiff) > 1e-9) return@PriorityQueue scoreDiff.compareTo(0.0)
                    val hitDiff = b.solved.hit - a.solved.hit
                    if (kotlin.math.abs(hitDiff) > 1e-9) return@PriorityQueue hitDiff.compareTo(0.0)
                    a.solved.time.compareTo(b.solved.time)
                }
                fun enqueueBranch(parent: RouteGraph, prefix: List<Long>, forcedNext: Long, nextFixedLen: Int) {
                    val restricted = parent.withForcedPrefixAndEdge(prefix, forcedNext)
                    val subSolver by lazy {
                        if (anonymousOpening && alternatives.size > 1) {
                            restrictedSolvers.getOrPut(transitionKey(bp.ids)) { mutableMapOf() }
                                .getOrPut(restricted) { newSolver(bp.ids, restricted, policy) }
                        } else newSolver(bp.ids, restricted, policy)
                    }
                    val subCeil = ceilingFor(bp, restricted, false) { if (anonymousOpening) policy else subSolver }
                    if (subCeil.score < targetScore) return
                    // A fixed route with zero hit cannot improve the maximum-E incumbent,
                    // even when no candidate meets the strict probability floor.
                    if (config.strictProbabilityScreening && minReachProb > 0 && subSolver.fixedOpeningMissesTarget(bp.pos)) return
                    queue.add(Partition(restricted, nextFixedLen, subCeil, subSolver))
                }
                fun expand(subGraph: RouteGraph, fixedLen: Int, routeIds: List<Long>) {
                    if (routeIds.isEmpty()) return
                    if (fixedLen == 0 && subGraph.starts.size > 1) {
                        for (altStart in subGraph.starts) {
                            if (altStart != routeIds[0]) enqueueBranch(subGraph, emptyList(), altStart, 1)
                        }
                    }
                    val startFork = maxOf(0, fixedLen - 1)
                    for (i in startFork until routeIds.lastIndex) {
                        val u = routeIds[i]
                        val chosenChild = routeIds[i + 1]
                        val uChildren = subGraph.children.getValue(u)
                        if (uChildren.size <= 1) continue
                        val prefix = routeIds.subList(0, i + 1)
                        for (altChild in uChildren) {
                            if (altChild != chosenChild) enqueueBranch(subGraph, prefix, altChild, i + 2)
                        }
                    }
                }
                expand(graph, 0, initialSolved.routeIds)
                var bestHitCandidate = initialSolved
                var expansions = 0
                while (queue.isNotEmpty() && expansions < MAX_FEASIBLE_SEARCH_EXPANSIONS) {
                    checkPlanningCancellation(checkCancelled)
                    val top = queue.poll()
                    expansions++
                    if (passesTargetFloor(top.subGraph, top.solved, top.subCeiling)) return top.solved
                    if (top.solved.hit > bestHitCandidate.hit + 1e-9 ||
                        (kotlin.math.abs(top.solved.hit - bestHitCandidate.hit) <= 1e-9 && top.solved.score > bestHitCandidate.score + 1e-9)
                    ) {
                        bestHitCandidate = top.solved
                    }
                    expand(top.subGraph, top.fixedLen, top.solved.routeIds)
                }
                if (queue.isNotEmpty()) AppLogger.w("PathB", "路线候选展开达到上限 $expansions，公会 ${state?.guildId ?: guildId}，" +
                    "难度 $difficulty，目标 $targetScore，严格筛选 ${config.strictProbabilityScreening}")
                if (config.strictProbabilityScreening) {
                    return if (queue.isNotEmpty()) bestHitCandidate.copy(hit = Double.NaN) else bestHitCandidate
                }
                val witnessGraph = graph.fixedClearRoute(ceiling.route) ?: return initialSolved
                val fixedSolver = newSolver(bp.ids, witnessGraph)
                return fixedSolver.start(bp.pos).copy(route = ceiling.route).also {
                    model = model || fixedSolver.usedModel
                }
            }
            val v = try {
                selectBestFeasible(policy.start(bp.pos))
            } catch (e: OfficialRouteSolverBudgetExceededException) {
                if (!hardGateOnly) {
                    e.hardUpperBound = fullCeiling ?: ceiling.score
                    throw e
                }
                // The ceiling pass has already finished for every supported opening balance.
                AppLogger.w("PathB", "路线评估超预算，采用已验证的达标上界路线（公会 ${state?.guildId ?: guildId}，难度 $difficulty，目标 $targetScore）")
                val legal = plans.flatMap { it.balances }.filter { it.cached != null || it.ceiling != null }
                    .maxByOrNull { it.upperBound }
                val witness = legal?.cached ?: RouteDpResult(legal?.ceiling?.route ?: ceiling.route, emptyMap(),
                    Double.NaN, 0.0, Double.NaN, 0.0, legal?.upperBound ?: ceiling.score, 300, buckets, emptyMap())
                val alternatives = plans.flatMap { plan -> plan.balances.map {
                    witness.copy(hardUpperBound = it.cached?.hardUpperBound ?: it.ceiling?.score ?: ceiling.score)
                } }
                return OfficialScoreRouteEval(witness, false, confirmed, alternatives)
            }
            model = model || policy.usedModel
            val result = RouteDpResult(v.route, v.distribution, v.score, v.clear,
                if (hardGateOnly) Double.NaN else v.hit, v.time, ceiling.score, 300, buckets, emptyMap())
            conditional[bp.gold] = result
            results += result
            evaluated[bp.economics] = result
            if (bp.key != null) synchronized(openingResults) { openingResults[bp.key] = result }
        }
        val key = transitionKey(plan.balances.first().ids)
        if (lastOpeningPlan[key] === plan) {
            openingSolvers.remove(key)
            restrictedSolvers.remove(key)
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
                hardUpperBound = weights.maxOf { it.second.hardUpperBound },
                expectedScore = weights.sumOf { it.first * it.second.expectedScore },
                expectedTimeSec = weights.sumOf { it.first * it.second.expectedTimeSec },
                probReachTarget = weights.sumOf { it.first * it.second.probReachTarget },
                clearProb = weights.sumOf { it.first * it.second.clearProb })
        }
    }
    // Missing ownership has no calibrated prior. Report the conservative policy projection and
    // test the gate across supported alternatives, keeping the largest feasible ceiling.
    val low = projections.minWith(order)
    val bound = results.maxOf { it.hardUpperBound }
    // Known wallet odds are one probability forecast. Only unweighted alternatives remain ambiguous.
    val gateAlternatives = if (config.strictProbabilityScreening) projections else results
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
            val common = exits.mapNotNull { exit ->
                val choices = listOf(exit)
                val restricted = RouteGraph(graph.nodes, parent?.let { graph.children + (it to choices) } ?: graph.children,
                    if (parent == null) choices else graph.starts, graph.order, graph.areaEnds, graph.clearEnds)
                try {
                    evaluateOfficialScoreRoute(restricted, difficulty, settings, guildId, enhanceNodeIds, state, passEstimator,
                        config, initialGold, zeroRewardNodeIds, confirmedPts, scoreRemainder, shelfModel, targetScore,
                        maxStates, checkCancelled, allowCeilingShortCircuit, includeDistribution)
                } catch (e: OfficialRouteSolverBudgetExceededException) {
                    if (!hardGateOnly) {
                        e.hardUpperBound = bound
                        throw e
                    }
                    null
                }
            }.filter { !hardGateOnly || it.dp.hardUpperBound >= targetScore }
                .maxWithOrNull { a, b -> order.compare(a.dp, b.dp) }
            if (common != null) return common.copy(dp = common.dp.copy(hardUpperBound = bound),
                alternatives = common.alternatives.zip(gateAlternatives) { chosen, legal -> chosen.copy(hardUpperBound = legal.hardUpperBound) })
        }
    }
    val route = if (hardGateOnly && results.none { it.bestRoute == low.bestRoute && it.hardUpperBound >= targetScore })
        results.filter { it.hardUpperBound >= targetScore }.maxWith(order) else low
    return OfficialScoreRouteEval(route.copy(hardUpperBound = bound), model, confirmed, gateAlternatives)
}

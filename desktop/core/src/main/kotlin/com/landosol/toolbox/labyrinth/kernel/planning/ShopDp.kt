package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.canonicalLabyrinthRoleId
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class ShopDiscountModel(
    val enhanceNode21: Boolean = false,
    val relic40003: Boolean = false,
    val extraDiscountPct: Int = 0,
) {
    init {
        require(extraDiscountPct >= 0)
    }

    private val pct: Int = minOf(90, (if (enhanceNode21) 25 else 0) + (if (relic40003) 10 else 0) + extraDiscountPct)
    val rate: Double get() = pct / 100.0

    fun price(basePrice: Int): Int = Math.floorDiv(basePrice.toLong() * (100 - pct), 100L).toInt()
}

enum class ShopItemKind { RELIC_1STAR, RELIC_2STAR, RELIC_3STAR, RELIC_4STAR, ROLE_IMPRINT, ROLE_CHOICE_IMPRINT }

@Serializable
data class ShopItem(
    val itemId: String,
    val kind: ShopItemKind,
    val basePrice: Int,
    val extraBattlePts: Double = 0.0,
    val relicId: Int? = null,
    /** Known role awarded by an observed imprint. itemId identifies the offer. */
    val characterId: String? = null,
    val collectionCount: Int = 1,
    val markAward: RelicMarkAward? = null,
    val choicePool: Set<String> = emptySet(),
    /** Exact displayed price, when independently known. Simulated shelves use base prices. */
    val observedPrice: Int? = null,
) {
    init {
        require(basePrice >= 0 && extraBattlePts.isFinite() && collectionCount >= 0 &&
            (observedPrice == null || observedPrice >= 0))
    }

    internal val isRelic: Boolean
        get() = kind != ShopItemKind.ROLE_IMPRINT && kind != ShopItemKind.ROLE_CHOICE_IMPRINT
}

/** Weighted whole shelves preserve correlations between offers after a refresh or at a later shop. */
@Serializable
data class ShopShelfModel(
    val shelves: List<Pair<Double, List<ShopItem>>> = listOf(
        0.5 to listOf(
            ShopItem("ROLE_IMPRINT", ShopItemKind.ROLE_IMPRINT, 1200),
            ShopItem("RELIC_1STAR", ShopItemKind.RELIC_1STAR, 1800),
        ),
        0.5 to listOf(
            ShopItem("ROLE_CHOICE_IMPRINT", ShopItemKind.ROLE_CHOICE_IMPRINT, 2800),
            ShopItem("RELIC_2STAR", ShopItemKind.RELIC_2STAR, 2800),
        ),
    ),
    val feasibleShelves: List<List<ShopItem>> = shelves.filter { it.first > 0 }.map { it.second },
) {
    init {
        require(shelves.all { (p, _) -> p in 0.0..1.0 } && abs(shelves.sumOf { it.first } - 1.0) <= 1e-12)
    }

    companion object {
        private const val REGULAR_SHOP_POOL_1STAR = 25
        private const val REGULAR_SHOP_POOL_2STAR = 25
        private const val REGULAR_SHOP_POOL_3STAR = 25
        private const val WEIGHT_1STAR = 65.0
        private const val WEIGHT_2STAR = 30.0
        private const val WEIGHT_3STAR = 5.0
        private const val MIN_SHELF_PROB = 1e-4

        private val REMAINING_POOL_CACHE = ConcurrentHashMap<Triple<Int, Int, Int>, ShopShelfModel>()

        fun liveCalibrated(): ShopShelfModel = LIVE_CALIBRATED_SHELVES

        /** Area 4 is outside the regular calibration. Repeat only its identified assortment. */
        internal fun forArea4(identified: List<ShopItem>): ShopShelfModel = ShopShelfModel(
            listOf(1.0 to identified.map { it.copy(relicId = null, characterId = null, markAward = null,
                choicePool = emptySet(), extraBattlePts = 0.0, observedPrice = null) }),
        )

        // Three rows of three. Before observation each row's variable slot uses an equal
        // relic/imprint prior. Collapse the eight row arrangements by relic count.
        internal val unseenArea4 = ShopShelfModel(listOf(1, 3, 3, 1).mapIndexed { relicSlots, weight ->
            val shelf = List(relicSlots) { ShopItem("area4-relic-$it", ShopItemKind.RELIC_1STAR, 1800) } +
                List(9 - relicSlots) { ShopItem("area4-imprint-$it", ShopItemKind.ROLE_IMPRINT, 1200) }
            weight / 8.0 to shelf
        })

        /**
         * Exact weighted without-replacement 3-slot relic shelf distribution over the remaining
         * regular shop pool `(rem1, rem2, rem3)` with per-relic star weights `65 : 30 : 5`
         * (calibrated against 1,793 live non-Area-4 shelves / 5,379 relic offers + owned snapshots).
         */
        fun forRemainingRelicPool(rem1: Int, rem2: Int, rem3: Int): ShopShelfModel {
            val r1 = rem1.coerceAtLeast(0)
            val r2 = rem2.coerceAtLeast(0)
            val r3 = rem3.coerceAtLeast(0)
            if (r1 + r2 + r3 <= 0) return LIVE_CALIBRATED_SHELVES
            val key = Triple(r1, r2, r3)
            return REMAINING_POOL_CACHE.getOrPut(key) {
                buildWeightedWithoutReplacementShelves(r1, r2, r3)
            }
        }

        /**
         * Depletes the regular 25/25/25 purchasable relic pool by [ownedRelicIds]
         * (excluding 4xxxx/5xxxx guild relics and 3x006 4★ relics) and returns the resulting shelf model.
         */
        fun forOwnedRelics(ownedRelicIds: Set<Int>): ShopShelfModel {
            if (ownedRelicIds.isEmpty()) return forRemainingRelicPool(
                REGULAR_SHOP_POOL_1STAR,
                REGULAR_SHOP_POOL_2STAR,
                REGULAR_SHOP_POOL_3STAR,
            )
            val owned1 = ownedRelicIds.count { it in 10_000..19_999 }
            val owned2 = ownedRelicIds.count { it in 20_000..29_999 }
            val owned3 = ownedRelicIds.count { it in 31_001..35_999 && it % 10 != 6 }
            val rem1 = (REGULAR_SHOP_POOL_1STAR - owned1).coerceIn(0, REGULAR_SHOP_POOL_1STAR)
            val rem2 = (REGULAR_SHOP_POOL_2STAR - owned2).coerceIn(0, REGULAR_SHOP_POOL_2STAR)
            val rem3 = (REGULAR_SHOP_POOL_3STAR - owned3).coerceIn(0, REGULAR_SHOP_POOL_3STAR)
            if (rem1 + rem2 + rem3 < 3) return liveCalibrated()
            return forRemainingRelicPool(rem1, rem2, rem3)
        }

        fun fromObservations(observations: Iterable<Iterable<ShopItem>>): ShopShelfModel {
            val shelves = observations.map { it.toList() }
            return ShopShelfModel(shelves.groupingBy { it }.eachCount().map { (shelf, count) ->
                count.toDouble() / shelves.size to shelf
            })
        }

        private fun buildWeightedWithoutReplacementShelves(r1: Int, r2: Int, r3: Int): ShopShelfModel {
            val weights = doubleArrayOf(WEIGHT_1STAR, WEIGHT_2STAR, WEIGHT_3STAR)
            val counts = intArrayOf(r1, r2, r3)
            val kinds = arrayOf(ShopItemKind.RELIC_1STAR, ShopItemKind.RELIC_2STAR, ShopItemKind.RELIC_3STAR)
            val grouped = linkedMapOf<Triple<Int, Int, Int>, Double>()

            fun draw(slot: Int, prob: Double, p0: Int, p1: Int, p2: Int) {
                if (slot == 3) {
                    val sorted = intArrayOf(p0, p1, p2).apply { sort() }
                    val triple = Triple(sorted[0], sorted[1], sorted[2])
                    grouped[triple] = (grouped[triple] ?: 0.0) + prob
                    return
                }
                val totalWeight = counts[0] * weights[0] + counts[1] * weights[1] + counts[2] * weights[2]
                if (totalWeight <= 0.0) {
                    draw(slot + 1, prob, p0, p1, p2)
                    return
                }
                for (star in 0..2) {
                    val c = counts[star]
                    if (c <= 0) continue
                    val branchProb = prob * (c * weights[star] / totalWeight)
                    counts[star] = c - 1
                    when (slot) {
                        0 -> draw(1, branchProb, star + 1, p1, p2)
                        1 -> draw(2, branchProb, p0, star + 1, p2)
                        else -> draw(3, branchProb, p0, p1, star + 1)
                    }
                    counts[star] = c
                }
            }

            draw(0, 1.0, 0, 0, 0)
            val filtered = grouped.entries
                .filter { it.value >= MIN_SHELF_PROB }
                .ifEmpty { grouped.entries.toList() }
                .sortedByDescending { it.value }
            val rawSum = filtered.sumOf { it.value }
            val normalizedProbs = filtered.map { it.value / rawSum }.toMutableList()
            val residual = 1.0 - normalizedProbs.sum()
            if (normalizedProbs.isNotEmpty() && abs(residual) > 0.0) {
                normalizedProbs[0] = (normalizedProbs[0] + residual).coerceIn(0.0, 1.0)
            }
            fun shelf(triple: Triple<Int, Int, Int>): List<ShopItem> {
                val relicKinds = listOf(triple.first, triple.second, triple.third)
                    .filter { it in 1..3 }.map { kinds[it - 1] }
                return calibratedShelf(*relicKinds.toTypedArray())
            }
            val shelves = filtered.mapIndexed { idx, (triple, _) -> normalizedProbs[idx] to shelf(triple) }
            return ShopShelfModel(shelves, grouped.keys.map(::shelf))
        }
    }
}

@Serializable
data class ShopPlanningPolicy(
    val refreshEnabled: Boolean = true,
    val refreshFromArea: Int = 5,
    val maxRefreshes: Int = 2,
    val refreshLimitsByArea: Map<Int, Int> = DEFAULT_AREA_LIMITS,
    val area4ShelfModel: ShopShelfModel? = null,
    val purchaseSeconds: Double = 2.0,
    val choiceImprintSeconds: Double = 4.0,
    val buyRelics: Boolean = true,
) {
    init {
        require(purchaseSeconds.isFinite() && purchaseSeconds >= 0 && choiceImprintSeconds.isFinite() && choiceImprintSeconds >= 0)
    }

    fun refreshLimit(area: Int, settings: ScoreSettings): Int =
        if (buyRelics && refreshEnabled && area >= refreshFromArea)
            minOf(refreshLimitsByArea[area] ?: maxRefreshes, maxRefreshes).coerceIn(0, settings.maxShopRefreshes)
        else 0

    internal fun purchaseTime(item: ShopItem): Double =
        if (item.kind == ShopItemKind.ROLE_CHOICE_IMPRINT) choiceImprintSeconds else purchaseSeconds

    internal fun area4Stock(observed: List<ShopItem>? = null): ShopShelfModel =
        if (!observed.isNullOrEmpty()) ShopShelfModel.forArea4(observed) else area4ShelfModel ?: ShopShelfModel.unseenArea4

    companion object {
        val DEFAULT_AREA_LIMITS = mapOf(3 to 1)
    }
}

private fun calibratedShelf(vararg relicKinds: ShopItemKind): List<ShopItem> =
    relicKinds.mapIndexed { index, kind ->
        val price = when (kind) {
            ShopItemKind.RELIC_1STAR -> 1800
            ShopItemKind.RELIC_2STAR -> 2800
            ShopItemKind.RELIC_3STAR -> 3800
            else -> 9999
        }
        ShopItem("${kind.name}_$index", kind, price)
    } + listOf(
        ShopItem("ROLE_IMPRINT_0", ShopItemKind.ROLE_IMPRINT, 1200),
        ShopItem("ROLE_IMPRINT_1", ShopItemKind.ROLE_IMPRINT, 1200),
        ShopItem("ROLE_CHOICE_IMPRINT_0", ShopItemKind.ROLE_CHOICE_IMPRINT, 2800),
    )

// Fallback mid-run shelf distribution matching 1,793 non-Area-4 shelves / 5,379 relic offers
// (1★ ~59.8%, 2★ ~34.4%, 3★ ~5.9%) under 65:30:5 weighted without-replacement from (18, 22, 23).
private val LIVE_CALIBRATED_SHELVES: ShopShelfModel by lazy {
    ShopShelfModel.forRemainingRelicPool(18, 22, 23)
}

/** Wallet totals reflect the selected purchases on the visible shelf before any refresh fee. */
data class ShopPlanResult(
    val buyIndices: List<Int>,
    val shouldRefresh: Boolean,
    val expectedPts: Double,
    val spentGold: Int,
    val remainingGold: Int,
)

data class ShopPlanEvaluation(
    val plan: ShopPlanResult,
    val refreshCost: Int,
    val expectedValue: Double,
)

private val defaultShelves = ShopShelfModel()

private fun efficiency(price: Int, gain: Double): Double =
    if (gain > 0.0) price / gain else Double.POSITIVE_INFINITY

fun clearanceLadder(
    items: Iterable<ShopItem>,
    gold: Int,
    settings: ScoreSettings = ScoreSettings.currentOfficial(),
    difficulty: Int = 5,
    discountModel: ShopDiscountModel = ShopDiscountModel(),
    coinRetentionValueFn: ((Int) -> Double)? = null,
): List<ShopItem> {
    val unitPts = unitDeltaPts(settings, difficulty)
    val relicPts = relicDeltaPts(settings, difficulty)
    fun gain(item: ShopItem) =
        item.collectionCount.toDouble() * (if (item.isRelic) relicPts else unitPts) + item.extraBattlePts

    var wallet = gold
    return buildList {
        for (item in items.sortedBy { efficiency(discountModel.price(it.basePrice), gain(it)) }) {
            val price = discountModel.price(item.basePrice)
            if (price > wallet) continue
            val opportunity = coinRetentionValueFn?.let { it(wallet) - it(wallet - price) } ?: 0.0
            if (gain(item) > opportunity) {
                add(item)
                wallet -= price
            }
        }
    }
}

private data class ShopWallet(val gold: Int, val owned: Set<String>, val remainder: Int)

private data class VisibleShop(
    val shelf: List<ShopItem>,
    val wallet: ShopWallet,
    val shops: Int,
    val refreshCount: Int,
    val bought: Set<Int>,
    val refreshAvailable: Boolean,
)

private class ShopDp(
    settings: ScoreSettings,
    difficulty: Int,
    private val discount: ShopDiscountModel,
    shelfModel: ShopShelfModel,
    maxRefreshes: Int,
    private val retention: ((Int) -> Double)? = null,
    private val futureRefreshAvailable: List<Boolean> = emptyList(),
    private val visits: List<ReachableShop> = emptyList(),
    private val area4: ShopShelfModel? = null,
    private val budget: PlanningBudget = PlanningBudget(DEFAULT_MAX_DP_STATES),
) {
    private data class Decision(val value: Double, val action: Int, val role: String? = null)
    private data class Purchase(val next: VisibleShop, val pts: Long)
    private data class Future(val wallet: ShopWallet, val shops: Int)

    private val fees = settings.shopRefreshCosts
    private val refreshLimit = minOf(settings.maxShopRefreshes, maxRefreshes)
    private val shelves = shelfModel.shelves.filter { it.first > 0.0 }
    private fun visit(shops: Int) = visits.getOrNull(visits.size - shops)
    private fun shelves(shops: Int) = if (visit(shops)?.area == 4 && area4 != null) area4.shelves else shelves
    private val rate = settings.scoreRates.getValue(difficulty)
    private val unitTicks = settings.unitPts.toLong() * rate
    private val relicTicks = settings.relicPts.toLong() * rate
    private val decisions = HashMap<VisibleShop, Decision>()
    private val futureValues = HashMap<Future, Double>()
    private val visibleScores = HashMap<VisibleShop, Map<Long, Double>>()
    private val futureScores = HashMap<Future, Map<Long, Double>>()

    init {
        require(maxRefreshes >= 0 && fees.all { it >= 0 })
    }

    private fun purchase(state: VisibleShop, index: Int, choice: String? = null): Purchase {
        val item = state.shelf[index]
        val wallet = state.wallet
        val role = (choice ?: item.characterId)?.takeIf { !item.isRelic && item.collectionCount > 0 }
        val count = item.collectionCount - if (role != null && role in wallet.owned) 1 else 0
        val ticks = wallet.remainder + count * (if (item.isRelic) relicTicks else unitTicks)
        val after = ShopWallet(
            wallet.gold - discount.price(item.basePrice),
            if (role == null) wallet.owned else wallet.owned + role,
            Math.floorMod(ticks, 100L).toInt(),
        )
        return Purchase(state.copy(wallet = after, bought = state.bought + index), Math.floorDiv(ticks, 100L))
    }

    private fun future(wallet: ShopWallet, shops: Int): List<Pair<Double, VisibleShop>> {
        val allow = futureRefreshAvailable.getOrNull(futureRefreshAvailable.size - shops) ?: true
        return shelves(shops).map { (p, shelf) -> p to VisibleShop(shelf, wallet, shops, visit(shops)?.refreshesUsed ?: 0, emptySet(), allow) }
    }

    private fun refresh(state: VisibleShop): List<Pair<Double, VisibleShop>> {
        val wallet = state.wallet.copy(gold = state.wallet.gold - fees[state.refreshCount])
        return shelves(state.shops).map { (p, shelf) ->
            p to VisibleShop(shelf, wallet, state.shops, state.refreshCount + 1, emptySet(), true)
        }
    }

    private fun futureValue(wallet: ShopWallet, shops: Int): Double =
        futureValues.getOrPut(Future(wallet, shops)) {
            budget.reserve()
            if (shops == 0) retention?.invoke(wallet.gold) ?: 0.0
            else future(wallet, shops).sumOf { (p, visible) -> p * decision(visible).value }
        }

    private fun decision(state: VisibleShop): Decision = decisions.getOrPut(state) {
        budget.reserve()
        var best = Decision(futureValue(state.wallet, state.shops - 1), EXIT)
        for ((index, item) in state.shelf.withIndex()) {
            if (index in state.bought || discount.price(item.basePrice) > state.wallet.gold) continue
            if (index > 0 && (index - 1) !in state.bought) {
                val prev = state.shelf[index - 1]
                if (prev.characterId == null && item.characterId == null &&
                    prev.relicId == null && item.relicId == null &&
                    prev.choicePool == item.choicePool && prev.kind == item.kind && prev.basePrice == item.basePrice &&
                    prev.extraBattlePts == item.extraBattlePts && prev.collectionCount == item.collectionCount
                ) continue
            }
            val roles = if (item.choicePool.isEmpty()) listOf(item.characterId) else item.choicePool - state.wallet.owned
            for (role in roles) {
                val (next, pts) = purchase(state, index, role)
                val value = pts + item.extraBattlePts + decision(next).value
                if (value > best.value) best = Decision(value, index, role)
            }
        }
        if (state.refreshAvailable && state.refreshCount < minOf(refreshLimit, visit(state.shops)?.maxRefreshes ?: refreshLimit) && fees[state.refreshCount] <= state.wallet.gold) {
            val value = refresh(state).sumOf { (p, next) -> p * decision(next).value }
            if (value > best.value) best = Decision(value, REFRESH)
        }
        best
    }

    private fun mix(states: List<Pair<Double, VisibleShop>>): Map<Long, Double> = buildMap {
        for ((weight, state) in states) {
            for ((pts, p) in visibleDistribution(state)) {
                if (pts !in this) budget.reserve()
                put(pts, (get(pts) ?: 0.0) + weight * p)
            }
        }
    }

    private fun visibleDistribution(state: VisibleShop): Map<Long, Double> = visibleScores.getOrPut(state) {
        budget.reserve()
        when (val action = decision(state).action) {
            EXIT -> distribution(state.wallet, state.shops - 1)
            REFRESH -> mix(refresh(state))
            else -> {
                val (next, pts) = purchase(state, action, decision(state).role)
                visibleDistribution(next).let { pmf ->
                    budget.reserve(pmf.size)
                    pmf.mapKeys { (later, _) -> pts + later }
                }
            }
        }
    }

    fun distribution(wallet: ShopWallet, shops: Int): Map<Long, Double> = futureScores.getOrPut(Future(wallet, shops)) {
        budget.reserve()
        if (shops == 0) mapOf(0L to 1.0) else mix(future(wallet, shops))
    }

    fun plan(initial: VisibleShop): ShopPlanEvaluation {
        var state = initial
        val initialDecision = decision(state)
        var action = initialDecision.action
        val indices = mutableListOf<Int>()
        while (action >= 0) {
            indices += action
            state = purchase(state, action, decision(state).role).next
            action = decision(state).action
        }
        val buyIndices = indices.sortedBy { index ->
            val item = initial.shelf[index]
            val pts = (if (item.isRelic) relicTicks else unitTicks) / 100.0
            efficiency(discount.price(item.basePrice), item.collectionCount * pts + item.extraBattlePts)
        }
        val shouldRefresh = action == REFRESH
        val planResult = ShopPlanResult(
            buyIndices, shouldRefresh, visibleDistribution(initial).mean(),
            initial.wallet.gold - state.wallet.gold, state.wallet.gold,
        )
        return ShopPlanEvaluation(
            plan = planResult,
            refreshCost = if (shouldRefresh) fees[initial.refreshCount] else 0,
            expectedValue = initialDecision.value,
        )
    }

    private companion object {
        const val EXIT = -1
        const val REFRESH = -2
    }
}

private fun Map<Long, Double>.mean(): Double = entries.sumOf { (pts, p) -> pts * p }

data class ShopStockVersion(val visit: Long, val generation: Long)

data class ShopRefreshQuote(val stock: ShopStockVersion, val usedBefore: Int, val expectedFee: Int)

sealed interface ShopFirstAction {
    data class Buy(val offerKey: String, val characterId: String? = null) : ShopFirstAction
    data class Refresh(val quote: ShopRefreshQuote) : ShopFirstAction
    data object Exit : ShopFirstAction
}

internal data class ShopExitState(
    val gold: Int,
    val scoreTicks: Long,
    val roles: Set<String>,
    val relics: Set<Int>,
    val marks: Map<com.landosol.toolbox.labyrinth.LabyrinthRelicMark, Int>,
    val reviveAvailable: Boolean,
    val concreteAssets: Boolean = true,
    val eligibleOwnedRoles: Set<String> = emptySet(),
)

internal data class ShopContinuation(
    val expectedScore: Double,
    val hitProbability: Double,
    val timeSeconds: Double,
    val usedBattleModel: Boolean = false,
)

internal data class GlobalShopPlan(
    val firstAction: ShopFirstAction,
    val value: ShopContinuation,
    /** Conditional exits under the selected policy, including future observed refresh outcomes. */
    val exitStates: Lazy<Set<ShopExitState>> = lazyOf(emptySet()),
)

internal data class ShopContinuationSupport(
    val canonicalizeAnonymousShopState: ((ShopExitState) -> ShopExitState)? = null,
    val canonicalizeAnonymousExit: ((ShopExitState) -> ShopExitState)? = null,
    /**
     * When non-null (targetScore <= 0, linear anonymous continuation), returns the exact clear probability
     * `c` such that adding `deltaPts * 100` to `scoreTicks` adds `c * deltaPts` to `expectedScore`
     * without changing optimal anonymous decisions.
     */
    val affineAnonymousClearProb: ((ShopExitState) -> Double?)? = null,
    /** False when the continuation cannot distinguish concrete roles (e.g. no battle estimator). */
    val rolesMatterForConcreteExit: Boolean = true,
    val rolesMatterForAnonymousExit: Boolean = false,
    /** Exact admissible upper bound on objective(onExit(state) + extraTimeSeconds), or null if unavailable. */
    val exitUpperBound: ((ShopExitState, Double) -> Double?)? = null,
    /** Feasible route policy for the first completed candidates when later shops are expensive. */
    val boundedExit: ((ShopExitState) -> ShopContinuation)? = null,
)

/** Live whole-shop policy. Cash matters through onExit even when the current shop can refresh. */
internal fun planGlobalShopVisit(
    offers: List<ShopItem>,
    initial: ShopExitState,
    settings: ScoreSettings,
    difficulty: Int,
    discountFor: (ShopExitState) -> ShopDiscountModel,
    shelfModel: ShopShelfModel,
    stock: ShopStockVersion,
    used: Int,
    isLastReachableShop: Boolean,
    area: Int,
    refreshButtonEnabled: Boolean,
    targetScore: Long,
    config: ScoreTargetGateConfig = ScoreTargetGateConfig(),
    onExit: ((ShopExitState) -> ShopContinuation)? = null,
    continuationSupport: ShopContinuationSupport = ShopContinuationSupport(),
    maxStates: Int = DEFAULT_MAX_DP_STATES,
    checkCancelled: (() -> Unit)? = null,
    budget: PlanningBudget = PlanningBudget(maxStates, checkCancelled),
    onBestPlan: ((GlobalShopPlan) -> Unit)? = null,
    onDirectExitsScored: (() -> Unit)? = null,
): GlobalShopPlan {
    require(used >= 0 && initial.gold >= 0 && offers.map { it.itemId }.distinct().size == offers.size)
    require(isLastReachableShop || onExit != null)
    val rate = settings.scoreRates.getValue(difficulty)
    val refreshLimit = config.shopPolicy.refreshLimit(area, settings)
    val positiveShelves = shelfModel.shelves.filter { it.first > 0.0 }
    val anonymousRefreshes = positiveShelves.all { (_, items) ->
        items.all {
            it.relicId == null && it.characterId == null && it.markAward == null &&
                it.choicePool.isEmpty() && it.observedPrice == null
        }
    }

    val exits = HashMap<ShopExitState, ShopContinuation>()
    data class RefreshKey(val state: ShopExitState, val count: Int)
    val anonRefreshCache = HashMap<RefreshKey, ShopContinuation>()
    val anonNonEmptyCache = HashMap<RefreshKey, Array<ShopContinuation?>>()
    val visitedAnon = HashMap<Pair<ShopExitState, Int>, Pair<Double, Int>>()
    data class FallbackPosition(val assets: ShopExitState, val shelf: List<ShopItem>, val used: Int)
    val fallbackPlans = HashMap<FallbackPosition, GlobalShopPlan>()
    var stepCounter = 0
    fun checkStep(newState: Boolean = false) {
        if (newState) budget.reserve()
        if ((stepCounter++ and 0x3F) != 0) return
        if (Thread.currentThread().isInterrupted) throw CancellationException("商店规划已取消")
        checkCancelled?.invoke()
    }

    fun objective(value: ShopContinuation) = if (targetScore > 0)
        value.hitProbability - config.lambdaRate * value.timeSeconds else value.expectedScore

    fun betterValue(candidate: ShopContinuation, best: ShopContinuation): Boolean {
        val difference = objective(candidate) - objective(best)
        return difference > 1e-9 || (abs(difference) <= 1e-9 &&
            candidate.timeSeconds + 1e-9 < best.timeSeconds)
    }

    fun better(candidate: GlobalShopPlan, best: GlobalShopPlan): Boolean = betterValue(candidate.value, best.value)

    fun invokeExit(state: ShopExitState): ShopContinuation =
        onExit?.invoke(state) ?: Math.floorDiv(state.scoreTicks, 100L).let {
            ShopContinuation(it.toDouble(), if (it >= targetScore) 1.0 else 0.0, 0.0)
        }

    if (!config.shopPolicy.buyRelics) return GlobalShopPlan(ShopFirstAction.Exit, invokeExit(initial), lazyOf(setOf(initial)))
        .also { onBestPlan?.invoke(it) }

    fun exitValue(shopState: ShopExitState): ShopContinuation {
        val state = if (shopState.eligibleOwnedRoles.isEmpty()) shopState else shopState.copy(eligibleOwnedRoles = emptySet())
        checkStep()
        if (!state.concreteAssets) {
            val canonical = continuationSupport.canonicalizeAnonymousExit?.invoke(state)
                ?: continuationSupport.canonicalizeAnonymousShopState?.invoke(state)
                ?: state
            val clearProb = continuationSupport.affineAnonymousClearProb?.invoke(canonical)
            if (clearProb != null) {
                val wholePts = Math.floorDiv(canonical.scoreTicks, 100L)
                val remTicks = Math.floorMod(canonical.scoreTicks, 100L)
                val key = if (wholePts == 0L) canonical else canonical.copy(scoreTicks = remTicks)
                val base = exits[key] ?: run {
                    checkStep(newState = true)
                    invokeExit(key).also { exits[key] = it }
                }
                return if (wholePts == 0L) base else base.copy(expectedScore = base.expectedScore + clearProb * wholePts)
            }
            return exits[canonical] ?: run {
                checkStep(newState = true)
                invokeExit(canonical).also { exits[canonical] = it }
            }
        }
        return exits[state] ?: run {
            checkStep(newState = true)
            invokeExit(state).also { exits[state] = it }
        }
    }

    fun ShopItem.queriedRoles() = choicePool + listOfNotNull(characterId)
    val queriedRoles = offers.flatMapTo(mutableSetOf()) { it.queriedRoles() }
    if (!anonymousRefreshes) positiveShelves.forEach { (_, shelf) -> shelf.forEach { queriedRoles += it.queriedRoles() } }
    val start = initial.copy(eligibleOwnedRoles = (initial.roles + initial.eligibleOwnedRoles).intersect(queriedRoles))

    fun choiceRoles(item: ShopItem, state: ShopExitState, remaining: List<ShopItem>): List<String> {
        val unowned = (item.choicePool - state.eligibleOwnedRoles).sorted()
        val modelDistinguishes = if (state.concreteAssets) continuationSupport.rolesMatterForConcreteExit
            else continuationSupport.rolesMatterForAnonymousExit || continuationSupport.canonicalizeAnonymousShopState == null
        if (modelDistinguishes) return unowned
        return unowned.distinctBy { role -> remaining.map { role in it.choicePool || role == it.characterId } }
    }

    fun applyPurchase(state: ShopExitState, item: ShopItem, price: Int, role: String?): ShopExitState {
        val award = item.markAward
        val nextConcrete = state.concreteAssets && (item.collectionCount == 0 || role != null || item.relicId != null)
        val canonShop = continuationSupport.canonicalizeAnonymousShopState
        val keepConcreteMeta = nextConcrete || canonShop == null || continuationSupport.rolesMatterForAnonymousExit
        val raw = state.copy(
            gold = state.gold - price,
            scoreTicks = state.scoreTicks + item.collectionCount.toLong() * rate *
                (if (item.isRelic) settings.relicPts else settings.unitPts),
            roles = if (keepConcreteMeta && role != null) state.roles + role else state.roles,
            relics = item.relicId?.let { state.relics + it } ?: state.relics,
            marks = if (keepConcreteMeta && award != null) state.marks + (award.mark to (state.marks.getOrDefault(award.mark, 0) + award.count))
                else state.marks,
            reviveAvailable = state.reviveAvailable ||
                (item.relicId == REVIVE_RELIC_ID && REVIVE_RELIC_ID !in state.relics),
            concreteAssets = nextConcrete,
            eligibleOwnedRoles = if (role != null && role in queriedRoles) state.eligibleOwnedRoles + role else state.eligibleOwnedRoles,
        )
        return if (!nextConcrete && canonShop != null) canonShop(raw) else raw
    }

    var bestPlan: GlobalShopPlan? = null
    var bestPriority = Int.MAX_VALUE
    var boundedIncumbent: GlobalShopPlan? = null
    fun consider(plan: GlobalShopPlan, priority: Int) {
        val current = bestPlan
        if (current != null && !better(plan, current)) {
            val winsTie = priority < bestPriority && abs(objective(plan.value) - objective(current.value)) <= 1e-9 &&
                abs(plan.value.timeSeconds - current.value.timeSeconds) <= 1e-9
            if (!winsTie) return
        }
        bestPlan = plan
        bestPriority = priority
        if (boundedIncumbent?.let { better(it, plan) } != true) onBestPlan?.invoke(plan)
    }

    val discount0 = discountFor(start)
    val prices0 = IntArray(offers.size) { i -> offers[i].observedPrice ?: discount0.price(offers[i].basePrice) }
    val seconds0 = DoubleArray(offers.size) { i -> config.shopPolicy.purchaseTime(offers[i]) }
    if (onBestPlan != null) {
        val scoreExit = continuationSupport.boundedExit ?: ::exitValue
        consider(GlobalShopPlan(ShopFirstAction.Exit, scoreExit(start)), -1)
        for ((index, item) in offers.withIndex()) {
            val price = prices0[index]
            if (price > start.gold || item.relicId in start.relics) continue
            val role = if (item.choicePool.isEmpty()) item.characterId
                else item.choicePool.asSequence().filterNot(start.eligibleOwnedRoles::contains).minOrNull() ?: continue
            if (role in start.eligibleOwnedRoles) continue
            val value = scoreExit(applyPurchase(start, item, price, role))
            consider(GlobalShopPlan(ShopFirstAction.Buy(item.itemId, role),
                value.copy(timeSeconds = value.timeSeconds + seconds0[index])), index)
        }
        if (continuationSupport.boundedExit != null) {
            boundedIncumbent = bestPlan
            bestPlan = null
            bestPriority = Int.MAX_VALUE
        }
    }
    onDirectExitsScored?.invoke()

    if (!anonymousRefreshes) {
        fun solveFallback(position: FallbackPosition, root: Boolean = false): GlobalShopPlan {
            fallbackPlans[position]?.let { return it }
            checkStep(newState = true)
            val (state, shelf, count) = position
            var best = GlobalShopPlan(ShopFirstAction.Exit, exitValue(state))
            if (root) consider(best, -1)
            val discount = discountFor(state)
            for ((index, item) in shelf.withIndex()) {
                val price = item.observedPrice ?: discount.price(item.basePrice)
                if (price > state.gold || item.relicId in state.relics) continue
                val roles = if (item.choicePool.isEmpty()) listOf(item.characterId)
                    else (item.choicePool - state.eligibleOwnedRoles).sorted()
                val remaining = shelf.filterIndexed { slot, _ -> slot != index }
                for (role in roles) {
                    if (role != null && role in state.eligibleOwnedRoles) continue
                    val after = applyPurchase(state, item, price, role)
                    val next = solveFallback(FallbackPosition(after, remaining, count))
                    val seconds = config.shopPolicy.purchaseTime(item)
                    val buy = GlobalShopPlan(ShopFirstAction.Buy(item.itemId, role),
                        next.value.copy(timeSeconds = next.value.timeSeconds + seconds))
                    if (better(buy, best)) best = buy
                    if (root) consider(buy, index)
                }
            }
            val fee = settings.refreshFeeOrNull(count)
            if (count < refreshLimit && (count > used || refreshButtonEnabled) && fee != null && fee <= state.gold) {
                val after = state.copy(gold = state.gold - fee)
                val branches = positiveShelves.map { (p, items) ->
                    p to solveFallback(FallbackPosition(after, items, count + 1))
                }
                val value = ShopContinuation(
                    branches.sumOf { (p, next) -> p * next.value.expectedScore },
                    branches.sumOf { (p, next) -> p * next.value.hitProbability },
                    1.0 + branches.sumOf { (p, next) -> p * next.value.timeSeconds },
                    branches.any { (_, next) -> next.value.usedBattleModel },
                )
                val refresh = GlobalShopPlan(ShopFirstAction.Refresh(ShopRefreshQuote(stock, count, fee)), value)
                if (better(refresh, best)) best = refresh
                if (root) consider(refresh, Int.MAX_VALUE)
            }
            fallbackPlans[position] = best
            return best
        }
        return solveFallback(FallbackPosition(start, offers, used), root = true)
    }

    data class AnonymousBasket(val price: Int, val base: Long, val seconds: Double, val nonEmpty: Boolean)
    val basketCache = HashMap<ShopDiscountModel, Array<List<AnonymousBasket>>>()
    fun nonEmptyBasketsFor(discount: ShopDiscountModel): Array<List<AnonymousBasket>> =
        basketCache.getOrPut(discount) {
            Array(positiveShelves.size) { shelfIndex ->
                val shelf = positiveShelves[shelfIndex].second
                var all = listOf(AnonymousBasket(0, 0L, 0.0, nonEmpty = false))
                for (item in shelf) {
                    if (item.collectionCount <= 0) continue
                    val price = discount.price(item.basePrice)
                    val itemBase = item.collectionCount.toLong() * (if (item.isRelic) settings.relicPts else settings.unitPts)
                    val itemSec = config.shopPolicy.purchaseTime(item)
                    val expanded = ArrayList<AnonymousBasket>(all.size * 2)
                    expanded.addAll(all)
                    for (prior in all) {
                        expanded.add(AnonymousBasket(prior.price + price, prior.base + itemBase, prior.seconds + itemSec, nonEmpty = true))
                    }
                    expanded.sortWith(compareBy<AnonymousBasket> { it.price }.thenByDescending { it.base }.thenBy { it.seconds })
                    val kept = ArrayList<AnonymousBasket>(expanded.size)
                    for (basket in expanded) {
                        if (!basket.nonEmpty) {
                            if (kept.none { !it.nonEmpty }) kept.add(basket)
                            continue
                        }
                        if (kept.none { it.nonEmpty && it.base >= basket.base && it.seconds <= basket.seconds }) {
                            kept.add(basket)
                        }
                    }
                    all = kept
                }
                all.filter { it.nonEmpty }
            }
        }

    lateinit var solveRefreshedAnonymous: (ShopExitState, Int) -> ShopContinuation

    fun anonNonEmptyByShelf(anonState: ShopExitState, count: Int): Array<ShopContinuation?> {
        checkStep()
        val canonical = continuationSupport.canonicalizeAnonymousShopState?.invoke(anonState) ?: anonState
        val clearProb = continuationSupport.affineAnonymousClearProb?.invoke(canonical)
        val wholePts = if (clearProb != null) Math.floorDiv(canonical.scoreTicks, 100L) else 0L
        val keyState = if (wholePts != 0L) canonical.copy(scoreTicks = Math.floorMod(canonical.scoreTicks, 100L)) else canonical
        val key = RefreshKey(keyState, count)
        val base = anonNonEmptyCache[key] ?: run {
            checkStep(newState = true)
            val discount = discountFor(keyState)
            val shelvesBaskets = nonEmptyBasketsFor(discount)
            val fee = settings.refreshFeeOrNull(count)
            val canRefreshFurther = count < refreshLimit && fee != null
            budget.reserve(positiveShelves.size)
            val arr = Array<ShopContinuation?>(positiveShelves.size) { shelfIndex ->
                var best: ShopContinuation? = null
                for (basket in shelvesBaskets[shelfIndex]) {
                    if (basket.price > keyState.gold) break
                    val after = keyState.copy(
                        gold = keyState.gold - basket.price,
                        scoreTicks = keyState.scoreTicks + basket.base * rate,
                    )
                    val exitCand = exitValue(after).let { it.copy(timeSeconds = it.timeSeconds + basket.seconds) }
                    if (best == null || betterValue(exitCand, best)) best = exitCand
                    if (canRefreshFurther && fee!! <= after.gold) {
                        val refVal = solveRefreshedAnonymous(after.copy(gold = after.gold - fee), count + 1)
                        val refCand = refVal.copy(timeSeconds = refVal.timeSeconds + basket.seconds + 1.0)
                        if (betterValue(refCand, best)) best = refCand
                    }
                }
                best
            }
            anonNonEmptyCache[key] = arr
            arr
        }
        if (wholePts == 0L || clearProb == null) return base
        val delta = clearProb * wholePts
        return Array(base.size) { i -> base[i]?.let { it.copy(expectedScore = it.expectedScore + delta) } }
    }

    solveRefreshedAnonymous = { rawState, count ->
        checkStep()
        val canonical = continuationSupport.canonicalizeAnonymousShopState?.invoke(rawState) ?: rawState
        val clearProb = continuationSupport.affineAnonymousClearProb?.invoke(canonical)
        val wholePts = if (clearProb != null) Math.floorDiv(canonical.scoreTicks, 100L) else 0L
        val keyState = if (wholePts != 0L) canonical.copy(scoreTicks = Math.floorMod(canonical.scoreTicks, 100L)) else canonical
        val key = RefreshKey(keyState, count)
        val base = anonRefreshCache[key] ?: run {
            checkStep(newState = true)
            val nonEmpty = anonNonEmptyByShelf(keyState, count)
            var emptyChoice = exitValue(keyState)
            val fee = settings.refreshFeeOrNull(count)
            if (count < refreshLimit && fee != null && fee <= keyState.gold) {
                val refEmpty = solveRefreshedAnonymous(keyState.copy(gold = keyState.gold - fee), count + 1)
                    .let { it.copy(timeSeconds = it.timeSeconds + 1.0) }
                if (betterValue(refEmpty, emptyChoice)) emptyChoice = refEmpty
            }
            var expectedScore = 0.0
            var hitProbability = 0.0
            var timeSeconds = 0.0
            var usedModel = false
            for (i in positiveShelves.indices) {
                val p = positiveShelves[i].first
                val cand = nonEmpty[i]
                val chosen = if (cand != null && betterValue(cand, emptyChoice)) cand else emptyChoice
                expectedScore += p * chosen.expectedScore
                hitProbability += p * chosen.hitProbability
                timeSeconds += p * chosen.timeSeconds
                if (chosen.usedBattleModel) usedModel = true
            }
            ShopContinuation(expectedScore, hitProbability, timeSeconds, usedModel).also { anonRefreshCache[key] = it }
        }
        if (wholePts == 0L || clearProb == null) base else base.copy(expectedScore = base.expectedScore + clearProb * wholePts)
    }

    fun solveRefreshed(shopState: ShopExitState, count: Int): ShopContinuation {
        val state = if (shopState.eligibleOwnedRoles.isEmpty()) shopState else shopState.copy(eligibleOwnedRoles = emptySet())
        if (!state.concreteAssets) return solveRefreshedAnonymous(state, count)
        checkStep()
        val nonEmpty = anonNonEmptyByShelf(state.copy(concreteAssets = false), count)
        val ub = continuationSupport.exitUpperBound?.invoke(state, 0.0)
        val needsEmptyExit = ub == null || nonEmpty.any { it == null || objective(it) <= ub + 1e-9 }
        var emptyChoice: ShopContinuation? = if (needsEmptyExit) exitValue(state) else null
        val fee = settings.refreshFeeOrNull(count)
        if (count < refreshLimit && fee != null && fee <= state.gold) {
            val refEmpty = solveRefreshed(state.copy(gold = state.gold - fee), count + 1)
                .let { it.copy(timeSeconds = it.timeSeconds + 1.0) }
            if (emptyChoice == null || betterValue(refEmpty, emptyChoice)) emptyChoice = refEmpty
        }
        var expectedScore = 0.0
        var hitProbability = 0.0
        var timeSeconds = 0.0
        var usedModel = false
        for (i in positiveShelves.indices) {
            val p = positiveShelves[i].first
            val cand = nonEmpty[i]
            val chosen = when {
                cand == null -> requireNotNull(emptyChoice)
                emptyChoice == null -> cand
                betterValue(cand, emptyChoice) -> cand
                else -> emptyChoice
            }
            expectedScore += p * chosen.expectedScore
            hitProbability += p * chosen.hitProbability
            timeSeconds += p * chosen.timeSeconds
            if (chosen.usedBattleModel) usedModel = true
        }
        return ShopContinuation(expectedScore, hitProbability, timeSeconds, usedModel)
    }

    val hasDiscountRelicOnShelf = offers.any { it.relicId == 40003 }
    val hasDuplicateRelicIdOnShelf = offers.mapNotNull { it.relicId }.let { it.size != it.distinct().size }
    val fee0 = settings.refreshFeeOrNull(used)
    val canRefresh0 = used < refreshLimit && refreshButtonEnabled && fee0 != null

    if (hasDiscountRelicOnShelf || hasDuplicateRelicIdOnShelf) {
        fun solveOrderSensitive(state: ShopExitState, shelf: List<ShopItem>, root: Boolean = false): GlobalShopPlan {
            val pos = FallbackPosition(state, shelf, used)
            fallbackPlans[pos]?.let { return it }
            checkStep(newState = true)
            var best = GlobalShopPlan(ShopFirstAction.Exit, exitValue(state))
            if (root) consider(best, -1)
            val discount = discountFor(state)
            for ((index, item) in shelf.withIndex()) {
                val price = item.observedPrice ?: discount.price(item.basePrice)
                if (price > state.gold || item.relicId in state.relics) continue
                val remaining = shelf.filterIndexed { slot, _ -> slot != index }
                val roles = if (item.choicePool.isEmpty()) listOf(item.characterId) else choiceRoles(item, state, remaining)
                for (role in roles) {
                    if (role != null && role in state.eligibleOwnedRoles) continue
                    val after = applyPurchase(state, item, price, role)
                    val next = solveOrderSensitive(after, remaining)
                    val seconds = config.shopPolicy.purchaseTime(item)
                    val buy = GlobalShopPlan(ShopFirstAction.Buy(item.itemId, role),
                        next.value.copy(timeSeconds = next.value.timeSeconds + seconds))
                    if (better(buy, best)) best = buy
                    if (root) consider(buy, index)
                }
            }
            if (canRefresh0 && fee0!! <= state.gold) {
                val refVal = solveRefreshed(state.copy(gold = state.gold - fee0), used + 1)
                val refresh = GlobalShopPlan(ShopFirstAction.Refresh(ShopRefreshQuote(stock, used, fee0)),
                    refVal.copy(timeSeconds = refVal.timeSeconds + 1.0))
                if (better(refresh, best)) best = refresh
                if (root) consider(refresh, Int.MAX_VALUE)
            }
            fallbackPlans[pos] = best
            return best
        }
        return solveOrderSensitive(start, offers, root = true)
    }

    // Without relic 40003 on the shelf, purchase order on the visible shelf does not change cost or state.
    // Explore anonymous-converting items first so bestPlan is seeded cheaply before concrete choice pools.
    val anonIndices = mutableListOf<Int>()
    val concreteNoChoiceIndices = mutableListOf<Int>()
    val choiceIndices = mutableListOf<Int>()
    for (i in offers.indices) {
        val item = offers[i]
        when {
            item.choicePool.isNotEmpty() -> choiceIndices += i
            item.collectionCount > 0 && item.relicId == null && item.characterId == null -> anonIndices += i
            else -> concreteNoChoiceIndices += i
        }
    }
    val ordered = anonIndices + concreteNoChoiceIndices + choiceIndices
    val remainingQueries = Array<Set<String>>(ordered.size + 1) { emptySet() }
    for (i in ordered.indices.reversed()) {
        remainingQueries[i] = remainingQueries[i + 1] + offers[ordered[i]].queriedRoles()
    }

    fun allRefreshedLevelsBeatBound(afterConcrete: ShopExitState, ub: Double): Boolean {
        if (!canRefresh0) return true
        var goldRemaining = afterConcrete.gold
        var count = used
        while (count < refreshLimit) {
            val fee = settings.refreshFeeOrNull(count) ?: break
            if (fee > goldRemaining) break
            goldRemaining -= fee
            count++
            val shelves = anonNonEmptyByShelf(afterConcrete.copy(gold = goldRemaining, concreteAssets = false), count)
            if (shelves.any { it == null || objective(it) <= ub + 1e-9 }) return false
        }
        return true
    }

    fun dfs(step: Int, incoming: ShopExitState, accSec: Double, firstOrigIdx: Int, firstRole: String?) {
        val queried = remainingQueries[step]
        val state = if (incoming.eligibleOwnedRoles.all { it in queried }) incoming
            else incoming.copy(eligibleOwnedRoles = incoming.eligibleOwnedRoles.intersect(queried))
        checkStep(newState = state.concreteAssets)
        if (!state.concreteAssets && continuationSupport.canonicalizeAnonymousShopState != null) {
            val canon = continuationSupport.canonicalizeAnonymousShopState.invoke(state)
            val key = canon to step
            val prev = visitedAnon[key]
            if (prev != null && (prev.first + 1e-9 < accSec || (abs(prev.first - accSec) <= 1e-9 && prev.second <= firstOrigIdx))) {
                return
            }
            if (prev == null) checkStep(newState = true)
            visitedAnon[key] = accSec to firstOrigIdx
        }
        if (step == ordered.size) {
            val buy = if (firstOrigIdx == Int.MAX_VALUE) null else ShopFirstAction.Buy(offers[firstOrigIdx].itemId, firstRole)
            val currentBest = bestPlan
            val ub = if (firstOrigIdx != Int.MAX_VALUE && state.concreteAssets && currentBest != null)
                continuationSupport.exitUpperBound?.invoke(state, accSec) else null
            if (ub == null || ub + 1e-9 >= objective(currentBest!!.value)) {
                val exitVal = exitValue(state).let { it.copy(timeSeconds = it.timeSeconds + accSec) }
                consider(GlobalShopPlan(buy ?: ShopFirstAction.Exit, exitVal), if (buy == null) -1 else firstOrigIdx)
            }
            if (canRefresh0 && fee0!! <= state.gold) {
                val refVal = solveRefreshed(state.copy(gold = state.gold - fee0), used + 1)
                val total = refVal.copy(timeSeconds = refVal.timeSeconds + 1.0 + accSec)
                val action = buy ?: ShopFirstAction.Refresh(ShopRefreshQuote(stock, used, fee0))
                consider(GlobalShopPlan(action, total), firstOrigIdx)
            }
            return
        }

        val origIdx = ordered[step]
        val item = offers[origIdx]
        val price = prices0[origIdx]
        val itemSec = seconds0[origIdx]

        if (item.choicePool.isNotEmpty()) {
            // Explore skip first so bestPlan is already populated before evaluating choice roles.
            dfs(step + 1, state, accSec, firstOrigIdx, firstRole)
            if (price > state.gold) return
            val unowned = choiceRoles(item, state, ordered.drop(step + 1).map(offers::get))
            if (unowned.isEmpty()) return
            val rolesToTry = when {
                step == ordered.lastIndex && !continuationSupport.rolesMatterForAnonymousExit -> {
                    val currentBest = bestPlan
                    val afterTicks = state.scoreTicks + item.collectionCount.toLong() * rate * settings.unitPts
                    val afterGold = state.gold - price
                    val afterSec = accSec + itemSec
                    val probeAfter = state.copy(gold = afterGold, scoreTicks = afterTicks)
                    val ubDirect = currentBest?.let { continuationSupport.exitUpperBound?.invoke(probeAfter, afterSec) }
                    val ubZeroTime = if (ubDirect != null && ubDirect + 1e-9 < objective(currentBest.value))
                        continuationSupport.exitUpperBound?.invoke(probeAfter, 0.0) else null
                    val rolesPruned = ubDirect != null && ubDirect + 1e-9 < objective(currentBest.value) &&
                        ubZeroTime != null && allRefreshedLevelsBeatBound(probeAfter, ubZeroTime)
                    if (rolesPruned) listOf(unowned.first()) else unowned
                }
                else -> unowned
            }
            for (role in rolesToTry) {
                val after = applyPurchase(state, item, price, role)
                val nextFirstIdx = if (origIdx < firstOrigIdx) origIdx else firstOrigIdx
                val nextFirstRole = if (origIdx < firstOrigIdx) role else firstRole
                dfs(step + 1, after, accSec + itemSec, nextFirstIdx, nextFirstRole)
            }
            return
        }

        val canBuy = price <= state.gold && item.relicId !in initial.relics && item.relicId !in state.relics &&
            (item.characterId == null || item.characterId !in state.eligibleOwnedRoles)
        if (canBuy) {
            val after = applyPurchase(state, item, price, item.characterId)
            val nextFirstIdx = if (origIdx < firstOrigIdx) origIdx else firstOrigIdx
            val nextFirstRole = if (origIdx < firstOrigIdx) item.characterId else firstRole
            dfs(step + 1, after, accSec + itemSec, nextFirstIdx, nextFirstRole)
        }
        dfs(step + 1, state, accSec, firstOrigIdx, firstRole)
    }

    val initialWork = if (!initial.concreteAssets && continuationSupport.canonicalizeAnonymousShopState != null)
        continuationSupport.canonicalizeAnonymousShopState.invoke(start) else start
    dfs(0, initialWork, 0.0, Int.MAX_VALUE, null)
    return requireNotNull(bestPlan)
}

fun evaluateShopVisit(
    items: Iterable<ShopItem>,
    gold: Int,
    settings: ScoreSettings = ScoreSettings.currentOfficial(),
    difficulty: Int = 5,
    discountModel: ShopDiscountModel = ShopDiscountModel(),
    shelfModel: ShopShelfModel = defaultShelves,
    refreshCount: Int = 0,
    maxRefreshes: Int = settings.maxShopRefreshes,
    refreshAvailable: Boolean = true,
    isFinalArea: Boolean = false,
    remainingShops: Int = 1,
    boughtMask: Int = 0,
    coinRetentionValueFn: ((Int) -> Double)? = null,
    ownedCharacterIds: Set<String> = emptySet(),
    scoreRemainder: Int = 0,
    futureRefreshAvailable: List<Boolean> = emptyList(),
    maxStates: Int = DEFAULT_MAX_DP_STATES,
    checkCancelled: (() -> Unit)? = null,
    budget: PlanningBudget = PlanningBudget(maxStates, checkCancelled),
): ShopPlanEvaluation {
    val shelf = items.toList()
    require(gold >= 0 && remainingShops >= 1 && refreshCount >= 0 && scoreRemainder in 0..99)
    require(boughtMask >= 0 && Int.SIZE_BITS - boughtMask.countLeadingZeroBits() <= shelf.size)
    val bought = shelf.indices.take(Int.SIZE_BITS - 1).filter { boughtMask and (1 shl it) != 0 }.toSet()
    val owned = ownedCharacterIds + bought.mapNotNull { index ->
        shelf[index].takeUnless(ShopItem::isRelic)?.characterId
    }
    val flags = if (isFinalArea) List(remainingShops - 1) { false } else futureRefreshAvailable
    val dp = ShopDp(settings, difficulty, discountModel, shelfModel, maxRefreshes, coinRetentionValueFn, flags,
        budget = budget)
    return dp.plan(VisibleShop(shelf, ShopWallet(gold, owned, scoreRemainder), remainingShops, refreshCount,
        bought, refreshAvailable && !isFinalArea))
}

fun planShopVisit(
    items: Iterable<ShopItem>,
    gold: Int,
    settings: ScoreSettings = ScoreSettings.currentOfficial(),
    difficulty: Int = 5,
    discountModel: ShopDiscountModel = ShopDiscountModel(),
    shelfModel: ShopShelfModel = defaultShelves,
    refreshCount: Int = 0,
    maxRefreshes: Int = settings.maxShopRefreshes,
    refreshAvailable: Boolean = true,
    isFinalArea: Boolean = false,
    remainingShops: Int = 1,
    boughtMask: Int = 0,
    coinRetentionValueFn: ((Int) -> Double)? = null,
    ownedCharacterIds: Set<String> = emptySet(),
    scoreRemainder: Int = 0,
    futureRefreshAvailable: List<Boolean> = emptyList(),
    maxStates: Int = DEFAULT_MAX_DP_STATES,
    checkCancelled: (() -> Unit)? = null,
    budget: PlanningBudget = PlanningBudget(maxStates, checkCancelled),
): ShopPlanResult = evaluateShopVisit(
    items, gold, settings, difficulty, discountModel, shelfModel, refreshCount, maxRefreshes,
    refreshAvailable, isFinalArea, remainingShops, boughtMask, coinRetentionValueFn,
    ownedCharacterIds, scoreRemainder, futureRefreshAvailable, maxStates, checkCancelled, budget,
).plan

/** A single evaluation owns these memo tables. Only identities queried by a shelf
 * affect its wallet, and refresh fees start at the observed visit index. */
internal class PlanningWalletCurve(
    private val settings: ScoreSettings, private val model: ShopShelfModel,
    private val visits: List<ReachableShop> = emptyList(),
    private val area4: ShopShelfModel? = null,
    private val budget: PlanningBudget = PlanningBudget(DEFAULT_MAX_DP_STATES),
    private val buyRelics: Boolean = true,
) {
    private val roles = (model.shelves + area4?.shelves.orEmpty()).flatMap { it.second }
        .flatMapTo(hashSetOf()) { it.choicePool + listOfNotNull(it.characterId) }
    private val curves = mutableMapOf<Pair<Int, ShopDiscountModel>, ShopDp>()

    fun payouts(state: PlanningState): Map<Long, Double> {
        val gold = state.alphaRupee
        if (!buyRelics || gold == null || state.remainingShops == 0) return mapOf(0L to 1.0)
        val dp = curves.getOrPut(state.difficulty to state.discount) {
            ShopDp(settings, state.difficulty, state.discount, model, visits.maxOfOrNull { it.maxRefreshes } ?: 0,
                visits = visits, area4 = area4, budget = budget)
        }
        return dp.distribution(ShopWallet(gold, state.ownedCharacterIds.mapTo(hashSetOf(), ::canonicalLabyrinthRoleId).intersect(roles), state.scoreRemainder), state.remainingShops)
    }

    fun value(state: PlanningState) = payouts(state).mean()
}

internal fun LabyrinthRunPlanningContext.walletCurve(budget: PlanningBudget = PlanningBudget(maxPlanningStates)): PlanningWalletCurve {
    val visits = selectedShops.takeIf { it.size == remainingShops } ?: List(remainingShops) {
        ReachableShop(0, currentArea, shopPolicy.refreshLimit(currentArea, scoreSettings))
    }
    return PlanningWalletCurve(scoreSettings, regularShopShelfModel ?: ShopShelfModel.forOwnedRelics(observedRelicIds),
        visits, shopPolicy.area4Stock(), budget, shopPolicy.buyRelics)
}

fun shopScoreDistribution(
    gold: Int,
    remainingShops: Int,
    settings: ScoreSettings = ScoreSettings.currentOfficial(),
    difficulty: Int = 5,
    discountModel: ShopDiscountModel = ShopDiscountModel(),
    shelfModel: ShopShelfModel = defaultShelves,
    maxRefreshes: Int = 0,
    ownedCharacterIds: Set<String> = emptySet(),
    scoreRemainder: Int = 0,
    maxStates: Int = DEFAULT_MAX_DP_STATES,
    checkCancelled: (() -> Unit)? = null,
): Map<Long, Double> {
    require(gold >= 0 && remainingShops >= 0 && scoreRemainder in 0..99)
    return ShopDp(settings, difficulty, discountModel, shelfModel, maxRefreshes, budget = PlanningBudget(maxStates, checkCancelled))
        .distribution(ShopWallet(gold, ownedCharacterIds, scoreRemainder), remainingShops)
}

fun goldToPtsCurve(
    gold: Int,
    remainingShops: Int,
    settings: ScoreSettings = ScoreSettings.currentOfficial(),
    difficulty: Int = 5,
    discountModel: ShopDiscountModel = ShopDiscountModel(),
    shelfModel: ShopShelfModel = defaultShelves,
    maxRefreshes: Int = 0,
    ownedCharacterIds: Set<String> = emptySet(),
    scoreRemainder: Int = 0,
    maxStates: Int = DEFAULT_MAX_DP_STATES,
    checkCancelled: (() -> Unit)? = null,
): Double = shopScoreDistribution(
    gold, remainingShops, settings, difficulty, discountModel, shelfModel, maxRefreshes, ownedCharacterIds, scoreRemainder, maxStates, checkCancelled,
).mean()

fun marginalGoldPts(
    goldBefore: Int,
    deltaGold: Int,
    remainingShops: Int,
    settings: ScoreSettings = ScoreSettings.currentOfficial(),
    difficulty: Int = 5,
    discountModel: ShopDiscountModel = ShopDiscountModel(),
    shelfModel: ShopShelfModel = defaultShelves,
    maxRefreshes: Int = 0,
    ownedCharacterIds: Set<String> = emptySet(),
    scoreRemainder: Int = 0,
    maxStates: Int = DEFAULT_MAX_DP_STATES,
    checkCancelled: (() -> Unit)? = null,
): Double {
    val goldAfter = Math.addExact(goldBefore, deltaGold)
    require(goldBefore >= 0 && goldAfter >= 0 && remainingShops >= 0 && scoreRemainder in 0..99)
    val dp = ShopDp(settings, difficulty, discountModel, shelfModel, maxRefreshes, budget = PlanningBudget(maxStates, checkCancelled))
    val wallet = ShopWallet(goldBefore, ownedCharacterIds, scoreRemainder)
    return dp.distribution(wallet.copy(gold = goldAfter), remainingShops).mean() - dp.distribution(wallet, remainingShops).mean()
}

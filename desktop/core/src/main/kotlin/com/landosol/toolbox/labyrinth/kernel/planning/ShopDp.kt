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

    /**
     * Shelves used when computing the score ceiling at [quantile] (`1.0` = full feasible support;
     * `< 1.0`, e.g. `0.90`, picks the single shelf at the upper `(1 - quantile)` tail of shelf
     * favorability, and uses the executable expected shelf for singleton models such as unseen Area 4).
     */
    internal fun ceilingShelves(quantile: Double): List<List<ShopItem>> {
        if (quantile >= 1.0 || shelves.isEmpty()) return feasibleShelves
        if (shelves.size == 1) return listOf(shelves[0].second)
        val tailThreshold = (1.0 - quantile).coerceIn(0.0, 1.0)
        val ranked = shelves.filter { it.first > 0.0 }.sortedWith(
            compareByDescending<Pair<Double, List<ShopItem>>> { (_, items) ->
                items.count { it.kind == ShopItemKind.RELIC_1STAR }
            }.thenByDescending { (_, items) ->
                items.count { it.kind == ShopItemKind.RELIC_2STAR }
            }.thenByDescending { (_, items) ->
                items.count { it.isRelic && !it.bannedEconomicOffer }
            }.thenBy { (_, items) ->
                items.filterNot { it.bannedEconomicOffer }.sumOf { it.basePrice }
            },
        )
        var cumulative = 0.0
        for ((p, items) in ranked) {
            cumulative += p
            if (cumulative + 1e-12 >= tailThreshold) return listOf(items)
        }
        return listOf(ranked.last().second)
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
            listOf(1.0 to identified.map { item ->
                val kind = when {
                    item.bannedEconomicOffer -> ShopItemKind.RELIC_4STAR
                    item.relicId == 30001 -> ShopItemKind.RELIC_3STAR
                    else -> item.kind
                }
                item.copy(kind = kind, relicId = item.relicId?.takeIf { it == 30001 }, characterId = null, markAward = null,
                    choicePool = emptySet(), extraBattlePts = 0.0, observedPrice = null)
            }),
        )

        internal val unseenArea4 = unseenArea4()
        internal fun unseenArea4(ownedRelicIds: Set<Int> = emptySet()): ShopShelfModel {
            val expectedShelf = buildList {
                if (30001 !in ownedRelicIds) add(ShopItem("area4-30001", ShopItemKind.RELIC_3STAR, 3800, relicId = 30001))
                repeat(5) { add(ShopItem("area4-capstone-$it", ShopItemKind.RELIC_4STAR, 9999)) }
                add(ShopItem("area4-choice-0", ShopItemKind.ROLE_CHOICE_IMPRINT, 2800))
                repeat(2) { add(ShopItem("area4-imprint-$it", ShopItemKind.ROLE_IMPRINT, 1200)) }
            }
            // Live automation bans 9,999g capstones (31006..35006); ceiling support covers up to
            // 6 regular 3★ relics (incl. 30001 if unowned) + 3 imprints without unreachable 9,999g capstones.
            val ceilingShelf = buildList {
                val regularRelics = if (30001 !in ownedRelicIds) {
                    add(ShopItem("area4-30001", ShopItemKind.RELIC_3STAR, 3800, relicId = 30001))
                    5
                } else 6
                repeat(regularRelics) { add(ShopItem("area4-regular-3star-$it", ShopItemKind.RELIC_3STAR, 3800)) }
                add(ShopItem("area4-choice-0", ShopItemKind.ROLE_CHOICE_IMPRINT, 2800))
                repeat(2) { add(ShopItem("area4-imprint-$it", ShopItemKind.ROLE_IMPRINT, 1200)) }
            }
            return ShopShelfModel(listOf(1.0 to expectedShelf), listOf(ceilingShelf))
        }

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
         * (excluding 4xxxx/5xxxx guild relics, Area 4 special relic 30001, and 3x006 4★ capstones)
         * and returns the resulting shelf model.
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

    internal fun area4Stock(observed: List<ShopItem>? = null, ownedRelicIds: Set<Int> = emptySet()): ShopShelfModel {
        val stock = if (!observed.isNullOrEmpty()) ShopShelfModel.forArea4(observed)
            else area4ShelfModel ?: return ShopShelfModel.unseenArea4(ownedRelicIds)
        if (30001 !in ownedRelicIds) return stock
        fun available(items: List<ShopItem>) = items.filterNot { it.relicId == 30001 }
        return ShopShelfModel(stock.shelves.map { (p, items) -> p to available(items) }, stock.feasibleShelves.map(::available))
    }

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

// The five special-shop capstones are four-star in the gameplay catalog even in
// feature packs which group them with the other 3xxxx relics.
private val fourStarRelics = setOf(31006, 32006, 33006, 34006, 35006)
internal val ShopItem.bannedEconomicOffer: Boolean
    get() = kind == ShopItemKind.RELIC_4STAR || basePrice >= 9999 || (observedPrice ?: 0) >= 9999 || relicId in fourStarRelics

private val ShopItem.needsOverflow: Boolean
    get() = relicId != 40003 && (kind == ShopItemKind.RELIC_3STAR || relicId == 30001 ||
        kind == ShopItemKind.ROLE_CHOICE_IMPRINT)

internal data class EconomicShopPlan(val action: ShopFirstAction, val tiedRelics: Set<String>,
    val hitProbability: Double, val expectedPoints: Double)

private data class ShopPayout(val hit: Double, val points: Double, val seconds: Double) {
    fun compare(other: ShopPayout): Int = when {
        abs(points - other.points) > 1e-9 -> points.compareTo(other.points)
        hit != other.hit && (hit == 0.0 || other.hit == 0.0 ||
            abs(hit - other.hit) > 8 * maxOf(Math.ulp(hit), Math.ulp(other.hit))) -> hit.compareTo(other.hit)
        abs(seconds - other.seconds) > 1e-9 -> other.seconds.compareTo(seconds)
        else -> 0
    }
    fun add(points: Long, seconds: Double) = ShopPayout(hit, this.points + points, this.seconds + seconds)
}

private val emptyPayout = ShopPayout(0.0, 0.0, 0.0)
private const val EXPECTED_ONLY = -1L

private data class EconomicBasket(val cost: Int, val ticks: Long, val seconds: Double, val gatedCost: Int, val needsOverflow: Boolean,
    val buysSpecialRelic: Boolean = false)
private val emptyBasket = EconomicBasket(0, 0, 0.0, 0, false)
private data class ShelfMenu(val weight: Double, val baskets: List<EconomicBasket>)

private class EconomicStock(menus: List<ShelfMenu>) {
    val baskets = menus.flatMap { it.baskets }.distinct().sortedBy { it.cost }
    private val indices = baskets.withIndex().associate { it.value to it.index }
    val scenarios = menus.map { m -> m.weight to m.baskets.map { indices.getValue(it) }.toIntArray() }
    val fullCost = menus.maxOf { menu ->
        val maxTicks = menu.baskets.maxOf { it.ticks }
        menu.baskets.filter { it.ticks == maxTicks }.minOf { it.cost }
    }
    val maxTicks = baskets.maxOf { it.ticks }
    val maxTicksPerGold = baskets.maxOf { if (it.ticks == 0L) 0.0 else it.ticks.toDouble() / it.cost }
}

private val noEconomicStock = EconomicStock(listOf(ShelfMenu(1.0, listOf(emptyBasket))))

// Calibrated draws are anonymous whole shelves. Share their price/score alternatives
// across wallets; only the observed shelf needs identities and picker assignments.
private fun ShopShelfModel.menus(discount: ShopDiscountModel, settings: ScoreSettings, rate: Int,
    policy: ShopPlanningPolicy): List<ShelfMenu> = shelves.filter { it.first > 0 }.map { (weight, shelf) ->
    var baskets = listOf(emptyBasket)
    for (item in shelf) {
        if (item.bannedEconomicOffer || item.collectionCount == 0) continue
        val price = discount.price(item.basePrice)
        val gain = item.collectionCount.toLong() * rate * (if (item.isRelic) settings.relicPts else settings.unitPts)
        baskets = (baskets + baskets.map { EconomicBasket(it.cost + price, it.ticks + gain,
            it.seconds + policy.purchaseTime(item), it.gatedCost + (if (item.needsOverflow) price else 0),
            it.needsOverflow || item.needsOverflow, it.buysSpecialRelic || item.relicId == 30001) }).distinct()
    }
    // Dominance is safe at every wallet and target, including ties by purchase time.
    val kept = mutableListOf<EconomicBasket>()
    for (basket in baskets.sortedWith(compareBy<EconomicBasket> { it.cost }.thenByDescending { it.ticks }.thenBy { it.seconds }
            .thenBy { it.gatedCost })) {
        if (kept.none { it.buysSpecialRelic == basket.buysSpecialRelic && it.ticks == basket.ticks &&
                it.seconds <= basket.seconds && it.gatedCost <= basket.gatedCost && (!it.needsOverflow || basket.needsOverflow) })
            kept += basket
    }
    ShelfMenu(weight, kept)
}

private data class EconomicWallet(val gold: Int, val gap: Long, val remainder: Int, val ownsSpecial: Boolean)

/** Before a draw, average the optimal action on each shelf. After a draw, compare leaving
 * for the next shop with paying for the next round. Only reachable wallet/gap pairs are indexed. */
private class EconomicRound(
    private val stock: EconomicStock, val nextShop: EconomicRound?, private val incomePmf: Map<Int, Double>,
    val refill: EconomicRound?, val fee: Int, val allowOverflow: Boolean, conservativeIncome: Int,
    private val nonShopPmf: Map<Long, Double>,
) {
    private val memo = HashMap<EconomicWallet, ShopPayout>()
    private val terminalMaxTicks = nonShopPmf.keys.maxOrNull() ?: 0L
    val reserve = ((nextShop?.saturation ?: 0) - conservativeIncome).coerceAtLeast(0)
    val saturation: Int = stock.fullCost + (refill?.let { fee + it.saturation } ?: reserve)
    val maxTicks: Long = stock.maxTicks + (refill?.maxTicks ?: nextShop?.maxTicks ?: terminalMaxTicks)
    private val maxIncomeStep: Long = incomePmf.keys.maxOrNull()?.coerceAtLeast(0)?.toLong() ?: 0L
    private val futureIncome: Long = if (refill != null) refill.futureIncome
        else maxIncomeStep + (nextShop?.futureIncome ?: 0L)
    private val maxTicksPerGold: Double = maxOf(refill?.maxTicksPerGold ?: nextShop?.maxTicksPerGold ?: 0.0,
        stock.maxTicksPerGold)

    fun leave(gold: Int, gap: Long, remainder: Int, ownsSpecial: Boolean): ShopPayout {
        if (nextShop != null) {
            if (incomePmf.size == 1) {
                val inc = incomePmf.keys.single()
                val wallet = (gold.toLong() + inc).coerceIn(0L, nextShop.saturation.toLong()).toInt()
                return nextShop.value(wallet, gap, remainder, ownsSpecial)
            }
            var hit = 0.0
            var points = 0.0
            var seconds = 0.0
            for ((inc, p) in incomePmf) {
                if (p <= 0.0) continue
                val wallet = (gold.toLong() + inc).coerceIn(0L, nextShop.saturation.toLong()).toInt()
                val branch = nextShop.value(wallet, gap, remainder, ownsSpecial)
                hit += p * branch.hit
                points += p * branch.points
                seconds += p * branch.seconds
            }
            return ShopPayout(hit, points, seconds)
        }
        val hit = when (gap) {
            EXPECTED_ONLY -> 0.0
            0L -> 1.0
            else -> nonShopPmf.entries.sumOf { (ticks, p) -> if (ticks >= gap) p else 0.0 }
        }
        return ShopPayout(hit, 0.0, 0.0)
    }

    fun value(wallet: Int, needed: Long, remainder: Int, ownsSpecial: Boolean): ShopPayout {
        if (needed == 0L) return value(wallet, EXPECTED_ONLY, remainder, ownsSpecial).copy(hit = 1.0)
        val gold = minOf(wallet, saturation)
        val gap = if (needed > maxTicks || needed > terminalMaxTicks + kotlin.math.ceil((gold + futureIncome) * maxTicksPerGold))
            EXPECTED_ONLY else needed
        return memo.getOrPut(EconomicWallet(gold, gap, remainder, ownsSpecial)) {
            var hit = 0.0
            var points = 0.0
            var seconds = 0.0
            val payouts = arrayOfNulls<ShopPayout>(stock.baskets.size)
            for ((index, basket) in stock.baskets.withIndex()) {
                if (basket.cost > gold) break
                if (basket.buysSpecialRelic && ownsSpecial) continue
                val owned = ownsSpecial || basket.buysSpecialRelic
                val left = gold - basket.cost
                if (basket.needsOverflow && (!allowOverflow || gold - basket.gatedCost < reserve)) continue
                val remaining = remainingGap(gap, basket.ticks)
                val ticks = remainder + basket.ticks
                val rem = (ticks % 100).toInt()
                var tail = leave(left, remaining, rem, owned)
                if (refill != null && left >= fee) {
                    val draw = refill.value(left - fee, remaining, rem, owned).add(0, 1.0)
                    if (draw.compare(tail) > 0) tail = draw
                }
                payouts[index] = tail.add(ticks / 100, basket.seconds)
            }
            for ((weight, indices) in stock.scenarios) {
                var best = emptyPayout
                for (index in indices) {
                    val candidate = payouts[index] ?: continue
                    if (candidate.compare(best) > 0) best = candidate
                }
                hit += weight * best.hit
                points += weight * best.points
                seconds += weight * best.seconds
            }
            ShopPayout(hit, points, seconds)
        }
    }
}

private fun remainingGap(gap: Long, gain: Long): Long =
    if (gap == EXPECTED_ONLY) gap else (gap - gain).coerceAtLeast(0L)

internal fun planEconomicShop(
    offers: List<ShopItem>, gold: Int, area: Int, context: LabyrinthRunPlanningContext,
    projection: ShopProjection?, ownedRelics: Set<Int>, ownedRoles: Set<String>,
    policy: ShopPlanningPolicy, currentModel: ShopShelfModel, regular: ShopShelfModel,
    used: Int, refreshFee: Int?, version: ShopStockVersion,
): EconomicShopPlan {
    val settings = context.scoreSettings
    val rate = settings.scoreRates.getValue(context.difficulty)
    val fixed = context.confirmedPts * 100 + context.scoreRemainder + (projection?.fixedTicks ?: 0L)
    val needed = if (context.targetScore <= 0) EXPECTED_ONLY
        else (context.targetScore.coerceAtMost(Long.MAX_VALUE / 100) * 100 - fixed).coerceAtLeast(0L)
    val nonShopPmf = projection?.nonShopPmf ?: mapOf(0L to 1.0)
    val discount = ShopDiscountModel(context.enhanceNodeIds?.contains(21) ?: context.enhanceNode21, 40003 in ownedRelics)
    val stock = offers.filter { !it.bannedEconomicOffer && (it.relicId == null || it.relicId !in ownedRelics) && it.collectionCount > 0 }
        .sortedByDescending { it.relicId == 40003 }
    val overflowProven = projection?.reachesFinalArea == true
    val routes = mutableMapOf<ShopDiscountModel, EconomicRound>()
    fun rounds(prices: ShopDiscountModel): EconomicRound = routes.getOrPut(prices) {
        val menuCache = mutableMapOf<ShopShelfModel, EconomicStock>()
        fun menus(model: ShopShelfModel) = menuCache.getOrPut(model) { EconomicStock(model.menus(prices, settings, rate, policy)) }
        var next: EconomicRound? = null
        var incomePmf: Map<Int, Double> = mapOf(0 to 1.0)
        var conservativeIncome = 0
        for (shop in projection?.shops.orEmpty().asReversed()) {
            val menu = menus(if (shop.area == 4) policy.area4Stock(ownedRelicIds = ownedRelics) else regular)
            var round: EconomicRound? = null
            for (i in policy.refreshLimit(shop.area, settings) downTo 0) {
                round = EconomicRound(menu, next, incomePmf, round, settings.refreshFeeOrNull(i) ?: 0, overflowProven, conservativeIncome, nonShopPmf)
            }
            next = round
            conservativeIncome = shop.conservativeIncomeBefore
            incomePmf = shop.incomePmf
        }
        var refill: EconomicRound? = null
        if (refreshFee != null && projection != null) {
            val menu = menus(currentModel)
            for (i in policy.refreshLimit(area, settings) downTo (used + 1)) {
                refill = EconomicRound(menu, next, incomePmf, refill, settings.refreshFeeOrNull(i) ?: 0, overflowProven, conservativeIncome, nonShopPmf)
            }
        }
        EconomicRound(noEconomicStock, next, incomePmf, refill, refreshFee ?: 0, overflowProven, conservativeIncome, nonShopPmf)
    }

    // Role assignment can be deferred until a winning basket is known. Augmenting
    // paths handle overlapping picker pools without branching over roster permutations.
    val pools = stock.map { item ->
        (item.choicePool.ifEmpty { setOfNotNull(item.characterId) } - ownedRoles).sorted()
    }
    val named = stock.indices.filter { stock[it].choicePool.isNotEmpty() || stock[it].characterId != null }.toSet()
    val assignments = mutableMapOf<Set<Int>, Map<Int, String>?>()
    fun assignment(basket: Set<Int>): Map<Int, String>? {
        val cards = basket.intersect(named)
        if (cards.isEmpty()) return emptyMap()
        if (cards in assignments) return assignments[cards]
        val users = mutableMapOf<String, Int>()
        fun assign(card: Int, seen: MutableSet<String>): Boolean {
            for (role in pools[card]) {
                if (!seen.add(role)) continue
                val previous = users[role]
                if (previous == null || assign(previous, seen)) {
                    users[role] = card
                    return true
                }
            }
            return false
        }
        val match = if (cards.all { assign(it, mutableSetOf()) }) users.entries.associate { it.value to it.key } else null
        assignments[cards] = match
        return match
    }

    data class ObservedPlan(val value: ShopPayout, val basket: Set<Int>, val action: ShopFirstAction)
    val decisions = mutableMapOf<Pair<Set<Int>, Int>, ObservedPlan>()
    val ties = linkedSetOf<String>()
    fun solve(bought: Set<Int>, left: Int, ticks: Long, prices: ShopDiscountModel): ObservedPlan =
        decisions.getOrPut(bought to left) {
            val gap = remainingGap(needed, ticks)
            val total = fixed % 100 + ticks
            val earned = total / 100
            val rem = (total % 100).toInt()

            val ownsSpecial = 30001 in ownedRelics || bought.any { stock[it].relicId == 30001 }
            val root = rounds(prices)
            var best = ObservedPlan(root.leave(left, gap, rem, ownsSpecial).add(earned, 0.0), bought, ShopFirstAction.Exit)
            if (root.refill != null && refreshFee != null && left >= refreshFee) {
                val draw = root.refill.value(left - refreshFee, gap, rem, ownsSpecial).add(earned, 1.0)
                if (draw.compare(best.value) > 0) best = ObservedPlan(draw, bought,
                    ShopFirstAction.Refresh(ShopRefreshQuote(version, used, refreshFee)))
            }
            for ((index, item) in stock.withIndex()) {
                if (index in bought || item.relicId != null && bought.any { stock[it].relicId == item.relicId }) continue
                val cost = if (prices == discount) item.observedPrice ?: prices.price(item.basePrice) else prices.price(item.basePrice)
                val wallet = left - cost
                if (wallet < 0 || item.needsOverflow && (!root.allowOverflow || wallet < root.reserve)) continue
                val basket = bought + index
                if (index in named && assignment(basket) == null) continue
                val gain = item.collectionCount.toLong() * rate * (if (item.isRelic) settings.relicPts else settings.unitPts)
                val after = solve(basket, wallet, ticks + gain,
                    if (item.relicId == 40003) prices.copy(relic40003 = true) else prices)
                val value = after.value.add(0, policy.purchaseTime(item))
                val cmp = value.compare(best.value)
                if (cmp < 0) continue
                if (cmp > 0 || best.action == ShopFirstAction.Exit) {
                    best = ObservedPlan(value, after.basket, ShopFirstAction.Buy(item.itemId))
                    if (bought.isEmpty()) ties.clear()
                }
                if (bought.isEmpty() && item.isRelic) ties += item.itemId
            }
            best
        }
    val best = solve(emptySet(), gold, 0, discount)
    val first = best.action
    val action = if (first is ShopFirstAction.Buy) {
        val index = stock.indexOfFirst { it.itemId == first.offerKey }
        val item = stock[index]
        val price = item.observedPrice ?: discount.price(item.basePrice)
        ties.retainAll(stock.filter { it.kind == item.kind && it.collectionCount == item.collectionCount &&
            (it.observedPrice ?: discount.price(it.basePrice)) == price }.map { it.itemId }.toSet())
        first.copy(characterId = assignment(best.basket)?.get(index))
    } else first
    return EconomicShopPlan(action, ties, best.value.hit, best.value.points)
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
    val eligibleOffers = offers.filterNot { it.bannedEconomicOffer }
    val rate = settings.scoreRates.getValue(difficulty)
    val refreshLimit = config.shopPolicy.refreshLimit(area, settings)
    val positiveShelves = shelfModel.shelves.filter { it.first > 0.0 }
        .map { (p, items) -> p to items.filterNot { it.bannedEconomicOffer } }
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

    fun objective(value: ShopContinuation) = value.expectedScore

    fun betterValue(candidate: ShopContinuation, best: ShopContinuation): Boolean {
        val scoreDiff = candidate.expectedScore - best.expectedScore
        if (abs(scoreDiff) > 1e-9) return scoreDiff > 0.0
        val hitDiff = candidate.hitProbability - best.hitProbability
        if (abs(hitDiff) > 1e-9) return hitDiff > 0.0
        return candidate.timeSeconds + 1e-9 < best.timeSeconds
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
    val queriedRoles = eligibleOffers.flatMapTo(mutableSetOf()) { it.queriedRoles() }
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
            val winsTie = priority < bestPriority && abs(plan.value.expectedScore - current.value.expectedScore) <= 1e-9 &&
                abs(plan.value.hitProbability - current.value.hitProbability) <= 1e-9 &&
                abs(plan.value.timeSeconds - current.value.timeSeconds) <= 1e-9
            if (!winsTie) return
        }
        bestPlan = plan
        bestPriority = priority
        if (boundedIncumbent?.let { better(it, plan) } != true) onBestPlan?.invoke(plan)
    }

    val discount0 = discountFor(start)
    fun effectivePrice(item: ShopItem, discount: ShopDiscountModel): Int =
        if (discount != discount0) minOf(item.observedPrice ?: Int.MAX_VALUE, discount.price(item.basePrice))
        else item.observedPrice ?: discount.price(item.basePrice)
    val prices0 = IntArray(eligibleOffers.size) { i -> eligibleOffers[i].observedPrice ?: discount0.price(eligibleOffers[i].basePrice) }
    val seconds0 = DoubleArray(eligibleOffers.size) { i -> config.shopPolicy.purchaseTime(eligibleOffers[i]) }
    if (onBestPlan != null) {
        val scoreExit = continuationSupport.boundedExit ?: ::exitValue
        consider(GlobalShopPlan(ShopFirstAction.Exit, scoreExit(start)), -1)
        for ((index, item) in eligibleOffers.withIndex()) {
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
                val price = effectivePrice(item, discount)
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
        return solveFallback(FallbackPosition(start, eligibleOffers, used), root = true)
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

    val hasDiscountRelicOnShelf = eligibleOffers.any { it.relicId == 40003 }
    val hasDuplicateRelicIdOnShelf = eligibleOffers.mapNotNull { it.relicId }.let { it.size != it.distinct().size }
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
                val price = effectivePrice(item, discount)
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
        return solveOrderSensitive(start, eligibleOffers, root = true)
    }

    // Without relic 40003 on the shelf, purchase order on the visible shelf does not change cost or state.
    // Explore anonymous-converting items first so bestPlan is seeded cheaply before concrete choice pools.
    val anonIndices = mutableListOf<Int>()
    val concreteNoChoiceIndices = mutableListOf<Int>()
    val choiceIndices = mutableListOf<Int>()
    for (i in eligibleOffers.indices) {
        val item = eligibleOffers[i]
        when {
            item.choicePool.isNotEmpty() -> choiceIndices += i
            item.collectionCount > 0 && item.relicId == null && item.characterId == null -> anonIndices += i
            else -> concreteNoChoiceIndices += i
        }
    }
    val ordered = anonIndices + concreteNoChoiceIndices + choiceIndices
    val remainingQueries = Array<Set<String>>(ordered.size + 1) { emptySet() }
    for (i in ordered.indices.reversed()) {
        remainingQueries[i] = remainingQueries[i + 1] + eligibleOffers[ordered[i]].queriedRoles()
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
            val buy = if (firstOrigIdx == Int.MAX_VALUE) null else ShopFirstAction.Buy(eligibleOffers[firstOrigIdx].itemId, firstRole)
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
        val item = eligibleOffers[origIdx]
        val price = prices0[origIdx]
        val itemSec = seconds0[origIdx]

        if (item.choicePool.isNotEmpty()) {
            // Explore skip first so bestPlan is already populated before evaluating choice roles.
            dfs(step + 1, state, accSec, firstOrigIdx, firstRole)
            if (price > state.gold) return
            val unowned = choiceRoles(item, state, ordered.drop(step + 1).map(eligibleOffers::get))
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
        visits, shopPolicy.area4Stock(ownedRelicIds = observedRelicIds), budget, shopPolicy.buyRelics)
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

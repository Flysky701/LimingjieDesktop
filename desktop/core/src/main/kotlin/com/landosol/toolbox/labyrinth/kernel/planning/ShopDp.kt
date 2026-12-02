package com.landosol.toolbox.labyrinth.kernel.planning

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
                extraBattlePts = 0.0, observedPrice = null) }),
        )

        /** With no observed Area 4 assortment, model its identified random-imprint offer type. */
        internal val unseenArea4 = forArea4(List(3) { ShopItem("area4-imprint-$it", ShopItemKind.ROLE_IMPRINT, 1200) })
            .copy(feasibleShelves = (0..3).map { relicSlots ->
                // Bound the three-row shelf by pricing each item at its cheapest tier.
                List(relicSlots) { ShopItem("area4-relic-$it", ShopItemKind.RELIC_1STAR, 1800) } +
                    List(9 - relicSlots) { ShopItem("area4-imprint-$it", ShopItemKind.ROLE_IMPRINT, 1200) }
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
) {
    init {
        require(purchaseSeconds.isFinite() && purchaseSeconds >= 0 && choiceImprintSeconds.isFinite() && choiceImprintSeconds >= 0)
    }

    fun refreshLimit(area: Int, settings: ScoreSettings): Int =
        if (refreshEnabled && area >= refreshFromArea)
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
) {
    private data class Decision(val value: Double, val action: Int)
    private data class Purchase(val next: VisibleShop, val pts: Long)
    private data class Future(val wallet: ShopWallet, val shops: Int)

    private val fees = settings.shopRefreshCosts
    private val refreshLimit = minOf(settings.maxShopRefreshes, maxRefreshes)
    private val shelves = shelfModel.shelves.filter { it.first > 0.0 }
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

    private fun purchase(state: VisibleShop, index: Int): Purchase {
        val item = state.shelf[index]
        val wallet = state.wallet
        val role = item.characterId?.takeIf { !item.isRelic && item.collectionCount > 0 }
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
        return shelves.map { (p, shelf) -> p to VisibleShop(shelf, wallet, shops, 0, emptySet(), allow) }
    }

    private fun refresh(state: VisibleShop): List<Pair<Double, VisibleShop>> {
        val wallet = state.wallet.copy(gold = state.wallet.gold - fees[state.refreshCount])
        return shelves.map { (p, shelf) ->
            p to VisibleShop(shelf, wallet, state.shops, state.refreshCount + 1, emptySet(), true)
        }
    }

    private fun futureValue(wallet: ShopWallet, shops: Int): Double =
        futureValues.getOrPut(Future(wallet, shops)) {
            if (shops == 0) retention?.invoke(wallet.gold) ?: 0.0
            else future(wallet, shops).sumOf { (p, visible) -> p * decision(visible).value }
        }

    private fun decision(state: VisibleShop): Decision = decisions.getOrPut(state) {
        var best = Decision(futureValue(state.wallet, state.shops - 1), EXIT)
        for ((index, item) in state.shelf.withIndex()) {
            if (index in state.bought || discount.price(item.basePrice) > state.wallet.gold) continue
            if (index > 0 && (index - 1) !in state.bought) {
                val prev = state.shelf[index - 1]
                if (prev.characterId == null && item.characterId == null &&
                    prev.relicId == null && item.relicId == null &&
                    prev.kind == item.kind && prev.basePrice == item.basePrice &&
                    prev.extraBattlePts == item.extraBattlePts && prev.collectionCount == item.collectionCount
                ) continue
            }
            val (next, pts) = purchase(state, index)
            val value = pts + item.extraBattlePts + decision(next).value
            if (value > best.value) best = Decision(value, index)
        }
        if (state.refreshAvailable && state.refreshCount < refreshLimit && fees[state.refreshCount] <= state.wallet.gold) {
            val value = refresh(state).sumOf { (p, next) -> p * decision(next).value }
            if (value > best.value) best = Decision(value, REFRESH)
        }
        best
    }

    private fun mix(states: List<Pair<Double, VisibleShop>>): Map<Long, Double> = buildMap {
        for ((weight, state) in states) {
            for ((pts, p) in visibleDistribution(state)) {
                put(pts, (get(pts) ?: 0.0) + weight * p)
            }
        }
    }

    private fun visibleDistribution(state: VisibleShop): Map<Long, Double> = visibleScores.getOrPut(state) {
        when (val action = decision(state).action) {
            EXIT -> distribution(state.wallet, state.shops - 1)
            REFRESH -> mix(refresh(state))
            else -> {
                val (next, pts) = purchase(state, action)
                visibleDistribution(next).mapKeys { (later, _) -> pts + later }
            }
        }
    }

    fun distribution(wallet: ShopWallet, shops: Int): Map<Long, Double> = futureScores.getOrPut(Future(wallet, shops)) {
        if (shops == 0) mapOf(0L to 1.0) else mix(future(wallet, shops))
    }

    fun plan(initial: VisibleShop): ShopPlanEvaluation {
        var state = initial
        val initialDecision = decision(state)
        var action = initialDecision.action
        val indices = mutableListOf<Int>()
        while (action >= 0) {
            indices += action
            state = purchase(state, action).next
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
    val exitStates: Lazy<Set<ShopExitState>>,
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
): GlobalShopPlan {
    require(used >= 0 && initial.gold >= 0 && offers.map { it.itemId }.distinct().size == offers.size)
    require(isLastReachableShop || onExit != null)
    val rate = settings.scoreRates.getValue(difficulty)
    val refreshLimit = config.shopPolicy.refreshLimit(area, settings)
    val exits = mutableMapOf<ShopExitState, ShopContinuation>()
    data class Position(val assets: ShopExitState, val shelf: List<ShopItem>, val used: Int)
    val plans = mutableMapOf<Position, GlobalShopPlan>()

    fun objective(value: ShopContinuation) = if (targetScore > 0)
        value.hitProbability - config.lambdaRate * value.timeSeconds else value.expectedScore

    fun better(candidate: GlobalShopPlan, best: GlobalShopPlan): Boolean {
        val difference = objective(candidate.value) - objective(best.value)
        return difference > 1e-9 || (kotlin.math.abs(difference) <= 1e-9 &&
            candidate.value.timeSeconds + 1e-9 < best.value.timeSeconds)
    }

    fun solve(position: Position): GlobalShopPlan = plans.getOrPut(position) {
        val (state, shelf, count) = position
        var best = GlobalShopPlan(ShopFirstAction.Exit, exits.getOrPut(state) {
            onExit?.invoke(state) ?: (state.scoreTicks / 100).let {
                ShopContinuation(it.toDouble(), if (it >= targetScore) 1.0 else 0.0, 0.0)
            }
        }, lazyOf(setOf(state)))
        val discount = discountFor(state)
        for ((index, item) in shelf.withIndex()) {
            val price = item.observedPrice ?: discount.price(item.basePrice)
            if (price > state.gold || item.relicId in state.relics) continue
            val roles = if (item.choicePool.isEmpty()) listOf(item.characterId)
                else (item.choicePool - state.roles).sorted()
            val remaining = shelf.filterIndexed { slot, _ -> slot != index }
            for (role in roles) {
                if (role != null && role in state.roles) continue
                val award = item.markAward
                val after = state.copy(
                    gold = state.gold - price,
                    scoreTicks = state.scoreTicks + item.collectionCount.toLong() * rate *
                        (if (item.isRelic) settings.relicPts else settings.unitPts),
                    roles = role?.let { state.roles + it } ?: state.roles,
                    relics = item.relicId?.let { state.relics + it } ?: state.relics,
                    marks = award?.let { state.marks + (it.mark to (state.marks.getOrDefault(it.mark, 0) + it.count)) }
                        ?: state.marks,
                    reviveAvailable = state.reviveAvailable ||
                        (item.relicId == REVIVE_RELIC_ID && REVIVE_RELIC_ID !in state.relics),
                    concreteAssets = state.concreteAssets && (item.collectionCount == 0 || role != null || item.relicId != null),
                )
                val next = solve(Position(after, remaining, count))
                val seconds = config.shopPolicy.purchaseTime(item)
                val buy = GlobalShopPlan(ShopFirstAction.Buy(item.itemId, role),
                    next.value.copy(timeSeconds = next.value.timeSeconds + seconds), next.exitStates)
                if (better(buy, best)) best = buy
            }
        }
        val fee = settings.refreshFeeOrNull(count)
        if (count < refreshLimit && (count > used || refreshButtonEnabled) && fee != null && fee <= state.gold) {
            val after = state.copy(gold = state.gold - fee)
            val branches = shelfModel.shelves.filter { it.first > 0 }.map { (p, items) ->
                p to solve(Position(after, items, count + 1))
            }
            val value = ShopContinuation(
                branches.sumOf { (p, next) -> p * next.value.expectedScore },
                branches.sumOf { (p, next) -> p * next.value.hitProbability },
                1.0 + branches.sumOf { (p, next) -> p * next.value.timeSeconds },
                branches.any { (_, next) -> next.value.usedBattleModel },
            )
            val refresh = GlobalShopPlan(ShopFirstAction.Refresh(ShopRefreshQuote(stock, count, fee)), value,
                lazy { branches.flatMapTo(mutableSetOf()) { it.second.exitStates.value } })
            if (better(refresh, best)) best = refresh
        }
        best
    }
    return solve(Position(initial, offers, used))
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
): ShopPlanEvaluation {
    val shelf = items.toList()
    require(gold >= 0 && remainingShops >= 1 && refreshCount >= 0 && scoreRemainder in 0..99)
    require(boughtMask >= 0 && Int.SIZE_BITS - boughtMask.countLeadingZeroBits() <= shelf.size)
    val bought = shelf.indices.take(Int.SIZE_BITS - 1).filter { boughtMask and (1 shl it) != 0 }.toSet()
    val owned = ownedCharacterIds + bought.mapNotNull { index ->
        shelf[index].takeUnless(ShopItem::isRelic)?.characterId
    }
    val flags = if (isFinalArea) List(remainingShops - 1) { false } else futureRefreshAvailable
    val dp = ShopDp(settings, difficulty, discountModel, shelfModel, maxRefreshes, coinRetentionValueFn, flags)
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
): ShopPlanResult = evaluateShopVisit(
    items, gold, settings, difficulty, discountModel, shelfModel, refreshCount, maxRefreshes,
    refreshAvailable, isFinalArea, remainingShops, boughtMask, coinRetentionValueFn,
    ownedCharacterIds, scoreRemainder, futureRefreshAvailable,
).plan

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
): Map<Long, Double> {
    require(gold >= 0 && remainingShops >= 0 && scoreRemainder in 0..99)
    return ShopDp(settings, difficulty, discountModel, shelfModel, maxRefreshes)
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
): Double = shopScoreDistribution(
    gold, remainingShops, settings, difficulty, discountModel, shelfModel, maxRefreshes, ownedCharacterIds, scoreRemainder,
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
): Double {
    val goldAfter = Math.addExact(goldBefore, deltaGold)
    require(goldBefore >= 0 && goldAfter >= 0 && remainingShops >= 0 && scoreRemainder in 0..99)
    val dp = ShopDp(settings, difficulty, discountModel, shelfModel, maxRefreshes)
    val wallet = ShopWallet(goldBefore, ownedCharacterIds, scoreRemainder)
    return dp.distribution(wallet.copy(gold = goldAfter), remainingShops).mean() - dp.distribution(wallet, remainingShops).mean()
}

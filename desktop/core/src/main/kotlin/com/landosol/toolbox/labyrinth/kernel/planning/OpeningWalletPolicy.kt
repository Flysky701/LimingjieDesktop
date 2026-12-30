package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.LabyrinthCombatKind
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import java.util.BitSet

internal data class OpeningPurchase(val price: Int, val points: Long, val grants30001: Boolean, val seconds: Double)
internal data class OpeningShopChoice(val purchase: OpeningPurchase, val exit: Boolean, val refresh: Boolean)

/**
 * Primary Bellman value for an unopened map with the official anonymous shelves. Conditioned
 * on winning each battle, neither survival nor previously collected whole points affect the
 * remaining expected score. Only the wallet, Jun's duplicate reward and the Area 4 relic do.
 * The full solver evaluates probability, time and the route witness for all primary-score ties.
 */
internal class OpeningWalletPolicy(
    graph: RouteGraph, settings: ScoreSettings, difficulty: Int, policy: ShopPlanningPolicy,
    economy: OpeningEconomy, events: UnknownEventPool,
    blockPoints: (Long) -> Long, hasFutureShop: (Long) -> Boolean,
    stock: (Long, Boolean) -> List<Pair<Double, List<OpeningPurchase>>>,
    private val reserve: (Boolean) -> Unit,
    checkCancelled: () -> Unit,
    unrestricted: OpeningWalletPolicy?,
    sharedSuffix: Set<Long>,
) {
    private class WalletTable(val thresholds: IntArray) {
        // A prefix can reach very few of its theoretical wallet classes. Allocate only touched pages.
        private val pages = arrayOfNulls<DoubleArray>(((thresholds.size + 127) / 128) * 4)
        private val ranges = arrayOfNulls<Array<LongRange?>>(pages.size)
        val choices = HashMap<Int, List<Pair<Double, List<OpeningShopChoice>>>>()
        // Index the floor at each bucket start, using at most eight entries per threshold.
        // Dense wallets use one bucket per coin. Sparse ones still resolve the exact balance.
        private val shift = (thresholds.last() / thresholds.size / 8).let { Int.SIZE_BITS - it.countLeadingZeroBits() }
        private val floors = if (thresholds.size > 8) {
            var i = 0
            IntArray((thresholds.last() ushr shift) + 1) { bucket ->
                val start = bucket shl shift
                while (i < thresholds.lastIndex && thresholds[i + 1] <= start) i++
                i
            }
        } else null

        private fun index(gold: Int): Int {
            if (gold >= thresholds.last()) return thresholds.lastIndex
            if (gold <= 0) return 0
            var i = floors?.get(gold ushr shift) ?: 0
            if (i + 8 <= thresholds.lastIndex && thresholds[i + 8] <= gold) {
                // A very uneven bucket can still contain many thresholds.
                val hit = thresholds.binarySearch(gold, fromIndex = i + 8)
                return if (hit >= 0) hit else -hit - 2
            }
            while (thresholds[i + 1] <= gold) i++
            return i
        }
        fun floor(gold: Int) = thresholds[index(gold)]
        inline fun range(gold: Int, assets: Int, compute: (Int) -> LongRange): LongRange {
            val i = index(gold)
            val pageIndex = (i / 128) * 4 + assets
            val page = ranges[pageIndex] ?: arrayOfNulls<LongRange>(128).also { ranges[pageIndex] = it }
            val offset = i % 128
            return page[offset] ?: compute(thresholds[i]).also { page[offset] = it }
        }
        inline fun value(gold: Int, assets: Int, compute: (Int) -> Double): Double {
            val i = index(gold)
            val pageIndex = (i / 128) * 4 + assets
            val page = pages[pageIndex] ?: DoubleArray(128) { -1.0 }.also { pages[pageIndex] = it }
            val offset = i % 128
            val cached = page[offset]
            if (cached >= 0.0) return cached
            return compute(thresholds[i]).also { page[offset] = it }
        }
    }

    private data class Reward(val probability: Double, val coins: Int, val points: Long, val addsJun: Boolean = false)
    private class Stock(shelves: List<Pair<Double, List<OpeningPurchase>>>) {
        val purchases = shelves.flatMap { it.second }.distinct()
        val availability = shelves.map { (p, buys) -> p to buys.map(purchases::indexOf).distinct().toIntArray() }
    }
    private inner class FixedIncome(val points: Long, val coins: Int, val next: Step?)
    private inner class Step(
        val children: List<Step>, val base: Long, val mask: Int, val table: WalletTable,
        val rewards: Array<List<Reward>>, val tiers: IntArray,
        val stock: List<Stock>, val rounds: List<WalletTable>, val fees: IntArray,
    ) {
        // A forced stretch with deterministic clear receipts is one addition in the economic DP.
        // The probability solver still resolves the individual encounters, including a possible revive.
        private val fixed: FixedIncome? = if (rounds.isEmpty() && children.size <= 1 && tiers.size == 1 && rewards[0] == rewards[1]) {
            rewards[0].singleOrNull()?.takeIf { it.probability == 1.0 && !it.addsJun }?.let { r ->
                val child = children.singleOrNull()
                val tail = child?.fixed
                FixedIncome(base + r.points + (tail?.points ?: 0L), r.coins + (tail?.coins ?: 0),
                    if (tail == null) child else tail.next)
            }
        } else null

        fun after(gold: Int, assets: Int): Double = when (children.size) {
            0 -> 0.0
            1 -> children[0].score(gold, assets)
            else -> children.maxOf { it.score(gold, assets) }
        }

        fun score(gold: Int, assets: Int): Double {
            fixed?.let { return it.points + (it.next?.score(gold + it.coins, assets) ?: 0.0) }
            if (rounds.isNotEmpty()) return base + visit(0, gold, assets)
            return table.value(gold, assets and mask) { balance ->
                reserve(false)
                val tier = tiers.indexOfLast { it <= balance }
                val outcomes = rewards[tier * 2 + (assets and JUN)]
                var value = base.toDouble()
                for (r in outcomes) value += r.probability * (r.points +
                    after(balance + r.coins, if (r.addsJun) assets or JUN else assets))
                value
            }
        }

        fun visit(used: Int, gold: Int, assets: Int): Double = rounds[used].value(gold, assets and mask) { balance ->
            reserve(true)
            val shelf = stock[if (assets and RELIC != 0) 1 else 0]
            val values = DoubleArray(shelf.purchases.size) { index ->
                val buy = shelf.purchases[index]
                val left = balance - buy.price
                if (left < 0) return@DoubleArray Double.NEGATIVE_INFINITY
                val next = if (buy.grants30001) assets or RELIC else assets
                val exit = after(left, next)
                val fee = fees.getOrNull(used)
                buy.points + if (fee != null && left >= fee) maxOf(exit, visit(used + 1, left - fee, next)) else exit
            }
            var value = 0.0
            for ((p, allowed) in shelf.availability) value += p * allowed.maxOf { values[it] }
            value
        }

        private fun afterRange(gold: Int, assets: Int): LongRange {
            if (children.isEmpty()) return 0L..0L
            if (children.size == 1) return children.single().range(gold, assets)
            val best = after(gold, assets)
            var lo = Long.MAX_VALUE
            var hi = Long.MIN_VALUE
            for (child in children) if (child.score(gold, assets) >= best - tolerance) {
                val range = child.range(gold, assets)
                lo = minOf(lo, range.first)
                hi = maxOf(hi, range.last)
            }
            return lo..hi
        }

        fun range(gold: Int, assets: Int): LongRange {
            fixed?.let { income ->
                val next = income.next?.range(gold + income.coins, assets) ?: return income.points..income.points
                return if (income.points == 0L) next else (income.points + next.first)..(income.points + next.last)
            }
            if (rounds.isNotEmpty()) return visitRange(0, gold, assets).let { (base + it.first)..(base + it.last) }
            return table.range(gold, assets and mask) { balance ->
                reserve(false)
                var lo = Long.MAX_VALUE
                var hi = Long.MIN_VALUE
                for (r in rewards[tiers.indexOfLast { it <= balance } * 2 + (assets and JUN)]) {
                    val future = afterRange(balance + r.coins, if (r.addsJun) assets or JUN else assets)
                    lo = minOf(lo, r.points + future.first)
                    hi = maxOf(hi, r.points + future.last)
                }
                (base + lo)..(base + hi)
            }
        }

        fun visitRange(used: Int, gold: Int, assets: Int): LongRange = rounds[used].range(gold, assets and mask) { balance ->
            reserve(true)
            var lo = Long.MAX_VALUE
            var hi = Long.MIN_VALUE
            for ((_, choices) in choices(used, balance, assets)) for ((buy, leave, refresh) in choices) {
                val left = balance - buy.price
                val next = if (buy.grants30001) assets or RELIC else assets
                if (leave) {
                    val future = afterRange(left, next)
                    lo = minOf(lo, buy.points + future.first)
                    hi = maxOf(hi, buy.points + future.last)
                }
                if (refresh) {
                    val future = visitRange(used + 1, left - fees[used], next)
                    lo = minOf(lo, buy.points + future.first)
                    hi = maxOf(hi, buy.points + future.last)
                }
            }
            lo..hi
        }

        fun choices(used: Int, gold: Int, assets: Int): List<Pair<Double, List<OpeningShopChoice>>> {
            val table = rounds[used]
            val balance = table.floor(gold)
            return table.choices.getOrPut(balance * 4 + (assets and mask)) { bestBaskets(used, balance, assets) }
        }

        private fun bestBaskets(used: Int, balance: Int, assets: Int): List<Pair<Double, List<OpeningShopChoice>>> {
            reserve(true)
            val shelf = stock[if (assets and RELIC != 0) 1 else 0]
            val fee = fees.getOrNull(used)
            val exits = DoubleArray(shelf.purchases.size) { Double.NEGATIVE_INFINITY }
            val refreshes = exits.copyOf()
            for ((i, buy) in shelf.purchases.withIndex()) {
                val left = balance - buy.price
                if (left < 0) continue
                val next = if (buy.grants30001) assets or RELIC else assets
                exits[i] = buy.points + after(left, next)
                if (fee != null && left >= fee) refreshes[i] = buy.points + visit(used + 1, left - fee, next)
            }
            return shelf.availability.map { (p, allowed) ->
                val best = allowed.maxOf { maxOf(exits[it], refreshes[it]) }
                p to buildList {
                    for (i in allowed) {
                        val leave = exits[i] >= best - tolerance
                        val refresh = refreshes[i] >= best - tolerance
                        if (leave || refresh) add(OpeningShopChoice(shelf.purchases[i], leave, refresh))
                    }
                }
            }
        }
    }

    private val steps = HashMap<Long, Step>()
    private val rate = settings.scoreRates.getValue(difficulty) / 100.0
    private val tolerance = 1e-9 / rate
    fun nodeScore(id: Long, gold: Int, assets: Int) = steps.getValue(id).score(gold, assets) * rate
    fun nodeGold(id: Long, gold: Int) = steps.getValue(id).table.floor(gold)
    fun visitGold(id: Long, used: Int, gold: Int) = steps.getValue(id).rounds[used].floor(gold)
    fun nodeRange(id: Long, gold: Int, assets: Int) = steps.getValue(id).range(gold, assets)
    fun visitRange(id: Long, used: Int, gold: Int, assets: Int) = steps.getValue(id).visitRange(used, gold, assets)
    fun choices(id: Long, used: Int, gold: Int, assets: Int) = steps.getValue(id).choices(used, gold, assets)
    fun assetsAt(id: Long, roles: Set<String>, relics: Set<Int>) = assets(roles, relics) and steps.getValue(id).mask

    init {
        val finalArea = if (difficulty == 1) 3 else 5
        val shelfCache = mutableMapOf<Pair<Int, Boolean>, Stock>()
        val effects = economy.effects
        val maxGold = graph.starts.associateWith { economy.gold }.toMutableMap()
        val receipts = graph.order.filterNot(sharedSuffix::contains).associateWith { id ->
            checkCancelled()
            val n = graph.nodes.getValue(id)
            val tiers = if (n.blockType == Node.EVENT && events.walletDependent(n.area, effects.hasRelic40009))
                intArrayOf(0, 600, 1800) else intArrayOf(0)
            val final = n.blockType == Node.BOSS && n.area == finalArea
            val rewards = Array(tiers.size * 2) { i ->
                when (n.blockType) {
                    Node.EVENT -> events.clearOutcomes(n.area, effects.hasRelic40009, tiers[i / 2], hasFutureShop(id),
                        if (i % 2 == 1) setOf("1047") else emptySet()).map { (reward, p) ->
                        Reward(p, reward.coins, reward.base, reward.addsJun)
                    }
                    Node.NORMAL_BATTLE, Node.EX_BATTLE, Node.BOSS -> {
                        val (kind, win) = when (n.blockType) {
                            Node.BOSS -> LabyrinthCombatKind.BOSS to settings.bossPts
                            Node.EX_BATTLE -> LabyrinthCombatKind.EX to settings.exPts
                            else -> LabyrinthCombatKind.NORMAL to settings.normalPts
                        }
                        BattleIncomeRules.fallbackClearPriors(kind, final).map { prior ->
                            Reward(prior.weight, requireNotNull(BattleIncomeRules.goldOnWin(kind, prior.winningTeamIndex,
                                prior.gameRemainingSec, final, effects)), win + settings.nodeDropBase(n.blockType, final))
                        }
                    }
                    else -> listOf(Reward(1.0, 0, settings.nodeDropBase(n.blockType)))
                }
            }
            // No purchase increases the wallet. This forward bound also covers a successful retry.
            maxGold[id]?.let { gold ->
                val after = (gold.toLong() + rewards.maxOf { os -> os.maxOf { it.coins } }).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                for (child in graph.children.getValue(id)) maxGold[child] = maxOf(maxGold[child] ?: 0, after)
            }
            tiers to rewards
        }
        for (id in graph.order.asReversed()) {
            checkCancelled()
            if (id in sharedSuffix) {
                steps[id] = requireNotNull(unrestricted).steps.getValue(id)
                continue
            }
            val n = graph.nodes.getValue(id)
            val children = graph.children.getValue(id).map(steps::getValue)
            val after = when (children.size) {
                0 -> intArrayOf(0)
                1 -> children.single().table.thresholds
                else -> BitSet().apply { for (c in children) for (t in c.table.thresholds) set(t) }.stream().toArray()
            }
            val cap = maxGold[id] ?: 0
            val (tiers, rewards) = receipts.getValue(id)
            val isShop = n.blockType == Node.SHOP && policy.buyRelics
            val stocks = if (!isShop) emptyList() else listOf(false, true).map { owns ->
                shelfCache.getOrPut(n.area to owns) { Stock(stock(id, owns)) }
            }
            val limit = if (isShop) policy.refreshLimit(n.area, settings) else 0
            val fees = IntArray(limit) { requireNotNull(settings.refreshFeeOrNull(it)) }
            val rounds = if (!isShop) emptyList() else {
                val costs = stocks.flatMap { s -> s.purchases.map { -it.price } }.distinct()
                val exit = shifted(after, costs, intArrayOf(0), cap)
                val thresholds = Array(limit + 1) { exit }
                for (u in limit - 1 downTo 0) {
                    thresholds[u] = shifted(thresholds[u + 1], costs.map { it - fees[u] }, exit, cap)
                }
                thresholds.map(::WalletTable)
            }
            val table = rounds.firstOrNull() ?: WalletTable(shifted(after, rewards.flatMap { os -> os.map { it.coins } }.distinct(), tiers, cap))
            var mask = children.fold(0) { bits, child -> bits or child.mask }
            if (rewards.any { os -> os.any { it.addsJun } }) mask = mask or JUN
            if (stocks.any { s -> s.purchases.any { it.grants30001 } }) mask = mask or RELIC
            val base = if (n.blockType in listOf(Node.START, Node.CLEAR, Node.UNKNOWN)) 0 else blockPoints(id)
            steps[id] = Step(children, base, mask, table, rewards, tiers, stocks, rounds, fees)
        }
    }

    companion object {
        const val JUN = 1
        const val RELIC = 2
        fun assets(roles: Set<String>, relics: Set<Int>) =
            (if ("1047" in roles) JUN else 0) or (if (30001 in relics) RELIC else 0)

        // Take the inverse image of every future decision boundary under each possible wallet
        // change. In particular, a refresh has to fund both the basket and the next shelf's fee.
        private fun shifted(after: IntArray, deltas: List<Int>, limits: IntArray, cap: Int): IntArray {
            if (deltas.size == 1 && deltas[0] == 0 && limits.size == 1) return after
            val bits = BitSet()
            for (limit in limits) if (limit <= cap) bits.set(limit)
            for (delta in deltas) for (t in after) {
                val before = t - delta
                if (before > cap) break
                if (before > 0) bits.set(before)
            }
            return bits.stream().toArray()
        }
    }
}

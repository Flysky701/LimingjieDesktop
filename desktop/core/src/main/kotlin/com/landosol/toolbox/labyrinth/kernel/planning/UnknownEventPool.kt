package com.landosol.toolbox.labyrinth.kernel.planning

/** Root cards seen on each floor. The 2xxx/3xxx cards are continuations of a single draw.
 * The catalogue supplies outcomes but no server draw weights, so each eligible root has one vote. */
private val eventRoots = mapOf(
    1 to listOf(1101, 1102, 1103, 1104, 1105),
    2 to listOf(1101, 1102, 1103, 1104, 1107, 1108, 1109),
    3 to listOf(1107, 1108, 1110, 1111, 1112, 1113),
    4 to listOf(1110, 1111, 1112, 1314, 1315, 1316, 1117),
    5 to listOf(1314, 1315, 1316, 1117),
)

internal data class UnknownEventReward(val base: Long, val coins: Int, val collection: Boolean,
    val wipe: Boolean = false, val usedRevive: Boolean = false, val extraSeconds: Double = 0.0, val addsJun: Boolean = false)

internal class UnknownEventPool(private val settings: ScoreSettings, exWinProb: Double, private val hasBattleGoldBonus: Boolean = false) {
    private val trees = listOf(false, true).associateWith { officialEventTree(1.0, exWinProb, it, hasBattleGoldBonus) }
    private val clearTrees = listOf(false, true).associateWith { officialEventTree(1.0, 1.0, it, hasBattleGoldBonus) }
    private val ceilingTrees = listOf(false, true).associateWith {
        officialEventTree(1.0, 1.0, it, hasBattleGoldBonus, battleRemainingSec = 90.0)
    }
    private data class Draw(val area: Int, val reduced: Boolean, val funds: Int, val hasFutureShop: Boolean,
        val ownsJun: Boolean, val revive: Boolean)
    private data class QuantileDraw(val area: Int, val reduced: Boolean, val funds: Int, val ownsJun: Boolean,
        val quantileMilli: Int, val remainingSecTenth: Int)
    private val cache = mutableMapOf<Draw, Map<UnknownEventReward, Double>>()
    private val clearCache = mutableMapOf<Draw, Map<UnknownEventReward, Double>>()
    private val ceilingCache = mutableMapOf<Draw, List<UnknownEventReward>>()
    private val quantileCeilingCache = mutableMapOf<QuantileDraw, List<UnknownEventReward>>()

    private fun collection(branch: EventBranchSpec, ownsJun: Boolean): Long {
        val named = branch.characterIds.count { it != "1047" || !ownsJun }
        return (branch.newUnits + named).toLong() * settings.unitPts + branch.newRelics.toLong() * settings.relicPts
    }

    fun walletDependent(area: Int, reduced: Boolean) = reduced && 1316 in eventRoots.getValue(area)

    private fun walletTier(area: Int, reduced: Boolean, wallet: Int): Int = when {
        !walletDependent(area, reduced) || wallet < 600 -> 0
        wallet < 1800 -> 600
        else -> 1800
    }

    fun outcomes(area: Int, reduced: Boolean, wallet: Int, hasFutureShop: Boolean = true,
        ownedRoles: Set<String> = emptySet(), revive: Boolean = false): Map<UnknownEventReward, Double> {
        // A reduced 2000 prize leaves a 600 shortfall for round two. Winning that
        // round leaves a total net 2200, requiring 1800 starting coins for round three.
        val draw = Draw(area, reduced, walletTier(area, reduced, wallet), hasFutureShop, "1047" in ownedRoles, revive)
        return cache.getOrPut(draw) { aggregate(draw, trees.getValue(draw.reduced)) }
    }

    /** Clear-conditioned unknown event distribution (arena battles assumed cleared; non-battle randomness preserved). */
    fun clearOutcomes(area: Int, reduced: Boolean, wallet: Int, hasFutureShop: Boolean = true,
        ownedRoles: Set<String> = emptySet()): Map<UnknownEventReward, Double> {
        val draw = Draw(area, reduced, walletTier(area, reduced, wallet), hasFutureShop, "1047" in ownedRoles, false)
        return clearCache.getOrPut(draw) { aggregate(draw, clearTrees.getValue(draw.reduced)) }
    }

    /**
     * Feasible Pareto hull across legal player choices and branches.
     * - [ceilingQuantile] >= 1.0: strict mathematical support across all branches (90s arena battles).
     * - [ceilingQuantile] < 1.0 (e.g. 0.90): trims extreme tail jackpots (such as 1.8% 3-stage
     *   fishing/slot streaks) to the marginal [ceilingQuantile] quantile of the area's clear outcome
     *   distribution with [battleRemainingSec].
     */
    fun ceilingOutcomes(
        area: Int,
        reduced: Boolean,
        wallet: Int,
        ownedRoles: Set<String> = emptySet(),
        ceilingQuantile: Double = 1.0,
        battleRemainingSec: Double = 90.0,
    ): List<UnknownEventReward> {
        val roots = eventRoots.getValue(area)
        val funds = when {
            1107 in roots -> if (wallet >= 2000) 2000 else 0
            reduced && 1316 in roots -> when {
                wallet < 600 -> 0
                wallet < 1800 -> 600
                else -> 1800
            }
            else -> 0
        }
        val ownsJun = "1047" in ownedRoles
        if (ceilingQuantile >= 1.0) {
            val draw = Draw(area, reduced, funds, true, ownsJun, false)
            return ceilingCache.getOrPut(draw) { aggregateCeiling(roots, draw) }
        }
        val qDraw = QuantileDraw(
            area = area,
            reduced = reduced,
            funds = funds,
            ownsJun = ownsJun,
            quantileMilli = kotlin.math.round(ceilingQuantile.coerceIn(0.5, 1.0) * 1000.0).toInt(),
            remainingSecTenth = kotlin.math.round(battleRemainingSec.coerceIn(0.0, 90.0) * 10.0).toInt(),
        )
        return quantileCeilingCache.getOrPut(qDraw) {
            aggregateQuantileCeiling(roots, qDraw, ceilingQuantile.coerceIn(0.5, 1.0), battleRemainingSec.coerceIn(0.0, 90.0))
        }
    }

    private fun aggregateQuantileCeiling(
        roots: List<Int>,
        qDraw: QuantileDraw,
        quantile: Double,
        battleRemainingSec: Double,
    ): List<UnknownEventReward> {
        val tree = officialEventTree(1.0, 1.0, qDraw.reduced, hasBattleGoldBonus, battleRemainingSec = battleRemainingSec)
        val draw = Draw(qDraw.area, qDraw.reduced, qDraw.funds, true, qDraw.ownsJun, false)
        // Evaluate both shop-valuing and score-valuing root policies to obtain the marginal
        // score-tail and coin-tail thresholds without dropping legitimate player choice branches.
        val distCash = aggregate(draw, tree)
        val distScore = aggregate(draw.copy(hasFutureShop = false), tree)
        val tailThreshold = (1.0 - quantile).coerceIn(0.0, 1.0)
        val baseCap = upperQuantileLong(distScore.entries.map { it.key.base to it.value }, tailThreshold)
        val coinsCap = upperQuantileInt(distCash.entries.map { it.key.coins to it.value }, tailThreshold)

        val raw = mutableSetOf<UnknownEventReward>()
        fun walk(id: Int, base: Long, gold: Int, collection: Boolean) {
            for (option in tree.getValue(id)) {
                if (option.conditionValue > qDraw.funds + gold) continue
                for (branch in option.branches) {
                    if (branch.terminalWipe) continue
                    val collect = collection(branch, qDraw.ownsJun)
                    val points = base + collect
                    val net = gold - option.conditionValue + branch.goldDelta
                    val acquired = collection || collect > 0
                    val next = branch.nextEventId
                    if (next == null) {
                        raw += UnknownEventReward(
                            points,
                            net,
                            acquired,
                            addsJun = !qDraw.ownsJun && "1047" in branch.characterIds,
                        )
                    } else {
                        walk(next, points, net, acquired)
                    }
                }
            }
        }
        for (id in roots) walk(id, 0L, 0, false)
        val capped = raw.filter { it.base <= baseCap && it.coins <= coinsCap }
            .ifEmpty { raw.map { it.copy(base = minOf(it.base, baseCap), coins = minOf(it.coins, coinsCap)) } }
        return paretoCeiling(capped)
    }

    private fun upperQuantileLong(samples: List<Pair<Long, Double>>, tailThreshold: Double): Long {
        val sorted = samples.sortedByDescending { it.first }
        var cum = 0.0
        for ((value, p) in sorted) {
            cum += p
            if (cum + 1e-12 >= tailThreshold) return value
        }
        return sorted.lastOrNull()?.first ?: 0L
    }

    private fun upperQuantileInt(samples: List<Pair<Int, Double>>, tailThreshold: Double): Int {
        val sorted = samples.sortedByDescending { it.first }
        var cum = 0.0
        for ((value, p) in sorted) {
            cum += p
            if (cum + 1e-12 >= tailThreshold) return value
        }
        return sorted.lastOrNull()?.first ?: 0
    }

    private fun paretoCeiling(raw: Collection<UnknownEventReward>): List<UnknownEventReward> =
        raw.groupBy { it.collection to it.addsJun }.values.flatMap { group ->
            var bestBase = Long.MIN_VALUE
            group.sortedWith(compareByDescending<UnknownEventReward> { it.coins }.thenByDescending { it.base }).filter {
                if (it.base <= bestBase) false else { bestBase = it.base; true }
            }
        }

    private fun aggregateCeiling(roots: List<Int>, draw: Draw): List<UnknownEventReward> {
        val raw = mutableSetOf<UnknownEventReward>()
        val tree = ceilingTrees.getValue(draw.reduced)
        fun walk(id: Int, base: Long, gold: Int, collection: Boolean) {
            for (option in tree.getValue(id)) {
                if (option.conditionValue > draw.funds + gold) continue
                for (branch in option.branches) {
                    if (branch.terminalWipe) continue
                    val collect = collection(branch, draw.ownsJun)
                    val points = base + collect
                    val net = gold - option.conditionValue + branch.goldDelta
                    val acquired = collection || collect > 0
                    val next = branch.nextEventId
                    if (next == null) raw += UnknownEventReward(points, net, acquired, addsJun = !draw.ownsJun && "1047" in branch.characterIds)
                    else walk(next, points, net, acquired)
                }
            }
        }
        for (id in roots) walk(id, 0L, 0, false)
        return paretoCeiling(raw)
    }

    private fun aggregate(draw: Draw, tree: Map<Int, List<EventOptionSpec>>): Map<UnknownEventReward, Double> {
        val roots = eventRoots.getValue(draw.area)
        val result = mutableMapOf<UnknownEventReward, Double>()
        fun emit(p: Double, reward: UnknownEventReward) {
            if (p > 0) result[reward] = result.getOrDefault(reward, 0.0) + p / roots.size
        }
        fun walk(id: Int, p: Double, base: Long, gold: Int, collection: Boolean) {
            val options = tree.getValue(id)
            val option = when (id) {
                1105, 1109, 1113, 1117 -> options.last() // Arena EX
                1107 -> options.last() // Free slate
                1111 -> if (draw.hasFutureShop) options.first() else options.last()
                1112 -> options.last()
                2315 -> options.last() // Take the two imprints
                2316, 3316 -> options.first { it.conditionValue <= draw.funds + gold }
                else -> options.first()
            }
            for (branch in option.attempts(draw.revive)) {
                val collect = collection(branch, draw.ownsJun)
                val points = base + collect
                val net = gold - option.conditionValue + branch.goldDelta
                val mass = p * branch.probability
                val acquired = collection || collect > 0
                val next = branch.nextEventId
                if (next == null) emit(mass, UnknownEventReward(points, net, acquired,
                    branch.terminalWipe, branch.usedRevive, branch.elapsedSec, !draw.ownsJun && "1047" in branch.characterIds))
                else walk(next, mass, points, net, acquired)
            }
        }
        for (id in roots) walk(id, 1.0, 0, 0, false)
        return result
    }
}

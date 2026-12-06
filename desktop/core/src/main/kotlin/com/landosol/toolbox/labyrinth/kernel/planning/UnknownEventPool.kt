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

internal class UnknownEventPool(private val settings: ScoreSettings, exWinProb: Double, hasBattleGoldBonus: Boolean = false) {
    private val trees = listOf(false, true).associateWith { officialEventTree(1.0, exWinProb, it, hasBattleGoldBonus) }
    private val clearTrees = listOf(false, true).associateWith { officialEventTree(1.0, 1.0, it, hasBattleGoldBonus) }
    private val ceilingTrees = listOf(false, true).associateWith {
        officialEventTree(1.0, 1.0, it, hasBattleGoldBonus, battleRemainingSec = 90.0)
    }
    private data class Draw(val area: Int, val reduced: Boolean, val funds: Int, val hasFutureShop: Boolean,
        val ownsJun: Boolean, val revive: Boolean)
    private val cache = mutableMapOf<Draw, Map<UnknownEventReward, Double>>()
    private val clearCache = mutableMapOf<Draw, Map<UnknownEventReward, Double>>()
    private val ceilingCache = mutableMapOf<Draw, List<UnknownEventReward>>()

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

    /** Feasible Pareto hull across all legal player choices and branches (independent of pass probabilities). */
    fun ceilingOutcomes(area: Int, reduced: Boolean, wallet: Int, ownedRoles: Set<String> = emptySet()): List<UnknownEventReward> {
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
        val draw = Draw(area, reduced, funds, true, "1047" in ownedRoles, false)
        return ceilingCache.getOrPut(draw) { aggregateCeiling(roots, draw) }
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
        return raw.groupBy { it.collection to it.addsJun }.values.flatMap { group ->
            var bestBase = Long.MIN_VALUE
            group.sortedWith(compareByDescending<UnknownEventReward> { it.coins }.thenByDescending { it.base }).filter {
                if (it.base <= bestBase) false else { bestBase = it.base; true }
            }
        }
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

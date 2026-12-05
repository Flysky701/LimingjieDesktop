package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.LabyrinthCombatKind

/** Root cards seen on each floor. The 2xxx/3xxx cards are continuations of a single draw.
 * The catalogue supplies outcomes but no server draw weights, so each eligible root has one vote. */
private val eventRoots = mapOf(
    1 to listOf(1101, 1102, 1103, 1104, 1105),
    2 to listOf(1101, 1102, 1103, 1104, 1107, 1108, 1109),
    3 to listOf(1107, 1108, 1110, 1111, 1112, 1113),
    4 to listOf(1110, 1111, 1112, 1314, 1315, 1316, 1117),
    5 to listOf(1314, 1315, 1316, 1117),
)

internal data class UnknownEventReward(val base: Long, val coins: Int, val collection: Boolean)

internal class UnknownEventPool(private val settings: ScoreSettings, exWinProb: Double) {
    // Apply 40009 to receipts after selecting the branch. Stakes are always paid in full.
    private val tree = officialEventTree(1.0, exWinProb, false)
    private val cache = mutableMapOf<Triple<Int, Boolean, Int>, Map<UnknownEventReward, Double>>()
    private val ceilingCache = mutableMapOf<Triple<Int, Boolean, Int>, List<UnknownEventReward>>()

    fun walletDependent(area: Int, reduced: Boolean) = reduced && 1316 in eventRoots.getValue(area)

    fun outcomes(area: Int, reduced: Boolean, wallet: Int): Map<UnknownEventReward, Double> {
        // A reduced 2000 prize leaves a 600 shortfall for round two. Winning that
        // round leaves a total net 2200, requiring 1800 starting coins for round three.
        val funds = when {
            !walletDependent(area, reduced) || wallet < 600 -> 0
            wallet < 1800 -> 600
            else -> 1800
        }
        return cache.getOrPut(Triple(area, reduced, funds)) { aggregate(area, reduced, funds) }
    }

    /** Feasible Pareto hull across all legal player choices and branches (independent of pass probabilities). */
    fun ceilingOutcomes(area: Int, reduced: Boolean, wallet: Int): List<UnknownEventReward> {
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
        return ceilingCache.getOrPut(Triple(area, reduced, funds)) { aggregateCeiling(roots, reduced, funds) }
    }

    private fun aggregateCeiling(roots: List<Int>, reduced: Boolean, funds: Int): List<UnknownEventReward> {
        val raw = mutableSetOf<UnknownEventReward>()
        fun coins(receipt: Int) = if (reduced) receipt * 7 / 10 else receipt
        fun walk(id: Int, base: Long, gold: Int, collection: Boolean) {
            for (option in tree.getValue(id)) {
                if (option.conditionValue > funds + gold) continue
                for (branch in option.branches) {
                    val collect = branch.newUnits.toLong() * settings.unitPts + branch.newRelics.toLong() * settings.relicPts
                    val battlePts = when (branch.battleKindWon) {
                        LabyrinthCombatKind.NORMAL -> settings.normalPts
                        LabyrinthCombatKind.EX -> settings.exPts
                        LabyrinthCombatKind.BOSS -> settings.bossPts
                        null -> 0
                    }
                    val points = base + collect + battlePts
                    val net = gold - option.conditionValue + coins(branch.goldDelta)
                    val acquired = collection || collect > 0
                    val next = branch.nextEventId
                    if (next == null) raw += UnknownEventReward(points, net, acquired)
                    else walk(next, points, net, acquired)
                }
            }
        }
        for (id in roots) walk(id, 0L, 0, false)
        return raw.groupBy { it.collection }.values.flatMap { group ->
            var bestBase = Long.MIN_VALUE
            group.sortedWith(compareByDescending<UnknownEventReward> { it.coins }.thenByDescending { it.base }).filter {
                if (it.base <= bestBase) false else { bestBase = it.base; true }
            }
        }
    }

    private fun aggregate(area: Int, reduced: Boolean, funds: Int): Map<UnknownEventReward, Double> {
        val roots = eventRoots.getValue(area)
        val result = mutableMapOf<UnknownEventReward, Double>()
        fun coins(receipt: Int) = if (reduced) receipt * 7 / 10 else receipt
        fun emit(p: Double, base: Long = 0, gold: Int = 0, collection: Boolean = false) {
            val reward = UnknownEventReward(base, gold, collection)
            result[reward] = result.getOrDefault(reward, 0.0) + p / roots.size
        }
        fun draw(id: Int, p: Double, base: Long, gold: Int, collection: Boolean) {
            val options = tree.getValue(id)
            val option = when (id) {
                1105, 1109, 1113, 1117 -> options.last() // Arena EX
                1107 -> options.last() // Free slate
                2315 -> options.last() // Take the two imprints
                2316, 3316 -> options.first { it.conditionValue <= funds + gold }
                else -> options.first()
            }
            for (branch in option.branches) {
                val collect = branch.newUnits.toLong() * settings.unitPts + branch.newRelics.toLong() * settings.relicPts
                val points = base + collect + if (branch.battleKindWon == LabyrinthCombatKind.EX) settings.exPts else 0
                val net = gold - option.conditionValue + coins(branch.goldDelta)
                val mass = p * branch.probability
                val acquired = collection || collect > 0
                val next = branch.nextEventId
                if (next == null) emit(mass, points, net, acquired) else draw(next, mass, points, net, acquired)
            }
        }
        for (id in roots) when (id) {
            1108 -> {
                emit(.5, settings.relicPts.toLong(), collection = true)
                emit(.5, 2L * settings.unitPts, collection = true)
            }
            1110 -> {
                emit(1.0 / 3, gold = coins(3000))
                emit(2.0 / 3, gold = coins(1000))
            }
            1111 -> emit(1.0, gold = coins(2000))
            1112 -> for (count in 3..5) emit(1.0 / 3, count.toLong() * settings.unitPts, collection = true)
            else -> draw(id, 1.0, 0, 0, false)
        }
        return result
    }
}

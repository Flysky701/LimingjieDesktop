package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.LabyrinthCombatKind
import com.landosol.toolbox.labyrinth.LabyrinthOpeningRelicCatalog

/** Null node effects mean the server did not supply the enhancement list. */
class EnhancementEffects(enhanceNodeIds: Set<Int>?, relicIds: Collection<Int> = emptySet()) {
    val hasOpeningGoldBonus = enhanceNodeIds?.contains(11)
    val shopDiscountPct = enhanceNodeIds?.let { if (21 in it) 25 else 0 }
    val hasExtraGuildRelic = enhanceNodeIds?.contains(LabyrinthOpeningRelicCatalog.ADDITIONAL_RELIC_NODE_ID)
    val hasBattleGoldBonus = enhanceNodeIds?.contains(41)
    val hasRelic40009 = 40009 in relicIds

    /** Includes confirmed bonuses only. Opening grants are exempt from acquisition modifiers. */
    val openingGoldBonus = (if (hasOpeningGoldBonus == true) 1000 else 0) + (if (hasRelic40009) 3000 else 0)
}

/** An observed or legacy estimated total is already inclusive of all opening grants. */
data class OpeningEconomy(val relicIds: Set<Int>, val effects: EnhancementEffects, val gold: Int) {
    companion object {
        fun from(guildId: Int, enhanceNodeIds: Set<Int>?, preEnhancementBase: Int = 1000,
                 openingTotal: Int? = null): OpeningEconomy {
            val relics = LabyrinthOpeningRelicCatalog.relicIds(guildId, enhanceNodeIds)
            val effects = EnhancementEffects(enhanceNodeIds, relics)
            return OpeningEconomy(relics, effects, openingTotal ?: (preEnhancementBase + effects.openingGoldBonus))
        }

        fun mask(nodes: Set<Int>): Int = listOf(11, 21, 31, 41).foldIndexed(0) { index, mask, id ->
            if (id in nodes) mask or (1 shl index) else mask
        }

        fun alternatives(known: Set<Int>?): List<Set<Int>> = known?.let(::listOf) ?: (0..15).map { mask ->
            listOf(11, 21, 31, 41).filterIndexed { index, _ -> mask and (1 shl index) != 0 }.toSet()
        }
    }
}

enum class BattleEncounterOrigin { MAP, EVENT }

object BattleIncomeRules {
    /** Event prizes are additional receipts already adjusted for relic 40009 by the caller. */
    fun goldOnWin(
        kind: LabyrinthCombatKind,
        winningTeamIndex: Int?,
        gameRemainingSec: Double?,
        isFinalBoss: Boolean,
        effects: EnhancementEffects,
        origin: BattleEncounterOrigin = BattleEncounterOrigin.MAP,
        eventAward: Int? = null,
    ): Int? {
        if (kind == LabyrinthCombatKind.BOSS && isFinalBoss) return 0
        val seconds = gameRemainingSec ?: return null
        require(seconds.isFinite() && seconds >= 0.0)
        val fixed = when (kind) {
            LabyrinthCombatKind.NORMAL -> 0
            LabyrinthCombatKind.EX -> 300
            LabyrinthCombatKind.BOSS -> when (winningTeamIndex) {
                1 -> 2300
                2 -> 1400
                3 -> 0
                else -> return null
            }
        }
        // Whole coins, then the battle bonus, then the acquisition reduction.
        val base = fixed + (10 * seconds).toLong()
        val battleGold = if (effects.hasBattleGoldBonus == true) base * 3 / 2 else base
        val timedGold = if (effects.hasRelic40009) battleGold * 7 / 10 else battleGold
        return Math.toIntExact(timedGold + if (origin == BattleEncounterOrigin.EVENT) eventAward ?: 0 else 0)
    }
}

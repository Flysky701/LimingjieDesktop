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
    internal const val DEFAULT_WIN_REMAINING_SEC = 54.0
    internal const val DEFAULT_PRACTICAL_CEILING_REMAINING_SEC = 75.0
    internal const val DEFAULT_REM_RATIO_STD = 0.12
    internal const val CONTINUATION_WIN_REMAINING_SEC = 45.0
    internal const val CONSERVATIVE_WIN_REMAINING_SEC = 30.0

    internal data class BattleClearPrior(
        val weight: Double,
        val winningTeamIndex: Int,
        val gameRemainingSec: Double,
    )

    /** Realistic conditional team-count prior for non-final Boss clears without a battle estimator. */
    internal val NON_FINAL_BOSS_TEAM_PRIORS: List<BattleClearPrior> = listOf(
        BattleClearPrior(0.65, 1, DEFAULT_WIN_REMAINING_SEC),
        BattleClearPrior(0.25, 2, CONTINUATION_WIN_REMAINING_SEC),
        BattleClearPrior(0.10, 3, CONTINUATION_WIN_REMAINING_SEC),
    )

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

    internal fun conservativeGoldOnWin(
        kind: LabyrinthCombatKind,
        isFinalBoss: Boolean,
        effects: EnhancementEffects,
        origin: BattleEncounterOrigin = BattleEncounterOrigin.MAP,
        eventAward: Int? = null,
    ): Int {
        if (kind == LabyrinthCombatKind.BOSS && isFinalBoss) return 0
        val team = if (kind == LabyrinthCombatKind.BOSS) 3 else 1
        return requireNotNull(goldOnWin(kind, team, CONSERVATIVE_WIN_REMAINING_SEC, isFinalBoss, effects, origin, eventAward))
    }

    internal fun fallbackClearPriors(
        kind: LabyrinthCombatKind,
        isFinalBoss: Boolean,
        estimate: PassEstimate? = null,
    ): List<BattleClearPrior> {
        if (kind != LabyrinthCombatKind.BOSS || isFinalBoss) {
            val sec = estimate?.predictedWinRemRatio?.let { remainingGameSeconds(it) } ?: DEFAULT_WIN_REMAINING_SEC
            return listOf(BattleClearPrior(1.0, 1, sec))
        }
        if (estimate != null) {
            val team1Sec = estimate.predictedWinRemRatio?.let { remainingGameSeconds(it) } ?: DEFAULT_WIN_REMAINING_SEC
            if (estimate.teamWinProbs.isNotEmpty()) {
                var miss = 1.0
                val raw = mutableListOf<Pair<Int, Double>>()
                for ((idx, pTeam) in estimate.teamWinProbs.take(3).withIndex()) {
                    val p = pTeam.coerceIn(0.0, 1.0)
                    val mass = miss * p
                    if (mass > 0.0) raw += (idx + 1) to mass
                    miss *= (1.0 - p)
                }
                val total = raw.sumOf { it.second }
                if (total > 0.0) {
                    return raw.map { (team, mass) ->
                        BattleClearPrior(mass / total, team, if (team == 1) team1Sec else CONTINUATION_WIN_REMAINING_SEC)
                    }
                }
            }
            val expTeams = estimate.expectedTeams.takeIf { it.isFinite() }?.coerceIn(1.0, 3.0)
            if (expTeams != null) {
                return when {
                    expTeams <= 1.0 + 1e-9 -> listOf(BattleClearPrior(1.0, 1, team1Sec))
                    expTeams <= 2.0 + 1e-9 -> listOfNotNull(
                        BattleClearPrior(2.0 - expTeams, 1, team1Sec).takeIf { it.weight > 1e-9 },
                        BattleClearPrior(expTeams - 1.0, 2, CONTINUATION_WIN_REMAINING_SEC).takeIf { it.weight > 1e-9 },
                    )
                    else -> listOfNotNull(
                        BattleClearPrior(3.0 - expTeams, 2, CONTINUATION_WIN_REMAINING_SEC).takeIf { it.weight > 1e-9 },
                        BattleClearPrior(expTeams - 2.0, 3, CONTINUATION_WIN_REMAINING_SEC).takeIf { it.weight > 1e-9 },
                    )
                }
            }
        }
        return NON_FINAL_BOSS_TEAM_PRIORS
    }

    internal fun fallbackBattleOutcomes(
        kind: LabyrinthCombatKind,
        isFinalBoss: Boolean,
        effects: EnhancementEffects,
        pPass: Double,
        timing: BattleTimingModel,
        estimate: PassEstimate? = null,
    ): List<BattleOutcome> {
        val p = pPass.coerceIn(0.0, 1.0)
        val priors = fallbackClearPriors(kind, isFinalBoss, estimate)
        val priorPlayPerFailedTeam = timing.playSeconds(BattleOutcomeResult.TIMEOUT, 90.0)
        val wins = priors.map { prior ->
            val coins = goldOnWin(kind, prior.winningTeamIndex, prior.gameRemainingSec, isFinalBoss, effects) ?: 0
            val elapsed = timing.realElapsedSec(
                BattleOutcomeResult.WIN,
                prior.winningTeamIndex,
                90.0,
                prior.gameRemainingSec,
                priorTeamsPlaySec = (prior.winningTeamIndex - 1) * priorPlayPerFailedTeam,
            )
            BattleOutcome(
                probability = p * prior.weight,
                result = BattleOutcomeResult.WIN,
                teamsActuallyUsed = prior.winningTeamIndex,
                winningTeamIndex = prior.winningTeamIndex,
                winRemRatio = prior.gameRemainingSec / 90.0,
                gameRemainingSec = prior.gameRemainingSec,
                goldEstimate = coins,
                realElapsedSec = elapsed,
            )
        }
        val failTeams = if (kind == LabyrinthCombatKind.BOSS && !isFinalBoss) 3 else 1
        val wipe = BattleOutcome(
            probability = (1.0 - p).coerceAtLeast(0.0),
            result = BattleOutcomeResult.WIPE,
            teamsActuallyUsed = failTeams,
            winningTeamIndex = null,
            winRemRatio = null,
            gameRemainingSec = null,
            goldEstimate = 0,
            realElapsedSec = timing.realElapsedSec(
                BattleOutcomeResult.WIPE,
                failTeams,
                90.0,
                priorTeamsPlaySec = (failTeams - 1) * priorPlayPerFailedTeam,
            ),
        )
        return wins + wipe
    }

    /**
     * Inverts [goldOnWin] for a single map NORMAL or EX battle bracketed by two confirmed wallet
     * balance anchors. Returns null when the delta cannot correspond to a valid `0..90s` clear.
     */
    fun inferRemainingSecondsFromGold(
        kind: LabyrinthCombatKind,
        observedDelta: Int,
        effects: EnhancementEffects,
    ): Double? {
        if (kind != LabyrinthCombatKind.NORMAL && kind != LabyrinthCombatKind.EX) return null
        if (observedDelta < 0) return null
        val fixed = if (kind == LabyrinthCombatKind.EX) 300.0 else 0.0
        val before40009 = if (effects.hasRelic40009) observedDelta * 10.0 / 7.0 else observedDelta.toDouble()
        val before41 = if (effects.hasBattleGoldBonus == true) before40009 * 2.0 / 3.0 else before40009
        val sec = (before41 - fixed) / 10.0
        if (!sec.isFinite() || sec < -0.5 || sec > 91.0) return null
        return sec.coerceIn(0.0, 90.0)
    }

    /**
     * Practical battle coin upper bound at [ceilingQuantile] (`1.0` = strict 90s/team-1 ceiling;
     * `< 1.0`, e.g. `0.90`, uses NN `mean + z * std` when available, otherwise [fallbackRemainingSec],
     * and picks the optimistic team count whose cumulative win probability reaches `1 - quantile`).
     */
    internal fun ceilingGoldOnWin(
        kind: LabyrinthCombatKind,
        isFinalBoss: Boolean,
        effects: EnhancementEffects,
        ceilingQuantile: Double,
        fallbackRemainingSec: Double,
        estimate: PassEstimate? = null,
    ): Int {
        if (kind == LabyrinthCombatKind.BOSS && isFinalBoss) return 0
        if (ceilingQuantile >= 1.0) {
            return goldOnWin(kind, 1, 90.0, false, effects) ?: 0
        }
        val z = standardNormalQuantile(ceilingQuantile)
        val remSec = if (estimate?.predictedWinRemRatio != null) {
            val mean = estimate.predictedWinRemRatio.coerceIn(0.0, 1.0)
            val std = (estimate.predictedWinRemRatioStd ?: DEFAULT_REM_RATIO_STD).coerceIn(0.0, 0.5)
            ((mean + z * std).coerceIn(0.0, 1.0) * 90.0)
        } else {
            fallbackRemainingSec.coerceIn(0.0, 90.0)
        }
        val team = if (kind == LabyrinthCombatKind.BOSS) {
            optimisticBossTeamIndex(estimate, ceilingQuantile)
        } else 1
        return goldOnWin(kind, team, remSec, false, effects) ?: 0
    }

    private fun optimisticBossTeamIndex(estimate: PassEstimate?, ceilingQuantile: Double): Int {
        if (estimate == null) return 1
        val tailThreshold = (1.0 - ceilingQuantile).coerceIn(0.0, 1.0)
        if (estimate.teamWinProbs.isNotEmpty()) {
            var miss = 1.0
            var cumulative = 0.0
            for ((idx, pRaw) in estimate.teamWinProbs.take(3).withIndex()) {
                val p = pRaw.coerceIn(0.0, 1.0)
                cumulative += miss * p
                miss *= (1.0 - p)
                if (cumulative >= tailThreshold) return idx + 1
            }
            return estimate.teamWinProbs.size.coerceIn(1, 3)
        }
        return if (estimate.firstTeamKillProb >= tailThreshold) 1 else 2
    }

    /** Rational approximation for standard normal upper quantile `z(q)` for `q in (0.5, 1.0)`. */
    internal fun standardNormalQuantile(q: Double): Double = when {
        q <= 0.5 -> 0.0
        q >= 0.999 -> 3.09023
        q >= 0.99 -> 2.32635
        q >= 0.975 -> 1.95996
        q >= 0.95 -> 1.64485
        q >= 0.90 -> 1.28155
        q >= 0.85 -> 1.03643
        q >= 0.80 -> 0.84162
        q >= 0.75 -> 0.67449
        else -> (q - 0.5) * 2.5
    }
}

/**
 * Tracks empirical battle remaining seconds inferred from consecutive map α-coin HUD readings.
 * Anchored with [priorWeight] pseudo-observations at [priorSeconds] (default 75s) so early runs
 * stay smooth while converging to the empirical quantile as real clears accumulate.
 */
class EmpiricalBattleRemainingCalibrator(
    private val priorSeconds: Double = BattleIncomeRules.DEFAULT_PRACTICAL_CEILING_REMAINING_SEC,
    private val priorWeight: Int = 3,
    private val maxSamples: Int = 60,
) {
    private val samples = ArrayDeque<Double>()

    @Synchronized
    fun record(remainingSec: Double) {
        if (!remainingSec.isFinite() || remainingSec !in 0.0..90.0) return
        if (samples.size >= maxSamples) samples.removeFirst()
        samples.addLast(remainingSec)
    }

    @Synchronized
    fun sampleCount(): Int = samples.size

    @Synchronized
    fun calibratedSeconds(quantile: Double = 0.90): Double {
        if (samples.isEmpty()) return priorSeconds
        val combined = ArrayList<Double>(priorWeight + samples.size)
        repeat(priorWeight) { combined += priorSeconds }
        combined.addAll(samples)
        combined.sort()
        val q = quantile.coerceIn(0.5, 1.0)
        val index = kotlin.math.ceil(q * combined.size).toInt().coerceIn(1, combined.size) - 1
        return combined[index].coerceIn(25.0, 90.0)
    }

    @Synchronized
    fun clear() {
        samples.clear()
    }
}

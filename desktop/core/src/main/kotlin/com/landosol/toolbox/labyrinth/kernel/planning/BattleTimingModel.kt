package com.landosol.toolbox.labyrinth.kernel.planning

fun remainingGameSeconds(winRemRatio: Double, limitSeconds: Double = 90.0): Double {
    require(winRemRatio.isFinite() && limitSeconds.isFinite() && limitSeconds > 0.0)
    return winRemRatio.coerceIn(0.0, 1.0) * limitSeconds
}

/** Adjustable wall-clock priors in seconds. A continuation incurs another formation and load. */
data class BattleTimingModel(
    val formationSec: Double = 4.0,
    val loadSec: Double = 3.0,
    val gameSecondsPerRealSecond: Double = 3.0,
    val switchSec: Double = 2.0,
    val retrySec: Double = 3.0,
    val exitSec: Double = 2.0,
    val wipePlayFraction: Double = 0.5,
) {
    init {
        require(listOf(formationSec, loadSec, switchSec, retrySec, exitSec).all { it.isFinite() && it >= 0.0 })
        require(gameSecondsPerRealSecond.isFinite() && gameSecondsPerRealSecond > 0 && wipePlayFraction in 0.0..1.0)
    }

    fun playSeconds(result: BattleOutcomeResult, limitSeconds: Double, gameRemainingSec: Double? = null): Double {
        val played = when (result) {
            BattleOutcomeResult.WIN -> limitSeconds - requireNotNull(gameRemainingSec)
            BattleOutcomeResult.TIMEOUT -> limitSeconds
            BattleOutcomeResult.WIPE -> limitSeconds * wipePlayFraction
        }
        return played / gameSecondsPerRealSecond
    }

    fun realElapsedSec(
        result: BattleOutcomeResult, teamsActuallyUsed: Int, limitSeconds: Double,
        gameRemainingSec: Double? = null, priorTeamsPlaySec: Double,
    ): Double = teamsActuallyUsed * (formationSec + loadSec) + (teamsActuallyUsed - 1) * switchSec +
        priorTeamsPlaySec + playSeconds(result, limitSeconds, gameRemainingSec) + exitSec
}

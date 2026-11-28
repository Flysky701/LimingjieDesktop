package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.labyrinth.kernel.KernelRuntime
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleQuestCatalogMeta
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueContext
import com.landosol.toolbox.labyrinth.kernel.strategy.ObservedBattleResult
import com.landosol.toolbox.labyrinth.kernel.strategy.ShadowBattleSample
import com.landosol.toolbox.labyrinth.kernel.strategy.recordBattleSample
import com.landosol.toolbox.labyrinth.kernel.strategy.shadowBattleSample
import java.security.MessageDigest
import java.util.UUID

/**
 * Captures an anonymized [ShadowBattleSample] on `START_BATTLE` and emits it once on battle completion
 * (`BATTLE_RESULT` win = 0, `BATTLE_FAILED` wipe = 1, battle wait timeout = 2).
 */
class LabyrinthShadowBattleRecorder {
    private data class PendingBattleAttempt(
        val context: BattleValueContext,
        val teamUnitIds: List<Int>,
        val sampleId: UUID,
        val roundId: UUID,
        val canonicalWaveSig: String,
        val bucket: String,
        val dbVersion: String,
        val labyrinthGuildId: Int,
        val startedAtMillis: Long,
        val limitSeconds: Int,
        val teamIndex: Int,
        val plannedTeams: Int,
        val isContinuation: Boolean,
        val submittedTeams: List<List<Int>>,
        val replayRunKey: String?,
        var reviveTriggered: Boolean = false,
    )

    private var pendingAttempt: PendingBattleAttempt? = null
    private var activeRoundId: UUID? = null

    @Synchronized
    fun hasPendingAttempt(): Boolean = pendingAttempt != null

    @Synchronized
    fun markReviveTriggered() {
        pendingAttempt?.reviveTriggered = true
    }

    @Synchronized
    fun cancelPendingAttempt() {
        pendingAttempt = null
    }

    @Synchronized
    fun reset() {
        pendingAttempt = null
        activeRoundId = null
    }

    @Synchronized
    fun onNodeTransition() {
        pendingAttempt = null
        activeRoundId = null
    }

    @Synchronized
    fun beginAttempt(
        context: BattleValueContext,
        teamUnitIds: List<Int>,
        kind: LabyrinthCombatKind,
        exEncounterId: String?,
        labyrinthGuildId: Int,
        startedAtMillis: Long,
        limitSeconds: Int = DEFAULT_BATTLE_LIMIT_SECONDS,
        catalogMeta: BattleQuestCatalogMeta? = null,
        teamIndex: Int = 1,
        plannedTeams: Int = 1,
        isContinuation: Boolean = false,
        submittedTeams: List<List<Int>> = listOf(teamUnitIds),
        replayRunKey: String? = null,
    ): Boolean {
        val ownedIds = context.ownedUnits.mapTo(hashSetOf()) { it.unitId }
        val validTeams = submittedTeams.isNotEmpty() && submittedTeams.last() == teamUnitIds && submittedTeams.all {
            it.size in 1..5 && it.distinct().size == it.size && ownedIds.containsAll(it)
        }
        if (!validTeams || teamIndex !in 1..plannedTeams || limitSeconds <= 0) {
            pendingAttempt = null
            return false
        }
        val roundId = activeRoundId ?: UUID.randomUUID().also { activeRoundId = it }
        val resolvedWaveSig = catalogMeta?.canonicalWaveSig?.takeIf { WAVE_SIG_REGEX.matches(it) }
            ?: canonicalWaveSignature(context, kind, exEncounterId)
        val resolvedBucket = catalogMeta?.bucket?.takeIf { BUCKET_REGEX.matches(it) }
            ?: shadowBattleBucket(kind, context.area, context.difficulty, exEncounterId)
        val resolvedDbVersion = catalogMeta?.dbVersion?.takeIf { it.isNotEmpty() && DB_VERSION_REGEX.matches(it) }.orEmpty()
        pendingAttempt = PendingBattleAttempt(
            context = context,
            teamUnitIds = teamUnitIds.toList(),
            sampleId = UUID.randomUUID(),
            roundId = roundId,
            canonicalWaveSig = resolvedWaveSig,
            bucket = resolvedBucket,
            dbVersion = resolvedDbVersion,
            labyrinthGuildId = labyrinthGuildId,
            startedAtMillis = startedAtMillis,
            limitSeconds = limitSeconds,
            teamIndex = teamIndex,
            plannedTeams = plannedTeams,
            isContinuation = isContinuation,
            submittedTeams = submittedTeams.map { it.toList() },
            replayRunKey = replayRunKey,
        )
        return true
    }

    @Synchronized
    fun completeAttempt(
        resultCode: Int,
        observedAtMillis: Long,
        runtime: KernelRuntime,
        gameRemainingSec: Double? = null,
    ): ShadowBattleSample? {
        val pending = pendingAttempt ?: return null
        pendingAttempt = null
        if (resultCode !in 0..2) return null
        val realElapsedSec = (observedAtMillis - pending.startedAtMillis).coerceAtLeast(0L) / 1000.0
        val remaining = gameRemainingSec?.takeIf { it in 0.0..pending.limitSeconds.toDouble() }
        val timeSource = if (remaining == null) "wall_clock" else "game_timer"
        val observed = ObservedBattleResult(
            result = resultCode,
            battleFrames = remaining?.let { ((pending.limitSeconds - it) * 60).toInt() } ?: 0,
            limitSeconds = pending.limitSeconds,
            damageRatio = if (resultCode == 0) 1.0 else 0.0,
            totalDamage = 0L,
            hasExactFrames = remaining != null,
        )
        val sample = shadowBattleSample(
            context = pending.context,
            team = pending.teamUnitIds,
            observed = observed,
            sampleId = pending.sampleId,
            roundId = pending.roundId,
            canonicalWaveSig = pending.canonicalWaveSig,
            bucket = pending.bucket,
            labyrinthGuildId = pending.labyrinthGuildId,
            dbVersion = pending.dbVersion,
        ).copy(
            timeSource = timeSource, realElapsedSec = realElapsedSec, gameRemainingSec = remaining,
            teamIndex = pending.teamIndex, plannedTeams = pending.plannedTeams, isContinuation = pending.isContinuation,
            submittedTeams = pending.submittedTeams, damageObserved = false, reviveTriggered = pending.reviveTriggered,
        )
        runtime.recordBattleSample(
            sample = sample,
            damageObserved = false,
            timeSource = timeSource,
            replayRunKey = pending.replayRunKey,
            reviveTriggered = pending.reviveTriggered,
        )
        return sample
    }

    companion object {
        const val DEFAULT_BATTLE_LIMIT_SECONDS = 90
        private val WAVE_SIG_REGEX = Regex("[a-f0-9]{64}")
        private val BUCKET_REGEX = Regex("normal|special_dual_ex|robot_ex|other_ex|boss_other|boss_[0-9]+f_d5")
        private val DB_VERSION_REGEX = Regex("[0-9]+([._-][0-9]+)*")

        internal fun shadowBattleBucket(
            kind: LabyrinthCombatKind,
            area: Int,
            difficulty: Int,
            exEncounterId: String?,
        ): String = when (kind) {
            LabyrinthCombatKind.NORMAL -> "normal"
            LabyrinthCombatKind.BOSS -> if (difficulty == 5 && area > 0) "boss_${area}f_d5" else "boss_other"
            LabyrinthCombatKind.EX -> when {
                exEncounterId == null -> "other_ex"
                "robot" in exEncounterId || "lima" in exEncounterId -> "robot_ex"
                "dual" in exEncounterId || "twin" in exEncounterId || "double" in exEncounterId -> "special_dual_ex"
                else -> "other_ex"
            }
        }

        internal fun canonicalWaveSignature(
            context: BattleValueContext,
            kind: LabyrinthCombatKind,
            exEncounterId: String?,
        ): String {
            val raw = "quest:${context.questId}|area:${context.area}|diff:${context.difficulty}|kind:${kind.name}|ex:${exEncounterId.orEmpty()}"
            return MessageDigest.getInstance("SHA-256")
                .digest(raw.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
    }
}

internal fun labyrinthShouldRecordShadowBattleAttempt(kind: LabyrinthCombatKind?, team: List<Int>): Boolean =
    kind != null && team.isNotEmpty()

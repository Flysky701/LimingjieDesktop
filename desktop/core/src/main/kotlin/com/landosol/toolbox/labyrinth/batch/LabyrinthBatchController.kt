package com.landosol.toolbox.labyrinth.batch

import com.landosol.toolbox.core.logging.AppLogger
import kotlinx.serialization.Serializable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Outcome of the client-session invalidation step. */
sealed interface LabyrinthBatchInvalidationResult {
    /** [action] names the invalidation trigger used, for the checkpoint and the debug bundle. */
    data class Success(val action: String) : LabyrinthBatchInvalidationResult
    data class Failure(val message: String) : LabyrinthBatchInvalidationResult
}

/** Outcome of the network reroll requested by the batch. */
sealed interface LabyrinthBatchRerollResult {
    data class Success(val enterId: Long) : LabyrinthBatchRerollResult
    data class Failure(val message: String) : LabyrinthBatchRerollResult
}

/** Fresh server-side validation of a one-shot opening selected by the UI. */
sealed interface LabyrinthBatchReusableOpeningCheck {
    data object Valid : LabyrinthBatchReusableOpeningCheck

    /** The opening was consumed or replaced; the batch may safely fall back to its normal reroll. */
    data class Stale(val message: String) : LabyrinthBatchReusableOpeningCheck

    /** The server could not be queried, so changing or entering anything would be unsafe. */
    data class Failure(val message: String) : LabyrinthBatchReusableOpeningCheck
}

/** Result of attempting to protocol-verify and resume a paused mid-run checkpoint. */
sealed interface LabyrinthBatchResumeRunResult {
    data object Resumed : LabyrinthBatchResumeRunResult
    data class Stale(val reason: String) : LabyrinthBatchResumeRunResult
    data class Failed(val reason: String) : LabyrinthBatchResumeRunResult
}

/**
 * Ports the batch controller depends on. Each is a thin, suspendable boundary over an existing
 * component so the sequencing can be tested without capture, recognition or the network.
 */
interface LabyrinthBatchPorts {
    /** Runs the network reroll for [guildId] / [difficulty] and returns the new enterId. */
    suspend fun reroll(accountId: Long, guildId: Int, difficulty: Int): LabyrinthBatchRerollResult

    /** Re-reads the server immediately before a previously read opening is consumed. */
    suspend fun verifyReusableOpening(
        accountId: Long,
        opening: LabyrinthBatchReusableOpening,
    ): LabyrinthBatchReusableOpeningCheck

    /**
     * Re-reads the server via protocol (top + resume) before resuming an interrupted mid-run
     * checkpoint, verifying that the server still holds the exact same active run.
     */
    suspend fun verifyResumableRun(
        accountId: Long,
        opening: LabyrinthBatchReusableOpening,
    ): LabyrinthBatchReusableOpeningCheck = verifyReusableOpening(accountId, opening)

    /**
     * Makes the client drop its stale local labyrinth state and navigate back to the labyrinth
     * home ready for a fresh entry. [accountId] is the batch's account, so state the reroll left
     * behind for another account is never acted on.
     */
    suspend fun invalidateClientSessionAndReturn(accountId: Long): LabyrinthBatchInvalidationResult

    /** Starts one labyrinth run. Returns a stable run id, or null if the run could not start. */
    suspend fun startRun(accountId: Long, guildId: Int, runId: String): Boolean

    /** Stops a run that the batch is abandoning (pause/stop). Capture must be left alive. */
    suspend fun stopRun(reason: String)

    suspend fun saveCheckpoint(checkpoint: LabyrinthBatchCheckpoint)
}

/** Explicit reasons the batch cannot continue; surfaced verbatim to the user. */
@Serializable
enum class LabyrinthBatchHaltReason {
    CAPTURE_LOST,
    ACCESSIBILITY_LOST,
    REROLL_FAILED,
    REUSABLE_OPENING_VALIDATION_FAILED,
    CLIENT_INVALIDATION_FAILED,
    RUN_START_FAILED,
    FATAL_RUN,
    USER_STOPPED,
}

/**
 * Sequences many labyrinth runs. Owns nothing but the checkpoint.
 *
 * The controller never touches capture, never taps, and never guesses a run outcome. It reacts
 * to two inputs only: the operator (start/pause/stop) and [LabyrinthRunTerminalEvent] delivered
 * by the single-run FSM. Everything else is delegated through [LabyrinthBatchPorts].
 *
 * Every irreversible step persists the checkpoint before and after so a process restart can
 * report precisely where it stopped.
 */
class LabyrinthBatchController(
    private val ports: LabyrinthBatchPorts,
    private val clock: () -> Long = System::currentTimeMillis,
    private val runIdFactory: (LabyrinthBatchCheckpoint) -> String = { checkpoint ->
        "${checkpoint.batchId}-run${(checkpoint.runsStarted + 1).toString().padStart(3, '0')}"
    },
) {
    private val mutex = Mutex()
    private class RerollStoppedByBatch : CancellationException()
    @Volatile
    private var activeRerollJob: Job? = null
    private val _state = MutableStateFlow<LabyrinthBatchCheckpoint?>(null)
    val state: StateFlow<LabyrinthBatchCheckpoint?> = _state.asStateFlow()

    private val _haltReason = MutableStateFlow<LabyrinthBatchHaltReason?>(null)
    val haltReason: StateFlow<LabyrinthBatchHaltReason?> = _haltReason.asStateFlow()

    /** Restore only the selected account's interrupted run. This never logs in, taps, or starts a cycle. */
    suspend fun interruptedRunForStart(
        accountId: Long,
        store: LabyrinthBatchCheckpointStore,
    ): LabyrinthBatchCheckpoint? = mutex.withLock {
        val live = _state.value
        check(live?.stage !in ACTIVE_STAGES) { "批量任务仍在执行" }
        if (live?.accountId == accountId) return@withLock live.takeIf { it.awaitingRunRecovery }
        val checkpoint = store.load(accountId) ?: return@withLock null
        check(checkpoint.accountId == accountId) { "暂停对局的账号不一致，已取消启动" }
        val paused = checkpoint.interruptedRun() ?: return@withLock null
        _haltReason.value = LabyrinthBatchHaltReason.FATAL_RUN
        _state.value = paused
        paused
    }

    private fun LabyrinthBatchCheckpoint.interruptedRun(): LabyrinthBatchCheckpoint? = when {
        awaitingRunRecovery -> this
        stage == LabyrinthBatchStage.RUNNING_LABYRINTH ||
            (currentRunOutcome == LabyrinthRunOutcome.ABORTED_UNKNOWN &&
                (stage == LabyrinthBatchStage.RECORDING_RESULT || stage == LabyrinthBatchStage.INVALIDATING_OLD_CLIENT_SESSION)) ->
            copy(stage = LabyrinthBatchStage.PAUSED, currentRunOutcome = LabyrinthRunOutcome.ABORTED_UNKNOWN,
                message = "上次对局中断，等待核对服务器进度")
        else -> null
    }

    /**
     * Starts a fresh batch. By default the first cycle rerolls immediately. When the caller has
     * just read and confirmed [reusableOpening], the matching first goal may start from that
     * opening without another reroll. It is still revalidated and the client is synchronized
     * before the route executor starts.
     */
    suspend fun start(
        batchId: String,
        accountId: Long,
        goals: List<LabyrinthBatchGoal>,
        difficulty: Int,
        reusableOpening: LabyrinthBatchReusableOpening? = null,
        restartKey: String? = null,
    ): Boolean = mutex.withLock {
        if (_state.value?.stage in ACTIVE_STAGES) return false
        val pending = _state.value?.takeIf { it.accountId == accountId && it.awaitingRunRecovery }
        if (pending?.recoveryKey != restartKey) return false
        _haltReason.value = null
        val initial = LabyrinthBatchCheckpoint(
            batchId = batchId,
            accountId = accountId,
            goals = goals,
            currentDifficulty = difficulty,
            updatedAt = clock(),
        ).advanceGoal(clock())
        persist(initial)
        if (initial.stage == LabyrinthBatchStage.COMPLETED) return true
        val opening = reusableOpening?.takeIf { candidate ->
            restartKey == null && initial.activeGoal?.let { candidate.matches(it, difficulty) } == true
        }
        if (opening == null) {
            runCycle(initial)
        } else {
            when (val checked = ports.verifyReusableOpening(accountId, opening)) {
                LabyrinthBatchReusableOpeningCheck.Valid -> startVerifiedOpening(initial, opening)
                is LabyrinthBatchReusableOpeningCheck.Stale -> runCycle(
                    initial.copy(
                        message = "已读取开局不可再复用（${checked.message}），转入正常刷开局",
                        updatedAt = clock(),
                    ),
                )
                is LabyrinthBatchReusableOpeningCheck.Failure -> halt(
                    initial,
                    LabyrinthBatchHaltReason.REUSABLE_OPENING_VALIDATION_FAILED,
                    "无法重新确认已读取开局：${checked.message}",
                )
            }
        }
        true
    }

    /**
     * Resumes a persisted batch. Only stages that are safe to re-enter are resumed
     * automatically; a batch that died mid-run is reported, not replayed.
     */
    suspend fun resume(checkpoint: LabyrinthBatchCheckpoint): Boolean = mutex.withLock {
        if (_state.value?.stage in ACTIVE_STAGES) return false
        _haltReason.value = null
        checkpoint.interruptedRun()?.let { paused ->
            if (checkpoint.stage != LabyrinthBatchStage.PAUSED) {
                persist(paused.copy(updatedAt = clock()))
                return@withLock false
            }
            return@withLock resumePausedCheckpointLocked(paused) == LabyrinthBatchResumeRunResult.Resumed
        }
        when (checkpoint.stage) {
            LabyrinthBatchStage.PAUSED,
            LabyrinthBatchStage.IDLE,
            LabyrinthBatchStage.RECORDING_RESULT,
            -> {
                val next = checkpoint.advanceGoal(clock())
                persist(next)
                if (next.stage != LabyrinthBatchStage.COMPLETED) runCycle(next)
                true
            }
            LabyrinthBatchStage.REROLLING,
            LabyrinthBatchStage.INVALIDATING_OLD_CLIENT_SESSION,
            LabyrinthBatchStage.RUNNING_LABYRINTH,
            -> {
                // Unknown client/server state; require the operator to look before repeating
                // an enter, retire or tap.
                persist(
                    checkpoint.copy(
                        stage = LabyrinthBatchStage.PAUSED,
                        message = "上次批量任务停在 ${checkpoint.stage.name}（run=${checkpoint.currentRunId}），" +
                            "需要人工确认客户端状态后再继续",
                        updatedAt = clock(),
                    ),
                )
                false
            }
            LabyrinthBatchStage.COMPLETED,
            LabyrinthBatchStage.FAILED,
            -> {
                _state.value = checkpoint
                false
            }
        }
    }

    /**
     * Protocol-verifies that the server still holds the exact same interrupted run, synchronizes
     * the client session without rerolling, and re-attaches with a fresh [currentRunId] so
     * [onRunTerminal]'s idempotency guard (`lastRecordedRunId == event.runId`) never drops the
     * resumed run's completion event.
     */
    suspend fun resumePausedRun(
        expectedAccountId: Long,
        expectedGuildId: Int,
        expectedDifficulty: Int,
    ): LabyrinthBatchResumeRunResult = mutex.withLock {
        val current = _state.value
            ?: return@withLock LabyrinthBatchResumeRunResult.Stale("没有待恢复的暂停对局")
        if (!current.awaitingRunRecovery) {
            return@withLock LabyrinthBatchResumeRunResult.Stale("当前批次不在可恢复的异常暂停状态")
        }
        if (current.accountId != expectedAccountId) {
            return@withLock LabyrinthBatchResumeRunResult.Stale("当前账号与暂停对局不一致")
        }
        if (current.currentGuildId != expectedGuildId || current.currentDifficulty != expectedDifficulty) {
            return@withLock LabyrinthBatchResumeRunResult.Stale("目标公会或难度已变化")
        }
        resumePausedCheckpointLocked(current)
    }

    private suspend fun resumePausedCheckpointLocked(
        paused: LabyrinthBatchCheckpoint,
    ): LabyrinthBatchResumeRunResult {
        suspend fun stale(reason: String): LabyrinthBatchResumeRunResult.Stale {
            _haltReason.value = LabyrinthBatchHaltReason.REUSABLE_OPENING_VALIDATION_FAILED
            persist(paused.copy(message = "无法确认原对局，已保持暂停：$reason", updatedAt = clock()))
            return LabyrinthBatchResumeRunResult.Stale(reason)
        }
        val enterId = paused.currentEnterId?.takeIf { it > 0 }
            ?: return stale("缺少暂停对局 Enter ID")
        val guildId = paused.currentGuildId
            ?: return stale("缺少暂停对局公会信息")
        val goal = paused.activeGoal
        if (goal == null || goal.guildId != guildId || goal.isSatisfied) {
            return stale("暂停对局与批量进度不一致")
        }
        val opening = LabyrinthBatchReusableOpening(
            enterId = enterId,
            guildId = guildId,
            difficulty = paused.currentDifficulty,
        )
        when (val checked = ports.verifyResumableRun(paused.accountId, opening)) {
            LabyrinthBatchReusableOpeningCheck.Valid -> Unit
            is LabyrinthBatchReusableOpeningCheck.Stale ->
                return stale(checked.message)
            is LabyrinthBatchReusableOpeningCheck.Failure -> {
                val reason = "无法通过协议确认暂停对局状态（已保持暂停）：${checked.message}"
                AppLogger.w("LabyrinthBatch", "恢复暂停对局核对失败（enterId=$enterId）：${checked.message}")
                _haltReason.value = LabyrinthBatchHaltReason.REUSABLE_OPENING_VALIDATION_FAILED
                persist(paused.copy(stage = LabyrinthBatchStage.PAUSED, message = reason, updatedAt = clock()))
                return LabyrinthBatchResumeRunResult.Failed(checked.message)
            }
        }

        // Protocol verification took over the server session; resynchronize the game client so it
        // cleanly reloads back into the preserved server run without hitting a 6002 session kick.
        val syncing = paused.copy(
            stage = LabyrinthBatchStage.INVALIDATING_OLD_CLIENT_SESSION,
            clientSessionNeedsInvalidation = true,
            message = "协议已确认同一对局（#$enterId），正在同步客户端状态",
            updatedAt = clock(),
        )
        persist(syncing)
        val syncAction = when (val sync = ports.invalidateClientSessionAndReturn(paused.accountId)) {
            is LabyrinthBatchInvalidationResult.Failure -> {
                val reason = "协议已确认同一对局，但客户端状态未能同步（已保持暂停）：${sync.message}"
                AppLogger.w("LabyrinthBatch", "恢复暂停对局同步客户端失败（enterId=$enterId）：${sync.message}")
                _haltReason.value = LabyrinthBatchHaltReason.CLIENT_INVALIDATION_FAILED
                persist(paused.copy(stage = LabyrinthBatchStage.PAUSED, message = reason, updatedAt = clock()))
                return LabyrinthBatchResumeRunResult.Failed(sync.message)
            }
            is LabyrinthBatchInvalidationResult.Success -> sync.action
        }

        _haltReason.value = null
        val resumedRunId = nextResumedRunId(paused)
        val running = syncing.copy(
            stage = LabyrinthBatchStage.RUNNING_LABYRINTH,
            currentRunId = resumedRunId,
            currentRunOutcome = null,
            clientSessionNeedsInvalidation = false,
            lastSessionInvalidationAction = syncAction,
            message = "已确认同一对局，继续执行：$guildId",
            updatedAt = clock(),
        )
        persist(running)
        val started = ports.startRun(paused.accountId, guildId, resumedRunId)
        if (!started) {
            val reason = "协议已确认同一对局，但无法重启单局识别（已保持暂停）"
            AppLogger.w("LabyrinthBatch", "恢复暂停对局重启识别失败（enterId=$enterId，runId=$resumedRunId）")
            _haltReason.value = LabyrinthBatchHaltReason.RUN_START_FAILED
            persist(paused.copy(stage = LabyrinthBatchStage.PAUSED, message = reason, updatedAt = clock()))
            return LabyrinthBatchResumeRunResult.Failed("无法恢复当前对局")
        }
        return LabyrinthBatchResumeRunResult.Resumed
    }

    private fun nextResumedRunId(checkpoint: LabyrinthBatchCheckpoint): String {
        val base = (checkpoint.currentRunId ?: runIdFactory(checkpoint)).substringBefore("-resume")
        val previousAttempt = checkpoint.currentRunId
            ?.substringAfter("-resume", "")
            ?.toIntOrNull()
            ?: 0
        var attempt = previousAttempt + 1
        var candidate = "$base-resume$attempt"
        while (candidate == checkpoint.currentRunId || candidate == checkpoint.lastRecordedRunId) {
            attempt += 1
            candidate = "$base-resume$attempt"
        }
        return candidate
    }

    /** Delivered by the single-run FSM when a run ends. Idempotent on runId. */
    suspend fun onRunTerminal(event: LabyrinthRunTerminalEvent) = mutex.withLock {
        val current = _state.value ?: return@withLock
        if (current.stage != LabyrinthBatchStage.RUNNING_LABYRINTH) return@withLock
        if (current.currentRunId != event.runId) return@withLock
        if (current.lastRecordedRunId == event.runId) return@withLock

        val recorded = current.recordOutcome(event.runId, event.outcome, clock()).copy(
            lastRunSummary = (event as? LabyrinthRunTerminalEvent.Cleared)?.summary,
        )
        persist(recorded)

        when (event) {
            is LabyrinthRunTerminalEvent.UserStopped -> halt(recorded, LabyrinthBatchHaltReason.USER_STOPPED, "用户停止")
            is LabyrinthRunTerminalEvent.FatalUnknown -> {
                // Keep the run resumable as PAUSED; the next start verifies via protocol that the
                // server still holds the exact same active run before re-attaching.
                _haltReason.value = LabyrinthBatchHaltReason.FATAL_RUN
                persist(
                    recorded.copy(
                        stage = LabyrinthBatchStage.PAUSED,
                        message = "已暂停（可恢复）：${event.reason}",
                        updatedAt = clock(),
                    ),
                )
            }
            is LabyrinthRunTerminalEvent.RetiredScoreTarget -> {
                val updated = recorded.copy(message = "未达刷分目标撤退：${event.reason}")
                val advanced = updated.advanceGoal(clock())
                persist(advanced)
                if (advanced.stage != LabyrinthBatchStage.COMPLETED) runCycle(advanced)
            }
            is LabyrinthRunTerminalEvent.Cleared,
            is LabyrinthRunTerminalEvent.FailedMaxRetry,
            -> {
                val advanced = recorded.advanceGoal(clock())
                persist(advanced)
                if (advanced.stage != LabyrinthBatchStage.COMPLETED) runCycle(advanced)
            }
        }
    }

    suspend fun pause(reason: String) {
        activeRerollJob?.cancel(RerollStoppedByBatch())
        mutex.withLock {
            val current = _state.value ?: return@withLock
            if (current.stage !in ACTIVE_STAGES) return@withLock
            if (current.stage == LabyrinthBatchStage.RUNNING_LABYRINTH) ports.stopRun(reason)
            persist((current.interruptedRun() ?: current).copy(stage = LabyrinthBatchStage.PAUSED, message = reason, updatedAt = clock()))
        }
    }

    suspend fun stop(reason: String) {
        activeRerollJob?.cancel(RerollStoppedByBatch())
        mutex.withLock {
            val current = _state.value ?: return@withLock
            if (current.stage !in ACTIVE_STAGES) return@withLock
            if (current.stage == LabyrinthBatchStage.RUNNING_LABYRINTH) ports.stopRun(reason)
            halt(current, LabyrinthBatchHaltReason.USER_STOPPED, reason)
        }
    }

    /** External safety signal (capture revoked, accessibility gone). Never widens actions. */
    suspend fun haltForEnvironment(reason: LabyrinthBatchHaltReason, message: String) {
        activeRerollJob?.cancel(RerollStoppedByBatch())
        mutex.withLock {
            val current = _state.value ?: return@withLock
            if (current.stage !in ACTIVE_STAGES) return@withLock
            if (current.stage == LabyrinthBatchStage.RUNNING_LABYRINTH) ports.stopRun(message)
            _haltReason.value = reason
            persist((current.interruptedRun() ?: current).copy(stage = LabyrinthBatchStage.PAUSED, message = message, updatedAt = clock()))
        }
    }

    // ---------------------------------------------------------------------------------------------

    /**
     * One cycle: reroll → invalidate stale client → start run. Ends in RUNNING_LABYRINTH and then
     * waits for [onRunTerminal]; or in PAUSED/FAILED with a halt reason.
     */
    private suspend fun runCycle(start: LabyrinthBatchCheckpoint) {
        val goal = start.activeGoal ?: run {
            halt(start, LabyrinthBatchHaltReason.FATAL_RUN, "没有活动目标")
            return
        }

        // 1. Reroll on the server.
        var checkpoint = start.copy(
            stage = LabyrinthBatchStage.REROLLING,
            currentGuildId = goal.guildId,
            currentRunOutcome = null,
            rerollCompletedForNextRun = false,
            clientSessionNeedsInvalidation = false,
            message = "正在准备协议筛图，筛中后自动启动游戏",
            updatedAt = clock(),
        )
        persist(checkpoint)
        val reroll = try {
            coroutineScope {
                val job = async { ports.reroll(checkpoint.accountId, goal.guildId, checkpoint.currentDifficulty) }
                activeRerollJob = job
                try {
                    job.await()
                } finally {
                    if (activeRerollJob === job) activeRerollJob = null
                }
            }
        } catch (_: RerollStoppedByBatch) {
            currentCoroutineContext().ensureActive()
            return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val reason = AppLogger.redact(error.message.orEmpty()).ifBlank { error.javaClass.simpleName }.take(200)
            AppLogger.w("LabyrinthBatch", "批量协议筛图异常（公会 ${goal.guildId}，难度 ${checkpoint.currentDifficulty}）", error)
            halt(checkpoint, LabyrinthBatchHaltReason.REROLL_FAILED, reason)
            return
        }
        checkpoint = when (reroll) {
            is LabyrinthBatchRerollResult.Failure -> {
                AppLogger.w("LabyrinthBatch", "批量协议筛图失败（公会 ${goal.guildId}，难度 ${checkpoint.currentDifficulty}）：${reroll.message}")
                halt(checkpoint, LabyrinthBatchHaltReason.REROLL_FAILED, reroll.message)
                return
            }
            is LabyrinthBatchRerollResult.Success -> checkpoint.copy(
                currentEnterId = reroll.enterId,
                rerollCompletedForNextRun = true,
                clientSessionNeedsInvalidation = true,
                updatedAt = clock(),
            )
        }
        persist(checkpoint)

        // 2. The client still holds the previous run's local state; force it to reload.
        checkpoint = checkpoint.copy(
            stage = LabyrinthBatchStage.INVALIDATING_OLD_CLIENT_SESSION,
            message = "刷取成功，正在使旧客户端会话失效",
            updatedAt = clock(),
        )
        persist(checkpoint)
        val invalidationAction = when (val invalidation = ports.invalidateClientSessionAndReturn(checkpoint.accountId)) {
            is LabyrinthBatchInvalidationResult.Failure -> {
                halt(
                    checkpoint,
                    LabyrinthBatchHaltReason.CLIENT_INVALIDATION_FAILED,
                    "旧客户端会话未能失效并返回：${invalidation.message}",
                )
                return
            }
            is LabyrinthBatchInvalidationResult.Success -> invalidation.action
        }
        checkpoint = checkpoint.copy(
            clientSessionNeedsInvalidation = false,
            lastSessionInvalidationAction = invalidationAction,
            updatedAt = clock(),
        )
        persist(checkpoint)

        // 3. Start the run. RUNNING is persisted before the start call so a crash during start
        //    resumes as "needs operator confirmation" rather than a second enter.
        val runId = runIdFactory(checkpoint)
        checkpoint = checkpoint.copy(
            stage = LabyrinthBatchStage.RUNNING_LABYRINTH,
            currentRunId = runId,
            runsStarted = checkpoint.runsStarted + 1,
            message = "第 ${checkpoint.runsStarted + 1} 局开始：${goal.guildId}",
            updatedAt = clock(),
        )
        persist(checkpoint)
        val started = ports.startRun(checkpoint.accountId, goal.guildId, runId)
        if (!started) {
            halt(checkpoint, LabyrinthBatchHaltReason.RUN_START_FAILED, "无法启动单局识别")
        }
    }

    /** Starts the first batch run from the opening explicitly verified by the user in step 1. */
    private suspend fun startVerifiedOpening(
        start: LabyrinthBatchCheckpoint,
        opening: LabyrinthBatchReusableOpening,
    ) {
        val goal = start.activeGoal ?: run {
            halt(start, LabyrinthBatchHaltReason.FATAL_RUN, "没有活动目标")
            return
        }
        var checkpoint = start.copy(
            stage = LabyrinthBatchStage.INVALIDATING_OLD_CLIENT_SESSION,
            currentEnterId = opening.enterId,
            currentGuildId = goal.guildId,
            currentRunOutcome = null,
            rerollCompletedForNextRun = false,
            clientSessionNeedsInvalidation = true,
            message = "已确认首轮开局，正在同步客户端状态",
            updatedAt = clock(),
        )
        persist(checkpoint)
        val synchronizationAction = when (val sync = ports.invalidateClientSessionAndReturn(checkpoint.accountId)) {
            is LabyrinthBatchInvalidationResult.Failure -> {
                halt(
                    checkpoint,
                    LabyrinthBatchHaltReason.CLIENT_INVALIDATION_FAILED,
                    "已读取开局有效，但客户端状态未能同步：${sync.message}",
                )
                return
            }
            is LabyrinthBatchInvalidationResult.Success -> sync.action
        }
        val runId = runIdFactory(checkpoint)
        checkpoint = checkpoint.copy(
            stage = LabyrinthBatchStage.RUNNING_LABYRINTH,
            currentRunId = runId,
            clientSessionNeedsInvalidation = false,
            lastSessionInvalidationAction = synchronizationAction,
            runsStarted = start.runsStarted + 1,
            reusedVerifiedOpeningForFirstRun = true,
            message = "首轮已重新确认并同步客户端：${goal.guildId}",
            updatedAt = clock(),
        )
        persist(checkpoint)
        val started = ports.startRun(checkpoint.accountId, goal.guildId, runId)
        if (!started) {
            halt(checkpoint, LabyrinthBatchHaltReason.RUN_START_FAILED, "无法接续已读取的当前开局")
        }
    }

    private suspend fun halt(checkpoint: LabyrinthBatchCheckpoint, reason: LabyrinthBatchHaltReason, message: String) {
        val terminalStage = when (reason) {
            LabyrinthBatchHaltReason.USER_STOPPED,
            LabyrinthBatchHaltReason.CAPTURE_LOST,
            LabyrinthBatchHaltReason.ACCESSIBILITY_LOST,
            -> LabyrinthBatchStage.PAUSED
            else -> LabyrinthBatchStage.FAILED
        }
        _haltReason.value = reason
        persist(checkpoint.copy(stage = terminalStage, message = message, updatedAt = clock()))
    }

    private suspend fun persist(checkpoint: LabyrinthBatchCheckpoint) {
        _state.value = checkpoint
        ports.saveCheckpoint(checkpoint)
    }

    private companion object {
        val ACTIVE_STAGES = setOf(
            LabyrinthBatchStage.REROLLING,
            LabyrinthBatchStage.INVALIDATING_OLD_CLIENT_SESSION,
            LabyrinthBatchStage.RUNNING_LABYRINTH,
            LabyrinthBatchStage.RECORDING_RESULT,
        )
    }
}

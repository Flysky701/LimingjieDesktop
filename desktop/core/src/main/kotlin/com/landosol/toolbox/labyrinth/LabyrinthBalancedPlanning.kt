package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.labyrinth.concurrent.LabyrinthFourThreadRuntime
import com.landosol.toolbox.labyrinth.concurrent.WorkHandle
import com.landosol.toolbox.labyrinth.concurrent.WorkKind
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleModelTrace
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.CancellationException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** T2-owned single flight: cancellation does not free the instance until onQuiesced. */
internal class LabyrinthBalancedPlanningSlot<K : Any, T : Any>(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val changed: () -> Unit,
    private val nanoTime: () -> Long,
) {
    constructor(scope: CoroutineScope, now: () -> Long, changed: () -> Unit) :
        this(scope, now, changed, System::nanoTime)

    private class Request<K, T>(
        val id: Long, val queuedAtNanos: Long,
        val key: K, val body: () -> T, val recover: ((Throwable) -> T)?, val onConsumed: ((T) -> Unit)?,
        val logFailure: Boolean,
    ) {
        var submitting = true
        var handle: WorkHandle<T>? = null
        var outcome: Result<T>? = null
        var obsolete = false
        var quiesced = false
        @Volatile var startedAt: Long? = null
        @Volatile var endedAt: Long? = null
    }
    private var active: Request<K, T>? = null
    private var pending: Request<K, T>? = null
    private var waitingSinceNanos: Long? = null
    private var keyChanges = 0
    private var firstKeyChange: String? = null
    private var timeoutReported = false
    private val slotId = Integer.toHexString(System.identityHashCode(this))
    private var cancellationsAtStart = 0L
    private var rejectionReason: String? = null
    private var onReadyConsumed: ((T) -> Unit)? = null
    private var desired: K? = null
    private var readyKey: K? = null
    private var ready: T? = null
    private var terminalFailure: Pair<K, Error>? = null
    private var terminalFailureKey: K? = null
    var terminalFailureMessage: String? = null
        private set
    var readyAt: Long = Long.MIN_VALUE
        private set
    var discarded: Long = 0
        private set
    val busy: Boolean get() = active != null || pending != null
    var requestCount = 0L
        private set
    var submittedCount = 0L
        private set
    var completedCount = 0L
        private set
    var cancelledCount = 0L
        private set
    var lastSubmittedAt: Long? = null
        private set
    private var lastWorkStartedAt: Long? = null
    private var lastWorkEndedAt: Long? = null
    val lastStartedAt: Long? get() = active?.startedAt ?: lastWorkStartedAt
    val lastEndedAt: Long? get() = active?.endedAt ?: lastWorkEndedAt
    var lastResultAt: Long? = null
        private set
    var lastQuiescedAt: Long? = null
        private set
    var lastCancellationReason: String? = null
        private set
    var lastFailureMessage: String? = null
        private set
    val hasReady: Boolean get() = readyKey != null
    fun isReadyFor(key: K): Boolean = readyKey == key

    private fun cancel(request: Request<K, T>, reason: String) {
        if (!request.obsolete) {
            cancelledCount++
            lastCancellationReason = reason
            request.obsolete = true
            request.handle?.cancel(false)
        }
    }

    fun request(key: K, body: () -> T): T? = request(key, null, null, body)

    fun request(key: K, timeoutMillis: Long?, recover: ((Throwable) -> T)?, body: () -> T): T? =
        request(key, timeoutMillis, recover, null, body = body)

    fun request(
        key: K, timeoutMillis: Long?, recover: ((Throwable) -> T)?,
        onConsumed: ((T) -> Unit)?, logFailure: Boolean = true, body: () -> T,
    ): T? {
        if (terminalFailureKey == key) return null
        terminalFailureKey = null
        terminalFailureMessage = null
        terminalFailure?.let { (failedKey, failure) ->
            if (failedKey == key) throw failure
            terminalFailure = null
        }
        if (desired != null && desired != key) keyChanges++
        desired = key
        if (key == readyKey) return ready
        ready = null; readyKey = null; onReadyConsumed = null
        if (timeoutMillis != null && recover != null) {
            val current = nanoTime()
            val start = waitingSinceNanos ?: current.also {
                waitingSinceNanos = it
                cancellationsAtStart = cancelledCount
            }
            // Include queueing and input churn. A blocked native call can still own the worker lease.
            if (current - start >= TimeUnit.MILLISECONDS.toNanos(timeoutMillis)) {
                val matching = active?.takeIf { !it.obsolete && it.key == key }
                pending = null
                active?.let { cancel(it, "PLANNING_TIMEOUT") }
                val failure = TimeoutException("规划超过 ${timeoutMillis}ms")
                if (logFailure && !timeoutReported) {
                    AppLogger.w("LabyrinthPlanning", "slot=$slotId 规划超时，等待 ${timeoutMillis}ms", failure)
                    timeoutReported = true
                }
                runRecover(key, failure, matching?.recover ?: recover)?.let {
                    publish(key, it, matching?.onConsumed ?: onConsumed)
                }
                changed()
                return ready
            }
        }
        if (active?.key == key && active?.obsolete == false) return null
        if (pending?.key == key) return null
        requestCount++
        val request = Request(requestCount, nanoTime(), key, body, recover, onConsumed, logFailure)
        val running = active
        if (running == null) start(request) else {
            pending = request
            if (!running.obsolete && firstKeyChange == null) {
                firstKeyChange = describeKeyChange(running.key, key)
                firstKeyChange?.let { AppLogger.d("LabyrinthPlanning", "slot=$slotId 取消 requestId=${running.id}，$it") }
            }
            cancel(running, "SEMANTIC_INPUT_CHANGED")
        }
        changed()
        return null
    }

    fun invalidate(reason: String = "INVALIDATED") {
        desired = null; readyKey = null; ready = null; pending = null; onReadyConsumed = null
        active?.let { cancel(it, reason) }
        finishWait(reason)
        terminalFailure = null
        terminalFailureKey = null
        terminalFailureMessage = null
        rejectionReason = null
        lastFailureMessage = null
        changed()
    }

    private fun publish(key: K, value: T, onConsumed: ((T) -> Unit)?) {
        ready = value
        readyKey = key
        readyAt = now()
        onReadyConsumed = onConsumed
    }

    fun confirmConsumed(key: K) {
        if (key != desired || key != readyKey) return
        val value = ready ?: return
        finishWait("规划已采用")
        onReadyConsumed?.invoke(value)
        onReadyConsumed = null
    }

    /** The worker already degraded this visit. Re-evaluate the current shelf under the same frame fence. */
    fun recheckFallback(key: K, failure: Throwable, onConsumed: ((T) -> Unit)?, recover: (Throwable) -> T): T? {
        if (key == readyKey) return ready
        if (terminalFailureKey == key) return null
        terminalFailureKey = null
        terminalFailureMessage = null
        if (desired != null && desired != key && waitingSinceNanos != null) keyChanges++
        val keepFrameFence = hasReady
        pending = null
        active?.let { cancel(it, "LOCAL_FALLBACK") }
        desired = key
        ready = null
        readyKey = null
        onReadyConsumed = null
        return runRecover(key, failure, recover)?.also {
            ready = it
            readyKey = key
            if (!keepFrameFence) readyAt = now()
            onReadyConsumed = onConsumed
            changed()
        }
    }

    private fun describeKeyChange(old: K, new: K): String? {
        if (old !is List<*> || new !is List<*>) return null
        val index = (0 until minOf(old.size, new.size)).firstOrNull { old[it] != new[it] }
            ?: minOf(old.size, new.size)
        fun summary(value: Any?): String = when (value) {
            null -> "null"
            is Number, is Boolean, is Enum<*> -> value.toString()
            is String -> AppLogger.redact(value).take(32)
            is Collection<*> -> "集合(${value.size})#${value.hashCode().toUInt().toString(16)}"
            else -> "${value.javaClass.simpleName}#${value.hashCode().toUInt().toString(16)}"
        }
        return "key[$index]=${summary(old.getOrNull(index))}→${summary(new.getOrNull(index))}"
    }

    private fun finishWait(reason: String) {
        val start = waitingSinceNanos
        val cancelled = cancelledCount - cancellationsAtStart
        if (firstKeyChange != null || start != null && (keyChanges > 0 || cancelled > 0)) {
            val elapsed = start?.let { "，等待 ${TimeUnit.NANOSECONDS.toMillis(nanoTime() - it)}ms" }.orEmpty()
            AppLogger.i("LabyrinthPlanning", "slot=$slotId $reason$elapsed，输入变化 $keyChanges 次，取消 $cancelled 次")
        }
        keyChanges = 0
        firstKeyChange = null
        cancellationsAtStart = cancelledCount
        waitingSinceNanos = null
        timeoutReported = false
    }

    private fun runRecover(key: K, failure: Throwable, recover: (Throwable) -> T): T? = try {
        recover(failure)
    } catch (error: Throwable) {
        if (error is CancellationException || error is VirtualMachineError) throw error
        val message = AppLogger.redact("规划降级失败（${failure.javaClass.simpleName}）：${error.javaClass.simpleName}: ${error.message.orEmpty()}")
        terminalFailureKey = key
        terminalFailureMessage = message
        lastFailureMessage = message
        AppLogger.w("LabyrinthPlanning", "slot=$slotId $message", error)
        null
    }

    private fun complete(request: Request<K, T>) {
        val outcome = request.outcome ?: return
        if (active !== request || request.submitting || !request.quiesced) return
        active = null
        completedCount++
        lastWorkStartedAt = request.startedAt
        lastWorkEndedAt = request.endedAt
        val failure = outcome.exceptionOrNull()
        val previousFailure = lastFailureMessage
        val current = !request.obsolete && desired == request.key
        if (current) lastFailureMessage = failure?.takeUnless { it is CancellationException }?.let { "${it.javaClass.simpleName}: ${it.message.orEmpty()}" }
        if (current && failure is Error && (failure is VirtualMachineError || request.recover == null)) {
            terminalFailure = request.key to failure
        }
        if (failure is VirtualMachineError) throw failure
        if (current && failure !is CancellationException) {
            if (failure == null) {
                publish(request.key, outcome.getOrThrow(), request.onConsumed)
            } else {
                val rejectedOnSubmit = failure is RejectedExecutionException && request.startedAt == null
                if (request.logFailure && !rejectedOnSubmit && previousFailure != lastFailureMessage) {
                    val elapsed = (request.endedAt ?: now()) - (request.startedAt ?: now())
                    AppLogger.w("LabyrinthPlanning", "slot=$slotId 后台规划失败，耗时 ${elapsed}ms：$lastFailureMessage", failure)
                }
                if (request.recover != null) runRecover(request.key, failure, request.recover)?.let {
                    publish(request.key, it, request.onConsumed)
                }
                else discarded++
            }
        } else discarded++
        val next = pending; pending = null
        if (next != null && desired == next.key) start(next)
        changed()
    }

    private fun start(request: Request<K, T>) {
        active = request
        submittedCount++
        lastSubmittedAt = now()
        try {
            request.handle = LabyrinthFourThreadRuntime.submitWork(
                kind = WorkKind.PLANNING,
                onResult = { outcome -> scope.launch {
                    if (active === request) { lastResultAt = now(); request.outcome = outcome; complete(request) }
                } },
                onQuiesced = { scope.launch {
                    if (active === request) { lastQuiescedAt = now(); request.quiesced = true; complete(request) }
                } },
                body = {
                    request.startedAt = now()
                    val queueMillis = TimeUnit.NANOSECONDS.toMillis(nanoTime() - request.queuedAtNanos)
                    val label = "slot=$slotId requestId=${request.id}"
                    AppLogger.d("LabyrinthPlanning", "$label 开始计算，排队 ${queueMillis}ms")
                    val slowWarning = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        delay(1_500)
                        if (request.endedAt == null) AppLogger.w("LabyrinthPlanning", "$label 计算已超过 1500ms")
                    }
                    try { request.body() } finally {
                        request.endedAt = now()
                        slowWarning.cancel()
                    }
                },
            )
            rejectionReason = null
        } catch (rejected: RejectedExecutionException) {
            val reason = rejected.message ?: rejected.javaClass.simpleName
            if (request.logFailure && reason != rejectionReason) AppLogger.w("LabyrinthPlanning", "slot=$slotId 规划队列拒绝提交：$reason", rejected)
            rejectionReason = reason
            // The runtime has already cancelled and quiesced the task. Keep the rejection as its cause.
            request.outcome = Result.failure(rejected)
            request.quiesced = true
        } finally {
            request.submitting = false
        }
        complete(request)
    }
}

/** Ordered qualification, not geometry / score jitter. 2-safe -> 3-safe changes this key. */
internal data class LabyrinthBalancedRoleCandidateKey(
    val slotId: String, val characterId: String?, val displayName: String?, val qualified: Boolean,
)
internal data class LabyrinthBalancedRolePlanningKey(
    val session: String, val generation: Long, val round: Long, val sceneEpoch: Long,
    val planner: LabyrinthRoleRewardChoicePlanner,
    val candidates: List<LabyrinthBalancedRoleCandidateKey>,
    val acquiredIds: List<String>, val context: LabyrinthRoleDecisionContext,
)

internal data class LabyrinthBalancedBattlePlanningOutput(
    val result: LabyrinthBattleTeamRecommendationResult, val cacheable: Boolean,
)

/** Only immutable request inputs and planner math; no Session getter / state commit on CPU. */
internal fun labyrinthBalancedBattleRecommendation(
    planner: LabyrinthBattleTeamRecommendationPlanner?, unavailableReason: String?,
    eligibleIds: List<String>, context: LabyrinthRoleDecisionContext,
    failedSignatures: Set<String>, lastFailedSignature: String?, retryNumber: Int,
    requestedBossTeamCount: Int, allowSupplementLead: Boolean, teamIndex: Int,
    battleValueContext: BattleValueContext? = null,
    modelFallbackTrace: BattleModelTrace? = null,
    autoDowngradeBossMaxTeams: Int = 1,
): LabyrinthBalancedBattlePlanningOutput {
    if (planner == null) return LabyrinthBalancedBattlePlanningOutput(
        LabyrinthBattleTeamRecommendationResult.Unavailable(unavailableReason ?: "角色决策资料未加载"), false)
    return try {
        val valueContext = battleValueContext?.copy(
            isBossBattle = allowSupplementLead || battleValueContext.isBossBattle,
            startingTeamIndex = if (allowSupplementLead || battleValueContext.isBossBattle) teamIndex else 1,
        )
        val result = if (retryNumber > 0) planner.retryRecommendation(
            acquiredCharacterIds = eligibleIds, context = context,
            failedTeamSignatures = failedSignatures, retryNumber = retryNumber,
            lastFailedTeamSignature = lastFailedSignature, requestedBossTeamCount = requestedBossTeamCount,
            allowSupplementLead = allowSupplementLead, battleValueContext = valueContext,
            modelFallbackTrace = modelFallbackTrace,
        ) else planner.initialRecommendation(acquiredCharacterIds = eligibleIds, context = context,
            requestedBossTeamCount = requestedBossTeamCount, allowSupplementLead = allowSupplementLead,
            battleValueContext = valueContext, modelFallbackTrace = modelFallbackTrace,
            autoDowngradeBossMaxTeams = autoDowngradeBossMaxTeams)
        LabyrinthBalancedBattlePlanningOutput(result, true)
    } catch (failure: Throwable) {
        // Runtime cancellation is not an unavailable recommendation or an automatic stop.
        if (failure is CancellationException) throw failure
        LabyrinthBalancedBattlePlanningOutput(LabyrinthBattleTeamRecommendationResult.Unavailable(
            if (failure is OutOfMemoryError) "编组计算内存不足，已停止本次自动编组；请停止并重启辅助 App 后再试"
            else "生成第${teamIndex}队建议失败：${failure.message ?: "未知错误"}",
        ), failure is OutOfMemoryError)
    }
}

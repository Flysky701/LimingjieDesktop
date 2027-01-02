package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.labyrinth.kernel.planning.ScoreTargetGateConfig
import com.landosol.toolbox.gamedata.EventResource
import com.landosol.toolbox.labyrinth.kernel.*
import com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthReplayExporter
import com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthRunPlanningContext
import com.landosol.toolbox.labyrinth.kernel.planning.baseScore
import com.landosol.toolbox.labyrinth.kernel.planning.ModelBattlePassEstimator
import com.landosol.toolbox.labyrinth.kernel.planning.PlanningState
import com.landosol.toolbox.labyrinth.kernel.planning.BattleExam
import com.landosol.toolbox.labyrinth.kernel.planning.BattleEncounterOrigin
import com.landosol.toolbox.labyrinth.kernel.planning.ScoreCounts
import com.landosol.toolbox.labyrinth.kernel.planning.ScoreTargetEvaluation
import com.landosol.toolbox.labyrinth.kernel.planning.evaluateMidRunScoreTarget
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueContext
import com.landosol.toolbox.labyrinth.kernel.strategy.buildBattleValueContext
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleModelAssessment
import com.landosol.toolbox.labyrinth.kernel.strategy.ContextualBattleValueEstimator
import com.landosol.toolbox.labyrinth.kernel.strategy.LabyrinthBattleValueEstimator
import com.landosol.toolbox.labyrinth.kernel.strategy.labyrinthCharacterIdToUnitId
import com.landosol.toolbox.labyrinth.kernel.event.*
import com.landosol.toolbox.labyrinth.kernel.battle.BattleDomainSnapshot
import com.landosol.toolbox.labyrinth.kernel.map.MapActionKind
import com.landosol.toolbox.labyrinth.kernel.map.MapNodeTarget
import com.landosol.toolbox.labyrinth.kernel.map.MapRouteStability
import com.landosol.toolbox.labyrinth.kernel.map.PendingNodeTransition as KernelNodeTransition
import com.landosol.toolbox.labyrinth.kernel.recovery.RecoveryEvaluation
import com.landosol.toolbox.labyrinth.kernel.reward.RewardActionKind
import com.landosol.toolbox.labyrinth.kernel.reward.RoleRewardCommitRetryOutcome
import com.landosol.toolbox.labyrinth.kernel.settlement.SettlementPlan
import com.landosol.toolbox.labyrinth.kernel.shop.ShopPlanOutcome
import com.landosol.toolbox.labyrinth.kernel.shop.ShopPurchaseTarget
import kotlinx.serialization.Serializable
import java.util.WeakHashMap
import java.io.File
import java.io.IOException

import com.landosol.toolbox.labyrinth.concurrent.LabyrinthFourThreadRuntime
import com.landosol.toolbox.labyrinth.vision.LabyrinthArenaEvent
import com.landosol.toolbox.labyrinth.vision.LabyrinthFastFrameObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthEventChoiceObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthEventVisualIdentity
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import com.landosol.toolbox.core.logging.AppLogger
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import com.landosol.toolbox.core.MonotonicClock
import com.landosol.toolbox.automation.capture.FrameQueueMetrics
import com.landosol.toolbox.automation.AutomationMode
import com.landosol.toolbox.automation.AutomationActionResult
import com.landosol.toolbox.automation.AutomationSessionId
import com.landosol.toolbox.automation.AutomationSessionManager
import com.landosol.toolbox.automation.AutomationSessionStartResult
import com.landosol.toolbox.automation.SessionBoundActionExecutor
import com.landosol.toolbox.automation.capture.CaptureFrameBus
import com.landosol.toolbox.automation.capture.CaptureFrameConsumerLease
import com.landosol.toolbox.automation.capture.CaptureFrameRegistrationResult
import com.landosol.toolbox.automation.capture.CaptureStateRegistry
import com.landosol.toolbox.automation.capture.CapturedFrame
import com.landosol.toolbox.automation.overlay.AutomationOverlayCoordinator
import com.landosol.toolbox.automation.overlay.AutomationOverlayPresentation
import com.landosol.toolbox.automation.overlay.AutomationOverlaySessionHandler
import com.landosol.toolbox.automation.AutomationAction
import com.landosol.toolbox.automation.ScreenPoint
import com.landosol.toolbox.labyrinth.vision.LabyrinthRelicRewardKind
import com.landosol.toolbox.labyrinth.vision.LabyrinthRelicRewardObservation
import com.landosol.toolbox.automation.GAME_NOT_FOREGROUND_REASON
import com.landosol.toolbox.automation.session.SessionBlockClassifier
import com.landosol.toolbox.automation.session.SessionBlockKind
import com.landosol.toolbox.labyrinth.vision.EntryAnchorId
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LABYRINTH_BATTLE_CHARACTER_SAFE_CONFIDENCE
import com.landosol.toolbox.labyrinth.vision.NODE_SEARCH_MODE_DEFERRED
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleElementFilter
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleFailureLayout
import com.landosol.toolbox.labyrinth.vision.LabyrinthAnchorScores
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryFrameResult
import com.landosol.toolbox.labyrinth.vision.LabyrinthCharacterMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryRedundancyKind
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleCharacterMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleTeamObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleTeamRecognitionState
import com.landosol.toolbox.labyrinth.vision.LabyrinthRelicMatch
import com.landosol.toolbox.labyrinth.vision.labyrinthRelicDetailHoldsFrame
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopDialogState
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemKind
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemVisibility
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopRefreshDialogKind
import com.landosol.toolbox.labyrinth.vision.LabyrinthSpecialEquipmentStage
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeSession
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeActionPlanner
import com.landosol.toolbox.labyrinth.node.LabyrinthMapScanDirection
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeViewportScanner
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes
import com.landosol.toolbox.labyrinth.node.NodeSearchHint
import com.landosol.toolbox.labyrinth.node.finalBossPlatformClickRect
import com.landosol.toolbox.labyrinth.node.NodeAction
import com.landosol.toolbox.labyrinth.batch.LabyrinthRunTerminalEvent
import com.landosol.toolbox.labyrinth.node.NodeClassification
import com.landosol.toolbox.labyrinth.node.NodeDebugLogger
import com.landosol.toolbox.labyrinth.node.NodeSessionState
import com.landosol.toolbox.labyrinth.node.NodeTemplateSet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Serializable
enum class LabyrinthEntryRecognitionStatus { IDLE, RUNNING, STOPPED, ERROR }

/** 按已保存路线执行/回放的进度快照，供 UI 与悬浮窗展示。 */
@Serializable
data class LabyrinthRouteProgress(
    val currentArea: Int,
    val visitedCount: Int,
    val routeNodeCount: Int,
    val nextNodeLabel: String? = null,
    val nextNodeRect: EntryPixelRect? = null,
    val complete: Boolean = false,
)

@Serializable
enum class LabyrinthCombatKind { NORMAL, EX, BOSS }

/** Context carried across challenge, team editor, battle and result pages. */
@Serializable
data class LabyrinthCombatContext(
    val kind: LabyrinthCombatKind,
    val teamIndex: Int = 1,
    /** Values greater than three share the 3+ target combat model. */
    val targetCount: Int = 1,
) {
    init {
        require(teamIndex >= 1)
        require(targetCount >= 1)
    }
}

private enum class LabyrinthEffectiveCharacterScanStage {
    IDLE,
    SWITCH_TO_EFFECTIVE,
    SCANNING,
    RETURN_TO_ALL,
    COMPLETE,
}

private enum class LabyrinthRunTerminalOutcome { CLEARED, FAILED_MAX_RETRY, RETIRED_SCORE_TARGET }

private data class ConfirmedNodeEntryReceipt(
    val transition: PendingNodeTransition,
    val sourceId: Long,
)

@Serializable
data class LabyrinthPathBDecisionSummary(
    val source: String,
    val title: String,
    val target: String,
    val detail: String,
)

@Serializable
data class LabyrinthScoreTargetStatus(
    val targetScore: Long,
    val confirmedPts: Long,
    val expectedScore: Long?,
    val hardUpperBound: Long,
    val probReachTarget: Double?,
    val willRetire: Boolean,
    val usedModel: Boolean,
    val reason: String,
    val expectedTimeSec: Double = 0.0,
    val settledScore: Long? = null,
)

@Serializable
data class LabyrinthEntryRecognitionSessionState(
    val status: LabyrinthEntryRecognitionStatus = LabyrinthEntryRecognitionStatus.IDLE,
    val sessionId: AutomationSessionId? = null,
    val dryRun: Boolean = true,
    val paused: Boolean = false,
    val receivedFrameCount: Long = 0,
    val frameCount: Long = 0,
    val actionCount: Int = 0,
    val lastActionLabel: String? = null,
    val lastResult: LabyrinthEntryFrameResult? = null,
    val joinedCharacters: List<LabyrinthJoinedCharacter> = emptyList(),
    val observedRelics: List<LabyrinthObservedRelic> = emptyList(),
    val routeProgress: LabyrinthRouteProgress? = null,
    val combatContext: LabyrinthCombatContext? = null,
    val battleTeamRecommendation: LabyrinthBattleTeamRecommendation? = null,
    val battleTeamRecommendationUnavailableReason: String? = null,
    val battleTeamSelectionPlan: LabyrinthBattleTeamSelectionPlan? = null,
    val roleRewardChoiceDecision: LabyrinthRoleRewardChoiceDecision? = null,
    val eventChoiceDecision: LabyrinthEventChoiceDecision? = null,
    val pendingAcquiredCharacterId: String? = null,
    val message: String? = null,
    /** Diagnostic trace for the frame that produced [lastResult]; never read for decisions. */
    val frameTrace: LabyrinthFrameTrace = LabyrinthFrameTrace(),
    val shopRefreshDiagnostics: Map<String, String> = emptyMap(),
    val runSummary: LabyrinthRunSummary? = null,
    /** Identity for passive record observers; never used for page or action decisions. */
    val runId: String? = null,
    val frameTiming: LabyrinthFrameTiming? = null,
    val initial1088Recovery: LabyrinthInitial1088RecoveryDiagnostic? = null,
    val balancedDiagnostics: LabyrinthBalancedDiagnostics? = null,
    val pathBDecisionSummary: LabyrinthPathBDecisionSummary? = null,
    val nodeBindings: com.landosol.toolbox.labyrinth.node.NodeMatchResult? = null,
    val alphaRupeeBalance: Int? = null,
    val scoreTargetStatus: LabyrinthScoreTargetStatus? = null,
) {
    val running: Boolean get() = status == LabyrinthEntryRecognitionStatus.RUNNING
}

sealed interface LabyrinthEntryRecognitionStartResult {
    data class Started(val sessionId: AutomationSessionId) : LabyrinthEntryRecognitionStartResult
    data class AlreadyRunning(val sessionId: AutomationSessionId) : LabyrinthEntryRecognitionStartResult
    data class Blocked(val reason: String) : LabyrinthEntryRecognitionStartResult
}

/** Entry recognition session with an explicitly selected read-only or guarded action mode. */
class LabyrinthEntryRecognitionSession(
    private val sessionManager: AutomationSessionManager,
    private val captureActive: () -> Boolean = CaptureStateRegistry::isActive,
    private val captureStop: () -> Unit = {},
    private val processorFactory: (finalBossOnly: () -> Boolean) -> (CapturedFrame) -> LabyrinthEntryFrameResult,
    private val overlayCoordinator: AutomationOverlayCoordinator = AutomationOverlayCoordinator(),
    private val actionExecutor: SessionBoundActionExecutor? = null,
    private val actionsAvailable: () -> Boolean = { actionExecutor != null },
    private val actionTargetReady: () -> Boolean = { true },
    private val gameLauncher: suspend () -> Boolean = { true },
    private val actionPlannerFactory: () -> LabyrinthEntryActionPlanner = { LabyrinthEntryActionPlanner() },
    private var relicChoicePolicy: LabyrinthRelicChoicePolicy = LabyrinthRelicChoicePolicy(),
    private var shopPolicy: LabyrinthShopPolicy = LabyrinthShopPolicy(relicChoicePolicy),
    private var roleRewardChoicePlanner: LabyrinthRoleRewardChoicePlanner? = null,
    private val roleRewardChoiceUnavailableReason: String? = null,
    private var eventChoicePlanner: LabyrinthEventChoicePlanner? = null,
    private var battleTeamRecommendationPlanner: LabyrinthBattleTeamRecommendationPlanner? = null,
    private val battleTeamRecommendationUnavailableReason: String? = null,
    private var battleTeamSelectionPlanner: LabyrinthBattleTeamSelectionPlanner? = null,
    private val runStateStore: LabyrinthRunStateStore? = null,
    private val openingRelicCatalog: LabyrinthOpeningRelicCatalog = LabyrinthOpeningRelicCatalog(emptyList()),
    private val routeLoader: (suspend (Long?) -> LabyrinthRouteJson?)? = null,
    private val routeProgressSaver: (suspend (Long, Long, Long) -> Boolean)? = null,
    private val routeReplanSaver: (suspend (Long, Long, List<LabyrinthNodeJson>, Long) -> Boolean)? = null,
    private val routeExecutionGate: (suspend (Long?) -> LabyrinthExecutionGateResult)? = null,
    private val nodeTemplateLoader: (() -> NodeTemplateSet)? = null,
    private val nodeSessionFactory: () -> LabyrinthNodeSession = {
        LabyrinthNodeSession(
            debugLogger = NodeDebugLogger { message ->
                AppLogger.d(NODE_LOG_TAG, "node-mapping $message")
            },
        )
    },
    private val debugFramePublisher: ((CapturedFrame, LabyrinthEntryRecognitionSessionState, LabyrinthEntryFrameResult, AutomationOverlayPresentation) -> Unit)? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val strategyProvider: (() -> LabyrinthStrategySnapshot)? = null,
    private val configurationGate: com.landosol.toolbox.automation.TaskConfigurationGate = com.landosol.toolbox.automation.TaskConfigurationGate(),
    private val rerollRequester: (suspend (Long) -> Boolean)? = null,
    /**
     * Formal run outcome for an outer batch orchestrator (labyrinth-full-automation.md §11).
     * Fired at most once per run id, after the run has fully stopped. Absent runId = no batch.
     */
    private val runTerminalListener: (suspend (LabyrinthRunTerminalEvent) -> Unit)? = null,
    /** Channel SDK login dialogs (九游) on the way from the title, read via accessibility. */
    private val channelPrompts: com.landosol.toolbox.automation.session.ChannelLoginPromptAssistant? = null,
    actionScope: CoroutineScope? = null,
    private val fastProcessorFactory: (() -> (CapturedFrame) -> LabyrinthFastFrameObservation)? = null,
    private val fastFramePublisher: ((LabyrinthFastFrameObservation, LabyrinthEntryRecognitionSessionState) -> Unit)? = null,
    val kernelRuntime: KernelRuntime = KernelRuntime(clock = clock),
    private val eventPackProvider: (() -> CompiledEventPackSet)? = null,
    private val journalDirectoryProvider: (() -> File?)? = null,
    private val rerollSettingsProvider: ((Long?) -> LabyrinthRerollSettings?)? = null,
    private val scoreRetireRerollRequester: (suspend (Long, String) -> Boolean)? = null,
    private val externalRunScoreProvider: ((runId: String?, sessionId: AutomationSessionId) -> Long?)? = null,
    private val onKernelTraceStopped: ((String) -> Unit)? = null,
    private val fastCaptureActive: () -> Boolean = { false },
    private val incidentCapture: ((String, CapturedFrame, LabyrinthEntryRecognitionSessionState, LabyrinthEntryFrameResult, AutomationOverlayPresentation) -> Unit)? = null,
    private val accountBlockPolicyProvider: (Long?) -> LabyrinthAccountBlockPolicy = { LabyrinthAccountBlockPolicy.EMPTY },
) {
    @Volatile var battleValueEstimator: LabyrinthBattleValueEstimator? = null
        private set
    private var battleRoleProfiles: Map<String, LabyrinthRoleProfile> = emptyMap()
    private var pathBPlanningEnabled = false
    private var battleModelStyle: LabyrinthBattleModelStyle = LabyrinthBattleModelStyle.BALANCED
    private var planningEstimator: ModelBattlePassEstimator? = null
    private var planningRequireLeadVanguard = false
    private var planningScoringConfig: LabyrinthTeamScoringConfig? = null
    private var planningEstimatorRevision = 0L
    @Volatile private var strictProbabilityScreening = false
    @Volatile private var activeRunTargetScore: Long = 0L
    @Volatile private var pendingTerminalReason: String? = null
    private val empiricalBattleRemainingCalibrator =
        com.landosol.toolbox.labyrinth.kernel.planning.EmpiricalBattleRemainingCalibrator()
    @Volatile private var lastCeilingEvaluation: Pair<String, ScoreTargetEvaluation>? = null
    // The latest full attempt may contain only the ceiling after a timeout or budget limit.
    @Volatile private var lastFullEvaluation: Pair<String, ScoreTargetEvaluation>? = null
    private val scoreCeilingLock = Any()
    private val scoreBackgroundLock = Any()
    private var scoreBackgroundFuture: FutureTask<Unit>? = null
    private var activeBackgroundScoreKey: String? = null
    private var activeBackgroundCancelled: AtomicBoolean? = null
    private val scoreBackgroundExecutor: ThreadPoolExecutor by lazy {
        ThreadPoolExecutor(
            1,
            1,
            15L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(1),
        ) { runnable ->
            Thread(runnable, "labyrinth-score-bg").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }.apply { allowCoreThreadTimeOut(true) }
    }
    private val forkReviewDirty = AtomicBoolean(false)
    @Volatile private var lastPseudoForkKey: String? = null
    @Volatile private var lastBudgetExhaustedForkKey: String? = null
    private var ledgerRunKey: String? = null
    private var ledgerAccountId: Long? = null
    private var ledgerNode: LabyrinthMapNode? = null
    private data class PendingLedgerChoice(val blockId: Long?, val eventId: String?, val choiceId: String?, val dispatchedAt: Long) {
        val txKey get() = "event:${blockId ?: dispatchedAt}:${eventId ?: dispatchedAt}"
    }
    private var lastEventChoiceOnBlock: PendingLedgerChoice? = null
    private var pendingEventFreeRoleConfirmIds = emptyList<String>()
    private var freeRoleJoinedAccountedIds: Set<String> = emptySet()
    private var pendingLedgerUnit: String? = null
    @Volatile private var pendingLedgerChoice: PendingLedgerChoice? = null
    private data class LedgerPurchase(val key: String, val itemId: String?, val choiceImprint: Boolean?, val princessFestival: Boolean?)
    @Volatile private var ledgerPurchase: LedgerPurchase? = null
    @Volatile private var ledgerPurchaseIsRelic: Boolean = false
    private var ledgerDirectory: File? = null
    private var restoringLedger = false
    private data class ClosedLedgerEnd(val key: String?, val endKey: String, val checkpoint: File?, val journalRoot: File?,
                                       val traceId: String)
    private val recentLedgerEnds = linkedMapOf<String, ClosedLedgerEnd>()
    @Volatile private var lastDisplayedRecordId: String? = null
    @Volatile private var supplementedActiveRunScore: Pair<String, Long>? = null
    private fun sessionEndKey() = "end:${kernelRuntime.traceId}"
    private fun scoreRecordId(sessionId: AutomationSessionId) = currentRunId?.let { "run:$it" } ?: "recognition:$sessionId"
    private fun ledgerCheckpoint(key: String) = ledgerDirectory?.resolve("run-ledgers")
        ?.resolve("${ledgerAccountId ?: 0}-$key.json")

    private fun settledScoreReason(resolvedScore: Long?, confirmedPts: Long?): String = when {
        resolvedScore != null && confirmedPts != null ->
            "本局已结算：实得 $resolvedScore（账本 $confirmedPts，差值 ${resolvedScore - confirmedPts}）"
        resolvedScore != null -> "本局已结算：实得 $resolvedScore"
        confirmedPts != null -> "本局已结算：账本估算 $confirmedPts"
        else -> "本局已结算"
    }

    private fun backfillLiveSettledScore(score: Long) {
        _state.update { current ->
            val nextSummary = current.runSummary?.let { summary ->
                if (summary.score == score) summary else summary.copy(score = score)
            }
            val nextStatus = current.scoreTargetStatus?.let { status ->
                val target = status.targetScore
                val settledContext = current.runSummary != null || status.settledScore != null ||
                    status.reason.startsWith("本局已结算")
                val nextProb = if (settledContext) {
                    if (target > 0L) (if (score >= target) 1.0 else 0.0) else null
                } else {
                    status.probReachTarget
                }
                status.copy(
                    settledScore = score,
                    probReachTarget = nextProb,
                    willRetire = if (settledContext) false else status.willRetire,
                    reason = if (settledContext) settledScoreReason(score, status.confirmedPts) else status.reason,
                )
            } ?: current.runSummary?.let {
                val target = activeRunTargetScore.coerceAtLeast(0L)
                LabyrinthScoreTargetStatus(
                    targetScore = target,
                    confirmedPts = 0L,
                    expectedScore = null,
                    hardUpperBound = 0L,
                    probReachTarget = if (target > 0L) (if (score >= target) 1.0 else 0.0) else null,
                    willRetire = false,
                    usedModel = false,
                    reason = settledScoreReason(score, null),
                    expectedTimeSec = 0.0,
                    settledScore = score,
                )
            }
            if (nextSummary == current.runSummary && nextStatus == current.scoreTargetStatus) current
            else current.copy(runSummary = nextSummary, scoreTargetStatus = nextStatus)
        }
    }

    private fun saveLedger(key: String) {
        val file = ledgerCheckpoint(key) ?: return
        synchronized(alphaRupeeLedger) {
            try {
                writeLedger(file, alphaRupeeLedger.entries)
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException || (failure !is IOException && failure !is RuntimeException)) throw failure
                AppLogger.w("LabyrinthLedger", "金币记录未能保存", failure)
            }
        }
    }

    private fun writeLedger(file: File, entries: List<LedgerEntry>) {
        val json = LabyrinthReplayExporter.replayJson.encodeToString(entries)
        com.landosol.toolbox.desktop.shared.AtomicFiles.write(file.toPath(), json.toByteArray(Charsets.UTF_8))
    }

    fun supplementSettledScoreForRecord(recordId: String, score: Long) = synchronized(alphaRupeeLedger) {
        if (score <= 0L) return@synchronized
        val closed = recentLedgerEnds[recordId]
        val activeMatches = activeSessionId?.let(::scoreRecordId) == recordId
        if (activeMatches) {
            supplementedActiveRunScore = recordId to score
            if (!_state.value.dryRun && closed?.traceId != kernelRuntime.traceId) {
                // The score can arrive before the terminal outcome. Both observations revise one receipt.
                alphaRupeeLedger.recordEnd(sessionEndKey(), null, clock(), score)
            }
        }
        if (closed != null) {
            val sameBook = ledgerRunKey == closed.key && closed.key?.let(::ledgerCheckpoint) == closed.checkpoint
            val checkpoint = closed.checkpoint
            if (sameBook || checkpoint?.isFile == true) {
                try {
                    val ledger = if (sameBook) alphaRupeeLedger else LabyrinthAlphaRupeeLedger().also { saved ->
                        val entries = LabyrinthReplayExporter.replayJson.decodeFromString<List<LedgerEntry>>(requireNotNull(checkpoint).readText())
                        entries.forEach(saved::commit)
                    }
                    val end = ledger.entries.firstOrNull { it.txKey == closed.endKey }
                    if (end != null && end.settledScore != score) {
                        val revised = end.copy(settledScore = score)
                        // Append to the trace which originally received END, even after another session started.
                        val journalRoot = closed.journalRoot
                        val key = closed.key
                        if (journalRoot != null && key != null) {
                            val snapshotFile = KernelJournalSink.sessionDirFor(journalRoot, closed.traceId).resolve("snapshot.json")
                            if (snapshotFile.isFile) {
                                val snapshot = LabyrinthReplayExporter.replayJson.decodeFromString<KernelJournalSnapshot>(snapshotFile.readText())
                                KernelJournalSink(journalRoot, maxRetainedSessions = Int.MAX_VALUE).use { sink ->
                                    sink.append(KernelEventEnvelope(snapshot.lastEventSeq + 1, closed.traceId, null, clock(), null, 0,
                                        KernelDomain.RUNTIME, KernelEventKinds.LEDGER_COMMITTED, "settled_score", "结算分数补记",
                                        RunLedgerPayload(key, revised)))
                                }
                            }
                        }
                        ledger.supplementEndScore(closed.endKey, score)
                        if (!sameBook && checkpoint != null) writeLedger(checkpoint, ledger.entries)
                    }
                } catch (failure: Exception) {
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    AppLogger.w("LabyrinthLedger", "结算分数未能补记到历史账本", failure)
                }
            }
        }
        if (activeMatches || lastDisplayedRecordId == recordId) {
            backfillLiveSettledScore(score)
        }
    }

    private val alphaRupeeLedger: LabyrinthAlphaRupeeLedger = LabyrinthAlphaRupeeLedger { entry ->
        ledgerRunKey?.takeUnless { restoringLedger }?.let { key ->
            saveLedger(key)
            kernelRuntime.emit(KernelDomain.RUNTIME, KernelEventKinds.LEDGER_COMMITTED, RunLedgerPayload(key, entry))
        }
    }
    private val shadowBattleRecorder = LabyrinthShadowBattleRecorder()
    @Volatile private var replayPlan: Pair<LabyrinthBattleTeamRecommendation, ReplaySelection>? = null
    @Volatile private var startedSelection: ReplaySelection? = null
    @Volatile private var failedReceipt: String? = null
    @Volatile private var finalHudUnits: Int? = null
    @Volatile private var finalHudRelics: Int? = null

    private fun recordFollowUp(action: FailureAction) {
        failedReceipt?.let { alphaRupeeLedger.recordFailureAction(it, action) }
        failedReceipt = null
    }
    @Volatile private var plannedShopImprintIsChoice: Boolean? = null
    @Volatile private var plannedShopImprintIsFestival: Boolean? = null
    private data class ActiveFrameContext(
        val sessionId: AutomationSessionId,
        val frame: CapturedFrame,
        val result: LabyrinthEntryFrameResult?,
    )
    @Volatile private var activeFrameContext: ActiveFrameContext? = null
    private val terminalIncidentCaptured = AtomicBoolean(false)
    @Volatile private var currentFrameTriggeredStop = false
    val kernelBundle = LabyrinthKernelBundle(
        kernelRuntime, object : ShopPurchaseTarget() {
            override var relicId by this@LabyrinthEntryRecognitionSession::plannedShopPurchaseRelicId
            override var startedAt by this@LabyrinthEntryRecognitionSession::plannedShopPurchaseStartedAt
            override var confirmedRelic by this@LabyrinthEntryRecognitionSession::pendingShopPurchase
        },
    )
    val encounterStack = kernelBundle.encounterStack
    private val eventDomain = kernelBundle.event
    private val recoveryDomain = kernelBundle.recovery
    private val settlementDomain = kernelBundle.settlement
    private val rewardTail = kernelBundle.reward
    private val shopDomain = kernelBundle.shop
    private val battleDomain = kernelBundle.battle
    private val mapDomain = kernelBundle.map
    private var kernelRouteCause: KernelEvent? = null
    private var kernelNodeReceipt: KernelEvent? = null
    private var kernelEventReceipt: KernelEvent? = null
    private var kernelFrameIdentity: Pair<LabyrinthEntryPageState, Long>? = null
    private var observedEquipmentLayer: LabyrinthSpecialEquipmentStage? = null
    private var equipmentLayerObservedAt = Long.MIN_VALUE
    private var equipmentLayerChangedAt = Long.MIN_VALUE
    @Volatile private var sessionPacks = CompiledEventPackSet()
    val currentEventPackSet: CompiledEventPackSet get() = sessionPacks.detachedCopy()
    private var journalSink: KernelJournalSink? = null
    private val dispatchCauses = java.util.Collections.synchronizedMap(WeakHashMap<LabyrinthEventActionPermit.Token, KernelEvent>())
    private var eventCapturedAt = 0L
    private var eventFrameGeometryValid = true

    fun eventCatalogFor(events: List<EventResource>) = eventDomain.catalogFor(events)
    fun needsUnknownOptionText() = when (eventDomain.extensionPack.unknownEventPolicy) {
        UnknownGameEventPolicy.SAFE_PARSE_OR_WAIT, UnknownGameEventPolicy.FIRST_FREE_ENABLED -> true
        else -> false
    }

    suspend fun updateEventExtensionPack(pack: KernelEventExtensionPack) = changeEventConfiguration("extension_pack_updated") {
        check(eventPackProvider == null || activeSessionId == null) { "当前任务的事件包已冻结" }
        installEventPacks(CompiledEventPackSet(pack))
        eventPlanning.invalidate("EXTENSION_PACK_UPDATED")
    }

    private fun installEventPacks(compiled: CompiledEventPackSet) {
        val snapshot = compiled.detachedCopy()
        eventDomain.install(snapshot)
        eventChoicePlanner = eventChoicePlanner?.withExtensionPack(snapshot.extensionPack, snapshot.ruleProvenance)
        sessionPacks = snapshot
    }

    private fun stopKernelSession(reason: String) {
        try {
            synchronized(kernelRuntime) {
                val previous = kernelRouteCause ?: eventDomain.currentFrame
                val cause = shopDomain.recordPendingRefreshOnStop(previous) ?: previous
                resetKernelRoute(reason)
                kernelRuntime.resetDomains()
                eventDomain.stopped(reason, cause)
            }
        } finally {
            try {
                journalSink?.let { sink ->
                    kernelRuntime.removeSink(sink)
                    journalSink = null
                    sink.close()
                }
            } finally {
                onKernelTraceStopped?.invoke(kernelRuntime.traceId)
            }
        }
    }

    private fun clearBattleCompletionSettle() {
        battleCompletionPendingSettle = false
        battleCompletionFirstNodeSelectionAt = Long.MIN_VALUE
    }

    private fun observeBattleCompletion() {
        val sourceType = nodeSession?.currentNode()?.blockType ?: currentLedgerNode()?.blockType
        if (combatContextFor(activeNodeType) != null || combatContextFor(sourceType) != null) {
            if (!battleCompletionPendingSettle) {
                battleCompletionPendingSettle = true
                battleCompletionFirstNodeSelectionAt = Long.MIN_VALUE
            }
        }
    }

    private fun observeBattleSettlementFrame(result: LabyrinthEntryFrameResult, timestampMillis: Long) {
        val page = result.observation.state
        if (page == LabyrinthEntryPageState.BATTLE_RESULT) observeBattleCompletion()
        if (!battleCompletionPendingSettle) return
        when {
            page == LabyrinthEntryPageState.RELIC_CHOICE || labyrinthIsDelayedGenericRewardPage(page) ->
                clearBattleCompletionSettle()
            page == LabyrinthEntryPageState.NODE_SELECTION -> {
                if (battleCompletionFirstNodeSelectionAt == Long.MIN_VALUE) battleCompletionFirstNodeSelectionAt = timestampMillis
                if (result.nodeClassifications.any { it.isClickable } ||
                    timestampMillis - battleCompletionFirstNodeSelectionAt >= BATTLE_COMPLETION_GRACE_MILLIS
                ) clearBattleCompletionSettle()
            }
        }
    }

    private fun clearEventCompletionSettle() {
        eventCompletionPendingSettle = false
        eventCompletionFirstNodeSelectionAt = Long.MIN_VALUE
        eventCompletionNodeSelectionFrames = 0
    }

    private fun resetKernelRoute(reason: String) {
        battleDomain.exitNestedBattleIfActive(reason, kernelRouteCause)
        encounterStack.clear(reason)
        clearBattleCompletionSettle()
        clearEventCompletionSettle()
        resetNodeSelectionSteady()
        synchronized(cursorRollbackAttemptedKeys) { cursorRollbackAttemptedKeys.clear() }
        kernelRouteCause = null
        kernelNodeReceipt = null
        kernelEventReceipt = null
        kernelFrameIdentity = null
        observedEquipmentLayer = null
        equipmentLayerObservedAt = Long.MIN_VALUE
        equipmentLayerChangedAt = Long.MIN_VALUE
    }

    private fun synchronizeKernelEncounter(page: LabyrinthEntryPageState, timestampMillis: Long) {
        val source = eventDomain.currentFrame
        val current = encounterStack.peek()
        if (current?.kind == KernelEncounterKind.BATTLE && page in setOf(
                LabyrinthEntryPageState.EVENT_CHOICE, LabyrinthEntryPageState.EVENT_ANIMATION,
                LabyrinthEntryPageState.ITEM_REWARD, LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
                LabyrinthEntryPageState.CHARACTER_JOINED, LabyrinthEntryPageState.LINK_CHOICE,
                LabyrinthEntryPageState.RELIC_CHOICE, LabyrinthEntryPageState.NODE_SELECTION,
                LabyrinthEntryPageState.SHOP, LabyrinthEntryPageState.RUN_CLEAR_RESULT,
            )) {
            battleDomain.exitNestedBattleIfActive(page.name, source)
            kernelRouteCause = battleDomain.currentCause ?: kernelRouteCause
        }
        if (page == LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE) {
            val event = encounterStack.peek()?.takeIf { it.kind == KernelEncounterKind.EVENT }
            if (event != null) {
                encounterStack.popExpected(event.id, "event_completed", kernelRouteCause ?: source)
                kernelRouteCause = encounterStack.lastTransition() ?: kernelRouteCause
            }
            clearEventCompletionSettle()
            kernelEventReceipt = null
            return
        }
        if (page == LabyrinthEntryPageState.NODE_SELECTION) {
            val event = encounterStack.peek()?.takeIf { it.kind == KernelEncounterKind.EVENT }
            if (event != null || eventCompletionPendingSettle) {
                if (event != null) {
                    eventCompletionPendingSettle = true
                }
                if (eventCompletionFirstNodeSelectionAt == Long.MIN_VALUE) {
                    eventCompletionFirstNodeSelectionAt = timestampMillis
                    eventCompletionNodeSelectionFrames = 1
                } else {
                    eventCompletionNodeSelectionFrames++
                }
                if (!labyrinthEventCompletionReady(
                        firstNodeSelectionAtMillis = eventCompletionFirstNodeSelectionAt,
                        stableFrames = eventCompletionNodeSelectionFrames,
                        nowMillis = timestampMillis,
                        settleMillis = EVENT_COMPLETION_REWARD_SETTLE_MILLIS,
                        requiredFrames = EVENT_COMPLETION_STABLE_FRAMES,
                    )
                ) {
                    return
                }
                if (event != null) {
                    encounterStack.popExpected(event.id, "event_completed", kernelRouteCause ?: source)
                    kernelRouteCause = encounterStack.lastTransition() ?: kernelRouteCause
                }
                forkReviewDirty.set(true)
                clearEventCompletionSettle()
                kernelEventReceipt = null
            }
            return
        }
        if (eventCompletionPendingSettle) {
            eventCompletionFirstNodeSelectionAt = Long.MIN_VALUE
            eventCompletionNodeSelectionFrames = 0
            if (page in setOf(
                    LabyrinthEntryPageState.CHARACTER_JOINED,
                    LabyrinthEntryPageState.ITEM_REWARD,
                    LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
                    LabyrinthEntryPageState.RELIC_CHOICE,
                    LabyrinthEntryPageState.BATTLE_CHALLENGE,
                    LabyrinthEntryPageState.BATTLE_TEAM_SELECTION,
                    LabyrinthEntryPageState.BATTLE_IN_PROGRESS,
                )
            ) {
                eventCompletionPendingSettle = false
            }
        }
        val persisted = labyrinthPersistedCurrentNode(validatedRoute)
        val battlePage = page in setOf(
            LabyrinthEntryPageState.BATTLE_CHALLENGE, LabyrinthEntryPageState.BATTLE_TEAM_SELECTION,
            LabyrinthEntryPageState.BATTLE_IN_PROGRESS, LabyrinthEntryPageState.BATTLE_FAILED,
            LabyrinthEntryPageState.BATTLE_RESULT,
        )
        val eventNode = (activeNodeType ?: persisted?.blockType) == LabyrinthNodeTypes.EVENT
        if (page != LabyrinthEntryPageState.EVENT_CHOICE && !(battlePage && eventNode)) return
        val top = encounterStack.peek()
        if (top?.kind == KernelEncounterKind.BATTLE) return
        val parent = top?.takeIf { it.kind == KernelEncounterKind.EVENT } ?: encounterStack.push(
            KernelEncounterFrame("event-${source?.eventSeq ?: timestampMillis}", KernelEncounterKind.EVENT),
            kernelRouteCause ?: source,
        ).also {
            if (kernelRouteCause != null) kernelRouteCause = encounterStack.lastTransition()
        }
        if (battlePage) {
            battleDomain.enterNestedBattle(parent.id, combatContext?.kind ?: LabyrinthCombatKind.NORMAL,
                activeNodeArea ?: persisted?.area, kernelEventReceipt ?: source)
            kernelRouteCause = battleDomain.currentCause
        }
    }

    private fun authorizeBattleAction(
        action: KernelDecision.Act, timestampMillis: Long,
        page: LabyrinthEntryPageState = _state.value.lastResult?.observation?.state ?: LabyrinthEntryPageState.UNKNOWN,
    ): KernelFrameAction.Authorization? {
        if (timestampMillis < equipmentLayerChangedAt) return null
        return battleDomain.authorizeEditorAction(
            eventDomain.currentFrame, page, timestampMillis, clock(), action,
            BattleDomainSnapshot(
                combatContext, battleRetryCount, awaitingRetryBattleAfterFailure,
                synchronized(currentBattleTeamSignatures) { currentBattleTeamSignatures.toSet() },
                synchronized(failedBattleTeamSignatures) { failedBattleTeamSignatures.toSet() },
                bossTeamMode, specialEquipmentFlowStage,
            ),
        )
    }

    private fun observeEquipmentLayer(layer: LabyrinthSpecialEquipmentStage?, capturedAt: Long): Boolean {
        // A slower detail result can finish after a fast capture has already seen the next layer.
        if (capturedAt < equipmentLayerObservedAt) {
            return capturedAt >= equipmentLayerChangedAt && layer == observedEquipmentLayer
        }
        equipmentLayerObservedAt = capturedAt
        if (layer != observedEquipmentLayer) {
            observedEquipmentLayer = layer
            equipmentLayerChangedAt = capturedAt
            battleDomain.revokeFrameAction("equipment_dialog_changed")
        }
        return true
    }

    private fun rewardProgress() = mapOf(
        "roleRound" to roleRewardRound.snapshot().phase,
        "roleRewardLocked" to lockedRoleRewardDecision?.characterId.orEmpty(),
        "roleRewardCommitAttempts" to roleRewardCommitAttempts.toString(),
        "relicChoiceCommitted" to relicChoiceCommitted.toString(),
        "characterAcquisitionClicks" to characterAcquisitionClicks.toString(),
        "selectedFreeRoles" to eventFreeRoleSelectedCharacterIds.size.toString(),
    )

    private fun authorizeMapAction(
        kind: MapActionKind, label: String, timestampMillis: Long,
        target: Long? = null, rect: EntryPixelRect? = null, direction: LabyrinthMapScanDirection? = null,
    ): KernelFrameAction.Authorization? {
        var source = eventDomain.currentFrame
        val page = _state.value.lastResult?.observation?.state ?: LabyrinthEntryPageState.NODE_SELECTION
        if (encounterStack.peek() == null && kind != MapActionKind.ORPHAN_DISMISS) {
            encounterStack.push(KernelEncounterFrame(
                "map-${source?.eventSeq ?: timestampMillis}", KernelEncounterKind.MAP,
            ), kernelRouteCause ?: source)
            source = encounterStack.lastTransition() ?: source
        }
        val pending = pendingNodeTransition
        return mapDomain.authorizeRouteAction(source, page, timestampMillis, clock(),
            KernelDecision.Act(kind.name, label, target?.toString(), rect),
            pending?.let {
                KernelNodeTransition(
                    it.blockId, it.blockType, it.dispatchedAtMillis, it.dispatchedAtMillis,
                    it.confirmationDispatchedAtMillis, it.confirmationAttempts,
                    encounterStack.peek()?.takeIf { frame -> frame.kind == KernelEncounterKind.MAP }?.id,
                )
            },
            pendingNodeClickStableFrames, moveConfirmation.stableFrames, nodeScrollAttempts,
            nodeRecoveryNudgeCount, direction,
        )
    }

    private fun launchRouteInput(
        authorization: KernelFrameAction.Authorization,
        nodePermit: LabyrinthNodeActionEvidence.Token? = null,
        onSuppressed: () -> Unit = {},
        block: suspend () -> Unit,
    ) = launchKernelInput(authorization.permit, nodePermit = nodePermit, onSuppressed = {
        authorization.receipt("SUPPRESSED")
        onSuppressed()
    }) {
        authorization.dispatch()
        block()
    }

    private fun recordRouteReceipt(
        authorization: KernelFrameAction.Authorization, result: AutomationActionResult, nodeTransition: Boolean,
    ) {
        val receipt = authorization.receipt(result.javaClass.simpleName) ?: return
        kernelRouteCause = receipt
        if (nodeTransition && result is AutomationActionResult.Executed) kernelNodeReceipt = receipt
    }

    private fun revokeDomainInput(reason: String) {
        mapDomain.revokeFrameAction(reason)
        battleDomain.revokeFrameAction(reason)
        rewardTail.revokeFrameAction(reason)
        shopDomain.revoke(reason)
        settlementDomain.invalidateTap(reason)
        recoveryDomain.invalidateReturnTitle(reason)
    }

    suspend fun registerKernelHook(hook: KernelEventHook) = changeEventConfiguration("hook_registered") {
        kernelRuntime.registerHook(hook)
    }

    suspend fun unregisterKernelHook(id: String) = changeEventConfiguration("hook_unregistered") {
        kernelRuntime.unregisterHook(id)
    }

    private suspend fun changeEventConfiguration(reason: String, change: () -> Unit) =
        withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
            synchronized(this@LabyrinthEntryRecognitionSession) {
                change()
                invalidateEventPermission(reason)
                revokeDomainInput(reason)
            }
        }

    private fun invalidateEventPermission(reason: String) {
        eventActionPermit.clear()
        eventDomain.revoke(reason)
    }

    private data class QueuedFrame(
        val sessionId: AutomationSessionId,
        val processor: (CapturedFrame) -> LabyrinthEntryFrameResult,
        val frame: CapturedFrame,
    )

    private val mutex = Mutex()
    private val persistenceMutex = Mutex()
    private val balancedMode = fastProcessorFactory != null
    private val actionScope = actionScope?.let {
        if (balancedMode) CoroutineScope(it.coroutineContext + LabyrinthFourThreadRuntime.controlDispatcher) else it
    } ?: CoroutineScope(SupervisorJob() +
        if (balancedMode) LabyrinthFourThreadRuntime.controlDispatcher else Dispatchers.Default)
    private val lifecycleEpoch = AtomicLong()
    private val manualPauseRequested = AtomicBoolean(false)
    private var manualResume: ManualResume? = null

    private class ManualResume(val startedAt: Long) {
        var candidate: LabyrinthEntryPageState? = null
        var firstSeenAt = Long.MIN_VALUE
    }
    private var balancedPipeline: LabyrinthBalancedFramePipeline<CapturedFrame>? = null
    private fun closeFramePipeline() {
        com.landosol.toolbox.labyrinth.vision.DesktopChineseRoleNameOcr.clearWakeup(activeOcrWakeupToken)
        activeOcrWakeupToken = 0L
        balancedPipeline?.close()
        balancedPipeline = null
    }

    private val diagnosticLane = LabyrinthBalancedDiagnosticLane(this.actionScope, ::publishBalancedDiagnostics)
    private data class RolePlanningRequestKey(
        val role: LabyrinthBalancedRolePlanningKey,
        val planningFingerprint: String?,
        val blockPolicyKey: String,
    )
    private val rolePlanning = LabyrinthBalancedPlanningSlot<RolePlanningRequestKey, LabyrinthRoleRewardChoiceDecision>(
        this.actionScope, clock, ::publishBalancedDiagnostics,
    )
    private val shopPlanning = LabyrinthBalancedPlanningSlot<List<Any?>, LabyrinthShopDecision>(
        this.actionScope, clock, ::publishBalancedDiagnostics,
    )
    private val freeRoleRosterSearch = LabyrinthBattleRosterSearch()
    private var freeRoleScrollCount = 0
    private enum class FreeRoleScanPhase { SEARCH, RETURN_TO_FALLBACK, COMPLETE }
    private var freeRoleScanPhase = FreeRoleScanPhase.SEARCH
    private var bestBlockedFreeRole: LabyrinthBattleCharacterMatch? = null
    private val freeRolePlanning = LabyrinthBalancedPlanningSlot<List<Any?>, LabyrinthRoleRewardChoiceDecision>(this.actionScope, clock, ::publishBalancedDiagnostics)
    private val eventPlanning = LabyrinthEventPlanningLane(this.actionScope, clock, ::publishBalancedDiagnostics)
    private val eventActionPermit = LabyrinthEventActionPermit()
    private val nodeActionEvidence = LabyrinthNodeActionEvidence()
    private var nodeEvidenceFrameWidth = 0
    private var nodeEvidenceFrameHeight = 0
    private val battlePlanning = LabyrinthBalancedPlanningSlot<List<Any?>, LabyrinthBalancedBattlePlanningOutput>(this.actionScope, clock, ::publishBalancedDiagnostics)
    private val battleRetryPlanning = LabyrinthBalancedPlanningSlot<List<Any?>, LabyrinthBalancedBattlePlanningOutput>(this.actionScope, clock, ::publishBalancedDiagnostics)
    private var latestFastObservation: LabyrinthFastFrameObservation? = null
    private var balancedSceneEpoch = 0L
    private var balancedPositivePage: LabyrinthEntryPageState? = null
    private var balancedPendingPositivePage: LabyrinthEntryPageState? = null
    private var balancedPendingPositiveAt = Long.MIN_VALUE
    private var balancedPendingPositiveSequence = Long.MIN_VALUE
    private var refreshModalChangedAt = Long.MIN_VALUE
    private var balancedDetailEpoch = Long.MIN_VALUE
    private var balancedDetailCapturedAt: Long? = null
    private var balancedRequiredCapturedAfter = Long.MIN_VALUE
    private var balancedDetailWidth = 0
    private var balancedDetailHeight = 0
    private var balancedDetailSequence: Long? = null
    private var balancedFastCount = 0L
    private var balancedDetailDiscards = 0L
    private var balancedStaleActionBlocks = 0L
    private val actionInFlight = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private var runScoreCollector = LabyrinthRunScoreCollector()
    private var runStartedAt = 0L
    private var startedMidRun = false

    /**
     * Frames observed before this time belong to a channel SDK login dialog that the accessibility
     * poll owns. Without the hold the entry planner reads such a dialog as an UNKNOWN
     * pre-announcement frame and keeps tapping (950,930) outside it (2026-10-05 九游 debug bundle,
     * 2026-10-12 diag), and the session-block path's 返回标题 point (961,739) can land on it.
     */
    @Volatile
    private var channelPromptVisibleUntil = Long.MIN_VALUE

    @Volatile
    private var channelPromptMessage: String? = null
    private val frameQueueMetrics = FrameQueueMetrics()
    private var lastNodeScanHoldReason: String? = null
    private var nodeScanFrameTimestampMillis: Long? = null
    private var lastNodeScanQueryTimestampMillis: Long? = null
    private val roleRewardRound = rewardTail.roleRewardRound
    private val roleDecisionPublishLock = Any()
    private val roleDecisionGeneration = AtomicLong()
    private val discardedRoleDecisions = AtomicLong()
    @Volatile private var lockedRoleRewardDecision: LabyrinthRoleRewardChoiceDecision.Select? = null
    @Volatile private var bossSwitchRecoveryPending = false
    @Volatile private var lastBossTabDiagnostic: LabyrinthBossTabDiagnostic? = null
    private val queuedFrame = AtomicReference<QueuedFrame?>(null)
    private val frameWorkerRunning = AtomicBoolean(false)
    private val actionPlannerLock = Any()
    private val nodeActionPlanner = LabyrinthNodeActionPlanner()
    private val overlayBuilder = LabyrinthSessionOverlayBuilder(nodeActionPlanner) { nodeSession?.getLastMatchResult() }
    private val nodeViewportScanner = LabyrinthNodeViewportScanner()
    private val sessionBlockClassifier = SessionBlockClassifier()
    private val _state = MutableStateFlow(LabyrinthEntryRecognitionSessionState())
    val state: StateFlow<LabyrinthEntryRecognitionSessionState> = _state.asStateFlow()

    /**
     * Supplies the frame processor with route-aware search bounds without letting the vision layer
     * read mutable session internals directly. A missing viewport fit deliberately keeps the full
     * scan so the first reliable topology fit can be established instead of inventing coordinates.
     */
    /**
     * The map scan is only worth running once a route session can consume it. The first map frame
     * after entry only starts asynchronous route/template loading and returns; scanning it burns
     * the whole 16-anchor full sweep for nothing.
     */
    fun nodeScanRequested(): Boolean {
        val context = LabyrinthBalancedVisionContext.current()
        if (context != null) return context.nodeScanRequested
        return nodeSession != null
    }

    /**
     * Whether the next node-page frame's classifications would be consumed. Mirrors the two early
     * returns at the top of [handleNodeSelectionFrame]; see [labyrinthNodeScanConsumable].
     *
     * The pending-transition check deliberately counts the frame being decided as one more
     * node-page frame, so the retry guard in [labyrinthKeepsPendingNodeTransition] still lets the
     * second post-timeout frame through to be scanned and to expire the transition.
     */
    fun nodeScanConsumable(): Boolean {
        val context = LabyrinthBalancedVisionContext.current()
        if (context != null) {
            LabyrinthBalancedVisionContext.markNodeScanQuery()
            return context.nodeScanConsumable
        }
        return nodeScanConsumableAt(nodeScanFrameTimestampMillis ?: clock())
    }

    internal fun nodeScanConsumableAt(now: Long): Boolean = peekNodeScanConsumableAt(now, record = true)

    private fun peekNodeScanConsumableAt(now: Long, record: Boolean = false): Boolean {
        if (record) lastNodeScanQueryTimestampMillis = now
        val lastAction = lastPostEntryActionAt
        val settleRemaining = if (lastAction == Long.MIN_VALUE) {
            0L
        } else {
            NODE_MAP_SETTLE_AFTER_POST_ACTION_MILLIS - (now - lastAction)
        }
        val eventSettleRemaining = if (!eventCompletionPendingSettle) {
            0L
        } else if (eventCompletionFirstNodeSelectionAt == Long.MIN_VALUE) {
            EVENT_COMPLETION_REWARD_SETTLE_MILLIS
        } else if (!labyrinthEventCompletionReady(
                firstNodeSelectionAtMillis = eventCompletionFirstNodeSelectionAt,
                stableFrames = eventCompletionNodeSelectionFrames,
                nowMillis = now,
                settleMillis = EVENT_COMPLETION_REWARD_SETTLE_MILLIS,
                requiredFrames = EVENT_COMPLETION_STABLE_FRAMES,
            )
        ) {
            (EVENT_COMPLETION_REWARD_SETTLE_MILLIS - (now - eventCompletionFirstNodeSelectionAt)).coerceAtLeast(1L)
        } else {
            0L
        }
        val effectiveSettleRemaining = maxOf(settleRemaining, eventSettleRemaining)
        val pending = pendingNodeTransition
        val pendingHeld = pending != null && labyrinthKeepsPendingNodeTransition(
            elapsedMillis = now - (pending.confirmationDispatchedAtMillis ?: pending.dispatchedAtMillis),
            timeoutMillis = if (pending.confirmationDispatchedAtMillis == null) {
                NODE_MOVE_CONFIRMATION_APPEAR_TIMEOUT_MILLIS
            } else {
                NODE_ENTRY_CONFIRMATION_TIMEOUT_MILLIS
            },
            nodeSelectionFramesSinceAction = pending.nodeSelectionFramesSinceAction + 1,
        )
        val dryRun = _state.value.dryRun
        val acquisitionHeld = !dryRun && relicChoiceCommitted && pendingRelicSelection != null
        val verificationHeld = !dryRun && relicStackLedger.peekWaitingForMap(now)
        if (record) lastNodeScanHoldReason = when {
            eventSettleRemaining > 0L && eventSettleRemaining >= settleRemaining -> "EVENT_REWARD_SETTLE"
            settleRemaining > 0L -> "MAP_SETTLE"
            pendingHeld -> "PENDING_NODE_TRANSITION"
            acquisitionHeld -> "RELIC_ACQUISITION"
            verificationHeld -> "RELIC_MAP_VERIFICATION"
            else -> null
        }
        return labyrinthNodeScanConsumable(
            settleRemainingMillis = effectiveSettleRemaining,
            pendingTransitionHeld = pendingHeld,
            relicAcquisitionHeld = acquisitionHeld,
            relicVerificationHeld = verificationHeld,
        )
    }

    /**
     * Roles this run has acquired, as canonical ids — the only roles a team page can show.
     *
     * Empty when the run has not established a roster yet, which the matcher reads as "no
     * restriction" rather than "no candidates".
     */
    fun rosterCharacterIds(): Set<String> = _state.value.joinedCharacters
        .map(LabyrinthJoinedCharacter::characterId)
        .toSet()

    fun committedBossCharacterIds(): Set<String> =
        synchronized(committedBattleCharacterIds) { committedBattleCharacterIds.toSet() }

    fun allowInitial1088GeometryRefinement(): Boolean = initial1088RefinementContext().allowed

    private fun initial1088RefinementContext(): LabyrinthInitial1088RefinementContext {
        val routeState = nodeSession?.getState()
        val route = validatedRoute
        val persisted = labyrinthPersistedCurrentNode(route) ?: routeState?.currentNodeId?.let { id ->
            route?.nodes?.firstOrNull { it.blockId == id }
        }
        val retained = entryPhaseComplete && initial1088HandoffEvidence.retained(clock())
        val acceptedStart = initialStartExecuted && (!entryPhaseComplete || retained)
        val transition = pendingNodeTransition != null || confirmedNodeEntryReceipt != null
        val rejection = labyrinthInitial1088RefinementBlockReason(routeState, persisted, transition,
            activeNodeType, shopChoiceImprintRolePending, acceptedStart)
        val reason = rejection ?: when {
            acceptedStart && retained -> "SUCCESSFUL_START_RETAINED_OVER_HANDOFF"
            acceptedStart -> "SUCCESSFUL_START"
            labyrinthPersistedCurrentNode(route) != null -> "PERSISTED_FIRST_START"
            route?.currentBlockId == null && routeState != null -> "ROUTE_START_DEFAULT_NOT_OBSERVED"
            else -> "CONFIRMED_ROUTE_FIRST_START"
        }
        return LabyrinthInitial1088RefinementContext(
            allowed = rejection == null, reason = reason,
            freshStartExecuted = initialStartExecuted, retainedHandoffStart = retained,
            entryPhaseComplete = entryPhaseComplete,
            initializationState = when {
                nodeInitFailedReason != null -> "FAILED"
                nodeSession != null -> "RESULT_READY"
                nodeInitStarted.get() -> "STARTED_NO_RESULT"
                else -> "NOT_STARTED"
            },
            routeArea = routeState?.currentArea, currentNodeId = routeState?.currentNodeId,
            visitedCount = routeState?.visitedNodes?.size ?: 0, persistedNodeId = route?.currentBlockId,
            activeNodeType = activeNodeType, transitionPending = transition,
            imprintPending = shopChoiceImprintRolePending,
        )
    }

    fun currentNodeSearchHint(): NodeSearchHint? {
        val session = nodeSession ?: return null
        val target = session.currentRouteTarget() ?: return null
        val expectedCenterX = nodeViewportScanner.expectedScreenCenterX(target.column)?.toInt()
        return NodeSearchHint(
            targetBlockId = target.blockId,
            expectedCenterX = expectedCenterX,
            expectedTypes = session.searchTypesNearTarget(target),
            reachableColumns = (target.column - 1).coerceAtLeast(1)..(target.column + 1),
            matchedTargetBlockId = session.matchedRouteTargetId(),
        )
    }

    @Volatile
    private var activeSessionId: AutomationSessionId? = null
    @Volatile
    private var activeRunAccountId: Long? = null
    @Volatile private var activeAccountBlockPolicy: LabyrinthAccountBlockPolicy = LabyrinthAccountBlockPolicy.EMPTY

    private fun unbindRunAccount() {
        activeRunAccountId = null
        activeAccountBlockPolicy = LabyrinthAccountBlockPolicy.EMPTY
    }

    private fun policyIsCurrent(sessionId: AutomationSessionId, policy: LabyrinthAccountBlockPolicy) =
        activeSessionId == sessionId && activeAccountBlockPolicy === policy && !stopRequested.get()

    private var lease: CaptureFrameConsumerLease? = null
    private var firstFrameWatchdog: Job? = null
    private var lastProcessedAt = Long.MIN_VALUE
    private var actionPlanner: LabyrinthEntryActionPlanner? = null
    @Volatile
    private var validatedRoute: LabyrinthRouteJson? = null
    private val openingStateReset = AtomicBoolean(false)
    @Volatile
    private var lastPersistedObservationSignature: String? = null
    @Volatile
    private var lastBattleTeamRecommendationKey: Pair<String, BattleModelInputs>? = null
    @Volatile
    private var lastBattleTeamRecommendationLog: String? = null
    @Volatile
    private var lastBattleTeamSelectionPlanLog: String? = null
    @Volatile
    private var lastBattleTeamExecutionKey: String? = null
    @Volatile
    private var battleTeamExecutionAttempts = 0
    private data class BattleTeamMembership(val bossTeamIndex: Int?, val count: Int, val ids: Set<String>?)
    private data class PendingBattleCharacterToggle(
        val step: LabyrinthBattleTeamExecutionStep,
        val executedAt: Long,
        val membershipBefore: BattleTeamMembership?,
    )

    private var battleTeamMembership: BattleTeamMembership? = null
    private val battleCharacterToggleAttempts = mutableMapOf<String, Int>()
    private val unexpectedBattleCharacterIds = mutableSetOf<String>()
    @Volatile
    private var pendingBattleCharacterToggle: PendingBattleCharacterToggle? = null
    @Volatile
    private var missingBattleRosterIds = emptySet<String>()
    private var unresponsiveTeamCharacterIds = emptySet<String>()
    private val unavailableBattleCharacterIds get() = missingBattleRosterIds + unresponsiveTeamCharacterIds
    /** 本局最近一次非空角色池；新局或会话停止时清空，防止空快照偶发覆盖导致编队误判缺人。 */
    @Volatile
    private var lastKnownJoinedCharacters: List<LabyrinthJoinedCharacter> = emptyList()
    @Volatile
    private var battleTeamScrollActions = 0
    private val battleRosterSearch = LabyrinthBattleRosterSearch()
    /** Attribute tabs already scanned to the end for the current set of still-missing roles. */
    private val exhaustedBattleRosterFilters = linkedSetOf<com.landosol.toolbox.labyrinth.vision.LabyrinthBattleElementFilter>()
    private var exhaustedBattleRosterFiltersKey: String? = null
    @Volatile
    private var lastBattleTeamActionAt = Long.MIN_VALUE
    /**
     * 会话级动作节流：本会话**任意**两次点击之间强制 [BATTLE_TEAM_ACTION_INTERVAL_MILLIS]。
     *
     * 「特别装备」流程与编组/开战路径各有自己的执行跟踪，但游戏只有一个输入口。两者各持一个时间戳时，
     * 弹窗「取消」刚点完 0.76s，编组路径只看到自己的旧时间戳就派发「战斗开始」，被关闭动画吃掉；
     * 所以这两个流程共用这一个时间戳：任一方派发点击都盖上它，任一方派发前都要等它过期。
     */
    @Volatile
    private var lastSessionActionAt = Long.MIN_VALUE
    /**
     * 「编组页动作已经派发、画面却还没有推进」这一件事的全部状态：START_BATTLE 与 NEXT_BOSS_TEAM
     * 共用同一处记账（不回滚在各处各打一块补丁）。
     *
     * 开战等待可信离页，Boss 切队等待目标页签稳定回显。超出确认时限后回收动作并重新规划。
     * 连续未确认超过 [MAX_BATTLE_TEAM_ACTION_UNCONFIRMED] 次后停机。
     */
    private data class PendingBattleTeamAction(
        val kind: LabyrinthBattleTeamExecutionKind,
        val label: String,
        val confirmedTeamIds: List<String>,
        val signature: String,
        val dispatchedAt: Long,
        /**
         * 派发这一刻之前 [lastNormalBattleTeamSignature] 的值（只有 START_BATTLE 会带）。
         *
         * 「派发后画面没推进」说明这一下没被游戏收下：回收把记忆还原成这个当次捕获的原值，也就是
         * **最近一次派发之前**的值。重试链上的每一次派发都按同一规则重新捕获，因此它不等同于
         * 「最近一场真正开起来的战斗」的编组。
         */
        val previousNormalTeamSignature: String? = null,
        val switchReceipt: LabyrinthBossTabReceipt? = null,
        val policy: LabyrinthAccountBlockPolicy = LabyrinthAccountBlockPolicy.EMPTY,
    )

    @Volatile
    private var pendingBattleTeamAction: PendingBattleTeamAction? = null
    /** 连续多少次「编组页动作派发后画面没动」；画面前进一次或整页重来即清零。 */
    @Volatile
    private var battleTeamActionUnconfirmedAttempts = 0
    /**
     * 超限停机已经申请、但还没落定的停机文案（非空即表示申请中）。
     *
     * 停机走动作协程（[finishFromPlanner] → `launchGuardedAction`），单动作锁被占的那一帧申请会被
     * 静默丢掉；所以申请之后每帧都要再要一次，直到运行真的停住（与既有 5 分钟战斗等待超时的写法一致）。
     */
    @Volatile
    private var battleTeamActionStopReason: String? = null
    /**
     * 编组页自己的停滞计时戳。
     *
     * [handlePostEntryPage] 走到编组页就 return，通用的 120 秒停滞看门狗对这个页面永远不可达
     * （[LabyrinthPostEntryTapPlan] 里 BATTLE_TEAM_SELECTION 是显式 null），所以本页必须自己记账。
     */
    @Volatile
    private var battleTeamPageStallSince = Long.MIN_VALUE
    @Volatile
    private var battleTeamForegroundPausedAt = Long.MIN_VALUE
    /**
     * 「特别装备」自动穿戴的本轮状态（纯状态机见 [labyrinthSpecialEquipmentDecision]）。
     *
     * **刻意不放进 [resetBattleTeamExecutionTracking]**：那个函数会在「页面状态变成编组页」时被调用
     * （`handlePostEntryPage` 里进入 BATTLE_TEAM_SELECTION 的那一支），而弹窗开合本身就会让页面
     * 状态抖动，放进去会让本轮标记被抖掉、流程半途重来。这里的标记只在「稳定地离开编组页」时清零。
     */
    @Volatile
    private var specialEquipmentFlowStage = LabyrinthSpecialEquipmentFlowStage.INACTIVE
    @Volatile
    private var specialEquipmentStepAttempts = 0
    @Volatile
    private var specialEquipmentStepStartedAt = Long.MIN_VALUE
    /** 本轮是否真的看到过弹窗（stage 非空）；决定「弹窗刚关」这一帧要不要让给关闭动画。 */
    @Volatile
    private var specialEquipmentDialogObserved = false
    /**
     * 「特别装备弹窗刚关闭」这一帧已经交给编组路径、但还没被让掉。
     *
     * 弹窗关闭动画期间点在「战斗开始」上会被游戏吞掉，所以关闭后的第一帧只让一帧：
     * 由 [handleBattleTeamSelectionExecution] 消费，消费的那一帧不派发任何编组/开战点击。
     */
    @Volatile
    private var specialEquipmentModalCloseSettlePending = false
    /** 连续多少帧落在非编组页（UNKNOWN 不累计）；达到 [SPECIAL_EQUIPMENT_LEAVE_STABLE_FRAMES] 才算离开。 */
    @Volatile
    private var specialEquipmentAwayFrames = 0
    /**
     * 一次已经决定、但还没派发出去的超限逃生点击。
     *
     * [dialogStage] 是决定这一下时开着的那层弹窗：一个「取消」只对它那一层有效。等会话动作间隔的这几帧
     * 里画面可能已经换层（弹窗2 在「自动装备」之后才出现），那时同一个「取消」矩形指向的是另一层的
     * 按钮，照着重放就会关掉别的弹窗、把原来那层留在屏幕上。
     */
    private data class PendingSpecialEquipmentEscape(
        val tap: LabyrinthSpecialEquipmentTap,
        val dialogStage: LabyrinthSpecialEquipmentStage,
    )

    /**
     * 超限逃生那次「取消」已经决定、但还没派发出去时的待办。
     *
     * 决策只在「超限的那一帧」带 tap，而 stage 那时已经推进到 DONE，后续帧的 DONE 决策不再带 tap；
     * 没有这个待办字段，逃生点击会被动作间隔或帧序吞掉：表现为「只被决定、从未点击」。
     * 待办本身也有窗口（[specialEquipmentEscapeDeadline]）：窗口内始终派发不出去就放弃这次点击，
     * 由「本轮已结束但弹窗仍开着」的分支停机并保留诊断。
     */
    @Volatile
    private var specialEquipmentPendingEscape: PendingSpecialEquipmentEscape? = null
    /**
     * 逃生已经用掉的弹窗层：那一层上的「取消」已经派发过，或者等它派发的窗口已经超期。
     *
     * 同一层持续可见时只点一次。另一层出现后，重新露出的弹窗可在本轮总预算内再取消一次。
     */
    private val specialEquipmentEscapeSpentStages = linkedSetOf<LabyrinthSpecialEquipmentStage>()
    private var specialEquipmentEscapeLastLayer: LabyrinthSpecialEquipmentStage? = null
    private var specialEquipmentEscapeTaps = 0
    /** 本步上一次真正派发点击的时刻（重试节奏用）；本步还没派发过时是 [Long.MIN_VALUE]。 */
    @Volatile
    private var specialEquipmentStepLastDispatchAt = Long.MIN_VALUE
    /** 逃生点击派发后的等弹窗关闭上限；超期仍未关就停机并保留诊断。 */
    @Volatile
    private var specialEquipmentEscapeDeadline = Long.MIN_VALUE
    /** 超限/放弃时的诊断原文：后续帧不得用「本轮已结束，继续编组与开战」把它覆盖掉。 */
    @Volatile
    private var specialEquipmentDiagnostic: String? = null
    /**
     * 「装备确定」两态判定的连续同类证据计数（跨帧稳定）：单帧（尤其是弹窗切换的过渡帧）不下结论。
     * 由 [labyrinthSpecialEquipmentEquipEvidenceStreak] 每帧推进，`confirmedEnabled` 才交给决策。
     */
    @Volatile
    private var specialEquipmentEquipEvidence = LabyrinthSpecialEquipmentEquipEvidenceStreak()
    /**
     * 本轮是不是**放弃**收尾（超限、或入口缺失跳过）。
     *
     * 它只影响停机文案：既可能因为「超限放弃 + 弹窗没关」停机，也可能因为「本轮已正常结束 + 弹窗
     * 又被打开」停机，两者不能共用一句「已放弃本轮」。
     */
    @Volatile
    private var specialEquipmentAbandoned = false
    /**
     * 本轮武装时所在的队伍页签（非「Boss 多队编组页的页签」一律为 null）。
     *
     * Boss 多队编组页上的每个页签是一支独立的队伍，所以页签是「一轮」的身份之一：页签一变，上一个
     * 页签的结束标记不属于当前队伍，必须重新武装，否则队伍2 会沿用队伍1 的标记而永不穿戴。
     */
    @Volatile
    private var specialEquipmentRoundBossTeamIndex: Int? = null
    private val committedBattleCharacterIds = linkedSetOf<String>()
    /** Teams actually committed during the current combat attempt, grouped by team signature. */
    private val currentBattleTeamSignatures = linkedSetOf<String>()
    /**
     * 上一场**普通**关卡的编组签名（[labyrinthBattleTeamSignature]）。
     *
     * 只有普通关卡的 START_BATTLE 会把它更新为本场编组；EX / Boss 的战斗不会改变它（回收时写回的只是
     * 当次捕获的原值）。刻意不放进 [resetBattleTeamExecutionTracking] 与单场重置：它是跨战斗的记忆，
     * 本轮普通关卡若与它完全相同就跳过特别装备流程。
     */
    @Volatile
    private var lastNormalBattleTeamSignature: String? = null
    /** Exact team signatures observed in failed attempts for this node. Never submit them again. */
    private val failedBattleTeamSignatures = linkedSetOf<String>()
    @Volatile
    private var battleRetryCount = 0
    @Volatile
    private var battleRelicReviveConsumed = false
    private fun hasRelic50002(
        relicIds: Set<Int> = (_state.value.observedRelics.map { it.relicId } + relicStackLedger.ownedRelicIds())
            .mapNotNull(String::toIntOrNull).toSet(),
    ): Boolean {
        if (50002 in relicIds) return true
        val route = validatedRoute ?: return false
        return route.guildId == 2 &&
            LabyrinthOpeningRelicCatalog.ADDITIONAL_RELIC_NODE_ID in route.openingRelics?.enhanceNodeIds.orEmpty()
    }
    private fun canTriggerRelic50002Revive() = labyrinthCanTriggerRevive(combatContext?.kind,
        battleRelicReviveConsumed, hasRelic50002())
    /** True from a successful "重新挑战" tap until the next battle attempt actually starts. */
    private var awaitingRetryBattleAfterFailure = false
    private var bossEditorTeamIndex: Int? = null
    private var pendingBossTeamAdvance: Pair<Int, List<String>>? = null
    private var bossEditorBlocked = false
    private var bossEditorPreparationStage = LabyrinthBossEditorPreparationStage.INACTIVE
    internal data class ConfirmedBossTab(val policy: LabyrinthAccountBlockPolicy, val members: List<String>)
    private val confirmedBossTabs = mutableMapOf<Int, ConfirmedBossTab>()
    private var preparedBossFirstTeamIds: List<String> = emptyList()
    /** Chosen safe team count for the current Boss multi-team attempt; 1/2 teams leave later tabs empty. */
    private var bossMultiTeamTargetCount: Int? = null
    private var plannedBossModelTeams: List<List<String>> = emptyList()
    private var plannedBossModelAssessment: BattleModelAssessment? = null
    private var configuredBossTeamMode: LabyrinthBossTeamMode = LabyrinthBossTeamMode.MULTI_TEAM
    /** User-configured opening picks per guild; empty means every guild keeps its shipped plan. */
    private var configuredOpeningRosters: Map<Int, List<List<String>>> = emptyMap()
    /** Names for ids an override may reference, so opening progress messages stay readable. */
    private var roleDisplayNames: Map<String, String> = emptyMap()
    private var bossTeamMode: LabyrinthBossTeamMode = LabyrinthBossTeamMode.MULTI_TEAM
    private var preferPureBossDamageSystem: Boolean = true
    /** Immutable user settings captured at start; saving during a run applies to the next run. */
    private var battleStrategySettingsSnapshot = LabyrinthStrategySettings()
    private val battleFormationState = LabyrinthBattleFormationState()
    private val currentNormalTeamHoldPlanner = LabyrinthBattleTeamSelectionPlanner(emptyMap())
    private var battleFormationExhaustedReason: String? = null
    /**
     * 启动时抓取的设置快照，只用来回答「本次战斗的关卡类型要不要自动穿戴特别装备」：
     * 运行中保存新配置不改变本轮，只影响下一次启动。
     */
    private var specialEquipmentSettings: LabyrinthStrategySettings? = null
    /**
     * 本次启动的识别节拍，来自设置快照的 `responseIntervalMillis`；运行中保存只影响下一次启动。
     *
     * 与 [FRAME_INTERVAL_MILLIS] 的关系：后者是上游默认值，这里在 [start] 里用它做初值，
     * 快照存在时被覆盖。采集每 300 ms 一帧，所以只有 300（每帧）与 500/600（每 2 帧）
     * 两档真实生效。
     */
    private var responseIntervalMillis: Long = FRAME_INTERVAL_MILLIS
    private var singleBossFallbackToMultiAfterThreeFailures: Boolean = false
    private var singleBossRetryCountBeforeMulti: Int = 2
    private var pendingSingleBossFallbackToMulti: Boolean = false
    /**
     * True once the single-team Boss attempts were exhausted and the editor was switched to the
     * temporary multi-team mode. Every team recommendation for this Boss then uses the relaxed
     * vanguard gate; otherwise a roster with one real tank silently plans one team again.
     */
    private var bossFallbackMultiTeamActive: Boolean = false
    private var rerollAfterThreeBattleFailures: Boolean = false
    /** Batch-assigned identity of the current run; null when started interactively. */
    @Volatile
    private var currentRunId: String? = null
    /** Set by the terminal paths before stop() so stop() can publish the right event. */
    @Volatile
    private var pendingTerminalOutcome: LabyrinthRunTerminalOutcome? = null
    @Volatile
    private var lastObservedPageState: LabyrinthEntryPageState? = null
    @Volatile
    private var pendingAcquiredCharacterId: String? = null
    /**
     * Role rewards can be selected in a batch and only materialize as CHARACTER_JOINED popups
     * after every selection has finished. Keep every selected id until its joined popup is
     * positively observed; the public single id remains only a compact diagnostic head.
     */
    private val pendingAcquiredCharacterIds = linkedSetOf<String>()
    @Volatile
    var skipRoleRewardJoinedRecognition: Boolean = false
        private set
    @Volatile
    private var skippedRoleRewardJoinedRemaining: Int = 0
    private var roleRewardDecisionCacheKey: String? = null
    /** Controls every custom event path; false preserves the pre-customization event flow. */
    var eventCustomizationEnabledSnapshot: Boolean = false
        private set
    /** The same immutable start snapshot used by the event planner and title resolver. */
    var eventChoiceOverridesSnapshot: Map<String, String> = emptyMap()
        private set
    @Volatile
    private var pendingShopPurchase: LabyrinthRelicMatch? = null
    @Volatile
    private var plannedShopPurchaseRelicId: String? = null
    @Volatile
    private var plannedShopPurchaseStartedAt = Long.MIN_VALUE
    private val shopChoiceImprintRolePending get() = shopDomain.choiceImprintRolePending
    private val shopScan get() = shopDomain.shopScan
    @Volatile private var lastPublishedShopPathBTarget: Pair<String, String>? = null
    @Volatile var shopEvidenceVersion: Long = 0
        private set
    @Volatile private var shopRequiredCapturedAfter = Long.MIN_VALUE
    private var observedShopIdentityVersion = Long.MIN_VALUE
    @Volatile
    private var pendingRelicSelection: LabyrinthRelicMatch? = null
    @Volatile
    private var relicChoiceCommitted = false
    /** When [relicChoiceCommitted] was last set, for the lost-tap retry (see [labyrinthSelectionCommitExpired]). */
    private var relicChoiceCommittedAt = Long.MIN_VALUE
    /** How many times a lost relic tap has already been retried this round. */
    private var relicChoiceCommitAttempts = 0
    private val relicAcquisitionGate = LabyrinthRelicAcquisitionGate()
    @Volatile
    private var eventChoiceCommitted = false
    private var eventChoiceCommittedAt = Long.MIN_VALUE
    @Volatile private var eventOcrSubmittedAt = Long.MIN_VALUE
    private var eventChoiceCommitAttempts = 0
    /** The choice whose tap is currently being waited on, so a refusal can be attributed to it. */
    private var eventChoiceCommittedChoiceId: String? = null
    /** Choices tapped on this event visit that left the page unchanged; see the planner's KDoc. */
    private val eventChoiceRejectedIds = linkedSetOf<String>()
    @Volatile
    private var eventCompletionPendingSettle = false
    @Volatile
    private var eventCompletionFirstNodeSelectionAt = Long.MIN_VALUE
    @Volatile
    private var eventCompletionNodeSelectionFrames = 0
    private val cursorRollbackAttemptedKeys = mutableSetOf<Pair<Int, Long>>()
    private var relicFocusMark by shopDomain::focusMark
    /** Latest game-visible "当前：N" values. These override history-derived stacks when known. */
    private var relicStackLedger = LabyrinthRelicStackLedger()
    private val relicIdentityGate = LabyrinthRelicIdentityGate(allowSpecial = true)
    private val relicRewardIdentityGate = LabyrinthRelicIdentityGate(allowSpecial = true)
    private val joinedPopup = LabyrinthJoinedPopup()
    private var lastJoinedObservedSlotCount = 0
    private var relicRewardHoldSince = Long.MIN_VALUE
    private var receiptKind: LabyrinthRelicRewardKind? = null
    private val unknownItemSlots = mutableSetOf<String>()
    private val recordedItemSlots = mutableSetOf<String>()
    private var relicRewardRows = emptySet<String>()
    private var relicRewardLayoutSignature: String? = null
    private var relicRewardLayoutConfirmations = 0
    private var relicRewardFrameAt = Long.MIN_VALUE
    private var openingRelicBaselineKnown = false
    private var storedAssetsFromPriorRun = false
    private data class CancelledRelicAcquisition(val sessionId: AutomationSessionId?, val startedAt: Long?, val relicId: String)
    private val cancelledRelicAcquisitions = java.util.concurrent.ConcurrentLinkedQueue<CancelledRelicAcquisition>()
    @Volatile private var activeRunStartedAt: Long? = null
    @Volatile var relicEvidenceVersion: Long = 0
        private set
    private var relicEvidenceAfterMillis = Long.MIN_VALUE
    private var lastRelicMapRereadAt = Long.MIN_VALUE
    private var relicMapRereads = 0
    private val relicMarkStackCalibration get() = relicStackLedger.stacks
    val relicVerificationMarks: Set<String> get() = relicStackLedger.priorityVerificationMarks(clock()).map { it.label }.toSet()
    private val nodeConflictRecovery = com.landosol.toolbox.labyrinth.node.LabyrinthNodeConflictRecovery()
    @Volatile
    private var nodeSession: LabyrinthNodeSession? = null
    private val nodeInitStarted = AtomicBoolean(false)
    private val initial1088HandoffEvidence = LabyrinthInitial1088HandoffEvidence()
    private val initial1088RecoveryGate = LabyrinthInitial1088RecoveryGate()
    private val initial1088EvidenceLogs = LabyrinthInitial1088LogDeduplicator()
    private val initial1088RecoveryLogs = LabyrinthInitial1088LogDeduplicator()
    @Volatile
    private var nodeInitFailedReason: String? = null
    @Volatile
    private var finalBossLocalizationStartedAt = Long.MIN_VALUE
    @Volatile
    private var entryPhaseComplete = false
    @Volatile
    private var initialStartExecuted = false
    @Volatile
    private var pendingNodeClickBlockId: Long = Long.MIN_VALUE
    @Volatile
    private var pendingNodeClickRect: EntryPixelRect? = null
    @Volatile
    private var pendingNodeClickStableFrames = 0
    @Volatile
    private var strongRouteTargetBindingBlockId: Long = Long.MIN_VALUE
    @Volatile
    private var strongRouteTargetBindingRect: EntryPixelRect? = null
    @Volatile
    private var strongRouteTargetBindingAtMillis: Long = Long.MIN_VALUE
    @Volatile
    private var strongBindingContradictionCount = 0
    @Volatile
    private var strongBindingContradictionSinceMillis: Long = Long.MIN_VALUE
    @Volatile
    private var nodeScrollAttempts = 0
    /** Completed scan -> nudge -> scan cycles for the current target; bounds an unwinnable search. */
    private var nodeSearchRearmCount = 0
    private var nodePendingSegmentedScanAfterRearm = false
    @Volatile
    private var nodeRecoveryNudgeBlockId = Long.MIN_VALUE
    @Volatile
    private var nodeRecoveryNudgeCount = 0
    @Volatile
    private var lastNodeSwipeAvoidRects: List<EntryPixelRect> = emptyList()
    @Volatile
    private var pendingNodeScrollBlockId = Long.MIN_VALUE
    @Volatile
    private var pendingNodeScrollViewportSignature: String? = null
    @Volatile
    private var pendingNodeScrollStableFrames = 0
    @Volatile
    private var pendingNodeScrollStartedAt = Long.MIN_VALUE
    @Volatile
    private var lastNodeActionAt = Long.MIN_VALUE
    @Volatile
    private var pendingNodeTransition: PendingNodeTransition? = null
    private var battleCompletionPendingSettle = false
    private var battleCompletionFirstNodeSelectionAt = Long.MIN_VALUE
    private var nodeSelectionSteadyFirstAt = Long.MIN_VALUE
    private var nodeSelectionSteadyFrames = 0
    // Semantic receipt survives page-local invalidation during title/loading re-entry.
    // Keep transition + source atomic so frame processing can never observe a mismatched pair.
    @Volatile
    private var confirmedNodeEntryReceipt: ConfirmedNodeEntryReceipt? = null
    @Volatile
    private var nodeTapAttempts = 0
    private var lastUnconfirmedTapGroupTarget: Long? = null
    private val moveConfirmation = LabyrinthSessionMoveConfirmation(
        publish = ::publishNodeMoveConfirmationMessage,
        finish = { id, reason -> finishFromPlanner(id, reason) },
        confirm = { id, pending, rect -> if (beginGuardedAction()) dispatchNodeMoveConfirmation(id, pending, rect) },
        dismiss = ::dismissOrphanNodeMoveConfirmation,
    )
    @Volatile
    private var nodeEntryMismatchFrames = 0
    private var nodeEntryMismatchPage: LabyrinthEntryPageState? = null
    private var nodeEntryMismatchSinceMillis = Long.MIN_VALUE
    @Volatile
    private var lastNodeScrollSourceSignature: String? = null
    @Volatile
    private var nodeErrorStreak = 0
    @Volatile
    private var routeNodeCount = 0
    @Volatile
    private var lastPostEntryState: LabyrinthEntryPageState? = null
    @Volatile
    private var postEntryStableFrames = 0
    @Volatile
    private var postEntryStableSince = Long.MIN_VALUE
    @Volatile
    private var postEntryObservedForcedFrame = false
    private var activeOcrWakeupToken = 0L
    @Volatile
    private var currentFrameForcedByOcr = false
    @Volatile
    private var postEntryAttempts = 0
    @Volatile
    private var lastPostEntryActionAt = Long.MIN_VALUE
    @Volatile
    private var lastPostEntryActionPage: LabyrinthEntryPageState? = null
    /** Wall-clock time the last post-entry tap was reported executed; see [labyrinthPostEntryCooldownRemaining]. */
    @Volatile
    private var lastPostEntryActionLandedAt = Long.MIN_VALUE
    @Volatile
    private var postEntryUnknownSince = Long.MIN_VALUE
    /** When the single-action latch was claimed; see [beginGuardedAction]. */
    @Volatile
    private var actionInFlightSince = Long.MIN_VALUE
    /** Start of the current stall. Changing wait reasons on the same shop page is not progress. */
    @Volatile
    private var postEntryStallSince = Long.MIN_VALUE
    /** First frame of an uninterrupted relic-detail popup; that popup is a human's to close. */
    @Volatile
    private var relicDetailHoldSince = Long.MIN_VALUE
    @Volatile
    private var postEntryStallMessage: String? = null
    private val battleWait = battleDomain.battleWait
    @Volatile private var battleWaitActive = false
    @Volatile
    private var characterAcquisitionActive = false
    @Volatile
    private var characterAcquisitionClicks = 0
    @Volatile
    private var characterAcquisitionStartedAt = Long.MIN_VALUE
    @Volatile
    private var lastCharacterAcquisitionActionAt = Long.MIN_VALUE
    @Volatile
    private var waitingForManualRoleSelection = false
    @Volatile
    private var roleRewardChoiceCommitted = false
    @Volatile
    private var roleRewardCommitAttempts = 0
    @Volatile
    private var roleRewardRoundAcquisitionBooked = false
    @Volatile
    private var existingRunResumeHandoffArmed = false
    @Volatile
    private var roleRewardBatchActive = false
    @Volatile
    private var committedRoleRewardSelectionSignature: String? = null
    @Volatile
    private var roleRewardJoinedSequenceStarted = false
    @Volatile
    private var lastObservedRoleRewardSelectionSignature: String? = null
    @Volatile
    private var postBossStage = LabyrinthPostBossStage.NONE
    @Volatile
    private var postBossChestObserved = false
    @Volatile
    private var postBossUnknownAttempts = 0
    @Volatile
    private var postBossStartedAt = Long.MIN_VALUE
    @Volatile
    private var combatContext: LabyrinthCombatContext? = null
    private val exEncounter = object : LabyrinthSessionExEncounter(
        _state, POST_ENTRY_STABLE_FRAMES, POST_ENTRY_ACTION_INTERVAL_MILLIS,
    ) {
        override val activeSessionId by this@LabyrinthEntryRecognitionSession::activeSessionId
        override var combatContext by this@LabyrinthEntryRecognitionSession::combatContext
        override var activeNodeType by this@LabyrinthEntryRecognitionSession::activeNodeType
        override var activeNodeArea by this@LabyrinthEntryRecognitionSession::activeNodeArea
        override val validatedRoute by this@LabyrinthEntryRecognitionSession::validatedRoute
        override val lastPostEntryActionAt by this@LabyrinthEntryRecognitionSession::lastPostEntryActionAt
        override val postEntryStableFrames by this@LabyrinthEntryRecognitionSession::postEntryStableFrames
        override fun invalidateRecommendation() { lastBattleTeamRecommendationKey = null }
        override fun clearEffectiveCharacters() = synchronized(effectiveExCharacterIds) { effectiveExCharacterIds.clear() }
        override fun finish(sessionId: AutomationSessionId, reason: String) {
            if (isEventEncounter()) pauseForManualTakeover(sessionId, reason) else finishFromPlanner(sessionId, reason)
        }
        override fun dispatch(sessionId: AutomationSessionId, kind: LabyrinthPostEntryActionKind,
            label: String, rect: EntryPixelRect, timestampMillis: Long, onProbeFinished: ((Long?) -> Unit)?) =
            executePostEntryPlan(sessionId, kind, label, rect, timestampMillis, onProbeFinished = onProbeFinished)
        override fun logFallback(displayName: String) =
            nodeLog("ex-guide-fallback name=$displayName action=close-detail-and-continue", warning = true)
    }
    /** Block that produced [exEncounter.strategy], preventing a prior EX in the same area from leaking into EVENT nodes. */
    @Volatile
    private var exEncounterStrategyBlockId: Long? = null
    private fun resetExEncounter() {
        exEncounter.reset()
        exEncounterStrategyBlockId = null
    }
    /** Official “有效效果” roles for the current encounter; populated by the later filter scan. */
    private val effectiveExCharacterIds = linkedSetOf<String>()
    private val effectiveRosterSearch = LabyrinthBattleRosterSearch()
    @Volatile
    private var effectiveCharacterScanStage = LabyrinthEffectiveCharacterScanStage.IDLE
    /**
     * Owned-roster fingerprint captured when the sweep reached COMPLETE.
     *
     * The sweep describes the encounter, so the EX fight and the Boss of one encounter share it,
     * but the filtered list only shows roles this account owns. A role acquired between the two
     * editors therefore invalidates the saved sweep instead of silently reusing a stale roster.
     */
    @Volatile
    private var effectiveCharacterScanRosterStamp = Long.MIN_VALUE
    @Volatile
    private var effectiveCharacterScanScrollActions = 0
    @Volatile
    private var lastEffectiveCharacterScanActionAt = Long.MIN_VALUE
    @Volatile
    private var lastBattleRosterSwipeAt: Long? = null
    @Volatile
    private var effectiveCharacterUnsafeStartedAt = Long.MIN_VALUE
    @Volatile
    private var effectiveCharacterScanSkippedUnsafe = false
    private val eventFreeRoleSelectedCharacterIds = linkedSetOf<String>()
    @Volatile
    private var eventFreeRoleLastSelectAt = Long.MIN_VALUE
    private var eventFreeRoleObservedSelectedCount = 0
    /** When the free-role page last had nothing it could act on; bounds the wait. */
    private var eventFreeRoleBlockedSince = Long.MIN_VALUE
    @Volatile
    private var activeNodeType: Int? = null
    @Volatile
    private var activeNodeArea: Int? = null
    private var activeShopBlockId: Long? = null
    @Volatile
    private var eventActionAttempts = 0
    @Volatile
    private var lastSessionBlockKind = SessionBlockKind.NONE
    @Volatile
    private var sessionBlockStableFrames = 0

    /**
     * Consecutive frames that actually resolved a 返回标题 rect, not merely frames spent blocked.
     *
     * [sessionBlockStableFrames] counts every blocked frame, including the stretches where the
     * button is not recognised at all and the run sits on 等待识别“返回标题”按钮. That primes it past
     * the stability floor, so the first frame whose score happens to clear the trigger taps at once,
     * unconfirmed. See [labyrinthSessionReturnTitleStreak].
     */
    @Volatile
    private var sessionReturnTitleStableFrames = 0
    @Volatile
    private var sessionReturnTitleAttempts = 0
    @Volatile
    private var lastSessionReturnTitleActionAt = Long.MIN_VALUE
    private var returnedToStartPage: LabyrinthEntryPageState? = null
    private var returnedToStartPageFrames: Int = 0
    private var returnedToStartPageSince: Long = Long.MIN_VALUE
    private var reentryRequiresActiveRun: Boolean = false
    private var reentryInterruptedInFinalSettlement: Boolean = false

    suspend fun start(
        dryRun: Boolean = true, accountId: Long? = null, runId: String? = null,
    ): LabyrinthEntryRecognitionStartResult =
        if (balancedMode) withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
            startOnControl(dryRun, accountId, runId)
        } else startOnControl(dryRun, accountId, runId)

    private suspend fun startOnControl(
        dryRun: Boolean = true,
        accountId: Long? = null,
        runId: String? = null,
    ): LabyrinthEntryRecognitionStartResult {
        val admission = configurationGate.tryBeginTask()
            ?: return LabyrinthEntryRecognitionStartResult.Blocked(com.landosol.toolbox.automation.TaskConfigurationGate.TRANSFER_MESSAGE)
        return try {
            mutex.withLock {
                try {
                    startAdmitted(dryRun, accountId, runId)
                } finally {
                    if (activeSessionId == null) unbindRunAccount()
                }
            }
        } finally {
            admission.close()
        }
    }

    private suspend fun startAdmitted(
        dryRun: Boolean,
        accountId: Long?,
        runId: String?,
    ): LabyrinthEntryRecognitionStartResult {
        activeSessionId?.let { return LabyrinthEntryRecognitionStartResult.AlreadyRunning(it) }
        sessionManager.current()?.let { running ->
            val reason = "已有${running.mode.name}任务运行"
            _state.value = _state.value.copy(status = LabyrinthEntryRecognitionStatus.ERROR, message = reason)
            return LabyrinthEntryRecognitionStartResult.Blocked(reason)
        }
        if (!dryRun && (actionExecutor == null || !actionsAvailable())) {
            val reason = "触控服务未就绪，请在设备页重新连接模拟器"
            _state.value = _state.value.copy(status = LabyrinthEntryRecognitionStatus.ERROR, message = reason)
            return LabyrinthEntryRecognitionStartResult.Blocked(reason)
        }
        if (!captureActive()) {
            val reason = "请在设备页连接模拟器，恢复游戏横屏并确认预览有画面"
            _state.value = _state.value.copy(status = LabyrinthEntryRecognitionStatus.ERROR, message = reason)
            return LabyrinthEntryRecognitionStartResult.Blocked(reason)
        }
        var executionGateMessage: String? = null
        val executionRoute = if (!dryRun && nodeExecutionConfigured()) {
            val gate = routeExecutionGate
            if (gate == null) {
                val reason = "未配置路线执行联网门禁，已禁止自动点节点"
                requestCaptureStop()
                _state.value = _state.value.copy(status = LabyrinthEntryRecognitionStatus.ERROR, message = reason)
                return LabyrinthEntryRecognitionStartResult.Blocked(reason)
            }
            when (val result = runCatching { gate(accountId) }.getOrElse { failure ->
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                LabyrinthExecutionGateResult.Blocked(
                    "执行前联网校验失败：${failure.message ?: "未知错误"}",
                )
            }) {
                is LabyrinthExecutionGateResult.Allowed -> {
                    executionGateMessage = result.message
                    result.route
                }
                is LabyrinthExecutionGateResult.Blocked -> {
                    requestCaptureStop()
                    _state.value = _state.value.copy(
                        status = LabyrinthEntryRecognitionStatus.ERROR,
                        message = result.message,
                    )
                    return LabyrinthEntryRecognitionStartResult.Blocked(result.message)
                }
            }
        } else {
            null
        }
        val journalDirectory: File?
        val strategySnapshot = try {
            // The host login/sync and execution gate have finished. Detach the roster from host edits.
            activeRunAccountId = accountId
            activeAccountBlockPolicy = accountId?.let { id ->
                val policy = accountBlockPolicyProvider(id)
                LabyrinthAccountBlockPolicy.from(id, policy.revision, policy.blockedCharacterIds)
            } ?: LabyrinthAccountBlockPolicy.EMPTY
            journalDirectory = journalDirectoryProvider?.invoke()
            eventPackProvider?.invoke()?.let(::installEventPacks)
            strategyProvider?.invoke()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            requestCaptureStop()
            val reason = "策略配置加载失败：${failure.message}"
            _state.value = _state.value.copy(status = LabyrinthEntryRecognitionStatus.ERROR, message = reason)
            return LabyrinthEntryRecognitionStartResult.Blocked(reason)
        }
        val session = when (val started = sessionManager.start(AutomationMode.LABYRINTH, dryRun = dryRun)) {
            is AutomationSessionStartResult.AlreadyRunning -> {
                val reason = "已有${started.session.mode.name}任务运行"
                _state.value = _state.value.copy(status = LabyrinthEntryRecognitionStatus.ERROR, message = reason)
                return LabyrinthEntryRecognitionStartResult.Blocked(reason)
            }
            is AutomationSessionStartResult.Started -> started.session
        }
        rerollAfterThreeBattleFailures = false
        singleBossFallbackToMultiAfterThreeFailures = false
        singleBossRetryCountBeforeMulti = 2
        pendingSingleBossFallbackToMulti = false
        bossFallbackMultiTeamActive = false
        refreshSharedSettings(strategySnapshot, sessionPacks)
        val initialRunSnapshot = try {
            persistenceMutex.withLock { runStateStore?.begin(accountId, clock()) }
        } catch (failure: Throwable) {
            sessionManager.stop(session.id)
            requestCaptureStop()
            validatedRoute = null
            val reason = "加载本局队伍状态失败：${failure.message ?: "未知错误"}"
            _state.value = _state.value.copy(status = LabyrinthEntryRecognitionStatus.ERROR, message = reason)
            return LabyrinthEntryRecognitionStartResult.Blocked(reason)
        }
        val processor = runCatching {
            processorFactory {
                val context = LabyrinthBalancedVisionContext.current()
                if (context != null) context.finalBossOnly else nodeSession?.directFinalBossTarget() != null
            }
        }.getOrElse { error ->
            sessionManager.stop(session.id)
            requestCaptureStop()
            validatedRoute = null
            val reason = "加载入口识别模板失败：${error.message ?: "未知错误"}"
            _state.value = _state.value.copy(status = LabyrinthEntryRecognitionStatus.ERROR, message = reason)
            return LabyrinthEntryRecognitionStartResult.Blocked(reason)
        }
        frameQueueMetrics.reset()
        synchronized(roleDecisionPublishLock) { roleDecisionGeneration.incrementAndGet() }
        val fastProcessor = if (balancedMode) runCatching { requireNotNull(fastProcessorFactory).invoke() }.getOrElse { error ->
            sessionManager.stop(session.id)
            requestCaptureStop()
            val reason = "加载快观察模板失败：${error.message ?: "未知错误"}"
            _state.value = _state.value.copy(status = LabyrinthEntryRecognitionStatus.ERROR, message = reason)
            return LabyrinthEntryRecognitionStartResult.Blocked(reason)
        } else null
        val pipeline = fastProcessor?.let { createBalancedPipeline(session.id, processor, it) }
        closeFramePipeline()
        balancedPipeline = pipeline
        activeOcrWakeupToken = com.landosol.toolbox.labyrinth.vision.DesktopChineseRoleNameOcr.installWakeup(
            pipeline?.let { activePipeline -> { activePipeline.requestImmediateDetailOnNextFrame() } },
        )
        val registration = CaptureFrameBus.register(OWNER, wantsArgbSnapshot = balancedMode) { frame ->
            if (pipeline != null) pipeline.offer(frame) else enqueueLatestFrame(session.id, processor, frame)
        }
        if (registration is CaptureFrameRegistrationResult.Busy) {
            closeFramePipeline()
            sessionManager.stop(session.id)
            validatedRoute = null
            val reason = "截图帧正在由${registration.owner}使用"
            _state.value = _state.value.copy(status = LabyrinthEntryRecognitionStatus.ERROR, message = reason)
            return LabyrinthEntryRecognitionStartResult.Blocked(reason)
        }
        lease = (registration as CaptureFrameRegistrationResult.Registered).lease
        // Bind batch ownership before publishing the session id. A very fast first frame may
        // otherwise complete before the batch run id is attached.
        currentRunId = if (dryRun) null else runId
        pendingTerminalOutcome = null
        pendingTerminalReason = null
        synchronized(kernelRuntime) {
            resetKernelRoute("session_start")
            var traceId = "labyrinth-" + session.id.value
            if (journalDirectory != null) {
                traceId += "-" + java.util.UUID.randomUUID()
                journalSink = KernelJournalSink(journalDirectory).also(kernelRuntime::addSink)
            }
            eventDomain.started(kernelRuntime.resetSession(traceId))
        }
        eventOcrSubmittedAt = Long.MIN_VALUE
        activeSessionId = session.id
        lastDisplayedRecordId = scoreRecordId(session.id)
        supplementedActiveRunScore = null
        confirmedNodeEntryReceipt = null
        validatedRoute = executionRoute
        ledgerDirectory = journalDirectory.takeUnless { dryRun }
        bindLedger(executionRoute, startingSession = true, dryRun = dryRun)
        loadRunScoreTarget()
        invalidateScoreTargetCache()
        lastProcessedAt = Long.MIN_VALUE
        endGuardedAction()
        channelPromptVisibleUntil = Long.MIN_VALUE
        channelPromptMessage = null
        channelPrompts?.reset()
        stopRequested.set(false)
        manualPauseRequested.set(false)
        manualResume = null
        lifecycleEpoch.incrementAndGet()
        balancedRequiredCapturedAfter = clock()
        latestFastObservation = null
        refreshModalChangedAt = Long.MIN_VALUE
        balancedPositivePage = null
        balancedSceneEpoch++
        balancedDetailCapturedAt = null
        balancedDetailSequence = null
        balancedFastCount = 0L
        balancedDetailDiscards = 0L
        balancedStaleActionBlocks = 0L
        invalidateBalancedPlanning()
        openingStateReset.set(false)
        lastPersistedObservationSignature = null
        lastBattleTeamRecommendationKey = null
        lastBattleTeamSelectionPlanLog = null
        resetBattleRetryTracking()
        lastObservedPageState = null
        pendingAcquiredCharacterId = null
        synchronized(pendingAcquiredCharacterIds) { pendingAcquiredCharacterIds.clear() }
        skipRoleRewardJoinedRecognition = false
        skippedRoleRewardJoinedRemaining = 0
        roleRewardBatchActive = false
        committedRoleRewardSelectionSignature = null
        roleRewardJoinedSequenceStarted = false
        lastObservedRoleRewardSelectionSignature = null
        existingRunResumeHandoffArmed = false
        lastKnownJoinedCharacters = emptyList()
        // resetSession resets the shop transaction, baseline and scan together.
        shopRequiredCapturedAfter = Long.MIN_VALUE
        shopEvidenceVersion++
        pendingRelicSelection = null
        relicChoiceCommitted = false
        roleRewardChoiceCommitted = false
        relicFocusMark = null
        relicStackLedger.clear()
        relicStackLedger.clearPending()
        resetNodeExecutionState()
        resetExEncounter()
        resetEffectiveCharacterScan()
        runScoreCollector = LabyrinthRunScoreCollector()
        terminalIncidentCaptured.set(false)
        currentFrameTriggeredStop = false
        activeFrameContext = null
        runStartedAt = clock()
        // Snapshot before the first frame. In-place pause/resume never starts a new session.
        startedMidRun = executionRoute?.currentBlockId != null || !isOpeningRelicReceiptContext()
        actionPlanner = if (dryRun) null else createActionPlanner()
        activeRunStartedAt = initialRunSnapshot?.startedAt
        val receipt = initialRunSnapshot?.openingRelicReceipt
        val fixedReceipt = receipt?.takeIf { it.enterId == validatedRoute?.enterId }
        val midRunSameEnterResume = receipt == null && initialRunSnapshot != null && validatedRoute != null &&
            (alphaRupeeLedger.entries.isNotEmpty() || validatedRoute?.currentBlockId != null)
        val sameRunResume = fixedReceipt != null || midRunSameEnterResume
        val resumed = initialRunSnapshot.takeIf { sameRunResume }
        storedAssetsFromPriorRun = !sameRunResume && initialRunSnapshot?.let {
            it.joinedCharacters.isNotEmpty() || it.observedRelics.isNotEmpty() || it.relicStacks.isNotEmpty()
        } == true
        if (!sameRunResume) battleRelicReviveConsumed = false
        openingStateReset.set(sameRunResume)
        openingRelicBaselineKnown = fixedReceipt?.complete == true
        relicStackLedger.restore(resumed?.observedRelics.orEmpty(), resumed?.relicStacks.orEmpty())
        relicIdentityGate.clear()
        invalidateRelicEvidence(clock())
        _state.value = LabyrinthEntryRecognitionSessionState(
            status = LabyrinthEntryRecognitionStatus.RUNNING,
            sessionId = session.id,
            runId = currentRunId,
            dryRun = dryRun,
            joinedCharacters = resumed?.joinedCharacters.orEmpty(),
            observedRelics = resumed?.observedRelics.orEmpty(),
            message = if (dryRun) {
                "入口只读识别已启动"
            } else {
                listOfNotNull(executionGateMessage, "路线自动执行已启动，等待游戏切到前台").joinToString("；")
            },
        )
        lastKnownJoinedCharacters = resumed?.joinedCharacters.orEmpty()
        if (!dryRun && resumed != null) {
            val node = currentLedgerNode()
            lastEventChoiceOnBlock = restoredLedgerChoice(node?.blockId)
            val opening = fixedReceipt != null && isOpeningRelicReceiptContext()
            val firstNodeAt = alphaRupeeLedger.entries.firstOrNull {
                it.kind == LedgerKind.NODE_ENTERED || it.kind == LedgerKind.BLOCK_CLEARED
            }?.timestampMillis
            val baselineUnits = if (fixedReceipt != null) {
                resumed.joinedCharacters.sortedBy { it.orderIndex }
                    .take(3 + LabyrinthOpeningRosterCatalog.grantedCharactersFor(validatedRoute?.guildId).size)
                    .filter { firstNodeAt == null || it.firstSeenAt <= firstNodeAt }
            } else emptyList()
            val guildRelics = resumed.observedRelics.filter {
                it.relicId.toIntOrNull() in 40001..40010 || it.relicId.toIntOrNull() in 50001..50010 ||
                    (fixedReceipt != null && firstNodeAt != null && it.firstSeenAt <= firstNodeAt)
            }
            alphaRupeeLedger.onAssetsConfirmed(baselineUnits.map { it.characterId }, guildRelics.map { it.relicId },
                clock(), null, initial = true)
            alphaRupeeLedger.onAssetsConfirmed(resumed.joinedCharacters.map { it.characterId }, resumed.observedRelics.map { it.relicId },
                clock(), node?.blockId, initial = opening)
        }
        val attached = overlayCoordinator.attach(
            presentation = buildOverlayPresentation(session.id),
            sessionHandler = object : AutomationOverlaySessionHandler {
                override suspend fun setPaused(paused: Boolean): Boolean =
                    this@LabyrinthEntryRecognitionSession.setPaused(paused)

                override suspend fun stop(): Boolean =
                    this@LabyrinthEntryRecognitionSession.stop("通知栏停止")
            },
        )
        if (!attached) {
            closeFramePipeline()
            stopKernelSession("overlay_unavailable")
            lease?.let(CaptureFrameBus::unregister)
            lease = null
            activeSessionId = null
            currentRunId = null
            pendingTerminalOutcome = null
            validatedRoute = null
            sessionManager.stop(session.id)
            requestCaptureStop()
            val reason = "任务控制通知不可用或已有任务占用，请检查通知权限与频道"
            _state.value = _state.value.copy(
                status = LabyrinthEntryRecognitionStatus.ERROR,
                sessionId = null,
                message = reason,
            )
            return LabyrinthEntryRecognitionStartResult.Blocked(reason)
        }
        armFirstFrameWatchdog(session.id)
        if (!dryRun) {
            val channelPromptJob = startChannelPromptPoll(session.id)
            suspend fun releaseStartup(status: LabyrinthEntryRecognitionStatus, reason: String, message: String) = withContext(kotlinx.coroutines.NonCancellable) {
                channelPromptJob?.cancel()
                closeFramePipeline()
                stopKernelSession(reason)
                firstFrameWatchdog?.cancel()
                firstFrameWatchdog = null
                lease?.let(CaptureFrameBus::unregister)
                lease = null
                activeSessionId = null
                currentRunId = null
                pendingTerminalOutcome = null
                validatedRoute = null
                actionPlanner = null
                sessionManager.stop(session.id)
                overlayCoordinator.detach(session.id)
                requestCaptureStop()
                _state.value = _state.value.copy(status = status, sessionId = null, runId = null, message = message)
            }
            val launched = try {
                gameLauncher()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                releaseStartup(LabyrinthEntryRecognitionStatus.STOPPED, "launch_cancelled", "启动已取消")
                throw cancelled
            } catch (failure: Exception) {
                val reason = "无法启动公主连结：${failure.message ?: failure.javaClass.simpleName}"
                releaseStartup(LabyrinthEntryRecognitionStatus.ERROR, "launcher_failed", reason)
                return LabyrinthEntryRecognitionStartResult.Blocked(reason)
            }
            if (!launched) {
                val reason = "无法启动公主连结"
                releaseStartup(LabyrinthEntryRecognitionStatus.ERROR, "launcher_unavailable", reason)
                return LabyrinthEntryRecognitionStartResult.Blocked(reason)
            }
        }
        return LabyrinthEntryRecognitionStartResult.Started(session.id)
    }

    suspend fun startAutomation(
        accountId: Long? = null,
        runId: String? = null,
    ): LabyrinthEntryRecognitionStartResult {
        return start(
            dryRun = false,
            accountId = accountId,
            runId = runId,
        )
    }

    suspend fun setPaused(paused: Boolean): Boolean {
        if (!balancedMode) return setPausedOnControl(paused)
        val previous = manualPauseRequested.getAndSet(paused)
        lifecycleEpoch.incrementAndGet()
        val changed = withContext(LabyrinthFourThreadRuntime.controlDispatcher) { setPausedOnControl(paused) }
        if (!changed) manualPauseRequested.set(previous)
        return changed
    }

    private suspend fun setPausedOnControl(paused: Boolean): Boolean = mutex.withLock {
        val sessionId = activeSessionId ?: return false
        if (!sessionManager.setPaused(sessionId, paused)) return false
        shopScan.reset(capturedAfter = clock())
        invalidateShopEvidence(settleMillis = 0L)
        nodeActionEvidence.invalidate()
        nodeConflictRecovery.reset()
        finalBossLocalizationStartedAt = Long.MIN_VALUE
        resetPendingNodeClickStability()
        if (paused) {
            invalidateEventPermission("session_paused")
            revokeDomainInput("session_paused")
            balancedPipeline?.clearPending()
            clearQueuedFrame()
            diagnosticLane.clear()
            if (balancedMode) {
                shopPlanning.invalidate("SESSION_PAUSED")
                rolePlanning.invalidate("SESSION_PAUSED")
                freeRolePlanning.invalidate("SESSION_PAUSED")
                eventPlanning.invalidate("SESSION_PAUSED")
                battlePlanning.invalidate("SESSION_PAUSED")
                battleRetryPlanning.invalidate("SESSION_PAUSED")
            }
        } else {
            balancedRequiredCapturedAfter = maxOf(balancedRequiredCapturedAfter, clock())
            if (_state.value.paused) {
                synchronized(kernelRuntime) { shopDomain.shopRefreshTransaction.resumeObservation(clock()) }
                battleTeamPageStallSince = Long.MIN_VALUE
                battleTeamForegroundPausedAt = Long.MIN_VALUE
                val previous = _state.value.lastResult?.observation?.state
                if (entryPhaseComplete && !_state.value.dryRun &&
                    (isEventEncounter() || combatContext != null ||
                        previous == LabyrinthEntryPageState.EVENT_CHOICE ||
                        previous == LabyrinthEntryPageState.BATTLE_CHALLENGE ||
                        previous == LabyrinthEntryPageState.BATTLE_TEAM_SELECTION ||
                        previous == LabyrinthEntryPageState.BATTLE_IN_PROGRESS ||
                        previous == LabyrinthEntryPageState.BATTLE_RESULT ||
                        // A refresh confirmation also reads UNKNOWN. Its pending receipt needs
                        // both fresh balance frames and already prevents another refresh.
                        (previous == LabyrinthEntryPageState.UNKNOWN && !isShopRefreshPending()))
                ) {
                    manualResume = ManualResume(clock())
                    resetNodeSelectionSteady()
                    resetStrongRouteTargetBinding()
                    resetPostEntryStall()
                    postEntryUnknownSince = Long.MIN_VALUE
                    postEntryStableFrames = 0
                    postEntryAttempts = 0
                    lastBattleTeamRecommendationKey = null
                    resetBattleTeamExecutionTracking()
                    pendingBattleCharacterToggle = null
                    battleCharacterToggleAttempts.clear()
                    unexpectedBattleCharacterIds.clear()
                    battleTeamMembership = null
                    lastBattleRosterSwipeAt = null
                }
            }
        }
        synchronized(kernelRuntime) {
            kernelRuntime.emit(
                KernelDomain.RUNTIME,
                KernelEventKinds.SESSION_LIFECYCLE,
                SessionLifecyclePayload(kernelRuntime.traceId, if (paused) "pause" else "resume"),
                summary = if (paused) "session_paused" else "session_resumed",
            )
        }
        synchronized(roleDecisionPublishLock) {
            roleDecisionGeneration.incrementAndGet()
            _state.update {
                it.copy(
                    paused = paused,
                    message = when {
                        paused -> "已暂停，手动处理后按 F6 原地继续"
                        manualResume != null -> "正在重新确认当前画面，暂不点击"
                        else -> "识别已继续"
                    },
                )
            }
        }
        overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
        if (balancedMode) {
            publishBalancedDiagnostics()
            latestFastObservation?.let { fast -> runCatching { fastFramePublisher?.invoke(fast, _state.value) } }
        }
        true
    }

    private fun isEventEncounter() = activeNodeType == LabyrinthNodeTypes.EVENT ||
        (activeNodeType == null && currentLedgerNode()?.blockType == LabyrinthNodeTypes.EVENT)

    /** Keep the run, route, capture and batch ownership intact. Fence input before returning to the frame loop. */
    private fun pauseForManualTakeover(sessionId: AutomationSessionId, reason: String) {
        if (activeSessionId != sessionId || stopRequested.get() || _state.value.paused || manualPauseRequested.get()) return
        actionScope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (setPaused(true) && activeSessionId == sessionId) {
                publishSessionRecoveryMessage(sessionId, "等待人工接管：$reason。处理后按 F6 原地继续")
            }
        }
    }

    /** After manual play, never let a stale editor, animation or the first map glimpse drive an action. */
    private fun waitingForManualResume(
        sessionId: AutomationSessionId, result: LabyrinthEntryFrameResult, now: Long,
    ): Boolean {
        val resume = manualResume ?: return false
        if (now <= resume.startedAt || actionInFlight.get()) return true
        val page = result.observation.state
        val recognized = (shouldHandOffToRouteExecution(page) || labyrinthResumedRunRewardPageOwnsRoute(result)) &&
            page != LabyrinthEntryPageState.EVENT_ANIMATION &&
            (page != LabyrinthEntryPageState.BATTLE_TEAM_SELECTION ||
                result.battleTeamSelection?.recognitionState == LabyrinthBattleTeamRecognitionState.STABLE)
        val firstFrame = resume.firstSeenAt == Long.MIN_VALUE
        if (!recognized || resume.candidate != page) {
            resume.candidate = page.takeIf { recognized }
            resume.firstSeenAt = now
        } else if (now - resume.firstSeenAt >= POST_ENTRY_STABLE_MIN_SPAN_MILLIS) {
            manualResume = null
            // Keep confirmed route/party/ledger entries and let normal result, reward and map handlers
            // settle them. Do not infer a win or advance the cursor just because F6 was pressed.
            resetBattleWait()
            if (page != LabyrinthEntryPageState.BATTLE_TEAM_SELECTION) {
                resetSpecialEquipmentRound()
                if (page != LabyrinthEntryPageState.BATTLE_CHALLENGE) resetEffectiveCharacterScan()
            }
            if (page == LabyrinthEntryPageState.BATTLE_CHALLENGE) resetExEncounter()
            if (page == LabyrinthEntryPageState.BATTLE_TEAM_SELECTION) {
                // A manually restored member is usable again only if the fresh editor confirms its identity.
                val selected = requireNotNull(result.battleTeamSelection).trustedSelectedIds()
                missingBattleRosterIds -= selected
                unresponsiveTeamCharacterIds -= selected
                pendingBattleTeamAction?.takeIf { it.kind == LabyrinthBattleTeamExecutionKind.START_BATTLE }?.let {
                    pendingBattleTeamAction = null
                    recoverUnconfirmedBattleTeamAction(sessionId, it)
                }
            }
            return false
        }
        if ((!firstFrame || !recognized) && now - resume.startedAt >= MANUAL_RESUME_TIMEOUT_MILLIS) {
            pauseForManualTakeover(sessionId, "未能确认当前页面，请停在战斗、结算、奖励或可操作的地图页")
        } else {
            publishSessionRecoveryMessage(sessionId, "正在重新确认当前画面，暂不点击")
        }
        return true
    }

    /**
     * Stops the current labyrinth run.
     *
     * [releaseCapture] separates the Run lifetime from the Capture lifetime. A user stop or a
     * startup failure ends both. A run that hands off to the network reroll must keep the
     * MediaProjection session alive: Android 14+ allows a single createVirtualDisplay() per
     * token, so ending capture here would force a fresh screen-capture consent before the next
     * run could start, which is incompatible with "one authorization per batch".
     */
    suspend fun stop(reason: String = "用户停止入口识别", releaseCapture: Boolean = true): Boolean {
        if (!balancedMode) return stopOnControl(reason, releaseCapture)
        stopRequested.set(true)
        lifecycleEpoch.incrementAndGet()
        return withContext(LabyrinthFourThreadRuntime.controlDispatcher) { stopOnControl(reason, releaseCapture) }
    }

    private suspend fun stopOnControl(
        reason: String = "用户停止入口识别",
        releaseCapture: Boolean = true,
    ): Boolean = mutex.withLock {
        val sessionId = activeSessionId ?: run {
            // 启动阶段失败或异常处理可能已经释放了会话，但录屏服务仍在运行。
            if (releaseCapture) requestCaptureStop()
            return false
        }
        stopRequested.set(true)
        invalidateEventPermission("session_stopped")
        synchronized(alphaRupeeLedger) {
            if (!_state.value.dryRun) {
                val end = pendingTerminalOutcome?.name ?: "STOPPED"
                val recordId = scoreRecordId(sessionId)
                val score = _state.value.runSummary?.score ?: runScoreCollector.score ?:
                    supplementedActiveRunScore?.takeIf { it.first == recordId }?.second ?:
                    externalRunScoreProvider?.invoke(currentRunId, sessionId)
                val now = clock()
                val endKey = sessionEndKey()
                val cleared = pendingTerminalOutcome == LabyrinthRunTerminalOutcome.CLEARED
                alphaRupeeLedger.recordEnd(endKey, end, now, score,
                    finalHudUnits.takeIf { cleared }, finalHudRelics.takeIf { cleared })
                val root = ledgerDirectory
                val key = ledgerRunKey
                recentLedgerEnds[recordId] = ClosedLedgerEnd(key, endKey, key?.let(::ledgerCheckpoint), root, kernelRuntime.traceId)
                if (recentLedgerEnds.size > 8) recentLedgerEnds.remove(recentLedgerEnds.keys.first())
            }
            stopKernelSession(reason)
        }
        closeFramePipeline()
        diagnosticLane.clear()
        activeFrameContext = null
        currentFrameTriggeredStop = false
        invalidateBalancedPlanning()
        synchronized(roleDecisionPublishLock) { roleDecisionGeneration.incrementAndGet() }
        firstFrameWatchdog?.cancel()
        firstFrameWatchdog = null
        activeSessionId = null
        unbindRunAccount()
        validatedRoute = null
        actionPlanner = null
        endGuardedAction()
        openingStateReset.set(false)
        lastPersistedObservationSignature = null
        lastBattleTeamRecommendationKey = null
        lastBattleTeamSelectionPlanLog = null
        lastObservedPageState = null
        pendingAcquiredCharacterId = null
        synchronized(pendingAcquiredCharacterIds) { pendingAcquiredCharacterIds.clear() }
        skipRoleRewardJoinedRecognition = false
        skippedRoleRewardJoinedRemaining = 0
        roleRewardBatchActive = false
        committedRoleRewardSelectionSignature = null
        roleRewardJoinedSequenceStarted = false
        lastObservedRoleRewardSelectionSignature = null
        existingRunResumeHandoffArmed = false
        lastKnownJoinedCharacters = emptyList()
        val keepTerminalScoreStatus = pendingTerminalOutcome == LabyrinthRunTerminalOutcome.CLEARED
        val recordId = scoreRecordId(sessionId)
        relicStackLedger.clearPending()
        resetNodeExecutionStateWithStatus(preserveScoreTargetStatus = keepTerminalScoreStatus)
        clearQueuedFrame()
        lease?.let(CaptureFrameBus::unregister)
        lease = null
        val stopped = sessionManager.stop(sessionId)
        overlayCoordinator.detach(sessionId)
        if (releaseCapture) {
            requestCaptureStop()
        } else {
            nodeLog("run-stopped-capture-retained reason=$reason")
        }
        _state.update { current ->
            val backfilled = supplementedActiveRunScore?.takeIf { it.first == recordId }?.second
            val baseStatus = current.scoreTargetStatus.takeIf { keepTerminalScoreStatus }
            val mergedStatus = if (keepTerminalScoreStatus && backfilled != null) {
                baseStatus?.let { status ->
                    if (status.settledScore != null) {
                        status
                    } else {
                        val target = status.targetScore
                        status.copy(
                            settledScore = backfilled,
                            probReachTarget = if (target > 0L) (if (backfilled >= target) 1.0 else 0.0) else null,
                            willRetire = false,
                            reason = settledScoreReason(backfilled, status.confirmedPts),
                        )
                    }
                }
            } else {
                baseStatus
            }
            val mergedSummary = if (keepTerminalScoreStatus && backfilled != null) {
                current.runSummary?.let { if (it.score != null) it else it.copy(score = backfilled) }
            } else {
                current.runSummary
            }
            current.copy(
                status = LabyrinthEntryRecognitionStatus.STOPPED,
                sessionId = null,
                paused = false,
                nodeBindings = null,
                runSummary = mergedSummary,
                scoreTargetStatus = mergedStatus,
                message = reason,
            )
        }
        if (balancedMode) {
            publishBalancedDiagnostics()
            latestFastObservation?.let { fast -> runCatching { fastFramePublisher?.invoke(fast, _state.value) } }
        }
        publishRunTerminal(reason, userInitiated = releaseCapture && pendingTerminalOutcome == null)
        stopped
    }

    /**
     * Turns the stop into one formal [LabyrinthRunTerminalEvent] for the batch, if this run was
     * batch-owned. CLEARED and FAILED_MAX_RETRY are set explicitly by their producing paths;
     * everything else is either a user stop (capture released, no explicit outcome) or an
     * unexplained stop the batch must not count.
     */
    private fun publishRunTerminal(reason: String, userInitiated: Boolean) {
        val runId = currentRunId ?: run {
            pendingTerminalReason = null
            return
        }
        val outcome = pendingTerminalOutcome
        val terminalReason = pendingTerminalReason ?: reason
        // Run ownership is session-local state and must be cleared even in builds/tests that do
        // not install a batch listener. Otherwise the next interactive run inherits a stale run
        // id and may retain capture or report a terminal event to the wrong batch.
        currentRunId = null
        pendingTerminalOutcome = null
        pendingTerminalReason = null
        val listener = runTerminalListener ?: return
        val event = when {
            outcome == LabyrinthRunTerminalOutcome.CLEARED -> LabyrinthRunTerminalEvent.Cleared(runId, _state.value.runSummary)
            outcome == LabyrinthRunTerminalOutcome.FAILED_MAX_RETRY -> LabyrinthRunTerminalEvent.FailedMaxRetry(runId)
            outcome == LabyrinthRunTerminalOutcome.RETIRED_SCORE_TARGET -> LabyrinthRunTerminalEvent.RetiredScoreTarget(runId, terminalReason)
            userInitiated -> LabyrinthRunTerminalEvent.UserStopped(runId)
            else -> LabyrinthRunTerminalEvent.FatalUnknown(runId, reason)
        }
        actionScope.launch { runCatching { listener(event) } }
    }

    /**
     * CaptureFrameBus dispatches synchronously on the capture callback thread. Heavy recognition
     * must therefore never run directly inside that callback: one slow OCR/template pass would
     * otherwise stop fresh frames from reaching the state machine and make the whole session
     * appear seconds behind the game.
     *
     * Keep at most one waiting frame while a single recognition worker is busy. Newer frames
     * replace older waiting frames (latest-frame-wins), so an occasional expensive frame can add
     * at most one recognition-duration of latency instead of creating an unbounded stale queue.
     */
    private fun balancedVisionSnapshot(frame: CapturedFrame): LabyrinthBalancedVisionContext.RequestSnapshot {
        val refinementContext = initial1088RefinementContext().copy(
            capturedAtMillis = frame.timestampMillis, frameSequence = frame.frameSequence)
        return LabyrinthBalancedVisionContext.RequestSnapshot(
            finalBossOnly = nodeSession?.directFinalBossTarget() != null,
            skipJoinedCharacters = skipRoleRewardJoinedRecognition,
            relicEvidenceVersion = relicEvidenceVersion,
            shopEvidenceVersion = shopEvidenceVersion,
            relicVerificationMarks = relicStackLedger.priorityVerificationMarks(frame.timestampMillis).map { it.label }.toSet(),
            nodeScanRequested = nodeSession != null,
            nodeScanConsumable = peekNodeScanConsumableAt(frame.timestampMillis),
            nodeSearchHint = currentNodeSearchHint(),
            rosterCharacterIds = rosterCharacterIds().toSet(),
            allowInitial1088GeometryRefinement = refinementContext.allowed,
            initial1088RefinementContext = refinementContext,
            ocrEvidence = currentOcrEvidence(),
            lifecycleEpoch = lifecycleEpoch.get(), sceneEpoch = balancedSceneEpoch,
            fastObservation = latestFastObservation?.takeIf { fast ->
                fast.anchorScores != null &&
                    fast.frameSequence == frame.frameSequence &&
                    fast.timestampMillis == frame.timestampMillis &&
                    fast.width == frame.bitmap.width &&
                    fast.height == frame.bitmap.height
            },
        )
    }

    private fun effectiveDetailIntervalMillis(): Long =
        if (responseIntervalMillis <= RESPONSE_INTERVAL_FAST && fastCaptureActive()) {
            FAST_CAPTURE_DETAIL_INTERVAL_MILLIS
        } else {
            responseIntervalMillis
        }

    fun isActiveCombatContextEx(): Boolean = _state.value.combatContext?.kind == LabyrinthCombatKind.EX

    fun isShopRefreshPending(): Boolean = shopDomain.refreshOwnsWallet()

    fun isEntryRedundancyOcrEligible(result: LabyrinthEntryFrameResult): Boolean {
        if (_state.value.dryRun || entryPhaseComplete || activeSessionId == null || _state.value.paused) return false
        return synchronized(actionPlannerLock) {
            actionPlanner?.isEntryRedundancyOcrEligible(result.observation.state, clock()) == true
        }
    }

    fun entryActionGeneration(): Long = synchronized(actionPlannerLock) {
        actionPlanner?.actionGeneration() ?: 0L
    }

    private fun balancedRequestCurrent(request: LabyrinthBalancedVisionContext.RequestSnapshot): Boolean =
        request.lifecycleEpoch == lifecycleEpoch.get() && request.sceneEpoch == balancedSceneEpoch &&
            request.finalBossOnly == (nodeSession?.directFinalBossTarget() != null) &&
            request.skipJoinedCharacters == skipRoleRewardJoinedRecognition &&
            request.relicEvidenceVersion == relicEvidenceVersion &&
            request.shopEvidenceVersion == shopEvidenceVersion &&
            request.ocrEvidence == currentOcrEvidence() &&
            request.rosterCharacterIds == rosterCharacterIds() &&
            request.allowInitial1088GeometryRefinement == allowInitial1088GeometryRefinement()

    private fun currentOcrEvidence(): LabyrinthBalancedVisionContext.OcrEvidence {
        val reward = roleRewardRound.snapshot()
        return LabyrinthBalancedVisionContext.OcrEvidence(
            eventOcrSubmittedAt, reward.generation, reward.feedbackAfterMillis ?: Long.MIN_VALUE,
        )
    }

    private fun createBalancedPipeline(
        sessionId: AutomationSessionId,
        processor: (CapturedFrame) -> LabyrinthEntryFrameResult,
        fastProcessor: (CapturedFrame) -> LabyrinthFastFrameObservation,
    ) = LabyrinthBalancedFramePipeline(
        scope = actionScope, fastProcessor = fastProcessor, detailProcessor = processor,
        admitted = { activeSessionId == sessionId && _state.value.running && !_state.value.paused &&
            !manualPauseRequested.get() && !stopRequested.get() },
        snapshot = ::balancedVisionSnapshot,
        observe = { fast -> observeBalancedFast(sessionId, fast) },
        deliver = { frameLease, request, completed ->
            check(LabyrinthFourThreadRuntime.isControlThread())
            val frame = frameLease.value
            if (!balancedRequestCurrent(request) ||
                frame.timestampMillis <= maxOf(shopRequiredCapturedAfter, request.ocrEvidence.eventSubmittedAt)
            ) {
                balancedDetailDiscards++
                if (completed.result.shopRefreshDialog?.confirmed == true && isShopRefreshPending()) {
                    AppLogger.d("LabyrinthShopRefresh", "discard=true frameAt=${frame.timestampMillis}" +
                        " scene=${request.sceneEpoch}/$balancedSceneEpoch evidence=${request.shopEvidenceVersion}/$shopEvidenceVersion" +
                        " requiredAfter=$shopRequiredCapturedAfter")
                }
            } else if (_state.value.dryRun || actionTargetReady()) {
                balancedDetailCapturedAt = frame.timestampMillis
                balancedDetailSequence = frame.frameSequence
                balancedDetailWidth = frame.bitmap.width; balancedDetailHeight = frame.bitmap.height
                balancedDetailEpoch = request.sceneEpoch
                val handlingStarted = System.nanoTime()
                val enrichedResult = completed.result.copy(initial1088RefinementContext = request.initial1088RefinementContext)
                lastNodeScanHoldReason = null
                lastNodeScanQueryTimestampMillis = if (completed.queryUsed) frame.timestampMillis else null
                currentFrameForcedByOcr = completed.forcedByOcr
                currentFrameTriggeredStop = false
                activeFrameContext = ActiveFrameContext(sessionId, frame, enrichedResult)
                try {
                    processFrameResult(sessionId, enrichedResult, balancedDetailWidth, balancedDetailHeight, frame.timestampMillis)
                } finally {
                    activeFrameContext = null
                    currentFrameForcedByOcr = false
                }
                val triggeredStop = currentFrameTriggeredStop
                if ((activeSessionId == sessionId || stopRequested.get() || triggeredStop) && !_state.value.paused &&
                    !manualPauseRequested.get() && request.lifecycleEpoch == lifecycleEpoch.get() &&
                    request.shopEvidenceVersion == shopEvidenceVersion
                ) {
                    _state.value = _state.value.copy(frameTiming = LabyrinthFrameTiming(
                        frameSequence = frame.frameSequence, captureConvertMillis = frame.captureConvertMillis,
                        captureToWorkerMillis = frame.capturedAtElapsedRealtimeMillis?.let { (completed.workerStartedMillis - it).coerceAtLeast(0) },
                        queueWaitMillis = frame.enqueuedAtElapsedRealtimeMillis?.let { (completed.workerStartedMillis - it).coerceAtLeast(0) },
                        visionMillis = completed.visionMillis,
                        sessionHandlingMillis = (System.nanoTime() - handlingStarted) / 1_000_000,
                        responseIntervalMillis = effectiveDetailIntervalMillis(), queue = frameQueueMetrics.snapshot(),
                        nodeScanHoldReason = lastNodeScanHoldReason,
                        nodeScanQueryTimestampMillis = lastNodeScanQueryTimestampMillis,
                        roleRound = roleRewardRound.snapshot(),
                        bossTabAction = pendingBattleTeamAction?.switchReceipt?.snapshot() ?: lastBossTabDiagnostic,
                        discardedRoleDecisionResults = discardedRoleDecisions.get() + rolePlanning.discarded,
                        fastVisionMillis = request.fastObservation?.elapsedMillis,
                        fastReusedInDetail = request.fastObservation != null,
                        stageMillis = enrichedResult.stageMillis,
                    ))
                    val publisher = debugFramePublisher
                    if (publisher != null) {
                        // All presentation/state is built on T2; worker reads only captured values.
                        val stateSnapshot = _state.value
                        val presentation = buildOverlayPresentation(sessionId)
                        if (stopRequested.get() || triggeredStop) {
                            publisher(frame, stateSnapshot, enrichedResult, presentation)
                        } else {
                            val diagnosticLease = frameLease.retain()
                            diagnosticLane.offer(close = { diagnosticLease.close() }) {
                                publisher(diagnosticLease.value, stateSnapshot, enrichedResult, presentation)
                            }
                        }
                    }
                }
            } else publishWaitingForGameForeground(sessionId)
            publishBalancedDiagnostics()
        },
        failure = { error -> handleFrameFailure(sessionId, error) },
        changed = ::publishBalancedDiagnostics,
        intervalMillis = ::effectiveDetailIntervalMillis, recycle = ::recycle,
        timestampMillis = { frame -> frame.timestampMillis }, workerClock = MonotonicClock::elapsedRealtime,
        foregroundReady = { _state.value.dryRun || actionTargetReady() },
        onNotForeground = { publishWaitingForGameForeground(sessionId) },
    )

    private fun observeBalancedFast(sessionId: AutomationSessionId, fast: LabyrinthFastFrameObservation) {
        check(LabyrinthFourThreadRuntime.isControlThread())
        if (activeSessionId != sessionId || _state.value.paused || manualPauseRequested.get() || stopRequested.get()) return
        val previous = latestFastObservation
        if (previous != null && fast.timestampMillis < previous.timestampMillis) return
        val resized = previous != null && (previous.width != fast.width || previous.height != fast.height)
        observeEquipmentLayer(fast.specialEquipment?.stage, fast.timestampMillis)
        latestFastObservation = fast
        balancedFastCount++
        firstFrameWatchdog?.cancel(); firstFrameWatchdog = null
        val refreshTransactionPending = shopDomain.hasPendingRefreshTransaction()
        val modal = if (refreshTransactionPending) shopDomain.refreshConfirmationRect(fast) else null
        if (refreshTransactionPending && (modal == null || modal != previous?.let(shopDomain::refreshConfirmationRect))) {
            refreshModalChangedAt = fast.timestampMillis
            shopDomain.revoke("refresh_modal_changed")
        }
        // The same dual-button overlay can alternate between UNKNOWN, SHOP, purchase and exit.
        // Its cheap background label cannot invalidate the full semantic read of that overlay.
        val page = if (modal != null) LabyrinthEntryPageState.UNKNOWN else fast.observation.state
        if (page != LabyrinthEntryPageState.SHOP) shopScan.onNonShopFrame(fast.timestampMillis)
        if (page != LabyrinthEntryPageState.NODE_SELECTION) resetNodeSelectionSteady()
        var positiveChanged = false
        if (resized) balancedPendingPositivePage = null
        when {
            page == LabyrinthEntryPageState.UNKNOWN || page == balancedPositivePage -> balancedPendingPositivePage = null
            balancedPositivePage == null -> {
                balancedPositivePage = page
                balancedPendingPositivePage = null
                positiveChanged = true // First definite page establishes the initial scene immediately.
            }
            balancedPendingPositivePage != page -> {
                // A pending positive page already contradicts an old node tap waiting on Main.
                // Revoke only node input now; retain the existing two-frame planning scene gate.
                nodeActionEvidence.invalidate()
                balancedPendingPositivePage = page
                balancedPendingPositiveAt = fast.timestampMillis
                balancedPendingPositiveSequence = fast.frameSequence
            }
            (fast.frameSequence != balancedPendingPositiveSequence || fast.frameSequence == 0L) &&
                fast.timestampMillis - balancedPendingPositiveAt >= 180L -> {
                balancedPositivePage = page
                balancedPendingPositivePage = null
                positiveChanged = true
            }
        }
        // Geometry is definite immediately; a different cheap positive page needs two captures.
        if (resized || positiveChanged) {
            balancedSceneEpoch++
            invalidateBalancedPlanning()
        }
        val current = _state.value
        _state.value = current.copy(receivedFrameCount = current.receivedFrameCount + 1)
        publishBalancedDiagnostics()
        runCatching { fastFramePublisher?.invoke(fast, _state.value) }
    }

    private fun invalidateBalancedPlanning(preserveShopPlanning: Boolean = false) {
        nodeActionEvidence.invalidate()
        nodeConflictRecovery.reset()
        resetPendingNodeClickStability()
        revokeDomainInput("scene_invalidated")
        if (!balancedMode) return
        lastBattleTeamRecommendationKey = null
        invalidateEventPermission("scene_invalidated")
        if (!preserveShopPlanning) shopPlanning.invalidate()
        rolePlanning.invalidate(); freeRolePlanning.invalidate(); eventPlanning.invalidate(); battlePlanning.invalidate(); battleRetryPlanning.invalidate()
    }

    private fun publishBalancedDiagnostics() {
        if (!balancedMode) return
        check(LabyrinthFourThreadRuntime.isControlThread())
        val pipeline = balancedPipeline
        val fast = latestFastObservation
        _state.value = _state.value.copy(balancedDiagnostics = LabyrinthBalancedDiagnostics(
            controlThread = true, fastObservationCount = balancedFastCount,
            fastFrameSequence = fast?.frameSequence, fastTimestampMillis = fast?.timestampMillis,
            fastPage = fast?.observation?.state?.name, fastElapsedMillis = fast?.elapsedMillis,
            detailFrameSequence = balancedDetailSequence, detailTimestampMillis = balancedDetailCapturedAt,
            detailActive = pipeline?.detailActive == true, detailQuiescent = pipeline?.detailActive != true,
            detailActorBusy = pipeline?.actorBusy == true, detailPending = pipeline?.detailPending == true,
            detailDiscardCount = balancedDetailDiscards, fastReplacementCount = pipeline?.fastReplacementCount ?: 0,
            plannerPendingCount = listOf(shopPlanning.busy, rolePlanning.busy, freeRolePlanning.busy, eventPlanning.busy, battlePlanning.busy, battleRetryPlanning.busy).count { it },
            plannerDiscardCount = shopPlanning.discarded + rolePlanning.discarded + freeRolePlanning.discarded + eventPlanning.discarded + battlePlanning.discarded + battleRetryPlanning.discarded,
            diagnosticActive = diagnosticLane.busy, diagnosticQuiescent = !diagnosticLane.busy,
            diagnosticPending = diagnosticLane.hasPending, diagnosticReplacementCount = diagnosticLane.replacements,
            staleActionBlockedCount = balancedStaleActionBlocks, sceneEpoch = balancedSceneEpoch,
            eventPlanning = eventPlanning.diagnostics(),
        ))
    }

    private fun enqueueLatestFrame(
        sessionId: AutomationSessionId,
        processor: (CapturedFrame) -> LabyrinthEntryFrameResult,
        frame: CapturedFrame,
    ) {
        frameQueueMetrics.seen()
        if (activeSessionId != sessionId || _state.value.paused || manualPauseRequested.get() || stopRequested.get()) {
            frameQueueMetrics.invalidDropped()
            recycle(frame)
            return
        }
        if (lastProcessedAt != Long.MIN_VALUE && frame.timestampMillis - lastProcessedAt < effectiveDetailIntervalMillis()) {
            frameQueueMetrics.intervalDropped()
            recycle(frame)
            return
        }
        lastProcessedAt = frame.timestampMillis

        frameQueueMetrics.accepted()
        val queued = frame.copy(enqueuedAtElapsedRealtimeMillis = MonotonicClock.elapsedRealtime())
        val replaced = queuedFrame.getAndSet(QueuedFrame(sessionId, processor, queued))
        replaced?.let { frameQueueMetrics.replaced(); recycle(it.frame) }
        ensureFrameWorker()
    }

    private fun ensureFrameWorker() {
        if (!frameWorkerRunning.compareAndSet(false, true)) return
        actionScope.launch {
            try {
                while (true) {
                    val next = queuedFrame.getAndSet(null) ?: break
                    onFrame(next.sessionId, next.processor, next.frame)
                }
            } finally {
                frameWorkerRunning.set(false)
                // Close the race where a frame arrives after the loop observes null but before
                // frameWorkerRunning becomes false.
                if (queuedFrame.get() != null) ensureFrameWorker()
            }
        }
    }

    private fun clearQueuedFrame() {
        queuedFrame.getAndSet(null)?.let { recycle(it.frame) }
    }

    private suspend fun onFrame(
        sessionId: AutomationSessionId,
        processor: (CapturedFrame) -> LabyrinthEntryFrameResult,
        frame: CapturedFrame,
    ) {
        if (activeSessionId != sessionId || _state.value.paused || manualPauseRequested.get() || stopRequested.get()) {
            recycle(frame)
            return
        }
        val sessionState = _state.value
        if (!sessionState.dryRun && !actionTargetReady()) {
            pauseBattleTeamStallForForeground()
            val message = "等待游戏切到前台，自动会话保持运行"
            if (sessionState.message != message) {
                _state.update { it.copy(message = message) }
                runCatching {
                    overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                }.onFailure { error ->
                    handleFrameFailure(sessionId, error)
                }
            }
            recycle(frame)
            return
        }
        val frameWidth = frame.bitmap.width
        val frameHeight = frame.bitmap.height
        _state.update { it.copy(receivedFrameCount = it.receivedFrameCount + 1) }
        val workerStarted = MonotonicClock.elapsedRealtime()
        val frameGeneration = roleDecisionGeneration.get()
        val frameShopVersion = shopEvidenceVersion
        val ocrEvidence = currentOcrEvidence()
        currentFrameTriggeredStop = false
        activeFrameContext = ActiveFrameContext(sessionId, frame, result = null)
        runCatching {
            lastNodeScanHoldReason = null
            lastNodeScanQueryTimestampMillis = null
            val refinementContext = initial1088RefinementContext().copy(
                capturedAtMillis = frame.timestampMillis, frameSequence = frame.frameSequence)
            val visionStarted = System.nanoTime()
            val result = try {
                nodeScanFrameTimestampMillis = frame.timestampMillis
                LabyrinthBalancedVisionContext.withInitial1088RefinementContext(refinementContext, ocrEvidence) {
                    processor(frame)
                }.copy(initial1088RefinementContext = refinementContext)
            } finally { nodeScanFrameTimestampMillis = null }
            activeFrameContext = ActiveFrameContext(sessionId, frame, result)
            val measuredVisionMillis = (System.nanoTime() - visionStarted) / 1_000_000
            val handlingStarted = System.nanoTime()
            // stop()/pause may run while an expensive frame is being recognized. Never let that
            // stale result mutate a stopped/paused session or publish stale diagnostics.
            if (activeSessionId != sessionId || _state.value.paused || roleDecisionGeneration.get() != frameGeneration ||
                frameShopVersion != shopEvidenceVersion || ocrEvidence != currentOcrEvidence() ||
                frame.timestampMillis <= maxOf(shopRequiredCapturedAfter, ocrEvidence.eventSubmittedAt)) return@runCatching
            processFrameResult(
                sessionId = sessionId,
                result = result,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                timestampMillis = frame.timestampMillis,
            )
            if ((activeSessionId == sessionId || stopRequested.get() || currentFrameTriggeredStop) && !_state.value.paused &&
                !manualPauseRequested.get() && roleDecisionGeneration.get() == frameGeneration &&
                frameShopVersion == shopEvidenceVersion && frame.timestampMillis > shopRequiredCapturedAfter
            ) {
                _state.value = _state.value.copy(frameTiming = LabyrinthFrameTiming(
                    frameSequence = frame.frameSequence,
                    captureConvertMillis = frame.captureConvertMillis,
                    captureToWorkerMillis = frame.capturedAtElapsedRealtimeMillis?.let { (workerStarted - it).coerceAtLeast(0L) },
                    queueWaitMillis = frame.enqueuedAtElapsedRealtimeMillis?.let { (workerStarted - it).coerceAtLeast(0L) },
                    visionMillis = measuredVisionMillis,
                    sessionHandlingMillis = (System.nanoTime() - handlingStarted) / 1_000_000,
                    responseIntervalMillis = responseIntervalMillis,
                    queue = frameQueueMetrics.snapshot(),
                    nodeScanHoldReason = lastNodeScanHoldReason,
                    nodeScanQueryTimestampMillis = lastNodeScanQueryTimestampMillis,
                    roleRound = roleRewardRound.snapshot(),
                    bossTabAction = pendingBattleTeamAction?.switchReceipt?.snapshot() ?: lastBossTabDiagnostic,
                    discardedRoleDecisionResults = discardedRoleDecisions.get(),
                ))
                debugFramePublisher?.invoke(
                    frame,
                    _state.value,
                    result,
                    buildOverlayPresentation(sessionId),
                )
            }
        }.onFailure { error ->
            handleFrameFailure(sessionId, error)
        }
            .also {
                activeFrameContext = null
                currentFrameTriggeredStop = false
                recycle(frame)
            }
    }

    private fun handleFrameFailure(sessionId: AutomationSessionId, error: Throwable) {
        if (activeSessionId != sessionId) return
        val reason = "入口识别失败：${error.message ?: "未知错误"}"
        _state.value = _state.value.copy(message = reason)
        captureActiveIncident(sessionId, reason)
        requestStopAfterFailure(sessionId, reason)
    }

    private fun captureActiveIncident(sessionId: AutomationSessionId, reason: String) {
        val capture = incidentCapture ?: return
        val active = activeFrameContext?.takeIf { it.sessionId == sessionId && !it.frame.bitmap.isRecycled } ?: return
        if (!terminalIncidentCaptured.compareAndSet(false, true)) return
        val result = active.result ?: LabyrinthEntryFrameResult(
            observation = LabyrinthEntryPageObservation(
                state = LabyrinthEntryPageState.UNKNOWN,
                confidence = 0.0,
                stateScores = emptyMap(),
                anchorScores = LabyrinthAnchorScores(emptyMap()),
                reason = reason,
            ),
            matchedFeatures = emptyList(),
            elapsedMillis = 0L,
            frameWidth = active.frame.bitmap.width,
            frameHeight = active.frame.bitmap.height,
        )
        val snapshot = _state.value.copy(message = reason)
        val presentation = buildOverlayPresentation(sessionId)
        runCatching { capture(reason, active.frame, snapshot, result, presentation) }
    }

    private suspend fun processFrameResult(
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
        frameWidth: Int,
        frameHeight: Int,
        timestampMillis: Long,
    ) {
        if (activeSessionId != sessionId || timestampMillis <= shopRequiredCapturedAfter ||
            _state.value.paused || manualPauseRequested.get() || stopRequested.get() ||
            (balancedMode && balancedDetailEpoch != balancedSceneEpoch)) return
        if (result.observation.state != LabyrinthEntryPageState.SHOP) shopScan.onNonShopFrame(timestampMillis)
        val foregroundPausedAt = battleTeamForegroundPausedAt
        if (foregroundPausedAt != Long.MIN_VALUE) {
            if (timestampMillis <= foregroundPausedAt) return
            if (battleTeamPageStallSince != Long.MIN_VALUE) {
                battleTeamPageStallSince += timestampMillis - foregroundPausedAt
            }
            battleTeamForegroundPausedAt = Long.MIN_VALUE
        }
        if (!observeEquipmentLayer(result.specialEquipment?.stage, timestampMillis)) return
        if (result.observation.state != LabyrinthEntryPageState.NODE_SELECTION) resetNodeSelectionSteady()
        val processingShopVersion = shopEvidenceVersion
        logInitial1088Refinement(result, timestampMillis)
        eventCapturedAt = timestampMillis
        eventFrameGeometryValid = frameWidth > 0 && frameHeight > 0 && result.frameWidth == frameWidth && result.frameHeight == frameHeight
        eventDomain.beginFrame(balancedDetailSequence ?: (_state.value.frameCount + 1), timestampMillis, balancedSceneEpoch,
            result.observation.state.name, result.eventChoiceSelection,
            result.eventOcrDiagnostics?.takeIf { it.status == "NO_CATALOG_MATCH" }?.rawText,
            if (eventFrameGeometryValid) frameWidth else 0, if (eventFrameGeometryValid) frameHeight else 0, kernelRouteCause)
        val refreshModal = shopDomain.hasPendingRefreshTransaction() && shopDomain.refreshConfirmationRect(result) != null
        val identity = (if (refreshModal) LabyrinthEntryPageState.UNKNOWN else result.observation.state) to balancedSceneEpoch
        val nodeEvidenceDimensionsChanged =
            nodeEvidenceFrameWidth != frameWidth || nodeEvidenceFrameHeight != frameHeight
        if (kernelFrameIdentity != identity || !eventFrameGeometryValid || nodeEvidenceDimensionsChanged) {
            revokeDomainInput("frame_identity_changed")
            kernelFrameIdentity = identity
        }
        nodeEvidenceFrameWidth = frameWidth
        nodeEvidenceFrameHeight = frameHeight
        nodeActionEvidence.observe(
            capturedAtMillis = timestampMillis,
            currentFrameVerified = result.nodeEvidenceSource.currentFrameVerified &&
                result.observation.state == LabyrinthEntryPageState.NODE_SELECTION &&
                result.nodeMoveConfirmation == null && frameWidth > 0 && frameHeight > 0 &&
                result.frameWidth == frameWidth && result.frameHeight == frameHeight,
        )
        if (nodeEvidenceDimensionsChanged || !nodeActionEvidence.isCurrentFrame(timestampMillis)) {
            resetPendingNodeClickStability()
            nodeConflictRecovery.reset()
        }
        fenceEventActionAgainstFrame(sessionId, result, frameWidth, frameHeight)
        if (!eventDomain.isCurrent(result.eventChoiceSelection?.sourceCatalog)) {
            invalidateEventPermission("catalog_replaced")
            _state.value = _state.value.copy(eventChoiceDecision = LabyrinthEventChoiceDecision.Wait("事件目录已更新，等待新帧"))
            return
        }
        firstFrameWatchdog?.cancel()
        firstFrameWatchdog = null
        if (result.frameWidth != frameWidth || result.frameHeight != frameHeight) {
            nodeLog(
                "frame-size-mismatch callback=${frameWidth}x${frameHeight} " +
                    "result=${result.frameWidth}x${result.frameHeight}",
                warning = true,
            )
        }

        if (recoveryDomain.evaluateActionLatch(actionInFlight.get(), actionInFlightSince, timestampMillis,
                eventDomain.currentFrame) != null) {
            val heldFor = timestampMillis - actionInFlightSince
            endGuardedAction()
            finishFromPlanner(
                sessionId,
                "动作执行超过${heldFor / 1000}秒未返回（手势可能未落地），已释放动作锁并停止以保留诊断状态",
            )
            return
        }
        val current = _state.value
        val previousPage = current.lastResult?.observation?.state
        _state.value = current.copy(
            frameCount = current.frameCount + 1,
            lastResult = result,
            shopRefreshDiagnostics = if (isShopRefreshPending()) current.shopRefreshDiagnostics else emptyMap(),
            initial1088Recovery = null,
            nodeBindings = null,
            pathBDecisionSummary = current.pathBDecisionSummary?.takeIf {
                previousPage == result.observation.state ||
                    (previousPage != null && labyrinthPageUiOwner(previousPage) == LabyrinthPageUiOwner.SHOP &&
                        labyrinthPageUiOwner(result.observation.state) == LabyrinthPageUiOwner.SHOP)
            },
            message = if (result.observation.state == LabyrinthEntryPageState.UNKNOWN) {
                "未知或低置信度页面，动作已禁用"
            } else {
                "页面识别已更新"
            },
            frameTrace = LabyrinthFrameTrace(
                expectedPages = LabyrinthEntryPageState.entries.map(LabyrinthEntryPageState::name),
                nodeSearchWindowCount = result.nodeSearchWindowCount,
            ),
        )
        val pageState = result.observation.state
        // Statistics never take ownership from the original settlement flow.
        if (!current.dryRun) {
            runScoreCollector.observe(pageState, result.runResultScore, timestampMillis)
        }
        if (pageState != LabyrinthEntryPageState.CHARACTER_JOINED) joinedPopup.reset()
        if (clock() < channelPromptVisibleUntil) {
            nodeActionEvidence.invalidate()
            resetPendingNodeClickStability()
            nodeConflictRecovery.reset()
            invalidateEventPermission("channel_prompt")
            revokeDomainInput("channel_prompt")
            recoveryDomain.evaluateSessionBlock(result, lastObservedPageState, activeNodeType, lastPostEntryActionAt,
                frameWidth, frameHeight, timestampMillis, current.dryRun, channelPromptActive = true,
                parentEvent = eventDomain.currentFrame)
            // The channel prompt poll owns the screen; nothing behind the dialog may be tapped.
            channelPromptMessage?.let { message -> _state.value = _state.value.copy(message = message) }
            return
        }
        if (
            handleSessionBlockFrame(
                sessionId = sessionId,
                result = result,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                timestampMillis = timestampMillis,
                dryRun = current.dryRun,
            )
        ) {
            resetReturnedToStartTracking()
            nodeActionEvidence.invalidate()
            resetPendingNodeClickStability()
            nodeConflictRecovery.reset()
            invalidateEventPermission("session_blocked")
            mapDomain.revokeFrameAction("session_blocked")
            battleDomain.revokeFrameAction("session_blocked")
            rewardTail.revokeFrameAction("session_blocked")
            shopDomain.revoke("session_blocked")
            settlementDomain.invalidateTap("session_blocked")
            return
        }
        if (waitingForManualResume(sessionId, result, timestampMillis)) return
        if (!current.dryRun && entryPhaseComplete &&
            handlePostEntryReturnedToStartFlow(sessionId, pageState, timestampMillis)
        ) {
            return
        }
        if (pageState == LabyrinthEntryPageState.NODE_SELECTION || skipRoleRewardJoinedRecognition &&
            !labyrinthKeepsRoleRewardBatchOnPage(pageState, labyrinthIsRoleRewardPage(result))
        ) {
            skippedRoleRewardJoinedRemaining = 0
            skipRoleRewardJoinedRecognition = false
        }
        if (pageState == LabyrinthEntryPageState.NODE_SELECTION) freeRoleJoinedAccountedIds = emptySet()
        if (!current.dryRun && activeNodeType == null && activeNodeArea == null &&
            (labyrinthPageUiOwner(pageState) == LabyrinthPageUiOwner.SHOP || result.nodeMoveConfirmation != null)) {
            // Restore before any balance anchor, purchase observer or generic dialog can see this frame.
            val node = labyrinthPersistedShopNode(validatedRoute)
            if (node != null && pendingRefreshFor(node.blockId) != null) resumeShopNode(node)
        }
        if (!current.dryRun && handleShopRefreshConfirmationFrame(sessionId, result, timestampMillis)) return
        val shopJoinedReward = labyrinthShopJoinedRewardOwnsRoute(result, shopDomain.imprintRewardConfirmedAt, timestampMillis)
        if (!current.dryRun &&
            !entryPhaseComplete &&
            (shopJoinedReward || (existingRunResumeHandoffArmed && labyrinthResumedRunRewardPageOwnsRoute(result)))
        ) {
            // Resuming an existing run can restore directly into an unfinished reward batch.
            // Do not let the opening invitation planner interpret that CHARACTER_JOINED page.
            entryPhaseComplete = true
            existingRunResumeHandoffArmed = false
            reentryRequiresActiveRun = false
            reentryInterruptedInFinalSettlement = false
            roleRewardBatchActive = true
            if (pageState == LabyrinthEntryPageState.CHARACTER_JOINED) {
                roleRewardJoinedSequenceStarted = true
                characterAcquisitionActive = true
                characterAcquisitionClicks = 0
                characterAcquisitionStartedAt = timestampMillis
                lastCharacterAcquisitionActionAt = Long.MIN_VALUE
            }
            _state.value = _state.value.copy(
                message = if (pageState == LabyrinthEntryPageState.CHARACTER_JOINED) {
                    if (shopJoinedReward) "商店印记触发角色加入，已交接奖励流程"
                    else "继续挑战后恢复到角色加入奖励，已交接连续奖励链"
                } else {
                    "继续挑战后恢复到角色奖励选择，已交接连续奖励链"
                },
            )
            nodeLog("existing-run resume handed off directly to role reward page: ${pageState.name}")
        }
        val routeHasPassedOpening = labyrinthRouteHasPassedOpening(
            nodeSession?.getState(),
            hasNodeTransition = pendingNodeTransition != null || activeNodeType != null,
        )
        if (!current.dryRun && labyrinthShouldResumeOpeningSelection(
                entryPhaseComplete = entryPhaseComplete,
                result = result,
                routeActive = routeHasPassedOpening,
            )
        ) {
            entryPhaseComplete = false
            existingRunResumeHandoffArmed = false
            resetBattleWait()
            clearCharacterAcquisitionContext()
            clearRoleRewardBatchTracking()
            synchronized(actionPlannerLock) {
                actionPlanner = createActionPlanner()
            }
            nodeLog("opening-selection reclaimed entry flow after map handoff")
        }
        if (!current.dryRun) {
            // Destination recognition may confirm the just-dispatched node before its page-local
            // proposal is invalidated below.
            observeBattleSettlementFrame(result, timestampMillis)
            if (confirmPendingNodeTransition(sessionId, pageState, timestampMillis)) return
            if (pageState != LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION && pageState != LabyrinthEntryPageState.UNKNOWN &&
                pendingEventFreeRoleConfirmIds.isNotEmpty()) {
                alphaRupeeLedger.onAssetsConfirmed(pendingEventFreeRoleConfirmIds, emptyList(), timestampMillis, currentLedgerNode()?.blockId)
                freeRoleJoinedAccountedIds = if (pageState == LabyrinthEntryPageState.NODE_SELECTION) emptySet()
                    else pendingEventFreeRoleConfirmIds.mapTo(mutableSetOf(), ::canonicalLabyrinthRoleId)
                pendingEventFreeRoleConfirmIds = emptyList()
                forkReviewDirty.set(true)
            }
            observeLedgerEventOutcome(result, timestampMillis)
            synchronizeKernelEncounter(pageState, timestampMillis)
        }
        val preservePendingNodeMoveConfirmation = !current.dryRun &&
            labyrinthPreservesPendingNodeTransitionForMoveConfirmation(
                pageState = pageState,
                hasPendingNodeTransition = pendingNodeTransition != null,
                hasMoveConfirmation = result.nodeMoveConfirmation != null,
            )
        val preservePendingNodeTransitionAcrossPage = !current.dryRun &&
            pendingNodeTransition?.let { pending ->
                labyrinthPreservesPendingNodeTransitionAcrossPage(
                    pageState = pageState,
                    confirmationDispatchedAtMillis = pending.confirmationDispatchedAtMillis,
                    nowMillis = timestampMillis,
                    timeoutMillis = NODE_ENTRY_CONFIRMATION_TIMEOUT_MILLIS,
                    dispatchedAtMillis = pending.dispatchedAtMillis,
                )
            } == true
        val preservePendingNodeTransitionForMismatch = !current.dryRun &&
            pendingNodeTransition?.let { pending ->
                labyrinthPreservesPendingNodeTransitionForEntryMismatch(
                    mismatchFrames = nodeEntryMismatchFrames,
                    stableFrames = NODE_ENTRY_MISMATCH_STABLE_FRAMES,
                    confirmationDispatchedAtMillis = pending.confirmationDispatchedAtMillis,
                    nowMillis = timestampMillis,
                    timeoutMillis = NODE_ENTRY_CONFIRMATION_TIMEOUT_MILLIS,
                    dispatchedAtMillis = pending.dispatchedAtMillis,
                )
            } == true
        val confirmedTransitionTimedOut = !current.dryRun &&
            pendingNodeTransition?.confirmationDispatchedAtMillis?.let { confirmedAt ->
                !labyrinthConfirmsNodeEntry(pageState) &&
                    pageState in setOf(
                        LabyrinthEntryPageState.UNKNOWN,
                        LabyrinthEntryPageState.NODE_MAP_VIEW,
                        LabyrinthEntryPageState.GAME_LOADING_PROGRESS,
                        LabyrinthEntryPageState.PRE_HOME_DATA_LOADING,
                    ) &&
                    (timestampMillis - confirmedAt).coerceAtLeast(0L) >= NODE_ENTRY_CONFIRMATION_TIMEOUT_MILLIS
            } == true
        if (confirmedTransitionTimedOut) {
            val pending = pendingNodeTransition
            if (pending != null) {
                nodeLog(
                    "node-entry-timeout target=${pending.label} after-confirmation page=${pageState.name} " +
                        "elapsed=${(timestampMillis - requireNotNull(pending.confirmationDispatchedAtMillis)).coerceAtLeast(0L)}ms",
                    warning = true,
                )
                pendingNodeTransition = null
                moveConfirmation.resetConfirmation()
                resetPendingNodeClickStability()
                finishFromPlanner(
                    sessionId,
                    "已确认移动到${pending.label}，但在限定时间内未识别到对应节点页面；已停止并保留诊断状态",
                )
                return
            }
        }
        if (pageState == LabyrinthEntryPageState.BATTLE_TEAM_SELECTION &&
            lastObservedPageState == LabyrinthEntryPageState.BATTLE_RESULT &&
            result.battleTeamSelection?.bossTeamIndex == null && combatContext?.kind == LabyrinthCombatKind.BOSS
        ) {
            // No tabs in this editor: advance the slot before building its recommendation and plan.
            combatContext = combatContext?.let { it.copy(teamIndex = it.teamIndex + 1) }
            _state.value = _state.value.copy(combatContext = combatContext)
        }
        invalidatePreviousPageState(
            pageState = pageState,
            preservePendingNodeMoveConfirmation =
                preservePendingNodeMoveConfirmation ||
                    preservePendingNodeTransitionAcrossPage ||
                    preservePendingNodeTransitionForMismatch,
        )
        if (labyrinthClearsPostEntryUnknownTimer(result)) {
            postEntryUnknownSince = Long.MIN_VALUE
        }
        if (pageState == LabyrinthEntryPageState.BATTLE_IN_PROGRESS ||
            pageState == LabyrinthEntryPageState.BATTLE_RESULT
        ) {
            awaitingRetryBattleAfterFailure = false
        }
        if (!current.dryRun && pendingBattleTeamAction?.switchReceipt != null &&
            handleUnconfirmedBattleTeamActionFrame(sessionId, result, timestampMillis)) return
        synchronizeBossEditor(result)
        if (pageState == LabyrinthEntryPageState.CHARACTER_JOINED) {
            lastJoinedObservedSlotCount = if (skipRoleRewardJoinedRecognition && result.characterMatches.isEmpty()) {
                activeFrameContext?.frame?.bitmap?.let { bitmap ->
                    com.landosol.toolbox.labyrinth.vision.joinedOccupiedSlotCount(bitmap.width, bitmap.height, bitmap::getPixel)
                } ?: 0
            } else result.characterMatches.count { it.occupied }
            if (!skipRoleRewardJoinedRecognition) joinedPopup.observe(result.characterMatches, timestampMillis)
        }
        observeRelicIdentities(result, timestampMillis)
        applyRelicCancellations(relicStackLedger)
        val stagedRelics = relicStackLedger.fork()
        refreshRelicStackCalibration(result, stagedRelics)
        if (!persistObservation(sessionId, result, timestampMillis, stagedRelics)) return
        if (activeSessionId != sessionId || _state.value.paused || processingShopVersion != shopEvidenceVersion ||
            (balancedMode && (manualPauseRequested.get() || stopRequested.get() || balancedDetailEpoch != balancedSceneEpoch))) return
        if (pageState == LabyrinthEntryPageState.CHARACTER_JOINED && !current.dryRun && !openingInviteOwnsJoinedPopup() && !skipRoleRewardJoinedRecognition &&
            holdJoinedPopup(sessionId, result, timestampMillis)) return
        if (holdRelicRewardReceipt(sessionId, result, timestampMillis)) return
        if (!observeRoleRewardRound(sessionId, result, timestampMillis)) return
        if (!refreshRoleRewardChoiceDecision(sessionId, result, frameWidth, frameHeight)) return
        if (activeSessionId != sessionId || _state.value.paused || stopRequested.get()) return
        val persistedCurrentNode = labyrinthPersistedCurrentNode(validatedRoute)
        val resumedShopNode = when {
            persistedCurrentNode?.blockType == LabyrinthNodeTypes.SHOP -> persistedCurrentNode
            labyrinthPageUiOwner(pageState) == LabyrinthPageUiOwner.SHOP -> labyrinthPersistedShopNode(validatedRoute)
            else -> null
        }
        // A resumed run can reopen straight on a shop page, where no node tap ever wrote the area.
        // Area 4's shop is the area-last point so its persisted cursor already flipped to Area 5
        // START; restore that preceding SHOP node while a shop page is visible so Area 4 is never
        // misjudged as Area 5 and coin/shelf ledger writes stay bound to the real shop blockId.
        if (activeNodeType == null && activeNodeArea == null && resumedShopNode != null &&
            pendingRefreshFor(resumedShopNode.blockId) == null) {
            // Pending visits wait for actual shop UI above, even if login starts on a saved SHOP node.
            resumeShopNode(resumedShopNode)
        }
        if (pageState == LabyrinthEntryPageState.SHOP && !shopDomain.refreshOwnsWallet() &&
            result.nodeMoveConfirmation == null && result.shopRefreshDialog == null) {
            result.shopObservation?.let { shop ->
                val block = currentLedgerNode()?.blockId
                alphaRupeeLedger.onShopCoinsObserved(shop.coinBalance, shop.coinBalanceConfirmed, timestampMillis, block)
                if (shopDomain.shopScan.wholeShelfItems().isEmpty()) observeLedgerShelf(shop, block, timestampMillis)
                syncAlphaRupeeState()
            }
        }
        refreshEventChoiceDecision(sessionId, result)
        if (current.dryRun && pathBPlanningEnabled) {
            when (pageState) {
                LabyrinthEntryPageState.RELIC_CHOICE -> currentRelicChoice(result)?.let(::publishRelicPlanningDecision)
                LabyrinthEntryPageState.SHOP -> currentShopDecision(result)?.let { decision ->
                    val slot = shopPolicy.planningSlot
                    val key = shopPolicy.requestedPlanningKey
                    if (slot != null && key != null && slot.isReadyFor(key)) {
                        if (shopCapturedAt(timestampMillis) <= slot.readyAt) return@let
                        if (decision !is LabyrinthShopDecision.Wait || decision.kind != LabyrinthShopWaitKind.PLANNING) {
                            slot.confirmConsumed(key)
                        }
                    }
                    publishShopPlanningDecision(decision)
                }
                else -> Unit
            }
        }
        // Check before the EX filter scan, which can already dispatch editor input.
        if (!current.dryRun && entryPhaseComplete &&
            (pageState == LabyrinthEntryPageState.BATTLE_CHALLENGE || pageState == LabyrinthEntryPageState.BATTLE_TEAM_SELECTION)
        ) {
            val node = currentLedgerNode() ?: nodeSession?.currentNode()
            val extreme = combatContext?.kind == LabyrinthCombatKind.EX || result.exEncounter?.extremeChallenge == true ||
                node?.blockType == LabyrinthNodeTypes.EX_BATTLE
            val owned = labyrinthBattlePlanningRoster(_state.value.joinedCharacters, lastKnownJoinedCharacters)
                .map { canonicalLabyrinthRoleId(it.characterId) }.toSet()
            labyrinthUnderstrengthVeryHardReason(node?.area, node?.column, extreme, node?.blockType,
                owned.size, (owned - unavailableBattleCharacterIds).size)?.let { reason ->
                pauseForManualTakeover(sessionId, reason)
                return
            }
        }
        refreshEffectiveCharacterScan(sessionId, result, frameWidth, frameHeight, timestampMillis)
        refreshBattleTeamRecommendation(sessionId, pageState, result.battleTeamSelection)
        refreshBattleTeamSelectionPlan(sessionId, pageState, result.battleTeamSelection)
        overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
        if (!current.dryRun && entryPhaseComplete &&
            handleBattleWaitFrame(sessionId, result, timestampMillis)
        ) return
        val relicDetail = result.relicDetailObservation
        val relicDetailHoldsFrame = relicDetail != null && labyrinthRelicDetailHoldsFrame(result,
            entering = !current.dryRun && !entryPhaseComplete && !specialEquipmentAwaitsDialog() &&
                isEntryRedundancyOcrEligible(result))
        if (relicDetailHoldsFrame && !current.dryRun && specialEquipmentAwaitsDialog()) {
            // 「特别装备」正等着弹窗1/弹窗2 出现时，弹窗显现/关闭的过渡帧与「系列效果一览」共用同一套
            // 面板外观，识别器在过渡帧上给不出 stage，这一帧就会被下面的系列详情持帧判定整帧吞掉——
            // 本轮等的正是这个弹窗。所以只等一帧：不持帧、不点击，也不推进系列详情的持帧计时。
            publishSpecialEquipmentMessage(
                "特别装备：等待弹窗出现，暂不执行点击（当前画面与系列详情面板外观相同）",
            )
            return
        }
        if (relicDetail != null && relicDetailHoldsFrame) {
            // This popup is only ever opened by hand, and the run deliberately does not close it
            // so the operator can read it. That made it an unbounded wait: a popup left open (or
            // one the classifier keeps seeing) parked the route with no deadline at all. Reading
            // it is still uninterrupted for as long as anyone plausibly needs.
            if (relicDetailHoldSince == Long.MIN_VALUE) relicDetailHoldSince = timestampMillis
            val heldFor = timestampMillis - relicDetailHoldSince
            if (heldFor >= RELIC_DETAIL_HOLD_TIMEOUT_MILLIS) {
                finishFromPlanner(
                    sessionId,
                    "系列详情弹窗持续${heldFor / 1000}秒未关闭，路线无法继续；已停止并保留诊断状态",
                )
                return
            }
            _state.value = _state.value.copy(message = if (relicDetail.titleConfirmed) {
                "系列详情核对中：只更新已确认的可见系列；可手动滚动，关闭后继续路线"
            } else "正在确认系列详情弹窗，暂不执行点击")
            overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
            return
        }
        relicDetailHoldSince = Long.MIN_VALUE
        if (!current.dryRun && pageState == LabyrinthEntryPageState.NODE_SELECTION && relicChoiceCommitted && pendingRelicSelection != null) {
            _state.value = _state.value.copy(message = "正在确认遗物获得结果")
            overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
            return
        }
        if (!current.dryRun && pageState == LabyrinthEntryPageState.NODE_SELECTION &&
            result.nodeMoveConfirmation == null && relicStackLedger.waitingForMap(timestampMillis)
        ) {
            if (lastRelicMapRereadAt == Long.MIN_VALUE) lastRelicMapRereadAt = timestampMillis
            if (relicMapRereads < 1 && timestampMillis - lastRelicMapRereadAt >= 5_000L) {
                relicEvidenceVersion++
                relicStackLedger.beginMapReread()
                lastRelicMapRereadAt = timestampMillis
                relicMapRereads++
            }
            _state.value = _state.value.copy(message = "正在复核地图系列层数")
            overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
            return
        }
        if (!current.dryRun && result.nodeMoveConfirmation != null && pendingNodeTransition == null) {
            // Read persistent chrome before considering the generic modal recovery. A shop exit
            // confirmation can briefly classify as UNKNOWN but still has the shop behind it; it
            // must never manufacture a pending route transition to the next Boss/node.
            val shopBackground = labyrinthShopBackgroundVisible(result)
            val recoverableTarget = nodeSession?.uniqueReachableRouteTarget()
            val canRecover = recoverableTarget != null &&
                labyrinthCanRecoverOrphanNodeMoveConfirmation(
                    pageState = pageState,
                    confirmationConfidence = result.nodeMoveConfirmation.confidence,
                    hasUniqueReachableRouteTarget = true,
                    shopBackgroundVisible = shopBackground,
                )
            if (canRecover && recoverableTarget != null) {
                recoverPendingNodeTransitionFromMoveConfirmation(
                    sessionId = sessionId,
                    session = requireNotNull(nodeSession),
                    blockId = recoverableTarget.blockId,
                    blockType = recoverableTarget.blockType,
                    area = recoverableTarget.area,
                    timestampMillis = timestampMillis,
                    confidence = result.nodeMoveConfirmation.confidence,
                )
            } else if (nodeSession != null && entryPhaseComplete) {
                // A modal nobody asked for and nobody can adopt (a stray tap while the route has
                // several reachable successors). Every map gesture would land on the dialog, so
                // the node search below must not run; press the dialog's cancel button instead.
                // The shop exit dialog shares this chrome; while shop controls are visible the
                // dialog is the shop handler's and must be left alone.
                if (moveConfirmation.handleOrphan(sessionId, pageState, result.nodeMoveConfirmation.cancelButtonRect,
                        timestampMillis, labyrinthShopBackgroundVisible(result))) return
            }
        } else if (result.nodeMoveConfirmation == null) {
            moveConfirmation.observeClearFrame()
        }
        if (!current.dryRun && labyrinthNodeMoveConfirmationOwnsFrame(
                pageState = pageState,
                hasPendingNodeTransition = pendingNodeTransition != null,
            )
        ) {
            if (moveConfirmation.handleFrame(sessionId, result, pendingNodeTransition, timestampMillis)) {
                return
            }
        }
        if (isEventFreeRoleSelection(result)) {
            if (activeNodeType == null && persistedCurrentNode?.blockType == LabyrinthNodeTypes.EVENT) {
                activeNodeType = LabyrinthNodeTypes.EVENT
                activeNodeArea = persistedCurrentNode.area
                resetExEncounter()
            }
            if (current.dryRun) {
                if (_state.value.message != "事件自由选角页：Dry Run 不点击") {
                    _state.value = _state.value.copy(message = "事件自由选角页：Dry Run 不点击")
                }
            } else {
                handleEventFreeRoleSelection(sessionId, result, timestampMillis)
            }
            return
        }
        val nodeReplayActive = nodeExecutionConfigured() &&
            (if (current.dryRun) pageState == LabyrinthEntryPageState.NODE_SELECTION else entryPhaseComplete)
        // A one-button 确认 dialog is drawn over the map, so the page classifier still reports
        // NODE_SELECTION and the branch below would hand the frame to the node search. 2026-09-18
        // live: the 「无法获得报酬」 popup after an event sat open while the run swiped the map
        // looking for 普通战斗#40501 for 279 actions. The dialog was recognised the whole time --
        // its 确认 button scored 0.985 -- but the only code that acts on it lives in the
        // post-entry page handler, which a NODE_SELECTION frame never reaches. A modal owns the
        // frame: nothing behind it can be clicked, and no map gesture can reach the map.
        val genericConfirmOwnsFrame = !current.dryRun &&
            result.entryRedundancy?.kind != LabyrinthEntryRedundancyKind.BIRTHDAY_STORY_UNLOCKED &&
            labyrinthGenericConfirmDialogRect(result) != null
        // 「特别装备」弹窗是编组页之上的模态：它自己的按钮与上面共享的「确认」模板互相干扰，而压暗
        // 底层页之后页面分类可能落到 UNKNOWN，那条路根本到不了编组页处理器。所以这一支**必须排在
        // genericConfirmOwnsFrame 之前**，并且只凭观测的 stage（或本轮已武装）进入，与当帧 pageState
        // 无关。流程没接管（返回 false）时不改变任何既有分支的行为。
        val specialEquipmentOwnsFrame = !current.dryRun &&
            (
                result.specialEquipment?.stage != null ||
                    specialEquipmentFlowStage != LabyrinthSpecialEquipmentFlowStage.INACTIVE
                )
        if (
            specialEquipmentOwnsFrame &&
            handleSpecialEquipmentFlowFrame(sessionId, result, timestampMillis)
        ) {
            return
        }
        when {
            genericConfirmOwnsFrame ->
                handlePostEntryPage(sessionId, result, frameWidth, frameHeight, timestampMillis)

            shopJoinedReward && !current.dryRun ->
                handlePostEntryPage(sessionId, result, frameWidth, frameHeight, timestampMillis)
            nodeReplayActive && pageState == LabyrinthEntryPageState.NODE_SELECTION &&
                (current.dryRun || postBossStage == LabyrinthPostBossStage.NONE) ->
                handleNodeSelectionFrame(sessionId, result, frameWidth, frameHeight, timestampMillis)

            // 入口流程已交接给路线执行：点击节点后出现的事件页在这里处理，
            // 处理完回到节点页继续走路线。
            nodeReplayActive ->
                if (!current.dryRun) {
                    handlePostEntryPage(sessionId, result, frameWidth, frameHeight, timestampMillis)
                }

            !current.dryRun ->
                handleActionDecision(sessionId, result, frameWidth, frameHeight, timestampMillis)
        }
    }

    private fun armFirstFrameWatchdog(sessionId: AutomationSessionId) {
        firstFrameWatchdog?.cancel()
        firstFrameWatchdog = actionScope.launch {
            delay(FIRST_FRAME_TIMEOUT_MILLIS)
            if (activeSessionId != sessionId || _state.value.paused || manualPauseRequested.get()) return@launch
            val current = _state.value
            if (current.lastResult != null || current.frameCount > 0) return@launch
            val captureRunning = captureActive()
            val currentOwner = CaptureFrameBus.currentOwner()
            val reason = when {
                current.receivedFrameCount > 0 ->
                    "5秒未完成首帧识别：已收到${current.receivedFrameCount}个原始截图，首帧处理卡住或过慢"

                !captureRunning ->
                    buildString {
                        append("5秒未收到首帧：屏幕捕获已停止")
                        CaptureStateRegistry.lastStopReason()?.let { append("（$it）") }
                        append("，请在设备页重新连接并检查横屏预览")
                    }

                currentOwner != OWNER ->
                    "5秒未收到首帧：截图消费者异常（${currentOwner ?: "无消费者"}）"

                else ->
                    "5秒未收到首帧，请在设备页检查连接并恢复横屏预览"
            }
            _state.value = current.copy(message = reason)
            runCatching {
                overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
            }
        }
    }

    private fun requestStopAfterFailure(sessionId: AutomationSessionId, reason: String) {
        if (activeSessionId != sessionId || !stopRequested.compareAndSet(false, true)) return
        currentFrameTriggeredStop = true
        captureActiveIncident(sessionId, reason)
        actionScope.launch {
            if (activeSessionId == sessionId) stopFromRunLogic(reason)
        }
    }

    private fun requestCaptureStop() {
        runCatching { captureStop() }
    }

    /**
     * Handles account-session interruption before normal page actions. The popup can retain a
     * recognizable HOME page behind it, so allowing the regular planner to run here would tap
     * through the modal instead of returning to the title screen.
     */
    private suspend fun handleSessionBlockFrame(
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
        frameWidth: Int,
        frameHeight: Int,
        timestampMillis: Long,
        dryRun: Boolean,
    ): Boolean {
        recoveryDomain.restoreTracking(lastSessionBlockKind, sessionBlockStableFrames, sessionReturnTitleStableFrames,
            sessionReturnTitleAttempts, lastSessionReturnTitleActionAt)
        val evaluation = recoveryDomain.evaluateSessionBlock(
            result, lastObservedPageState, activeNodeType, lastPostEntryActionAt, frameWidth, frameHeight,
            timestampMillis, dryRun, channelPromptActive = false, actionInFlight = actionInFlight.get(),
            parentEvent = eventDomain.currentFrame,
        )
        mirrorSessionRecovery()
        if (!evaluation.blocked) return false
        resetBattleWait()
        when (val decision = evaluation.decision) {
            is KernelDecision.Act -> dispatchSessionReturnTitle(sessionId, evaluation, timestampMillis)
            is KernelDecision.NeedEvidence -> if (setPaused(true)) {
                recoveryDomain.resetTracking()
                mirrorSessionRecovery()
                publishSessionRecoveryMessage(sessionId, decision.reason)
            }
            is KernelDecision.Wait -> if (decision.reason != "等待当前动作结束" && !decision.reason.endsWith("点击冷却")) {
                publishSessionRecoveryMessage(sessionId, decision.reason)
            }
            else -> Unit
        }
        return true
    }

    private fun dispatchSessionReturnTitle(
        sessionId: AutomationSessionId,
        evaluation: RecoveryEvaluation,
        timestampMillis: Long,
    ) {
        val rect = evaluation.tapRect ?: return
        val actionLabel = evaluation.actionLabel ?: return
        val permit = evaluation.permit ?: return
        if (!beginGuardedAction()) return
        val dispatch = recoveryDomain.recordReturnTitleDispatched(evaluation, timestampMillis, keepPermitUntilReceipt = true)
        if (dispatch == null) {
            endGuardedAction()
            return
        }
        mirrorSessionRecovery()
        val actionTag = if (evaluation.isDateChange) "每日更新：$actionLabel" else "会话失效：$actionLabel"
        traceAction(actionTag)
        val tap = AutomationAction.Tap(ScreenPoint(rect.left + rect.width / 2f, rect.top + rect.height / 2f))
        launchKernelInput(permit, onSuppressed = {
            if (recoveryDomain.recordReturnTitleReceipt(dispatch, AutomationActionResult.Paused, suppressed = true) != null) {
                mirrorSessionRecovery()
            }
        }) {
            val executor = actionExecutor
            val result = if (executor == null) AutomationActionResult.Rejected(tap, "动作执行器不可用")
                else executeBalancedAction(executor, sessionId, tap)
            if (recoveryDomain.recordReturnTitleReceipt(dispatch, result) != null) mirrorSessionRecovery()
            when (result) {
                is AutomationActionResult.Executed -> {
                    if (activeSessionId == sessionId) {
                        restartEntryNavigationAfterSessionError()
                        val current = _state.value
                        _state.value = current.copy(
                            actionCount = current.actionCount + 1,
                            lastActionLabel = actionTag,
                            message = if (evaluation.isDateChange) {
                                "已点击每日更新（日期变更）$actionLabel，等待回到开始页面复用启动流程"
                            } else {
                                "已点击$actionLabel，等待标题页后重新登录"
                            },
                        )
                        overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                    }
                }

                is AutomationActionResult.Rejected -> {
                    if (result.reason == GAME_NOT_FOREGROUND_REASON) {
                        publishWaitingForGameForeground(sessionId)
                    } else {
                        stopFromRunLogic("$actionLabel 点击被拒绝：${result.reason}")
                    }
                }
                AutomationActionResult.StaleSession -> Unit
                AutomationActionResult.Paused -> Unit
                is AutomationActionResult.DryRun -> Unit
            }
        }
    }

    private fun cancelShopRelicAcquisition(relicId: String?) {
        if (relicId == null) return
        cancelledRelicAcquisitions.add(CancelledRelicAcquisition(activeSessionId, activeRunStartedAt, relicId))
        relicStackLedger.cancel(relicId)
    }

    private fun resetReturnedToStartTracking() {
        returnedToStartPage = null
        returnedToStartPageFrames = 0
        returnedToStartPageSince = Long.MIN_VALUE
    }

    /**
     * 路线执行期间（例如 5 点日更弹窗后已回到标题页，或弹窗在识别前已被关闭）若稳定观测到游戏回到
     * 开始页或外层导航页，自动重启入口流程并复用 [LabyrinthEntryActionPlanner] 重新进入当前对局。
     */
    private fun handlePostEntryReturnedToStartFlow(
        sessionId: AutomationSessionId,
        pageState: LabyrinthEntryPageState,
        timestampMillis: Long,
    ): Boolean {
        if (!labyrinthPostEntryReturnedToStartFlow(pageState)) {
            resetReturnedToStartTracking()
            return false
        }
        if (returnedToStartPage != pageState) {
            returnedToStartPage = pageState
            returnedToStartPageFrames = 1
            returnedToStartPageSince = timestampMillis
        } else {
            returnedToStartPageFrames++
        }
        val elapsed = (timestampMillis - returnedToStartPageSince).coerceAtLeast(0L)
        if (
            returnedToStartPageFrames < RETURNED_TO_START_FLOW_STABLE_FRAMES ||
            elapsed < LABYRINTH_ADB_FRAME_INTERVAL_MILLIS
        ) {
            publishSessionRecoveryMessage(
                sessionId,
                "检测到游戏回到开始/入口页面（${pageState.name}），正在确认后复用启动流程",
            )
            return true
        }
        nodeLog("post-entry-returned-to-start-flow page=${pageState.name} frames=$returnedToStartPageFrames；重启入口流程")
        restartEntryNavigationAfterSessionError()
        publishSessionRecoveryMessage(
            sessionId,
            "检测到游戏回到开始/入口页面（${pageState.name}），已切回游戏开始流程重新进入",
        )
        return true
    }

    /** Restart login/entry navigation while retaining any already-loaded route progress. */
    private fun restartEntryNavigationAfterSessionError() {
        manualResume = null
        val wasInFinalSettlement = postBossStage != LabyrinthPostBossStage.NONE || reentryInterruptedInFinalSettlement
        val wasPastOpening = reentryRequiresActiveRun ||
            wasInFinalSettlement ||
            labyrinthRouteHasPassedOpening(
                nodeSession?.getState(),
                hasNodeTransition = pendingNodeTransition != null || activeNodeType != null,
            )
        reentryInterruptedInFinalSettlement = wasInFinalSettlement
        reentryRequiresActiveRun = wasPastOpening
        resetReturnedToStartTracking()
        resetKernelRoute("entry_navigation_restarted")
        kernelBundle.resetForEntryRestart()
        resetFreeRoleSearch()
        mirrorSettlementProgress()
        lastPublishedShopPathBTarget = null
        invalidateEventPermission("entry_navigation_restarted")
        nodeActionEvidence.reset()
        nodeEvidenceFrameWidth = 0
        nodeEvidenceFrameHeight = 0
        nodeConflictRecovery.reset()
        resetBattleWait()
        resetExEncounter()
        resetSpecialEquipmentRound()
        resetBattleTeamExecutionTracking()
        pendingBattleTeamAction = null
        bossSwitchRecoveryPending = false
        battleTeamActionUnconfirmedAttempts = 0
        battleTeamActionStopReason = null
        battleTeamPageStallSince = Long.MIN_VALUE
        battleTeamForegroundPausedAt = Long.MIN_VALUE
        bossEditorTeamIndex = null
        pendingBossTeamAdvance = null
        bossEditorBlocked = false
        bossEditorPreparationStage = LabyrinthBossEditorPreparationStage.INACTIVE
        confirmedBossTabs.clear()
        preparedBossFirstTeamIds = emptyList()
        pendingLedgerUnit = null
        pendingLedgerChoice = null
        ledgerPurchase = null
        ledgerPurchaseIsRelic = false
        syncAlphaRupeeState()
        shadowBattleRecorder.reset()
        plannedShopImprintIsChoice = null
        plannedShopImprintIsFestival = null
        pendingRelicSelection = null
        relicChoiceCommitted = false
        relicChoiceCommittedAt = Long.MIN_VALUE
        relicChoiceCommitAttempts = 0
        relicDetailHoldSince = Long.MIN_VALUE
        nodeMoveConfirmationInFlightBlockId = null
        confirmedNodeEntryReceipt = null
        resetEventChoiceCommit()
        eventFreeRoleBlockedSince = Long.MIN_VALUE
        pendingEventFreeRoleConfirmIds = emptyList()
        freeRoleJoinedAccountedIds = emptySet()
        joinedPopup.reset()
        entryPhaseComplete = false
        resetPendingNodeClickStability()
        resetStrongRouteTargetBinding()
        pendingNodeTransition = null
        nodeTapAttempts = 0
        nodeEntryMismatchFrames = 0
        nodeEntryMismatchPage = null
        moveConfirmation.resetConfirmation()
        moveConfirmation.resetOrphan()
        nodeScrollAttempts = 0
        resetNodeRecoveryNudgeTracking()
        lastNodeSwipeAvoidRects = emptyList()
        resetNodeScrollSearchGate()
        lastNodeScrollSourceSignature = null
        nodeViewportScanner.reset()
        lastNodeActionAt = Long.MIN_VALUE
        nodeErrorStreak = 0
        lastPostEntryState = null
        postEntryStableFrames = 0
        postEntryStableSince = Long.MIN_VALUE
        postEntryObservedForcedFrame = false
        postEntryAttempts = 0
        lastPostEntryActionAt = Long.MIN_VALUE
        lastPostEntryActionPage = null
        lastPostEntryActionLandedAt = Long.MIN_VALUE
        postEntryUnknownSince = Long.MIN_VALUE
        actionInFlightSince = Long.MIN_VALUE
        resetPostEntryStall()
        clearCharacterAcquisitionContext()
        clearRoleRewardBatchTracking()
        existingRunResumeHandoffArmed = false
        activeNodeType = null
        activeNodeArea = null
        activeShopBlockId = null
        eventActionAttempts = 0
        awaitingRetryBattleAfterFailure = false
        combatContext = null
        lastBattleTeamRecommendationKey = null
        lastBattleTeamRecommendationLog = null
        lastBattleTeamSelectionPlanLog = null
        if (balancedMode) {
            balancedSceneEpoch++
            balancedPositivePage = null
            balancedPendingPositivePage = null
            invalidateBalancedPlanning()
        }
        _state.value = _state.value.copy(
            combatContext = null,
            battleTeamRecommendation = null,
            battleTeamRecommendationUnavailableReason = null,
            battleTeamSelectionPlan = null,
        )
        synchronized(actionPlannerLock) {
            actionPlanner = createActionPlanner()
        }
    }

    private fun createActionPlanner(): LabyrinthEntryActionPlanner = actionPlannerFactory().also { planner ->
        planner.setAllowFreshDawnStart(!reentryRequiresActiveRun)
        planner.configureOpeningRoster(
            guildId = validatedRoute?.guildId,
            openingRosters = configuredOpeningRosters,
            displayNameFor = { id -> roleDisplayNames[id] },
        )
        planner.start(clock())
    }

    private fun publishSessionRecoveryMessage(sessionId: AutomationSessionId, message: String) {
        if (activeSessionId != sessionId) return
        if (_state.value.message != message) {
            _state.value = _state.value.copy(message = message)
            overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
        }
    }

    private fun resetSessionRecoveryTracking() {
        recoveryDomain.resetTracking()
        mirrorSessionRecovery()
        clearEventCompletionSettle()
        synchronized(cursorRollbackAttemptedKeys) { cursorRollbackAttemptedKeys.clear() }
    }

    private fun mirrorSessionRecovery() {
        lastSessionBlockKind = recoveryDomain.lastBlockKind
        sessionBlockStableFrames = recoveryDomain.blockStableFrames
        sessionReturnTitleStableFrames = recoveryDomain.returnTitleStableFrames
        sessionReturnTitleAttempts = recoveryDomain.returnTitleAttempts
        lastSessionReturnTitleActionAt = recoveryDomain.lastReturnTitleActionAt
    }

    /**
     * Reconcile history-derived mark stacks with the value printed by the game itself.
     * Multiple cards with the same mark must agree before that mark is accepted as calibration.
     */
    private fun refreshRelicStackCalibration(result: LabyrinthEntryFrameResult, ledger: LabyrinthRelicStackLedger) {
        if (result.relicRewardObservation != null) return
        if (result.relicEvidenceVersion != relicEvidenceVersion) return
        result.relicDetailObservation?.let { detail ->
            if (detail.titleConfirmed && detail.capturedAtMillis > relicEvidenceAfterMillis) detail.entries.forEach { (mark, value) ->
                ledger.observe(mark, value, LabyrinthRelicStackSource.DETAIL,
                    mark.name, detail.evidenceId, detail.capturedAtMillis)
            }
        }
        result.relicChoiceSelection?.choices.orEmpty().filter {
            it.recognized && relicIdentityGate.confirmed(it) && it.currentMarkStacksCapturedAtMillis > relicEvidenceAfterMillis
        }.groupBy { LabyrinthRelicMark.fromLabel(it.attribute) }.forEach { (mark, choices) ->
            if (mark == null) return@forEach
            val conflicting = choices.mapNotNull { it.currentMarkStacks }.distinct().size > 1
            if (conflicting) ledger.clearPending(mark)
            choices.forEach { choice ->
                ledger.observe(mark, choice.currentMarkStacks.takeUnless { conflicting },
                    LabyrinthRelicStackSource.CHOICE, choice.slotId, choice.currentMarkStacksEvidenceId,
                    choice.currentMarkStacksCapturedAtMillis)
            }
        }
        result.nodeRelicStackObservation?.entries.orEmpty().forEach { entry ->
            val mark = LabyrinthRelicMark.fromLabel(entry.attribute) ?: return@forEach
            if (entry.capturedAtMillis <= relicEvidenceAfterMillis) return@forEach
            ledger.observe(mark, entry.stacks, LabyrinthRelicStackSource.MAP,
                entry.slotId, entry.evidenceId, entry.capturedAtMillis)
        }
    }

    private fun joinedSlotReceiptKey(block: Long?, batch: Long, scrolled: Boolean, slot: String) =
        "unit:unidentified:$block:$batch:${if (scrolled) "s:" else ""}$slot"

    private fun recordUnresolvedJoinedSlots(now: Long) {
        val block = currentLedgerNode()?.blockId
        val batch = joinedPopup.batchId
        val stableIds = joinedPopup.stable.mapNotNull { it.characterId }.mapTo(mutableSetOf(), ::canonicalLabyrinthRoleId)
        val coveredByFreeRole = (freeRoleJoinedAccountedIds - stableIds).size
        val slotsToBook = joinedPopup.unresolved.sorted().drop(coveredByFreeRole)
        for (slot in slotsToBook) {
            if (alphaRupeeLedger.onUnidentifiedUnitAcquired(joinedSlotReceiptKey(block, batch, joinedPopup.scrolled, slot), now, block))
                forkReviewDirty.set(true)
        }
    }

    private fun openingInviteOwnsJoinedPopup() = !entryPhaseComplete &&
        synchronized(actionPlannerLock) { actionPlanner?.openingRosterStarted == true }

    private fun holdJoinedPopup(sessionId: AutomationSessionId, result: LabyrinthEntryFrameResult, now: Long): Boolean {
        val needsScroll = !joinedPopup.scrolled && result.characterMatches.any { it.moreJoinedRows }
        if (joinedPopup.complete && !needsScroll) return false
        val timedOut = now - joinedPopup.startedAt >= JOINED_POPUP_HOLD_TIMEOUT_MILLIS
        if (needsScroll && (joinedPopup.complete || timedOut)) {
            if (timedOut) recordUnresolvedJoinedSlots(now)
            if (result.frameWidth > 0 && result.frameHeight > 0 && beginGuardedAction()) {
                val batch = joinedPopup.startedAt
                val swipe = AutomationAction.Swipe(ScreenPoint(result.frameWidth * .55f, result.frameHeight * .74f),
                    ScreenPoint(result.frameWidth * .55f, result.frameHeight * .34f), SHOP_SCROLL_DURATION_MILLIS)
                launchGuardedAction {
                    val executor = actionExecutor ?: return@launchGuardedAction
                    if (executeBalancedAction(executor, sessionId, swipe) is AutomationActionResult.Executed &&
                        activeSessionId == sessionId && joinedPopup.startedAt == batch) joinedPopup.afterScroll(clock())
                }
                return true
            }
            if (timedOut) return false
        }
        if (timedOut) {
            recordUnresolvedJoinedSlots(now)
            return false
        }
        return true
    }

    private fun rewardForAccounting(result: LabyrinthEntryFrameResult) = result.relicRewardObservation?.takeUnless {
        result.relicDetailObservation != null ||
            it.kind == LabyrinthRelicRewardKind.ITEM_REWARD && postBossStage != LabyrinthPostBossStage.NONE
    }

    private fun observeRelicIdentities(result: LabyrinthEntryFrameResult, timestampMillis: Long) {
        if (observedShopIdentityVersion != shopEvidenceVersion) {
            relicIdentityGate.clear()
            observedShopIdentityVersion = shopEvidenceVersion
        }
        val relics = when (result.observation.state) {
            LabyrinthEntryPageState.RELIC_CHOICE -> result.relicChoiceSelection?.choices.orEmpty()
            LabyrinthEntryPageState.SHOP -> result.shopObservation?.items.orEmpty()
                .filter { it.visibility == LabyrinthShopItemVisibility.FULL }.mapNotNull { it.relicMatch }
            LabyrinthEntryPageState.SHOP_PURCHASE_CONFIRMATION -> listOfNotNull(result.shopObservation?.purchaseCandidate)
            else -> emptyList()
        }
        relicIdentityGate.observe(result.observation.state, timestampMillis, relics)
        val receipt = rewardForAccounting(result)
        if (receipt == null || receipt.kind != null && receipt.kind != receiptKind) resetRelicRewardObservation()
        if (receipt?.kind != null) receiptKind = receipt.kind
        val reward = receipt?.takeIf {
            it.kind != null && it.titleConfirmed &&
                result.relicEvidenceVersion == relicEvidenceVersion && it.capturedAtMillis > relicEvidenceAfterMillis
        }
        relicRewardIdentityGate.observe(result.observation.state, timestampMillis, reward?.relics.orEmpty())
        if (receipt != null && timestampMillis > relicRewardFrameAt) {
            if (reward?.kind == LabyrinthRelicRewardKind.ITEM_REWARD) {
                // A confirmed coin or consumable name withdraws an earlier candidate.
                unknownItemSlots.removeAll(reward.rowSlots - reward.relics.map { it.slotId }.toSet())
                unknownItemSlots += reward.unrecognizedCandidateSlots
            }
            relicRewardRows = relicRewardRows + reward?.rowSlots.orEmpty()
            val complete = reward != null && reward.layoutComplete && reward.rowSlots.isNotEmpty() && reward.rowSlots == relicRewardRows
            val signature = reward?.takeIf { complete }?.let(::relicRewardSignature)
            relicRewardLayoutConfirmations = if (signature == null) 0
                else if (signature == relicRewardLayoutSignature) relicRewardLayoutConfirmations + 1 else 1
            relicRewardLayoutSignature = signature
            relicRewardFrameAt = timestampMillis
        }
    }

    private fun resetRelicRewardObservation() {
        relicRewardHoldSince = Long.MIN_VALUE
        relicRewardRows = emptySet()
        relicRewardLayoutSignature = null
        relicRewardLayoutConfirmations = 0
        relicRewardFrameAt = Long.MIN_VALUE
        receiptKind = null
        unknownItemSlots.clear()
        recordedItemSlots.clear()
        relicRewardIdentityGate.clear()
    }

    private fun relicRewardSignature(reward: LabyrinthRelicRewardObservation): String =
        "${reward.kind}:${reward.rowSlots.sorted()}:${reward.relics.map { it.slotId to it.relicId }}"

    private fun relicRewardReady(reward: LabyrinthRelicRewardObservation): Boolean =
        reward.kind != null && reward.titleConfirmed && reward.layoutComplete &&
            reward.rowSlots.isNotEmpty() && reward.rowSlots == relicRewardRows &&
            relicRewardLayoutConfirmations >= 2 && relicRewardSignature(reward) == relicRewardLayoutSignature &&
            reward.relics.all(relicRewardIdentityGate::confirmed)

    private fun holdRelicRewardReceipt(sessionId: AutomationSessionId, result: LabyrinthEntryFrameResult, atMillis: Long): Boolean {
        val reward = rewardForAccounting(result) ?: return false
        if (relicRewardHoldSince == Long.MIN_VALUE) relicRewardHoldSince = atMillis
        val recordedIds = _state.value.observedRelics.map { it.relicId }.toSet()
        if (relicRewardReady(reward) && reward.relics.all { it.relicId in recordedIds }) return false
        if (reward.kind == LabyrinthRelicRewardKind.ITEM_REWARD) {
            if (reward.layoutComplete && reward.relics.isEmpty() && reward.rowSlots.isNotEmpty()) return false
            if (atMillis - relicRewardHoldSince >= ITEM_REWARD_HOLD_TIMEOUT_MILLIS) {
                val choice = pendingLedgerChoice ?: lastEventChoiceOnBlock
                val block = currentLedgerNode()?.blockId
                if (!_state.value.dryRun && block != null && choice?.blockId == block &&
                    choice.choiceId in setOf("11071", "11081", "11112", "13141", "23141", "33141")) {
                    for (slot in unknownItemSlots - recordedItemSlots) {
                        val key = "relic:unidentified:event:$block:${choice.choiceId}:$slot"
                        if (alphaRupeeLedger.onUnidentifiedRelicAcquired(key, atMillis, block)) forkReviewDirty.set(true)
                    }
                }
                return false
            }
        }
        _state.value = _state.value.copy(message = "正在确认奖励内容，暂不关闭弹窗")
        overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
        if (atMillis - relicRewardHoldSince >= 8_000L && !_state.value.dryRun) {
            requestStopAfterFailure(sessionId, "奖励内容未能完整确认，保留弹窗供核对")
        }
        return true
    }

    private fun invalidateRelicEvidence(atMillis: Long) {
        relicEvidenceVersion++
        relicEvidenceAfterMillis = atMillis
        lastRelicMapRereadAt = Long.MIN_VALUE
        relicMapRereads = 0
    }

    private fun applyRelicCancellations(ledger: LabyrinthRelicStackLedger) {
        while (true) {
            val cancelled = cancelledRelicAcquisitions.poll() ?: break
            if (cancelled.sessionId == activeSessionId && cancelled.startedAt == activeRunStartedAt) ledger.cancel(cancelled.relicId)
        }
    }

    private fun prepareRelicAcquisition(relic: LabyrinthRelicMatch): Boolean =
        rewardTail.prepareRelicAcquisition(relic, _state.value.observedRelics, openingRelicBaselineKnown,
            relicStackLedger, relicChoicePolicy)

    /** Evaluates role reward identity/choice in both dry-run and live sessions. */
    private fun safeRoleRewardSlots(result: LabyrinthEntryFrameResult): Map<String, String> =
        result.characterMatches.mapNotNull { match ->
            val id = match.characterId?.takeIf { it.isNotBlank() }
            if (id == null || match.displayName.isNullOrBlank() || !labyrinthRoleRewardIdentityIsActionSafe(match)) null
            else match.slotId to canonicalLabyrinthRoleId(id)
        }.toMap()

    private fun observeRoleRewardRound(sessionId: AutomationSessionId, result: LabyrinthEntryFrameResult, capturedAt: Long): Boolean {
        var stopReason: String? = null
        val allowed = synchronized(roleDecisionPublishLock) {
            if (activeSessionId != sessionId || _state.value.paused || stopRequested.get()) return@synchronized false
            val isRewardPage = labyrinthIsRoleRewardPage(result)
            val safeSlots = safeRoleRewardSlots(result)
            val newRound = roleRewardRound.observe(isRewardPage, safeSlots, capturedAt)
            val page = result.observation.state
            if (newRound || page == LabyrinthEntryPageState.CHARACTER_JOINED || page == LabyrinthEntryPageState.NODE_SELECTION) {
                pendingLedgerUnit?.let { id ->
                    alphaRupeeLedger.onAssetsConfirmed(listOf(id), emptyList(), capturedAt, currentLedgerNode()?.blockId)
                    pendingLedgerUnit = null
                }
            }
            if (newRound) {
                resetFreeRoleSearch()
                roleRewardChoiceCommitted = false
                roleRewardCommitAttempts = 0
                roleRewardRoundAcquisitionBooked = false
                committedRoleRewardSelectionSignature = null
                roleRewardDecisionCacheKey = null
                lockedRoleRewardDecision = null
                postEntryStableFrames = 0; postEntryAttempts = 0
                _state.value = _state.value.copy(roleRewardChoiceDecision = null)
                nodeLog("role-choice-round confirmed-new generation=${roleRewardRound.epoch()}")
            } else if (!_state.value.dryRun && !actionInFlight.get() && lockedRoleRewardDecision != null) {
                when (val retry = rewardTail.evaluateExpiredRoleSelectionCommit(
                    isRewardPage = isRewardPage,
                    trustedSlots = safeSlots,
                    capturedAt = capturedAt,
                    completedRetries = roleRewardCommitAttempts,
                    maxRetries = MAX_SELECTION_COMMIT_ATTEMPTS,
                )) {
                    RoleRewardCommitRetryOutcome.None -> Unit
                    is RoleRewardCommitRetryOutcome.Rearmed -> {
                        roleRewardCommitAttempts = retry.attempts
                        roleRewardChoiceCommitted = false
                        nodeLog(
                            "role-choice-retry target=${retry.selectedId} attempts=${retry.attempts} " +
                                "elapsedMillis=${retry.elapsedMillis}",
                            warning = true,
                        )
                    }
                    is RoleRewardCommitRetryOutcome.Exhausted -> {
                        nodeLog(
                            "role-choice-retry-exhausted target=${retry.selectedId} clicks=${retry.totalClicks} " +
                                "elapsedMillis=${retry.elapsedMillis}",
                            warning = true,
                        )
                        stopReason = "角色选择已点击${retry.totalClicks}次仍停留在选角页；停止以免反复空点"
                    }
                }
            }
            if (isRewardPage) roleRewardChoiceCommitted = roleRewardRound.blocksDispatch()
            stopReason == null
        }
        stopReason?.let { finishFromPlanner(sessionId, it) }
        return allowed
    }

    private fun refreshRoleRewardChoiceDecision(
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
        frameWidth: Int,
        frameHeight: Int,
    ): Boolean {
        val policy = activeAccountBlockPolicy
        val requestGeneration = roleDecisionGeneration.get()
        val requestRound = roleRewardRound.epoch()
        synchronized(roleDecisionPublishLock) {
            if (activeSessionId != sessionId || _state.value.paused || !_state.value.running || stopRequested.get()) return false
            if (!labyrinthIsRoleRewardPage(result)) {
                if (balancedMode) rolePlanning.invalidate()
                roleRewardDecisionCacheKey = null
                if (_state.value.roleRewardChoiceDecision != null) _state.value = _state.value.copy(roleRewardChoiceDecision = null)
                return true
            }
            if (roleRewardRound.blocksPlanning()) {
                val locked = lockedRoleRewardDecision
                val retry = roleRewardRound.retryReady()
                val safe = result.characterMatches.firstOrNull {
                    it.characterId?.let(::canonicalLabyrinthRoleId) == roleRewardRound.selectedId() &&
                        !it.displayName.isNullOrBlank() && labyrinthRoleRewardIdentityIsActionSafe(it)
                }
                val freshRect = if (retry && safe != null) LabyrinthRoleRewardChoicePlanner.selectionButtonRect(
                    safe.slotId, frameWidth, frameHeight) else null
                val decision = if (locked != null && (!retry || freshRect != null)) {
                    if (retry) locked.copy(buttonRect = requireNotNull(freshRect)) else locked
                } else LabyrinthRoleRewardChoiceDecision.Wait("本轮目标已锁定，等待可信画面或输入确认")
                _state.value = _state.value.copy(roleRewardChoiceDecision = decision,
                    message = if (retry) "本轮输入未落地，保留原目标并等待重新派发" else "本轮角色选择已派发，等待确认；不重新评分")
                return true
            }
        }
        val planner = roleRewardChoicePlanner
        if (balancedMode && planner != null) return refreshBalancedRoleChoice(sessionId, result, frameWidth, frameHeight, planner)
        var computedCacheKey: String? = null
        val decision = if (planner == null) {
            LabyrinthRoleRewardChoiceDecision.Wait(roleRewardChoiceUnavailableReason ?: "角色三选一决策资料未加载")
        } else {
            val defenseStacks = relicChoicePolicy.markStacks(_state.value.observedRelics, relicMarkStackCalibration)
                .getValue(LabyrinthRelicMark.DEFENSE)
            val pendingSelectedIds = synchronized(pendingAcquiredCharacterIds) { pendingAcquiredCharacterIds.toSet() }
            val acquiredIds = _state.value.joinedCharacters.map(LabyrinthJoinedCharacter::characterId)
                .plus(pendingSelectedIds).toSet()
            val planningContext = buildRunPlanningContext()
            val cacheKey = buildString {
                append(policy.cacheKey).append('|').append(planningContext?.cacheFingerprint).append('|')
                append("$frameWidth/$frameHeight/$defenseStacks/")
                append(acquiredIds.sorted().joinToString(","))
                result.characterMatches.forEach {
                    append("|${it.slotId}:${it.characterId}:${it.displayName}:${it.screenRect}:")
                    append(labyrinthRoleRewardIdentityIsActionSafe(it))
                }
            }
            computedCacheKey = cacheKey
            if (cacheKey == roleRewardDecisionCacheKey && _state.value.roleRewardChoiceDecision is LabyrinthRoleRewardChoiceDecision.Select) {
                return synchronized(roleDecisionPublishLock) {
                    labyrinthRoleDecisionCanPublish(policyIsCurrent(sessionId, policy),
                        _state.value.running, _state.value.paused, requestGeneration, roleDecisionGeneration.get(),
                        requestRound, roleRewardRound.epoch(), roleRewardRound.blocksPlanning())
                }
            }
            if (cacheKey != roleRewardDecisionCacheKey) {
                val collision = result.characterMatches.mapNotNull { it.characterId }.map(::canonicalLabyrinthRoleId)
                    .filter(acquiredIds::contains).distinct()
                if (collision.isNotEmpty()) nodeLog("role-reward-roster-conflict candidateIds=${collision.joinToString()} action=rank-visible-candidates", warning = true)
            }
            val started = System.nanoTime()
            planner.decide(candidates = result.characterMatches, acquiredCharacterIds = acquiredIds,
                context = LabyrinthRoleDecisionContext(defenseMarkStacks = defenseStacks),
                frameWidth = frameWidth, frameHeight = frameHeight, planningContext = planningContext, blockedCharacterIds = policy.blockedCharacterIds).also {
                runCatching { AppLogger.d("LabyrinthEntry", "roleRewardDecisionMillis=${(System.nanoTime() - started) / 1_000_000}") }
            }
        }
        val message = when (decision) {
            is LabyrinthRoleRewardChoiceDecision.Select -> buildString {
                append("角色三选一建议：${decision.displayName}")
                if (!decision.actionSafe) append("（仅推荐，不自动点击）")
                if (decision.explanation.isNotEmpty()) append("；${decision.explanation.joinToString("；")}")
                decision.safetyNote?.let { append("；$it") }
            }
            is LabyrinthRoleRewardChoiceDecision.Wait -> decision.reason
        }
        return synchronized(roleDecisionPublishLock) {
            val current = _state.value
            if (!labyrinthRoleDecisionCanPublish(policyIsCurrent(sessionId, policy), current.running,
                    current.paused, requestGeneration, roleDecisionGeneration.get(), requestRound,
                    roleRewardRound.epoch(), roleRewardRound.blocksPlanning())) {
                discardedRoleDecisions.incrementAndGet()
                false
            } else {
                roleRewardDecisionCacheKey = computedCacheKey
                _state.value = current.copy(roleRewardChoiceDecision = decision, message = message)
                true
            }
        }
    }

    private fun refreshBalancedRoleChoice(
        sessionId: AutomationSessionId, result: LabyrinthEntryFrameResult,
        frameWidth: Int, frameHeight: Int, planner: LabyrinthRoleRewardChoicePlanner,
    ): Boolean {
        val candidates = result.characterMatches.toList()
        val acquired = linkedSetOf<String>().apply {
            addAll(_state.value.joinedCharacters.map(LabyrinthJoinedCharacter::characterId))
            addAll(synchronized(pendingAcquiredCharacterIds) { pendingAcquiredCharacterIds.toList() })
        }
        val context = LabyrinthRoleDecisionContext(defenseMarkStacks = relicChoicePolicy
            .markStacks(_state.value.observedRelics, relicMarkStackCalibration).getValue(LabyrinthRelicMark.DEFENSE))
        val planningContext = buildRunPlanningContext()
        val roleKey = LabyrinthBalancedRolePlanningKey(sessionId.toString(), roleDecisionGeneration.get(),
            roleRewardRound.epoch(), balancedSceneEpoch, planner,
            candidates.map { LabyrinthBalancedRoleCandidateKey(it.slotId, it.characterId, it.displayName,
                !it.characterId.isNullOrBlank() && !it.displayName.isNullOrBlank() && labyrinthRoleRewardIdentityIsActionSafe(it)) },
            acquired.toList(), context)
        val policy = activeAccountBlockPolicy
        val key = RolePlanningRequestKey(roleKey, planningContext?.cacheFingerprint, policy.cacheKey)
        val ready = rolePlanning.request(key) {
            planner.decide(candidates, acquired, context, frameWidth, frameHeight, planningContext, policy.blockedCharacterIds)
        }
        if (!policyIsCurrent(sessionId, policy)) return false
        val capturedAt = balancedDetailCapturedAt
        val decision = if (ready == null || capturedAt == null || capturedAt <= rolePlanning.readyAt) {
            LabyrinthRoleRewardChoiceDecision.Wait("角色规划进行中，等待规划返回后的新详细帧")
        } else if (ready is LabyrinthRoleRewardChoiceDecision.Select) {
            val safe = result.characterMatches.firstOrNull {
                it.characterId?.let(::canonicalLabyrinthRoleId) == canonicalLabyrinthRoleId(ready.characterId) &&
                    !it.displayName.isNullOrBlank() && labyrinthRoleRewardIdentityIsActionSafe(it)
            }
            val rect = safe?.let { LabyrinthRoleRewardChoicePlanner.selectionButtonRect(it.slotId, frameWidth, frameHeight) }
            if (rect == null) LabyrinthRoleRewardChoiceDecision.Wait("规划目标等待最新安全槽位")
            else ready.copy(buttonRect = rect)
        } else ready
        if (ready != null) balancedRequiredCapturedAfter = maxOf(balancedRequiredCapturedAfter, rolePlanning.readyAt)
        val message = when (decision) {
            is LabyrinthRoleRewardChoiceDecision.Select -> buildString {
                append("角色三选一建议：${decision.displayName}")
                if (!decision.actionSafe) append("（仅推荐，不自动点击）")
                if (decision.explanation.isNotEmpty()) append("；${decision.explanation.joinToString("；")}")
                decision.safetyNote?.let { append("；$it") }
            }
            is LabyrinthRoleRewardChoiceDecision.Wait -> decision.reason
        }
        _state.value = _state.value.copy(roleRewardChoiceDecision = decision, message = message)
        publishBalancedDiagnostics()
        return true
    }

    private fun eventActionKey(sessionId: AutomationSessionId, decision: LabyrinthEventChoiceDecision.Select) =
        LabyrinthEventActionKey(sessionId, roleDecisionGeneration.get(), balancedSceneEpoch,
            decision.eventId, decision.choiceId, decision.buttonRect)

    @Synchronized private fun catalogEventTapPlan(
        sessionId: AutomationSessionId, decision: LabyrinthEventChoiceDecision.Select, timestampMillis: Long,
    ): LabyrinthPostEntryTapPlan? {
        val evidenceTime = minOf(timestampMillis, balancedDetailCapturedAt ?: eventCapturedAt)
        val permit = eventActionPermit.capture(eventActionKey(sessionId, decision), evidenceTime)
        if (permit == null) return null
        eventDomain.captured(eventActionKey(sessionId, decision), timestampMillis)?.let { dispatchCauses[permit] = it }
        return LabyrinthPostEntryTapPlan(LabyrinthPostEntryActionKind.SELECT_EVENT,
            "选择事件：" + decision.choiceId + " " + decision.label + "；" + decision.explanation,
            decision.buttonRect, permit, decision.choiceId)
    }

    private fun publishEventActionPermission(
        sessionId: AutomationSessionId, observation: LabyrinthEventChoiceObservation?,
        decision: LabyrinthEventChoiceDecision?,
    ) {
        val selected = decision as? LabyrinthEventChoiceDecision.Select
        val capturedAt = balancedDetailCapturedAt ?: eventCapturedAt
        val key = if (capturedAt > eventOcrSubmittedAt && eventFrameGeometryValid &&
            observation?.trusted == true && observation.stableFrames >= 2 &&
            selected?.actionSafe == true && selected.eventId == observation.event.id)
            eventActionKey(sessionId, selected) else null
        eventActionPermit.update(key)
        eventDomain.authorize(key, capturedAt, selected?.safetyNote ?: if (key == null) "not_actionable" else "frame_confirmed")
    }

    /** Fence old catalog gestures before any accepted-frame handler can early-return or suspend. */
    private fun fenceEventActionAgainstFrame(
        sessionId: AutomationSessionId, result: LabyrinthEntryFrameResult, frameWidth: Int, frameHeight: Int,
    ) {
        val old = _state.value.eventChoiceDecision as? LabyrinthEventChoiceDecision.Select
        val observation = result.eventChoiceSelection
        val planner = eventChoicePlanner
        if (old == null || observation == null || planner == null ||
            result.observation.state != LabyrinthEntryPageState.EVENT_CHOICE ||
            result.frameWidth != frameWidth || result.frameHeight != frameHeight ||
            clock() < channelPromptVisibleUntil || labyrinthSessionBlockObservation(result, sessionBlockClassifier).blocksNormalActions) {
            invalidateEventPermission("frame_evidence_invalid")
            return
        }
        val inputs = eventPlanningInputs(sessionId, planner, observation)
        if (balancedMode && !eventPlanning.matchesConfirmedKey(inputs.key)) {
            invalidateEventPermission("frame_evidence_invalid")
            return
        }
        val current = planner.revalidateDecision(old, observation,
            inputs.acquired, inputs.rejected, inputs.planningContext, inputs.alphaCoin)
        if (current !is LabyrinthEventChoiceDecision.Select || !current.actionSafe || current.buttonRect != old.buttonRect)
            invalidateEventPermission("current_target_changed")
    }

    private data class EventPlanningInputs(
        val key: List<Any?>,
        val acquired: Set<String>,
        val context: LabyrinthRoleDecisionContext,
        val stacks: Map<LabyrinthRelicMark, Int>,
        val rejected: Set<String>,
        val planningContext: LabyrinthRunPlanningContext?,
        val alphaCoin: Int?,
    )

    private fun eventPlanningInputs(
        sessionId: AutomationSessionId, planner: LabyrinthEventChoicePlanner,
        observation: LabyrinthEventChoiceObservation,
    ): EventPlanningInputs {
        val stacks = relicChoicePolicy.markStacks(_state.value.observedRelics, relicMarkStackCalibration).toMap()
        val planningContext = buildRunPlanningContext()
        val alphaCoin = alphaRupeeLedger.currentBalance
        val acquired = if (planningContext != null) planningAcquiredIds()
            else _state.value.joinedCharacters.map(LabyrinthJoinedCharacter::characterId).toSet()
        val rejected = eventChoiceRejectedIds.toSet()
        val context = LabyrinthRoleDecisionContext(defenseMarkStacks = stacks.getValue(LabyrinthRelicMark.DEFENSE),
            targetCount = combatContext?.targetCount ?: 1)
        val key = labyrinthEventPlanningSemanticKey(sessionId, roleDecisionGeneration.get(), balancedSceneEpoch,
            planner, observation, acquired.toList(), context, stacks, rejected.toList()) +
            listOf(activeAccountBlockPolicy.cacheKey, observation.rawText.takeIf { eventDomain.extensionPack.rules.isNotEmpty() }, planningContext?.cacheFingerprint, alphaCoin)
        return EventPlanningInputs(key, acquired, context, stacks, rejected, planningContext, alphaCoin)
    }

    private fun refreshBalancedEventChoice(
        sessionId: AutomationSessionId, result: LabyrinthEntryFrameResult, planner: LabyrinthEventChoicePlanner,
    ) {
        val observation = result.eventChoiceSelection ?: return
        val inputs = eventPlanningInputs(sessionId, planner, observation)
        val visual = LabyrinthEventVisualIdentity.from(balancedSceneEpoch, balancedDetailWidth,
            balancedDetailHeight, result.eventOcrDiagnostics)
        val planned = eventPlanning.updateEvaluated(inputs.key, observation, visual, balancedDetailCapturedAt,
            calculate = {
                val evaluation = planner.evaluate(observation, inputs.acquired, inputs.context, inputs.stacks, inputs.rejected,
                    alphaCoin = inputs.alphaCoin, planningContext = inputs.planningContext)
                LabyrinthEventPlanningLane.Calculation(evaluation.decision, evaluation.rules)
            },
            revalidate = { planner.revalidateDecision(it, observation, inputs.acquired, inputs.rejected, inputs.planningContext, inputs.alphaCoin) })
        val decision = proposeEventChoice(planner, observation, eventPlanning.confirmedRules, planned, inputs.acquired,
            inputs.rejected, inputs.planningContext, inputs.alphaCoin)
        if (eventPlanning.hasReady) balancedRequiredCapturedAfter = maxOf(balancedRequiredCapturedAfter, eventPlanning.readyAt)
        val message = when (decision) {
            is LabyrinthEventChoiceDecision.Select -> buildString {
                append("事件" + decision.eventId + "建议：" + decision.label)
                if (!decision.actionSafe) append("（仅推荐）")
                append("；" + decision.explanation)
                decision.safetyNote?.let { append("；" + it) }
            }
            is LabyrinthEventChoiceDecision.Wait -> decision.reason
        }
        publishEventActionPermission(sessionId, observation, decision)
        _state.value = _state.value.copy(eventChoiceDecision = decision, message = message)
        publishBalancedDiagnostics()
    }

    /** Evaluates a catalog-resolved event in both Dry Run and guarded live sessions. */
    @Synchronized private fun refreshEventChoiceDecision(
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
    ) {
        if (activeSessionId != sessionId) return
        val observation = result.eventChoiceSelection
        if (!eventDomain.isCurrent(observation?.sourceCatalog)) {
            invalidateEventPermission("catalog_replaced")
            _state.value = _state.value.copy(eventChoiceDecision = LabyrinthEventChoiceDecision.Wait("事件目录已更新，等待新帧"))
            return
        }
        if (result.observation.state != LabyrinthEntryPageState.EVENT_CHOICE || observation?.trusted != true || observation.stableFrames < 2)
            invalidateEventPermission("event_not_confirmed")
        if (observation == null && (result.eventOcrDiagnostics?.status == "NO_CATALOG_MATCH" ||
            (eventDomain.awaitingUnknownEvidence && result.observation.state == LabyrinthEntryPageState.EVENT_CHOICE))) {
            val wait = eventDomain.unmatchedWait()
            _state.value = _state.value.copy(eventChoiceDecision = wait, message = wait.reason)
            return
        }
        if (balancedMode && observation == null && result.observation.state == LabyrinthEntryPageState.EVENT_CHOICE &&
            !_state.value.paused && !manualPauseRequested.get() && !stopRequested.get()) {
            val planner = eventChoicePlanner
            val held = eventPlanning.heldObservation
            val key = if (planner != null && held != null) eventPlanningInputs(sessionId, planner, held).key else null
            val visual = LabyrinthEventVisualIdentity.from(balancedSceneEpoch, balancedDetailWidth,
                balancedDetailHeight, result.eventOcrDiagnostics)
            if (eventPlanning.holdExpired(key, visual, result.observation.state, result.eventOcrDiagnostics)) {
                val reason = "事件文字刷新确认中；保留同一事件计算，禁止点击"
                if ((_state.value.eventChoiceDecision as? LabyrinthEventChoiceDecision.Wait)?.reason != reason) {
                    nodeLog("event-planning-ocr-refresh-retained event=" + held?.event?.id +
                        " cacheAgeMillis=" + result.eventOcrDiagnostics?.cache?.ageMillis)
                }
                _state.value = _state.value.copy(eventChoiceDecision = LabyrinthEventChoiceDecision.Wait(reason), message = reason)
                publishBalancedDiagnostics()
                return
            }
        }
        if (result.observation.state != LabyrinthEntryPageState.EVENT_CHOICE || observation == null) {
            if (balancedMode) eventPlanning.invalidate()
            if (_state.value.eventChoiceDecision != null) {
                nodeLog("event-choice-decision-cleared page=${result.observation.state} " +
                    "ocr=${result.eventOcrDiagnostics?.status} cache=${result.eventOcrDiagnostics?.cache?.status} " +
                    "cacheAgeMillis=${result.eventOcrDiagnostics?.cache?.ageMillis}")
                _state.value = _state.value.copy(eventChoiceDecision = null)
            }
            return
        }
        val planner = eventChoicePlanner
        if (balancedMode && planner != null) {
            refreshBalancedEventChoice(sessionId, result, planner)
            return
        }
        val planningContext = buildRunPlanningContext()
        val alphaCoin = alphaRupeeLedger.currentBalance
        val acquired = if (planningContext != null) planningAcquiredIds()
            else _state.value.joinedCharacters.map(LabyrinthJoinedCharacter::characterId).toSet()
        var rules: GameEventRuleEvaluation? = null
        val planned = if (planner == null) {
            LabyrinthEventChoiceDecision.Wait("事件推荐资料未加载")
        } else if (!observation.trusted || observation.stableFrames < 2) {
            LabyrinthEventChoiceDecision.Wait("事件文字尚未连续稳定确认，等待确认后再规划")
        } else {
            val current = _state.value
            val stacks = relicChoicePolicy.markStacks(current.observedRelics, relicMarkStackCalibration)
            runCatching {
                planner.evaluate(
                    observation = observation,
                    acquiredCharacterIds = acquired,
                    context = LabyrinthRoleDecisionContext(
                        defenseMarkStacks = stacks.getValue(LabyrinthRelicMark.DEFENSE),
                        targetCount = combatContext?.targetCount ?: 1,
                    ),
                    relicStacks = stacks,
                    rejectedChoiceIds = eventChoiceRejectedIds.toSet(),
                    alphaCoin = alphaCoin,
                    planningContext = planningContext,
                ).also { rules = it.rules }.decision
            }.getOrElse { failure ->
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                LabyrinthEventChoiceDecision.Wait(
                    "事件${observation.event.id}推荐失败：${failure.message ?: "未知错误"}",
                )
            }
        }
        val decision = proposeEventChoice(planner, observation, rules, planned, acquired, eventChoiceRejectedIds, planningContext, alphaCoin)
        val message = when (decision) {
            is LabyrinthEventChoiceDecision.Select -> buildString {
                append("事件${decision.eventId}建议：${decision.label}")
                if (!decision.actionSafe) append("（仅推荐）")
                append("；${decision.explanation}")
                decision.safetyNote?.let { append("；$it") }
            }
            is LabyrinthEventChoiceDecision.Wait -> decision.reason
        }
        publishEventActionPermission(sessionId, observation, decision)
        _state.value = _state.value.copy(eventChoiceDecision = decision, message = message)
    }

    private fun proposeEventChoice(
        planner: LabyrinthEventChoicePlanner?, observation: LabyrinthEventChoiceObservation,
        rules: GameEventRuleEvaluation?, planned: LabyrinthEventChoiceDecision, acquired: Set<String>,
        rejected: Set<String>, planningContext: LabyrinthRunPlanningContext?, alphaCoin: Int?,
    ): LabyrinthEventChoiceDecision {
        val proposed = eventDomain.propose(planner, observation, rules, planned, acquired, rejected)
        // A hook may replace a free choice with a paid one after the planner checked the wallet.
        return if (proposed !== planned && proposed is LabyrinthEventChoiceDecision.Select && planner != null)
            planner.revalidateDecision(proposed, observation, acquired, rejected, planningContext, alphaCoin)
        else proposed
    }

    private fun isEventFreeRoleSelection(result: LabyrinthEntryFrameResult) =
        result.observation.state == LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION && labyrinthEventFreeRoleSelectionOwnsFrame(
            result.observation.state, activeNodeType ?: currentLedgerNode()?.blockType, postEntryIsRoleRewardPage(result),
            result.openingCharacterSelection != null, shopChoiceImprintRolePending,
            labyrinthRouteHasPassedOpening(nodeSession?.getState(), pendingNodeTransition != null || activeNodeType != null))

    private suspend fun persistObservation(
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
        timestampMillis: Long,
        stagedRelics: LabyrinthRelicStackLedger,
    ): Boolean {
        val store = runStateStore
        val accountId = activeRunAccountId
        var expectedStartedAt = activeRunStartedAt
        val requestLifecycleEpoch = lifecycleEpoch.get()
        val reward = rewardForAccounting(result)
        val eventFreeRoleSelection = isEventFreeRoleSelection(result)
        val initialSelection = !eventFreeRoleSelection && result.observation.state == LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION &&
            !labyrinthIsRoleRewardPage(result)
        val fixedOpening = if (initialSelection) openingRelicCatalog.grants(
            validatedRoute?.openingRelics?.takeIf { it.guildId == validatedRoute?.guildId },
            EntryPixelRect(0, 0, maxOf(1, result.frameWidth), maxOf(1, result.frameHeight)),
        ) else LabyrinthOpeningRelicGrant(emptyList(), false)
        if (initialSelection && openingStateReset.compareAndSet(false, true)) {
            return try {
                persistenceMutex.withLock {
                    if (activeSessionId != sessionId || activeRunStartedAt != expectedStartedAt || !balancedLifecycleCurrent(requestLifecycleEpoch)) return@withLock false
                    val started = store?.startNew(accountId, timestampMillis)
                    val openingLedger = LabyrinthRelicStackLedger()
                    val grants = LabyrinthRelicMerger.merge(emptyList(), fixedOpening.relics, timestampMillis)
                    val totals = if (fixedOpening.complete) relicChoicePolicy.markStacks(grants) else null
                    fixedOpening.relics.forEach { relic ->
                        val mark = LabyrinthRelicMark.fromLabel(relic.attribute)
                        openingLedger.received(requireNotNull(relic.relicId), mark,
                            relic.attributeBonus?.toIntOrNull() ?: 0, timestampMillis, mark?.let { totals?.get(it) })
                    }
                    val snapshot = if (store != null && started != null) {
                        store.recordPage(accountId, result.observation.state.name, emptyList(), timestampMillis,
                            relics = fixedOpening.relics, expectedStartedAt = started.startedAt, relicStacks = openingLedger.records,
                            openingRelicReceipt = validatedRoute?.let { LabyrinthOpeningRelicReceipt(it.enterId, fixedOpening.complete) })
                    } else started
                    if (activeSessionId != sessionId || activeRunStartedAt != expectedStartedAt || !balancedLifecycleCurrent(requestLifecycleEpoch)) return@withLock false
                    activeRunStartedAt = snapshot?.startedAt
                    storedAssetsFromPriorRun = false
                    lastEventChoiceOnBlock = null
                    battleRelicReviveConsumed = false
                    alphaRupeeLedger.reset(emitJournalMarker = true, now = timestampMillis)
                    ledgerNode = null
                    alphaRupeeLedger.onOpening(validatedRoute?.guildId ?: 0, validatedRoute?.openingRelics?.enhanceNodeIds, timestampMillis)
                    alphaRupeeLedger.onAssetsConfirmed(emptyList(), fixedOpening.relics.mapNotNull { it.relicId },
                        timestampMillis, null, initial = true)
                    syncAlphaRupeeState()
                    shadowBattleRecorder.reset()
                    plannedShopImprintIsChoice = null
                    plannedShopImprintIsFestival = null
                    openingRelicBaselineKnown = fixedOpening.complete
                    lastPersistedObservationSignature = null
                    relicFocusMark = null
                    if (snapshot != null) openingLedger.acceptCommitted(snapshot.relicStacks)
                    relicStackLedger = openingLedger
                    cancelledRelicAcquisitions.clear()
                    relicIdentityGate.clear()
                    relicRewardIdentityGate.clear()
                    invalidateRelicEvidence(timestampMillis)
                    pendingRelicSelection = null
                    relicChoiceCommitted = false
                    relicChoiceCommittedAt = Long.MIN_VALUE
                    relicChoiceCommitAttempts = 0
                    relicAcquisitionGate.reset()
                    _state.value = _state.value.copy(
                        joinedCharacters = snapshot?.joinedCharacters.orEmpty(),
                        observedRelics = snapshot?.observedRelics ?: grants,
                    )
                    lastKnownJoinedCharacters = emptyList()
                    true
                }
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                if (activeSessionId == sessionId && balancedLifecycleCurrent(requestLifecycleEpoch)) requestStopAfterFailure(sessionId, "清理旧局记录失败：${failure.message}")
                false
            }
        }
        val relicReceiptKey = ledgerPurchase?.key ?: "purchase:${currentLedgerNode()?.blockId}:$plannedShopPurchaseStartedAt"
        val purchasedRelic = shopDomain.observePurchaseFrame(result, relicIdentityGate, timestampMillis, { relicId ->
            stagedRelics.cancel(relicId)
            cancelShopRelicAcquisition(relicId)
        }, eventDomain.currentFrame)
        if (purchasedRelic != null) {
            lastPublishedShopPathBTarget = null
            alphaRupeeLedger.onEstimatedPurchase(purchasedRelic.rarity, false, false,
                validatedRoute?.openingRelics?.enhanceNodeIds, _state.value.observedRelics.any { it.relicId == "40003" },
                timestampMillis, relicReceiptKey, purchasedRelic.relicId, currentLedgerNode()?.blockId,
                relicId = purchasedRelic.relicId?.toIntOrNull())
            syncAlphaRupeeState()
            ledgerPurchase = null
            ledgerPurchaseIsRelic = false
            plannedShopImprintIsChoice = null
            plannedShopImprintIsFestival = null
        } else if (result.observation.state == LabyrinthEntryPageState.SHOP_PURCHASE_COMPLETE && !ledgerPurchaseIsRelic) {
            commitLedgerPurchase(timestampMillis)
        }
        val openingInvite = synchronized(actionPlannerLock) { actionPlanner?.openingReceipt(result.observation.state).orEmpty() }
        val reconciled = if (openingInvite.isNotEmpty()) openingInvite.map(::toRosterMatch)
        else if (result.observation.state == LabyrinthEntryPageState.CHARACTER_JOINED) {
            joinedPopup.stable.takeUnless { skipRoleRewardJoinedRecognition || openingInviteOwnsJoinedPopup() }.orEmpty()
        } else if (eventFreeRoleSelection || initialSelection && !_state.value.dryRun) emptyList() else labyrinthRosterReconciliationMatches(result)
        val replaceOpening = openingInvite.isNotEmpty() || labyrinthRosterReplacesExisting(result, reconciled)
        val characters = if (replaceOpening) {
            // The three confirmed picks replace the roster; add the guild's automatic grant
            // (2026-09-17: 拉比林斯 → 菈比莉斯塔) so it is never lost to an unrecognised popup.
            reconciled + labyrinthGuildGrantedRosterMatches(
                guildId = validatedRoute?.guildId,
                frameRect = EntryPixelRect(0, 0, maxOf(1, result.frameWidth), maxOf(1, result.frameHeight)),
            )
        } else {
            reconciled
        }
        val confirmedRelic = if (relicAcquisitionGate.observe(
                relicChoiceCommitted && timestampMillis > relicChoiceCommittedAt,
                result.observation.state,
                timestampMillis,
            )) {
            pendingRelicSelection.also {
                pendingRelicSelection = null
                relicChoiceCommitted = false
                relicChoiceCommittedAt = Long.MIN_VALUE
                relicChoiceCommitAttempts = 0
                relicAcquisitionGate.reset()
            }
        } else {
            null
        }
        val receiptRelics = reward?.takeIf {
            it.capturedAtMillis > relicEvidenceAfterMillis && result.relicEvidenceVersion == relicEvidenceVersion
        }?.let {
            if (it.kind == LabyrinthRelicRewardKind.ITEM_REWARD) {
                val timedOut = relicRewardHoldSince != Long.MIN_VALUE && timestampMillis - relicRewardHoldSince >= ITEM_REWARD_HOLD_TIMEOUT_MILLIS
                it.relics.filter { relic -> (timedOut || relic.slotId !in it.pendingNameSlots) && relicRewardIdentityGate.confirmed(relic) }
            } else if (relicRewardReady(it)) it.relics else emptyList()
        }.orEmpty()
        val directRelics = (fixedOpening.relics + receiptRelics).distinctBy { it.relicId }
        val relics = (listOfNotNull(confirmedRelic, purchasedRelic) + directRelics).distinctBy { it.relicId }
        val acquired = listOfNotNull(confirmedRelic, purchasedRelic).mapNotNull { it.relicId }
            .map { stagedRelics.acquired(it, timestampMillis) }.any { it }
        val finalRelics = LabyrinthRelicMerger.merge(_state.value.observedRelics, relics, timestampMillis)
        val historyTotals = if (fixedOpening.complete || openingRelicBaselineKnown) relicChoicePolicy.markStacks(finalRelics) else null
        val received = directRelics.map { relic ->
            val mark = LabyrinthRelicMark.fromLabel(relic.attribute)
            stagedRelics.received(requireNotNull(relic.relicId), mark,
                relic.attributeBonus?.toIntOrNull() ?: 0, timestampMillis, mark?.let { historyTotals?.get(it) })
        }.any { it }
        val persistedPage = result.observation.state.name
        val openingReceipt = if (initialSelection || characters.isNotEmpty() || relics.isNotEmpty()) {
            validatedRoute?.takeIf { it.enterId > 0 }?.let {
                LabyrinthOpeningRelicReceipt(it.enterId, fixedOpening.complete || openingRelicBaselineKnown)
            }
        } else null
        val signature = buildString {
            append(persistedPage)
            append(";opening=").append(openingReceipt)
            characters.forEach { character ->
                append('|')
                append(character.slotId)
                append(':')
                append(character.characterId)
                append(':')
                append(character.displayName)
            }
            relics.forEach { relic ->
                append('|')
                append(relic.slotId)
                append(':')
                append(relic.relicId)
                append(':')
                append(relic.attribute)
            }
            stagedRelics.records.toSortedMap(compareBy { it.name }).forEach { (mark, record) ->
                append("|${mark.name}:${record.stacks}:${record.source.name}")
            }
        }
        if (signature == lastPersistedObservationSignature) {
            if (activeSessionId != sessionId || activeRunStartedAt != expectedStartedAt || !balancedLifecycleCurrent(requestLifecycleEpoch)) return false
            applyRelicCancellations(stagedRelics)
            relicStackLedger = stagedRelics
            return true
        }
        return try {
            persistenceMutex.withLock {
                if (activeSessionId != sessionId || activeRunStartedAt != expectedStartedAt || !balancedLifecycleCurrent(requestLifecycleEpoch)) return@withLock false
                if (storedAssetsFromPriorRun && store != null && !_state.value.dryRun &&
                    (characters.isNotEmpty() || relics.isNotEmpty())) {
                    val fresh = store.startNew(accountId, timestampMillis)
                    if (activeSessionId != sessionId || !balancedLifecycleCurrent(requestLifecycleEpoch)) return@withLock false
                    activeRunStartedAt = fresh.startedAt
                    expectedStartedAt = fresh.startedAt
                    storedAssetsFromPriorRun = false
                }
                val snapshot = store?.takeUnless { storedAssetsFromPriorRun }?.recordPage(
                    accountId = accountId,
                    page = persistedPage,
                    characters = characters,
                    nowMillis = timestampMillis,
                    relics = relics,
                    replaceCharacters = replaceOpening,
                    expectedStartedAt = expectedStartedAt,
                    relicStacks = stagedRelics.records,
                    openingRelicReceipt = openingReceipt,
                )
                if (activeSessionId != sessionId || activeRunStartedAt != expectedStartedAt || !balancedLifecycleCurrent(requestLifecycleEpoch)) return@withLock false
                applyRelicCancellations(stagedRelics)
                if (snapshot != null) stagedRelics.acceptCommitted(snapshot.relicStacks)
                relicStackLedger = stagedRelics
                lastPersistedObservationSignature = signature
                if (fixedOpening.complete) openingRelicBaselineKnown = true
                if (acquired || received) invalidateRelicEvidence(timestampMillis)
                if (characters.isNotEmpty()) {
                    val confirmedIds = characters.mapNotNull { it.characterId }.map(::canonicalLabyrinthRoleId).toSet()
                    synchronized(pendingAcquiredCharacterIds) {
                        pendingAcquiredCharacterIds.removeAll { canonicalLabyrinthRoleId(it) in confirmedIds }
                        pendingAcquiredCharacterId = pendingAcquiredCharacterIds.firstOrNull()
                    }
                }
                val nextJoined = snapshot?.joinedCharacters ?: LabyrinthRosterMerger.merge(
                    _state.value.joinedCharacters, characters, timestampMillis, replaceOpening)
                if (openingInvite.isNotEmpty()) synchronized(actionPlannerLock) { actionPlanner?.consumeOpeningReceipt() }
                if (nextJoined.isNotEmpty()) lastKnownJoinedCharacters = nextJoined
                _state.value = _state.value.copy(
                    joinedCharacters = nextJoined,
                    observedRelics = snapshot?.observedRelics ?: LabyrinthRelicMerger.merge(_state.value.observedRelics, relics, timestampMillis),
                    pendingAcquiredCharacterId = pendingAcquiredCharacterId,
                )
                val receiptRelicIds = receiptRelics.mapNotNull { it.relicId }.toSet()
                val purchasedRelicId = purchasedRelic?.relicId
                val regularRelicIds = relics.mapNotNull { it.relicId }
                    .filterNot { it in receiptRelicIds || it == purchasedRelicId }
                val block = currentLedgerNode()?.blockId
                var resolvedUnidentified = false
                if (result.observation.state == LabyrinthEntryPageState.CHARACTER_JOINED && !replaceOpening) {
                    for (match in characters) match.characterId?.let { id ->
                        if (alphaRupeeLedger.resolveUnidentifiedUnit(
                                joinedSlotReceiptKey(block, joinedPopup.batchId, joinedPopup.scrolled, match.slotId),
                                id, timestampMillis, block)) resolvedUnidentified = true
                    }
                }
                if (reward?.kind == LabyrinthRelicRewardKind.ITEM_REWARD) {
                    val choice = (pendingLedgerChoice ?: lastEventChoiceOnBlock)?.takeIf { it.blockId == block }?.choiceId
                    for (match in receiptRelics) {
                        recordedItemSlots += match.slotId
                        if (choice != null && alphaRupeeLedger.resolveUnidentifiedRelic(
                                "relic:unidentified:event:$block:$choice:${match.slotId}",
                                requireNotNull(match.relicId), timestampMillis, block)) resolvedUnidentified = true
                    }
                }
                val purchasedAdded = if (purchasedRelicId != null) {
                    alphaRupeeLedger.onShopRelicConfirmed(
                        unidentifiedShopRelicKey(relicReceiptKey),
                        purchasedRelicId,
                        timestampMillis,
                        block,
                    )
                } else false
                val regularAdded = alphaRupeeLedger.onAssetsConfirmed(characters.mapNotNull { it.characterId }, regularRelicIds,
                    timestampMillis, currentLedgerNode()?.blockId, initial = initialSelection || replaceOpening)
                val receiptAdded = if (receiptRelicIds.isNotEmpty()) {
                    alphaRupeeLedger.onAssetsConfirmed(emptyList(), receiptRelicIds,
                        timestampMillis, currentLedgerNode()?.blockId,
                        initial = reward?.kind == LabyrinthRelicRewardKind.RELIC_EFFECT && isOpeningRelicReceiptContext())
                } else false
                if ((purchasedAdded || regularAdded || receiptAdded || resolvedUnidentified) && !initialSelection) forkReviewDirty.set(true)
                true
            }
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            if (activeSessionId == sessionId) {
                lastPersistedObservationSignature = null
                requestStopAfterFailure(sessionId, "保存本局队伍/遗物失败：${failure.message ?: "未知错误"}")
            }
            false
        }
    }

    /** A Boss tab change is a team boundary even though the page type stays the same. */
    private fun synchronizeBossEditor(result: LabyrinthEntryFrameResult) {
        if (actionInFlight.get() || pendingBattleTeamAction?.switchReceipt != null) return
        val observation = result.battleTeamSelection ?: return
        if (observation.recognitionState != com.landosol.toolbox.labyrinth.vision.LabyrinthBattleTeamRecognitionState.STABLE) return
        val index = observation.bossTeamIndex ?: return
        if (combatContext?.kind == LabyrinthCombatKind.BOSS &&
            bossEditorPreparationStage !in setOf(
                LabyrinthBossEditorPreparationStage.INACTIVE,
                LabyrinthBossEditorPreparationStage.COMPLETE,
            )
        ) {
            // Preparation deliberately visits tabs out of the normal 1 -> 2 -> 3 commit flow.
            // Treat those transitions as cleanup navigation, never as a submitted team boundary.
            bossEditorTeamIndex = index
            pendingBossTeamAdvance = null
            bossEditorBlocked = false
            combatContext = (combatContext ?: LabyrinthCombatContext(LabyrinthCombatKind.BOSS))
                .copy(kind = LabyrinthCombatKind.BOSS, teamIndex = index)
            _state.value = _state.value.copy(combatContext = combatContext)
            return
        }
        if (bossEditorTeamIndex == index) return
        unresponsiveTeamCharacterIds = emptySet()
        val pending = pendingBossTeamAdvance
        if (bossEditorTeamIndex == null) {
            bossEditorBlocked = index != 1
        } else if (pending?.first == index) {
            val advance = labyrinthBossTeamAdvanceDisposition(bossTeamMode, pending.second)
            if (advance.committedIds.isNotEmpty()) {
                synchronized(currentBattleTeamSignatures) {
                    currentBattleTeamSignatures += labyrinthBattleTeamSignature(advance.committedIds)
                }
                synchronized(committedBattleCharacterIds) {
                    committedBattleCharacterIds += advance.committedIds
                }
            }
            preparedBossFirstTeamIds = advance.preparedSingleTeamIds
        } else {
            // Untracked manual tab changes may hide other teams' members. Never silently reuse
            // the first team's recommendation against a different editor.
            bossEditorBlocked = true
        }
        pendingBossTeamAdvance = null
        bossEditorTeamIndex = index
        activeNodeArea = activeNodeArea ?: labyrinthPersistedBossNode(validatedRoute)?.area
        combatContext = (combatContext ?: LabyrinthCombatContext(LabyrinthCombatKind.BOSS))
            .copy(kind = LabyrinthCombatKind.BOSS, teamIndex = index)
        lastBattleTeamRecommendationKey = null
        resetBattleTeamExecutionTracking()
        _state.value = _state.value.copy(combatContext = combatContext)
    }

    /** Clear viewport-local proposals on page changes; route and acquisition context may survive. */
    private fun invalidatePreviousPageState(
        pageState: LabyrinthEntryPageState,
        preservePendingNodeMoveConfirmation: Boolean = false,
    ) {
        val previous = lastObservedPageState
        if (previous == pageState) return
        lastObservedPageState = pageState
        if (pageState != LabyrinthEntryPageState.BATTLE_TEAM_SELECTION && pageState != LabyrinthEntryPageState.UNKNOWN) {
            lastBattleRosterSwipeAt = null
        }

        if (pageState != LabyrinthEntryPageState.NODE_SELECTION) {
            finalBossLocalizationStartedAt = Long.MIN_VALUE
            resetPendingNodeClickStability()
            resetStrongRouteTargetBinding()
            resetNodeScrollSearchGate()
            if (!preservePendingNodeMoveConfirmation) {
                pendingNodeTransition = null
                moveConfirmation.resetConfirmation()
            }
            _state.value.routeProgress?.let { progress ->
                if (progress.nextNodeLabel != null || progress.nextNodeRect != null) {
                    _state.value = _state.value.copy(
                        routeProgress = progress.copy(nextNodeLabel = null, nextNodeRect = null),
                    )
                }
            }
        }
        if (pageState != LabyrinthEntryPageState.BATTLE_TEAM_SELECTION) {
            lastBattleTeamRecommendationKey = null
            lastBattleTeamRecommendationLog = null
            lastBattleTeamSelectionPlanLog = null
            _state.value = _state.value.copy(
                battleTeamRecommendation = null,
                battleTeamRecommendationUnavailableReason = null,
                battleTeamSelectionPlan = null,
            )
        }
        if (pageState != LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION) {
            if (pageState != LabyrinthEntryPageState.UNKNOWN) {
                resetFreeRoleSearch()
                eventFreeRoleSelectedCharacterIds.clear()
                eventFreeRoleObservedSelectedCount = 0
                eventFreeRoleLastSelectAt = Long.MIN_VALUE
                resetEventFreeRoleProgress()
            }
            _state.value = _state.value.copy(roleRewardChoiceDecision = null)
        }
        if (pageState != LabyrinthEntryPageState.EVENT_CHOICE) {
            _state.value = _state.value.copy(eventChoiceDecision = null)
            resetEventChoiceCommit()
        }
    }

    /**
     * EX/Boss-only discovery pass for the game's official “有效效果” filter.
     *
     * The filter is useful encounter-specific evidence, but it is not allowed to become a blind
     * team selector. We first switch to the filter, rewind/scan the complete roster with the same
     * visual scrollbar gates used by normal auto-team search, record only safely identified cards,
     * then restore “全部”. Only after that visual round-trip is confirmed may team scoring run.
     */
    private fun refreshEffectiveCharacterScan(
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
        frameWidth: Int,
        frameHeight: Int,
        timestampMillis: Long,
    ) {
        if (activeSessionId != sessionId || _state.value.dryRun) return
        if (result.observation.state != LabyrinthEntryPageState.BATTLE_TEAM_SELECTION) return
        if (combatContext?.kind !in setOf(LabyrinthCombatKind.EX, LabyrinthCombatKind.BOSS)) return
        if (combatContext?.kind == LabyrinthCombatKind.BOSS &&
            bossEditorPreparationStage != LabyrinthBossEditorPreparationStage.COMPLETE
        ) return
        val observation = result.battleTeamSelection ?: return
        if (_state.value.joinedCharacters.isEmpty()) {
            synchronized(effectiveExCharacterIds) { effectiveExCharacterIds.clear() }
            effectiveCharacterScanStage = LabyrinthEffectiveCharacterScanStage.COMPLETE
            effectiveCharacterScanRosterStamp = currentEffectiveScanRosterStamp()
            return
        }

        // A completed sweep survives the EX -> Boss hand-off of one encounter, but only while the
        // owned roster is unchanged, because the filtered list only shows roles this account owns.
        if (effectiveCharacterScanStage == LabyrinthEffectiveCharacterScanStage.COMPLETE &&
            effectiveCharacterScanRosterStamp != currentEffectiveScanRosterStamp()
        ) {
            effectiveCharacterScanStage = LabyrinthEffectiveCharacterScanStage.IDLE
        }
        if (effectiveCharacterScanStage == LabyrinthEffectiveCharacterScanStage.IDLE) {
            synchronized(effectiveExCharacterIds) { effectiveExCharacterIds.clear() }
            effectiveRosterSearch.reset()
            effectiveCharacterScanScrollActions = 0
            effectiveCharacterUnsafeStartedAt = Long.MIN_VALUE
            effectiveCharacterScanSkippedUnsafe = false
            effectiveCharacterScanStage = LabyrinthEffectiveCharacterScanStage.SWITCH_TO_EFFECTIVE
        }
        if (effectiveCharacterScanStage == LabyrinthEffectiveCharacterScanStage.COMPLETE) return
        if (actionInFlight.get()) return
        if (observation.recognitionState != LabyrinthBattleTeamRecognitionState.STABLE) {
            _state.value = _state.value.copy(message = "有效效果扫描：等待编组页稳定")
            return
        }
        if (lastEffectiveCharacterScanActionAt != Long.MIN_VALUE &&
            timestampMillis - lastEffectiveCharacterScanActionAt < BATTLE_TEAM_ACTION_INTERVAL_MILLIS
        ) return

        when (effectiveCharacterScanStage) {
            LabyrinthEffectiveCharacterScanStage.IDLE -> Unit

            LabyrinthEffectiveCharacterScanStage.SWITCH_TO_EFFECTIVE -> {
                if (observation.currentFilter == LabyrinthBattleElementFilter.EFFECTIVE_EFFECT) {
                    effectiveRosterSearch.reset()
                    effectiveCharacterScanStage = LabyrinthEffectiveCharacterScanStage.SCANNING
                    _state.value = _state.value.copy(message = "有效效果扫描：已进入筛选，开始从顶部完整扫描")
                    return
                }
                val target = observation.filters.firstOrNull {
                    it.filter == LabyrinthBattleElementFilter.EFFECTIVE_EFFECT
                }
                if (target == null) {
                    _state.value = _state.value.copy(message = "有效效果扫描：尚未可靠识别“有效效果”筛选按钮")
                    return
                }
                dispatchEffectiveCharacterScanAction(
                    sessionId = sessionId,
                    label = "有效效果扫描：切换有效效果",
                    action = AutomationAction.Tap(
                        ScreenPoint(
                            target.screenRect.left + target.screenRect.width / 2f,
                            target.screenRect.top + target.screenRect.height / 2f,
                        ),
                    ),
                    timestampMillis = timestampMillis,
                )
            }

            LabyrinthEffectiveCharacterScanStage.SCANNING -> {
                if (observation.currentFilter != LabyrinthBattleElementFilter.EFFECTIVE_EFFECT) {
                    effectiveRosterSearch.reset()
                    effectiveCharacterScanStage = LabyrinthEffectiveCharacterScanStage.SWITCH_TO_EFFECTIVE
                    _state.value = _state.value.copy(message = "有效效果扫描：筛选状态变化，重新确认有效效果页")
                    return
                }
                if (
                    labyrinthEffectiveFilterIsEmpty(
                        observation = observation,
                        emptyNoticeScore = result.observation.anchorScores[EntryAnchorId.BATTLE_TEAM_ROSTER_EMPTY_NOTICE],
                    )
                ) {
                    // 「未搜索到该角色」: zero effective roles is a complete answer.
                    effectiveRosterSearch.reset()
                    effectiveCharacterScanStage = LabyrinthEffectiveCharacterScanStage.RETURN_TO_ALL
                    _state.value = _state.value.copy(
                        message = "有效效果筛选下没有角色（未搜索到该角色）；本局无对策角色，准备恢复全部筛选",
                    )
                    return
                }

                val frameEvidence = labyrinthEffectiveScanFrameEvidence(observation)
                val unsafe = frameEvidence.unsafeVisibleCharacters
                synchronized(effectiveExCharacterIds) {
                    frameEvidence.confirmedCharacterIds.forEach(effectiveExCharacterIds::add)
                }

                if (unsafe.isNotEmpty()) {
                    if (effectiveCharacterUnsafeStartedAt == Long.MIN_VALUE) {
                        effectiveCharacterUnsafeStartedAt = timestampMillis
                    }
                    if (timestampMillis - effectiveCharacterUnsafeStartedAt <
                        EFFECTIVE_SCAN_UNSAFE_SETTLE_MILLIS
                    ) {
                        _state.value = _state.value.copy(
                            message = "有效效果扫描：当前页有${unsafe.size}个角色身份未过安全线；短暂等待稳定后仍会继续滚动",
                        )
                        return
                    }
                    // An unresolved portrait must never be promoted into an effective-role id,
                    // but it also must not deadlock the whole Boss/EX preparation. Keep every
                    // independently confirmed role from this viewport and continue traversing the
                    // filtered roster. A later overlapping viewport may identify the same card
                    // reliably; otherwise the unresolved card simply contributes no bonus.
                    effectiveCharacterScanSkippedUnsafe = true
                } else {
                    effectiveCharacterUnsafeStartedAt = Long.MIN_VALUE
                }

                val searchDecision = effectiveRosterSearch.observe(
                    sessionId = sessionId,
                    observation = observation,
                    recommendedIds = EFFECTIVE_SCAN_CONTEXT_IDS,
                    timestampMillis = timestampMillis,
                )
                when (searchDecision) {
                    LabyrinthBattleRosterSearchDecision.WAIT_FOR_SETTLE -> {
                        _state.value = _state.value.copy(message = "有效效果扫描：等待滚动回弹并稳定")
                    }
                    LabyrinthBattleRosterSearchDecision.EXHAUSTED -> {
                        effectiveCharacterScanStage = LabyrinthEffectiveCharacterScanStage.RETURN_TO_ALL
                        _state.value = _state.value.copy(
                            message = "有效效果扫描到底：共确认" +
                                synchronized(effectiveExCharacterIds) { effectiveExCharacterIds.size } +
                                "名" +
                                if (effectiveCharacterScanSkippedUnsafe) "；未可靠身份已跳过；准备恢复全部筛选"
                                else "；准备恢复全部筛选",
                        )
                    }
                    LabyrinthBattleRosterSearchDecision.UNAVAILABLE -> {
                        effectiveRosterSearch.reset()
                        effectiveCharacterScanScrollActions = 0
                        _state.value = _state.value.copy(message = "有效效果扫描暂时无法确认列表反馈；保持编组页并重新从顶部建立扫描")
                        return
                    }
                    LabyrinthBattleRosterSearchDecision.TO_TOP,
                    LabyrinthBattleRosterSearchDecision.NEXT_PAGE,
                    -> {
                        if (effectiveCharacterScanScrollActions >= MAX_EFFECTIVE_SCAN_SCROLL_ACTIONS) {
                            effectiveRosterSearch.reset()
                            effectiveCharacterScanScrollActions = 0
                            _state.value = _state.value.copy(message = "有效效果扫描达到单轮滚动上限；保持编组页并重新从顶部复扫")
                            return
                        }
                        val toTop = searchDecision == LabyrinthBattleRosterSearchDecision.TO_TOP
                        val step = labyrinthBattleRosterScrollStep(
                            observation, frameWidth, frameHeight,
                            if (toTop) LabyrinthBattleRosterScrollDirection.TO_TOP else LabyrinthBattleRosterScrollDirection.NEXT_PAGE,
                        ) ?: return
                        dispatchEffectiveCharacterScanAction(
                            sessionId = sessionId,
                            label = if (toTop) "有效效果扫描：返回列表顶部" else "有效效果扫描：查看下一页",
                            action = step.action,
                            timestampMillis = timestampMillis,
                            scrollDirection = step.scrollDirection,
                            scrollOriginPosition = step.scrollOriginPosition,
                        )
                    }
                }
            }

            LabyrinthEffectiveCharacterScanStage.RETURN_TO_ALL -> {
                if (observation.currentFilter == LabyrinthBattleElementFilter.ALL) {
                    effectiveCharacterScanStage = LabyrinthEffectiveCharacterScanStage.COMPLETE
                    effectiveCharacterScanRosterStamp = currentEffectiveScanRosterStamp()
                    effectiveRosterSearch.reset()
                    lastBattleTeamRecommendationKey = null
                    _state.value = _state.value.copy(
                        message = "有效效果扫描完成：确认" +
                            synchronized(effectiveExCharacterIds) { effectiveExCharacterIds.size } +
                            "名对策角色；开始生成阵容",
                    )
                    return
                }
                val target = observation.filters.firstOrNull { it.filter == LabyrinthBattleElementFilter.ALL }
                if (target == null) {
                    _state.value = _state.value.copy(message = "有效效果扫描完成，等待可靠识别“全部”筛选按钮")
                    return
                }
                dispatchEffectiveCharacterScanAction(
                    sessionId = sessionId,
                    label = "有效效果扫描：恢复全部",
                    action = AutomationAction.Tap(
                        ScreenPoint(
                            target.screenRect.left + target.screenRect.width / 2f,
                            target.screenRect.top + target.screenRect.height / 2f,
                        ),
                    ),
                    timestampMillis = timestampMillis,
                )
            }

            LabyrinthEffectiveCharacterScanStage.COMPLETE -> Unit
        }
    }

    private fun dispatchEffectiveCharacterScanAction(
        sessionId: AutomationSessionId,
        label: String,
        action: AutomationAction,
        timestampMillis: Long,
        scrollDirection: LabyrinthBattleRosterScrollDirection? = null,
        scrollOriginPosition: Double? = null,
    ) {
        if (!beginGuardedAction()) return
        traceAction(label)
        lastEffectiveCharacterScanActionAt = timestampMillis
        if (scrollDirection != null) effectiveCharacterScanScrollActions++
        launchGuardedAction(onSuppressed = {
            if (scrollDirection != null) effectiveCharacterScanScrollActions = (effectiveCharacterScanScrollActions - 1).coerceAtLeast(0)
            lastEffectiveCharacterScanActionAt = Long.MIN_VALUE
        }) {
            val executor = actionExecutor
            val result = if (executor == null) {
                AutomationActionResult.Rejected(action, "动作执行器不可用")
            } else {
                executeBalancedAction(executor, sessionId, action)
            }
            when (result) {
                is AutomationActionResult.Executed -> if (activeSessionId == sessionId) {
                    lastBattleRosterSwipeAt = if (scrollDirection != null) clock() else null
                    if (scrollDirection != null && scrollOriginPosition != null) {
                        effectiveRosterSearch.recordExecutedScroll(scrollDirection, scrollOriginPosition)
                        // Give each newly exposed viewport its own short recognition grace period.
                        effectiveCharacterUnsafeStartedAt = Long.MIN_VALUE
                    }
                    val current = _state.value
                    _state.value = current.copy(
                        actionCount = current.actionCount + 1,
                        lastActionLabel = label,
                        message = "已执行：$label；等待视觉确认",
                    )
                    overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                }
                is AutomationActionResult.Rejected -> {
                    if (scrollDirection != null) {
                        effectiveCharacterScanScrollActions = (effectiveCharacterScanScrollActions - 1).coerceAtLeast(0)
                    }
                    if (result.reason == GAME_NOT_FOREGROUND_REASON) {
                        lastEffectiveCharacterScanActionAt = Long.MIN_VALUE
                        publishWaitingForGameForeground(sessionId)
                    } else {
                        stopFromRunLogic("有效效果扫描动作被拒绝：${result.reason}")
                    }
                }
                AutomationActionResult.StaleSession -> Unit
                AutomationActionResult.Paused -> Unit
                is AutomationActionResult.DryRun -> Unit
            }
        }
    }

    private fun refreshSharedSettings(snapshot: LabyrinthStrategySnapshot?, sessionPacks: CompiledEventPackSet) {
        pathBPlanningEnabled = snapshot?.pathBPlanningEnabled == true
        battleModelStyle = snapshot?.battleModelStyle ?: LabyrinthBattleModelStyle.BALANCED
        val estimator = snapshot?.roleRuntime?.battleValueEstimator
        val profiles = snapshot?.roleRuntime?.profiles.orEmpty()
        val nextRequireLeadVanguard =
            snapshot?.settings?.effectiveFrontlineSurvivalMode?.requiresFrontlineSurvivalGate ?: false
        val nextScoring = snapshot?.roleRuntime?.document?.scoring
        if (battleValueEstimator !== estimator || battleRoleProfiles !== profiles ||
            planningRequireLeadVanguard != nextRequireLeadVanguard || planningScoringConfig != nextScoring
        ) {
            planningEstimator = createPlanningBattlePassEstimator(
                estimator = estimator,
                profiles = profiles,
                scoring = nextScoring,
                requireLeadVanguard = nextRequireLeadVanguard,
            )
            planningRequireLeadVanguard = nextRequireLeadVanguard
            planningScoringConfig = nextScoring
            planningEstimatorRevision++
        }
        battleValueEstimator = estimator
        battleRoleProfiles = profiles
        battleStrategySettingsSnapshot = snapshot?.settings ?: LabyrinthStrategySettings()
        eventCustomizationEnabledSnapshot = snapshot?.settings?.eventCustomizationEnabled == true
        eventChoiceOverridesSnapshot = snapshot?.settings?.effectiveEventChoiceOverrides()?.toMap().orEmpty()
        snapshot?.let {
            configuredBossTeamMode = snapshot.settings.bossTeamMode
            bossTeamMode = configuredBossTeamMode
            preferPureBossDamageSystem = snapshot.settings.preferPureBossDamageSystem
            specialEquipmentSettings = snapshot.settings
            responseIntervalMillis = snapshot.settings.responseIntervalMillis.toLong()
            singleBossFallbackToMultiAfterThreeFailures =
                snapshot.settings.singleBossFallbackToMultiAfterThreeFailures
            singleBossRetryCountBeforeMulti = snapshot.settings.singleBossRetryCountBeforeMulti
            rerollAfterThreeBattleFailures = snapshot.settings.rerollAfterThreeBattleFailures
            relicChoicePolicy = snapshot.settings.relicPolicy()
            shopPolicy = LabyrinthShopPolicy(
                relicChoicePolicy = relicChoicePolicy,
                buyRelics = snapshot.settings.buyRelics,
                planningPolicy = snapshot.settings.shopPlanningPolicy(),
                planningNanoTime = System::nanoTime,
                planningInputs = {
                    buildRunPlanningContext(forShop = true) to planningAcquiredIds()
                },
                observeDecision = ::publishShopPlanningDecision,
                choicePoolFor = { snapshot.roleRuntime?.rewardChoicePlanner?.imprintChoicePool(it).orEmpty() },
            ).also { if (balancedMode) it.planningSlot = shopPlanning }
            configuredOpeningRosters = snapshot.settings.openingRosters
            roleDisplayNames = snapshot.roleRuntime?.document?.characters
                ?.associate { it.characterId to it.displayName }
                .orEmpty()
            roleRewardChoicePlanner = snapshot.roleRuntime?.rewardChoicePlanner
            eventChoicePlanner = snapshot.roleRuntime?.eventChoicePlanner?.withExtensionPack(
                sessionPacks.extensionPack, sessionPacks.ruleProvenance)
            battleTeamRecommendationPlanner = snapshot.roleRuntime?.let {
                it.battleTeamRecommendationPlanner.withBattleValueEstimator(it.battleValueEstimator)
            }
            battleTeamSelectionPlanner = snapshot.roleRuntime?.battleTeamSelectionPlanner
        }
    }

    private fun planningAcquiredIds(): Set<String> =
        (_state.value.joinedCharacters.map(LabyrinthJoinedCharacter::characterId) +
            synchronized(pendingAcquiredCharacterIds) { pendingAcquiredCharacterIds.toList() })
            .mapTo(linkedSetOf(), ::canonicalLabyrinthRoleId)

    private fun loadRunScoreTarget() {
        val settings = rerollSettingsProvider?.invoke(activeRunAccountId)
        activeRunTargetScore = settings?.targetScore ?: validatedRoute?.targetScore ?: 0L
        strictProbabilityScreening = settings?.strictProbabilityScreening ?: validatedRoute?.strictProbabilityScreening ?: false
    }

    private fun cancelBackgroundScoreEvaluation() = synchronized(scoreBackgroundLock) {
        activeBackgroundCancelled?.set(true)
        activeBackgroundCancelled = null
        activeBackgroundScoreKey = null
        scoreBackgroundFuture?.let {
            it.cancel(false)
            scoreBackgroundExecutor.remove(it)
        }
        scoreBackgroundFuture = null
    }

    private fun invalidateScoreTargetCache() = synchronized(scoreBackgroundLock) {
        cancelBackgroundScoreEvaluation()
        lastCeilingEvaluation = null
        lastFullEvaluation = null
        lastBudgetExhaustedForkKey = null
    }

    private fun observeLedgerShelf(
        shop: LabyrinthShopObservation, block: Long?, timestampMillis: Long,
        scannedItems: List<LabyrinthShopItemMatch> = emptyList(),
    ) {
        if (!shop.layoutReady || shop.items.isEmpty()) return
        val full = shop.items.filter { it.visibility == LabyrinthShopItemVisibility.FULL }
            .sortedWith(compareBy({ it.screenRect.top }, { it.screenRect.left }))
        val edge = when {
            scannedItems.isNotEmpty() -> "full"
            full.size == 3 && shop.viewport?.atTop == true -> "top"
            full.size == 3 && shop.viewport?.atBottom == true -> "bottom"
            else -> null
        }
        val stock = scannedItems.ifEmpty { if (edge == null) shop.items else full }
        val items = stock.map { LedgerShelfItem(it.offerKey ?: it.slotId, it.kind.name,
            it.status.name, it.relicMatch?.takeIf { r -> r.recognized }?.relicId,
            it.roleImprintLabel, it.choiceRoleImprint, it.relicMatch?.rarity,
            observedPrice = it.observedPrice,
            choicePool = it.roleImprintLabel?.takeIf { _ -> it.choiceRoleImprint }?.let { label ->
                roleRewardChoicePlanner?.imprintChoicePool(label)?.mapTo(sortedSetOf(), ::canonicalLabyrinthRoleId)
            }.orEmpty(),
            princessFestival = it.isPrincessFestivalImprint()) }
        alphaRupeeLedger.onShelfObserved(items, block, shopDomain.refreshesUsedInVisit, timestampMillis, edge)
    }

    private fun currentOpenShop() = currentLedgerNode()?.takeIf {
        it.blockType == LabyrinthNodeTypes.SHOP && activeNodeType == LabyrinthNodeTypes.SHOP
    }?.let {
        val used = shopDomain.refreshesUsedInVisit
        val shelf = alphaRupeeLedger.observedShelf(it.blockId, used).takeIf {
            !shopDomain.refreshOwnsWallet() && shopDomain.shopScan.wholeShelfItems().isNotEmpty()
        }
        com.landosol.toolbox.labyrinth.kernel.planning.ShopVisitState(it.blockId, used, shelf,
            if (it.area == 4) alphaRupeeLedger.initialShopShelf(it.blockId) else null)
    }

    private data class ShopRouteSnapshot(val route: LabyrinthRouteJson?, val cursor: Long?,
        val visited: Set<Long>, val topology: LabyrinthRunPlanningContext, val policyKey: String)
    private var shopRouteSnapshot: ShopRouteSnapshot? = null

    private fun resolveNumericEventId(eventId: String?, area: Int?): Int? {
        val id = eventId?.trim() ?: return null
        id.toIntOrNull()?.let { return it }
        if (id == LabyrinthArenaEvent.ID) {
            return when (area) {
                1 -> 1105
                2 -> 1109
                3 -> 1113
                4, 5 -> 1117
                else -> null
            }
        }
        return null
    }

    private fun arenaEventAward(area: Int, isEx: Boolean, hasRelic40009: Boolean): Int? {
        val base = when (area) {
            1 -> 200
            2 -> 300
            3 -> 400
            4, 5 -> 500
            else -> return null
        }
        val raw = if (isEx) base * 3 / 2 else base
        return if (hasRelic40009) raw * 7 / 10 else raw
    }

    private fun buildRunPlanningContext(forShop: Boolean = false): LabyrinthRunPlanningContext? {
        if (!pathBPlanningEnabled) return null
        val blockPolicy = activeAccountBlockPolicy
        val route = validatedRoute
        val current = _state.value
        val area = activeNodeArea ?: current.routeProgress?.currentArea ?: currentLedgerNode()?.area
        if (route == null && (!forShop || area !in 3..5)) return null
        val cursor = currentLedgerNode()?.blockId ?: route?.currentBlockId
        val visited = alphaRupeeLedger.entries.filter { it.kind == LedgerKind.BLOCK_CLEARED }.mapNotNull { it.blockId }.toSet()
        val relicIds = (current.observedRelics.map { it.relicId } + relicStackLedger.ownedRelicIds())
            .mapNotNull(String::toIntOrNull).toSet()
        if (forShop && area in 3..5) {
            val policy = shopPolicy.planningPolicy
            val cached = shopRouteSnapshot?.takeIf { it.route === route && it.cursor == cursor && it.visited == visited &&
                it.topology.currentArea == area && it.topology.shopPolicy == policy && it.policyKey == blockPolicy.cacheKey }
            val topology = cached?.topology ?: LabyrinthRunPlanningContext.fromRoute(true, route, currentArea = area,
                cursor = cursor, visited = visited, observedRelicIds = emptySet(), markStacks = emptyMap(),
                reviveAvailable = false, alphaRupee = null, passEstimator = null, shopPolicy = policy,
                forShop = true, blockedCharacterIds = blockPolicy.blockedCharacterIds, estimatorTag = blockPolicy.cacheKey)
                .also { shopRouteSnapshot = ShopRouteSnapshot(route, cursor, visited, it, blockPolicy.cacheKey) }
            val counts = alphaRupeeLedger.confirmedCounts()
            val settings = topology.scoreSettings
            val ticks = baseScore(settings, counts) * settings.scoreRates.getValue(topology.difficulty)
            val openShop = currentOpenShop()
            val relics = relicIds.toSortedSet()
            val marks = relicChoicePolicy.markStacks(current.observedRelics, relicMarkStackCalibration).toSortedMap()
            val alphaRupee = alphaRupeeLedger.currentBalance
            val walletEvidence = alphaRupeeLedger.walletEvidence()
            val openingRandomRelicObserved = alphaRupeeLedger.openingRandomRelicObserved()
            val ownedIds = planningAcquiredIds()
            val confirmedAreaIds = counts.areaIds(settings)
            val targetScore = activeRunTargetScore
            val reviveAvailable = hasRelic50002(relics) && !battleRelicReviveConsumed
            val reviveUsed = if (battleRelicReviveConsumed) 1 else 0
            val liveFingerprint = buildString {
                append(topology.cacheFingerprint).append("|live|")
                append(reviveAvailable).append('|').append(reviveUsed).append('|')
                append(relics.joinToString(",")).append('|')
                append(marks.entries.joinToString(",") { "${it.key.name}:${it.value}" }).append('|')
                append(alphaRupee).append('|').append(targetScore).append('|').append(openShop).append('|')
                append(LabyrinthRunPlanningContext.assetFingerprint(ownedIds, relics)).append('|')
                append(walletEvidence.revision).append('|').append(ticks).append('|')
                append(confirmedAreaIds.sorted()).append('|').append(openingRandomRelicObserved)
            }
            return topology.copy(blockedCharacterIds = blockPolicy.blockedCharacterIds, observedRelicIds = relics, openShop = openShop, targetScore = targetScore,
                markStacks = marks, reviveAvailable = reviveAvailable, reviveUsed = reviveUsed,
                confirmedPts = ticks / 100, scoreRemainder = (ticks % 100).toInt(), confirmedAreaIds = confirmedAreaIds,
                alphaRupee = alphaRupee, walletEvidence = walletEvidence,
                openingRandomRelicObserved = openingRandomRelicObserved, cacheFingerprint = liveFingerprint)
        }
        return LabyrinthRunPlanningContext.fromRoute(
            enabled = true,
            route = route,
            cursor = cursor,
            ownedCharacterIds = planningAcquiredIds(),
            visited = visited,
            eventExam = current.lastResult?.takeIf { it.observation.state == LabyrinthEntryPageState.EVENT_CHOICE }
                ?.eventChoiceSelection?.takeIf { it.trusted }?.let { event ->
                    val node = currentLedgerNode()?.takeIf { it.blockType == LabyrinthNodeTypes.EVENT } ?: return@let null
                    val numericEventId = resolveNumericEventId(event.event.id, node.area)
                    if (numericEventId !in setOf(1105, 1109, 1113, 1117)) return@let null
                    if (exEncounterStrategyBlockId != node.blockId) return@let null
                    val strategy = exEncounter.strategy ?: return@let null
                    val quest = LabyrinthExEncounterCatalog.questIdFor(node.area, strategy) ?: return@let null
                    com.landosol.toolbox.labyrinth.kernel.planning.BattleExam(quest, node.area, isBoss = false,
                        maxTeams = 1, isEx = true, origin = BattleEncounterOrigin.EVENT,
                        eventAward = arenaEventAward(node.area, isEx = true, hasRelic40009 = 40009 in relicIds),
                        blockId = node.blockId, eventInstance = event.event.id)
                },
            openShop = currentOpenShop(),
            resolvedCursor = activeNodeType == null,
            confirmedCounts = alphaRupeeLedger.confirmedCounts(),
            openingRandomRelicObserved = alphaRupeeLedger.openingRandomRelicObserved(),
            walletEvidence = alphaRupeeLedger.walletEvidence(),
            currentArea = activeNodeArea ?: current.routeProgress?.currentArea,
            observedRelicIds = relicIds,
            markStacks = relicChoicePolicy.markStacks(current.observedRelics, relicMarkStackCalibration),
            reviveAvailable = hasRelic50002(relicIds) && !battleRelicReviveConsumed,
            alphaRupee = alphaRupeeLedger.currentBalance,
            reviveUsed = if (battleRelicReviveConsumed) 1 else 0,
            passEstimator = planningEstimator,
            estimatorTag = "$planningEstimatorRevision/${blockPolicy.cacheKey}",
            blockedCharacterIds = blockPolicy.blockedCharacterIds,
            shopPolicy = shopPolicy.planningPolicy,
            targetScore = activeRunTargetScore,
            forShop = forShop,
        )
    }

    private fun publishPathBDecision(source: String?, title: String, target: String, detail: String) {
        val summary = source?.takeIf { it.startsWith("PathB") }?.let {
            LabyrinthPathBDecisionSummary(it, title, target, detail)
        }
        val current = _state.value
        if (current.pathBDecisionSummary != summary) _state.value = current.copy(pathBDecisionSummary = summary)
    }

    private fun bindLedger(route: LabyrinthRouteJson?, startingSession: Boolean = false, dryRun: Boolean = _state.value.dryRun): Unit = synchronized(alphaRupeeLedger) {
        if (dryRun && !startingSession) return
        val key = route?.takeUnless { dryRun }?.let { LabyrinthReplayExporter.runKey(it.enterId) }
        if (!startingSession && key != null && ledgerRunKey == key && ledgerAccountId == activeRunAccountId) return
        val early = if (!startingSession && ledgerRunKey == null && key != null) alphaRupeeLedger.entries else emptyList()
        alphaRupeeLedger.reset()
        ledgerNode = null
        finalHudUnits = null
        finalHudRelics = null
        failedReceipt = null
        startedSelection = null
        replayPlan = null
        ledgerRunKey = key
        ledgerAccountId = activeRunAccountId
        val file = key?.let(::ledgerCheckpoint)
        if (file?.isFile == true) {
            val receipts = com.landosol.toolbox.core.config.AtomicConfigStore.readLegacy(file.toPath(),
                { AppLogger.w("LabyrinthLedger", "金币记录损坏，已备份至 ${it.fileName}") },
            ) { LabyrinthReplayExporter.replayJson.decodeFromString<List<LedgerEntry>>(it) }.orEmpty()
            restoringLedger = true
            try { receipts.forEach(alphaRupeeLedger::commit) } finally { restoringLedger = false }
            // A resumed session has its own trace. Seed it with the effective checkpoint.
            val runKey = requireNotNull(key)
            val now = clock()
            kernelRuntime.emit(KernelDomain.RUNTIME, KernelEventKinds.LEDGER_COMMITTED,
                RunLedgerPayload(runKey, LedgerEntry("reset:$now", LedgerKind.RESET, now)))
            alphaRupeeLedger.entries.forEach {
                kernelRuntime.emit(KernelDomain.RUNTIME, KernelEventKinds.LEDGER_COMMITTED, RunLedgerPayload(runKey, it))
            }
        }
        early.forEach(alphaRupeeLedger::commit)
        battleRelicReviveConsumed = alphaRupeeLedger.reviveConsumed()
        lastEventChoiceOnBlock = restoredLedgerChoice(currentLedgerNode()?.blockId)
        syncAlphaRupeeState()
    }

    private fun currentLedgerNode() = ledgerNode ?: labyrinthPersistedCurrentNode(validatedRoute)?.toLabyrinthMapNode()

    private fun isOpeningRelicReceiptContext() = currentLedgerNode() == null && alphaRupeeLedger.entries.none {
        it.kind == LedgerKind.NODE_ENTERED || it.kind == LedgerKind.BLOCK_CLEARED
    }

    private fun recordLedgerClear(node: LabyrinthMapNode, now: Long): Boolean {
        val areaEnd = node.isAreaLastPoint || validatedRoute?.nodes?.lastOrNull { it.area == node.area }?.blockId == node.blockId
        val firstClear = alphaRupeeLedger.onBlockCleared(node.blockId, node.area, node.blockType, areaEnd, now)
        combatContextFor(node.blockType)?.kind?.let { recordLedgerBattle(node, it, now) }
        syncAlphaRupeeState()
        return firstClear
    }

    private fun recordLedgerBattle(node: LabyrinthMapNode, kind: LabyrinthCombatKind, now: Long) {
        val event = if (node.blockType == LabyrinthNodeTypes.EVENT)
            alphaRupeeLedger.entries.lastOrNull { it.blockId == node.blockId && it.kind == LedgerKind.EVENT_CHOICE }?.txKey
                ?: "event:${node.blockId}" else null
        val key = alphaRupeeLedger.encounterKey(node.blockId, event)
        val attempt = alphaRupeeLedger.entries.lastOrNull { it.kind == LedgerKind.BATTLE_ATTEMPT && it.encounterKey == key && it.outcome == "0" }
        alphaRupeeLedger.onBattleWon(node.blockId, node.area, kind, now,
            enhanceNodeIds = validatedRoute?.openingRelics?.enhanceNodeIds,
            relicIds = _state.value.observedRelics.mapNotNull { it.relicId.toIntOrNull() }.toSet(),
            gameRemainingSec = attempt?.gameRemainingSec, winningTeamIndex = attempt?.winningTeamIndex, eventInstance = event,
            isFinalBoss = node.area == (if (validatedRoute?.difficulty == 1) 3 else 5))
    }

    private fun completeLedgerAttempt(code: Int, now: Long) {
        if (code == 1) forkReviewDirty.set(true)
        val sample = shadowBattleRecorder.completeAttempt(code, now, kernelRuntime) ?: return
        val node = currentLedgerNode() ?: return
        val event = if (node.blockType == LabyrinthNodeTypes.EVENT)
            alphaRupeeLedger.entries.lastOrNull { it.blockId == node.blockId && it.kind == LedgerKind.EVENT_CHOICE }?.txKey
                ?: "event:${node.blockId}" else null
        val key = alphaRupeeLedger.encounterKey(node.blockId, event)
        val tx = "$key:attempt:${sample.sampleId}"
        val recorded = alphaRupeeLedger.commit(LedgerEntry(tx, LedgerKind.BATTLE_ATTEMPT, now,
            node.blockId, node.area, encounterKey = key, itemId = sample.sampleId, outcome = code.toString(),
            winningTeamIndex = sample.teamIndex?.takeIf { sample.submittedTeams.size == 1 },
            gameRemainingSec = sample.gameRemainingSec, selection = startedSelection))
        failedReceipt = tx.takeIf { recorded && code != 0 }
        startedSelection = null
    }

    private fun recordBattleVictory(now: Long, kind: LabyrinthCombatKind?, bossClear: Boolean = false) {
        observeBattleCompletion()
        completeLedgerAttempt(0, now)
        val current = currentLedgerNode()
        val node = if (kind == LabyrinthCombatKind.BOSS && current?.blockType != LabyrinthNodeTypes.BOSS) {
            labyrinthPersistedBossNode(validatedRoute)?.toLabyrinthMapNode() ?: current
        } else current
        node ?: return
        val eventChoice = alphaRupeeLedger.entries.lastOrNull { it.blockId == node.blockId && it.kind == LedgerKind.EVENT_CHOICE }?.choiceId
        val numeric = eventChoice?.toIntOrNull()
        val battle = kind ?: combatContextFor(node.blockType)?.kind ?: when {
            node.blockType != LabyrinthNodeTypes.EVENT -> return
            eventChoice == "arena.normal" -> LabyrinthCombatKind.NORMAL
            eventChoice == "arena.extreme" -> LabyrinthCombatKind.EX
            numeric == null || numeric / 10 !in setOf(1105, 1109, 1113, 1117) -> return
            numeric % 10 == 2 -> LabyrinthCombatKind.EX
            else -> LabyrinthCombatKind.NORMAL
        }
        // A Boss team result may lead to another editor. The victory summary or map return confirms the clear.
        if (battle != LabyrinthCombatKind.BOSS || bossClear) {
            if (battle == LabyrinthCombatKind.BOSS && bossClear && node.area == (if (validatedRoute?.difficulty == 1) 3 else 5)) {
                recordLedgerClear(node.copy(isAreaLastPoint = true), now)
            } else {
                recordLedgerBattle(node, battle, now)
                syncAlphaRupeeState()
            }
        }
    }

    private fun restoredLedgerChoice(block: Long?): PendingLedgerChoice? {
        if (block == null) return null
        val entry = alphaRupeeLedger.entries.lastOrNull { it.kind == LedgerKind.EVENT_CHOICE && it.blockId == block &&
            it.txKey.startsWith("event:$block:") } ?: return null
        return PendingLedgerChoice(block, entry.txKey.removePrefix("event:$block:"), entry.choiceId, entry.timestampMillis)
    }

    private fun observeLedgerEventOutcome(result: LabyrinthEntryFrameResult, now: Long) {
        val pending = pendingLedgerChoice ?: lastEventChoiceOnBlock?.takeIf { it.blockId == currentLedgerNode()?.blockId } ?: return
        if (now <= pending.dispatchedAt) return
        val nextEvent = result.eventChoiceSelection?.takeIf { it.trusted && it.event.id != pending.eventId }?.event?.id
        val page = result.observation.state
        val outcome = when (page) {
            LabyrinthEntryPageState.EVENT_CHOICE -> nextEvent?.let { "event:$it" } ?: return
            LabyrinthEntryPageState.ITEM_REWARD -> {
                val reward = rewardForAccounting(result)
                when (reward?.kind) {
                    LabyrinthRelicRewardKind.ITEM_REWARD -> when {
                        reward.relics.any { it.slotId !in reward.pendingNameSlots && it.recognized } ||
                            reward.unrecognizedCandidateSlots.isNotEmpty() -> "ITEM_REWARD_RELIC"
                        reward.layoutComplete && reward.relics.isEmpty() &&
                            reward.unrecognizedCandidateSlots.isEmpty() && reward.rowSlots.isNotEmpty() -> "ITEM_REWARD_COIN"
                        else -> return
                    }
                    LabyrinthRelicRewardKind.RELIC_EFFECT ->
                        if (reward.relics.isNotEmpty()) "ITEM_REWARD_RELIC" else return
                    null -> page.name
                }
            }
            LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION, LabyrinthEntryPageState.CHARACTER_JOINED,
            LabyrinthEntryPageState.RELIC_CHOICE, LabyrinthEntryPageState.LINK_CHOICE,
            LabyrinthEntryPageState.BATTLE_CHALLENGE, LabyrinthEntryPageState.BATTLE_TEAM_SELECTION,
            LabyrinthEntryPageState.BATTLE_RESULT -> page.name
            LabyrinthEntryPageState.NODE_SELECTION -> if (eventCompletionNodeSelectionFrames >= EVENT_COMPLETION_STABLE_FRAMES - 1) page.name else return
            else -> return
        }
        val confirmedDebit = if (pending.choiceId in setOf("11071", "11072") &&
            page != LabyrinthEntryPageState.NODE_SELECTION && outcome != "ITEM_REWARD_COIN"
        ) 2000 else null
        val area = currentLedgerNode()?.area ?: activeNodeArea
        if (pendingLedgerChoice != null) {
            alphaRupeeLedger.onEventChoiceCommitted(pending.choiceId, now, pending.txKey, pending.blockId, outcome,
                confirmedDebit = confirmedDebit, area = area)
            lastEventChoiceOnBlock = pending
            pendingLedgerChoice = null
        } else {
            if (!alphaRupeeLedger.reviseEventChoice(pending.txKey, outcome, now, confirmedDebit, area = area)) return
            invalidateScoreTargetCache()
        }
        forkReviewDirty.set(true)
        syncAlphaRupeeState()
    }

    private fun commitLedgerPurchase(now: Long) {
        val purchase = ledgerPurchase ?: return
        val isRelic = ledgerPurchaseIsRelic
        val blockId = currentLedgerNode()?.blockId
        val numericRelicId = purchase.itemId?.toIntOrNull()?.takeIf { isRelic }
        alphaRupeeLedger.onEstimatedPurchase(null, !isRelic, if (isRelic) false else purchase.choiceImprint,
            validatedRoute?.openingRelics?.enhanceNodeIds,
            _state.value.observedRelics.any { it.relicId == "40003" }, now, purchase.key, purchase.itemId, blockId,
            princessFestival = purchase.princessFestival, relicId = numericRelicId)
        if (isRelic) {
            val relicId = purchase.itemId?.takeIf { it.toIntOrNull() != null }
            if (relicId != null) {
                alphaRupeeLedger.onAssetsConfirmed(emptyList(), listOf(relicId), now, blockId,
                    reconcileShopPlaceholders = false)
            } else {
                alphaRupeeLedger.onUnidentifiedRelicAcquired(unidentifiedShopRelicKey(purchase.key), now, blockId)
            }
        }
        ledgerPurchase = null
        ledgerPurchaseIsRelic = false
        plannedShopImprintIsChoice = null
        plannedShopImprintIsFestival = null
        forkReviewDirty.set(true)
        syncAlphaRupeeState()
    }

    private fun unidentifiedShopRelicKey(receiptKey: String): String =
        if (receiptKey.startsWith("purchase:")) "relic:unidentified:$receiptKey"
        else "relic:unidentified:purchase:$receiptKey"

    private fun syncAlphaRupeeState() {
        val balance = alphaRupeeLedger.currentBalance
        val current = _state.value
        if (current.alphaRupeeBalance != balance) {
            _state.value = current.copy(alphaRupeeBalance = balance)
        }
    }

    private fun publishShopPlanningDecision(decision: LabyrinthShopDecision) {
        val (source, target, detail) = when (decision) {
            is LabyrinthShopDecision.BuyRelic -> Triple(decision.planningSource,
                "购买${decision.relicDecision.choice.displayName ?: decision.relicDecision.choice.relicId}",
                decision.relicDecision.reason)
            is LabyrinthShopDecision.BuyRoleImprint -> Triple(decision.planningSource, "购买${decision.label}", decision.reason)
            is LabyrinthShopDecision.Refresh -> Triple(decision.planningSource, "刷新", decision.reason)
            is LabyrinthShopDecision.Close -> Triple(decision.planningSource, "退出", decision.reason)
            is LabyrinthShopDecision.Wait -> return
        }
        val key = source?.let { it to target }
        if (key != null && key == lastPublishedShopPathBTarget) return
        lastPublishedShopPathBTarget = key
        publishPathBDecision(source, "商店", target, detail)
    }

    private fun battleModelInputs(
        kind: LabyrinthCombatKind?,
        area: Int?,
        exEncounterStrategy: LabyrinthExEncounterStrategy?,
        observedRelics: List<LabyrinthObservedRelic>,
        markStacks: Map<LabyrinthRelicMark, Int>,
    ): BattleModelInputs {
        val route = validatedRoute
        val relicIds = observedRelics.map(LabyrinthObservedRelic::relicId)
        return BattleModelInputs(
            questId = labyrinthActiveBattleQuestId(kind, route, area, exEncounterStrategy),
            difficulty = route?.difficulty,
            relicIds = relicIds.mapNotNull(String::toIntOrNull).distinct().sorted(),
            markStacks = markStacks,
            reviveAvailable = hasRelic50002(relicIds.mapNotNull(String::toIntOrNull).toSet()) && !battleRelicReviveConsumed,
            estimator = battleValueEstimator,
            exEncounterId = if (kind == LabyrinthCombatKind.EX) exEncounterStrategy?.id else null,
            alphaRupee = alphaRupeeLedger.currentBalance,
            strategyStyle = battleModelStyle,
            isBossBattle = kind == LabyrinthCombatKind.BOSS,
            isExBattle = kind == LabyrinthCombatKind.EX,
            origin = if (labyrinthPersistedCurrentNode(route)?.blockType == LabyrinthNodeTypes.EVENT && kind != LabyrinthCombatKind.BOSS)
                BattleEncounterOrigin.EVENT else BattleEncounterOrigin.MAP,
            enhanceNodeIds = route?.openingRelics?.enhanceNodeIds,
            combatKind = kind,
        )
    }

    private data class BattleAttemptRoster(
        val acquired: List<String>, val unavailable: Set<String>, val constraint: LabyrinthBattleBlockConstraint,
    ) {
        val eligible = constraint.eligibleIds.toList()
    }

    private fun battleAttemptRoster(committed: Set<String>, policy: LabyrinthAccountBlockPolicy): BattleAttemptRoster {
        val acquired = labyrinthBattlePlanningRoster(_state.value.joinedCharacters, lastKnownJoinedCharacters)
            .map { canonicalLabyrinthRoleId(it.characterId) }.distinct()
        val unavailable = unavailableBattleCharacterIds
        return BattleAttemptRoster(acquired, unavailable,
            LabyrinthBattleBlockConstraint(acquired - committed - unavailable, policy.blockedCharacterIds))
    }

    /** Tabbed retries rebuild all three teams. A sequential retry reopens only the failed slot. */
    private data class BattleRetrySlot(val teamIndex: Int, val retainedSignatures: Set<String>, val retainedMembers: Set<String>)

    private fun nextBattleRetry(context: LabyrinthCombatContext?, submitted: Set<String>): BattleRetrySlot {
        if (context?.kind != LabyrinthCombatKind.BOSS || bossEditorTeamIndex != null || context.teamIndex <= 1)
            return BattleRetrySlot(1, emptySet(), emptySet())
        val failedTeam = submitted.lastOrNull()
        return BattleRetrySlot(context.teamIndex, submitted - setOfNotNull(failedTeam),
            committedBossCharacterIds() - failedTeam.orEmpty().split(",").toSet())
    }

    private fun BattleModelInputs.sessionValueContext(
        acquired: List<String>, profiles: Map<String, LabyrinthRoleProfile>, context: LabyrinthRoleDecisionContext,
        policy: LabyrinthAccountBlockPolicy, requireModelEstimator: Boolean = true,
    ): BattleValueContext? {
        if (acquired.isEmpty() || (requireModelEstimator && estimator !is ContextualBattleValueEstimator)) return null
        val quest = questId ?: BattleExam.UNRECOGNIZED_QUEST.takeIf {
            combatKind == LabyrinthCombatKind.NORMAL && (estimator as? ContextualBattleValueEstimator)?.supportsUnknownNormal == true
        } ?: return null
        val area = context.currentArea ?: return null
        val level = difficulty ?: return null
        return buildBattleValueContext(acquired, profiles, quest, area, level, context, relicIds, markStacks, alphaRupee,
            reviveAvailable, strategyStyle, isBossBattle = isBossBattle, isExBattle = isExBattle,
            isFinalBoss = isBossBattle && area == (if (level == 1) 3 else 5), origin = origin,
            enhanceNodeIds = enhanceNodeIds, blockedCharacterIds = policy.blockedCharacterIds)
    }

    private fun recommendBattleTeam(
        planner: LabyrinthBattleTeamRecommendationPlanner?, unavailableReason: String?, roster: BattleAttemptRoster,
        policy: LabyrinthAccountBlockPolicy, context: LabyrinthRoleDecisionContext, inputs: BattleModelInputs,
        profiles: Map<String, LabyrinthRoleProfile>, failed: Set<String>, lastFailed: String?, retryNumber: Int,
        requestedTeams: Int, allowSupplementLead: Boolean, teamIndex: Int, autoDowngradeBossMaxTeams: Int = 1,
    ): LabyrinthBalancedBattlePlanningOutput {
        if (planner == null) return LabyrinthBalancedBattlePlanningOutput(
            LabyrinthBattleTeamRecommendationResult.Unavailable(unavailableReason ?: "角色决策资料未加载"), false)
        return try {
            val model = inputs.sessionValueContext(roster.acquired, profiles, context, policy)?.copy(
                isBossBattle = inputs.isBossBattle || allowSupplementLead, startingTeamIndex = teamIndex)
            val trace = if (model == null) inputs.skipTrace(inputs.combatKind, context.currentArea, roster.acquired, profiles, context) else null
            val result = if (retryNumber > 0) planner.retryRecommendation(roster.eligible, context, failed,
                retryNumber, lastFailed, requestedTeams, allowSupplementLead, model, trace,
                blockedCharacterIds = policy.blockedCharacterIds, blockedPolicyRevision = policy.revision, bossTeamIndex = teamIndex)
            else planner.initialRecommendation(roster.eligible, context, requestedTeams, allowSupplementLead, model,
                trace, autoDowngradeBossMaxTeams, blockedCharacterIds = policy.blockedCharacterIds,
                blockedPolicyRevision = policy.revision, bossTeamIndex = teamIndex)
            LabyrinthBalancedBattlePlanningOutput(result, true)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            val oom = failure is OutOfMemoryError
            val reason = if (oom) "编组计算内存不足，已停止本次自动编组；请停止并重启辅助 App 后再试"
                else "生成第${teamIndex}队建议失败：${failure.message ?: "未知错误"}"
            LabyrinthBalancedBattlePlanningOutput(LabyrinthBattleTeamRecommendationResult.Unavailable(reason), oom)
        }
    }

    private fun battleTeamPlanningFrozen(): Boolean =
        pendingBattleTeamAction?.kind == LabyrinthBattleTeamExecutionKind.START_BATTLE || battleWaitActive

    /** Builds the recommendation consumed by the guarded battle-team execution stage. */
    private fun refreshBattleTeamRecommendation(
        sessionId: AutomationSessionId,
        pageState: LabyrinthEntryPageState,
        observation: LabyrinthBattleTeamObservation?,
    ) {
        if (activeSessionId != sessionId) return
        if (pageState != LabyrinthEntryPageState.BATTLE_TEAM_SELECTION) {
            lastBattleTeamRecommendationLog = null
            battleFormationExhaustedReason = null
            if (balancedMode) battlePlanning.invalidate()
            if (
                lastBattleTeamRecommendationKey != null ||
                _state.value.battleTeamRecommendation != null ||
                _state.value.battleTeamRecommendationUnavailableReason != null
            ) {
                lastBattleTeamRecommendationKey = null
                _state.value = _state.value.copy(
                    battleTeamRecommendation = null,
                    battleTeamRecommendationUnavailableReason = null,
                )
            }
            return
        }
        if (battleTeamPlanningFrozen()) return

        if (combatContext?.kind == LabyrinthCombatKind.BOSS &&
            bossEditorPreparationStage != LabyrinthBossEditorPreparationStage.COMPLETE
        ) {
            lastBattleTeamRecommendationKey = null
            lastBattleTeamRecommendationLog = null
            _state.value = _state.value.copy(
                battleTeamRecommendation = null,
                battleTeamRecommendationUnavailableReason = null,
                battleTeamSelectionPlan = null,
                message = "Boss编组预处理：清空队伍1/2/3并返回队伍1",
            )
            return
        }

        if (combatContext?.kind in setOf(LabyrinthCombatKind.EX, LabyrinthCombatKind.BOSS) &&
            effectiveCharacterScanStage != LabyrinthEffectiveCharacterScanStage.COMPLETE
        ) {
            lastBattleTeamRecommendationKey = null
            _state.value = _state.value.copy(
                battleTeamRecommendation = null,
                battleTeamRecommendationUnavailableReason = null,
                battleTeamSelectionPlan = null,
                message = "EX/Boss编组前正在扫描“有效效果”角色；完成后再生成阵容",
            )
            return
        }

        if (
            bossTeamMode == LabyrinthBossTeamMode.SINGLE_TEAM &&
            preparedBossFirstTeamIds.isNotEmpty() &&
            bossEditorTeamIndex in 2..3
        ) {
            _state.value = _state.value.copy(battleTeamRecommendation = null, battleTeamSelectionPlan = null,
                battleTeamRecommendationUnavailableReason = "第一队已确认；按单队首战策略核对空置队伍并前往第三队开始战斗")
            return
        }
        val partialBossTarget = bossMultiTeamTargetCount
        if (
            bossTeamMode == LabyrinthBossTeamMode.MULTI_TEAM &&
            partialBossTarget != null && partialBossTarget < 3 &&
            (bossEditorTeamIndex ?: 1) > partialBossTarget
        ) {
            _state.value = _state.value.copy(
                battleTeamRecommendation = null,
                battleTeamSelectionPlan = null,
                battleTeamRecommendationUnavailableReason =
                    "Boss已确认${partialBossTarget}支安全队伍；后续队伍留空并准备开始挑战",
            )
            return
        }

        if (publishCurrentNormalTeamHold(sessionId, observation)) return
        val current = _state.value
        val currentCombatContext = combatContext
        val battleArea = labyrinthBattleTeamArea(
            activeNodeArea, currentCombatContext?.kind, validatedRoute, current.routeProgress?.currentArea,
        )
        val encounterStrategy = when (currentCombatContext?.kind) {
            LabyrinthCombatKind.EX -> exEncounter.strategy
            LabyrinthCombatKind.BOSS -> labyrinthBossEncounterStrategy(validatedRoute)
            else -> null
        }
        val preferCohesiveDamageSystem = when (currentCombatContext?.kind) {
            LabyrinthCombatKind.EX -> true
            LabyrinthCombatKind.BOSS -> preferPureBossDamageSystem
            else -> false
        }
        val markStacks = relicChoicePolicy.markStacks(
            current.observedRelics,
            relicMarkStackCalibration,
        )
        val defenseStacks = markStacks.getValue(LabyrinthRelicMark.DEFENSE)
        val modelInputs = battleModelInputs(
            currentCombatContext?.kind, battleArea, exEncounter.strategy, current.observedRelics, markStacks,
        )
        val targetCount = encounterStrategy?.targetCount ?: currentCombatContext?.targetCount ?: 1
        val requestedBossTeamCount = if (
            currentCombatContext?.kind == LabyrinthCombatKind.BOSS &&
            bossTeamMode == LabyrinthBossTeamMode.MULTI_TEAM
        ) {
            val absoluteTarget = bossMultiTeamTargetCount ?: 3
            (absoluteTarget - currentCombatContext.teamIndex + 1).coerceIn(1, 3)
        } else {
            1
        }
        val policy = activeAccountBlockPolicy
        val teamIndex = currentCombatContext?.teamIndex ?: 1
        val usedCharacterIds = labyrinthBattleCommittedExclusions(currentCombatContext?.kind, committedBossCharacterIds())
        val roster = battleAttemptRoster(usedCharacterIds, policy)
        val acquiredCharacterIds = roster.acquired
        val eligibleCharacterIds = roster.eligible
        val unresponsiveIds = roster.unavailable
        val autoDowngradeBossMaxTeams = if (
            currentCombatContext?.kind == LabyrinthCombatKind.BOSS &&
            bossTeamMode == LabyrinthBossTeamMode.SINGLE_TEAM &&
            singleBossFallbackToMultiAfterThreeFailures &&
            currentCombatContext.teamIndex == 1 &&
            battleRetryCount == 0 &&
            preparedBossFirstTeamIds.isEmpty() &&
            usedCharacterIds.isEmpty() &&
            roster.constraint.unblockedIds.size >= 10
        ) roster.constraint.bossTeamCap(3, teamIndex) else 1
        val planner = battleTeamRecommendationPlanner
        val savedFrontlineMode = battleStrategySettingsSnapshot.effectiveFrontlineSurvivalMode
        val requestedFrontlineMode = battleFormationState.requestedMode(savedFrontlineMode)
        val candidateSelection = planner?.formationCandidateSelection(eligibleCharacterIds, requestedFrontlineMode,
            blockedCharacterIds = policy.blockedCharacterIds, blockedPolicyRevision = policy.revision)
        val reducedBossTarget = labyrinthAggressiveBossRemainingTeamTarget(
            savedFrontlineMode, bossTeamMode == LabyrinthBossTeamMode.MULTI_TEAM &&
                currentCombatContext?.kind == LabyrinthCombatKind.BOSS,
            teamIndex, eligibleCharacterIds.size, usedCharacterIds.size, unblockedRemainingCount = roster.constraint.unblockedIds.size,
        )
        if (reducedBossTarget != null) {
            bossMultiTeamTargetCount = reducedBossTarget
            battleFormationExhaustedReason = null
            lastBattleTeamRecommendationKey = null
            if (balancedMode) battlePlanning.invalidate()
            _state.value = current.copy(
                battleTeamRecommendation = null,
                battleTeamSelectionPlan = null,
                battleTeamRecommendationUnavailableReason =
                    "Boss剩余角色不足5人；保留已确认的${reducedBossTarget}队，核验剩余空队后开始挑战",
            )
            return
        }
        val cacheKey = buildString {
            append(policy.cacheKey).append('|')
            append(acquiredCharacterIds.sorted().joinToString(","))
            append("|roleGeneration=").append(roleDecisionGeneration.get())
            append("|savedFrontlineMode=").append(savedFrontlineMode.name)
            append("|requestedFrontlineMode=").append(requestedFrontlineMode.name)
            append("|effectiveFrontlineMode=").append(candidateSelection?.effectiveMode?.name ?: "pending")
            append("|candidatePool=").append(candidateSelection?.characterIds?.sorted()?.joinToString(",") ?: "pending")
            append("|area=")
            append(battleArea)
            append("|defense=")
            append(defenseStacks)
            append("|targets=")
            append(targetCount)
            append("|team=")
            append(currentCombatContext?.teamIndex ?: 1)
            append("|frontlineGate=")
            append(requestedFrontlineMode.requiresFrontlineSurvivalGate)
            append("|bossMode=")
            append(bossTeamMode.name)
            append("|fallbackMulti=")
            append(bossFallbackMultiTeamActive)
            append("|requestedBossTeams=")
            append(requestedBossTeamCount)
            append("|autoDowngradeBossMax=").append(autoDowngradeBossMaxTeams)
            append("|bossTarget=")
            append(bossMultiTeamTargetCount ?: 0)
            append("|retry=")
            append(battleRetryCount)
            append("|encounter=")
            append(encounterStrategy?.id ?: "none")
            append("|effective=")
            append(synchronized(effectiveExCharacterIds) { effectiveExCharacterIds.sorted().joinToString(",") })
            append("|cohesiveDamage=")
            append(preferCohesiveDamageSystem)
            append("|failedTeams=")
            append(synchronized(failedBattleTeamSignatures) { failedBattleTeamSignatures.sorted().joinToString(";") })
            append("|used=")
            append(usedCharacterIds.sorted().joinToString(","))
            append("|unavailable=")
            append(unresponsiveIds.sorted().joinToString(","))
        } to modelInputs.modelCacheKey
        if (
            cacheKey == lastBattleTeamRecommendationKey &&
            (current.battleTeamRecommendation != null ||
                current.battleTeamRecommendationUnavailableReason != null)
        ) {
            val message = labyrinthBattleTeamSelectionMessage(
                combatContext = currentCombatContext,
                recommendation = current.battleTeamRecommendation,
                unavailableReason = current.battleTeamRecommendationUnavailableReason,
            )
            if (current.message != message) _state.value = current.copy(message = message)
            return
        }

        // 「不可用」是否由 cacheKey 的输入唯一决定。规划器自己的结论（没有可用角色、没有合格一号位
        // 等）是输入的纯函数，可以缓存；真正的瞬时故障（资料未加载、计算抛错）不是，缓存住就等于把
        // 一次瞬时失败固定成终态、每帧都命中同一条原因。内存不足是唯一的例外：按既有注释，它绝不
        // 能每帧重算。
        val decisionContext = LabyrinthRoleDecisionContext(
            defenseMarkStacks = defenseStacks, targetCount = targetCount,
            optimizeBossVanguardSynergy = currentCombatContext?.kind == LabyrinthCombatKind.BOSS && currentCombatContext.teamIndex == 1,
            preferSingleDamageSystem = preferCohesiveDamageSystem, encounterStrategy = encounterStrategy,
            effectiveCharacterIds = synchronized(effectiveExCharacterIds) { effectiveExCharacterIds.toSet() },
            relaxedVanguardGate = currentCombatContext?.kind == LabyrinthCombatKind.BOSS && bossFallbackMultiTeamActive,
            currentArea = battleArea,
            frontlineSurvivalGateEnabled = requestedFrontlineMode.requiresFrontlineSurvivalGate,
            frontlineSurvivalMode = requestedFrontlineMode,
        )
        val allowSupplementLead = currentCombatContext?.kind == LabyrinthCombatKind.BOSS &&
            bossTeamMode == LabyrinthBossTeamMode.MULTI_TEAM && currentCombatContext.teamIndex > 1
        val failedSignatures = synchronized(failedBattleTeamSignatures) { failedBattleTeamSignatures.toSet() }
        val lastFailedSignature = synchronized(failedBattleTeamSignatures) { failedBattleTeamSignatures.lastOrNull() }
        val retryNumber = battleRetryCount
        val unavailableReason = battleTeamRecommendationUnavailableReason
        val profiles = battleRoleProfiles
        val savedBossAssessment = plannedBossModelAssessment?.takeIf {
            retryNumber == 0 && (allowSupplementLead ||
                (currentCombatContext?.kind == LabyrinthCombatKind.BOSS &&
                    bossTeamMode == LabyrinthBossTeamMode.MULTI_TEAM && teamIndex == 1 && it.autoDowngradedToMultiTeam))
        }
        val savedBossTeams = if (savedBossAssessment == null) emptyList() else plannedBossModelTeams
        val computeRecommendation = {
            val plannedRecommendation = savedBossAssessment?.let {
                planner?.plannedBossRecommendation(
                    savedBossTeams, it, teamIndex, modelInputs.questId, eligibleCharacterIds, failedSignatures, decisionContext,
                    blockedCharacterIds = policy.blockedCharacterIds, blockedPolicyRevision = policy.revision,
                )
            }
            if (plannedRecommendation != null) {
                LabyrinthBalancedBattlePlanningOutput(plannedRecommendation, true)
            } else {
                recommendBattleTeam(planner, unavailableReason, roster, policy, decisionContext, modelInputs, profiles,
                    failedSignatures, lastFailedSignature, retryNumber, requestedBossTeamCount, allowSupplementLead,
                    teamIndex, autoDowngradeBossMaxTeams)
            }
        }
        val output = if (balancedMode) {
            val key = listOf(sessionId, roleDecisionGeneration.get(), balancedSceneEpoch, planner,
                policy.cacheKey, acquiredCharacterIds.toList(), eligibleCharacterIds.toList(), decisionContext,
                failedSignatures.toList(), lastFailedSignature, retryNumber, requestedBossTeamCount, autoDowngradeBossMaxTeams,
                allowSupplementLead, bossTeamMode, bossMultiTeamTargetCount, currentCombatContext,
                usedCharacterIds.toList(), savedFrontlineMode, requestedFrontlineMode, candidateSelection,
                modelInputs.modelCacheKey, savedBossAssessment)
            val ready = battlePlanning.request(key, computeRecommendation)
            if (ready == null || (balancedDetailCapturedAt ?: Long.MIN_VALUE) <= battlePlanning.readyAt) {
                battleFormationExhaustedReason = null
                _state.value = current.copy(battleTeamRecommendation = null,
                    battleTeamRecommendationUnavailableReason = null, battleTeamSelectionPlan = null,
                    message = "编组规划进行中，等待规划返回后的新详细帧")
                return
            }
            balancedRequiredCapturedAfter = maxOf(balancedRequiredCapturedAfter, battlePlanning.readyAt)
            if (!ready.cacheable) battlePlanning.invalidate()
            ready
        } else computeRecommendation()
        if (!policyIsCurrent(sessionId, policy)) return
        val recommendationResultCacheable = output.cacheable
        val recommendationResult = output.result
        // 只缓存「由 cacheKey 唯一决定」的结果：瞬时故障不写缓存键，下一帧就会重算。
        lastBattleTeamRecommendationKey = cacheKey.takeIf { recommendationResultCacheable }
        when (recommendationResult) {
            is LabyrinthBattleTeamRecommendationResult.Ready -> {
                battleFormationExhaustedReason = null
                val originalPlan = recommendationResult.recommendation
                val downgradeAssessment = originalPlan.modelAssessment?.takeIf {
                    currentCombatContext?.kind == LabyrinthCombatKind.BOSS &&
                        bossTeamMode == LabyrinthBossTeamMode.SINGLE_TEAM &&
                        teamIndex == 1 &&
                        preparedBossFirstTeamIds.isEmpty() &&
                        usedCharacterIds.isEmpty() &&
                        it.autoDowngradedToMultiTeam &&
                        originalPlan.plannedBossTeamCount > 1
                }
                if (downgradeAssessment != null) {
                    bossTeamMode = LabyrinthBossTeamMode.MULTI_TEAM
                    bossFallbackMultiTeamActive = true
                    lastBattleTeamRecommendationKey = null
                    nodeLog(
                        "boss-auto-downgrade-multi-team soloPWin=${"%.3f".format(downgradeAssessment.pWin)} " +
                            "plannedTeams=${originalPlan.plannedBossTeamCount}",
                    )
                }
                val plannedCount = labyrinthAggressiveBossPlannedRemainingTeams(
                    savedFrontlineMode, currentCombatContext?.kind == LabyrinthCombatKind.BOSS &&
                        bossTeamMode == LabyrinthBossTeamMode.MULTI_TEAM,
                    if (downgradeAssessment != null) originalPlan.plannedBossTeamCount else requestedBossTeamCount,
                    eligibleCharacterIds.size, originalPlan.plannedBossTeamCount,
                    unblockedRemainingCount = roster.constraint.unblockedIds.size, teamIndex = teamIndex,
                )
                val planned = originalPlan.copy(
                    plannedBossTeamCount = plannedCount,
                    safeBossTeamCount = minOf(originalPlan.safeBossTeamCount, plannedCount),
                )
                battleFormationState.observe(
                    savedFrontlineMode, teamIndex, planned.formationMode, planned.formationFallbackReason,
                )
                val note = battleFormationState.fallbackNote
                val recommendation = if (note == null) planned else planned.copy(
                    reasons = (planned.reasons + note).distinct(),
                    formationFallbackReason = planned.formationFallbackReason ?: battleFormationState.stableFallbackReason,
                )
                if (
                    currentCombatContext?.kind == LabyrinthCombatKind.BOSS &&
                    bossTeamMode == LabyrinthBossTeamMode.MULTI_TEAM
                ) {
                    val bossTeamIndex = teamIndex.coerceIn(1, 3)
                    val absoluteTarget = (bossTeamIndex - 1 + recommendation.plannedBossTeamCount).coerceIn(bossTeamIndex, 3)
                    if (bossMultiTeamTargetCount == null || teamIndex == 1) {
                        bossMultiTeamTargetCount = absoluteTarget
                    } else if (policy.blockedCharacterIds.isNotEmpty() || savedFrontlineMode == LabyrinthFrontlineSurvivalMode.VERY_AGGRESSIVE) {
                        bossMultiTeamTargetCount = minOf(bossMultiTeamTargetCount!!, absoluteTarget)
                    }
                    if (teamIndex == 1) {
                        plannedBossModelAssessment = recommendation.modelAssessment?.takeIf {
                            it.adopted && it.plannedTeams.size > 1
                        }
                        plannedBossModelTeams = plannedBossModelAssessment?.plannedTeams.orEmpty()
                    }
                }
                replayPlan = recommendation.replaySelection(
                    eligibleCharacterIds, unresponsiveIds, usedCharacterIds, requestedFrontlineMode, retryNumber,
                )?.let { recommendation to it }
                _state.value = current.copy(
                    battleTeamRecommendation = recommendation,
                    battleTeamRecommendationUnavailableReason = null,
                    message = labyrinthBattleTeamSelectionMessage(
                        combatContext = currentCombatContext,
                        recommendation = recommendation,
                        unavailableReason = null,
                    ),
                )
                val log = "${recommendation.logText()} blockedEligible=${roster.constraint.blockedEligibleIds.size}"
                if (lastBattleTeamRecommendationLog != log) {
                    lastBattleTeamRecommendationLog = log
                    runCatching { AppLogger.i(TEAM_RECOMMENDATION_LOG_TAG, log) }
                }
            }

            is LabyrinthBattleTeamRecommendationResult.Unavailable -> {
                if (teamIndex == 1) clearPlannedBossModelTeams()
                battleFormationState.observe(
                    savedFrontlineMode, teamIndex, recommendationResult.formationMode,
                    recommendationResult.formationFallbackReason,
                )
                val stableFallback = battleFormationState.stableFallbackReason != null ||
                    recommendationResult.formationFallbackReason != null
                val exhausted = savedFrontlineMode == LabyrinthFrontlineSurvivalMode.VERY_AGGRESSIVE &&
                    recommendationResultCacheable && stableFallback &&
                    recommendationResult.formationMode == LabyrinthFrontlineSurvivalMode.STABLE &&
                    recommendationResult.failureKind in setOf(
                        LabyrinthBattleFormationFailure.NO_LEGAL_FORMATION,
                        LabyrinthBattleFormationFailure.EXHAUSTED_AFTER_STABLE,
                    )
                val reason = if (eligibleCharacterIds.isEmpty() && missingBattleRosterIds.isNotEmpty()) {
                    "本局已获得${acquiredCharacterIds.size}名角色；本场筛选后无可用候选"
                } else recommendationResult.reason
                battleFormationExhaustedReason = reason.takeIf { exhausted }
                _state.value = current.copy(
                    battleTeamRecommendation = null,
                    battleTeamRecommendationUnavailableReason = reason,
                    message = labyrinthBattleTeamSelectionMessage(
                        combatContext = currentCombatContext,
                        recommendation = null,
                        unavailableReason = reason,
                    ),
                )
                val log = "第${teamIndex}队建议不可用：$reason blockedEligible=${roster.constraint.blockedEligibleIds.size}"
                if (lastBattleTeamRecommendationLog != log) {
                    lastBattleTeamRecommendationLog = log
                    runCatching { AppLogger.w(TEAM_RECOMMENDATION_LOG_TAG, log) }
                }
            }
        }
    }

    /** Reuses only the verified ordinary first-attempt team; a new score recommendation is not required. */
    internal fun publishCurrentNormalTeamHold(
        sessionId: AutomationSessionId,
        observation: LabyrinthBattleTeamObservation?,
    ): Boolean {
        if (activeSessionId != sessionId || observation == null || !labyrinthRequestsCurrentNormalBattleTeam(
                battleStrategySettingsSnapshot, combatContext?.kind, battleRetryCount,
            )
        ) return false
        val plan = (battleTeamSelectionPlanner ?: currentNormalTeamHoldPlanner).plan(
            sessionId = sessionId,
            recommendation = null,
            observation = observation,
            holdCurrentTeamRequested = true,
            blockedCharacterIds = activeAccountBlockPolicy.blockedCharacterIds,
            blockedPolicyRevision = activeAccountBlockPolicy.revision,
        )
        if (!plan.holdCurrentTeam || !plan.teamReady) return false
        battleFormationExhaustedReason = null
        lastBattleTeamRecommendationKey = null
        if (balancedMode) battlePlanning.invalidate()
        _state.value = _state.value.copy(
            battleTeamRecommendation = null,
            battleTeamRecommendationUnavailableReason = null,
            battleTeamSelectionPlan = plan,
            message = "普通战沿用已确认的满5人现队，普战跳编队优先生效，准备开始战斗",
        )
        logBattleTeamSelectionPlan(plan)
        return true
    }

    private fun logBattleTeamSelectionPlan(plan: LabyrinthBattleTeamSelectionPlan) {
        val key = plan.logKey()
        if (lastBattleTeamSelectionPlanLog == key) return
        lastBattleTeamSelectionPlanLog = key
        runCatching { AppLogger.i(TEAM_SELECTION_PLAN_LOG_TAG, plan.logText()) }
    }

    private fun refreshBattleTeamSelectionPlan(
        sessionId: AutomationSessionId,
        pageState: LabyrinthEntryPageState,
        observation: com.landosol.toolbox.labyrinth.vision.LabyrinthBattleTeamObservation?,
    ) {
        if (activeSessionId != sessionId) return
        if (battleTeamPlanningFrozen()) return
        if (pageState == LabyrinthEntryPageState.BATTLE_TEAM_SELECTION &&
            publishCurrentNormalTeamHold(sessionId, observation)) return
        val recommendation = _state.value.battleTeamRecommendation
        val planner = battleTeamSelectionPlanner
        if (
            pageState != LabyrinthEntryPageState.BATTLE_TEAM_SELECTION ||
            recommendation == null ||
            observation == null ||
            planner == null
        ) {
            if (pageState != LabyrinthEntryPageState.BATTLE_TEAM_SELECTION) {
                lastBattleTeamSelectionPlanLog = null
            }
            if (_state.value.battleTeamSelectionPlan != null) {
                _state.value = _state.value.copy(battleTeamSelectionPlan = null)
            }
            return
        }
        val recommendationKey = recommendation.members.joinToString(",") {
            canonicalLabyrinthRoleId(it.characterId)
        }
        if (exhaustedBattleRosterFiltersKey != recommendationKey) {
            exhaustedBattleRosterFiltersKey = recommendationKey
            exhaustedBattleRosterFilters.clear()
        }
        val plan = planner.plan(
            sessionId = sessionId,
            recommendation = recommendation,
            observation = observation,
            blockedCharacterIds = activeAccountBlockPolicy.blockedCharacterIds,
            blockedPolicyRevision = activeAccountBlockPolicy.revision,
            exhaustedFilters = exhaustedBattleRosterFilters.toSet(),
            unavailableCharacterIds = unavailableBattleCharacterIds + if ((observation.bossTeamIndex ?: 1) > 1)
                committedBossCharacterIds() else emptySet(),
            // Reuse a confirmed full ordinary-battle team only when the saved switch is on.
            // Retries always return to recommendation-based selection.
            holdCurrentTeamRequested = labyrinthRequestsCurrentNormalBattleTeam(
                settings = battleStrategySettingsSnapshot,
                kind = combatContext?.kind,
                retryCount = battleRetryCount,
            ),
        )
        val current = _state.value
        _state.value = current.copy(
            battleTeamSelectionPlan = plan,
            message = labyrinthBattleTeamSelectionMessage(
                combatContext = combatContext,
                recommendation = recommendation,
                unavailableReason = null,
                selectionPlan = plan,
            ),
        )
        logBattleTeamSelectionPlan(plan)
    }

    /**
     * Polls for channel SDK login dialogs while the entry flow has not yet handed the run to route
     * execution. Independent of frames, so a portrait SDK page that never yields a landscape frame
     * is still seen. The loop ends by itself within one interval once this session is no longer
     * the active one.
     */
    private fun startChannelPromptPoll(sessionId: AutomationSessionId): Job? {
        val prompts = channelPrompts ?: return null
        return actionScope.launch {
            while (activeSessionId == sessionId) {
                if (!entryPhaseComplete && !_state.value.paused) pollChannelPrompt(sessionId, prompts)
                delay(CHANNEL_PROMPT_POLL_MILLIS)
            }
        }
    }

    private suspend fun pollChannelPrompt(
        sessionId: AutomationSessionId,
        prompts: com.landosol.toolbox.automation.session.ChannelLoginPromptAssistant,
    ) {
        // Cheap look first, so an empty screen never takes the action latch from frame actions.
        if (prompts.peek() == null) {
            prompts.markAbsent()
            channelPromptVisibleUntil = Long.MIN_VALUE
            channelPromptMessage = null
            return
        }
        if (balancedMode && (manualPauseRequested.get() || stopRequested.get() || _state.value.paused)) return
        if (!beginGuardedAction(requireFreshEvidence = false)) return
        try {
            val now = clock()
            // Node clicks and the gesture fallback both go through this session's executor, so
            // they keep the session and pause checks every other entry action has.
            val actions = com.landosol.toolbox.automation.session.SessionBoundChannelPromptActions(actionExecutor, sessionId)
            when (val step = prompts.step(now, actions)) {
                com.landosol.toolbox.automation.session.ChannelPromptStep.None -> {
                    channelPromptVisibleUntil = Long.MIN_VALUE
                    channelPromptMessage = null
                }
                is com.landosol.toolbox.automation.session.ChannelPromptStep.Seen -> {
                    channelPromptVisibleUntil = now + CHANNEL_PROMPT_HOLD_MILLIS
                    channelPromptMessage = "渠道登录界面：${step.label}，确认中"
                }
                is com.landosol.toolbox.automation.session.ChannelPromptStep.Activated -> {
                    channelPromptVisibleUntil = now + CHANNEL_PROMPT_HOLD_MILLIS
                    channelPromptMessage = "渠道登录界面：${step.label}，已点击"
                    if (activeSessionId == sessionId) {
                        val current = _state.value
                        _state.value = current.copy(
                            actionCount = current.actionCount + 1,
                            lastActionLabel = step.label,
                            message = channelPromptMessage,
                        )
                        overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                    }
                }
                is com.landosol.toolbox.automation.session.ChannelPromptStep.Exhausted -> {
                    channelPromptVisibleUntil = Long.MIN_VALUE
                    channelPromptMessage = null
                    if (activeSessionId == sessionId) stopFromRunLogic(step.reason)
                }
            }
        } finally {
            endGuardedAction()
        }
    }

    private fun handleActionDecision(
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
        frameWidth: Int,
        frameHeight: Int,
        timestampMillis: Long,
    ) {
        if (actionInFlight.get() || activeSessionId != sessionId) return
        if (!balancedFreshInput()) { traceReject("STALE_DETAILED_EVIDENCE"); return }
        val planner = actionPlanner ?: return
        if (holdInitial1088Recovery(result, timestampMillis)) return
        val decision = synchronized(actionPlannerLock) {
            planner.decide(
                state = result.observation.state,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                nowMillis = timestampMillis,
                anchorScores = result.observation.anchorScores,
                anchorMatches = result.anchorMatches,
                openingCharacterMatches = result.openingCharacterMatches,
                openingCharacterSelection = result.openingCharacterSelection,
                entryRedundancy = result.entryRedundancy,
            )
        }
        when (decision) {
            is LabyrinthEntryActionDecision.Wait -> {
                if (activeSessionId == sessionId && _state.value.message != decision.reason) {
                    _state.value = _state.value.copy(message = decision.reason)
                }
            }
            is LabyrinthEntryActionDecision.Execute -> {
                if (decision.kind == LabyrinthEntryActionKind.SELECT_INITIAL_CHARACTER) {
                    val chosen = synchronized(actionPlannerLock) { planner.pendingInitialCharacterId() }
                    if (chosen == "1088" || chosen == "1002") {
                        nodeLog("initial-1088-selection 选人 frame=" + (result.initial1088RefinementContext?.frameSequence ?: 0) +
                            " capturedAt=" + timestampMillis + " chosen=" + chosen + " label=" + decision.label +
                            " recovery=" + _state.value.initial1088Recovery?.status)
                    }
                }
                dispatchAction(sessionId, decision)
            }
            is LabyrinthEntryActionDecision.Complete ->
                if (decision.state == LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE && reentryRequiresActiveRun) {
                    val settled = reentryInterruptedInFinalSettlement
                    reentryRequiresActiveRun = false
                    reentryInterruptedInFinalSettlement = false
                    if (settled) {
                        nodeLog("reentry-after-final-settlement observed idle dawn home; completing cleared run")
                        markRunCleared(sessionId)
                    } else {
                        finishFromPlanner(
                            sessionId,
                            "重新登录后原对局已不在进行中（黎明界处于出发页），已停止以免误开新局",
                        )
                    }
                } else if (!nodeExecutionConfigured() && labyrinthCompletionWaitsWithoutRoute(decision.state)) {
                    // The run-clear settlement chain is owned by route execution. Without a
                    // configured route there is nobody to drive it, but stopping on the score
                    // page abandons a finished run mid-settlement. Stay put and say so.
                    _state.value = _state.value.copy(
                        message = "已到达通关结算页 ${decision.state.name}；未配置路线，保持在当前页不自动点击",
                    )
                } else if (nodeExecutionConfigured() && shouldHandOffToRouteExecution(decision.state)) {
                    // A live session can be started on the map or on a route-owned page. Hand it
                    // to the route executor instead of treating the entry planner as finished.
                    initial1088HandoffEvidence.record(decision.state, initialStartExecuted,
                        allowInitial1088GeometryRefinement(), timestampMillis)
                    entryPhaseComplete = true
                    existingRunResumeHandoffArmed = false
                    reentryRequiresActiveRun = false
                    reentryInterruptedInFinalSettlement = false
                    _state.value = _state.value.copy(
                        message = if (decision.state == LabyrinthEntryPageState.NODE_SELECTION) {
                            "入口流程完成，开始按已保存路线执行"
                        } else {
                            "检测到中途运行页面 ${decision.state.name}，接管当前路线执行"
                        },
                    )
                } else {
                    finishFromPlannerWithoutIncident(sessionId, decision.reason)
                }
            is LabyrinthEntryActionDecision.Stop -> finishFromPlanner(sessionId, decision.reason)
        }
    }

    private fun dispatchAction(
        sessionId: AutomationSessionId,
        decision: LabyrinthEntryActionDecision.Execute,
    ) {
        if (!beginGuardedAction()) return
        traceAction(decision.label)
        launchGuardedAction(onSuppressed = {
            synchronized(actionPlannerLock) { actionPlanner = createActionPlanner() }
        }) {
            val executor = actionExecutor
            val result = if (executor == null) {
                AutomationActionResult.Rejected(decision.action, "动作执行器不可用")
            } else {
                executeBalancedAction(executor, sessionId, decision.action)
            }
            when (result) {
                is AutomationActionResult.Executed -> {
                    if (activeSessionId == sessionId && decision.kind == LabyrinthEntryActionKind.SCROLL_INITIAL_CHARACTERS) {
                        synchronized(actionPlannerLock) { actionPlanner?.confirmOpeningScrollExecuted() }
                    }
                    if (activeSessionId == sessionId && decision.kind == LabyrinthEntryActionKind.INVITE_INITIAL_CHARACTERS) {
                        synchronized(actionPlannerLock) { actionPlanner?.confirmInviteExecuted() }
                    }
                    if (activeSessionId == sessionId && decision.kind == LabyrinthEntryActionKind.START_DAWN_REALM) {
                        synchronized(actionPlannerLock) { actionPlanner?.resetOpeningSelection() }
                        initialStartExecuted = true
                        openingStateReset.set(false)
                        openingRelicBaselineKnown = false
                        battleRelicReviveConsumed = false
                    }
                    if (decision.kind == LabyrinthEntryActionKind.CLOSE_CHARACTER_JOINED) {
                        joinedPopup.afterClose()
                        freeRoleJoinedAccountedIds = emptySet()
                    }
                    if (decision.kind == LabyrinthEntryActionKind.CLOSE_ITEM_REWARD) resetRelicRewardObservation()
                    if (decision.kind == LabyrinthEntryActionKind.RESUME_DAWN_REALM) {
                        // The next page may be the node map, a choice page, or an unfinished
                        // CHARACTER_JOINED reward from before the app/session was restarted.
                        existingRunResumeHandoffArmed = true
                    }
                    if (activeSessionId == sessionId) {
                        val current = _state.value
                        _state.value = current.copy(
                            actionCount = current.actionCount + 1,
                            lastActionLabel = decision.label,
                            message = "已执行：${decision.label}",
                        )
                        overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                    }
                }
                is AutomationActionResult.Rejected -> {
                    if (decision.kind == LabyrinthEntryActionKind.RESUME_DAWN_REALM) {
                        existingRunResumeHandoffArmed = false
                    }
                    if (result.reason == GAME_NOT_FOREGROUND_REASON) {
                        synchronized(actionPlannerLock) {
                            actionPlanner = createActionPlanner()
                        }
                        publishWaitingForGameForeground(sessionId)
                    } else {
                        stopFromRunLogic("点击被拒绝：${result.reason}")
                    }
                }
                AutomationActionResult.StaleSession -> Unit
                AutomationActionResult.Paused -> Unit
                is AutomationActionResult.DryRun -> Unit
            }
        }
    }

    /**
     * Stop initiated by the run's own logic (a terminal page, a rejected tap, a planner stop).
     *
     * When a batch owns this run the MediaProjection session belongs to the batch, not to the
     * run: the next run reuses it, and Android 14+ would demand a fresh consent if it were
     * released here. 2026-09-17 live: the cleared run's stop released capture, so the following
     * client-invalidation step found no capture and the batch halted with
     * CLIENT_INVALIDATION_FAILED. Only a user-initiated [stop] releases capture during a batch.
     */
    internal suspend fun stopFromRunLogic(reason: String): Boolean =
        stop(reason, releaseCapture = currentRunId == null)

    private fun resetEventChoiceCommit() {
        eventChoiceCommitted = false
        eventChoiceCommittedAt = Long.MIN_VALUE
        eventChoiceCommitAttempts = 0
        eventChoiceCommittedChoiceId = null
        eventChoiceRejectedIds.clear()
    }

    private fun finishFromPlanner(sessionId: AutomationSessionId, reason: String, stopImmediately: Boolean = false) =
        finishFromPlannerInternal(sessionId, reason, stopImmediately, captureIncidentOnStop = true)

    private fun finishFromPlannerWithoutIncident(sessionId: AutomationSessionId, reason: String) =
        finishFromPlannerInternal(sessionId, reason, stopImmediately = false, captureIncidentOnStop = false)

    private fun finishFromPlannerInternal(
        sessionId: AutomationSessionId,
        reason: String,
        stopImmediately: Boolean,
        captureIncidentOnStop: Boolean,
    ) {
        if (_state.value.paused || manualPauseRequested.get()) return
        if (stopImmediately) {
            if (activeSessionId != sessionId || !stopRequested.compareAndSet(false, true)) return
            currentFrameTriggeredStop = true
            if (captureIncidentOnStop) captureActiveIncident(sessionId, reason)
            actionScope.launch {
                if (activeSessionId != sessionId) return@launch
                if (_state.value.paused || manualPauseRequested.get()) {
                    stopRequested.set(false)
                    return@launch
                }
                stopFromRunLogic(reason)
            }
            return
        }
        if (!beginGuardedAction(requireFreshEvidence = false)) return
        currentFrameTriggeredStop = true
        if (captureIncidentOnStop) captureActiveIncident(sessionId, reason)
        launchGuardedAction(requireFreshEvidence = false) {
            if (activeSessionId == sessionId && !_state.value.paused && !manualPauseRequested.get()) {
                stopFromRunLogic(reason)
            }
        }
    }

    private fun finishFromPlannerAndRequestReroll(
        sessionId: AutomationSessionId,
        reason: String,
    ) {
        if (_state.value.paused || manualPauseRequested.get()) return
        if (!beginGuardedAction(requireFreshEvidence = false)) return
        val accountId = activeRunAccountId
        launchGuardedAction(requireFreshEvidence = false) {
            if (activeSessionId == sessionId && !_state.value.paused && !manualPauseRequested.get()) {
                // The next run reuses this projection; only the run ends here.
                pendingTerminalOutcome = LabyrinthRunTerminalOutcome.FAILED_MAX_RETRY
                recordFollowUp(FailureAction.REQUEST_REROLL)
                val stopped = stop("$reason；正在切换到刷开局", releaseCapture = false)
                if (stopped && accountId != null) {
                    val started = runCatching { rerollRequester?.invoke(accountId) == true }.getOrDefault(false)
                    if (!started) {
                        _state.update {
                            it.copy(message = "$reason；自动重刷启动失败，请手动进入刷开局页面继续")
                        }
                    }
                } else if (stopped) {
                    _state.update {
                        it.copy(message = "$reason；缺少当前账号，未自动启动重刷")
                    }
                }
            }
        }
    }

    private fun finishFromScoreTargetRetire(
        sessionId: AutomationSessionId,
        reason: String,
    ) {
        if (_state.value.paused || manualPauseRequested.get()) return
        if (!beginGuardedAction(requireFreshEvidence = false)) return
        val accountId = activeRunAccountId
        // Capture batch ownership before stop() clears currentRunId and launches onRunTerminal.
        val batchOwned = currentRunId != null
        launchGuardedAction(requireFreshEvidence = false) {
            if (activeSessionId == sessionId && !_state.value.paused && !manualPauseRequested.get()) {
                pendingTerminalOutcome = LabyrinthRunTerminalOutcome.RETIRED_SCORE_TARGET
                pendingTerminalReason = reason
                val stopped = stop("$reason；正在撤退并重开下一局", releaseCapture = false)
                if (stopped && !batchOwned) {
                    if (accountId != null) {
                        val started = runCatching {
                            scoreRetireRerollRequester?.invoke(accountId, reason) == true
                        }.getOrDefault(false)
                        if (!started) {
                            _state.update {
                                it.copy(message = "$reason；自动撤退重刷启动失败，请手动进入刷开局页面继续")
                            }
                        }
                    } else {
                        _state.update {
                            it.copy(message = "$reason；缺少当前账号，未自动撤退重刷")
                        }
                    }
                }
            }
        }
    }

    private data class MidRunPlanningSnapshot(
        val confirmedCounts: ScoreCounts,
        val remainingRouteNodes: List<LabyrinthMapNode>,
        val planningState: PlanningState,
        val cacheKey: String,
        val blockPolicy: LabyrinthAccountBlockPolicy,
    )

    private fun currentScoreTargetGateConfig(targetScore: Long): ScoreTargetGateConfig = ScoreTargetGateConfig(
        shopPolicy = shopPolicy.planningPolicy,
        strictProbabilityScreening = strictProbabilityScreening && targetScore > 0L,
        ceilingQuantile = STRICT_CEILING_QUANTILE,
        fallbackCeilingRemainingSec = STRICT_CEILING_REMAINING_SEC,
    )

    private fun computeConfirmedScorePoints(difficulty: Int, confirmedCounts: ScoreCounts): Long? {
        val settings = com.landosol.toolbox.labyrinth.kernel.planning.ScoreSettings.currentOfficial()
        if (difficulty !in settings.scoreRates) return null
        return com.landosol.toolbox.labyrinth.kernel.planning.computeFinalScore(settings, difficulty, confirmedCounts)
    }

    private fun buildMidRunPlanningSnapshot(
        route: LabyrinthRouteJson,
        nodeState: NodeSessionState,
        targetScore: Long,
    ): MidRunPlanningSnapshot? = buildMidRunPlanningSnapshotInternal(route, nodeState, targetScore, forMapProjection = false)

    private fun buildMidRunPlanningSnapshotInternal(
        route: LabyrinthRouteJson,
        nodeState: NodeSessionState,
        targetScore: Long,
        forMapProjection: Boolean = false,
    ): MidRunPlanningSnapshot? {
        val acquiredIds = planningAcquiredIds()
        if (acquiredIds.size < 3 && nodeState.visitedNodes.size <= 1) return null
        val routeNodes = route.toLabyrinthRoute().nodes
        if (routeNodes.isEmpty()) return null
        val visitedSet = nodeState.visitedNodes.toSet()
        val remainingRouteNodes = routeNodes.filterNot { it.blockId in visitedSet }
        if (remainingRouteNodes.isEmpty()) return null

        val currentState = _state.value
        val relicIds = (currentState.observedRelics.map { it.relicId } + relicStackLedger.ownedRelicIds())
            .mapNotNull(String::toIntOrNull).toSet()
        val openingRelics = route.openingRelics
        val markStacks = relicChoicePolicy.markStacks(currentState.observedRelics, relicMarkStackCalibration)
        val alphaRupee = alphaRupeeLedger.currentBalance
        val reviveAvailable = hasRelic50002(relicIds) && !battleRelicReviveConsumed
        val boostNode21 = 21 in openingRelics?.enhanceNodeIds.orEmpty()
        val confirmedCounts = alphaRupeeLedger.confirmedCounts()
        val walletEvidence = alphaRupeeLedger.walletEvidence()
        val openShop = if (forMapProjection) null else currentOpenShop().takeUnless { lastObservedPageState == LabyrinthEntryPageState.NODE_SELECTION }
        val estimator = planningEstimator
        val pendingEventId = if (forMapProjection) null else currentState.lastResult
            ?.takeIf { it.observation.state == LabyrinthEntryPageState.EVENT_CHOICE }
            ?.eventChoiceSelection?.takeIf { it.trusted }?.event?.id?.let { eventId ->
                resolveNumericEventId(eventId, currentLedgerNode()?.area ?: activeNodeArea ?: nodeState.currentArea)
            }
        val remainingPolicy = route.remainingPolicy(visitedSet)
        val openingRandomRelicObserved = alphaRupeeLedger.openingRandomRelicObserved()
        val blockPolicy = activeAccountBlockPolicy
        val cacheKey = buildString {
            append(blockPolicy.cacheKey).append('|')
            append(shopPolicy.planningPolicy).append('|').append(strictProbabilityScreening).append('|')
            append(remainingPolicy).append('|').append(pendingEventId).append('|')
            append(route.enterId).append('|').append(targetScore).append('|')
            append(nodeState.currentArea).append('|')
            append(nodeState.currentNodeId).append('|').append(visitedSet.sorted()).append('|').append(openShop).append('|').append(pendingLedgerChoice).append('|')
            append(LabyrinthRunPlanningContext.assetFingerprint(acquiredIds, relicIds)).append('|').append(walletEvidence.revision).append('|').append(confirmedCounts).append('|')
            append(markStacks.entries.sortedBy { it.key.ordinal }.joinToString(",") { "${it.key.ordinal}:${it.value}" }).append('|')
            append(alphaRupee).append('|').append(reviveAvailable).append('|')
            append(openingRelics?.enhanceNodeIds?.sorted()).append('|').append(openingRandomRelicObserved).append('|')
            append(estimator != null).append('|').append(planningEstimatorRevision)
        }
        val planningState = PlanningState(
            difficulty = route.difficulty,
            currentArea = nodeState.currentArea,
            ownedCharacterIds = acquiredIds,
            blockedCharacterIds = blockPolicy.blockedCharacterIds,
            relicIds = relicIds,
            markStacks = markStacks,
            remainingShops = remainingRouteNodes.count { it.blockType == LabyrinthNodeTypes.SHOP },
            enhanceNode21 = boostNode21,
            enhanceNodeIds = openingRelics?.enhanceNodeIds,
            guildId = route.guildId,
            walletEvidence = walletEvidence,
            reviveUsed = if (battleRelicReviveConsumed) 1 else 0,
            cursorBlockId = nodeState.currentNodeId,
            pendingEventId = pendingEventId,
            remainingPolicy = remainingPolicy,
            confirmedAreaIds = confirmedCounts.areaIds(com.landosol.toolbox.labyrinth.kernel.planning.ScoreSettings.currentOfficial()),
            openShop = openShop,
            reviveAvailable = reviveAvailable,
            alphaRupee = alphaRupee,
            targetScore = targetScore,
            openingRandomRelicObserved = openingRandomRelicObserved,
        )
        return MidRunPlanningSnapshot(confirmedCounts, remainingRouteNodes, planningState, cacheKey, blockPolicy)
    }

    private fun maybeDynamicReplanAtFork(
        sessionId: AutomationSessionId,
        session: LabyrinthNodeSession,
        nodeState: NodeSessionState,
    ) {
        if (!forkReviewDirty.get()) return
        val route = validatedRoute ?: return
        if (route.evaluationMode != LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP || route.allNodes.isEmpty()) return
        if (nodeState.isComplete || postBossStage != LabyrinthPostBossStage.NONE || pendingNodeTransition != null) return
        if (!session.hasForwardForkAtCurrentNode()) return
        val currentNodeId = nodeState.currentNodeId ?: return
        val snapshot = buildMidRunPlanningSnapshot(route, nodeState, activeRunTargetScore) ?: return

        val forkKey = "$currentNodeId|${route.enterId}|${snapshot.planningState.remainingPolicy}|${nodeState.visitedNodes.size}|${route.nodes.size}"
        if (forkKey == lastPseudoForkKey || snapshot.cacheKey == lastBudgetExhaustedForkKey) return
        val routeNodes = route.toLabyrinthRoute().nodes
        val currentIndex = routeNodes.indexOfFirst { it.blockId == currentNodeId }
        val incumbentRemaining = currentIndex.takeIf { it >= 0 }?.let { routeNodes.drop(it + 1) }
        val started = System.nanoTime()
        val canApplyGate = canEvaluateMidRunScoreTarget(snapshot)
        var legalForkEntered = false
        var forkEvaluated: ScoreTargetEvaluation? = null
        val replan = com.landosol.toolbox.labyrinth.kernel.planning.replanMidRunRouteFromCurrentNode(
            allMapNodes = route.toFullMap(),
            incumbentRemainingRoute = incumbentRemaining,
            currentNodeId = currentNodeId,
            confirmedCounts = snapshot.confirmedCounts,
            difficulty = route.difficulty,
            targetScore = activeRunTargetScore,
            planningState = snapshot.planningState,
            config = currentScoreTargetGateConfig(activeRunTargetScore),
            passEstimator = planningEstimator,
            area3BossIds = route.area3BossIds.toSet(),
            area5BossIds = route.area5BossIds.toSet(),
            remainingRequiredEx = route.remainingRequiredEx(snapshot.confirmedCounts.exWins),
            onLegalForkEntered = {
                legalForkEntered = true
                lastPseudoForkKey = null
            },
            onScoreTargetEvaluated = { evaluation ->
                if (canApplyGate && evaluation.hardUpperBound != Long.MAX_VALUE) forkEvaluated = evaluation
            },
        )
        if (!legalForkEntered) {
            lastPseudoForkKey = forkKey
            return
        }
        val switched = replan?.shouldSwitch == true && session.replaceRemainingRoute(replan.bestRemainingRoute)
        if (replan != null) {
            lastBudgetExhaustedForkKey = null
            forkReviewDirty.set(false)
            forkEvaluated?.takeIf { switched || it.shouldRetire || !strictProbabilityScreening }?.let {
                rememberScoreTargetEvaluation(snapshot.cacheKey, it, started, "fork")
            }
        } else {
            lastBudgetExhaustedForkKey = snapshot.cacheKey
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        nodeLog(
            "route-dynamic-replan current=#$currentNodeId next=#${session.currentRouteTarget()?.blockId} " +
                "gold=${snapshot.planningState.alphaRupee} elapsedMs=$elapsedMs switched=$switched " +
                "model=${replan?.usedModel} ${replan?.reason ?: "未完成分叉比较"}",
        )
        if (switched) persistReplannedRoute(route, session, currentNodeId)
    }

    private fun persistReplannedRoute(route: LabyrinthRouteJson, session: LabyrinthNodeSession, currentNodeId: Long) {
        val updatedNodes = session.plannedRoute
        val updatedNodeJsons = updatedNodes.map(LabyrinthMapNode::toLabyrinthNodeJson)
        validatedRoute = route.copy(nodes = updatedNodeJsons, currentBlockId = currentNodeId)
        routeNodeCount = updatedNodes.size
        nodeTapAttempts = 0
        lastUnconfirmedTapGroupTarget = null
        resetPendingNodeClickStability()
        resetStrongRouteTargetBinding()
        nodeConflictRecovery.reset()
        if (!_state.value.dryRun) {
            val accountId = activeRunAccountId
            val saver = routeReplanSaver
            if (accountId != null && saver != null) {
                actionScope.launch {
                    try {
                        val saved = persistenceMutex.withLock { saver(accountId, route.enterId, updatedNodeJsons, currentNodeId) }
                        if (!saved) nodeLog("route-replan-persist-rejected enterId=${route.enterId} current=$currentNodeId", warning = true)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        nodeLog("route-replan-persist-failed enterId=${route.enterId} current=$currentNodeId error=${error.message}", warning = true)
                    }
                }
            }
        }
    }

    private fun canEvaluateMidRunScoreTarget(snapshot: MidRunPlanningSnapshot) = openingRelicBaselineKnown &&
        labyrinthOpeningUnitsConfirmed(snapshot.planningState.guildId, snapshot.planningState.ownedCharacterIds.size,
            snapshot.confirmedCounts.units)

    private fun rememberScoreTargetEvaluation(
        cacheKey: String,
        evaluation: ScoreTargetEvaluation,
        started: Long,
        source: String,
        isFull: Boolean = evaluation.expectedScore.isFinite(),
    ) {
        synchronized(scoreBackgroundLock) {
            if (isFull) lastFullEvaluation = cacheKey to evaluation
            if (lastCeilingEvaluation?.first != cacheKey || (!isFull && evaluation.hardUpperBound != Long.MAX_VALUE)) {
                lastCeilingEvaluation = cacheKey to evaluation
            }
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        nodeLog(
            "score-target target=${evaluation.targetScore} confirmed=${evaluation.confirmedPts} " +
                "expected=${evaluation.expectedScore.takeIf(Double::isFinite)?.toLong()} upper=${evaluation.hardUpperBound} " +
                "prob=${evaluation.probReachTarget?.let { "%.3f".format(it) }} retire=${evaluation.shouldRetire} " +
                "model=${evaluation.usedModel} elapsedMs=$elapsedMs source=$source reason=${evaluation.gate.reason}",
        )
    }

    private fun toScoreTargetStatus(targetScore: Long, evaluation: ScoreTargetEvaluation): LabyrinthScoreTargetStatus =
        LabyrinthScoreTargetStatus(
            targetScore = targetScore,
            confirmedPts = evaluation.confirmedPts,
            expectedScore = evaluation.expectedScore.takeIf(Double::isFinite)?.toLong(),
            hardUpperBound = evaluation.hardUpperBound,
            probReachTarget = evaluation.probReachTarget.takeIf { targetScore > 0L },
            willRetire = targetScore > 0L && evaluation.shouldRetire,
            usedModel = evaluation.usedModel,
            reason = evaluation.gate.reason,
            expectedTimeSec = evaluation.expectedTimeSec,
        )

    private fun publishLiveScoreTargetStatus(nextStatus: LabyrinthScoreTargetStatus) {
        _state.update { current ->
            if (current.runSummary != null || current.scoreTargetStatus?.settledScore != null) return@update current
            if (current.scoreTargetStatus == nextStatus) current else current.copy(scoreTargetStatus = nextStatus)
        }
    }

    private fun runScoreTargetEvaluation(
        route: LabyrinthRouteJson,
        currentNodeId: Long?,
        snapshot: MidRunPlanningSnapshot,
        gateConfig: ScoreTargetGateConfig,
        estimator: com.landosol.toolbox.labyrinth.kernel.planning.BattlePassEstimator?,
        ceilingOnly: Boolean,
        checkCancelled: (() -> Unit)? = null,
    ): ScoreTargetEvaluation {
        val targetScore = snapshot.planningState.targetScore
        val dagEval = if (route.evaluationMode == LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP &&
            route.allNodes.isNotEmpty() && currentNodeId != null
        ) {
            com.landosol.toolbox.labyrinth.kernel.planning.evaluateMidRunScoreTargetOnDag(
                allMapNodes = route.toFullMap(),
                currentNodeId = currentNodeId,
                confirmedCounts = snapshot.confirmedCounts,
                difficulty = route.difficulty,
                targetScore = targetScore,
                planningState = snapshot.planningState,
                config = gateConfig,
                passEstimator = estimator,
                area3BossIds = route.area3BossIds.toSet(),
                area5BossIds = route.area5BossIds.toSet(),
                ceilingOnly = ceilingOnly,
                checkCancelled = checkCancelled,
            )
        } else null
        return dagEval ?: evaluateMidRunScoreTarget(
            remainingRouteNodes = snapshot.remainingRouteNodes,
            confirmedCounts = snapshot.confirmedCounts,
            difficulty = route.difficulty,
            targetScore = targetScore,
            planningState = snapshot.planningState,
            config = gateConfig,
            passEstimator = estimator,
            ceilingOnly = ceilingOnly,
            checkCancelled = checkCancelled,
        )
    }

    private fun strictScoreTargetCeiling(
        route: LabyrinthRouteJson,
        currentNodeId: Long?,
        snapshot: MidRunPlanningSnapshot,
        gateConfig: ScoreTargetGateConfig,
        source: String,
        checkCancelled: (() -> Unit)? = null,
    ): ScoreTargetEvaluation = synchronized(scoreCeilingLock) {
        checkCancelled?.invoke()
        val cacheKey = snapshot.cacheKey
        lastCeilingEvaluation?.takeIf { it.first == cacheKey }?.let { return it.second }
        val started = System.nanoTime()
        val computed = runScoreTargetEvaluation(
            route, currentNodeId, snapshot, gateConfig, estimator = null, ceilingOnly = true, checkCancelled = checkCancelled,
        )
        synchronized(scoreBackgroundLock) {
            checkCancelled?.invoke()
            lastCeilingEvaluation?.takeIf { it.first == cacheKey }?.second ?: computed.also {
                rememberScoreTargetEvaluation(cacheKey, it, started, source, isFull = false)
            }
        }
    }

    private fun scheduleBackgroundScoreEvaluationIfReady(
        sessionId: AutomationSessionId? = activeSessionId,
        route: LabyrinthRouteJson? = validatedRoute,
        nodeState: NodeSessionState? = nodeSession?.getState(),
        forMapProjection: Boolean = false,
    ) {
        val activeId = sessionId ?: return
        if (activeSessionId != activeId) return
        val activeRoute = route ?: return
        val activeNodeState = nodeState ?: return
        val targetScore = activeRunTargetScore.coerceAtLeast(0L)
        if (targetScore <= 0L) return
        if (activeNodeState.isComplete || postBossStage != LabyrinthPostBossStage.NONE || !openingRelicBaselineKnown) return
        val snapshot = buildMidRunPlanningSnapshotInternal(activeRoute, activeNodeState, targetScore, forMapProjection = forMapProjection) ?: return
        if (!canEvaluateMidRunScoreTarget(snapshot)) return
        val confirmedPts = computeConfirmedScorePoints(activeRoute.difficulty, snapshot.confirmedCounts)
        if (confirmedPts != null && confirmedPts >= targetScore) {
            cancelBackgroundScoreEvaluation()
            return
        }
        scheduleBackgroundScoreEvaluation(
            sessionId = activeId,
            route = activeRoute,
            nodeState = activeNodeState,
            snapshot = snapshot,
        )
    }

    private fun scheduleBackgroundScoreEvaluation(
        sessionId: AutomationSessionId,
        route: LabyrinthRouteJson,
        nodeState: NodeSessionState,
        snapshot: MidRunPlanningSnapshot,
    ) = synchronized(scoreBackgroundLock) {
        val targetScore = snapshot.planningState.targetScore.coerceAtLeast(0L)
        val policy = snapshot.blockPolicy
        if (targetScore <= 0L || !policyIsCurrent(sessionId, policy)) return
        val cacheKey = snapshot.cacheKey
        if (activeBackgroundScoreKey == cacheKey && scoreBackgroundFuture?.isDone == false) return
        cancelBackgroundScoreEvaluation()
        if (lastFullEvaluation?.first == cacheKey ||
            lastCeilingEvaluation?.takeIf { it.first == cacheKey }?.second?.hardUpperBound?.let { it < targetScore } == true
        ) return
        val epoch = lifecycleEpoch.get()
        val gateConfig = currentScoreTargetGateConfig(targetScore)
        val estimator = planningEstimator
        val currentNodeId = nodeState.currentNodeId
        val cancelled = AtomicBoolean(false)

        fun checkBgCancelled() {
            if (cancelled.get() || !policyIsCurrent(sessionId, policy) || lifecycleEpoch.get() != epoch) {
                throw kotlinx.coroutines.CancellationException("后台刷分计算已取消")
            }
        }

        val future = FutureTask<Unit> {
            try {
                val ceiling = strictScoreTargetCeiling(route, currentNodeId, snapshot, gateConfig, "bg-ceiling", ::checkBgCancelled)
                synchronized(scoreBackgroundLock) {
                    checkBgCancelled()
                    if (lastFullEvaluation?.first == cacheKey) return@FutureTask
                    publishLiveScoreTargetStatus(toScoreTargetStatus(targetScore, ceiling))
                }
                if (ceiling.hardUpperBound < targetScore) return@FutureTask

                val fullStarted = System.nanoTime()
                fun checkFullDeadline() {
                    checkBgCancelled()
                    if (System.nanoTime() - fullStarted >= TimeUnit.MILLISECONDS.toNanos(BACKGROUND_EXPECTED_SCORE_TIMEOUT_MILLIS)) {
                        throw TimeoutException("后台刷分评估超时")
                    }
                }
                val fullEval = try {
                    val evaluated = runScoreTargetEvaluation(
                        route, currentNodeId, snapshot, gateConfig, estimator, ceilingOnly = false,
                        checkCancelled = ::checkFullDeadline,
                    )
                    checkFullDeadline()
                    if (evaluated.hardUpperBound == Long.MAX_VALUE) {
                        evaluated.copy(hardUpperBound = ceiling.hardUpperBound)
                    } else evaluated
                } catch (_: TimeoutException) {
                    ceiling.copy(gate = ceiling.gate.copy(reason = "后台刷分评估超时，保留当前局"))
                }
                synchronized(scoreBackgroundLock) {
                    checkBgCancelled()
                    if (lastFullEvaluation?.first == cacheKey) return@FutureTask
                    rememberScoreTargetEvaluation(cacheKey, fullEval, fullStarted, "bg-full", isFull = true)
                    publishLiveScoreTargetStatus(toScoreTargetStatus(targetScore, fullEval))
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                // A superseded task must leave the replacement task's cache and status untouched.
            } catch (t: Throwable) {
                if (t is Error) throw t
                nodeLog("score-target-bg-error error=${t.javaClass.simpleName}:${t.message}", warning = true)
            }
        }
        activeBackgroundScoreKey = cacheKey
        activeBackgroundCancelled = cancelled
        scoreBackgroundFuture = future
        scoreBackgroundExecutor.execute(future)
    }

    private fun observeMapHud(
        result: LabyrinthEntryFrameResult,
        nodeState: NodeSessionState,
        timestampMillis: Long,
    ) {
        val hud = result.mapHudObservation ?: return
        val blockId = nodeState.currentNodeId ?: currentLedgerNode()?.blockId
        var stateChanged = false
        // A prior map observation is not evidence of the final inventory.
        if (nodeState.isComplete && !_state.value.dryRun && alphaRupeeLedger.entries.any {
                it.kind == LedgerKind.BATTLE_WIN && it.blockId == blockId && it.battleKind == LabyrinthCombatKind.BOSS &&
                    it.area == nodeState.currentArea && it.timestampMillis < timestampMillis
            }) {
            if (hud.unitCountConfirmed) finalHudUnits = hud.unitCount?.takeIf { it in 1..99 }
            if (hud.relicCountConfirmed) finalHudRelics = hud.relicCount?.takeIf { it in 0..99 }
        }
        if (hud.unitCountConfirmed || hud.relicCountConfirmed) {
            val beforeCounts = alphaRupeeLedger.confirmedCounts()
            alphaRupeeLedger.onMapHudCountsObserved(
                unitCount = hud.unitCount.takeIf { hud.unitCountConfirmed },
                relicCount = hud.relicCount.takeIf { hud.relicCountConfirmed },
                timestampMillis = timestampMillis,
                blockId = blockId,
            )
            val afterCounts = alphaRupeeLedger.confirmedCounts()
            if (afterCounts != beforeCounts) {
                stateChanged = true
                nodeLog(
                    "map-hud-calibrated block=#$blockId " +
                        "units=${beforeCounts.units}->${afterCounts.units} " +
                        "relics=${beforeCounts.relics}->${afterCounts.relics}",
                )
            }
        }
        if (hud.coinBalanceConfirmed && hud.coinBalance != null) {
            val beforeBalance = alphaRupeeLedger.currentBalance
            val beforeRevision = alphaRupeeLedger.walletEvidence().revision
            val currentRelicIds = (_state.value.observedRelics.map { it.relicId } + relicStackLedger.ownedRelicIds())
                .mapNotNull(String::toIntOrNull)
            val inferredRemainingSec = alphaRupeeLedger.onMapCoinsObserved(
                coins = hud.coinBalance,
                timestampMillis = timestampMillis,
                blockId = blockId,
                enhanceNodeIds = validatedRoute?.openingRelics?.enhanceNodeIds,
                relicIds = currentRelicIds,
            )
            if (inferredRemainingSec != null) {
                empiricalBattleRemainingCalibrator.record(inferredRemainingSec)
                nodeLog(
                    "map-hud-battle-rem-calibrated block=#$blockId inferredSec=${"%.1f".format(inferredRemainingSec)} " +
                        "calibratedP90=${"%.1f".format(empiricalBattleRemainingCalibrator.calibratedSeconds(0.90))} " +
                        "samples=${empiricalBattleRemainingCalibrator.sampleCount()}",
                )
            }
            val afterRevision = alphaRupeeLedger.walletEvidence().revision
            if (afterRevision != beforeRevision) {
                stateChanged = true
                syncAlphaRupeeState()
                nodeLog("map-hud-coins-anchored block=#$blockId coins=$beforeBalance->${hud.coinBalance}")
            }
        }
        if (stateChanged) {
            invalidateScoreTargetCache()
        }
    }

    private fun evaluateMidRunScoreTargetIfNeeded(
        sessionId: AutomationSessionId,
        nodeState: NodeSessionState,
    ): Boolean {
        val route = validatedRoute ?: return false
        val targetScore = activeRunTargetScore.coerceAtLeast(0L)
        if (nodeState.isComplete ||
            postBossStage != LabyrinthPostBossStage.NONE ||
            pendingNodeTransition != null
        ) {
            return false
        }
        if (!openingRelicBaselineKnown) return false
        val snapshot = buildMidRunPlanningSnapshot(route, nodeState, targetScore) ?: return false
        if (!canEvaluateMidRunScoreTarget(snapshot)) return false
        val confirmedPts = computeConfirmedScorePoints(route.difficulty, snapshot.confirmedCounts)
        if (targetScore <= 0L) {
            cancelBackgroundScoreEvaluation()
            if (confirmedPts != null) {
                publishLiveScoreTargetStatus(
                    nextStatus = LabyrinthScoreTargetStatus(
                        targetScore = 0L,
                        confirmedPts = confirmedPts,
                        expectedScore = null,
                        hardUpperBound = 0L,
                        probReachTarget = null,
                        willRetire = false,
                        usedModel = false,
                        reason = "刷分目标未开启",
                        expectedTimeSec = 0.0,
                    ),
                )
            }
            return false
        }
        if (confirmedPts != null && confirmedPts >= targetScore) {
            cancelBackgroundScoreEvaluation()
            publishLiveScoreTargetStatus(
                nextStatus = LabyrinthScoreTargetStatus(
                    targetScore = targetScore,
                    confirmedPts = confirmedPts,
                    expectedScore = null,
                    hardUpperBound = 0L,
                    probReachTarget = 1.0,
                    willRetire = false,
                    usedModel = false,
                    reason = "已确认分数 $confirmedPts 已达到目标 $targetScore",
                    expectedTimeSec = 0.0,
                ),
            )
            return false
        }

        val currentState = _state.value
        val cacheKey = snapshot.cacheKey
        val evaluation = lastFullEvaluation?.takeIf { it.first == cacheKey }?.second ?: strictScoreTargetCeiling(
            route, nodeState.currentNodeId, snapshot, currentScoreTargetGateConfig(targetScore), "gate-ceiling",
        )
        val retire = synchronized(scoreBackgroundLock) {
            val full = lastFullEvaluation?.takeIf { it.first == cacheKey }?.second
            val latest = full ?: evaluation
            publishLiveScoreTargetStatus(toScoreTargetStatus(targetScore, latest))
            latest.takeIf { (full != null || it.hardUpperBound < targetScore) && it.retireLive(currentState.dryRun) }
        }
        if (retire != null) {
            nodeLog("score-target-retire-trigger target=$targetScore reason=${retire.gate.reason}", warning = true)
            finishFromScoreTargetRetire(sessionId, retire.gate.reason)
            return true
        }
        scheduleBackgroundScoreEvaluation(
            sessionId = sessionId,
            route = route,
            nodeState = nodeState,
            snapshot = snapshot,
        )
        return false
    }

    private fun nodeExecutionConfigured(): Boolean =
        routeLoader != null && nodeTemplateLoader != null

    private fun shouldHandOffToRouteExecution(state: LabyrinthEntryPageState): Boolean = state in setOf(
        LabyrinthEntryPageState.NODE_SELECTION,
        LabyrinthEntryPageState.LINK_CHOICE,
        LabyrinthEntryPageState.RELIC_CHOICE,
        LabyrinthEntryPageState.EVENT_CHOICE,
        LabyrinthEntryPageState.EVENT_ANIMATION,
        LabyrinthEntryPageState.ITEM_REWARD,
        LabyrinthEntryPageState.SHOP,
        LabyrinthEntryPageState.SHOP_PURCHASE_CONFIRMATION,
        LabyrinthEntryPageState.SHOP_PURCHASE_COMPLETE,
        LabyrinthEntryPageState.SHOP_EXIT_CONFIRMATION,
        LabyrinthEntryPageState.BATTLE_CHALLENGE,
        LabyrinthEntryPageState.BATTLE_TEAM_SELECTION,
        LabyrinthEntryPageState.BATTLE_IN_PROGRESS,
        LabyrinthEntryPageState.BATTLE_FAILED,
        LabyrinthEntryPageState.BATTLE_RESULT,
        LabyrinthEntryPageState.RUN_CLEAR_RESULT,
        LabyrinthEntryPageState.RUN_CLEAR_CONGRATULATIONS,
        LabyrinthEntryPageState.RUN_CLEAR_CHARACTER_SUMMARY,
        LabyrinthEntryPageState.RUN_CLEAR_REWARD_ANIMATION,
        LabyrinthEntryPageState.RUN_CLEAR_CHEST_ANIMATION,
        LabyrinthEntryPageState.RUN_CLEAR_CHEST_RESULT,
    )

    private val currentShopArea get() = activeNodeArea ?: _state.value.routeProgress?.currentArea

    private fun currentRelicChoice(result: LabyrinthEntryFrameResult): LabyrinthRelicChoiceDecision? =
        relicChoicePolicy.choose(
            acquired = _state.value.observedRelics,
            candidates = result.relicChoiceSelection?.choices.orEmpty(),
            lockedFocus = relicFocusMark,
            calibratedStacks = relicMarkStackCalibration,
            currentArea = currentShopArea,
            planningContext = buildRunPlanningContext(),
            acquiredCharacterIds = planningAcquiredIds(),
        )

    private fun publishRelicPlanningDecision(decision: LabyrinthRelicChoiceDecision) =
        publishPathBDecision(decision.planningSource, "遗物选择",
            decision.choice.displayName ?: decision.choice.relicId.orEmpty(), decision.reason)

    private fun currentShopDecision(result: LabyrinthEntryFrameResult) =
        shopDomain.currentShopDecision(result, shopPolicy, currentShopArea, _state.value.observedRelics,
            relicMarkStackCalibration, notifyObserver = false)

    private fun shopCapturedAt(timestampMillis: Long) =
        if (balancedMode) balancedDetailCapturedAt ?: Long.MIN_VALUE else timestampMillis

    private fun planShopTap(result: LabyrinthEntryFrameResult, width: Int, height: Int, timestampMillis: Long) =
        shopDomain.planShopPage(result, result.observation.state, shopPolicy, currentShopArea,
            _state.value.observedRelics, relicMarkStackCalibration, relicIdentityGate,
            ::prepareRelicAcquisition, ::cancelShopRelicAcquisition, width, height, timestampMillis,
            cause = eventDomain.currentFrame, purchaseAlreadyObserved = true,
            nowMillis = clock(), capturedAt = shopCapturedAt(timestampMillis),
            onWholeShelfObserved = { shop, stock ->
                if (!shopDomain.refreshOwnsWallet() && stock.isNotEmpty()) {
                    observeLedgerShelf(shop, currentLedgerNode()?.blockId, timestampMillis, stock)
                }
            })

    @Synchronized
    private fun invalidateShopEvidence(
        settleMillis: Long = LabyrinthShopScanController.SETTLE_MILLIS, preserveShopPlanning: Boolean = false,
    ) {
        shopEvidenceVersion++
        shopRequiredCapturedAfter = clock() + settleMillis
        clearQueuedFrame()
        shopDomain.revoke("shop_evidence_invalidated")
        if (balancedMode) {
            balancedRequiredCapturedAfter = maxOf(balancedRequiredCapturedAfter, shopRequiredCapturedAfter)
            balancedSceneEpoch++
            balancedPipeline?.clearPending()
            invalidateBalancedPlanning(preserveShopPlanning)
        }
    }

    private fun shopSwipeAction(width: Int, height: Int, up: Boolean, ratio: Float = 1f): AutomationAction.Swipe? {
        if (width <= 0 || height <= 0) return null
        val x = width * SHOP_SWIPE_X_RATIO
        val top = height * SHOP_SWIPE_TOP_Y_RATIO
        val bottom = height * SHOP_SWIPE_BOTTOM_Y_RATIO
        val from = if (up) bottom else top
        val to = if (up) top else bottom
        val end = from + (to - from) * ratio.coerceIn(0.15f, 1f)
        return AutomationAction.Swipe(ScreenPoint(x, from), ScreenPoint(x, end), SHOP_SCROLL_DURATION_MILLIS)
    }

    private fun consumeShopScanStep(
        step: LabyrinthShopScanController.Step,
        shop: LabyrinthShopObservation,
        sessionId: AutomationSessionId,
        width: Int,
        height: Int,
    ) {
        // The domain has revoked the previous tap permit before returning a scan step.
        val up = when (step) {
            is LabyrinthShopScanController.Step.Swipe -> step.up
            is LabyrinthShopScanController.Step.Reposition -> step.up
            is LabyrinthShopScanController.Step.Reacquire -> {
                invalidateShopEvidence(settleMillis = 0L)
                return
            }
            else -> return
        }
        val alignment = step is LabyrinthShopScanController.Step.Reposition
        val ratio = (step as? LabyrinthShopScanController.Step.Reposition)?.ratio ?: 1f
        val swipe = shopSwipeAction(width, height, up, ratio = ratio) ?: return
        if (!beginGuardedAction()) return
        val permit = shopScan.submitSwipe(up, shop, clock(), alignment)
        launchKernelInput(permit, onSuppressed = { shopScan.swipeNotExecuted(permit) }) {
            try {
                val outcome = actionExecutor?.let { executeBalancedAction(it, sessionId, swipe) }
                    ?: AutomationActionResult.Rejected(swipe, "动作执行器不可用")
                if (activeSessionId != sessionId) return@launchKernelInput
                when (outcome) {
                    is AutomationActionResult.Executed -> {
                        val landed = clock()
                        if (!shopScan.swipeExecuted(permit, landed)) return@launchKernelInput
                        invalidateShopEvidence(settleMillis = shopScan.effectiveSettleMillis, preserveShopPlanning = true)
                        lastPostEntryActionAt = landed
                        lastPostEntryActionLandedAt = landed
                        resetPostEntryStall()
                        val label = when {
                            alignment -> "商店微调：对齐完整可见商品"
                            up -> "商店翻页：上滑查看下方商品"
                            else -> "商店翻页：下滑回顶部复扫"
                        }
                        val current = _state.value
                        _state.value = current.copy(actionCount = current.actionCount + 1,
                            lastActionLabel = label, message = label + "，等待新商品画面稳定")
                        overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                    }
                    is AutomationActionResult.Rejected -> {
                        if (outcome.reason == GAME_NOT_FOREGROUND_REASON) {
                            shopScan.swipeNotExecuted(permit, reason = null)
                            publishWaitingForGameForeground(sessionId)
                        } else {
                            shopScan.swipeNotExecuted(permit, outcome.reason)
                        }
                    }
                    else -> shopScan.swipeNotExecuted(permit)
                }
            } catch (failure: Exception) {
                shopScan.swipeNotExecuted(permit, failure.message)
                throw failure
            }
        }
    }

    private fun resetBattleWait() {
        battleWait.reset()
        battleWaitActive = false
    }

    /** Battle waiting gates all route taps before UNKNOWN can reach any animation fallback. */
    private fun handleBattleWaitFrame(
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
        timestampMillis: Long,
    ): Boolean {
        if (result.relicDetailObservation != null || result.nodeMoveConfirmation != null) {
            resetBattleWait()
            return false
        }
        val persistedBossNode = if (combatContext == null) labyrinthPersistedBossNode(validatedRoute) else null
        val restartSafeBossContext = combatContext ?: persistedBossNode?.let {
            LabyrinthCombatContext(LabyrinthCombatKind.BOSS)
        }
        val bossSettlementNextRect = labyrinthBossSettlementNextButtonRect(
            pageState = result.observation.state,
            combatContext = restartSafeBossContext,
            nextButtonMatch = result.anchorMatches[EntryAnchorId.BATTLE_RESULT_NEXT_BUTTON],
            bossSummaryNextButtonMatch = result.anchorMatches[EntryAnchorId.BATTLE_RESULT_BOSS_SUMMARY_NEXT_BUTTON],
        )
        if (bossSettlementNextRect != null) {
            if (pendingBattleTeamAction?.kind == LabyrinthBattleTeamExecutionKind.START_BATTLE) {
                acknowledgeBattleTeamActionProgress(result, bossSettlementConfirmed = true)
            }
            recordBattleVictory(timestampMillis, LabyrinthCombatKind.BOSS, bossClear = true)
            if (combatContext?.kind != LabyrinthCombatKind.BOSS) {
                activeNodeType = LabyrinthNodeTypes.BOSS
                activeNodeArea = activeNodeArea ?: persistedBossNode?.area
                combatContext = restartSafeBossContext
                _state.value = _state.value.copy(combatContext = combatContext)
            }
            // The current client renders area-3/area-5 Boss victory summaries as UNKNOWN pages.
            // Do not let the generic battle waiter swallow a real post-battle "下一步" screen
            // for up to five minutes. The post-entry handler below will use this exact rect.
            resetBattleWait()
            postEntryUnknownSince = Long.MIN_VALUE
            if (activeSessionId == sessionId) {
                _state.value = _state.value.copy(
                    message = "已确认进入Boss战后结算，结束战斗等待并准备点击下一步",
                )
            }
            return false
        }
        val battleResultNextReady = result.observation.state == LabyrinthEntryPageState.BATTLE_RESULT &&
            (result.anchorMatches[EntryAnchorId.BATTLE_RESULT_NEXT_BUTTON]?.score ?: 0.0) >=
            POST_ENTRY_ANCHOR_MIN_SCORE
        if (battleResultNextReady) {
            recordBattleVictory(timestampMillis, combatContext?.kind)
        }
        // 先处理编组动作待办。开战仍未确认时，回返的编组帧由待办接管，保留战斗等待的计时。
        if (handleUnconfirmedBattleTeamActionFrame(sessionId, result, timestampMillis)) return true
        val plannedTeams = plannedBattleTeamsForWait(restartSafeBossContext)
        val (wait, event) = battleDomain.observeBattleWait(
            result, timestampMillis, battleResultNextReady, plannedTeams, eventDomain.currentFrame,
        )
        battleWaitActive = wait != LabyrinthBattleWaitDecision.NONE
        if (event != null) kernelRouteCause = event
        when (wait) {
            LabyrinthBattleWaitDecision.NONE -> {
                acknowledgeBattleTeamActionProgress(result)
                return false
            }
            LabyrinthBattleWaitDecision.TIMED_OUT -> {
                completeLedgerAttempt(2, timestampMillis)
                val limitMinutes = battleWait.effectiveLimitMinutes()
                finishFromPlanner(sessionId, "等待战斗结算超过${limitMinutes}分钟，已停止并保留诊断状态")
                return true
            }
            LabyrinthBattleWaitDecision.WAIT -> {
                acknowledgeBattleTeamActionProgress(result)
                clearCharacterAcquisitionContext()
                waitingForManualRoleSelection = false
                postEntryUnknownSince = Long.MIN_VALUE
                resetPostEntryStall()
                // Do not inherit reward animation evidence when battle ends on an unknown frame.
                lastPostEntryState = LabyrinthEntryPageState.BATTLE_IN_PROGRESS
                postEntryStableFrames = 0
                postEntryAttempts = 0
                if (activeSessionId == sessionId) {
                    val maxMinutes = battleWait.currentMaxMinutes()
                    _state.value = _state.value.copy(
                        message = "等待战斗结算（最长${maxMinutes}分钟）；暂停动画补点",
                    )
                    overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                }
                return true
            }
        }
    }

    private fun plannedBattleTeamsForWait(context: LabyrinthCombatContext? = combatContext): Int {
        if (context?.kind != LabyrinthCombatKind.BOSS || bossTeamMode != LabyrinthBossTeamMode.MULTI_TEAM) {
            return 1
        }
        val committed = synchronized(currentBattleTeamSignatures) { currentBattleTeamSignatures.size }
        return (bossMultiTeamTargetCount ?: committed.takeIf { it > 0 } ?: 3).coerceIn(1, 3)
    }

    /**
     * 确认编组动作推进后清除待办与连续失败计数。开战需要可信的非编组页证据，
     * 包括有独立锚点确认的 Boss 结算。Boss 切队收据由自己的页签确认流程处理。
     */
    private fun acknowledgeBattleTeamActionProgress(result: LabyrinthEntryFrameResult) =
        acknowledgeBattleTeamActionProgress(result, bossSettlementConfirmed = false)

    private fun acknowledgeBattleTeamActionProgress(
        result: LabyrinthEntryFrameResult,
        bossSettlementConfirmed: Boolean,
    ) {
        val pending = pendingBattleTeamAction
        if (pending?.switchReceipt != null || (pending == null && bossSwitchRecoveryPending)) return
        val pageState = result.observation.state
        if (pending?.kind == LabyrinthBattleTeamExecutionKind.START_BATTLE) {
            if (pageState == LabyrinthEntryPageState.BATTLE_TEAM_SELECTION ||
                (pageState == LabyrinthEntryPageState.UNKNOWN && !bossSettlementConfirmed)
            ) return
        } else if (pageState == LabyrinthEntryPageState.BATTLE_TEAM_SELECTION &&
            (pending == null || battleTeamEditorSignature(result) == pending.signature)
        ) {
            return
        }
        pendingBattleTeamAction = null
        battleTeamActionUnconfirmedAttempts = 0
    }

    /**
     * 「编组页动作派发之后画面原地不动」的统一兜底：START_BATTLE 与 NEXT_BOSS_TEAM 共用。
     *
     * UNKNOWN 帧交给战斗等待，开战待办继续计时。超过 [BATTLE_TEAM_ACTION_ACK_TIMEOUT_MILLIS]
     * 时仍在编组页，就回滚本次提交并重建计划。超过 [MAX_BATTLE_TEAM_ACTION_UNCONFIRMED] 次后停机。
     */
    private fun handleUnconfirmedBattleTeamActionFrame(
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
        timestampMillis: Long,
    ): Boolean {
        battleTeamActionStopReason?.let { reason ->
            // 停机申请还没落定：每帧再要一次（申请本身可能被单动作锁瞬时挡下）。
            finishFromPlanner(sessionId, reason)
            return true
        }
        val pending = pendingBattleTeamAction ?: return false
        val receipt = pending.switchReceipt
        if (receipt != null) {
            if (actionInFlight.get()) {
                _state.value = _state.value.copy(message = "Boss切队输入仍在执行，等待反馈")
                return true
            }
            val observation = result.battleTeamSelection
            when (receipt.observe(result.observation.state,
                observation?.recognitionState == LabyrinthBattleTeamRecognitionState.STABLE,
                observation?.bossTeamIndex, timestampMillis)) {
                LabyrinthBossTabAck.WAIT -> {
                    _state.value = _state.value.copy(message = "Boss切队已派发，等待队伍${receipt.expectedIndex}稳定回显；不重复点击")
                    return true
                }
                LabyrinthBossTabAck.ACKNOWLEDGED -> {
                    lastBossTabDiagnostic = receipt.snapshot(active = false)
                    pendingBattleTeamAction = null
                    bossSwitchRecoveryPending = false
                    battleTeamActionUnconfirmedAttempts = 0
                    if (pending.policy !== activeAccountBlockPolicy ||
                        (pending.kind == LabyrinthBattleTeamExecutionKind.NEXT_BOSS_TEAM &&
                            !bossSubmissionMatchesPolicy(receipt.sourceIndex, pending.confirmedTeamIds, pending.policy))) {
                        pendingBossTeamAdvance = null
                        bossEditorBlocked = true
                        return true
                    }
                    if (pending.kind == LabyrinthBattleTeamExecutionKind.NEXT_BOSS_TEAM) {
                        val emptySingleTab = bossTeamMode == LabyrinthBossTeamMode.SINGLE_TEAM && receipt.sourceIndex > 1
                        confirmedBossTabs[receipt.sourceIndex] = ConfirmedBossTab(pending.policy,
                            if (emptySingleTab) emptyList() else pending.confirmedTeamIds)
                    }
                    synchronizeBossEditor(result)
                    return false
                }
                LabyrinthBossTabAck.TIMED_OUT -> {
                    lastBossTabDiagnostic = receipt.snapshot(active = false)
                    pendingBattleTeamAction = null
                    bossSwitchRecoveryPending = true
                    battleTeamActionUnconfirmedAttempts++
                    if (battleTeamActionUnconfirmedAttempts > MAX_BATTLE_TEAM_ACTION_UNCONFIRMED) {
                        val reason = "Boss切队连续${battleTeamActionUnconfirmedAttempts}次反馈未确认，已停止并保留诊断状态"
                        battleTeamActionStopReason = reason
                        finishFromPlanner(sessionId, reason)
                    } else recoverUnconfirmedBattleTeamAction(sessionId, pending)
                    return true
                }
            }
        }
        val awaitingBattleStart = pending.kind == LabyrinthBattleTeamExecutionKind.START_BATTLE
        val stillInEditor = result.observation.state == LabyrinthEntryPageState.BATTLE_TEAM_SELECTION &&
            (awaitingBattleStart || battleTeamEditorSignature(result) == pending.signature)
        if (!stillInEditor) {
            acknowledgeBattleTeamActionProgress(result)
            return false
        }
        if (timestampMillis - pending.dispatchedAt < BATTLE_TEAM_ACTION_ACK_TIMEOUT_MILLIS) return awaitingBattleStart
        pendingBattleTeamAction = null
        battleTeamActionUnconfirmedAttempts++
        if (battleTeamActionUnconfirmedAttempts > MAX_BATTLE_TEAM_ACTION_UNCONFIRMED) {
            if (pending.kind == LabyrinthBattleTeamExecutionKind.START_BATTLE) {
                shadowBattleRecorder.cancelPendingAttempt()
            }
            val reason = "队伍编组页动作连续${battleTeamActionUnconfirmedAttempts}次派发后画面仍未推进" +
                "（${pending.label}）；已停止并保留诊断状态"
            battleTeamActionStopReason = reason
            finishFromPlanner(sessionId, reason)
            return true
        }
        recoverUnconfirmedBattleTeamAction(sessionId, pending)
        return true
    }

    /**
     * 「编组页动作已派发、画面却没动」的回收。
     *
     * START_BATTLE 的提交（角色 id、队伍签名、以及普通关卡的上一场编组记忆）是在派发成功的同一处写进去的，
     * 所以回收也必须一起还回去；NEXT_BOSS_TEAM 在派发时并没有提交任何角色（提交发生在页签真的变化之后），
     * 只撤销它的待办推进。两条路径都重置战斗等待与编组执行跟踪，并丢掉推荐/计划的缓存，让下一帧重建。
     */
    private fun recoverUnconfirmedBattleTeamAction(
        sessionId: AutomationSessionId,
        pending: PendingBattleTeamAction,
    ) {
        if (
            pending.kind == LabyrinthBattleTeamExecutionKind.START_BATTLE &&
            pending.confirmedTeamIds.isNotEmpty()
        ) {
            val released = pending.confirmedTeamIds.toSet()
            synchronized(committedBattleCharacterIds) { committedBattleCharacterIds.removeAll(released) }
            synchronized(currentBattleTeamSignatures) {
                currentBattleTeamSignatures.remove(labyrinthBattleTeamSignature(pending.confirmedTeamIds))
            }
        }
        if (pending.kind == LabyrinthBattleTeamExecutionKind.START_BATTLE) {
            shadowBattleRecorder.cancelPendingAttempt()
            // 这一下没被游戏收下，普通关卡的编组记忆还原成当次捕获的原值（最近一次派发之前的值）。
            lastNormalBattleTeamSignature = pending.previousNormalTeamSignature
            if (battleRetryCount > 0) {
                awaitingRetryBattleAfterFailure = true
            }
        }
        if (pending.kind == LabyrinthBattleTeamExecutionKind.NEXT_BOSS_TEAM) {
            pendingBossTeamAdvance = null
        }
        resetBattleWait()
        resetBattleTeamExecutionTracking()
        lastBattleTeamRecommendationKey = null
        lastBattleTeamRecommendationLog = null
        lastBattleTeamSelectionPlanLog = null
        if (activeSessionId == sessionId) {
            _state.value = _state.value.copy(
                battleTeamRecommendation = null,
                battleTeamRecommendationUnavailableReason = null,
                battleTeamSelectionPlan = null,
                message = "编组页动作派发后画面未推进（第${battleTeamActionUnconfirmedAttempts}次）：" +
                    "${pending.label}；已释放本次编组提交与队伍签名，重新规划后重试",
            )
        }
        nodeLog(
            "battle-team-action-unconfirmed kind=${pending.kind} " +
                "released=${pending.confirmedTeamIds.joinToString(",")} " +
                "attempt=${battleTeamActionUnconfirmedAttempts}",
            warning = true,
        )
    }


    /**
     * EVENT-only full-roster selector.  This deliberately does not reuse the opening roster's
     * fixed guild policy or 3/3 counter.  The current viewport is ranked with the same role model
     * used by three-choice rewards, then the page's 1-person invite button is confirmed.
     */
    private fun handleEventFreeRoleSelection(
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
        timestampMillis: Long,
    ) {
        if (activeSessionId != sessionId || actionInFlight.get()) return
        val viewport = result.openingCharacterSelection ?: run {
            noteEventFreeRoleBlocked(sessionId, timestampMillis, "事件自由选角：等待角色视口生成")
            return
        }
        if (viewport.recognitionState != LabyrinthBattleTeamRecognitionState.STABLE) {
            // One unrecognizable portrait among a full roster used to hold the page for ever.
            noteEventFreeRoleBlocked(sessionId, timestampMillis, "事件自由选角：等待当前视口角色稳定识别")
            return
        }

        // The roster, not our own dispatch log, decides who is selected: a tap the game ignored
        // must not pin the page on the confirm branch for ever.
        val visibleIds = viewport.visibleCharacters
            .mapNotNull { it.characterId?.takeIf(String::isNotBlank) }
        val visibleSelectedIds = viewport.visibleCharacters
            .filter { it.selected && it.trusted }
            .mapNotNull { it.characterId?.takeIf(String::isNotBlank) }
        val selectedIds = rewardTail.reconcileFreeRoleSelection(
            rememberedIds = eventFreeRoleSelectedCharacterIds,
            visibleSelectedIds = visibleSelectedIds,
            visibleIds = visibleIds,
        )
        eventFreeRoleSelectedCharacterIds.clear()
        eventFreeRoleSelectedCharacterIds += selectedIds
        if (selectedIds.size > eventFreeRoleObservedSelectedCount) {
            // Observed progress is the only thing allowed to restart the give-up clock.
            eventFreeRoleObservedSelectedCount = selectedIds.size
            resetFreeRoleSearch()
            resetEventFreeRoleProgress()
        }

        val scores = result.observation.anchorScores
        val inviteState = labyrinthInviteButtonState(
            enabledScore = maxOf(
                scores[EntryAnchorId.INVITE_ENABLED],
                scores[EntryAnchorId.INVITE_ENABLED_STANDARD],
            ),
            disabledScore = maxOf(
                scores[EntryAnchorId.INVITE_DISABLED],
                scores[EntryAnchorId.INVITE_DISABLED_STANDARD],
            ),
        )
        val inviteRect = anchorRect(result, EntryAnchorId.INVITE_ENABLED)
            ?: anchorRect(result, EntryAnchorId.INVITE_ENABLED_STANDARD)
        if (
            selectedIds.isNotEmpty() &&
            inviteRect != null &&
            inviteState != LabyrinthInviteButtonState.DISABLED
        ) {
            if (labyrinthPostEntryCooldownRemaining(
                    frameTimestampMillis = timestampMillis,
                    dispatchedAtMillis = lastPostEntryActionAt,
                    landedAtMillis = lastPostEntryActionLandedAt,
                    intervalMillis = POST_ENTRY_ACTION_INTERVAL_MILLIS,
                ) > 0L
            ) return
            if (eventFreeRoleBlockedSince == Long.MIN_VALUE) eventFreeRoleBlockedSince = timestampMillis
            if (
                labyrinthEventFreeRoleBlockedAction(timestampMillis - eventFreeRoleBlockedSince) ==
                LabyrinthEventFreeRoleBlockedAction.STOP
            ) {
                finishFromPlanner(
                    sessionId,
                    "事件自由选角无法继续：已选择 ${selectedIds.size} 名角色但“去邀请”始终未生效",
                )
                return
            }
            dispatchPostEntryTap(
                sessionId = sessionId,
                kind = LabyrinthPostEntryActionKind.EVENT_FREE_ROLE_CONFIRM,
                label = "确认事件自由选角（${selectedIds.size}名）",
                rect = inviteRect,
                timestampMillis = timestampMillis,
                eventFreeRoleCandidateId = selectedIds.first(),
                eventFreeRoleConfirm = true,
                eventFreeRoleConfirmIds = selectedIds,
            )
            return
        }
        if (selectedIds.isNotEmpty()) {
            val needsAnother = labyrinthEventFreeRoleNeedsAnotherPick(
                selectedCount = selectedIds.size,
                inviteEnabled = inviteState == LabyrinthInviteButtonState.ENABLED,
                inviteDisabled = inviteState == LabyrinthInviteButtonState.DISABLED,
                millisSinceLastSelect = timestampMillis - eventFreeRoleLastSelectAt,
            )
            if (!needsAnother) {
                // Even "the button is not ready yet" is a wait, so it runs on the give-up clock.
                noteEventFreeRoleBlocked(
                    sessionId,
                    timestampMillis,
                    "事件自由选角：已选择 ${selectedIds.size} 名角色，等待“去邀请”按钮就绪",
                )
                return
            }
            // 去邀请 stays disabled after the pick settled: this event wants more than one.
        }

        val planner = roleRewardChoicePlanner ?: run {
            noteEventFreeRoleBlocked(sessionId, timestampMillis, roleRewardChoiceUnavailableReason ?: "事件自由选角：角色评分资料未加载")
            return
        }
        val defenseStacks = relicChoicePolicy.markStacks(
            _state.value.observedRelics,
            relicMarkStackCalibration,
        ).getValue(LabyrinthRelicMark.DEFENSE)
        val pendingSelectedIds = synchronized(pendingAcquiredCharacterIds) {
            pendingAcquiredCharacterIds.toSet()
        }
        val acquiredIds = _state.value.joinedCharacters
            .map(LabyrinthJoinedCharacter::characterId)
            .plus(pendingSelectedIds)
            .plus(selectedIds)
            .toSet()
        val context = LabyrinthRoleDecisionContext(defenseMarkStacks = defenseStacks)
        val planningContext = buildRunPlanningContext()
        val imprintPool = shopDomain.choiceImprintPool
        val policy = activeAccountBlockPolicy
        val initialPreferredImprint = shopDomain.preferredImprintCharacterId
        val visibleCandidates = viewport.visibleCharacters.filter { card ->
            imprintPool.isEmpty() || card.characterId?.let(::canonicalLabyrinthRoleId) in imprintPool
        }
        if (initialPreferredImprint != null && !policy.isBlocked(initialPreferredImprint) &&
            visibleCandidates.none { it.trusted && it.characterId?.let(::canonicalLabyrinthRoleId) == initialPreferredImprint } &&
            seekFreeRole(sessionId, result, viewport, listOf(initialPreferredImprint), timestampMillis) { reason, elapsed ->
                nodeLog("shop-imprint-seek-fallback preferred=$initialPreferredImprint blockedMs=$elapsed reason=$reason", warning = true)
                shopDomain.clearPreferredImprintCharacter()
            }) return
        val preferredImprint = if (freeRoleScanPhase == FreeRoleScanPhase.RETURN_TO_FALLBACK)
            bestBlockedFreeRole?.characterId else shopDomain.preferredImprintCharacterId
        val decision = if (balancedMode) {
            val candidates = visibleCandidates
            val key = listOf(sessionId, roleDecisionGeneration.get(), balancedSceneEpoch, planner,
                candidates.sortedWith(compareBy({ it.screenRect.top }, { it.screenRect.left }))
                    .map { listOf(it.characterId, it.trusted, it.selected) }, acquiredIds.toList(), context,
                policy.cacheKey, planningContext?.cacheFingerprint, preferredImprint, imprintPool)
            val ready = freeRolePlanning.request(key, EVENT_FREE_ROLE_SETTLE_MILLIS, { failure ->
                LabyrinthRoleRewardChoiceDecision.Wait("自由选角规划未完成：${failure.message ?: failure.javaClass.simpleName}")
            }) {
                planner.decideFreeVisibleRole(candidates, acquiredIds, context, planningContext, preferredImprint, policy.blockedCharacterIds)
            }
            freeRolePlanning.terminalFailureMessage?.let {
                finishFromPlanner(sessionId, it, stopImmediately = true)
                return
            }
            if (ready == null || (balancedDetailCapturedAt ?: Long.MIN_VALUE) <= freeRolePlanning.readyAt) {
                noteEventFreeRoleBlocked(sessionId, timestampMillis, "事件自由选角规划中，等待返回后的新详细帧")
                return
            }
            balancedRequiredCapturedAfter = maxOf(balancedRequiredCapturedAfter, freeRolePlanning.readyAt)
            val freshDecision = if (ready is LabyrinthRoleRewardChoiceDecision.Select) {
                val safe = candidates.firstOrNull { it.characterId == ready.characterId && it.trusted && !it.selected }
                if (safe == null) {
                    noteEventFreeRoleBlocked(sessionId, timestampMillis, "自由选角目标等待最新安全卡片")
                    return
                }
                val card = safe.screenRect
                ready.copy(buttonRect = EntryPixelRect(card.left + (card.width * 0.05f).toInt(),
                    card.top + (card.height * 0.72f).toInt(), (card.width * 0.22f).toInt().coerceAtLeast(4),
                    (card.height * 0.24f).toInt().coerceAtLeast(4)))
            } else ready
            freeRolePlanning.confirmConsumed(key)
            freshDecision
        } else planner.decideFreeVisibleRole(
            candidates = visibleCandidates,
            acquiredCharacterIds = acquiredIds,
            context = context,
            planningContext = planningContext,
            preferredCharacterId = preferredImprint,
            blockedCharacterIds = policy.blockedCharacterIds,
        )
        if (!policyIsCurrent(sessionId, policy)) return
        val candidate = decision as? LabyrinthRoleRewardChoiceDecision.Select
        if (policy.blockedCharacterIds.isNotEmpty() && (candidate == null || candidate.allConfidentCandidatesBlocked)) {
            if (candidate?.actionSafe == true) {
                val candidateCanonicalId = canonicalLabyrinthRoleId(candidate.characterId)
                val card = visibleCandidates.firstOrNull {
                    it.characterId?.let(::canonicalLabyrinthRoleId) == candidateCanonicalId
                }
                if (card != null) {
                    val previous = bestBlockedFreeRole
                    if (previous == null) bestBlockedFreeRole = card
                    else if (previous.characterId?.let(::canonicalLabyrinthRoleId) != candidateCanonicalId) {
                        // Blocked rewards give the same joined headcount. Compare the two page winners using
                        // the planner's preference and score ordering, retaining only an identity for relocation.
                        val best = planner.decideFreeVisibleRole(listOf(previous, card), acquiredIds, context,
                            preferredCharacterId = initialPreferredImprint, blockedCharacterIds = policy.blockedCharacterIds)
                        if ((best as? LabyrinthRoleRewardChoiceDecision.Select)?.characterId?.let(::canonicalLabyrinthRoleId) == candidateCanonicalId)
                            bestBlockedFreeRole = card
                    }
                }
            }
            if (freeRoleScanPhase == FreeRoleScanPhase.SEARCH) {
                if (seekFreeRole(sessionId, result, viewport, emptyList(), timestampMillis) { _, _ ->
                    freeRoleScanPhase = if (bestBlockedFreeRole != null) FreeRoleScanPhase.RETURN_TO_FALLBACK else FreeRoleScanPhase.COMPLETE
                }) return
            }
            if (freeRoleScanPhase == FreeRoleScanPhase.RETURN_TO_FALLBACK && candidate == null) {
                if (seekFreeRole(sessionId, result, viewport, listOfNotNull(bestBlockedFreeRole?.characterId), timestampMillis) { _, _ ->
                    freeRoleScanPhase = FreeRoleScanPhase.COMPLETE
                }) return
            }
        }
        when (decision) {
            is LabyrinthRoleRewardChoiceDecision.Wait -> {
                // Nothing usable *here*: with a 32-role party and a roster several screens long,
                // the first viewport can legitimately hold only already-owned characters.
                noteEventFreeRoleBlocked(sessionId, timestampMillis, decision.reason)
            }

            is LabyrinthRoleRewardChoiceDecision.Select -> {
                publishPathBDecision(decision.planningSource, "事件自由选角", decision.displayName,
                    decision.explanation.joinToString("；"))
                if (!decision.actionSafe) {
                    noteEventFreeRoleBlocked(
                        sessionId,
                        timestampMillis,
                        decision.safetyNote ?: "事件自由选角：推荐尚未达到自动点击安全条件",
                    )
                    return
                }
                // Session recovery clears the action timestamp to Long.MIN_VALUE. Subtracting
                // that sentinel overflows and would hold every stable picker frame indefinitely.
                if (labyrinthPostEntryCooldownRemaining(
                        frameTimestampMillis = timestampMillis,
                        dispatchedAtMillis = lastPostEntryActionAt,
                        landedAtMillis = lastPostEntryActionLandedAt,
                        intervalMillis = POST_ENTRY_ACTION_INTERVAL_MILLIS,
                    ) > 0L
                ) return
                _state.value = _state.value.copy(
                    message = "事件自由选角建议（第${selectedIds.size + 1}名）：${decision.displayName}；${decision.explanation.take(2).joinToString("；")}",
                )
                dispatchPostEntryTap(
                    sessionId = sessionId,
                    kind = LabyrinthPostEntryActionKind.EVENT_FREE_ROLE_SELECT,
                    label = "事件自由选角：${decision.displayName}",
                    rect = decision.buttonRect,
                    timestampMillis = timestampMillis,
                    eventFreeRoleCandidateId = decision.characterId,
                )
            }
        }
    }

    private fun seekFreeRole(
        sessionId: AutomationSessionId,
        frame: LabyrinthEntryFrameResult,
        viewport: LabyrinthBattleTeamObservation,
        targetIds: List<String>,
        now: Long,
        onExhausted: (String, Long) -> Unit,
    ): Boolean {
        if (labyrinthPostEntryCooldownRemaining(now, lastPostEntryActionAt, lastPostEntryActionLandedAt,
                POST_ENTRY_ACTION_INTERVAL_MILLIS) > 0L) return true
        fun exhausted(reason: String, elapsed: Long = 0L): Boolean {
            freeRoleRosterSearch.reset()
            freeRoleScrollCount = 0
            resetEventFreeRoleProgress()
            onExhausted(reason, elapsed)
            return false
        }
        fun waitForScroll(reason: String): Boolean {
            if (eventFreeRoleBlockedSince == Long.MIN_VALUE) eventFreeRoleBlockedSince = now
            val elapsed = (now - eventFreeRoleBlockedSince).coerceAtLeast(0L)
            if (labyrinthEventFreeRoleBlockedAction(elapsed) == LabyrinthEventFreeRoleBlockedAction.STOP)
                return exhausted(reason, elapsed)
            _state.value = _state.value.copy(message = reason)
            return true
        }
        if (freeRoleScrollCount >= MAX_BATTLE_TEAM_SCROLL_ACTIONS) return exhausted("scroll_limit")
        // The free picker has no battle element tabs. Its shop mark restriction is applied to card IDs.
        val grid = if (activeAccountBlockPolicy.blockedCharacterIds.isNotEmpty() && viewport.currentFilter == LabyrinthBattleElementFilter.UNKNOWN)
            viewport.copy(currentFilter = LabyrinthBattleElementFilter.ALL) else viewport
        val direction = when (val search = freeRoleRosterSearch.observe(sessionId, grid, targetIds, now)) {
            LabyrinthBattleRosterSearchDecision.TO_TOP -> LabyrinthBattleRosterScrollDirection.TO_TOP
            LabyrinthBattleRosterSearchDecision.NEXT_PAGE -> LabyrinthBattleRosterScrollDirection.NEXT_PAGE
            LabyrinthBattleRosterSearchDecision.WAIT_FOR_SETTLE -> return waitForScroll("自由选角：等待角色列表稳定")
            LabyrinthBattleRosterSearchDecision.EXHAUSTED, LabyrinthBattleRosterSearchDecision.UNAVAILABLE -> return exhausted(search.name)
        }
        if (frame.frameWidth <= 0 || frame.frameHeight <= 0 || !beginGuardedAction())
            return waitForScroll("自由选角：等待执行角色列表滚动")
        val upper = ScreenPoint(frame.frameWidth * 0.75f, frame.frameHeight * 0.43f)
        val lower = ScreenPoint(frame.frameWidth * 0.75f, frame.frameHeight * 0.67f)
        val toTop = direction == LabyrinthBattleRosterScrollDirection.TO_TOP
        val swipe = AutomationAction.Swipe(if (toTop) upper else lower, if (toTop) lower else upper,
            SHOP_SCROLL_DURATION_MILLIS)
        launchGuardedAction {
            val executor = actionExecutor
            if (executor == null) {
                waitForScroll("自由选角：动作执行器不可用")
                return@launchGuardedAction
            }
            when (val outcome = executeBalancedAction(executor, sessionId, swipe)) {
                is AutomationActionResult.Executed -> if (activeSessionId == sessionId) {
                    val landed = clock()
                    freeRoleScrollCount++
                    freeRoleRosterSearch.recordExecutedScroll(direction, viewport.scrollbar.position)
                    invalidateShopEvidence()
                    lastPostEntryActionAt = now
                    lastPostEntryActionLandedAt = landed
                    resetEventFreeRoleProgress()
                    _state.value = _state.value.copy(actionCount = _state.value.actionCount + 1,
                        message = "自由选角：查找可领取的角色")
                }
                is AutomationActionResult.Rejected -> if (activeSessionId == sessionId) {
                    if (outcome.reason == GAME_NOT_FOREGROUND_REASON) {
                        publishWaitingForGameForeground(sessionId)
                    } else {
                        waitForScroll("自由选角：角色列表滚动被拒绝（${outcome.reason}）")
                    }
                }
                else -> Unit
            }
        }
        return true
    }

    private fun resetFreeRoleSearch() {
        freeRoleRosterSearch.reset()
        freeRoleScrollCount = 0
        freeRoleScanPhase = FreeRoleScanPhase.SEARCH
        bestBlockedFreeRole = null
    }

    private fun resetEventFreeRoleProgress() {
        eventFreeRoleBlockedSince = Long.MIN_VALUE
    }

    /**
     * Claim the single-action latch, remembering when it was claimed.
     *
     * Only one gesture may be in flight at a time, and every frame handler bails out while the
     * latch is held. That makes the latch the one piece of state that can freeze the entire
     * session on its own: if it is ever claimed and not released, no page handler runs again, no
     * message is published, and the run sits on the generic per-frame status for ever with a
     * frozen action count -- exactly the 408 s freeze in 2026-09-22 bundle 173753.
     *
     * Release therefore belongs in a `finally` ([launchGuardedAction]) rather than at the end of
     * a long coroutine body, and a latch held implausibly long is treated as a fault by
     * [labyrinthActionLatchStuck] instead of being waited on.
     */
    private fun balancedLifecycleCurrent(epoch: Long): Boolean = !balancedMode ||
        (epoch == lifecycleEpoch.get() && !_state.value.paused && !manualPauseRequested.get() && !stopRequested.get())

    private fun balancedFreshInput(): Boolean {
        if (!balancedMode) return true
        val fast = latestFastObservation
        // A provisional different fast page fences only older detail, not planner/session epochs.
        // UNKNOWN clears that provisional fence; fresh full vision remains the business authority.
        val provisionalFresh = balancedPendingPositivePage == null ||
            (balancedDetailCapturedAt ?: Long.MIN_VALUE) >= balancedPendingPositiveAt
        return !manualPauseRequested.get() && !stopRequested.get() && !_state.value.paused && provisionalFresh &&
            LabyrinthBalancedEvidence.fresh(clock(), balancedDetailCapturedAt, balancedRequiredCapturedAfter,
                balancedDetailEpoch, balancedSceneEpoch, balancedDetailWidth, balancedDetailHeight,
                fast?.width, fast?.height)
    }

    private fun beginGuardedAction(requireFreshEvidence: Boolean = true): Boolean {
        if (balancedMode && requireFreshEvidence && !balancedFreshInput()) {
            balancedStaleActionBlocks++
            traceReject("STALE_DETAILED_EVIDENCE")
            publishBalancedDiagnostics()
            return false
        }
        if (!actionInFlight.compareAndSet(false, true)) return false
        actionInFlightSince = clock()
        return true
    }

    private fun endGuardedAction() {
        actionInFlightSince = Long.MIN_VALUE
        actionInFlight.set(false)
    }

    private class BalancedQueuedAction(
        val sessionId: AutomationSessionId?, val epoch: Long,
        val eventPermit: LabyrinthEventActionPermit.Token?,
        val nodePermit: LabyrinthNodeActionEvidence.Token?,
        val kernelPermit: KernelActionPermit.Token?,
        private val rollback: () -> Unit,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<BalancedQueuedAction>
        var suppressed = false
            private set
        fun suppress() { if (!suppressed) { suppressed = true; rollback() } }
    }

    /** Actual executor boundary, also catches a UI request made after the queued body began. */
    private suspend fun executeBalancedAction(
        executor: SessionBoundActionExecutor, sessionId: AutomationSessionId, action: AutomationAction,
        validThroughMillis: Long = Long.MAX_VALUE,
    ): AutomationActionResult {
        val queued = coroutineContext[BalancedQueuedAction]
        val eventPermit = queued?.eventPermit
        val nodePermit = queued?.nodePermit
        val kernelPermit = queued?.kernelPermit
        val checkedAtMillis = clock()
        val checkedAtNanos = System.nanoTime()
        if (queued != null && (eventPermit?.isCurrent(checkedAtMillis) == false ||
                nodePermit?.isCurrent(checkedAtMillis) == false || kernelPermit?.isDispatchCurrent() == false)) {
            queued.suppress()
            return AutomationActionResult.Paused
        }
        fun framePermitsCurrent(): Boolean {
            val now = checkedAtMillis + java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - checkedAtNanos)
            return now <= validThroughMillis && eventPermit?.isCurrent(now) != false && nodePermit?.isCurrent(now) != false
        }
        if (balancedMode) {
            if (activeSessionId != sessionId || manualPauseRequested.get() || stopRequested.get() || _state.value.paused ||
                (queued != null && !balancedLifecycleCurrent(queued.epoch)) || !balancedFreshInput() ||
                eventPermit?.isCurrent(clock()) == false || nodePermit?.isCurrent(clock()) == false) {
                queued?.suppress()
                return AutomationActionResult.Paused
            }
            val pauseAtomic = manualPauseRequested
            val stopAtomic = stopRequested
            val epochAtomic = lifecycleEpoch
            val expectedEpoch = queued?.epoch ?: epochAtomic.get()
            // Main borrows only lifecycle atomics and the tokens' atomic/scalar deadlines.
            // No Session, queued rollback, processor, observation or pixels enter this closure.
            val result = executor.executeWithPermit(sessionId, action) {
                !pauseAtomic.get() && !stopAtomic.get() && epochAtomic.get() == expectedEpoch &&
                    framePermitsCurrent() && kernelPermit?.isDispatchCurrent() != false
            }
            if (result == AutomationActionResult.Paused) queued?.suppress()
            return result
        }
        if (eventPermit == null && nodePermit == null && kernelPermit == null) return executor.execute(sessionId, action)
        val pauseAtomic = manualPauseRequested
        val stopAtomic = stopRequested
        val epochAtomic = lifecycleEpoch
        val expectedEpoch = queued?.epoch ?: epochAtomic.get()
        val result = executor.executeWithPermit(sessionId, action) {
            framePermitsCurrent() && kernelPermit?.isDispatchCurrent() != false &&
                (nodePermit == null && kernelPermit == null || (!pauseAtomic.get() && !stopAtomic.get() && epochAtomic.get() == expectedEpoch))
        }
        if (result == AutomationActionResult.Paused) queued.suppress()
        return result
    }

    /** Runs a dispatched action, releasing the latch however the body ends. */
    private fun launchGuardedAction(
        requireFreshEvidence: Boolean = true,
        onSuppressed: () -> Unit = {},
        block: suspend () -> Unit,
    ) {
        launchGuardedAction(requireFreshEvidence, onSuppressed, null, block)
    }

    private fun launchGuardedAction(
        requireFreshEvidence: Boolean = true,
        onSuppressed: () -> Unit = {},
        eventPermit: LabyrinthEventActionPermit.Token?,
        block: suspend () -> Unit,
    ) {
        launchGuardedActionWithEvidence(requireFreshEvidence, onSuppressed, eventPermit, null, null, block)
    }

    private fun launchKernelInput(
        permit: KernelActionPermit.Token?,
        eventPermit: LabyrinthEventActionPermit.Token? = null,
        nodePermit: LabyrinthNodeActionEvidence.Token? = null,
        onSuppressed: () -> Unit = {},
        block: suspend () -> Unit,
    ) = launchGuardedActionWithEvidence(true, onSuppressed, eventPermit, nodePermit, permit, block)

    private fun launchGuardedActionWithEvidence(
        requireFreshEvidence: Boolean,
        onSuppressed: () -> Unit,
        eventPermit: LabyrinthEventActionPermit.Token?,
        nodePermit: LabyrinthNodeActionEvidence.Token?,
        kernelPermit: KernelActionPermit.Token?,
        block: suspend () -> Unit,
    ) {
        val queuedSession = activeSessionId
        val queuedEpoch = lifecycleEpoch.get()
        val queued = BalancedQueuedAction(queuedSession, queuedEpoch, eventPermit, nodePermit, kernelPermit) {
            if (activeSessionId == queuedSession) onSuppressed()
        }
        actionScope.launch(queued) {
            try {
                if (eventPermit?.isCurrent(clock()) == false || nodePermit?.isCurrent(clock()) == false ||
                    kernelPermit?.isDispatchCurrent() == false || (balancedMode && requireFreshEvidence &&
                    (activeSessionId != queuedSession || !balancedLifecycleCurrent(queuedEpoch) || !balancedFreshInput()))) {
                    // No executor call and no synthetic Rejected: unwind only never-executed input.
                    queued.suppress()
                    return@launch
                }
                block()
            } finally {
                // An old queued completion must not release a newer session's action latch.
                if (!balancedMode || activeSessionId == queuedSession || activeSessionId == null) endGuardedAction()
            }
        }
    }

    private fun notePostEntryStall(
        sessionId: AutomationSessionId, page: LabyrinthEntryPageState, now: Long, message: String,
    ): Boolean {
        if (postEntryStallSince == Long.MIN_VALUE ||
            labyrinthPageUiOwner(page) != LabyrinthPageUiOwner.SHOP && postEntryStallMessage != message) {
            postEntryStallSince = now
        }
        postEntryStallMessage = message
        val elapsed = now - postEntryStallSince
        if (!labyrinthPageStallExpired(elapsed, battlePage = page == LabyrinthEntryPageState.BATTLE_IN_PROGRESS)) return false
        if (page == LabyrinthEntryPageState.EVENT_CHOICE) {
            pauseForManualTakeover(sessionId, "事件页无法继续：$message")
            return true
        }
        finishFromPlanner(sessionId, "${page.name} 页面连续${elapsed / 1000}秒无进展：$message；已停止并保留诊断状态",
            stopImmediately = labyrinthPageUiOwner(page) == LabyrinthPageUiOwner.SHOP || actionInFlight.get())
        return true
    }

    private fun resetPostEntryStall() {
        postEntryStallSince = Long.MIN_VALUE
        postEntryStallMessage = null
    }

    /**
     * The free-role page has nothing it can act on right now.
     *
     * Every branch that reports this used to just publish a message and return, which is an
     * unbounded wait on a page with no other timeout: an unreadable portrait, a viewport holding
     * nothing but already-owned characters, or a recommendation that never clears the safety bar
     * would each park the run there silently. A short wait is still right (the list animates, OCR
     * catches up); after that, look further down the roster; and once the roster has been walked
     * without a usable candidate, stop with the reason instead of holding a dead session open.
     */
    private fun noteEventFreeRoleBlocked(
        sessionId: AutomationSessionId,
        timestampMillis: Long,
        reason: String,
    ) {
        val now = maxOf(clock(), timestampMillis)
        if (eventFreeRoleBlockedSince == Long.MIN_VALUE) eventFreeRoleBlockedSince = now
        when (labyrinthEventFreeRoleBlockedAction(now - eventFreeRoleBlockedSince)) {
            LabyrinthEventFreeRoleBlockedAction.WAIT ->
                if (_state.value.message != reason) _state.value = _state.value.copy(message = reason)

            LabyrinthEventFreeRoleBlockedAction.STOP ->
                finishFromPlanner(sessionId, "事件自由选角无法继续：$reason")
        }
    }

    /** Dispatch recognized route pages and bounded reward/settlement animation recovery. */
    private fun handlePostEntryPage(
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
        frameWidth: Int,
        frameHeight: Int,
        timestampMillis: Long,
    ) {
        val pageState = result.observation.state
        val previousPostEntryState = lastPostEntryState
        val roleRewardPage = postEntryIsRoleRewardPage(result)
        val roleRewardSelectionSignature = if (roleRewardPage) {
            labyrinthRoleRewardSelectionSignature(result)
        } else {
            null
        }
        if (lastPostEntryState != pageState) {
            lastPostEntryState = pageState
            postEntryStableFrames = 0
            postEntryStableSince = timestampMillis
            postEntryAttempts = 0
            resetPostEntryStall()
            resetEventChoiceCommit()
            if (pageState == LabyrinthEntryPageState.RELIC_CHOICE && !relicChoiceCommitted) {
                relicStackLedger.cancel(pendingRelicSelection?.relicId)
                pendingRelicSelection = null
                relicChoiceCommitted = false
                relicChoiceCommittedAt = Long.MIN_VALUE
                relicChoiceCommitAttempts = 0
            }
            if (pageState == LabyrinthEntryPageState.BATTLE_TEAM_SELECTION) {
                resetBattleTeamExecutionTracking()
            }
        }
        if (roleRewardPage && !roleRewardRound.blocksDispatch() &&
            roleRewardSelectionSignature != null &&
            roleRewardSelectionSignature != lastObservedRoleRewardSelectionSignature
        ) {
            // A new choice round can reuse the exact same page enum and geometry. Treat the
            // candidate-set change as a page transition for stability/attempt accounting.
            lastObservedRoleRewardSelectionSignature = roleRewardSelectionSignature
            postEntryStableFrames = 0
            postEntryAttempts = 0
        }
        if (postEntryStableFrames == 0) {
            postEntryStableSince = timestampMillis
            postEntryObservedForcedFrame = false
        }
        if (currentFrameForcedByOcr) postEntryObservedForcedFrame = true
        postEntryStableFrames++

        val strategyBefore = exEncounter.strategy
        val handledByEx = exEncounter.handleFrame(sessionId, result, timestampMillis)
        val strategyAfter = exEncounter.strategy
        if (strategyAfter == null) {
            exEncounterStrategyBlockId = null
        } else if (strategyAfter !== strategyBefore || exEncounterStrategyBlockId == null) {
            exEncounterStrategyBlockId = currentLedgerNode()?.blockId
        }
        if (handledByEx) return

        if (roleRewardPage) {
            if (!roleRewardBatchActive) roleRewardJoinedSequenceStarted = false
            roleRewardBatchActive = true
            // Choice rounds come first. Any generic reward fallback inherited from the Boss/
            // event result must stop here so an inter-choice UNKNOWN transition is never tapped.
            if (!roleRewardJoinedSequenceStarted && characterAcquisitionActive) {
                clearCharacterAcquisitionContext()
            }
            // The page enum can remain INITIAL_CHARACTER_SELECTION across several reward rounds.
            // Only the candidate-set signature tells us whether this exact round was already
            // clicked. A new candidate set immediately re-arms automatic selection.
            roleRewardChoiceCommitted = roleRewardRound.blocksDispatch()
        }

        // The role-card selection is human input, but the following portrait/召唤 animation is
        // not. Some event/link/reward paths skip a separately recognizable role-selection page
        // and expose only UNKNOWN frames, so arm the bounded safe-area fallback from the last
        // known reward page instead of waiting forever for a role-selection transition.
        if (!characterAcquisitionActive &&
            !(roleRewardBatchActive && !roleRewardJoinedSequenceStarted) &&
            shouldArmCharacterAcquisitionFallback(
                previousPage = previousPostEntryState,
                currentPage = pageState,
                activeNodeType = activeNodeType,
            )
        ) {
            characterAcquisitionActive = true
            waitingForManualRoleSelection = false
            characterAcquisitionClicks = 0
            characterAcquisitionStartedAt = timestampMillis
            lastCharacterAcquisitionActionAt = Long.MIN_VALUE
            postEntryAttempts = 0
            if (activeSessionId == sessionId) {
                _state.value = _state.value.copy(message = "已进入角色/奖励动画兜底，连续点击安全区域推进")
            }
        }

        // A multi-role settlement is one batch: several choice pages can be followed by several
        // CHARACTER_JOINED popups. Do not clear the acquisition driver between those pages.
        val keepsRoleRewardBatch = labyrinthKeepsRoleRewardBatchOnPage(pageState, roleRewardPage)
        val keepsAcquisitionPage = pageState in setOf(
            LabyrinthEntryPageState.UNKNOWN,
            LabyrinthEntryPageState.EVENT_ANIMATION,
            LabyrinthEntryPageState.CHARACTER_JOINED,
            LabyrinthEntryPageState.ITEM_REWARD,
        ) || (roleRewardBatchActive && roleRewardPage)
        if (characterAcquisitionActive && !keepsAcquisitionPage) {
            clearCharacterAcquisitionContext()
        }
        if (roleRewardBatchActive && !keepsRoleRewardBatch) {
            clearRoleRewardBatchTracking()
        }

        recoveryDomain.postEntryUnknownSince = postEntryUnknownSince
        val unknownTimeout = recoveryDomain.evaluatePostEntryUnknownTimeout(result, timestampMillis,
            characterAcquisitionActive, postBossStage != LabyrinthPostBossStage.NONE, eventDomain.currentFrame)
        postEntryUnknownSince = recoveryDomain.postEntryUnknownSince
        if (unknownTimeout != null) {
            if (isEventEncounter()) {
                pauseForManualTakeover(sessionId, "事件页面持续无法识别")
            } else {
                finishFromPlanner(sessionId, unknownTimeout.reason)
            }
            return
        }
        val previousStage = postBossStage
        restoreSettlementProgress()
        val settlement = settlementDomain.onPageObserved(pageState, postEntryStableFrames, postEntryStableSince, timestampMillis,
            eventDomain.currentFrame)
        mirrorSettlementProgress()
        if (previousStage != postBossStage) {
            nodeLog("post-boss-stage ${previousStage.name} -> ${postBossStage.name} on ${pageState.name}")
        }
        when (val decision = settlement.decision) {
            is KernelDecision.FinishRun -> {
                kernelRouteCause = settlement.event ?: kernelRouteCause
                markRunCleared(sessionId)
                return
            }
            is KernelDecision.NeedEvidence -> {
                finishFromPlanner(sessionId, decision.reason)
                return
            }
            else -> if (postBossStage == LabyrinthPostBossStage.WAITING_FOR_DAWN_HOME &&
                pageState == LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE) return
        }
        if (postBossStage != LabyrinthPostBossStage.NONE &&
            (pageState == LabyrinthEntryPageState.NODE_SELECTION || pageState == LabyrinthEntryPageState.NODE_MAP_VIEW)
        ) {
            _state.value = _state.value.copy(message = "最终结算过渡中，忽略地图误识别（结算阶段 ${postBossStage.name}）")
            return
        }

        // Later role rewards are human card selections. The common "选择" template is visible
        // before the user chooses anything, so it must never be used as an automatic tap target.
        // We only arm the automatic animation driver after the page itself changes, which proves
        // that the user has completed the selection.
        if (roleRewardPage) {
            waitingForManualRoleSelection = true
            if (postEntryStableFrames == POST_ENTRY_STABLE_FRAMES && activeSessionId == sessionId) {
                _state.value = _state.value.copy(message = "角色奖励批次：继续完成当前三选一；全部选完后统一处理角色加入弹窗")
            }
        } else if (waitingForManualRoleSelection &&
            pageState != LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION
        ) {
            waitingForManualRoleSelection = false
            if (roleRewardBatchActive && activeSessionId == sessionId) {
                _state.value = _state.value.copy(
                    message = "角色奖励批次选择过渡中；不盲点，等待下一次三选一或首个角色加入弹窗",
                )
            }
        }

        if (pageState == LabyrinthEntryPageState.CHARACTER_JOINED && roleRewardBatchActive) {
            roleRewardJoinedSequenceStarted = true
            waitingForManualRoleSelection = false
            if (!characterAcquisitionActive) {
                characterAcquisitionActive = true
                characterAcquisitionClicks = 0
                characterAcquisitionStartedAt = timestampMillis
                lastCharacterAcquisitionActionAt = Long.MIN_VALUE
                postEntryAttempts = 0
            }
        }

        val highFpsStabilityUnmet = (effectiveDetailIntervalMillis() < 250L || postEntryObservedForcedFrame) &&
            postEntryStableSince != Long.MIN_VALUE &&
            timestampMillis - postEntryStableSince < POST_ENTRY_STABLE_MIN_SPAN_MILLIS
        if ((postEntryStableFrames < POST_ENTRY_STABLE_FRAMES || highFpsStabilityUnmet) && !roleRewardPage &&
            !(pageState == LabyrinthEntryPageState.CHARACTER_JOINED && skipRoleRewardJoinedRecognition)
        ) {
            traceReject("stable-frames:$postEntryStableFrames/$POST_ENTRY_STABLE_FRAMES")
            return
        }
        if (
            pageState != LabyrinthEntryPageState.BATTLE_FAILED &&
            pageState != LabyrinthEntryPageState.UNKNOWN &&
            balancedMode &&
            (battleRetryPlanning.busy || battleRetryPlanning.hasReady)
        ) {
            battleRetryPlanning.invalidate()
        }
        if (pageState == LabyrinthEntryPageState.BATTLE_FAILED) {
            // The two-button layout's lower-right button reads "下一步": it advances to the
            // "遗物效果结果" popup instead of retrying, so the three stop conditions below — which
            // exist for a run that keeps losing the same fight — must not apply to it. They would
            // otherwise reroll or end the run that was just revived. The three-button page and the
            // defensive path for a missing observation keep their exact previous behaviour.
            val advanceOnly = result.battleFailure?.layout == LabyrinthBattleFailureLayout.TWO_BUTTON
            if (advanceOnly) {
                if (canTriggerRelic50002Revive()) {
                    forkReviewDirty.set(true)
                    shadowBattleRecorder.markReviveTriggered()
                }
            } else {
                completeLedgerAttempt(1, timestampMillis)
            }
            val context = combatContext
            if (context == null) {
                if (isEventEncounter()) pauseForManualTakeover(sessionId, "无法确认事件战斗信息，请手动处理失败页")
                else finishFromPlanner(sessionId, "已识别战斗失败页，但缺少本次战斗上下文；未自动点击结束或重新挑战")
                return
            }
            if (advanceOnly || awaitingRetryBattleAfterFailure) {
                if (balancedMode && (battleRetryPlanning.busy || battleRetryPlanning.hasReady)) {
                    battleRetryPlanning.invalidate()
                }
            } else {
                if (!pendingSingleBossFallbackToMulti) {
                    pendingSingleBossFallbackToMulti = labyrinthShouldSwitchSingleBossToMulti(
                        enabled = singleBossFallbackToMultiAfterThreeFailures,
                        kind = context.kind,
                        mode = bossTeamMode,
                        battleRetryCount = battleRetryCount,
                        retryCountBeforeMulti = singleBossRetryCountBeforeMulti,
                    )
                }
                val singleBossFallbackOwnsFailurePolicy =
                    context.kind == LabyrinthCombatKind.BOSS &&
                        bossTeamMode == LabyrinthBossTeamMode.SINGLE_TEAM &&
                        singleBossFallbackToMultiAfterThreeFailures
                if (
                    !_state.value.dryRun &&
                    !pendingSingleBossFallbackToMulti &&
                    !singleBossFallbackOwnsFailurePolicy &&
                    labyrinthShouldRerollAfterBattleFailure(
                        rerollAfterThreeFailures = rerollAfterThreeBattleFailures,
                        battleRetryCount = battleRetryCount,
                    )
                ) {
                    finishFromPlannerAndRequestReroll(
                        sessionId,
                        "${labyrinthBattleKindLabel(context.kind)}连续3次挑战失败，不结算当前战斗",
                    )
                    return
                }
                val retryLimit = labyrinthEffectiveBattleRetryLimit(
                    kind = context.kind,
                    rerollAfterThreeFailures = rerollAfterThreeBattleFailures,
                    singleBossFallbackRetryCount = singleBossRetryCountBeforeMulti.takeIf {
                        singleBossFallbackToMultiAfterThreeFailures &&
                            bossTeamMode == LabyrinthBossTeamMode.SINGLE_TEAM
                    },
                )
                if (
                    !_state.value.dryRun &&
                    !pendingSingleBossFallbackToMulti &&
                    labyrinthBatchOwnedRunEndsAtRetryLimit(
                        batchOwnsRun = currentRunId != null,
                        battleRetryCount = battleRetryCount,
                        retryLimit = retryLimit,
                    )
                ) {
                    // The batch rerolls and invalidates the failure page itself; the run just ends
                    // with FAILED_MAX_RETRY and leaves capture alive for the next run.
                    finishFromPlannerAndRequestReroll(
                        sessionId,
                        "${labyrinthBattleKindLabel(context.kind)}已达到自动重试上限：" +
                            "已重试${battleRetryCount}次；本局按失败计入批次",
                    )
                    return
                }
                if (!pendingSingleBossFallbackToMulti && battleRetryCount >= retryLimit) {
                    finishFromPlanner(
                        sessionId,
                        "${labyrinthBattleKindLabel(context.kind)}已达到自动重试上限：" +
                            "已重试${battleRetryCount}次；保留在失败页，不自动点击结束",
                    )
                    return
                }
                if (pendingSingleBossFallbackToMulti) {
                    if (balancedMode && (battleRetryPlanning.busy || battleRetryPlanning.hasReady)) {
                        battleRetryPlanning.invalidate()
                    }
                } else {
                    when (val feasibility = evaluateBattleRetryFeasibility(sessionId, context)) {
                        BattleRetryFeasibility.Proceed -> Unit
                        is BattleRetryFeasibility.Pending -> {
                            if (activeSessionId == sessionId && _state.value.message != feasibility.message) {
                                _state.value = _state.value.copy(message = feasibility.message)
                            }
                            return
                        }
                        is BattleRetryFeasibility.Unrecoverable -> {
                            val unrecoverableReason = feasibility.reason
                            if (
                                !_state.value.dryRun &&
                                (currentRunId != null || (!singleBossFallbackOwnsFailurePolicy && rerollAfterThreeBattleFailures))
                            ) {
                                finishFromPlannerAndRequestReroll(
                                    sessionId,
                                    "${labyrinthBattleKindLabel(context.kind)}无可替换的未失败重试阵容" +
                                        "（$unrecoverableReason）；本局按失败结束",
                                )
                            } else {
                                finishFromPlanner(
                                    sessionId,
                                    "${labyrinthBattleKindLabel(context.kind)}无可替换的未失败重试阵容" +
                                        "（$unrecoverableReason）；保留在失败页，不自动点击结束",
                                )
                            }
                            return
                        }
                    }
                }
            }
            if (!advanceOnly && result.battleFailure == null) {
                finishFromPlanner(sessionId, "战斗失败页按钮结构未达到安全线；不执行固定坐标重试")
                return
            }
        }
        if (pageState == LabyrinthEntryPageState.BATTLE_TEAM_SELECTION) {
            handleBattleTeamSelectionExecution(
                sessionId = sessionId,
                result = result,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                timestampMillis = timestampMillis,
            )
            return
        }
        val pageChangedSinceLastAction = lastPostEntryActionPage != null &&
            lastPostEntryActionPage != pageState &&
            pageState != LabyrinthEntryPageState.UNKNOWN
        val postEntryActionInterval = when {
            characterAcquisitionActive -> CHARACTER_ACQUISITION_ACTION_INTERVAL_MILLIS
            pageChangedSinceLastAction -> POST_ENTRY_CROSS_PAGE_ACTION_INTERVAL_MILLIS
            else -> POST_ENTRY_ACTION_INTERVAL_MILLIS
        }
        val cooldownRemaining = labyrinthPostEntryCooldownRemaining(
            frameTimestampMillis = timestampMillis,
            dispatchedAtMillis = lastPostEntryActionAt,
            landedAtMillis = lastPostEntryActionLandedAt,
            intervalMillis = postEntryActionInterval,
        )
        if (cooldownRemaining > 0L) {
            traceReject("cooldown:${postEntryActionInterval - cooldownRemaining}/$postEntryActionInterval")
            return
        }

        val finalAnimationPage = pageState == LabyrinthEntryPageState.UNKNOWN ||
            pageState == LabyrinthEntryPageState.RUN_CLEAR_CONGRATULATIONS ||
            pageState == LabyrinthEntryPageState.RUN_CLEAR_CHARACTER_SUMMARY ||
            pageState == LabyrinthEntryPageState.RUN_CLEAR_REWARD_ANIMATION ||
            pageState == LabyrinthEntryPageState.RUN_CLEAR_CHEST_ANIMATION ||
            pageState == LabyrinthEntryPageState.RUN_CLEAR_CHEST_RESULT
        val finalAnimationActive = postBossStage == LabyrinthPostBossStage.BEFORE_SCORE ||
            postBossStage == LabyrinthPostBossStage.CHEST_SEQUENCE
        val maxAttempts = when {
            characterAcquisitionActive -> MAX_CHARACTER_ACQUISITION_CLICKS
            finalAnimationActive && finalAnimationPage -> MAX_POST_BOSS_UNKNOWN_ATTEMPTS
            activeNodeType == LabyrinthNodeTypes.EVENT -> MAX_EVENT_ACTIONS
            else -> MAX_POST_ENTRY_ATTEMPTS
        }
        if (characterAcquisitionActive &&
            characterAcquisitionStartedAt != Long.MIN_VALUE &&
            timestampMillis - characterAcquisitionStartedAt > CHARACTER_ACQUISITION_TIMEOUT_MILLIS
        ) {
            finishFromPlanner(sessionId, "角色获得流程超过限定时间，已停止并保留诊断状态")
            return
        }
        if (postEntryAttempts >= maxAttempts) {
            val reason = if (characterAcquisitionActive) {
                "角色获得动画推进达到上限，已停止并保留诊断状态"
            } else if (finalAnimationActive && finalAnimationPage) {
                "最终结算动画推进达到上限，未找到下一结算页面"
            } else {
                "${pageState.name} 页面重复点击达到上限，已暂停等待人工检查"
            }
            finishFromPlanner(sessionId, reason)
            return
        }

        var roleRewardWaitReason: String? = null
        var shopPlan: ShopPlanOutcome? = null
        var settlementPlan: SettlementPlan? = null
        fun planSettlement(bossNext: EntryPixelRect? = null): LabyrinthPostEntryTapPlan? {
            val planned = settlementDomain.planTap(result, pageState, frameWidth, frameHeight,
                postEntryAttempts, maxAttempts, bossNext)
            settlementPlan = planned
            return planned.tapPlan
        }
        val roleRewardPlan = if (
            pageState == LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION &&
            postEntryIsRoleRewardPage(result) &&
            !roleRewardChoiceCommitted
        ) {
            when (val decision = _state.value.roleRewardChoiceDecision) {
                is LabyrinthRoleRewardChoiceDecision.Select -> {
                    if (decision.actionSafe) {
                        LabyrinthPostEntryTapPlan(
                            LabyrinthPostEntryActionKind.SELECT_ROLE_REWARD,
                            "选择角色：${decision.displayName}；${decision.explanation.joinToString("；")}",
                            decision.buttonRect,
                        )
                    } else {
                        roleRewardWaitReason = decision.safetyNote ?: "当前角色推荐仅供参考，不满足自动点击安全条件"
                        null
                    }
                }
                is LabyrinthRoleRewardChoiceDecision.Wait -> {
                    roleRewardWaitReason = decision.reason
                    null
                }
                null -> {
                    roleRewardWaitReason = "角色三选一决策尚未生成"
                    null
                }
            }
        } else {
            if (pageState == LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION &&
                postEntryIsRoleRewardPage(result) &&
                roleRewardChoiceCommitted
            ) {
                roleRewardWaitReason = "本轮角色选择已派发，等待确认；不重新评分"
            }
            null
        }
        val manualInputMessage = if (
            pageState == LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION &&
            postEntryIsRoleRewardPage(result) &&
            roleRewardChoicePlanner == null
        ) {
            listOfNotNull(
                "角色三选一暂由人工完成",
                roleRewardChoiceUnavailableReason,
            ).joinToString("；")
        } else if (pageState == LabyrinthEntryPageState.BATTLE_TEAM_SELECTION) {
            labyrinthBattleTeamSelectionMessage(
                combatContext = combatContext,
                recommendation = _state.value.battleTeamRecommendation,
                unavailableReason = _state.value.battleTeamRecommendationUnavailableReason,
                selectionPlan = _state.value.battleTeamSelectionPlan,
            )
        } else {
            labyrinthManualInputMessage(pageState)
        }
        var shopWaitReason: String? = null
        // Page ownership is the hard action boundary. Workflow flags may refine the action
        // *inside* the current page, but they can never make one page execute another page's
        // proposal. This is intentionally page-first rather than flow-first.
        val genericConfirmRect = labyrinthGenericConfirmDialogRect(result)
        val plan: LabyrinthPostEntryTapPlan? = if (genericConfirmRect != null) {
            // A modal 确认 owns the frame whatever the map behind it classifies as.
            LabyrinthPostEntryTapPlan(
                LabyrinthPostEntryActionKind.CONFIRM_GENERIC_DIALOG,
                "确认提示弹窗",
                genericConfirmRect,
            )
        } else when (pageState) {
            LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION -> when {
                roleRewardPlan != null -> roleRewardPlan
                roleRewardWaitReason != null || manualInputMessage != null -> null
                else -> null
            }

            LabyrinthEntryPageState.CHARACTER_JOINED ->
                LabyrinthPostEntryTapPlan(
                    LabyrinthPostEntryActionKind.CLOSE_CHARACTER_JOINED,
                    "关闭角色加入结果",
                    anchorRect(result, EntryAnchorId.JOINED_CLOSE)
                        ?: anchorRect(result, EntryAnchorId.JOINED_CLOSE_STANDARD)
                        ?: LabyrinthFallbackTap.MODAL_CLOSE.rect(frameWidth, frameHeight),
                )

            LabyrinthEntryPageState.ITEM_REWARD -> when {
                postBossStage == LabyrinthPostBossStage.FINAL_ITEM_REWARD -> planSettlement()
                else ->
                    LabyrinthPostEntryTapPlan(
                        LabyrinthPostEntryActionKind.CLOSE_ITEM_REWARD,
                        "关闭获得道具界面",
                        // 遗物效果结果 is a short centred dialog whose 关闭 sits ~190 reference
                        // pixels above the full-height one, so the generic MODAL_CLOSE fallback
                        // would miss it entirely. Its own anchor is tried first and only ever
                        // matches while that dialog is the one on screen.
                        anchorRect(result, EntryAnchorId.RELIC_EFFECT_RESULT_CLOSE)
                            ?: anchorRect(result, EntryAnchorId.ITEM_REWARD_CLOSE)
                            ?: LabyrinthFallbackTap.MODAL_CLOSE.rect(frameWidth, frameHeight),
                    )
            }

            LabyrinthEntryPageState.UNKNOWN -> when {
                labyrinthHasBattleControls(result) -> null
                result.characterDetailConfirmRect != null -> {
                    // Only undo an accidental long press from our own recent roster swipe.
                    val swipeAt = lastBattleRosterSwipeAt
                    if (swipeAt != null && timestampMillis - swipeAt in 1L..ROSTER_DETAIL_RECOVERY_MILLIS) {
                        LabyrinthPostEntryTapPlan(LabyrinthPostEntryActionKind.CONFIRM_GENERIC_DIALOG,
                            "关闭编组滑动后打开的角色详情", result.characterDetailConfirmRect)
                    } else null
                }
                else -> {
                    val bossNext = labyrinthBossSettlementNextButtonRect(
                        pageState = pageState,
                        combatContext = combatContext,
                        nextButtonMatch = result.anchorMatches[EntryAnchorId.BATTLE_RESULT_NEXT_BUTTON],
                        bossSummaryNextButtonMatch = result.anchorMatches[EntryAnchorId.BATTLE_RESULT_BOSS_SUMMARY_NEXT_BUTTON],
                    )
                    if (bossNext != null || finalAnimationActive && finalAnimationPage) planSettlement(bossNext) else null
                }
            }

            LabyrinthEntryPageState.EVENT_ANIMATION -> when {
                labyrinthHasBattleControls(result) -> null
                characterAcquisitionActive ->
                    LabyrinthPostEntryTapPlan(
                        LabyrinthPostEntryActionKind.ADVANCE_CHARACTER_ACQUISITION,
                        "推进角色获得动画",
                        LabyrinthFallbackTap.CENTER.rect(frameWidth, frameHeight),
                    )
                else -> LabyrinthPostEntryTapPlan(
                    LabyrinthPostEntryActionKind.ADVANCE_EVENT_ANIMATION,
                    "推进事件动画",
                    anchorRect(result, EntryAnchorId.EVENT_ANIMATION_SKIP)
                        ?: LabyrinthFallbackTap.CENTER.rect(frameWidth, frameHeight),
                )
            }

            LabyrinthEntryPageState.RUN_CLEAR_CONGRATULATIONS,
            LabyrinthEntryPageState.RUN_CLEAR_CHARACTER_SUMMARY,
            LabyrinthEntryPageState.RUN_CLEAR_REWARD_ANIMATION,
            LabyrinthEntryPageState.RUN_CLEAR_CHEST_ANIMATION,
            LabyrinthEntryPageState.RUN_CLEAR_CHEST_RESULT,
            -> if (finalAnimationActive && finalAnimationPage) planSettlement() else null

            LabyrinthEntryPageState.RUN_CLEAR_RESULT -> planSettlement()

            LabyrinthEntryPageState.LINK_CHOICE ->
                rewardTail.selectLinkChoice(result.linkChoiceSelection)?.let { choice ->
                    LabyrinthPostEntryTapPlan(
                        LabyrinthPostEntryActionKind.SELECT_LINK_IMPRINT,
                        "选择连结印记：${choice.element.label}",
                        choice.selectionButtonRect,
                    )
                }

            LabyrinthEntryPageState.RELIC_CHOICE -> {
                if (relicChoiceCommitted &&
                    !labyrinthSelectionCommitExpired(relicChoiceCommittedAt, timestampMillis)
                ) {
                    null
                } else if (relicChoiceCommitted &&
                    relicChoiceCommitAttempts >= MAX_SELECTION_COMMIT_ATTEMPTS
                ) {
                    finishFromPlanner(
                        sessionId,
                        "遗物选择已点击${relicChoiceCommitAttempts}次仍停留在遗物页；停止以免反复空点",
                    )
                    null
                } else {
                    if (relicChoiceCommitted) {
                        // The tap was sent and the page never moved on. The latch used to clear
                        // only on a page change, and the page was the thing that never changed, so
                        // the run sat until the page-stall watchdog ended it (2026-10-12 bundles:
                        // 120 s on one RELIC_CHOICE page with actionCount frozen). Re-arm and retry
                        // now that the tap is provably lost.
                        relicChoiceCommitted = false
                        relicChoiceCommittedAt = Long.MIN_VALUE
                        relicChoiceCommitAttempts++
                        relicStackLedger.cancel(pendingRelicSelection?.relicId)
                        pendingRelicSelection = null
                        nodeLog("relic-choice-retry attempts=$relicChoiceCommitAttempts", warning = true)
                    }
                    currentRelicChoice(result)?.let { decision ->
                        publishRelicPlanningDecision(decision)
                        if (!relicIdentityGate.confirmed(decision.choice)) return@let null
                        val mark = LabyrinthRelicMark.fromLabel(decision.choice.attribute)
                        val cardConfirmed = decision.choice.currentMarkStacks != null &&
                            decision.choice.currentMarkStacksConfirmations >= 2 &&
                            decision.choice.currentMarkStacksCapturedAtMillis > relicEvidenceAfterMillis &&
                            relicMarkStackCalibration[mark] == decision.choice.currentMarkStacks
                        if (!cardConfirmed && relicIdentityGate.calibrationGraceOpen(timestampMillis)) return@let null
                        if (pendingRelicSelection?.relicId != decision.choice.relicId) relicStackLedger.cancel(pendingRelicSelection?.relicId)
                        if (!prepareRelicAcquisition(decision.choice)) return@let null
                        if (decision.phase != LabyrinthRelicChoicePhase.BUILD_BASELINE) {
                            relicFocusMark = decision.focusMark
                        }
                        pendingRelicSelection = decision.choice
                        LabyrinthPostEntryTapPlan(
                            LabyrinthPostEntryActionKind.SELECT_RELIC,
                            "选择遗物：${decision.choice.displayName}；${decision.reason}",
                            decision.choice.selectionButtonRect,
                        )
                    }
                }
            }

            LabyrinthEntryPageState.EVENT_CHOICE -> if (
                timestampMillis <= eventOcrSubmittedAt ||
                (eventChoiceCommitted && !labyrinthEventChoiceCommitExpired(eventChoiceCommittedAt, timestampMillis))
            ) {
                null
            } else if (
                eventChoiceCommitted &&
                eventChoiceCommitAttempts >= maxOf(
                    MAX_EVENT_CHOICE_COMMIT_ATTEMPTS,
                    (result.eventChoiceSelection?.event?.choices?.size ?: 0) + 1,
                )
            ) {
                pauseForManualTakeover(sessionId, "点击事件选项后页面没有变化，请手动完成本次选择")
                return
            } else if (eventChoiceCommitted && result.eventChoiceSelection?.let { it.trusted && it.stableFrames >= 2 } != true) {
                null
            } else {
                // A committed tap that the game ignored used to latch this page forever: the flag
                // only cleared on a page change, and the page never changed. The run then sat on
                // "事件推荐已生成，等待按钮稳定" — a message that describes waiting for a button,
                // while the truth was that the tap had already been sent and lost (2026-09-20
                // bundle 133934: 323 s on one EVENT_CHOICE page, actionCount frozen at 271).
                if (eventChoiceCommitted) {
                    nodeLog("event-choice-retry elapsedMillis=${timestampMillis - eventChoiceCommittedAt} " +
                        "choiceId=$eventChoiceCommittedChoiceId attempts=$eventChoiceCommitAttempts " +
                        "event=${result.eventChoiceSelection?.event?.id} " +
                        "ocr=${result.eventOcrDiagnostics?.status} cache=${result.eventOcrDiagnostics?.cache?.status}")
                    eventChoiceCommitted = false
                    eventChoiceCommitAttempts++
                    // The tap landed and the page did not move on. That option is gated -- the
                    // usual reason is a price the current alpha-coin balance cannot meet, which
                    // no pixel on the button reveals. Retire it and let the next-best option run.
                    pendingLedgerChoice = null
                    eventChoiceCommittedChoiceId?.let { rejected ->
                        eventChoiceRejectedIds += rejected
                        eventDomain.refused(rejected)
                        nodeLog("event-choice-refused id=$rejected rejected=$eventChoiceRejectedIds", warning = true)
                    }
                    eventChoiceCommittedChoiceId = null
                    invalidateEventPermission("event_refused")
                    refreshEventChoiceDecision(sessionId, result)
                }
                when (val decision = _state.value.eventChoiceDecision) {
                    is LabyrinthEventChoiceDecision.Select -> if (
                        decision.actionSafe &&
                            decision.choiceId !in eventChoiceRejectedIds
                    ) {
                        catalogEventTapPlan(sessionId, decision, timestampMillis)
                    } else {
                        null
                    }
                    is LabyrinthEventChoiceDecision.Wait -> null
                    null -> labyrinthSingleChoiceEventButtonRect(
                        result, eventCustomizationEnabled = eventCustomizationEnabledSnapshot,
                    )?.let { rect ->
                        nodeLog("event-choice-fallback source=SINGLE_CHOICE_ANCHORS rect=$rect " +
                            "layoutCount=${result.eventOcrDiagnostics?.completeLayoutCount} " +
                            "ocr=${result.eventOcrDiagnostics?.status} " +
                            "cache=${result.eventOcrDiagnostics?.cache?.status} rejected=$eventChoiceRejectedIds")
                        LabyrinthPostEntryTapPlan(
                            LabyrinthPostEntryActionKind.SELECT_EVENT,
                            "选择事件：唯一选项（单选事件结构确认）",
                            rect,
                        )
                    }
                }
            }

            LabyrinthEntryPageState.SHOP,
            LabyrinthEntryPageState.SHOP_PURCHASE_CONFIRMATION,
            LabyrinthEntryPageState.SHOP_PURCHASE_COMPLETE,
            LabyrinthEntryPageState.SHOP_EXIT_CONFIRMATION,
            -> {
                val planned = planShopTap(result, frameWidth, frameHeight, timestampMillis)
                val decision = planned.decision
                if (decision is KernelDecision.FinishRun) {
                    kernelRouteCause = planned.decisionEvent
                    finishFromPlanner(sessionId, decision.reason, stopImmediately = true)
                    return
                }
                shopPlan = planned
                shopWaitReason = planned.waitReason
                when (planned.tapPlan?.kind) {
                    LabyrinthPostEntryActionKind.SHOP_BUY_IMPRINT -> {
                        plannedShopImprintIsChoice = shopDomain.choiceImprintRolePending
                        plannedShopImprintIsFestival = (shopDomain.displayedDecision(result) as? LabyrinthShopDecision.BuyRoleImprint)?.princessFestival
                            ?: result.shopObservation?.items.orEmpty().any {
                                it.roleImprintLabel == shopDomain.plannedRoleImprintLabel && it.isPrincessFestivalImprint()
                            }
                    }
                    LabyrinthPostEntryActionKind.SHOP_BUY_RELIC,
                    LabyrinthPostEntryActionKind.SHOP_REFRESH,
                    LabyrinthPostEntryActionKind.SHOP_CLOSE -> {
                        plannedShopImprintIsChoice = null
                        plannedShopImprintIsFestival = null
                    }
                    else -> Unit
                }
                planned.tapPlan
            }

            LabyrinthEntryPageState.BATTLE_TEAM_SELECTION -> null

            LabyrinthEntryPageState.BATTLE_FAILED ->
                result.battleFailure?.let { failure ->
                    // Both layouts tap the same lower-right button; only the kind and its
                    // accounting differ.
                    labyrinthBattleFailureTapPlan(failure, pendingSingleBossFallbackToMulti)
                }

            LabyrinthEntryPageState.BATTLE_CHALLENGE ->
                if (
                    labyrinthBattleChallengeCanAutoStart(
                        combatContext = combatContext,
                        challengeDifficultyResolved = result.exEncounter?.challengeDifficultyResolved == true,
                        extremeChallenge = result.exEncounter?.extremeChallenge == true,
                        exEncounterResolved = exEncounter.strategy != null,
                        exGuideFallbackApproved = exEncounter.fallbackApproved,
                    )
                ) {
                    LabyrinthPostEntryTapPlan(
                        LabyrinthPostEntryActionKind.BATTLE_START_CHALLENGE,
                        "发起挑战",
                        anchorRect(result, EntryAnchorId.BATTLE_CHALLENGE_BUTTON)
                            ?: LabyrinthFallbackTap.CHALLENGE_START.rect(frameWidth, frameHeight),
                    )
                } else {
                    null
                }

            LabyrinthEntryPageState.BATTLE_RESULT -> {
                recordBattleVictory(timestampMillis, combatContext?.kind)
                LabyrinthPostEntryTapPlan(
                    LabyrinthPostEntryActionKind.BATTLE_RESULT_NEXT,
                    "战斗结算：下一步",
                    anchorRect(result, EntryAnchorId.BATTLE_RESULT_NEXT_BUTTON)
                        ?: LabyrinthFallbackTap.BOTTOM_RIGHT.rect(frameWidth, frameHeight),
                )
            }

            LabyrinthEntryPageState.BATTLE_IN_PROGRESS,
            LabyrinthEntryPageState.NODE_SELECTION,
            -> null

            else -> null
        }
        if (plan == null) {
            traceReject("no-plan:${pageState.name}")
            if (activeSessionId == sessionId && postEntryStableFrames >= POST_ENTRY_STABLE_FRAMES) {
                val message = when (pageState) {
                    LabyrinthEntryPageState.BATTLE_IN_PROGRESS ->
                        "战斗中，等待结算"
                    LabyrinthEntryPageState.BATTLE_FAILED ->
                        "战斗失败页已识别，等待安全重试条件"
                    LabyrinthEntryPageState.BATTLE_CHALLENGE ->
                        when {
                            combatContext?.kind == LabyrinthCombatKind.EX || result.exEncounter?.extremeChallenge == true ->
                                "EX挑战页：等待具体遭遇攻略识别完成，禁止直接进入编组"
                            result.exEncounter?.challengeDifficultyResolved != true ->
                                "挑战页：等待确认普通/极难，禁止盲目挑战"
                            else -> "挑战页已确认，等待安全挑战条件"
                        }
                    LabyrinthEntryPageState.SHOP ->
                        shopWaitReason ?: "商店策略等待商品识别稳定"
                    LabyrinthEntryPageState.SHOP_PURCHASE_CONFIRMATION,
                    LabyrinthEntryPageState.SHOP_PURCHASE_COMPLETE,
                    LabyrinthEntryPageState.SHOP_EXIT_CONFIRMATION,
                    -> shopWaitReason ?: "商店购买弹窗等待安全条件"
                    LabyrinthEntryPageState.EVENT_CHOICE ->
                        when (val decision = _state.value.eventChoiceDecision) {
                            is LabyrinthEventChoiceDecision.Select ->
                                decision.safetyNote ?: "事件推荐已生成，等待按钮稳定"
                            is LabyrinthEventChoiceDecision.Wait -> decision.reason
                            null -> "事件选项已识别，等待OCR语义决策"
                        }
                    LabyrinthEntryPageState.UNKNOWN ->
                        when {
                            roleRewardBatchActive && !roleRewardJoinedSequenceStarted ->
                                "角色奖励批次选择过渡中；等待下一次三选一，不执行盲点"
                            finalAnimationActive -> "最终结算动画中，程序会在有限次数内推进"
                            else -> "未知页面，自动点击已暂停；等待页面识别恢复"
                        }
                    LabyrinthEntryPageState.RUN_CLEAR_RESULT,
                    LabyrinthEntryPageState.RUN_CLEAR_CONGRATULATIONS,
                    LabyrinthEntryPageState.RUN_CLEAR_CHARACTER_SUMMARY,
                    LabyrinthEntryPageState.RUN_CLEAR_REWARD_ANIMATION,
                    LabyrinthEntryPageState.RUN_CLEAR_CHEST_ANIMATION,
                    LabyrinthEntryPageState.RUN_CLEAR_CHEST_RESULT,
                    -> "${pageState.name}：暂不自动处理（结算阶段 ${postBossStage.name}，已尝试 $postEntryAttempts 次）"
                    else -> roleRewardWaitReason
                        ?: manualInputMessage
                        ?: "${pageState.name}：暂不自动处理，等待画面推进"
                }
                _state.value = _state.value.copy(message = message)
                if (shopPlan != null) overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                if (notePostEntryStall(sessionId, pageState, clock(), message)) return
            }
            // Publish the wait first. A completed swipe then owns the last message and resets the stall timer.
            shopPlan?.scanStep?.let { step ->
                consumeShopScanStep(step, requireNotNull(result.shopObservation), sessionId, frameWidth, frameHeight)
            }
            return
        }
        val (kind, label, rect) = plan
        if (rect.left + rect.width > frameWidth || rect.top + rect.height > frameHeight) {
            traceReject("target-outside-frame:$label")
            return
        }
        val roleRewardTap = kind == LabyrinthPostEntryActionKind.SELECT_ROLE_REWARD
        val relicPurchaseTap = kind == LabyrinthPostEntryActionKind.SHOP_BUY_RELIC ||
            kind == LabyrinthPostEntryActionKind.SHOP_CONFIRM_RELIC
        val imprintPurchaseTap = kind == LabyrinthPostEntryActionKind.SHOP_BUY_IMPRINT ||
            kind == LabyrinthPostEntryActionKind.SHOP_CONFIRM_IMPRINT
        executePostEntryPlan(
            sessionId = sessionId,
            kind = kind,
            label = label,
            rect = rect,
            timestampMillis = timestampMillis,
            roleRewardSelectionSignature = if (roleRewardTap) roleRewardSelectionSignature else null,
            roleRewardSelectedCharacterId = if (roleRewardTap) {
                (_state.value.roleRewardChoiceDecision as? LabyrinthRoleRewardChoiceDecision.Select)?.characterId
            } else {
                null
            },
            shopPurchaseRelicId = if (relicPurchaseTap) plannedShopPurchaseRelicId else null,
            shopPurchaseRoleImprintLabel = if (imprintPurchaseTap) shopDomain.plannedRoleImprintLabel else null,
            eventPermit = plan.eventPermit,
            expectedEventChoiceId = plan.eventChoiceId,
            shopPlan = shopPlan,
            settlementPlan = settlementPlan,
        )
    }

    /**
     * 编组页帧的入口：先看一眼特别装备流程是否在等着让帧，再交给编组/开战规划，最后给本页记账。
     *
     * 这个页面在 [handlePostEntryPage] 里直接 return，通用的 120 秒停滞看门狗对它永远不可达
     * （见 [LabyrinthPostEntryTapPlan] 里 BATTLE_TEAM_SELECTION 的显式 null），所以「同一句消息、
     * 一帧都没有派发动作」的停滞必须在这里自己收尾，否则就是静默无限等待。
     */
    private fun handleBattleTeamSelectionExecution(
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
        frameWidth: Int,
        frameHeight: Int,
        timestampMillis: Long,
    ) {
        if (activeSessionId != sessionId) return
        battleTeamActionStopReason?.let {
            finishFromPlanner(sessionId, it)
            return
        }
        if (!actionInFlight.get()) observeBattleTeamMembership(result.battleTeamSelection, timestampMillis)
        if (battleTeamPageStallSince == Long.MIN_VALUE) battleTeamPageStallSince = timestampMillis
        if (timestampMillis - battleTeamPageStallSince >= POST_ENTRY_STALL_TIMEOUT_MILLIS) {
            stopStalledBattleTeam(sessionId,
                "队伍编组页连续${(timestampMillis - battleTeamPageStallSince) / 1000}秒没有确认成员变化或切队；" +
                    "${_state.value.battleTeamSelectionPlan?.blockedReason ?: _state.value.message}")
            return
        }
        if (actionInFlight.get()) return
        if (pendingBattleCharacterToggle != null) {
            if (result.battleTeamSelection?.recognitionState != LabyrinthBattleTeamRecognitionState.STABLE ||
                waitForBattleCharacterToggle(sessionId, timestampMillis)) return
        }
        planBattleTeamSelectionFrame(sessionId, result, frameWidth, frameHeight, timestampMillis)
    }

    private fun LabyrinthBattleTeamObservation.trustedSelectedIds() = selectedCharacters.mapNotNull { match ->
        match.characterId?.takeIf { match.trusted && match.confidence >= LABYRINTH_BATTLE_CHARACTER_SAFE_CONFIDENCE }
            ?.let(::canonicalLabyrinthRoleId)
    }.toSet()

    private fun observeBattleTeamMembership(observation: LabyrinthBattleTeamObservation?, timestampMillis: Long) {
        if (observation?.recognitionState != LabyrinthBattleTeamRecognitionState.STABLE) return
        if (combatContext?.kind == LabyrinthCombatKind.BOSS && observation.bossTeamIndex == null) return
        val pending = pendingBattleCharacterToggle
        if (pending != null && timestampMillis <= pending.executedAt) return

        val members = observation.selectedCharacters
        val knownIds = observation.trustedSelectedIds()
        val ids = knownIds.takeIf { it.size == members.size }
        val previous = battleTeamMembership
        battleTeamMembership = BattleTeamMembership(observation.bossTeamIndex, members.size, ids)
        if (previous != null && previous.bossTeamIndex != observation.bossTeamIndex) {
            battleCharacterToggleAttempts.clear()
            unexpectedBattleCharacterIds.clear()
            pendingBattleCharacterToggle = null
            battleTeamPageStallSince = timestampMillis
            return
        }

        val step = pending?.step ?: return
        val targetId = step.targetCharacterId
        val confirmed = when (step.kind) {
            LabyrinthBattleTeamExecutionKind.SELECT_CHARACTER -> {
                pending.membershipBefore?.ids?.let { before ->
                    knownIds.filterTo(unexpectedBattleCharacterIds) { it != targetId && it !in before }
                }
                targetId != null && targetId in knownIds
            }
            LabyrinthBattleTeamExecutionKind.DESELECT_CHARACTER -> targetId != null && ids != null && targetId !in ids
            LabyrinthBattleTeamExecutionKind.RESET_BOSS_DESELECT_CHARACTER ->
                pending.membershipBefore?.let { members.size < it.count } == true
            else -> false
        }
        if (confirmed) {
            pendingBattleCharacterToggle = null
            battleCharacterToggleAttempts.remove(step.key)
            // Removing a member added by a misclick returns the team to where it was.
            val wasUnexpected = targetId != null && unexpectedBattleCharacterIds.remove(targetId)
            if (step.kind != LabyrinthBattleTeamExecutionKind.DESELECT_CHARACTER || !wasUnexpected) {
                battleTeamPageStallSince = timestampMillis
            }
        }
    }

    private fun waitForBattleCharacterToggle(sessionId: AutomationSessionId, timestampMillis: Long): Boolean {
        val pending = pendingBattleCharacterToggle ?: return false
        if (timestampMillis <= pending.executedAt ||
            timestampMillis - pending.executedAt < BATTLE_TEAM_CHARACTER_FEEDBACK_TIMEOUT_MILLIS) return true
        pendingBattleCharacterToggle = null
        val step = pending.step
        val attempts = (battleCharacterToggleAttempts[step.key] ?: 0) + 1
        battleCharacterToggleAttempts[step.key] = attempts
        if (attempts < MAX_BATTLE_TEAM_STEP_ATTEMPTS) return false
        val id = step.targetCharacterId
        val reason = "队伍编组连续${attempts}次未确认成员变化（${step.label}）"
        if (id == null || step.kind == LabyrinthBattleTeamExecutionKind.DESELECT_CHARACTER) {
            stopStalledBattleTeam(sessionId, reason)
        } else {
            unresponsiveTeamCharacterIds += id
            lastBattleTeamRecommendationKey = null
            lastBattleTeamRecommendationLog = null
            lastBattleTeamSelectionPlanLog = null
            resetBattleTeamExecutionTracking()
            if (balancedMode) battlePlanning.invalidate()
            _state.value = _state.value.copy(battleTeamRecommendation = null, battleTeamSelectionPlan = null,
                battleTeamRecommendationUnavailableReason = null, message = "$reason；已将角色标记为本队不可用并重新规划")
            nodeLog("battle-team-toggle-unconfirmed character=$id attempts=$attempts", warning = true)
        }
        return true
    }

    private fun stopStalledBattleTeam(sessionId: AutomationSessionId, reason: String) {
        if (combatContext?.kind != LabyrinthCombatKind.BOSS) {
            pauseForManualTakeover(sessionId, reason)
            return
        }
        val message = "$reason；已停止并保留编组页"
        battleTeamActionStopReason = message
        finishFromPlanner(sessionId, message)
    }

    private fun planBattleTeamSelectionFrame(
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
        frameWidth: Int,
        frameHeight: Int,
        timestampMillis: Long,
    ) {
        if (actionInFlight.get() || activeSessionId != sessionId || pendingBattleTeamAction != null) return
        val observation = result.battleTeamSelection ?: return

        var preparationStep: LabyrinthBattleTeamExecutionStep? = null
        if (observation.bossTeamIndex != null && combatContext?.kind == LabyrinthCombatKind.BOSS) {
            if (bossEditorPreparationStage == LabyrinthBossEditorPreparationStage.INACTIVE) {
                // Also recovers a session that entered an already-open Boss editor directly.
                clearPlannedBossModelTeams()
                bossEditorPreparationStage = LabyrinthBossEditorPreparationStage.TEAM_1
                bossEditorBlocked = false
                pendingBossTeamAdvance = null
            }
            if (bossEditorPreparationStage != LabyrinthBossEditorPreparationStage.COMPLETE) {
                val preparation = labyrinthBossEditorPreparationDecision(
                    observation = observation,
                    stage = bossEditorPreparationStage,
                )
                bossEditorPreparationStage = preparation.stage
                if (preparation.stage == LabyrinthBossEditorPreparationStage.COMPLETE) {
                    clearPlannedBossModelTeams()
                    bossEditorTeamIndex = 1
                    bossEditorBlocked = false
                    pendingBossTeamAdvance = null
                    confirmedBossTabs.clear()
                    preparedBossFirstTeamIds = emptyList()
                    bossMultiTeamTargetCount = null
                    synchronized(committedBattleCharacterIds) { committedBattleCharacterIds.clear() }
                    synchronized(currentBattleTeamSignatures) { currentBattleTeamSignatures.clear() }
                    combatContext = (combatContext ?: LabyrinthCombatContext(LabyrinthCombatKind.BOSS))
                        .copy(kind = LabyrinthCombatKind.BOSS, teamIndex = 1)
                    lastBattleTeamRecommendationKey = null
                    lastBattleTeamRecommendationLog = null
                    lastBattleTeamSelectionPlanLog = null
                    resetBattleTeamExecutionTracking()
                    _state.value = _state.value.copy(
                        combatContext = combatContext,
                        battleTeamRecommendation = null,
                        battleTeamSelectionPlan = null,
                        battleTeamRecommendationUnavailableReason = null,
                        message = "Boss编组预处理完成：三队已清空并返回队伍1；开始扫描并生成新阵容",
                    )
                    return
                }
                preparationStep = preparation.step
                if (preparationStep == null) {
                    _state.value = _state.value.copy(message = "Boss编组预处理：等待队伍页与当前成员稳定识别")
                    return
                }
            }
        }

        if (preparationStep == null && observation.bossTeamIndex != null && bossEditorBlocked) {
            // A missed/ambiguous tab transition must never reuse another team's recommendation,
            // but stopping here permanently makes the automation unrecoverable. Re-enter the
            // existing Boss editor preparation flow instead: it clears all three tabs and returns
            // to team 1 before any new recommendation is allowed to execute.
            clearPlannedBossModelTeams()
            bossEditorPreparationStage = LabyrinthBossEditorPreparationStage.TEAM_1
            bossEditorTeamIndex = observation.bossTeamIndex
            bossEditorBlocked = false
            pendingBossTeamAdvance = null
            confirmedBossTabs.clear()
            preparedBossFirstTeamIds = emptyList()
            bossMultiTeamTargetCount = null
            synchronized(committedBattleCharacterIds) { committedBattleCharacterIds.clear() }
            synchronized(currentBattleTeamSignatures) { currentBattleTeamSignatures.clear() }
            combatContext = (combatContext ?: LabyrinthCombatContext(LabyrinthCombatKind.BOSS))
                .copy(kind = LabyrinthCombatKind.BOSS, teamIndex = observation.bossTeamIndex)
            lastBattleTeamRecommendationKey = null
            lastBattleTeamRecommendationLog = null
            lastBattleTeamSelectionPlanLog = null
            resetBattleTeamExecutionTracking()
            _state.value = _state.value.copy(
                combatContext = combatContext,
                battleTeamRecommendation = null,
                battleTeamSelectionPlan = null,
                battleTeamRecommendationUnavailableReason = null,
                message = "Boss切队记录不完整；已自动进入重同步，将清空三队并返回队伍1重新编组",
            )
            return
        }
        val exhaustedReason = battleFormationExhaustedReason
        if (preparationStep == null && unavailableBattleCharacterIds.isNotEmpty()) {
            val unavailableReason = exhaustedReason ?: _state.value.battleTeamRecommendationUnavailableReason
                ?.takeIf { lastBattleTeamRecommendationKey != null }
            if (unavailableReason != null) {
                stopStalledBattleTeam(sessionId, "本场编组排除无法选择的角色后没有替代阵容" +
                    "（${unavailableBattleCharacterIds.joinToString("、")}）：$unavailableReason")
                return
            }
        }
        if (exhaustedReason != null && preparationStep == null) {
            if (!publishCurrentNormalTeamHold(sessionId, observation)) {
                if (observation.recognitionState != LabyrinthBattleTeamRecognitionState.STABLE ||
                    observation.selectedCharacters.any { it.characterId == null ||
                        it.confidence < LABYRINTH_BATTLE_CHARACTER_SAFE_CONFIDENCE }) return
                when (labyrinthExhaustedFormationAction(
                    battleStrategySettingsSnapshot.effectiveFrontlineSurvivalMode,
                    LabyrinthBattleFormationFailure.EXHAUSTED_AFTER_STABLE,
                    rerollAfterThreeBattleFailures, _state.value.dryRun,
                )) {
                    LabyrinthExhaustedFormationAction.REROLL -> {
                        finishFromPlannerAndRequestReroll(
                            sessionId, "非常激进已临时按稳定重新推荐，仍无新的可用阵容；" + exhaustedReason,
                        )
                        return
                    }
                    LabyrinthExhaustedFormationAction.PROMPT -> {
                        pendingTerminalOutcome = LabyrinthRunTerminalOutcome.FAILED_MAX_RETRY
                        finishFromPlanner(
                            sessionId, "稳定仍无新的可用阵容，未允许自动重刷，请手动处理；" + exhaustedReason,
                        )
                        return
                    }
                    LabyrinthExhaustedFormationAction.NONE -> Unit
                }
            }
        }
        // 「特别装备」闸门：Boss 预处理完成之后、产出任何编组执行步（含三条路径各自的 START_BATTLE）
        // 之前。本轮没结束时这一帧由特别装备流程接管并 return，于是下面三个调用点都无法产出动作；
        // 本轮结束（成功 / 未变更 / 超限放弃）或不适用时返回 false，原有编组/开战路径逐字继续。
        if (handleSpecialEquipmentFlowFrame(sessionId, result, timestampMillis)) return
        if (specialEquipmentModalCloseSettlePending) {
            // 特别装备弹窗刚关闭：这一帧只让给关闭动画，不派发任何编组/开战点击。紧跟在闸门之后、
            // 在产出任何执行步之前消费，且只让一帧。
            specialEquipmentModalCloseSettlePending = false
            return
        }
        val step = (preparationStep ?: if (
            bossTeamMode == LabyrinthBossTeamMode.MULTI_TEAM &&
            bossMultiTeamTargetCount != null &&
            bossMultiTeamTargetCount!! < 3 &&
            (observation.bossTeamIndex ?: 1) > bossMultiTeamTargetCount!!
        ) {
            labyrinthBossPartialMultiTeamExecutionStep(
                observation = observation,
                completedTeamCount = bossMultiTeamTargetCount!!,
                startButtonRect = anchorRect(result, EntryAnchorId.BATTLE_TEAM_START_BUTTON),
            ).also { next ->
                if (next == null) {
                    _state.value = _state.value.copy(message = when {
                        observation.recognitionState != com.landosol.toolbox.labyrinth.vision.LabyrinthBattleTeamRecognitionState.STABLE ->
                            "Boss空队切换后等待画面稳定"
                        observation.selectedCharacters.isNotEmpty() ->
                            "Boss计划仅使用${bossMultiTeamTargetCount}队，但第${observation.bossTeamIndex}队并非空队；停止自动点击"
                        else -> "Boss已完成${bossMultiTeamTargetCount}队安全编组；等待空队页与开始按钮"
                    })
                }
            }
        } else if (
            bossTeamMode == LabyrinthBossTeamMode.SINGLE_TEAM &&
            preparedBossFirstTeamIds.isNotEmpty()
        ) {
            labyrinthBossSingleTeamExecutionStep(
                observation,
                preparedBossFirstTeamIds,
                anchorRect(result, EntryAnchorId.BATTLE_TEAM_START_BUTTON),
            ).also { next ->
                if (next == null) {
                    _state.value = _state.value.copy(message = when {
                        observation.recognitionState != com.landosol.toolbox.labyrinth.vision.LabyrinthBattleTeamRecognitionState.STABLE ->
                            "Boss切队后等待画面稳定"
                        observation.selectedCharacters.isNotEmpty() ->
                            "Boss单队首战阻塞：第${observation.bossTeamIndex}队并非空队，请核对后从队伍1重新启动"
                        else -> "Boss第一队已确认；等待可靠识别当前队伍页及战斗开始按钮"
                    })
                }
            }
        } else {
            val recommendation = _state.value.battleTeamRecommendation
            if (recommendation == null && _state.value.battleTeamSelectionPlan?.holdCurrentTeam != true) {
                val unavailable = _state.value.battleTeamRecommendationUnavailableReason
                if (
                    unavailable != null &&
                    pendingBattleTeamAction == null &&
                    !bossSwitchRecoveryPending &&
                    lastBattleTeamRecommendationKey != null &&
                    postEntryStableFrames >= POST_ENTRY_STABLE_FRAMES
                ) {
                    val kindLabel = combatContext?.kind?.let(::labyrinthBattleKindLabel) ?: "当前战斗"
                    if (battleRetryCount == 0 && isEventEncounter()) {
                        pauseForManualTakeover(sessionId, "${kindLabel}无法继续自动编组：$unavailable")
                        return
                    }
                    val singleBossFallbackOwnsFailurePolicy =
                        combatContext?.kind == LabyrinthCombatKind.BOSS &&
                            bossTeamMode == LabyrinthBossTeamMode.SINGLE_TEAM &&
                            singleBossFallbackToMultiAfterThreeFailures
                    if (
                        currentRunId != null ||
                        (battleRetryCount > 0 && !singleBossFallbackOwnsFailurePolicy && rerollAfterThreeBattleFailures)
                    ) {
                        finishFromPlannerAndRequestReroll(
                            sessionId,
                            "${kindLabel}无法继续自动编组（$unavailable）；本局按失败结束",
                        )
                    } else {
                        finishFromPlanner(
                            sessionId,
                            "${kindLabel}无法继续自动编组：$unavailable；已停止并保留编组页",
                        )
                    }
                }
                return
            }
            val plan = _state.value.battleTeamSelectionPlan ?: return
            if (!plan.isStillValid(sessionId, recommendation, observation,
                    activeAccountBlockPolicy.blockedCharacterIds, activeAccountBlockPolicy.revision)) return
            val search = battleRosterSearch.observe(sessionId, observation, plan.recommendedIds, timestampMillis)
            var rosterRecoveryStep: LabyrinthBattleTeamExecutionStep? = null
            if (plan.scrollRequired) {
                when (search) {
                    LabyrinthBattleRosterSearchDecision.WAIT_FOR_SETTLE -> {
                        _state.value = _state.value.copy(message = "角色列表滑动后等待越界回弹并重新稳定")
                        return
                    }
                    LabyrinthBattleRosterSearchDecision.EXHAUSTED -> {
                        val missing = plan.notCurrentlyVisibleIds.joinToString("、") {
                            plan.recommendedNames[it] ?: plan.currentlySelectedNames[it] ?: it
                        }
                        battleRosterSearch.reset()
                        battleTeamScrollActions = 0
                        // Walk the missing roles' attribute tabs first (usually one or two rows,
                        // so no multi-row ambiguity), then 全部 as the last resort. Each tab is
                        // scanned to the end at most once per recommendation; the set is keyed to
                        // the recommendation in refreshBattleTeamSelectionPlan.
                        exhaustedBattleRosterFilters += observation.currentFilter
                        val recoveryStep = labyrinthBattleRosterFilterRecoveryStep(
                            plan = plan,
                            observation = observation,
                            exhaustedFilters = exhaustedBattleRosterFilters,
                        )
                        if (recoveryStep != null) {
                            rosterRecoveryStep = recoveryStep
                        } else {
                            // Every candidate tab, 全部 included, was scanned end to end and the
                            // roles are simply not in this editor. Clearing the exhausted set here
                            // used to restart the identical sweep on the next frame (8 full
                            // 火→光→全部 cycles, 66 swipes in the 2026-09-15 20:58 bundle). Keep
                            // the set, exclude missing roles for this battle so the next
                            // recommendation is built from characters that actually exist, and
                            // let the plan be rebuilt from that.
                            val scanned = exhaustedBattleRosterFilters.joinToString("、") { it.label }
                            val unfindable = plan.notCurrentlyVisibleIds.toSet()
                            resetBattleTeamExecutionTracking()
                            excludeUnfindableBattleCharacters(sessionId, unfindable, missing, scanned)
                            return
                        }
                    }
                    LabyrinthBattleRosterSearchDecision.UNAVAILABLE -> {
                        resetBattleTeamExecutionTracking()
                        _state.value = _state.value.copy(message = "角色列表反馈暂不可确认；保持编组页并重新建立扫描")
                        return
                    }
                    else -> Unit
                }
            }
            rosterRecoveryStep ?: labyrinthBattleTeamExecutionStep(
                plan = plan,
                sessionId = sessionId,
                recommendation = recommendation,
                observation = observation,
                startButtonRect = anchorRect(result, EntryAnchorId.BATTLE_TEAM_START_BUTTON),
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                currentBlockedCharacterIds = activeAccountBlockPolicy.blockedCharacterIds,
                currentBlockedPolicyRevision = activeAccountBlockPolicy.revision,
                scrollDirection = if (search == LabyrinthBattleRosterSearchDecision.TO_TOP)
                    LabyrinthBattleRosterScrollDirection.TO_TOP else LabyrinthBattleRosterScrollDirection.NEXT_PAGE,
            )
        }) ?: return

        if (step.key != lastBattleTeamExecutionKey) {
            lastBattleTeamExecutionKey = step.key
            battleTeamExecutionAttempts = 0
        }
        val maximumAttempts = when {
            step.kind == LabyrinthBattleTeamExecutionKind.SCROLL_CHARACTERS -> MAX_BATTLE_TEAM_SCROLL_ACTIONS
            else -> MAX_BATTLE_TEAM_STEP_ATTEMPTS
        }
        if (!step.kind.isCharacterToggle && battleTeamExecutionAttempts >= maximumAttempts) {
            resetBattleTeamExecutionTracking()
            lastBattleTeamSelectionPlanLog = null
            _state.value = _state.value.copy(
                battleTeamSelectionPlan = null,
                message = "自动编组动作反馈未确认：${step.label}；保持编组页并重新识别后规划",
            )
            return
        }
        if (step.kind == LabyrinthBattleTeamExecutionKind.SCROLL_CHARACTERS &&
            battleTeamScrollActions >= MAX_BATTLE_TEAM_SCROLL_ACTIONS
        ) {
            resetBattleTeamExecutionTracking()
            _state.value = _state.value.copy(message = "自动编组达到单轮滚动上限；保持编组页并重新从顶部扫描")
            return
        }
        if (lastBattleTeamActionAt != Long.MIN_VALUE &&
            timestampMillis - lastBattleTeamActionAt < BATTLE_TEAM_ACTION_INTERVAL_MILLIS
        ) {
            return
        }
        // 会话级节流：本路径自己的时间戳只在编组执行步之间有效，特别装备流程的点击不写它。
        // 两条流程之间必须看 [lastSessionActionAt]，否则「特别装备：取消」之后 0.76s 就会派发开战。
        if (!sessionActionIntervalElapsed(timestampMillis)) {
            traceReject("session-interval:${timestampMillis - lastSessionActionAt}")
            return
        }
        dispatchBattleTeamAction(sessionId, step, timestampMillis)
    }

    /**
     * 「编组页动作是否被画面收下」的签名：页面类型 + Boss 队伍页签。
     *
     * Boss 切换队伍时页面类型仍是编组页，只有页签变，所以签名必须带上页签；否则一次成功的「下一队」
     * 会被当成「点了没反应」。
     */
    private fun battleTeamEditorSignature(result: LabyrinthEntryFrameResult): String =
        result.observation.state.name + ":" + (result.battleTeamSelection?.bossTeamIndex ?: -1)

    /**
     * 本次战斗的关卡类型是否需要自动穿戴特别装备。
     *
     * 判定只读启动时抓取的设置快照（[specialEquipmentSettings]），并且直接调用设置层自己的
     * [LabyrinthStrategySettings.autoEquipsSpecialEquipment]——「自动穿戴 + 空集合」在那一层就已经
     * 是「不执行」，这里不再另写一套规则。`combatContext` 为空＝不知道类型 ⇒ 不执行。
     */
    private fun specialEquipmentAppliesToCurrentBattle(): Boolean {
        val kind = combatContext?.kind ?: return false
        return specialEquipmentSettings?.autoEquipsSpecialEquipment(kind) == true
    }

    /** 清掉本轮标记（离开编组页、页签更换、或本轮不适用时调用）。 */
    private fun resetSpecialEquipmentRound() {
        specialEquipmentFlowStage = LabyrinthSpecialEquipmentFlowStage.INACTIVE
        specialEquipmentStepAttempts = 0
        specialEquipmentStepStartedAt = Long.MIN_VALUE
        specialEquipmentAwayFrames = 0
        specialEquipmentPendingEscape = null
        specialEquipmentEscapeSpentStages.clear()
        specialEquipmentEscapeLastLayer = null
        specialEquipmentEscapeTaps = 0
        specialEquipmentStepLastDispatchAt = Long.MIN_VALUE
        specialEquipmentEscapeDeadline = Long.MIN_VALUE
        specialEquipmentDiagnostic = null
        specialEquipmentAbandoned = false
        specialEquipmentDialogObserved = false
        specialEquipmentModalCloseSettlePending = false
        specialEquipmentEquipEvidence = LabyrinthSpecialEquipmentEquipEvidenceStreak()
        specialEquipmentRoundBossTeamIndex = null
    }

    /**
     * 本轮特别装备是否正等着弹窗1/弹窗2 出现。
     *
     * 这几步里画面会被弹窗本身或它的显现动画占据；与这两个弹窗共用面板外观的「系列效果一览」持帧判定
     * 不能把这种帧拿走——拿走了流程只能干等下一帧，而弹窗的显现往往只持续一两帧。
     */
    private fun specialEquipmentAwaitsDialog(): Boolean = when (specialEquipmentFlowStage) {
        LabyrinthSpecialEquipmentFlowStage.AWAIT_MAIN_DIALOG,
        LabyrinthSpecialEquipmentFlowStage.AWAIT_AUTO_DIALOG,
        LabyrinthSpecialEquipmentFlowStage.AWAIT_SECOND_MAIN_DIALOG,
        -> true
        else -> false
    }

    /** 当前页签的队伍成员：每个槽位一个 `characterId`，未识别的槽位是 null。 */
    private fun currentTeamCharacterIds(result: LabyrinthEntryFrameResult): List<String?> =
        result.battleTeamSelection?.selectedCharacters.orEmpty().map { match -> match.characterId }

    /**
     * 这一帧是不是「Boss 多队模式编组页的一个队伍页签」。
     *
     * 只有这种页面上页签才代表一支独立的队伍：单队模式整段只跑一轮，普通/EX 的队伍页没有页签身份，
     * 两者都不受「页签更换即重新武装」的影响。
     */
    private fun onMultiTeamBossTab(result: LabyrinthEntryFrameResult): Boolean =
        combatContext?.kind == LabyrinthCombatKind.BOSS &&
            bossTeamMode == LabyrinthBossTeamMode.MULTI_TEAM &&
            result.battleTeamSelection?.bossTeamIndex != null

    /**
     * 本场普通关卡是否与上一场普通战斗的编组完全相同。
     *
     * 判据见 [labyrinthSpecialEquipmentTeamIsUnchanged]：数量相同、逐槽都识别出角色、角色集合相同。
     * EX / Boss 永不跳过；本次战斗类型不在勾选集合内时流程本来就不介入。
     */
    private fun specialEquipmentTeamIsUnchanged(result: LabyrinthEntryFrameResult): Boolean {
        if (combatContext?.kind != LabyrinthCombatKind.NORMAL) return false
        return labyrinthSpecialEquipmentTeamIsUnchanged(
            characterIds = currentTeamCharacterIds(result),
            previousSignature = lastNormalBattleTeamSignature,
        )
    }

    /** 只更新消息，避免每帧重建整个 state；消息本身也是停滞看门狗眼里的「进度」。 */
    private fun publishSpecialEquipmentMessage(message: String) {
        if (_state.value.message == message) return
        _state.value = _state.value.copy(message = message)
    }

    private fun specialEquipmentTapLabel(tap: LabyrinthSpecialEquipmentTap): String = when (tap) {
        LabyrinthSpecialEquipmentTap.ENTRY -> "特别装备：点击入口「特别装备」"
        LabyrinthSpecialEquipmentTap.AUTO_BUTTON -> "特别装备：点击「自动装备」"
        LabyrinthSpecialEquipmentTap.AUTO_CONFIRM -> "特别装备：点击弹窗2「确认」"
        LabyrinthSpecialEquipmentTap.EQUIP_CONFIRM -> "特别装备：点击「装备确定」"
        LabyrinthSpecialEquipmentTap.CANCEL -> "特别装备：点击「取消」"
    }

    /** 决策里的一次点击按按钮称呼（不含动作前缀，用来拼「等待后补发…」这类诊断消息）。 */
    private fun specialEquipmentTapName(tap: LabyrinthSpecialEquipmentTap): String = when (tap) {
        LabyrinthSpecialEquipmentTap.ENTRY -> "入口「特别装备」"
        LabyrinthSpecialEquipmentTap.AUTO_BUTTON -> "「自动装备」"
        LabyrinthSpecialEquipmentTap.AUTO_CONFIRM -> "弹窗2「确认」"
        LabyrinthSpecialEquipmentTap.EQUIP_CONFIRM -> "「装备确定」"
        LabyrinthSpecialEquipmentTap.CANCEL -> "「取消」"
    }

    /**
     * 「特别装备」本轮的执行钩子。返回 true 表示这一帧由本流程接管（已派发点击或正在等待），调用处
     * 必须立刻 return，**不得**再产出任何编组执行步——三条开始战斗路径都由这一点统一切断。
     *
     * 返回 false 的三种情况都保持既有行为不变：
     * 1. 本轮不适用（设置为「关闭」/ 本次战斗类型未勾选 / 不知道类型）；
     * 2. 已经稳定地离开编组页（顺带清掉本轮标记，下次进入编组页是新的一轮）；
     * 3. 本轮已经结束，而且编组页没有被弹窗挡住（放行开战）。
     */
    private fun handleSpecialEquipmentFlowFrame(
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
        timestampMillis: Long,
    ): Boolean {
        if (activeSessionId != sessionId) return false
        val observation = result.specialEquipment
        val pageState = result.observation.state
        val dialogOpen = observation?.stage != null
        val onTeamPage = pageState == LabyrinthEntryPageState.BATTLE_TEAM_SELECTION

        // 弹窗1/弹窗2 与 UNKNOWN 都不算离开编组页；只有**连续**若干帧落在别的页面才算「稳定
        // 地离开」。单帧即清标记是错的：弹窗关合动画、Boss 切队、结算过渡都会插进来一两帧误分类，
        // 那样会重新武装并在同一轮里再跑一遍。
        //
        // 这一支一律不吃帧（返回 false），UNKNOWN 也不例外。
        // 它位于下面决策调用的前面，吃帧就等于把这一帧从两个上限体系里摘出去——本流程自己的 8s/3 次
        // 上限根本走不到，而 2403-2408 的早返回又让 handlePostEntryPage（120s 停滞看门狗唯一推进的
        // 地方）看不到它 ⇒ 又变回无界等待。交还帧就够：**标记保留**本身已经满足
        // （UNKNOWN 不算离开、单帧不算离开），下一次看到真实页面再决定是否继续本轮。
        if (!onTeamPage && !dialogOpen) {
            specialEquipmentAwayFrames =
                if (pageState == LabyrinthEntryPageState.UNKNOWN) 0 else specialEquipmentAwayFrames + 1
            if (
                specialEquipmentAwayFrames >= SPECIAL_EQUIPMENT_LEAVE_STABLE_FRAMES &&
                specialEquipmentFlowStage != LabyrinthSpecialEquipmentFlowStage.INACTIVE
            ) {
                resetSpecialEquipmentRound()
            }
            return false
        }
        specialEquipmentAwayFrames = 0

        // 设置关闭、或本次战斗类型未勾选时完全不介入——零点击、不新增等待、不新增中间态。
        if (!specialEquipmentAppliesToCurrentBattle()) {
            if (specialEquipmentFlowStage != LabyrinthSpecialEquipmentFlowStage.INACTIVE) {
                resetSpecialEquipmentRound()
            }
            return false
        }

        // Boss 多队编组页的队伍标签切换**不是**同一轮：每个页签是一支独立的队伍，页签一变上一轮就
        // 作废——让当前页签走完自己的一整轮（入口 → 自动装备 → 弹窗2 确认 → 装备确定/取消），上一个
        // 页签的结束标记不再替它挡住穿戴。单队模式整段只跑一轮，页签不参与身份，行为不变。
        //
        // 只在上一轮**已经结束**（DONE）时才按页签重开：本轮还在走的时候被一帧误分类的页签打断，
        // 就会回到「重新武装并在同一轮里再跑一遍」的老问题；在走的轮次本来也有 8s/3 次上限兜底。
        val bossMultiTeamTab = onMultiTeamBossTab(result)
        val bossTeamIndex = result.battleTeamSelection?.bossTeamIndex
        if (
            bossMultiTeamTab &&
            specialEquipmentFlowStage == LabyrinthSpecialEquipmentFlowStage.DONE &&
            specialEquipmentRoundBossTeamIndex != null &&
            bossTeamIndex != specialEquipmentRoundBossTeamIndex
        ) {
            resetSpecialEquipmentRound()
        }

        // 武装：只在编组页且队伍页已稳定识别时武装一次。
        if (specialEquipmentFlowStage == LabyrinthSpecialEquipmentFlowStage.INACTIVE) {
            if (!onTeamPage) {
                // 没有在编组页武装过就不启动（例如用户手动打开了这个弹窗）：只留一条诊断消息。
                publishSpecialEquipmentMessage("特别装备：识别到弹窗，但本轮尚未在编组页武装，不自动点击")
                return false
            }
            if (
                result.battleTeamSelection?.recognitionState !=
                LabyrinthBattleTeamRecognitionState.STABLE
            ) {
                return false
            }
// **推荐阵容就位之前不武装、更不得点入口**：成员槽还空着、总战力 0、画面中央是
// 「请选择角色。」时点入口，游戏会弹「请选择角色。」，特别装备弹窗不会出现。
//
// 判据是编组计划的 teamReady（推荐阵容已全部就位），用法与 buildOverlayPresentation 一致，
// 刻意**不**要求 5 人齐全：「保持当前队伍」的场景在 teamReady 变成 true 之后照常进入。
// 未就绪就返回 false 把这一帧交还既有编组路径——它才负责把角色选上、把计划推到 ready。
//
// 入口 ROI 在实机帧上命中正确：圆形按钮位置与标定一致，还带点击反馈圈。
//
            if (_state.value.battleTeamSelectionPlan?.teamReady != true) return false
            // Boss 多队模式下没有成员的页签没有可穿戴的对象：不武装、零点击，把帧交还给既有
            // 「其余留空，开始挑战」路径。
            if (bossMultiTeamTab && labyrinthSpecialEquipmentTeamIsEmpty(currentTeamCharacterIds(result))) {
                return false
            }
            // 普通关卡与上一场普通战斗的编组完全相同 ⇒ 装备没变，跳过本轮：不武装、不点入口，
            // 把帧交还给既有编组/开战路径，只留一条可诊断消息。
            if (specialEquipmentTeamIsUnchanged(result)) {
                publishSpecialEquipmentMessage("特别装备：本场编组与上一场普通战斗完全相同，跳过本次穿戴")
                return false
            }
            specialEquipmentFlowStage = LabyrinthSpecialEquipmentFlowStage.AWAIT_ENTRY
            specialEquipmentStepAttempts = 0
            specialEquipmentStepStartedAt = timestampMillis
            specialEquipmentStepLastDispatchAt = Long.MIN_VALUE
            specialEquipmentRoundBossTeamIndex = bossTeamIndex.takeIf { bossMultiTeamTab }
        }

// 两态判定必须先**跨帧稳定**：这一帧的原始证据只用来推进连续
        // 计数：只有连续 SPECIAL_EQUIPMENT_EQUIP_EVIDENCE_STABLE_FRAMES 帧同类证据、且自本步开始已观察满
        // SPECIAL_EQUIPMENT_EQUIP_EVIDENCE_STABLE_MILLIS 才把结论交给决策（帧数挡过渡帧，时长把帧率变化隔离掉），
        // 首帧/过渡帧拿到的是 null ⇒ 决策只等一帧，既不点「装备确定」也不点「取消」。
        val stepElapsedMillis = if (specialEquipmentStepStartedAt == Long.MIN_VALUE) {
            0L
        } else {
            (timestampMillis - specialEquipmentStepStartedAt).coerceAtLeast(0L)
        }
        val equipEvidence = labyrinthSpecialEquipmentEquipEvidenceStreak(
            previous = specialEquipmentEquipEvidence,
            observation = observation,
            elapsedMillis = stepElapsedMillis,
        )
        specialEquipmentEquipEvidence = equipEvidence

        // 本步距离上一次**真正派发**过去了多久：决策用它给「点「自动装备」后等弹窗2」限速
        // （未知 ⇒ 视为很久以前，首帧/换步之后立刻可点）。
        val sinceLastStepDispatchMillis = if (specialEquipmentStepLastDispatchAt == Long.MIN_VALUE) {
            Long.MAX_VALUE
        } else {
            (timestampMillis - specialEquipmentStepLastDispatchAt).coerceAtLeast(0L)
        }

        val decision = labyrinthSpecialEquipmentDecision(
            stage = specialEquipmentFlowStage,
            observation = observation,
            stepAttempts = specialEquipmentStepAttempts,
            stepElapsedMillis = stepElapsedMillis,
            equipConfirmEnabled = equipEvidence.confirmedEnabled,
            sinceLastStepDispatchMillis = sinceLastStepDispatchMillis,
        )
        // 只在本轮真正（武装后）看到过弹窗的帧上记账：用户手动打开的弹窗不引入任何新等待。
        if (dialogOpen) specialEquipmentDialogObserved = true

        // 结束但**带点击**的决策只有一种：超限逃生（点弹窗1 左下白色「取消」退回编组页）。
        // 结束判定必须先落下（stage=DONE），否则下一帧的 DONE 决策不会再带上这次点击；点击本身记成
        // 待办，等动作间隔到期补发——这是「记成待办再补发」的那一支，与下面「派发成功再提交」互补。
        val currentDialogStage = observation?.stage
        if (decision.abandoned) {
            if (specialEquipmentDiagnostic == null) specialEquipmentDiagnostic = decision.message
            specialEquipmentAbandoned = true
            if (decision.tap != null && currentDialogStage != null) {
                specialEquipmentEscapeDeadline = timestampMillis + SPECIAL_EQUIPMENT_ESCAPE_TIMEOUT_MILLIS
            }
        }
        if (decision.finished && specialEquipmentAbandoned) {
            if (currentDialogStage != null && specialEquipmentEscapeLastLayer != currentDialogStage) {
                specialEquipmentEscapeSpentStages.remove(currentDialogStage)
                specialEquipmentEscapeLastLayer = currentDialogStage
            }
            // Bind pending input to the visible layer, within the original round deadline.
            specialEquipmentPendingEscape = if (currentDialogStage != null && observation.cancelButtonRect != null &&
                timestampMillis < specialEquipmentEscapeDeadline && specialEquipmentEscapeTaps < MAX_SPECIAL_EQUIPMENT_ESCAPE_TAPS &&
                currentDialogStage !in specialEquipmentEscapeSpentStages
            ) PendingSpecialEquipmentEscape(LabyrinthSpecialEquipmentTap.CANCEL, currentDialogStage) else null
        }

        val pendingEscape = specialEquipmentPendingEscape
        val tap = if (decision.finished) pendingEscape?.tap else decision.tap
        // 本帧决策给出的点击就落在本帧观测的按钮上；待办的逃生点击只在同一层弹窗还开着时有效。
        // 矩形一律从观测里取、不缓存坐标：换层之后不会把同一个「取消」重放到另一层的按钮上。
        val currentObservation = observation
        val deferredEscapeLayerMatches =
            pendingEscape != null && currentDialogStage == pendingEscape.dialogStage
        val rect = when {
            tap == null -> null
            currentObservation == null -> null
            decision.tap != null -> labyrinthSpecialEquipmentTapRect(tap, currentObservation)
            deferredEscapeLayerMatches -> labyrinthSpecialEquipmentTapRect(tap, currentObservation)
            else -> null
        }
        val tapReady = rect != null && sessionActionIntervalElapsed(timestampMillis)
        // **「决定要点击」不等于「点击已经派发」**：会话动作间隔（[BATTLE_TEAM_ACTION_INTERVAL_MILLIS]）
        // 与单动作锁都可能把这一下挡在派发之前。此时若把 stage 推进到下一状态，就等于宣布「已经点过
        // 了」——下一帧的决策会从下一状态继续等一个永远不会出现的画面，入口与「装备确定」都是这样丢的。
        // 所以 stage 只在「本帧没有待派发的点击」或「待派发的点击确实派发成功」之后才提交；被挡下的
        // 这一帧保持原 stage、步进次数与步进起点不变，间隔到期后同一决策会重新算出来补发**一次**。
        // 补发同样受 [MAX_SPECIAL_EQUIPMENT_STEP_ATTEMPTS] 与 [SPECIAL_EQUIPMENT_STEP_TIMEOUT_MILLIS]
        // 约束（次数只在真的派发时增加，超时按原来的步进起点计时），因此不会变成新的无界等待。
        if (tap == null || decision.finished) {
            commitSpecialEquipmentStage(decision, timestampMillis)
        }
        // 1) 有待派发的点击，但这一帧派不出去（动作间隔未到 / 矩形不可信）⇒ 只等，stage 不动
        //    （结束决策的 DONE 与逃生待办已经落下了）。间隔到期后同一决策会再算出来补发。
        if (tap != null && !tapReady) {
            publishSpecialEquipmentMessage(
                when {
                    // 矩形可信 ⇒ 唯一的拦路者就是会话动作间隔。
                    rect != null -> "特别装备：动作间隔未到，等待后补发点击${specialEquipmentTapName(tap)}"
                    // 结束决策的待办在等矩形：诊断原文优先，别用「本轮已结束，继续编组与开战」盖掉超限原因。
                    decision.finished -> specialEquipmentDiagnostic ?: decision.message
                    else -> decision.message
                },
            )
            return true
        }

        // 2) 没有待派发的点击。
        if (tap == null) {
            if (!decision.finished) {
                // 3) 本轮还没结束：没有可信矩形就只等（不点候选位置）；
                //    次数与时间上限都在决策函数里兜底。
                publishSpecialEquipmentMessage(decision.message)
                return true
            }
            if (!dialogOpen) {
                // 编组页干净：把这一帧交还既有编组/开战路径（放行开战）。
                // 交还帧时把逃生窗口一并收掉，否则 pendingEscape/escapeDeadline 会跨轮残留，
                // 8s 窗口内若再出现弹窗就会多打一次「取消」。
                specialEquipmentPendingEscape = null
                specialEquipmentEscapeDeadline = Long.MIN_VALUE
                publishSpecialEquipmentMessage(decision.message)
                if (specialEquipmentDialogObserved) {
                    // 本轮刚关掉过弹窗：把「关闭后的第一帧」让给关闭动画——这一刻点在「战斗开始」上
                    // 会被动画吃掉。只让一帧，由 handleBattleTeamSelectionExecution 消费。
                    specialEquipmentDialogObserved = false
                    specialEquipmentModalCloseSettlePending = true
                }
                return false
            }
            // 本轮已结束、弹窗却仍开着，而且没有可以派发的逃生点击（待办已清或矩形不可信）。再吃帧就
            // 变成「安静地永久停在编组页」：既逃不出弹窗也不停机、也没有「卡在哪一步」的诊断。
            // 停机时必须保留超限诊断原文，不得用「本轮已结束，继续编组与开战」把它盖掉。
            val diagnostic = specialEquipmentDiagnostic ?: decision.message
            publishSpecialEquipmentMessage(diagnostic)
            if (
                specialEquipmentEscapeDeadline != Long.MIN_VALUE &&
                timestampMillis < specialEquipmentEscapeDeadline
            ) {
                // 逃生点击已经派发出去，给它一个等弹窗关闭的窗口；窗口内不重复点击、也不停机。
                return true
            }
            finishFromPlanner(
                sessionId,
                if (specialEquipmentAbandoned) {
                    val reason = when {
                        observation?.cancelButtonRect == null -> "无可用逃生矩形"
                        specialEquipmentEscapeTaps > 0 -> "已派发逃生「取消」但弹窗仍未关闭（当前弹窗=${currentDialogStage}）"
                        else -> "超时未能派发逃生「取消」（当前弹窗=${currentDialogStage}）"
                    }
                    "特别装备：已放弃本轮；$reason；已停止并保留诊断状态；$diagnostic"
                } else {
                    // 本轮是**正常结束**（没有放弃诊断），不得把它误报成「超限放弃」。
                    "特别装备：本轮已结束但弹窗仍开着（当前弹窗=${currentDialogStage}）；已停止并保留诊断状态；$diagnostic"
                },
            )
            return true
        }

        // 4) 有待派发的点击，而且这一帧满足派发条件 ⇒ **真的派发出去之后再提交 stage**。
        val diagnostic = specialEquipmentDiagnostic.takeIf { decision.finished }
        publishSpecialEquipmentMessage(diagnostic ?: decision.message)
        if (
            !dispatchSpecialEquipmentAction(
                sessionId = sessionId,
                rect = requireNotNull(rect),
                label = specialEquipmentTapLabel(tap),
                timestampMillis = timestampMillis,
                diagnostic = diagnostic,
            )
        ) {
            // 单动作锁被占：这一下没有落到画面上，与「动作间隔未到」同等处理——stage 不前进（结束决策
            // 除外，它的 DONE 与逃生待办在前面的结束判定里已经落下），待办保留，下一次间隔到期后补发。
            return true
        }
        if (!decision.finished) {
            commitSpecialEquipmentStage(decision, timestampMillis)
        }
        if (decision.tap != null) {
            specialEquipmentStepAttempts++
            specialEquipmentStepLastDispatchAt = timestampMillis
        }
        if (decision.finished) {
            // 逃生点击**每一层只点一次**——派发成功后立刻清待办并记下这一层，否则下一个动作间隔
            // （≥1.2s）到来时残留的 pendingEscape 会再点一次「取消」，落到下一层或编组页的按钮上。
            pendingEscape?.let { specialEquipmentEscapeSpentStages.add(it.dialogStage) }
            specialEquipmentEscapeTaps++
            specialEquipmentPendingEscape = null
        }
        return true
    }

    /**
     * 提交决策给出的 stage（stage 变化时同时把步进次数与步进起点重置到本帧）。
     *
     * 只允许在「本帧没有待派发的点击」或「待派发的点击确实派发成功」之后调用：stage 的推进本身就
     * 声明了「这一步的动作已经派发过」，在点击被会话节流或单动作锁挡下时提交它，会让下一帧的决策
     * 从一个没人执行过的状态继续等下去。
     */
    private fun commitSpecialEquipmentStage(
        decision: LabyrinthSpecialEquipmentDecision,
        timestampMillis: Long,
    ) {
        if (decision.stage != specialEquipmentFlowStage) {
            specialEquipmentStepAttempts = 0
            specialEquipmentStepStartedAt = timestampMillis
            specialEquipmentStepLastDispatchAt = Long.MIN_VALUE
        }
        specialEquipmentFlowStage = decision.stage
    }

    /**
     * 会话级动作间隔：与编组执行步共用同一个节流时间戳，两个流程之间不得插队（见 [lastSessionActionAt]）。
     */
    private fun sessionActionIntervalElapsed(timestampMillis: Long): Boolean =
        lastSessionActionAt == Long.MIN_VALUE ||
            timestampMillis - lastSessionActionAt >= BATTLE_TEAM_ACTION_INTERVAL_MILLIS

    /**
     * 派发特别装备流程的一次点击。与 [dispatchBattleTeamAction] 同构（同一把单动作锁、同样的前台与
     * 拒绝处置），但**用自己的时间戳与计数**，不触碰编组执行步的 key/attempts 语义。
     *
     * 动作坐标一律取「决策选中的按钮身份」在本帧观测里的矩形中心（[labyrinthSpecialEquipmentTapRect]），
     * 因此不存在写死坐标，也不存在把「确认」派发到「装备确定」上的路径。
     */
    private fun dispatchSpecialEquipmentAction(
        sessionId: AutomationSessionId,
        rect: EntryPixelRect,
        label: String,
        timestampMillis: Long,
        diagnostic: String?,
    ): Boolean {
        if (!beginGuardedAction()) return false
        val authorization = authorizeBattleAction(
            KernelDecision.Act("SPECIAL_EQUIPMENT", label, rect = rect), timestampMillis,
        )
        if (authorization == null) {
            endGuardedAction()
            return false
        }
        val previousStage = specialEquipmentFlowStage
        val previousAttempts = specialEquipmentStepAttempts
        val previousStartedAt = specialEquipmentStepStartedAt
        val previousDispatchAt = specialEquipmentStepLastDispatchAt
        traceAction(label)
        lastSessionActionAt = timestampMillis
        launchKernelInput(authorization.permit, onSuppressed = {
            authorization.receipt("SUPPRESSED")
            specialEquipmentFlowStage = previousStage
            specialEquipmentStepAttempts = previousAttempts
            specialEquipmentStepStartedAt = previousStartedAt
            specialEquipmentStepLastDispatchAt = previousDispatchAt
            lastSessionActionAt = Long.MIN_VALUE
        }) {
            val executor = actionExecutor
            val action = AutomationAction.Tap(
                ScreenPoint(rect.left + rect.width / 2f, rect.top + rect.height / 2f),
            )
            authorization.dispatch()
            val actionResult = if (executor == null) {
                AutomationActionResult.Rejected(action, "动作执行器不可用")
            } else {
                executeBalancedAction(executor, sessionId, action)
            }
            authorization.receipt(actionResult.javaClass.simpleName)?.let { kernelRouteCause = it }
            when (actionResult) {
                is AutomationActionResult.Executed -> if (activeSessionId == sessionId) {
                    val acknowledgement = "已执行：$label；等待画面确认"
                    _state.update { current ->
                        current.copy(
                            actionCount = current.actionCount + 1,
                            lastActionLabel = label,
                            message = diagnostic?.let { "$acknowledgement。$it" } ?: acknowledgement,
                        )
                    }
                    overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                }
                is AutomationActionResult.Rejected -> {
                    if (actionResult.reason == GAME_NOT_FOREGROUND_REASON) {
                        // 这一下没有落到游戏上，不算一次真实点击：丢掉节流戳，回前台后可以立刻重试
                        // （与编组执行步被拒时的处置一致）。
                        lastSessionActionAt = Long.MIN_VALUE
                        publishWaitingForGameForeground(sessionId)
                    } else {
                        stopFromRunLogic("特别装备动作被拒绝：${actionResult.reason}")
                    }
                }
                AutomationActionResult.StaleSession -> Unit
                AutomationActionResult.Paused -> Unit
                is AutomationActionResult.DryRun -> Unit
            }
        }
        return true
    }

    /** Prior tabs are committed only after their switch receipts. Empty final tabs have no current plan. */
    private fun bossSubmissionMatchesPolicy(index: Int, ids: List<String>, policy: LabyrinthAccountBlockPolicy): Boolean {
        val priorTeams = (1 until index).map { tab ->
            confirmedBossTabs[tab]?.takeIf { it.policy === policy }?.members ?: return false
        }.filter { it.isNotEmpty() }
        if (index > 1 && bossTeamMode == LabyrinthBossTeamMode.SINGLE_TEAM)
            return priorTeams.singleOrNull() == ids && preparedBossFirstTeamIds == ids

        val target = bossMultiTeamTargetCount ?: 3
        if (index > 1 && (priorTeams.size != minOf(index - 1, target) ||
                priorTeams.map(::labyrinthBattleTeamSignature) != synchronized(currentBattleTeamSignatures) { currentBattleTeamSignatures.toList() }))
            return false
        if (index > target) return ids.isEmpty()
        if (policy.blockedCharacterIds.isEmpty()) return true
        if (ids.isEmpty()) return false
        val constraint = battleAttemptRoster(committedBossCharacterIds(), policy).constraint
        return constraint.bossTeamCap(1, index) == 1 && constraint.isLegalTeam(ids)
    }

    private fun dispatchBattleTeamAction(
        sessionId: AutomationSessionId,
        step: LabyrinthBattleTeamExecutionStep,
        timestampMillis: Long,
    ) {
        val tabSwitch = labyrinthIsBossTabSwitch(step.kind)
        if (tabSwitch && pendingBattleTeamAction != null) { traceReject("boss-tab-awaiting-ack"); return }
        val currentResult = _state.value.lastResult
        val selectionAtDispatch = replayPlan?.takeIf { it.first === _state.value.battleTeamRecommendation }?.second
        val membershipBefore = battleTeamMembership
        val sourceIndex = currentResult?.battleTeamSelection?.bossTeamIndex ?: bossEditorTeamIndex
        val policy = activeAccountBlockPolicy
        if (sourceIndex != null && step.kind in setOf(LabyrinthBattleTeamExecutionKind.NEXT_BOSS_TEAM,
                LabyrinthBattleTeamExecutionKind.START_BATTLE) && !bossSubmissionMatchesPolicy(sourceIndex, step.confirmedTeamIds, policy)) {
            bossEditorBlocked = true
            traceReject("boss-team-confirmation-invalid")
            return
        }
        val expectedIndex = labyrinthBossTabTarget(step.kind, step.key, sourceIndex)
        if (tabSwitch && (sourceIndex == null || expectedIndex == null || sourceIndex == expectedIndex)) {
            traceReject("boss-tab-target-not-confirmed"); return
        }
        if (!beginGuardedAction()) return
        val authorization = authorizeBattleAction(KernelDecision.Act(step.kind.name, step.label, step.key),
            timestampMillis)
        if (authorization == null) {
            endGuardedAction()
            return
        }
        val tabReceipt = if (tabSwitch) LabyrinthBossTabReceipt(requireNotNull(sourceIndex), requireNotNull(expectedIndex),
            clock(), BATTLE_TEAM_ACTION_ACK_TIMEOUT_MILLIS) else null
        var startPending: PendingBattleTeamAction? = null
        if (tabReceipt != null) {
            pendingBattleTeamAction = PendingBattleTeamAction(step.kind, step.label, step.confirmedTeamIds,
                currentResult?.let(::battleTeamEditorSignature) ?: "BATTLE_TEAM_SELECTION:$sourceIndex",
                clock(), switchReceipt = tabReceipt, policy = policy)
            lastBossTabDiagnostic = null
            lastSessionActionAt = clock()
        } else {
            lastSessionActionAt = timestampMillis
            if (step.kind == LabyrinthBattleTeamExecutionKind.START_BATTLE) {
                // 开战仍使用原有离页确认；在守卫获批后记下待确认状态与普通战编组记忆，并在被拦截/拒绝时即时回滚。
                val previousNormalTeamSignature = lastNormalBattleTeamSignature
                if (combatContext?.kind == LabyrinthCombatKind.NORMAL && step.confirmedTeamIds.isNotEmpty()) {
                    lastNormalBattleTeamSignature = labyrinthBattleTeamSignature(step.confirmedTeamIds)
                }
                startPending = PendingBattleTeamAction(
                    kind = step.kind,
                    label = step.label,
                    confirmedTeamIds = step.confirmedTeamIds,
                    signature = currentResult?.let(::battleTeamEditorSignature)
                        ?: "BATTLE_TEAM_SELECTION:${sourceIndex ?: -1}",
                    dispatchedAt = timestampMillis,
                    previousNormalTeamSignature = previousNormalTeamSignature, policy = policy,
                )
                pendingBattleTeamAction = startPending
            }
        }
        val dispatchedRunStartedAt = activeRunStartedAt
        traceAction(step.label)
        battleTeamExecutionAttempts++
        if (step.kind == LabyrinthBattleTeamExecutionKind.SCROLL_CHARACTERS) {
            battleTeamScrollActions++
        }
        lastBattleTeamActionAt = if (tabSwitch) clock() else timestampMillis
        launchKernelInput(authorization.permit, onSuppressed = {
            authorization.receipt("SUPPRESSED")
            if (tabReceipt != null && pendingBattleTeamAction?.switchReceipt === tabReceipt) {
                tabReceipt.rejected() // Existing non-executed receipt semantics, never ACK timeout budget.
                lastBossTabDiagnostic = tabReceipt.snapshot(active = false)
                pendingBattleTeamAction = null
                pendingBossTeamAdvance = null
            }
            if (startPending != null && pendingBattleTeamAction === startPending) {
                pendingBattleTeamAction = null
                if (combatContext?.kind == LabyrinthCombatKind.NORMAL) {
                    lastNormalBattleTeamSignature = startPending.previousNormalTeamSignature
                }
            }
            battleTeamExecutionAttempts = (battleTeamExecutionAttempts - 1).coerceAtLeast(0)
            if (step.kind == LabyrinthBattleTeamExecutionKind.SCROLL_CHARACTERS) {
                battleTeamScrollActions = (battleTeamScrollActions - 1).coerceAtLeast(0)
            }
            lastBattleTeamActionAt = Long.MIN_VALUE
            lastSessionActionAt = Long.MIN_VALUE
        }) {
            if (!policyIsCurrent(sessionId, policy) || activeRunStartedAt != dispatchedRunStartedAt ||
                (tabReceipt != null && pendingBattleTeamAction?.switchReceipt !== tabReceipt)) return@launchKernelInput
            tabReceipt?.markDispatched(clock())
            val executor = actionExecutor
            authorization.dispatch()
            val actionResult = if (executor == null) {
                AutomationActionResult.Rejected(step.action, "动作执行器不可用")
            } else {
                executeBalancedAction(executor, sessionId, step.action)
            }
            if (!policyIsCurrent(sessionId, policy) || activeRunStartedAt != dispatchedRunStartedAt ||
                (tabReceipt != null && pendingBattleTeamAction?.switchReceipt !== tabReceipt)) return@launchKernelInput
            authorization.receipt(actionResult.javaClass.simpleName)?.let { kernelRouteCause = it }
            if (tabReceipt != null && actionResult !is AutomationActionResult.Executed) {
                tabReceipt.rejected()
                lastBossTabDiagnostic = tabReceipt.snapshot(active = false)
                pendingBattleTeamAction = null
                pendingBossTeamAdvance = null
                lastSessionActionAt = Long.MIN_VALUE
            }
            if (startPending != null && actionResult !is AutomationActionResult.Executed &&
                pendingBattleTeamAction === startPending
            ) {
                pendingBattleTeamAction = null
                if (combatContext?.kind == LabyrinthCombatKind.NORMAL) {
                    lastNormalBattleTeamSignature = startPending.previousNormalTeamSignature
                }
                lastSessionActionAt = Long.MIN_VALUE
            }
            when (actionResult) {
                is AutomationActionResult.Executed -> if (activeSessionId == sessionId) {
                    tabReceipt?.inputFinished(clock())
                    lastBattleRosterSwipeAt = if (step.kind == LabyrinthBattleTeamExecutionKind.SCROLL_CHARACTERS) clock() else null
                    if (step.kind.isCharacterToggle) {
                        pendingBattleCharacterToggle = PendingBattleCharacterToggle(step, clock(), membershipBefore)
                    }
                    if (step.kind == LabyrinthBattleTeamExecutionKind.SCROLL_CHARACTERS) {
                        val direction = step.scrollDirection
                        val originPosition = step.scrollOriginPosition
                        if (direction != null && originPosition != null) {
                            battleRosterSearch.recordExecutedScroll(direction, originPosition)
                        }
                    }
                    if (step.kind == LabyrinthBattleTeamExecutionKind.NEXT_BOSS_TEAM) {
                        pendingBossTeamAdvance = (tabReceipt?.expectedIndex ?: ((bossEditorTeamIndex ?: 1) + 1)) to step.confirmedTeamIds
                    }
                    if (step.kind == LabyrinthBattleTeamExecutionKind.START_BATTLE) {
                        awaitingRetryBattleAfterFailure = false
                        failedReceipt = null
                        startedSelection = null
                        if (step.confirmedTeamIds.isNotEmpty()) {
                            synchronized(currentBattleTeamSignatures) {
                                currentBattleTeamSignatures += labyrinthBattleTeamSignature(step.confirmedTeamIds)
                            }
                        }
                        synchronized(committedBattleCharacterIds) {
                            committedBattleCharacterIds += step.confirmedTeamIds
                        }
                        val battleStartedAt = clock()
                        val plannedTeams = plannedBattleTeamsForWait()
                        battleWait.onStartExecuted(battleStartedAt, plannedTeams)
                        battleWaitActive = true
                        val battleKind = combatContext?.kind
                        val sequential = battleKind == LabyrinthCombatKind.BOSS && bossEditorTeamIndex == null &&
                            (combatContext?.teamIndex ?: 1) > 1
                        // A multi-tab start can be dispatched from an empty tab. Use the acknowledged team boundaries.
                        val teams = if (battleKind == LabyrinthCombatKind.BOSS && bossEditorTeamIndex != null) {
                            synchronized(currentBattleTeamSignatures) { currentBattleTeamSignatures.map { it.split(",") } }
                        } else listOf(step.confirmedTeamIds)
                        val submitted = teams.map { team -> team.mapNotNull(::labyrinthCharacterIdToUnitId) }
                        val teamUnitIds = submitted.lastOrNull().orEmpty()
                        if (battleKind == null || !labyrinthShouldRecordShadowBattleAttempt(battleKind, teamUnitIds)) {
                            shadowBattleRecorder.cancelPendingAttempt()
                        } else {
                            val area = labyrinthBattleTeamArea(
                                activeNodeArea, battleKind, validatedRoute, _state.value.routeProgress?.currentArea,
                            )
                            val exStrategy = if (battleKind == LabyrinthCombatKind.EX) exEncounter.strategy else null
                            val modelInputs = battleModelInputs(
                                kind = battleKind,
                                area = area,
                                exEncounterStrategy = exStrategy,
                                observedRelics = _state.value.observedRelics,
                                markStacks = relicChoicePolicy.markStacks(_state.value.observedRelics, relicMarkStackCalibration),
                            )
                            val ruleContext = LabyrinthRoleDecisionContext(
                                defenseMarkStacks = modelInputs.markStacks.getValue(LabyrinthRelicMark.DEFENSE),
                                targetCount = combatContext?.targetCount ?: 1,
                                optimizeBossVanguardSynergy = battleKind == LabyrinthCombatKind.BOSS,
                                encounterStrategy = exStrategy ?: if (battleKind == LabyrinthCombatKind.BOSS) {
                                    labyrinthBossEncounterStrategy(validatedRoute)
                                } else null,
                                currentArea = area,
                            )
                            val acquiredForSample = (planningAcquiredIds() + teams.flatten().map(::canonicalLabyrinthRoleId)).distinct()
                            val battleContext = modelInputs.sessionValueContext(
                                acquiredForSample, battleRoleProfiles, ruleContext, activeAccountBlockPolicy, requireModelEstimator = false,
                            )
                            if (battleContext != null && submitted.indices.all { submitted[it].size == teams[it].size }) {
                                val teamIndex = if (sequential) combatContext?.teamIndex ?: 1 else submitted.size
                                // Preserve both actions even if submission differs from the recommendation.
                                startedSelection = selectionAtDispatch?.takeIf { submitted.size == 1 }
                                shadowBattleRecorder.beginAttempt(
                                    context = battleContext,
                                    teamUnitIds = teamUnitIds,
                                    kind = battleKind,
                                    exEncounterId = exStrategy?.id,
                                    labyrinthGuildId = validatedRoute?.guildId ?: 0,
                                    startedAtMillis = battleStartedAt,
                                    teamIndex = teamIndex,
                                    plannedTeams = maxOf(plannedTeams, teamIndex),
                                    isContinuation = sequential, submittedTeams = submitted, replayRunKey = ledgerRunKey,
                                    catalogMeta = (modelInputs.estimator as? com.landosol.toolbox.labyrinth.kernel.strategy.ContextualBattleValueEstimator)
                                        ?.questCatalogMeta(battleContext.questId),
                                )
                            } else {
                                shadowBattleRecorder.cancelPendingAttempt()
                            }
                        }
                    }
                    val current = _state.value
                    _state.value = current.copy(
                        actionCount = current.actionCount + 1,
                        lastActionLabel = step.label,
                        message = "已执行：${step.label}；等待画面确认",
                    )
                    overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                }
                is AutomationActionResult.Rejected -> {
                    if (actionResult.reason == GAME_NOT_FOREGROUND_REASON) {
                        battleTeamExecutionAttempts = (battleTeamExecutionAttempts - 1).coerceAtLeast(0)
                        if (step.kind == LabyrinthBattleTeamExecutionKind.SCROLL_CHARACTERS) {
                            battleTeamScrollActions = (battleTeamScrollActions - 1).coerceAtLeast(0)
                        }
                        lastBattleTeamActionAt = Long.MIN_VALUE
                        publishWaitingForGameForeground(sessionId)
                    } else {
                        stopFromRunLogic("自动编组动作被拒绝：${actionResult.reason}")
                    }
                }
                AutomationActionResult.StaleSession -> Unit
                AutomationActionResult.Paused -> Unit
                is AutomationActionResult.DryRun -> Unit
            }
        }
    }

    /** Record why a plannable action was withheld this frame. Diagnostic only. */
    private fun traceReject(reason: String) {
        val current = _state.value
        if (current.frameTrace.actionRejectReason == reason) return
        _state.value = current.copy(frameTrace = current.frameTrace.copy(actionRejectReason = reason))
    }

    /** Record the label of the action dispatched on this frame. Diagnostic only. */
    private fun traceAction(label: String) {
        val current = _state.value
        _state.value = current.copy(frameTrace = current.frameTrace.copy(actionLabel = label))
    }

    /** A completed editor search changes eligibility only for this encounter. */
    private fun excludeUnfindableBattleCharacters(
        sessionId: AutomationSessionId,
        unfindable: Set<String>,
        missingLabel: String,
        scannedLabel: String,
    ) {
        if (activeSessionId != sessionId) return
        val current = _state.value
        val roster = labyrinthBattlePlanningRoster(current.joinedCharacters, lastKnownJoinedCharacters)
        val missing = labyrinthUnfindableBattleIds(roster, unfindable)
        if ((missing - unavailableBattleCharacterIds).isEmpty()) {
            stopStalledBattleTeam(sessionId, "编组筛选${scannedLabel}查找失败：$missingLabel；已获得角色共${roster.size}名")
            return
        }
        missingBattleRosterIds += missing
        lastBattleTeamRecommendationKey = null
        lastBattleTeamSelectionPlanLog = null
        if (balancedMode) battlePlanning.invalidate()
        _state.value = current.copy(
            battleTeamRecommendation = null,
            battleTeamSelectionPlan = null,
            battleTeamRecommendationUnavailableReason = null,
            message = "已在${scannedLabel}筛选均扫到底仍未识别推荐角色：$missingLabel；仅标记为本场不可用，保留已获得的${roster.size}名角色并重新编组",
        )
        nodeLog(
            "battle-roster-exclude unfindable=${unfindable.joinToString(",")} " +
                "scanned=$scannedLabel acquired=${roster.size}",
            warning = true,
        )
    }

    private fun resetBattleTeamExecutionTracking() {
        battleRosterSearch.reset()
        lastBattleTeamExecutionKey = null
        battleTeamExecutionAttempts = 0
        battleTeamScrollActions = 0
        lastBattleTeamActionAt = Long.MIN_VALUE
    }

    private fun resetBattleTeamMembershipTracking() {
        battleTeamMembership = null
        battleTeamPageStallSince = Long.MIN_VALUE
        battleTeamForegroundPausedAt = Long.MIN_VALUE
        battleCharacterToggleAttempts.clear()
        unexpectedBattleCharacterIds.clear()
        pendingBattleCharacterToggle = null
        missingBattleRosterIds = emptySet()
        unresponsiveTeamCharacterIds = emptySet()
    }


    /**
     * Drops the official "有效效果" roster sweep, forcing a fresh filtered-list scan.
     *
     * The sweep belongs to the encounter, so an EX fight and the Boss of that same encounter share
     * one. [prepareNodeTransitionContext] keeps it across exactly that hand-off and clears it for
     * every other node entry; [refreshEffectiveCharacterScan] also drops it when the owned roster
     * changed in between. Boss contexts that are recovered without a node transition (settlement
     * or challenge-page fallbacks) never reach the hand-off branch and therefore always re-sweep,
     * which is the safe direction.
     */
    private fun resetEffectiveCharacterScan() {
        synchronized(effectiveExCharacterIds) { effectiveExCharacterIds.clear() }
        effectiveRosterSearch.reset()
        effectiveCharacterScanStage = LabyrinthEffectiveCharacterScanStage.IDLE
        effectiveCharacterScanRosterStamp = Long.MIN_VALUE
        effectiveCharacterScanScrollActions = 0
        effectiveCharacterUnsafeStartedAt = Long.MIN_VALUE
        effectiveCharacterScanSkippedUnsafe = false
        lastEffectiveCharacterScanActionAt = Long.MIN_VALUE
        lastBattleRosterSwipeAt = null
        lastBattleTeamRecommendationKey = null
    }

    /** Owned-roster fingerprint used to decide whether a saved sweep is still valid. */
    private fun currentEffectiveScanRosterStamp(): Long = labyrinthEffectiveScanRosterStamp(
        _state.value.joinedCharacters.map(LabyrinthJoinedCharacter::characterId),
    )

    internal sealed interface BattleRetryFeasibility {
        data object Proceed : BattleRetryFeasibility
        data class Pending(val message: String) : BattleRetryFeasibility
        data class Unrecoverable(val reason: String) : BattleRetryFeasibility
    }

    /**
     * Checks whether a legal un-failed retry formation still exists before tapping "重新挑战".
     * In balanced mode, runs [recommendBattleTeam] asynchronously on CPU workers
     * so large-roster parallel search never executes `invokeAll` on T2.
     */
    internal fun evaluateBattleRetryFeasibility(
        sessionId: AutomationSessionId,
        context: LabyrinthCombatContext,
    ): BattleRetryFeasibility {
        val planner = battleTeamRecommendationPlanner ?: return BattleRetryFeasibility.Proceed
        val currentSignatures = synchronized(currentBattleTeamSignatures) { currentBattleTeamSignatures.toSet() }
        if (currentSignatures.isEmpty()) return BattleRetryFeasibility.Proceed
        if (
            context.kind in setOf(LabyrinthCombatKind.EX, LabyrinthCombatKind.BOSS) &&
            effectiveCharacterScanStage != LabyrinthEffectiveCharacterScanStage.COMPLETE
        ) {
            return BattleRetryFeasibility.Proceed
        }
        val current = _state.value
        val policy = activeAccountBlockPolicy
        val retry = nextBattleRetry(context, currentSignatures)
        val roster = battleAttemptRoster(retry.retainedMembers, policy)
        val teamIndex = retry.teamIndex
        val battleArea = labyrinthBattleTeamArea(
            activeNodeArea, context.kind, validatedRoute, current.routeProgress?.currentArea,
        )
        val encounterStrategy = when (context.kind) {
            LabyrinthCombatKind.EX -> exEncounter.strategy
            LabyrinthCombatKind.BOSS -> labyrinthBossEncounterStrategy(validatedRoute)
            else -> null
        }
        val preferCohesiveDamageSystem = when (context.kind) {
            LabyrinthCombatKind.EX -> true
            LabyrinthCombatKind.BOSS -> preferPureBossDamageSystem
            else -> false
        }
        val markStacks = relicChoicePolicy.markStacks(
            current.observedRelics,
            relicMarkStackCalibration,
        )
        val defenseStacks = markStacks.getValue(LabyrinthRelicMark.DEFENSE)
        val targetCount = encounterStrategy?.targetCount ?: context.targetCount
        val requestedFrontlineMode = battleFormationState.requestedMode(
            battleStrategySettingsSnapshot.effectiveFrontlineSurvivalMode,
        )
        val decisionContext = LabyrinthRoleDecisionContext(
            defenseMarkStacks = defenseStacks,
            targetCount = targetCount,
            optimizeBossVanguardSynergy = context.kind == LabyrinthCombatKind.BOSS && teamIndex == 1,
            preferSingleDamageSystem = preferCohesiveDamageSystem,
            encounterStrategy = encounterStrategy,
            effectiveCharacterIds = synchronized(effectiveExCharacterIds) { effectiveExCharacterIds.toSet() },
            relaxedVanguardGate = context.kind == LabyrinthCombatKind.BOSS && bossFallbackMultiTeamActive,
            currentArea = battleArea,
            frontlineSurvivalGateEnabled = requestedFrontlineMode.requiresFrontlineSurvivalGate,
            frontlineSurvivalMode = requestedFrontlineMode,
        )
        val nextFailedSignatures = LinkedHashSet<String>().apply {
            synchronized(failedBattleTeamSignatures) { addAll(failedBattleTeamSignatures) }
            addAll(currentSignatures - retry.retainedSignatures)
        }.toSet()
        val lastFailedSignature = nextFailedSignatures.lastOrNull()
        val nextRetryNumber = battleRetryCount + 1
        val requestedBossTeamCount = if (
            context.kind == LabyrinthCombatKind.BOSS &&
            bossTeamMode == LabyrinthBossTeamMode.MULTI_TEAM
        ) {
            4 - teamIndex
        } else {
            1
        }
        val unavailableReason = battleTeamRecommendationUnavailableReason
        val modelInputs = battleModelInputs(
            context.kind, battleArea, exEncounter.strategy, current.observedRelics, markStacks,
        )
        val profiles = battleRoleProfiles
        val supplement = context.kind == LabyrinthCombatKind.BOSS && bossTeamMode == LabyrinthBossTeamMode.MULTI_TEAM && teamIndex > 1
        val computeFeasibility = {
            recommendBattleTeam(planner, unavailableReason, roster, policy, decisionContext, modelInputs, profiles,
                nextFailedSignatures, lastFailedSignature, nextRetryNumber, requestedBossTeamCount,
                allowSupplementLead = supplement,
                teamIndex = teamIndex)
        }
        val output = if (balancedMode) {
            val key = listOf(
                sessionId,
                roleDecisionGeneration.get(),
                balancedSceneEpoch,
                planner,
                policy.cacheKey, roster.acquired, roster.eligible, teamIndex,
                decisionContext,
                requestedFrontlineMode,
                nextFailedSignatures.toList(),
                lastFailedSignature,
                nextRetryNumber,
                requestedBossTeamCount,
                context.kind,
                bossTeamMode,
                modelInputs.modelCacheKey,
            )
            val ready = battleRetryPlanning.request(key, computeFeasibility)
            if (ready == null || (balancedDetailCapturedAt ?: Long.MIN_VALUE) <= battleRetryPlanning.readyAt) {
                return BattleRetryFeasibility.Pending("战斗失败重试规划中，等待规划返回后的新详细帧")
            }
            balancedRequiredCapturedAfter = maxOf(balancedRequiredCapturedAfter, battleRetryPlanning.readyAt)
            if (!ready.cacheable) {
                battleRetryPlanning.invalidate()
                val transientReason = (ready.result as? LabyrinthBattleTeamRecommendationResult.Unavailable)?.reason
                    ?: "战斗失败重试规划暂时失败，等待重试"
                return BattleRetryFeasibility.Pending(transientReason)
            }
            ready
        } else {
            val syncOutput = computeFeasibility()
            if (!syncOutput.cacheable) {
                val transientReason = (syncOutput.result as? LabyrinthBattleTeamRecommendationResult.Unavailable)?.reason
                    ?: "战斗失败重试规划暂时失败，等待重试"
                return BattleRetryFeasibility.Pending(transientReason)
            }
            syncOutput
        }
        if (!policyIsCurrent(sessionId, policy)) return BattleRetryFeasibility.Pending("重试规划已失效")
        return when (val nextResult = output.result) {
            is LabyrinthBattleTeamRecommendationResult.Ready -> BattleRetryFeasibility.Proceed
            is LabyrinthBattleTeamRecommendationResult.Unavailable -> BattleRetryFeasibility.Unrecoverable(nextResult.reason)
        }
    }

    private fun clearPlannedBossModelTeams() {
        plannedBossModelTeams = emptyList()
        plannedBossModelAssessment = null
    }

    private fun resetBattleRetryTracking() {
        replayPlan = null
        startedSelection = null
        failedReceipt = null
        resetBattleTeamMembershipTracking()
        clearPlannedBossModelTeams()
        battleFormationState.reset()
        battleFormationExhaustedReason = null
        battleRetryCount = 0
        awaitingRetryBattleAfterFailure = false
        if (balancedMode && (battleRetryPlanning.busy || battleRetryPlanning.hasReady)) {
            battleRetryPlanning.invalidate()
        }
        synchronized(currentBattleTeamSignatures) { currentBattleTeamSignatures.clear() }
        synchronized(failedBattleTeamSignatures) { failedBattleTeamSignatures.clear() }
        // 提交与签名是一体的：只清签名会把两者留在不一致的状态（提交还在、签名没了），下一次失败重试
        // 就再也对不上这一队的失败记录。
        synchronized(committedBattleCharacterIds) { committedBattleCharacterIds.clear() }
        pendingBattleTeamAction = null
        bossSwitchRecoveryPending = false
        lastBossTabDiagnostic = null
        battleTeamActionUnconfirmedAttempts = 0
        battleTeamActionStopReason = null
    }

    private fun postEntryIsRoleRewardPage(result: LabyrinthEntryFrameResult): Boolean {
        return labyrinthIsRoleRewardPage(result, POST_ENTRY_SELECTION_MIN_SCORE)
    }

    private fun dispatchPostEntryTap(
        sessionId: AutomationSessionId,
        kind: LabyrinthPostEntryActionKind,
        label: String,
        rect: EntryPixelRect,
        timestampMillis: Long,
        roleRewardSelectionSignature: String? = null,
        roleRewardSelectedCharacterId: String? = null,
        shopPurchaseRelicId: String? = null,
        shopPurchaseRoleImprintLabel: String? = null,
        eventFreeRoleCandidateId: String? = null,
        eventFreeRoleConfirm: Boolean = false,
        eventFreeRoleConfirmIds: List<String> = emptyList(),
    ) {
        dispatchPostEntryTap(sessionId, kind, label, rect, timestampMillis, roleRewardSelectionSignature,
            roleRewardSelectedCharacterId, shopPurchaseRelicId, shopPurchaseRoleImprintLabel,
            eventFreeRoleCandidateId, eventFreeRoleConfirm, eventFreeRoleConfirmIds, null, null)
    }

    private fun dispatchPostEntryTap(
        sessionId: AutomationSessionId,
        kind: LabyrinthPostEntryActionKind,
        label: String,
        rect: EntryPixelRect,
        timestampMillis: Long,
        roleRewardSelectionSignature: String? = null,
        roleRewardSelectedCharacterId: String? = null,
        shopPurchaseRelicId: String? = null,
        shopPurchaseRoleImprintLabel: String? = null,
        eventFreeRoleCandidateId: String? = null,
        eventFreeRoleConfirm: Boolean = false,
        eventFreeRoleConfirmIds: List<String> = emptyList(),
        eventPermit: LabyrinthEventActionPermit.Token?,
        expectedEventChoiceId: String?,
    ) {
        val prepared = if (shopDomain.ownsAction(kind)) {
            val frame = _state.value.lastResult
            if (frame != null) {
                if (timestampMillis != eventCapturedAt) return
                planShopTap(frame, frame.frameWidth, frame.frameHeight, timestampMillis)
            } else {
                // The legacy delivery API can also receive an already staged relic from the run ledger.
                if (currentShopArea in 3..5 || shopPurchaseRelicId == null || !relicStackLedger.hasAcquisition(shopPurchaseRelicId)) return
                shopDomain.planPreparedRelicTap(kind, shopPurchaseRelicId, label, rect, timestampMillis,
                    1920, 1080, eventDomain.currentFrame) ?: return
            }
        } else null
        executePostEntryPlan(sessionId, kind, label, rect, timestampMillis, roleRewardSelectionSignature,
            roleRewardSelectedCharacterId, shopPurchaseRelicId, shopPurchaseRoleImprintLabel,
            eventFreeRoleCandidateId, eventFreeRoleConfirm, eventFreeRoleConfirmIds, eventPermit, expectedEventChoiceId,
            shopPlan = prepared)
    }

    private fun executePostEntryPlan(
        sessionId: AutomationSessionId,
        kind: LabyrinthPostEntryActionKind,
        label: String,
        rect: EntryPixelRect,
        timestampMillis: Long,
        roleRewardSelectionSignature: String? = null,
        roleRewardSelectedCharacterId: String? = null,
        shopPurchaseRelicId: String? = null,
        shopPurchaseRoleImprintLabel: String? = null,
        eventFreeRoleCandidateId: String? = null,
        eventFreeRoleConfirm: Boolean = false,
        eventFreeRoleConfirmIds: List<String> = emptyList(),
        eventPermit: LabyrinthEventActionPermit.Token? = null,
        expectedEventChoiceId: String? = null,
        shopPlan: ShopPlanOutcome? = null,
        settlementPlan: SettlementPlan? = null,
        onProbeFinished: ((Long?) -> Unit)? = null,
    ) {
        if (kind == LabyrinthPostEntryActionKind.SELECT_ROLE_REWARD && roleRewardRound.blocksDispatch()) {
            traceReject("role-round-awaiting-confirmation"); return
        }
        if (expectedEventChoiceId != null) {
            val current = _state.value.eventChoiceDecision as? LabyrinthEventChoiceDecision.Select
            if (current?.actionSafe != true || current.choiceId != expectedEventChoiceId || current.buttonRect != rect ||
                current.choiceId in eventChoiceRejectedIds || eventPermit?.isCurrent(clock()) != true || !dispatchCauses.containsKey(eventPermit)) {
                traceReject("EVENT_ACTION_PERMIT_INVALID")
                return
            }
        }
        val page = shopPlan?.actionKey?.pageState ?: lastPostEntryState ?: _state.value.lastResult?.observation?.state
            ?: LabyrinthEntryPageState.UNKNOWN
        fun noteBlocked() {
            if (activeSessionId == sessionId && !_state.value.paused && !manualPauseRequested.get() && !stopRequested.get())
                notePostEntryStall(sessionId, page, clock(), "${kind.name} 未执行，等待有效画面和动作许可")
        }
        if (shopDomain.ownsAction(kind) && (!eventFrameGeometryValid || shopPlan?.tapPlan?.kind != kind || shopPlan.tapPlan.rect != rect ||
                timestampMillis <= shopRequiredCapturedAfter)) {
            traceReject("SHOP_ACTION_EVIDENCE_INVALID")
            noteBlocked()
            return
        }
        if (!beginGuardedAction()) {
            onProbeFinished?.invoke(null)
            if (kind == LabyrinthPostEntryActionKind.SHOP_CONFIRM_REFRESH)
                traceReject(_state.value.frameTrace.actionRejectReason ?: "SHOP_ACTION_IN_FLIGHT")
            noteBlocked()
            return
        }
        val action = KernelDecision.Act(kind.name, label,
            roleRewardSelectedCharacterId ?: eventFreeRoleCandidateId ?: pendingRelicSelection?.relicId
                ?.takeIf { kind == LabyrinthPostEntryActionKind.SELECT_RELIC }, rect)
        val battleAction = kind.name.startsWith("BATTLE_") || kind.name.startsWith("EX_")
        val rewardAction = RewardActionKind.entries.any { it.name == kind.name }
        val authorization = when {
            battleAction -> authorizeBattleAction(action, timestampMillis, page)
            rewardAction -> rewardTail.authorizeRewardAction(eventDomain.currentFrame, page, timestampMillis,
                clock(), action, rewardProgress())
            else -> null
        }
        if ((battleAction || rewardAction) && authorization == null) {
            onProbeFinished?.invoke(null)
            endGuardedAction()
            return
        }
        val shopDispatch = shopPlan?.actionKey?.let { key ->
            shopDomain.recordActionDispatched(kind, timestampMillis, shopPurchaseRelicId, shopPurchaseRoleImprintLabel,
                key, shopPlan.decisionEvent, shopPlan.permitToken, dialog = _state.value.lastResult?.shopRefreshDialog)
        }
        val settlementDispatch = settlementPlan?.let {
            settlementDomain.recordTapDispatched(it, timestampMillis, keepPermitUntilReceipt = true)
        }
        if ((shopPlan != null && shopDispatch == null) || (settlementPlan != null && settlementDispatch == null)) {
            if (shopPlan != null) traceReject("SHOP_DISPATCH_REJECTED")
            endGuardedAction()
            noteBlocked()
            return
        }
        if (settlementDispatch != null) mirrorSettlementProgress()
        val kernelPermit = authorization?.permit ?: shopPlan?.permitToken ?: settlementPlan?.permit
        var shopReceipt: KernelEvent? = null
        fun recordDomainReceipt(result: AutomationActionResult, suppressed: Boolean = false) {
            val verdict = if (suppressed) "SUPPRESSED" else result.javaClass.simpleName
            val receipt = authorization?.receipt(verdict)
            if (receipt != null) kernelRouteCause = receipt
            if (shopDispatch != null) {
                if (result is AutomationActionResult.Executed) {
                    shopReceipt = shopDomain.recordActionExecuted(kind, clock(), ::cancelShopRelicAcquisition, shopDispatch)
                    shopReceipt?.let {
                        kernelRouteCause = it
                        if (kind == LabyrinthPostEntryActionKind.SHOP_REFRESH ||
                            kind == LabyrinthPostEntryActionKind.SHOP_CONFIRM_REFRESH) saveRefreshReceipt()
                    }
                } else {
                    if (shopDomain.recordActionNotExecuted(shopDispatch, verdict) == null) return
                }
                if (kind == LabyrinthPostEntryActionKind.SHOP_CONFIRM_REFRESH) {
                    val confirmedAt = shopDomain.shopRefreshTransaction.pending?.confirmedAt
                    AppLogger.d("LabyrinthShopRefresh", "dispatch=${shopDispatch.eventSeq} backend=$verdict confirmedAt=$confirmedAt")
                    _state.update { it.copy(shopRefreshDiagnostics = it.shopRefreshDiagnostics +
                        mapOf("backend" to verdict, "confirmedAt" to confirmedAt.toString())) }
                }
            }
            if (settlementDispatch != null) {
                settlementDomain.recordTapReceipt(settlementDispatch, result, suppressed)?.let {
                    kernelRouteCause = it
                    if (postBossStage == LabyrinthPostBossStage.SCORE_RESULT &&
                        settlementDomain.stage == LabyrinthPostBossStage.CHEST_SEQUENCE
                    ) {
                        // The next score frame must establish fresh stability after the close tap.
                        postEntryStableFrames = 0
                    }
                    mirrorSettlementProgress()
                }
            }
        }
        val dispatchedEventChoiceId = expectedEventChoiceId ?: if (kind == LabyrinthPostEntryActionKind.SELECT_EVENT) {
            (_state.value.eventChoiceDecision as? LabyrinthEventChoiceDecision.Select)
                ?.takeIf { it.buttonRect == rect }?.choiceId
        } else null
        val dispatchedEventId = _state.value.lastResult?.eventChoiceSelection?.event?.id ?: dispatchedEventChoiceId?.dropLast(1)
        val selectedReward = (_state.value.roleRewardChoiceDecision as? LabyrinthRoleRewardChoiceDecision.Select)
            ?.takeIf { it.characterId == roleRewardSelectedCharacterId && it.actionSafe }
        val selectedRewardAccountId = activeRunAccountId
        val selectedRewardStartedAt = activeRunStartedAt
        val selectedRewardMatch = _state.value.lastResult?.characterMatches
            ?.firstOrNull { it.characterId == selectedReward?.characterId && it.trusted }
        val roleDispatchToken = if (kind == LabyrinthPostEntryActionKind.SELECT_ROLE_REWARD) {
            synchronized(roleDecisionPublishLock) {
                val visible = _state.value.lastResult?.let(::safeRoleRewardSlots).orEmpty()
                val chosen = roleRewardSelectedCharacterId?.let(::canonicalLabyrinthRoleId)
                if (activeSessionId != sessionId || _state.value.paused || stopRequested.get() ||
                    chosen == null || selectedReward == null) null
                else roleRewardRound.submit(chosen, visible, clock())?.also {
                    lockedRoleRewardDecision = selectedReward
                    roleRewardChoiceCommitted = true
                    committedRoleRewardSelectionSignature = roleRewardSelectionSignature
                    roleRewardBatchActive = true
                }
            }
        } else null
        if (kind == LabyrinthPostEntryActionKind.SELECT_ROLE_REWARD && roleDispatchToken == null) {
            endGuardedAction(); traceReject("role-round-no-current-safe-target"); return
        }
        traceAction(label)
        postEntryAttempts++
        lastPostEntryActionAt = timestampMillis
        lastPostEntryActionPage = lastPostEntryState
        if (kind == LabyrinthPostEntryActionKind.SELECT_EVENT || kind == LabyrinthPostEntryActionKind.ADVANCE_EVENT_ANIMATION) {
            eventActionAttempts++
        }
        if (kind == LabyrinthPostEntryActionKind.ADVANCE_CHARACTER_ACQUISITION) {
            characterAcquisitionClicks++
            lastCharacterAcquisitionActionAt = timestampMillis
        }
        val dispatchCause = eventPermit?.let { dispatchCauses.remove(it) }
        var executorEntered = false
        launchKernelInput(kernelPermit, eventPermit, onSuppressed = {
            onProbeFinished?.invoke(null)
            recordDomainReceipt(AutomationActionResult.Paused, suppressed = true)
            noteBlocked()
            if (!executorEntered && dispatchCause != null && dispatchedEventChoiceId != null)
                eventDomain.receipt(dispatchedEventChoiceId, "SUPPRESSED", dispatchCause)
            if (kind == LabyrinthPostEntryActionKind.SELECT_ROLE_REWARD && roleDispatchToken != null &&
                roleRewardRound.notExecuted(roleDispatchToken, clock())) roleRewardChoiceCommitted = false
            postEntryAttempts = (postEntryAttempts - 1).coerceAtLeast(0)
            lastPostEntryActionAt = Long.MIN_VALUE
            if (kind == LabyrinthPostEntryActionKind.SELECT_EVENT || kind == LabyrinthPostEntryActionKind.ADVANCE_EVENT_ANIMATION) {
                eventActionAttempts = (eventActionAttempts - 1).coerceAtLeast(0)
            }
            if (kind == LabyrinthPostEntryActionKind.ADVANCE_CHARACTER_ACQUISITION) {
                characterAcquisitionClicks = (characterAcquisitionClicks - 1).coerceAtLeast(0)
                lastCharacterAcquisitionActionAt = Long.MIN_VALUE
            }
        }) {
            if (kind == LabyrinthPostEntryActionKind.SELECT_ROLE_REWARD &&
                (activeSessionId != sessionId || activeRunStartedAt != selectedRewardStartedAt ||
                    roleDispatchToken == null || !roleRewardRound.isCurrent(roleDispatchToken))) return@launchKernelInput
            val executor = actionExecutor
            val tap = AutomationAction.Tap(
                ScreenPoint(
                    x = rect.left + rect.width / 2f,
                    y = rect.top + rect.height / 2f,
                ),
            )
            executorEntered = true
            authorization?.dispatch()
            val dispatched = if (dispatchCause != null && dispatchedEventChoiceId != null)
                eventDomain.dispatched(dispatchedEventChoiceId, dispatchCause) else null
            var probeExecutedAt: Long? = null
            val actionResult = try {
                val result = if (executor == null) AutomationActionResult.Rejected(tap, "动作执行器不可用")
                else executeBalancedAction(executor, sessionId, tap, shopPlan?.validThroughMillis ?: Long.MAX_VALUE)
                if (onProbeFinished != null && result is AutomationActionResult.Executed) probeExecutedAt = clock()
                result
            } finally {
                onProbeFinished?.invoke(probeExecutedAt)
            }
            recordDomainReceipt(actionResult)
            if (dispatched != null && dispatchedEventChoiceId != null) {
                val receipt = eventDomain.receipt(dispatchedEventChoiceId, actionResult.javaClass.simpleName, dispatched)
                if (actionResult is AutomationActionResult.Executed) {
                    kernelEventReceipt = receipt
                    kernelRouteCause = receipt
                }
            }
            if (activeSessionId != sessionId || activeRunStartedAt != selectedRewardStartedAt) return@launchKernelInput
            if (actionResult is AutomationActionResult.Executed) lastBattleRosterSwipeAt = null
            if (actionResult is AutomationActionResult.Executed && activeNodeType == LabyrinthNodeTypes.SHOP && shopDispatch == null) {
                val landedAt = clock()
                shopDomain.onImprintRewardClosed(kind, landedAt)?.let { settleMillis ->
                    invalidateShopEvidence(settleMillis = settleMillis)
                    if (kind == LabyrinthPostEntryActionKind.CLOSE_CHARACTER_JOINED && ledgerPurchase?.choiceImprint != null)
                        commitLedgerPurchase(landedAt)
                }
            }
            if (kind == LabyrinthPostEntryActionKind.SELECT_ROLE_REWARD &&
                (roleDispatchToken == null || !roleRewardRound.isCurrent(roleDispatchToken))) return@launchKernelInput
            if (kind == LabyrinthPostEntryActionKind.SELECT_ROLE_REWARD && actionResult !is AutomationActionResult.Executed) {
                val currentRound = synchronized(roleDecisionPublishLock) {
                    roleDispatchToken?.let { if (balancedMode && roleRewardRound.isCurrent(it) && roleRewardRound.retryReady()) true
                        else roleRewardRound.notExecuted(it, clock()) } == true
                }
                if (!currentRound) return@launchKernelInput
                roleRewardChoiceCommitted = false
            }
            if (actionResult !is AutomationActionResult.Executed) noteBlocked()
            when (actionResult) {
                is AutomationActionResult.Executed -> {
                    resetPostEntryStall()
                    lastPostEntryActionLandedAt = clock()
                    if (shopDispatch != null) {
                        invalidateShopEvidence(settleMillis = shopScan.effectiveSettleMillis)
                        if (kind == LabyrinthPostEntryActionKind.SHOP_CLOSE_PURCHASE_COMPLETE) {
                            lastPublishedShopPathBTarget = null
                        }
                        if (kind == LabyrinthPostEntryActionKind.SHOP_BUY_RELIC || kind == LabyrinthPostEntryActionKind.SHOP_BUY_IMPRINT) {
                            ledgerPurchase = LedgerPurchase("purchase:${currentLedgerNode()?.blockId}:$timestampMillis",
                                shopPurchaseRelicId ?: shopPurchaseRoleImprintLabel,
                                plannedShopImprintIsChoice.takeIf { kind == LabyrinthPostEntryActionKind.SHOP_BUY_IMPRINT },
                                plannedShopImprintIsFestival.takeIf { kind == LabyrinthPostEntryActionKind.SHOP_BUY_IMPRINT })
                            ledgerPurchaseIsRelic = kind == LabyrinthPostEntryActionKind.SHOP_BUY_RELIC
                        }
                        if (kind == LabyrinthPostEntryActionKind.SHOP_CLOSE_PURCHASE_COMPLETE) {
                            // Even an unidentified relic has a confirmed purchase and an unknown debit.
                            commitLedgerPurchase(lastPostEntryActionLandedAt)
                        }
                        if (kind == LabyrinthPostEntryActionKind.SHOP_REFRESH &&
                            (shopReceipt == null || shopReceipt?.reasonCode == "refresh_baseline_invalid")) {
                            finishFromPlanner(sessionId, "刷新输入已执行但缺少可信基线，停止并核账", stopImmediately = true)
                            return@launchKernelInput
                        }
                    }
                    if (kind == LabyrinthPostEntryActionKind.EVENT_FREE_ROLE_SELECT && eventFreeRoleCandidateId != null) {
                        eventFreeRoleSelectedCharacterIds += eventFreeRoleCandidateId
                        eventFreeRoleLastSelectAt = clock()
                    }
                    if (eventFreeRoleConfirm) {
                        // Whatever opened this picker has now been answered.
                        clearShopChoiceImprintRolePending()
                        val confirmed = eventFreeRoleConfirmIds.ifEmpty { listOfNotNull(eventFreeRoleCandidateId) }
                        if (confirmed.isNotEmpty()) {
                            synchronized(pendingAcquiredCharacterIds) {
                                pendingAcquiredCharacterIds += confirmed
                                pendingAcquiredCharacterId = pendingAcquiredCharacterIds.firstOrNull()
                            }
                            pendingEventFreeRoleConfirmIds = confirmed.toList()
                        }
                    }
                    if (kind == LabyrinthPostEntryActionKind.SELECT_EVENT) {
                        eventChoiceCommitted = true
                        eventChoiceCommittedAt = clock()
                        eventOcrSubmittedAt = eventChoiceCommittedAt
                        invalidateEventPermission("event_submitted")
                        eventChoiceCommittedChoiceId = dispatchedEventChoiceId
                        eventCompletionPendingSettle = true
                        eventCompletionFirstNodeSelectionAt = Long.MIN_VALUE
                        eventCompletionNodeSelectionFrames = 0
                        pendingLedgerChoice = PendingLedgerChoice(currentLedgerNode()?.blockId,
                            dispatchedEventId, dispatchedEventChoiceId, eventChoiceCommittedAt)
                    }
                    if (kind == LabyrinthPostEntryActionKind.SELECT_RELIC) {
                        relicChoiceCommitted = true
                        relicChoiceCommittedAt = clock()
                    }
                    if (kind == LabyrinthPostEntryActionKind.SELECT_ROLE_REWARD) {
                        val currentToken = roleDispatchToken ?: return@launchKernelInput
                        var alreadyBooked = false
                        val currentRound = synchronized(roleDecisionPublishLock) {
                            if (!roleRewardRound.inputFinished(currentToken, clock())) false else {
                                roleRewardChoiceCommitted = true
                                committedRoleRewardSelectionSignature = roleRewardSelectionSignature
                                roleRewardBatchActive = true
                                alreadyBooked = roleRewardRoundAcquisitionBooked
                                if (!alreadyBooked) {
                                    roleRewardSelectedCharacterId?.let { selectedId ->
                                        pendingLedgerUnit = selectedId
                                        synchronized(pendingAcquiredCharacterIds) {
                                            pendingAcquiredCharacterIds += selectedId
                                            pendingAcquiredCharacterId = pendingAcquiredCharacterIds.firstOrNull()
                                        }
                                    }
                                }
                                true
                            }
                        }
                        if (!currentRound) return@launchKernelInput
                        if (!alreadyBooked) {
                            selectedReward?.let { selected ->
                                val match = selectedRewardMatch ?: LabyrinthCharacterMatch(
                                    slotId = "role_reward_selected", characterId = selected.characterId,
                                    displayName = selected.displayName, confidence = ROLE_REWARD_STRONG_ICON_CONFIDENCE,
                                    screenRect = rect, trusted = true,
                                )
                                persistenceMutex.withLock {
                                    if (activeSessionId != sessionId || activeRunStartedAt != selectedRewardStartedAt ||
                                        !roleRewardRound.isCurrent(currentToken)) return@withLock
                                    val persisted = runCatching {
                                        runStateStore?.recordPage(
                                            accountId = selectedRewardAccountId,
                                            page = LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION.name,
                                            characters = listOf(match), nowMillis = clock(),
                                            expectedStartedAt = selectedRewardStartedAt,
                                        )
                                    }.onFailure {
                                        if (it is kotlinx.coroutines.CancellationException) throw it
                                        runCatching { AppLogger.e("LabyrinthEntry", "Selected role persistence failed; retain joined recognition", it) }
                                    }
                                    synchronized(roleDecisionPublishLock) {
                                        if (activeSessionId == sessionId && activeRunStartedAt == selectedRewardStartedAt &&
                                            roleRewardRound.isCurrent(currentToken)) {
                                            _state.value = _state.value.copy(
                                                joinedCharacters = persisted.getOrNull()?.joinedCharacters ?: LabyrinthRosterMerger.merge(
                                                    _state.value.joinedCharacters, listOf(match), clock(),
                                                ),
                                            )
                                            if (persisted.isSuccess) {
                                                alphaRupeeLedger.onAssetsConfirmed(listOf(selected.characterId), emptyList(), clock(), currentLedgerNode()?.blockId)
                                                if (pendingLedgerUnit == selected.characterId) pendingLedgerUnit = null
                                                skippedRoleRewardJoinedRemaining++
                                                skipRoleRewardJoinedRecognition = true
                                                roleRewardRoundAcquisitionBooked = true
                                            } else {
                                                skipRoleRewardJoinedRecognition = skippedRoleRewardJoinedRemaining > 0
                                            }
                                            synchronized(pendingAcquiredCharacterIds) {
                                                pendingAcquiredCharacterIds.remove(selected.characterId)
                                                pendingAcquiredCharacterId = pendingAcquiredCharacterIds.firstOrNull()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (!roleRewardRound.isCurrent(currentToken)) return@launchKernelInput
                    }
                    when (kind) {
                        LabyrinthPostEntryActionKind.EX_CLOSE_DETAIL -> {
                            exEncounter.detailClosed()
                        }
                        LabyrinthPostEntryActionKind.BATTLE_FAILURE_NEXT -> {
                            // "下一步" advances the relic-revive chain, it does not retry: spending
                            // the retry budget or clearing the failed-team books here would book the
                            // run wrongly. Reset the wait and frame budget for "遗物效果结果".
                            if (canTriggerRelic50002Revive()) {
                                val node = currentLedgerNode()
                                val encounter = node?.let { alphaRupeeLedger.encounterKey(it.blockId) } ?: "unlocated"
                                alphaRupeeLedger.onReviveConsumed(encounter, clock(), node?.blockId, node?.area)
                                battleRelicReviveConsumed = true
                                forkReviewDirty.set(true)
                            }
                            resetBattleWait()
                            postEntryStableFrames = 0
                            postEntryAttempts = 0
                        }
                        LabyrinthPostEntryActionKind.BATTLE_RETRY,
                        LabyrinthPostEntryActionKind.BATTLE_RETRY_SWITCH_MULTI,
                        -> {
                            val submitted = synchronized(currentBattleTeamSignatures) { currentBattleTeamSignatures.toSet() }
                            val slot = nextBattleRetry(combatContext, submitted)
                            val unavailable = unavailableBattleCharacterIds
                            if (!awaitingRetryBattleAfterFailure) {
                                val switchToMulti = pendingSingleBossFallbackToMulti
                                val retry = battleDomain.commitHostRetry(switchToMulti, kernelRouteCause)
                                recordFollowUp(if (switchToMulti) FailureAction.RETRY_MULTI else FailureAction.RETRY)
                                synchronized(failedBattleTeamSignatures) {
                                    failedBattleTeamSignatures.clear()
                                    failedBattleTeamSignatures += retry.failedTeamSignatures - slot.retainedSignatures
                                }
                                synchronized(currentBattleTeamSignatures) { currentBattleTeamSignatures.retainAll(slot.retainedSignatures) }
                                synchronized(committedBattleCharacterIds) { committedBattleCharacterIds.retainAll(slot.retainedMembers) }
                                bossTeamMode = retry.bossTeamMode
                                battleRetryCount = retry.battleRetryCount
                                awaitingRetryBattleAfterFailure = retry.awaitingRetryBattleAfterFailure
                                if (switchToMulti) {
                                    shadowBattleRecorder.cancelPendingAttempt()
                                    bossFallbackMultiTeamActive = true
                                    pendingSingleBossFallbackToMulti = false
                                }
                            }
                            if (balancedMode && (battleRetryPlanning.busy || battleRetryPlanning.hasReady)) {
                                battleRetryPlanning.invalidate()
                            }
                            resetBattleWait()
                            clearPlannedBossModelTeams()
                            bossEditorTeamIndex = null
                            pendingBossTeamAdvance = null
                            bossEditorBlocked = false
                            bossEditorPreparationStage = if (combatContext?.kind == LabyrinthCombatKind.BOSS) {
                                LabyrinthBossEditorPreparationStage.TEAM_1
                            } else {
                                LabyrinthBossEditorPreparationStage.INACTIVE
                            }
                            confirmedBossTabs.clear()
                            preparedBossFirstTeamIds = emptyList()
                            bossMultiTeamTargetCount = null
                            combatContext = combatContext?.copy(teamIndex = slot.teamIndex)
                            lastBattleTeamRecommendationKey = null
                            lastBattleTeamRecommendationLog = null
                            lastBattleTeamSelectionPlanLog = null
                            resetBattleTeamExecutionTracking()
                            resetBattleTeamMembershipTracking()
                            missingBattleRosterIds = unavailable
                            postEntryStableFrames = 0
                            postEntryAttempts = 0
                        }
                        LabyrinthPostEntryActionKind.SHOP_REFRESH,
                        LabyrinthPostEntryActionKind.SHOP_CONFIRM_REFRESH -> {
                            postEntryStableFrames = 0
                            postEntryAttempts = 0
                        }
                        LabyrinthPostEntryActionKind.CLOSE_CHARACTER_JOINED -> {
                            synchronized(roleDecisionPublishLock) {
                                if (skippedRoleRewardJoinedRemaining > 0) {
                                    skippedRoleRewardJoinedRemaining = (skippedRoleRewardJoinedRemaining - maxOf(1, lastJoinedObservedSlotCount)).coerceAtLeast(0)
                                    skipRoleRewardJoinedRecognition = skippedRoleRewardJoinedRemaining > 0
                                } else {
                                    skipRoleRewardJoinedRecognition = false
                                }
                            }
                            joinedPopup.afterClose()
                            freeRoleJoinedAccountedIds = emptySet()
                            if (!roleRewardBatchActive) {
                                clearCharacterAcquisitionContext()
                            } else {
                                // More joined popups may follow immediately with the same page state.
                                // Keep the batch/fallback alive and refresh only its progress timeout.
                                characterAcquisitionStartedAt = timestampMillis
                            }
                        }
                        LabyrinthPostEntryActionKind.CLOSE_ITEM_REWARD -> {
                            resetRelicRewardObservation()
                            if (characterAcquisitionActive && !roleRewardBatchActive) clearCharacterAcquisitionContext()
                        }
                        else -> Unit
                    }
                    if (activeSessionId == sessionId) {
                        val current = _state.value
                        _state.value = current.copy(
                            actionCount = current.actionCount + 1,
                            lastActionLabel = label,
                            pendingAcquiredCharacterId = pendingAcquiredCharacterId,
                            message = "已执行：$label",
                        )
                        overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                    }
                }

                is AutomationActionResult.Rejected -> {
                    if (shopPurchaseRelicId != null) shopDomain.clearPlannedPurchase(::cancelShopRelicAcquisition)
                    if (actionResult.reason == GAME_NOT_FOREGROUND_REASON) {
                        postEntryAttempts = (postEntryAttempts - 1).coerceAtLeast(0)
                        if (kind == LabyrinthPostEntryActionKind.ADVANCE_CHARACTER_ACQUISITION) {
                            characterAcquisitionClicks = (characterAcquisitionClicks - 1).coerceAtLeast(0)
                        }
                        publishWaitingForGameForeground(sessionId)
                    } else {
                        stopFromRunLogic("点击被拒绝：${actionResult.reason}")
                    }
                }
                AutomationActionResult.StaleSession -> Unit
                AutomationActionResult.Paused -> Unit
                is AutomationActionResult.DryRun -> Unit
            }
        }
    }

    private fun restoreSettlementProgress() {
        settlementDomain.restoreProgress(postBossStage, postBossStartedAt, postBossUnknownAttempts, postBossChestObserved)
    }

    private fun mirrorSettlementProgress() {
        postBossStage = settlementDomain.stage
        postBossStartedAt = settlementDomain.startedAt
        postBossUnknownAttempts = settlementDomain.unknownAttempts
        postBossChestObserved = settlementDomain.chestObserved
    }

    private fun beginFinalSettlement(timestampMillis: Long) {
        restoreSettlementProgress()
        settlementDomain.beginFinalSettlement(timestampMillis, kernelRouteCause ?: eventDomain.currentFrame)
        mirrorSettlementProgress()
    }

    /** Only closing the final item popup and observing the idle maze home completes a run. */
    private fun markRunCleared(sessionId: AutomationSessionId) {
        if (activeSessionId != sessionId) return
        postBossStage = LabyrinthPostBossStage.WAITING_FOR_DAWN_HOME
        val current = _state.value
        val progress = current.routeProgress ?: LabyrinthRouteProgress(
            currentArea = 0,
            visitedCount = 0,
            routeNodeCount = routeNodeCount,
        )
        currentLedgerNode()?.let { recordLedgerClear(it, clock()) }
        val recordId = scoreRecordId(sessionId)
        val resolvedScore = runScoreCollector.score
            ?: supplementedActiveRunScore?.takeIf { it.first == recordId }?.second
            ?: externalRunScoreProvider?.invoke(currentRunId, sessionId)
        val summary = LabyrinthRunSummary(runStartedAt, clock(), resolvedScore, startedMidRun)
        val finalConfirmedPts = validatedRoute?.difficulty?.let { diff ->
            val settings = com.landosol.toolbox.labyrinth.kernel.planning.ScoreSettings.currentOfficial()
            if (diff in settings.scoreRates) com.landosol.toolbox.labyrinth.kernel.planning.computeFinalScore(
                settings, diff, alphaRupeeLedger.confirmedCounts(),
            ) else null
        }
        val previousStatus = current.scoreTargetStatus
        val lastUpper = previousStatus?.hardUpperBound?.takeIf { it > 0L }
        val deltaConfirmed = if (resolvedScore != null && finalConfirmedPts != null) resolvedScore - finalConfirmedPts else null
        val deltaUpper = if (resolvedScore != null && lastUpper != null && lastUpper != Long.MAX_VALUE) resolvedScore - lastUpper else null
        val targetScore = activeRunTargetScore.coerceAtLeast(0L)
        val settledStatus = if (resolvedScore != null || finalConfirmedPts != null || previousStatus != null) {
            val confirmed = finalConfirmedPts ?: previousStatus?.confirmedPts ?: resolvedScore ?: 0L
            val reason = settledScoreReason(resolvedScore, finalConfirmedPts ?: previousStatus?.confirmedPts)
            LabyrinthScoreTargetStatus(
                targetScore = targetScore,
                confirmedPts = confirmed,
                expectedScore = previousStatus?.expectedScore,
                hardUpperBound = lastUpper ?: confirmed,
                probReachTarget = if (targetScore > 0L) resolvedScore?.let { if (it >= targetScore) 1.0 else 0.0 } else null,
                willRetire = false,
                usedModel = previousStatus?.usedModel == true,
                reason = reason,
                expectedTimeSec = 0.0,
                settledScore = resolvedScore,
            )
        } else null
        _state.update { latest ->
            val effectiveScore = resolvedScore
                ?: latest.scoreTargetStatus?.settledScore
                ?: latest.runSummary?.score
                ?: supplementedActiveRunScore?.takeIf { it.first == recordId }?.second
            val effectiveSummary = if (effectiveScore == summary.score) summary else summary.copy(score = effectiveScore)
            val effectiveStatus = settledStatus?.let { status ->
                if (effectiveScore == status.settledScore) {
                    status
                } else {
                    status.copy(
                        settledScore = effectiveScore,
                        probReachTarget = if (targetScore > 0L) effectiveScore?.let { if (it >= targetScore) 1.0 else 0.0 } else null,
                        reason = settledScoreReason(effectiveScore, finalConfirmedPts ?: previousStatus?.confirmedPts),
                    )
                }
            }
            latest.copy(
                routeProgress = progress.copy(complete = true),
                runSummary = effectiveSummary,
                scoreTargetStatus = effectiveStatus,
            )
        }
        nodeLog(
            "run-result-complete durationMs=${summary.durationMillis} score=${summary.score ?: "unread"} " +
                "confirmed=${finalConfirmedPts ?: "n/a"} lastUpper=${lastUpper ?: "n/a"} " +
                "deltaConfirmed=${deltaConfirmed ?: "n/a"} deltaUpper=${deltaUpper ?: "n/a"}",
        )
        pendingTerminalOutcome = LabyrinthRunTerminalOutcome.CLEARED
        finishFromPlannerWithoutIncident(sessionId, "已完成最终结算并返回黎明界主页 · ${summary.description()}")
    }

    private fun anchorRect(result: LabyrinthEntryFrameResult, anchorId: String): EntryPixelRect? =
        result.anchorMatches[anchorId]
            ?.takeIf { it.score >= POST_ENTRY_ANCHOR_MIN_SCORE }
            ?.rect

    /** 把 1920x1080 参考坐标按当前帧尺寸换算成一个小点击框。 */
    /** The picker has been answered, or the run left the shop without one appearing. */
    private fun clearShopChoiceImprintRolePending() {
        resetFreeRoleSearch()
        shopDomain.clearChoiceImprintRolePending()
    }

    private fun resetNodeExecutionState() = resetNodeExecutionStateWithStatus(preserveScoreTargetStatus = false)

    private fun resetNodeExecutionStateWithStatus(preserveScoreTargetStatus: Boolean) {
        clearBattleCompletionSettle()
        nodeMoveConfirmationInFlightBlockId = null
        lastEventChoiceOnBlock = null
        pendingEventFreeRoleConfirmIds = emptyList()
        freeRoleJoinedAccountedIds = emptySet()
        joinedPopup.reset()
        forkReviewDirty.set(false)
        lastPseudoForkKey = null
        lastBudgetExhaustedForkKey = null
        lastPublishedShopPathBTarget = null
        nodeActionEvidence.reset()
        nodeEvidenceFrameWidth = 0
        nodeEvidenceFrameHeight = 0
        nodeConflictRecovery.reset()
        resetBattleWait()
        resetExEncounter()
        pendingLedgerUnit = null
        pendingLedgerChoice = null
        ledgerPurchase = null
        ledgerPurchaseIsRelic = false
        syncAlphaRupeeState()
        shadowBattleRecorder.reset()
        plannedShopImprintIsChoice = null
        plannedShopImprintIsFestival = null
        eventFreeRoleSelectedCharacterIds.clear()
        eventFreeRoleLastSelectAt = Long.MIN_VALUE
        eventFreeRoleObservedSelectedCount = 0
        resetFreeRoleSearch()
        resetEventFreeRoleProgress()
        nodeSession = null
        nodeInitStarted.set(false)
        nodeInitFailedReason = null
        finalBossLocalizationStartedAt = Long.MIN_VALUE
        entryPhaseComplete = false
        initialStartExecuted = false
        initial1088HandoffEvidence.reset()
        initial1088RecoveryGate.reset()
        initial1088EvidenceLogs.reset()
        initial1088RecoveryLogs.reset()
        resetPendingNodeClickStability()
        resetStrongRouteTargetBinding()
        pendingNodeTransition = null
        nodeEntryMismatchFrames = 0
        nodeEntryMismatchPage = null
        confirmedNodeEntryReceipt = null
        nodeTapAttempts = 0
        moveConfirmation.resetConfirmation()
        nodeScrollAttempts = 0
        resetNodeRecoveryNudgeTracking()
        resetNodeScrollSearchGate()
        lastNodeScrollSourceSignature = null
        nodeViewportScanner.reset()
        lastNodeActionAt = Long.MIN_VALUE
        nodeErrorStreak = 0
        routeNodeCount = 0
        lastPostEntryState = null
        postEntryStableFrames = 0
        postEntryStableSince = Long.MIN_VALUE
        postEntryObservedForcedFrame = false
        postEntryAttempts = 0
        lastPostEntryActionAt = Long.MIN_VALUE
        lastPostEntryActionPage = null
        lastPostEntryActionLandedAt = Long.MIN_VALUE
        postEntryUnknownSince = Long.MIN_VALUE
        actionInFlightSince = Long.MIN_VALUE
        resetPostEntryStall()
        pendingRelicSelection = null
        relicChoiceCommitted = false
        relicChoiceCommittedAt = Long.MIN_VALUE
        relicChoiceCommitAttempts = 0
        relicFocusMark = null
        relicStackLedger.clear()
        relicIdentityGate.clear()
        relicRewardIdentityGate.clear()
        resetRelicRewardObservation()
        openingRelicBaselineKnown = false
        cancelledRelicAcquisitions.clear()
        relicAcquisitionGate.reset()
        activeRunStartedAt = null
        invalidateRelicEvidence(clock())
        clearCharacterAcquisitionContext()
        clearRoleRewardBatchTracking()
        existingRunResumeHandoffArmed = false
        postBossStage = LabyrinthPostBossStage.NONE
        postBossChestObserved = false
        postBossUnknownAttempts = 0
        postBossStartedAt = Long.MIN_VALUE
        combatContext = null
        lastBattleTeamRecommendationKey = null
        lastBattleTeamRecommendationLog = null
        lastBattleTeamSelectionPlanLog = null
        resetBattleTeamExecutionTracking()
        // 会话/账号边界：特别装备轮次与「上一场普通战斗的编组记忆」都属于**这一次运行**的状态。
        // 应用复用同一个会话对象跑下一个账号，不能把上一轮的 stage（可能正停在 DONE，于是新账号的
        // 第一场直接跳过穿戴）、旧轮次的超时起点、或上一场的普通编组记忆带过去。
        // 这条重置只在 start()/stop() 走这里，普通战斗之间不会触发，所以「编组未变则跳过」照常生效。
        resetSpecialEquipmentRound()
        lastNormalBattleTeamSignature = null
        pendingBattleTeamAction = null
        bossSwitchRecoveryPending = false
        lastBossTabDiagnostic = null
        battleTeamActionUnconfirmedAttempts = 0
        battleTeamActionStopReason = null
        battleTeamPageStallSince = Long.MIN_VALUE
        synchronized(committedBattleCharacterIds) { committedBattleCharacterIds.clear() }
        resetBattleRetryTracking()
        bossEditorTeamIndex = null
        pendingBossTeamAdvance = null
        bossEditorBlocked = false
        bossEditorPreparationStage = LabyrinthBossEditorPreparationStage.INACTIVE
        confirmedBossTabs.clear()
        preparedBossFirstTeamIds = emptyList()
        bossMultiTeamTargetCount = null
        activeNodeType = null
        activeNodeArea = null
        activeShopBlockId = null
        eventActionAttempts = 0
        activeNodeArea = null
        activeRunTargetScore = 0L
        invalidateScoreTargetCache()
        _state.update { current ->
            current.copy(
                combatContext = null,
                battleTeamRecommendation = null,
                battleTeamRecommendationUnavailableReason = null,
                battleTeamSelectionPlan = null,
                scoreTargetStatus = if (preserveScoreTargetStatus) current.scoreTargetStatus else null,
            )
        }
        resetReturnedToStartTracking()
        reentryRequiresActiveRun = false
        reentryInterruptedInFinalSettlement = false
        resetSessionRecoveryTracking()
    }

    private fun clearCharacterAcquisitionContext() {
        characterAcquisitionActive = false
        characterAcquisitionClicks = 0
        characterAcquisitionStartedAt = Long.MIN_VALUE
        lastCharacterAcquisitionActionAt = Long.MIN_VALUE
    }

    private fun clearRoleRewardBatchTracking() = synchronized(roleDecisionPublishLock) {
        roleRewardRound.reset()
        lockedRoleRewardDecision = null
        skipRoleRewardJoinedRecognition = false
        skippedRoleRewardJoinedRemaining = 0
        roleRewardDecisionCacheKey = null
        roleRewardBatchActive = false
        roleRewardChoiceCommitted = false
        roleRewardCommitAttempts = 0
        roleRewardRoundAcquisitionBooked = false
        committedRoleRewardSelectionSignature = null
        roleRewardJoinedSequenceStarted = false
        lastObservedRoleRewardSelectionSignature = null
        waitingForManualRoleSelection = false
        synchronized(pendingAcquiredCharacterIds) {
            pendingAcquiredCharacterIds.clear()
            pendingAcquiredCharacterId = null
        }
    }

    private fun resetNodeSelectionSteady() {
        nodeSelectionSteadyFirstAt = Long.MIN_VALUE
        nodeSelectionSteadyFrames = 0
    }

    private fun handleNodeSelectionFrame(
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
        frameWidth: Int,
        frameHeight: Int,
        timestampMillis: Long,
    ) {
        val visibleNodeRects = result.nodeClassifications.mapNotNull { it.screenRect }
        if (visibleNodeRects.isNotEmpty()) {
            lastNodeSwipeAvoidRects = visibleNodeRects
        }
        val session = nodeSession
        if (session == null) {
            maybeStartNodeInit(sessionId)
            return
        }
        // A reward animation may end on a map frame without a separately recognized close
        // page. Once the node page is back, the bounded portrait fallback must not leak into
        // the next node or keep tapping the map.
        if (characterAcquisitionActive) {
            clearCharacterAcquisitionContext()
        }
        // 关闭角色加入/奖励等弹窗后，地图会经历短暂的过渡动画。此时节点模板可能与
        // 弹窗残影同时命中，立即点击或滚图会把脏帧当成稳定地图。
        if (lastPostEntryActionAt != Long.MIN_VALUE &&
            timestampMillis - lastPostEntryActionAt < NODE_MAP_SETTLE_AFTER_POST_ACTION_MILLIS
        ) {
            resetNodeSelectionSteady()
            val message = "弹窗关闭后等待节点地图稳定"
            if (_state.value.message != message) {
                _state.value = _state.value.copy(message = message)
                overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
            }
            return
        }
        if (eventCompletionPendingSettle &&
            !labyrinthEventCompletionReady(
                firstNodeSelectionAtMillis = eventCompletionFirstNodeSelectionAt,
                stableFrames = eventCompletionNodeSelectionFrames,
                nowMillis = timestampMillis,
                settleMillis = EVENT_COMPLETION_REWARD_SETTLE_MILLIS,
                requiredFrames = EVENT_COMPLETION_STABLE_FRAMES,
            )
        ) {
            resetNodeSelectionSteady()
            val message = "事件结束，等待延迟奖励弹窗确认"
            if (_state.value.message != message) {
                _state.value = _state.value.copy(message = message)
                overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
            }
            return
        }
        val nodeState = session.getState()
        val settled = !battleCompletionPendingSettle && !eventCompletionPendingSettle &&
            pendingLedgerChoice == null && pendingNodeTransition == null
        if (!_state.value.dryRun && settled) currentLedgerNode()?.let { node ->
            if (recordLedgerClear(node, timestampMillis) && node.blockType == LabyrinthNodeTypes.EVENT) forkReviewDirty.set(true)
        }
        if (settled && result.nodeMoveConfirmation == null && postBossStage == LabyrinthPostBossStage.NONE) {
            observeMapHud(result, nodeState, timestampMillis)
            scheduleBackgroundScoreEvaluationIfReady(sessionId = sessionId, nodeState = nodeState, forMapProjection = false)
        }
        // The segmented scan uses the classification signature. The viewport tracker can also
        // use the pixel hash when no node can be classified.
        val viewportSignature = labyrinthNodeViewportSignature(result.nodeClassifications)
        val trackerSignature = result.nodeViewportSignature.ifBlank { viewportSignature }
        nodeLog(
            "node-frame size=${frameWidth}x${frameHeight} " +
                "area=${nodeState.currentArea} current=${nodeState.currentNodeId} " +
                "visited=${nodeState.visitedNodes.size} " +
                "classes=${describeNodeClassifications(result.nodeClassifications)}",
        )
        pendingNodeTransition?.let { pending ->
            val observedPending = pending.copy(
                nodeSelectionFramesSinceAction = pending.nodeSelectionFramesSinceAction + 1,
            )
            pendingNodeTransition = observedPending
            val waitStartedAt = pending.confirmationDispatchedAtMillis ?: pending.dispatchedAtMillis
            val timeout = if (pending.confirmationDispatchedAtMillis == null) {
                NODE_MOVE_CONFIRMATION_APPEAR_TIMEOUT_MILLIS
            } else {
                NODE_ENTRY_CONFIRMATION_TIMEOUT_MILLIS
            }
            val elapsedMillis = timestampMillis - waitStartedAt
            if (
                labyrinthKeepsPendingNodeTransition(
                    elapsedMillis = elapsedMillis,
                    timeoutMillis = timeout,
                    nodeSelectionFramesSinceAction = observedPending.nodeSelectionFramesSinceAction,
                )
            ) {
                val message = if (pending.confirmationDispatchedAtMillis == null) {
                    "已点击${pending.label}，等待移动确认弹窗"
                } else {
                    "已确认移动到${pending.label}，等待游戏进入节点"
                }
                if (_state.value.message != message) {
                    _state.value = _state.value.copy(message = message)
                }
                return
            }
            pendingNodeTransition = null
            moveConfirmation.resetConfirmation()
            resetPendingNodeClickStability()
            if (pending.confirmationDispatchedAtMillis != null) {
                finishFromPlanner(sessionId, "已确认移动到${pending.label}，回到地图仍未核实落点，已停止重复移动", stopImmediately = true)
                return
            }
            if (nodeTapAttempts >= MAX_NODE_TAP_ATTEMPTS) {
                if (lastUnconfirmedTapGroupTarget == pending.blockId) {
                    finishFromPlanner(sessionId, "${pending.label}连续两轮点击都未出现移动确认，已停止并保留诊断状态", stopImmediately = true)
                    return
                }
                lastUnconfirmedTapGroupTarget = pending.blockId
                nodeTapAttempts = 0
                requestNodeMapNudge(
                    sessionId = sessionId,
                    label = pending.label,
                    targetBlockId = pending.blockId,
                    frameWidth = frameWidth,
                    frameHeight = frameHeight,
                    timestampMillis = timestampMillis,
                    viewportSignature = viewportSignature,
                    avoidRects = lastNodeSwipeAvoidRects,
                    reason = "node-tap-not-confirmed",
                )
                if (activeSessionId == sessionId) {
                    _state.value = _state.value.copy(message = "节点多次点击未被确认；已切换为轻微移动地图后重新定位并重试：${pending.label}")
                }
                return
            }
            nodeLog(
                "node-transition-timeout target=${pending.label} " +
                    "elapsed=${elapsedMillis}ms " +
                    "nodeFrames=${observedPending.nodeSelectionFramesSinceAction} " +
                    "confirmationSent=${pending.confirmationDispatchedAtMillis != null} " +
                    "confirmationAttempts=${pending.confirmationAttempts} " +
                    "tapAttempts=$nodeTapAttempts/$MAX_NODE_TAP_ATTEMPTS " +
                    "page=${result.observation.state.name}",
                warning = true,
            )
            _state.value = _state.value.copy(message = "游戏未进入${pending.label}，准备重试同一节点")
            return
        }
        if (result.nodeMoveConfirmation == null && postBossStage == LabyrinthPostBossStage.NONE) {
            if (nodeSelectionSteadyFrames == 0) nodeSelectionSteadyFirstAt = timestampMillis
            nodeSelectionSteadyFrames++
            if (settled && labyrinthMidRunPlanningReady(
                    nodeSearchMode = result.nodeSearchMode,
                    visibleNodes = result.nodeClassifications,
                    steadyFrames = nodeSelectionSteadyFrames,
                    firstSteadyAt = nodeSelectionSteadyFirstAt,
                    nowMillis = timestampMillis,
                    hasFinalBossPlatform = session.directFinalBossTarget() != null && result.finalBossPlatforms.isNotEmpty(),
                )
            ) {
                maybeDynamicReplanAtFork(sessionId, session, nodeState)
                if (evaluateMidRunScoreTargetIfNeeded(sessionId, nodeState)) return
            }
        } else {
            resetNodeSelectionSteady()
        }
        // The processor skipped this frame's map scan because, when it looked, one of the two
        // gates above was still closed (see nodeScanConsumable). Both gates only open with time,
        // so this frame is normally caught above; the exception is a pending transition cleared
        // by an action coroutine in between. An unscanned frame carries no node evidence and
        // must not be read as "no nodes visible".
        if (result.nodeSearchMode == NODE_SEARCH_MODE_DEFERRED) return
        // Bind any current-frame ordinary-node evidence. The final-Boss-only fast path supplies
        // none: observing that empty mapping also invalidates old camera coordinates after a pan.
        val rawNodeAction = session.processClassifications(
            result.nodeClassifications, allowInactiveFallback = !battleCompletionPendingSettle,
        )
        if (nodePendingSegmentedScanAfterRearm && nodeRecoveryNudgeBlockId != session.getLastMatchResult()?.nextNode?.blockId) {
            nodePendingSegmentedScanAfterRearm = false
        }
        val conflictTargetId = (rawNodeAction as? NodeAction.TypeConflict)?.blockId
        val visuallyPlannedAction = if (nodeActionEvidence.isCurrentFrame(timestampMillis)) {
            nodeConflictRecovery.resolve(
                session = sessionId.toString(),
                action = rawNodeAction,
                visible = result.nodeClassifications,
                uniqueReachableRouteTarget = conflictTargetId != null &&
                    session.uniqueReachableRouteTarget()?.blockId == conflictTargetId,
            )
        } else {
            nodeConflictRecovery.reset()
            rawNodeAction
        }
        if (rawNodeAction is NodeAction.TypeConflict && visuallyPlannedAction is NodeAction.ClickNode) {
            nodeLog("node-conflict-recovery route=${visuallyPlannedAction.blockId} generic-route-bound stable=3+ rect=${visuallyPlannedAction.screenRect}")
        }
        session.getLastMatchResult()?.let { match ->
            val snapshot = nodeViewportScanner.observe(
                area = nodeState.currentArea,
                viewportSignature = trackerSignature,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                matchResult = match,
                viewportPixels = result.nodeViewportPixels,
            )
            val target = match.nextNode
            val current = _state.value
            _state.value = current.copy(
                frameTrace = current.frameTrace.copy(
                    nodeTargetBlockId = target?.blockId,
                    nodeTargetColumn = target?.column,
                    nodeTrackerReliable = snapshot?.geometryReliable,
                    nodeTrackerWorldLeft = snapshot?.viewportWorldLeft,
                    nodeTargetExpectedX = target?.let { nodeViewportScanner.expectedScreenCenterX(it.column) },
                ),
                nodeBindings = match,
            )
        }

        val directFinalBoss = session.directFinalBossTarget()
        val action: NodeAction
        if (directFinalBoss != null) {
            val predictedX = nodeViewportScanner.expectedScreenCenterX(directFinalBoss.column)
            val rect = finalBossPlatformClickRect(
                matches = result.finalBossPlatforms,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                predictedX = predictedX,
            )
            nodeLog(
                "node-direct-final-boss target=Boss#${directFinalBoss.blockId} " +
                    "area=${directFinalBoss.area} column=${directFinalBoss.column} " +
                    "predictedX=${predictedX?.let { "%.1f".format(it) } ?: "n/a"} " +
                    "platforms=${result.finalBossPlatforms} candidates=${result.finalBossPlatformCandidates} rect=$rect",
            )
            if (rect == null) {
                resetPendingNodeClickStability()
                publishRouteProgress(sessionId, session, nextLabel = "Boss#${directFinalBoss.blockId}", nextRect = null)
                if (finalBossLocalizationStartedAt == Long.MIN_VALUE) finalBossLocalizationStartedAt = timestampMillis
                if (!_state.value.dryRun &&
                    timestampMillis - finalBossLocalizationStartedAt >= NODE_TARGET_VISIBLE_MAX_WAIT_MILLIS
                ) {
                    requestNodeMapNudge(
                        sessionId = sessionId,
                        label = "Boss#${directFinalBoss.blockId}",
                        targetBlockId = directFinalBoss.blockId,
                        frameWidth = frameWidth,
                        frameHeight = frameHeight,
                        timestampMillis = timestampMillis,
                        viewportSignature = viewportSignature,
                        avoidRects = lastNodeSwipeAvoidRects,
                        reason = "final-boss-platform-not-localized",
                    )
                    finalBossLocalizationStartedAt = timestampMillis
                    return
                }
                _state.value = _state.value.copy(message = "最终Boss底座暂未可靠定位；保持节点页，稍后将轻微左右移动地图重新识别")
                return
            }
            finalBossLocalizationStartedAt = Long.MIN_VALUE
            action = NodeAction.ClickNode(
                blockId = directFinalBoss.blockId,
                blockType = directFinalBoss.blockType,
                screenRect = rect,
            )
        } else {
            finalBossLocalizationStartedAt = Long.MIN_VALUE
            action = visuallyPlannedAction
        }
        if (action !is NodeAction.ClickNode) {
            // "Stable frames" must be consecutive. A conflict/wait frame, or a target crop that
            // disappears, invalidates any click evidence accumulated before it.
            resetPendingNodeClickStability()
        }
        when (action) {
            is NodeAction.ClickNode -> {
                nodeLog(
                    "node-decision target=${LabyrinthNodeTypes.labelOf(action.blockType)}#${action.blockId} " +
                        "rect=${action.screenRect}",
                )
                nodeErrorStreak = 0
                onNodeClickPlanned(
                    sessionId = sessionId,
                    session = session,
                    action = action,
                    frameWidth = frameWidth,
                    frameHeight = frameHeight,
                    timestampMillis = timestampMillis,
                    viewportSignature = viewportSignature,
                )
            }

            is NodeAction.TypeConflict -> {
                val expected = LabyrinthNodeTypes.labelOf(action.expectedBlockType)
                val detected = LabyrinthNodeTypes.labelOf(action.detectedBlockType)
                val label = "$expected#${action.blockId}"
                nodeLog(
                    "node-decision TYPE_CONFLICT target=$label detected=$detected " +
                        "confidence=${"%.3f".format(action.confidence)} " +
                        "topology=${action.topologyBindingKind ?: "none"}/" +
                        "${action.topologyConfidence?.let { "%.3f".format(it) } ?: "n/a"} " +
                        "rect=${action.screenRect}",
                    warning = true,
                )
                // Every node type can be recovered when route-bound visual evidence is stable.
                // If the conflict remains ambiguous, actively perturb the background instead of
                // watching the same bad crop forever.
                nodeErrorStreak++
                publishRouteProgress(sessionId, session, nextLabel = label, nextRect = action.screenRect)
                val message = "节点类型待复核：视觉$detected / 路线$label，正在结合路线与当前画面自恢复"
                if (activeSessionId == sessionId) {
                    _state.value = _state.value.copy(message = message)
                    overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                }
                if (!_state.value.dryRun && nodeErrorStreak >= NODE_CONFLICT_NUDGE_STREAK) {
                    requestNodeMapNudge(
                        sessionId = sessionId,
                        label = label,
                        targetBlockId = action.blockId,
                        frameWidth = frameWidth,
                        frameHeight = frameHeight,
                        timestampMillis = timestampMillis,
                        viewportSignature = viewportSignature,
                        avoidRects = lastNodeSwipeAvoidRects,
                        reason = "persistent-type-conflict",
                    )
                }
            }

            NodeAction.WaitForLoad -> {
                nodeLog("node-decision wait-for-load")
                val waitTarget = session.getLastMatchResult()?.nextNode
                val waitLabel = waitTarget?.let { "${LabyrinthNodeTypes.labelOf(it.blockType)}#${it.blockId}" }
                publishRouteProgress(sessionId, session, nextLabel = waitLabel, nextRect = null)
                nodeErrorStreak++
                if (!_state.value.dryRun && waitTarget != null && nodeErrorStreak >= NODE_WAIT_NUDGE_STREAK) {
                    requestNodeMapNudge(
                        sessionId = sessionId,
                        label = waitLabel ?: "节点#${waitTarget.blockId}",
                        targetBlockId = waitTarget.blockId,
                        frameWidth = frameWidth,
                        frameHeight = frameHeight,
                        timestampMillis = timestampMillis,
                        viewportSignature = viewportSignature,
                        avoidRects = lastNodeSwipeAvoidRects,
                        reason = "route-target-visible-but-not-active",
                    )
                } else if (activeSessionId == sessionId && waitTarget != null) {
                    _state.value = _state.value.copy(message = "已定位路线目标但节点尚未稳定激活，继续识别；持续无变化时将轻微移动地图")
                }
            }

            NodeAction.Complete -> {
                publishRouteProgress(sessionId, session, nextLabel = null, nextRect = null, complete = false)
                if (_state.value.dryRun) {
                    _state.value = _state.value.copy(message = "路线节点回放完成")
                } else {
                    // The node graph can finish as soon as the final Boss node is accepted. The
                    // run is not complete yet: Congratulations, score, chest and final item
                    // pages still have to be consumed and the game must return to its idle home.
                    if (postBossStage == LabyrinthPostBossStage.NONE) {
                        beginFinalSettlement(timestampMillis)
                    }
                    _state.value = _state.value.copy(message = "路线节点已完成，等待最终结算链")
                }
            }

            is NodeAction.Error -> {
                nodeLog("node-decision error=${action.message}", warning = true)
                nodeErrorStreak++
                if (!_state.value.dryRun && nodeErrorStreak >= MAX_NODE_ERROR_STREAK) {
                    finishFromPlanner(sessionId, "路线执行连续失败：${action.message}")
                } else if (activeSessionId == sessionId) {
                    _state.value = _state.value.copy(message = "路线匹配失败：${action.message}")
                }
            }
        }
    }

    private fun maybeStartNodeInit(sessionId: AutomationSessionId) {
        if (!nodeInitStarted.compareAndSet(false, true)) return
        val loadRoute = routeLoader
        val loadTemplates = nodeTemplateLoader
        if (loadRoute == null || loadTemplates == null) {
            nodeInitFailedReason = "节点执行未配置"
            finishFromPlanner(sessionId, nodeInitFailedReason!!)
            return
        }
        val accountId = activeRunAccountId
        actionScope.launch {
            val failure: String? = run {
                val route = validatedRoute ?: runCatching { loadRoute(accountId) }.getOrElse { error ->
                    return@run "读取已保存路线失败：${error.message ?: "未知错误"}"
                } ?: return@run "未找到已保存路线，请先完成刷开局"
                if (activeSessionId != sessionId) return@launch
                validatedRoute = route
                bindLedger(route)
                loadRunScoreTarget()
                invalidateScoreTargetCache()
                if (route.allNodes.isEmpty()) {
                    return@run "已保存路线缺少完整地图数据，请重新刷取一次"
                }
                val templates = runCatching(loadTemplates).getOrElse { error ->
                    return@run "加载节点模板失败：${error.message ?: "未知错误"}"
                }
                val session = nodeSessionFactory()
                val routeNodes = route.toLabyrinthRoute().nodes
                val initializationFailure = runCatching {
                    session.initialize(
                        allNodes = route.toFullMap(),
                        route = routeNodes,
                        nodeTemplates = templates,
                        currentNodeId = route.currentBlockId,
                    )
                }.exceptionOrNull()
                if (initializationFailure != null) {
                    return@run "初始化节点会话失败：${initializationFailure.message ?: "未知错误"}"
                }
                if (!_state.value.dryRun && activeSessionId == sessionId) {
                    val currentAssets = _state.value
                    if (currentAssets.joinedCharacters.isNotEmpty() || currentAssets.observedRelics.isNotEmpty()) {
                        alphaRupeeLedger.onAssetsConfirmed(
                            currentAssets.joinedCharacters.map { it.characterId },
                            currentAssets.observedRelics.map { it.relicId },
                            clock(),
                            currentLedgerNode()?.blockId,
                        )
                    }
                    val cursor = routeNodes.indexOfFirst { it.blockId == route.currentBlockId }
                    if (cursor >= 0) {
                        routeNodes.take(cursor).forEach { recordLedgerClear(it, clock()) }
                        if (ledgerNode == null) ledgerNode = routeNodes[cursor]
                    }
                }
                routeNodeCount = routeNodes.size
                nodeSession = session
                null
            }
            if (activeSessionId != sessionId) return@launch
            if (failure != null) {
                nodeInitFailedReason = failure
                finishFromPlanner(sessionId, failure)
                return@launch
            } else {
                nodeSession?.let { initialized ->
                    val state = initialized.getState()
                    nodeLog(
                        "route-init area=${state.currentArea} current=${state.currentNodeId} " +
                            "visited=${state.visitedNodes.size} routeNodes=$routeNodeCount",
                    )
                }
                _state.value = _state.value.copy(
                    message = "路线已加载，开始节点${if (_state.value.dryRun) "回放" else "执行"}",
                )
                nodeSession?.let { publishRouteProgress(sessionId, it, nextLabel = null, nextRect = null) }
            }
            overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
        }
    }

    private fun onNodeClickPlanned(
        sessionId: AutomationSessionId,
        session: LabyrinthNodeSession,
        action: NodeAction.ClickNode,
        frameWidth: Int,
        frameHeight: Int,
        timestampMillis: Long,
        viewportSignature: String,
    ) {
        val label = "${LabyrinthNodeTypes.labelOf(action.blockType)}#${action.blockId}"
        publishRouteProgress(sessionId, session, nextLabel = label, nextRect = action.screenRect)
        if (_state.value.dryRun) return

        val rect = action.screenRect
        if (rect == null) {
            resetPendingNodeClickStability()
            nodeLog("node-target-offscreen target=$label viewport=$viewportSignature")
            searchMissingNodeTarget(sessionId, session, action.blockId, label, frameWidth, frameHeight, timestampMillis, viewportSignature)
            return
        }
        if (!nodeActionEvidence.isCurrentFrame(timestampMillis)) {
            resetPendingNodeClickStability()
            nodeConflictRecovery.reset()
            traceReject("node-current-frame-unverified")
            return
        }
        val lastMatchResult = session.getLastMatchResult()
        val targetMapping = lastMatchResult?.visibleNodes
            ?.filter { it.blockId == action.blockId && it.screenRect == rect }
            ?.maxByOrNull { it.topologyConfidence ?: 0.0 }
        val targetColumnCount = targetMapping?.let { mapping ->
            lastMatchResult.columnNodeCounts[com.landosol.toolbox.labyrinth.node.NodeColumnKey(area = (mapping.blockId / 10_000).toInt(), column = mapping.column)]
        }
        val strongOrdered = targetMapping?.let {
            labyrinthNodeMappingHasStrongOrderedTopology(it, columnNodeCount = targetColumnCount)
        } == true
        if (strongRouteTargetBindingBlockId != action.blockId) {
            resetStrongRouteTargetBinding()
        }
        if (
            labyrinthNodeClickContradictsRecentStrongBinding(
                rememberedRect = strongRouteTargetBindingRect,
                rememberedAtMillis = strongRouteTargetBindingAtMillis,
                nowMillis = timestampMillis,
                memoryMillis = NODE_STRONG_BINDING_MEMORY_MILLIS,
                candidateRect = rect,
                candidateHasStrongOrderedTopology = strongOrdered,
            )
        ) {
            strongBindingContradictionCount++
            if (strongBindingContradictionSinceMillis == Long.MIN_VALUE) {
                strongBindingContradictionSinceMillis = timestampMillis
            }
            val contradictionElapsed = (timestampMillis - strongBindingContradictionSinceMillis).coerceAtLeast(0L)
            // Count alone is the fallback for a source that provides a constant capture timestamp.
            val enoughHolds = strongBindingContradictionCount >= NODE_STRONG_BINDING_WATCHDOG_MAX_HOLDS &&
                (timestampMillis == strongBindingContradictionSinceMillis || contradictionElapsed >= NODE_STRONG_BINDING_MIN_HOLD_MILLIS)
            if (enoughHolds || contradictionElapsed >= NODE_STRONG_BINDING_WATCHDOG_MILLIS) {
                nodeLog(
                    "node-strong-binding-watchdog-expired target=$label holds=$strongBindingContradictionCount " +
                        "elapsed=${contradictionElapsed}ms action=reset-strong-binding",
                    warning = true,
                )
                resetStrongRouteTargetBinding()
            } else {
                resetPendingNodeClickStability()
                val source = when {
                    targetMapping?.routeSemanticRepair == true -> "semantic-repair"
                    else -> targetMapping?.topologyBindingKind?.name ?: "none"
                }
                nodeLog(
                    "node-click-held target=$label reason=weak-rebinding-contradicts-strong-column " +
                        "strongRect=$strongRouteTargetBindingRect candidateRect=$rect source=$source " +
                        "age=${timestampMillis - strongRouteTargetBindingAtMillis}ms " +
                        "holds=$strongBindingContradictionCount/$NODE_STRONG_BINDING_WATCHDOG_MAX_HOLDS",
                    warning = true,
                )
                traceReject("node-weak-rebinding")
                if (activeSessionId == sessionId) {
                    _state.value = _state.value.copy(
                        message = "$label 刚以完整列定位，当前帧仅剩单个候选且位置不同；不采信，等待完整列重新出现",
                    )
                }
                return
            }
        }
        if (strongOrdered) {
            strongRouteTargetBindingBlockId = action.blockId
            strongRouteTargetBindingRect = rect
            strongRouteTargetBindingAtMillis = timestampMillis
            strongBindingContradictionCount = 0
            strongBindingContradictionSinceMillis = Long.MIN_VALUE
        }
        // 同一目标和同一物理位置需连续多帧稳定才允许点击。模板窗口明显跳动时重新计数，
        // 避免把前一帧的正确底座与后一帧落在底栏附近的噪声框累计在一起。
        val stableTarget = mapDomain.trackRouteTarget(
            MapRouteStability(pendingNodeClickBlockId, pendingNodeClickRect, pendingNodeClickStableFrames),
            MapNodeTarget(action.blockId, action.blockType), rect,
        )
        pendingNodeClickBlockId = stableTarget.nodeId
        pendingNodeClickRect = stableTarget.rect
        pendingNodeClickStableFrames = stableTarget.frames
        if (pendingNodeClickStableFrames < NODE_CLICK_STABLE_FRAMES) {
            traceReject("node-stable-frames:$pendingNodeClickStableFrames/$NODE_CLICK_STABLE_FRAMES")
            return
        }
        if (lastNodeActionAt != Long.MIN_VALUE &&
            timestampMillis - lastNodeActionAt < NODE_CLICK_INTERVAL_MILLIS
        ) {
            traceReject("node-cooldown:${timestampMillis - lastNodeActionAt}/$NODE_CLICK_INTERVAL_MILLIS")
            return
        }
        val invalidRectReason = when {
            rect.left < 0 || rect.top < 0 -> "negative"
            rect.left + rect.width > frameWidth || rect.top + rect.height > frameHeight ->
                "out-of-bounds"
            else -> null
        }
        if (invalidRectReason != null) {
            nodeLog(
                "node-target-invalid target=$label reason=$invalidRectReason rect=$rect " +
                    "frame=${frameWidth}x${frameHeight} viewport=$viewportSignature",
                warning = true,
            )

            searchMissingNodeTarget(sessionId, session, action.blockId, label, frameWidth, frameHeight, timestampMillis, viewportSignature)
            return
        }
        resetNodeScrollSearchGate()
        val nodePermit = nodeActionEvidence.capture(timestampMillis) ?: return
        val nodeEvidenceSource = _state.value.lastResult?.nodeEvidenceSource
        if (!beginGuardedAction()) return
        val authorization = authorizeMapAction(MapActionKind.NODE_CLICK, label, timestampMillis, action.blockId, rect)
        if (authorization == null) {
            endGuardedAction()
            return
        }
        traceAction("点击节点 $label")
        lastNodeActionAt = timestampMillis
        launchRouteInput(authorization, nodePermit, onSuppressed = { lastNodeActionAt = Long.MIN_VALUE }) {
            val executor = actionExecutor
            // Each rejected attempt steps further down the node's own body: repeating the exact
            // pixel the game already refused can only be refused again (2026-09-20 bundle 163307:
            // three taps at 988,350, all rejected, 29 s).
            val (clickX, clickY) = nodeActionPlanner.getBaseClickPosition(
                rect = rect,
                retry = nodeTapAttempts,
            )
            nodeLog(
                "node-tap target=$label rect=$rect tap=$clickX,$clickY " +
                    "frame=${frameWidth}x${frameHeight} evidence=$nodeEvidenceSource capturedAt=$timestampMillis " +
                    "display=${CaptureStateRegistry.gestureDisplayId()} " +
                    "attempt=${nodeTapAttempts + 1}/$MAX_NODE_TAP_ATTEMPTS " +
                    "viewport=$viewportSignature",
            )
            val tap = AutomationAction.Tap(
                ScreenPoint(
                    x = clickX.toFloat(),
                    y = clickY.toFloat(),
                ),
            )
            val result = if (executor == null) {
                AutomationActionResult.Rejected(tap, "动作执行器不可用")
            } else {
                executeBalancedAction(executor, sessionId, tap)
            }
            recordRouteReceipt(authorization, result, nodeTransition = true)
            when (result) {
                is AutomationActionResult.Executed -> {
                    nodeTapAttempts++
                    val targetArea = session.getLastMatchResult()
                        ?.nextNode
                        ?.takeIf { it.blockId == action.blockId }
                        ?.area
                        // 区域号以节点编号为准：routeProgress 在区域边界会提前翻页，编号不会。
                        ?: labyrinthNodeAreaOf(action.blockId)
                        ?: _state.value.routeProgress?.currentArea
                    nodePendingSegmentedScanAfterRearm = false
                    val sourceBlockType = session.currentNode()?.blockType
                    prepareNodeTransitionContext(action.blockType, targetArea, action.blockId)
                    // Dense-map recognition can consume most of the timeout before the tap.
                    val transition = mapDomain.acceptRouteClick(MapNodeTarget(action.blockId, action.blockType), clock())
                    pendingNodeTransition = PendingNodeTransition(
                        blockId = transition.targetNodeId,
                        blockType = transition.nodeType,
                        label = label,
                        dispatchedAtMillis = transition.startedAtMillis,
                        confirmedSourceBlockType = sourceBlockType,
                    )
                    resetPendingNodeClickStability()
                    if (activeSessionId == sessionId) {
                        val current = _state.value
                        _state.value = current.copy(
                            actionCount = current.actionCount + 1,
                            lastActionLabel = "点击节点 $label",
                            combatContext = combatContext,
                            message = "已点击$label，等待移动确认弹窗",
                        )
                        publishRouteProgress(sessionId, session, nextLabel = label, nextRect = rect)
                        overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                    }
                }

                is AutomationActionResult.Rejected -> {
                    if (result.reason == GAME_NOT_FOREGROUND_REASON) {
                        publishWaitingForGameForeground(sessionId)
                    } else {
                        stopFromRunLogic("节点点击被拒绝：${result.reason}")
                    }
                }
                AutomationActionResult.StaleSession -> Unit
                AutomationActionResult.Paused -> Unit
                is AutomationActionResult.DryRun -> Unit
            }
        }
    }

    private fun searchMissingNodeTarget(
        sessionId: AutomationSessionId,
        session: LabyrinthNodeSession,
        targetBlockId: Long,
        label: String,
        frameWidth: Int,
        frameHeight: Int,
        timestampMillis: Long,
        viewportSignature: String,
    ) {
        val routeTarget = session.getLastMatchResult()?.nextNode
        val targetLikelyVisible = routeTarget != null && nodeViewportScanner.targetLikelyVisible(routeTarget.column)
        // A sibling's type or crop can flicker while the camera stays still. In the visible
        // retry window count misses for this target until a gesture, page or target change.
        val searchSignature = if (targetLikelyVisible) null else viewportSignature
        if (
            pendingNodeScrollBlockId == targetBlockId &&
            pendingNodeScrollViewportSignature == searchSignature
        ) {
            pendingNodeScrollStableFrames++
        } else {
            pendingNodeScrollBlockId = targetBlockId
            pendingNodeScrollViewportSignature = searchSignature
            pendingNodeScrollStableFrames = 1
            pendingNodeScrollStartedAt = timestampMillis
        }

        val elapsed = if (pendingNodeScrollStartedAt == Long.MIN_VALUE) 0L else timestampMillis - pendingNodeScrollStartedAt
        if (targetLikelyVisible) {
            if (
                pendingNodeScrollStableFrames >= NODE_TARGET_VISIBLE_MAX_WAIT_FRAMES &&
                elapsed >= NODE_TARGET_VISIBLE_MAX_WAIT_MILLIS
            ) {
                requestNodeMapNudge(
                    sessionId = sessionId,
                    label = label,
                    targetBlockId = targetBlockId,
                    frameWidth = frameWidth,
                    frameHeight = frameHeight,
                    timestampMillis = timestampMillis,
                    viewportSignature = viewportSignature,
                    avoidRects = lastNodeSwipeAvoidRects,
                    reason = "target-geometry-visible-but-classification-missing",
                )
            } else if (activeSessionId == sessionId) {
                _state.value = _state.value.copy(
                    message = "${label}按地图几何应在当前画面，先保持镜头并复识别；持续失败将左右轻微移动制造新背景（" +
                        "${pendingNodeScrollStableFrames.coerceAtMost(NODE_TARGET_VISIBLE_MAX_WAIT_FRAMES)}/$NODE_TARGET_VISIBLE_MAX_WAIT_FRAMES）",
                )
            }
            return
        }

        if (
            pendingNodeScrollStableFrames < NODE_SCROLL_CURRENT_VIEW_STABLE_FRAMES ||
            elapsed < NODE_SCROLL_CURRENT_VIEW_MIN_WAIT_MILLIS
        ) {
            if (activeSessionId == sessionId) {
                _state.value = _state.value.copy(
                    message = "暂未找到可点击的$label，优先保持当前地图并继续识别（" +
                        "$pendingNodeScrollStableFrames/$NODE_SCROLL_CURRENT_VIEW_STABLE_FRAMES）",
                )
            }
            return
        }
        requestNodeMapScroll(
            sessionId,
            label,
            frameWidth,
            frameHeight,
            timestampMillis,
            viewportSignature,
            lastNodeSwipeAvoidRects,
        )
    }

    private fun recoverPendingNodeTransitionFromMoveConfirmation(
        sessionId: AutomationSessionId,
        session: LabyrinthNodeSession,
        blockId: Long,
        blockType: Int,
        area: Int,
        timestampMillis: Long,
        confidence: Double,
    ) {
        val label = "${LabyrinthNodeTypes.labelOf(blockType)}#$blockId"
        val sourceBlockType = session.currentNode()?.blockType
        prepareNodeTransitionContext(blockType, area, blockId)
        pendingNodeTransition = PendingNodeTransition(
            blockId = blockId,
            blockType = blockType,
            label = label,
            dispatchedAtMillis = timestampMillis,
            confirmedSourceBlockType = sourceBlockType,
        )
        nodeTapAttempts = 0
        resetPendingNodeClickStability()
        resetNodeScrollSearchGate()
        nodeScrollAttempts = 0
        resetNodeRecoveryNudgeTracking()
        lastNodeScrollSourceSignature = null
        nodeLog(
            "node-move-confirm-recover target=$label confidence=${"%.3f".format(confidence)} " +
                "reason=unique-reachable-route-target",
        )
        if (activeSessionId == sessionId) {
            _state.value = _state.value.copy(
                combatContext = combatContext,
                message = "检测到移动确认弹窗，已按唯一可达路线恢复：$label",
            )
            publishRouteProgress(sessionId, session, nextLabel = label, nextRect = null)
            overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
        }
    }

    private fun prepareNodeTransitionContext(blockType: Int, area: Int?, targetBlockId: Long? = null) {
        resetNodeSelectionSteady()
        moveConfirmation.resetConfirmation()
        lastPublishedShopPathBTarget = null
        nodeEntryMismatchFrames = 0
        nodeEntryMismatchPage = null
        eventFreeRoleSelectedCharacterIds.clear()
        eventFreeRoleLastSelectAt = Long.MIN_VALUE
        eventFreeRoleObservedSelectedCount = 0
        resetFreeRoleSearch()
        resetEventFreeRoleProgress()
        val previousNodeType = activeNodeType
        activeNodeType = blockType
        activeNodeArea = area
        eventActionAttempts = 0
        if (blockType == LabyrinthNodeTypes.SHOP) {
            // Reset only when entering a new shop node; purchase-animation page churn must not
            // erase this counter, but a recovered movement dialog represents a real new node.
            enterShop(targetBlockId)
        } else {
            activeShopBlockId = null
        }
        if (blockType == LabyrinthNodeTypes.BOSS) {
            bossTeamMode = configuredBossTeamMode
            pendingSingleBossFallbackToMulti = false
            bossFallbackMultiTeamActive = false
        }
        synchronized(committedBattleCharacterIds) { committedBattleCharacterIds.clear() }
        clearShopChoiceImprintRolePending()
        ledgerPurchase = null
        ledgerPurchaseIsRelic = false
        plannedShopImprintIsChoice = null
        plannedShopImprintIsFestival = null
        resetBattleRetryTracking()
        shadowBattleRecorder.onNodeTransition()
        resetExEncounter()
        // Walking out of an EX fight straight into the Boss of the same encounter used to wipe the
        // "有效效果" sweep that had just completed, so the Boss editor re-swept the whole filtered
        // roster for an identical answer. Keep that sweep across this one hand-off; every other
        // node entry (and any owned-roster change in between) still forces a fresh scan.
        if (!labyrinthKeepsEffectiveScanAcrossNodes(previousNodeType, blockType)) {
            resetEffectiveCharacterScan()
        }
        bossEditorTeamIndex = null
        pendingBossTeamAdvance = null
        bossEditorBlocked = false
        bossEditorPreparationStage = if (blockType == LabyrinthNodeTypes.BOSS) {
            LabyrinthBossEditorPreparationStage.TEAM_1
        } else {
            LabyrinthBossEditorPreparationStage.INACTIVE
        }
        confirmedBossTabs.clear()
        preparedBossFirstTeamIds = emptyList()
        bossMultiTeamTargetCount = null
        combatContext = combatContextFor(blockType)
    }

    private fun resumeShopNode(node: LabyrinthNodeJson) {
        activeNodeType = LabyrinthNodeTypes.SHOP
        activeNodeArea = node.area ?: labyrinthNodeAreaOf(node.blockId)
        ledgerNode = node.toLabyrinthMapNode()
        enterShop(node.blockId)
    }

    private fun pendingRefreshFor(block: Long) = alphaRupeeLedger.entries.lastOrNull {
        it.blockId == block && it.kind == LedgerKind.REFRESH_PENDING
    }?.pendingRefresh

    private fun saveRefreshReceipt() {
        val block = activeShopBlockId ?: currentLedgerNode()?.blockId ?: return
        val saved = shopDomain.shopRefreshTransaction.checkpoint() ?: return
        alphaRupeeLedger.commit(LedgerEntry("refresh:$block:${saved.requestedAt}", LedgerKind.REFRESH_PENDING,
            saved.requestedAt, blockId = block, pendingRefresh = saved))
    }

    private fun enterShop(targetBlockId: Long? = null) {
        val block = targetBlockId ?: currentLedgerNode()?.takeIf { it.blockType == LabyrinthNodeTypes.SHOP }?.blockId
            ?: labyrinthPersistedShopNode(validatedRoute)?.blockId
        activeShopBlockId = block
        val used = if (block == null) 0 else alphaRupeeLedger.entries.count { it.blockId == block && it.kind == LedgerKind.REFRESH }
        kernelRouteCause = shopDomain.onEnterShopNode(area = activeNodeArea, timestampMillis = clock(), committedRefreshes = used,
            cause = kernelRouteCause ?: eventDomain.currentFrame, cancelRelicLedger = ::cancelShopRelicAcquisition)
        block?.let(::pendingRefreshFor)?.let { saved ->
            synchronized(kernelRuntime) { shopDomain.shopRefreshTransaction.restore(saved, clock()) }
        }
    }

    private fun handleShopRefreshConfirmationFrame(
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
        timestampMillis: Long,
    ): Boolean {
        val transaction = shopDomain.shopRefreshTransaction
        val refresh = transaction.pending ?: return false
        val hadPayment = transaction.paidSeen
        val now = clock()
        val capturedAt = shopCapturedAt(timestampMillis)
        val dialog = result.shopRefreshDialog
        val fast = latestFastObservation
        // A missing modal advances the fence on every fast shelf frame. Keep the shelf's own
        // settlement evidence, but never reuse an older OCR crop or a different button at the same time.
        val superseded = balancedMode && dialog != null && (capturedAt < refreshModalChangedAt ||
            dialog.capturedAtMillis in 0 until refreshModalChangedAt ||
            dialog.kind == LabyrinthShopRefreshDialogKind.REFRESH && fast != null && fast.timestampMillis >= capturedAt &&
                shopDomain.refreshConfirmationRect(fast) != shopDomain.refreshConfirmationRect(result))
        val planned = shopDomain.handleRefreshConfirmation(
            if (superseded) result.copy(shopRefreshDialog = null, shopObservation = null) else result,
            timestampMillis, lastPostEntryActionAt = maxOf(lastPostEntryActionAt, lastPostEntryActionLandedAt),
            cause = eventDomain.currentFrame, nowMillis = now, capturedAt = capturedAt,
        ) ?: return false
        val receipt = transaction.pending ?: requireNotNull(transaction.lastSettled)
        if (hadPayment != transaction.paidSeen || receipt.conflictingFee != refresh.conflictingFee ||
            receipt.unexpectedDebit != refresh.unexpectedDebit) saveRefreshReceipt()
        if (planned.rereadRefreshStock) invalidateShopEvidence(settleMillis = 0L)
        val blockId = activeShopBlockId ?: currentLedgerNode()?.blockId
        val txKey = "refresh:$blockId:${refresh.requestedAt}"
        if (planned.refreshOutcome == LabyrinthShopRefreshOutcome.CANCELLED) {
            alphaRupeeLedger.commit(LedgerEntry("cancel:$txKey", LedgerKind.RETRACT, timestampMillis,
                blockId = blockId, retractedTxKeys = setOf(txKey)))
        }
        if (planned.refreshOutcome == LabyrinthShopRefreshOutcome.COMMITTED) {
            lastPublishedShopPathBTarget = null
            forkReviewDirty.set(true)
            alphaRupeeLedger.onShopRefreshCommitted(
                fee = refresh.expectedFee,
                txKey = txKey,
                blockId = blockId,
                observedCoinsAfter = shopDomain.shopRefreshTransaction.lastSettled?.observedCoins,
                timestampMillis = timestampMillis,
            )
            syncAlphaRupeeState()
            kernelRouteCause = planned.decisionEvent
            postEntryStableFrames = 0
            postEntryAttempts = 0
            invalidateShopEvidence()
        }
        val tap = planned.tapPlan
        val decision = planned.decision
        val summary = mapOf(
            "page" to result.observation.state.name, "phase" to receipt.phase.name,
            "usedBefore" to refresh.quote.usedBefore.toString(), "expectedFee" to refresh.expectedFee.toString(),
            "observedFee" to (receipt.conflictingFee ?: receipt.observedFee ?: dialog?.fee)?.toString().orEmpty(),
            "kind" to dialog?.kind?.name.orEmpty(), "ready" to (dialog?.confirmed == true).toString(),
            "requestedAt" to refresh.requestedAt.toString(), "confirmedAt" to receipt.confirmedAt.toString(),
            "paidSeen" to transaction.paidSeen.toString(), "unexpectedDebit" to receipt.unexpectedDebit.toString(),
            "frameAt" to capturedAt.toString(), "now" to now.toString(), "fastAt" to latestFastObservation?.timestampMillis.toString(),
            "titleAt" to dialog?.titleCapturedAtMillis.toString(), "feeAt" to dialog?.feeCapturedAtMillis.toString(),
            "fresh" to (!superseded && capturedAt > (refresh.lastCapturedAt ?: refresh.requestedAt) &&
                dialog?.freshFor(refresh.requestedAt, capturedAt, now) == true).toString(),
            "stockGate" to receipt.freshGate.orEmpty(), "permit" to (planned.permitToken != null).toString(),
            "gate" to if (superseded && planned.refreshOutcome == LabyrinthShopRefreshOutcome.WAIT)
                "refresh_modal_changed" else planned.decisionEvent?.reasonCode.orEmpty(),
        )
        _state.update { it.copy(shopRefreshDiagnostics = it.shopRefreshDiagnostics + summary) }
        AppLogger.d("LabyrinthShopRefresh", summary.entries.joinToString(" "))
        when {
            decision is KernelDecision.FinishRun -> {
                kernelRouteCause = planned.decisionEvent
                finishFromPlanner(sessionId, decision.reason, stopImmediately = true)
            }
            tap != null -> {
                executePostEntryPlan(sessionId, tap.kind, tap.label, tap.rect, timestampMillis, shopPlan = planned)
                val trace = _state.value.frameTrace
                AppLogger.d("LabyrinthShopRefresh", "frameAt=$timestampMillis dispatched=${trace.actionLabel != null} reject=${trace.actionRejectReason}")
            }
            else -> {
                _state.value = _state.value.copy(message = requireNotNull(planned.waitReason))
                overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
            }
        }
        return true
    }

    @Volatile
    private var nodeMoveConfirmationInFlightBlockId: Long? = null

    private fun dispatchNodeMoveConfirmation(
        sessionId: AutomationSessionId,
        pending: PendingNodeTransition,
        rect: EntryPixelRect,
    ) {
        val at = (eventDomain.currentFrame?.payload as? FrameObservedPayload)?.capturedAtMillis ?: clock()
        val authorization = authorizeMapAction(MapActionKind.MOVE_CONFIRM, pending.label, at, pending.blockId, rect)
        if (authorization == null) {
            endGuardedAction()
            return
        }
        traceAction("确认移动 ${pending.label}")
        nodeMoveConfirmationInFlightBlockId = pending.blockId
        launchRouteInput(authorization, onSuppressed = {
            if (nodeMoveConfirmationInFlightBlockId == pending.blockId) nodeMoveConfirmationInFlightBlockId = null
        }) {
            val tap = AutomationAction.Tap(
                ScreenPoint(
                    x = rect.left + rect.width / 2f,
                    y = rect.top + rect.height / 2f,
                ),
            )
            nodeLog(
                "node-move-confirm-tap target=${pending.label} rect=$rect " +
                    "tap=${tap.point.x},${tap.point.y} " +
                    "attempt=${pending.confirmationAttempts + 1}/$MAX_NODE_MOVE_CONFIRMATION_ATTEMPTS " +
                    "display=${CaptureStateRegistry.gestureDisplayId()}",
            )
            val executor = actionExecutor
            val result = try {
                if (executor == null) {
                    AutomationActionResult.Rejected(tap, "动作执行器不可用")
                } else {
                    executeBalancedAction(executor, sessionId, tap)
                }
            } finally {
                if (nodeMoveConfirmationInFlightBlockId == pending.blockId) nodeMoveConfirmationInFlightBlockId = null
            }
            recordRouteReceipt(authorization, result, nodeTransition = true)
            when (result) {
                is AutomationActionResult.Executed -> {
                    val currentPending = pendingNodeTransition
                    val confirmedTransition = mapDomain.acceptRouteConfirmation(pending.blockId, clock())
                    if (currentPending?.blockId == pending.blockId && confirmedTransition != null) {
                        pendingNodeTransition = currentPending.copy(
                            confirmationDispatchedAtMillis = confirmedTransition.confirmedAtMillis,
                            confirmationAttempts = confirmedTransition.confirmationAttempts,
                            nodeSelectionFramesSinceAction = 0,
                        )
                        val confirmed = pendingNodeTransition
                        val sourceId = nodeSession?.getState()?.currentNodeId
                        if (confirmed != null && sourceId != null) {
                            confirmedNodeEntryReceipt = ConfirmedNodeEntryReceipt(confirmed, sourceId)
                        }
                    }
                    if (activeSessionId == sessionId) {
                        val current = _state.value
                        _state.value = current.copy(
                            actionCount = current.actionCount + 1,
                            lastActionLabel = "确认移动 ${pending.label}",
                            message = "已确认移动到${pending.label}，等待游戏进入节点",
                        )
                        overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                    }
                }

                is AutomationActionResult.Rejected -> {
                    if (result.reason == GAME_NOT_FOREGROUND_REASON) {
                        publishWaitingForGameForeground(sessionId)
                    } else {
                        stopFromRunLogic("移动确认点击被拒绝：${result.reason}")
                    }
                }
                AutomationActionResult.StaleSession -> Unit
                AutomationActionResult.Paused -> Unit
                is AutomationActionResult.DryRun -> Unit
            }
        }
    }

    private fun dismissOrphanNodeMoveConfirmation(
        sessionId: AutomationSessionId,
        cancelRect: EntryPixelRect,
        timestampMillis: Long,
    ) {
        if (!beginGuardedAction()) return
        val authorization = authorizeMapAction(MapActionKind.ORPHAN_DISMISS, "取消误触的移动确认", timestampMillis, rect = cancelRect)
        if (authorization == null) {
            endGuardedAction()
            return
        }
        val attempt = moveConfirmation.beginDismissal(timestampMillis)
        traceAction("取消误触的移动确认")
        nodeLog(
            "node-move-confirm-dismiss rect=$cancelRect attempt=$attempt/$MAX_ORPHAN_MOVE_CONFIRMATION_DISMISS_ATTEMPTS",
            warning = true,
        )
        launchRouteInput(authorization, onSuppressed = moveConfirmation::dismissalSuppressed) {
            val tap = AutomationAction.Tap(
                ScreenPoint(
                    x = cancelRect.left + cancelRect.width / 2f,
                    y = cancelRect.top + cancelRect.height / 2f,
                ),
            )
            val executor = actionExecutor
            val result = if (executor == null) {
                AutomationActionResult.Rejected(tap, "动作执行器不可用")
            } else {
                executeBalancedAction(executor, sessionId, tap)
            }
            recordRouteReceipt(authorization, result, nodeTransition = false)
            when (result) {
                is AutomationActionResult.Executed -> {
                    moveConfirmation.dismissalExecuted(attempt)
                    // The map behind the dialog is untouched, but the recovery counters that
                    // accumulated while it was open describe a blocked screen, not the map.
                    resetNodeScrollSearchGate()
                    resetNodeRecoveryNudgeTracking()
                    if (activeSessionId == sessionId) {
                        val current = _state.value
                        _state.value = current.copy(
                            actionCount = current.actionCount + 1,
                            lastActionLabel = "取消误触的移动确认",
                            message = "已取消非自动触发的移动确认弹窗，继续寻找路线节点",
                        )
                        overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                    }
                }
                is AutomationActionResult.Rejected -> {
                    if (result.reason == GAME_NOT_FOREGROUND_REASON) {
                        publishWaitingForGameForeground(sessionId)
                    } else {
                        stopFromRunLogic("取消移动确认被拒绝：${result.reason}")
                    }
                }
                AutomationActionResult.StaleSession -> Unit
                AutomationActionResult.Paused -> Unit
                is AutomationActionResult.DryRun -> Unit
            }
        }
    }

    private fun publishNodeMoveConfirmationMessage(sessionId: AutomationSessionId, message: String) {
        if (activeSessionId != sessionId || _state.value.message == message) return
        _state.value = _state.value.copy(message = message)
        overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
    }

    private fun publishWaitingForGameForeground(sessionId: AutomationSessionId) {
        if (activeSessionId != sessionId || _state.value.paused || manualPauseRequested.get() || stopRequested.get()) return
        pauseBattleTeamStallForForeground()
        val message = "游戏不在前台，保持会话并等待返回"
        if (_state.value.message != message) {
            _state.update { it.copy(message = message) }
            overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
        }
    }

    private fun pauseBattleTeamStallForForeground() {
        if (battleTeamPageStallSince != Long.MIN_VALUE && battleTeamForegroundPausedAt == Long.MIN_VALUE) {
            battleTeamForegroundPausedAt = clock()
        }
    }

    /** Returns true when the destination handler must wait for identification or the run has stopped. */
    private fun confirmPendingNodeTransition(
        sessionId: AutomationSessionId,
        pageState: LabyrinthEntryPageState,
        timestampMillis: Long,
    ): Boolean {
        if (nodeEntryMismatchPage != null && nodeEntryMismatchPage != pageState) {
            nodeEntryMismatchFrames = 0
            nodeEntryMismatchPage = null
        }
        val live = pendingNodeTransition
        val receipt = confirmedNodeEntryReceipt
        if (live == null && receipt == null) return false
        val mapReturn = pageState == LabyrinthEntryPageState.NODE_SELECTION && live == null
        if (!mapReturn && !labyrinthConfirmsNodeEntry(pageState)) return false
        val session = nodeSession ?: return false
        val source = session.currentNode()
        val atFork = (mapReturn || pageState == LabyrinthEntryPageState.EVENT_CHOICE) && session.hasForwardForkAtCurrentNode()
        val pending = live ?: run {
            receipt ?: return false
            val confirmedAt = receipt.transition.confirmationDispatchedAtMillis ?: return false
            val forkReceipt = atFork && receipt.sourceId == source?.blockId &&
                receipt.transition.blockId == session.currentRouteTarget()?.blockId && timestampMillis >= confirmedAt
            val freshForkEvent = pageState == LabyrinthEntryPageState.EVENT_CHOICE &&
                receipt.transition.blockType != LabyrinthNodeTypes.EVENT &&
                timestampMillis - confirmedAt <= NODE_ENTRY_CONFIRMATION_TIMEOUT_MILLIS
            val recover = labyrinthCanRecoverConfirmedNodeEntry(
                receipt.transition.blockType,
                pageState,
                receipt.sourceId,
                session.getState().currentNodeId,
                session.uniqueReachableRouteTarget()?.blockId == receipt.transition.blockId,
                confirmedAt,
                clock(),
            ) || (forkReceipt && (mapReturn || freshForkEvent))
            if (!recover) return false
            pendingNodeTransition = receipt.transition
            nodeLog("node-entry-recovered target=${receipt.transition.label} page=${pageState.name} source=${receipt.sourceId}")
            receipt.transition
        }
        // A restored receipt on the map only arms the existing wait for a destination.
        if (mapReturn) return false
        val confirmedSourceBlockType = pending.confirmedSourceBlockType ?: source?.blockType
        val confirmationInFlight = nodeMoveConfirmationInFlightBlockId == pending.blockId
        val delayedGenericReward = pending.confirmationDispatchedAtMillis == null && !confirmationInFlight &&
            labyrinthIsDelayedGenericRewardPage(pageState)
        val delayedBattleReward = !confirmationInFlight && pending.confirmationDispatchedAtMillis == null &&
            labyrinthShouldCancelUnconfirmedTapOnDelayedBattleReward(
                confirmedSourceBlockType, pending.blockType, pageState, pending.confirmationAttempts,
            )
        fun cancelDelayedBattleReward(reason: String, restoreSource: Boolean) {
            nodeLog("$reason target=${pending.label} page=${pageState.name} moveConfirmed=false", warning = true)
            if (restoreSource) {
                activeNodeType = confirmedSourceBlockType
                activeNodeArea = session.currentNode()?.area
                activeShopBlockId = null
                combatContext = combatContextFor(confirmedSourceBlockType)
                _state.value = _state.value.copy(combatContext = combatContext)
                mapDomain.discardRouteClick()
                kernelNodeReceipt = null
                nodeTapAttempts = 0
            }
            pendingNodeTransition = null
            confirmedNodeEntryReceipt = null
            nodeEntryMismatchFrames = 0
            nodeEntryMismatchPage = null
            resetPendingNodeClickStability()
            moveConfirmation.resetConfirmation()
        }
        if (delayedGenericReward) {
            cancelDelayedBattleReward(
                if (delayedBattleReward) "node-entry-ignored-delayed-battle-reward" else "node-entry-ignored-delayed-reward",
                restoreSource = delayedBattleReward,
            )
            return false
        }
        val route = validatedRoute
        var enteredBlockId = pending.blockId
        if (!labyrinthNodeEntryMatchesExpectedType(pending.blockType, pageState)) {
            val confirmedAt = pending.confirmationDispatchedAtMillis
            if (atFork && (confirmationInFlight || (confirmedAt != null && timestampMillis < confirmedAt))) return true
            val confirmedForkEvent = atFork && confirmedAt != null
            // Link and relic pages share their title and remaining-count anchors and differ by a
            // few glyphs in the instruction line; the first frame after entry can classify as the
            // wrong one of the pair (2026-09-15 23:55 bundle: link#20602 read as RELIC_CHOICE for
            // one frame, then LINK_CHOICE). Stopping on that frame left the route cursor behind
            // and the restarted session hunted the already-cleared node. Require agreement
            // across frames before treating a mismatch as real.
            nodeEntryMismatchFrames = if (nodeEntryMismatchPage == pageState) {
                nodeEntryMismatchFrames + 1
            } else {
                nodeEntryMismatchSinceMillis = timestampMillis
                1
            }
            nodeEntryMismatchPage = pageState
            nodeLog(
                "node-entry-mismatch target=${pending.label} expected=" +
                    "${LabyrinthNodeTypes.labelOf(pending.blockType)} actual=${pageState.name} " +
                    "frames=$nodeEntryMismatchFrames/$NODE_ENTRY_MISMATCH_STABLE_FRAMES",
                warning = labyrinthShouldLogNodeEntryMismatchAsWarning(
                    pending.blockType, pageState, nodeEntryMismatchFrames, pending.confirmationDispatchedAtMillis != null,
                ),
            )
            if (nodeEntryMismatchFrames < NODE_ENTRY_MISMATCH_STABLE_FRAMES ||
                timestampMillis - nodeEntryMismatchSinceMillis < NODE_ENTRY_MISMATCH_STABLE_MILLIS) {
                if (activeSessionId == sessionId) {
                    _state.value = _state.value.copy(
                        message = "节点${pending.label}进入页面识别为${pageState.name}，等待后续帧确认",
                    )
                }
                return confirmedForkEvent
            }
            if (delayedBattleReward) {
                cancelDelayedBattleReward("node-entry-ignored-delayed-battle-reward", restoreSource = true)
                return false
            }
            val observedType = labyrinthObservedDestinationType(pageState, pending.blockType)
            if (observedType == null) {
                // A generic reward or transition may belong to the previous node. Keep
                // observing instead of either advancing an unproven cursor or ending the run.
                _state.value = _state.value.copy(
                    message = "节点${pending.label}与${pageState.name}不符；等待可确认的实际页面",
                )
                return false
            }
            val currentNodeBlockType = source?.blockType
            forkReviewDirty.set(true)
            if (confirmedForkEvent) {
                val continuation = source?.let { route?.continuationThroughObservedSibling(it, pending.blockId, observedType) }
                if (continuation == null || !session.replaceRemainingRoute(continuation)) {
                    finishFromPlanner(sessionId, "确认移动${pending.label}后进入了事件，无法唯一核实落点和后续路线，已停止移动", stopImmediately = true)
                    return true
                }
                enteredBlockId = continuation[1].blockId
            } else if (atFork || !labyrinthShouldAdvanceCursorOnTypeMismatch(
                    pending.blockType, observedType, currentNodeBlockType,
                    confirmationAttempts = pending.confirmationAttempts, confirmedSourceBlockType = confirmedSourceBlockType,
                )
            ) {
                nodeLog(
                    "node-entry-mismatch-blocked-cursor-advance target=${pending.label} " +
                        "expected=${LabyrinthNodeTypes.labelOf(pending.blockType)} actual=${pageState.name} " +
                        "observedType=${LabyrinthNodeTypes.labelOf(observedType)} " +
                        "currentNodeType=${currentNodeBlockType?.let(LabyrinthNodeTypes::labelOf) ?: "none"}",
                    warning = true,
                )
                prepareNodeTransitionContext(observedType, activeNodeArea)
                pendingNodeTransition = null
                confirmedNodeEntryReceipt = null
                mapDomain.discardRouteClick()
                kernelNodeReceipt = null
                nodeEntryMismatchFrames = 0
                nodeEntryMismatchPage = null
                resetPendingNodeClickStability()
                nodeTapAttempts = 0
                moveConfirmation.resetConfirmation()
                resetNodeScrollSearchGate()
                if (activeSessionId == sessionId) {
                    _state.value = _state.value.copy(
                        combatContext = combatContext,
                        message = "路线预期${pending.label}，实际进入${pageState.name}；判定为前序/错位节点，保持路线游标不前进并先处理当前页面",
                    )
                    overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                }
                return false
            }
            nodeLog(
                "node-entry-reconciled target=${pending.label} expected=" +
                    "${LabyrinthNodeTypes.labelOf(pending.blockType)} actual=${pageState.name} " +
                    "observedType=${LabyrinthNodeTypes.labelOf(observedType)} entered=#$enteredBlockId",
                warning = true,
            )
            // The accepted tap proves progression, while the visible page owns the subsequent
            // shop/event/battle handler. Do not keep using the predicted type as runtime state.
            prepareNodeTransitionContext(observedType, activeNodeArea, enteredBlockId)
            _state.value = _state.value.copy(
                combatContext = combatContext,
                message = "路线预期${pending.label}，实际进入${pageState.name}；已记录差异并按实际页面继续",
            )
        }
        nodeEntryMismatchFrames = 0
        nodeEntryMismatchPage = null
        val enteredType = labyrinthObservedDestinationType(pageState, pending.blockType) ?: pending.blockType
        val enteredLabel = "${LabyrinthNodeTypes.labelOf(enteredType)}#$enteredBlockId"
        nodeLog(
            "node-entry-confirmed target=${pending.label} entered=$enteredLabel page=${pageState.name} " +
                "confirmationAttempts=${pending.confirmationAttempts} tapAttempts=$nodeTapAttempts",
        )
        kernelRouteCause = mapDomain.recordRouteArrival(eventDomain.currentFrame, kernelNodeReceipt,
            MapNodeTarget(enteredBlockId, enteredType), pageState, clock())
        kernelNodeReceipt = null
        if (session.currentRouteTarget()?.blockId != enteredBlockId) forkReviewDirty.set(true)
        val entered = route?.let {
            (it.nodes.firstOrNull { node -> node.blockId == enteredBlockId }
                ?: it.allNodes.firstOrNull { node -> node.blockId == enteredBlockId })?.toLabyrinthMapNode()
        }
        if (entered != null && !_state.value.dryRun) {
            currentLedgerNode()?.takeIf { it.blockId != entered.blockId }?.let { recordLedgerClear(it, clock()) }
            if (lastEventChoiceOnBlock?.blockId != entered.blockId) lastEventChoiceOnBlock = null
            if (enteredType == LabyrinthNodeTypes.EVENT || entered.blockId != exEncounterStrategyBlockId) {
                resetExEncounter()
            }
            ledgerNode = entered.copy(blockType = enteredType)
            alphaRupeeLedger.commit(LedgerEntry("enter:${entered.blockId}", LedgerKind.NODE_ENTERED, clock(),
                entered.blockId, entered.area, enteredType, fromBlockId = session.getState().currentNodeId))
        }
        session.afterClick(enteredBlockId)
        confirmedNodeEntryReceipt = null
        if (enteredBlockId != pending.blockId && route != null) {
            nodeViewportScanner.reset()
            persistReplannedRoute(route, session, session.getState().currentNodeId ?: enteredBlockId)
        } else {
            persistNodeRouteProgress(sessionId, session.getState())
        }
        if (!_state.value.dryRun && session.getState().isComplete &&
            activeNodeType in setOf(LabyrinthNodeTypes.BOSS, LabyrinthNodeTypes.EX_BATTLE) &&
            postBossStage == LabyrinthPostBossStage.NONE
        ) {
            // The final node is normally a Boss/EX page, so completion is observed here when
            // the destination page is first recognized—not later when the node matcher is
            // polled again. Keep the live run open for the complete settlement chain.
            beginFinalSettlement(clock())
        }
        pendingNodeTransition = null
        resetPendingNodeClickStability()
        nodeTapAttempts = 0
        moveConfirmation.resetConfirmation()
        nodeScrollAttempts = 0
        resetNodeRecoveryNudgeTracking()
        resetNodeScrollSearchGate()
        lastNodeScrollSourceSignature = null
        if (activeSessionId == sessionId) {
            val combatMessage = combatContext?.let { context ->
                when (context.kind) {
                    LabyrinthCombatKind.NORMAL -> "普通战"
                    LabyrinthCombatKind.EX -> "EX战"
                    LabyrinthCombatKind.BOSS -> "Boss第${context.teamIndex}队"
                }
            }
            _state.value = _state.value.copy(
                combatContext = combatContext,
                message = "已确认进入节点：$enteredLabel" +
                    (combatMessage?.let { "（$it）" } ?: ""),
            )
            publishRouteProgress(sessionId, session, nextLabel = null, nextRect = null)
            overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
        }
        return false
    }

    /**
     * Keep the saved route cursor aligned with the last destination page that the game actually
     * accepted. The Room store repeats the enterId and monotonic-order checks in its transaction,
     * so delayed writes cannot move a newer session backwards.
     */
    private fun persistNodeRouteProgress(
        sessionId: AutomationSessionId,
        nodeState: NodeSessionState,
    ) {
        if (_state.value.dryRun) return
        val currentBlockId = nodeState.currentNodeId ?: return
        val accountId = activeRunAccountId ?: return
        val route = validatedRoute ?: return
        val saver = routeProgressSaver ?: return
        val advancedRoute = route.withAdvancedCurrentBlock(currentBlockId)
        if (advancedRoute == null) {
            nodeLog(
                "route-progress-rejected-memory enterId=${route.enterId} " +
                    "saved=${route.currentBlockId} requested=$currentBlockId area=${nodeState.currentArea}",
                warning = true,
            )
            return
        }
        validatedRoute = advancedRoute
        actionScope.launch {
            val result = runCatching {
                persistenceMutex.withLock {
                    saver(accountId, advancedRoute.enterId, currentBlockId)
                }
            }
            if (activeSessionId != sessionId) return@launch
            result.fold(
                onSuccess = { persisted ->
                    nodeLog(
                        if (persisted) {
                            "route-progress-persisted account=$accountId enterId=${advancedRoute.enterId} " +
                                "current=$currentBlockId area=${nodeState.currentArea}"
                        } else {
                            "route-progress-persist-rejected account=$accountId " +
                                "enterId=${advancedRoute.enterId} current=$currentBlockId"
                        },
                        warning = !persisted,
                    )
                },
                onFailure = { error ->
                    nodeLog(
                        "route-progress-persist-failed account=$accountId " +
                            "enterId=${advancedRoute.enterId} current=$currentBlockId " +
                            "error=${error.message ?: error::class.java.simpleName}",
                        warning = true,
                    )
                },
            )
        }
    }

    private fun combatContextFor(blockType: Int?): LabyrinthCombatContext? = when (blockType) {
        LabyrinthNodeTypes.NORMAL_BATTLE -> LabyrinthCombatContext(LabyrinthCombatKind.NORMAL)
        LabyrinthNodeTypes.EX_BATTLE -> LabyrinthCombatContext(LabyrinthCombatKind.EX)
        LabyrinthNodeTypes.BOSS -> LabyrinthCombatContext(LabyrinthCombatKind.BOSS)
        else -> null
    }

    private fun resetPendingNodeClickStability() {
        pendingNodeClickBlockId = Long.MIN_VALUE
        pendingNodeClickRect = null
        pendingNodeClickStableFrames = 0
    }

    /** Any map gesture or page change may move the camera; strong-column memory is then stale. */
    private fun resetStrongRouteTargetBinding() {
        strongRouteTargetBindingBlockId = Long.MIN_VALUE
        strongRouteTargetBindingRect = null
        strongRouteTargetBindingAtMillis = Long.MIN_VALUE
        strongBindingContradictionCount = 0
        strongBindingContradictionSinceMillis = Long.MIN_VALUE
    }

    private fun resetNodeScrollSearchGate() {
        pendingNodeScrollBlockId = Long.MIN_VALUE
        pendingNodeScrollViewportSignature = null
        pendingNodeScrollStableFrames = 0
        pendingNodeScrollStartedAt = Long.MIN_VALUE
    }

    private fun resetNodeRecoveryNudgeTracking() {
        lastUnconfirmedTapGroupTarget = null
        nodeRecoveryNudgeBlockId = Long.MIN_VALUE
        nodePendingSegmentedScanAfterRearm = false
        nodeRecoveryNudgeCount = 0
        nodeConflictRecovery.reset()
    }

    private fun nodeClickRectsAreStable(
        previous: EntryPixelRect?,
        current: EntryPixelRect?,
    ): Boolean {
        return labyrinthNodeClickRectsAreStable(previous, current)
    }

    private fun requestNodeMapNudge(
        sessionId: AutomationSessionId,
        label: String,
        targetBlockId: Long,
        frameWidth: Int,
        frameHeight: Int,
        timestampMillis: Long,
        viewportSignature: String,
        avoidRects: List<EntryPixelRect>,
        reason: String,
    ) {
        if (nodeRecoveryNudgeBlockId != targetBlockId) {
            nodePendingSegmentedScanAfterRearm = false
            nodeRecoveryNudgeBlockId = targetBlockId
            nodeRecoveryNudgeCount = 0
            nodeSearchRearmCount = 0
            nodeConflictRecovery.reset()
        }
        if (nodePendingSegmentedScanAfterRearm) {
            requestNodeMapScroll(sessionId, label, frameWidth, frameHeight, timestampMillis, viewportSignature, avoidRects)
            return
        }
        if (labyrinthNodeRecoveryNudgeExhausted(nodeRecoveryNudgeCount)) {
            if (reason == "persistent-type-conflict" || reason == "route-target-visible-but-not-active") {
                val activeNodeSession = nodeSession
                val currentNode = activeNodeSession?.currentNode()
                val nextNode = activeNodeSession?.currentRouteTarget()
                val previousNode = activeNodeSession?.previousSameAreaRouteNode()
                val lastMatch = activeNodeSession?.getLastMatchResult()
                val rollbackKey = currentNode?.area?.let { it to targetBlockId }
                val conflicts = lastMatch?.conflicts.orEmpty()
                val targetConflict = conflicts.filter { it.blockId == targetBlockId }
                    .maxWithOrNull(compareBy({ it.sourceClickable }, { it.confidence }))
                val conflictDetectedType = targetConflict?.detectedBlockType ?: conflicts.firstOrNull {
                    it.blockId / 100 == targetBlockId / 100 && it.sourceClickable
                }?.detectedBlockType
                val alreadyRolledBack = rollbackKey == null ||
                    synchronized(cursorRollbackAttemptedKeys) { rollbackKey in cursorRollbackAttemptedKeys }
                if (activeNodeSession != null &&
                    alphaRupeeLedger.entries.none { it.blockId == currentNode?.blockId &&
                        (it.kind == LedgerKind.REFRESH || it.kind == LedgerKind.REFRESH_PENDING) } &&
                    labyrinthShouldRollbackCursorOnTypeConflict(
                        currentNode = currentNode,
                        nextNode = nextNode,
                        previousNode = previousNode,
                        lastMatch = lastMatch,
                        conflictDetectedBlockType = conflictDetectedType,
                        alreadyRolledBack = alreadyRolledBack,
                        reason = reason,
                    )
                ) {
                    val restored = activeNodeSession.rollbackCurrentNodeOneStep()
                    if (restored != null && currentNode != null) {
                        forkReviewDirty.set(true)
                        synchronized(cursorRollbackAttemptedKeys) { cursorRollbackAttemptedKeys += requireNotNull(rollbackKey) }
                        val route = validatedRoute
                        validatedRoute = route?.copy(currentBlockId = restored.blockId)
                        val rolledBack = alphaRupeeLedger.rollbackUnplayedBlock(currentNode.blockId, restored.blockId)
                        battleRelicReviveConsumed = alphaRupeeLedger.reviveConsumed()
                        if (rolledBack) {
                            syncAlphaRupeeState()
                            invalidateScoreTargetCache()
                        }
                        ledgerNode = restored
                        lastEventChoiceOnBlock = restoredLedgerChoice(restored.blockId)
                        activeNodeType = restored.blockType
                        activeNodeArea = restored.area
                        if (restored.blockType == LabyrinthNodeTypes.SHOP) enterShop(restored.blockId)
                        else activeShopBlockId = null
                        combatContext = combatContextFor(restored.blockType)
                        if (!_state.value.dryRun) {
                            val accountId = activeRunAccountId
                            val saver = routeReplanSaver
                            if (accountId != null && route != null && saver != null) {
                                actionScope.launch {
                                    runCatching {
                                        persistenceMutex.withLock {
                                            saver(accountId, route.enterId, route.nodes, restored.blockId)
                                        }
                                    }
                                }
                            }
                        }
                        nodeErrorStreak = 0
                        nodeRecoveryNudgeCount = 0
                        nodeSearchRearmCount = 0
                        nodeScrollAttempts = 0
                        nodeConflictRecovery.reset()
                        nodeViewportScanner.reset()
                        resetPendingNodeClickStability()
                        resetStrongRouteTargetBinding()
                        resetNodeScrollSearchGate()
                        nodeLog(
                            "node-cursor-rollback-resync from=#${currentNode.blockId} to=#${restored.blockId} " +
                                "next=#${currentNode.blockId} area=${currentNode.area}",
                            warning = true,
                        )
                        if (activeSessionId == sessionId) {
                            _state.value = _state.value.copy(
                                combatContext = combatContext,
                                message = "${label}持续类型冲突且上一列仍可点，已将游标回退至#${restored.blockId}并重对下一节点#${currentNode.blockId}",
                            )
                            overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                        }
                        return
                    }
                }
            }
            // Oscillating in place has provably stopped helping. Give the segmented scan a fresh
            // budget so the camera actually travels; bound the alternation so a genuinely
            // unclassifiable node still reaches a diagnosable stop instead of looping forever.
            nodeRecoveryNudgeCount = 0
            nodeSearchRearmCount++
            nodeLog(
                "node-nudge-exhausted target=$label rearm=$nodeSearchRearmCount/$MAX_NODE_SEARCH_REARMS " +
                    "reason=$reason viewport=$viewportSignature",
                warning = true,
            )
            if (nodeSearchRearmCount > MAX_NODE_SEARCH_REARMS) {
                finishFromPlanner(
                    sessionId,
                    "${label}在完整扫描与局部微调各${MAX_NODE_SEARCH_REARMS}轮后仍无法识别；已停止并保留诊断状态",
                )
                return
            }
            nodeScrollAttempts = 0
            nodePendingSegmentedScanAfterRearm = true
            nodeViewportScanner.reset()
            if (activeSessionId == sessionId) {
                _state.value = _state.value.copy(
                    message = "${label}局部微调无效，重新开始整段地图扫描（第${nodeSearchRearmCount}轮）",
                )
            }
            return
        }
        if (lastNodeActionAt != Long.MIN_VALUE &&
            timestampMillis - lastNodeActionAt < labyrinthNodeRecoveryNudgeIntervalMillis(nodeRecoveryNudgeCount, nodeSearchRearmCount)
        ) return
        val direction = labyrinthNodeRecoveryNudgeDirection(nodeRecoveryNudgeCount)
        val swipe = labyrinthMapNudge(frameWidth, frameHeight, direction, avoidRects) ?: return
        if (!beginGuardedAction()) return
        val authorization = authorizeMapAction(MapActionKind.MAP_NUDGE, label, timestampMillis, targetBlockId, direction = direction)
        if (authorization == null) {
            endGuardedAction()
            return
        }
        val attempt = nodeRecoveryNudgeCount + 1
        lastNodeActionAt = timestampMillis
        resetNodeScrollSearchGate()
        resetPendingNodeClickStability()
        resetStrongRouteTargetBinding()
        nodeConflictRecovery.reset()
        nodeLog(
            "node-nudge-dispatch target=$label attempt=$attempt direction=${direction.name} " +
                "reason=$reason viewport=$viewportSignature swipe=" +
                "${swipe.start.x.toInt()},${swipe.start.y.toInt()}->${swipe.end.x.toInt()},${swipe.end.y.toInt()}",
            warning = true,
        )
        launchRouteInput(authorization, onSuppressed = { lastNodeActionAt = Long.MIN_VALUE }) {
            val executor = actionExecutor
            val result = if (executor == null) {
                AutomationActionResult.Rejected(swipe, "动作执行器不可用")
            } else {
                executeBalancedAction(executor, sessionId, swipe)
            }
            recordRouteReceipt(authorization, result, nodeTransition = false)
            when (result) {
                is AutomationActionResult.Executed -> {
                    nodeRecoveryNudgeCount = attempt
                    nodeErrorStreak = 0
                    if (activeSessionId == sessionId) {
                        val directionLabel = when (direction) {
                            LabyrinthMapScanDirection.FORWARD -> "向右轻移"
                            LabyrinthMapScanDirection.BACKWARD -> "向左轻移"
                        }
                        val current = _state.value
                        _state.value = current.copy(
                            actionCount = current.actionCount + 1,
                            lastActionLabel = "微调地图重新识别 $label",
                            message = "已${directionLabel}地图制造新背景证据，重新识别$label（第${attempt}次微调）",
                        )
                        overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                    }
                }
                is AutomationActionResult.Rejected -> {
                    lastNodeActionAt = Long.MIN_VALUE
                    if (result.reason == GAME_NOT_FOREGROUND_REASON) {
                        publishWaitingForGameForeground(sessionId)
                    } else if (activeSessionId == sessionId) {
                        _state.value = _state.value.copy(message = "地图微调未执行：${result.reason}；保持节点页并等待重试")
                        overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                    }
                }
                AutomationActionResult.StaleSession -> Unit
                AutomationActionResult.Paused -> Unit
                is AutomationActionResult.DryRun -> Unit
            }
        }
    }

    private fun requestNodeMapScroll(
        sessionId: AutomationSessionId,
        label: String,
        frameWidth: Int,
        frameHeight: Int,
        timestampMillis: Long,
        viewportSignature: String,
        avoidRects: List<EntryPixelRect>,
    ) {
        nodeLog(
            "node-scroll-request target=$label attempt=${nodeScrollAttempts + 1}/$MAX_NODE_SCROLL_ATTEMPTS " +
                "frame=${frameWidth}x${frameHeight} viewport=$viewportSignature " +
                nodeViewportScanner.diagnostics(nodeSession?.getLastMatchResult()?.nextNode?.blockId),
            warning = true,
        )
        val routeTarget = nodeSession?.getLastMatchResult()?.nextNode
        if (routeTarget == null) {
            logNodeScrollTerminalDiagnostics(
                label = label,
                reason = "MISSING_ROUTE_TARGET",
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                viewportSignature = viewportSignature,
            )
            finishFromPlanner(sessionId, "路线缺少待定位节点，无法继续扫描：$label")
            return
        }
        if (nodeScrollAttempts >= MAX_NODE_SCROLL_ATTEMPTS) {
            nodePendingSegmentedScanAfterRearm = false
            logNodeScrollTerminalDiagnostics(
                label = label,
                reason = "MAX_ATTEMPTS_SWITCH_TO_LOCAL_RECOVERY",
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                viewportSignature = viewportSignature,
            )
            requestNodeMapNudge(
                sessionId = sessionId,
                label = label,
                targetBlockId = routeTarget.blockId,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                timestampMillis = timestampMillis,
                viewportSignature = viewportSignature,
                avoidRects = avoidRects,
                reason = "segmented-scan-budget-exhausted",
            )
            return
        }
        val hasVisualViewport = viewportSignature.isNotBlank()
        if (hasVisualViewport && nodeViewportScanner.awaitingSwipeOutcome()) {
            if (activeSessionId == sessionId) {
                _state.value = _state.value.copy(message = "已滚动地图，等待视口稳定并判断是否到达边界；暂不连续滑动")
            }
            return
        }
        val scanPlan = if (hasVisualViewport) {
            nodeViewportScanner.plan(
                targetBlockId = routeTarget.blockId,
                targetLogicalColumn = routeTarget.column,
            )
        } else {
            labyrinthBlindMapScanPlan(
                currentNodeId = nodeSession?.getState()?.currentNodeId ?: 0L,
                targetLogicalColumn = routeTarget.column,
                completedAttempts = nodeScrollAttempts,
                reverseAfterAttempts = MAX_NODE_SCROLL_ATTEMPTS / 2,
            )
        }
        if (scanPlan == null) {
            nodePendingSegmentedScanAfterRearm = false
            logNodeScrollTerminalDiagnostics(
                label = label,
                reason = "${nodeViewportScanner.exhaustionReason()}:switch-to-local-recovery",
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                viewportSignature = viewportSignature,
            )
            requestNodeMapNudge(
                sessionId = sessionId,
                label = label,
                targetBlockId = routeTarget.blockId,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                timestampMillis = timestampMillis,
                viewportSignature = viewportSignature,
                avoidRects = avoidRects,
                reason = nodeViewportScanner.exhaustionReason(),
            )
            return
        }
        if (lastNodeActionAt != Long.MIN_VALUE &&
            timestampMillis - lastNodeActionAt < NODE_CLICK_INTERVAL_MILLIS
        ) {
            return
        }
        val swipe = labyrinthMapSwipe(frameWidth, frameHeight, scanPlan.direction, avoidRects) ?: run {
            finishFromPlanner(sessionId, "地图尺寸无效，无法滚动到下一节点：$label")
            return
        }
        if (!beginGuardedAction()) return
        val authorization = authorizeMapAction(MapActionKind.MAP_SCROLL, label, timestampMillis, direction = scanPlan.direction)
        if (authorization == null) {
            endGuardedAction()
            return
        }
        nodeScrollAttempts++
        resetNodeScrollSearchGate()
        resetStrongRouteTargetBinding()
        lastNodeScrollSourceSignature = viewportSignature
        lastNodeActionAt = timestampMillis
        nodeLog(
            "node-scroll-dispatch target=$label direction=${scanPlan.direction.name} " +
                "reason=${scanPlan.reason} viewport=$viewportSignature " +
                "swipe=${swipe.start.x.toInt()},${swipe.start.y.toInt()}->" +
                "${swipe.end.x.toInt()},${swipe.end.y.toInt()} avoidRects=${avoidRects.size}",
        )
        launchRouteInput(authorization, onSuppressed = {
            nodeScrollAttempts = (nodeScrollAttempts - 1).coerceAtLeast(0)
            lastNodeActionAt = Long.MIN_VALUE
            lastNodeScrollSourceSignature = null
        }) {
            val executor = actionExecutor
            val result = if (executor == null) {
                AutomationActionResult.Rejected(swipe, "动作执行器不可用")
            } else {
                executeBalancedAction(executor, sessionId, swipe)
            }
            recordRouteReceipt(authorization, result, nodeTransition = false)
            when (result) {
                is AutomationActionResult.Executed -> {
                    if (hasVisualViewport) {
                        nodeViewportScanner.recordSwipe(scanPlan.direction, nodeViewportScanner.currentSignature())
                    }
                    if (activeSessionId == sessionId) {
                        val current = _state.value
                        val directionLabel = when (scanPlan.direction) {
                            LabyrinthMapScanDirection.FORWARD -> "向右"
                            LabyrinthMapScanDirection.BACKWARD -> "向左"
                        }
                        _state.value = current.copy(
                            actionCount = current.actionCount + 1,
                            lastActionLabel = "滚动地图寻找 $label",
                            message = "已${directionLabel}搜索地图，等待画面稳定后重新识别下一节点（" +
                                "$nodeScrollAttempts/$MAX_NODE_SCROLL_ATTEMPTS）",
                        )
                        overlayCoordinator.update(sessionId, buildOverlayPresentation(sessionId))
                    }
                }

                is AutomationActionResult.Rejected -> {
                    if (result.reason == GAME_NOT_FOREGROUND_REASON) {
                        nodeScrollAttempts = (nodeScrollAttempts - 1).coerceAtLeast(0)
                        publishWaitingForGameForeground(sessionId)
                    } else {
                        stopFromRunLogic("地图滚动被拒绝：${result.reason}")
                    }
                }
                AutomationActionResult.StaleSession -> Unit
                AutomationActionResult.Paused -> Unit
                is AutomationActionResult.DryRun -> Unit
            }
        }
    }

    private fun logNodeScrollTerminalDiagnostics(
        label: String,
        reason: String,
        frameWidth: Int,
        frameHeight: Int,
        viewportSignature: String,
    ) {
        val session = nodeSession
        val rawCandidates = session?.getLastClassifications().orEmpty().joinToString(";") { candidate ->
            "${candidate.column}/${candidate.row}:${LabyrinthNodeTypes.labelOf(candidate.blockType)}" +
                "@${"%.2f".format(candidate.confidence)}:" +
                "click=${candidate.isClickable}:" +
                "cyan=${"%.2f".format(candidate.cyanGlowScore)}:" +
                "cyanRows=${"%.2f".format(candidate.cyanGlowRowCoverage)}:" +
                "purple=${"%.2f".format(candidate.purpleGlowScore)}:" +
                "purpleRows=${"%.2f".format(candidate.purpleGlowRowCoverage)}:" +
                "purpleSide=${"%.2f".format(candidate.purpleGlowSideScore)}:" +
                "purpleLower=${"%.2f".format(candidate.purpleGlowLowerScore)}:" +
                "color=${"%.2f".format(candidate.colorRoiScore)}:" +
                "rect=${candidate.screenRect}:template=${candidate.templateId}"
        }.ifBlank { "none" }
        val match = session?.getLastMatchResult()
        val mappings = match?.visibleNodes.orEmpty().joinToString(";") { mapping ->
            "${mapping.blockId}:${LabyrinthNodeTypes.labelOf(mapping.blockType)}:" +
                "rect=${mapping.screenRect}"
        }.ifBlank { "none" }
        val conflicts = match?.conflicts.orEmpty().joinToString(";") { conflict ->
            "${conflict.reason}:${conflict.blockId}:" +
                "expected=${LabyrinthNodeTypes.labelOf(conflict.expectedBlockType)}:" +
                "detected=${LabyrinthNodeTypes.labelOf(conflict.detectedBlockType)}:" +
                "rect=${conflict.screenRect}"
        }.ifBlank { "none" }
        val topology = match?.topologyMappings.orEmpty().joinToString(";") { mapping ->
            "${mapping.blockId}:${LabyrinthNodeTypes.labelOf(mapping.expectedBlockType)}:" +
                "visual=${mapping.visualColumn}/${mapping.visualRow}:" +
                "detected=${LabyrinthNodeTypes.labelOf(mapping.detectedBlockType)}:" +
                "topo=${"%.2f".format(mapping.topologyConfidence)}:" +
                "rect=${mapping.screenRect}"
        }.ifBlank { "none" }
        val topologyColumns = match?.topologyObservedColumns.orEmpty().joinToString(";") { column ->
            "v${column.visualColumn}@${column.centerX}[${column.nodeCount}]->" +
                "c${column.mappedLogicalColumn ?: "?"}"
        }.ifBlank { "none" }
        val routeTarget = match?.nextNode?.let { node ->
            "${node.blockId}:${LabyrinthNodeTypes.labelOf(node.blockType)}"
        } ?: label
        nodeLog(
            "node-scroll-terminal reason=$reason target=$routeTarget " +
                "frame=${frameWidth}x${frameHeight} viewport=$viewportSignature " +
                "columnOffset=${match?.logicalColumnOffset ?: "unknown"} " +
                "topologyScore=${match?.topologyAlignmentScore ?: 0.0} " +
                "scan=${nodeViewportScanner.diagnostics(match?.nextNode?.blockId)} " +
                "topologyColumns=[$topologyColumns] topology=[$topology] " +
                "raw=[$rawCandidates] mapped=[$mappings] conflicts=[$conflicts]",
            warning = true,
        )
    }

    private fun publishRouteProgress(
        sessionId: AutomationSessionId,
        session: LabyrinthNodeSession,
        nextLabel: String?,
        nextRect: EntryPixelRect?,
        complete: Boolean = false,
    ) {
        if (activeSessionId != sessionId) return
        val nodeState = session.getState()
        _state.value = _state.value.copy(
            routeProgress = LabyrinthRouteProgress(
                currentArea = nodeState.currentArea,
                visitedCount = nodeState.visitedNodes.size,
                routeNodeCount = routeNodeCount,
                nextNodeLabel = nextLabel,
                nextNodeRect = nextRect,
                complete = complete || nodeState.isComplete,
            ),
        )
    }

    private fun buildOverlayPresentation(sessionId: AutomationSessionId): AutomationOverlayPresentation {
        val current = _state.value
        val result = current.lastResult
        val pageOwner = result?.observation?.state
            ?.let(::labyrinthPageUiOwner)
            ?: LabyrinthPageUiOwner.NONE
        val detail = buildList {
            if (pageOwner == LabyrinthPageUiOwner.BATTLE_TEAM_SELECTION) {
                if (current.paused) {
                    current.battleTeamSelectionPlan?.overlayLines()?.let(::addAll)
                    current.battleTeamRecommendation?.overlayLines()?.let(::addAll)
                } else {
                    current.battleTeamSelectionPlan?.compactOverlayLines()?.let(::addAll)
                    current.battleTeamRecommendation?.compactOverlayLine()?.let(::add)
                }
                current.battleTeamRecommendationUnavailableReason?.let {
                    add("第一队建议不可用：$it")
                }
            }
            add("进入处理帧：${current.receivedFrameCount}")
            current.lastActionLabel?.let { add("最近动作记录：$it") }
            if (current.roleRewardChoiceDecision != null) add("角色建议为当前预览；以动作记录和游戏反馈为准")
            pendingBattleTeamAction?.let { add("编组动作等待反馈：${it.label}") }
            add("识别帧：${current.frameCount}")
            if (pageOwner == LabyrinthPageUiOwner.NODE_SELECTION) {
                nodeRelicStackSummary(result)?.let { add("地图遗物：$it") }
            }
            if (!current.dryRun) {
                add("动作：${current.actionCount}")
                add("输入显示器：${CaptureStateRegistry.gestureDisplayId()}")
            }
            if (result == null) {
                add("页面：等待首个游戏画面")
                add("捕获：${if (captureActive()) "运行中" else "已停止"}")
                add("帧消费者：${CaptureFrameBus.currentOwner() ?: "无"}")
                if (!captureActive()) {
                    CaptureStateRegistry.lastStopReason()?.let { add("捕获停止原因：$it") }
                }
                current.message?.takeIf(String::isNotBlank)?.let { add("状态：$it") }
            } else {
                add("页面：${result.observation.state.name}")
                add("置信度：${"%.3f".format(result.observation.confidence)}")
                add("耗时：${result.elapsedMillis} ms")
                if (result.observation.state == LabyrinthEntryPageState.UNKNOWN) {
                    val scores = result.observation.anchorScores
                    val nodeHeader = maxOf(
                        scores[EntryAnchorId.NODE_HEADER],
                        scores[EntryAnchorId.NODE_HEADER_STANDARD],
                    )
                    val nodeLeft = maxOf(
                        scores[EntryAnchorId.NODE_CHARACTERS],
                        scores[EntryAnchorId.NODE_CHARACTERS_STANDARD],
                        scores[EntryAnchorId.NODE_RELICS],
                        scores[EntryAnchorId.NODE_RELICS_STANDARD],
                    )
                    val nodeRight = maxOf(
                        scores[EntryAnchorId.NODE_RETREAT],
                        scores[EntryAnchorId.NODE_RETREAT_STANDARD],
                        scores[EntryAnchorId.NODE_RETURN],
                        scores[EntryAnchorId.NODE_RETURN_STANDARD],
                    )
                    val nodeSelectionScore =
                        result.observation.stateScores[LabyrinthEntryPageState.NODE_SELECTION] ?: 0.0
                    val nodeMapViewScore =
                        result.observation.stateScores[LabyrinthEntryPageState.NODE_MAP_VIEW] ?: 0.0
                    add(
                        "节点诊断：选=${"%.2f".format(nodeSelectionScore)} · " +
                            "看=${"%.2f".format(nodeMapViewScore)} · " +
                            "头=${"%.2f".format(nodeHeader)} · 左=${"%.2f".format(nodeLeft)} · " +
                            "右=${"%.2f".format(nodeRight)}",
                    )
                }
                result.matchedFeatures.take(3).takeIf(List<String>::isNotEmpty)?.let {
                    add("特征：${it.joinToString()}")
                }
                result.nodeClassifications
                    .groupingBy { it.blockType }
                    .eachCount()
                    .entries
                    .sortedBy { it.key }
                    .takeIf { it.isNotEmpty() }
                    ?.let { nodes ->
                        add(
                            "节点：" + nodes.joinToString("、") { (type, count) ->
                                "${LabyrinthNodeTypes.labelOf(type)}×$count"
                            },
                        )
                    }
                result.characterMatches
                    .takeIf(List<*>::isNotEmpty)
                    ?.let { characters ->
                        add(
                            "角色：" + characters.joinToString("、") { character ->
                                character.displayName ?: "未收录"
                            },
                        )
                }
                if (pageOwner == LabyrinthPageUiOwner.CHARACTER_SELECTION) {
                    when (val decision = current.roleRewardChoiceDecision) {
                        is LabyrinthRoleRewardChoiceDecision.Select -> {
                            add(
                                "角色三选一建议（预览）：${decision.characterId} ${decision.displayName}" +
                                    if (decision.actionSafe) "" else "（仅推荐）",
                            )
                            decision.safetyNote?.let { add("推荐安全状态：$it") }
                        }
                        is LabyrinthRoleRewardChoiceDecision.Wait ->
                            add("角色三选一等待：${decision.reason}")
                        null -> Unit
                    }
                }
                result.battleTeamSelection?.let { team ->
                    if (team.recognitionState == LabyrinthBattleTeamRecognitionState.WAITING_FOR_STABILITY) {
                        add("编组：${team.currentFilter.label} · 角色列表变化，等待稳定")
                    } else {
                        val recognized = team.recognizedCharacterCount
                        val total = team.visibleCharacters.size + team.selectedCharacters.size
                        add(
                            "编组：${team.currentFilter.label} · 角色 $recognized/$total · " +
                                if (team.scrollbar.canScroll) "可滚动" else "滚动条未测得",
                        )
                        team.selectedCharacters
                            .mapNotNull { it.displayName }
                            .takeIf(List<String>::isNotEmpty)
                            ?.let { add("当前队伍：${it.joinToString("、")}") }
                    }
                }
                result.linkChoiceSelection?.let { link ->
                    add(
                        "连结印记：" + link.choices.joinToString("、") { choice ->
                            val rank = choice.priorityRank.takeIf { it != Int.MAX_VALUE }?.let { "#$it" } ?: "#?"
                            "$rank${choice.element.label}(${"%.2f".format(choice.confidence)})"
                        },
                    )
                    add("属性优先级：${link.priority.label}")
                    link.preferredChoice?.let { preferred ->
                        add(
                            "当前建议：${preferred.slotId.removePrefix("link_choice_")}号卡 · " +
                                "${preferred.element.label}（优先${preferred.priorityRank}）",
                        )
                    }
                }
                result.eventChoiceSelection?.let { event ->
                    add(
                        "事件OCR：${event.event.id} · ${"%.2f".format(event.confidence)}" +
                            " / 差${"%.2f".format(event.rivalMargin)} · 稳定${event.stableFrames}" +
                            if (event.trusted) " · 可信" else " · 待确认",
                    )
                    when (val decision = current.eventChoiceDecision) {
                        is LabyrinthEventChoiceDecision.Select -> add(
                            "事件建议：${decision.choiceId} ${decision.label} · ${"%.2f".format(decision.utility)}" +
                                if (decision.actionSafe) " · 可执行" else " · 仅推荐",
                        )
                        is LabyrinthEventChoiceDecision.Wait -> add("事件等待：${decision.reason}")
                        null -> Unit
                    }
                }
                result.relicChoiceSelection?.let { relics ->
                    add(
                        "迷宫遗物：" + relics.choices.joinToString("、") { relic ->
                            val identity = relic.displayName ?: relic.suspectedDisplayName ?: "未确认"
                            val attribute = relic.attribute ?: relic.suspectedAttribute ?: "未知属性"
                            val bonus = relic.attributeBonus
                                ?.takeIf(String::isNotBlank)
                                ?.let { "+$it" }
                                .orEmpty()
                            val prefix = if (relic.recognized) "" else "疑似"
                            val currentStacks = relic.currentMarkStacks?.let { "/当前$it" }.orEmpty()
                            "$prefix$identity[$attribute$bonus$currentStacks](${"%.2f".format(relic.confidence)}/差${"%.2f".format(relic.rivalMargin)})"
                        },
                    )
                    val lockedRelic = pendingRelicSelection?.takeIf { relicChoiceCommitted }
                    if (lockedRelic != null) {
                        add("已派发遗物选择（等待确认）：${lockedRelic.displayName ?: lockedRelic.relicId}")
                    }
                    if (lockedRelic == null) currentRelicChoice(result)?.let { decision ->
                        add("当前建议：${decision.choice.displayName ?: "未收录"} · ${decision.reason}")
                    }
                }
                result.nodeRelicStackObservation
                    ?.entries
                    ?.takeIf(List<*>::isNotEmpty)
                    ?.let { entries ->
                        add(
                            "地图遗物层数：" + entries.joinToString("、") { entry ->
                                val mark = entry.attribute ?: "未知"
                                val stacks = entry.stacks?.toString() ?: "?"
                                "$mark$stacks"
                            },
                        )
                    }
                result.shopObservation?.let { shop ->
                    add("商店扫描诊断：" + shopScan.diagnostics().entries.joinToString(" · ") { "${it.key}=${it.value}" })
                    add("商店金币：" + (shop.coinBalance?.takeIf { shop.coinBalanceConfirmed }?.toString() ?: "未确认"))
                    val dialog = shop.dialogState.takeIf { it != LabyrinthShopDialogState.NONE }
                        ?.let { " · 弹窗=${it.name}" }
                        .orEmpty()
                    add(
                            "商店：购买位${shop.items.size} · 可购买${shop.availableItemCount} · " +
                                "按钮识别${shop.recognizedButtonCount}${dialog}",
                    )
                    if (shop.dialogState == LabyrinthShopDialogState.NONE) {
                        add(
                            "商店商品：" + shop.items.joinToString("、") { item ->
                                if (item.kind == LabyrinthShopItemKind.ROLE_IMPRINT) {
                                    "${item.roleImprintLabel ?: "职能印记"}(OCR确认)"
                                } else {
                                    val relic = item.relicMatch
                                    val identity = relic?.displayName ?: relic?.suspectedDisplayName ?: "非遗物/未确认"
                                    val prefix = if (relic?.recognized == true) "" else "疑似"
                                    "$prefix$identity(${"%.2f".format(relic?.confidence ?: 0.0)})"
                                }
                            },
                        )
                        if (plannedShopPurchaseStartedAt != Long.MIN_VALUE) {
                            add("锁定购买目标（等待交易结果）：${pendingShopPurchase?.displayName ?: plannedShopPurchaseRelicId ?: shopDomain.plannedRoleImprintLabel ?: "确认中"}")
                        }
                        shopDomain.displayedDecision(result)?.takeIf { plannedShopPurchaseStartedAt == Long.MIN_VALUE }?.let { decision ->
                            add(
                                "商店策略：" + when (decision) {
                                    is LabyrinthShopDecision.BuyRelic ->
                                        "购买${decision.relicDecision.choice.displayName ?: decision.relicDecision.choice.relicId} · " +
                                            decision.relicDecision.reason
                                    is LabyrinthShopDecision.BuyRoleImprint ->
                                        "购买${decision.label} · ${decision.reason}"
                                    is LabyrinthShopDecision.Refresh -> "刷新 · ${decision.reason}"
                                    is LabyrinthShopDecision.Close -> "关闭 · ${decision.reason}"
                                    is LabyrinthShopDecision.Wait -> "等待 · ${decision.reason}"
                                },
                            )
                        }
                    }
                    shop.purchaseCandidate?.let { candidate ->
                        add(
                            "待购买遗物：${candidate.displayName ?: "未收录"} · " +
                                "${candidate.attribute ?: "未知属性"} · " +
                                "${"%.2f".format(candidate.confidence)}",
                        )
                    }
                }
                shopDomain.shopRefreshTransaction.pending?.let { receipt ->
                    add("商店刷新回执：已提交${shopDomain.refreshesUsedInVisit}次 · 预期费用${receipt.expectedFee}" +
                        " · 前余额${receipt.coinsBefore} · 后余额${receipt.observedCoins ?: "未确认"}" +
                        " · ${receipt.phase} · 稳定帧${receipt.stableFrames} · ${receipt.reason}")
                }
                current.joinedCharacters
                    .takeIf(List<LabyrinthJoinedCharacter>::isNotEmpty)
                    ?.let { characters ->
                        add("已加入：" + characters.joinToString("、") { it.displayName })
                    }
                if (relicMarkStackCalibration.isNotEmpty()) {
                    add("系列记录：" + relicMarkStackCalibration.entries.joinToString("、") { "${it.key.label}${it.value}" })
                }
                val unverifiedSeries = relicStackLedger.unverifiedMarks(clock())
                if (unverifiedSeries.isNotEmpty()) {
                    add("系列层数尚未复核：" + unverifiedSeries.joinToString("、") { it.label })
                }
                if (relicStackLedger.needsAudit) {
                    add("系列层数待核对：" + relicStackLedger.auditMarks.joinToString("、") { it.label } +
                        "；可用系列效果一览复核，不阻塞路线")
                }
                current.observedRelics
                    .takeIf(List<LabyrinthObservedRelic>::isNotEmpty)
                    ?.let { relics ->
                        add(
                            "已观察遗物：" + relics.joinToString("、") {
                                "${it.displayName}[${it.attribute}]"
                            },
                        )
                    }
                current.pendingAcquiredCharacterId?.let { add("待确认获得角色：$it") }
                current.routeProgress?.let { progress ->
                    add(
                        "路线：区域${progress.currentArea} · 已走${progress.visitedCount}/${progress.routeNodeCount}" +
                            if (progress.complete) " · 已完成" else "",
                    )
                    if (pageOwner == LabyrinthPageUiOwner.NODE_SELECTION) {
                        progress.nextNodeLabel?.let { add("下一节点：$it") }
                    }
                }
            }
        }.joinToString("\n")
        return AutomationOverlayPresentation(
            sessionId = sessionId,
            title = if (current.dryRun) "黎明界入口识别" else "黎明界入口流程",
            status = if (current.paused) {
                "已暂停"
            } else if (
                pageOwner == LabyrinthPageUiOwner.BATTLE_TEAM_SELECTION &&
                current.battleTeamSelectionPlan?.teamReady == true
            ) {
                "第一队已一致 · 准备开始战斗"
            } else if (
                pageOwner == LabyrinthPageUiOwner.BATTLE_TEAM_SELECTION &&
                current.battleTeamSelectionPlan != null
            ) {
                val plan = current.battleTeamSelectionPlan
                "自动编组 · 保持${plan.alreadyCorrectIds.size}/取消${plan.needDeselectIds.size}/选择${plan.needSelectIds.size}"
            } else if (
                pageOwner == LabyrinthPageUiOwner.BATTLE_TEAM_SELECTION &&
                current.battleTeamRecommendation != null
            ) {
                val recommendation = current.battleTeamRecommendation
                "推荐第一队 · ${recommendation.damageTypeLabel} · ${"%.2f".format(recommendation.score)}"
            } else if (
                pageOwner == LabyrinthPageUiOwner.EVENT_CHOICE &&
                current.eventChoiceDecision is LabyrinthEventChoiceDecision.Select
            ) {
                val decision = current.eventChoiceDecision
                if (decision.actionSafe) {
                    "事件${decision.eventId}建议 · ${decision.label}"
                } else {
                    "事件${decision.eventId}推荐 · ${decision.label} · 仅建议"
                }
            } else if (
                pageOwner == LabyrinthPageUiOwner.CHARACTER_SELECTION &&
                current.roleRewardChoiceDecision is LabyrinthRoleRewardChoiceDecision.Select
            ) {
                val decision = current.roleRewardChoiceDecision
                if (decision.actionSafe) {
                    "角色三选一建议 · ${decision.displayName}"
                } else {
                    "角色三选一推荐 · ${decision.displayName} · 仅建议"
                }
            } else if (pageOwner == LabyrinthPageUiOwner.NODE_SELECTION) {
                val stacks = nodeRelicStackSummary(result)
                when {
                    stacks != null && current.dryRun -> "只读运行中 · 遗物 $stacks"
                    stacks != null -> "点击运行中 · 遗物 $stacks"
                    current.dryRun -> "只读运行中 · 遗物识别中"
                    else -> "点击运行中 · 遗物识别中"
                }
            } else if (current.dryRun) {
                "只读运行中"
            } else {
                "点击运行中"
            },
            detail = detail,
            dryRun = current.dryRun,
            paused = current.paused,
            boxes = overlayBuilder.buildPageOwnedOverlayBoxes(pageOwner, current, result),
            renderBoxesOnDevice = false,
        )
    }

    private fun nodeRelicStackSummary(result: LabyrinthEntryFrameResult?): String? =
        result?.nodeRelicStackObservation
            ?.entries
            ?.takeIf(List<*>::isNotEmpty)
            ?.joinToString(" ") { entry ->
                val mark = entry.attribute ?: "?"
                val stacks = entry.stacks?.toString() ?: "?"
                "$mark$stacks"
            }

    private fun recycle(frame: CapturedFrame) {
        if (!frame.bitmap.isRecycled) frame.bitmap.recycle()
    }

    private fun describeNodeClassifications(classifications: List<NodeClassification>): String =
        classifications.joinToString(separator = ";") { classification ->
            val rect = classification.screenRect
            "${classification.column}/${classification.row}:" +
                "${LabyrinthNodeTypes.labelOf(classification.blockType)}" +
                "@${"%.2f".format(classification.confidence)}" +
                ":click=${classification.isClickable}" +
                ":glow=cyan${"%.2f".format(classification.cyanGlowScore)}," +
                "rows${"%.2f".format(classification.cyanGlowRowCoverage)}," +
                "purple${"%.2f".format(classification.purpleGlowScore)}," +
                "purpleRows${"%.2f".format(classification.purpleGlowRowCoverage)}," +
                "purpleSide${"%.2f".format(classification.purpleGlowSideScore)}," +
                "purpleLower${"%.2f".format(classification.purpleGlowLowerScore)}" +
                ":color=${"%.2f".format(classification.colorRoiScore)}" +
                ":rect=${rect?.left},${rect?.top},${rect?.width},${rect?.height}" +
                ":template=${classification.templateId}"
        }.ifBlank { "none" }

    private fun logInitial1088Refinement(result: LabyrinthEntryFrameResult, timestampMillis: Long) {
        if (result.observation.state != LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION) {
            initial1088RecoveryGate.reset()
            initial1088EvidenceLogs.reset()
            initial1088RecoveryLogs.reset()
            return
        }
        result.openingCharacterMatches.forEach { match ->
            val evidence = match.initial1088RefinementEvidence ?: return@forEach
            val context = result.initial1088RefinementContext
            val key = labyrinthInitial1088RefinementLogKey(result.openingCharacterSelection?.viewportRevision, context, evidence)
            if (initial1088EvidenceLogs.accept(key, match.slotId)) {
                nodeLog("initial-1088-refinement 精修 frame=" + (context?.frameSequence ?: 0) +
                    " capturedAt=" + timestampMillis + " viewport=" + result.openingCharacterSelection?.viewportRevision +
                    " " + com.landosol.toolbox.labyrinth.debug.labyrinthInitial1088RefinementPayload(match.slotId, evidence, context))
            }
        }
    }

    private fun holdInitial1088Recovery(result: LabyrinthEntryFrameResult, timestampMillis: Long): Boolean {
        if (result.observation.state != LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION ||
            !com.landosol.toolbox.labyrinth.vision.labyrinthOpeningRosterOwnsInitialSelection(result.observation.anchorScores) ||
            labyrinthIsRoleRewardPage(result)) return false
        val eligible = synchronized(actionPlannerLock) {
            actionPlanner?.shouldDeferInitial1088Fallback(result.openingCharacterMatches) == true
        }
        val currentContext = initial1088RefinementContext()
        val evidence = result.openingCharacterMatches.firstOrNull { !it.trusted && it.suspectedCharacterId == "1088" }
            ?.initial1088RefinementEvidence
        val diagnostic = initial1088RecoveryGate.evaluate(eligible, timestampMillis,
            result.initial1088RefinementContext, currentContext, evidence)
        if (eligible || diagnostic.waitedMillis > 0) {
            _state.value = _state.value.copy(initial1088Recovery = diagnostic)
            val key = listOf(diagnostic.status, diagnostic.reason, result.openingCharacterSelection?.viewportRevision,
                currentContext.reason).joinToString("|")
            if (initial1088RecoveryLogs.accept(key)) {
                nodeLog("initial-1088-recovery 恢复 frame=" + (result.initial1088RefinementContext?.frameSequence ?: 0) +
                    " capturedAt=" + timestampMillis + " status=" + diagnostic.status + " reason=" + diagnostic.reason +
                    " waitedMillis=" + diagnostic.waitedMillis + " requiredNewerThan=" + diagnostic.requiredNewerThanMillis)
            }
        }
        if (diagnostic.shouldWait) {
            _state.value = _state.value.copy(message = "疑似新年优衣，开局权限已恢复，等待新帧精修后再决定替补")
        }
        return diagnostic.shouldWait
    }

    private fun nodeLog(message: String, warning: Boolean = false) {
        runCatching {
            if (warning) AppLogger.w(NODE_LOG_TAG, message) else AppLogger.d(NODE_LOG_TAG, message)
        }
    }

    private companion object {
        const val CHANNEL_PROMPT_POLL_MILLIS = 500L
        /** How long one sighting keeps frame actions away from the dialog; > one poll interval. */
        const val CHANNEL_PROMPT_HOLD_MILLIS = 1_500L
        const val NODE_LOG_TAG = "LabyrinthNode"
        const val TEAM_RECOMMENDATION_LOG_TAG = "LabyrinthTeamPlan"
        const val TEAM_SELECTION_PLAN_LOG_TAG = "LabyrinthTeamSelection"
        const val OWNER = "labyrinth-entry-recognition"

        // Matches the capture cadence (MediaProjectionCaptureService.FRAME_INTERVAL_MILLIS = 300).
        // Frames land on 0/300/600/900..., so the old 500 ms gate accepted 0, dropped 300, accepted
        // 600 - pinning the recognition cadence at 600 ms while capture kept producing a 300 ms
        // frame that was thrown away. 300 keeps every frame capture already paid to convert.
        const val FRAME_INTERVAL_MILLIS = 300L
        /** Unlocked fast-mode recognition cadence when low-latency capture (e.g. MuMu renderer IPC) is active. */
        const val FAST_CAPTURE_DETAIL_INTERVAL_MILLIS = 100L
        const val FIRST_FRAME_TIMEOUT_MILLIS = 5_000L
        const val NODE_CLICK_STABLE_FRAMES = 3
        const val MAX_SPECIAL_EQUIPMENT_ESCAPE_TAPS = 4
        /** How long a strong FULL_COLUMN target rect outranks weaker re-bindings without a gesture. */
        const val NODE_STRONG_BINDING_MEMORY_MILLIS = 8_000L
        const val NODE_STRONG_BINDING_MIN_HOLD_MILLIS = 4_000L
        const val NODE_STRONG_BINDING_WATCHDOG_MAX_HOLDS = 20
        const val NODE_STRONG_BINDING_WATCHDOG_MILLIS = 30_000L
        const val NODE_CLICK_INTERVAL_MILLIS = 2_500L
        const val NODE_ENTRY_CONFIRMATION_TIMEOUT_MILLIS = 6_000L
        const val NODE_MOVE_CONFIRMATION_APPEAR_TIMEOUT_MILLIS = 6_000L
        /** Consecutive destination frames that must disagree with the clicked type before stopping. */
        const val NODE_ENTRY_MISMATCH_STABLE_FRAMES = 3
        const val NODE_ENTRY_MISMATCH_STABLE_MILLIS = 450L
        const val MAX_NODE_TAP_ATTEMPTS = 3
        const val MAX_NODE_SCROLL_ATTEMPTS = 6
        const val NODE_CONFLICT_NUDGE_STREAK = 4
        const val NODE_WAIT_NUDGE_STREAK = 8
        const val BATTLE_COMPLETION_GRACE_MILLIS = 2_500L
        /** Full scan+nudge rounds before the node is declared unrecognisable. */
        const val MAX_NODE_SEARCH_REARMS = 5
        const val NODE_SCROLL_CURRENT_VIEW_STABLE_FRAMES = 5
        const val NODE_SCROLL_CURRENT_VIEW_MIN_WAIT_MILLIS = 1_500L
        const val NODE_TARGET_VISIBLE_MAX_WAIT_FRAMES = 12
        const val NODE_TARGET_VISIBLE_MAX_WAIT_MILLIS = 6_000L
        const val MAX_NODE_ERROR_STREAK = 20

        const val POST_ENTRY_STABLE_FRAMES = 2
        const val POST_ENTRY_STABLE_MIN_SPAN_MILLIS = 150L
        const val MANUAL_RESUME_TIMEOUT_MILLIS = 10_000L
        const val POST_ENTRY_ACTION_INTERVAL_MILLIS = 1_500L
        const val POST_ENTRY_CROSS_PAGE_ACTION_INTERVAL_MILLIS = 450L
        const val MAX_EVENT_CHOICE_COMMIT_ATTEMPTS = 3
        /** Lost-tap retries allowed on a single-pick choice page before the run stops. */
        const val MAX_SELECTION_COMMIT_ATTEMPTS = 3
        const val SHOP_SWIPE_X_RATIO = 0.823f
        const val SHOP_SWIPE_TOP_Y_RATIO = 0.389f
        const val SHOP_SWIPE_BOTTOM_Y_RATIO = 0.704f
        const val SHOP_SCROLL_DURATION_MILLIS = 360L
        const val CHARACTER_ACQUISITION_ACTION_INTERVAL_MILLIS = 650L
        const val NODE_MAP_SETTLE_AFTER_POST_ACTION_MILLIS = 2_000L
        const val EVENT_COMPLETION_REWARD_SETTLE_MILLIS = 3_000L
        const val EVENT_COMPLETION_STABLE_FRAMES = 2
        const val MAX_POST_ENTRY_ATTEMPTS = 6
        const val BATTLE_TEAM_CHARACTER_FEEDBACK_TIMEOUT_MILLIS = 4_000L
        /**
         * 「编组页动作派发后，画面还允许原地不动多久」。
         *
         * 取值 4 秒的依据：必须**大于** [LabyrinthBattleWaitPolicy] 自己的 3 秒「注入后可能还是旧编组页」
         * 宽限，否则一次慢一点的正常切换会被误判成「没被收下」；实机帧率约 600ms 一帧，4 秒保证了宽限
         * 过后至少还有一帧可判；而真正被吞掉的那一下在实机上是十几秒原地不动，4 秒离它很远。
         * 总的可重试次数由 [MAX_BATTLE_TEAM_ACTION_UNCONFIRMED] 兜底。
         */
        const val BATTLE_TEAM_ACTION_ACK_TIMEOUT_MILLIS = 4_000L
        /** 连续多少次「编组页动作派发后画面没动」就停机（每次之间都重新规划并重发，不是静默等待）。 */
        const val MAX_BATTLE_TEAM_ACTION_UNCONFIRMED = 3
        const val MAX_BATTLE_TEAM_STEP_ATTEMPTS = 3
        const val MAX_BATTLE_TEAM_SCROLL_ACTIONS = 48
        const val MAX_EFFECTIVE_SCAN_SCROLL_ACTIONS = 48
        const val ROSTER_DETAIL_RECOVERY_MILLIS = 8_000L
        const val EFFECTIVE_SCAN_UNSAFE_SETTLE_MILLIS = 1_500L
        val EFFECTIVE_SCAN_CONTEXT_IDS = listOf("__effective-effect-scan__")
        const val MAX_EVENT_ACTIONS = 16
        const val MAX_CHARACTER_ACQUISITION_CLICKS = 40
        const val CHARACTER_ACQUISITION_TIMEOUT_MILLIS = 30_000L
        const val MAX_POST_BOSS_UNKNOWN_ATTEMPTS = 40
        const val FINAL_HOME_RETURN_TIMEOUT_MILLIS = 20_000L
        const val UNKNOWN_POST_ENTRY_TIMEOUT_MILLIS = 30_000L
        const val POST_ENTRY_SELECTION_MIN_SCORE = 0.45
        const val POST_ENTRY_ANCHOR_MIN_SCORE = 0.45
        const val SESSION_BLOCK_STABLE_FRAMES = 2
        const val RETURNED_TO_START_FLOW_STABLE_FRAMES = 2
        const val SESSION_RETURN_TITLE_ACTION_INTERVAL_MILLIS = 1_500L
        const val EVENT_FREE_ROLE_INVITE_DISABLED_MIN_SCORE = 0.72
        const val MAX_SESSION_RETURN_TITLE_ATTEMPTS = 6
        const val STRICT_CEILING_QUANTILE = 1.0
        const val STRICT_CEILING_REMAINING_SEC = 90.0
        const val BACKGROUND_EXPECTED_SCORE_TIMEOUT_MILLIS = 3_000L
    }
}

internal fun labyrinthBattlePlanningRoster(
    currentJoined: List<LabyrinthJoinedCharacter>,
    lastKnownJoined: List<LabyrinthJoinedCharacter>,
): List<LabyrinthJoinedCharacter> = currentJoined.ifEmpty { lastKnownJoined }

/**
 * Only BOSS battles share a multi-team committed exclusion pool across teams. Normal and EX
 * battles are single-team: if a start tap is dropped and the frame returns to team selection,
 * reusing committed IDs would exclude the opening five-character roster and misreport empty pool.
 */
internal fun labyrinthBattleCommittedExclusions(
    combatKind: LabyrinthCombatKind?,
    committedBossIds: Set<String>,
): Set<String> = if (combatKind == LabyrinthCombatKind.BOSS) committedBossIds else emptySet()

private val LabyrinthAccountBlockPolicy.cacheKey: String get() = "$accountId/$revision/$fingerprint"

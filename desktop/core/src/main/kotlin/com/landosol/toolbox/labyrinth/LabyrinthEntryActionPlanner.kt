package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.automation.AutomationAction
import com.landosol.toolbox.automation.CoordinateMapper
import com.landosol.toolbox.automation.PixelRect
import com.landosol.toolbox.automation.PixelSize
import com.landosol.toolbox.automation.ScreenPoint
import com.landosol.toolbox.labyrinth.vision.EntryAnchorId
import com.landosol.toolbox.labyrinth.vision.EntryAnchorMatch
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthAnchorScores
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleElementFilter
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleCharacterMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleTeamObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleTeamRecognitionState
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryRedundancyKind
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryRedundancyObservation

data class LabyrinthEntryActionPlannerConfig(
    val stableFrames: Int = 2,
    val manualCharacterSelection: Boolean = false,
    val requireConfiguredOpeningRoster: Boolean = false,
    val pageActionIntervalMillis: Long = 1_200L,
    /**
     * 标题页点一下后，渠道服（小米 SDK）冷启动要先走一遍 SDK 登录，标题画面会原地停留 10 秒以上。
     * 若沿用 1.2 秒间隔，3 次尝试在 4 秒内耗尽，会被判成「动作连续失败」而停机。
     */
    val titleTapIntervalMillis: Long = 5_000L,
    val dawnRealmActionIntervalMillis: Long = 8_000L,
    val preAnnouncementClickIntervalMillis: Long = 900L,
    val maxPageActionAttempts: Int = 3,
    /** 每日 5 点自然更新后登录常连续弹出多条活动/系统公告，允许更宽的连续关闭上限。 */
    val maxAnnouncementCloseAttempts: Int = maxOf(maxPageActionAttempts, 8),
    /**
     * Aligned with [preAnnouncementTimeoutMillis] / [preAnnouncementClickIntervalMillis] so slow
     * pre-home loading does not exhaust click count at ~27s before the 45s timeout budget.
     */
    val maxPreAnnouncementClicks: Int = 50,
    val preAnnouncementTimeoutMillis: Long = 45_000L,
    /** Interval between OCR-guided pre-home redundancy clicks (download/popup/cutscene). */
    val entryRedundancyActionIntervalMillis: Long = 1_200L,
    /** Same OCR button target repeat limit before suppressing it as unresponsive. */
    val maxSameRedundancyTargetAttempts: Int = 4,
    /** Total OCR-guided pre-home redundancy clicks allowed before reaching Adventure. */
    val maxEntryRedundancyActions: Int = 30,
    /** Continuous UNKNOWN + NO_ACTIONABLE_BUTTON wait after announcement/home before fallback tap. */
    val postAnnouncementFallbackDelayMillis: Long = 4_000L,
    /** Stall ceiling when an active download shows no progress change. */
    val downloadStallTimeoutMillis: Long = 120_000L,
    /** Cumulative download wait ceiling excluded from [totalTimeoutMillis]. */
    val maxDownloadTotalMillis: Long = 600_000L,
    val characterSelectionClickIntervalMillis: Long = 2_000L,
    val openingSelectionFeedbackTimeoutMillis: Long = 3_000L,
    /** Stable roster frames that must agree the tapped card is still unselected before stopping. */
    val openingSelectionFeedbackStableFrames: Int = 2,
    /** Absolute ceiling regardless of stability, so a permanently unstable roster cannot hang. */
    val openingSelectionFeedbackHardTimeoutMillis: Long = 12_000L,
    val openingRosterScrollIntervalMillis: Long = 900L,
    val maxOpeningRosterScrolls: Int = 12,
    val openingRosterBottomStableFrames: Int = 3,
    val characterAcquisitionClickIntervalMillis: Long = 600L,
    val maxCharacterAcquisitionClicks: Int = 40,
    val characterAcquisitionTimeoutMillis: Long = 30_000L,
    val selectionReadyMinScore: Double = 0.45,
    /** A stable map seen without any opening roster page is treated as a mid-run handoff. */
    val midRunNodeSelectionStableFrames: Int = 6,
    /** Minimum wall-clock duration a map must remain stable before mid-run handoff (guards high-FPS capture). */
    val midRunNodeSelectionMinElapsedMillis: Long = 0L,
    val totalTimeoutMillis: Long = 120_000L,
    /** Per-stage ceiling for positively recognized loading pages (comic / pre-home data sync). */
    val preAnnouncementLoadingTimeoutMillis: Long =
        maxOf(preAnnouncementTimeoutMillis, 90_000L.coerceAtMost(totalTimeoutMillis)),
) {
    init {
        require(stableFrames > 0)
        require(pageActionIntervalMillis > 0)
        require(dawnRealmActionIntervalMillis > 0)
        require(preAnnouncementClickIntervalMillis > 0)
        require(maxPageActionAttempts > 0)
        require(maxAnnouncementCloseAttempts >= maxPageActionAttempts)
        require(maxPreAnnouncementClicks > 0)
        require(preAnnouncementTimeoutMillis > 0)
        require(entryRedundancyActionIntervalMillis > 0)
        require(maxSameRedundancyTargetAttempts > 0)
        require(maxEntryRedundancyActions > 0)
        require(postAnnouncementFallbackDelayMillis >= 0)
        require(downloadStallTimeoutMillis > 0)
        require(maxDownloadTotalMillis >= downloadStallTimeoutMillis)
        require(preAnnouncementLoadingTimeoutMillis >= preAnnouncementTimeoutMillis)
        require(characterSelectionClickIntervalMillis > 0)
        require(openingSelectionFeedbackTimeoutMillis > 0)
        require(openingSelectionFeedbackStableFrames > 0)
        require(openingSelectionFeedbackHardTimeoutMillis >= openingSelectionFeedbackTimeoutMillis)
        require(openingRosterScrollIntervalMillis > 0)
        require(maxOpeningRosterScrolls > 0)
        require(openingRosterBottomStableFrames > 0)
        require(characterAcquisitionClickIntervalMillis > 0)
        require(maxCharacterAcquisitionClicks > 0)
        require(characterAcquisitionTimeoutMillis > 0)
        require(selectionReadyMinScore in 0.0..1.0)
        require(midRunNodeSelectionStableFrames >= stableFrames)
        require(totalTimeoutMillis >= preAnnouncementTimeoutMillis)
        require(totalTimeoutMillis >= preAnnouncementLoadingTimeoutMillis)
        require(totalTimeoutMillis >= characterAcquisitionTimeoutMillis)
    }
}

enum class LabyrinthEntryActionKind {
    TITLE_CONTINUE,
    PRE_ANNOUNCEMENT_CONTINUE,
    CONFIRM_DATA_DOWNLOAD,
    DISMISS_PRE_HOME_DIALOG,
    SKIP_PRE_HOME_CUTSCENE,
    OPEN_ADVENTURE_FROM_REDUNDANCY,
    CLOSE_ANNOUNCEMENT,
    OPEN_ADVENTURE,
    OPEN_DAWN_REALM,
    START_DAWN_REALM,
    RESUME_DAWN_REALM,
    SELECT_INITIAL_CHARACTER,
    SCROLL_INITIAL_CHARACTERS,
    INVITE_INITIAL_CHARACTERS,
    ADVANCE_CHARACTER_ACQUISITION,
    CLOSE_CHARACTER_JOINED,
    CLOSE_ITEM_REWARD,
}

sealed interface LabyrinthEntryActionDecision {
    data class Execute(
        val kind: LabyrinthEntryActionKind,
        val label: String,
        val action: AutomationAction,
    ) : LabyrinthEntryActionDecision

    data class Wait(val reason: String) : LabyrinthEntryActionDecision
    data class Complete(val state: LabyrinthEntryPageState, val reason: String) : LabyrinthEntryActionDecision
    data class Stop(val reason: String) : LabyrinthEntryActionDecision
}

/** Stateful single-step planner. Every call represents one newly recognized frame. */
class LabyrinthEntryActionPlanner(
    private val config: LabyrinthEntryActionPlannerConfig = LabyrinthEntryActionPlannerConfig(),
    private val coordinateMapper: CoordinateMapper = CoordinateMapper(PixelSize(1920, 1080)),
    characterSelectionOrder: List<ScreenPoint> = DEFAULT_CHARACTER_CANDIDATES.shuffled(),
) {
    private val characterSelectionTargets = characterSelectionOrder.distinct().take(REQUIRED_INITIAL_CHARACTERS)
    private var startedAt = Long.MIN_VALUE
    private var preAnnouncementArmed = false
    private var preAnnouncementStartedAt = Long.MIN_VALUE
    private var preAnnouncementLoadingSince = Long.MIN_VALUE
    private var preHomeRedundancyArmed = true
    private var entryRedundancyActions = 0
    private var entryActionGeneration = 0L
    private var lastConsumedRedundancyEvidenceId = 0L
    private var lastRedundancyTargetKey: String? = null
    private var sameRedundancyTargetAttempts = 0
    private val suppressedRedundancyTargetKeys = linkedSetOf<String>()
    private val downloadNoVoiceTappedSignatures = linkedSetOf<String>()
    private var lastDangerousBlockLabel: String? = null
    private var downloadWaitActive = false
    private var downloadLastTickAt = Long.MIN_VALUE
    private var downloadLastProgressAt = Long.MIN_VALUE
    private var lastDownloadProgressText: String? = null
    private var accumulatedDownloadWaitMillis = 0L
    private var postAnnouncementUnknownSince = Long.MIN_VALUE
    private var fallbackTapCount = 0
    private var lastState: LabyrinthEntryPageState? = null
    private var stableFrameCount = 0
    private var attemptsForState = 0
    private var preAnnouncementClicks = 0
    private var lastActionAt = Long.MIN_VALUE
    private var selectedCharacterClicks = 0
    private var characterAcquisitionStartedAt = Long.MIN_VALUE
    private var characterAcquisitionClicks = 0
    private var characterAcquisitionActive = false
    private var joinedPageDetected = false
    private var joinedCloseRequested = false
    internal var openingRosterStarted = false
        private set
    private var openingRosterCompleted = false
    private var resumedExistingRun = false
    private var preLabyrinthObserved = false
    private var allowFreshDawnStart = true
    private var openingRosterPolicy: LabyrinthOpeningRosterPolicy? = null
    private val selectedOpening = linkedMapOf<String, LabyrinthBattleCharacterMatch>()
    private val selectedOpeningCharacterIds get() = selectedOpening.keys
    private val openingSearch = LabyrinthBattleRosterSearch()
    private var proposedOpeningScroll: Pair<LabyrinthBattleRosterScrollDirection, Double>? = null
    internal fun confirmOpeningScrollExecuted() {
        proposedOpeningScroll?.let { (direction, origin) ->
            openingSearch.recordExecutedScroll(direction, origin)
            openingRosterScrollAttempts++
        }
        proposedOpeningScroll = null
    }

    private var openingBlankSince: Long? = null
    private var openingVerifySince: Long? = null
    private var invitedOpening = emptyList<LabyrinthBattleCharacterMatch>()
    private var inviteExecuted = false

    internal fun confirmInviteExecuted() {
        inviteExecuted = invitedOpening.size == REQUIRED_INITIAL_CHARACTERS
    }

    internal fun openingReceipt(page: LabyrinthEntryPageState): List<LabyrinthBattleCharacterMatch> {
        if (openingRosterCompleted) return emptyList()
        val joined = page == LabyrinthEntryPageState.CHARACTER_JOINED
        if (joined && config.manualCharacterSelection && invitedOpening.isEmpty() &&
            selectedOpening.size == REQUIRED_INITIAL_CHARACTERS) return selectedOpening.values.toList()
        val transition = joined || page == LabyrinthEntryPageState.ITEM_REWARD ||
            page == LabyrinthEntryPageState.NODE_SELECTION && lastState == page
        return invitedOpening.takeIf { inviteExecuted && transition }.orEmpty()
    }

    internal fun consumeOpeningReceipt() {
        openingRosterCompleted = true
        inviteExecuted = false
    }

    private fun openingIdentityStatus(policy: LabyrinthOpeningRosterPolicy?): String {
        val missing = policy?.missingSlotNumbers(selectedOpeningCharacterIds)
        val slots = if (missing == null) "仍需核实${(3 - selectedOpening.size).coerceAtLeast(0)}个角色槽"
            else if (missing.isEmpty()) "请核实已选角色是否恰好三名" else "缺少第${missing.joinToString("、")}槽"
        return "已确认角色：${selectedOpening.keys.joinToString("、").ifEmpty { "无" }}；$slots"
    }

    private var pendingOpeningCharacterId: String? = null
    private var pendingOpeningCharacterName: String? = null
    private var pendingOpeningCharacterClickedAt = Long.MIN_VALUE
    private var pendingOpeningStableFramesSeen = 0
    private var openingRosterScrollAttempts = 0
    private var openingRosterBottomMissFrames = 0

    init {
        require(characterSelectionTargets.size == REQUIRED_INITIAL_CHARACTERS) {
            "At least $REQUIRED_INITIAL_CHARACTERS distinct character targets are required"
        }
    }

    fun start(nowMillis: Long) {
        startedAt = nowMillis
        preAnnouncementArmed = false
        preAnnouncementStartedAt = Long.MIN_VALUE
        preAnnouncementLoadingSince = Long.MIN_VALUE
        preHomeRedundancyArmed = true
        entryRedundancyActions = 0
        entryActionGeneration = 0L
        lastConsumedRedundancyEvidenceId = 0L
        lastRedundancyTargetKey = null
        sameRedundancyTargetAttempts = 0
        suppressedRedundancyTargetKeys.clear()
        downloadNoVoiceTappedSignatures.clear()
        lastDangerousBlockLabel = null
        downloadWaitActive = false
        downloadLastTickAt = Long.MIN_VALUE
        downloadLastProgressAt = Long.MIN_VALUE
        lastDownloadProgressText = null
        accumulatedDownloadWaitMillis = 0L
        postAnnouncementUnknownSince = Long.MIN_VALUE
        fallbackTapCount = 0
        lastState = null
        lastNonUnknownState = null
        stableFrameCount = 0
        stableStateSinceMillis = Long.MIN_VALUE
        attemptsForState = 0
        preAnnouncementClicks = 0
        lastActionAt = Long.MIN_VALUE
        resumedExistingRun = false
        preLabyrinthObserved = false
        resetOpeningSelection()
    }

    internal fun resetOpeningSelection() {
        openingRosterStarted = false
        characterAcquisitionStartedAt = Long.MIN_VALUE
        characterAcquisitionClicks = 0
        selectedCharacterClicks = 0
        joinedCloseRequested = false
        joinedPageDetected = false
        proposedOpeningScroll = null
        openingRosterCompleted = false
        characterAcquisitionActive = false
        selectedOpening.clear()
        invitedOpening = emptyList()
        inviteExecuted = false
        openingSearch.reset()
        openingBlankSince = null
        openingVerifySince = null
        pendingOpeningCharacterId = null
        pendingOpeningCharacterName = null
        pendingOpeningCharacterClickedAt = Long.MIN_VALUE
        pendingOpeningStableFramesSeen = 0
        openingRosterScrollAttempts = 0
        openingRosterBottomMissFrames = 0
    }

    fun setAllowFreshDawnStart(allowed: Boolean) {
        allowFreshDawnStart = allowed
    }

    fun configureOpeningRoster(
        guildId: Int?,
        openingRosters: Map<Int, List<List<String>>> = emptyMap(),
        displayNameFor: (String) -> String? = { null },
    ) {
        openingRosterPolicy = LabyrinthOpeningRosterCatalog.policyFor(guildId, openingRosters, displayNameFor)
        resetOpeningSelection()
    }

    /** Called only on the actual opening branch, before allowing a failed preferred-1088 fallback. */
    fun shouldDeferInitial1088Fallback(matches: List<LabyrinthBattleCharacterMatch>): Boolean {
        if (config.manualCharacterSelection) return false
        if (matches.none { !it.trusted && it.suspectedCharacterId == "1088" }) return false
        val policy = openingRosterPolicy ?: return false
        val selected = selectedOpeningCharacterIds + matches.filter { it.selected }.mapNotNull { it.characterId }
        if (pendingOpeningCharacterId != null && pendingOpeningCharacterId !in selected) return false
        val pending = policy.pendingPreferredCandidateIds("1088", selected) ?: return false
        val target = policy.nextVisibleCandidate(matches.mapNotNull { it.characterId }.toSet(), selected)
        return target == null || (target.characterId == "1002" && "1002" in pending)
    }

    fun pendingInitialCharacterId(): String? = pendingOpeningCharacterId

    fun isDownloadInProgress(): Boolean = downloadWaitActive

    fun lastActionTimestampMillis(): Long = lastActionAt

    fun actionGeneration(): Long = entryActionGeneration

    fun isEntryRedundancyActive(): Boolean = preHomeRedundancyArmed && !characterAcquisitionActive

    /**
     * Whether full-frame pre-home OCR inspection is worthwhile on [state] right now.
     *
     * Keeps the happy path free of OCR: normal Title / Announcement / Home frames never submit
     * OCR unless a click did not advance them, and once Adventure / Labyrinth is reached this
     * returns false permanently for the session.
     */
    fun isEntryRedundancyOcrEligible(state: LabyrinthEntryPageState, nowMillis: Long): Boolean {
        if (!preHomeRedundancyArmed || characterAcquisitionActive) return false
        return when (state) {
            LabyrinthEntryPageState.UNKNOWN -> true
            LabyrinthEntryPageState.GAME_LOADING_PROGRESS,
            LabyrinthEntryPageState.PRE_HOME_DATA_LOADING,
            -> downloadWaitActive ||
                (preAnnouncementLoadingSince != Long.MIN_VALUE &&
                    (nowMillis - preAnnouncementLoadingSince).coerceAtLeast(0L) >= LOADING_OCR_INSPECT_DELAY_MILLIS)
            LabyrinthEntryPageState.TITLE_WAITING_TAP,
            LabyrinthEntryPageState.HOME_ANNOUNCEMENT,
            LabyrinthEntryPageState.HOME,
            -> lastNonUnknownState == state && attemptsForState >= 1
            else -> false
        }
    }

    fun decide(
        state: LabyrinthEntryPageState,
        frameWidth: Int,
        frameHeight: Int,
        nowMillis: Long,
        anchorScores: LabyrinthAnchorScores? = null,
        anchorMatches: Map<String, EntryAnchorMatch> = emptyMap(),
        openingCharacterMatches: List<LabyrinthBattleCharacterMatch> = emptyList(),
        openingCharacterSelection: LabyrinthBattleTeamObservation? = null,
        entryRedundancy: LabyrinthEntryRedundancyObservation? = null,
    ): LabyrinthEntryActionDecision {
        if (startedAt == Long.MIN_VALUE) start(nowMillis)
        // 人工选人不应消耗入口总超时；选满后由程序确认邀请并继续角色获得流程。
        if (config.manualCharacterSelection && state == LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION) {
            startedAt = nowMillis
        }
        if (state == LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE) {
            // A resumed server run has already passed the opening roster. It may go directly to
            // the map and must not be held behind the fresh-run roster gate.
            resumedExistingRun = true
        }
        if (state in PRE_LABYRINTH_STATES) {
            preLabyrinthObserved = true
        }
        if (preHomeRedundancyArmed && entryRedundancy?.kind in PRE_LABYRINTH_REDUNDANCY_KINDS) {
            preLabyrinthObserved = true
            preAnnouncementArmed = true
        }
        if (state == LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION) {
            openingRosterStarted = true
        }

        val previousState = lastState
        observe(state, nowMillis)

        // Active game data downloads pause the normal 120s entry ceiling, bounded by stall and
        // cumulative download caps so slow updates do not abort healthy logins.
        if (preHomeRedundancyArmed &&
            !characterAcquisitionActive &&
            state in ENTRY_REDUNDANCY_HOST_STATES &&
            entryRedundancy?.kind == LabyrinthEntryRedundancyKind.DOWNLOAD_IN_PROGRESS
        ) {
            return handleActiveDownloadWait(entryRedundancy, nowMillis)
        } else {
            finishActiveDownloadWaitIfNeeded()
        }

        val effectiveElapsed = (nowMillis - startedAt - accumulatedDownloadWaitMillis).coerceAtLeast(0L)
        if (effectiveElapsed > config.totalTimeoutMillis) {
            val blockSuffix = lastDangerousBlockLabel?.let { "（最近阻塞：$it）" }.orEmpty()
            val openingStatus = if (openingRosterStarted && !openingRosterCompleted)
                "；" + openingIdentityStatus(openingRosterPolicy.takeUnless { config.manualCharacterSelection }) else ""
            return LabyrinthEntryActionDecision.Stop("入口流程超过总超时$blockSuffix$openingStatus")
        }
        if (entryRedundancy != null && entryRedundancy.kind in WAIT_ONLY_OVERLAY_KINDS) {
            lastDangerousBlockLabel = entryRedundancy.label
            return LabyrinthEntryActionDecision.Wait("${entryRedundancy.label}，已暂停自动点击")
        }
        if (
            state == LabyrinthEntryPageState.NODE_SELECTION &&
            !openingRosterStarted &&
            !resumedExistingRun &&
            stableFrameCount >= config.midRunNodeSelectionStableFrames &&
            (config.midRunNodeSelectionMinElapsedMillis <= 0L ||
                nowMillis - stableStateSinceMillis >= config.midRunNodeSelectionMinElapsedMillis)
        ) {
            // A fresh run exposes a short node-map glimpse before initial role selection. A map
            // that remains stable beyond that window is a user-started mid-run session instead.
            resumedExistingRun = true
        }
        if (characterAcquisitionActive && state == LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION &&
            openingCharacterSelection?.recognitionState != LabyrinthBattleTeamRecognitionState.WAITING_FOR_STABILITY &&
            openingCharacterMatches.any { it.trusted && !it.selected && it.characterId in selectedOpeningCharacterIds }
        ) {
            characterAcquisitionActive = false
            inviteExecuted = false
            invitedOpening = emptyList()
            openingSearch.reset()
        }
        if (openingRosterStarted && !openingRosterCompleted && !characterAcquisitionActive &&
            state == LabyrinthEntryPageState.NODE_SELECTION && stableFrameCount >= maxOf(2, config.stableFrames)) {
            return LabyrinthEntryActionDecision.Stop("开局选人未完成；" +
                openingIdentityStatus(openingRosterPolicy.takeUnless { config.manualCharacterSelection }))
        }
        if (characterAcquisitionActive) {
            return planCharacterAcquisition(state, nowMillis, frameWidth, frameHeight)
        }
        // Require stability before disarming pre-announcement clicks so a single-frame HOME or
        // announcement flash before a daily/login overlay cannot strand the flow in permanent Wait.
        if (state in POST_PRE_ANNOUNCEMENT_STATES && stableFrameCount >= config.stableFrames) {
            clearPreAnnouncementTracking()
        }
        // Permanently disarm OCR pre-home redundancy once Adventure or any Labyrinth page is stable.
        if (state in LABYRINTH_DISARM_REDUNDANCY_STATES && stableFrameCount >= config.stableFrames) {
            disarmPreHomeRedundancy()
        }
        if (state != LabyrinthEntryPageState.UNKNOWN) {
            postAnnouncementUnknownSince = Long.MIN_VALUE
        }
        if (preHomeRedundancyArmed && entryRedundancy != null && state != LabyrinthEntryPageState.UNKNOWN) {
            planOverlayRedundancyOnKnownPage(state, entryRedundancy, nowMillis, frameWidth, frameHeight)?.let {
                return it
            }
        }
        val decision = when (state) {
            LabyrinthEntryPageState.TITLE_WAITING_TAP -> planPageAction(
                nowMillis,
                frameWidth,
                frameHeight,
                LabyrinthEntryActionKind.TITLE_CONTINUE,
                "点击标题页继续",
                TITLE_CONTINUE,
                actionIntervalMillis = config.titleTapIntervalMillis,
                anchorMatches = anchorMatches,
                anchorIds = listOf(EntryAnchorId.TITLE_TAP_PROMPT),
            ).also { decision ->
                if (decision is LabyrinthEntryActionDecision.Execute) {
                    preAnnouncementArmed = true
                    preAnnouncementStartedAt = Long.MIN_VALUE
                    preAnnouncementLoadingSince = Long.MIN_VALUE
                }
            }

            LabyrinthEntryPageState.GAME_LOADING_PROGRESS,
            LabyrinthEntryPageState.PRE_HOME_DATA_LOADING,
            -> planPreAnnouncementLoading(state, previousState, nowMillis)

            LabyrinthEntryPageState.UNKNOWN -> {
                preAnnouncementLoadingSince = Long.MIN_VALUE
                planUnknownPreHome(entryRedundancy, nowMillis, frameWidth, frameHeight)
            }

            LabyrinthEntryPageState.HOME_ANNOUNCEMENT -> {
                planPageAction(
                    nowMillis,
                    frameWidth,
                    frameHeight,
                    LabyrinthEntryActionKind.CLOSE_ANNOUNCEMENT,
                    "关闭主页公告",
                    ANNOUNCEMENT_CLOSE,
                    maxAttempts = config.maxAnnouncementCloseAttempts,
                    anchorMatches = anchorMatches,
                    anchorIds = listOf(EntryAnchorId.ANNOUNCEMENT_CLOSE),
                )
            }

            LabyrinthEntryPageState.HOME -> planPageAction(
                nowMillis,
                frameWidth,
                frameHeight,
                LabyrinthEntryActionKind.OPEN_ADVENTURE,
                "打开冒险",
                HOME_ADVENTURE,
                anchorMatches = anchorMatches,
                anchorIds = listOf(EntryAnchorId.HOME_ADVENTURE),
            )

            LabyrinthEntryPageState.ADVENTURE -> planPageAction(
                nowMillis,
                frameWidth,
                frameHeight,
                LabyrinthEntryActionKind.OPEN_DAWN_REALM,
                "打开黎明界迷宫",
                ADVENTURE_DAWN_REALM,
                anchorMatches = anchorMatches,
                anchorIds = listOf(EntryAnchorId.LABYRINTH_ENTRY),
            )

            LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE -> if (!allowFreshDawnStart) {
                if (stableFrameCount < config.stableFrames) {
                    LabyrinthEntryActionDecision.Wait("等待黎明界主页稳定")
                } else {
                    LabyrinthEntryActionDecision.Complete(
                        state,
                        "重新登录后黎明界处于出发页（当前无进行中的挑战），交由会话层安全收口",
                    )
                }
            } else {
                planPageAction(
                    nowMillis,
                    frameWidth,
                    frameHeight,
                    LabyrinthEntryActionKind.START_DAWN_REALM,
                    "点击出发",
                    DAWN_REALM_START,
                    config.dawnRealmActionIntervalMillis,
                    anchorMatches = anchorMatches,
                    anchorIds = listOf(EntryAnchorId.DAWN_START, EntryAnchorId.DAWN_START_STANDARD),
                )
            }

            LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE -> planPageAction(
                nowMillis,
                frameWidth,
                frameHeight,
                LabyrinthEntryActionKind.RESUME_DAWN_REALM,
                "继续当前黎明界挑战",
                DAWN_REALM_START,
                config.dawnRealmActionIntervalMillis,
                anchorMatches = anchorMatches,
                anchorIds = listOf(EntryAnchorId.DAWN_START, EntryAnchorId.DAWN_START_STANDARD),
            )

            LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION -> planInitialCharacterSelection(
                anchorScores = anchorScores,
                nowMillis = nowMillis,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                openingCharacterMatches = openingCharacterMatches,
                openingCharacterSelection = openingCharacterSelection,
            )

            LabyrinthEntryPageState.CHARACTER_JOINED -> {
                if (!config.manualCharacterSelection || !openingRosterCompleted) {
                    LabyrinthEntryActionDecision.Stop("初始邀请身份未核实；" +
                        openingIdentityStatus(openingRosterPolicy.takeUnless { config.manualCharacterSelection }))
                } else {
                    // 用户可能在识别到“已选满”前手动按下邀请；从加入结果页安全接管。
                    openingRosterStarted = true
                    characterAcquisitionStartedAt = nowMillis
                    characterAcquisitionClicks = 0
                    characterAcquisitionActive = true
                    joinedPageDetected = false
                    joinedCloseRequested = false
                    planCharacterAcquisition(state, nowMillis, frameWidth, frameHeight)
                }
            }

            LabyrinthEntryPageState.LINK_CHOICE -> LabyrinthEntryActionDecision.Complete(
                state,
                "已识别连结印记三选一，交由路线执行阶段处理",
            )

            LabyrinthEntryPageState.RELIC_CHOICE -> LabyrinthEntryActionDecision.Complete(
                state,
                "已识别迷宫遗物三选一，交由人工选择",
            )

            LabyrinthEntryPageState.EVENT_CHOICE,
            LabyrinthEntryPageState.EVENT_ANIMATION,
            -> LabyrinthEntryActionDecision.Complete(
                state,
                "已识别事件页面，交由路线执行阶段处理",
            )

            LabyrinthEntryPageState.ITEM_REWARD -> planItemRewardClose(
                nowMillis = nowMillis,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                anchorMatches = anchorMatches,
            )

            LabyrinthEntryPageState.SHOP,
            LabyrinthEntryPageState.SHOP_PURCHASE_CONFIRMATION,
            LabyrinthEntryPageState.SHOP_PURCHASE_COMPLETE,
            LabyrinthEntryPageState.SHOP_EXIT_CONFIRMATION,
            -> LabyrinthEntryActionDecision.Complete(
                state,
                "已识别黎明界商店界面，保持只读并等待人工购买或退出",
            )

            LabyrinthEntryPageState.NODE_MAP_VIEW ->
                LabyrinthEntryActionDecision.Wait("当前为查看地图浏览态，等待返回可操作页面")

            LabyrinthEntryPageState.NODE_SELECTION ->
                if (resumedExistingRun || openingRosterCompleted) {
                    LabyrinthEntryActionDecision.Complete(
                        state,
                        if (config.manualCharacterSelection) {
                            "已完成人工选人开局并进入节点选择"
                        } else {
                            "已完成随机三角色开局并进入节点选择"
                        },
                    )
                } else {
                    LabyrinthEntryActionDecision.Wait(
                        "等待初始选人流程完成；稳定节点页 ${stableFrameCount}/${config.midRunNodeSelectionStableFrames} 帧后可中途接管",
                    )
                }

            LabyrinthEntryPageState.BATTLE_CHALLENGE -> LabyrinthEntryActionDecision.Complete(
                state,
                "已识别普通战斗挑战页，等待战斗流程接入",
            )

            LabyrinthEntryPageState.BATTLE_TEAM_SELECTION -> LabyrinthEntryActionDecision.Complete(
                state,
                "已识别战斗前队伍编组页，等待战斗选人流程接入",
            )

            LabyrinthEntryPageState.BATTLE_IN_PROGRESS -> LabyrinthEntryActionDecision.Complete(
                state,
                "已识别战斗中画面，交由路线执行阶段等待战斗结束",
            )

            LabyrinthEntryPageState.BATTLE_FAILED ->
                if (preLabyrinthObserved && !resumedExistingRun) {
                    LabyrinthEntryActionDecision.Wait("入口导航阶段忽略异常的战斗失败页识别")
                } else if (stableFrameCount < config.stableFrames) {
                    LabyrinthEntryActionDecision.Wait("等待战斗失败页面稳定")
                } else {
                    LabyrinthEntryActionDecision.Complete(
                        state,
                        "已识别战斗失败页，交由路线执行阶段处理有限重试",
                    )
                }

            LabyrinthEntryPageState.BATTLE_RESULT -> LabyrinthEntryActionDecision.Complete(
                state,
                "已识别战斗结算页，交由路线执行阶段处理",
            )

            LabyrinthEntryPageState.RUN_CLEAR_RESULT -> LabyrinthEntryActionDecision.Complete(
                state,
                "已识别通关结算页",
            )

            LabyrinthEntryPageState.RUN_CLEAR_CONGRATULATIONS,
            LabyrinthEntryPageState.RUN_CLEAR_CHARACTER_SUMMARY,
            LabyrinthEntryPageState.RUN_CLEAR_REWARD_ANIMATION,
            LabyrinthEntryPageState.RUN_CLEAR_CHEST_ANIMATION,
            LabyrinthEntryPageState.RUN_CLEAR_CHEST_RESULT,
            -> LabyrinthEntryActionDecision.Complete(
                state,
                "已识别最终结算页面，交由路线执行阶段继续处理",
            )
        }
        if (decision is LabyrinthEntryActionDecision.Complete && openingRosterStarted && !openingRosterCompleted) {
            return LabyrinthEntryActionDecision.Stop("离开选人页前未确认初始名单；" +
                openingIdentityStatus(openingRosterPolicy.takeUnless { config.manualCharacterSelection }))
        }
        return decision
    }

    private fun planInitialCharacterSelection(
        anchorScores: LabyrinthAnchorScores?,
        nowMillis: Long,
        frameWidth: Int,
        frameHeight: Int,
        openingCharacterMatches: List<LabyrinthBattleCharacterMatch>,
        openingCharacterSelection: LabyrinthBattleTeamObservation?,
    ): LabyrinthEntryActionDecision {
        if (stableFrameCount < config.stableFrames) {
            return LabyrinthEntryActionDecision.Wait("等待角色选择页面稳定")
        }
        val configuredPolicy = openingRosterPolicy
        if (!config.manualCharacterSelection && configuredPolicy == null && config.requireConfiguredOpeningRoster) {
            return LabyrinthEntryActionDecision.Wait("当前开局没有可用的公会初始三人配置，禁止随机选人")
        }
        val ready = selectionReady(anchorScores)
        val policy = configuredPolicy.takeUnless { config.manualCharacterSelection }
        val recognizedOpening = openingCharacterMatches.filter {
            it.trusted && !it.characterId.isNullOrBlank()
        }
        if (openingCharacterSelection?.recognitionState != LabyrinthBattleTeamRecognitionState.WAITING_FOR_STABILITY) {
            for (card in recognizedOpening) {
                val id = requireNotNull(card.characterId)
                if (!card.selected) selectedOpening.remove(id)
                else if (!card.displayName.isNullOrBlank()) selectedOpening[id] = card
            }
        }
        val confirmed = selectedOpening.size == REQUIRED_INITIAL_CHARACTERS &&
            policy?.isSatisfied(selectedOpeningCharacterIds) != false
        val missing = openingIdentityStatus(policy)
        if (ready && !confirmed) {
            if (openingVerifySince == null) {
                openingVerifySince = nowMillis
                openingSearch.reset()
                openingRosterScrollAttempts = 0
            }
            if (nowMillis - requireNotNull(openingVerifySince) >= 45_000L) {
                return LabyrinthEntryActionDecision.Stop("3/3选中身份复核超时；$missing")
            }
        } else openingVerifySince = null
        if (policy != null) {
            pendingOpeningCharacterId?.let { pendingId ->
                if (pendingId in selectedOpeningCharacterIds || ready) {
                    pendingOpeningCharacterId = null
                    pendingOpeningCharacterName = null
                    pendingOpeningCharacterClickedAt = Long.MIN_VALUE
                    pendingOpeningStableFramesSeen = 0
                } else {
                    // Feedback can only be observed on a STABLE roster frame: while the recognizer
                    // reports WAITING_FOR_STABILITY it returns no cards at all, so "not selected"
                    // there is absence of evidence, not evidence of absence. The tap itself
                    // perturbs the viewport signature (dimmed card, new badge), which on a slow
                    // host can hold the recognizer in WAITING for longer than the wall-clock
                    // timeout. Count stable frames actually inspected, and only give up after a
                    // few of them agree that the card is still unselected.
                    // A caller that supplies no viewport observation has no stability signal;
                    // its card list is the only evidence, so every such frame counts as inspected.
                    if (openingCharacterSelection == null ||
                        openingCharacterSelection.recognitionState == LabyrinthBattleTeamRecognitionState.STABLE
                    ) {
                        pendingOpeningStableFramesSeen++
                    }
                    val elapsed = nowMillis - pendingOpeningCharacterClickedAt
                    val timedOut = elapsed >= config.openingSelectionFeedbackTimeoutMillis
                    val stableAgreement = pendingOpeningStableFramesSeen >= config.openingSelectionFeedbackStableFrames
                    val hardTimedOut = elapsed >= config.openingSelectionFeedbackHardTimeoutMillis
                    if (!(timedOut && stableAgreement) && !hardTimedOut) {
                        return LabyrinthEntryActionDecision.Wait(
                            "已点击初始角色${pendingOpeningCharacterName ?: pendingId}，等待选中状态确认" +
                                "（稳定帧${pendingOpeningStableFramesSeen}/${config.openingSelectionFeedbackStableFrames}）",
                        )
                    }
                    return LabyrinthEntryActionDecision.Stop(
                        "点击初始角色${pendingOpeningCharacterName ?: pendingId}后未观察到选中反馈；" +
                            "已停止自动点击，避免重复点击错误位置",
                    )
                }
            }
        }
        if (ready && confirmed && openingCharacterSelection?.recognitionState == LabyrinthBattleTeamRecognitionState.WAITING_FOR_STABILITY) {
            return LabyrinthEntryActionDecision.Wait("等待选人视口稳定后确认邀请")
        }
        if (ready && confirmed) {
            val action = mapTap(INITIAL_INVITE, frameWidth, frameHeight)
                ?: return LabyrinthEntryActionDecision.Stop("邀请按钮坐标无法映射")
            if (!intervalElapsed(nowMillis, config.characterSelectionClickIntervalMillis)) {
                return LabyrinthEntryActionDecision.Wait("等待邀请动作间隔")
            }
            lastActionAt = nowMillis
            invitedOpening = selectedOpening.values.toList()
            characterAcquisitionStartedAt = nowMillis
            characterAcquisitionClicks = 0
            characterAcquisitionActive = true
            joinedPageDetected = false
            joinedCloseRequested = false
            return LabyrinthEntryActionDecision.Execute(
                LabyrinthEntryActionKind.INVITE_INITIAL_CHARACTERS,
                if (config.manualCharacterSelection) {
                    "确认邀请人工选择的三个初始角色"
                } else {
                    "邀请三个初始角色"
                },
                action,
            )
        }
        if (config.manualCharacterSelection && !ready) {
            return LabyrinthEntryActionDecision.Wait("等待人工选择三名初始角色；选满后程序自动确认")
        }
        if (policy != null || ready) {
            if (confirmed) {
                openingRosterBottomMissFrames = 0
                return LabyrinthEntryActionDecision.Wait("已选择配置中的三个初始角色，等待 3/3 与邀请按钮就绪")
            }
            if (openingCharacterSelection?.recognitionState == LabyrinthBattleTeamRecognitionState.WAITING_FOR_STABILITY) {
                return LabyrinthEntryActionDecision.Wait("初始角色列表正在滚动，等待视口稳定")
            }
            val availableIds = recognizedOpening.mapNotNull(LabyrinthBattleCharacterMatch::characterId).toSet()
            val target = if (ready) null else policy?.nextVisibleCandidate(availableIds, selectedOpeningCharacterIds)
            if (target != null) {
                openingRosterBottomMissFrames = 0
                if (!intervalElapsed(nowMillis, config.characterSelectionClickIntervalMillis)) {
                    return LabyrinthEntryActionDecision.Wait("等待角色选择点击间隔")
                }
                val match = recognizedOpening.firstOrNull { it.characterId == target.characterId }
                    ?: return LabyrinthEntryActionDecision.Wait("目标角色${target.displayName}暂未稳定识别")
                lastActionAt = nowMillis
                pendingOpeningCharacterId = target.characterId
                pendingOpeningCharacterName = target.displayName
                pendingOpeningCharacterClickedAt = nowMillis
                pendingOpeningStableFramesSeen = 0
                return LabyrinthEntryActionDecision.Execute(
                    LabyrinthEntryActionKind.SELECT_INITIAL_CHARACTER,
                    "选择初始角色${(selectedOpeningCharacterIds.size + 1).coerceAtMost(REQUIRED_INITIAL_CHARACTERS)}/" +
                        "$REQUIRED_INITIAL_CHARACTERS：${target.displayName}",
                    AutomationAction.Tap(
                        ScreenPoint(
                            // Use the portrait body, away from the role/attribute badges along the
                            // lower edge. The old 16%/86% point landed on the purple role icon and
                            // produced no selection feedback on the current opening-roster UI.
                            x = match.screenRect.left + match.screenRect.width * 0.50f,
                            y = match.screenRect.top + match.screenRect.height * 0.45f,
                        ),
                    ),
                )
            }

            val viewport = openingCharacterSelection
                ?: return LabyrinthEntryActionDecision.Wait("初始角色视口尚未生成，等待滚动条与卡片布局识别")
            if (openingCharacterMatches.isEmpty() && viewport.visibleCharacters.isEmpty()) {
                val since = openingBlankSince ?: nowMillis.also { openingBlankSince = it }
                if (nowMillis - since < config.openingRosterScrollIntervalMillis.coerceAtLeast(600L)) {
                    return LabyrinthEntryActionDecision.Wait("初始角色列表回弹中，等待角色卡片")
                }
            } else openingBlankSince = null
            val searchViewport = viewport.copy(
                currentFilter = LabyrinthBattleElementFilter.ALL,
                visibleCharacters = openingCharacterMatches.ifEmpty { viewport.visibleCharacters },
            )
            val search = openingSearch.observe(null, searchViewport, emptyList(), nowMillis)
            if (search == LabyrinthBattleRosterSearchDecision.WAIT_FOR_SETTLE) {
                return LabyrinthEntryActionDecision.Wait("等待初始角色视口位移或回弹；$missing")
            }
            if (openingRosterBottomMissFrames > 0 || search == LabyrinthBattleRosterSearchDecision.EXHAUSTED) {
                openingRosterBottomMissFrames++
                return if (openingRosterBottomMissFrames >= config.openingRosterBottomStableFrames) {
                    LabyrinthEntryActionDecision.Stop("初始角色全列表复核结束；$missing")
                } else {
                    LabyrinthEntryActionDecision.Wait(
                        "已到初始角色列表底部，复核剩余目标 " +
                            "$openingRosterBottomMissFrames/${config.openingRosterBottomStableFrames}",
                    )
                }
            }

            openingRosterBottomMissFrames = 0
            if (openingRosterScrollAttempts >= config.maxOpeningRosterScrolls) {
                return LabyrinthEntryActionDecision.Stop("初始角色列表滚动达到上限；$missing")
            }
            if (!intervalElapsed(nowMillis, config.openingRosterScrollIntervalMillis)) {
                return LabyrinthEntryActionDecision.Wait("当前视口没有剩余目标，等待初始角色列表滚动间隔")
            }
            val toTop = search == LabyrinthBattleRosterSearchDecision.TO_TOP
            val direction = if (toTop) LabyrinthBattleRosterScrollDirection.TO_TOP else LabyrinthBattleRosterScrollDirection.NEXT_PAGE
            val scroll = openingRosterScroll(frameWidth, frameHeight, toTop)
                ?: return LabyrinthEntryActionDecision.Stop("初始角色列表滚动坐标无法映射")
            proposedOpeningScroll = direction to viewport.scrollbar.position
            lastActionAt = nowMillis
            return LabyrinthEntryActionDecision.Execute(
                LabyrinthEntryActionKind.SCROLL_INITIAL_CHARACTERS,
                "复核初始角色（${if (toTop) "返回顶部" else "向下翻页"}）${openingRosterScrollAttempts + 1}/${config.maxOpeningRosterScrolls}",
                scroll,
            )
        }
        if (selectedCharacterClicks >= REQUIRED_INITIAL_CHARACTERS) {
            return LabyrinthEntryActionDecision.Wait("已点击三个角色，等待 3/3 与邀请按钮就绪")
        }
        if (!intervalElapsed(nowMillis, config.characterSelectionClickIntervalMillis)) {
            return LabyrinthEntryActionDecision.Wait("等待角色选择点击间隔")
        }
        val targetIndex = selectedCharacterClicks
        val action = mapTap(characterSelectionTargets[targetIndex], frameWidth, frameHeight)
            ?: return LabyrinthEntryActionDecision.Stop("角色卡片坐标无法映射")
        selectedCharacterClicks++
        lastActionAt = nowMillis
        return LabyrinthEntryActionDecision.Execute(
            LabyrinthEntryActionKind.SELECT_INITIAL_CHARACTER,
            "随机选择初始角色 " + (targetIndex + 1) + "/$REQUIRED_INITIAL_CHARACTERS",
            action,
        )
    }

    private fun selectionReady(anchorScores: LabyrinthAnchorScores?): Boolean {
        if (anchorScores == null) return false
        val complete = maxOf(
            anchorScores[EntryAnchorId.SELECTION_COUNT_COMPLETE],
            anchorScores[EntryAnchorId.SELECTION_COUNT_COMPLETE_STANDARD],
        )
        val none = maxOf(
            anchorScores[EntryAnchorId.SELECTION_COUNT_NONE],
            anchorScores[EntryAnchorId.SELECTION_COUNT_NONE_STANDARD],
        )
        val enabled = maxOf(
            anchorScores[EntryAnchorId.INVITE_ENABLED],
            anchorScores[EntryAnchorId.INVITE_ENABLED_STANDARD],
        )
        val disabled = maxOf(
            anchorScores[EntryAnchorId.INVITE_DISABLED],
            anchorScores[EntryAnchorId.INVITE_DISABLED_STANDARD],
        )
        return complete >= config.selectionReadyMinScore &&
            enabled >= config.selectionReadyMinScore &&
            complete > none &&
            enabled > disabled
    }

    private fun planCharacterAcquisition(
        state: LabyrinthEntryPageState,
        nowMillis: Long,
        frameWidth: Int,
        frameHeight: Int,
    ): LabyrinthEntryActionDecision {
        if (nowMillis - characterAcquisitionStartedAt > config.characterAcquisitionTimeoutMillis) {
            return LabyrinthEntryActionDecision.Stop("角色获得流程超时")
        }
        if (state == LabyrinthEntryPageState.NODE_SELECTION && openingRosterCompleted &&
            (joinedCloseRequested || stableFrameCount >= maxOf(2, config.stableFrames))) {
            return LabyrinthEntryActionDecision.Complete(
                state,
                if (config.manualCharacterSelection) {
                    "已完成人工选人开局并进入节点选择"
                } else {
                    "已完成随机三角色开局并进入节点选择"
                },
            )
        }
        if (state == LabyrinthEntryPageState.NODE_SELECTION) {
            return LabyrinthEntryActionDecision.Wait("角色获得过程中忽略瞬时节点页面")
        }
        if (state == LabyrinthEntryPageState.CHARACTER_JOINED) {
            joinedPageDetected = true
            return planPageAction(
                nowMillis,
                frameWidth,
                frameHeight,
                LabyrinthEntryActionKind.CLOSE_CHARACTER_JOINED,
                "关闭角色加入结果",
                CHARACTER_JOINED_CLOSE,
            ).also { decision ->
                if (decision is LabyrinthEntryActionDecision.Execute) joinedCloseRequested = true
            }
        }
        if (state == LabyrinthEntryPageState.ITEM_REWARD) {
            return planItemRewardClose(
                nowMillis = nowMillis,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
            )
        }
        if (joinedPageDetected) {
            return LabyrinthEntryActionDecision.Wait("等待关闭后的节点选择页面")
        }
        if (state == LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION) {
            return LabyrinthEntryActionDecision.Wait("等待进入角色获得动画")
        }
        if (state != LabyrinthEntryPageState.UNKNOWN) {
            return LabyrinthEntryActionDecision.Wait("角色获得动画期间忽略非目标页面")
        }
        if (characterAcquisitionClicks >= config.maxCharacterAcquisitionClicks) {
            return LabyrinthEntryActionDecision.Stop("角色获得动画点击达到次数上限")
        }
        if (!intervalElapsed(nowMillis, config.characterAcquisitionClickIntervalMillis)) {
            return LabyrinthEntryActionDecision.Wait("等待角色获得动画点击间隔")
        }
        val action = mapTap(CHARACTER_ACQUISITION_CONTINUE, frameWidth, frameHeight)
            ?: return LabyrinthEntryActionDecision.Stop("角色获得动画点击坐标无法映射")
        characterAcquisitionClicks++
        lastActionAt = nowMillis
        return LabyrinthEntryActionDecision.Execute(
            LabyrinthEntryActionKind.ADVANCE_CHARACTER_ACQUISITION,
            "推进角色获得动画 " + characterAcquisitionClicks + "/" + config.maxCharacterAcquisitionClicks,
            action,
        )
    }

    private fun planItemRewardClose(
        nowMillis: Long,
        frameWidth: Int,
        frameHeight: Int,
        anchorMatches: Map<String, EntryAnchorMatch> = emptyMap(),
    ): LabyrinthEntryActionDecision = planPageAction(
        nowMillis = nowMillis,
        frameWidth = frameWidth,
        frameHeight = frameHeight,
        kind = LabyrinthEntryActionKind.CLOSE_ITEM_REWARD,
        label = "关闭获得道具界面",
        referencePoint = ITEM_REWARD_CLOSE,
        anchorMatches = anchorMatches,
        anchorIds = listOf(EntryAnchorId.ITEM_REWARD_CLOSE),
    )

    private var lastNonUnknownState: LabyrinthEntryPageState? = null
    private var stableStateSinceMillis: Long = Long.MIN_VALUE

    private fun observe(state: LabyrinthEntryPageState, nowMillis: Long) {
        if (lastState == state) {
            stableFrameCount++
        } else {
            lastState = state
            stableFrameCount = 1
            stableStateSinceMillis = nowMillis
            // Transient single UNKNOWN frames must not clear per-state attempt budgets.
            if (state != LabyrinthEntryPageState.UNKNOWN) {
                if (lastNonUnknownState != state) {
                    attemptsForState = 0
                }
                lastNonUnknownState = state
            }
        }
    }

    private fun planPageAction(
        nowMillis: Long,
        frameWidth: Int,
        frameHeight: Int,
        kind: LabyrinthEntryActionKind,
        label: String,
        referencePoint: ScreenPoint,
        actionIntervalMillis: Long = config.pageActionIntervalMillis,
        maxAttempts: Int = config.maxPageActionAttempts,
        anchorMatches: Map<String, EntryAnchorMatch> = emptyMap(),
        anchorIds: List<String> = emptyList(),
    ): LabyrinthEntryActionDecision {
        if (stableFrameCount < config.stableFrames) {
            return LabyrinthEntryActionDecision.Wait("等待页面稳定")
        }
        if (!intervalElapsed(nowMillis, actionIntervalMillis)) {
            return LabyrinthEntryActionDecision.Wait("等待动作间隔")
        }
        if (attemptsForState >= maxAttempts) {
            return LabyrinthEntryActionDecision.Stop("${lastState?.name} 动作连续失败")
        }
        val action = mapAnchorTap(anchorMatches, anchorIds)
            ?: mapTap(referencePoint, frameWidth, frameHeight)
            ?: return LabyrinthEntryActionDecision.Stop("动作坐标无法映射到当前画面")
        attemptsForState++
        lastActionAt = nowMillis
        entryActionGeneration++
        return LabyrinthEntryActionDecision.Execute(kind, label, action)
    }

    private fun mapAnchorTap(
        anchorMatches: Map<String, EntryAnchorMatch>,
        anchorIds: List<String>,
    ): AutomationAction.Tap? = anchorIds
        .asSequence()
        .mapNotNull(anchorMatches::get)
        .filter { it.score >= ACTION_ANCHOR_MIN_SCORE }
        .maxByOrNull(EntryAnchorMatch::score)
        ?.rect
        ?.let { rect ->
            AutomationAction.Tap(
                ScreenPoint(
                    x = rect.left + rect.width / 2f,
                    y = rect.top + rect.height / 2f,
                ),
            )
        }

    private fun clearPreAnnouncementTracking() {
        preAnnouncementArmed = false
        preAnnouncementStartedAt = Long.MIN_VALUE
        preAnnouncementLoadingSince = Long.MIN_VALUE
        preAnnouncementClicks = 0
        fallbackTapCount = 0
    }

    private fun disarmPreHomeRedundancy() {
        preHomeRedundancyArmed = false
        finishActiveDownloadWaitIfNeeded()
        lastDangerousBlockLabel = null
        postAnnouncementUnknownSince = Long.MIN_VALUE
    }

    private fun handleActiveDownloadWait(
        observation: LabyrinthEntryRedundancyObservation,
        nowMillis: Long,
    ): LabyrinthEntryActionDecision {
        lastDangerousBlockLabel = null
        if (!downloadWaitActive) {
            downloadWaitActive = true
            downloadLastTickAt = nowMillis
            downloadLastProgressAt = nowMillis
            lastDownloadProgressText = observation.progressText
        } else {
            val delta = (nowMillis - downloadLastTickAt).coerceAtLeast(0L)
            accumulatedDownloadWaitMillis += delta
            downloadLastTickAt = nowMillis
            if (observation.progressText != null && observation.progressText != lastDownloadProgressText) {
                lastDownloadProgressText = observation.progressText
                downloadLastProgressAt = nowMillis
            }
        }
        if (accumulatedDownloadWaitMillis > config.maxDownloadTotalMillis) {
            return LabyrinthEntryActionDecision.Stop(
                "游戏数据下载总耗时超过上限（${config.maxDownloadTotalMillis / 1000}秒）",
            )
        }
        if (nowMillis - downloadLastProgressAt > config.downloadStallTimeoutMillis) {
            val progressSuffix = lastDownloadProgressText?.let { "（最近进度：$it）" }.orEmpty()
            return LabyrinthEntryActionDecision.Stop("游戏数据下载进度停滞超时$progressSuffix")
        }
        return LabyrinthEntryActionDecision.Wait(observation.label)
    }

    private fun finishActiveDownloadWaitIfNeeded() {
        if (!downloadWaitActive) return
        downloadWaitActive = false
        downloadLastTickAt = Long.MIN_VALUE
        downloadLastProgressAt = Long.MIN_VALUE
        lastDownloadProgressText = null
        preAnnouncementLoadingSince = Long.MIN_VALUE
        preAnnouncementStartedAt = Long.MIN_VALUE
    }

    private fun planOverlayRedundancyOnKnownPage(
        state: LabyrinthEntryPageState,
        observation: LabyrinthEntryRedundancyObservation,
        nowMillis: Long,
        frameWidth: Int,
        frameHeight: Int,
    ): LabyrinthEntryActionDecision? {
        val kind = observation.kind
        val canIntercept = when (state) {
            LabyrinthEntryPageState.TITLE_WAITING_TAP ->
                kind in ALWAYS_INTERCEPT_OVERLAY_KINDS ||
                    (attemptsForState >= 1 && kind in ATTEMPT_GATED_OVERLAY_KINDS)
            LabyrinthEntryPageState.GAME_LOADING_PROGRESS,
            LabyrinthEntryPageState.PRE_HOME_DATA_LOADING,
            -> kind in ALWAYS_INTERCEPT_OVERLAY_KINDS
            LabyrinthEntryPageState.HOME_ANNOUNCEMENT,
            LabyrinthEntryPageState.HOME,
            -> attemptsForState >= 1 &&
                (kind in ALWAYS_INTERCEPT_OVERLAY_KINDS || kind in ATTEMPT_GATED_OVERLAY_KINDS)
            else -> false
        }
        if (!canIntercept) return null
        return planEntryRedundancyAction(
            observation = observation,
            nowMillis = nowMillis,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            resetPageAttemptsOnExecute = true,
        )
    }

    private fun planUnknownPreHome(
        observation: LabyrinthEntryRedundancyObservation?,
        nowMillis: Long,
        frameWidth: Int,
        frameHeight: Int,
    ): LabyrinthEntryActionDecision {
        if (observation?.kind == LabyrinthEntryRedundancyKind.BIRTHDAY_STORY_UNLOCKED) {
            if (!preHomeRedundancyArmed || !preLabyrinthObserved || observation.capturedAtMillis <= lastActionAt) {
                return LabyrinthEntryActionDecision.Wait("等待入口阶段的新生日提示证据")
            }
            return planEntryRedundancyAction(observation, nowMillis, frameWidth, frameHeight, false)
                ?: LabyrinthEntryActionDecision.Wait("生日提示未关闭，暂停点击")
        }
        if (!preHomeRedundancyArmed || observation == null) {
            return planPreAnnouncementClick(nowMillis, frameWidth, frameHeight)
        }
        if (observation.kind == LabyrinthEntryRedundancyKind.NO_ACTIONABLE_BUTTON) {
            lastDangerousBlockLabel = null
            if (preAnnouncementArmed) {
                return planPreAnnouncementClick(nowMillis, frameWidth, frameHeight)
            }
            if (!preLabyrinthObserved) {
                return LabyrinthEntryActionDecision.Wait("未知页面禁止启动点击")
            }
            if (postAnnouncementUnknownSince == Long.MIN_VALUE) {
                postAnnouncementUnknownSince = nowMillis
            }
            if (nowMillis - postAnnouncementUnknownSince < config.postAnnouncementFallbackDelayMillis) {
                return LabyrinthEntryActionDecision.Wait("等待主页前过渡画面恢复")
            }
            return planPreAnnouncementClick(nowMillis, frameWidth, frameHeight, allowWhenUnarmed = true)
        }
        postAnnouncementUnknownSince = Long.MIN_VALUE
        return planEntryRedundancyAction(
            observation = observation,
            nowMillis = nowMillis,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            resetPageAttemptsOnExecute = false,
        ) ?: if (preAnnouncementArmed) {
            planPreAnnouncementClick(nowMillis, frameWidth, frameHeight)
        } else {
            LabyrinthEntryActionDecision.Wait("已跳过无响应冗余按钮，等待画面变化")
        }
    }

    private fun planEntryRedundancyAction(
        observation: LabyrinthEntryRedundancyObservation,
        nowMillis: Long,
        frameWidth: Int,
        frameHeight: Int,
        resetPageAttemptsOnExecute: Boolean,
    ): LabyrinthEntryActionDecision? {
        lastDangerousBlockLabel = null
        if (observation.requiresPreLabyrinthContext && !preLabyrinthObserved) {
            return LabyrinthEntryActionDecision.Wait("尚未确认处于登录启动流程，暂不执行冗余点击")
        }
        if (observation.evidenceId != 0L && observation.evidenceId <= lastConsumedRedundancyEvidenceId) {
            return LabyrinthEntryActionDecision.Wait("等待点击后的新画面识别")
        }
        if (observation.evidenceId == 0L &&
            observation.capturedAtMillis != Long.MIN_VALUE &&
            lastActionAt != Long.MIN_VALUE &&
            observation.capturedAtMillis <= lastActionAt
        ) {
            return LabyrinthEntryActionDecision.Wait("等待点击后的新画面识别")
        }

        val useSecondaryDownloadConfirm =
            observation.kind == LabyrinthEntryRedundancyKind.DOWNLOAD_PROMPT &&
                observation.secondaryTargetRect != null &&
                observation.signature in downloadNoVoiceTappedSignatures
        val rect: EntryPixelRect = (if (useSecondaryDownloadConfirm) {
            observation.secondaryTargetRect
        } else {
            observation.targetRect
        }) ?: return null
        val targetText = (if (useSecondaryDownloadConfirm) {
            observation.secondaryTargetText
        } else {
            observation.targetText
        }).orEmpty()
        val label = if (useSecondaryDownloadConfirm) {
            "数据下载弹窗：已选无语音，点击「$targetText」确认"
        } else {
            observation.label
        }

        val targetKey = "${observation.kind.name}:$targetText:${rect.left / 32}:${rect.top / 32}"
        if (targetKey in suppressedRedundancyTargetKeys) {
            return null
        }
        if (entryRedundancyActions >= config.maxEntryRedundancyActions) {
            return LabyrinthEntryActionDecision.Stop("进入主页前冗余处理达到次数上限（最近：$label）")
        }
        if (stableFrameCount < config.stableFrames) {
            return LabyrinthEntryActionDecision.Wait("等待冗余弹窗画面稳定")
        }
        if (!intervalElapsed(nowMillis, config.entryRedundancyActionIntervalMillis)) {
            return LabyrinthEntryActionDecision.Wait("等待冗余弹窗点击间隔")
        }
        val centerX = rect.left + rect.width / 2f
        val centerY = rect.top + rect.height / 2f
        if (centerX < 0f || centerY < 0f || centerX >= frameWidth || centerY >= frameHeight) {
            return LabyrinthEntryActionDecision.Wait("冗余按钮坐标超出当前画面，等待重新识别")
        }

        if (lastRedundancyTargetKey == targetKey) {
            sameRedundancyTargetAttempts++
        } else {
            lastRedundancyTargetKey = targetKey
            sameRedundancyTargetAttempts = 1
        }
        if (sameRedundancyTargetAttempts >= config.maxSameRedundancyTargetAttempts) {
            suppressedRedundancyTargetKeys += targetKey
        }
        if (observation.kind == LabyrinthEntryRedundancyKind.DOWNLOAD_PROMPT &&
            observation.secondaryTargetRect != null &&
            !useSecondaryDownloadConfirm
        ) {
            downloadNoVoiceTappedSignatures += observation.signature
        }
        entryRedundancyActions++
        entryActionGeneration++
        if (observation.evidenceId != 0L) {
            lastConsumedRedundancyEvidenceId = observation.evidenceId
        }
        lastActionAt = nowMillis
        if (resetPageAttemptsOnExecute) {
            attemptsForState = 0
        }
        val actionKind = when (observation.kind) {
            LabyrinthEntryRedundancyKind.DOWNLOAD_PROMPT,
            LabyrinthEntryRedundancyKind.DOWNLOAD_RETRY_PROMPT,
            -> LabyrinthEntryActionKind.CONFIRM_DATA_DOWNLOAD
            LabyrinthEntryRedundancyKind.STORY_SKIP_CONFIRM,
            LabyrinthEntryRedundancyKind.STORY_SKIP_ACTION,
            -> LabyrinthEntryActionKind.SKIP_PRE_HOME_CUTSCENE
            LabyrinthEntryRedundancyKind.BOTTOM_NAV_ADVENTURE ->
                LabyrinthEntryActionKind.OPEN_ADVENTURE_FROM_REDUNDANCY
            else -> LabyrinthEntryActionKind.DISMISS_PRE_HOME_DIALOG
        }
        return LabyrinthEntryActionDecision.Execute(
            kind = actionKind,
            label = label,
            action = AutomationAction.Tap(ScreenPoint(centerX, centerY)),
        )
    }

    private fun planPreAnnouncementLoading(
        state: LabyrinthEntryPageState,
        previousState: LabyrinthEntryPageState?,
        nowMillis: Long,
    ): LabyrinthEntryActionDecision {
        preAnnouncementArmed = true
        preAnnouncementStartedAt = Long.MIN_VALUE
        if (previousState != state || preAnnouncementLoadingSince == Long.MIN_VALUE) {
            preAnnouncementLoadingSince = nowMillis
        }
        if (nowMillis - preAnnouncementLoadingSince > config.preAnnouncementLoadingTimeoutMillis) {
            return LabyrinthEntryActionDecision.Stop("启动加载页面（${state.name}）等待超时")
        }
        return LabyrinthEntryActionDecision.Wait("正在加载游戏数据（${state.name}）")
    }

    private fun planPreAnnouncementClick(
        nowMillis: Long,
        frameWidth: Int,
        frameHeight: Int,
        allowWhenUnarmed: Boolean = false,
    ): LabyrinthEntryActionDecision {
        if (!preAnnouncementArmed && !allowWhenUnarmed) {
            return LabyrinthEntryActionDecision.Wait("未知页面禁止启动点击")
        }
        if (stableFrameCount < config.stableFrames) {
            return LabyrinthEntryActionDecision.Wait("等待公告前画面稳定")
        }
        if (preAnnouncementStartedAt == Long.MIN_VALUE) {
            preAnnouncementStartedAt = nowMillis
        }
        if (nowMillis - preAnnouncementStartedAt > config.preAnnouncementTimeoutMillis) {
            return LabyrinthEntryActionDecision.Stop("公告前受限点击超时")
        }
        if (preAnnouncementClicks >= config.maxPreAnnouncementClicks) {
            return LabyrinthEntryActionDecision.Stop("公告前点击达到次数上限")
        }
        if (!intervalElapsed(nowMillis, config.preAnnouncementClickIntervalMillis)) {
            return LabyrinthEntryActionDecision.Wait("等待公告前点击间隔")
        }
        val referencePoint = if (fallbackTapCount > 0 && fallbackTapCount % 4 == 3) {
            PRE_HOME_OUTSIDE_DISMISS
        } else {
            PRE_ANNOUNCEMENT_CONTINUE
        }
        val action = mapTap(referencePoint, frameWidth, frameHeight)
            ?: return LabyrinthEntryActionDecision.Stop("公告前点击坐标无法映射")
        preAnnouncementClicks++
        fallbackTapCount++
        entryActionGeneration++
        lastActionAt = nowMillis
        return LabyrinthEntryActionDecision.Execute(
            LabyrinthEntryActionKind.PRE_ANNOUNCEMENT_CONTINUE,
            if (referencePoint == PRE_HOME_OUTSIDE_DISMISS) "尝试点击弹窗外缘推进主页前画面" else "推进公告前画面",
            action,
        )
    }

    private fun intervalElapsed(nowMillis: Long, intervalMillis: Long): Boolean =
        lastActionAt == Long.MIN_VALUE || nowMillis - lastActionAt >= intervalMillis

    private fun mapTap(referencePoint: ScreenPoint, frameWidth: Int, frameHeight: Int): AutomationAction.Tap? {
        if (frameWidth <= 0 || frameHeight <= 0) return null
        val mapping = coordinateMapper.createMapping(
            PixelRect(0f, 0f, frameWidth.toFloat(), frameHeight.toFloat()),
        )
        return mapping.toScreen(referencePoint)?.let(AutomationAction::Tap)
    }

    private fun openingRosterScroll(frameWidth: Int, frameHeight: Int, toTop: Boolean): AutomationAction.Swipe? {
        if (frameWidth <= 0 || frameHeight <= 0) return null
        val mapping = coordinateMapper.createMapping(
            PixelRect(0f, 0f, frameWidth.toFloat(), frameHeight.toFloat()),
        )
        val start = mapping.toScreen(OPENING_SCROLL_START) ?: return null
        val end = mapping.toScreen(OPENING_SCROLL_END) ?: return null
        return AutomationAction.Swipe(
            start = if (toTop) end else start,
            end = if (toTop) start else end,
            durationMillis = OPENING_SCROLL_DURATION_MILLIS,
        )
    }

    private companion object {
        val TITLE_CONTINUE = ScreenPoint(950f, 950f)
        val PRE_ANNOUNCEMENT_CONTINUE = ScreenPoint(950f, 930f)
        /** Left edge outside centered modals, away from Android's system back-swipe margin. */
        val PRE_HOME_OUTSIDE_DISMISS = ScreenPoint(36f, 540f)
        val ANNOUNCEMENT_CLOSE = ScreenPoint(955f, 960f)
        val HOME_ADVENTURE = ScreenPoint(1070f, 1030f)
        val ADVENTURE_DAWN_REALM = ScreenPoint(1735f, 805f)
        val DAWN_REALM_START = ScreenPoint(1175f, 610f)
        val INITIAL_INVITE = ScreenPoint(1630f, 950f)
        val OPENING_SCROLL_START = ScreenPoint(1580f, 760f)
        val OPENING_SCROLL_END = ScreenPoint(1580f, 420f)
        val CHARACTER_ACQUISITION_CONTINUE = ScreenPoint(960f, 780f)
        val CHARACTER_JOINED_CLOSE = ScreenPoint(960f, 870f)
        val ITEM_REWARD_CLOSE = ScreenPoint(960f, 965f)
        const val ACTION_ANCHOR_MIN_SCORE = 0.45
        const val REQUIRED_INITIAL_CHARACTERS = 3
        const val OPENING_SCROLL_DURATION_MILLIS = 360L
        const val LOADING_OCR_INSPECT_DELAY_MILLIS = 2_500L
        val DEFAULT_CHARACTER_CANDIDATES = listOf(
            ScreenPoint(220f, 430f),
            ScreenPoint(430f, 430f),
            ScreenPoint(640f, 430f),
            ScreenPoint(850f, 430f),
            ScreenPoint(1065f, 430f),
            ScreenPoint(1275f, 430f),
        )
        val PRE_LABYRINTH_STATES = setOf(
            LabyrinthEntryPageState.TITLE_WAITING_TAP,
            LabyrinthEntryPageState.GAME_LOADING_PROGRESS,
            LabyrinthEntryPageState.PRE_HOME_DATA_LOADING,
            LabyrinthEntryPageState.HOME_ANNOUNCEMENT,
            LabyrinthEntryPageState.HOME,
            LabyrinthEntryPageState.ADVENTURE,
            LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE,
        )
        val POST_PRE_ANNOUNCEMENT_STATES = setOf(
            LabyrinthEntryPageState.HOME_ANNOUNCEMENT,
            LabyrinthEntryPageState.HOME,
            LabyrinthEntryPageState.ADVENTURE,
            LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE,
            LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE,
            LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
            LabyrinthEntryPageState.NODE_SELECTION,
        )
        val ENTRY_REDUNDANCY_HOST_STATES = setOf(
            LabyrinthEntryPageState.UNKNOWN,
            LabyrinthEntryPageState.TITLE_WAITING_TAP,
            LabyrinthEntryPageState.GAME_LOADING_PROGRESS,
            LabyrinthEntryPageState.PRE_HOME_DATA_LOADING,
            LabyrinthEntryPageState.HOME_ANNOUNCEMENT,
            LabyrinthEntryPageState.HOME,
        )
        val LABYRINTH_DISARM_REDUNDANCY_STATES =
            LabyrinthEntryPageState.entries.toSet() - ENTRY_REDUNDANCY_HOST_STATES
        val PRE_LABYRINTH_REDUNDANCY_KINDS = setOf(
            LabyrinthEntryRedundancyKind.DOWNLOAD_PROMPT,
            LabyrinthEntryRedundancyKind.DOWNLOAD_IN_PROGRESS,
            LabyrinthEntryRedundancyKind.DOWNLOAD_RETRY_PROMPT,
            LabyrinthEntryRedundancyKind.LANDOSOL_CUP,
        )
        val WAIT_ONLY_OVERLAY_KINDS = setOf(
            LabyrinthEntryRedundancyKind.BLOCKED_DANGEROUS,
            LabyrinthEntryRedundancyKind.MANUAL_VERIFICATION,
        )
        val ALWAYS_INTERCEPT_OVERLAY_KINDS = WAIT_ONLY_OVERLAY_KINDS + setOf(
            LabyrinthEntryRedundancyKind.DOWNLOAD_PROMPT,
            LabyrinthEntryRedundancyKind.DOWNLOAD_RETRY_PROMPT,
        )
        val ATTEMPT_GATED_OVERLAY_KINDS = setOf(
            LabyrinthEntryRedundancyKind.STORY_SKIP_CONFIRM,
            LabyrinthEntryRedundancyKind.LANDOSOL_CUP,
            LabyrinthEntryRedundancyKind.SAFE_DIALOG_DISMISS,
        )
    }
}

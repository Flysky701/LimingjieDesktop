package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import com.landosol.toolbox.automation.AutomationAction
import com.landosol.toolbox.automation.ScreenPoint
import com.landosol.toolbox.automation.session.SessionBlockClassifier
import com.landosol.toolbox.automation.session.SessionBlockKind
import com.landosol.toolbox.automation.session.toSessionBlockScores
import com.landosol.toolbox.labyrinth.vision.EntryAnchorId
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.NODE_SEARCH_MODE_DEFERRED
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryFrameResult
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.labyrinth.node.LabyrinthMapScanDirection
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeScanPlan
import com.landosol.toolbox.labyrinth.node.labyrinthReferenceColumnPitch
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes
import com.landosol.toolbox.labyrinth.node.NodeClassification
import com.landosol.toolbox.labyrinth.node.NodeMatchResult
import com.landosol.toolbox.labyrinth.node.NodePositionConflictReason
import com.landosol.toolbox.labyrinth.node.NodePositionMapping
import com.landosol.toolbox.labyrinth.node.NodeTopologyBindingKind

/**
 * The node session advances the persisted cursor to the next area's START as soon as an area-end
 * Boss or Shop (such as Area 4 Shop #40801) is entered. After an app restart the game may still be
 * on that Boss challenge/team page or Shop page, so the immediately preceding selected-route Boss
 * or Shop is still the active encounter until a later node is confirmed.
 */
internal fun labyrinthPersistedCurrentNode(route: LabyrinthRouteJson?): LabyrinthNodeJson? {
    route ?: return null
    val currentBlockId = route.currentBlockId ?: return null
    return route.nodes.firstOrNull { it.blockId == currentBlockId }
}

internal fun labyrinthPersistedBossNode(route: LabyrinthRouteJson?): LabyrinthNodeJson? =
    labyrinthPersistedAreaEndNode(route, LabyrinthNodeTypes.BOSS)

internal fun labyrinthPersistedShopNode(route: LabyrinthRouteJson?): LabyrinthNodeJson? =
    labyrinthPersistedAreaEndNode(route, LabyrinthNodeTypes.SHOP)

private fun labyrinthPersistedAreaEndNode(
    route: LabyrinthRouteJson?,
    blockType: Int,
): LabyrinthNodeJson? {
    route ?: return null
    val current = labyrinthPersistedCurrentNode(route) ?: return null
    val currentIndex = route.nodes.indexOfFirst { it.blockId == current.blockId }
    if (currentIndex < 0) return null
    if (current.blockType == blockType) return current
    if (current.blockType != LabyrinthNodeTypes.START || currentIndex == 0) return null
    val previous = route.nodes[currentIndex - 1]
    return previous.takeIf {
        it.blockType == blockType && it.area + 1 == current.area
    }
}

/**
 * Any positively recognized route page or modal overlay ends an earlier post-entry UNKNOWN stretch,
 * even when that frame takes an early-return branch (such as map navigation or move confirmation)
 * before reaching [LabyrinthEntryRecognitionSession.handlePostEntryPage].
 */
internal fun labyrinthClearsPostEntryUnknownTimer(result: LabyrinthEntryFrameResult): Boolean =
    result.observation.state != LabyrinthEntryPageState.UNKNOWN ||
        result.nodeMoveConfirmation != null ||
        result.relicDetailObservation != null ||
        result.relicRewardObservation != null ||
        result.specialEquipment?.stage != null

/**
 * Pages of the final settlement chain. When the entry planner reports one of them as "complete"
 * but no route executor is configured, the session must wait rather than stop: the game is still
 * inside a run and a stopped session would strand it on the score page.
 */
internal fun labyrinthCompletionWaitsWithoutRoute(state: LabyrinthEntryPageState): Boolean = state in setOf(
    LabyrinthEntryPageState.RUN_CLEAR_RESULT,
    LabyrinthEntryPageState.RUN_CLEAR_CONGRATULATIONS,
    LabyrinthEntryPageState.RUN_CLEAR_CHARACTER_SUMMARY,
    LabyrinthEntryPageState.RUN_CLEAR_REWARD_ANIMATION,
    LabyrinthEntryPageState.RUN_CLEAR_CHEST_ANIMATION,
    LabyrinthEntryPageState.RUN_CLEAR_CHEST_RESULT,
)

/** A non-null message is also the safety gate that forbids post-entry auto clicks on this page. */
internal fun labyrinthManualInputMessage(state: LabyrinthEntryPageState): String? = when (state) {
    LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION -> "等待人工选择角色并确认"
    else -> null
}

/**
 * A number of reward flows show only a tappable character portrait between two recognized
 * pages. The portrait itself is intentionally allowed to be UNKNOWN, but only when the
 * previous page proves that a reward/animation chain is in progress.
 */
internal fun shouldArmCharacterAcquisitionFallback(
    previousPage: LabyrinthEntryPageState?,
    currentPage: LabyrinthEntryPageState,
    activeNodeType: Int? = null,
): Boolean {
    if (currentPage != LabyrinthEntryPageState.UNKNOWN) return false
    return when (previousPage) {
        LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
        LabyrinthEntryPageState.LINK_CHOICE,
        LabyrinthEntryPageState.EVENT_CHOICE,
        LabyrinthEntryPageState.EVENT_ANIMATION,
        -> true

        // Link rewards show an ITEM_REWARD popup containing the three granted characters and
        // then enter the portrait sequence. Normal/EX/Boss rewards are followed by a role
        // selection. A relic or plain event item reward can instead return directly to the map,
        // so those node types must not arm the fallback here.
        LabyrinthEntryPageState.ITEM_REWARD,
        LabyrinthEntryPageState.BATTLE_RESULT,
        -> activeNodeType in setOf(
            LabyrinthNodeTypes.LINK,
            LabyrinthNodeTypes.NORMAL_BATTLE,
            LabyrinthNodeTypes.EX_BATTLE,
            LabyrinthNodeTypes.BOSS,
        )

        else -> false
    }
}

/**
 * Some event nodes open the same full-roster shell used by the initial 3-character selector, but
 * ask for exactly one free recruit. Route context owns this ambiguity: once the node we actually
 * tapped is EVENT, an INITIAL_CHARACTER_SELECTION frame with an opening-style viewport must never
 * be delegated to the opening-roster planner.
 */
internal fun labyrinthEventFreeRoleSelectionOwnsFrame(
    pageState: LabyrinthEntryPageState,
    activeNodeType: Int?,
    roleRewardPage: Boolean,
    hasOpeningViewport: Boolean,
    shopChoiceImprintPending: Boolean = false,
    /**
     * Whether a route has passed the opening start. Once it has, a full-roster picker can only have been
     * opened by this run (an event's free pick or a shop 选择印记); the opening selector is over.
     *
     * The node-type and imprint-pending flags are better evidence when they survive, but they are
     * exactly what gets lost across the page churn a purchase causes, and losing them used to
     * leave the page with no owner at all rather than with a worse owner.
     */
    routeActive: Boolean = false,
): Boolean =
    pageState == LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION &&
        !roleRewardPage &&
        hasOpeningViewport &&
        (
            routeActive ||
                activeNodeType == LabyrinthNodeTypes.EVENT ||
                // A 选择印记 bought in the shop opens the same full-roster picker as an event's
                // free pick. Without this the frame fell through to the opening-roster handler,
                // which hunts for this guild's three fixed opening characters and reported
                // "已到初始角色列表底部，复核剩余目标 1/3" while the shop's picker waited
                // (2026-09-20 bundle 155513, 攻击型职能的选择印记).
                (activeNodeType == LabyrinthNodeTypes.SHOP && shopChoiceImprintPending)
            )

/**
 * Whether a route page that has produced no action should be given up on.
 *
 * Almost every page state has some bounded retry of its own, but those bounds only count *taps*.
 * A page that decides "wait" never dispatches anything, so it increments nothing and no timeout
 * applies: before this, only UNKNOWN had a deadline. Every other wait branch -- shop titles that
 * never resolve, an EX challenge page whose encounter is never recognized, an event whose OCR
 * never reaches the trusted threshold, a failed battle whose retry conditions never come true --
 * could hold a run open indefinitely with a fixed status line and nothing happening.
 *
 * "Progress" is deliberately generous: a dispatched action, a page change, or merely a different
 * status message all count, because a changing message means some sub-state advanced (a shop
 * round, an OCR confirmation, a scan stage). Only a page that is truly frozen -- same page, same
 * message, no action at all for [limitMillis] -- gives up, and then it stops with that message as
 * the diagnosis rather than hanging.
 */
internal fun labyrinthPageStallExpired(
    stalledMillis: Long,
    battlePage: Boolean,
    limitMillis: Long = POST_ENTRY_STALL_TIMEOUT_MILLIS,
): Boolean = when {
    // Battle has its own fixed 5-minute deadline in LabyrinthBattleWaitPolicy, and it is the only
    // page whose legitimate silence exceeds this budget.
    //
    // There used to be a second exemption here for "waiting for the operator to pick characters".
    // It was a hole, not a safety valve: manual selection is not a mode this build offers
    // (`manualCharacterSelection = false`), yet INITIAL_CHARACTER_SELECTION still falls back to
    // that message, so any hang on a roster page exempted itself from the watchdog -- which is
    // precisely the page that hung for 408 s in 2026-09-22 bundle 173753.
    battlePage -> false
    else -> stalledMillis >= limitMillis
}

/**
 * How long a hand-opened relic-detail popup may hold the route before the run stops.
 *
 * Generous on purpose: it exists only so an unattended run cannot be parked for ever, not to rush
 * anyone reading the list.
 */
internal const val RELIC_DETAIL_HOLD_TIMEOUT_MILLIS = 300_000L

/** How long the run asks for a human to close a stuck movement dialog before giving up. */
internal const val ORPHAN_MOVE_CONFIRMATION_MANUAL_GRACE_MILLIS = 60_000L

/**
 * Whether the single-action latch has been held long enough to be a fault rather than a wait.
 *
 * A dispatched gesture completes in well under a second; the executor is the only thing between
 * claiming the latch and releasing it. Holding it for a minute means the gesture call never came
 * back, and because every frame handler bails out while the latch is held, that state is
 * indistinguishable from a dead session: no clicks, no messages, no other timeout can fire.
 */
internal fun labyrinthActionLatchStuck(
    heldSinceMillis: Long,
    nowMillis: Long,
    limitMillis: Long = ACTION_LATCH_STUCK_TIMEOUT_MILLIS,
): Boolean = heldSinceMillis != Long.MIN_VALUE && nowMillis - heldSinceMillis >= limitMillis

/** A dispatched gesture that has not returned in this long is treated as never returning. */
internal const val ACTION_LATCH_STUCK_TIMEOUT_MILLIS = 60_000L

/**
 * How long a route page may show the same status with no action before the run stops.
 *
 * Long enough to clear the slowest legitimate silence: the shop's per-title OCR backstop is 20 s,
 * and a serial OCR queue can leave one shop slot waiting ~16 s for its turn, so a single
 * unchanged round can legitimately last around half a minute on a loaded device. 120 s leaves
 * several times that margin while still guaranteeing the run terminates.
 */
internal const val POST_ENTRY_STALL_TIMEOUT_MILLIS = 120_000L

/** 任意节点编号 → 它所属的区域（1~5）；万位不合法时返回 null。 */
internal fun labyrinthNodeAreaOf(blockId: Long?): Int? =
    blockId?.let { (it / 10_000).toInt().takeIf { area -> area in 1..5 } }

internal enum class LabyrinthEventFreeRoleBlockedAction { WAIT, STOP }

/**
 * What a stalled event free-role page should do next.
 *
 * The page is answered from whatever is on screen: the roster only offers roles this run has not
 * got yet, so the top-scoring visible card is the answer and there is nothing to be gained by
 * walking the (very long) list. Short stalls are still ordinary -- the list animates and portraits
 * resolve a frame late -- so they wait. What must not happen is the unbounded wait this page used
 * to allow: an unreadable portrait or a recommendation that never cleared the safety bar parked
 * the run here with no timeout at all, so past [giveUpMillis] it stops with the reason instead.
 */
internal fun labyrinthEventFreeRoleBlockedAction(
    blockedMillis: Long,
    settleMillis: Long = EVENT_FREE_ROLE_SETTLE_MILLIS,
    giveUpMillis: Long = EVENT_FREE_ROLE_GIVE_UP_MILLIS,
): LabyrinthEventFreeRoleBlockedAction =
    if (blockedMillis >= giveUpMillis) {
        LabyrinthEventFreeRoleBlockedAction.STOP
    } else {
        LabyrinthEventFreeRoleBlockedAction.WAIT
    }

/** A stalled free-role viewport is still considered to be settling for this long. */
internal const val EVENT_FREE_ROLE_SETTLE_MILLIS = 3_000L
/** A free-role page that still cannot act after this long stops rather than hanging. */
internal const val EVENT_FREE_ROLE_GIVE_UP_MILLIS = 45_000L

private const val MAP_SCROLL_DURATION_MILLIS = 450L

/** Drag one viewport-sized segment while staying clear of the persistent bottom controls. */
internal fun labyrinthMapSwipe(
    frameWidth: Int,
    frameHeight: Int,
    direction: LabyrinthMapScanDirection,
    avoidRects: List<EntryPixelRect> = emptyList(),
): AutomationAction.Swipe? {
    if (frameWidth <= 0 || frameHeight <= 0) return null
    // Travel is measured in node columns, not in screen widths. The old gesture dragged 40% of
    // the frame (768 px at 1920) while one column is ~540 px, so a single swipe jumped 1.4
    // columns and could carry a node straight through the viewport; the scanner then could not
    // attribute what had moved (geometryReliable=false, uncertainSwipes) and the search burned
    // its budget. Staying under one pitch makes every column pass in front of at least one scan.
    val pitch = labyrinthReferenceColumnPitch(frameHeight)
    val travel = (pitch * MAP_SCROLL_PITCH_RATIO)
        .coerceAtMost(frameWidth * MAP_SCROLL_MAX_FRAME_RATIO.toDouble())
        .toFloat()
    val centerPx = frameWidth * 0.56f
    val (startPx, endPx) = when (direction) {
        LabyrinthMapScanDirection.FORWARD -> (centerPx + travel / 2f) to (centerPx - travel / 2f)
        LabyrinthMapScanDirection.BACKWARD -> (centerPx - travel / 2f) to (centerPx + travel / 2f)
    }
    val yRatios = listOf(0.58f, 0.46f, 0.34f, 0.70f, 0.24f)
    val y = yRatios
        .map { ratio -> frameHeight * ratio }
        .minByOrNull { candidateY ->
            avoidRects.sumOf { rect ->
                fun pointPenalty(x: Float): Int {
                    val margin = maxOf(24, minOf(rect.width, rect.height) / 12)
                    val insideX = x >= rect.left - margin && x <= rect.left + rect.width + margin
                    val insideY = candidateY >= rect.top - margin && candidateY <= rect.top + rect.height + margin
                    return if (insideX && insideY) 1 else 0
                }
                pointPenalty(startPx) + pointPenalty(endPx)
            }
        }
        ?: frameHeight * 0.58f
    return AutomationAction.Swipe(
        start = ScreenPoint(startPx, y),
        end = ScreenPoint(endPx, y),
        durationMillis = MAP_SCROLL_DURATION_MILLIS,
        holdMillis = MAP_GESTURE_HOLD_MILLIS,
    )
}

/** One scan step stays below a single column pitch so no column can slip past unscanned. */
private const val MAP_SCROLL_PITCH_RATIO = 0.80
/** Never exceed this share of the frame on unusually tall/narrow captures. */
private const val MAP_SCROLL_MAX_FRAME_RATIO = 0.34f
/** Hold still before lifting so the game reads ~0 velocity and does not fling the map. */
internal const val MAP_GESTURE_HOLD_MILLIS = 220L

private const val MAP_NUDGE_DURATION_MILLIS = 220L

/**
 * Small side-lane camera perturbation used when the route target should already be nearby but the
 * current background makes classification unstable. Unlike the segmented map scan this gesture
 * deliberately stays near one side and moves only a small fraction of the viewport.
 */
internal fun labyrinthMapNudge(
    frameWidth: Int,
    frameHeight: Int,
    direction: LabyrinthMapScanDirection,
    avoidRects: List<EntryPixelRect> = emptyList(),
): AutomationAction.Swipe? {
    if (frameWidth <= 0 || frameHeight <= 0) return null
    val (startX, endX) = when (direction) {
        LabyrinthMapScanDirection.FORWARD -> 0.82f to 0.70f
        LabyrinthMapScanDirection.BACKWARD -> 0.18f to 0.30f
    }
    val startPx = frameWidth * startX
    val endPx = frameWidth * endX
    val minX = minOf(startPx, endPx)
    val maxX = maxOf(startPx, endPx)
    val y = listOf(0.58f, 0.46f, 0.34f, 0.70f, 0.24f)
        .map { frameHeight * it }
        .minByOrNull { candidateY ->
            avoidRects.count { rect ->
                val margin = maxOf(24, minOf(rect.width, rect.height) / 12)
                val crossesX = maxX >= rect.left - margin && minX <= rect.left + rect.width + margin
                val crossesY = candidateY >= rect.top - margin && candidateY <= rect.top + rect.height + margin
                crossesX && crossesY
            }
        } ?: frameHeight * 0.58f
    return AutomationAction.Swipe(
        start = ScreenPoint(startPx, y),
        end = ScreenPoint(endPx, y),
        durationMillis = MAP_NUDGE_DURATION_MILLIS,
        holdMillis = MAP_GESTURE_HOLD_MILLIS,
    )
}

/** center -> left -> center -> right -> center, then repeat. */
/**
 * The nudge cycle is BACKWARD, FORWARD, FORWARD, BACKWARD: it returns the camera to where it
 * started, so a further cycle cannot expose anything the previous one failed to classify.
 * 2026-09-15/18 bundles show it repeating 90 and 170 times on one node. Stop after a whole
 * number of cycles and re-arm the segmented scan, which does move the camera somewhere new.
 */
internal fun labyrinthNodeRecoveryNudgeExhausted(
    completedNudges: Int,
    maximumNudges: Int = MAX_NODE_RECOVERY_NUDGES,
): Boolean = completedNudges >= maximumNudges

/** Whole nudge cycles (multiple of 4) before the search falls back to scrolling again. */
internal const val MAX_NODE_RECOVERY_NUDGES = 8

/** A rearmed scan has already completed a nudge cycle for this target. */
internal fun labyrinthNodeRecoveryNudgeIntervalMillis(nudgeCount: Int, rearmCount: Int): Long = when {
    rearmCount > 0 || nudgeCount >= 3 -> 2_400L
    nudgeCount == 2 -> 1_800L
    nudgeCount == 1 -> 1_300L
    else -> 900L
}

internal fun labyrinthNodeRecoveryNudgeDirection(completedNudges: Int): LabyrinthMapScanDirection {
    require(completedNudges >= 0)
    return when (completedNudges % 4) {
        0, 3 -> LabyrinthMapScanDirection.BACKWARD
        else -> LabyrinthMapScanDirection.FORWARD
    }
}

/** Compatibility helper retained for policy tests and callers that explicitly need later columns. */
internal fun labyrinthForwardMapSwipe(frameWidth: Int, frameHeight: Int): AutomationAction.Swipe? =
    labyrinthMapSwipe(frameWidth, frameHeight, LabyrinthMapScanDirection.FORWARD)

/**
 * Bounded fallback when no visual node survives classification and therefore no viewport
 * signature exists. Follow the protocol column first, then reverse for the second half of the
 * retry budget so an unknown camera position cannot leave execution waiting forever.
 */
internal fun labyrinthBlindMapScanPlan(
    currentNodeId: Long,
    targetLogicalColumn: Int,
    completedAttempts: Int,
    reverseAfterAttempts: Int,
): LabyrinthNodeScanPlan {
    require(completedAttempts >= 0)
    require(reverseAfterAttempts > 0)
    val currentLogicalColumn = (currentNodeId / 100L % 100L).toInt()
    val preferred = when {
        targetLogicalColumn > currentLogicalColumn -> LabyrinthMapScanDirection.FORWARD
        targetLogicalColumn < currentLogicalColumn -> LabyrinthMapScanDirection.BACKWARD
        else -> LabyrinthMapScanDirection.FORWARD
    }
    val direction = if (completedAttempts < reverseAfterAttempts) {
        preferred
    } else {
        when (preferred) {
            LabyrinthMapScanDirection.FORWARD -> LabyrinthMapScanDirection.BACKWARD
            LabyrinthMapScanDirection.BACKWARD -> LabyrinthMapScanDirection.FORWARD
        }
    }

    return LabyrinthNodeScanPlan(
        direction = direction,
        reason = "blind-empty-classifications currentColumn=$currentLogicalColumn " +
            "targetColumn=$targetLogicalColumn completed=$completedAttempts",
    )
}

/** Only a recognized destination page proves that the game accepted a map-node tap. */
internal fun labyrinthConfirmsNodeEntry(state: LabyrinthEntryPageState): Boolean = when (state) {
    LabyrinthEntryPageState.CHARACTER_JOINED,
    LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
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
    LabyrinthEntryPageState.BATTLE_RESULT,
    LabyrinthEntryPageState.RUN_CLEAR_RESULT,
    LabyrinthEntryPageState.RUN_CLEAR_CONGRATULATIONS,
    LabyrinthEntryPageState.RUN_CLEAR_CHARACTER_SUMMARY,
    LabyrinthEntryPageState.RUN_CLEAR_REWARD_ANIMATION,
    LabyrinthEntryPageState.RUN_CLEAR_CHEST_ANIMATION,
    LabyrinthEntryPageState.RUN_CLEAR_CHEST_RESULT,
    -> true

    else -> false
}

/**
 * A generic recognized page is not enough to advance the route: the destination must also be
 * compatible with the node that was clicked. This protects the route cursor from stale popups
 * and from a map false positive that happens to be followed by another page.
 */
internal fun labyrinthNodeEntryMatchesExpectedType(
    blockType: Int,
    pageState: LabyrinthEntryPageState,
): Boolean = when (blockType) {
    LabyrinthNodeTypes.NORMAL_BATTLE,
    LabyrinthNodeTypes.EX_BATTLE,
    LabyrinthNodeTypes.BOSS,
    -> pageState in setOf(
        LabyrinthEntryPageState.BATTLE_CHALLENGE,
        LabyrinthEntryPageState.BATTLE_TEAM_SELECTION,
        LabyrinthEntryPageState.BATTLE_IN_PROGRESS,
        LabyrinthEntryPageState.BATTLE_FAILED,
        LabyrinthEntryPageState.BATTLE_RESULT,
    )

    // A link node opens LINK_CHOICE, but that page can be gone before the next sampled frame:
    // the imprint pick is followed by the three-character ITEM_REWARD popup and then the role
    // reward selection. Those pages are already accepted by labyrinthConfirmsNodeEntry; refusing
    // them here left the route cursor one node behind while the reward chain kept running
    // (2026-09-16 11:29 bundle: link#20601 cleared, role picked, cursor still at 20501).
    LabyrinthNodeTypes.LINK -> pageState in setOf(
        LabyrinthEntryPageState.LINK_CHOICE,
        LabyrinthEntryPageState.ITEM_REWARD,
        LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
        LabyrinthEntryPageState.CHARACTER_JOINED,
    )
    LabyrinthNodeTypes.RELIC -> pageState == LabyrinthEntryPageState.RELIC_CHOICE
    LabyrinthNodeTypes.EVENT -> pageState in setOf(
        LabyrinthEntryPageState.EVENT_CHOICE,
        LabyrinthEntryPageState.EVENT_ANIMATION,
        LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
        LabyrinthEntryPageState.CHARACTER_JOINED,
        LabyrinthEntryPageState.ITEM_REWARD,
    )
    LabyrinthNodeTypes.SHOP -> pageState in setOf(
        LabyrinthEntryPageState.SHOP,
        LabyrinthEntryPageState.SHOP_PURCHASE_CONFIRMATION,
        LabyrinthEntryPageState.SHOP_PURCHASE_COMPLETE,
        LabyrinthEntryPageState.SHOP_EXIT_CONFIRMATION,
    )
    else -> false
}

/** Only a stable, actionable destination may override stale route node metadata. */
internal fun labyrinthObservedDestinationType(
    state: LabyrinthEntryPageState,
    expectedType: Int? = null,
): Int? = when (state) {
    LabyrinthEntryPageState.SHOP,
    LabyrinthEntryPageState.SHOP_PURCHASE_CONFIRMATION,
    LabyrinthEntryPageState.SHOP_PURCHASE_COMPLETE,
    LabyrinthEntryPageState.SHOP_EXIT_CONFIRMATION -> LabyrinthNodeTypes.SHOP
    LabyrinthEntryPageState.EVENT_CHOICE,
    LabyrinthEntryPageState.EVENT_ANIMATION -> LabyrinthNodeTypes.EVENT
    LabyrinthEntryPageState.LINK_CHOICE -> LabyrinthNodeTypes.LINK
    LabyrinthEntryPageState.RELIC_CHOICE -> LabyrinthNodeTypes.RELIC
    LabyrinthEntryPageState.BATTLE_CHALLENGE,
    LabyrinthEntryPageState.BATTLE_TEAM_SELECTION,
    LabyrinthEntryPageState.BATTLE_IN_PROGRESS ->
        expectedType.takeIf { it in setOf(LabyrinthNodeTypes.BOSS, LabyrinthNodeTypes.EX_BATTLE) }
            ?: LabyrinthNodeTypes.NORMAL_BATTLE
    // Generic reward/transition screens do not identify the node that produced them.
    else -> null
}

internal fun labyrinthIsDelayedGenericRewardPage(state: LabyrinthEntryPageState): Boolean =
    state == LabyrinthEntryPageState.CHARACTER_JOINED ||
        state == LabyrinthEntryPageState.ITEM_REWARD ||
        state == LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION

private val battleNodeTypes = setOf(LabyrinthNodeTypes.NORMAL_BATTLE, LabyrinthNodeTypes.EX_BATTLE, LabyrinthNodeTypes.BOSS)

private fun isUnconfirmedMoveFromBattle(confirmedSourceBlockType: Int?, confirmationAttempts: Int): Boolean =
    confirmationAttempts == 0 && confirmedSourceBlockType in battleNodeTypes

internal fun labyrinthShouldCancelUnconfirmedTapOnDelayedBattleReward(
    confirmedSourceBlockType: Int?,
    expectedTargetBlockType: Int,
    observedPage: LabyrinthEntryPageState,
    confirmationAttempts: Int,
): Boolean = isUnconfirmedMoveFromBattle(confirmedSourceBlockType, confirmationAttempts) &&
    expectedTargetBlockType != LabyrinthNodeTypes.RELIC &&
    (observedPage == LabyrinthEntryPageState.RELIC_CHOICE || labyrinthIsDelayedGenericRewardPage(observedPage))

internal fun labyrinthCanConfirmNodeEntryForPending(
    expectedBlockType: Int,
    pageState: LabyrinthEntryPageState,
    moveConfirmationDispatched: Boolean,
): Boolean {
    if (!labyrinthConfirmsNodeEntry(pageState)) return false
    if (!moveConfirmationDispatched && labyrinthIsDelayedGenericRewardPage(pageState)) return false
    return labyrinthNodeEntryMatchesExpectedType(expectedBlockType, pageState)
}

internal fun labyrinthShouldAdvanceCursorOnTypeMismatch(
    expectedBlockType: Int,
    observedType: Int,
    currentNodeBlockType: Int? = null,
    confirmationAttempts: Int = 0,
    confirmedSourceBlockType: Int? = currentNodeBlockType,
): Boolean {
    if (observedType == expectedBlockType) return true
    if (observedType == LabyrinthNodeTypes.RELIC && isUnconfirmedMoveFromBattle(confirmedSourceBlockType, confirmationAttempts)) {
        return false
    }
    val expectedBattle = expectedBlockType in battleNodeTypes
    val observedBattle = observedType in battleNodeTypes
    if (expectedBattle && !observedBattle) return false
    if (observedBattle && !expectedBattle && expectedBlockType != LabyrinthNodeTypes.EVENT) return false
    if (currentNodeBlockType != null && observedType == currentNodeBlockType) return false
    return true
}

/** MOVE_CONFIRM acknowledges the tap; LINK and RELIC can still share the first two animation frames. */
@Suppress("UNUSED_PARAMETER")
internal fun labyrinthShouldLogNodeEntryMismatchAsWarning(
    expectedBlockType: Int,
    actualPage: LabyrinthEntryPageState,
    frames: Int,
    confirmedMove: Boolean,
): Boolean = expectedBlockType != LabyrinthNodeTypes.LINK ||
    actualPage != LabyrinthEntryPageState.RELIC_CHOICE || frames !in 1..2

internal fun labyrinthEventCompletionReady(
    firstNodeSelectionAtMillis: Long,
    stableFrames: Int,
    nowMillis: Long,
    settleMillis: Long = 3_000L,
    requiredFrames: Int = 2,
): Boolean = firstNodeSelectionAtMillis != Long.MIN_VALUE &&
    stableFrames >= requiredFrames &&
    (nowMillis - firstNodeSelectionAtMillis) >= settleMillis

internal fun labyrinthMidRunPlanningReady(
    nodeSearchMode: String,
    visibleNodes: List<NodeClassification>,
    steadyFrames: Int,
    firstSteadyAt: Long,
    nowMillis: Long,
    hasFinalBossPlatform: Boolean = false,
): Boolean =
    (steadyFrames >= 2 && nodeSearchMode != NODE_SEARCH_MODE_DEFERRED &&
        (visibleNodes.any { it.isClickable } || hasFinalBossPlatform)) ||
        (steadyFrames >= 3 && firstSteadyAt != Long.MIN_VALUE && nowMillis - firstSteadyAt >= 2_000L)

internal fun labyrinthShouldRollbackCursorOnTypeConflict(
    currentNode: LabyrinthMapNode?,
    nextNode: LabyrinthMapNode?,
    previousNode: LabyrinthMapNode?,
    lastMatch: NodeMatchResult?,
    conflictDetectedBlockType: Int?,
    alreadyRolledBack: Boolean,
    reason: String = "persistent-type-conflict",
): Boolean {
    if (alreadyRolledBack || currentNode == null || nextNode == null || previousNode == null) return false
    if (currentNode.area != nextNode.area || previousNode.area != currentNode.area) return false
    if (currentNode.column != nextNode.column - 1) return false
    if (reason == "route-target-visible-but-not-active") {
        if (currentNode.blockType == nextNode.blockType || lastMatch == null) return false
        // Block ids share an area/column prefix. Also require the crops to agree on the
        // visual column so an active conflict elsewhere on screen cannot corroborate the target.
        val columnConflicts = lastMatch.conflicts.filter { conflict ->
            conflict.reason == NodePositionConflictReason.TYPE_CONFLICT &&
                conflict.detectedBlockType == currentNode.blockType &&
                conflict.blockId / 100 == nextNode.blockId / 100
        }
        return columnConflicts.any { target ->
            target.blockId == nextNode.blockId &&
                columnConflicts.any { it.sourceClickable && it.visualColumn == target.visualColumn }
        }
    }
    if (reason != "persistent-type-conflict") return false
    val prevColStillClickable = lastMatch?.topologyMappings.orEmpty().any { mapping ->
        mapping.bindingKind == NodeTopologyBindingKind.FULL_COLUMN &&
            mapping.topologyConfidence >= 0.90 &&
            mapping.isClickable &&
            mapping.logicalColumn == currentNode.column
    }
    if (prevColStillClickable) return true
    val detectedMatchesCurrent = conflictDetectedBlockType != null &&
        conflictDetectedBlockType != nextNode.blockType &&
        conflictDetectedBlockType == currentNode.blockType
    return detectedMatchesCurrent && lastMatch?.conflicts.orEmpty().any { conflict ->
        conflict.blockId == nextNode.blockId &&
            conflict.sourceClickable &&
            (conflict.topologyConfidence ?: 0.0) >= 0.90
    }
}

/** Coarse signature used to detect that a map swipe produced no viewport movement. */
internal fun labyrinthNodeViewportSignature(classifications: List<NodeClassification>): String =
    classifications
        .mapNotNull { node ->
            node.screenRect?.let { rect ->
                listOf(
                    node.blockType,
                    if (node.isClickable) 1 else 0,
                    (rect.left + rect.width / 2) / NODE_VIEWPORT_SIGNATURE_BUCKET_PX,
                    (rect.top + rect.height / 2) / NODE_VIEWPORT_SIGNATURE_BUCKET_PX,
                ).joinToString(":")
            }
        }
        .sorted()
        .joinToString("|")

/** Only read-only diagnostics may draw the normal target box into frames captured by MediaProjection. */
internal fun labyrinthShowsNextNodeOverlayBox(dryRun: Boolean): Boolean = dryRun

/**
 * Node diagnostics are drawn only while the session is paused. While running, MediaProjection
 * can capture the annotation layer and feed its colored boxes back into node recognition.
 */
internal fun labyrinthShowsPausedNodeDiagnostics(paused: Boolean): Boolean = paused

private const val MIN_NODE_SELECTION_FRAMES_BEFORE_TRANSITION_RETRY = 2

/**
 * Node recognition can take roughly as long as the transition timeout on a dense map. One stale
 * map frame captured around the tap must not erase the pending transition before the next frame
 * can observe the movement dialog.
 */
internal fun labyrinthKeepsPendingNodeTransition(
    elapsedMillis: Long,
    timeoutMillis: Long,
    nodeSelectionFramesSinceAction: Int,
): Boolean =
    elapsedMillis < timeoutMillis ||
        nodeSelectionFramesSinceAction < MIN_NODE_SELECTION_FRAMES_BEFORE_TRANSITION_RETRY

/**
 * Whether a node-page frame captured now would actually be read by [handleNodeSelectionFrame].
 *
 * The frame is thrown away in two situations: the map is still settling after a popup was closed
 * (`settleRemainingMillis > 0`), and the session is still waiting for the game to react to a node
 * tap (`pendingTransitionHeld`). The typed/full node scan costs 3-8 s per frame on a dense map;
 * 2026-09-20 bundle 225220 spent 75 s of its 130 s node-stage budget scanning 42 frames that ended
 * in one of those two early returns. Skipping the scan there changes no decision: the frame that
 * would have been read next is the first one that passes both gates, and the tracker still sees it.
 */
internal fun labyrinthNodeScanConsumable(
    settleRemainingMillis: Long,
    pendingTransitionHeld: Boolean,
    relicAcquisitionHeld: Boolean = false,
    relicVerificationHeld: Boolean = false,
): Boolean = settleRemainingMillis <= 0L && !pendingTransitionHeld &&
    !relicAcquisitionHeld && !relicVerificationHeld

/**
 * Milliseconds a post-entry tap's cooldown still has to run when a frame captured at
 * [frameTimestampMillis] is being decided; `<= 0` means the frame may act.
 *
 * The cooldown used to count from the capture time of the frame that *decided* the previous tap.
 * The tap itself lands asynchronously, 0.3-1.1 s later on the 2026-09-20 bundle 225220 device,
 * and a joined-character popup needs a further ~0.3-0.8 s to fade. So a frame captured before
 * the tap had even reached the screen — or 292 ms after it — still showed the popup, passed a
 * 650 ms cooldown measured from the older stamp, and closed it a second time. Three of the eight
 * popups in that run were double-closed; one second tap went through the fading popup onto the
 * map node behind it and raised a movement dialog that then had to be cancelled.
 *
 * Counting from the moment the gesture actually landed ([landedAtMillis]) when that is later
 * than the deciding frame makes the cooldown mean what it says: time the game has had to react.
 */
internal fun labyrinthPostEntryCooldownRemaining(
    frameTimestampMillis: Long,
    dispatchedAtMillis: Long,
    landedAtMillis: Long,
    intervalMillis: Long,
): Long {
    if (dispatchedAtMillis == Long.MIN_VALUE) return 0L
    val reference = maxOf(dispatchedAtMillis, landedAtMillis)
    return intervalMillis - (frameTimestampMillis - reference)
}

/**
 * After a node or its movement-confirmation button was tapped, the game can render one or more
 * transitional frames before its semantic page becomes recognizable. Those frames must not erase
 * the pending route transition; otherwise the game can enter/finish a node while the local route
 * cursor remains one step behind.
 *
 * This does not authorize any click. It only keeps the already-dispatched semantic transition
 * alive until a real destination page confirms it or the bounded entry timeout expires.
 */
internal fun labyrinthPreservesPendingNodeTransitionAcrossPage(
    pageState: LabyrinthEntryPageState,
    confirmationDispatchedAtMillis: Long?,
    nowMillis: Long,
    timeoutMillis: Long,
    dispatchedAtMillis: Long? = null,
): Boolean {
    val startedAt = confirmationDispatchedAtMillis ?: dispatchedAtMillis ?: return false
    val elapsed = (nowMillis - startedAt).coerceAtLeast(0L)
    if (elapsed >= timeoutMillis) return false
    return pageState in setOf(
        LabyrinthEntryPageState.UNKNOWN,
        LabyrinthEntryPageState.NODE_MAP_VIEW,
        LabyrinthEntryPageState.GAME_LOADING_PROGRESS,
        LabyrinthEntryPageState.PRE_HOME_DATA_LOADING,
    )
}

/**
 * While a destination-type mismatch is still being tolerated (see NODE_ENTRY_MISMATCH_STABLE_FRAMES),
 * the pending transition must survive the page change that carried the mismatched frame.
 * Otherwise the tolerance never gets a second frame to look at: the semantic page invalidates the
 * proposal immediately, and receipt recovery is refused whenever the source node has more than one
 * reachable successor (2026-09-16 17:40 bundle: link#10503 read as RELIC_CHOICE for one frame,
 * then LINK_CHOICE with no pending transition; reachable=[10501,10502,10503]).
 */
internal fun labyrinthPreservesPendingNodeTransitionForEntryMismatch(
    mismatchFrames: Int,
    stableFrames: Int,
    confirmationDispatchedAtMillis: Long?,
    nowMillis: Long,
    timeoutMillis: Long,
    dispatchedAtMillis: Long? = null,
): Boolean {
    if (mismatchFrames <= 0 || mismatchFrames >= stableFrames) return false
    val startedAt = confirmationDispatchedAtMillis ?: dispatchedAtMillis ?: return false
    return (nowMillis - startedAt).coerceAtLeast(0L) < timeoutMillis
}

/** Same physical node across frames: centre drift within 18% of the crop (at least 16 px). */
internal fun labyrinthNodeClickRectsAreStable(
    previous: EntryPixelRect?,
    current: EntryPixelRect?,
): Boolean {
    if (previous == null || current == null) return false
    val previousCenterX = previous.left + previous.width / 2
    val previousCenterY = previous.top + previous.height / 2
    val currentCenterX = current.left + current.width / 2
    val currentCenterY = current.top + current.height / 2
    val xTolerance = maxOf(16, minOf(previous.width, current.width) * 18 / 100)
    val yTolerance = maxOf(16, minOf(previous.height, current.height) * 18 / 100)
    return kotlin.math.abs(previousCenterX - currentCenterX) <= xTolerance &&
        kotlin.math.abs(previousCenterY - currentCenterY) <= yTolerance
}

/** A complete, ordered column binding is the strongest slot evidence the mapper produces. */
internal fun labyrinthNodeMappingHasStrongOrderedTopology(
    mapping: NodePositionMapping,
    minimumConfidence: Double = 0.90,
    columnNodeCount: Int? = null,
): Boolean = !mapping.routeSemanticRepair &&
    mapping.topologyBindingKind == NodeTopologyBindingKind.FULL_COLUMN &&
    (columnNodeCount == null || columnNodeCount >= 2) &&
    (mapping.topologyConfidence ?: 0.0) >= minimumConfidence

/**
 * A route target located by a strong FULL_COLUMN binding moments ago must not be re-bound to a
 * different screen rect by weaker evidence while the camera has not moved.
 *
 * 2026-09-16 19:17 bundle: link#30402 was bound at (802,350) inside a fully detected three-node
 * column (topology 0.99). Two seconds later the map's glow animation left a single "link" crop
 * straddling rows 1 and 2 at (820,220); route-semantic-repair adopted it as 30402, three such
 * frames satisfied the stability gate, and the tap at y=332 landed on the event node above.
 * Without a map gesture in between, one lone crop carries no row-order evidence and cannot
 * outrank the complete column that was just seen.
 */
internal fun labyrinthNodeClickContradictsRecentStrongBinding(
    rememberedRect: EntryPixelRect?,
    rememberedAtMillis: Long,
    nowMillis: Long,
    memoryMillis: Long,
    candidateRect: EntryPixelRect?,
    candidateHasStrongOrderedTopology: Boolean,
): Boolean {
    if (rememberedRect == null || candidateRect == null) return false
    if (candidateHasStrongOrderedTopology) return false
    if (rememberedAtMillis == Long.MIN_VALUE) return false
    if ((nowMillis - rememberedAtMillis).coerceAtLeast(0L) >= memoryMillis) return false
    return !labyrinthNodeClickRectsAreStable(rememberedRect, candidateRect)
}

internal enum class LabyrinthPostBossStage {
    NONE,
    BEFORE_SCORE,
    SCORE_RESULT,
    CHEST_SEQUENCE,
    FINAL_ITEM_REWARD,
    WAITING_FOR_DAWN_HOME,
}

/**
 * Reconcile settlement progress with the recognized page. A close tap can merely skip the
 * score animation, so a lingering RESULT must remain retryable. Once a chest or final item
 * page is recognized, it also proves that RESULT has closed, even if the last RESULT frame
 * arrived during the tap cooldown. Unknown/map frames are not evidence of that transition.
 */
internal fun labyrinthPostBossStageOnPage(
    current: LabyrinthPostBossStage,
    page: LabyrinthEntryPageState,
    chestObserved: Boolean = false,
): LabyrinthPostBossStage = when (page) {
    LabyrinthEntryPageState.RUN_CLEAR_RESULT -> when (current) {
        LabyrinthPostBossStage.NONE, LabyrinthPostBossStage.BEFORE_SCORE -> LabyrinthPostBossStage.SCORE_RESULT
        LabyrinthPostBossStage.CHEST_SEQUENCE -> if (chestObserved) current else LabyrinthPostBossStage.SCORE_RESULT
        else -> current
    }
    LabyrinthEntryPageState.RUN_CLEAR_CHEST_ANIMATION,
    LabyrinthEntryPageState.RUN_CLEAR_CHEST_RESULT,
    -> if (current == LabyrinthPostBossStage.SCORE_RESULT) LabyrinthPostBossStage.CHEST_SEQUENCE else current
    LabyrinthEntryPageState.ITEM_REWARD -> when (current) {
        LabyrinthPostBossStage.SCORE_RESULT,
        LabyrinthPostBossStage.CHEST_SEQUENCE -> LabyrinthPostBossStage.FINAL_ITEM_REWARD
        else -> current
    }
    else -> current
}

/**
 * The chest-result dialog (宝箱开封结果) is a centred modal with one 确认 button at the bottom
 * centre (1080p ≈ (958,958)), the same shape as the RESULT page's 关闭. The bottom-right point used
 * for the character summary's 下一步 misses it entirely.
 */
internal fun labyrinthChestResultFallbackTap(): LabyrinthFallbackTap = LabyrinthFallbackTap.BOTTOM_CENTER

/** 每日 5 点自然更新弹出的「日期变更」弹窗识别结果。 */
internal data class LabyrinthDateChangePopupObservation(
    val titleScore: Double,
    val confirmRect: EntryPixelRect?,
    val confirmScore: Double,
)

/**
 * 识别每日 5 点更新触发的「日期变更」弹窗。
 * 标题使用四字专用模板（非通用蓝条），因此可安全优先于特别装备/移动确认/商店等底层画面。
 */
internal fun labyrinthDateChangePopupObservation(
    result: LabyrinthEntryFrameResult,
): LabyrinthDateChangePopupObservation? {
    val dateChangeTitleScore =
        result.observation.anchorScores[EntryAnchorId.SESSION_DATE_CHANGE_TITLE]
    val ocrDateChange = result.shopRefreshDialog?.isDateChangePrompt == true
    if (dateChangeTitleScore < SESSION_DATE_CHANGE_TITLE_MIN_SCORE && !ocrDateChange) {
        return null
    }
    val confirmMatch = result.anchorMatches[EntryAnchorId.SESSION_DATE_CHANGE_CONFIRM]
        ?.takeIf { it.score >= SESSION_DATE_CHANGE_CONFIRM_MIN_SCORE }
    return LabyrinthDateChangePopupObservation(
        titleScore = dateChangeTitleScore,
        confirmRect = confirmMatch?.rect,
        confirmScore = confirmMatch?.score ?: 0.0,
    )
}

/**
 * 路线执行阶段（entryPhaseComplete == true）若稳定回到游戏开始页或外层入口导航页，
 * 说明游戏已因每日 5 点更新或会话断开等原因退回开始流程，可直接重启入口规划器并复用游戏开始流程。
 * 明确排除加载页（切节点/进战也会短暂出现）及空闲黎明界主页（最终结算终态由结算域接管，且中途严禁误点出发）。
 */
internal fun labyrinthPostEntryReturnedToStartFlow(
    pageState: LabyrinthEntryPageState,
): Boolean = pageState in setOf(
    LabyrinthEntryPageState.TITLE_WAITING_TAP,
    LabyrinthEntryPageState.HOME_ANNOUNCEMENT,
    LabyrinthEntryPageState.HOME,
    LabyrinthEntryPageState.ADVENTURE,
    LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE,
)

/** A session popup always takes priority over the normal page classifier and route actions. */
internal data class LabyrinthSessionBlockObservation(
    val kind: SessionBlockKind,
    val returnTitleRect: EntryPixelRect?,
    val actionLabel: String = "返回标题",
    val isDateChange: Boolean = false,
) {
    val blocksNormalActions: Boolean get() = kind != SessionBlockKind.NONE
}

internal fun labyrinthSessionBlockObservation(
    result: LabyrinthEntryFrameResult,
    classifier: SessionBlockClassifier = SessionBlockClassifier(),
): LabyrinthSessionBlockObservation {
    // 每日 5 点自然更新弹出的「日期变更」使用四字专用标题模板，优先于底层一切业务弹窗，
    // 避免正好覆盖在特别装备、移动确认或普通确认弹窗上时被下层特征截胡。
    labyrinthDateChangePopupObservation(result)?.let { dateChange ->
        return LabyrinthSessionBlockObservation(
            kind = SessionBlockKind.RELOGIN_REQUIRED,
            returnTitleRect = dateChange.confirmRect,
            actionLabel = "确认",
            isDateChange = true,
        )
    }
    // 「特别装备」的两个弹窗是本特性的新 chrome，却与这里「故意做宽」的蓝标题模板同壳：
    // 一旦某帧把它读成会话失效，自动化会去点「返回标题」并把整局丢掉。
    // 窄排除：只在观测确实给出弹窗 stage（≥0.70 的模板证据）时生效；stage 为 null 时——包括
    // 真实的过期/掉线弹窗——本函数逐字不变（反向断言见 LabyrinthSpecialEquipmentSessionFlowTest）。
    if (result.specialEquipment?.stage != null) {
        return LabyrinthSessionBlockObservation(SessionBlockKind.NONE, returnTitleRect = null)
    }
    // The reconnect detector uses a deliberately broad blue-title template. A normal labyrinth
    // movement dialog shares that chrome, so its more specific two-button detector must win.
    if (result.nodeMoveConfirmation != null) {
        return LabyrinthSessionBlockObservation(SessionBlockKind.NONE, returnTitleRect = null)
    }
    // A plain one-button 确认 dialog (无法获得报酬) shares the title chrome too. 2026-09-18 live:
    // it read as a session block and the run waited 255 actions for a 返回标题 that never came.
    if (labyrinthGenericConfirmDialogRect(result) != null) {
        return LabyrinthSessionBlockObservation(SessionBlockKind.NONE, returnTitleRect = null)
    }
    // A pre-home download/network retry dialog can carry the 「错误提示」 title without a 「返回标题」
    // button. Yield only when OCR positively identified DOWNLOAD_RETRY_PROMPT and 返回标题 is absent.
    if (
        result.entryRedundancy?.kind ==
            com.landosol.toolbox.labyrinth.vision.LabyrinthEntryRedundancyKind.DOWNLOAD_RETRY_PROMPT &&
        result.observation.anchorScores[EntryAnchorId.SESSION_RETURN_TITLE] < SESSION_RETURN_TITLE_MIN_SCORE
    ) {
        return LabyrinthSessionBlockObservation(SessionBlockKind.NONE, returnTitleRect = null)
    }
    // The shop's own dialogs (purchase confirmation / purchase complete / exit confirmation)
    // reuse the blue title bar the broad reconnect template was cut from, and a transition frame
    // between them classifies UNKNOWN while the shop chrome stays on screen. 2026-09-18 live:
    // every purchase produced "检测到账号会话失效". Without a recognised 返回标题 button there is
    // nothing to act on anyway; a genuine expiry inside the shop still shows that button.
    if (
        labyrinthShopBackgroundVisible(result) &&
        result.observation.anchorScores[EntryAnchorId.SESSION_RETURN_TITLE] < SESSION_RETURN_TITLE_MIN_SCORE
    ) {
        return LabyrinthSessionBlockObservation(SessionBlockKind.NONE, returnTitleRect = null)
    }
    val kind = classifier.classify(
        scores = result.observation.anchorScores.toSessionBlockScores(),
        pageTitleScore = result.observation.stateScores[LabyrinthEntryPageState.TITLE_WAITING_TAP] ?: 0.0,
    )
    val returnTitleRect = if (
        kind == SessionBlockKind.RECONNECT_PROMPTED || kind == SessionBlockKind.RELOGIN_REQUIRED
    ) {
        result.anchorMatches[EntryAnchorId.SESSION_RETURN_TITLE]
            ?.takeIf { it.score >= SESSION_RETURN_TITLE_MIN_SCORE }
            ?.rect
    } else {
        null
    }
    return LabyrinthSessionBlockObservation(kind, returnTitleRect)
}

internal const val SESSION_RETURN_TITLE_MIN_SCORE = 0.45
internal const val SESSION_DATE_CHANGE_TITLE_MIN_SCORE = 0.72
private const val SESSION_DATE_CHANGE_CONFIRM_MIN_SCORE = 0.55
private const val NODE_VIEWPORT_SIGNATURE_BUCKET_PX = 32

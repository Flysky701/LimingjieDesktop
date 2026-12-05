package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.automation.AutomationSessionId
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryFrameResult
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState

internal data class PendingNodeTransition(
    val blockId: Long,
    val blockType: Int,
    val label: String,
    val dispatchedAtMillis: Long,
    val confirmationDispatchedAtMillis: Long? = null,
    val confirmationAttempts: Int = 0,
    val nodeSelectionFramesSinceAction: Int = 0,
    val confirmedSourceBlockType: Int? = null,
)

internal class LabyrinthSessionMoveConfirmation(
    private val publish: (AutomationSessionId, String) -> Unit,
    private val finish: (AutomationSessionId, String) -> Unit,
    private val confirm: (AutomationSessionId, PendingNodeTransition, EntryPixelRect) -> Unit,
    private val dismiss: (AutomationSessionId, EntryPixelRect, Long) -> Unit,
) {
    @Volatile
    var stableFrames = 0
        private set
    @Volatile
    private var lastRect: EntryPixelRect? = null
    @Volatile
    private var orphanFrames = 0
    @Volatile
    private var dismissAttempts = 0
    /** Consecutive frames with no movement dialog; proof a cancel worked, which refills the budget. */
    private var clearFrames = 0
    @Volatile
    private var lastDismissAt = Long.MIN_VALUE
    /** First frame after the stray-dialog cancel budget ran out. */
    @Volatile
    private var exhaustedSince = Long.MIN_VALUE

    fun handleFrame(
        sessionId: AutomationSessionId,
        result: LabyrinthEntryFrameResult,
        pendingTransition: PendingNodeTransition?,
        timestampMillis: Long,
    ): Boolean {
        val confirmation = result.nodeMoveConfirmation ?: run {
            resetConfirmation()
            return false
        }
        val pending = pendingTransition ?: run {
            resetConfirmation()
            publish(
                sessionId,
                "检测到移动确认弹窗，但没有待确认的自动节点，请手动处理",
            )
            return true
        }
        if (timestampMillis < pending.dispatchedAtMillis) {
            resetConfirmation()
            publish(sessionId, "等待节点点击后的新画面")
            return true
        }
        val rect = confirmation.confirmButtonRect
        if (lastRect == rect) {
            stableFrames++
        } else {
            lastRect = rect
            stableFrames = 1
        }
        if (stableFrames < NODE_MOVE_CONFIRMATION_STABLE_FRAMES) {
            publish(sessionId, "已识别移动确认弹窗，正在确认稳定性")
            return true
        }
        val lastConfirmationAt = pending.confirmationDispatchedAtMillis
        if (
            lastConfirmationAt != null &&
            timestampMillis - lastConfirmationAt < NODE_MOVE_CONFIRMATION_RETRY_INTERVAL_MILLIS
        ) {
            publish(sessionId, "已点击移动确认，等待游戏响应")
            return true
        }
        if (pending.confirmationAttempts >= MAX_NODE_MOVE_CONFIRMATION_ATTEMPTS) {
            finish(sessionId, "移动确认按钮多次无响应：${pending.label}")
            return true
        }
        confirm(sessionId, pending, rect)
        return true
    }

    fun handleOrphan(
        sessionId: AutomationSessionId,
        pageState: LabyrinthEntryPageState,
        cancelRect: EntryPixelRect,
        timestampMillis: Long,
        shopBackground: Boolean,
    ): Boolean {
        clearFrames = 0
        if (shopBackground || labyrinthPageUiOwner(pageState) == LabyrinthPageUiOwner.SHOP) {
            orphanFrames = 0
            return false
        }
        orphanFrames++
        if (labyrinthShouldDismissOrphanNodeMoveConfirmation(
                pageState = pageState,
                hasPendingNodeTransition = false,
                canRecover = false,
                stableFrames = orphanFrames,
                dismissAttempts = dismissAttempts,
                lastDismissAt = lastDismissAt,
                now = timestampMillis,
                shopBackgroundVisible = false,
            )
        ) {
            dismiss(sessionId, cancelRect, timestampMillis)
        } else if (dismissAttempts >= MAX_ORPHAN_MOVE_CONFIRMATION_DISMISS_ATTEMPTS) {
            if (exhaustedSince == Long.MIN_VALUE) exhaustedSince = timestampMillis
            val heldFor = timestampMillis - exhaustedSince
            if (heldFor >= ORPHAN_MOVE_CONFIRMATION_MANUAL_GRACE_MILLIS) {
                finish(sessionId, "移动确认弹窗取消${dismissAttempts}次无效，" +
                    "等待手动关闭${heldFor / 1000}秒后仍未消失；已停止并保留诊断状态")
            } else {
                publish(sessionId, "移动确认弹窗多次取消无效，请手动关闭后继续")
            }
        } else {
            publish(sessionId, "检测到非自动触发的移动确认弹窗，准备点击取消")
        }
        return true
    }

    fun observeClearFrame() {
        orphanFrames = 0
        exhaustedSince = Long.MIN_VALUE
        // The screen cleared, so the previous cancel worked. Give the budget back: it is there
        // to stop tapping at a dialog that will not close, not to cap how many separate stray
        // dialogs one run may recover from.
        clearFrames++
        if (labyrinthOrphanMoveConfirmationBudgetRestored(clearFrames)) {
            resetOrphan()
        }
    }

    fun beginDismissal(timestampMillis: Long): Int {
        val attempt = dismissAttempts + 1
        lastDismissAt = timestampMillis
        return attempt
    }

    fun dismissalSuppressed() { lastDismissAt = Long.MIN_VALUE }

    fun dismissalExecuted(attempt: Int) {
        dismissAttempts = attempt
        orphanFrames = 0
    }

    fun resetConfirmation() {
        stableFrames = 0
        lastRect = null
    }

    fun resetOrphan() {
        orphanFrames = 0
        dismissAttempts = 0
        clearFrames = 0
        lastDismissAt = Long.MIN_VALUE
    }
}

private const val NODE_MOVE_CONFIRMATION_STABLE_FRAMES = 2

private const val NODE_MOVE_CONFIRMATION_RETRY_INTERVAL_MILLIS = 2_000L

internal const val MAX_NODE_MOVE_CONFIRMATION_ATTEMPTS = 3

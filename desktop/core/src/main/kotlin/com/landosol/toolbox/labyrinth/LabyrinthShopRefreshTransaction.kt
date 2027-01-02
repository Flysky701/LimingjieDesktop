package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.labyrinth.kernel.planning.ScoreSettings
import com.landosol.toolbox.labyrinth.kernel.planning.ShopRefreshQuote
import com.landosol.toolbox.labyrinth.kernel.planning.ShopStockVersion
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopDialogState
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemStatus
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemVisibility
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopOfferIdentity
import com.landosol.toolbox.labyrinth.vision.stockIdentity
import kotlin.math.abs
import kotlinx.serialization.Serializable

/** An event, not a counter: COMMITTED is emitted once, never by begin/confirmed. */
enum class LabyrinthShopRefreshOutcome { WAIT, COMMITTED, CANCELLED, UNRESOLVED }
enum class LabyrinthShopRefreshPhase { REQUESTED, CONFIRMED, UNRESOLVED }

data class LabyrinthShopRefreshPending(
    val requestedAt: Long,
    val coinsBefore: Int,
    val visualBefore: Long,
    val quote: ShopRefreshQuote,
    val confirmedAt: Long? = null,
    val phase: LabyrinthShopRefreshPhase = LabyrinthShopRefreshPhase.REQUESTED,
    val lastCapturedAt: Long? = null,
    val observedCoins: Int? = null,
    val observedVisual: Long? = null,
    val stableFrames: Int = 0,
    val reason: String = "等待刷新确认弹窗；尚未扣费",
    val firstPaidEvidenceAt: Long? = null,
    val positionBefore: Int? = null,
    val observedPosition: Int? = null,
    val slotYsBefore: String? = null,
    val observedSlotYs: String? = null,
    val fresh: Boolean? = null,
    val freshGate: String? = null,
    val observedStockAt: Long? = null,
    val observedFee: Int? = null,
    val conflictingFee: Int? = null,
    val unexpectedDebit: Int? = null,
    val failureCode: String? = null,
) {
    val expectedFee: Int get() = quote.expectedFee
    val feeConflictReason: String? get() = conflictingFee?.let { "刷新费用不符，预期${expectedFee}，弹窗实测$it" }
}

private const val SINGLE_PAGE_POSITION = -1
private const val SLOT_Y_TOLERANCE_PX = 3
private const val TOP_VIEWPORT_Y_TOLERANCE_DIVISOR = 8

/** Only semantic offers and geometry survive a stop. Never restore an input permit or a frame streak. */
@Serializable
@ConsistentCopyVisibility
data class ShopRefreshCheckpoint internal constructor(
    val requestedAt: Long, val coinsBefore: Int, val usedBefore: Int, val fee: Int,
    internal val baseline: RefreshStock, val paidSeen: Boolean,
    val confirmedAt: Long? = null, val conflictingFee: Int? = null, val unexpectedDebit: Int? = null,
)

@Serializable
internal data class RefreshSlot(val x: Int, val y: Int, val width: Int, val item: LabyrinthShopOfferIdentity)

@Serializable
internal data class RefreshStock(
    val position: Int,
    val atTop: Boolean,
    val rowPitchPixels: Int?,
    val visual: Long,
    val slots: List<RefreshSlot>,
    val excluded: Int,
) {
    fun slotYsSummary(): String = slots.map { it.y }.distinct().sorted().joinToString(",")

    fun compareAtSameViewport(before: RefreshStock, measuredAtTop: Boolean): Pair<Boolean, String> {
        // Restocking a single page can bring the scroll thumb back at the top.
        if (position != before.position && !(before.position == SINGLE_PAGE_POSITION && measuredAtTop)) {
            return false to "viewport_mismatch"
        }
        if (visual == before.visual) return false to "visual_same"
        // LabyrinthShopViewportRecognition collapses up to ~10px of top rail gap into atTop/position=0,
        // so a pre-refresh top viewport can sit several pixels below exact scroll=0 while refreshing snaps
        // the list back to scroll=0. Allow sub-row Y slack only when both views are measured at top.
        val sameTopViewport = measuredAtTop && (before.atTop || before.position == SINGLE_PAGE_POSITION)
        val rowPitch = when {
            rowPitchPixels != null && before.rowPitchPixels != null -> minOf(rowPitchPixels, before.rowPitchPixels)
            else -> rowPitchPixels ?: before.rowPitchPixels
        }
        val yTolerance = if (sameTopViewport && rowPitch != null && rowPitch > 0) {
            maxOf(SLOT_Y_TOLERANCE_PX, rowPitch / TOP_VIEWPORT_Y_TOLERANCE_DIVISOR)
        } else {
            SLOT_Y_TOLERANCE_PX
        }
        // Require a unique match in both directions. The two button centres must lie
        // inside each other's bounds, so an adjacent column cannot fill an OCR gap.
        fun sameSlot(a: RefreshSlot, b: RefreshSlot) =
            a.width == b.width && abs(a.x - b.x) * 2 < a.width && abs(a.y - b.y) <= yTolerance
        var paired = 0
        val changed = slots.any { slot ->
            val item = slot.item
            before.slots.singleOrNull { sameSlot(it, slot) }
                ?.takeIf { prior -> slots.count { sameSlot(prior, it) } == 1 }?.item?.let { previous ->
                    paired++
                    // A changed price/button after a debit is not itself new stock, and dimmed icon
                    // flicker between two DISABLED cards cannot prove restocking. A previously disabled
                    // slot becoming available with less cash is evidence of restocking.
                    !(previous.status == LabyrinthShopItemStatus.DISABLED &&
                        item.status == LabyrinthShopItemStatus.DISABLED) &&
                        item.name != null && (previous.status == LabyrinthShopItemStatus.DISABLED &&
                        item.status == LabyrinthShopItemStatus.AVAILABLE || previous.name != null &&
                        (item.kind != previous.kind || item.name != previous.name ||
                            item.choiceImprint != previous.choiceImprint || item.rarity != previous.rarity))
                } == true
        }
        val counts = "yTol=$yTolerance,pairs=$paired,usable=${before.slots.size}/${slots.size},excluded=${before.excluded}/$excluded"
        return when {
            changed -> true to "ok($counts)"
            paired == 0 -> false to "no_slot_pair($counts)"
            else -> false to "identity_unchanged($counts)"
        }
    }
}

internal fun LabyrinthShopObservation.refreshButtonEnabled(previous: Boolean?) = when (previous) {
    true -> refreshButtonEnabledEvidence >= 0.45
    false -> refreshButtonEnabledEvidence > 0.55
    null -> refreshButtonEnabled
}

internal fun LabyrinthShopObservation.hasRefreshStock(allowSinglePage: Boolean) = refreshStock(allowSinglePage) != null

private fun LabyrinthShopObservation.refreshStock(allowSinglePage: Boolean): RefreshStock? {
    val position = viewport?.position ?: if (allowSinglePage) SINGLE_PAGE_POSITION else return null
    if (!layoutReady || visualFingerprint == 0L || dialogState != LabyrinthShopDialogState.NONE) return null
    val slots = items.filter { it.visibility == LabyrinthShopItemVisibility.FULL }.mapNotNull { item ->
        if (item.status != LabyrinthShopItemStatus.DISABLED && !item.isIdentifiedOffer()) return@mapNotNull null
        val button = item.buyButtonRect
        RefreshSlot(button.left, button.top, button.width, item.stockIdentity())
    }.distinct().sortedWith(compareBy({ it.y }, { it.x }))
    return slots.takeIf { it.isNotEmpty() }?.let {
        RefreshStock(position, viewport?.atTop == true, rowPitchPixels, visualFingerprint, it, items.size - it.size)
    }
}

/**
 * Pure, single-flight refresh receipt. All times use the capture/session monotonic clock.
 *
 * The caller supplies a BEFORE balance already verified by two independent OCR reads. A
 * generic blue confirmation button is not refresh authorization: the caller must first check
 * shopRefreshDialog.kind == REFRESH, confirmed, and fee == pending.expectedFee.
 *
 * After dispatching the confirm tap, confirmed() records only intent. Payment requires the
 * exact fee delta in a trusted balance, followed by two distinct, stable new capture frames.
 * This also reconciles a real payment made without an automation confirmation receipt; it
 * does not pretend to know who touched the native screen. A moved/scrolled goods list alone
 * proves nothing, even after confirmation. No purchase or new refresh may run while pending.
 *
 * UNRESOLVED retains the receipt for Stop/reconcile. Only an actual settlement releases it;
 * repeated observations after COMMITTED/CANCELLED cannot emit the event a second time.
 */
class LabyrinthShopRefreshTransaction(
    private val timeoutMillis: Long = 8_000L,
    visit: Long = 0L,
    committedRefreshes: Int = 0,
) {
    init { require(timeoutMillis > 0 && committedRefreshes >= 0) }

    var committedRefreshes: Int = committedRefreshes
        private set
    var stockVersion = ShopStockVersion(visit, committedRefreshes.toLong())
        private set
    private val settings = ScoreSettings.currentOfficial()
    private var baseline: RefreshStock? = null
    private var latest: RefreshStock? = null

    private var observationStart: Long? = null
    private var rereadStarted: Long? = null
    internal var paidSeen = false
        private set

    internal fun checkpoint(): ShopRefreshCheckpoint? = pending?.let {
        ShopRefreshCheckpoint(it.requestedAt, it.coinsBefore, committedRefreshes, it.expectedFee,
            requireNotNull(baseline), paidSeen, it.confirmedAt, it.conflictingFee, it.unexpectedDebit)
    }

    internal fun restore(saved: ShopRefreshCheckpoint, now: Long) {
        val quote = requireNotNull(quote())
        require(pending == null && quote.usedBefore == saved.usedBefore && quote.expectedFee == saved.fee)
        baseline = saved.baseline
        paidSeen = saved.paidSeen
        pending = LabyrinthShopRefreshPending(saved.requestedAt, saved.coinsBefore, saved.baseline.visual, quote,
            phase = LabyrinthShopRefreshPhase.UNRESOLVED, positionBefore = saved.baseline.position,
            slotYsBefore = saved.baseline.slotYsSummary(), confirmedAt = saved.confirmedAt,
            conflictingFee = saved.conflictingFee, unexpectedDebit = saved.unexpectedDebit)
        resumeObservation(now)
    }

    internal fun resumeObservation(now: Long) {
        val receipt = pending ?: return
        latest = null
        observationStart = now
        rereadStarted = null
        pending = receipt.copy(lastCapturedAt = now, stableFrames = 0, firstPaidEvidenceAt = null, failureCode = null,
            phase = LabyrinthShopRefreshPhase.UNRESOLVED,
            fresh = null, freshGate = null, reason = "恢复刷新回执，等待重新核实余额和库存")
    }

    /** One cache eviction per observation window, never a second refresh or confirmation. */
    internal fun startPaidReread(now: Long): Boolean {
        val receipt = pending ?: return false
        if (!paidSeen || rereadStarted != null || receipt.fresh == true || receipt.conflictingFee != null) return false
        latest = null
        rereadStarted = now
        pending = receipt.copy(lastCapturedAt = now, stableFrames = 0,
            reason = "已见预期扣费，清除识别缓存并重读库存（${receipt.freshGate ?: "库存不完整"}）")
        return true
    }

    var pending: LabyrinthShopRefreshPending? = null
        private set
    var lastSettled: LabyrinthShopRefreshPending? = null
        private set

    internal fun canConfirm(now: Long): Boolean {
        val receipt = pending ?: return false
        return receipt.phase == LabyrinthShopRefreshPhase.REQUESTED && receipt.confirmedAt == null &&
            !paidSeen && receipt.conflictingFee == null && receipt.unexpectedDebit == null &&
            now - receipt.requestedAt in 0 until timeoutMillis
    }

    internal fun confirmationDeadline() = requireNotNull(pending).requestedAt + timeoutMillis - 1

    fun quote(): ShopRefreshQuote? = settings.refreshFeeOrNull(committedRefreshes)?.let {
        ShopRefreshQuote(stockVersion, committedRefreshes, it)
    }

    internal fun stockCompacted() {
        if (pending == null) stockVersion = stockVersion.copy(generation = stockVersion.generation + 1)
    }

    fun accepts(
        quote: ShopRefreshQuote, before: LabyrinthShopObservation, allowSinglePage: Boolean = false,
        previousButtonEnabled: Boolean? = null,
    ): Boolean = pending == null && quote.expectedFee in setOf(300, 600) && quote == quote() &&
        before.refreshButtonEnabled(previousButtonEnabled) && before.coinBalanceConfirmed &&
        before.coinBalance?.let { it >= quote.expectedFee } == true &&
        before.hasRefreshStock(allowSinglePage)

    fun begin(
        requestedAt: Long, before: LabyrinthShopObservation, quote: ShopRefreshQuote, allowSinglePage: Boolean = false,
        previousButtonEnabled: Boolean? = null,
    ): Boolean {
        if (requestedAt < 0 || !accepts(quote, before, allowSinglePage, previousButtonEnabled)) return false
        val coins = requireNotNull(before.coinBalance)
        val stock = requireNotNull(before.refreshStock(allowSinglePage))
        observationStart = null
        rereadStarted = null
        paidSeen = false
        baseline = stock
        latest = null
        pending = LabyrinthShopRefreshPending(
            requestedAt = requestedAt,
            coinsBefore = coins,
            visualBefore = stock.visual,
            quote = quote,
            positionBefore = stock.position,
            slotYsBefore = stock.slotYsSummary(),
        )
        return true
    }

    /** Call only for an executed semantic refresh confirmation, not for the refresh-button tap. */
    fun confirmed(now: Long): Boolean {
        val receipt = pending ?: return false
        if (now < receipt.requestedAt || receipt.confirmedAt != null || receipt.phase != LabyrinthShopRefreshPhase.REQUESTED ||
            paidSeen || receipt.conflictingFee != null || receipt.unexpectedDebit != null) return false
        observationStart = null
        pending = receipt.copy(
            confirmedAt = now,
            phase = LabyrinthShopRefreshPhase.CONFIRMED,
            stableFrames = 0,
            reason = "刷新确认已执行，等待可信扣费回执",
        )
        return true
    }

    /** A native dispatch may finish after pause or a newer observation has closed the input window. */
    internal fun recordExecutedConfirmation(now: Long) {
        if (confirmed(now)) return
        val receipt = pending ?: return
        if (receipt.confirmedAt == null && now >= receipt.requestedAt) pending = receipt.copy(confirmedAt = now)
    }

    fun observe(
        shop: LabyrinthShopObservation?, now: Long, capturedAt: Long, allowSinglePage: Boolean = false,
        confirmedFee: Int? = null,
    ): LabyrinthShopRefreshOutcome {
        var receipt = pending ?: return LabyrinthShopRefreshOutcome.WAIT
        val retry = rereadStarted
        val timedOut = if (retry != null) now - retry >= LabyrinthShopScanController.ITEM_READ_TIMEOUT
            else now - (observationStart ?: receipt.confirmedAt ?: receipt.requestedAt) >= timeoutMillis
        val newFrame = capturedAt > (receipt.lastCapturedAt ?: receipt.requestedAt) && capturedAt <= now
        val afterAction = capturedAt > (observationStart ?: receipt.confirmedAt ?: receipt.requestedAt)
        val paid = shop?.coinBalanceConfirmed == true && shop.dialogState == LabyrinthShopDialogState.NONE &&
            shop.coinBalance == receipt.coinsBefore - receipt.expectedFee
        if (paid && newFrame && afterAction && receipt.firstPaidEvidenceAt == null) {
            paidSeen = true
            receipt = receipt.copy(firstPaidEvidenceAt = capturedAt)
        }
        val firstPaidAt = receipt.firstPaidEvidenceAt
        val paidGraceExpired = timedOut && (retry != null ||
            firstPaidAt != null && now - firstPaidAt > PAID_SECOND_FRAME_GRACE_MILLIS)
        if (!newFrame || !afterAction) {
            if (paidGraceExpired) receipt = receipt.copy(stableFrames = 0)
            return if (timedOut) unresolved(receipt, "刷新超时；没有可结算的新截图")
            else LabyrinthShopRefreshOutcome.WAIT
        }

        if (confirmedFee != null) {
            receipt = receipt.copy(observedFee = confirmedFee,
                conflictingFee = receipt.conflictingFee ?: confirmedFee.takeIf { it != receipt.expectedFee })
        }
        val balance = shop?.coinBalance?.takeIf { shop.coinBalanceConfirmed && shop.dialogState == LabyrinthShopDialogState.NONE }
        if (balance != null) {
            val debit = receipt.coinsBefore - balance
            if (debit > 0 && debit != receipt.expectedFee && receipt.unexpectedDebit == null)
                receipt = receipt.copy(unexpectedDebit = debit)
        }
        // A receipt with this position was created only after both no-thumb boundaries were proved.
        // A restarted scanner cannot repeat those swipes while the receipt owns the shelf.
        val stock = shop?.refreshStock(allowSinglePage || baseline?.position == SINGLE_PAGE_POSITION)
        if (shop == null || stock == null || !shop.coinBalanceConfirmed || shop.coinBalance == null
        ) {
            receipt = receipt.copy(lastCapturedAt = capturedAt, stableFrames = 0, fresh = null,
                observedCoins = balance ?: receipt.observedCoins,
                freshGate = when {
                    shop == null -> "shelf_obscured"
                    stock == null -> "stock_unavailable"
                    else -> "wallet_unconfirmed"
                })
            pending = receipt
            return if (timedOut) unresolved(receipt, "缺少完整库存或可信余额（${receipt.freshGate}）")
            else LabyrinthShopRefreshOutcome.WAIT
        }

        val sameEvidence = receipt.observedCoins == shop.coinBalance && latest == stock
        latest = stock
        val (fresh, freshGate) = stock.compareAtSameViewport(requireNotNull(baseline), shop.viewport?.atTop == true)
        receipt = receipt.copy(
            lastCapturedAt = capturedAt,
            observedCoins = shop.coinBalance,
            observedVisual = shop.visualFingerprint,
            observedPosition = stock.position,
            observedSlotYs = stock.slotYsSummary(),
            fresh = fresh,
            freshGate = freshGate,
            observedStockAt = capturedAt,
            // Once the paid recheck expires, changed pixels cannot start a new two-frame streak.
            stableFrames = when {
                paid && paidGraceExpired -> 0
                sameEvidence -> receipt.stableFrames + 1
                else -> 1
            },
        )
        pending = receipt
        if (paid && fresh && receipt.stableFrames >= 2 && receipt.conflictingFee == null) {
            lastSettled = receipt.copy(reason = "可信余额扣除预期费用，两个新截图稳定，刷新提交一次")
            pending = null
            committedRefreshes++
            stockVersion = stockVersion.copy(generation = stockVersion.generation + 1)
            return LabyrinthShopRefreshOutcome.COMMITTED
        }
        val unchanged = shop.coinBalance == receipt.coinsBefore && stock == baseline
        if (timedOut && !paidSeen && receipt.unexpectedDebit == null && unchanged && receipt.stableFrames >= 2) {
            lastSettled = receipt.copy(reason = "超时后余额和库存原始画面稳定未变，刷新取消、不计次数")
            pending = null
            return LabyrinthShopRefreshOutcome.CANCELLED
        }
        if (timedOut) return unresolved(receipt, when {
            paid && !fresh -> "扣费后仍无法确认换货，可能同货或识别不全（$freshGate）"
            paidSeen && !paid -> "已见扣费但后续余额冲突，保留回执"
            paid && paidGraceExpired -> "扣费后未在限定时间内核实稳定新库存；停止并核对"
            paid -> "预期费用已扣除，但尚未核对同一视口的新库存；停止并核对"
            shop.coinBalance == receipt.coinsBefore -> "余额未扣费，但库存视觉变化或未稳定；不能把滚动当刷新"
            else -> "余额变化与预期刷新费用不符；停止并核对"
        })
        pending = receipt.copy(reason = when {
            paid && fresh -> "预期费用已扣除，等待第二个稳定新截图"
            paid -> "预期费用已扣除，等待同一视口的稳定新库存"
            else -> "等待刷新付款或取消回执"
        })
        return LabyrinthShopRefreshOutcome.WAIT
    }

    private fun unresolved(receipt: LabyrinthShopRefreshPending, reason: String): LabyrinthShopRefreshOutcome {
        val (code, detail) = when {
            receipt.conflictingFee != null -> "refresh_fee_mismatch" to requireNotNull(receipt.feeConflictReason)
            paidSeen -> "refresh_paid_stock_pending" to "已见预期扣费，换货未核实，$reason"
            receipt.unexpectedDebit != null -> "refresh_debit_mismatch" to
                "余额变化与预期刷新费用不符，预期${receipt.expectedFee}，实际减少${receipt.unexpectedDebit}"
            receipt.confirmedAt != null -> "refresh_confirmed_unverified" to "已执行刷新确认，未核实扣费与换货，$reason"
            else -> "refresh_unconfirmed_timeout" to "刷新确认超时，未收到确认执行或扣费回执"
        }
        pending = receipt.copy(phase = LabyrinthShopRefreshPhase.UNRESOLVED, reason = detail, failureCode = code)
        return LabyrinthShopRefreshOutcome.UNRESOLVED
    }

    private companion object {
        const val PAID_SECOND_FRAME_GRACE_MILLIS = 3_000L
    }
}

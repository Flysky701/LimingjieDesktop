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
) {
    val expectedFee: Int get() = quote.expectedFee
}

private const val SINGLE_PAGE_POSITION = -1

private data class RefreshStock(
    val position: Int,
    val visual: Long,
    val slots: Map<Pair<Int, Int>, LabyrinthShopOfferIdentity>,
) {
    fun differsAtSameViewport(before: RefreshStock, measuredAtTop: Boolean): Boolean {
        // Restocking a single page can bring the scroll thumb back at the top.
        if (position != before.position && !(before.position == SINGLE_PAGE_POSITION && measuredAtTop)) return false
        if (visual == before.visual) return false
        return slots.any { (rect, item) ->
            before.slots.entries.singleOrNull { (prior, _) -> prior.first == rect.first &&
                abs(prior.second - rect.second) <= 3 }?.value?.let { previous ->
                    // A changed price/button after a debit is not itself new stock. A previously
                    // disabled slot becoming available with less cash is evidence of restocking.
                    item.name != null && (previous.status == LabyrinthShopItemStatus.DISABLED &&
                        item.status == LabyrinthShopItemStatus.AVAILABLE || previous.name != null &&
                        (item.kind != previous.kind || item.name != previous.name ||
                            item.choiceImprint != previous.choiceImprint || item.rarity != previous.rarity))
                } == true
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
        val identity = item.stockIdentity()
        when {
            item.status == LabyrinthShopItemStatus.DISABLED ->
                (item.buyButtonRect.left to item.buyButtonRect.top) to identity
            item.isIdentifiedOffer() ->
                (item.buyButtonRect.left to item.buyButtonRect.top) to identity
            else -> null
        }
    }.toMap()
    return slots.takeIf { it.isNotEmpty() }?.let { RefreshStock(position, visualFingerprint, it) }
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

    var pending: LabyrinthShopRefreshPending? = null
        private set
    var lastSettled: LabyrinthShopRefreshPending? = null
        private set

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
        baseline = stock
        latest = null
        pending = LabyrinthShopRefreshPending(requestedAt, coins, stock.visual, quote)
        return true
    }

    /** Call only for an executed semantic refresh confirmation, not for the refresh-button tap. */
    fun confirmed(now: Long): Boolean {
        val receipt = pending ?: return false
        if (now < receipt.requestedAt || receipt.phase == LabyrinthShopRefreshPhase.UNRESOLVED) return false
        if (receipt.confirmedAt != null) return true
        pending = receipt.copy(
            confirmedAt = now,
            phase = LabyrinthShopRefreshPhase.CONFIRMED,
            stableFrames = 0,
            reason = "刷新确认已执行，等待可信扣费回执",
        )
        return true
    }

    fun observe(
        shop: LabyrinthShopObservation?, now: Long, capturedAt: Long, allowSinglePage: Boolean = false,
    ): LabyrinthShopRefreshOutcome {
        var receipt = pending ?: return LabyrinthShopRefreshOutcome.WAIT
        val timedOut = now - (receipt.confirmedAt ?: receipt.requestedAt) >= timeoutMillis
        val newFrame = capturedAt > (receipt.lastCapturedAt ?: receipt.requestedAt) && capturedAt <= now
        val afterAction = capturedAt > (receipt.confirmedAt ?: receipt.requestedAt)
        val paid = shop?.coinBalanceConfirmed == true && shop.coinBalance == receipt.coinsBefore - receipt.expectedFee
        if (paid && newFrame && afterAction && receipt.firstPaidEvidenceAt == null) {
            receipt = receipt.copy(firstPaidEvidenceAt = capturedAt)
        }
        val firstPaidAt = receipt.firstPaidEvidenceAt
        val paidGraceExpired = timedOut && firstPaidAt != null && now - firstPaidAt > PAID_SECOND_FRAME_GRACE_MILLIS
        if (!newFrame || !afterAction) {
            if (paidGraceExpired) receipt = receipt.copy(stableFrames = 0)
            return if (timedOut) unresolved(receipt, "刷新超时；没有可结算的新截图")
            else LabyrinthShopRefreshOutcome.WAIT
        }

        val stock = shop?.refreshStock(allowSinglePage)
        if (shop == null || stock == null || !shop.coinBalanceConfirmed || shop.coinBalance == null
        ) {
            receipt = receipt.copy(lastCapturedAt = capturedAt, stableFrames = 0)
            pending = receipt
            return if (timedOut) unresolved(receipt, "刷新超时；弹窗仍在或金币未获两次OCR一致确认")
            else LabyrinthShopRefreshOutcome.WAIT
        }

        val sameEvidence = receipt.observedCoins == shop.coinBalance && latest == stock
        latest = stock
        receipt = receipt.copy(
            lastCapturedAt = capturedAt,
            observedCoins = shop.coinBalance,
            observedVisual = shop.visualFingerprint,
            // Once the paid recheck expires, changed pixels cannot start a new two-frame streak.
            stableFrames = when {
                paid && paidGraceExpired -> 0
                sameEvidence -> receipt.stableFrames + 1
                else -> 1
            },
        )
        pending = receipt
        val fresh = stock.differsAtSameViewport(requireNotNull(baseline), shop.viewport?.atTop == true)
        if (paid && fresh && receipt.stableFrames >= 2) {
            lastSettled = receipt.copy(reason = "可信余额扣除预期费用，两个新截图稳定，刷新提交一次")
            pending = null
            committedRefreshes++
            stockVersion = stockVersion.copy(generation = stockVersion.generation + 1)
            return LabyrinthShopRefreshOutcome.COMMITTED
        }
        val unchanged = shop.coinBalance == receipt.coinsBefore && stock == baseline
        if (timedOut && unchanged && receipt.stableFrames >= 2) {
            lastSettled = receipt.copy(reason = "超时后余额和库存原始画面稳定未变，刷新取消、不计次数")
            pending = null
            return LabyrinthShopRefreshOutcome.CANCELLED
        }
        if (timedOut) return unresolved(receipt, when {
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
        pending = receipt.copy(phase = LabyrinthShopRefreshPhase.UNRESOLVED, reason = reason)
        return LabyrinthShopRefreshOutcome.UNRESOLVED
    }

    private companion object {
        const val PAID_SECOND_FRAME_GRACE_MILLIS = 3_000L
    }
}

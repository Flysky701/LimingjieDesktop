package com.landosol.toolbox.labyrinth.kernel

import com.landosol.toolbox.automation.AutomationAction
import com.landosol.toolbox.automation.AutomationActionBackend
import com.landosol.toolbox.automation.AutomationBackendResult
import com.landosol.toolbox.automation.AutomationSessionManager
import com.landosol.toolbox.automation.GAME_NOT_FOREGROUND_REASON
import com.landosol.toolbox.automation.SessionBoundActionExecutor
import com.landosol.toolbox.automation.capture.CaptureFrameBus
import com.landosol.toolbox.automation.capture.CapturedFrame
import com.landosol.toolbox.labyrinth.LabyrinthEntryRecognitionSession
import com.landosol.toolbox.labyrinth.LabyrinthEntryRecognitionStartResult
import com.landosol.toolbox.labyrinth.LabyrinthEntryRecognitionStatus
import com.landosol.toolbox.labyrinth.LabyrinthExecutionGateResult
import com.landosol.toolbox.labyrinth.LabyrinthNodeJson
import com.landosol.toolbox.labyrinth.LabyrinthObservedRelic
import com.landosol.toolbox.labyrinth.LabyrinthRouteJson
import com.landosol.toolbox.labyrinth.LabyrinthPostEntryActionKind
import com.landosol.toolbox.labyrinth.LabyrinthPostEntryActionKind.*
import com.landosol.toolbox.labyrinth.Batch2SessionFixture
import com.landosol.toolbox.labyrinth.LabyrinthAlphaRupeeLedger
import com.landosol.toolbox.labyrinth.toLabyrinthMapNode
import com.landosol.toolbox.labyrinth.LabyrinthRelicIdentityGate
import com.landosol.toolbox.labyrinth.LabyrinthRelicMark.ACCELERATION
import com.landosol.toolbox.labyrinth.LabyrinthRelicStackLedger
import com.landosol.toolbox.labyrinth.LabyrinthShopDecision
import com.landosol.toolbox.labyrinth.LabyrinthBalancedPlanningSlot
import com.landosol.toolbox.labyrinth.concurrent.LabyrinthFourThreadRuntime
import com.landosol.toolbox.labyrinth.kernel.planning.BattlePassEstimator
import com.landosol.toolbox.labyrinth.kernel.planning.BattleExam
import com.landosol.toolbox.labyrinth.kernel.planning.PassEstimate
import com.landosol.toolbox.labyrinth.kernel.planning.toPlanningRouteGraph
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import com.landosol.toolbox.labyrinth.LabyrinthShopPolicy
import com.landosol.toolbox.labyrinth.LabyrinthShopRefreshOutcome
import com.landosol.toolbox.labyrinth.LabyrinthShopRefreshPhase
import com.landosol.toolbox.labyrinth.LabyrinthShopScanController
import com.landosol.toolbox.labyrinth.kernel.KernelEventKinds as K
import com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthRunPlanningContext
import com.landosol.toolbox.labyrinth.kernel.planning.ShopItem
import com.landosol.toolbox.labyrinth.kernel.planning.ShopItemKind
import com.landosol.toolbox.labyrinth.kernel.planning.ShopShelfModel
import com.landosol.toolbox.labyrinth.kernel.shop.ShopDomainModule
import com.landosol.toolbox.labyrinth.kernel.shop.ShopPlanOutcome
import com.landosol.toolbox.labyrinth.kernel.shop.ShopVisitProgress
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes
import com.landosol.toolbox.labyrinth.node.NodeTemplateSet
import com.landosol.toolbox.labyrinth.vision.EntryAnchorId
import com.landosol.toolbox.labyrinth.vision.EntryAnchorMatch
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthAnchorScores
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryFrameResult
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState.*
import com.landosol.toolbox.labyrinth.vision.LabyrinthFastFrameObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopRefreshResolver
import com.landosol.toolbox.vision.NativeBitmap
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import com.landosol.toolbox.labyrinth.vision.LabyrinthNodeMoveConfirmationObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthRelicMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopCategoryState
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopDialogState
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemKind
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemStatus
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemVisibility
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopRecognizer
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopRefreshDialog
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopRefreshDialogKind
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopViewport
import com.landosol.toolbox.labyrinth.vision.PixelImageScaler
import com.landosol.toolbox.vision.PixelImage
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.math.roundToInt
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class ShopDomainKernelTest {
    private val refreshButton = EntryPixelRect(1000, 700, 180, 70)
    private val primaryModal = frame(UNKNOWN).copy(nodeMoveConfirmation = LabyrinthNodeMoveConfirmationObservation(
        0.95, refreshButton, EntryPixelRect(700, 700, 180, 70)))

    private fun fallbackModal(score: Double = 0.95, rect: EntryPixelRect = refreshButton) =
        frame(SHOP_EXIT_CONFIRMATION, anchors = mapOf(EntryAnchorId.SHOP_EXIT_CONFIRM_BUTTON to EntryAnchorMatch(score, rect)))

    private enum class RefreshTiming { STABLE, BEFORE_DETAIL, AT_BACKEND }

    @Test fun balancedRefreshKeepsSameOverlayButFencesAChangedModalBeforeLateDetail() = runBlocking {
        exerciseBalancedRefresh(primaryModal, primaryModal.copy(observation = frame(SHOP_EXIT_CONFIRMATION).observation),
            RefreshTiming.STABLE)
        exerciseBalancedRefresh(primaryModal, frame(UNKNOWN), RefreshTiming.BEFORE_DETAIL)
    }

    @Test fun balancedRefreshFencesLateFallbackAfterButtonLossMoveOrDateChange() = runBlocking {
        val dateChange = LabyrinthAnchorScores(mapOf(EntryAnchorId.SESSION_DATE_CHANGE_TITLE to 0.95))
        val fallback = fallbackModal()
        for (replacement in listOf(frame(UNKNOWN), shelf(), fallbackModal(0.44),
            fallbackModal(rect = refreshButton.copy(top = 830)), fallback.copy(observation = frame(UNKNOWN).observation))) {
            exerciseBalancedRefresh(fallback, replacement, RefreshTiming.BEFORE_DETAIL)
        }
        exerciseBalancedRefresh(fallback, fallbackModal(0.1).copy(observation = frame(UNKNOWN).observation),
            RefreshTiming.BEFORE_DETAIL, dateChange)
        // A still-visible button underneath the date popup cannot keep the old permit alive.
        exerciseBalancedRefresh(fallback, fallback, RefreshTiming.BEFORE_DETAIL, dateChange)
    }

    @Test fun balancedRefreshRevokesBothButtonsWhileBackendWaits() = runBlocking {
        for (overlay in listOf(fallbackModal(), primaryModal)) {
            exerciseBalancedRefresh(overlay, shelf(), RefreshTiming.AT_BACKEND)
            exerciseBalancedRefresh(overlay, frame(UNKNOWN), RefreshTiming.AT_BACKEND)
            exerciseBalancedRefresh(overlay, overlay.copy(observation = frame(HOME).observation), RefreshTiming.AT_BACKEND)
            exerciseBalancedRefresh(overlay, overlay, RefreshTiming.AT_BACKEND,
                LabyrinthAnchorScores(mapOf(EntryAnchorId.SESSION_DATE_CHANGE_TITLE to 0.95)))
        }
    }

    @Test fun balancedRefreshConfirmsStableFallbackExactlyOnce() = runBlocking {
        exerciseBalancedRefresh(fallbackModal(0.45), fallbackModal(), RefreshTiming.STABLE)
        exerciseBalancedRefresh(fallbackModal(), primaryModal, RefreshTiming.STABLE)
    }

    @Test fun balancedInitialShopRefreshSurvivesNormalShelfFastFramesWhileBackendWaits() = runBlocking {
        withTimeout(15_000) {
            val manager = AutomationSessionManager()
            val now = AtomicLong(1_000L)
            val shopNode = LabyrinthNodeJson(5, 1, 1, 50101L, LabyrinthNodeTypes.SHOP, null, emptyList(), false)
            val route = LabyrinthRouteJson(1, 1, 2, 1, false, false, "fixture", emptyList(), emptyList(),
                listOf(shopNode), allNodes = listOf(shopNode), currentBlockId = shopNode.blockId)
            val taps = mutableListOf<AutomationAction>()
            val backendEntered = CompletableDeferred<() -> Boolean>()
            val releaseBackend = CompletableDeferred<Unit>()
            val backend = object : AutomationActionBackend {
                override suspend fun execute(action: AutomationAction): AutomationBackendResult {
                    taps += action
                    return AutomationBackendResult.Completed
                }
                override suspend fun executeGuarded(action: AutomationAction, permit: () -> Boolean): AutomationBackendResult {
                    backendEntered.complete(permit)
                    releaseBackend.await()
                    return super.executeGuarded(action, permit)
                }
            }
            val normalShelf = shelf()
            val session = LabyrinthEntryRecognitionSession(manager, captureActive = { true }, clock = now::get,
                actionScope = this, actionExecutor = SessionBoundActionExecutor(manager, backend),
                routeLoader = { route }, routeExecutionGate = { LabyrinthExecutionGateResult.Allowed(route, "offline") },
                nodeTemplateLoader = { NodeTemplateSet(emptyMap()) },
                fastProcessorFactory = { { input ->
                    LabyrinthFastFrameObservation(normalShelf.observation, input.frameSequence, input.timestampMillis,
                        WIDTH, HEIGHT, 1, anchorMatches = normalShelf.anchorMatches)
                } },
                processorFactory = { { normalShelf } })
            suspend fun awaitFrame(seq: Long, waitDetail: Boolean) {
                session.state.first {
                    val diagnostics = it.balancedDiagnostics
                    if (waitDetail) diagnostics?.detailFrameSequence == seq && !diagnostics.detailActorBusy
                    else diagnostics?.fastFrameSequence == seq
                }
            }
            suspend fun feed(seq: Long, at: Long, waitDetail: Boolean = true) {
                now.set(at)
                CaptureFrameBus.dispatch(CapturedFrame(NativeBitmap.create(WIDTH, HEIGHT), at, seq))
                awaitFrame(seq, waitDetail)
            }
            try {
                assertTrue(session.startAutomation(1L) is LabyrinthEntryRecognitionStartResult.Started)
                withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                    session.javaClass.getDeclaredField("entryPhaseComplete").apply { isAccessible = true }.setBoolean(session, true)
                }
                var seq = 0L
                var at = 1_050L
                while (!backendEntered.isCompleted && seq < 8L) {
                    seq += 1L
                    feed(seq, at, waitDetail = true)
                    at += 400L
                }
                assertTrue("Expected SHOP_REFRESH dispatch; message=${session.state.value.message} trace=${session.state.value.frameTrace}",
                    backendEntered.isCompleted)
                val permit = backendEntered.await()
                assertTrue(session.kernelBundle.shop.refreshOwnsWallet())
                assertNull(session.kernelBundle.shop.shopRefreshTransaction.pending)
                assertTrue(permit())
                // Consecutive normal shelf fast frames at 125ms intervals while SHOP_REFRESH awaits backend must not revoke it.
                var fastAt = at - 400L
                repeat(3) {
                    seq += 1L
                    fastAt += 125L
                    feed(seq, fastAt, waitDetail = false)
                }
                assertTrue(permit())
                assertTrue(session.kernelRuntime.log.filter(KernelDomain.SHOP, K.PERMIT_REVOKED,
                    reasonCode = "refresh_modal_changed").isEmpty())
                releaseBackend.complete(Unit)
                session.state.first { it.actionCount == 1 }
                assertEquals(1, taps.size)
                assertEquals(850f, (taps.single() as AutomationAction.Tap).point.x)
                assertEquals(1, session.kernelRuntime.log.filter(KernelDomain.SHOP, K.ACTION_DISPATCHED).size)
                assertNotNull(session.kernelBundle.shop.shopRefreshTransaction.pending)
                assertTrue(session.kernelBundle.shop.refreshOwnsWallet())
            } finally {
                releaseBackend.complete(Unit)
                withContext(kotlinx.coroutines.NonCancellable) { session.stop() }
            }
        }
    }

    private suspend fun exerciseBalancedRefresh(
        overlay: LabyrinthEntryFrameResult,
        next: LabyrinthEntryFrameResult,
        timing: RefreshTiming,
        nextScores: LabyrinthAnchorScores? = null,
    ) {
        withTimeout(15_000) {
            val manager = AutomationSessionManager()
            val now = AtomicLong(1_000L)
            val detailReady = CompletableDeferred<Unit>()
            val releaseDetail = CountDownLatch(1)
            val taps = mutableListOf<AutomationAction>()
            val backendEntered = CompletableDeferred<() -> Boolean>()
            val releaseBackend = CompletableDeferred<Unit>()
            val backend = object : AutomationActionBackend {
                override suspend fun execute(action: AutomationAction): AutomationBackendResult {
                    taps += action
                    return AutomationBackendResult.Completed
                }
                override suspend fun executeGuarded(action: AutomationAction, permit: () -> Boolean): AutomationBackendResult {
                    backendEntered.complete(permit)
                    releaseBackend.await()
                    return super.executeGuarded(action, permit)
                }
            }
            val resolver = LabyrinthShopRefreshResolver(
                submitTextRead = { _, done -> done("更新确认") },
                submitFeeRead = { _, done -> done("300") },
                isShopRefreshPending = { true }, clock = now::get)
            val session = LabyrinthEntryRecognitionSession(manager, captureActive = { true }, clock = now::get,
                actionScope = this, actionExecutor = SessionBoundActionExecutor(manager, backend),
                fastProcessorFactory = { { input ->
                    val fast = when (input.frameSequence) {
                        1L -> shelf()
                        6L -> next
                        else -> overlay
                    }
                    LabyrinthFastFrameObservation(fast.observation, input.frameSequence, input.timestampMillis,
                        WIDTH, HEIGHT, 1, anchorScores = nextScores.takeIf { input.frameSequence == 6L },
                        anchorMatches = fast.anchorMatches, nodeMoveConfirmation = fast.nodeMoveConfirmation)
                } },
                processorFactory = { { input ->
                    val result = if (input.frameSequence == 1L) shelf() else resolver.resolve(input.bitmap,
                        overlay, input.timestampMillis)
                    if (input.frameSequence == 5L) {
                        check(result.shopRefreshDialog?.authorizesRefresh(300) == true)
                        detailReady.complete(Unit)
                        check(releaseDetail.await(10, TimeUnit.SECONDS))
                    }
                    result
                } })
            suspend fun awaitFrame(seq: Long, waitDetail: Boolean) {
                session.state.first {
                    val diagnostics = it.balancedDiagnostics
                    if (waitDetail) diagnostics?.detailFrameSequence == seq && !diagnostics.detailActorBusy
                    else diagnostics?.fastFrameSequence == seq
                }
            }
            suspend fun feed(seq: Long, at: Long, waitDetail: Boolean = true) {
                now.set(at)
                CaptureFrameBus.dispatch(CapturedFrame(NativeBitmap.create(WIDTH, HEIGHT), at, seq))
                awaitFrame(seq, waitDetail)
            }
            try {
                assertTrue(session.startAutomation(1L) is LabyrinthEntryRecognitionStartResult.Started)
                withContext(LabyrinthFourThreadRuntime.controlDispatcher) {
                    val tx = session.kernelBundle.shop.shopRefreshTransaction
                    assertTrue(tx.begin(1_000, shelf().shopObservation!!, tx.quote()!!))
                }
                feed(1, 1_050)
                feed(2, 1_400)
                feed(3, 1_800)
                feed(4, 2_200)
                feed(5, 2_800, waitDetail = false)
                detailReady.await()
                if (timing == RefreshTiming.AT_BACKEND) {
                    releaseDetail.countDown()
                    assertTrue(backendEntered.await().invoke())
                }
                feed(6, 2_850, waitDetail = false)
                releaseDetail.countDown()
                if (timing == RefreshTiming.BEFORE_DETAIL) {
                    awaitFrame(5, waitDetail = true)
                    assertEquals("refresh_modal_changed", session.state.value.shopRefreshDiagnostics["gate"])
                    // The modal reappears before the previous crop expires. Its old OCR is still fenced.
                    feed(7, 3_200)
                    assertEquals("refresh_modal_changed", session.state.value.shopRefreshDiagnostics["gate"])
                    assertFalse(backendEntered.isCompleted)
                    assertTrue(session.kernelRuntime.log.filter(KernelDomain.SHOP, K.ACTION_DISPATCHED).isEmpty())
                } else if (timing == RefreshTiming.AT_BACKEND) {
                    assertFalse(backendEntered.await().invoke())
                    assertEquals(1, session.kernelRuntime.log.filter(KernelDomain.SHOP, K.PERMIT_REVOKED,
                        reasonCode = "refresh_modal_changed").size)
                    releaseBackend.complete(Unit)
                    val receipt = session.state.first { it.shopRefreshDiagnostics["backend"] != null }
                    assertEquals("SUPPRESSED", receipt.shopRefreshDiagnostics["backend"])
                } else {
                    backendEntered.await()
                    feed(7, 3_200)
                    assertEquals("refresh_dispatch_pending", session.state.value.shopRefreshDiagnostics["gate"])
                    releaseBackend.complete(Unit)
                    session.state.first { it.actionCount == 1 }
                    feed(8, 4_100)
                    assertEquals("300", session.state.value.shopRefreshDiagnostics["expectedFee"])
                    assertEquals("Executed", session.state.value.shopRefreshDiagnostics["backend"])
                    assertEquals(1, taps.size)
                    assertEquals(1090f, (taps.single() as AutomationAction.Tap).point.x)
                }
                val pending = requireNotNull(session.kernelBundle.shop.shopRefreshTransaction.pending)
                if (timing == RefreshTiming.STABLE) {
                    assertEquals(3_200L, pending.confirmedAt)
                } else {
                    assertTrue(taps.isEmpty())
                    assertEquals(0, session.state.value.actionCount)
                    assertNull(pending.confirmedAt)
                }
            } finally {
                releaseDetail.countDown()
                releaseBackend.complete(Unit)
                session.stop()
            }
        }
    }

    @Test fun relicConfirmationRequiresCurrentMatchingIdentityAndCompletionCountsOnce() {
        val f = Fixture()
        val relic = relic("relic-1")
        val stock = shop(relicItem(relic))
        val buy = f.planBuy(relic, 1_000L)
        f.perform(buy, 1_100L)

        assertWait(f.plan(confirmation(null), 1_200L), "尚未可靠识别")
        assertNull(f.module.capturePermit(requireNotNull(buy.actionKey), 1_200L))
        assertWait(f.plan(confirmation(relic), 1_300L), "正在复读")
        assertWait(f.plan(confirmation(relic), 1_300L), "正在复读")
        val different = relic.copy(relicId = "relic-2")
        assertWait(f.plan(confirmation(different), 1_400L), "正在复读")
        assertWait(f.plan(confirmation(different), 1_500L), "遗物relic-2与计划relic-1不一致")
        assertNull(f.module.pendingPurchaseRelic)

        assertWait(f.plan(confirmation(relic), 1_600L), "正在复读")
        assertWait(f.plan(confirmation(relic, anchor = null), 1_700L), "确认按钮未达到安全识别线")
        val firstConfirm = f.plan(confirmation(relic), 1_800L).expectAction(SHOP_CONFIRM_RELIC)
        val firstKey = requireNotNull(firstConfirm.actionKey)
        assertWait(f.plan(confirmation(null), 1_900L), "拒绝自动确认")
        assertFalse(requireNotNull(firstConfirm.permitToken).isCurrent(1_900L))
        assertNull(f.module.capturePermit(firstKey, 1_900L))
        assertWait(f.plan(confirmation(relic), 2_000L), "正在复读")
        f.perform(f.plan(confirmation(relic), 2_100L).expectAction(SHOP_CONFIRM_RELIC), 2_100L)
        assertEquals(relic, f.module.pendingPurchaseRelic)
        assertEquals(0, f.module.relicPurchasesThisCycle)

        assertWait(f.plan(stock, 2_200L), "等待购买结果稳定")
        assertWait(f.plan(stock, 2_500L), "等待购买结果稳定")
        assertEquals("relic-1", f.module.plannedPurchaseRelicId)
        val completed = f.plan(frame(SHOP_PURCHASE_COMPLETE), 2_600L).expectAction(SHOP_CLOSE_PURCHASE_COMPLETE)
        assertEquals(relic, completed.completedPurchaseRelic)
        assertEquals(1, f.module.relicPurchasesThisCycle)
        val repeated = f.plan(frame(SHOP_PURCHASE_COMPLETE), 2_700L).expectAction(SHOP_CLOSE_PURCHASE_COMPLETE)
        assertNull(repeated.completedPurchaseRelic)
        val dispatch = f.dispatch(repeated, 2_700L)
        f.execute(repeated, 2_750L, dispatch)
        assertNull(f.module.recordActionExecuted(SHOP_CLOSE_PURCHASE_COMPLETE, 2_760L, cause = dispatch))
        assertEquals(1, f.module.relicPurchasesThisCycle)
        assertNull(f.module.plannedPurchaseRelicId)
        assertNull(f.module.pendingPurchaseRelic)
        assertFalse(f.module.plannedPurchaseCounted)
        assertFalse("relic-1" in f.cancelled)
    }

    @Test fun closeReceiptCanCommitWithoutAVisualCount() {
        val f = Fixture()
        val relic = relic("receipt-relic")
        f.perform(f.planBuy(relic, 1_000L), 1_100L)
        assertEquals(0, f.module.relicPurchasesThisCycle)
        val close = f.plan(frame(SHOP_PURCHASE_COMPLETE), 1_500L, purchaseAlreadyObserved = true)
            .expectAction(SHOP_CLOSE_PURCHASE_COMPLETE)
        assertEquals(0, f.module.relicPurchasesThisCycle)
        f.perform(close, 1_500L)
        assertEquals(1, f.module.relicPurchasesThisCycle)
        assertNull(f.module.recordActionExecuted(SHOP_CLOSE_PURCHASE_COMPLETE, 1_600L))
        assertEquals(1, f.module.relicPurchasesThisCycle)
        assertNull(f.module.plannedPurchaseRelicId)
        assertFalse("receipt-relic" in f.cancelled)
        val version = f.module.shopRefreshTransaction.stockVersion
        val retry = f.plan(frame(SHOP_PURCHASE_COMPLETE), 1_700L).expectAction(SHOP_CLOSE_PURCHASE_COMPLETE)
        assertEquals(close.actionKey!!.targetId, retry.actionKey!!.targetId)
        f.perform(retry, 1_700L)
        assertEquals(1, f.module.relicPurchasesThisCycle)
        assertEquals(version, f.module.shopRefreshTransaction.stockVersion)
        f.plan(shop(), 1_800L)
        assertWait(f.plan(frame(SHOP_PURCHASE_COMPLETE), 1_900L), "人工购买完成")
    }

    @Test fun previouslyPurchasedSelectorResumesConfirmationButASelectorOnTheShelfIsSkipped() {
        val f = Fixture()
        val stock = shop(imprintItem().copy(roleImprintLabel = "全体选择印记", choiceRoleImprint = true))
        f.plan(stock, 1_000L).expectAction(SHOP_CLOSE)
        fun restorePurchase(at: Long) = f.module.restoreVisit(f.module.visitProgress().copy(
            imprint = "全体选择印记", choiceImprintPending = true, purchaseStartedAt = at,
            purchaseCounted = false, purchaseConfirmationExecuted = false, purchaseCompacted = false))
        restorePurchase(1_000L)
        assertWait(f.plan(confirmation(null, anchor = null), 1_100L), "确认按钮未达到安全识别线")
        val outside = EntryAnchorMatch(0.9, EntryPixelRect(WIDTH - 10, 20, 11, 10))
        assertWait(f.plan(confirmation(null, outside), 1_150L), "与当前捕获尺寸不符")
        f.perform(f.plan(confirmation(null), 1_200L).expectAction(SHOP_CONFIRM_IMPRINT), 1_200L)
        assertEquals(1_200L, f.module.imprintRewardConfirmedAt)
        assertNull(f.module.pendingPurchaseRelic)
        f.perform(f.plan(frame(SHOP_PURCHASE_COMPLETE), 1_300L).expectAction(SHOP_CLOSE_PURCHASE_COMPLETE), 1_300L)
        assertEquals(0, f.module.relicPurchasesThisCycle)
        assertTrue(f.module.choiceImprintRolePending)
        f.module.clearChoiceImprintRolePending()
        assertFalse(f.module.choiceImprintRolePending)

        restorePurchase(2_000L)
        f.perform(f.plan(confirmation(null), 2_100L).expectAction(SHOP_CONFIRM_IMPRINT), 2_100L)
        assertTrue(f.module.choiceImprintRolePending)
        val exit = f.plan(
            frame(SHOP_EXIT_CONFIRMATION).copy(
                shopRefreshDialog = LabyrinthShopRefreshDialog(LabyrinthShopRefreshDialogKind.EXIT, confirmed = true),
            ),
            2_200L,
        ).expectAction(SHOP_CONFIRM_EXIT)
        f.perform(exit, 2_200L)
        assertFalse(f.module.choiceImprintRolePending)
        assertNull(f.module.plannedRoleImprintLabel)
    }

    @Test fun refreshCommitsOnceOnTwoDistinctPaidFramesAndKeepsTheWholeInputChain() {
        val f = Fixture(area = 5)
        repeat(3) { f.completePurchase(relic("relic-$it"), 1_000L + it * 2_000L) }
        val missingButton = shelf(refreshScore = 0.44)
        assertWait(f.plan(missingButton, 6_700L), "画面稳定")
        assertWait(f.plan(missingButton, 6_800L), "底部可见商品")
        assertWait(f.plan(missingButton, 6_900L), "等待刷新按钮稳定识别")
        val refresh = f.plan(shelf(refreshScore = 0.45), 7_000L).expectAction(SHOP_REFRESH)
        val dispatched = f.dispatch(refresh, 7_000L)
        assertNull(f.module.shopRefreshTransaction.pending)
        assertEquals(0, f.module.refreshesUsedInVisit)
        val requestReceipt = f.execute(refresh, 7_010L, dispatched)
        assertEquals(7_010L, f.module.plannedRefreshStartedAt)
        assertEquals(3, f.module.relicPurchasesThisCycle)
        assertEquals(0, f.module.refreshesUsedInVisit)

        assertWait(f.refresh(refreshDialog(8_499L), 8_499L), "安全点击间隔")
        val confirm = f.refresh(refreshDialog(8_500L), 8_500L).expectAction(SHOP_CONFIRM_REFRESH)
        val confirmReceipt = f.perform(confirm, 8_500L)
        assertTrue(requestReceipt in f.runtime.log.causalChain(confirmReceipt.eventSeq))
        assertEquals(8_500L, f.module.plannedRefreshConfirmedAt)
        val paid = refreshedShelf(coins = 19_700, visual = 87)
        assertWait(f.refresh(paid, 8_600L), "第二个稳定新截图")
        assertWait(f.refresh(paid, 8_600L), "第二个稳定新截图")
        assertEquals(1, f.module.shopRefreshTransaction.pending?.stableFrames)
        assertEquals(3, f.module.relicPurchasesThisCycle)
        assertEquals(0, f.module.refreshesUsedInVisit)
        val commit = f.refresh(paid, 8_701L)
        assertEquals(LabyrinthShopRefreshOutcome.COMMITTED, commit.refreshOutcome)
        assertWait(commit, "提交第1次刷新")
        assertEquals(0, f.module.relicPurchasesThisCycle)
        assertEquals(1, f.module.refreshesUsedInVisit)
        assertEquals(Long.MIN_VALUE, f.module.plannedRefreshStartedAt)
        assertEquals(Long.MIN_VALUE, f.module.plannedRefreshConfirmedAt)
        assertFalse(f.module.shopScan.complete)
        assertNull(f.module.handleRefreshConfirmation(paid, 9_000L))
        val reduced = f.runtime.log.filter(kind = K.STATE_REDUCED, reasonCode = "refresh_committed").single()
        assertTrue(confirmReceipt in f.runtime.log.causalChain(reduced.eventSeq))

        val next = f.readyToRefresh(10_000L, shelf(coins = 19_700, visual = 87))
        f.perform(next, 10_200L)
        assertEquals(600, f.module.shopRefreshTransaction.pending?.expectedFee)
        // A late OCR result from the first request cannot poison the current quote.
        assertWait(f.refresh(refreshDialog(10_100L, fee = 300), 11_800L), "未结算")
        f.refresh(refreshDialog(11_900L, fee = 600), 11_900L).expectAction(SHOP_CONFIRM_REFRESH)
    }

    @Test fun wrongFeeAndUnexpectedDebitFenceLaterConfirmationsEvenWhenStockIsMissing() {
        for (wrongFee in listOf(true, false)) {
            val f = Fixture(area = 5)
            f.perform(f.readyToRefresh(1_000L), 1_200L)
            val permit = f.refresh(refreshDialog(3_000L), 3_000L).permitToken!!
            val evidence = if (wrongFee) refreshDialog(3_100L, 600) else
                shelf(coins = 19_400).let { it.copy(shopObservation = it.shopObservation!!.copy(layoutReady = false)) }
            val code = if (wrongFee) "refresh_fee_mismatch" else "refresh_debit_mismatch"
            assertEquals(code, f.refresh(evidence, 3_100L).decisionEvent?.reasonCode)
            assertFalse(permit.isCurrent(3_100L))
            assertNull(f.refresh(refreshDialog(3_200L), 3_200L).tapPlan)
            val stopped = f.refresh(frame(UNKNOWN), 9_200L)
            assertStopped(stopped, "预期300")
            assertEquals(code, stopped.decisionEvent?.reasonCode)
            assertEquals(0, f.module.refreshesUsedInVisit)
        }
    }

    @Test fun repeatedMatchingFramesCannotCancelQueuedConfirmationAndMissingModalCannotConfirm() {
        val f = Fixture(area = 5)
        f.perform(f.readyToRefresh(1_000L), 1_200L)
        assertNull(f.refresh(refreshDialog(3_000L).copy(nodeMoveConfirmation = null), 3_000L).tapPlan)
        assertNull(f.refresh(refreshDialog(3_001L), 3_000L).tapPlan)
        assertNull(f.refresh(refreshDialog(1_500L), 3_100L).tapPlan)
        assertNull(f.refresh(refreshDialog(3_250L), 3_200L).tapPlan)
        val confirmed = f.refresh(refreshDialog(3_300L), 3_300L).expectAction(SHOP_CONFIRM_REFRESH)
        val dispatch = f.dispatch(confirmed, 3_300L)
        val repeated = f.refresh(refreshDialog(3_400L), 3_400L)
        assertNull(repeated.tapPlan)
        assertTrue(confirmed.permitToken!!.isCurrent(3_400L))
        f.execute(confirmed, 3_500L, dispatch)
        repeat(50) { assertNull(f.refresh(refreshDialog(3_600L + it), 3_600L + it).tapPlan) }
        assertEquals(3_500L, f.module.shopRefreshTransaction.pending?.confirmedAt)
        assertEquals("refresh_confirmed_unverified", f.refresh(frame(UNKNOWN), 11_500L).decisionEvent?.reasonCode)
    }

    @Test fun refreshConfirmationRejectsSessionPopupsEvenWithMatchingFeeAndButton() {
        val f = Fixture(area = 5)
        f.perform(f.readyToRefresh(1_000L), 1_200L)
        var at = 3_000L
        for (modal in listOf(primaryModal, fallbackModal())) {
            val permit = f.refresh(modal.copy(shopRefreshDialog = refreshDialog(at).shopRefreshDialog), at).permitToken!!
            for (scores in listOf(mapOf(EntryAnchorId.SESSION_DATE_CHANGE_TITLE to 0.72),
                mapOf(EntryAnchorId.SESSION_ERROR_TITLE to 0.91, EntryAnchorId.SESSION_RETURN_TITLE to 0.88))) {
                at += 100
                val conflict = modal.copy(observation = modal.observation.copy(anchorScores = LabyrinthAnchorScores(scores)),
                    shopRefreshDialog = refreshDialog(at).shopRefreshDialog)
                assertNull(f.refresh(conflict, at).tapPlan)
                assertFalse(permit.isCurrent(at))
            }
            at += 100
        }
    }

    @Test fun exactTimeoutAndAnchorOnlyExitClassificationRespectFreshFeeAndButton() {
        for (elapsed in listOf(1_800L, 7_999L, 8_000L, 8_001L)) {
            val f = Fixture(area = 5)
            f.perform(f.readyToRefresh(1_000L), 1_200L)
            val at = 1_200L + elapsed
            val shared = frame(SHOP_EXIT_CONFIRMATION, anchors = mapOf(EntryAnchorId.SHOP_EXIT_CONFIRM_BUTTON to ANCHOR))
                .copy(shopRefreshDialog = refreshDialog(at).shopRefreshDialog)
            val outcome = f.refresh(shared, at)
            if (elapsed < 8_000L) {
                outcome.expectAction(SHOP_CONFIRM_REFRESH)
                assertTrue(outcome.validThroughMillis in at..9_199L)
            } else {
                assertStopped(outcome, "刷新确认超时")
                assertEquals("refresh_unconfirmed_timeout", outcome.decisionEvent?.reasonCode)
            }
        }
    }

    @Test fun obscuredShelfAndConflictingPurchaseDialogsDoNotIssueTaps() {
        val f = Fixture()
        val shared = refreshDialog(1_000L)
        val obscured = shop(imprintItem()).copy(nodeMoveConfirmation = shared.nodeMoveConfirmation)
        assertNull(f.plan(obscured, 1_000L).tapPlan)
        f.perform(f.plan(shop(imprintItem()), 1_200L).expectAction(SHOP_BUY_IMPRINT), 1_200L)
        assertNull(f.plan(confirmation(relic("wrong")), 1_300L).tapPlan)
        assertNull(f.plan(confirmation(null).copy(shopRefreshDialog = shared.shopRefreshDialog), 1_400L).tapPlan)
        f.perform(f.plan(confirmation(null), 1_500L).expectAction(SHOP_CONFIRM_IMPRINT), 1_500L)
        assertNull(f.plan(confirmation(null), 3_500L).tapPlan)
        val exit = LabyrinthShopRefreshDialog(LabyrinthShopRefreshDialogKind.EXIT, confirmed = true, isDateChangePrompt = true)
        assertNull(f.plan(frame(SHOP_EXIT_CONFIRMATION).copy(shopRefreshDialog = exit), 4_000L).tapPlan)
    }

    @Test fun exitConfirmationChecksSharedDialogBeforeIssuingOrKeepingAPermit() {
        val f = Fixture()
        val shared = refreshDialog(1000L).copy(observation = frame(SHOP_EXIT_CONFIRMATION).observation)
        assertNull(f.module.shopRefreshTransaction.pending)
        val confirmedExit = shared.copy(
            shopRefreshDialog = LabyrinthShopRefreshDialog(LabyrinthShopRefreshDialogKind.EXIT, confirmed = true),
        )
        val permit = requireNotNull(f.plan(confirmedExit, 1000).expectAction(SHOP_CONFIRM_EXIT).permitToken)
        assertWait(f.plan(shared, 1001), "刷新确认弹窗保持人工控制")
        assertFalse(permit.isCurrent(1001))
        assertWait(f.plan(shared.copy(shopRefreshDialog = LabyrinthShopRefreshDialog()), 1002), "等待识别")
        assertWait(f.plan(shared.copy(shopRefreshDialog = null), 1003), "等待识别")
        assertWait(f.plan(shared.copy(shopRefreshDialog = LabyrinthShopRefreshDialog(LabyrinthShopRefreshDialogKind.EXIT, confirmed = false)), 1004), "等待识别")
        assertWait(f.plan(shared.copy(shopRefreshDialog = LabyrinthShopRefreshDialog(LabyrinthShopRefreshDialogKind.EXIT, confirmed = true, isErrorPrompt = true)), 1005), "等待识别")
        // Missing dual-button detection still requires confirmed EXIT OCR before tapping confirm.
        assertWait(f.plan(frame(SHOP_EXIT_CONFIRMATION), 1006), "等待识别")
        f.plan(
            frame(SHOP_EXIT_CONFIRMATION).copy(
                shopRefreshDialog = LabyrinthShopRefreshDialog(LabyrinthShopRefreshDialogKind.EXIT, confirmed = true),
            ),
            1007,
        ).expectAction(SHOP_CONFIRM_EXIT)
    }

    @Test fun genericStaleAndWrongFeeDialogsRevokeConfirmationAndExitStopsTheVisit() {
        val f = Fixture(area = 5)
        val refresh = f.readyToRefresh(1_000L)
        // The permit cannot transfer a financial baseline to a different frame.
        assertNull(f.module.recordActionDispatched(SHOP_REFRESH, 1_201L, actionKey = refresh.actionKey,
            permitToken = refresh.permitToken))
        f.perform(f.plan(shelf(), 1_300L).expectAction(SHOP_REFRESH), 1_300L)
        val valid = f.refresh(refreshDialog(2_900L), 2_900L).expectAction(SHOP_CONFIRM_REFRESH)
        assertNull(f.module.recordActionDispatched(SHOP_CONFIRM_REFRESH, 2_900L, actionKey = valid.actionKey,
            permitToken = valid.permitToken, dialog = null))
        assertFalse(requireNotNull(valid.permitToken).isCurrent(2_900L))
        for (dialog in listOf(null, LabyrinthShopRefreshDialog(),
                LabyrinthShopRefreshDialog(LabyrinthShopRefreshDialogKind.REFRESH, 300, false, capturedAtMillis = 3_000L),
                LabyrinthShopRefreshDialog(LabyrinthShopRefreshDialogKind.REFRESH, 300, true, capturedAtMillis = 1_300L),
                LabyrinthShopRefreshDialog(LabyrinthShopRefreshDialogKind.REFRESH, 600, true, capturedAtMillis = 3_000L))) {
            assertWait(f.refresh(refreshDialog(3_000L).copy(shopRefreshDialog = dialog), 3_000L), "未结算")
        }
        val exit = refreshDialog(3_100L, kind = LabyrinthShopRefreshDialogKind.EXIT)
        val stopped = f.plan(exit.copy(observation = frame(SHOP_EXIT_CONFIRMATION).observation), 3_100L)
        assertStopped(stopped, "检测到退出确认")
        assertEquals(0, f.module.refreshesUsedInVisit)
        assertNull(f.module.shopRefreshTransaction.pending?.confirmedAt)
        assertEquals(LabyrinthShopRefreshPhase.REQUESTED, f.module.shopRefreshTransaction.pending?.phase)
    }

    @Test fun unchangedStockCancelsButAnUnexplainedBalanceKeepsTheUnresolvedReceipt() {
        for (unchanged in listOf(true, false)) {
            val f = Fixture(area = 5)
            f.completePurchase(relic("before-refresh"), 1_000L)
            f.perform(f.readyToRefresh(3_000L), 3_200L)
            val confirm = f.refresh(refreshDialog(5_000L), 5_000L).expectAction(SHOP_CONFIRM_REFRESH)
            val stock = if (unchanged) shelf() else shelf(coins = 19_699)
            assertWait(f.refresh(stock, 5_100L), "未结算")
            assertFalse(requireNotNull(confirm.permitToken).isCurrent(5_100L))
            val stopped = f.refresh(stock, 11_201L)
            if (unchanged) {
                assertStopped(stopped, "刷新已取消或未扣费")
                assertEquals(LabyrinthShopRefreshOutcome.CANCELLED, stopped.refreshOutcome)
                assertNull(f.module.shopRefreshTransaction.pending)
                assertEquals(Long.MIN_VALUE, f.module.plannedRefreshStartedAt)
            } else {
                assertStopped(stopped, "刷新结果无法核实")
                assertEquals(LabyrinthShopRefreshOutcome.UNRESOLVED, stopped.refreshOutcome)
                assertEquals(3_200L, f.module.shopRefreshTransaction.pending?.requestedAt)
                assertEquals(19_699, f.module.shopRefreshTransaction.pending?.observedCoins)
                assertNull(f.module.recordActionExecuted(SHOP_REFRESH, 11_300L))
            }
            assertEquals(1, f.module.relicPurchasesThisCycle)
            assertEquals(0, f.module.refreshesUsedInVisit)
            assertTrue(f.runtime.log.filter(kind = K.STATE_REDUCED, reasonCode = "refresh_committed").isEmpty())
        }
    }

    @Test fun pauseRevokesPlansButRetainsAnExecutedRefreshForLateBalanceReconciliation() {
        val f = Fixture(area = 5)
        val refresh = f.readyToRefresh(1_000L)
        val dispatched = f.dispatch(refresh, 1_200L)
        f.module.resetShopScrollState(capturedAfter = 1_201L)
        assertFalse(requireNotNull(refresh.permitToken).isCurrent(1_201L))
        // The backend can return Executed after pause revoked its planning permit.
        assertNotNull(f.module.recordActionExecuted(SHOP_REFRESH, 1_210L, cause = dispatched))
        f.module.resetShopScrollState(capturedAfter = 10_000L)
        val paid = refreshedShelf(coins = 19_700)
        val first = f.refresh(paid, 10_100L)
        assertEquals(LabyrinthShopRefreshOutcome.UNRESOLVED, first.refreshOutcome)
        assertWait(first, "未结算")
        assertEquals(0, f.module.refreshesUsedInVisit)
        assertEquals(LabyrinthShopRefreshOutcome.COMMITTED, f.refresh(paid, 10_200L).refreshOutcome)
        assertEquals(1, f.module.refreshesUsedInVisit)
    }

    @Test fun sameGoodsAfterPaymentGetOneReadOnlyRetryAndRemainProtected() {
        val f = Fixture(area = 5)
        f.perform(f.readyToRefresh(1000), 1200)
        f.perform(f.refresh(refreshDialog(3000), 3000).expectAction(SHOP_CONFIRM_REFRESH), 3000)
        val paid = shelf(coins = 19700, visual = 89)
        assertWait(f.refresh(paid, 3400), "未结算")
        val retry = f.refresh(paid, 11100)
        assertTrue(retry.rereadRefreshStock)
        assertNull(retry.tapPlan)
        assertWait(f.refresh(refreshDialog(12000), 12000), "未结算")
        assertWait(f.plan(paid, 13000), "未结算")
        assertWait(f.refresh(paid, 19200), "未结算")
        val unresolved = f.refresh(paid, 31100)
        assertStopped(unresolved, "同货")
        assertFalse(unresolved.rereadRefreshStock)
        assertTrue(f.module.refreshOwnsWallet())
        assertEquals(0, f.module.refreshesUsedInVisit)
        assertNull(f.plan(shelf(), 31500).tapPlan)
        assertNull(f.plan(shelf(), 31600).tapPlan)
        assertTrue(f.module.refreshOwnsWallet())
    }

    @Test fun lateNativeReceiptAfterPauseIsSavedWithoutReopeningAuthorization() {
        val f = Fixture(area = 5)
        f.perform(f.readyToRefresh(1000), 1200)
        val plan = f.refresh(refreshDialog(3000), 3000).expectAction(SHOP_CONFIRM_REFRESH)
        val dispatched = f.dispatch(plan, 3000)
        f.module.resetShopScrollState(3100)
        val tx = f.module.shopRefreshTransaction
        tx.resumeObservation(3200)
        f.execute(plan, 3300, dispatched)
        assertEquals(3300L, tx.checkpoint()?.confirmedAt)
        assertEquals(LabyrinthShopRefreshPhase.UNRESOLVED, tx.pending?.phase)
        assertNull(f.refresh(refreshDialog(5000), 5000).tapPlan)
        assertEquals("refresh_confirmed_unverified", f.refresh(frame(UNKNOWN), 11200).decisionEvent?.reasonCode)
    }

    @Test fun oneExpiredPaidFrameCannotHoldAnUnresolvedVisitOpen() {
        val f = Fixture(area = 5)
        f.perform(f.readyToRefresh(1_000L), 1_200L)
        val paid = refreshedShelf(coins = 19_700)
        assertWait(f.refresh(paid, 10_000L), "未结算")
        val stopped = f.module.handleRefreshConfirmation(paid, 13_001L, nowMillis = 13_001L, capturedAt = 10_000L)
        assertStopped(requireNotNull(stopped), "刷新结果无法核实")
        assertEquals(0, f.module.refreshesUsedInVisit)
    }

    @Test fun onlyFullCardsCanContributeIdentityOrAnActionableTarget() {
        val f = Fixture()
        val item = relicItem(relic("cropped"))
        for (visibility in LabyrinthShopItemVisibility.entries.filter { it != LabyrinthShopItemVisibility.FULL }) {
            val clipped = shop(item.copy(visibility = visibility))
            f.plan(clipped, 1_000L).expectAction(SHOP_CLOSE)
            f.plan(clipped, 1_100L).expectAction(SHOP_CLOSE)
        }
        assertWait(f.plan(shop(item), 1_200L), "复核待购买遗物身份")
        val buy = f.plan(shop(item), 1_300L).expectAction(SHOP_BUY_RELIC)
        f.plan(shop(item.copy(visibility = LabyrinthShopItemVisibility.PARTIAL)), 1_400L).expectAction(SHOP_CLOSE)
        assertFalse(requireNotNull(buy.permitToken).isCurrent(1_400L))
    }

    @Test fun aWalletReadingMustBeConfirmedAndTheCoinDeadlinePrecedesTheScan() {
        for (area in 3..5) {
            val f = Fixture(area)
            val unconfirmed = shelf(coins = 20_000, confirmed = false)
            assertWait(f.plan(unconfirmed, 1_000L), "等待金币识别")
            assertNull(f.module.observedAlphaCoin)
            assertWait(f.plan(unconfirmed, 30_999L), "等待金币识别")
            assertStopped(f.plan(unconfirmed, 31_000L), "商店金币超过30秒")
        }
        val f = Fixture(area = 4)
        val unread = shelf(relicItem(relic("partial")).copy(visibility = LabyrinthShopItemVisibility.PARTIAL),
            coins = 8_000, confirmed = false)
        assertWait(f.plan(unread, 1_000L), "等待金币识别")
        f.plan(unread, 1_100L, coins = 8_000).expectAction(SHOP_CLOSE)
        assertEquals(8_000, f.module.observedAlphaCoin)
        // A previous confirmed balance is not evidence on the next capture.
        assertWait(f.plan(unread, 1_200L), "等待金币识别")
        val confirmed = unread.copy(shopObservation = requireNotNull(unread.shopObservation).copy(coinBalanceConfirmed = true))
        f.plan(confirmed, 1_300L).expectAction(SHOP_CLOSE)
    }

    @Test fun overlayAndPermitRequireTheSameRefreshBaselineEvenWhenEarlyRefreshIsEnabled() {
        val policy = LabyrinthShopPolicy(finalArea = 1)
        val f = Fixture(policy = policy)
        val goods = Array(3) { imprintItem().copy(slotId = "imprint-$it") }
        for (stock in listOf(shelf(*goods, confirmed = false), shelf(*goods, coins = 299), shelf(*goods, visual = 0L))) {
            val displayed = f.module.currentShopDecision(stock, policy, 1, emptyList(), emptyMap())
            assertTrue(displayed is LabyrinthShopDecision.Wait)
            assertWait(f.plan(stock, 1_000L), (displayed as LabyrinthShopDecision.Wait).reason)
        }
        val ready = shelf(*goods)
        assertTrue(f.module.currentShopDecision(ready, policy, 1, emptyList(), emptyMap()) is LabyrinthShopDecision.Refresh)
        f.plan(ready, 1_100L).expectAction(SHOP_REFRESH)
    }

    @Test fun refreshButtonHysteresisControlsBothPlanningAndDispatchUntilStockChanges() {
        val policy = LabyrinthShopPolicy(finalArea = 1)
        val f = Fixture(policy = policy)
        val frame = shelf(*Array(3) { imprintItem().copy(slotId = "offer-$it") })
        fun stock(score: Double) = frame.copy(shopObservation = frame.shopObservation!!.copy(refreshButtonEnabledEvidence = score))
        fun enabled(score: Double) = f.module.currentShopDecision(stock(score), policy, 1, emptyList(), emptyMap()) is LabyrinthShopDecision.Refresh

        assertTrue(enabled(0.50))
        for (score in listOf(0.49, 0.51, 0.45)) assertTrue(enabled(score))
        assertFalse(enabled(0.449))
        for (score in listOf(0.49, 0.51, 0.55)) assertFalse(enabled(score))
        assertTrue(enabled(0.551))
        f.module.onPurchaseCompacted(100)
        assertFalse(enabled(0.49))
        f.module.onEnterShopNode()
        assertTrue(enabled(0.50))
        f.perform(f.plan(stock(0.49), 1_000).expectAction(SHOP_REFRESH), 1_000)
        val paid = shelf(relicItem(relic("22002")), coins = 19_700, visual = 99)
        f.refresh(paid, 1_100)
        assertEquals(LabyrinthShopRefreshOutcome.COMMITTED, f.refresh(paid, 1_200).refreshOutcome)
        assertFalse(enabled(0.49))
    }

    @Test fun aThumbLessShelfRequiresBothProvenBoundariesBeforeRefreshAndSettlesOnce() {
        val f = Fixture(5)
        val stock = shelf().let { it.copy(shopObservation = it.shopObservation!!.copy(viewport = null)) }
        val scan = f.module.shopScan
        var at = 1000L
        var plan = f.plan(stock, at)
        repeat(16) {
            if (plan.tapPlan == null) {
                val swipe = plan.scanStep as? LabyrinthShopScanController.Step.Swipe
                if (swipe != null) {
                    val id = scan.submitSwipe(swipe.up, stock.shopObservation!!, at)
                    assertTrue(scan.swipeExecuted(id, at))
                    at += LabyrinthShopScanController.SETTLE_MILLIS
                }
                plan = f.plan(stock, ++at)
            }
        }
        val view = requireNotNull(stock.shopObservation)
        assertTrue(scan.complete && scan.atTop(view) && scan.atBottom(view))
        f.perform(plan.expectAction(SHOP_REFRESH), at)
        val saved = requireNotNull(f.module.shopRefreshTransaction.checkpoint())
        f.module.onEnterShopNode()
        f.module.shopRefreshTransaction.restore(saved, ++at)
        assertFalse(scan.complete)
        val paid = refreshedShelf(19_700).let { it.copy(shopObservation = it.shopObservation!!.copy(viewport = null)) }
        assertEquals(LabyrinthShopRefreshOutcome.WAIT, f.refresh(paid, ++at).refreshOutcome)
        assertEquals(LabyrinthShopRefreshOutcome.COMMITTED, f.refresh(paid, ++at).refreshOutcome)
        assertEquals(1, f.module.refreshesUsedInVisit)
    }

    @Test fun unreadOrMovingStockRevokesATapAndCannotAuthorizeARefresh() {
        val f = Fixture(area = 5)
        val imprint = imprintItem().copy(choiceRoleImprint = false)
        val ready = shelf(imprint)
        assertWait(f.plan(ready, 1_000L), "画面稳定")
        val buy = f.plan(ready, 1_100L).expectAction(SHOP_BUY_IMPRINT)
        val moving = shelf(imprint, visual = 99)
        assertWait(f.plan(moving, 1_200L), "画面稳定")
        assertFalse(requireNotNull(buy.permitToken).isCurrent(1_200L))
        val unread = shelf(imprint.copy(status = LabyrinthShopItemStatus.UNKNOWN), visual = 99)
        assertWait(f.plan(unread, 1_300L), "等待本页可见商品")
        val align = f.plan(unread, 3_000L)
        assertTrue(align.scanStep is LabyrinthShopScanController.Step.Reposition)
        assertNull(align.permitToken)
        assertStopped(f.plan(unread, 24_000L), "未完成覆盖")
        assertFalse(f.module.shopScan.complete)
    }

    @Test fun completedShopClosesWhenTheTopRowCannotProvideRefreshEvidence() {
        val context = LabyrinthRunPlanningContext(true, 5, 3, emptyList(), 1, false, false, emptySet(),
            emptyMap(), 9050, passEstimator = null, cacheFingerprint = "skipped-top", cursorBlockId = 30601,
            remainingGraph = listOf(LabyrinthMapNode(3, 6, 1, 30601, LabyrinthNodeTypes.SHOP, null, emptyList(), true)).toPlanningRouteGraph(),
            regularShopShelfModel = ShopShelfModel(listOf(1.0 to listOf(ShopItem("new", ShopItemKind.RELIC_1STAR, 1800)))))
        val policy = LabyrinthShopPolicy(finalArea = 3, planningInputs = { context to emptySet() })
        val unknown = relicItem(relic("22002")).copy(kind = LabyrinthShopItemKind.UNKNOWN,
            categoryState = LabyrinthShopCategoryState.EXHAUSTED)
        val expensive = unknown.copy(categoryState = LabyrinthShopCategoryState.READY, observedPrice = 9999)
        for (unidentified in listOf(unknown, expensive, unknown.copy(status = LabyrinthShopItemStatus.UNCONFIRMED,
            categoryState = LabyrinthShopCategoryState.READING))) {
            val stock = shelf(unidentified, coins = 9050)
            assertTrue(policy.decide(3, listOf(unidentified), emptyList(), refreshAvailable = true,
                planningContext = context) is LabyrinthShopDecision.Refresh)
            val policies = if (unidentified == expensive) listOf(policy) else listOf(policy, LabyrinthShopPolicy(finalArea = 3))
            for (visitPolicy in policies) {
                val f = Fixture(3, visitPolicy)
                assertNull(f.plan(stock, 1000).permitToken)
                assertNull(f.plan(stock, 1100).permitToken)
                f.plan(stock, 1200).expectAction(SHOP_CLOSE)
            }
        }
    }

    @Test fun finalOfferCheckUsesBothDiscountsAndBoundsAnUnconfirmedNewPrice() {
        val context = LabyrinthRunPlanningContext(true, 5, 5, emptyList(), 1, false, false, emptySet(),
            emptyMap(), 780, passEstimator = null, cacheFingerprint = "discount", enhanceNodeIds = setOf(21))
        val policy = LabyrinthShopPolicy(refreshEnabled = false, planningInputs = { context to emptySet() })
        val f = Fixture(5, policy)
        val acquired = listOf(LabyrinthObservedRelic("40003", "", "", "", "", 1.0, 0, 0))
        val item = imprintItem().copy(choiceRoleImprint = false)
        val frame = shelf(item, coins = 780)
        repeat(2) { f.plan(frame, 1000L + it, acquired = acquired) }
        f.plan(frame, 1002L, acquired = acquired).expectAction(SHOP_BUY_IMPRINT)
        val oldDecision = requireNotNull(f.module.displayedDecision(frame))
        val poorer = shelf(item, coins = 779)
        f.plan(poorer, 1100L, acquired = acquired).expectAction(SHOP_CLOSE)
        // Replay a stale Buy at the planner boundary. The domain must independently check today's wallet.
        val cache = policy.javaClass.getDeclaredField("lastWholeShelf").apply { isAccessible = true }
        cache.set(policy, (cache.get(policy) as Pair<*, *>).first to oldDecision)
        assertEquals("shop_offer_unconfirmed", f.plan(poorer, 1101L, acquired = acquired).decisionEvent?.reasonCode)
        assertEquals("shop_read_timeout", f.plan(poorer, 22_000L, acquired = acquired).decisionEvent?.reasonCode)
    }

    @Test fun wholeShelfDecisionUsesFreshWalletWithoutSchedulingModelWork() = runBlocking(LabyrinthFourThreadRuntime.controlDispatcher) {
        val ctx = LabyrinthRunPlanningContext(true, 5, 5, emptyList(), 1, false, false,
            emptySet(), emptyMap(), 2500, passEstimator = BattlePassEstimator { _, _ -> error("shop estimate") },
            cacheFingerprint = "sync")
        val slot = LabyrinthBalancedPlanningSlot<List<Any?>, LabyrinthShopDecision>(this, { 1000L }, {})
        val policy = LabyrinthShopPolicy(refreshEnabled = false, planningInputs = { ctx to emptySet() })
        policy.planningSlot = slot
        val f = Fixture(5, policy)
        val item = imprintItem().copy(choiceRoleImprint = false)
        val frame = shelf(item, coins = 2500)
        repeat(2) { assertNull(f.plan(frame, 1000L + it).permitToken) }
        f.plan(frame, 1002).expectAction(SHOP_BUY_IMPRINT)
        assertNull(f.plan(frame, 1003, capturedAt = 1002).permitToken)
        f.plan(shelf(item, coins = 1199), 1004).expectAction(SHOP_CLOSE)
        assertNull(policy.requestedPlanningKey)
        assertEquals(0L, slot.submittedCount)
    }

    @Test fun invalidShopScoreConfigurationStopsBeforeGrantingAPermit() {
        val ctx = LabyrinthRunPlanningContext(true, 99, 5, emptyList(), 1, false, false,
            emptySet(), emptyMap(), 2500, passEstimator = null, cacheFingerprint = "")
        val f = Fixture(5, LabyrinthShopPolicy(planningInputs = { ctx to emptySet() }))
        assertStopped(f.plan(shelf(imprintItem()), 1000L), "99")
    }

    @Test fun areaTwoMetersModelCallsOnTheWorkerAndFallsBackToTheCurrentRuleOffer() = runBlocking(LabyrinthFourThreadRuntime.controlDispatcher) {
        var now = 1000L
        val slot = LabyrinthBalancedPlanningSlot<List<Any?>, LabyrinthShopDecision>(this, { now }, {})
        var calls = 0
        val exams = (1..9).map { BattleExam(it, 2, isBoss = true) }
        val context = LabyrinthRunPlanningContext(true, 5, 2, exams, 0, false, false,
            emptySet(), emptyMap(), 5000, passEstimator = BattlePassEstimator { _, _ ->
                check(!LabyrinthFourThreadRuntime.isControlThread())
                calls++
                PassEstimate(0.9, 1.0)
            }, cacheFingerprint = "area2")
        val policy = LabyrinthShopPolicy(planningInputs = { context to emptySet() }).also { it.planningSlot = slot }
        val fixture = Fixture(2, policy)
        val item = relicItem(relic("22001"))
        val stock = shelf(item)
        assertEquals("shop_planning", fixture.plan(stock, now).decisionEvent?.reasonCode)
        assertEquals(20_000, policy.requestedPlanningKey?.filterIsInstance<LabyrinthRunPlanningContext>()?.single()?.alphaRupee)
        withTimeout(2_000) { while (slot.busy) yield() }
        assertEquals(24, calls)
        assertTrue(slot.lastFailureMessage.orEmpty().contains("25 > 24"))
        assertWait(fixture.plan(stock, now), "新商店画面")
        val moved = item.copy(buyButtonRect = BUTTON.copy(left = BUTTON.left + 4), titleEvidenceId = 1001)
        val freshFrame = shelf(moved)
        val buy = fixture.plan(freshFrame, ++now).expectAction(SHOP_BUY_RELIC)
        assertEquals(moved.buyButtonRect, buy.tapPlan?.rect)
        assertEquals("规则", fixture.module.displayedDecision(freshFrame)?.planningSource)
        assertEquals(1L, slot.submittedCount)
        assertEquals(24, calls)
    }

    @Test fun areaTwoFallsBackAtThreeSecondsWhileItsModelIsStillRunning() = runBlocking(LabyrinthFourThreadRuntime.controlDispatcher) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var now = 1000L
        val slot = LabyrinthBalancedPlanningSlot<List<Any?>, LabyrinthShopDecision>(this, { now }, {}, { now * 1_000_000 })
        val context = LabyrinthRunPlanningContext(true, 5, 2, listOf(BattleExam(17, 2, isBoss = true)), 0,
            false, false, emptySet(), emptyMap(), 5000, passEstimator = BattlePassEstimator { _, _ ->
                check(!LabyrinthFourThreadRuntime.isControlThread())
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                PassEstimate(0.9, 1.0)
            }, cacheFingerprint = "area2-timeout")
        val policy = LabyrinthShopPolicy(planningInputs = { context to emptySet() }).also { it.planningSlot = slot }
        val fixture = Fixture(2, policy)
        val stock = shelf(relicItem(relic("22001")))
        try {
            assertNull(fixture.plan(stock, now).tapPlan)
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            now = 3999
            assertFalse(slot.hasReady)
            assertEquals("shop_planning", fixture.plan(stock, now).decisionEvent?.reasonCode)
            now++
            assertWait(fixture.plan(stock, now), "新商店画面")
            assertTrue(slot.busy)
            assertEquals(now, slot.readyAt)
            fixture.plan(stock, ++now).expectAction(SHOP_BUY_RELIC)
            assertEquals("规则", fixture.module.displayedDecision(stock)?.planningSource)
            assertEquals(1L, slot.submittedCount)
        } finally {
            release.countDown()
            withTimeout(2_000) { while (slot.busy) yield() }
        }
    }

    @Test fun globalShopMergesOverlappingRowsAndBuysTheVisibleBottomOffer() {
        val context = com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthRunPlanningContext(
            true, 5, 5, emptyList(), 1, false, false, emptySet(), emptyMap(), 1800,
            passEstimator = null, cacheFingerprint = "viewport-test",
        )
        val f = Fixture(5, LabyrinthShopPolicy(refreshEnabled = false, planningInputs = { context to emptySet() }))
        fun row(label: String, y: Int, target: Boolean = false) = (0..2).map { col ->
            val rect = EntryPixelRect(300 + col * 200, y, 100, 50)
            val item = if (target && col == 1) relicItem(relic("22001")).copy(observedPrice = 1800)
            else imprintItem().copy(roleImprintLabel = "攻击型职能印记", choiceRoleImprint = false)
            item.copy(slotId = "$label-$col", screenRect = rect, buyButtonRect = rect)
        }
        fun stock(items: List<LabyrinthShopItemMatch>, top: Boolean, visual: Long) =
            shelf(*items.toTypedArray(), coins = 1800, visual = visual).let { frame ->
                frame.copy(shopObservation = requireNotNull(frame.shopObservation).copy(rowPitchPixels = 100,
                    viewport = LabyrinthShopViewport(top, !top, if (top) 0 else 1000, if (top) 0.0 else 100.0)))
            }
        val topRow = row("top", 200).toMutableList()
        topRow[1] = topRow[1].copy(kind = LabyrinthShopItemKind.UNKNOWN, roleImprintLabel = null,
            categoryState = LabyrinthShopCategoryState.EXHAUSTED, categoryAttempt = 3)
        val top = stock(topRow + row("overlap-as-bottom", 300), true, 101)
        val bottom = stock(row("overlap-as-top", 200) + row("low", 300, target = true), false, 102)
        val unread = bottom.copy(shopObservation = requireNotNull(bottom.shopObservation).let { shop ->
            shop.copy(items = shop.items.map { it.copy(categoryState = LabyrinthShopCategoryState.READING) })
        })
        fun swipe(from: LabyrinthEntryFrameResult, outcome: ShopPlanOutcome, up: Boolean, at: Long) {
            assertNull(outcome.permitToken)
            assertEquals(LabyrinthShopScanController.Step.Swipe(up), outcome.scanStep)
            val id = f.module.shopScan.submitSwipe(up, requireNotNull(from.shopObservation), at)
            assertTrue(f.module.shopScan.swipeExecuted(id, at))
        }
        assertNull(f.plan(top, 1000).permitToken)
        swipe(top, f.plan(top, 1100), true, 1100)
        assertNull(f.plan(unread, 1900).permitToken)
        assertNull(f.plan(unread, 2000).permitToken)
        assertFalse(f.module.shopScan.complete)
        assertTrue(f.module.shopScan.wholeShelfItems(requireNotNull(top.shopObservation)).isEmpty())
        assertNull(f.plan(bottom, 2100).permitToken)
        val purchase = f.plan(bottom, 2200).expectAction(SHOP_BUY_RELIC)
        val keys = f.module.shopScan.wholeShelfItems().map { it.offerKey }.toSet()
        assertEquals(9, keys.size)
        assertEquals(9, f.module.shopScan.wholeShelfItems(requireNotNull(bottom.shopObservation)).size)
        assertTrue(f.module.shopScan.wholeShelfItems(requireNotNull(top.shopObservation)).isEmpty())
        assertEquals(7, f.module.shopScan.wholeShelfItems().count { it.roleImprintLabel == "攻击型职能印记" })
        assertEquals(row("low", 300, target = true)[1].buyButtonRect, purchase.tapPlan?.rect)
        f.module.shopScan.purchased(4100)
        assertTrue(f.module.shopScan.wholeShelfItems().isEmpty())
        assertNull(f.plan(bottom, 4800).permitToken)
        // A fresh layout has fresh logical identities even if a prior subset of goods recurs.
        f.module.resetShopScrollState(4900)
        assertNull(f.plan(top, 5000).permitToken)
        assertNull(f.plan(top, 5100).permitToken)
        assertTrue(f.module.shopScan.wholeShelfItems().none { it.offerKey in keys })
    }

    @Test fun bottomCanCloseImmediatelyButRefreshAndAnOffscreenPurchaseNeedTheVerifiedTop() {
        val graph = listOf(LabyrinthMapNode(5, 7, 1, 50701, LabyrinthNodeTypes.SHOP, null, emptyList(), true))
            .toPlanningRouteGraph()
        val ctx = LabyrinthRunPlanningContext(true, 5, 5, emptyList(), 1, false, false, emptySet(),
            emptyMap(), 3000, passEstimator = null, cacheFingerprint = "", cursorBlockId = 50701, remainingGraph = graph)
        fun page(top: Boolean, buy: Boolean): LabyrinthEntryFrameResult {
            val stock = (0..2).map { col ->
                val rect = EntryPixelRect(400 + col * 240, 300, 120, 60)
                imprintItem().copy(slotId = "slot-$col", screenRect = rect, buyButtonRect = rect,
                    choiceRoleImprint = false, status = if (top && buy && col == 1) LabyrinthShopItemStatus.AVAILABLE
                        else LabyrinthShopItemStatus.DISABLED)
            }
            val frame = shelf(*stock.toTypedArray(), coins = 3000, visual = if (top) 71 else 72)
            return frame.copy(shopObservation = frame.shopObservation!!.copy(rowPitchPixels = 200,
                viewport = LabyrinthShopViewport(top, !top, if (top) 0 else 1000, if (top) 0.0 else 200.0)))
        }
        for (action in listOf(SHOP_CLOSE, SHOP_REFRESH, SHOP_BUY_IMPRINT)) {
            val policy = LabyrinthShopPolicy(refreshEnabled = action == SHOP_REFRESH, planningInputs = { ctx to emptySet() })
            val f = Fixture(5, policy)
            val top = page(true, action == SHOP_BUY_IMPRINT)
            val bottom = page(false, false)
            fun swipe(frame: LabyrinthEntryFrameResult, at: Long, up: Boolean) {
                val plan = f.plan(frame, at)
                assertEquals(LabyrinthShopScanController.Step.Swipe(up), plan.scanStep)
                assertNull(plan.permitToken)
                val scan = f.module.shopScan
                assertTrue(scan.swipeExecuted(scan.submitSwipe(up, frame.shopObservation!!, at), at))
            }
            assertNull(f.plan(top, 1000).permitToken)
            swipe(top, 1100, true)
            assertNull(f.plan(bottom, 2000).permitToken)
            assertNull(f.plan(bottom, 2100).permitToken)
            assertTrue(f.module.shopScan.complete)
            if (action == SHOP_CLOSE) f.plan(bottom, 2200).expectAction(SHOP_CLOSE)
            else {
                swipe(bottom, 2200, false)
                assertNull(f.plan(top, 3100).permitToken)
                f.plan(top, 3200).expectAction(action)
            }
        }
    }

    @Test fun twoRowShopMergesDisjointFullRowsAndReacquiresTheBottomImprint() {
        for (height in listOf(1080, 720)) checkDisjointShelf(area = 3, height = height)
    }

    @Test fun threeRowShopRequiresTheMiddleRowBeforeReacquiringTheBottomImprint() {
        checkDisjointShelf(area = 4, height = 1080)
        checkDisjointShelf(area = 5, height = 1080, jumpToBottom = true)
    }

    @Test fun missingThumbLocatesDisjointRowsFromGoodsPixelsBeforeIssuingAPurchasePermit() {
        checkDisjointShelf(area = 4, height = 720, noThumb = true)
    }

    private fun checkDisjointShelf(area: Int, height: Int, jumpToBottom: Boolean = false, noThumb: Boolean = false) {
        fun pixels(path: String): PixelImage {
            val image = ImageIO.read(File(path))
            return PixelImage(image.width, image.height, image.getRGB(0, 0, image.width, image.height, null, 0, image.width))
        }
        val capture = pixels("src/test/resources/shop/live_shop_20260909.jpg")
        val recognizer = LabyrinthShopRecognizer(pixels("src/main/resources/assets/resource-packs/cn-bilibili/vision/shop/shop_buy_button.png"))
        val rowCount = if (area == 3) 2 else 3
        val bottomOffset = 108 + (rowCount - 2) * 381
        val width = height * 16 / 9

        // Repeat the photographed card row at its measured spacing and move the thumb on its
        // measured rail. Only the resolved merchandise identities, prices and wallet are supplied.
        fun stock(scroll: Int, jitter: Int = 0): LabyrinthEntryFrameResult {
            val frame = capture.copy(pixels = capture.pixels.copyOf())
            for (y in 204 until 870) {
                val sourceY = 204 + (y - 204 + scroll + jitter) % 381
                val start = sourceY * WIDTH + 80
                capture.pixels.copyInto(frame.pixels, y * WIDTH + 80, start, start + 1720)
                // Give the middle row different artwork; button placement and row pitch stay identical.
                if (noThumb && (y - 204 + scroll + jitter) / 381 == 1 && sourceY in 230..470)
                    frame.pixels.reverse(y * WIDTH + 80, y * WIDTH + 1800)
            }
            val thumbHeight = (623 * 666.0 / (666 + bottomOffset)).roundToInt()
            val thumbTop = 227 + (scroll * thumbHeight / 666.0).roundToInt()
            for (y in 227..849) {
                val color = if (!noThumb && y in thumbTop until thumbTop + thumbHeight) 0xff437bd8 else 0xff8f9399
                frame.pixels.fill(color.toInt(), y * WIDTH + 1820, y * WIDTH + 1840)
            }
            val observed = recognizer.recognize(PixelImageScaler.scale(frame, width, height))
            assertTrue(observed.layoutReady)
            assertEquals(381 * height / 1080, observed.rowPitchPixels)
            assertEquals(3, observed.availableItemCount)
            val bottom = scroll == bottomOffset
            if (noThumb) assertNull(observed.viewport) else assertEquals(bottom, observed.viewport?.atBottom)
            if (bottom) {
                assertTrue(observed.items.take(3).all { it.visibility == LabyrinthShopItemVisibility.PARTIAL })
                assertTrue(observed.items.drop(3).all { it.visibility == LabyrinthShopItemVisibility.FULL })
                if (!noThumb) assertEquals(bottomOffset * height / 1080.0, requireNotNull(observed.viewport?.scrollOffsetPixels), 4.0)
            }
            val items = observed.items.mapIndexed { index, item ->
                when {
                    !item.purchasable -> item
                    bottom -> item.copy(kind = LabyrinthShopItemKind.ROLE_IMPRINT, categoryState = LabyrinthShopCategoryState.READY,
                        roleImprintLabel = "攻击型职能印记", observedPrice = if (index == 4) 1200 else 2800)
                    else -> item.copy(kind = LabyrinthShopItemKind.RELIC, categoryState = LabyrinthShopCategoryState.READY,
                        relicMatch = relic(if (scroll == 0) "21005" else "22001"), observedPrice = 2800)
                }
            }
            return shop().copy(frameWidth = width, frameHeight = height, shopObservation = observed.copy(
                items = items, coinBalance = 1800, coinBalanceConfirmed = true))
        }
        val top = stock(0)
        val bottom = stock(bottomOffset)
        val context = LabyrinthRunPlanningContext(true, 5, area, emptyList(), 1, false, false,
            emptySet(), emptyMap(), 1800, passEstimator = null, cacheFingerprint = "disjoint-shelf")
        val f = Fixture(area, LabyrinthShopPolicy(refreshEnabled = false, planningInputs = { context to emptySet() }))
        val scan = f.module.shopScan
        var now = 1000L
        fun stable(frame: LabyrinthEntryFrameResult): ShopPlanOutcome {
            assertNull(f.plan(frame, ++now).permitToken)
            now += 100
            return f.plan(frame, now)
        }
        fun move(
            from: LabyrinthEntryFrameResult,
            plan: ShopPlanOutcome,
            up: Boolean,
            align: Boolean = false,
            ratio: Float = LabyrinthShopScanController.DEFAULT_REPOSITION_RATIO,
        ) {
            assertNull(plan.permitToken)
            val expected = if (align) LabyrinthShopScanController.Step.Reposition(up, ratio) else LabyrinthShopScanController.Step.Swipe(up)
            assertEquals(plan.waitReason, expected, plan.scanStep)
            val id = scan.submitSwipe(up, requireNotNull(from.shopObservation), now, alignment = align)
            assertTrue(scan.swipeExecuted(id, now))
            if (noThumb) assertWait(f.plan(bottom, now + 700), "独立采集帧")
            now += 800
        }
        if (noThumb) repeat(2) { move(top, stable(top), up = false) }
        move(top, stable(top), up = true)
        if (rowCount == 3) {
            if (jumpToBottom) move(bottom, stable(bottom), up = false, align = true,
                ratio = LabyrinthShopScanController.SKIPPED_ROW_REPOSITION_RATIO)
            val middle = stock(381)
            move(middle, stable(middle), up = true)
        }
        if (noThumb) repeat(2) { move(bottom, stable(bottom), up = true) }
        assertNull(stable(bottom).permitToken)
        assertEquals(LabyrinthShopScanController.Phase.COMPLETE, scan.phase)
        assertEquals(rowCount * 3, scan.wholeShelfItems().map { it.offerKey }.distinct().size)
        val buy = f.plan(bottom, ++now).expectAction(SHOP_BUY_IMPRINT)
        val target = requireNotNull(bottom.shopObservation).items[4].buyButtonRect
        assertEquals(target, buy.tapPlan?.rect)
    }

    @Test fun manualPurchaseDialogsRevokePreviousShopPermits() {
        val f = Fixture()
        val close = f.plan(shop(), 1_000L).expectAction(SHOP_CLOSE)
        assertWait(f.plan(confirmation(relic("manual")), 1_100L), "保持人工控制")
        assertFalse(requireNotNull(close.permitToken).isCurrent(1_100L))
        assertNull(f.module.capturePermit(requireNotNull(close.actionKey), 1_100L))

        val otherClose = f.plan(shop(), 1_200L).expectAction(SHOP_CLOSE)
        assertWait(f.plan(frame(SHOP_PURCHASE_COMPLETE), 1_300L), "人工购买完成")
        assertFalse(requireNotNull(otherClose.permitToken).isCurrent(1_300L))
        assertEquals(0, f.module.relicPurchasesThisCycle)
    }

    @Test fun purchaseSurvivesAnUnknownFrameAndCancelsOnlyAfterTheDialogGrace() {
        val f = Fixture()
        val relic = relic("cancelled")
        f.perform(f.planBuy(relic, 1_000L), 1_100L)
        val transition = f.plan(frame(UNKNOWN), 1_200L)
        assertFalse(transition.handled)
        assertEquals("cancelled", f.module.plannedPurchaseRelicId)
        assertWait(f.plan(confirmation(relic), 1_300L), "正在复读")
        assertWait(f.plan(shop(), 1_400L), "等待购买结果稳定")
        assertWait(f.plan(shop(), 3_399L), "等待购买结果稳定")
        assertEquals(2, f.module.shopConfirmClosedFrames)
        assertEquals(1_400L, f.module.shopConfirmClosedAt)
        f.plan(shop(), 3_400L).expectAction(SHOP_CLOSE)
        assertEquals(listOf("cancelled"), f.cancelled.filterNotNull())
        assertNull(f.module.plannedPurchaseRelicId)
        assertEquals(0, f.module.shopConfirmClosedFrames)

        val expired = relic("expired")
        f.perform(f.planBuy(expired, 4_000L), 4_100L)
        assertStopped(f.plan(confirmation(expired), 12_101L), "购买确认已超时")
        assertNull(f.module.plannedPurchaseRelicId)
        assertEquals(listOf("cancelled", "expired"), f.cancelled.filterNotNull())
    }

    @Test fun executedRelicAndImprintConfirmationsAllowFiveSecondsForALateCompletion() {
        for (imprint in listOf(false, true)) {
            val f = Fixture()
            val relic = relic("late")
            if (imprint) {
                f.perform(f.plan(shop(imprintItem()), 1_000).expectAction(SHOP_BUY_IMPRINT), 1_000)
                f.perform(f.plan(confirmation(null), 1_300).expectAction(SHOP_CONFIRM_IMPRINT), 1_300)
            } else {
                f.perform(f.planBuy(relic, 1_000), 1_100)
                f.plan(confirmation(relic), 1_200)
                f.perform(f.plan(confirmation(relic), 1_300).expectAction(SHOP_CONFIRM_RELIC), 1_300)
            }
            f.plan(shop(), 1_400)
            assertNull(f.plan(shop(), 6_399).tapPlan)
            if (imprint) f.plan(frame(SHOP_PURCHASE_COMPLETE), 6_400).expectAction(SHOP_CLOSE_PURCHASE_COMPLETE)
            else f.plan(shop(), 6_400).expectAction(SHOP_CLOSE)
        }
    }

    @Test fun permitTracksTheLatestDecisionAndExpiresOrRevokesWhenItsKeyChanges() {
        val f = Fixture()
        val initial = f.plan(shop(), 1_000L, coins = 4_200, scroll = 2).expectAction(SHOP_CLOSE)
        assertEquals(4_200, f.module.observedAlphaCoin)
        assertEquals(2, f.module.scrollStage)
        val latest = f.plan(shop(), 1_050L).expectAction(SHOP_CLOSE)
        assertEquals(initial.tapPlan, latest.tapPlan)
        assertNull(f.module.observedAlphaCoin)
        assertNull(f.module.scrollStage)
        val dispatch = f.dispatch(latest, 1_050L)
        val receipt = f.execute(latest, 1_060L, dispatch)
        val chain = f.runtime.log.causalChain(receipt.eventSeq)
        assertEquals(listOf(K.SESSION_LIFECYCLE, K.STATE_REDUCED, K.FRAME_OBSERVED, K.EVENT_RULE_EVALUATED,
            K.EVENT_DECISION_PROPOSED, K.PERMIT_ISSUED, K.ACTION_DISPATCHED, K.ACTION_RECEIPT_OBSERVED),
            chain.map { it.kind })
        assertEquals(latest.decisionEvent, chain[4])
        val frameEvent = chain[2]
        assertEquals(1_050L, (frameEvent.payload as FrameObservedPayload).capturedAtMillis)
        assertTrue(receipt in f.runtime.log.descendants(frameEvent.eventSeq))
        assertEquals(K.PERMIT_REVOKED, f.runtime.log.descendants(receipt.eventSeq).single().kind)

        val first = f.plan(shop(), 2_000L).expectAction(SHOP_CLOSE)
        val moved = shop().copy(anchorMatches = mapOf(
            EntryAnchorId.SHOP_CLOSE to EntryAnchorMatch(0.9, EntryPixelRect(100, 100, 30, 20)),
        ))
        val second = f.plan(moved, 2_100L).expectAction(SHOP_CLOSE)
        val firstKey = requireNotNull(first.actionKey)
        val secondKey = requireNotNull(second.actionKey)
        assertFalse(requireNotNull(first.permitToken).isCurrent(2_100L))
        assertNull(f.module.capturePermit(firstKey, 2_100L))
        assertNull(f.module.capturePermit(secondKey.copy(sessionId = "old-session"), 2_100L))
        assertNull(f.module.recordActionDispatched(SHOP_CLOSE, 2_100L, actionKey = firstKey))
        assertNotNull(f.module.capturePermit(secondKey, 3_300L))
        assertNull(f.module.capturePermit(secondKey, 3_301L))
        assertNull(f.module.recordActionExecuted(SHOP_CLOSE, 3_301L, actionKey = secondKey))
        assertEquals("permit_expired", f.runtime.log.filter(kind = K.PERMIT_REVOKED).last().reasonCode)
    }

    @Test fun enteringAnotherShopKeepsFocusAndSessionResetClearsAllShopState() {
        val f = Fixture(area = 5)
        repeat(3) { f.completePurchase(relic("before-reset-$it"), 1_000L + it * 2_000L) }
        assertEquals(ACCELERATION, f.module.focusMark)
        assertEquals(3, f.module.relicPurchasesThisCycle)
        val oldPermit = f.readyToRefresh(7_000L)
        f.perform(oldPermit, 7_200L)
        val oldConfirm = f.refresh(refreshDialog(8_700L), 8_700L).expectAction(SHOP_CONFIRM_REFRESH)
        assertNotNull(f.module.shopRefreshTransaction.pending)
        assertTrue(f.module.shopScan.complete)
        f.module.onEnterShopNode(area = 5, timestampMillis = 8_750L)
        assertEquals(ACCELERATION, f.module.focusMark)
        assertEquals(0, f.module.relicPurchasesThisCycle)
        assertFalse(requireNotNull(oldConfirm.permitToken).isCurrent(8_750L))
        assertNull(f.module.shopRefreshTransaction.pending)
        assertFalse(f.module.shopScan.complete)
        assertNull(f.module.scrollStage)
        assertNull(f.module.observedAlphaCoin)

        assertNull(f.module.recordActionExecuted(SHOP_REFRESH, 9_000L))
        f.perform(f.readyToRefresh(9_000L), 9_200L)
        assertEquals(0, f.module.refreshesUsedInVisit)
        val confirm = f.refresh(refreshDialog(10_700L), 10_700L).expectAction(SHOP_CONFIRM_REFRESH)
        f.perform(confirm, 10_700L)
        val paid = refreshedShelf(coins = 19_700)
        f.refresh(paid, 11_400L)
        f.refresh(paid, 11_500L)
        assertEquals(1, f.module.refreshesUsedInVisit)
        f.completePurchase(relic("after-refresh"), 11_600L)
        f.area = 1
        val pending = f.plan(shop(imprintItem()), 12_100L, coins = 1_820, scroll = 1).expectAction(SHOP_BUY_IMPRINT)
        f.perform(pending, 12_100L)
        f.perform(f.plan(confirmation(null), 12_200L).expectAction(SHOP_CONFIRM_IMPRINT), 12_200L)
        val outstanding = f.plan(frame(SHOP_PURCHASE_COMPLETE), 12_300L).expectAction(SHOP_CLOSE_PURCHASE_COMPLETE)
        assertFalse(f.module.choiceImprintRolePending)
        assertEquals(1, f.module.relicPurchasesThisCycle)
        assertEquals(1, f.module.refreshesUsedInVisit)
        assertEquals(ACCELERATION, f.module.focusMark)
        f.runtime.resetSession("next-shop-run")
        assertFalse(requireNotNull(outstanding.permitToken).isCurrent(12_300L))
        assertNull(f.module.capturePermit(requireNotNull(outstanding.actionKey), 12_300L))
        assertEquals("session_reset", f.runtime.log.filter(kind = K.PERMIT_REVOKED).last().reasonCode)
        assertEquals(0, f.module.relicPurchasesThisCycle)
        assertEquals(0, f.module.refreshesUsedInVisit)
        assertNull(f.module.plannedPurchaseRelicId)
        assertNull(f.module.plannedRoleImprintLabel)
        assertNull(f.module.pendingPurchaseRelic)
        assertFalse(f.module.plannedPurchaseCounted)
        assertFalse(f.module.choiceImprintRolePending)
        assertEquals(Long.MIN_VALUE, f.module.plannedPurchaseStartedAt)
        assertEquals(Long.MIN_VALUE, f.module.plannedRefreshStartedAt)
        assertEquals(Long.MIN_VALUE, f.module.plannedRefreshConfirmedAt)
        assertEquals(Long.MIN_VALUE, f.module.imprintRewardConfirmedAt)
        assertEquals(LabyrinthShopDialogState.NONE, f.module.lastShopDialogState)
        assertEquals(0, f.module.shopConfirmClosedFrames)
        assertEquals(Long.MIN_VALUE, f.module.shopConfirmClosedAt)
        assertNull(f.module.lastObservedPage)
        assertNull(f.module.focusMark)
        assertNull(f.module.observedAlphaCoin)
        assertNull(f.module.scrollStage)
        assertEquals(listOf(K.SESSION_LIFECYCLE), f.runtime.log.byTraceId("next-shop-run").map { it.kind })
    }

    @Test fun resetSessionClearsPendingRefreshAndPreparedNavigation() {
        val f = Fixture(area = 5)
        f.perform(f.readyToRefresh(1_000L), 1_200L)
        val confirm = f.refresh(refreshDialog(3_000L), 3_000L).expectAction(SHOP_CONFIRM_REFRESH)
        val visit = f.module.visitProgress()
        assertEquals(1_200L, visit.refreshStartedAt)
        f.runtime.resetSession("next")
        assertNull(f.module.shopRefreshTransaction.pending)
        assertFalse(f.module.shopScan.complete)
        assertNull(f.module.scrollStage)
        assertFalse(requireNotNull(confirm.permitToken).isCurrent(3_000L))
        assertNull(f.module.handleRefreshConfirmation(refreshDialog(3_100L), 3_100L))
        f.module.restoreVisit(visit)
        assertEquals(20_000, f.module.shopRefreshTransaction.pending?.coinsBefore)
        assertEquals(0, f.module.refreshesUsedInVisit)
        assertFalse(requireNotNull(confirm.permitToken).isCurrent(3_100L))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun resumedAreaFourShopRestoresAreaFourAndLedgerFromAreaFiveStartCursor() = runTest {
        val area4Shop = LabyrinthNodeJson(4, 8, 1, 40801L, LabyrinthNodeTypes.SHOP, null, listOf(50101L), true)
        val area5Start = LabyrinthNodeJson(5, 1, 1, 50101L, LabyrinthNodeTypes.START, null, listOf(50201L), false)
        val route = LabyrinthRouteJson(1, 1, 2, 1, false, false, "fixture", emptyList(), emptyList(),
            listOf(area4Shop, area5Start), allNodes = listOf(area4Shop, area5Start), currentBlockId = area5Start.blockId)

        fun buildSession(): Pair<LabyrinthEntryRecognitionSession, suspend (LabyrinthEntryFrameResult) -> Unit> {
            val manager = AutomationSessionManager()
            var now = 1_000L
            val session = LabyrinthEntryRecognitionSession(manager, captureActive = { true },
                processorFactory = { { error("replay supplies observations") } }, actionScope = this, clock = { now },
                routeLoader = { route }, routeExecutionGate = { LabyrinthExecutionGateResult.Allowed(route, "offline") },
                nodeTemplateLoader = { NodeTemplateSet(emptyMap()) },
                actionExecutor = SessionBoundActionExecutor(manager) { AutomationBackendResult.Completed })
            val process = session.javaClass.declaredMethods.single {
                it.name.startsWith("processFrameResult-") && it.parameterCount == 6
            }.apply { isAccessible = true }
            return session to { result ->
                now += 2_000L
                suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                    try {
                        process.invoke(session, requireNotNull(session.state.value.sessionId).value, result,
                            WIDTH, HEIGHT, now, continuation)
                    } catch (failure: InvocationTargetException) { throw failure.targetException }
                }
                runCurrent()
            }
        }

        val (shopSession, feedShop) = buildSession()
        try {
            assertTrue(shopSession.startAutomation(1L) is LabyrinthEntryRecognitionStartResult.Started)
            shopSession.javaClass.getDeclaredField("entryPhaseComplete").apply { isAccessible = true }.setBoolean(shopSession, true)
            runCurrent()
            shopSession.javaClass.getDeclaredField("ledgerNode").apply { isAccessible = true }
                .set(shopSession, area5Start.toLabyrinthMapNode())
            val ledger = shopSession.javaClass.getDeclaredField("alphaRupeeLedger").apply { isAccessible = true }
                .get(shopSession) as LabyrinthAlphaRupeeLedger
            ledger.onShopRefreshCommitted(300, 13_330, 500L, blockId = area4Shop.blockId)
            val frame = shelf(coins = 13_330).let {
                it.copy(shopObservation = requireNotNull(it.shopObservation).copy(viewport = LabyrinthShopViewport(true, false, 0)))
            }
            feedShop(frame)
            val areaField = shopSession.javaClass.getDeclaredField("activeNodeArea").apply { isAccessible = true }
            val typeField = shopSession.javaClass.getDeclaredField("activeNodeType").apply { isAccessible = true }
            val shopBlockField = shopSession.javaClass.getDeclaredField("activeShopBlockId").apply { isAccessible = true }
            assertEquals(4, areaField.get(shopSession))
            assertEquals(LabyrinthNodeTypes.SHOP, typeField.get(shopSession))
            assertEquals(40801L, shopBlockField.get(shopSession))
            assertEquals(600, shopSession.kernelBundle.shop.shopRefreshTransaction.quote()?.expectedFee)
            assertTrue(ledger.entries.any { it.blockId == 40801L && it.balanceAfter == 13_330 })
            assertTrue(ledger.entries.any { it.blockId == 40801L && it.shelf.isNotEmpty() })
            assertTrue(ledger.entries.none { it.blockId == 50101L })
            // Exiting the resumed Area 4 shop back to Area 5 map clears 40801 rather than 50101.
            feedShop(frame(NODE_SELECTION))
            assertTrue(ledger.entries.any { it.blockId == 40801L && it.kind.name == "BLOCK_CLEARED" })
            assertTrue(ledger.entries.none { it.blockId == 50101L && it.kind.name == "BLOCK_CLEARED" })
        } finally {
            shopSession.stop()
        }

        // Reopening on Area 5 NODE_SELECTION after already leaving Area 4 Shop must NOT falsely restore Area 4 Shop.
        val (mapSession, feedMap) = buildSession()
        try {
            assertTrue(mapSession.startAutomation(1L) is LabyrinthEntryRecognitionStartResult.Started)
            mapSession.javaClass.getDeclaredField("entryPhaseComplete").apply { isAccessible = true }.setBoolean(mapSession, true)
            runCurrent()
            feedMap(frame(NODE_SELECTION))
            val areaField = mapSession.javaClass.getDeclaredField("activeNodeArea").apply { isAccessible = true }
            val typeField = mapSession.javaClass.getDeclaredField("activeNodeType").apply { isAccessible = true }
            assertNull(areaField.get(mapSession))
            assertNull(typeField.get(mapSession))
        } finally {
            mapSession.stop()
        }
    }

    @Test fun resumedShopSessionScansBothEndsAndReconcilesPaymentAcrossPause() = exerciseShopResume(false)

    @Test fun paidRefreshSurvivesStopAndReopensOnTheSameRunWithoutRepeatingInput() = exerciseShopResume(true)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun exerciseShopResume(restart: Boolean) = runTest {
        val directory = if (restart) java.nio.file.Files.createTempDirectory("shop-receipt").toFile() else null
        val node = LabyrinthNodeJson(5, 1, 1, 50101L, LabyrinthNodeTypes.SHOP, null, emptyList(), false)
        val route = LabyrinthRouteJson(1, 1, 1, 1, false, false, "fixture", emptyList(), emptyList(),
            listOf(node), allNodes = listOf(node), currentBlockId = node.blockId)
        val manager = AutomationSessionManager()
        var now = 1_000L
        val inputs = mutableListOf<AutomationAction>()
        val session = LabyrinthEntryRecognitionSession(manager, captureActive = { true },
            processorFactory = { { error("replay supplies shop observations") } }, actionScope = this, clock = { now },
            journalDirectoryProvider = { directory },
            routeLoader = { route }, routeExecutionGate = { LabyrinthExecutionGateResult.Allowed(route, "offline") },
            nodeTemplateLoader = { NodeTemplateSet(emptyMap()) },
            actionExecutor = SessionBoundActionExecutor(manager) { inputs += it; AutomationBackendResult.Completed })
        val process = session.javaClass.declaredMethods.single {
            it.name.startsWith("processFrameResult-") && it.parameterCount == 6
        }.apply { isAccessible = true }
        suspend fun feed(result: LabyrinthEntryFrameResult, advance: Long = 2_000L) {
            now += advance
            suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                try {
                    process.invoke(session, requireNotNull(session.state.value.sessionId).value, result,
                        WIDTH, HEIGHT, now, continuation)
                } catch (failure: InvocationTargetException) { throw failure.targetException }
            }
            runCurrent()
        }
        val stock = shelf()
        val top = stock.copy(shopObservation = requireNotNull(stock.shopObservation).copy(viewport = LabyrinthShopViewport(true, false, 0)))
        val bottom = stock.copy(shopObservation = requireNotNull(stock.shopObservation).copy(viewport = LabyrinthShopViewport(false, true, 1000),
            visualFingerprint = 82L))
        val runtime = session.kernelRuntime
        try {
            assertTrue(session.startAutomation(1L) is LabyrinthEntryRecognitionStartResult.Started)
            session.javaClass.getDeclaredField("entryPhaseComplete").apply { isAccessible = true }.setBoolean(session, true)
            runCurrent()
            val startVersion = session.shopEvidenceVersion
            repeat(3) { feed(top) }
            val up = inputs.single() as AutomationAction.Swipe
            assertTrue(up.start.y > up.end.y)
            assertEquals(startVersion + 1, session.shopEvidenceVersion)
            val frames = session.state.value.frameCount
            feed(top, LabyrinthShopScanController.SETTLE_MILLIS)
            assertEquals(frames, session.state.value.frameCount)
            repeat(3) { feed(bottom) }
            val down = inputs.last() as AutomationAction.Swipe
            assertTrue(down.start.y < down.end.y)
            assertEquals(2, inputs.size)
            repeat(2) { feed(top) }
            assertEquals(3, inputs.size)
            assertEquals(SHOP_REFRESH.name, (runtime.log.filter(KernelDomain.SHOP, K.ACTION_RECEIPT_OBSERVED).last().payload as ActionReceiptPayload).choiceId)
            feed(refreshDialog(now + 2_000L).copy(shopRefreshDialog = null))
            assertEquals(3, inputs.size)
            feed(refreshDialog(now + 2_000L))
            val confirm = runtime.log.filter(KernelDomain.SHOP, K.ACTION_RECEIPT_OBSERVED).last()
            assertEquals(SHOP_CONFIRM_REFRESH.name, (confirm.payload as ActionReceiptPayload).choiceId)
            if (restart) {
                val unchanged = shelf(coins = 19_700, visual = 89)
                feed(unchanged)
                val version = session.shopEvidenceVersion
                feed(unchanged, 7000)
                assertEquals(version + 1, session.shopEvidenceVersion)
                assertTrue(session.isShopRefreshPending())
                assertEquals(4, inputs.size)
                session.stop()
                now += 340_000
                assertTrue(session.startAutomation(1L) is LabyrinthEntryRecognitionStartResult.Started)
                runCurrent()
                feed(unchanged)
                assertTrue(session.isShopRefreshPending())
                feed(refreshDialog(now + 2000))
                assertEquals(4, inputs.size)
            } else {
                assertTrue(session.setPaused(true))
                now += 9_000L
                assertTrue(session.setPaused(false))
            }
            val paid = shelf(imprintItem().copy(roleImprintLabel = "全体选择印记", choiceRoleImprint = true),
                coins = 19_700, visual = 90)
            feed(paid, 100L)
            assertTrue(runtime.log.filter(reasonCode = "refresh_committed").isEmpty())
            feed(paid, 100L)
            val commit = runtime.log.filter(KernelDomain.SHOP, K.STATE_REDUCED, reasonCode = "refresh_committed").single()
            if (!restart) assertTrue(confirm in runtime.log.causalChain(commit.eventSeq))
            assertEquals("1", (commit.payload as StateReducedPayload).detail["refreshesUsedInVisit"])
            assertEquals(4, inputs.size)
            assertEquals(if (restart) 0 else 4, session.state.value.actionCount)
            assertEquals(19_700, session.state.value.alphaRupeeBalance)

            repeat(6) { if (inputs.size == 4) feed(paid) }
            assertEquals(session.state.value.message, 5, inputs.size)
            assertEquals(600, session.kernelBundle.shop.shopRefreshTransaction.pending?.expectedFee)
            assertEquals(SHOP_REFRESH.name,
                (runtime.log.filter(KernelDomain.SHOP, K.ACTION_RECEIPT_OBSERVED).last().payload as ActionReceiptPayload).choiceId)
            assertTrue(session.setPaused(true))
            now += 9_000L
            assertTrue(session.setPaused(false))
            // A manually confirmed second payment must settle from the pending receipt.
            val secondPayment = shelf(imprintItem().copy(status = LabyrinthShopItemStatus.DISABLED,
                roleImprintLabel = "治疗型职能印记", choiceRoleImprint = false), coins = 19_100, visual = 91)
            feed(secondPayment, 100L)
            assertEquals(19_700, session.state.value.alphaRupeeBalance)
            feed(secondPayment, 100L)
            assertEquals(19_100, session.state.value.alphaRupeeBalance)
            assertEquals(2, runtime.log.filter(KernelDomain.SHOP, K.STATE_REDUCED, reasonCode = "refresh_committed").size)
            val ledger = session.javaClass.getDeclaredField("alphaRupeeLedger").apply { isAccessible = true }
                .get(session) as com.landosol.toolbox.labyrinth.LabyrinthAlphaRupeeLedger
            val debits = ledger.entries.filter {
                it.kind == com.landosol.toolbox.labyrinth.LedgerKind.REFRESH
            }
            assertEquals(listOf(-300, -600), debits.map { it.goldDelta })
            assertEquals(listOf(19_700, 19_100), debits.map { it.balanceAfter })
            assertEquals(1, ledger.entries.count {
                it.kind == com.landosol.toolbox.labyrinth.LedgerKind.BALANCE && it.balanceAfter == 19_100
            })
            repeat(6) { feed(secondPayment) }
            assertEquals(2, runtime.log.filter(KernelDomain.SHOP, K.STATE_REDUCED, reasonCode = "refresh_committed").size)
            assertEquals(2, runtime.log.filter(KernelDomain.SHOP, K.ACTION_RECEIPT_OBSERVED).count {
                (it.payload as ActionReceiptPayload).choiceId == SHOP_REFRESH.name
            })
            assertEquals(19_100, session.state.value.alphaRupeeBalance)
            assertTrue(ledger.entries.none { it.pendingRefresh != null })
        } finally { session.stop(); directory?.deleteRecursively() }
    }

    @Test fun sessionResetClearsIdentityEvidenceWhenTheNextSessionStartsOnTheSamePage() {
        val f = Fixture()
        val stock = shop(relicItem(relic("same-visible-relic")))
        assertWait(f.plan(stock, 1_000L), "复核待购买遗物身份")
        f.runtime.resetSession("new-shop-run")
        assertWait(f.plan(stock, 1_100L), "复核待购买遗物身份")
        f.plan(stock, 1_200L).expectAction(SHOP_BUY_RELIC)
    }

    @Test fun legacyMultiPageShopCompletesPriorityPassesBeforeLowerTierGoods() {
        fun page(vararg items: LabyrinthShopItemMatch, top: Boolean, coins: Int, visual: Long) =
            shelf(*items, coins = coins, visual = visual).let { frame ->
                frame.copy(shopObservation = requireNotNull(frame.shopObservation).copy(
                    viewport = LabyrinthShopViewport(atTop = top, atBottom = !top, position = if (top) 0 else 1000),
                ))
            }
        fun swipe(f: Fixture, from: LabyrinthEntryFrameResult, outcome: ShopPlanOutcome, up: Boolean, at: Long) {
            assertNull(outcome.permitToken)
            assertEquals(LabyrinthShopScanController.Step.Swipe(up), outcome.scanStep)
            val id = f.module.shopScan.submitSwipe(up, requireNotNull(from.shopObservation), at)
            assertTrue(f.module.shopScan.swipeExecuted(id, at))
        }

        // Area 5 Round 3 (2 refreshes used): Row 1 ★2 relic must not be bought before Row 2 random imprint.
        val area5 = Fixture(area = 5)
        area5.module.restoreVisit(
            ShopVisitProgress(
                purchases = 0, refreshes = 2, purchaseId = null, imprint = null,
                purchaseStartedAt = Long.MIN_VALUE, purchaseCounted = false, choiceImprintPending = false,
                refreshStartedAt = Long.MIN_VALUE, refreshConfirmedAt = Long.MIN_VALUE, focus = null,
                closedFrames = 0, closedAt = Long.MIN_VALUE,
            ),
        )
        val star2Relic = relic("star2-top")
        val randomImprint = imprintItem().copy(roleImprintLabel = "攻击型职能印记", choiceRoleImprint = false)
        val top5 = page(relicItem(star2Relic), top = true, coins = 2_000, visual = 101L)
        val bottom5 = page(randomImprint, top = false, coins = 2_000, visual = 102L)
        // Pass 0 (PRIORITY): scans Row 1 -> Row 2 -> Row 1 without buying ★2 or random imprint early.
        assertWait(area5.plan(top5, 1_000L), "画面稳定")
        swipe(area5, top5, area5.plan(top5, 1_100L), up = true, at = 1_100L)
        assertWait(area5.plan(bottom5, 1_900L), "画面稳定")
        assertWait(area5.plan(bottom5, 2_000L), "底部可见商品")
        swipe(area5, bottom5, area5.plan(bottom5, 2_100L), up = false, at = 2_100L)
        assertWait(area5.plan(top5, 2_900L), "画面稳定")
        // Pass 0 ends at top -> advances to Pass 1 (SECONDARY) and swipes down to Row 2's random imprint.
        swipe(area5, top5, area5.plan(top5, 3_000L), up = true, at = 3_000L)
        assertWait(area5.plan(bottom5, 3_800L), "画面稳定")
        val buyImprint = area5.plan(bottom5, 3_900L).expectAction(SHOP_BUY_IMPRINT)
        area5.perform(buyImprint, 3_900L)
        area5.perform(area5.plan(confirmation(null), 4_000L).expectAction(SHOP_CONFIRM_IMPRINT), 4_000L)
        area5.perform(area5.plan(frame(SHOP_PURCHASE_COMPLETE), 4_100L).expectAction(SHOP_CLOSE_PURCHASE_COMPLETE), 4_100L)
        // Row 2 sold out -> returns to Row 1 -> advances to CLEARANCE and buys Row 1 ★2 relic.
        val bottomSold = page(top = false, coins = 1_220, visual = 103L)
        val topAfter = page(relicItem(star2Relic), top = true, coins = 1_220, visual = 104L)
        assertWait(area5.plan(bottomSold, 4_900L), "画面稳定")
        assertWait(area5.plan(bottomSold, 5_000L), "底部可见商品")
        swipe(area5, bottomSold, area5.plan(bottomSold, 5_100L), up = false, at = 5_100L)
        assertWait(area5.plan(topAfter, 5_900L), "画面稳定")
        area5.plan(topAfter, 6_000L).expectAction(SHOP_BUY_RELIC)

        // Area 3 Round 0: Row 1 random imprint must not be bought before Row 2 ★1 relic.
        val area3 = Fixture(area = 3)
        val star1Relic = relic("star1-bottom").copy(rarity = 1)
        val top3 = page(randomImprint, top = true, coins = 10_000, visual = 201L)
        val bottom3 = page(relicItem(star1Relic), top = false, coins = 10_000, visual = 202L)
        assertWait(area3.plan(top3, 1_000L), "画面稳定")
        swipe(area3, top3, area3.plan(top3, 1_100L), up = true, at = 1_100L)
        assertWait(area3.plan(bottom3, 1_900L), "画面稳定")
        area3.plan(bottom3, 2_000L).expectAction(SHOP_BUY_RELIC)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun transientForegroundRejectionDuringShopScanRetriesWithoutStopping() = runTest {
        val node = LabyrinthNodeJson(5, 1, 1, 50101L, LabyrinthNodeTypes.SHOP, null, emptyList(), false)
        val route = LabyrinthRouteJson(1, 1, 1, 1, false, false, "fixture", emptyList(), emptyList(),
            listOf(node), allNodes = listOf(node), currentBlockId = node.blockId)
        val manager = AutomationSessionManager()
        var now = 1_000L
        var rejectedOnce = false
        val releaseSwipe = CompletableDeferred<Unit>()
        var firstSwipePermit: (() -> Boolean)? = null
        val inputs = mutableListOf<AutomationAction>()
        val session = LabyrinthEntryRecognitionSession(manager, captureActive = { true },
            processorFactory = { { error("replay supplies shop observations") } }, actionScope = this, clock = { now },
            routeLoader = { route }, routeExecutionGate = { LabyrinthExecutionGateResult.Allowed(route, "offline") },
            nodeTemplateLoader = { NodeTemplateSet(emptyMap()) },
            actionExecutor = SessionBoundActionExecutor(manager, object : AutomationActionBackend {
                override suspend fun executeGuarded(action: AutomationAction, permit: () -> Boolean): AutomationBackendResult {
                    if (action is AutomationAction.Swipe && firstSwipePermit == null) {
                        firstSwipePermit = permit
                        releaseSwipe.await()
                    }
                    return super.executeGuarded(action, permit)
                }

                override suspend fun execute(action: AutomationAction): AutomationBackendResult {
                    if (!rejectedOnce) {
                        rejectedOnce = true
                        return AutomationBackendResult.Rejected(GAME_NOT_FOREGROUND_REASON)
                    }
                    inputs += action
                    return AutomationBackendResult.Completed
                }
            }))
        val process = session.javaClass.declaredMethods.single {
            it.name.startsWith("processFrameResult-") && it.parameterCount == 6
        }.apply { isAccessible = true }
        suspend fun feed(result: LabyrinthEntryFrameResult, advance: Long = 2_000L) {
            now += advance
            suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                try {
                    process.invoke(session, requireNotNull(session.state.value.sessionId).value, result,
                        WIDTH, HEIGHT, now, continuation)
                } catch (failure: InvocationTargetException) { throw failure.targetException }
            }
            runCurrent()
        }
        val stock = shelf()
        val top = stock.copy(shopObservation = requireNotNull(stock.shopObservation).copy(viewport = LabyrinthShopViewport(true, false, 0)))
        val bottom = stock.copy(shopObservation = requireNotNull(stock.shopObservation).copy(viewport = LabyrinthShopViewport(false, true, 1000),
            visualFingerprint = 82L))
        val runtime = session.kernelRuntime
        try {
            assertTrue(session.startAutomation(1L) is LabyrinthEntryRecognitionStartResult.Started)
            session.javaClass.getDeclaredField("entryPhaseComplete").apply { isAccessible = true }.setBoolean(session, true)
            runCurrent()

            repeat(3) { feed(top) }
            val permit = requireNotNull(firstSwipePermit)
            assertTrue(permit())
            feed(frame(CHARACTER_JOINED), advance = 100L)
            assertFalse(permit())
            releaseSwipe.complete(Unit)
            runCurrent()
            assertFalse(rejectedOnce)
            assertEquals(0, session.state.value.actionCount)

            // The next swipe reaches the foreground guard, which rejects it once.
            repeat(4) { if (!rejectedOnce) feed(top) }
            assertTrue(rejectedOnce)
            assertTrue(inputs.isEmpty())
            assertEquals(LabyrinthEntryRecognitionStatus.RUNNING, session.state.value.status)
            assertTrue(session.state.value.message.orEmpty().contains("游戏不在前台"))

            // Once foreground returns, scan retries cleanly and completes the refresh without stopping.
            repeat(2) { feed(top) }
            assertEquals(1, inputs.size)
            assertTrue((inputs.single() as AutomationAction.Swipe).let { it.start.y > it.end.y })
            repeat(3) { feed(bottom) }
            assertEquals(2, inputs.size)
            repeat(2) { feed(top) }
            assertEquals(3, inputs.size)
            assertEquals(LabyrinthEntryRecognitionStatus.RUNNING, session.state.value.status)
            assertEquals(SHOP_REFRESH.name,
                (runtime.log.filter(KernelDomain.SHOP, K.ACTION_RECEIPT_OBSERVED).last().payload as ActionReceiptPayload).choiceId)
        } finally {
            releaseSwipe.complete(Unit)
            session.stop()
        }
    }

    @Test fun areaFourFirstShelfPlansOnceAndPurchasesSpecialRelicThroughSession() =
        runBlocking(LabyrinthFourThreadRuntime.controlDispatcher) {
            val block = LabyrinthNodeJson(4, 6, 1, 40601, LabyrinthNodeTypes.SHOP, null, listOf(50701), true)
            val next = block.copy(area = 5, column = 7, blockId = 50701, nextBlockIds = listOf(50801), isAreaLastPoint = false)
            val boss = next.copy(column = 8, blockId = 50801, blockType = LabyrinthNodeTypes.BOSS,
                nextBlockIds = emptyList(), isAreaLastPoint = true)
            val path = listOf(block, next, boss)
            val route = LabyrinthRouteJson(1, 1, 5, 1, false, false, "fixture", emptyList(), emptyList(),
                path, path, currentBlockId = block.blockId)
            val f = Batch2SessionFixture(route = route)
            val policy = LabyrinthShopPolicy(refreshEnabled = false, planningInputs = {
                (f.invoke("buildRunPlanningContext", true) as LabyrinthRunPlanningContext) to emptySet()
            })
            val slot = LabyrinthBalancedPlanningSlot<List<Any?>, LabyrinthShopDecision>(this, f.clock::get, {})
            policy.planningSlot = slot
            val special = relic("30001").copy(attribute = "特殊", attributeBonus = "0", rarity = 3)
            fun viewport(firstRow: Int): LabyrinthEntryFrameResult {
                val cards = (0..5).map { index ->
                    val row = firstRow + index / 3
                    val col = index % 3
                    val rect = EntryPixelRect(400 + col * 240, 300 + index / 3 * 200, 120, 60)
                    val match = if (row == 2 && col == 0) special else relic("22001")
                    relicItem(match.copy(slotId = "slot-$index")).copy(slotId = "slot-$index", screenRect = rect,
                        buyButtonRect = rect, observedPrice = if (match == special) 4000 else 1800)
                }
                val top = firstRow == 0
                val frame = shelf(*cards.toTypedArray(), coins = 35_000, visual = 71L + firstRow)
                return frame.copy(shopObservation = requireNotNull(frame.shopObservation).copy(rowPitchPixels = 200,
                    viewport = LabyrinthShopViewport(top, !top, firstRow * 1000, firstRow * 200.0)))
            }
            suspend fun feed(frame: LabyrinthEntryFrameResult) {
                assertNotNull(f.session.state.value.message, f.session.state.value.sessionId)
                f.feed(frame, f.clock.get() + 1_500L)
                f.awaitActions()
            }
            suspend fun untilInput(frame: LabyrinthEntryFrameResult) {
                val before = f.calls.get()
                repeat(6) {
                    feed(frame)
                    if (f.calls.get() > before) return
                }
                fail(f.session.state.value.message)
            }
            try {
                f.start()
                f.set("pathBPlanningEnabled", true)
                f.set("shopPolicy", policy)
                (f.get("relicStackLedger") as LabyrinthRelicStackLedger).received("22001", null, 0, 0L, null)
                val top = viewport(0)
                untilInput(top)
                untilInput(viewport(1))
                val ledger = f.get("alphaRupeeLedger") as LabyrinthAlphaRupeeLedger
                val initialShelf = requireNotNull(ledger.initialShopShelf(block.blockId))
                assertEquals(9, initialShelf.size)
                val before = f.invoke("buildRunPlanningContext", true) as LabyrinthRunPlanningContext
                val current = f.invoke("buildRunPlanningContext", true) as LabyrinthRunPlanningContext
                assertSame(requireNotNull(before.remainingGraph), current.remainingGraph)
                assertEquals(initialShelf, current.openShop?.initialShelf)
                assertNull(policy.requestedPlanningKey)
                assertEquals(0L, slot.submittedCount)
                untilInput(confirmation(special))
                untilInput(frame(SHOP_PURCHASE_COMPLETE))
                val receipts = f.session.kernelRuntime.log.filter(KernelDomain.SHOP, K.ACTION_RECEIPT_OBSERVED)
                    .map { (it.payload as ActionReceiptPayload).choiceId }
                assertEquals(listOf(SHOP_BUY_RELIC, SHOP_CONFIRM_RELIC, SHOP_CLOSE_PURCHASE_COMPLETE).map { it.name }, receipts)
                assertEquals(listOf("30001"), f.session.state.value.observedRelics.map { it.relicId })
                assertFalse(f.invoke("prepareRelicAcquisition", special) as Boolean)
                assertTrue((f.get("relicStackLedger") as LabyrinthRelicStackLedger).stacks.isEmpty())
            } finally { f.close() }
        }

    @Test fun relicIdentityWaitExplainsUnconfirmedFramesAndRejectedPreparation() {
        val diagFixture = Fixture(canPrepare = { false })
        val normalRelic = relic("diag-1")
        val normalStock = shop(relicItem(normalRelic))
        val wait1 = diagFixture.plan(normalStock, 2_000L)
        assertWait(wait1, "2帧身份尚未一致")
        assertTrue(wait1.waitReason.orEmpty().contains("relicId=diag-1"))
        assertTrue(wait1.waitReason.orEmpty().contains("attribute=${ACCELERATION.label}"))
        assertTrue(wait1.waitReason.orEmpty().contains("bonus=2"))
        val wait2 = diagFixture.plan(normalStock, 2_100L)
        assertWait(wait2, "台账预登记被拒绝")
        assertTrue(wait2.waitReason.orEmpty().contains("relicId=diag-1"))
    }

    @Test fun purchaseCompactionIsIdempotentAcrossCloseAndCharacterJoinedFollowUp() {
        val f = Fixture()
        val stock = shop(imprintItem())
        val initialGen = f.module.shopRefreshTransaction.stockVersion.generation

        f.perform(f.plan(stock, 1_000L).expectAction(SHOP_BUY_IMPRINT), 1_000L)
        f.perform(f.plan(confirmation(null), 1_100L).expectAction(SHOP_CONFIRM_IMPRINT), 1_100L)
        f.perform(f.plan(frame(SHOP_PURCHASE_COMPLETE), 1_200L).expectAction(SHOP_CLOSE_PURCHASE_COMPLETE), 1_200L)
        assertEquals(initialGen + 1, f.module.shopRefreshTransaction.stockVersion.generation)

        // Both a picker returning directly to SHOP and a subsequent joined receipt share one stock version.
        assertNull(f.module.onImprintRewardClosed(EVENT_FREE_ROLE_SELECT, 1_400L))
        assertNotNull(f.module.onImprintRewardClosed(EVENT_FREE_ROLE_CONFIRM, 1_500L))
        assertNotNull(f.module.onImprintRewardClosed(CLOSE_CHARACTER_JOINED, 1_600L))
        assertEquals(initialGen + 1, f.module.shopRefreshTransaction.stockVersion.generation)

        // Next purchase resets compaction guard and compacts once again.
        f.perform(f.plan(stock, 2_000L).expectAction(SHOP_BUY_IMPRINT), 2_000L)
        f.perform(f.plan(confirmation(null), 2_100L).expectAction(SHOP_CONFIRM_IMPRINT), 2_100L)
        f.perform(f.plan(frame(SHOP_PURCHASE_COMPLETE), 2_200L).expectAction(SHOP_CLOSE_PURCHASE_COMPLETE), 2_200L)
        assertEquals(initialGen + 2, f.module.shopRefreshTransaction.stockVersion.generation)
    }

    @Test fun joinedReceiptDiscardsFlashedTopRowAndRescansCompactedStockFromFreshFrames() {
        val f = Fixture()
        val imprint = imprintItem().copy(roleImprintLabel = "破防型职能印记", choiceRoleImprint = false)
        f.perform(f.plan(shop(imprint), 1_000L).expectAction(SHOP_BUY_IMPRINT), 1_000L)
        f.perform(f.plan(confirmation(null), 1_100L).expectAction(SHOP_CONFIRM_IMPRINT), 1_100L)
        f.perform(f.plan(frame(SHOP_PURCHASE_COMPLETE), 1_200L).expectAction(SHOP_CLOSE_PURCHASE_COMPLETE), 1_200L)
        val version = f.module.shopRefreshTransaction.stockVersion
        val scan = f.module.shopScan
        val row = listOf(
            relicItem(relic("32001")), imprintItem().copy(roleImprintLabel = "坦克型职能印记"), imprint,
        ).mapIndexed { col, item ->
            val rect = BUTTON.copy(left = 200 + col * 200)
            item.copy(slotId = "slot-$col", screenRect = rect, buyButtonRect = rect)
        }
        val oldTop = requireNotNull(shelf(*row.toTypedArray()).shopObservation).copy(
            viewport = LabyrinthShopViewport(true, false, 0, 0.0), rowPitchPixels = 200)
        fun observe(view: LabyrinthShopObservation, at: Long) = scan.observe(view, at, at, currentArea = 5, aggregate = true)
        observe(oldTop, 2_000L)
        assertTrue(observe(oldTop, 2_100L) is LabyrinthShopScanController.Step.Evaluate)
        assertEquals(LabyrinthShopScanController.Step.Swipe(true), scan.advance(oldTop, 2_100L))
        assertEquals("true", scan.diagnostics()["topRead"])
        val stale = scan.submitSwipe(true, oldTop, 2_100L)

        scan.onNonShopFrame(2_200L)
        assertFalse(stale.isCurrent(2_200L))
        assertFalse(scan.swipeExecuted(stale, 2_201L))
        assertTrue(observe(oldTop, 2_199L) is LabyrinthShopScanController.Step.Wait)
        assertEquals("2100", scan.diagnostics()["capturedAt"])
        val settleMillis = requireNotNull(f.module.onImprintRewardClosed(CLOSE_CHARACTER_JOINED, 3_000L))
        assertEquals("0", scan.diagnostics()["coveredViews"])
        assertEquals("none", scan.diagnostics()["pendingAction"])
        assertEquals(version, f.module.shopRefreshTransaction.stockVersion)
        assertEquals(0, f.module.refreshesUsedInVisit)
        assertEquals(0, f.module.relicPurchasesThisCycle)

        val top = oldTop.copy(items = row.take(2) + row.last().copy(status = LabyrinthShopItemStatus.DISABLED),
            visualFingerprint = 72L)
        val barrier = 3_000L + settleMillis
        assertTrue(observe(oldTop, barrier) is LabyrinthShopScanController.Step.Wait)
        assertEquals("0", scan.diagnostics()["stableFrames"])
        assertTrue(observe(top, barrier + 1) is LabyrinthShopScanController.Step.Wait)
        assertTrue(observe(top, barrier + 100) is LabyrinthShopScanController.Step.Evaluate)
        assertEquals(LabyrinthShopScanController.Step.Swipe(true), scan.advance(top, barrier + 100))
        val fresh = scan.submitSwipe(true, top, barrier + 100)
        assertFalse(scan.swipeExecuted(stale, barrier + 101))
        assertTrue(scan.swipeExecuted(fresh, barrier + 102))

        val bottom = top.copy(items = row.map { it.copy(status = LabyrinthShopItemStatus.DISABLED) },
            visualFingerprint = 73L, viewport = LabyrinthShopViewport(false, true, 1000, 200.0))
        observe(bottom, 5_000L)
        assertTrue(observe(bottom, 5_100L) is LabyrinthShopScanController.Step.Evaluate)
        scan.advance(bottom, 5_100L)
        assertTrue(scan.complete)
        val shelf = scan.wholeShelfItems()
        assertEquals(6, shelf.size)
        assertEquals(2, shelf.count { it.purchasable })
    }

    private class Fixture(
        var area: Int = 1,
        private val policy: LabyrinthShopPolicy = LabyrinthShopPolicy(),
        allowSpecial: Boolean = false,
        private val canPrepare: (LabyrinthRelicMatch) -> Boolean = { true },
    ) {
        private var now = 0L
        val runtime = KernelRuntime(clock = { now })
        val module = ShopDomainModule(runtime)
        val cancelled = mutableListOf<String?>()
        private val identity = LabyrinthRelicIdentityGate(allowSpecial = allowSpecial)

        init {
            runtime.registerModule(module)
            module.onEnterShopNode(area = area, cause = runtime.resetSession("shop-run"))
        }

        fun plan(result: LabyrinthEntryFrameResult, at: Long, coins: Int? = null, scroll: Int? = null,
                 purchaseAlreadyObserved: Boolean = false, capturedAt: Long = at,
                 acquired: List<LabyrinthObservedRelic> = emptyList()): ShopPlanOutcome {
            now = at
            return module.planShopPage(result, result.observation.state, policy, area, acquired,
                mapOf(ACCELERATION to 6), identity, canPrepare, { cancelled.add(it) },
                result.frameWidth, result.frameHeight, at, observedAlphaCoin = coins, scrollStage = scroll,
                purchaseAlreadyObserved = purchaseAlreadyObserved, capturedAt = capturedAt)
        }

        fun refresh(result: LabyrinthEntryFrameResult, at: Long): ShopPlanOutcome {
            now = at
            return requireNotNull(module.handleRefreshConfirmation(result, at))
        }

        fun dispatch(outcome: ShopPlanOutcome, at: Long): KernelEvent {
            now = at
            val key = requireNotNull(outcome.actionKey)
            return requireNotNull(module.recordActionDispatched(key.actionKind, at, actionKey = key,
                cause = outcome.decisionEvent, permitToken = outcome.permitToken))
        }

        fun execute(outcome: ShopPlanOutcome, at: Long, dispatch: KernelEvent): KernelEvent {
            now = at
            val key = requireNotNull(outcome.actionKey)
            return requireNotNull(module.recordActionExecuted(key.actionKind, at, { cancelled.add(it) },
                dispatch, key, outcome.permitToken))
        }

        fun perform(outcome: ShopPlanOutcome, at: Long): KernelEvent {
            val receipt = execute(outcome, at, dispatch(outcome, at))
            val chain = runtime.log.causalChain(receipt.eventSeq)
            assertEquals(listOf(K.EVENT_RULE_EVALUATED, K.EVENT_DECISION_PROPOSED, K.PERMIT_ISSUED,
                K.ACTION_DISPATCHED, K.ACTION_RECEIPT_OBSERVED), chain.takeLast(5).map { it.kind })
            assertTrue(chain.dropLast(5).any { it.domain == KernelDomain.SHOP && it.kind == K.FRAME_OBSERVED })
            return receipt
        }

        fun readyToRefresh(at: Long, stock: LabyrinthEntryFrameResult = shelf()): ShopPlanOutcome {
            assertWait(plan(stock, at), "画面稳定")
            assertWait(plan(stock, at + 100L), "底部可见商品")
            return plan(stock, at + 200L).expectAction(SHOP_REFRESH)
        }

        fun planBuy(relic: LabyrinthRelicMatch, at: Long): ShopPlanOutcome {
            val stock = if (area == 5) shelf(relicItem(relic)) else shop(relicItem(relic))
            assertWait(plan(stock, at), if (area == 5) "画面稳定" else "复核待购买遗物身份")
            return plan(stock, at + 100L).expectAction(SHOP_BUY_RELIC)
        }

        fun completePurchase(relic: LabyrinthRelicMatch, at: Long) {
            perform(planBuy(relic, at), at + 100L)
            assertWait(plan(confirmation(relic), at + 200L), "正在复读")
            perform(plan(confirmation(relic), at + 300L).expectAction(SHOP_CONFIRM_RELIC), at + 300L)
            perform(plan(frame(SHOP_PURCHASE_COMPLETE), at + 400L).expectAction(SHOP_CLOSE_PURCHASE_COMPLETE), at + 400L)
        }
    }

    private companion object {
        const val WIDTH = 1_920
        const val HEIGHT = 1_080
        val BUTTON = EntryPixelRect(800, 600, 100, 50)
        val ANCHOR = EntryAnchorMatch(0.9, BUTTON)

        fun relic(id: String) = LabyrinthRelicMatch(
            slotId = "first-slot", relicId = id, displayName = id, attribute = ACCELERATION.label,
            attributeBonus = "2", effect = null, confidence = 0.95,
            screenRect = BUTTON, iconRect = BUTTON, rarity = 2,
        )

        fun relicItem(relic: LabyrinthRelicMatch) = LabyrinthShopItemMatch(
            relic.slotId, BUTTON, BUTTON, 0.9, status = LabyrinthShopItemStatus.AVAILABLE,
            relicMatch = relic, kind = LabyrinthShopItemKind.RELIC,
        )

        fun imprintItem() = LabyrinthShopItemMatch(
            "imprint-slot", BUTTON, BUTTON, 0.9, status = LabyrinthShopItemStatus.AVAILABLE,
            kind = LabyrinthShopItemKind.ROLE_IMPRINT, roleImprintLabel = "攻击型职能印记", choiceRoleImprint = false,
        )

        fun shop(vararg items: LabyrinthShopItemMatch, refreshScore: Double? = null): LabyrinthEntryFrameResult {
            val matches = buildMap {
                put(EntryAnchorId.SHOP_CLOSE, ANCHOR)
                if (refreshScore != null) put(EntryAnchorId.SHOP_REFRESH_BUTTON, EntryAnchorMatch(refreshScore, BUTTON))
            }
            return frame(SHOP, LabyrinthShopObservation(items.toList(),
                refreshButtonEnabledEvidence = if (refreshScore == null) 0.0 else 0.9), matches)
        }

        fun refreshedShelf(coins: Int, visual: Long = 87) =
            shelf(imprintItem(), coins = coins, visual = visual)

        fun confirmation(relic: LabyrinthRelicMatch?, anchor: EntryAnchorMatch? = ANCHOR) =
            frame(SHOP_PURCHASE_CONFIRMATION,
                LabyrinthShopObservation(emptyList(), LabyrinthShopDialogState.PURCHASE_CONFIRMATION, purchaseCandidate = relic),
                if (anchor == null) emptyMap() else mapOf(EntryAnchorId.SHOP_EXIT_CONFIRM_BUTTON to anchor))

        fun shelf(vararg items: LabyrinthShopItemMatch, coins: Int? = 20_000, confirmed: Boolean = coins != null,
                  visual: Long = 71L, refreshScore: Double = 0.9): LabyrinthEntryFrameResult {
            val goods = items.toList().ifEmpty { listOf(imprintItem().copy(status = LabyrinthShopItemStatus.DISABLED)) }
            return shop(refreshScore = refreshScore).copy(shopObservation = LabyrinthShopObservation(goods,
                refreshButtonEnabledEvidence = 0.9, coinBalance = coins, coinBalanceConfirmed = confirmed,
                viewport = LabyrinthShopViewport(atTop = true, atBottom = true, position = 0), visualFingerprint = visual))
        }

        fun refreshDialog(at: Long, fee: Int = 300, kind: LabyrinthShopRefreshDialogKind = LabyrinthShopRefreshDialogKind.REFRESH) =
            frame(UNKNOWN).copy(nodeMoveConfirmation = LabyrinthNodeMoveConfirmationObservation(
                0.9, BUTTON, EntryPixelRect(500, 600, 100, 50)),
                shopRefreshDialog = LabyrinthShopRefreshDialog(kind, fee, confirmed = true, capturedAtMillis = at))

        fun frame(
            page: LabyrinthEntryPageState,
            shop: LabyrinthShopObservation? = null,
            anchors: Map<String, EntryAnchorMatch> = emptyMap(),
        ) = LabyrinthEntryFrameResult(
            LabyrinthEntryPageObservation(page, 1.0, mapOf(page to 1.0), LabyrinthAnchorScores(emptyMap())),
            emptyList(), 0L, anchorMatches = anchors, shopObservation = shop, frameWidth = WIDTH, frameHeight = HEIGHT,
        )

        fun assertWait(outcome: ShopPlanOutcome, reason: String) {
            assertNull(outcome.tapPlan)
            assertNull(outcome.actionKey)
            assertNull(outcome.permitToken)
            assertTrue(outcome.decision is KernelDecision.Wait)
            assertTrue(outcome.waitReason.orEmpty(), outcome.waitReason.orEmpty().contains(reason))
            assertEquals(outcome.waitReason, (outcome.decision as KernelDecision.Wait).reason)
        }

        fun assertStopped(outcome: ShopPlanOutcome, reason: String) {
            assertTrue(outcome.handled)
            assertNull(outcome.tapPlan)
            assertNull(outcome.permitToken)
            val stop = outcome.decision as KernelDecision.FinishRun
            assertFalse(stop.cleared)
            assertTrue(stop.reason, stop.reason.contains(reason))
        }

        fun ShopPlanOutcome.expectAction(kind: LabyrinthPostEntryActionKind): ShopPlanOutcome {
            assertEquals(waitReason, kind, tapPlan?.kind)
            assertEquals(kind, actionKey?.actionKind)
            assertEquals(kind.name, (decision as? KernelDecision.Act)?.actionKind)
            assertNotNull(permitToken)
            return this
        }
    }
}

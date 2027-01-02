package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthRunPlanningContext
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthRelicMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemKind
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemVisibility
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopCategoryState
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemStatus
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopViewport
import org.junit.Assert.*
import org.junit.Test

class LabyrinthShopScanControllerTest {
    @Test fun replenishedGoodsStayInPlaceAndOnlyExhaustionStartsSearch() {
        val driver = Driver()
        // More than three purchases: each new item is recognized in the same top viewport.
        repeat(4) { index ->
            val current = shop(top = true, position = 0, fingerprint = 10L + index)
                .copy(items = listOf(relicItem("refill-" + index)))
            val step = driver.stable(current) as LabyrinthShopScanController.Step.Evaluate
            assertFalse(step.complete)
            assertTrue(decision(current, step) is LabyrinthShopDecision.BuyRelic)
            driver.controller.purchased(driver.now)
            assertEquals(LabyrinthShopScanController.Phase.BROWSE, driver.controller.phase)
            driver.now += LabyrinthShopScanController.SETTLE_MILLIS + 1
        }
        val imprints = shop(top = true, position = 0, fingerprint = 20)
            .copy(items = listOf(item().copy(kind = LabyrinthShopItemKind.ROLE_IMPRINT,
                roleImprintLabel = "攻击型职能印记")))
        val localStep = driver.stable(imprints) as LabyrinthShopScanController.Step.Evaluate
        assertTrue("original local policy must not defer a permitted imprint", decision(imprints, localStep) is LabyrinthShopDecision.BuyRoleImprint)
        val gated = LabyrinthShopPolicy().decide(3, imprints.items, emptyList(), refreshAvailable = true,
            coinBalance = 5_575, stockScanComplete = false)
        assertEquals(LabyrinthShopWaitKind.SCAN, (gated as LabyrinthShopDecision.Wait).kind)

        // The following sold/disabled frame follows a real local purchase receipt, not an external change.
        driver.controller.purchased(driver.now)
        driver.now += LabyrinthShopScanController.SETTLE_MILLIS + 1
        val top = shop(top = true, position = 0, fingerprint = 30).copy(items = listOf(disabled()))
        val bottom = shop(bottom = true, position = 1000, fingerprint = 31).copy(items = listOf(disabled()))
        val exhausted = driver.stable(top) as LabyrinthShopScanController.Step.Evaluate
        assertEquals(LabyrinthShopWaitKind.SCAN, (decision(top, exhausted) as LabyrinthShopDecision.Wait).kind)
        assertSwipe(driver.controller.advance(top, driver.now), true)
        assertFalse((driver.swipe(true, top, bottom) as LabyrinthShopScanController.Step.Evaluate).complete)
        assertTrue(driver.controller.advance(bottom, driver.now) is LabyrinthShopScanController.Step.Wait)
        assertEquals(LabyrinthShopScanController.Phase.RETURN_TOP, driver.controller.phase)
        assertSwipe(driver.next(bottom), false)
        val verified = driver.swipe(false, bottom, top) as LabyrinthShopScanController.Step.Evaluate
        assertTrue(verified.complete)
        assertTrue(decision(top, verified) is LabyrinthShopDecision.Refresh)
    }

    @Test fun areaThreeSkipsExhaustedRelicAndCompletesAfterReadyPurchases() {
        val driver = Driver()
        val policy = LabyrinthShopPolicy()
        val relic = relicItem("bracelet").copy(titleText = "再生之手镯", roleImprintLabel = null)
        val rect = relic.screenRect
        val exhausted = LabyrinthShopItemMatch(
            slotId = "shop_item_2", screenRect = rect, buyButtonRect = rect, buyButtonScore = 0.9,
            status = LabyrinthShopItemStatus.AVAILABLE, kind = LabyrinthShopItemKind.UNKNOWN,
            titleText = "霹雳斩赤刃", categoryState = LabyrinthShopCategoryState.EXHAUSTED, categoryAttempt = 3,
            relicMatch = LabyrinthRelicMatch(
                slotId = "shop_item_2", relicId = null, displayName = null, attribute = null,
                attributeBonus = null, effect = null, confidence = 0.82, screenRect = rect, iconRect = rect,
                suspectedRelicId = "22005", suspectedDisplayName = "霹雳斩赤刃", rivalMargin = 0.0374,
            ),
        )
        val imprint = item().copy(slotId = "shop_item_3")
        val top = shop(top = true, bottom = true, position = 0, fingerprint = 81)
            .copy(items = listOf(relic, exhausted, imprint))
        fun decide(view: LabyrinthShopObservation, step: LabyrinthShopScanController.Step.Evaluate, coins: Int) =
            policy.decide(3, view.items, emptyList(), refreshAvailable = false,
                coinBalance = coins, stockScanComplete = step.complete)

        val first = driver.stable(top, 3) as LabyrinthShopScanController.Step.Evaluate
        assertEquals(LabyrinthShopScanController.Step.Evaluate(complete = false, skipUnresolved = true), first)
        assertEquals(relic, (decide(top, first, 10_000) as LabyrinthShopDecision.BuyRelic).item)

        driver.controller.purchased(driver.now)
        driver.now += LabyrinthShopScanController.SETTLE_MILLIS + 1
        val afterRelic = top.copy(items = listOf(disabled(), exhausted, imprint), visualFingerprint = 82)
        val next = driver.stable(afterRelic, 3) as LabyrinthShopScanController.Step.Evaluate
        assertEquals(imprint, (decide(afterRelic, next, 8_500) as LabyrinthShopDecision.BuyRoleImprint).item)

        driver.controller.purchased(driver.now)
        driver.now += LabyrinthShopScanController.SETTLE_MILLIS + 1
        val afterPurchases = afterRelic.copy(items = listOf(exhausted), visualFingerprint = 83)
        val last = driver.stable(afterPurchases, 3) as LabyrinthShopScanController.Step.Evaluate
        assertEquals(LabyrinthShopWaitKind.SCAN, (decide(afterPurchases, last, 7_500) as LabyrinthShopDecision.Wait).kind)
        assertTrue(driver.controller.advance(afterPurchases, driver.now) is LabyrinthShopScanController.Step.Wait)
        assertTrue(driver.controller.complete)
        val verified = driver.next(afterPurchases, 3) as LabyrinthShopScanController.Step.Evaluate
        assertEquals(LabyrinthShopScanController.Step.Evaluate(complete = true, skipUnresolved = true), verified)
        assertTrue(decide(afterPurchases, verified, 7_500) is LabyrinthShopDecision.Close)
    }

    @Test fun namelessImprintStopsBlockingScanWhenItsGraceWindowEnds() {
        val nameless = item().copy(roleImprintLabel = null, imprintLabelPending = true)
        val view = shop(top = true, bottom = true, position = 0, fingerprint = 8).copy(items = listOf(nameless))
        for (aggregate in listOf(false, true)) {
            val driver = Driver(aggregate)
            assertTrue(driver.stable(view) is LabyrinthShopScanController.Step.Wait)
            val expired = view.copy(items = listOf(nameless.copy(imprintLabelPending = false)))
            assertTrue(driver.next(expired) is LabyrinthShopScanController.Step.Evaluate)
        }
    }

    @Test fun wholeShelfRereadsAmbiguousTopCardBeforeSeekingBottomOffers() {
        val ready = relicItem("22002", rarity = 2)
        val exhausted = ready.copy(kind = LabyrinthShopItemKind.UNKNOWN, categoryState = LabyrinthShopCategoryState.EXHAUSTED,
            categoryAttempt = 3, relicMatch = requireNotNull(ready.relicMatch).copy(relicId = null, rarity = 0,
                suspectedRelicId = "22002", confidence = 0.82, rivalConfidence = 0.796, rivalMargin = 0.024))
        fun row(top: Boolean, items: List<LabyrinthShopItemMatch>, shift: Int = 0) =
            LabyrinthShopObservation(items.mapIndexed { column, item ->
                val rect = EntryPixelRect(column * 500, 500 + shift, 200, 50)
                item.copy(slotId = "shop_item_" + (column + 1), screenRect = rect, buyButtonRect = rect)
            }, coinBalance = 9050, coinBalanceConfirmed = true, rowPitchPixels = 381,
                visualFingerprint = if (top) 81L else 82L,
                viewport = LabyrinthShopViewport(top, !top, if (top) 0 else 1000, if (top) 0.0 else 381.0))
        fun top(middle: LabyrinthShopItemMatch, shift: Int = 0) =
            row(true, listOf(relicItem("35005", rarity = 3), middle, relicItem("14002")), shift)
        val reading = top(exhausted.copy(categoryState = LabyrinthShopCategoryState.READING, categoryAttempt = 2))
        val bottom = row(false, List(3) { item() })
        for ((first, reread) in listOf(exhausted to exhausted, exhausted to ready, ready to exhausted)) {
            val driver = Driver(aggregate = true)
            val scan = driver.controller
            val initial = top(first)
            val unknownButton = top(exhausted.copy(status = LabyrinthShopItemStatus.UNKNOWN))
            assertTrue(driver.stable(unknownButton, 3) is LabyrinthShopScanController.Step.Wait)
            assertTrue(scan.advance(unknownButton, driver.now) is LabyrinthShopScanController.Step.Wait)
            assertTrue(driver.next(reading, 3) is LabyrinthShopScanController.Step.Wait)
            assertTrue(scan.advance(reading, driver.now) is LabyrinthShopScanController.Step.Wait)
            assertFalse((driver.next(initial, 3) as LabyrinthShopScanController.Step.Evaluate).complete)
            assertSwipe(scan.advance(initial, driver.now), true)
            assertFalse((driver.swipe(true, initial, bottom, 3) as LabyrinthShopScanController.Step.Evaluate).complete)
            scan.advance(bottom, driver.now)
            assertEquals(LabyrinthShopScanController.Phase.COMPLETE, scan.phase)
            assertTrue((driver.next(bottom, 3) as LabyrinthShopScanController.Step.Evaluate).complete)
            assertSwipe(scan.seekTop(), false)
            assertTrue(driver.swipe(false, bottom, reading, 3) is LabyrinthShopScanController.Step.Wait)
            assertEquals(LabyrinthShopScanController.Phase.RETURN_TOP, scan.phase)
            assertFalse(scan.complete)
            if (first == ready) {
                val conflicting = top(relicItem("22003", rarity = 2), shift = 1)
                assertTrue(driver.next(conflicting, 3) is LabyrinthShopScanController.Step.Reposition)
                assertTrue(scan.wholeShelfItems(conflicting).isEmpty())
            }
            val returned = top(reread, shift = 1)
            assertTrue((driver.next(returned, 3) as LabyrinthShopScanController.Step.Evaluate).complete)
            val stock = scan.wholeShelfItems(returned)
            assertEquals(6, stock.map { it.offerKey }.distinct().size)
            assertEquals(reread.isIdentifiedOffer(), stock[1].isIdentifiedOffer())
            assertEquals(if (reread == ready) 6 else 5, stock.count { it.isIdentifiedOffer() })
            val bottomKey = requireNotNull(stock[4].offerKey)
            assertNull(scan.currentOffer(bottomKey))
            assertSwipe(scan.seek(bottomKey, returned), true)
            assertTrue((driver.swipe(true, returned, bottom, 3) as LabyrinthShopScanController.Step.Evaluate).complete)
            assertEquals(bottom.items[1].copy(offerKey = bottomKey), scan.currentOffer(bottomKey))
        }
    }

    @Test fun noMotionRequiresSeparateExecutedInputsEvenWithAnInconclusiveScrollbar() {
        for (knownViewport in listOf(false, true)) {
            val driver = Driver()
            val top = shop(top = true, position = if (knownViewport) 0 else null, fingerprint = 41)
            val unchanged = shop(position = if (knownViewport) 838 else null, fingerprint = 42)
            driver.stable(top)
            driver.swipe(true, top, unchanged)
            val first = driver.controller.submitSwipe(true, unchanged, driver.now)
            val oldCapture = driver.now
            val completedAt = driver.now + 100
            assertTrue(driver.controller.swipeExecuted(first, completedAt))
            assertFalse(driver.controller.swipeExecuted(first, completedAt))
            repeat(3) {
                assertTrue(driver.controller.observe(unchanged, completedAt + 900, oldCapture) is LabyrinthShopScanController.Step.Wait)
            }
            driver.now = completedAt + LabyrinthShopScanController.SETTLE_MILLIS + 1
            assertTrue(driver.next(unchanged) is LabyrinthShopScanController.Step.Wait)
            repeat(3) {
                assertTrue(driver.controller.observe(unchanged, driver.now, driver.now) is LabyrinthShopScanController.Step.Wait)
            }
            driver.next(unchanged)
            assertSwipe(driver.controller.advance(unchanged, driver.now), true)
            val suppressed = driver.controller.submitSwipe(true, unchanged, driver.now)
            driver.controller.swipeNotExecuted(suppressed)
            assertFalse(driver.controller.swipeExecuted(suppressed, driver.now + 100))
            driver.stable(unchanged)
            assertSwipe(driver.controller.advance(unchanged, driver.now), true)
            driver.swipe(true, unchanged, unchanged)
            assertTrue(driver.controller.advance(unchanged, driver.now) is LabyrinthShopScanController.Step.Wait)
            assertEquals(LabyrinthShopScanController.Phase.RETURN_TOP, driver.controller.phase)
            assertFalse(driver.controller.complete)
        }
    }

    @Test fun measuredOffsetPreventsFalseTopAndTransitionKeepsCompletedSwipe() {
        val driver = Driver()
        val scan = driver.controller
        val middle = shop(position = 650, fingerprint = 41)
            .copy(viewport = LabyrinthShopViewport(false, false, 650, scrollOffsetPixels = 220.0))
        driver.stable(middle)
        repeat(2) { driver.swipe(false, middle, middle) }
        assertFalse(scan.atTop(middle))
        val id = scan.submitSwipe(true, middle, driver.now)
        assertTrue(scan.swipeExecuted(id, driver.now))
        scan.onNonShopFrame(driver.now + 100)
        driver.now += LabyrinthShopScanController.SETTLE_MILLIS
        val bottom = shop(bottom = true, position = 1000, fingerprint = 42)
        assertTrue(driver.stable(bottom) is LabyrinthShopScanController.Step.Evaluate)
        val queued = scan.submitSwipe(false, bottom, driver.now)
        scan.onNonShopFrame(driver.now + 1)
        assertFalse(scan.swipeExecuted(queued, driver.now + 2))
    }

    @Test fun measuredScrollbarAboveBottomKeepsSearchingAfterTwoIdenticalSwipeReceipts() {
        val driver = Driver()
        val top = shop(top = true, position = 0, fingerprint = 41)
        val middle = shop(position = 838, fingerprint = 42)
            .copy(viewport = LabyrinthShopViewport(false, false, 838, scrollOffsetPixels = 320.0))
        driver.stable(top)
        assertSwipe(driver.controller.advance(top, driver.now), true)
        driver.swipe(true, top, middle)
        repeat(2) {
            assertSwipe(driver.controller.advance(middle, driver.now), true)
            driver.swipe(true, middle, middle)
        }
        assertSwipe(driver.controller.advance(middle, driver.now), true)
        assertEquals(LabyrinthShopScanController.Phase.BROWSE, driver.controller.phase)
        assertFalse(driver.controller.complete)
    }

    @Test fun fluctuatingPaidFramesCannotRestartTheSecondFrameGracePeriod() {
        val transaction = LabyrinthShopRefreshTransaction(timeoutMillis = 1_000)
        val before = shop(top = true, position = 0, fingerprint = 1).copy(
            coinBalance = 5_000, coinBalanceConfirmed = true, refreshButtonEnabledEvidence = 0.9,
        )
        assertTrue(transaction.begin(100L, before, requireNotNull(transaction.quote())))
        val paid = before.copy(coinBalance = 4_700, items = listOf(item().copy(roleImprintLabel = "治疗型职能印记")))
        for (at in listOf(1_100L, 3_000L, 4_100L)) {
            assertEquals(LabyrinthShopRefreshOutcome.UNRESOLVED,
                transaction.observe(paid.copy(visualFingerprint = at), at, at))
            assertEquals(1, requireNotNull(transaction.pending).stableFrames)
        }
        val tooLate = paid.copy(visualFingerprint = 4_100L)
        assertEquals(LabyrinthShopRefreshOutcome.UNRESOLVED, transaction.observe(tooLate, 4_101L, 4_101L))
        assertEquals(0, requireNotNull(transaction.pending).stableFrames)
        assertEquals(0, transaction.committedRefreshes)
    }

    @Test fun receiptsRevokeOldInputsWithoutForcingReturnTop() {
        for (purchase in listOf(false, true)) {
            val driver = Driver()
            val bottom = shop(bottom = true, position = 1000, fingerprint = 9)
            driver.stable(bottom)
            val oldId = driver.controller.submitSwipe(true, bottom, driver.now)
            val barrier = driver.now + 1_000
            if (purchase) driver.controller.purchased(barrier - LabyrinthShopScanController.SETTLE_MILLIS)
            else driver.controller.reset(capturedAfter = barrier)
            assertFalse(driver.controller.swipeExecuted(oldId, barrier + 10))
            driver.controller.swipeNotExecuted(oldId, "stale rejection")
            assertTrue(driver.controller.observe(bottom, barrier + 1, barrier) is LabyrinthShopScanController.Step.Wait)
            driver.now = barrier + 1
            assertTrue(driver.stable(bottom) is LabyrinthShopScanController.Step.Evaluate)
            assertEquals("receipt must not request a return swipe", LabyrinthShopScanController.Phase.BROWSE, driver.controller.phase)
            assertFalse(driver.controller.complete)
        }
    }

    @Test fun readBudgetAndReplayedFramesAreBounded() {
        val driver = Driver()
        val reading = shop(top = true, position = 0, fingerprint = 1)
            .copy(items = listOf(item().copy(categoryState = LabyrinthShopCategoryState.READING)))
        assertTrue(driver.stable(reading) is LabyrinthShopScanController.Step.Wait)
        for (i in 1..3) {
            driver.now += 5_000
            assertTrue(driver.stable(reading.copy(visualFingerprint = 1L + i)) is LabyrinthShopScanController.Step.Wait)
            assertTrue(driver.controller.advance(reading, driver.now) is LabyrinthShopScanController.Step.Wait)
        }
        driver.now += 5_000
        assertTrue(driver.next(reading) is LabyrinthShopScanController.Step.Stop)
        assertFalse(driver.controller.complete)
        val search = Driver()
        val upper = shop(top = true, position = 0, fingerprint = 7).copy(items = listOf(disabled()))
        search.stable(upper)
        search.controller.advance(upper, search.now)
        val unknownBottom = shop(bottom = true, position = 1000, fingerprint = 8)
            .copy(items = listOf(item().copy(status = LabyrinthShopItemStatus.UNKNOWN,
                categoryState = LabyrinthShopCategoryState.EXHAUSTED, categoryAttempt = 0)))
        assertTrue(search.swipe(true, upper, unknownBottom) is LabyrinthShopScanController.Step.Wait)
        assertTrue(search.controller.advance(unknownBottom, search.now) is LabyrinthShopScanController.Step.Wait)
        assertEquals(LabyrinthShopScanController.Phase.BROWSE, search.controller.phase)
        val pending = Driver()
        val bottom = shop(bottom = true, position = 1000, fingerprint = 8)
            .copy(items = listOf(item().copy(roleImprintLabel = null, imprintLabelPending = true)))
        assertTrue(pending.stable(bottom) is LabyrinthShopScanController.Step.Wait)
        assertTrue(pending.controller.advance(bottom, pending.now) is LabyrinthShopScanController.Step.Wait)
        assertEquals(LabyrinthShopScanController.Phase.BROWSE, pending.controller.phase)
        val ready = bottom.copy(items = listOf(item()))
        val step = pending.stable(ready) as LabyrinthShopScanController.Step.Evaluate
        assertTrue(LabyrinthShopPolicy().decide(4, ready.items, emptyList(), refreshAvailable = true,
            coinBalance = 9_400, stockScanComplete = step.complete) is LabyrinthShopDecision.BuyRoleImprint)
        val stalled = Driver()
        stalled.stable(shop(top = true, position = 0, fingerprint = 1))
        val frozen = stalled.now
        assertTrue(stalled.controller.observe(ready, frozen + LabyrinthShopScanController.ITEM_READ_TIMEOUT + 1,
            frozen) is LabyrinthShopScanController.Step.Stop)
    }

    @Test fun sixFirstAttemptSlotReadsCanCompleteAcrossThirtySeconds() {
        for (aggregate in listOf(false, true)) {
            val driver = Driver(aggregate)
            val shelf = sixSlotShelf()
            assertTrue(driver.stable(shelf) is LabyrinthShopScanController.Step.Wait)
            for (completed in 1..6) {
                driver.now += 5_100
                val current = shelf.copy(items = shelf.items.mapIndexed { index, item ->
                    if (index < completed) item.copy(categoryState = LabyrinthShopCategoryState.READY) else item
                })
                val step = driver.next(current)
                if (completed < 6) {
                    assertTrue("aggregate=$aggregate completed=$completed step=$step", step is LabyrinthShopScanController.Step.Wait)
                } else {
                    assertTrue(step is LabyrinthShopScanController.Step.Evaluate)
                    assertFalse(driver.controller.readTimedOut(driver.now + 19_999))
                    assertTrue(driver.controller.readTimedOut(driver.now + 20_000))
                    driver.controller.advance(current, driver.now)
                    assertTrue(driver.controller.complete)
                    if (aggregate) assertEquals(6, driver.controller.wholeShelfItems(current).size)
                }
            }
        }
    }

    @Test fun oneResolvedSlotCannotKeepStalledSlotsAliveByOscillating() {
        for (aggregate in listOf(false, true)) {
            val driver = Driver(aggregate)
            val shelf = sixSlotShelf()
            driver.stable(shelf)
            driver.now += 5_000
            val ready = shelf.items.first().copy(categoryState = LabyrinthShopCategoryState.READY)
            val partlyRead = shelf.copy(items = listOf(ready) + shelf.items.drop(1))
            assertTrue(driver.next(partlyRead) is LabyrinthShopScanController.Step.Wait)
            val lastProgressAt = driver.now
            val regressed = shelf.copy(items = listOf(shelf.items.first().copy(categoryAttempt = 2, titleEvidenceId = 7L)) +
                shelf.items.drop(1))
            listOf(regressed, partlyRead, partlyRead).forEach { frame ->
                driver.now += 5_000
                assertTrue(driver.next(frame) is LabyrinthShopScanController.Step.Wait)
            }
            driver.now = lastProgressAt + LabyrinthShopScanController.ITEM_READ_TIMEOUT - 1
            assertTrue(driver.next(regressed) is LabyrinthShopScanController.Step.Stop)
        }
    }

    @Test fun completedShelfTimesANewUnreadStreakFromItsFirstMissingFrame() {
        val driver = Driver(aggregate = true)
        val known = shop(top = true, bottom = true, position = 0, fingerprint = 1)
        driver.stable(known)
        driver.controller.advance(known, driver.now)
        assertTrue(driver.next(known) is LabyrinthShopScanController.Step.Evaluate)
        driver.now += 17 * 60_000L
        val missing = known.copy(items = listOf(item().copy(status = LabyrinthShopItemStatus.UNKNOWN)))
        assertTrue(driver.next(missing) is LabyrinthShopScanController.Step.Wait)
        assertTrue(driver.controller.wholeShelfItems(missing).isEmpty())
        assertTrue((driver.next(known) as LabyrinthShopScanController.Step.Evaluate).complete)
        assertTrue(driver.next(missing) is LabyrinthShopScanController.Step.Wait)
        driver.now += LabyrinthShopScanController.ITEM_READ_TIMEOUT
        assertTrue(driver.next(missing) is LabyrinthShopScanController.Step.Stop)
    }

    @Test fun failedInputsUnknownViewsAndMovingSearchNeverAuthorizeRefresh() {
        val rejected = Driver()
        val top = shop(top = true, position = 0, fingerprint = 1)
        rejected.stable(top)
        val id = rejected.controller.submitSwipe(true, top, rejected.now)
        rejected.controller.swipeNotExecuted(id, "gesture rejected")
        assertFalse(rejected.controller.swipeExecuted(id, rejected.now + 100))
        assertTrue(rejected.next(top) is LabyrinthShopScanController.Step.Stop)

        val moving = Driver()
        var before = top
        moving.stable(before)
        repeat(6) { index ->
            assertSwipe(moving.controller.advance(before, moving.now), true)
            val after = shop(position = (index + 1) * 100, fingerprint = index + 2L)
            moving.swipe(true, before, after)
            before = after
        }
        assertTrue(moving.controller.advance(before, moving.now) is LabyrinthShopScanController.Step.Stop)
        assertFalse(moving.controller.complete)

        val unknown = shop(top = true, bottom = true, position = 0, fingerprint = 9)
            .copy(items = listOf(item().copy(status = LabyrinthShopItemStatus.UNKNOWN,
                categoryState = LabyrinthShopCategoryState.EXHAUSTED)))
        val noButtons = Driver()
        noButtons.stable(unknown)
        assertTrue(noButtons.controller.advance(unknown, noButtons.now) is LabyrinthShopScanController.Step.Wait)
        assertFalse(noButtons.controller.complete)
        assertTrue(noButtons.controller.advance(unknown, noButtons.now + LabyrinthShopScanController.ITEM_READ_TIMEOUT + 1)
            is LabyrinthShopScanController.Step.Stop)

        val completed = Driver()
        val known = unknown.copy(items = listOf(disabled()), visualFingerprint = 10)
        completed.stable(known)
        completed.controller.advance(known, completed.now)
        assertTrue(completed.controller.complete)
        assertTrue(completed.stable(unknown) is LabyrinthShopScanController.Step.Wait)
        repeat(2) {
            val adjustment = completed.controller.submitSwipe(false, unknown, completed.now, alignment = true)
            assertTrue(completed.controller.swipeExecuted(adjustment, completed.now + 100))
            completed.now += LabyrinthShopScanController.SETTLE_MILLIS + 101
            completed.stable(unknown)
        }
        completed.now += LabyrinthShopScanController.ITEM_READ_TIMEOUT + 1
        assertTrue(completed.next(unknown) is LabyrinthShopScanController.Step.Stop)
        val external = Driver()
        val allFit = shop(top = true, bottom = true, position = 0, fingerprint = 14)
        external.stable(allFit)
        external.controller.advance(allFit, external.now)
        assertTrue(external.controller.complete)
        val changed = allFit.copy(items = listOf(item().copy(roleImprintLabel = "治疗型职能印记")), visualFingerprint = 15)
        assertTrue(external.stable(changed) is LabyrinthShopScanController.Step.Reacquire)
        assertFalse(external.controller.complete)
        external.controller.reset(capturedAfter = external.now)
        assertTrue(external.controller.observe(changed, external.now + 1, external.now) is LabyrinthShopScanController.Step.Wait)
    }

    @Test fun areaFourContinuesPartialForwardSearchWithoutSkippingReadableGoods() {
        val top = shop(top = true, position = 0, fingerprint = 91).copy(items = listOf(disabled()))
        val middle = shop(position = 924, fingerprint = 92).copy(layoutReady = false,
            items = listOf(item().copy(visibility = LabyrinthShopItemVisibility.PARTIAL,
                status = LabyrinthShopItemStatus.UNKNOWN, kind = LabyrinthShopItemKind.UNKNOWN)))
        for (area in listOf(3, 4, 5)) {
            val driver = Driver()
            driver.stable(top, area)
            assertSwipe(driver.controller.advance(top, driver.now), true)
            val next = driver.swipe(true, top, middle, area)
            if (area == 4) {
                assertSwipe(next, true)
                assertFalse(driver.controller.complete)
                assertTrue(driver.controller.advance(middle, driver.now) is LabyrinthShopScanController.Step.Wait)
                val pendingBottom = shop(bottom = true, position = 1000, fingerprint = 93)
                    .copy(items = listOf(item().copy(roleImprintLabel = null, imprintLabelPending = true)))
                assertTrue(driver.swipe(true, middle, pendingBottom, area) is LabyrinthShopScanController.Step.Wait)
                driver.now += 2_000
                assertTrue(driver.next(pendingBottom, area) is LabyrinthShopScanController.Step.Wait)
                assertEquals(LabyrinthShopScanController.Phase.BROWSE, driver.controller.phase)
                val ready = pendingBottom.copy(items = listOf(item()))
                val evaluated = driver.stable(ready, area) as LabyrinthShopScanController.Step.Evaluate
                assertTrue(LabyrinthShopPolicy().decide(4, ready.items, emptyList(), refreshAvailable = true,
                    coinBalance = 8_500, stockScanComplete = evaluated.complete) is LabyrinthShopDecision.BuyRoleImprint)
            } else {
                assertTrue(next is LabyrinthShopScanController.Step.Wait)
                driver.now += 1_600
                assertTrue(driver.next(middle, area) is LabyrinthShopScanController.Step.Reposition)
            }
        }
        val stuck = Driver()
        stuck.stable(top, 4)
        stuck.controller.advance(top, stuck.now)
        stuck.swipe(true, top, middle, 4)
        assertSwipe(stuck.swipe(true, middle, middle, 4), true)
        assertTrue(stuck.swipe(true, middle, middle, 4) is LabyrinthShopScanController.Step.Wait)
        stuck.now += 1_600
        val adjustment = stuck.next(middle, 4) as LabyrinthShopScanController.Step.Reposition
        assertFalse("proved no movement must not keep searching down", adjustment.up)
        assertFalse(stuck.controller.complete)
    }

    @Test fun completedAreaFourShelfReturnsThroughClippedMiddleToReadTop() {
        val (top, middle, bottom) = threeRowShelf()
        val clipped = middle.copy(
            layoutReady = false,
            items = middle.items.map { it.copy(visibility = LabyrinthShopItemVisibility.PARTIAL) },
            viewport = LabyrinthShopViewport(false, false, 650, 495.0),
            visualFingerprint = 104,
        )
        val driver = Driver(aggregate = true)
        val scan = driver.controller
        assertEquals(LabyrinthShopScanController.Step.Evaluate(false), driver.stable(top, 4))
        assertSwipe(scan.advance(top, driver.now), true)
        assertEquals(LabyrinthShopScanController.Step.Evaluate(false), driver.swipe(true, top, middle, 4))
        assertSwipe(scan.advance(middle, driver.now), true)
        assertEquals(LabyrinthShopScanController.Step.Evaluate(false), driver.swipe(true, middle, bottom, 4))
        assertTrue(scan.advance(bottom, driver.now) is LabyrinthShopScanController.Step.Wait)
        assertEquals(LabyrinthShopScanController.Phase.COMPLETE, scan.phase)
        val stock = scan.wholeShelfItems(bottom)
        assertEquals(9, stock.size)
        val topKey = requireNotNull(stock.first().offerKey)

        assertSwipe(scan.seekTop(), false)
        assertSwipe(driver.swipe(false, bottom, clipped, 4), false)
        assertEquals(LabyrinthShopScanController.Phase.RETURN_TOP, scan.phase)
        assertTrue(scan.wholeShelfItems().isEmpty())
        assertNull(scan.currentOffer(topKey))

        assertEquals(LabyrinthShopScanController.Step.Evaluate(true), driver.swipe(false, clipped, top, 4))
        assertEquals(LabyrinthShopScanController.Phase.COMPLETE, scan.phase)
        assertEquals(stock, scan.wholeShelfItems(top))
        assertEquals(stock.first(), scan.currentOffer(topKey))
    }

    @Test fun alignmentBudgetResetsAcrossViewsAndShortSeekUsesProportionalTravel() {
        val (top, middle, bottom) = threeRowShelf()

        val driver = Driver(aggregate = true)
        assertFalse((driver.stable(top, 4) as LabyrinthShopScanController.Step.Evaluate).complete)
        assertSwipe(driver.controller.advance(top, driver.now), true)
        // Jumping straight to row 2 before row 1 is known triggers alignment nudges during BROWSE.
        val firstAlign = driver.swipe(true, top, bottom, 4) as LabyrinthShopScanController.Step.Reposition
        assertFalse(firstAlign.up)
        val secondAlign = driver.reposition(false, bottom, bottom.copy(visualFingerprint = 104), 4) as LabyrinthShopScanController.Step.Reposition
        assertFalse(secondAlign.up)
        val resolvedMiddle = driver.reposition(false, bottom.copy(visualFingerprint = 104), middle, 4) as LabyrinthShopScanController.Step.Evaluate
        assertFalse(resolvedMiddle.complete)
        assertEquals("resolving a view must reset alignmentAttempts", "0", driver.controller.diagnostics()["alignmentAttempts"])

        assertSwipe(driver.controller.advance(middle, driver.now), true)
        assertFalse((driver.swipe(true, middle, bottom, 4) as LabyrinthShopScanController.Step.Evaluate).complete)
        assertTrue(driver.controller.advance(bottom, driver.now) is LabyrinthShopScanController.Step.Wait)
        assertEquals(LabyrinthShopScanController.Phase.COMPLETE, driver.controller.phase)
        assertTrue((driver.next(bottom, 4) as LabyrinthShopScanController.Step.Evaluate).complete)
        assertSwipe(driver.controller.seekTop(), false)
        assertTrue((driver.swipe(false, bottom, top, 4) as LabyrinthShopScanController.Step.Evaluate).complete)

        val stock = driver.controller.wholeShelfItems(top)
        assertEquals(9, stock.size)
        val middleKey1 = requireNotNull(stock[3].offerKey)
        val middleKey2 = requireNotNull(stock[4].offerKey)

        assertSwipe(driver.controller.seek(middleKey1, top), true)
        val overshot = bottom.copy(viewport = LabyrinthShopViewport(false, false, 800, 762.0), visualFingerprint = 105)
        assertTrue((driver.swipe(true, top, overshot, 4) as LabyrinthShopScanController.Step.Evaluate).complete)
        val shortSeek = driver.controller.seek(middleKey1, overshot) as LabyrinthShopScanController.Step.Reposition
        assertFalse(shortSeek.up)
        assertTrue("3-row short reposition must scale above default nudge, actual=${shortSeek.ratio}", shortSeek.ratio >= 0.40f)

        val closer = bottom.copy(viewport = LabyrinthShopViewport(false, false, 680, 762.0), visualFingerprint = 106)
        assertTrue((driver.reposition(false, overshot, closer, 4) as LabyrinthShopScanController.Step.Evaluate).complete)
        val smallerSeek = driver.controller.seek(middleKey1, closer) as LabyrinthShopScanController.Step.Reposition
        assertFalse(smallerSeek.up)
        assertTrue("smaller delta should produce smaller proportional ratio: ${smallerSeek.ratio} vs ${shortSeek.ratio}",
            smallerSeek.ratio in 0.25f..shortSeek.ratio)

        // Switching to a different seek target resets alignmentAttempts.
        assertTrue(driver.controller.seek(middleKey2, closer) is LabyrinthShopScanController.Step.Reposition)
        assertEquals("0", driver.controller.diagnostics()["alignmentAttempts"])
        // Two failed alignment attempts for the same target still stop cleanly.
        val stuck1 = closer.copy(visualFingerprint = 107)
        val stuck2 = closer.copy(visualFingerprint = 108)
        driver.reposition(false, closer, stuck1, 4)
        assertTrue(driver.controller.seek(middleKey2, stuck1) is LabyrinthShopScanController.Step.Reposition)
        driver.reposition(false, stuck1, stuck2, 4)
        val stopped = driver.controller.seek(middleKey2, stuck2) as LabyrinthShopScanController.Step.Stop
        assertEquals("未能对齐目标商品", stopped.reason)
    }

    @Test fun areaFourSkippedRowRecoversMiddleAfterForwardScanPassesPartialRows() {
        val (top, middleRow, bottom) = threeRowShelf()
        val middle = middleRow.copy(viewport = requireNotNull(middleRow.viewport).copy(position = 852))
        val deadZone = middle.copy(
            layoutReady = true,
            items = middle.items.map {
                it.copy(
                    visibility = LabyrinthShopItemVisibility.PARTIAL,
                    status = LabyrinthShopItemStatus.UNKNOWN,
                    kind = LabyrinthShopItemKind.UNKNOWN,
                )
            },
            viewport = LabyrinthShopViewport(atTop = false, atBottom = false, position = 879, scrollOffsetPixels = 423.0),
            visualFingerprint = 150L,
        )
        val readingBottom = bottom.copy(
            items = bottom.items.mapIndexed { idx, entry ->
                if (idx == 2) entry.copy(slotId = "shop_item_6", categoryState = LabyrinthShopCategoryState.READING)
                else entry
            },
        )
        val driver = Driver(aggregate = true)
        assertFalse((driver.stable(top, 4) as LabyrinthShopScanController.Step.Evaluate).complete)
        assertSwipe(driver.controller.advance(top, driver.now), true)
        // Forward swipe overshoots into the partial-only dead zone and advances to bottom.
        assertSwipe(driver.swipe(true, top, deadZone, 4), true)
        assertTrue(driver.swipe(true, deadZone, readingBottom, 4) is LabyrinthShopScanController.Step.Wait)
        assertEquals("shop_item_6", driver.controller.diagnostics()["unread"])

        // Once the bottom row finishes reading, skipped row 1 triggers a larger downward backtrack and clears unread.
        val firstBacktrack = driver.stable(bottom, 4) as LabyrinthShopScanController.Step.Reposition
        assertFalse(firstBacktrack.up)
        assertEquals(LabyrinthShopScanController.SKIPPED_ROW_REPOSITION_RATIO, firstBacktrack.ratio, 0.001f)
        assertEquals("", driver.controller.diagnostics()["unread"])
        assertEquals("1", driver.controller.diagnostics()["missingRow"])

        // Reaching row 1 resolves it, resets alignmentAttempts, and allows forward search to finish on row 2.
        val resolvedMiddle = driver.reposition(firstBacktrack.up, bottom, middle, 4)
            as LabyrinthShopScanController.Step.Evaluate
        assertFalse(resolvedMiddle.complete)
        assertEquals("0", driver.controller.diagnostics()["alignmentAttempts"])
        assertEquals("none", driver.controller.diagnostics()["missingRow"])
        assertSwipe(driver.controller.advance(middle, driver.now), true)
        assertSwipe(driver.swipe(true, middle, deadZone.copy(visualFingerprint = 152L), 4), true)
        assertFalse((driver.swipe(true, deadZone.copy(visualFingerprint = 152L), bottom, 4)
            as LabyrinthShopScanController.Step.Evaluate).complete)
        assertTrue(driver.controller.advance(bottom, driver.now) is LabyrinthShopScanController.Step.Wait)
        assertEquals(LabyrinthShopScanController.Phase.COMPLETE, driver.controller.phase)
        assertEquals(9, driver.controller.wholeShelfItems(bottom).size)

        // Even without a scrollbar thumb (merge returns FAILED rather than SKIPPED_ROW), a downward alignment
        // nudge that lands in a partial-only gap must not reverse upward on timed alignment.
        val noThumbDriver = Driver(aggregate = true)
        val noThumbTop = top.copy(viewport = null)
        repeat(2) {
            assertSwipe(noThumbDriver.stable(noThumbTop, 4), false)
            noThumbDriver.swipe(false, noThumbTop, noThumbTop, 4)
        }
        assertFalse((noThumbDriver.next(noThumbTop, 4) as LabyrinthShopScanController.Step.Evaluate).complete)
        assertSwipe(noThumbDriver.controller.advance(noThumbTop, noThumbDriver.now), true)
        val noThumbBottom = bottom.copy(viewport = null)
        val failAlign = noThumbDriver.swipe(true, noThumbTop, noThumbBottom, 4) as LabyrinthShopScanController.Step.Reposition
        assertFalse(failAlign.up)
        val noThumbDeadZone = deadZone.copy(viewport = null, visualFingerprint = 155L)
        assertTrue(noThumbDriver.reposition(false, noThumbBottom, noThumbDeadZone, 4) is LabyrinthShopScanController.Step.Wait)
        noThumbDriver.now += 1_600L
        val continueDown = noThumbDriver.next(noThumbDeadZone, 4) as LabyrinthShopScanController.Step.Reposition
        assertFalse("downward alignment landing in partial gap must stay downward", continueDown.up)
    }

    @Test fun skippedRowRecoveryNudgesForwardAfterReturningToRegisteredTop() {
        val (top, middle, bottom) = threeRowShelf()
        val driver = Driver(aggregate = true)
        val scan = driver.controller
        val backtrack = startSkippedRowRecovery(driver, top, bottom)
        val nudge = driver.reposition(backtrack.up, bottom, top, 4) as LabyrinthShopScanController.Step.Reposition
        assertTrue(nudge.up)
        assertTrue(nudge.ratio < backtrack.ratio)
        assertEquals("1", scan.diagnostics()["missingRow"])
        assertTrue(scan.advance(top, driver.now) is LabyrinthShopScanController.Step.Wait)
        assertFalse(scan.complete)
        assertTrue(scan.wholeShelfItems().isEmpty())

        assertEquals(LabyrinthShopScanController.Step.Evaluate(false), driver.reposition(nudge.up, top, middle, 4))
        assertEquals("none", scan.diagnostics()["missingRow"])
        assertSkippedRowScanCompletes(driver, middle, bottom)
    }

    @Test fun skippedRowRecoveryIncreasesSwipeRatioAfterTwoSwallowedSwipesAndStillCompletes() {
        val (top, middle, bottom) = threeRowShelf()
        val driver = Driver(aggregate = true)
        val first = startSkippedRowRecovery(driver, top, bottom)
        val shimmeringBottom = bottom.copy(visualFingerprint = 160L)
        val second = driver.reposition(first.up, bottom, shimmeringBottom, 4) as LabyrinthShopScanController.Step.Reposition
        assertFalse(second.up)
        assertTrue(second.ratio > first.ratio)
        val jitteringBottom = shimmeringBottom.copy(items = bottom.items.map {
            it.copy(buyButtonRect = it.buyButtonRect.copy(top = it.buyButtonRect.top + 1))
        })
        val third = driver.reposition(second.up, shimmeringBottom, jitteringBottom, 4) as LabyrinthShopScanController.Step.Reposition
        assertFalse(third.up)
        assertTrue(third.ratio > second.ratio)

        val clipped = middle.copy(
            items = middle.items.map { it.copy(visibility = LabyrinthShopItemVisibility.PARTIAL) },
            viewport = LabyrinthShopViewport(false, false, 879, 423.0),
        )
        assertEquals(first, driver.reposition(third.up, jitteringBottom, clipped, 4))
        assertTrue(driver.controller.wholeShelfItems().isEmpty())
        assertEquals(LabyrinthShopScanController.Step.Evaluate(false), driver.reposition(first.up, clipped, middle, 4))
        assertSkippedRowScanCompletes(driver, middle, bottom)
    }

    @Test fun skippedRowRecoveryStopsAfterThreeSwipesWithoutMovementAndKeepsStockActionsBlocked() {
        val (top, _, bottom) = threeRowShelf()
        val driver = Driver(aggregate = true)
        val scan = driver.controller
        val planning = LabyrinthRunPlanningContext(
            true, 5, 4, emptyList(), 1, false, false, emptySet(), emptyMap(), bottom.coinBalance,
            passEstimator = null, cacheFingerprint = "missing-middle-row",
        )
        val policy = LabyrinthShopPolicy()
        fun assertStockActionsBlocked() {
            assertEquals(LabyrinthShopScanController.Phase.BROWSE, scan.phase)
            val stock = scan.wholeShelfItems()
            assertTrue(stock.isEmpty())
            val decision = policy.decide(4, stock, emptyList(), refreshAvailable = true, coinBalance = bottom.coinBalance,
                stockScanComplete = scan.complete, planningContext = planning)
            assertEquals(LabyrinthShopWaitKind.SCAN, (decision as LabyrinthShopDecision.Wait).kind)
        }

        var step: LabyrinthShopScanController.Step = startSkippedRowRecovery(driver, top, bottom)
        repeat(3) {
            assertStockActionsBlocked()
            val retry = step as LabyrinthShopScanController.Step.Reposition
            assertFalse(retry.up)
            step = driver.reposition(retry.up, bottom, bottom, 4)
        }
        assertTrue(step is LabyrinthShopScanController.Step.Stop)
        assertEquals(step, scan.advance(bottom, driver.now))
        assertEquals(step, driver.next(bottom, 4))
        assertEquals("1", scan.diagnostics()["missingRow"])
        assertStockActionsBlocked()
    }

    private fun startSkippedRowRecovery(
        driver: Driver, top: LabyrinthShopObservation, bottom: LabyrinthShopObservation,
    ): LabyrinthShopScanController.Step.Reposition {
        assertEquals(LabyrinthShopScanController.Step.Evaluate(false), driver.stable(top, 4))
        assertSwipe(driver.controller.advance(top, driver.now), true)
        val backtrack = driver.swipe(true, top, bottom, 4) as LabyrinthShopScanController.Step.Reposition
        assertFalse(backtrack.up)
        return backtrack
    }

    private fun assertSkippedRowScanCompletes(
        driver: Driver, middle: LabyrinthShopObservation, bottom: LabyrinthShopObservation,
    ) {
        val scan = driver.controller
        assertTrue(scan.wholeShelfItems().isEmpty())
        assertSwipe(scan.advance(middle, driver.now), true)
        assertEquals(LabyrinthShopScanController.Step.Evaluate(false), driver.swipe(true, middle, bottom, 4))
        assertTrue(scan.advance(bottom, driver.now) is LabyrinthShopScanController.Step.Wait)
        assertEquals(LabyrinthShopScanController.Step.Evaluate(true), driver.next(bottom, 4))
        assertEquals(9, scan.wholeShelfItems(bottom).size)
    }

    @Test fun partialEdgesAlignTowardTheirBoundaryAndStopAfterTwoFailedBottomNudges() {
        fun card(column: Int, y: Int, partial: Boolean = false): LabyrinthShopItemMatch {
            val rect = EntryPixelRect(column * 100, y, 80, 40)
            return item().copy(slotId = "card-$column-$y", screenRect = rect, buyButtonRect = rect,
                visibility = if (partial) LabyrinthShopItemVisibility.PARTIAL else LabyrinthShopItemVisibility.FULL)
        }
        val row = (0..2).map { card(it, 300) }
        val page = shop(top = true, bottom = true, position = 0, fingerprint = 21)
            .copy(items = row, rowPitchPixels = 240)
        val top = page.copy(items = listOf(card(0, 60, true)) + row)
        for (pitch in listOf(240, null)) {
            val bottom = page.copy(items = row + card(0, 540, true), rowPitchPixels = pitch)
            val driver = Driver(aggregate = true)
            assertFalse((driver.stable(top) as LabyrinthShopScanController.Step.Reposition).up)
            driver.reposition(false, top, page)
            driver.stable(bottom)
            repeat(2) {
                assertTrue((driver.controller.advance(bottom, driver.now) as LabyrinthShopScanController.Step.Reposition).up)
                driver.reposition(true, bottom, bottom)
            }
            assertTrue(driver.controller.advance(bottom, driver.now) is LabyrinthShopScanController.Step.Stop)
            assertFalse(driver.controller.complete)
        }
    }

    @Test fun completedShelfAcceptsOnePixelThumbJitterWithoutAcceptingAccumulatedMotion() {
        val driver = Driver(aggregate = true)
        val page = shop(top = true, bottom = true, position = 0, fingerprint = 30)
        driver.stable(page)
        driver.controller.advance(page, driver.now)
        for (position in listOf(15, 0, 14, 1, 15)) {
            val jitter = page.copy(viewport = page.viewport!!.copy(position = position))
            assertTrue((driver.next(jitter) as LabyrinthShopScanController.Step.Evaluate).complete)
            assertEquals(1, driver.controller.wholeShelfItems(jitter).size)
        }
        val moved = page.copy(viewport = page.viewport!!.copy(position = 16))
        assertTrue(driver.stable(moved) is LabyrinthShopScanController.Step.Reacquire)
    }

    private fun assertSwipe(step: LabyrinthShopScanController.Step, up: Boolean) {
        assertTrue("expected swipe up=" + up + ", actual=" + step, step is LabyrinthShopScanController.Step.Swipe)
        assertEquals(up, (step as LabyrinthShopScanController.Step.Swipe).up)
    }
    @Test fun firstFrameAfterResetAlsoHasAFreshnessDeadline() {
        val controller = LabyrinthShopScanController()
        val frame = shop(top = true, bottom = true, position = 0, fingerprint = 1)
        controller.reset(capturedAfter = 1000)
        assertTrue(controller.observe(frame, 1001, 1000) is LabyrinthShopScanController.Step.Wait)
        assertTrue(controller.observe(frame, 1001 + LabyrinthShopScanController.ITEM_READ_TIMEOUT, 1000)
            is LabyrinthShopScanController.Step.Stop)
    }

    @Test fun completedShopIgnoresTitleTextChurnAndShimmerWithinToleranceWithoutReacquire() {
        fun rowView(
            items: List<LabyrinthShopItemMatch>,
            top: Boolean,
            bottom: Boolean,
            position: Int,
            scrollOffset: Double,
            fingerprint: Long,
        ) = LabyrinthShopObservation(
            items = items.mapIndexed { column, item ->
                val rect = EntryPixelRect(column * 500, 500, 200, 50)
                item.copy(slotId = "shop_item_" + (column + 1), screenRect = rect, buyButtonRect = rect)
            },
            coinBalance = 9_500,
            coinBalanceConfirmed = true,
            rowPitchPixels = 381,
            visualFingerprint = fingerprint,
            viewport = LabyrinthShopViewport(top, bottom, position, scrollOffset),
        )
        val driver = Driver(aggregate = true)
        val top = rowView(
            listOf(
                relicItem("30001").copy(observedPrice = 1_200, titleText = "命运沙漏"),
                item().copy(observedPrice = 780, titleText = "攻击型职能的随机印记"),
                item().copy(observedPrice = 780, titleText = "攻击型职能的随机印记"),
            ),
            top = true, bottom = false, position = 0, scrollOffset = 0.0, fingerprint = 101,
        )
        val bottom = rowView(
            List(3) { item().copy(observedPrice = 780, titleText = "治疗型职能的随机印记") },
            top = false, bottom = true, position = 1000, scrollOffset = 381.0, fingerprint = 102,
        )
        assertFalse((driver.stable(top) as LabyrinthShopScanController.Step.Evaluate).complete)
        assertSwipe(driver.controller.advance(top, driver.now), true)
        assertFalse((driver.swipe(true, top, bottom) as LabyrinthShopScanController.Step.Evaluate).complete)
        assertTrue(driver.controller.advance(bottom, driver.now) is LabyrinthShopScanController.Step.Wait)
        assertTrue((driver.next(bottom) as LabyrinthShopScanController.Step.Evaluate).complete)
        assertSwipe(driver.controller.seekTop(), false)
        assertTrue((driver.swipe(false, bottom, top) as LabyrinthShopScanController.Step.Evaluate).complete)

        // Raw OCR titleText noise + minor visualFingerprint shimmer + <= 15px jitter must NOT reacquire.
        val noisyReturned = top.copy(
            visualFingerprint = 999L,
            viewport = LabyrinthShopViewport(atTop = true, atBottom = false, position = 14, scrollOffsetPixels = 0.0),
            items = top.items.mapIndexed { i, entry ->
                if (i == 0) entry.copy(titleText = "命运沙漏OCR噪声") else entry
            },
        )
        val evaluated = driver.next(noisyReturned) as LabyrinthShopScanController.Step.Evaluate
        assertTrue(evaluated.complete)
        assertEquals("0", driver.controller.diagnostics()["escalationTier"])
        assertEquals(6, driver.controller.wholeShelfItems(noisyReturned).size)

        // A single-frame semantic glitch holds in place (Step.Wait) instead of immediately clearing coverage;
        // once the next frame recovers, coverage and escalationTier remain intact.
        val singleGlitch = noisyReturned.copy(
            items = noisyReturned.items.mapIndexed { i, entry ->
                if (i == 0) relicItem("30002").copy(slotId = entry.slotId, screenRect = entry.screenRect,
                    buyButtonRect = entry.buyButtonRect, observedPrice = 1_200) else entry
            },
        )
        assertTrue(driver.next(singleGlitch) is LabyrinthShopScanController.Step.Wait)
        assertTrue(driver.controller.complete)
        assertTrue((driver.stable(noisyReturned) as LabyrinthShopScanController.Step.Evaluate).complete)
        assertEquals("0", driver.controller.diagnostics()["escalationTier"])

        // Same-ViewKey single-frame semantic glitch also holds in place and recovers in 1 frame.
        val sameKeyGlitch = top.copy(
            items = top.items.mapIndexed { i, entry ->
                if (i == 0) relicItem("30002").copy(slotId = entry.slotId, screenRect = entry.screenRect,
                    buyButtonRect = entry.buyButtonRect, observedPrice = 1_200) else entry
            },
        )
        assertTrue(driver.next(sameKeyGlitch) is LabyrinthShopScanController.Step.Wait)
        assertTrue(driver.controller.complete)
        assertTrue((driver.next(noisyReturned) as LabyrinthShopScanController.Step.Evaluate).complete)
        assertEquals("0", driver.controller.diagnostics()["escalationTier"])
    }

    @Test fun repeatedReacquireProgressivelyEscalatesSettleWithoutTighteningFrameGateOrStopping() {
        val driver = Driver(aggregate = true)
        val expectedSettle = listOf(700L, 1_100L, 1_600L, 2_200L, 3_000L)
        assertEquals("0", driver.controller.diagnostics()["escalationTier"])
        assertEquals("700", driver.controller.diagnostics()["effectiveSettleMillis"])

        for (tier in 1..4) {
            val basePos = tier * 100
            val settled = shop(top = true, bottom = true, position = basePos, fingerprint = 200L + tier)
            // Keep the 2-frame match gate unchanged at every escalation tier so noisy views stay recoverable.
            val lastStep = driver.stable(settled)
            assertTrue("tier=${tier - 1} expected Evaluate after 2 frames, got $lastStep",
                lastStep is LabyrinthShopScanController.Step.Evaluate)
            assertTrue(driver.controller.advance(settled, driver.now) is LabyrinthShopScanController.Step.Wait)

            // Two consecutive differing frames trigger Reacquire and escalate settle millis without hard-stopping.
            val moved = shop(top = true, bottom = true, position = basePos + 30, fingerprint = 300L + tier)
            assertTrue(driver.next(moved) is LabyrinthShopScanController.Step.Wait)
            val reacquire = driver.next(moved)
            assertTrue("tier=$tier must Reacquire rather than hard-stop, got $reacquire",
                reacquire is LabyrinthShopScanController.Step.Reacquire)

            val diag = driver.controller.diagnostics()
            assertEquals(tier.toString(), diag["escalationTier"])
            assertEquals(expectedSettle[tier].toString(), diag["effectiveSettleMillis"])
            assertTrue(diag["lastReacquireReason"].orEmpty().contains("pos:$basePos->${basePos + 30}"))

            // Verify swipeExecuted honors escalated settle millis.
            val anchor = shop(top = true, bottom = true, position = basePos + 30, fingerprint = 400L + tier)
            val swipeId = driver.controller.submitSwipe(true, anchor, driver.now)
            val completedAt = driver.now + 10
            assertTrue(driver.controller.swipeExecuted(swipeId, completedAt))
            assertTrue(driver.controller.observe(anchor, completedAt + expectedSettle[tier], completedAt + expectedSettle[tier])
                is LabyrinthShopScanController.Step.Wait)
            driver.now = completedAt + expectedSettle[tier] + 1
        }

        // New visit reset clears escalation back to tier 0 (700ms).
        driver.controller.reset(driver.now)
        assertEquals("0", driver.controller.diagnostics()["escalationTier"])
        assertEquals("700", driver.controller.diagnostics()["effectiveSettleMillis"])
        assertEquals("none", driver.controller.diagnostics()["lastReacquireReason"])
    }

    @Test fun completedShelfToleratesDisabledDimmedRelicFlickerWithoutSpuriousReposition() {
        fun rowView(
            items: List<LabyrinthShopItemMatch>,
            top: Boolean,
            bottom: Boolean,
            position: Int,
            scrollOffset: Double,
            y: Int,
            fingerprint: Long,
        ) = LabyrinthShopObservation(
            items = items.mapIndexed { column, entry ->
                val rect = EntryPixelRect(350 + column * 578, y, 290, 90)
                entry.copy(slotId = "shop_item_" + ((if (bottom) 4 else 1) + column), screenRect = rect, buyButtonRect = rect)
            },
            coinBalance = 5_075,
            coinBalanceConfirmed = true,
            rowPitchPixels = 381,
            visualFingerprint = fingerprint,
            viewport = LabyrinthShopViewport(top, bottom, position, scrollOffset),
        )
        val disabledUnknown = item().copy(
            status = LabyrinthShopItemStatus.DISABLED,
            kind = LabyrinthShopItemKind.UNKNOWN,
            relicMatch = null,
            roleImprintLabel = null,
            titleText = null,
        )
        val disabledRelicA = relicItem("22004", rarity = 2).copy(status = LabyrinthShopItemStatus.DISABLED)
        val disabledRelicB = relicItem("12003", rarity = 1).copy(status = LabyrinthShopItemStatus.DISABLED)
        val top = rowView(
            listOf(item().copy(roleImprintLabel = "破防型职能印记", choiceRoleImprint = true), disabledUnknown, disabledUnknown),
            top = true, bottom = false, position = 0, scrollOffset = 0.0, y = 480, fingerprint = 201L,
        )
        val bottomRecognized = rowView(
            listOf(disabledRelicA, disabledUnknown, disabledRelicB),
            top = false, bottom = true, position = 1000, scrollOffset = 98.0, y = 763, fingerprint = 202L,
        )
        val bottomFlickered = rowView(
            listOf(disabledUnknown, disabledUnknown, disabledRelicB),
            top = false, bottom = true, position = 1000, scrollOffset = 98.0, y = 763, fingerprint = 202L,
        )

        val driver = Driver(aggregate = true)
        assertFalse((driver.stable(top, 5) as LabyrinthShopScanController.Step.Evaluate).complete)
        assertSwipe(driver.controller.advance(top, driver.now), true)
        assertFalse((driver.swipe(true, top, bottomRecognized, 5) as LabyrinthShopScanController.Step.Evaluate).complete)
        assertTrue(driver.controller.advance(bottomRecognized, driver.now) is LabyrinthShopScanController.Step.Wait)
        assertEquals(LabyrinthShopScanController.Phase.COMPLETE, driver.controller.phase)

        // Dimmed relic icon flickering to UNKNOWN on a DISABLED slot must stay evaluated at the bottom,
        // never triggering a spurious alignment reposition swipe.
        val evaluated = driver.next(bottomFlickered, 5)
        assertTrue("expected complete Evaluate, got $evaluated", evaluated is LabyrinthShopScanController.Step.Evaluate && evaluated.complete)
        assertEquals(6, driver.controller.wholeShelfItems(bottomFlickered).size)
        assertEquals("0", driver.controller.diagnostics()["alignmentAttempts"])

        // Without geometric location (no scrollOffsetPixels and not atTop), mismatched disabled cards
        // on a different row must not alias row 0 via the unlocated fallback.
        val unlocatedDriver = Driver(aggregate = true)
        val unlocatedTop = top.copy(viewport = LabyrinthShopViewport(atTop = true, atBottom = false, position = 0, scrollOffsetPixels = null))
        assertFalse((unlocatedDriver.stable(unlocatedTop, 5) as LabyrinthShopScanController.Step.Evaluate).complete)
        assertSwipe(unlocatedDriver.controller.advance(unlocatedTop, unlocatedDriver.now), true)
        val unlocatedBottom = rowView(
            listOf(disabledRelicA, disabledRelicB, disabledUnknown),
            top = false, bottom = true, position = 1000, scrollOffset = 0.0, y = 763, fingerprint = 203L,
        ).copy(viewport = LabyrinthShopViewport(atTop = false, atBottom = true, position = 1000, scrollOffsetPixels = null))
        assertTrue(unlocatedDriver.swipe(true, unlocatedTop, unlocatedBottom, 5) is LabyrinthShopScanController.Step.Reposition)
    }

    private fun threeRowShelf(): List<LabyrinthShopObservation> = listOf(
        listOf(relicItem("11001"), relicItem("11002"), relicItem("11003")),
        listOf(relicItem("21001", rarity = 2), relicItem("21002", rarity = 2), relicItem("21003", rarity = 2)),
        List(3) { item() },
    ).mapIndexed { row, items ->
        LabyrinthShopObservation(
            items = items.mapIndexed { column, item ->
                val rect = EntryPixelRect(column * 500, 500, 200, 50)
                item.copy(slotId = "shop_item_" + (column + 1), screenRect = rect, buyButtonRect = rect)
            },
            coinBalance = 9_500,
            coinBalanceConfirmed = true,
            rowPitchPixels = 381,
            visualFingerprint = 101L + row,
            viewport = LabyrinthShopViewport(row == 0, row == 2, row * 500, row * 381.0),
        )
    }

    private class Driver(private val aggregate: Boolean = false) {
        val controller = LabyrinthShopScanController()
        var now = 1_000L
        fun next(shop: LabyrinthShopObservation, area: Int? = null): LabyrinthShopScanController.Step {
            now++
            return controller.observe(shop, now, now, currentArea = area, aggregate = aggregate)
        }
        fun stable(shop: LabyrinthShopObservation, area: Int? = null): LabyrinthShopScanController.Step { next(shop, area); return next(shop, area) }
        fun swipe(up: Boolean, before: LabyrinthShopObservation, after: LabyrinthShopObservation, area: Int? = null): LabyrinthShopScanController.Step {
            val id = controller.submitSwipe(up, before, now)
            val completedAt = now + 100
            assertTrue(controller.swipeExecuted(id, completedAt))
            now = completedAt + LabyrinthShopScanController.SETTLE_MILLIS
            return stable(after, area)
        }
        fun reposition(up: Boolean, before: LabyrinthShopObservation, after: LabyrinthShopObservation, area: Int? = null): LabyrinthShopScanController.Step {
            val id = controller.submitSwipe(up, before, now, alignment = true)
            val completedAt = now + 100
            assertTrue(controller.swipeExecuted(id, completedAt))
            now = completedAt + LabyrinthShopScanController.SETTLE_MILLIS
            return stable(after, area)
        }
    }
    private fun shop(top: Boolean = false, bottom: Boolean = false, position: Int? = null, fingerprint: Long) =
        LabyrinthShopObservation(items = listOf(item()), visualFingerprint = fingerprint,
            viewport = position?.let { LabyrinthShopViewport(top, bottom, it) })
    private fun sixSlotShelf() = shop(top = true, bottom = true, position = 0, fingerprint = 1).copy(
        items = List(6) { index ->
            item().copy(slotId = "slot-$index", categoryState = LabyrinthShopCategoryState.READING, categoryAttempt = 1,
                buyButtonRect = EntryPixelRect(index % 3 * 20, index / 3 * 20, 10, 10))
        },
    )
    private fun decision(shop: LabyrinthShopObservation, step: LabyrinthShopScanController.Step.Evaluate) =
        LabyrinthShopPolicy().decide(5, shop.items, emptyList(), refreshAvailable = true,
            coinBalance = 10_000, stockScanComplete = step.complete)
    private fun relicItem(id: String, rarity: Int = 1): LabyrinthShopItemMatch {
        val rect = EntryPixelRect(0, 0, 10, 10)
        return item().copy(kind = LabyrinthShopItemKind.RELIC,
            relicMatch = LabyrinthRelicMatch(slotId = "shop_item_1", relicId = id, displayName = id,
                attribute = "会心", attributeBonus = "1", effect = null, rarity = rarity, confidence = 0.9,
                screenRect = rect, iconRect = rect, suspectedRelicId = id, suspectedDisplayName = id,
                suspectedAttribute = "会心", rivalMargin = 0.2))
    }
    private fun disabled() = item().copy(status = LabyrinthShopItemStatus.DISABLED)
    private fun item(): LabyrinthShopItemMatch {
        val rect = EntryPixelRect(0, 0, 10, 10)
        return LabyrinthShopItemMatch("shop_item_1", rect, rect, 0.9, status = LabyrinthShopItemStatus.AVAILABLE,
            kind = LabyrinthShopItemKind.ROLE_IMPRINT, roleImprintLabel = "攻击型职能印记", titleText = "攻击型职能的随机印记")
    }
}

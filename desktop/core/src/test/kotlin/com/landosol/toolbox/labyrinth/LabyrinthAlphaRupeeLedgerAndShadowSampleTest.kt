package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.labyrinth.kernel.KernelDomain
import com.landosol.toolbox.labyrinth.kernel.KernelEventKinds
import com.landosol.toolbox.labyrinth.kernel.KernelRuntime
import com.landosol.toolbox.labyrinth.kernel.BattleSamplePayload
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleModelDecisionStatus
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleModelTrace
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleQuestCatalogMeta
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleRosterUnit
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueContext
import com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthReplayExporter
import com.landosol.toolbox.labyrinth.kernel.KernelJournalSnapshot
import com.landosol.toolbox.labyrinth.kernel.LoadedKernelJournal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LabyrinthAlphaRupeeLedgerAndShadowSampleTest {
    @Test fun replayExportsOnlyAnUnambiguousOpeningBalance() {
        val route = LabyrinthRouteJson(42, 1, 5, 1, false, false, "", emptyList(), emptyList(), emptyList())
        val known = LedgerEntry("opening", LedgerKind.OPENING, 1, balanceAfter = 1000, estimated = true)
        fun replay(opening: LedgerEntry) = LabyrinthReplayExporter.toReplayEpisode(route, ledgerEntries = listOf(opening))
        assertEquals(1000, replay(known).initialState.initialGold)
        for (opening in listOf(known.copy(uncertain = true), known.copy(balanceUncertain = true))) {
            val episode = replay(opening)
            assertNull(episode.initialState.initialGold)
            assertEquals(listOf(opening), episode.ledgerEntries)
        }
    }

    @Test fun onlyOpeningHudAndExplicitFinalMeasurementsCrossTheExportBoundary() {
        val route = LabyrinthRouteJson(42, 1, 5, 1, false, false, "", emptyList(), emptyList(),
            listOf(LabyrinthNodeJson(1, 1, 0, 10L, 1, null, emptyList(), false)))
        val opening = LedgerEntry("opening", LedgerKind.OPENING, 1, estimated = true,
            balanceUncertain = true, balanceAfter = 1000)
        val anchor = LedgerEntry("map-ocr:10:2000:3", LedgerKind.BALANCE, 3, 10L, balanceAfter = 2000)
        fun replay(vararg more: LedgerEntry) = LabyrinthReplayExporter.toReplayEpisode(route,
            ledgerEntries = listOf(opening, *more))
        assertEquals(2000, replay(anchor).initialState.initialGold)
        assertNull(replay(anchor.copy(uncertain = true)).initialState.initialGold)
        assertNull(replay(anchor.copy(blockId = 11L)).initialState.initialGold)
        assertNull(replay(LedgerEntry("move", LedgerKind.NODE_ENTERED, 2, 11L), anchor).initialState.initialGold)
        assertNull(replay(anchor, anchor.copy(txKey = "map-ocr:10:0:4", balanceAfter = 0)).initialState.initialGold)
        val ledger = LabyrinthAlphaRupeeLedger()
        ledger.onMapHudCountsObserved(8, 3, 4, 11L)
        ledger.recordEnd("end", "CLEARED", 5, 51000)
        fun result() = LabyrinthReplayExporter.toReplayEpisode(route, ledgerEntries = ledger.entries)
        assertNull(result().finalUnitCount)
        assertNull(result().finalRelicCount)
        ledger.recordEnd("end", "CLEARED", 6, null, finalUnits = 9)
        assertEquals(9, result().finalUnitCount)
        assertNull(result().finalRelicCount)
    }

    @Test fun followUpStaysOnTheFailedAttemptAndDoesNotChangeTheWallet() {
        val ledger = LabyrinthAlphaRupeeLedger()
        val lead = LabyrinthRecommendedTeamMember("1002", "secret-name")
        val plan = LabyrinthBattleTeamRecommendation(
            listOf(lead, LabyrinthRecommendedTeamMember("1001", "secret-name")), LabyrinthTeamDamageType.NONE,
            0.0, lead, null, listOf("secret-reason"), 0, 1,
            modelTrace = BattleModelTrace(BattleModelDecisionStatus.LOW_CONFIDENCE_FALLBACK, detail = "secret-detail"),
        )
        val decision = plan.replaySelection(listOf("1001", "1002"), listOf("1003"), emptyList(),
            LabyrinthFrontlineSurvivalMode.STABLE, 0)
        assertNull(plan.replaySelection(listOf("invalid"), emptyList(), emptyList(), LabyrinthFrontlineSurvivalMode.STABLE, 0))
        val attempt = LedgerEntry("win:11:attempt:a", LedgerKind.BATTLE_ATTEMPT, 2, 11L, 1,
            itemId = "a", outcome = "1", selection = decision)
        ledger.commit(attempt)
        val before = ledger.walletEvidence()
        ledger.recordFailureAction(attempt.txKey, FailureAction.RETRY)
        ledger.recordFailureAction(attempt.txKey, FailureAction.REQUEST_REROLL)
        assertEquals(before, ledger.walletEvidence())
        val win = attempt.copy(txKey = "win:11:attempt:b", itemId = "b", outcome = "0", selection = null)
        ledger.commit(win)
        ledger.recordFailureAction(win.txKey, FailureAction.RETRY)
        val json = LabyrinthReplayExporter.replayJson
        val entries = json.decodeFromString<List<LedgerEntry>>(json.encodeToString(ledger.entries))
        assertEquals(listOf("a", "b"), entries.map { it.itemId })
        assertEquals(listOf(FailureAction.RETRY, null), entries.map { it.afterFailure })
        assertEquals(listOf(100201, 100101), entries.first().selection?.recommendedUnitIds)
        assertEquals(listOf(100301), entries.first().selection?.unavailableUnitIds)
        assertEquals(BattleModelDecisionStatus.LOW_CONFIDENCE_FALLBACK, entries.first().selection?.modelStatus)
        assertFalse(json.encodeToString(entries).contains("secret"))
        assertNull(entries.last().selection)
        assertFalse(json.encodeToString(entries.last()).contains("afterFailure"))
    }

    @Test fun areaFourShelfPreservesTheThirdRowAndInvalidatesAfterRefresh() {
        val ledger = LabyrinthAlphaRupeeLedger()
        val stock = (1..9).map { slot ->
            LedgerShelfItem("offer:$slot", "ROLE_IMPRINT", "AVAILABLE", null, "攻击型职能印记", false, null)
        }
        ledger.onShelfObserved(stock.take(6), 401, 0, 1)
        assertNull(ledger.observedShelf(401, 0))
        ledger.onShelfObserved(stock, 401, 0, 2, "full")
        assertEquals(stock, ledger.entries.last().shelf)
        assertEquals((0..8).map { "slot:$it" }, ledger.observedShelf(401, 0)?.map { it.itemId })
        val initial = ledger.observedShelf(401, 0)
        ledger.onShopPurchaseCommitted(1200, 3, blockId = 401)
        ledger.onShelfObserved(stock.dropLast(1), 401, 0, 4, "full")
        assertEquals(8, ledger.observedShelf(401, 0)?.size)
        assertEquals(initial, ledger.initialShopShelf(401))
        ledger.onShopRefreshCommitted(300, null, 5, blockId = 401)
        assertNull(ledger.observedShelf(401, 0))
        assertNull(ledger.observedShelf(401, 1))
    }

    @Test fun ledgerReconcilesEstimatedAndUncertainTransactions() {
        val ledger = LabyrinthAlphaRupeeLedger()
        assertNull(ledger.currentBalance)

        // Unconfirmed shop coins do not anchor.
        ledger.onShopCoinsObserved(5000, confirmed = false, timestampMillis = 100L)
        assertNull(ledger.currentBalance)

        // Confirmed coins anchor the balance.
        ledger.onShopCoinsObserved(5000, confirmed = true, timestampMillis = 200L)
        assertEquals(5000, ledger.currentBalance)

        // Deterministic 1-star relic with 25% node21 + 10% relic 40003 = 1800 * 65 / 100 = 1170.
        val price = LabyrinthAlphaRupeeLedger.estimatedShopItemPrice(
            rarity = 1, isRoleImprint = false, isChoiceImprint = false, enhanceNode21 = true, hasRelic40003 = true,
        )
        assertEquals(1170, price)
        ledger.onShopPurchaseCommitted(price, timestampMillis = 300L)
        assertEquals(3830, ledger.currentBalance)

        // Refresh decrements when observedCoinsAfter is null, or re-anchors when confirmed.
        ledger.onShopRefreshCommitted(fee = 300, observedCoinsAfter = null, timestampMillis = 400L)
        assertEquals(3530, ledger.currentBalance)
        ledger.onShopRefreshCommitted(fee = 600, observedCoinsAfter = 2900, timestampMillis = 500L)
        assertEquals(2900, ledger.currentBalance)

        // Deterministic event choices update the balance.
        ledger.onEventChoiceCommitted("11011", timestampMillis = 600L)
        assertEquals(3100, ledger.currentBalance)
        ledger.onEventChoiceCommitted("11071", timestampMillis = 700L, confirmedDebit = 2000)
        assertEquals(1100, ledger.currentBalance)

        // The planner has no exact balance, but the reconciliation baseline and net payout range survive.
        ledger.onEventChoiceCommitted("23161", timestampMillis = 800L)
        assertNull(ledger.currentBalance)

        assertEquals(1100, ledger.balanceBaseline)
        val random = ledger.entries.last()
        assertTrue(random.uncertain)
        assertEquals(-1500, random.minGoldDelta)
        assertEquals(2000, random.maxGoldDelta)

        // Reset restores null.
        ledger.onShopCoinsObserved(4200, confirmed = true, timestampMillis = 900L)
        assertEquals(4200, ledger.currentBalance)
        assertEquals(3100, ledger.entries.last().reconciliationDelta)
        ledger.onEventChoiceCommitted("23161", 1000, "chain-2", 33, "event:3316")
        assertEquals(6200, ledger.currentBalance)
        assertEquals(2000, ledger.entries.last().goldDelta)
        ledger.reset()
        assertNull(ledger.currentBalance)
    }

    @Test fun spendingAnUnobservedPayoutReconcilesTheEntireReward() {
        val ledger = LabyrinthAlphaRupeeLedger()
        ledger.onShopCoinsObserved(1000, true, 1)
        ledger.onEventChoiceCommitted("11073", 2)
        ledger.onShopPurchaseCommitted(2000, 3)
        assertNull(ledger.currentBalance)
        ledger.onShopCoinsObserved(500, true, 4)
        assertEquals(1500, ledger.entries.last().reconciliationDelta)
        assertEquals(500, ledger.currentBalance)
    }

    @Test fun recorderEmitsOncePerAttemptPreservesRoundAcrossRetriesAndResetsOnNodeTransition() {
        val runtime = KernelRuntime()
        val recorder = LabyrinthShadowBattleRecorder()
        val roster = (1001..1006).map { id ->
            val unitId = id * 100 + 1
            BattleRosterUnit(unitId, LabyrinthRoleProfile(id.toString(), "Role$id"))
        }
        val team = roster.take(5).map { it.unitId }
        val context = BattleValueContext(
            questId = 770530301,
            area = 5,
            difficulty = 5,
            ownedUnits = roster,
            ruleContext = LabyrinthRoleDecisionContext(0),
            relicIds = listOf(40003, 50002),
            markStacks = listOf(4, 4, 4, 0, 2),
            alphaRupee = 2900,
            reviveAvailable = true,
        )

        assertTrue(recorder.beginAttempt(context, team, LabyrinthCombatKind.BOSS, null, labyrinthGuildId = 1, startedAtMillis = 1_000L))
        val wipe = requireNotNull(recorder.completeAttempt(1, observedAtMillis = 25_000L, runtime = runtime))
        assertEquals(2, wipe.outcomeCounts.indexOf(1))
        assertEquals(0.0, wipe.meanDamageRatio, 0.0)
        assertEquals(2900, wipe.alphaRupee)
        assertEquals("boss_5f_d5", wipe.bucket)
        assertTrue(wipe.canonicalWaveSig.matches(Regex("[a-f0-9]{64}")))
        // Duplicate completion call without new START_BATTLE is a no-op.
        assertNull(recorder.completeAttempt(0, observedAtMillis = 26_000L, runtime = runtime))

        // A start with no visual acknowledgement must not emit a sample or close the round.
        assertTrue(recorder.beginAttempt(context, team, LabyrinthCombatKind.BOSS, null, labyrinthGuildId = 1, startedAtMillis = 27_000L))
        recorder.cancelPendingAttempt()
        assertFalse(recorder.hasPendingAttempt())
        assertNull(recorder.completeAttempt(0, observedAtMillis = 28_000L, runtime = runtime))

        // Retry on the same node reuses round_id with a new sample_id.
        assertTrue(recorder.beginAttempt(context, team, LabyrinthCombatKind.BOSS, null, labyrinthGuildId = 1, startedAtMillis = 30_000L))
        val win = requireNotNull(recorder.completeAttempt(0, observedAtMillis = 60_000L, runtime = runtime))
        assertEquals(wipe.roundId, win.roundId)
        assertNotEquals(wipe.sampleId, win.sampleId)
        assertEquals(0, win.outcomeCounts.indexOf(1))
        assertEquals(1.0, win.meanDamageRatio, 0.0)
        assertNull(win.meanWinRemTime)
        assertNull(win.gameRemainingSec)
        assertNull(win.runs.single().remTimeRatio)
        assertEquals(30.0, win.realElapsedSec!!, 0.0)

        // Timeout maps to outcome_class=1 on node transition with a fresh round_id.
        recorder.onNodeTransition()
        assertTrue(recorder.beginAttempt(context.copy(area = 2, questId = 770220101), team, LabyrinthCombatKind.EX, "ex_robot_guard", labyrinthGuildId = 1, startedAtMillis = 70_000L))
        val timeout = requireNotNull(recorder.completeAttempt(2, observedAtMillis = 160_000L, runtime = runtime))
        assertNotEquals(win.roundId, timeout.roundId)
        assertEquals("robot_ex", timeout.bucket)
        assertEquals(1, timeout.outcomeCounts.indexOf(1))

        val events = runtime.log.filter(domain = KernelDomain.BATTLE, kind = KernelEventKinds.BATTLE_SAMPLE_OBSERVED)
        assertEquals(3, events.size)
        val payload = events.last().payload as BattleSamplePayload
        assertEquals(timeout.sampleId, payload.sample.sampleId)
        assertFalse(recorder.hasPendingAttempt())

        // Both submitted squads share one battle result, even when Start was pressed on an empty tab.
        val teams = listOf(team, listOf(roster.last().unitId))
        recorder.onNodeTransition()
        assertTrue(recorder.beginAttempt(context, teams.last(), LabyrinthCombatKind.BOSS, null, 1, 200_000,
            teamIndex = 2, plannedTeams = 2, submittedTeams = teams))
        recorder.completeAttempt(0, 245_000, runtime)
        val route = LabyrinthRouteJson(42, 1, 5, 1, false, false, "", emptyList(), emptyList(), emptyList())
        val episode = LabyrinthReplayExporter.fromJournalEvents(route, runtime.log.recent().takeLast(1))
        assertEquals(1, episode.battleSamples.size)
        assertEquals(teams, episode.battleTeamAttempts.map { it.teamUnitIds })
        assertEquals(listOf(1, 2), episode.battleTeamAttempts.map { it.teamIndex })
        assertEquals(listOf(false, false), episode.battleTeamAttempts.map { it.isContinuation })
        assertEquals(1, episode.battleTeamAttempts.map { it.sampleId }.distinct().size)
    }

    @Test fun duplicateTransactionFramesKeepOneDebitRewardAndScore() {
        val ledger = LabyrinthAlphaRupeeLedger()
        ledger.onShopCoinsObserved(5000, true, 100)
        repeat(2) {
            val time = 200L + it
            ledger.onShopPurchaseCommitted(1200, time, "purchase-1", "imprint", 31)
            ledger.onShopRefreshCommitted(300, 3450, time, "refresh-1", 31)
            ledger.onEventChoiceCommitted("11052", time, "event-1", 32, "BATTLE_CHALLENGE")
            ledger.onBattleWon(32, 3, LabyrinthCombatKind.EX, time, gameRemainingSec = 0.0, enhanceNodeIds = emptySet())
            ledger.onAssetsConfirmed(listOf("1001"), listOf("40003"), time, 32)
            ledger.onBlockCleared(32, 3, com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes.EVENT, true, time)
        }
        assertEquals(4050, ledger.currentBalance)
        assertEquals(-50, ledger.entries.last { it.kind == LedgerKind.BALANCE }.reconciliationDelta)
        assertEquals(1, ledger.entries.count { it.kind == LedgerKind.REFRESH })
        assertEquals(1, ledger.entries.count { it.kind == LedgerKind.EVENT_CHOICE })
        assertEquals(0, ledger.confirmedCounts().exWins)
        ledger.onShopRefreshCommitted(600, null, 300, "refresh-2", 33)
        ledger.onShopPurchaseCommitted(1000, 301, "purchase-2", "40001", 33)
        ledger.onShopRefreshCommitted(600, 3150, 302, "refresh-2", 33)
        assertEquals(2450, ledger.currentBalance)
        assertEquals(1, ledger.confirmedCounts().units)
        assertEquals(1, ledger.confirmedCounts().relics)
        assertEquals(setOf(3), ledger.confirmedCounts().areaIds(com.landosol.toolbox.labyrinth.kernel.planning.ScoreSettings.currentOfficial()))
    }

    @Test fun liveRecorderPreventsSlowWipeTimeoutFlipPreservesReviveAndUsesCatalogMeta() {
        val runtime = KernelRuntime()
        val recorder = LabyrinthShadowBattleRecorder()
        val roster = (1001..1005).map { id ->
            BattleRosterUnit(id * 100 + 1, LabyrinthRoleProfile(id.toString(), "Role$id"))
        }
        val team = roster.map { it.unitId }
        val context = BattleValueContext(
            questId = 770420801,
            area = 4,
            difficulty = 5,
            ownedUnits = roster,
            ruleContext = LabyrinthRoleDecisionContext(0),
            relicIds = listOf(50002),
            markStacks = List(5) { 0 },
            alphaRupee = 1200,
            reviveAvailable = true,
        )
        val sig = "b".repeat(64)
        val meta = BattleQuestCatalogMeta(bucket = "special_dual_ex", canonicalWaveSig = sig, dbVersion = "202611131613")

        // 1) Slow loading live BATTLE_FAILED (wall-clock >= 90s) must stay outcome=2 (wipe), NOT outcome=1 (timeout).
        assertTrue(recorder.beginAttempt(context, team, LabyrinthCombatKind.EX, null, labyrinthGuildId = 2, startedAtMillis = 1_000L, catalogMeta = meta))
        val slowWipe = requireNotNull(recorder.completeAttempt(resultCode = 1, observedAtMillis = 96_000L, runtime = runtime))
        assertEquals(listOf(0, 0, 1), slowWipe.outcomeCounts)
        assertEquals("special_dual_ex", slowWipe.bucket)
        assertEquals(sig, slowWipe.canonicalWaveSig)
        assertEquals("202611131613", slowWipe.dbVersion)

        // 2) Relic revive TWO_BUTTON failure preserves pending attempt and tags reviveTriggered=true on final completion.
        assertTrue(recorder.beginAttempt(context, team, LabyrinthCombatKind.EX, null, labyrinthGuildId = 2, startedAtMillis = 100_000L, catalogMeta = meta))
        recorder.markReviveTriggered()
        assertTrue(recorder.hasPendingAttempt())
        val revivedWin = requireNotNull(recorder.completeAttempt(resultCode = 0, observedAtMillis = 135_000L, runtime = runtime))
        assertEquals(listOf(1, 0, 0), revivedWin.outcomeCounts)

        val events = runtime.log.filter(domain = KernelDomain.BATTLE, kind = KernelEventKinds.BATTLE_SAMPLE_OBSERVED)
        assertEquals(2, events.size)
        val firstPayload = events[0].payload as BattleSamplePayload
        val secondPayload = events[1].payload as BattleSamplePayload
        assertFalse(firstPayload.damageObserved)
        assertEquals("wall_clock", firstPayload.timeSource)
        assertFalse(firstPayload.reviveTriggered)
        assertFalse(secondPayload.damageObserved)
        assertEquals("wall_clock", secondPayload.timeSource)
        assertTrue(secondPayload.reviveTriggered)

        assertEquals(95.0, slowWipe.realElapsedSec!!, 0.0)
        assertFalse(labyrinthShouldRecordShadowBattleAttempt(null, team))
        assertFalse(labyrinthShouldRecordShadowBattleAttempt(LabyrinthCombatKind.BOSS, emptyList()))
        assertTrue(labyrinthShouldRecordShadowBattleAttempt(LabyrinthCombatKind.BOSS, team))
        recorder.beginAttempt(context, team, LabyrinthCombatKind.BOSS, null, 2, 136_000L,
            teamIndex = 2, plannedTeams = 3, isContinuation = true)
        val timed = requireNotNull(recorder.completeAttempt(0, 140_000L, runtime, gameRemainingSec = 70.0))
        val journal = LoadedKernelJournal(KernelJournalSnapshot(traceId = "t", revision = 3, eventCount = 3,
            lastEventSeq = 3, updatedAtMillis = 140_000), runtime.log.filter(domain = KernelDomain.BATTLE))
        val exported = LabyrinthReplayExporter.extractBattleSamples(journal)
        assertEquals(false, exported[1].damageObserved)
        assertEquals(true, exported[1].reviveTriggered)
        assertEquals("wall_clock", exported[1].timeSource)
        assertNull(exported[1].gameRemainingSec)
        assertEquals(revivedWin.roundId, timed.roundId)
        assertEquals("game_timer", exported.last().timeSource)
        assertEquals(4.0, exported.last().realElapsedSec!!, 0.0)
        assertEquals(70.0, exported.last().gameRemainingSec!!, 0.0)
        assertEquals(2, exported.last().teamIndex)
        assertEquals(3, exported.last().plannedTeams)
        assertEquals(true, exported.last().isContinuation)
    }

    @Test fun rollbackUnplayedBlockRemovesGhostBattleWinsAndReplaysWalletBounds() {
        val ledger = LabyrinthAlphaRupeeLedger()
        ledger.onShopCoinsObserved(2000, confirmed = true, timestampMillis = 100L, blockId = 30L)
        ledger.onBattleWon(31L, 3, LabyrinthCombatKind.NORMAL, timestampMillis = 150L, observedGold = 500)
        ledger.onBlockCleared(31L, 3, com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes.NORMAL_BATTLE, false, 160L)
        val beforeGhostEvidence = ledger.walletEvidence()
        assertEquals(2500, ledger.currentBalance)
        assertEquals(1, ledger.confirmedCounts().normalWins)

        ledger.commit(LedgerEntry("enter:32", LedgerKind.NODE_ENTERED, 200L, 32L, 3,
            com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes.EX_BATTLE, fromBlockId = 31L))
        ledger.commit(LedgerEntry("win:32:attempt:s1", LedgerKind.BATTLE_ATTEMPT, 210L, 32L, 3, encounterKey = "win:32", outcome = "0"))
        ledger.onBattleWon(32L, 3, LabyrinthCombatKind.EX, timestampMillis = 220L, enhanceNodeIds = emptySet(), gameRemainingSec = 50.0, winningTeamIndex = 1)
        ledger.onBlockCleared(32L, 3, com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes.EX_BATTLE, true, 230L)
        assertEquals(1, ledger.confirmedCounts().exWins)
        val settings = com.landosol.toolbox.labyrinth.kernel.planning.ScoreSettings.currentOfficial()
        assertEquals(setOf(3), ledger.confirmedCounts().areaIds(settings))
        assertNotEquals(beforeGhostEvidence.maxBalance, ledger.walletEvidence().maxBalance)

        assertTrue(ledger.rollbackUnplayedBlock(32L))
        assertFalse(ledger.rollbackUnplayedBlock(32L))
        assertEquals(0, ledger.confirmedCounts().exWins)
        assertEquals(emptySet<Int>(), ledger.confirmedCounts().areaIds(settings))
        assertEquals(1, ledger.confirmedCounts().normalWins)
        assertTrue(ledger.entries.none { it.blockId == 32L })
        assertEquals(2500, ledger.currentBalance)
        assertEquals(beforeGhostEvidence.minBalance, ledger.walletEvidence().minBalance)
        assertEquals(beforeGhostEvidence.maxBalance, ledger.walletEvidence().maxBalance)
    }

    @Test fun openingRandomRelicUnidentifiedRelicUnknownRarityPurchaseAreaAwareUnrecognizedEventAndFinalBossBounds() {
        val ledger = LabyrinthAlphaRupeeLedger()
        ledger.onShopCoinsObserved(5000, confirmed = true, timestampMillis = 100L)
        assertNull(ledger.openingRandomRelicObserved())
        ledger.onAssetsConfirmed(listOf("1001", "1002"), listOf("40005", "50005"), timestampMillis = 110L, blockId = null, initial = true)
        assertEquals(false, ledger.openingRandomRelicObserved())
        // A later non-initial 1-star shop relic must not mark the opening 50005 grant as observed.
        ledger.onAssetsConfirmed(emptyList(), listOf("11002"), timestampMillis = 115L, blockId = 21L, initial = false)
        assertEquals(false, ledger.openingRandomRelicObserved())
        ledger.onAssetsConfirmed(emptyList(), listOf("11001"), timestampMillis = 118L, blockId = null, initial = true)
        assertEquals(true, ledger.openingRandomRelicObserved())
        assertEquals(2, ledger.confirmedCounts().units)
        assertEquals(4, ledger.confirmedCounts().relics)

        ledger.onUnidentifiedRelicAcquired("relic:unidentified:buy-1", timestampMillis = 120L, blockId = 41L)
        ledger.onUnidentifiedRelicAcquired("relic:unidentified:buy-1", timestampMillis = 121L, blockId = 41L)
        assertEquals(5, ledger.confirmedCounts().relics)

        ledger.onEstimatedPurchase(
            rarity = null,
            imprint = false,
            choice = false,
            nodes = setOf(21),
            relic40003 = false,
            now = 130L,
            txKey = "purchase:unknown-relic",
            itemId = null,
            blockId = 41L,
        )
        val unknownRelicPurchase = ledger.entries.last()
        assertEquals(-2850, unknownRelicPurchase.minGoldDelta)
        assertEquals(-1350, unknownRelicPurchase.maxGoldDelta)
        assertEquals(2150, ledger.walletEvidence().minBalance)
        assertEquals(3650, ledger.walletEvidence().maxBalance)

        // Unrecognized event bounds stay capped by the current floor's event pool.
        ledger.onShopCoinsObserved(3000, confirmed = true, timestampMillis = 200L)
        ledger.onEventChoiceCommitted(choiceId = null, timestampMillis = 210L, txKey = "event:area1-unknown", blockId = 12L, area = 1)
        val area1Unknown = ledger.entries.last()
        assertTrue(area1Unknown.uncertain)
        assertEquals(0, area1Unknown.minGoldDelta)
        assertEquals(500, area1Unknown.maxGoldDelta)
        assertEquals(3000, ledger.walletEvidence().minBalance)
        assertEquals(3500, ledger.walletEvidence().maxBalance)

        ledger.onShopCoinsObserved(3000, confirmed = true, timestampMillis = 220L)
        ledger.onEventChoiceCommitted(choiceId = null, timestampMillis = 230L, txKey = "event:area5-unknown", blockId = 52L, area = 5)
        val area5Unknown = ledger.entries.last()
        assertEquals(-4000, area5Unknown.minGoldDelta)
        assertEquals(8000, area5Unknown.maxGoldDelta)
        assertEquals(0, ledger.walletEvidence().minBalance)
        assertEquals(11_000, ledger.walletEvidence().maxBalance)

        // Difficulty 1 Area 3 final boss pays 0 coins when flagged as final boss.
        ledger.onShopCoinsObserved(1500, confirmed = true, timestampMillis = 300L)
        ledger.onBattleWon(308L, area = 3, kind = LabyrinthCombatKind.BOSS, timestampMillis = 310L,
            enhanceNodeIds = emptySet(), gameRemainingSec = 60.0, winningTeamIndex = 1, isFinalBoss = true)
        assertEquals(1500, ledger.currentBalance)
        assertEquals(0, ledger.entries.last().goldDelta)
    }

    @Test fun syntheticOcrUnknownEventMarksWalletUncertainAndAppliesAreaRange() {
        val ledger = LabyrinthAlphaRupeeLedger()
        ledger.onShopCoinsObserved(4000, confirmed = true, timestampMillis = 100L)
        assertEquals(4000, ledger.currentBalance)

        // Known 0-gold choices and symbolic arena choices must remain exact (not smeared as unknown).
        ledger.onEventChoiceCommitted("11081", timestampMillis = 110L, txKey = "event:11081", blockId = 21L, area = 2)
        assertEquals(4000, ledger.currentBalance)
        assertFalse(ledger.entries.last().uncertain)
        ledger.onEventChoiceCommitted("11112", timestampMillis = 115L, txKey = "event:11112", blockId = 22L, area = 2)
        assertEquals(4000, ledger.currentBalance)
        assertFalse(ledger.entries.last().uncertain)
        ledger.onEventChoiceCommitted("11122", timestampMillis = 120L, txKey = "event:11122", blockId = 23L, area = 2)
        assertEquals(4000, ledger.currentBalance)
        assertFalse(ledger.entries.last().uncertain)
        ledger.onEventChoiceCommitted("arena.normal", timestampMillis = 125L, txKey = "event:arena", blockId = 24L, area = 2)
        assertEquals(4000, ledger.currentBalance)
        assertFalse(ledger.entries.last().uncertain)

        // Synthetic OCR choice IDs like "ocr/<layout>/<uuid>/<slot>" must widen by the area gold range and clear exact balance.
        val syntheticChoice = "ocr/2/12345678-1234-1234-1234-1234567890ab/1"
        ledger.onEventChoiceCommitted(syntheticChoice, timestampMillis = 130L, txKey = "event:ocr-area2", blockId = 25L, area = 2)
        assertNull(ledger.currentBalance)
        val entry = ledger.entries.last()
        assertTrue(entry.uncertain)
        assertNull(entry.goldDelta)
        assertEquals(-2000, entry.minGoldDelta)
        assertEquals(2000, entry.maxGoldDelta)
        assertEquals(2000, ledger.walletEvidence().minBalance)
        assertEquals(6000, ledger.walletEvidence().maxBalance)
        assertNull(ledger.walletEvidence().masses)

        // Area 1 synthetic OCR choice respects Area 1's 0..500 cap (and 40009 70% acquisition modifier).
        val area1 = LabyrinthAlphaRupeeLedger()
        area1.onAssetsConfirmed(emptyList(), listOf("40009"), timestampMillis = 1L, blockId = null, initial = true)
        area1.onShopCoinsObserved(2500, confirmed = true, timestampMillis = 10L)
        area1.onEventChoiceCommitted("ocr/3/00000000-0000-0000-0000-000000000001/2", timestampMillis = 20L,
            txKey = "event:ocr-area1", blockId = 12L, area = 1)
        assertNull(area1.currentBalance)
        assertTrue(area1.entries.last().uncertain)
        assertEquals(0, area1.entries.last().minGoldDelta)
        assertEquals(350, area1.entries.last().maxGoldDelta)
        assertEquals(2500, area1.walletEvidence().minBalance)
        assertEquals(2850, area1.walletEvidence().maxBalance)
    }

    @Test fun capstoneRelicPricingAndUnidentifiedShopRelicReconciliation() {
        // 31006..35006 capstones carry DB rarity 3 but cost 9,999g base; regular 3-star relics stay 3,800g.
        for (capstone in listOf(31006, 32006, 33006, 34006, 35006)) {
            assertEquals(9999, LabyrinthAlphaRupeeLedger.estimatedShopItemPrice(
                rarity = 3, isRoleImprint = false, isChoiceImprint = false,
                enhanceNode21 = false, hasRelic40003 = false, relicId = capstone,
            ))
            // 25% node 21 + 10% relic 40003 = 65% of 9999 -> 6499.
            assertEquals(6499, LabyrinthAlphaRupeeLedger.estimatedShopItemPrice(
                rarity = 3, isRoleImprint = false, isChoiceImprint = false,
                enhanceNode21 = true, hasRelic40003 = true, relicId = capstone,
            ))
        }
        assertEquals(3800, LabyrinthAlphaRupeeLedger.estimatedShopItemPrice(
            rarity = 3, isRoleImprint = false, isChoiceImprint = false,
            enhanceNode21 = false, hasRelic40003 = false, relicId = 31001,
        ))
        assertEquals(3800, LabyrinthAlphaRupeeLedger.estimatedShopItemPrice(
            rarity = 3, isRoleImprint = false, isChoiceImprint = false,
            enhanceNode21 = false, hasRelic40003 = false, relicId = 30001,
        ))

        val ledger = LabyrinthAlphaRupeeLedger()
        ledger.onShopCoinsObserved(15_000, confirmed = true, timestampMillis = 100L, blockId = 40801L)
        ledger.onShelfObserved(listOf(
            LedgerShelfItem("slot:0", "RELIC", "AVAILABLE", "31006", null, false, 3),
            LedgerShelfItem("slot:1", "RELIC", "AVAILABLE", "31001", null, false, 3),
        ), blockId = 40801L, refreshIndex = 0, timestampMillis = 110L, edge = "full")
        val shelf = requireNotNull(ledger.observedShelf(40801L, 0))
        assertEquals(listOf(9999, 3800), shelf.map { it.basePrice })
        assertEquals(com.landosol.toolbox.labyrinth.kernel.planning.ShopItemKind.RELIC_4STAR, shelf[0].kind)
        assertEquals(com.landosol.toolbox.labyrinth.kernel.planning.ShopItemKind.RELIC_3STAR, shelf[1].kind)

        ledger.onEstimatedPurchase(rarity = 3, imprint = false, choice = false, nodes = emptySet(),
            relic40003 = false, now = 120L, txKey = "purchase:40801:120", itemId = "31006", blockId = 40801L,
            relicId = 31006)
        assertEquals(-9999, ledger.entries.last().goldDelta)
        assertEquals(5001, ledger.currentBalance)

        // Unidentified shop relic placeholder reconciles and tombstones when real relicId arrives via onAssetsConfirmed.
        val shopPlaceholderKey = "relic:unidentified:purchase:40801:200"
        assertTrue(ledger.onUnidentifiedRelicAcquired(shopPlaceholderKey, timestampMillis = 200L, blockId = 40801L))
        assertEquals(1, ledger.confirmedCounts().relics)
        assertTrue(ledger.onAssetsConfirmed(emptyList(), listOf("20001"), timestampMillis = 210L, blockId = 40801L))
        assertEquals(1, ledger.confirmedCounts().relics)
        assertEquals(listOf("20001"), ledger.entries.filter { it.kind == LedgerKind.RELIC }.map { it.itemId })
        assertFalse(ledger.onUnidentifiedRelicAcquired(shopPlaceholderKey, timestampMillis = 220L, blockId = 40801L))
        assertEquals(1, ledger.confirmedCounts().relics)
    }
}

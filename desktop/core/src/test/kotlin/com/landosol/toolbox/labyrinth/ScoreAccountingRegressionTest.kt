package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.automation.AutomationBackendResult
import com.landosol.toolbox.automation.AutomationSessionManager
import com.landosol.toolbox.automation.SessionBoundActionExecutor
import com.landosol.toolbox.labyrinth.kernel.*
import com.landosol.toolbox.labyrinth.kernel.planning.*
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.labyrinth.node.NodeTemplateSet
import com.landosol.toolbox.labyrinth.vision.*
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import com.landosol.toolbox.vision.NativeBitmap
import com.landosol.toolbox.vision.PixelImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.InvocationTargetException
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

class ScoreAccountingRegressionTest {
    @get:Rule val temp = TemporaryFolder()
    private val route = LabyrinthRouteJson(7, 3, 5, 1, false, false, "", emptyList(), emptyList(), emptyList())

    @Test fun arenaPrizesFollowTheFloorAndOnlyMapEncountersScoreWins() {
        val ledger = LabyrinthAlphaRupeeLedger()
        // Areas 1..5 map to 1105/1109/1113/1117/1117 (normal: 200/300/400/500/500, extreme: 300/450/600/750/750).
        for ((area, normalPrize, exPrize) in listOf(
            Triple(1, 200, 300), Triple(2, 300, 450), Triple(3, 400, 600), Triple(4, 500, 750), Triple(5, 500, 750),
        )) {
            val nBlock = area * 10000L + 201
            ledger.onEventChoiceCommitted("arena.normal", 1, "arena:n:$nBlock", nBlock)
            ledger.onBattleWon(nBlock, area, LabyrinthCombatKind.NORMAL, 2, enhanceNodeIds = emptySet(), gameRemainingSec = 40.0)
            assertEquals("area $area normal", normalPrize + 400, ledger.entries.last().goldDelta)
            assertEquals(BattleEncounterOrigin.EVENT, ledger.entries.last().battleOrigin)
            val eBlock = area * 10000L + 302
            ledger.onEventChoiceCommitted("arena.extreme", 3, "arena:e:$eBlock", eBlock)
            ledger.onBattleWon(eBlock, area, LabyrinthCombatKind.EX, 4, enhanceNodeIds = emptySet(), gameRemainingSec = 40.0)
            assertEquals("area $area extreme", exPrize + 700, ledger.entries.last().goldDelta)
            assertEquals(BattleEncounterOrigin.EVENT, ledger.entries.last().battleOrigin)
        }
        assertEquals(0, ledger.confirmedCounts().normalWins)
        assertEquals(0, ledger.confirmedCounts().exWins)
        // Unknown area (outside 1..5) falls back to the full 300..750 range.
        val unknownArea = LabyrinthAlphaRupeeLedger()
        unknownArea.onShopCoinsObserved(1000, true, 1)
        unknownArea.onEventChoiceCommitted("arena.extreme", 2, "arena:unknown", 99)
        unknownArea.onBattleWon(99, 0, LabyrinthCombatKind.EX, 3)
        assertEquals(1600, unknownArea.walletEvidence().minBalance)
        assertEquals(3550, unknownArea.walletEvidence().maxBalance)

        ledger.onShopCoinsObserved(2000, true, 5, 40801)
        ledger.onBattleWon(40801, 4, LabyrinthCombatKind.BOSS, 6)
        ledger.onEventChoiceCommitted("arena.extreme", 7, "next:arena", 50501)
        ledger.onBattleWon(50501, 5, LabyrinthCombatKind.EX, 8)
        ledger.onBattleWon(50601, 5, LabyrinthCombatKind.EX, 9)
        val evidence = ledger.walletEvidence()
        val observed = 2000 + 5985
        assertTrue(requireNotNull(evidence.minBalance) < observed && observed < requireNotNull(evidence.maxBalance))
        ledger.onShopCoinsObserved(observed, true, 10, 50701)
        assertEquals(1, ledger.confirmedCounts().exWins)

        for ((i, win) in listOf(
            LedgerEntry("legacy:event:arena", LedgerKind.BATTLE_WIN, 1),
            LedgerEntry("legacy:choice", LedgerKind.BATTLE_WIN, 1, choiceId = "11052"),
            LedgerEntry("legacy:key", LedgerKind.BATTLE_WIN, 1, encounterKey = "win:1:event:one"),
            LedgerEntry("legacy:node", LedgerKind.BATTLE_WIN, 1, blockId = 9),
        ).withIndex()) {
            val old = LabyrinthAlphaRupeeLedger()
            old.commit(LedgerEntry("enter:9", LedgerKind.NODE_ENTERED, 0, 9, blockType = Node.EVENT))
            old.commit(win.copy(battleKind = LabyrinthCombatKind.EX))
            assertEquals("legacy origin $i", 0, old.confirmedCounts().exWins)
        }
    }

    @Test fun eventRevisionsReconcileAgainstTheOriginalObservedBalance() {
        for ((id, child, delta) in listOf(Triple("13161", "event:2316", 2000),
                Triple("13141", "event:2314", 0), Triple("13141", "ITEM_REWARD_RELIC", 0))) {
            val ledger = LabyrinthAlphaRupeeLedger()
            ledger.onShopCoinsObserved(4000, true, 1)
            ledger.onEventChoiceCommitted(id, 2, "choice", 31, "NODE_SELECTION")
            assertEquals(500, ledger.entries.last().goldDelta)
            ledger.onShopCoinsObserved(6500, true, 3, 31)
            assertTrue(ledger.reviseEventChoice("choice", child, 4))
            assertFalse(ledger.reviseEventChoice("choice", child, 5))
            assertEquals(delta, ledger.entries.single { it.txKey == "choice" }.goldDelta)
            assertEquals(6500, ledger.currentBalance)
            assertEquals(2500 - delta, ledger.entries.last().reconciliationDelta)
        }
        // Fishing loss coin ITEM_REWARD keeps +500 (+350 with 40009) and never overwrites NODE_SELECTION to 0.
        for (with40009 in listOf(false, true)) {
            val expected = if (with40009) 350 else 500
            val direct = LabyrinthAlphaRupeeLedger()
            if (with40009) direct.onAssetsConfirmed(emptyList(), listOf("40009"), 1, null, initial = true)
            direct.onEventChoiceCommitted("13141", 2, "fish-loss", 31, "ITEM_REWARD_COIN")
            assertEquals(expected, direct.entries.single { it.txKey == "fish-loss" }.goldDelta)

            val afterMap = LabyrinthAlphaRupeeLedger()
            if (with40009) afterMap.onAssetsConfirmed(emptyList(), listOf("40009"), 1, null, initial = true)
            afterMap.onEventChoiceCommitted("13141", 2, "fish-loss", 31, "NODE_SELECTION")
            assertFalse(afterMap.reviseEventChoice("fish-loss", "ITEM_REWARD_COIN", 3))
            assertFalse(afterMap.reviseEventChoice("fish-loss", "ITEM_REWARD", 4))
            assertEquals(expected, afterMap.entries.single { it.txKey == "fish-loss" }.goldDelta)
        }
        val paid = LabyrinthAlphaRupeeLedger()
        paid.onEventChoiceCommitted("11071", 1, "tablet", 7, "NODE_SELECTION")
        assertTrue(paid.reviseEventChoice("tablet", "ITEM_REWARD_RELIC", 2, confirmedDebit = 2000))
        assertEquals(-2000, paid.entries.single().goldDelta)
    }

    @Test fun allThreeLotteryChoicesPreserveWalletProbabilities() {
        for (id in 11101..11103) for (discount in listOf(false, true)) {
            val ledger = LabyrinthAlphaRupeeLedger()
            ledger.onShopCoinsObserved(5000, true, 1)
            if (discount) ledger.onAssetsConfirmed(emptyList(), listOf("40009"), 2, null, initial = true)
            ledger.onEventChoiceCommitted(id.toString(), 3)
            val low = if (discount) 700 else 1000
            val masses = mapOf(low to 2.0 / 3, low * 3 to 1.0 / 3)
            assertEquals(masses, ledger.entries.last().goldMasses)
            assertEquals(masses.mapKeys { 5000 + it.key }, ledger.walletEvidence().masses)
        }
    }

    @Test fun journalEpochsAndRevisionsReproduceTheEntireCheckpoint() {
        for (explicitReset in listOf(false, true)) {
            val runtime = KernelRuntime()
            val key = LabyrinthReplayExporter.runKey(route.enterId)
            val ledger = LabyrinthAlphaRupeeLedger { entry ->
                runtime.emit(KernelDomain.RUNTIME, KernelEventKinds.LEDGER_COMMITTED, RunLedgerPayload(key, entry))
            }
            ledger.onAssetsConfirmed(listOf("1101"), listOf("40001"), 1, null, true)
            ledger.reset(emitJournalMarker = explicitReset, now = 2)
            ledger.onOpening(3, emptySet(), 3)
            ledger.onAssetsConfirmed(listOf("1001"), listOf("40003"), 4, null, true)
            ledger.onEventChoiceCommitted("13161", 5, "choice", 40302, "NODE_SELECTION")
            ledger.onShopCoinsObserved(4000, true, 6, 40302)
            ledger.reviseEventChoice("choice", "event:2316", 7)
            val block = 40402L
            ledger.commit(LedgerEntry("enter:$block", LedgerKind.NODE_ENTERED, 8, block))
            ledger.onShopPurchaseCommitted(500, 9, blockId = block)
            ledger.onShopRefreshCommitted(250, null, 10, blockId = block)
            ledger.onShelfObserved(emptyList(), block, 1, 11)
            ledger.onReviveConsumed("phantom", 12, block, 4)
            ledger.onEventChoiceCommitted("11021", 13, "phantom", block)
            ledger.onUnidentifiedRelicAcquired("relic:unidentified:drop", 14, block)
            ledger.onUnidentifiedUnitAcquired("unit:unidentified:drop", 14, block)
            assertTrue(ledger.rollbackUnplayedBlock(block, 40302))
            assertFalse(ledger.reviveConsumed())
            assertTrue(ledger.entries.none { it.blockId == block })
            // Unrelated confirmed assets on the same block must NOT greedily replace unidentified receipts.
            ledger.onAssetsConfirmed(listOf("1003"), listOf("20002"), 15, 40302)
            assertEquals(3, ledger.confirmedCounts().relics)
            assertEquals(3, ledger.confirmedCounts().units)
            // Explicit slot resolution upgrades in-place without double-counting or re-admitting the old key.
            assertTrue(ledger.resolveUnidentifiedUnit("unit:unidentified:drop", "1002", 16, 40302))
            assertTrue(ledger.resolveUnidentifiedRelic("relic:unidentified:drop", "20001", 16, 40302))
            assertFalse(ledger.onUnidentifiedRelicAcquired("relic:unidentified:drop", 17, 40302))
            assertEquals(3, ledger.confirmedCounts().relics)
            assertEquals(3, ledger.confirmedCounts().units)
            ledger.commit(LedgerEntry("end", LedgerKind.END, 18, outcome = "STOPPED"))
            ledger.supplementEndScore("end", 46800)
            val episode = LabyrinthReplayExporter.fromJournalEvents(route, runtime.log.recent())
            assertEquals(ledger.entries, episode.ledgerEntries)
            assertEquals(listOf("1001"), episode.initialState.initialCharacterIds)
            assertEquals(listOf(40003), episode.initialState.initialRelicIds)
            assertEquals(46800L, episode.settledScore)
            assertEquals("STOPPED", episode.endReason)
            val restored = LabyrinthAlphaRupeeLedger()
            episode.ledgerEntries.forEach(restored::commit)
            assertEquals(computeFinalScore(ScoreSettings.currentOfficial(), 5, ledger.confirmedCounts()),
                computeFinalScore(ScoreSettings.currentOfficial(), 5, restored.confirmedCounts()))
        }
    }

    @Test fun restoredShelvesReviveAndOpeningRequirementsRetainTheirEvidence() {
        val ledger = LabyrinthAlphaRupeeLedger()
        val pool = setOf("1001", "1002")
        val offer = LedgerShelfItem("1", "ROLE_IMPRINT", "AVAILABLE", null, "公主庆典", true, null,
            2340, "1001", pool, princessFestival = true)
        ledger.onShelfObserved(listOf(offer, offer.copy(slot = "2", choiceImprint = false)), 30, 0, 1, "full")
        val shelf = requireNotNull(ledger.observedShelf(30, 0))
        assertEquals(listOf(3600, 1800), shelf.map { it.basePrice })
        assertEquals(2340, shelf.first().observedPrice)
        assertEquals("1001", shelf.first().characterId)
        assertEquals(pool, shelf.first().choicePool)
        ledger.onEstimatedPurchase(null, true, true, emptySet(), false, 2, "purchase", null, 30, null)
        assertEquals(-3600, ledger.entries.last().minGoldDelta)
        assertEquals(-2800, ledger.entries.last().maxGoldDelta)
        assertFalse(labyrinthCanTriggerRevive(LabyrinthCombatKind.BOSS, false, true))
        assertTrue(labyrinthCanTriggerRevive(LabyrinthCombatKind.NORMAL, false, true))
        ledger.onReviveConsumed("win", 3, 30, 3)
        val resumed = LabyrinthAlphaRupeeLedger()
        ledger.entries.forEach(resumed::commit)
        assertTrue(resumed.reviveConsumed())
        assertFalse(labyrinthCanTriggerRevive(LabyrinthCombatKind.NORMAL, resumed.reviveConsumed(), true))
        repeat(2) { resumed.onBattleWon(30, 3, LabyrinthCombatKind.EX, 4, enhanceNodeIds = emptySet(),
            gameRemainingSec = 40.0, winningTeamIndex = 1) }
        assertFalse(resumed.entries.any { it.kind == LedgerKind.BATTLE_PAYOUT })
        assertTrue(labyrinthOpeningUnitsConfirmed(3, 3, 3))
        assertFalse(labyrinthOpeningUnitsConfirmed(5, 4, 3))
        assertTrue(labyrinthOpeningUnitsConfirmed(5, 4, 4))
    }

    private fun frame(page: LabyrinthEntryPageState, anchors: Map<String, Double> = emptyMap()) =
        LabyrinthEntryFrameResult(LabyrinthEntryPageObservation(page, 1.0, mapOf(page to 1.0),
            LabyrinthAnchorScores(anchors)), emptyList(), 0, frameWidth = 960, frameHeight = 540)

    /** The desktop action backend is replaced with an offline acknowledgement. */
    private inner class SessionFixture(scope: CoroutineScope, val root: File? = null) {
        var now = 1000L
        val manager = AutomationSessionManager()
        val host = LabyrinthEntryRecognitionSession(sessionManager = manager, actionScope = scope,
            actionExecutor = SessionBoundActionExecutor(manager) { AutomationBackendResult.Completed }, actionsAvailable = { true },
            captureActive = { true }, captureStop = {}, clock = { now }, journalDirectoryProvider = { root },
            processorFactory = { { error("synthetic observations only") } })
        fun field(name: String) = host.javaClass.getDeclaredField(name).apply { isAccessible = true }
        fun call(name: String, vararg args: Any?) = host.javaClass.declaredMethods.single {
            it.name.substringBefore('-') == name
        }.apply { isAccessible = true }.invoke(host, *args)
        val ledger get() = field("alphaRupeeLedger").get(host) as LabyrinthAlphaRupeeLedger
        suspend fun start() {
            assertTrue(host.startAutomation(runId = "fixture") is LabyrinthEntryRecognitionStartResult.Started)
            field("validatedRoute").set(host, route)
            call("bindLedger", route, false, false)
        }
        suspend fun feed(result: LabyrinthEntryFrameResult, advance: Long = 300) {
            now += advance
            val sessionId = requireNotNull(host.state.value.sessionId)
            suspendCoroutine { continuation: Continuation<Unit> ->
                try {
                    val value = call("processFrameResult", sessionId.value, result.copy(
                        relicRewardObservation = result.relicRewardObservation?.copy(capturedAtMillis = now),
                        relicEvidenceVersion = host.relicEvidenceVersion), 960, 540, now, continuation)
                    if (value !== COROUTINE_SUSPENDED) continuation.resume(Unit)
                } catch (e: InvocationTargetException) { continuation.resumeWithException(e.targetException) }
            }
        }
        fun node(id: Long, type: Int, area: Int = 3) {
            field("ledgerNode").set(host, LabyrinthMapNode(area, 2, 1, id, type, null, emptyList(), type == Node.BOSS))
        }
    }

    @Test fun fourJoinedRowsRejectGhostsAndUpgradeTheTimedOutSlot() = runTest {
        val pixels = IntArray(960 * 540) { -1 }
        for (top in listOf(146, 213, 280, 347)) for (y in top until top + 45) for (x in 265 until 310) {
            pixels[y * 960 + x] = 0xff676767.toInt()
        }
        val recognizer = LabyrinthCharacterRecognizer(LabyrinthCharacterIconMatcher(emptyList()))
        val blank = frame(LabyrinthEntryPageState.CHARACTER_JOINED)
        val slots = recognizer.recognizeJoinedCharacters(PixelImage(960, 540, pixels))
        assertEquals(4, slots.size)
        assertTrue(slots.all { it.occupied && it.characterId == null })
        fun view(ids: List<String?>) = blank.copy(characterMatches = slots.zip(ids).map { (slot, id) ->
            slot.copy(characterId = id, displayName = id, trusted = id != null)
        })
        val f = SessionFixture(this)
        f.start()
        try {
            f.node(30601, Node.LINK)
            f.feed(view(listOf("1301", "1002", "1003", null)))
            assertEquals(0, f.ledger.confirmedCounts().units)
            val stable = view(listOf("1001", "1002", "1003", null))
            repeat(2) { f.feed(stable) }
            assertEquals(3, f.ledger.confirmedCounts().units)
            f.feed(stable, 2500)
            assertEquals(4, f.ledger.confirmedCounts().units)
            assertTrue(f.ledger.entries.any { it.txKey.startsWith("unit:unidentified:30601:") })
            repeat(2) { f.feed(view(listOf("1001", "1002", "1003", "1004"))) }
            assertEquals(4, f.ledger.confirmedCounts().units)
            assertEquals(setOf("1001", "1002", "1003", "1004"), f.host.state.value.joinedCharacters.map { it.characterId }.toSet())
        } finally { f.host.stop() }
    }

    private fun itemReceipt(id: String?, detail: Boolean, text: String): LabyrinthEntryFrameResult {
        val width = 960
        val pixels = IntArray(width * 540) { -1 }
        val image = PixelImage(62, 62, IntArray(62 * 62) { i ->
            0xff000000.toInt() or ((32 + i % 110) shl 16) or ((48 + i / 62) shl 8) or 74
        })
        for (y in 0 until 62) for (x in 0 until 62) pixels[(150 + y) * width + 273 + x] = image[x, y]
        if (detail) for (y in 171..190) for (x in 650..670) pixels[y * width + x] = 0xff6496dc.toInt()
        val templates = listOfNotNull(id?.let { LabyrinthRelicTemplate(it, it, "加速", "1", "", image) })
        val recognizer = LabyrinthRelicRewardRecognizer(templates)
        var clock = 0L
        val resolver = LabyrinthRelicRewardResolver(recognizer, { bmp, done ->
            done(if (bmp.width == 240) "获得道具" else text)
        }, { clock })
        val bitmap = NativeBitmap.create(pixels, width, 540)
        val rgb = PixelImage(width, 540, pixels)
        val page = frame(LabyrinthEntryPageState.ITEM_REWARD, mapOf(EntryAnchorId.ITEM_REWARD_TITLE to .98,
            EntryAnchorId.ITEM_REWARD_CLOSE to .98))
        return try {
            var last = page
            repeat(15) {
                clock += 500
                last = resolver.resolve(bitmap, rgb, page, clock)
            }
            last
        } finally { bitmap.recycle() }
    }

    @Test fun ordinaryRewardRowsAndMidRunEffectsEnterOnlyTheCurrentCollection() = runTest {
        val f = SessionFixture(this)
        f.start()
        try {
            f.node(30301, Node.EVENT)
            val coin = itemReceipt("11001", true, "阿尔法金币×500")
            assertTrue(coin.relicRewardObservation!!.layoutComplete)
            assertTrue(coin.relicRewardObservation!!.relics.isEmpty())
            f.feed(coin)
            assertEquals(0, f.ledger.confirmedCounts().relics)
            for ((id, detail) in listOf("11001" to true, "11002" to false)) {
                val item = itemReceipt(id, detail, "合成遗物")
                assertEquals(id, item.relicRewardObservation!!.relics.single().relicId)
                repeat(3) { f.feed(item) }
            }
            val item = itemReceipt("11003", false, "合成遗物")
            val effect = item.copy(relicRewardObservation = item.relicRewardObservation!!.copy(kind = LabyrinthRelicRewardKind.RELIC_EFFECT))
            f.feed(frame(LabyrinthEntryPageState.UNKNOWN))
            repeat(3) { f.feed(effect) }
            assertEquals(3, f.ledger.confirmedCounts().relics)
            assertFalse(f.ledger.entries.any { it.initial })
            f.field("postBossStage").set(f.host, LabyrinthPostBossStage.WAITING_FOR_DAWN_HOME)
            val chest = itemReceipt("11004", true, "合成遗物")
            repeat(3) { f.feed(chest) }
            assertEquals(3, f.ledger.confirmedCounts().relics)
        } finally { f.host.stop() }
    }

    @Test fun directEventTimeoutBooksOneRelicUntilIdentityArrives() = runTest {
        val f = SessionFixture(this)
        f.start()
        try {
            f.node(40302, Node.EVENT)
            val choice = f.host.javaClass.declaredClasses.single { it.simpleName == "PendingLedgerChoice" }
                .declaredConstructors.single().apply { isAccessible = true }.newInstance(40302L, "1107", "11071", f.now)
            f.field("pendingLedgerChoice").set(f.host, choice)
            val unreadable = itemReceipt(null, true, "合成遗物")
            assertEquals(1, unreadable.relicRewardObservation!!.unrecognizedCandidateSlots.size)
            f.feed(unreadable)
            f.feed(unreadable, 2500)
            assertEquals(1, f.ledger.confirmedCounts().relics)
            assertTrue(f.ledger.entries.any { it.txKey.startsWith("relic:unidentified:event:40302:11071:") })
            val identified = itemReceipt("11001", true, "合成遗物")
            repeat(3) { f.feed(identified) }
            assertEquals(listOf("11001"), f.ledger.entries.filter { it.kind == LedgerKind.RELIC }.map { it.itemId })
            assertTrue(f.host.state.value.running)
        } finally { f.host.stop() }
    }

    @Test fun aScrolledJoinedListNeedsFreshStableRows() {
        val gate = LabyrinthJoinedPopup()
        val a = LabyrinthCharacterMatch("joined_first", "1001", "A", 1.0, EntryPixelRect(1, 1, 8, 8), moreJoinedRows = true)
        gate.observe(listOf(a), 1)
        gate.observe(listOf(a), 1)
        assertFalse(gate.complete)
        gate.observe(listOf(a), 2)
        assertTrue(gate.complete)
        gate.afterScroll(3)
        gate.observe(listOf(a), 4)
        gate.observe(listOf(a), 5)
        assertFalse(gate.complete)
        val b = a.copy(characterId = "1002", displayName = "B", moreJoinedRows = false)
        gate.observe(listOf(b), 6)
        assertFalse(gate.complete)
        gate.observe(listOf(b), 7)
        assertTrue(gate.complete)
        gate.afterClose()
        assertTrue(gate.stable.isEmpty())
    }

    @Test fun openingReceiptSelectsOnlyTheMatchingSnapshotAndRestoresSpentRevive() = runTest {
        val root = temp.newFolder()
        val relic = LabyrinthObservedRelic("50002", "合成遗物", "特殊", "0", "", 1.0, 1, 1)
        val unit = LabyrinthJoinedCharacter("1001", "角色", 0, 1.0, 1, 1)
        val stored = LabyrinthRunSnapshot("fixture", null, "ACTIVE", null, 0, listOf(unit), 1, listOf(relic),
            startedAt = 1, openingRelicReceipt = LabyrinthOpeningRelicReceipt(route.enterId, true))
        val store = object : LabyrinthRunStateStore {
            override suspend fun load(accountId: Long?) = stored
            override suspend fun begin(accountId: Long?, nowMillis: Long) = stored
            override suspend fun startNew(accountId: Long?, nowMillis: Long) = error("no opening picker")
            override suspend fun recordPage(accountId: Long?, page: String, characters: List<LabyrinthCharacterMatch>,
                nowMillis: Long, relics: List<LabyrinthRelicMatch>, replaceCharacters: Boolean, expectedStartedAt: Long?,
                relicStacks: Map<LabyrinthRelicMark, LabyrinthRelicStackRecord>?, openingRelicReceipt: LabyrinthOpeningRelicReceipt?) =
                error("no frame submitted")
        }
        val manager = AutomationSessionManager()
        var selected = route
        val host = LabyrinthEntryRecognitionSession(sessionManager = manager, actionScope = this,
            actionExecutor = SessionBoundActionExecutor(manager) { AutomationBackendResult.Completed },
            actionsAvailable = { true }, captureActive = { true }, captureStop = {}, processorFactory = { { error("offline") } },
            journalDirectoryProvider = { root }, routeLoader = { selected }, nodeTemplateLoader = { NodeTemplateSet(emptyMap()) },
            routeExecutionGate = { LabyrinthExecutionGateResult.Allowed(selected, "fixture") }, runStateStore = store)
        fun field(name: String) = host.javaClass.getDeclaredField(name).apply { isAccessible = true }
        val ledger = field("alphaRupeeLedger").get(host) as LabyrinthAlphaRupeeLedger
        repeat(3) { pass ->
            if (pass == 2) selected = route.copy(enterId = route.enterId + 1)
            assertTrue(host.startAutomation() is LabyrinthEntryRecognitionStartResult.Started)
            try {
                if (pass == 2) {
                    assertTrue(host.state.value.observedRelics.isEmpty())
                    assertTrue(host.state.value.joinedCharacters.isEmpty())
                    assertEquals(0, ledger.confirmedCounts().units)
                    assertFalse(field("battleRelicReviveConsumed").getBoolean(host))
                } else {
                    assertEquals(listOf(unit), host.state.value.joinedCharacters)
                    assertTrue(ledger.entries.filter { it.kind in setOf(LedgerKind.RELIC, LedgerKind.UNIT) }.all { it.initial })
                    if (pass == 0) ledger.onReviveConsumed("offline", 2, 31, 3)
                    else assertTrue(field("battleRelicReviveConsumed").getBoolean(host))
                }
            } finally { host.stop() }
        }
    }

    @Test fun scoreCollectorCanSettleAStoppedRunBeforeItReachesHome() = runTest {
        val f = SessionFixture(this)
        f.start()
        try {
            val scorePage = frame(LabyrinthEntryPageState.RUN_CLEAR_RESULT).copy(runResultScore = 46800)
            f.feed(scorePage)
            f.feed(scorePage, 2000)
        } finally { f.host.stop() }
        val end = f.ledger.entries.single { it.kind == LedgerKind.END }
        assertEquals("STOPPED", end.outcome)
        assertEquals(46800L, end.settledScore)
    }

    @Test fun sidecarScoreIsDurableWhileTheTerminalOutcomeIsStillPending() = runTest {
        val root = temp.newFolder()
        val f = SessionFixture(this, root)
        f.start()
        val trace = f.host.kernelRuntime.traceId
        try {
            f.host.supplementSettledScoreForRecord("run:fixture", 46800)
            val file = root.resolve("run-ledgers").listFiles()!!.single()
            val end = LabyrinthReplayExporter.replayJson.decodeFromString<List<LedgerEntry>>(file.readText()).single { it.kind == LedgerKind.END }
            assertNull(end.outcome)
            assertEquals(46800L, end.settledScore)
        } finally { f.host.stop() }
        val replay = LabyrinthReplayExporter.fromJournalEvents(route,
            KernelJournalReader.verifyAndLoad(KernelJournalSink.sessionDirFor(root, trace)).events)
        assertEquals(f.ledger.entries, replay.ledgerEntries)
        assertEquals(1, replay.ledgerEntries.count { it.kind == LedgerKind.END })
        assertEquals("STOPPED", replay.endReason)
        assertEquals(46800L, replay.settledScore)
    }

    @Test fun finalBossVictorySurvivesStopAndDelayedSidecarUpdatesTheOriginalTrace() = runTest {
        val root = temp.newFolder()
        val f = SessionFixture(this, root)
        f.start()
        val trace = f.host.kernelRuntime.traceId
        try {
            f.node(50801, Node.BOSS, 5)
            f.call("recordBattleVictory", f.now, LabyrinthCombatKind.BOSS, true)
            assertTrue(f.ledger.entries.any { it.txKey == "clear:50801" })
            assertTrue(f.ledger.entries.any { it.txKey == "area:5" })
        } finally { f.host.stop() }
        repeat(2) { f.host.supplementSettledScoreForRecord("run:fixture", 46800) }
        val episode = LabyrinthReplayExporter.fromJournalEvents(route,
            KernelJournalReader.verifyAndLoad(KernelJournalSink.sessionDirFor(root, trace)).events)
        val checkpoint = root.resolve("run-ledgers").listFiles()!!.single()
        val entries = LabyrinthReplayExporter.replayJson.decodeFromString<List<LedgerEntry>>(checkpoint.readText())
        assertEquals(entries, episode.ledgerEntries)
        assertEquals(46800L, episode.settledScore)
        assertEquals("STOPPED", episode.endReason)
    }

    @Test fun midRunTakeoverRestartPreservesDbSnapshotWithoutOpeningReceipt() = runTest {
        val root = temp.newFolder()
        val relic = LabyrinthObservedRelic("20001", "遗物", "加速", "1", "", 1.0, 1, 1)
        val unit = LabyrinthJoinedCharacter("1001", "角色", 0, 1.0, 1, 1)
        val stacks = mapOf(LabyrinthRelicMark.ACCELERATION to LabyrinthRelicStackRecord(4, LabyrinthRelicStackSource.MAP))
        var startNewCalls = 0
        var stored = LabyrinthRunSnapshot("fixture", null, "ACTIVE", null, 0, listOf(unit), 1, listOf(relic),
            startedAt = 1, relicStacks = stacks, openingRelicReceipt = null)
        val store = object : LabyrinthRunStateStore {
            override suspend fun load(accountId: Long?) = stored
            override suspend fun begin(accountId: Long?, nowMillis: Long) = stored
            override suspend fun startNew(accountId: Long?, nowMillis: Long): LabyrinthRunSnapshot {
                startNewCalls++
                stored = stored.copy(joinedCharacters = emptyList(), observedRelics = emptyList(), relicStacks = emptyMap(),
                    startedAt = nowMillis, openingRelicReceipt = null)
                return stored
            }
            override suspend fun recordPage(accountId: Long?, page: String, characters: List<LabyrinthCharacterMatch>,
                nowMillis: Long, relics: List<LabyrinthRelicMatch>, replaceCharacters: Boolean, expectedStartedAt: Long?,
                relicStacks: Map<LabyrinthRelicMark, LabyrinthRelicStackRecord>?, openingRelicReceipt: LabyrinthOpeningRelicReceipt?): LabyrinthRunSnapshot {
                stored = stored.copy(
                    joinedCharacters = LabyrinthRosterMerger.merge(stored.joinedCharacters, characters, nowMillis, replaceCharacters),
                    observedRelics = LabyrinthRelicMerger.merge(stored.observedRelics, relics, nowMillis),
                    openingRelicReceipt = openingRelicReceipt ?: stored.openingRelicReceipt,
                )
                return stored
            }
        }
        val midRunRoute = route.copy(currentBlockId = 30301L)
        var selected = midRunRoute
        val manager = AutomationSessionManager()
        val host = LabyrinthEntryRecognitionSession(sessionManager = manager, actionScope = this,
            actionExecutor = SessionBoundActionExecutor(manager) { AutomationBackendResult.Completed },
            actionsAvailable = { true }, captureActive = { true }, captureStop = {}, processorFactory = { { error("offline") } },
            journalDirectoryProvider = { root }, routeLoader = { selected }, nodeTemplateLoader = { NodeTemplateSet(emptyMap()) },
            routeExecutionGate = { LabyrinthExecutionGateResult.Allowed(selected, "fixture") }, runStateStore = store)
        fun field(name: String) = host.javaClass.getDeclaredField(name).apply { isAccessible = true }
        // Restart mid-run on same enterId with openingRelicReceipt == null: MUST preserve DB state & never call startNew.
        assertTrue(host.startAutomation() is LabyrinthEntryRecognitionStartResult.Started)
        try {
            assertEquals(listOf(unit), host.state.value.joinedCharacters)
            assertEquals(listOf(relic), host.state.value.observedRelics)
            assertFalse(field("storedAssetsFromPriorRun").getBoolean(host))
            assertEquals(0, startNewCalls)
            // Saving a new mid-run asset records openingRelicReceipt(enterId, complete=false) without wiping DB.
            val ledger = field("alphaRupeeLedger").get(host) as LabyrinthAlphaRupeeLedger
            val sessionId = requireNotNull(host.state.value.sessionId)
            val method = host.javaClass.declaredMethods.single { it.name.substringBefore('-') == "processFrameResult" }
                .apply { isAccessible = true }
            val match = LabyrinthCharacterMatch("joined_first", "1002", "角色2", 1.0, EntryPixelRect(1, 1, 8, 8), trusted = true)
            val joined = frame(LabyrinthEntryPageState.CHARACTER_JOINED).copy(characterMatches = listOf(match))
            repeat(2) { i ->
                suspendCoroutine { cont: Continuation<Unit> ->
                    val v = method.invoke(host, sessionId.value, joined, 960, 540, 2000L + i * 300L, cont)
                    if (v !== COROUTINE_SUSPENDED) cont.resume(Unit)
                }
            }
            assertEquals(0, startNewCalls)
            assertEquals(LabyrinthOpeningRelicReceipt(midRunRoute.enterId, false), stored.openingRelicReceipt)
            assertEquals(2, ledger.confirmedCounts().units)
        } finally { host.stop() }
        // Starting a NEW run (enterId + 1) after mid-run takeover now sees mismatched receipt and clears prior assets.
        selected = midRunRoute.copy(enterId = midRunRoute.enterId + 1)
        assertTrue(host.startAutomation() is LabyrinthEntryRecognitionStartResult.Started)
        try {
            assertTrue(host.state.value.joinedCharacters.isEmpty())
            assertTrue(host.state.value.observedRelics.isEmpty())
            assertTrue(field("storedAssetsFromPriorRun").getBoolean(host))
        } finally { host.stop() }
    }

    @Test fun fishingCoinLossKeepsFiveHundredGoldWhileFreeRoleAvoidsDoubleCountAndUnresolvedScrolls() = runTest {
        val f = SessionFixture(this)
        f.start()
        try {
            // 1) Fishing 13141 loss coin ITEM_REWARD commits +500 (never 0).
            f.node(50302, Node.EVENT, 5)
            val choiceCls = f.host.javaClass.declaredClasses.single { it.simpleName == "PendingLedgerChoice" }
                .declaredConstructors.single().apply { isAccessible = true }
            f.field("pendingLedgerChoice").set(f.host, choiceCls.newInstance(50302L, "1314", "13141", f.now))
            val coin = itemReceipt("11001", true, "阿尔法金币×500")
            f.feed(coin)
            assertEquals(500, f.ledger.entries.single { it.kind == LedgerKind.EVENT_CHOICE }.goldDelta)
            assertEquals("ITEM_REWARD_COIN", f.ledger.entries.single { it.kind == LedgerKind.EVENT_CHOICE }.outcome)

            // 2) EVENT_FREE_ROLE_CONFIRM + failed CHARACTER_JOINED recognition must not double-count.
            f.node(30301, Node.EVENT, 3)
            f.field("pendingEventFreeRoleConfirmIds").set(f.host, listOf("1047"))
            val unrecognized = LabyrinthCharacterMatch("joined_first", null, null, 0.0, EntryPixelRect(1, 1, 8, 8),
                trusted = false, occupied = true, moreJoinedRows = false)
            val joinedUnrecognized = frame(LabyrinthEntryPageState.CHARACTER_JOINED).copy(characterMatches = listOf(unrecognized))
            f.feed(joinedUnrecognized)
            f.feed(joinedUnrecognized, 2500)
            assertEquals(1, f.ledger.confirmedCounts().units)
            assertTrue(f.ledger.entries.none { it.txKey.startsWith("unit:unidentified:") })
            f.feed(frame(LabyrinthEntryPageState.NODE_SELECTION))
            assertTrue((f.field("freeRoleJoinedAccountedIds").get(f.host) as Set<*>).isEmpty())
        } finally { f.host.stop() }
    }

    @Test fun unresolvedJoinedSlotWithMoreRowsStillScrollsAndBooksRowFourSeparately() = runTest {
        val f = SessionFixture(this)
        f.start()
        try {
            f.node(30601, Node.LINK, 3)
            val topWithMore = frame(LabyrinthEntryPageState.CHARACTER_JOINED).copy(characterMatches = listOf(
                LabyrinthCharacterMatch("joined_first", null, null, 0.0, EntryPixelRect(1, 1, 8, 8),
                    trusted = false, occupied = true, moreJoinedRows = true),
                LabyrinthCharacterMatch("joined_second", "1002", "B", 1.0, EntryPixelRect(1, 10, 8, 8),
                    trusted = true, occupied = true, moreJoinedRows = true),
            ))
            f.feed(topWithMore)
            f.feed(topWithMore)
            f.feed(topWithMore, 2500) // timeout commits pre-scroll unidentified slot AND triggers scroll
            testScheduler.runCurrent()
            val afterScroll = frame(LabyrinthEntryPageState.CHARACTER_JOINED).copy(characterMatches = listOf(
                LabyrinthCharacterMatch("joined_first", "1004", "D", 1.0, EntryPixelRect(1, 1, 8, 8),
                    trusted = true, occupied = true, moreJoinedRows = false),
            ))
            f.feed(afterScroll)
            f.feed(afterScroll)
            // unidentified(pre-scroll joined_first) + 1002 + 1004 = 3 units (1004 did NOT clobber unidentified!).
            assertEquals(3, f.ledger.confirmedCounts().units)
            assertTrue(f.ledger.entries.any { it.txKey.startsWith("unit:unidentified:30601:") })
        } finally { f.host.stop() }
    }

    @Test fun inferredGuild2ReviveTriggersOnNonBossAndIsBlockedOnBoss() = runTest {
        val f = SessionFixture(this)
        f.start()
        try {
            val guild2Route = route.copy(guildId = 2,
                openingRelics = com.landosol.toolbox.protocol.labyrinth.LabyrinthOpeningRelicState(2, setOf(31)))
            f.field("validatedRoute").set(f.host, guild2Route)
            // 50002 is NOT in observedRelics, yet Guild 2 + node 31 infers revive availability.
            assertTrue(f.host.state.value.observedRelics.isEmpty())
            f.field("combatContext").set(f.host, LabyrinthCombatContext(LabyrinthCombatKind.EX))
            assertTrue(f.call("canTriggerRelic50002Revive") as Boolean)
            f.field("combatContext").set(f.host, LabyrinthCombatContext(LabyrinthCombatKind.BOSS))
            assertFalse(f.call("canTriggerRelic50002Revive") as Boolean)
            f.field("battleRelicReviveConsumed").setBoolean(f.host, true)
            f.field("combatContext").set(f.host, LabyrinthCombatContext(LabyrinthCombatKind.EX))
            assertFalse(f.call("canTriggerRelic50002Revive") as Boolean)
        } finally { f.host.stop() }
    }

    @Test fun unidentifiedShopRelicReconcilesWithoutDoubleCountAndCapstonePurchaseUses9999Price() = runTest {
        val root = temp.newFolder()
        val f = SessionFixture(this, root)
        f.start()
        val trace = f.host.kernelRuntime.traceId
        try {
            f.node(40801, Node.SHOP, 4)
            f.ledger.onShopCoinsObserved(15_000, confirmed = true, timestampMillis = f.now, blockId = 40801L)

            // 1) Unidentified shop relic booked via commitLedgerPurchase reconciles when real relicId is confirmed.
            val purchaseCls = f.host.javaClass.declaredClasses.single { it.simpleName == "LedgerPurchase" }
                .declaredConstructors.single().apply { isAccessible = true }
            f.field("ledgerPurchase").set(f.host, purchaseCls.newInstance("purchase:40801:1200", null, null, null))
            f.field("ledgerPurchaseIsRelic").setBoolean(f.host, true)
            f.call("commitLedgerPurchase", 1200L)
            assertEquals(1, f.ledger.confirmedCounts().relics)
            assertTrue(f.ledger.entries.any { it.txKey == "relic:unidentified:purchase:40801:1200" })

            // Confirming real relicId on the same shop block reconciles the placeholder instead of adding a 2nd relic.
            assertTrue(f.ledger.onAssetsConfirmed(emptyList(), listOf("20001"), 1300L, 40801L))
            assertEquals(1, f.ledger.confirmedCounts().relics)
            assertEquals(listOf("20001"), f.ledger.entries.filter { it.kind == LedgerKind.RELIC }.map { it.itemId })
            assertFalse(f.ledger.onUnidentifiedRelicAcquired("relic:unidentified:purchase:40801:1200", 1310L, 40801L))

            // 2) Buying an unidentified relic followed by a second identified relic keeps both (count == 2).
            f.field("ledgerPurchase").set(f.host, purchaseCls.newInstance("purchase:40801:1400", null, null, null))
            f.field("ledgerPurchaseIsRelic").setBoolean(f.host, true)
            f.call("commitLedgerPurchase", 1400L)
            f.field("ledgerPurchase").set(f.host, purchaseCls.newInstance("purchase:40801:1500", "31006", null, null))
            f.field("ledgerPurchaseIsRelic").setBoolean(f.host, true)
            f.call("commitLedgerPurchase", 1500L)
            assertEquals(3, f.ledger.confirmedCounts().relics)
            // Capstone 31006 purchase estimate must use 9,999g (not 3,800g) with known opening nodes = emptySet().
            val capstonePurchase = f.ledger.entries.single { it.txKey == "purchase:40801:1500" }
            assertEquals(-9999, capstonePurchase.minGoldDelta)
        } finally { f.host.stop() }
        // Journal replay reproduces the exact reconciled relic count without double-counting.
        val episode = LabyrinthReplayExporter.fromJournalEvents(route,
            KernelJournalReader.verifyAndLoad(KernelJournalSink.sessionDirFor(root, trace)).events)
        assertEquals(f.ledger.entries, episode.ledgerEntries)
        assertEquals(3, episode.ledgerEntries.count { it.kind == LedgerKind.RELIC })
    }

    @Test fun completionFrameShopPurchaseDoesNotSwallowEarlierUnidentifiedShopRelic() = runTest {
        val root = temp.newFolder()
        val f = SessionFixture(this, root)
        f.start()
        try {
            f.node(40801, Node.SHOP, 4)
            f.ledger.onShopCoinsObserved(15_000, confirmed = true, timestampMillis = f.now, blockId = 40801L)

            val purchaseCls = f.host.javaClass.declaredClasses.single { it.simpleName == "LedgerPurchase" }
                .declaredConstructors.single().apply { isAccessible = true }
            // Purchase A on block 40801 creates an unidentified shop relic placeholder.
            f.field("ledgerPurchase").set(f.host, purchaseCls.newInstance("purchase:40801:1200", null, null, null))
            f.field("ledgerPurchaseIsRelic").setBoolean(f.host, true)
            f.call("commitLedgerPurchase", 1200L)
            assertEquals(1, f.ledger.confirmedCounts().relics)
            assertTrue(f.ledger.entries.any { it.txKey == "relic:unidentified:purchase:40801:1200" })

            // Purchase B on the SAME shop block is identified on its SHOP_PURCHASE_COMPLETE frame.
            // It must record independently without stealing purchase A's unidentified placeholder.
            val shopDomain = f.field("shopDomain").get(f.host)
            val relicB = LabyrinthRelicMatch(
                slotId = "shop_item_1",
                relicId = "20002",
                displayName = "商店遗物B",
                attribute = null,
                attributeBonus = null,
                effect = null,
                confidence = 0.99,
                screenRect = EntryPixelRect(10, 10, 80, 80),
                iconRect = EntryPixelRect(10, 10, 80, 80),
                rarity = 2,
            )
            f.field("plannedShopPurchaseRelicId").set(f.host, "20002")
            f.field("pendingShopPurchase").set(f.host, relicB)
            shopDomain.javaClass.getDeclaredField("plannedPurchaseCounted").apply { isAccessible = true }.setBoolean(shopDomain, false)
            f.field("ledgerPurchase").set(f.host, purchaseCls.newInstance("purchase:40801:1400", "20002", false, false))
            f.field("ledgerPurchaseIsRelic").setBoolean(f.host, true)

            f.feed(frame(LabyrinthEntryPageState.SHOP_PURCHASE_COMPLETE))
            assertEquals(2, f.ledger.confirmedCounts().relics)
            assertTrue("purchase A placeholder must survive",
                f.ledger.entries.any { it.txKey == "relic:unidentified:purchase:40801:1200" && it.itemId == null })
            assertTrue("purchase B relic must be recorded",
                f.ledger.entries.any { it.txKey == "relic:20002" && it.itemId == "20002" })

            // Later confirmation of purchase A's real relicId still reconciles its placeholder cleanly (count stays 2).
            assertTrue(f.ledger.onAssetsConfirmed(emptyList(), listOf("20001"), 1600L, 40801L))
            assertEquals(2, f.ledger.confirmedCounts().relics)
            assertEquals(setOf("20001", "20002"),
                f.ledger.entries.filter { it.kind == LedgerKind.RELIC }.mapNotNull { it.itemId }.toSet())
        } finally { f.host.stop() }
    }
}

package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.*
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import org.junit.Assert.*
import org.junit.Test

class OfficialEconomyRegressionTest {
    private val settings = ScoreSettings.currentOfficial()
    private fun tile(id: Int, area: Int, type: Int, vararg next: Int) =
        LabyrinthMapNode(area, id, 1, id.toLong(), type, 77000000 + id, next.map(Int::toLong), next.isEmpty())
    private fun state(area: Int, gold: Int) = PlanningState(5, area, (1001..1015).mapTo(sortedSetOf()) { it.toString() },
        emptySet(), emptyMap(), 1, false, false, gold, enhanceNodeIds = emptySet())
    private val cheap = ShopItem("imprint", ShopItemKind.ROLE_IMPRINT, 1200)

    @Test fun replayDistinguishesAConfirmedEmptyListFromAmbiguousLegacyEmpty() {
        val json = LabyrinthReplayExporter.replayJson
        fun read(fields: String) = json.decodeFromString<LabyrinthReplayInitialStateJson>("""{"difficulty":5,$fields}""")
        assertNull(read(""""enhance_node_ids":null""").enhanceNodeIds)
        assertFalse(read(""""enhance_node_ids":[]""").enhancementListKnown)
        assertTrue(read(""""enhance_node_ids":[41]""").enhancementListKnown)
        val empty = read(""""enhance_node_ids":[],"enhancement_list_known":true""")
        assertTrue(empty.enhancementListKnown)
        assertEquals(emptyList<Int>(), empty.enhanceNodeIds)
    }

    @Test fun knownEnhancementsAndGuildOpeningNeverModifyAnInclusiveTotal() {
        assertEquals(1000, OpeningEconomy.from(1, emptySet()).gold)
        assertEquals(16, OpeningEconomy.alternatives(null).distinct().size)
        for (nodes in OpeningEconomy.alternatives(null) + listOf(setOf(1, 2))) {
            assertEquals(listOf(nodes), OpeningEconomy.alternatives(nodes))
            val economy = OpeningEconomy.from(3, nodes, 123)
            assertEquals(123 + if (11 in nodes) 1000 else 0, economy.gold)
            assertEquals(31 in nodes, 50003 in economy.relicIds)
            val price = ShopDiscountModel(economy.effects.shopDiscountPct == 25, true).price(2800)
            assertEquals(if (21 in nodes) 1820 else 2520, price)
            for ((kind, base) in listOf(LabyrinthCombatKind.NORMAL to 400, LabyrinthCombatKind.EX to 700)) {
                assertEquals(if (41 in nodes) base * 3 / 2 else base,
                    BattleIncomeRules.goldOnWin(kind, 1, 40.0, false, economy.effects))
            }
            val guild9 = OpeningEconomy.from(9, nodes, 123)
            assertEquals(economy.gold + 3000, guild9.gold)
            assertEquals(1000, OpeningEconomy.from(9, nodes, 123, openingTotal = 1000).gold)
            assertEquals(if (41 in nodes) 420 else 280, BattleIncomeRules.goldOnWin(LabyrinthCombatKind.NORMAL,
                1, 40.0, false, guild9.effects))
            assertEquals(2, settings.maxShopRefreshes)
            assertEquals(listOf(null, 300, 600, null, null), (-1..3).map(settings::refreshFeeOrNull))
        }
    }

    @Test fun sequentialMapExamsWeightTheSecondWinBySurvivalAtArrival() {
        val exams = listOf(BattleExam(1, 1, false, sequential = true), BattleExam(2, 1, true, sequential = true))
        val estimator = BattlePassEstimator { _, _ -> PassEstimate(.5, 1.0) }
        val state = state(1, 0)
        val expected = .5 * normalWinDeltaPts(settings, 5) + .25 * bossWinDeltaPts(settings, 5)
        assertEquals(expected, battleValue(state, exams, estimator), 1e-9)
    }

    @Test fun arenaPaysTimerAndAdjustedPrizeAndAwardsOnlyCollections() {
        val tree = officialEventTree(.8, .5, guild9 = true, hasBattleGoldBonus = true)
        val event = tree.getValue(1105)
        val initial = state(1, 0).copy(reviveAvailable = false)
        for ((option, gold, points) in listOf(Triple(event.first(), 707, 200L), Triple(event.last(), 1092, 600L))) {
            val win = option.branches.first()
            assertNull(win.battleKindWon)
            val after = applyEventBranch(initial, 0, win, settings)
            assertEquals(gold, after.alphaRupee)
            assertEquals(points, after.confirmedPts - initial.confirmedPts)
            assertFalse(after.concreteAssets)
            assertTrue(option.branches.last().terminalWipe)
            assertEquals(0, option.branches.last().goldDelta)
        }
        val effects = EnhancementEffects(setOf(41), setOf(40009))
        assertNull(BattleIncomeRules.goldOnWin(LabyrinthCombatKind.EX, 1, null, false, effects,
            BattleEncounterOrigin.EVENT, 210))
        val revive = evaluateEventOptions(initial.copy(reviveAvailable = true), listOf(event.last()),
            targetScore = initial.confirmedPts + 600, shopCurve = { 0.0 }).single()
        assertEquals(.75, revive.probReachTarget, 1e-12)
        assertEquals(.25, revive.outcomes.single { it.terminalWipe }.probability, 1e-12)
        assertTrue(revive.outcomes.filter { it.state.reviveUsed > 0 }.all { !it.state.reviveAvailable })
    }

    @Test fun eventReceiptsRetainSupportAndRefineOneEncounterOnce() {
        val ledger = LabyrinthAlphaRupeeLedger()
        ledger.onShopCoinsObserved(9000, true, 1)
        ledger.onEventChoiceCommitted("11073", 2, "free")
        assertEquals(mapOf(10500 to .5, 11000 to .5), ledger.walletEvidence().masses)
        assertNull(ledger.currentBalance)
        ledger.onShopPurchaseCommitted(1820, 3, "relic")
        assertEquals(8680, ledger.walletEvidence().minBalance)
        assertEquals(9180, ledger.walletEvidence().maxBalance)
        ledger.onShopCoinsObserved(9180, true, 4)
        ledger.onEventChoiceCommitted("11071", 5, "paid", confirmedDebit = 2000)
        ledger.onEventChoiceCommitted("11021", 6, "guild")
        ledger.onAssetsConfirmed(listOf("1184", "1807"), listOf("20001", "20001"), 6, 33)
        ledger.onEventChoiceCommitted("11051", 7, "event-1", 33)
        ledger.onBattleWon(33, 3, LabyrinthCombatKind.NORMAL, 8, eventInstance = "event-1", gameRemainingSec = 54.0, enhanceNodeIds = emptySet())
        ledger.onEventChoiceCommitted("11052", 9, "event-2", 33)
        repeat(3) { ledger.onBattleWon(33, 3, LabyrinthCombatKind.EX, 10, eventInstance = "event-2", gameRemainingSec = 54.0, enhanceNodeIds = emptySet()) }
        ledger.onBlockCleared(33, 3, Node.EVENT, false, 11)
        assertEquals(0, ledger.confirmedCounts().normalWins)
        assertEquals(0, ledger.confirmedCounts().exWins)
        assertEquals(1, ledger.confirmedCounts().units)
        assertEquals(1, ledger.confirmedCounts().relics)
        assertEquals(9260, ledger.currentBalance)
        ledger.onBattleWon(34, 3, LabyrinthCombatKind.EX, 12, enhanceNodeIds = setOf(41))
        assertNull(ledger.currentBalance)
        repeat(2) { ledger.onBattleWon(34, 3, LabyrinthCombatKind.EX, 13, observedGold = 1050) }
        assertEquals(10310, ledger.currentBalance)
        assertEquals(1, ledger.confirmedCounts().exWins)
        val resumed = LabyrinthAlphaRupeeLedger()
        ledger.entries.forEach(resumed::commit)
        resumed.onBattleWon(34, 3, LabyrinthCombatKind.EX, 14, observedGold = 1050)
        assertEquals(ledger.confirmedCounts(), resumed.confirmedCounts())
        assertEquals(ledger.walletEvidence().maxBalance, resumed.walletEvidence().maxBalance)
    }

    @Test fun familyOnlyArenaWinCountsExactlyOnceAndRetainsTheNumericPrizeRange() {
        val ledger = LabyrinthAlphaRupeeLedger()
        ledger.onShopCoinsObserved(1000, true, 1)
        ledger.onEventChoiceCommitted("arena.extreme", 2, "arena", 3)
        repeat(2) { ledger.onBattleWon(3, 1, LabyrinthCombatKind.EX, 3) }
        assertEquals(0, ledger.confirmedCounts().exWins)
        assertNull(ledger.currentBalance)
        assertEquals(1600, ledger.walletEvidence().minBalance)
        assertEquals(3100, ledger.walletEvidence().maxBalance)
        ledger.onBattleWon(3, 1, LabyrinthCombatKind.EX, 4, observedGold = 1050)
        assertEquals(2050, ledger.currentBalance)
    }

    @Test fun laterTimerRefinesBothEnhancementHypothesesAndAnActualPrizeReplacesTheEstimate() {
        val ledger = LabyrinthAlphaRupeeLedger()
        ledger.onOpening(1, null, 1)
        ledger.onOpening(1, null, 2, observedTotal = 1000)
        ledger.onBattleWon(7, 4, LabyrinthCombatKind.EX, 3)
        ledger.onBattleWon(7, 4, LabyrinthCombatKind.EX, 4, gameRemainingSec = 40.0)
        val evidence = ledger.walletEvidence()
        assertEquals(1700, evidence.minBalance)
        assertEquals(2050, evidence.maxBalance)
        for ((mask, balance) in evidence.enhancementBalances) {
            val expected = if (mask and 8 == 0) 1700 else 2050
            assertEquals(expected..expected, balance)
        }
        repeat(2) { ledger.onBattleWon(7, 4, LabyrinthCombatKind.EX, 5, observedGold = 1050) }
        assertEquals(2050, ledger.currentBalance)
        assertTrue(ledger.walletEvidence().enhancementBalances.keys.all { it and 8 != 0 })
        assertEquals(1, ledger.confirmedCounts().exWins)
    }

    @Test fun gateUsesTheActualFailureAndPassesEqualityEvenOnFloorOne() {
        val defaultConfig = ScoreTargetGateConfig()
        val strictConfig = ScoreTargetGateConfig(strictProbabilityScreening = true)
        fun gate(upper: Long, p: Double, target: Long = 50000, config: ScoreTargetGateConfig = defaultConfig) =
            applyScoreTargetGate(ScoreTargetStage.MID_RUN, target, 0,
                RouteDpResult(emptyList(), emptyMap(), 0.0, 1.0, p, 500.0, upper, 300, 1.0, emptyMap()),
                config, state(1, 1000))
        assertTrue(gate(49800, 1.0).reason.contains("上界"))
        assertFalse(gate(50000, 0.0).shouldRetire)
        assertFalse(gate(51000, .01).shouldRetire)
        assertTrue(gate(51000, .019, config = strictConfig).reason.contains("概率"))
        assertFalse(gate(51000, .02, config = strictConfig).shouldRetire)
        assertFalse(gate(0, 0.0, 0).shouldRetire)
    }

    @Test fun unchangedFutureRosterNeverRunsInferenceAndAnIdentifiedPurchaseCan() {
        val calls = mutableListOf<Pair<Int, Set<String>>>()
        val nn = BattlePassEstimator { s, exam -> calls += exam.area to s.ownedCharacterIds; PassEstimate(.98, 1.0) }
        val boss = tile(5, 5, Node.BOSS)
        for (floor in 3..4) {
            evaluateOfficialScoreRoute(listOf(boss).toPlanningRouteGraph(), 5, planningState = state(floor, 12345), passEstimator = nn)
        }
        assertTrue(calls.isEmpty())
        val knownRole = cheap.copy(characterId = "1077")
        val graph = listOf(tile(4, 4, Node.SHOP, 5), boss).toPlanningRouteGraph()
        val knownRelic = ShopItem("relic", ShopItemKind.RELIC_1STAR, 1800, relicId = 10001)
        val relicOnly = evaluateOfficialScoreRoute(graph, 5, planningState = state(4, 12345), passEstimator = nn,
            shelfModel = ShopShelfModel(listOf(1.0 to listOf(knownRelic))))
        assertTrue(5800L in relicOnly.dp.scoreDistribution)
        assertTrue(calls.isEmpty())
        evaluateOfficialScoreRoute(graph, 5, planningState = state(4, 12345), passEstimator = nn,
            shelfModel = ShopShelfModel(listOf(1.0 to listOf(knownRole))))
        assertTrue(calls.isNotEmpty())
        assertTrue(calls.all { it.first == 5 && "1077" in it.second })
        calls.clear()
        evaluateOfficialScoreRoute(listOf(tile(3, 5, Node.LINK, 5), boss).toPlanningRouteGraph(), 5,
            planningState = state(5, 12345), passEstimator = nn)
        assertTrue(calls.isEmpty())
    }

    @Test fun estimatedOpeningAndSupportedObservationsHaveOneNonIncreasingCeiling() {
        val ledger = LabyrinthAlphaRupeeLedger()
        ledger.commit(LedgerEntry("opening", LedgerKind.OPENING, 1, balanceAfter = 1000, estimated = true))
        val battle = tile(1, 3, Node.BOSS, 2)
        val shop = tile(2, 4, Node.SHOP, 3)
        val boss = tile(3, 5, Node.BOSS)
        val shelves = ShopShelfModel(listOf(1.0 to listOf(cheap)))
        for (nodes in listOf(setOf(11,21,31,41), null)) {
            val initial = state(3, 1000).copy(enhanceNodeIds = nodes, walletEvidence = ledger.walletEvidence())
            fun eval(route: List<LabyrinthMapNode>, s: PlanningState, pts: Long, target: Long) =
                evaluateOfficialScoreRoute(route.toPlanningRouteGraph(), 5, planningState = s,
                    confirmedPts = pts, shelfModel = shelves, targetScore = target).dp
            val before = eval(listOf(battle, shop, boss), initial, 0, 1)
            // First team, 40 game seconds, boosted once: opening 1000 plus 4050.
            val next = initial.copy(currentArea = 4, alphaRupee = 5050)
            val after = eval(listOf(shop, boss), next, 4800, 1)
            assertTrue("${before.hardUpperBound} >= ${after.hardUpperBound}", before.hardUpperBound >= after.hardUpperBound)
            assertTrue(after.hardUpperBound >= after.scoreDistribution.keys.max())
            assertEquals(after.hardUpperBound, eval(listOf(shop, boss), next, 4800, 0).hardUpperBound)
        }
    }

    @Test fun uncertaintyCrossingAGateKeepsTheRunAndDryRunSuppressesRetirement() {
        val shop = tile(1, 5, Node.SHOP, 2)
        val boss = tile(2, 5, Node.BOSS)
        val richOrPoor = WalletEvidence(1000, 1000, 500, 1500, mapOf(500 to .5, 1500 to .5), 2)
        val s = state(5, 0).copy(alphaRupee = null, walletEvidence = richOrPoor)
        val shelf = ShopShelfModel(listOf(1.0 to listOf(cheap)))
        val evaluation = evaluateMidRunScoreTarget(listOf(shop, boss), ScoreCounts(), 5, 4600, s, shelfModel = shelf)
        assertFalse(evaluation.gate.reason, evaluation.shouldRetire)
        assertTrue(evaluation.gate.reason.contains("未确认"))
        assertNull(evaluation.probReachTarget)
        val strict = evaluateMidRunScoreTarget(listOf(shop, boss), ScoreCounts(), 5, 4600, s, shelfModel = shelf,
            config = ScoreTargetGateConfig(strictProbabilityScreening = true))
        assertEquals(.495, requireNotNull(strict.probReachTarget), 1e-9)
        val impossible = evaluateMidRunScoreTarget(listOf(shop, boss), ScoreCounts(), 5, 10000, s, shelfModel = shelf)
        assertTrue(impossible.retireLive(false))
        assertFalse(impossible.retireLive(true))
    }

    @Test fun eventSelectionAndRedispatchUseTheSameIdsSlotsAndBalance() {
        val planner = com.landosol.toolbox.labyrinth.kernel.eventPlanner()
        val context = LabyrinthRunPlanningContext(true, 5, 3, emptyList(), 0, false, false, emptySet(),
            emptyMap(), 5000, passEstimator = null, cacheFingerprint = "rich", enhanceNodeIds = emptySet())
        val events = com.landosol.toolbox.labyrinth.kernel.realEvents()
        val families = setOf(1101,1102,1103,1104,1105,1107,1108,1109,1110,1111,1112,1113,1117,1315,2315,3315,1316,2316,3316)
        for (event in events.filter { it.id.toIntOrNull() in families }) {
            val frame = com.landosol.toolbox.labyrinth.kernel.observed(event)
            val choice = planner.decide(frame, emptySet(), LabyrinthRoleDecisionContext(0), emptyMap(),
                planningContext = context) as LabyrinthEventChoiceDecision.Select
            assertTrue(choice.toString(), choice.actionSafe)
            assertEquals(frame.choices.single { it.choice.id == choice.choiceId }.buttonRect, choice.buttonRect)
            assertEquals(choice, planner.revalidateDecision(choice, frame, emptySet(), emptySet(), context))
            if (event.id == "1107") {
                assertEquals("11071", choice.choiceId)
                val poor = context.copy(alphaRupee = 1550, cacheFingerprint = "poor")
                val live = planner.revalidateDecision(choice, frame, emptySet(), emptySet(), poor) as LabyrinthEventChoiceDecision.Select
                assertEquals("11073", live.choiceId)
            }
            val disabled = com.landosol.toolbox.labyrinth.kernel.observed(event, blue = 0.0)
            val check = planner.revalidateDecision(choice, disabled, emptySet(), emptySet(), context)
            assertFalse(check is LabyrinthEventChoiceDecision.Select && check.actionSafe)
        }
    }

    @Test fun receiptSupportTracksCookingSlotsAndAConfirmedOpeningReplacement() {
        val ledger = LabyrinthAlphaRupeeLedger()
        ledger.onOpening(1, null, 1)
        assertEquals(16, ledger.walletEvidence().enhancementBalances.size)
        ledger.onShopCoinsObserved(1000, true, 2)
        assertTrue(ledger.walletEvidence().enhancementBalances.keys.all { it and 1 == 0 })
        ledger.onEventChoiceCommitted("13151", 3, "cook", outcome = "event:2315")
        ledger.onEventChoiceCommitted("23152", 4, "take")
        assertEquals(1000, ledger.currentBalance)
        ledger.onEventChoiceCommitted("13161", 5, "slots", outcome = "event:2316")
        assertEquals(3000, ledger.currentBalance)
        ledger.onEventChoiceCommitted("23161", 6, "continue", outcome = "event:3316")
        assertEquals(5000, ledger.currentBalance)
        ledger.onEventChoiceCommitted("33162", 7, "cash-out")
        assertEquals(5000, ledger.currentBalance)
        ledger.onShopCoinsObserved(30000, true, 8)
        assertEquals(30000, ledger.walletEvidence().minBalance)
        assertEquals(30000, ledger.walletEvidence().maxBalance)
        assertEquals(25000, ledger.entries.last().reconciliationDelta)
    }

    @Test fun observedShelfRequiresACompletedScanOfTheSameVisitGeneration() {
        val ledger = LabyrinthAlphaRupeeLedger()
        val top = (1..3).map { LedgerShelfItem("slot$it", "RELIC", "AVAILABLE", "1000$it", null, false, 1) }
        val bottom = (1..3).map { LedgerShelfItem("slot$it", "ROLE_IMPRINT", "AVAILABLE", null, "坦克", false, null) }
        ledger.onShelfObserved(top, 3, 0, 1, "top")
        assertNull(ledger.observedShelf(3, 0))
        ledger.onShelfObserved(bottom, 3, 0, 2, "bottom")
        assertNull(ledger.observedShelf(3, 0))
        ledger.onShelfObserved(top + bottom, 3, 0, 2, "full")
        assertEquals(6, ledger.observedShelf(3, 0)!!.size)
        assertNull(ledger.observedShelf(3, 1))
        ledger.onShopPurchaseCommitted(1800, 3, blockId = 3)
        assertNull(ledger.observedShelf(3, 0))
    }

    @Test fun equalSizeAssetSwapsInvalidateTheLiveSnapshotFingerprint() {
        val relics = setOf(40003, 50003)
        val first = LabyrinthRunPlanningContext.assetFingerprint(setOf("1001", "1002"), relics)
        assertEquals(first, LabyrinthRunPlanningContext.assetFingerprint(setOf("1002", "1001"), relics.reversed().toSet()))
        assertNotEquals(first, LabyrinthRunPlanningContext.assetFingerprint(setOf("1002", "1003"), relics))
        assertNotEquals(first, LabyrinthRunPlanningContext.assetFingerprint(setOf("1001", "1002"), setOf(40003, 20001)))
    }

    @Test fun postThirdFloorShopKeepsFutureIncomeAndUsesOutcomeTime() {
        val closed = tile(1, 3, Node.SHOP, 2)
        val fight = tile(2, 3, Node.NORMAL_BATTLE, 3)
        val shop = tile(3, 5, Node.SHOP, 4)
        val boss = tile(4, 5, Node.BOSS)
        val graph = listOf(closed, fight, shop, boss).toPlanningRouteGraph()
        val s = state(3, 700).copy(enhanceNodeIds = setOf(41))
        val shelf = ShopShelfModel(listOf(1.0 to listOf(cheap)))
        fun solve(target: Long, seconds: Double): RouteDpResult {
            val model = BattlePassEstimator { _, exam ->
                assertEquals(3, exam.area)
                PassEstimate(1.0, 1.0, outcomes = listOf(BattleOutcome(1.0, BattleOutcomeResult.WIN,
                    1, 1, null, 40.0, 600, seconds)))
            }
            return evaluateOfficialScoreRoute(graph, 5, planningState = s, zeroRewardNodeIds = setOf(1),
                config = ScoreTargetGateConfig(lambdaRate = 0.0), passEstimator = model, shelfModel = shelf, targetScore = target).dp
        }
        val regular = solve(0, 10.0)
        val target = solve(1, 10.0)
        assertEquals(regular.scoreDistribution, target.scoreDistribution)
        assertEquals(regular.clearProb, target.probReachTarget, 1e-12)
        assertEquals(regular.expectedTimeSec, target.expectedTimeSec, 1e-9)
        assertEquals(regular.hardUpperBound, target.hardUpperBound)
        assertEquals(20.0, solve(1, 30.0).expectedTimeSec - target.expectedTimeSec, 1e-9)
        val after = evaluateOfficialScoreRoute(listOf(shop, boss).toPlanningRouteGraph(), 5,
            planningState = s.copy(currentArea = 5, alphaRupee = 1300), confirmedPts = 1400, shelfModel = shelf).dp
        assertTrue(target.hardUpperBound >= after.hardUpperBound)
        assertTrue(after.hardUpperBound >= after.scoreDistribution.keys.max())
    }

    @Test fun resolvedCursorCanStillHaveAnOpenFinalShelfAndRichWallet() {
        val shop = tile(1, 4, Node.SHOP, 2)
        val boss = tile(2, 5, Node.BOSS)
        val rich = state(4, 33600)
        val items = List(12) { cheap.copy(itemId = "offer-$it", characterId = (1100 + it).toString(), basePrice = 2800) }
        val visible = rich.copy(openShop = ShopVisitState(1, 2, items))
        // A synthetic empty distribution isolates the score available at the resolved cursor.
        val syntheticEmpty = ShopShelfModel(listOf(1.0 to emptyList()))
        fun bound(s: PlanningState, model: ShopShelfModel? = null, quantile: Double = 0.90) =
            evaluateMidRunScoreTargetOnDag(listOf(shop, boss), 1, ScoreCounts(),
                5, 1, s, shelfModel = model, config = ScoreTargetGateConfig(ceilingQuantile = quantile))!!.hardUpperBound
        assertEquals(4200L, bound(rich, syntheticEmpty))
        assertEquals(4200L + 12 * 200, bound(visible, syntheticEmpty))

        val unseen = rich.copy(openShop = ShopVisitState(1, 2, null))
        val specialStock = ShopShelfModel.unseenArea4.shelves.single().second
        val observed = unseen.copy(openShop = ShopVisitState(1, 2, specialStock))
        // Practical P90 unseen Area 4 ceiling matches observed special stock (30001 + 3 imprints = 5,200);
        // strict theoretical quantile=1.0 still covers up to 6 regular 3★ relics + 3 imprints (7,200).
        assertEquals(5200L, bound(unseen))
        assertEquals(7200L, bound(unseen, quantile = 1.0))
        assertEquals(5200L, bound(observed))
        val afterPurchase = observed.copy(alphaRupee = 29_800, relicIds = setOf(30001),
            openShop = ShopVisitState(1, 2, specialStock.filterNot { it.relicId == 30001 }))
        assertEquals(bound(observed), 400 + bound(afterPurchase))
    }

    @Test fun shopContinuationProjectsAllSupportedEnhancementsWhenTheListIsUnknown() {
        val graph = listOf(
            tile(1, 3, Node.SHOP, 2),
            tile(2, 3, Node.BOSS, 3),
            tile(3, 4, Node.SHOP, 4),
            tile(4, 5, Node.BOSS),
        ).toPlanningRouteGraph()
        val scanned = mutableSetOf<Set<Int>>()
        val model = BattlePassEstimator { s, exam ->
            val ids = requireNotNull(s.enhanceNodeIds)
            scanned += ids
            // 41 triggers a 3-team Area 3 Boss clear (0 team bonus vs 1-team +2,300g), lowering downstream shop score.
            val team = if (exam.area == 3 && 41 in ids) 3 else 1
            PassEstimate(1.0, team.toDouble(), outcomes = listOf(
                BattleOutcome(1.0, BattleOutcomeResult.WIN, team, team, null, 54.0, null, 20.0),
            ))
        }
        val cheapRelic = ShopShelfModel(listOf(1.0 to listOf(ShopItem("r1", ShopItemKind.RELIC_1STAR, 1800))))
        val planning = LabyrinthRunPlanningContext(true, 5, 3, emptyList(), 2, true, false, setOf(50003),
            emptyMap(), 0, passEstimator = model, cacheFingerprint = "enhancement-test", cursorBlockId = 1,
            remainingGraph = graph, regularShopShelfModel = cheapRelic)
        val state = planning.planningState(state(3, 0).ownedCharacterIds)
        val exit = ShopExitState(0, 0, state.ownedCharacterIds, state.relicIds, emptyMap(), false)
        val cfg = ScoreTargetGateConfig(shopPolicy = ShopPlanningPolicy(refreshEnabled = false, area4ShelfModel = cheapRelic))
        fun forecast(context: LabyrinthRunPlanningContext) =
            requireNotNull(officialShopContinuation(context, state, cfg))(exit)
        val unknown = forecast(planning)
        val supported = setOf(setOf(21, 31), setOf(11, 21, 31), setOf(21, 31, 41), setOf(11, 21, 31, 41))
        assertEquals(supported, scanned)
        val known = supported.map { forecast(planning.copy(enhanceNodeIds = it)) }
        assertEquals(known.minOf { it.expectedScore }, unknown.expectedScore, 1e-9)
        assertTrue(unknown.expectedScore < known.maxOf { it.expectedScore })
    }

    @Test fun eventContinuationKeepsSpentReviveAndAllowsALiveOrNewCharge() {
        val graph = listOf(tile(1, 4, Node.NORMAL_BATTLE, 2), tile(2, 5, Node.BOSS)).toPlanningRouteGraph()
        val planning = LabyrinthRunPlanningContext(true, 5, 4, emptyList(), 0, false, false, setOf(REVIVE_RELIC_ID),
            emptyMap(), 0, passEstimator = null, cacheFingerprint = "revive-test", enhanceNodeIds = setOf(31), guildId = 2)
        val spent = planning.planningState(emptySet())
        assertEquals(1, spent.reviveUsed)
        fun afterEvent(start: PlanningState, relics: List<Int> = emptyList()): Double {
            val option = EventOptionSpec(1, listOf(EventBranchSpec(relicIds = relics)))
            return evaluateEventOptions(start, listOf(option), targetScore = 1, continuation = { branch ->
                evaluateOfficialScoreRoute(graph, 5, planningState = branch,
                    config = ScoreTargetGateConfig(midRunNormalWinProb = .5, midRunBossWinProb = 1.0),
                    confirmedPts = branch.confirmedPts, scoreRemainder = branch.scoreRemainder, targetScore = 1).dp
            }).single().probReachTarget
        }
        assertEquals(.5, afterEvent(spent.copy(reviveUsed = 0)), 1e-9)
        assertEquals(.5, afterEvent(spent, listOf(REVIVE_RELIC_ID)), 1e-9)
        assertEquals(.75, afterEvent(spent.copy(reviveAvailable = true, reviveUsed = 0)), 1e-9)
        val beforeRelic = spent.copy(relicIds = emptySet(), reviveUsed = 0)
        assertEquals(.75, afterEvent(beforeRelic), 1e-9)
        assertEquals(.75, afterEvent(beforeRelic, listOf(REVIVE_RELIC_ID)), 1e-9)
    }
}

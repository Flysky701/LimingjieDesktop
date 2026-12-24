package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.LabyrinthRoutePolicy
import com.landosol.toolbox.labyrinth.WalletEvidence
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScoreTargetGateTest {
    private val official = ScoreSettings.currentOfficial()
    private val areaOneNodeThreeCounts = ScoreCounts(
        blocksCleared = BlockClears.Count(3),
        units = 5,
        relics = 2,
        normalWins = 1,
    )

    @Test
    fun `strict thresholds are inclusive and independent of elapsed time`() {
        val strict = ScoreTargetGateConfig(strictProbabilityScreening = true)
        val route = RouteDpResult(emptyList(), emptyMap(), 0.0, 1.0, .01, 10_000.0, 50_000, 300, 1.0, emptyMap())
        for ((stage, minimum) in listOf(ScoreTargetStage.OPENING to .01, ScoreTargetStage.MID_RUN to .02)) {
            fun retire(p: Double, config: ScoreTargetGateConfig) =
                applyScoreTargetGate(stage, 50_000, 0, route.copy(probReachTarget = p), config).shouldRetire
            assertFalse(retire(0.0, ScoreTargetGateConfig()))
            assertTrue(retire(Math.nextDown(minimum), strict))
            assertFalse(retire(minimum, strict))
        }
    }

    @Test
    fun `strict screening weights a rare affordable wallet before applying the threshold`() {
        val shop = LabyrinthMapNode(4, 1, 1, 1, Node.SHOP, null, emptyList(), true)
        val state = PlanningState(1, 4, emptySet(), emptySet(), emptyMap(), 1, false, false, null,
            enhanceNodeIds = emptySet(), walletEvidence = WalletEvidence(0, 0, 0, 1200, mapOf(0 to .99, 1200 to .01), 1))
        val shelf = ShopShelfModel(listOf(1.0 to listOf(ShopItem("imprint", ShopItemKind.ROLE_IMPRINT, 1200))))
        val forecast = evaluateMidRunScoreTarget(listOf(shop), ScoreCounts(), 1, 700, state,
            config = ScoreTargetGateConfig(strictProbabilityScreening = true), shelfModel = shelf)
        assertEquals(700L, forecast.hardUpperBound)
        assertEquals(.01, requireNotNull(forecast.probReachTarget), 1e-12)
        assertTrue(forecast.shouldRetire)
    }

    @Test
    fun `targetScore zero disables the gate`() {
        val graph = fullStandardFiveAreaMap().toPlanningRouteGraph()
        val evaluation = evaluateOpeningScoreTarget(graph, difficulty = 5, targetScore = 0L, settings = official)
        assertFalse(evaluation.shouldRetire)
        assertEquals(PlanningDecision.ACCEPT, evaluation.gate.decision)
    }

    @Test
    fun `standard five-area six-EX difficulty five map passes reachable target and rejects impossible target`() {
        val graph = fullStandardFiveAreaMap().toPlanningRouteGraph()
        val strictCeiling = ScoreTargetGateConfig(ceilingQuantile = 1.0, fallbackCeilingRemainingSec = 90.0)
        val reachable = evaluateOpeningScoreTarget(
            graph = graph,
            difficulty = 5,
            targetScore = 44_000L,
            settings = official,
            guildId = 1,
            enhanceNodeIds = setOf(21, 31),
        )
        assertFalse(reachable.gate.reason, reachable.shouldRetire)
        assertTrue("expectedScore=${reachable.expectedScore}", reachable.expectedScore > 0 && reachable.expectedScore < reachable.hardUpperBound)
        assertEquals(50_400L, reachable.hardUpperBound)

        val started = System.nanoTime()
        val formerTarget = evaluateOpeningScoreTarget(
            graph, 5, 50_000L, official, guildId = 1, enhanceNodeIds = setOf(21, 31), config = strictCeiling,
        )
        val openingElapsedMs = (System.nanoTime() - started) / 1_000_000.0
        assertEquals(50_400L, formerTarget.hardUpperBound)
        assertFalse(formerTarget.gate.reason, formerTarget.shouldRetire)
        val strict = strictCeiling.copy(strictProbabilityScreening = true)
        val strictGate = evaluateOpeningScoreTarget(graph, 5, 50_000L, official, guildId = 1,
            enhanceNodeIds = setOf(21, 31), config = strict)
        assertNull(formerTarget.probReachTarget)
        assertEquals(requireNotNull(strictGate.probReachTarget) < strict.minOpeningReachProb, strictGate.shouldRetire)
        assertEquals(5, formerTarget.bestRoute.last().area)
        println("standard 50000 opening: E=${formerTarget.expectedScore} U=${formerTarget.hardUpperBound} elapsedMs=$openingElapsedMs")

        val impossible = evaluateOpeningScoreTarget(
            graph = graph,
            difficulty = 5,
            targetScore = 70_000L,
            settings = official,
            guildId = 1,
            enhanceNodeIds = setOf(21, 31),
        )
        assertTrue(impossible.shouldRetire)
        assertTrue(impossible.gate.reason.contains("低于目标"))
    }

    @Test
    fun `weak three-EX opening fails target 50000 probability gate`() {
        val weakNodes = fullStandardFiveAreaMap(exCountInArea = mapOf(2 to 1, 3 to 1, 5 to 1))
        val graph = weakNodes.toPlanningRouteGraph()
        val evaluation = evaluateOpeningScoreTarget(
            graph = graph,
            difficulty = 5,
            targetScore = 50_000L,
            settings = official,
            guildId = 1,
            enhanceNodeIds = emptySet(),
            config = ScoreTargetGateConfig(strictProbabilityScreening = true),
        )
        assertTrue("expectedScore=${evaluation.expectedScore} prob=${evaluation.probReachTarget}", evaluation.shouldRetire)
    }

    @Test
    fun `early floor uses the gate without projecting an obscured roster into future fights`() {
        val remaining = fullStandardFiveAreaMap().drop(3)
        val config = ScoreTargetGateConfig(strictProbabilityScreening = true)
        val pessimisticEstimator = BattlePassEstimator { _, _ -> PassEstimate(pPass = 0.05, expectedTeams = 3.0) }
        for (observedUnits in 4..5) {
            for (target in listOf(44_000L, 46_000L)) {
                val evaluation = evaluateMidRunScoreTarget(
                    remainingRouteNodes = remaining,
                    confirmedCounts = areaOneNodeThreeCounts,
                    difficulty = 5,
                    targetScore = target,
                    planningState = areaOneNodeThreeState(observedUnits, target),
                    passEstimator = pessimisticEstimator,
                    settings = official,
                    config = config,
                )
                assertFalse(evaluation.usedModel)
                assertTrue(evaluation.hardUpperBound >= target)
                assertTrue(evaluation.expectedScore > evaluation.confirmedPts)
                if (evaluation.shouldRetire) assertTrue(requireNotNull(evaluation.probReachTarget) < config.minMidRunReachProb)
            }
        }
    }

    @Test
    fun `Area 1 still retires when the target exceeds the hard upper bound`() {
        val target = 75_000L
        val evaluation = evaluateMidRunScoreTarget(
            remainingRouteNodes = fullStandardFiveAreaMap().drop(3),
            confirmedCounts = areaOneNodeThreeCounts,
            difficulty = 5,
            targetScore = target,
            planningState = areaOneNodeThreeState(observedUnits = 5, targetScore = target),
            settings = official,
        )

        assertTrue(evaluation.hardUpperBound < target)
        assertTrue(evaluation.shouldRetire)
        assertTrue(evaluation.gate.reason.contains("低于目标"))
    }

    @Test
    fun `a known empty wallet still credits income at later spending shops`() {
        val target = 50_000L
        val remaining = fullStandardFiveAreaMap().drop(3)
        val withoutAreaThreeShop = remaining.map {
            if (it.area == 3 && it.blockType == Node.SHOP) it.copy(blockType = Node.START) else it
        }
        val state = areaOneNodeThreeState(observedUnits = 5, targetScore = target).copy(alphaRupee = 0)
        val evaluation = evaluateMidRunScoreTarget(remaining, areaOneNodeThreeCounts, 5, target, state, settings = official)
        val finalSpendingShopOnly = evaluateMidRunScoreTarget(
            withoutAreaThreeShop, areaOneNodeThreeCounts, 5, target, state.copy(remainingShops = 2), settings = official,
        )

        assertTrue(evaluation.hardUpperBound > finalSpendingShopOnly.hardUpperBound)
    }

    @Test
    fun `Area 3 anonymous acquisitions prevent current roster inference even on the same floor`() {
        val target = 44_000L
        val remaining = fullStandardFiveAreaMap().filter { it.area >= 3 }
        val config = ScoreTargetGateConfig()
        val estimatedExams = mutableListOf<BattleExam>()
        val estimator = BattlePassEstimator { _, exam ->
            estimatedExams += exam
            PassEstimate(pPass = 0.05, expectedTeams = 3.0)
        }
        fun evaluate(config: ScoreTargetGateConfig) = evaluateMidRunScoreTarget(
            remainingRouteNodes = remaining,
            confirmedCounts = ScoreCounts(
                areasCleared = AreaClears.Count(2),
                blocksCleared = BlockClears.Count(13),
                units = 8,
                relics = 5,
                normalWins = 3,
                exWins = 1,
            ),
            difficulty = 5,
            targetScore = target,
            planningState = PlanningState(
                difficulty = 5,
                currentArea = 3,
                ownedCharacterIds = (1..8).mapTo(linkedSetOf()) { "10%02d01".format(it) },
                relicIds = setOf(40003),
                markStacks = emptyMap(),
                remainingShops = 3,
                enhanceNode21 = true,
                reviveAvailable = false,
                targetScore = target,
            ),
            passEstimator = estimator,
            settings = official,
            config = config,
        )

        val evaluation = evaluate(config)
        assertFalse(evaluation.usedModel)
        assertTrue(estimatedExams.isEmpty())
        assertTrue(evaluation.hardUpperBound >= target)
        val hardOnly = evaluate(config.copy(strictProbabilityScreening = false))
        assertEquals(evaluation.hardUpperBound, hardOnly.hardUpperBound)
        assertFalse(hardOnly.shouldRetire)
    }

    @Test
    fun `post Area 5 shop hardUpperBound matches scoreCheckGate projectedClearScore exactly`() {
        val finalBoss = LabyrinthMapNode(
            area = 5,
            column = 8,
            row = 1,
            blockId = 508L,
            blockType = Node.BOSS,
            questId = 77050301,
            nextBlockIds = emptyList(),
            isAreaLastPoint = true,
        )
        val beforeFinalBoss = ScoreCounts(
            areasCleared = AreaClears.Ids(setOf(1, 2, 3, 4)),
            blocksCleared = BlockClears.ByArea(mapOf(1 to 6, 2 to 7, 3 to 7, 4 to 8, 5 to 7)),
            units = 32,
            relics = 16,
            normalWins = 6,
            exWins = 5,
            bossWins = 1,
        )
        val planningState = PlanningState(
            difficulty = 5,
            currentArea = 5,
            ownedCharacterIds = (1..32).mapTo(linkedSetOf()) { "10%02d01".format(it) },
            relicIds = setOf(40001, 50001),
            markStacks = emptyMap(),
            remainingShops = 0,
            enhanceNode21 = false,
            reviveAvailable = false,
            alphaRupee = 0,
            targetScore = 50_000L,
        )
        val gate50k = scoreCheckGate(official, 5, beforeFinalBoss, 50_000L)
        val eval50k = evaluateMidRunScoreTarget(
            remainingRouteNodes = listOf(finalBoss),
            confirmedCounts = beforeFinalBoss,
            difficulty = 5,
            targetScore = 50_000L,
            planningState = planningState,
            settings = official,
        )
        assertEquals(gate50k.projectedClearScore, eval50k.hardUpperBound)
        assertEquals(gate50k.shouldRetire, eval50k.shouldRetire)

        val impossibleTarget = gate50k.projectedClearScore + 200L
        val evalTooHigh = evaluateMidRunScoreTarget(
            remainingRouteNodes = listOf(finalBoss),
            confirmedCounts = beforeFinalBoss,
            difficulty = 5,
            targetScore = impossibleTarget,
            planningState = planningState.copy(targetScore = impossibleTarget),
            settings = official,
        )
        assertEquals(gate50k.projectedClearScore, evalTooHigh.hardUpperBound)
        assertTrue(evalTooHigh.shouldRetire)
    }

    @Test
    fun `mid-run gate responds to BattlePassEstimator win probabilities`() {
        val finalBoss = LabyrinthMapNode(
            area = 5,
            column = 8,
            row = 1,
            blockId = 508L,
            blockType = Node.BOSS,
            questId = 77050301,
            nextBlockIds = emptyList(),
            isAreaLastPoint = true,
        )
        val beforeFinalBoss = ScoreCounts(
            areasCleared = AreaClears.Ids(setOf(1, 2, 3, 4)),
            blocksCleared = BlockClears.ByArea(mapOf(1 to 6, 2 to 7, 3 to 7, 4 to 8, 5 to 7)),
            units = 45,
            relics = 24,
            normalWins = 6,
            exWins = 6,
            bossWins = 1,
        )
        val planningState = PlanningState(
            difficulty = 5,
            currentArea = 5,
            ownedCharacterIds = (1..35).mapTo(linkedSetOf()) { "10%02d01".format(it) },
            relicIds = emptySet(),
            markStacks = emptyMap(),
            remainingShops = 0,
            enhanceNode21 = false,
            reviveAvailable = false,
            alphaRupee = 0,
            targetScore = 50_000L,
        )
        val lowProbEstimator = BattlePassEstimator { _, _ -> PassEstimate(pPass = 0.01, expectedTeams = 3.0) }
        val highProbEstimator = BattlePassEstimator { _, _ -> PassEstimate(pPass = 0.95, expectedTeams = 1.0) }

        fun evaluate(
            estimator: BattlePassEstimator,
            config: ScoreTargetGateConfig = ScoreTargetGateConfig(),
        ) = evaluateMidRunScoreTarget(
            listOf(finalBoss), beforeFinalBoss, 5, 50_000L, planningState, estimator, official, config,
        )

        val lowEval = evaluate(lowProbEstimator)
        assertTrue(lowEval.usedModel)
        assertEquals(50_000.0, lowEval.expectedScore, 1e-9)
        assertEquals(50_000L, lowEval.hardUpperBound)
        assertFalse(lowEval.gate.reason, lowEval.shouldRetire)

        val softConfig = ScoreTargetGateConfig(strictProbabilityScreening = true)
        assertNull(lowEval.probReachTarget)
        val strictLow = evaluate(lowProbEstimator, softConfig)
        assertTrue(strictLow.usedModel)
        assertTrue(requireNotNull(strictLow.probReachTarget) < softConfig.minMidRunReachProb)
        assertTrue(strictLow.shouldRetire)
        val highEval = evaluate(highProbEstimator, softConfig)
        assertTrue(highEval.usedModel)
        assertFalse(highEval.shouldRetire)
    }

    @Test fun `five floor branched mid-run gate computes the exact bound without policy states or inference`() {
        val linear = fullStandardFiveAreaMap()
        fun ids(node: LabyrinthMapNode) = if (node.blockType == Node.START || node.isAreaLastPoint) {
            listOf(node.blockId)
        } else listOf(node.blockId, node.blockId + 1000, node.blockId + 2000)
        val byId = linear.associateBy { it.blockId }
        val map = linear.flatMap { node ->
            ids(node).mapIndexed { row, id ->
                val weaker = row != 0 && node.blockType == Node.EX_BATTLE
                node.copy(blockId = id, row = row + 1, blockType = if (weaker) Node.NORMAL_BATTLE else node.blockType,
                    questId = node.questId.takeUnless { weaker }, nextBlockIds = node.nextBlockIds.flatMap { ids(byId.getValue(it)) })
            }
        }
        val current = linear.first { it.area == 1 && it.column == 3 }
        val state = areaOneNodeThreeState(5, 50_000L).copy(alphaRupee = 1200, enhanceNodeIds = setOf(21, 31))
        val exactBoundConfig = ScoreTargetGateConfig(ceilingQuantile = 1.0, fallbackCeilingRemainingSec = 90.0)
        val reference = evaluateMidRunScoreTarget(linear.dropWhile { it != current }.drop(1),
            areaOneNodeThreeCounts, 5, 50_000L, state, config = exactBoundConfig, maxStates = 0)
        val estimator = BattlePassEstimator { _, _ -> error("The hard upper bound must not run model inference") }
        val started = System.nanoTime()
        val result = requireNotNull(evaluateMidRunScoreTargetOnDag(map, current.blockId,
            areaOneNodeThreeCounts, 5, 50_000L, state, estimator, config = exactBoundConfig, maxStates = 0))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
        println("Five-floor DAG (${map.size} nodes): hardUpperBound=${result.hardUpperBound}, elapsedMs=$elapsedMs")
        assertTrue("elapsedMs=$elapsedMs", elapsedMs < 500.0)
        assertEquals(reference.hardUpperBound, result.hardUpperBound)
        assertTrue(result.gate.reason, result.hardUpperBound >= 50_000L && !result.shouldRetire)
        assertTrue(result.gate.reason.contains("已达到目标"))
        assertFalse(result.usedModel)
        assertNull(result.probReachTarget)
    }

    @Test fun `unknown map normal uses capable planning estimator in both policy and marginal evaluation`() {
        val normal = LabyrinthMapNode(1, 1, 1, 1, Node.NORMAL_BATTLE, null, emptyList(), true)
        val state = areaOneNodeThreeState(3, 0).copy(alphaRupee = 0, enhanceNodeIds = emptySet())
        val exam = BattleExam(BattleExam.UNRECOGNIZED_QUEST, 1, false)
        val calls = mutableListOf<BattleExam>()
        val model = object : BattlePassEstimator {
            override val supportsUnknownNormal = true
            override fun estimate(state: PlanningState, exam: BattleExam): PassEstimate {
                calls += exam
                return PassEstimate(0.4, 1.0)
            }
        }
        val legacy = BattlePassEstimator { _, _ -> error("Legacy estimator received quest 0") }
        for ((estimator, expected) in listOf(model to 0.4, legacy to 0.995)) {
            val route = evaluateOfficialScoreRoute(listOf(normal).toFixedPlanningGraph(), 5,
                planningState = state, passEstimator = estimator)
            assertEquals(expected, route.dp.clearProb, 1e-12)
            assertEquals(estimator === model, route.usedModel)
            val marginal = requireNotNull(passProfile(state, listOf(exam), estimator))
            assertEquals(expected, marginal.pPass, 1e-12)
            assertEquals(estimator === model, marginal.usedModel)
        }
        assertEquals(listOf(exam.copy(maxTeams = 1), exam), calls)
    }

    @Test
    fun `hard gate selects highest expected feasible route instead of low expected max ceiling witness`() {
        // Branch A (2): deterministic LINK -> E = 1400, U = 1400 (highest E, fails target = 1500).
        // Branch B (3 -> 5): RELIC + SHOP(1800g 1-star relic) with Area 1 EVENT -> actually construct exact 3-way fork:
        // Use Area 1 START -> {2: RELIC (E=1300, U=1300), 3: EVENT(1110: 2/3*1000, 1/3*3000) -> 5: SHOP, 4: EVENT(1110) -> 6: LINK -> 7: SHOP}
        // Simpler deterministic/random 3-way fork at difficulty 1 (confirmed=0, enhanceNodeIds=emptySet, opening=500):
        // Branch A (2: LINK): 500 + 100(block) + 300(link) + 500(clear) = 1400 deterministic (E=1400, U=1400).
        // Branch B (3: EVENT -> 5: SHOP, 1800g relic): block(200) + clear(500) + event + shop -> feasible >= 1500, higher E than C.
        // Branch C (4: EVENT -> 6: SHOP -> 7: SHOP with empty/low-E or 2-step vs 1-step):
        // Even cleaner: Branch A = LINK (1400), Branch B = RELIC + EVENT (high E, U=1800), Branch C = EVENT + EVENT (lower E, higher U=2200).
        // Area 3 D1 (opening 500 + 2 blocks 200 + area clear 500 = 1200 base):
        // Branch A (2 -> 21): LINK -> LINK: E = 1800, U = 1800 (highest E, fails target = 2000).
        // Branch B (3 -> 31): LINK -> EVENT (1112 up to 5 units = +500): E ~ 1730, U = 2000 (highest E among feasible!).
        // Branch C (4 -> 41): EVENT -> EVENT: E ~ 1660, U = 2200 (max-ceiling witness, LOWER E than B!).
        val start = LabyrinthMapNode(3, 1, 1, 1, Node.START, null, listOf(2, 3, 4), false)
        val a1 = LabyrinthMapNode(3, 2, 1, 2, Node.LINK, null, listOf(21), false)
        val a2 = LabyrinthMapNode(3, 3, 1, 21, Node.LINK, null, emptyList(), true)
        val b1 = LabyrinthMapNode(3, 2, 2, 3, Node.LINK, null, listOf(31), false)
        val b2 = LabyrinthMapNode(3, 3, 2, 31, Node.EVENT, null, emptyList(), true)
        val c1 = LabyrinthMapNode(3, 2, 3, 4, Node.EVENT, null, listOf(41), false)
        val c2 = LabyrinthMapNode(3, 3, 3, 41, Node.EVENT, null, emptyList(), true)
        val graph = listOf(start, a1, a2, b1, b2, c1, c2).toPlanningRouteGraph()
        val config = ScoreTargetGateConfig(ceilingQuantile = 1.0, fallbackCeilingRemainingSec = 90.0)
        fun opening(target: Long, budget: Int) = evaluateOpeningScoreTarget(graph, 1, target,
            enhanceNodeIds = emptySet(), config = config, maxStates = budget)

        val unconstrained = opening(0, 50_000)
        assertEquals(listOf(1L, 2L, 21L), unconstrained.bestRoute.map { it.blockId })
        assertEquals(1800.0, unconstrained.expectedScore, 1e-9)

        val branchB = evaluateOpeningScoreTarget(listOf(start.copy(nextBlockIds = listOf(3)), b1, b2).toPlanningRouteGraph(),
            1, 0, enhanceNodeIds = emptySet(), config = config)
        val branchC = evaluateOpeningScoreTarget(listOf(start.copy(nextBlockIds = listOf(4)), c1, c2).toPlanningRouteGraph(),
            1, 0, enhanceNodeIds = emptySet(), config = config)
        assertTrue("Expected E(B)=${branchB.expectedScore} > E(C)=${branchC.expectedScore}", branchB.expectedScore > branchC.expectedScore)
        assertEquals(2000L, branchB.hardUpperBound)
        assertEquals(2100L, branchC.hardUpperBound)

        // Target 2000 eliminates Branch A (U=1800); must pick Branch B (highest E among feasible), NOT Branch C (max ceiling witness)!
        val feasible = opening(2000, 50_000)
        assertEquals(PlanningDecision.ACCEPT, feasible.gate.decision)
        assertEquals(listOf(1L, 3L, 31L), feasible.bestRoute.map { it.blockId })
        assertEquals(branchB.expectedScore, feasible.expectedScore, 1e-9)
        assertEquals(2100L, feasible.hardUpperBound)

        // Zero DP budget still returns a legal feasible witness route cleanly without crashing.
        val zeroBudget = opening(2000, 0)
        assertEquals(PlanningDecision.ACCEPT, zeroBudget.gate.decision)
        assertEquals(2100L, zeroBudget.hardUpperBound)
    }

    @Test
    fun `strict gate conservatively accepts indeterminate NaN probability without crashing`() {
        val indeterminate = RouteDpResult(
            bestRoute = emptyList(),
            scoreDistribution = emptyMap(),
            expectedScore = 51_000.0,
            clearProb = 0.9,
            probReachTarget = Double.NaN,
            expectedTimeSec = 120.0,
            hardUpperBound = 55_000L,
            numBuckets = 300L,
            bucketSize = 100.0,
            policy = emptyMap(),
        )
        assertEquals("未计算", formatReachProbability(Double.NaN))
        val decision = applyScoreTargetGate(
            ScoreTargetStage.OPENING,
            50_000L,
            0L,
            indeterminate,
            ScoreTargetGateConfig(strictProbabilityScreening = true),
        )
        assertEquals(PlanningDecision.ACCEPT, decision.decision)
        assertFalse(decision.shouldRetire)
    }

    @Test
    fun `strict mid-run fork chooses 2_1 percent at 55 seconds over 1_9 percent at 20 seconds`() {
        val start = LabyrinthMapNode(5, 1, 1, 1, Node.START, null, listOf(2, 3), false)
        val fast = LabyrinthMapNode(5, 2, 1, 2, Node.BOSS, 2, emptyList(), true)
        val slow = fast.copy(blockId = 3, row = 2, questId = 3)
        val state = PlanningState(5, 5, (1..5).map { it.toString() }.toSet(), emptySet(), emptyMap(),
            0, false, false, alphaRupee = 0, enhanceNodeIds = emptySet())
        fun model(fastHit: Double) = BattlePassEstimator { _, exam ->
            val (hit, time) = if (exam.questId == 2) fastHit to 20.0 else .021 to 55.0
            PassEstimate(hit, 1.0, outcomes = listOf(
                BattleOutcome(hit, BattleOutcomeResult.WIN, 1, 1, null, 54.0, 0, time),
                BattleOutcome(1 - hit, BattleOutcomeResult.WIPE, 1, null, null, null, 0, time)))
        }
        val nodes = listOf(start, fast, slow)
        fun evaluate(fastHit: Double, config: ScoreTargetGateConfig) = requireNotNull(
            evaluateMidRunScoreTargetOnDag(nodes, 1, ScoreCounts(), 5, 1000, state, model(fastHit), config = config))
        val strict = ScoreTargetGateConfig(strictProbabilityScreening = true)
        assertEquals(0.0, strict.lambdaRate, 0.0)
        val best = evaluate(.019, strict)
        assertEquals(listOf(1L, 3L), best.bestRoute.map { it.blockId })
        assertEquals(.021, requireNotNull(best.probReachTarget), 1e-12)
        assertEquals(55.0, best.expectedTimeSec, 1e-9)
        assertEquals(PlanningDecision.ACCEPT, best.gate.decision)
        val replan = requireNotNull(replanMidRunRouteFromCurrentNode(nodes, listOf(fast), 1, ScoreCounts(),
            5, 1000, state, model(.019), config = strict))
        assertTrue(replan.shouldSwitch)
        assertEquals(3L, replan.bestRemainingRoute.last().blockId)
        assertEquals(2L, evaluate(.021, strict).bestRoute.last().blockId)
        // Time is only a final tie-breaker; lambdaRate does not sacrifice hit/score to pick the shorter 1.9% branch.
        val weighted = evaluate(.019, strict.copy(lambdaRate = .0001))
        assertEquals(3L, weighted.bestRoute.last().blockId)
        assertEquals(PlanningDecision.ACCEPT, weighted.gate.decision)
    }

    @Test fun `a completed EX at a fork cannot satisfy the outstanding map EX deficit`() {
        val start = LabyrinthMapNode(5, 1, 1, 10, Node.EX_BATTLE, null, listOf(11, 12), false)
        val ex = start.copy(blockId = 11, column = 2, nextBlockIds = listOf(13))
        val link = ex.copy(blockId = 12, row = 2, blockType = Node.LINK)
        val end = link.copy(blockId = 13, column = 3, nextBlockIds = emptyList(), isAreaLastPoint = true)
        val nodes = listOf(start, ex, link, end)
        val state = PlanningState(5, 5, emptySet(), emptySet(), emptyMap(), 0, false, false, enhanceNodeIds = emptySet())
        val result = requireNotNull(replanMidRunRouteFromCurrentNode(nodes, listOf(link, end), 10,
            ScoreCounts(), 5, 0, state, remainingRequiredEx = 1))
        assertTrue(result.shouldSwitch)
        assertEquals(listOf(10L, 11L, 13L), result.bestRemainingRoute.map { it.blockId })
        assertTrue(buildForwardReachableGraph(nodes, 10, remainingRequiredEx = 2) == null)
        val unconstrained = requireNotNull(buildForwardReachableGraph(nodes, 10))
        assertEquals(2, unconstrained.children.getValue(unconstrained.starts.single()).size)
    }

    @Test fun `equal hit probability switches to the slower higher scoring fork`() {
        val start = LabyrinthMapNode(5, 1, 1, 1, Node.START, null, listOf(2, 3), false)
        val fast = LabyrinthMapNode(5, 3, 1, 2, Node.RELIC, null, emptyList(), true)
        val link = LabyrinthMapNode(5, 2, 2, 3, Node.LINK, null, listOf(4), false)
        val end = fast.copy(blockId = 4, row = 2)
        val state = PlanningState(5, 5, emptySet(), emptySet(), emptyMap(), 0, false, false, enhanceNodeIds = emptySet())
        val result = requireNotNull(replanMidRunRouteFromCurrentNode(listOf(start, fast, link, end), listOf(fast), 1,
            ScoreCounts(), 5, 100, state, config = ScoreTargetGateConfig(strictProbabilityScreening = true)))
        assertEquals(1.0, requireNotNull(result.probReachTarget), 0.0)
        assertEquals(result.probReachTarget, result.incumbentProbReachTarget)
        assertTrue(result.shouldSwitch)
        assertEquals(listOf(1L, 3L, 4L), result.bestRemainingRoute.map { it.blockId })
    }

    @Test
    fun `mid-run gate at Area 5 shop reflects alphaRupee wallet`() {
        val area5Shop = LabyrinthMapNode(5, 7, 1, 507L, Node.SHOP, null, listOf(508L), isAreaLastPoint = false)
        val area5Boss = LabyrinthMapNode(5, 8, 1, 508L, Node.BOSS, 77050301, emptyList(), isAreaLastPoint = true)
        val beforeShop = ScoreCounts(
            areasCleared = AreaClears.Ids(setOf(1, 2, 3, 4)),
            blocksCleared = BlockClears.ByArea(mapOf(1 to 6, 2 to 7, 3 to 7, 4 to 8, 5 to 6)),
            units = 40,
            relics = 21,
            normalWins = 6,
            exWins = 6,
            bossWins = 1,
        )
        val richState = PlanningState(
            difficulty = 5,
            currentArea = 5,
            ownedCharacterIds = emptySet(),
            relicIds = setOf(40003),
            markStacks = emptyMap(),
            remainingShops = 1,
            enhanceNode21 = true,
            reviveAvailable = false,
            alphaRupee = 10_000,
            targetScore = 50_000L,
        )
        val poorState = richState.copy(alphaRupee = 200)
        val richEval = evaluateMidRunScoreTarget(listOf(area5Shop, area5Boss), beforeShop, 5, 50_000L, richState, null, official)
        val poorEval = evaluateMidRunScoreTarget(listOf(area5Shop, area5Boss), beforeShop, 5, 50_000L, poorState, null, official)

        assertTrue("richUpper=${richEval.hardUpperBound} poorUpper=${poorEval.hardUpperBound}", richEval.hardUpperBound > poorEval.hardUpperBound)
        assertFalse(richEval.gate.reason, richEval.shouldRetire)
        assertTrue(poorEval.hardUpperBound < 50_000L)
        assertTrue(poorEval.shouldRetire)
    }

    @Test
    fun `opening evaluation completes well within 50ms latency budget`() {
        val graph = fullStandardFiveAreaMap().toPlanningRouteGraph()
        val first = System.nanoTime()
        evaluateOpeningScoreTarget(graph, difficulty = 5, targetScore = 50_000L, settings = official)
        println("opening warmup (unknown enhancements) = ${(System.nanoTime() - first) / 1_000_000.0} ms")
        val started = System.nanoTime()
        repeat(5) {
            evaluateOpeningScoreTarget(graph, difficulty = 5, targetScore = 50_000L, settings = official, guildId = 1, enhanceNodeIds = setOf(21, 31))
        }
        val avgMillis = (System.nanoTime() - started) / 5_000_000.0
        println("warm opening average = $avgMillis ms")
        assertTrue("avgOpeningDpMillis=$avgMillis", avgMillis < 50.0)
    }

    private fun areaOneNodeThreeState(observedUnits: Int, targetScore: Long): PlanningState = PlanningState(
        difficulty = 5,
        currentArea = 1,
        ownedCharacterIds = (1..observedUnits).mapTo(linkedSetOf()) { "10%02d01".format(it) },
        relicIds = setOf(40003),
        markStacks = emptyMap(),
        remainingShops = 3,
        enhanceNode21 = true,
        reviveAvailable = false,
        alphaRupee = null,
        targetScore = targetScore,
    )

    private fun fullStandardFiveAreaMap(
        exCountInArea: Map<Int, Int> = mapOf(2 to 1, 3 to 1, 4 to 2, 5 to 2),
    ): List<LabyrinthMapNode> {
        val templates = LabyrinthRoutePolicy.AREA_REQUIREMENTS
        val nodes = mutableListOf<LabyrinthMapNode>()
        var previousAreaLastId: Long? = null
        val ordered = mutableListOf<LabyrinthMapNode>()
        for ((area, cols) in templates) {
            var remainingEx = exCountInArea[area] ?: 0
            for (col in cols.keys.sorted()) {
                val baseType = cols.getValue(col)
                val type = if (baseType == Node.EX_BATTLE) {
                    if (remainingEx > 0) {
                        remainingEx--
                        Node.EX_BATTLE
                    } else {
                        Node.NORMAL_BATTLE
                    }
                } else {
                    baseType
                }
                val id = area * 100L + col
                val isAreaLast = col == cols.keys.max()
                val questId = when {
                    area == 3 && type == Node.BOSS -> 770330401
                    area == 5 && type == Node.BOSS -> 770530301
                    type == Node.EX_BATTLE -> 77000001 + area * 100 + col
                    else -> null
                }
                val node = LabyrinthMapNode(
                    area = area,
                    column = col,
                    row = 1,
                    blockId = id,
                    blockType = type,
                    questId = questId,
                    nextBlockIds = emptyList(),
                    isAreaLastPoint = isAreaLast,
                )
                ordered += node
            }
        }
        for (index in ordered.indices) {
            val current = ordered[index]
            val next = ordered.getOrNull(index + 1)
            val nextIds = if (next != null && next.area == current.area) listOf(next.blockId) else emptyList()
            nodes += current.copy(nextBlockIds = nextIds)
            previousAreaLastId = current.blockId
        }
        check(previousAreaLastId != null)
        return nodes
    }

    @Test
    fun `evaluateOfficialScoreRoute converts event gold via shop walletModel and values spending at the last reachable Area 4 shop`() {
        val nodes = listOf(
            LabyrinthMapNode(area = 2, column = 0, row = 1, blockId = 10L, blockType = Node.START, questId = null, nextBlockIds = listOf(20L, 21L), isAreaLastPoint = false),
            LabyrinthMapNode(area = 2, column = 1, row = 1, blockId = 20L, blockType = Node.EVENT, questId = null, nextBlockIds = listOf(30L), isAreaLastPoint = false),
            LabyrinthMapNode(area = 2, column = 1, row = 2, blockId = 21L, blockType = Node.CLEAR, questId = null, nextBlockIds = listOf(30L), isAreaLastPoint = false),
            LabyrinthMapNode(area = 2, column = 2, row = 1, blockId = 30L, blockType = Node.SHOP, questId = null, nextBlockIds = listOf(40L), isAreaLastPoint = false),
            LabyrinthMapNode(area = 2, column = 3, row = 1, blockId = 40L, blockType = Node.BOSS, questId = 77020301, nextBlockIds = emptyList(), isAreaLastPoint = true),
        ).toPlanningRouteGraph()
        val eval = evaluateOfficialScoreRoute(
            graph = nodes,
            difficulty = 5,
            settings = official,
            planningState = PlanningState(
                difficulty = 5,
                currentArea = 2,
                ownedCharacterIds = setOf("100101", "100201"),
                relicIds = emptySet(),
                markStacks = emptyMap(),
                remainingShops = 1,
                enhanceNode21 = false,
                reviveAvailable = false,
                alphaRupee = 800,
                targetScore = 0L,
            ),
            initialGold = 800,
        )
        assertTrue(20L in eval.dp.bestRoute.map { it.blockId })
        val eventPlusBossBaseOnly = scalePts(official, 5, (100L + 100L) + 100L + (500L + 100L + 1500L)).toDouble()
        assertTrue(
            "expected event+shop wallet conversion > base ($eventPlusBossBaseOnly), got ${eval.dp.expectedScore}",
            eval.dp.expectedScore > eventPlusBossBaseOnly,
        )

        val area4To5 = listOf(
            LabyrinthMapNode(area = 4, column = 0, row = 1, blockId = 100L, blockType = Node.START, questId = null, nextBlockIds = listOf(110L), isAreaLastPoint = false),
            LabyrinthMapNode(area = 4, column = 1, row = 1, blockId = 110L, blockType = Node.SHOP, questId = null, nextBlockIds = listOf(120L), isAreaLastPoint = false),
            LabyrinthMapNode(area = 4, column = 2, row = 1, blockId = 120L, blockType = Node.BOSS, questId = 77040301, nextBlockIds = listOf(130L), isAreaLastPoint = true),
            LabyrinthMapNode(area = 5, column = 0, row = 1, blockId = 130L, blockType = Node.BOSS, questId = 77050301, nextBlockIds = emptyList(), isAreaLastPoint = true),
        ).toPlanningRouteGraph()
        val area4Eval = evaluateOfficialScoreRoute(
            graph = area4To5,
            difficulty = 5,
            settings = official,
            planningState = PlanningState(
                difficulty = 5,
                currentArea = 4,
                ownedCharacterIds = (1..12).mapTo(linkedSetOf()) { "10%02d01".format(it) },
                relicIds = emptySet(),
                markStacks = emptyMap(),
                remainingShops = 1,
                enhanceNode21 = false,
                reviveAvailable = false,
                alphaRupee = 6000,
                targetScore = 0L,
            ),
            initialGold = 6000,
        )
        // There is no later spending opportunity on this suffix.
        val area4ZeroGoldEval = evaluateOfficialScoreRoute(
            graph = area4To5,
            difficulty = 5,
            settings = official,
            planningState = PlanningState(
                difficulty = 5,
                currentArea = 4,
                ownedCharacterIds = (1..12).mapTo(linkedSetOf()) { "10%02d01".format(it) },
                relicIds = emptySet(),
                markStacks = emptyMap(),
                remainingShops = 1,
                enhanceNode21 = false,
                reviveAvailable = false,
                alphaRupee = 0,
                targetScore = 0L,
            ),
            initialGold = 0,
        )
        assertTrue(area4Eval.dp.expectedScore > area4ZeroGoldEval.dp.expectedScore)
        assertTrue(area4Eval.dp.hardUpperBound > area4ZeroGoldEval.dp.hardUpperBound)
    }

    @Test
    fun `replanMidRunRouteFromCurrentNode switches at fork on live NN or rich wallet and respects hysteresis`() {
        val current = LabyrinthMapNode(
            area = 3,
            column = 1,
            row = 1,
            blockId = 200L,
            blockType = Node.CLEAR,
            questId = null,
            nextBlockIds = listOf(210L, 220L),
            isAreaLastPoint = false,
        )
        val riskyUpper = LabyrinthMapNode(
            area = 3,
            column = 2,
            row = 1,
            blockId = 210L,
            blockType = Node.EX_BATTLE,
            questId = 77030201,
            nextBlockIds = listOf(290L),
            isAreaLastPoint = false,
        )
        val saferShopLower = LabyrinthMapNode(
            area = 3,
            column = 2,
            row = 2,
            blockId = 220L,
            blockType = Node.SHOP,
            questId = null,
            nextBlockIds = listOf(290L),
            isAreaLastPoint = false,
        )
        val boss = LabyrinthMapNode(
            area = 3,
            column = 3,
            row = 1,
            blockId = 290L,
            blockType = Node.BOSS,
            questId = 77030301,
            nextBlockIds = emptyList(),
            isAreaLastPoint = true,
        )
        val allNodes = listOf(current, riskyUpper, saferShopLower, boss)
        val planningState = PlanningState(
            difficulty = 5,
            currentArea = 3,
            ownedCharacterIds = (1..8).mapTo(linkedSetOf()) { "10%02d01".format(it) },
            relicIds = setOf(40001),
            markStacks = emptyMap(),
            remainingShops = 1,
            enhanceNode21 = false,
            reviveAvailable = false,
            alphaRupee = 4000,
            targetScore = 0L,
        )
        val nnEstimator = BattlePassEstimator { _, exam ->
            when {
                exam.isEx -> PassEstimate(pPass = 0.25, expectedTeams = 1.0)
                exam.isBoss -> PassEstimate(pPass = 0.99, expectedTeams = 1.0)
                else -> PassEstimate(pPass = 1.0, expectedTeams = 1.0)
            }
        }
        // Under clear-conditioned expectation, low EX pass probability alone does NOT dilute EX's score below a weak shop.
        val noWipeSwitch = replanMidRunRouteFromCurrentNode(
            allMapNodes = allNodes,
            incumbentRemainingRoute = listOf(riskyUpper, boss),
            currentNodeId = 200L,
            confirmedCounts = ScoreCounts(areasCleared = AreaClears.Count(2)),
            difficulty = 5,
            targetScore = 0L,
            planningState = planningState.copy(alphaRupee = 0),
            passEstimator = nnEstimator,
            settings = official,
        )
        assertTrue(noWipeSwitch != null)
        assertTrue(noWipeSwitch!!.usedModel)
        assertFalse(noWipeSwitch.reason, noWipeSwitch.shouldSwitch)

        // With a rich wallet at the fork, the shop converts gold into >200 more expected clear points than EX (2800) and switches.
        val richShop = ShopShelfModel(listOf(1.0 to (1..8).map { ShopItem("r$it", ShopItemKind.RELIC_1STAR, 1800) }))
        val noRefresh = ScoreTargetGateConfig(shopPolicy = ShopPlanningPolicy(refreshEnabled = false))
        val replan = replanMidRunRouteFromCurrentNode(
            allMapNodes = allNodes,
            incumbentRemainingRoute = listOf(riskyUpper, boss),
            currentNodeId = 200L,
            confirmedCounts = ScoreCounts(areasCleared = AreaClears.Count(2)),
            difficulty = 5,
            targetScore = 0L,
            planningState = planningState.copy(alphaRupee = 14_400),
            passEstimator = nnEstimator,
            settings = official,
            config = noRefresh,
            shelfModel = richShop,
        )
        assertTrue(replan != null)
        assertTrue(replan!!.usedModel)
        assertTrue(replan.reason, replan.shouldSwitch)
        assertEquals(listOf(200L, 220L, 290L), replan.bestRemainingRoute.map { it.blockId })

        val noSwitchSamePath = replanMidRunRouteFromCurrentNode(
            allMapNodes = allNodes,
            incumbentRemainingRoute = listOf(saferShopLower, boss),
            currentNodeId = 200L,
            confirmedCounts = ScoreCounts(areasCleared = AreaClears.Count(2)),
            difficulty = 5,
            targetScore = 0L,
            planningState = planningState.copy(alphaRupee = 14_400),
            passEstimator = nnEstimator,
            settings = official,
            config = noRefresh,
            shelfModel = richShop,
        )
        assertTrue(noSwitchSamePath != null)
        assertFalse(noSwitchSamePath!!.shouldSwitch)

        // 200-pt hysteresis holds the incumbent when the alternative only improves expected score by <= 200 pts (3000 vs 2800).
        val narrowShop = ShopShelfModel(listOf(1.0 to (1..7).map { ShopItem("r$it", ShopItemKind.RELIC_1STAR, 1800) }))
        val hysteresisHold = replanMidRunRouteFromCurrentNode(
            allMapNodes = allNodes,
            incumbentRemainingRoute = listOf(riskyUpper, boss),
            currentNodeId = 200L,
            confirmedCounts = ScoreCounts(areasCleared = AreaClears.Count(2)),
            difficulty = 5,
            targetScore = 0L,
            planningState = planningState.copy(alphaRupee = 12_600),
            passEstimator = nnEstimator,
            settings = official,
            config = noRefresh,
            shelfModel = narrowShop,
        )
        assertTrue(hysteresisHold != null)
        assertTrue(hysteresisHold!!.expectedScore > hysteresisHold.incumbentExpectedScore)
        assertTrue(hysteresisHold.expectedScore - hysteresisHold.incumbentExpectedScore <= 200.0 + 1e-6)
        assertFalse(hysteresisHold.reason, hysteresisHold.shouldSwitch)
    }

    @Test
    fun `ceiling short-circuit rejects impossible targetScore without expanding DP states`() {
        val graph = fullStandardFiveAreaMap().toPlanningRouteGraph()
        var checks = 0
        // Budget of 0 would throw OfficialRouteSolverBudgetExceededException if DP expanded even 1 node.
        val eval = evaluateOpeningScoreTarget(
            graph = graph,
            difficulty = 5,
            targetScore = 90_000L,
            settings = official,
            guildId = 3,
            enhanceNodeIds = null,
            maxStates = 0,
            checkCancelled = { checks++ },
        )
        assertTrue(eval.shouldRetire)
        assertTrue(eval.hardUpperBound < 90_000L)
        assertTrue(eval.expectedScore.isNaN())
        assertTrue(eval.gate.reason.contains("低于目标"))
        assertTrue(checks > 0)
    }

    @Test
    fun `branching five-area six-EX four-shop guild-3 opening completes within budget`() {
        fun tile(area: Int, col: Int, row: Int, type: Int, vararg next: Long, questId: Int? = null) =
            LabyrinthMapNode(
                area = area,
                column = col,
                row = row,
                blockId = area * 100L + col * 10L + row,
                blockType = type,
                questId = questId,
                nextBlockIds = next.toList(),
                isAreaLastPoint = next.isEmpty(),
            )
        // Branching 5-area, 6-EX, 4-shop + event map modeled on live guild-3 openings.
        val nodes = listOf(
            // Area 1 (shop at col 5)
            tile(1, 1, 1, Node.START, 121L, 122L),
            tile(1, 2, 1, Node.NORMAL_BATTLE, 131L), tile(1, 2, 2, Node.EVENT, 131L),
            tile(1, 3, 1, Node.LINK, 141L, 142L),
            tile(1, 4, 1, Node.NORMAL_BATTLE, 151L), tile(1, 4, 2, Node.RELIC, 151L),
            tile(1, 5, 1, Node.SHOP, 161L),
            tile(1, 6, 1, Node.RELIC),
            // Area 2 (shop at col 6, 1 EX)
            tile(2, 1, 1, Node.START, 221L, 222L),
            tile(2, 2, 1, Node.LINK, 231L), tile(2, 2, 2, Node.NORMAL_BATTLE, 231L),
            tile(2, 3, 1, Node.RELIC, 241L),
            tile(2, 4, 1, Node.EX_BATTLE, 251L, questId = 77020401),
            tile(2, 5, 1, Node.LINK, 261L),
            tile(2, 6, 1, Node.SHOP, 271L),
            tile(2, 7, 1, Node.RELIC),
            // Area 3 (shop at col 6, 1 EX)
            tile(3, 1, 1, Node.START, 321L),
            tile(3, 2, 1, Node.NORMAL_BATTLE, 331L, 332L),
            tile(3, 3, 1, Node.RELIC, 341L), tile(3, 3, 2, Node.EVENT, 341L),
            tile(3, 4, 1, Node.LINK, 351L),
            tile(3, 5, 1, Node.EX_BATTLE, 361L, questId = 77030501),
            tile(3, 6, 1, Node.SHOP, 371L),
            tile(3, 7, 1, Node.BOSS, questId = 770330401),
            // Area 4 (shop at col 8, 2 EX, event)
            tile(4, 1, 1, Node.START, 421L),
            tile(4, 2, 1, Node.LINK, 431L, 432L),
            tile(4, 3, 1, Node.EX_BATTLE, 441L, questId = 77040301), tile(4, 3, 2, Node.NORMAL_BATTLE, 441L),
            tile(4, 4, 1, Node.EVENT, 451L),
            tile(4, 5, 1, Node.EX_BATTLE, 461L, questId = 77040501),
            tile(4, 6, 1, Node.NORMAL_BATTLE, 471L),
            tile(4, 7, 1, Node.LINK, 481L),
            tile(4, 8, 1, Node.SHOP),
            // Area 5 (shop at col 7, 2 EX)
            tile(5, 1, 1, Node.START, 521L),
            tile(5, 2, 1, Node.NORMAL_BATTLE, 531L),
            tile(5, 3, 1, Node.RELIC, 541L),
            tile(5, 4, 1, Node.EX_BATTLE, 551L, questId = 77050401),
            tile(5, 5, 1, Node.RELIC, 561L),
            tile(5, 6, 1, Node.EX_BATTLE, 571L, questId = 77050601),
            tile(5, 7, 1, Node.SHOP, 581L),
            tile(5, 8, 1, Node.BOSS, questId = 770530301),
        )
        val graph = nodes.toPlanningRouteGraph()
        val startNanos = System.nanoTime()
        val eval = evaluateOpeningScoreTarget(
            graph = graph,
            difficulty = 5,
            targetScore = 50_000L,
            settings = official,
            guildId = 3,
            enhanceNodeIds = null,
        )
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000.0
        println("branching 5-area 6-EX 4-shop guild-3 (unknown enhancements) = $elapsedMs ms, upper=${eval.hardUpperBound}, prob=${eval.probReachTarget}")
        assertTrue("expected non-zero upper bound", eval.hardUpperBound > 0L)
    }

    @Test
    fun `mid-run evaluation with targetScore zero computes real expectedScore and never retires`() {
        val ex = LabyrinthMapNode(5, 6, 1, 506L, Node.EX_BATTLE, 770520101, listOf(507L), false)
        val boss = LabyrinthMapNode(5, 7, 1, 507L, Node.BOSS, 770530301, emptyList(), true)
        val start = LabyrinthMapNode(5, 5, 1, 505L, Node.CLEAR, null, listOf(506L), false)
        val counts = ScoreCounts(areasCleared = AreaClears.Count(4), blocksCleared = BlockClears.Count(25), units = 12, relics = 6, exWins = 4)
        val state = PlanningState(5, 5, (1001..1006).map(Int::toString).toSet(), emptySet(), emptyMap(),
            0, false, false, alphaRupee = 0, enhanceNodeIds = emptySet())
        val lowPass = BattlePassEstimator { _, _ -> PassEstimate(pPass = 0.05, expectedTeams = 1.0) }

        val fixed = evaluateMidRunScoreTarget(listOf(ex, boss), counts, 5, 0L, state, lowPass, official)
        assertFalse(fixed.shouldRetire)
        assertNull(fixed.probReachTarget)
        assertTrue(fixed.expectedScore.isFinite())
        assertEquals(fixed.hardUpperBound.toDouble(), fixed.expectedScore, 1e-6)
        assertTrue(fixed.usedModel)

        val dag = requireNotNull(evaluateMidRunScoreTargetOnDag(listOf(start, ex, boss), 505L, counts, 5, 0L, state, lowPass, settings = official))
        assertFalse(dag.shouldRetire)
        assertNull(dag.probReachTarget)
        assertEquals(fixed.expectedScore, dag.expectedScore, 1e-6)
        assertEquals(fixed.hardUpperBound, dag.hardUpperBound)
        assertTrue(dag.usedModel)
    }
}

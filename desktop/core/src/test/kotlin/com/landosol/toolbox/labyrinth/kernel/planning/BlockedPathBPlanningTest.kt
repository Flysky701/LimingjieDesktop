package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.LabyrinthRoleProfile
import com.landosol.toolbox.labyrinth.kernel.strategy.*
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import org.junit.Assert.*
import org.junit.Test

class BlockedPathBPlanningTest {
    private val owned = (1001..1005).map(Int::toString).toSet()
    private val state = PlanningState(5, 1, owned, emptySet(), emptyMap(), 0, false, false,
        alphaRupee = 0, enhanceNodeIds = emptySet(), blockedCharacterIds = setOf("1183"))
    private val exam = BattleExam(42, 1, false, maxTeams = 1)
    private val seed = owned.map { it.toInt() * 100 + 1 }
    private val settings = ScoreSettings.currentOfficial()

    @Test fun blockedCollectionIsCanonicalAndOnlyJoinedCountMayIncreaseBattlePoints() {
        for (relics in listOf(emptySet(), setOf(50001), setOf(50010))) {
            val initial = state.copy(relicIds = relics)
            val calls = mutableListOf<PlanningState>()
            val model = object : SeedAwareBattlePassEstimator {
                override fun estimate(state: PlanningState, exam: BattleExam, seedTeams: List<List<Int>>): PassEstimate {
                    calls += state
                    assertEquals(owned, state.combatOwnedCharacterIds)
                    if (seedTeams.isNotEmpty()) assertEquals(listOf(seed), seedTeams)
                    return PassEstimate(state.ownedCharacterIds.size / 10.0, 1.0, selectedTeams = listOf(seed))
                }
            }
            val role = evaluateRoleChoices(initial, listOf("1184"), listOf(exam), model).single()
            val newState = awardCollections(initial, characterIds = listOf("1184"))
            assertEquals(owned + "1807", newState.ownedCharacterIds)
            assertTrue(role.isBlockedCandidate)
            assertEquals(settings.unitPts * settings.scoreRates.getValue(initial.difficulty) / 100.0, role.collectionDeltaPts, 0.0)
            assertEquals(if (relics.isEmpty()) listOf(initial) else listOf(initial, newState), calls)
            assertEquals(0.0, role.combatDeltaPts, 0.0)
            assertEquals(relics.isNotEmpty(), role.headcountRelicDeltaPts > 0.0)
            assertEquals(role.headcountRelicDeltaPts, role.battleDeltaPts, 0.0)
            assertEquals(role.collectionDeltaPts + role.battleDeltaPts, role.totalScore, 0.0)
            calls.clear()
            val duplicate = evaluateRoleChoices(newState, listOf("1183"), listOf(exam), model).single()
            assertEquals(0.0, duplicate.totalScore, 0.0)
            assertEquals(listOf(newState), calls)
            calls.clear()
            val option = EventOptionSpec(1, listOf(EventBranchSpec(characterIds = listOf("1183", "1184"))))
            val event = evaluateEventOptions(initial, listOf(option), listOf(exam), model).single()
            assertEquals(newState, event.nextState)
            assertEquals(role.battleDeltaPts, event.battleDeltaPts, 0.0)
            assertEquals(if (relics.isEmpty()) listOf(initial) else listOf(initial, newState), calls)
            calls.clear()
            evaluateEventOptions(initial, listOf(option.copy(branches = listOf(option.branches.single().copy(goldDelta = 100)))),
                listOf(exam), model)
            assertEquals(listOf(0, 100), calls.map { it.alphaRupee })
        }
    }

    private class RecordingModel : ContextualBattleValueEstimator {
        val contexts = mutableListOf<BattleValueContext>()
        val teams = mutableListOf<List<Int>>()
        var stateHeads = 0
        override val supportsUnknownNormal = true
        override fun stateValue(context: BattleValueContext) = 0.9.also { stateHeads++ }
        override fun stateValueRemTime(context: BattleValueContext) = 0.8.also { stateHeads++ }
        override fun estimateWithSource(context: BattleValueContext, candidates: List<List<Int>>): BattleValueEstimate {
            contexts += context
            teams += candidates
            return BattleValueEstimate(candidates.map { BattleValue(.6, .3, .1, .4, 0.0, .5) }, BattleValueSource.MODEL)
        }
    }

    private val profiles = (owned + "1006").associateWith { LabyrinthRoleProfile(it, it, position = 400) }

    @Test fun bossAndPartialNormalProjectBeforeProfileChecksFrontlineAndSeeds() {
        val model = RecordingModel()
        val estimator = ModelBattlePassEstimator(model, profiles, requireLeadVanguard = false)
        val boss = exam.copy(isBoss = true, maxTeams = 3)
        val blocked = setOf("1052", "1007", "1008", "1183", "1010")
        val full = state.copy(ownedCharacterIds = owned + blocked + "1184", blockedCharacterIds = blocked)
        val pass = requireNotNull(estimator.estimate(full, boss, listOf(seed.dropLast(1) + 105201)))
        assertEquals(listOf(seed), pass.selectedTeams)
        assertEquals(listOf(seed), model.teams)
        assertEquals(10, model.contexts.single().effectiveTotalJoinedUnitCount)
        assertEquals(owned, model.contexts.single().ownedUnits.map { it.profile.characterId }.toSet())
        val partial = full.copy(ownedCharacterIds = owned - "1005" + "1052")
        for (pool in listOf(partial, partial.copy(ownedCharacterIds = partial.combatOwnedCharacterIds))) {
            assertNull(estimator.estimate(pool, exam))
            assertEquals(listOf(seed.take(4)), estimator.estimate(pool, exam.copy(questId = 0))!!.selectedTeams)
            assertEquals(pool.ownedCharacterIds.size, model.contexts.last().effectiveTotalJoinedUnitCount)
        }
        val tank = LabyrinthRoleProfile("1052", "tank", roleClass = "掩护者", position = 100)
        val gated = ModelBattlePassEstimator(model, profiles + ("1052" to tank))
        val onlyBlockedTank = state.copy(ownedCharacterIds = profiles.keys + "1052", blockedCharacterIds = setOf("1052"))
        assertNull(gated.estimate(onlyBlockedTank, boss))
        assertNotNull(gated.estimate(onlyBlockedTank, exam.copy(questId = 0)))
        assertFalse(model.contexts.last().ruleContext.frontlineSurvivalGateEnabled)
    }

    @Test fun cacheOnlyAndBothRoutePathsRespectEvenAnUnacquiredBlockedRole() {
        val model = RecordingModel()
        val estimator = ModelBattlePassEstimator(model, profiles, requireLeadVanguard = false)
        val full = state.copy(ownedCharacterIds = profiles.keys, blockedCharacterIds = emptySet())
        val cached = estimator.cacheOnlyView()
        assertSame(estimator.estimateRouteState(full, exam), cached.estimate(full, exam))
        assertEquals(2, model.stateHeads)
        val blocked = full.copy(blockedCharacterIds = setOf("1184"))
        assertNull(estimator.estimateRouteState(blocked, exam))
        assertNull(cached.estimate(blocked, exam))

        val graph = listOf(LabyrinthMapNode(1, 1, 1, 1L, Node.NORMAL_BATTLE, exam.questId, emptyList(), true)).toPlanningRouteGraph()
        for (ceiling in listOf(true, false)) {
            estimator.clearCache()
            model.contexts.clear()
            val result = evaluateOfficialScoreRoute(graph, 5, planningState = blocked, passEstimator = estimator,
                config = ScoreTargetGateConfig(ceilingQuantile = if (ceiling) .9 else 1.0), ceilingOnly = ceiling)
            assertTrue(model.contexts.isNotEmpty())
            assertTrue(model.contexts.all { it.canonicalBlockedCharacterIds == setOf("1807") })
            if (!ceiling) assertEquals(.6, result.dp.clearProb, 1e-12)
        }
        assertEquals(2, model.stateHeads)
        val same = estimator.estimate(blocked, exam)
        assertSame(same, cached.estimate(blocked.copy(blockedCharacterIds = setOf("1183")), exam))
        val otherPolicy = blocked.copy(blockedCharacterIds = setOf("1006"))
        assertNull(cached.estimate(otherPolicy, exam))
        // Repeat the same formal route across accounts, including the anonymous opening cache.
        evaluateOfficialScoreRoute(graph, 5)
        model.contexts.clear()
        val secondRun = evaluateOfficialScoreRoute(graph, 5, planningState = otherPolicy, passEstimator = estimator)
        assertEquals(.6, secondRun.dp.clearProb, 1e-12)
        assertEquals(setOf("1006"), model.contexts.single().canonicalBlockedCharacterIds)
        assertEquals(listOf(seed), estimator.estimate(otherPolicy, exam)!!.selectedTeams)
        val moreJoined = blocked.copy(ownedCharacterIds = blocked.ownedCharacterIds + "1807")
        assertNull(cached.estimate(moreJoined, exam))
        assertNotNull(estimator.estimate(moreJoined, exam))
        assertEquals(7, model.contexts.last().effectiveTotalJoinedUnitCount)
    }

    @Test fun futureAreaAfterShopModelsBlockedAcquisitionOnlyWithHeadcountRelic() {
        val graph = listOf(
            LabyrinthMapNode(1, 1, 1, 1L, Node.SHOP, null, listOf(2L), false),
            LabyrinthMapNode(2, 1, 1, 2L, Node.NORMAL_BATTLE, exam.questId, emptyList(), true),
        ).toFixedPlanningGraph()
        for (relics in listOf(emptySet(), setOf(50001), setOf(50010))) {
            val calls = mutableListOf<PlanningState>()
            val planning = LabyrinthRunPlanningContext(true, 5, 1, emptyList(), 0, false, false, relics, emptyMap(),
                0, passEstimator = BattlePassEstimator { s, _ -> calls += s; PassEstimate(.5, 1.0) },
                cacheFingerprint = "shop", cursorBlockId = 1L, remainingGraph = graph, blockedCharacterIds = state.blockedCharacterIds)
            val run = state.copy(relicIds = relics, blockedCharacterIds = emptySet())
            val evaluate = requireNotNull(officialShopContinuation(planning, run, ScoreTargetGateConfig()))
            evaluate(ShopExitState(0, 0, owned + "1184", relics, emptyMap(), false, concreteAssets = true))
            assertEquals(relics.isNotEmpty(), calls.isNotEmpty())
            assertTrue(calls.all { it.ownedCharacterIds == owned + "1807" && it.blockedPolicyActive })
        }
    }

    @Test fun routeFingerprintUsesCanonicalPolicyAcrossConstructionAndCopy() {
        fun context(blocked: Set<String>) = LabyrinthRunPlanningContext.fromRoute(true, null, currentArea = 1,
            observedRelicIds = emptySet(), markStacks = emptyMap(), reviveAvailable = false, alphaRupee = 0,
            passEstimator = null, blockedCharacterIds = blocked)
        val a = context(setOf("1183", "1001"))
        val b = context(setOf("1001", "1184"))
        assertEquals(a.cacheFingerprint, b.cacheFingerprint)
        assertEquals(a.blockedPolicyFingerprint, state.copy(blockedCharacterIds = b.blockedCharacterIds).blockedPolicyFingerprint)
        assertNotEquals(a.cacheFingerprint, context(setOf("1001")).cacheFingerprint)
        assertEquals(context(emptySet()).cacheFingerprint, a.copy(blockedCharacterIds = emptySet()).cacheFingerprint)
        assertEquals(a.cacheFingerprint, a.copy().cacheFingerprint)
    }
}

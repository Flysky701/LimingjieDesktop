package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.gamedata.EventChoiceResource
import com.landosol.toolbox.gamedata.EventResource
import com.landosol.toolbox.labyrinth.kernel.planning.BattlePassEstimator
import com.landosol.toolbox.labyrinth.kernel.planning.PassEstimate
import com.landosol.toolbox.labyrinth.kernel.planning.BattleExam
import com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthRunPlanningContext
import com.landosol.toolbox.labyrinth.kernel.planning.ModelBattlePassEstimator
import com.landosol.toolbox.labyrinth.kernel.planning.EventBranchSpec
import com.landosol.toolbox.labyrinth.kernel.planning.ScoreSettings
import com.landosol.toolbox.labyrinth.kernel.planning.PlanningBudget
import com.landosol.toolbox.labyrinth.kernel.planning.ShopItem
import com.landosol.toolbox.labyrinth.kernel.planning.ShopItemKind
import com.landosol.toolbox.labyrinth.kernel.planning.ShopShelfModel
import com.landosol.toolbox.labyrinth.kernel.planning.planShopVisit
import com.landosol.toolbox.labyrinth.kernel.planning.guildPairBranches
import com.landosol.toolbox.labyrinth.kernel.planning.applyEventBranch
import com.landosol.toolbox.labyrinth.kernel.planning.toPlanningRouteGraph
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValue
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueContext
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueEstimate
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueSource
import com.landosol.toolbox.labyrinth.kernel.strategy.ContextualBattleValueEstimator
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleCharacterMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthCharacterMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthEventChoiceObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthEventChoiceVisual
import com.landosol.toolbox.labyrinth.vision.LabyrinthRelicMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemKind
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthShopItemStatus
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PathBPlannersWiringTest {
    private val rect = EntryPixelRect(40, 50, 100, 120)
    private val profiles = (1001..1008).map { id ->
        LabyrinthRoleProfile(
            characterId = id.toString(), displayName = "角色$id", roleClass = if (id == 1001) "掩护者" else "攻击者",
            attribute = LabyrinthCharacterAttribute.FIRE, damageType = LabyrinthRoleDamageType.PHYSICAL,
            position = if (id == 1001) 100 else 400,
            userScore = if (id == 1008) 10.0 else 90.0, physicalDamagePotential = 60.0,
            functions = if (id == 1001) LabyrinthRoleFunctions(reliableVanguard = 100.0, selfSustain = 100.0)
                else LabyrinthRoleFunctions(),
        )
    }.associateBy { it.characterId }
    private val owned = (1001..1005).map(Int::toString).toSet()
    private val rules = LabyrinthRoleDecisionContext(0)
    private val optimizer = LabyrinthTeamOptimizer(
        LabyrinthTeamScorer(LabyrinthTeamScoringConfig(attributeDamageBonus = (1..5).associateWith { 0.0 })),
        searchThreads = 1,
    )
    private val model = object : ContextualBattleValueEstimator {
        override fun estimateWithSource(context: BattleValueContext, candidates: List<List<Int>>) =
            BattleValueEstimate(candidates.map { team ->
                val pWin = if (100801 in team || 41002 in context.relicIds) 0.9 else 0.35
                BattleValue(pWin, 1.0 - pWin, 0.0, pWin, 0.0, 0.5)
            }, BattleValueSource.MODEL)
    }
    private val planning = LabyrinthRunPlanningContext(
        enabled = true, difficulty = 5, currentArea = 3,
        upcomingExams = listOf(BattleExam(770330401, 3, isBoss = true)),
        remainingShops = 1, enhanceNode21 = false, reviveAvailable = false,
        observedRelicIds = emptySet(), markStacks = emptyMap(), alphaRupee = null,
        passEstimator = ModelBattlePassEstimator(model, profiles), cacheFingerprint = "path-b",
    )

    @Test fun roleRewardAndFreePickerUseModelOnlyForSafeCandidates() {
        val planner = LabyrinthRoleRewardChoicePlanner(profiles, LabyrinthRoleChoicePolicy(optimizer))
        val roleIds = listOf("1006", "1007", "1008")
        val cards = LabyrinthRoleRewardChoicePlanner.SLOT_IDS.zip(roleIds).map { (slot, id) ->
            LabyrinthCharacterMatch(slotId = slot, characterId = id, displayName = profiles.getValue(id).displayName,
                confidence = 0.9, screenRect = rect, trusted = true)
        }
        fun select(context: LabyrinthRunPlanningContext?) =
            planner.decide(cards, owned, rules, 1920, 1080, context) as LabyrinthRoleRewardChoiceDecision.Select
        val legacy = select(null)
        assertEquals(legacy, select(planning.copy(enabled = false)))
        assertEquals(legacy, select(planning.copy(passEstimator = null)))
        assertEquals("规则回退", legacy.planningSource)
        assertTrue(legacy.characterId != "1008")
        val ranked = select(planning)
        assertEquals("1008", ranked.characterId)
        assertEquals("PathB-NN", ranked.planningSource)
        assertTrue(ranked.explanation.first().contains("35%→90%"))
        val weak = cards.dropLast(1) + cards.last().copy(confidence = 0.3)
        val safe = planner.decide(weak, owned, rules, 1920, 1080, planning) as LabyrinthRoleRewardChoiceDecision.Select
        assertTrue(safe.characterId in roleIds.take(2))
        assertTrue(planner.decide(cards.take(2), owned, rules, 1920, 1080, planning) is LabyrinthRoleRewardChoiceDecision.Wait)

        val visible = cards.map { card ->
            LabyrinthBattleCharacterMatch(card.slotId, card.characterId, card.displayName, null, 0.9, rect, selected = false)
        }
        val free = planner.decideFreeVisibleRole(visible, owned, rules, planning) as LabyrinthRoleRewardChoiceDecision.Select
        assertEquals("1008", free.characterId)
        assertEquals("PathB-NN", free.planningSource)
        val alreadyOwned = planner.decideFreeVisibleRole(visible, owned + "1008", rules, planning)
            as LabyrinthRoleRewardChoiceDecision.Select
        assertTrue(alreadyOwned.characterId in roleIds.take(2))
    }

    @Test fun bothRewardPickersFilterBeforeScoringAndKeepRecognitionGuards() {
        val planner = LabyrinthRoleRewardChoicePlanner(profiles, LabyrinthRoleChoicePolicy(optimizer))
        val cards = LabyrinthRoleRewardChoicePlanner.SLOT_IDS.zip(listOf("1006", "1007", "1008")).map { (slot, id) ->
            LabyrinthCharacterMatch(slot, id, id, confidence = .9, screenRect = rect, trusted = true)
        }
        val visible = cards.map {
            LabyrinthBattleCharacterMatch(it.slotId, it.characterId, it.displayName, null, .9, rect, selected = false)
        }
        val calls = mutableListOf<Set<String>>()
        val pathB = planning.copy(blockedCharacterIds = setOf("1008"), passEstimator = BattlePassEstimator { state, _ ->
            assertEquals(setOf("1006", "1008"), state.canonicalBlockedCharacterIds)
            calls += state.ownedCharacterIds
            PassEstimate(.5, 1.0)
        })
        for (context in listOf(null, pathB)) {
            val explicit = if (context == null) setOf("1006", "1008") else setOf("1006")
            val three = planner.decide(cards, owned, rules, 1920, 1080, context, explicit)
            val free = planner.decideFreeVisibleRole(visible, owned, rules, context, preferredCharacterId = "1006",
                blockedCharacterIds = explicit)
            for (choice in listOf(three, free)) {
                val selected = choice as LabyrinthRoleRewardChoiceDecision.Select
                assertEquals("1007", selected.characterId)
                assertTrue(!selected.chosenCandidateBlocked && !selected.allConfidentCandidatesBlocked)
            }
        }
        assertEquals(listOf(owned, owned + "1007", owned, owned + "1007"), calls)
        fun unsafe(matches: List<LabyrinthCharacterMatch>) =
            planner.decide(matches, owned, rules, 1920, 1080, blockedCharacterIds = profiles.keys) is LabyrinthRoleRewardChoiceDecision.Wait
        assertTrue(unsafe(cards + cards.first()))
        assertTrue(unsafe(cards.dropLast(1) + cards.last().copy(characterId = cards.first().characterId)))
        assertTrue(unsafe(cards.mapIndexed { i, card -> if (i < 2) card.copy(trusted = false) else card }))
    }

    @Test fun allBlockedCardsWithoutProfilesUseStablePositionsAndReportHeadcountSeparately() {
        val planner = LabyrinthRoleRewardChoicePlanner(emptyMap(), LabyrinthRoleChoicePolicy(optimizer))
        val cards = LabyrinthRoleRewardChoicePlanner.SLOT_IDS.zip(listOf("1807", "1007", "1008")).map { (slot, id) ->
            LabyrinthCharacterMatch(slot, id, id, confidence = .9, screenRect = rect, trusted = true)
        }
        val visible = cards.mapIndexed { i, card ->
            LabyrinthBattleCharacterMatch(card.slotId, card.characterId, card.displayName, null, .9,
                rect.copy(left = rect.left + i * rect.width), selected = false)
        }
        val blocked = setOf("1183", "1007", "1008")
        val pathB = planning.copy(observedRelicIds = setOf(50010), passEstimator = BattlePassEstimator { state, _ ->
            assertEquals(owned, state.combatOwnedCharacterIds)
            PassEstimate(state.ownedCharacterIds.size / 10.0, 1.0)
        })
        for (context in listOf(null, pathB)) {
            val three = planner.decide(cards.reversed(), owned, rules, 1920, 1080, context, blocked)
            val free = planner.decideFreeVisibleRole(visible.reversed(), owned, rules, context, blockedCharacterIds = blocked)
            for (choice in listOf(three, free)) {
                val selected = choice as LabyrinthRoleRewardChoiceDecision.Select
                assertEquals("1807", selected.characterId)
                assertTrue(selected.actionSafe && selected.allConfidentCandidatesBlocked && selected.chosenCandidateBlocked)
                if (context != null) {
                    val reason = selected.explanation.first()
                    assertTrue(reason, "收集 +" in reason && "战力 +0.0" in reason && "人数遗物（50001/50010）+" in reason)
                }
            }
        }
    }

    @Test fun relicModelRespectsCapstoneAndFallsBackWhenUnavailable() {
        val policy = LabyrinthRelicChoicePolicy()
        val baseline = relic("41001", "加速", "3")
        val modelFavorite = relic("41002", "强化", "1")
        val choices = listOf(baseline, modelFavorite)
        fun choose(context: LabyrinthRunPlanningContext?) = requireNotNull(policy.choose(
            emptyList(), choices, currentArea = 3, planningContext = context, acquiredCharacterIds = owned,
        ))
        val legacy = choose(null)
        assertEquals(baseline, legacy.choice)
        assertEquals(legacy, choose(planning.copy(enabled = false)))
        assertEquals(legacy, choose(planning.copy(passEstimator = null)))
        val ranked = choose(planning)
        assertEquals(modelFavorite, ranked.choice)
        assertEquals("PathB-NN", ranked.planningSource)
        assertEquals(LabyrinthRelicChoicePhase.REACH_ANY_FIFTEEN, ranked.phase)
        val capstone = requireNotNull(policy.choose(emptyList(), choices,
            calibratedStacks = mapOf(LabyrinthRelicMark.ACCELERATION to 12), currentArea = 3,
            planningContext = planning, acquiredCharacterIds = owned))
        assertEquals(baseline, capstone.choice)
        assertEquals("规则", capstone.planningSource)
    }

    @Test fun shopKeepsLegacyGatesAndUsesWholeShelfWithObservedGold() {
        val policy = LabyrinthShopPolicy(finalArea = 3)
        val items = listOf(relic("41001", "加速", "3"), relic("41002", "强化", "1")).map { relic ->
            LabyrinthShopItemMatch(relic.slotId, rect, rect, 0.9, status = LabyrinthShopItemStatus.AVAILABLE,
                kind = LabyrinthShopItemKind.RELIC, relicMatch = relic)
        }
        fun shop(area: Int, context: LabyrinthRunPlanningContext?, refreshes: Int = 0,
                 shelf: List<LabyrinthShopItemMatch> = items) = policy.decide(area, shelf, emptyList(),
            refreshAvailable = false, refreshesUsedInVisit = refreshes,
            coinBalance = if (context == null) 5000 else context.alphaRupee,
            planningContext = context, acquiredCharacterIds = owned)
        val legacy = shop(3, null) as LabyrinthShopDecision.BuyRelic
        assertEquals(items.first(), legacy.item)
        assertEquals("规则", legacy.planningSource)
        assertEquals(LabyrinthShopWaitKind.COINS, (shop(3, planning) as LabyrinthShopDecision.Wait).kind)
        val knownWallet = planning.copy(alphaRupee = 1800, passEstimator = BattlePassEstimator { _, _ -> error("shop inference") })
        assertTrue(shop(4, knownWallet) is LabyrinthShopDecision.BuyRelic)
        val dp = shop(3, knownWallet, shelf = items.take(1)) as LabyrinthShopDecision.BuyRelic
        assertEquals("PathB-本店经济", dp.planningSource)
        val depleted = List(3) { index -> items.first().copy(slotId = "sold$index", status = LabyrinthShopItemStatus.DISABLED) }
        assertTrue(shop(3, knownWallet, refreshes = 10, shelf = depleted) is LabyrinthShopDecision.Close)
    }

    @Test fun relicChoiceReusesInferenceAcrossRebuiltGraphsAndInvalidatesChangedBalances() {
        val policy = LabyrinthRelicChoicePolicy()
        val nodes = listOf(LabyrinthMapNode(3, 1, 1, 1, Node.BOSS, 42, emptyList(), true))
        var calls = 0
        val ctx = planning.copy(remainingShops = 0, passEstimator = BattlePassEstimator { state, _ ->
            calls++
            PassEstimate(if (41002 in state.relicIds) .9 else .5, 1.0)
        })
        fun choose(gold: Int) = policy.choose(emptyList(), listOf(relic("41001", "加速", "1"), relic("41002", "强化", "1")),
            currentArea = 3, planningContext = ctx.copy(alphaRupee = gold, remainingGraph = nodes.toPlanningRouteGraph()),
            acquiredCharacterIds = owned)
        val first = choose(500)
        val once = calls
        assertTrue(once > 0)
        assertEquals(first, choose(500))
        assertEquals(once, calls)
        choose(501)
        assertTrue(calls > once)
    }

    @Test fun areaTwoChargesRelicEstimatesAndShelfStatesToTheSameOfflineBudget() {
        val candidate = relic("41001", "加速", "1")
        val item = LabyrinthShopItemMatch(candidate.slotId, rect, rect, 0.9, status = LabyrinthShopItemStatus.AVAILABLE,
            kind = LabyrinthShopItemKind.RELIC, relicMatch = candidate)
        val shelfBudget = PlanningBudget(10_000)
        planShopVisit(listOf(ShopItem(item.slotId, ShopItemKind.RELIC_1STAR, 1800, relicId = 41001)),
            1800, shelfModel = ShopShelfModel.forOwnedRelics(emptySet()), refreshAvailable = false,
            ownedCharacterIds = owned, budget = shelfBudget)
        var calls = 0
        val context = planning.copy(currentArea = 2, remainingShops = 0, alphaRupee = 1800,
            passEstimator = BattlePassEstimator { _, _ -> calls++; PassEstimate(0.9, 1.0) })
        fun decide(limit: Int) = LabyrinthShopPolicy().decide(2, listOf(item), emptyList(), refreshAvailable = false,
            planningContext = context.copy(maxPlanningStates = limit), acquiredCharacterIds = owned)
        assertEquals("PathB-NN", decide(10_000).planningSource)
        val estimates = calls
        assertTrue(estimates > 0)
        assertEquals("规则", decide(maxOf(estimates, shelfBudget.used)).planningSource)
        assertEquals(2 * estimates, calls)
    }

    @Test fun guildEventShortCircuitsSingleButtonAndSharesModelWorkAcrossWeightedPairs() {
        val draws = guildPairBranches(listOf("A", "B", "C", "D", "E"), setOf("A", "B"), 1, 200)
        fun mass(vararg ids: String, anonymous: Int) = draws.filter {
            it.characterIds == ids.toList() && it.newUnits == anonymous
        }.sumOf { it.probability }
        // Ten equiprobable pairs: two owned, one named combat role (C), two anonymous new roles.
        assertEquals(.1, mass(anonymous = 0), 1e-12)
        assertEquals(.2, mass("C", anonymous = 0), 1e-12)
        assertEquals(.4, mass(anonymous = 1), 1e-12)
        assertEquals(.2, mass("C", anonymous = 1), 1e-12)
        assertEquals(.1, mass(anonymous = 2), 1e-12)

        val guildProfiles = (1001..1080).associate { n ->
            n.toString() to profiles.getValue("1002").copy(characterId = n.toString(),
                roleClass = if (n % 2 == 0) "攻击者" else "破防者")
        }
        val planner = LabyrinthEventChoicePlanner(guildProfiles, optimizer)
        val choices = (1..2).map { EventChoiceResource("1104$it", "职阶$it", it, "") }
        val obs = LabyrinthEventChoiceObservation(EventResource(id = "1104", name = "公会", choices = choices),
            choices.map { LabyrinthEventChoiceVisual(it, rect, .9) }, "", .9, .2, 2, true)
        val calls = mutableListOf<Set<String>>()
        val graph = listOf(LabyrinthMapNode(5, 1, 1, 1, Node.EVENT, 1104, listOf(2), false),
            LabyrinthMapNode(5, 2, 1, 2, Node.BOSS, 42, emptyList(), true)).toPlanningRouteGraph()
        val ctx = planning.copy(currentArea = 5, alphaRupee = 5000, remainingGraph = graph, cursorBlockId = 1,
            enhanceNodeIds = emptySet(), passEstimator = BattlePassEstimator { s, _ ->
                calls += s.ownedCharacterIds
                PassEstimate(1.0, 1.0)
            })
        fun decide(context: LabyrinthRunPlanningContext, rejected: Set<String> = emptySet()) =
            planner.decide(obs, owned, rules, emptyMap(), rejected, context) as LabyrinthEventChoiceDecision.Select
        val single = decide(ctx, setOf("11042"))
        assertEquals("11041", single.choiceId)
        assertTrue(!single.utilityEstimated && calls.isEmpty())
        val ranked = decide(ctx)
        assertEquals("PathB-NN", ranked.planningSource)
        assertTrue(calls.size in 2..21)
        assertEquals(calls.distinct(), calls)
        val confirmed = decide(ctx.copy(confirmedBlockIds = setOf(1)))
        assertEquals(ctx.scoreSettings.blockPts.getValue(5) * ctx.scoreSettings.scoreRates.getValue(5) / 100.0,
            ranked.utility - confirmed.utility, 1e-6)
        val degraded = decide(ctx.copy(maxPlanningStates = 1, remainingShops = 1000))
        assertTrue(degraded.actionSafe && degraded.explanation.contains("超预算降级"))
        assertTrue(degraded.planningSource.orEmpty().contains("超预算降级"))
    }

    @Test fun eventRanksOfficialRewardsAndRetainsFixedPolicies() {
        val planner = LabyrinthEventChoicePlanner(profiles, optimizer)
        fun event(id: String, coinId: String, relicId: String): LabyrinthEventChoiceObservation {
            val options = listOf(
                EventChoiceResource(coinId, "金币", 0, "获得α币1500"),
                EventChoiceResource(relicId, "遗物", 1, "获得★1遗物"),
            )
            return LabyrinthEventChoiceObservation(EventResource(id = id, name = "测试事件", choices = options),
                options.map { LabyrinthEventChoiceVisual(it, rect, 0.9) }, "", 0.9, 0.2, 2, true)
        }
        fun choose(observation: LabyrinthEventChoiceObservation, context: LabyrinthRunPlanningContext?) =
            planner.decide(observation, owned, rules, emptyMap(), planningContext = context) as LabyrinthEventChoiceDecision.Select
        val utility = event("1900", "19001", "19002")
        assertEquals("19001", choose(utility, null).choiceId)
        assertNull(choose(utility, planning.copy(enabled = false)).planningSource)
        val official = choose(utility, planning)
        assertEquals(official.toString(), "19002", official.choiceId)
        assertEquals("PathB-官方分", official.planningSource)
        assertEquals(400.0, official.utility, 1e-6)

        val challenge = EventChoiceResource("19001", "挑战", 0, "极难战斗")
        val eventBattle = utility.copy(
            event = utility.event.copy(choices = listOf(challenge, utility.event.choices.last())),
            choices = listOf(LabyrinthEventChoiceVisual(challenge, rect, 0.9), utility.choices.last()),
        )
        val withExam = planning.copy(eventExam = BattleExam(770220901, 3, isBoss = false, isEx = true,
            origin = com.landosol.toolbox.labyrinth.kernel.planning.BattleEncounterOrigin.EVENT, eventInstance = "1900"),
            cacheFingerprint = "event-battle")
        assertEquals("19002", choose(eventBattle, null).choiceId)
        val battle = choose(eventBattle, withExam)
        assertEquals("19001", battle.choiceId)
        assertEquals("PathB-NN", battle.planningSource)
        assertEquals(700.0, battle.utility, 1e-6)

        val fixedOption = EventChoiceResource("11073", "摸一下 应该没关系吧？", 1, "获得α币1500")
        val fixed = utility.copy(
            event = EventResource(id = "1107", name = "发现了不可思议的石板！要怎么办？", choices = listOf(fixedOption)),
            choices = listOf(LabyrinthEventChoiceVisual(fixedOption, rect, 0.9)),
        )
        val fixedDecision = choose(fixed, planning)
        assertEquals("11073", fixedDecision.choiceId)
        assertEquals("PathB-官方分", fixedDecision.planningSource)
        assertEquals(choose(fixed, null).choiceId, fixedDecision.choiceId)

        val graph = listOf(
            LabyrinthMapNode(5, 1, 1, 1, Node.EVENT, 1107, listOf(2), false),
            LabyrinthMapNode(5, 2, 1, 2, Node.SHOP, null, listOf(3), false),
            LabyrinthMapNode(5, 3, 1, 3, Node.BOSS, 770350101, emptyList(), true),
        ).toPlanningRouteGraph()
        val wallet = WalletEvidence(null, null, 100, 200, mapOf(100 to .5, 200 to .5), 1, mapOf(0 to 100..200))
        val uncertain = planning.copy(currentArea = 5, remainingGraph = graph, cursorBlockId = 1, passEstimator = null,
            enhanceNodeIds = emptySet(), walletEvidence = wallet)
        val projected = choose(fixed, uncertain)
        val exact = listOf(100, 200).map { balance -> choose(fixed, uncertain.copy(alphaRupee = balance)) }
        assertEquals("11073", projected.choiceId)
        assertEquals(exact.map { it.utility }.average(), projected.utility, 1e-9)

        val start = uncertain.planningState(owned)
        for (prize in listOf(1500, 2000)) {
            val branch = applyEventBranch(start, 0, EventBranchSpec(goldDelta = prize), ScoreSettings.currentOfficial())
            assertNull(branch.alphaRupee)
            assertEquals(wallet.copy(minBalance = 100 + prize, maxBalance = 200 + prize,
                masses = mapOf(100 + prize to .5, 200 + prize to .5),
                enhancementBalances = mapOf(0 to (100 + prize)..(200 + prize))), branch.walletEvidence)
        }
        val debit = applyEventBranch(start, 300, EventBranchSpec(), ScoreSettings.currentOfficial())
        assertEquals(wallet.copy(minBalance = 0, maxBalance = 0, masses = mapOf(0 to 1.0),
            enhancementBalances = mapOf(0 to 0..0)), debit.walletEvidence)
    }

    private fun relic(id: String, mark: String, bonus: String) = LabyrinthRelicMatch(
        slotId = id, relicId = id, displayName = "遗物$id", attribute = mark, attributeBonus = bonus,
        effect = null, confidence = 0.9, screenRect = rect, iconRect = rect, rarity = 1,
    )
}

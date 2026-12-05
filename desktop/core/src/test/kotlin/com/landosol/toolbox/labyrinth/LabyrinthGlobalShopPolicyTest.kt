package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.labyrinth.concurrent.LabyrinthFourThreadRuntime
import com.landosol.toolbox.labyrinth.concurrent.WorkKind
import com.landosol.toolbox.labyrinth.kernel.planning.*
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.labyrinth.vision.*
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LabyrinthGlobalShopPolicyTest {
    @Test fun areaThree7205BuysRefreshesOrExitsAsTheTargetGapChanges() {
        val ambiguous = relic().copy(slotId = "shop_item_2", kind = LabyrinthShopItemKind.UNKNOWN,
            categoryState = LabyrinthShopCategoryState.EXHAUSTED, categoryAttempt = 3,
            relicMatch = requireNotNull(relic().relicMatch).copy(relicId = null, suspectedRelicId = "22002"))
        val stock = listOf(relic(), ambiguous, imprint("random-left"), imprint("random-right"))
        val route = listOf(node(301, 3, Node.SHOP, 501), node(501, 5, Node.BOSS))
        val refresh = ShopShelfModel(listOf(1.0 to List(5) { ShopItem("fresh-$it", ShopItemKind.RELIC_2STAR, 1350) }))
        val context = context(3, 7205, route).copy(regularShopShelfModel = refresh, confirmedAreaIds = setOf(3))
        val policy = LabyrinthShopPolicy(finalArea = 3)
        val fixed = 4_400L
        val buy = decide(policy, stock, context.copy(targetScore = fixed + 400), 0, enabled = true)
        assertEquals("relic", (buy as LabyrinthShopDecision.BuyRelic).item.slotId)
        val refill = decide(policy, stock, context.copy(targetScore = fixed + 2000), 0, enabled = true)
        assertEquals(300, (refill as LabyrinthShopDecision.Refresh).quote?.expectedFee)
        val refreshOnly = context.copy(targetScore = fixed + 2000)
        assertTrue(decide(policy, emptyList(), refreshOnly, 1, enabled = true) is LabyrinthShopDecision.Close)
        assertTrue(decide(LabyrinthShopPolicy(refreshEnabled = false, finalArea = 3),
            emptyList(), refreshOnly, 0, enabled = true) is LabyrinthShopDecision.Close)
        assertTrue(decide(LabyrinthShopPolicy(finalArea = 4),
            emptyList(), refreshOnly, 0, enabled = true) is LabyrinthShopDecision.Close)
        assertTrue(decide(policy, stock, context.copy(targetScore = fixed), 0, enabled = true) is LabyrinthShopDecision.Close)
        assertTrue(decide(policy, stock, context, 0, complete = false) is LabyrinthShopDecision.Wait)
    }

    @Test fun wholeShelfWaitsForActiveReadsAndExcludesSettledUnidentifiedOffers() {
        val policy = LabyrinthShopPolicy(choicePoolFor = { error("Unnamed imprint reached the choice pool") })
        val route = listOf(node(301, 3, Node.SHOP, 501), node(501, 5, Node.BOSS))
        val context = context(3, 9050, route)
        val exhausted = relic().copy(categoryState = LabyrinthShopCategoryState.EXHAUSTED)
        val nameless = imprint("choice", choice = true).copy(roleImprintLabel = null)
        val unrecognized = relic().copy(relicMatch = requireNotNull(relic().relicMatch).copy(relicId = null))
        val missingPrice = relic().copy(relicMatch = requireNotNull(relic().relicMatch).copy(rarity = 0))
        for (pending in listOf(exhausted.copy(status = LabyrinthShopItemStatus.UNKNOWN, observedPrice = 9999),
                relic().copy(categoryState = LabyrinthShopCategoryState.READING),
                nameless.copy(imprintLabelPending = true), unrecognized)) {
            val wait = decide(policy, listOf(pending), context, 0) as LabyrinthShopDecision.Wait
            assertEquals(LabyrinthShopWaitKind.ITEMS, wait.kind)
            assertFalse(pending.isIdentifiedOffer())
        }
        for (skipped in listOf(exhausted, exhausted.copy(kind = LabyrinthShopItemKind.UNKNOWN),
                nameless, nameless.copy(choiceRoleImprint = false, roleImprintLabel = " "), missingPrice)) {
            assertFalse(skipped.isIdentifiedOffer())
            assertTrue(decide(policy, listOf(skipped), context, 0) is LabyrinthShopDecision.Close)
        }
    }

    @Test fun missingContinuationInAnIntermediateShopUsesAffordableLocalStock() {
        val route = listOf(node(301, 3, Node.SHOP, 501), node(501, 5, Node.SHOP))
        val context = context(3, 1200, route).copy(remainingGraph = null)
        val policy = LabyrinthShopPolicy()
        val offers = listOf(relic(), imprint("available"))
        val buy = decide(policy, offers, context, 0) as LabyrinthShopDecision.BuyRoleImprint
        assertEquals("available", buy.item.slotId)
        assertEquals("缺少后续路线降级", buy.planningSource)
        assertTrue(decide(policy, offers, context.copy(alphaRupee = 100), 0) is LabyrinthShopDecision.Close)
    }

    @Test fun wholeShelfAdmitsZeroBonusSpecialRelicsAndSkipsMalformedMarks() {
        val route = listOf(node(501, 5, Node.SHOP, 502), node(502, 5, Node.BOSS))
        val ctx = context(5, 4000, route)
        val item = relic()
        val match = requireNotNull(item.relicMatch)
        val special = item.copy(slotId = "special", relicMatch = match.copy(relicId = "30001", attribute = "特殊", attributeBonus = "0"))
        for ((attribute, bonus) in listOf("守备" to "0", "守备" to "-1", "未知" to "1", "特殊" to "1", "特殊" to "")) {
            val malformed = item.copy(observedPrice = 1, relicMatch = match.copy(attribute = attribute, attributeBonus = bonus))
            val policy = LabyrinthShopPolicy()
            val buy = decide(policy, listOf(malformed, special), ctx, 0) as LabyrinthShopDecision.BuyRelic
            assertEquals("special", buy.item.slotId)
            assertEquals(pathBSource(false), buy.planningSource)
            assertTrue(decide(policy, listOf(malformed), ctx, 0) is LabyrinthShopDecision.Close)
        }
    }

    @Test fun wholeShelfUsesTheConfiguredRefreshBudgetAtTheNextShop() {
        val route = listOf(node(401, 4, Node.SHOP, 501), node(501, 5, Node.SHOP, 502), node(502, 5, Node.BOSS))
        val nextShelf = ShopShelfModel(listOf(1.0 to listOf(ShopItem("next", ShopItemKind.RELIC_1STAR, 1800))))
        val context = context(4, 6600, route).copy(regularShopShelfModel = nextShelf,
            confirmedAreaIds = setOf(4), targetScore = 5200)
        // Reach the 600-point gap with a choice imprint + relic (6s), or two later relics + refresh (5s).
        val stock = listOf(imprint("choice", choice = true))
        assertTrue(decide(LabyrinthShopPolicy(refreshLimitsByArea = mapOf(5 to 0)), stock, context, 0)
            is LabyrinthShopDecision.BuyRoleImprint)
        assertTrue(decide(LabyrinthShopPolicy(refreshLimitsByArea = mapOf(5 to 1)), stock, context, 0)
            is LabyrinthShopDecision.Close)
    }

    @Test fun areaFour12345CanSaveForAreaFiveOrBuyWhenLaterIncomeCoversTheShelf() {
        val stock = listOf(relic())
        val route = listOf(node(401, 4, Node.SHOP, 402), node(402, 4, Node.NORMAL_BATTLE, 501),
            node(501, 5, Node.SHOP, 502), node(502, 5, Node.BOSS))
        val downstream = ShopShelfModel(listOf(1.0 to List(5) { ShopItem("next-$it", ShopItemKind.RELIC_2STAR, 2400) }))
        val policy = LabyrinthShopPolicy(refreshEnabled = false)
        fun decideWithIncome(gold: Int) = decide(policy, stock, context(4, 12_345, route).copy(
            regularShopShelfModel = downstream, passEstimator = BattlePassEstimator { _, exam ->
                win(seconds = 20.0, coins = if (exam.isBoss) 0 else gold)
            }), used = 2)
        assertTrue(decideWithIncome(0) is LabyrinthShopDecision.Close)
        assertTrue(decideWithIncome(3_000) is LabyrinthShopDecision.BuyRelic)
    }

    @Test fun areaFive1820ComparesTheWholeRowAndHandsTheChoicePoolToThePicker() {
        val stock = listOf(imprint("choice", choice = true), imprint("random-left"), relic(), imprint("random-right"))
        val route = listOf(node(501, 5, Node.SHOP, 502), node(502, 5, Node.BOSS))
        val policy = LabyrinthShopPolicy(choicePoolFor = { setOf("100601", "100701") })
        val context = context(5, 1820, route).copy(enhanceNode21 = true, enhanceNodeIds = setOf(21),
            observedRelicIds = setOf(40003), confirmedBlockIds = setOf(501), targetScore = 4600)
        val relic = decide(policy, stock, context, used = 2, enabled = true)
        assertTrue(relic is LabyrinthShopDecision.BuyRelic)

        val slowRelic = context.copy(passEstimator = BattlePassEstimator { _, _ -> win(seconds = 220.0) })
        // The identified relic keeps the model's certain win; anonymous imprints use the .99 prior.
        assertTrue(decide(policy, stock, slowRelic, used = 2, enabled = true) is LabyrinthShopDecision.BuyRelic)
        val equalChance = context.copy(passEstimator = BattlePassEstimator { _, _ ->
            PassEstimate(.99, 1.0, outcomes = listOf(
                BattleOutcome(.99, BattleOutcomeResult.WIN, 1, 1, null, 54.0, 0, 220.0),
                BattleOutcome(.01, BattleOutcomeResult.WIPE, 1, null, null, null, 0, 220.0)))
        })
        val random = decide(policy, stock, equalChance, used = 2, enabled = true)
        assertEquals("random-left", (random as LabyrinthShopDecision.BuyRoleImprint).item.slotId)

        val choiceContext = context.copy(targetScore = 4400, passEstimator = BattlePassEstimator { state, _ ->
            win(seconds = if ("100701" in state.ownedCharacterIds) 1.0 else 95.0)
        })
        val choice = decide(policy, stock, choiceContext, used = 2, enabled = true) as LabyrinthShopDecision.BuyRoleImprint
        assertTrue(choice.opensRolePicker)
        assertEquals("全体选择印记", choice.label)
        assertEquals(setOf("100601", "100701"), choice.choicePool)
        assertEquals("100701", choice.preferredCharacterId)

        val refreshOnly = context.copy(regularShopShelfModel = ShopShelfModel(listOf(1.0 to
            listOf(ShopItem("fresh", ShopItemKind.RELIC_2STAR, 1000)))))
        assertEquals(300, (decide(policy, emptyList(), refreshOnly, 0, enabled = true)
            as LabyrinthShopDecision.Refresh).quote?.expectedFee)
        assertEquals(600, (decide(policy, emptyList(), refreshOnly, 1, enabled = true)
            as LabyrinthShopDecision.Refresh).quote?.expectedFee)
        assertTrue(decide(policy, emptyList(), refreshOnly, 2, enabled = true) is LabyrinthShopDecision.Close)
        assertTrue(decide(LabyrinthShopPolicy(refreshLimitsByArea = mapOf(5 to 9)),
            emptyList(), refreshOnly, 2, enabled = true) is LabyrinthShopDecision.Close)
    }

    @Test fun areaFiveHighGoldShopWithLargeChoicePoolAndTwoRefreshesStaysBoundedAndPrunesDominatedModelCalls() {
        val route = listOf(node(50701, 5, Node.SHOP, 50801), node(50801, 5, Node.BOSS))
        val stock = listOf(
            relic().copy(slotId = "r1", relicMatch = requireNotNull(relic().relicMatch).copy(relicId = "11001", rarity = 1, attribute = "加速", attributeBonus = "1")),
            relic().copy(slotId = "r2", relicMatch = requireNotNull(relic().relicMatch).copy(relicId = "15002", rarity = 1, attribute = "强化", attributeBonus = "1")),
            relic().copy(slotId = "r3", relicMatch = requireNotNull(relic().relicMatch).copy(relicId = "32001", rarity = 3, attribute = "会心", attributeBonus = "2")),
            imprint("random-1", choice = false).copy(roleImprintLabel = "增益型职能印记"),
            imprint("random-2", choice = false).copy(roleImprintLabel = "减益型职能印记"),
            imprint("choice-1", choice = true).copy(roleImprintLabel = "增益型职能印记"),
        )
        val choicePool = (1..60).mapTo(sortedSetOf()) { "10%02d01".format(it + 10) }
        val policy = LabyrinthShopPolicy(finalArea = 3, choicePoolFor = { choicePool })
        var estimatorCalls = 0
        val baseContext = context(5, 12_495, route).copy(
            enhanceNode21 = true,
            enhanceNodeIds = setOf(21),
            observedRelicIds = (1..10).mapTo(mutableSetOf()) { 10_000 + it },
            confirmedPts = 46_000L,
            confirmedBlockIds = setOf(50701),
            passEstimator = BattlePassEstimator { _, _ ->
                estimatorCalls++
                win(seconds = 35.0)
            },
        )

        val expectedScoreDecision = decide(policy, stock, baseContext.copy(targetScore = 0L), used = 0, enabled = true)
        assertFalse(expectedScoreDecision is LabyrinthShopDecision.Close)
        assertFalse(expectedScoreDecision is LabyrinthShopDecision.Wait)
        // evaluateRelicChoices runs on the 3 relics + initial baseline, and Exit(initial) runs at most once;
        // the 60-role choice pool across 2 refreshes must NOT trigger hundreds of model calls or OOM.
        assertTrue("expected bounded model calls, got $estimatorCalls", estimatorCalls <= 16)

        val targetDecision = decide(policy, stock, baseContext.copy(targetScore = 51_500L, passEstimator = null), used = 0, enabled = true)
        assertFalse(targetDecision is LabyrinthShopDecision.Close)
        assertFalse(targetDecision is LabyrinthShopDecision.Wait)
    }

    @Test fun areaFourRefreshStockClearsChoicePoolAndPlansNineItemShelfWithoutExplosion() {
        val choicePool = (1..50).mapTo(sortedSetOf()) { "20%02d01".format(it) }
        val identified = listOf(
            ShopItem("c1", ShopItemKind.ROLE_CHOICE_IMPRINT, 2800, choicePool = choicePool),
            ShopItem("r1", ShopItemKind.RELIC_2STAR, 2800, relicId = 22001),
        )
        val area4Model = ShopShelfModel.forArea4(identified)
        assertTrue(area4Model.shelves.single().second.all { it.choicePool.isEmpty() && it.relicId == null })

        val route = listOf(
            node(40801, 4, Node.SHOP, 50701),
            node(50701, 5, Node.SHOP, 50801),
            node(50801, 5, Node.BOSS),
        )
        val stock = (1..6).map { i ->
            relic().copy(slotId = "a4-r$i", relicMatch = requireNotNull(relic().relicMatch).copy(
                relicId = "${30_000 + i}", rarity = 3, attribute = "加速", attributeBonus = "2",
            ))
        } + listOf(
            imprint("a4-i1", choice = false).copy(roleImprintLabel = "增益型职能印记"),
            imprint("a4-i2", choice = false).copy(roleImprintLabel = "治疗型职能印记"),
            imprint("a4-i3", choice = true).copy(roleImprintLabel = "攻击型职能印记"),
        )
        val policy = LabyrinthShopPolicy(finalArea = 3, choicePoolFor = { choicePool })
        val ctx = context(4, 10_285, route).copy(
            enhanceNode21 = true,
            enhanceNodeIds = setOf(21),
            confirmedPts = 42_000L,
            confirmedBlockIds = setOf(40801),
            targetScore = 0L,
        )
        val decision = decide(policy, stock, ctx, used = 0, enabled = true)
        assertFalse(decision is LabyrinthShopDecision.Wait)
    }

    @Test fun canonicalizedShopDpMatchesUnoptimizedReferenceAcrossTargetsAndModel() {
        val settings = ScoreSettings.currentOfficial()
        val config = ScoreTargetGateConfig(shopPolicy = ShopPlanningPolicy(refreshEnabled = true, refreshFromArea = 3))
        val simulated = ShopShelfModel(listOf(
            0.6 to listOf(
                ShopItem("sim_r1", ShopItemKind.RELIC_1STAR, 1800),
                ShopItem("sim_i1", ShopItemKind.ROLE_IMPRINT, 1200),
            ),
            0.4 to listOf(
                ShopItem("sim_r2", ShopItemKind.RELIC_2STAR, 2800),
                ShopItem("sim_c1", ShopItemKind.ROLE_CHOICE_IMPRINT, 2800),
            ),
        ))
        val offers = listOf(
            ShopItem("r1", ShopItemKind.RELIC_1STAR, 1800, relicId = 11001, markAward = RelicMarkAward(LabyrinthRelicMark.ACCELERATION, 1)),
            ShopItem("r2", ShopItemKind.RELIC_2STAR, 2800, relicId = 22001, markAward = RelicMarkAward(LabyrinthRelicMark.CRITICAL, 1)),
            ShopItem("imp", ShopItemKind.ROLE_IMPRINT, 1200),
            ShopItem("choice", ShopItemKind.ROLE_CHOICE_IMPRINT, 2800, choicePool = setOf("100601", "100701", "100801")),
        )
        val routes = listOf(
            listOf(node(501, 5, Node.SHOP, 502), node(502, 5, Node.BOSS)),
            listOf(node(401, 4, Node.SHOP, 501), node(501, 5, Node.SHOP, 502), node(502, 5, Node.BOSS)),
        )
        val estimators = listOf(
            null,
            BattlePassEstimator { s, _ ->
                val sec = when {
                    "100701" in s.ownedCharacterIds -> 12.0
                    22001 in s.relicIds -> 25.0
                    else -> 55.0
                }
                win(seconds = sec)
            },
        )
        val baseRoles = (1..5).mapTo(sortedSetOf()) { "100${it}01" }
        for (route in routes) {
            val area = route.first().area
            for (target in listOf(0L, 4_700L, 5_600L)) {
                for (estimator in estimators) {
                    val ctx = context(area, 4_500, route).copy(
                        enhanceNode21 = true,
                        enhanceNodeIds = setOf(21),
                        passEstimator = estimator,
                        regularShopShelfModel = simulated,
                        targetScore = target,
                        confirmedBlockIds = setOf(route.first().blockId),
                    )
                    val state = ctx.planningState(baseRoles)
                    val model = requireNotNull(officialShopContinuationModel(ctx, state, config))
                    val initial = ShopExitState(4_500, 0L, baseRoles, emptySet(), emptyMap(), false)
                    val optimized = planGlobalShopVisit(
                        offers, initial, settings, 5, { ShopDiscountModel(true, 40003 in it.relics) },
                        simulated, ShopStockVersion(1, 0), used = 0, isLastReachableShop = area == 5, area = area,
                        refreshButtonEnabled = true, targetScore = target, config = config,
                        onExit = model.evaluate, continuationSupport = model.support,
                    )
                    val baseline = planGlobalShopVisit(
                        offers, initial, settings, 5, { ShopDiscountModel(true, 40003 in it.relics) },
                        simulated, ShopStockVersion(1, 0), used = 0, isLastReachableShop = area == 5, area = area,
                        refreshButtonEnabled = true, targetScore = target, config = config,
                        onExit = model.evaluate, continuationSupport = ShopContinuationSupport(),
                    )
                    assertEquals("area=$area target=$target est=${estimator != null}", baseline.firstAction, optimized.firstAction)
                    assertEquals(baseline.value.expectedScore, optimized.value.expectedScore, 1e-6)
                    assertEquals(baseline.value.hitProbability, optimized.value.hitProbability, 1e-9)
                    assertEquals(baseline.value.timeSeconds, optimized.value.timeSeconds, 1e-6)
                }
            }
        }
    }

    @Test fun anonymousPurchasesKeepChoiceEligibilityAndOverlappingPoolsKeepDistinctRepresentatives() {
        val settings = ScoreSettings.currentOfficial()
        val random = ShopItem("random", ShopItemKind.ROLE_IMPRINT, 10)
        fun choice(key: String, vararg roles: String) = ShopItem(key, ShopItemKind.ROLE_CHOICE_IMPRINT, 10,
            choicePool = roles.toSet())
        fun solve(offers: List<ShopItem>, owned: Set<String>) = planGlobalShopVisit(offers,
            ShopExitState(30, 0, owned, emptySet(), emptyMap(), false), settings, 1,
            { ShopDiscountModel() }, ShopShelfModel(), ShopStockVersion(1, 0), 0, true, 5, false, 0,
            continuationSupport = ShopContinuationSupport(
                canonicalizeAnonymousShopState = { it.copy(roles = emptySet()) }, rolesMatterForConcreteExit = false))
        val blocked = solve(listOf(choice("waste", "A"), random), setOf("A"))
        assertEquals(ShopFirstAction.Buy("random"), blocked.firstAction)
        assertEquals(unitDeltaPts(settings, 1).toDouble(), blocked.value.expectedScore, 0.0)
        val overlapping = solve(listOf(choice("wide", "A", "B"), choice("narrow", "A"), random), emptySet())
        assertEquals(ShopFirstAction.Buy("wide", "B"), overlapping.firstAction)
        assertEquals(3.0 * unitDeltaPts(settings, 1), overlapping.value.expectedScore, 0.0)
    }

    @Test fun overBudgetShopBuysUsefulItemsUntilOnlyIneligibleStockRemains() {
        val policy = LabyrinthShopPolicy(choicePoolFor = { setOf("100101") })
        val ctx = context(5, 4000, listOf(node(501, 5, Node.SHOP, 502), node(502, 5, Node.BOSS)))
            .copy(maxPlanningStates = 1)
        val stale = imprint("owned", choice = true)
        val first = decide(policy, listOf(stale, relic(), imprint("random")), ctx, 0)
        assertTrue(first is LabyrinthShopDecision.BuyRoleImprint || first is LabyrinthShopDecision.BuyRelic)
        assertTrue(first.planningSource.orEmpty().contains("超预算降级"))
        val nextStock = if (first is LabyrinthShopDecision.BuyRelic) imprint("random") else relic()
        val second = decide(policy, listOf(stale, nextStock), ctx.copy(alphaRupee = nextStock.shopBasePrice()), 0)
        assertTrue(second is LabyrinthShopDecision.BuyRoleImprint || second is LabyrinthShopDecision.BuyRelic)
        assertTrue(decide(policy, listOf(stale), ctx, 0) is LabyrinthShopDecision.Close)
    }

    @Test fun overBudgetChoiceImprintLeavesTheRoleSelectionToThePicker() {
        val policy = LabyrinthShopPolicy(choicePoolFor = { setOf("100601", "100701") })
        val ctx = context(5, 4000, listOf(node(501, 5, Node.SHOP, 502), node(502, 5, Node.BOSS)))
            .copy(maxPlanningStates = 1)
        val buy = decide(policy, listOf(imprint("choice", choice = true)), ctx, 0) as LabyrinthShopDecision.BuyRoleImprint
        assertTrue(buy.planningSource.orEmpty().contains("超预算降级"))
        assertEquals("choice", buy.item.slotId)
        assertEquals(setOf("100601", "100701"), buy.choicePool)
        assertNull(buy.preferredCharacterId)
    }

    @Test fun anonymousImprintUsesTheSameRepresentativeWalletForTheModelAndItsCache() {
        val route = listOf(node(501, 5, Node.SHOP, 502), node(502, 5, Node.BOSS))
        val roles = (1001..1005).mapTo(sortedSetOf()) { it.toString() }
        for (relic in listOf(50003, 50009)) {
            val wallets = mutableListOf<Int>()
            val ctx = context(5, 15_000, route).copy(observedRelicIds = setOf(relic),
                passEstimator = BattlePassEstimator { state, _ ->
                    assertEquals(roles, state.ownedCharacterIds)
                    assertTrue(relic in state.relicIds)
                    wallets += requireNotNull(state.alphaRupee)
                    PassEstimate(if (wallets.last() >= 10_000) 1.0 else .5, 1.0)
                })
            val model = requireNotNull(officialShopContinuationModel(ctx, ctx.planningState(roles), ScoreTargetGateConfig()))
            val exit = ShopExitState(13_000, 0, roles, setOf(relic), emptyMap(), false, concreteAssets = false)
            fun forecast(gold: Int) = model.evaluate(model.support.canonicalizeAnonymousExit!!.invoke(exit.copy(gold = gold)))
            assertTrue(forecast(13_000).usedBattleModel)
            assertEquals(forecast(13_000).expectedScore, forecast(12_000).expectedScore, 0.0)
            assertTrue(forecast(9000).expectedScore < forecast(12_000).expectedScore)
            listOf(4320, 4360, 4400, 4500).forEach { forecast(it) }
            assertEquals(listOf(10_000, 9000, 4000, 4500), wallets)
        }
    }

    @Test fun fixedThreeShopRouteBoundsWalletSensitiveInferenceAndKeepsUnmodeledEconomy() {
        val path = listOf(30601 to Node.SHOP, 30701 to Node.BOSS, 40101 to Node.START, 40201 to Node.EVENT,
            40302 to Node.EX_BATTLE, 40402 to Node.RELIC, 40501 to Node.EX_BATTLE, 40601 to Node.NORMAL_BATTLE,
            40702 to Node.EVENT, 40801 to Node.SHOP, 50101 to Node.START, 50201 to Node.NORMAL_BATTLE,
            50301 to Node.RELIC, 50401 to Node.EX_BATTLE, 50501 to Node.LINK, 50603 to Node.EX_BATTLE,
            50701 to Node.SHOP, 50801 to Node.BOSS)
        val route = path.mapIndexed { i, (id, type) ->
            LabyrinthMapNode(id / 10_000, id / 100 % 100, id % 100, id.toLong(), type,
                when (id) { 30701 -> 770331901; 50801 -> 770532001; else -> null },
                listOfNotNull(path.getOrNull(i + 1)?.first?.toLong()), false)
        }
        val stock = (1..3).map { index ->
            relic().let { it.copy(slotId = "r$index", relicMatch = it.relicMatch!!.copy(relicId = "2100$index")) }
        } + (1..3).map { imprint("i$it") }
        val roles = (6001..6028).mapTo(sortedSetOf()) { it.toString() }
        for (coinRelic in listOf(50003, 50009, null)) {
            val calls = mutableListOf<BattleExam>()
            val estimator = object : BattlePassEstimator {
                override val supportsUnknownNormal = true
                override fun estimate(state: PlanningState, exam: BattleExam): PassEstimate {
                    calls += exam
                    return win(30.0)
                }
            }
            for (area in 3..5) {
                calls.clear()
                val suffix = route.dropWhile { it.area != area || it.blockType != Node.SHOP }
                val ctx = context(area, 9400, suffix).copy(confirmedPts = 18_200, targetScore = 50_000,
                    guildId = 3, enhanceNode21 = true, enhanceNodeIds = (1..41).toSet() - 31,
                    observedRelicIds = setOfNotNull(40003, coinRelic), passEstimator = estimator)
                val choice = LabyrinthShopPolicy(finalArea = 3, planningNanoTime = System::nanoTime).decide(area, stock, emptyList(),
                    refreshAvailable = true, coinBalance = ctx.alphaRupee, planningContext = ctx, acquiredCharacterIds = roles)
                assertFalse(choice is LabyrinthShopDecision.Wait)
                assertTrue("area=$area relic=$coinRelic calls=${calls.size}", calls.size <= SHOP_MODEL_ESTIMATE_LIMIT)
                if (coinRelic != null) assertEquals("area=$area relic=$coinRelic calls=${calls.size} decision=$choice",
                    pathBSource(true), choice.planningSource)
                if (area == 3 && coinRelic != null) {
                    assertTrue(calls.any { it.questId == 770331901 })
                    assertTrue(calls.any { it.questId == 770532001 })
                    assertEquals(setOf(4, 5), calls.filter { it.questId == 0 }.map { it.area }.toSet())
                } else if (coinRelic == null) {
                    assertFalse(calls.any { it.area != area })
                }
            }
        }
    }

    @Test fun distantExamsShareGoldWithoutCoinRelicsAndCurrentAreaKeepsExactModelGold() {
        val roles = (1001..1005).mapTo(sortedSetOf()) { it.toString() }
        for (bossArea in listOf(4, 5)) {
            val wallets = mutableListOf<Int>()
            val route = listOf(node(401, 4, Node.SHOP, 501), node(501, bossArea, Node.BOSS))
            val ctx = context(4, 4500, route).copy(passEstimator = BattlePassEstimator { state, _ ->
                wallets += requireNotNull(state.alphaRupee)
                win(30.0)
            })
            val model = requireNotNull(officialShopContinuationModel(ctx, ctx.planningState(roles), ScoreTargetGateConfig()))
            for (gold in listOf(4320, 4360, 4400)) {
                val forecast = model.evaluate(ShopExitState(gold, 0L, roles + "100601", emptySet(), emptyMap(), false))
                assertTrue(forecast.usedBattleModel)
            }
            assertEquals(if (bossArea == 4) listOf(4320, 4360, 4400) else listOf(4000), wallets)
        }
    }

    @Test fun areaThreeAndFourFinishTheShelfAndSaveTheCoinRelicWalletForTheBoss() {
        for (area in 3..4) for (relicId in listOf(50003, 50009)) {
            val route = listOf(node(301, area, Node.SHOP, 501), node(501, 5, Node.SHOP, 502), node(502, 5, Node.BOSS))
            val wallets = mutableListOf<Int>()
            val ctx = context(area, 4490, route).copy(observedRelicIds = setOf(relicId),
                regularShopShelfModel = ShopShelfModel(listOf(1.0 to listOf(ShopItem("future", ShopItemKind.ROLE_IMPRINT, 1200)))),
                passEstimator = BattlePassEstimator { state, _ ->
                    val gold = requireNotNull(state.alphaRupee)
                    wallets += gold
                    PassEstimate(if (gold >= 4000) 1.0 else 0.1, 1.0)
                })
            val stock = listOf(imprint("A").copy(observedPrice = 1100), imprint("B").copy(observedPrice = 1150))
            val policy = LabyrinthShopPolicy(finalArea = 3, planningNanoTime = System::nanoTime)
            val close = decide(policy, stock, ctx, 0, enabled = true) as LabyrinthShopDecision.Close
            assertEquals(pathBSource(true), close.planningSource)
            assertTrue(close.reason, close.reason.contains("预计结算"))
            assertTrue("area=$area relic=$relicId wallets=$wallets", wallets.size in 2..SHOP_MODEL_ESTIMATE_LIMIT)
            assertTrue(wallets.all { it % 500 == 0 })
        }
    }

    @Test fun everyShopSearchPublishesOnlyCompletedRootPlansBeforeAndAfterRefresh() {
        val settings = ScoreSettings.currentOfficial()
        val initial = ShopExitState(2000, 0, emptySet(), emptySet(), emptyMap(), false)
        for ((rootId, refreshId) in listOf(11001 to null, 40003 to null, 11001 to 11002)) {
            val root = ShopItem("root", ShopItemKind.RELIC_1STAR, 1200, relicId = rootId)
            val fresh = ShopItem("fresh", ShopItemKind.RELIC_1STAR, 700, relicId = refreshId, collectionCount = 2)
            val updates = mutableListOf<GlobalShopPlan>()
            val result = planGlobalShopVisit(listOf(root), initial, settings, 5, { ShopDiscountModel() },
                ShopShelfModel(listOf(1.0 to listOf(fresh))), ShopStockVersion(1, 0), 0, true, 5, true, 0,
                config = ScoreTargetGateConfig(shopPolicy = ShopPlanningPolicy(maxRefreshes = 1)),
                onExit = { exit ->
                    if (exit.scoreTicks > settings.relicPts.toLong() * settings.scoreRates.getValue(5)) {
                        assertEquals(ShopFirstAction.Buy("root"), updates.last().firstAction)
                    }
                    ShopContinuation(exit.scoreTicks / 100.0, 0.0, 0.0)
                }, onBestPlan = updates::add)
            assertEquals(ShopFirstAction.Exit, updates.first().firstAction)
            assertEquals(ShopFirstAction.Buy("root"), updates[1].firstAction)
            assertTrue(result.firstAction is ShopFirstAction.Refresh)
            assertEquals(result.firstAction, updates.last().firstAction)
            assertEquals(result.value, updates.last().value)
        }
    }

    @Test fun completedTwoItemBasketIsPublishedBeforeItsRefreshTimesOut() {
        val stock = listOf(ShopItem("first", ShopItemKind.RELIC_1STAR, 100, relicId = 11001),
            ShopItem("second", ShopItemKind.RELIC_1STAR, 100, relicId = 11002))
        val settings = ScoreSettings.currentOfficial()
        var best: GlobalShopPlan? = null
        assertThrows(java.util.concurrent.TimeoutException::class.java) {
            planGlobalShopVisit(stock, ShopExitState(1000, 0, emptySet(), emptySet(), emptyMap(), false),
                settings, 5, { ShopDiscountModel() }, ShopShelfModel(listOf(1.0 to emptyList())),
                ShopStockVersion(1, 0), 0, true, 5, true, 0,
                config = ScoreTargetGateConfig(shopPolicy = ShopPlanningPolicy(maxRefreshes = 1)),
                onExit = { exit ->
                    if (exit.gold == 500) throw java.util.concurrent.TimeoutException()
                    ShopContinuation(exit.scoreTicks / 100.0, 0.0, 0.0)
                }, onBestPlan = { best = it })
        }
        assertEquals(ShopFirstAction.Buy("first"), best?.firstAction)
        assertEquals(2.0 * relicDeltaPts(settings, 5), requireNotNull(best).value.expectedScore, 0.0)
    }

    @Test fun shopDeadlineUsesElapsedTimeOnlyForLivePlanning() {
        var nanos = 0L
        val live = PlanningBudget.forShop(100, { nanos }, null)
        val offline = PlanningBudget.forShop(100, null, null)
        nanos = SHOP_PLANNING_TIMEOUT_MS * 1_000_000 - 1
        live.reserve()
        nanos++
        assertThrows(java.util.concurrent.TimeoutException::class.java) { live.reserveEstimate() }
        offline.reserveEstimate()
    }

    @Test fun completedPurchaseSurvivesBudgetOrDeadlineAndNextGenerationReplans() {
        for (timeout in listOf(false, true)) {
            var nanos = 0L
            var calls = 0
            val policy = LabyrinthShopPolicy(planningNanoTime = { nanos })
            val ctx = context(5, 4500, listOf(node(501, 5, Node.SHOP))).copy(remainingGraph = null,
                observedRelicIds = setOf(50009), maxPlanningStates = if (timeout) 1000 else 4,
                upcomingExams = listOf(BattleExam(17, 5, true, isFinalBoss = true)),
                passEstimator = BattlePassEstimator { _, _ ->
                    if (++calls == 2 && timeout) nanos += SHOP_PLANNING_TIMEOUT_MS * 1_000_000
                    win(30.0)
                })
            val first = policy.decide(5, listOf(imprint("first"), imprint("second").copy(observedPrice = 2000)),
                emptyList(), refreshAvailable = true, planningContext = ctx, acquiredCharacterIds = (1..5).map(Int::toString).toSet(),
                stockVersion = ShopStockVersion(1, 0)) as LabyrinthShopDecision.BuyRoleImprint
            assertEquals("first", first.item.slotId)
            assertEquals(pathBSource(true), first.planningSource)
            assertTrue(first.reason, first.reason.contains("采用已算完"))
            assertEquals(2, calls)
            val next = policy.decide(5, emptyList(), emptyList(), refreshAvailable = false, planningContext = ctx.copy(maxPlanningStates = 1000),
                acquiredCharacterIds = (1..5).map(Int::toString).toSet(), stockVersion = ShopStockVersion(1, 1))
            assertEquals(pathBSource(true), next.planningSource)
            assertFalse((next as LabyrinthShopDecision.Close).reason.contains("采用已算完"))
            assertEquals(3, calls)
        }
    }

    @Test fun aCancelledWorkerCannotMarkTheNextCalculationInTheSameVisitDegraded() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val quiesced = CountDownLatch(1)
        val route = listOf(node(301, 3, Node.SHOP, 501), node(501, 5, Node.BOSS))
        val context = context(3, 2800, route)
        val policy = LabyrinthShopPolicy(refreshEnabled = false, planningNanoTime = {
            if (LabyrinthFourThreadRuntime.currentToken() != null) {
                entered.countDown()
                release.await()
                throw IllegalStateException("late failure")
            }
            0L
        })
        val work = LabyrinthFourThreadRuntime.submitWork(WorkKind.PLANNING, onQuiesced = quiesced::countDown) {
            decide(policy, listOf(relic()), context, 0)
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            work.cancel()
        } finally { release.countDown() }
        assertTrue(quiesced.await(2, TimeUnit.SECONDS))
        val fresh = decide(policy, listOf(imprint("available")), context, 0)
        assertEquals(pathBSource(false), fresh.planningSource)
    }

    @Test fun globalShopDpRespectsCancellationAndStateBudget() {
        val settings = ScoreSettings.currentOfficial()
        val config = ScoreTargetGateConfig(shopPolicy = ShopPlanningPolicy(refreshEnabled = true, refreshFromArea = 3))
        val offers = listOf(
            ShopItem("r1", ShopItemKind.RELIC_1STAR, 1800, relicId = 11001),
            ShopItem("i1", ShopItemKind.ROLE_IMPRINT, 1200),
            ShopItem("i2", ShopItemKind.ROLE_IMPRINT, 1200),
        )
        val initial = ShopExitState(12_000, 0L, emptySet(), emptySet(), emptyMap(), false)
        val shelves = ShopShelfModel.forOwnedRelics(emptySet())

        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            planGlobalShopVisit(
                offers, initial, settings, 5, { ShopDiscountModel(true, false) },
                shelves, ShopStockVersion(1, 0), used = 0, isLastReachableShop = true, area = 5,
                refreshButtonEnabled = true, targetScore = 0L, config = config,
                checkCancelled = { throw kotlinx.coroutines.CancellationException("cancelled") },
            )
        }

        assertThrows(OfficialRouteSolverBudgetExceededException::class.java) {
            planGlobalShopVisit(
                offers, initial, settings, 5, { ShopDiscountModel(true, false) },
                shelves, ShopStockVersion(1, 0), used = 0, isLastReachableShop = true, area = 5,
                refreshButtonEnabled = true, targetScore = 0L, config = config,
                maxStates = 4,
            )
        }
    }

    private fun decide(
        policy: LabyrinthShopPolicy,
        items: List<LabyrinthShopItemMatch>,
        context: LabyrinthRunPlanningContext,
        used: Int,
        enabled: Boolean = false,
        complete: Boolean = true,
    ) = policy.decide(context.currentArea, items, emptyList(), refreshAvailable = enabled,
        refreshesUsedInVisit = used, coinBalance = context.alphaRupee, stockScanComplete = complete,
        planningContext = context, acquiredCharacterIds = (1..5).mapTo(mutableSetOf()) { "100${it}01" })

    private fun context(area: Int, gold: Int, route: List<LabyrinthMapNode>) = LabyrinthRunPlanningContext(
        true, 5, area, emptyList(), route.count { it.blockType == Node.SHOP }, false,
        false, emptySet(), emptyMap(), gold, passEstimator = null, cacheFingerprint = "shop-test",
        enhanceNodeIds = emptySet(), cursorBlockId = route.first().blockId, remainingGraph = route.toPlanningRouteGraph(),
    )

    private fun node(id: Long, area: Int, type: Int, next: Long? = null) = LabyrinthMapNode(
        area = area, column = (id % 100).toInt(), row = 1, blockId = id, blockType = type, questId = 5,
        nextBlockIds = listOfNotNull(next), isAreaLastPoint = type == Node.BOSS,
    )

    private fun win(seconds: Double, coins: Int = 0) = PassEstimate(1.0, 1.0,
        outcomes = listOf(BattleOutcome(1.0, BattleOutcomeResult.WIN, 1, 1, null, 54.0, coins, seconds)))

    private fun relic(price: Int? = null) = LabyrinthShopItemMatch("relic", RECT, RECT, 0.9,
        status = LabyrinthShopItemStatus.AVAILABLE, kind = LabyrinthShopItemKind.RELIC, observedPrice = price,
        relicMatch = LabyrinthRelicMatch("relic", "22005", "遗物", "守备", "2", null, 0.9, RECT,
            iconRect = RECT, rarity = 2))

    private fun imprint(id: String, choice: Boolean = false) = LabyrinthShopItemMatch(id, RECT, RECT, 0.9,
        status = LabyrinthShopItemStatus.AVAILABLE, kind = LabyrinthShopItemKind.ROLE_IMPRINT,
        roleImprintLabel = if (choice) "全体选择印记" else "攻击型职能印记", choiceRoleImprint = choice)

    private companion object {
        val RECT = EntryPixelRect(100, 100, 40, 20)
    }
}

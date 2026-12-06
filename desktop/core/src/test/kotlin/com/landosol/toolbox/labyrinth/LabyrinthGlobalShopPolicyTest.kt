package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.labyrinth.kernel.planning.*
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import com.landosol.toolbox.labyrinth.vision.*
import com.landosol.toolbox.protocol.labyrinth.LabyrinthMapNode
import org.junit.Assert.*
import org.junit.Test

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
        val buy = decide(policy, stock, context.copy(targetScore = fixed + 800), 0, enabled = false)
        assertEquals("relic", (buy as LabyrinthShopDecision.BuyRelic).item.slotId)
        val refill = decide(policy, stock, context.copy(targetScore = fixed + 2000), 0, enabled = true)
        assertEquals(300, (refill as LabyrinthShopDecision.Refresh).quote?.expectedFee)
        val refreshOnly = context.copy(targetScore = fixed + 2000)
        assertTrue(decide(policy, emptyList(), refreshOnly, 1, enabled = true) is LabyrinthShopDecision.Close)
        assertTrue(decide(LabyrinthShopPolicy(refreshEnabled = false, finalArea = 3),
            emptyList(), refreshOnly, 0, enabled = true) is LabyrinthShopDecision.Close)
        assertTrue(decide(LabyrinthShopPolicy(finalArea = 4),
            emptyList(), refreshOnly, 0, enabled = true) is LabyrinthShopDecision.Close)
        assertTrue(decide(policy, stock, context.copy(targetScore = fixed), 0, enabled = true) is LabyrinthShopDecision.Refresh)
        assertTrue(decide(policy, stock, context, 0, complete = false) is LabyrinthShopDecision.Wait)
    }

    @Test fun reachingTheTargetWithFixedPointsStillBuysTheVisibleRelic() {
        val shop = node(301, 3, Node.SHOP, 302)
        val route = listOf(shop, node(302, 3, Node.EVENT, 501), node(501, 5, Node.BOSS))
        val context = context(3, 3_000, route).copy(openShop = ShopVisitState(shop.blockId), targetScore = 5_600)
        val stock = listOf(relic())
        val policy = LabyrinthShopPolicy()

        assertTrue(decide(policy, stock, context, 0) is LabyrinthShopDecision.BuyRelic)
        val confirmed = context.copy(confirmedPts = 200, confirmedBlockIds = setOf(shop.blockId))
        assertTrue(decide(policy, stock, confirmed, 0) is LabyrinthShopDecision.BuyRelic)
        assertTrue(decide(policy, stock, confirmed.copy(targetScore = 5_601), 0) is LabyrinthShopDecision.BuyRelic)
    }

    @Test fun areaEndShopCreditsItsUnconfirmedAreaOnceAcrossTheSuffix() {
        val shop = node(301, 3, Node.SHOP, 302).copy(isAreaLastPoint = true)
        val event = node(302, 3, Node.EVENT, 501)
        val context = context(3, 0, listOf(shop, event, node(501, 5, Node.BOSS)))
        val graph = requireNotNull(context.remainingGraph)
        assertEquals(setOf(event.blockId), graph.areaEnds.filter { graph.nodes.getValue(it).area == 3 }.toSet())
        val onlyShopEndsArea = context.copy(remainingGraph = graph.copy(areaEnds = graph.areaEnds - event.blockId + shop.blockId))

        // Three blocks, two area clears and the final boss at the difficulty 5 rate.
        assertEquals(560_000L, requireNotNull(onlyShopEndsArea.shopProjection(emptySet())).fixedTicks)
        assertEquals(560_000L, requireNotNull(context.shopProjection(emptySet())).fixedTicks)
        val blockConfirmed = onlyShopEndsArea.copy(confirmedBlockIds = setOf(shop.blockId))
        assertEquals(540_000L, requireNotNull(blockConfirmed.shopProjection(emptySet())).fixedTicks)
        val areaConfirmed = context.copy(confirmedAreaIds = setOf(3))
        assertEquals(460_000L, requireNotNull(areaConfirmed.shopProjection(emptySet())).fixedTicks)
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
        assertEquals("PathB-本店经济", buy.planningSource)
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

    @Test fun downstreamRefreshFeesAndRoundsDetermineTheOverflowGate() {
        val route = listOf(node(401, 4, Node.SHOP, 501), node(501, 5, Node.SHOP))
        val nextShelf = ShopShelfModel(listOf(1.0 to listOf(ShopItem("next", ShopItemKind.RELIC_1STAR, 1800))))
        val ctx = context(4, 6600, route).copy(regularShopShelfModel = nextShelf)
        val stock = listOf(imprint("choice", choice = true))
        fun plan(limit: Int) = decide(LabyrinthShopPolicy(refreshLimitsByArea = mapOf(5 to limit)), stock, ctx, 0)
        assertTrue(plan(0) is LabyrinthShopDecision.BuyRoleImprint)
        // 3800g after buying the imprint is 100g short of two downstream relics plus the fee.
        assertTrue(plan(1) is LabyrinthShopDecision.Close)
    }

    @Test fun projectionCountsOneBranchAndUsesOnlyUnsettledFixedRewardsAndIncome() {
        val shop = node(401, 4, Node.SHOP).copy(nextBlockIds = listOf(402, 403))
        val nodes = listOf(shop, node(402, 4, Node.EX_BATTLE, 404), node(403, 4, Node.SHOP, 404),
            node(404, 4, Node.NORMAL_BATTLE, 501), node(501, 5, Node.SHOP, 502), node(502, 5, Node.BOSS))
        val ctx = context(4, 0, nodes).copy(enhanceNodeIds = setOf(41), observedRelicIds = setOf(40009),
            confirmedBlockIds = setOf(401, 404), confirmedAreaIds = setOf(4))
        val projection = requireNotNull(ctx.shopProjection(ctx.observedRelicIds))
        assertEquals(listOf(DownstreamShop(501, 5, 882, 630)), projection.shops)
        // Three unsettled blocks, one EX with a unit and relic, one final boss and the outstanding Area 5 clear.
        assertEquals((300L + 1000 + 300 + 1500 + 500) * 200, projection.fixedTicks)
        val eventNodes = nodes.map { if (it.blockId == 404L) it.copy(blockType = Node.EVENT) else it }
        val event = BattleExam(0, 4, false, origin = BattleEncounterOrigin.EVENT, blockId = 404, eventAward = -200)
        val eventContext = ctx.copy(remainingGraph = eventNodes.toPlanningRouteGraph(),
            confirmedBlockIds = setOf(401), eventExam = event)
        // Known-award arena battle accounts for timed battle gold (+567 expected / +315 conservative) plus eventAward (-200) and unsettled block + unit drop.
        assertEquals(DownstreamShop(501, 5, 1249, 745), requireNotNull(eventContext.shopProjection(ctx.observedRelicIds)).shops.single())
        assertEquals(projection.fixedTicks + 40_000L, requireNotNull(eventContext.shopProjection(ctx.observedRelicIds)).fixedTicks)
        val unknown = requireNotNull(eventContext.copy(eventExam = null).shopProjection(ctx.observedRelicIds))
        assertTrue(unknown.shops.single().incomeBefore > 882)
        assertEquals(630, unknown.shops.single().conservativeIncomeBefore)
        assertTrue(unknown.nonShopPmf.size > 1)
        assertEquals(1.0, unknown.nonShopPmf.values.sum(), 1e-12)
        val outstanding = requireNotNull(ctx.copy(confirmedAreaIds = emptySet()).shopProjection(ctx.observedRelicIds))
        assertEquals(projection.fixedTicks + 100_000, outstanding.fixedTicks)
    }

    @Test fun nonShopTailCanReachTheFloorWithNoSpendingGold() {
        val ctx = context(5, 0, listOf(node(501, 5, Node.SHOP))).copy(targetScore = 200)
        val projection = ShopProjection(listOf(DownstreamShop(502, 5, 0)), 0, nonShopPmf = mapOf(0L to .6, 20_000L to .4))
        val empty = ShopShelfModel(listOf(1.0 to emptyList()))
        val forecast = planEconomicShop(emptyList(), 0, 5, ctx, projection, emptySet(), emptySet(),
            ShopPlanningPolicy(), empty, empty, 0, null, ShopStockVersion(1, 0))
        assertEquals(.4, forecast.hitProbability, 1e-12)
    }

    @Test fun areaFive1820ComparesTheWholeRowAndHandsTheChoicePoolToThePicker() {
        val stock = listOf(imprint("choice", choice = true), imprint("random-left"), relic(), imprint("random-right"))
        val route = listOf(node(501, 5, Node.SHOP, 502), node(502, 5, Node.BOSS))
        val policy = LabyrinthShopPolicy(choicePoolFor = { setOf("100601", "100701") })
        val context = context(5, 1820, route).copy(enhanceNode21 = true, enhanceNodeIds = setOf(21),
            observedRelicIds = setOf(40003), confirmedBlockIds = setOf(501), targetScore = 4600)
        val relic = decide(policy, stock, context, used = 2, enabled = true)
        assertTrue(relic is LabyrinthShopDecision.BuyRelic)

        val choice = decide(policy, listOf(stock.first()), context.copy(targetScore = 0), used = 2)
            as LabyrinthShopDecision.BuyRoleImprint
        assertTrue(choice.opensRolePicker)
        assertEquals("全体选择印记", choice.label)
        assertEquals(setOf("100601", "100701"), choice.choicePool)
        assertTrue(choice.preferredCharacterId in choice.choicePool)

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
        assertEquals(0, estimatorCalls)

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

    @Test fun observedBasketsRepriceAfter40003AndKeepDuplicateRelicsAndPickerAssignmentsDistinct() {
        val ctx = context(5, 1900, listOf(node(501, 5, Node.SHOP)))
        val empty = ShopShelfModel(listOf(1.0 to emptyList()))
        fun plan(stock: List<ShopItem>, gold: Int, context: LabyrinthRunPlanningContext = ctx) =
            planEconomicShop(stock, gold, 5, context, ShopProjection(emptyList(), 0), emptySet(), emptySet(),
                ShopPlanningPolicy(), empty, empty, 2, null, ShopStockVersion(1, 0))
        val discount = ShopItem("discount", ShopItemKind.RELIC_3STAR, 3800, relicId = 40003, observedPrice = 100)
        val relic = ShopItem("relic", ShopItemKind.RELIC_1STAR, 1800, relicId = 11001, observedPrice = 1800)
        val repriced = plan(listOf(relic, relic.copy(itemId = "duplicate"), discount), 1720)
        assertEquals(ShopFirstAction.Buy("discount"), repriced.action)
        assertEquals(800.0, repriced.expectedPoints, 0.0)
        assertEquals(400.0, plan(listOf(relic, relic.copy(itemId = "duplicate")), 3600).expectedPoints, 0.0)

        val wide = ShopItem("wide", ShopItemKind.ROLE_CHOICE_IMPRINT, 10, choicePool = setOf("A", "B"))
        val narrow = wide.copy(itemId = "narrow", choicePool = setOf("A"))
        val fractional = ctx.copy(targetScore = 3, scoreRemainder = 75,
            scoreSettings = ctx.scoreSettings.copy(unitPts = 1, scoreRates = mapOf(5 to 125)))
        val choice = plan(listOf(wide, narrow), 20, fractional)
        assertEquals(ShopFirstAction.Buy("wide", "B"), choice.action)
        assertEquals(1.0, choice.hitProbability, 0.0)
        assertEquals(3.0, choice.expectedPoints, 0.0)
    }

    @Test fun simulatedRefreshShelvesRespectFourStarBanAndDownstreamReserve() {
        val ctx = context(4, 4000, listOf(node(401, 4, Node.SHOP), node(501, 5, Node.SHOP)))
        val future = ShopShelfModel(listOf(1.0 to listOf(ShopItem("future", ShopItemKind.RELIC_1STAR, 2800))))
        val projection = ShopProjection(listOf(DownstreamShop(501, 5, 0)), 0)
        fun plan(items: List<ShopItem>, gold: Int) = planEconomicShop(emptyList(), gold, 4, ctx, projection,
            emptySet(), emptySet(), ShopPlanningPolicy(refreshFromArea = 4, maxRefreshes = 1),
            ShopShelfModel(listOf(1.0 to items)), future, 0, 300, ShopStockVersion(1, 0))
        val four = ShopItem("capstone", ShopItemKind.RELIC_3STAR, 100, relicId = 35006)
        val three = ShopItem("special", ShopItemKind.RELIC_3STAR, 3800, relicId = 30001)
        assertEquals(ShopFirstAction.Exit, plan(listOf(four), 30_000).action)
        assertEquals(ShopFirstAction.Exit, plan(listOf(four, three), 4000).action)
        assertTrue(plan(listOf(four, three), 30_000).action is ShopFirstAction.Refresh)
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

    @Test fun recordedAreaThreeBuysCheapRelicsEvenWhenTargetCannotBeReached() {
        val route = listOf(node(30601, 3, Node.SHOP, 50701), node(50701, 5, Node.SHOP))
        val ctx = context(3, 8645, route).copy(targetScore = 50_000, observedRelicIds = setOf(50003),
            passEstimator = BattlePassEstimator { _, _ -> error("Shop evaluated a battle") })
        val stock = (1..3).map { star("1100$it", 1) }
        val policy = LabyrinthShopPolicy()
        val buy = decide(policy, stock, ctx, 0) as LabyrinthShopDecision.BuyRelic
        assertTrue(buy.item in stock)
        assertEquals(pathBSource(false), buy.planningSource)
        val unknown = ctx.copy(remainingGraph = null)
        assertTrue(decide(policy, stock + star("35006", 3), unknown, 0) is LabyrinthShopDecision.BuyRelic)
        assertTrue(decide(policy, listOf(star("30001", 3), star("35006", 3), imprint("choice", true)),
            unknown, 0) is LabyrinthShopDecision.Close)
    }

    @Test fun recordedAreaFourOnlyAllowsSpecialThreeStarAfterDownstreamSaturation() {
        val route = listOf(node(40801, 4, Node.SHOP, 50101), node(50101, 5, Node.EX_BATTLE, 50201),
            node(50201, 5, Node.EX_BATTLE, 50701), node(50701, 5, Node.SHOP))
        val ctx = context(4, 15_640, route).copy(observedRelicIds = setOf(40003), enhanceNodeIds = setOf(21, 41))
        assertEquals(DownstreamShop(50701, 5, 2520, 1800), requireNotNull(ctx.shopProjection(ctx.observedRelicIds)).shops.single())
        val special = star("30001", 3, "特殊", "+0")
        val four = star("35006", 3) // A conflicting pack cannot downgrade this catalog capstone.
        val policy = LabyrinthShopPolicy()
        val decision = decide(policy, listOf(four, special, imprint("random")), ctx, 0)
        assertTrue(decision is LabyrinthShopDecision.Close || decision is LabyrinthShopDecision.BuyRoleImprint)
        assertTrue(decide(policy, listOf(four, special), ctx, 0) is LabyrinthShopDecision.Close)
        val rich = ctx.copy(alphaRupee = 35_000)
        assertEquals(special, (decide(policy, listOf(four, special), rich, 0) as LabyrinthShopDecision.BuyRelic).item)
        assertTrue(decide(policy, listOf(four), rich, 0) is LabyrinthShopDecision.Close)
    }

    @Test fun anonymousImprintUsesTheSameRepresentativeWalletForTheModelAndItsCache() {
        val route = listOf(node(501, 5, Node.SHOP, 502), node(502, 5, Node.BOSS))
        val roles = (1001..1005).mapTo(sortedSetOf()) { it.toString() }
        for (relic in listOf(50003, 50009)) {
            val wallets = mutableListOf<Int>()
            val ctx = context(5, 15_000, route).copy(observedRelicIds = setOf(relic), targetScore = 4000,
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
            // Expected score is clear-conditioned (not diluted by pass probability), while hitProbability reflects wallet-dependent pPass.
            assertEquals(forecast(13_000).expectedScore, forecast(12_000).expectedScore, 0.0)
            assertEquals(forecast(9000).expectedScore, forecast(12_000).expectedScore, 0.0)
            assertTrue(forecast(9000).hitProbability < forecast(12_000).hitProbability)
            listOf(4320, 4360, 4400, 4500).forEach { forecast(it) }
            assertEquals(listOf(10_000, 9000, 4000, 4500), wallets)
        }
    }

    @Test fun finalShopSpendsTheCoinRelicWalletAndRanksAllEquivalentRelicsWithoutInference() {
        val route = listOf(node(50701, 5, Node.SHOP, 50801), node(50801, 5, Node.BOSS))
        val low = star("11001", 1, "加速", "1")
        val capstone = star("11002", 1, "守备", "3")
        val policy = LabyrinthShopPolicy()
        for (walletRelic in listOf(50003, 50009)) for (wallet in listOf(1800, 3600)) {
            val ctx = context(5, wallet, route).copy(observedRelicIds = setOf(walletRelic),
                passEstimator = BattlePassEstimator { _, _ -> error("Unexpected estimate") })
            val buy = policy.decide(5, listOf(low, capstone), emptyList(), mapOf(LabyrinthRelicMark.DEFENSE to 12),
                refreshAvailable = false, planningContext = ctx) as LabyrinthShopDecision.BuyRelic
            assertEquals(capstone, buy.item)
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

    @Test fun finalTargetMaximizesExpectedScoreOverLowerExpectedHitGamble() {
        val ctx = context(5, 4110, listOf(node(50701, 5, Node.SHOP))).copy(
            confirmedBlockIds = setOf(50701), confirmedAreaIds = setOf(5), targetScore = 1200, enhanceNodeIds = setOf(21),
            observedRelicIds = setOf(40003) + (11001..11007) + (21001..21003) + listOf(31001, 32001))
        val stock = listOf(relic(), imprint("a"), imprint("b"), imprint("choice", true))
        // Even with targetScore = 1200, expected score ranks first (buying imprints then refreshing yields ~988.13 pts,
        // beating an immediate 600g refresh gamble for 3x 1★ relics with lower expected score).
        val firstAtTarget = decide(LabyrinthShopPolicy(), stock, ctx, used = 1, enabled = true) as LabyrinthShopDecision.BuyRoleImprint
        assertTrue(firstAtTarget.item.slotId in setOf("a", "b"))
        val secured = ctx.copy(confirmedPts = 1200)
        val policy = LabyrinthShopPolicy()
        val first = decide(policy, stock, secured, 1, enabled = true) as LabyrinthShopDecision.BuyRoleImprint
        val remaining = stock - first.item
        val second = decide(policy, remaining, secured.copy(alphaRupee = 3330), 1, enabled = true) as LabyrinthShopDecision.BuyRoleImprint
        val refresh = decide(policy, remaining - second.item, secured.copy(alphaRupee = 2550), 1, enabled = true) as LabyrinthShopDecision.Refresh
        assertEquals(600, refresh.quote?.expectedFee)
        val regular = ShopShelfModel.forOwnedRelics(ctx.observedRelicIds)
        val imprints = listOf("a", "b").map { ShopItem(it, ShopItemKind.ROLE_IMPRINT, 1200) }
        val forecast = planEconomicShop(imprints, 4110, 5, secured, secured.shopProjection(ctx.observedRelicIds),
            ctx.observedRelicIds, emptySet(), ShopPlanningPolicy(), regular, regular, 1, 600, ShopStockVersion(1, 1))
        assertEquals(1.0, forecast.hitProbability, 1e-12)
        assertEquals(988.13, forecast.expectedPoints, .005)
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

    @Test fun princessFestivalImprintsUseFestivalBasePricesAndExposeFlag() {
        val festivalRandom = imprint("fest-r", choice = false).copy(
            titleText = "公主庆典的随机印记",
            roleImprintLabel = "公主庆典职能印记",
        )
        val festivalChoice = imprint("fest-c", choice = true).copy(
            titleText = "公主庆典的选择印记",
            roleImprintLabel = "公主庆典职能印记",
        )
        assertTrue(festivalRandom.isPrincessFestivalImprint())
        assertTrue(festivalChoice.isPrincessFestivalImprint())
        assertEquals(1800, festivalRandom.shopBasePrice())
        assertEquals(3600, festivalChoice.shopBasePrice())

        val route = listOf(node(50701, 5, Node.SHOP))
        val policy = LabyrinthShopPolicy()
        val unaffordable = decide(policy, listOf(festivalRandom), context(5, 1300, route), used = 0)
        assertTrue(unaffordable is LabyrinthShopDecision.Close)
        val affordable = decide(policy, listOf(festivalRandom), context(5, 1800, route), used = 0) as LabyrinthShopDecision.BuyRoleImprint
        assertTrue(affordable.princessFestival)
    }

    @Test fun shopProjectionUsesBossTeamCountPriorsAndPreservesEventGoldBranchSupport() {
        // Area 3 SHOP -> Area 3 BOSS (non-final) -> Area 4 SHOP:
        // Expected Boss income uses 1/2/3-team priors (0.65 / 0.25 / 0.10) instead of hardcoding team-1 54s,
        // and conservativeIncomeBefore uses team-3 @ 30s (0 team bonus).
        val bossRoute = listOf(node(306, 3, Node.SHOP, 307), node(307, 3, Node.BOSS, 401), node(401, 4, Node.SHOP))
        val bossCtx = context(3, 0, bossRoute)
        val bossShop = requireNotNull(bossCtx.shopProjection(emptySet())).shops.single()
        assertEquals(3, bossShop.incomePmf.size)
        assertEquals(1.0, bossShop.incomePmf.values.sum(), 1e-12)
        // Team-3 @ 30s in Area 3 non-final Boss (no enhance 41): 0 + 10 * 30 = 300g (vs team-1 @ 54s: 2,840g).
        assertEquals(300, bossShop.conservativeIncomeBefore)
        assertTrue("Expected Boss income ${bossShop.incomeBefore} < team-1 2840", bossShop.incomeBefore in 2100..2600)

        // Random event gold PMF (2/3 * 1000g, 1/3 * 3000g) crosses a 2500g downstream shop threshold on the 1/3 branch
        // even though the scalar average (1667g) cannot afford 2500g.
        val shelf = ShopShelfModel(listOf(1.0 to listOf(ShopItem("relic-2500", ShopItemKind.RELIC_2STAR, 2500))))
        val pmfProjection = ShopProjection(
            shops = listOf(DownstreamShop(401, 4, incomeBefore = 1667, conservativeIncomeBefore = 1000,
                incomePmf = mapOf(1000 to 2.0 / 3.0, 3000 to 1.0 / 3.0))),
            fixedTicks = 0L,
        )
        val collapsedProjection = ShopProjection(
            shops = listOf(DownstreamShop(401, 4, incomeBefore = 1667, conservativeIncomeBefore = 1000,
                incomePmf = mapOf(1667 to 1.0))),
            fixedTicks = 0L,
        )
        val shopPolicy = ShopPlanningPolicy(refreshEnabled = false, area4ShelfModel = shelf)
        val ctx = context(3, 0, listOf(node(306, 3, Node.SHOP)))
        val withBranches = planEconomicShop(emptyList(), 0, 3, ctx, pmfProjection, emptySet(), emptySet(),
            shopPolicy, shelf, shelf, 0, null, ShopStockVersion(1, 0))
        val collapsed = planEconomicShop(emptyList(), 0, 3, ctx, collapsedProjection, emptySet(), emptySet(),
            shopPolicy, shelf, shelf, 0, null, ShopStockVersion(1, 0))
        assertEquals(400.0 / 3.0, withBranches.expectedPoints, 1e-6)
        assertEquals(0.0, collapsed.expectedPoints, 1e-9)
    }

    @Test fun planGlobalShopVisitRepricesObservedItemsAfterDiscountRelicAndExcludesCapstones() {
        val settings = ScoreSettings.currentOfficial()
        val config = ScoreTargetGateConfig(shopPolicy = ShopPlanningPolicy(refreshEnabled = false))
        val emptyShelf = ShopShelfModel(listOf(1.0 to emptyList()))
        val discount = ShopItem("disc", ShopItemKind.RELIC_2STAR, 2800, relicId = 40003, observedPrice = 1000)
        // observedPrice was 1800 before buying 40003; after buying 40003 (10% discount), 1800 -> 1620 (affordable with 1620g left!).
        val relic = ShopItem("r1", ShopItemKind.RELIC_1STAR, 1800, relicId = 11001, observedPrice = 1800)
        val bannedCapstone = ShopItem("cap", ShopItemKind.RELIC_3STAR, 9999, relicId = 35006, observedPrice = 100)
        val start = ShopExitState(gold = 2620, scoreTicks = 0L, roles = emptySet(), relics = emptySet(), marks = emptyMap(), reviveAvailable = false)
        val plan = planGlobalShopVisit(
            offers = listOf(discount, relic, bannedCapstone),
            initial = start,
            settings = settings,
            difficulty = 5,
            discountFor = { state -> ShopDiscountModel(relic40003 = 40003 in state.relics) },
            shelfModel = emptyShelf,
            stock = ShopStockVersion(1, 0),
            used = 0,
            isLastReachableShop = true,
            area = 5,
            refreshButtonEnabled = false,
            targetScore = 0L,
            config = config,
        )
        // Must buy 40003 first, then buy 11001 at repriced 1620g (+800 d5), and NEVER buy banned 35006 despite 100g observedPrice!
        assertEquals(ShopFirstAction.Buy(discount.itemId), plan.firstAction)
        assertEquals(800.0, plan.value.expectedScore, 1e-6)
        assertTrue(plan.exitStates.value.all { 35006 !in it.relics && 40003 in it.relics && 11001 in it.relics })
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

    private fun star(id: String, rarity: Int, mark: String = "守备", bonus: String = "1") =
        relic().let { it.copy(slotId = id, relicMatch = it.relicMatch!!.copy(
            relicId = id, rarity = rarity, attribute = mark, attributeBonus = bonus)) }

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

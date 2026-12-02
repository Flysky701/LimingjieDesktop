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
                nameless.copy(imprintLabelPending = true), unrecognized, missingPrice)) {
            val wait = decide(policy, listOf(pending), context, 0) as LabyrinthShopDecision.Wait
            assertEquals(LabyrinthShopWaitKind.ITEMS, wait.kind)
            assertFalse(pending.isIdentifiedOffer())
        }
        for (skipped in listOf(exhausted, exhausted.copy(kind = LabyrinthShopItemKind.UNKNOWN),
                nameless, nameless.copy(choiceRoleImprint = false, roleImprintLabel = " "))) {
            assertFalse(skipped.isIdentifiedOffer())
            assertTrue(decide(policy, listOf(skipped), context, 0) is LabyrinthShopDecision.Close)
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
        val random = decide(policy, stock, slowRelic, used = 2, enabled = true)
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

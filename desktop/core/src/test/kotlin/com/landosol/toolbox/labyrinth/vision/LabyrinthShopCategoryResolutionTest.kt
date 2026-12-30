package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.labyrinth.LabyrinthShopDecision
import com.landosol.toolbox.labyrinth.LabyrinthShopPolicy
import com.landosol.toolbox.labyrinth.LabyrinthShopScanController
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import com.landosol.toolbox.vision.NativeBitmap
import com.landosol.toolbox.vision.PixelImage
import kotlinx.serialization.json.*

class LabyrinthShopCategoryResolutionTest {
    @Test fun `logged screenshot and OCR readings classify all three imprints against packaged relic catalog`() {
        val root = generateSequence(File(".").canonicalFile, File::getParentFile)
            .first { File(it, "desktop/core/src/test/resources/shop/imprints-20260914.jpg").isFile }
        val resources = File(root, "desktop/core/src/main/resources/assets/resource-packs/cn-bilibili")
        val templates = File(resources, "icons/relics").listFiles()!!.filter { it.extension == "png" }.map {
            LabyrinthRelicTemplate(it.nameWithoutExtension, it.nameWithoutExtension, "弱体", "1", "", readImage(it))
        }
        val raw = LabyrinthShopRecognizer(readImage(File(resources, "vision/shop/shop_buy_button.png")), templates)
            .recognize(readImage(File(root, "desktop/core/src/test/resources/shop/imprints-20260914.jpg")))
        val log = Json.parseToJsonElement(File(root, "desktop/core/src/test/resources/shop/imprints-20260914.json").readText()).jsonObject
        val titles = log.getValue("items").jsonArray.map { it.jsonObject.getValue("titleText").jsonPrimitive.content }
        // The recognizer now reports all six fixed slots; only the three fully visible goods
        // are actionable and match the three logged OCR titles.
        val visible = raw.items.filter { it.purchasable }
        assertEquals(3, visible.size)
        val classified = visible.mapIndexed { i, item -> resolver.resolve(item, titles[i], i.toLong(), 0) }
        assertTrue(classified.all { it.kind == LabyrinthShopItemKind.ROLE_IMPRINT && it.relicMatch == null })
        assertEquals("增益型职能印记", classified[2].roleImprintLabel)
        assertTrue(decide(classified) is LabyrinthShopDecision.BuyRoleImprint)
    }

    private fun readImage(file: File): PixelImage {
        val image = Class.forName("javax.imageio.ImageIO").getMethod("read", File::class.java).invoke(null, file)
        val width = image.javaClass.getMethod("getWidth").invoke(image) as Int
        val height = image.javaClass.getMethod("getHeight").invoke(image) as Int
        val pixels = IntArray(width * height)
        image.javaClass.getMethod("getRGB", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, IntArray::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(image, 0, 0, width, height, pixels, 0, width)
        return PixelImage(width, height, pixels)
    }
    private val resolver = LabyrinthShopCategoryResolution()
    private val rect = EntryPixelRect(0, 0, 100, 100)
    private fun item(id: String = "3", recognized: Boolean = false) = LabyrinthShopItemMatch(
        id, rect, rect, 0.99, 1.0, LabyrinthShopItemStatus.AVAILABLE,
        relicMatch = LabyrinthRelicMatch(slotId = id, relicId = if (recognized) "40005" else null,
            displayName = "候选遗物", attribute = "弱体", attributeBonus = "1", effect = null,
            confidence = 0.715, rarity = if (recognized) 1 else 0,
            screenRect = rect, iconRect = rect, rivalMargin = 0.000338),
    )
    private fun decide(items: List<LabyrinthShopItemMatch>, area: Int = 3, purchased: Int = 0,
                       refreshAvailable: Boolean = true) =
        LabyrinthShopPolicy().decide(area, items, emptyList(), refreshAvailable = refreshAvailable,
            relicPurchasesInCycle = purchased, coinBalance = 999999)

    @Test fun `random role scope does not override the imprint form`() {
        val selector = resolver.resolve(item(recognized = true), "随机职能的选择印记", 1, 0)
        assertTrue(selector.choiceRoleImprint)
        assertEquals("随机职能印记", selector.roleImprintLabel)
        assertTrue(decide(listOf(selector)) is LabyrinthShopDecision.Close)
        val random = resolver.resolve(item(), "随机职能的随机印记", 2, 0)
        assertFalse(random.choiceRoleImprint)
        assertTrue(decide(listOf(random)) is LabyrinthShopDecision.BuyRoleImprint)
        for (title in listOf("随机职能的印记", "职能的随机/选择印记")) {
            assertTrue(decide(listOf(random.copy(titleText = title))) is LabyrinthShopDecision.Close)
        }
    }

    @Test fun `title classification overrides even a recognized relic icon`() {
        val result = resolver.resolve(item(recognized = true), "增益型识能的随机印记", 22, 0)
        assertEquals(LabyrinthShopItemKind.ROLE_IMPRINT, result.kind)
        assertEquals("增益型职能印记", result.roleImprintLabel)
        assertNull(result.relicMatch)
    }

    @Test fun `relic cannot be bought until its title was checked`() {
        assertTrue(decide(listOf(resolver.resolve(item(recognized = true), null, null, 0))) is LabyrinthShopDecision.Wait)
        assertTrue(decide(listOf(resolver.resolve(item(recognized = true), "候选遗物", 1, 0))) is LabyrinthShopDecision.BuyRelic)
    }

    private fun ambiguousRelicCandidate(topId: String = "21001", confidence: Double = 0.799650): LabyrinthShopItemMatch {
        val slot = item("shop_item_2")
        return slot.copy(relicMatch = LabyrinthRelicMatch(
            slotId = slot.slotId, relicId = null, displayName = null, attribute = null, attributeBonus = null,
            effect = null, confidence = confidence, screenRect = rect, iconRect = rect,
            suspectedRelicId = topId, rivalConfidence = confidence - 0.047443, rivalMargin = 0.047443,
        ))
    }

    @Test fun `exact CN title confirms the logged low-margin relic and restores catalog metadata`() {
        val candidate = ambiguousRelicCandidate()
        assertFalse(requireNotNull(candidate.relicMatch).recognized)

        val result = resolver.resolve(candidate, "流烈耳饰", 353L, 0)
        assertEquals(LabyrinthShopItemKind.RELIC, result.kind)
        assertEquals(LabyrinthShopCategoryState.READY, result.categoryState)
        assertEquals(1, result.categoryAttempt)
        val relic = requireNotNull(result.relicMatch)
        assertEquals("21001", relic.relicId)
        assertEquals("流烈の耳飾り", relic.displayName)
        assertEquals("加速", relic.attribute)
        assertEquals("2", relic.attributeBonus)
        assertEquals("TP上升 +10", relic.effect)
        assertEquals(2, relic.rarity)
        assertTrue(decide(listOf(result), area = 5) is LabyrinthShopDecision.BuyRelic)
    }

    @Test fun `CN doom staff title resolves the ambiguous second shop slot before exhaustion`() {
        val candidate = ambiguousRelicCandidate(topId = "22002", confidence = 0.824389)
        val result = resolver.resolve(candidate, "终焉邪眼杖", 189L, 0)
        assertEquals(LabyrinthShopCategoryState.READY, result.categoryState)
        assertEquals("22002", result.relicMatch?.relicId)
        assertEquals("邪眼杖ドゥーム", result.relicMatch?.displayName)
        assertEquals(LabyrinthShopItemKind.UNKNOWN, resolver.resolve(ambiguousRelicCandidate(), "终焉邪眼杖", 190L, 0).kind)
    }

    @Test fun `exact relic title cannot confirm a different top icon candidate`() {
        val result = resolver.resolve(ambiguousRelicCandidate(topId = "21002"), "流烈耳饰", 1L,
            LabyrinthShopCategoryResolution.MAX_ATTEMPTS)
        assertEquals(LabyrinthShopItemKind.UNKNOWN, result.kind)
        assertEquals(LabyrinthShopCategoryState.EXHAUSTED, result.categoryState)
        assertNull(requireNotNull(result.relicMatch).relicId)
    }

    @Test fun `exact relic title cannot confirm an icon below the absolute confidence floor`() {
        val result = resolver.resolve(ambiguousRelicCandidate(confidence = 0.499999), "流烈耳饰", 1L, 0)
        assertEquals(LabyrinthShopItemKind.UNKNOWN, result.kind)
        assertEquals(LabyrinthShopCategoryState.READING, result.categoryState)
        assertNull(requireNotNull(result.relicMatch).relicId)
    }

    @Test fun `title containing the relic name is not an exact catalog match`() {
        val result = resolver.resolve(ambiguousRelicCandidate(), "流烈耳饰碎片", 1L, 0)
        assertEquals(LabyrinthShopItemKind.UNKNOWN, result.kind)
        assertEquals(LabyrinthShopCategoryState.READING, result.categoryState)
        assertNull(requireNotNull(result.relicMatch).relicId)
    }

    @Test fun `variant advances on completed OCR, not on elapsed time`() {
        // A pending read (completed = false) never advances the variant, however long it waits,
        // as long as the engine is answering other slots: this is the bundle-134750 bug, where a
        // 3 s clock retired titles whose OCR was still queued and closed the shop after one buy.
        assertEquals(0, resolver.attempt("3", 100, 0))
        resolver.noteVariantOutcome("3", 100, 0, false, engineLastCompletedAt = 2_500, now = 3_000)
        assertEquals(0, resolver.attempt("3", 100, 3_000))
        // Third slot in a serial queue waits ~16 s for its turn on the reporting device; engine
        // progress in that window must keep it waiting rather than burn a crop variant.
        resolver.noteVariantOutcome("3", 100, 0, false, engineLastCompletedAt = 14_000, now = 16_000)
        assertEquals(0, resolver.attempt("3", 100, 16_000))
        // A completed-but-unresolved read retires the variant.
        resolver.noteVariantOutcome("3", 100, 0, true, engineLastCompletedAt = 16_500, now = 16_500)
        assertEquals(1, resolver.attempt("3", 100, 16_600))
        resolver.noteVariantOutcome("3", 100, 1, true, engineLastCompletedAt = 17_000, now = 17_000)
        assertEquals(2, resolver.attempt("3", 100, 17_100))
        resolver.noteVariantOutcome("3", 100, 2, true, engineLastCompletedAt = 17_500, now = 17_500)
        assertEquals(3, resolver.attempt("3", 100, 17_600))
        // A stale variant index cannot double-advance, and EXHAUSTED never advances further.
        resolver.noteVariantOutcome("3", 100, 1, true, engineLastCompletedAt = 17_700, now = 17_700)
        assertEquals(3, resolver.attempt("3", 100, 17_800))
        // A new fingerprint and clear() both reset the counter.
        assertEquals(0, resolver.attempt("3", 101, 18_000))
        resolver.clear()
        assertEquals(0, resolver.attempt("3", 101, 18_001))
    }

    @Test fun `only a silent OCR engine trips the backstop so the shop can never hang`() {
        assertEquals(0, resolver.attempt("s", 7, 0))
        // Engine still answering other slots: no advance, no matter how long this one waits.
        resolver.noteVariantOutcome("s", 7, 0, false, engineLastCompletedAt = 30_000, now = 45_000)
        assertEquals(0, resolver.attempt("s", 7, 45_000))
        // Engine silent since 30_000: one tick short of the backstop still waits.
        resolver.noteVariantOutcome("s", 7, 0, false, engineLastCompletedAt = 30_000, now = 49_999)
        assertEquals(0, resolver.attempt("s", 7, 49_999))
        resolver.noteVariantOutcome("s", 7, 0, false, engineLastCompletedAt = 30_000, now = 50_000)
        assertEquals(1, resolver.attempt("s", 7, 50_000))
    }

    @Test fun `title jitter exhausts the slot after three transitions and ten seconds`() {
        assertEquals(0, resolver.attempt("3", 100, 0))
        resolver.noteVariantOutcome("3", 100, 0, true, engineLastCompletedAt = 500, now = 500)
        assertEquals(1, resolver.attempt("3", 100, 600))
        assertEquals(0, resolver.attempt("3", 101, 1_000))
        assertEquals(0, resolver.attempt("3", 100, 5_000))
        assertEquals(0, resolver.attempt("3", 101, 9_999))

        val attempt = resolver.attempt("3", 101, 10_000)
        assertEquals(3, attempt)
        assertEquals(LabyrinthShopCategoryState.EXHAUSTED, resolver.resolve(item(), null, null, attempt).categoryState)
        assertEquals(3, resolver.attempt("3", 102, 10_001))

        assertTrue(resolver.labelGraceOpen("3", 11_000))
        resolver.resetSlot("3")
        assertEquals(0, resolver.attempt("3", 102, 23_000))
        assertTrue(resolver.labelGraceOpen("3", 23_000))
    }

    @Test fun `expanded crop jitter uses the same slot budget with an unchanged title`() {
        assertEquals(0, resolver.attempt("3", 100, 1_000))
        resolver.noteVariantOutcome("3", 100, 0, true, engineLastCompletedAt = 2_000, now = 2_000)
        resolver.noteVariantOutcome("3", 100, 1, true, engineLastCompletedAt = 3_000, now = 3_000)
        assertEquals(2, resolver.attempt("3", 100, 4_000))
        assertEquals(2, resolver.noteVariantChurn("3", 201, 4_000))
        assertEquals(2, resolver.noteVariantChurn("3", 202, 6_000))
        assertEquals(2, resolver.noteVariantChurn("3", 201, 8_000))
        assertEquals(2, resolver.noteVariantChurn("3", 201, 11_000))

        val attempt = resolver.noteVariantChurn("3", 202, 11_001)
        assertEquals(3, attempt)
        assertEquals(LabyrinthShopCategoryState.EXHAUSTED, resolver.resolve(item(), null, null, attempt).categoryState)
        assertEquals(3, resolver.attempt("3", 100, 11_002))
    }

    @Test fun `three completed unresolved reads skip item without assuming exhausted relic stock`() {
        val imprint = resolver.resolve(item("1"), "攻击型职能的随机印记", 1, 0)
        assertTrue(decide(listOf(resolver.resolve(item(), "看不清", 2, 0))) is LabyrinthShopDecision.Wait)
        val skipped = resolver.resolve(item(), "看不清", 4, 3)
        assertTrue(decide(listOf(imprint, skipped), area = 5, refreshAvailable = false) is LabyrinthShopDecision.BuyRoleImprint)
        assertTrue(decide(listOf(skipped), area = 5, refreshAvailable = false) is LabyrinthShopDecision.Close)
    }

    /**
     * 2026-11-09: a shop title read as "职能印记" with no role name. That is a READY imprint, so
     * the policy used to end the visit; the recovery window below is what keeps the remaining crop
     * variants (and therefore the purchase) alive without letting a run park forever.
     */
    @Test fun `a nameless imprint keeps a bounded grace window for the remaining crops`() {
        val nameless = resolver.resolve(item(), "职能印记", 1, 0)
        assertEquals(LabyrinthShopItemKind.ROLE_IMPRINT, nameless.kind)
        assertNull(nameless.roleImprintLabel)
        assertTrue(resolver.needsRoleName(nameless))

        assertTrue(resolver.labelGraceOpen("3", 1_000))
        // The window starts on the first nameless read, so later frames do not extend it.
        assertTrue(resolver.labelGraceOpen("3", 12_999))
        assertFalse(resolver.labelGraceOpen("3", 13_000))
        // A named imprint never asks for a retry.
        assertFalse(resolver.needsRoleName(resolver.resolve(item(), "增益型职能的随机印记", 2, 0)))
        // A new shop visit restarts the window.
        resolver.clear()
        assertTrue(resolver.labelGraceOpen("3", 20_000))
    }

    @Test fun `accepted OCR keeps an expired nameless imprint settled and retries a lost relic match`() {
        val bitmap = NativeBitmap.create(100, 100)
        var now = 1_000L
        var title = "职能印记"
        val reader = LabyrinthShopItemResolver(submitTextRead = { _, done -> done(title) }, clock = { now })
        fun read(iconRecognized: Boolean = false): LabyrinthShopItemMatch {
            val frame = LabyrinthEntryFrameResult(
                LabyrinthEntryPageObservation(LabyrinthEntryPageState.SHOP, 1.0, emptyMap(), LabyrinthAnchorScores(emptyMap())),
                matchedFeatures = emptyList(), elapsedMillis = 1L, shopObservation = LabyrinthShopObservation(
                    listOf(item(recognized = iconRecognized).copy(titleRect = EntryPixelRect(10, 20, 64, 10)))))
            return requireNotNull(reader.resolve(bitmap, frame).shopObservation).items.single()
        }
        try {
            read()
            assertTrue(read().imprintLabelPending)
            repeat(4) { now += 500; read() } // Finish the remaining crop variants during grace.
            now = 12_999
            assertTrue(read().imprintLabelPending)
            now = 13_000
            repeat(3) {
                val expired = read()
                assertEquals(LabyrinthShopItemKind.ROLE_IMPRINT, expired.kind)
                assertNull(expired.roleImprintLabel)
                assertFalse(expired.imprintLabelPending)
                now += 500
            }
            reader.clear()
            title = "遗物"
            read(iconRecognized = true)
            assertEquals(LabyrinthShopItemKind.RELIC, read(iconRecognized = true).kind)
            assertEquals(LabyrinthShopCategoryState.READING, read().categoryState)
            repeat(5) { now += 500; read() }
            assertEquals(LabyrinthShopCategoryState.EXHAUSTED, read().categoryState)
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun `remaining titles finish bounded reading after third relic purchase`() {
        assertTrue(decide(listOf(resolver.resolve(item(), null, null, 0)), purchased = 3,
            refreshAvailable = false) is LabyrinthShopDecision.Wait)
        assertTrue(decide(listOf(resolver.resolve(item(), null, null, 3)), purchased = 3,
            refreshAvailable = false) is LabyrinthShopDecision.Close)
    }

    @Test fun persistentUnknownButtonStopsBlockingOnlyItsOwnCardAfterFreshReads() {
        val bitmap = NativeBitmap.create(100, 100)
        val reader = LabyrinthShopItemResolver { _, _ -> error("Unconfirmed card entered title OCR") }
        val candidate = item(recognized = true).copy(status = LabyrinthShopItemStatus.UNKNOWN)
        val frame = LabyrinthEntryFrameResult(
            LabyrinthEntryPageObservation(LabyrinthEntryPageState.SHOP, 1.0, emptyMap(), LabyrinthAnchorScores(emptyMap())),
            matchedFeatures = emptyList(), elapsedMillis = 1L, shopObservation = LabyrinthShopObservation(
                listOf(candidate), viewport = LabyrinthShopViewport(true, true, 0), visualFingerprint = 9))
        fun read(at: Long) = requireNotNull(reader.resolve(bitmap, frame, at).shopObservation).items.single()
        try {
            val pending = read(1000)
            assertEquals(LabyrinthShopCategoryState.READING, pending.categoryState)
            assertEquals(LabyrinthShopItemStatus.UNKNOWN, read(1000).status)
            assertEquals(LabyrinthShopItemStatus.UNKNOWN, read(1499).status)
            val skipped = read(1500)
            assertEquals(LabyrinthShopItemStatus.UNCONFIRMED, skipped.status)
            assertFalse(skipped.purchasable)
            assertNull(skipped.relicMatch)
            val ready = item("other", recognized = true).copy(kind = LabyrinthShopItemKind.RELIC,
                buyButtonRect = rect.copy(left = 100))
            for (aggregate in listOf(false, true)) {
                val scan = LabyrinthShopScanController()
                fun view(item: LabyrinthShopItemMatch) = requireNotNull(frame.shopObservation).copy(items = listOf(item, ready))
                scan.observe(view(pending), 1000, 1000, aggregate = aggregate)
                assertTrue(scan.observe(view(pending), 1100, 1100, aggregate = aggregate) is LabyrinthShopScanController.Step.Wait)
                assertTrue(scan.observe(view(skipped), 1500, 1500, aggregate = aggregate) is LabyrinthShopScanController.Step.Evaluate)
                scan.advance(view(skipped), 1500)
                assertTrue(scan.complete)
                val stock = if (aggregate) scan.wholeShelfItems(view(skipped)) else view(skipped).items
                assertEquals(ready.slotId, (decide(stock) as LabyrinthShopDecision.BuyRelic).item.slotId)
            }
            reader.clear()
            assertEquals(LabyrinthShopItemStatus.UNKNOWN, read(2000).status)
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun `three imprints recover stock and follow area refresh rules`() {
        val items = listOf("攻击型职能的随机印记", "治疗型职能的随机印记", "增益型识能的随机印记")
            .mapIndexed { i, title -> resolver.resolve(item(i.toString()), title, i.toLong(), 0) }
        assertTrue(decide(items, 3) is LabyrinthShopDecision.BuyRoleImprint)
        // The generic path recovers the lost purchase counter when all three slots are imprints.
        assertTrue(decide(items, 6) is LabyrinthShopDecision.Refresh)
    }

    /**
     * 2026-09-22 shop: two 坦克型职能的随机印记 at 780 beside a 破防型职能的选择印记 at 1,820.
     * Both grant a character of the named class, but the choice variant costs more than twice as
     * much and opens a full-roster picker the run then has to answer, so the random one wins.
     */
    @Test fun `a random imprint is preferred over the pricier choice imprint`() {
        val choice = resolver.resolve(item("1"), "破防型职能的选择印记", 1, 0)
        val random = resolver.resolve(item("2"), "坦克型职能的随机印记", 2, 0)
        assertTrue(choice.choiceRoleImprint)
        assertFalse(random.choiceRoleImprint)

        // Listed choice-first, the random one must still be the purchase.
        val preferred = decide(listOf(choice, random), area = 5) as LabyrinthShopDecision.BuyRoleImprint
        assertEquals("2", preferred.item.slotId)
        assertFalse(preferred.opensRolePicker)

        // 2026-11-01 rule: inside areas 3/5 a role-specific 选择 imprint is skipped outright
        // (随机 780 against 选择 1,820 for the same class), so a lone choice imprint ends the visit.
        assertTrue("area 5 must skip a lone choice imprint",
            decide(listOf(choice), area = 5, refreshAvailable = false) is LabyrinthShopDecision.Close)
        assertTrue(decide(listOf(choice), area = 2) is LabyrinthShopDecision.Close)

        // Among equals the leftmost slot keeps the pick deterministic.
        val second = resolver.resolve(item("3"), "坦克型职能的随机印记", 3, 0)
        val tie = decide(listOf(second, random), area = 5) as LabyrinthShopDecision.BuyRoleImprint
        assertEquals("2", tie.item.slotId)
    }
}

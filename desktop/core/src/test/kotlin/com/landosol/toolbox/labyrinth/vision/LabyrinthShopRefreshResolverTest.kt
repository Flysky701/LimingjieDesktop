package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState.*
import com.landosol.toolbox.vision.NativeBitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LabyrinthShopRefreshResolverTest {
    @Test fun expiredCachedCropsAreReadAgainWithoutLoggingRecognizedText() {
        Reader("更新确认 PRIVATE_FIXTURE", refreshPending = true).use { reader ->
            repeat(7) { reader.resolve(UNKNOWN) }
            val previous = requireNotNull(reader.resolve(UNKNOWN))
            assertTrue(previous.confirmed)
            val expired = requireNotNull(reader.resolve(UNKNOWN, advance = 1_500))
            assertTrue(!expired.confirmed)
            assertEquals(previous.capturedAtMillis, expired.capturedAtMillis)
            repeat(3) { reader.resolve(UNKNOWN) }
            val fresh = requireNotNull(reader.resolve(UNKNOWN))
            assertTrue(fresh.authorizesRefresh(300))
            assertTrue(fresh.capturedAtMillis > previous.capturedAtMillis)
            assertTrue(shopLogs().none { "PRIVATE_FIXTURE" in it })
        }
    }

    @Test fun `unrelated modals submit no OCR and write no shop refresh logs`() {
        Reader("移动目标确认").use { reader ->
            val logsBefore = shopLogs()
            repeat(3) {
                // Login navigation can see a title or an unclassified dialog.
                for (page in listOf(TITLE_WAITING_TAP, UNKNOWN, NODE_SELECTION, SHOP_PURCHASE_CONFIRMATION)) {
                    assertNull(reader.resolve(page))
                }
            }
            assertNull(reader.resolve(SHOP, hasModal = false))
            assertEquals(0, reader.titleCalls)
            assertEquals(0, reader.feeCalls)
            assertEquals(logsBefore, shopLogs())
        }
    }

    @Test fun `refresh and exit retain their confirmation and fee rules`() {
        for (page in listOf(SHOP, SHOP_EXIT_CONFIRMATION, UNKNOWN, SHOP_PURCHASE_CONFIRMATION)) {
            Reader("更新商店商品确认 是否消耗阿尔法金币刷新商品", refreshPending = page == UNKNOWN || page == SHOP_PURCHASE_CONFIRMATION).use { reader ->
                repeat(3) { reader.resolve(page) }
                assertTrue(page.name, requireNotNull(reader.resolve(page)).authorizesRefresh(300))
                assertTrue(reader.feeCalls >= 2)
            }
        }
        Reader("是否离开商店").use { reader ->
            repeat(2) { reader.resolve(SHOP_EXIT_CONFIRMATION) }
            val exit = requireNotNull(reader.resolve(SHOP_EXIT_CONFIRMATION))
            assertEquals(LabyrinthShopRefreshDialogKind.EXIT, exit.kind)
            assertTrue(exit.confirmed)
            assertEquals(0, reader.feeCalls)
        }
        // Exit confirmation still runs title/body OCR when the dual-button detector misses.
        Reader("是否离开商店").use { reader ->
            repeat(2) { reader.resolve(SHOP_EXIT_CONFIRMATION, hasModal = false) }
            val exit = requireNotNull(reader.resolve(SHOP_EXIT_CONFIRMATION, hasModal = false))
            assertEquals(LabyrinthShopRefreshDialogKind.EXIT, exit.kind)
            assertTrue(exit.confirmed)
            assertEquals(0, reader.feeCalls)
        }
    }

    @Test fun `session expiry reads surface only error evidence without shop logs`() {
        val logsBefore = shopLogs()
        Reader("返回标题", readSessionExpiry = true).use { reader ->
            reader.resolve(UNKNOWN)
            assertTrue(requireNotNull(reader.resolve(UNKNOWN)).isErrorPrompt)
            assertEquals(0, reader.feeCalls)
        }
        Reader("移动目标确认", readSessionExpiry = true).use { reader ->
            repeat(2) { assertNull(reader.resolve(NODE_SELECTION)) }
            assertEquals(0, reader.feeCalls)
        }
        assertEquals(logsBefore, shopLogs())
    }

    private fun shopLogs() = AppLogger.snapshot().decodeToString().lineSequence()
        .filter { "LabyrinthShopRefresh: kind=" in it }.toList()

    private class Reader(text: String, refreshPending: Boolean = false, readSessionExpiry: Boolean = false) : AutoCloseable {
        private val bitmap = NativeBitmap.create(1920, 1080)
        private var now = 1_000L
        var titleCalls = 0
            private set
        var feeCalls = 0
            private set
        private val resolver = LabyrinthShopRefreshResolver(
            submitTextRead = { _, complete -> titleCalls++; complete(text) },
            readSessionExpiryDialog = { readSessionExpiry },
            submitFeeRead = { _, complete -> feeCalls++; complete("300") },
            isShopRefreshPending = { refreshPending },
            clock = { now },
        )
        private val modal = LabyrinthNodeMoveConfirmationObservation(
            confidence = 0.9,
            confirmButtonRect = EntryPixelRect(1000, 700, 180, 70),
            cancelButtonRect = EntryPixelRect(700, 700, 180, 70),
        )

        fun resolve(page: LabyrinthEntryPageState, hasModal: Boolean = true, advance: Long = 400L): LabyrinthShopRefreshDialog? {
            now += advance
            val frame = LabyrinthEntryFrameResult(
                observation = LabyrinthEntryPageObservation(
                    page, 0.95, emptyMap(), LabyrinthAnchorScores(mapOf(EntryAnchorId.SESSION_ERROR_TITLE to 0.55)),
                ),
                matchedFeatures = emptyList(),
                elapsedMillis = 1L,
                nodeMoveConfirmation = modal.takeIf { hasModal },
            )
            return resolver.resolve(bitmap, frame, now).shopRefreshDialog
        }

        override fun close() = bitmap.recycle()
    }
}

package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.labyrinth.LabyrinthCharacterAttribute
import com.landosol.toolbox.vision.PixelImage
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LabyrinthBattleTeamRecognitionTest {
    @Test
    fun `battle geometry follows moved borders even when portrait samples are unchanged`() {
        assertChangedGeometryIsRemeasured(
            opening = false,
            before = openingFrameWithThumb(0, 0, intArrayOf(365), rowColumnCounts = intArrayOf(5)),
            after = openingFrameWithThumb(0, 0, intArrayOf(425), rowColumnCounts = intArrayOf(5)),
        )
    }

    @Test
    fun `opening geometry follows moved borders even when portrait samples are unchanged`() {
        assertChangedGeometryIsRemeasured(
            opening = true,
            before = openingFrameWithThumb(0, 0, intArrayOf(365), rowColumnCounts = intArrayOf(5)),
            after = openingFrameWithThumb(0, 0, intArrayOf(425), rowColumnCounts = intArrayOf(5)),
        )
    }

    @Test
    fun `horizontal card movement invalidates geometry in both editors`() {
        for (opening in listOf(false, true)) {
            assertChangedGeometryIsRemeasured(
                opening,
                before = openingFrameWithThumb(0, 0, intArrayOf(365), rowColumnCounts = intArrayOf(5)),
                after = openingFrameWithThumb(0, 0, intArrayOf(365),
                    columnLefts = AVAILABLE_SLOT_X.map { it + 12 }.toIntArray(),
                    rowColumnCounts = intArrayOf(5)),
            )
        }
    }

    @Test
    fun `second row movement with the same scrollbar invalidates both editor layouts`() {
        for (opening in listOf(false, true)) {
            assertChangedGeometryIsRemeasured(
                opening,
                before = openingFrameWithThumb(367, 826, intArrayOf(283, 495),
                    rowColumnCounts = intArrayOf(8, 5)),
                after = openingFrameWithThumb(367, 826, intArrayOf(283, 555),
                    rowColumnCounts = intArrayOf(8, 5)),
            )
        }
    }

    @Test
    fun `filtered card count invalidates geometry even without a scrollbar change`() {
        for (opening in listOf(false, true)) {
            assertChangedGeometryIsRemeasured(
                opening,
                before = openingFrameWithThumb(0, 0, intArrayOf(365), rowColumnCounts = intArrayOf(5)),
                after = openingFrameWithThumb(0, 0, intArrayOf(365), rowColumnCounts = intArrayOf(2)),
            )
        }
    }

    @Test
    fun `frame size changes invalidate cached coordinates in both editors`() {
        val before = openingFrameWithThumb(0, 0, intArrayOf(365), rowColumnCounts = intArrayOf(5))
        val after = PixelImage(960, 540, IntArray(960 * 540) { index ->
            before[(index % 960) * 2, (index / 960) * 2]
        })
        for (opening in listOf(false, true)) {
            assertChangedGeometryIsRemeasured(opening, before, after)
        }
    }

    @Test
    fun `mutating the caller frame cannot mutate cached geometry evidence`() {
        for (opening in listOf(false, true)) {
            val before = openingFrameWithThumb(0, 0, intArrayOf(365), rowColumnCounts = intArrayOf(5))
            val after = openingFrameWithThumb(0, 0, intArrayOf(425), rowColumnCounts = intArrayOf(5))
            val recognizer = LabyrinthBattleTeamRecognizer()
            observeEditor(recognizer, before, opening)
            after.pixels.copyInto(before.pixels)
            val waiting = observeEditor(recognizer, before, opening)
            assertEquals(LabyrinthBattleTeamRecognitionState.WAITING_FOR_STABILITY, waiting.recognitionState)
            assertTrue(waiting.visibleCharacters.isEmpty())
            val stable = observeEditor(recognizer, before, opening)
            assertEquals(425, stable.visibleCharacters.first().screenRect.top)
            assertEquals(LabyrinthBattleTeamRecognitionState.STABLE, stable.recognitionState)
        }
    }

    @Test
    fun `identical copied frames retain stable geometry across periodic remeasurement`() {
        for (opening in listOf(false, true)) {
            val frame = openingFrameWithThumb(0, 0, intArrayOf(365), rowColumnCounts = intArrayOf(5))
            val recognizer = LabyrinthBattleTeamRecognizer()
            val initial = observeEditor(recognizer, frame, opening)
            repeat(14) {
                val actual = observeEditor(recognizer, frame.copy(pixels = frame.pixels.copyOf()), opening)
                assertEquals(LabyrinthBattleTeamRecognitionState.STABLE, actual.recognitionState)
                assertEquals(initial.viewportRevision, actual.viewportRevision)
                assertEquals(initial.visibleCharacters.map { it.screenRect }, actual.visibleCharacters.map { it.screenRect })
            }
        }
    }

    private fun assertChangedGeometryIsRemeasured(opening: Boolean, before: PixelImage, after: PixelImage) {
        val recognizer = LabyrinthBattleTeamRecognizer()
        val initial = observeEditor(recognizer, before, opening)
        val expected = observeEditor(LabyrinthBattleTeamRecognizer(), after, opening)
        assertTrue(initial.visibleCharacters.isNotEmpty())
        assertTrue(expected.visibleCharacters.isNotEmpty())
        assertTrue(initial.visibleCharacters.map { it.screenRect } != expected.visibleCharacters.map { it.screenRect })
        val waiting = observeEditor(recognizer, after, opening)
        assertEquals(LabyrinthBattleTeamRecognitionState.WAITING_FOR_STABILITY, waiting.recognitionState)
        assertTrue("changed geometry must not expose old click coordinates", waiting.visibleCharacters.isEmpty())
        val stable = observeEditor(recognizer, after, opening)
        assertEquals(LabyrinthBattleTeamRecognitionState.STABLE, stable.recognitionState)
        assertTrue(stable.viewportRevision > initial.viewportRevision)
        assertEquals(expected.visibleCharacters.map { it.screenRect }, stable.visibleCharacters.map { it.screenRect })
    }

    private fun observeEditor(recognizer: LabyrinthBattleTeamRecognizer, frame: PixelImage, opening: Boolean) =
        if (opening) recognizer.recognizeOpening(frame) else recognizer.recognize(frame)

    @Test
    fun `opening ordinal marker distinguishes selected badge from favourite star and pale artwork`() {
        val recognizer = LabyrinthBattleTeamRecognizer(requiredStableFrames = 1)
        val card = EntryPixelRect(0, 0, CARD_SIZE, CARD_SIZE)
        val selected = markerFrame(background = 0xff303050.toInt()).also { frame ->
            fillCircle(frame, centerX = 162, centerY = 39, radius = 35, color = 0xfff2f2f2.toInt())
            fillRect(frame, left = 158, top = 24, width = 8, height = 31, color = 0xff668ac0.toInt())
        }
        val favourite = markerFrame(background = 0xff503040.toInt()).also { frame ->
            fillCircle(frame, centerX = 162, centerY = 39, radius = 18, color = 0xffffd24a.toInt())
        }
        val paleArtwork = markerFrame(background = 0xffeeeeee.toInt()).also { frame ->
            fillRect(frame, left = 154, top = 22, width = 12, height = 36, color = 0xff7b9dcc.toInt())
        }

        assertTrue(recognizer.isOpeningCardSelected(selected, card))
        assertTrue(!recognizer.isOpeningCardSelected(favourite, card))
        assertTrue(!recognizer.isOpeningCardSelected(paleArtwork, card))
    }

    @Test
    fun `opening scrollbar distinguishes search top initial stop and true bottom`() {
        val recognizer = LabyrinthBattleTeamRecognizer(requiredStableFrames = 1)

        val top = recognizer.recognizeOpening(openingFrameWithThumb(290, 749)).scrollbar
        recognizer.reset()
        val initialStop = recognizer.recognizeOpening(openingFrameWithThumb(367, 826)).scrollbar
        recognizer.reset()
        val trueBottom = recognizer.recognizeOpening(openingFrameWithThumb(393, 852)).scrollbar

        assertTrue("top=$top", top.canScroll)
        assertEquals(0.0, top.position, 0.01)
        assertTrue("initialStop=$initialStop", initialStop.canScroll)
        assertEquals(0.75, initialStop.position, 0.02)
        assertTrue("trueBottom=$trueBottom", trueBottom.canScroll)
        assertEquals(1.0, trueBottom.position, 0.01)
    }

    @Test
    fun `opening fixed layouts clip opposite edge at initial stop and true bottom`() {
        val recognizer = LabyrinthBattleTeamRecognizer(requiredStableFrames = 1)
        val initial = recognizer.recognizeOpening(
            openingFrameWithThumb(
                top = 367,
                bottomExclusive = 826,
                rowTops = intArrayOf(282, 494, 706),
            ),
        ).visibleCharacters
        recognizer.reset()
        val bottom = recognizer.recognizeOpening(
            openingFrameWithThumb(
                top = 393,
                bottomExclusive = 852,
                rowTops = intArrayOf(243, 454, 665),
            ),
        ).visibleCharacters

        assertRowGeometry(initial, row = 1, top = 282, height = 195)
        assertRowGeometry(initial, row = 2, top = 494, height = 195)
        assertRowGeometry(initial, row = 3, top = 706, height = 169)
        assertRowGeometry(bottom, row = 1, top = 269, height = 169)
        assertRowGeometry(bottom, row = 2, top = 454, height = 195)
        assertRowGeometry(bottom, row = 3, top = 665, height = 195)
    }

    @Test
    fun `shared card grid follows displaced borders in opening and battle editors`() {
        val shiftedColumns = AVAILABLE_SLOT_X.map { it + 9 }.toIntArray()
        val recognizer = LabyrinthBattleTeamRecognizer(requiredStableFrames = 1)
        val opening = recognizer.recognizeOpening(
            openingFrameWithThumb(
                top = 367,
                bottomExclusive = 826,
                rowTops = intArrayOf(291, 503, 715),
                columnLefts = shiftedColumns,
            ),
        ).visibleCharacters
        recognizer.reset()
        val battle = recognizer.recognize(
            openingFrameWithThumb(
                top = 0,
                bottomExclusive = 0,
                rowTops = intArrayOf(365),
                columnLefts = shiftedColumns,
            ),
        ).visibleCharacters

        assertEquals(131, opening.first().screenRect.left)
        assertEquals(291, opening.first().screenRect.top)
        assertEquals(131, battle.first().screenRect.left)
        assertEquals(365, battle.first().screenRect.top)
    }

    @Test
    fun `opening attribute filter keeps a single visible card row`() {
        val recognizer = LabyrinthBattleTeamRecognizer(requiredStableFrames = 1)

        val matches = recognizer.recognizeOpening(
            openingFrameWithThumb(
                top = 393,
                bottomExclusive = 852,
                rowTops = intArrayOf(283),
                rowColumnCounts = intArrayOf(5),
            ),
        ).visibleCharacters

        assertEquals(5, matches.size)
        assertTrue(matches.all { it.slotId.startsWith("available_row_1_") })
        assertTrue(matches.all { it.screenRect.top == 283 })
        assertTrue(matches.all { it.screenRect.height == CARD_SIZE })
    }

    @Test
    fun `battle attribute filter keeps a single visible card row`() {
        val recognizer = LabyrinthBattleTeamRecognizer(requiredStableFrames = 1)

        val matches = recognizer.recognize(
            openingFrameWithThumb(
                top = 600,
                bottomExclusive = 735,
                rowTops = intArrayOf(420),
                rowColumnCounts = intArrayOf(5),
            ),
        ).visibleCharacters

        assertEquals(5, matches.size)
        assertTrue(matches.all { it.slotId.startsWith("available_row_1_") })
        assertTrue(matches.all { it.screenRect.top == 420 })
        assertTrue(matches.all { it.screenRect.height == CARD_SIZE })
    }

    @Test
    fun `Boss second row excludes occupied and wrong element portraits even when clipped`() {
        val portrait = PixelImage(128, 128, IntArray(128 * 128) { index ->
            val x = index % 128 / 12
            val y = index / 128 / 10
            val red = 50 + (x * 37 + y * 19) % 150
            val green = 50 + (x * 13 + y * 47) % 150
            val blue = 50 + (x * 53 + y * 7) % 150
            (0xff shl 24) or (red shl 16) or (green shl 8) or blue
        })
        val frame = openingFrameWithThumb(377, 660, intArrayOf(370, 570), rowColumnCounts = intArrayOf(8, 1))
        fillRect(frame, 354, 158, 155, 42, 0xffffcf66.toInt())
        fillRect(frame, 70, 280, 150, 66, 0xff4f9fe8.toInt())
        val size = CARD_SIZE - 14
        repeat(size) { y -> repeat(size) { x ->
            frame.pixels[(576 + y) * frame.width + 128 + x] =
                portrait[(x * 127.0 / (size - 1)).roundToInt(), (y * 127.0 / (size - 1)).roundToInt()]
        } }
        val recognizer = LabyrinthBattleTeamRecognizer(
            listOf(LabyrinthBattleCharacterTemplate("fire", "火角色", "31", portrait, LabyrinthCharacterAttribute.FIRE)),
            requiredStableFrames = 1,
        )
        val all = recognizer.recognize(frame)
        assertEquals(2, all.bossTeamIndex)
        val clipped = all.visibleCharacters.single { it.slotId.startsWith("available_row_2_") }
        assertTrue("$clipped", clipped.screenRect.height < CARD_SIZE)
        assertEquals("fire", clipped.suspectedCharacterId)

        val occupied = recognizer.recognize(frame, committedBossCharacterIds = setOf("fire"))
        assertTrue(occupied.visibleCharacters.none { it.slotId == clipped.slotId })

        fillRect(frame, 70, 280, 150, 66, 0xfff4f4f4.toInt())
        fillRect(frame, 804, 280, 146, 66, 0xff4f9fe8.toInt())
        val dark = recognizer.recognize(frame)
        assertEquals(LabyrinthBattleElementFilter.DARK, dark.currentFilter)
        val filtered = dark.visibleCharacters.single { it.slotId == clipped.slotId }
        assertEquals(null, filtered.suspectedCharacterId)
    }

    @Test
    fun `battle checkmark refreshes selection without a viewport geometry change`() {
        val recognizer = LabyrinthBattleTeamRecognizer(requiredStableFrames = 1)
        val frame = openingFrameWithThumb(
            top = 0,
            bottomExclusive = 0,
            rowTops = intArrayOf(365),
            rowColumnCounts = intArrayOf(1),
        )
        val initial = recognizer.recognize(frame)
        val card = initial.visibleCharacters.single()
        assertTrue(!card.selected)

        fillRect(
            frame = frame,
            left = card.screenRect.left + 115,
            top = card.screenRect.top + 8,
            width = 52,
            height = 52,
            color = 0xffffc43d.toInt(),
        )
        fillRect(
            frame = frame,
            left = card.screenRect.left + 126,
            top = card.screenRect.top + 18,
            width = 30,
            height = 30,
            color = 0xfff7f7ee.toInt(),
        )
        val refreshed = recognizer.recognize(frame)

        assertEquals(initial.viewportRevision, refreshed.viewportRevision)
        assertTrue(refreshed.visibleCharacters.single().selected)
    }

    @Test
    fun `fallback portraits invalidate both editors and newly visible slots survive a cache hit`() {
        for (opening in listOf(false, true)) {
            val frame = openingFrameWithThumb(0, 0)
            val recognizer = LabyrinthBattleTeamRecognizer(requiredStableFrames = 1)
            // These narrow strips clear the presence threshold but cannot form a measured column.
            fillRect(frame, 122 + 35, 375, 36, 150, 0xffa05090.toInt())
            val first = observeEditor(recognizer, frame, opening)
            assertEquals("available_1", first.visibleCharacters.single().slotId)

            fillRect(frame, 122 + 35, 375, 36, 150, 0xff18c87a.toInt())
            val changed = observeEditor(recognizer, frame, opening)
            assertTrue(changed.viewportRevision > first.viewportRevision)

            // Slot 2 gains enough artwork to be visible, entirely left of the portrait samples.
            fillRect(frame, 334 + 8, 375, 32, 150, 0xffa05090.toInt())
            val added = observeEditor(recognizer, frame, opening)
            assertEquals(changed.viewportRevision, added.viewportRevision)
            assertEquals(listOf("available_1", "available_2"), added.visibleCharacters.map { it.slotId })
            fillRect(frame, 334 + 8, 375, 32, 150, 0xfff4f4f4.toInt())
            assertEquals(listOf("available_1"), observeEditor(recognizer, frame, opening).visibleCharacters.map { it.slotId })
        }
    }

    @Test
    fun `battle portrait content invalidates cached viewport even when geometry is unchanged`() {
        val recognizer = LabyrinthBattleTeamRecognizer(requiredStableFrames = 1)
        val frame = openingFrameWithThumb(
            top = 0,
            bottomExclusive = 0,
            rowTops = intArrayOf(365),
            rowColumnCounts = intArrayOf(1),
        )
        val initial = recognizer.recognize(frame)
        val rect = initial.visibleCharacters.single().screenRect

        // Simulate a scroll that settles another character into exactly the same card slot while
        // the scrollbar remains in the same coarse bucket.
        fillRect(
            frame = frame,
            left = rect.left + rect.width * 25 / 100,
            top = rect.top + rect.height * 20 / 100,
            width = rect.width * 50 / 100,
            height = rect.height * 50 / 100,
            color = 0xff18c87a.toInt(),
        )
        val changed = recognizer.recognize(frame)

        assertTrue("initial=${initial.viewportRevision} changed=${changed.viewportRevision}",
            changed.viewportRevision > initial.viewportRevision)
    }

    @Test
    fun `current member and roster use the same mask for level and right edge chrome`() {
        val portraits = (1..3).map { seed ->
            PixelImage(128, 128, IntArray(128 * 128) { index ->
                val x = index % 128 / 12
                val y = index / 128 / 10
                val red = 50 + (x * 37 + y * 19 + seed * 43) % 150
                val green = 50 + (x * 13 + y * 47 + seed * 61) % 150
                val blue = 50 + (x * 53 + y * 7 + seed * 29) % 150
                (0xff shl 24) or (red shl 16) or (green shl 8) or blue
            })
        }
        val frame = openingFrameWithThumb(0, 0, intArrayOf(365), rowColumnCounts = intArrayOf(1))
        val positions = listOf(122 to 365, 750 to 811)
        positions.forEach { (left, top) ->
            fillRect(frame, left, top, CARD_SIZE, CARD_SIZE, 0xffa05090.toInt())
            val size = CARD_SIZE - 14
            repeat(size) { y -> repeat(size) { x ->
                val color = if ((x < size * 0.42 && y < size * 0.36) || x > size * 0.85) {
                    // Deliberately unrelated label/right-edge artwork at both positions.
                    if ((x / 5 + y / 4) % 2 == 0) 0xff202020.toInt() else 0xfff5f5f5.toInt()
                } else portraits[0][(x * 127.0 / (size - 1)).roundToInt(), (y * 127.0 / (size - 1)).roundToInt()]
                frame.pixels[(top + 6 + y) * frame.width + left + 6 + x] = color
            } }
        }
        val recognizer = LabyrinthBattleTeamRecognizer(templates = portraits.mapIndexed { index, portrait ->
            LabyrinthBattleCharacterTemplate("role$index", "角色$index", "31", portrait)
        }, requiredStableFrames = 1)
        val observed = recognizer.recognize(frame)
        val upper = observed.visibleCharacters.single()
        val lower = observed.selectedCharacters.single()
        assertTrue("$upper", upper.trusted)
        assertTrue("$lower", lower.trusted)
        assertEquals("role0", upper.characterId)
        assertEquals(upper.characterId, lower.characterId)
        assertEquals(upper.confidence, lower.confidence, 0.001)
        val cached = recognizer.recognize(frame).selectedCharacters.single()
        assertEquals(lower.characterId, cached.characterId)
        assertEquals(lower.confidence, cached.confidence, 0.001)
    }

    @Test
    fun `battle single row follows detected cards while calibrated multi row remains compatible`() {
        val recognizer = LabyrinthBattleTeamRecognizer(requiredStableFrames = 1)
        val detected = EntryPixelRect(left = 122, top = 283, width = CARD_SIZE, height = CARD_SIZE)
        val calibrated = EntryPixelRect(left = 122, top = 243, width = CARD_SIZE, height = CARD_SIZE)

        assertEquals(
            detected,
            recognizer.rosterRecognitionRect(
                detectedRowCount = 1,
                detectedRect = detected,
                fallbackRect = calibrated,
            ),
        )
        assertEquals(
            calibrated,
            recognizer.rosterRecognitionRect(
                detectedRowCount = 3,
                detectedRect = detected,
                fallbackRect = calibrated,
            ),
        )
    }

    @Test
    fun `sparse effective roster cannot stretch a card crop into the empty area below`() {
        val recognizer = LabyrinthBattleTeamRecognizer(requiredStableFrames = 1)
        val detected = EntryPixelRect(
            left = 322,
            top = 224,
            width = CARD_SIZE,
            height = CARD_SIZE * 2 + 36,
        )
        val calibrated = EntryPixelRect(
            left = 320,
            top = 220,
            width = CARD_SIZE,
            height = CARD_SIZE,
        )

        val normalized = recognizer.normalizeRosterCardRect(detected, calibrated)

        assertEquals(detected.left, normalized.left)
        assertEquals(detected.top, normalized.top)
        assertEquals(CARD_SIZE, normalized.width)
        assertEquals(CARD_SIZE, normalized.height)
        assertEquals(
            normalized,
            recognizer.rosterRecognitionRect(
                detectedRowCount = 1,
                detectedRect = normalized,
                fallbackRect = calibrated,
            ),
        )
    }

    @Test
    fun `legitimately clipped roster card is not expanded by normalization`() {
        val recognizer = LabyrinthBattleTeamRecognizer(requiredStableFrames = 1)
        val detected = EntryPixelRect(
            left = 322,
            top = 224,
            width = CARD_SIZE,
            height = CARD_SIZE / 2,
        )
        val calibrated = EntryPixelRect(
            left = 320,
            top = 220,
            width = CARD_SIZE,
            height = CARD_SIZE,
        )

        assertEquals(detected, recognizer.normalizeRosterCardRect(detected, calibrated))
    }

    @Test
    fun `sparse effective roster is normalized even when no fallback slot exists`() {
        val recognizer = LabyrinthBattleTeamRecognizer(requiredStableFrames = 1)
        val detected = EntryPixelRect(
            left = 322,
            top = 224,
            width = CARD_SIZE,
            height = CARD_SIZE * 2 + 36,
        )

        val normalized = recognizer.normalizeRosterCardRect(
            detectedRect = detected,
            fallbackRect = null,
            expectedWidth = CARD_SIZE,
            expectedHeight = CARD_SIZE,
        )

        assertEquals(EntryPixelRect(322, 224, CARD_SIZE, CARD_SIZE), normalized)
    }

    @Test
    fun `sparse eight plus one grid ignores warm first-row tail when snapping second row`() {
        val frame = PixelImage(
            width = 1920,
            height = 1080,
            pixels = IntArray(1920 * 1080) { 0xfffafafa.toInt() },
        )
        AVAILABLE_SLOT_X.forEach { left ->
            fillRect(frame, left, 243, CARD_SIZE, CARD_SIZE, 0xff7a3f86.toInt())
            // Mimic warm rank/star chrome inside the lower part of the first-row card. The old
            // snap score could mistake this internal strip for an outer boundary of the next row.
            fillRect(frame, left, 410, CARD_SIZE, 5, 0xffc45b28.toInt())
        }
        fillRect(frame, AVAILABLE_SLOT_X.first(), 461, CARD_SIZE, CARD_SIZE, 0xff9a4c72.toInt())

        val slots = LabyrinthCharacterGridDetector().detect(
            frame = frame,
            viewportReference = EntryReferenceRect(60, 230, 1800, 516),
            referenceCardSize = CARD_SIZE,
            referenceColumnPitch = 212,
            referenceRowPitch = 218,
            maxColumns = 8,
        )
        val firstRow = slots.filter { it.fullRect.top in 240..246 }
        val secondRow = slots.filter { it.fullRect.top in 458..464 }

        assertEquals("slots=$slots", 9, slots.size)
        assertEquals("slots=$slots", 8, firstRow.size)
        assertEquals("slots=$slots", 1, secondRow.size)
        assertTrue("slots=$slots", slots.none { it.fullRect.top in 405..430 })
    }

    @Test
    fun `complete opening rows use measured crop even within old calibration tolerance`() {
        val recognizer = LabyrinthBattleTeamRecognizer(requiredStableFrames = 1)
        val detected = EntryPixelRect(131, 283, CARD_SIZE, CARD_SIZE)
        val calibrated = EntryPixelRect(122, 243, CARD_SIZE, CARD_SIZE)
        for (rows in 1..3) {
            assertEquals(detected, recognizer.rosterRecognitionRect(rows, detected, calibrated, preferDetected = true))
        }
    }

    @Test
    fun `shifted multi row opening identifies artwork using measured card bounds`() {
        fun artwork(seed: Int) = PixelImage(128, 128, IntArray(128 * 128) { index ->
            val x = index % 128 / 12
            val y = index / 128 / 10
            val red = 50 + (x * 37 + y * 19 + seed * 43) % 150
            val green = 50 + (x * 13 + y * 47 + seed * 61) % 150
            val blue = 50 + (x * 53 + y * 7 + seed * 29) % 150
            (0xff shl 24) or (red shl 16) or (green shl 8) or blue
        })
        val portraits = listOf(artwork(1), artwork(2))
        val rowTops = intArrayOf(322, 534)
        val columns = AVAILABLE_SLOT_X.map { it + 30 }.toIntArray()
        val frame = openingFrameWithThumb(367, 826, rowTops, columns, intArrayOf(8, 2))
        rowTops.forEachIndexed { row, top ->
            columns.take(if (row == 0) 8 else 2).forEach { left ->
                val size = CARD_SIZE - 14
                repeat(size) { y -> repeat(size) { x ->
                    frame.pixels[(top + 6 + y) * frame.width + left + 6 + x] = portraits[row][
                        (x * 127.0 / (size - 1)).roundToInt(), (y * 127.0 / (size - 1)).roundToInt()]
                } }
            }
        }
        val recognizer = LabyrinthBattleTeamRecognizer(templates = portraits.mapIndexed { index, portrait ->
            LabyrinthBattleCharacterTemplate("role$index", "角色$index", "31", portrait)
        }, requiredStableFrames = 1)
        val observed = recognizer.recognizeOpening(frame).visibleCharacters
        assertEquals(10, observed.size)
        observed.forEach { match ->
            val expected = if (match.slotId.startsWith("available_row_1_")) "role0" else "role1"
            assertTrue("$match", match.trusted)
            assertEquals(expected, match.characterId)
        }

        // A different, already-selected character now occupies the same coordinates.
        val left = columns.first()
        val top = rowTops.first()
        repeat(CARD_SIZE) { y ->
            val source = (rowTops[1] + y) * frame.width + left
            frame.pixels.copyInto(frame.pixels, (top + y) * frame.width + left, source, source + CARD_SIZE)
        }
        fillCircle(frame, left + 162, top + 39, 35, 0xfff2f2f2.toInt())
        fillRect(frame, left + 158, top + 24, 8, 31, 0xff668ac0.toInt())
        val selected = recognizer.recognizeOpening(frame).visibleCharacters.single { it.slotId == observed.first().slotId }
        assertTrue("$selected", selected.selected && selected.trusted)
        assertEquals("role1", selected.characterId)
    }

    @Test
    fun `clipped opening row can retain nearby full card calibration`() {
        val recognizer = LabyrinthBattleTeamRecognizer(requiredStableFrames = 1)
        val detected = EntryPixelRect(131, 250, CARD_SIZE, CARD_SIZE)
        val calibrated = EntryPixelRect(122, 243, CARD_SIZE, CARD_SIZE)
        assertEquals(calibrated, recognizer.rosterRecognitionRect(3, detected, calibrated, preferDetected = false))
    }

    @Test
    fun `multi row identity cannot be borrowed from a different card`() {
        val recognizer = LabyrinthBattleTeamRecognizer(requiredStableFrames = 1)
        val detected = EntryPixelRect(758, 665, CARD_SIZE, CARD_SIZE)
        for (calibrated in listOf(
            EntryPixelRect(334, 665, CARD_SIZE, CARD_SIZE),
            EntryPixelRect(758, 454, CARD_SIZE, CARD_SIZE),
        )) {
            assertEquals(detected, recognizer.rosterRecognitionRect(3, detected, calibrated))
        }
    }

    @Test
    fun `a free picker never inherits the joined roster from the previous battle`() {
        val truth = PixelImage(128, 128, IntArray(128 * 128) { index ->
            val x = index % 128 / 12
            val y = index / 128 / 10
            val red = 50 + (x * 37 + y * 19) % 150
            val green = 50 + (x * 13 + y * 47) % 150
            val blue = 50 + (x * 53 + y * 7) % 150
            (0xff shl 24) or (red shl 16) or (green shl 8) or blue
        })
        val twin = truth.copy(pixels = truth.pixels.map { it xor 0x00010101 }.toIntArray())
        val templates = listOf(
            LabyrinthBattleCharacterTemplate("new", "未获得的角色", "31", truth),
            LabyrinthBattleCharacterTemplate("owned", "已获得的相似角色", "31", twin),
        )
        val frame = openingFrameWithThumb(367, 826, intArrayOf(365), rowColumnCounts = intArrayOf(1))
        val size = CARD_SIZE - 14
        repeat(size) { y -> repeat(size) { x ->
            frame.pixels[(365 + 6 + y) * frame.width + 122 + 6 + x] = truth[
                (x * 127.0 / (size - 1)).roundToInt(), (y * 127.0 / (size - 1)).roundToInt()]
        } }
        val expected = LabyrinthBattleTeamRecognizer(templates, requiredStableFrames = 1)
            .recognizeOpening(frame).visibleCharacters.single()
        val reused = LabyrinthBattleTeamRecognizer(templates, requiredStableFrames = 1)
        reused.recognize(frame, rosterCharacterIds = setOf("owned"))
        assertEquals("a direct battle-to-picker transition must use the full icon pack", expected,
            reused.recognizeOpening(frame).visibleCharacters.single())
        reused.reset()
        val actual = reused.recognizeOpening(frame).visibleCharacters.single()
        assertEquals("the unknown role must not become a trusted already-owned look-alike", expected, actual)
    }

    @Test
    fun `dense three row opening keeps clipped selected bottom row instead of losing it to baseline drift`() {
        val frame = openingFrameWithThumb(
            top = 367,
            bottomExclusive = 826,
            rowTops = intArrayOf(282, 494, 706),
            rowColumnCounts = intArrayOf(8, 8, 2),
        )
        // Dim Row 2 Col 4 and Row 3 Col 2 with white ordinal badges, leaving <10% white gap across
        // the 606px opening viewport (Issue #21: 1080p clipped row 3 雪菲(夏日) vanished).
        fun selectOpeningCard(left: Int, top: Int, height: Int) {
            fillRect(frame, left, top, CARD_SIZE, height, 0xff5a3254.toInt())
            fillCircle(frame, left + 162, top + 39, 35, 0xfff2f2f2.toInt())
            fillRect(frame, left + 158, top + 24, 8, 31, 0xff668ac0.toInt())
        }
        selectOpeningCard(AVAILABLE_SLOT_X[3], 494, CARD_SIZE)
        selectOpeningCard(AVAILABLE_SLOT_X[1], 706, 169)

        val observed = LabyrinthBattleTeamRecognizer(requiredStableFrames = 1)
            .recognizeOpening(frame).visibleCharacters

        assertEquals("all 18 opening cards must stay visible: ${observed.map { it.slotId }}", 18, observed.size)
        val row3Col2 = observed.single { it.slotId == "available_row_3_2" }
        assertTrue("row3Col2=$row3Col2", row3Col2.selected)
        assertTrue("row3Col2 rect=${row3Col2.screenRect}", row3Col2.screenRect.top in 704..708)
        assertTrue("row3Col2 height=${row3Col2.screenRect.height}", row3Col2.screenRect.height in 167..171)
    }

    @Test
    fun `selected opening card retains lower portrait band to distinguish similar characters`() {
        // Two templates identical in the upper 74% and distinct only in the lower band (y >= 0.74,
        // middle X away from bottom-left star and right-edge masks). Selecting an opening card only
        // dims and adds the top-right ordinal badge; masking the whole bottom band broke 720p 1075.
        fun makePortrait(lowerVariant: Boolean) = PixelImage(128, 128, IntArray(128 * 128) { index ->
            val x = index % 128
            val y = index / 128
            val inLowerDistinguishingBand = y in 86..108 && x in 46..98
            val red = if (inLowerDistinguishingBand && lowerVariant) 40 + ((x * 5 + y * 13) % 80)
                else 80 + (((x / 10) * 37 + (y / 10) * 19) % 140)
            val green = if (inLowerDistinguishingBand && lowerVariant) 180 + ((x * 7 + y * 3) % 60)
                else 60 + (((x / 10) * 13 + (y / 10) * 47) % 140)
            val blue = if (inLowerDistinguishingBand && lowerVariant) 190 + ((x * 11 + y * 5) % 55)
                else 70 + (((x / 10) * 53 + (y / 10) * 7) % 140)
            (0xff shl 24) or (red shl 16) or (green shl 8) or blue
        })
        val target = makePortrait(lowerVariant = true)
        val rival = makePortrait(lowerVariant = false)
        val frame = openingFrameWithThumb(367, 826, intArrayOf(282), rowColumnCounts = intArrayOf(2))
        val left = AVAILABLE_SLOT_X[0]
        val top = 282
        val size = CARD_SIZE - 2
        repeat(size) { y ->
            repeat(size) { x ->
                val c = target[(x * 127.0 / (size - 1)).roundToInt(), (y * 127.0 / (size - 1)).roundToInt()]
                val r = ((c ushr 16 and 0xff) * 0.58).roundToInt()
                val g = ((c ushr 8 and 0xff) * 0.61).roundToInt()
                val b = ((c and 0xff) * 0.67).roundToInt()
                frame.pixels[(top + y) * frame.width + left + 2 + x] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        fillCircle(frame, left + 162, top + 39, 35, 0xfff2f2f2.toInt())
        fillRect(frame, left + 158, top + 24, 8, 31, 0xff668ac0.toInt())

        val recognizer = LabyrinthBattleTeamRecognizer(
            templates = listOf(
                LabyrinthBattleCharacterTemplate("1075", "贪吃佩可(夏日)", "61", target),
                LabyrinthBattleCharacterTemplate("1226", "优衣(夏日)", "11", rival),
            ),
            requiredStableFrames = 1,
        )
        val card = recognizer.recognizeOpening(frame).visibleCharacters.single { it.slotId == "available_row_1_1" }
        assertTrue("card=$card", card.selected && card.trusted)
        assertEquals("1075", card.characterId)
    }

    @Test
    fun `unmoved opening viewport preserves prior identity when selected badge ties rival margin`() {
        // Templates differ only in the top-right badge area: clearly distinguishable before
        // selection, tied once the white ordinal badge masks that corner.
        fun makePortrait(topRightVariant: Boolean) = PixelImage(128, 128, IntArray(128 * 128) { index ->
            val x = index % 128
            val y = index / 128
            val inTopRight = x >= 76 && y in 20..52
            val red = if (inTopRight && topRightVariant) 235 else 60 + (((x / 10) * 37 + (y / 10) * 19) % 150)
            val green = if (inTopRight && topRightVariant) 55 else 60 + (((x / 10) * 13 + (y / 10) * 47) % 150)
            val blue = if (inTopRight && topRightVariant) 60 else 60 + (((x / 10) * 53 + (y / 10) * 7) % 150)
            (0xff shl 24) or (red shl 16) or (green shl 8) or blue
        })
        val picked = makePortrait(topRightVariant = true)
        val lookalike = makePortrait(topRightVariant = false)
        // Make lookalike slightly closer once the top-right is masked so it ranks #1 by a tiny margin.
        val rivalImage = lookalike.copy(pixels = lookalike.pixels.copyOf())
        val frame = openingFrameWithThumb(367, 826, intArrayOf(282), rowColumnCounts = intArrayOf(2))
        val left = AVAILABLE_SLOT_X[0]
        val top = 282
        val size = CARD_SIZE - 2
        repeat(size) { y ->
            repeat(size) { x ->
                frame.pixels[(top + y) * frame.width + left + 2 + x] =
                    picked[(x * 127.0 / (size - 1)).roundToInt(), (y * 127.0 / (size - 1)).roundToInt()]
            }
        }
        val recognizer = LabyrinthBattleTeamRecognizer(
            templates = listOf(
                LabyrinthBattleCharacterTemplate("1226", "优衣(夏日)", "11", rivalImage),
                LabyrinthBattleCharacterTemplate("1075", "贪吃佩可(夏日)", "61", picked),
            ),
            requiredStableFrames = 1,
        )
        val before = recognizer.recognizeOpening(frame).visibleCharacters.single { it.slotId == "available_row_1_1" }
        assertTrue("before=$before", before.trusted && !before.selected && before.characterId == "1075")

        // Dim and add the ordinal badge on the exact same unmoved viewport; now rivalImage ranks #1
        // in the template list tie with 1075 right behind it inside minCharacterMargin.
        repeat(size) { y ->
            repeat(size) { x ->
                val c = frame[left + 2 + x, top + y]
                val r = ((c ushr 16 and 0xff) * 0.58).roundToInt()
                val g = ((c ushr 8 and 0xff) * 0.61).roundToInt()
                val b = ((c and 0xff) * 0.67).roundToInt()
                frame.pixels[(top + y) * frame.width + left + 2 + x] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        fillCircle(frame, left + 162, top + 39, 35, 0xfff2f2f2.toInt())
        fillRect(frame, left + 158, top + 24, 8, 31, 0xff668ac0.toInt())

        val after = recognizer.recognizeOpening(frame).visibleCharacters.single { it.slotId == "available_row_1_1" }
        assertTrue("after=$after", after.selected && after.trusted)
        assertEquals("1075", after.characterId)
    }

    @Test
    fun `real opening refines shifted non-1088 candidates while free picker stays unrefined`() {
        // High-frequency portrait whose correlation drops when shifted by 2px so unrefined matching
        // fails the rival margin against a blurred rival, while bounded real-opening refinement
        // recovers the exact identity (Issue #20: non-1088 opening targets like 1011).
        fun crispPortrait(seed: Int) = PixelImage(128, 128, IntArray(128 * 128) { index ->
            val x = index % 128
            val y = index / 128
            val stripe = ((x / 4 + seed) % 2) * 140
            val band = ((y / 4 + seed * 3) % 2) * 120
            val red = (40 + stripe + (x * 3 + y * 5 + seed * 37) % 70).coerceAtMost(255)
            val green = (40 + band + (x * 7 + y * 2 + seed * 53) % 70).coerceAtMost(255)
            val blue = (40 + (stripe xor band) % 140 + (x + y + seed * 19) % 70).coerceAtMost(255)
            (0xff shl 24) or (red shl 16) or (green shl 8) or blue
        })
        val rino = crispPortrait(1)
        // Build a rival that matches a 2px-shifted view closely enough to steal the margin on the
        // initial crop, but loses cleanly once refinement aligns the 2px shift.
        val shiftedRival = PixelImage(128, 128, IntArray(128 * 128) { index ->
            val x = (index % 128 + 2).coerceAtMost(127)
            val y = (index / 128 + 2).coerceAtMost(127)
            val c = rino[x, y]
            val r = (((c ushr 16 and 0xff) * 3 + 128) / 4)
            val g = (((c ushr 8 and 0xff) * 3 + 128) / 4)
            val b = (((c and 0xff) * 3 + 128) / 4)
            (0xff shl 24) or (r shl 16) or (g shl 8) or b
        })
        val frame = openingFrameWithThumb(367, 826, intArrayOf(282), rowColumnCounts = intArrayOf(2))
        val left = AVAILABLE_SLOT_X[0]
        val top = 282
        val size = CARD_SIZE - 2
        // Place the portrait shifted +2px right and +2px down inside the card border.
        repeat(size) { y ->
            repeat(size) { x ->
                val sx = ((x - 2).coerceIn(0, size - 1) * 127.0 / (size - 1)).roundToInt()
                val sy = ((y - 2).coerceIn(0, size - 1) * 127.0 / (size - 1)).roundToInt()
                frame.pixels[(top + y) * frame.width + left + 2 + x] = rino[sx, sy]
            }
        }
        val recognizer = LabyrinthBattleTeamRecognizer(
            templates = listOf(
                LabyrinthBattleCharacterTemplate("1011", "璃乃", "61", rino),
                LabyrinthBattleCharacterTemplate("1392", "美穗", "11", shiftedRival),
            ),
            requiredStableFrames = 1,
        )
        val freePicker = recognizer.recognizeOpening(frame, allowInitial1088GeometryRefinement = false)
            .visibleCharacters.single { it.slotId == "available_row_1_1" }
        assertTrue("freePicker should not run opening geometry refinement: $freePicker", !freePicker.trusted)

        val realOpening = recognizer.recognizeOpening(frame, allowInitial1088GeometryRefinement = true)
            .visibleCharacters.single { it.slotId == "available_row_1_1" }
        assertTrue("realOpening should recover 1011 via bounded refinement: $realOpening", realOpening.trusted)
        assertEquals("1011", realOpening.characterId)
    }

    @Test
    fun `stationary opening viewport preserves sub-floor dimmed card unless attribute contradicts`() {
        fun portrait(seed: Int) = PixelImage(128, 128, IntArray(128 * 128) { index ->
            val x = index % 128 / 10
            val y = index / 128 / 10
            val r = 45 + (x * 37 + y * 19 + seed * 53) % 160
            val g = 45 + (x * 13 + y * 47 + seed * 29) % 160
            val b = 45 + (x * 53 + y * 7 + seed * 41) % 160
            (0xff shl 24) or (r shl 16) or (g shl 8) or b
        })
        val anchorPortrait = portrait(1)
        val pickedPortrait = portrait(2)
        val frame = openingFrameWithThumb(367, 826, intArrayOf(282), rowColumnCounts = intArrayOf(2))
        val size = CARD_SIZE - 2
        fun paintSlot(columnIndex: Int, image: PixelImage, badgeColor: Int) {
            val left = AVAILABLE_SLOT_X[columnIndex]
            val top = 282
            repeat(size) { y ->
                repeat(size) { x ->
                    val sx = (x * 127.0 / (size - 1)).roundToInt()
                    val sy = (y * 127.0 / (size - 1)).roundToInt()
                    frame.pixels[(top + y) * frame.width + left + 2 + x] = image[sx, sy]
                }
            }
            fillRect(frame, left + 152, top + 148, 36, 40, badgeColor)
        }
        // Slot 1 is a stationary anchor (WATER); Slot 2 is picked (LIGHT, e.g., 1088 6★).
        paintSlot(0, anchorPortrait, 0xff2080f0.toInt())
        paintSlot(1, pickedPortrait, 0xfff0c820.toInt())
        val recognizer = LabyrinthBattleTeamRecognizer(
            templates = listOf(
                LabyrinthBattleCharacterTemplate("1089", "怜(新年)", "31", anchorPortrait, LabyrinthCharacterAttribute.WATER),
                LabyrinthBattleCharacterTemplate("1088", "优衣(新年)", "61", pickedPortrait, LabyrinthCharacterAttribute.LIGHT),
            ),
            requiredStableFrames = 1,
        )
        val initial = recognizer.recognizeOpening(frame).visibleCharacters
        assertEquals(listOf("1089", "1088"), initial.map { it.characterId })

        // Flatten Slot 2's portrait contrast below 0.35 (while keeping enough card chroma so grid
        // detection still sees a card) and overlay the white ordinal badge while keeping its LIGHT
        // badge and Slot 1 untouched.
        val slot2Left = AVAILABLE_SLOT_X[1]
        val slot2Top = 282
        fillRect(frame, slot2Left + 2, slot2Top, size, size, 0xff6e3866.toInt())
        fillRect(frame, slot2Left + 152, slot2Top + 148, 36, 40, 0xfff0c820.toInt())
        fillCircle(frame, slot2Left + 162, slot2Top + 39, 35, 0xfff2f2f2.toInt())
        fillRect(frame, slot2Left + 158, slot2Top + 24, 8, 31, 0xff668ac0.toInt())

        val preserved = recognizer.recognizeOpening(frame).visibleCharacters.single { it.slotId == "available_row_1_2" }
        assertTrue("sub-floor dimmed card on stationary viewport should preserve identity: $preserved", preserved.selected && preserved.trusted)
        assertEquals("1088", preserved.characterId)

        // Reset and repeat with a contradicting DARK attribute badge on Slot 2: must NOT reuse.
        recognizer.reset()
        paintSlot(0, anchorPortrait, 0xff2080f0.toInt())
        paintSlot(1, pickedPortrait, 0xfff0c820.toInt())
        assertEquals(listOf("1089", "1088"), recognizer.recognizeOpening(frame).visibleCharacters.map { it.characterId })
        fillRect(frame, slot2Left + 2, slot2Top, size, size, 0xff6e3866.toInt())
        fillRect(frame, slot2Left + 152, slot2Top + 148, 36, 40, 0xff8020d8.toInt())
        fillCircle(frame, slot2Left + 162, slot2Top + 39, 35, 0xfff2f2f2.toInt())
        fillRect(frame, slot2Left + 158, slot2Top + 24, 8, 31, 0xff668ac0.toInt())

        val rejected = recognizer.recognizeOpening(frame).visibleCharacters.single { it.slotId == "available_row_1_2" }
        assertTrue("contradicting attribute badge must block identity reuse: $rejected", rejected.selected && !rejected.trusted)
        assertEquals(null, rejected.characterId)
    }

    private fun assertRowGeometry(
        matches: List<LabyrinthBattleCharacterMatch>,
        row: Int,
        top: Int,
        height: Int,
    ) {
        val rowMatches = matches.filter { it.slotId.startsWith("available_row_${row}_") }
        assertEquals(if (row == 3) 2 else 8, rowMatches.size)
        assertTrue("row=$row expectedTop=$top matches=$rowMatches", rowMatches.all { it.screenRect.top == top })
        assertTrue(
            "row=$row expectedHeight=$height matches=$rowMatches",
            rowMatches.all { it.screenRect.height == height },
        )
    }

    private fun openingFrameWithThumb(
        top: Int,
        bottomExclusive: Int,
        rowTops: IntArray = intArrayOf(),
        columnLefts: IntArray = AVAILABLE_SLOT_X,
        rowColumnCounts: IntArray? = null,
    ): PixelImage {
        val width = 1920
        val pixels = IntArray(width * 1080) { 0xfff4f4f4.toInt() }
        for (y in top until bottomExclusive) {
            for (x in 1825 until 1853) {
                pixels[y * width + x] = 0xff4f9fe8.toInt()
            }
        }
        rowTops.forEachIndexed { rowIndex, rowTop ->
            val columns = rowColumnCounts?.getOrNull(rowIndex)
                ?: if (rowIndex == rowTops.lastIndex) 2 else 8
            columnLefts.take(columns).forEach { cardLeft ->
                for (y in rowTop until rowTop + CARD_SIZE) {
                    for (x in cardLeft until cardLeft + CARD_SIZE) {
                        pixels[y * width + x] = 0xffa05090.toInt()
                    }
                }
            }
        }
        return PixelImage(width, 1080, pixels)
    }

    private fun markerFrame(background: Int): PixelImage =
        PixelImage(CARD_SIZE, CARD_SIZE, IntArray(CARD_SIZE * CARD_SIZE) { background })

    private fun fillCircle(
        frame: PixelImage,
        centerX: Int,
        centerY: Int,
        radius: Int,
        color: Int,
    ) {
        for (y in (centerY - radius).coerceAtLeast(0)..(centerY + radius).coerceAtMost(frame.height - 1)) {
            for (x in (centerX - radius).coerceAtLeast(0)..(centerX + radius).coerceAtMost(frame.width - 1)) {
                if ((x - centerX) * (x - centerX) + (y - centerY) * (y - centerY) <= radius * radius) {
                    frame.pixels[y * frame.width + x] = color
                }
            }
        }
    }

    private fun fillRect(
        frame: PixelImage,
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        color: Int,
    ) {
        for (y in top until top + height) {
            for (x in left until left + width) {
                frame.pixels[y * frame.width + x] = color
            }
        }
    }

    private companion object {
        val AVAILABLE_SLOT_X = intArrayOf(122, 334, 545, 757, 969, 1181, 1393, 1605)
        const val CARD_SIZE = 195
    }
}

package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.vision.NativeBitmap
import com.landosol.toolbox.vision.PixelImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LabyrinthExChallengeDetectorTest {
    @Test
    fun `challenge difficulty requires a strong suffix winner`() {
        assertTrue(
            LabyrinthChallengeDifficultyResolver.resolve(0.63, 0.96) ==
                LabyrinthChallengeDifficulty.EXTREME,
        )
        assertTrue(
            LabyrinthChallengeDifficultyResolver.resolve(0.95, 0.61) ==
                LabyrinthChallengeDifficulty.NORMAL,
        )
        assertTrue(
            LabyrinthChallengeDifficultyResolver.resolve(0.74, 0.71) ==
                LabyrinthChallengeDifficulty.UNKNOWN,
        )
        assertTrue(
            LabyrinthChallengeDifficultyResolver.resolve(0.86, 0.82) ==
                LabyrinthChallengeDifficulty.UNKNOWN,
        )
    }

    @Test
    fun `alternative extreme template resolves the green banner without lowering the floor`() {
        // Reproduces the 2026-11-19 report: original extreme template only reaches 0.702.
        assertTrue(
            LabyrinthChallengeDifficultyResolver.resolve(0.332, 0.702) ==
                LabyrinthChallengeDifficulty.UNKNOWN,
        )
        assertTrue(
            LabyrinthChallengeDifficultyResolver.resolve(0.332, 0.702, 0.95) ==
                LabyrinthChallengeDifficulty.EXTREME,
        )
        assertTrue(
            LabyrinthChallengeDifficultyResolver.resolve(0.33, 0.10, 0.90) ==
                LabyrinthChallengeDifficulty.EXTREME,
        )
        // A strong normal title still wins when both extreme templates are weak.
        assertTrue(
            LabyrinthChallengeDifficultyResolver.resolve(0.92, 0.30, 0.60) ==
                LabyrinthChallengeDifficulty.NORMAL,
        )
    }

    @Test
    fun `challenge title must be positively recognized before difficulty is considered resolved`() {
        assertTrue(LabyrinthExEncounterText.isChallengeTitle("战斗格子（极难）"))
        assertTrue(LabyrinthExEncounterText.isChallengeTitle("戰鬥格子（極難）"))
        assertTrue(LabyrinthExEncounterText.isExtremeChallenge("战斗格子（极难）"))
        assertFalse(LabyrinthExEncounterText.isChallengeTitle("极难"))
        assertFalse(LabyrinthExEncounterText.isChallengeTitle(null))
    }

    @Test
    fun `difficulty text requires an unambiguous challenge title and supported suffix`() {
        val parse = LabyrinthExEncounterText::resolveDifficulty
        assertTrue(LabyrinthExEncounterText.isNormalChallenge("普\t通"))
        assertEquals(LabyrinthChallengeDifficulty.NORMAL, parse("战斗格子（普通）"))
        assertEquals(LabyrinthChallengeDifficulty.NORMAL, parse("戰 鬥\n格子 (普\u3000通)"))
        assertEquals(LabyrinthChallengeDifficulty.EXTREME, parse("战斗格子（极难）"))
        assertEquals(LabyrinthChallengeDifficulty.EXTREME, parse("戰鬥格子\t(極\n難)"))
        for (text in listOf(null, "普通", "极难", "战斗格子", "战斗格子（普通极难）", "战斗格子（困难）")) {
            assertEquals(text, LabyrinthChallengeDifficulty.UNKNOWN, parse(text))
        }
    }

    @Test
    fun `weak suffix waits for two title reads and never submits boss OCR for normal`() =
        TitleReads(listOf("战斗格子（普通）", "战斗格子(普 通)")).use { reads ->
            assertFalse(reads.next().challengeDifficultyResolved)
            assertFalse(reads.next().challengeDifficultyResolved)
            assertEquals(0, reads.bossReads)
            val normal = reads.next()
            assertTrue(normal.challengeDifficultyResolved)
            assertFalse(normal.extremeChallenge)
            assertEquals(0, reads.bossReads)
            reads.leavePage()
            assertTrue(reads.next().challengeDifficultyResolved)
            assertEquals(0, reads.remainingTitles)
        }

    @Test
    fun `ambiguous suffix resolves extreme from independent title reads before attempting the boss name`() =
        TitleReads(listOf("战斗格子（极难）", "战斗格子(极难)")).use { reads ->
            assertFalse(reads.next().challengeDifficultyResolved)
            assertFalse(reads.next().challengeDifficultyResolved)
            assertEquals(0, reads.bossReads)
            val extreme = reads.next()
            assertTrue(extreme.challengeDifficultyResolved)
            assertTrue(extreme.extremeChallenge)
            assertEquals(1, reads.bossReads)
        }

    @Test
    fun `unrecognized titles and contradictory reads cannot confirm a challenge difficulty`() {
        for (invalid in listOf(null, "普通", "极难", "战斗格子（困难）", "战斗格子（普通极难）")) {
            TitleReads(listOf(invalid, invalid)).use { reads ->
                repeat(3) { assertFalse(reads.next().challengeDifficultyResolved) }
                assertEquals(1, reads.bossReads)
            }
        }
        TitleReads(listOf("战斗格子（普通）", "战斗格子（极难）", "战斗格子(极难)")).use { reads ->
            repeat(5) { assertFalse(reads.next().challengeDifficultyResolved) }
        }
        TitleReads(listOf("战斗格子（普通）", "困难", "战斗格子(普通)", "战斗格子（普通）")).use { reads ->
            repeat(4) { assertFalse(reads.next().challengeDifficultyResolved) }
            assertTrue(reads.next().challengeDifficultyResolved)
        }
    }

    private class TitleReads(titles: List<String?>) : AutoCloseable {
        private val bitmap = NativeBitmap.create(IntArray(1280 * 720) { 0xff202020.toInt() }, 1280, 720)
        private val replies = ArrayDeque(titles)
        val remainingTitles: Int get() = replies.size
        var bossReads = 0
            private set
        private var now = 0L
        private val resolver = LabyrinthExEncounterResolver(
            submitTextRead = { _, complete -> bossReads++; complete("反物质兽") },
            submitTitleRead = { _, complete -> complete(replies.removeFirst()) },
            clock = { now },
        )
        private val frame = LabyrinthEntryFrameResult(LabyrinthEntryPageObservation(
            LabyrinthEntryPageState.BATTLE_CHALLENGE, 0.9, emptyMap(), LabyrinthAnchorScores(mapOf(
                EntryAnchorId.BATTLE_CHALLENGE_SUFFIX_NORMAL to 0.81, EntryAnchorId.BATTLE_CHALLENGE_SUFFIX_EXTREME to 0.75,
            ))), emptyList(), 0)

        fun next(): LabyrinthExEncounterObservation {
            now += 2_000
            return requireNotNull(resolver.resolve(bitmap, frame).exEncounter)
        }

        fun leavePage() {
            resolver.resolve(bitmap, frame.copy(observation = frame.observation.copy(state = LabyrinthEntryPageState.UNKNOWN)))
        }

        override fun close() = bitmap.recycle()
    }

    @Test
    fun `two central info buttons identify special dual target EX but not five monster EX`() {
        val pixels = IntArray(1920 * 1080) { rgb(35, 40, 60) }
        // Screenshot-calibrated special pair: centres approximately (884,599) and (1166,599).
        fill(pixels, EntryPixelRect(856, 570, 56, 56), rgb(190, 205, 235))
        fill(pixels, EntryPixelRect(1138, 570, 56, 56), rgb(190, 205, 235))

        val result = requireNotNull(
            LabyrinthExChallengeDetector().detect(
                PixelImage(1920, 1080, pixels),
                LabyrinthEntryPageState.BATTLE_CHALLENGE,
            ),
        )

        assertTrue(result.specialDualLikely)
        assertFalse(result.multiMonsterLikely)
        assertNotNull(result.specialDualIdentityInfoButtonRect)
    }

    @Test
    fun `lower live dual layout for misora and queen bee is recognized before single target fallback`() {
        val pixels = IntArray(1920 * 1080) { rgb(35, 40, 60) }
        // Live 2026-09 layout from the 美空/黄蜂女王 EX page.
        fill(pixels, EntryPixelRect(852, 604, 56, 56), rgb(190, 205, 235))
        fill(pixels, EntryPixelRect(1152, 604, 56, 56), rgb(190, 205, 235))

        val result = requireNotNull(
            LabyrinthExChallengeDetector().detect(
                PixelImage(1920, 1080, pixels),
                LabyrinthEntryPageState.BATTLE_CHALLENGE,
            ),
        )

        assertTrue(result.specialDualLikely)
        assertFalse(result.multiMonsterLikely)
        val identity = requireNotNull(result.specialDualIdentityInfoButtonRect)
        assertTrue(identity.left >= 1140)
        assertTrue(identity.top >= 595)
    }

    @Test
    fun `five monster layout wins over accidental special evidence`() {
        val pixels = IntArray(1920 * 1080) { rgb(35, 40, 60) }
        listOf(395, 697, 995, 1295).forEach { x ->
            fill(pixels, EntryPixelRect(x, 599, 70, 70), rgb(190, 205, 235))
        }
        // Even if animated artwork happens to make the two special ROIs look bright/blue,
        // a confirmed five-slot structure must never be downgraded to the special layout.
        fill(pixels, EntryPixelRect(856, 570, 56, 56), rgb(190, 205, 235))
        fill(pixels, EntryPixelRect(1138, 570, 56, 56), rgb(190, 205, 235))

        val result = requireNotNull(
            LabyrinthExChallengeDetector().detect(
                PixelImage(1920, 1080, pixels),
                LabyrinthEntryPageState.BATTLE_CHALLENGE,
            ),
        )

        assertTrue(result.multiMonsterLikely)
        assertFalse(result.specialDualLikely)
    }

    private fun fill(pixels: IntArray, rect: EntryPixelRect, color: Int) {
        for (y in rect.top until rect.top + rect.height) {
            for (x in rect.left until rect.left + rect.width) {
                pixels[y * 1920 + x] = color
            }
        }
    }

    private fun rgb(red: Int, green: Int, blue: Int): Int =
        0xff000000.toInt() or (red shl 16) or (green shl 8) or blue
}

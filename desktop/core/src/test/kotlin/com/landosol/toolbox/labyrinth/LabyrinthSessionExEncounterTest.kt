package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.automation.AutomationSessionId
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthAnchorScores
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryFrameResult
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.labyrinth.vision.LabyrinthExEncounterObservation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LabyrinthSessionExEncounterTest {
    @Test fun `first area third event with four acquired characters reaches EX handling`() = runBlocking {
        val node = LabyrinthNodeJson(
            area = 1, column = 3, row = 1, blockId = 10301L,
            blockType = LabyrinthNodeTypes.EVENT, questId = null,
            nextBlockIds = emptyList(), isAreaLastPoint = false,
        )
        val route = LabyrinthRouteJson(
            enterId = 1L, guildId = 8, difficulty = 2, attempt = 1,
            rerollUntilFound = false, perfectStart = false, thirdBlockChoice = "ANY",
            area3BossIds = emptyList(), area5BossIds = emptyList(),
            nodes = listOf(node), currentBlockId = node.blockId,
        )
        val fixture = Batch2SessionFixture(route = route)
        fixture.start()
        try {
            fixture.set("validatedRoute", route)
            fixture.set("activeNodeType", LabyrinthNodeTypes.EVENT)
            fixture.set("activeNodeArea", 1)
            fixture.state { state ->
                state.copy(joinedCharacters = fixture.ids.take(4).mapIndexed { i, id ->
                    LabyrinthJoinedCharacter(id, "角色${i + 1}", i, 0.95, 0L, 0L)
                })
            }
            val page = LabyrinthEntryPageState.BATTLE_CHALLENGE
            val challenge = LabyrinthEntryFrameResult(
                observation = LabyrinthEntryPageObservation(
                    page, 0.95, mapOf(page to 0.95), LabyrinthAnchorScores(emptyMap()), null,
                ),
                matchedFeatures = emptyList(), elapsedMillis = 0, frameWidth = 1920, frameHeight = 1080,
                exEncounter = LabyrinthExEncounterObservation(
                    extremeChallenge = true, challengeDifficultyResolved = true,
                ),
            )
            fixture.clock.set(1000L)
            fixture.invoke("handlePostEntryPage", fixture.id, challenge, 1920, 1080, 1000L)
            // Before the fix the count guard terminates the session before EX identity processing.
            assertEquals(LabyrinthCombatKind.EX, fixture.session.state.value.combatContext?.kind)
            assertFalse(fixture.get("currentFrameTriggeredStop") as Boolean)
            assertEquals(0, fixture.calls.get()) // Unresolved EX identity still cannot start a fight.
            val team = fixture.team(index = null)
            val fourMembers = requireNotNull(team.battleTeamSelection)
            fixture.clock.set(2000L)
            fixture.invoke("handlePostEntryPage", fixture.id,
                team.copy(battleTeamSelection = fourMembers.copy(
                    selectedCharacters = fourMembers.selectedCharacters.take(4),
                )), 1920, 1080, 2000L)
            assertFalse(fixture.get("currentFrameTriggeredStop") as Boolean)
        } finally {
            fixture.close()
        }
    }

    @Test fun `only executed probes spend attempts and pending input blocks retries`() {
        val sessionId = AutomationSessionId(1)
        val receipts = mutableListOf<(Long?) -> Unit>()
        var stopReason: String? = null
        val ex = object : LabyrinthSessionExEncounter(MutableStateFlow(LabyrinthEntryRecognitionSessionState()), 2, 900L) {
            override val activeSessionId = sessionId
            override var combatContext: LabyrinthCombatContext? = null
            override var activeNodeType: Int? = null
            override var activeNodeArea: Int? = null
            override val validatedRoute: LabyrinthRouteJson? = null
            override val lastPostEntryActionAt = Long.MIN_VALUE
            override val postEntryStableFrames = 2
            override fun invalidateRecommendation() = Unit
            override fun clearEffectiveCharacters() = Unit
            override fun finish(sessionId: AutomationSessionId, reason: String) { stopReason = reason }
            override fun logFallback(displayName: String) = Unit
            override fun dispatch(
                sessionId: AutomationSessionId,
                kind: LabyrinthPostEntryActionKind,
                label: String,
                rect: EntryPixelRect,
                timestampMillis: Long,
                onProbeFinished: ((Long?) -> Unit)?,
            ) {
                assertEquals(LabyrinthPostEntryActionKind.EX_PROBE_DETAIL, kind)
                receipts += requireNotNull(onProbeFinished)
            }
        }
        val page = LabyrinthEntryPageState.BATTLE_CHALLENGE
        val challenge = LabyrinthEntryFrameResult(
            observation = LabyrinthEntryPageObservation(page, 0.95, mapOf(page to 0.95), LabyrinthAnchorScores(emptyMap()), null),
            matchedFeatures = emptyList(), elapsedMillis = 0, frameWidth = 1920, frameHeight = 1080,
            exEncounter = LabyrinthExEncounterObservation(
                extremeChallenge = true, challengeDifficultyResolved = true, multiMonsterLikely = true,
                slot3InfoButtonRect = EntryPixelRect(900, 500, 80, 80),
            ),
        )
        fun observe(at: Long) = assertTrue(ex.handleFrame(sessionId, challenge, at))

        observe(0)
        observe(100)
        observe(5_100)
        assertEquals(1, receipts.size)
        assertNull(stopReason)

        receipts[0](null)
        observe(5_200)
        assertEquals(2, receipts.size)
        receipts[0](5_250) // Ignore a late receipt from the abandoned input.
        receipts[1](5_300)
        receipts[1](5_300)
        observe(10_200)
        assertEquals(2, receipts.size)
        observe(10_300) // The first executed tap timed out waiting for the detail page.
        observe(10_400)
        assertEquals(3, receipts.size)
        assertNull(stopReason)

        receipts[2](10_500)
        observe(15_400)
        assertNull(stopReason)
        observe(15_500)
        assertTrue(stopReason.orEmpty().contains("2次"))
        assertEquals(3, receipts.size)
    }
}

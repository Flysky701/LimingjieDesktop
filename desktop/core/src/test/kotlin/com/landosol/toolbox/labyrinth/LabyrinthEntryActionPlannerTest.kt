package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.automation.AutomationAction
import com.landosol.toolbox.automation.AutomationBackendResult
import com.landosol.toolbox.automation.AutomationMode
import com.landosol.toolbox.automation.AutomationSessionManager
import com.landosol.toolbox.automation.ScreenPoint
import com.landosol.toolbox.automation.SessionBoundActionExecutor
import com.landosol.toolbox.labyrinth.vision.EntryAnchorId
import com.landosol.toolbox.labyrinth.vision.EntryAnchorMatch
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthAnchorScores
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleCharacterMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleElementFilter
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleScrollbarObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleTeamObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleTeamRecognitionState
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryRedundancyKind
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryRedundancyObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LabyrinthEntryActionPlannerTest {
    @Test
    fun `node map view is read only and never becomes node selection`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(stableFrames = 1),
        )

        val decision = decide(planner, LabyrinthEntryPageState.NODE_MAP_VIEW, 0L)

        assertTrue(decision is LabyrinthEntryActionDecision.Wait)
    }

    @Test
    fun `battle team selection completes the entry planner without emitting an action`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(stableFrames = 1),
        )

        val decision = decide(
            planner,
            LabyrinthEntryPageState.BATTLE_TEAM_SELECTION,
            0L,
        )

        assertTrue(decision is LabyrinthEntryActionDecision.Complete)
    }

    @Test
    fun `entry planner hands battle team execution to the route session`() = kotlinx.coroutines.runBlocking {
        val manager = AutomationSessionManager()
        var executorCalls = 0
        val executor = SessionBoundActionExecutor(manager) {
            executorCalls++
            AutomationBackendResult.Completed
        }
        val session = (manager.start(AutomationMode.LABYRINTH, dryRun = false) as
            com.landosol.toolbox.automation.AutomationSessionStartResult.Started).session
        val decision = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(stableFrames = 1),
        ).decide(
            state = LabyrinthEntryPageState.BATTLE_TEAM_SELECTION,
            frameWidth = 1920,
            frameHeight = 1080,
            nowMillis = 0L,
        )

        if (decision is LabyrinthEntryActionDecision.Execute) {
            executor.execute(session.id, decision.action)
        }

        assertTrue(decision is LabyrinthEntryActionDecision.Complete)
        assertEquals(0, executorCalls)
        manager.stop(session.id)
        Unit
    }

    @Test
    fun `configured opening roster clicks only the three guild targets in slot order`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                characterSelectionClickIntervalMillis = 1L,
                requireConfiguredOpeningRoster = true,
            ),
        )
        planner.configureOpeningRoster(2)
        val selecting = scores(
            EntryAnchorId.SELECTION_COUNT_NONE to 0.90,
            EntryAnchorId.SELECTION_COUNT_COMPLETE to 0.10,
            EntryAnchorId.INVITE_DISABLED to 0.91,
            EntryAnchorId.INVITE_ENABLED to 0.12,
        )
        val matches = listOf(
            openingMatch("1088", "优衣(新年)", 200),
            openingMatch("1003", "怜", 400),
            openingMatch("1089", "怜(新年)", 600),
            openingMatch("9999", "无关角色", 800),
        )

        val confirmedIds = linkedSetOf<String>()
        val expectedIds = listOf("1089", "1088", "1003")
        val decisions = expectedIds.mapIndexed { index, expectedId ->
            val decision = planner.decide(
                state = LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
                frameWidth = 1920,
                frameHeight = 1080,
                nowMillis = index.toLong(),
                anchorScores = selecting,
                openingCharacterMatches = matches.map { match ->
                    match.copy(selected = match.characterId in confirmedIds)
                },
            ) as LabyrinthEntryActionDecision.Execute
            decision.also { confirmedIds += expectedId }
        }
        val labels = decisions.map(LabyrinthEntryActionDecision.Execute::label)

        assertTrue(labels[0].contains("怜(新年)"))
        assertTrue(labels[1].contains("优衣(新年)"))
        assertTrue(labels[2].contains("怜"))
        assertTrue(labels.none { it.contains("无关角色") })

        val firstTap = decisions.first().action as AutomationAction.Tap
        assertEquals(650f, firstTap.point.x, 0.01f)
        assertEquals(345f, firstTap.point.y, 0.01f)
    }

    @Test
    fun `configured opening roster waits for visual feedback instead of blindly retapping the same target`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                characterSelectionClickIntervalMillis = 1L,
                openingSelectionFeedbackTimeoutMillis = 100L,
                requireConfiguredOpeningRoster = true,
            ),
        )
        planner.configureOpeningRoster(1)
        val selecting = scores(
            EntryAnchorId.SELECTION_COUNT_NONE to 0.90,
            EntryAnchorId.SELECTION_COUNT_COMPLETE to 0.10,
            EntryAnchorId.INVITE_DISABLED to 0.91,
            EntryAnchorId.INVITE_ENABLED to 0.12,
        )
        val matches = listOf(
            openingMatch("1075", "贪吃佩可(夏日)", 200),
            openingMatch("1351", "雪菲(夏日)", 400),
            openingMatch("1059", "可可萝", 600),
        )

        val first = planner.decide(
            state = LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
            frameWidth = 1920,
            frameHeight = 1080,
            nowMillis = 0L,
            anchorScores = selecting,
            openingCharacterMatches = matches,
        ) as LabyrinthEntryActionDecision.Execute
        val waiting = planner.decide(
            state = LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
            frameWidth = 1920,
            frameHeight = 1080,
            nowMillis = 1L,
            anchorScores = selecting,
            openingCharacterMatches = matches,
        )

        val timedOut = planner.decide(
            state = LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
            frameWidth = 1920,
            frameHeight = 1080,
            nowMillis = 101L,
            anchorScores = selecting,
            openingCharacterMatches = matches,
        )

        assertTrue(first.label.contains("贪吃佩可(夏日)"))
        assertTrue(waiting is LabyrinthEntryActionDecision.Wait)
        assertTrue((waiting as LabyrinthEntryActionDecision.Wait).reason.contains("等待选中状态确认"))
        assertTrue(timedOut is LabyrinthEntryActionDecision.Stop)
        assertTrue((timedOut as LabyrinthEntryActionDecision.Stop).reason.contains("避免重复点击错误位置"))
    }

    @Test
    fun `opening feedback timeout counts only stable roster frames and keeps a hard ceiling`() {
        // 2026-09-15 22:49 bundle: the tap did select the card (the "1" badge is on the last
        // frame), but the tap itself changed the viewport signature, so the recognizer reported
        // WAITING_FOR_STABILITY with no cards for every frame until the 3 s timer expired and
        // automation stopped. Blind frames must not count as "no feedback".
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                characterSelectionClickIntervalMillis = 1L,
                openingSelectionFeedbackTimeoutMillis = 100L,
                openingSelectionFeedbackStableFrames = 2,
                openingSelectionFeedbackHardTimeoutMillis = 1_000L,
                requireConfiguredOpeningRoster = true,
            ),
        )
        planner.configureOpeningRoster(1)
        val selecting = scores(
            EntryAnchorId.SELECTION_COUNT_NONE to 0.90,
            EntryAnchorId.SELECTION_COUNT_COMPLETE to 0.10,
            EntryAnchorId.INVITE_DISABLED to 0.91,
            EntryAnchorId.INVITE_ENABLED to 0.12,
        )
        val matches = listOf(
            openingMatch("1075", "贪吃佩可(夏日)", 200),
            openingMatch("1351", "雪菲(夏日)", 400),
            openingMatch("1059", "可可萝", 600),
        )
        val stable = openingViewport(position = 0.75)
        val waiting = stable.copy(recognitionState = LabyrinthBattleTeamRecognitionState.WAITING_FOR_STABILITY)
        fun decide(now: Long, obs: LabyrinthBattleTeamObservation, cards: List<LabyrinthBattleCharacterMatch> = matches) =
            planner.decide(
                state = LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
                frameWidth = 1920, frameHeight = 1080, nowMillis = now,
                anchorScores = selecting, openingCharacterMatches = cards, openingCharacterSelection = obs,
            )

        assertTrue(decide(0L, stable) is LabyrinthEntryActionDecision.Execute)
        // Well past the soft timeout, but every frame so far was blind: keep waiting.
        for (now in listOf(150L, 300L, 450L)) {
            val d = decide(now, waiting, emptyList())
            assertTrue("now=$now $d", d is LabyrinthEntryActionDecision.Wait)
        }
        // First stable look without the badge: still one short of agreement.
        assertTrue(decide(500L, stable) is LabyrinthEntryActionDecision.Wait)
        // Second stable look agrees the card is unselected: now it is a real failure.
        assertTrue(decide(550L, stable) is LabyrinthEntryActionDecision.Stop)
    }

    @Test
    fun `opening feedback that arrives late on a stable frame clears the pending tap`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                characterSelectionClickIntervalMillis = 1L,
                openingSelectionFeedbackTimeoutMillis = 100L,
                openingSelectionFeedbackStableFrames = 2,
                openingSelectionFeedbackHardTimeoutMillis = 1_000L,
                requireConfiguredOpeningRoster = true,
            ),
        )
        planner.configureOpeningRoster(1)
        val selecting = scores(
            EntryAnchorId.SELECTION_COUNT_NONE to 0.90,
            EntryAnchorId.SELECTION_COUNT_COMPLETE to 0.10,
            EntryAnchorId.INVITE_DISABLED to 0.91,
            EntryAnchorId.INVITE_ENABLED to 0.12,
        )
        val before = listOf(
            openingMatch("1075", "贪吃佩可(夏日)", 200),
            openingMatch("1351", "雪菲(夏日)", 400),
            openingMatch("1059", "可可萝", 600),
        )
        val after = listOf(
            openingMatch("1075", "贪吃佩可(夏日)", 200, selected = true),
            openingMatch("1351", "雪菲(夏日)", 400),
            openingMatch("1059", "可可萝", 600),
        )
        val stable = openingViewport(position = 0.75)
        val waiting = stable.copy(recognitionState = LabyrinthBattleTeamRecognitionState.WAITING_FOR_STABILITY)
        fun decide(now: Long, obs: LabyrinthBattleTeamObservation, cards: List<LabyrinthBattleCharacterMatch>) =
            planner.decide(
                state = LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
                frameWidth = 1920, frameHeight = 1080, nowMillis = now,
                anchorScores = selecting, openingCharacterMatches = cards, openingCharacterSelection = obs,
            )

        assertTrue(decide(0L, stable, before) is LabyrinthEntryActionDecision.Execute)
        assertTrue(decide(200L, waiting, emptyList()) is LabyrinthEntryActionDecision.Wait)
        assertTrue(decide(400L, waiting, emptyList()) is LabyrinthEntryActionDecision.Wait)
        // Feedback finally visible at 600 ms, six times the soft timeout: it must be accepted and
        // the planner must move on to the next target instead of stopping.
        val next = decide(600L, stable, after)
        assertTrue("$next", next is LabyrinthEntryActionDecision.Execute)
        assertTrue((next as LabyrinthEntryActionDecision.Execute).label.contains("2/3"))

        // Hard ceiling: a roster that never stabilises still ends, it does not hang forever.
        assertTrue(decide(601L, waiting, emptyList()) is LabyrinthEntryActionDecision.Wait)
        assertTrue(decide(1_700L, waiting, emptyList()) is LabyrinthEntryActionDecision.Stop)
    }

    @Test fun completeCountRewindsAndRechecksRevocableSelectedIdentitiesAcrossViewports() {
        val planner = LabyrinthEntryActionPlanner(LabyrinthEntryActionPlannerConfig(
            stableFrames = 1, characterSelectionClickIntervalMillis = 1, openingRosterScrollIntervalMillis = 1))
        planner.configureOpeningRoster(2)
        val ready = scores(EntryAnchorId.SELECTION_COUNT_COMPLETE to 0.9, EntryAnchorId.INVITE_ENABLED to 0.9)
        fun see(time: Long, pos: Double, vararg cards: LabyrinthBattleCharacterMatch) =
            planner.decide(LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION, 1920, 1080, time, ready,
                openingCharacterMatches = cards.toList(), openingCharacterSelection = openingViewport(pos))
        val a = openingMatch("1088", "优衣", 200, true)
        val b = openingMatch("1003", "怜", 400, true)
        val c = openingMatch("1089", "新年怜", 600, true)
        val rewind = see(1, 0.7, a) as LabyrinthEntryActionDecision.Execute
        planner.confirmOpeningScrollExecuted()
        val swipe = rewind.action as AutomationAction.Swipe
        assertTrue(swipe.start.y < swipe.end.y)
        assertTrue(see(2, 0.7, a) is LabyrinthEntryActionDecision.Wait)
        see(3, 0.0, b, a.copy(selected = false))
        see(4, 0.4, c)
        assertTrue(planner.openingReceipt(LabyrinthEntryPageState.CHARACTER_JOINED).isEmpty())
        val invite = see(5, 0.8, a) as LabyrinthEntryActionDecision.Execute
        assertEquals(LabyrinthEntryActionKind.INVITE_INITIAL_CHARACTERS, invite.kind)
        planner.confirmInviteExecuted()
        assertEquals(setOf("1088", "1003", "1089"), planner.openingReceipt(LabyrinthEntryPageState.CHARACTER_JOINED)
            .map { it.characterId }.toSet())
        see(6, 0.8, a.copy(selected = false))
        assertTrue(planner.openingReceipt(LabyrinthEntryPageState.CHARACTER_JOINED).isEmpty())
        val stopped = see(50_006, 0.8, a.copy(selected = false)) as LabyrinthEntryActionDecision.Stop
        assertTrue(stopped.reason.contains("缺少第") && stopped.reason.contains("1003"))
        planner.start(51_000)
        assertTrue(planner.openingReceipt(LabyrinthEntryPageState.NODE_SELECTION).isEmpty())
    }

    @Test
    fun `configured opening roster invites only after the exact three targets are visibly selected`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                characterSelectionClickIntervalMillis = 1L,
                requireConfiguredOpeningRoster = true,
            ),
        )
        planner.configureOpeningRoster(2)
        val ready = scores(
            EntryAnchorId.SELECTION_COUNT_NONE to 0.10,
            EntryAnchorId.SELECTION_COUNT_COMPLETE to 0.92,
            EntryAnchorId.INVITE_DISABLED to 0.11,
            EntryAnchorId.INVITE_ENABLED to 0.94,
        )
        val wrongSelection = listOf(
            openingMatch("1088", "优衣(新年)", 200, selected = true),
            openingMatch("1003", "怜", 400, selected = true),
            openingMatch("1089", "怜(新年)", 600),
            openingMatch("9999", "无关角色", 800, selected = true),
        )

        val refused = planner.decide(
            state = LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
            frameWidth = 1920,
            frameHeight = 1080,
            nowMillis = 0L,
            anchorScores = ready,
            openingCharacterMatches = wrongSelection,
        )

        assertTrue(refused is LabyrinthEntryActionDecision.Wait)

        val exactSelection = wrongSelection.map { match ->
            match.copy(selected = match.characterId in setOf("1089", "1088", "1003"))
        }
        val invite = planner.decide(
            state = LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
            frameWidth = 1920,
            frameHeight = 1080,
            nowMillis = 1L,
            anchorScores = ready,
            openingCharacterMatches = exactSelection,
        ) as LabyrinthEntryActionDecision.Execute

        assertEquals(LabyrinthEntryActionKind.INVITE_INITIAL_CHARACTERS, invite.kind)
    }

    @Test
    fun `configured opening roster scrolls when current stable viewport has no remaining target`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                characterSelectionClickIntervalMillis = 1L,
                openingRosterScrollIntervalMillis = 1L,
                requireConfiguredOpeningRoster = true,
            ),
        )
        planner.configureOpeningRoster(1)
        val selecting = scores(
            EntryAnchorId.SELECTION_COUNT_NONE to 0.90,
            EntryAnchorId.SELECTION_COUNT_COMPLETE to 0.10,
            EntryAnchorId.INVITE_DISABLED to 0.91,
            EntryAnchorId.INVITE_ENABLED to 0.12,
        )

        val decision = planner.decide(
            state = LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
            frameWidth = 1920,
            frameHeight = 1080,
            nowMillis = 0L,
            anchorScores = selecting,
            openingCharacterMatches = listOf(openingMatch("9999", "无关角色", 200)),
            openingCharacterSelection = openingViewport(position = 0.25),
        ) as LabyrinthEntryActionDecision.Execute

        assertEquals(LabyrinthEntryActionKind.SCROLL_INITIAL_CHARACTERS, decision.kind)
        assertTrue(decision.action is AutomationAction.Swipe)
    }

    @Test
    fun `opening search swipes when scrollbar is absent or full height and portraits are unresolved`() {
        for (visibleThumb in listOf(false, true)) {
            val planner = LabyrinthEntryActionPlanner(
                LabyrinthEntryActionPlannerConfig(stableFrames = 1, openingRosterScrollIntervalMillis = 1L),
            )
            planner.configureOpeningRoster(3)
            val unresolved = openingMatch("9999", "未知", 200).copy(characterId = null, trusted = false)
            val measured = openingViewport(position = 0.0, canScroll = false)
            val viewport = measured.copy(
                visibleCharacters = listOf(unresolved),
                scrollbar = measured.scrollbar.copy(
                    visible = visibleThumb,
                    thumbRect = measured.scrollbar.thumbRect.takeIf { visibleThumb },
                ),
            )
            val decision = planner.decide(
                state = LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
                frameWidth = 1920,
                frameHeight = 1080,
                nowMillis = 0L,
                openingCharacterMatches = listOf(unresolved),
                openingCharacterSelection = viewport,
            ) as LabyrinthEntryActionDecision.Execute
            assertEquals(LabyrinthEntryActionKind.SCROLL_INITIAL_CHARACTERS, decision.kind)
            val swipe = decision.action as AutomationAction.Swipe
            assertTrue(swipe.start.y < swipe.end.y)
        }
    }

    @Test
    fun `configured opening roster stops only after bottom viewport confirms missing targets`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                openingRosterBottomStableFrames = 2,
                requireConfiguredOpeningRoster = true,
            ),
        )
        planner.configureOpeningRoster(1)
        val selecting = scores(
            EntryAnchorId.SELECTION_COUNT_NONE to 0.90,
            EntryAnchorId.SELECTION_COUNT_COMPLETE to 0.10,
            EntryAnchorId.INVITE_DISABLED to 0.91,
            EntryAnchorId.INVITE_ENABLED to 0.12,
        )
        val viewport = openingViewport(position = 1.0)

        val top = planner.decide(LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION, 1920, 1080, -1L,
            selecting, openingCharacterMatches = listOf(openingMatch("9999", "无关角色", 200)),
            openingCharacterSelection = openingViewport(0.0))
        assertTrue(top is LabyrinthEntryActionDecision.Execute)
        planner.confirmOpeningScrollExecuted()
        val first = planner.decide(
            state = LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
            frameWidth = 1920,
            frameHeight = 1080,
            nowMillis = 0L,
            anchorScores = selecting,
            openingCharacterMatches = listOf(openingMatch("9999", "无关角色", 200)),
            openingCharacterSelection = viewport,
        )
        val second = planner.decide(
            state = LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
            frameWidth = 1920,
            frameHeight = 1080,
            nowMillis = 1L,
            anchorScores = selecting,
            openingCharacterMatches = listOf(openingMatch("9999", "无关角色", 200)),
            openingCharacterSelection = viewport,
        )

        assertTrue(first is LabyrinthEntryActionDecision.Wait)
        assertTrue(second is LabyrinthEntryActionDecision.Stop)
        assertTrue((second as LabyrinthEntryActionDecision.Stop).reason.contains("缺少第"))
    }

    @Test
    fun `configured opening roster treats cardless stable overscroll as rebound not another page`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                openingRosterScrollIntervalMillis = 1L,
                openingRosterBottomStableFrames = 2,
                requireConfiguredOpeningRoster = true,
            ),
        )
        planner.configureOpeningRoster(1)
        val selecting = scores(
            EntryAnchorId.SELECTION_COUNT_NONE to 0.90,
            EntryAnchorId.SELECTION_COUNT_COMPLETE to 0.10,
            EntryAnchorId.INVITE_DISABLED to 0.91,
            EntryAnchorId.INVITE_ENABLED to 0.12,
        )

        val blankTop = planner.decide(
            state = LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
            frameWidth = 1920,
            frameHeight = 1080,
            nowMillis = 0L,
            anchorScores = selecting,
            openingCharacterMatches = emptyList(),
            openingCharacterSelection = openingViewport(position = 0.0),
        )
        val blankBottom = planner.decide(
            state = LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
            frameWidth = 1920,
            frameHeight = 1080,
            nowMillis = 10L,
            anchorScores = selecting,
            openingCharacterMatches = emptyList(),
            openingCharacterSelection = openingViewport(position = 1.0),
        )

        assertTrue(blankTop is LabyrinthEntryActionDecision.Wait)
        assertTrue(blankBottom is LabyrinthEntryActionDecision.Wait)
        assertTrue((blankTop as LabyrinthEntryActionDecision.Wait).reason.contains("回弹"))
        assertTrue((blankBottom as LabyrinthEntryActionDecision.Wait).reason.contains("回弹"))
        val reposition = planner.decide(LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION, 1920, 1080, 900L,
            selecting, openingCharacterSelection = openingViewport(1.0))
        assertEquals(LabyrinthEntryActionKind.SCROLL_INITIAL_CHARACTERS, (reposition as LabyrinthEntryActionDecision.Execute).kind)
    }

    @Test
    fun `trusted pages require stability and map one action at a time`() {
        val planner = LabyrinthEntryActionPlanner()
        planner.start(0L)

        assertTrue(decide(planner, LabyrinthEntryPageState.HOME, 0L) is LabyrinthEntryActionDecision.Wait)
        val home = decide(planner, LabyrinthEntryPageState.HOME, 500L) as LabyrinthEntryActionDecision.Execute
        assertEquals(LabyrinthEntryActionKind.OPEN_ADVENTURE, home.kind)
        assertEquals(AutomationAction.Tap(ScreenPoint(1070f, 1030f)), home.action)

        assertTrue(decide(planner, LabyrinthEntryPageState.ADVENTURE, 1_000L) is LabyrinthEntryActionDecision.Wait)
        val adventure = decide(planner, LabyrinthEntryPageState.ADVENTURE, 1_700L) as
            LabyrinthEntryActionDecision.Execute
        assertEquals(LabyrinthEntryActionKind.OPEN_DAWN_REALM, adventure.kind)
    }

    @Test
    fun `wide frame maps reference clicks into centered game viewport`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(stableFrames = 1),
        )

        val decision = planner.decide(
            state = LabyrinthEntryPageState.HOME,
            frameWidth = 2560,
            frameHeight = 1080,
            nowMillis = 0L,
        ) as LabyrinthEntryActionDecision.Execute

        assertEquals(AutomationAction.Tap(ScreenPoint(1390f, 1030f)), decision.action)
    }

    @Test
    fun `wide layout uses the matched anchor center for entry actions`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(stableFrames = 1),
        )

        val decision = planner.decide(
            state = LabyrinthEntryPageState.ADVENTURE,
            frameWidth = 2780,
            frameHeight = 1264,
            nowMillis = 0L,
            anchorMatches = mapOf(
                EntryAnchorId.LABYRINTH_ENTRY to EntryAnchorMatch(
                    score = 0.95,
                    rect = EntryPixelRect(left = 2431, top = 988, width = 223, height = 56),
                ),
            ),
        ) as LabyrinthEntryActionDecision.Execute

        assertEquals(
            AutomationAction.Tap(ScreenPoint(2542.5f, 1016f)),
            decision.action,
        )
    }

    @Test
    fun `unknown clicks are allowed only inside bounded pre announcement phase`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                pageActionIntervalMillis = 1L,
                preAnnouncementClickIntervalMillis = 1L,
                maxPreAnnouncementClicks = 2,
            ),
        )
        planner.start(0L)

        assertTrue(decide(planner, LabyrinthEntryPageState.UNKNOWN, 0L) is LabyrinthEntryActionDecision.Wait)
        assertTrue(decide(planner, LabyrinthEntryPageState.TITLE_WAITING_TAP, 1L) is LabyrinthEntryActionDecision.Execute)
        assertTrue(decide(planner, LabyrinthEntryPageState.UNKNOWN, 2L) is LabyrinthEntryActionDecision.Execute)
        assertTrue(decide(planner, LabyrinthEntryPageState.UNKNOWN, 3L) is LabyrinthEntryActionDecision.Execute)
        assertTrue(decide(planner, LabyrinthEntryPageState.UNKNOWN, 4L) is LabyrinthEntryActionDecision.Stop)
    }

    @Test
    fun `repeated page actions stop after configured failure limit`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                pageActionIntervalMillis = 1L,
                maxPageActionAttempts = 2,
            ),
        )

        assertTrue(decide(planner, LabyrinthEntryPageState.HOME, 0L) is LabyrinthEntryActionDecision.Execute)
        assertTrue(decide(planner, LabyrinthEntryPageState.HOME, 1L) is LabyrinthEntryActionDecision.Execute)
        assertTrue(decide(planner, LabyrinthEntryPageState.HOME, 2L) is LabyrinthEntryActionDecision.Stop)
    }

    @Test
    fun `active run is resumed and completed node finishes without another click`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(stableFrames = 1),
        )

        val active = decide(planner, LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE, 0L) as
            LabyrinthEntryActionDecision.Execute
        val node = decide(planner, LabyrinthEntryPageState.NODE_SELECTION, 1_200L)

        assertEquals(LabyrinthEntryActionKind.RESUME_DAWN_REALM, active.kind)
        assertEquals(AutomationAction.Tap(ScreenPoint(1175f, 610f)), active.action)
        assertTrue(node is LabyrinthEntryActionDecision.Complete)
    }

    private fun openingMatch(
        id: String,
        name: String,
        left: Int,
        selected: Boolean = false,
    ) = LabyrinthBattleCharacterMatch(
        slotId = "opening-$id",
        characterId = id,
        displayName = name,
        iconVariant = "default",
        confidence = 1.0,
        screenRect = EntryPixelRect(left, 300, 100, 100),
        selected = selected,
    )

    private fun openingViewport(
        position: Double,
        canScroll: Boolean = true,
    ) = LabyrinthBattleTeamObservation(
        currentFilter = LabyrinthBattleElementFilter.ALL,
        filters = emptyList(),
        visibleCharacters = emptyList(),
        selectedCharacters = emptyList(),
        scrollbar = LabyrinthBattleScrollbarObservation(
            trackRect = EntryPixelRect(1800, 200, 20, 500),
            thumbRect = EntryPixelRect(1800, 200 + (position * 300).toInt(), 20, 200),
            visible = true,
            canScroll = canScroll,
            position = position,
        ),
        recognitionState = LabyrinthBattleTeamRecognitionState.STABLE,
        viewportRevision = 1L,
    )

    @Test
    fun `stable node page can be adopted when automation starts in the middle of a run`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                midRunNodeSelectionStableFrames = 3,
            ),
        )

        assertTrue(
            decide(planner, LabyrinthEntryPageState.NODE_SELECTION, 0L) is
                LabyrinthEntryActionDecision.Wait,
        )
        assertTrue(
            decide(planner, LabyrinthEntryPageState.NODE_SELECTION, 1L) is
                LabyrinthEntryActionDecision.Wait,
        )
        val handoff = decide(planner, LabyrinthEntryPageState.NODE_SELECTION, 2L)

        assertTrue(handoff is LabyrinthEntryActionDecision.Complete)
        assertEquals(LabyrinthEntryPageState.NODE_SELECTION, (handoff as LabyrinthEntryActionDecision.Complete).state)
    }

    @Test
    fun `active run retries only after the dawn loading interval`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                pageActionIntervalMillis = 1L,
                dawnRealmActionIntervalMillis = 8_000L,
            ),
        )

        assertTrue(
            decide(planner, LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE, 0L) is
                LabyrinthEntryActionDecision.Execute,
        )
        assertTrue(
            decide(planner, LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE, 7_999L) is
                LabyrinthEntryActionDecision.Wait,
        )
        assertTrue(
            decide(planner, LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE, 8_000L) is
                LabyrinthEntryActionDecision.Execute,
        )
        assertTrue(
            decide(planner, LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE, 16_000L) is
                LabyrinthEntryActionDecision.Execute,
        )
        assertTrue(
            decide(planner, LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE, 16_001L) is
                LabyrinthEntryActionDecision.Wait,
        )
        assertTrue(
            decide(planner, LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE, 24_000L) is
                LabyrinthEntryActionDecision.Stop,
        )
    }

    @Test
    fun `default character targets stay on populated first row`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                characterSelectionClickIntervalMillis = 1L,
            ),
        )
        val selecting = scores(
            EntryAnchorId.SELECTION_COUNT_NONE to 0.90,
            EntryAnchorId.SELECTION_COUNT_COMPLETE to 0.10,
            EntryAnchorId.INVITE_DISABLED to 0.91,
            EntryAnchorId.INVITE_ENABLED to 0.12,
        )

        val points = (0L..2L).map { now ->
            val decision = decide(
                planner,
                LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
                now,
                selecting,
            ) as LabyrinthEntryActionDecision.Execute
            (decision.action as AutomationAction.Tap).point
        }

        assertEquals(3, points.distinct().size)
        assertTrue(points.all { it.y == 430f })
        assertTrue(points.all { it.x in setOf(220f, 430f, 640f, 850f, 1065f, 1275f) })
    }

    @Test
    fun `initial selection clicks three distinct configured characters then completes acquisition`() {
        val targets = listOf(
            ScreenPoint(220f, 375f),
            ScreenPoint(430f, 375f),
            ScreenPoint(640f, 375f),
        )
        val planner = LabyrinthEntryActionPlanner(
            config = LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                pageActionIntervalMillis = 1L,
                characterSelectionClickIntervalMillis = 1L,
                characterAcquisitionClickIntervalMillis = 1L,
            ),
            characterSelectionOrder = targets,
        )
        val selecting = scores(
            EntryAnchorId.SELECTION_COUNT_NONE to 0.90,
            EntryAnchorId.SELECTION_COUNT_COMPLETE to 0.10,
            EntryAnchorId.INVITE_DISABLED to 0.91,
            EntryAnchorId.INVITE_ENABLED to 0.12,
        )

        targets.forEachIndexed { index, point ->
            val decision = decide(
                planner,
                LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
                index.toLong(),
                selecting,
            ) as LabyrinthEntryActionDecision.Execute
            assertEquals(LabyrinthEntryActionKind.SELECT_INITIAL_CHARACTER, decision.kind)
            assertEquals(AutomationAction.Tap(point), decision.action)
        }

        val invite = planner.decide(
            LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION, 1920, 1080, 3L,
            scores(
                EntryAnchorId.SELECTION_COUNT_NONE to 0.10,
                EntryAnchorId.SELECTION_COUNT_COMPLETE to 0.92,
                EntryAnchorId.INVITE_DISABLED to 0.11,
                EntryAnchorId.INVITE_ENABLED to 0.94,
            ),
            openingCharacterMatches = (1..3).map { openingMatch("100$it", "角色$it", it * 100, true) },
        ) as LabyrinthEntryActionDecision.Execute
        assertEquals(LabyrinthEntryActionKind.INVITE_INITIAL_CHARACTERS, invite.kind)
        assertEquals(AutomationAction.Tap(ScreenPoint(1630f, 950f)), invite.action)

        planner.confirmInviteExecuted()
        val transientNode = decide(planner, LabyrinthEntryPageState.NODE_SELECTION, 4L)
        assertTrue(transientNode is LabyrinthEntryActionDecision.Wait)

        val animation = decide(planner, LabyrinthEntryPageState.UNKNOWN, 5L) as
            LabyrinthEntryActionDecision.Execute
        assertEquals(LabyrinthEntryActionKind.ADVANCE_CHARACTER_ACQUISITION, animation.kind)

        assertEquals(3, planner.openingReceipt(LabyrinthEntryPageState.CHARACTER_JOINED).size)
        planner.consumeOpeningReceipt()
        val joined = decide(planner, LabyrinthEntryPageState.CHARACTER_JOINED, 6L) as
            LabyrinthEntryActionDecision.Execute
        assertEquals(LabyrinthEntryActionKind.CLOSE_CHARACTER_JOINED, joined.kind)
        assertEquals(AutomationAction.Tap(ScreenPoint(960f, 870f)), joined.action)

        val node = decide(planner, LabyrinthEntryPageState.NODE_SELECTION, 7L)
        assertTrue(node is LabyrinthEntryActionDecision.Complete)
    }

    @Test
    fun `manual character selection never clicks a card and confirms only after three are selected`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                manualCharacterSelection = true,
                characterSelectionClickIntervalMillis = 1L,
            ),
        )
        val selecting = scores(
            EntryAnchorId.SELECTION_COUNT_NONE to 0.90,
            EntryAnchorId.SELECTION_COUNT_COMPLETE to 0.10,
            EntryAnchorId.INVITE_DISABLED to 0.91,
            EntryAnchorId.INVITE_ENABLED to 0.12,
        )

        val waiting = decide(
            planner,
            LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
            0L,
            selecting,
        )
        assertTrue(waiting is LabyrinthEntryActionDecision.Wait)

        // 人工选择可持续超过入口总超时，不会被停止或被程序代选。
        val stillWaiting = decide(
            planner,
            LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
            180_000L,
            selecting,
        )
        assertTrue(stillWaiting is LabyrinthEntryActionDecision.Wait)

        val invite = planner.decide(
            LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION, 1920, 1080, 180_001L,
            scores(
                EntryAnchorId.SELECTION_COUNT_NONE to 0.10,
                EntryAnchorId.SELECTION_COUNT_COMPLETE to 0.92,
                EntryAnchorId.INVITE_DISABLED to 0.11,
                EntryAnchorId.INVITE_ENABLED to 0.94,
            ),
            openingCharacterMatches = (1..3).map { openingMatch("100$it", "角色$it", it * 100, true) },
        ) as LabyrinthEntryActionDecision.Execute
        assertEquals(LabyrinthEntryActionKind.INVITE_INITIAL_CHARACTERS, invite.kind)
        assertEquals(AutomationAction.Tap(ScreenPoint(1630f, 950f)), invite.action)
    }

    @Test
    fun `external manual invite without verified identities reports the missing slots`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                manualCharacterSelection = true,
                pageActionIntervalMillis = 1L,
            ),
        )

        assertTrue(
            decide(
                planner,
                LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION,
                0L,
            ) is LabyrinthEntryActionDecision.Wait,
        )
        val stopped = decide(planner, LabyrinthEntryPageState.CHARACTER_JOINED, 1L) as LabyrinthEntryActionDecision.Stop
        assertTrue(stopped.reason.contains("3个角色槽"))
    }

    @Test
    fun `item reward popup closes through its matched close anchor`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(stableFrames = 1, pageActionIntervalMillis = 1L),
        )
        val result = decide(
            planner,
            LabyrinthEntryPageState.ITEM_REWARD,
            0L,
            scores(
                EntryAnchorId.ITEM_REWARD_TITLE to 0.95,
                EntryAnchorId.ITEM_REWARD_INSTRUCTION to 0.92,
                EntryAnchorId.ITEM_REWARD_CLOSE to 0.96,
            ),
        )

        assertTrue(result is LabyrinthEntryActionDecision.Execute)
        assertEquals(LabyrinthEntryActionKind.CLOSE_ITEM_REWARD, (result as LabyrinthEntryActionDecision.Execute).kind)
        assertEquals(AutomationAction.Tap(ScreenPoint(960f, 965f)), result.action)
    }

    @Test
    fun `character acquisition animation is bounded by click count`() {
        val planner = LabyrinthEntryActionPlanner(
            config = LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                characterSelectionClickIntervalMillis = 1L,
                characterAcquisitionClickIntervalMillis = 1L,
                maxCharacterAcquisitionClicks = 2,
            ),
            characterSelectionOrder = listOf(
                ScreenPoint(220f, 375f),
                ScreenPoint(430f, 375f),
                ScreenPoint(640f, 375f),
            ),
        )
        val ready = scores(
            EntryAnchorId.SELECTION_COUNT_COMPLETE to 0.92,
            EntryAnchorId.INVITE_ENABLED to 0.94,
        )

        val invite = planner.decide(
            LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION, 1920, 1080, 0L, ready,
            openingCharacterMatches = (1..3).map { openingMatch("100$it", "角色$it", it * 100, true) },
        ) as LabyrinthEntryActionDecision.Execute
        assertEquals(LabyrinthEntryActionKind.INVITE_INITIAL_CHARACTERS, invite.kind)
        planner.confirmInviteExecuted()
        assertTrue(decide(planner, LabyrinthEntryPageState.UNKNOWN, 1L) is LabyrinthEntryActionDecision.Execute)
        assertTrue(decide(planner, LabyrinthEntryPageState.UNKNOWN, 2L) is LabyrinthEntryActionDecision.Execute)
        assertTrue(decide(planner, LabyrinthEntryPageState.UNKNOWN, 3L) is LabyrinthEntryActionDecision.Stop)
    }

    @Test
    fun `recognized pre announcement loading stages extend beyond unknown click timeout without spending clicks`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                pageActionIntervalMillis = 1L,
                preAnnouncementClickIntervalMillis = 1L,
                maxPreAnnouncementClicks = 2,
                preAnnouncementTimeoutMillis = 45_000L,
                preAnnouncementLoadingTimeoutMillis = 90_000L,
                totalTimeoutMillis = 120_000L,
            ),
        )
        planner.start(0L)

        assertTrue(decide(planner, LabyrinthEntryPageState.TITLE_WAITING_TAP, 1_000L) is LabyrinthEntryActionDecision.Execute)
        assertTrue(decide(planner, LabyrinthEntryPageState.PRE_HOME_DATA_LOADING, 10_000L) is LabyrinthEntryActionDecision.Wait)
        assertTrue(decide(planner, LabyrinthEntryPageState.PRE_HOME_DATA_LOADING, 55_000L) is LabyrinthEntryActionDecision.Wait)
        // Distinct loading stage refreshes stage budget while remaining bounded by totalTimeoutMillis.
        assertTrue(decide(planner, LabyrinthEntryPageState.GAME_LOADING_PROGRESS, 56_000L) is LabyrinthEntryActionDecision.Wait)
        assertTrue(decide(planner, LabyrinthEntryPageState.GAME_LOADING_PROGRESS, 110_000L) is LabyrinthEntryActionDecision.Wait)

        // Subsequent UNKNOWN pre-announcement transition still has its full click budget.
        assertTrue(decide(planner, LabyrinthEntryPageState.UNKNOWN, 111_000L) is LabyrinthEntryActionDecision.Execute)
        assertTrue(decide(planner, LabyrinthEntryPageState.UNKNOWN, 112_000L) is LabyrinthEntryActionDecision.Execute)
        val stop = decide(planner, LabyrinthEntryPageState.UNKNOWN, 113_000L) as LabyrinthEntryActionDecision.Stop
        assertEquals("公告前点击达到次数上限", stop.reason)
    }

    @Test
    fun `frozen loading stage stops when pre announcement loading budget expires and post announcement clears arming`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                pageActionIntervalMillis = 1L,
                preAnnouncementTimeoutMillis = 10_000L,
                preAnnouncementLoadingTimeoutMillis = 20_000L,
                totalTimeoutMillis = 60_000L,
            ),
        )
        planner.start(0L)

        assertTrue(decide(planner, LabyrinthEntryPageState.GAME_LOADING_PROGRESS, 0L) is LabyrinthEntryActionDecision.Wait)
        assertTrue(decide(planner, LabyrinthEntryPageState.GAME_LOADING_PROGRESS, 20_000L) is LabyrinthEntryActionDecision.Wait)
        val stop = decide(planner, LabyrinthEntryPageState.GAME_LOADING_PROGRESS, 20_001L) as LabyrinthEntryActionDecision.Stop
        assertTrue(stop.reason.contains("GAME_LOADING_PROGRESS"))

        planner.start(0L)
        assertTrue(decide(planner, LabyrinthEntryPageState.TITLE_WAITING_TAP, 1L) is LabyrinthEntryActionDecision.Execute)
        assertTrue(decide(planner, LabyrinthEntryPageState.HOME_ANNOUNCEMENT, 2_000L) is LabyrinthEntryActionDecision.Execute)
        val afterAnnouncement = decide(planner, LabyrinthEntryPageState.UNKNOWN, 3_000L)
        assertTrue(afterAnnouncement is LabyrinthEntryActionDecision.Wait)
    }

    @Test
    fun `battle failed requires stable frames before handoff and is ignored during pre labyrinth entry`() {
        val midRunPlanner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(stableFrames = 2),
        )
        assertTrue(decide(midRunPlanner, LabyrinthEntryPageState.BATTLE_FAILED, 0L) is LabyrinthEntryActionDecision.Wait)
        val handoff = decide(midRunPlanner, LabyrinthEntryPageState.BATTLE_FAILED, 250L)
        assertTrue(handoff is LabyrinthEntryActionDecision.Complete)
        assertEquals(
            LabyrinthEntryPageState.BATTLE_FAILED,
            (handoff as LabyrinthEntryActionDecision.Complete).state,
        )

        val loginPlanner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(stableFrames = 1, pageActionIntervalMillis = 1L),
        )
        assertTrue(decide(loginPlanner, LabyrinthEntryPageState.TITLE_WAITING_TAP, 0L) is LabyrinthEntryActionDecision.Execute)
        assertTrue(decide(loginPlanner, LabyrinthEntryPageState.HOME, 10L) is LabyrinthEntryActionDecision.Execute)
        assertTrue(decide(loginPlanner, LabyrinthEntryPageState.BATTLE_FAILED, 20L) is LabyrinthEntryActionDecision.Wait)
        assertTrue(decide(loginPlanner, LabyrinthEntryPageState.BATTLE_FAILED, 30L) is LabyrinthEntryActionDecision.Wait)

        val resumedPlanner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(stableFrames = 2, dawnRealmActionIntervalMillis = 1L),
        )
        assertTrue(decide(resumedPlanner, LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE, 0L) is LabyrinthEntryActionDecision.Wait)
        assertTrue(decide(resumedPlanner, LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE, 10L) is LabyrinthEntryActionDecision.Execute)
        assertTrue(decide(resumedPlanner, LabyrinthEntryPageState.BATTLE_FAILED, 20L) is LabyrinthEntryActionDecision.Wait)
        assertTrue(decide(resumedPlanner, LabyrinthEntryPageState.BATTLE_FAILED, 30L) is LabyrinthEntryActionDecision.Complete)
    }

    @Test
    fun `unstable home flash does not disarm pre announcement clicks and single unknown flicker spends no click`() {
        val defaultConfig = LabyrinthEntryActionPlannerConfig()
        assertTrue(
            "default pre-announcement click budget should cover full preAnnouncementTimeoutMillis",
            defaultConfig.maxPreAnnouncementClicks.toLong() * defaultConfig.preAnnouncementClickIntervalMillis >=
                defaultConfig.preAnnouncementTimeoutMillis,
        )

        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 2,
                pageActionIntervalMillis = 1L,
                preAnnouncementClickIntervalMillis = 1L,
                maxPreAnnouncementClicks = 2,
            ),
        )
        planner.start(0L)

        assertTrue(decide(planner, LabyrinthEntryPageState.TITLE_WAITING_TAP, 0L) is LabyrinthEntryActionDecision.Wait)
        assertTrue(decide(planner, LabyrinthEntryPageState.TITLE_WAITING_TAP, 10L) is LabyrinthEntryActionDecision.Execute)

        // Single-frame HOME flash before a login overlay must not clear preAnnouncementArmed.
        assertTrue(decide(planner, LabyrinthEntryPageState.HOME, 20L) is LabyrinthEntryActionDecision.Wait)
        // Single-frame UNKNOWN dips interleaved with loading must not burn clicks.
        assertTrue(decide(planner, LabyrinthEntryPageState.UNKNOWN, 30L) is LabyrinthEntryActionDecision.Wait)
        assertTrue(decide(planner, LabyrinthEntryPageState.GAME_LOADING_PROGRESS, 40L) is LabyrinthEntryActionDecision.Wait)
        assertTrue(decide(planner, LabyrinthEntryPageState.UNKNOWN, 50L) is LabyrinthEntryActionDecision.Wait)

        // Two consecutive UNKNOWN frames consume the first pre-announcement click.
        val firstPreClick = decide(planner, LabyrinthEntryPageState.UNKNOWN, 60L)
        assertTrue(firstPreClick is LabyrinthEntryActionDecision.Execute)
        assertEquals(
            LabyrinthEntryActionKind.PRE_ANNOUNCEMENT_CONTINUE,
            (firstPreClick as LabyrinthEntryActionDecision.Execute).kind,
        )

        // Stable HOME_ANNOUNCEMENT disarms pre-announcement clicks again.
        assertTrue(decide(planner, LabyrinthEntryPageState.HOME_ANNOUNCEMENT, 70L) is LabyrinthEntryActionDecision.Wait)
        assertTrue(decide(planner, LabyrinthEntryPageState.HOME_ANNOUNCEMENT, 80L) is LabyrinthEntryActionDecision.Execute)
        assertTrue(decide(planner, LabyrinthEntryPageState.UNKNOWN, 90L) is LabyrinthEntryActionDecision.Wait)
        assertTrue(decide(planner, LabyrinthEntryPageState.UNKNOWN, 100L) is LabyrinthEntryActionDecision.Wait)
    }

    @Test
    fun `daily reset multi-announcement stack closes up to configured announcement limit`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                pageActionIntervalMillis = 1L,
                maxPageActionAttempts = 3,
            ),
        )
        planner.start(0L)

        repeat(8) { index ->
            val decision = decide(planner, LabyrinthEntryPageState.HOME_ANNOUNCEMENT, index.toLong())
            assertTrue("announcement #$index should close", decision is LabyrinthEntryActionDecision.Execute)
            assertEquals(
                LabyrinthEntryActionKind.CLOSE_ANNOUNCEMENT,
                (decision as LabyrinthEntryActionDecision.Execute).kind,
            )
        }
        val stop = decide(planner, LabyrinthEntryPageState.HOME_ANNOUNCEMENT, 10L)
        assertTrue(stop is LabyrinthEntryActionDecision.Stop)
    }

    @Test
    fun `reentry planner never taps fresh start on idle dawn home while still resuming active run`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(stableFrames = 2, dawnRealmActionIntervalMillis = 1L),
        )
        planner.setAllowFreshDawnStart(false)
        planner.start(0L)

        assertTrue(decide(planner, LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE, 0L) is LabyrinthEntryActionDecision.Wait)
        val idleDecision = decide(planner, LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE, 10L)
        assertTrue(idleDecision is LabyrinthEntryActionDecision.Complete)
        assertEquals(
            LabyrinthEntryPageState.DAWN_REALM_HOME_IDLE,
            (idleDecision as LabyrinthEntryActionDecision.Complete).state,
        )

        planner.start(100L)
        assertTrue(decide(planner, LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE, 100L) is LabyrinthEntryActionDecision.Wait)
        val activeDecision = decide(planner, LabyrinthEntryPageState.DAWN_REALM_HOME_ACTIVE, 110L)
        assertTrue(activeDecision is LabyrinthEntryActionDecision.Execute)
        assertEquals(
            LabyrinthEntryActionKind.RESUME_DAWN_REALM,
            (activeDecision as LabyrinthEntryActionDecision.Execute).kind,
        )
    }

    @Test
    fun `download prompt selects no-voice first, rejects stale OCR, then clicks secondary confirm`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                entryRedundancyActionIntervalMillis = 100L,
            ),
        )
        planner.start(0L)
        val downloadPrompt = LabyrinthEntryRedundancyObservation(
            kind = LabyrinthEntryRedundancyKind.DOWNLOAD_PROMPT,
            label = "数据下载弹窗：优先选择「无语音」",
            targetRect = EntryPixelRect(1100, 520, 180, 60),
            targetText = "无语音",
            secondaryTargetRect = EntryPixelRect(1060, 710, 250, 70),
            secondaryTargetText = "确认",
            signature = "download:无语音:确认",
            capturedAtMillis = 1_000L,
            evidenceId = 1L,
        )

        val first = planner.decide(
            state = LabyrinthEntryPageState.UNKNOWN,
            frameWidth = 1920,
            frameHeight = 1080,
            nowMillis = 1_000L,
            entryRedundancy = downloadPrompt,
        ) as LabyrinthEntryActionDecision.Execute
        assertEquals(LabyrinthEntryActionKind.CONFIRM_DATA_DOWNLOAD, first.kind)
        assertEquals(AutomationAction.Tap(ScreenPoint(1190f, 550f)), first.action)

        // Same stale evidenceId must not fire a second click.
        val stale = planner.decide(
            state = LabyrinthEntryPageState.UNKNOWN,
            frameWidth = 1920,
            frameHeight = 1080,
            nowMillis = 1_200L,
            entryRedundancy = downloadPrompt,
        )
        assertTrue(stale is LabyrinthEntryActionDecision.Wait)

        // Fresh OCR with same dialog signature now advances to secondary confirm button.
        val second = planner.decide(
            state = LabyrinthEntryPageState.UNKNOWN,
            frameWidth = 1920,
            frameHeight = 1080,
            nowMillis = 1_600L,
            entryRedundancy = downloadPrompt.copy(capturedAtMillis = 1_500L, evidenceId = 2L),
        ) as LabyrinthEntryActionDecision.Execute
        assertEquals(LabyrinthEntryActionKind.CONFIRM_DATA_DOWNLOAD, second.kind)
        assertEquals(AutomationAction.Tap(ScreenPoint(1185f, 745f)), second.action)
    }

    @Test
    fun `active download pauses total entry timeout while progressing and stops on stall or ceiling`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                pageActionIntervalMillis = 1L,
                preAnnouncementTimeoutMillis = 10_000L,
                preAnnouncementLoadingTimeoutMillis = 20_000L,
                characterAcquisitionTimeoutMillis = 10_000L,
                totalTimeoutMillis = 30_000L,
                downloadStallTimeoutMillis = 25_000L,
                maxDownloadTotalMillis = 90_000L,
            ),
        )
        planner.start(0L)
        assertTrue(decide(planner, LabyrinthEntryPageState.TITLE_WAITING_TAP, 1_000L) is LabyrinthEntryActionDecision.Execute)

        // 70 seconds of active downloading exceeds the 30s totalTimeoutMillis, yet succeeds while progress moves.
        val progressTimes = listOf(10_000L to "10%", 30_000L to "35%", 50_000L to "65%", 70_000L to "95%", 80_000L to "99%")
        for ((now, pct) in progressTimes) {
            val wait = planner.decide(
                state = LabyrinthEntryPageState.GAME_LOADING_PROGRESS,
                frameWidth = 1920,
                frameHeight = 1080,
                nowMillis = now,
                entryRedundancy = LabyrinthEntryRedundancyObservation(
                    kind = LabyrinthEntryRedundancyKind.DOWNLOAD_IN_PROGRESS,
                    label = "正在下载游戏数据（$pct）",
                    progressText = pct,
                    capturedAtMillis = now,
                    evidenceId = now,
                ),
            )
            assertTrue("expected Wait at $now ($pct), got $wait", wait is LabyrinthEntryActionDecision.Wait)
            assertTrue(planner.isDownloadInProgress())
        }

        // Download finishes at t=81s -> HOME still proceeds because download time was excluded!
        val home = decide(planner, LabyrinthEntryPageState.HOME, 81_000L)
        assertFalse(planner.isDownloadInProgress())
        assertTrue(home is LabyrinthEntryActionDecision.Execute)
        assertEquals(LabyrinthEntryActionKind.OPEN_ADVENTURE, (home as LabyrinthEntryActionDecision.Execute).kind)

        // Separate run: stalled download stops when downloadStallTimeoutMillis expires.
        planner.start(0L)
        val stalled = LabyrinthEntryRedundancyObservation(
            kind = LabyrinthEntryRedundancyKind.DOWNLOAD_IN_PROGRESS,
            label = "正在下载游戏数据（12%）",
            progressText = "12%",
        )
        assertTrue(planner.decide(LabyrinthEntryPageState.UNKNOWN, 1920, 1080, 1_000L, entryRedundancy = stalled) is LabyrinthEntryActionDecision.Wait)
        assertTrue(planner.decide(LabyrinthEntryPageState.UNKNOWN, 1920, 1080, 20_000L, entryRedundancy = stalled) is LabyrinthEntryActionDecision.Wait)
        val stop = planner.decide(LabyrinthEntryPageState.UNKNOWN, 1920, 1080, 27_000L, entryRedundancy = stalled)
        assertTrue(stop is LabyrinthEntryActionDecision.Stop)
        assertTrue((stop as LabyrinthEntryActionDecision.Stop).reason.contains("停滞"))
    }

    @Test
    fun `delayed popups after announcement and modals over home are dismissed, then disarmed on adventure`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                pageActionIntervalMillis = 100L,
                entryRedundancyActionIntervalMillis = 100L,
                maxPageActionAttempts = 3,
            ),
        )
        planner.start(0L)
        assertTrue(decide(planner, LabyrinthEntryPageState.TITLE_WAITING_TAP, 100L) is LabyrinthEntryActionDecision.Execute)
        assertTrue(decide(planner, LabyrinthEntryPageState.HOME_ANNOUNCEMENT, 300L) is LabyrinthEntryActionDecision.Execute)

        // Even though blind preAnnouncementArmed cleared on HOME_ANNOUNCEMENT, OCR-confirmed popup still closes!
        val delayedPopup = LabyrinthEntryRedundancyObservation(
            kind = LabyrinthEntryRedundancyKind.SAFE_DIALOG_DISMISS,
            label = "主页前弹窗：点击「关闭」",
            targetRect = EntryPixelRect(820, 910, 280, 75),
            targetText = "关闭",
            capturedAtMillis = 500L,
            evidenceId = 1L,
        )
        val dismissDelayed = planner.decide(
            state = LabyrinthEntryPageState.UNKNOWN,
            frameWidth = 1920,
            frameHeight = 1080,
            nowMillis = 500L,
            entryRedundancy = delayedPopup,
        ) as LabyrinthEntryActionDecision.Execute
        assertEquals(LabyrinthEntryActionKind.DISMISS_PRE_HOME_DIALOG, dismissDelayed.kind)

        // On HOME, 1st attempt clicks Adventure normally (OCR not yet eligible).
        assertFalse(planner.isEntryRedundancyOcrEligible(LabyrinthEntryPageState.HOME, 700L))
        val homeTap = decide(planner, LabyrinthEntryPageState.HOME, 700L) as LabyrinthEntryActionDecision.Execute
        assertEquals(LabyrinthEntryActionKind.OPEN_ADVENTURE, homeTap.kind)

        // If HOME stayed on screen (attemptsForState >= 1), OCR becomes eligible and dismisses a modal over HOME.
        assertTrue(planner.isEntryRedundancyOcrEligible(LabyrinthEntryPageState.HOME, 900L))
        val modalOverHome = delayedPopup.copy(capturedAtMillis = 900L, evidenceId = 2L)
        val dismissModal = planner.decide(
            state = LabyrinthEntryPageState.HOME,
            frameWidth = 1920,
            frameHeight = 1080,
            nowMillis = 900L,
            entryRedundancy = modalOverHome,
        ) as LabyrinthEntryActionDecision.Execute
        assertEquals(LabyrinthEntryActionKind.DISMISS_PRE_HOME_DIALOG, dismissModal.kind)

        // Reaching ADVENTURE permanently disarms entry redundancy for this session.
        val adventure = decide(planner, LabyrinthEntryPageState.ADVENTURE, 1_100L)
        assertTrue(adventure is LabyrinthEntryActionDecision.Execute)
        assertFalse(planner.isEntryRedundancyActive())
        assertFalse(planner.isEntryRedundancyOcrEligible(LabyrinthEntryPageState.UNKNOWN, 1_200L))
        val ignoredAfterDisarm = planner.decide(
            state = LabyrinthEntryPageState.UNKNOWN,
            frameWidth = 1920,
            frameHeight = 1080,
            nowMillis = 1_300L,
            entryRedundancy = delayedPopup.copy(capturedAtMillis = 1_300L, evidenceId = 3L),
        )
        assertTrue(ignoredAfterDisarm is LabyrinthEntryActionDecision.Wait)
    }

    @Test
    fun `ghost button circuit breaker suppresses unresponsive target and dangerous screen never clicks`() {
        val planner = LabyrinthEntryActionPlanner(
            LabyrinthEntryActionPlannerConfig(
                stableFrames = 1,
                pageActionIntervalMillis = 100L,
                entryRedundancyActionIntervalMillis = 100L,
                maxSameRedundancyTargetAttempts = 2,
            ),
        )
        planner.start(0L)
        assertTrue(decide(planner, LabyrinthEntryPageState.TITLE_WAITING_TAP, 100L) is LabyrinthEntryActionDecision.Execute)
        // Stabilize HOME_ANNOUNCEMENT so blind pre-announcement fallback is disarmed, isolating circuit breaker.
        assertTrue(decide(planner, LabyrinthEntryPageState.HOME_ANNOUNCEMENT, 300L) is LabyrinthEntryActionDecision.Execute)

        val ghost = LabyrinthEntryRedundancyObservation(
            kind = LabyrinthEntryRedundancyKind.SAFE_DIALOG_DISMISS,
            label = "主页前弹窗：点击「关闭」",
            targetRect = EntryPixelRect(820, 910, 280, 75),
            targetText = "关闭",
        )
        assertTrue(planner.decide(LabyrinthEntryPageState.UNKNOWN, 1920, 1080, 500L, entryRedundancy = ghost.copy(evidenceId = 1L)) is LabyrinthEntryActionDecision.Execute)
        assertTrue(planner.decide(LabyrinthEntryPageState.UNKNOWN, 1920, 1080, 700L, entryRedundancy = ghost.copy(evidenceId = 2L)) is LabyrinthEntryActionDecision.Execute)
        // 3rd sight of same unresponsive button is suppressed.
        val suppressed = planner.decide(LabyrinthEntryPageState.UNKNOWN, 1920, 1080, 900L, entryRedundancy = ghost.copy(evidenceId = 3L))
        assertTrue(suppressed is LabyrinthEntryActionDecision.Wait)

        // Dangerous screen always waits without clicking.
        val dangerous = LabyrinthEntryRedundancyObservation(
            kind = LabyrinthEntryRedundancyKind.BLOCKED_DANGEROUS,
            label = "检测到需人工确认界面（撤退）",
            evidenceId = 4L,
        )
        val blocked = planner.decide(LabyrinthEntryPageState.UNKNOWN, 1920, 1080, 1_100L, entryRedundancy = dangerous)
        assertTrue(blocked is LabyrinthEntryActionDecision.Wait)
        assertTrue((blocked as LabyrinthEntryActionDecision.Wait).reason.contains("撤退"))
    }

    @Test
    fun `manual verification intercepts both unknown fallback and the first announcement click`() {
        val planner = LabyrinthEntryActionPlanner(LabyrinthEntryActionPlannerConfig(stableFrames = 1))
        planner.start(0L)
        assertTrue(decide(planner, LabyrinthEntryPageState.TITLE_WAITING_TAP, 100L) is LabyrinthEntryActionDecision.Execute)
        val prompt = LabyrinthEntryRedundancyObservation(
            kind = LabyrinthEntryRedundancyKind.MANUAL_VERIFICATION,
            label = "检测到登录验证界面",
        )
        for (page in listOf(LabyrinthEntryPageState.UNKNOWN, LabyrinthEntryPageState.HOME_ANNOUNCEMENT)) {
            assertTrue(planner.decide(page, 1920, 1080, 5_000L, entryRedundancy = prompt) is LabyrinthEntryActionDecision.Wait)
        }
    }

    private fun decide(
        planner: LabyrinthEntryActionPlanner,
        state: LabyrinthEntryPageState,
        nowMillis: Long,
        anchorScores: LabyrinthAnchorScores? = null,
    ): LabyrinthEntryActionDecision = planner.decide(state, 1920, 1080, nowMillis, anchorScores)

    private fun scores(vararg values: Pair<String, Double>): LabyrinthAnchorScores =
        LabyrinthAnchorScores(values.toMap())
}

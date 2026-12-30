package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.automation.AutomationBackendResult
import com.landosol.toolbox.automation.AutomationSessionId
import com.landosol.toolbox.automation.AutomationSessionManager
import com.landosol.toolbox.automation.SessionBoundActionExecutor
import com.landosol.toolbox.automation.GAME_NOT_FOREGROUND_REASON
import com.landosol.toolbox.automation.capture.CapturedFrame
import com.landosol.toolbox.labyrinth.batch.LabyrinthRunTerminalEvent
import com.landosol.toolbox.labyrinth.node.NodeTemplateSet
import com.landosol.toolbox.labyrinth.vision.EntryAnchorId
import com.landosol.toolbox.labyrinth.vision.EntryAnchorMatch
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthAnchorScores
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleCharacterMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleElementFilter
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleFilterObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleScrollbarObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleTeamObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthBattleTeamRecognitionState
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryFrameResult
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.labyrinth.vision.LabyrinthSpecialEquipmentObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthSpecialEquipmentStage
import com.landosol.toolbox.vision.NativeBitmap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 两条「编组页动作」缺陷的会话级回归：动作节流在**两个流程之间**共享，被吞掉的「战斗开始」必须可回收、
 * 可重试且**有界**。
 *
 * 用例按实机事故的帧序喂帧（特别装备「取消」→ 0.76 秒后的编组页「战斗开始」），并驱动
 * `processFrameResult` 用到的同一串处理器、同样的顺序：推荐 → 编组计划 → 战斗等待 → 编组页执行。
 * 断言落点是**真的有没有派发**（`frameTrace.actionLabel`），而不是「消息变了」。
 */
class LabyrinthBattleTeamActionRecoveryTest {
    // 与标定一致的几何：只用来给出「战斗开始」按钮矩形。
    private val startButtonRect = EntryPixelRect(1565, 850, 270, 110)
    private val entryRect = EntryPixelRect(1180, 858, 97, 97)
    private val mainCancelRect = EntryPixelRect(101, 922, 387, 71)
    private val equipConfirmRect = EntryPixelRect(1428, 917, 396, 81)
    private val mainAutoRect = EntryPixelRect(995, 922, 387, 71)

    private val roleIds = (1..5).map { "r$it" }

    @Test
    fun `effective roster swipe permits one verified character detail close only`() = runBlocking {
        val actions = AtomicInteger()
        withSession(specialEquipment = false, runId = "roster-swipe", backend = {
            actions.incrementAndGet()
            AutomationBackendResult.Completed
        }) { session, _ ->
            set(session, "combatContext", LabyrinthCombatContext(LabyrinthCombatKind.EX))
            val button = EntryPixelRect(745, 910, 430, 110)
            val unknown = nonEditorFrame(LabyrinthEntryPageState.UNKNOWN, mapOf(
                EntryAnchorId.RUN_CLEAR_CHEST_CONFIRM_BUTTON to EntryAnchorMatch(0.999, button),
            ))
            val detail = unknown.copy(characterDetailConfirmRect = button)
            // A manually opened detail has no preceding swipe.
            assertNull(feedRecognizedFrame(session, detail, 500L))
            assertNull(feedRecognizedFrame(session, detail, 1_000L))
            val frame = teamFrame()
            val team = requireNotNull(frame.battleTeamSelection)
            val effective = frame.copy(battleTeamSelection = team.copy(
                currentFilter = LabyrinthBattleElementFilter.EFFECTIVE_EFFECT,
                scrollbar = team.scrollbar.copy(visible = true, canScroll = true,
                    thumbRect = EntryPixelRect(1825, 235, 28, 180)),
            ))
            assertNull(feedRecognizedFrame(session, effective, 1_500L))
            assertNotNull(feedRecognizedFrame(session, effective, 2_000L))
            awaitActions(session)
            assertEquals(1, actions.get())
            assertNull(feedRecognizedFrame(session, unknown, 4_500L))
            assertNull(feedRecognizedFrame(session, unknown, 5_000L))
            assertNotNull(feedRecognizedFrame(session, detail, 5_500L))
            awaitActions(session)
            assertNull(feedRecognizedFrame(session, detail, 7_500L))
            assertEquals(2, actions.get())
        }
    }

    @Test
    fun `ignored character taps switch to a replacement after three attempts despite viewport revisions`() = runBlocking {
        withSession(specialEquipment = false, roleCount = 6) { session, _ ->
            val frame = teamFrame()
            val observation = requireNotNull(frame.battleTeamSelection)
            val original = observation.selectedCharacters.last()
            val visible = original.copy(slotId = "available_row_2_1", selected = false)
            val replacement = visible.copy(slotId = "available_row_2_2", characterId = "r6", displayName = "角色6")
            fun frameAt(revision: Long) = frame.copy(battleTeamSelection = observation.copy(
                selectedCharacters = observation.selectedCharacters.dropLast(1),
                visibleCharacters = listOf(visible, replacement),
                viewportRevision = revision,
            ))

            for (attempt in 0L..2L) {
                val at = 1_000L + attempt * 5_000L
                assertEquals("加入编组：角色5", feedFrame(session, frameAt(2 * attempt), at))
                awaitActions(session)
                assertNull(feedFrame(session, frameAt(2 * attempt + 1), at + 1_000L))
            }
            assertNull(feedFrame(session, frameAt(6), 16_000L))
            assertTrue(session.state.value.message.orEmpty().contains("连续3次"))
            assertEquals("加入编组：角色6", feedFrame(session, frameAt(7), 17_000L))
            awaitActions(session)
        }
    }

    @Test
    fun `correcting same element misclicks preserves three attempt and editor timeout limits`() = runBlocking {
        withSession(specialEquipment = false, roleCount = 7) { session, _ ->
            val frame = teamFrame()
            val observation = requireNotNull(frame.battleTeamSelection)
            val selected = observation.selectedCharacters.dropLast(1)
            val original = observation.selectedCharacters.last().copy(
                slotId = "available_row_2_1", selected = false,
            )
            val replacement = original.copy(slotId = "available_row_2_2", characterId = "r6", displayName = "角色6")
            val wrong = observation.selectedCharacters.last().copy(characterId = "r7", displayName = "角色7")
            fun frameWith(members: List<LabyrinthBattleCharacterMatch>) = frame.copy(
                battleTeamSelection = observation.copy(
                    selectedCharacters = members,
                    visibleCharacters = listOf(original, replacement),
                ),
            )
            val empty = frameWith(selected)
            val wrongSelected = frameWith(selected + wrong)

            for (at in listOf(1_000L, 55_000L)) {
                assertEquals("加入编组：角色5", feedFrame(session, empty, at))
                awaitActions(session)
                assertNull(feedFrame(session, wrongSelected, at + 1_000L))
                assertEquals("取消编组：角色7", feedFrame(session, wrongSelected, at + 4_000L))
                awaitActions(session)

                // Losing another member still leaves the removal target in the selected strip.
                assertNull(feedFrame(session, frameWith(selected.dropLast(1) + wrong), at + 4_050L))
                assertNotNull(field(session, "pendingBattleCharacterToggle").get(session))
                assertNull(feedFrame(session, empty, at + 4_100L))
                assertNull(field(session, "pendingBattleCharacterToggle").get(session))
            }

            assertEquals("加入编组：角色5", feedFrame(session, empty, 110_000L))
            awaitActions(session)
            assertNull(feedFrame(session, wrongSelected, 111_000L))
            assertNull(feedFrame(session, wrongSelected, 114_000L))
            assertTrue(session.state.value.message.orEmpty().contains("连续3次"))
            assertEquals("取消编组：角色7", feedFrame(session, wrongSelected, 115_000L))
            awaitActions(session)
            assertNull(feedFrame(session, empty, 115_100L))
            assertEquals("加入编组：角色6", feedFrame(session, empty, 117_000L))
            awaitActions(session)
            assertNull(feedFrame(session, empty, 121_000L))
            assertTrue(session.state.value.running && session.state.value.paused)
            assertTrue(session.state.value.message.orEmpty().contains("120秒没有确认成员变化或切队"))
        }
    }

    @Test
    fun `slow character tap waits four seconds from completion and ignores older frames`() = runBlocking {
        val firstTouchBegan = CompletableDeferred<Unit>()
        val firstTouch = CompletableDeferred<AutomationBackendResult>()
        val taps = AtomicInteger()
        withSession(specialEquipment = false, backend = {
            if (taps.incrementAndGet() == 1) {
                firstTouchBegan.complete(Unit)
                firstTouch.await()
            } else {
                AutomationBackendResult.Completed
            }
        }) { session, _ ->
            val selectedFrame = teamFrame()
            val observation = requireNotNull(selectedFrame.battleTeamSelection)
            val original = observation.selectedCharacters.last().copy(slotId = "available_row_2_1", selected = false)
            val empty = selectedFrame.copy(battleTeamSelection = observation.copy(
                selectedCharacters = observation.selectedCharacters.dropLast(1),
                visibleCharacters = listOf(original),
            ))
            assertEquals("加入编组：角色5", feedFrame(session, empty, 1_000L))
            withTimeout(5_000L) { firstTouchBegan.await() }
            frameClock(6_000L)
            firstTouch.complete(AutomationBackendResult.Completed)
            awaitActions(session)

            assertNull(feedFrame(session, selectedFrame, 5_999L, clockAt = 6_100L))
            assertNull(feedFrame(session, selectedFrame, 6_000L, clockAt = 6_100L))
            assertNull(feedFrame(session, empty, 6_100L))
            assertNull(feedFrame(session, empty, 9_999L))
            assertEquals(1, taps.get())
            assertEquals("加入编组：角色5", feedFrame(session, empty, 10_000L))
            awaitActions(session)
            assertEquals(2, taps.get())

            assertNull(feedFrame(session, selectedFrame, 10_100L))
            assertNull(field(session, "pendingBattleCharacterToggle").get(session))
        }
    }

    @Test
    fun `editor timeout excludes time spent waiting for game foreground`() = runBlocking {
        val foreground = AtomicBoolean(true)
        withSession(specialEquipment = false, foreground = foreground) { session, _ ->
            val frame = teamFrame().copy(anchorMatches = emptyMap(), battleTeamSelection = null)
            suspend fun feed(at: Long, clockAt: Long = at) {
                frameClock(clockAt)
                val capture = CapturedFrame(NativeBitmap.create(1920, 1080), at)
                val processor: (CapturedFrame) -> LabyrinthEntryFrameResult = { frame }
                suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                    invoke(session, "onFrame", sessionIdHolder, processor, capture, continuation)
                }
            }

            feed(700L)
            feed(1_000L)
            assertEquals(1_000L, field(session, "battleTeamPageStallSince").getLong(session))
            foreground.set(false)
            feed(6_000L)
            feed(130_900L)
            assertTrue(session.state.value.message.orEmpty().contains("等待游戏切到前台"))

            foreground.set(true)
            val processed = session.state.value.frameCount
            feed(6_000L, clockAt = 131_000L)
            assertEquals(processed, session.state.value.frameCount)
            feed(131_000L)
            assertTrue(session.state.value.running)
            feed(245_999L)
            assertTrue(session.state.value.running)
            feed(246_000L)
            assertTrue(session.state.value.running && session.state.value.paused)
            assertTrue(session.state.value.message.orEmpty().contains("120秒没有确认成员变化或切队"))
        }
    }

    @Test
    fun `changing viewport and repeated filter clicks cannot extend the editor progress timeout`() = runBlocking {
        withSession(specialEquipment = false) { session, _ ->
            val frame = teamFrame()
            val observation = requireNotNull(frame.battleTeamSelection)
            fun frameAt(revision: Long) = frame.copy(battleTeamSelection = observation.copy(
                selectedCharacters = observation.selectedCharacters.dropLast(1),
                currentFilter = LabyrinthBattleElementFilter.WATER,
                filters = listOf(LabyrinthBattleFilterObservation(
                    LabyrinthBattleElementFilter.LIGHT, EntryPixelRect(658, 140, 146, 80), 0.0, false,
                )),
                viewportRevision = revision,
            ))

            assertEquals("切换编组筛选：光", feedFrame(session, frameAt(1), 1_000L))
            awaitActions(session)
            assertEquals("切换编组筛选：光", feedFrame(session, frameAt(2), 119_000L))
            awaitActions(session)
            assertNull(feedFrame(session, frameAt(3), 121_000L))
            assertTrue(session.state.value.running && session.state.value.paused)
            assertTrue(session.state.value.message.orEmpty().contains("120秒没有确认成员变化或切队"))
        }
    }

    // ---- 共享动作节流：间隔之内的「战斗开始」必须被挡住 ----

    @Test
    fun `the start tap just inside the shared interval after the equipment cancel is withheld`() =
        runBlocking {
            withSession { session, _ ->
                assertEquals(
                    "特别装备：点击入口「特别装备」",
                    feedFrame(session, teamFrame(specialEquipment = teamPageObservation()), 1_000L),
                )
                awaitActions(session)
                // 入口已点、弹窗1/弹窗2 已走完，停在「回到弹窗1 判装备确定两态」这一步。
                setFlowStage(session, LabyrinthSpecialEquipmentFlowStage.AWAIT_SECOND_MAIN_DIALOG)

                // 弹窗1 上「装备确定」连续两帧不可点击 ⇒ 点左下白色「取消」：实机事故里被插队的就是这一步。
                val dialogFrame = dialogFrame()
                assertNull(feedFrame(session, dialogFrame, 2_300L))
                awaitActions(session)
                assertEquals(
                    "特别装备：点击「取消」",
                    feedFrame(session, dialogFrame, 3_600L),
                )
                awaitActions(session)
                assertEquals(3_600L, lastSessionActionAt(session))

                // 间隔还没走完的那一帧：编组页已经干净，开战路径就想点「战斗开始」。
                val cleanFrame = teamFrame()
                assertNull(
                    "间隔之内的开战点击就是被游戏吞掉的那一下，不得派发",
                    feedFrame(
                        session,
                        cleanFrame,
                        3_600L + BATTLE_TEAM_ACTION_INTERVAL_MILLIS - 440L,
                    ),
                )
                // 没有点击 = 会话级节流戳没有前进（编组执行步本身在这一帧已经被选中，所以只能看点击）。
                assertEquals(3_600L, lastSessionActionAt(session))
                // 弹窗关闭后的第一帧已经让给关闭动画（结算标记被消费），所以下一帧只剩节流在挡。
                assertTrue(
                    "the modal-close settle must already be consumed",
                    !modalCloseSettlePending(session),
                )

                // 间隔之内：仍然不得派发——这一条只可能是共享时间戳挡住的。
                assertNull(
                    "间隔未到，必须继续等",
                    feedFrame(
                        session,
                        cleanFrame,
                        3_600L + BATTLE_TEAM_ACTION_INTERVAL_MILLIS - 200L,
                    ),
                )
                assertEquals(3_600L, lastSessionActionAt(session))

                // 超过间隔：放行，且派发的正是同一条「战斗开始」。
                assertEquals(
                    "编组完成，开始战斗",
                    feedFrame(
                        session,
                        cleanFrame,
                        3_600L + BATTLE_TEAM_ACTION_INTERVAL_MILLIS + 100L,
                    ),
                )
                assertEquals("start:${roleIds.joinToString(",")}", lastExecutionKey(session))
                awaitActions(session)

                // 这一下如果也被游戏吞掉（画面一直停在编组页），本次提交必须被释放并允许重发——
                // 与「特别装备关闭」的编组路径共用同一处回收。
                var now = 3_600L + BATTLE_TEAM_ACTION_INTERVAL_MILLIS + 100L
                repeat(9) {
                    now += 600L
                    feedFrame(session, cleanFrame, now)
                }
                assertTrue(
                    "the swallowed start must be released and retried",
                    unconfirmedAttempts(session) >= 1,
                )
            }
        }

    @Test
    fun `the first frame after the equipment dialog closes never dispatches the start even past the interval`() =
        runBlocking {
            withSession { session, _ ->
                assertEquals(
                    "特别装备：点击入口「特别装备」",
                    feedFrame(session, teamFrame(specialEquipment = teamPageObservation()), 1_000L),
                )
                awaitActions(session)
                setFlowStage(session, LabyrinthSpecialEquipmentFlowStage.AWAIT_SECOND_MAIN_DIALOG)

                val dialogFrame = dialogFrame()
                assertNull(feedFrame(session, dialogFrame, 2_300L))
                awaitActions(session)
                assertEquals("特别装备：点击「取消」", feedFrame(session, dialogFrame, 3_500L))
                awaitActions(session)

                // 弹窗刚关的这一帧距离点击已经远超过间隔：唯一还挡着开战的就是「关闭后的第一帧
                // 让给关闭动画」这条规则，所以这是能失败的真断言。
                val cleanFrame = teamFrame()
                assertNull(
                    "the frame right after the modal closes must not click into the close animation",
                    feedFrame(session, cleanFrame, 4_900L),
                )
                assertEquals(3_500L, lastSessionActionAt(session))
                assertTrue(!modalCloseSettlePending(session))

                // 下一帧照旧放行既有编组/开战路径。
                assertEquals("编组完成，开始战斗", feedFrame(session, cleanFrame, 5_500L))
            }
        }

    // ---- 被吞掉的开战：释放提交、重建计划、可重试且有界 ----

    @Test
    fun `a swallowed start releases its commit rebuilds the plan and is retried within bounds`() = runBlocking {
        // 关闭特别装备：走的就是既有编组/开战路径本身，本用例只钉「被吞掉的开战」这一件事。
        withSession(specialEquipment = false) { session, _ ->
            val frame = teamFrame()
            val ids = roleIds.toSet()
            val signature = labyrinthBattleTeamSignature(roleIds)

            // 计划就位 ⇒ 派发「战斗开始」，提交这一队并记下「还没被画面确认」。
            assertEquals("编组完成，开始战斗", feedFrame(session, frame, 1_000L))
            awaitActions(session)
            assertEquals(ids, committedIds(session))
            assertEquals(setOf(signature), currentSignatures(session))
            assertNotNull(pendingBattleTeamAction(session))
            val recommendation = requireNotNull(session.state.value.battleTeamRecommendation)
            val plan = requireNotNull(session.state.value.battleTeamSelectionPlan)

            // 画面一直停在编组页：已提交的角色仍留在原推荐和计划中，直到开战确认超时。
            for (now in listOf(1_700L, 2_400L, 3_100L, 3_900L)) {
                assertNull(feedFrame(session, frame, now))
                assertEquals("the commit must survive the ACK window", ids, committedIds(session))
                assertEquals(recommendation, session.state.value.battleTeamRecommendation)
                assertEquals(plan, session.state.value.battleTeamSelectionPlan)
                assertNull(session.state.value.battleTeamRecommendationUnavailableReason)
            }

            // 动作确认上限（4s）之前不得释放。
            assertNull(feedFrame(session, frame, 4_700L))
            assertEquals(ids, committedIds(session))

            // 超过上限 ⇒ 释放本次提交（角色 + 队伍签名）、重置战斗等待与编组执行跟踪、丢掉推荐缓存。
            assertNull(feedFrame(session, frame, 5_300L))
            assertTrue("committed ids must be released", committedIds(session).isEmpty())
            assertTrue("team signatures must be released with them", currentSignatures(session).isEmpty())
            assertNull(pendingBattleTeamAction(session))
            assertNull(lastBattleTeamRecommendationKey(session))
            assertNull(session.state.value.battleTeamRecommendation)
            assertNull(session.state.value.battleTeamRecommendationUnavailableReason)
            assertNull(session.state.value.battleTeamSelectionPlan)
            assertNull("battle wait must be reset", battleWaitStarted(session))

            // 下一帧：计划重建成功，同一条「战斗开始」可以再次派发。
            assertEquals("编组完成，开始战斗", feedFrame(session, frame, 5_900L))
            awaitActions(session)
            assertEquals(ids, committedIds(session))

            // 重复被吞不会无限重试：每一次都重新规划后重发，超过既有上限就停机并保留诊断。
            // 帧预算 200 帧（约 120 秒）；停机申请走动作协程，所以每帧等动作落定再喂下一帧。
            var dispatches = 1
            var now = 5_900L
            var frames = 0
            while (frames < 200 && session.state.value.status != LabyrinthEntryRecognitionStatus.STOPPED) {
                frames++
                now += 600L
                if (feedFrame(session, frame, now) == "编组完成，开始战斗") dispatches++
                awaitActions(session)
            }
            assertTrue("the swallowed start must be retried, not parked: dispatches=$dispatches", dispatches >= 3)
            assertTrue("the run must stop within the fed frames: frames=$frames", frames < 200)
            assertTrue("status=${session.state.value.status}", awaitStopped(session))
            val message = session.state.value.message.orEmpty()
            assertTrue(message, message.contains("画面仍未推进"))
            assertTrue(message, message.contains("已停止并保留诊断状态"))
        }
    }

    @Test
    fun `unknown between start and the three role editor keeps a batch run alive until retry`() = runBlocking {
        val taps = AtomicInteger()
        val failedMaxRetry = AtomicBoolean()
        val rerollRequested = AtomicBoolean()
        val runId = "three-role-start-retry"
        withSession(
            specialEquipment = false,
            roleCount = 3,
            runId = runId,
            rerollRequester = {
                rerollRequested.set(true)
                true
            },
            runTerminalListener = { if (it is LabyrinthRunTerminalEvent.FailedMaxRetry) failedMaxRetry.set(true) },
            backend = {
                taps.incrementAndGet()
                AutomationBackendResult.Completed
            },
        ) { session, _ ->
            val openingIds = roleIds.take(3)
            val frame = teamFrame(selectedIds = openingIds)
            val signature = labyrinthBattleTeamSignature(openingIds)
            assertEquals(runId, session.state.value.runId)

            assertNull(feedRecognizedFrame(session, frame, 600L))
            assertEquals("编组完成，开始战斗", feedRecognizedFrame(session, frame, 1_000L))
            awaitActions(session)
            val pending = requireNotNull(pendingBattleTeamAction(session))
            assertEquals(openingIds.toSet(), committedIds(session))
            assertEquals(1, taps.get())

            assertNull(feedRecognizedFrame(session, nonEditorFrame(LabyrinthEntryPageState.UNKNOWN), 1_100L))
            assertSame(pending, pendingBattleTeamAction(session))
            for (now in listOf(1_200L, 1_600L, 4_300L, 4_999L)) {
                assertNull("unexpected action at $now", feedRecognizedFrame(session, frame, now))
                assertSame(pending, pendingBattleTeamAction(session))
                assertEquals(openingIds.toSet(), committedIds(session))
                assertNull(session.state.value.battleTeamRecommendationUnavailableReason)
            }
            assertEquals(1, taps.get())
            assertEquals(1_000L, requireNotNull(battleWaitStarted(session)))

            assertNull(feedRecognizedFrame(session, frame, 5_000L))
            assertNull(pendingBattleTeamAction(session))
            assertEquals(1, unconfirmedAttempts(session))
            assertTrue(committedIds(session).isEmpty())
            assertTrue(currentSignatures(session).isEmpty())
            assertNull(battleWaitStarted(session))

            assertNull(feedRecognizedFrame(session, frame, 5_300L))
            assertEquals("编组完成，开始战斗", feedRecognizedFrame(session, frame, 5_700L))
            awaitActions(session)
            assertEquals(openingIds.toSet(), committedIds(session))
            assertEquals(setOf(signature), currentSignatures(session))
            assertEquals(2, taps.get())
            assertTrue(session.state.value.running)
            assertEquals(runId, session.state.value.runId)
            assertFalse("batch must not receive a failed-run event", failedMaxRetry.get())
            assertFalse("batch must not request a reroll", rerollRequested.get())
        }
    }

    @Test
    fun `battle progress after unknown acknowledges a three role start through the result page`() = runBlocking {
        val taps = AtomicInteger()
        withSession(
            specialEquipment = false,
            roleCount = 3,
            runId = "three-role-start-confirmed",
            backend = {
                taps.incrementAndGet()
                AutomationBackendResult.Completed
            },
        ) { session, _ ->
            val openingIds = roleIds.take(3)
            val frame = teamFrame(selectedIds = openingIds)
            assertNull(feedRecognizedFrame(session, frame, 600L))
            assertEquals("编组完成，开始战斗", feedRecognizedFrame(session, frame, 1_000L))
            awaitActions(session)
            val pending = requireNotNull(pendingBattleTeamAction(session))
            assertEquals(openingIds.toSet(), committedIds(session))
            // Simulate the unconfirmed-attempt count carried over from an earlier swallowed start.
            set(session, "battleTeamActionUnconfirmedAttempts", 1)

            assertNull(feedRecognizedFrame(session, nonEditorFrame(LabyrinthEntryPageState.UNKNOWN), 1_100L))
            assertSame(pending, pendingBattleTeamAction(session))
            assertEquals(1, unconfirmedAttempts(session))

            assertNull(feedRecognizedFrame(session, nonEditorFrame(LabyrinthEntryPageState.BATTLE_IN_PROGRESS), 1_200L))
            assertNull(pendingBattleTeamAction(session))
            assertEquals(0, unconfirmedAttempts(session))
            assertEquals(1_000L, requireNotNull(battleWaitStarted(session)))
            assertEquals(openingIds.toSet(), committedIds(session))

            val result = nonEditorFrame(
                LabyrinthEntryPageState.BATTLE_RESULT,
                mapOf(
                    EntryAnchorId.BATTLE_RESULT_NEXT_BUTTON to EntryAnchorMatch(0.92, EntryPixelRect(1452, 946, 388, 92)),
                ),
            )
            assertNull(feedRecognizedFrame(session, result, 5_100L))
            awaitActions(session)
            assertNull(pendingBattleTeamAction(session))
            assertNull(battleWaitStarted(session))
            assertEquals(0, unconfirmedAttempts(session))
            assertEquals(openingIds.toSet(), committedIds(session))
            assertEquals(setOf(labyrinthBattleTeamSignature(openingIds)), currentSignatures(session))
            assertEquals(1, taps.get())
        }
    }

    @Test
    fun `swallowed start with surplus roster keeps the first team throughout the ack window`() =
        runBlocking {
            withSession(
                specialEquipment = false,
                roleCount = 10,
                vanguardIndices = setOf(1, 6),
            ) { session, _ ->
                val frame = teamFrame()
                val firstTeamIds = roleIds.toSet()

                assertEquals("编组完成，开始战斗", feedFrame(session, frame, 1_000L))
                awaitActions(session)
                assertEquals(firstTeamIds, committedIds(session))
                assertNotNull(pendingBattleTeamAction(session))

                // The 4s start ACK still owns the frame after the 3s battle-wait grace expires.
                for (now in listOf(1_700L, 3_100L, 4_300L, 4_700L)) {
                    assertNull("unexpected action at $now", feedFrame(session, frame, now))
                    awaitActions(session)
                    assertNotNull(pendingBattleTeamAction(session))
                    assertEquals(firstTeamIds, committedIds(session))
                    assertEquals(roleIds, session.state.value.battleTeamRecommendation?.members?.map { it.characterId })
                    assertEquals(roleIds, session.state.value.battleTeamSelectionPlan?.recommendedIds)
                }

                // Past 4s ACK timeout -> releases commit cleanly and retries START_BATTLE.
                assertNull(feedFrame(session, frame, 5_300L))
                assertTrue(committedIds(session).isEmpty())
                assertNull(pendingBattleTeamAction(session))

                assertEquals("编组完成，开始战斗", feedFrame(session, frame, 5_900L))
                awaitActions(session)
                assertEquals(firstTeamIds, committedIds(session))
            }
        }

    @Test
    fun `rejected start battle clears pending state and normal team memory immediately`() = runBlocking {
        var rejectStart = true
        withSession(
            specialEquipment = false,
            backend = {
                if (rejectStart) AutomationBackendResult.Rejected(GAME_NOT_FOREGROUND_REASON)
                else AutomationBackendResult.Completed
            },
        ) { session, _ ->
            val frame = teamFrame()

            assertEquals("编组完成，开始战斗", feedFrame(session, frame, 1_000L))
            awaitActions(session)

            assertNull(pendingBattleTeamAction(session))
            assertTrue(committedIds(session).isEmpty())
            assertNull(field(session, "lastNormalBattleTeamSignature").get(session))
            assertEquals(Long.MIN_VALUE, lastSessionActionAt(session))

            // Next frame retries immediately once foreground recovers (does not wait 4s ACK timeout).
            rejectStart = false
            assertEquals("编组完成，开始战斗", feedFrame(session, frame, 1_600L))
            awaitActions(session)
            assertEquals(roleIds.toSet(), committedIds(session))
        }
    }

    // ---- 会话级脚手架 ----

    private suspend fun withSession(
        specialEquipment: Boolean = true,
        roleCount: Int = 5,
        vanguardIndices: Set<Int> = setOf(1),
        foreground: AtomicBoolean? = null,
        runId: String? = null,
        rerollRequester: (suspend (Long) -> Boolean)? = null,
        runTerminalListener: (suspend (LabyrinthRunTerminalEvent) -> Unit)? = null,
        backend: suspend () -> AutomationBackendResult = { AutomationBackendResult.Completed },
        body: suspend (LabyrinthEntryRecognitionSession, AutomationSessionManager) -> Unit,
    ) {
        val manager = AutomationSessionManager()
        val profiles = (1..roleCount).associate { index ->
            val id = "r$index"
            id to role(
                id = id,
                name = "角色$index",
                position = index,
                reliableVanguard = if (index in vanguardIndices) 100.0 else 0.0,
                userScore = if (index <= 5) 80.0 else 75.0,
            )
        }
        val fakeClock = AtomicLong()
        val route = if (foreground != null || runId != null) {
            LabyrinthRouteJson(
                enterId = 1L, guildId = 8, difficulty = 2, attempt = 1, rerollUntilFound = false,
                perfectStart = false, thirdBlockChoice = "ANY", area3BossIds = emptyList(),
                area5BossIds = emptyList(), nodes = emptyList(),
            )
        } else null
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager,
            captureActive = { true },
            processorFactory = { { error("测试不投喂截图帧") } },
            actionExecutor = SessionBoundActionExecutor(manager) { backend() },
            actionsAvailable = { true },
            actionTargetReady = { foreground?.get() ?: true },
            routeLoader = route?.let { testRoute -> { testRoute } },
            routeExecutionGate = route?.let { testRoute -> { LabyrinthExecutionGateResult.Allowed(testRoute, "离线路线测试") } },
            nodeTemplateLoader = route?.let { { NodeTemplateSet(emptyMap()) } },
            clock = fakeClock::get,
            rerollRequester = rerollRequester,
            runTerminalListener = runTerminalListener,
            battleTeamRecommendationPlanner = recommendationPlanner(profiles),
            battleTeamSelectionPlanner = LabyrinthBattleTeamSelectionPlanner(
                profiles,
                minimumCharacterConfidence = 0.0,
            ),
        )
        val started = session.startAutomation(accountId = 1L, runId = runId)
        assertTrue(started.toString(), started is LabyrinthEntryRecognitionStartResult.Started)
        try {
            val sessionId = requireNotNull(manager.current()).id
            set(session, "combatContext", LabyrinthCombatContext(LabyrinthCombatKind.NORMAL))
            set(session, "entryPhaseComplete", true)
            setState(session) { state ->
                state.copy(
                    joinedCharacters = (1..roleCount).mapIndexed { index, i ->
                        LabyrinthJoinedCharacter(
                            characterId = "r$i",
                            displayName = "角色$i",
                            orderIndex = index,
                            confidence = 0.95,
                            firstSeenAt = 0L,
                            lastSeenAt = 0L,
                        )
                    },
                )
            }
            // 本次战斗勾选了「自动穿戴特别装备」：闸门必须和既有编组/开战路径同帧成立。
            if (specialEquipment) {
                set(
                    session,
                    "specialEquipmentSettings",
                    LabyrinthStrategySettings(
                        specialEquipmentMode = LabyrinthSpecialEquipmentMode.AUTO_EQUIP,
                        specialEquipmentKinds = setOf(LabyrinthCombatKind.NORMAL),
                    ),
                )
            }
            frameClock = fakeClock::set
            sessionIdHolder = sessionId
            body(session, manager)
        } finally {
            session.stop()
        }
    }

    private var frameClock: (Long) -> Unit = {}
    private var sessionIdHolder: AutomationSessionId = SESSION_ID

    private suspend fun feedRecognizedFrame(
        session: LabyrinthEntryRecognitionSession,
        result: LabyrinthEntryFrameResult,
        now: Long,
    ): String? {
        frameClock(now)
        suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
            invoke(
                session, "processFrameResult", sessionIdHolder, result,
                result.frameWidth, result.frameHeight, now, continuation,
            )
        }
        return session.state.value.frameTrace.actionLabel
    }

    /**
     * 喂一帧，按 `processFrameResult` 的顺序驱动同一串处理器，返回**这一帧**派发的动作标签。
     *
     * `frameTrace` 在真实路径里每帧重建，所以这里也每帧清一次：「这一帧有没有派发动作」才是断言目标，
     * 不能拿上一帧的标签当结果。
     */
    private fun feedFrame(
        session: LabyrinthEntryRecognitionSession,
        result: LabyrinthEntryFrameResult,
        now: Long,
        clockAt: Long = now,
    ): String? {
        frameClock(clockAt)
        setState(session) { it.copy(frameTrace = LabyrinthFrameTrace()) }
        invoke(
            session,
            "refreshBattleTeamRecommendation",
            sessionIdHolder,
            result.observation.state,
            result.battleTeamSelection,
        )
        invoke(
            session,
            "refreshBattleTeamSelectionPlan",
            sessionIdHolder,
            result.observation.state,
            result.battleTeamSelection,
        )
        val consumed = invoke(session, "handleBattleWaitFrame", sessionIdHolder, result, now) as Boolean
        if (!consumed) {
            invoke(session, "handleBattleTeamSelectionExecution", sessionIdHolder, result, 1920, 1080, now)
        }
        return session.state.value.frameTrace.actionLabel
    }

    private fun teamFrame(
        pageState: LabyrinthEntryPageState = LabyrinthEntryPageState.BATTLE_TEAM_SELECTION,
        specialEquipment: LabyrinthSpecialEquipmentObservation? = null,
        selectedIds: List<String> = roleIds,
    ): LabyrinthEntryFrameResult = LabyrinthEntryFrameResult(
        observation = LabyrinthEntryPageObservation(pageState, 1.0, emptyMap(), LabyrinthAnchorScores(emptyMap())),
        matchedFeatures = emptyList(),
        elapsedMillis = 0,
        anchorMatches = mapOf(
            EntryAnchorId.BATTLE_TEAM_START_BUTTON to EntryAnchorMatch(0.92, startButtonRect),
        ),
        battleTeamSelection = LabyrinthBattleTeamObservation(
            currentFilter = LabyrinthBattleElementFilter.ALL,
            filters = emptyList(),
            visibleCharacters = emptyList(),
            selectedCharacters = selectedIds.mapIndexed { index, id ->
                LabyrinthBattleCharacterMatch(
                    slotId = "selected_$index",
                    characterId = id,
                    displayName = "角色${index + 1}",
                    iconVariant = null,
                    confidence = 0.95,
                    screenRect = EntryPixelRect(200 + index * 310, 940, 260, 120),
                    selected = true,
                )
            },
            scrollbar = LabyrinthBattleScrollbarObservation(
                EntryPixelRect(1825, 377, 28, 349),
                null,
                false,
                false,
                0.0,
            ),
            recognitionState = LabyrinthBattleTeamRecognitionState.STABLE,
            viewportRevision = 0L,
        ),
        specialEquipment = specialEquipment,
        frameWidth = 1920,
        frameHeight = 1080,
    )

    private fun nonEditorFrame(
        pageState: LabyrinthEntryPageState,
        anchorMatches: Map<String, EntryAnchorMatch> = emptyMap(),
    ): LabyrinthEntryFrameResult = LabyrinthEntryFrameResult(
        observation = LabyrinthEntryPageObservation(
            pageState,
            if (pageState == LabyrinthEntryPageState.UNKNOWN) 0.0 else 1.0,
            emptyMap(),
            LabyrinthAnchorScores(anchorMatches.mapValues { it.value.score }),
            reason = "entry-page-untrusted".takeIf { pageState == LabyrinthEntryPageState.UNKNOWN },
        ),
        matchedFeatures = emptyList(),
        elapsedMillis = 0,
        anchorMatches = anchorMatches,
        frameWidth = 1920,
        frameHeight = 1080,
    )

    /** 弹窗1 帧：实机上弹窗压暗底层页，页面分类会落到 UNKNOWN。 */
    private fun dialogFrame(): LabyrinthEntryFrameResult =
        teamFrame(pageState = LabyrinthEntryPageState.UNKNOWN, specialEquipment = mainDialogObservation())

    private fun teamPageObservation(): LabyrinthSpecialEquipmentObservation =
        LabyrinthSpecialEquipmentObservation(
            stage = null,
            confidence = 0.90,
            entryButtonRect = entryRect,
            entryButtonScore = 0.90,
        )

    /** 「装备确定」连续两帧判定为不可点击 ⇒ 决策走 3.1，只允许点「取消」。 */
    private fun mainDialogObservation(): LabyrinthSpecialEquipmentObservation =
        LabyrinthSpecialEquipmentObservation(
            stage = LabyrinthSpecialEquipmentStage.MAIN_DIALOG,
            confidence = 1.0,
            autoButtonRect = mainAutoRect,
            confirmButtonRect = equipConfirmRect,
            cancelButtonRect = mainCancelRect,
            equipConfirmEnabled = false,
            equipConfirmLuminance = 95.5,
        )

    // ---- 观测 ----

    private fun committedIds(session: Any): Set<String> =
        (field(session, "committedBattleCharacterIds").get(session) as Set<*>).filterIsInstance<String>().toSet()

    private fun currentSignatures(session: Any): Set<String> =
        (field(session, "currentBattleTeamSignatures").get(session) as Set<*>).filterIsInstance<String>().toSet()

    private fun pendingBattleTeamAction(session: Any): Any? = field(session, "pendingBattleTeamAction").get(session)

    private fun modalCloseSettlePending(session: Any): Boolean =
        field(session, "specialEquipmentModalCloseSettlePending").get(session) as Boolean

    private fun unconfirmedAttempts(session: Any): Int =
        field(session, "battleTeamActionUnconfirmedAttempts").get(session) as Int

    private fun lastSessionActionAt(session: Any): Long =
        field(session, "lastSessionActionAt").get(session) as Long

    private fun lastBattleTeamRecommendationKey(session: Any): String? =
        field(session, "lastBattleTeamRecommendationKey").get(session) as String?

    private fun lastExecutionKey(session: Any): String? =
        field(session, "lastBattleTeamExecutionKey").get(session) as String?

    /** `startedAt` of the battle-wait policy, or null when it was reset. */
    private fun battleWaitStarted(session: Any): Long? {
        val wait = field(session, "battleWait").get(session)
        return field(wait, "startedAt").get(wait) as Long?
    }

    private suspend fun awaitActions(session: Any) {
        val inFlight = field(session, "actionInFlight").get(session) as AtomicBoolean
        withTimeout(5_000L) { while (inFlight.get()) delay(10L) }
    }

    private suspend fun awaitStopped(
        session: LabyrinthEntryRecognitionSession,
        timeoutMillis: Long = 5_000L,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (session.state.value.status == LabyrinthEntryRecognitionStatus.STOPPED) return true
            delay(10L)
        }
        return session.state.value.status == LabyrinthEntryRecognitionStatus.STOPPED
    }

    // ---- 反射脚手架 ----

    @Suppress("UNCHECKED_CAST")
    private fun setState(
        session: Any,
        update: (LabyrinthEntryRecognitionSessionState) -> LabyrinthEntryRecognitionSessionState,
    ) {
        val flow = field(session, "_state").get(session)
            as MutableStateFlow<LabyrinthEntryRecognitionSessionState>
        flow.value = update(flow.value)
    }

    private fun field(target: Any?, name: String) =
        target!!.javaClass.getDeclaredField(name).apply { isAccessible = true }

    private fun set(target: Any?, name: String, value: Any?) = field(target, name).set(target, value)

    private fun setFlowStage(session: Any, stage: LabyrinthSpecialEquipmentFlowStage) {
        set(session, "specialEquipmentFlowStage", stage)
        // 真实运行时「进入下一步」会同时盖下步进起点（两态判据的「已观察满一秒」从它算起）。
        set(session, "specialEquipmentStepStartedAt", 0L)
    }

    /**
     * 反射调用：按名字与参数个数找方法，并按目标形参类型适配（`AutomationSessionId` 是 value class，
     * 编译后既可能被拆成 `long`、方法名也可能被加后缀改写，两种形态都支持）。
     */
    private fun invoke(session: Any, name: String, vararg arguments: Any?): Any? {
        val all = session.javaClass.declaredMethods.filter { it.name.startsWith(name) }
        val method = all.firstOrNull {
            (it.name == name || it.name.startsWith("$name-")) && it.parameterCount == arguments.size
        }
        requireNotNull(method) {
            "no $name/${arguments.size} on ${session.javaClass.simpleName}; " +
                all.joinToString { "${it.name}(${it.parameterTypes.joinToString(",") { t -> t.simpleName }})" }
        }
        method.isAccessible = true
        val adapted = method.parameterTypes.mapIndexed { index, type ->
            val argument = arguments[index]
            when {
                !type.isPrimitive -> argument
                type.name == "long" -> (argument as? AutomationSessionId)?.value ?: (argument as Number).toLong()
                type.name == "int" -> (argument as Number).toInt()
                else -> argument
            }
        }.toTypedArray()
        return method.invoke(session, *adapted)
    }

    private fun recommendationPlanner(
        profiles: Map<String, LabyrinthRoleProfile>,
    ): LabyrinthBattleTeamRecommendationPlanner {
        val config = LabyrinthTeamScoringConfig(
            attributeDamageBonus = mapOf(1 to 0.0, 2 to 0.08, 3 to 0.16, 4 to 0.25, 5 to 0.75),
        )
        return LabyrinthBattleTeamRecommendationPlanner(
            profiles = profiles,
            teamPlanSearcher = LabyrinthTeamPlanSearcher(
                LabyrinthTeamOptimizer(LabyrinthTeamScorer(config)),
                LabyrinthTeamPlanSearchConfig(
                    oneTeamKillScore = 0.0,
                    mainTeamScore = 0.0,
                    cleanupTeamScore = 0.0,
                    mainPlusCleanupCombinedScore = 0.0,
                    stableTeamScore = 0.0,
                    fallbackTeamScore = 0.0,
                    threeTeamCombinedScore = 0.0,
                ),
            ),
        )
    }

    private fun role(
        id: String,
        name: String,
        position: Int,
        reliableVanguard: Double = 0.0,
        userScore: Double = 80.0,
    ) = LabyrinthRoleProfile(
        characterId = id,
        displayName = name,
        roleClass = if (reliableVanguard > 0.0) "掩护者" else "攻击者",
        attribute = LabyrinthCharacterAttribute.LIGHT,
        damageType = LabyrinthRoleDamageType.PHYSICAL,
        position = position,
        userScore = userScore,
        userRatingCount = 5,
        physicalDamagePotential = 80.0,
        magicDamagePotential = 0.0,
        functions = LabyrinthRoleFunctions(reliableVanguard = reliableVanguard),
    )

    private companion object {
        val SESSION_ID = AutomationSessionId(7L)
    }
}

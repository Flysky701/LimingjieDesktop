package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.automation.*
import com.landosol.toolbox.labyrinth.node.NodeTemplateSet
import com.landosol.toolbox.labyrinth.vision.*
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class LabyrinthRoleRewardCommitTest {
    @Test fun openingInviteCommitsAllPicksAndGuildGrantBeforeUnreadablePopup() =
        verifyOpeningReceipt(LabyrinthEntryPageState.CHARACTER_JOINED)

    @Test fun openingInviteCommitsOnStableMapWhenJoinedPopupWasMissed() =
        verifyOpeningReceipt(LabyrinthEntryPageState.NODE_SELECTION)

    private fun verifyOpeningReceipt(destination: LabyrinthEntryPageState) = runBlocking {
        val route = LabyrinthRouteJson(1, 5, 1, 1, false, false, "EITHER", emptyList(), emptyList(), emptyList(), emptyList())
        val fixture = Batch2SessionFixture(route = route)
        val store = MemoryStore(false)
        try {
            fixture.set("runStateStore", store)
            fixture.start()
            fixture.set("entryPhaseComplete", false)
            val planner = LabyrinthEntryActionPlanner(LabyrinthEntryActionPlannerConfig(stableFrames = 1))
            planner.configureOpeningRoster(5)
            fixture.set("actionPlanner", planner)
            val scores = LabyrinthAnchorScores(mapOf(EntryAnchorId.SELECTION_COUNT_COMPLETE to 0.95, EntryAnchorId.INVITE_ENABLED to 0.95))
            val sample = fixture.team(null).battleTeamSelection!!
            val picks = listOf("1091", "1171", "1011")
            picks.forEachIndexed { index, id ->
                val card = sample.selectedCharacters.first().copy(characterId = id, displayName = "角色$id")
                val opening = LabyrinthEntryFrameResult(LabyrinthEntryPageObservation(
                    LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION, 0.95, emptyMap(), scores), emptyList(), 0,
                    openingCharacterMatches = listOf(card), openingCharacterSelection = sample.copy(visibleCharacters = listOf(card)),
                    frameWidth = 1920, frameHeight = 1080)
                fixture.feed(opening, 1_000L + index * 2_000)
                fixture.awaitActions()
            }
            assertEquals(0, store.characterWrites)
            val transition = fixture.team(null, false, destination).copy(battleTeamSelection = null)
            fixture.feed(transition, 8_000L)
            if (destination == LabyrinthEntryPageState.NODE_SELECTION) {
                assertEquals(0, store.characterWrites)
                fixture.feed(transition, 9_000L)
            }
            val acquired = fixture.session.state.value.joinedCharacters
            assertEquals((picks + "1068").toSet(), acquired.map { it.characterId }.toSet())
            assertEquals(acquired, store.snapshot.joinedCharacters)
            assertEquals(acquired, fixture.get("lastKnownJoinedCharacters"))
            assertEquals(1, store.characterWrites)

            val all = acquired.map { it.characterId }.toSet()
            fixture.invoke("excludeUnfindableBattleCharacters", fixture.id, all, "全部", "全部")
            assertEquals(all, fixture.get("missingBattleRosterIds"))
            assertEquals(acquired, fixture.session.state.value.joinedCharacters)
            assertEquals(acquired, fixture.get("lastKnownJoinedCharacters"))
        } finally { fixture.close() }
    }

    @Test fun `successful choice persists before any joined page and stop clears the bypass`() =
        exercise(AutomationBackendResult.Completed, failStore = false, expectedWrites = 1, expectedBypass = true,
            rewardFrame = Batch2SessionFixture().roleFrame(listOf("1002", "1003", "1004")))

    @Test fun `rejected choice never records ownership or bypasses joined recognition`() =
        exercise(AutomationBackendResult.Rejected("test rejection"), failStore = false, expectedWrites = 0, expectedBypass = false,
            rewardFrame = Batch2SessionFixture().roleFrame(listOf("1002", "1003", "1004")))

    @Test fun `failed persistence keeps joined recognition available for recovery`() =
        exercise(AutomationBackendResult.Completed, failStore = true, expectedWrites = 1, expectedBypass = false,
            rewardFrame = Batch2SessionFixture().roleFrame(listOf("1002", "1003", "1004")))

    @Test fun `role reward commits ledger unit immediately and closing one joined popup clears bypass`() = runBlocking {
        val manager = AutomationSessionManager()
        val store = MemoryStore(fail = false)
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager, captureActive = { true },
            processorFactory = { { error("no captured frames in this action test") } },
            actionExecutor = SessionBoundActionExecutor(manager) { AutomationBackendResult.Completed },
            actionsAvailable = { true }, gameLauncher = { true }, runStateStore = store,
        )
        try {
            assertTrue(session.startAutomation() is LabyrinthEntryRecognitionStartResult.Started)
            @Suppress("UNCHECKED_CAST")
            val state = field(session, "_state").get(session) as MutableStateFlow<LabyrinthEntryRecognitionSessionState>
            val rewardFrame = Batch2SessionFixture().roleFrame(listOf("1002", "1003", "1004"))
            val rect = EntryPixelRect(100, 100, 80, 40)
            state.value = state.value.copy(
                lastResult = rewardFrame,
                roleRewardChoiceDecision = LabyrinthRoleRewardChoiceDecision.Select("1002", "千歌（礼服）", rect, emptyList()),
            )
            val dispatch = session.javaClass.declaredMethods.single {
                it.name.startsWith("dispatchPostEntryTap-") && it.parameterCount == 12 && !it.name.endsWith("\$default")
            }.apply { isAccessible = true }
            val inFlight = field(session, "actionInFlight").get(session) as AtomicBoolean

            dispatch.invoke(session, manager.current()!!.id.value,
                LabyrinthPostEntryActionKind.SELECT_ROLE_REWARD, "pick-1002", rect,
                1_000L, labyrinthRoleRewardSelectionSignature(rewardFrame),
                "1002", null, null, null, false, emptyList<String>())
            withTimeout(5_000) { while (inFlight.get()) delay(10) }

            val ledger = field(session, "alphaRupeeLedger").get(session) as LabyrinthAlphaRupeeLedger
            assertEquals(1, ledger.confirmedCounts().units)
            assertTrue(session.skipRoleRewardJoinedRecognition)
            assertEquals(1, field(session, "skippedRoleRewardJoinedRemaining").getInt(session))

            dispatch.invoke(session, manager.current()!!.id.value,
                LabyrinthPostEntryActionKind.CLOSE_CHARACTER_JOINED, "close-joined", rect,
                1_500L, null, null, null, null, null, false, emptyList<String>())
            withTimeout(5_000) { while (inFlight.get()) delay(10) }

            assertEquals(0, field(session, "skippedRoleRewardJoinedRemaining").getInt(session))
            assertFalse(session.skipRoleRewardJoinedRecognition)
        } finally {
            session.stop()
        }
    }

    @Test fun `swallowed role reward retry skips duplicate store writes ledger commits and joined skip increments`() = runBlocking {
        val manager = AutomationSessionManager()
        val store = MemoryStore(fail = false)
        val clock = AtomicLong(1_000L)
        val calls = AtomicInteger(0)
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager, captureActive = { true },
            processorFactory = { { error("no captured frames in this action test") } },
            actionExecutor = SessionBoundActionExecutor(manager) {
                calls.incrementAndGet()
                AutomationBackendResult.Completed
            },
            actionsAvailable = { true }, gameLauncher = { true }, runStateStore = store,
            clock = { clock.get() },
        )
        try {
            assertTrue(session.startAutomation() is LabyrinthEntryRecognitionStartResult.Started)
            val routeLoader: suspend (Long?) -> LabyrinthRouteJson? = { null }
            val nodeTemplateLoader: () -> NodeTemplateSet = { NodeTemplateSet(emptyMap()) }
            field(session, "routeLoader").set(session, routeLoader)
            field(session, "nodeTemplateLoader").set(session, nodeTemplateLoader)
            field(session, "entryPhaseComplete").setBoolean(session, true)
            @Suppress("UNCHECKED_CAST")
            val state = field(session, "_state").get(session) as MutableStateFlow<LabyrinthEntryRecognitionSessionState>
            val rewardFrame = Batch2SessionFixture().roleFrame(listOf("1002", "1003", "1004"))
            val rect = requireNotNull(LabyrinthRoleRewardChoicePlanner.selectionButtonRect("role_reward_left", 1920, 1080))
            state.value = state.value.copy(
                lastResult = rewardFrame,
                roleRewardChoiceDecision = LabyrinthRoleRewardChoiceDecision.Select("1002", "千歌（礼服）", rect, emptyList()),
            )
            val dispatch = session.javaClass.declaredMethods.single {
                it.name.startsWith("dispatchPostEntryTap-") && it.parameterCount == 12 && !it.name.endsWith("\$default")
            }.apply { isAccessible = true }
            val processFrame = session.javaClass.declaredMethods.first {
                it.name.startsWith("processFrameResult") && it.parameterCount == 6
            }.apply { isAccessible = true }
            val inFlight = field(session, "actionInFlight").get(session) as AtomicBoolean
            val sessionId = requireNotNull(manager.current()).id.value

            dispatch.invoke(session, sessionId,
                LabyrinthPostEntryActionKind.SELECT_ROLE_REWARD, "pick-1002", rect,
                1_000L, labyrinthRoleRewardSelectionSignature(rewardFrame),
                "1002", null, null, null, false, emptyList<String>())
            withTimeout(5_000) { while (inFlight.get()) delay(10) }

            val ledger = field(session, "alphaRupeeLedger").get(session) as LabyrinthAlphaRupeeLedger
            assertEquals(1, calls.get())
            assertEquals(1, store.characterWrites)
            assertEquals(1, ledger.confirmedCounts().units)
            assertEquals(1, field(session, "skippedRoleRewardJoinedRemaining").getInt(session))

            val retryAt = 1_000L + SELECTION_COMMIT_RETRY_MILLIS
            clock.set(retryAt)
            suspendCoroutine<Unit> { continuation ->
                try {
                    if (processFrame.invoke(session, sessionId, rewardFrame, 1920, 1080, retryAt, continuation) !== COROUTINE_SUSPENDED) {
                        continuation.resume(Unit)
                    }
                } catch (e: InvocationTargetException) {
                    continuation.resumeWithException(e.targetException)
                }
            }
            withTimeout(5_000) { while (inFlight.get()) delay(10) }

            assertEquals(2, calls.get())
            assertEquals(1, store.characterWrites)
            assertEquals(1, ledger.confirmedCounts().units)
            assertEquals(1, field(session, "skippedRoleRewardJoinedRemaining").getInt(session))
            assertTrue(session.skipRoleRewardJoinedRecognition)

            dispatch.invoke(session, sessionId,
                LabyrinthPostEntryActionKind.CLOSE_CHARACTER_JOINED, "close-joined", rect,
                retryAt + 500L, null, null, null, null, null, false, emptyList<String>())
            withTimeout(5_000) { while (inFlight.get()) delay(10) }

            assertEquals(0, field(session, "skippedRoleRewardJoinedRemaining").getInt(session))
            assertFalse(session.skipRoleRewardJoinedRecognition)
        } finally {
            session.stop()
        }
    }

    private fun exercise(backend: AutomationBackendResult, failStore: Boolean, expectedWrites: Int, expectedBypass: Boolean,
        rewardFrame: LabyrinthEntryFrameResult? = null) = runBlocking {
        val manager = AutomationSessionManager()
        val store = MemoryStore(failStore)
        val session = LabyrinthEntryRecognitionSession(
            sessionManager = manager, captureActive = { true },
            processorFactory = { { error("no captured frames in this action test") } },
            actionExecutor = SessionBoundActionExecutor(manager) { backend },
            actionsAvailable = { true }, gameLauncher = { true }, runStateStore = store,
        )
        try {
            assertTrue(session.startAutomation() is LabyrinthEntryRecognitionStartResult.Started)
            @Suppress("UNCHECKED_CAST")
            val state = field(session, "_state").get(session) as MutableStateFlow<LabyrinthEntryRecognitionSessionState>
            val rect = EntryPixelRect(100, 100, 80, 40)
            // A safe visible selection lets dispatch mint its current-round token before input.
            state.value = state.value.copy(lastResult = rewardFrame,
                roleRewardChoiceDecision = LabyrinthRoleRewardChoiceDecision.Select(
                    "1002", "千歌（礼服）", rect, emptyList(),
                ))
            val dispatch = session.javaClass.declaredMethods.single {
                it.name.startsWith("dispatchPostEntryTap-") && it.parameterCount == 12 && !it.name.endsWith("\$default")
            }.apply { isAccessible = true }
            // The label is display text only; the commit path keys on the action kind. A label
            // that looks nothing like the UI copy must still persist the selection.
            dispatch.invoke(session, manager.current()!!.id.value,
                LabyrinthPostEntryActionKind.SELECT_ROLE_REWARD, "random-label-9f3a", rect,
                System.currentTimeMillis(), rewardFrame?.let(::labyrinthRoleRewardSelectionSignature) ?: "left:1002",
                "1002", null, null, null, false, emptyList<String>())
            val inFlight = field(session, "actionInFlight").get(session) as AtomicBoolean
            withTimeout(5_000) { while (inFlight.get()) delay(10) }
            assertEquals(expectedWrites, store.writes)
            assertEquals(expectedBypass, session.skipRoleRewardJoinedRecognition)
            if (expectedBypass) {
                assertEquals(listOf("1002"), store.snapshot.joinedCharacters.map { it.characterId })
                assertEquals(listOf("1002"), session.state.value.joinedCharacters.map { it.characterId })
            } else if (expectedWrites == 0) {
                assertTrue(store.snapshot.joinedCharacters.isEmpty())
            }
        } finally {
            session.stop()
        }
        assertFalse(session.skipRoleRewardJoinedRecognition)
    }

    private fun field(session: LabyrinthEntryRecognitionSession, name: String) =
        session.javaClass.getDeclaredField(name).apply { isAccessible = true }

    private class MemoryStore(private val fail: Boolean) : LabyrinthRunStateStore {
        var writes = 0
        var characterWrites = 0
        var snapshot = LabyrinthRunSnapshot("test", null, "ACTIVE", null, 0, emptyList(), 0)
        override suspend fun begin(accountId: Long?, nowMillis: Long) = snapshot
        override suspend fun startNew(accountId: Long?, nowMillis: Long): LabyrinthRunSnapshot {
            snapshot = snapshot.copy(startedAt = nowMillis, joinedCharacters = emptyList())
            return snapshot
        }
        override suspend fun load(accountId: Long?) = snapshot
        override suspend fun recordPage(accountId: Long?, page: String, characters: List<LabyrinthCharacterMatch>,
            nowMillis: Long, relics: List<LabyrinthRelicMatch>, replaceCharacters: Boolean,
            expectedStartedAt: Long?, relicStacks: Map<LabyrinthRelicMark, LabyrinthRelicStackRecord>?,
            openingRelicReceipt: LabyrinthOpeningRelicReceipt?): LabyrinthRunSnapshot {
            writes++
            if (characters.isNotEmpty()) characterWrites++
            if (fail) error("test disk failure")
            snapshot = snapshot.copy(joinedCharacters = LabyrinthRosterMerger.merge(
                snapshot.joinedCharacters, characters, nowMillis, replaceCharacters,
            ))
            return snapshot
        }
    }
}

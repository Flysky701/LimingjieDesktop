package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.automation.AutomationAction
import com.landosol.toolbox.automation.AutomationBackendResult
import com.landosol.toolbox.automation.AutomationSessionManager
import com.landosol.toolbox.automation.SessionBoundActionExecutor
import com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthRunPlanningContext
import com.landosol.toolbox.labyrinth.kernel.shop.ShopDomainModule
import com.landosol.toolbox.labyrinth.node.NodeTemplateSet
import com.landosol.toolbox.labyrinth.vision.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class LabyrinthSessionRoleBlockingTest {
    private val ids = (1001..1013).map(Int::toString)
    private val rect = EntryPixelRect(120, 280, 195, 195)
    private val route = LabyrinthRouteJson(1, 1, 1, 1, false, false, "EITHER", emptyList(), emptyList(), emptyList())
    private val profiles = ids.associateWith { LabyrinthRoleProfile(it, it, userScore = 80.0) }
    private val optimizer = LabyrinthTeamOptimizer(LabyrinthTeamScorer(
        LabyrinthTeamScoringConfig(attributeDamageBonus = (1..5).associateWith { 0.0 })))
    private val rewards = LabyrinthRoleRewardChoicePlanner(profiles, LabyrinthRoleChoicePolicy(optimizer))
    private val battles = LabyrinthBattleTeamRecommendationPlanner(profiles, LabyrinthTeamPlanSearcher(optimizer,
        LabyrinthTeamPlanSearchConfig(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)))

    private fun session(
        provider: (Long?) -> LabyrinthAccountBlockPolicy,
        sync: (Long?) -> Unit = {},
        launch: () -> Boolean = { true },
        strategy: (() -> LabyrinthStrategySnapshot)? = null,
        clock: () -> Long = System::currentTimeMillis,
        action: (AutomationAction) -> Unit = {},
    ): LabyrinthEntryRecognitionSession {
        val manager = AutomationSessionManager()
        return LabyrinthEntryRecognitionSession(manager, captureActive = { true },
            processorFactory = { { error("test supplies recognized frames") } },
            actionExecutor = SessionBoundActionExecutor(manager) { action(it); AutomationBackendResult.Completed },
            roleRewardChoicePlanner = rewards, battleTeamRecommendationPlanner = battles, clock = clock,
            routeLoader = { route }, nodeTemplateLoader = { NodeTemplateSet(emptyMap()) },
            routeExecutionGate = { id -> sync(id); LabyrinthExecutionGateResult.Allowed(route, "offline") },
            gameLauncher = { launch() }, strategyProvider = strategy, accountBlockPolicyProvider = provider)
    }

    private fun LabyrinthEntryRecognitionSession.field(name: String) =
        javaClass.getDeclaredField(name).apply { isAccessible = true }

    private fun LabyrinthEntryRecognitionSession.call(name: String, vararg args: Any?) =
        javaClass.declaredMethods.single { it.name.substringBefore('-') == name && it.parameterCount == args.size }
            .apply { isAccessible = true }.invoke(this, *args)

    private val LabyrinthEntryRecognitionSession.policy get() = field("activeAccountBlockPolicy").get(this) as LabyrinthAccountBlockPolicy
    private val LabyrinthEntryRecognitionSession.id get() = requireNotNull(state.value.sessionId)

    @Test fun `account roster is frozen after sync and released on stop and failed launch`() = runBlocking {
        val calls = mutableListOf<Long?>()
        val blocked = mutableSetOf<String>()
        var revision = 1L
        var launchOk = true
        lateinit var host: LabyrinthEntryRecognitionSession
        val strategies = mutableListOf<LabyrinthAccountBlockPolicy>()
        host = session(provider = { id ->
            calls += id
            LabyrinthAccountBlockPolicy(id, revision, blocked)
        }, sync = { id -> blocked.add(if (id == 1L) "1001" else "1002"); revision++ }, launch = { launchOk },
            strategy = { strategies += host.policy; LabyrinthStrategySnapshot(LabyrinthStrategySettings(), null) })
        try {
            assertTrue(host.startAutomation(1) is LabyrinthEntryRecognitionStartResult.Started)
            val frozen = host.policy
            assertEquals(LabyrinthAccountBlockPolicy(1, 2, setOf("1001")), frozen)
            assertSame(frozen, strategies.single())
            blocked.clear()
            revision++
            host.setPaused(true)
            host.setPaused(false)
            assertSame(frozen, host.policy)
            assertEquals(setOf("1001"), host.policy.blockedCharacterIds)
            assertTrue(host.stop(releaseCapture = false))
            assertSame(LabyrinthAccountBlockPolicy.EMPTY, host.policy)
            launchOk = false
            assertTrue(host.startAutomation(2) is LabyrinthEntryRecognitionStartResult.Blocked)
            assertSame(LabyrinthAccountBlockPolicy.EMPTY, host.policy)
            assertTrue(host.start(accountId = 2) is LabyrinthEntryRecognitionStartResult.Started)
            assertEquals(LabyrinthAccountBlockPolicy(2, 4, setOf("1002")), host.policy)
            host.stop()
            assertTrue(host.start() is LabyrinthEntryRecognitionStartResult.Started)
            assertSame(LabyrinthAccountBlockPolicy.EMPTY, host.policy)
            assertEquals(listOf(1L, 2L, 2L), calls)
        } finally { host.stop() }
        Unit
    }

    private fun card(id: String?, index: Int = 0) = LabyrinthBattleCharacterMatch(
        "slot-$index", id, id, null, 0.99, rect.copy(left = 120 + index * 200), selected = false)
    private fun grid(visible: List<LabyrinthBattleCharacterMatch>, position: Double = 0.0) = LabyrinthBattleTeamObservation(
        LabyrinthBattleElementFilter.ALL, emptyList(), visible, emptyList(),
        LabyrinthBattleScrollbarObservation(rect, rect, true, true, position, contentEndVisible = position == 1.0))

    @Test fun `ordinary skip requires five confidently identified distinct unblocked raw slots`() = runBlocking {
        val host = session({ LabyrinthAccountBlockPolicy(it, 7, setOf(ids[5])) })
        try {
            host.start(accountId = 1)
            host.field("combatContext").set(host, LabyrinthCombatContext(LabyrinthCombatKind.NORMAL))
            host.field("battleStrategySettingsSnapshot").set(host, LabyrinthStrategySettings(normalBattleSkipTeamSelectionEnabled = true))
            val five = ids.take(5).mapIndexed { i, id -> card(id, i).copy(selected = true) }
            fun hold(cards: List<LabyrinthBattleCharacterMatch>) =
                host.publishCurrentNormalTeamHold(host.id, grid(emptyList()).copy(selectedCharacters = cards))
            for (bad in listOf(five.dropLast(1), five.dropLast(1) + card(null), five.dropLast(1) + card(ids[5]),
                five.dropLast(1) + five.first(), five.dropLast(1) + five.last().copy(confidence = 0.1))) {
                assertFalse(hold(bad))
            }
            assertTrue(hold(five))
            val plan = requireNotNull(host.state.value.battleTeamSelectionPlan)
            assertTrue(plan.teamReady)
            assertEquals(7L, plan.blockedPolicyRevision)
            assertEquals(setOf(ids[5]), plan.blockedCharacterIds)
        } finally { host.stop() }
    }

    @Test fun `retry uses the editor roster and exhausts only legal unfailed teams`() = runBlocking {
        val blocked = ids.drop(4).take(2).toSet()
        val host = session({ LabyrinthAccountBlockPolicy(it, 9, blocked) })
        try {
            host.start(accountId = 1)
            fun roster(pool: List<String>) {
                host.field("lastKnownJoinedCharacters").set(host, pool.mapIndexed { i, id ->
                    LabyrinthJoinedCharacter(id, id, i, 1.0, 0, 0) })
            }
            @Suppress("UNCHECKED_CAST")
            fun book(name: String) = host.field(name).get(host) as MutableSet<String>
            val submitted = book("currentBattleTeamSignatures")
            val first = ids.take(5)
            val normal = LabyrinthCombatContext(LabyrinthCombatKind.NORMAL)
            roster(ids.take(6))
            submitted += labyrinthBattleTeamSignature(first)
            host.field("missingBattleRosterIds").set(host, setOf(ids[5]))
            fun feasible(context: LabyrinthCombatContext) = host.evaluateBattleRetryFeasibility(host.id, context)
            assertTrue(feasible(normal) is LabyrinthEntryRecognitionSession.BattleRetryFeasibility.Unrecoverable)
            host.field("missingBattleRosterIds").set(host, emptySet<String>())
            assertEquals(LabyrinthEntryRecognitionSession.BattleRetryFeasibility.Proceed, feasible(normal))

            val earlierTeam = ids.drop(6).take(5)
            roster(earlierTeam + ids.take(6))
            submitted.clear()
            submitted += labyrinthBattleTeamSignature(earlierTeam)
            submitted += labyrinthBattleTeamSignature(first)
            book("committedBattleCharacterIds").addAll(earlierTeam + first)
            val stage = host.field("effectiveCharacterScanStage")
            stage.set(host, stage.type.enumConstants.single { (it as Enum<*>).name == "COMPLETE" })
            host.field("bossTeamMode").set(host, LabyrinthBossTeamMode.MULTI_TEAM)
            val second = LabyrinthCombatContext(LabyrinthCombatKind.BOSS, teamIndex = 2)
            assertTrue(feasible(second) is LabyrinthEntryRecognitionSession.BattleRetryFeasibility.Unrecoverable)
            // A three-tab retry rebuilds team one and releases the preceding team's members.
            host.field("bossEditorTeamIndex").set(host, 3)
            assertEquals(LabyrinthEntryRecognitionSession.BattleRetryFeasibility.Proceed, feasible(second))
        } finally { host.stop() }
    }

    @Test fun `free picker swipes past blocked cards and takes an unblocked card on the next page`() =
        exerciseFreePicker(returnToFirstPage = false)

    @Test fun `empty final boss tab requires teams acknowledged under the frozen revision`() = runBlocking {
        var now = 10_000L
        val host = session({ LabyrinthAccountBlockPolicy(it, 3, setOf(ids[5])) }, clock = { now })
        try {
            host.startAutomation(1)
            val first = ids.take(5)
            host.field("lastKnownJoinedCharacters").set(host, ids.take(6).mapIndexed { i, id ->
                LabyrinthJoinedCharacter(id, id, i, 1.0, 0, 0) })
            host.field("combatContext").set(host, LabyrinthCombatContext(LabyrinthCombatKind.BOSS))
            host.field("bossTeamMode").set(host, LabyrinthBossTeamMode.SINGLE_TEAM)
            host.field("bossEditorPreparationStage").set(host, LabyrinthBossEditorPreparationStage.COMPLETE)
            host.field("bossEditorTeamIndex").set(host, 1)
            fun allowed(index: Int, members: List<String>, policy: LabyrinthAccountBlockPolicy = host.policy) =
                host.call("bossSubmissionMatchesPolicy", index, members, policy) as Boolean
            assertFalse(allowed(1, ids.drop(1).take(5)))
            assertFalse(allowed(3, first))
            for (tab in 1..2) {
                val step = LabyrinthBattleTeamExecutionStep(LabyrinthBattleTeamExecutionKind.NEXT_BOSS_TEAM,
                    "boss-next:$tab", "切换队伍", AutomationAction.Tap(com.landosol.toolbox.automation.ScreenPoint(100f, 100f)),
                    confirmedTeamIds = first)
                host.call("dispatchBattleTeamAction", host.id.value, step, now)
                val latch = host.field("actionInFlight").get(host) as AtomicBoolean
                withTimeout(5_000) { while (latch.get()) delay(5) }
                assertNotNull(host.field("pendingBattleTeamAction").get(host))
                val frame = rewardFrame().let { it.copy(observation = it.observation.copy(
                    state = LabyrinthEntryPageState.BATTLE_TEAM_SELECTION), battleTeamSelection = grid(emptyList()).copy(bossTeamIndex = tab + 1)) }
                repeat(2) {
                    now += 400
                    host.call("handleUnconfirmedBattleTeamActionFrame", host.id.value, frame, now)
                }
                assertNull(host.field("pendingBattleTeamAction").get(host))
            }
            assertTrue(allowed(3, first))
            assertFalse(allowed(3, ids.drop(1).take(5)))
            assertFalse(allowed(3, first, host.policy.copy(revision = 4)))
        } finally { host.stop() }
    }

    @Test fun `empty boss tabs confirm under both policies while empty tab one needs an empty policy`() = runBlocking {
        val host = session({ LabyrinthAccountBlockPolicy.EMPTY })
        try {
            val first = ids.take(5)
            val second = ids.drop(5).take(5)
            val emptyPolicy = LabyrinthAccountBlockPolicy(1, 1)
            val blockingPolicy = LabyrinthAccountBlockPolicy(1, 2, setOf(ids.last()))
            fun allowed(index: Int, members: List<String>, policy: LabyrinthAccountBlockPolicy) =
                host.call("bossSubmissionMatchesPolicy", index, members, policy) as Boolean
            assertTrue(allowed(1, emptyList(), emptyPolicy))
            assertFalse(allowed(1, emptyList(), blockingPolicy))

            @Suppress("UNCHECKED_CAST")
            val confirmedTabs = host.field("confirmedBossTabs").get(host) as
                MutableMap<Int, LabyrinthEntryRecognitionSession.ConfirmedBossTab>
            @Suppress("UNCHECKED_CAST")
            val signatures = host.field("currentBattleTeamSignatures").get(host) as MutableSet<String>
            host.field("preparedBossFirstTeamIds").set(host, first)
            val emptyPage = grid(emptyList()).copy(bossTeamTabs = List(3) { rect })
            val modes = listOf(LabyrinthBossTeamMode.SINGLE_TEAM to 1, LabyrinthBossTeamMode.MULTI_TEAM to 1,
                LabyrinthBossTeamMode.MULTI_TEAM to 2)
            for (policy in listOf(emptyPolicy, blockingPolicy)) for ((mode, target) in modes) {
                host.field("bossTeamMode").set(host, mode)
                host.field("bossMultiTeamTargetCount").set(host, target)
                confirmedTabs.clear()
                signatures.clear()
                for ((index, team) in listOf(first, second).take(target).withIndex()) {
                    confirmedTabs[index + 1] = LabyrinthEntryRecognitionSession.ConfirmedBossTab(policy, team)
                    signatures += labyrinthBattleTeamSignature(team)
                }
                for (page in (target + 1)..3) {
                    val observation = emptyPage.copy(bossTeamIndex = page)
                    val step = requireNotNull(when (mode) {
                        LabyrinthBossTeamMode.SINGLE_TEAM -> labyrinthBossSingleTeamExecutionStep(observation, first, rect)
                        LabyrinthBossTeamMode.MULTI_TEAM -> labyrinthBossPartialMultiTeamExecutionStep(observation, target, rect)
                    })
                    assertTrue("$mode target $target page $page policy ${policy.revision}",
                        allowed(page, step.confirmedTeamIds, policy))
                    confirmedTabs[page] = LabyrinthEntryRecognitionSession.ConfirmedBossTab(policy, emptyList())
                }
            }
        } finally { host.stop() }
    }

    @Test fun `free picker relocates its blocked fallback when the last page has no eligible card`() =
        exerciseFreePicker(returnToFirstPage = true)

    @Test fun `shop imprint still seeks an unblocked preferred role when other roles are blocked`() = runBlocking {
        var now = 10_000L
        val actions = mutableListOf<AutomationAction>()
        val host = session({ LabyrinthAccountBlockPolicy(it, 1, setOf(ids[0])) }, clock = { now }, action = actions::add)
        try {
            host.startAutomation(1)
            val shop = host.field("shopDomain").get(host) as ShopDomainModule
            shop.restoreVisit(shop.visitProgress().copy(choiceImprintPending = true,
                choicePool = setOf(ids[1], ids[2]), preferredCharacterId = ids[2]))
            suspend fun visit(visible: List<LabyrinthBattleCharacterMatch>, position: Double) {
                now += 4_000
                val frame = rewardFrame().copy(openingCharacterSelection = grid(visible, position))
                host.call("handleEventFreeRoleSelection", host.id.value, frame, now)
                val latch = host.field("actionInFlight").get(host) as AtomicBoolean
                withTimeout(5_000) { while (latch.get()) delay(5) }
            }
            visit(listOf(card(ids[1])), 0.0) // Unblocked non-preferred role on page 1; must seek preferred ids[2].
            assertTrue(actions.single() is AutomationAction.Swipe)
            visit(listOf(card(ids[2])), 1.0)
            assertTrue(actions.last() is AutomationAction.Tap)
            assertEquals(2, actions.size)
            assertTrue(host.state.value.lastActionLabel.orEmpty().endsWith(ids[2]))
        } finally { host.stop() }
    }

    private fun exerciseFreePicker(returnToFirstPage: Boolean) = runBlocking {
        var now = 10_000L
        val actions = mutableListOf<AutomationAction>()
        val host = session({ LabyrinthAccountBlockPolicy(it, 1, setOf(ids[0])) }, clock = { now }, action = actions::add)
        try {
            host.startAutomation(1)
            if (returnToFirstPage) {
                val shop = host.field("shopDomain").get(host) as ShopDomainModule
                shop.restoreVisit(shop.visitProgress().copy(choiceImprintPending = true,
                    choicePool = setOf(ids[0]), preferredCharacterId = ids[0]))
            }
            suspend fun visit(visible: List<LabyrinthBattleCharacterMatch>, position: Double) {
                now += 4_000
                val frame = rewardFrame().copy(openingCharacterSelection = grid(visible, position))
                host.call("handleEventFreeRoleSelection", host.id.value, frame, now)
                val latch = host.field("actionInFlight").get(host) as AtomicBoolean
                withTimeout(5_000) { while (latch.get()) delay(5) }
            }
            visit(listOf(card(ids[0])), 0.0)
            assertTrue(actions.single() is AutomationAction.Swipe)
            if (returnToFirstPage) {
                visit(listOf(card(ids[2])), 1.0) // Unblocked but outside the purchased mark's pool.
                assertTrue(actions[1] is AutomationAction.Swipe)
                visit(listOf(card(ids[0], 1)), 0.0)
            } else visit(listOf(card(ids[1])), 1.0)
            assertTrue(actions.last() is AutomationAction.Tap)
            if (returnToFirstPage) assertTrue((actions.last() as AutomationAction.Tap).point.x > rect.left + 200)
            assertEquals(if (returnToFirstPage) 3 else 2, actions.size)
            assertTrue(host.state.value.lastActionLabel.orEmpty().endsWith(if (returnToFirstPage) ids[0] else ids[1]))
        } finally { host.stop() }
    }

    private fun rewardFrame() = LabyrinthEntryFrameResult(
        LabyrinthEntryPageObservation(LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION, 1.0, emptyMap(),
            LabyrinthAnchorScores(mapOf(EntryAnchorId.ROLE_REWARD_TITLE to 1.0, EntryAnchorId.ROLE_REWARD_INSTRUCTION to 1.0))),
        emptyList(), 0, frameWidth = 1920, frameHeight = 1080,
        characterMatches = LabyrinthRoleRewardChoicePlanner.SLOT_IDS.mapIndexed { i, slot ->
            LabyrinthCharacterMatch(slot, ids[i], ids[i], 1.0, rect) })

    @Test fun `reward and planning keys separate account revision and blocked roster and discard late results`() = runBlocking {
        var revision = 1L
        var blocked = setOf(ids[0])
        val host = session({ LabyrinthAccountBlockPolicy(it, revision, blocked) })
        val release = CountDownLatch(1)
        try {
            val frame = rewardFrame()
            suspend fun keys(account: Long): List<String> {
                host.stop()
                host.startAutomation(account)
                assertEquals(true, host.call("refreshRoleRewardChoiceDecision", host.id.value, frame, 1920, 1080))
                host.field("pathBPlanningEnabled").setBoolean(host, true)
                host.field("activeNodeArea").set(host, 3)
                return listOf(host.field("roleRewardDecisionCacheKey").get(host) as String) + listOf(false, true).map {
                    (host.call("buildRunPlanningContext", it) as LabyrinthRunPlanningContext).cacheFingerprint }
            }
            val first = keys(1)
            val second = keys(2)
            revision++
            val third = keys(2)
            blocked = setOf(ids[1])
            val fourth = keys(2)
            for (i in first.indices) assertEquals(4, setOf(first[i], second[i], third[i], fourth[i]).size)

            val oldId = host.id.value
            val started = CountDownLatch(1)
            val delayedCards = object : AbstractList<LabyrinthCharacterMatch>() {
                override val size = frame.characterMatches.size
                override fun get(index: Int): LabyrinthCharacterMatch {
                    started.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    return frame.characterMatches[index]
                }
            }
            val delayed = frame.copy(characterMatches = delayedCards)
            val oldResult = async(Dispatchers.Default) {
                host.call("refreshRoleRewardChoiceDecision", oldId, delayed, 1920, 1080)
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            revision++
            keys(3)
            val current = host.state.value.roleRewardChoiceDecision
            assertNotNull(current)
            release.countDown()
            assertEquals(false, oldResult.await())
            assertSame(current, host.state.value.roleRewardChoiceDecision)
        } finally { release.countDown(); host.stop() }
    }
}

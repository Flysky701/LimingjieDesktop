package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.account.AccountRepository
import com.landosol.toolbox.core.AppContext
import com.landosol.toolbox.data.local.AccountEntity
import com.landosol.toolbox.data.local.AppDatabase
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchCheckpoint
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchController
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchGoal
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchGoalMode
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchHaltReason
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchInvalidationResult
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchPorts
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchRerollResult
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchReusableOpening
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchReusableOpeningCheck
import com.landosol.toolbox.labyrinth.batch.LabyrinthBatchStage
import com.landosol.toolbox.protocol.bilibili.BilibiliGameGateway
import com.landosol.toolbox.protocol.bilibili.BilibiliGameSession
import com.landosol.toolbox.protocol.bilibili.BilibiliLoginCoordinator
import com.landosol.toolbox.protocol.bilibili.BilibiliNativeLoginCoordinator
import com.landosol.toolbox.protocol.bilibili.BilibiliSdkGateway
import com.landosol.toolbox.protocol.bilibili.CaptchaChallenge
import com.landosol.toolbox.protocol.bilibili.CaptchaSolution
import com.landosol.toolbox.protocol.bilibili.GameAccountProfile
import com.landosol.toolbox.protocol.bilibili.GameLoginResult
import com.landosol.toolbox.protocol.bilibili.GameServer
import com.landosol.toolbox.protocol.bilibili.GameSessionResult
import com.landosol.toolbox.protocol.bilibili.InMemoryGameSessionRegistry
import com.landosol.toolbox.protocol.bilibili.SdkCaptchaResult
import com.landosol.toolbox.protocol.bilibili.SdkLoginCredentials
import com.landosol.toolbox.protocol.bilibili.SdkLoginResult
import com.landosol.toolbox.protocol.bilibili.SdkSession
import com.landosol.toolbox.security.AccountCredentials
import com.landosol.toolbox.security.InMemoryCredentialStore
import com.landosol.toolbox.security.InMemorySdkSessionStore
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LabyrinthControllerCaptchaFlowTest {
    @Test
    fun `standalone reroll continues after captcha when launchForeground calls startFromService synchronously`() = runBlocking {
        withFixture(
            sdkLoginResults = listOf(
                SdkLoginResult.CaptchaRequired,
                SdkLoginResult.Success(SdkSession("sdk-uid", "sdk-access")),
            ),
            sdkCaptchaResults = listOf(SdkCaptchaResult.Ready(CaptchaChallenge("gt-1", "ch-1", "u-1", "2"))),
            gameResults = listOf(gameSuccess(enterId = 701L)),
        ) { fixture ->
            fixture.controller.start(retreatConfirmed = true)
            val waiting = withTimeout(5_000) {
                fixture.controller.uiState.first { it.captcha != null && !it.isWorking }
            }
            assertEquals("ch-1", waiting.captcha?.challenge?.challenge)

            fixture.controller.submitCaptcha(
                """{"geetest_challenge":"ch-1-solved","geetest_validate":"val-1","geetest_seccode":"val-1|sec"}""",
            )

            val done = withTimeout(5_000) {
                fixture.controller.uiState.first { !it.isWorking && it.captcha == null && it.routeBlockIds.isNotEmpty() }
            }
            assertFalse(done.isWorking)
            assertNull(done.captcha)
            assertEquals("ch-1-solved", fixture.sdkGateway.lastCaptcha?.challenge)
            assertEquals("val-1|sec", fixture.sdkGateway.lastCaptcha?.seccode)
            assertEquals("2", fixture.sdkGateway.lastCaptcha?.captchaType)
            assertTrue("Expected startFromService to be accepted after captcha", fixture.startFromServiceAccepted >= 2)
        }
    }

    @Test
    fun `batch reroll suspends for two-stage captcha and resumes into running labyrinth after verification`() = runBlocking {
        withFixture(
            sdkLoginResults = listOf(
                SdkLoginResult.CaptchaRequired,
                SdkLoginResult.Success(SdkSession("sdk-uid", "sdk-access")),
            ),
            sdkCaptchaResults = listOf(
                SdkCaptchaResult.Ready(CaptchaChallenge("gt-sdk", "ch-sdk", "u-sdk", "1")),
                SdkCaptchaResult.Ready(CaptchaChallenge("gt-risk", "ch-risk", "u-risk", "2")),
            ),
            gameResults = listOf(
                GameLoginResult.RiskRequired,
                gameSuccess(enterId = 808L),
            ),
        ) { fixture ->
            val startedRuns = mutableListOf<String>()
            val batch = LabyrinthBatchController(
                ports = object : LabyrinthBatchPorts {
                    override suspend fun reroll(accountId: Long, guildId: Int, difficulty: Int) =
                        fixture.controller.rerollForBatch(accountId, guildId, difficulty)

                    override suspend fun verifyReusableOpening(
                        accountId: Long,
                        opening: LabyrinthBatchReusableOpening,
                    ) = LabyrinthBatchReusableOpeningCheck.Valid

                    override suspend fun invalidateClientSessionAndReturn(accountId: Long) =
                        LabyrinthBatchInvalidationResult.Success("test-sync")

                    override suspend fun startRun(accountId: Long, guildId: Int, runId: String): Boolean {
                        startedRuns += runId
                        return true
                    }

                    override suspend fun stopRun(reason: String) = Unit
                    override suspend fun saveCheckpoint(checkpoint: LabyrinthBatchCheckpoint) = Unit
                },
            )

            val batchJob = async(Dispatchers.Default) {
                batch.start(
                    batchId = "batch-captcha",
                    accountId = fixture.accountId,
                    goals = listOf(LabyrinthBatchGoal(LabyrinthRerollOptions.DEFAULT_GUILD_ID, 1, LabyrinthBatchGoalMode.CLEARS)),
                    difficulty = 1,
                )
            }

            // Stage 1: SDK captcha opens while batch stays suspended in REROLLING.
            val firstCaptcha = withTimeout(5_000) {
                fixture.controller.uiState.first { it.captcha?.challenge?.challenge == "ch-sdk" && !it.isWorking }
            }
            assertEquals(LabyrinthBatchStage.REROLLING, batch.state.value?.stage)
            assertFalse(firstCaptcha.isWorking)

            // Transient page error keeps captcha open with error visible so same-tab retry works.
            fixture.controller.reportCaptchaError("验证组件加载失败", terminal = false)
            val withTransientError = withTimeout(5_000) {
                fixture.controller.uiState.first { it.captcha?.error == "验证组件加载失败" }
            }
            assertEquals("ch-sdk", withTransientError.captcha?.challenge?.challenge)

            // Completing SDK captcha advances to GameRisk 2nd captcha without failing the batch.
            fixture.controller.submitCaptcha("sdk-validate")
            val secondCaptcha = withTimeout(5_000) {
                fixture.controller.uiState.first { it.captcha?.challenge?.challenge == "ch-risk" && !it.isWorking }
            }
            assertNull(secondCaptcha.captcha?.error)
            assertEquals(LabyrinthBatchStage.REROLLING, batch.state.value?.stage)

            // Completing GameRisk captcha resumes rerollForBatch and starts the run.
            fixture.controller.submitCaptcha(
                """{"geetest_challenge":"ch-risk","geetest_validate":"risk-val","geetest_seccode":"risk-val|jordan"}""",
            )
            withTimeout(5_000) { batchJob.await() }
            assertEquals(LabyrinthBatchStage.RUNNING_LABYRINTH, batch.state.value?.stage)
            assertEquals(808L, batch.state.value?.currentEnterId)
            assertEquals(1, startedRuns.size)
            assertNull(fixture.controller.uiState.value.captcha)
            assertEquals("2", fixture.gameGateway.lastCaptcha?.captchaType)
        }
    }

    @Test
    fun `batch captcha cancel timeout and environment halt abort cleanly without orphan captcha`() = runBlocking {
        // 1) User cancels captcha -> batch fails cleanly and clears chrome.captcha.
        withFixture(
            sdkLoginResults = listOf(SdkLoginResult.CaptchaRequired),
            sdkCaptchaResults = listOf(SdkCaptchaResult.Ready(CaptchaChallenge("gt-c", "ch-cancel", "u-c", "1"))),
            gameResults = emptyList(),
        ) { fixture ->
            val batch = simpleBatch(fixture)
            val job = async(Dispatchers.Default) {
                batch.start("b-cancel", fixture.accountId, listOf(defaultGoal()), difficulty = 1)
            }
            withTimeout(5_000) {
                fixture.controller.uiState.first { it.captcha?.challenge?.challenge == "ch-cancel" && !it.isWorking }
            }
            fixture.controller.cancelCaptcha()
            withTimeout(5_000) { job.await() }
            assertEquals(LabyrinthBatchStage.FAILED, batch.state.value?.stage)
            assertEquals(LabyrinthBatchHaltReason.REROLL_FAILED, batch.haltReason.value)
            assertNull(fixture.controller.uiState.value.captcha)
            assertFalse(fixture.controller.uiState.value.isWorking)
        }

        // 2) Terminal timeout -> clears chrome.captcha and aborts batch cleanly.
        withFixture(
            sdkLoginResults = listOf(SdkLoginResult.CaptchaRequired),
            sdkCaptchaResults = listOf(SdkCaptchaResult.Ready(CaptchaChallenge("gt-t", "ch-timeout", "u-t", "1"))),
            gameResults = emptyList(),
        ) { fixture ->
            val batch = simpleBatch(fixture)
            val job = async(Dispatchers.Default) {
                batch.start("b-timeout", fixture.accountId, listOf(defaultGoal()), difficulty = 1)
            }
            withTimeout(5_000) {
                fixture.controller.uiState.first { it.captcha?.challenge?.challenge == "ch-timeout" && !it.isWorking }
            }
            fixture.controller.reportCaptchaError("验证已超时，请重新发起登录", terminal = true)
            withTimeout(5_000) { job.await() }
            assertEquals(LabyrinthBatchStage.FAILED, batch.state.value?.stage)
            assertTrue(batch.state.value?.message.orEmpty().contains("超时"))
            assertTrue(AppLogger.snapshot().decodeToString().lineSequence().any {
                " W" in it && " Labyrinth: 协议刷取开局失败" in it && "超时" in it
            })
            assertNull(fixture.controller.uiState.value.captcha)
            assertFalse(fixture.controller.uiState.value.isWorking)
        }

        // 3) Environment halt while suspended on captcha does NOT deadlock batch mutex and clears orphan captcha.
        withFixture(
            sdkLoginResults = listOf(SdkLoginResult.CaptchaRequired),
            sdkCaptchaResults = listOf(SdkCaptchaResult.Ready(CaptchaChallenge("gt-h", "ch-halt", "u-h", "1"))),
            gameResults = emptyList(),
        ) { fixture ->
            val batch = simpleBatch(fixture)
            val job = launch(Dispatchers.Default) {
                batch.start("b-halt", fixture.accountId, listOf(defaultGoal()), difficulty = 1)
            }
            withTimeout(5_000) {
                fixture.controller.uiState.first { it.captcha?.challenge?.challenge == "ch-halt" && !it.isWorking }
            }
            withTimeout(5_000) {
                batch.haltForEnvironment(LabyrinthBatchHaltReason.CAPTURE_LOST, "屏幕捕获已停止")
            }
            withTimeout(5_000) { job.join() }
            assertEquals(LabyrinthBatchStage.PAUSED, batch.state.value?.stage)
            assertEquals(LabyrinthBatchHaltReason.CAPTURE_LOST, batch.haltReason.value)
            val finalUi = withTimeout(5_000) {
                fixture.controller.uiState.first { it.captcha == null && !it.isWorking }
            }
            assertNull(finalUi.captcha)
            assertNotNull(batch.state.value)
        }
    }

    private fun defaultGoal() =
        LabyrinthBatchGoal(LabyrinthRerollOptions.DEFAULT_GUILD_ID, 1, LabyrinthBatchGoalMode.CLEARS)

    private fun simpleBatch(fixture: Fixture) = LabyrinthBatchController(
        ports = object : LabyrinthBatchPorts {
            override suspend fun reroll(accountId: Long, guildId: Int, difficulty: Int) =
                fixture.controller.rerollForBatch(accountId, guildId, difficulty)

            override suspend fun verifyReusableOpening(
                accountId: Long,
                opening: LabyrinthBatchReusableOpening,
            ) = LabyrinthBatchReusableOpeningCheck.Valid

            override suspend fun invalidateClientSessionAndReturn(accountId: Long) =
                LabyrinthBatchInvalidationResult.Success("test-sync")

            override suspend fun startRun(accountId: Long, guildId: Int, runId: String) = true
            override suspend fun stopRun(reason: String) = Unit
            override suspend fun saveCheckpoint(checkpoint: LabyrinthBatchCheckpoint) = Unit
        },
    )

    private class Fixture(
        val accountId: Long,
        val controller: LabyrinthController,
        val sdkGateway: FakeSdkGateway,
        val gameGateway: FakeGameGateway,
    ) {
        var startFromServiceAccepted = 0
    }

    private suspend fun withFixture(
        sdkLoginResults: List<SdkLoginResult>,
        sdkCaptchaResults: List<SdkCaptchaResult>,
        gameResults: List<GameLoginResult>,
        block: suspend (Fixture) -> Unit,
    ) {
        val dir = Files.createTempDirectory("labyrinth-captcha-flow").toFile()
        val db = AppDatabase.create(AppContext(dir))
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val credStore = InMemoryCredentialStore()
            val sdkStore = InMemorySdkSessionStore()
            val gameRegistry = InMemoryGameSessionRegistry()
            val accountId = db.accountDao().insert(
                AccountEntity(
                    alias = "b-account",
                    serverId = GameServer.CN_BILIBILI.storageId,
                    gameUid = null,
                    credentialKey = "cred-key",
                    isSelected = true,
                    createdAt = 1L,
                    updatedAt = 1L,
                ),
            )
            credStore.save("cred-key", AccountCredentials("user-1", "pass-1"))
            val sdkGateway = FakeSdkGateway(ArrayDeque(sdkLoginResults), ArrayDeque(sdkCaptchaResults))
            val gameGateway = FakeGameGateway(ArrayDeque(gameResults))
            val nativeCoordinator = BilibiliNativeLoginCoordinator(
                sdkCoordinatorProvider = { BilibiliLoginCoordinator(sdkGateway, sdkStore) },
                sdkGatewayProvider = { sdkGateway },
                sessionStore = sdkStore,
                gameGatewayFor = { gameGateway },
                gameSessionRegistry = gameRegistry,
            )
            val accountRepository = AccountRepository(db, credStore, sdkStore, gameRegistry)
            val settings = LabyrinthRerollSettings(
                guildId = LabyrinthRerollOptions.DEFAULT_GUILD_ID,
                difficulty = 1,
                perfectStart = false,
                routeEvaluationMode = LabyrinthRouteEvaluationMode.LEGACY_TEMPLATE,
                area3BossIds = emptySet(),
                area5BossIds = emptySet(),
                maxAttempts = "1",
                rerollUntilFound = false,
                retireExisting = true,
                targetScore = 0L,
            )
            val settingsStore = object : LabyrinthRerollSettingsStore {
                private var stored = settings
                override fun load(accountId: Long) = stored
                override fun save(accountId: Long, settings: LabyrinthRerollSettings) {
                    stored = settings
                }
            }
            lateinit var fixture: Fixture
            lateinit var controller: LabyrinthController
            controller = LabyrinthController(
                accountRepository = accountRepository,
                sessionRegistry = gameRegistry,
                database = db,
                loginCoordinatorProvider = { nativeCoordinator },
                settingsStore = settingsStore,
                launchForeground = {
                    // Exact DesktopAppGraph::startRerollHost behavior: synchronous startFromService().
                    if (controller.startFromService()) fixture.startFromServiceAccepted++
                },
                scope = scope,
            )
            fixture = Fixture(accountId, controller, sdkGateway, gameGateway)
            withTimeout(5_000) {
                controller.uiState.first { it.selectedAccount?.id == accountId && it.settingsReady }
            }
            block(fixture)
        } finally {
            scope.cancel()
            executor.shutdownNow()
            db.close()
            dir.deleteRecursively()
        }
    }

    private class FakeSdkGateway(
        private val loginResults: ArrayDeque<SdkLoginResult>,
        private val captchaResults: ArrayDeque<SdkCaptchaResult>,
    ) : BilibiliSdkGateway {
        var lastCaptcha: CaptchaSolution? = null

        override suspend fun login(credentials: SdkLoginCredentials, captcha: CaptchaSolution?): SdkLoginResult {
            if (captcha != null) lastCaptcha = captcha
            return loginResults.removeFirstOrNull() ?: SdkLoginResult.Rejected(1, "unexpected sdk login")
        }

        override suspend fun startCaptcha(): SdkCaptchaResult =
            captchaResults.removeFirstOrNull() ?: SdkCaptchaResult.Rejected(1, "unexpected captcha")
    }

    private class FakeGameGateway(
        private val results: ArrayDeque<GameLoginResult>,
    ) : BilibiliGameGateway {
        var lastCaptcha: CaptchaSolution? = null

        override suspend fun loginAndLoadProfile(
            sdkSession: SdkSession,
            deviceSeed: String,
            captcha: CaptchaSolution?,
        ): GameLoginResult {
            if (captcha != null) lastCaptcha = captcha
            return results.removeFirstOrNull() ?: GameLoginResult.Rejected("unexpected game login")
        }
    }

    private fun gameSuccess(enterId: Long): GameLoginResult.Success {
        val profile = GameAccountProfile(123456L, "测试玩家", 100, "11.4.0")
        val mapList = LabyrinthRoutePolicy.AREA_REQUIREMENTS.flatMap { (area, requirements) ->
            val lastColumn = requirements.keys.max()
            requirements.map { (column, blockType) ->
                val blockId = area * 100L + column
                mapOf(
                    "area" to area.toLong(),
                    "column" to column.toLong(),
                    "row" to 1L,
                    "block_id" to blockId,
                    "block_type" to blockType.toLong(),
                    "quest_id" to when {
                        area == 3 && column == lastColumn -> 770330401L
                        area == 5 && column == lastColumn -> 770530301L
                        else -> 0L
                    },
                    "next_block_id_list" to if (column == lastColumn) emptyList<Long>() else listOf(blockId + 1),
                    "is_area_last_point" to (column == lastColumn),
                )
            }
        }
        val session = object : BilibiliGameSession {
            override val profile = profile
            override suspend fun request(path: String, fields: LinkedHashMap<String, Any?>): GameSessionResult =
                when (path) {
                    "labyrinth/top" -> GameSessionResult.Success(
                        mapOf(
                            "enter_id" to 0L,
                            "guild_cleared_difficulty_list" to listOf(
                                mapOf("guild_id" to LabyrinthRerollOptions.DEFAULT_GUILD_ID.toLong(), "difficulty" to 2L),
                            ),
                        ),
                    )
                    "labyrinth/enter" -> GameSessionResult.Success(
                        mapOf("enter_id" to enterId, "map_list" to mapList),
                    )
                    else -> GameSessionResult.Success(emptyMap())
                }
        }
        return GameLoginResult.Success(profile, session)
    }
}

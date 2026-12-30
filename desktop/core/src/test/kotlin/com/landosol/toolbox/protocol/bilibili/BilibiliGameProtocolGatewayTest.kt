package com.landosol.toolbox.protocol.bilibili

import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.labyrinth.AccountRosterSyncResult
import com.landosol.toolbox.labyrinth.AccountRosterSyncStatus
import com.landosol.toolbox.labyrinth.AccountUnitUniqueEquipStatus
import com.landosol.toolbox.labyrinth.LabyrinthNpcCatalog
import com.landosol.toolbox.labyrinth.LabyrinthNpcCatalogLoader
import com.landosol.toolbox.security.InMemorySdkSessionStore
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BilibiliGameProtocolGatewayTest {
    private lateinit var server: MockWebServer
    private val codec = MessagePackCodec()
    private val crypto = GameProtocolCrypto(FixedSecureRandom())
    private val responseKey = "11111111111111111111111111111111".toByteArray(Charsets.US_ASCII)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `loads a real shaped Bilibili account when maintenance message is null`() = runTest {
        server.dispatcher = protocolDispatcher(risk = false)
        val gateway = gateway()

        val result = gateway.loginAndLoadProfile(SdkSession("sdk-uid", "sdk-access"), "login-id")

        assertTrue(result is GameLoginResult.Success)
        val profile = (result as GameLoginResult.Success).profile
        assertEquals(AccountRosterSyncResult(AccountRosterSyncStatus.ABSENT), result.rosterSync)
        assertEquals(987654321L, profile.viewerId)
        assertEquals("测试玩家", profile.userName)
        assertEquals(88, profile.teamLevel)
        assertEquals(5, server.requestCount)

        assertEquals("/source_ini/index?format=json", server.takeRequest().path)
        assertEquals("/source_ini/get_maintenance_status?format=json", server.takeRequest().path)
        val loginRequest = server.takeRequest()
        assertEquals("/tool/sdk_login", loginRequest.path)
        val loginPayload = codec.decode(crypto.decryptRequestForTest(loginRequest.body.readByteArray())) as Map<*, *>
        assertEquals("sdk-uid", loginPayload["uid"])
        assertEquals("sdk-access", loginPayload["access_key"])
        assertEquals("2", loginPayload["platform"])
        assertEquals("1", loginPayload["channel_id"])
        server.takeRequest()
        val loadRequest = server.takeRequest()
        assertEquals("request-2", loadRequest.getHeader("REQUEST-ID"))
        assertEquals("209901010000", loadRequest.getHeader("MANIFEST-VER"))
    }

    @Test
    fun `login parses the load roster without another request`() = runTest {
        server.dispatcher = protocolDispatcher(risk = false, loadFields = mapOf("unit_list" to rosterFixture()))

        val result = gateway().loginAndLoadProfile(SdkSession("fixture-uid", "fixture-access"), "fixture-login")
            as GameLoginResult.Success

        val roster = checkNotNull(result.rosterSync)
        assertTrue(roster.isComplete)
        val summary = checkNotNull(roster.summary)
        assertEquals(result.profile.viewerId, summary.viewerId)
        assertEquals(42L, summary.syncedAtEpochMs)
        assertEquals(setOf("1001", "1003", "1807"), summary.ownedUnits.keys)
        val ue1 = summary.ownedUnits.getValue("1001")
        assertEquals(AccountUnitUniqueEquipStatus.EQUIPPED, ue1.uniqueEquip1Status)
        assertEquals(30, ue1.uniqueEquip1Level)
        assertEquals(2, ue1.uniqueEquip1Rank)
        val duo = summary.ownedUnits.getValue("1807")
        assertEquals(AccountUnitUniqueEquipStatus.LOCKED, duo.uniqueEquip1Status)
        assertNull(duo.uniqueEquip1Level)
        val ue2 = summary.ownedUnits.getValue("1003")
        assertEquals(AccountUnitUniqueEquipStatus.EQUIPPED, ue2.uniqueEquip2Status)
        assertEquals(0, ue2.uniqueEquip2Level)
        assertEquals(5, server.requestCount)
    }

    @Test
    fun `malformed roster data and parsing exceptions leave login successful without logging secrets`() = runTest {
        val payload = "fixture-malformed-roster-data"
        val token = "fixture-malformed-roster-token"
        val sid = "fixture-malformed-roster-sid"
        val sdkSession = SdkSession("fixture-malformed-roster-uid", token)
        val login = gateway()
        for (rawList in listOf(null, emptyList<Any>(), payload, listOf(mapOf("id" to payload)))) {
            server.dispatcher = protocolDispatcher(
                risk = false,
                loadFields = mapOf("unit_list" to rawList),
                sid = sid,
            )
            val result = login.loginAndLoadProfile(sdkSession, "fixture-login") as GameLoginResult.Success
            assertEquals(AccountRosterSyncStatus.EMPTY_OR_MALFORMED, result.rosterSync?.status)
            assertNull(result.rosterSync?.summary)
            assertFalse(result.rosterSync?.message.orEmpty().contains(payload))
        }

        server.dispatcher = protocolDispatcher(risk = false, loadFields = mapOf("unit_list" to rosterFixture()), sid = sid)
        val brokenProvider = gateway(catalogProvider = { error("$payload $token $sid") })
        val result = brokenProvider.loginAndLoadProfile(sdkSession, "fixture-login") as GameLoginResult.Success
        assertEquals(AccountRosterSyncStatus.EMPTY_OR_MALFORMED, result.rosterSync?.status)
        val log = AppLogger.snapshot().decodeToString()
        for (value in listOf(payload, token, sid, sdkSession.uid)) {
            assertFalse(result.rosterSync?.message.orEmpty().contains(value))
            assertFalse(log.contains(value))
        }
    }

    @Test
    fun `refresh uses only load index on the active session and sanitizes failures`() = runTest {
        server.dispatcher = protocolDispatcher(risk = false)
        val gateway = gateway()
        val login = gateway.loginAndLoadProfile(SdkSession("fixture-uid", "fixture-access"), "fixture-login")
            as GameLoginResult.Success
        repeat(5) { server.takeRequest() }
        server.dispatcher = protocolDispatcher(risk = false, loadFields = mapOf("unit_list" to rosterFixture()))

        val refreshed = gateway.fetchAccountRoster(login.session)

        val request = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
        assertEquals("/load/index", request.path)
        val sent = codec.decode(crypto.decryptRequestForTest(request.body.readByteArray())) as Map<*, *>
        assertEquals("OPPO", sent["carrier"])
        assertTrue(refreshed.isComplete)
        assertEquals(login.profile.viewerId, refreshed.summary?.viewerId)
        assertEquals(42L, refreshed.summary?.syncedAtEpochMs)
        assertEquals(setOf("1001", "1003", "1807"), refreshed.summary?.ownedUnits?.keys)
        assertEquals(6, server.requestCount)

        val serverMessage = "fixture-roster-request-rejected-data"
        server.dispatcher = protocolDispatcher(
            risk = false,
            loadFields = mapOf("server_error" to mapOf("status" to 403L, "message" to serverMessage)),
        )
        // Uses the interface default, like a gateway that only wraps the login/session.
        val wrapper = object : BilibiliGameGateway {
            override suspend fun loginAndLoadProfile(
                sdkSession: SdkSession,
                deviceSeed: String,
                captcha: CaptchaSolution?,
            ): GameLoginResult = error("Unexpected login during refresh")
        }
        val rejected = wrapper.fetchAccountRoster(login.session)
        assertEquals(AccountRosterSyncStatus.REQUEST_FAILED, rejected.status)
        assertNull(rejected.summary)
        assertFalse(rejected.message.orEmpty().contains(serverMessage))
        assertFalse(AppLogger.snapshot().decodeToString().contains(serverMessage))
        assertEquals("/load/index", checkNotNull(server.takeRequest(1, TimeUnit.SECONDS)).path)
        assertEquals(7, server.requestCount)
    }

    @Test
    fun `coordinator publishes roster after saving the session for normal and channel login`() = runTest {
        for (gameServer in listOf(GameServer.CN_BILIBILI, GameServer.CN_XIAOMI)) {
            server.dispatcher = protocolDispatcher(risk = false, loadFields = mapOf("unit_list" to rosterFixture()))
            val material = AccountLoginMaterial(32L, "fixture-key", "fixture-login", "fixture-password", gameServer)
            val registry = InMemoryGameSessionRegistry()
            val calls = mutableListOf<Triple<Long, GameAccountProfile, AccountRosterSyncResult?>>()
            val coordinator = nativeCoordinator(gameServer, registry) { id, profile, roster ->
                assertEquals(profile, registry.read(id)?.profile)
                calls += Triple(id, profile, roster)
            }

            val result = coordinator.start(material) as NativeLoginResult.Success

            assertTrue(result.rosterSync?.isComplete == true)
            assertEquals(listOf(Triple(material.accountId, result.profile, result.rosterSync)), calls)
        }
    }

    @Test
    fun `coordinator publishes roster only after captcha resume and isolates callback failure`() = runTest {
        server.dispatcher = protocolDispatcher(risk = true)
        val serverType = GameServer.CN_BILIBILI
        val material = AccountLoginMaterial(33L, "fixture-key", "fixture-login", "fixture-password", serverType)
        val registry = InMemoryGameSessionRegistry()
        val calls = mutableListOf<Triple<Long, GameAccountProfile, AccountRosterSyncResult?>>()
        val callbackSecret = "fixture-roster-callback-error-secret"
        val coordinator = nativeCoordinator(serverType, registry) { id, profile, roster ->
            assertEquals(profile, registry.read(id)?.profile)
            calls += Triple(id, profile, roster)
            error(callbackSecret)
        }
        assertTrue(coordinator.start(material) is NativeLoginResult.CaptchaRequired)
        assertTrue(calls.isEmpty())
        assertNull(registry.read(material.accountId))
        server.dispatcher = protocolDispatcher(risk = false, loadFields = mapOf("unit_list" to rosterFixture()))

        val result = coordinator.completeCaptcha(material.accountId, CaptchaProof("fixture-proof"))
            as NativeLoginResult.Success

        assertTrue(result.rosterSync?.isComplete == true)
        assertEquals(listOf(Triple(material.accountId, result.profile, result.rosterSync)), calls)
        val log = AppLogger.snapshot().decodeToString()
        assertTrue(log.contains("accountId=33 type=IllegalStateException"))
        assertFalse(log.contains(callbackSecret))
    }

    @Test
    fun `Tencent sdk login uses the UO platform and configured channel id`() = runTest {
        server.dispatcher = protocolDispatcher(risk = true)

        for (channelId in listOf("1", "9")) {
            val result = gateway(GameServer.CN_TENCENT, channelId)
                .loginAndLoadProfile(SdkSession("sdk-uid", "sdk-access"), "login-id")

            assertEquals(GameLoginResult.RiskRequired, result)
            server.takeRequest()
            server.takeRequest()
            val loginRequest = server.takeRequest()
            assertEquals("/tool/sdk_login", loginRequest.path)
            val loginPayload = codec.decode(crypto.decryptRequestForTest(loginRequest.body.readByteArray())) as Map<*, *>
            assertEquals("4", loginPayload["platform"])
            assertEquals(channelId, loginPayload["channel_id"])
        }
    }

    @Test
    fun `stops after tool login reports risk`() = runTest {
        server.dispatcher = protocolDispatcher(risk = true)

        val result = gateway().loginAndLoadProfile(SdkSession("sdk-uid", "sdk-access"), "login-id")

        assertEquals(GameLoginResult.RiskRequired, result)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `sdk login payload propagates captcha type and seccode and rethrows cancellation`() = runTest {
        server.dispatcher = protocolDispatcher(risk = false)
        val result = gateway().loginAndLoadProfile(
            sdkSession = SdkSession("sdk-uid", "sdk-access"),
            deviceSeed = "login-id",
            captcha = CaptchaSolution(
                challenge = "risk-c",
                gtUserId = "gt-u",
                validate = "risk-v",
                seccode = "risk-v|sec",
                captchaType = "2",
            ),
        )
        assertTrue(result is GameLoginResult.Success)
        server.takeRequest()
        server.takeRequest()
        val loginRequest = server.takeRequest()
        val loginPayload = codec.decode(crypto.decryptRequestForTest(loginRequest.body.readByteArray())) as Map<*, *>
        assertEquals("risk-c", loginPayload["challenge"])
        assertEquals("risk-v", loginPayload["validate"])
        assertEquals("risk-v|sec", loginPayload["seccode"])
        assertEquals("2", loginPayload["captcha_type"])

        val cancellingGateway = BilibiliGameProtocolGateway(
            client = okhttp3.OkHttpClient.Builder()
                .addInterceptor { throw CancellationException("cancelled") }
                .build(),
            bootstrapEndpoint = server.url("/"),
            profile = GameProtocolProfile(appVersion = "11.4.0", headers = mapOf("APP-VER" to "11.4.0")),
            codec = codec,
            crypto = crypto,
        )
        val caught = runCatching {
            cancellingGateway.loginAndLoadProfile(SdkSession("sdk-uid", "sdk-access"), "login-id")
        }.exceptionOrNull()
        assertTrue("Expected CancellationException to rethrow, got $caught", caught is CancellationException)
    }

    @Test
    fun `logs only allowlisted diagnostics for an encrypted sdk rejection`() = runTest {
        val session = SdkSession("fixture-diagnostic-uid", "fixture-diagnostic-access")
        val bootstrapSid = "fixture-bootstrap-sid"
        val responseSid = "fixture-sdk-response-sid"
        val message = "Rejected values ${session.uid} ${session.accessKey} $bootstrapSid $responseSid"
        server.enqueue(serverIndexResponse(sid = bootstrapSid))
        server.enqueue(maintenanceResponse())
        server.enqueue(
            encryptedResponse(
                data = mapOf("server_error" to mapOf("status" to 403L, "message" to message)),
                requestId = "fixture-sdk-request-id",
                viewerId = "987654321",
                sid = responseSid,
                resultCode = -27L,
            ),
        )

        val result = gateway().loginAndLoadProfile(session, "login-id")

        assertTrue(result is GameLoginResult.SessionRejected)
        assertEquals(3, server.requestCount)
        server.takeRequest()
        server.takeRequest()
        val loginRequest = server.takeRequest()
        val sentSid = checkNotNull(loginRequest.getHeader("SID"))
        assertEquals(
            "endpoint=tool/sdk_login stage=SDK_LOGIN http_status=200 result_code=-27 " +
                "server_error_status=403 sid_sent=true sid_received=true",
            lastGatewayDiagnostic(),
        )
        val log = AppLogger.snapshot().decodeToString()
        for (value in listOf(session.uid, session.accessKey, sentSid, bootstrapSid, responseSid)) {
            assertFalse(log.contains(value))
        }
    }

    @Test
    fun `logs allowlisted diagnostics for a plain server rejection`() = runTest {
        server.enqueue(
            jsonResponse(
                """{"data_headers":{"result_code":-5,"sid":null},"data":{"server_error":{"status":409,"message":"retry later"}}}""",
            ),
        )

        val result = gateway().loginAndLoadProfile(SdkSession("sdk-uid", "sdk-access"), "login-id")

        assertEquals(GameLoginResult.Rejected("retry later"), result)
        assertEquals(
            "endpoint=source_ini/index stage=SERVER_DISCOVERY http_status=200 result_code=-5 " +
                "server_error_status=409 sid_sent=false sid_received=false",
            lastGatewayDiagnostic(),
        )
    }

    @Test
    fun `maintenance 204 logs only version and status hints without retrying or changing rejection`() = runTest {
        server.enqueue(serverIndexResponse())
        server.enqueue(jsonResponse(
            """{"data_headers":{"result_code":204,"store_url":"https://fixture-host/gzlj_11.10.0_release.apk?key=fixture-query",
                "request_id":"fixture-request","sid":"fixture-sid"},
                "data":{"login_stop":"0","maintenance_message":"fixture-notice",
                "server_error":{"status":3,"message":"fixture-rejection"}}}""",
        ))

        val result = gateway(GameServer.CN_OPPO).loginAndLoadProfile(SdkSession("uid", "key"), "login-id")

        assertEquals(GameLoginResult.Rejected("fixture-rejection"), result)
        assertEquals(2, server.requestCount)
        server.takeRequest()
        assertEquals("11.4.0", server.takeRequest().getHeader("APP-VER"))
        assertEquals(
            "endpoint=source_ini/get_maintenance_status stage=MAINTENANCE http_status=200 " +
                "result_code=204 server_error_status=3 sid_sent=false sid_received=true " +
                "app_version=11.4.0 platform_id=4 store_url_present=true store_version=11.10.0 " +
                "maintenance_message_present=true login_stop=0",
            lastGatewayDiagnostic(),
        )
    }

    @Test
    fun `maintenance notices and login stops are logged even without a server error`() = runTest {
        server.enqueue(serverIndexResponse())
        server.enqueue(jsonResponse(
            """{"data_headers":{"result_code":1,"store_url":null},"data":{"maintenance_message":"维护公告内容"}}""",
        ))
        val session = SdkSession("uid", "key")
        assertEquals(GameLoginResult.Maintenance("维护公告内容"), gateway().loginAndLoadProfile(session, "login-id"))
        val notice = lastGatewayDiagnostic()
        assertTrue(notice.endsWith("platform_id=2 store_url_present=false maintenance_message_present=true login_stop=unknown"))
        assertFalse(notice.contains("维护公告内容"))

        server.enqueue(serverIndexResponse())
        server.enqueue(jsonResponse(
            """{"data_headers":{"result_code":1,"store_url":"https://fixture-host/app?key=gzlj_99.9.9.apk"},
                "data":{"login_stop":1,"maintenance_message":null}}""",
        ))
        assertEquals(GameLoginResult.Rejected("游戏服务器暂时停止登录"), gateway().loginAndLoadProfile(session, "login-id"))
        assertTrue(lastGatewayDiagnostic().endsWith("store_url_present=true maintenance_message_present=false login_stop=1"))
        assertEquals(4, server.requestCount)
    }

    @Test
    fun `malformed optional maintenance fields cannot mask the server rejection`() = runTest {
        server.enqueue(serverIndexResponse())
        server.enqueue(jsonResponse(
            """{"data_headers":{"result_code":204,"store_url":{"url":"fixture-store"}},
                "data":{"login_stop":"fixture-stop","maintenance_message":[],"server_error":{"status":3,"message":"blocked"}}}""",
        ))
        val result = gateway().loginAndLoadProfile(SdkSession("uid", "key"), "login-id")
        assertEquals(GameLoginResult.Rejected("blocked"), result)
        assertTrue(lastGatewayDiagnostic().endsWith("store_url_present=false maintenance_message_present=false login_stop=unknown"))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `logs allowlisted transport diagnostics for an HTTP failure`() = runTest {
        server.enqueue(serverIndexResponse())
        server.enqueue(
            MockResponse().setResponseCode(503)
                .setHeader("SID", "fixture-http-response-sid")
                .setBody("fixture-http-error-body"),
        )

        val result = gateway().loginAndLoadProfile(SdkSession("sdk-uid", "sdk-access"), "login-id")

        assertTrue(result is GameLoginResult.NetworkFailure)
        assertEquals(
            "endpoint=source_ini/get_maintenance_status stage=MAINTENANCE http_status=503 " +
                "sid_sent=false sid_received=true app_version=11.4.0 platform_id=2",
            lastGatewayDiagnostic(),
        )
        val log = AppLogger.snapshot().decodeToString()
        assertFalse(log.contains("fixture-http-response-sid"))
        assertFalse(log.contains("fixture-http-error-body"))
    }

    private fun gateway(
        gameServer: GameServer = GameServer.CN_BILIBILI,
        channelId: String = "1",
        catalogProvider: () -> LabyrinthNpcCatalog = LabyrinthNpcCatalogLoader::loadBundled,
    ): BilibiliGameProtocolGateway {
        val endpoint = if (gameServer.isChannelServer) {
            BilibiliGameGatewayFactory.ChannelEndpoint.CHANNEL_UO
        } else {
            BilibiliGameGatewayFactory.ChannelEndpoint.BILIBILI
        }
        return BilibiliGameProtocolGateway(
            client = okhttp3.OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            bootstrapEndpoint = server.url("/"),
            profile = GameProtocolProfile(
                appVersion = "11.4.0",
                headers = mapOf(
                    "APP-VER" to "11.4.0",
                    "RES-VER" to "10002200",
                    "PLATFORM-ID" to endpoint.platformId,
                    "CHANNEL-ID" to channelId,
                ),
            ),
            codec = codec,
            crypto = crypto,
            npcCatalogProvider = catalogProvider,
            nowEpochMs = { 42L },
        )
    }

    private fun nativeCoordinator(
        gameServer: GameServer,
        registry: GameSessionRegistry,
        onLoginSucceeded: suspend (Long, GameAccountProfile, AccountRosterSyncResult?) -> Unit,
    ): BilibiliNativeLoginCoordinator {
        val store = InMemorySdkSessionStore()
        val sdk = object : BilibiliSdkGateway {
            override suspend fun login(credentials: SdkLoginCredentials, captcha: CaptchaSolution?): SdkLoginResult =
                SdkLoginResult.Success(SdkSession("fixture-sdk-uid", "fixture-sdk-access"))

            override suspend fun startCaptcha(): SdkCaptchaResult =
                SdkCaptchaResult.Ready(CaptchaChallenge("fixture-gt", "fixture-challenge", "fixture-gt-user", "2"))
        }
        val gateway = gateway(gameServer)
        return BilibiliNativeLoginCoordinator(
            sdkCoordinatorProvider = {
                check(!gameServer.isChannelServer)
                BilibiliLoginCoordinator(sdk, store)
            },
            sdkGatewayProvider = { sdk },
            sessionStore = store,
            gameGatewayFor = { requestedServer ->
                assertEquals(gameServer, requestedServer)
                gateway
            },
            gameSessionRegistry = registry,
            onLoginSucceeded = onLoginSucceeded,
        )
    }

    private fun rosterFixture() = listOf(
        mapOf(
            "id" to 100101L,
            "unit_level" to 220L,
            "unique_equip_slot" to listOf(
                mapOf("id" to 1001011L, "is_slot" to 1L, "enhancement_level" to 30L, "rank" to 2L),
            ),
        ),
        mapOf(
            "id" to "180701",
            "unique_equip_slot" to listOf(mapOf("id" to 1807011L, "is_slot" to 0L, "enhancement_level" to 30L)),
        ),
        mapOf(
            "id" to 100301L,
            "unique_equip_slot" to listOf(mapOf("id" to 1003012L, "is_slot" to true, "enhancement_level" to 0L)),
        ),
    )

    private fun lastGatewayDiagnostic(): String = AppLogger.snapshot().decodeToString().lineSequence()
        .last { " BilibiliGameProtocol: " in it }
        .substringAfter(" BilibiliGameProtocol: ")

    private fun protocolDispatcher(
        risk: Boolean,
        loadFields: Map<String, Any?> = emptyMap(),
        sid: String = "server-session",
    ) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
            "/source_ini/index?format=json" -> serverIndexResponse()
            "/source_ini/get_maintenance_status?format=json" -> maintenanceResponse()
            "/tool/sdk_login" -> encryptedResponse(
                data = mapOf("server_error" to null, "is_risk" to risk),
                requestId = "request-1",
                viewerId = "987654321",
                sid = sid,
            )
            "/check/game_start" -> encryptedResponse(
                data = mapOf("server_error" to null, "now_tutorial" to true),
                requestId = "request-2",
                viewerId = "987654321",
            )
            "/load/index" -> encryptedResponse(
                data = mapOf(
                    "server_error" to null,
                    "user_info" to mapOf(
                        "viewer_id" to 987654321L,
                        "user_name" to "测试玩家",
                        "team_level" to 88L,
                    ),
                ) + loadFields,
                requestId = "request-3",
                viewerId = "987654321",
            )
            else -> MockResponse().setResponseCode(404)
        }
    }

    private fun serverIndexResponse(sid: String? = null): MockResponse {
        val sidField = if (sid == null) "" else ",\"sid\":\"$sid\""
        return jsonResponse(
            """{"data_headers":{"result_code":1$sidField},"data":{"server":["${server.url("/")}"],"server_error":null}}""",
        )
    }

    private fun maintenanceResponse() = jsonResponse(
        checkNotNull(javaClass.getResource("/bilibili/game_maintenance.json")).readText(),
    )

    private fun jsonResponse(body: String) = MockResponse()
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private fun encryptedResponse(
        data: Map<String, Any?>,
        requestId: String,
        viewerId: String,
        sid: String? = null,
        resultCode: Long = 1L,
    ): MockResponse {
        val headers = linkedMapOf<String, Any?>(
            "result_code" to resultCode,
            "request_id" to requestId,
            "viewer_id" to viewerId,
            "servertime" to 1_700_000_000L,
        )
        if (sid != null) headers["sid"] = sid
        val envelope = mapOf("data_headers" to headers, "data" to data)
        val encrypted = crypto.encryptResponseForTest(codec.encode(envelope), responseKey)
        return MockResponse().setBody(Buffer().write(encrypted))
    }

    private class FixedSecureRandom : SecureRandom() {
        override fun nextInt(bound: Int): Int = 0
    }
}

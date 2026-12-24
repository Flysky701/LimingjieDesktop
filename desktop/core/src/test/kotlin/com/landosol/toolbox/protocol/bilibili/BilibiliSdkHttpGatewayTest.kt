package com.landosol.toolbox.protocol.bilibili

import java.security.KeyPairGenerator
import java.util.Base64
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BilibiliSdkHttpGatewayTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `captcha response is mapped without leaking plaintext password`() = runTest {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val publicPem = "-----BEGIN PUBLIC KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(keyPair.public.encoded) +
            "\n-----END PUBLIC KEY-----"
        server.enqueue(
            MockResponse().setBody(
                """{"code":0,"hash":"fixture-hash","rsa_key":${Json.encodeToString(publicPem)}}""",
            ),
        )
        server.enqueue(
            MockResponse().setBody(
                fixture("bilibili/sdk_login_captcha_required.json"),
            ),
        )
        val gateway = BilibiliSdkHttpGateway(
            client = OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            endpoint = server.url("/"),
            requestProfile = BilibiliSdkRequestProfile.fixture(),
            signer = BilibiliSdkSigner("fixture-secret"),
            json = Json { ignoreUnknownKeys = true },
            epochSeconds = { 1234L },
        )

        val result = gateway.login(SdkLoginCredentials("fixture-user", "plain-password"))

        assertTrue(result is SdkLoginResult.CaptchaRequired)
        val rsaRequest = server.takeRequest()
        val loginRequest = server.takeRequest()
        assertTrue(rsaRequest.path.orEmpty().endsWith("/api/client/rsa"))
        assertTrue(loginRequest.path.orEmpty().endsWith("/api/client/login"))
        val body = loginRequest.body.readUtf8()
        assertTrue(body.contains("user_id=fixture-user"))
        assertTrue(body.contains("sign="))
        assertFalse(body.contains("plain-password"))
    }

    @Test
    fun `captcha initialization accepts numeric and string types and defaults when absent`() = runTest {
        val response = fixture("bilibili/sdk_captcha_ready.json")
        val gateway = BilibiliSdkHttpGateway(
            client = OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            endpoint = server.url("/"),
            requestProfile = BilibiliSdkRequestProfile.fixture(),
            signer = BilibiliSdkSigner("fixture-secret"),
            json = Json { ignoreUnknownKeys = true },
            epochSeconds = { 1234L },
        )

        val cases = listOf(
            response to "1",
            response.replace("\"captcha_type\": 1", "\"captcha_type\": \"2\"") to "2",
            response.replace("\"captcha_type\": 1,", "") to "1",
        )
        for ((body, expectedType) in cases) {
            server.enqueue(MockResponse().setBody(body))
            val result = gateway.startCaptcha() as SdkCaptchaResult.Ready
            assertEquals("fixture-gt", result.challenge.gt)
            assertEquals(expectedType, result.challenge.captchaType)
            assertTrue(server.takeRequest().path.orEmpty().endsWith("/api/client/start_captcha"))
        }
    }

    @Test
    fun `login fields propagate captcha type challenge and seccode from solution`() {
        val fields = BilibiliSdkRequestProfile.fixture().loginFields(
            credentials = SdkLoginCredentials("u", "p"),
            encryptedPassword = "enc",
            captcha = CaptchaSolution(
                challenge = "solved-c",
                gtUserId = "gt-u",
                validate = "val-1",
                seccode = "val-1|alt",
                captchaType = "2",
            ),
        )
        assertEquals("solved-c", fields["challenge"])
        assertEquals("gt-u", fields["gt_user_id"])
        assertEquals("val-1", fields["validate"])
        assertEquals("val-1|alt", fields["seccode"])
        assertEquals("2", fields["captcha_type"])
    }

    @Test
    fun `captcha errors distinguish transport content missing fields and server rejection`() = runTest {
        val gateway = BilibiliSdkHttpGateway(OkHttpClient(), server.url("/"), BilibiliSdkRequestProfile.fixture(),
            BilibiliSdkSigner("fixture-secret"), Json { ignoreUnknownKeys = true }, { 1234L })
        server.enqueue(MockResponse().setResponseCode(503).setBody("internal details"))
        val http = (gateway.startCaptcha() as SdkCaptchaResult.NetworkFailure).message
        assertTrue(http, "HTTP 503" in http)
        assertFalse("internal details" in http)
        for ((reply, expected) in listOf(
            MockResponse().setBody("<html>internal details</html>") to "HTML",
            MockResponse().setBody("not-json") to "JSON",
            MockResponse().setBody("""{"code":0}""") to "gt, challenge, gt_user_id",
            MockResponse().setBody("""{"code":0,"gt":"site","challenge":null}""") to "challenge, gt_user_id",
            MockResponse().setBody("{}") to "code",
        )) {
            server.enqueue(reply)
            val message = (gateway.startCaptcha() as SdkCaptchaResult.ProtocolFailure).message
            assertTrue(message, expected in message)
            assertFalse("internal details" in message)
        }
        server.enqueue(MockResponse().setBody("""{"code":403,"server_message":"服务暂不可用"}"""))
        val rejection = gateway.startCaptcha() as SdkCaptchaResult.Rejected
        assertEquals(403, rejection.code)
        assertTrue(rejection.message, "403" in rejection.message && "服务暂不可用" in rejection.message)
    }

    private fun fixture(path: String): String = checkNotNull(javaClass.classLoader?.getResource(path)) {
        "Missing fixture $path"
    }.readText()
}

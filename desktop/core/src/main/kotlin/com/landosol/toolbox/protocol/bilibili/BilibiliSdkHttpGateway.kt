package com.landosol.toolbox.protocol.bilibili

import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.core.logging.LogRedactor
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

class BilibiliSdkHttpGateway(
    private val client: OkHttpClient,
    private val endpoint: HttpUrl,
    private val requestProfile: BilibiliSdkRequestProfile,
    private val signer: BilibiliSdkSigner,
    private val json: Json,
    private val epochSeconds: () -> Long,
    private val passwordEncryptor: RsaPasswordEncryptor = RsaPasswordEncryptor(),
    private val dispatcher: CoroutineContext = Dispatchers.IO,
) : BilibiliSdkGateway {
    override suspend fun login(
        credentials: SdkLoginCredentials,
        captcha: CaptchaSolution?,
    ): SdkLoginResult = withContext(dispatcher) {
        var stage = "rsa"
        try {
            val rsa = post<RsaResponse>(RSA_PATH, requestProfile.rsaFields())
            if (rsa.code != SUCCESS) return@withContext SdkLoginResult.Rejected(rsa.code, rejection(rsa.code, rsa.message, rsa.serverMessage))
            missingFields("hash" to rsa.hash, "rsa_key" to rsa.rsaKey)?.let { return@withContext SdkLoginResult.ProtocolFailure(it) }
            stage = "encrypt"
            val encryptedPassword = passwordEncryptor.encrypt(rsa.hash.orEmpty(), credentials.password, rsa.rsaKey.orEmpty())
            stage = "login"
            val response = post<LoginResponse>(
                LOGIN_PATH,
                requestProfile.loginFields(credentials, encryptedPassword, captcha),
            )
            val uid = response.uidValue()
            val missing = missingFields("uid" to uid, "access_key" to response.accessKey)
            when {
                response.code == SUCCESS && missing == null -> SdkLoginResult.Success(SdkSession(uid, response.accessKey.orEmpty()))
                response.code == CAPTCHA_REQUIRED || response.needCaptcha() -> SdkLoginResult.CaptchaRequired
                response.code == SUCCESS -> SdkLoginResult.ProtocolFailure(requireNotNull(missing))
                else -> SdkLoginResult.Rejected(response.code, rejection(response.code, response.message, response.serverMessage))
            }
        } catch (failure: ResponseError) {
            SdkLoginResult.ProtocolFailure(failure.detail)
        } catch (failure: HttpFailure) {
            SdkLoginResult.NetworkFailure("SDK 登录请求失败（HTTP ${failure.status}）")
        } catch (failure: IOException) {
            SdkLoginResult.NetworkFailure("网络连接失败")
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            AppLogger.w("BilibiliSdk", "B服 SDK 登录阶段 $stage 异常：${failure.javaClass.simpleName}")
            SdkLoginResult.ProtocolFailure("登录响应无法解析")
        }
    }

    override suspend fun startCaptcha(): SdkCaptchaResult = withContext(dispatcher) {
        try {
            val response = post<CaptchaResponse>(CAPTCHA_PATH, requestProfile.captchaFields())
            if (response.code != SUCCESS) return@withContext SdkCaptchaResult.Rejected(
                response.code, rejection(response.code, response.message, response.serverMessage),
            )
            missingFields("gt" to response.gt, "challenge" to response.challenge, "gt_user_id" to response.gtUserId)?.let {
                return@withContext SdkCaptchaResult.ProtocolFailure(it)
            }
            SdkCaptchaResult.Ready(CaptchaChallenge(
                gt = response.gt.orEmpty(), challenge = response.challenge.orEmpty(), gtUserId = response.gtUserId.orEmpty(),
                captchaType = response.captchaTypeValue(),
            ))
        } catch (failure: ResponseError) {
            SdkCaptchaResult.ProtocolFailure(failure.detail)
        } catch (failure: HttpFailure) {
            SdkCaptchaResult.NetworkFailure("验证码请求失败（HTTP ${failure.status}）")
        } catch (failure: IOException) {
            SdkCaptchaResult.NetworkFailure("验证码初始化网络失败")
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            AppLogger.w("BilibiliSdk", "B服 SDK startCaptcha 阶段异常：${failure.javaClass.simpleName}")
            SdkCaptchaResult.ProtocolFailure("验证码响应无法解析")
        }
    }

    private inline fun <reified T> post(path: String, fields: LinkedHashMap<String, String>): T {
        val signed = signer.withSignature(fields, epochSeconds())
        val body = FormBody.Builder().apply {
            signed.forEach { (name, value) -> add(name, value) }
        }.build()
        val url = requireNotNull(endpoint.resolve(path)) { "Invalid SDK endpoint" }
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .post(body)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw HttpFailure(response.code)
            val payload = response.body?.string().orEmpty()
            val element = try { json.parseToJsonElement(payload) } catch (_: IllegalArgumentException) { null }
            if (element !is JsonObject) throw ResponseError(
                if (payload.trimStart().startsWith("<")) "SDK 返回了 HTML 页面，预期为 JSON"
                else "SDK 未返回有效的 JSON 对象",
            )
            if (element["code"] !is JsonPrimitive || element["code"]?.jsonPrimitive?.contentOrNull == null)
                throw ResponseError("SDK 响应缺少字段 code")
            return json.decodeFromJsonElement<T>(element)
        }
    }

    @Serializable
    private data class RsaResponse(
        val code: Int = -1,
        val hash: String? = null,
        @SerialName("rsa_key") val rsaKey: String? = null,
        val message: String? = null,
        @SerialName("server_message") val serverMessage: String? = null,
    )

    @Serializable
    private data class LoginResponse(
        val code: Int = -1,
        val uid: JsonElement? = null,
        @SerialName("access_key") val accessKey: String? = null,
        @SerialName("need_captch") val needCaptch: JsonElement? = null,
        val message: String? = null,
        @SerialName("server_message") val serverMessage: String? = null,
    ) {
        fun uidValue(): String = (uid as? JsonPrimitive)?.contentOrNull.orEmpty()

        fun needCaptcha(): Boolean = when (needCaptch?.jsonPrimitive?.contentOrNull?.lowercase()) {
            "true", "1" -> true
            else -> false
        }

    }

    @Serializable
    private data class CaptchaResponse(
        val code: Int = -1,
        val gt: String? = null,
        val challenge: String? = null,
        @SerialName("gt_user_id") val gtUserId: String? = null,
        @SerialName("captcha_type") val captchaType: JsonElement? = null,
        val message: String? = null,
        @SerialName("server_message") val serverMessage: String? = null,
    ) {
        fun captchaTypeValue(): String = (captchaType as? JsonPrimitive)?.contentOrNull ?: "1"

    }

    private class ResponseError(val detail: String) : Exception(detail)
    private class HttpFailure(val status: Int) : IOException()

    private fun missingFields(vararg fields: Pair<String, String?>): String? {
        val missing = fields.filter { it.second.isNullOrBlank() }.map { it.first }
        return if (missing.isEmpty()) null else "SDK 响应缺少字段 ${missing.joinToString(", ")}"
    }

    private fun rejection(code: Int, message: String?, serverMessage: String?): String {
        val detail = LogRedactor.redact(message?.takeIf(String::isNotBlank) ?: serverMessage.orEmpty()).take(MAX_MESSAGE_LENGTH)
        return "SDK 拒绝请求（错误码 $code）" + if (detail.isBlank()) "" else "：$detail"
    }

    private companion object {
        const val SUCCESS = 0
        const val CAPTCHA_REQUIRED = 200000
        const val RSA_PATH = "api/client/rsa"
        const val LOGIN_PATH = "api/client/login"
        const val CAPTCHA_PATH = "api/client/start_captcha"
        const val USER_AGENT = "Mozilla/5.0 BSGameSDK"
        const val MAX_MESSAGE_LENGTH = 200
    }
}

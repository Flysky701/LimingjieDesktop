package com.landosol.toolbox.protocol.bilibili

import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.labyrinth.AccountRosterSyncResult
import com.landosol.toolbox.labyrinth.AccountRosterSyncStatus
import com.landosol.toolbox.labyrinth.LabyrinthNpcCatalog
import com.landosol.toolbox.labyrinth.LabyrinthNpcCatalogLoader
import com.landosol.toolbox.labyrinth.parseLoadIndexAccountRoster
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody

class BilibiliGameProtocolGateway(
    private val client: OkHttpClient,
    private val bootstrapEndpoint: HttpUrl,
    private val profile: GameProtocolProfile,
    private val codec: MessagePackCodec = MessagePackCodec(),
    private val crypto: GameProtocolCrypto = GameProtocolCrypto(),
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val campaignRandom: SecureRandom = SecureRandom(),
    private val npcCatalogProvider: () -> LabyrinthNpcCatalog = { LabyrinthNpcCatalogLoader.loadBundled() },
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
) : BilibiliGameGateway {
    override suspend fun loginAndLoadProfile(
        sdkSession: SdkSession,
        deviceSeed: String,
        captcha: CaptchaSolution?,
    ): GameLoginResult = withContext(Dispatchers.IO) {
        val state = ClientState(
            server = bootstrapEndpoint,
            headers = profile.headers.toMutableMap().apply { put("DEVICE-ID", md5Hex(deviceSeed)) },
        )
        try {
            discoverServer(state)
            loadMaintenance(state)
            val login = encryptedRequest(
                state = state,
                path = "tool/sdk_login",
                stage = Stage.SDK_LOGIN,
                fields = linkedMapOf(
                    "uid" to sdkSession.uid,
                    "access_key" to sdkSession.accessKey,
                    "platform" to (state.headers["PLATFORM-ID"] ?: "2"),
                    "channel_id" to (state.headers["CHANNEL-ID"] ?: "1"),
                    "challenge" to captcha?.challenge,
                    "validate" to captcha?.validate,
                    "seccode" to captcha?.seccode,
                    "captcha_type" to captcha?.captchaType?.ifBlank { "1" },
                    "image_token" to if (captcha == null) null else "",
                    "captcha_code" to if (captcha == null) null else "",
                ),
            )
            if (login.boolean("is_risk") == true) return@withContext GameLoginResult.RiskRequired

            val gameStart = encryptedRequest(
                state = state,
                path = "check/game_start",
                stage = Stage.GAME_START,
                fields = linkedMapOf(
                    "apptype" to 0L,
                    "campaign_data" to "",
                    "campaign_user" to (campaignRandom.nextInt(100_001) and -2).toLong(),
                ),
            )
            if (gameStart.boolean("now_tutorial") != true) {
                return@withContext GameLoginResult.Rejected("账号尚未完成新手教程")
            }

            val load = encryptedRequest(
                state = state,
                path = "load/index",
                stage = Stage.LOAD_INDEX,
                fields = linkedMapOf("carrier" to "OPPO"),
            )
            val user = load.map("user_info") ?: error("账号信息缺失")
            val viewerId = user.long("viewer_id") ?: state.viewerId.takeIf { it > 0 } ?: error("游戏 UID 缺失")
            val userName = user.string("user_name").orEmpty().ifBlank { "未命名玩家" }
            val teamLevel = user.long("team_level")?.toInt() ?: 0
            val accountProfile = GameAccountProfile(viewerId, userName, teamLevel, profile.appVersion)
            val rosterSync = parseAccountRosterSafely(load, viewerId, npcCatalogProvider, nowEpochMs)
            GameLoginResult.Success(accountProfile, ProtocolSession(state, accountProfile), rosterSync)
        } catch (failure: GameApiFailure) {
            val message = failure.message.orEmpty().ifBlank { "游戏服拒绝请求" }.take(MAX_MESSAGE_LENGTH)
            when {
                message.contains("维护") -> GameLoginResult.Maintenance(message)
                failure.stage == Stage.SDK_LOGIN -> GameLoginResult.SessionRejected(message)
                else -> GameLoginResult.Rejected(message)
            }
        } catch (failure: IOException) {
            GameLoginResult.NetworkFailure("游戏服务器网络请求失败")
        } catch (failure: Throwable) {
            if (failure is CancellationException || failure is Error) throw failure
            GameLoginResult.ProtocolFailure(
                failure.message.orEmpty().ifBlank { "游戏服务器响应无法解析" }.take(MAX_MESSAGE_LENGTH),
            )
        }
    }

    override suspend fun fetchAccountRoster(session: BilibiliGameSession): AccountRosterSyncResult =
        fetchAccountRosterFromSession(session, npcCatalogProvider, nowEpochMs)

    private fun discoverServer(state: ClientState) {
        val envelope = plainRequest(state, "source_ini/index?format=json", Stage.SERVER_DISCOVERY)
        val servers = envelope.data["server"]?.jsonArray.orEmpty().mapNotNull { item ->
            item.jsonPrimitive.content.trim().replace("\t", "").takeIf(String::isNotBlank)
        }
        require(servers.isNotEmpty()) { "游戏服务器列表为空" }
        val first = servers.first()
        state.server = (if (first.startsWith("http://") || first.startsWith("https://")) first else "https://$first")
            .toHttpUrl()
    }

    private fun loadMaintenance(state: ClientState) {
        val envelope = plainRequest(
            state,
            "source_ini/get_maintenance_status?format=json",
            Stage.MAINTENANCE,
        )
        envelope.data.string("required_manifest_ver")?.takeIf(String::isNotBlank)?.let {
            state.headers["MANIFEST-VER"] = it
        }
        envelope.data.string("res_ver")?.takeIf(String::isNotBlank)?.let {
            state.headers["RES-VER"] = it
        }
        val message = envelope.data.string("maintenance_message")
        if (!message.isNullOrBlank()) {
            envelope.diagnostic.logFailure()
            throw GameApiFailure(Stage.MAINTENANCE, message)
        }
        if (envelope.data.string("login_stop")?.toIntOrNull() == 1) {
            envelope.diagnostic.logFailure()
            throw GameApiFailure(Stage.MAINTENANCE, "游戏服务器暂时停止登录")
        }
    }

    private fun plainRequest(state: ClientState, path: String, stage: Stage): JsonEnvelope =
        withRequestDiagnostics(path, stage) { diagnostic ->
            val requestJson = buildJsonObject { put("viewer_id", state.viewerId.toString()) }
            val body = json.encodeToString(JsonObject.serializer(), requestJson)
                .toRequestBody(JSON_MEDIA_TYPE)
            val responseBytes = execute(state, path, body, diagnostic)
            val root = json.parseToJsonElement(responseBytes.toString(Charsets.UTF_8)).jsonObject
            val headers = root["data_headers"]?.jsonObject ?: error("响应头缺失")
            if (stage == Stage.MAINTENANCE) {
                diagnostic.recordMaintenance(headers, root["data"] as? JsonObject)
            }
            diagnostic.resultCode = (headers["result_code"] as? JsonPrimitive)?.longOrNull
            val sid = headers.string("sid")
            diagnostic.sidReceived = diagnostic.sidReceived || !sid.isNullOrBlank()
            updateState(state, sid, headers.string("request_id"), headers.string("viewer_id"))
            val data = root["data"]?.jsonObject ?: error("响应数据缺失")
            data["server_error"]?.takeUnless { it is JsonNull }?.jsonObject?.let { serverError ->
                diagnostic.serverErrorStatus = (serverError["status"] as? JsonPrimitive)?.longOrNull
                throw GameApiFailure(stage, serverError.string("message").orEmpty())
            }
            JsonEnvelope(diagnostic, data)
        }

    private fun encryptedRequest(
        state: ClientState,
        path: String,
        stage: Stage,
        fields: LinkedHashMap<String, Any?>,
    ): Map<Any?, Any?> = withRequestDiagnostics(path, stage) { diagnostic ->
        val key = crypto.createKey()
        val requestMap = LinkedHashMap<String, Any?>(fields.size + 1).apply {
            putAll(fields)
            put("viewer_id", crypto.encryptViewerId(state.viewerId, key))
        }
        val encrypted = crypto.encryptRequest(codec.encode(requestMap), key).toRequestBody(BINARY_MEDIA_TYPE)
        val responseBytes = execute(state, path, encrypted, diagnostic)
        val root = codec.decode(crypto.decryptResponse(responseBytes)).asMap()
        val headers = root.map("data_headers") ?: error("响应头缺失")
        diagnostic.resultCode = headers.string("result_code")?.toLongOrNull()
        val sid = headers.string("sid")
        diagnostic.sidReceived = diagnostic.sidReceived || !sid.isNullOrBlank()
        updateState(state, sid, headers.string("request_id"), headers.string("viewer_id"))
        val data = root.map("data") ?: error("响应数据缺失")
        data.map("server_error")?.let { serverError ->
            diagnostic.serverErrorStatus = serverError.string("status")?.toLongOrNull()
            throw GameApiFailure(stage, serverError.string("message").orEmpty())
        }
        data
    }

    private fun execute(
        state: ClientState,
        path: String,
        body: RequestBody,
        diagnostic: RequestDiagnostic,
    ): ByteArray {
        val url = state.server.resolve(path) ?: error("无效的游戏服务器地址")
        val builder = Request.Builder().url(url).post(body)
        state.headers.forEach { (name, value) ->
            if (!name.equals("Accept-Encoding", ignoreCase = true)) builder.header(name, value)
        }
        val request = builder.build()
        diagnostic.sidSent = request.header("SID") != null
        client.newCall(request).execute().use { response ->
            diagnostic.httpStatus = response.code
            diagnostic.sidReceived = response.header("SID") != null
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            return response.body?.bytes() ?: throw IOException("Empty response")
        }
    }

    private inline fun <T> withRequestDiagnostics(
        path: String,
        stage: Stage,
        request: (RequestDiagnostic) -> T,
    ): T {
        val diagnostic = RequestDiagnostic(path, stage)
        try {
            return request(diagnostic)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            diagnostic.logFailure()
            throw failure
        }
    }

    private fun updateState(state: ClientState, sid: String?, requestId: String?, viewerId: String?) {
        sid?.takeIf(String::isNotBlank)?.let { state.headers["SID"] = md5Hex("${it}c!SID!n") }
        requestId?.takeIf(String::isNotBlank)?.let { state.headers["REQUEST-ID"] = it }
        viewerId?.toLongOrNull()?.takeIf { it > 0 }?.let { state.viewerId = it }
    }

    private inner class ProtocolSession(
        private val state: ClientState,
        override val profile: GameAccountProfile,
    ) : BilibiliGameSession {
        private val mutex = Mutex()

        override suspend fun request(
            path: String,
            fields: LinkedHashMap<String, Any?>,
        ): GameSessionResult = withContext(Dispatchers.IO) {
            mutex.withLock {
                try {
                    val data = encryptedRequest(state, path, Stage.SESSION_REQUEST, fields)
                    GameSessionResult.Success(
                        data.entries.mapNotNull { (key, value) -> (key as? String)?.let { it to value } }.toMap(),
                    )
                } catch (failure: GameApiFailure) {
                    GameSessionResult.Rejected(
                        failure.message.orEmpty().ifBlank { "游戏服务器拒绝请求" }.take(MAX_MESSAGE_LENGTH),
                    )
                } catch (failure: IOException) {
                    val detail = failure.message.orEmpty().take(MAX_NETWORK_DETAIL_LENGTH)
                    GameSessionResult.NetworkFailure(
                        if (detail.isBlank()) "游戏服务器网络请求失败" else "游戏服务器网络请求失败：$detail",
                    )
                } catch (failure: Throwable) {
                    if (failure is CancellationException || failure is Error) throw failure
                    GameSessionResult.ProtocolFailure(
                        failure.message.orEmpty().ifBlank { "游戏服务器响应无法解析" }.take(MAX_MESSAGE_LENGTH),
                    )
                }
            }
        }
    }

    private fun md5Hex(value: String): String = MessageDigest.getInstance("MD5")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte) }

    private data class ClientState(
        var server: HttpUrl,
        var viewerId: Long = 0,
        val headers: MutableMap<String, String>,
    )

    private data class JsonEnvelope(
        val diagnostic: RequestDiagnostic,
        val data: JsonObject,
    )

    private inner class RequestDiagnostic(private val path: String, private val stage: Stage) {
        var httpStatus: Int? = null
        var resultCode: Long? = null
        var serverErrorStatus: Long? = null
        var sidSent = false
        var sidReceived = false
        private var maintenance: String? = null

        // Inspect optional hints independently of login decisions. Never retain the URL or notice.
        fun recordMaintenance(headers: JsonObject, data: JsonObject?) {
            val store = (headers["store_url"] as? JsonPrimitive)?.contentOrNull
            val file = store?.substringBefore('?')?.substringBefore('#')?.substringAfterLast('/')
            val version = file?.let { STORE_VERSION.find(it)?.groupValues?.get(1) }
            val notice = (data?.get("maintenance_message") as? JsonPrimitive)?.contentOrNull
            val stop = (data?.get("login_stop") as? JsonPrimitive)?.longOrNull?.takeIf { it == 0L || it == 1L }
            maintenance = buildString {
                append(" store_url_present=${!store.isNullOrBlank()}")
                version?.let { append(" store_version=$it") }
                append(" maintenance_message_present=${!notice.isNullOrBlank()}")
                append(" login_stop=${stop ?: "unknown"}")
            }
        }

        fun logFailure() {
            val endpoint = path.substringBefore('?').takeIf { it in LOGGED_ENDPOINTS } ?: "<unknown>"
            AppLogger.w("BilibiliGameProtocol", buildString {
                append("endpoint=$endpoint stage=$stage")
                httpStatus?.let { append(" http_status=$it") }
                resultCode?.let { append(" result_code=$it") }
                serverErrorStatus?.let { append(" server_error_status=$it") }
                append(" sid_sent=$sidSent sid_received=$sidReceived")
                if (stage == Stage.MAINTENANCE) {
                    val appVersion = profile.headers["APP-VER"]?.takeIf(APP_VERSION::matches)
                    val platform = profile.headers["PLATFORM-ID"]?.takeIf { it == "2" || it == "4" }
                    append(" app_version=${appVersion ?: "unknown"} platform_id=${platform ?: "unknown"}")
                    maintenance?.let { append(it) }
                }
            })
        }
    }

    private class GameApiFailure(
        val stage: Stage,
        message: String,
    ) : RuntimeException(message)

    private enum class Stage {
        SERVER_DISCOVERY,
        MAINTENANCE,
        SDK_LOGIN,
        GAME_START,
        LOAD_INDEX,
        SESSION_REQUEST,
    }

    private companion object {
        val APP_VERSION = Regex("""[0-9]{1,4}\.[0-9]{1,4}\.[0-9]{1,4}""")
        val STORE_VERSION = Regex("""(?:^|[_-])gzlj_(${APP_VERSION.pattern})(?=[_-]|\.apk$|$)""")
        val LOGGED_ENDPOINTS = setOf(
            "source_ini/index",
            "source_ini/get_maintenance_status",
            "tool/sdk_login",
            "check/game_start",
            "load/index",
            "labyrinth/top",
            "labyrinth/enter",
            "labyrinth/resume",
            "labyrinth/retire",
        )
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val BINARY_MEDIA_TYPE = "application/octet-stream".toMediaType()
        const val MAX_MESSAGE_LENGTH = 200
        const val MAX_NETWORK_DETAIL_LENGTH = 80
    }
}

suspend fun fetchAccountRosterFromSession(
    session: BilibiliGameSession,
    catalogProvider: () -> LabyrinthNpcCatalog = { LabyrinthNpcCatalogLoader.loadBundled() },
    nowEpochMs: () -> Long = System::currentTimeMillis,
): AccountRosterSyncResult = try {
    when (val response = session.request("load/index", linkedMapOf("carrier" to "OPPO"))) {
        is GameSessionResult.Success ->
            parseAccountRosterSafely(response.data.toMap(), session.profile.viewerId, catalogProvider, nowEpochMs)
        is GameSessionResult.Rejected, is GameSessionResult.NetworkFailure, is GameSessionResult.ProtocolFailure ->
            AccountRosterSyncResult(AccountRosterSyncStatus.REQUEST_FAILED, message = "角色列表请求失败")
    }
} catch (failure: Throwable) {
    if (failure is CancellationException || failure is Error) throw failure
    AccountRosterSyncResult(AccountRosterSyncStatus.REQUEST_FAILED, message = "角色列表请求失败")
}

private fun parseAccountRosterSafely(
    load: Map<Any?, Any?>,
    viewerId: Long,
    catalogProvider: () -> LabyrinthNpcCatalog,
    nowEpochMs: () -> Long,
): AccountRosterSyncResult = try {
    if (load.containsKey("unit_list")) {
        parseLoadIndexAccountRoster(load, catalogProvider(), viewerId, nowEpochMs())
    } else {
        AccountRosterSyncResult(AccountRosterSyncStatus.ABSENT)
    }
} catch (failure: Throwable) {
    if (failure is CancellationException || failure is Error) throw failure
    AccountRosterSyncResult(AccountRosterSyncStatus.EMPTY_OR_MALFORMED, message = "角色列表无法解析")
}

@Suppress("UNCHECKED_CAST")
private fun Any?.asMap(): Map<Any?, Any?> = this as? Map<Any?, Any?> ?: error("Expected MessagePack map")

@Suppress("UNCHECKED_CAST")
private fun Map<Any?, Any?>.map(key: String): Map<Any?, Any?>? = this[key] as? Map<Any?, Any?>

private fun Map<Any?, Any?>.string(key: String): String? = when (val value = this[key]) {
    is String -> value
    is Number -> value.toString()
    else -> null
}

private fun Map<Any?, Any?>.long(key: String): Long? = when (val value = this[key]) {
    is Number -> value.toLong()
    is String -> value.toLongOrNull()
    else -> null
}

private fun Map<Any?, Any?>.boolean(key: String): Boolean? = when (val value = this[key]) {
    is Boolean -> value
    is Number -> value.toInt() != 0
    else -> null
}

private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

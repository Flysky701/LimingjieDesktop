package com.landosol.toolbox.desktop.app.update

import com.landosol.toolbox.AppVersion
import com.landosol.toolbox.desktop.platform.UpdateSource
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * Checks application updates against Gitee and GitHub Releases APIs.
 *
 * In [UpdateSource.AUTO] mode, Gitee is queried first for domestic reachability and GitHub acts as
 * the automatic fallback whenever Gitee fails or has no eligible release yet.
 */
class AppUpdateChecker(
    private val client: OkHttpClient = defaultClient(),
    private val giteeApiBase: String = DEFAULT_GITEE_API_BASE,
    private val githubApiBase: String = DEFAULT_GITHUB_API_BASE,
    private val giteeRepo: String = DEFAULT_GITEE_REPO,
    private val githubRepo: String = DEFAULT_GITHUB_REPO,
    private val currentVersionProvider: () -> String = { AppVersion.name },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class CachedFeed(val etag: String, val body: String)
    private sealed interface ProviderAttempt {
        data class Loaded(val release: AppReleaseInfo?) : ProviderAttempt
        data class Failed(val reason: String) : ProviderAttempt
    }

    private val etagCache = ConcurrentHashMap<String, CachedFeed>()

    fun check(
        source: UpdateSource,
        includePrerelease: Boolean,
        currentVersion: String = currentVersionProvider(),
    ): AppUpdateState {
        val now = clock()
        val current = AppSemanticVersion.parse(currentVersion)
            ?: return AppUpdateState(
                status = AppUpdateStatus.FAILED,
                currentVersion = currentVersion,
                message = "当前版本号格式无法解析：$currentVersion",
                checkedAtMillis = now,
            )
        val providers = when (source) {
            UpdateSource.AUTO -> listOf(UpdateProvider.GITEE, UpdateProvider.GITHUB)
            UpdateSource.GITEE -> listOf(UpdateProvider.GITEE)
            UpdateSource.GITHUB -> listOf(UpdateProvider.GITHUB)
        }
        val failures = mutableListOf<Pair<UpdateProvider, String>>()
        var emptySuccess: UpdateProvider? = null
        var canTryGiteeTags = false

        for ((index, provider) in providers.withIndex()) {
            val hasFallback = index < providers.lastIndex
            when (val attempt = fetchReleases(provider, includePrerelease, currentVersion)) {
                is ProviderAttempt.Loaded -> {
                    val release = attempt.release
                    if (release == null) {
                        emptySuccess = provider
                        if (provider == UpdateProvider.GITEE) canTryGiteeTags = true
                        if (hasFallback) {
                            failures += provider to "暂无可用发行版"
                            continue
                        }
                        break
                    }
                    return evaluateRelease(provider, release, current, currentVersion, failures, now)
                }
                is ProviderAttempt.Failed -> failures += provider to attempt.reason
            }
        }

        // Gitee mirrors imported from GitHub sync git tags automatically even before Releases are created.
        val shouldFallbackToGiteeTags = canTryGiteeTags && (
            source == UpdateSource.GITEE ||
                (source == UpdateSource.AUTO && emptySuccess != UpdateProvider.GITHUB)
            )
        if (shouldFallbackToGiteeTags) {
            when (val tagAttempt = fetchGiteeTags(includePrerelease, currentVersion)) {
                is ProviderAttempt.Loaded -> {
                    val release = tagAttempt.release
                    if (release != null) {
                        return evaluateRelease(UpdateProvider.GITEE, release, current, currentVersion, failures, now)
                    }
                    emptySuccess = UpdateProvider.GITEE
                }
                is ProviderAttempt.Failed -> {
                    emptySuccess = null
                    failures += UpdateProvider.GITEE to "标签检查失败：${tagAttempt.reason}"
                }
            }
        }

        if (emptySuccess != null) {
            val fallbackDetail = failures
                .filter { it.first != emptySuccess }
                .takeIf { it.isNotEmpty() }
                ?.joinToString("；") { "${it.first.label}：${it.second}" }
            return AppUpdateState(
                status = AppUpdateStatus.UP_TO_DATE,
                currentVersion = currentVersion,
                checkedProvider = emptySuccess,
                message = "当前通道暂无可更新版本（${emptySuccess.label}）",
                checkedAtMillis = now,
                fallbackDetail = fallbackDetail,
            )
        }

        val reason = if (failures.size == 1) {
            val (provider, detail) = failures.single()
            "${provider.label} 更新检查失败：$detail"
        } else {
            val joined = failures.joinToString("；") { "${it.first.label}：${it.second}" }
            "更新检查失败（$joined）。如遇网络或代理异常，可在「网络与窗口」切换代理模式后重试。"
        }
        return AppUpdateState(
            status = AppUpdateStatus.FAILED,
            currentVersion = currentVersion,
            message = reason,
            checkedAtMillis = now,
        )
    }

    private fun evaluateRelease(
        provider: UpdateProvider,
        release: AppReleaseInfo,
        current: AppSemanticVersion,
        currentVersion: String,
        failures: List<Pair<UpdateProvider, String>>,
        now: Long,
    ): AppUpdateState {
        val latest = AppSemanticVersion.parse(release.version)
            ?: return AppUpdateState(
                status = AppUpdateStatus.FAILED,
                currentVersion = currentVersion,
                checkedProvider = provider,
                message = "${provider.label} 返回了无法解析的版本号：${release.version}",
                checkedAtMillis = now,
            )
        val fallbackDetail = failures.takeIf { it.isNotEmpty() }
            ?.joinToString("；") { "${it.first.label}：${it.second}" }
        val sourceSuffix = if (release.fromTagFallback) "${provider.label} 标签" else provider.label
        return if (latest > current) {
            AppUpdateState(
                status = AppUpdateStatus.UPDATE_AVAILABLE,
                currentVersion = currentVersion,
                release = release,
                checkedProvider = provider,
                message = "发现新版本 ${release.version}（来源：$sourceSuffix）",
                checkedAtMillis = now,
                fallbackDetail = fallbackDetail,
            )
        } else {
            AppUpdateState(
                status = AppUpdateStatus.UP_TO_DATE,
                currentVersion = currentVersion,
                release = release,
                checkedProvider = provider,
                message = "已是最新版本（当前 $currentVersion，最新 ${release.version} · $sourceSuffix）",
                checkedAtMillis = now,
                fallbackDetail = fallbackDetail,
            )
        }
    }

    private fun fetchReleases(
        provider: UpdateProvider,
        includePrerelease: Boolean,
        currentVersion: String,
    ): ProviderAttempt {
        val repoSlug = repoFor(provider)
        val url = endpointFor(provider, repoSlug)
        return fetchJson(provider, url, currentVersion) { body ->
            AppReleaseFeedParser.parseLatest(body, provider, repoSlug, includePrerelease)
        }
    }

    private fun fetchGiteeTags(
        includePrerelease: Boolean,
        currentVersion: String,
    ): ProviderAttempt {
        val url = "${giteeApiBase.trimEnd('/')}/repos/$giteeRepo/tags?sort=updated&direction=desc&page=1&per_page=$TAG_PAGE_SIZE"
        return fetchJson(UpdateProvider.GITEE, url, currentVersion) { body ->
            AppReleaseFeedParser.parseLatestFromGiteeTags(body, giteeRepo, includePrerelease)
        }
    }

    private fun fetchJson(
        provider: UpdateProvider,
        url: String,
        currentVersion: String,
        parse: (String) -> AppReleaseInfo?,
    ): ProviderAttempt {
        val cached = etagCache[url]
        val request = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", "LimingjieAssistant/$currentVersion")
            .header(
                "Accept",
                if (provider == UpdateProvider.GITHUB) "application/vnd.github+json" else "application/json",
            )
            .apply {
                if (provider == UpdateProvider.GITHUB) header("X-GitHub-Api-Version", "2022-11-28")
                if (cached != null) header("If-None-Match", cached.etag)
            }
            .build()

        return try {
            val body = client.newCall(request).execute().use { response ->
                when (response.code) {
                    304 -> cached?.body ?: return ProviderAttempt.Failed("缓存已失效（HTTP 304）")
                    200 -> {
                        val rawBody = readBoundedUtf8(response.body?.byteStream() ?: return ProviderAttempt.Failed("响应为空"))
                        response.header("ETag")?.trim()?.takeIf { it.isNotEmpty() }?.let { etag ->
                            etagCache[url] = CachedFeed(etag, rawBody)
                        }
                        rawBody
                    }
                    404 -> return ProviderAttempt.Failed("未找到公开仓库或发行版（HTTP 404）")
                    403, 429 -> {
                        val limited = response.code == 429 || response.header("X-RateLimit-Remaining") == "0"
                        return ProviderAttempt.Failed(
                            if (limited) "接口请求频率受限（HTTP ${response.code}）"
                            else "无权访问该仓库（HTTP ${response.code}）",
                        )
                    }
                    else -> return ProviderAttempt.Failed("HTTP ${response.code}")
                }
            }
            ProviderAttempt.Loaded(parse(body))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ProviderAttempt.Failed(classifyError(failure))
        }
    }

    private fun repoFor(provider: UpdateProvider): String = when (provider) {
        UpdateProvider.GITEE -> giteeRepo
        UpdateProvider.GITHUB -> githubRepo
    }

    private fun endpointFor(provider: UpdateProvider, repoSlug: String): String = when (provider) {
        UpdateProvider.GITEE -> "${giteeApiBase.trimEnd('/')}/repos/$repoSlug/releases?page=1&per_page=$PAGE_SIZE&direction=desc"
        UpdateProvider.GITHUB -> "${githubApiBase.trimEnd('/')}/repos/$repoSlug/releases?per_page=$PAGE_SIZE"
    }

    private fun readBoundedUtf8(input: java.io.InputStream): String {
        input.use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_RESPONSE_BYTES) {
                    throw IOException("响应内容超过大小上限")
                }
                output.write(buffer, 0, read)
            }
            return output.toString(Charsets.UTF_8)
        }
    }

    private fun classifyError(failure: Exception): String = when (failure) {
        is UnknownHostException -> "域名解析失败"
        is SocketTimeoutException -> "连接超时"
        is ConnectException -> "无法连接服务器"
        is SSLException -> "HTTPS 安全连接失败"
        is IllegalArgumentException -> failure.message ?: "发行版数据解析失败"
        else -> failure.message?.takeIf { it.isNotBlank() } ?: failure.javaClass.simpleName
    }

    companion object {
        const val DEFAULT_GITEE_API_BASE = "https://gitee.com/api/v5"
        const val DEFAULT_GITHUB_API_BASE = "https://api.github.com"
        const val DEFAULT_GITEE_REPO = "flysky701/limingjie-desktop"
        const val DEFAULT_GITHUB_REPO = "Flysky701/LimingjieDesktop"
        private const val PAGE_SIZE = 10
        private const val TAG_PAGE_SIZE = 20
        private const val MAX_RESPONSE_BYTES = 512 * 1024

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    }
}

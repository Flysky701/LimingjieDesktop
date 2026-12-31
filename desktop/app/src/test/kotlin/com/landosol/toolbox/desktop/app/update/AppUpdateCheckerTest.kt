package com.landosol.toolbox.desktop.app.update

import com.landosol.toolbox.desktop.app.control.ControlModelCodec
import com.landosol.toolbox.desktop.platform.DesktopSettings
import com.landosol.toolbox.desktop.platform.UpdateSource
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException

class AppUpdateCheckerTest {
    private val legacyJson = Json { ignoreUnknownKeys = true }

    private fun clientWith(handler: (Request) -> Response): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain -> handler(chain.request()) }.build()

    private fun jsonResponse(
        request: Request,
        code: Int,
        body: String = "",
        headers: Map<String, String> = emptyMap(),
    ): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("fixture")
        .apply { headers.forEach { (k, v) -> header(k, v) } }
        .body(body.toResponseBody())
        .build()

    @Test
    fun semanticVersionParsesTagsAndOrdersNumericPrereleases() {
        val versions = listOf(
            "desktop-v2.1.1-beta.2",
            "desktop-v2.1.1-beta.10",
            "desktop-v2.1.1",
            "v2.1.2-rc.1",
            "2.1.2",
            "desktop-v2.2.0-beta.1",
            "desktop-v2.2.0-beta.2",
            "2.2.0",
        ).map { requireNotNull(AppSemanticVersion.parse(it)) { "Failed to parse $it" } }

        for (index in 0 until versions.lastIndex) {
            assertTrue("${versions[index]} should be < ${versions[index + 1]}", versions[index] < versions[index + 1])
        }
        assertEquals(0, AppSemanticVersion.parse("2.1.1+meta1")!!.compareTo(AppSemanticVersion.parse("v2.1.1")!!))
        assertEquals("2.1.1-beta.8", AppSemanticVersion.parse("desktop-v2.1.1-beta.8")?.normalized)
        assertNull(AppSemanticVersion.parse(""))
        assertNull(AppSemanticVersion.parse("not-a-version"))
        assertNull(AppSemanticVersion.parse("2.1"))
    }

    @Test
    fun feedParserFiltersDraftsPrereleasesAndValidatesReleaseUrls() {
        val feed = """
            [
              {
                "tag_name": "desktop-v2.3.0",
                "name": "草稿版本",
                "draft": true,
                "prerelease": false,
                "html_url": "https://github.com/Flysky701/LimingjieDesktop/releases/tag/desktop-v2.3.0"
              },
              {
                "tag_name": "desktop-v2.2.0-beta.1",
                "name": "测试版（未勾选 prerelease）",
                "prerelease": false,
                "body": "beta notes",
                "html_url": "https://evil.example/phishing"
              },
              {
                "tag_name": "desktop-v2.1.5",
                "name": "2.1.5 正式版",
                "prerelease": false,
                "body": "line1\r\nline2",
                "published_at": "2026-12-09T00:00:00Z",
                "html_url": "http://github.com/Flysky701/LimingjieDesktop/releases/tag/desktop-v2.1.5"
              },
              {
                "tag_name": "desktop-v2.1.2",
                "name": "旧正式版",
                "prerelease": false,
                "html_url": "https://github.com/Flysky701/LimingjieDesktop/releases/tag/desktop-v2.1.2"
              }
            ]
        """.trimIndent()

        val stable = AppReleaseFeedParser.parseLatest(feed, UpdateProvider.GITHUB, "Flysky701/LimingjieDesktop", includePrerelease = false)
        assertNotNull(stable)
        assertEquals("2.1.5", stable!!.version)
        assertEquals("line1\nline2", stable.notes)
        assertFalse(stable.prerelease)
        // Non-HTTPS html_url is rejected and falls back to the trusted HTTPS tag URL.
        assertEquals("https://github.com/Flysky701/LimingjieDesktop/releases/tag/desktop-v2.1.5", stable.htmlUrl)

        val withBeta = AppReleaseFeedParser.parseLatest(feed, UpdateProvider.GITHUB, "Flysky701/LimingjieDesktop", includePrerelease = true)
        assertNotNull(withBeta)
        assertEquals("2.2.0-beta.1", withBeta!!.version)
        assertTrue(withBeta.prerelease)
        assertEquals("https://github.com/Flysky701/LimingjieDesktop/releases/tag/desktop-v2.2.0-beta.1", withBeta.htmlUrl)

        // Gitee payload without top-level html_url builds a safe Gitee tag URL.
        val giteeFeed = """[{"tag_name":"desktop-v2.2.0","name":"2.2.0","body":"Gitee 更新说明","created_at":"2026-12-09T08:00:00+08:00"}]"""
        val gitee = AppReleaseFeedParser.parseLatest(giteeFeed, UpdateProvider.GITEE, "flysky701/limingjie-desktop", includePrerelease = false)
        assertEquals("https://gitee.com/flysky701/limingjie-desktop/releases/tag/desktop-v2.2.0", gitee!!.htmlUrl)
        assertEquals("2026-12-09T08:00:00+08:00", gitee.publishedAt)
        assertFalse(gitee.fromTagFallback)

        // Gitee tags payload handles both annotated tags and lightweight tags (tagger = null).
        val giteeTags = """
            [
              {"name":"desktop-v2.2.0-beta.1","message":"","commit":{"date":"2026-12-09T01:00:00+08:00"},"tagger":null},
              {"name":"desktop-v2.1.5","message":"黎明界助手 2.1.5","commit":{"date":"2026-12-08T18:00:00+08:00"},"tagger":{"date":"2026-12-08T18:01:00+08:00"}}
            ]
        """.trimIndent()
        val stableTag = AppReleaseFeedParser.parseLatestFromGiteeTags(giteeTags, "flysky701/limingjie-desktop", includePrerelease = false)
        assertNotNull(stableTag)
        assertEquals("2.1.5", stableTag!!.version)
        assertTrue(stableTag.fromTagFallback)
        assertEquals("https://gitee.com/flysky701/limingjie-desktop/releases", stableTag.htmlUrl)
        assertEquals("2026-12-08T18:01:00+08:00", stableTag.publishedAt)
        assertTrue(stableTag.notes.contains("黎明界助手 2.1.5"))

        val betaTag = AppReleaseFeedParser.parseLatestFromGiteeTags(giteeTags, "flysky701/limingjie-desktop", includePrerelease = true)
        assertEquals("2.2.0-beta.1", betaTag!!.version)
        assertTrue(betaTag.prerelease)
        assertEquals("2026-12-09T01:00:00+08:00", betaTag.publishedAt)

        // Path traversal or other repo paths are rejected.
        assertFalse(AppReleaseFeedParser.isSafeReleaseUrl("https://github.com/Other/LimingjieDesktop/releases/tag/v2.2.0", UpdateProvider.GITHUB, "Flysky701/LimingjieDesktop"))
        assertFalse(AppReleaseFeedParser.isSafeReleaseUrl("https://github.com/Flysky701/LimingjieDesktop/releases/../evil", UpdateProvider.GITHUB, "Flysky701/LimingjieDesktop"))
        assertFalse(AppReleaseFeedParser.isSafeReleaseUrl("https://user@github.com/Flysky701/LimingjieDesktop/releases/tag/v2.2.0", UpdateProvider.GITHUB, "Flysky701/LimingjieDesktop"))
    }

    @Test
    fun autoModePrefersGiteeAndSkipsGitHubWhenGiteeSucceeds() {
        val calls = mutableListOf<String>()
        val client = clientWith { request ->
            val url = request.url.toString()
            calls += url
            assertTrue("Expected User-Agent header", !request.header("User-Agent").isNullOrBlank())
            if (url.startsWith("https://gitee.test")) {
                jsonResponse(request, 200, """[{"tag_name":"desktop-v2.2.0","name":"2.2.0","body":"来自 Gitee"}]""")
            } else {
                fail("GitHub should not be called when Gitee succeeds: $url")
                jsonResponse(request, 500)
            }
        }
        val checker = AppUpdateChecker(
            client = client,
            giteeApiBase = "https://gitee.test/api/v5",
            githubApiBase = "https://github.test",
            currentVersionProvider = { "2.1.1" },
            clock = { 1000L },
        )

        val state = checker.check(UpdateSource.AUTO, includePrerelease = false)
        assertEquals(AppUpdateStatus.UPDATE_AVAILABLE, state.status)
        assertEquals(UpdateProvider.GITEE, state.checkedProvider)
        assertEquals("2.2.0", state.release?.version)
        assertNull(state.fallbackDetail)
        assertEquals(1, calls.size)
        assertTrue(calls.single().contains("/repos/flysky701/limingjie-desktop/releases"))
        assertTrue(calls.single().contains("direction=desc"))
    }

    @Test
    fun giteeTagsServeAsFallbackWhenReleasesAreEmptyAndGitHubIsUnreachableOrGiteeOnly() {
        val giteeTagsBody = """[{"name":"desktop-v2.2.0","message":"桌面版 2.2.0","commit":{"date":"2026-12-09T02:00:00+08:00"},"tagger":null}]"""

        // AUTO: Gitee releases empty -> GitHub times out -> falls back to Gitee tags!
        val autoCalls = mutableListOf<String>()
        val autoClient = clientWith { request ->
            val url = request.url.toString()
            autoCalls += url
            when {
                url.contains("/releases") && url.startsWith("https://gitee.test") -> jsonResponse(request, 200, "[]")
                url.startsWith("https://github.test") -> throw SocketTimeoutException("github blocked")
                url.contains("/tags") && url.startsWith("https://gitee.test") -> jsonResponse(request, 200, giteeTagsBody)
                else -> jsonResponse(request, 404)
            }
        }
        val autoChecker = AppUpdateChecker(
            client = autoClient,
            giteeApiBase = "https://gitee.test/api/v5",
            githubApiBase = "https://github.test",
            currentVersionProvider = { "2.1.1" },
        )
        val autoState = autoChecker.check(UpdateSource.AUTO, includePrerelease = false)
        assertEquals(AppUpdateStatus.UPDATE_AVAILABLE, autoState.status)
        assertEquals(UpdateProvider.GITEE, autoState.checkedProvider)
        assertEquals("2.2.0", autoState.release?.version)
        assertTrue(autoState.release!!.fromTagFallback)
        assertEquals(3, autoCalls.size)

        // GITEE only: Gitee releases empty -> directly falls back to Gitee tags without touching GitHub!
        val giteeOnlyCalls = mutableListOf<String>()
        val giteeOnlyClient = clientWith { request ->
            val url = request.url.toString()
            giteeOnlyCalls += url
            when {
                url.contains("/releases") && url.startsWith("https://gitee.test") -> jsonResponse(request, 200, "[]")
                url.contains("/tags") && url.startsWith("https://gitee.test") -> jsonResponse(request, 200, giteeTagsBody)
                else -> {
                    fail("Unexpected call in GITEE mode: $url")
                    jsonResponse(request, 500)
                }
            }
        }
        val giteeOnlyChecker = AppUpdateChecker(
            client = giteeOnlyClient,
            giteeApiBase = "https://gitee.test/api/v5",
            githubApiBase = "https://github.test",
            currentVersionProvider = { "2.1.1" },
        )
        val giteeOnlyState = giteeOnlyChecker.check(UpdateSource.GITEE, includePrerelease = false)
        assertEquals(AppUpdateStatus.UPDATE_AVAILABLE, giteeOnlyState.status)
        assertEquals(UpdateProvider.GITEE, giteeOnlyState.checkedProvider)
        assertTrue(giteeOnlyState.release!!.fromTagFallback)
        assertEquals(2, giteeOnlyCalls.size)
    }

    @Test
    fun autoModeFallsBackToGitHubOnGitee404EmptyOrNetworkTimeout() {
        val scenarios = listOf(
            "404" to { req: Request -> jsonResponse(req, 404, """{"message":"Not Found"}""") },
            "empty" to { req: Request -> jsonResponse(req, 200, "[]") },
            "timeout" to { _: Request -> throw SocketTimeoutException("timed out") },
        )
        for ((name, giteeHandler) in scenarios) {
            val calls = mutableListOf<String>()
            val client = clientWith { request ->
                val url = request.url.toString()
                calls += url
                if (url.startsWith("https://gitee.test")) giteeHandler(request)
                else jsonResponse(request, 200, """[{"tag_name":"desktop-v2.2.0","name":"2.2.0","body":"来自 GitHub"}]""")
            }
            val checker = AppUpdateChecker(
                client = client,
                giteeApiBase = "https://gitee.test/api/v5",
                githubApiBase = "https://github.test",
                currentVersionProvider = { "2.1.1" },
            )
            val state = checker.check(UpdateSource.AUTO, includePrerelease = false)
            assertEquals("Scenario $name should fall back to GitHub", AppUpdateStatus.UPDATE_AVAILABLE, state.status)
            assertEquals("Scenario $name provider", UpdateProvider.GITHUB, state.checkedProvider)
            assertEquals("2.2.0", state.release?.version)
            assertNotNull("Scenario $name should record fallback detail", state.fallbackDetail)
            assertEquals(2, calls.size)
        }
    }

    @Test
    fun singleSourceModesAndDualFailureBehaveExplicitly() {
        val calls = mutableListOf<String>()
        val client = clientWith { request ->
            val url = request.url.toString()
            calls += url
            if (url.startsWith("https://gitee.test")) jsonResponse(request, 404)
            else jsonResponse(request, 403, headers = mapOf("X-RateLimit-Remaining" to "0"))
        }
        val checker = AppUpdateChecker(
            client = client,
            giteeApiBase = "https://gitee.test/api/v5",
            githubApiBase = "https://github.test",
            currentVersionProvider = { "2.1.1" },
        )

        val giteeOnly = checker.check(UpdateSource.GITEE, includePrerelease = false)
        assertEquals(AppUpdateStatus.FAILED, giteeOnly.status)
        assertEquals(1, calls.size)
        assertTrue(giteeOnly.message!!.contains("Gitee"))

        calls.clear()
        val githubOnly = checker.check(UpdateSource.GITHUB, includePrerelease = false)
        assertEquals(AppUpdateStatus.FAILED, githubOnly.status)
        assertEquals(1, calls.size)
        assertTrue(calls.single().startsWith("https://github.test"))
        assertTrue(githubOnly.message!!.contains("频率受限"))

        calls.clear()
        val bothFailed = checker.check(UpdateSource.AUTO, includePrerelease = false)
        assertEquals(AppUpdateStatus.FAILED, bothFailed.status)
        assertEquals(2, calls.size)
        assertTrue(bothFailed.message!!.contains("Gitee"))
        assertTrue(bothFailed.message!!.contains("GitHub"))
    }

    @Test
    fun etag304ReusesCachedFeedAcrossChannelChanges() {
        val feed = """
            [
              {"tag_name":"desktop-v2.2.0-beta.1","prerelease":true,"body":"beta"},
              {"tag_name":"desktop-v2.1.1","prerelease":false,"body":"stable"}
            ]
        """.trimIndent()
        var requestCount = 0
        var sawIfNoneMatch = false
        val client = clientWith { request ->
            requestCount++
            if (request.header("If-None-Match") == "\"etag-1\"") {
                sawIfNoneMatch = true
                jsonResponse(request, 304)
            } else {
                jsonResponse(request, 200, feed, headers = mapOf("ETag" to "\"etag-1\""))
            }
        }
        val checker = AppUpdateChecker(
            client = client,
            githubApiBase = "https://github.test",
            currentVersionProvider = { "2.1.1" },
        )

        val stable = checker.check(UpdateSource.GITHUB, includePrerelease = false)
        assertEquals(AppUpdateStatus.UP_TO_DATE, stable.status)
        assertEquals(1, requestCount)

        val beta = checker.check(UpdateSource.GITHUB, includePrerelease = true)
        assertEquals(AppUpdateStatus.UPDATE_AVAILABLE, beta.status)
        assertEquals("2.2.0-beta.1", beta.release?.version)
        assertTrue(sawIfNoneMatch)
        assertEquals(2, requestCount)
    }

    @Test
    fun updateStateAndLegacyDesktopSettingsRoundTripCleanly() {
        val state = AppUpdateState(
            status = AppUpdateStatus.UPDATE_AVAILABLE,
            currentVersion = "2.1.1",
            release = AppReleaseInfo(
                version = "2.2.0",
                tagName = "desktop-v2.2.0",
                title = "2.2.0",
                notes = "notes",
                htmlUrl = "https://github.com/Flysky701/LimingjieDesktop/releases/tag/desktop-v2.2.0",
                publishedAt = "2026-12-09T00:00:00Z",
                prerelease = false,
                provider = UpdateProvider.GITHUB,
            ),
            checkedProvider = UpdateProvider.GITHUB,
            message = "发现新版本 2.2.0（来源：GitHub）",
            checkedAtMillis = 12345L,
            fallbackDetail = "Gitee：HTTP 404",
        )
        val decoded = ControlModelCodec.decode<AppUpdateState>(ControlModelCodec.encode(state))
        assertEquals(state, decoded)

        val legacy = legacyJson.decodeFromString(
            DesktopSettings.serializer(),
            """{"adbPath":"C:/adb.exe","networkMode":"DIRECT"}""",
        )
        assertTrue(legacy.autoCheckUpdates)
        assertFalse(legacy.includePrereleaseUpdates)
        assertEquals(UpdateSource.AUTO, legacy.updateSource)
        assertEquals("", legacy.ignoredUpdateVersion)
    }
}

package com.landosol.toolbox.desktop.app.update

import com.landosol.toolbox.AppVersion
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.net.URLEncoder

@Serializable
enum class UpdateProvider(val label: String, val host: String) {
    GITEE("Gitee", "gitee.com"),
    GITHUB("GitHub", "github.com"),
}

@Serializable
enum class AppUpdateStatus {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    UPDATE_AVAILABLE,
    FAILED,
}

@Serializable
data class AppReleaseInfo(
    val version: String,
    val tagName: String,
    val title: String,
    val notes: String,
    val htmlUrl: String,
    val publishedAt: String = "",
    val prerelease: Boolean = false,
    val provider: UpdateProvider,
    val fromTagFallback: Boolean = false,
)

@Serializable
data class AppUpdateState(
    val status: AppUpdateStatus = AppUpdateStatus.IDLE,
    val currentVersion: String = AppVersion.name,
    val release: AppReleaseInfo? = null,
    val checkedProvider: UpdateProvider? = null,
    val message: String? = null,
    val checkedAtMillis: Long? = null,
    val fallbackDetail: String? = null,
)

data class AppSemanticVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val prerelease: List<String> = emptyList(),
) : Comparable<AppSemanticVersion> {
    val isPrerelease: Boolean get() = prerelease.isNotEmpty()
    val normalized: String
        get() = buildString {
            append(major).append('.').append(minor).append('.').append(patch)
            if (prerelease.isNotEmpty()) {
                append('-')
                append(prerelease.joinToString("."))
            }
        }

    override fun compareTo(other: AppSemanticVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        if (prerelease.isEmpty() && other.prerelease.isEmpty()) return 0
        if (prerelease.isEmpty()) return 1
        if (other.prerelease.isEmpty()) return -1
        val count = minOf(prerelease.size, other.prerelease.size)
        for (index in 0 until count) {
            val left = prerelease[index]
            val right = other.prerelease[index]
            if (left == right) continue
            val leftNumeric = left.all(Char::isDigit)
            val rightNumeric = right.all(Char::isDigit)
            return when {
                leftNumeric && rightNumeric -> compareUnsignedDigits(left, right)
                leftNumeric -> -1
                rightNumeric -> 1
                else -> left.compareTo(right)
            }
        }
        return prerelease.size.compareTo(other.prerelease.size)
    }

    override fun toString(): String = normalized

    companion object {
        private val TAG_PREFIX = Regex("^(?:desktop-)?v", RegexOption.IGNORE_CASE)
        private val VERSION_PATTERN = Regex(
            "^(\\d+)\\.(\\d+)\\.(\\d+)(?:-([0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*))?(?:\\+[0-9A-Za-z.-]+)?$",
        )

        fun parse(raw: String): AppSemanticVersion? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val stripped = TAG_PREFIX.replaceFirst(trimmed, "")
            val match = VERSION_PATTERN.matchEntire(stripped) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            val preRaw = match.groupValues[4]
            val prerelease = if (preRaw.isEmpty()) emptyList() else preRaw.split('.')
            return AppSemanticVersion(major, minor, patch, prerelease)
        }

        private fun compareUnsignedDigits(left: String, right: String): Int {
            val a = left.trimStart('0').ifEmpty { "0" }
            val b = right.trimStart('0').ifEmpty { "0" }
            if (a.length != b.length) return a.length.compareTo(b.length)
            return a.compareTo(b)
        }
    }
}

internal object AppReleaseFeedParser {
    private const val MAX_NOTES_LENGTH = 4_000
    private val UNSAFE_TAG_CHARS = Regex("[/\\\\?#\\s\\p{Cntrl}]")

    fun parseLatest(
        body: String,
        provider: UpdateProvider,
        repoSlug: String,
        includePrerelease: Boolean,
    ): AppReleaseInfo? {
        val root = try {
            Json.parseToJsonElement(body)
        } catch (failure: Exception) {
            throw IllegalArgumentException("发行版响应不是有效 JSON", failure)
        }
        val items = root as? JsonArray ?: throw IllegalArgumentException("发行版响应格式异常")
        var bestVersion: AppSemanticVersion? = null
        var bestRelease: AppReleaseInfo? = null
        for (element in items) {
            val item = element as? JsonObject ?: continue
            if (item.boolean("draft") == true) continue
            val tagName = item.string("tag_name")?.trim().orEmpty()
            val parsed = AppSemanticVersion.parse(tagName) ?: continue
            val isPrerelease = item.boolean("prerelease") == true || parsed.isPrerelease
            if (!includePrerelease && isPrerelease) continue
            if (bestVersion == null || parsed > bestVersion) {
                bestVersion = parsed
                bestRelease = AppReleaseInfo(
                    version = parsed.normalized,
                    tagName = tagName,
                    title = item.string("name")?.trim().takeUnless { it.isNullOrEmpty() } ?: tagName,
                    notes = normalizeNotes(item.string("body").orEmpty()),
                    htmlUrl = resolveSafeReleaseUrl(item.string("html_url"), provider, repoSlug, tagName),
                    publishedAt = (item.string("published_at") ?: item.string("created_at")).orEmpty().trim(),
                    prerelease = isPrerelease,
                    provider = provider,
                )
            }
        }
        return bestRelease
    }

    fun parseLatestFromGiteeTags(
        body: String,
        repoSlug: String,
        includePrerelease: Boolean,
    ): AppReleaseInfo? {
        val root = try {
            Json.parseToJsonElement(body)
        } catch (failure: Exception) {
            throw IllegalArgumentException("标签响应不是有效 JSON", failure)
        }
        val items = root as? JsonArray ?: throw IllegalArgumentException("标签响应格式异常")
        var bestVersion: AppSemanticVersion? = null
        var bestRelease: AppReleaseInfo? = null
        for (element in items) {
            val item = element as? JsonObject ?: continue
            val tagName = item.string("name")?.trim().orEmpty()
            val parsed = AppSemanticVersion.parse(tagName) ?: continue
            val isPrerelease = parsed.isPrerelease
            if (!includePrerelease && isPrerelease) continue
            if (bestVersion == null || parsed > bestVersion) {
                bestVersion = parsed
                val tagMessage = item.string("message").orEmpty().trim()
                val publishedAt = ((item["tagger"] as? JsonObject)?.string("date")
                    ?: (item["commit"] as? JsonObject)?.string("date")).orEmpty().trim()
                val summary = buildString {
                    if (tagMessage.isNotEmpty()) {
                        append(tagMessage)
                        append("\n\n")
                    }
                    append("通过 Gitee 镜像标签检测到新版本；若 Gitee 尚未发布对应发行版附件，请前往 GitHub 发布页下载便携包。")
                }
                bestRelease = AppReleaseInfo(
                    version = parsed.normalized,
                    tagName = tagName,
                    title = tagMessage.lineSequence().firstOrNull()?.trim().takeUnless { it.isNullOrEmpty() } ?: tagName,
                    notes = normalizeNotes(summary),
                    htmlUrl = "https://${UpdateProvider.GITEE.host}/$repoSlug/releases",
                    publishedAt = publishedAt,
                    prerelease = isPrerelease,
                    provider = UpdateProvider.GITEE,
                    fromTagFallback = true,
                )
            }
        }
        return bestRelease
    }

    internal fun resolveSafeReleaseUrl(
        candidate: String?,
        provider: UpdateProvider,
        repoSlug: String,
        tagName: String,
    ): String {
        val trimmed = candidate?.trim().orEmpty()
        if (trimmed.isNotEmpty() && isSafeReleaseUrl(trimmed, provider, repoSlug)) return trimmed
        return defaultReleaseUrl(provider, repoSlug, tagName)
    }

    internal fun isSafeReleaseUrl(url: String, provider: UpdateProvider, repoSlug: String): Boolean {
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return false
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (!uri.host.equals(provider.host, ignoreCase = true)) return false
        if (uri.port != -1 || uri.userInfo != null) return false
        val path = uri.rawPath ?: return false
        if (path.contains("..") || path.contains('\\')) return false
        val prefix = "/$repoSlug/releases"
        return path.equals(prefix, ignoreCase = true) || path.startsWith("$prefix/", ignoreCase = true)
    }

    internal fun defaultReleaseUrl(provider: UpdateProvider, repoSlug: String, tagName: String): String {
        val base = "https://${provider.host}/$repoSlug/releases"
        if (tagName.isBlank() || UNSAFE_TAG_CHARS.containsMatchIn(tagName) || tagName.contains("..")) {
            return base
        }
        val encoded = URLEncoder.encode(tagName, Charsets.UTF_8).replace("+", "%20")
        return "$base/tag/$encoded"
    }

    private fun normalizeNotes(raw: String): String {
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.length <= MAX_NOTES_LENGTH) return normalized
        return normalized.take(MAX_NOTES_LENGTH).trimEnd() + "\n\n…（更多更新说明请前往发布页查看）"
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.boolean(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
}

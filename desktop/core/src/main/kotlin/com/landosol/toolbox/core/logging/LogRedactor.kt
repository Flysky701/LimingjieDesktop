package com.landosol.toolbox.core.logging

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

object LogRedactor {
    private const val REDACTED = "<redacted>"
    private const val COMPOUND_PREFIX = """(?:[A-Za-z0-9]+[_-])+"""
    private const val COMPOUND_SECRET_SUFFIX = "password|passwd|access[_-]?key|access[_-]?token|refresh[_-]?token|" +
        "token|login[_-]?id|session[_-]?key|secret"
    private const val STANDALONE_SECRET_KEYS = "pwd|validate|seccode|sessdata|bili[_-]?jct|sid"
    private const val SECRET_KEYS = "(?:$COMPOUND_PREFIX)?(?:$COMPOUND_SECRET_SUFFIX)|$STANDALONE_SECRET_KEYS"
    private const val AUTHORIZATION_KEYS = "(?:$COMPOUND_PREFIX)?authorization"
    private const val COOKIE_KEYS = "(?:$COMPOUND_PREFIX)?cookie"
    private const val QUOTED = """"(?:[^"\\]|\\[\s\S])*+"|'(?:[^'\\]|\\[\s\S])*+'"""
    private const val ESCAPED_QUOTED = """\\"(?:[^"\\]|\\\\\\"|\\\\\\\\|\\\\[^"\\]|\\[^"\\])*+\\"|\\'(?:[^'\\]|\\\\\\'|\\\\\\\\|\\\\[^'\\]|\\[^'\\])*+\\'"""
    private const val UNQUOTED = """[^\s,;}&]+"""
    private val secretKeyPattern = Regex(
        """^(?:$SECRET_KEYS|$AUTHORIZATION_KEYS|$COOKIE_KEYS|cookies|tokens|secrets|passwords)$""",
        RegexOption.IGNORE_CASE,
    )
    private val camelCaseSplit = Regex("""(?<=[a-z0-9])(?=[A-Z])|[_-]+""")
    private val secretSuffixWords = setOf(
        "password", "passwords", "passwd", "secret", "secrets",
        "token", "tokens", "authorization", "cookie", "cookies",
        "sessdata", "seccode",
    )
    private val secretPairSuffixes = setOf(
        "access_key", "session_key", "access_token", "refresh_token", "login_id", "bili_jct",
    )
    private val credentials = Regex(
        listOf(
            assignment(AUTHORIZATION_KEYS, """Digest[ \t]+[^\r\n]+|(?:(?:Bearer|Basic|Negotiate|NTLM|Token)[ \t]+)?$UNQUOTED"""),
            assignment(COOKIE_KEYS, """$UNQUOTED(?:;[ \t]*[^\s,;=}&]+=$UNQUOTED)*+"""),
            assignment(SECRET_KEYS, UNQUOTED),
        ).joinToString("|"),
        RegexOption.IGNORE_CASE,
    )
    private val encrypted = Regex("v1:[A-Za-z0-9+/=]{16,}")

    fun redact(text: String): String {
        val safe = credentials.replace(text) { match ->
            val (prefix, value) = match.groupValues.drop(1).filter(String::isNotEmpty)
            val replacement = when {
                value.length >= 4 && value.startsWith("\\\"") && value.endsWith("\\\"") -> "\\\"$REDACTED\\\""
                value.length >= 4 && value.startsWith("\\'") && value.endsWith("\\'") -> "\\'$REDACTED\\'"
                value.length >= 2 && value.first() == value.last() && (value.first() == '"' || value.first() == '\'') ->
                    "${value.first()}$REDACTED${value.first()}"
                else -> REDACTED
            }
            prefix + replacement
        }
        return encrypted.replace(safe, "<encrypted-redacted>")
    }

    internal fun redactJson(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.entries.associate { (key, value) ->
            redact(key) to if (isSecretJsonKey(key)) redactSecretJsonValue(key, value) else redactJson(value)
        })
        is JsonArray -> JsonArray(element.map(::redactJson))
        is JsonPrimitive -> if (element.isString) JsonPrimitive(redact(element.content)) else element
    }

    private fun isSecretJsonKey(key: String): Boolean {
        if (secretKeyPattern.matches(key)) return true
        val parts = camelCaseSplit.split(key).filter(String::isNotEmpty).map { it.lowercase() }
        if (parts.isEmpty()) return false
        val last = parts.last()
        if (last in secretSuffixWords) return true
        if (parts.size >= 2 && "${parts[parts.size - 2]}_$last" in secretPairSuffixes) return true
        return false
    }

    private fun redactSecretJsonValue(key: String, value: JsonElement): JsonElement = when (value) {
        is JsonPrimitive -> when {
            value is JsonNull -> value
            value.isString -> JsonPrimitive(REDACTED)
            value.content == "true" || value.content == "false" -> value
            key.equals("token", ignoreCase = true) -> value
            else -> JsonPrimitive(REDACTED)
        }
        is JsonArray -> JsonArray(value.map { redactSecretJsonValue(key, it) })
        is JsonObject -> JsonObject(value.entries.associate { (nestedKey, nestedValue) ->
            redact(nestedKey) to redactSecretJsonValue(key, nestedValue)
        })
    }

    private fun assignment(keys: String, unquoted: String): String =
        """((?<![A-Za-z0-9_-])(?:\\?["'])?(?:$keys)(?:\\?["'])?\s*[:=]\s*)($QUOTED|$ESCAPED_QUOTED|$unquoted)"""
}

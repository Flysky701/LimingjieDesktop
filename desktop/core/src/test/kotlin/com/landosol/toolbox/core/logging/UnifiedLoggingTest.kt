package com.landosol.toolbox.core.logging

import java.io.RandomAccessFile
import java.nio.file.Files
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UnifiedLoggingTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun redactsCredentialsAndDpapiInText() {
        val input = listOf(
            "password=pw", "PASSWD: 'quoted pw'", "access_key=ak", "access-token=at", "refresh_token=rt",
            "token=t", "loginId=account", "Authorization: Bearer header-token", "Cookie: sid=one; uid=two",
            "session_key=sk", "secret=\"quoted \\\"secret\\\" tail\"", "DPAPI v1:ABCDEFGHIJKLMNOPQRSTUVWXYZ12+/=",
            "\"password\":\"nested secret Authorization: Bearer another\"",
        )
        val expected = listOf(
            "password=<redacted>", "PASSWD: '<redacted>'", "access_key=<redacted>", "access-token=<redacted>",
            "refresh_token=<redacted>", "token=<redacted>", "loginId=<redacted>", "Authorization: <redacted>",
            "Cookie: <redacted>", "session_key=<redacted>", "secret=\"<redacted>\"", "DPAPI <encrypted-redacted>",
            "\"password\":\"<redacted>\"",
        )
        val result = LogRedactor.redact(input.joinToString("\n"))
        assertEquals(expected.joinToString("\n"), result)
        assertEquals(result, LogRedactor.redact(result))
    }

    @Test fun redactsBilibiliFieldsCompoundKeysEscapedJsonAndPreservesBenignWords() {
        val text = listOf(
            "pwd=secret-pwd",
            "validate=gt-val-123",
            "seccode=gt-val-123|jordan",
            "SESSDATA=sdata-xyz",
            "bili_jct=jct-xyz",
            "sid=sid-xyz",
            "X-Limingjie-Shared-Token: shared-secret-token",
            "Set-Cookie: SESSDATA=abc; bili_jct=def",
            "sdk_access_key=sdk-ak-999",
            """{\"password\":\"escaped-pw\",\"secret\":\"a\\\"b\",\"other\":\"keep\"}""",
            "outside=1 invalidated=true consider=2 bossId=101 side=left",
        ).joinToString("\n")
        val redacted = LogRedactor.redact(text)
        val lines = redacted.lines()
        assertEquals("pwd=<redacted>", lines[0])
        assertEquals("validate=<redacted>", lines[1])
        assertEquals("seccode=<redacted>", lines[2])
        assertEquals("SESSDATA=<redacted>", lines[3])
        assertEquals("bili_jct=<redacted>", lines[4])
        assertEquals("sid=<redacted>", lines[5])
        assertEquals("X-Limingjie-Shared-Token: <redacted>", lines[6])
        assertEquals("Set-Cookie: <redacted>", lines[7])
        assertEquals("sdk_access_key=<redacted>", lines[8])
        assertEquals("""{\"password\":\"<redacted>\",\"secret\":\"<redacted>\",\"other\":\"keep\"}""", lines[9])
        assertEquals("outside=1 invalidated=true consider=2 bossId=101 side=left", lines[10])
        assertEquals(redacted, LogRedactor.redact(redacted))
    }

    @Test fun redactsCompoundJsonKeysArraysAndNumericSecretsWhilePreservingBenignTokenCounter() {
        val payload = buildJsonObject {
            put("Set-Cookie", JsonArray(listOf(JsonPrimitive("SESSDATA=abc"), JsonPrimitive("bili_jct=def"))))
            put("X-Limingjie-Shared-Token", "shared-tok")
            put("sdk_access_key", "ak-1")
            put("gameSessionKey", "sk-1")
            put("login_id", 13800138000L)
            put("pwd", 654321L)
            put("sid", 987654L)
            put("token", "string-token-secret")
            put("routePreviewKey", "preview-key-keep")
            put("replayRunKey", "run-key-keep")
            put("bossId", 101L)
            put("roleRound", buildJsonObject {
                put("generation", 2L)
                put("token", 42L)
            })
        }
        val safe = LogRedactor.redactJson(payload).jsonObject
        assertEquals(listOf("<redacted>", "<redacted>"), safe.getValue("Set-Cookie").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("<redacted>", safe.getValue("X-Limingjie-Shared-Token").jsonPrimitive.content)
        assertEquals("<redacted>", safe.getValue("sdk_access_key").jsonPrimitive.content)
        assertEquals("<redacted>", safe.getValue("gameSessionKey").jsonPrimitive.content)
        assertEquals("<redacted>", safe.getValue("login_id").jsonPrimitive.content)
        assertEquals("<redacted>", safe.getValue("pwd").jsonPrimitive.content)
        assertEquals("<redacted>", safe.getValue("sid").jsonPrimitive.content)
        assertEquals("<redacted>", safe.getValue("token").jsonPrimitive.content)
        assertEquals("preview-key-keep", safe.getValue("routePreviewKey").jsonPrimitive.content)
        assertEquals("run-key-keep", safe.getValue("replayRunKey").jsonPrimitive.content)
        assertEquals(101L, safe.getValue("bossId").jsonPrimitive.long)
        assertEquals(42L, safe.getValue("roleRound").jsonObject.getValue("token").jsonPrimitive.long)
    }

    @Test fun rollsBeforeTheFileLimitAndKeepsFiveRedactedBackups() {
        val path = temporary.newFolder().toPath()
        val sink = RollingFileLogSink(path)
        val active = path.resolve("app.log")
        val limit = 10L * 1024 * 1024
        sink.write("rotation-0 secret=disk-fixture")
        for (generation in 1..6) {
            RandomAccessFile(active.toFile(), "rw").use { it.setLength(limit - 1) }
            sink.write("rotation-$generation secret=disk-fixture")
        }
        assertEquals("rotation-6 secret=<redacted>\n", Files.readString(active))
        for (backup in 1..5) {
            val file = path.resolve("app.$backup.log")
            assertEquals(limit - 1, Files.size(file))
            val expected = "rotation-${6 - backup} secret=<redacted>\n"
            val prefix = Files.newInputStream(file).use { it.readNBytes(expected.length).decodeToString() }
            assertEquals(expected, prefix)
        }
        assertFalse(Files.exists(path.resolve("app.6.log")))
        assertFalse(sink.snapshot().decodeToString().contains("disk-fixture"))
    }

    @Test fun snapshotCapsLinesAndUtf8Bytes() {
        val lineSink = RollingFileLogSink()
        repeat(4999) { lineSink.write("line-$it") }
        lineSink.write("line-4999\nline-5000\nline-5001")
        val lines = lineSink.snapshot().decodeToString().trimEnd().lines()
        assertEquals(5000, lines.size)
        assertEquals("line-2", lines.first())
        assertEquals("line-5001", lines.last())

        val byteSink = RollingFileLogSink()
        val body = "界".repeat(180_000)
        repeat(5) { byteSink.write("$it $body") }
        val snapshot = byteSink.snapshot()
        assertTrue(snapshot.size <= 2 * 1024 * 1024)
        assertEquals(listOf('2', '3', '4'), snapshot.decodeToString(throwOnInvalidSequence = true)
            .lineSequence().filter(String::isNotEmpty).map { it.first() }.toList())
        byteSink.write("long password=oversize-fixture ${body.repeat(4)}")
        val oversized = byteSink.snapshot()
        assertTrue(oversized.size <= 2 * 1024 * 1024)
        val truncated = oversized.decodeToString(throwOnInvalidSequence = true)
        assertTrue(truncated.startsWith("long password=<redacted> "))
        assertTrue(truncated.endsWith("…\n"))
    }

    @Test fun appLoggerFormatsActiveTraceAndClearsIt() {
        try {
            AppLogger.bindTrace("12345678-full-run-trace")
            assertEquals("12345678-full-run-trace", AppLogger.currentTraceId())
            AppLogger.e("TraceFixture", "trace marker password=message-fixture", IllegalStateException("secret=error-fixture"))
            AppLogger.clearTrace("previous-run-trace")
            assertEquals("12345678-full-run-trace", AppLogger.currentTraceId())
            AppLogger.clearTrace("12345678-full-run-trace")
            assertNull(AppLogger.currentTraceId())
            AppLogger.d("TraceFixture", "clear marker")

            val snapshot = AppLogger.snapshot().decodeToString()
            val lines = snapshot.lines().filter { "TraceFixture" in it }
            val pid = ProcessHandle.current().pid()
            val tid = Thread.currentThread().threadId()
            val prefix = """\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3} $pid $tid"""
            assertTrue(lines[0], Regex("""$prefix E \[trace=12345678-full-run-trace\] TraceFixture: trace marker password=<redacted>.*""").matches(lines[0]))
            assertTrue(snapshot.contains("IllegalStateException: secret=<redacted>"))
            assertFalse(snapshot.contains("message-fixture") || snapshot.contains("error-fixture"))
            assertTrue(lines[1], Regex("$prefix D TraceFixture: clear marker").matches(lines[1]))
        } finally {
            AppLogger.clearTrace()
        }
    }

    @Test fun telemetrySharesOneRedactedEventAndMirrorsItsOwnTraceAndDomain() {
        val first = mutableListOf<TelemetryEvent>()
        val second = mutableListOf<TelemetryEvent>()
        val event = TelemetryEvent(1_700_000_000_000L, "87654321-other-trace", "TelemetryFixture",
            TelemetryLevel.WARNING, "bus marker session_key=event-fixture")
        AppLogger.bindTrace("active-run")
        try {
            RunTelemetryBus.subscribe(first::add).use {
                RunTelemetryBus.subscribe(second::add).use {
                    RunTelemetryBus.publish(event)
                    AppLogger.i("TelemetryFixture", "direct marker")
                }
            }
            val safeEvent = event.copy(message = "bus marker session_key=<redacted>")
            assertEquals(listOf(safeEvent), first)
            assertEquals(listOf(safeEvent), second)
            assertSame(first.single(), second.single())
            assertEquals("active-run", AppLogger.currentTraceId())
            val logged = AppLogger.snapshot().decodeToString().lines().single { "bus marker" in it }
            assertTrue(logged, logged.endsWith("W [trace=87654321-other-trace] TelemetryFixture: ${safeEvent.message}"))
        } finally {
            AppLogger.clearTrace()
        }
    }
}

package com.landosol.toolbox.core.logging

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CrashLogWriterTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun writesRedactedCrashReportAndEnforcesBoundedRetention() {
        val logsDir = temporary.newFolder("logs").toPath()
        val cause = IllegalStateException("gateway failed access_key=secret-ak-123 password=secret-pw")
        val first = CrashLogWriter.write(
            logsDirectory = logsDir,
            source = "Worker:main token=src-secret",
            throwable = RuntimeException("wrapper SESSDATA=secret-cookie", cause),
            nowMillis = 1_700_000_000_000L,
            maxFiles = 3,
        )
        assertNotNull(first)
        val content = Files.readString(first!!)
        assertTrue(first.fileName.toString().startsWith("crash-"))
        assertTrue(first.fileName.toString().endsWith(".log"))
        assertTrue(content.contains("source=Worker:main token=<redacted>"))
        assertTrue(content.contains("message=wrapper SESSDATA=<redacted>"))
        assertTrue(content.contains("access_key=<redacted>"))
        assertTrue(content.contains("password=<redacted>"))
        for (secret in listOf("secret-ak-123", "secret-pw", "src-secret", "secret-cookie")) {
            assertFalse("Secret leaked into crash report: $secret", content.contains(secret))
        }

        // Write 4 more crashes so 5 total are created with maxFiles = 3.
        val written = mutableListOf(first)
        for (i in 1..4) {
            val file = CrashLogWriter.write(
                logsDirectory = logsDir,
                source = "Worker:$i",
                throwable = IllegalArgumentException("crash-$i"),
                nowMillis = 1_700_000_000_000L + i * 1_000L,
                maxFiles = 3,
            )
            assertNotNull(file)
            written.add(file!!)
        }

        val allFiles = Files.list(logsDir).use { it.toList() }
        assertEquals(3, allFiles.size)
        assertTrue(allFiles.none { it.fileName.toString().endsWith(".tmp") })
        val names = allFiles.map { it.fileName.toString() }.toSet()
        assertEquals(written.takeLast(3).map { it.fileName.toString() }.toSet(), names)
    }
}

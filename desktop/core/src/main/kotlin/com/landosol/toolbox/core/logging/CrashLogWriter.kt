package com.landosol.toolbox.core.logging

import com.landosol.toolbox.AppVersion
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

/** Writes redacted crash reports (`crash-*.log`) with bounded retention. */
object CrashLogWriter {
    const val DEFAULT_MAX_FILES = 20

    private val lock = Any()
    private val sequence = AtomicLong(0L)
    private val fileTimeFormat = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneId.systemDefault())
    private val headerTimeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS XXX").withZone(ZoneId.systemDefault())

    fun write(
        logsDirectory: Path,
        source: String,
        throwable: Throwable,
        nowMillis: Long = System.currentTimeMillis(),
        maxFiles: Int = DEFAULT_MAX_FILES,
    ): Path? = synchronized(lock) {
        try {
            Files.createDirectories(logsDirectory)
            val instant = Instant.ofEpochMilli(nowMillis)
            val pid = ProcessHandle.current().pid()
            val seq = sequence.incrementAndGet()
            val name = "crash-${fileTimeFormat.format(instant)}-$pid-${"%04d".format(seq)}.log"
            val target = logsDirectory.resolve(name)
            val temp = logsDirectory.resolve(".$name.tmp")
            val content = format(source, throwable, instant, pid)
            try {
                Files.writeString(temp, content, StandardCharsets.UTF_8)
                try {
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: UnsupportedOperationException) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                runCatching { Files.deleteIfExists(temp) }
            }
            prune(logsDirectory, maxFiles.coerceAtLeast(1))
            target
        } catch (_: Throwable) {
            null
        }
    }

    internal fun format(
        source: String,
        throwable: Throwable,
        instant: Instant,
        pid: Long = ProcessHandle.current().pid(),
        threadName: String = Thread.currentThread().name,
        traceId: String? = AppLogger.currentTraceId(),
    ): String {
        val stack = StringWriter().also { writer ->
            PrintWriter(writer).use { throwable.printStackTrace(it) }
        }.toString()
        val body = buildString {
            append("timestamp=").append(headerTimeFormat.format(instant)).append('\n')
            append("version=").append(AppVersion.display).append('\n')
            append("source=").append(LogRedactor.redact(source)).append('\n')
            append("thread=").append(LogRedactor.redact(threadName)).append('\n')
            append("pid=").append(pid).append('\n')
            append("traceId=").append(traceId ?: "none").append('\n')
            append("exception=").append(throwable.javaClass.name).append('\n')
            append("message=").append(LogRedactor.redact(throwable.message.orEmpty())).append('\n')
            append('\n')
            append(LogRedactor.redact(stack))
        }
        return body
    }

    private fun prune(logsDirectory: Path, maxFiles: Int) {
        val crashes = Files.list(logsDirectory).use { stream ->
            stream.filter { path ->
                Files.isRegularFile(path) &&
                    path.fileName.toString().startsWith("crash-") &&
                    path.fileName.toString().endsWith(".log")
            }.sorted(
                compareByDescending<Path> { runCatching { Files.getLastModifiedTime(it).toMillis() }.getOrDefault(0L) }
                    .thenByDescending { it.fileName.toString() },
            ).toList()
        }
        crashes.drop(maxFiles).forEach { old ->
            runCatching { Files.deleteIfExists(old) }
        }
    }
}

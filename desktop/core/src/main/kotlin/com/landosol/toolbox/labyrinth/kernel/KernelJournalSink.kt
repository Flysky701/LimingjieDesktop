package com.landosol.toolbox.labyrinth.kernel

import com.landosol.toolbox.core.logging.LogRedactor
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.Required
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement

@Serializable
data class KernelJournalSnapshot(
    @Required val schemaVersion: Int = 1,
    val traceId: String,
    val revision: Long,
    val eventCount: Long,
    val lastEventSeq: Long,
    val updatedAtMillis: Long,
)

data class LoadedKernelJournal(val snapshot: KernelJournalSnapshot, val events: List<KernelEvent>)

private val journalJson = Json { encodeDefaults = true }

class KernelJournalSink(
    private val journalDir: File,
    private val maxRetainedSessions: Int = DEFAULT_MAX_RETAINED_SESSIONS,
) : KernelEventSink, AutoCloseable {
    init {
        require(maxRetainedSessions > 0) { "maxRetainedSessions must be positive" }
    }
    private class Session(
        val traceId: String,
        val directory: File,
        val output: FileOutputStream,
        var snapshot: KernelJournalSnapshot,
    )

    private var session: Session? = null
    private var closed = false

    @Synchronized override fun append(event: KernelEvent) {
        check(!closed) { "Journal is closed" }
        val current = session?.takeIf { it.traceId == event.traceId } ?: openSession(event.traceId)
        val previous = current.snapshot
        require(event.eventSeq > previous.lastEventSeq) { "Journal eventSeq must increase" }
        val next = previous.copy(revision = previous.revision + 1, eventCount = previous.eventCount + 1,
            lastEventSeq = event.eventSeq, updatedAtMillis = event.timestampMillis)
        val line = (LogRedactor.redactJson(journalJson.encodeToJsonElement<KernelEvent>(event)).toString() + "\n")
            .toByteArray(Charsets.UTF_8)
        val offset = current.output.channel.size()
        try {
            current.output.write(line)
            current.output.flush()
            writeSnapshot(current.directory, next)
        } catch (failure: Exception) {
            // Keep the previous committed prefix if appending or publishing the snapshot failed.
            current.output.channel.truncate(offset)
            throw failure
        }
        current.snapshot = next
    }

    private fun openSession(traceId: String): Session {
        session?.output?.close()
        session = null
        val dir = sessionDirFor(journalDir, traceId)
        require(!Files.isSymbolicLink(dir.toPath())) { "Unexpected journal directory link" }
        Files.createDirectories(dir.toPath())
        cleanupOrphanedTempSnapshots(dir)
        pruneOldSessions(activeDir = dir)
        val eventsFile = dir.resolve("events.ndjson")
        val snapshotFile = dir.resolve("snapshot.json")
        val safeTrace = LogRedactor.redact(traceId)
        require(!Files.isSymbolicLink(eventsFile.toPath()) && !Files.isSymbolicLink(snapshotFile.toPath())) {
            "Unexpected journal file link"
        }
        val snapshot = if (eventsFile.exists() || snapshotFile.exists()) {
            KernelJournalReader.verifyEach(dir) {}.also {
                require(it.traceId == safeTrace) { "Journal traceId mismatch" }
            }
        } else KernelJournalSnapshot(traceId = safeTrace, revision = 0, eventCount = 0, lastEventSeq = 0, updatedAtMillis = 0)
        return Session(traceId, dir, FileOutputStream(eventsFile, true), snapshot).also { session = it }
    }

    private fun writeSnapshot(dir: File, snapshot: KernelJournalSnapshot) {
        val target = dir.resolve("snapshot.json").toPath()
        val tmp = Files.createTempFile(dir.toPath(), "snapshot-", ".tmp")
        try {
            Files.write(tmp, journalJson.encodeToString(snapshot).toByteArray(Charsets.UTF_8))
            moveWithRetry(tmp, target)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun moveWithRetry(source: Path, target: Path) {
        var atomic = true
        var attempt = 0
        while (true) {
            try {
                if (atomic) {
                    Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } else {
                    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
                }
                return
            } catch (_: AtomicMoveNotSupportedException) {
                if (!atomic) throw UnsupportedOperationException("Snapshot move failed")
                atomic = false
            } catch (failure: FileSystemException) {
                attempt++
                if (attempt >= MOVE_RETRY_ATTEMPTS) throw failure
                Thread.sleep(MOVE_RETRY_DELAY_MILLIS)
            }
        }
    }

    private fun cleanupOrphanedTempSnapshots(dir: File) {
        dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith("snapshot-") && it.name.endsWith(".tmp") }
            .forEach { tmp -> runCatching { Files.deleteIfExists(tmp.toPath()) } }
    }

    private fun pruneOldSessions(activeDir: File) {
        val activeCanonical = activeDir.toPath().toAbsolutePath().normalize()
        val directories = journalDir.listFiles().orEmpty()
            .filter { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }
            .sortedWith(
                compareByDescending<File> { sessionLastModifiedMillis(it) }
                    .thenByDescending { it.name },
            )
        if (directories.size <= maxRetainedSessions) return
        val kept = HashSet<Path>(maxRetainedSessions + 1)
        kept.add(activeCanonical)
        for (candidate in directories) {
            val normalized = candidate.toPath().toAbsolutePath().normalize()
            if (kept.size < maxRetainedSessions) {
                kept.add(normalized)
            } else if (normalized !in kept) {
                runCatching { candidate.deleteRecursively() }
            }
        }
    }

    private fun sessionLastModifiedMillis(dir: File): Long {
        val snapshot = dir.resolve("snapshot.json")
        val events = dir.resolve("events.ndjson")
        return maxOf(
            if (snapshot.isFile) snapshot.lastModified() else 0L,
            if (events.isFile) events.lastModified() else 0L,
            dir.lastModified(),
        )
    }

    @Synchronized override fun close() {
        closed = true
        session?.output?.close()
        session = null
    }

    companion object {
        const val DEFAULT_MAX_RETAINED_SESSIONS = 64
        private const val MOVE_RETRY_ATTEMPTS = 5
        private const val MOVE_RETRY_DELAY_MILLIS = 100L
        private val reserved = Regex("(?i)^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?$")

        fun safeTraceId(traceId: String): String {
            require(traceId.isNotBlank()) { "Blank journal traceId" }
            val stem = LogRedactor.redact(traceId).replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.').take(80)
            // Reserve '~' for digest suffixes, including names which only differ in case on disk.
            if (stem == traceId && stem == stem.lowercase() && !reserved.matches(stem)) return stem
            val digest = MessageDigest.getInstance("SHA-256").digest(traceId.toByteArray(Charsets.UTF_8))
                .take(8).joinToString("") { "%02x".format(it) }
            return "trace-" + stem + "~" + digest
        }

        fun sessionDirFor(journalDir: File, traceId: String): File = journalDir.resolve(safeTraceId(traceId))
    }
}

object KernelJournalReader {
    fun verifyAndLoad(sessionDir: File): LoadedKernelJournal {
        val events = mutableListOf<KernelEvent>()
        return LoadedKernelJournal(verifyEach(sessionDir, events::add), events)
    }

    /** The callback sees a provisional prefix until the complete journal has been validated. */
    fun verifyEach(sessionDir: File, visit: (KernelEvent) -> Unit): KernelJournalSnapshot {
        require(sessionDir.isDirectory) { "Missing journal directory: " + sessionDir }
        val snapshotFile = sessionDir.resolve("snapshot.json")
        val eventsFile = sessionDir.resolve("events.ndjson")
        require(snapshotFile.isFile) { "Missing snapshot.json" }
        require(eventsFile.isFile) { "Missing events.ndjson" }
        val snapshot = journalJson.decodeFromString<KernelJournalSnapshot>(
            snapshotFile.readBytes().decodeToString(throwOnInvalidSequence = true))
        require(snapshot.schemaVersion == 1) { "Unsupported journal schemaVersion" }
        require(snapshot.traceId.isNotBlank()) { "Blank snapshot traceId" }
        require(snapshot.eventCount >= 0 && snapshot.revision == snapshot.eventCount) { "Invalid revision/eventCount" }

        var previousSeq = 0L
        var number = 0L
        eventsFile.inputStream().use { input ->
            val channel = input.channel
            if (channel.size() > 0) {
                channel.position(channel.size() - 1)
                require(input.read() == 10) { "events.ndjson is missing its final newline" }
                channel.position(0)
            }
            val reader = java.io.InputStreamReader(input, Charsets.UTF_8.newDecoder()).buffered()
            reader.forEachLine { line ->
                number++
                require(line.isNotBlank()) { "Blank journal line " + number }
                val event = try {
                    journalJson.decodeFromString<KernelEvent>(line)
                } catch (failure: IllegalArgumentException) {
                    throw IllegalArgumentException("Invalid event JSON at line " + number, failure)
                }
                require(event.traceId == snapshot.traceId) { "Mismatched traceId at line " + number }
                require(event.eventSeq > previousSeq) { "Non-increasing eventSeq at line " + number }
                previousSeq = event.eventSeq
                visit(event)
            }
        }
        require(number == snapshot.eventCount) { "Journal eventCount mismatch" }
        require(number == 0L || previousSeq == snapshot.lastEventSeq) { "Journal lastEventSeq mismatch" }
        return snapshot
    }
}

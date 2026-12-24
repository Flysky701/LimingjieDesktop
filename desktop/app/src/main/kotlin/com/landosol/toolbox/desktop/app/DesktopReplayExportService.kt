package com.landosol.toolbox.desktop.app

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.data.local.AppDatabase
import com.landosol.toolbox.data.local.LabyrinthRouteDao
import com.landosol.toolbox.labyrinth.LabyrinthRouteJson
import com.landosol.toolbox.labyrinth.kernel.BattleSamplePayload
import com.landosol.toolbox.labyrinth.kernel.KernelEvent
import com.landosol.toolbox.labyrinth.kernel.KernelJournalReader
import com.landosol.toolbox.labyrinth.kernel.RunLedgerPayload
import com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthReplayEpisodeJson
import com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthReplayExporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path

internal class DesktopReplayExportService(
    private val dataDirectory: Path,
    private val routeDao: () -> LabyrinthRouteDao,
    private val log: UserLog,
    private val sessionsDirectory: Path? = null,
) {
    data class Stats(val episodes: Int, val battleSamples: Int)

    internal data class StoredRouteRow(val createdAt: Long, val routeJson: String)

    internal data class ExportableReplayBatch(
        val episodes: List<LabyrinthReplayEpisodeJson>,
        val battleSamples: Int,
        private val episodeCount: Int = episodes.size,
    ) {
        val stats get() = Stats(episodeCount, battleSamples)
    }

    private suspend fun collectReplayBatch(statsOnly: Boolean = false): ExportableReplayBatch = withContext(Dispatchers.IO) {
        val localRoutes = routeDao().getRecent(ROUTE_LIMIT).map { StoredRouteRow(it.createdAt, it.routeJson) }
        aggregateReplayBatch(
            localRoutes = localRoutes,
            localJournalDir = dataDirectory.resolve("kernel-journals"),
            sessionsDirectory = sessionsDirectory,
            statsOnly = statsOnly,
        )
    }

    suspend fun replayStats(): Stats = collectReplayBatch(statsOnly = true).stats

    suspend fun exportReplays(target: Path): Stats = collectReplayBatch().let { batch ->
        withContext(Dispatchers.IO) {
            LabyrinthReplayExporter.exportJsonl(batch.episodes, target.toFile())
        }
        log.add("匿名回放已导出：${target.fileName}（${batch.episodes.size} 局 · ${batch.battleSamples} 条战斗样本）")
        batch.stats
    }

    internal companion object {
        private const val ROUTE_LIMIT = 500
        private const val LOG_TAG = "ReplayExport"

        internal fun aggregateReplayBatch(
            localRoutes: List<StoredRouteRow>,
            localJournalDir: Path,
            sessionsDirectory: Path? = null,
            statsOnly: Boolean = false,
        ): ExportableReplayBatch {
            val routeJson = Json { ignoreUnknownKeys = true }
            val allRows = ArrayList<StoredRouteRow>(localRoutes.size)
            allRows.addAll(localRoutes)
            val journalDirs = LinkedHashSet<Path>()
            journalDirs.add(localJournalDir.toAbsolutePath().normalize())

            if (sessionsDirectory != null && Files.isDirectory(sessionsDirectory)) {
                val sessionDirs = runCatching {
                    Files.list(sessionsDirectory).use { stream ->
                        stream.filter { Files.isDirectory(it) }
                            .sorted(compareBy { it.fileName.toString() })
                            .toList()
                    }
                }.getOrElse { failure ->
                    AppLogger.w(LOG_TAG, "扫描设备会话目录失败", failure)
                    emptyList()
                }
                for (sessionDir in sessionDirs) {
                    val dbFile = sessionDir.resolve("databases").resolve(AppDatabase.FILE_NAME)
                    val workerRows = try {
                        readWorkerRoutes(dbFile, ROUTE_LIMIT)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        AppLogger.w(LOG_TAG, "读取设备路线库失败：${sessionDir.fileName}", failure)
                        emptyList()
                    }
                    allRows.addAll(workerRows)
                    journalDirs.add(sessionDir.resolve("kernel-journals").toAbsolutePath().normalize())
                }
            }

            data class RouteEntry(val createdAt: Long, val latestCreatedAt: Long, val route: LabyrinthRouteJson)
            val byEnterId = linkedMapOf<Long, RouteEntry>()
            allRows.forEach { row ->
                val parsed = runCatching {
                    routeJson.decodeFromString(LabyrinthRouteJson.serializer(), row.routeJson)
                }.getOrNull() ?: return@forEach
                val existing = byEnterId[parsed.enterId]
                if (existing == null) {
                    byEnterId[parsed.enterId] = RouteEntry(row.createdAt, row.createdAt, parsed)
                } else {
                    // Keep earliest recorded start time for matching battle samples, and latest route JSON.
                    val latestRoute = if (row.createdAt > existing.latestCreatedAt) parsed else existing.route
                    val latestAt = maxOf(existing.latestCreatedAt, row.createdAt)
                    byEnterId[parsed.enterId] = RouteEntry(minOf(existing.createdAt, row.createdAt), latestAt, latestRoute)
                }
            }
            if (byEnterId.isEmpty()) return ExportableReplayBatch(emptyList(), 0)
            val routesAsc = byEnterId.values.sortedBy { it.createdAt }
            val routesByKey = routesAsc.associateBy { LabyrinthReplayExporter.runKey(it.route.enterId) }
            val eventsByEnterId = mutableMapOf<Long, MutableList<KernelEvent>>()
            val seenEvents = HashSet<Pair<String, Long>>()
            var totalSamples = 0
            for (journalPath in journalDirs) {
                val journalDir = journalPath.toFile()
                if (!journalDir.isDirectory) continue
                journalDir.listFiles().orEmpty().filter { it.isDirectory }.forEach { sessionDir ->
                    val keys = mutableListOf<Pair<String, Long>>()
                    val matchedEvents = mutableListOf<Pair<Long, KernelEvent>>()
                    var samples = 0
                    try {
                        KernelJournalReader.verifyEach(sessionDir) { event ->
                            val payload = event.payload
                            val key = when (payload) {
                                is BattleSamplePayload -> payload.replayRunKey
                                is RunLedgerPayload -> if (statsOnly) return@verifyEach else payload.replayRunKey
                                else -> return@verifyEach
                            }
                            val matched = (if (key != null) routesByKey[key]
                                else routesAsc.lastOrNull { it.createdAt <= event.timestampMillis }) ?: return@verifyEach
                            val id = event.traceId to event.eventSeq
                            if (id in seenEvents) return@verifyEach
                            keys.add(id)
                            if (payload is BattleSamplePayload) samples++
                            if (!statsOnly) matchedEvents.add(matched.route.enterId to event)
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { return@forEach }
                    // A corrupt suffix invalidates the whole session, including its deduplication keys.
                    seenEvents.addAll(keys)
                    totalSamples += samples
                    for ((id, event) in matchedEvents) eventsByEnterId.getOrPut(id) { mutableListOf() }.add(event)
                }
            }
            if (statsOnly) return ExportableReplayBatch(emptyList(), totalSamples, routesAsc.size)
            val episodes = routesAsc.map { entry ->
                LabyrinthReplayExporter.fromJournalEvents(
                    entry.route,
                    eventsByEnterId[entry.route.enterId].orEmpty().sortedWith(compareBy({ it.timestampMillis }, { it.eventSeq })),
                )
            }
            return ExportableReplayBatch(episodes, totalSamples)
        }

        internal fun readWorkerRoutes(databaseFile: Path, limit: Int = ROUTE_LIMIT): List<StoredRouteRow> {
            if (!Files.isRegularFile(databaseFile)) return emptyList()
            return BundledSQLiteDriver().open(databaseFile.toString(), SQLITE_OPEN_READONLY).use { connection ->
                connection.prepare("PRAGMA busy_timeout = 1000").use { it.step() }
                connection.prepare(
                    "SELECT created_at, route_json FROM labyrinth_routes ORDER BY created_at DESC, id DESC LIMIT ?",
                ).use { statement ->
                    statement.bindLong(1, limit.toLong())
                    buildList {
                        while (statement.step()) {
                            add(StoredRouteRow(createdAt = statement.getLong(0), routeJson = statement.getText(1)))
                        }
                    }
                }
            }
        }
    }
}

package com.landosol.toolbox.desktop.app

import com.landosol.toolbox.data.local.LabyrinthRouteDao
import com.landosol.toolbox.labyrinth.LabyrinthRouteJson
import com.landosol.toolbox.labyrinth.kernel.BattleSamplePayload
import com.landosol.toolbox.labyrinth.kernel.KernelEvent
import com.landosol.toolbox.labyrinth.kernel.KernelJournalReader
import com.landosol.toolbox.labyrinth.kernel.RunLedgerPayload
import com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthReplayEpisodeJson
import com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthReplayExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.nio.file.Path

internal class DesktopReplayExportService(
    private val dataDirectory: Path,
    private val routeDao: () -> LabyrinthRouteDao,
    private val log: UserLog,
) {
    data class Stats(val episodes: Int, val battleSamples: Int)

    private data class ExportableReplayBatch(
        val episodes: List<LabyrinthReplayEpisodeJson>,
        val battleSamples: Int,
    ) {
        val stats get() = Stats(episodes.size, battleSamples)
    }

    private suspend fun collectReplayBatch(): ExportableReplayBatch = withContext(Dispatchers.IO) {
        val routeJson = Json { ignoreUnknownKeys = true }
        val entities = routeDao().getRecent(500)
        data class RouteEntry(val createdAt: Long, val route: LabyrinthRouteJson)
        val byEnterId = linkedMapOf<Long, RouteEntry>()
        entities.forEach { entity ->
            val parsed = runCatching {
                routeJson.decodeFromString(LabyrinthRouteJson.serializer(), entity.routeJson)
            }.getOrNull() ?: return@forEach
            val existing = byEnterId[parsed.enterId]
            if (existing == null) {
                byEnterId[parsed.enterId] = RouteEntry(entity.createdAt, parsed)
            } else {
                // Keep earliest recorded start time for matching battle samples, and latest route JSON.
                byEnterId[parsed.enterId] = RouteEntry(minOf(existing.createdAt, entity.createdAt), existing.route)
            }
        }
        val routesAsc = byEnterId.values.sortedBy { it.createdAt }
        val journalDir = dataDirectory.resolve("kernel-journals").toFile()
        val routesByKey = routesAsc.associateBy { LabyrinthReplayExporter.runKey(it.route.enterId) }
        val eventsByEnterId = mutableMapOf<Long, MutableList<KernelEvent>>()
        var totalSamples = 0
        if (journalDir.isDirectory) {
            journalDir.listFiles().orEmpty().filter { it.isDirectory }.forEach { sessionDir ->
                val loaded = runCatching {
                    KernelJournalReader.verifyAndLoad(sessionDir)
                }.getOrNull() ?: return@forEach
                loaded.events.forEach eventLoop@{ event ->
                    val key = when (val payload = event.payload) {
                        is RunLedgerPayload -> payload.replayRunKey
                        is BattleSamplePayload -> payload.replayRunKey
                        else -> return@eventLoop
                    }
                    val matched = if (key != null) routesByKey[key] else routesAsc.lastOrNull { it.createdAt <= event.timestampMillis }
                    if (matched != null) {
                        eventsByEnterId.getOrPut(matched.route.enterId) { mutableListOf() }.add(event)
                        if (event.payload is BattleSamplePayload) totalSamples++
                    }
                }
            }
        }
        val episodes = routesAsc.map { entry ->
            LabyrinthReplayExporter.fromJournalEvents(entry.route,
                eventsByEnterId[entry.route.enterId].orEmpty().sortedWith(compareBy({ it.timestampMillis }, { it.eventSeq })))
        }
        ExportableReplayBatch(episodes, totalSamples)
    }

    suspend fun replayStats(): Stats = collectReplayBatch().stats

    suspend fun exportReplays(target: Path): Stats = collectReplayBatch().let { batch ->
        withContext(Dispatchers.IO) {
            LabyrinthReplayExporter.exportJsonl(batch.episodes, target.toFile())
        }
        log.add("匿名回放已导出：${target.fileName}（${batch.episodes.size} 局 · ${batch.battleSamples} 条战斗样本）")
        batch.stats
    }
}

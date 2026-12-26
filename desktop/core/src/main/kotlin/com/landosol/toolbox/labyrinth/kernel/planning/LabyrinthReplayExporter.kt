package com.landosol.toolbox.labyrinth.kernel.planning

import com.landosol.toolbox.labyrinth.LabyrinthAlphaRupeeLedger
import com.landosol.toolbox.labyrinth.LedgerEntry
import com.landosol.toolbox.labyrinth.LedgerKind
import com.landosol.toolbox.labyrinth.kernel.RunLedgerPayload
import com.landosol.toolbox.labyrinth.kernel.KernelEvent
import com.landosol.toolbox.labyrinth.LabyrinthNodeJson
import com.landosol.toolbox.labyrinth.LabyrinthRouteJson
import com.landosol.toolbox.labyrinth.kernel.BattleSamplePayload
import com.landosol.toolbox.labyrinth.kernel.LoadedKernelJournal
import com.landosol.toolbox.labyrinth.kernel.strategy.ShadowBattleSample
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class LabyrinthReplayNodeJson(
    @SerialName("block_id") val blockId: Long,
    val area: Int,
    val column: Int,
    val row: Int,
    @SerialName("block_type") val blockType: Int,
    @SerialName("quest_id") val questId: Int? = null,
    @SerialName("next_block_ids") val nextBlockIds: List<Long> = emptyList(),
    @SerialName("is_area_last_point") val isAreaLastPoint: Boolean = false,
)

@Serializable
data class LabyrinthReplayInitialStateJson(
    val difficulty: Int,
    @SerialName("has_enhance_node_21") val hasEnhanceNode21: Boolean = false,
    @SerialName("guild_id") val guildId: Int? = null,
    @SerialName("enhance_node_ids") val enhanceNodeIds: List<Int>? = null,
    @SerialName("initial_character_ids") val initialCharacterIds: List<String> = emptyList(),
    @SerialName("initial_relic_ids") val initialRelicIds: List<Int> = emptyList(),
    @SerialName("initial_gold") val initialGold: Int? = null,
    // Older exporters wrote [] both for an unavailable response and for a known empty list.
    @SerialName("enhancement_list_known") val enhancementListKnown: Boolean = !enhanceNodeIds.isNullOrEmpty(),
)

@Serializable
data class ReplayBattleTeamAttempt(
    val sampleId: String, val roundId: String, val teamIndex: Int?, val plannedTeams: Int?,
    val isContinuation: Boolean?, val teamUnitIds: List<Int>,
)

@Serializable
data class LabyrinthReplayEpisodeJson(
    @SerialName("episode_id") val episodeId: String,
    val difficulty: Int,
    val allNodes: List<LabyrinthReplayNodeJson>,
    @SerialName("initial_state") val initialState: LabyrinthReplayInitialStateJson,
    @SerialName("battle_samples") val battleSamples: List<ShadowBattleSample> = emptyList(),
    @SerialName("ledger_entries") val ledgerEntries: List<LedgerEntry> = emptyList(),
    @SerialName("node_transitions") val nodeTransitions: List<LedgerEntry> = emptyList(),
    @SerialName("confirmed_balances") val confirmedBalances: List<LedgerEntry> = emptyList(),
    @SerialName("observed_shelves") val observedShelves: List<LedgerEntry> = emptyList(),
    @SerialName("shop_transactions") val shopTransactions: List<LedgerEntry> = emptyList(),
    @SerialName("event_choices") val eventChoices: List<LedgerEntry> = emptyList(),
    @SerialName("battle_team_attempts") val battleTeamAttempts: List<ReplayBattleTeamAttempt> = emptyList(),
    @SerialName("end_reason") val endReason: String? = null,
    @SerialName("settled_score") val settledScore: Long? = null,
    @SerialName("final_unit_count") val finalUnitCount: Int? = null,
    @SerialName("final_relic_count") val finalRelicCount: Int? = null,
)

object LabyrinthReplayExporter {
    val replayJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    fun runKey(enterId: Long): String = digest("labyrinth-run:$enterId")

    private fun BattleSamplePayload.exportSample(): ShadowBattleSample {
        val wall = timeSource == "wall_clock"
        return sample.copy(
            timeSource = timeSource, damageObserved = damageObserved, reviveTriggered = reviveTriggered,
            gameRemainingSec = gameRemainingSec, realElapsedSec = realElapsedSec,
            // Older live journals put capped wall time in the simulator frame columns.
            runs = if (wall) sample.runs.map { it.copy(battleFrames = null, elapsedSec = null, remTimeRatio = null) } else sample.runs,
            meanWinRemTime = sample.meanWinRemTime.takeUnless { wall },
        )
    }

    fun extractBattleSamples(journal: LoadedKernelJournal): List<ShadowBattleSample> =
        journal.events.mapNotNull { (it.payload as? BattleSamplePayload)?.exportSample() }

    private fun openingGold(nodes: List<LabyrinthNodeJson>, entries: List<LedgerEntry>): Int? {
        val opening = entries.firstOrNull { it.kind == LedgerKind.OPENING } ?: return null
        val explicit = opening.takeUnless { it.uncertain || it.balanceUncertain }?.balanceAfter
        if (opening !== entries.first()) return explicit
        val start = nodes.singleOrNull { it.area == 1 && it.column == 1 &&
            it.blockType == com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes.START } ?: return explicit
        var balance = explicit
        var time = opening.timestampMillis
        for (entry in entries.drop(1)) {
            if (entry.goldDelta != null) break
            when (entry.kind) {
                LedgerKind.UNIT, LedgerKind.RELIC -> if (!entry.initial) break
                LedgerKind.HUD_SYNC -> Unit
                LedgerKind.BALANCE -> {
                    if (entry.txKey != "opening:confirmed" &&
                        (entry.blockId != start.blockId || !entry.txKey.startsWith("map-ocr:"))) break
                    val value = entry.balanceAfter ?: return null
                    if (entry.estimated || entry.uncertain || entry.balanceUncertain || value < 0 ||
                        (balance != null && balance != value)) return null
                    balance = value
                }
                else -> break
            }
            if (entry.timestampMillis < time) return null
            time = entry.timestampMillis
        }
        return balance
    }

    fun toReplayEpisode(
        route: LabyrinthRouteJson,
        battleSamples: List<ShadowBattleSample> = emptyList(),
        ledgerEntries: List<LedgerEntry> = emptyList(),
    ): LabyrinthReplayEpisodeJson {
        val rawNodes = route.allNodes.ifEmpty { route.nodes }
        val nodes = rawNodes.map { node ->
            LabyrinthReplayNodeJson(
                blockId = node.blockId,
                area = node.area,
                column = node.column,
                row = node.row,
                blockType = node.blockType,
                questId = node.questId,
                nextBlockIds = node.nextBlockIds,
                isAreaLastPoint = node.isAreaLastPoint,
            )
        }
        val entries = ledgerEntries.associateBy { it.txKey }.values.toList()
        val end = entries.lastOrNull { it.kind == LedgerKind.END }
        val enhanceNode21 = 21 in route.openingRelics?.enhanceNodeIds.orEmpty()
        return LabyrinthReplayEpisodeJson(
            episodeId = anonymizedEpisodeId(route, rawNodes),
            difficulty = route.difficulty,
            allNodes = nodes,
            initialState = LabyrinthReplayInitialStateJson(
                difficulty = route.difficulty,
                hasEnhanceNode21 = enhanceNode21, guildId = route.guildId,
                enhanceNodeIds = route.openingRelics?.enhanceNodeIds?.sorted(),
                enhancementListKnown = route.openingRelics?.enhanceNodeIds != null,
                initialCharacterIds = entries.filter { it.initial && it.kind == LedgerKind.UNIT }.mapNotNull { it.itemId },
                initialRelicIds = entries.filter { it.initial && it.kind == LedgerKind.RELIC }.mapNotNull { it.itemId?.toIntOrNull() },
                initialGold = openingGold(rawNodes, entries),
            ),
            battleSamples = battleSamples.toList(),
            ledgerEntries = entries,
            nodeTransitions = entries.filter { it.kind == LedgerKind.NODE_ENTERED },
            confirmedBalances = entries.filter { it.kind == LedgerKind.BALANCE },
            observedShelves = entries.filter { it.kind == LedgerKind.SHELF },
            shopTransactions = entries.filter { it.kind == LedgerKind.PURCHASE || it.kind == LedgerKind.REFRESH },
            eventChoices = entries.filter { it.kind == LedgerKind.EVENT_CHOICE },
            battleTeamAttempts = battleSamples.flatMap { sample ->
                val teams = sample.submittedTeams.ifEmpty { listOf(sample.teamUnitIds) }
                teams.mapIndexed { index, team ->
                    ReplayBattleTeamAttempt(sample.sampleId, sample.roundId,
                        if (teams.size == 1) sample.teamIndex else index + 1,
                        sample.plannedTeams, sample.isContinuation, team)
                }
            },
            endReason = end?.outcome, settledScore = end?.settledScore,
            finalUnitCount = end?.hudUnitCount, finalRelicCount = end?.hudRelicCount,
        )
    }

    fun toReplayEpisode(route: LabyrinthRouteJson, journal: LoadedKernelJournal): LabyrinthReplayEpisodeJson =
        fromJournalEvents(route, journal.events)

    internal fun reconstructLedgerEntries(raw: List<LedgerEntry>): List<LedgerEntry> {
        val active = linkedMapOf<String, LedgerEntry>()
        for (entry in raw) {
            when (entry.kind) {
                LedgerKind.RESET -> active.clear()
                LedgerKind.RETRACT -> entry.retractedTxKeys.forEach(active::remove)
                LedgerKind.OPENING -> {
                    if (active.values.any { it.kind != LedgerKind.OPENING }) active.clear()
                    active[entry.txKey] = entry
                }
                else -> active[entry.txKey] = entry
            }
        }
        // Revisions can change every later projection, including a balance anchor's reconciliation.
        val ledger = LabyrinthAlphaRupeeLedger()
        active.values.forEach(ledger::commit)
        return ledger.entries
    }

    fun fromJournalEvents(route: LabyrinthRouteJson, events: List<KernelEvent>): LabyrinthReplayEpisodeJson {
        val key = runKey(route.enterId)
        val entries = events.mapNotNull { (it.payload as? RunLedgerPayload)?.takeIf { it.replayRunKey == key }?.entry }
        val samples = events.mapNotNull { (it.payload as? BattleSamplePayload)
            ?.takeIf { it.replayRunKey == null || it.replayRunKey == key }?.exportSample() }
        return toReplayEpisode(route, samples, reconstructLedgerEntries(entries))
    }

    fun encodeJsonl(episodes: Iterable<LabyrinthReplayEpisodeJson>): String {
        val list = episodes.toList()
        if (list.isEmpty()) return ""
        return list.joinToString(separator = "\n", postfix = "\n") { replayJson.encodeToString(it) }
    }

    fun exportJsonl(episodes: Iterable<LabyrinthReplayEpisodeJson>, targetFile: File): Int {
        val list = episodes.toList()
        val content = encodeJsonl(list).toByteArray(Charsets.UTF_8)
        val targetPath = targetFile.toPath()
        targetPath.parent?.let { Files.createDirectories(it) }
        val tmp = Files.createTempFile(targetPath.parent ?: File(".").toPath(), "replays-", ".tmp")
        try {
            Files.write(tmp, content)
            try {
                Files.move(tmp, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, targetPath, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
        return list.size
    }

    private fun anonymizedEpisodeId(route: LabyrinthRouteJson, nodes: List<LabyrinthNodeJson>): String {
        val seed = "${route.enterId}|${route.difficulty}|${nodes.size}|${nodes.firstOrNull()?.blockId}|${nodes.lastOrNull()?.blockId}"
        return "ep-" + digest(seed)
    }

    private fun digest(seed: String): String = MessageDigest.getInstance("SHA-256")
        .digest(seed.toByteArray(Charsets.UTF_8))
        .take(8)
        .joinToString("") { "%02x".format(it) }
}

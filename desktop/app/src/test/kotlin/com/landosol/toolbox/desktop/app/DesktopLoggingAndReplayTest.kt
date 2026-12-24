package com.landosol.toolbox.desktop.app

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.landosol.toolbox.data.local.AppDatabase
import com.landosol.toolbox.desktop.app.control.trimWorkerConsoleLog
import com.landosol.toolbox.labyrinth.LabyrinthCombatKind
import com.landosol.toolbox.labyrinth.LabyrinthNodeJson
import com.landosol.toolbox.labyrinth.LabyrinthRoleDecisionContext
import com.landosol.toolbox.labyrinth.LabyrinthRoleProfile
import com.landosol.toolbox.labyrinth.LabyrinthRouteJson
import com.landosol.toolbox.labyrinth.LabyrinthShadowBattleRecorder
import com.landosol.toolbox.labyrinth.kernel.BattleSamplePayload
import com.landosol.toolbox.labyrinth.kernel.KernelJournalReader
import com.landosol.toolbox.labyrinth.kernel.KernelJournalSink
import com.landosol.toolbox.labyrinth.kernel.KernelRuntime
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleRosterUnit
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueContext
import com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes as Node
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopLoggingAndReplayTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun trimWorkerConsoleLogKeepsSmallFilesAndTruncatesOversizedFilesOnLineBoundary() {
        val dir = temporary.newFolder("console-logs").toPath()
        val small = dir.resolve("small.log")
        val smallText = "第一行\n第二行\n"
        Files.writeString(small, smallText, StandardCharsets.UTF_8)
        trimWorkerConsoleLog(small, maxBytes = 1024, keepBytes = 256)
        assertEquals(smallText, Files.readString(small, StandardCharsets.UTF_8))

        val oversized = dir.resolve("worker-console.log")
        val content = (1..200).joinToString("\n", postfix = "\n") { idx -> "日志行-$idx-中文内容-padding" }
        Files.writeString(oversized, content, StandardCharsets.UTF_8)
        assertTrue(Files.size(oversized) > 1024)

        trimWorkerConsoleLog(oversized, maxBytes = 1024, keepBytes = 300)

        assertTrue(Files.size(oversized) <= 300)
        val trimmed = Files.readAllBytes(oversized).decodeToString(throwOnInvalidSequence = true)
        assertTrue(trimmed.contains("日志行-200-中文内容-padding"))
        assertFalse(trimmed.contains("日志行-1-中文内容-padding"))
        assertTrue(trimmed.startsWith("日志行-"))
    }

    @Test fun aggregateReplayBatchReadsMultiWorkerSessionsAndSkipsCorruptDatabases() {
        val root = temporary.newFolder("replay-root").toPath()
        val globalDir = root.resolve("global")
        val sessionsDir = root.resolve("sessions")
        Files.createDirectories(globalDir)
        Files.createDirectories(sessionsDir)

        seedWorkerSession(
            sessionDir = sessionsDir.resolve("worker-a"),
            enterId = 10001L,
            createdAt = 10_000L,
            traceId = "worker-a-trace",
            sampleTimestamp = 15_000L,
            questId = 77030101,
        )
        seedWorkerSession(
            sessionDir = sessionsDir.resolve("worker-b"),
            enterId = 20002L,
            createdAt = 20_000L,
            traceId = "worker-b-trace",
            sampleTimestamp = 25_000L,
            questId = 77030102,
        )
        // Corrupt DB in a third worker directory must not abort aggregation of healthy workers.
        val corruptDb = sessionsDir.resolve("worker-corrupt/databases").resolve(AppDatabase.FILE_NAME)
        Files.createDirectories(corruptDb.parent)
        Files.writeString(corruptDb, "not-a-valid-sqlite-database", StandardCharsets.UTF_8)

        // An earlier copy of the same trace can contain a sample that belongs to an unknown run.
        // It must not consume the deduplication key of the matching sample in worker-a.
        val originalDir = sessionsDir.resolve("worker-a/kernel-journals/worker-a-trace").toFile()
        KernelJournalSink(globalDir.resolve("kernel-journals").toFile()).use { sink ->
            for (event in KernelJournalReader.verifyAndLoad(originalDir).events) {
                val payload = event.payload
                sink.append(if (payload is BattleSamplePayload) event.copy(payload = payload.copy(replayRunKey = "unmatched")) else event)
            }
        }
        val batch = DesktopReplayExportService.aggregateReplayBatch(
            localRoutes = emptyList(),
            localJournalDir = globalDir.resolve("kernel-journals"),
            sessionsDirectory = sessionsDir,
        )

        val stats = DesktopReplayExportService.aggregateReplayBatch(emptyList(), globalDir.resolve("kernel-journals"),
            sessionsDir, statsOnly = true)
        assertEquals(batch.stats, stats.stats)
        assertTrue(stats.episodes.isEmpty())

        assertEquals(2, batch.episodes.size)
        assertEquals(2, batch.battleSamples)
        assertEquals(2, batch.stats.episodes)
        assertEquals(2, batch.stats.battleSamples)
    }

    private fun seedWorkerSession(
        sessionDir: Path,
        enterId: Long,
        createdAt: Long,
        traceId: String,
        sampleTimestamp: Long,
        questId: Int,
    ) {
        val dbFile = sessionDir.resolve("databases").resolve(AppDatabase.FILE_NAME)
        Files.createDirectories(dbFile.parent)
        val route = LabyrinthRouteJson(
            enterId = enterId,
            guildId = 7,
            difficulty = 5,
            attempt = 1,
            rerollUntilFound = false,
            perfectStart = false,
            thirdBlockChoice = "EITHER",
            area3BossIds = listOf(1),
            area5BossIds = emptyList(),
            nodes = listOf(
                LabyrinthNodeJson(1, 1, 0, 101L, Node.START, null, listOf(102L), false),
                LabyrinthNodeJson(3, 2, 0, 102L, Node.BOSS, questId, emptyList(), true),
            ),
        )
        val routeJson = Json.encodeToString(route)
        BundledSQLiteDriver().open(dbFile.toString()).use { connection ->
            connection.prepare(
                """
                CREATE TABLE IF NOT EXISTS labyrinth_routes (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    account_id INTEGER NOT NULL,
                    run_id INTEGER,
                    enter_id INTEGER NOT NULL,
                    difficulty INTEGER NOT NULL,
                    attempt_count INTEGER NOT NULL,
                    route_json TEXT NOT NULL,
                    created_at INTEGER NOT NULL
                )
                """.trimIndent(),
            ).use { it.step() }
            connection.prepare(
                "INSERT INTO labyrinth_routes (account_id, run_id, enter_id, difficulty, attempt_count, route_json, created_at) VALUES (1, NULL, ?, 5, 1, ?, ?)",
            ).use { statement ->
                statement.bindLong(1, enterId)
                statement.bindText(2, routeJson)
                statement.bindLong(3, createdAt)
                statement.step()
            }
        }

        val runtime = KernelRuntime()
        KernelJournalSink(sessionDir.resolve("kernel-journals").toFile()).use { journal ->
            runtime.addSink(journal)
            runtime.resetSession(traceId)
            val roster = (1001..1005).map { id ->
                BattleRosterUnit(id * 100 + 1, LabyrinthRoleProfile(id.toString(), "Role$id"))
            }
            val recorder = LabyrinthShadowBattleRecorder()
            val ctx = BattleValueContext(
                questId = questId,
                area = 3,
                difficulty = 5,
                ownedUnits = roster,
                ruleContext = LabyrinthRoleDecisionContext(0),
                relicIds = listOf(40003),
                markStacks = listOf(2, 1, 0, 0, 0),
                alphaRupee = 1800,
                reviveAvailable = false,
            )
            assertTrue(recorder.beginAttempt(ctx, roster.map { it.unitId }, LabyrinthCombatKind.BOSS, null, 7, sampleTimestamp - 1_000L))
            recorder.completeAttempt(0, sampleTimestamp, runtime)
            runtime.removeSink(journal)
        }
    }
}

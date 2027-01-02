package com.landosol.toolbox.desktop.app.ux

import com.landosol.toolbox.desktop.app.adapters.storage.*
import com.landosol.toolbox.desktop.app.ui.finishRun
import com.landosol.toolbox.labyrinth.LabyrinthRunSummary
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.StandardOpenOption.APPEND
import java.util.concurrent.Executors

class RunHistoryStoreTest {
    @Test fun verifiedBatchResumeWithoutSavedNodeDoesNotAffectNextFreshRun() {
        val store = RunHistoryStore(directory.root.toPath(), {})
        val start = System.currentTimeMillis()
        val summary = LabyrinthRunSummary(start, start + 180_000, 50_000)
        for (id in listOf("run:b-run001-resume1", "run:b-run002")) {
            store.put(DesktopRunRecord(id, start, "账号", "单局", "通关", singleRun = true))
            store.finishRun(id, "通关", "", true, summary)
        }
        val rows = store.records.value.associateBy { it.id }
        val resumed = rows.getValue("run:b-run001-resume1")
        assertTrue(resumed.reason.contains("耗时不完整"))
        assertNull(resumed.durationMillis)
        assertEquals(50_000L, resumed.score)
        assertEquals(180_000L, rows.getValue("run:b-run002").durationMillis)
    }

    @Test fun partialTimeSurvivesScoreBackfillCompactionAndReopen() {
        val root = directory.root.toPath()
        val store = RunHistoryStore(root, {})
        val start = System.currentTimeMillis()
        val row = DesktopRunRecord("recognition:1", start, "账号", "单局", "通关", singleRun = true)
        store.put(row)
        store.finishRun(row.id, "通关", "", true, LabyrinthRunSummary(start, start + 180_000, startedMidRun = true))
        store.supplementScore(row.id, 50_000)
        store.put(row.copy(id = "run:b-run001-resume1", endedAt = start + 180_000, result = "通关", cleared = 1))
        store.put(row.copy(id = "recognition:2"))
        store.compact()
        val reopened = RunHistoryStore(root, {})
        reopened.recoverInterrupted()
        val rows = reopened.records.value.associateBy { it.id }
        assertEquals(1, rows.getValue(row.id).cleared)
        assertEquals(50_000L, rows.getValue(row.id).score)
        assertTrue(rows.getValue(row.id).startedMidRun)
        assertEquals(3, rows.size)
        assertTrue(rows.values.all { it.endedAt != null && it.durationMillis == null })
    }

    @Test fun sidecarScoreBeforeBeginBeforeFinishAndAfterFinishBelongsOnlyToThatRun() {
        val root = directory.root.toPath()
        val scoreEvents = mutableListOf<DesktopRunRecord>()
        val store = RunHistoryStore(root, {}, onScoreRecord = scoreEvents::add)
        val time = System.currentTimeMillis()
        store.supplementScore("early", 46_000)
        store.put(DesktopRunRecord("early", time, "样例", "单局", "通关", singleRun = true))
        store.finish("early", "通关", "已返回主页", 1)
        store.put(DesktopRunRecord("late", time, "样例", "单局", "通关", singleRun = true))
        store.finish("late", "通关", "已返回主页", 1)
        val terminal = store.records.value.first { it.id == "late" }
        assertTrue(store.supplementScore("late", 50_000))
        assertFalse(store.supplementScore("late", 0))
        assertFalse(store.supplementScore("late", 50_000))
        val rows = RunHistoryStore(root, {}).records.value.associateBy { it.id }
        assertEquals(46_000L, rows.getValue("early").score)
        assertEquals(terminal.copy(score = 50_000), rows.getValue("late"))
        assertEquals(listOf(rows.getValue("late")), scoreEvents)
    }

    @Test fun scoreAndReasonStayInSyncWhenScoreArrivesBeforePutDuringRunOrAfterFinish() {
        val root = directory.root.toPath()
        val clock = 200 * day
        val scoreEvents = mutableListOf<DesktopRunRecord>()
        val store = RunHistoryStore(root, {}, { clock }, onScoreRecord = scoreEvents::add)
        val reason = "本局通关 · 用时34分45秒 · 分数未识别"
        val run = DesktopRunRecord("early", clock, "样例", "单局", "通关", singleRun = true)

        assertFalse(store.supplementScore("early", 50_400))
        assertTrue(store.records.value.isEmpty())
        assertEquals(50_400L, store.scoreFor("early"))
        store.put(run)
        store.finish("early", "通关", reason, 1)

        store.put(run.copy(id = "during"))
        assertTrue(store.supplementScore("during", 48_800))
        store.finish("during", "通关", reason, 1)

        store.put(run.copy(id = "late"))
        store.finish("late", "通关", reason, 1)
        assertNull(store.scoreFor("late"))
        assertTrue(store.supplementScore("late", 49_600))

        val rows = store.records.value.associateBy { it.id }
        val expected = mapOf(
            "early" to (50_400L to "本局通关 · 用时34分45秒 · 分数50400"),
            "during" to (48_800L to "本局通关 · 用时34分45秒 · 分数48800"),
            "late" to (49_600L to "本局通关 · 用时34分45秒 · 分数49600"),
        )
        assertEquals(expected, rows.mapValues { (_, row) -> row.score to row.reason })
        assertEquals(listOf("during", "late"), scoreEvents.map { it.id })
        assertEquals(rows.getValue("late"), scoreEvents.last())

        val reloaded = RunHistoryStore(root, {}, { clock })
        assertEquals(rows, reloaded.records.value.associateBy { it.id })
        for ((id, row) in rows) {
            assertEquals(row.score, reloaded.scoreFor(id))
        }
    }

    @Test fun scoreAndResultTimeSurviveReloadAndDuplicateFinish() {
        val root=directory.root.toPath();val now=System.currentTimeMillis();val store=RunHistoryStore(root,{})
        store.put(DesktopRunRecord("result",now-60_000,"样例","单局","通关",singleRun=true,strategy=StrategyIdentity("saved-strategy","当时的策略",4)))
        store.finish("result","通关","结果页",1,46_000,now-2_000)
        store.finish("result","未通关","重复结束")
        val loaded=RunHistoryStore(root,{}).records.value.single()
        assertEquals(46_000L,loaded.score)
        assertEquals(58_000L,loaded.durationMillis)
        assertEquals(1,loaded.cleared)
        assertEquals(StrategyIdentity("saved-strategy","当时的策略",4),loaded.strategy)
    }
    @get:Rule val directory=TemporaryFolder()
    private val day=86_400_000L
    @Test fun delayedRecoveryDoesNotFinishRunsCreatedAfterStartupOrOverwriteCompletedRuns() {
        val root = directory.root.toPath()
        val clock = 200 * day
        val original = RunHistoryStore(root, {}, { clock })
        original.put(DesktopRunRecord("interrupted", clock - 2, "样例", "任务", "目标"))
        original.put(DesktopRunRecord("completed", clock - 1, "样例", "任务", "目标"))
        val restarted = RunHistoryStore(root, {}, { clock })
        val active = DesktopRunRecord("active", clock, "样例", "任务", "目标")
        restarted.put(active)
        restarted.finish("completed", "完成", "正常结束")
        val completed = restarted.records.value.first { it.id == "completed" }

        restarted.recoverInterrupted()
        val recovered = restarted.records.value.associateBy { it.id }
        assertEquals("未正常结束", recovered.getValue("interrupted").result)
        assertEquals(clock, recovered.getValue("interrupted").endedAt)
        assertEquals(completed, recovered.getValue("completed"))
        assertEquals(active, recovered.getValue("active"))
        val journal = Files.readString(root.resolve("runs.jsonl"))
        restarted.recoverInterrupted()
        assertEquals(journal, Files.readString(root.resolve("runs.jsonl")))
        assertEquals(recovered, RunHistoryStore(root, {}, { clock }).records.value.associateBy { it.id })
    }
    @Test fun appendIsCompleteUnderConcurrentWritersAndPersistsTerminalUpdates() {
        val root=directory.root.toPath();val clock=200*day;val store=RunHistoryStore(root,{}, {clock})
        val pool=Executors.newFixedThreadPool(4)
        try {pool.invokeAll((0..23).map{i->java.util.concurrent.Callable {store.put(DesktopRunRecord("$i",clock,"样例","只读识别","当前画面"))}}).forEach{it.get()}}finally{pool.shutdown()}
        store.finish("0","已停止","用户停止")
        val lines = Files.readAllLines(root.resolve("runs.jsonl"))
        assertEquals(25, lines.size)
        lines.forEach { assertTrue(Json.parseToJsonElement(it).jsonObject.getValue("id").jsonPrimitive.isString) }
        val loaded=RunHistoryStore(root,{}, {clock});assertEquals(24,loaded.records.value.size);assertEquals("已停止",loaded.records.value.first{it.id=="0"}.result)
    }
    @Test fun damagedAndCrashTruncatedLinesDoNotHideLaterEvents() {
        val root=directory.root.toPath();val notices=mutableListOf<String>();val store=RunHistoryStore(root,notices::add)
        store.put(DesktopRunRecord("1",System.currentTimeMillis(),"样例","只读识别","当前画面"))
        Files.writeString(root.resolve("runs.jsonl"),"{broken",java.nio.file.StandardOpenOption.APPEND)
        val loaded=RunHistoryStore(root,notices::add);assertEquals(1,loaded.records.value.size);assertTrue(notices.isNotEmpty())
        loaded.finish("1","完成","无异常");assertEquals("完成",RunHistoryStore(root,{}).records.value.single().result)
    }

    @Test fun duplicateJsonKeysCountAsDamagedLinesAndCannotOverwriteGoodRuns() {
        val root = directory.root.toPath()
        val clock = 200 * day
        val store = RunHistoryStore(root, {}, { clock })
        val good = DesktopRunRecord("kept", clock - 1, "样例", "任务", "目标",
            strategy = StrategyIdentity("strategy", "原策略", 1))
        store.put(good)
        val journal = root.resolve("runs.jsonl")
        val duplicateId = """{"id":"other","id":"kept","startedAt":$clock,"alias":"样例","type":"任务","goal":"目标","result":"已结束"}"""
        val duplicateStrategy = Files.readAllLines(journal).single()
            .replace("\"revision\":1", "\"revision\":1,\"revision\":2")
        Files.writeString(journal, "$duplicateId\n$duplicateStrategy\n", APPEND)
        val later = good.copy(id = "later", startedAt = clock)
        store.put(later)

        val notices = mutableListOf<String>()
        val reopened = RunHistoryStore(root, notices::add, { clock })

        assertEquals(listOf(good, later), reopened.records.value)
        assertEquals(listOf("运行记录有 2 行损坏，已跳过；其余记录可用。"), notices)
    }

    @Test fun unfinishedTasksAreRecoveredOnceAndRetentionKeepsNewest() {
        val root=directory.root.toPath();var clock=200*day;val store=RunHistoryStore(root,{}, {clock},limit=3)
        (0..4).forEach{i->store.put(DesktopRunRecord("$i",clock+i,"样例","任务","目标"))}
        assertEquals(listOf("2","3","4"),store.records.value.map{it.id})
        val loaded=RunHistoryStore(root,{}, {clock},limit=3);loaded.recoverInterrupted();assertTrue(loaded.records.value.all{it.result=="未正常结束"&&it.endedAt!=null})
        val count=Files.readAllLines(root.resolve("runs.jsonl")).size;loaded.recoverInterrupted();assertEquals(count,Files.readAllLines(root.resolve("runs.jsonl")).size)
        clock+=181*day;loaded.put(DesktopRunRecord("new",clock,"样例","任务","目标"));assertEquals(listOf("new"),loaded.records.value.map{it.id})
    }
}

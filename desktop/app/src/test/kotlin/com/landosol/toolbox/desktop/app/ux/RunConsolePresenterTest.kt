package com.landosol.toolbox.desktop.app.ux

import com.landosol.toolbox.desktop.app.ui.*
import com.landosol.toolbox.desktop.app.*
import com.landosol.toolbox.labyrinth.batch.*
import org.junit.Assert.*
import org.junit.Test

class RunConsolePresenterTest {
    @Test fun batchFailureSummaryFoldsLineBreaksAndKeepsOriginalDetails() {
        for (separator in listOf("\\n", "\\r\\n", "\n", "\r\n", "\r", " \\n\n  ")) {
            val raw = "发生了错误。${separator}回到标题界面。"
            val info = explainStop(LabyrinthBatchHaltReason.REROLL_FAILED, raw)
            assertEquals("发生了错误。 回到标题界面。", info.reason)
            assertEquals(raw, info.original)
        }
        assertEquals("错误: 6002", batchFailureSummary("错误:\\n6002"))
        assertEquals("Error: 6002", batchFailureSummary("Error:\\n6002"))
    }

    @Test fun batchFailureSummaryPreservesDriveAndUncPathsAfterEscapedBreaks() {
        val notes = """C:\new\notes.txt"""
        val report = """D:\reports\new\file.log"""
        val share = """\\nas\new\notes.txt"""
        assertEquals("无法读取 $notes", batchFailureSummary("无法读取 $notes"))
        assertEquals("failed $notes", batchFailureSummary("failed\\n$notes"))
        assertEquals("failed $report", batchFailureSummary("failed\\r\\n$report"))
        assertEquals("open $share", batchFailureSummary("open $share"))
        assertEquals("open $share", batchFailureSummary("open\\n$share"))
    }

    @Test fun batchFailureSummaryResumesFoldingOnTheNextRealLineAndKeepsOriginalPaths() {
        val local = """c:\My Files\r\n\notes.txt"""
        val share = """\\reports\new files\r\n\result.log"""
        val raw = "文件：$local\r\n$share\nD:\\new\\notes.txt\r错误:\\n6002"
        val info = explainStop(LabyrinthBatchHaltReason.REROLL_FAILED, raw)
        assertEquals("文件：$local $share D:\\new\\notes.txt 错误: 6002", info.reason)
        assertEquals(raw, info.original)
    }

    @Test fun rerollFailureShowsTheActualReason() {
        for (reason in listOf("已完成 20 次尝试，未找到目标路线", "路线求解超出预算", "请完成验证码", "登录失败")) {
            assertEquals(reason, explainStop(LabyrinthBatchHaltReason.REROLL_FAILED, reason).reason)
        }
        val solver = explainStop(LabyrinthBatchHaltReason.REROLL_FAILED, "官方高分路线规划状态超过安全上限（nodes=12000）")
        assertTrue("路线求解超出预算" in solver.reason)
        assertEquals("Strategies", solver.destination)
    }

    @Test fun importantLogsAreBoundedByCountAndTextSizeAndSnapshotsRemainImmutable() {
        val log = UserLog()
        val kinds = listOf(UserLogKind.KEY, UserLogKind.WARNING, UserLogKind.ERROR)
        repeat(3000) { log.add("entry $it", kind = kinds[it % kinds.size]) }
        val saved = log.lines.value
        assertEquals(2500, saved.size)
        val longText = "字".repeat(5000)
        repeat(150) { log.add("$it $longText", kind = kinds[it % kinds.size]) }
        assertTrue(log.lines.value.sumOf { it.text.length } <= 512 * 1024)
        assertTrue(log.lines.value.last().text.length <= 4096)
        assertEquals("entry 2999", saved.last().text)
    }

    @Test fun pendingDraftCanCancelOrApproveNavigation(){val guard=NavigationGuard();var called=0;var pending:(()->Unit)?=null;guard.intercept={pending=it};guard.request{called++};assertEquals(0,called);pending=null;assertEquals(0,called);guard.request{called++};pending!!();assertEquals(1,called)}
    @Test fun idleAndBusyAndMissingFieldsHaveExplicitGates(){
        val idle=RunConsoleState();assertEquals("尚未选择账号",startMissing(DesktopTask.BATCH,idle,true,true))
        assertEquals("模拟器未连接",startMissing(DesktopTask.RECOGNIZE,idle,true,false))
        assertEquals("当前任务正在运行",startMissing(DesktopTask.RECOGNIZE,idle.copy(busy=true),true,false))
        assertEquals("正在停止任务",startMissing(DesktopTask.RECOGNIZE,idle.copy(busy=true,stopping=true),true,false))
    }
    @Test fun allBatchHaltReasonsRetainRawDetailsAndProvideAction(){
        LabyrinthBatchHaltReason.entries.forEach{reason->val info=explainStop(reason,"原始原因 ${reason.name}");assertEquals("原始原因 ${reason.name}",info.original);assertTrue(info.advice.isNotBlank());assertTrue(info.action.isNotBlank())}
        assertTrue(explainStop(LabyrinthBatchHaltReason.FATAL_RUN,"已识别战斗失败页，但缺少本次战斗上下文；未自动点击结束或重新挑战").advice.contains("标题画面"))
    }
    @Test fun ratingsMatchUpstreamExplicitApplyRestoreAndCancelSemantics(){
        assertEquals("57",ScoreEdits.initial(null,56.7));assertEquals("0",ScoreEdits.initial(0,56.7));assertEquals("",ScoreEdits.initial(null,null))
        val calls=mutableListOf<Pair<String,Int?>>()
        val change:(String,Int?)->Unit={id,n->calls+=id to n}
        assertTrue(ScoreEdits.apply("1013","0",change));assertTrue(ScoreEdits.apply("1013","100",change))
        assertFalse(ScoreEdits.apply("1013","101",change));assertFalse(ScoreEdits.apply("1013","",change));assertFalse(ScoreEdits.apply("1013","-1",change))
        ScoreEdits.restore("1013",100,change);ScoreEdits.restore("1063",null,change)
        assertEquals(listOf("1013" to 0,"1013" to 100,"1013" to null),calls)
    }
    @Test fun logKindsAreExplicitAndRepeatsCountAfterRedaction(){
        val log=UserLog();log.add("重复行");log.add("重复行");assertEquals(2,log.lines.value.single().repeats)
        log.add("关键动作",kind=UserLogKind.KEY);log.add("注意",kind=UserLogKind.WARNING);log.add("错误",true)
        assertEquals(listOf(UserLogKind.NORMAL,UserLogKind.KEY,UserLogKind.WARNING,UserLogKind.ERROR),log.lines.value.map{it.kind})
    }

    @Test fun onlyOldestNormalLogsAreTrimmedUntilExplicitClear() {
        val log = UserLog()
        val normalMessages = List(2500) { "普通日志 $it" }
        log.add("关键动作", kind = UserLogKind.KEY)
        normalMessages.forEachIndexed { index, message ->
            when (index) {
                1000 -> log.add("注意", kind = UserLogKind.WARNING)
                2000 -> log.add("错误", kind = UserLogKind.ERROR)
            }
            log.add(message)
        }

        val lines = log.lines.value
        assertEquals(normalMessages.takeLast(2000), lines.filter { it.kind == UserLogKind.NORMAL }.map { it.text })
        val keyPositions = lines.indices.filter { lines[it].kind != UserLogKind.NORMAL }
        assertEquals(listOf(0, 501, 1502), keyPositions)
        assertEquals(
            listOf(UserLogKind.KEY to "关键动作", UserLogKind.WARNING to "注意", UserLogKind.ERROR to "错误"),
            keyPositions.map { lines[it].kind to lines[it].text },
        )
        log.clear()
        assertTrue(log.lines.value.isEmpty())
    }
}

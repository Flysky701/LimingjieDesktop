package com.landosol.toolbox.desktop.app.ux

import com.landosol.toolbox.account.AccountListItem
import com.landosol.toolbox.desktop.app.adapters.storage.*
import com.landosol.toolbox.desktop.app.ui.*
import com.landosol.toolbox.labyrinth.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RunSetupDraftTest {
    @get:Rule val directory=TemporaryFolder()
    private val ready=LabyrinthUiState(selectedAccount=AccountListItem(7,"示例账号","示例服务器",null,true),settingsReady=true)

    @Test fun quickEditsKeepAdvancedRulesAndUseUpstreamLimits() {
        val source=ready.copy(selectedArea3BossIds=setOf(319604),selectedArea5BossIds=emptySet(),retireExisting=false,thirdBlockChoice=LabyrinthThirdBlockChoice.EITHER)
        val draft=RunSetupDraft(source,listOf(DesktopGoal(1,3,false)))
        assertEquals("账号凭据缺失",startMissing(DesktopTask.REROLL,RunConsoleState(task=source),true,true,false))
        assertEquals("正在检查账号凭据",startMissing(DesktopTask.READ,RunConsoleState(task=source),true,true,null))
        draft.settings=draft.settings.copy(difficulty=2,routeEvaluationMode=LabyrinthRouteEvaluationMode.VALUE_ROUTE,valueAllowance=2,rerollUntilFound=false,maxAttempts="800")
        assertNull(draft.validationError(source))
        val merged = draft.settingsToSave(source)
        assertEquals(LabyrinthRouteEvaluationMode.VALUE_ROUTE, merged.routeEvaluationMode)
        assertEquals(2, merged.valueAllowance)
        assertEquals(setOf(319604),merged.area3BossIds)
        assertTrue(merged.area5BossIds.isEmpty())
        assertFalse(merged.retireExisting)
        assertEquals(LabyrinthThirdBlockChoice.EITHER,merged.thirdBlockChoice)
        draft.settings=draft.settings.copy(maxAttempts="801")
        assertEquals("最大尝试次数无效",draft.validationError(source))
        draft.settings=draft.settings.copy(maxAttempts="1",difficulty=5)
        assertEquals("所选难度尚未解锁",draft.validationError(source.copy(availableDifficulties=listOf(1,2,3))))
    }

    @Test fun lateAccountLoadAndAdvancedReturnPreserveOnlyUneditedParts() {
        val loading=ready.copy(settingsReady=false)
        val draft=RunSetupDraft(loading,emptyList())
        draft.goals=draft.goals.map{if(it.guildId==1)it.copy(count="4")else it}
        val loaded=ready.copy(selectedDifficulty=2,valueAllowance=0,selectedArea3BossIds=emptySet(),retireExisting=false)
        assertEquals(loaded.rerollSettings(),draft.settingsToSave(loaded))
        draft.sync(loaded,emptyList())
        assertEquals(2,draft.settings.difficulty)
        assertEquals("4",draft.goals.first().count)
        assertFalse(draft.settings.retireExisting)
        assertTrue(draft.settings.area3BossIds.isEmpty())
        assertTrue(draft.dirty)
        assertEquals("常用配置尚未保存",runSetupBlock(draft.dirty,false))
        draft.reset(loaded,listOf(DesktopGoal(1,4)))
        assertFalse(draft.dirty)
        val advanced=loaded.copy(selectedDifficulty=3,selectedArea3BossIds=emptySet(),retireExisting=false)
        draft.sync(advanced,listOf(DesktopGoal(1,2,false)))
        assertEquals(advanced.rerollSettings(),draft.settings)
        assertEquals(listOf(DesktopGoal(1,2,false)),draft.savedGoals())
        assertNull(runSetupBlock(draft.dirty,false))
        assertEquals("请先返回运行台",runSetupBlock(false,true))
        draft.goals=draft.goals.map{it.copy(count="0")}
        assertTrue(draft.savedGoals().isEmpty())
        draft.reset(advanced,listOf(DesktopGoal(1,2,false)))
        assertFalse(draft.dirty)
    }

    @Test fun preferencesReopenLastTaskAndTargetsWithoutChangingOtherPreferences() {
        val root=directory.root.toPath()
        DesktopPreferencesStore(root){fail(it)}.apply {
            update{it.copy(theme=DesktopThemeMode.DARK,selectedTask=DesktopTask.REROLL.name,goals=listOf(DesktopGoal(1,99,false),DesktopGoal(5,2),DesktopGoal(6,3),DesktopGoal(10,4,false)))}
        }
        val loaded=DesktopPreferencesStore(root){fail(it)}.state.value
        assertEquals(DesktopTask.REROLL.name,loaded.selectedTask)
        assertEquals(listOf(DesktopGoal(1,99,false),DesktopGoal(5,2),DesktopGoal(6,3),DesktopGoal(10,4,false)),loaded.goals)
        assertEquals(DesktopThemeMode.DARK,loaded.theme)
        val draft=RunSetupDraft(ready,loaded.goals)
        assertEquals((1..10).toList(),draft.goals.map { it.guildId })
        assertEquals(loaded.goals,draft.savedGoals())
        assertFalse(draft.dirty)
    }

    @Test fun targetScoreMergesDifferentiallyAndValidatesRange() {
        val source = ready.copy(targetScore = 50_000L, valueAllowance = 1)
        val draft = RunSetupDraft(source, emptyList())
        draft.settings = draft.settings.copy(targetScore = 53_000L)
        val updatedFromLaterLoad = source.copy(valueAllowance = 0, targetScore = 48_000L)
        val merged = draft.settingsToSave(updatedFromLaterLoad)
        assertEquals(53_000L, merged.targetScore)
        assertEquals(0, merged.valueAllowance)
        assertNull(draft.validationError(updatedFromLaterLoad))

        draft.settings = draft.settings.copy(targetScore = LabyrinthRerollOptions.MAX_TARGET_SCORE + 1)
        assertTrue(draft.validationError(updatedFromLaterLoad)?.contains("刷分目标无效") == true)
    }

    @Test fun syncClearsDirtyWhenIncomingBaselineAcknowledgesEditedGoalsAndSettings() {
        val initial = ready.copy(targetScore = 51_000L)
        val draft = RunSetupDraft(initial, listOf(DesktopGoal(3, 10, true)))
        assertFalse(draft.dirty)

        draft.settings = draft.settings.copy(targetScore = 50_000L)
        draft.goals = draft.goals.map { if (it.guildId == 3) it.copy(count = "5") else it }
        assertTrue(draft.dirty)

        // Late unrelated update keeps dirty edits intact.
        draft.sync(initial, listOf(DesktopGoal(3, 10, true)))
        assertTrue(draft.dirty)
        assertEquals(50_000L, draft.settings.targetScore)
        assertEquals(listOf(DesktopGoal(3, 5, true)), draft.savedGoals())

        // Incoming baseline acknowledging the exact edited targetScore and goals clears dirty.
        draft.sync(initial.copy(targetScore = 50_000L), listOf(DesktopGoal(3, 5, true)))
        assertFalse(draft.dirty)
        assertEquals(50_000L, draft.settings.targetScore)
        assertEquals(listOf(DesktopGoal(3, 5, true)), draft.savedGoals())
    }

    @Test fun routeModeSwitchesUnifyThirdBlockChoiceAndPersistCustomNodePlan() {
        val source = ready.copy(
            routeEvaluationMode = LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP,
            thirdBlockChoice = LabyrinthThirdBlockChoice.EVENT,
            customNodePlan = LabyrinthCustomNodePlan(
                area1Column3 = com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes.EVENT,
                thirdBlockChoice = LabyrinthThirdBlockChoice.RELIC,
            ),
        )
        val draft = RunSetupDraft(source, emptyList())
        draft.settings = draft.settings.selectDesktopRouteMode(DesktopRouteMode.TEMPLATE)
        assertEquals(LabyrinthRouteEvaluationMode.CUSTOM_NODES, draft.settings.routeEvaluationMode)
        assertEquals(LabyrinthThirdBlockChoice.EVENT, draft.settings.customNodePlan.thirdBlockChoice)
        assertEquals(com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes.EVENT, draft.settings.customNodePlan.area1Column3)

        val saved = draft.settingsToSave(source)
        assertEquals(LabyrinthRouteEvaluationMode.CUSTOM_NODES, saved.routeEvaluationMode)
        assertEquals(LabyrinthThirdBlockChoice.EVENT, saved.customNodePlan.thirdBlockChoice)
        assertEquals(com.landosol.toolbox.labyrinth.node.LabyrinthNodeTypes.EVENT, saved.customNodePlan.area1Column3)

        // Switching strict off then back on preserves thirdBlockChoice cleanly.
        val relaxed = saved.withTemplateStrict(false)
        assertEquals(LabyrinthRouteEvaluationMode.LEGACY_TEMPLATE, relaxed.routeEvaluationMode)
        assertFalse(relaxed.perfectStart)
        assertEquals(LabyrinthThirdBlockChoice.EVENT, relaxed.thirdBlockChoice)
        val restored = relaxed.withTemplateStrict(true)
        assertEquals(LabyrinthRouteEvaluationMode.CUSTOM_NODES, restored.routeEvaluationMode)
        assertTrue(restored.perfectStart)
        assertEquals(LabyrinthThirdBlockChoice.EVENT, restored.customNodePlan.thirdBlockChoice)

        // Switching from CUSTOM_NODES back to OFFICIAL_SCORE carries customNodePlan.thirdBlockChoice.
        val backToOfficial = restored.copy(
            customNodePlan = restored.customNodePlan.copy(thirdBlockChoice = LabyrinthThirdBlockChoice.RELIC),
        ).selectDesktopRouteMode(DesktopRouteMode.OFFICIAL_SCORE)
        assertEquals(LabyrinthRouteEvaluationMode.OFFICIAL_SCORE_DP, backToOfficial.routeEvaluationMode)
        assertEquals(LabyrinthThirdBlockChoice.RELIC, backToOfficial.thirdBlockChoice)
    }

    @Test fun scoreTargetBadgeOmitsZeroTargetAndProbabilityWhenUnset() {
        val noTarget = LabyrinthScoreTargetStatus(
            targetScore = 0L,
            confirmedPts = 31_200L,
            expectedScore = 51_800L,
            hardUpperBound = 57_400L,
            probReachTarget = 1.0,
            willRetire = false,
            usedModel = true,
            reason = "未设置刷分目标",
        )
        assertEquals("已确认 31200 · 期望 51800 · 上界 57400", formatScoreTargetBadge(noTarget))

        val withTarget = LabyrinthScoreTargetStatus(
            targetScore = 50_000L,
            confirmedPts = 31_200L,
            expectedScore = 51_800L,
            hardUpperBound = 57_400L,
            probReachTarget = 0.654,
            willRetire = false,
            usedModel = true,
            reason = "预计可达标",
        )
        assertEquals("目标 50000 · 已确认 31200 · 期望 51800 · 上界 57400 · 达标率 65.4%", formatScoreTargetBadge(withTarget))

        val retiring = withTarget.copy(hardUpperBound = 49_000L, probReachTarget = 0.0, willRetire = true)
        assertEquals("目标 50000 · 已确认 31200 · 期望 51800 · 上界 49000 · 达标率 0% · 准备撤退", formatScoreTargetBadge(retiring))

        val settledNoTarget = noTarget.copy(confirmedPts = 54_000L, settledScore = 54_820L)
        assertEquals("实得 54820 · 账本 54000", formatScoreTargetBadge(settledNoTarget))

        val settledWithTarget = withTarget.copy(confirmedPts = 54_000L, settledScore = 54_820L)
        assertEquals("目标 50000 · 实得 54820 · 账本 54000", formatScoreTargetBadge(settledWithTarget))
    }
}

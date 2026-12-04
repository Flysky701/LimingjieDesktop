package com.landosol.toolbox.desktop.app.strategy

import com.landosol.toolbox.labyrinth.LabyrinthBattleTeamRecommendation
import com.landosol.toolbox.labyrinth.LabyrinthCombatContext
import com.landosol.toolbox.labyrinth.LabyrinthCombatKind
import com.landosol.toolbox.labyrinth.LabyrinthRecommendedTeamMember
import com.landosol.toolbox.labyrinth.LabyrinthTeamDamageType
import com.landosol.toolbox.labyrinth.kernel.planning.BattleExam
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleConfidenceTier
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleModelAssessment
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleModelDecisionStatus
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleModelTrace
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopBattleDecisionTest {
    @Test fun `cluster win probabilities are logged only for normal battles`() {
        val member = LabyrinthRecommendedTeamMember("1001", "角色")
        val recommendation = LabyrinthBattleTeamRecommendation(
            members = listOf(member),
            damageType = LabyrinthTeamDamageType.PHYSICAL,
            score = 0.8,
            vanguard = member,
            survivalAnchor = null,
            reasons = emptyList(),
            defenseMarkStacks = 0,
            targetCount = 1,
            modelAssessment = BattleModelAssessment(
                tier = BattleConfidenceTier.SAFE, pWin = 0.8, winRemTime = 0.4,
                damageMean = 1.0, evaluatedCandidates = 1, adopted = true,
                clusterWinProbs = listOf(0.8, 0.7, 0.6, 0.5),
            ),
        )
        fun log(kind: LabyrinthCombatKind, questId: Int) = recommendation.copy(
            modelTrace = BattleModelTrace(BattleModelDecisionStatus.ADOPTED, questId),
        ).desktopDecisionText(LabyrinthCombatContext(kind))

        val normal = log(LabyrinthCombatKind.NORMAL, 770220101)
        assertTrue(normal, "普通战各簇胜率 80.0% / 70.0% / 60.0% / 50.0%" in normal)
        val unknownNormal = log(LabyrinthCombatKind.NORMAL, BattleExam.UNRECOGNIZED_QUEST)
        assertTrue(unknownNormal, "普通战各簇胜率 常规 80.0% / 物盾 70.0% / 蓝魔像 60.0% / 布丁 50.0%" in unknownNormal)

        for (kind in listOf(LabyrinthCombatKind.EX, LabyrinthCombatKind.BOSS)) {
            val text = log(kind, 770220901)
            assertFalse(text, "普通战各簇胜率" in text)
        }
    }
}

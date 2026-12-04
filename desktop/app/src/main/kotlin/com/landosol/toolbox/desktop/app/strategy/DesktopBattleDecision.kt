package com.landosol.toolbox.desktop.app.strategy

import com.landosol.toolbox.labyrinth.LabyrinthBattleTeamRecommendation
import com.landosol.toolbox.labyrinth.LabyrinthCombatContext
import com.landosol.toolbox.labyrinth.LabyrinthCombatKind
import com.landosol.toolbox.labyrinth.kernel.planning.BattleExam
import com.landosol.toolbox.labyrinth.kernel.planning.remainingGameSeconds
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleModelDecisionStatus
import com.landosol.toolbox.labyrinth.summary
import java.util.Locale

internal fun battleDecisionPrefix(combat: LabyrinthCombatContext?, questId: Int? = null): String {
    val battle = when (combat?.kind) {
        LabyrinthCombatKind.NORMAL -> "普通战"
        LabyrinthCombatKind.EX -> "EX战"
        LabyrinthCombatKind.BOSS -> "Boss第${combat.teamIndex}队"
        null -> "战斗"
    }
    return "[${battle}${questId?.takeUnless { it == BattleExam.UNRECOGNIZED_QUEST }?.let { " · 关卡$it" }.orEmpty()}]"
}

internal fun LabyrinthBattleTeamRecommendation.desktopDecisionText(combat: LabyrinthCombatContext?): String {
    val trace = modelTrace
    val normal = combat?.kind == LabyrinthCombatKind.NORMAL
    val unknownNormal = normal && trace?.questId == BattleExam.UNRECOGNIZED_QUEST
    val source = when (trace?.status) {
        BattleModelDecisionStatus.ADOPTED -> if (unknownNormal) "NN编组（未知普通战）" else "NN选队"
        BattleModelDecisionStatus.LOW_CONFIDENCE_FALLBACK -> "NN低胜率回退规则"
        BattleModelDecisionStatus.LOAD_OR_INFERENCE_FAILED -> "NN异常回退规则"
        else -> "规则编组"
    }
    val assessment = modelAssessment?.summary(plannedBossTeamCount)
    fun percent(value: Double) = String.format(Locale.ROOT, "%.1f%%", value * 100.0)
    val diagnostics = modelAssessment?.let { model ->
        listOfNotNull(
            model.winRemTime.takeIf { unknownNormal }?.let {
                String.format(Locale.ROOT, "预计余时 %.1f 秒", remainingGameSeconds(it))
            },
            model.pWinEpistemicStd?.let { "胜率认知标准差 ${percent(it)}" },
            model.conservativePWin?.let { "保守胜率 ${percent(it)}" },
            model.winRemTimeStd?.let { "剩余时间比标准差 ${percent(it)}" },
            model.clusterWinProbs.takeIf { normal && it.isNotEmpty() }?.let { probabilities ->
                if (unknownNormal && probabilities.size == 4) {
                    listOf("常规", "物盾", "蓝魔像", "布丁").zip(probabilities)
                        .joinToString(" / ", "普通战各簇胜率 ") { (label, probability) -> "$label ${percent(probability)}" }
                } else probabilities.joinToString(" / ", "普通战各簇胜率 ", transform = ::percent)
            },
        )
    }.orEmpty()
    val explanation = listOfNotNull(
        assessment,
        when {
            trace == null -> null
            trace.status == BattleModelDecisionStatus.ADOPTED -> trace.detail?.takeIf { it != assessment && it.isNotBlank() }
            trace.status == BattleModelDecisionStatus.NO_QUEST_ID && combat?.kind == LabyrinthCombatKind.NORMAL ->
                "普通战无questId，按规则编组"
            else -> trace.detail ?: trace.status.label
        },
    ).plus(diagnostics).joinToString(" · ")
    val team = members.joinToString("、") { it.displayName }
    return "${battleDecisionPrefix(combat, trace?.questId)} $source" +
        explanation.takeIf(String::isNotBlank)?.let { "（$it）" }.orEmpty() + "：$team"
}

package com.landosol.toolbox.desktop.app.strategy

import com.landosol.toolbox.automation.AutomationSessionId
import com.landosol.toolbox.desktop.app.UserLog
import com.landosol.toolbox.desktop.app.UserLogKind
import com.landosol.toolbox.labyrinth.LabyrinthEntryRecognitionSessionState
import com.landosol.toolbox.labyrinth.LabyrinthEventChoiceDecision
import com.landosol.toolbox.labyrinth.LabyrinthPathBDecisionSummary
import com.landosol.toolbox.labyrinth.LabyrinthRoleRewardChoiceDecision
import kotlinx.coroutines.flow.StateFlow

internal class PathBDecisionLogObserver(private val log: UserLog, private val domain: String) {
    suspend fun observe(recognition: StateFlow<LabyrinthEntryRecognitionSessionState>) {
        var visit: Pair<AutomationSessionId?, Int?>? = null
        val logged = mutableSetOf<LabyrinthPathBDecisionSummary>()
        recognition.collect { state ->
            val nextVisit = (state.sessionId to state.routeProgress?.visitedCount).takeIf { state.running }
            if (visit != nextVisit) {
                visit = nextVisit
                logged.clear()
            }
            if (nextVisit == null) return@collect

            fun report(summary: LabyrinthPathBDecisionSummary?) {
                if (summary == null || !logged.add(summary)) return
                val source = if (summary.source == "PathB-NN") "PathB(NN)" else "PathB(官方分)"
                val message = "$source ${summary.title}：${summary.target}；${summary.detail}"
                log.add(message, kind = UserLogKind.KEY, domain = domain)
            }

            (state.roleRewardChoiceDecision as? LabyrinthRoleRewardChoiceDecision.Select)?.let { decision ->
                decision.planningSource?.takeIf { it.startsWith("PathB") }?.let { source ->
                    report(LabyrinthPathBDecisionSummary(source, "角色三选一", decision.displayName,
                        decision.explanation.joinToString("；")))
                }
            }
            (state.eventChoiceDecision as? LabyrinthEventChoiceDecision.Select)?.let { decision ->
                decision.planningSource?.takeIf { it.startsWith("PathB") }?.let { source ->
                    report(LabyrinthPathBDecisionSummary(source, "事件选择", "${decision.eventId} ${decision.label}",
                        decision.explanation))
                }
            }
            report(state.pathBDecisionSummary)
        }
    }
}

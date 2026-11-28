package com.landosol.toolbox.desktop.app.strategy

import com.landosol.toolbox.desktop.app.UserLog
import com.landosol.toolbox.desktop.app.UserLogKind
import com.landosol.toolbox.desktop.platform.DesktopSettings
import com.landosol.toolbox.labyrinth.LabyrinthEntryRecognitionSessionState
import com.landosol.toolbox.labyrinth.kernel.strategy.LabyrinthBattleValueEstimator
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.nio.file.Path

internal class DesktopBattleModelLifecycle(
    dataDirectory: Path,
    private val settings: StateFlow<DesktopSettings>,
    private val log: UserLog,
    private val ephemeralCheck: Boolean,
) : AutoCloseable {
    private val model = DesktopBattleModel(
        locationResolver = { resolveBattleBundleLocation(settings.value.battleOnnxBundlePath, dataDirectory) },
        log = { log.add(it, kind = UserLogKind.WARNING, domain = "BattleModel") },
        onInfo = { log.add(it, kind = UserLogKind.KEY, domain = "BattleModel") },
    )
    val status: StateFlow<BattleModelStatus> get() = model.status

    fun inspect(forceReload: Boolean): BattleModelStatus =
        model.inspect(settings.value.battleOnnxEnabled, forceReload, ephemeralCheck)

    fun select(enabled: Boolean, rules: LabyrinthBattleValueEstimator): LabyrinthBattleValueEstimator =
        model.select(enabled, rules)

    private fun modelSettings() = settings.map { it.battleOnnxEnabled to it.battleOnnxBundlePath }.distinctUntilChanged()

    suspend fun observeSharedSettings(refresh: () -> Unit) {
        modelSettings().collect { refresh() }
    }

    suspend fun observeRuntimeSettings(
        recognition: StateFlow<LabyrinthEntryRecognitionSessionState>,
        taskStarting: StateFlow<Boolean>,
        refresh: () -> Unit,
    ) {
        val recognizing = recognition.map { it.running }.distinctUntilChanged()
        combine(modelSettings(), recognizing, taskStarting) { config, running, starting ->
            config.takeUnless { running || starting }
        }.distinctUntilChanged().collect { pending ->
            if (pending != null) refresh()
        }
    }

    suspend fun observeRecommendations(recognition: StateFlow<LabyrinthEntryRecognitionSessionState>) {
        recognition.distinctUntilChanged { previous, next ->
            previous.running == next.running && previous.combatContext == next.combatContext &&
                previous.battleTeamRecommendation == next.battleTeamRecommendation &&
                previous.battleTeamRecommendationUnavailableReason == next.battleTeamRecommendationUnavailableReason
        }.collect { state ->
            if (!state.running) return@collect
            state.battleTeamRecommendation?.let {
                log.add(it.desktopDecisionText(state.combatContext), kind = UserLogKind.KEY)
            }
            state.battleTeamRecommendationUnavailableReason?.let {
                log.add("${battleDecisionPrefix(state.combatContext)} 编组建议不可用：$it", kind = UserLogKind.WARNING)
            }
        }
    }

    override fun close() = model.close()
}

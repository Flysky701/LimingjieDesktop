package com.landosol.toolbox.labyrinth.kernel.battle

import com.landosol.toolbox.labyrinth.kernel.KernelEventKinds as K
import java.util.UUID
import com.landosol.toolbox.labyrinth.LabyrinthBattleWaitDecision
import com.landosol.toolbox.labyrinth.LabyrinthBattleWaitPolicy
import com.landosol.toolbox.labyrinth.LabyrinthBossTeamMode
import com.landosol.toolbox.labyrinth.LabyrinthCombatContext
import com.landosol.toolbox.labyrinth.LabyrinthCombatKind
import com.landosol.toolbox.labyrinth.LabyrinthSpecialEquipmentFlowStage
import com.landosol.toolbox.labyrinth.labyrinthBattleKindLabel
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryFrameResult
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.labyrinth.kernel.KernelDecision
import com.landosol.toolbox.labyrinth.kernel.KernelDomain
import com.landosol.toolbox.labyrinth.kernel.KernelDomainModule
import com.landosol.toolbox.labyrinth.kernel.KernelEncounterFrame
import com.landosol.toolbox.labyrinth.kernel.KernelEncounterKind
import com.landosol.toolbox.labyrinth.kernel.KernelEncounterStack
import com.landosol.toolbox.labyrinth.kernel.KernelEvent
import com.landosol.toolbox.labyrinth.kernel.KernelFrameAction
import com.landosol.toolbox.labyrinth.kernel.KernelModuleStatus
import com.landosol.toolbox.labyrinth.kernel.KernelRuntime
import com.landosol.toolbox.labyrinth.kernel.SessionLifecyclePayload
import com.landosol.toolbox.labyrinth.kernel.StateReducedPayload

internal data class BattleDomainSnapshot(
    val combatContext: LabyrinthCombatContext? = null,
    val battleRetryCount: Int = 0,
    val awaitingRetryBattleAfterFailure: Boolean = false,
    val currentTeamSignatures: Set<String> = emptySet(),
    val failedTeamSignatures: Set<String> = emptySet(),
    val bossTeamMode: LabyrinthBossTeamMode = LabyrinthBossTeamMode.MULTI_TEAM,
    val equipmentStage: LabyrinthSpecialEquipmentFlowStage = LabyrinthSpecialEquipmentFlowStage.INACTIVE,
)

/** Tracks session-owned battle decisions, wait state and nested encounters. */
class BattleDomainModule(
    private val runtime: KernelRuntime,
    private val encounterStack: KernelEncounterStack? = null,
) : KernelDomainModule {
    override val id = "battle"
    override val domain = KernelDomain.BATTLE

    private val frameActions = KernelFrameAction(runtime, domain)
    private var state = BattleDomainSnapshot()
    private var cause: KernelEvent? = null
    internal val currentCause get() = synchronized(runtime) { cause }
    private var nested: KernelEncounterFrame? = null
    internal val battleWait = LabyrinthBattleWaitPolicy()
    private var lastHostBattleWait = LabyrinthBattleWaitDecision.NONE

    override fun status(): KernelModuleStatus = synchronized(runtime) {
        val context = state.combatContext ?: return@synchronized super.status()
        val phase = when {
            state.awaitingRetryBattleAfterFailure -> "retry"
            nested != null -> "nested_battle"
            else -> "battle"
        }
        KernelModuleStatus(id, domain, true, phase, context.kind.name)
    }

    internal fun revokeFrameAction(reason: String) = frameActions.revoke(reason)

    /** The host supplies the selection made by its asynchronous team planner and editor guards. */
    internal fun authorizeEditorAction(
        frame: KernelEvent?, page: LabyrinthEntryPageState, capturedAt: Long, checkedAt: Long,
        action: KernelDecision.Act, state: BattleDomainSnapshot,
    ): KernelFrameAction.Authorization? = synchronized(runtime) {
        this.state = state.copy(combatContext = state.combatContext ?: this.state.combatContext.takeIf { nested != null })
        frameActions.authorize(page.name, capturedAt, checkedAt, frame ?: cause, action, mapOf(
            "combatKind" to this.state.combatContext?.kind?.name.orEmpty(),
            "teamIndex" to this.state.combatContext?.teamIndex?.toString().orEmpty(),
            "retryCount" to state.battleRetryCount.toString(),
            "awaitingRetry" to state.awaitingRetryBattleAfterFailure.toString(),
            "equipmentStage" to state.equipmentStage.name,
            "encounterId" to nested?.id.orEmpty(),
        ))
    }

    internal fun observeBattleWait(
        result: LabyrinthEntryFrameResult, capturedAt: Long, resultNextReady: Boolean,
        plannedTeams: Int, frame: KernelEvent?,
    ): Pair<LabyrinthBattleWaitDecision, KernelEvent?> = synchronized(runtime) {
        val page = result.observation.state
        val decision = battleWait.observe(page, capturedAt, resultNextReady, result.battleHudDigest, plannedTeams)
        val previous = lastHostBattleWait
        lastHostBattleWait = decision
        val event = if (decision != previous) runtime.emit(domain, K.STATE_REDUCED,
            StateReducedPayload(page.name, nested?.id, nested?.parentId, detail = mapOf("wait" to decision.name)),
            frame ?: cause, "battle_wait_${decision.name.lowercase()}").also { cause = it }
        else null
        decision to event
    }

    override fun onKernelEvent(event: KernelEvent, ctx: KernelRuntime) {
        val lifecycle = event.payload as? SessionLifecyclePayload ?: return
        if (ctx === runtime && event.domain == domain && event.traceId == ctx.traceId && lifecycle.phase == "stop") {
            reset(event.traceId)
        }
    }

    override fun reset(traceId: String) = synchronized(runtime) {
        frameActions.revoke("session_reset")
        lastHostBattleWait = LabyrinthBattleWaitDecision.NONE
        exitNestedBattleIfActive("session_reset")
        clearBattle()
        cause = null
        nested = null
    }

    fun enterNestedBattle(parentEventEncounterId: String, combatKind: LabyrinthCombatKind, area: Int?, parentEvent: KernelEvent? = null): KernelEncounterFrame =
        synchronized(runtime) {
            require(parentEventEncounterId.isNotBlank())
            check(nested == null) { "An event-owned battle is already active" }
            if (encounterStack != null) {
                val parent = encounterStack.peek()
                check(parent?.id == parentEventEncounterId && parent.kind == KernelEncounterKind.EVENT) {
                    "The parent event must be at the top of the encounter stack"
                }
            }
            clearBattle()
            val parentCause = runtime.log.byTraceId(runtime.traceId).lastOrNull {
                (it.payload as? StateReducedPayload)?.encounterId == parentEventEncounterId
            }
            cause = parentEvent ?: parentCause ?: cause
            val frame = KernelEncounterFrame(
                id = "battle-${UUID.randomUUID()}",
                kind = KernelEncounterKind.BATTLE,
                parentId = parentEventEncounterId,
                label = labyrinthBattleKindLabel(combatKind),
                metadata = buildMap {
                    put("combatKind", combatKind.name)
                    if (area != null) put("area", area.toString())
                },
            )
            nested = encounterStack?.push(frame, cause) ?: frame
            cause = encounterStack?.lastTransition() ?: cause
            state = state.copy(combatContext = LabyrinthCombatContext(combatKind))
            reduce("BATTLE_ENTERED", frame.metadata)
            requireNotNull(nested)
        }

    fun exitNestedBattleIfActive(outcome: String, parentEvent: KernelEvent? = null): KernelEncounterFrame? = synchronized(runtime) {
        val frame = nested ?: return@synchronized null
        if (encounterStack != null && encounterStack.peek()?.id != frame.id) return@synchronized null
        cause = parentEvent ?: cause
        reduce("BATTLE_EXITED", mapOf("outcome" to outcome))
        clearBattle()
        encounterStack?.popExpected(frame.id, "BATTLE_EXITED", cause)
        cause = encounterStack?.lastTransition() ?: cause
        nested = null
        frame
    }

    internal fun commitHostRetry(switchToMulti: Boolean, receipt: KernelEvent?): BattleDomainSnapshot =
        synchronized(runtime) {
            cause = receipt ?: cause
            if (!state.awaitingRetryBattleAfterFailure) {
                state = state.copy(
                    currentTeamSignatures = emptySet(),
                    failedTeamSignatures = if (switchToMulti) emptySet() else state.failedTeamSignatures + state.currentTeamSignatures,
                    bossTeamMode = if (switchToMulti) LabyrinthBossTeamMode.MULTI_TEAM else state.bossTeamMode,
                    battleRetryCount = if (switchToMulti) 0 else state.battleRetryCount + 1,
                    awaitingRetryBattleAfterFailure = true,
                )
                reduce(if (switchToMulti) "BATTLE_RETRY_SWITCHED_MULTI" else "BATTLE_RETRY_EXECUTED",
                    mapOf("retryCount" to state.battleRetryCount.toString()))
            }
            state
        }

    private fun clearBattle() {
        battleWait.reset()
        state = BattleDomainSnapshot()
    }

    private fun reduce(reason: String, detail: Map<String, String>): KernelEvent =
        runtime.emit(domain, K.STATE_REDUCED, StateReducedPayload("", nested?.id, nested?.parentId,
            encounterStack?.depth(), detail), cause, reason).also { cause = it }
}

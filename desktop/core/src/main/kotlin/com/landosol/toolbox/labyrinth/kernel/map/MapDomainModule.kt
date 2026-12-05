package com.landosol.toolbox.labyrinth.kernel.map

import com.landosol.toolbox.labyrinth.labyrinthNodeClickRectsAreStable
import com.landosol.toolbox.labyrinth.kernel.FrameObservedPayload
import com.landosol.toolbox.labyrinth.kernel.KernelDecision
import com.landosol.toolbox.labyrinth.kernel.KernelDomain
import com.landosol.toolbox.labyrinth.kernel.KernelDomainModule
import com.landosol.toolbox.labyrinth.kernel.KernelEncounterKind
import com.landosol.toolbox.labyrinth.kernel.KernelEncounterStack
import com.landosol.toolbox.labyrinth.kernel.KernelEvent
import com.landosol.toolbox.labyrinth.kernel.KernelEventKinds as K
import com.landosol.toolbox.labyrinth.kernel.KernelFrameAction
import com.landosol.toolbox.labyrinth.kernel.KernelRuntime
import com.landosol.toolbox.labyrinth.kernel.KernelModuleStatus
import com.landosol.toolbox.labyrinth.kernel.StateReducedPayload
import com.landosol.toolbox.labyrinth.node.LabyrinthMapScanDirection
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState

enum class MapActionKind { NODE_CLICK, MOVE_CONFIRM, ORPHAN_DISMISS, MAP_SCROLL, MAP_NUDGE }

data class MapNodeTarget(val nodeId: Long, val nodeType: Int)

data class PendingNodeTransition(
    val targetNodeId: Long,
    val nodeType: Int,
    val clickedAtMillis: Long?,
    val startedAtMillis: Long,
    val confirmedAtMillis: Long? = null,
    val confirmationAttempts: Int = 0,
    val encounterId: String? = null,
)

internal data class MapRouteStability(val nodeId: Long, val rect: EntryPixelRect?, val frames: Int)

class MapDomainModule(
    private val runtime: KernelRuntime,
    private val encounterStack: KernelEncounterStack? = null,
) : KernelDomainModule {
    override val id: String = "map"
    override val domain: KernelDomain = KernelDomain.MAP

    override fun status(): KernelModuleStatus = synchronized(runtime) {
        val phase = when {
            pending != null -> "transition"
            stableFrames > 0 -> "observing"
            else -> return@synchronized super.status()
        }
        KernelModuleStatus(id, domain, true, phase, pending?.targetNodeId?.toString().orEmpty())
    }

    private val frameActions = KernelFrameAction(runtime, domain)
    private var pending: PendingNodeTransition? = null
    private var stableFrames = 0

    internal fun revokeFrameAction(reason: String) = frameActions.revoke(reason)

    /** The route scanner owns topology, viewport and gesture geometry in a live capture. */
    internal fun authorizeRouteAction(
        frame: KernelEvent?, page: LabyrinthEntryPageState, capturedAt: Long, checkedAt: Long,
        action: KernelDecision.Act, transition: PendingNodeTransition?, nodeStableFrames: Int,
        confirmationFrames: Int, scrollAttempts: Int, nudgeAttempts: Int, direction: LabyrinthMapScanDirection?,
    ): KernelFrameAction.Authorization? = synchronized(runtime) {
        pending = transition
        stableFrames = nodeStableFrames
        frameActions.authorize(page.name, capturedAt, checkedAt, frame, action,
            transition?.details().orEmpty() + mapOf(
                "stableFrames" to stableFrames.toString(),
                "confirmationFrames" to confirmationFrames.toString(),
                "scrollAttempts" to scrollAttempts.toString(),
                "nudgeAttempts" to nudgeAttempts.toString(),
                "direction" to direction?.name.orEmpty(),
            ))
    }

    internal fun trackRouteTarget(
        previous: MapRouteStability, target: MapNodeTarget, rect: EntryPixelRect?,
    ): MapRouteStability = synchronized(runtime) {
        val next = if (previous.nodeId == target.nodeId && labyrinthNodeClickRectsAreStable(previous.rect, rect)) {
            previous.copy(frames = previous.frames + 1)
        } else MapRouteStability(target.nodeId, rect, 1)
        stableFrames = next.frames
        next
    }

    internal fun acceptRouteClick(target: MapNodeTarget, at: Long): PendingNodeTransition =
        synchronized(runtime) {
            val encounterId = encounterStack?.peek()?.takeIf { it.kind == KernelEncounterKind.MAP }?.id
            PendingNodeTransition(target.nodeId, target.nodeType, at, at, encounterId = encounterId).also { pending = it }
        }

    internal fun discardRouteClick() = synchronized(runtime) {
        pending = null
        stableFrames = 0
    }

    internal fun acceptRouteConfirmation(targetId: Long, at: Long): PendingNodeTransition? = synchronized(runtime) {
        pending?.takeIf { it.targetNodeId == targetId }?.let {
            it.copy(confirmedAtMillis = at, confirmationAttempts = it.confirmationAttempts + 1).also { next ->
                pending = next
            }
        }
    }

    internal fun recordRouteArrival(
        frame: KernelEvent?, receipt: KernelEvent?, target: MapNodeTarget, page: LabyrinthEntryPageState, capturedAt: Long,
    ): KernelEvent = synchronized(runtime) {
        val parent = runtime.emit(domain, K.FRAME_OBSERVED,
            FrameObservedPayload(page.name, capturedAt),
            receipt ?: frame, KernelFrameAction.HOST_FRAME, frameSeq = frame?.frameSeq, sceneEpoch = frame?.sceneEpoch ?: 0)
        pending = null
        val arrival = runtime.emit(domain, K.STATE_REDUCED, StateReducedPayload(page.name,
            detail = mapOf("targetNodeId" to target.nodeId.toString(), "actualNodeType" to target.nodeType.toString())),
            parent, "node_arrived")
        val map = encounterStack?.peek()?.takeIf { it.kind == KernelEncounterKind.MAP }
        if (map != null) encounterStack?.popExpected(map.id, "node_arrived", arrival)
        arrival
    }

    override fun reset(traceId: String) = synchronized(runtime) {
        frameActions.revoke("session_reset")
        stableFrames = 0
        pending = null
    }

    override fun onKernelEvent(event: KernelEvent, ctx: KernelRuntime) = synchronized(runtime) {
        if (ctx === runtime && event.domain == domain && event.traceId == runtime.traceId &&
            event.kind == K.FRAME_OBSERVED && event.reasonCode != KernelFrameAction.HOST_FRAME &&
            event.payload is FrameObservedPayload
        ) stableFrames = 0
    }

    private fun PendingNodeTransition.details(): Map<String, String> = mapOf(
        "targetNodeId" to targetNodeId.toString(), "nodeType" to nodeType.toString(),
        "startedAtMillis" to startedAtMillis.toString(), "clickedAtMillis" to clickedAtMillis.orEmptyText(),
        "confirmedAtMillis" to confirmedAtMillis.orEmptyText(), "confirmationAttempts" to confirmationAttempts.toString(),
    )

    private fun Long?.orEmptyText() = this?.toString().orEmpty()

}

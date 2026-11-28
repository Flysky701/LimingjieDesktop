package com.landosol.toolbox.labyrinth.kernel

import com.landosol.toolbox.labyrinth.kernel.map.MapNodeTarget
import com.landosol.toolbox.labyrinth.kernel.map.MapRouteStability
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MapDomainKernelTest {
    @Test fun routeConfirmationAndArrivalKeepTheClickReceiptAndCloseOnlyTheMapEncounter() {
        val runtime = KernelRuntime()
        val bundle = LabyrinthKernelBundle(runtime)
        val parent = bundle.encounterStack.push(KernelEncounterFrame("event", KernelEncounterKind.EVENT))
        val encounter = bundle.encounterStack.push(KernelEncounterFrame("map", KernelEncounterKind.MAP, parent.id))
        val target = MapNodeTarget(42, 1)
        val rect = EntryPixelRect(20, 30, 40, 50)
        val map = bundle.map
        val first = map.trackRouteTarget(MapRouteStability(-1, null, 0), target, rect)
        assertEquals(2, map.trackRouteTarget(first, target, rect).frames)

        val click = map.acceptRouteClick(target, 100)
        assertEquals(encounter.id, click.encounterId)
        assertNull(map.acceptRouteConfirmation(43, 200))
        val authorization = requireNotNull(map.authorizeRouteAction(null, LabyrinthEntryPageState.NODE_SELECTION,
            200, 200, KernelDecision.Act("MOVE_CONFIRM", "确认移动", "42", rect), click, 2, 2, 0, 0, null))
        authorization.dispatch()
        val receipt = requireNotNull(authorization.receipt("Executed"))
        assertEquals(click.copy(confirmedAtMillis = 201, confirmationAttempts = 1), map.acceptRouteConfirmation(42, 201))

        val arrival = map.recordRouteArrival(null, receipt, target, LabyrinthEntryPageState.BATTLE_CHALLENGE, 300)
        assertEquals(receipt.eventSeq, runtime.log.byTraceId(runtime.traceId).single { it.eventSeq == arrival.causeEventSeq }.causeEventSeq)
        assertEquals("42", (arrival.payload as StateReducedPayload).detail["targetNodeId"])
        assertEquals(parent, bundle.encounterStack.peek())
        assertNull(map.acceptRouteConfirmation(42, 301))
    }
}

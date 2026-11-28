package com.landosol.toolbox.labyrinth.kernel

import com.landosol.toolbox.labyrinth.LabyrinthBossTeamMode
import com.landosol.toolbox.labyrinth.LabyrinthCombatKind
import com.landosol.toolbox.labyrinth.kernel.battle.BattleDomainSnapshot
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class BattleDomainKernelTest {
    @Test fun nestedBattleCommitsTheAuthorizedRetryOnceAndReturnsToItsEvent() {
        val runtime = KernelRuntime()
        val bundle = LabyrinthKernelBundle(runtime)
        val parent = bundle.encounterStack.push(KernelEncounterFrame("event", KernelEncounterKind.EVENT))
        val battle = bundle.battle
        val nested = battle.enterNestedBattle(parent.id, LabyrinthCombatKind.BOSS, 2)
        val authorization = requireNotNull(battle.authorizeEditorAction(
            battle.currentCause, LabyrinthEntryPageState.BATTLE_FAILED, 10, 10,
            KernelDecision.Act("BATTLE_RETRY", "重新挑战"),
            BattleDomainSnapshot(currentTeamSignatures = setOf("team"), bossTeamMode = LabyrinthBossTeamMode.SINGLE_TEAM),
        ))
        authorization.dispatch()
        val receipt = requireNotNull(authorization.receipt("Executed"))
        val retry = battle.commitHostRetry(false, receipt)
        assertFalse(authorization.permit.isCurrent(10))
        assertEquals(1, retry.battleRetryCount)
        assertEquals(setOf("team"), retry.failedTeamSignatures)
        assertEquals(retry, battle.commitHostRetry(false, receipt))
        assertEquals("retry", battle.status().phase)
        assertEquals(nested, battle.exitNestedBattleIfActive("settled", receipt))
        assertEquals(parent, bundle.encounterStack.peek())
        assertFalse(battle.status().active)
    }
}

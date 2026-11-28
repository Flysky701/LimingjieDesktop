package com.landosol.toolbox.labyrinth.kernel

import com.landosol.toolbox.labyrinth.LabyrinthObservedRelic
import com.landosol.toolbox.labyrinth.LabyrinthRelicChoicePolicy
import com.landosol.toolbox.labyrinth.LabyrinthRelicMark
import com.landosol.toolbox.labyrinth.LabyrinthRelicStackLedger
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState
import com.landosol.toolbox.labyrinth.vision.LabyrinthRelicMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RewardTailDomainTest {
    @Test fun verifiedRelicPreparesTheSessionLedgerAndUsesItsOpeningBaseline() {
        val reward = LabyrinthKernelBundle(KernelRuntime()).reward
        val ledger = LabyrinthRelicStackLedger()
        val mark = LabyrinthRelicMark.DEFENSE
        val rect = EntryPixelRect(100, 200, 100, 100)
        val relic = LabyrinthRelicMatch("slot", "new", "新遗物", mark.label, "3", null, 0.99, rect, iconRect = rect)
        val owned = listOf(LabyrinthObservedRelic("old", "旧遗物", mark.label, "2", "", 1.0, 1, 1))
        val policy = LabyrinthRelicChoicePolicy()
        assertFalse(reward.prepareRelicAcquisition(relic.copy(relicId = "old"), owned, true, ledger, policy))
        assertTrue(reward.prepareRelicAcquisition(relic, owned, true, ledger, policy))
        assertTrue(ledger.acquired("new", 100))
        assertEquals(5, ledger.stacks[mark])
    }

    @Test fun resetInvalidatesTheHostRewardPermitAndPendingRoleRound() {
        val runtime = KernelRuntime()
        val reward = LabyrinthKernelBundle(runtime).reward
        val authorization = requireNotNull(reward.authorizeRewardAction(null,
            LabyrinthEntryPageState.INITIAL_CHARACTER_SELECTION, 10, 10,
            KernelDecision.Act("SELECT_ROLE_REWARD", "选择角色", "1001"), emptyMap()))
        val round = requireNotNull(reward.roleRewardRound.submit("1001", mapOf("left" to "1001"), 10))
        runtime.resetSession("next")
        assertFalse(authorization.permit.isCurrent(10))
        assertFalse(reward.roleRewardRound.isCurrent(round))
    }
}

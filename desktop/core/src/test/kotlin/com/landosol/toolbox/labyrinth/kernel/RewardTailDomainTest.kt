package com.landosol.toolbox.labyrinth.kernel

import com.landosol.toolbox.labyrinth.LabyrinthObservedRelic
import com.landosol.toolbox.labyrinth.LabyrinthRelicChoicePolicy
import com.landosol.toolbox.labyrinth.LabyrinthRelicMark
import com.landosol.toolbox.labyrinth.LabyrinthRelicStackLedger
import com.landosol.toolbox.labyrinth.SELECTION_COMMIT_RETRY_MILLIS
import com.landosol.toolbox.labyrinth.kernel.reward.RoleRewardCommitRetryOutcome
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

    @Test fun expiredRoleSelectionCommitRearmsOnlyWhenTargetStaysVisibleAndRespectsRetryBudget() {
        val reward = LabyrinthKernelBundle(KernelRuntime()).reward
        val slots = mapOf("role_reward_left" to "1001", "role_reward_center" to "1002")
        val token = requireNotNull(reward.roleRewardRound.submit("1001", slots, 1_000L))
        assertTrue(reward.roleRewardRound.inputFinished(token, 1_100L))

        // Before the commit retry window elapses, keep waiting without unlocking dispatch.
        assertEquals(
            RoleRewardCommitRetryOutcome.None,
            reward.evaluateExpiredRoleSelectionCommit(true, slots, 1_100L + SELECTION_COMMIT_RETRY_MILLIS - 1L, 0, 3),
        )
        assertTrue(reward.roleRewardRound.blocksDispatch())

        // If the chosen role is no longer safely visible, never re-arm blindly (a new round may be loading).
        assertEquals(
            RoleRewardCommitRetryOutcome.None,
            reward.evaluateExpiredRoleSelectionCommit(
                true,
                mapOf("role_reward_center" to "1002"),
                1_100L + SELECTION_COMMIT_RETRY_MILLIS,
                0,
                3,
            ),
        )
        assertTrue(reward.roleRewardRound.blocksDispatch())

        // Once expired with the chosen role still visible, re-arm the exact same locked target.
        val rearmed = reward.evaluateExpiredRoleSelectionCommit(
            true,
            slots,
            1_100L + SELECTION_COMMIT_RETRY_MILLIS,
            0,
            3,
        )
        assertEquals(RoleRewardCommitRetryOutcome.Rearmed("1001", 1, SELECTION_COMMIT_RETRY_MILLIS), rearmed)
        assertTrue(reward.roleRewardRound.retryReady())
        assertTrue(reward.roleRewardRound.blocksPlanning())
        assertFalse(reward.roleRewardRound.blocksDispatch())
        assertEquals("1001", reward.roleRewardRound.selectedId())

        // Once the retry budget is spent, stop rather than unlocking another tap.
        val retryToken = requireNotNull(reward.roleRewardRound.submit("1001", slots, 8_000L))
        assertTrue(reward.roleRewardRound.inputFinished(retryToken, 8_100L))
        val exhausted = reward.evaluateExpiredRoleSelectionCommit(
            true,
            slots,
            8_100L + SELECTION_COMMIT_RETRY_MILLIS,
            completedRetries = 3,
            maxRetries = 3,
        )
        assertEquals(RoleRewardCommitRetryOutcome.Exhausted("1001", 4, SELECTION_COMMIT_RETRY_MILLIS), exhausted)
        assertTrue(reward.roleRewardRound.blocksDispatch())
    }
}

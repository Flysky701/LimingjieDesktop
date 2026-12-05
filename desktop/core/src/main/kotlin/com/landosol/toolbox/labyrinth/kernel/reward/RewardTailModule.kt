package com.landosol.toolbox.labyrinth.kernel.reward

import com.landosol.toolbox.labyrinth.LabyrinthObservedRelic
import com.landosol.toolbox.labyrinth.LabyrinthRelicChoicePolicy
import com.landosol.toolbox.labyrinth.LabyrinthRelicMark
import com.landosol.toolbox.labyrinth.LabyrinthRelicStackLedger
import com.landosol.toolbox.labyrinth.LabyrinthRoleRewardRound
import com.landosol.toolbox.labyrinth.isSpecialLabyrinthRelic
import com.landosol.toolbox.labyrinth.labyrinthEventFreeRoleReconcileSelection
import com.landosol.toolbox.labyrinth.kernel.FrameObservedPayload
import com.landosol.toolbox.labyrinth.kernel.KernelDecision
import com.landosol.toolbox.labyrinth.kernel.KernelDomain
import com.landosol.toolbox.labyrinth.kernel.KernelDomainModule
import com.landosol.toolbox.labyrinth.kernel.KernelEvent
import com.landosol.toolbox.labyrinth.kernel.KernelEventKinds as K
import com.landosol.toolbox.labyrinth.kernel.KernelFrameAction
import com.landosol.toolbox.labyrinth.kernel.KernelRuntime
import com.landosol.toolbox.labyrinth.kernel.KernelModuleStatus
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryPageState as Page
import com.landosol.toolbox.labyrinth.vision.LabyrinthLinkChoiceMatch
import com.landosol.toolbox.labyrinth.vision.LabyrinthLinkChoiceObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthRelicMatch

enum class RewardActionKind {
    SELECT_RELIC, SELECT_LINK_IMPRINT, SELECT_ROLE_REWARD, CLOSE_CHARACTER_JOINED, CLOSE_ITEM_REWARD,
    ADVANCE_CHARACTER_ACQUISITION, EVENT_FREE_ROLE_SELECT, EVENT_FREE_ROLE_CONFIRM
}

class RewardTailModule(private val runtime: KernelRuntime) : KernelDomainModule {
    override val id = "reward-tail"
    override val domain = KernelDomain.REWARD
    internal val roleRewardRound = LabyrinthRoleRewardRound()
    private var observedPage: String? = null

    override fun status(): KernelModuleStatus = synchronized(runtime) {
        when (val page = observedPage) {
            Page.ITEM_REWARD.name, Page.LINK_CHOICE.name, Page.RELIC_CHOICE.name -> KernelModuleStatus(id, domain, true, page)
            else -> super.status()
        }
    }

    override fun onKernelEvent(event: KernelEvent, ctx: KernelRuntime) = synchronized(runtime) {
        // Host action evidence describes a single tap, not a page transition.
        if (ctx === runtime && event.domain == domain && event.traceId == runtime.traceId &&
            event.kind == K.FRAME_OBSERVED && event.reasonCode != KernelFrameAction.HOST_FRAME
        ) (event.payload as? FrameObservedPayload)?.let { observedPage = it.pageState }
        Unit
    }

    override fun reset(traceId: String) = synchronized(runtime) {
        frameActions.revoke("session_reset")
        observedPage = null
        roleRewardRound.reset()
    }

    private val frameActions = KernelFrameAction(runtime, domain)
    internal fun revokeFrameAction(reason: String) = frameActions.revoke(reason)

    /** A host-planned choice has already passed the roster, ledger and round checks. */
    internal fun authorizeRewardAction(
        frame: KernelEvent?, page: Page, capturedAt: Long, checkedAt: Long,
        action: KernelDecision.Act, state: Map<String, String>,
    ) = frameActions.authorize(page.name, capturedAt, checkedAt, frame, action, state)

    internal fun prepareRelicAcquisition(
        relic: LabyrinthRelicMatch, observedRelics: List<LabyrinthObservedRelic>, openingRelicBaselineKnown: Boolean,
        ledger: LabyrinthRelicStackLedger, policy: LabyrinthRelicChoicePolicy,
    ): Boolean = synchronized(runtime) {
        val relicId = relic.relicId ?: return false
        if (observedRelics.any { it.relicId == relicId }) return false
        if (isSpecialLabyrinthRelic(relic)) return ledger.prepareSpecial(relicId)
        val mark = LabyrinthRelicMark.fromLabel(relic.attribute) ?: return false
        val bonus = relic.attributeBonus?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: return false
        val before = if (openingRelicBaselineKnown) policy.markStacks(observedRelics).getValue(mark) else null
        ledger.prepare(relicId, mark, bonus, before)
    }

    internal fun selectLinkChoice(observation: LabyrinthLinkChoiceObservation?): LabyrinthLinkChoiceMatch? =
        observation?.let { it.preferredChoice ?: it.choices.firstOrNull() }

    internal fun reconcileFreeRoleSelection(
        rememberedIds: Collection<String>, visibleSelectedIds: List<String>, visibleIds: List<String>,
    ): List<String> = synchronized(runtime) {
        labyrinthEventFreeRoleReconcileSelection(rememberedIds, visibleSelectedIds, visibleIds)
    }

}

package com.landosol.toolbox.labyrinth

import kotlinx.serialization.Serializable

/** A temporary battle-only relaxation; it never changes acquisition or role ratings. */
@Serializable
enum class LabyrinthBattleFormationFallbackReason(val description: String) {
    INSUFFICIENT_NON_PROTECTORS("非掩护者不足五名，临时恢复稳定模式并使用完整可用候选池"),
    NO_UNFAILED_FORMATION("非常激进模式没有合法且未失败的阵容，临时恢复稳定模式并使用完整可用候选池"),
}

enum class LabyrinthBattleFormationFailure {
    OTHER,
    NO_LEGAL_FORMATION,
    EXHAUSTED_AFTER_STABLE,
}

data class LabyrinthBattleCandidateSelection(
    val characterIds: List<String>,
    val effectiveMode: LabyrinthFrontlineSurvivalMode,
    val fallbackReason: LabyrinthBattleFormationFallbackReason? = null,
    val blockedPolicyRevision: Long = 0L,
)

internal fun selectLabyrinthBattleFormationCandidates(
    acquiredCharacterIds: Collection<String>,
    profiles: Map<String, LabyrinthRoleProfile>,
    mode: LabyrinthFrontlineSurvivalMode,
    blockedCharacterIds: Set<String> = emptySet(),
    blockedPolicyRevision: Long = 0L,
): LabyrinthBattleCandidateSelection {
    val constraint = LabyrinthBattleBlockConstraint(acquiredCharacterIds, blockedCharacterIds)
    val completePool = constraint.eligibleIds.toList()
    if (mode != LabyrinthFrontlineSurvivalMode.VERY_AGGRESSIVE) {
        return LabyrinthBattleCandidateSelection(completePool, mode, blockedPolicyRevision = blockedPolicyRevision)
    }
    // Only a known job-class fact excludes a protector. Unknown jobs, sturdy attackers and
    // healers remain candidates; do not remove profiles or alter their survival contributions.
    val nonProtectorUnblocked = constraint.unblockedIds.filterNot { profiles[it]?.roleClass == "掩护者" }
    val nonProtectorBackfill = constraint.backfillPoolIds.filterNot { profiles[it]?.roleClass == "掩护者" }
    val aggressivePool = when {
        nonProtectorUnblocked.size >= LABYRINTH_BATTLE_TEAM_SIZE -> nonProtectorUnblocked
        constraint.targetTeamSize == LABYRINTH_BATTLE_TEAM_SIZE &&
            constraint.unblockedIds.size < LABYRINTH_BATTLE_TEAM_SIZE &&
            nonProtectorUnblocked.size == constraint.lockedCharacterIds.size &&
            nonProtectorBackfill.size >= constraint.requiredBackfillCount ->
            completePool.filter { it in constraint.lockedCharacterIds || it in nonProtectorBackfill }
        else -> null
    }
    return if (aggressivePool != null) {
        LabyrinthBattleCandidateSelection(aggressivePool, mode, blockedPolicyRevision = blockedPolicyRevision)
    } else {
        LabyrinthBattleCandidateSelection(
            completePool,
            LabyrinthFrontlineSurvivalMode.STABLE,
            LabyrinthBattleFormationFallbackReason.INSUFFICIENT_NON_PROTECTORS,
            blockedPolicyRevision,
        )
    }
}

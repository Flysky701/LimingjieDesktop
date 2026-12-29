package com.landosol.toolbox.labyrinth

/** Eligibility is supplied by the caller after removing committed and unclickable characters. */
internal class LabyrinthBattleBlockConstraint(
    eligibleCharacterIds: Collection<String>,
    blockedCharacterIds: Set<String> = emptySet(),
) {
    val eligibleIds: Set<String> = eligibleCharacterIds.mapTo(linkedSetOf(), ::canonicalLabyrinthRoleId)
    private val blockedIds = blockedCharacterIds.mapTo(hashSetOf(), ::canonicalLabyrinthRoleId)
    val unblockedIds = eligibleIds - blockedIds
    val blockedEligibleIds = eligibleIds.intersect(blockedIds)
    val targetTeamSize = minOf(LABYRINTH_BATTLE_TEAM_SIZE, eligibleIds.size)
    val lockedCharacterIds = if (unblockedIds.size < LABYRINTH_BATTLE_TEAM_SIZE) unblockedIds else emptySet()
    val backfillPoolIds = if (unblockedIds.size < LABYRINTH_BATTLE_TEAM_SIZE) blockedEligibleIds else emptySet()
    val requiredBackfillCount = if (unblockedIds.size < LABYRINTH_BATTLE_TEAM_SIZE) {
        targetTeamSize - lockedCharacterIds.size
    } else 0
    val selectableIds = if (unblockedIds.size >= LABYRINTH_BATTLE_TEAM_SIZE) unblockedIds else backfillPoolIds
    val candidatePoolIds = if (unblockedIds.size >= LABYRINTH_BATTLE_TEAM_SIZE) unblockedIds else eligibleIds

    fun isLegalTeam(candidateIds: Collection<String>): Boolean {
        if (targetTeamSize == 0 || candidateIds.size != targetTeamSize) return false
        val ids = candidateIds.mapTo(hashSetOf(), ::canonicalLabyrinthRoleId)
        return ids.size == targetTeamSize && ids.all(candidatePoolIds::contains) && ids.containsAll(lockedCharacterIds)
    }

    fun bossTeamCap(requestedTeams: Int, teamIndex: Int = 1): Int =
        labyrinthBossTeamCap(requestedTeams, eligibleIds.size, unblockedIds.size, teamIndex)
}

internal const val LABYRINTH_BATTLE_TEAM_SIZE = 5

internal fun labyrinthBossTeamCap(
    requestedTeams: Int,
    eligibleCount: Int,
    unblockedCount: Int,
    teamIndex: Int = 1,
): Int = when {
    eligibleCount == 0 || teamIndex !in 1..3 -> 0
    unblockedCount < LABYRINTH_BATTLE_TEAM_SIZE -> if (teamIndex == 1) minOf(1, requestedTeams) else 0
    else -> minOf(requestedTeams, 4 - teamIndex, unblockedCount / LABYRINTH_BATTLE_TEAM_SIZE)
}

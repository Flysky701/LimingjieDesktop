package com.landosol.toolbox.labyrinth

data class LabyrinthOpeningRosterCandidateConflict(
    val characterId: String,
    val displayName: String,
    val candidateIndex: Int,
) {
    val isPrimary: Boolean get() = candidateIndex == 0
}

data class LabyrinthOpeningRosterSlotConflict(
    val slotIndex: Int,
    val slotLabel: String,
    val blockedCandidates: List<LabyrinthOpeningRosterCandidateConflict>,
    val remainingCandidateCount: Int,
    val hasUnblockedFallback: Boolean,
) {
    val allCandidatesBlocked: Boolean get() = remainingCandidateCount == 0
}

data class LabyrinthOpeningRosterBlockConflicts(
    val slotConflicts: List<LabyrinthOpeningRosterSlotConflict> = emptyList(),
    val blockedGrantedCharacters: List<LabyrinthOpeningCharacter> = emptyList(),
)

fun evaluateOpeningRosterBlockConflicts(
    guildId: Int?,
    overrides: Map<Int, List<List<String>>>,
    blockedCharacterIds: Set<String>,
    roleNames: Map<String, String> = emptyMap(),
): LabyrinthOpeningRosterBlockConflicts {
    if (blockedCharacterIds.isEmpty()) return LabyrinthOpeningRosterBlockConflicts()
    val config = LabyrinthOpeningRosterCatalog.configFor(guildId, overrides)
        ?: return LabyrinthOpeningRosterBlockConflicts()
    val blockedIds = blockedCharacterIds.mapTo(hashSetOf(), ::openingConflictCharacterId)

    fun LabyrinthOpeningCharacter.resolvedName(id: String): String =
        roleNames[id] ?: roleNames[characterId] ?: displayName

    val slots = config.slots.mapIndexedNotNull { slotIndex, slot ->
        val candidateIds = slot.candidates.map { openingConflictCharacterId(it.characterId) }
        val hits = slot.candidates.mapIndexedNotNull { index, candidate ->
            val id = candidateIds[index]
            if (id in blockedIds) {
                LabyrinthOpeningRosterCandidateConflict(id, candidate.resolvedName(id), index)
            } else null
        }
        if (hits.isEmpty()) null else LabyrinthOpeningRosterSlotConflict(
            slotIndex = slotIndex,
            slotLabel = "第 ${slotIndex + 1} 槽位",
            blockedCandidates = hits,
            remainingCandidateCount = candidateIds.count { it !in blockedIds },
            hasUnblockedFallback = candidateIds.drop(1).any { it !in blockedIds },
        )
    }
    val granted = config.grantedCharacters.mapNotNull { character ->
        val id = openingConflictCharacterId(character.characterId)
        if (id in blockedIds) LabyrinthOpeningCharacter(id, character.resolvedName(id)) else null
    }
    return LabyrinthOpeningRosterBlockConflicts(slots, granted)
}

private fun openingConflictCharacterId(characterId: String): String {
    val id = characterId.trim()
    val fromUnitId = id.toLongOrNull()?.let(::rawLabyrinthCharacterId)
    return canonicalLabyrinthRoleId(fromUnitId ?: id)
}

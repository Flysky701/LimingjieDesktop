package com.landosol.toolbox.labyrinth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LabyrinthOpeningRosterBlockConflictTest {
    @Test
    fun `built in slot reports blocked primary and surviving backup`() {
        val conflicts = evaluateOpeningRosterBlockConflicts(2, emptyMap(), setOf("1088"))
        val slot = conflicts.slotConflicts.single()

        assertEquals(1, slot.slotIndex)
        assertEquals("第 2 槽位", slot.slotLabel)
        assertEquals(LabyrinthOpeningRosterCandidateConflict("1088", "优衣(新年)", 0), slot.blockedCandidates.single())
        assertTrue(slot.blockedCandidates.single().isPrimary)
        assertEquals(1, slot.remainingCandidateCount)
        assertTrue(slot.hasUnblockedFallback)
        assertFalse(slot.allCandidatesBlocked)
    }

    @Test
    fun `blocked backup leaves the primary available without a fallback`() {
        val slot = evaluateOpeningRosterBlockConflicts(2, emptyMap(), setOf("1002")).slotConflicts.single()

        assertFalse(slot.blockedCandidates.single().isPrimary)
        assertEquals(1, slot.remainingCandidateCount)
        assertFalse(slot.hasUnblockedFallback)
        assertFalse(slot.allCandidatesBlocked)
    }

    @Test
    fun `custom slot reports exhausted candidates with primary and fallback roles`() {
        val overrides = mapOf(2 to listOf(listOf("1025", "1103"), listOf("1308"), listOf("1145")))
        val conflicts = evaluateOpeningRosterBlockConflicts(
            2, overrides, setOf("1025", "1103", "1088"), mapOf("1103" to "自定义候选"),
        )
        val slot = conflicts.slotConflicts.single()

        assertEquals(0, slot.slotIndex)
        assertEquals(listOf("1025", "1103"), slot.blockedCandidates.map { it.characterId })
        assertEquals(listOf(true, false), slot.blockedCandidates.map { it.isPrimary })
        assertEquals("自定义候选", slot.blockedCandidates.last().displayName)
        assertEquals(0, slot.remainingCandidateCount)
        assertFalse(slot.hasUnblockedFallback)
        assertTrue(slot.allCandidatesBlocked)
    }

    @Test
    fun `guild grant is separate from blocked slots`() {
        val conflicts = evaluateOpeningRosterBlockConflicts(5, emptyMap(), setOf("106801"))

        assertTrue(conflicts.slotConflicts.isEmpty())
        assertEquals(listOf(LabyrinthOpeningCharacter("1068", "菈比莉斯塔")), conflicts.blockedGrantedCharacters)
    }

    @Test
    fun `unit IDs match character IDs in both directions`() {
        val overrides = mapOf(2 to listOf(listOf("102501", "1103"), listOf("1308"), listOf("1145")))
        val conflicts = evaluateOpeningRosterBlockConflicts(2, overrides, setOf("1025", "110301", "1103"))

        assertEquals(listOf("1025", "1103"), conflicts.slotConflicts.single().blockedCandidates.map { it.characterId })
    }

    @Test
    fun `empty or unrelated blocked IDs return no conflicts`() {
        val empty = LabyrinthOpeningRosterBlockConflicts()
        assertEquals(empty, evaluateOpeningRosterBlockConflicts(2, emptyMap(), emptySet()))
        assertEquals(empty, evaluateOpeningRosterBlockConflicts(2, emptyMap(), setOf("9999", "108802", "")))
        assertEquals(empty, evaluateOpeningRosterBlockConflicts(999, emptyMap(), setOf("1088")))
    }
}

package com.landosol.toolbox.desktop.app.strategy

import com.landosol.toolbox.labyrinth.LabyrinthRoleDecisionContext
import com.landosol.toolbox.labyrinth.LabyrinthRoleProfile
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleRosterUnit
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueContext
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BlockedBattleFeaturesTest {
    @get:Rule val temp = TemporaryFolder()

    private val roster = listOf(1001, 1807, 1003).mapIndexed { i, id ->
        BattleRosterUnit(id * 100 + 1, LabyrinthRoleProfile(id.toString(), "unit$id"), i + 1, i + 1)
    }
    private val context = BattleValueContext(1, 1, 1, roster, LabyrinthRoleDecisionContext(0), relicIds = listOf(50001, 50010))
    private val features = featurizer(roster, rosterLength = 3)
    private val backfillRoster = (6001..6006).mapIndexed { i, id ->
        BattleRosterUnit(id * 100 + 1, LabyrinthRoleProfile(id.toString(), "unit$id"), i + 1, i % 5 + 1)
    }
    private val backfillContext = context.copy(ownedUnits = backfillRoster,
        blockedCharacterIds = backfillRoster.drop(4).map { it.profile.characterId }.toSet())

    private fun featurizer(units: List<BattleRosterUnit>, rosterLength: Int) = BattleFeaturizer(BattleFeatureCatalog(
        units = units.mapIndexed { i, unit -> unit.unitId to CatalogUnit(100 * i, 1, unit.talentId, unit.roleId,
            150.0, 50.0, listOf(i + 1.0, 1.0, 0.0)) }.toMap(),
        enemies = emptyMap(), quests = mapOf(1 to emptyList()),
        relics = context.relicIds.associateWith { CatalogRelic(0.0, 0.0, false, true, 0.0, emptyList()) },
        maxArea = 5, maxDifficulty = 5, unitIndex = units.mapIndexed { i, u -> u.unitId to i + 1 }.toMap(),
        enemyIndex = emptyMap(), questIndex = mapOf(1 to 1), relicIndex = mapOf(50001 to 1, 50010 to 2),
        schemaVersion = 2, unitFeatureNames = listOf("id", "physical", "magic"),
        enemyFeatureNames = emptyList(), relicFeatureNames = emptyList(),
    ), rosterLength = rosterLength, relicLength = 2)

    private fun assertFeatures(expected: Map<String, BattleFeature>, actual: Map<String, BattleFeature>) {
        assertEquals(expected.keys, actual.keys)
        for ((key, feature) in expected) {
            val other = actual.getValue(key)
            assertEquals(key, feature.type, other.type)
            assertEquals(key, feature.shape, other.shape)
            assertArrayEquals(key, feature.values.map(Double::toRawBits).toLongArray(), other.values.map(Double::toRawBits).toLongArray())
        }
    }

    private fun assertFastRow(encoded: ContextFeatures, team: List<Int>, normal: Map<String, BattleFeature>) {
        val positions = LongArray(5)
        val mask = ByteArray(5)
        val matrix = FloatArray(75)
        val synergy = FloatArray(17)
        features.writeTeamRowInto(encoded, team, 0, positions, mask, matrix, synergy)
        assertArrayEquals(normal.getValue("team_roster_pos").values.map(Double::toLong).toLongArray(), positions)
        assertArrayEquals(normal.getValue("team_slot_mask").values.map { it.toInt().toByte() }.toByteArray(), mask)
        fun bits(name: String) = normal.getValue(name).values.map { it.toFloat().toRawBits() }.toIntArray()
        assertArrayEquals(bits("team_pos_matrix"), matrix.map(Float::toRawBits).toIntArray())
        assertArrayEquals(bits("team_synergy"), synergy.map(Float::toRawBits).toIntArray())
    }

    @Test fun emptyPolicyPreservesBothTensorLayoutsAndFastWriter() {
        val team = roster.take(2).reversed().map { it.unitId }
        val encoded = features.contextRow(context)
        val legacy = features.row(context, team)
        // The original unfiltered row for this three-unit fixture, before the policy fields existed.
        val expectedGlobal = DoubleArray(41).apply {
            this[20] = 3 / 25.0
            this[21] = 3 / 60.0
            for (index in listOf(22, 23, 24, 30, 31, 32)) this[index] = 1 / 20.0
            this[37] = .2
            this[38] = .2
        }
        assertArrayEquals(expectedGlobal, legacy.getValue("global_feats").values, 0.0)
        assertArrayEquals(doubleArrayOf(.4, .2, .2, 0.0, 0.0, 0.0, .2, 0.0, 0.0, 1.0, 0.0, .1,
            0.0, 0.0, 0.0, .24, 0.0), legacy.getValue("team_synergy").values, 0.0)
        assertArrayEquals(doubleArrayOf(1.0, 2.0, 3.0), legacy.getValue("roster_unit_ids").values, 0.0)
        val explicit = context.copy(blockedCharacterIds = emptySet())
        assertSame(explicit.ownedUnits, explicit.combatOwnedUnits)
        assertFeatures(legacy, features.row(explicit, team))
        assertFeatures(encoded.inputs, features.contextRow(explicit).inputs)
        val normal = requireNotNull(features.teamRow(encoded, team))
        assertFeatures(legacy, encoded.inputs + normal)
        assertFeatures(normal, requireNotNull(features.teamRow(features.contextRow(explicit), team)))
        assertFastRow(features.contextRow(explicit), team, normal)
    }

    @Test fun blockedAliasesLeaveOnlyHeadcountInBothSynergyWriters() {
        val full = context.copy(blockedCharacterIds = setOf("1183"))
        val combat = listOf(roster.first(), roster.last())
        val team = combat.map { it.unitId }
        val projected = context.copy(ownedUnits = combat)
        val projectedWithHeadcount = projected.copy(totalJoinedUnitCount = 3)
        assertEquals(combat, full.combatOwnedUnits)
        assertEquals(listOf(1, 0, 1, 0, 0, 0, 0, 0), full.roleCounts())
        assertEquals(listOf(1, 0, 1, 0, 0), full.talentCounts())
        for (input in listOf(full, projectedWithHeadcount)) {
            val encoded = features.contextRow(input)
            assertFeatures(features.contextRow(projected).inputs, encoded.inputs)
            assertEquals(setOf(100101, 100301), encoded.rosterPosByUnitId.keys)
            assertArrayEquals(doubleArrayOf(1.0, 3.0, 0.0), encoded.inputs.getValue("roster_unit_ids").values, 0.0)
            val global = encoded.inputs.getValue("global_feats").values
            assertEquals(2 / 25.0, global[20], 0.0)
            assertEquals(2 / 60.0, global[21], 0.0)
            assertEquals(3 / 25.0 * 2, encoded.relicOwnedTerm, 0.0)
            val normal = requireNotNull(features.teamRow(encoded, team))
            assertFeatures(encoded.inputs + normal, features.row(input, team))
            assertEquals(encoded.relicOwnedTerm, normal.getValue("team_synergy").values[15], 0.0)
            assertFastRow(encoded, team, normal)
            assertFalse(features.canScoreFast(encoded, listOf(roster[1].unitId)))
            assertNull(features.teamRow(encoded, listOf(roster[1].unitId)))
        }
        val fullTeam = roster.map { it.unitId }
        assertFeatures(features.row(projectedWithHeadcount, team), features.row(projectedWithHeadcount, fullTeam))
        val fullRow = features.row(full, fullTeam)
        assertArrayEquals(doubleArrayOf(1.0, 2.0, 3.0), fullRow.getValue("roster_unit_ids").values, 0.0)
        assertArrayEquals(doubleArrayOf(1.0, 1.0, 1.0, 0.0, 0.0), fullRow.getValue("team_slot_mask").values, 0.0)
        assertThrows(IllegalArgumentException::class.java) { full.copy(totalJoinedUnitCount = 1) }
    }

    @Test fun blockedBackfillKeepsFiveSlotsAndOnlyTheSelectedBlockedUnitInTheRoster() {
        val features = featurizer(backfillRoster, rosterLength = 6)
        val combat = backfillRoster.take(4)
        val unblockedTeam = combat.map { it.unitId }
        val encoded = features.contextRow(backfillContext)
        val projected = context.copy(ownedUnits = combat, totalJoinedUnitCount = 6)
        assertFeatures(features.contextRow(projected).inputs, encoded.inputs)
        assertEquals(unblockedTeam, encoded.rosterPosByUnitId.keys.toList())
        val global = encoded.inputs.getValue("global_feats").values
        assertEquals(4 / 25.0, global[20], 0.0)
        assertEquals(4 / 60.0, global[21], 0.0)
        assertArrayEquals(DoubleArray(8) { if (it < 4) 1 / 20.0 else 0.0 }, global.copyOfRange(22, 30), 0.0)
        assertArrayEquals(DoubleArray(5) { if (it < 4) 1 / 20.0 else 0.0 }, global.copyOfRange(30, 35), 0.0)
        assertEquals(6 / 25.0 * 2, encoded.relicOwnedTerm, 0.0)
        assertTrue(features.canScoreFast(encoded, unblockedTeam))

        val rows = backfillRoster.drop(4).map { blocked ->
            val team = unblockedTeam + blocked.unitId
            assertFalse(features.canScoreFast(encoded, team))
            val row = features.row(backfillContext, team)
            val expectedIndices = doubleArrayOf(1.0, 2.0, 3.0, 4.0, blocked.roleId.toDouble(), 0.0)
            val expectedUnitFeatures = team.flatMap { features.catalog.units.getValue(it).features } + List(3) { 0.0 }
            assertArrayEquals(expectedIndices, row.getValue("roster_unit_ids").values, 0.0)
            assertArrayEquals(expectedUnitFeatures.toDoubleArray(), row.getValue("roster_unit_feats").values, 0.0)
            assertArrayEquals(DoubleArray(5) { it.toDouble() }, row.getValue("team_roster_pos").values, 0.0)
            assertArrayEquals(DoubleArray(5) { 1.0 }, row.getValue("team_slot_mask").values, 0.0)
            val synergy = row.getValue("team_synergy").values
            assertEquals(1.0, synergy[0], 0.0)
            assertEquals(encoded.relicOwnedTerm, synergy[15], 0.0)
            assertArrayEquals(global, row.getValue("global_feats").values, 0.0)
            row
        }
        for (name in listOf("roster_unit_ids", "roster_unit_feats", "team_pos_matrix", "team_synergy")) {
            assertFalse(name, rows[0].getValue(name).values.contentEquals(rows[1].getValue(name).values))
        }
    }

    @Test fun nativeScoringBatchesBackfillsWithAndWithoutFastTeams() {
        val directory = temp.newFolder().toPath()
        for (name in listOf("manifest.json", "feature_pack.json", "tower_a.onnx", "tower_b.onnx")) {
            requireNotNull(javaClass.getResourceAsStream("/onnx-regression/v3/$name")).use {
                Files.copy(it, directory.resolve(name))
            }
        }
        Files.writeString(directory.resolve("golden_io.json"), "{}")
        BattleOnnxBundle.load(directory, directory.resolve("feature_pack.json")).use { bundle ->
            val context = backfillContext.copy(questId = 0, relicIds = emptyList())
            val unblocked = context.combatOwnedUnits.map { it.unitId }
            val firstBackfill = unblocked + backfillRoster[4].unitId
            val secondBackfill = unblocked + backfillRoster[5].unitId
            val candidates = listOf(firstBackfill, unblocked, secondBackfill, secondBackfill, firstBackfill)
            val encoded = bundle.encodeContext(context)
            val scores = bundle.scoreTeams(encoded, context, candidates, batchSize = 3)
            val expected = candidates.map {
                bundle.calibrate(bundle.predict(listOf(bundle.features.row(context, it))).single(), context.questId)
            }
            assertEquals(expected, scores)
            scores.forEach { assertEquals(0.75, it.pWin, 1e-12) }
        }
    }

    @Test fun towerAKeysTheEncodedRosterAndExactJoinedCount() {
        DesktopBattleModel({ Path.of(".") }, {}).use { model ->
            fun encode(input: BattleValueContext) = model.encode(input) {
                EncodedBattleContext(features.contextRow(it), floatArrayOf(), floatArrayOf(), emptyMap(), 1)
            }
            val a = context.copy(blockedCharacterIds = setOf("1184"))
            val first = encode(a)
            assertNotSame(first, encode(context.copy(blockedCharacterIds = setOf("1001"))))
            assertSame(first, encode(a.copy(ownedUnits = roster.reversed(), blockedCharacterIds = setOf("1807"))))
            assertSame(first, encode(context.copy(ownedUnits = a.combatOwnedUnits, totalJoinedUnitCount = 3)))
            assertNotSame(first, encode(a.copy(totalJoinedUnitCount = 4)))
            assertEquals(3, model.towerAInvocations)
        }
    }
}

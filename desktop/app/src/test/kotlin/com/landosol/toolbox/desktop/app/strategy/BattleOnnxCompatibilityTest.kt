package com.landosol.toolbox.desktop.app.strategy

import com.landosol.toolbox.labyrinth.LabyrinthRoleDecisionContext
import com.landosol.toolbox.labyrinth.LabyrinthRoleProfile
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleRosterUnit
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueContext
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.ln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BattleOnnxCompatibilityTest {
    @get:Rule val temp = TemporaryFolder()

    private val unitId = 600101
    private val context = BattleValueContext(11, 1, 1,
        listOf(BattleRosterUnit(unitId, LabyrinthRoleProfile("6001", "6001"))), LabyrinthRoleDecisionContext(0))

    @Test fun v1BundleWithOnlyRequiredInputsRecoversEmptyLegacyFeatures() {
        loadFixture("v1").use { bundle ->
            assertEquals(BATTLE_BUNDLE_FORMAT_V1, bundle.format)
            assertFalse(bundle.supportsUnknownNormal)
            val catalog = bundle.features.catalog
            val unit = catalog.units.getValue(unitId).features
            assertEquals(27, unit.size)
            assertEquals(listOf(0.5, 0.0, 1.0, 1.0), unit.take(4))
            assertEquals(ln(4.0), unit[7], 1e-12)
            assertEquals(1.0, unit.last(), 0.0)
            val enemy = catalog.enemies.getValue(42)
            assertEquals(11, enemy.size)
            assertEquals(0.5, enemy[0], 0.0)
            assertEquals(ln(9.0), enemy[1], 1e-12)
            assertEquals(1.0, enemy.last(), 0.0)

            val team = listOf(unitId)
            val row = bundle.features.row(context, team)
            val predictions = bundle.predict(listOf(row, row))
            assertEquals(listOf(0.5, 0.5), predictions.map { it.pWin })
            assertEquals(predictions.first(), bundle.scoreTeams(bundle.encodeContext(context), context, listOf(team)).single())
        }
    }

    @Test fun v3TowerAAcceptsBothStaticAndDynamicEnvironmentSlots() {
        for (suffix in listOf("", "_dynamic")) {
            loadFixture("v3", suffix).use { bundle ->
                val encoded = bundle.encodeContext(context)
                assertEquals(192, encoded.dTeam)
                assertEquals(37, encoded.envSlots)
                assertEquals(37 * 192, requireNotNull(encoded.envTokens).size)
                assertEquals(37, requireNotNull(encoded.envMask).size)
            }
        }
    }

    @Test fun unrecognizedQuestUsesTheUnknownNormalCalibrationBucket() {
        loadFixture("v3").use { bundle ->
            assertTrue(bundle.supportsUnknownNormal)
            val team = listOf(unitId)
            val unknown = context.copy(questId = 0)
            val encoded = bundle.encodeContext(unknown)
            val raw = bundle.predict(listOf(bundle.features.row(unknown, team))).single()
            val calibrated = bundle.scoreTeams(encoded, unknown, listOf(team)).single()
            assertEquals(0.5, raw.pWin, 0.0)
            assertEquals(0.75, calibrated.pWin, 1e-12)
            assertEquals(0.5, bundle.calibrate(raw, context.questId).pWin, 0.0)
        }
    }

    // The synthetic ONNX towers broadcast fixed rows to the requested batch size.
    private fun loadFixture(version: String, suffix: String = ""): BattleOnnxBundle {
        val directory = temp.newFolder().toPath()
        fun copy(name: String, target: String = name): Path {
            val resource = requireNotNull(javaClass.getResourceAsStream("/onnx-regression/$version/$name"))
            return directory.resolve(target).also { path -> resource.use { Files.copy(it, path) } }
        }
        val catalog = copy("feature_pack.json")
        copy("manifest$suffix.json", "manifest.json")
        copy("tower_a$suffix.onnx", "tower_a.onnx")
        copy("tower_b.onnx")
        Files.writeString(directory.resolve("golden_io.json"), "{}")
        return BattleOnnxBundle.load(directory, catalog)
    }
}

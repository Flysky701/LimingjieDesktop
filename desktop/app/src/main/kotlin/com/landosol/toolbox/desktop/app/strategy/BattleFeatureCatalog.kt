package com.landosol.toolbox.desktop.app.strategy

import com.landosol.toolbox.labyrinth.kernel.strategy.BattleQuestCatalogMeta
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Writer
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlinx.serialization.json.*
import kotlin.math.ln1p

internal fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun Path.readObject(): JsonObject = Json.parseToJsonElement(Files.readString(this)).jsonObject
internal fun JsonObject.int(key: String) = getValue(key).jsonPrimitive.int
internal fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
internal fun JsonObject.ints(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.int }
internal fun JsonObject.strings(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.content }
private fun JsonObject.number(key: String) = get(key)?.jsonPrimitive?.double ?: 0.0
private fun JsonObject.flag(key: String) = get(key)?.jsonPrimitive?.boolean ?: false
internal fun Boolean.numeric() = if (this) 1.0 else 0.0

// FeatureCatalog.save writes Python's numeric literals. Preserve them, including 1.0 and -0.0.
private fun Writer.appendCanonical(value: JsonElement) {
    when (value) {
        is JsonObject -> {
            write('{'.code)
            value.keys.sortedWith { a, b -> java.util.Arrays.compare(a.codePoints().toArray(), b.codePoints().toArray()) }
                .forEachIndexed { index, key ->
                    if (index > 0) write(','.code)
                    write(JsonPrimitive(key).toString())
                    write(':'.code)
                    appendCanonical(value.getValue(key))
                }
            write('}'.code)
        }
        is JsonArray -> {
            write('['.code)
            value.forEachIndexed { index, element ->
                if (index > 0) write(','.code)
                appendCanonical(element)
            }
            write(']'.code)
        }
        is JsonPrimitive -> write(value.toString())
    }
}

private fun sha256Canonical(value: JsonElement): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val sink = object : OutputStream() {
        override fun write(b: Int) {}
        override fun write(b: ByteArray, off: Int, len: Int) {}
    }
    OutputStreamWriter(BufferedOutputStream(DigestOutputStream(sink, digest), 8192), Charsets.UTF_8).use { writer ->
        writer.appendCanonical(value)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal data class CatalogUnit(val width: Int, val attackType: Int, val talent: Int, val role: Int,
    val defense: Double, val magicDefense: Double, val features: List<Double>)
internal data class CatalogRelic(
    val pdef: Double, val mdef: Double, val gold: Boolean, val owned: Boolean, val amp: Double,
    val features: List<Double>,
)

internal data class BattleFeatureCatalog(
    val units: Map<Int, CatalogUnit>, val enemies: Map<Int, List<Double>>, val quests: Map<Int, List<Int>>,
    val relics: Map<Int, CatalogRelic>, val maxArea: Int, val maxDifficulty: Int,
    val unitIndex: Map<Int, Int>, val enemyIndex: Map<Int, Int>, val questIndex: Map<Int, Int>, val relicIndex: Map<Int, Int>,
    val dbVersion: String = "",
    val questMeta: Map<Int, BattleQuestCatalogMeta> = emptyMap(),
    val schemaVersion: Int,
    val unitFeatureNames: List<String>,
    val enemyFeatureNames: List<String>,
    val relicFeatureNames: List<String>,
) {
    companion object {
        const val GLOBAL_FEATURES = 41
        const val SYNERGY_FEATURES = 17
        private val panels = listOf("hp", "atk", "magic_str", "def", "magic_def", "dodge", "life_steal",
            "hp_recovery_rate", "energy_recovery_rate", "energy_reduce_rate")
        private val mechanics = listOf("dot_slip", "cc_abnormal", "barrier_shield", "taunt_decoy", "move_or_knock",
            "tp_charge", "tp_drain", "heal_or_regen", "dispel", "aoe_dmg")

        fun load(path: Path, expectedHash: String): BattleFeatureCatalog {
            val root = path.readObject()
            require(sha256Canonical(JsonObject(root + ("catalog_sha256" to JsonPrimitive("")))) == expectedHash &&
                root.string("catalog_sha256") == expectedHash) { "catalog SHA-256 mismatch" }
            val schemaVersion = root.int("schema_version")
            require(schemaVersion in 1..2) { "Unsupported catalog schema_version $schemaVersion" }
            val legacy = schemaVersion == 1
            fun featureNames(key: String, size: Int): List<String> {
                val names = if (size == 0 && key !in root) emptyList() else root.getValue(key).jsonArray.map {
                    require(it.jsonPrimitive.isString) { "Invalid $key" }
                    it.jsonPrimitive.content
                }
                require(names.size == size && names.distinct().size == size && names.none(String::isBlank)) { "Invalid $key" }
                return names
            }
            val unitNames = featureNames("unit_feat_names", if (legacy) 27 else 49)
            val enemyNames = featureNames("enemy_feat_names", if (legacy) 11 else 14)
            val relicNames = featureNames("relic_feat_names", if (legacy) 0 else 24)
            fun entries(key: String) = root.getValue(key).jsonObject.entries.associate { (id, v) -> id.toInt() to v.jsonObject }
            fun indices(ids: Set<Int>) = ids.sorted().mapIndexed { i, id -> id to i + 1 }.toMap()
            val units = entries("units").mapValues { (_, u) ->
                val width = u.int("search_area_width")
                val attack = u.int("atk_type")
                val feats = u.staticFeatures(unitNames.size, allowEmpty = legacy) ?: recoveredLegacyFeatures(legacy) {
                    listOf(width / 1000.0, (attack == 1).numeric(), (attack == 2).numeric()) +
                        listOf("has_6star", "has_ue1", "has_ue2", "has_labyrinth_replace").map { u.flag(it).numeric() } +
                        panels.map { ln1p(u.number("panel_$it").coerceAtLeast(0.0)) } +
                        mechanics.map { u["mech_flags"]?.jsonObject?.flag(it) == true }.map { it.numeric() }
                }
                CatalogUnit(width, attack, u.int("talent_id"), u.int("role_id"), u.number("panel_def"),
                    u.number("panel_magic_def"), feats)
            }
            val enemies = entries("enemies").mapValues { (_, e) ->
                e.staticFeatures(enemyNames.size, allowEmpty = legacy) ?: recoveredLegacyFeatures(legacy) {
                    listOf(e.int("level") / 100.0) +
                        listOf("hp", "atk", "magic_str", "physical_def", "magic_def", "dodge", "accuracy")
                            .map { ln1p(e.number(it).coerceAtLeast(0.0)) } +
                        listOf("is_boss_unit", "has_dot_resist", "has_cc_resist").map { e.flag(it).numeric() }
                }
            }
            val dbVersion = root["db_version"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val questEntries = entries("quests")
            val quests = questEntries.mapValues { it.value.ints("enemy_ids") }
            val questMeta = questEntries.mapNotNull { (questId, q) ->
                val bucket = q["bucket"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
                val sig = q["canonical_wave_sig"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
                if (bucket != null && sig != null) {
                    questId to BattleQuestCatalogMeta(bucket = bucket, canonicalWaveSig = sig, dbVersion = dbVersion)
                } else null
            }.toMap()
            val relics = entries("relics").mapValues { (_, r) ->
                CatalogRelic(r.number("front_pdef_to_atk_mult"), r.number("front_mdef_to_atk_mult"),
                    r.flag("gold_scaling"), r.flag("owned_unit_scaling"), r.number("element_bonus_amp"),
                    if (legacy) emptyList() else requireNotNull(r.staticFeatures(relicNames.size)) { "Missing relic static_feats" })
            }
            return BattleFeatureCatalog(units, enemies, quests, relics, root.int("max_area"), root.int("max_difficulty"),
                indices(units.keys), indices(enemies.keys), indices(quests.keys), indices(relics.keys), dbVersion, questMeta,
                schemaVersion, unitNames, enemyNames, relicNames)
        }

        private fun JsonObject.staticFeatures(size: Int, allowEmpty: Boolean = false): List<Double>? =
            get("static_feats")?.jsonArray?.takeUnless { allowEmpty && it.isEmpty() }
                ?.map { it.jsonPrimitive.double }?.also {
                    require(it.size == size && it.all(Double::isFinite)) { "Invalid static_feats of width $size" }
                }

        private inline fun recoveredLegacyFeatures(legacy: Boolean, compute: () -> List<Double>): List<Double> {
            require(legacy) { "Missing catalog static_feats" }
            return compute()
        }
    }
}

package com.landosol.toolbox.labyrinth

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import com.landosol.toolbox.core.AppContext
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json

@Serializable
data class LabyrinthNpcEnhanceTemplate(
    val enhanceId: Int,
    val unitLevel: Int,
    val promotionLevel: Int,
    val rarity: Int,
    val uniqueEquipmentLevel1: Int,
    val uniqueEquipmentLevel2: Int,
)

@Serializable
data class LabyrinthNpcCatalogUnit(
    val characterId: String,
    val unitId: Int,
    val enhanceId: Int,
    val startTime: String,
    val hasUniqueEquip1: Boolean,
    val hasUniqueEquip2: Boolean,
)

@Serializable
data class LabyrinthNpcCatalog(
    val schemaVersion: Int = 1,
    val sourceDbVersion: String,
    val enhanceTemplates: List<LabyrinthNpcEnhanceTemplate>,
    val units: List<LabyrinthNpcCatalogUnit>,
) {
    @Transient
    val enhanceTemplatesById: Map<Int, LabyrinthNpcEnhanceTemplate> = enhanceTemplates.associateBy { it.enhanceId }

    @Transient
    val unitsByCharacterId: Map<String, LabyrinthNpcCatalogUnit> = units.associateBy { it.characterId }

    @Transient
    val canonicalCharacterIds: Set<String> = unitsByCharacterId.keys

    fun enhanceTemplateFor(unit: LabyrinthNpcCatalogUnit): LabyrinthNpcEnhanceTemplate? =
        enhanceTemplatesById[unit.enhanceId]

    fun enhanceTemplateFor(characterId: String): LabyrinthNpcEnhanceTemplate? =
        unitsByCharacterId[canonicalLabyrinthRoleId(characterId)]?.let(::enhanceTemplateFor)
}

object LabyrinthNpcCatalogLoader {
    const val ASSET_PATH = "resource-packs/cn-bilibili/labyrinth-npc-catalog.json"
    const val CLASSPATH_RESOURCE_PATH = "assets/$ASSET_PATH"

    private val bundled by lazy {
        val stream = checkNotNull(javaClass.getResourceAsStream("/$CLASSPATH_RESOURCE_PATH")) {
            "Bundled labyrinth NPC catalog is missing"
        }
        stream.bufferedReader().use { parseJson(it.readText()) }
    }

    fun parseJson(raw: String): LabyrinthNpcCatalog = Json.decodeFromString(raw)

    fun loadBundled(): LabyrinthNpcCatalog = bundled

    fun loadBundled(context: AppContext): LabyrinthNpcCatalog = try {
        context.assets.open(ASSET_PATH).bufferedReader().use { parseJson(it.readText()) }
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        loadBundled()
    }

    fun loadWithOptionalSqliteOverlay(
        sqliteFile: File?,
        sqliteDbVersion: String? = null,
        baseline: LabyrinthNpcCatalog = loadBundled(),
        onlyIfNewer: Boolean = false,
    ): LabyrinthNpcCatalog {
        if (sqliteFile == null || (onlyIfNewer && sqliteDbVersion != null &&
                sqliteDbVersion <= baseline.sourceDbVersion)
        ) return baseline

        return try {
            if (!sqliteFile.isFile) return baseline
            BundledSQLiteDriver().open(sqliteFile.absolutePath, SQLITE_OPEN_READONLY).use { connection ->
                readCatalog(connection, sqliteDbVersion ?: baseline.sourceDbVersion) ?: baseline
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            baseline
        }
    }

    private fun readCatalog(connection: SQLiteConnection, dbVersion: String): LabyrinthNpcCatalog? {
        val templates = connection.prepare(
            """
            SELECT enhance_id, unit_level, promotion_level, rarity, unique_equipment_level_1, unique_equipment_level_2
            FROM labyrinth_npc_unit_enhance_data ORDER BY enhance_id
            """.trimIndent(),
        ).use { rows ->
            buildList {
                while (rows.step()) {
                    add(LabyrinthNpcEnhanceTemplate(
                        enhanceId = rows.getInt(0),
                        unitLevel = rows.getInt(1),
                        promotionLevel = rows.getInt(2),
                        rarity = rows.getInt(3),
                        uniqueEquipmentLevel1 = rows.getInt(4),
                        uniqueEquipmentLevel2 = rows.getInt(5),
                    ))
                }
            }
        }
        val uniqueEquipSlots = connection.prepare("SELECT unit_id, equip_slot FROM unit_unique_equipment").use { rows ->
            buildSet {
                while (rows.step()) add(rows.getLong(0) to rows.getInt(1))
            }
        }
        if (templates.isEmpty() || uniqueEquipSlots.isEmpty()) return null

        val units = connection.prepare(
            "SELECT unit_id, enhance_id, start_time FROM labyrinth_npc_unit_data ORDER BY unit_id",
        ).use { rows ->
            buildMap {
                while (rows.step()) {
                    val unitId = rows.getLong(0)
                    val rawCharacterId = rawLabyrinthCharacterId(unitId) ?: continue
                    val characterId = canonicalLabyrinthRoleId(rawCharacterId)
                    if (rawCharacterId == characterId || characterId !in this) {
                        put(characterId, LabyrinthNpcCatalogUnit(
                            characterId = characterId,
                            unitId = unitId.toInt(),
                            enhanceId = rows.getInt(1),
                            startTime = rows.getText(2),
                            hasUniqueEquip1 = (unitId to 1) in uniqueEquipSlots,
                            hasUniqueEquip2 = (unitId to 2) in uniqueEquipSlots,
                        ))
                    }
                }
            }
        }
        if (units.isEmpty()) return null
        return LabyrinthNpcCatalog(sourceDbVersion = dbVersion, enhanceTemplates = templates, units = units.values.toList())
    }
}

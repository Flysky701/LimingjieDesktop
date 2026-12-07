package com.landosol.toolbox.labyrinth.vision

import com.landosol.toolbox.core.AppAssets
import com.landosol.toolbox.core.AppContext
import com.landosol.toolbox.gamedata.GameIconPackDocument
import com.landosol.toolbox.gamedata.RelicResource
import com.landosol.toolbox.vision.NativeBitmapCodec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** Loads the catalog relic icons and their attribute metadata from the active bundled pack. */
class LabyrinthRelicTemplateLoader internal constructor(
    private val assets: AppAssets,
    private val json: Json = DEFAULT_JSON,
) {
    constructor(context: AppContext, json: Json = DEFAULT_JSON) : this(context.assets, json)

    fun load(): List<LabyrinthRelicTemplate> {
        val relics = loadRelics().associateBy(RelicResource::id)
        val icons = load<GameIconPackDocument>(ICONS_FILE)
        return icons.relicIcons.mapNotNull { icon ->
            val relic = relics[icon.ownerId] ?: return@mapNotNull null
            LabyrinthRelicTemplate(
                relicId = relic.id,
                displayName = relic.name.ifBlank { relic.id },
                attribute = relic.templateAttribute(),
                attributeBonus = relic.markBonus,
                effect = relic.effect,
                rarity = relic.rarity.toIntOrNull() ?: 0,
                image = loadImage("$PACK_ROOT/${icon.file}"),
            )
        }
    }

    /** Metadata can be used for fixed grants without decoding any icon bitmaps. */
    fun loadRelics(): List<RelicResource> {
        val root = json.parseToJsonElement(readAsset(RELICS_FILE)).jsonObject
        return root["relics"]?.jsonArray.orEmpty().map { json.decodeFromJsonElement<RelicResource>(it) }
    }

    private inline fun <reified T> load(file: String): T = json.decodeFromString(readAsset(file))

    private fun readAsset(path: String): String = assets.open("$PACK_ROOT/$path").use { input ->
        input.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun loadImage(path: String) = assets.open(path).use { input ->
        val bitmap = requireNotNull(NativeBitmapCodec.decodeStream(input)) { "Cannot decode relic icon: $path" }
        bitmap.copyToPixelImage().also { bitmap.recycle() }
    }

    private companion object {
        val DEFAULT_JSON = Json { ignoreUnknownKeys = true }
        const val PACK_ROOT = "resource-packs/cn-bilibili"
        const val RELICS_FILE = "relics.laby-workbook.json"
        const val ICONS_FILE = "icons.json"
    }
}

internal fun RelicResource.templateAttribute(): String = mark
    .ifBlank { tags.firstOrNull().orEmpty() }
    .ifBlank { "特殊" }

package com.landosol.toolbox.desktop.app.control

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.*
import kotlinx.serialization.serializer

/**
 * Wire schema v1: a full JSON snapshot, not JVM object serialization.
 *
 * Model sections use existing Kotlin data-class constructor field names, enums as names,
 * and model objects as {_type: simpleName, ...constructor fields}.
 *
 * console:RunConsoleState (including task, entry, batch, halt, overlay, device, busy,starting,stopping)
 * settings:DesktopSettings; preferences:DesktopPreferences; accounts:AccountUiState (no passwords)
 * strategy:LabyrinthStrategySettings; catalog:[LabyrinthRoleRatingItem]
 * resolution:VisualResolutionStatus; ocr:OcrEngineStatus
 * credentials:{accountIdString:Boolean}; identity:DeviceIdentitySnapshot?; gameClient:GameClientResolution
 * database:String; foreground:String?; connectionActivity:String?; connectionMessage:String?
 * devices:[DeviceDescriptor]; history:[DesktopRunRecord]; logs:[UserLogLine] (compact tail, last 50)
 * keyLogs:[UserLogLine] (all retained KEY, WARNING and ERROR entries in chronological order)
 * historyTotal:Int; historyRevision:Long; logTotal:Int; logRevision:Long
 * dataDirectory:String; complete lists and crash names are requested on demand
 * preview:{jpeg:String(base64),timestampMillis:Long}?; only for a selected worker with an expanded, visible preview
 * captcha:{ticketId:String,url:String,accountAlias:String,error:String?}?
 * notices:[String]; title:String optional binding display. Shell adds instance identity/connection status.
 *
 * Important: worker owns captchaHost.open/close and callback; UI does not install DesktopBindings.
 * worker excludes account editor passwords from periodic snapshots; account.save carries a transient
 * password only on its originating worker's authenticated control channel.
 */
data class ControlSnapshot(val document:JsonObject) {
    fun section(name:String):JsonObject = document[name] as? JsonObject ?: JsonObject(emptyMap())
    fun string(name:String):String? = (document[name] as? JsonPrimitive)?.contentOrNull
    val busy get() = (section("console")["busy"] as? JsonPrimitive)?.booleanOrNull ?: false
    val captcha get() = document["captcha"] as? JsonObject
    val title get() = string("title")
    companion object { const val VERSION=1 }
}

fun controlArgs(vararg values:Pair<String,JsonElement>):JsonObject=JsonObject(mapOf(*values))

/** V1 uses simple model tags, including concrete objects nested in collections. */
@OptIn(ExperimentalSerializationApi::class)
object ControlModelCodec {
    private const val TYPE = "_type"

    private val json = Json {
        classDiscriminator = TYPE
        encodeDefaults = true
        ignoreUnknownKeys = true
        allowStructuredMapKeys = true
        allowSpecialFloatingPointValues = true
    }
    // The old decoder treated an absent nullable constructor argument as null.
    private val inputJson = Json(json) { explicitNulls = false }

    inline fun <reified T> encode(value: T): JsonElement = encode(serializer<T>(), value)
    inline fun <reified T> decode(value: JsonElement): T = decode(serializer<T>(), value)

    @PublishedApi
    internal fun <T> encode(serializer: KSerializer<T>, value: T): JsonElement =
        serializer.descriptor.convert(json.encodeToJsonElement(serializer, value), toWire = true)

    @PublishedApi
    internal fun <T> decode(serializer: KSerializer<T>, value: JsonElement): T =
        inputJson.decodeFromJsonElement(serializer, serializer.descriptor.convert(value, toWire = false))

    // Use generated descriptors to distinguish model fields from user data such as a map key named "_type".
    private fun SerialDescriptor.convert(value: JsonElement, toWire: Boolean): JsonElement {
        if (value == JsonNull || serialName.startsWith("kotlinx.serialization.json.Json")) return value
        return when {
            isInline -> {
                val field = getElementName(0)
                val underlying = getElementDescriptor(0)
                if (toWire) buildJsonObject {
                    put(TYPE, simpleName())
                    put(field, underlying.convert(value, toWire))
                } else underlying.convert((value as? JsonObject)?.getValue(field) ?: value, toWire)
            }
            kind == PolymorphicKind.SEALED -> {
                val tag = ((value as? JsonObject)?.get(TYPE) as? JsonPrimitive)?.content ?: return value
                val variants = getElementDescriptor(1)
                val index = variants.getElementIndex(tag)
                if (index >= 0) variants.getElementDescriptor(index).convert(value, toWire) else value
            }
            kind == StructureKind.CLASS || kind == StructureKind.OBJECT -> {
                if (value !is JsonObject) return value
                buildJsonObject {
                    if (toWire) put(TYPE, simpleName())
                    for ((name, field) in value) {
                        val index = getElementIndex(name)
                        if (index >= 0) put(name, getElementDescriptor(index).convert(field, toWire))
                        else if (!toWire) put(name, field)
                    }
                }
            }
            kind == StructureKind.LIST -> {
                if (value !is JsonArray) return value
                val element = getElementDescriptor(0)
                JsonArray(value.map { element.convert(it, toWire) })
            }
            kind == StructureKind.MAP -> convertMap(value, toWire)
            toWire && (kind == PrimitiveKind.FLOAT || kind == PrimitiveKind.DOUBLE) &&
                value is JsonPrimitive && value.doubleOrNull?.isFinite() == false -> JsonPrimitive(value.content)
            else -> value
        }
    }

    private fun SerialDescriptor.simpleName(): String = serialName.removeSuffix("?").substringAfterLast('.')

    private fun SerialDescriptor.convertMap(value: JsonElement, toWire: Boolean): JsonElement {
        val key = getElementDescriptor(0)
        val item = getElementDescriptor(1)
        val scalarKey = key.kind is PrimitiveKind || key.kind == SerialKind.ENUM
        if (value is JsonObject) {
            if (!toWire && !scalarKey && value.isEmpty()) return JsonArray(emptyList())
            return JsonObject(value.mapValues { item.convert(it.value, toWire) })
        }
        if (value !is JsonArray) return value
        if (toWire) {
            if (value.isEmpty()) return buildJsonObject {}
            return JsonArray(value.chunked(2).map { (k, v) ->
                buildJsonObject {
                    put("_k", key.convert(k, toWire))
                    put("_v", item.convert(v, toWire))
                }
            })
        }

        // Old strategy files used entry objects even for scalar-keyed maps.
        val entries = value.map { it.jsonObject }
        return if (scalarKey) {
            JsonObject(entries.associate { entry ->
                entry.getValue("_k").jsonPrimitive.content to item.convert(entry.getValue("_v"), toWire)
            })
        } else {
            JsonArray(entries.flatMap { entry ->
                listOf(key.convert(entry.getValue("_k"), toWire), item.convert(entry.getValue("_v"), toWire))
            })
        }
    }
}

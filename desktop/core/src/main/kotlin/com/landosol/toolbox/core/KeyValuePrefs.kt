package com.landosol.toolbox.core

import com.landosol.toolbox.desktop.shared.AtomicFiles
import com.landosol.toolbox.core.config.checkJsonStructure
import com.landosol.toolbox.core.logging.AppLogger
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files

interface KeyValuePrefs {
    val all: Map<String, *>
    /** Snapshot of preference names, independent of value decoding. */
    val keys: Set<String>
    fun getString(key: String, defValue: String?): String?
    fun getInt(key: String, defValue: Int): Int
    fun getLong(key: String, defValue: Long): Long
    fun getFloat(key: String, defValue: Float): Float
    fun getBoolean(key: String, defValue: Boolean): Boolean
    fun contains(key: String): Boolean
    fun edit(): Editor
    interface Editor {
        fun putString(key: String, value: String?): Editor
        fun putInt(key: String, value: Int): Editor
        fun putLong(key: String, value: Long): Editor
        fun putFloat(key: String, value: Float): Editor
        fun putBoolean(key: String, value: Boolean): Editor
        fun remove(key: String): Editor
        fun clear(): Editor
        fun commit(): Boolean
        fun apply()
    }
}

internal class JsonPreferences(private val file: File, onRecovered: (File) -> Unit) : KeyValuePrefs {
    private var values = if (!file.exists()) JsonObject(emptyMap()) else try {
        val text = file.readText(Charsets.UTF_8)
        checkJsonStructure(text)
        Json.parseToJsonElement(text) as? JsonObject
            ?: throw SerializationException("Expected a preferences object")
    } catch (_: SerializationException) {
        val backup = File(file.parentFile, "${file.nameWithoutExtension}.corrupt-${System.currentTimeMillis()}.json")
        Files.move(file.toPath(), backup.toPath())
        onRecovered(backup)
        JsonObject(emptyMap())
    }
    @Synchronized private fun value(key: String, type: String): Any? {
        val entry = values[key] as? JsonObject ?: return null
        if (entry.getValue("type").jsonPrimitive.content != type) throw ClassCastException("Preference type mismatch: $key")
        return entry.decodedValue()
    }
    override val all: Map<String, *>
        get() = synchronized(this) { values.mapValues { (_, entry) -> entry.jsonObject.decodedValue() } }
    override val keys: Set<String>
        get() = synchronized(this) { values.keys.toSet() }
    private fun JsonObject.decodedValue(): Any {
        val value = getValue("value")
        return when (getValue("type").jsonPrimitive.content) {
            "string" -> value.jsonPrimitive.let {
                if (!it.isString) throw ClassCastException("Expected a string preference")
                it.content
            }
            "int" -> value.jsonPrimitive.int
            "long" -> value.jsonPrimitive.long
            "float" -> value.jsonPrimitive.float
            "boolean" -> value.jsonPrimitive.boolean
            else -> value
        }
    }
    override fun getString(key: String, defValue: String?): String? = value(key, "string") as String? ?: defValue
    override fun getInt(key: String, defValue: Int): Int = (value(key, "int") as Number?)?.toInt() ?: defValue
    override fun getLong(key: String, defValue: Long): Long = (value(key, "long") as Number?)?.toLong() ?: defValue
    override fun getFloat(key: String, defValue: Float): Float = (value(key, "float") as Number?)?.toFloat() ?: defValue
    override fun getBoolean(key: String, defValue: Boolean): Boolean = value(key, "boolean") as Boolean? ?: defValue
    @Synchronized override fun contains(key: String): Boolean = key in values
    override fun edit(): KeyValuePrefs.Editor = Editor()
    private inner class Editor : KeyValuePrefs.Editor {
        private val changes = LinkedHashMap<String, JsonObject?>()
        private var clear = false
        private fun put(key: String, type: String, value: JsonPrimitive?): KeyValuePrefs.Editor = apply {
            changes[key] = value?.let {
                buildJsonObject {
                    put("type", type)
                    put("value", it)
                }
            }
        }
        override fun putString(key: String, value: String?) = put(key, "string", value?.let(::JsonPrimitive))
        override fun putInt(key: String, value: Int) = put(key, "int", JsonPrimitive(value))
        override fun putLong(key: String, value: Long) = put(key, "long", JsonPrimitive(value))
        override fun putFloat(key: String, value: Float): KeyValuePrefs.Editor {
            require(value.isFinite()) { "Non-finite preference: $key" }
            return put(key, "float", JsonPrimitive(value))
        }
        override fun putBoolean(key: String, value: Boolean) = put(key, "boolean", JsonPrimitive(value))
        override fun remove(key: String): KeyValuePrefs.Editor = apply { changes[key] = null }
        override fun clear(): KeyValuePrefs.Editor = apply { clear = true }
        override fun commit(): Boolean = synchronized(this@JsonPreferences) {
            val next = buildJsonObject {
                if (!clear) values.forEach { (key, entry) -> if (key !in changes) put(key, entry) }
                changes.forEach { (key, entry) -> if (entry != null) put(key, entry) }
            }
            // Legacy callers see the edited values even when persistence fails.
            values = next
            try { AtomicFiles.write(file.toPath(), next.toString().toByteArray(Charsets.UTF_8)); true }
            catch (failure: java.io.IOException) { AppLogger.w("Preferences", "设置写入失败：${file.name}", failure); false }
        }
        override fun apply() { commit() }
    }
}

package com.landosol.toolbox.labyrinth.debug
import com.landosol.toolbox.core.AppContext
import com.landosol.toolbox.AppVersion
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class LabyrinthRuntimeDiagnostics(context: AppContext) : AutoCloseable {
    @Volatile var environmentDetails: () -> JsonObject = { JsonObject(emptyMap()) }
    private val samples = ArrayDeque<String>()
    private var executor: java.util.concurrent.ScheduledExecutorService? = null
    @Synchronized fun start() {
        if (executor != null) return
        executor = Executors.newSingleThreadScheduledExecutor { Thread(it, "desktop-runtime-diagnostics").apply { isDaemon = true } }.also {
            it.scheduleWithFixedDelay({ sample() }, 0, 5, TimeUnit.SECONDS)
        }
    }
    @Synchronized private fun sample() {
        val runtime = Runtime.getRuntime()
        samples.addLast(buildJsonObject {
            put("timestamp", System.currentTimeMillis())
            put("pid", ProcessHandle.current().pid())
            put("javaHeapUsedBytes", runtime.totalMemory() - runtime.freeMemory())
            put("javaHeapMaxBytes", runtime.maxMemory())
            put("threadCount", activeThreadCount())
            put("threadBudgetSelection", labyrinthThreadBudgetSelectionPayload().toDiagnosticJson())
            put("processCpuNanos", ProcessHandle.current().info().totalCpuDuration().map { it.toNanos() }.orElse(0L))
            put("desktop", desktopDetails())
        }.toString())
        while (samples.size > 720) samples.removeFirst()
    }
    fun environmentJson(): ByteArray = buildJsonObject {
        put("appVersion", AppVersion.label)
        put("platform", "desktop")
        System.getProperty("os.name")?.let { put("os", it) }
        System.getProperty("os.arch")?.let { put("arch", it) }
        System.getProperty("java.version")?.let { put("javaVersion", it) }
        put("availableProcessors", Runtime.getRuntime().availableProcessors())
        put("threadBudgetSelection", labyrinthThreadBudgetSelectionPayload().toDiagnosticJson())
        put("desktop", desktopDetails())
    }.toString().encodeToByteArray()

    private fun desktopDetails(): JsonObject = runCatching { environmentDetails() }.getOrElse { JsonObject(emptyMap()) }
    private fun activeThreadCount(): Int {
        var group = Thread.currentThread().threadGroup
        while (group?.parent != null) group = group.parent
        return group?.activeCount() ?: Thread.activeCount()
    }
    @Synchronized fun historyNdjson(): ByteArray = samples.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8)
    @Synchronized override fun close() { executor?.shutdownNow(); executor = null }
}

/** Diagnostic payload maps omit absent fields. Lists retain null positions. */
internal fun Map<*, *>.toDiagnosticJson(): JsonObject = buildJsonObject {
    for ((key, value) in this@toDiagnosticJson) {
        if (value != null) put(key.toString(), value.toDiagnosticJsonElement())
    }
}

private fun Any?.toDiagnosticJsonElement(): JsonElement = when (this) {
    null -> JsonNull
    is JsonElement -> this
    is Boolean -> JsonPrimitive(this)
    is Number -> JsonPrimitive(this)
    is Map<*, *> -> toDiagnosticJson()
    is Iterable<*> -> JsonArray(map { it.toDiagnosticJsonElement() })
    else -> JsonPrimitive(toString())
}

package com.landosol.toolbox.desktop.app

import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.core.logging.LogRedactor
import com.landosol.toolbox.core.logging.RunTelemetryBus
import com.landosol.toolbox.core.logging.TelemetryLevel
import kotlinx.serialization.Serializable
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val MAX_NORMAL_ENTRIES = 2000
private const val MAX_ENTRIES = 2500
private const val MAX_LOG_CHARS = 512 * 1024
private const val MAX_LINE_CHARS = 4096
private val logTime = DateTimeFormatter.ofPattern("HH:mm:ss")

@Serializable
enum class UserLogKind(val label: String) { KEY("关键"), NORMAL("普通"), WARNING("警告"), ERROR("错误") }
@Serializable
data class UserLogLine(val time: String, val text: String, val error: Boolean, val kind: UserLogKind = if(error) UserLogKind.ERROR else UserLogKind.NORMAL, val repeats: Int = 1)
class UserLog(private val traceId: () -> String? = AppLogger::currentTraceId) {
    private val entries = MutableStateFlow<List<UserLogLine>>(emptyList())
    private val buffer = ArrayDeque<UserLogLine>()
    private var retainedChars = 0
    private var normalEntries = 0
    val lines = entries.asStateFlow()
    fun add(
        text: String,
        error: Boolean = false,
        kind: UserLogKind = if (error) UserLogKind.ERROR else UserLogKind.NORMAL,
        domain: String = "UserLog",
    ) {
        if (text.isBlank()) return
        val safe = LogRedactor.redact(text)
        val activeTrace = traceId()
        val level = when {
            error || kind == UserLogKind.ERROR -> TelemetryLevel.ERROR
            kind == UserLogKind.WARNING -> TelemetryLevel.WARNING
            kind == UserLogKind.KEY -> TelemetryLevel.KEY
            else -> TelemetryLevel.NORMAL
        }
        append(safe, error, kind)
        RunTelemetryBus.publish(domain, level, safe, activeTrace)
    }

    @Synchronized
    private fun append(safe: String, error: Boolean, kind: UserLogKind) {
        val text = safe.take(MAX_LINE_CHARS)
        val previous = buffer.lastOrNull()
        if (previous?.text == text && previous.kind == kind) {
            buffer[buffer.lastIndex] = previous.copy(repeats = previous.repeats + 1)
        } else {
            if (kind == UserLogKind.NORMAL && normalEntries == MAX_NORMAL_ENTRIES) {
                removeAt(buffer.indexOfFirst { it.kind == UserLogKind.NORMAL })
            }
            while (buffer.size >= MAX_ENTRIES || retainedChars + text.length > MAX_LOG_CHARS) removeAt(0)
            buffer.add(UserLogLine(LocalTime.now().format(logTime), text, error || kind == UserLogKind.ERROR, kind))
            retainedChars += text.length
            if (kind == UserLogKind.NORMAL) normalEntries++
        }
        entries.value = buffer.toList()
    }

    private fun removeAt(index: Int) {
        val removed = buffer.removeAt(index)
        retainedChars -= removed.text.length
        if (removed.kind == UserLogKind.NORMAL) normalEntries--
    }

    @Synchronized fun clear() {
        buffer.clear()
        retainedChars = 0
        normalEntries = 0
        entries.value = emptyList()
    }
    fun text(): String = entries.value.joinToString("\n") { "${it.time} [${it.kind.label}] ${it.text}${if(it.repeats>1) " ×${it.repeats}" else ""}" }
}

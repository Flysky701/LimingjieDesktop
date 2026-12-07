package com.landosol.toolbox.desktop.device

import kotlinx.serialization.json.*
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

object DeviceParsers {
    fun devices(text: String): List<DeviceDescriptor> = text.lineSequence().mapNotNull { line ->
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 2 || parts[0] == "List" || parts[0].startsWith('*')) null
        else if (parts[1] in setOf("device", "offline", "unauthorized", "recovery", "sideload")) {
            val model = parts.firstOrNull { it.startsWith("model:") }?.substringAfter(':')?.replace('_', ' ')
            DeviceDescriptor(parts[0], model ?: parts[0], parts[1])
        } else null
    }.toList()

    internal enum class FocusReason { MissingFields, MissingDisplay, WrongDisplay, ConflictingDisplays, ConflictingWindows, UnrecognizedWindow, NoFocus }
    internal enum class FocusConflict { CurrentFocusNullAndWindow, CurrentFocusPackages, FocusedAppCandidates }

    internal data class ForegroundDetail(
        val packageName: String? = null,
        val displayId: Int? = null,
        val reason: FocusReason? = null,
        val conflict: FocusConflict? = null,
    )

    private class DisplayFocus {
        val windows = mutableListOf<String>()
        val apps = mutableListOf<String>()

        fun resolve(displayId: Int?, allowAppFallback: Boolean = true): ForegroundDetail {
            if (windows.isNotEmpty() && windows.any { it != "null" }) {
                if ("null" in windows) return conflict(displayId, FocusConflict.CurrentFocusNullAndWindow)
                val packages = windows.map {
                    component.matchEntire(it)?.let { match -> return@map match.groupValues[1] }
                    val window = currentWindow.matchEntire(it) ?: return@map null
                    val (packageName, activity) = window.destructured
                    packageName.takeIf { activity.isNotEmpty() || '.' in it }
                }.distinct()
                return when {
                    null in packages -> ForegroundDetail(displayId = displayId, reason = FocusReason.UnrecognizedWindow)
                    packages.size != 1 -> conflict(displayId, FocusConflict.CurrentFocusPackages)
                    else -> ForegroundDetail(packages.single(), displayId)
                }
            }
            val packages = if (allowAppFallback) {
                apps.map { (focusedActivity.find(it) ?: component.matchEntire(it))?.groupValues?.get(1) }.distinct()
            } else emptyList()
            if (packages.size > 1) return conflict(displayId, FocusConflict.FocusedAppCandidates)
            val packageName = packages.singleOrNull()
            return ForegroundDetail(packageName, displayId, FocusReason.NoFocus.takeIf { packageName == null })
        }

        private fun conflict(displayId: Int?, source: FocusConflict) =
            ForegroundDetail(displayId = displayId, reason = FocusReason.ConflictingWindows, conflict = source)
    }

    internal const val DEFAULT_DISPLAY_ID = 0
    private const val PACKAGE_TOKEN = "[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)*"
    private const val COMPONENT_TOKEN = "[A-Za-z0-9_.$]+"
    private val component = Regex("($PACKAGE_TOKEN)/$COMPONENT_TOKEN")
    private val currentWindow = Regex("""Window\{\S+\s+u\d+\s+($PACKAGE_TOKEN)(?:/($COMPONENT_TOKEN))?\s*}""")
    private val focusedActivity = Regex("""(?:^|[\s{])ActivityRecord\{\S+\s+u\d+\s+($PACKAGE_TOKEN)/$COMPONENT_TOKEN(?=[\s}])""")
    private val focusField = Regex("""^\s*(mCurrentFocus|mFocusedApp)\s*=\s*(.*)$""")
    private val focusedDisplay = Regex("""^\s*m(?:Top)?FocusedDisplayId\s*=\s*(-?\d+)\b""")
    private val displayNumber = Regex("""^\s*Display\s+#(\d+)\b""")
    private val displayIdField = Regex("""\b(?:displayId|mDisplayId)\s*=\s*(\d+)\b""")
    private val historicalSection = Regex("""^(?:WINDOW MANAGER LAST ANR|Last ANR|mLastAnr)\b""", RegexOption.IGNORE_CASE)

    fun foreground(text: String): String? = parseForegroundDetail(text).packageName

    internal fun parseForegroundDetail(text: String, targetDisplayId: Int = DEFAULT_DISPLAY_ID): ForegroundDetail {
        val focusedIds = mutableSetOf<Int>()
        val sections = mutableSetOf<Int>()
        val focus = mutableMapOf<Int?, DisplayFocus>()
        var display: Int? = null
        var inHistoricalSection = false
        var expectAnrDisplayHeader = false
        for (line in text.lineSequence()) {
            val trimmed = line.trimStart()
            if (historicalSection.containsMatchIn(trimmed)) {
                inHistoricalSection = true
                expectAnrDisplayHeader = trimmed.trimEnd().equals("Last ANR continued", ignoreCase = true)
            } else if (trimmed.startsWith("WINDOW MANAGER", ignoreCase = true)) {
                // Android 12 embeds a normal display header inside its saved ANR snapshot.
                val nestedAnrDisplay = expectAnrDisplayHeader &&
                    trimmed.startsWith("WINDOW MANAGER DISPLAY CONTENTS", ignoreCase = true)
                expectAnrDisplayHeader = false
                if (nestedAnrDisplay) continue
                inHistoricalSection = false
                display = null
            }
            if (inHistoricalSection) continue
            val focusedId = focusedDisplay.find(line)?.groupValues?.get(1)?.toIntOrNull()
            if (focusedId != null) focusedIds += focusedId
            val numberedHeader = displayNumber.find(line)
            if (numberedHeader != null || trimmed.startsWith("Display:") ||
                trimmed.startsWith("DisplayContent") || trimmed.startsWith("displayId") || trimmed.startsWith("mDisplayId")
            ) {
                display = (numberedHeader ?: displayIdField.find(line))?.groupValues?.get(1)?.toIntOrNull()
                display?.let(sections::add)
            }
            val field = focusField.matchEntire(line) ?: continue
            val section = focus.getOrPut(display, ::DisplayFocus)
            val values = if (field.groupValues[1] == "mCurrentFocus") section.windows else section.apps
            values += field.groupValues[2].trimEnd()
        }
        if (focusedIds.size > 1) return ForegroundDetail(reason = FocusReason.ConflictingDisplays)
        val activeDisplay = focusedIds.singleOrNull()
        if (activeDisplay != null && activeDisplay != targetDisplayId) {
            return ForegroundDetail(displayId = activeDisplay, reason = FocusReason.WrongDisplay)
        }
        val selected = targetDisplayId.takeIf { activeDisplay != null || sections.isNotEmpty() }
        val missing = ForegroundDetail(displayId = selected, reason = FocusReason.MissingDisplay)
        if (sections.isNotEmpty() && targetDisplayId !in sections) return missing
        if (focus.isEmpty()) return ForegroundDetail(displayId = selected, reason = FocusReason.MissingFields)

        val global = focus[null]
        val scoped = focus[targetDisplayId]
        if (activeDisplay == null && sections.size > 1) {
            return scoped?.resolve(targetDisplayId) ?: missing
        }
        // Global current windows belong to the explicitly focused or only display.
        if (scoped != null) {
            if (global != null) {
                scoped.windows += global.windows
                if (sections.size <= 1 && scoped.apps.isEmpty()) scoped.apps += global.apps
            }
            return scoped.resolve(targetDisplayId)
        }
        return global?.resolve(selected, allowAppFallback = sections.size <= 1) ?: missing
    }
    fun screenSize(text: String): Pair<Int, Int> {
        val override = Regex("Override size:\\s*(\\d+)x(\\d+)").find(text)
        val match = override ?: Regex("Physical size:\\s*(\\d+)x(\\d+)").find(text) ?: throw DeviceOperationException("无法读取模拟器分辨率")
        val width = match.groupValues[1].toInt(); val height = match.groupValues[2].toInt()
        if (width <= 0 || height <= 0) throw DeviceOperationException("模拟器分辨率无效")
        return width to height
    }
    fun awake(text: String): Boolean = Regex("mWakefulness=Awake\\b").containsMatchIn(text)
    fun launchComponent(text: String): String? = text.lineSequence().map(String::trim)
        .lastOrNull { Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+").matches(it) }
    fun launchSucceeded(text: String): Boolean = !Regex("Error:|Exception", RegexOption.IGNORE_CASE).containsMatchIn(text)
    fun baseApk(text: String): String? {
        val paths = text.lineSequence().map(String::trim).filter { it.startsWith("package:") }.map { it.removePrefix("package:") }.toList()
        return paths.firstOrNull { it.endsWith("/base.apk") } ?: paths.singleOrNull()
    }
    fun packageVersion(text: String): Triple<String, Long, String> {
        val name = Regex("\\bversionName=([^\\r\\n]+)").find(text)?.groupValues?.get(1)?.trim() ?: throw DeviceOperationException("无法读取游戏版本")
        val code = Regex("\\bversionCode=(\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: throw DeviceOperationException("无法读取游戏版本号")
        val updated = Regex("\\blastUpdateTime=([^\\r\\n]+)").find(text)?.groupValues?.get(1)?.trim().orEmpty()
        return Triple(name, code, updated)
    }
    fun mumuPorts(text: String): List<Int> {
        val document = try { Json.parseToJsonElement(text) } catch (_: kotlinx.serialization.SerializationException) { return emptyList() }
        val ports = mutableSetOf<Int>()
        fun visit(element: JsonElement) {
            when (element) {
                is JsonObject -> element.forEach { (key, value) ->
                    if (key in setOf("adb_port", "adbPort")) (value as? JsonPrimitive)?.intOrNull?.takeIf { it in 1..65535 }?.let(ports::add)
                    if (value is JsonObject || value is JsonArray) visit(value)
                }
                is JsonArray -> element.forEach(::visit)
                else -> Unit
            }
        }
        visit(document); return ports.toList()
    }
    fun ldplayerIndices(text: String): List<Int> = text.lineSequence().mapNotNull { line ->
        val fields = line.split(',')
        if (fields.size >= 7 && fields[4].trim() == "1") fields[0].trim().toIntOrNull() else null
    }.toList()

    /** Bounds mirror upstream: at most 600 nodes in each root/window and depth 40. */
    fun uiTree(xml: String): List<UiNode> {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
            isXIncludeAware = false; isExpandEntityReferences = false
        }
        val builder = factory.newDocumentBuilder()
        builder.setErrorHandler(object : org.xml.sax.helpers.DefaultHandler() {
            override fun fatalError(e: org.xml.sax.SAXParseException) { throw e }
        })
        val root = builder.parse(InputSource(StringReader(xml))).documentElement
        fun node(element: Element, depth: Int, remaining: IntArray): UiNode {
            remaining[0]--
            val bounds = Regex("\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]").matchEntire(element.getAttribute("bounds"))
                ?: throw DeviceOperationException("渠道界面节点坐标无效")
            val children = mutableListOf<UiNode>()
            if (depth < 40) for (index in 0 until element.childNodes.length) {
                if (remaining[0] <= 0) break
                val child = element.childNodes.item(index)
                if (child is Element && child.tagName == "node") children += node(child, depth + 1, remaining)
            }
            val values = bounds.groupValues.drop(1).map(String::toInt)
            return UiNode(element.getAttribute("package"), element.getAttribute("text").takeIf(String::isNotEmpty), element.getAttribute("content-desc").takeIf(String::isNotEmpty),
                element.getAttribute("clickable") == "true", UiBounds(values[0], values[1], values[2], values[3]), children)
        }
        val roots = mutableListOf<UiNode>()
        for (index in 0 until root.childNodes.length) {
            val child = root.childNodes.item(index)
            if (child is Element && child.tagName == "node") roots += node(child, 0, intArrayOf(600))
        }
        return roots
    }
}

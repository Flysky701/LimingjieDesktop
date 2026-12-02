package com.landosol.toolbox.desktop.device

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path

/** Verified mapping from a running MuMu ADB endpoint to its vendor-reported instance index. */
internal data class MuMuInstanceBinding(
    val endpoint: String,
    val instanceIndex: Int,
    val managerPath: Path,
)

/** Uses the running vendor's reported endpoints, never a port range or guessed instance index. */
object MuMuDeviceDiscovery {
    internal fun instanceBindings(document: String, managerPath: Path): List<MuMuInstanceBinding> = runCatching {
        val root = Json.parseToJsonElement(document).jsonObject
        val entries: List<Pair<String?, JsonObject>> = if ("adb_port" in root) {
            listOf(null to root)
        } else {
            root.entries.mapNotNull { (key, value) -> (value as? JsonObject)?.let { key to it } }
        }
        entries.mapNotNull { (entryKey, player) ->
            fun flag(name: String) = player[name]?.jsonPrimitive?.booleanOrNull == true
            val host = player["adb_host_ip"]?.jsonPrimitive?.contentOrNull
            val port = player["adb_port"]?.jsonPrimitive?.intOrNull
            val error = player["error_code"]?.jsonPrimitive?.intOrNull ?: 0
            val index = player["index"]?.jsonPrimitive?.intOrNull ?: entryKey?.toIntOrNull()
            if (!flag("is_android_started") || !flag("is_process_started") || error != 0 ||
                port == null || port !in 1..65535 || index == null || index < 0
            ) {
                null
            } else {
                val endpoint = when (host) {
                    "127.0.0.1", "localhost" -> "127.0.0.1:$port"
                    "::1" -> "[::1]:$port"
                    else -> null
                } ?: return@mapNotNull null
                MuMuInstanceBinding(endpoint, index, managerPath)
            }
        }
    }.getOrDefault(emptyList())

    internal fun endpoints(document: String): Set<String> = runCatching {
        val root = Json.parseToJsonElement(document).jsonObject
        val players = if ("adb_port" in root) listOf(root) else root.values.filterIsInstance<JsonObject>()
        players.mapNotNull { player ->
            fun flag(name: String) = player[name]?.jsonPrimitive?.booleanOrNull == true
            val host = player["adb_host_ip"]?.jsonPrimitive?.contentOrNull
            val port = player["adb_port"]?.jsonPrimitive?.intOrNull
            val error = player["error_code"]?.jsonPrimitive?.intOrNull ?: 0
            if (!flag("is_android_started") || !flag("is_process_started") || error != 0 || port == null || port !in 1..65535) null
            else when (host) {
                "127.0.0.1", "localhost" -> "127.0.0.1:$port"
                "::1" -> "[::1]:$port"
                else -> null
            }
        }.toSet()
    }.getOrDefault(emptySet())

    internal fun normalizeSerialEndpoint(serial: String): String {
        val trimmed = serial.trim()
        return if (trimmed.startsWith("localhost:", ignoreCase = true)) {
            "127.0.0.1:${trimmed.substringAfter(':')}"
        } else {
            trimmed
        }
    }

    internal fun candidateManagers(adbPath: Path?): List<Path> {
        val seeds = buildList {
            if (adbPath != null && Files.isRegularFile(adbPath)) add(adbPath)
            addAll(AdbLocator.vendorCandidates(AdbLocator.emulatorCommands()))
        }
        return seeds
            .map { it.resolveSibling("MuMuManager.exe").toAbsolutePath().normalize() }
            .distinct()
            .filter(Files::isRegularFile)
    }

    internal fun isLoopbackEndpoint(endpoint: String): Boolean {
        val port = when {
            endpoint.startsWith("127.0.0.1:") -> endpoint.removePrefix("127.0.0.1:").toIntOrNull()
            endpoint.startsWith("[::1]:") -> endpoint.removePrefix("[::1]:").toIntOrNull()
            else -> null
        }
        return port != null && port in 1..65535
    }

    internal suspend fun resolveInstance(serial: String, adbExecutable: String?): MuMuInstanceBinding? {
        val target = normalizeSerialEndpoint(serial)
        if (!isLoopbackEndpoint(target)) return null
        val adbPath = adbExecutable?.takeIf { it.isNotBlank() }?.let { runCatching { Path.of(it) }.getOrNull() }
        val managers = candidateManagers(adbPath)
        if (managers.isEmpty()) return null
        val matches = mutableListOf<MuMuInstanceBinding>()
        for (manager in managers) {
            try {
                ProcessAdbExecutor(manager.toString()).use { vendor ->
                    val result = vendor.execute(listOf("info", "-v", "all"), timeoutMillis = 3_000)
                    if (result is AdbResult.Success) {
                        matches += instanceBindings(result.text(), manager).filter { it.endpoint == target }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                /* Fall back silently to Raw/PNG ADB capture. */
            }
        }
        // Fail closed if multiple MuMu installations claim the same endpoint ambiguously.
        return matches.distinctBy { it.managerPath to it.instanceIndex }.singleOrNull()
    }

    internal suspend fun register(
        endpoints: Set<String>, registered: List<DeviceDescriptor>,
        connect: suspend (String) -> AdbResult, onEvent: (String) -> Unit,
        disconnect: suspend (String) -> AdbResult = { AdbResult.Success(0, ByteArray(0), "") },
    ) {
        val online = registered.filter { it.state == "device" }.map { it.serial }.toSet()
        val offline = registered.filter { it.state == "offline" }.map { it.serial }.toSet()
        for (endpoint in endpoints - online) {
            if (endpoint in offline) {
                onEvent("检测到离线 MuMu 通道，正在重置连接：$endpoint")
                val reset = disconnect(endpoint)
                if (reset is AdbResult.Failure && reset.kind == AdbFailureKind.ServerVersionConflict) {
                    onEvent("MuMu 设备 $endpoint 尚未就绪：${reset.detail}")
                    continue
                }
            }
            when (val result = connect(endpoint)) {
                is AdbResult.Success -> onEvent("已向 ADB 请求连接 MuMu 设备：$endpoint")
                is AdbResult.Failure -> onEvent("MuMu 设备 $endpoint 尚未就绪：${result.detail}")
            }
        }
    }

    suspend fun registerRunning(location: AdbLocation, onEvent: (String) -> Unit) {
        val adbPath = Path.of(location.path)
        if (!Files.isRegularFile(adbPath)) return
        val managers = (listOf(adbPath) + AdbLocator.vendorCandidates(AdbLocator.emulatorCommands()))
            .map { it.resolveSibling("MuMuManager.exe").toAbsolutePath().normalize() }
            .distinct().filter(Files::isRegularFile)
        if (managers.isEmpty()) return
        ProcessAdbExecutor(location.path, server = AdbServerClient()).use { adb ->
            val listed = adb.execute(listOf("devices", "-l")).requireSuccess().text().let(DeviceParsers::devices)
            val found = linkedSetOf<String>()
            for (manager in managers) {
                try {
                    ProcessAdbExecutor(manager.toString()).use { vendor ->
                        val result = vendor.execute(listOf("info", "-v", "all"), timeoutMillis = 3_000)
                        if (result is AdbResult.Success) found += endpoints(result.text())
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* Existing registered devices remain discoverable. */ }
            }
            register(found, listed, { adb.execute(listOf("connect", it), timeoutMillis = 3_000) }, onEvent,
                { adb.execute(listOf("disconnect", it), timeoutMillis = 3_000) })
        }
    }
}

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
    private fun isZeroErrorCode(obj: JsonObject): Boolean {
        val raw = obj["error_code"] ?: return true
        return (raw as? JsonPrimitive)?.intOrNull == 0
    }

    private fun extractPlayerEntries(document: String): List<Pair<String?, JsonObject>> {
        val parsed = Json.parseToJsonElement(document)
        return when (parsed) {
            is JsonArray -> parsed.mapNotNull { (it as? JsonObject)?.let { obj -> null to obj } }
            is JsonObject -> {
                if (!isZeroErrorCode(parsed)) return emptyList()
                val emulators = parsed["emulators"] as? JsonArray
                if (emulators != null) {
                    emulators.mapNotNull { (it as? JsonObject)?.let { obj -> null to obj } }
                } else if ("adb_port" in parsed || "adbPort" in parsed) {
                    listOf(null to parsed)
                } else {
                    parsed.entries.mapNotNull { (key, value) -> (value as? JsonObject)?.let { key to it } }
                }
            }
            else -> emptyList()
        }
    }

    internal fun instanceBindings(document: String, managerPath: Path): List<MuMuInstanceBinding> = runCatching {
        extractPlayerEntries(document).mapNotNull { (entryKey, player) ->
            fun flag(name: String) = player[name]?.jsonPrimitive?.booleanOrNull == true
            val host = (player["adb_host_ip"] ?: player["adbHostIp"])?.jsonPrimitive?.contentOrNull
            val port = (player["adb_port"] ?: player["adbPort"])?.jsonPrimitive?.intOrNull
            val index = player["index"]?.jsonPrimitive?.intOrNull ?: entryKey?.toIntOrNull()
            if (!flag("is_android_started") || !flag("is_process_started") || !isZeroErrorCode(player) ||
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
        extractPlayerEntries(document).mapNotNull { (_, player) ->
            fun flag(name: String) = player[name]?.jsonPrimitive?.booleanOrNull == true
            val host = (player["adb_host_ip"] ?: player["adbHostIp"])?.jsonPrimitive?.contentOrNull
            val port = (player["adb_port"] ?: player["adbPort"])?.jsonPrimitive?.intOrNull
            if (!flag("is_android_started") || !flag("is_process_started") || !isZeroErrorCode(player) || port == null || port !in 1..65535) null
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

    private fun isMuMuPath(path: Path): Boolean =
        Regex("mumu|nemu", RegexOption.IGNORE_CASE).containsMatchIn(path.toString())

    internal fun candidateManagers(
        adbPath: Path?,
        processCommands: List<Path> = AdbLocator.emulatorCommands(),
    ): List<Path> {
        val candidates = linkedSetOf<Path>()
        val muMuSeeds = mutableListOf<Path>()
        if (adbPath != null && Files.isRegularFile(adbPath)) {
            val normalizedAdb = adbPath.toAbsolutePath().normalize()
            candidates.add(normalizedAdb.resolveSibling("MuMuManager.exe").toAbsolutePath().normalize())
            if (isMuMuPath(normalizedAdb)) muMuSeeds.add(normalizedAdb)
        }
        processCommands.filter(::isMuMuPath).forEach { muMuSeeds.add(it.toAbsolutePath().normalize()) }
        for (seed in muMuSeeds) {
            generateSequence(seed.parent) { it.parent }
                .take(4)
                .takeWhile { !AdbLocator.isGenericSystemDirectory(it) }
                .forEach { dir ->
                    candidates.add(dir.resolve("MuMuManager.exe").toAbsolutePath().normalize())
                    candidates.add(dir.resolve("nx_main/MuMuManager.exe").toAbsolutePath().normalize())
                    candidates.add(dir.resolve("shell/MuMuManager.exe").toAbsolutePath().normalize())
                    val nxDevice = dir.resolve("nx_device")
                    if (Files.isDirectory(nxDevice)) {
                        runCatching {
                            Files.list(nxDevice).use { children ->
                                children.filter(Files::isDirectory).sorted().forEach { versionDir ->
                                    candidates.add(versionDir.resolve("shell/MuMuManager.exe").toAbsolutePath().normalize())
                                }
                            }
                        }
                    }
                }
        }
        return candidates.filter(Files::isRegularFile)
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
        // Deduplicate multiple MuMuManager.exe wrappers under the same install root (e.g. nx_main/ + shell/),
        // while still failing closed if two separate MuMu installations claim the same endpoint ambiguously.
        return matches.distinctBy { MuMuRendererCapture.resolveInstallRoot(it.managerPath) to it.instanceIndex }.singleOrNull()
    }

    internal suspend fun register(
        endpoints: Set<String>, registered: List<DeviceDescriptor>,
        connect: suspend (String) -> AdbResult, onEvent: (String) -> Unit,
        disconnect: suspend (String) -> AdbResult = { AdbResult.Success(0, ByteArray(0), "") },
    ): List<String> {
        val online = registered.filter { it.state == "device" }.map { it.serial }.toSet()
        val offline = registered.filter { it.state == "offline" }.map { it.serial }.toSet()
        val notices = mutableListOf<String>()
        for (endpoint in endpoints - online) {
            if (endpoint in offline) {
                onEvent("检测到离线 MuMu 通道，正在重置连接：$endpoint")
                val reset = disconnect(endpoint)
                if (reset is AdbResult.Failure && reset.kind == AdbFailureKind.ServerVersionConflict) {
                    "MuMu 设备 $endpoint 尚未就绪：${reset.detail}".also { notices += it; onEvent(it) }
                    continue
                }
            }
            when (val result = connect(endpoint)) {
                is AdbResult.Success -> onEvent("已向 ADB 请求连接 MuMu 设备：$endpoint")
                is AdbResult.Failure -> {
                    "MuMu 设备 $endpoint 尚未就绪：${result.detail}".also { notices += it; onEvent(it) }
                }
            }
        }
        return notices
    }

    suspend fun registerRunning(location: AdbLocation, onEvent: (String) -> Unit): List<String> {
        if (!AdbServerClient.isDefaultAddressLoopback()) return emptyList()
        val adbPath = Path.of(location.path)
        if (!Files.isRegularFile(adbPath)) return emptyList()
        val managers = candidateManagers(adbPath)
        if (managers.isEmpty()) return emptyList()
        val server = AdbServerClient()
        if (!server.isLoopbackAddress()) {
            server.close()
            return emptyList()
        }
        return ProcessAdbExecutor(location.path, server = server).use { adb ->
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
            if (found.isEmpty()) return@use emptyList()
            val listed = adb.execute(listOf("devices", "-l"), timeoutMillis = 3_000).requireSuccess().text().let(DeviceParsers::devices)
            register(found, listed, { adb.execute(listOf("connect", it), timeoutMillis = 3_000) }, onEvent,
                { adb.execute(listOf("disconnect", it), timeoutMillis = 3_000) })
        }
    }
}

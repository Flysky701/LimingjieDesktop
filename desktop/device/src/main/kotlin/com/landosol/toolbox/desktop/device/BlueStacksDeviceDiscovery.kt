package com.landosol.toolbox.desktop.device

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

object BlueStacksDeviceDiscovery {
    private const val ADB_HINT = "请在蓝叠「设置 → 高级」开启「Android 调试桥 (ADB)」，保存后重新检测。"
    private const val PLAYER_EXE = "HD-Player.exe"
    private val editions = listOf("BlueStacks_nxt", "BlueStacks_cn", "BlueStacks_bgp64")
    private val instanceKey = Regex("""^bst\.instance\.([^.]+)\.(.+)$""")
    private val instanceArgument = Regex("""(?:^|\s)"?--instance"?(?:=|\s+)"?([A-Za-z0-9_-]+)"?(?=\s|$)""", RegexOption.IGNORE_CASE)

    internal data class ConfigFile(val edition: String, val path: Path, val installDirectories: List<Path> = emptyList())
    internal data class Player(val executable: Path, val instance: String?)
    internal data class Instance(val name: String, val port: Int?, val adbEnabled: Boolean)
    internal data class Discovery(val endpoints: Set<String>, val notices: List<String>)

    internal fun instanceName(commandLine: String): String? = instanceArgument.find(commandLine)?.groupValues?.get(1)

    internal fun instances(document: String): List<Instance> {
        val settings = document.removePrefix("\uFEFF").lineSequence().mapNotNull { line ->
            val key = line.substringBefore('=', "").trim()
            if (key.startsWith("bst.")) key to line.substringAfter('=').trim().removeSurrounding("\"") else null
        }.toMap()
        val fields = settings.keys.mapNotNull { instanceKey.matchEntire(it)?.groupValues?.get(1) }.distinct()
        return fields.map { name ->
            val prefix = "bst.instance.$name."
            Instance(
                name,
                settings[prefix + "status.adb_port"]?.toIntOrNull()?.takeIf { it in 1..65535 },
                settings["bst.enable_adb_access"] != "0" && settings[prefix + "enable_adb_access"] != "0",
            )
        }
    }

    internal fun discover(players: List<Player>, configs: Map<ConfigFile, List<Instance>>): Discovery {
        val namedMatches = mutableSetOf<Pair<ConfigFile, Instance>>()
        val unnamed = mutableListOf<List<Pair<ConfigFile, Instance>>>()
        var unmatched = false
        for (player in players) {
            val edition = editions.firstOrNull { name -> player.executable.any { it.toString().equals(name, ignoreCase = true) } }
            val installed = configs.keys.filter { config -> config.installDirectories.any(player.executable::startsWith) }
            val eligible = when {
                installed.isNotEmpty() -> installed
                edition != null -> configs.keys.filter { it.edition == edition }
                else -> configs.keys
            }.flatMap { config -> configs.getValue(config).map { config to it } }
            if (player.instance == null) {
                unnamed += eligible
            } else {
                val match = eligible.singleOrNull { (_, instance) -> instance.name.equals(player.instance, ignoreCase = true) }
                if (match == null) unmatched = true else namedMatches += match
            }
        }
        val matched = namedMatches.toMutableSet()
        // Configured ports can persist after shutdown. Infer an unnamed player only from a unique remaining instance.
        val inferred = unnamed.map { eligible -> eligible.filterNot { it in namedMatches }.singleOrNull() }
        for ((match, playersForMatch) in inferred.groupingBy { it }.eachCount()) {
            if (match == null || playersForMatch != 1) unmatched = true else matched += match
        }
        val endpoints = linkedSetOf<String>()
        val notices = linkedSetOf<String>()
        if (unmatched) notices += "检测到蓝叠正在运行，但无法确认运行实例的 ADB 地址。$ADB_HINT"
        for ((_, instance) in matched) {
            val label = "检测到蓝叠实例 ${instance.name} 正在运行"
            when {
                !instance.adbEnabled -> notices += "$label，但未开启 ADB 调试。$ADB_HINT"
                instance.port == null -> notices += "$label，但配置中没有有效的 ADB 端口。$ADB_HINT"
                else -> endpoints += "127.0.0.1:${instance.port}"
            }
        }
        return Discovery(endpoints, notices.toList())
    }

    private fun registryEntries() = editions.associateWith(::emulatorRegistry)

    private fun Map<String, Any>.installDirectory() = registryPath("InstallDir") ?: registryPath("InstallPath")

    internal fun installDirectories(): List<Path> = registryEntries().values.flatten().mapNotNull { it.installDirectory() }.distinct()

    internal fun candidateConfigs(
        programData: Path?,
        registry: Map<String, List<Map<String, Any>>>,
    ): List<ConfigFile> = editions.flatMap { edition ->
        val registered = registry[edition].orEmpty().flatMap { entry ->
            val roots = listOfNotNull(entry.registryPath("DataDir"), entry.registryPath("UserDefinedDir")).flatMap {
                listOf(it, it.resolve(edition))
            }
            roots.map { ConfigFile(edition, it.resolve("bluestacks.conf"), listOfNotNull(entry.installDirectory())) }
        }
        registered + listOfNotNull(programData?.resolve("$edition/bluestacks.conf")?.let { ConfigFile(edition, it) })
    }.distinctBy { it.path }.filter { Files.isRegularFile(it.path) }

    private suspend fun runningPlayers(): List<Player> {
        val processes = ProcessHandle.allProcesses().use { handles ->
            handles.map { process ->
                val info = process.info()
                val executable = info.command().orElse(null)?.let(Path::of)
                if (executable?.fileName?.toString().equals(PLAYER_EXE, ignoreCase = true)) {
                    process.pid() to Player(checkNotNull(executable), instanceName(info.commandLine().orElse("")))
                } else null
            }.toList().filterNotNull()
        }
        if (processes.none { (_, player) -> player.instance == null }) return processes.map { it.second }
        // Windows ProcessHandle often exposes the image path without its command line.
        val systemRoot = System.getenv("SystemRoot") ?: "C:\\Windows"
        val powerShell = Path.of(systemRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe")
        val script = """
            [Console]::OutputEncoding = [System.Text.Encoding]::UTF8
            ${'$'}players = Get-CimInstance Win32_Process -Filter "Name = '$PLAYER_EXE'" -OperationTimeoutSec 2 |
                Select-Object ProcessId, CommandLine
            ConvertTo-Json -InputObject @(${'$'}players) -Compress
        """.trimIndent()
        val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
        val output = ProcessAdbExecutor(powerShell.toString()).use {
            it.execute(listOf("-NoProfile", "-NonInteractive", "-EncodedCommand", encoded), timeoutMillis = 3_000)
        }
        val document = (output as? AdbResult.Success)?.text()?.trim()?.removePrefix("\uFEFF")
        val arguments = try { document?.let { Json.parseToJsonElement(it) } as? JsonArray }
        catch (_: SerializationException) { null }
        val names = arguments.orEmpty().filterIsInstance<JsonObject>().mapNotNull {
            val pid = (it["ProcessId"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
            val name = (it["CommandLine"] as? JsonPrimitive)?.contentOrNull?.let(::instanceName) ?: return@mapNotNull null
            pid to name
        }.toMap()
        return processes.map { (pid, player) -> player.copy(instance = player.instance ?: names[pid]) }
    }

    internal suspend fun registerRunning(location: AdbLocation, onEvent: (String) -> Unit): List<String> {
        val players = runningPlayers()
        if (players.isEmpty()) return emptyList()
        val programData = System.getenv("ProgramData")?.let(Path::of)
        val configs = candidateConfigs(programData, registryEntries()).associateWith { file ->
            try { instances(Files.readString(file.path)) } catch (_: IOException) { emptyList() }
        }
        val result = discover(players, configs)
        return result.notices + EmulatorDeviceDiscovery.registerEndpoints(location, "蓝叠", result.endpoints, ADB_HINT, onEvent)
    }
}

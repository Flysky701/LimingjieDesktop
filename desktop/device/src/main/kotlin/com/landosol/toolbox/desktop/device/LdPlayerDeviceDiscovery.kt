package com.landosol.toolbox.desktop.device

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

object LdPlayerDeviceDiscovery {
    private const val ADB_HINT = "请在雷电「设置 → 其他设置 → ADB调试」选择「开启本地连接」，启动完成后重新检测。"
    private val playerKeys = listOf("ldplayer9", "ldplayer", "ldplayer4", "ldplayer64")
    private val instanceRow = Regex("""^(\d+),.*?,\s*\d+\s*,\s*\d+\s*,\s*([01])\s*,\s*(-?\d+)\s*,\s*(-?\d+)\s*(?:,\s*(\d+)\s*,\s*(\d+)\s*,\s*\d+\s*)?$""")

    internal data class RunningInstance(
        val index: Int, val playerPid: Int?, val width: Int?, val height: Int?,
    ) {
        val endpoint: String get() = "127.0.0.1:${5555 + index * 2}"
    }

    internal fun runningInstances(document: String): List<RunningInstance> = document.lineSequence().mapNotNull { line ->
        val row = instanceRow.matchEntire(line.trim().removePrefix("\uFEFF")) ?: return@mapNotNull null
        val (index, androidStarted, playerPid, vmPid) = row.destructured
        val number = index.toIntOrNull()?.takeIf { it in 0..(65535 - 5555) / 2 } ?: return@mapNotNull null
        // A live Windows process can precede the Android boot flag.
        if (androidStarted == "1" || (playerPid.toLongOrNull() ?: 0) > 0 || (vmPid.toLongOrNull() ?: 0) > 0) {
            val pid = playerPid.toIntOrNull()?.takeIf { androidStarted == "1" && it > 0 && (vmPid.toLongOrNull() ?: 0) > 0 }
            RunningInstance(number, pid, row.groupValues[5].toIntOrNull(), row.groupValues[6].toIntOrNull())
        } else null
    }.distinct().toList()

    internal fun localAdbEnabled(document: String): Boolean? {
        val config = try { Json.parseToJsonElement(document.removePrefix("\uFEFF")) as? JsonObject }
        catch (_: SerializationException) { null } ?: return null
        val setting = config["basicSettings.adbDebug"] ?: (config["basicSettings"] as? JsonObject)?.get("adbDebug")
        return when ((setting as? JsonPrimitive)?.content) {
            "1", "true" -> true
            "0", "false", "2" -> false
            else -> null
        }
    }

    internal fun installDirectories(): List<Path> = playerKeys.flatMap { name ->
        listOf("leidian\\$name", name).flatMap(::emulatorRegistry)
    }.mapNotNull { it.registryPath("InstallDir") ?: it.registryPath("InstallPath") }.distinct()

    internal fun candidateManagers(processCommands: List<Path>, installDirectories: List<Path>): List<Path> {
        val runningRoots = processCommands.filter {
            val executable = it.fileName.toString().lowercase().removeSuffix(".exe")
            executable == "dnplayer" || executable.startsWith("ldvbox")
        }.flatMap { command ->
            generateSequence(command.toAbsolutePath().normalize().parent) { it.parent }.take(3)
                .takeWhile { !AdbLocator.isGenericSystemDirectory(it) }.toList()
        }
        return (runningRoots + installDirectories).map { it.resolve("ldconsole.exe").toAbsolutePath().normalize() }
            .distinct().filter(Files::isRegularFile)
    }

    internal fun instanceIndex(serial: String): Int? {
        val port = when {
            serial.startsWith("emulator-") -> serial.substringAfter('-').toIntOrNull()?.plus(1)
            serial.startsWith("127.0.0.1:") || serial.startsWith("localhost:", ignoreCase = true) ->
                serial.substringAfter(':').toIntOrNull()
            else -> null
        } ?: return null
        return if (port in 5555..65535 && port % 2 == 1) (port - 5555) / 2 else null
    }

    internal suspend fun listInstances(manager: Path): AdbResult =
        ProcessAdbExecutor(manager.toString(), AdbProcessFactory {
            ProcessBuilder(it).directory(manager.parent.toFile()).start()
        }).use { it.execute(listOf("list2"), timeoutMillis = 3_000) }

    internal suspend fun registerRunning(location: AdbLocation, onEvent: (String) -> Unit): List<String> {
        val managers = candidateManagers(AdbLocator.emulatorCommands(), installDirectories())
        val endpoints = linkedSetOf<String>()
        val notices = linkedSetOf<String>()
        for (manager in managers) {
            val result = listInstances(manager)
            when (result) {
                is AdbResult.Failure -> notices += "雷电实例列表读取失败，请稍后重新检测或手动填写 ADB 地址。"
                is AdbResult.Success -> for (instance in runningInstances(result.text())) {
                    val config = manager.parent.resolve("vms/config/leidian${instance.index}.config")
                    val enabled = try { localAdbEnabled(Files.readString(config)) } catch (_: IOException) { null }
                    if (enabled == false) {
                        notices += "检测到雷电实例 ${instance.index} 正在运行，但未开启本地 ADB 调试。$ADB_HINT"
                    } else endpoints += instance.endpoint
                }
            }
        }
        return notices.toList() + EmulatorDeviceDiscovery.registerEndpoints(location, "雷电", endpoints, ADB_HINT, onEvent)
    }
}

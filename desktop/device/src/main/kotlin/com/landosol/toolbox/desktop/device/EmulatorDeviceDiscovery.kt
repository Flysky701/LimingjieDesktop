package com.landosol.toolbox.desktop.device

import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.Win32Exception
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.platform.win32.WinReg
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

object EmulatorDeviceDiscovery {
    suspend fun registerRunning(location: AdbLocation, onEvent: (String) -> Unit): List<String> =
        withContext(Dispatchers.IO) {
            if (!AdbServerClient.isDefaultAddressLoopback() || !Files.isRegularFile(Path.of(location.path))) {
                return@withContext emptyList()
            }
            registerVendors(listOf(
                "MuMu" to { MuMuDeviceDiscovery.registerRunning(location, onEvent) },
                "雷电" to { LdPlayerDeviceDiscovery.registerRunning(location, onEvent) },
                "蓝叠" to { BlueStacksDeviceDiscovery.registerRunning(location, onEvent) },
            ))
        }

    internal suspend fun registerVendors(
        vendors: List<Pair<String, suspend () -> List<String>>>,
        timeoutMillis: Long = 10_000,
    ): List<String> = vendors.flatMap { (vendor, discover) ->
        try {
            withTimeoutOrNull(timeoutMillis) { discover() } ?: listOf("${vendor}设备检测超时，请稍后重新检测。")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            listOf("${vendor}设备检测失败，请稍后重新检测或手动填写 ADB 地址。")
        }
    }.distinct()

    internal suspend fun registerEndpoints(
        location: AdbLocation,
        vendor: String,
        endpoints: Set<String>,
        adbHint: String,
        onEvent: (String) -> Unit,
    ): List<String> {
        if (endpoints.isEmpty()) return emptyList()
        return try {
            ProcessAdbExecutor(location.path, server = AdbServerClient()).use { adb ->
                registerEndpoints(vendor, endpoints, adbHint, adb, onEvent)
            }
        } catch (failure: DeviceOperationException) {
            listOf("${vendor}设备检测失败：${failure.message}")
        }
    }

    internal suspend fun registerEndpoints(
        vendor: String,
        endpoints: Set<String>,
        adbHint: String,
        adb: AdbExecutor,
        onEvent: (String) -> Unit,
    ): List<String> {
        suspend fun listed() = DeviceParsers.devices(adb.execute(listOf("devices", "-l"), timeoutMillis = 3_000)
            .requireSuccess().text()).groupBy { MuMuDeviceDiscovery.normalizeSerialEndpoint(it.serial) }
        val before = listed()
        val pending = endpoints.filter { endpoint -> before[endpoint].orEmpty().none { it.state == "device" } }
        if (pending.isEmpty()) return emptyList()
        for (endpoint in pending) {
            val known = before[endpoint].orEmpty()
            if (known.any { it.state == "unauthorized" }) continue
            for (offline in known.filter { it.state == "offline" }) {
                onEvent("检测到离线${vendor}通道，正在重置连接：${offline.serial}")
                val reset = adb.execute(listOf("disconnect", offline.serial), timeoutMillis = 3_000)
                if (reset is AdbResult.Failure && reset.kind == AdbFailureKind.ServerVersionConflict) reset.requireSuccess()
            }
            when (val result = adb.execute(listOf("connect", endpoint), timeoutMillis = 3_000)) {
                is AdbResult.Success -> onEvent("已向 ADB 请求连接${vendor}设备：$endpoint")
                is AdbResult.Failure -> {
                    if (result.kind == AdbFailureKind.ServerVersionConflict) result.requireSuccess()
                    onEvent("${vendor}设备 $endpoint 尚未就绪：${result.detail}")
                }
            }
        }
        val after = listed()
        return pending.mapNotNull { endpoint ->
            val states = after[endpoint].orEmpty()
            when {
                states.any { it.state == "device" } -> null
                states.any { it.state == "unauthorized" } -> "${vendor}设备 $endpoint 等待授权，请在模拟器中允许 ADB 调试。"
                else -> "检测到${vendor}正在运行，但 ADB 地址 $endpoint 尚未上线。$adbHint"
            }
        }
    }
}

internal fun emulatorRegistry(key: String): List<Map<String, Any>> {
    if (!System.getProperty("os.name").startsWith("Windows")) return emptyList()
    return listOf(WinReg.HKEY_CURRENT_USER, WinReg.HKEY_LOCAL_MACHINE).flatMap { hive ->
        listOf(WinNT.KEY_WOW64_64KEY, WinNT.KEY_WOW64_32KEY).mapNotNull { view ->
            try {
                Advapi32Util.registryGetValues(hive, "Software\\$key", view)
            } catch (_: Win32Exception) {
                null // Missing or inaccessible registry key.
            }
        }
    }.distinct()
}

private val environmentVariable = Regex("%([^%]+)%")

internal fun Map<String, Any>.registryPath(name: String): Path? {
    val value = (entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value as? String)
        ?.trim()?.removeSurrounding("\"")?.takeIf(String::isNotEmpty) ?: return null
    val expanded = environmentVariable.replace(value) { System.getenv(it.groupValues[1]) ?: it.value }
    return try {
        Path.of(expanded).normalize().takeIf(Path::isAbsolute)
    } catch (_: InvalidPathException) {
        null
    }
}

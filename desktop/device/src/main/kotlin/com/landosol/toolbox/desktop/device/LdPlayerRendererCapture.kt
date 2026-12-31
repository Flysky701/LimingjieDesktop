package com.landosol.toolbox.desktop.device

import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.CancellationException
import java.lang.ref.Reference
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal object LdPlayerRendererCapture {
    private const val DLL = "ldopengl64.dll"
    private val orientation = Regex("""SurfaceOrientation:\s*([0-3])""")

    internal interface Screenshots : Library {
        fun CreateScreenShotInstance(index: Int, playerPid: Int): Pointer?
    }

    suspend fun tryOpen(
        serial: String, adb: AdbExecutor, size: Pair<Int, Int>, onEvent: (String) -> Unit,
    ): FastCaptureBackend? {
        if (!MuMuRendererCapture.isSupportedHost()) return null
        val index = LdPlayerDeviceDiscovery.instanceIndex(serial) ?: return null
        fun fallback(reason: String): FastCaptureBackend? {
            onEvent("雷电实例 #$index 原生直读不可用（$reason），继续使用 ADB 截图")
            return null
        }
        try {
            val managers = LdPlayerDeviceDiscovery.candidateManagers(
                AdbLocator.emulatorCommands(), LdPlayerDeviceDiscovery.installDirectories(),
            )
            for (manager in managers) {
                val rows = LdPlayerDeviceDiscovery.listInstances(manager) as? AdbResult.Success ?: continue
                val instance = LdPlayerDeviceDiscovery.runningInstances(rows.text()).singleOrNull { it.index == index } ?: continue
                val pid = instance.playerPid ?: return fallback("实例尚未就绪")
                val player = ProcessHandle.of(pid.toLong()).orElse(null) ?: continue
                val command = player.info().command().orElse(null) ?: return fallback("无法确认雷电进程")
                if (Path.of(command) != manager.resolveSibling("dnplayer.exe")) continue
                val dll = manager.resolveSibling(DLL)
                if (!Files.isRegularFile(dll)) return fallback("未找到 $DLL")
                // The SDK exposes a pointer without a byte count. Use the actual list2 dimensions.
                if (size != (1280 to 720) && size != (1920 to 1080) || size != (instance.width to instance.height)) {
                    return fallback("需要 1280×720 或 1920×1080 横屏")
                }
                val input = adb.shell(serial, listOf("dumpsys", "input"), timeoutMillis = 3_000) as? AdbResult.Success
                val rotation = input?.let { orientation.find(it.text())?.groupValues?.get(1) }
                if (rotation != "0" && rotation != "2") return fallback("无法确认横屏方向")
                val library = Native.load(dll.toString(), Screenshots::class.java)
                onEvent("正在核验雷电原生直读，实例 #$index，按需取帧，最高 8 帧/秒")
                return Session(library, index, player, size.first, size.second, rotation == "2")
            }
            return null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: LinkageError) {
            return fallback("加载 $DLL 失败")
        } catch (error: Exception) {
            return fallback(error.message ?: "初始化失败")
        }
    }

    internal class Session(
        private val library: Screenshots,
        index: Int,
        private val player: ProcessHandle,
        private val width: Int,
        private val height: Int,
        private val rotated: Boolean,
    ) : FastCaptureBackend {
        override val mode = CaptureMode.LdPlayer
        private val bytes = ByteArray(width * height * 3)
        private val handle = library.CreateScreenShotInstance(index, player.pid().toInt())
            ?: throw DeviceOperationException("创建雷电截图实例失败")
        // LDPlayer 9 x64 virtual methods: slot 1 captures a borrowed BGR24 buffer, slot 2 releases this object.
        private val table = handle.getPointer(0)
        private val read = Function.getFunction(table.getPointer(Native.POINTER_SIZE.toLong()))
        private val release = Function.getFunction(table.getPointer(2L * Native.POINTER_SIZE))
        private val args = arrayOf(handle)
        private var closed = false
        private var lastStart = System.nanoTime() - FRAME_INTERVAL

        @Synchronized override fun capture(): DeviceFrame {
            if (closed) throw DeviceOperationException("雷电截图通道已关闭")
            TimeUnit.NANOSECONDS.sleep(FRAME_INTERVAL - (System.nanoTime() - lastStart))
            if (!player.isAlive) throw DeviceOperationException("雷电实例已退出")
            lastStart = System.nanoTime()
            try {
                val source = read.invokePointer(args) ?: throw DeviceOperationException("雷电原生直读未返回画面")
                source.read(0, bytes, 0, bytes.size)
            } catch (error: RuntimeException) {
                throw DeviceOperationException("雷电原生直读失败：${error.message}")
            }
            // Reuse the BGR scratch space only. Recognition may retain the previous frame.
            val pixels = IntArray(width * height)
            var offset = 0
            for (row in 0 until height) {
                var dst = if (rotated) (row + 1) * width - 1 else (height - 1 - row) * width
                val step = if (rotated) -1 else 1
                repeat(width) {
                    val b = bytes[offset++].toInt() and 255
                    val g = bytes[offset++].toInt() and 255
                    val r = bytes[offset++].toInt() and 255
                    pixels[dst] = (255 shl 24) or (r shl 16) or (g shl 8) or b
                    dst += step
                }
            }
            return DeviceFrame(width, height, pixels, System.currentTimeMillis())
        }

        @Synchronized override fun close() {
            if (closed) return
            closed = true
            try {
                release.invokeVoid(args)
            } finally {
                Reference.reachabilityFence(library)
            }
        }
    }

    private const val FRAME_INTERVAL = 1_000_000_000L / 8
}

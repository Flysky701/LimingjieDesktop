package com.landosol.toolbox.desktop.device

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.coroutines.flow.StateFlow
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

const val DEVICE_DISPATCH_SUPPRESSED = "device-dispatch-suppressed"
const val EMULATOR_RESOLUTION_HINT = "请设为 1920 × 1080 或 1280 × 720 横屏。蓝叠请避开默认的 1600 × 900。若画面被裁成 1920 × 1032 或发生偏移，请关闭或隐藏 Android 内部虚拟导航栏。"
const val EMULATOR_ANDROID_HINT = "需要 Android 8.0 或更高版本（API ≥ 26）。若使用蓝叠 Nougat 7，请在多开器中新建 Pie 9 实例，或选择当前版本提供的 Android 11 及以上实例。"

/** Rechecked after device queries, immediately before native input is dispatched. */
class DeviceDispatchPermit(val allowed: () -> Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<DeviceDispatchPermit>
}

enum class AdbFailureKind { AdbMissing, LaunchFailed, Timeout, DeviceOffline, Unauthorized, DeviceNotFound, ServerVersionConflict, ConnectionRefused, NonZeroExit }
sealed interface AdbResult {
    data class Success(val exitCode: Int, val stdout: ByteArray, val stderr: String) : AdbResult {
        fun text(): String = stdout.toString(Charsets.UTF_8).replace("\r\n", "\n")
    }
    data class Failure(val kind: AdbFailureKind, val detail: String) : AdbResult
}
/** All process I/O; shell arguments are escaped individually, binary stdout is never text-normalized. */
interface AdbExecutor : AutoCloseable {
    val executable: String
    suspend fun execute(arguments: List<String>, serial: String? = null, timeoutMillis: Long = 10_000, screenshot: Boolean = false): AdbResult
    suspend fun shell(serial: String, arguments: List<String>, timeoutMillis: Long = 10_000): AdbResult
}
@Serializable
data class AdbLocation(val path: String, val source: String, val version: String)
@Serializable
data class DeviceDescriptor(val serial: String, val label: String, val state: String, val aliases: Set<String> = setOf(serial), val bootId: String? = null)
data class DeviceFrame(val width: Int, val height: Int, val pixels: IntArray, val timestampMillis: Long)
@Serializable
enum class CaptureMode {
    Raw, Png, MuMu, LdPlayer;

    val isRenderer: Boolean get() = this == MuMu || this == LdPlayer
    internal val label: String get() = if (this == LdPlayer) "雷电" else name
}
enum class TouchMode { MaaTouch, Compatibility }
@Serializable
data class CaptureTiming(val mode: CaptureMode, val p50Millis: Long, val p95Millis: Long)
@Serializable
data class InstalledPackage(val name: String, val versionName: String, val versionCode: Long, val certificateMd5: String, val lastUpdateTime: String)
@Serializable
data class DeviceIdentity(
    val deviceKey: String, val brand: String, val model: String, val release: String, val sdkInt: Int,
    val supportedAbis: List<String>, val androidId: String, val displayWidth: Int, val displayHeight: Int,
    val packages: Map<String, InstalledPackage>, val capturedAtMillis: Long,
)
@Serializable
data class DeviceReady(val serial: String, val label: String, val width: Int, val height: Int, val timing: List<CaptureTiming>, val selectedMode: CaptureMode, val touchReady: Boolean, val awake: Boolean, val identity: DeviceIdentity)
@Serializable
sealed interface DeviceConnectionState {
    @Serializable
    @SerialName("Disconnected")
    data object Disconnected : DeviceConnectionState
    @Serializable
    @SerialName("Connecting")
    data class Connecting(val serial: String) : DeviceConnectionState
    @Serializable
    @SerialName("Verifying")
    data class Verifying(val serial: String, val detail: String) : DeviceConnectionState
    @Serializable
    @SerialName("Ready")
    data class Ready(val device: DeviceReady) : DeviceConnectionState
    @Serializable
    @SerialName("Lost")
    data class Lost(val reason: String) : DeviceConnectionState
    @Serializable
    @SerialName("Reconnecting")
    data class Reconnecting(val attempt: Int) : DeviceConnectionState
    @Serializable
    @SerialName("Failed")
    data class Failed(val reason: String) : DeviceConnectionState
}
sealed interface TouchResult { data object Completed : TouchResult; data class Rejected(val reason: String) : TouchResult }
data class UiBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)
data class UiNode(val packageName: String, val text: String?, val description: String?, val clickable: Boolean, val bounds: UiBounds, val children: List<UiNode>)
/** Single device owner. Lost is observable before reconnect and never restarts the application task. */
interface DeviceService : AutoCloseable {
    val state: StateFlow<DeviceConnectionState>
    val foregroundPackage: String?
    /** Explains emulator discovery or transport issues, even when other devices are available. */
    val discoveryNotice: String? get() = null
    suspend fun discover(): List<DeviceDescriptor>
    /** Resolve a user-selected address without installing touch or sending game input. */
    suspend fun resolveDevice(serial: String): DeviceDescriptor =
        discover().firstOrNull { serial in it.aliases && it.bootId != null }
            ?: throw DeviceOperationException("无法确认设备启动身份，请刷新设备或重新连接")
    suspend fun connect(serial: String, touchMode: TouchMode = TouchMode.MaaTouch)
    suspend fun disconnect()
    suspend fun capture(): DeviceFrame
    suspend fun queryForeground(): String?
    suspend fun tap(x: Float, y: Float, expectedPackage: String): TouchResult
    suspend fun swipe(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMillis: Long, holdMillis: Long, expectedPackage: String): TouchResult
    suspend fun back(expectedPackage: String): TouchResult
    suspend fun home(): Boolean
    suspend fun launch(packageName: String): Boolean
    /** Android package and package:child processes; query failure must not mean absent. */
    suspend fun isPackageRunning(packageName: String): Boolean = error("当前设备服务不支持进程检查")
    suspend fun forceStop(packageName: String): Boolean
    suspend fun uiTree(): List<UiNode>
}

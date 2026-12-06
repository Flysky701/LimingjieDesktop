package com.landosol.toolbox.desktop.app.ux

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.landosol.toolbox.AppVersion
import com.landosol.toolbox.account.AccountListItem
import com.landosol.toolbox.desktop.app.adapters.device.VisualResolutionStatus
import com.landosol.toolbox.desktop.app.adapters.storage.*
import com.landosol.toolbox.desktop.app.control.*
import com.landosol.toolbox.desktop.app.ui.*
import com.landosol.toolbox.desktop.app.ui.theme.DesktopTheme
import com.landosol.toolbox.desktop.device.*
import com.landosol.toolbox.desktop.ocr.OcrEngineStatus
import com.landosol.toolbox.desktop.platform.DesktopSettings
import com.landosol.toolbox.desktop.platform.PreferredTouchMode
import com.landosol.toolbox.labyrinth.LabyrinthUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class RunReadinessUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun sharedConfirmationWritesToItsOwnerAndDoesNotClaimReadyUntilConfirmed() {
        val worker = ReadinessPort(runtime = true)
        val host = ReadinessPort(runtime = false)
        val runtime = ControlSessionUi(worker)
        val global = ControlSessionUi(host)
        var busy by mutableStateOf(false)
        var destination: Page? = null
        var showSettings by mutableStateOf(false)
        try {
            compose.setContent {
                DesktopTheme(DesktopPreferences()) {
                    if (showSettings) {
                        SettingsPage(global, {}, {}, shared = true)
                    } else {
                        RunReadiness(runtime, worker.console.copy(busy = busy), DesktopTask.BATCH, true, { destination = it }, global)
                    }
                }
            }
            compose.onNodeWithText("待确认游戏设置").assertIsDisplayed()
            compose.onNodeWithText("准备完成").assertDoesNotExist()
            compose.onNodeWithContentDescription("确认已关闭角色加入动画").assertIsOff()
            compose.onNodeWithContentDescription("确认已关闭角色加入动画").performClick()
            compose.waitUntil(5_000) {
                global.settings.state.value.gameSettingsConfirmed &&
                    global.ux.preferences.state.value.animationConfirmedVersion == AppVersion.name &&
                    runtime.ux.preferences.state.value.animationConfirmedVersion == AppVersion.name
            }
            compose.onNodeWithContentDescription("确认已关闭角色加入动画").assertIsOn()
            compose.onNodeWithText("准备完成").assertIsDisplayed()
            compose.onNodeWithText("操作未完成", substring = true).assertDoesNotExist()
            assertEquals(listOf(ControlOps.SETTINGS_PATCH, ControlOps.PREFS_PATCH), host.requests.toList())
            assertEquals(listOf(ControlOps.PREFS_PATCH), worker.requests.toList())
            assertFalse(runtime.settings.state.value.gameSettingsConfirmed) // A stale worker snapshot must not undo confirmation.
            compose.onNodeWithText("展开检查项").performClick()
            compose.onNodeWithText("已就绪 · 202611250001").assertIsDisplayed()
            compose.onNodeWithText("未下载 · 前往设置").assertDoesNotExist()
            compose.onNodeWithText("打开设置").performClick()
            compose.runOnIdle { assertEquals(Page.Settings, destination); busy = true }
            compose.onNodeWithContentDescription("确认已关闭角色加入动画").assertIsNotEnabled()

            // SettingsPage on global immediately reflects the confirmation made in managed RunReadiness.
            compose.runOnIdle { showSettings = true }
            compose.onNodeWithText("运行环境").performClick()
            compose.onNodeWithContentDescription("设置页确认已关闭角色加入动画").assertIsOn()
        } finally { compose.runOnIdle { runtime.close(); global.close() } }
    }

    @Test fun settingsAnimationConfirmationSyncsVersionAndUnblocksRunReadiness() {
        val worker = ReadinessPort(runtime = true)
        val host = ReadinessPort(runtime = false)
        val runtime = ControlSessionUi(worker)
        val global = ControlSessionUi(host)
        var showSettings by mutableStateOf(true)
        try {
            compose.setContent {
                DesktopTheme(DesktopPreferences()) {
                    if (showSettings) {
                        SettingsPage(global, {}, {}, shared = true)
                    } else {
                        RunReadiness(runtime, worker.console, DesktopTask.BATCH, true, {}, global)
                    }
                }
            }
            compose.onNodeWithText("运行环境").performClick()
            compose.onNodeWithContentDescription("设置页确认已关闭角色加入动画").assertIsOff()
            compose.onNodeWithContentDescription("设置页确认已关闭角色加入动画").performClick()
            compose.waitUntil(5_000) {
                global.settings.state.value.gameSettingsConfirmed &&
                    global.ux.preferences.state.value.animationConfirmedVersion == AppVersion.name
            }
            compose.onNodeWithContentDescription("设置页确认已关闭角色加入动画").assertIsOn()
            assertEquals(listOf(ControlOps.SETTINGS_PATCH, ControlOps.PREFS_PATCH), host.requests.toList())

            compose.runOnIdle { showSettings = false }
            compose.onNodeWithText("准备完成").assertIsDisplayed()
            compose.onNodeWithText("待确认游戏设置").assertDoesNotExist()
        } finally { compose.runOnIdle { runtime.close(); global.close() } }
    }

    @Test fun managedDevicesPageRoutesTouchModePatchToGlobalHost() {
        val worker = ReadinessPort(runtime = true)
        val host = ReadinessPort(runtime = false)
        val runtime = ControlSessionUi(worker)
        val global = ControlSessionUi(host)
        try {
            compose.setContent {
                DesktopTheme(DesktopPreferences()) {
                    DevicesPage(runtime, managed = true, settingsOwner = global)
                }
            }
            compose.onNodeWithText("兼容模式").performClick()
            compose.waitUntil(5_000) {
                global.settings.state.value.touchMode == PreferredTouchMode.COMPATIBILITY
            }
            assertEquals(listOf(ControlOps.SETTINGS_PATCH), host.requests.toList())
            assertTrue("worker must never receive SETTINGS_PATCH", worker.requests.isEmpty())
            compose.onNodeWithText("请在全局", substring = true).assertDoesNotExist()
        } finally { compose.runOnIdle { runtime.close(); global.close() } }
    }

    @Test fun sharedSettingsStopCaptureDisablesWithoutWorkerAndRoutesToActiveWorker() {
        val worker = ReadinessPort(runtime = true)
        val host = ReadinessPort(runtime = false)
        val runtime = ControlSessionUi(worker)
        val global = ControlSessionUi(host)
        var captureTarget by mutableStateOf<ControlSessionUi?>(null)
        try {
            compose.setContent {
                DesktopTheme(DesktopPreferences()) {
                    SettingsPage(global, {}, {}, shared = true, captureTarget = captureTarget)
                }
            }
            compose.onNodeWithText("数据库与本地数据").performClick()
            compose.onNodeWithText("停止截图").assertIsNotEnabled()
            assertFalse(ControlOps.CAPTURE_STOP in host.requests)

            compose.runOnIdle { captureTarget = runtime }
            compose.onNodeWithText("停止截图").assertIsEnabled()
            compose.onNodeWithText("停止截图").performClick()
            compose.waitUntil(5_000) { ControlOps.CAPTURE_STOP in worker.requests }
            assertFalse(ControlOps.CAPTURE_STOP in host.requests)
        } finally { compose.runOnIdle { runtime.close(); global.close() } }
    }

    @Test fun rerollDialogShowsStrictProbabilityScreeningDisabledUntilTargetScorePositive() {
        val host = ReadinessPort(runtime = false)
        val global = ControlSessionUi(host)
        try {
            compose.setContent {
                DesktopTheme(DesktopPreferences()) {
                    DesktopRerollSettingsDialog(global, host.console.task, busy = false, onClose = {})
                }
            }
            val strictCheckbox = hasClickAction() and isToggleable() and hasAnySibling(hasText("严格概率筛图", substring = true))
            compose.onNodeWithText("严格概率筛图", substring = true).performScrollTo().assertIsDisplayed()
            compose.onNode(strictCheckbox).assertIsNotEnabled()

            compose.onNodeWithText("0（关闭），如 50000").performScrollTo().performTextInput("50000")
            compose.onNode(strictCheckbox).assertIsEnabled()
        } finally { compose.runOnIdle { global.close() } }
    }

    /** Synthetic snapshots only; a runtime rejects shared settings exactly as the real service does. */
    private class ReadinessPort(private val runtime: Boolean) : ControlSessionPort {
        override val instanceId = if (runtime) "runtime" else "global"
        override val workerRunId = instanceId
        val console = RunConsoleState(
            task = LabyrinthUiState(selectedAccount = AccountListItem(1, "示例账号", "测试服", null, true), settingsReady = true),
            device = DeviceConnectionState.Ready(DeviceReady("fixture", "示例模拟器", 1920, 1080, emptyList(), CaptureMode.Raw, true, true,
                DeviceIdentity("fixture", "fixture", "示例模拟器", "12", 31, emptyList(), "fixture", 1920, 1080, emptyMap(), 1))),
        )
        override val snapshots = MutableStateFlow(buildJsonObject {
            put("console", ControlModelCodec.encode(console))
            put("settings", ControlModelCodec.encode(DesktopSettings(wizardCompleted = true)))
            put("preferences", ControlModelCodec.encode(DesktopPreferences()))
            put("resolution", ControlModelCodec.encode(VisualResolutionStatus(1920, 1080, "画面尺寸正确")))
            put("ocr", ControlModelCodec.encode(OcrEngineStatus.Ready))
            put("credentials", ControlModelCodec.encode(mapOf(1L to true)))
            put("database", if (runtime) "未下载 · 前往设置" else "已就绪 · 202611250001")
            put("foreground", "com.bilibili.priconne")
        })
        override val connection = MutableStateFlow(WorkerConnectionStatus.CONNECTED)
        override val error = MutableStateFlow<String?>(null)
        val requests = CopyOnWriteArrayList<String>()
        override suspend fun request(op: String, args: JsonObject): JsonObject {
            requests += op
            when (op) {
                ControlOps.SETTINGS_PATCH -> {
                    check(!runtime) { "请在全局账号、策略或设置页修改共享数据" }
                    val previous = ControlModelCodec.decode<DesktopSettings>(snapshots.value.getValue("settings"))
                    val updated = previous.copy(
                        gameSettingsConfirmed = args["gameSettingsConfirmed"]?.jsonPrimitive?.booleanOrNull ?: previous.gameSettingsConfirmed,
                        touchMode = args["touchMode"]?.jsonPrimitive?.contentOrNull?.let(PreferredTouchMode::valueOf) ?: previous.touchMode,
                    )
                    snapshots.value = JsonObject(snapshots.value + ("settings" to ControlModelCodec.encode(updated)))
                }
                ControlOps.PREFS_PATCH -> {
                    val previous = ControlModelCodec.decode<DesktopPreferences>(snapshots.value.getValue("preferences"))
                    snapshots.value = JsonObject(snapshots.value + ("preferences" to ControlModelCodec.encode(previous.copy(animationConfirmedVersion = args.getValue("animationConfirmedVersion").jsonPrimitive.content))))
                }
                ControlOps.CAPTURE_STOP -> {
                    check(runtime) { "全局数据服务不执行设备任务，请使用对应设备的运行页" }
                }
            }
            return JsonObject(emptyMap())
        }
        override fun setSelected(selected: Boolean) = Unit
        override suspend fun shutdown() = Unit
    }
}

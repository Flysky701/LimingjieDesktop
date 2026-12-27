package com.landosol.toolbox.desktop.device

import com.landosol.toolbox.desktop.platform.UserResourceLeases

import kotlinx.coroutines.*
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class AdbDeviceServiceTest {
    @get:Rule val directory = TemporaryFolder()
    private class RecordingTouch : TouchConnection {
        override val header = MaaTouchHeader(10, 1920, 1080, 255, 123)
        override var alive = true
        val gestures = CopyOnWriteArrayList<String>()
        var beforeGuardedSend: () -> Unit = {}
        override suspend fun send(commands: String, durationMillis: Long) { gestures += commands }
        override suspend fun sendGuarded(commands: String, durationMillis: Long, permit: () -> Boolean): Boolean {
            beforeGuardedSend()
            return super.sendGuarded(commands, durationMillis, permit)
        }
        override fun close() { alive = false }
    }
    private fun service(fake: FakeAdb, touch: RecordingTouch = RecordingTouch(), events: MutableList<String> = CopyOnWriteArrayList(), lost: MutableList<String> = CopyOnWriteArrayList()) =
        AdbDeviceService(fake, directory.root.toPath(), emptySet(), events::add, lost::add, TouchConnectionFactory { _, _, _ -> touch }, UserResourceLeases(directory.root.toPath().resolve("user-runtime")))

    private fun TestScope.virtualService(
        fake: FakeAdb,
        touch: RecordingTouch = RecordingTouch(),
        events: MutableList<String> = CopyOnWriteArrayList(),
        lost: MutableList<String> = CopyOnWriteArrayList(),
    ) = virtualAdbDeviceService(
        fake, directory.root.toPath(), TouchConnectionFactory { _, _, _ -> touch },
        UserResourceLeases(directory.root.toPath().resolve("user-runtime")), events::add, lost::add,
    )

    @Test fun duplicateConnectionKeepsSessionAndDoesNotBenchmarkOrNotifyLostAgain() = runBlocking {
        val adb = FakeAdb(); val lost = CopyOnWriteArrayList<String>(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        adb.handler = { call ->
            if (call.arguments == listOf("getprop", "sys.boot_completed")) { entered.complete(Unit); release.await() }
            adb.default(call)
        }
        service(adb, lost = lost).use { device ->
            val first = launch { device.connect("127.0.0.1:5555") }
            entered.await()
            val second = launch { device.connect("127.0.0.1:5555") }
            release.complete(Unit); joinAll(first, second)
            val captures = adb.calls.count { it.screenshot }
            device.connect("127.0.0.1:5555")
            assertEquals(captures, adb.calls.count { it.screenshot })
            assertEquals(1, adb.calls.count { it.arguments == listOf("getprop", "sys.boot_completed") })
            assertTrue(lost.isEmpty())
            assertFalse(adb.calls.any { it.arguments.firstOrNull() == "connect" }) // Already registered transport.
        }
    }

    @Test fun discoveryMergesBlankSerialAliasesFiltersOfflineAndKeepsConnectedEndpoint() = runBlocking {
        val adb = FakeAdb()
        adb.handler = { call -> when (call.arguments) {
            listOf("devices", "-l") -> FakeAdb.success("List of devices attached\n127.0.0.1:16416 offline model:Old\n127.0.0.1:16480 device model:Fixture\n127.0.0.1:7555 device model:Fixture")
            listOf("getprop", "ro.serialno") -> FakeAdb.success("")
            else -> adb.default(call)
        } }
        service(adb).use { device ->
            assertEquals(listOf("127.0.0.1:16480"), device.discover().map { it.serial })
            device.connect("127.0.0.1:7555", TouchMode.Compatibility)
            val ready = device.state.value
            repeat(2) {
                val devices = device.discover()
                assertEquals(listOf("127.0.0.1:7555"), devices.map { it.serial })
                assertEquals(setOf("127.0.0.1:16480", "127.0.0.1:7555"), devices.single().aliases)
            }
            assertEquals(ready, device.state.value)
            assertFalse(adb.calls.any { it.arguments.firstOrNull() in setOf("connect", "disconnect", "kill-server") })
            assertFalse(adb.calls.any { it.serial == "127.0.0.1:16416" })
        }
    }

    @Test fun offlineTransportIsDiagnosedWithoutBecomingUsableAndClearsOnNextDiscovery() = runBlocking {
        val adb = FakeAdb()
        val endpoint = "127.0.0.1:16384"
        var state = "offline"
        adb.handler = { call ->
            if (call.arguments == listOf("devices", "-l")) FakeAdb.success("$endpoint $state model:MuMu")
            else adb.default(call)
        }
        service(adb).use { device ->
            assertTrue(device.discover().isEmpty())
            assertTrue(device.discoveryNotice.orEmpty().contains("$endpoint（offline）"))
            assertFalse(adb.calls.any { it.serial == endpoint })
            state = "device"
            assertEquals(endpoint, device.discover().single().serial)
            assertNull(device.discoveryNotice)
        }
    }

    @Test fun differentBootsWithSameModelAndSerialAreNotMergedAndMissingIdentityIsConservative() = runBlocking {
        val adb = FakeAdb(); var readable = true
        adb.handler = { call -> when (call.arguments) {
            listOf("devices", "-l") -> FakeAdb.success("List of devices attached\nfirst device model:Clone\nsecond device model:Clone")
            listOf("cat", "/proc/sys/kernel/random/boot_id") -> if (!readable) AdbResult.Failure(AdbFailureKind.NonZeroExit, "denied")
                else FakeAdb.success(if (call.serial == "first") "10000000-1111-2222-3333-444444444444" else "20000000-1111-2222-3333-444444444444")
            else -> adb.default(call)
        } }
        service(adb).use { device ->
            assertEquals(listOf("first", "second"), device.discover().map { it.serial })
            readable = false
            assertEquals(listOf("first", "second"), device.discover().map { it.serial })
        }
    }

    @Test fun liveForegroundOverridesCacheAndUnknownRejectsTouch() = runBlocking {
        val adb = FakeAdb(); val touch = RecordingTouch()
        service(adb, touch).use { device ->
            device.connect("fixture")
            assertTrue(device.state.value is DeviceConnectionState.Ready)
            assertEquals(FakeAdb.GAME, device.queryForeground())
            adb.window = "mCurrentFocus=null\nmFocusedApp=null"
            assertEquals(TouchResult.Rejected("游戏不在前台"), device.tap(1f, 2f, FakeAdb.GAME))
            assertTrue(touch.gestures.isEmpty())
            adb.window = "mCurrentFocus=Window{123 u0 ${FakeAdb.GAME}/.MainActivity}"
            assertEquals(TouchResult.Completed, device.tap(1f, 2f, FakeAdb.GAME))
            assertEquals(listOf(MaaTouchProtocol.tap(1f, 2f)), touch.gestures)
            assertEquals(TouchResult.Rejected("动作坐标无效"), device.tap(Float.NaN, 2f, FakeAdb.GAME))
            assertEquals(TouchResult.Rejected("动作坐标无效"), device.tap(-1f, 2f, FakeAdb.GAME))
            for (duration in listOf(0L, 5001L)) assertEquals(TouchResult.Rejected("滑动时长超出范围"), device.swipe(0f, 0f, 1f, 1f, duration, 0, FakeAdb.GAME))
            assertEquals(TouchResult.Completed, device.tap(2000f, 1100f, FakeAdb.GAME)) // Preserve upstream out-of-screen pass-through.
            assertEquals(TouchResult.Rejected("滑动时长超出范围"), device.swipe(0f, 0f, 1f, 1f, 1, Long.MAX_VALUE, FakeAdb.GAME))
            device.capture()
            assertEquals(TouchResult.Rejected("触控坐标系与截图尺寸不一致"), device.back(FakeAdb.GAME))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun filteredAndCombinedGuardsFallBackToOneFullWindowDump() = runBlocking {
        val fixture = FakeAdb()
        val bootCommand = listOf("cat", "/proc/sys/kernel/random/boot_id")
        val boot = fixture.default(FakeAdb.Call(bootCommand, "fixture", true, 3000, false)).let {
            (it as AdbResult.Success).text()
        }
        val dispatcher = StandardTestDispatcher()
        val calls = CopyOnWriteArrayList<String>()
        val events = CopyOnWriteArrayList<String>()
        val windowOk = "__LIMINGJIE_WINDOW_OK__"
        val warning = "warning: private title"
        fun completedWindow(window: String) = "$window\n$windowOk\n"
        var filtered: AdbResult = FakeAdb.success("$windowOk\n")
        var combinedWindow = "$windowOk\n"
        var combinedBoot = boot
        var combinedExitCode = 0
        var elapsedNanos = 0L
        val adb = ProcessAdbExecutor("fixture", AdbProcessFactory { command ->
            val args = command.drop(if (command.getOrNull(1) == "-s") 3 else 1)
            val shell = args.firstOrNull() == "shell"
            val remote = args.getOrNull(1).orEmpty()
            val result = when {
                args == listOf("shell", AdbDeviceService.COMBINED_ACTION_GUARD_COMMAND) -> {
                    calls += "combined"
                    val output = "$combinedBoot\n${AdbDeviceService.COMBINED_GUARD_MARKER}\n$combinedWindow"
                    AdbResult.Success(combinedExitCode, output.replace("\n", "\r\n").toByteArray(), warning)
                }
                args == listOf("shell", AdbDeviceService.FOREGROUND_FILTER_COMMAND) -> {
                    calls += "filtered"
                    filtered
                }
                shell && remote == "'dumpsys' 'window'" -> {
                    calls += "full"
                    FakeAdb.success(fixture.window).copy(stderr = warning)
                }
                shell && remote.startsWith("'input'") -> {
                    calls += "input"
                    FakeAdb.success("")
                }
                else -> {
                    val original = if (shell) remote.split(" ").map { it.trim('\'') } else args
                    fixture.default(FakeAdb.Call(original, "fixture", shell, 3000, args.firstOrNull() == "exec-out"))
                }
            }
            object : Process() {
                override fun getInputStream() = ((result as? AdbResult.Success)?.stdout ?: byteArrayOf()).inputStream()
                override fun getErrorStream() = when (result) {
                    is AdbResult.Failure -> result.detail
                    is AdbResult.Success -> result.stderr
                }.byteInputStream()
                override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
                override fun exitValue() = (result as? AdbResult.Success)?.exitCode ?: 1
                override fun waitFor() = exitValue()
                override fun destroy() = Unit
            }
        })
        val root = directory.root.toPath()
        AdbDeviceService(
            adb, root, emptySet(), events::add, {}, TouchConnectionFactory { _, _, _ -> RecordingTouch() },
            UserResourceLeases(root.resolve("user-runtime")), expectedBootId = null,
            verifiedPackageCache = root.resolve("verified-packages"), backgroundDispatcher = dispatcher,
            clockNanos = { System.nanoTime() + elapsedNanos },
        ).use { device ->
            try {
                device.connect("fixture", TouchMode.Compatibility)
                assertTrue(device.state.value is DeviceConnectionState.Ready)
                assertEquals(FakeAdb.GAME, device.queryForeground())
                assertEquals(listOf("filtered", "full"), calls.toList())
                assertTrue(events.last().contains("filtered=MissingFields"))
                calls.clear()
                filtered = AdbResult.Failure(AdbFailureKind.NonZeroExit, "private title")
                assertEquals(FakeAdb.GAME, device.queryForeground())
                assertEquals(listOf("filtered", "full"), calls.toList())
                calls.clear()

                assertEquals(TouchResult.Completed, device.tap(1f, 2f, FakeAdb.GAME))
                assertEquals(listOf("combined", "full", "input"), calls.toList())
                calls.clear()
                fixture.window = "mCurrentFocus=null\nmFocusedApp=null"
                assertEquals(TouchResult.Rejected("游戏不在前台"), device.tap(1f, 2f, FakeAdb.GAME))
                assertEquals(listOf("combined", "full"), calls.toList())
                calls.clear()
                combinedWindow = completedWindow("mCurrentFocus=Window{abc u0 StatusBar}")
                fixture.window = "mCurrentFocus=Window{abc u0 ${FakeAdb.GAME}/.Main}"
                assertEquals(TouchResult.Rejected("游戏不在前台"), device.tap(1f, 2f, FakeAdb.GAME))
                assertEquals(listOf("combined"), calls.toList())
                calls.clear()

                val windowDumpPrefix = """
                    WINDOW MANAGER LAST ANR (dumpsys window lastanr)
                    Last ANR continued
                    WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)
                      Display: mDisplayId=0 rootTasks=4
                      mCurrentFocus=null
                      mFocusedApp=ActivityRecord{old u0 com.android.launcher/.Home t1}
                    WINDOW MANAGER POLICY STATE (dumpsys window policy)
                    WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)
                      Display: mDisplayId=0 rootTasks=5
                """.trimIndent()
                val gameFocus = "mCurrentFocus=Window{live u0 ${FakeAdb.GAME}/.Main}"
                val gameApp = "mFocusedApp=ActivityRecord{live u0 ${FakeAdb.GAME}/.Main t2}"
                combinedWindow = completedWindow("$windowDumpPrefix\n$gameFocus\n$gameApp")
                filtered = FakeAdb.success(combinedWindow.replace("\n", "\r\n") + "\r\n").copy(stderr = warning)
                assertEquals(FakeAdb.GAME, device.queryForeground())
                assertEquals(listOf("filtered"), calls.toList())
                calls.clear()
                assertEquals(TouchResult.Completed, device.tap(1f, 2f, FakeAdb.GAME))
                assertEquals(listOf("combined", "input"), calls.toList())
                calls.clear()

                val foreignWindows = listOf(
                    "mCurrentFocus=Window{live u0 com.android.settings/.Settings}\n" +
                        "mFocusedApp=ActivityRecord{live u0 com.android.settings/.Settings t3}",
                    "mCurrentFocus=Window{live u0 com.example.overlay/.Dialog}\n$gameApp",
                    "mCurrentFocus=Window{live u0 com.android.inputmethod.latin/.LatinIME}\n$gameApp",
                    "$gameFocus\nmCurrentFocus=Window{other u0 com.example.overlay/.Dialog}\n$gameApp",
                )
                for (liveFocus in foreignWindows) {
                    combinedWindow = completedWindow("$windowDumpPrefix\n$liveFocus")
                    assertEquals(TouchResult.Rejected("游戏不在前台"), device.tap(1f, 2f, FakeAdb.GAME))
                    assertEquals(listOf("combined"), calls.toList())
                    calls.clear()
                }

                combinedWindow = completedWindow("""
                    mFocusedDisplayId=1
                    Display #0
                      mCurrentFocus=Window{abc u0 ${FakeAdb.GAME}/.Main}
                    Display #1
                      mCurrentFocus=Window{def u0 com.android.launcher/.Home}
                """.trimIndent())
                assertEquals(TouchResult.Rejected("游戏不在前台"), device.tap(1f, 2f, "com.android.launcher"))
                assertEquals(listOf("combined"), calls.toList())
                calls.clear()

                fixture.window = "mCurrentFocus=null\nmFocusedApp=null"
                for (partialWindow in listOf(gameFocus, "$gameFocus $windowOk", "$gameFocus\n$windowOk\n$gameApp")) {
                    filtered = FakeAdb.success(partialWindow)
                    elapsedNanos += 5_000_000_000L
                    assertNull(device.queryForeground())
                    assertEquals(listOf("filtered", "full"), calls.toList())
                    assertTrue(events.last().contains("reason=NoFocus filtered=NonZeroExit"))
                    calls.clear()
                }

                combinedWindow = gameFocus
                elapsedNanos += 5_000_000_000L
                assertEquals(TouchResult.Rejected("游戏不在前台"), device.tap(1f, 2f, FakeAdb.GAME))
                assertEquals(listOf("combined", "full"), calls.toList())
                assertTrue(events.last().contains("reason=NoFocus combined=NonZeroExit"))
                calls.clear()

                val timeoutMarker = "*** SERVICE 'window' DUMP TIMEOUT (10000ms) EXPIRED ***"
                filtered = FakeAdb.success(completedWindow("$gameFocus\n  $timeoutMarker"))
                fixture.window = "$gameFocus\n$timeoutMarker"
                elapsedNanos += 5_000_000_000L
                assertNull(device.queryForeground())
                assertEquals(listOf("filtered", "full"), calls.toList())
                assertTrue(events.last().contains("reason=Timeout filtered=Timeout"))
                calls.clear()

                combinedWindow = completedWindow(gameFocus)
                combinedExitCode = 7
                elapsedNanos += 5_000_000_000L
                assertEquals(TouchResult.Rejected("游戏不在前台"), device.tap(1f, 2f, FakeAdb.GAME))
                assertEquals(listOf("combined", "full"), calls.toList())
                assertTrue(events.last().contains("reason=Timeout combined=NonZeroExit"))
                calls.clear()

                combinedExitCode = 0
                combinedBoot = "99999999-2222-3333-4444-555555555555"
                elapsedNanos += 5_000_000_000L
                assertEquals(TouchResult.Rejected("游戏不在前台"), device.tap(1f, 2f, FakeAdb.GAME))
                assertEquals(listOf("combined", "filtered", "full"), calls.toList())
                assertTrue(events.last().contains("reason=Timeout filtered=Timeout"))
                assertTrue(events.none { "private title" in it || "StatusBar" in it })
            } finally {
                // The monitor is kept off this test's dispatcher until its queued start is cancelled.
                val disconnect = launch(start = CoroutineStart.UNDISPATCHED) { device.disconnect() }
                dispatcher.scheduler.runCurrent()
                disconnect.join()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun foregroundTransportFailureLeavesRecentCacheWithoutRenewingIt() = runTest {
        val adb = FakeAdb()
        val events = CopyOnWriteArrayList<String>()
        virtualService(adb, events = events).useWithVirtualTime { device ->
            device.connect("fixture")
            testScheduler.runCurrent()
            assertEquals(FakeAdb.GAME, device.foregroundPackage)
            adb.handler = { call ->
                if (call.arguments == listOf("dumpsys", "window")) AdbResult.Failure(AdbFailureKind.Timeout, "private title")
                else adb.default(call)
            }
            assertNull(device.queryForeground())
            assertEquals(FakeAdb.GAME, device.foregroundPackage)
            testScheduler.advanceTimeBy(2_501)
            assertNull(device.foregroundPackage)
            assertEquals(1, events.count { "reason=Timeout" in it })
            assertTrue(events.none { "private title" in it })
        }
    }
    @Test fun staleActionIsSuppressedAfterForegroundQueryForBothInputBackends() = runBlocking {
        for (mode in TouchMode.entries) {
            val adb = FakeAdb(); val touch = RecordingTouch()
            service(adb, touch).use { device ->
                device.connect("fixture", mode)
                var permitted = true
                adb.calls.clear()
                adb.handler = { call ->
                    if (call.arguments == listOf("dumpsys", "window")) permitted = false
                    adb.default(call)
                }
                val result = withContext(DeviceDispatchPermit { permitted }) { device.tap(10f, 20f, FakeAdb.GAME) }
                assertEquals(TouchResult.Rejected(DEVICE_DISPATCH_SUPPRESSED), result)
                assertTrue(touch.gestures.isEmpty())
                assertFalse(adb.calls.any { it.arguments.firstOrNull() == "input" })
            }
        }
    }
    @Test fun nativeWriterSuppressionReturnsRejectedWithoutSendingInput() = runBlocking {
        val adb = FakeAdb(); val touch = RecordingTouch()
        service(adb, touch).use { device ->
            device.connect("fixture")
            var permitted = true
            touch.beforeGuardedSend = { permitted = false }
            val result = withContext(DeviceDispatchPermit { permitted }) { device.tap(10f, 20f, FakeAdb.GAME) }
            assertEquals(TouchResult.Rejected(DEVICE_DISPATCH_SUPPRESSED), result)
            assertTrue(touch.gestures.isEmpty())
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun lateForegroundReplyCannotReplaceANewerObservation() = runTest {
        val adb = FakeAdb()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val gameWindow = adb.window
        val launcher = "com.android.launcher"
        virtualService(adb).useWithVirtualTime { device ->
            device.connect("fixture")
            testScheduler.runCurrent()
            adb.handler = { call ->
                if (call.arguments == listOf("dumpsys", "window") && entered.complete(Unit)) {
                    release.await()
                    FakeAdb.success(gameWindow)
                } else adb.default(call)
            }
            val older = async { device.queryForeground() }
            try {
                entered.await()
                adb.window = "mCurrentFocus=Window{abc u0 $launcher/.Home}"
                assertEquals(launcher, device.queryForeground())
                release.complete(Unit)
                assertNull(older.await())
                assertEquals(launcher, device.foregroundPackage)
            } finally {
                release.complete(Unit)
                older.cancelAndJoin()
            }
        }
    }

    @Test fun fiveFailedCapturesNotifyLostBeforeReconnectAndNeverResumeTasks() = runBlocking {
        val adb = FakeAdb(); val lost = CopyOnWriteArrayList<String>()
        service(adb, lost = lost).use { device ->
            device.connect("fixture"); adb.failCapture = true
            repeat(5) { try { device.capture(); fail("failure expected") } catch (_: DeviceOperationException) { } }
            assertTrue(device.state.value is DeviceConnectionState.Lost)
            assertEquals(1, lost.size)
            assertNull(device.foregroundPackage)
            device.disconnect()
            assertEquals(DeviceConnectionState.Disconnected, device.state.value)
        }
    }

    @Test fun doubleAdbTimeoutRechecksBootAndRetriesPrimaryOnceWithInputPaused() = runBlocking {
        val adb = FakeAdb()
        val touch = RecordingTouch()
        val lost = CopyOnWriteArrayList<String>()
        service(adb, touch, lost = lost).use { device ->
            device.connect("fixture")
            val attempts = AtomicInteger()
            val pending = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            adb.calls.clear()
            adb.handler = { call ->
                if (!call.screenshot) adb.default(call)
                else if (attempts.incrementAndGet() <= 2) AdbResult.Failure(AdbFailureKind.Timeout, "timeout")
                else {
                    pending.complete(Unit)
                    release.await()
                    adb.default(call)
                }
            }
            val capture = async { device.capture() }
            try {
                withTimeout(3000) { pending.await() }
                assertTrue(withTimeout(1000) { device.tap(1f, 1f, FakeAdb.GAME) } is TouchResult.Rejected)
            } finally { release.complete(Unit) }
            assertEquals(2, capture.await().width)
            val calls = adb.calls.toList()
            val shots = calls.indices.filter { calls[it].screenshot }
            assertEquals(3, shots.size)
            assertNotEquals(calls[shots[0]].arguments, calls[shots[1]].arguments)
            assertEquals(calls[shots[0]].arguments, calls[shots[2]].arguments)
            val boot = listOf("cat", "/proc/sys/kernel/random/boot_id")
            assertTrue(calls.subList(shots[1] + 1, shots[2]).any { it.arguments == boot })
            assertTrue(calls.drop(shots[2] + 1).any { it.arguments == boot })
            assertTrue(lost.isEmpty())
            assertTrue(touch.gestures.isEmpty())
        }
    }

    @Test fun doubleAdbTimeoutStopsAfterOneFailedFinalCapture() = runBlocking {
        val adb = FakeAdb()
        val lost = CopyOnWriteArrayList<String>()
        service(adb, lost = lost).use { device ->
            device.connect("fixture")
            val attempts = AtomicInteger()
            adb.handler = { call ->
                if (call.screenshot) AdbResult.Failure(AdbFailureKind.Timeout, "timeout ${attempts.incrementAndGet()}")
                else adb.default(call)
            }
            assertTrue(runCatching { device.capture() }.exceptionOrNull() is DeviceOperationException)
            assertEquals(3, attempts.get())
            assertTrue(lost.single().contains("timeout 3"))
        }
    }

    @Test fun changedBootAfterDoubleAdbTimeoutPreventsFinalCapture() = runBlocking {
        val adb = FakeAdb()
        val lost = CopyOnWriteArrayList<String>()
        service(adb, lost = lost).use { device ->
            device.connect("fixture")
            val attempts = AtomicInteger()
            adb.handler = { call -> when {
                call.screenshot -> { attempts.incrementAndGet(); AdbResult.Failure(AdbFailureKind.Timeout, "timeout") }
                call.arguments == listOf("cat", "/proc/sys/kernel/random/boot_id") && attempts.get() == 2 ->
                    FakeAdb.success("20000000-1111-2222-3333-444444444444")
                else -> adb.default(call)
            } }
            assertTrue(runCatching { device.capture() }.exceptionOrNull() is DeviceOperationException)
            assertEquals(2, attempts.get())
            assertTrue(lost.single().contains("启动身份已变化"))
        }
    }

    @Test fun screenshotTimeoutVerifiesBootAndUsesBenchmarkedAlternateWithoutSendingInput() = runBlocking {
        val adb = FakeAdb()
        val events = CopyOnWriteArrayList<String>()
        val lost = CopyOnWriteArrayList<String>()
        val touch = RecordingTouch()
        service(adb, touch, events, lost).use { device ->
            device.connect("fixture")
            val primary = (device.state.value as DeviceConnectionState.Ready).device.selectedMode
            val alternate = (device.state.value as DeviceConnectionState.Ready).device.timing.map { it.mode }.single { it != primary }
            val pending = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            adb.calls.clear()
            adb.handler = { call ->
                if (!call.screenshot) adb.default(call)
                else if (("-p" in call.arguments) == (primary == CaptureMode.Png))
                    AdbResult.Failure(AdbFailureKind.Timeout, "synthetic timeout")
                else {
                    pending.complete(Unit)
                    release.await()
                    adb.default(call)
                }
            }
            val capture = async { device.capture() }
            withTimeout(3000) { pending.await() }
            val calls = adb.calls.toList()
            val probes = calls.subList(calls.indexOfFirst { it.screenshot } + 1, calls.indexOfLast { it.screenshot })
            val state = probes.indexOfFirst { it.arguments == listOf("get-state") && it.serial == "fixture" }
            assertTrue(state >= 0)
            assertTrue(probes.drop(state + 1).any { it.arguments == listOf("cat", "/proc/sys/kernel/random/boot_id") && it.serial == "fixture" })
            try {
                assertTrue(withTimeout(1000) { device.tap(1f, 1f, FakeAdb.GAME) } is TouchResult.Rejected)
            } finally { release.complete(Unit) }
            assertEquals(2, capture.await().width)
            assertEquals(alternate, (device.state.value as DeviceConnectionState.Ready).device.selectedMode)
            device.capture()
            assertEquals(3, adb.calls.count { it.screenshot })
            assertTrue(lost.isEmpty())
            assertTrue(touch.gestures.isEmpty())
            assertTrue(events.any { it.contains("synthetic timeout") && it.contains(primary.name) && it.contains("ms") })
            assertTrue(events.any { it.contains("截图已恢复") && it.contains(alternate.name) })
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun truncatedScreenshotAndTwentySecondOutageRecoverOnTheSameTcpEndpoint() = runTest {
        val adb = FakeAdb()
        val touch = RecordingTouch()
        val events = CopyOnWriteArrayList<String>()
        val lost = CopyOnWriteArrayList<String>()
        val serial = "127.0.0.1:16416"
        val captures = AtomicInteger()
        // Isolate the capture recovery; the monitor's independent probe has its own test.
        adb.handler = { call -> if (call.arguments == listOf("dumpsys", "window")) awaitCancellation() else adb.default(call) }
        virtualService(adb, touch, events, lost).useWithVirtualTime { device ->
            device.connect(serial)
            adb.calls.clear()
            val started = testScheduler.currentTime
            adb.handler = { call -> when {
                call.arguments == listOf("dumpsys", "window") -> awaitCancellation()
                call.screenshot && captures.incrementAndGet() == 1 -> {
                    AdbResult.Failure(AdbFailureKind.ConnectionRefused, "ADB 数据帧不完整")
                }
                call.arguments == listOf("connect", serial) -> {
                    FakeAdb.success("connected to $serial")
                }
                testScheduler.currentTime - started < 20_000 -> AdbResult.Failure(AdbFailureKind.DeviceOffline, "device offline")
                else -> adb.default(call)
            } }
            assertEquals(2, device.capture().width)
            assertEquals(20_000L, testScheduler.currentTime - started)
            val connectCount = adb.calls.count { it.arguments == listOf("connect", serial) }
            assertTrue("expected bounded connect retries, got $connectCount", connectCount in 1..3)
            assertEquals(CaptureMode.Raw, (device.state.value as DeviceConnectionState.Ready).device.selectedMode)
            assertFalse(adb.calls.any { it.arguments == listOf("getprop", "sys.boot_completed") })
            assertTrue(lost.isEmpty() && device.state.value is DeviceConnectionState.Ready)
            assertTrue(touch.gestures.isEmpty())
            assertTrue(events.any { it.contains("已确认原模拟器启动身份") })
        }
    }

    @Test fun alreadyConnectedOfflineTransportTriggersDisconnectAndReconnect() = runTest {
        val adb = FakeAdb()
        val touch = RecordingTouch()
        val lost = CopyOnWriteArrayList<String>()
        val serial = "127.0.0.1:16416"
        val captures = AtomicInteger()
        var disconnected = false
        var reconnected = false
        adb.handler = { call -> if (call.arguments == listOf("dumpsys", "window")) awaitCancellation() else adb.default(call) }
        virtualService(adb, touch, lost = lost).useWithVirtualTime { device ->
            device.connect(serial)
            adb.calls.clear()
            adb.handler = { call -> when {
                call.arguments == listOf("dumpsys", "window") -> awaitCancellation()
                call.screenshot && captures.incrementAndGet() == 1 ->
                    AdbResult.Failure(AdbFailureKind.ConnectionRefused, "ADB 数据帧不完整")
                call.arguments == listOf("disconnect", serial) -> {
                    disconnected = true
                    FakeAdb.success("disconnected $serial")
                }
                call.arguments == listOf("connect", serial) -> {
                    if (!disconnected) FakeAdb.success("already connected to $serial")
                    else {
                        reconnected = true
                        FakeAdb.success("connected to $serial")
                    }
                }
                !reconnected -> FakeAdb.success("offline")
                else -> adb.default(call)
            } }
            assertEquals(2, device.capture().width)
            assertTrue(adb.calls.any { it.arguments == listOf("disconnect", serial) })
            assertTrue(lost.isEmpty() && device.state.value is DeviceConnectionState.Ready)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun failedConnectDuringRecoveryRetriesAndRecovers() = runTest {
        val adb = FakeAdb()
        val touch = RecordingTouch()
        val lost = CopyOnWriteArrayList<String>()
        val serial = "127.0.0.1:16480"
        val captures = AtomicInteger()
        var connectCalls = 0
        var reconnected = false
        adb.handler = { call -> if (call.arguments == listOf("dumpsys", "window")) awaitCancellation() else adb.default(call) }
        virtualService(adb, touch, lost = lost).useWithVirtualTime { device ->
            device.connect(serial)
            adb.calls.clear()
            val started = testScheduler.currentTime
            adb.handler = { call -> when {
                call.arguments == listOf("dumpsys", "window") -> awaitCancellation()
                call.screenshot && captures.incrementAndGet() == 1 ->
                    AdbResult.Failure(AdbFailureKind.DeviceNotFound, "device '$serial' not found")
                call.arguments == listOf("connect", serial) -> {
                    if (++connectCalls == 1) AdbResult.Failure(AdbFailureKind.ConnectionRefused, "cannot connect to $serial")
                    else {
                        reconnected = true
                        FakeAdb.success("connected to $serial")
                    }
                }
                !reconnected -> AdbResult.Failure(AdbFailureKind.DeviceNotFound, "device '$serial' not found")
                else -> adb.default(call)
            } }
            assertEquals(2, device.capture().width)
            assertEquals(2, connectCalls)
            assertEquals(5_000L, testScheduler.currentTime - started)
            assertTrue(lost.isEmpty() && device.state.value is DeviceConnectionState.Ready)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun postTransportRecoveryTransientGlitchDoesNotTriggerPrematureLoss() = runTest {
        val adb = FakeAdb()
        val touch = RecordingTouch()
        val lost = CopyOnWriteArrayList<String>()
        val serial = "127.0.0.1:16416"
        val captures = AtomicInteger()
        adb.handler = { call -> if (call.arguments == listOf("dumpsys", "window")) awaitCancellation() else adb.default(call) }
        virtualService(adb, touch, lost = lost).useWithVirtualTime { device ->
            device.connect(serial)
            adb.calls.clear()
            val started = testScheduler.currentTime
            adb.handler = { call -> when {
                call.arguments == listOf("dumpsys", "window") -> awaitCancellation()
                testScheduler.currentTime - started < 15_000 && !call.screenshot && call.arguments != listOf("connect", serial) && call.arguments != listOf("disconnect", serial) ->
                    AdbResult.Failure(AdbFailureKind.DeviceOffline, "device offline")
                call.arguments == listOf("connect", serial) -> FakeAdb.success("connected to $serial")
                call.screenshot -> when (captures.incrementAndGet()) {
                    1 -> AdbResult.Failure(AdbFailureKind.ConnectionRefused, "ADB 数据帧不完整")
                    2 -> AdbResult.Failure(AdbFailureKind.Timeout, "post-recovery transient glitch")
                    else -> adb.default(call)
                }
                else -> adb.default(call)
            } }
            val firstAttempt = runCatching { device.capture() }
            assertTrue(firstAttempt.isFailure)
            assertTrue(lost.isEmpty())
            assertTrue(device.state.value is DeviceConnectionState.Ready)
            delay(300)
            assertEquals(2, device.capture().width)
            assertEquals(CaptureMode.Raw, (device.state.value as DeviceConnectionState.Ready).device.selectedMode)
            assertTrue(lost.isEmpty())
        }
    }

    @Test fun transientBootTimeoutKeepsLeaseAndMonitorWithoutStoppingTheTask() = runTest {
        val adb = FakeAdb()
        val touch = RecordingTouch()
        val timedOut = CompletableDeferred<Unit>()
        val recovered = CompletableDeferred<Unit>()
        val lost = CopyOnWriteArrayList<String>()
        virtualAdbDeviceService(adb, directory.root.toPath(), onEvent = {
            if (it.contains("已确认原模拟器启动身份")) recovered.complete(Unit)
        }, onLost = lost::add, touchFactory = TouchConnectionFactory { _, _, _ -> touch },
            leases = UserResourceLeases(directory.root.toPath().resolve("user-runtime"))).useWithVirtualTime { device ->
            device.connect("fixture")
            adb.handler = { call ->
                if (call.arguments == listOf("cat", "/proc/sys/kernel/random/boot_id") && timedOut.complete(Unit))
                    AdbResult.Failure(AdbFailureKind.Timeout, "ADB 命令超时（3000ms）")
                else adb.default(call)
            }
            withTimeout(6_000) { timedOut.await(); recovered.await() }
            assertEquals(1, adb.calls.count { it.arguments == listOf("getprop", "sys.boot_completed") })
            assertTrue(lost.isEmpty() && device.state.value is DeviceConnectionState.Ready)
            assertTrue(touch.gestures.isEmpty())
        }
    }

    @Test fun rebootDuringBackupDiscardsFrameAndRequiresNewSession() = runBlocking {
        val adb = FakeAdb()
        val lost = CopyOnWriteArrayList<String>()
        service(adb, lost = lost).use { device ->
            device.connect("fixture")
            val attempts = AtomicInteger()
            adb.handler = { call -> when {
                call.screenshot && attempts.incrementAndGet() == 1 -> AdbResult.Failure(AdbFailureKind.Timeout, "timeout")
                call.arguments == listOf("cat", "/proc/sys/kernel/random/boot_id") && attempts.get() == 2 ->
                    FakeAdb.success("20000000-1111-2222-3333-444444444444")
                else -> adb.default(call)
            } }
            assertTrue(runCatching { device.capture() }.exceptionOrNull() is DeviceOperationException)
            assertEquals(2, attempts.get())
            assertTrue(device.state.value is DeviceConnectionState.Failed)
            assertTrue(lost.single().contains("启动身份已变化"))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun timedOutCaptureCannotUseBackupOnUnverifiedDevice() = runTest {
        val adb = FakeAdb()
        val lost = CopyOnWriteArrayList<String>()
        virtualService(adb, lost = lost).useWithVirtualTime { device ->
            device.connect("fixture")
            val attempts = AtomicInteger()
            adb.handler = { call -> when {
                call.screenshot -> { attempts.incrementAndGet(); AdbResult.Failure(AdbFailureKind.Timeout, "timeout") }
                call.arguments == listOf("cat", "/proc/sys/kernel/random/boot_id") && attempts.get() > 0 ->
                    AdbResult.Failure(AdbFailureKind.DeviceOffline, "fixture offline")
                else -> adb.default(call)
            } }
            val started = testScheduler.currentTime
            assertTrue(runCatching { device.capture() }.exceptionOrNull() is DeviceOperationException)
            assertEquals(30_000L, testScheduler.currentTime - started)
            assertEquals(1, attempts.get())
            assertTrue(lost.single().contains("fixture offline"))
        }
    }

    @Test fun noBenchmarkedBackupRetriesOnlyOriginalAndReportsBothErrors() = runBlocking {
        val adb = FakeAdb()
        val lost = CopyOnWriteArrayList<String>()
        adb.handler = { call -> if (call.screenshot && "-p" in call.arguments) FakeAdb.success(byteArrayOf())
            else adb.default(call) }
        service(adb, lost = lost).use { device ->
            device.connect("fixture")
            val attempts = AtomicInteger()
            adb.calls.clear()
            adb.handler = { call -> if (call.screenshot) {
                if (attempts.incrementAndGet() == 1) AdbResult.Failure(AdbFailureKind.Timeout, "first timeout")
                else FakeAdb.success(byteArrayOf())
            } else adb.default(call) }
            assertTrue(runCatching { device.capture() }.exceptionOrNull() is DeviceOperationException)
            assertEquals(2, attempts.get())
            assertFalse(adb.calls.any { it.screenshot && "-p" in it.arguments })
            assertTrue(lost.single().contains("first timeout"))
            assertTrue(lost.single().contains("Raw 截图头部不完整"))
        }
    }
    @Test fun compatibilityIsExplicitAndRefusesHold() = runBlocking {
        val adb = FakeAdb()
        service(adb).use { device ->
            device.connect("fixture", TouchMode.Compatibility)
            assertEquals(TouchResult.Rejected("兼容模式不支持按住拖拽，请在设置中切换到 MaaTouch"), device.swipe(1f, 2f, 3f, 4f, 100, 1, FakeAdb.GAME))
            assertEquals(TouchResult.Completed, device.swipe(1f, 2f, 3f, 4f, 100, 0, FakeAdb.GAME))
            assertTrue(adb.calls.any { it.arguments == listOf("input", "swipe", "1", "2", "3", "4", "100") })
            assertTrue(device.home())
            assertTrue(adb.calls.any { it.arguments == listOf("input", "keyevent", "3") })
        }
    }
    @Test fun applicationLaunchDetectsExitZeroErrorAndForceStopPolls() = runTest {
        val adb = FakeAdb(); val polls = AtomicInteger()
        adb.handler = { call -> when {
            call.arguments.take(3) == listOf("cmd", "package", "resolve-activity") -> FakeAdb.success("priority=0\n${FakeAdb.GAME}/.MainActivity")
            call.arguments.take(2) == listOf("am", "start") -> FakeAdb.success("Error: Activity class does not exist.")
            call.arguments.firstOrNull() == "pidof" -> AdbResult.Failure(AdbFailureKind.NonZeroExit, "adb 退出码 1")
            call.arguments.firstOrNull() == "ps" -> FakeAdb.success(if (polls.incrementAndGet() == 1) "NAME\n${FakeAdb.GAME}:push" else "NAME\ninit")
            else -> adb.default(call)
        } }
        AdbDeviceService(adb, directory.root.toPath(), setOf(FakeAdb.GAME),
            touchFactory = TouchConnectionFactory { _, _, _ -> RecordingTouch() },
            leases = UserResourceLeases(directory.root.toPath().resolve("user-runtime"))).use { device ->
            device.connect("fixture")
            assertFalse(device.launch(FakeAdb.GAME)); assertTrue(device.forceStop(FakeAdb.GAME)); assertEquals(2, polls.get())
        }
    }
    @Test fun packageProcessCheckUsesOnlyConnectedSerialAndExactGamePackage() = runBlocking {
        val adb = FakeAdb()
        var processResult: AdbResult = FakeAdb.success("NAME\n${FakeAdb.GAME}\n")
        adb.handler = { call -> if (call.arguments.firstOrNull() == "ps") processResult else adb.default(call) }
        AdbDeviceService(adb,directory.root.toPath(),setOf(FakeAdb.GAME),touchFactory=TouchConnectionFactory { _,_,_ -> RecordingTouch() },leases=UserResourceLeases(directory.root.toPath().resolve("user-runtime"))).use { device ->
            device.connect("fixture")
            assertTrue(device.isPackageRunning(FakeAdb.GAME))
            processResult=FakeAdb.success("NAME\n${FakeAdb.GAME}:push\n")
            assertTrue(device.isPackageRunning(FakeAdb.GAME))
            processResult=FakeAdb.success("NAME\n${FakeAdb.GAME}.other\nother.game\n")
            assertFalse(device.isPackageRunning(FakeAdb.GAME))
            processResult=AdbResult.Failure(AdbFailureKind.DeviceOffline,"offline")
            assertTrue(runCatching { device.isPackageRunning(FakeAdb.GAME) }.isFailure)
            processResult=FakeAdb.success("unknown")
            assertTrue(runCatching { device.isPackageRunning(FakeAdb.GAME) }.isFailure)
            assertTrue(runCatching { device.isPackageRunning("other.package") }.isFailure)
            val checks=adb.calls.filter { it.arguments.firstOrNull()=="ps" }
            assertEquals(5,checks.size)
            assertTrue(checks.all { it.serial=="fixture" && it.arguments==listOf("ps","-A","-w","-o","NAME") })
        }
    }
    @Test fun uiAutomatorRetriesThreeTimesThenWarnsAndCanRecover() = runTest {
        val adb = FakeAdb(); val attempts = AtomicInteger(); val events = CopyOnWriteArrayList<String>()
        val dumpCommand = listOf("uiautomator", "dump")
        adb.handler = { call -> if (call.arguments.firstOrNull() == "uiautomator") {
            attempts.incrementAndGet(); FakeAdb.success("ERROR: could not get idle state")
        } else adb.default(call) }
        virtualService(adb, events = events).useWithVirtualTime { device ->
            device.connect("fixture")
            assertTrue(device.uiTree().isEmpty()); assertEquals(4, attempts.get()); assertTrue("无法读取渠道登录界面" in events)
            val failedPath = adb.calls.filter { it.arguments.take(2) == dumpCommand }
                .map { it.arguments.last() }.distinct().single()
            assertTrue(adb.calls.any { it.arguments == listOf("rm", "-f", failedPath) })
            adb.handler = { call ->
                if (call.arguments.firstOrNull() == "cat" && call.arguments.last().startsWith("/data/local/tmp/limingjie_ui_")) {
                    FakeAdb.success("<hierarchy><node package='p' text='按钮' bounds='[1,2][3,4]'/></hierarchy>")
                } else adb.default(call)
            }
            assertEquals("按钮", device.uiTree().single().text)
            val path = adb.calls.last { it.arguments.take(2) == dumpCommand }.arguments.last()
            assertNotEquals(failedPath, path)
            assertTrue(Regex("""/data/local/tmp/limingjie_ui_[0-9a-f]{12}\.xml""").matches(path))
            assertTrue(adb.calls.any { it.arguments == listOf("cat", path) })
            assertTrue(adb.calls.any { it.arguments == listOf("rm", "-f", path) })
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun disconnectCancelsUiDumpAndItsLateCleanupCannotAffectTheNextWorker() = runTest {
        val adb = FakeAdb()
        val oldDumpStarted = CompletableDeferred<String>()
        val oldDumpCancelled = CompletableDeferred<Unit>()
        val finishOldDump = CompletableDeferred<Unit>()
        val newCatStarted = CompletableDeferred<String>()
        val finishNewCat = CompletableDeferred<Unit>()
        val files = mutableMapOf<String, String>()
        fun xml(text: String) = "<hierarchy><node package='p' text='$text' bounds='[1,2][3,4]'/></hierarchy>"
        adb.handler = { call ->
            val path = call.arguments.last()
            when {
                call.arguments.take(2) == listOf("uiautomator", "dump") -> {
                    if (oldDumpStarted.complete(path)) {
                        try {
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) {
                                oldDumpCancelled.complete(Unit)
                                finishOldDump.await()
                                files[path] = xml("old")
                            }
                        }
                    }
                    files[path] = xml("new")
                    FakeAdb.success("")
                }
                call.arguments.first() == "cat" && path.startsWith("/data/local/tmp/") -> {
                    newCatStarted.complete(path)
                    finishNewCat.await()
                    files[path]?.let { FakeAdb.success(it) } ?: AdbResult.Failure(AdbFailureKind.NonZeroExit, "missing XML")
                }
                call.arguments.take(2) == listOf("rm", "-f") -> {
                    files.remove(path)
                    FakeAdb.success("")
                }
                else -> adb.default(call)
            }
        }
        virtualService(adb).useWithVirtualTime { oldWorker ->
            oldWorker.connect("fixture", TouchMode.Compatibility)
            val oldDump = async { oldWorker.uiTree() }
            try {
                val oldPath = oldDumpStarted.await()
                oldWorker.disconnect()
                testScheduler.runCurrent()
                assertTrue(oldDumpCancelled.isCompleted)

                virtualService(adb).useWithVirtualTime { newWorker ->
                    newWorker.connect("fixture", TouchMode.Compatibility)
                    val newDump = async { newWorker.uiTree() }
                    try {
                        val newPath = newCatStarted.await()
                        assertNotEquals(oldPath, newPath)
                        finishOldDump.complete(Unit)
                        oldDump.join()
                        assertTrue(oldDump.isCancelled)
                        assertTrue(adb.calls.any { it.arguments == listOf("rm", "-f", oldPath) })
                        finishNewCat.complete(Unit)
                        assertEquals("new", newDump.await().single().text)
                        assertTrue(files.isEmpty())
                    } finally {
                        finishNewCat.complete(Unit)
                        newDump.cancelAndJoin()
                    }
                }
            } finally {
                finishOldDump.complete(Unit)
                oldDump.cancelAndJoin()
            }
        }
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun slowUiDumpDoesNotStarveTheForegroundMonitor() = runTest {
        val adb = FakeAdb()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        adb.handler = { call ->
            if (call.arguments.firstOrNull() == "uiautomator") {
                entered.complete(Unit)
                release.await()
                FakeAdb.success("ERROR: could not get idle state")
            } else adb.default(call)
        }
        virtualService(adb).useWithVirtualTime { device ->
            device.connect("fixture")
            testScheduler.runCurrent()
            val dump = async { device.uiTree() }
            try {
                entered.await()
                adb.window = "mCurrentFocus=Window{abc u0 com.android.launcher/.Home}"
                testScheduler.advanceTimeBy(8_000)
                assertEquals("com.android.launcher", device.foregroundPackage)
                assertEquals("com.android.launcher", device.queryForeground())
                assertFalse(dump.isCompleted)
            } finally {
                release.complete(Unit)
                dump.cancelAndJoin()
            }
        }
    }
    @Test fun discoveryDeduplicatesStableDeviceAndPrefersTcp() = runBlocking {
        val adb = FakeAdb()
        adb.handler = { call -> if (call.arguments == listOf("devices", "-l")) FakeAdb.success("List of devices attached\nemulator-5554 device model:Synthetic\n127.0.0.1:5555 device model:Synthetic\nother unauthorized") else adb.default(call) }
        service(adb).use { device ->
            val devices = device.discover()
            assertEquals(listOf("127.0.0.1:5555"), devices.map { it.serial })
        }
    }
    @Test fun unsupportedAndroidFailsAndSleepIsVisibleWithoutWakeCommand() = runBlocking {
        val adb = FakeAdb()
        adb.handler = { call -> if (call.arguments == listOf("getprop", "ro.build.version.sdk")) FakeAdb.success("25") else adb.default(call) }
        service(adb).use { device -> device.connect("fixture"); assertTrue(device.state.value is DeviceConnectionState.Failed) }
        assertFalse(adb.calls.any { it.arguments.firstOrNull() in setOf("wm", "push", "exec-out") })
        val sleeping = FakeAdb()
        sleeping.handler = { call -> if (call.arguments == listOf("dumpsys", "power")) FakeAdb.success("mWakefulness=Asleep") else sleeping.default(call) }
        service(sleeping).use { device -> device.connect("fixture"); assertFalse((device.state.value as DeviceConnectionState.Ready).device.awake); assertFalse(sleeping.calls.any { it.arguments.firstOrNull() == "input" }) }
    }
    @Test fun identityDoesNotPullUnrecognizedPackagesAndNormalizesNullAndroidId() = runBlocking {
        val adb = FakeAdb()
        adb.handler = { call -> when (call.arguments) {
            listOf("settings", "get", "secure", "android_id") -> FakeAdb.success("null")
            listOf("pm", "list", "packages") -> FakeAdb.success("package:com.unrelated.example")
            else -> adb.default(call)
        } }
        val identity = DeviceIdentityReader(adb, directory.root.toPath(), setOf(FakeAdb.GAME)).read("fixture", 1080 to 1920)
        assertEquals("", identity.androidId); assertEquals(1920, identity.displayWidth); assertEquals(1080, identity.displayHeight)
        assertTrue(identity.packages.isEmpty()); assertFalse(adb.calls.any { it.arguments.firstOrNull() == "pull" })
        assertFalse(Files.exists(directory.root.toPath().resolve("cache/apk")))
    }
    @Test fun disconnectCancelsBootPollingImmediately() = runBlocking {
        val adb = FakeAdb()
        adb.handler = { call -> if (call.arguments == listOf("getprop", "sys.boot_completed")) FakeAdb.success("0") else adb.default(call) }
        service(adb).use { device ->
            val connecting = launch { device.connect("fixture") }
            withTimeout(2000) { while (adb.calls.none { it.arguments == listOf("getprop", "sys.boot_completed") }) delay(10) }
            withTimeout(1000) { device.disconnect(); connecting.join() }
            assertTrue(connecting.isCancelled)
            assertEquals(DeviceConnectionState.Disconnected, device.state.value)
        }
    }
    @Test fun disconnectCancelsDiscoveryWaitingInsideAdb() = runBlocking {
        val adb = FakeAdb(); val entered = CompletableDeferred<Unit>()
        adb.handler = { call -> if (call.arguments == listOf("devices", "-l")) { entered.complete(Unit); awaitCancellation() } else adb.default(call) }
        service(adb).use { device ->
            val discovery = launch { device.discover() }
            entered.await()
            withTimeout(1000) { device.disconnect(); discovery.join() }
            assertTrue(discovery.isCancelled)
            assertEquals(DeviceConnectionState.Disconnected, device.state.value)
        }
    }
    @Test fun independentTouchInterruptionsSendEachRequestedGestureOnlyOnce() = runBlocking {
        val adb = FakeAdb()
        val channels = CopyOnWriteArrayList<RecordingTouch>()
        val lost = CopyOnWriteArrayList<String>()
        AdbDeviceService(adb, directory.root.toPath(), emptySet(), onLost = lost::add,
            leases = UserResourceLeases(directory.root.toPath().resolve("user-runtime")),
            touchFactory = TouchConnectionFactory { _, _, _ -> RecordingTouch().also(channels::add) }).use { device ->
            device.connect("fixture")
            repeat(2) {
                channels.last().alive = false
                assertEquals(TouchResult.Completed, device.back(FakeAdb.GAME))
            }
            assertEquals(listOf(0, 1, 1), channels.map { it.gestures.size })
            assertTrue(lost.isEmpty())
        }
    }

    @Test fun failedTouchRestartLosesConnectionAndReconnectDoesNotSendActions() = runTest {
        val adb = FakeAdb(); val lost = CopyOnWriteArrayList<String>(); val first = RecordingTouch(); val opens = AtomicInteger()
        virtualAdbDeviceService(adb, directory.root.toPath(), onLost = lost::add, leases = UserResourceLeases(directory.root.toPath().resolve("user-runtime")), touchFactory = TouchConnectionFactory { _, _, _ ->
            when (opens.incrementAndGet()) { 1 -> first; 2 -> throw DeviceOperationException("synthetic restart failure"); else -> RecordingTouch() }
        }).useWithVirtualTime { device ->
            device.connect("fixture"); first.alive = false
            withTimeout(3000) { while (device.state.value !is DeviceConnectionState.Lost || lost.isEmpty()) delay(10) }
            assertEquals(TouchResult.Rejected("触控服务未连接"), device.back(FakeAdb.GAME))
            assertEquals(1, lost.size)
            withTimeout(8000) { while (device.state.value !is DeviceConnectionState.Ready) delay(20) }
            assertTrue(first.gestures.isEmpty()); assertEquals(1, lost.size); assertEquals(3, opens.get())
        }
    }
    @Test fun disconnectCancelsInFlightTouchRestart() = runTest {
        val first = RecordingTouch(); val restarting = CompletableDeferred<Unit>(); val opens = AtomicInteger()
        virtualAdbDeviceService(FakeAdb(), directory.root.toPath(), leases = UserResourceLeases(directory.root.toPath().resolve("user-runtime")), touchFactory = TouchConnectionFactory { _, _, _ ->
            if (opens.incrementAndGet() == 1) first else { restarting.complete(Unit); awaitCancellation() }
        }).useWithVirtualTime { device ->
            device.connect("fixture"); first.alive = false
            withTimeout(3000) { restarting.await() }
            withTimeout(1000) { device.disconnect() }
            assertEquals(DeviceConnectionState.Disconnected, device.state.value)
        }
    }

    @Test fun transientAdbErrorDuringTouchRecoveryRetriesAndRecovers() = runTest {
        val adb = FakeAdb()
        val first = RecordingTouch()
        val second = RecordingTouch()
        val opens = AtomicInteger()
        val events = CopyOnWriteArrayList<String>()
        val lost = CopyOnWriteArrayList<String>()
        val stateFlaked = AtomicInteger()
        adb.handler = { call ->
            if (call.arguments == listOf("get-state") && opens.get() == 2 && stateFlaked.incrementAndGet() == 1) {
                AdbResult.Failure(AdbFailureKind.DeviceOffline, "device offline")
            } else adb.default(call)
        }
        virtualAdbDeviceService(adb, directory.root.toPath(), onEvent = events::add, onLost = lost::add,
            leases = UserResourceLeases(directory.root.toPath().resolve("user-runtime")),
            touchFactory = TouchConnectionFactory { _, _, _ ->
                when (opens.incrementAndGet()) {
                    1 -> first
                    2 -> throw DeviceOperationException("transient touch adb drop", AdbFailureKind.DeviceOffline)
                    else -> second
                }
            }).useWithVirtualTime { device ->
            device.connect("fixture")
            first.alive = false
            withTimeout(6_000) {
                while (opens.get() < 3 || events.none { it.contains("触控服务已恢复") }) delay(20)
            }
            assertTrue(lost.isEmpty())
            assertEquals(TouchResult.Completed, device.back(FakeAdb.GAME))
            assertEquals(1, second.gestures.size)
        }
    }

    @Test fun resolveAndConnectResetStaleOfflineTcpTransport() = runBlocking {
        val adb = FakeAdb()
        val serial = "127.0.0.1:16416"
        var disconnected = false
        var connected = false
        adb.handler = { call -> when (call.arguments) {
            listOf("get-state") -> FakeAdb.success(if (connected) "device" else "offline")
            listOf("disconnect", serial) -> {
                disconnected = true
                FakeAdb.success("disconnected $serial")
            }
            listOf("connect", serial) -> {
                if (!disconnected) FakeAdb.success("already connected to $serial")
                else {
                    connected = true
                    FakeAdb.success("connected to $serial")
                }
            }
            else -> adb.default(call)
        } }
        service(adb).use { device ->
            val resolved = device.resolveDevice(serial)
            assertEquals("10000000-1111-2222-3333-444444444444", resolved.bootId)
            assertTrue(disconnected)
            disconnected = false
            connected = false
            adb.calls.clear()
            device.connect(serial)
            assertTrue(device.state.value is DeviceConnectionState.Ready)
            assertTrue(disconnected)
            val disconnectIndex = adb.calls.indexOfFirst { it.arguments == listOf("disconnect", serial) }
            val connectIndex = adb.calls.indexOfFirst { it.arguments == listOf("connect", serial) }
            assertTrue(disconnectIndex >= 0 && connectIndex > disconnectIndex)
        }
    }

    @Test fun transientConnectionRefusedCapturePreservesPrimaryModeEvenWhenTransportAlreadyRecovered() = runBlocking {
        val adb = FakeAdb()
        val touch = RecordingTouch()
        val events = CopyOnWriteArrayList<String>()
        val lost = CopyOnWriteArrayList<String>()
        val serial = "127.0.0.1:16416"
        val captures = AtomicInteger()
        adb.handler = { call -> if (call.arguments == listOf("dumpsys", "window")) awaitCancellation() else adb.default(call) }
        service(adb, touch, events, lost).use { device ->
            device.connect(serial)
            assertEquals(CaptureMode.Raw, (device.state.value as DeviceConnectionState.Ready).device.selectedMode)
            adb.calls.clear()
            // 1st capture fails with ConnectionRefused, but get-state/boot_id are already healthy (monitor finished first);
            // retry must stay on Raw without downgrading to Png.
            adb.handler = { call -> when {
                call.arguments == listOf("dumpsys", "window") -> awaitCancellation()
                call.screenshot && captures.incrementAndGet() == 1 ->
                    AdbResult.Failure(AdbFailureKind.ConnectionRefused, "ADB 数据帧不完整")
                else -> adb.default(call)
            } }
            assertEquals(2, device.capture().width)
            assertEquals(CaptureMode.Raw, (device.state.value as DeviceConnectionState.Ready).device.selectedMode)
            assertFalse(events.any { it.contains("尝试备用截图") })

            // When the same ConnectionRefused retry then hits a non-transport failure on Raw, it still falls back to Png.
            captures.set(0)
            events.clear()
            adb.handler = { call -> when {
                call.arguments == listOf("dumpsys", "window") -> awaitCancellation()
                call.screenshot && captures.incrementAndGet() == 1 ->
                    AdbResult.Failure(AdbFailureKind.ConnectionRefused, "ADB 数据帧不完整")
                call.screenshot && "-p" !in call.arguments ->
                    AdbResult.Failure(AdbFailureKind.NonZeroExit, "raw stream decode failure")
                else -> adb.default(call)
            } }
            assertEquals(2, device.capture().width)
            assertEquals(CaptureMode.Png, (device.state.value as DeviceConnectionState.Ready).device.selectedMode)
            assertTrue(events.any { it.contains("尝试备用截图 Png") })
            assertTrue(lost.isEmpty())
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun singleTcpTimeoutRecoversWithoutTransportReset() = runTest {
        val adb = FakeAdb()
        val touch = RecordingTouch()
        val events = CopyOnWriteArrayList<String>()
        val lost = CopyOnWriteArrayList<String>()
        val serial = "127.0.0.1:16416"
        val timedOutOnce = AtomicInteger()
        virtualService(adb, touch, events, lost).useWithVirtualTime { device ->
            device.connect(serial)
            adb.calls.clear()
            adb.handler = { call ->
                if (call.arguments == listOf("cat", "/proc/sys/kernel/random/boot_id") && timedOutOnce.incrementAndGet() == 1) {
                    AdbResult.Failure(AdbFailureKind.Timeout, "ADB 命令超时（3000ms）")
                } else {
                    adb.default(call)
                }
            }
            withTimeout(5_000) { while (events.none { it.contains("已确认原模拟器启动身份") }) delay(20) }
            assertFalse(adb.calls.any { it.arguments.firstOrNull() in setOf("disconnect", "connect") })
            assertTrue(lost.isEmpty())
            assertTrue(device.state.value is DeviceConnectionState.Ready)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun repeatedTcpTimeoutResetsTransportAndVerifiesOriginalBootId() = runTest {
        val adb = FakeAdb()
        val touch = RecordingTouch()
        val events = CopyOnWriteArrayList<String>()
        val lost = CopyOnWriteArrayList<String>()
        val serial = "127.0.0.1:16416"
        var resetCompleted = false
        virtualService(adb, touch, events, lost).useWithVirtualTime { device ->
            device.connect(serial)
            adb.calls.clear()
            adb.handler = { call -> when {
                call.arguments == listOf("disconnect", serial) -> FakeAdb.success("disconnected $serial")
                call.arguments == listOf("connect", serial) -> {
                    resetCompleted = true
                    FakeAdb.success("connected to $serial")
                }
                !resetCompleted && call.arguments in setOf(listOf("get-state"), listOf("cat", "/proc/sys/kernel/random/boot_id")) ->
                    AdbResult.Failure(AdbFailureKind.Timeout, "ADB 命令超时（3000ms）")
                else -> adb.default(call)
            } }
            withTimeout(10_000) { while (events.none { it.contains("已确认原模拟器启动身份") }) delay(50) }
            val disconnectIndex = adb.calls.indexOfFirst { it.arguments == listOf("disconnect", serial) }
            val connectIndex = adb.calls.indexOfFirst { it.arguments == listOf("connect", serial) }
            val bootAfterResetIndex = adb.calls.withIndex().indexOfLast { it.value.arguments == listOf("cat", "/proc/sys/kernel/random/boot_id") }
            assertTrue(disconnectIndex >= 0 && connectIndex > disconnectIndex && bootAfterResetIndex > connectIndex)
            assertTrue(lost.isEmpty())
            assertTrue(device.state.value is DeviceConnectionState.Ready)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun repeatedTcpTimeoutWithChangedBootIdFailsClosedWithoutTouch() = runTest {
        val adb = FakeAdb()
        val touch = RecordingTouch()
        val lost = CopyOnWriteArrayList<String>()
        val serial = "127.0.0.1:16416"
        var resetCompleted = false
        virtualService(adb, touch, lost = lost).useWithVirtualTime { device ->
            device.connect(serial)
            adb.calls.clear()
            adb.handler = { call -> when {
                call.arguments == listOf("disconnect", serial) -> FakeAdb.success("disconnected $serial")
                call.arguments == listOf("connect", serial) -> {
                    resetCompleted = true
                    FakeAdb.success("connected to $serial")
                }
                !resetCompleted && call.arguments in setOf(listOf("get-state"), listOf("cat", "/proc/sys/kernel/random/boot_id")) ->
                    AdbResult.Failure(AdbFailureKind.Timeout, "ADB 命令超时（3000ms）")
                resetCompleted && call.arguments == listOf("cat", "/proc/sys/kernel/random/boot_id") ->
                    FakeAdb.success("20000000-1111-2222-3333-444444444444")
                else -> adb.default(call)
            } }
            withTimeout(10_000) { while (lost.isEmpty() || device.state.value !is DeviceConnectionState.Failed) delay(50) }
            assertTrue(lost.single().contains("启动身份已变化"))
            assertEquals(TouchResult.Rejected("触控服务未连接"), device.back(FakeAdb.GAME))
            assertTrue(touch.gestures.isEmpty())
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun persistentTcpTimeoutExhaustingDeadlineStopsTaskAndLeavesItStopped() = runTest {
        val adb = FakeAdb()
        val touch = RecordingTouch()
        val lost = CopyOnWriteArrayList<String>()
        val serial = "127.0.0.1:16416"
        virtualService(adb, touch, lost = lost).useWithVirtualTime { device ->
            device.connect(serial)
            adb.calls.clear()
            adb.handler = { call -> when {
                call.arguments == listOf("disconnect", serial) -> FakeAdb.success("disconnected $serial")
                call.arguments == listOf("connect", serial) -> FakeAdb.success("connected to $serial")
                call.arguments in setOf(listOf("get-state"), listOf("cat", "/proc/sys/kernel/random/boot_id")) ->
                    AdbResult.Failure(AdbFailureKind.Timeout, "ADB 命令超时（3000ms）")
                else -> adb.default(call)
            } }
            withTimeout(45_000) { while (lost.isEmpty()) delay(100) }
            assertTrue(lost.single().contains("ADB 命令超时"))
            assertTrue(adb.calls.any { it.arguments == listOf("disconnect", serial) })
            assertEquals(TouchResult.Rejected("触控服务未连接"), device.back(FakeAdb.GAME))
            assertTrue(touch.gestures.isEmpty())
        }
    }
}

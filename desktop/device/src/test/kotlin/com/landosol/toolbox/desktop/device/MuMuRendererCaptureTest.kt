package com.landosol.toolbox.desktop.device

import com.landosol.toolbox.desktop.device.MuMuRendererCapture.FrameCompatibility
import com.landosol.toolbox.desktop.device.MuMuRendererCapture.MismatchReason
import com.landosol.toolbox.desktop.platform.UserResourceLeases
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MuMuRendererCaptureTest {

    @Test
    fun `parses vendor instance bindings for single and multi instance MuMu JSON`() {
        val manager = Path.of("C:/MuMu/nx_main/MuMuManager.exe")
        val multiJson = """
            {
              "0": {"index": 0, "adb_host_ip": "127.0.0.1", "adb_port": 16384, "is_android_started": true, "is_process_started": true, "error_code": 0},
              "1": {"adb_host_ip": "localhost", "adb_port": 16416, "is_android_started": true, "is_process_started": true, "error_code": 0},
              "2": {"index": 2, "adb_host_ip": "127.0.0.1", "adb_port": 16448, "is_android_started": false, "is_process_started": true, "error_code": 0},
              "3": {"index": 3, "adb_host_ip": "192.168.1.5", "adb_port": 16480, "is_android_started": true, "is_process_started": true, "error_code": 0},
              "bad": {"adb_host_ip": "127.0.0.1", "adb_port": 16512, "is_android_started": true, "is_process_started": true, "error_code": 0}
            }
        """.trimIndent()
        val bindings = MuMuDeviceDiscovery.instanceBindings(multiJson, manager)
        assertEquals(
            listOf(
                MuMuInstanceBinding("127.0.0.1:16384", 0, manager),
                MuMuInstanceBinding("127.0.0.1:16416", 1, manager),
            ),
            bindings,
        )

        val singleJson = """{"index": 4, "adb_host_ip": "127.0.0.1", "adb_port": 16512, "is_android_started": true, "is_process_started": true, "error_code": 0}"""
        assertEquals(
            listOf(MuMuInstanceBinding("127.0.0.1:16512", 4, manager)),
            MuMuDeviceDiscovery.instanceBindings(singleJson, manager),
        )
        assertEquals("127.0.0.1:16384", MuMuDeviceDiscovery.normalizeSerialEndpoint("localhost:16384"))
    }

    @Test
    fun `resolves install root and DLL candidates across MuMu v4 and v5 layouts`() {
        val tempRoot = Files.createTempDirectory("mumu-layout-test")
        try {
            val v5Android15 = tempRoot.resolve("nx_device/15.0/shell/sdk")
            Files.createDirectories(v5Android15)
            val v4Manager = tempRoot.resolve("shell/MuMuManager.exe")
            val v5Manager = tempRoot.resolve("nx_main/MuMuManager.exe")
            assertEquals(tempRoot.toAbsolutePath().normalize(), MuMuRendererCapture.resolveInstallRoot(v4Manager))
            assertEquals(tempRoot.toAbsolutePath().normalize(), MuMuRendererCapture.resolveInstallRoot(v5Manager))

            val candidates = MuMuRendererCapture.candidateDllPaths(tempRoot)
            assertTrue(candidates.any { it.endsWith(Path.of("shell/sdk/external_renderer_ipc.dll")) })
            assertTrue(candidates.any { it.endsWith(Path.of("nx_device/12.0/shell/sdk/external_renderer_ipc.dll")) })
            assertTrue(candidates.any { it.endsWith(Path.of("nx_device/15.0/shell/sdk/external_renderer_ipc.dll")) })
            assertTrue(candidates.any { it.endsWith(Path.of("nx_main/external_renderer_ipc.dll")) })

            val dll15 = v5Android15.resolve("external_renderer_ipc.dll")
            val folders = MuMuRendererCapture.connectFolderCandidates(tempRoot, dll15)
            assertEquals(tempRoot.toAbsolutePath().normalize(), folders.first())
            assertEquals(tempRoot.resolve("nx_device/15.0").toAbsolutePath().normalize(), folders[1])
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `decodes bottom-up RGBA into opaque top-down ARGB and rejects invalid buffers`() {
        // 2x2 image: bottom row (y=1 in top-down) is stored first in OpenGL RGBA.
        val rgba = byteArrayOf(
            0x10, 0x20, 0x30, 0x00, // bottom-left -> top-down (0, 1)
            0x40, 0x50, 0x60, 0x7f, // bottom-right -> top-down (1, 1)
            0x11, 0x22, 0x33, 0x44, // top-left -> top-down (0, 0)
            0x77, 0x66, 0x55, 0x00, // top-right -> top-down (1, 0)
        )
        val frame = MuMuRendererCapture.decodeBottomUpRgba(rgba, 2, 2, 1234L)
        assertEquals(2, frame.width)
        assertEquals(2, frame.height)
        assertEquals(1234L, frame.timestampMillis)
        assertArrayEquals(
            intArrayOf(
                0xff112233.toInt(),
                0xff776655.toInt(),
                0xff102030.toInt(),
                0xff405060.toInt(),
            ),
            frame.pixels,
        )
        assertThrows(DeviceOperationException::class.java) {
            MuMuRendererCapture.decodeBottomUpRgba(ByteArray(4), 2, 2, 0L)
        }
    }

    @Test
    fun `cross-validation accepts matching frames and rejects wrong size, upside-down, or different screens`() {
        val w = 64
        val h = 36
        val refPixels = IntArray(w * h) { index ->
            val y = index / w
            val x = index % w
            if (y < h / 2) (0xff000000.toInt() or (220 shl 16) or (x * 3 shl 8) or 30)
            else (0xff000000.toInt() or (20 shl 16) or (40 shl 8) or 210)
        }
        val ref = DeviceFrame(w, h, refPixels, 1L)
        assertEquals(FrameCompatibility.Compatible, MuMuRendererCapture.frameCompatibility(ref, ref.copy(pixels = refPixels.copyOf())))

        val upsideDown = IntArray(w * h) { index ->
            val y = index / w
            val x = index % w
            refPixels[(h - 1 - y) * w + x]
        }
        assertEquals(FrameCompatibility.Incompatible, MuMuRendererCapture.frameCompatibility(ref, ref.copy(pixels = upsideDown)))
        assertEquals(MismatchReason.Flipped, MuMuRendererCapture.compareFrames(ref, ref.copy(pixels = upsideDown)).reason)
        assertEquals(FrameCompatibility.Incompatible, MuMuRendererCapture.frameCompatibility(ref, ref.copy(width = h, height = w)))
        val inverted = IntArray(w * h) { index -> refPixels[index] xor 0x00ffffff }
        assertEquals(FrameCompatibility.Incompatible, MuMuRendererCapture.frameCompatibility(ref, ref.copy(pixels = inverted)))
    }

    @Test
    fun `cross-validation rejects a mild red-blue swap and defers low-information frames`() {
        val reference = ScreenCapturer.decodeRaw(FakeAdb.raw())
        // Swapping R/B adds only 22.7 mean channel error, below the general mismatch cutoff.
        val swapped = reference.copy(pixels = intArrayOf(0x44332211, 0x7f776655))
        assertEquals(FrameCompatibility.Incompatible, MuMuRendererCapture.frameCompatibility(reference, swapped))
        assertEquals(MismatchReason.SwappedChannels, MuMuRendererCapture.compareFrames(reference, swapped).reason)

        val uniform = reference.copy(pixels = intArrayOf(0xff112233.toInt(), 0xff112233.toInt()))
        val nearlyUniform = uniform.copy(pixels = intArrayOf(0xff112233.toInt(), 0xff132033.toInt()))
        assertEquals(FrameCompatibility.Deferred, MuMuRendererCapture.frameCompatibility(uniform, uniform))
        assertEquals(MismatchReason.LowVariance, MuMuRendererCapture.compareFrames(uniform, uniform).reason)
        assertEquals(FrameCompatibility.Deferred, MuMuRendererCapture.frameCompatibility(reference, nearlyUniform))
        assertEquals(FrameCompatibility.Deferred, MuMuRendererCapture.frameCompatibility(nearlyUniform, reference))
    }

    @Test
    fun `openWithLibrary connects, captures, handles resize re-probe, and disconnects cleanly`() {
        val events = mutableListOf<String>()
        val disconnected = AtomicInteger(0)
        var currentWidth = 2
        var currentHeight = 1
        var topLeftRgba = byteArrayOf(0x11, 0x22, 0x33, 0xff.toByte(), 0x55, 0x66, 0x77, 0xff.toByte())

        val fakeLib = object : NemuIpcLibrary {
            override fun nemu_connect(path: WString, index: Int): Int = if (index == 0) 42 else 0
            override fun nemu_disconnect(handle: Int) {
                assertEquals(42, handle)
                disconnected.incrementAndGet()
            }
            override fun nemu_capture_display(
                handle: Int,
                displayId: Int,
                bufferSize: Int,
                width: IntByReference,
                height: IntByReference,
                pixels: Pointer?,
            ): Int {
                assertEquals(42, handle)
                assertEquals(0, displayId)
                width.value = currentWidth
                height.value = currentHeight
                if (bufferSize == 0 || pixels == null) return 0
                val needed = currentWidth * currentHeight * 4
                if (bufferSize < needed) return 1
                pixels.write(0L, topLeftRgba, 0, needed)
                return 0
            }
        }

        val root = Path.of("C:/MuMu")
        val dll = root.resolve("shell/sdk/external_renderer_ipc.dll")
        val backend = MuMuRendererCapture.openWithLibrary(root, dll, 0, 2 to 1, { fakeLib }, events::add)
        assertNotNull(backend)
        backend!!.use { fast ->
            val first = fast.capture()
            assertEquals(2, first.width)
            assertEquals(1, first.height)
            assertEquals(0xff112233.toInt(), first.pixels[0])

            // Simulate resolution growth triggering automatic re-probe + buffer realloc.
            currentWidth = 2
            currentHeight = 2
            topLeftRgba = byteArrayOf(
                0x01, 0x02, 0x03, 0xff.toByte(), 0x04, 0x05, 0x06, 0xff.toByte(),
                0x11, 0x22, 0x33, 0xff.toByte(), 0x44, 0x55, 0x66, 0xff.toByte(),
            )
            val resized = fast.capture()
            assertEquals(2, resized.width)
            assertEquals(2, resized.height)
            assertEquals(0xff112233.toInt(), resized.pixels[0])
            assertEquals(0xff010203.toInt(), resized.pixels[2])
        }
        // Double-close must be idempotent.
        backend.close()
        assertEquals(1, disconnected.get())

        // Non-matching size cleanly disconnects and falls back to null.
        assertNull(MuMuRendererCapture.openWithLibrary(root, dll, 0, 1920 to 1080, { fakeLib }, events::add))
        assertEquals(2, disconnected.get())
    }

    @Test
    fun `ScreenCapturer selects validated MuMu backend and falls back when cross-check disagrees`() = runBlocking {
        val fake = FakeAdb()
        val adbFrame = ScreenCapturer.decodeRaw(FakeAdb.raw())
        val goodBackend = object : FastCaptureBackend {
            override val mode = CaptureMode.MuMu
            var closed = false
            override fun capture() = DeviceFrame(adbFrame.width, adbFrame.height, adbFrame.pixels.copyOf(), 100L)
            override fun close() { closed = true }
        }
        val (timings, selected) = ScreenCapturer(fake, "fixture", goodBackend).use { it.benchmark() }
        assertEquals(CaptureMode.MuMu, selected)
        assertTrue(timings.any { it.mode == CaptureMode.MuMu })
        assertTrue(goodBackend.closed)

        val badBackend = object : FastCaptureBackend {
            override val mode = CaptureMode.MuMu
            var closed = false
            override fun capture() = adbFrame.copy(pixels = IntArray(adbFrame.pixels.size) { adbFrame.pixels[it] xor 0x00ffffff })
            override fun close() { closed = true }
        }
        val events = mutableListOf<String>()
        val (fallbackTimings, fallbackSelected) = ScreenCapturer(fake, "fixture", badBackend).use { it.benchmark(events::add) }
        assertNotEquals(CaptureMode.MuMu, fallbackSelected)
        assertFalse(fallbackTimings.any { it.mode == CaptureMode.MuMu })
        assertTrue(badBackend.closed)
        assertTrue(events.any { "自动回退" in it })
    }

    private class ValidationBackend(var frame: DeviceFrame, private val onCapture: () -> Unit = {}) : FastCaptureBackend {
        override val mode = CaptureMode.MuMu
        var closed = false
        var captures = 0
        override fun capture(): DeviceFrame {
            captures++
            onCapture()
            return frame
        }
        override fun close() { closed = true }
    }

    private fun validationFrame(dark: Boolean): DeviceFrame {
        val colors = if (dark) intArrayOf(0xff101010.toInt(), 0xff505050.toInt())
        else intArrayOf(0xffb0b0b0.toInt(), 0xfff0f0f0.toInt())
        return DeviceFrame(2, 1, colors, 1)
    }

    private fun rawFrame(frame: DeviceFrame): AdbResult.Success =
        FakeAdb.success(ByteBuffer.allocate(12 + frame.pixels.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(frame.width)
            putInt(frame.height)
            putInt(5)
            frame.pixels.forEach { putInt(it) }
        }.array())

    @Test fun `startup animation defers validation until a matching frame arrives`() = runBlocking {
        val adb = FakeAdb()
        val first = validationFrame(dark = true)
        val second = validationFrame(dark = false)
        val order = mutableListOf<String>()
        var rawReads = 0
        adb.handler = { call ->
            if (call.arguments == listOf("exec-out", "screencap")) {
                order += "ADB"
                rawFrame(if (++rawReads <= 6) first else second)
            } else adb.default(call)
        }
        val backend = ValidationBackend(second) { order += "MuMu" }
        val events = mutableListOf<String>()
        ScreenCapturer(adb, "fixture", backend).use { capturer ->
            val (timings, mode) = capturer.benchmark(events::add)
            assertEquals(CaptureMode.Raw, mode)
            assertTrue(timings.none { it.mode == CaptureMode.MuMu })
            assertFalse(backend.closed)
            assertEquals(listOf("ADB", "MuMu", "ADB"), order.takeLast(3))
            assertTrue(events.any { "前后 ADB 帧 MAD 160.0" in it })
            val result = capturer.retryFastValidation(capturer.capture(mode), mode, events::add)
            assertEquals(CaptureMode.MuMu, (result as ScreenCapturer.FastValidationResult.Validated).timing.mode)
            assertFalse(backend.closed)
        }
    }

    @Test fun `static mismatch and wrong dimensions close MuMu on the first attempt`() = runBlocking {
        val reference = validationFrame(dark = true)
        val different = validationFrame(dark = false)
        for ((candidate, detail, rawCount) in listOf(
            Triple(different, "MAD 160.0", 7),
            Triple(different.copy(width = 1, height = 2), "ADB 2×1 / MuMu 1×2", 6),
        )) {
            val adb = FakeAdb()
            adb.handler = { call ->
                if (call.arguments == listOf("exec-out", "screencap")) rawFrame(reference) else adb.default(call)
            }
            val backend = ValidationBackend(candidate)
            val events = mutableListOf<String>()
            ScreenCapturer(adb, "fixture", backend).use { capturer ->
                assertNotEquals(CaptureMode.MuMu, capturer.benchmark(events::add).second)
                assertTrue(backend.closed)
                assertEquals(1, backend.captures)
                assertEquals(rawCount, adb.calls.count { it.arguments == listOf("exec-out", "screencap") })
                assertTrue(events.any { detail in it && "自动回退" in it })
            }
        }
    }

    @Test fun `inconclusive MuMu validation has a bounded retry budget`() = runBlocking {
        val adb = FakeAdb()
        val flat = validationFrame(dark = true).copy(pixels = IntArray(2) { 0xff101010.toInt() })
        adb.handler = { call ->
            if (call.arguments == listOf("exec-out", "screencap")) rawFrame(flat) else adb.default(call)
        }
        val backend = ValidationBackend(flat)
        val events = mutableListOf<String>()
        ScreenCapturer(adb, "fixture", backend).use { capturer ->
            val (timings, referenceMode) = capturer.benchmark(events::add)
            repeat(3) { assertNull(capturer.retryFastValidation(flat, referenceMode, events::add)) }
            val fallback = ScreenCapturer.FastValidationResult.Fallback(ScreenCapturer.selectCaptureTiming(timings)!!.mode)
            assertEquals(fallback, capturer.retryFastValidation(flat, referenceMode, events::add))
            assertEquals(fallback, capturer.retryFastValidation(flat, referenceMode, events::add))
            capturer.acknowledgeFastValidation()
            assertNull(capturer.retryFastValidation(flat, referenceMode, events::add))
            assertTrue(backend.closed)
            assertEquals(5, backend.captures)
            assertTrue(events.any { "重试上限" in it && "画面方差低" in it })
        }
    }

    @Test fun `deferred MuMu validation restores the benchmark winning PNG mode`() = runTest {
        val flat = validationFrame(dark = true).copy(pixels = IntArray(2) { 0xff101010.toInt() })
        for (rejectEarly in listOf(false, true)) {
            val adb = FakeAdb()
            val backend = ValidationBackend(flat)
            var rawReads = 0
            var nowNanos = 1_000_000_000_000L
            adb.handler = { call ->
                when (call.arguments) {
                    listOf("exec-out", "screencap") -> {
                        nowNanos += if (++rawReads == 5) 700_000_000L else 1_000_000L
                        rawFrame(flat)
                    }
                    listOf("exec-out", "screencap", "-p") -> {
                        nowNanos += 10_000_000L
                        FakeAdb.success(FakeAdb.png())
                    }
                    else -> adb.default(call)
                }
            }
            val dir = Files.createTempDirectory("mumu-deferred-fallback")
            try {
                AdbDeviceService(
                    adb = adb,
                    dataDirectory = dir,
                    gamePackages = emptySet(),
                    onEvent = {},
                    onLost = {},
                    touchFactory = TouchConnectionFactory { _, _, _ -> error("Compatibility mode uses ADB input") },
                    leases = UserResourceLeases(dir.resolve("leases")),
                    expectedBootId = null,
                    verifiedPackageCache = dir.resolve("verified-packages"),
                    backgroundDispatcher = StandardTestDispatcher(testScheduler),
                    clockNanos = { nowNanos },
                    fastCaptureFactory = { _, _, _, _, _ -> backend },
                ).useWithVirtualTime { service ->
                    service.connect("fixture", TouchMode.Compatibility)
                    val ready = (service.state.value as DeviceConnectionState.Ready).device
                    assertEquals(CaptureMode.Raw, ready.selectedMode)
                    assertEquals(CaptureMode.Png, ScreenCapturer.selectCaptureTiming(ready.timing)?.mode)
                    val retries = if (rejectEarly) {
                        backend.frame = flat.copy(width = 1, height = 2)
                        1
                    } else 4
                    repeat(retries - 1) {
                        service.capture()
                        assertEquals(CaptureMode.Raw, (service.state.value as DeviceConnectionState.Ready).device.selectedMode)
                    }
                    service.capture()
                    assertTrue(backend.closed)
                    assertEquals(1 + retries, backend.captures)
                    assertEquals(CaptureMode.Png, (service.state.value as DeviceConnectionState.Ready).device.selectedMode)
                    adb.calls.clear()
                    service.capture()
                    assertEquals(
                        listOf(listOf("exec-out", "screencap", "-p")),
                        adb.calls.filter { it.screenshot }.map { it.arguments },
                    )
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    }

    @Test
    fun `AdbDeviceService keeps Raw until a later frame validates MuMu and falls back on runtime failure`() = runBlocking {
        val adb = FakeAdb()
        var raw = FakeAdb.raw().apply { copyInto(this, destinationOffset = 16, startIndex = 12, endIndex = 16) }
        adb.handler = { call ->
            when {
                !call.screenshot -> adb.default(call)
                "-p" in call.arguments -> AdbResult.Failure(AdbFailureKind.NonZeroExit, "PNG unavailable")
                else -> FakeAdb.success(raw)
            }
        }
        val adbFrame = ScreenCapturer.decodeRaw(FakeAdb.raw())
        var rendererFrame = ScreenCapturer.decodeRaw(raw, timestampMillis = 200L)
        var failMuMu = false
        val events = CopyOnWriteArrayList<String>()
        val lost = CopyOnWriteArrayList<String>()
        val dir = Files.createTempDirectory("mumu-fallback-service")
        try {
            AdbDeviceService(
                adb = adb,
                dataDirectory = dir,
                gamePackages = setOf(FakeAdb.GAME),
                onEvent = { events += it },
                onLost = { lost += it },
                touchFactory = TouchConnectionFactory { _, _, _ ->
                    object : TouchConnection {
                        override val header = MaaTouchHeader(10, 1920, 1080, 255, 123)
                        override val alive = true
                        override suspend fun send(commands: String, durationMillis: Long) {}
                        override fun close() {}
                    }
                },
                leases = UserResourceLeases(dir.resolve("leases")),
                expectedBootId = null,
                verifiedPackageCache = dir.resolve("verified-packages"),
                backgroundDispatcher = Dispatchers.IO,
                clockNanos = System::nanoTime,
                fastCaptureFactory = { _, _, _, _, _ ->
                    object : FastCaptureBackend {
                        override val mode = CaptureMode.MuMu
                        override fun capture(): DeviceFrame {
                            if (failMuMu) throw DeviceOperationException("synthetic mumu renderer disconnect")
                            return rendererFrame
                        }
                        override fun close() {}
                    }
                },
            ).use { service ->
                service.connect("127.0.0.1:16384")
                val ready = service.state.value as DeviceConnectionState.Ready
                assertEquals(CaptureMode.Raw, ready.device.selectedMode)
                assertFalse(ready.device.timing.any { it.mode == CaptureMode.MuMu })
                assertNotEquals(rendererFrame.timestampMillis, service.capture().timestampMillis)
                assertEquals(CaptureMode.Raw, (service.state.value as DeviceConnectionState.Ready).device.selectedMode)

                raw = FakeAdb.raw()
                rendererFrame = adbFrame.copy(timestampMillis = 200L)
                assertNotEquals(rendererFrame.timestampMillis, service.capture().timestampMillis)
                assertEquals(CaptureMode.MuMu, (service.state.value as DeviceConnectionState.Ready).device.selectedMode)
                assertEquals(rendererFrame.timestampMillis, service.capture().timestampMillis)

                failMuMu = true
                val recovered = service.capture()
                assertEquals(adbFrame.width, recovered.width)
                val updated = service.state.value as DeviceConnectionState.Ready
                assertEquals(CaptureMode.Raw, updated.device.selectedMode)
                assertTrue(lost.isEmpty())
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `parseCombinedActionGuard validates boot_id strictly and extracts live foreground package`() {
        val boot = "11111111-2222-3333-4444-555555555555"
        val expectedBoot = UserResourceLeases.canonicalBootId(boot)
        val okOutput = "$boot\n${AdbDeviceService.COMBINED_GUARD_MARKER}\n  mCurrentFocus=Window{abc u0 com.bilibili.priconne/com.bilibili.priconne.MainActivity}\n"
        assertEquals(true to "com.bilibili.priconne", AdbDeviceService.parseCombinedActionGuard(okOutput, expectedBoot))

        val wrongBoot = "99999999-2222-3333-4444-555555555555\n${AdbDeviceService.COMBINED_GUARD_MARKER}\n  mCurrentFocus=Window{abc u0 com.bilibili.priconne/.Main}\n"
        assertNull(AdbDeviceService.parseCombinedActionGuard(wrongBoot, expectedBoot))
        assertNull(AdbDeviceService.parseCombinedActionGuard("invalid-boot\n${AdbDeviceService.COMBINED_GUARD_MARKER}\n", expectedBoot))
        assertNull(AdbDeviceService.parseCombinedActionGuard(boot, expectedBoot))
    }

    @Test
    fun `RawCapturePayload reuses pooled pages and decodes multi-format buffers accurately`() {
        val pool = ArrayDeque<ByteArray>()
        for (format in listOf(1, 2, 5)) {
            val raw = FakeAdb.raw(16, format)
            val payload = RawCapturePayload(pool)
            var pos = 0
            while (pos < raw.size) {
                val chunk = minOf(7, raw.size - pos)
                payload.readPacket(chunk) { dst, off, len ->
                    System.arraycopy(raw, pos, dst, off, len)
                    pos += len
                }
            }
            val frame = payload.decode(99L)
            payload.releasePages()
            assertEquals(1, pool.size)
            val expected = ScreenCapturer.decodeRaw(raw, 99L)
            assertArrayEquals("format=$format", expected.pixels, frame.pixels)
        }
    }

    @Test
    fun `MuMu capture rejects remote ADB servers and fails closed without ADB reference`() = runBlocking {
        assertTrue(AdbServerClient.isLoopbackSocketAddress(InetSocketAddress("127.0.0.1", 5037)))
        assertTrue(AdbServerClient.isLoopbackSocketAddress(InetSocketAddress("localhost", 5037)))
        assertFalse(AdbServerClient.isLoopbackSocketAddress(InetSocketAddress("192.168.1.10", 5037)))
        assertTrue(MuMuDeviceDiscovery.isLoopbackEndpoint("127.0.0.1:16384"))
        assertFalse(MuMuDeviceDiscovery.isLoopbackEndpoint("192.168.1.10:16384"))

        // When both Raw and PNG fail, MuMu MUST NOT be selected without visual cross-validation.
        val brokenAdb = FakeAdb()
        brokenAdb.handler = { call ->
            if (call.screenshot) AdbResult.Failure(AdbFailureKind.NonZeroExit, "screencap unavailable")
            else brokenAdb.default(call)
        }
        val mumuBackend = object : FastCaptureBackend {
            override val mode = CaptureMode.MuMu
            var closed = false
            override fun capture() = DeviceFrame(2, 1, intArrayOf(0xff112233.toInt(), 0xff445566.toInt()), 1L)
            override fun close() { closed = true }
        }
        val events = mutableListOf<String>()
        var threw = false
        try {
            ScreenCapturer(brokenAdb, "fixture", mumuBackend).use { it.benchmark(events::add) }
        } catch (_: DeviceOperationException) {
            threw = true
        }
        assertTrue("Benchmark must fail closed when no ADB reference frame exists", threw)
        assertTrue("Unvalidated MuMu backend must be closed", mumuBackend.closed)
    }

    @Test
    fun `interrupted close disconnects an idle native handle on the caller thread`() {
        var disconnectedOn: Thread? = null
        val library = object : NemuIpcLibrary {
            override fun nemu_connect(path: WString, index: Int) = 7
            override fun nemu_disconnect(handle: Int) {
                disconnectedOn = Thread.currentThread()
                Thread.interrupted()
            }
            override fun nemu_capture_display(
                handle: Int, displayId: Int, bufferSize: Int,
                width: IntByReference, height: IntByReference, pixels: Pointer?,
            ) = error("No capture expected")
        }
        MuMuRendererCapture.Session(library, 7, 0).use { session ->
            val caller = Thread.currentThread()
            caller.interrupt()
            try {
                session.close()
                assertSame(caller, disconnectedOn)
                assertTrue(caller.isInterrupted)
            } finally {
                Thread.interrupted()
            }
        }
    }

    @Test
    fun `stalled native capture does not block close and disconnects once unwound`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cleanupDone = CountDownLatch(1)
        val disconnected = AtomicInteger(0)
        var disconnectedOn: Thread? = null
        val stalledLib = object : NemuIpcLibrary {
            override fun nemu_connect(path: WString, index: Int) = 7
            override fun nemu_disconnect(handle: Int) {
                disconnectedOn = Thread.currentThread()
                disconnected.incrementAndGet()
                cleanupDone.countDown()
            }
            override fun nemu_capture_display(
                handle: Int, displayId: Int, bufferSize: Int,
                width: IntByReference, height: IntByReference, pixels: Pointer?,
            ): Int {
                width.value = 2; height.value = 1
                if (bufferSize == 0 || pixels == null) return 0
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                return 1
            }
        }
        val session = MuMuRendererCapture.Session(stalledLib, 7, 0)
        val captureThread = Thread { runCatching { session.capture() } }.apply { start() }
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val closeStart = System.nanoTime()
            session.close()
            session.close()
            val closeMillis = (System.nanoTime() - closeStart) / 1_000_000
            assertTrue("close() must return while capture is blocked (took ${closeMillis}ms)", closeMillis < 1_500L)
            assertEquals(0, disconnected.get())
        } finally {
            release.countDown()
            captureThread.join(3_000)
        }
        assertTrue(cleanupDone.await(3, TimeUnit.SECONDS))
        assertNotSame(captureThread, disconnectedOn)
        assertEquals(1, disconnected.get())
    }

    @Test
    fun `three-mode recovery falls through MuMu and failing Raw to healthy Png`() = runBlocking {
        val adb = FakeAdb()
        val adbFrame = ScreenCapturer.decodeRaw(FakeAdb.raw())
        var failMuMu = false
        var failRaw = false
        adb.handler = { call ->
            if (failRaw && call.screenshot && "-p" !in call.arguments) {
                AdbResult.Failure(AdbFailureKind.Timeout, "raw stalled")
            } else {
                adb.default(call)
            }
        }
        val lost = CopyOnWriteArrayList<String>()
        val dir = Files.createTempDirectory("mumu-three-mode")
        try {
            AdbDeviceService(
                adb = adb,
                dataDirectory = dir,
                gamePackages = setOf(FakeAdb.GAME),
                onEvent = {},
                onLost = { lost += it },
                touchFactory = TouchConnectionFactory { _, _, _ ->
                    object : TouchConnection {
                        override val header = MaaTouchHeader(10, 1920, 1080, 255, 123)
                        override val alive = true
                        override suspend fun send(commands: String, durationMillis: Long) {}
                        override fun close() {}
                    }
                },
                leases = UserResourceLeases(dir.resolve("leases")),
                expectedBootId = null,
                verifiedPackageCache = dir.resolve("verified-packages"),
                backgroundDispatcher = Dispatchers.IO,
                clockNanos = System::nanoTime,
                fastCaptureFactory = { _, _, _, _, _ ->
                    object : FastCaptureBackend {
                        override val mode = CaptureMode.MuMu
                        override fun capture(): DeviceFrame {
                            if (failMuMu) throw DeviceOperationException("mumu failed")
                            return DeviceFrame(adbFrame.width, adbFrame.height, adbFrame.pixels.copyOf(), 200L)
                        }
                        override fun close() {}
                    }
                },
            ).use { service ->
                service.connect("127.0.0.1:16384")
                assertEquals(CaptureMode.MuMu, (service.state.value as DeviceConnectionState.Ready).device.selectedMode)
                failMuMu = true
                failRaw = true
                val recovered = service.capture()
                assertEquals(adbFrame.width, recovered.width)
                assertEquals(CaptureMode.Png, (service.state.value as DeviceConnectionState.Ready).device.selectedMode)
                assertTrue(lost.isEmpty())
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `MuMu 15 emulators array JSON, deep nx_device root resolution, and version-aware DLL fallthrough`() {
        val tempRoot = Files.createTempDirectory("mumu15-coexist-test")
        try {
            val dll12 = tempRoot.resolve("nx_device/12.0/shell/sdk/external_renderer_ipc.dll")
            val dll15 = tempRoot.resolve("nx_device/15.0/shell/sdk/external_renderer_ipc.dll")
            val managerNxMain = tempRoot.resolve("nx_main/MuMuManager.exe")
            val managerNested15 = tempRoot.resolve("nx_device/15.0/shell/MuMuManager.exe")
            val adbNested15 = tempRoot.resolve("nx_device/15.0/shell/adb.exe")
            val process15 = tempRoot.resolve("nx_device/15.0/shell/MuMuNxDevice.exe")
            Files.createDirectories(dll12.parent)
            Files.createDirectories(dll15.parent)
            Files.createDirectories(managerNxMain.parent)
            Files.writeString(dll12, "stub12")
            Files.writeString(dll15, "stub15")
            Files.writeString(managerNxMain, "stub")
            Files.writeString(managerNested15, "stub")
            Files.writeString(adbNested15, "stub")
            Files.writeString(process15, "stub")

            // Deep MuMu 15 process path must discover both nx_main/MuMuManager.exe and nested manager,
            // and both resolve to the exact same install root.
            val managers = MuMuDeviceDiscovery.candidateManagers(adbNested15, listOf(process15))
            assertTrue(managers.contains(managerNxMain.toAbsolutePath().normalize()))
            assertEquals(tempRoot.toAbsolutePath().normalize(), MuMuRendererCapture.resolveInstallRoot(managerNxMain))
            assertEquals(tempRoot.toAbsolutePath().normalize(), MuMuRendererCapture.resolveInstallRoot(managerNested15))

            // MuMu 15 {"error_code":0,"emulators":[...]} array format + string index
            val mumu15Json = """
                {
                  "error_code": 0,
                  "emulators": [
                    {
                      "index": "0",
                      "name": "MuMuPlayer-15.0-0",
                      "is_process_started": true,
                      "is_android_started": true,
                      "adb_host_ip": "127.0.0.1",
                      "adb_port": 16384
                    },
                    {
                      "index": "1",
                      "name": "MuMuPlayer-15.0-1",
                      "is_process_started": true,
                      "is_android_started": false,
                      "adb_host_ip": "127.0.0.1",
                      "adb_port": 16416
                    }
                  ]
                }
            """.trimIndent()
            assertEquals(setOf("127.0.0.1:16384"), MuMuDeviceDiscovery.endpoints(mumu15Json))
            assertEquals(
                listOf(MuMuInstanceBinding("127.0.0.1:16384", 0, managerNxMain)),
                MuMuDeviceDiscovery.instanceBindings(mumu15Json, managerNxMain),
            )
            // Root error_code != 0 and non-numeric error_code both fail closed across all JSON shapes.
            assertTrue(
                MuMuDeviceDiscovery.instanceBindings(
                    """{"error_code": 1, "emulators": [{"index":"0","adb_host_ip":"127.0.0.1","adb_port":16384,"is_process_started":true,"is_android_started":true}]}""",
                    managerNxMain,
                ).isEmpty(),
            )
            assertTrue(
                MuMuDeviceDiscovery.instanceBindings(
                    """{"error_code": "ERR", "emulators": [{"index":"0","adb_host_ip":"127.0.0.1","adb_port":16384,"is_process_started":true,"is_android_started":true}]}""",
                    managerNxMain,
                ).isEmpty(),
            )
            assertTrue(
                MuMuDeviceDiscovery.instanceBindings(
                    """{"error_code": 17, "0": {"adb_host_ip":"127.0.0.1","adb_port":16384,"is_process_started":true,"is_android_started":true}}""",
                    managerNxMain,
                ).isEmpty(),
            )
            assertTrue(
                MuMuDeviceDiscovery.endpoints(
                    """{"error_code": 17, "0": {"adb_host_ip":"127.0.0.1","adb_port":16384,"is_process_started":true,"is_android_started":true}}""",
                ).isEmpty(),
            )

            // Coexisting 12.0 & 15.0 DLLs: Android 15 prioritizes 15.0 first; Android 12 prioritizes 12.0 first.
            val pathsFor15 = MuMuRendererCapture.candidateDllPaths(tempRoot, androidRelease = "15")
            assertTrue(pathsFor15.indexOf(dll15.toAbsolutePath().normalize()) < pathsFor15.indexOf(dll12.toAbsolutePath().normalize()))
            val pathsFor12 = MuMuRendererCapture.candidateDllPaths(tempRoot, androidRelease = "12")
            assertTrue(pathsFor12.indexOf(dll12.toAbsolutePath().normalize()) < pathsFor12.indexOf(dll15.toAbsolutePath().normalize()))

            // Fallthrough across multiple DLLs: if the first DLL fails nemu_connect (returns 0), the second succeeds.
            val tried = mutableListOf<Path>()
            val events = mutableListOf<String>()
            val opened = MuMuRendererCapture.openFirstWorking(
                installRoot = tempRoot,
                dllPaths = listOf(dll12, dll15),
                instanceIndex = 0,
                expectedSize = 2 to 1,
                androidRelease = "15",
                loadLibrary = { path ->
                    tried.add(path)
                    object : NemuIpcLibrary {
                        override fun nemu_connect(folder: WString, index: Int): Int = if (path == dll15) 99 else 0
                        override fun nemu_disconnect(handle: Int) {}
                        override fun nemu_capture_display(
                            handle: Int, displayId: Int, bufferSize: Int,
                            width: IntByReference, height: IntByReference, pixels: Pointer?,
                        ): Int {
                            width.value = 2; height.value = 1
                            return 0
                        }
                    }
                },
                onEvent = events::add,
            )
            assertNotNull(opened)
            opened!!.close()
            assertEquals(listOf(dll12, dll15), tried)
            assertTrue(events.any { "Android 15" in it })
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `AdbLocator discovers deep MuMu 15 and other emulator ADB binaries`() {
        val tempRoot = Files.createTempDirectory("multi-emu-adb-test")
        try {
            val mumuProcess = tempRoot.resolve("MuMu/nx_device/15.0/shell/MuMuNxDevice.exe")
            val mumuAdb = tempRoot.resolve("MuMu/nx_main/adb.exe")
            val bsProcess = tempRoot.resolve("BlueStacks/HD-Player.exe")
            val bsAdb = tempRoot.resolve("BlueStacks/HD-Adb.exe")
            val noxProcess = tempRoot.resolve("Nox/bin/Nox.exe")
            val noxAdb = tempRoot.resolve("Nox/bin/nox_adb.exe")
            Files.createDirectories(mumuProcess.parent)
            Files.createDirectories(mumuAdb.parent)
            Files.createDirectories(bsProcess.parent)
            Files.createDirectories(noxProcess.parent)
            Files.writeString(mumuAdb, "stub")
            Files.writeString(bsAdb, "stub")
            Files.writeString(noxAdb, "stub")

            val candidates = AdbLocator.vendorCandidates(listOf(mumuProcess, bsProcess, noxProcess))
            assertTrue(candidates.contains(mumuAdb.toAbsolutePath().normalize()))
            assertTrue(candidates.contains(bsAdb.toAbsolutePath().normalize()))
            assertTrue(candidates.contains(noxAdb.toAbsolutePath().normalize()))

            // Vendor isolation: non-MuMu process must not discover MuMu binaries or managers.
            val bsOnly = AdbLocator.vendorCandidates(listOf(bsProcess))
            assertFalse(bsOnly.contains(mumuAdb.toAbsolutePath().normalize()))
            assertFalse(bsOnly.contains(noxAdb.toAbsolutePath().normalize()))
            val mumuManager = tempRoot.resolve("MuMu/nx_main/MuMuManager.exe")
            Files.writeString(mumuManager, "stub")
            assertTrue(MuMuDeviceDiscovery.candidateManagers(bsAdb, listOf(bsProcess, noxProcess)).isEmpty())
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `DeviceOffline followed by Raw retry Timeout falls back to healthy Png without losing session`() = runBlocking {
        val adb = FakeAdb()
        var rawPhase = 0
        adb.handler = { call ->
            if (call.screenshot && "-p" !in call.arguments) {
                when (rawPhase) {
                    1 -> { rawPhase = 2; AdbResult.Failure(AdbFailureKind.DeviceOffline, "transient offline") }
                    2 -> AdbResult.Failure(AdbFailureKind.Timeout, "raw retry timed out")
                    else -> adb.default(call)
                }
            } else {
                adb.default(call)
            }
        }
        val lost = CopyOnWriteArrayList<String>()
        val dir = Files.createTempDirectory("raw-offline-timeout-png")
        try {
            AdbDeviceService(
                adb = adb,
                dataDirectory = dir,
                gamePackages = setOf(FakeAdb.GAME),
                onEvent = {},
                onLost = { lost += it },
                touchFactory = TouchConnectionFactory { _, _, _ ->
                    object : TouchConnection {
                        override val header = MaaTouchHeader(10, 1920, 1080, 255, 123)
                        override val alive = true
                        override suspend fun send(commands: String, durationMillis: Long) {}
                        override fun close() {}
                    }
                },
                leases = UserResourceLeases(dir.resolve("leases")),
                expectedBootId = null,
                verifiedPackageCache = dir.resolve("verified-packages"),
                backgroundDispatcher = Dispatchers.IO,
                clockNanos = System::nanoTime,
            ).use { service ->
                service.connect("127.0.0.1:16384")
                assertEquals(CaptureMode.Raw, (service.state.value as DeviceConnectionState.Ready).device.selectedMode)
                rawPhase = 1
                val frame = service.capture()
                assertEquals(2, frame.width)
                assertEquals(CaptureMode.Png, (service.state.value as DeviceConnectionState.Ready).device.selectedMode)
                assertTrue(lost.isEmpty())
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}

package com.landosol.toolbox.desktop.device

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

class AdbServerClientTest {
    private fun client(server: ServerSocket) = AdbServerClient(InetSocketAddress("127.0.0.1", server.localPort))
    private fun Socket.request(): String {
        soTimeout = 3000
        val length = getInputStream().readNBytes(4).toString(Charsets.US_ASCII).toInt(16)
        return getInputStream().readNBytes(length).toString(Charsets.UTF_8)
    }
    private fun Socket.send(value: String) { getOutputStream().write(value.toByteArray()); getOutputStream().flush() }
    private fun Socket.message(value: String) { val data = value.toByteArray(); send("OKAY%04x".format(data.size)); getOutputStream().write(data) }
    private fun Socket.packet(id: Int, value: ByteArray) {
        val data = ByteBuffer.allocate(5 + value.size).order(ByteOrder.LITTLE_ENDIAN).put(id.toByte()).putInt(value.size).put(value).array()
        // Deliberately fragment headers and UTF-8/binary payloads across TCP writes.
        data.forEach { getOutputStream().write(it.toInt()) }; getOutputStream().flush()
    }

    @Test fun shellV2PreservesBinaryStderrExitAndUsesNoChildProcess() = runBlocking {
        ServerSocket(0).use { server ->
            val output = byteArrayOf(0, 13, 10, -1, 42)
            val peer = async(Dispatchers.IO) {
                repeat(2) { attempt -> server.accept().use { socket ->
                    assertEquals("host:transport:fixture", socket.request()); socket.send("OKAY")
                    assertEquals("shell,v2,raw:'echo' '中文 空格' 'a'\\''b'", socket.request()); socket.send("OKAY")
                    assertArrayEquals(byteArrayOf(4, 0, 0, 0, 0), socket.getInputStream().readNBytes(5))
                    socket.packet(1, output)
                    socket.packet(2, "diagnostic\r\n".toByteArray())
                    socket.packet(3, byteArrayOf(if (attempt == 0) 0 else 7))
                } }
            }
            ProcessAdbExecutor("must-not-launch", AdbProcessFactory { error("unexpected process") }, client(server)).use { adb ->
                val success = adb.shell("fixture", listOf("echo", "中文 空格", "a'b")) as AdbResult.Success
                assertArrayEquals(output, success.stdout); assertEquals("diagnostic\n", success.stderr)
                assertEquals(AdbFailureKind.NonZeroExit, (adb.shell("fixture", listOf("echo", "中文 空格", "a'b")) as AdbResult.Failure).kind)
            }
            peer.await()
        }
    }

    @Test fun screenshotRawAndPngRetainAllBytesWithoutProcesses() = runBlocking {
        ServerSocket(0).use { server ->
            val peer = async(Dispatchers.IO) {
                for ((request, bytes) in listOf("shell,v2,raw:'screencap'" to FakeAdb.raw(), "shell,v2,raw:'screencap' '-p'" to FakeAdb.png())) {
                    server.accept().use { socket ->
                        assertEquals("host:transport:fixture", socket.request()); socket.send("OKAY")
                        assertEquals(request, socket.request()); socket.send("OKAY")
                        socket.getInputStream().readNBytes(5)
                        socket.packet(1, bytes); socket.packet(3, byteArrayOf(0))
                    }
                }
                server.accept().use { socket ->
                    socket.request(); socket.send("OKAY"); socket.request(); socket.send("OKAY")
                    socket.getInputStream().readNBytes(5)
                    // A failing shell can write a partial frame before reporting the real error.
                    socket.packet(1, byteArrayOf(1, 2))
                    socket.packet(2, "screencap failed".toByteArray()); socket.packet(3, byteArrayOf(1))
                }
            }
            ProcessAdbExecutor("must-not-launch", AdbProcessFactory { error("unexpected process") }, client(server)).use { adb ->
                val capturer = ScreenCapturer(adb, "fixture")
                assertEquals(2, capturer.capture(CaptureMode.Raw).width)
                assertEquals(2, capturer.capture(CaptureMode.Png).width)
                val failure = runCatching { capturer.capture(CaptureMode.Raw) }.exceptionOrNull() as DeviceOperationException
                assertEquals(AdbFailureKind.NonZeroExit, failure.adbFailure)
                assertTrue(failure.message.orEmpty().contains("screencap failed"))
            }
            peer.await()
        }
    }

    @Test fun rawPixelsCrossPageAndUnalignedShellPacketBoundaries() = runBlocking {
        val width = 257
        val height = 71
        val expected = IntArray(width * height) { it * 16_777_619 }
        val frame = ByteBuffer.allocate(16 + expected.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        frame.putInt(width).putInt(height).putInt(5).putInt(0x07060504)
        for (color in expected) frame.putInt(color)
        ServerSocket(0).use { server ->
            val peer = async(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.request(); socket.send("OKAY"); socket.request(); socket.send("OKAY")
                    socket.getInputStream().readNBytes(5)
                    val lengths = listOf(3, 9, 0, 5, 65_511, frame.capacity() - 65_528)
                    var offset = 0
                    val output = socket.getOutputStream()
                    for (length in lengths) {
                        val header = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN).put(1.toByte()).putInt(length)
                        output.write(header.array())
                        output.write(frame.array(), offset, length)
                        offset += length
                        if (offset == 3) socket.packet(2, "note\r\n".toByteArray())
                    }
                    socket.packet(3, byteArrayOf(0))
                }
            }
            ProcessAdbExecutor("unused", AdbProcessFactory { error("unexpected process") }, client(server)).use { adb ->
                val result = ScreenCapturer(adb, "fixture").capture(CaptureMode.Raw)
                assertEquals(width, result.width); assertEquals(height, result.height)
                assertArrayEquals(expected, result.pixels)
            }
            peer.await()
        }
    }

    @Test fun truncatedAndOversizedRawPacketsRemainTransportErrors() = runBlocking {
        ServerSocket(0).use { server ->
            val peer = async(Dispatchers.IO) {
                for (length in listOf(32, 16 * 1024 * 1024 + 1)) server.accept().use { socket ->
                    socket.request(); socket.send("OKAY"); socket.request(); socket.send("OKAY")
                    socket.getInputStream().readNBytes(5)
                    val header = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN).put(1.toByte()).putInt(length)
                    socket.getOutputStream().write(header.array())
                    if (length == 32) socket.getOutputStream().write(byteArrayOf(1, 2))
                }
            }
            ProcessAdbExecutor("unused", AdbProcessFactory { error("unexpected process") }, client(server)).use { adb ->
                val capturer = ScreenCapturer(adb, "fixture")
                for (expected in listOf("数据帧不完整", "数据帧长度无效")) {
                    val error = runCatching { capturer.capture(CaptureMode.Raw) }.exceptionOrNull() as DeviceOperationException
                    assertEquals(AdbFailureKind.ConnectionRefused, error.adbFailure)
                    assertTrue(error.message.orEmpty().contains(expected))
                }
            }
            peer.await()
        }
    }

    @Test fun hostCommandsAndProtocolFailuresAreNotRetriedThroughProcesses() = runBlocking {
        ServerSocket(0).use { server ->
            val commands = listOf("host:devices-l", "host-serial:fixture:get-state", "host:connect:127.0.0.1:5555", "host:disconnect:127.0.0.1:5555", "host:transport:fixture")
            val peer = async(Dispatchers.IO) {
                commands.forEachIndexed { index, request -> server.accept().use { socket ->
                    assertEquals(request, socket.request())
                    when(index) {
                        0 -> socket.message("fixture device model:Fixture\n")
                        1 -> socket.message("device")
                        2 -> socket.message("failed to connect to 127.0.0.1:5555")
                        3 -> socket.message("disconnected 127.0.0.1:5555")
                        else -> { socket.send("FAIL000e"); socket.send("device offline") }
                    }
                } }
            }
            ProcessAdbExecutor("must-not-launch", AdbProcessFactory { error("unexpected process") }, client(server)).use { adb ->
                assertEquals(1, DeviceParsers.devices((adb.execute(listOf("devices", "-l")) as AdbResult.Success).text()).size)
                assertEquals("device", (adb.execute(listOf("get-state"), "fixture") as AdbResult.Success).text())
                assertEquals(AdbFailureKind.ConnectionRefused, (adb.execute(listOf("connect", "127.0.0.1:5555")) as AdbResult.Failure).kind)
                assertEquals("disconnected 127.0.0.1:5555", (adb.execute(listOf("disconnect", "127.0.0.1:5555")) as AdbResult.Success).text())
                assertEquals(AdbFailureKind.DeviceOffline, (adb.shell("fixture", listOf("getprop")) as AdbResult.Failure).kind)
            }
            peer.await()
        }
    }

    @Test fun timeoutCancellationAndCloseReleaseBlockedSockets() = runBlocking {
        for (stop in listOf("timeout", "cancel", "close")) {
            ServerSocket(0).use { server ->
                val entered = CompletableDeferred<Unit>()
                val peer = async(Dispatchers.IO) {
                    server.accept().use { socket ->
                        assertEquals("host:devices-l", socket.request()); entered.complete(Unit)
                        assertEquals(-1, socket.getInputStream().read())
                    }
                }
                val adb = ProcessAdbExecutor("must-not-launch", AdbProcessFactory { error("unexpected process") }, client(server))
                try {
                    val waiting = async { adb.execute(listOf("devices", "-l"), timeoutMillis = if (stop == "timeout") 150 else 10000) }
                    entered.await()
                    when(stop) {
                        "timeout" -> assertEquals(AdbFailureKind.Timeout, (waiting.await() as AdbResult.Failure).kind)
                        "cancel" -> withTimeout(1000) { waiting.cancelAndJoin() }
                        "close" -> { adb.close(); withTimeout(1000) { assertTrue(waiting.await() is AdbResult.Failure) } }
                    }
                    withTimeout(1000) { peer.await() }
                } finally { adb.close() }
            }
        }
    }

    @Test fun truncatedShellPacketDoesNotReportSuccessOrRetry() = runBlocking {
        ServerSocket(0).use { server ->
            val calls = AtomicInteger()
            val peer = async(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.request(); socket.send("OKAY"); socket.request(); socket.send("OKAY")
                    socket.getInputStream().readNBytes(5)
                    socket.getOutputStream().write(byteArrayOf(1, 5, 0, 0, 0, 42))
                }
            }
            ProcessAdbExecutor("unused", AdbProcessFactory { calls.incrementAndGet(); error("no retry") }, client(server)).use { adb ->
                assertTrue(adb.shell("fixture", listOf("echo")) is AdbResult.Failure)
            }
            assertEquals(0, calls.get()); peer.await()
        }
    }

    @Test fun rejectedShellV2FallsBackOnceAndLegacyShellPreservesCommandExit() = runBlocking {
        ServerSocket(0).use { server ->
            server.soTimeout = 3000
            val peer = async(Dispatchers.IO) {
                for ((rejection, output) in listOf(
                    "unknown service" to "中文\r\n\r\n__LIMINGJIE_ADB_EXIT__0\r\n",
                    "protocol fault" to "\n__LIMINGJIE_ADB_EXIT__1\n",
                    "" to "partial output without exit status",
                )) {
                    server.accept().use { socket ->
                        assertEquals("host:transport:fixture", socket.request()); socket.send("OKAY")
                        assertEquals("shell,v2,raw:'getprop'", socket.request())
                        socket.send("FAIL%04x".format(rejection.length) + rejection)
                    }
                    server.accept().use { socket ->
                        assertEquals("host:transport:fixture", socket.request()); socket.send("OKAY")
                        assertTrue(socket.request().startsWith("shell:('getprop'\n); printf"))
                        socket.send("OKAY$output")
                    }
                }
            }
            ProcessAdbExecutor("must-not-launch", AdbProcessFactory { error("unexpected process") }, client(server)).use { adb ->
                assertEquals("中文\n", (adb.shell("fixture", listOf("getprop")) as AdbResult.Success).text())
                assertEquals(AdbResult.Failure(AdbFailureKind.NonZeroExit, "adb 退出码 1"),
                    adb.shell("fixture", listOf("getprop")))
                assertEquals(AdbFailureKind.ConnectionRefused, (adb.shell("fixture", listOf("getprop")) as AdbResult.Failure).kind)
            }
            peer.await()
        }
    }

    @Test fun rejectedShellV2UsesBinaryExecForRawAndPngCapture() = runBlocking {
        ServerSocket(0).use { server ->
            server.soTimeout = 3000
            val peer = async(Dispatchers.IO) {
                for ((command, data) in listOf("'screencap'" to FakeAdb.raw(), "'screencap' '-p'" to FakeAdb.png())) {
                    server.accept().use { socket ->
                        socket.request(); socket.send("OKAY")
                        assertEquals("shell,v2,raw:$command", socket.request())
                        socket.send("FAIL000funknown service")
                    }
                    server.accept().use { socket ->
                        assertEquals("host:transport:fixture", socket.request()); socket.send("OKAY")
                        assertEquals("exec:$command", socket.request()); socket.send("OKAY")
                        socket.getOutputStream().write(data)
                    }
                }
            }
            ProcessAdbExecutor("must-not-launch", AdbProcessFactory { error("unexpected process") }, client(server)).use { adb ->
                val capturer = ScreenCapturer(adb, "fixture")
                assertEquals(2, capturer.capture(CaptureMode.Raw).width)
                assertArrayEquals(intArrayOf(0x44112233, 0x7f556677), capturer.capture(CaptureMode.Png).pixels)
            }
            peer.await()
        }
    }
}

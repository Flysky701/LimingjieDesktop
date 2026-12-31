package com.landosol.toolbox.desktop.device

import com.landosol.toolbox.desktop.platform.UserResourceLeases
import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList

class LdPlayerRendererCaptureTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun localAliasesSelectTheMatchingStartedInstance() {
        val instances = LdPlayerDeviceDiscovery.runningInstances("""
            0,雷电,10,20,1,101,102,1920,1080,320
            2,自定义,名称,30,40,1,201,202,1280,720,240
            3,启动中,50,60,0,301,-1,1280,720,240
        """.trimIndent())
        for (serial in listOf("127.0.0.1:5559", "localhost:5559", "emulator-5558")) {
            val selected = instances.single { it.index == LdPlayerDeviceDiscovery.instanceIndex(serial) }
            assertEquals(201, selected.playerPid)
            assertEquals(1280 to 720, selected.width to selected.height)
        }
        assertNull(instances.last().playerPid)
        assertNull(LdPlayerDeviceDiscovery.instanceIndex("192.168.1.1:5559"))
        assertNull(LdPlayerDeviceDiscovery.instanceIndex("127.0.0.1:5558"))
    }

    fun interface Read : Callback { fun invoke(handle: Pointer): Pointer? }
    fun interface Release : Callback { fun invoke(handle: Pointer) }

    // Exercise the actual JNA virtual calls against a tiny SDK stand-in, without an emulator.
    private class FakeSdk : LdPlayerRendererCapture.Screenshots {
        val data = Memory(12)
        val table = Memory(3L * Native.POINTER_SIZE)
        val handle = Memory(Native.POINTER_SIZE.toLong())
        var captures = 0
        var releases = 0
        var fail = false
        val read = Read { captures++; if (fail) null else data }
        val release = Release { if (it == handle) releases++ }
        override fun CreateScreenShotInstance(index: Int, playerPid: Int): Pointer {
            assertEquals(2, index)
            assertEquals(ProcessHandle.current().pid().toInt(), playerPid)
            table.setPointer(Native.POINTER_SIZE.toLong(), CallbackReference.getFunctionPointer(read))
            table.setPointer(2L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(release))
            handle.setPointer(0, table)
            return handle
        }
        fun session(rotated: Boolean) = LdPlayerRendererCapture.Session(this, 2, ProcessHandle.current(), 2, 2, rotated)
    }

    @Test fun borrowedBgrIsPacedAndCopiedToIndependentFramesInBothOrientations() {
        val sdk = FakeSdk()
        val bytes = byteArrayOf(3, 2, 1, 6, 5, 4, 9, 8, 7, -1, 11, 10)
        val expected = intArrayOf(0xff070809.toInt(), 0xff0a0bff.toInt(), 0xff010203.toInt(), 0xff040506.toInt())
        for (rotated in listOf(false, true)) {
            sdk.data.write(0, bytes, 0, bytes.size)
            val session = sdk.session(rotated)
            val start = System.nanoTime()
            session.use {
                val first = it.capture()
                sdk.data.clear()
                val next = it.capture()
                assertTrue(System.nanoTime() - start >= 115_000_000L)
                assertNotSame(first.pixels, next.pixels)
                assertArrayEquals(if (rotated) expected.reversedArray() else expected, first.pixels)
                assertArrayEquals(IntArray(4) { 0xff000000.toInt() }, next.pixels)
            }
            session.close()
        }
        assertEquals(4, sdk.captures)
        assertEquals(2, sdk.releases)
    }

    @Test fun validatedLdPlayerWinsOverFasterAdbAndRecoversOnReadFailure() = runBlocking {
        val dir = folder.root.toPath()
        val adb = FakeAdb()
        val frame = ScreenCapturer.decodeRaw(FakeAdb.raw())
        val sdk = FakeSdk()
        sdk.data.write(0, byteArrayOf(0x33, 0x22, 0x11, 0x77, 0x66, 0x55), 0, 6)
        val events = CopyOnWriteArrayList<String>()
        AdbDeviceService(
            adb, dir, setOf(FakeAdb.GAME), events::add, {}, MaaTouchConnection, UserResourceLeases(dir.resolve("leases")),
            null, dir.resolve("verified-packages"), Dispatchers.IO, System::nanoTime,
            fastCaptureFactory = { _, _, _, _, _ -> LdPlayerRendererCapture.Session(sdk, 2, ProcessHandle.current(), 2, 1, false) },
        ).use { service ->
            service.connect("emulator-5558", TouchMode.Compatibility)
            fun selected() = (service.state.value as DeviceConnectionState.Ready).device.selectedMode
            assertEquals(CaptureMode.LdPlayer, selected())
            val reads = adb.calls.count { it.screenshot }
            assertEquals(0xff112233.toInt(), service.capture().pixels.first())
            assertEquals(reads, adb.calls.count { it.screenshot })
            sdk.fail = true
            assertArrayEquals(frame.pixels, service.capture().pixels)
            assertFalse(selected().isRenderer)
            assertTrue(events.any { "截图已恢复" in it })
        }
        assertEquals(1, sdk.releases)
    }
}

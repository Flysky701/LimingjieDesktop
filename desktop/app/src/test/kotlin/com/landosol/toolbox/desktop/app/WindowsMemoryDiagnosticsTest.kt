package com.landosol.toolbox.desktop.app

import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.desktop.platform.WindowsMemorySnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WindowsMemoryDiagnosticsTest {
    @Test
    fun `native linkage failure is logged once and only stops the monitor`() = runTest {
        val tag = "MemoryMonitorLinkageTest"
        var samples = 0
        coroutineScope {
            val monitor = monitorWindowsMemory(tag) {
                samples++
                throw UnsatisfiedLinkError("injected native sampler")
            }
            monitor.join()
            assertTrue(isActive)
            assertFalse(monitor.isCancelled)
            assertEquals(1, samples)
        }
        val log = AppLogger.snapshot().decodeToString()
        assertEquals(1, log.lineSequence().count { "$tag: Windows 内存采样不可用，已停止监视。" in it })
        assertTrue(log.contains("UnsatisfiedLinkError: injected native sampler"))
    }

    @Test
    fun `sampling cancellation is rethrown`() = runTest {
        val cancellation = CancellationException("cancel sampler")
        var cause: Throwable? = null
        val monitor = monitorWindowsMemory("MemoryMonitorCancellationTest") { throw cancellation }
        monitor.invokeOnCompletion { cause = it }
        monitor.join()
        assertTrue(monitor.isCancelled)
        assertSame(cancellation, cause)
    }

    @Test
    fun `recoverable sampling exception retries on the next interval`() = runTest {
        var samples = 0
        val monitor = monitorWindowsMemory("MemoryMonitorRetryTest") {
            if (++samples == 1) throw IllegalStateException("temporary sampling failure")
            WindowsMemorySnapshot(8L shl 30, 4L shl 30, 2L shl 30, 8L shl 20, 20, 3L shl 20)
        }
        runCurrent()
        assertEquals(1, samples)
        assertTrue(monitor.isActive)
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(2, samples)
        val log = AppLogger.snapshot().decodeToString()
        assertTrue(log.contains("进程专用内存 8 MiB，句柄 20，JVM 直接缓冲区 3 MiB"))
        assertTrue(monitor.isActive)
        monitor.cancelAndJoin()
    }
}

package com.landosol.toolbox.desktop.platform

import com.sun.jna.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowsMemoryStatusTest {
    @Test
    fun `missing management classes disable only the direct buffer probe`() {
        var calls = 0
        val probe = DirectBufferMemoryProbe {
            calls++
            throw NoClassDefFoundError("java/lang/management/BufferPoolMXBean")
        }

        assertNull(probe.memoryUsed())
        assertNull(probe.memoryUsed())
        assertEquals(1, calls)
    }

    @Test
    fun `native snapshot reports usable memory counters on Windows`() {
        val snapshot = WindowsMemoryStatus.snapshot()
        if (Platform.isWindows()) {
            assertNotNull(snapshot)
            requireNotNull(snapshot)
            assertTrue(snapshot.totalPageFileBytes > 0)
            assertTrue(snapshot.availPageFileBytes in 0..snapshot.totalPageFileBytes)
            assertTrue(snapshot.availPhysicalBytes >= 0)
            assertTrue(requireNotNull(snapshot.privateBytes) > 0)
            assertTrue(requireNotNull(snapshot.handleCount) > 0)
            assertTrue(requireNotNull(snapshot.directBufferBytes) >= 0)
            assertNull(WindowsMemoryStatus.snapshot(-1)?.privateBytes)
        } else {
            assertNull(snapshot)
        }
    }

    @Test
    fun `warning uses commit headroom and honors the cooldown through recovery`() {
        val warning = LowCommitMemoryWarning(thresholdBytes = 200, cooldownMillis = 300)
        val atThreshold = WindowsMemorySnapshot(400, 200, 0)
        val low = atThreshold.copy(availPageFileBytes = 199, availPhysicalBytes = 300)

        assertFalse(warning.shouldWarn(atThreshold, 0))
        assertTrue(warning.shouldWarn(low, 10))
        assertFalse(warning.shouldWarn(atThreshold, 20))
        assertFalse(warning.shouldWarn(low, 309))
        assertTrue(warning.shouldWarn(low, 310))
        assertFalse(warning.shouldWarn(low, 311))
    }
}

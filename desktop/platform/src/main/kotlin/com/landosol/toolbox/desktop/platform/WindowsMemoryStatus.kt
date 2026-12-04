package com.landosol.toolbox.desktop.platform

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase

data class WindowsMemorySnapshot(
    val totalPageFileBytes: Long,
    val availPageFileBytes: Long,
    val availPhysicalBytes: Long,
)

object WindowsMemoryStatus {
    fun snapshot(): WindowsMemorySnapshot? {
        if (!Platform.isWindows()) return null
        val status = WinBase.MEMORYSTATUSEX()
        if (!Kernel32.INSTANCE.GlobalMemoryStatusEx(status)) return null
        // Page-file fields describe commit limit/headroom as seen by this process.
        return WindowsMemorySnapshot(
            totalPageFileBytes = status.ullTotalPageFile.toLong(),
            availPageFileBytes = status.ullAvailPageFile.toLong(),
            availPhysicalBytes = status.ullAvailPhys.toLong(),
        )
    }
}

class LowCommitMemoryWarning(
    private val thresholdBytes: Long = 2L * 1024 * 1024 * 1024,
    private val cooldownMillis: Long = 5 * 60_000L,
) {
    private var lastWarningAtMillis: Long? = null

    /** Supply a monotonic time so system clock changes do not affect the cooldown. */
    fun shouldWarn(snapshot: WindowsMemorySnapshot, nowMillis: Long): Boolean {
        if (snapshot.availPageFileBytes >= thresholdBytes) return false
        val last = lastWarningAtMillis
        if (last != null && nowMillis - last < cooldownMillis) return false
        lastWarningAtMillis = nowMillis
        return true
    }
}

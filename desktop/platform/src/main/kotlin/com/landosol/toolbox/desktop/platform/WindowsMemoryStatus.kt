package com.landosol.toolbox.desktop.platform

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase

data class WindowsMemorySnapshot(
    val totalPageFileBytes: Long,
    val availPageFileBytes: Long,
    val availPhysicalBytes: Long,
    val privateBytes: Long? = null,
    val handleCount: Int? = null,
    val directBufferBytes: Long? = null,
)

object WindowsMemoryStatus {
    private interface ProcessCounters : StdCallLibrary {
        fun K32GetProcessMemoryInfo(process: WinNT.HANDLE, counters: Pointer, size: Int): Boolean
        fun GetProcessHandleCount(process: WinNT.HANDLE, count: IntByReference): Boolean
    }

    private val counters by lazy { Native.load("kernel32", ProcessCounters::class.java) }
    private val directBufferProbe = DirectBufferMemoryProbe { JvmBufferPools.directMemoryUsed() }

    fun snapshot(): WindowsMemorySnapshot? = snapshot(ProcessHandle.current().pid())

    fun snapshot(pid: Long): WindowsMemorySnapshot? {
        if (!Platform.isWindows()) return null
        val status = WinBase.MEMORYSTATUSEX()
        if (!Kernel32.INSTANCE.GlobalMemoryStatusEx(status)) return null
        val current = pid == ProcessHandle.current().pid()
        val handle = when {
            current -> Kernel32.INSTANCE.GetCurrentProcess()
            pid in 1..0xffffffffL -> Kernel32.INSTANCE.OpenProcess(WinNT.PROCESS_QUERY_LIMITED_INFORMATION, false, pid.toInt())
            else -> null
        }
        var privateBytes: Long? = null
        var handles: Int? = null
        if (handle != null) {
            try {
                // PROCESS_MEMORY_COUNTERS_EX contains two DWORDs and nine SIZE_Ts, ending in PrivateUsage.
                val size = 8 + 9 * Native.SIZE_T_SIZE
                Memory(size.toLong()).use { buffer ->
                    buffer.setInt(0, size)
                    if (counters.K32GetProcessMemoryInfo(handle, buffer, size)) {
                        val offset = (size - Native.SIZE_T_SIZE).toLong()
                        privateBytes = if (Native.SIZE_T_SIZE == 8) buffer.getLong(offset)
                            else Integer.toUnsignedLong(buffer.getInt(offset))
                    }
                }
                val count = IntByReference()
                if (counters.GetProcessHandleCount(handle, count)) handles = count.value
            } catch (_: UnsatisfiedLinkError) {
                // System commit information remains available on hosts without the process API.
            } finally {
                if (!current) Kernel32.INSTANCE.CloseHandle(handle)
            }
        }
        // Page-file fields describe commit limit/headroom as seen by this process.
        return WindowsMemorySnapshot(
            totalPageFileBytes = status.ullTotalPageFile.toLong(),
            availPageFileBytes = status.ullAvailPageFile.toLong(),
            availPhysicalBytes = status.ullAvailPhys.toLong(),
            privateBytes = privateBytes,
            handleCount = handles,
            directBufferBytes = if (current) directBufferProbe.memoryUsed() else null,
        )
    }
}

private object JvmBufferPools {
    fun directMemoryUsed(): Long? = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java)
        .firstOrNull { it.name == "direct" }?.memoryUsed?.takeIf { it >= 0 }
}

internal class DirectBufferMemoryProbe(private val read: () -> Long?) {
    private var unavailable = false

    @Synchronized
    fun memoryUsed(): Long? {
        if (unavailable) return null
        return try {
            read()
        } catch (_: LinkageError) {
            // The slim runtime may omit java.management. Windows counters still work.
            unavailable = true
            null
        }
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

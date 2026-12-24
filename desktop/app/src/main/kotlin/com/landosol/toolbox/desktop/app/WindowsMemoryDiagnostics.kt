package com.landosol.toolbox.desktop.app

import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.desktop.platform.LowCommitMemoryWarning
import com.landosol.toolbox.desktop.platform.WindowsMemorySnapshot
import com.landosol.toolbox.desktop.platform.WindowsMemoryStatus
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val SAMPLE_INTERVAL_MILLIS = 30_000L

internal fun CoroutineScope.monitorWindowsMemory(
    process: String,
    sample: () -> WindowsMemorySnapshot? = { WindowsMemoryStatus.snapshot() },
) = launch {
    val warning = LowCommitMemoryWarning()
    var loggedSnapshot = false
    val mib = 1024L * 1024L
    while (isActive) {
        val snapshot = try {
            sample()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unavailable: LinkageError) {
            AppLogger.w(process, "Windows 内存采样不可用，已停止监视。", unavailable)
            return@launch
        } catch (_: Exception) {
            delay(SAMPLE_INTERVAL_MILLIS)
            continue
        }
        if (snapshot != null) {
            val details = "可用提交 ${snapshot.availPageFileBytes / mib} MiB，" +
                "提交上限 ${snapshot.totalPageFileBytes / mib} MiB，" +
                "可用物理内存 ${snapshot.availPhysicalBytes / mib} MiB" +
                listOfNotNull(snapshot.privateBytes?.let { "进程专用内存 ${it / mib} MiB" },
                    snapshot.handleCount?.let { "句柄 $it" },
                    snapshot.directBufferBytes?.let { "JVM 直接缓冲区 ${it / mib} MiB" })
                    .joinToString("") { "，$it" }
            if (!loggedSnapshot) {
                AppLogger.i(process, "Windows 内存快照：$details")
                loggedSnapshot = true
            }
            if (warning.shouldWarn(snapshot, TimeUnit.NANOSECONDS.toMillis(System.nanoTime()))) {
                AppLogger.w(process, "Windows 可用提交内存偏低（$details），可排查系统页面文件和外部模拟器的内存占用。")
            }
        } else if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            return@launch
        }
        delay(SAMPLE_INTERVAL_MILLIS)
    }
}

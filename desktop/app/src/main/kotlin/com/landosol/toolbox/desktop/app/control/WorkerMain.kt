package com.landosol.toolbox.desktop.app.control

import com.landosol.toolbox.desktop.app.DesktopAppGraph
import com.landosol.toolbox.desktop.app.monitorWindowsMemory
import com.landosol.toolbox.desktop.platform.DataDirectories
import com.landosol.toolbox.desktop.platform.InstanceLock
import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.core.logging.CrashLogWriter
import com.landosol.toolbox.core.logging.LogRedactor
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*

/** Headless entrypoint. No Compose Window, tray, or native dialog can be opened by this process. */
internal suspend fun runWorkerMain(
    args: Array<String>,
    terminateProcess: (Int) -> Unit = { Runtime.getRuntime().halt(it) },
    onStartupError: (String) -> Unit,
): Int {
    var lock: InstanceLock? = null
    var domain: GraphControlService? = null
    var logsDirectory: Path? = null
    var loggerInitialized = false
    var memoryMonitor: Job? = null
    val fatalHandled = AtomicBoolean(false)
    fun handleFatalError(failure: Throwable) {
        if (!fatalHandled.compareAndSet(false, true)) return
        logsDirectory?.let { CrashLogWriter.write(it, "WorkerFatal", failure) }
        if (loggerInitialized) {
            try { AppLogger.e("Worker", "实例进程发生严重错误", failure) } catch (_: Throwable) {}
        } else {
            try { onStartupError("实例启动或运行严重错误：${failure.javaClass.simpleName}") } catch (_: Throwable) {}
        }
        try { domain?.revokeActions("实例发生严重错误，任务已停止") } catch (_: Throwable) {}
        try { lock?.close() } catch (_: Throwable) {}
        terminateProcess(1)
    }
    return try {
        fun argument(key: String): String {
            val index = args.indexOf(key)
            require(index >= 0 && index + 1 < args.size && !args[index + 1].startsWith("--")) { "缺少实例启动参数" }
            return args[index + 1]
        }
        val id = java.util.UUID.fromString(argument("--instance-id")).toString()
        val runId = java.util.UUID.fromString(argument("--worker-run-id")).toString()
        val label = argument("--instance-name")
        val token = requireNotNull(System.getenv(WorkerProtocol.TOKEN_ENV)) { "没有总控认证信息" }
        val port = requireNotNull(System.getenv(WorkerProtocol.PORT_ENV)?.toIntOrNull()) { "没有总控连接地址" }
        require(port in 1..65535 && token.length >= 32) { "总控连接参数无效" }
        val directory = DataDirectories.resolve(args)
        DataDirectories.ensureWritable(directory)
        logsDirectory = directory.resolve("logs")
        lock = InstanceLock.acquire(directory)
        DataDirectories.cleanTemporaryFiles(directory)
        AppLogger.initialize(directory.resolve("logs"))
        loggerInitialized = true
        memoryMonitor = CoroutineScope(currentCoroutineContext() + Dispatchers.IO).monitorWindowsMemory("Worker")
        val shared = SharedDataClient(SharedDataEndpoint.fromEnvironment())
        val settings = shared.settings()
        if ("--device-boot-id" in args) {
            val boot = com.landosol.toolbox.desktop.platform.UserResourceLeases.canonicalBootId(argument("--device-boot-id"))
            System.setProperty("limingjie.runtime.boot-id", boot)
        }
        // Runtime storage is local to this worker; account material is fetched into memory only.
        val graph = DesktopAppGraph(directory, startupUpdates = false, sharedData = shared, onFatalError = ::handleFatalError)
        val service = GraphControlService(graph, id, label).also { domain = it }
        graph.settings.save(settings.copy(lastDevice = ""))
        graph.refreshBattleModelStatus()
        Thread.setDefaultUncaughtExceptionHandler { thread, failure ->
            if (failure is VirtualMachineError) {
                handleFatalError(failure)
            } else {
                logsDirectory?.let { CrashLogWriter.write(it, "Worker:${thread.name}", failure) }
                AppLogger.e("Worker", "实例进程发生异常", failure)
                service.revokeActions("实例发生异常，任务已停止")
            }
        }
        runWorkerTransport(port, token, id, runId, service, onFatalError = ::handleFatalError)
        0
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (fatal: VirtualMachineError) {
        handleFatalError(fatal)
        1
    } catch (failure: Exception) {
        logsDirectory?.let { CrashLogWriter.write(it, "WorkerMain", failure) }
        val message = "实例启动或运行失败：${failure.message ?: failure.javaClass.simpleName}"
        if (loggerInitialized) AppLogger.e("Worker", message, failure)
        else onStartupError(LogRedactor.redact(message))
        1
    } finally {
        memoryMonitor?.cancel()
        withContext(NonCancellable) { withTimeoutOrNull(8_000) { domain?.shutdown() } }
        lock?.close()
    }
}

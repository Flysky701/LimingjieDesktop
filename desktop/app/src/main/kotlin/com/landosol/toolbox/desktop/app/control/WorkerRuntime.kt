package com.landosol.toolbox.desktop.app.control

import com.landosol.toolbox.core.logging.AppLogger
import com.landosol.toolbox.core.logging.LogRedactor
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

const val SYNC_ACCOUNT_ROSTER = "account.syncRoster"

val ControlSnapshot.accountRoleBlockSummary: AccountRoleBlockSnapshotSummary?
    get() = document["accountRoleBlockSummary"]?.takeUnless { it == JsonNull }?.let { ControlModelCodec.decode(it) }

/** Runs only in the child JVM. Closing the supervisor connection revokes all device actions. */
internal suspend fun runWorkerTransport(
    port: Int,
    token: String,
    profileId: String,
    runId: String,
    domain: WorkerDomain,
    leaseMillis: Long = WorkerProtocol.LEASE_MILLIS,
    snapshotIntervalMillis: Long = 500,
    heartbeatMillis: Long = 2_000,
    onFatalError: ((Throwable) -> Unit)? = null,
) = withContext(Dispatchers.IO) {
    val socket = Socket()
    val finished = CompletableDeferred<Unit>()
    val closing = AtomicBoolean(false)
    val selected = AtomicBoolean(true)
    val previewVisible = AtomicBoolean(false)
    val lastMessage = AtomicLong(System.nanoTime())
    val requests = mutableMapOf<String, CompletableDeferred<JsonObject>>()
    val completed = linkedMapOf<String, Int>()
    var completedBytes = 0
    // Includes duplicate waiters and replies still being written to the socket.
    val slots = Semaphore(32)
    fun finishRequest(id: String, op: String, reply: JsonObject, completion: CompletableDeferred<JsonObject>) {
        val bytes = if (op == ControlOps.LOG_LOAD || op == ControlOps.HISTORY_LOAD) null
            else reply.toString().toByteArray(Charsets.UTF_8).size
        synchronized(requests) {
            if (bytes == null || bytes > 1024 * 1024) {
                requests.remove(id)
            } else {
                completed[id] = bytes
                completedBytes += bytes
                while (completed.size > 256 || completedBytes > 1024 * 1024) {
                    val oldest = completed.keys.first()
                    completedBytes -= completed.remove(oldest)!!
                    requests.remove(oldest)
                }
            }
            completion.complete(reply)
        }
    }
    fun stop(reason: String) {
        if (closing.compareAndSet(false, true)) {
            try { domain.revokeActions(reason) }
            finally { runCatching { socket.close() }; finished.complete(Unit) }
        }
    }
    val workFailures = CoroutineExceptionHandler { _, failure ->
        if (failure is VirtualMachineError) {
            onFatalError?.invoke(failure)
        }
        try {
            if (!closing.get()) AppLogger.e("Worker", "工作协程异常", failure)
            stop("实例工作异常，任务已停止")
        } catch (_: Throwable) {
        }
    }
    val work = CoroutineScope(SupervisorJob() + Dispatchers.IO + workFailures)
    try {
        socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 10_000)
        socket.tcpNoDelay = true
        socket.soTimeout = 15_000
        val wire = WorkerWire(socket)
        wire.write(wireMessage("hello", profileId, runId) { put("version", WorkerProtocol.VERSION); put("token", token) })
        val ack = wire.read()
        check(ack.wireString("kind") == "hello.ok" && ack.wireString("profileId") == profileId && ack.wireString("runId") == runId) { "总控连接验证失败" }
        socket.soTimeout = 0
        val fatalTriggered = AtomicBoolean(false)
        fun reportFatal(fatal: Throwable) {
            if (fatalTriggered.compareAndSet(false, true)) {
                onFatalError?.invoke(fatal)
            }
        }
        work.launch {
            try {
                while (isActive && !closing.get()) {
                    val message = wire.read()
                    if (message.wireString("profileId") != profileId || message.wireString("runId") != runId) continue
                    lastMessage.set(System.nanoTime())
                    when (message.wireString("kind")) {
                        // Only the snapshot loop emits liveness: a stuck domain must not
                        // look healthy just because the socket reader still accepts pings.
                        "ping" -> Unit
                        "selected" -> selected.set((message["value"] as? JsonPrimitive)?.booleanOrNull == true)
                        "preview.visible" -> previewVisible.set((message["value"] as? JsonPrimitive)?.booleanOrNull == true)
                        "request" -> {
                            val requestId = message.wireString("requestId") ?: continue
                            val op = message.wireString("op") ?: continue
                            if (op == "worker.shutdown") {
                                val reply = wireMessage("reply", profileId, runId) { put("requestId", requestId); put("result", buildJsonObject { put("accepted", true) }) }
                                wire.write(reply)
                                stop("控制实例已关闭")
                                continue
                            }
                            val completion = CompletableDeferred<JsonObject>()
                            if (!slots.tryAcquire()) {
                                wire.write(wireMessage("reply", profileId, runId) {
                                    put("requestId", requestId)
                                    put("error", "正在处理的控制请求过多，请稍后重试")
                                })
                                continue
                            }
                            val existing = synchronized(requests) { requests.putIfAbsent(requestId, completion) }
                            if (existing != null) {
                                work.launch {
                                    try { wire.write(existing.await()) }
                                    catch (cancelled: CancellationException) { throw cancelled }
                                    catch (failure: Exception) { stop("总控连接已断开") }
                                    finally { slots.release() }
                                }
                                continue
                            }
                            work.launch {
                                val reply = try {
                                    check(!closing.get()) { "控制连接已结束" }
                                    val result = domain.execute(op, message.wireObject("args"))
                                    wireMessage("reply", profileId, runId) { put("requestId", requestId); put("result", result) }
                                } catch (cancelled: CancellationException) {
                                    synchronized(requests) { requests.remove(requestId, completion) }
                                    completion.cancel(cancelled)
                                    throw cancelled
                                } catch (fatal: VirtualMachineError) {
                                    reportFatal(fatal)
                                    stop("实例工作发生严重错误，任务已停止")
                                    throw fatal
                                } catch (failure: Exception) {
                                    wireMessage("reply", profileId, runId) {
                                        put("requestId", requestId)
                                        put("error", LogRedactor.redact(failure.message ?: "操作失败"))
                                    }
                                }
                                finishRequest(requestId, op, reply, completion)
                                runCatching { wire.write(reply) }.onFailure { stop("总控连接已断开") }
                            }.invokeOnCompletion { slots.release() }
                        }
                    }
                }
            } catch (fatal: VirtualMachineError) {
                reportFatal(fatal)
                stop("总控读取发生严重错误，任务已停止")
                throw fatal
            } catch (failure: Exception) {
                if (!closing.get()) AppLogger.e("Worker", "总控读取循环异常", failure)
                stop("总控连接已断开，任务已停止")
            }
        }
        work.launch {
            val heartbeatNanos = TimeUnit.MILLISECONDS.toNanos(heartbeatMillis)
            var lastState: JsonObject? = null
            var lastSentAt = 0L
            var sequence = 0L
            while (isActive && !closing.get()) {
                try {
                    val state = domain.snapshot(selected.get() && previewVisible.get())
                    val now = System.nanoTime()
                    val message = workerStateMessage(profileId, runId, sequence + 1, lastState, state)
                    if (message != null) {
                        wire.write(message)
                        sequence++
                        lastState = state
                        lastSentAt = now
                    } else if (now - lastSentAt >= heartbeatNanos) {
                        wire.write(wireMessage("pong", profileId, runId))
                        lastSentAt = now
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    if (!closing.get()) AppLogger.e("Worker", "状态快照或发送失败，停止实例", failure)
                    stop("状态连接已失效，任务已停止")
                }
                delay(snapshotIntervalMillis)
            }
        }
        work.launch {
            while (isActive && !closing.get()) {
                delay(minOf(1_000L, leaseMillis))
                if ((System.nanoTime() - lastMessage.get()) / 1_000_000L > leaseMillis) stop("总控失去响应，任务已停止")
            }
        }
        finished.await()
    } finally {
        try { stop("控制实例正在退出") }
        finally {
            work.cancel()
            try { withContext(NonCancellable) { withTimeoutOrNull(8_000) { domain.shutdown() } } }
            finally { runCatching { socket.close() } }
        }
    }
}

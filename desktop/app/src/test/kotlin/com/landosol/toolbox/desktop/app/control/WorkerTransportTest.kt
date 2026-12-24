package com.landosol.toolbox.desktop.app.control

import com.landosol.toolbox.desktop.platform.WorkerProcessContainment
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkerTransportTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `two child JVMs keep commands and previews isolated and close independently`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val command = workerFixtureCommand("com.landosol.toolbox.desktop.app.control.WorkerProtocolFixtureKt")
        val launcher = WorkerLauncher(scope, WorkerProcessContainment::own, command)
        val aDirectory = temporary.newFolder("one").toPath()
        val a = launcher.start(UUID.randomUUID().toString(), "one", aDirectory)
        val b = launcher.start(UUID.randomUUID().toString(), "two", temporary.newFolder("two").toPath())
        try {
            // Remember preview demand even if the child has not connected yet.
            b.setPreviewVisible(true)
            withTimeout(30_000) {
                a.connection.first { it != WorkerConnectionStatus.STARTING }
                b.connection.first { it != WorkerConnectionStatus.STARTING }
            }
            assertEquals(a.error.value, WorkerConnectionStatus.CONNECTED, a.connection.value)
            assertEquals(b.error.value, WorkerConnectionStatus.CONNECTED, b.connection.value)
            withTimeout(5_000) { a.snapshots.first { it["preview"]?.jsonPrimitive?.booleanOrNull == false } }
            withTimeout(5_000) { b.snapshots.first { it["preview"]?.jsonPrimitive?.booleanOrNull == true } }
            val first = a.request("add", buildJsonObject { put("add", 3) })
            val second = b.request("add", buildJsonObject { put("add", 7) })
            assertEquals(a.instanceId, first["instance"]!!.jsonPrimitive.content)
            assertEquals(b.instanceId, second["instance"]!!.jsonPrimitive.content)
            assertNotEquals(first["pid"], second["pid"])
            assertEquals(3, first["count"]!!.jsonPrimitive.int)
            assertEquals(7, second["count"]!!.jsonPrimitive.int)
            assertTrue(runCatching { a.request("reject") }.exceptionOrNull()?.message.orEmpty().contains("fixture rejection"))
            a.setPreviewVisible(true)
            withTimeout(5_000) { a.snapshots.first { it["preview"]?.jsonPrimitive?.booleanOrNull == true } }
            a.setSelected(false); b.setSelected(true)
            withTimeout(5_000) { a.snapshots.first { it["preview"]?.jsonPrimitive?.booleanOrNull == false } }
            a.setPreviewVisible(false); a.setSelected(true)
            // Commands and state continue when the active device is displaying logs.
            assertEquals(3, a.request("read")["count"]!!.jsonPrimitive.int)
            a.setPreviewVisible(true)
            withTimeout(5_000) { a.snapshots.first { it["preview"]?.jsonPrimitive?.booleanOrNull == true } }
            repeat(10) { a.setPreviewVisible(false); a.setPreviewVisible(true) }
            a.setPreviewVisible(false)
            withTimeout(5_000) { a.snapshots.first { it["preview"]?.jsonPrimitive?.booleanOrNull == false } }
            a.shutdown()
            assertEquals(WorkerConnectionStatus.CLOSED, a.connection.value)
            assertEquals("revoked=true", Files.readString(aDirectory.resolve("shutdown.marker")))
            assertEquals(8, b.request("add", buildJsonObject { put("add", 1) })["count"]!!.jsonPrimitive.int)
        } finally { a.shutdown(); b.shutdown(); scope.cancel() }
    }

    @Test fun `wrong worker messages are ignored duplicate commands run once and channel loss revokes`() = runBlocking {
        val count = AtomicInteger()
        val revoked = AtomicBoolean()
        val stopped = AtomicBoolean()
        val domain = object : WorkerDomain {
            override suspend fun snapshot(includePreview: Boolean) = buildJsonObject { put("count", count.get()) }
            override suspend fun execute(op: String, args: JsonObject): JsonObject { delay(20); return buildJsonObject { put("count", count.incrementAndGet()) } }
            override fun revokeActions(reason: String) { revoked.set(true) }
            override suspend fun shutdown() { stopped.set(true) }
        }
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val worker = async(Dispatchers.IO) { runWorkerTransport(server.localPort, "test-token", "profile", "run", domain) }
            val peer = withContext(Dispatchers.IO) { WorkerWire(server.accept().apply { soTimeout = 3_000 }) }
            try {
                withContext(Dispatchers.IO) {
                    assertEquals("hello", peer.read().wireString("kind"))
                    peer.write(wireMessage("hello.ok", "profile", "run"))
                    peer.write(wireMessage("request", "wrong-profile", "run") { put("requestId", "wrong"); put("op", "add") })
                    peer.write(wireMessage("request", "profile", "old-run") { put("requestId", "old"); put("op", "add") })
                    val command = wireMessage("request", "profile", "run") { put("requestId", "one-command"); put("op", "add") }
                    peer.write(command); peer.write(command)
                    var replies = 0
                    while (replies < 2) if (peer.read().wireString("kind") == "reply") replies++
                    assertEquals(1, count.get())
                    // Read-only loads may be reissued after their reply, while mutations stay deduplicated.
                    for (op in listOf(ControlOps.LOG_LOAD, ControlOps.HISTORY_LOAD)) {
                        val load = wireMessage("request", "profile", "run") { put("requestId", op); put("op", op) }
                        repeat(2) {
                            peer.write(load)
                            while (peer.read().wireString("kind") != "reply") Unit
                        }
                    }
                    peer.write(command)
                    while (peer.read().wireString("kind") != "reply") Unit
                    assertEquals(5, count.get())
                }
            } finally { peer.close() }
            withTimeout(5_000) { worker.await() }
            assertTrue(revoked.get()); assertTrue(stopped.get())
        }
    }

    @Test fun `worker bounds pending requests and the total size of completed replies`() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val domain = object : WorkerDomain {
            override suspend fun snapshot(includePreview: Boolean) = JsonObject(emptyMap())
            override suspend fun execute(op: String, args: JsonObject): JsonObject {
                if (op == "wait") release.await()
                return buildJsonObject {
                    put("call", calls.incrementAndGet())
                    if (op == "large") put("payload", "a".repeat(600 * 1024))
                }
            }
            override fun revokeActions(reason: String) = Unit
            override suspend fun shutdown() = Unit
        }
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val worker = async(Dispatchers.IO) { runWorkerTransport(server.localPort, "fixture", "p", "r", domain) }
            try {
                withContext(Dispatchers.IO) {
                    WorkerWire(server.accept().apply { soTimeout = 5000 }).use { peer ->
                        peer.read()
                        peer.write(wireMessage("hello.ok", "p", "r"))
                        fun send(id: String, op: String) = peer.write(wireMessage("request", "p", "r") {
                            put("requestId", id); put("op", op)
                        })
                        fun reply(): JsonObject {
                            while (true) {
                                val msg = peer.read()
                                if (msg.wireString("kind") == "reply") return msg
                            }
                        }
                        repeat(33) { send(it.toString(), "wait") }
                        val overflow = reply()
                        assertEquals("32", overflow.wireString("requestId"))
                        assertNotNull(overflow.wireString("error"))
                        release.complete(Unit)
                        repeat(32) { assertNull(reply().wireString("error")) }
                        for (id in listOf("a", "b", "a")) {
                            send(id, "large")
                            assertEquals(id, reply().wireString("requestId"))
                        }
                        assertEquals(35, calls.get())
                    }
                }
            } finally { release.complete(Unit); withTimeout(5000) { worker.await() } }
        }
    }

    @Test fun `unresponsive supervisor revokes worker even while socket remains open`() = runBlocking {
        val revoked = AtomicBoolean()
        val stopped = AtomicBoolean()
        val domain = object : WorkerDomain {
            override suspend fun snapshot(includePreview: Boolean) = JsonObject(emptyMap())
            override suspend fun execute(op: String, args: JsonObject) = JsonObject(emptyMap())
            override fun revokeActions(reason: String) { revoked.set(true) }
            override suspend fun shutdown() { stopped.set(true) }
        }
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val worker = async(Dispatchers.IO) { runWorkerTransport(server.localPort, "test-token", "profile", "run", domain, leaseMillis = 200) }
            withContext(Dispatchers.IO) { WorkerWire(server.accept()) }.use { peer ->
                withContext(Dispatchers.IO) { peer.read(); peer.write(wireMessage("hello.ok", "profile", "run")) }
                withTimeout(5_000) { worker.await() }
                assertTrue(revoked.get()); assertTrue(stopped.get())
            }
        }
    }

    @Test fun `failed connection still shuts down domain`() = runBlocking {
        val revoked = AtomicBoolean()
        val stopped = AtomicBoolean()
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val domain = object : WorkerDomain {
            override suspend fun snapshot(includePreview: Boolean) = JsonObject(emptyMap())
            override suspend fun execute(op: String, args: JsonObject) = JsonObject(emptyMap())
            override fun revokeActions(reason: String) { revoked.set(true) }
            override suspend fun shutdown() { stopped.set(true) }
        }
        assertTrue(runCatching { runWorkerTransport(port, "test-token", "profile", "run", domain) }.isFailure)
        assertTrue(revoked.get()); assertTrue(stopped.get())
    }

    @Test fun `worker transport invokes onFatalError when worker coroutine throws OutOfMemoryError`() = runBlocking {
        val fatalSeen = AtomicBoolean()
        val revoked = AtomicBoolean()
        val stopped = AtomicBoolean()
        val domain = object : WorkerDomain {
            override suspend fun snapshot(includePreview: Boolean) = JsonObject(emptyMap())
            override suspend fun execute(op: String, args: JsonObject): JsonObject {
                throw OutOfMemoryError("synthetic worker oom")
            }
            override fun revokeActions(reason: String) { revoked.set(true) }
            override suspend fun shutdown() { stopped.set(true) }
        }
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val worker = async(Dispatchers.IO) {
                runWorkerTransport(server.localPort, "test-token", "profile", "run", domain, onFatalError = {
                    if (it is OutOfMemoryError) fatalSeen.set(true)
                })
            }
            val peer = withContext(Dispatchers.IO) { WorkerWire(server.accept().apply { soTimeout = 3_000 }) }
            try {
                withContext(Dispatchers.IO) {
                    assertEquals("hello", peer.read().wireString("kind"))
                    peer.write(wireMessage("hello.ok", "profile", "run"))
                    peer.write(wireMessage("request", "profile", "run") {
                        put("requestId", "oom-req")
                        put("op", "trigger")
                    })
                }
                withTimeout(5_000) { worker.await() }
            } finally { peer.close() }
            assertTrue(fatalSeen.get())
            assertTrue(revoked.get())
            assertTrue(stopped.get())
        }
    }
}

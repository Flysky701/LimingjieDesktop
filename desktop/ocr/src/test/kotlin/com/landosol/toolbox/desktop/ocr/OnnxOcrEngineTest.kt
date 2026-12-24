package com.landosol.toolbox.desktop.ocr

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

class OnnxOcrEngineTest {
    @Test fun `pixel budget bounds queued and active requests and is released on completion`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val backend = object : StubBackend() {
            override fun warmUp() { entered.countDown(); release.await() }
        }
        OnnxOcrEngine({ backend }, { _, _ -> }, maxPendingBytes = 16).use { engine ->
            val first = CompletableFuture<String?>()
            engine.submit(2, 2, IntArray(4)) { first.complete(it) }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            // Fewer than 64 requests, but the retained pixels already consume the budget.
            assertNull(result(engine))
            release.countDown()
            assertEquals("文字", first.get(3, TimeUnit.SECONDS))
            val next = CompletableFuture<String?>()
            engine.submit(2, 2, IntArray(4)) { next.complete(it) }
            assertEquals("文字", next.get(3, TimeUnit.SECONDS))
        }
        assertEquals(1, backend.closed.get())
    }

    @Test fun `reads total score from recorded result page`() {
        val screenshot=ImageIO.read(File("../core/src/test/resources/labyrinth/run-clear-20260917/t0.5.jpg"))
        val crop=screenshot.getSubimage(730,195,460,105)
        OnnxOcrEngine().use { engine ->
            val answer=CompletableFuture<String?>()
            engine.submit(crop.width,crop.height,crop.getRGB(0,0,crop.width,crop.height,null,0,crop.width)) { answer.complete(it) }
            assertEquals("46000",answer.get(45,TimeUnit.SECONDS)?.replace(",", "")?.replace("，", ""))
        }
    }
    @Test fun `loading queues up to 64 requests and rejects only excess request`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(65)
        val failures = AtomicInteger()
        val successes = AtomicInteger()
        val warnings = AtomicInteger()
        val backend = object : StubBackend() {
            override fun warmUp() { entered.countDown(); release.await() }
        }
        OnnxOcrEngine({ backend }, { _, _ -> warnings.incrementAndGet() }).use { engine ->
            engine.warmUp()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertEquals(OcrEngineStatus.Loading, engine.status.value)
            repeat(65) {
                engine.submit(1, 1, intArrayOf(-1)) { value ->
                    if (value == null) failures.incrementAndGet() else successes.incrementAndGet()
                    done.countDown()
                }
            }
            assertEquals(1, failures.get())
            assertEquals(1, warnings.get())
            release.countDown()
            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertEquals(64, successes.get())
            assertEquals(OcrEngineStatus.Ready, engine.status.value)
        }
        assertEquals(1, backend.closed.get())
    }

    @Test fun `initialization failure completes queued requests and does not retry`() {
        val creates = AtomicInteger()
        OnnxOcrEngine({ creates.incrementAndGet(); error("model missing") }, { _, _ -> }).use { engine ->
            assertNull(result(engine))
            assertTrue(engine.status.value is OcrEngineStatus.Failed)
            assertNull(result(engine))
            assertEquals(1, creates.get())
        }
    }

    @Test fun `native inference failure completes current and future submissions`() {
        val backend = object : StubBackend() {
            override fun recognize(image: OcrImage): String = throw UnsatisfiedLinkError("native test failure")
        }
        OnnxOcrEngine({ backend }, { _, _ -> }).use { engine ->
            assertNull(result(engine))
            // The result callback runs immediately before the worker publishes failure.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (engine.status.value !is OcrEngineStatus.Failed && System.nanoTime() < deadline) Thread.yield()
            assertTrue(engine.status.value is OcrEngineStatus.Failed)
            if (System.getProperty("os.name").startsWith("Windows")) {
                assertTrue((engine.status.value as OcrEngineStatus.Failed).reason.contains("vc_redist.x64.exe"))
            }
            assertNull(result(engine))
        }
        assertEquals(1, backend.closed.get())
    }

    @Test fun `close completes active and queued requests exactly once`() {
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(4)
        val callbacks = AtomicInteger()
        val backend = object : StubBackend() {
            override fun recognize(image: OcrImage): String { entered.countDown(); CountDownLatch(1).await(); return "unreachable" }
        }
        val engine = OnnxOcrEngine({ backend }, { _, _ -> })
        engine.submit(1, 1, intArrayOf(-1)) { assertNull(it); callbacks.incrementAndGet(); finished.countDown() }
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        repeat(3) { engine.submit(1, 1, intArrayOf(-1)) { assertNull(it); callbacks.incrementAndGet(); finished.countDown() } }
        engine.close()
        assertTrue(finished.await(3, TimeUnit.SECONDS))
        assertEquals(4, callbacks.get())
        assertEquals(1, backend.closed.get())
        assertNull(result(engine))
        engine.close()
        assertEquals(1, backend.closed.get())
    }

    @Test fun `bad input fails without initializing models`() {
        val creates = AtomicInteger()
        OnnxOcrEngine({ creates.incrementAndGet(); StubBackend() }, { _, _ -> }).use { engine ->
            val future = CompletableFuture<String?>()
            engine.submit(2, 2, intArrayOf(1)) { future.complete(it) }
            assertNull(future.get(3, TimeUnit.SECONDS))
            assertEquals(0, creates.get())
        }
    }

    @Test fun `callback exception does not abandon later requests`() {
        val caught = CountDownLatch(1)
        OnnxOcrEngine({ StubBackend() }, { _, _ -> caught.countDown() }).use { engine ->
            engine.submit(1, 1, intArrayOf(-1)) { error("consumer failure") }
            assertTrue(caught.await(3, TimeUnit.SECONDS))
            assertEquals("文字", result(engine))
        }
    }

    @Test fun `public warn constructor routes warnings to injected callback`() {
        val warnings = mutableListOf<Pair<String, Throwable?>>()
        OnnxOcrEngine(warn = { message, error -> warnings += message to error }).use { engine ->
            engine.submit(0, 0, IntArray(0)) { error("callback-warn-sentinel") }
        }
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().first.contains("回调失败"))
        assertEquals("callback-warn-sentinel", warnings.single().second?.message)
    }

    @Test fun `warmUp loads real packaged models and recognizes a blank image as empty`() {
        OnnxOcrEngine().use { engine ->
            engine.warmUp()
            val future = CompletableFuture<String?>()
            engine.submit(160, 48, IntArray(160 * 48) { -1 }) { future.complete(it) }
            assertEquals("", future.get(45, TimeUnit.SECONDS))
            assertEquals(OcrEngineStatus.Ready, engine.status.value)
            val compact = CompletableFuture<String?>()
            engine.submit(64, 64, IntArray(64 * 64) { -1 }) { compact.complete(it) }
            assertEquals("", compact.get(10, TimeUnit.SECONDS))
        }
    }

    @Test fun `real 1920 pixel map counters survive compact ROI detection misses`() {
        val screenshot = ImageIO.read(File("../core/src/test/resources/labyrinth/final-boss-active-20260909.jpg"))
        OnnxOcrEngine().use { engine ->
            listOf("5", "4", "2", "1").forEachIndexed { index, expected ->
                // Current upstream LabyrinthNodeRelicStackResolver OCR_DIGIT_RECTS, OCR_SCALE.
                val crop = screenshot.getSubimage(360 + index * 88, 970, 48, 48)
                val scaled = BufferedImage(192, 192, BufferedImage.TYPE_INT_RGB)
                scaled.createGraphics().apply {
                    setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR)
                    drawImage(crop, 0, 0, 192, 192, null)
                    dispose()
                }
                val result = CompletableFuture<String?>()
                engine.submit(192, 192, scaled.getRGB(0, 0, 192, 192, null, 0, 192)) { result.complete(it) }
                assertEquals(expected, result.get(45, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun `low resolution counter gains a final border attempt without reading real nontext controls`() {
        val resources = File("../core/src/test/resources/labyrinth")
        val lowResolution = ImageIO.read(File(resources, "node-link-20260914.png"))
        val fullResolution = ImageIO.read(File(resources, "final-boss-active-20260909.jpg"))
        val samples = listOf(
            Triple(lowResolution, intArrayOf(153, 411, 20, 21), "5"),
            Triple(lowResolution, intArrayOf(190, 411, 20, 21), "2"),
            Triple(fullResolution, intArrayOf(420, 944, 42, 40), ""), // plus icon
            Triple(fullResolution, intArrayOf(505, 944, 42, 40), ""), // crosshair icon
            Triple(fullResolution, intArrayOf(590, 944, 42, 40), ""), // crossed swords
            Triple(fullResolution, intArrayOf(420, 1008, 48, 24), ""), // chevrons
            Triple(fullResolution, intArrayOf(1110, 765, 48, 48), ""), // map background
        )
        OnnxOcrEngine().use { engine ->
            for ((source, roi, expected) in samples) {
                val crop = source.getSubimage(roi[0], roi[1], roi[2], roi[3])
                val scaled = BufferedImage(crop.width * 4, crop.height * 4, BufferedImage.TYPE_INT_RGB)
                scaled.createGraphics().apply {
                    setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR)
                    drawImage(crop, 0, 0, scaled.width, scaled.height, null)
                    dispose()
                }
                val result = CompletableFuture<String?>()
                engine.submit(scaled.width, scaled.height, scaled.getRGB(0, 0, scaled.width, scaled.height, null, 0, scaled.width)) { result.complete(it) }
                assertEquals("ROI ${roi.contentToString()}", expected, result.get(45, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun `transient runtime inference exception keeps worker alive and escalates after five failures`() {
        val attempt = AtomicInteger()
        val backend = object : StubBackend() {
            override fun recognize(image: OcrImage): String {
                val n = attempt.incrementAndGet()
                if (n == 1) throw IllegalStateException("transient ORT glitch")
                if (n >= 3) throw IllegalStateException("repeated failure $n")
                return "恢复"
            }
        }
        OnnxOcrEngine({ backend }, { _, _ -> }, maxConsecutiveFailures = 5).use { engine ->
            assertNull(result(engine))
            assertEquals("恢复", result(engine))
            assertTrue(engine.status.value is OcrEngineStatus.Ready)
            repeat(5) { assertNull(result(engine)) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (engine.status.value !is OcrEngineStatus.Failed && System.nanoTime() < deadline) Thread.yield()
            assertTrue(engine.status.value is OcrEngineStatus.Failed)
            assertNull(result(engine))
            val telemetry = engine.telemetry()
            assertTrue(telemetry.submitted >= 7)
            assertTrue(telemetry.nullFailures >= 6)
        }
        assertEquals(1, backend.closed.get())
    }

    @Test fun `single line direct mode reads real 1x shop coin, title, and EX detail crops`() {
        val shopResources = File("../core/src/test/resources/shop")
        val exResources = File("../core/src/test/resources/ex")
        val liveShop = ImageIO.read(File(shopResources, "live_shop_20260909.jpg"))
        val imprints = ImageIO.read(File(shopResources, "imprints-20260914.jpg"))
        val exDetail = ImageIO.read(File(exResources, "ex_special_detail_explosion_20260910.jpg"))
        fun tightenInk(image: BufferedImage): BufferedImage {
            var top = image.height; var bottom = -1; var left = image.width; var right = -1
            fun isInk(c: Int): Boolean {
                val r = c ushr 16 and 255; val g = c ushr 8 and 255; val b = c and 255
                return (r * 299 + g * 587 + b * 114 + 500) / 1000 <= 150 && b - r <= 24
            }
            for (y in 0 until image.height) {
                var ink = 0
                for (x in 0 until image.width) if (isInk(image.getRGB(x, y))) ink++
                if (ink >= 2) { if (y < top) top = y; if (y > bottom) bottom = y }
            }
            if (top > bottom) return image
            for (x in 0 until image.width) {
                var ink = 0
                for (y in top..bottom) if (isInk(image.getRGB(x, y))) ink++
                if (ink >= 2) { if (x < left) left = x; if (x > right) right = x }
            }
            if (left > right) return image
            val l = (left - 6).coerceAtLeast(0); val t = (top - 6).coerceAtLeast(0)
            val r = (right + 6).coerceAtMost(image.width - 1); val b = (bottom + 6).coerceAtMost(image.height - 1)
            return image.getSubimage(l, t, r - l + 1, b - t + 1)
        }
        fun readDirect(engine: OnnxOcrEngine, source: BufferedImage, x: Int, y: Int, w: Int, h: Int, tighten: Boolean = false): String? {
            val raw = source.getSubimage(x, y, w, h)
            val crop = if (tighten) tightenInk(raw) else raw
            val future = CompletableFuture<String?>()
            engine.submit(
                crop.width,
                crop.height,
                crop.getRGB(0, 0, crop.width, crop.height, null, 0, crop.width),
                OcrMode.SINGLE_LINE_DIRECT,
            ) { future.complete(it) }
            return future.get(45, TimeUnit.SECONDS)
        }
        OnnxOcrEngine().use { engine ->
            assertEquals("5800", readDirect(engine, liveShop, 1215, 942, 210, 72, tighten = true)?.replace(",", "")?.replace("，", ""))
            assertEquals("4890", readDirect(engine, imprints, 1215, 942, 210, 72, tighten = true)?.replace(",", "")?.replace("，", ""))
            assertEquals("攻击型职能的随机印记", readDirect(engine, imprints, 125, 230, 390, 55))
            val exName = readDirect(engine, exDetail, 585, 140, 500, 70, tighten = true)
            assertTrue("exDetail=$exName", exName != null && exName.contains("爆炸") && exName.contains("遗物"))
            val blank = CompletableFuture<String?>()
            engine.submit(210, 72, IntArray(210 * 72) { -1 }, OcrMode.SINGLE_LINE_DIRECT) { blank.complete(it) }
            assertEquals("", blank.get(10, TimeUnit.SECONDS))
        }
    }

    @Test fun `submitBoxes returns text bounding boxes on real screenshot and honors stub backend`() {
        val stubBackend = object : StubBackend() {
            override fun recognizeTextBoxes(image: OcrImage, shrinkAfter: Boolean): List<OcrTextBox> =
                listOf(OcrTextBox(10, 20, 90, 60, "确认", 0.98f))
        }
        OnnxOcrEngine({ stubBackend }, { _, _ -> }).use { engine ->
            val future = CompletableFuture<List<OcrTextBox>?>()
            engine.submitBoxes(100, 80, IntArray(100 * 80) { it }) { future.complete(it) }
            val boxes = future.get(5, TimeUnit.SECONDS)
            assertEquals(1, boxes?.size)
            assertEquals("确认", boxes?.single()?.text)
            assertEquals(10, boxes?.single()?.left)
        }

        val screenshot = ImageIO.read(File("../core/src/test/resources/labyrinth/run-clear-20260917/t0.5.jpg"))
        val crop = screenshot.getSubimage(730, 195, 460, 105)
        OnnxOcrEngine().use { engine ->
            val boxesFuture = CompletableFuture<List<OcrTextBox>?>()
            engine.submitBoxes(
                crop.width,
                crop.height,
                crop.getRGB(0, 0, crop.width, crop.height, null, 0, crop.width),
            ) { boxesFuture.complete(it) }
            val boxes = boxesFuture.get(45, TimeUnit.SECONDS)
            assertNotNull(boxes)
            assertTrue("expected non-empty OCR boxes, got $boxes", boxes!!.isNotEmpty())
            assertTrue(
                "expected score digits in boxes=$boxes",
                boxes.any { it.text.replace(",", "").replace("，", "").contains("46000") && it.width > 0 && it.height > 0 },
            )

            val blankFuture = CompletableFuture<List<OcrTextBox>?>()
            engine.submitBoxes(160, 48, IntArray(160 * 48) { -1 }) { blankFuture.complete(it) }
            assertEquals(emptyList<OcrTextBox>(), blankFuture.get(10, TimeUnit.SECONDS))
        }
    }

    private fun result(engine: OcrEngine): String? {
        val future = CompletableFuture<String?>()
        engine.submit(1, 1, intArrayOf(-1)) { future.complete(it) }
        return future.get(5, TimeUnit.SECONDS)
    }

    private open class StubBackend : OcrBackend {
        val closed = AtomicInteger()
        override fun warmUp() = Unit
        override fun recognize(image: OcrImage) = "文字"
        override fun close() { closed.incrementAndGet() }
    }
}

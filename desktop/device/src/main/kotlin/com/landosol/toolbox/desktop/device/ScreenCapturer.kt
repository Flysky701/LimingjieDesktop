package com.landosol.toolbox.desktop.device

import com.landosol.toolbox.desktop.device.MuMuRendererCapture.FrameCompatibility
import com.landosol.toolbox.desktop.device.MuMuRendererCapture.MismatchReason
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

class DeviceOperationException(message: String, val adbFailure: AdbFailureKind? = null) : IOException(message)

internal fun AdbResult.requireSuccess(): AdbResult.Success = when (this) {
    is AdbResult.Success -> this
    is AdbResult.Failure -> throw DeviceOperationException(detail, kind)
}

/** Collect only bytes actually received. Screenshot dimensions remain untrusted until shell exit and length validation. */
internal class RawCapturePayload(
    private val pagePool: ArrayDeque<ByteArray>? = null,
) {
    private val pages = mutableListOf<ByteArray>()
    var size = 0
        private set

    fun readPacket(length: Int, readFully: (ByteArray, Int, Int) -> Unit) {
        var remaining = length
        while (remaining > 0) {
            val offset = size % PAGE_SIZE
            if (offset == 0) {
                val pooled = pagePool?.let { pool -> synchronized(pool) { pool.removeLastOrNull() } }
                pages += (pooled ?: ByteArray(PAGE_SIZE))
            }
            val count = minOf(PAGE_SIZE - offset, remaining)
            readFully(pages.last(), offset, count)
            size += count
            remaining -= count
        }
    }

    fun decode(timestampMillis: Long): DeviceFrame = ScreenCapturer.decodeRaw(pages, size, timestampMillis)

    fun releasePages() {
        val pool = pagePool
        if (pool != null) {
            synchronized(pool) {
                for (page in pages) {
                    if (pool.size < MAX_POOLED_PAGES && page.size == PAGE_SIZE) pool.addLast(page)
                }
            }
        }
        pages.clear()
        size = 0
    }

    private companion object {
        const val PAGE_SIZE = 64 * 1024
        const val MAX_POOLED_PAGES = 256
    }
}

class ScreenCapturer internal constructor(
    private val adb: AdbExecutor,
    private val serial: String,
    @Volatile private var fastBackend: FastCaptureBackend?,
    private val clockNanos: () -> Long = System::nanoTime,
) : AutoCloseable {
    constructor(adb: AdbExecutor, serial: String) : this(adb, serial, null)

    @Volatile private var fastValidationPending = false
    private var fastValidationAttempts = 0
    private var deferredFallbackMode: CaptureMode? = null
    private var deferredResult: FastValidationResult? = null

    internal sealed interface FastValidationResult {
        data class Validated(val timing: CaptureTiming) : FastValidationResult
        data class Fallback(val mode: CaptureMode) : FastValidationResult
    }

    suspend fun capture(mode: CaptureMode): DeviceFrame {
        if (mode.isRenderer) {
            val backend = fastBackend?.takeIf { it.mode == mode } ?: throw DeviceOperationException("${mode.label} 渲染截图通道不可用")
            return backend.capture()
        }
        // The built-in executor can decode paged socket output. Other executors retain their binary stdout contract.
        if (mode == CaptureMode.Raw && adb is ProcessAdbExecutor) return adb.captureRaw(serial)
        val args = if (mode == CaptureMode.Raw) listOf("exec-out", "screencap") else listOf("exec-out", "screencap", "-p")
        val result = adb.execute(args, serial, timeoutMillis = 10_000, screenshot = true).requireSuccess()
        return if (mode == CaptureMode.Raw) decodeRaw(result.stdout) else decodePng(result.stdout)
    }

    suspend fun benchmark(onEvent: (String) -> Unit = {}): Pair<List<CaptureTiming>, CaptureMode> {
        val measurements = mutableListOf<CaptureTiming>()
        var referenceMode: CaptureMode? = null
        for (mode in listOf(CaptureMode.Raw, CaptureMode.Png)) {
            val times = mutableListOf<Long>()
            try {
                repeat(5) {
                    val start = clockNanos()
                    capture(mode)
                    times += (clockNanos() - start) / 1_000_000
                }
                val sorted = times.sorted()
                measurements += CaptureTiming(mode, sorted[2], sorted.last())
                if (referenceMode == null || mode == CaptureMode.Raw) referenceMode = mode
            } catch (_: IOException) { /* FB-02: a mode with any failed sample is ineligible. */ }
        }
        val backend = fastBackend
        if (backend != null) {
            if (referenceMode == null) {
                onEvent("无可用 ADB 基准截图，跳过 ${backend.mode.label} 渲染高速截图核验")
                closeFastBackend()
            } else {
                val mode = referenceMode
                validateFastBackend(backend, onEvent, captureReference = { capture(mode) })?.let(measurements::add)
            }
        }
        val best = selectCaptureTiming(measurements) ?: throw DeviceOperationException("Raw 和 PNG 截图均失败，请检查模拟器的 ADB 与渲染设置")
        if (fastValidationPending) deferredFallbackMode = best.mode
        return measurements to (referenceMode?.takeIf { fastValidationPending } ?: best.mode)
    }

    internal suspend fun retryFastValidation(
        reference: DeviceFrame,
        mode: CaptureMode,
        onEvent: (String) -> Unit,
    ): FastValidationResult? {
        deferredResult?.let { return it }
        if (!fastValidationPending) return null
        val backend = fastBackend ?: return null
        val timing = validateFastBackend(backend, onEvent, reference) { capture(mode) }
        val result = when {
            timing != null -> FastValidationResult.Validated(timing)
            fastValidationPending -> return null
            else -> FastValidationResult.Fallback(checkNotNull(deferredFallbackMode))
        }
        // The capture coroutine can be cancelled before it publishes the new mode.
        deferredResult = result
        return result
    }

    internal fun acknowledgeFastValidation() {
        deferredResult = null
        deferredFallbackMode = null
    }

    private suspend fun validateFastBackend(
        backend: FastCaptureBackend,
        onEvent: (String) -> Unit,
        reference: DeviceFrame? = null,
        captureReference: suspend () -> DeviceFrame,
    ): CaptureTiming? {
        return try {
            fastValidationAttempts++
            val first = reference ?: captureReference()
            val candidate = backend.capture()
            var comparison = MuMuRendererCapture.compareFrames(first, candidate)
            if (comparison.reason == MismatchReason.HighMad) {
                comparison = MuMuRendererCapture.compareWithBracket(first, candidate, captureReference(), comparison)
            }
            when (comparison.compatibility) {
                FrameCompatibility.Compatible -> {
                    fastValidationPending = false
                    benchmarkFastBackend(backend, onEvent)
                }
                FrameCompatibility.Incompatible -> {
                    onEvent("${backend.mode.label} 渲染画面与 ADB 画面核验不一致（${comparison.diagnostic}），自动回退 ADB 截图")
                    closeFastBackend()
                    null
                }
                FrameCompatibility.Deferred -> {
                    if (fastValidationAttempts >= MAX_FAST_VALIDATION_ATTEMPTS) {
                        onEvent("${backend.mode.label} 渲染画面核验达到重试上限（${comparison.diagnostic}），继续使用 ADB 截图")
                        closeFastBackend()
                    } else {
                        fastValidationPending = true
                        if (fastValidationAttempts == 1) onEvent("${backend.mode.label} 渲染画面暂缓核验（${comparison.diagnostic}），先使用 ADB 截图")
                    }
                    null
                }
            }
        } catch (error: IOException) {
            onEvent("${backend.mode.label} 渲染画面核验异常，自动回退 ADB 截图：${error.message}")
            closeFastBackend()
            null
        }
    }

    private fun benchmarkFastBackend(backend: FastCaptureBackend, onEvent: (String) -> Unit): CaptureTiming? =
        try {
            val times = List(5) {
                val start = clockNanos()
                backend.capture()
                (clockNanos() - start) / 1_000_000
            }.sorted()
            CaptureTiming(backend.mode, times[2], times.last())
        } catch (error: IOException) {
            onEvent("${backend.mode.label} 高速截图测速失败，回退 ADB 截图：${error.message}")
            closeFastBackend()
            null
        }

    private fun closeFastBackend() {
        fastValidationPending = false
        val existing = fastBackend
        fastBackend = null
        existing?.let { runCatching { it.close() } }
    }

    override fun close() {
        closeFastBackend()
    }

    companion object {
        internal const val SLOW_CAPTURE_MILLIS = 600L
        private const val MAX_FAST_VALIDATION_ATTEMPTS = 5

        internal fun selectCaptureTiming(measurements: List<CaptureTiming>): CaptureTiming? =
            // The LDPlayer channel is deliberately paced. Its interval is not screenshot latency.
            measurements.firstOrNull { it.mode == CaptureMode.LdPlayer && it.p95Millis <= SLOW_CAPTURE_MILLIS }
                ?: measurements.filter { it.p95Millis <= SLOW_CAPTURE_MILLIS }
                .minWithOrNull(compareBy<CaptureTiming> { it.p50Millis }.thenBy { it.mode != CaptureMode.MuMu })
                ?: measurements.minWithOrNull(compareBy<CaptureTiming> { it.p95Millis }.thenBy { it.mode != CaptureMode.MuMu })

        fun decodeRaw(bytes: ByteArray, timestampMillis: Long = System.currentTimeMillis()): DeviceFrame =
            decodeRaw(listOf(bytes), bytes.size, timestampMillis)

        /** Pages begin on pixel boundaries. Only the last page may have unused capacity. */
        internal fun decodeRaw(pages: List<ByteArray>, size: Int, timestampMillis: Long): DeviceFrame {
            if (size < 12) throw DeviceOperationException("Raw 截图头部不完整")
            val header = ByteBuffer.wrap(pages.first()).order(ByteOrder.LITTLE_ENDIAN)
            val width = header.int
            val height = header.int
            val format = header.int
            val pixelCount = width.toLong() * height
            if (width <= 0 || height <= 0 || pixelCount > Int.MAX_VALUE / 4) throw DeviceOperationException("Raw 截图尺寸无效")
            val offset = size.toLong() - pixelCount * 4
            if (offset != 12L && offset != 16L) throw DeviceOperationException("Raw 截图数据长度不符")
            if (format !in setOf(1, 2, 5)) throw DeviceOperationException("Raw 截图像素格式不受支持：$format")
            val pixels = IntArray(pixelCount.toInt())
            var written = 0
            var skip = offset.toInt()
            // Little-endian BGRA words already match ARGB. RGBA/RGBX swap red & blue in the same pass.
            if (format == 5) {
                for (page in pages) {
                    val count = minOf((page.size - skip) / 4, pixels.size - written)
                    ByteBuffer.wrap(page, skip, count * 4).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(pixels, written, count)
                    written += count
                    skip = 0
                }
            } else {
                val forceAlpha = if (format == 2) -0x1000000 else 0
                for (page in pages) {
                    val count = minOf((page.size - skip) / 4, pixels.size - written)
                    var byteIndex = skip
                    val end = written + count
                    while (written < end) {
                        val red = page[byteIndex].toInt() and 0xff
                        val green = page[byteIndex + 1].toInt() and 0xff
                        val blue = page[byteIndex + 2].toInt() and 0xff
                        val alpha = page[byteIndex + 3].toInt() and 0xff
                        pixels[written++] = (alpha shl 24) or (red shl 16) or (green shl 8) or blue or forceAlpha
                        byteIndex += 4
                    }
                    skip = 0
                }
            }
            return DeviceFrame(width, height, pixels, timestampMillis)
        }
        fun decodePng(bytes: ByteArray, timestampMillis: Long = System.currentTimeMillis()): DeviceFrame {
            val image = MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { input ->
                val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull()
                    ?: throw DeviceOperationException("PNG 截图无法解码")
                try {
                    reader.setInput(input, true, true)
                    reader.read(0)
                } finally { reader.dispose() }
            }
            return DeviceFrame(image.width, image.height, image.getRGB(0, 0, image.width, image.height, null, 0, image.width), timestampMillis)
        }
    }
}

package com.landosol.toolbox.desktop.device

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.math.abs

/** Optional low-latency lossless capture backend (e.g. MuMu 12 external_renderer_ipc.dll). */
internal interface FastCaptureBackend : AutoCloseable {
    val mode: CaptureMode
    fun capture(): DeviceFrame
}

/** JNA binding for MuMu 12's `external_renderer_ipc.dll` (Windows x64). */
internal interface NemuIpcLibrary : Library {
    fun nemu_connect(path: WString, index: Int): Int
    fun nemu_disconnect(handle: Int)
    fun nemu_capture_display(
        handle: Int,
        displayId: Int,
        bufferSize: Int,
        width: IntByReference,
        height: IntByReference,
        pixels: Pointer?,
    ): Int
}

/**
 * Worker-JVM-isolated MuMu 12 lossless framebuffer capture via `external_renderer_ipc.dll`.
 *
 * Security & correctness invariants:
 * - Never guesses instance index: binds only to the exact index reported by `MuMuManager.exe info -v all`
 *   for the connected ADB `serial`.
 * - Never reads game memory or injects into Android; consumes only MuMu's official host renderer IPC.
 * - Cross-validated against a live ADB frame during `benchmark()`; any mismatch or native error
 *   cleanly disconnects and falls back to standard Raw/PNG ADB capture.
 */
internal object MuMuRendererCapture {
    private const val DLL_NAME = "external_renderer_ipc.dll"
    private const val DISPLAY_ID = 0
    private const val MAX_PIXELS = 8192L * 8192L
    private const val CROSS_CHECK_GRID_X = 32
    private const val CROSS_CHECK_GRID_Y = 18
    private const val CROSS_CHECK_MAX_MAD = 55.0
    private const val CROSS_CHECK_ORIENTATION_MARGIN = 15.0
    private const val CROSS_CHECK_ANIMATION_MAD = 15.0
    private const val CROSS_CHECK_MIN_COLOR_VARIANCE = 144.0

    internal fun isSupportedHost(): Boolean {
        val os = System.getProperty("os.name").orEmpty()
        val arch = System.getProperty("os.arch").orEmpty()
        return os.startsWith("Windows", ignoreCase = true) && ("64" in arch)
    }

    /**
     * Derives MuMu's installation root from `MuMuManager.exe` across v4 (`shell/`),
     * v5/15 (`nx_main/`), and nested device layouts (`nx_device/<ver>/shell/`).
     */
    internal fun resolveInstallRoot(managerPath: Path): Path {
        val normalized = managerPath.toAbsolutePath().normalize()
        val parent = normalized.parent ?: return normalized
        val parentName = parent.fileName?.toString().orEmpty()
        val stepped = if (parentName.equals("shell", ignoreCase = true) ||
            parentName.equals("nx_main", ignoreCase = true)
        ) {
            parent.parent ?: parent
        } else {
            parent
        }
        val grandParent = stepped.parent
        return if (grandParent?.fileName?.toString().equals("nx_device", ignoreCase = true)) {
            grandParent.parent ?: stepped
        } else {
            stepped
        }
    }

    internal fun androidMajorVersion(release: String?): String? =
        release?.trim()?.takeIf { it.isNotEmpty() }?.let { Regex("^(\\d+)").find(it)?.groupValues?.get(1) }

    /**
     * Candidate locations of `external_renderer_ipc.dll` across MuMu 12 (v4/v5) and MuMu 15 (Android 15).
     * When [androidRelease] is known (e.g. "15" or "12"), the matching `nx_device/<major>*` SDK path
     * is prioritized first so coexisting Android 12 and 15 installations bind the matching library.
     */
    internal fun candidateDllPaths(installRoot: Path, androidRelease: String? = null): List<Path> {
        val root = installRoot.toAbsolutePath().normalize()
        val major = androidMajorVersion(androidRelease)
        val nxDevice = root.resolve("nx_device")
        val discoveredVersionDirs = if (Files.isDirectory(nxDevice)) {
            runCatching {
                Files.list(nxDevice).use { children ->
                    children.filter(Files::isDirectory)
                        .sorted(
                            compareByDescending<Path> { it.fileName?.toString()?.toDoubleOrNull() ?: Double.NEGATIVE_INFINITY }
                                .thenByDescending { it.fileName?.toString().orEmpty() },
                        )
                        .toList()
                }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val result = linkedSetOf<Path>()
        if (major != null) {
            result.add(nxDevice.resolve("$major.0").resolve("shell").resolve("sdk").resolve(DLL_NAME))
            for (dir in discoveredVersionDirs) {
                val name = dir.fileName?.toString().orEmpty()
                if (name == major || name.startsWith("$major.")) {
                    result.add(dir.resolve("shell").resolve("sdk").resolve(DLL_NAME))
                }
            }
            if (major == "12") {
                // MuMu 12 v4 standard path
                result.add(root.resolve("shell").resolve("sdk").resolve(DLL_NAME))
            }
        }
        // MuMu v5/15 unified nx_main placement
        result.add(root.resolve("nx_main").resolve(DLL_NAME))
        // All discovered nx_device/<ver> directories (newest version first, e.g. 15.0 before 12.0)
        for (dir in discoveredVersionDirs) {
            result.add(dir.resolve("shell").resolve("sdk").resolve(DLL_NAME))
        }
        // Explicit defaults for Android 15 and Android 12 when directories aren't listed yet
        result.add(nxDevice.resolve("15.0").resolve("shell").resolve("sdk").resolve(DLL_NAME))
        result.add(nxDevice.resolve("12.0").resolve("shell").resolve("sdk").resolve(DLL_NAME))
        // MuMu 12 v4 standard path
        result.add(root.resolve("shell").resolve("sdk").resolve(DLL_NAME))
        // Root fallback
        result.add(root.resolve(DLL_NAME))
        return result.toList()
    }

    /** Folder paths to pass to `nemu_connect`; always prefers install root first (required by MuMu v4 & v5). */
    internal fun connectFolderCandidates(installRoot: Path, dllPath: Path): List<Path> {
        val root = installRoot.toAbsolutePath().normalize()
        val candidates = linkedSetOf(root)
        // Fallback for builds expecting the `nx_device/<ver>` directory containing `shell/sdk`.
        val sdkDir = dllPath.toAbsolutePath().normalize().parent
        val shellDir = sdkDir?.parent
        val deviceRoot = shellDir?.parent
        if (sdkDir?.fileName?.toString().equals("sdk", ignoreCase = true) &&
            shellDir?.fileName?.toString().equals("shell", ignoreCase = true) &&
            deviceRoot != null
        ) {
            candidates.add(deviceRoot)
        }
        return candidates.toList()
    }

    /**
     * Converts OpenGL bottom-up RGBA bytes (`width * height * 4`) to top-down opaque ARGB `IntArray`.
     * Forces opaque alpha (`0xFF`) to match Android `screencap` output regardless of MuMu renderer backend.
     */
    internal fun decodeBottomUpRgba(
        rgba: ByteArray,
        width: Int,
        height: Int,
        timestampMillis: Long = System.currentTimeMillis(),
    ): DeviceFrame {
        val pixelCount = width.toLong() * height
        if (width <= 0 || height <= 0 || pixelCount > Int.MAX_VALUE / 4) {
            throw DeviceOperationException("MuMu 截图尺寸无效：${width}×${height}")
        }
        val expectedBytes = (pixelCount * 4).toInt()
        if (rgba.size < expectedBytes) {
            throw DeviceOperationException("MuMu 截图缓冲区不足：${rgba.size} < $expectedBytes")
        }
        val pixels = IntArray(pixelCount.toInt())
        val rowBytes = width * 4
        for (dstRow in 0 until height) {
            val srcRow = height - 1 - dstRow
            var srcIndex = srcRow * rowBytes
            var dstIndex = dstRow * width
            val dstEnd = dstIndex + width
            while (dstIndex < dstEnd) {
                val r = rgba[srcIndex].toInt() and 0xff
                val g = rgba[srcIndex + 1].toInt() and 0xff
                val b = rgba[srcIndex + 2].toInt() and 0xff
                pixels[dstIndex++] = -0x1000000 or (r shl 16) or (g shl 8) or b
                srcIndex += 4
            }
        }
        return DeviceFrame(width, height, pixels, timestampMillis)
    }

    internal enum class FrameCompatibility { Compatible, Incompatible, Deferred }

    internal enum class MismatchReason { Dimensions, LowVariance, Flipped, SwappedChannels, HighMad, Animating }

    internal data class FrameComparison(
        val compatibility: FrameCompatibility,
        val reason: MismatchReason? = null,
        val diagnostic: String = "",
        val mad: Double? = null,
    )

    /** Compares dimensions, sampled colors, and orientation against an ADB reference. */
    internal fun frameCompatibility(reference: DeviceFrame, candidate: DeviceFrame): FrameCompatibility =
        compareFrames(reference, candidate).compatibility

    internal fun compareFrames(reference: DeviceFrame, candidate: DeviceFrame): FrameComparison {
        val w = reference.width
        val h = reference.height
        if (w <= 0 || h <= 0 || w != candidate.width || h != candidate.height) {
            return FrameComparison(
                FrameCompatibility.Incompatible, MismatchReason.Dimensions,
                "尺寸 ADB ${w}×$h / MuMu ${candidate.width}×${candidate.height}",
            )
        }
        val stepX = maxOf(1, w / CROSS_CHECK_GRID_X)
        val stepY = maxOf(1, h / CROSS_CHECK_GRID_Y)
        var diffSum = 0L
        var flippedDiffSum = 0L
        var swappedDiffSum = 0L
        var samples = 0L
        val referenceVariation = RgbVariation()
        val candidateVariation = RgbVariation()
        var y = stepY / 2
        while (y < h) {
            val refRowOffset = y * w
            val flippedRowOffset = (h - 1 - y) * w
            var x = stepX / 2
            while (x < w) {
                val refPx = reference.pixels[refRowOffset + x]
                val candPx = candidate.pixels[refRowOffset + x]
                val flippedPx = candidate.pixels[flippedRowOffset + x]
                diffSum += channelDiff(refPx, candPx)
                flippedDiffSum += channelDiff(refPx, flippedPx)
                val swappedPx = ((candPx and 0xff) shl 16) or (candPx and 0xff00) or ((candPx ushr 16) and 0xff)
                swappedDiffSum += channelDiff(refPx, swappedPx)
                referenceVariation.add(refPx)
                candidateVariation.add(candPx)
                samples++
                x += stepX
            }
            y += stepY
        }
        val channels = samples * 3.0
        val mad = diffSum / channels
        val flippedMad = flippedDiffSum / channels
        val swappedMad = swappedDiffSum / channels
        val referenceFlat = referenceVariation.isLow(samples)
        val candidateFlat = candidateVariation.isLow(samples)
        // A nearly uniform loading frame cannot establish that the backends see the same screen.
        if ((referenceFlat || candidateFlat) && mad <= CROSS_CHECK_MAX_MAD) {
            val flat = if (referenceFlat && candidateFlat) "ADB / MuMu" else if (referenceFlat) "ADB" else "MuMu"
            return FrameComparison(FrameCompatibility.Deferred, MismatchReason.LowVariance, "$flat 画面方差低", mad)
        }
        val checkOrientation = !referenceFlat && !candidateFlat
        return when {
            checkOrientation && flippedMad <= swappedMad && flippedMad <= CROSS_CHECK_MAX_MAD &&
                flippedMad + CROSS_CHECK_ORIENTATION_MARGIN < mad ->
                FrameComparison(FrameCompatibility.Incompatible, MismatchReason.Flipped, "画面上下翻转", mad)
            checkOrientation && swappedMad <= CROSS_CHECK_MAX_MAD && swappedMad + CROSS_CHECK_ORIENTATION_MARGIN < mad ->
                FrameComparison(FrameCompatibility.Incompatible, MismatchReason.SwappedChannels, "红蓝通道互换", mad)
            mad > CROSS_CHECK_MAX_MAD ->
                FrameComparison(FrameCompatibility.Incompatible, MismatchReason.HighMad, "MAD ${formatMad(mad)}", mad)
            else -> FrameComparison(FrameCompatibility.Compatible, mad = mad)
        }
    }

    internal fun compareWithBracket(reference: DeviceFrame, candidate: DeviceFrame, nextReference: DeviceFrame, comparison: FrameComparison): FrameComparison {
        val referenceChange = compareFrames(reference, nextReference).mad
            ?: return compareFrames(nextReference, candidate)
        if (referenceChange < CROSS_CHECK_ANIMATION_MAD) return comparison
        return FrameComparison(
            FrameCompatibility.Deferred, MismatchReason.Animating,
            "${comparison.diagnostic}，前后 ADB 帧 MAD ${formatMad(referenceChange)}",
            comparison.mad,
        )
    }

    private fun formatMad(value: Double): Double = kotlin.math.round(value * 10) / 10

    private class RgbVariation {
        private val sums = LongArray(3)
        private var squares = 0L

        fun add(pixel: Int) {
            for (channel in sums.indices) {
                val value = (pixel ushr (channel * 8)) and 0xff
                sums[channel] += value.toLong()
                squares += (value * value).toLong()
            }
        }

        fun isLow(samples: Long): Boolean {
            val count = samples.toDouble()
            val meanSquares = sums.sumOf {
                val mean = it / count
                mean * mean
            }
            return (squares / count - meanSquares) / sums.size < CROSS_CHECK_MIN_COLOR_VARIANCE
        }
    }

    private fun channelDiff(a: Int, b: Int): Long {
        val dr = abs(((a ushr 16) and 0xff) - ((b ushr 16) and 0xff))
        val dg = abs(((a ushr 8) and 0xff) - ((b ushr 8) and 0xff))
        val db = abs((a and 0xff) - (b and 0xff))
        return (dr + dg + db).toLong()
    }

    internal suspend fun tryOpen(
        serial: String,
        adbExecutable: String,
        expectedSize: Pair<Int, Int>,
        androidRelease: String? = null,
        onEvent: (String) -> Unit,
    ): FastCaptureBackend? {
        if (!isSupportedHost()) return null
        var opened: FastCaptureBackend? = null
        return try {
            withContext(Dispatchers.IO) {
                val binding = MuMuDeviceDiscovery.resolveInstance(serial, adbExecutable) ?: return@withContext null
                val installRoot = resolveInstallRoot(binding.managerPath)
                val dllPaths = candidateDllPaths(installRoot, androidRelease).filter(Files::isRegularFile)
                if (dllPaths.isEmpty()) {
                    onEvent("未找到 MuMu 渲染截图库（$DLL_NAME），继续使用 ADB 截图")
                    return@withContext null
                }
                val candidate = openFirstWorking(
                    installRoot = installRoot,
                    dllPaths = dllPaths,
                    instanceIndex = binding.instanceIndex,
                    expectedSize = expectedSize,
                    androidRelease = androidRelease,
                    loadLibrary = { path -> Native.load(path.toAbsolutePath().toString(), NemuIpcLibrary::class.java) },
                    onEvent = onEvent,
                ) ?: return@withContext null
                opened = candidate
                if (!currentCoroutineContext().isActive) {
                    candidate.close()
                    opened = null
                    throw CancellationException("MuMu 渲染通道打开期间已取消")
                }
                candidate
            }
        } catch (cancelled: CancellationException) {
            // Closes the handle even if cancellation happens while dispatching back from Dispatchers.IO.
            opened?.close()
            throw cancelled
        }
    }

    internal fun openFirstWorking(
        installRoot: Path,
        dllPaths: List<Path>,
        instanceIndex: Int,
        expectedSize: Pair<Int, Int>,
        androidRelease: String? = null,
        loadLibrary: (Path) -> NemuIpcLibrary,
        onEvent: (String) -> Unit,
    ): FastCaptureBackend? {
        val lastErrors = mutableListOf<String>()
        for (dllPath in dllPaths) {
            val attemptEvents = mutableListOf<String>()
            val opened = openWithLibrary(
                installRoot = installRoot,
                dllPath = dllPath,
                instanceIndex = instanceIndex,
                expectedSize = expectedSize,
                androidRelease = androidRelease,
                loadLibrary = loadLibrary,
                onEvent = attemptEvents::add,
            )
            if (opened != null) {
                attemptEvents.forEach(onEvent)
                return opened
            }
            lastErrors.clear()
            lastErrors.addAll(attemptEvents)
        }
        lastErrors.forEach(onEvent)
        return null
    }

    internal fun openWithLibrary(
        installRoot: Path,
        dllPath: Path,
        instanceIndex: Int,
        expectedSize: Pair<Int, Int>,
        loadLibrary: (Path) -> NemuIpcLibrary,
        onEvent: (String) -> Unit,
        androidRelease: String? = null,
    ): FastCaptureBackend? {
        val library = try {
            loadLibrary(dllPath)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            onEvent("加载 MuMu 渲染截图库失败，回退 ADB 截图：${error.message ?: error.javaClass.simpleName}")
            return null
        }
        var handle = 0
        for (folder in connectFolderCandidates(installRoot, dllPath)) {
            val candidate = try {
                library.nemu_connect(WString(folder.toString()), instanceIndex)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                onEvent("连接 MuMu 渲染通道异常，回退 ADB 截图：${error.message ?: error.javaClass.simpleName}")
                return null
            }
            if (candidate > 0) {
                handle = candidate
                break
            }
        }
        if (handle <= 0) {
            onEvent("MuMu 渲染通道连接失败（实例 #$instanceIndex），回退 ADB 截图")
            return null
        }
        val session = Session(library, handle, instanceIndex)
        return try {
            val probed = session.probeDimensions()
            val matchesArea = maxOf(probed.first, probed.second) == maxOf(expectedSize.first, expectedSize.second) &&
                minOf(probed.first, probed.second) == minOf(expectedSize.first, expectedSize.second)
            if (!matchesArea) {
                session.close()
                onEvent("MuMu 渲染通道尺寸（${probed.first}×${probed.second}）与设备尺寸（${expectedSize.first}×${expectedSize.second}）不一致，回退 ADB 截图")
                null
            } else {
                val versionSuffix = androidRelease?.trim()?.takeIf { it.isNotEmpty() }?.let { "，Android $it" }.orEmpty()
                onEvent("已启用 MuMu 渲染高速截图通道（实例 #$instanceIndex$versionSuffix）")
                session
            }
        } catch (cancelled: CancellationException) {
            session.close()
            throw cancelled
        } catch (error: Throwable) {
            session.close()
            onEvent("MuMu 渲染通道探针失败，回退 ADB 截图：${error.message ?: error.javaClass.simpleName}")
            null
        }
    }

    internal class Session(
        private val library: NemuIpcLibrary,
        private val handle: Int,
        private val instanceIndex: Int,
        private val clockMillis: () -> Long = System::currentTimeMillis,
    ) : FastCaptureBackend {
        override val mode: CaptureMode = CaptureMode.MuMu
        private val closed = AtomicBoolean(false)
        private val nativeLock = ReentrantLock()
        private var nativeBuffer: Memory? = null
        private var scratchBytes: ByteArray = ByteArray(0)
        private var allocatedByteSize: Int = 0
        private var cachedWidth: Int = 0
        private var cachedHeight: Int = 0

        internal fun probeDimensions(): Pair<Int, Int> {
            nativeLock.lock()
            try {
                return probeDimensionsLocked()
            } finally {
                nativeLock.unlock()
            }
        }

        private fun probeDimensionsLocked(): Pair<Int, Int> {
            check(!closed.get()) { "MuMu 截图通道已关闭" }
            val widthRef = IntByReference(0)
            val heightRef = IntByReference(0)
            val code = library.nemu_capture_display(handle, DISPLAY_ID, 0, widthRef, heightRef, null)
            if (code != 0) throw DeviceOperationException("MuMu 渲染通道查询分辨率失败（code=$code）")
            val width = widthRef.value
            val height = heightRef.value
            val pixelCount = width.toLong() * height
            if (width <= 0 || height <= 0 || pixelCount > MAX_PIXELS) {
                throw DeviceOperationException("MuMu 渲染通道返回无效分辨率：${width}×${height}")
            }
            cachedWidth = width
            cachedHeight = height
            return width to height
        }

        private fun ensureBufferLocked(byteSize: Int): Memory {
            val existing = nativeBuffer
            if (existing != null && allocatedByteSize == byteSize) return existing
            existing?.let { runCatching { it.close() } }
            val next = Memory(byteSize.toLong())
            nativeBuffer = next
            scratchBytes = ByteArray(byteSize)
            allocatedByteSize = byteSize
            return next
        }

        override fun capture(): DeviceFrame {
            if (closed.get()) throw DeviceOperationException("MuMu 渲染截图通道已关闭")
            nativeLock.lock()
            try {
                if (closed.get()) throw DeviceOperationException("MuMu 渲染截图通道已关闭")
                if (allocatedByteSize == 0) {
                    val (w, h) = probeDimensionsLocked()
                    ensureBufferLocked(Math.multiplyExact(Math.multiplyExact(w, h), 4))
                }
                val widthRef = IntByReference(cachedWidth)
                val heightRef = IntByReference(cachedHeight)
                var buffer = ensureBufferLocked(allocatedByteSize)
                var code = library.nemu_capture_display(handle, DISPLAY_ID, allocatedByteSize, widthRef, heightRef, buffer)
                if (code != 0) {
                    // Resolution may have grown (or surface rotated); re-probe dimensions and retry once.
                    val (w, h) = probeDimensionsLocked()
                    val nextBytes = Math.multiplyExact(Math.multiplyExact(w, h), 4)
                    buffer = ensureBufferLocked(nextBytes)
                    widthRef.value = w
                    heightRef.value = h
                    code = library.nemu_capture_display(handle, DISPLAY_ID, allocatedByteSize, widthRef, heightRef, buffer)
                    if (code != 0) {
                        throw DeviceOperationException("MuMu 渲染截图失败（实例 #$instanceIndex，code=$code）")
                    }
                }
                val width = widthRef.value
                val height = heightRef.value
                val pixelCount = width.toLong() * height
                if (width <= 0 || height <= 0 || pixelCount > allocatedByteSize.toLong() / 4L) {
                    throw DeviceOperationException("MuMu 渲染截图尺寸异常：${width}×${height}")
                }
                cachedWidth = width
                cachedHeight = height
                val byteCount = (pixelCount * 4L).toInt()
                buffer.read(0L, scratchBytes, 0, byteCount)
                return decodeBottomUpRgba(scratchBytes, width, height, clockMillis())
            } finally {
                nativeLock.unlock()
            }
        }

        private fun releaseNativeResourcesLocked() {
            val existing = nativeBuffer
            nativeBuffer = null
            scratchBytes = ByteArray(0)
            allocatedByteSize = 0
            existing?.let { runCatching { it.close() } }
            runCatching { library.nemu_disconnect(handle) }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            if (nativeLock.tryLock()) {
                val caller = Thread.currentThread()
                val wasInterrupted = caller.isInterrupted
                try {
                    releaseNativeResourcesLocked()
                } finally {
                    nativeLock.unlock()
                    if (wasInterrupted) caller.interrupt()
                }
            } else {
                // Keep teardown independent of an in-flight DLL call, including the lock handoff.
                thread(isDaemon = true, name = "mumu-renderer-close") {
                    nativeLock.withLock { releaseNativeResourcesLocked() }
                }
            }
        }
    }
}

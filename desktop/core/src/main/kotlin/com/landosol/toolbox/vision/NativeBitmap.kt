package com.landosol.toolbox.vision

import com.landosol.toolbox.core.MonotonicClock
import com.landosol.toolbox.automation.capture.CapturedFrame
import com.landosol.toolbox.labyrinth.vision.DesktopLabyrinthEntryFrameProcessor
import com.landosol.toolbox.labyrinth.vision.LabyrinthEntryFrameResult
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.awt.image.DirectColorModel
import java.awt.image.Raster
import java.io.OutputStream
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

class NativeBitmap private constructor(val width: Int, val height: Int, private var pixels: IntArray?) {
    enum class CompressFormat { JPEG, PNG }
    val isRecycled: Boolean get() = pixels == null
    val allocationByteCount: Int get() = data().size * 4
    val byteCount: Int get() = allocationByteCount
    fun recycle() { pixels = null }
    /** The frame owns this immutable bitmap until all recognition leases have closed. */
    internal fun capturedFrame(timestampMillis: Long, sequence: Long, capturedAtElapsedRealtimeMillis: Long,
        captureConvertMillis: Long): CapturedFrame = CapturedFrame(
        bitmap = this,
        timestampMillis = timestampMillis,
        frameSequence = sequence,
        captureConvertMillis = captureConvertMillis,
        capturedAtElapsedRealtimeMillis = capturedAtElapsedRealtimeMillis,
        enqueuedAtElapsedRealtimeMillis = MonotonicClock.elapsedRealtime(),
        argbPixels = data(),
    )
    private fun data(): IntArray = checkNotNull(pixels) { "Cannot access a recycled bitmap" }
    fun getPixel(x: Int, y: Int): Int { checkRect(x, y, 1, 1); return data()[y * width + x] }
    fun getPixels(destination: IntArray, offset: Int, stride: Int, x: Int, y: Int, width: Int, height: Int) {
        val source = data()
        checkRect(x, y, width, height)
        require(kotlin.math.abs(stride) >= width)
        for (row in 0 until height) source.copyInto(destination, offset + row * stride, (y + row) * this.width + x, (y + row) * this.width + x + width)
    }
    fun copyToPixelImage(): PixelImage = PixelImage(width, height, data().copyOf())

    /** Synchronous read-only pixel view for callers already holding the bitmap's frame lease. */
    internal fun borrowPixelImage(): PixelImage = PixelImage(width, height, data())

    private fun checkRect(x: Int, y: Int, w: Int, h: Int) {
        require(x >= 0 && y >= 0 && w >= 0 && h >= 0 && x.toLong() + w <= width && y.toLong() + h <= height)
    }
    fun toBufferedImage(rgb: Boolean = false): BufferedImage = BufferedImage(width, height, if (rgb) BufferedImage.TYPE_INT_RGB else BufferedImage.TYPE_INT_ARGB).apply {
        setRGB(0, 0, width, height, data(), 0, width)
    }
    /** Only synchronous readers may use this view; the public conversion stays a copy. */
    private fun imageView(rgb: Boolean = false): BufferedImage {
        val data = data()
        val masks = if (rgb) intArrayOf(0xff0000, 0xff00, 0xff) else intArrayOf(0xff0000, 0xff00, 0xff, -0x1000000)
        val raster = Raster.createPackedRaster(DataBufferInt(data, data.size), width, height, width, masks, null)
        val color = DirectColorModel(if (rgb) 24 else 32, masks[0], masks[1], masks[2], if (rgb) 0 else masks[3])
        return BufferedImage(color, raster, false, null)
    }
    fun compress(format: CompressFormat, quality: Int, stream: OutputStream): Boolean {
        require(quality in 0..100)
        val image = imageView(format == CompressFormat.JPEG)
        if (format == CompressFormat.PNG) return ImageIO.write(image, "png", stream)
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val output = javax.imageio.stream.MemoryCacheImageOutputStream(stream)
        try {
            writer.output = output
            val parameters = writer.defaultWriteParam.apply { compressionMode = ImageWriteParam.MODE_EXPLICIT; compressionQuality = quality / 100f }
            writer.write(null, javax.imageio.IIOImage(image, null, null), parameters)
            output.flush()
            return true
        } finally { writer.dispose() }
    }
    companion object {
        /** Confine the pixel view to the synchronous page recognizer. Its public result contains decisions. */
        internal fun recognizeLabyrinthFrame(
            processor: DesktopLabyrinthEntryFrameProcessor,
            frame: CapturedFrame,
        ): LabyrinthEntryFrameResult {
            val bitmap = frame.bitmap
            require(!bitmap.isRecycled) { "截图 NativeBitmap 已释放" }
            return processor.process(frame, PixelImage(bitmap.width, bitmap.height, bitmap.data()))
        }

        fun create(pixels: IntArray, width: Int, height: Int): NativeBitmap {
            require(width > 0 && height > 0 && width.toLong() * height <= pixels.size)
            return NativeBitmap(width, height, pixels.copyOf(width * height))
        }
        fun create(width: Int, height: Int): NativeBitmap {
            require(width > 0 && height > 0)
            return NativeBitmap(width, height, IntArray(Math.multiplyExact(width, height)))
        }
        /** Internal decode results own fresh arrays; caller-provided arrays still copy above. */
        internal fun fromOwnedPixels(pixels: IntArray, width: Int, height: Int): NativeBitmap {
            require(width > 0 && height > 0 && width.toLong() * height == pixels.size.toLong())
            return NativeBitmap(width, height, pixels)
        }
        fun create(source: NativeBitmap, x: Int, y: Int, width: Int, height: Int): NativeBitmap {
            source.data(); source.checkRect(x, y, width, height); require(width > 0 && height > 0)
            if (x == 0 && y == 0 && width == source.width && height == source.height) return source
            val data = IntArray(width * height)
            source.getPixels(data, 0, width, x, y, width, height)
            return NativeBitmap(width, height, data)
        }
        fun createScaled(source: NativeBitmap, width: Int, height: Int, filter: Boolean): NativeBitmap {
            source.data(); require(width > 0 && height > 0)
            if (width == source.width && height == source.height) return source
            val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
            image.createGraphics().let { g ->
                try {
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, if (filter) RenderingHints.VALUE_INTERPOLATION_BILINEAR else RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR)
                    g.drawImage(source.imageView(), 0, 0, width, height, null)
                } finally { g.dispose() }
            }
            // This newly created TYPE_INT_ARGB raster is contiguous and exclusively owned.
            return NativeBitmap(width, height, (image.raster.dataBuffer as DataBufferInt).data)
        }
    }
}

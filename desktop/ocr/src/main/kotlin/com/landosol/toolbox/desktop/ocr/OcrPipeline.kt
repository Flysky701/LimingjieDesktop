package com.landosol.toolbox.desktop.ocr

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.awt.image.DirectColorModel
import java.awt.image.Raster
import kotlin.math.*

private val rgbModel = DirectColorModel(24, 0xff0000, 0xff00, 0xff)

/** Image and model operations are internal so production and deterministic tests use one pipeline. */
internal data class OcrImage(val width: Int, val height: Int, val pixels: IntArray) {
    init { require(width > 0 && height > 0 && width.toLong() * height == pixels.size.toLong()) }

    fun resize(targetWidth: Int, targetHeight: Int): OcrImage {
        if (width == targetWidth && height == targetHeight) return this
        // Java2D reads this RGB view synchronously. The caller retains its input pixels.
        val raster = Raster.createPackedRaster(DataBufferInt(pixels, pixels.size), width, height, width, rgbModel.masks, null)
        val source = BufferedImage(rgbModel, raster, false, null)
        val target = BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB)
        target.createGraphics().useGraphics { g ->
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.drawImage(source, 0, 0, targetWidth, targetHeight, null)
        }
        return OcrImage(targetWidth, targetHeight, (target.raster.dataBuffer as DataBufferInt).data)
    }

    fun crop(box: TextBox): OcrImage {
        val copy = IntArray(box.width * box.height)
        repeat(box.height) { y -> pixels.copyInto(copy, y * box.width, (box.top + y) * width + box.left, (box.top + y) * width + box.right) }
        return OcrImage(box.width, box.height, copy)
    }
}

private inline fun java.awt.Graphics2D.useGraphics(block: (java.awt.Graphics2D) -> Unit) = try { block(this) } finally { dispose() }

internal data class TextBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
}

internal data class TensorImage(val width: Int, val height: Int, val values: FloatArray)
internal data class RecognizedText(val box: TextBox, val text: String, val confidence: Float)

internal object OcrPreprocessing {
    private const val MAX_REUSABLE_FLOATS = 3 * 512 * 512
    private val scratchFloats = ThreadLocal<FloatArray?>()

    private fun channelValues(mean: Float, std: Float) = FloatArray(256) { (it / 255f - mean) / std }
    private val detectionChannels = arrayOf(channelValues(.485f, .229f), channelValues(.456f, .224f), channelValues(.406f, .225f))
    private val recognitionChannels = channelValues(.5f, .5f).let { arrayOf(it, it, it) }

    fun detection(image: OcrImage): TensorImage {
        val minScale = max(1.0, 32.0 / min(image.width, image.height))
        val maxScale = min(1.0, 960.0 / (max(image.width, image.height) * minScale))
        val ratio = minScale * maxScale
        val width = max(32, (image.width * ratio / 32.0).roundToInt() * 32)
        val height = max(32, (image.height * ratio / 32.0).roundToInt() * 32)
        return normalized(image.resize(width, height), detectionChannels)
    }

    fun recognition(image: OcrImage): TensorImage {
        val contentWidth = ceil(48.0 * image.width / image.height).toInt().coerceIn(1, 1280)
        // PaddleOCR uses rec_image_shape=(3,48,320): short lines are padded on the right,
        // rather than presenting the recognizer with an arbitrarily narrow sequence.
        val width = max(320, contentWidth)
        // The recognizer expects height 48; extremely wide text is downscaled to fit then padded.
        val height = if (48.0 * image.width / image.height > 1280) max(1, (image.height * 1280.0 / image.width).roundToInt()) else 48
        return normalized(image.resize(contentWidth, height), recognitionChannels, width, 48)
    }

    private fun normalized(image: OcrImage, channels: Array<FloatArray>,
        width: Int = image.width, height: Int = image.height): TensorImage {
        val size = width * height
        val required = size * 3
        val values = if (required <= MAX_REUSABLE_FLOATS) {
            val existing = scratchFloats.get()
            if (existing != null && existing.size == required) {
                if (width != image.width || height != image.height) java.util.Arrays.fill(existing, 0f)
                existing
            } else {
                FloatArray(required).also { scratchFloats.set(it) }
            }
        } else {
            FloatArray(required)
        }
        val (blue, green, red) = channels
        val pixels = image.pixels
        val srcWidth = image.width
        val srcHeight = image.height
        val size2 = size * 2
        // Write directly into the padded planes; untouched right/bottom padding stays zero.
        for (y in 0 until srcHeight) {
            val srcRow = y * srcWidth
            val dstRow = y * width
            for (x in 0 until srcWidth) {
                val pixel = pixels[srcRow + x]
                val at = dstRow + x
                values[at] = blue[pixel and 255]
                values[size + at] = green[(pixel ushr 8) and 255]
                values[size2 + at] = red[(pixel ushr 16) and 255]
            }
        }
        return TensorImage(width, height, values)
    }
}

/** DB component boxes use the SPEC-20 axis-aligned approximation; no recognition policy is changed. */
internal object OcrPostprocessing {
    private const val MAX_REUSABLE_CELLS = 512 * 512
    private val scratchVisited = ThreadLocal<BooleanArray?>()
    private val scratchQueue = ThreadLocal<IntArray?>()

    fun boxes(probabilities: FloatArray, width: Int, height: Int, originalWidth: Int, originalHeight: Int): List<TextBox> {
        val total = probabilities.size
        require(total == width * height)
        val visited = if (total <= MAX_REUSABLE_CELLS) {
            val existing = scratchVisited.get()
            if (existing != null && existing.size >= total) {
                java.util.Arrays.fill(existing, 0, total, false)
                existing
            } else {
                BooleanArray(total).also { scratchVisited.set(it) }
            }
        } else {
            BooleanArray(total)
        }
        val queue = if (total <= MAX_REUSABLE_CELLS) {
            val existing = scratchQueue.get()
            if (existing != null && existing.size >= total) existing
            else IntArray(total).also { scratchQueue.set(it) }
        } else {
            IntArray(total)
        }
        val result = mutableListOf<TextBox>()
        for (start in probabilities.indices) {
            if (visited[start] || probabilities[start] <= .3f) continue
            var head = 0
            var tail = 1
            queue[0] = start
            visited[start] = true
            var minX = start % width
            var maxX = minX
            var minY = start / width
            var maxY = minY
            while (head < tail) {
                val index = queue[head++]
                val x = index % width
                val y = index / width
                minX = min(minX, x); maxX = max(maxX, x)
                minY = min(minY, y); maxY = max(maxY, y)
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx
                    val ny = y + dy
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val next = ny * width + nx
                    if (!visited[next] && probabilities[next] > .3f) {
                        visited[next] = true
                        queue[tail++] = next
                    }
                }
            }
            val boxWidth = maxX - minX + 1
            val boxHeight = maxY - minY + 1
            var score = 0.0
            for (y in minY..maxY) for (x in minX..maxX) score += probabilities[y * width + x]
            if (score / (boxWidth * boxHeight) < .6) continue
            val offset = boxWidth.toDouble() * boxHeight * 1.5 / (2 * (boxWidth + boxHeight))
            val left = floor((minX - offset) * originalWidth / width).toInt().coerceIn(0, originalWidth)
            val top = floor((minY - offset) * originalHeight / height).toInt().coerceIn(0, originalHeight)
            val right = ceil((maxX + 1 + offset) * originalWidth / width).toInt().coerceIn(0, originalWidth)
            val bottom = ceil((maxY + 1 + offset) * originalHeight / height).toInt().coerceIn(0, originalHeight)
            if (right - left >= 3 && bottom - top >= 3) result += TextBox(left, top, right, bottom)
        }
        return result
    }

    fun ctc(indices: IntArray, probabilities: FloatArray, dictionary: List<String>): Pair<String, Float> {
        require(indices.size == probabilities.size)
        val text = StringBuilder()
        var prior = -1
        var confidence = 0f
        var retained = 0
        indices.forEachIndexed { step, best ->
            require(best in dictionary.indices)
            if (best != 0 && best != prior) {
                text.append(dictionary[best]); confidence += probabilities[step]; retained++
            }
            prior = best
        }
        val score = if (retained == 0) 0f else confidence / retained
        return (if (score < .5f) "" else text.toString()) to score
    }

    fun join(items: List<RecognizedText>): String {
        val rows = mutableListOf<MutableList<RecognizedText>>()
        for (item in items.filter { it.text.isNotBlank() && it.confidence >= .5f }.sortedBy { it.box.top + it.box.height / 2.0 }) {
            val row = rows.lastOrNull()
            val anchor = row?.firstOrNull()?.box
            val overlap = if (anchor == null) 0 else min(anchor.bottom, item.box.bottom) - max(anchor.top, item.box.top)
            if (anchor != null && overlap >= item.box.height * .5) row.add(item)
            else rows += mutableListOf(item)
        }
        return rows.joinToString("\n") { row -> row.sortedBy { it.box.left }.joinToString(" ") { it.text } }.trim()
    }
}

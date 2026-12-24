package com.landosol.toolbox.desktop.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.max
import kotlin.math.min

/** Shared by OCR and battle inference, including when the battle model loads first. */
object DesktopOrtEnvironment {
    val instance: OrtEnvironment by lazy {
        if (System.getProperty("os.name").startsWith("Windows")) {
            listOf("msvcp140.dll", "vcruntime140_1.dll").forEach { name ->
                val library = Path.of(System.getProperty("java.home"), "bin", name)
                if (Files.isRegularFile(library)) System.load(library.toAbsolutePath().toString())
            }
        }
        OrtEnvironment.getEnvironment()
    }
}

/** Native model ownership and inference, confined to the engine's single worker thread. */
internal class OnnxBackend(
    private val debug: (String) -> Unit,
) : OcrBackend {
    constructor() : this({})
    private val environment = DesktopOrtEnvironment.instance
    private val detection: OrtSession
    private val recognition: OrtSession
    private val dictionary: List<String>
    private val noShrinkOptions: OrtSession.RunOptions
    private val shrinkOptions: OrtSession.RunOptions

    init {
        val opened = ArrayList<AutoCloseable>(4)
        try {
            OrtSession.SessionOptions().use { options ->
                // Each active device has its own inference worker and model sessions.
                options.setIntraOpNumThreads(min(3, max(1, Runtime.getRuntime().availableProcessors() / 2)))
                options.setInterOpNumThreads(1)
                // Variable game ROIs must not keep the largest activation arena indefinitely.
                options.setMemoryPatternOptimization(false)
                options.addConfigEntry("session.intra_op.allow_spinning", "0")
                options.addConfigEntry("session.inter_op.allow_spinning", "0")
                options.addConfigEntry("session.set_denormal_as_zero", "1")
                detection = environment.createSession(resource("ch_PP-OCRv5_det_mobile.onnx"), options).also { opened.add(it) }
                recognition = environment.createSession(resource("ch_PP-OCRv5_rec_mobile_ctc.onnx"), options).also { opened.add(it) }
            }
            val characters = resource("ppocrv5_dict.txt").toString(Charsets.UTF_8).lineSequence().filter { it.isNotEmpty() }.toList()
            dictionary = listOf("") + characters + " "
            check(recognition.metadata.customMetadata["desktop_ctc_classes"]?.toIntOrNull() == dictionary.size) {
                "OCR 模型字符数与字典不一致"
            }
            noShrinkOptions = OrtSession.RunOptions().also { opened.add(it) }
            shrinkOptions = OrtSession.RunOptions().also { opened.add(it) }
            shrinkOptions.addRunConfigEntry("memory.enable_memory_arena_shrinkage", "cpu:0")
        } catch (failure: Throwable) {
            for (index in opened.lastIndex downTo 0) {
                try {
                    opened[index].close()
                } catch (closing: Throwable) {
                    if (closing !== failure) failure.addSuppressed(closing)
                }
            }
            throw failure
        }
    }

    private fun resource(name: String): ByteArray = checkNotNull(javaClass.getResourceAsStream("/ocr/$name")) { "缺少 OCR 资源 $name" }.use { it.readBytes() }

    override fun warmUp() {
        val blank = OcrImage(64, 48, IntArray(64 * 48) { -1 })
        detect(blank, shrinkAfter = false)
        recognizeLine(blank, shrinkAfter = true)
    }

    override fun recognize(image: OcrImage): String = recognize(image, OcrMode.AUTO_DETECT, shrinkAfter = true)

    override fun recognizeTextBoxes(image: OcrImage, shrinkAfter: Boolean): List<OcrTextBox> {
        val nonSolid = image.pixels.any { (it and 0xffffff) != (image.pixels[0] and 0xffffff) }
        if (!nonSolid) return emptyList()
        return recognizeBoxes(image, shrinkAfter = shrinkAfter).map { item ->
            OcrTextBox(
                left = item.box.left,
                top = item.box.top,
                right = item.box.right,
                bottom = item.box.bottom,
                text = item.text,
                confidence = item.confidence,
            )
        }
    }

    override fun recognize(image: OcrImage, mode: OcrMode, shrinkAfter: Boolean): String {
        val nonSolid = image.pixels.any { (it and 0xffffff) != (image.pixels[0] and 0xffffff) }
        if (!nonSolid) return ""
        val compactCrop = image.width in 32..256 && image.height in 32..256 &&
            image.width * 2 >= image.height && image.height * 2 >= image.width
        val singleLineWideCrop = image.height in 32..256 && image.width in 32..1400 &&
            image.width * 2 >= image.height && image.height * 8 >= image.width

        if (mode == OcrMode.SINGLE_LINE_DIRECT) {
            val direct = recognizeLine(image, shrinkAfter = shrinkAfter).first
            if (direct.isNotBlank()) return direct
            // Never lose detector recovery on wide 3x retries (e.g. 1170x165 shop titles).
            val detected = recognizeBoxes(image, shrinkAfter = shrinkAfter)
            if (detected.isNotEmpty()) return OcrPostprocessing.join(detected)
            if (compactCrop || singleLineWideCrop) {
                return recognizeBorderPadded(image, shrinkAfter = shrinkAfter)
            }
            return ""
        }

        val recognized = recognizeBoxes(image, shrinkAfter = shrinkAfter)
        // FB-14: isolated, outlined counters and single-line banners can produce an all-zero
        // detector map. Allow direct recognizer + border-padded detection fallback on compact crops
        // and wide single-line crops (coin balances, role names, shop/refresh labels), while keeping
        // large multi-line crops on detection only and solid images empty.
        if (recognized.isEmpty() && (compactCrop || singleLineWideCrop)) {
            debug("OCR 单行区域整图识别：${image.width}×${image.height}")
            val direct = recognizeLine(image, shrinkAfter = shrinkAfter).first
            if (direct.isNotBlank()) return direct
            // FB-14: contextual pixels at an ROI edge can suppress the detector. Only after
            // both original attempts fail, give it one black border, without changing pixels
            // inside the crop or relaxing either confidence threshold. Do not recurse.
            return recognizeBorderPadded(image, shrinkAfter = shrinkAfter)
        }
        return OcrPostprocessing.join(recognized)
    }

    private fun recognizeBorderPadded(image: OcrImage, shrinkAfter: Boolean): String {
        val margin = min(image.width, image.height) / 4
        val width = image.width + 2 * margin
        val height = image.height + 2 * margin
        val pixels = IntArray(width * height) { -0x1000000 }
        repeat(image.height) { y ->
            image.pixels.copyInto(pixels, (y + margin) * width + margin, y * image.width, (y + 1) * image.width)
        }
        debug("OCR 单行区域补边检测：${image.width}×${image.height}，边距 $margin")
        return OcrPostprocessing.join(recognizeBoxes(OcrImage(width, height, pixels), shrinkAfter = shrinkAfter))
    }

    private fun recognizeBoxes(image: OcrImage, shrinkAfter: Boolean): List<RecognizedText> {
        val boxes = detect(image, shrinkAfter = shrinkAfter)
        if (boxes.isEmpty()) return emptyList()
        return boxes.mapIndexedNotNull { index, box ->
            val lastBox = index == boxes.lastIndex
            val (text, score) = recognizeLine(image.crop(box), shrinkAfter = shrinkAfter && lastBox)
            if (text.isBlank()) null else RecognizedText(box, text, score)
        }
    }

    private fun detect(image: OcrImage, shrinkAfter: Boolean): List<TextBox> {
        val input = OcrPreprocessing.detection(image)
        val oversized = input.width.toLong() * input.height > OVERSIZED_DET_AREA
        return run(detection, input, shrink = shrinkAfter || oversized) { result ->
            val output = result[0] as OnnxTensor
            val shape = output.info.shape
            check(shape.size == 4 && shape[0] == 1L && shape[1] == 1L) { "检测模型输出维度不兼容" }
            OcrPostprocessing.boxes(output.floatBuffer.toFloatArray(), shape[3].toInt(), shape[2].toInt(), image.width, image.height)
        }
    }

    private fun recognizeLine(image: OcrImage, shrinkAfter: Boolean): Pair<String, Float> {
        val input = OcrPreprocessing.recognition(image)
        val oversized = input.width > OVERSIZED_REC_WIDTH
        return run(recognition, input, shrink = shrinkAfter || oversized) { result ->
            val indices = result.get("ctc_indices").orElseThrow() as OnnxTensor
            val confidence = result.get("ctc_confidence").orElseThrow() as OnnxTensor
            val shape = indices.info.shape
            check(shape.size == 2 && shape[0] == 1L && shape.contentEquals(confidence.info.shape)) { "识别模型输出维度不兼容" }
            val values = indices.longBuffer
            OcrPostprocessing.ctc(IntArray(values.remaining()) { Math.toIntExact(values.get()) }, confidence.floatBuffer.toFloatArray(), dictionary)
        }
    }

    private fun <T> run(session: OrtSession, input: TensorImage, shrink: Boolean, block: (OrtSession.Result) -> T): T {
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(input.values), longArrayOf(1, 3, input.height.toLong(), input.width.toLong())).use { tensor ->
            val options = if (shrink) shrinkOptions else noShrinkOptions
            session.run(mapOf(session.inputNames.single() to tensor), options).use { result -> return block(result) }
        }
    }

    override fun close() {
        try { shrinkOptions.close() } finally {
            try { noShrinkOptions.close() } finally {
                try { recognition.close() } finally { detection.close() }
            }
        }
    }

    private companion object {
        const val OVERSIZED_DET_AREA = 384L * 384L
        const val OVERSIZED_REC_WIDTH = 320
    }
}

/** ORT returns an owned heap copy; reuse its array instead of copying the full output again. */
internal fun FloatBuffer.toFloatArray(): FloatArray {
    if (hasArray() && arrayOffset() == 0 && position() == 0 && remaining() == array().size) return array()
    return FloatArray(remaining()).also { duplicate().get(it) }
}

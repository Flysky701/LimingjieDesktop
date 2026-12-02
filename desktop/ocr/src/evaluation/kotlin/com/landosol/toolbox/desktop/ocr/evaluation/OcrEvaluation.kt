package com.landosol.toolbox.desktop.ocr.evaluation

import com.landosol.toolbox.desktop.ocr.OnnxOcrEngine
import com.landosol.toolbox.desktop.shared.OcrPort
import com.landosol.toolbox.desktop.shared.readSeriesColumn
import com.landosol.toolbox.desktop.ocr.OcrEngineStatus
import com.landosol.toolbox.vision.PixelImage
import com.landosol.toolbox.gamedata.EventResource
import com.landosol.toolbox.labyrinth.LabyrinthExEncounterCatalog
import com.landosol.toolbox.labyrinth.vision.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.math.ceil
import kotlin.math.min

/** The evaluation source set can use core matchers independently of the production OCR engine. */
fun main(args: Array<String>) = runBlocking {
    val root = Path.of(args[0])
    val reports = Path.of(args[1]).also(Files::createDirectories)
    val manifest = Json.parseToJsonElement(Files.readString(root.resolve("desktop/ocr/evaluation/manifest.json"))).jsonObject
    val cases = manifest.getValue("samples").jsonArray
    val json = Json { ignoreUnknownKeys = true }
    val events = json.parseToJsonElement(Files.readString(root.resolve("desktop/core/src/main/resources/assets/resource-packs/cn-bilibili/events.placeholder.json")))
        .jsonObject.getValue("events").jsonArray.map { json.decodeFromJsonElement<EventResource>(it) }
    val eventMatcher = LabyrinthEventTextRecognizer(events)
    val engine = OnnxOcrEngine()
    val items = mutableListOf<JsonObject>()
    val selfTest: JsonObject
    val selfTestPassed: Boolean
    try {
        engine.warmUp()
        val loaded = withTimeout(60_000) { engine.status.first { it is OcrEngineStatus.Ready || it is OcrEngineStatus.Failed } }
        check(loaded is OcrEngineStatus.Ready) { "OCR initialization failed: $loaded" }
        val selfImage = ImageIO.read(root.resolve("desktop/ocr/src/main/resources/ocr/self-test.png").toFile())
        val selfExpected = Files.readString(root.resolve("desktop/ocr/src/main/resources/ocr/self-test.txt")).trim()
        val selfActual = recognize(engine, selfImage).first
        selfTestPassed = selfActual?.trim() == selfExpected
        selfTest = buildJsonObject {
            put("expected", selfExpected)
            put("actual", selfActual)
            put("passed", selfTestPassed)
        }
        for (element in cases) {
            val sample = element.jsonObject
            val image = ImageIO.read(root.resolve(sample.getValue("image").jsonPrimitive.content).toFile()) ?: error("Unreadable image: ${sample.getValue("image").jsonPrimitive.content}")
            val roi = sample.getValue("roi").jsonArray
            val rect = EntryPixelRect(roi[0].jsonPrimitive.int, roi[1].jsonPrimitive.int, roi[2].jsonPrimitive.int, roi[3].jsonPrimitive.int)
            check(rect.left >= 0 && rect.top >= 0 && rect.left + rect.width <= image.width && rect.top + rect.height <= image.height) { "ROI outside image: ${sample.getValue("id").jsonPrimitive.content}" }
            var crop = image.getSubimage(rect.left, rect.top, rect.width, rect.height)
            if (sample["tightenInk"]?.jsonPrimitive?.booleanOrNull == true) crop = tighten(crop)
            val scale = sample["scale"]?.jsonPrimitive?.intOrNull ?: 1
            if (scale > 1) crop = scaleNearest(crop, scale)
            val matcherName = sample.getValue("matcher").jsonPrimitive.content
            val (text, elapsed) = recognize(
                engine,
                crop,
                seriesColumn = matcherName == "series-visible",
                directLine = matcherName in setOf("shop-imprint", "ex"),
            )
            val parsed = if (text == null) null else when (matcherName) {
                "shop-imprint" -> LabyrinthShopItemText.roleImprintLabel(text)
                "series-title" -> internalDetail("isSeriesTitle", text).toString()
                "series-visible" -> (internalDetail("parseVisibleSeries", text) as Map<*, *>).entries.map { "${it.key}:${it.value}" }.sorted().joinToString(";")
                "node-stack" -> {
                    val resolver = LabyrinthNodeRelicStackResolver(submitTextRead = { _, callback -> callback(null) })
                    resolver.javaClass.methods.single { it.name.startsWith("parseStacks") }.invoke(resolver, text)?.toString()
                }
                "event" -> eventMatcher.recognize(text).let { if (it.trusted) it.event?.id else null }
                "ex" -> LabyrinthExEncounterCatalog.matchObservedName(text)?.id
                else -> error("Unknown matcher")
            }
            val expected = sample.getValue("expected").jsonPrimitive.content
            val reference = sample.getValue("referenceText").jsonPrimitive.content
            items += buildJsonObject {
                put("id", sample.getValue("id").jsonPrimitive.content)
                put("kind", sample.getValue("kind").jsonPrimitive.content)
                put("expected", expected)
                put("actual", parsed)
                put("passed", expected == parsed)
                put("text", text)
                put("referenceText", reference)
                put("characterErrors", distance(reference, text.orEmpty()))
                put("referenceCharacters", reference.length)
                put("durationMillis", elapsed)
            }
        }
    } finally { engine.close() }
    val timings = items.map { it.getValue("durationMillis").jsonPrimitive.double }.sorted()
    fun percentile(value: Double) = timings[(ceil(timings.size * value).toInt() - 1).coerceIn(0, timings.lastIndex)]
    val passed = items.count { it.getValue("passed").jsonPrimitive.boolean }
    val accuracy = passed.toDouble() / items.size
    val minimumSamples = manifest.getValue("minimumSamples").jsonPrimitive.int
    val minimumPerKind = manifest.getValue("minimumPerKind").jsonPrimitive.int
    var coverageComplete = items.size >= minimumSamples
    var accuracyPassed = accuracy >= 0.95
    val byKind = buildJsonObject {
        for (element in manifest.getValue("kinds").jsonArray) {
            val kind = element.jsonPrimitive.content
            val selected = items.filter { it.getValue("kind").jsonPrimitive.content == kind }
            val count = selected.size
            val kindAccuracy = selected.count { it.getValue("passed").jsonPrimitive.boolean }.toDouble() / count.coerceAtLeast(1)
            if (count < minimumPerKind) coverageComplete = false
            if (count > 0 && kindAccuracy < 0.85) accuracyPassed = false
            put(kind, buildJsonObject {
                put("samples", count)
                put("accuracy", kindAccuracy.takeIf { count > 0 })
                put("missingToMinimum", (minimumPerKind - count).coerceAtLeast(0))
            })
        }
    }
    val report = buildJsonObject {
        put("schemaVersion", 1)
        put("timestamp", java.time.Instant.now().toString())
        put("samples", items.size)
        put("accuracy", accuracy)
        put("accuracyThresholdPassed", accuracyPassed)
        put("coverageComplete", coverageComplete)
        put("status", if (!accuracyPassed) "FAILED_ACCURACY" else if (!coverageComplete) "INCOMPLETE_COVERAGE" else "PASSED")
        put("targetSamples", minimumSamples)
        put("byKind", byKind)
        put("p50Millis", percentile(0.5))
        put("p95Millis", percentile(0.95))
        val characterErrors = items.sumOf { it.getValue("characterErrors").jsonPrimitive.int }
        val referenceCharacters = items.sumOf { it.getValue("referenceCharacters").jsonPrimitive.int }
        put("characterErrorRate", characterErrors.toDouble() / referenceCharacters.coerceAtLeast(1))
        put("characterErrorRateDefinition", "Raw transcription edit distance including punctuation/whitespace; diagnostic only")
        put("selfTest", selfTest)
        put("results", JsonArray(items))
    }
    Files.writeString(reports.resolve("ocr-eval.json"), Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), report))
    Files.writeString(reports.resolve("ocr-eval-diff.tsv"), "id\tkind\tpassed\texpected\tactual\ttext\tdurationMillis\n" + items.joinToString("\n") {
        listOf("id", "kind", "passed", "expected", "actual", "text", "durationMillis")
            .joinToString("\t") { key ->
                val value = it.getValue(key).jsonPrimitive.content
                if (key == "text") value.replace("\n", "\\n").replace("\t", "\\t") else value
            }
    })
    println("OCR: ${passed}/${items.size}, p50=${percentile(.5)} ms, p95=${percentile(.95)} ms; coverageComplete=$coverageComplete; selfTest=$selfTestPassed")
    check(accuracyPassed) { "OCR accuracy below SPEC-20 threshold; see ${reports.resolve("ocr-eval.json")}" }
    check(selfTestPassed) { "Packaged real-image OCR self-test did not match its source transcription" }
}

private suspend fun recognize(
    engine: OnnxOcrEngine,
    image: BufferedImage,
    seriesColumn: Boolean = false,
    directLine: Boolean = false,
): Pair<String?, Double> {
    val start = System.nanoTime()
    val pixels = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
    val text = if (seriesColumn) {
        val port = object : OcrPort {
            override fun submit(width: Int, height: Int, pixels: IntArray, onResult: (String?) -> Unit) =
                engine.submit(width, height, pixels, com.landosol.toolbox.desktop.ocr.OcrMode.AUTO_DETECT, onResult)
            override fun submitDirectLine(width: Int, height: Int, pixels: IntArray, onResult: (String?) -> Unit) =
                engine.submit(width, height, pixels, com.landosol.toolbox.desktop.ocr.OcrMode.SINGLE_LINE_DIRECT, onResult)
        }
        withTimeout(30_000) { readSeriesColumn(PixelImage(image.width, image.height, pixels), port) }
    } else {
        val pending = CompletableFuture<String?>()
        val mode = if (directLine) com.landosol.toolbox.desktop.ocr.OcrMode.SINGLE_LINE_DIRECT
        else com.landosol.toolbox.desktop.ocr.OcrMode.AUTO_DETECT
        engine.submit(image.width, image.height, pixels, mode) { pending.complete(it) }
        pending.get(30, TimeUnit.SECONDS)
    }
    return text to (System.nanoTime() - start) / 1_000_000.0
}

/** Evaluation also exercises the internal core matchers used for live observations. */
private fun internalDetail(name: String, text: String): Any {
    val type = Class.forName("com.landosol.toolbox.labyrinth.vision.LabyrinthRelicDetailText")
    return type.getMethod(name, String::class.java).invoke(type.getField("INSTANCE").get(null), text)
}
private fun tighten(image: BufferedImage): BufferedImage {
    val type = Class.forName("com.landosol.toolbox.labyrinth.vision.LabyrinthOcrInkBoundsKt")
    val pixels = PixelImage(image.width, image.height, image.getRGB(0, 0, image.width, image.height, null, 0, image.width))
    val bounds = type.getMethod("labyrinthOcrInkBounds", PixelImage::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        .invoke(null, pixels, 150, 24, 2, 6) as? EntryPixelRect ?: return image
    return image.getSubimage(bounds.left, bounds.top, bounds.width, bounds.height)
}
private fun scaleNearest(image: BufferedImage, scale: Int) = BufferedImage(image.width * scale, image.height * scale, BufferedImage.TYPE_INT_ARGB).apply {
    createGraphics().let { graphics ->
        try { graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR); graphics.drawImage(image, 0, 0, width, height, null) }
        finally { graphics.dispose() }
    }
}
private fun distance(expected: String, actual: String): Int {
    var previous = IntArray(actual.length + 1) { it }
    for (i in expected.indices) {
        val next = IntArray(actual.length + 1); next[0] = i + 1
        for (j in actual.indices) next[j + 1] = min(min(previous[j + 1] + 1, next[j] + 1), previous[j] + if (expected[i] == actual[j]) 0 else 1)
        previous = next
    }
    return previous.last()
}

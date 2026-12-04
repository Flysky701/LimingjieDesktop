package com.landosol.toolbox.desktop.app.strategy

import ai.onnxruntime.*
import com.landosol.toolbox.desktop.ocr.DesktopOrtEnvironment
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleQuestCatalogMeta
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValue
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueContext
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

internal const val BATTLE_BUNDLE_FORMAT_V1 = "limingjie_twotower_onnx_v1"
internal const val BATTLE_BUNDLE_FORMAT_V2 = "limingjie_twotower_onnx_v2"
internal val SUPPORTED_BATTLE_BUNDLE_FORMATS = setOf(BATTLE_BUNDLE_FORMAT_V1, BATTLE_BUNDLE_FORMAT_V2)

internal fun modelPath(key: String): String? =
    sequenceOf(System.getProperty(key), System.getenv(key), System.getenv(key.uppercase().replace('.', '_')))
        .firstOrNull { !it.isNullOrBlank() }

internal data class BucketCalibrationParams(val temperature: Double, val bias: Double) {
    init {
        require(temperature.isFinite() && temperature > 0.0 && bias.isFinite()) { "Invalid bucket calibration parameters" }
    }
}

internal data class BucketCalibration(
    val global: BucketCalibrationParams,
    val buckets: Map<String, BucketCalibrationParams>,
) {
    fun apply(value: BattleValue, bucket: String?): BattleValue {
        val params = bucket?.let(buckets::get) ?: global
        val tiny = java.lang.Float.MIN_NORMAL.toDouble()
        val other = value.pTimeout + value.pWipe
        val logOdds = ln(maxOf(value.pWin, tiny)) - ln(maxOf(other, tiny))
        val z = logOdds / params.temperature + params.bias
        val win = if (z >= 0.0) {
            1.0 / (1.0 + exp(-z))
        } else {
            val ez = exp(z)
            ez / (1.0 + ez)
        }
        val loss = 1.0 - win
        val timeoutShare = if (other > 0.0) (value.pTimeout / other).coerceIn(0.0, 1.0) else 0.5
        val timeout = loss * timeoutShare
        val wipe = loss * (1.0 - timeoutShare)
        return value.copy(pWin = win, pTimeout = timeout, pWipe = wipe)
    }

    companion object {
        fun parse(node: JsonObject?): BucketCalibration? {
            if (node == null) return null
            fun parseParams(obj: JsonObject) = BucketCalibrationParams(
                obj.getValue("temperature").jsonPrimitive.double,
                obj.getValue("bias").jsonPrimitive.double,
            )
            val global = parseParams(node.getValue("global").jsonObject)
            val buckets = node["buckets"]?.jsonObject?.entries?.associate { (key, value) ->
                key to parseParams(value.jsonObject)
            }.orEmpty()
            return BucketCalibration(global, buckets)
        }
    }
}

internal data class EncodedBattleContext(
    val contextFeatures: ContextFeatures,
    val rosterCtx: FloatArray,
    val contextSummary: FloatArray,
    val unitAffinities: Map<Int, Double>,
    val dModel: Int,
    val envTokens: FloatArray? = null,
    val envMask: ByteArray? = null,
    val envSlots: Int = 0,
    val stateValue: Double? = null,
)

internal class BattleOnnxBundle private constructor(
    val format: String,
    val features: BattleFeaturizer,
    private val dModel: Int,
    private val envSlots: Int,
    private val bucketCalibration: BucketCalibration?,
    private val towerA: OrtSession,
    private val towerB: OrtSession,
    private val noShrinkOptions: OrtSession.RunOptions,
    private val shrinkOptions: OrtSession.RunOptions,
) : AutoCloseable {
    val towerAOutputs: Set<String> get() = towerA.outputNames
    private var lastContextShrinkAt: Long? = null
    private var lastScoreShrinkAt: Long? = null

    companion object {
        private val environment get() = DesktopOrtEnvironment.instance
        private val shrinkIntervalNanos = TimeUnit.SECONDS.toNanos(30)

        fun catalogPath(directory: Path): Path {
            modelPath("limingjie.nn.catalog")?.let { return Path.of(it) }
            return listOf(directory.resolve("catalog.json"), directory.resolve("feature_pack.json"),
                directory.toAbsolutePath().resolveSibling("feature_pack.json")).firstOrNull { Files.isRegularFile(it) }
                ?: error("缺少 feature_pack.json 或 catalog.json，可设置 limingjie.nn.catalog")
        }

        fun load(directory: Path, catalogPath: Path = catalogPath(directory)): BattleOnnxBundle =
            load(directory, catalogPath, directory.resolve("manifest.json").readObject())

        fun load(directory: Path, catalogPath: Path, manifest: JsonObject): BattleOnnxBundle {
            val format = manifest.string("format")
            require(format in SUPPORTED_BATTLE_BUNDLE_FORMATS) { "Unsupported battle bundle format: $format" }
            require(manifest.strings("outcome_names") == listOf("win", "timeout", "wipe")) { "Unexpected outcome classes" }
            val files = manifest.getValue("files").jsonObject
            fun verified(name: String): ByteArray = Files.readAllBytes(directory.resolve(name)).also {
                require(sha256(it) == files.string(name)) { "$name SHA-256 mismatch" }
            }
            verified("golden_io.json")
            val catalog = BattleFeatureCatalog.load(catalogPath, manifest.string("catalog_sha256"))
            val dims = manifest.getValue("dimensions").jsonObject
            val sizes = mapOf("num_units" to catalog.units.size + 1, "num_enemies" to catalog.enemies.size + 1,
                "num_quests" to catalog.quests.size + 1, "num_relics" to catalog.relics.size + 1,
                "team_slots" to 5, "enemy_slots" to 5, "num_outcome_classes" to 3, "team_pos_channels" to 3,
                "unit_feat_dim" to BattleFeatureCatalog.UNIT_FEATURES, "enemy_feat_dim" to BattleFeatureCatalog.ENEMY_FEATURES,
                "global_feat_dim" to BattleFeatureCatalog.GLOBAL_FEATURES, "team_synergy_dim" to BattleFeatureCatalog.SYNERGY_FEATURES)
            sizes.forEach { (key, size) -> require(dims.int(key) == size) { "Unexpected dimension $key" } }
            val features = BattleFeaturizer(catalog, dims.int("roster_max_len"), dims.int("relic_max_len"))
            val dModel = dims.int("d_model")
            require(dModel > 0) { "Unexpected dimension d_model" }
            val bucketCalibration = BucketCalibration.parse(manifest.getValue("tower_b").jsonObject["bucket_calibration"]?.jsonObject)
            fun openTower(key: String, options: OrtSession.SessionOptions): OrtSession {
                val spec = manifest.getValue(key).jsonObject
                val name = "$key.onnx"
                require(spec.string("file") == name && spec.string("sha256") == files.string(name)) { "$key metadata mismatch" }
                val session = environment.createSession(verified(name), options)
                try {
                    require(session.inputNames.toList() == spec.strings("input_names") &&
                        session.outputNames.toList() == spec.strings("output_names")) { "$key signature mismatch" }
                    return session
                } catch (error: Throwable) {
                    session.close()
                    throw error
                }
            }
            OrtSession.SessionOptions().use { options ->
                options.setMemoryPatternOptimization(false)
                options.setIntraOpNumThreads(1)
                options.setInterOpNumThreads(1)
                options.addConfigEntry("session.intra_op.allow_spinning", "0")
                options.addConfigEntry("session.inter_op.allow_spinning", "0")
                val a = openTower("tower_a", options)
                val opened = mutableListOf<AutoCloseable>(a)
                try {
                    val b = openTower("tower_b", options).also { opened.add(it) }
                    val hasEnvTokensA = "env_tokens" in a.outputNames
                    val hasEnvMaskA = "env_mask" in a.outputNames
                    val hasEnvTokensB = "env_tokens" in b.inputNames
                    val hasEnvMaskB = "env_mask" in b.inputNames
                    val usesCrossRerank = hasEnvTokensA || hasEnvMaskA || hasEnvTokensB || hasEnvMaskB
                    val envSlots = if (usesCrossRerank) {
                        require(format == BATTLE_BUNDLE_FORMAT_V2) { "Cross-rerank tensors require $BATTLE_BUNDLE_FORMAT_V2" }
                        require(hasEnvTokensA && hasEnvMaskA && hasEnvTokensB && hasEnvMaskB) { "Incomplete cross-rerank signature" }
                        dims.int("env_slots").also { require(it == 5 + features.relicLength) { "Unexpected dimension env_slots" } }
                    } else 0
                    if ("state_value" in a.outputNames) {
                        require(format == BATTLE_BUNDLE_FORMAT_V2) { "state_value output requires $BATTLE_BUNDLE_FORMAT_V2" }
                    }
                    val noShrink = OrtSession.RunOptions().also { opened.add(it) }
                    val shrink = OrtSession.RunOptions().also { opened.add(it) }
                    shrink.addRunConfigEntry("memory.enable_memory_arena_shrinkage", "cpu:0")
                    return BattleOnnxBundle(format, features, dModel, envSlots, bucketCalibration, a, b, noShrink, shrink)
                } catch (error: Throwable) {
                    for (resource in opened.asReversed()) {
                        try {
                            resource.close()
                        } catch (closing: Throwable) {
                            if (closing !== error) error.addSuppressed(closing)
                        }
                    }
                    throw error
                }
            }
        }
    }

    /** Both native results and all inputs live through consume, including A's borrowed B inputs. */
    fun <T> run(
        rows: List<Map<String, BattleFeature>>,
        shrinkAfter: Boolean = false,
        consume: (OrtSession.Result, OrtSession.Result) -> T,
    ): T {
        require(rows.isNotEmpty())
        val names = towerA.inputNames + towerB.inputNames - towerA.outputNames
        return withInputs(names, { name -> tensor(rows.map { it.getValue(name) }) }) { inputs ->
            towerA.run(towerA.inputNames.associateWith(inputs::getValue), noShrinkOptions).use { a ->
                val feed = towerB.inputNames.associateWith { name -> inputs[name] ?: a.get(name).get() as OnnxTensor }
                towerB.run(feed, if (shrinkAfter) shrinkOptions else noShrinkOptions).use { b -> consume(a, b) }
            }
        }
    }

    fun encodeContext(context: BattleValueContext): EncodedBattleContext {
        val contextFeatures = features.contextRow(context)
        return withInputs(towerA.inputNames, { name -> tensor(listOf(contextFeatures.inputs.getValue(name))) }) { inputs ->
            val options = if (canShrink(lastContextShrinkAt)) shrinkOptions else noShrinkOptions
            towerA.run(inputs, options).use { result ->
                if (options === shrinkOptions) lastContextShrinkAt = System.nanoTime()
                val roster = result.floatOutput("roster_ctx", 1, features.rosterLength, dModel).copyValues()
                val summary = result.floatOutput("context_summary", 1, dModel).copyValues()
                val affinity = result.floatOutput("unit_affinity", 1, features.rosterLength)
                val affinities = contextFeatures.rosterPosByUnitId.mapValues { (_, index) ->
                    affinity.get(index).toDouble().also { require(it.isFinite()) { "Invalid unit affinity" } }
                }
                val envTokens = if ("env_tokens" in towerA.outputNames) {
                    result.floatOutput("env_tokens", 1, envSlots, dModel).copyValues()
                } else null
                val envMask = if ("env_mask" in towerA.outputNames) {
                    result.boolOutput("env_mask", 1, envSlots).copyValues()
                } else null
                val stateValue = if ("state_value" in towerA.outputNames) {
                    result.floatOutput("state_value", 1, 1).get().toDouble().also {
                        require(it.isFinite() && it in 0.0..1.0) { "Invalid state_value" }
                    }
                } else null
                EncodedBattleContext(contextFeatures, roster, summary, affinities, dModel, envTokens, envMask, envSlots, stateValue)
            }
        }
    }

    fun calibrate(value: BattleValue, questId: Int): BattleValue =
        bucketCalibration?.apply(value, questCatalogMeta(questId)?.bucket) ?: value

    fun scoreTeams(
        encoded: EncodedBattleContext,
        context: BattleValueContext,
        candidates: List<List<Int>>,
        batchSize: Int = 64,
    ): List<BattleValue> {
        val batches = candidates.chunked(batchSize)
        return batches.flatMapIndexed { batchIndex, teams ->
            // Shrink at the tail of the scoring call and rate-limit across calls.
            val shrink = batchIndex == batches.lastIndex && canShrink(lastScoreShrinkAt)
            val rows = teams.map { features.teamRow(encoded.contextFeatures, it) }
            val fastRows = rows.filterNotNull()
            val scores = if (fastRows.isEmpty()) emptyList() else scoreBatch(encoded, fastRows, shrink)
            val fastScores = scores.iterator()
            teams.mapIndexed { index, team ->
                val raw = if (rows[index] != null) fastScores.next() else {
                    val shrinkFallback = shrink && fastRows.isEmpty() && index == teams.lastIndex
                    predict(listOf(features.row(context, team)), shrinkAfter = shrinkFallback).single()
                }
                calibrate(raw, context.questId)
            }.also { if (shrink) lastScoreShrinkAt = System.nanoTime() }
        }
    }

    private fun canShrink(lastAt: Long?): Boolean =
        lastAt == null || System.nanoTime() - lastAt >= shrinkIntervalNanos

    private fun scoreBatch(
        encoded: EncodedBattleContext,
        rows: List<Map<String, BattleFeature>>,
        shrinkAfter: Boolean,
    ): List<BattleValue> =
        withInputs(towerB.inputNames, { name ->
            when (name) {
                "roster_ctx" -> repeatTensor(encoded.rosterCtx, rows.size, features.rosterLength, encoded.dModel)
                "context_summary" -> repeatTensor(encoded.contextSummary, rows.size, encoded.dModel)
                "env_tokens" -> repeatTensor(requireNotNull(encoded.envTokens), rows.size, encoded.envSlots, encoded.dModel)
                "env_mask" -> repeatBoolTensor(requireNotNull(encoded.envMask), rows.size, encoded.envSlots)
                else -> tensor(rows.map { it.getValue(name) })
            }
        }) { inputs ->
            towerB.run(inputs, if (shrinkAfter) shrinkOptions else noShrinkOptions).use { readPredictions(it, rows.size) }
        }

    private inline fun <T> withInputs(
        names: Iterable<String>,
        create: (String) -> OnnxTensor,
        consume: (Map<String, OnnxTensor>) -> T,
    ): T {
        val inputs = mutableMapOf<String, OnnxTensor>()
        try {
            for (name in names) inputs[name] = create(name)
            return consume(inputs)
        } finally {
            inputs.values.forEach(OnnxTensor::close)
        }
    }

    private fun repeatTensor(values: FloatArray, batchSize: Int, vararg rowShape: Int): OnnxTensor {
        val buffer = FloatBuffer.allocate(Math.multiplyExact(batchSize, values.size))
        repeat(batchSize) { buffer.put(values) }
        val shape = (listOf(batchSize) + rowShape.toList()).map(Int::toLong).toLongArray()
        return OnnxTensor.createTensor(environment, buffer.flip(), shape)
    }

    private fun repeatBoolTensor(values: ByteArray, batchSize: Int, vararg rowShape: Int): OnnxTensor {
        val buffer = ByteBuffer.allocate(Math.multiplyExact(batchSize, values.size))
        repeat(batchSize) { buffer.put(values) }
        val shape = (listOf(batchSize) + rowShape.toList()).map(Int::toLong).toLongArray()
        return OnnxTensor.createTensor(environment, buffer.flip(), shape, OnnxJavaType.BOOL)
    }

    private fun tensor(rows: List<BattleFeature>): OnnxTensor {
        val first = rows.first()
        val shape = (listOf(rows.size) + first.shape).map(Int::toLong).toLongArray()
        val size = Math.multiplyExact(rows.size, first.values.size)
        return when (first.type) {
            OnnxJavaType.INT64 -> {
                val buffer = LongBuffer.allocate(size)
                rows.forEach { row -> row.values.forEach { buffer.put(it.toLong()) } }
                OnnxTensor.createTensor(environment, buffer.flip(), shape)
            }
            OnnxJavaType.BOOL -> {
                val buffer = ByteBuffer.allocate(size)
                rows.forEach { row -> row.values.forEach { buffer.put(it.toInt().toByte()) } }
                OnnxTensor.createTensor(environment, buffer.flip(), shape, OnnxJavaType.BOOL)
            }
            OnnxJavaType.FLOAT -> {
                val buffer = FloatBuffer.allocate(size)
                rows.forEach { row -> row.values.forEach { buffer.put(it.toFloat()) } }
                OnnxTensor.createTensor(environment, buffer.flip(), shape)
            }
            else -> error("Unsupported battle feature type")
        }
    }

    private fun OrtSession.Result.floatOutput(name: String, vararg shape: Int): FloatBuffer {
        val tensor = get(name).get() as OnnxTensor
        require(tensor.info.type == OnnxJavaType.FLOAT &&
            tensor.info.shape.contentEquals(shape.map(Int::toLong).toLongArray())) { "Invalid $name output" }
        return tensor.floatBuffer
    }

    private fun OrtSession.Result.boolOutput(name: String, vararg shape: Int): ByteBuffer {
        val tensor = get(name).get() as OnnxTensor
        require(tensor.info.type == OnnxJavaType.BOOL &&
            tensor.info.shape.contentEquals(shape.map(Int::toLong).toLongArray())) { "Invalid $name output" }
        return tensor.byteBuffer
    }

    private fun FloatBuffer.copyValues(): FloatArray = FloatArray(remaining()).also { get(it) }
    private fun ByteBuffer.copyValues(): ByteArray = ByteArray(remaining()).also { get(it) }

    fun predict(rows: List<Map<String, BattleFeature>>, shrinkAfter: Boolean = false): List<BattleValue> =
        if (rows.isEmpty()) emptyList() else run(rows, shrinkAfter) { _, b -> readPredictions(b, rows.size) }

    private fun readPredictions(result: OrtSession.Result, batchSize: Int): List<BattleValue> {
        val probs = result.floatOutput("outcome_probs", batchSize, 3)
        val damage = result.floatOutput("damage_mean", batchSize, 1)
        val spread = result.floatOutput("damage_std", batchSize, 1)
        val time = result.floatOutput("win_rem_time", batchSize, 1)
        return List(batchSize) {
            val win = probs.get().toDouble()
            val timeout = probs.get().toDouble()
            val wipe = probs.get().toDouble()
            val mean = damage.get().toDouble()
            val std = spread.get().toDouble()
            val remaining = time.get().toDouble()
            require(listOf(win, timeout, wipe, mean, remaining).all { it in 0.0..1.0 } &&
                abs(win + timeout + wipe - 1) < 1e-4 && std.isFinite() && std > 0) { "Invalid battle predictions" }
            BattleValue(win, timeout, wipe, mean, ln(std), remaining)
        }
    }

    fun questCatalogMeta(questId: Int): BattleQuestCatalogMeta? = features.catalog.questMeta[questId]

    override fun close() {
        try { shrinkOptions.close() } finally {
            try { noShrinkOptions.close() } finally {
                try { towerB.close() } finally { towerA.close() }
            }
        }
    }
}

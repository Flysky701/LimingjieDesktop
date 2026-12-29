package com.landosol.toolbox.desktop.app.strategy

import ai.onnxruntime.*
import com.landosol.toolbox.desktop.ocr.DesktopOrtEnvironment
import com.landosol.toolbox.labyrinth.kernel.planning.BattleExam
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
internal const val BATTLE_BUNDLE_FORMAT_V3 = "limingjie_twotower_onnx_v3"
internal val SUPPORTED_BATTLE_BUNDLE_FORMATS = setOf(BATTLE_BUNDLE_FORMAT_V1, BATTLE_BUNDLE_FORMAT_V2, BATTLE_BUNDLE_FORMAT_V3)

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
    val dTeam: Int,
    val envTokens: FloatArray? = null,
    val envMask: ByteArray? = null,
    val envSlots: Int = 0,
    val stateValue: Double? = null,
    val unitSpeedAffinities: Map<Int, Double>? = null,
    val stateValueRemTime: Double? = null,
)

internal class BattleOnnxBundle private constructor(
    val format: String,
    val features: BattleFeaturizer,
    private val dTeam: Int,
    private val envSlots: Int,
    private val numNormalClusters: Int,
    private val bucketCalibration: BucketCalibration?,
    private val towerA: OrtSession,
    private val towerB: OrtSession,
    private val noShrinkOptions: OrtSession.RunOptions,
    private val shrinkOptions: OrtSession.RunOptions,
) : AutoCloseable {
    val supportsUnknownNormal: Boolean get() = format == BATTLE_BUNDLE_FORMAT_V3 && features.catalog.schemaVersion == 2
    val towerAOutputs: Set<String> get() = towerA.outputNames
    private var lastContextShrinkAt: Long? = null
    private var lastScoreShrinkAt: Long? = null
    private val batchScratchLock = Any()
    private var batchRosterCtx: FloatArray = FloatArray(0)
    private var batchSummary: FloatArray = FloatArray(0)
    private var batchEnvTokens: FloatArray = FloatArray(0)
    private var batchEnvMask: ByteArray = ByteArray(0)
    private var batchTeamRosterPos: LongArray = LongArray(0)
    private var batchTeamSlotMask: ByteArray = ByteArray(0)
    private var batchTeamPosMatrix: FloatArray = FloatArray(0)
    private var batchTeamSynergy: FloatArray = FloatArray(0)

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
            val v3 = format == BATTLE_BUNDLE_FORMAT_V3
            val v1 = format == BATTLE_BUNDLE_FORMAT_V1
            val catalogVersion = if (v3) dims.int("catalog_schema_version") else dims["catalog_schema_version"]?.jsonPrimitive?.int ?: 1
            require(catalogVersion == (if (v3) 2 else 1) && catalogVersion == catalog.schemaVersion) {
                "Unexpected dimension catalog_schema_version"
            }
            val relicFeatDim = if (v3) dims.int("relic_feat_dim") else dims["relic_feat_dim"]?.jsonPrimitive?.int ?: 0
            require(relicFeatDim == catalog.relicFeatureNames.size) { "Unexpected dimension relic_feat_dim" }
            val sizes = mapOf("num_units" to catalog.units.size + 1, "num_enemies" to catalog.enemies.size + 1,
                "num_quests" to catalog.quests.size + 1, "num_relics" to catalog.relics.size + 1,
                "team_slots" to 5, "enemy_slots" to 5, "num_outcome_classes" to 3, "team_pos_channels" to 3,
                "unit_feat_dim" to catalog.unitFeatureNames.size, "enemy_feat_dim" to catalog.enemyFeatureNames.size,
                "global_feat_dim" to BattleFeatureCatalog.GLOBAL_FEATURES, "team_synergy_dim" to BattleFeatureCatalog.SYNERGY_FEATURES)
            sizes.forEach { (key, size) -> require(dims.int(key) == size) { "Unexpected dimension $key" } }
            fun positive(key: String) = dims.int(key).also { require(it > 0) { "Invalid dimension $key" } }
            val config = manifest["config"]?.jsonObject
            fun modelDimension(key: String, inheritedKey: String? = null): Int {
                val dimension = positive(key)
                val configured = config?.get(key)?.jsonPrimitive?.int?.let {
                    if (it == 0 && inheritedKey != null) config.int(inheritedKey) else it
                }
                require(configured == null || configured == dimension) { "$key differs between dimensions and config" }
                return dimension
            }
            val relicLength = dims.int("relic_max_len")
            require(!v3 || relicLength > 0) { "Unexpected dimension relic_max_len" }
            val features = BattleFeaturizer(catalog, positive("roster_max_len"), relicLength, relicFeatDim)
            val dModel = modelDimension("d_model")
            require(dModel % modelDimension("n_heads") == 0) { "Unexpected dimension n_heads" }
            require(positive("max_areas") >= catalog.maxArea && positive("max_difficulties") >= catalog.maxDifficulty) {
                "Catalog area or difficulty exceeds model capacity"
            }
            if (!v1) modelDimension("n_relic_queries")
            val dTeam = if (v3) modelDimension("d_team", "d_model") else dModel
            if (v3) require(dTeam % modelDimension("n_team_heads", "n_heads") == 0) {
                "Unexpected dimension n_team_heads"
            }
            val numNormalClusters = if (v3) positive("num_normal_clusters") else 0
            val hasCrossRerank = v3 || (!v1 && "env_slots" in dims)
            val envSlots = if (hasCrossRerank) positive("env_slots") else 0
            require(!hasCrossRerank || envSlots == 5 + features.relicLength) { "Unexpected dimension env_slots" }
            val hasStateValue = v3 || (!v1 && "state_value" in manifest.getValue("tower_a").jsonObject.strings("output_names"))

            val aInputs = buildMap {
                for (name in listOf("quest_idx", "area_idx", "difficulty_idx")) put(name, battleTensor(OnnxJavaType.INT64))
                put("enemy_ids", battleTensor(OnnxJavaType.INT64, 5))
                put("enemy_mask", battleTensor(OnnxJavaType.BOOL, 5))
                put("roster_unit_ids", battleTensor(OnnxJavaType.INT64, features.rosterLength))
                put("roster_mask", battleTensor(OnnxJavaType.BOOL, features.rosterLength))
                put("relic_ids", battleTensor(OnnxJavaType.INT64, features.relicLength))
                put("relic_mask", battleTensor(OnnxJavaType.BOOL, features.relicLength))
                put("enemy_feats", battleTensor(OnnxJavaType.FLOAT, 5, catalog.enemyFeatureNames.size, optional = v1))
                put("roster_unit_feats", battleTensor(OnnxJavaType.FLOAT, features.rosterLength, catalog.unitFeatureNames.size,
                    optional = v1))
                put("global_feats", battleTensor(OnnxJavaType.FLOAT, BattleFeatureCatalog.GLOBAL_FEATURES, optional = v1))
                if (v3) put("relic_feats", battleTensor(OnnxJavaType.FLOAT, features.relicLength, relicFeatDim))
            }
            val roster = battleTensor(OnnxJavaType.FLOAT, features.rosterLength, dTeam)
            val summary = battleTensor(OnnxJavaType.FLOAT, dTeam)
            val envMask = battleTensor(OnnxJavaType.BOOL, envSlots)
            val aOutputs = buildMap {
                put("roster_ctx", roster)
                put("unit_affinity", battleTensor(OnnxJavaType.FLOAT, features.rosterLength))
                put("context_summary", summary)
                if (hasCrossRerank) {
                    put("env_tokens", battleTensor(OnnxJavaType.FLOAT, envSlots, dTeam, allowDynamicSlots = true))
                    put("env_mask", envMask.copy(allowDynamicSlots = true))
                }
                if (hasStateValue) put("state_value", battleTensor(OnnxJavaType.FLOAT, 1))
                if (v3) {
                    put("unit_affinity_speed", battleTensor(OnnxJavaType.FLOAT, features.rosterLength))
                    put("state_value_rem_time", battleTensor(OnnxJavaType.FLOAT, 1))
                }
            }
            val bInputs = buildMap {
                put("roster_ctx", roster)
                put("context_summary", summary)
                put("team_roster_pos", battleTensor(OnnxJavaType.INT64, 5))
                put("team_slot_mask", battleTensor(OnnxJavaType.BOOL, 5))
                put("team_pos_matrix", battleTensor(OnnxJavaType.FLOAT, 5, 5, 3, optional = v1))
                put("team_synergy", battleTensor(OnnxJavaType.FLOAT, BattleFeatureCatalog.SYNERGY_FEATURES, optional = v1))
                if (hasCrossRerank) {
                    put("env_tokens", battleTensor(OnnxJavaType.FLOAT, envSlots, dTeam))
                    put("env_mask", envMask)
                }
            }
            val bOutputs = buildMap {
                put("outcome_probs", battleTensor(OnnxJavaType.FLOAT, 3))
                for (name in listOf("damage_mean", "damage_std", "win_rem_time")) put(name, battleTensor(OnnxJavaType.FLOAT, 1))
                if (v3) {
                    put("win_rem_time_std", battleTensor(OnnxJavaType.FLOAT, 1))
                    put("cluster_win_probs", battleTensor(OnnxJavaType.FLOAT, numNormalClusters))
                    put("p_win_epistemic_std", battleTensor(OnnxJavaType.FLOAT, 1))
                }
            }
            val bucketCalibration = BucketCalibration.parse(manifest.getValue("tower_b").jsonObject["bucket_calibration"]?.jsonObject)
            fun openTower(key: String, options: OrtSession.SessionOptions,
                inputs: Map<String, BattleTensorSpec>, outputs: Map<String, BattleTensorSpec>): OrtSession {
                val spec = manifest.getValue(key).jsonObject
                val name = "$key.onnx"
                require(spec.string("file") == name && spec.string("sha256") == files.string(name)) { "$key metadata mismatch" }
                val session = environment.createSession(verified(name), options)
                try {
                    validateTensors("$key inputs", spec, "input", session.inputInfo, inputs)
                    validateTensors("$key outputs", spec, "output", session.outputInfo, outputs)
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
                options.addConfigEntry("session.set_denormal_as_zero", "1")
                val a = openTower("tower_a", options, aInputs, aOutputs)
                val opened = mutableListOf<AutoCloseable>(a)
                try {
                    val b = openTower("tower_b", options, bInputs, bOutputs).also { opened.add(it) }
                    val noShrink = OrtSession.RunOptions().also { opened.add(it) }
                    val shrink = OrtSession.RunOptions().also { opened.add(it) }
                    shrink.addRunConfigEntry("memory.enable_memory_arena_shrinkage", "cpu:0")
                    return BattleOnnxBundle(format, features, dTeam, envSlots, numNormalClusters, bucketCalibration, a, b, noShrink, shrink)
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

        private data class BattleTensorSpec(
            val type: OnnxJavaType,
            val shape: List<Int>,
            val optional: Boolean,
            val allowDynamicSlots: Boolean,
        ) {
            fun matchesShape(actual: List<Int>): Boolean = actual.size == shape.size && actual.indices.all { axis ->
                actual[axis] == shape[axis] || (allowDynamicSlots && axis == 1 && actual[axis] == -1)
            }
        }

        private fun battleTensor(
            type: OnnxJavaType, vararg rowShape: Int, optional: Boolean = false, allowDynamicSlots: Boolean = false,
        ) = BattleTensorSpec(type, listOf(-1) + rowShape.toList(), optional, allowDynamicSlots)

        private fun validateTensors(
            label: String, manifest: JsonObject, kind: String,
            actual: Map<String, NodeInfo>, expected: Map<String, BattleTensorSpec>,
        ) {
            val declared = manifest.getValue("${kind}s").jsonArray.map { it.jsonObject }
            val names = manifest.strings("${kind}_names")
            require(names == actual.keys.toList() && names == declared.map { it.string("name") } &&
                names.all(expected::containsKey) && expected.all { (name, contract) -> contract.optional || name in actual }
            ) { "$label signature mismatch" }
            for (tensor in declared) {
                val name = tensor.string("name")
                val contract = expected.getValue(name)
                val node = actual.getValue(name).info as? TensorInfo
                val dtype = "tensor(${contract.type.name.lowercase()})"
                val shape = tensor.getValue("shape").jsonArray.map { axis ->
                    if (axis.jsonPrimitive.isString) -1 else axis.jsonPrimitive.int
                }
                require(tensor.string("dtype") == dtype && contract.matchesShape(shape) &&
                    node?.type == contract.type && node.shape.toList() == shape.map(Int::toLong)) {
                    "$label/$name shape or type mismatch"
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
                val roster = result.floatOutput("roster_ctx", 1, features.rosterLength, dTeam).copyValues()
                val summary = result.floatOutput("context_summary", 1, dTeam).copyValues()
                val affinity = result.floatOutput("unit_affinity", 1, features.rosterLength)
                val affinities = contextFeatures.rosterPosByUnitId.mapValues { (_, index) ->
                    affinity.get(index).toDouble().also { require(it.isFinite()) { "Invalid unit affinity" } }
                }
                val envTokens = if ("env_tokens" in towerA.outputNames) {
                    result.floatOutput("env_tokens", 1, envSlots, dTeam).copyValues()
                } else null
                val envMask = if ("env_mask" in towerA.outputNames) {
                    result.boolOutput("env_mask", 1, envSlots).copyValues()
                } else null
                fun probability(name: String) = if (name in towerA.outputNames) {
                    result.floatOutput(name, 1, 1).get().toDouble().also { require(it in 0.0..1.0) { "Invalid $name" } }
                } else null
                val speedAffinities = if (format == BATTLE_BUNDLE_FORMAT_V3) {
                    // Speed affinities are signed logits, including the values at padded roster positions.
                    val speed = result.floatOutput("unit_affinity_speed", 1, features.rosterLength).copyValues()
                    require(speed.all(Float::isFinite)) { "Invalid unit_affinity_speed" }
                    contextFeatures.rosterPosByUnitId.mapValues { (_, index) -> speed[index].toDouble() }
                } else null
                EncodedBattleContext(contextFeatures, roster, summary, affinities, dTeam, envTokens, envMask, envSlots,
                    probability("state_value"), speedAffinities, probability("state_value_rem_time"))
            }
        }
    }

    fun calibrate(value: BattleValue, questId: Int): BattleValue {
        val calibration = bucketCalibration ?: return value
        val bucket = questCatalogMeta(questId)?.bucket ?: "unknown_normal".takeIf {
            questId == BattleExam.UNRECOGNIZED_QUEST && questId !in features.catalog.quests
        }
        return calibration.apply(value, bucket)
    }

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
            val isFast = BooleanArray(teams.size)
            val fastTeams = ArrayList<List<Int>>(teams.size)
            for (i in teams.indices) {
                val team = teams[i]
                if (features.canScoreFast(encoded.contextFeatures, team)) {
                    isFast[i] = true
                    fastTeams += team
                }
            }
            val fastScores = if (fastTeams.isEmpty()) emptyList() else scoreBatchFast(encoded, fastTeams, shrink)
            val fallbackScores = if (fastTeams.size == teams.size) emptyList() else {
                val fallbackRows = buildList(teams.size - fastTeams.size) {
                    for (index in teams.indices) {
                        if (!isFast[index]) add(features.row(context, teams[index]))
                    }
                }
                val shrinkFallback = shrink && fastTeams.isEmpty()
                if (context.blockedCharacterIds.isEmpty() && context.totalJoinedUnitCount == null) {
                    // Keep the legacy ONNX batch shape as well as the legacy row features.
                    fallbackRows.mapIndexed { index, row ->
                        predict(listOf(row), shrinkAfter = shrinkFallback && index == fallbackRows.lastIndex).single()
                    }
                } else {
                    predict(fallbackRows, shrinkAfter = shrinkFallback)
                }
            }
            var fastIndex = 0
            var fallbackIndex = 0
            teams.mapIndexed { index, _ ->
                val raw = if (isFast[index]) fastScores[fastIndex++] else fallbackScores[fallbackIndex++]
                calibrate(raw, context.questId)
            }.also { if (shrink) lastScoreShrinkAt = System.nanoTime() }
        }
    }

    private fun canShrink(lastAt: Long?): Boolean =
        lastAt == null || System.nanoTime() - lastAt >= shrinkIntervalNanos

    private fun scoreBatchFast(
        encoded: EncodedBattleContext,
        teams: List<List<Int>>,
        shrinkAfter: Boolean,
    ): List<BattleValue> = synchronized(batchScratchLock) {
        val count = teams.size
        val rosterLen = encoded.rosterCtx.size
        val rosterNeeded = Math.multiplyExact(count, rosterLen)
        if (batchRosterCtx.size < rosterNeeded) batchRosterCtx = FloatArray(rosterNeeded)
        for (i in 0 until count) System.arraycopy(encoded.rosterCtx, 0, batchRosterCtx, i * rosterLen, rosterLen)

        val summaryLen = encoded.contextSummary.size
        val summaryNeeded = Math.multiplyExact(count, summaryLen)
        if (batchSummary.size < summaryNeeded) batchSummary = FloatArray(summaryNeeded)
        for (i in 0 until count) System.arraycopy(encoded.contextSummary, 0, batchSummary, i * summaryLen, summaryLen)

        val needPosMatrix = "team_pos_matrix" in towerB.inputNames
        val needSynergy = "team_synergy" in towerB.inputNames
        val needEnvTokens = "env_tokens" in towerB.inputNames
        val needEnvMask = "env_mask" in towerB.inputNames

        if (batchTeamRosterPos.size < count * 5) batchTeamRosterPos = LongArray(count * 5)
        if (batchTeamSlotMask.size < count * 5) batchTeamSlotMask = ByteArray(count * 5)
        val posMatrixArr = if (needPosMatrix) {
            if (batchTeamPosMatrix.size < count * 75) batchTeamPosMatrix = FloatArray(count * 75)
            batchTeamPosMatrix
        } else null
        val synergyArr = if (needSynergy) {
            if (batchTeamSynergy.size < count * 17) batchTeamSynergy = FloatArray(count * 17)
            batchTeamSynergy
        } else null

        for (i in 0 until count) {
            features.writeTeamRowInto(
                encoded.contextFeatures, teams[i], i,
                batchTeamRosterPos, batchTeamSlotMask, posMatrixArr, synergyArr,
            )
        }

        if (needEnvTokens) {
            val envSrc = requireNotNull(encoded.envTokens)
            val envNeeded = Math.multiplyExact(count, envSrc.size)
            if (batchEnvTokens.size < envNeeded) batchEnvTokens = FloatArray(envNeeded)
            for (i in 0 until count) System.arraycopy(envSrc, 0, batchEnvTokens, i * envSrc.size, envSrc.size)
        }
        if (needEnvMask) {
            val maskSrc = requireNotNull(encoded.envMask)
            val maskNeeded = Math.multiplyExact(count, maskSrc.size)
            if (batchEnvMask.size < maskNeeded) batchEnvMask = ByteArray(maskNeeded)
            for (i in 0 until count) System.arraycopy(maskSrc, 0, batchEnvMask, i * maskSrc.size, maskSrc.size)
        }

        val bLong = count.toLong()
        withInputs(towerB.inputNames, { name ->
            when (name) {
                "roster_ctx" -> OnnxTensor.createTensor(
                    environment, FloatBuffer.wrap(batchRosterCtx, 0, rosterNeeded),
                    longArrayOf(bLong, features.rosterLength.toLong(), encoded.dTeam.toLong()),
                )
                "context_summary" -> OnnxTensor.createTensor(
                    environment, FloatBuffer.wrap(batchSummary, 0, summaryNeeded),
                    longArrayOf(bLong, encoded.dTeam.toLong()),
                )
                "env_tokens" -> OnnxTensor.createTensor(
                    environment, FloatBuffer.wrap(batchEnvTokens, 0, count * requireNotNull(encoded.envTokens).size),
                    longArrayOf(bLong, encoded.envSlots.toLong(), encoded.dTeam.toLong()),
                )
                "env_mask" -> OnnxTensor.createTensor(
                    environment, ByteBuffer.wrap(batchEnvMask, 0, count * requireNotNull(encoded.envMask).size),
                    longArrayOf(bLong, encoded.envSlots.toLong()), OnnxJavaType.BOOL,
                )
                "team_roster_pos" -> OnnxTensor.createTensor(
                    environment, LongBuffer.wrap(batchTeamRosterPos, 0, count * 5),
                    longArrayOf(bLong, 5L),
                )
                "team_slot_mask" -> OnnxTensor.createTensor(
                    environment, ByteBuffer.wrap(batchTeamSlotMask, 0, count * 5),
                    longArrayOf(bLong, 5L), OnnxJavaType.BOOL,
                )
                "team_pos_matrix" -> OnnxTensor.createTensor(
                    environment, FloatBuffer.wrap(requireNotNull(posMatrixArr), 0, count * 75),
                    longArrayOf(bLong, 5L, 5L, 3L),
                )
                "team_synergy" -> OnnxTensor.createTensor(
                    environment, FloatBuffer.wrap(requireNotNull(synergyArr), 0, count * 17),
                    longArrayOf(bLong, BattleFeatureCatalog.SYNERGY_FEATURES.toLong()),
                )
                else -> error("Unexpected tower_b input: $name")
            }
        }) { inputs ->
            towerB.run(inputs, if (shrinkAfter) shrinkOptions else noShrinkOptions).use { readPredictions(it, count) }
        }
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
        val timeStd = if (numNormalClusters > 0) result.floatOutput("win_rem_time_std", batchSize, 1) else null
        val clusterWins = if (numNormalClusters > 0) result.floatOutput("cluster_win_probs", batchSize, numNormalClusters) else null
        val epistemicStd = if (numNormalClusters > 0) result.floatOutput("p_win_epistemic_std", batchSize, 1) else null
        fun FloatBuffer.nextStd(name: String) = get().toDouble().also {
            require(it.isFinite() && it >= 0.0) { "Invalid $name" }
        }
        return List(batchSize) {
            val win = probs.get().toDouble()
            val timeout = probs.get().toDouble()
            val wipe = probs.get().toDouble()
            val mean = damage.get().toDouble()
            val std = spread.get().toDouble()
            val remaining = time.get().toDouble()
            require(listOf(win, timeout, wipe, mean, remaining).all { it in 0.0..1.0 } &&
                abs(win + timeout + wipe - 1) < 1e-4 && std.isFinite() && std > 0) { "Invalid battle predictions" }
            BattleValue(
                win, timeout, wipe, mean, ln(std), remaining,
                winRemTimeStd = timeStd?.nextStd("win_rem_time_std"),
                pWinEpistemicStd = epistemicStd?.nextStd("p_win_epistemic_std"),
                clusterWinProbs = clusterWins?.let { buffer ->
                    List(numNormalClusters) {
                        buffer.get().toDouble().also { require(it in 0.0..1.0) { "Invalid cluster_win_probs" } }
                    }
                }.orEmpty(),
            )
        }
    }

    fun questCatalogMeta(questId: Int): BattleQuestCatalogMeta? = features.catalog.questMeta[questId]

    override fun close() {
        synchronized(batchScratchLock) {
            batchRosterCtx = FloatArray(0)
            batchSummary = FloatArray(0)
            batchEnvTokens = FloatArray(0)
            batchEnvMask = ByteArray(0)
            batchTeamRosterPos = LongArray(0)
            batchTeamSlotMask = ByteArray(0)
            batchTeamPosMatrix = FloatArray(0)
            batchTeamSynergy = FloatArray(0)
        }
        try { shrinkOptions.close() } finally {
            try { noShrinkOptions.close() } finally {
                try { towerB.close() } finally { towerA.close() }
            }
        }
    }
}

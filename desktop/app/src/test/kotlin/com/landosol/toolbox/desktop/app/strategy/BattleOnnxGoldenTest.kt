package com.landosol.toolbox.desktop.app.strategy

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import com.landosol.toolbox.desktop.app.control.ControlModelCodec
import com.landosol.toolbox.labyrinth.LabyrinthBattleTeamRecommendationResult
import com.landosol.toolbox.labyrinth.LabyrinthCombatContext
import com.landosol.toolbox.labyrinth.LabyrinthCombatKind
import com.landosol.toolbox.labyrinth.LabyrinthExEncounterCatalog
import com.landosol.toolbox.labyrinth.LabyrinthNodeJson
import com.landosol.toolbox.labyrinth.LabyrinthRoleDecisionContext
import com.landosol.toolbox.labyrinth.LabyrinthRoleDecisionDataParser
import com.landosol.toolbox.labyrinth.LabyrinthRoleDecisionDataResult
import com.landosol.toolbox.labyrinth.LabyrinthRoleProfile
import com.landosol.toolbox.labyrinth.LabyrinthRouteJson
import com.landosol.toolbox.labyrinth.labyrinthActiveBattleQuestId
import com.landosol.toolbox.labyrinth.labyrinthBattleTeamSelectionMessage
import com.landosol.toolbox.labyrinth.summary
import com.landosol.toolbox.labyrinth.kernel.planning.BattleExam
import com.landosol.toolbox.labyrinth.kernel.planning.ModelBattlePassEstimator
import com.landosol.toolbox.labyrinth.kernel.planning.PlanningState
import com.landosol.toolbox.labyrinth.kernel.planning.evaluateRelicChoices
import com.landosol.toolbox.labyrinth.kernel.planning.evaluateRoleChoices
import com.landosol.toolbox.labyrinth.kernel.strategy.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.ln
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class BattleOnnxGoldenTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun disabledAndUnusableBundlesSelectRules() {
        val calls = mutableListOf<String>()
        val dir = temp.root.toPath()
        val ruleValue = BattleValue(0.5, 0.25, 0.25, 0.5, -1.0, 0.5)
        var ruleCalls = 0
        val rules = LabyrinthBattleValueEstimator { _, teams -> ruleCalls++; teams.map { ruleValue } }
        val context = BattleValueContext(1, 1, 1, emptyList(), LabyrinthRoleDecisionContext(0))
        DesktopBattleModel({ dir }, calls::add).use { owner ->
            assertSame(rules, owner.select(false, rules))
            assertTrue(calls.isEmpty())
            fun verifyFallback() {
                val estimator = owner.select(true, rules) as ContextualBattleValueEstimator
                val logged = calls.size
                val previousRuleCalls = ruleCalls
                assertNull(estimator.unitAffinities(context))
                assertEquals(previousRuleCalls, ruleCalls)
                val result = estimator.estimateWithSource(context, listOf(listOf(1)))
                assertEquals(BattleValueEstimate(listOf(ruleValue), BattleValueSource.RULE, calls.last()), result)
                assertEquals(previousRuleCalls + 1, ruleCalls)
                assertEquals(logged, calls.size)
                assertEquals(BattleModelHealth.FAILED, owner.status.value.health)
                assertEquals(0, owner.status.value.towerAInvocations)
            }
            verifyFallback()
            Files.writeString(dir.resolve("catalog.json"), "{}")
            Files.writeString(dir.resolve("manifest.json"), """{"format":"unknown"}""")
            verifyFallback()
            assertTrue(owner.fallbackReason.orEmpty().contains("format"))
            Files.writeString(dir.resolve("golden_io.json"), "{}")
            Files.writeString(dir.resolve("manifest.json"), """{"format":"limingjie_twotower_onnx_v1",
                "outcome_names":["win","timeout","wipe"],"files":{"golden_io.json":"wrong"}}""")
            verifyFallback()
            assertTrue(owner.fallbackReason.orEmpty().contains("SHA-256"))
        }
        val wrongHash = "0".repeat(64)
        val catalog = dir.resolve("catalog.json")
        Files.writeString(catalog, """{"catalog_sha256":"$wrongHash","units":{}}""")
        assertTrue(assertThrows(IllegalArgumentException::class.java) {
            BattleFeatureCatalog.load(catalog, wrongHash)
        }.message.orEmpty().contains("SHA-256"))
    }

    @Test fun bundleLocationPrecedenceAndMissingDefault() {
        val root = temp.root.toPath()
        val worker = root.resolve("worker")
        val inherited = root.resolve("global")
        val osDefault = root.resolve("default")
        val executable = root.resolve("app/Tool.exe")
        val setting = root.resolve("custom")
        val relative = Path.of("models", DEFAULT_BATTLE_BUNDLE_NAME)
        val legacyRelative = Path.of("models", LEGACY_BATTLE_BUNDLE_NAMES.first())
        val dotted = root.resolve("dotted")
        val upper = root.resolve("upper")
        val jvm = root.resolve("jvm")
        val env = mapOf(BATTLE_DEFAULT_DATA_DIR_ENV to inherited.toString(), "limingjie.nn.bundle" to dotted.toString(),
            "LIMINGJIE_NN_BUNDLE" to upper.toString())
        fun resolve(configured: String = "", properties: Map<String, String> = emptyMap(),
            environment: Map<String, String> = mapOf(BATTLE_DEFAULT_DATA_DIR_ENV to inherited.toString()),
        ) = resolveBattleBundleLocation(configured, worker, systemProperties = properties, env = environment,
            defaultResolvedDataDir = osDefault, appPath = executable.toString())
        fun expect(path: Path, source: BattleBundleSource, actual: BattleBundleLocation, overridden: Boolean = false) {
            assertEquals(path, actual.path)
            assertEquals(source, actual.source)
            assertEquals(overridden, actual.overriddenByEnv)
        }
        fun addManifest(base: Path, target: Path = relative) {
            Files.writeString(Files.createDirectories(base.resolve(target)).resolve("manifest.json"), "{}")
        }
        expect(jvm, BattleBundleSource.SYSTEM_PROPERTY,
            resolve(setting.toString(), mapOf("limingjie.nn.bundle" to jvm.toString()), env), true)
        expect(dotted, BattleBundleSource.ENV_VAR, resolve(setting.toString(), environment = env), true)
        expect(upper, BattleBundleSource.ENV_VAR, resolve(setting.toString(), environment = env - "limingjie.nn.bundle"), true)
        expect(setting, BattleBundleSource.SETTING_PATH, resolve("  $setting  "))
        expect(inherited.resolve(relative), BattleBundleSource.UNRESOLVED, resolve())
        expect(worker.resolve(relative), BattleBundleSource.UNRESOLVED, resolve(environment = emptyMap()))
        // Legacy v1 bundle is used when no v2 bundle exists, but v2 in appDir takes precedence over legacy v1 in data dirs.
        addManifest(worker, legacyRelative)
        expect(worker.resolve(legacyRelative), BattleBundleSource.DEFAULT_DATA_DIR, resolve())
        addManifest(executable.parent)
        expect(executable.parent.resolve(relative), BattleBundleSource.APP_DIR, resolve())
        addManifest(osDefault)
        expect(osDefault.resolve(relative), BattleBundleSource.DEFAULT_DATA_DIR, resolve())
        addManifest(inherited)
        expect(inherited.resolve(relative), BattleBundleSource.DEFAULT_DATA_DIR, resolve())
        addManifest(worker)
        expect(worker.resolve(relative), BattleBundleSource.DEFAULT_DATA_DIR, resolve())
    }

    @Test fun bucketCalibrationPreservesLossOddsAndFallsBackToGlobal() {
        val calibration = BucketCalibration(
            global = BucketCalibrationParams(temperature = 1.0, bias = -0.2),
            buckets = mapOf("boss_5f_d5" to BucketCalibrationParams(temperature = 0.85, bias = 0.5)),
        )
        val raw = BattleValue(pWin = 0.6, pTimeout = 0.1, pWipe = 0.3, damageMean = 0.7, damageLogStd = -1.2, winRemTime = 0.4)
        val boss = calibration.apply(raw, "boss_5f_d5")
        assertEquals(1.0, boss.pWin + boss.pTimeout + boss.pWipe, 1e-12)
        assertTrue(boss.pWin > raw.pWin)
        assertEquals(0.25, boss.pTimeout / (boss.pTimeout + boss.pWipe), 1e-12)
        assertEquals(raw.damageMean, boss.damageMean, 0.0)
        assertEquals(raw.damageLogStd, boss.damageLogStd, 0.0)
        assertEquals(raw.winRemTime, boss.winRemTime, 0.0)

        val fallback = calibration.apply(raw, "unknown_bucket")
        assertEquals(1.0, fallback.pWin + fallback.pTimeout + fallback.pWipe, 1e-12)
        assertTrue(fallback.pWin < raw.pWin)
        assertEquals(0.25, fallback.pTimeout / (fallback.pTimeout + fallback.pWipe), 1e-12)

        val extreme = calibration.apply(BattleValue(1.0, 0.0, 0.0, 1.0, -2.0, 0.9), "boss_5f_d5")
        assertTrue(extreme.numbers().all(Double::isFinite))
        assertEquals(1.0, extreme.pWin + extreme.pTimeout + extreme.pWipe, 1e-12)
    }

    @Test fun statusAndDecisionTraceRoundTripThroughControlCodec() {
        val trace = BattleModelTrace(BattleModelDecisionStatus.ADOPTED, 770220901, "NN胜率 84.2%")
        val status = BattleModelStatus(true, BattleModelHealth.FALLBACK, DEFAULT_BATTLE_BUNDLE_NAME, "test/models",
            BattleBundleSource.ENV_VAR, true, "推理回退", 3)
        assertEquals(status, ControlModelCodec.decode<BattleModelStatus>(ControlModelCodec.encode(status)))
        assertEquals(trace, ControlModelCodec.decode<BattleModelTrace>(ControlModelCodec.encode(trace)))
    }

    @Test fun all64ExQuestsBuildFeaturesAndRunBothTowers() {
        val directory = realBundleDirectory()
        val contexts = LabyrinthExEncounterCatalog.all.flatMap { encounter ->
            (1..5).mapNotNull { area ->
                LabyrinthExEncounterCatalog.questIdFor(area, encounter)?.let { area to it }
            }
        }
        assertEquals(14, LabyrinthExEncounterCatalog.all.size)
        assertEquals(64, contexts.size)
        assertEquals(64, contexts.map { it.second }.distinct().size)
        val quests = directory.resolve("feature_pack.json").readObject().getValue("quests").jsonObject
        BattleOnnxBundle.load(directory).use { bundle ->
            val sample = goldenSample(directory)
            val base = context(sample, bundle.features.catalog)
            val team = sample.ints("team_unit_ids")
            contexts.forEach { (area, questId) ->
                assertTrue("Missing quest $questId", questId.toString() in quests)
                val battle = base.copy(area = area, questId = questId,
                    ruleContext = base.ruleContext.copy(currentArea = area))
                val encoded = bundle.encodeContext(battle)
                assertTrue("Tower A/$questId", encoded.unitAffinities.isNotEmpty() && encoded.unitAffinities.values.all(Double::isFinite))
                val values = bundle.scoreTeams(encoded, battle, listOf(team)).single()
                assertTrue("Tower B/$questId", values.numbers().all(Double::isFinite))
            }
        }
    }

    @Test fun floorTwoKurumiRouteWithoutQuestIdUsesOnnxRecommendation() {
        val directory = realBundleDirectory()
        val node = LabyrinthNodeJson(2, 3, 1, 20301L, 3, null, emptyList(), false)
        val route = LabyrinthRouteJson(1L, 1, 1, 1, false, false, "", emptyList(), emptyList(),
            listOf(node), currentBlockId = node.blockId)
        val encounter = LabyrinthExEncounterCatalog.all.single { it.id == "multi_kurumi_shadow" }
        val questId = requireNotNull(labyrinthActiveBattleQuestId(LabyrinthCombatKind.EX, route, 2, encounter))
        assertEquals(770220901, questId)
        val runtime = roleRuntime()
        val roster = goldenSample(directory).ints("owned_unit_ids").mapNotNull { id ->
            runtime.profiles[(id / 100).toString()]?.let { BattleRosterUnit(id, it) }
        }.distinctBy { it.profile.characterId }.take(12)
        val rules = LabyrinthRoleDecisionContext(0, targetCount = encounter.targetCount, encounterStrategy = encounter, currentArea = node.area)
        val battle = BattleValueContext(questId, node.area, route.difficulty, roster, rules)
        val combat = LabyrinthCombatContext(LabyrinthCombatKind.EX, targetCount = encounter.targetCount)
        DesktopBattleModel({ directory }, {}).use { owner ->
            val active = runtime.withBattleValueEstimator(owner.select(true, runtime.battleValueEstimator))
            val result = active.battleTeamRecommendationPlanner.initialRecommendation(
                roster.map { it.profile.characterId }, rules, battleValueContext = battle,
            )
            assertTrue(result.toString(), result is LabyrinthBattleTeamRecommendationResult.Ready)
            val recommendation = (result as LabyrinthBattleTeamRecommendationResult.Ready).recommendation
            val assessment = requireNotNull(recommendation.modelAssessment)
            assertTrue(assessment.adopted)
            assertEquals(BattleModelTrace(BattleModelDecisionStatus.ADOPTED, questId, assessment.summary()), recommendation.modelTrace)
            for (text in listOf(labyrinthBattleTeamSelectionMessage(combat, recommendation, null), recommendation.logText(),
                recommendation.desktopDecisionText(combat))) {
                assertTrue(text, "NN胜率" in text && "770220901" in text)
            }
        }
    }

    @Test fun unknownNormalUsesRealV3ModelForThreeAndSevenOwnedUnits() {
        val directory = realBundleDirectory()
        assumeTrue(directory.resolve("manifest.json").readObject().string("format") == BATTLE_BUNDLE_FORMAT_V3)
        val runtime = roleRuntime()
        val catalog = BattleOnnxBundle.load(directory).use { it.features.catalog }
        val sample = goldenSample(directory)
        val ownedUnits = context(sample, catalog).ownedUnits.mapNotNull { unit ->
            runtime.profiles[(unit.unitId / 100).toString()]?.let { unit.copy(profile = it) }
        }.distinctBy { it.profile.characterId }
        assertTrue(ownedUnits.size >= 7)
        val rule = LabyrinthRoleDecisionContext(0, currentArea = 1)
        val combat = LabyrinthCombatContext(LabyrinthCombatKind.NORMAL)
        DesktopBattleModel({ directory }, {}).use { owner ->
            val estimator = owner.select(true, runtime.battleValueEstimator) as ContextualBattleValueEstimator
            assertTrue(estimator.supportsUnknownNormal)
            val planner = runtime.withBattleValueEstimator(estimator).battleTeamRecommendationPlanner
            for (ownedCount in listOf(3, 7)) {
                val units = ownedUnits.take(ownedCount)
                val roster = units.map { it.profile.characterId }
                val battle = BattleValueContext(BattleExam.UNRECOGNIZED_QUEST, 1, 5, units, rule, alphaRupee = 0)
                val started = System.nanoTime()
                val result = planner.initialRecommendation(roster, rule, battleValueContext = battle)
                val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
                assertTrue(result.toString(), result is LabyrinthBattleTeamRecommendationResult.Ready)
                val recommendation = (result as LabyrinthBattleTeamRecommendationResult.Ready).recommendation
                assertEquals(BattleModelDecisionStatus.ADOPTED, recommendation.modelTrace?.status)
                assertEquals(BattleExam.UNRECOGNIZED_QUEST, recommendation.modelTrace?.questId)
                assertEquals(minOf(ownedCount, 5), recommendation.members.size)
                assertTrue(recommendation.members.all { it.characterId in roster })
                val assessment = requireNotNull(recommendation.modelAssessment)
                assertEquals(4, assessment.clusterWinProbs.size)
                assertTrue(assessment.clusterWinProbs.all { it in 0.0..1.0 })
                assertTrue(requireNotNull(assessment.conservativePWin) <= assessment.clusterWinProbs.min())
                assertTrue(requireNotNull(assessment.pWinEpistemicStd).isFinite())
                assertTrue(requireNotNull(assessment.winRemTimeStd).isFinite())
                assertEquals(ownedCount > 5, assessment.evaluatedCandidates > 1)
                val log = recommendation.desktopDecisionText(combat)
                assertTrue(log, log.startsWith("[普通战] NN编组（未知普通战）"))
                for (label in listOf("NN胜率", "余时", "标准差", "常规", "物盾", "蓝魔像", "布丁")) assertTrue(log, label in log)
                println("V3 unknown normal: roster=$ownedCount, candidates=${assessment.evaluatedCandidates}, elapsedMs=$elapsedMs")
            }
        }
    }

    @Test fun pathBMarginalsReuseInterleavedBossContexts() {
        val directory = realBundleDirectory()
        val runtime = roleRuntime()
        val manifest = directory.resolve("manifest.json").readObject()
        val catalog = BattleFeatureCatalog.load(directory.resolve("feature_pack.json"), manifest.string("catalog_sha256"))
        val exams = listOf(BattleExam(770330401, 3, isBoss = true), BattleExam(770530301, 5, isBoss = true))
        assertTrue(exams.all { it.questId in catalog.quests })

        val profiles = runtime.profiles.values.filter { profile ->
            profile.position != null && profile.characterId.toIntOrNull()?.let { it * 100 + 1 in catalog.units } == true
        }
        val front = profiles.single { it.characterId == "1052" }
        val rear = profiles.filter { requireNotNull(it.position) > requireNotNull(front.position) }.take(6)
        assertEquals(6, rear.size)
        val roleCandidates = rear.drop(4).map { it.characterId }
        val owned = (listOf(front) + rear.take(4)).map { it.characterId }.toSet()
        val relicCandidates = listOf(40003) + catalog.relics.keys.filter { it != 40003 }.sorted().take(1)
        assertTrue(relicCandidates.all { it in catalog.relics })
        val state = PlanningState(5, 3, owned, emptySet(), emptyMap(), remainingShops = 1,
            enhanceNode21 = false, reviveAvailable = false)

        DesktopBattleModel({ directory }, {}).use { owner ->
            val model = owner.select(true, runtime.battleValueEstimator) as ContextualBattleValueEstimator
            val estimator = ModelBattlePassEstimator(model, runtime.profiles)
            val roles = evaluateRoleChoices(state, roleCandidates, exams, estimator)
            val relics = evaluateRelicChoices(state, relicCandidates, exams, estimator)
            assertEquals(2, roles.size)
            assertEquals(2, relics.size)
            assertTrue(roles.all { it.usedModel && it.afterPassProb in 0.0..1.0 && it.totalScore.isFinite() })
            assertTrue(relics.all { it.usedModel && it.afterPassProb in 0.0..1.0 && it.totalScore.isFinite() })
            // Two Boss contexts each for the original roster, two additional roles and two relics.
            val encodes = owner.towerAInvocations
            assertEquals(10, encodes)
            val started = System.nanoTime()
            assertEquals(relics, evaluateRelicChoices(state, relicCandidates, exams, estimator))
            assertEquals(roles, evaluateRoleChoices(state, roleCandidates, exams, estimator))
            val warmMillis = (System.nanoTime() - started) / 1_000_000
            assertEquals(encodes, owner.towerAInvocations)
            assertTrue("Warm Boss marginal evaluation took ${warmMillis}ms", warmMillis < 5_000)
        }
    }

    @Test fun manifestContentChangeReloadsEvenWithSameSizeAndTimestamp() {
        val source = realBundleDirectory()
        val directory = temp.newFolder("bundle").toPath()
        listOf("manifest.json", "feature_pack.json", "golden_io.json", "tower_a.onnx", "tower_b.onnx").forEach {
            Files.copy(source.resolve(it), directory.resolve(it))
        }
        val manifest = directory.resolve("manifest.json")
        val timestamp = Files.getLastModifiedTime(manifest)
        val initial = Files.readString(manifest)
        val ablation = manifest.readObject().string("ablation_mode")
        val edited = initial.replaceFirst("\"$ablation\"", "\"_${ablation.drop(1)}\"")
        assertNotEquals(initial, edited)
        assertEquals(initial.length, edited.length)
        val warnings = mutableListOf<String>()
        val info = mutableListOf<String>()
        val rules = LabyrinthBattleValueEstimator { _, _ -> emptyList() }
        val location = BattleBundleLocation(directory, BattleBundleSource.SETTING_PATH)
        DesktopBattleModel(warnings::add, { location }, info::add).use { owner ->
            val disabled = owner.inspect(false)
            assertEquals(BattleModelHealth.DISABLED, disabled.health)
            assertEquals(directory.toString(), disabled.resolvedPath)
            assertEquals(BattleModelHealth.READY, owner.inspect(true).health)
            assertTrue(info.isEmpty())
            assertEquals(BattleModelHealth.READY, owner.inspect(true, forceReload = true, ephemeralCheck = true).health)
            val first = owner.select(true, rules) as ContextualBattleValueEstimator
            val catalog = BattleFeatureCatalog.load(source.resolve("feature_pack.json"), manifest.readObject().string("catalog_sha256"))
            val sample = goldenSample(source)
            val battle = context(sample, catalog)
            val team = listOf(sample.ints("team_unit_ids"))
            assertEquals(BattleValueSource.MODEL, first.estimateWithSource(battle, team).source)
            assertEquals(BattleModelHealth.LOADED, owner.inspect(true).health)
            assertEquals(2, info.size)
            Files.writeString(manifest, edited)
            Files.setLastModifiedTime(manifest, timestamp)
            assertEquals(timestamp, Files.getLastModifiedTime(manifest))

            val second = owner.select(true, rules) as ContextualBattleValueEstimator
            assertEquals(BattleValueSource.RULE, first.estimateWithSource(battle, team).source)
            assertEquals(BattleValueSource.MODEL, second.estimateWithSource(battle, team).source)
            assertEquals(2, owner.status.value.towerAInvocations)
            assertEquals(3, info.size)
            assertTrue(warnings.isEmpty())
        }
    }

    private fun realBundleDirectory(): Path {
        val path = modelPath("limingjie.nn.bundle")?.let(Path::of)
        assumeTrue("Set limingjie.nn.bundle to an exported bundle", path != null)
        return requireNotNull(path).also { assertTrue("Bundle directory does not exist: $it", Files.isDirectory(it)) }
    }

    private fun goldenSample(directory: Path): JsonObject =
        directory.resolve("golden_io.json").readObject().getValue("cases").jsonArray.first().jsonObject.getValue("sample").jsonObject

    private fun numbers(value: JsonElement): List<Double> = when (value) {
        is JsonArray -> value.flatMap(::numbers)
        else -> listOf(value.jsonPrimitive.doubleOrNull ?: value.jsonPrimitive.boolean.numeric())
    }

    private fun dimensions(value: JsonElement): List<Int> = if (value is JsonArray) {
        listOf(value.size) + (value.firstOrNull()?.let(::dimensions) ?: emptyList())
    } else emptyList()

    private fun compare(label: String, expected: List<Double>, actual: List<Double>): Double {
        assertEquals(label, expected.size, actual.size)
        val error = expected.indices.maxOfOrNull { abs(expected[it] - actual[it]) } ?: 0.0
        assertTrue("$label max_abs_diff=$error", error < 1e-4)
        return error
    }

    private fun BattleValue.numbers() = listOf(pWin, pTimeout, pWipe, damageMean, damageLogStd, winRemTime) +
        listOfNotNull(winRemTimeStd, pWinEpistemicStd) + clusterWinProbs

    private fun fixtureFeatures(base: BattleFeaturizer, case: JsonObject): BattleFeaturizer {
        val overrides = case.getValue("overrides").jsonObject
        val units = base.catalog.units.toMutableMap()
        overrides["unit_search_area_width"]?.jsonObject?.forEach { (key, value) ->
            val unit = units.getValue(key.toInt())
            val width = value.jsonPrimitive.int
            units[key.toInt()] = unit.copy(width = width, features = unit.features.toMutableList().also { it[0] = width / 1000.0 })
        }
        val quests = base.catalog.quests.toMutableMap()
        overrides["synthetic_quest"]?.jsonObject?.let { quests[it.int("quest_id")] = it.ints("enemy_ids") }
        return BattleFeaturizer(base.catalog.copy(units = units, quests = quests), base.rosterLength, base.relicLength, base.relicFeatDim)
    }

    private fun context(sample: JsonObject, catalog: BattleFeatureCatalog): BattleValueContext {
        val units = sample.ints("owned_unit_ids").map { id ->
            val unit = catalog.units.getValue(id)
            BattleRosterUnit(id, LabyrinthRoleProfile(id.toString(), id.toString()), unit.role, unit.talent)
        }
        return BattleValueContext(sample.int("quest_id"), sample.int("area"), sample.int("difficulty"),
            units, LabyrinthRoleDecisionContext(0), sample.ints("relic_ids"), sample.ints("mark_stacks"),
            sample["alpha_rupee"]?.jsonPrimitive?.intOrNull, sample.getValue("revive_available").jsonPrimitive.boolean)
    }

    @Test fun replayPythonFeaturesAndChainedTowers() {
        val directory = realBundleDirectory()
        BattleOnnxBundle.load(directory).use { bundle ->
            val cases = directory.resolve("golden_io.json").readObject().getValue("cases").jsonArray.map { it.jsonObject }
            val v3 = bundle.format == BATTLE_BUNDLE_FORMAT_V3
            assertEquals(if (v3) 7 else 6, cases.size)
            val catalog = bundle.features.catalog
            assertEquals(if (v3) 2 else 1, catalog.schemaVersion)
            assertEquals(if (v3) listOf(49, 14, 24) else listOf(27, 11, 0),
                listOf(catalog.unitFeatureNames.size, catalog.enemyFeatureNames.size, catalog.relicFeatureNames.size))
            val rows = cases.map { case ->
                val features = fixtureFeatures(bundle.features, case)
                val sample = case.getValue("sample").jsonObject
                val row = features.row(context(sample, features.catalog), sample.ints("team_unit_ids"))
                for (tower in listOf("tower_a", "tower_b")) {
                    val inputs = case.getValue(tower).jsonObject.getValue("inputs").jsonObject
                    for ((name, expected) in inputs - bundle.towerAOutputs) {
                        val feature = row.getValue(name)
                        assertEquals(name, dimensions(expected), listOf(1) + feature.shape)
                        val actual = feature.values.map { if (feature.type == OnnxJavaType.FLOAT) it.toFloat().toDouble() else it }
                        compare("${case.string("name")}/$name", numbers(expected), actual)
                    }
                }
                row
            }
            if (v3) {
                val emptyRelics = rows.first().getValue("relic_feats")
                assertEquals(OnnxJavaType.FLOAT, emptyRelics.type)
                assertEquals(listOf(32, 24), emptyRelics.shape)
                assertTrue(emptyRelics.values.all { it == 0.0 })
                val before = context(cases.first().getValue("sample").jsonObject, catalog)
                val relicId = catalog.relics.keys.first()
                val partial = bundle.features.contextRow(before.copy(relicIds = listOf(relicId, Int.MAX_VALUE)))
                    .inputs.getValue("relic_feats")
                assertEquals(catalog.relics.getValue(relicId).features, partial.values.take(24))
                assertTrue(partial.values.drop(24).all { it == 0.0 })
            }
            var maxTowerError = 0.0
            bundle.run(rows) { a, b ->
                fun compareTower(name: String, result: OrtSession.Result, outputCount: Int) {
                    val expected = cases.map { it.getValue(name).jsonObject.getValue("outputs").jsonObject }
                    val outputNames = result.map { it.key }.toSet()
                    assertEquals(name, outputCount, outputNames.size)
                    expected.forEach { assertEquals(name, outputNames, it.keys) }
                    for ((key, value) in result) {
                        val tensor = value as OnnxTensor
                        assertEquals(key, listOf(rows.size) + dimensions(expected.first().getValue(key)).drop(1),
                            tensor.info.shape.map(Long::toInt))
                        val actual = when (tensor.info.type) {
                            OnnxJavaType.FLOAT -> {
                                val buffer = tensor.floatBuffer
                                List(buffer.remaining()) { buffer.get().toDouble() }
                            }
                            OnnxJavaType.BOOL -> {
                                val buffer = tensor.byteBuffer
                                List(buffer.remaining()) { if (buffer.get().toInt() != 0) 1.0 else 0.0 }
                            }
                            else -> error("Unexpected output tensor type for $name/$key: ${tensor.info.type}")
                        }
                        maxTowerError = maxOf(maxTowerError, compare("$name/$key", expected.flatMap { numbers(it.getValue(key)) }, actual))
                    }
                }
                compareTower("tower_a", a, when (bundle.format) {
                    BATTLE_BUNDLE_FORMAT_V1 -> 3
                    BATTLE_BUNDLE_FORMAT_V2 -> 6
                    else -> 8
                })
                compareTower("tower_b", b, if (v3) 7 else 4)
            }
            println("${directory.fileName}: ${cases.size} golden cases, max_abs_diff=$maxTowerError")
            for ((case, row) in cases.zip(rows)) {
                val expected = case.getValue("tower_b").jsonObject.getValue("outputs").jsonObject
                val v = bundle.predict(listOf(row)).single()
                compare(case.string("name"), numbers(expected.getValue("outcome_probs")) +
                    numbers(expected.getValue("damage_mean")) + ln(numbers(expected.getValue("damage_std")).single()) +
                    numbers(expected.getValue("win_rem_time")) +
                    listOf("win_rem_time_std", "p_win_epistemic_std", "cluster_win_probs").flatMap { key ->
                        expected[key]?.let(::numbers).orEmpty()
                    }, v.numbers())
            }
            val sample = cases.first().getValue("sample").jsonObject
            val ctx = context(sample, bundle.features.catalog)
            val meta = requireNotNull(bundle.questCatalogMeta(770421001))
            assertEquals("robot_ex", meta.bucket)
            assertEquals("202611131613", meta.dbVersion)
            assertTrue(meta.canonicalWaveSig.matches(Regex("[a-f0-9]{64}")))
            val team = sample.ints("team_unit_ids")
            val ruleValue = BattleValue(1.0, 0.0, 0.0, 1.0, 0.0, 1.0)
            DesktopBattleModel({ directory }, {}).use { owner ->
                val estimator = owner.select(true, LabyrinthBattleValueEstimator { _, teams -> teams.map { ruleValue } }) as ContextualBattleValueEstimator
                compare("desktop estimator", bundle.calibrate(bundle.predict(listOf(rows.first())).single(), ctx.questId).numbers(),
                    estimator.estimate(ctx, listOf(team)).single().numbers())
                val outputs = cases.first().getValue("tower_a").jsonObject.getValue("outputs").jsonObject
                outputs["state_value"]?.let { expectedSv ->
                    compare("desktop state_value", numbers(expectedSv), listOf(requireNotNull(estimator.stateValue(ctx))))
                }
                if (v3) {
                    val expectedSpeed = numbers(outputs.getValue("unit_affinity_speed"))
                    val goldenRoster = rows.first().getValue("roster_unit_ids").values.map(Double::toInt)
                    val speedByCatalogIndex = goldenRoster.zip(expectedSpeed).toMap()
                    val speed = requireNotNull(estimator.unitSpeedAffinities(ctx))
                    val ownedIds = ctx.ownedUnits.map { it.unitId }.toSet()
                    assertEquals(ownedIds, speed.keys)
                    compare("desktop unit_affinity_speed", ownedIds.map { speedByCatalogIndex.getValue(catalog.unitIndex.getValue(it)) },
                        ownedIds.map(speed::getValue))
                    compare("desktop state_value_rem_time", numbers(outputs.getValue("state_value_rem_time")),
                        listOf(requireNotNull(estimator.stateValueRemTime(ctx))))
                    assertEquals(1, owner.towerAInvocations)
                } else {
                    assertNull(estimator.unitSpeedAffinities(ctx))
                    assertNull(estimator.stateValueRemTime(ctx))
                }
                // A stale wave cannot be interpreted using this frozen catalog.
                assertEquals(listOf(ruleValue), estimator.estimate(ctx.copy(enemyIds = listOf(-1)), listOf(team)))
                assertTrue(owner.fallbackReason.orEmpty().contains("wave"))
            }
        }
    }

    @Test fun cachedTowerAMatchesFullPredictAndReusesContext() {
        val directory = realBundleDirectory()
        BattleOnnxBundle.load(directory).use { bundle ->
            val cases = directory.resolve("golden_io.json").readObject().getValue("cases").jsonArray.map { it.jsonObject }
            for (case in cases) {
                val sample = case.getValue("sample").jsonObject
                val ctx = context(sample, bundle.features.catalog)
                val candidate = sample.ints("team_unit_ids")
                val row = bundle.features.row(ctx, candidate)
                val withoutMetadata = ctx.copy(ownedUnits = ctx.ownedUnits.map { it.copy(roleId = 0, talentId = 0) })
                val encoded = bundle.encodeContext(withoutMetadata)
                assertArrayEquals(row.getValue("global_feats").values,
                    encoded.contextFeatures.inputs.getValue("global_feats").values, 0.0)
                val sortedTeam = case.ints("team_unit_ids_sorted")
                val positions = encoded.contextFeatures.rosterPosByUnitId
                val teamRow = requireNotNull(bundle.features.teamRow(encoded.contextFeatures, candidate))
                assertEquals(sortedTeam.map { if (it == 0) 0 else positions.getValue(it) },
                    teamRow.getValue("team_roster_pos").values.map(Double::toInt))
                assertEquals(positions.keys, encoded.unitAffinities.keys)
                case.getValue("tower_a").jsonObject.getValue("outputs").jsonObject["state_value"]?.let { expectedSv ->
                    compare("${case.string("name")}/state_value", numbers(expectedSv), listOf(requireNotNull(encoded.stateValue)))
                }
                compare(case.string("name"), bundle.calibrate(bundle.predict(listOf(row)).single(), ctx.questId).numbers(),
                    bundle.scoreTeams(encoded, withoutMetadata, listOf(candidate)).single().numbers())
            }

            val sample = cases.first().getValue("sample").jsonObject
            val ctx = context(sample, bundle.features.catalog)
            val team = sample.ints("team_unit_ids")
            verifyBatchesAndOverflow(bundle, ctx)
            val ruleValue = BattleValue(0.5, 0.25, 0.25, 0.5, -1.0, 0.5)
            val rules = LabyrinthBattleValueEstimator { _, candidates -> candidates.map { ruleValue } }
            val logs = mutableListOf<String>()
            DesktopBattleModel({ directory }, logs::add).use { owner ->
                val estimator = owner.select(true, rules) as ContextualBattleValueEstimator
                val affinities = requireNotNull(estimator.unitAffinities(ctx))
                assertTrue(affinities.isNotEmpty())
                assertEquals(BattleValueSource.MODEL, estimator.estimateWithSource(ctx, listOf(team)).source)
                val reordered = ctx.copy(ownedUnits = ctx.ownedUnits.reversed())
                assertEquals(BattleValueSource.MODEL, estimator.estimateWithSource(reordered, listOf(team)).source)
                assertEquals(1, owner.towerAInvocations)

                val changed = ctx.copy(reviveAvailable = !ctx.reviveAvailable)
                assertEquals(BattleValueSource.MODEL, estimator.estimateWithSource(changed, listOf(team)).source)
                assertNotNull(estimator.unitAffinities(changed))
                assertEquals(2, owner.towerAInvocations)

                val unknown = ctx.copy(questId = Int.MIN_VALUE)
                assertNull(estimator.unitAffinities(unknown))
                val fallback = estimator.estimateWithSource(unknown, listOf(team))
                assertEquals(BattleValueSource.RULE, fallback.source)
                assertEquals(listOf(ruleValue), fallback.values)
                assertTrue(fallback.fallbackReason.orEmpty().contains("Unknown quest"))
                assertEquals(fallback.fallbackReason, logs.last())
                assertEquals(2, owner.towerAInvocations)

                assertSame(rules, owner.select(false, rules))
                val reopened = owner.select(true, rules) as ContextualBattleValueEstimator
                assertNotNull(reopened.unitAffinities(changed))
                assertEquals(3, owner.towerAInvocations)
                verifyPlanner(owner, ctx)
            }
        }
    }

    private fun verifyBatchesAndOverflow(bundle: BattleOnnxBundle, context: BattleValueContext) {
        val features = bundle.features
        val ids = features.catalog.units.keys.sortedWith(compareBy({ features.catalog.units.getValue(it).width }, { it }))
            .take(features.rosterLength + 1)
        val units = ids.map { id -> BattleRosterUnit(id, LabyrinthRoleProfile(id.toString(), id.toString())) }
        val ctx = context.copy(ownedUnits = units)
        val encoded = bundle.encodeContext(ctx)
        assertEquals(ids.take(features.rosterLength), encoded.contextFeatures.rosterPosByUnitId.keys.toList())
        val overflowTeam = ids.take(4) + ids.last()
        assertNull(features.teamRow(encoded.contextFeatures, overflowTeam))
        val candidates = listOf(ids.take(5), overflowTeam, ids.drop(1).take(5), ids.drop(2).take(5))
        val actual = bundle.scoreTeams(encoded, ctx, candidates, batchSize = 3)
        val expected = bundle.predict(candidates.map { features.row(ctx, it) }).map { bundle.calibrate(it, ctx.questId) }
        assertEquals(candidates.size, actual.size)
        for (index in candidates.indices) compare("batch team $index", expected[index].numbers(), actual[index].numbers())
        assertTrue(bundle.scoreTeams(encoded, ctx, emptyList()).isEmpty())
    }

    private fun roleRuntime(): com.landosol.toolbox.labyrinth.LabyrinthRoleDecisionRuntime {
        val asset = "/assets/resource-packs/cn-bilibili/labyrinth-role-decision.json"
        val raw = requireNotNull(javaClass.getResourceAsStream(asset)).bufferedReader().use { it.readText() }
        return when (val parsed = LabyrinthRoleDecisionDataParser.parse(raw)) {
            is LabyrinthRoleDecisionDataResult.Ready -> parsed.runtime
            is LabyrinthRoleDecisionDataResult.Unavailable -> error(parsed.reason)
        }
    }

    private fun verifyPlanner(owner: DesktopBattleModel, context: BattleValueContext) {
        val runtime = roleRuntime()
        val units = context.ownedUnits.mapNotNull { unit ->
            runtime.profiles[(unit.unitId / 100).toString()]?.let { unit.copy(profile = it) }
        }.distinctBy { it.profile.characterId }.take(7)
        val roleContext = LabyrinthRoleDecisionContext(defenseMarkStacks = 0, currentArea = context.area)
        val active = runtime.withBattleValueEstimator(owner.select(true, runtime.battleValueEstimator))
        val acquired = units.map { it.profile.characterId }
        val result = active.battleTeamRecommendationPlanner.initialRecommendation(
            acquiredCharacterIds = acquired,
            context = roleContext,
            battleValueContext = context.copy(ownedUnits = units, ruleContext = roleContext),
        )
        assertTrue(result.toString(), result is LabyrinthBattleTeamRecommendationResult.Ready)
        val recommendation = (result as LabyrinthBattleTeamRecommendationResult.Ready).recommendation
        assertEquals(5, recommendation.members.size)
        assertTrue(recommendation.members.all { it.characterId in acquired })
        val assessment = requireNotNull(recommendation.modelAssessment)
        assertTrue(assessment.evaluatedCandidates > 1)
        assertTrue(listOf(assessment.pWin, assessment.damageMean, assessment.winRemTime).all { it in 0.0..1.0 })
        assertEquals(BattleConfidenceTier.classify(assessment.conservativePWin ?: assessment.pWin), assessment.tier)
        assertEquals(4, owner.towerAInvocations)
    }
}

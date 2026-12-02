package com.landosol.toolbox.desktop.app

import com.landosol.toolbox.core.AppAssets
import com.landosol.toolbox.vision.NativeBitmapCodec
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.landosol.toolbox.AppVersion
import com.landosol.toolbox.data.local.AccountEntity
import com.landosol.toolbox.data.local.AppDatabase
import com.landosol.toolbox.desktop.app.strategy.BattleBundleSource
import com.landosol.toolbox.desktop.app.strategy.BattleOnnxBundle
import com.landosol.toolbox.desktop.app.strategy.resolveBattleBundleLocation
import com.landosol.toolbox.desktop.ocr.*
import com.landosol.toolbox.desktop.platform.*
import com.landosol.toolbox.core.AppContext
import com.landosol.toolbox.labyrinth.LabyrinthRoleDecisionContext
import com.landosol.toolbox.labyrinth.LabyrinthRoleProfile
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleRosterUnit
import com.landosol.toolbox.labyrinth.kernel.strategy.BattleValueContext
import java.net.*
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.math.abs
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Runs only local fixture checks and an optional TLS handshake, never an account/game request. */
object DesktopSelfTest {
    private class Skipped(message: String) : Exception(message)
    fun run(args: Array<String>): Int = runBlocking {
        val results = mutableListOf<JsonObject>()
        var failures = 0
        suspend fun checkItem(name: String, action: suspend () -> String) {
            val start = System.nanoTime()
            val (status, detail) = try {
                "passed" to action()
            } catch (skip: Skipped) {
                "skipped" to skip.message
            } catch (failure: LinkageError) {
                failures++
                "failed" to "Native runtime could not load: ${failure.message}"
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                failures++
                "failed" to (failure.message ?: failure.javaClass.name)
            }
            results += buildJsonObject {
                put("name", name)
                put("status", status)
                detail?.let { put("detail", it) }
                put("millis", (System.nanoTime() - start) / 1_000_000)
            }
        }
        val directory = DataDirectories.resolve(args)
        DataDirectories.ensureWritable(directory)
        val temporary = Files.createTempDirectory(directory, "self-test-").toAbsolutePath().normalize()
        try {
            checkItem("data-dir") {
                DataDirectories.ensureWritable(directory)
                "Writable data directory: $directory"
            }
            checkItem("fonts") {
                val font = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames
                    .firstOrNull { java.awt.Font(it, java.awt.Font.PLAIN, 14).canDisplayUpTo("中文黎明界") == -1 }
                checkNotNull(font) { "No usable CJK font was found" }
                "CJK characters available in $font"
            }
            checkItem("resources") {
                val names = AppAssets().paths().map { "assets/$it" }
                require(names.isNotEmpty()) { "Empty asset manifest" }
                names.forEach { name -> require(javaClass.classLoader.getResource(name) != null) { "Missing asset: $name" } }
                val first = checkNotNull(javaClass.classLoader.getResource(names.first()))
                val packagedCount = if (first.protocol == "jar") {
                    val jar = (first.openConnection() as JarURLConnection).apply { useCaches = false }
                    jar.jarFile.use { file -> file.entries().asSequence().count { !it.isDirectory && it.name.startsWith("assets/") } }
                } else {
                    var root = Path.of(first.toURI())
                    repeat(names.first().split('/').size) { root = root.parent }
                    Files.walk(root.resolve("assets")).use { paths -> paths.filter(Files::isRegularFile).count().toInt() }
                }
                check(packagedCount == names.size) { "Asset count mismatch: $packagedCount versus ${names.size}" }
                val sample = java.util.Properties().apply { resource("desktop/sample.properties").inputStream().reader(Charsets.UTF_8).use { load(it) } }
                val png = sample.getProperty("path")
                val decoded = NativeBitmapCodec.decodeStream(resource(png).inputStream()) ?: error("Cannot decode packaged PNG")
                try { require(decoded.width == sample.getProperty("width").toInt() && decoded.height == sample.getProperty("height").toInt()); "${names.size} assets; $png ${decoded.width}x${decoded.height}" }
                finally { decoded.recycle() }
            }
            checkItem("ocr") {
                val bitmap = NativeBitmapCodec.decodeStream(resource("ocr/self-test.png").inputStream()) ?: error("Cannot decode OCR sample")
                val expected = resource("ocr/self-test.txt").toString(Charsets.UTF_8).trim()
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                val engine = OnnxOcrEngine()
                try {
                    engine.warmUp()
                    val ready = withTimeout(60_000) { engine.status.first { it is OcrEngineStatus.Ready || it is OcrEngineStatus.Failed } }
                    check(ready is OcrEngineStatus.Ready) { "OCR initialization: $ready" }
                    val text = CompletableDeferred<String?>()
                    engine.submit(bitmap.width, bitmap.height, pixels) { text.complete(it) }
                    val actual = withTimeout(30_000) { text.await() }?.trim()
                    check(actual == expected) { "OCR sample mismatch: expected '$expected', got '$actual'" }
                    "Models loaded; sample recognized as $expected"
                } finally { engine.close(); bitmap.recycle() }
            }
            checkItem("battle-model") {
                val location = resolveBattleBundleLocation("", directory)
                if (location.source == BattleBundleSource.UNRESOLVED) {
                    if (!System.getProperty("jpackage.app-path").isNullOrBlank()) {
                        error("Bundled battle model missing at ${location.path}")
                    }
                    throw Skipped("No battle model bundle at ${location.path}")
                }
                BattleOnnxBundle.load(location.path).use { bundle ->
                    val golden = Json.parseToJsonElement(Files.readString(location.path.resolve("golden_io.json"))).jsonObject
                    val firstCase = golden.getValue("cases").jsonArray.first().jsonObject
                    val sample = firstCase.getValue("sample").jsonObject
                    val owned = sample.getValue("owned_unit_ids").jsonArray.map { id ->
                        val unitId = id.jsonPrimitive.int
                        val unit = bundle.features.catalog.units.getValue(unitId)
                        BattleRosterUnit(
                            unitId,
                            LabyrinthRoleProfile(unitId.toString(), unitId.toString()),
                            unit.role,
                            unit.talent,
                        )
                    }
                    val context = BattleValueContext(
                        questId = sample.getValue("quest_id").jsonPrimitive.int,
                        area = sample.getValue("area").jsonPrimitive.int,
                        difficulty = sample.getValue("difficulty").jsonPrimitive.int,
                        ownedUnits = owned,
                        ruleContext = LabyrinthRoleDecisionContext(0),
                        relicIds = sample.getValue("relic_ids").jsonArray.map { it.jsonPrimitive.int },
                        markStacks = sample.getValue("mark_stacks").jsonArray.map { it.jsonPrimitive.int },
                        alphaRupee = sample["alpha_rupee"]?.jsonPrimitive?.intOrNull,
                        reviveAvailable = sample.getValue("revive_available").jsonPrimitive.boolean,
                    )
                    val team = sample.getValue("team_unit_ids").jsonArray.map { it.jsonPrimitive.int }
                    val pred = bundle.predict(listOf(bundle.features.row(context, team))).single()
                    val encoded = bundle.encodeContext(context)
                    val scored = bundle.scoreTeams(encoded, context, listOf(team)).single()
                    fun firstNumber(element: JsonElement): Double = when (element) {
                        is JsonArray -> firstNumber(element.first())
                        else -> element.jsonPrimitive.double
                    }
                    val expectedWin = firstNumber(
                        firstCase.getValue("tower_b").jsonObject.getValue("outputs").jsonObject
                            .getValue("outcome_probs"),
                    )
                    val sum = pred.pWin + pred.pTimeout + pred.pWipe
                    check(listOf(pred.pWin, pred.pTimeout, pred.pWipe, pred.damageMean, pred.damageLogStd, pred.winRemTime)
                        .all(Double::isFinite)) { "Non-finite battle prediction" }
                    check(abs(sum - 1.0) < 1e-4 && abs(pred.pWin - expectedWin) < 1e-3) {
                        "Golden prediction mismatch: pWin=${pred.pWin}, expected=$expectedWin, sum=$sum"
                    }
                    firstCase.getValue("tower_a").jsonObject.getValue("outputs").jsonObject["state_value"]?.let { expectedSv ->
                        val actualSv = requireNotNull(encoded.stateValue) { "Missing state_value output" }
                        val targetSv = firstNumber(expectedSv)
                        check(abs(actualSv - targetSv) < 1e-3) { "Golden state_value mismatch: actual=$actualSv, expected=$targetSv" }
                    }
                    val expectedCalibrated = bundle.calibrate(pred, context.questId)
                    check(abs(scored.pWin - expectedCalibrated.pWin) < 1e-4) {
                        "Calibrated scoreTeams mismatch: scored=${scored.pWin}, expected=${expectedCalibrated.pWin}"
                    }
                    "Loaded ${location.path.fileName} (${location.source.name}); pWin=${"%.4f".format(pred.pWin)}"
                }
            }
            checkItem("sqlite-bundled") {
                BundledSQLiteDriver().open(temporary.resolve("sqlite.db").toString()).use { connection ->
                    connection.prepare("select sqlite_version()").use { query -> check(query.step()); query.getText(0) }
                }
            }
            checkItem("room") {
                val context = AppContext(temporary.resolve("room").toFile())
                val databaseFile = context.dataDir.toPath().resolve("databases/${AppDatabase.FILE_NAME}")
                Files.createDirectories(databaseFile.parent)
                val schema = Json.parseToJsonElement(resource("desktop/schema-v1.json").decodeToString())
                    .jsonObject.getValue("database").jsonObject
                BundledSQLiteDriver().open(databaseFile.toString()).use { connection ->
                    for (element in schema.getValue("entities").jsonArray) {
                        val entity = element.jsonObject
                        val table = entity.getValue("tableName").jsonPrimitive.content
                        connection.execSQL(entity.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                        for (index in entity.getValue("indices").jsonArray) {
                            connection.execSQL(index.jsonObject.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                        }
                    }
                    for (query in schema.getValue("setupQueries").jsonArray) connection.execSQL(query.jsonPrimitive.content)
                    connection.execSQL("PRAGMA user_version = 1")
                    connection.execSQL("INSERT INTO accounts(alias,server_id,game_uid,credential_key,is_selected,created_at,updated_at) VALUES('migration-fixture','bilibili',NULL,'fixture',0,1,1)")
                }
                val database = AppDatabase.create(context)
                try {
                    check(database.accountDao().getFirst()?.alias == "migration-fixture")
                    val id = database.accountDao().insert(AccountEntity(alias = "self-test", serverId = "bilibili", gameUid = null, credentialKey = "fixture-only", isSelected = false, createdAt = 1, updatedAt = 1))
                    check(database.accountDao().getById(id)?.alias == "self-test")
                    check(database.accountDao().count() == 2)
                    "Schema 1 → 4; migration preserved data; insert/read passed"
                } finally { database.close() }
            }
            checkItem("dpapi") {
                if (!WindowsDpapi.available) throw Skipped("Windows only")
                val sample = "desktop-self-test-fixture".toByteArray()
                val entropy = "desktop-self-test-entropy".toByteArray()
                check(WindowsDpapi.unprotect(WindowsDpapi.protect(sample, entropy), entropy).contentEquals(sample))
                "Current Windows user encrypt/decrypt round trip passed"
            }
            checkItem("jna-kernel32") {
                if (!WindowsDpapi.available) throw Skipped("Windows only")
                PowerSaveController.verifyNativeSymbol()
                "SetThreadExecutionState resolved without invoking it"
            }
            checkItem("maatouch") {
                val bytes = resource("device/maatouch")
                val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                check(actual == "4ea8590cd0349ce900f39ab16ef3751dad2356286b465b4293f80f9858c995d0") { "MaaTouch resource checksum mismatch" }
                "MaaTouch v1.1.0 verified"
            }
            checkItem("tls") {
                val host = "line1-sdk-center-login-sh.biligame.net"
                try {
                    (SSLSocketFactory.getDefault().createSocket() as SSLSocket).use { socket ->
                        socket.soTimeout = 8_000
                        socket.sslParameters = SSLParameters().apply { endpointIdentificationAlgorithm = "HTTPS" }
                        socket.connect(InetSocketAddress(host, 443), 8_000)
                        socket.startHandshake()
                        "${socket.session.protocol}; handshake only, no HTTP request"
                    }
                } catch (failure: Exception) {
                    if (failure is UnknownHostException || failure is SocketTimeoutException || failure is ConnectException || failure is NoRouteToHostException) throw Skipped("Network unavailable: ${failure.javaClass.simpleName}")
                    throw failure
                }
            }
        } finally {
            check(temporary.startsWith(directory.toAbsolutePath().normalize()) && temporary.fileName.toString().startsWith("self-test-"))
            Files.walk(temporary).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } }
        }
        val index = args.indexOf("--report")
        val report = if (index >= 0) Path.of(args.getOrNull(index + 1) ?: error("--report requires a path")).toAbsolutePath() else directory.resolve("self-test-report.json")
        Files.createDirectories(report.parent)
        val output = buildJsonObject {
            put("version", AppVersion.name)
            put("timestamp", java.time.Instant.now().toString())
            put("passed", failures == 0)
            put("checks", JsonArray(results))
        }
        Files.writeString(report, Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), output))
        if (failures == 0) 0 else 1
    }
    private fun resource(name: String): ByteArray = checkNotNull(javaClass.classLoader.getResourceAsStream(name)) { "Missing resource $name" }.use { it.readBytes() }
}

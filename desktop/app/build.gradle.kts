import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose)
}
// jpackage requires a numeric base version; display labels and ZIPs keep the desktop suffix.
val desktopPackageVersion = project.version.toString().substringBefore('+').substringBefore('-')
kotlin { jvmToolchain(21) }
dependencies {
    implementation(project(":core")); implementation(project(":device")); implementation(project(":ocr")); implementation(project(":platform"))
    implementation(compose.desktop.currentOs); implementation(compose.material3)
    implementation(libs.onnx)
    testImplementation(libs.junit); testImplementation(libs.coroutines.test)
    testImplementation(compose.desktop.uiTestJUnit4)
}

tasks.withType<Test>().configureEach {
    systemProperty("limingjie.test.classpath", sourceSets["test"].runtimeClasspath.asPath)
}
tasks.test {
    inputs.dir(project(":core").layout.projectDirectory.dir("src/test/resources"))
    // Full UI tests open native Compose dialogs that share the Windows desktop focus.
    if (providers.gradleProperty("full").isPresent) maxParallelForks = 1
    exclude("**/*PackagedRuntimeTest*")
    for (key in listOf("limingjie.nn.bundle", "limingjie.nn.catalog")) {
        providers.systemProperty(key).orElse(providers.environmentVariable(key))
            .orElse(providers.environmentVariable(key.uppercase().replace('.', '_'))).orNull?.let { value ->
                val path = rootProject.file(value)
                systemProperty(key, path.absolutePath)
                inputs.files(path)
                if (key == "limingjie.nn.bundle") inputs.files(path.resolveSibling("feature_pack.json"))
            }
    }
}
val bundledBattleModelName = "r2b_cross_vpi_seed43"
val bundledBattleModelChecksums = mapOf(
    "tower_a.onnx" to "0830e2953d847a0acbc7c8e9fc8aa4c02ab6be1bcafa71096b508a8f29c1a108",
    "tower_b.onnx" to "4c7b6f240e44934e69b0996661ee08318cfa8dd81eb623fd65dde8f54b19217f",
    "manifest.json" to "30579a05c479d8eba7ff86d862ff4bc2fdbee3fc9b8a42ad85179e484db2899c",
    "golden_io.json" to "a06734db3ab4e33805cfd6c59928beaed21396e9975c1a05b41b5bb8bd1c2868",
    "feature_pack.json" to "5a1492aaef32d2588eb5e29a2a9ad740b73118a2965c11484dd841f4e57fded5",
    "eval_summary.json" to "47eeccdd765d596f40f5f666bc73dc37d059f1ba42d294bcd271fe58799ab039",
)

fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(1024 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

val syncBundledBattleModel by tasks.registering {
    group = "distribution"
    description = "Verifies and embeds the battle ONNX bundle into the Windows release app image."
    dependsOn("createReleaseDistributable")
    val explicitBundle = providers.gradleProperty("limingjieNnBundleDir")
        .orElse(providers.environmentVariable("LIMINGJIE_NN_BUNDLE"))
    val defaultBundle = rootProject.file("../../LimingjieNN/models/$bundledBattleModelName")
    val targetDir = layout.buildDirectory.dir("compose/binaries/main-release/app/LimingjieAssistant/models/$bundledBattleModelName")
    outputs.dir(targetDir)
    doLast {
        val sourceDir = explicitBundle.orNull?.let(::file) ?: defaultBundle
        check(sourceDir.isDirectory) {
            "Missing battle model bundle directory for $bundledBattleModelName: ${sourceDir.absolutePath}"
        }
        val destination = targetDir.get().asFile
        if (destination.exists()) destination.deleteRecursively()
        Files.createDirectories(destination.toPath())
        for ((name, expectedHash) in bundledBattleModelChecksums) {
            val sourceFile = sourceDir.resolve(name)
            check(sourceFile.isFile) { "Missing battle model file: ${sourceFile.absolutePath}" }
            val actualHash = sha256Hex(sourceFile)
            check(actualHash == expectedHash) {
                "Battle model checksum mismatch for $name: expected=$expectedHash actual=$actualHash"
            }
            Files.copy(sourceFile.toPath(), destination.resolve(name).toPath(), REPLACE_EXISTING)
        }
        sourceDir.resolve("SHA256SUMS.txt").takeIf(File::isFile)?.let { sums ->
            Files.copy(sums.toPath(), destination.resolve("SHA256SUMS.txt").toPath(), REPLACE_EXISTING)
        }
    }
}

val packagedRuntimeTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Check packaged worker isolation; reuse -PpackagedWorkerExecutable when supplied."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    include("**/*PackagedRuntimeTest*")
    val executable = providers.gradleProperty("packagedWorkerExecutable")
    if (!executable.isPresent) dependsOn(syncBundledBattleModel)
    systemProperty("limingjie.test.packagedWorker", executable
        .orElse(layout.buildDirectory.file("compose/binaries/main-release/app/LimingjieAssistant/LimingjieAssistant.exe")
            .map { it.asFile.absolutePath }).get())
    shouldRunAfter(tasks.test)
}
tasks.check {
    if (providers.gradleProperty("includePackagedRuntime").isPresent) dependsOn(packagedRuntimeTest)
}
val probe = sourceSets.create("probe") {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}
configurations[probe.implementationConfigurationName].extendsFrom(configurations.implementation.get())
kotlin.target.compilations.getByName("probe").associateWith(kotlin.target.compilations.getByName("main"))
tasks.register<JavaExec>("probeGraph") {
    group = "verification"
    description = "Explicit manual graph probe; connects to and launches the selected game"
    dependsOn(probe.classesTaskName)
    classpath = probe.runtimeClasspath
    mainClass.set("com.landosol.toolbox.desktop.app.LiveGraphReadOnlyProbeKt")
    args(providers.gradleProperty("probeAdb").orElse("").get(), providers.gradleProperty("probeSerial").orElse("").get(),
        providers.gradleProperty("probeOutput").orElse("").get())
}
compose.desktop {
    application {
        mainClass = "com.landosol.toolbox.desktop.app.MainKt"
        jvmArgs += project.file("src/main/resources/desktop/jvm-options.txt").readLines()
            .map(String::trim).filter { it.isNotEmpty() && !it.startsWith('#') }
        buildTypes.release.proguard.isEnabled = false
        nativeDistributions {
            packageName = "LimingjieAssistant"
            packageVersion = desktopPackageVersion
            includeAllModules = true
            windows { iconFile.set(project.file("src/main/resources/desktop/app.ico")) }
        }
    }
}

fun runtimeEntry(source: ZipEntry) = ZipEntry(source.name).also { it.time = source.time }

/** Keep the original Java API, notices and Windows x64 native code in multi-platform JARs. */
fun windowsRuntimeJar(source: File, destination: File): Int = ZipFile(source).use { jar ->
    val entries = jar.entries().asSequence().toList()
    val nativeExtensions = listOf(".dll", ".so", ".dylib", ".jnilib")
    val otherJnaRoots = entries.map { it.name }.filter { name ->
        name.startsWith("com/sun/jna/") && nativeExtensions.any(name::endsWith) &&
            !name.startsWith("com/sun/jna/win32-x86-64/")
    }.map { it.substringBeforeLast('/') + "/" }.toSet()
    val removed = entries.filter { entry ->
        val name = entry.name
        name.endsWith(".pdb", ignoreCase = true) ||
            (name.startsWith("ai/onnxruntime/native/") && name != "ai/onnxruntime/native/" &&
                !name.startsWith("ai/onnxruntime/native/win-x64/")) ||
            (name.startsWith("natives/") && name != "natives/" &&
                !name.startsWith("natives/windows_x64/")) ||
            otherJnaRoots.any(name::startsWith)
    }.map { it.name }.toSet()
    if (removed.isEmpty()) return@use 0
    check(entries.none { entry -> listOf(".SF", ".RSA", ".DSA", ".EC").any { entry.name.uppercase().endsWith(it) } }) {
        "Cannot filter a signed runtime JAR: ${source.name}"
    }
    ZipOutputStream(destination.outputStream().buffered()).use { output ->
        output.setLevel(Deflater.BEST_COMPRESSION)
        entries.filterNot { it.name in removed }.forEach { entry ->
            output.putNextEntry(runtimeEntry(entry))
            if (!entry.isDirectory) jar.getInputStream(entry).use { it.copyTo(output) }
            output.closeEntry()
        }
    }
    removed.size
}

fun windowsPortableArchive(archive: File, temporary: File) {
    val rebuilt = temporary.resolve("windows-portable.zip")
    val originalJar = temporary.resolve("native-source.jar")
    val filteredJar = temporary.resolve("native-windows.jar")
    try {
        ZipFile(archive).use { source ->
            ZipOutputStream(rebuilt.outputStream().buffered()).use { output ->
                output.setLevel(Deflater.BEST_COMPRESSION)
                source.entries().asSequence().forEach { entry ->
                    output.putNextEntry(runtimeEntry(entry))
                    val name = entry.name.substringAfterLast('/')
                    val runtime = listOf("onnxruntime-", "sqlite-bundled-jvm-", "jna-").any(name::startsWith)
                    if (!entry.isDirectory && entry.name.contains("/app/") && name.endsWith(".jar") && runtime) {
                        source.getInputStream(entry).use { input -> originalJar.outputStream().use { input.copyTo(it) } }
                        val removed = windowsRuntimeJar(originalJar, filteredJar)
                        val selected = if (removed > 0) filteredJar else originalJar
                        selected.inputStream().use { it.copyTo(output) }
                        if (removed > 0) println("Windows runtime: $name, ${originalJar.length()} -> ${selected.length()} bytes ($removed unused entries removed)")
                    } else if (!entry.isDirectory) {
                        source.getInputStream(entry).use { it.copyTo(output) }
                    }
                    output.closeEntry()
                }
            }
        }
        Files.move(rebuilt.toPath(), archive.toPath(), REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(originalJar.toPath())
        Files.deleteIfExists(filteredJar.toPath())
        Files.deleteIfExists(rebuilt.toPath())
    }
}

val portableName = "LimingjieAssistant-desktop-${project.version}-win-x64.zip"
val portableChecksum = layout.buildDirectory.file("dist/$portableName.sha256")
tasks.register<Zip>("packagePortableZip") {
    group = "distribution"
    description = "Builds the Windows app image and portable ZIP with runtime, notices, and checksum."
    dependsOn("syncBundledBattleModel")
    archiveFileName.set(portableName)
    destinationDirectory.set(layout.buildDirectory.dir("dist"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    isZip64 = true
    from(layout.buildDirectory.dir("compose/binaries/main-release/app/LimingjieAssistant")) { into("LimingjieAssistant") }
    from(listOf(rootProject.file("../docs/USER-GUIDE.md"), rootProject.file("../LICENSE"), rootProject.file("../THIRD_PARTY_NOTICES.md"))) { into("LimingjieAssistant") }
    from(rootProject.file("licenses")) { into("LimingjieAssistant/licenses") }
    from(rootProject.file("device/licenses")) { into("LimingjieAssistant/licenses/MaaTouch") }
    from(rootProject.file("ocr/licenses")) { into("LimingjieAssistant/licenses/OCR") }
    from(rootProject.file("ocr/MODELS.md")) { into("LimingjieAssistant/licenses/OCR") }
    from(project.file("src/main/resources/desktop/portable.flag")) { into("LimingjieAssistant") }
    outputs.file(portableChecksum)
    doFirst {
        check(System.getProperty("os.name").startsWith("Windows")) { "Portable Windows ZIP must be built on Windows" }
        check(layout.buildDirectory.file("compose/binaries/main-release/app/LimingjieAssistant/LimingjieAssistant.exe").get().asFile.isFile) { "jpackage app-image is missing" }
        check(layout.buildDirectory.file("compose/binaries/main-release/app/LimingjieAssistant/models/$bundledBattleModelName/manifest.json").get().asFile.isFile) {
            "Bundled battle model $bundledBattleModelName is missing from app image"
        }
        listOf("../docs/USER-GUIDE.md", "../LICENSE", "../THIRD_PARTY_NOTICES.md", "licenses/DEPENDENCIES.md", "ocr/MODELS.md").forEach {
            check(rootProject.file(it).isFile) { "Missing distribution notice: $it" }
        }
        val inventory = rootProject.file("licenses/DEPENDENCIES.md").readText()
        configurations.getByName("runtimeClasspath").resolvedConfiguration.resolvedArtifacts.forEach { artifact ->
            val module = artifact.moduleVersion.id
            if (module.group != "com.landosol.toolbox.desktop") {
                check(inventory.contains("${module.group}:${artifact.name}:${module.version}")) {
                    "Missing runtime license inventory entry: ${module.group}:${artifact.name}:${module.version}"
                }
            }
        }
    }
    doLast {
        windowsPortableArchive(archiveFile.get().asFile, temporaryDir)
        val digest = MessageDigest.getInstance("SHA-256")
        archiveFile.get().asFile.inputStream().buffered().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) { val read = input.read(buffer); if (read < 0) break; digest.update(buffer, 0, read) }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        portableChecksum.get().asFile.writeText("$hash  $portableName\n")
    }
}

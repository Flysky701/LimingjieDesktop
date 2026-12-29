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
val packagingTools by configurations.creating
dependencies {
    implementation(project(":core")); implementation(project(":device")); implementation(project(":ocr")); implementation(project(":platform"))
    implementation(compose.desktop.currentOs); implementation(compose.material3)
    implementation(libs.onnx)
    packagingTools("org.ow2.asm:asm:9.8")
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
val bundledBattleModelName = "r4_cn_set_v3_a128_b128_s45"
val bundledBattleModelChecksums = mapOf(
    "tower_a.onnx" to "8d0334575a45c9baf658c0e25ecb5f852a0929eacc9b43812b8d248c8355bf59",
    "tower_b.onnx" to "ddbe57842855e1e4b1c78e12cf6983d61d61193e10ac9321385e08d0a04d863c",
    "manifest.json" to "35ac630e5fa9d93ccf584013da44854dd51f5c94173a50628d6f47dfeb78b13b",
    "golden_io.json" to "04e69749da0b3cbf04fac6a1329a66c805db1906084aaf85430a58994d7a6908",
    "feature_pack.json" to "e6f8bde87eb63ce605ded65735ea6540421cbc894d348ecf34490aa64553b3be",
    "eval_summary.json" to "fd120e49dd3fe56ffb88bfe7eddbce34ee02e25542dea32806f7685e97ea8dc1",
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
    val modelsDir = layout.buildDirectory.dir("compose/binaries/main-release/app/LimingjieAssistant/models")
    val targetDir = modelsDir.map { it.dir(bundledBattleModelName) }
    inputs.property("bundledBattleModelName", bundledBattleModelName)
    inputs.property("bundledBattleModelChecksums", bundledBattleModelChecksums)
    outputs.dir(modelsDir)
    doLast {
        val sourceDir = explicitBundle.orNull?.let(::file) ?: defaultBundle
        check(sourceDir.isDirectory) {
            "Missing battle model bundle directory for $bundledBattleModelName: ${sourceDir.absolutePath}"
        }
        val modelsRoot = modelsDir.get().asFile
        if (modelsRoot.exists()) modelsRoot.deleteRecursively()
        val destination = targetDir.get().asFile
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

val optimizedAppImageDir = layout.buildDirectory.dir("compose/binaries/main-release/portable/LimingjieAssistant")

val optimizeReleaseAppImage by tasks.registering(JavaExec::class) {
    group = "distribution"
    description = "Produces the size-, memory-, and startup-optimized Windows x64 portable app image."
    dependsOn(syncBundledBattleModel)
    val sourceImageDir = layout.buildDirectory.dir("compose/binaries/main-release/app/LimingjieAssistant")
    val optimizerSource = layout.projectDirectory.file("src/packaging/ReleasePackageOptimizer.java")
    val jdk21Home = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) }
        .map { it.metadata.installationPath.asFile.absolutePath }
    inputs.file(optimizerSource)
    inputs.dir(sourceImageDir)
    outputs.dir(optimizedAppImageDir)
    classpath(configurations.runtimeClasspath, packagingTools)
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    jvmArgs("-Xverify:all")
    mainClass.set(optimizerSource.asFile.absolutePath)
    doFirst {
        val src = sourceImageDir.get().asFile
        val dst = optimizedAppImageDir.get().asFile
        if (dst.exists()) dst.deleteRecursively()
        src.copyRecursively(dst, overwrite = true)
        systemProperty("skiko.library.path", dst.resolve("app").absolutePath)
        args = listOf(dst.absolutePath, bundledBattleModelName, jdk21Home.get())
    }
}

val packagedRuntimeTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Check packaged worker isolation; reuse -PpackagedWorkerExecutable when supplied."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    include("**/*PackagedRuntimeTest*")
    val executable = providers.gradleProperty("packagedWorkerExecutable")
    if (!executable.isPresent) dependsOn(optimizeReleaseAppImage)
    systemProperty("limingjie.test.packagedWorker", executable
        .orElse(optimizedAppImageDir.map { it.file("LimingjieAssistant.exe").asFile.absolutePath }).get())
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
        buildTypes.release.proguard {
            // 7.6.1 emits invalid stack maps when a local reuses the second slot of a double/long.
            // Feed compiler frames to the packager for every module and dependency.
            isEnabled.set(false)
            version.set("7.6.1")
            obfuscate.set(false)
            optimize.set(false)
            configurationFiles.from(project.file("proguard-rules.pro"))
        }
        nativeDistributions {
            packageName = "LimingjieAssistant"
            packageVersion = desktopPackageVersion
            includeAllModules = false
            modules(
                "java.desktop",
                "java.logging",
                "jdk.httpserver",
                "jdk.unsupported",
                "jdk.crypto.ec",
                "jdk.crypto.mscapi",
                "jdk.charsets",
            )
            windows { iconFile.set(project.file("src/main/resources/desktop/app.ico")) }
        }
    }
}

fun runtimeEntry(source: ZipEntry) = ZipEntry(source.name).also { it.time = source.time }

fun recompressZipBest(archive: File, temporary: File) {
    val rebuilt = temporary.resolve("windows-portable.zip")
    try {
        ZipFile(archive).use { source ->
            ZipOutputStream(rebuilt.outputStream().buffered()).use { output ->
                output.setLevel(Deflater.BEST_COMPRESSION)
                source.entries().asSequence().forEach { entry ->
                    output.putNextEntry(runtimeEntry(entry))
                    if (!entry.isDirectory) {
                        source.getInputStream(entry).use { it.copyTo(output) }
                    }
                    output.closeEntry()
                }
            }
        }
        Files.move(rebuilt.toPath(), archive.toPath(), REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(rebuilt.toPath())
    }
}

val portableName = "LimingjieAssistant-desktop-${project.version}-win-x64.zip"
val portableChecksum = layout.buildDirectory.file("dist/$portableName.sha256")
// Gitee Release single-attachment limit is 100,000,000 bytes (100 MB decimal).
val maxPortableZipBytes = 100_000_000L
tasks.register<Zip>("packagePortableZip") {
    group = "distribution"
    description = "Builds the optimized Windows app image and portable ZIP with runtime, notices, and checksum."
    dependsOn(optimizeReleaseAppImage)
    archiveFileName.set(portableName)
    destinationDirectory.set(layout.buildDirectory.dir("dist"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    isZip64 = true
    from(optimizedAppImageDir) { into("LimingjieAssistant") }
    from(listOf(rootProject.file("../docs/USER-GUIDE.md"), rootProject.file("../LICENSE"), rootProject.file("../THIRD_PARTY_NOTICES.md"))) { into("LimingjieAssistant") }
    from(rootProject.file("licenses")) { into("LimingjieAssistant/licenses") }
    from(rootProject.file("device/licenses")) { into("LimingjieAssistant/licenses/MaaTouch") }
    from(rootProject.file("ocr/licenses")) { into("LimingjieAssistant/licenses/OCR") }
    from(rootProject.file("ocr/MODELS.md")) { into("LimingjieAssistant/licenses/OCR") }
    from(project.file("src/main/resources/desktop/portable.flag")) { into("LimingjieAssistant") }
    outputs.file(portableChecksum)
    doFirst {
        check(System.getProperty("os.name").startsWith("Windows")) { "Portable Windows ZIP must be built on Windows" }
        check(optimizedAppImageDir.get().file("LimingjieAssistant.exe").asFile.isFile) { "jpackage app-image is missing" }
        check(optimizedAppImageDir.get().file("models/$bundledBattleModelName/manifest.json").asFile.isFile) {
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
        val archive = archiveFile.get().asFile
        recompressZipBest(archive, temporaryDir)
        val sizeBytes = archive.length()
        logger.lifecycle(
            "Portable ZIP size: {} bytes ({} MB decimal / {} MiB), limit < {} bytes",
            sizeBytes,
            "%.2f".format(sizeBytes / 1_000_000.0),
            "%.2f".format(sizeBytes / (1024.0 * 1024.0)),
            maxPortableZipBytes,
        )
        check(sizeBytes < maxPortableZipBytes) {
            "Portable ZIP exceeds 100 MB (100,000,000 bytes) release limit: $sizeBytes bytes (${archive.name})"
        }
        val digest = MessageDigest.getInstance("SHA-256")
        archive.inputStream().buffered().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) { val read = input.read(buffer); if (read < 0) break; digest.update(buffer, 0, read) }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        portableChecksum.get().asFile.writeText("$hash  $portableName\n")
    }
}

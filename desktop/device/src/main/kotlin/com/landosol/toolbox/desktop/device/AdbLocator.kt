package com.landosol.toolbox.desktop.device

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.time.Duration
import java.util.zip.ZipInputStream

object AdbLocator {
    internal fun emulatorCommands(): List<Path> = ProcessHandle.allProcesses().use { processes ->
        processes.map { it.info().command().orElse("") }
            .filter {
                it.isNotBlank() &&
                    Regex("mumu|nemu|ldplayer|dnplayer|ldvbox|leidian|bluestacks|hd-player|nox|memu", RegexOption.IGNORE_CASE)
                        .containsMatchIn(it)
            }
            .map { Path.of(it) }.toList()
    }

    private val genericParentNames = setOf("program files", "program files (x86)", "users", "windows", "programdata")

    internal fun isGenericSystemDirectory(path: Path): Boolean {
        val normalized = path.toAbsolutePath().normalize()
        if (normalized.parent == null) return true // Drive or filesystem root
        return normalized.fileName?.toString()?.lowercase() in genericParentNames
    }

    internal fun vendorCandidates(commands: List<Path>): List<Path> = commands.flatMap { command ->
        val pathText = command.toString()
        val isMuMu = Regex("mumu|nemu", RegexOption.IGNORE_CASE).containsMatchIn(pathText)
        val isLdPlayer = Regex("ldplayer|dnplayer|ldvbox|leidian", RegexOption.IGNORE_CASE).containsMatchIn(pathText)
        val isBlueStacks = Regex("bluestacks|hd-player", RegexOption.IGNORE_CASE).containsMatchIn(pathText)
        val isNox = Regex("nox", RegexOption.IGNORE_CASE).containsMatchIn(pathText)
        val isMemu = Regex("memu", RegexOption.IGNORE_CASE).containsMatchIn(pathText)
        val maxDepth = when {
            isMuMu -> 4
            isLdPlayer -> 3
            isBlueStacks || isNox || isMemu -> 2
            else -> 3
        }
        val ancestors = generateSequence(command.toAbsolutePath().normalize().parent) { it.parent }
            .take(maxDepth)
            .takeWhile { !isGenericSystemDirectory(it) }
            .toList()
        ancestors.flatMap { root ->
            buildList {
                when {
                    isMuMu -> {
                        add(root.resolve("adb.exe"))
                        add(root.resolve("shell/adb.exe"))
                        add(root.resolve("nx_main/adb.exe"))
                        add(root.resolve("vmonitor/bin/adb.exe"))
                        val nxDevice = root.resolve("nx_device")
                        if (Files.isDirectory(nxDevice)) {
                            runCatching {
                                Files.list(nxDevice).use { children ->
                                    children.filter(Files::isDirectory)
                                        .sorted(
                                            compareByDescending<Path> { it.fileName?.toString()?.toDoubleOrNull() ?: Double.NEGATIVE_INFINITY }
                                                .thenByDescending { it.fileName?.toString().orEmpty() },
                                        )
                                        .forEach { versionDir -> add(versionDir.resolve("shell/adb.exe")) }
                                }
                            }
                        }
                    }
                    isBlueStacks -> {
                        add(root.resolve("HD-Adb.exe"))
                        add(root.resolve("adb.exe"))
                    }
                    isNox -> {
                        add(root.resolve("nox_adb.exe"))
                        add(root.resolve("bin/adb.exe"))
                        add(root.resolve("adb.exe"))
                    }
                    isMemu -> {
                        add(root.resolve("adb.exe"))
                        add(root.resolve("bin/adb.exe"))
                    }
                    else -> {
                        add(root.resolve("adb.exe"))
                        add(root.resolve("shell/adb.exe"))
                    }
                }
            }
        }
    }.map { it.toAbsolutePath().normalize() }.distinct()

    suspend fun find(configuredPath: String? = null, downloadedDirectory: Path? = null): AdbLocation? = withContext(Dispatchers.IO) {
        resolve(configuredPath, { automaticCandidates(downloadedDirectory) }) { path ->
            ProcessAdbExecutor(path.toString()).use { runner ->
                (runner.execute(listOf("version"), timeoutMillis = 3000) as? AdbResult.Success)?.text()
            }
        }
    }

    /** A nonblank setting is an explicit selection; invalid selections must not silently use another ADB. */
    internal suspend fun resolve(
        configuredPath: String?,
        automaticCandidates: suspend () -> List<Pair<Path, String>>,
        version: suspend (Path) -> String?,
    ): AdbLocation? {
        val selected = configuredPath?.trim()?.takeIf { it.isNotEmpty() }
        val candidates = if (selected != null) {
            val path = try { Path.of(selected) } catch (_: InvalidPathException) { return null }
            listOf(path to "用户指定")
        } else automaticCandidates()
        for ((path, source) in candidates.distinctBy { it.first.toAbsolutePath().normalize() }) {
            if (!Files.isRegularFile(path)) continue
            val output = version(path)
            if (output != null && output.contains("Android Debug Bridge")) return AdbLocation(path.toString(), source, output.trim())
        }
        return null
    }

    private suspend fun automaticCandidates(downloadedDirectory: Path?): List<Pair<Path, String>> {
        val candidates = mutableListOf<Pair<Path, String>>()
        candidates += vendorCandidates(emulatorCommands()).map { it to "模拟器自带" }
        if (System.getProperty("os.name").startsWith("Windows")) {
            ProcessAdbExecutor("reg.exe").use { registry ->
                val result = registry.execute(listOf("query", "HKCU\\Software\\leidian\\ldplayer9", "/v", "InstallDir"), timeoutMillis = 3000)
                if (result is AdbResult.Success) Regex("InstallDir\\s+REG_SZ\\s+(.+)").find(result.text())?.groupValues?.get(1)?.trim()?.let { candidates += Path.of(it).resolve("adb.exe") to "雷电注册表" }
            }
        }
        val executableName = if (System.getProperty("os.name").startsWith("Windows")) "adb.exe" else "adb"
        candidates += System.getenv("PATH").orEmpty().split(java.io.File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it).resolve(executableName) to "PATH" }
        downloadedDirectory?.let { candidates += it.resolve(executableName) to "已下载 platform-tools" }
        return candidates
    }

    /** Explicit user action only. Official ADB is downloaded into the application's data directory. */
    suspend fun downloadPlatformTools(dataDirectory: Path): AdbLocation = withContext(Dispatchers.IO) {
        val target = dataDirectory.resolve("tools/platform-tools")
        Files.createDirectories(target)
        val request = HttpRequest.newBuilder(URI("https://dl.google.com/android/repository/platform-tools-latest-windows.zip"))
            .timeout(Duration.ofMinutes(3)).GET().build()
        val response = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(20)).build()
            .send(request, HttpResponse.BodyHandlers.ofInputStream())
        if (response.statusCode() != 200) { response.body().close(); throw DeviceOperationException("platform-tools 下载失败（HTTP ${response.statusCode()}）") }
        val required = setOf("adb.exe", "AdbWinApi.dll", "AdbWinUsbApi.dll")
        val extracted = mutableSetOf<String>()
        ZipInputStream(response.body()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name.removePrefix("platform-tools/")
                if (!entry.isDirectory && entry.name == "platform-tools/$name" && name in required) {
                    Files.newOutputStream(target.resolve(name)).use { zip.copyTo(it) }
                    extracted += name
                }
                zip.closeEntry()
            }
        }
        if (extracted != required) throw DeviceOperationException("platform-tools 压缩包缺少所需文件")
        val path = target.resolve("adb.exe")
        ProcessAdbExecutor(path.toString()).use { runner ->
            val version = runner.execute(listOf("version"), timeoutMillis = 3000).requireSuccess().text().trim()
            if (!version.contains("Android Debug Bridge")) throw DeviceOperationException("下载的 adb 无法通过版本检查")
            Files.writeString(target.resolve("version.txt"), version)
            AdbLocation(path.toString(), "已下载 platform-tools", version)
        }
    }
}

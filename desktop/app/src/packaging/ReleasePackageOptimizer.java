import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarFile;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import kotlinx.serialization.json.Json;
import kotlinx.serialization.json.JsonArray;
import kotlinx.serialization.json.JsonElement;
import kotlinx.serialization.json.JsonElementKt;
import kotlinx.serialization.json.JsonObject;
import kotlinx.serialization.json.JsonPrimitive;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.jetbrains.skia.Bitmap;
import org.jetbrains.skia.Canvas;
import org.jetbrains.skia.Codec;
import org.jetbrains.skia.ColorAlphaType;
import org.jetbrains.skia.ColorType;
import org.jetbrains.skia.Data;
import org.jetbrains.skia.EncodedImageFormat;
import org.jetbrains.skia.FilterMipmap;
import org.jetbrains.skia.FilterMode;
import org.jetbrains.skia.Image;
import org.jetbrains.skia.ImageInfo;
import org.jetbrains.skia.MipmapMode;
import org.jetbrains.skia.Paint;
import org.jetbrains.skia.Rect;
import org.jetbrains.skia.Surface;

/**
 * Build-only optimizer for the Windows x64 release app image.
 *
 * Performs:
 * 1. Removes unused runtime build artifacts (runtime/lib/jvm.lib).
 * 2. Strips non-Windows native libraries from JARs and extracts Windows x64 DLLs directly
 *    to app/ so Supervisor & Worker JVMs share OS-mapped DLL pages with zero temp extraction.
 * 3. Prunes runtime-unused assets (442 non-UI character icon variants and unreferenced vision
 *    files/docs), re-encodes the 358 UI-only 36dp character portraits as 72x72 WebP, losslessly
 *    optimizes vision templates (verified pixel-for-pixel / exact luminance), and regenerates
 *    assets-manifest.txt and sample.properties.
 * 4. Strips runtime-unused @kotlin.Metadata annotations from packaged .class files (app has zero
 *    kotlin-reflect dependency), shrinking JAR size and JVM Metaspace footprint, and writes JAR
 *    entries as STORED so HotSpot reads classes without per-entry inflation while the outer
 *    portable ZIP shares one Deflate window across all classes (~10 MB smaller ZIP).
 * 5. Converts FP32 ONNX model weights (OCR and bundled Battle NN) to FP16 initializers with
 *    Cast(to=FLOAT) nodes (constant-folded by ORT at load time -> FP32 compute speed unchanged),
 *    slims bundled golden_io.json to the self-test case, minifies feature_pack.json (preserving
 *    canonical catalog_sha256), and updates packaged manifest checksums.
 */
public final class ReleasePackageOptimizer {
    private static final String ASSET_PACK_PREFIX = "assets/resource-packs/cn-bilibili/";
    private static final int PORTRAIT_SIZE = 72;
    private static final int PORTRAIT_WEBP_QUALITY = 85;
    private static final int MIN_FP16_ELEMENTS = 16;
    private static final String RUNTIME_MODULES =
        "java.base,java.desktop,java.logging,jdk.httpserver,jdk.unsupported,jdk.crypto.ec,jdk.crypto.mscapi,jdk.charsets";

    private static final Map<String, String> EXPECTED_OCR_HASHES = Map.of(
        "ocr/ch_PP-OCRv5_det_mobile.onnx", "4d97c44a20d30a81aad087d6a396b08f786c4635742afc391f6621f5c6ae78ae",
        "ocr/ch_PP-OCRv5_rec_mobile_ctc.onnx", "3f650d0b5b20e6e059c15b590fbf0bcc8459adc088592bc0435f74eae4015cf5"
    );

    private static final Set<String> UNREFERENCED_VISION_FILES = Set.of(
        "vision/labyrinth.bmp",
        "vision/guild_nightmare.bmp",
        "vision/ticket_owned.bmp",
        "vision/guild_saren.bmp",
        "vision/guild_gourmet.bmp",
        "vision/guild_labilins.bmp",
        "vision/guild_dawnstar.bmp",
        "vision/battle_confirm.bmp",
        "vision/battle_in_progress/battle_auto_button.png",
        "vision/guild_confirm.bmp",
        "vision/labyrinth_start.bmp",
        "vision/initial_role_reward/initial_role_reward_remaining_once.png",
        "vision/node_map_view_left.png"
    );

    private static final Map<String, String> EXTRACTED_WINDOWS_DLLS = Map.of(
        "ai/onnxruntime/native/win-x64/onnxruntime.dll", "onnxruntime.dll",
        "ai/onnxruntime/native/win-x64/onnxruntime4j_jni.dll", "onnxruntime4j_jni.dll",
        "natives/windows_x64/sqliteJni.dll", "sqliteJni.dll",
        "com/sun/jna/win32-x86-64/jnidispatch.dll", "jnidispatch.dll"
    );

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && "--convert-onnx".equals(args[0])) {
            Path src = Path.of(args[1]);
            byte[] converted = OnnxFp16Converter.convert(Files.readAllBytes(src));
            Files.write(src, converted);
            return;
        }
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: ReleasePackageOptimizer <appImageDir> <battleModelName>");
        }
        Path imageDir = Path.of(args[0]).toAbsolutePath().normalize();
        String battleModelName = args[1];
        Path jdkHome = args.length >= 3 ? Path.of(args[2]).toAbsolutePath().normalize() : null;
        Path appDir = imageDir.resolve("app");
        Path runtimeDir = imageDir.resolve("runtime");

        // 1. Rebuild minimal JDK runtime with constant string sharing (--compress=1: saves ~19 MiB disk + ~1.4 MiB ZIP
        //    with zero per-class deflate overhead) and drop unused C++ import library jvm.lib.
        if (jdkHome != null) {
            rebuildCompactRuntime(jdkHome, runtimeDir);
        }
        Files.deleteIfExists(runtimeDir.resolve("lib/jvm.lib"));

        // 2 & 3 & 4a. Optimize every JAR in app/.
        Set<String> removedJars = new HashSet<>();
        Set<String> extractedDllNames = new HashSet<>();
        List<Path> jars = new ArrayList<>();
        try (var stream = Files.list(appDir)) {
            stream.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar"))
                .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                .forEach(jars::add);
        }

        for (Path jarPath : jars) {
            boolean keepJar = optimizeJar(jarPath, appDir, extractedDllNames);
            if (!keepJar) {
                Files.deleteIfExists(jarPath);
                removedJars.add(jarPath.getFileName().toString());
            }
        }
        verifyApplicationClasses(jars.stream().filter(Files::isRegularFile).toList());

        // Verify all expected Windows x64 DLLs were extracted to app/.
        for (String dll : EXTRACTED_WINDOWS_DLLS.values()) {
            if (!Files.isRegularFile(appDir.resolve(dll))) {
                throw new IllegalStateException("Expected Windows native DLL missing after optimization: " + dll);
            }
        }

        // Update LimingjieAssistant.cfg: drop deleted empty JARs and add native library paths.
        updateLauncherConfig(appDir.resolve("LimingjieAssistant.cfg"), removedJars);

        // 4b. Optimize bundled battle model directory if present.
        Path modelDir = imageDir.resolve("models").resolve(battleModelName);
        if (Files.isDirectory(modelDir)) {
            optimizeBattleModelDir(modelDir);
        }
    }

    private static void verifyApplicationClasses(List<Path> jars) throws Exception {
        List<URL> urls = new ArrayList<>();
        for (Path jar : jars) urls.add(jar.toUri().toURL());
        // The optimizer's own classpath contains the original classes. Only link against the image.
        try (var loader = new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader())) {
            int verified = 0;
            for (Path path : jars) {
                try (var jar = new JarFile(path.toFile(), false, JarFile.OPEN_READ, Runtime.version())) {
                    for (var entries = jar.versionedStream().iterator(); entries.hasNext();) {
                        String name = entries.next().getName();
                        if (name.startsWith("com/landosol/toolbox/") && name.endsWith(".class")) {
                            String binaryName = name.substring(0, name.length() - 6).replace('/', '.');
                            // Force HotSpot verification without running static initializers.
                            Class.forName(binaryName, false, loader).getDeclaredConstructors();
                            verified++;
                        }
                    }
                }
            }
            if (verified == 0) throw new IllegalStateException("No application classes in the release image");
            System.out.println("Verified packaged application classes: " + verified);
        }
    }

    private static boolean optimizeJar(Path jarPath, Path appDir, Set<String> extractedDllNames) throws Exception {
        long beforeSize = Files.size(jarPath);
        Path tempJar = jarPath.resolveSibling(jarPath.getFileName().toString() + ".opt.tmp");
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            List<ZipEntry> entries = new ArrayList<>();
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) entries.add(en.nextElement());
            boolean hasCoreAssets = entries.stream().anyMatch(e -> e.getName().equals("desktop/assets-manifest.txt"));
            boolean hasOcrModels = entries.stream().anyMatch(e -> e.getName().equals("ocr/ch_PP-OCRv5_rec_mobile_ctc.onnx"));

            // Check if JAR is effectively empty (no classes and no meaningful resources).
            boolean hasPayload = entries.stream().anyMatch(e ->
                !e.isDirectory() && !e.getName().equals("META-INF/MANIFEST.MF") && !e.getName().endsWith(".kotlin_module"));
            if (!hasPayload && !hasCoreAssets && !hasOcrModels) {
                System.out.println("Removed empty JAR: " + jarPath.getFileName());
                return false;
            }

            // Verify unsigned before rewriting if modifying.
            for (ZipEntry e : entries) {
                String upper = e.getName().toUpperCase(Locale.ROOT);
                if (upper.endsWith(".SF") || upper.endsWith(".RSA") || upper.endsWith(".DSA") || upper.endsWith(".EC")) {
                    throw new IllegalStateException("Cannot optimize signed JAR: " + jarPath.getFileName());
                }
            }

            Set<String> uiCharacterIcons = hasCoreAssets ? computeUiCharacterIconFiles(zip) : Set.of();
            Set<String> otherJnaRoots = findOtherJnaRoots(entries);

            TreeSet<String> keptAssets = new TreeSet<>();
            String sampleAssetPath = null;
            int sampleWidth = -1;
            int sampleHeight = -1;
            int removedEntries = 0;

            try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(tempJar))) {
                for (ZipEntry entry : entries) {
                    String name = entry.getName();
                    if (entry.isDirectory()) continue;

                    // Extract Windows x64 native DLLs directly into app/.
                    String extractedDll = EXTRACTED_WINDOWS_DLLS.get(name);
                    if (extractedDll != null) {
                        Path target = appDir.resolve(extractedDll);
                        try (InputStream in = zip.getInputStream(entry)) {
                            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                        }
                        extractedDllNames.add(extractedDll);
                        removedEntries++;
                        continue;
                    }

                    // Strip non-Windows native libraries and debug symbols.
                    if (isUnusedNativeEntry(name, otherJnaRoots)) {
                        removedEntries++;
                        continue;
                    }

                    // Core asset pruning & optimization.
                    if (hasCoreAssets) {
                        if (name.equals("desktop/assets-manifest.txt") || name.equals("desktop/sample.properties")) {
                            continue; // Regenerated below.
                        }
                        if (name.startsWith(ASSET_PACK_PREFIX)) {
                            String rel = name.substring(ASSET_PACK_PREFIX.length());
                            if (rel.startsWith("icons/characters/") && !uiCharacterIcons.contains(rel)) {
                                removedEntries++;
                                continue;
                            }
                            if (rel.startsWith("vision/") && (rel.endsWith(".md") || UNREFERENCED_VISION_FILES.contains(rel))) {
                                removedEntries++;
                                continue;
                            }
                            byte[] raw = readEntry(zip, entry);
                            byte[] payload = raw;
                            if (rel.startsWith("icons/characters/")) {
                                payload = encodeUiPortraitWebp(raw);
                            } else if (rel.startsWith("vision/") && (rel.endsWith(".bmp") || rel.endsWith(".png"))) {
                                // Entry anchor templates are matched solely by GradientTemplateMatcher (luminance + alpha).
                                // Node templates and link-choice element templates retain exact full RGB color.
                                boolean grayscaleOnly = !rel.startsWith("vision/node_")
                                    && !rel.startsWith("vision/link_choice/element_");
                                payload = encodeBitExactOptimalPng(raw, rel, grayscaleOnly);
                            } else if (rel.startsWith("icons/relics/") && rel.endsWith(".png")) {
                                payload = encodeBitExactOptimalPng(raw, rel, false);
                            }
                            writeEntry(out, name, entry.getTime(), payload);
                            keptAssets.add(name);
                            if (sampleAssetPath == null && name.toLowerCase(Locale.ROOT).endsWith(".png")) {
                                int[] dims = probeDimensions(payload);
                                sampleAssetPath = name;
                                sampleWidth = dims[0];
                                sampleHeight = dims[1];
                            }
                            continue;
                        }
                        if (name.startsWith("assets/")) {
                            keptAssets.add(name);
                        }
                    }

                    // OCR model FP16+Cast optimization.
                    if (hasOcrModels && EXPECTED_OCR_HASHES.containsKey(name)) {
                        byte[] raw = readEntry(zip, entry);
                        String actualHash = sha256Hex(raw);
                        String expectedHash = EXPECTED_OCR_HASHES.get(name);
                        if (!actualHash.equals(expectedHash)) {
                            throw new IllegalStateException("OCR model checksum mismatch before FP16 packing: " + name
                                + " expected=" + expectedHash + " actual=" + actualHash);
                        }
                        byte[] fp16 = OnnxFp16Converter.convert(raw);
                        System.out.printf(Locale.ROOT, "OCR FP16 pack: %s %.2f MB -> %.2f MB%n",
                            name, raw.length / 1e6, fp16.length / 1e6);
                        writeEntry(out, name, entry.getTime(), fp16);
                        continue;
                    }

                    // Strip runtime-unused @kotlin.Metadata annotations from .class files (rebuilds constant pool).
                    if (name.endsWith(".class")) {
                        byte[] raw = readEntry(zip, entry);
                        writeEntry(out, name, entry.getTime(), stripKotlinMetadata(raw));
                        continue;
                    }

                    // Copy all remaining entries with level 9 compression.
                    byte[] raw = readEntry(zip, entry);
                    writeEntry(out, name, entry.getTime(), raw);
                }

                if (hasCoreAssets) {
                    if (keptAssets.isEmpty() || sampleAssetPath == null) {
                        throw new IllegalStateException("No PNG asset retained for desktop/sample.properties");
                    }
                    StringBuilder manifest = new StringBuilder();
                    for (String asset : keptAssets) {
                        manifest.append(asset).append('\n');
                    }
                    writeEntry(out, "desktop/assets-manifest.txt", 0L, manifest.toString().getBytes(StandardCharsets.UTF_8));
                    String sampleProps = "path=" + sampleAssetPath + "\nwidth=" + sampleWidth + "\nheight=" + sampleHeight + "\n";
                    writeEntry(out, "desktop/sample.properties", 0L, sampleProps.getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Throwable t) {
            Files.deleteIfExists(tempJar);
            throw t;
        }
        Files.move(tempJar, jarPath, StandardCopyOption.REPLACE_EXISTING);
        long afterSize = Files.size(jarPath);
        if (beforeSize != afterSize) {
            System.out.printf(Locale.ROOT, "Optimized JAR %s: %.2f MB -> %.2f MB%n",
                jarPath.getFileName(), beforeSize / 1e6, afterSize / 1e6);
        }
        return true;
    }

    private static byte[] stripKotlinMetadata(byte[] classBytes) {
        ClassReader reader = new ClassReader(classBytes);
        ClassWriter writer = new ClassWriter(0);
        boolean[] stripped = {false};
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                if ("Lkotlin/Metadata;".equals(descriptor)) {
                    stripped[0] = true;
                    return null;
                }
                return super.visitAnnotation(descriptor, visible);
            }
        }, 0);
        return stripped[0] ? writer.toByteArray() : classBytes;
    }

    private static Set<String> findOtherJnaRoots(List<ZipEntry> entries) {
        List<String> nativeExts = List.of(".dll", ".so", ".dylib", ".jnilib", ".a");
        Set<String> roots = new HashSet<>();
        for (ZipEntry e : entries) {
            String name = e.getName();
            if (name.startsWith("com/sun/jna/") && !name.startsWith("com/sun/jna/win32-x86-64/")) {
                for (String ext : nativeExts) {
                    if (name.endsWith(ext)) {
                        int slash = name.lastIndexOf('/');
                        if (slash > 0) roots.add(name.substring(0, slash + 1));
                        break;
                    }
                }
            }
        }
        return roots;
    }

    private static boolean isUnusedNativeEntry(String name, Set<String> otherJnaRoots) {
        if (name.toLowerCase(Locale.ROOT).endsWith(".pdb")) return true;
        if (name.startsWith("ai/onnxruntime/native/") && !name.startsWith("ai/onnxruntime/native/win-x64/")) return true;
        if (name.startsWith("natives/") && !name.startsWith("natives/windows_x64/")) return true;
        for (String root : otherJnaRoots) {
            if (name.startsWith(root)) return true;
        }
        return false;
    }

    /** Matches LabyrinthRoleRatingCatalog.kt selection logic exactly so every UI Portrait resolves. */
    private static Set<String> computeUiCharacterIconFiles(ZipFile zip) throws IOException {
        JsonObject iconsDoc = JsonElementKt.getJsonObject(Json.Default.parseToJsonElement(
            new String(readEntry(zip, zip.getEntry(ASSET_PACK_PREFIX + "icons.json")), StandardCharsets.UTF_8)));
        JsonObject roleDoc = JsonElementKt.getJsonObject(Json.Default.parseToJsonElement(
            new String(readEntry(zip, zip.getEntry(ASSET_PACK_PREFIX + "labyrinth-role-decision.json")), StandardCharsets.UTF_8)));

        Map<String, List<JsonObject>> byOwner = new HashMap<>();
        JsonArray charIcons = JsonElementKt.getJsonArray(iconsDoc.get("characterIcons"));
        for (JsonElement elem : charIcons) {
            JsonObject obj = JsonElementKt.getJsonObject(elem);
            String ownerId = JsonElementKt.getJsonPrimitive(obj.get("ownerId")).getContent();
            byOwner.computeIfAbsent(ownerId, k -> new ArrayList<>()).add(obj);
        }

        Set<String> selected = new HashSet<>();
        JsonArray chars = JsonElementKt.getJsonArray(roleDoc.get("characters"));
        for (JsonElement elem : chars) {
            JsonObject ch = JsonElementKt.getJsonObject(elem);
            String id = JsonElementKt.getJsonPrimitive(ch.get("characterId")).getContent();
            if ("1000".equals(id)) continue;
            List<JsonObject> variants = byOwner.get(id);
            if (variants == null || variants.isEmpty()) continue;
            variants.sort(Comparator
                .<JsonObject, Integer>comparing(o -> "31".equals(JsonElementKt.getJsonPrimitive(o.get("variant")).getContent()) ? 0 : 1)
                .thenComparing(o -> JsonElementKt.getJsonPrimitive(o.get("variant")).getContent()));
            for (JsonObject v : variants) {
                String file = JsonElementKt.getJsonPrimitive(v.get("file")).getContent();
                if (file.startsWith("icons/characters/") && !file.contains("..") && !file.contains("\\")) {
                    selected.add(file);
                    break;
                }
            }
        }
        System.out.println("UI-selected character portraits kept: " + selected.size());
        return selected;
    }

    private static byte[] encodeUiPortraitWebp(byte[] raw) {
        try (Data d = Data.Companion.makeFromBytes(raw, 0, raw.length);
             Codec codec = Codec.Companion.makeFromData(d);
             Bitmap src = new Bitmap()) {
            int w = codec.getWidth();
            int h = codec.getHeight();
            ImageInfo info = new ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL);
            src.allocPixels(info);
            codec.readPixels(src);
            int tw = Math.min(w, PORTRAIT_SIZE);
            int th = Math.min(h, PORTRAIT_SIZE);
            try (Image srcImg = Image.Companion.makeFromBitmap(src)) {
                Image outImg;
                Surface surface = null;
                if (tw < w || th < h) {
                    surface = Surface.Companion.makeRasterN32Premul(tw, th);
                    Canvas canvas = surface.getCanvas();
                    try (Paint paint = new Paint()) {
                        canvas.drawImageRect(
                            srcImg,
                            Rect.Companion.makeWH(w, h),
                            Rect.Companion.makeWH(tw, th),
                            new FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR),
                            paint,
                            true
                        );
                    }
                    outImg = surface.makeImageSnapshot();
                } else {
                    outImg = srcImg;
                }
                try {
                    try (Data encoded = outImg.encodeToData(EncodedImageFormat.WEBP, PORTRAIT_WEBP_QUALITY)) {
                        if (encoded == null) return raw;
                        byte[] bytes = encoded.getBytes();
                        return bytes.length < raw.length ? bytes : raw;
                    }
                } finally {
                    if (outImg != srcImg) outImg.close();
                    if (surface != null) surface.close();
                }
            }
        }
    }

    private static int[] probeDimensions(byte[] encoded) {
        try (Data d = Data.Companion.makeFromBytes(encoded, 0, encoded.length);
             Codec c = Codec.Companion.makeFromData(d)) {
            return new int[]{c.getWidth(), c.getHeight()};
        }
    }

    private static byte[] decodeBGRA(byte[] bytes) {
        try (Data d = Data.Companion.makeFromBytes(bytes, 0, bytes.length);
             Codec c = Codec.Companion.makeFromData(d);
             Bitmap b = new Bitmap()) {
            ImageInfo info = new ImageInfo(c.getWidth(), c.getHeight(), ColorType.BGRA_8888, ColorAlphaType.UNPREMUL);
            b.allocPixels(info);
            c.readPixels(b);
            return b.readPixels(info, c.getWidth() * 4, 0, 0);
        }
    }

    private static int paeth(int a, int b, int c) {
        int p = a + b - c;
        int pa = Math.abs(p - a), pb = Math.abs(p - b), pc = Math.abs(p - c);
        return (pa <= pb && pa <= pc) ? a : (pb <= pc ? b : c);
    }

    private static void rebuildCompactRuntime(Path jdkHome, Path runtimeDir) throws Exception {
        Path jlink = jdkHome.resolve("bin/jlink.exe");
        Path jmods = jdkHome.resolve("jmods");
        if (!Files.isRegularFile(jlink) || !Files.isDirectory(jmods)) {
            throw new IllegalStateException("JDK jlink/jmods not found under " + jdkHome);
        }
        Path tempRt = runtimeDir.resolveSibling("runtime-compact-tmp");
        deleteRecursive(tempRt);
        Process proc = new ProcessBuilder(
            jlink.toString(),
            "--module-path", jmods.toString(),
            "--add-modules", RUNTIME_MODULES,
            "--strip-debug",
            "--no-header-files",
            "--no-man-pages",
            "--strip-native-commands",
            "--compress=1",
            "--output", tempRt.toString()
        ).redirectErrorStream(true).start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = proc.waitFor();
        if (exit != 0) {
            deleteRecursive(tempRt);
            throw new IllegalStateException("jlink --compress=1 failed (" + exit + "): " + output);
        }
        deleteRecursive(runtimeDir);
        Files.move(tempRt, runtimeDir, StandardCopyOption.REPLACE_EXISTING);
        System.out.println("Rebuilt minimal JDK runtime with constant string sharing (--compress=1)");
    }

    private static void deleteRecursive(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) Files.deleteIfExists(p);
        }
    }

    private static int luma299(int r, int g, int b) {
        return (r * 299 + g * 587 + b * 114 + 500) / 1000;
    }

    private static byte[] encodeBitExactOptimalPng(byte[] raw, String label, boolean grayscaleOnly) throws IOException {
        byte[] bgra;
        int w, h;
        try (Data d = Data.Companion.makeFromBytes(raw, 0, raw.length);
             Codec c = Codec.Companion.makeFromData(d);
             Bitmap b = new Bitmap()) {
            w = c.getWidth();
            h = c.getHeight();
            ImageInfo info = new ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL);
            b.allocPixels(info);
            c.readPixels(b);
            bgra = b.readPixels(info, w * 4, 0, 0);
        }
        boolean hasAlpha = false;
        for (int i = 3; i < bgra.length; i += 4) {
            if ((bgra[i] & 0xff) != 255) {
                hasAlpha = true;
                break;
            }
        }
        int bpp = grayscaleOnly ? (hasAlpha ? 2 : 1) : (hasAlpha ? 4 : 3);
        int colorType = grayscaleOnly ? (hasAlpha ? 4 : 0) : (hasAlpha ? 6 : 2);
        int stride = w * bpp;
        byte[] prev = new byte[stride];
        byte[] cur = new byte[stride];
        byte[] filtered = new byte[h * (stride + 1)];
        int outPos = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int si = (y * w + x) * 4;
                int di = x * bpp;
                int b = bgra[si] & 0xff;
                int g = bgra[si + 1] & 0xff;
                int r = bgra[si + 2] & 0xff;
                if (grayscaleOnly) {
                    cur[di] = (byte) luma299(r, g, b);
                    if (hasAlpha) cur[di + 1] = bgra[si + 3];
                } else {
                    cur[di] = (byte) r;
                    cur[di + 1] = (byte) g;
                    cur[di + 2] = (byte) b;
                    if (hasAlpha) cur[di + 3] = bgra[si + 3];
                }
            }
            int bestF = 0;
            long bestScore = Long.MAX_VALUE;
            for (int f = 0; f <= 4; f++) {
                long score = 0;
                for (int i = 0; i < stride; i++) {
                    int x = cur[i] & 0xff;
                    int a = i >= bpp ? (cur[i - bpp] & 0xff) : 0;
                    int b = prev[i] & 0xff;
                    int c = i >= bpp ? (prev[i - bpp] & 0xff) : 0;
                    int pred = switch (f) {
                        case 1 -> a;
                        case 2 -> b;
                        case 3 -> (a + b) >>> 1;
                        case 4 -> paeth(a, b, c);
                        default -> 0;
                    };
                    byte v = (byte) (x - pred);
                    score += Math.abs((int) v);
                }
                if (score < bestScore) {
                    bestScore = score;
                    bestF = f;
                }
            }
            filtered[outPos++] = (byte) bestF;
            for (int i = 0; i < stride; i++) {
                int x = cur[i] & 0xff;
                int a = i >= bpp ? (cur[i - bpp] & 0xff) : 0;
                int b = prev[i] & 0xff;
                int c = i >= bpp ? (prev[i - bpp] & 0xff) : 0;
                int pred = switch (bestF) {
                    case 1 -> a;
                    case 2 -> b;
                    case 3 -> (a + b) >>> 1;
                    case 4 -> paeth(a, b, c);
                    default -> 0;
                };
                filtered[outPos++] = (byte) (x - pred);
            }
            byte[] tmp = prev;
            prev = cur;
            cur = tmp;
        }
        ByteArrayOutputStream idat = new ByteArrayOutputStream();
        Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION);
        try (DeflaterOutputStream dos = new DeflaterOutputStream(idat, deflater)) {
            dos.write(filtered);
        } finally {
            deflater.end();
        }
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        DataOutputStream dout = new DataOutputStream(png);
        dout.write(new byte[]{(byte) 137, 80, 78, 71, 13, 10, 26, 10});
        ByteArrayOutputStream ihdr = new ByteArrayOutputStream();
        DataOutputStream ih = new DataOutputStream(ihdr);
        ih.writeInt(w);
        ih.writeInt(h);
        ih.writeByte(8);
        ih.writeByte(colorType);
        ih.writeByte(0);
        ih.writeByte(0);
        ih.writeByte(0);
        writePngChunk(dout, "IHDR", ihdr.toByteArray());
        writePngChunk(dout, "IDAT", idat.toByteArray());
        writePngChunk(dout, "IEND", new byte[0]);
        byte[] encoded = png.toByteArray();
        if (encoded.length >= raw.length) return raw;
        byte[] decoded = decodeBGRA(encoded);
        if (!grayscaleOnly) {
            if (!Arrays.equals(bgra, decoded)) {
                throw new IllegalStateException("Lossless PNG verification failed for " + label);
            }
        } else {
            // Verify exact luminance & alpha preservation for every single pixel.
            if (decoded.length != bgra.length) {
                throw new IllegalStateException("Grayscale PNG size mismatch for " + label);
            }
            for (int i = 0; i < bgra.length; i += 4) {
                int expectedLuma = luma299(bgra[i + 2] & 0xff, bgra[i + 1] & 0xff, bgra[i] & 0xff);
                int actualLuma = luma299(decoded[i + 2] & 0xff, decoded[i + 1] & 0xff, decoded[i] & 0xff);
                if (expectedLuma != actualLuma || bgra[i + 3] != decoded[i + 3]) {
                    throw new IllegalStateException("Grayscale luminance/alpha mismatch for " + label);
                }
            }
        }
        return encoded;
    }

    private static void writePngChunk(DataOutputStream out, String type, byte[] data) throws IOException {
        out.writeInt(data.length);
        byte[] t = type.getBytes(StandardCharsets.US_ASCII);
        out.write(t);
        out.write(data);
        CRC32 crc = new CRC32();
        crc.update(t);
        crc.update(data);
        out.writeInt((int) crc.getValue());
    }

    private static void updateLauncherConfig(Path cfgPath, Set<String> removedJars) throws IOException {
        List<String> lines = Files.readAllLines(cfgPath, StandardCharsets.UTF_8);
        List<String> out = new ArrayList<>();
        for (String line : lines) {
            if (line.startsWith("app.classpath=$APPDIR\\")) {
                String jarName = line.substring("app.classpath=$APPDIR\\".length()).trim();
                if (removedJars.contains(jarName)) continue;
            }
            if (line.startsWith("java-options=-Donnxruntime.native.path=")
                || line.startsWith("java-options=-Dandroidx.sqlite.driver.bundled.path=")
                || line.startsWith("java-options=-Djna.boot.library.path=")
                || line.startsWith("java-options=-Djna.nounpack=")) {
                continue;
            }
            out.add(line);
        }
        out.add("java-options=-Donnxruntime.native.path=$APPDIR");
        out.add("java-options=-Dandroidx.sqlite.driver.bundled.path=$APPDIR");
        out.add("java-options=-Djna.boot.library.path=$APPDIR");
        out.add("java-options=-Djna.nounpack=true");
        Files.write(cfgPath, out, StandardCharsets.UTF_8);
    }

    private static void optimizeBattleModelDir(Path modelDir) throws Exception {
        // Convert tower_a.onnx and tower_b.onnx to FP16+Cast.
        Map<String, String> newHashes = new LinkedHashMap<>();
        for (String modelName : List.of("tower_a.onnx", "tower_b.onnx")) {
            Path file = modelDir.resolve(modelName);
            byte[] raw = Files.readAllBytes(file);
            byte[] fp16 = OnnxFp16Converter.convert(raw);
            Files.write(file, fp16);
            newHashes.put(modelName, sha256Hex(fp16));
            System.out.printf(Locale.ROOT, "Battle NN FP16 pack: %s %.2f MB -> %.2f MB%n",
                modelName, raw.length / 1e6, fp16.length / 1e6);
        }

        // Slim golden_io.json to only the self-test fields of case[0].
        Path goldenPath = modelDir.resolve("golden_io.json");
        JsonObject goldenRoot = JsonElementKt.getJsonObject(Json.Default.parseToJsonElement(Files.readString(goldenPath)));
        JsonObject firstCase = JsonElementKt.getJsonObject(JsonElementKt.getJsonArray(goldenRoot.get("cases")).get(0));
        Map<String, JsonElement> slimCase = new LinkedHashMap<>();
        if (firstCase.containsKey("name")) slimCase.put("name", firstCase.get("name"));
        slimCase.put("sample", firstCase.get("sample"));

        JsonObject taOutputs = JsonElementKt.getJsonObject(JsonElementKt.getJsonObject(firstCase.get("tower_a")).get("outputs"));
        Map<String, JsonElement> slimTaOut = new LinkedHashMap<>();
        if (taOutputs.containsKey("state_value")) slimTaOut.put("state_value", taOutputs.get("state_value"));
        slimCase.put("tower_a", new JsonObject(Map.of("outputs", new JsonObject(slimTaOut))));

        JsonObject tbOutputs = JsonElementKt.getJsonObject(JsonElementKt.getJsonObject(firstCase.get("tower_b")).get("outputs"));
        Map<String, JsonElement> slimTbOut = new LinkedHashMap<>();
        slimTbOut.put("outcome_probs", tbOutputs.get("outcome_probs"));
        slimCase.put("tower_b", new JsonObject(Map.of("outputs", new JsonObject(slimTbOut))));

        JsonObject slimGolden = new JsonObject(Map.of("cases", new JsonArray(List.of(new JsonObject(slimCase)))));
        byte[] goldenBytes = slimGolden.toString().getBytes(StandardCharsets.UTF_8);
        long oldGolden = Files.size(goldenPath);
        Files.write(goldenPath, goldenBytes);
        newHashes.put("golden_io.json", sha256Hex(goldenBytes));
        System.out.printf(Locale.ROOT, "Battle NN golden_io.json: %.2f MB -> %.2f KB%n", oldGolden / 1e6, goldenBytes.length / 1e3);

        // Minify feature_pack.json whitespace (canonical catalog_sha256 is invariant to whitespace).
        Path featurePackPath = modelDir.resolve("feature_pack.json");
        long oldFp = Files.size(featurePackPath);
        JsonElement fpElement = Json.Default.parseToJsonElement(Files.readString(featurePackPath));
        byte[] fpBytes = fpElement.toString().getBytes(StandardCharsets.UTF_8);
        Files.write(featurePackPath, fpBytes);
        System.out.printf(Locale.ROOT, "Battle NN feature_pack.json: %.2f MB -> %.2f MB%n", oldFp / 1e6, fpBytes.length / 1e6);

        // Update manifest.json hashes for tower_a.onnx, tower_b.onnx, golden_io.json.
        Path manifestPath = modelDir.resolve("manifest.json");
        JsonObject manifest = JsonElementKt.getJsonObject(Json.Default.parseToJsonElement(Files.readString(manifestPath)));
        Map<String, JsonElement> updatedManifest = new LinkedHashMap<>(manifest);
        Map<String, JsonElement> filesMap = new LinkedHashMap<>(JsonElementKt.getJsonObject(manifest.get("files")));
        for (Map.Entry<String, String> entry : newHashes.entrySet()) {
            filesMap.put(entry.getKey(), JsonElementKt.JsonPrimitive(entry.getValue()));
        }
        updatedManifest.put("files", new JsonObject(filesMap));
        for (String tower : List.of("tower_a", "tower_b")) {
            Map<String, JsonElement> towerSpec = new LinkedHashMap<>(JsonElementKt.getJsonObject(manifest.get(tower)));
            towerSpec.put("sha256", JsonElementKt.JsonPrimitive(newHashes.get(tower + ".onnx")));
            updatedManifest.put(tower, new JsonObject(towerSpec));
        }
        byte[] manifestBytes = new JsonObject(updatedManifest).toString().getBytes(StandardCharsets.UTF_8);
        Files.write(manifestPath, manifestBytes);

        // Update SHA256SUMS.txt if present.
        Path sumsPath = modelDir.resolve("SHA256SUMS.txt");
        if (Files.isRegularFile(sumsPath)) {
            StringBuilder sums = new StringBuilder();
            for (String fileName : List.of("eval_summary.json", "feature_pack.json", "golden_io.json",
                "manifest.json", "tower_a.onnx", "tower_b.onnx")) {
                Path f = modelDir.resolve(fileName);
                if (Files.isRegularFile(f)) {
                    sums.append(sha256Hex(Files.readAllBytes(f))).append("  ").append(fileName).append('\n');
                }
            }
            Files.writeString(sumsPath, sums.toString(), StandardCharsets.UTF_8);
        }
    }

    private static byte[] readEntry(ZipFile zip, ZipEntry entry) throws IOException {
        try (InputStream in = zip.getInputStream(entry)) {
            return in.readAllBytes();
        }
    }

    private static void writeEntry(ZipOutputStream out, String name, long time, byte[] data) throws IOException {
        ZipEntry next = new ZipEntry(name);
        next.setTime(time);
        next.setMethod(ZipEntry.STORED);
        next.setSize(data.length);
        next.setCompressedSize(data.length);
        CRC32 crc = new CRC32();
        crc.update(data);
        next.setCrc(crc.getValue());
        out.putNextEntry(next);
        out.write(data);
        out.closeEntry();
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(Character.forDigit((b >>> 4) & 0xf, 16));
            sb.append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }

    /**
     * Minimal zero-dependency ONNX Protobuf wire-format transformer.
     * Rewrites FP32 initializers (>= 16 elements, finite within FP16 range) into FP16 initializers
     * paired with prepended Cast(to=FLOAT) nodes. All other fields and metadata are preserved verbatim.
     */
    static final class OnnxFp16Converter {
        private static final int TENSOR_FLOAT = 1;
        private static final int TENSOR_FLOAT16 = 10;
        private static final int ATTR_INT = 2;

        static byte[] convert(byte[] modelBytes) throws IOException {
            List<Field> modelFields = parseFields(modelBytes);
            ByteArrayOutputStream out = new ByteArrayOutputStream(modelBytes.length / 2 + 4096);
            for (Field f : modelFields) {
                if (f.fieldNumber == 7 && f.wireType == 2) {
                    byte[] newGraph = convertGraph(f.bytes);
                    writeLengthDelimited(out, 7, newGraph);
                } else {
                    out.write(f.raw);
                }
            }
            return out.toByteArray();
        }

        private static byte[] convertGraph(byte[] graphBytes) throws IOException {
            List<Field> fields = parseFields(graphBytes);
            Set<String> graphInputNames = new HashSet<>();
            for (Field f : fields) {
                if (f.fieldNumber == 11 && f.wireType == 2) {
                    String name = readStringField(f.bytes, 1);
                    if (name != null) graphInputNames.add(name);
                }
            }

            List<byte[]> castNodes = new ArrayList<>();
            List<Field> transformed = new ArrayList<>(fields.size());
            for (Field f : fields) {
                if (f.fieldNumber == 5 && f.wireType == 2) {
                    InitializerResult res = convertInitializer(f.bytes, graphInputNames);
                    if (res != null) {
                        castNodes.add(res.castNodeBytes);
                        ByteArrayOutputStream encodedInit = new ByteArrayOutputStream(res.tensorBytes.length + 10);
                        writeLengthDelimited(encodedInit, 5, res.tensorBytes);
                        transformed.add(new Field(5, 2, res.tensorBytes, encodedInit.toByteArray()));
                        continue;
                    }
                }
                transformed.add(f);
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream(graphBytes.length / 2 + 4096);
            boolean castsWritten = false;
            for (Field f : transformed) {
                if (!castsWritten && f.fieldNumber == 1 && f.wireType == 2) {
                    for (byte[] node : castNodes) {
                        writeLengthDelimited(out, 1, node);
                    }
                    castsWritten = true;
                }
                out.write(f.raw);
            }
            if (!castsWritten) {
                for (byte[] node : castNodes) {
                    writeLengthDelimited(out, 1, node);
                }
            }
            return out.toByteArray();
        }

        private record InitializerResult(byte[] tensorBytes, byte[] castNodeBytes) {}

        private static InitializerResult convertInitializer(byte[] tensorBytes, Set<String> graphInputNames) throws IOException {
            List<Field> fields = parseFields(tensorBytes);
            int dataType = -1;
            String name = null;
            byte[] rawData = null;
            boolean hasFloatData = false;
            boolean hasExternalData = false;
            for (Field f : fields) {
                if (f.fieldNumber == 2 && f.wireType == 0) dataType = (int) f.varint;
                else if (f.fieldNumber == 8 && f.wireType == 2) name = new String(f.bytes, StandardCharsets.UTF_8);
                else if (f.fieldNumber == 9 && f.wireType == 2) rawData = f.bytes;
                else if (f.fieldNumber == 4) hasFloatData = true;
                else if (f.fieldNumber == 13 && f.wireType == 0 && f.varint != 0) hasExternalData = true;
            }
            if (dataType != TENSOR_FLOAT || name == null || name.isEmpty() || graphInputNames.contains(name)
                || rawData == null || hasFloatData || hasExternalData
                || rawData.length % 4 != 0 || (rawData.length / 4) < MIN_FP16_ELEMENTS) {
                return null;
            }

            int count = rawData.length / 4;
            byte[] fp16Bytes = new byte[count * 2];
            ByteBuffer inBuf = ByteBuffer.wrap(rawData).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < count; i++) {
                float v = inBuf.getFloat();
                if (Float.isFinite(v) && Math.abs(v) > 65504.0f) {
                    return null; // Keep FP32 if any weight exceeds FP16 range.
                }
                short h = Float.floatToFloat16(v);
                fp16Bytes[i * 2] = (byte) (h & 0xff);
                fp16Bytes[i * 2 + 1] = (byte) ((h >>> 8) & 0xff);
            }

            String fp16Name = name + "__fp16";
            ByteArrayOutputStream newTensor = new ByteArrayOutputStream(fp16Bytes.length + 128);
            for (Field f : fields) {
                if (f.fieldNumber == 2 && f.wireType == 0) {
                    writeVarintField(newTensor, 2, TENSOR_FLOAT16);
                } else if (f.fieldNumber == 8 && f.wireType == 2) {
                    writeStringField(newTensor, 8, fp16Name);
                } else if (f.fieldNumber == 9 && f.wireType == 2) {
                    writeLengthDelimited(newTensor, 9, fp16Bytes);
                } else {
                    newTensor.write(f.raw);
                }
            }

            // Build Cast(input=[fp16Name], output=[name], op_type="Cast", attribute=[{name="to", i=1, type=INT}]).
            ByteArrayOutputStream attr = new ByteArrayOutputStream(32);
            writeStringField(attr, 1, "to");
            writeVarintField(attr, 3, TENSOR_FLOAT);
            writeVarintField(attr, 20, ATTR_INT);

            ByteArrayOutputStream node = new ByteArrayOutputStream(128);
            writeStringField(node, 1, fp16Name);
            writeStringField(node, 2, name);
            writeStringField(node, 3, "Cast__" + name);
            writeStringField(node, 4, "Cast");
            writeLengthDelimited(node, 5, attr.toByteArray());

            return new InitializerResult(newTensor.toByteArray(), node.toByteArray());
        }

        private static String readStringField(byte[] message, int targetField) throws IOException {
            for (Field f : parseFields(message)) {
                if (f.fieldNumber == targetField && f.wireType == 2) {
                    return new String(f.bytes, StandardCharsets.UTF_8);
                }
            }
            return null;
        }

        private record Field(int fieldNumber, int wireType, long varint, byte[] bytes, byte[] raw) {
            Field(int fieldNumber, int wireType, byte[] bytes, byte[] raw) {
                this(fieldNumber, wireType, 0L, bytes, raw);
            }
        }

        private static List<Field> parseFields(byte[] data) throws IOException {
            List<Field> result = new ArrayList<>();
            int pos = 0;
            int len = data.length;
            while (pos < len) {
                int start = pos;
                long tag = 0;
                int shift = 0;
                while (true) {
                    if (pos >= len) throw new IOException("Truncated protobuf tag");
                    int b = data[pos++] & 0xff;
                    tag |= (long) (b & 0x7f) << shift;
                    if ((b & 0x80) == 0) break;
                    shift += 7;
                }
                int fieldNumber = (int) (tag >>> 3);
                int wireType = (int) (tag & 7);
                long varint = 0;
                byte[] bytes = null;
                switch (wireType) {
                    case 0 -> {
                        shift = 0;
                        while (true) {
                            if (pos >= len) throw new IOException("Truncated varint");
                            int b = data[pos++] & 0xff;
                            varint |= (long) (b & 0x7f) << shift;
                            if ((b & 0x80) == 0) break;
                            shift += 7;
                        }
                    }
                    case 1 -> {
                        if (pos + 8 > len) throw new IOException("Truncated fixed64");
                        pos += 8;
                    }
                    case 2 -> {
                        long size = 0;
                        shift = 0;
                        while (true) {
                            if (pos >= len) throw new IOException("Truncated length");
                            int b = data[pos++] & 0xff;
                            size |= (long) (b & 0x7f) << shift;
                            if ((b & 0x80) == 0) break;
                            shift += 7;
                        }
                        int sz = Math.toIntExact(size);
                        if (sz < 0 || pos + sz > len) throw new IOException("Truncated length-delimited payload");
                        bytes = Arrays.copyOfRange(data, pos, pos + sz);
                        pos += sz;
                    }
                    case 5 -> {
                        if (pos + 4 > len) throw new IOException("Truncated fixed32");
                        pos += 4;
                    }
                    default -> throw new IOException("Unsupported protobuf wire type: " + wireType);
                }
                result.add(new Field(fieldNumber, wireType, varint, bytes, Arrays.copyOfRange(data, start, pos)));
            }
            return result;
        }

        private static void writeVarint(ByteArrayOutputStream out, long value) {
            long v = value;
            while (true) {
                if ((v & ~0x7fL) == 0) {
                    out.write((int) v);
                    return;
                }
                out.write(((int) v & 0x7f) | 0x80);
                v >>>= 7;
            }
        }

        private static void writeVarintField(ByteArrayOutputStream out, int fieldNumber, long value) {
            writeVarint(out, ((long) fieldNumber << 3));
            writeVarint(out, value);
        }

        private static void writeLengthDelimited(ByteArrayOutputStream out, int fieldNumber, byte[] payload) throws IOException {
            writeVarint(out, ((long) fieldNumber << 3) | 2L);
            writeVarint(out, payload.length);
            out.write(payload);
        }

        private static void writeStringField(ByteArrayOutputStream out, int fieldNumber, String value) throws IOException {
            writeLengthDelimited(out, fieldNumber, value.getBytes(StandardCharsets.UTF_8));
        }
    }
}

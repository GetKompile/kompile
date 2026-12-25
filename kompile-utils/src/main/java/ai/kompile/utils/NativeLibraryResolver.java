/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.utils;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * Resolves JavaCPP/ND4J native libraries dynamically for both JVM and
 * GraalVM native image modes.
 * <p>
 * <b>JVM / dev path:</b> Scans {@code java.class.path} entries (JARs and
 * directories) for native libraries matching the current platform.  Any JAR
 * on the classpath that contains platform-specific native libs gets its libs
 * extracted to the cache.  Zero hardcoded artifact IDs — works with whatever
 * dependencies are on the classpath.
 * <p>
 * <b>Native image path:</b> No classpath or embedded native payload exists at
 * runtime. Resolution is deliberately limited to the distribution contract:
 * <ol>
 *   <li>{@code KOMPILE_NATIVE_LIB_DIR} env var — explicit side-loaded override</li>
 *   <li>{@code <binary-dir>/lib/} or {@code <binary-dir>/../lib/} — packaged distribution</li>
 *   <li>{@code <binary-dir>} — the image-matched GraalVM shim libraries</li>
 * </ol>
 * Native images never fall back to mutable JavaCPP caches or a developer Maven
 * repository; doing so would hide an incomplete or backend-mismatched distribution.
 */
public class NativeLibraryResolver {

    private static final Logger logger = Logger.getLogger(NativeLibraryResolver.class.getName());

    /** Platform string in JavaCPP format (e.g. "linux-x86_64"). */
    private static final String PLATFORM = detectPlatform();

    /** Default JavaCPP cache directory under $HOME. */
    private static final String JAVACPP_CACHE_DEFAULT = ".javacpp/cache";

    /** Kompile cache subdirectory under ~/.kompile/ */
    private static final String KOMPILE_NATIVE_LIBS = "native-libs";

    /** Directory name prefix for content-addressed extracted classpath native caches. */
    public static final String CLASSPATH_CACHE_PREFIX = "classpath-";

    /** Shared advisory lock file held while a live JVM uses an extracted classpath cache. */
    public static final String IN_USE_LOCK_FILE = ".in-use.lock";

    static final String EXTRACT_LOCK_FILE = ".extract.lock";

    private static final String CLASSPATH_INDEX_PREFIX = ".classpath-index-v1-";
    private static final String CLASSPATH_INDEX_HEADER = "# kompile-classpath-native-index-v1";
    private static final int FAST_SAMPLE_BYTES = 4096;
    private static final int MAX_CLASSPATH_INDEX_FILES = 16;

    private static final int MAX_CLASSPATH_NATIVE_CACHES = 2;
    private static final long CLASSPATH_CACHE_GRACE_MILLIS = 10L * 60L * 1_000L;
    private static final Object CLASSPATH_EXTRACT_LOCK = new Object();
    private static final ConcurrentHashMap<Path, HeldCacheLock> HELD_CACHE_LOCKS = new ConcurrentHashMap<>();

    private record HeldCacheLock(FileChannel channel, FileLock lock) implements AutoCloseable {
        @Override
        public void close() {
            try {
                lock.release();
            } catch (IOException ignored) {
                // Best-effort release on explicit cleanup.
            }
            try {
                channel.close();
            } catch (IOException ignored) {
                // Best-effort close on explicit cleanup.
            }
        }
    }

    static String currentPlatform() {
        return PLATFORM;
    }

    /** Runtime path propagated through Kompile's backend-isolated child launchers. */
    static final String ND4J_SHARED_RUNTIME_PATH =
            "org.nd4j.presets.sharedRuntimePath";

    /** Runtime path consumed directly by JavaCPP presets in the current process. */
    static final String JAVACPP_LIBRARY_PATH =
            "org.bytedeco.javacpp.library.path";

    /** Backend priority properties consumed by ND4J's service loader. */
    static final String ND4J_CPU_PRIORITY = "org.nd4j.cpu.priority";
    static final String ND4J_GPU_PRIORITY = "org.nd4j.gpu.priority";

    static final String SHARED_RUNTIME_MANIFEST = "shared-runtime-manifest.txt";
    private static final String SHARED_RUNTIME_MANIFEST_FORMAT =
            "# nd4j-shared-runtime-manifest-v1";
    private static final String RUNTIME_COUNT_PREFIX = "# runtime-count=";
    private static final String RESOURCE_COUNT_PREFIX = "# resource-count=";
    private static final String RESOURCE_PREFIX = "# resource=";
    private static final String RUNTIME_ALIAS_COUNT_PREFIX = "# runtime-alias-count=";
    private static final String RUNTIME_ALIAS_PREFIX = "# runtime-alias=";

    /** Producer-generated list of direct JNI payloads safe to load at process bootstrap. */
    static final String JNI_ENTRYPOINT_MANIFEST = "jni-entrypoint-manifest.txt";
    private static final String JNI_ENTRYPOINT_MANIFEST_FORMAT =
            "# kompile-jni-entrypoint-manifest-v1";
    private static final String JNI_ENTRYPOINT_COUNT_PREFIX = "# entry-count=";

    /**
     * JNI bridges that must be loaded from the selected side-loaded runtime before
     * JavaCPP or ND4J initializes. The names are platform-neutral; file-name
     * normalization handles lib*.so, lib*.dylib, and *.dll.
     */
    private static final List<String> COMMON_JNI_LOAD_ORDER = List.of("jvm", "jnijavacpp");
    private static final Map<String, List<String>> BACKEND_JNI_LOAD_ORDER = Map.of(
            "jnind4jcuda", List.of("jnicudart", "jnicublas", "jnind4jcuda"),
            "jnind4jzluda", List.of("jnicudart", "jnicublas", "jnind4jzluda"),
            "jnind4jvulkan", List.of("jnind4jvulkan"),
            "jnind4jtpu", List.of("jnind4jtpu"),
            "jnind4jhexagon", List.of("jnind4jhexagon"),
            "jnind4jcpu", List.of("jniopenblas_nolapack", "jniopenblas", "jnimkl_rt", "jnind4jcpu"));
    private static final List<String> BACKEND_PREFERENCE = List.of(
            "jnind4jcuda", "jnind4jzluda", "jnind4jvulkan",
            "jnind4jtpu", "jnind4jhexagon", "jnind4jcpu");
    private static final List<String> CUDA_DRIVER_COMPANION_BASE_NAMES =
            List.of("nvidia-ptxjitcompiler");
    private static final List<Path> LINUX_DRIVER_LIBRARY_ROOTS = List.of(
            Path.of("/usr/lib64"),
            Path.of("/usr/lib/x86_64-linux-gnu"),
            Path.of("/usr/lib/aarch64-linux-gnu"),
            Path.of("/lib64"),
            Path.of("/lib/x86_64-linux-gnu"),
            Path.of("/run/opengl-driver/lib"),
            Path.of("/usr/lib/wsl/lib"));
    private static final Set<Path> LOADED_SIDE_LOADED_JNI = new LinkedHashSet<>();

    private NativeLibraryResolver() {}

    /** Defines which distribution-owned JNI closure an executable owns. */
    public enum BootstrapMode {
        /** CLI/orchestrator dependencies declared by the generated JNI entrypoint manifest. */
        CORE,
        /** JavaCPP plus the selected ND4J backend, without application-level direct JNI. */
        MODEL_EXECUTION,
        /** Backward-compatible application scope: model execution plus direct JNI dependencies. */
        FULL
    }

    // ======================== Public API ========================

    /**
     * Full bootstrap: resolve native libs + configure JavaCPP properties.
     * Call from MainApplication.main() BEFORE any ND4J/JavaCPP class init.
     *
     * @return true if native libraries are available (found or not needed)
     */
    public static boolean bootstrap() {
        return bootstrap(BootstrapMode.FULL);
    }

    /**
     * Bootstraps only the native closure owned by the calling executable.
     * Core orchestrators must not initialize model backends that belong to worker
     * subprocesses; model executors retain the complete JavaCPP/ND4J bootstrap.
     */
    public static boolean bootstrap(BootstrapMode mode) {
        if (!NativeImageInfo.isRunningInNativeImage() && hasClassifierJarsOnClasspath()) {
            // JVM mode with classifier JARs present — JavaCPP Loader handles
            // extraction internally.  But we still extract to cache so the
            // library path is set correctly for any native libs JavaCPP
            // doesn't know about (tokenizers, etc.)
            List<Path> dirs = resolveFromClasspath();
            if (!dirs.isEmpty()) {
                configureJavaCpp(dirs);
            }
            return true;
        }

        // Native image mode, or JVM mode without classifier JARs
        List<Path> libDirs = resolve();
        if (libDirs.isEmpty()) {
            return false;
        }
        boolean nativeImage = NativeImageInfo.isRunningInNativeImage();
        if (nativeImage && mode != BootstrapMode.CORE) {
            validateSideLoadedRuntime(libDirs);
        }
        configureJavaCpp(libDirs);
        if (nativeImage) {
            if (mode != BootstrapMode.CORE) {
                configureNd4jBackendPriorities(libDirs);
                loadCudaDriverCompanionLibraries(libDirs);
            }
            loadSideLoadedJniLibraries(libDirs, mode);
        }
        return true;
    }

    /**
     * Configures native libraries and fails immediately when a native executable was
     * published without its required side-loaded library tree. JVM development keeps
     * the existing classpath/cache behavior.
     */
    public static void bootstrapOrThrow() {
        bootstrapOrThrow(BootstrapMode.FULL);
    }

    /** Bootstraps the direct JNI closure used by the CLI and other orchestrators. */
    public static void bootstrapCoreOrThrow() {
        bootstrapOrThrow(BootstrapMode.CORE);
    }

    /** Bootstraps only JavaCPP and the selected ND4J backend for model workers. */
    public static void bootstrapModelExecutionOrThrow() {
        bootstrapOrThrow(BootstrapMode.MODEL_EXECUTION);
    }

    /** Bootstraps the requested native closure and fails loudly for incomplete installs. */
    public static void bootstrapOrThrow(BootstrapMode mode) {
        if (!bootstrap(mode) && NativeImageInfo.isRunningInNativeImage()) {
            throw new IllegalStateException("Native Kompile executable has no side-loaded native libraries. "
                    + "Install the matching distribution lib/ directory or set KOMPILE_NATIVE_LIB_DIR.");
        }
    }

    /**
     * Resolves native library directories from the filesystem.
     * Used for native image mode or when classifier JARs aren't on classpath.
     */
    public static List<Path> resolve() {
        Path binaryDir = getBinaryDirectory();

        // 1. Explicit override
        String envDir = System.getenv("KOMPILE_NATIVE_LIB_DIR");
        if (envDir != null && !envDir.isBlank()) {
            Path envPath = Path.of(envDir);
            if (containsAnyNativeLib(envPath)) {
                logger.info("Using native libs from KOMPILE_NATIVE_LIB_DIR: " + envPath);
                return withNativeImageBinaryDirectory(List.of(envPath), binaryDir);
            }
            logger.warning("KOMPILE_NATIVE_LIB_DIR=" + envPath + " but no native libs found there");
        }

        // 2. Adjacent lib/ directory (assembly layout)
        //    Checks both <binary-dir>/lib/ and <binary-dir>/../lib/
        //    so the dist layout (bin/kompile-server + lib/) works. Handles both
        //    flat lib/ (build-dist.sh) and nested jar-path layouts (assembly unpack).
        if (binaryDir != null) {
            Path adjacentLib = binaryDir.resolve("lib");
            List<Path> fromAdjacent = libDirsUnder(adjacentLib, "adjacent lib/");
            if (!fromAdjacent.isEmpty()) {
                return withNativeImageBinaryDirectory(fromAdjacent, binaryDir);
            }
            Path parentLib = binaryDir.getParent() != null ? binaryDir.getParent().resolve("lib") : null;
            if (parentLib != null && !parentLib.equals(adjacentLib)) {
                List<Path> fromParent = libDirsUnder(parentLib, "dist lib/");
                if (!fromParent.isEmpty()) {
                    return withNativeImageBinaryDirectory(fromParent, binaryDir);
                }
            }
        }

        if (NativeImageInfo.isRunningInNativeImage()) {
            logger.warning("Native image could not resolve its packaged side-loaded lib/ directory");
            return List.of();
        }

        // 3. Classpath native JARs (JVM mode — shaded fat JARs like kompile-local-runtime.jar,
        //    kompile-model-serving.jar, and classifier JARs like *-linux-arm64-compile.jar).
        //    MUST run BEFORE ~/.javacpp/cache/ so stale native libs from older installs/backends
        //    (e.g. cuda-12.9 or pre-upgrade cuda-13.1) can never shadow the native libs packaged
        //    inside the JAR currently executing on this JVM's classpath.
        List<Path> classpathDirs = resolveFromClasspath();
        if (!classpathDirs.isEmpty()) {
            return classpathDirs;
        }

        // 4. JavaCPP cache (JVM/development fallback when classpath carries no native libs)
        Path javacppCache = getJavaCppCacheDir();
        if (javacppCache != null && Files.isDirectory(javacppCache)) {
            List<Path> cachedDirs = findInJavaCppCache(javacppCache);
            if (!cachedDirs.isEmpty()) {
                logger.info("Using native libs from JavaCPP cache (" + cachedDirs.size() + " dirs)");
                return cachedDirs;
            }
        }

        // 5. Kompile cache (may have been populated by a prior run)
        Path kompileLibs = getKompileNativeLibDir();
        if (kompileLibs != null && containsAnyNativeLib(kompileLibs)) {
            logger.info("Using native libs from kompile cache: " + kompileLibs);
            return List.of(kompileLibs);
        }

        // 6. Scan Maven local repo for any classifier JARs
        if (kompileLibs != null) {
            List<Path> extracted = scanMavenRepoAndExtract(kompileLibs);
            if (!extracted.isEmpty()) {
                logger.info("Extracted native libs from Maven repo to: " + kompileLibs);
                return extracted;
            }
        }

        logger.warning("No native libraries found for JVM/development execution. Options:\n"
                + "  1. Set KOMPILE_NATIVE_LIB_DIR=/path/to/libs\n"
                + "  2. Use classifier JARs on the classpath\n"
                + "  3. Run once in JVM mode to populate ~/.javacpp/cache/");
        return List.of();
    }

    private static List<Path> withNativeImageBinaryDirectory(
            List<Path> libDirs, Path binaryDir) {
        if (!NativeImageInfo.isRunningInNativeImage()
                || binaryDir == null || !containsAnyNativeLib(binaryDir)) {
            return libDirs;
        }
        LinkedHashSet<Path> resolved = new LinkedHashSet<>();
        resolved.add(binaryDir.toAbsolutePath().normalize());
        for (Path libDir : libDirs) {
            resolved.add(libDir.toAbsolutePath().normalize());
        }
        return List.copyOf(resolved);
    }

    /**
     * Configures JavaCPP system properties for the given library directories.
     */
    public static void configureJavaCpp(List<Path> libDirs) {
        if (libDirs.isEmpty()) return;

        System.setProperty("org.bytedeco.javacpp.pathsFirst", "true");

        String pathStr = libDirs.stream()
                .map(p -> p.toAbsolutePath().toString())
                .collect(Collectors.joining(File.pathSeparator));

        // Publish one exact runtime selection through both contracts. Kompile
        // launchers propagate the ND4J property to backend-isolated children,
        // while JavaCPP presets consume their native library-path property in
        // the current process. Both deliberately point at the packaged lib/ tree.
        System.setProperty(ND4J_SHARED_RUNTIME_PATH, pathStr);
        System.setProperty(JAVACPP_LIBRARY_PATH, pathStr);

        String existing = System.getProperty("java.library.path", "");
        if (!existing.contains(pathStr)) {
            String newPath = pathStr + (existing.isEmpty() ? "" : File.pathSeparator + existing);
            System.setProperty("java.library.path", newPath);
        }

        if (libDirs.size() == 1) {
            System.setProperty("org.bytedeco.javacpp.cachedir",
                    libDirs.get(0).toAbsolutePath().toString());
        }

        logger.info("JavaCPP configured: pathsFirst=true, sharedRuntimePath=" + pathStr
                + ", library.path=" + pathStr);
    }

    /**
     * Selects the ND4J service-loader backend from the native runtime that the
     * distribution actually packaged. ND4J gives CPU and GPU equal priority by
     * default, so classpath order could otherwise select CPU even for a CUDA-only
     * side-loaded closure. Explicit user priorities always win.
     */
    static void configureNd4jBackendPriorities(List<Path> libDirs) {
        if (System.getProperty(ND4J_CPU_PRIORITY) != null
                || System.getProperty(ND4J_GPU_PRIORITY) != null) {
            return;
        }

        String backend = selectedSideLoadedBackend(libDirs);
        if (backend == null) {
            return;
        }

        boolean cpu = "jnind4jcpu".equals(backend);
        System.setProperty(ND4J_CPU_PRIORITY, cpu ? "100" : "0");
        System.setProperty(ND4J_GPU_PRIORITY, cpu ? "0" : "100");
        logger.info("Selected ND4J " + (cpu ? "CPU" : "accelerator")
                + " backend from packaged JNI bridge " + backend);
    }

    static String selectedSideLoadedBackend(List<Path> libDirs) {
        Set<String> libraries = new LinkedHashSet<>();
        for (Path libDir : libDirs) {
            if (libDir == null || !Files.isDirectory(libDir)) {
                continue;
            }
            try (Stream<Path> files = Files.list(libDir)) {
                files.filter(Files::isRegularFile)
                        .map(path -> nativeLibraryBaseName(path.getFileName().toString()))
                        .filter(Objects::nonNull)
                        .forEach(libraries::add);
            } catch (IOException e) {
                throw new IllegalStateException(
                        "Cannot inspect side-loaded native directory " + libDir, e);
            }
        }
        for (String backend : BACKEND_PREFERENCE) {
            if (libraries.contains(backend)) {
                return backend;
            }
        }
        return null;
    }

    /**
     * Loads Linux NVIDIA driver companions by absolute path before CUDA initializes.
     *
     * <p>These libraries belong to the host driver, not the Kompile distribution. Some
     * driver packages install only a versioned file such as
     * {@code libnvidia-ptxjitcompiler.so.570.144} while CUDA requests its SONAME
     * {@code libnvidia-ptxjitcompiler.so.1}. Loading the versioned file first satisfies
     * that request without mutating the process environment or relying on
     * {@code LD_PRELOAD}. Distribution-provided copies take precedence when present.</p>
     */
    static void loadCudaDriverCompanionLibraries(List<Path> libDirs) {
        if (!PLATFORM.startsWith("linux")) {
            return;
        }
        for (Path library : cudaDriverCompanionLoadPlan(libDirs, linuxDriverLibraryRoots())) {
            Path normalized = library.toAbsolutePath().normalize();
            synchronized (LOADED_SIDE_LOADED_JNI) {
                if (LOADED_SIDE_LOADED_JNI.contains(normalized)) {
                    continue;
                }
                try {
                    System.load(normalized.toString());
                    LOADED_SIDE_LOADED_JNI.add(normalized);
                    logger.info("Loaded CUDA driver companion: " + normalized);
                } catch (UnsatisfiedLinkError | SecurityException e) {
                    throw new IllegalStateException(
                            "Cannot load CUDA driver companion " + normalized
                                    + ". Repair or reinstall the host NVIDIA driver.", e);
                }
            }
        }
    }

    static List<Path> cudaDriverCompanionLoadPlan(
            List<Path> libDirs, List<Path> systemLibraryRoots) {
        if (!"jnind4jcuda".equals(selectedSideLoadedBackend(libDirs))) {
            return List.of();
        }

        LinkedHashSet<Path> searchRoots = new LinkedHashSet<>();
        for (Path libDir : libDirs) {
            if (libDir != null) {
                searchRoots.add(libDir.toAbsolutePath().normalize());
            }
        }
        for (Path root : systemLibraryRoots) {
            if (root != null) {
                searchRoots.add(root.toAbsolutePath().normalize());
            }
        }

        List<Path> plan = new ArrayList<>();
        for (String baseName : CUDA_DRIVER_COMPANION_BASE_NAMES) {
            Path companion = findVersionedLinuxLibrary(baseName, searchRoots)
                    .orElseThrow(() -> new IllegalStateException(
                            "CUDA backend requires host driver companion lib" + baseName
                                    + ".so.1, but no versioned library was found under "
                                    + searchRoots + ". Repair or reinstall the NVIDIA driver."));
            plan.add(companion);
        }
        return List.copyOf(plan);
    }

    private static List<Path> linuxDriverLibraryRoots() {
        LinkedHashSet<Path> roots = new LinkedHashSet<>();
        String javaLibraryPath = System.getProperty("java.library.path", "");
        for (String entry : javaLibraryPath.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            if (!entry.isBlank()) {
                roots.add(Path.of(entry));
            }
        }
        roots.addAll(LINUX_DRIVER_LIBRARY_ROOTS);
        return List.copyOf(roots);
    }

    private static Optional<Path> findVersionedLinuxLibrary(
            String baseName, Collection<Path> searchRoots) {
        String stem = "lib" + baseName + ".so";
        for (Path root : searchRoots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> files = Files.list(root)) {
                Optional<Path> candidate = files
                        .filter(Files::isRegularFile)
                        .filter(path -> {
                            String fileName = path.getFileName().toString();
                            return fileName.equals(stem) || fileName.startsWith(stem + ".");
                        })
                        .sorted(Comparator.comparing(
                                (Path path) -> path.getFileName().toString()).reversed())
                        .findFirst();
                if (candidate.isPresent()) {
                    return candidate.map(path -> path.toAbsolutePath().normalize());
                }
            } catch (IOException e) {
                throw new IllegalStateException(
                        "Cannot inspect CUDA driver library directory " + root, e);
            }
        }
        return Optional.empty();
    }

    /**
     * Loads the JavaCPP runtime and selected ND4J backend JNI bridges directly
     * from the distribution's side-loaded library tree. This is intentionally
     * performed only in native-image mode: JVM execution keeps JavaCPP's normal
     * classifier extraction behavior.
     *
     * <p>Using absolute paths here is important. It executes each bridge's
     * {@code JNI_OnLoad}, preserves the distribution-owned backend selection,
     * and lets the bridge resolve its native runtime through its packaged
     * {@code $ORIGIN} runpath. No process environment mutation is involved.</p>
     */
    static void loadSideLoadedJniLibraries(List<Path> libDirs) {
        loadSideLoadedJniLibraries(libDirs, BootstrapMode.FULL);
    }

    static void loadSideLoadedJniLibraries(List<Path> libDirs, BootstrapMode mode) {
        for (Path library : sideLoadedJniLoadPlan(libDirs, mode)) {
            Path normalized = library.toAbsolutePath().normalize();
            synchronized (LOADED_SIDE_LOADED_JNI) {
                if (LOADED_SIDE_LOADED_JNI.contains(normalized)) {
                    continue;
                }
                try {
                    System.load(normalized.toString());
                    LOADED_SIDE_LOADED_JNI.add(normalized);
                    logger.info("Loaded side-loaded native payload: " + normalized.getFileName());
                } catch (UnsatisfiedLinkError | SecurityException e) {
                    throw new IllegalStateException(
                            "Cannot load side-loaded native payload " + normalized
                                    + ". Install the matching Kompile distribution native runtime.", e);
                }
            }
        }
    }

    /** Returns the deterministic, backend-specific JNI load plan without loading it. */
    static List<Path> sideLoadedJniLoadPlan(List<Path> libDirs) {
        return sideLoadedJniLoadPlan(libDirs, BootstrapMode.FULL);
    }

    /** Returns the deterministic JNI load plan owned by the requested executable scope. */
    static List<Path> sideLoadedJniLoadPlan(List<Path> libDirs, BootstrapMode mode) {
        if (mode == BootstrapMode.CORE) {
            return new ArrayList<>(directJniEntrypoints(libDirs));
        }

        Map<String, Path> libraries = new LinkedHashMap<>();
        for (Path libDir : libDirs) {
            if (libDir == null || !Files.isDirectory(libDir)) {
                continue;
            }
            try (Stream<Path> files = Files.list(libDir)) {
                files.filter(Files::isRegularFile)
                        .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                        .forEach(path -> {
                            String name = nativeLibraryBaseName(path.getFileName().toString());
                            if (name != null) {
                                libraries.putIfAbsent(name, path.toAbsolutePath().normalize());
                            }
                        });
            } catch (IOException e) {
                throw new IllegalStateException(
                        "Cannot inspect side-loaded native directory " + libDir, e);
            }
        }

        String selectedBackend = null;
        for (String backend : BACKEND_PREFERENCE) {
            if (libraries.containsKey(backend)) {
                selectedBackend = backend;
                break;
            }
        }

        // JavaCPP and ND4J need a strict bridge order. Other dependencies do not:
        // they still need System.load(), because exposing a symbol through a search
        // path or LD_PRELOAD does not execute JNI_OnLoad with this image's JavaVM.
        boolean javaCppRuntime = libraries.containsKey("jnijavacpp")
                || selectedBackend != null;
        List<String> required = new ArrayList<>();
        if (javaCppRuntime) {
            required.addAll(COMMON_JNI_LOAD_ORDER);
        }
        if (selectedBackend != null) {
            required.addAll(BACKEND_JNI_LOAD_ORDER.get(selectedBackend));
        }
        List<Path> plan = new ArrayList<>();
        for (String name : required) {
            Path library = libraries.get(name);
            if (library == null) {
                if (javaCppRuntime && (name.equals("jvm") || name.equals("jnijavacpp")
                        || name.startsWith("jnind4j")
                        || name.equals("jnicudart") || name.equals("jnicublas"))) {
                    throw new IllegalStateException(
                            "Side-loaded native runtime is missing required JNI bridge '"
                                    + name + "' in " + libDirs);
                }
                continue;
            }
            if (!plan.contains(library)) {
                plan.add(library);
            }
        }

        // Direct JNI dependencies are discovered from their exported symbols by
        // the distribution stager. JavaCPP-generated preset bridges deliberately
        // stay out of this manifest: they are loaded lazily by JavaCPP after its
        // core bridge and the selected ND4J backend have initialized. Eagerly
        // loading every .so is unsafe and also mistakes support runtimes for JNI
        // libraries. The manifest is generic (sqlite-jdbc, JNA, JLine, Snappy,
        // Zstd, and future dependencies) without any artifact-specific rules.
        if (mode == BootstrapMode.FULL) {
            for (Path library : directJniEntrypoints(libDirs)) {
                if (!plan.contains(library)) {
                    plan.add(library);
                }
            }
        }
        return plan;
    }

    private static List<Path> directJniEntrypoints(List<Path> libDirs) {
        LinkedHashSet<Path> entries = new LinkedHashSet<>();
        for (Path libDir : libDirs) {
            if (libDir == null || !Files.isDirectory(libDir)) {
                continue;
            }
            Path manifest = libDir.resolve(JNI_ENTRYPOINT_MANIFEST);
            if (!Files.isRegularFile(manifest)) {
                continue;
            }

            int declaredCount;
            int actualCount = 0;
            try (BufferedReader reader = Files.newBufferedReader(
                    manifest, StandardCharsets.UTF_8)) {
                String format = reader.readLine();
                if (!JNI_ENTRYPOINT_MANIFEST_FORMAT.equals(format)) {
                    throw new IllegalStateException(
                            "Unsupported JNI entrypoint manifest format in " + manifest);
                }
                String countLine = reader.readLine();
                if (countLine == null
                        || !countLine.startsWith(JNI_ENTRYPOINT_COUNT_PREFIX)) {
                    throw new IllegalStateException(
                            "Missing entry-count in " + manifest);
                }
                try {
                    declaredCount = Integer.parseInt(countLine.substring(
                            JNI_ENTRYPOINT_COUNT_PREFIX.length()));
                } catch (NumberFormatException e) {
                    throw new IllegalStateException(
                            "Invalid entry-count in " + manifest + ": " + countLine, e);
                }
                if (declaredCount < 0) {
                    throw new IllegalStateException(
                            "Negative entry-count in " + manifest);
                }

                String line;
                while ((line = reader.readLine()) != null) {
                    String fileName = line.trim();
                    if (fileName.isEmpty()) {
                        continue;
                    }
                    if (fileName.startsWith("#")
                            || fileName.contains("/")
                            || fileName.contains("\\")
                            || !fileName.equals(Path.of(fileName).getFileName().toString())) {
                        throw new IllegalStateException(
                                "Invalid JNI entrypoint '" + fileName + "' in " + manifest);
                    }
                    Path library = libDir.resolve(fileName).toAbsolutePath().normalize();
                    if (!Files.isRegularFile(library)) {
                        throw new IllegalStateException(
                                "Manifest-declared JNI entrypoint is missing: " + library);
                    }
                    if (!entries.add(library)) {
                        throw new IllegalStateException(
                                "Duplicate JNI entrypoint '" + fileName + "' in " + manifest);
                    }
                    actualCount++;
                }
            } catch (IOException e) {
                throw new IllegalStateException(
                        "Cannot read JNI entrypoint manifest " + manifest, e);
            }

            if (actualCount != declaredCount) {
                throw new IllegalStateException(
                        "JNI entrypoint manifest count mismatch in " + manifest
                                + ": declared " + declaredCount + " but found "
                                + actualCount);
            }
        }
        return List.copyOf(entries);
    }

    private static String nativeLibraryBaseName(String fileName) {
        String normalized = fileName.toLowerCase(Locale.ROOT);
        if (normalized.startsWith("lib")) {
            normalized = normalized.substring(3);
        }
        int suffix = normalized.indexOf(".so");
        if (suffix < 0) suffix = normalized.indexOf(".dylib");
        if (suffix < 0) suffix = normalized.indexOf(".jnilib");
        if (suffix < 0) suffix = normalized.indexOf(".dll");
        return suffix > 0 ? normalized.substring(0, suffix) : null;
    }

    /**
     * Validates the producer-owned ND4J compiler-runtime closure before any
     * JavaCPP or ND4J class can initialize. The distribution stager places the
     * selected classifier manifest beside its native libraries; this method
     * deliberately does not rediscover dependencies from the host system.
     */
    static void validateSideLoadedRuntime(List<Path> libDirs) {
        List<Path> manifests = new ArrayList<>();
        boolean nd4jRuntimePresent = false;
        for (Path libDir : libDirs) {
            if (libDir == null || !Files.isDirectory(libDir)) {
                continue;
            }
            Path manifest = libDir.resolve(SHARED_RUNTIME_MANIFEST);
            if (Files.isRegularFile(manifest)) {
                manifests.add(manifest.toAbsolutePath().normalize());
            }
            try (Stream<Path> files = Files.list(libDir)) {
                if (files.anyMatch(path -> isNd4jRuntime(path.getFileName().toString()))) {
                    nd4jRuntimePresent = true;
                }
            } catch (IOException e) {
                throw new IllegalStateException(
                        "Cannot inspect side-loaded native directory " + libDir, e);
            }
        }

        if (!nd4jRuntimePresent) {
            return;
        }
        if (manifests.size() != 1) {
            throw new IllegalStateException(
                    "Side-loaded ND4J runtime requires exactly one "
                            + SHARED_RUNTIME_MANIFEST + ", found " + manifests.size()
                            + " in " + libDirs);
        }
        validateSharedRuntimeManifest(manifests.get(0));
    }

    private static void validateSharedRuntimeManifest(Path manifest) {
        int declaredCount;
        Integer resourceCount = null;
        Integer aliasCount = null;
        Set<String> runtimeNames = new LinkedHashSet<>();
        Set<String> resourceNames = new LinkedHashSet<>();
        Map<String, String> aliases = new LinkedHashMap<>();
        try (BufferedReader reader = Files.newBufferedReader(
                manifest, StandardCharsets.UTF_8)) {
            String format = reader.readLine();
            if (!SHARED_RUNTIME_MANIFEST_FORMAT.equals(format)) {
                throw new IllegalStateException(
                        "Unsupported ND4J shared-runtime manifest format in " + manifest);
            }
            String countLine = reader.readLine();
            if (countLine == null || !countLine.startsWith(RUNTIME_COUNT_PREFIX)) {
                throw new IllegalStateException(
                        "Missing runtime-count in " + manifest);
            }
            declaredCount = parseRuntimeManifestCount(countLine, RUNTIME_COUNT_PREFIX, manifest);

            String line;
            while ((line = reader.readLine()) != null) {
                String runtimeName = line.trim();
                if (runtimeName.isEmpty()) {
                    continue;
                }
                if (runtimeName.startsWith(RESOURCE_COUNT_PREFIX)) {
                    if (resourceCount != null) {
                        throw new IllegalStateException("Duplicate resource-count in " + manifest);
                    }
                    resourceCount = parseRuntimeManifestCount(runtimeName, RESOURCE_COUNT_PREFIX, manifest);
                    continue;
                }
                if (runtimeName.startsWith(RUNTIME_ALIAS_COUNT_PREFIX)) {
                    if (aliasCount != null) {
                        throw new IllegalStateException("Duplicate runtime-alias-count in " + manifest);
                    }
                    aliasCount = parseRuntimeManifestCount(runtimeName, RUNTIME_ALIAS_COUNT_PREFIX, manifest);
                    continue;
                }
                if (runtimeName.startsWith(RESOURCE_PREFIX)) {
                    String resource = runtimeName.substring(RESOURCE_PREFIX.length());
                    // These are the resource roots emitted by StageSharedRuntime.cmake.
                    // Do not normalize away traversal or accept OS-specific separators.
                    if (!(resource.startsWith("rocblas/library/") || resource.startsWith(".kpack/"))
                            || resource.contains("\\") || resource.contains(":")
                            || Arrays.stream(resource.split("/", -1)).anyMatch(part ->
                                    part.isEmpty() || part.equals(".") || part.equals("..")
                                            || part.chars().anyMatch(Character::isISOControl))) {
                        throw new IllegalStateException("Invalid runtime resource '" + resource + "' in " + manifest);
                    }
                    if (!resourceNames.add(resource)) {
                        throw new IllegalStateException("Duplicate runtime resource '" + resource + "' in " + manifest);
                    }
                    validateRuntimeManifestFile(manifest, resource);
                    continue;
                }
                if (runtimeName.startsWith(RUNTIME_ALIAS_PREFIX)) {
                    String[] mapping = runtimeName.substring(RUNTIME_ALIAS_PREFIX.length()).split("->", -1);
                    if (mapping.length != 2) {
                        throw new IllegalStateException("Invalid runtime alias '" + runtimeName + "' in " + manifest);
                    }
                    validateRuntimeManifestName(mapping[0], manifest);
                    validateRuntimeManifestName(mapping[1], manifest);
                    if (aliases.putIfAbsent(mapping[0], mapping[1]) != null) {
                        throw new IllegalStateException("Duplicate runtime alias '" + mapping[0] + "' in " + manifest);
                    }
                    validateRuntimeManifestFile(manifest, mapping[0]);
                    continue;
                }
                if (runtimeName.startsWith("#")) {
                    throw new IllegalStateException(
                            "Invalid runtime entry '" + runtimeName + "' in " + manifest);
                }
                validateRuntimeManifestName(runtimeName, manifest);
                if (!runtimeNames.add(runtimeName)) {
                    throw new IllegalStateException(
                            "Duplicate runtime entry '" + runtimeName + "' in " + manifest);
                }
                validateRuntimeManifestFile(manifest, runtimeName);
            }
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Cannot read ND4J shared-runtime manifest " + manifest, e);
        }

        // Older v1 manifests omit both optional metadata sections entirely.
        if (resourceNames.size() != (resourceCount == null ? 0 : resourceCount)
                || aliases.size() != (aliasCount == null ? 0 : aliasCount)) {
            throw new IllegalStateException("ND4J shared-runtime resource/alias count mismatch in " + manifest);
        }
        for (Map.Entry<String, String> alias : aliases.entrySet()) {
            if (runtimeNames.contains(alias.getKey()) || !runtimeNames.contains(alias.getValue())) {
                throw new IllegalStateException("Invalid canonical runtime for alias '" + alias.getKey()
                        + "' in " + manifest);
            }
        }
        if (runtimeNames.size() != declaredCount) {
            throw new IllegalStateException(
                    "ND4J shared-runtime manifest count mismatch in " + manifest
                            + ": declared " + declaredCount + " but found "
                            + runtimeNames.size());
        }
    }

    private static int parseRuntimeManifestCount(String line, String prefix, Path manifest) {
        String count = line.substring(prefix.length());
        try {
            if (!count.matches("[0-9]+")) {
                throw new NumberFormatException("Expected a nonnegative decimal count");
            }
            return Integer.parseInt(count);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Invalid manifest count '" + line + "' in " + manifest, e);
        }
    }

    private static void validateRuntimeManifestName(String name, Path manifest) {
        if (!name.matches("[A-Za-z0-9][A-Za-z0-9._+@-]*")) {
            throw new IllegalStateException("Invalid runtime entry '" + name + "' in " + manifest);
        }
    }

    private static void validateRuntimeManifestFile(Path manifest, String name) throws IOException {
        Path root = manifest.getParent().toRealPath();
        Path file = root.resolve(name).normalize();
        // Permit packaged SONAME symlinks, but never links (including resource
        // directory links) that escape the selected distribution closure.
        if (!file.startsWith(root) || !Files.isRegularFile(file)
                || !file.toRealPath().startsWith(root)) {
            throw new IllegalStateException("Manifest-declared runtime/resource is missing or escapes its directory: " + file);
        }
    }

    private static boolean isNd4jRuntime(String fileName) {
        String normalized = fileName.toLowerCase(Locale.ROOT);
        return normalized.contains("nd4jcpu")
                || normalized.contains("nd4jcuda")
                || normalized.contains("nd4jvulkan")
                || normalized.contains("nd4jzluda");
    }

    // ======================== Classpath scanning ========================

    /**
     * Scans every entry on {@code java.class.path} and Spring Boot {@code PropertiesLauncher}'s
     * {@code -Dloader.path} / {@code LOADER_PATH} for native libraries matching the current
     * platform. For JARs (including companion fat JARs like {@code kompile-local-runtime.jar}
     * attached via {@code -Dloader.path}), extracts matching native libs to the kompile cache.
     * For directories, adds them directly if they contain native libs and expands top-level
     * {@code *.jar} files under {@code loader.path} directories.
     * <p>
     * This is the primary resolution path for dev/JVM mode — it's fully
     * dynamic, works with any set of dependencies, and requires zero
     * configuration.
     */
    static List<Path> resolveFromClasspath() {
        List<Path> entries = collectClasspathAndLoaderEntries(
                System.getProperty("java.class.path", ""), resolveLoaderPath());
        if (entries.isEmpty()) return List.of();

        Path cacheRoot = getKompileNativeLibDir();
        Set<Path> resultDirs = new LinkedHashSet<>();
        List<Path> jarEntries = new ArrayList<>();

        for (Path entryPath : entries) {
            if (!Files.exists(entryPath)) continue;

            if (Files.isDirectory(entryPath)) {
                // Directory classpath entry — check for native libs directly
                // (e.g. target/classes with native libs in a platform subdir)
                List<Path> nativeDirs = findPlatformNativeLibDirs(entryPath);
                resultDirs.addAll(nativeDirs);
            } else if (entryPath.getFileName() != null
                    && entryPath.getFileName().toString().endsWith(".jar")) {
                jarEntries.add(entryPath);
            }
        }

        // Fast path: check a stat + edge-sample index keyed by the exact classpath JARs so
        // repeat JVM launches (kompile chat, kompile mcp-stdio, subprocesses) avoid re-opening
        // multi-GB fat JARs when nothing changed and every extracted native library is intact.
        String fastKey = cacheRoot != null && !jarEntries.isEmpty()
                ? computeClasspathFastKey(jarEntries)
                : null;
        if (fastKey != null) {
            FastPathResult cached = tryResolveFromClasspathIndex(cacheRoot, fastKey);
            if (cached != null) {
                if (cached.cacheDir != null) {
                    resultDirs.add(cached.cacheDir);
                }
                return new ArrayList<>(resultDirs);
            }
        }

        // Single-pass scan: open each classpath JAR once to identify platform native entries,
        // compute their (fileName -> size:crc) fingerprint payloads, and avoid re-scanning
        // pure-Java entries during extraction.
        Map<String, String> nativePayloads = new LinkedHashMap<>();
        Map<String, Long> expectedSizes = new LinkedHashMap<>();
        Map<Path, List<NativeJarEntry>> matchedByJar = new LinkedHashMap<>();
        List<Path> fallbackEntries = new ArrayList<>();
        for (Path jarPath : jarEntries) {
            Path normalized = jarPath.toAbsolutePath().normalize();
            if (!Files.isRegularFile(normalized)) continue;
            List<NativeJarEntry> matched = scanJarForPlatformNativeEntries(normalized);
            if (matched == null) {
                // Corrupt/non-ZIP .jar fixture: preserve fallback byte-sampling semantics.
                fallbackEntries.add(normalized);
            } else if (!matched.isEmpty()) {
                // Honor standard JVM classpath precedence (first JAR wins) so a later companion JAR
                // carrying a different-sized duplicate .so does not clobber the primary JAR's library
                // and permanently invalidate the fast-path size check on every launch.
                List<NativeJarEntry> winning = new ArrayList<>();
                for (NativeJarEntry entry : matched) {
                    if (!nativePayloads.containsKey(entry.fileName)) {
                        nativePayloads.put(entry.fileName, entry.size + ":" + entry.crc);
                        expectedSizes.put(entry.fileName, entry.size);
                        winning.add(entry);
                    }
                }
                if (!winning.isEmpty()) {
                    matchedByJar.put(normalized, winning);
                }
            }
        }

        if (!matchedByJar.isEmpty()) {
            Path cacheDir = versionedClasspathCacheFromPayloads(cacheRoot, nativePayloads, fallbackEntries);
            acquireCacheInUseLock(cacheDir);
            int extractedCount = extractMatchedNativeEntriesWithLock(matchedByJar, cacheDir);
            if (extractedCount > 0 && cacheDir != null) {
                resultDirs.add(cacheDir);
                if (fastKey != null) {
                    writeClasspathIndex(cacheRoot, fastKey, cacheDir.getFileName().toString(), expectedSizes);
                }
                logger.info("Resolved " + extractedCount + " native libs from "
                        + matchedByJar.size() + " native JAR(s) (" + entries.size()
                        + " classpath/loader entries) in " + cacheDir);
            }
        } else if (fastKey != null && fallbackEntries.isEmpty()) {
            writeClasspathIndex(cacheRoot, fastKey, "NONE", Map.of());
        }

        return new ArrayList<>(resultDirs);
    }

    private static String resolveLoaderPath() {
        String loaderPath = System.getProperty("loader.path");
        if (loaderPath == null || loaderPath.isBlank()) {
            loaderPath = System.getenv("LOADER_PATH");
        }
        return loaderPath == null ? "" : loaderPath;
    }

    /**
     * Collects filesystem paths from {@code java.class.path} and Spring Boot
     * {@code PropertiesLauncher}'s comma-separated {@code loader.path}. Regular files are added
     * directly; {@code loader.path} directories are added and their top-level {@code *.jar} files
     * expanded (matching {@code PropertiesLauncher} semantics) so backend-agnostic overlays such
     * as {@code kompile-contextual-intelligence} resolve native libraries from attached companion
     * JARs ({@code lib/kompile-local-runtime.jar}, {@code lib/backends/*}).
     */
    static List<Path> collectClasspathAndLoaderEntries(String javaClassPath, String loaderPath) {
        LinkedHashSet<Path> result = new LinkedHashSet<>();
        if (javaClassPath != null && !javaClassPath.isBlank()) {
            for (String raw : javaClassPath.split(File.pathSeparator)) {
                if (raw == null || raw.isBlank()) continue;
                try {
                    result.add(Path.of(raw.trim()).toAbsolutePath().normalize());
                } catch (InvalidPathException e) {
                    logger.log(Level.FINE, "Skipping invalid java.class.path entry: " + raw, e);
                }
            }
        }
        if (loaderPath != null && !loaderPath.isBlank()) {
            for (String raw : loaderPath.split(",")) {
                String trimmed = raw == null ? "" : raw.trim();
                if (trimmed.isEmpty()) continue;
                if (trimmed.startsWith("file:")) {
                    trimmed = trimmed.substring("file:".length());
                }
                if (trimmed.endsWith("!/")) {
                    trimmed = trimmed.substring(0, trimmed.length() - 2);
                }
                if (trimmed.isEmpty()) continue;
                try {
                    Path path = Path.of(trimmed).toAbsolutePath().normalize();
                    if (Files.isDirectory(path)) {
                        result.add(path);
                        try (Stream<Path> list = Files.list(path)) {
                            list.filter(Files::isRegularFile)
                                    .filter(p -> p.getFileName() != null
                                            && p.getFileName().toString().endsWith(".jar"))
                                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                                    .forEach(p -> result.add(p.toAbsolutePath().normalize()));
                        } catch (IOException e) {
                            logger.log(Level.FINE, "Could not list loader.path directory: " + path, e);
                        }
                    } else {
                        result.add(path);
                    }
                } catch (InvalidPathException e) {
                    logger.log(Level.FINE, "Skipping invalid loader.path entry: " + raw, e);
                }
            }
        }
        return new ArrayList<>(result);
    }

    /**
     * Filters classpath JARs down to those containing at least one native library for the
     * current platform. Pure-Java JARs are excluded so rebuilding app JARs does not
     * invalidate the extracted native library cache of unchanged runtime/backend JARs.
     */
    static List<Path> filterNativeClasspathJars(Collection<Path> jarEntries) {
        if (jarEntries == null || jarEntries.isEmpty()) {
            return List.of();
        }
        List<Path> nativeJars = new ArrayList<>();
        for (Path jarPath : jarEntries) {
            if (jarPath != null && Files.isRegularFile(jarPath) && hasPlatformNativeLibs(jarPath)) {
                nativeJars.add(jarPath);
            }
        }
        return nativeJars;
    }

    private static boolean hasPlatformNativeLibs(Path jarPath) {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (!name.contains(PLATFORM)) continue;
                String fileName = name.substring(name.lastIndexOf('/') + 1);
                if (isNativeLib(fileName)) {
                    return true;
                }
            }
        } catch (IOException e) {
            logger.log(Level.FINE, "Skipping unreadable JAR while checking native libs: " + jarPath, e);
        }
        return false;
    }

    /**
     * Extracts native libraries from {@code nativeJars} into {@code cacheDir} while holding both
     * an in-JVM mutex and an OS-level advisory {@link FileLock} on {@code .extract.lock}. This
     * prevents simultaneously spawned subprocesses (e.g. graph-matrix and embedding) from racing
     * to decompress the same gigabyte of native libraries concurrently.
     */
    static int extractNativeJarsWithLock(List<Path> nativeJars, Path cacheDir) {
        if (cacheDir == null || nativeJars == null || nativeJars.isEmpty()) {
            return 0;
        }
        synchronized (CLASSPATH_EXTRACT_LOCK) {
            try {
                Files.createDirectories(cacheDir);
            } catch (IOException e) {
                logger.log(Level.WARNING, "Cannot create native cache dir: " + cacheDir, e);
                return 0;
            }
            Path lockFile = cacheDir.resolve(EXTRACT_LOCK_FILE);
            try (FileChannel channel = FileChannel.open(
                    lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                int count = 0;
                for (Path jarPath : nativeJars) {
                    count += extractNativeLibsFromJar(jarPath, cacheDir);
                }
                return count;
            } catch (IOException e) {
                logger.log(Level.WARNING,
                        "Unable to lock native extraction cache " + cacheDir + "; extracting without file lock", e);
                int count = 0;
                for (Path jarPath : nativeJars) {
                    count += extractNativeLibsFromJar(jarPath, cacheDir);
                }
                return count;
            }
        }
    }

    /**
     * Acquires and retains a process-lifetime shared advisory {@link FileLock} on
     * {@code cacheDir/.in-use.lock} so concurrent startups and garbage collection skip this cache
     * while the JVM is alive. The OS kernel automatically releases the lock when the JVM exits.
     */
    static boolean acquireCacheInUseLock(Path cacheDir) {
        if (cacheDir == null) {
            return false;
        }
        Path normalized = cacheDir.toAbsolutePath().normalize();
        if (HELD_CACHE_LOCKS.containsKey(normalized)) {
            return true;
        }
        try {
            Files.createDirectories(normalized);
            Path lockFile = normalized.resolve(IN_USE_LOCK_FILE);
            FileChannel channel = FileChannel.open(
                    lockFile, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            try {
                FileLock lock = channel.tryLock(0L, Long.MAX_VALUE, true);
                if (lock != null) {
                    HeldCacheLock previous = HELD_CACHE_LOCKS.putIfAbsent(normalized, new HeldCacheLock(channel, lock));
                    if (previous != null) {
                        new HeldCacheLock(channel, lock).close();
                    }
                    return true;
                }
                channel.close();
                return false;
            } catch (IOException | OverlappingFileLockException e) {
                try {
                    channel.close();
                } catch (IOException ignored) {
                    // Best-effort close.
                }
                return HELD_CACHE_LOCKS.containsKey(normalized);
            }
        } catch (IOException e) {
            logger.log(Level.FINE, "Unable to acquire in-use lock for native cache " + normalized, e);
            return false;
        }
    }

    /** Releases a previously acquired in-use lock (intended for unit tests). */
    static void releaseCacheInUseLock(Path cacheDir) {
        if (cacheDir == null) {
            return;
        }
        HeldCacheLock held = HELD_CACHE_LOCKS.remove(cacheDir.toAbsolutePath().normalize());
        if (held != null) {
            held.close();
        }
    }

    /**
     * Returns {@code true} if any live JVM currently holds an advisory in-use or extraction lock on
     * {@code cacheDir}. Never creates or modifies files on disk, so dry-run GC checks are side-effect free.
     */
    public static boolean isClasspathCacheInUse(Path cacheDir) {
        if (cacheDir == null || !Files.isDirectory(cacheDir)) {
            return false;
        }
        Path normalized = cacheDir.toAbsolutePath().normalize();
        if (HELD_CACHE_LOCKS.containsKey(normalized)) {
            return true;
        }
        return isLockFileHeldByAnotherProcess(normalized.resolve(IN_USE_LOCK_FILE))
                || isLockFileHeldByAnotherProcess(normalized.resolve(EXTRACT_LOCK_FILE));
    }

    private static boolean isLockFileHeldByAnotherProcess(Path lockFile) {
        if (!Files.isRegularFile(lockFile)) {
            return false;
        }
        try (FileChannel channel = FileChannel.open(
                lockFile, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            FileLock exclusive = channel.tryLock(0L, Long.MAX_VALUE, false);
            if (exclusive == null) {
                return true;
            }
            exclusive.release();
            return false;
        } catch (OverlappingFileLockException e) {
            return true;
        } catch (NoSuchFileException e) {
            return false;
        } catch (IOException e) {
            logger.log(Level.FINE, "Unable to probe native cache lock " + lockFile, e);
            return false;
        }
    }

    /**
     * Isolate extracted JNI/native payloads by the exact platform native-library content set.
     * Reusing one flat directory allowed an old libnd4jcuda.so to survive a Java binding upgrade
     * and crash child JVMs with UnsatisfiedLinkError. For valid JARs containing platform native
     * libraries, fingerprinting ONLY the extracted native entries' {@code (fileName, size, crc)}
     * ensures that pure-Java/UI rebuilds, JAR redeployments, or {@code .boot-inf-extracted}
     * re-extractions with unchanged {@code .so/.dylib/.dll} payloads reuse the exact same cache
     * directory without copying gigabytes to disk again.
     */
    static Path versionedClasspathCache(Path cacheRoot, Collection<Path> entries) {
        if (cacheRoot == null) return null;
        try {
            Map<String, String> nativePayloads = new LinkedHashMap<>();
            List<Path> fallbackEntries = new ArrayList<>();
            for (Path entry : entries) {
                Path normalized = entry.toAbsolutePath().normalize();
                if (Files.isRegularFile(normalized)
                        && normalized.getFileName().toString().endsWith(".jar")
                        && collectPlatformNativeEntries(normalized, nativePayloads)) {
                    continue;
                }
                fallbackEntries.add(normalized);
            }
            return versionedClasspathCacheFromPayloads(cacheRoot, nativePayloads, fallbackEntries);
        } catch (IOException io) {
            throw new IllegalStateException("Unable to fingerprint native-library classpath", io);
        }
    }

    private static Path versionedClasspathCacheFromPayloads(
            Path cacheRoot, Map<String, String> nativePayloads, List<Path> fallbackEntries) {
        if (cacheRoot == null) return null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            if (!nativePayloads.isEmpty()) {
                digest.update("native-v2\0".getBytes(StandardCharsets.UTF_8));
                TreeMap<String, String> sorted = new TreeMap<>(nativePayloads);
                for (Map.Entry<String, String> nativeEntry : sorted.entrySet()) {
                    digest.update(nativeEntry.getKey().getBytes(StandardCharsets.UTF_8));
                    digest.update((byte) '=');
                    digest.update(nativeEntry.getValue().getBytes(StandardCharsets.UTF_8));
                    digest.update((byte) 0);
                }
            }
            for (Path normalized : fallbackEntries) {
                digest.update(normalized.toString().getBytes(StandardCharsets.UTF_8));
                if (Files.exists(normalized)) {
                    digest.update(Long.toString(Files.size(normalized)).getBytes(StandardCharsets.UTF_8));
                    digest.update(Long.toString(Files.getLastModifiedTime(normalized).toMillis())
                            .getBytes(StandardCharsets.UTF_8));
                    if (Files.isRegularFile(normalized)) {
                        updateByteSamples(digest, normalized);
                    }
                }
                digest.update((byte) 0);
            }
            String fingerprint = HexFormat.of().formatHex(digest.digest()).substring(0, 20);
            Path selected = cacheRoot.resolve(CLASSPATH_CACHE_PREFIX + fingerprint);
            Files.createDirectories(selected);
            Files.setLastModifiedTime(selected,
                    java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()));
            pruneClasspathCaches(cacheRoot, selected);
            return selected;
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        } catch (IOException io) {
            throw new IllegalStateException("Unable to fingerprint native-library classpath", io);
        }
    }

    private record NativeJarEntry(String entryName, String fileName, long size, long crc) { }

    private record FastPathResult(Path cacheDir) { }

    /**
     * Computes a lightweight fingerprint over classpath JAR stats plus small leading/trailing byte
     * samples (~8 KiB/JAR) so unchanged multi-GB fat JARs bypass full ZIP central-directory scans
     * while in-place overwrites (even with preserved size+mtime) still invalidate immediately.
     */
    private static String computeClasspathFastKey(List<Path> jarEntries) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update("cp-fast-v1\0".getBytes(StandardCharsets.UTF_8));
            digest.update(PLATFORM.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            for (Path jarPath : jarEntries) {
                Path normalized = jarPath.toAbsolutePath().normalize();
                digest.update(normalized.toString().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '|');
                if (Files.isRegularFile(normalized)) {
                    long size = Files.size(normalized);
                    long mtime = Files.getLastModifiedTime(normalized).toMillis();
                    digest.update(Long.toString(size).getBytes(StandardCharsets.UTF_8));
                    digest.update((byte) ':');
                    digest.update(Long.toString(mtime).getBytes(StandardCharsets.UTF_8));
                    updateBoundedByteSamples(digest, normalized, size, FAST_SAMPLE_BYTES);
                }
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest()).substring(0, 24);
        } catch (NoSuchAlgorithmException | IOException e) {
            logger.log(Level.FINE, "Skipping classpath fast-path key computation", e);
            return null;
        }
    }

    private static void updateBoundedByteSamples(MessageDigest digest, Path artifact, long size, int sampleSize)
            throws IOException {
        if (size <= 0L) return;
        try (SeekableByteChannel channel = Files.newByteChannel(artifact, StandardOpenOption.READ)) {
            ByteBuffer sample = ByteBuffer.allocate((int) Math.min(sampleSize, size));
            while (sample.hasRemaining() && channel.read(sample) >= 0) {
                // Fill leading sample.
            }
            digest.update(sample.array(), 0, sample.position());
            if (size > sampleSize) {
                channel.position(Math.max(0L, size - sampleSize));
                sample.clear();
                while (sample.hasRemaining() && channel.read(sample) >= 0) {
                    // Fill trailing EOCD/central-directory sample.
                }
                digest.update(sample.array(), 0, sample.position());
            }
        }
    }

    private static FastPathResult tryResolveFromClasspathIndex(Path cacheRoot, String fastKey) {
        Path indexFile = cacheRoot.resolve(CLASSPATH_INDEX_PREFIX + fastKey + ".txt");
        if (!Files.isRegularFile(indexFile, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            List<String> lines = Files.readAllLines(indexFile, StandardCharsets.UTF_8);
            if (lines.size() < 3
                    || !CLASSPATH_INDEX_HEADER.equals(lines.get(0))
                    || !("platform=" + PLATFORM).equals(lines.get(1))
                    || !lines.get(2).startsWith("cacheDir=")) {
                return null;
            }
            String cacheDirName = lines.get(2).substring("cacheDir=".length()).trim();
            if ("NONE".equals(cacheDirName)) {
                return new FastPathResult(null);
            }
            if (!cacheDirName.startsWith(CLASSPATH_CACHE_PREFIX)
                    || cacheDirName.contains("/") || cacheDirName.contains("\\") || cacheDirName.contains("..")) {
                return null;
            }
            Path cacheDir = cacheRoot.resolve(cacheDirName).normalize();
            if (!cacheDir.startsWith(cacheRoot.normalize()) || !Files.isDirectory(cacheDir)) {
                return null;
            }
            acquireCacheInUseLock(cacheDir);
            int verifiedCount = 0;
            for (int i = 3; i < lines.size(); i++) {
                String line = lines.get(i);
                if (line.isBlank()) continue;
                int sep = line.indexOf('\t');
                if (sep <= 0 || sep >= line.length() - 1) return null;
                String fileName = line.substring(0, sep);
                if (fileName.contains("/") || fileName.contains("\\") || fileName.contains("..")) return null;
                long expectedSize = Long.parseLong(line.substring(sep + 1));
                Path target = cacheDir.resolve(fileName);
                if (!Files.isRegularFile(target)) {
                    return null;
                }
                if (expectedSize >= 0 && Files.size(target) != expectedSize) {
                    return null;
                }
                verifiedCount++;
            }
            if (verifiedCount == 0) {
                return null;
            }
            try {
                Files.setLastModifiedTime(cacheDir,
                        java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()));
            } catch (IOException ignored) {
                // Best-effort touch for LRU cache pruning.
            }
            return new FastPathResult(cacheDir);
        } catch (IOException | NumberFormatException e) {
            logger.log(Level.FINE, "Ignoring stale classpath native index " + indexFile, e);
            return null;
        }
    }

    private static void writeClasspathIndex(
            Path cacheRoot, String fastKey, String cacheDirName, Map<String, Long> expectedSizes) {
        if (cacheRoot == null || fastKey == null) return;
        try {
            Files.createDirectories(cacheRoot);
            StringBuilder sb = new StringBuilder();
            sb.append(CLASSPATH_INDEX_HEADER).append('\n');
            sb.append("platform=").append(PLATFORM).append('\n');
            sb.append("cacheDir=").append(cacheDirName).append('\n');
            for (Map.Entry<String, Long> entry : expectedSizes.entrySet()) {
                sb.append(entry.getKey()).append('\t').append(entry.getValue()).append('\n');
            }
            Path target = cacheRoot.resolve(CLASSPATH_INDEX_PREFIX + fastKey + ".txt");
            Path temp = Files.createTempFile(cacheRoot, CLASSPATH_INDEX_PREFIX, ".tmp");
            try {
                Files.writeString(temp, sb.toString(), StandardCharsets.UTF_8);
                try {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
            pruneClasspathIndexFiles(cacheRoot, target);
        } catch (IOException e) {
            logger.log(Level.FINE, "Could not persist classpath native index", e);
        }
    }

    private static void pruneClasspathIndexFiles(Path cacheRoot, Path keep) {
        try (Stream<Path> children = Files.list(cacheRoot)) {
            List<Path> indices = children
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().startsWith(CLASSPATH_INDEX_PREFIX)
                            && p.getFileName().toString().endsWith(".txt"))
                    .sorted(Comparator.comparingLong(NativeLibraryResolver::lastModifiedMillis).reversed())
                    .collect(Collectors.toList());
            Path normalizedKeep = keep.toAbsolutePath().normalize();
            int retained = 0;
            for (Path index : indices) {
                if (index.toAbsolutePath().normalize().equals(normalizedKeep)) {
                    retained++;
                    continue;
                }
                if (retained < MAX_CLASSPATH_INDEX_FILES) {
                    retained++;
                    continue;
                }
                Files.deleteIfExists(index);
            }
        } catch (IOException ignored) {
            // Best-effort cleanup.
        }
    }

    private static List<NativeJarEntry> scanJarForPlatformNativeEntries(Path artifact) {
        List<JarEntry> matched = new ArrayList<>();
        try (JarFile jar = new JarFile(artifact.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (!name.contains(PLATFORM)) continue;
                String fileName = name.substring(name.lastIndexOf('/') + 1);
                if (isNativeLib(fileName)) {
                    matched.add(entry);
                }
            }
            if (matched.isEmpty()) {
                return List.of();
            }
            matched.sort(Comparator.comparing(JarEntry::getName));
            List<NativeJarEntry> result = new ArrayList<>(matched.size());
            for (JarEntry entry : matched) {
                String name = entry.getName();
                String fileName = name.substring(name.lastIndexOf('/') + 1);
                long crc = entry.getCrc();
                long size = entry.getSize();
                if (crc < 0 || size < 0) {
                    CRC32 crc32 = new CRC32();
                    long computedSize = 0L;
                    byte[] buffer = new byte[8192];
                    try (InputStream is = jar.getInputStream(entry)) {
                        int read;
                        while ((read = is.read(buffer)) >= 0) {
                            crc32.update(buffer, 0, read);
                            computedSize += read;
                        }
                    }
                    crc = crc32.getValue();
                    size = computedSize;
                }
                result.add(new NativeJarEntry(name, fileName, size, crc));
            }
            return result;
        } catch (IOException e) {
            logger.log(Level.FINE, "Skipping unreadable JAR while scanning native libs: " + artifact, e);
            return null;
        }
    }

    private static int extractMatchedNativeEntriesWithLock(
            Map<Path, List<NativeJarEntry>> matchedByJar, Path cacheDir) {
        if (cacheDir == null || matchedByJar == null || matchedByJar.isEmpty()) {
            return 0;
        }
        // Quick unlocked check: if every expected native file is already extracted with matching
        // size, skip acquiring the exclusive .extract.lock and re-opening any multi-GB JAR.
        int alreadyPresent = countAlreadyExtracted(matchedByJar, cacheDir);
        if (alreadyPresent >= 0) {
            return alreadyPresent;
        }
        synchronized (CLASSPATH_EXTRACT_LOCK) {
            try {
                Files.createDirectories(cacheDir);
            } catch (IOException e) {
                logger.log(Level.WARNING, "Cannot create native cache dir: " + cacheDir, e);
                return 0;
            }
            Path lockFile = cacheDir.resolve(EXTRACT_LOCK_FILE);
            try (FileChannel channel = FileChannel.open(
                    lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                return extractMatchedNativeEntries(matchedByJar, cacheDir);
            } catch (IOException e) {
                logger.log(Level.WARNING,
                        "Unable to lock native extraction cache " + cacheDir + "; extracting without file lock", e);
                return extractMatchedNativeEntries(matchedByJar, cacheDir);
            }
        }
    }

    private static int countAlreadyExtracted(Map<Path, List<NativeJarEntry>> matchedByJar, Path cacheDir) {
        int count = 0;
        for (List<NativeJarEntry> entries : matchedByJar.values()) {
            for (NativeJarEntry entry : entries) {
                Path target = cacheDir.resolve(entry.fileName);
                try {
                    if (!Files.isRegularFile(target)
                            || (entry.size >= 0 && Files.size(target) != entry.size)) {
                        return -1;
                    }
                } catch (IOException e) {
                    return -1;
                }
                count++;
            }
        }
        return count;
    }

    private static int extractMatchedNativeEntries(
            Map<Path, List<NativeJarEntry>> matchedByJar, Path targetDir) {
        int count = 0;
        for (Map.Entry<Path, List<NativeJarEntry>> jarEntry : matchedByJar.entrySet()) {
            Path jarPath = jarEntry.getKey();
            List<NativeJarEntry> entries = jarEntry.getValue();
            List<NativeJarEntry> missing = new ArrayList<>();
            for (NativeJarEntry entry : entries) {
                Path target = targetDir.resolve(entry.fileName);
                try {
                    if (Files.isRegularFile(target)
                            && (entry.size < 0 || Files.size(target) == entry.size)) {
                        count++;
                        continue;
                    }
                } catch (IOException ignored) {
                    // Fall through to extraction.
                }
                missing.add(entry);
            }
            if (missing.isEmpty()) continue;
            try (JarFile jar = new JarFile(jarPath.toFile())) {
                Files.createDirectories(targetDir);
                for (NativeJarEntry entry : missing) {
                    JarEntry zipEntry = jar.getJarEntry(entry.entryName);
                    if (zipEntry == null) continue;
                    Path target = targetDir.resolve(entry.fileName);
                    Path temp = Files.createTempFile(targetDir, "." + entry.fileName + "-", ".tmp");
                    try {
                        try (InputStream is = jar.getInputStream(zipEntry)) {
                            Files.copy(is, temp, StandardCopyOption.REPLACE_EXISTING);
                        }
                        if (entry.size >= 0 && Files.size(temp) != entry.size) {
                            throw new IOException("Incomplete native extraction for " + entry.fileName);
                        }
                        temp.toFile().setExecutable(true);
                        try {
                            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                                    StandardCopyOption.ATOMIC_MOVE);
                        } catch (AtomicMoveNotSupportedException unsupported) {
                            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                        }
                    } finally {
                        Files.deleteIfExists(temp);
                    }
                    logger.fine("Extracted: " + entry.fileName + " from " + jarPath.getFileName());
                    count++;
                }
            } catch (IOException e) {
                logger.log(Level.FINE, "Skipping " + jarPath.getFileName(), e);
            }
        }
        return count;
    }

    private static void pruneClasspathCaches(Path cacheRoot, Path selected) {
        if (!Files.isDirectory(cacheRoot)) {
            return;
        }
        Path normalizedSelected = selected != null ? selected.toAbsolutePath().normalize() : null;
        try (Stream<Path> children = Files.list(cacheRoot)) {
            List<Path> caches = children
                    .filter(Files::isDirectory)
                    .filter(path -> !Files.isSymbolicLink(path))
                    .filter(path -> path.getFileName().toString().startsWith(CLASSPATH_CACHE_PREFIX))
                    .sorted(Comparator.comparingLong(NativeLibraryResolver::lastModifiedMillis)
                            .reversed())
                    .collect(Collectors.toList());
            int retained = 1; // Reserve one slot for the selected fingerprint.
            long staleBefore = System.currentTimeMillis() - CLASSPATH_CACHE_GRACE_MILLIS;
            for (Path cache : caches) {
                Path normalized = cache.toAbsolutePath().normalize();
                if (normalized.equals(normalizedSelected)) {
                    continue;
                }
                if (isClasspathCacheInUse(normalized)) {
                    retained++;
                    continue;
                }
                if (retained < MAX_CLASSPATH_NATIVE_CACHES) {
                    retained++;
                    continue;
                }
                boolean hasLockProtocol = Files.isRegularFile(normalized.resolve(IN_USE_LOCK_FILE));
                if (hasLockProtocol || lastModifiedMillis(normalized) < staleBefore) {
                    deleteTreeBestEffort(normalized);
                }
            }
        } catch (IOException e) {
            logger.log(Level.FINE, "Unable to prune stale native classpath caches", e);
        }
    }

    private static long lastModifiedMillis(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException ignored) {
            return Long.MIN_VALUE;
        }
    }

    private static void deleteTreeBestEffort(Path root) {
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // A running JVM may still have a platform library open; retain that cache.
                }
            });
        } catch (IOException ignored) {
            // Cache cleanup is opportunistic and must never block runtime startup.
        }
    }

    private static boolean collectPlatformNativeEntries(Path artifact, Map<String, String> nativePayloads)
            throws IOException {
        List<JarEntry> matched = new ArrayList<>();
        try (JarFile jar = new JarFile(artifact.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                String fileName = name.substring(name.lastIndexOf('/') + 1);
                if (!entry.isDirectory() && name.contains(PLATFORM) && isNativeLib(fileName)) {
                    matched.add(entry);
                }
            }
            if (matched.isEmpty()) {
                return false;
            }
            matched.sort(Comparator.comparing(JarEntry::getName));
            for (JarEntry entry : matched) {
                String name = entry.getName();
                String fileName = name.substring(name.lastIndexOf('/') + 1);
                if (nativePayloads.containsKey(fileName)) {
                    continue;
                }
                long crc = entry.getCrc();
                long size = entry.getSize();
                if (crc < 0 || size < 0) {
                    CRC32 crc32 = new CRC32();
                    long computedSize = 0L;
                    byte[] buffer = new byte[8192];
                    try (InputStream is = jar.getInputStream(entry)) {
                        int read;
                        while ((read = is.read(buffer)) >= 0) {
                            crc32.update(buffer, 0, read);
                            computedSize += read;
                        }
                    }
                    crc = crc32.getValue();
                    size = computedSize;
                }
                nativePayloads.put(fileName, size + ":" + crc);
            }
            return true;
        } catch (java.util.zip.ZipException notAJar) {
            // A file with a .jar suffix can still be an incomplete download or test fixture.
            // Fall through to byte sampling so cache invalidation remains deterministic.
            return false;
        }
    }

    private static void updateByteSamples(MessageDigest digest, Path artifact) throws IOException {
        final int sampleSize = 64 * 1024;
        long size = Files.size(artifact);
        try (SeekableByteChannel channel = Files.newByteChannel(artifact, StandardOpenOption.READ)) {
            ByteBuffer sample = ByteBuffer.allocate((int) Math.min(sampleSize, size));
            while (sample.hasRemaining() && channel.read(sample) >= 0) {
                // Fill the leading sample.
            }
            digest.update(sample.array(), 0, sample.position());
            if (size > sampleSize) {
                channel.position(Math.max(0L, size - sampleSize));
                sample.clear();
                while (sample.hasRemaining() && channel.read(sample) >= 0) {
                    // Fill the trailing ZIP central-directory sample.
                }
                digest.update(sample.array(), 0, sample.position());
            }
        }
    }

    /**
     * Finds subdirectories within a classpath directory entry that contain
     * native libs for the current platform.  Handles layouts like:
     * <pre>
     *   target/classes/org/bytedeco/cuda/linux-x86_64/libjnicudart.so
     *   target/classes/org/nd4j/.../linux-x86_64/libjnind4jcuda.so
     * </pre>
     */
    private static List<Path> findPlatformNativeLibDirs(Path root) {
        List<Path> dirs = new ArrayList<>();
        try {
            Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), 10, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (isNativeLib(file.getFileName().toString())) {
                        // Only include if the path contains the platform string
                        if (file.toString().contains(PLATFORM)) {
                            Path parent = file.getParent();
                            if (parent != null && !dirs.contains(parent)) {
                                dirs.add(parent);
                            }
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            logger.log(Level.FINE, "Error scanning classpath dir: " + root, e);
        }
        return dirs;
    }

    // ======================== JAR extraction ========================

    /**
     * Extracts native libs from a JAR that match the current platform.
     * Scans every entry — no assumptions about internal package structure.
     *
     * @return number of files extracted
     */
    private static int extractNativeLibsFromJar(Path jarPath, Path targetDir) {
        if (targetDir == null) return 0;

        int count = 0;
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName();

                // Must be for our platform and be a native lib
                if (!name.contains(PLATFORM)) continue;
                String fileName = name.substring(name.lastIndexOf('/') + 1);
                if (!isNativeLib(fileName)) continue;

                // Ensure target dir exists (lazy create)
                if (count == 0) {
                    try {
                        Files.createDirectories(targetDir);
                    } catch (IOException e) {
                        logger.log(Level.WARNING, "Cannot create cache dir: " + targetDir, e);
                        return 0;
                    }
                }

                Path target = targetDir.resolve(fileName);
                if (Files.isRegularFile(target)
                        && (entry.getSize() < 0 || Files.size(target) == entry.getSize())) {
                    count++; // Already extracted, still counts as available
                    continue;
                }

                Path temp = Files.createTempFile(targetDir, "." + fileName + "-", ".tmp");
                try {
                    try (InputStream is = jar.getInputStream(entry)) {
                        Files.copy(is, temp, StandardCopyOption.REPLACE_EXISTING);
                    }
                    if (entry.getSize() >= 0 && Files.size(temp) != entry.getSize()) {
                        throw new IOException("Incomplete native extraction for " + fileName);
                    }
                    temp.toFile().setExecutable(true);
                    try {
                        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                                StandardCopyOption.ATOMIC_MOVE);
                    } catch (AtomicMoveNotSupportedException unsupported) {
                        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(temp);
                }
                logger.fine("Extracted: " + fileName + " from " + jarPath.getFileName());
                count++;
            }
        } catch (IOException e) {
            // Not a valid JAR or can't read — skip silently
            logger.log(Level.FINE, "Skipping " + jarPath.getFileName(), e);
        }
        return count;
    }

    // ======================== JavaCPP cache scanning ========================

    /**
     * Scans the JavaCPP cache for directories containing platform native libs.
     */
    private static List<Path> findInJavaCppCache(Path cacheDir) {
        List<Path> result = new ArrayList<>();
        List<Path> zludaOnly = new ArrayList<>();
        try (Stream<Path> topLevel = Files.list(cacheDir)) {
            for (Path entry : topLevel.collect(Collectors.toList())) {
                if (!Files.isDirectory(entry)) continue;
                if (!entry.getFileName().toString().contains(PLATFORM)) continue;
                List<Path> found = findNativeLibDirectories(entry);
                if (entry.getFileName().toString().contains("-zluda")) {
                    // Deferred: the ZLUDA-shim bindings shadow the plain CUDA build when both
                    // are cached (both match PLATFORM as a substring). Only keep them when no
                    // plain nd4j-cuda bindings dir exists for this platform — on NVIDIA boxes
                    // the shim's ROCm HIP pool is absent and even a 4-byte Nd4j allocation
                    // then fails at backend init.
                    zludaOnly.addAll(found);
                } else {
                    result.addAll(found);
                }
            }
        } catch (IOException e) {
            logger.log(Level.FINE, "Error scanning JavaCPP cache: " + cacheDir, e);
        }
        boolean plainCudaPresent = result.stream().anyMatch(
                path -> path.toString().contains("nd4j-cuda")
                        && !path.toString().contains("-zluda"));
        if (!plainCudaPresent) {
            result.addAll(zludaOnly);
        }

        // Sort: javacpp base first, then blas, then everything else
        result.sort((a, b) -> {
            int ao = libPathOrder(a.toString());
            int bo = libPathOrder(b.toString());
            return Integer.compare(ao, bo);
        });

        return result;
    }

    private static int libPathOrder(String path) {
        if (path.contains("javacpp") && !path.contains("nd4j")) return 0;
        if (path.contains("openblas")) return 1;
        if (path.contains("mkl")) return 2;
        return 3;
    }

    // ======================== Maven repo scanning ========================

    /**
     * Scans Maven local repo for classifier JARs containing native libs.
     * Finds any JAR whose name contains the platform string and extracts
     * native libs from it.
     */
    private static List<Path> scanMavenRepoAndExtract(Path targetDir) {
        Path m2Repo = getMavenLocalRepo();
        if (m2Repo == null || !Files.isDirectory(m2Repo)) return List.of();

        try {
            Files.createDirectories(targetDir);
        } catch (IOException e) {
            logger.log(Level.WARNING, "Cannot create target dir: " + targetDir, e);
            return List.of();
        }

        // Find all JARs with the platform in their name
        List<Path> classifierJars = new ArrayList<>();
        String platformSuffix = "-" + PLATFORM + ".jar";
        try {
            Files.walkFileTree(m2Repo, EnumSet.noneOf(FileVisitOption.class), 10, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (file.getFileName().toString().endsWith(platformSuffix)) {
                        classifierJars.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(m2Repo)) return FileVisitResult.CONTINUE;
                    String n = dir.getFileName().toString();
                    if (n.startsWith(".")) return FileVisitResult.SKIP_SUBTREE;
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            logger.log(Level.WARNING, "Error scanning Maven repo", e);
        }

        if (classifierJars.isEmpty()) return List.of();

        // Sort: javacpp first
        classifierJars.sort(Comparator.comparing(p -> {
            String n = p.getFileName().toString();
            return n.contains("javacpp") ? "0" + n : "1" + n;
        }));

        logger.info("Found " + classifierJars.size() + " classifier JARs in Maven repo");
        boolean any = false;
        for (Path jar : classifierJars) {
            if (extractNativeLibsFromJar(jar, targetDir) > 0) {
                any = true;
            }
        }

        return any ? List.of(targetDir) : List.of();
    }

    // ======================== Utility ========================

    private static List<Path> findNativeLibDirectories(Path root) {
        List<Path> dirs = new ArrayList<>();
        try {
            Files.walkFileTree(root, EnumSet.of(FileVisitOption.FOLLOW_LINKS), 10, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (isNativeLib(file.getFileName().toString())) {
                        Path parent = file.getParent();
                        if (parent != null && !dirs.contains(parent)) {
                            dirs.add(parent);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            logger.log(Level.FINE, "Error walking " + root, e);
        }
        return dirs;
    }

    private static boolean isNativeLib(String fileName) {
        return fileName.endsWith(".so") || fileName.contains(".so.")
                || fileName.endsWith(".dylib") || fileName.endsWith(".dll");
    }

    private static boolean containsAnyNativeLib(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) return false;
        try (Stream<Path> files = Files.list(dir)) {
            return files.anyMatch(f -> isNativeLib(f.getFileName().toString()));
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Native-lib directories under a dist lib/ root: the root itself when the
     * layout is flat, else every nested directory holding natives (assembly
     * unpack layouts preserve jar-internal paths).
     */
    private static List<Path> libDirsUnder(Path libRoot, String label) {
        if (libRoot == null || !Files.isDirectory(libRoot)) return List.of();
        List<Path> directories = new ArrayList<>();
        if (containsAnyNativeLib(libRoot)) {
            logger.info("Using native libs from " + label + ": " + libRoot);
            directories.add(libRoot);
        }
        List<Path> nested = findNativeLibDirectories(libRoot);
        if (!nested.isEmpty()) {
            logger.info("Using native libs from " + label + " (nested, " + nested.size() + " dirs): " + libRoot);
        }
        for (Path directory : nested) {
            if (!directories.contains(directory)) {
                directories.add(directory);
            }
        }
        return directories;
    }

    private static boolean hasClassifierJarsOnClasspath() {
        for (Path entry : collectClasspathAndLoaderEntries(
                System.getProperty("java.class.path", ""), resolveLoaderPath())) {
            String path = entry.toString();
            if (path.contains(PLATFORM + ".jar") || path.contains(PLATFORM + "-")) {
                return true;
            }
        }
        return false;
    }

    private static Path getBinaryDirectory() {
        if (NativeImageInfo.isRunningInNativeImage()) {
            String execPath = NativeImageInfo.getExecutablePath();
            if (execPath != null) {
                return Path.of(execPath).toAbsolutePath().getParent();
            }
        }
        return Path.of(".").toAbsolutePath().normalize();
    }

    private static Path getJavaCppCacheDir() {
        // System property → env var → default
        String prop = System.getProperty("org.bytedeco.javacpp.cachedir");
        if (prop != null) return Path.of(prop);
        String env = System.getenv("JAVACPP_CACHEDIR");
        if (env != null) return Path.of(env);
        String home = System.getProperty("user.home");
        return home != null ? Path.of(home, JAVACPP_CACHE_DEFAULT) : null;
    }

    private static Path getKompileNativeLibDir() {
        // System property → env var → default
        String dataDir = System.getProperty("kompile.data.dir");
        if (dataDir == null) dataDir = System.getenv("KOMPILE_DATA_DIR");
        if (dataDir == null) dataDir = System.getProperty("user.home") + "/.kompile";
        return Path.of(dataDir, KOMPILE_NATIVE_LIBS, PLATFORM);
    }

    private static Path getMavenLocalRepo() {
        // 1. Explicit system property
        String prop = System.getProperty("maven.repo.local");
        if (prop != null && Files.isDirectory(Path.of(prop))) return Path.of(prop);

        // 2. MAVEN_REPO_LOCAL env var
        String envRepo = System.getenv("MAVEN_REPO_LOCAL");
        if (envRepo != null && Files.isDirectory(Path.of(envRepo))) return Path.of(envRepo);

        // 3. M2_HOME env var → $M2_HOME/repository
        String m2Home = System.getenv("M2_HOME");
        if (m2Home != null) {
            Path repo = Path.of(m2Home, "repository");
            if (Files.isDirectory(repo)) return repo;
        }

        // 4. MAVEN_HOME env var → $MAVEN_HOME/repository
        String mavenHome = System.getenv("MAVEN_HOME");
        if (mavenHome != null) {
            Path repo = Path.of(mavenHome, "repository");
            if (Files.isDirectory(repo)) return repo;
        }

        // 5. Default: ~/.m2/repository
        String home = System.getProperty("user.home");
        if (home != null) {
            Path repo = Path.of(home, ".m2", "repository");
            if (Files.isDirectory(repo)) return repo;
        }

        return null;
    }

    private static String detectPlatform() {
        String osName = System.getProperty("os.name", "").toLowerCase();
        String osArch = System.getProperty("os.arch", "").toLowerCase();

        String os;
        if (osName.contains("linux")) os = "linux";
        else if (osName.contains("mac") || osName.contains("darwin")) os = "macosx";
        else if (osName.contains("win")) os = "windows";
        else os = osName.replaceAll("\\s+", "").toLowerCase();

        String arch;
        if (osArch.contains("aarch64") || osArch.contains("arm64")) arch = "arm64";
        else if (osArch.contains("amd64") || osArch.contains("x86_64")) arch = "x86_64";
        else arch = osArch;

        return os + "-" + arch;
    }
}

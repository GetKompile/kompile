/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.models;

import ai.kompile.cli.common.SafePaths;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Slim read/merge view of the ND4J / DSP troubleshooting flags inside the shared
 * {@code ~/.kompile/config/nd4j-environment-config.json} managed by Kompile.
 *
 * <p>Only mutates the eight diagnostic keys ({@code dspDiagnostics}, {@code dspDiagnosticsLevel},
 * {@code servingLogLevel}, {@code opTiming}, {@code tritonVerbose}, {@code debug}, {@code verbose},
 * {@code javacppLoggerDebug}) while preserving every other field written by
 * {@code kompile-app-main} untouched.</p>
 */
public record LocalModelDiagnosticsConfig(
        String dspDiagnostics,
        String dspDiagnosticsLevel,
        boolean opTiming,
        boolean tritonVerbose,
        boolean debug,
        boolean verbose,
        boolean javacppLoggerDebug,
        String servingLogLevel) {

    public static final String DSP_DIAGNOSTICS_PROP = "nd4j.dsp.diagnostics";
    public static final String DSP_DIAGNOSTICS_LEVEL_PROP = "nd4j.dsp.diagnostics.level";
    public static final String OP_TIMING_PROP = "nd4j.op.timing";
    public static final String JAVACPP_DEBUG_PROP = "org.bytedeco.javacpp.logger.debug";
    public static final String SERVING_LOG_LEVEL_PROP = "kompile.serving.logLevel";
    public static final String DSP_DIAGNOSTICS_ENV = "ND4J_DSP_DIAGNOSTICS";
    public static final String DSP_DIAGNOSTICS_LEVEL_ENV = "ND4J_DSP_DIAGNOSTICS_LEVEL";
    public static final String OP_TIMING_ENV = "ND4J_OP_TIMING";
    public static final String DEFAULT_SERVING_LOG_LEVEL = "WARN";

    public static final List<String> RECOMMENDED_DSP_PRESETS = List.of(
            "",
            "ALL",
            "COMPILE,TIMING,PHASE",
            "GRAPH_REPLAY,SEGMENT",
            "EXECUTE,TIMING",
            "MEMORY,BACKEND",
            "COMPILE,JIT");

    private static final Set<String> VALID_LEVELS = Set.of("summary", "detailed", "full");
    private static final Set<String> VALID_SERVING_LOG_LEVELS = Set.of("ERROR", "WARN", "INFO", "DEBUG");
    private static final Pattern SAFE_CATEGORIES = Pattern.compile("^[A-Za-z0-9_, -]{0,200}$");
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Object IO_LOCK = new Object();

    public static final LocalModelDiagnosticsConfig OFF =
            new LocalModelDiagnosticsConfig("", "full", false, false, false, false, false, DEFAULT_SERVING_LOG_LEVEL);

    public LocalModelDiagnosticsConfig(
            String dspDiagnostics,
            String dspDiagnosticsLevel,
            boolean opTiming,
            boolean tritonVerbose,
            boolean debug,
            boolean verbose,
            boolean javacppLoggerDebug) {
        this(dspDiagnostics, dspDiagnosticsLevel, opTiming, tritonVerbose, debug, verbose, javacppLoggerDebug,
                DEFAULT_SERVING_LOG_LEVEL);
    }

    public LocalModelDiagnosticsConfig {
        dspDiagnostics = normalizeDspDiagnostics(dspDiagnostics);
        dspDiagnosticsLevel = normalizeDspLevel(dspDiagnosticsLevel);
        servingLogLevel = normalizeServingLogLevel(servingLogLevel);
    }

    public static Path configFile(Path kompileHome) {
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        return normHome.resolve("config").resolve("nd4j-environment-config.json");
    }

    public static String normalizeDspDiagnostics(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || "off".equalsIgnoreCase(trimmed) || "none".equalsIgnoreCase(trimmed)) {
            return "";
        }
        if (!SAFE_CATEGORIES.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "Invalid dspDiagnostics value (use comma-separated categories like ALL or GRAPH_REPLAY,SEGMENT): " + raw);
        }
        String[] parts = trimmed.split(",");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            String token = part.trim().toUpperCase(Locale.ROOT);
            if (token.isEmpty()) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(token);
        }
        return sb.toString();
    }

    public static String normalizeDspLevel(String raw) {
        if (raw == null || raw.isBlank()) {
            return "full";
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if ("0".equals(lower)) return "summary";
        if ("1".equals(lower)) return "detailed";
        if ("2".equals(lower)) return "full";
        if (!VALID_LEVELS.contains(lower)) {
            throw new IllegalArgumentException(
                    "Invalid dspDiagnosticsLevel: " + raw + " (expected: summary, detailed, or full)");
        }
        return lower;
    }

    public static String normalizeServingLogLevel(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_SERVING_LOG_LEVEL;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if ("DEFAULT".equals(upper) || "OFF".equals(upper)) {
            return DEFAULT_SERVING_LOG_LEVEL;
        }
        if (!VALID_SERVING_LOG_LEVELS.contains(upper)) {
            throw new IllegalArgumentException(
                    "Invalid servingLogLevel: " + raw + " (expected: ERROR, WARN, INFO, or DEBUG)");
        }
        return upper;
    }

    public boolean anyEnabled() {
        return !dspDiagnostics.isEmpty()
                || opTiming
                || tritonVerbose
                || debug
                || verbose
                || javacppLoggerDebug
                || !DEFAULT_SERVING_LOG_LEVEL.equals(servingLogLevel);
    }

    /**
     * JVM {@code -D} system properties that must be set before ND4J / native {@code libnd4j}
     * or Logback initializes in a serving subprocess.
     */
    public Map<String, String> toJvmProperties() {
        Map<String, String> props = new LinkedHashMap<>();
        if (!dspDiagnostics.isEmpty()) {
            props.put(DSP_DIAGNOSTICS_PROP, dspDiagnostics);
            props.put(DSP_DIAGNOSTICS_LEVEL_PROP, dspDiagnosticsLevel);
        }
        if (opTiming) {
            props.put(OP_TIMING_PROP, "true");
        }
        if (javacppLoggerDebug) {
            props.put(JAVACPP_DEBUG_PROP, "true");
        }
        if (!DEFAULT_SERVING_LOG_LEVEL.equals(servingLogLevel)) {
            props.put(SERVING_LOG_LEVEL_PROP, servingLogLevel);
        }
        return props;
    }

    /**
     * Process environment variables read directly by native {@code libnd4j}
     * ({@code DspConfig::initFromEnvironment()} / {@code DspDiagnostics::applyDspConfig()})
     * when the serving subprocess boots.
     */
    public Map<String, String> toEnvironmentVariables() {
        Map<String, String> env = new LinkedHashMap<>();
        if (!dspDiagnostics.isEmpty()) {
            env.put(DSP_DIAGNOSTICS_ENV, dspDiagnostics);
            env.put(DSP_DIAGNOSTICS_LEVEL_ENV, dspDiagnosticsLevel);
        }
        if (opTiming) {
            env.put(OP_TIMING_ENV, "true");
        }
        return env;
    }

    /** Deterministic signature included in warm-server reuse checks. */
    public String signature() {
        String base = "dsp=" + (dspDiagnostics.isEmpty() ? "off" : dspDiagnostics + ":" + dspDiagnosticsLevel)
                + ",opTiming=" + opTiming
                + ",tritonVerbose=" + tritonVerbose
                + ",debug=" + debug
                + ",verbose=" + verbose
                + ",javacppDebug=" + javacppLoggerDebug;
        if (!DEFAULT_SERVING_LOG_LEVEL.equals(servingLogLevel)) {
            base += ",logLevel=" + servingLogLevel;
        }
        return base;
    }

    public ObjectNode toJson() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("dspDiagnostics", dspDiagnostics);
        node.put("dspDiagnosticsLevel", dspDiagnosticsLevel);
        node.put("opTiming", opTiming);
        node.put("tritonVerbose", tritonVerbose);
        node.put("debug", debug);
        node.put("verbose", verbose);
        node.put("javacppLoggerDebug", javacppLoggerDebug);
        node.put("servingLogLevel", servingLogLevel);
        node.put("anyEnabled", anyEnabled());
        return node;
    }

    public static LocalModelDiagnosticsConfig load(Path kompileHome) {
        Path file = configFile(kompileHome);
        synchronized (IO_LOCK) {
            if (!Files.isRegularFile(file)) {
                return OFF;
            }
            try {
                JsonNode root = MAPPER.readTree(file.toFile());
                if (root == null || !root.isObject()) {
                    return OFF;
                }
                return fromJsonNode(root);
            } catch (IOException | RuntimeException e) {
                return OFF;
            }
        }
    }

    public static LocalModelDiagnosticsConfig fromJsonNode(JsonNode root) {
        if (root == null || !root.isObject()) {
            return OFF;
        }
        String dsp = root.has("dspDiagnostics") && !root.get("dspDiagnostics").isNull()
                ? root.get("dspDiagnostics").asText("") : "";
        String level = root.has("dspDiagnosticsLevel") && !root.get("dspDiagnosticsLevel").isNull()
                ? root.get("dspDiagnosticsLevel").asText("full") : "full";
        boolean opTiming = root.path("opTiming").asBoolean(false);
        boolean tritonVerbose = root.path("tritonVerbose").asBoolean(false);
        boolean debug = root.path("debug").asBoolean(false);
        boolean verbose = root.path("verbose").asBoolean(false);
        boolean javacppDebug = root.path("javacppLoggerDebug").asBoolean(false);
        String logLevel = root.has("servingLogLevel") && !root.get("servingLogLevel").isNull()
                ? root.get("servingLogLevel").asText(DEFAULT_SERVING_LOG_LEVEL) : DEFAULT_SERVING_LOG_LEVEL;
        return new LocalModelDiagnosticsConfig(
                safeNormalizeDsp(dsp), safeNormalizeLevel(level),
                opTiming, tritonVerbose, debug, verbose, javacppDebug,
                safeNormalizeServingLogLevel(logLevel));
    }

    private static String safeNormalizeDsp(String raw) {
        try {
            return normalizeDspDiagnostics(raw);
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    private static String safeNormalizeLevel(String raw) {
        try {
            return normalizeDspLevel(raw);
        } catch (IllegalArgumentException ignored) {
            return "full";
        }
    }

    private static String safeNormalizeServingLogLevel(String raw) {
        try {
            return normalizeServingLogLevel(raw);
        } catch (IllegalArgumentException ignored) {
            return DEFAULT_SERVING_LOG_LEVEL;
        }
    }

    public static LocalModelDiagnosticsConfig update(
            Path kompileHome,
            String dspDiagnostics, boolean hasDspDiagnostics,
            String dspDiagnosticsLevel, boolean hasDspDiagnosticsLevel,
            Boolean opTiming,
            Boolean tritonVerbose,
            Boolean debug,
            Boolean verbose,
            Boolean javacppLoggerDebug) throws IOException {
        return update(
                kompileHome,
                dspDiagnostics, hasDspDiagnostics,
                dspDiagnosticsLevel, hasDspDiagnosticsLevel,
                opTiming, tritonVerbose, debug, verbose, javacppLoggerDebug,
                null, false);
    }

    public static LocalModelDiagnosticsConfig update(
            Path kompileHome,
            String dspDiagnostics, boolean hasDspDiagnostics,
            String dspDiagnosticsLevel, boolean hasDspDiagnosticsLevel,
            Boolean opTiming,
            Boolean tritonVerbose,
            Boolean debug,
            Boolean verbose,
            Boolean javacppLoggerDebug,
            String servingLogLevel, boolean hasServingLogLevel) throws IOException {
        Path file = configFile(kompileHome);
        synchronized (IO_LOCK) {
            ObjectNode root = readExistingOrCreate(file);
            LocalModelDiagnosticsConfig current = fromJsonNode(root);

            String nextDsp = hasDspDiagnostics ? normalizeDspDiagnostics(dspDiagnostics) : current.dspDiagnostics();
            String nextLevel = hasDspDiagnosticsLevel ? normalizeDspLevel(dspDiagnosticsLevel) : current.dspDiagnosticsLevel();
            boolean nextOpTiming = opTiming != null ? opTiming : current.opTiming();
            boolean nextTritonVerbose = tritonVerbose != null ? tritonVerbose : current.tritonVerbose();
            boolean nextDebug = debug != null ? debug : current.debug();
            boolean nextVerbose = verbose != null ? verbose : current.verbose();
            boolean nextJavacppDebug = javacppLoggerDebug != null ? javacppLoggerDebug : current.javacppLoggerDebug();
            String nextServingLogLevel = hasServingLogLevel
                    ? normalizeServingLogLevel(servingLogLevel) : current.servingLogLevel();

            LocalModelDiagnosticsConfig updated = new LocalModelDiagnosticsConfig(
                    nextDsp, nextLevel, nextOpTiming, nextTritonVerbose,
                    nextDebug, nextVerbose, nextJavacppDebug, nextServingLogLevel);
            applyToObjectNode(root, updated);
            writeAtomically(file, root);
            return updated;
        }
    }

    public static LocalModelDiagnosticsConfig reset(Path kompileHome) throws IOException {
        Path file = configFile(kompileHome);
        synchronized (IO_LOCK) {
            ObjectNode root = readExistingOrCreate(file);
            applyToObjectNode(root, OFF);
            writeAtomically(file, root);
            return OFF;
        }
    }

    /**
     * Collects clickable managed log references for the newest local model-serving subprocess
     * log (both pooled {@code logs/subprocesses/model-serving/<runId>.log} and detached
     * {@code logs/subprocesses/model-serving-*.log}) and the newest harness / CLI log so the
     * diagnostics card and Local Model Runtime panel always link straight to them.
     */
    public static ArrayNode recentLogReferences(Path kompileHome) {
        ArrayNode logs = MAPPER.createArrayNode();
        Path normHome = kompileHome.toAbsolutePath().normalize();
        Path subRoot = normHome.resolve("logs").resolve("subprocesses");

        // 1. Newest model-serving log (check both nested SubprocessLogWriter dir and flat detached logs).
        Path nestedServingLog = findNewestFile(subRoot.resolve("model-serving"), null, ".log");
        Path flatServingLog = findNewestFile(subRoot, "model-serving-", ".log");
        Path servingLog = pickNewer(nestedServingLog, flatServingLog);
        if (servingLog != null) {
            String logId = scopedLogId(servingLog, normHome);
            if (!logId.isBlank()) {
                logs.add(toLogRef("Local model server (" + servingLog.getFileName() + ")", logId, servingLog));
            }
        }

        // 2. If there is another distinct model-serving log (e.g. both detached and pooled), surface it too.
        Path secondaryServing = servingLog != null && servingLog.equals(nestedServingLog)
                ? flatServingLog : nestedServingLog;
        if (secondaryServing != null && !secondaryServing.equals(servingLog)) {
            String logId = scopedLogId(secondaryServing, normHome);
            if (!logId.isBlank()) {
                logs.add(toLogRef("Model server (" + secondaryServing.getFileName() + ")", logId, secondaryServing));
            }
        }

        // 2b. Newest inline model-conversion subprocess log (GGUF/ONNX/SafeTensors -> SDZ).
        Path nestedConvertLog = findNewestFile(subRoot.resolve("model-convert"), null, ".log");
        Path flatConvertLog = findNewestFile(subRoot, "model-convert-", ".log");
        Path convertLog = pickNewer(nestedConvertLog, flatConvertLog);
        if (convertLog != null) {
            String logId = scopedLogId(convertLog, normHome);
            if (!logId.isBlank()) {
                logs.add(toLogRef("Model conversion (" + convertLog.getFileName() + ")", logId, convertLog));
            }
        }

        // 3. Newest top-level chat/web harness log under ~/.kompile/logs/ (exclude unrelated
        //    companion logs such as contextual-intelligence-launch.log or coding-tools-launch.log).
        Path runtimeLog = findNewestHarnessLog(normHome.resolve("logs"));
        if (runtimeLog != null) {
            String logId = scopedLogId(runtimeLog, normHome);
            if (!logId.isBlank()) {
                logs.add(toLogRef("Harness log (" + runtimeLog.getFileName() + ")", logId, runtimeLog));
            }
        }

        // 4. Newest rolled CLI log under ~/.kompile/logs/cli/.
        Path cliLog = findNewestFile(normHome.resolve("logs").resolve("cli"), null, ".log");
        if (cliLog != null) {
            String logId = scopedLogId(cliLog, normHome);
            if (!logId.isBlank()) {
                logs.add(toLogRef("CLI log (" + cliLog.getFileName() + ")", logId, cliLog));
            }
        }
        return logs;
    }

    /**
     * Converts a file path under {@code ~/.kompile/logs/...} into the scoped {@code logId}
     * accepted by {@code ProcessLogBrowser} and {@code /api/agents/chat/processes/logs/raw}.
     */
    public static String scopedLogId(Path file, Path kompileHome) {
        if (file == null || kompileHome == null) {
            return "";
        }
        Path norm = file.toAbsolutePath().normalize();
        Path normHome = kompileHome.toAbsolutePath().normalize();

        Path subRoot = normHome.resolve("logs").resolve("subprocesses").normalize();
        if (norm.startsWith(subRoot)) {
            Path rel = subRoot.relativize(norm);
            if (rel.getNameCount() == 1 || rel.getNameCount() == 2) {
                return "subprocess:" + rel.toString().replace('\\', '/');
            }
        }
        Path cliRoot = normHome.resolve("logs").resolve("cli").normalize();
        if (norm.startsWith(cliRoot) && cliRoot.relativize(norm).getNameCount() == 1) {
            return "runtime:cli/" + norm.getFileName().toString();
        }
        Path transcriptRoot = normHome.resolve("logs").resolve("transcripts").normalize();
        if (norm.startsWith(transcriptRoot) && transcriptRoot.relativize(norm).getNameCount() == 2) {
            return "transcript:" + transcriptRoot.relativize(norm).toString().replace('\\', '/');
        }
        Path lspRoot = normHome.resolve("logs").resolve("lsp").normalize();
        if (norm.startsWith(lspRoot) && lspRoot.relativize(norm).getNameCount() == 1) {
            return "lsp:" + norm.getFileName().toString();
        }
        Path logsRoot = normHome.resolve("logs").normalize();
        if (norm.startsWith(logsRoot) && logsRoot.relativize(norm).getNameCount() == 1) {
            return "runtime:" + norm.getFileName().toString();
        }
        return "";
    }

    private static Path pickNewer(Path a, Path b) {
        if (a == null) return b;
        if (b == null) return a;
        try {
            Instant ta = Files.getLastModifiedTime(a).toInstant();
            Instant tb = Files.getLastModifiedTime(b).toInstant();
            return tb.isAfter(ta) ? b : a;
        } catch (IOException ignored) {
            return a;
        }
    }

    private static ObjectNode toLogRef(String label, String logId, Path file) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("label", label);
        node.put("logId", logId);
        node.put("path", file.toAbsolutePath().normalize().toString());
        try {
            node.put("sizeBytes", Files.size(file));
            node.put("modifiedAt", Files.getLastModifiedTime(file).toInstant().toString());
        } catch (IOException ignored) {
            // Best-effort metadata only.
        }
        return node;
    }

    /**
     * Returns true when a top-level file under {@code ~/.kompile/logs/} belongs to the web/chat
     * harness itself rather than an unrelated companion app (e.g. {@code contextual-intelligence-launch.log},
     * {@code coding-tools-launch.log}, {@code process-watchdog.log}, {@code peer-listener.log}).
     */
    public static boolean isHarnessLogFileName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return false;
        }
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (!(lower.endsWith(".log") || lower.endsWith(".out") || lower.endsWith(".txt"))) {
            return false;
        }
        return lower.startsWith("kompile-chat-")
                || lower.startsWith("kompile-web")
                || lower.startsWith("kompile-harness")
                || lower.startsWith("web-harness")
                || lower.startsWith("chat-harness");
    }

    /**
     * Finds the newest chat/web harness log under {@code dir}, preferring non-empty logs over
     * empty 0-byte {@code .err.log} files created alongside populated {@code .out.log} files.
     */
    public static Path findNewestHarnessLog(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return null;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> isHarnessLogFileName(p.getFileName().toString()))
                    .max(Comparator
                            .comparing((Path p) -> {
                                try {
                                    return Files.size(p) > 0L;
                                } catch (IOException e) {
                                    return false;
                                }
                            })
                            .thenComparing(p -> {
                                try {
                                    return Files.getLastModifiedTime(p).toInstant();
                                } catch (IOException e) {
                                    return Instant.EPOCH;
                                }
                            }))
                    .orElse(null);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static Path findNewestFile(Path dir, String prefix, String suffix) {
        if (!Files.isDirectory(dir)) {
            return null;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        if (prefix != null && !name.startsWith(prefix)) return false;
                        if (suffix != null && !name.endsWith(suffix)) return false;
                        return true;
                    })
                    .max(Comparator.comparing(p -> {
                        try {
                            return Files.getLastModifiedTime(p).toInstant();
                        } catch (IOException e) {
                            return Instant.EPOCH;
                        }
                    }))
                    .orElse(null);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static void applyToObjectNode(ObjectNode root, LocalModelDiagnosticsConfig cfg) {
        if (cfg.dspDiagnostics().isEmpty()) {
            root.putNull("dspDiagnostics");
            root.remove("dspDiagnosticsLevel");
        } else {
            root.put("dspDiagnostics", cfg.dspDiagnostics());
            root.put("dspDiagnosticsLevel", cfg.dspDiagnosticsLevel());
        }
        root.put("opTiming", cfg.opTiming());
        root.put("tritonVerbose", cfg.tritonVerbose());
        root.put("debug", cfg.debug());
        root.put("verbose", cfg.verbose());
        root.put("javacppLoggerDebug", cfg.javacppLoggerDebug());
        if (DEFAULT_SERVING_LOG_LEVEL.equals(cfg.servingLogLevel())) {
            root.remove("servingLogLevel");
        } else {
            root.put("servingLogLevel", cfg.servingLogLevel());
        }
    }

    private static ObjectNode readExistingOrCreate(Path file) throws IOException {
        if (!Files.isRegularFile(file) || Files.size(file) == 0) {
            return MAPPER.createObjectNode();
        }
        JsonNode parsed = MAPPER.readTree(file.toFile());
        if (parsed != null && parsed.isObject()) {
            return (ObjectNode) parsed;
        }
        return MAPPER.createObjectNode();
    }

    private static void writeAtomically(Path file, ObjectNode root) throws IOException {
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(file)) {
            throw new IOException("Refusing to write through symlink: " + file);
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp." + ProcessHandle.current().pid());
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), root);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}

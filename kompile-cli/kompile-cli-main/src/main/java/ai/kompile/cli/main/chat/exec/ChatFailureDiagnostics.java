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
package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.chat.LocalServingRuntimePool;
import ai.kompile.cli.main.chat.agent.AgenticChatLoop;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.models.LocalModelDiagnosticsConfig;
import ai.kompile.cli.main.models.LocalModelManagerService;
import ai.kompile.cli.main.models.LocalModelRuntimeConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Builds structured, bounded diagnostics for failed headless/web chat runs so the web harness
 * UI can show actionable error context, runtime metadata, log file paths, and inline log tails
 * alongside one-click access to the full logs via {@code /api/agents/chat/processes/logs/read}.
 */
public final class ChatFailureDiagnostics {

    private static final int SERVING_TAIL_LINES = 60;
    private static final int SERVING_TAIL_MAX_BYTES = 8 * 1024;
    private static final int TRANSCRIPT_TAIL_LINES = 40;
    private static final int TRANSCRIPT_TAIL_MAX_BYTES = 4 * 1024;
    private static final Duration RECENT_SERVING_LOG_WINDOW = Duration.ofMinutes(20);

    private ChatFailureDiagnostics() {
    }

    public static ObjectNode build(
            ObjectMapper mapper,
            Throwable error,
            String rawFailureMessage,
            String sessionId,
            Path workingDirectory,
            ChatConfig config) {
        return build(mapper, error, rawFailureMessage, sessionId, workingDirectory, config,
                KompileHome.homeDirectory().toPath());
    }

    public static ObjectNode build(
            ObjectMapper mapper,
            Throwable error,
            String rawFailureMessage,
            String sessionId,
            Path workingDirectory,
            ChatConfig config,
            Path kompileHome) {
        ObjectNode root = mapper.createObjectNode();
        String detail = rawFailureMessage != null && !rawFailureMessage.isBlank()
                ? rawFailureMessage.trim()
                : (error != null && error.getMessage() != null ? error.getMessage().trim() : "Chat turn failed");
        root.put("summary", cleanSummary(error, detail));
        root.put("detail", detail);
        if (error != null) {
            root.put("errorClass", error.getClass().getSimpleName());
        }
        AgenticChatLoop.ProviderChatFailure providerFailure = findProviderFailure(error);
        if (providerFailure != null) {
            if (providerFailure.failureKind() != null
                    && !"NONE".equals(providerFailure.failureKind().name())) {
                root.put("failureKind", providerFailure.failureKind().name());
            }
            if (providerFailure.failureStatusCode() > 0) {
                root.put("statusCode", providerFailure.failureStatusCode());
            }
        }
        if (sessionId != null && !sessionId.isBlank()) {
            root.put("sessionId", sessionId.trim());
        }
        if (workingDirectory != null) {
            root.put("workingDirectory", workingDirectory.toAbsolutePath().normalize().toString());
        }

        String provider = config != null && config.getProvider() != null ? config.getProvider().trim() : "";
        String model = config != null && config.getModel() != null ? config.getModel().trim() : "";
        String baseUrl = config != null && config.getBaseUrl() != null ? config.getBaseUrl().trim() : "";
        if (!provider.isBlank()) root.put("provider", provider);
        if (!model.isBlank()) root.put("model", model);
        if (!baseUrl.isBlank()) root.put("baseUrl", baseUrl);

        Path normHome = kompileHome != null
                ? kompileHome.toAbsolutePath().normalize()
                : KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();

        LocalModelManagerService.RunningServer matchedServer = findMatchingLocalServer(normHome, model, baseUrl);
        boolean localRelevant = matchedServer != null || isLocalContext(provider, baseUrl, detail);

        if (localRelevant) {
            ObjectNode runtime = mapper.createObjectNode();
            if (matchedServer != null) {
                if (matchedServer.pid() > 0) runtime.put("pid", matchedServer.pid());
                if (matchedServer.mode() != null && !matchedServer.mode().isBlank()) {
                    runtime.put("mode", matchedServer.mode());
                }
                if (matchedServer.modelPath() != null && !matchedServer.modelPath().isBlank()) {
                    runtime.put("modelPath", matchedServer.modelPath());
                }
                if (matchedServer.baseUrl() != null && !matchedServer.baseUrl().isBlank() && baseUrl.isBlank()) {
                    root.put("baseUrl", matchedServer.baseUrl());
                }
            }
            try {
                LocalModelRuntimeConfig.RuntimeOverrides sizing =
                        LocalServingRuntimePool.resolveEffectiveOverrides(Map.of(), model, normHome);
                if (sizing.maxPrefillLength() != null) runtime.put("maxPrefillLength", sizing.maxPrefillLength());
                if (sizing.maxKvCacheLength() != null) runtime.put("maxKvCacheLength", sizing.maxKvCacheLength());
                if (sizing.prefillChunkSize() != null) runtime.put("prefillChunkSize", sizing.prefillChunkSize());
            } catch (RuntimeException ignored) {
                // Best-effort sizing info only.
            }
            if (runtime.size() > 0) {
                root.set("runtime", runtime);
            }
        }

        ArrayNode logs = mapper.createArrayNode();
        Set<Path> seenLogPaths = new LinkedHashSet<>();

        // 1. Active or most recent local model-serving and inline model-conversion subprocess logs
        // (highest signal for DSP/CUDA/serving and GGUF->SDZ conversion errors). If a conversion
        // log is newer than the last serving log (e.g. old model evicted before inline conversion
        // failed), list the conversion log first so diagnostics open straight to the failure.
        Path servingLog = resolveServingLog(normHome, matchedServer, localRelevant);
        Path conversionLog = resolveConversionLog(normHome, localRelevant);
        boolean conversionNewer = conversionLog != null
                && (servingLog == null || lastModifiedMillis(conversionLog) > lastModifiedMillis(servingLog));
        if (conversionNewer && seenLogPaths.add(conversionLog.toAbsolutePath().normalize())) {
            String label = model.isBlank()
                    ? "Local model conversion log"
                    : "Local model conversion (" + model + ")";
            addLogEntry(logs, mapper, label, conversionLog, normHome, SERVING_TAIL_LINES, SERVING_TAIL_MAX_BYTES);
        }
        if (servingLog != null && seenLogPaths.add(servingLog.toAbsolutePath().normalize())) {
            String label = model.isBlank()
                    ? "Local model server log"
                    : "Local model server (" + model + ")";
            addLogEntry(logs, mapper, label, servingLog, normHome, SERVING_TAIL_LINES, SERVING_TAIL_MAX_BYTES);
        }
        if (!conversionNewer && conversionLog != null && seenLogPaths.add(conversionLog.toAbsolutePath().normalize())) {
            String label = model.isBlank()
                    ? "Local model conversion log"
                    : "Local model conversion (" + model + ")";
            addLogEntry(logs, mapper, label, conversionLog, normHome, SERVING_TAIL_LINES, SERVING_TAIL_MAX_BYTES);
        }

        // 2. Session transcript / CLI log if present under ~/.kompile/logs/transcripts/<sessionId>/cli.log.
        if (sessionId != null && !sessionId.isBlank() && !sessionId.contains("..")
                && !sessionId.contains("/") && !sessionId.contains("\\")) {
            Path cliLog = normHome.resolve("logs").resolve("transcripts").resolve(sessionId.trim()).resolve("cli.log");
            if (Files.isRegularFile(cliLog) && seenLogPaths.add(cliLog.toAbsolutePath().normalize())) {
                addLogEntry(logs, mapper, "Session CLI log", cliLog, normHome,
                        TRANSCRIPT_TAIL_LINES, TRANSCRIPT_TAIL_MAX_BYTES);
            }
        }

        // 3. Most recent chat/web harness log under ~/.kompile/logs/ (never unrelated companion logs).
        Path runtimeLog = LocalModelDiagnosticsConfig.findNewestHarnessLog(normHome.resolve("logs"));
        if (runtimeLog != null && seenLogPaths.add(runtimeLog.toAbsolutePath().normalize())) {
            addLogEntry(logs, mapper, "Harness log (" + runtimeLog.getFileName() + ")", runtimeLog, normHome, 0, 0);
        }

        if (!logs.isEmpty()) {
            root.set("logs", logs);
        }
        return root;
    }

    static String cleanSummary(Throwable error, String detail) {
        String candidate = detail;
        AgenticChatLoop.ProviderChatFailure providerFailure = findProviderFailure(error);
        if (providerFailure != null && providerFailure.getMessage() != null && !providerFailure.getMessage().isBlank()) {
            candidate = providerFailure.getMessage().trim();
        }
        if (candidate == null || candidate.isBlank()) {
            return "Chat turn failed";
        }
        String trimmed = candidate.trim();
        String providerPrefix = AgenticChatLoop.ProviderChatFailure.class.getName() + ": ";
        if (trimmed.startsWith(providerPrefix)) {
            trimmed = trimmed.substring(providerPrefix.length()).trim();
        }
        if (trimmed.startsWith("[Error:") && trimmed.endsWith("]") && trimmed.length() > 8) {
            trimmed = trimmed.substring("[Error:".length(), trimmed.length() - 1).trim();
        }
        if (trimmed.regionMatches(true, 0, "error:", 0, "error:".length())) {
            trimmed = trimmed.substring("error:".length()).trim();
        }
        return trimmed.isBlank() ? detail : trimmed;
    }

    private static AgenticChatLoop.ProviderChatFailure findProviderFailure(Throwable error) {
        Throwable cursor = error;
        int depth = 0;
        while (cursor != null && depth++ < 8) {
            if (cursor instanceof AgenticChatLoop.ProviderChatFailure pcf) {
                return pcf;
            }
            cursor = cursor.getCause();
        }
        return null;
    }

    private static boolean isLocalContext(String provider, String baseUrl, String detail) {
        String p = provider == null ? "" : provider.toLowerCase(Locale.ROOT);
        if (p.contains("local") || p.contains("kompile") || p.contains("samediff") || p.contains("ollama")) {
            return true;
        }
        String u = baseUrl == null ? "" : baseUrl.toLowerCase(Locale.ROOT);
        if (u.contains("127.0.0.1") || u.contains("localhost") || u.contains("[::1]")) {
            return true;
        }
        String d = detail == null ? "" : detail.toLowerCase(Locale.ROOT);
        return d.contains("dsp execution") || d.contains("native plan") || d.contains("model-serving");
    }

    private static LocalModelManagerService.RunningServer findMatchingLocalServer(
            Path normHome, String model, String baseUrl) {
        List<LocalModelManagerService.RunningServer> servers;
        try {
            servers = LocalModelManagerService.activeRunningServers(normHome);
        } catch (RuntimeException ignored) {
            return null;
        }
        if (servers == null || servers.isEmpty()) {
            return null;
        }
        String normBase = normalizeBaseUrl(baseUrl);
        if (!normBase.isBlank()) {
            for (LocalModelManagerService.RunningServer s : servers) {
                if (normBase.equals(normalizeBaseUrl(s.baseUrl()))) {
                    return s;
                }
            }
        }
        if (model != null && !model.isBlank()) {
            for (LocalModelManagerService.RunningServer s : servers) {
                if (model.equalsIgnoreCase(s.modelId())) {
                    return s;
                }
            }
        }
        return servers.size() == 1 ? servers.get(0) : null;
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static Path resolveServingLog(
            Path normHome, LocalModelManagerService.RunningServer matchedServer, boolean localRelevant) {
        if (matchedServer != null && matchedServer.logFile() != null && !matchedServer.logFile().isBlank()) {
            Path p = Path.of(matchedServer.logFile()).toAbsolutePath().normalize();
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        if (!localRelevant) {
            return null;
        }
        Path subDir = normHome.resolve("logs").resolve("subprocesses");
        Instant cutoff = Instant.now().minus(RECENT_SERVING_LOG_WINDOW);
        Path nested = findNewestLogFile(subDir.resolve("model-serving"), null, cutoff);
        Path flat = findNewestLogFile(subDir, "model-serving-", cutoff);
        if (nested == null) return flat;
        if (flat == null) return nested;
        return lastModifiedMillis(nested) >= lastModifiedMillis(flat) ? nested : flat;
    }

    private static Path resolveConversionLog(Path normHome, boolean localRelevant) {
        if (!localRelevant) {
            return null;
        }
        Path subDir = normHome.resolve("logs").resolve("subprocesses");
        Instant cutoff = Instant.now().minus(RECENT_SERVING_LOG_WINDOW);
        Path nested = findNewestLogFile(subDir.resolve("model-convert"), null, cutoff);
        Path flat = findNewestLogFile(subDir, "model-convert-", cutoff);
        if (nested == null) return flat;
        if (flat == null) return nested;
        return lastModifiedMillis(nested) >= lastModifiedMillis(flat) ? nested : flat;
    }

    private static Path findNewestLogFile(Path dir, String prefix, Instant minModified) {
        if (dir == null || !Files.isDirectory(dir)) {
            return null;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        if (!(name.endsWith(".log") || name.endsWith(".txt") || name.endsWith(".out"))) {
                            return false;
                        }
                        if (prefix != null && !name.startsWith(prefix)) {
                            return false;
                        }
                        if (minModified != null) {
                            try {
                                return !Files.getLastModifiedTime(p).toInstant().isBefore(minModified);
                            } catch (IOException ignored) {
                                return false;
                            }
                        }
                        return true;
                    })
                    .max(Comparator.comparingLong(ChatFailureDiagnostics::lastModifiedMillis))
                    .orElse(null);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static long lastModifiedMillis(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException ignored) {
            return 0L;
        }
    }

    private static void addLogEntry(
            ArrayNode logs,
            ObjectMapper mapper,
            String label,
            Path file,
            Path normHome,
            int tailLines,
            int maxBytes) {
        Path norm = file.toAbsolutePath().normalize();
        ObjectNode entry = mapper.createObjectNode();
        entry.put("label", label);
        entry.put("path", norm.toString());
        String logId = scopedLogId(norm, normHome);
        if (!logId.isBlank()) {
            entry.put("logId", logId);
            int colon = logId.indexOf(':');
            if (colon > 0) {
                entry.put("scope", logId.substring(0, colon));
            }
        }
        if (tailLines > 0 && maxBytes > 0) {
            String tail = readTail(norm, tailLines, maxBytes);
            if (!tail.isBlank()) {
                entry.put("tail", tail);
            }
        }
        logs.add(entry);
    }

    static String scopedLogId(Path normFile, Path normHome) {
        Path subRoot = normHome.resolve("logs").resolve("subprocesses").normalize();
        if (normFile.startsWith(subRoot)) {
            Path rel = subRoot.relativize(normFile);
            if (rel.getNameCount() == 1 || rel.getNameCount() == 2) {
                return "subprocess:" + rel.toString().replace('\\', '/');
            }
        }
        Path cliRoot = normHome.resolve("logs").resolve("cli").normalize();
        if (normFile.startsWith(cliRoot) && cliRoot.relativize(normFile).getNameCount() == 1) {
            return "runtime:cli/" + normFile.getFileName().toString();
        }
        Path transcriptRoot = normHome.resolve("logs").resolve("transcripts").normalize();
        if (normFile.startsWith(transcriptRoot) && transcriptRoot.relativize(normFile).getNameCount() == 2) {
            return "transcript:" + transcriptRoot.relativize(normFile).toString().replace('\\', '/');
        }
        Path lspRoot = normHome.resolve("logs").resolve("lsp").normalize();
        if (normFile.startsWith(lspRoot) && lspRoot.relativize(normFile).getNameCount() == 1) {
            return "lsp:" + normFile.getFileName().toString();
        }
        Path logsRoot = normHome.resolve("logs").normalize();
        if (normFile.startsWith(logsRoot) && logsRoot.relativize(normFile).getNameCount() == 1) {
            return "runtime:" + normFile.getFileName().toString();
        }
        return "";
    }

    static String readTail(Path file, int maxLines, int maxBytes) {
        if (file == null || !Files.isRegularFile(file) || maxLines <= 0 || maxBytes <= 0) {
            return "";
        }
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            long len = raf.length();
            if (len <= 0) {
                return "";
            }
            int readLen = (int) Math.min(len, maxBytes);
            raf.seek(len - readLen);
            byte[] buf = new byte[readLen];
            raf.readFully(buf);
            String text = new String(buf, StandardCharsets.UTF_8);
            if (len > readLen) {
                int firstNewline = text.indexOf('\n');
                if (firstNewline >= 0 && firstNewline + 1 < text.length()) {
                    text = text.substring(firstNewline + 1);
                }
            }
            String[] lines = text.split("\r?\n", -1);
            int end = lines.length;
            while (end > 0 && lines[end - 1].isEmpty()) {
                end--;
            }
            int start = Math.max(0, end - maxLines);
            StringBuilder out = new StringBuilder();
            for (int i = start; i < end; i++) {
                if (i > start) out.append('\n');
                out.append(lines[i]);
            }
            return out.toString();
        } catch (IOException ignored) {
            return "";
        }
    }
}

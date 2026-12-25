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
package ai.kompile.app.services.agent;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Slim web-harness bridge to {@code kompile processes ... --json}. Keeps all process,
 * coordination, subagent store, token breakdown, and limit/policy logic inside
 * {@code kompile-cli-main} so the chat webapps never duplicate state or validation.
 */
@Service
public class HarnessProcessesWebService {

    private static final Set<String> VALID_STATES = Set.of("all", "running", "completed", "failed", "killed");
    private static final Set<String> VALID_KINDS = Set.of("all", "command", "subagent", "watcher");
    private static final Set<String> VALID_LOG_SCOPES = Set.of(
            "all", "project", "project-process", "global", "global-process",
            "runtime", "subprocess", "subprocesses", "transcript", "transcripts", "lsp");
    private static final Set<String> VALID_LOG_MODES = Set.of("tail", "read", "search", "grep");
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;
    private static final int RAW_STREAM_TIMEOUT_SECONDS = 600;
    private static final long READ_CACHE_TTL_MS = 4_000L;
    private static final int MAX_READ_CACHE_ENTRIES = 64;
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private record CachedNode(ObjectNode value, long expiresAtMs) { }

    @FunctionalInterface
    public interface CommandRunner {
        CommandOutcome run(List<String> cliArgs, int timeoutSeconds) throws IOException;
    }

    public record CommandOutcome(int exitCode, String stdout, String stderr) { }

    private final CommandRunner runner;
    private final boolean enableReadCache;
    private final boolean useWarmWorker;
    private final Map<String, CachedNode> readCache = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<ObjectNode>> inFlightReads = new ConcurrentHashMap<>();
    @Autowired(required = false) private HarnessAuthWebService authWorker;

    @Autowired
    public HarnessProcessesWebService() {
        this(HarnessProcessesWebService::runViaResolvedLauncher, true, true);
    }

    public HarnessProcessesWebService(CommandRunner runner) {
        this(runner, false, false);
    }

    HarnessProcessesWebService(CommandRunner runner, boolean enableReadCache, boolean useWarmWorker) {
        this.runner = runner;
        this.enableReadCache = enableReadCache;
        this.useWarmWorker = useWarmWorker;
    }

    void setAuthWorker(HarnessAuthWebService authWorker) {
        this.authWorker = authWorker;
    }

    public ObjectNode list(String workingDirectory, String state, String kind) throws IOException {
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        String validState = normalizeEnum(state, VALID_STATES, "all", "state");
        String validKind = normalizeEnum(kind, VALID_KINDS, "all", "kind");
        return runCachedReadJson(List.of(
                "processes", "list",
                "--working-dir", dir.toString(),
                "--state", validState,
                "--kind", validKind,
                "--json"));
    }

    public ObjectNode output(String processId, String sessionId, String workingDirectory, Integer tailLines) throws IOException {
        String validId = validateProcessId(processId);
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        int boundedTail = tailLines == null ? 150 : Math.max(10, Math.min(tailLines, 2000));
        List<String> args = new ArrayList<>(List.of(
                "processes", "output", validId,
                "--working-dir", dir.toString(),
                "--tail", Integer.toString(boundedTail),
                "--json"));
        if (sessionId != null && !sessionId.isBlank()) {
            args.add("--session-id");
            args.add(validateId(sessionId, "sessionId"));
        }
        return runJson(args);
    }

    public ObjectNode listLogs(String workingDirectory, String scope, String query,
                               Integer offset, Integer limit) throws IOException {
        return listLogs(workingDirectory, scope, query, offset, limit, null);
    }

    public ObjectNode listLogs(String workingDirectory, String scope, String query,
                               Integer offset, Integer limit, String peer) throws IOException {
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        String validScope = normalizeEnum(scope, VALID_LOG_SCOPES, "all", "scope");
        int safeOffset = offset == null ? 0 : Math.max(0, offset);
        int safeLimit = limit == null ? 50 : Math.max(1, Math.min(limit, 200));
        List<String> args = new ArrayList<>(List.of(
                "processes", "logs",
                "--working-dir", dir.toString(),
                "--scope", validScope,
                "--offset", Integer.toString(safeOffset),
                "--limit", Integer.toString(safeLimit),
                "--json"));
        if (peer != null && !peer.isBlank()) {
            args.add("--peer");
            args.add(validatePeerTarget(peer));
        }
        if (query != null && !query.isBlank()) {
            args.add("--query");
            args.add(cleanFreeText(query, "query", 200));
        }
        return runJson(args);
    }

    public ObjectNode readLog(String logId, String mode, Long offset, Integer limit,
                              Integer tailLines, String query, String pattern,
                              Boolean caseInsensitive, Integer contextLines,
                              Integer maxMatches, String workingDirectory) throws IOException {
        return readLog(logId, mode, offset, limit, tailLines, query, pattern,
                caseInsensitive, contextLines, maxMatches, workingDirectory, null);
    }

    public ObjectNode readLog(String logId, String mode, Long offset, Integer limit,
                              Integer tailLines, String query, String pattern,
                              Boolean caseInsensitive, Integer contextLines,
                              Integer maxMatches, String workingDirectory, String peer) throws IOException {
        String validLogId = validateLogId(logId);
        String validMode = normalizeEnum(mode, VALID_LOG_MODES, "tail", "mode");
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        List<String> args = new ArrayList<>(List.of(
                "processes", "log", validLogId,
                "--mode", validMode,
                "--working-dir", dir.toString(),
                "--json"));
        if (peer != null && !peer.isBlank()) {
            args.add("--peer");
            args.add(validatePeerTarget(peer));
        }
        if (offset != null && offset > 0) {
            args.add("--offset");
            args.add(Long.toString(offset));
        }
        if (limit != null && limit > 0) {
            args.add("--limit");
            args.add(Integer.toString(Math.min(limit, 2000)));
        }
        if (tailLines != null && tailLines > 0) {
            args.add("--tail");
            args.add(Integer.toString(Math.min(tailLines, 2000)));
        }
        if ("search".equals(validMode)) {
            if (query == null || query.isBlank()) {
                throw new IllegalArgumentException("query is required for search mode");
            }
            args.add("--query");
            args.add(cleanFreeText(query, "query", 500));
        } else if ("grep".equals(validMode)) {
            if (pattern == null || pattern.isBlank()) {
                throw new IllegalArgumentException("pattern is required for grep mode");
            }
            args.add("--pattern");
            args.add(cleanFreeText(pattern, "pattern", 500));
        }
        if (caseInsensitive != null) {
            args.add("--case-insensitive=" + caseInsensitive);
        }
        if (contextLines != null && contextLines >= 0) {
            args.add("--context");
            args.add(Integer.toString(Math.min(contextLines, 20)));
        }
        if (maxMatches != null && maxMatches > 0) {
            args.add("--max-matches");
            args.add(Integer.toString(Math.min(maxMatches, 1000)));
        }
        return runJson(args);
    }

    @FunctionalInterface
    public interface StreamWriter {
        void writeTo(OutputStream out) throws IOException;
    }

    public record RawLogResponse(String fileName, String path, String content) { }

    public record RawLogStream(String fileName, Long contentLength, StreamWriter writer) { }

    public RawLogResponse readRawLog(String logId, Integer tailLines, String workingDirectory) throws IOException {
        return readRawLog(logId, tailLines, workingDirectory, null);
    }

    public RawLogResponse readRawLog(String logId, Integer tailLines, String workingDirectory, String peer) throws IOException {
        int boundedTail = tailLines == null || tailLines <= 0 ? 2000 : Math.min(tailLines, 2000);
        ObjectNode result = readLog(
                logId, "tail", null, null, boundedTail, null, null,
                null, null, null, workingDirectory, peer);
        if (result.has("ok") && !result.path("ok").asBoolean(true)) {
            String err = result.path("error").asText(result.path("message").asText("Log not found"));
            if (err.toLowerCase(Locale.ROOT).contains("not found")) {
                throw new NoSuchFileException(err);
            }
            throw new IOException(err);
        }
        String fileName = sanitizeDownloadFileName(result.path("fileName").asText(""), logId);
        String path = result.path("path").asText("");
        String content = result.path("output").asText("");
        return new RawLogResponse(fileName, path, content);
    }

    /**
     * Opens a streaming response for {@code /api/agents/chat/processes/logs/raw}.
     *
     * <p>When {@code download} or {@code full} is requested without an explicit positive
     * {@code tailLines} bound, streams the complete unmodified raw file from byte 0 to EOF
     * (directly from disk for local managed logs, or via {@code processes log --raw-stdout}
     * for paired TLS peer logs) without truncating lines or buffering the whole file in heap.</p>
     */
    public RawLogStream openRawLogStream(String logId,
                                         Integer tailLines,
                                         String workingDirectory,
                                         boolean download,
                                         boolean full,
                                         String peer) throws IOException {
        String validLogId = validateLogId(logId);
        boolean streamCompleteFile = (download || full) && (tailLines == null || tailLines <= 0);
        if (!streamCompleteFile) {
            RawLogResponse raw = readRawLog(validLogId, tailLines, workingDirectory, peer);
            byte[] bytes = raw.content().getBytes(StandardCharsets.UTF_8);
            return new RawLogStream(raw.fileName(), (long) bytes.length, out -> {
                out.write(bytes);
                out.flush();
            });
        }

        String normalizedPeer = (peer != null && !peer.isBlank()) ? validatePeerTarget(peer) : null;
        boolean isPeer = (normalizedPeer != null && !"local".equalsIgnoreCase(normalizedPeer))
                || validLogId.startsWith("peer:");

        // Resolve metadata (and verify confinement + existence) via a minimal 1-line probe.
        ObjectNode meta = readLog(
                validLogId, "tail", null, null, 1, null, null,
                null, null, null, workingDirectory, normalizedPeer);
        if (meta.has("ok") && !meta.path("ok").asBoolean(true)) {
            String err = meta.path("error").asText(meta.path("message").asText("Log not found"));
            if (err.toLowerCase(Locale.ROOT).contains("not found")) {
                throw new NoSuchFileException(err);
            }
            throw new IOException(err);
        }
        String fileName = sanitizeDownloadFileName(meta.path("fileName").asText(""), validLogId);

        if (!isPeer) {
            String resolvedPathStr = meta.path("path").asText("");
            if (!resolvedPathStr.isBlank()) {
                Path candidate = Path.of(resolvedPathStr).toAbsolutePath().normalize();
                if (Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)
                        && isConfinedLocalLogPath(candidate, workingDirectory)) {
                    // Omit Content-Length (use chunked transfer encoding) because live logs
                    // frequently grow or rotate while streaming; a stale Content-Length causes
                    // Tomcat/Chrome to abort mid-download as a network error.
                    return new RawLogStream(fileName, null, out -> {
                        try (InputStream in = Files.newInputStream(candidate)) {
                            in.transferTo(out);
                            out.flush();
                        }
                    });
                }
            }
            // Fallback when the file is unavailable on local disk (e.g. mocked unit tests).
            byte[] fallback = meta.path("output").asText("").getBytes(StandardCharsets.UTF_8);
            return new RawLogStream(fileName, (long) fallback.length, out -> {
                out.write(fallback);
                out.flush();
            });
        }

        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        List<String> streamArgs = new ArrayList<>(List.of(
                "processes", "log", validLogId,
                "--raw-stdout",
                "--working-dir", dir.toString()));
        if (normalizedPeer != null && !"local".equalsIgnoreCase(normalizedPeer)) {
            streamArgs.add("--peer");
            streamArgs.add(normalizedPeer);
        }
        if (!useWarmWorker) {
            // Custom/mocked runner (tests): execute via runner interface without spawning launcher.
            return new RawLogStream(fileName, null, out -> {
                CommandOutcome outcome = runner.run(streamArgs, RAW_STREAM_TIMEOUT_SECONDS);
                if (outcome.exitCode() != 0) {
                    String err = !outcome.stderr().isBlank() ? outcome.stderr().trim() : outcome.stdout().trim();
                    throw new IOException(err.isBlank() ? "CLI raw log stream failed with exit " + outcome.exitCode() : err);
                }
                out.write(outcome.stdout().getBytes(StandardCharsets.UTF_8));
                out.flush();
            });
        }
        return new RawLogStream(fileName, null, out -> streamViaResolvedLauncher(streamArgs, out, RAW_STREAM_TIMEOUT_SECONDS));
    }

    private static boolean isConfinedLocalLogPath(Path candidate, String workingDirectory) {
        try {
            Path realCandidate = candidate.toRealPath();
            Path home = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
            if (Files.exists(home) && realCandidate.startsWith(home.toRealPath())) {
                return true;
            }
            Path workDir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory).toAbsolutePath().normalize();
            Path projectKompile = workDir.resolve(".kompile");
            if (Files.exists(projectKompile) && realCandidate.startsWith(projectKompile.toRealPath())) {
                return true;
            }
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    private static void streamViaResolvedLauncher(List<String> cliArgs,
                                                  OutputStream dest,
                                                  int timeoutSeconds) throws IOException {
        List<String> fullCmd = new ArrayList<>(KompileCliHarnessClient.resolveLauncher());
        fullCmd.addAll(cliArgs);
        ProcessBuilder pb = new ProcessBuilder(fullCmd);
        Process proc = pb.start();
        StringBuilder err = new StringBuilder();
        Thread tErr = readStream(proc.getErrorStream(), err);
        try (InputStream stdout = proc.getInputStream()) {
            stdout.transferTo(dest);
            dest.flush();
            if (!proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                throw new IOException("Kompile CLI raw log stream timed out after " + timeoutSeconds + "s");
            }
            tErr.join(2000);
            if (proc.exitValue() != 0) {
                String msg = err.toString().trim();
                throw new IOException(msg.isBlank()
                        ? "Kompile CLI raw log stream exited with status " + proc.exitValue()
                        : msg);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
            throw new IOException("Interrupted streaming raw log", e);
        }
    }

    private static String sanitizeDownloadFileName(String candidate, String fallbackLogId) {
        String raw = candidate != null && !candidate.isBlank() ? candidate.trim() : fallbackLogId;
        if (raw == null || raw.isBlank()) {
            return "kompile.log";
        }
        int slash = Math.max(raw.lastIndexOf('/'), raw.lastIndexOf(':'));
        String base = slash >= 0 && slash + 1 < raw.length() ? raw.substring(slash + 1) : raw;
        String safe = base.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.isBlank() || safe.equals(".") || safe.equals("..")) {
            return "kompile.log";
        }
        return safe.length() > 120 ? safe.substring(0, 120) : safe;
    }

    public ObjectNode kill(String processId, String sessionId, String workingDirectory, boolean force) throws IOException {
        String validId = validateProcessId(processId);
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        List<String> args = new ArrayList<>(List.of(
                "processes", "kill", validId,
                "--working-dir", dir.toString(),
                "--json"));
        if (sessionId != null && !sessionId.isBlank()) {
            args.add("--session-id");
            args.add(validateId(sessionId, "sessionId"));
        }
        if (force) {
            args.add("--force");
        }
        ObjectNode out = runJson(args);
        readCache.clear();
        return out;
    }

    public ObjectNode cleanup(String workingDirectory) throws IOException {
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        ObjectNode out = runJson(List.of(
                "processes", "cleanup",
                "--working-dir", dir.toString(),
                "--json"));
        readCache.clear();
        return out;
    }

    public ObjectNode getProcessConfig() throws IOException {
        return runCachedReadJson(List.of("processes", "config", "--json"));
    }

    public ObjectNode saveProcessConfig(JsonNode draft) throws IOException {
        if (draft == null || !draft.isObject()) {
            throw new IllegalArgumentException("Process limits payload must be a JSON object");
        }
        ObjectNode out = runJsonWithTempPayload("processes", "config-set", draft);
        readCache.clear();
        return out;
    }

    public ObjectNode listSubagents(String workingDirectory) throws IOException {
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        return runCachedReadJson(List.of(
                "processes", "subagents",
                "--working-dir", dir.toString(),
                "--json"));
    }

    public ObjectNode showSubagent(String sessionId, String workingDirectory) throws IOException {
        String validId = validateDurableChildId(sessionId);
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        return runJson(List.of(
                "processes", "subagent-show", validId,
                "--working-dir", dir.toString(),
                "--json"));
    }

    public ObjectNode subagentBreakdown(String subagentId, String workingDirectory) throws IOException {
        String validId = (subagentId == null || subagentId.isBlank())
                ? "latest"
                : validateId(subagentId, "subagentId");
        Path dir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        return runJson(List.of(
                "processes", "subagent-breakdown", validId,
                "--working-dir", dir.toString(),
                "--json"));
    }

    public ObjectNode saveSubagentConfig(JsonNode draft) throws IOException {
        if (draft == null || !draft.isObject()) {
            throw new IllegalArgumentException("Subagent config payload must be a JSON object");
        }
        ObjectNode out = runJsonWithTempPayload("processes", "subagent-config-save", draft);
        readCache.clear();
        return out;
    }

    public ObjectNode getEnforcers() throws IOException {
        return runCachedReadJson(List.of("processes", "enforcers", "--json"));
    }

    public ObjectNode saveProcessEnforcer(JsonNode draft) throws IOException {
        return saveEnforcer("process", draft);
    }

    public ObjectNode saveBuildEnforcer(JsonNode draft) throws IOException {
        return saveEnforcer("build", draft);
    }

    private ObjectNode saveEnforcer(String kind, JsonNode draft) throws IOException {
        if (draft == null || !draft.isObject()) {
            throw new IllegalArgumentException("Enforcer config payload must be a JSON object");
        }
        Path tmp = Files.createTempFile("kompile-web-enforcer-", ".json");
        try {
            try {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX filesystem fallback
            }
            Files.writeString(tmp, MAPPER.writeValueAsString(draft), StandardCharsets.UTF_8);
            ObjectNode out = runJson(List.of(
                    "processes", "enforcer-save",
                    "--kind", kind,
                    "--file", tmp.toString(),
                    "--json"));
            readCache.clear();
            return out;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private ObjectNode runJsonWithTempPayload(String cmd, String subcmd, JsonNode payload) throws IOException {
        Path tmp = Files.createTempFile("kompile-web-proc-", ".json");
        try {
            try {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX filesystem fallback
            }
            Files.writeString(tmp, MAPPER.writeValueAsString(payload), StandardCharsets.UTF_8);
            return runJson(List.of(cmd, subcmd, "--file", tmp.toString(), "--json"));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private ObjectNode runCachedReadJson(List<String> args) throws IOException {
        if (!enableReadCache) {
            return runJson(args);
        }
        String key = String.join("\0", args);
        long now = System.currentTimeMillis();
        CachedNode cached = readCache.get(key);
        if (cached != null && now < cached.expiresAtMs()) {
            return cached.value().deepCopy();
        }
        CompletableFuture<ObjectNode> probe = new CompletableFuture<>();
        CompletableFuture<ObjectNode> existing = inFlightReads.putIfAbsent(key, probe);
        if (existing != null) {
            try {
                return existing.join().deepCopy();
            } catch (RuntimeException ignored) {
                // Fall through to execute directly if the coalesced call failed.
            }
        }
        try {
            ObjectNode result = runJson(args);
            if (result != null && result.path("ok").asBoolean(true)) {
                if (readCache.size() >= MAX_READ_CACHE_ENTRIES) {
                    readCache.clear();
                }
                readCache.put(key, new CachedNode(result.deepCopy(), System.currentTimeMillis() + READ_CACHE_TTL_MS));
            }
            probe.complete(result);
            return result.deepCopy();
        } catch (IOException | RuntimeException failure) {
            probe.completeExceptionally(failure);
            throw failure;
        } finally {
            inFlightReads.remove(key, probe);
        }
    }

    private ObjectNode runJson(List<String> args) throws IOException {
        CommandOutcome outcome = null;
        if (useWarmWorker && authWorker != null) {
            HarnessAuthWebService.CliWorkerResult warm = authWorker.runCliCommand(args, DEFAULT_TIMEOUT_SECONDS);
            if (warm != null) {
                outcome = new CommandOutcome(warm.exitCode(), warm.stdout(), warm.stderr());
            }
        }
        if (outcome == null) {
            outcome = runner.run(args, DEFAULT_TIMEOUT_SECONDS);
        }
        ObjectNode parsed = extractJsonObject(outcome.stdout());
        if (parsed != null) {
            if (!parsed.has("ok")) {
                parsed.put("ok", outcome.exitCode() == 0);
            }
            return parsed;
        }
        if (outcome.exitCode() != 0) {
            String err = !outcome.stderr().isBlank() ? outcome.stderr().trim()
                    : (!outcome.stdout().isBlank() ? outcome.stdout().trim() : "CLI exited with status " + outcome.exitCode());
            throw new IOException(err);
        }
        return MAPPER.createObjectNode().put("ok", true).put("output", outcome.stdout());
    }

    private static ObjectNode extractJsonObject(String stdout) {
        if (stdout == null || stdout.isBlank()) return null;
        int start = stdout.indexOf('{');
        int end = stdout.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        try {
            JsonNode node = MAPPER.readTree(stdout.substring(start, end + 1));
            return node instanceof ObjectNode obj ? obj : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    private static CommandOutcome runViaResolvedLauncher(List<String> cliArgs, int timeoutSeconds) throws IOException {
        List<String> fullCmd = new ArrayList<>(KompileCliHarnessClient.resolveLauncher());
        fullCmd.addAll(cliArgs);
        ProcessBuilder pb = new ProcessBuilder(fullCmd);
        Process proc = pb.start();
        StringBuilder out = new StringBuilder();
        StringBuilder err = new StringBuilder();
        Thread tOut = readStream(proc.getInputStream(), out);
        Thread tErr = readStream(proc.getErrorStream(), err);
        try {
            if (!proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                throw new IOException("Kompile CLI timed out after " + timeoutSeconds + "s");
            }
            tOut.join(2000);
            tErr.join(2000);
            return new CommandOutcome(proc.exitValue(), out.toString(), err.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
            throw new IOException("Interrupted waiting for Kompile CLI", e);
        }
    }

    private static Thread readStream(InputStream in, StringBuilder dest) {
        Thread t = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (dest.length() < 4 * 1024 * 1024) {
                        if (!dest.isEmpty()) dest.append('\n');
                        dest.append(line);
                    }
                }
            } catch (IOException ignored) { }
        }, "kompile-web-processes-io");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static String normalizeEnum(String raw, Set<String> allowed, String fallback, String field) {
        if (raw == null || raw.isBlank()) return fallback;
        String val = raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(val)) {
            throw new IllegalArgumentException("Invalid " + field + ": " + raw);
        }
        return val;
    }

    private static String validateProcessId(String value) {
        if (value == null || !value.trim().matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,160}") || value.contains("..")) {
            throw new IllegalArgumentException("Invalid process id: " + value);
        }
        return value.trim();
    }

    private static String validateLogId(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("logId is required");
        }
        String trimmed = value.trim();
        if (trimmed.contains("..") || trimmed.contains("\\") || trimmed.contains("\0")
                || !trimmed.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,240}")) {
            throw new IllegalArgumentException("Invalid logId: " + value);
        }
        return trimmed;
    }

    private static String cleanFreeText(String value, String field, int maxLen) {
        String trimmed = value.trim();
        if (trimmed.length() > maxLen || trimmed.indexOf('\0') >= 0 || trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return trimmed;
    }

    private static String validateId(String value, String field) {
        if (value == null || !value.trim().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")) {
            throw new IllegalArgumentException("Invalid " + field + ": " + value);
        }
        return value.trim();
    }

    private static String validatePeerTarget(String value) {
        if (value == null || value.isBlank()) {
            return "local";
        }
        String trimmed = value.trim();
        if (trimmed.contains("..") || !trimmed.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,119}")) {
            throw new IllegalArgumentException("Invalid peer target: " + value);
        }
        return trimmed;
    }

    private static String validateDurableChildId(String value) {
        if (value == null || !value.trim().matches("subagent-[A-Za-z0-9_-]{1,120}")) {
            throw new IllegalArgumentException("Invalid durable subagent session id: " + value);
        }
        return value.trim();
    }
}

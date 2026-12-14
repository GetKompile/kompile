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
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.SafePaths;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.coordination.ProcessCoordEntry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * Single authoritative, read-only browser for Kompile-managed process and runtime logs.
 *
 * <p>Serves CLI {@code kompile processes logs|log}, terminal &amp; web chat slash commands
 * ({@code /process-logs}, {@code /process-log}), and the slim Web Chat Harness REST API.
 * Strictly confined to Kompile-managed directories with symlink-escape rejection.</p>
 */
public final class ProcessLogBrowser {

    public static final String SCOPE_ALL = "all";
    public static final String SCOPE_PROJECT = "project-process";
    public static final String SCOPE_GLOBAL = "global-process";
    public static final String SCOPE_RUNTIME = "runtime";
    public static final String SCOPE_SUBPROCESS = "subprocess";
    public static final String SCOPE_TRANSCRIPT = "transcript";
    public static final String SCOPE_LSP = "lsp";

    public static final List<String> SCOPES = List.of(
            SCOPE_PROJECT, SCOPE_GLOBAL, SCOPE_RUNTIME, SCOPE_SUBPROCESS, SCOPE_TRANSCRIPT, SCOPE_LSP);

    public static final String MODE_TAIL = "tail";
    public static final String MODE_READ = "read";
    public static final String MODE_SEARCH = "search";
    public static final String MODE_GREP = "grep";

    private static final int DEFAULT_LIST_LIMIT = 50;
    private static final int MAX_LIST_LIMIT = 200;
    private static final int DEFAULT_READ_LINES = 200;
    private static final int DEFAULT_TAIL_LINES = 150;
    private static final int MAX_LINES = 2_000;
    private static final int DEFAULT_MAX_MATCHES = 100;
    private static final int MAX_MATCHES = 1_000;
    private static final int MAX_CONTEXT_LINES = 20;
    private static final int MAX_LINE_CHARS = 2_000;
    private static final int MAX_SCANNED_FILES_PER_ROOT = 4_000;

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern SAFE_SEGMENT = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,180}$");
    private static final Pattern NUMERIC_PID = Pattern.compile("^[0-9]{1,10}$");

    private ProcessLogBrowser() { }

    public record SlashResult(boolean ok, String text, ObjectNode data) { }

    public record LogEntry(
            String logId,
            String scope,
            String sessionId,
            String processId,
            String fileName,
            Path filePath,
            long sizeBytes,
            Instant modifiedAt,
            String state,
            long pid,
            Integer exitCode,
            String description,
            String command) { }

    /** Normalizes a user-supplied scope token (accepts short aliases like project/global). */
    public static String normalizeScope(String raw) {
        if (raw == null || raw.isBlank()) return SCOPE_ALL;
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "all" -> SCOPE_ALL;
            case "project", "project-process", "project-processes" -> SCOPE_PROJECT;
            case "global", "global-process", "global-processes" -> SCOPE_GLOBAL;
            case "runtime", "logs", "app" -> SCOPE_RUNTIME;
            case "subprocess", "subprocesses" -> SCOPE_SUBPROCESS;
            case "transcript", "transcripts" -> SCOPE_TRANSCRIPT;
            case "lsp" -> SCOPE_LSP;
            default -> throw new IllegalArgumentException(
                    "Invalid log scope: " + raw + " (expected: all, project-process, global-process, runtime, subprocess, transcript, lsp)");
        };
    }

    /** Normalizes a read mode token (tail, read, search, grep). */
    public static String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) return MODE_TAIL;
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case MODE_TAIL, MODE_READ, MODE_SEARCH, MODE_GREP -> lower;
            default -> throw new IllegalArgumentException(
                    "Invalid log read mode: " + raw + " (expected: tail, read, search, grep)");
        };
    }

    /** Lists managed process and runtime logs sorted newest-modified first with pagination. */
    public static ObjectNode listLogs(Path workDir,
                                      Path kompileHome,
                                      String scopeFilter,
                                      String queryFilter,
                                      int offset,
                                      int limit,
                                      CoordinationStateManager coordinator) {
        Path normWork = SafePaths.resolveTrustedPrefix(workDir);
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        String scope = normalizeScope(scopeFilter);
        String needle = queryFilter == null ? "" : queryFilter.trim().toLowerCase(Locale.ROOT);
        int safeOffset = Math.max(0, offset);
        int safeLimit = limit <= 0 ? DEFAULT_LIST_LIMIT : Math.min(limit, MAX_LIST_LIMIT);

        Map<Path, ProcessCoordEntry> coordByFile = indexCoordinationByFile(coordinator);
        Map<String, LogEntry> byId = new LinkedHashMap<>();

        if (SCOPE_ALL.equals(scope) || SCOPE_PROJECT.equals(scope)) {
            scanSessionLogTree(normWork.resolve(".kompile/process-output"), SCOPE_PROJECT, "project:", coordByFile, byId);
        }
        if (SCOPE_ALL.equals(scope) || SCOPE_GLOBAL.equals(scope)) {
            scanSessionLogTree(normHome.resolve("process-output"), SCOPE_GLOBAL, "global:", coordByFile, byId);
        }
        if (SCOPE_ALL.equals(scope) || SCOPE_RUNTIME.equals(scope)) {
            scanFlatLogDir(normHome.resolve("logs"), SCOPE_RUNTIME, "runtime:", false, coordByFile, byId);
            scanFlatLogDir(normHome.resolve("logs/cli"), SCOPE_RUNTIME, "runtime:cli/", false, coordByFile, byId);
            scanFlatLogDir(normHome.resolve("logs/llm-failures"), SCOPE_RUNTIME, "runtime:llm-failures/", true, coordByFile, byId);
        }
        if (SCOPE_ALL.equals(scope) || SCOPE_SUBPROCESS.equals(scope)) {
            scanFlatLogDir(normHome.resolve("logs/subprocesses"), SCOPE_SUBPROCESS, "subprocess:", false, coordByFile, byId);
            scanSessionLogTree(normHome.resolve("logs/subprocesses"), SCOPE_SUBPROCESS, "subprocess:", coordByFile, byId);
        }
        if (SCOPE_ALL.equals(scope) || SCOPE_TRANSCRIPT.equals(scope)) {
            scanSessionLogTree(normHome.resolve("logs/transcripts"), SCOPE_TRANSCRIPT, "transcript:", coordByFile, byId);
        }
        if (SCOPE_ALL.equals(scope) || SCOPE_LSP.equals(scope)) {
            scanFlatLogDir(normHome.resolve("logs/lsp"), SCOPE_LSP, "lsp:", false, coordByFile, byId);
        }

        List<LogEntry> filtered = new ArrayList<>();
        for (LogEntry entry : byId.values()) {
            if (!needle.isEmpty() && !matchesFilter(entry, needle)) {
                continue;
            }
            filtered.add(entry);
        }
        filtered.sort(Comparator.comparing(LogEntry::modifiedAt, Comparator.reverseOrder())
                .thenComparing(LogEntry::logId));

        int total = filtered.size();
        int from = Math.min(safeOffset, total);
        int to = Math.min(from + safeLimit, total);
        List<LogEntry> page = filtered.subList(from, to);

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("workingDirectory", normWork.toString());
        out.put("scope", scope);
        out.put("query", queryFilter == null ? "" : queryFilter.trim());
        out.put("totalCount", total);
        out.put("offset", safeOffset);
        out.put("limit", safeLimit);
        out.put("count", page.size());
        out.put("hasMore", to < total);
        out.set("scopes", MAPPER.valueToTree(SCOPES));

        ArrayNode arr = out.putArray("logs");
        for (LogEntry entry : page) {
            arr.add(entryToJson(entry));
        }
        return out;
    }

    /** Reads, tails, searches, or greps a resolved managed log file. */
    public static ObjectNode readLog(Path workDir,
                                     Path kompileHome,
                                     String logRef,
                                     String modeRaw,
                                     long offset,
                                     int limit,
                                     int tailLines,
                                     String query,
                                     String pattern,
                                     Boolean caseInsensitive,
                                     int contextLines,
                                     int maxMatches,
                                     CoordinationStateManager coordinator,
                                     BackgroundProcessManager localProcesses) throws IOException {
        if (logRef == null || logRef.isBlank()) {
            throw new IllegalArgumentException("Log ID or process ID is required.");
        }
        String mode = normalizeMode(modeRaw);
        LogEntry target = resolveLogTarget(workDir, kompileHome, logRef.trim(), coordinator, localProcesses);
        if (target == null) {
            throw new IOException("Process log not found: " + logRef.trim());
        }
        if (target.filePath() == null || !Files.isRegularFile(target.filePath(), LinkOption.NOFOLLOW_LINKS)) {
            return emptyReadResult(target, mode);
        }
        long fileBytes = Files.size(target.filePath());
        return switch (mode) {
            case MODE_TAIL -> executeTail(target, fileBytes, tailLines);
            case MODE_READ -> executeRead(target, fileBytes, offset, limit);
            case MODE_SEARCH -> executeSearch(target, fileBytes, query, true,
                    caseInsensitive == null || caseInsensitive, offset, contextLines, maxMatches, MODE_SEARCH);
            case MODE_GREP -> executeSearch(target, fileBytes, pattern, false,
                    caseInsensitive != null && caseInsensitive, offset, contextLines, maxMatches, MODE_GREP);
            default -> throw new IllegalArgumentException("Unsupported log mode: " + mode);
        };
    }

    /**
     * Resolves a log target from an active local process, a coordinated process entry, or a
     * scoped managed log ID ({@code project:...}, {@code global:...}, {@code runtime:...},
     * {@code subprocess:...}, {@code lsp:...}).
     */
    public static LogEntry resolveLogTarget(Path workDir,
                                            Path kompileHome,
                                            String ref,
                                            CoordinationStateManager coordinator,
                                            BackgroundProcessManager localProcesses) throws IOException {
        if (ref == null || ref.isBlank()) return null;
        Path normWork = SafePaths.resolveTrustedPrefix(workDir);
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        String trimmed = ref.trim();

        // 1. Scoped disk log ID (project:<session>/<file>, global:<session>/<file>, runtime:<file>, ...)
        int colon = trimmed.indexOf(':');
        if (colon > 0) {
            String prefix = trimmed.substring(0, colon).toLowerCase(Locale.ROOT);
            String remainder = trimmed.substring(colon + 1);
            return resolveScopedId(normWork, normHome, prefix, remainder, coordinator);
        }

        // 2. Local BackgroundProcessManager (in-memory active/recent session processes)
        if (localProcesses != null) {
            BackgroundProcessManager.ProcessEntry local = localProcesses.get(trimmed);
            if (local == null && NUMERIC_PID.matcher(trimmed).matches()) {
                long pid = Long.parseLong(trimmed);
                local = localProcesses.listAll().stream()
                        .filter(p -> p.getPid() == pid)
                        .findFirst().orElse(null);
            }
            if (local != null && local.getOutputFile() != null) {
                Path p = local.getOutputFile().toAbsolutePath().normalize();
                if (isConfinedLogFile(p, normWork, normHome)) {
                    return buildEntryFromPath(local.getId(), inferScope(p, normWork, normHome), "", local.getId(), p,
                            local.getState() != null ? local.getState().name() : "",
                            local.getPid(), local.getExitCode(), local.getDescription(), local.getCommand());
                }
            }
        }

        // 3. Coordinated processes (proc-NNN, sessionId/proc-NNN, or numeric OS PID)
        if (coordinator != null) {
            ProcessCoordEntry match = findCoordinatedProcess(coordinator.queryProcesses(), trimmed);
            if (match != null && match.getOutputFile() != null && !match.getOutputFile().isBlank()) {
                Path p = Path.of(match.getOutputFile()).toAbsolutePath().normalize();
                if (!isConfinedLogFile(p, normWork, normHome)) {
                    throw new IOException("Process log path is outside managed Kompile directories.");
                }
                return buildEntryFromPath(
                        buildScopedIdForPath(p, normWork, normHome, match.getProcessId()),
                        inferScope(p, normWork, normHome),
                        safe(match.getSessionId()),
                        safe(match.getProcessId()),
                        p,
                        safe(match.getState()),
                        match.getPid(),
                        match.getExitCode(),
                        safe(match.getDescription()),
                        safe(match.getCommand()));
            }
        }

        // 4. Shorthand match against managed log IDs or unique filename suffix (e.g. peer-listener.log)
        if (!trimmed.contains("..") && !trimmed.contains("\\")) {
            ObjectNode all = listLogs(normWork, normHome, SCOPE_ALL, trimmed, 0, 20, coordinator);
            for (var n : all.path("logs")) {
                String id = n.path("logId").asText("");
                String fn = n.path("fileName").asText("");
                String proc = n.path("processId").asText("");
                if (id.equals(trimmed) || fn.equals(trimmed) || proc.equals(trimmed)) {
                    return resolveLogTarget(normWork, normHome, id, coordinator, null);
                }
            }
        }
        return null;
    }

    /**
     * Executes {@code /process-logs} / {@code /process-log} for both terminal CLI and Web Chat.
     */
    public static SlashResult executeSlashCommand(String commandName,
                                                  String rawArgs,
                                                  Path workDir,
                                                  Path kompileHome,
                                                  CoordinationStateManager coordinator,
                                                  BackgroundProcessManager localProcesses) {
        String trimmed = rawArgs == null ? "" : rawArgs.trim();
        try {
            if (trimmed.equalsIgnoreCase("help") || trimmed.equals("-h") || trimmed.equals("--help")) {
                return new SlashResult(true, slashUsage(), null);
            }
            boolean singular = "process-log".equalsIgnoreCase(commandName) || "/process-log".equalsIgnoreCase(commandName);
            List<String> tokens = tokenize(trimmed);
            if (tokens.isEmpty()) {
                ObjectNode listed = listLogs(workDir, kompileHome, SCOPE_ALL, "", 0, 25, coordinator);
                return new SlashResult(true, formatLogList(listed), listed);
            }

            String first = tokens.get(0).toLowerCase(Locale.ROOT);
            if ("list".equals(first)) {
                String scope = SCOPE_ALL;
                String filter = "";
                int idx = 1;
                if (idx < tokens.size() && isScopeToken(tokens.get(idx))) {
                    scope = normalizeScope(tokens.get(idx++));
                }
                if (idx < tokens.size()) {
                    filter = String.join(" ", tokens.subList(idx, tokens.size()));
                }
                ObjectNode listed = listLogs(workDir, kompileHome, scope, filter, 0, 25, coordinator);
                return new SlashResult(true, formatLogList(listed), listed);
            }

            if (isScopeToken(first) && tokens.size() <= 2) {
                String filter = tokens.size() == 2 ? tokens.get(1) : "";
                ObjectNode listed = listLogs(workDir, kompileHome, normalizeScope(first), filter, 0, 25, coordinator);
                return new SlashResult(true, formatLogList(listed), listed);
            }

            if (MODE_TAIL.equals(first)) {
                if (tokens.size() < 2) {
                    return new SlashResult(false, "Usage: /process-logs tail <log-id|proc-id> [lines]", null);
                }
                int lines = tokens.size() >= 3 ? parsePositiveInt(tokens.get(2), "lines", 100) : 100;
                ObjectNode res = readLog(workDir, kompileHome, tokens.get(1), MODE_TAIL,
                        1, DEFAULT_READ_LINES, lines, null, null, null, 0, DEFAULT_MAX_MATCHES, coordinator, localProcesses);
                return new SlashResult(true, formatLogRead(res), res);
            }

            if (MODE_READ.equals(first)) {
                if (tokens.size() < 2) {
                    return new SlashResult(false, "Usage: /process-logs read <log-id|proc-id> [offset] [limit]", null);
                }
                long offset = tokens.size() >= 3 ? parsePositiveLong(tokens.get(2), "offset", 1L) : 1L;
                int limit = tokens.size() >= 4 ? parsePositiveInt(tokens.get(3), "limit", 100) : 100;
                ObjectNode res = readLog(workDir, kompileHome, tokens.get(1), MODE_READ,
                        offset, limit, DEFAULT_TAIL_LINES, null, null, null, 0, DEFAULT_MAX_MATCHES, coordinator, localProcesses);
                return new SlashResult(true, formatLogRead(res), res);
            }

            if (MODE_SEARCH.equals(first) || MODE_GREP.equals(first)) {
                if (tokens.size() < 3) {
                    return new SlashResult(false, "Usage: /process-logs " + first
                            + " <log-id|proc-id> <" + (MODE_SEARCH.equals(first) ? "query" : "pattern")
                            + "> [--context N] [--offset N] [--case-sensitive|--ignore-case]", null);
                }
                String targetId = tokens.get(1);
                int context = 0;
                long offset = 1L;
                Boolean ignoreCase = null;
                List<String> needleParts = new ArrayList<>();
                for (int i = 2; i < tokens.size(); i++) {
                    String t = tokens.get(i);
                    if (("--context".equals(t) || "-C".equals(t)) && i + 1 < tokens.size()) {
                        context = parseNonNegativeInt(tokens.get(++i), "context", 0);
                    } else if ("--offset".equals(t) && i + 1 < tokens.size()) {
                        offset = parsePositiveLong(tokens.get(++i), "offset", 1L);
                    } else if ("--ignore-case".equals(t) || "-i".equals(t)) {
                        ignoreCase = true;
                    } else if ("--case-sensitive".equals(t)) {
                        ignoreCase = false;
                    } else {
                        needleParts.add(t);
                    }
                }
                String needle = String.join(" ", needleParts).trim();
                if (needle.isEmpty()) {
                    return new SlashResult(false, "Missing search text or regex pattern.", null);
                }
                ObjectNode res = readLog(workDir, kompileHome, targetId, first,
                        offset, DEFAULT_READ_LINES, DEFAULT_TAIL_LINES,
                        MODE_SEARCH.equals(first) ? needle : null,
                        MODE_GREP.equals(first) ? needle : null,
                        ignoreCase, context, DEFAULT_MAX_MATCHES, coordinator, localProcesses);
                return new SlashResult(true, formatLogRead(res), res);
            }

            // Shorthand: `/process-log <id> [lines]` or `/process-logs <id> [lines]`
            LogEntry maybeTarget = resolveLogTarget(workDir, kompileHome, tokens.get(0), coordinator, localProcesses);
            if (maybeTarget != null || singular) {
                int lines = tokens.size() >= 2 ? parsePositiveInt(tokens.get(1), "lines", 100) : 100;
                ObjectNode res = readLog(workDir, kompileHome, tokens.get(0), MODE_TAIL,
                        1, DEFAULT_READ_LINES, lines, null, null, null, 0, DEFAULT_MAX_MATCHES, coordinator, localProcesses);
                return new SlashResult(true, formatLogRead(res), res);
            }

            // Otherwise treat as a filter query over the log listing.
            ObjectNode listed = listLogs(workDir, kompileHome, SCOPE_ALL, trimmed, 0, 25, coordinator);
            return new SlashResult(true, formatLogList(listed), listed);
        } catch (IllegalArgumentException | IOException e) {
            return new SlashResult(false, e.getMessage(), null);
        }
    }

    public static String slashUsage() {
        return """
                Process Log Browser:
                  /process-logs [scope|filter]                 List recent managed process & runtime logs
                  /process-log <id> [lines]                    Tail a log (default 100 lines)
                  /process-logs tail <id> [lines]              Tail the last N lines of a log
                  /process-logs read <id> [offset] [limit]     Read a line-numbered page starting at offset
                  /process-logs search <id> <text> [--context N]   Case-insensitive literal search
                  /process-logs grep <id> <regex> [--context N]    Regex search with optional context
                Scopes: all, project, global, runtime, subprocess, transcript, lsp
                IDs: proc-NNN, <session>/proc-NNN, project:<session>/<file>, runtime:<file>, subprocess:<file>, transcript:<session>/<file>, lsp:<file>""";
    }

    public static String formatLogList(ObjectNode listed) {
        StringBuilder sb = new StringBuilder();
        int total = listed.path("totalCount").asInt(0);
        int count = listed.path("count").asInt(0);
        String scope = listed.path("scope").asText(SCOPE_ALL);
        String query = listed.path("query").asText("");
        sb.append("Process Logs (showing ").append(count).append(" of ").append(total)
                .append(", scope=").append(scope);
        if (!query.isEmpty()) sb.append(", filter=").append(query);
        sb.append(")\n");
        if (count == 0) {
            sb.append("  (No matching logs found.)\n");
        } else {
            for (var n : listed.path("logs")) {
                sb.append("  ").append(n.path("logId").asText())
                        .append("  [").append(n.path("scope").asText()).append("]")
                        .append("  ").append(formatBytes(n.path("sizeBytes").asLong(0L)));
                String state = n.path("state").asText("");
                if (!state.isEmpty()) sb.append("  ").append(state);
                String mod = n.path("modifiedAt").asText("");
                if (!mod.isEmpty()) sb.append("  ").append(mod);
                String desc = n.path("description").asText("");
                if (!desc.isEmpty()) {
                    sb.append("\n      ").append(desc.length() > 90 ? desc.substring(0, 87) + "..." : desc);
                }
                sb.append('\n');
            }
        }
        sb.append("\nCommands: /process-log <id> [lines]  |  /process-logs read <id> <offset> <limit>  |  /process-logs search <id> <text>  |  /process-logs grep <id> <regex>");
        return sb.toString();
    }

    public static String formatLogRead(ObjectNode res) {
        StringBuilder sb = new StringBuilder();
        sb.append("Log: ").append(res.path("logId").asText())
                .append("  [mode=").append(res.path("mode").asText())
                .append(", ").append(formatBytes(res.path("fileBytes").asLong(0L)))
                .append(", ").append(res.path("totalLines").asLong(0L)).append(" lines");
        if (res.has("totalMatches") && res.path("totalMatches").asLong(-1) >= 0) {
            sb.append(", ").append(res.path("totalMatches").asLong()).append(" matches");
        }
        sb.append("]\n");
        String output = res.path("output").asText("");
        sb.append(output.isEmpty() ? "(no output)" : output);
        if (res.path("hasMore").asBoolean(false) && MODE_READ.equals(res.path("mode").asText())) {
            long next = res.path("endLine").asLong(0) + 1;
            sb.append("\n--- more lines available: /process-logs read ")
                    .append(res.path("logId").asText()).append(' ').append(next).append(' ')
                    .append(res.path("limit").asInt(100));
        }
        return sb.toString();
    }

    // ── Scanning & Confinement Helpers ──────────────────────────────────────

    private static void scanSessionLogTree(Path baseDir,
                                           String scope,
                                           String idPrefix,
                                           Map<Path, ProcessCoordEntry> coordByFile,
                                           Map<String, LogEntry> out) {
        if (!Files.isDirectory(baseDir, LinkOption.NOFOLLOW_LINKS)) return;
        Path canonicalBase = SafePaths.resolveTrustedPrefix(baseDir);
        int added = 0;
        try (Stream<Path> sessions = Files.list(canonicalBase)) {
            List<Path> sessionDirs = sessions
                    .filter(p -> !Files.isSymbolicLink(p) && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                    .toList();
            for (Path sessionDir : sessionDirs) {
                String sessionName = sessionDir.getFileName().toString();
                if (!SAFE_SEGMENT.matcher(sessionName).matches()) continue;
                try (Stream<Path> files = Files.list(sessionDir)) {
                    for (Path file : files.toList()) {
                        if (added >= MAX_SCANNED_FILES_PER_ROOT) return;
                        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                        String fileName = file.getFileName().toString();
                        if (!isLogFileName(fileName)) continue;
                        String logId = idPrefix + sessionName + "/" + fileName;
                        String procId = stripLogSuffix(fileName);
                        out.putIfAbsent(logId, toLogEntry(logId, scope, sessionName, procId, file, coordByFile));
                        added++;
                    }
                } catch (IOException ignored) { }
            }
        } catch (IOException ignored) { }
    }

    private static void scanFlatLogDir(Path baseDir,
                                       String scope,
                                       String idPrefix,
                                       boolean allowJson,
                                       Map<Path, ProcessCoordEntry> coordByFile,
                                       Map<String, LogEntry> out) {
        if (!Files.isDirectory(baseDir, LinkOption.NOFOLLOW_LINKS)) return;
        Path canonicalBase = SafePaths.resolveTrustedPrefix(baseDir);
        int added = 0;
        try (Stream<Path> files = Files.list(canonicalBase)) {
            for (Path file : files.toList()) {
                if (added >= MAX_SCANNED_FILES_PER_ROOT) return;
                if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                String fileName = file.getFileName().toString();
                if (!isLogFileName(fileName, allowJson)) continue;
                String logId = idPrefix + fileName;
                out.putIfAbsent(logId, toLogEntry(logId, scope, "", stripLogSuffix(fileName), file, coordByFile));
                added++;
            }
        } catch (IOException ignored) { }
    }

    private static LogEntry toLogEntry(String logId,
                                       String scope,
                                       String sessionId,
                                       String processId,
                                       Path file,
                                       Map<Path, ProcessCoordEntry> coordByFile) {
        Path norm = file.toAbsolutePath().normalize();
        ProcessCoordEntry coord = coordByFile.get(norm);
        return buildEntryFromPath(
                logId,
                scope,
                coord != null && !safe(coord.getSessionId()).isEmpty() ? coord.getSessionId() : sessionId,
                coord != null && !safe(coord.getProcessId()).isEmpty() ? coord.getProcessId() : processId,
                norm,
                coord != null ? safe(coord.getState()) : "",
                coord != null ? coord.getPid() : 0L,
                coord != null ? coord.getExitCode() : null,
                coord != null ? safe(coord.getDescription()) : "",
                coord != null ? safe(coord.getCommand()) : "");
    }

    private static LogEntry buildEntryFromPath(String logId,
                                               String scope,
                                               String sessionId,
                                               String processId,
                                               Path file,
                                               String state,
                                               long pid,
                                               Integer exitCode,
                                               String description,
                                               String command) {
        long size = 0L;
        Instant modified = Instant.EPOCH;
        try {
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                size = Files.size(file);
                modified = Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant();
            }
        } catch (IOException ignored) { }
        return new LogEntry(
                logId, scope, safe(sessionId), safe(processId),
                file.getFileName() != null ? file.getFileName().toString() : "",
                file, size, modified, safe(state), pid, exitCode, safe(description), safe(command));
    }

    private static LogEntry resolveScopedId(Path normWork,
                                            Path normHome,
                                            String prefix,
                                            String remainder,
                                            CoordinationStateManager coordinator) throws IOException {
        if (remainder.isBlank() || remainder.contains("..") || remainder.contains("\\") || remainder.contains("\0")) {
            throw new IllegalArgumentException("Invalid log ID: " + prefix + ":" + remainder);
        }
        Path root;
        String scope;
        boolean nestedOnly;
        boolean allowOptionalSubdir;
        switch (prefix) {
            case "project" -> { root = normWork.resolve(".kompile/process-output"); scope = SCOPE_PROJECT; nestedOnly = true; allowOptionalSubdir = false; }
            case "global" -> { root = normHome.resolve("process-output"); scope = SCOPE_GLOBAL; nestedOnly = true; allowOptionalSubdir = false; }
            case "runtime" -> { root = normHome.resolve("logs"); scope = SCOPE_RUNTIME; nestedOnly = false; allowOptionalSubdir = true; }
            case "subprocess" -> { root = normHome.resolve("logs/subprocesses"); scope = SCOPE_SUBPROCESS; nestedOnly = false; allowOptionalSubdir = true; }
            case "transcript" -> { root = normHome.resolve("logs/transcripts"); scope = SCOPE_TRANSCRIPT; nestedOnly = true; allowOptionalSubdir = false; }
            case "lsp" -> { root = normHome.resolve("logs/lsp"); scope = SCOPE_LSP; nestedOnly = false; allowOptionalSubdir = false; }
            default -> throw new IllegalArgumentException("Unknown log scope prefix: " + prefix);
        }
        Path canonicalRoot = SafePaths.resolveTrustedPrefix(root);
        String sessionId = "";
        String fileName;
        Path candidate;
        if (nestedOnly || (allowOptionalSubdir && remainder.contains("/"))) {
            String[] parts = remainder.split("/");
            boolean allowJson = "runtime".equals(prefix) && parts.length == 2 && "llm-failures".equals(parts[0]);
            if (parts.length != 2 || !SAFE_SEGMENT.matcher(parts[0]).matches() || !isLogFileName(parts[1], allowJson)) {
                throw new IllegalArgumentException("Invalid nested log ID: " + prefix + ":" + remainder);
            }
            if ("runtime".equals(prefix) && !"cli".equals(parts[0]) && !"llm-failures".equals(parts[0])) {
                throw new IllegalArgumentException("Invalid runtime log subdirectory: " + prefix + ":" + remainder);
            }
            sessionId = parts[0];
            fileName = parts[1];
            Path subDir = canonicalRoot.resolve(sessionId);
            if (Files.isSymbolicLink(subDir)) {
                throw new IOException("Refusing to traverse symlink log directory.");
            }
            candidate = subDir.resolve(fileName).normalize();
        } else {
            if (remainder.contains("/") || !isLogFileName(remainder)) {
                throw new IllegalArgumentException("Invalid runtime log ID: " + prefix + ":" + remainder);
            }
            fileName = remainder;
            candidate = canonicalRoot.resolve(fileName).normalize();
        }
        if (!candidate.startsWith(canonicalRoot)) {
            throw new IOException("Log path escapes managed directory.");
        }
        if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(candidate)) {
            throw new IOException("Refusing to read symlink log file.");
        }
        if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        Map<Path, ProcessCoordEntry> coordByFile = indexCoordinationByFile(coordinator);
        return toLogEntry(prefix + ":" + remainder, scope, sessionId, stripLogSuffix(fileName), candidate, coordByFile);
    }

    static boolean isConfinedLogFile(Path candidate, Path normWork, Path normHome) {
        if (candidate == null) return false;
        Path norm = candidate.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(norm)) return false;
        Path workKompile = normWork.resolve(".kompile").toAbsolutePath().normalize();
        Path homeRoot = normHome.toAbsolutePath().normalize();
        if (!norm.startsWith(workKompile) && !norm.startsWith(homeRoot)) return false;
        // Reject any symlink ancestor inside the allowed root.
        Path anchor = norm.startsWith(workKompile) ? workKompile : homeRoot;
        Path rel = anchor.relativize(norm);
        Path cur = anchor;
        for (int i = 0; i < rel.getNameCount(); i++) {
            cur = cur.resolve(rel.getName(i));
            if (Files.isSymbolicLink(cur)) return false;
        }
        return true;
    }

    private static String inferScope(Path file, Path normWork, Path normHome) {
        Path norm = file.toAbsolutePath().normalize();
        if (norm.startsWith(normWork.resolve(".kompile/process-output").normalize())) return SCOPE_PROJECT;
        if (norm.startsWith(normHome.resolve("process-output").normalize())) return SCOPE_GLOBAL;
        if (norm.startsWith(normHome.resolve("logs/subprocesses").normalize())) return SCOPE_SUBPROCESS;
        if (norm.startsWith(normHome.resolve("logs/lsp").normalize())) return SCOPE_LSP;
        return SCOPE_RUNTIME;
    }

    private static String buildScopedIdForPath(Path file, Path normWork, Path normHome, String fallback) {
        Path norm = file.toAbsolutePath().normalize();
        Path projRoot = normWork.resolve(".kompile/process-output").normalize();
        if (norm.startsWith(projRoot) && projRoot.relativize(norm).getNameCount() == 2) {
            return "project:" + projRoot.relativize(norm).toString().replace('\\', '/');
        }
        Path globalRoot = normHome.resolve("process-output").normalize();
        if (norm.startsWith(globalRoot) && globalRoot.relativize(norm).getNameCount() == 2) {
            return "global:" + globalRoot.relativize(norm).toString().replace('\\', '/');
        }
        Path subRoot = normHome.resolve("logs/subprocesses").normalize();
        if (norm.startsWith(subRoot)) {
            Path rel = subRoot.relativize(norm);
            if (rel.getNameCount() == 1 || rel.getNameCount() == 2) {
                return "subprocess:" + rel.toString().replace('\\', '/');
            }
        }
        Path cliLogsRoot = normHome.resolve("logs/cli").normalize();
        if (norm.startsWith(cliLogsRoot) && cliLogsRoot.relativize(norm).getNameCount() == 1) {
            return "runtime:cli/" + norm.getFileName().toString();
        }
        Path lspRoot = normHome.resolve("logs/lsp").normalize();
        if (norm.startsWith(lspRoot) && lspRoot.relativize(norm).getNameCount() == 1) {
            return "lsp:" + norm.getFileName().toString();
        }
        Path logsRoot = normHome.resolve("logs").normalize();
        if (norm.startsWith(logsRoot) && logsRoot.relativize(norm).getNameCount() == 1) {
            return "runtime:" + norm.getFileName().toString();
        }
        return fallback;
    }

    private static Map<Path, ProcessCoordEntry> indexCoordinationByFile(CoordinationStateManager coordinator) {
        Map<Path, ProcessCoordEntry> map = new HashMap<>();
        if (coordinator == null) return map;
        try {
            for (ProcessCoordEntry entry : coordinator.queryProcesses()) {
                if (entry.getOutputFile() == null || entry.getOutputFile().isBlank()) continue;
                Path key = Path.of(entry.getOutputFile()).toAbsolutePath().normalize();
                map.merge(key, entry, (existing, next) -> {
                    Instant eStart = existing.getStartedAt() != null ? existing.getStartedAt() : Instant.EPOCH;
                    Instant nStart = next.getStartedAt() != null ? next.getStartedAt() : Instant.EPOCH;
                    return nStart.isAfter(eStart) ? next : existing;
                });
            }
        } catch (RuntimeException ignored) { }
        return map;
    }

    private static ProcessCoordEntry findCoordinatedProcess(List<ProcessCoordEntry> entries, String ref) {
        if (entries == null || ref == null || ref.isBlank()) return null;
        if (NUMERIC_PID.matcher(ref).matches()) {
            long pid = Long.parseLong(ref);
            for (ProcessCoordEntry e : entries) {
                if (e.getPid() == pid) return e;
            }
        }
        String targetProc = ref;
        String targetSession = "";
        int slash = ref.indexOf('/');
        if (slash > 0) {
            targetSession = ref.substring(0, slash);
            targetProc = ref.substring(slash + 1);
        }
        ProcessCoordEntry best = null;
        for (ProcessCoordEntry e : entries) {
            if (!targetProc.equals(e.getProcessId())) continue;
            if (!targetSession.isEmpty() && !targetSession.equals(e.getSessionId())) continue;
            if (best == null) {
                best = e;
            } else {
                Instant eStart = e.getStartedAt() != null ? e.getStartedAt() : Instant.EPOCH;
                Instant bStart = best.getStartedAt() != null ? best.getStartedAt() : Instant.EPOCH;
                if (eStart.isAfter(bStart)) best = e;
            }
        }
        return best;
    }

    // ── Reading, Tailing, Searching & Grepping ──────────────────────────────

    private static ObjectNode executeTail(LogEntry target, long fileBytes, int requestedTail) throws IOException {
        int tailLines = bounded(requestedTail, DEFAULT_TAIL_LINES, MAX_LINES);
        Deque<String> tail = new ArrayDeque<>(tailLines);
        long total = 0L;
        try (BufferedReader reader = openUtf8(target.filePath())) {
            String line;
            while ((line = reader.readLine()) != null) {
                total++;
                if (tail.size() == tailLines) tail.removeFirst();
                tail.addLast(line);
            }
        }
        StringBuilder body = new StringBuilder();
        long startLine = total == 0 ? 0L : total - tail.size() + 1;
        long endLine = total;
        if (total > 0) {
            long num = startLine;
            for (String line : tail) {
                appendLine(body, num++, '\t', line);
            }
        }
        ObjectNode out = baseReadResult(target, MODE_TAIL, fileBytes, total, tail.size(), startLine, endLine);
        out.put("tailLines", tailLines);
        out.put("hasMore", startLine > 1);
        out.put("truncated", startLine > 1);
        out.put("output", body.toString().stripTrailing());
        return out;
    }

    private static ObjectNode executeRead(LogEntry target, long fileBytes, long requestedOffset, int requestedLimit) throws IOException {
        long start = Math.max(1L, requestedOffset);
        int limit = bounded(requestedLimit, DEFAULT_READ_LINES, MAX_LINES);
        StringBuilder body = new StringBuilder();
        long total = 0L;
        long last = 0L;
        int returned = 0;
        try (BufferedReader reader = openUtf8(target.filePath())) {
            String line;
            while ((line = reader.readLine()) != null) {
                total++;
                if (total >= start && total < start + limit) {
                    appendLine(body, total, '\t', line);
                    last = total;
                    returned++;
                }
            }
        }
        ObjectNode out = baseReadResult(target, MODE_READ, fileBytes, total, returned, returned == 0 ? 0L : start, last);
        out.put("offset", start);
        out.put("limit", limit);
        out.put("hasMore", last > 0 && last < total);
        out.put("truncated", last > 0 && last < total);
        out.put("output", body.toString().stripTrailing());
        return out;
    }

    private static ObjectNode executeSearch(LogEntry target,
                                            long fileBytes,
                                            String needle,
                                            boolean literal,
                                            boolean ignoreCase,
                                            long requestedOffset,
                                            int requestedContext,
                                            int requestedMaxMatches,
                                            String mode) throws IOException {
        if (needle == null || needle.isEmpty()) {
            throw new IllegalArgumentException((literal ? "query" : "pattern") + " is required for " + mode + " mode.");
        }
        Pattern compiled;
        try {
            compiled = Pattern.compile(literal ? Pattern.quote(needle) : needle,
                    ignoreCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("Invalid regex pattern: " + e.getDescription());
        }
        long start = Math.max(1L, requestedOffset);
        int context = Math.max(0, Math.min(requestedContext, MAX_CONTEXT_LINES));
        int maxMatches = bounded(requestedMaxMatches, DEFAULT_MAX_MATCHES, MAX_MATCHES);

        StringBuilder body = new StringBuilder();
        Deque<String> before = new ArrayDeque<>();
        long total = 0L;
        long totalMatches = 0L;
        long shownMatches = 0L;
        long lastPrinted = 0L;
        long firstPrinted = 0L;
        int afterRemaining = 0;
        int returnedLines = 0;

        try (BufferedReader reader = openUtf8(target.filePath())) {
            String line;
            while ((line = reader.readLine()) != null) {
                long num = ++total;
                if (num < start) continue;
                boolean matched = compiled.matcher(line).find();
                if (matched) totalMatches++;
                if (matched && shownMatches < maxMatches) {
                    shownMatches++;
                    long firstContextNum = num - before.size();
                    if (context > 0 && lastPrinted > 0 && firstContextNum > lastPrinted + 1) {
                        body.append("--\n");
                    }
                    for (String prev : before) {
                        if (firstContextNum > lastPrinted) {
                            if (firstPrinted == 0) firstPrinted = firstContextNum;
                            appendLine(body, firstContextNum, '-', prev);
                            lastPrinted = firstContextNum;
                            returnedLines++;
                        }
                        firstContextNum++;
                    }
                    before.clear();
                    if (firstPrinted == 0) firstPrinted = num;
                    appendLine(body, num, ':', line);
                    lastPrinted = num;
                    returnedLines++;
                    afterRemaining = context;
                } else if (afterRemaining > 0) {
                    if (firstPrinted == 0) firstPrinted = num;
                    appendLine(body, num, '-', line);
                    lastPrinted = num;
                    returnedLines++;
                    afterRemaining--;
                } else if (context > 0) {
                    if (before.size() == context) before.removeFirst();
                    before.addLast(line);
                }
            }
        }

        ObjectNode out = baseReadResult(target, mode, fileBytes, total, returnedLines, firstPrinted, lastPrinted);
        out.put("offset", start);
        out.put("contextLines", context);
        out.put("caseInsensitive", ignoreCase);
        out.put(literal ? "query" : "pattern", needle);
        out.put("totalMatches", totalMatches);
        out.put("shownMatches", shownMatches);
        out.put("hasMore", totalMatches > shownMatches);
        out.put("truncated", totalMatches > shownMatches);
        out.put("output", body.toString().stripTrailing());
        return out;
    }

    private static ObjectNode emptyReadResult(LogEntry target, String mode) {
        ObjectNode out = baseReadResult(target, mode, 0L, 0L, 0, 0L, 0L);
        out.put("hasMore", false);
        out.put("truncated", false);
        out.put("output", "");
        return out;
    }

    private static ObjectNode baseReadResult(LogEntry target,
                                             String mode,
                                             long fileBytes,
                                             long totalLines,
                                             int returnedLines,
                                             long startLine,
                                             long endLine) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("logId", target.logId());
        out.put("scope", target.scope());
        out.put("sessionId", target.sessionId());
        out.put("processId", target.processId());
        out.put("fileName", target.fileName());
        out.put("path", target.filePath() != null ? target.filePath().toString() : "");
        out.put("mode", mode);
        out.put("fileBytes", fileBytes);
        out.put("totalLines", totalLines);
        out.put("returnedLines", returnedLines);
        out.put("startLine", startLine);
        out.put("endLine", endLine);
        if (!target.state().isEmpty()) out.put("state", target.state());
        if (target.pid() > 0) out.put("pid", target.pid());
        if (target.exitCode() != null) out.put("exitCode", target.exitCode());
        if (!target.description().isEmpty()) out.put("description", target.description());
        if (!target.command().isEmpty()) out.put("command", target.command());
        return out;
    }

    private static ObjectNode entryToJson(LogEntry entry) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("logId", entry.logId());
        node.put("scope", entry.scope());
        node.put("sessionId", entry.sessionId());
        node.put("processId", entry.processId());
        node.put("fileName", entry.fileName());
        node.put("sizeBytes", entry.sizeBytes());
        node.put("modifiedAt", entry.modifiedAt() != null ? entry.modifiedAt().toString() : "");
        if (!entry.state().isEmpty()) node.put("state", entry.state());
        if (entry.pid() > 0) node.put("pid", entry.pid());
        if (entry.exitCode() != null) node.put("exitCode", entry.exitCode());
        if (!entry.description().isEmpty()) node.put("description", entry.description());
        if (!entry.command().isEmpty()) node.put("command", entry.command());
        return node;
    }

    private static BufferedReader openUtf8(Path file) throws IOException {
        var decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        return new BufferedReader(new InputStreamReader(Files.newInputStream(file), decoder));
    }

    private static void appendLine(StringBuilder sb, long lineNo, char sep, String line) {
        sb.append(lineNo).append(sep);
        if (line.length() > MAX_LINE_CHARS) {
            sb.append(line, 0, MAX_LINE_CHARS).append(" ...[truncated]");
        } else {
            sb.append(line);
        }
        sb.append('\n');
    }

    private static boolean matchesFilter(LogEntry entry, String needle) {
        return entry.logId().toLowerCase(Locale.ROOT).contains(needle)
                || entry.fileName().toLowerCase(Locale.ROOT).contains(needle)
                || entry.sessionId().toLowerCase(Locale.ROOT).contains(needle)
                || entry.processId().toLowerCase(Locale.ROOT).contains(needle)
                || entry.scope().toLowerCase(Locale.ROOT).contains(needle)
                || entry.description().toLowerCase(Locale.ROOT).contains(needle)
                || entry.command().toLowerCase(Locale.ROOT).contains(needle)
                || entry.state().toLowerCase(Locale.ROOT).contains(needle);
    }

    private static boolean isLogFileName(String fileName) {
        return isLogFileName(fileName, false);
    }

    private static boolean isLogFileName(String fileName, boolean allowJson) {
        if (fileName == null || !SAFE_SEGMENT.matcher(fileName).matches()) return false;
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".stamp") || lower.endsWith(".lock") || lower.endsWith(".tmp")) return false;
        return lower.endsWith(".log")
                || lower.endsWith(".out")
                || lower.endsWith(".err")
                || (allowJson && lower.endsWith(".json"))
                || lower.matches(".*\\.log\\.[0-9]+$");
    }

    private static String stripLogSuffix(String fileName) {
        if (fileName == null) return "";
        if (fileName.endsWith(".log")) return fileName.substring(0, fileName.length() - 4);
        return fileName;
    }

    private static boolean isScopeToken(String token) {
        if (token == null) return false;
        String lower = token.trim().toLowerCase(Locale.ROOT);
        return List.of("all", "project", "project-process", "global", "global-process",
                "runtime", "subprocess", "subprocesses", "transcript", "transcripts", "lsp").contains(lower);
    }

    private static List<String> tokenize(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) return out;
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else {
                    cur.append(c);
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (Character.isWhitespace(c)) {
                if (!cur.isEmpty()) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (!cur.isEmpty()) out.add(cur.toString());
        return out;
    }

    private static int bounded(int value, int defaultValue, int max) {
        if (value <= 0) return defaultValue;
        return Math.min(value, max);
    }

    private static int parsePositiveInt(String raw, String field, int fallback) {
        try {
            int v = Integer.parseInt(raw.trim());
            if (v <= 0) throw new IllegalArgumentException(field + " must be > 0: " + raw);
            return v;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer for " + field + ": " + raw);
        }
    }

    private static int parseNonNegativeInt(String raw, String field, int fallback) {
        try {
            int v = Integer.parseInt(raw.trim());
            if (v < 0) throw new IllegalArgumentException(field + " must be >= 0: " + raw);
            return v;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer for " + field + ": " + raw);
        }
    }

    private static long parsePositiveLong(String raw, String field, long fallback) {
        try {
            long v = Long.parseLong(raw.trim());
            if (v <= 0) throw new IllegalArgumentException(field + " must be > 0: " + raw);
            return v;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid line number for " + field + ": " + raw);
        }
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}

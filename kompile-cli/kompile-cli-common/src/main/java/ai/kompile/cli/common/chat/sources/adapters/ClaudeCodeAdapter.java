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

package ai.kompile.cli.common.chat.sources.adapters;

import ai.kompile.cli.common.chat.sources.ChatAdapterSupport;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.ExternalVendorPathsStore;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class ClaudeCodeAdapter implements ChatSourceAdapter {

    public static final String ID = "claude-code";
    private static final String SESSION_INDEX = "sessions-index.json";
    private static final int SUMMARY_SCAN_LINES = 32;
    private static final int SUMMARY_TAIL_BYTES = 128 * 1024;
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private record CachedSummaryMeta(long mtimeMs, long sizeBytes, SessionMeta meta) {}
    private final Map<Path, CachedSummaryMeta> summaryMetaCache = new ConcurrentHashMap<>();

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "Claude";
    }

    /** Claude's storage override also applies to history, settings and plugins. */
    public static Path configDirectory(Map<String, String> environment, Path userHome) {
        String configured = environment.get("CLAUDE_CONFIG_DIR");
        return configured == null || configured.isBlank()
                ? userHome.resolve(".claude")
                : Path.of(configured).toAbsolutePath().normalize();
    }

    protected Path rootDir() {
        Optional<Path> override = ExternalVendorPathsStore.configuredDataDir(ID);
        if (override.isPresent()) {
            Path p = override.get();
            Path projects = p.resolve("projects");
            if (Files.isDirectory(projects)) {
                return projects;
            }
            if (p.getFileName() != null && "projects".equalsIgnoreCase(p.getFileName().toString())) {
                return p;
            }
            return projects;
        }
        return configDirectory(System.getenv(), ChatAdapterSupport.userHome()).resolve("projects");
    }

    /** Exact native ID lookup for live transcript links: no alias or transcript scans. */
    public Optional<Path> nativeTranscriptFile(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        if (Files.isDirectory(rootDir())) {
            List<Path> files = directSessionFiles(rootDir(), sessionId);
            // Do not select an arbitrary copy when the same UUID occurs in several projects.
            if (files.size() == 1) {
                return Optional.of(files.get(0).toAbsolutePath().normalize());
            }
        }
        Optional<DesktopSession> desktop = findDesktopSession(sessionId);
        if (desktop.isPresent() && desktop.get().transcriptFile() != null
                && Files.isRegularFile(desktop.get().transcriptFile())) {
            return Optional.of(desktop.get().transcriptFile().toAbsolutePath().normalize());
        }
        return Optional.empty();
    }

    protected Path historyFile() {
        Path parent = rootDir().getParent();
        return (parent == null ? rootDir() : parent).resolve("history.jsonl");
    }

    /**
     * Claude Desktop local session roots (Cowork {@code local-agent-mode-sessions} and Desktop
     * {@code claude-code-sessions}) fused transparently alongside {@code ~/.claude/projects}.
     * Subclasses overriding {@link #rootDir()} stay isolated unless they also override this method.
     */
    protected List<Path> desktopSessionRoots() {
        List<Path> roots = new ArrayList<>();
        Optional<Path> override = ExternalVendorPathsStore.configuredDataDir(ID);
        if (override.isPresent()) {
            Path p = override.get().toAbsolutePath().normalize();
            String leaf = p.getFileName() == null ? "" : p.getFileName().toString().toLowerCase(Locale.ROOT);
            if ("claude-code-sessions".equals(leaf) || "local-agent-mode-sessions".equals(leaf)) {
                if (Files.isDirectory(p)) {
                    roots.add(p);
                }
                return roots;
            }
            for (String sub : List.of("claude-code-sessions", "local-agent-mode-sessions")) {
                Path candidate = p.resolve(sub);
                if (Files.isDirectory(candidate)) {
                    roots.add(candidate.toAbsolutePath().normalize());
                }
            }
            if (!roots.isEmpty()) {
                return roots;
            }
        }
        Path primary = rootDir().toAbsolutePath().normalize();
        Path defaultProjects = configDirectory(System.getenv(), ChatAdapterSupport.userHome())
                .resolve("projects").toAbsolutePath().normalize();
        if (!ChatAdapterSupport.pathsEqual(primary.toString(), defaultProjects)) {
            return Collections.emptyList();
        }
        List<Path> desktopBases = new ArrayList<>();
        desktopBases.add(ChatAdapterSupport.userConfigDir().resolve("Claude"));
        if (ChatAdapterSupport.isWindows()) {
            desktopBases.add(ChatAdapterSupport.windowsLocalAppData().resolve("Claude"));
            Path packages = ChatAdapterSupport.windowsLocalAppData().resolve("Packages");
            if (Files.isDirectory(packages)) {
                try (Stream<Path> dirs = Files.list(packages)) {
                    for (Path pkg : dirs.filter(Files::isDirectory).toList()) {
                        String name = pkg.getFileName() == null ? "" : pkg.getFileName().toString().toLowerCase(Locale.ROOT);
                        if (name.startsWith("claude_")) {
                            desktopBases.add(pkg.resolve("LocalCache").resolve("Roaming").resolve("Claude"));
                        }
                    }
                } catch (IOException ignored) {
                    // Best-effort MSIX probe.
                }
            }
        }
        for (Path base : desktopBases) {
            if (!Files.isDirectory(base)) {
                continue;
            }
            for (String sub : List.of("claude-code-sessions", "local-agent-mode-sessions")) {
                Path candidate = base.resolve(sub);
                if (Files.isDirectory(candidate)) {
                    Path norm = candidate.toAbsolutePath().normalize();
                    if (!roots.contains(norm)) {
                        roots.add(norm);
                    }
                }
            }
        }
        return roots;
    }

    @Override
    public SourceInfo discover() {
        Path dir = rootDir();
        boolean hasCli = Files.isDirectory(dir);
        List<Path> desktopRoots = desktopSessionRoots();
        if (!hasCli && desktopRoots.isEmpty()) {
            return SourceInfo.unavailable(id(), displayName(), dir.toString(), "directory missing");
        }
        int count = hasCli ? countSessions(dir) : 0;
        if (!desktopRoots.isEmpty()) {
            count += listDesktopSessions(null).size();
        }
        String displayPath = hasCli ? dir.toString() : desktopRoots.get(0).toString();
        return SourceInfo.available(id(), displayName(), displayPath, count);
    }

    @Override
    public List<ChatSessionSummary> list() throws IOException {
        return list(-1, null);
    }

    @Override
    public List<ChatSessionSummary> list(int limit) throws IOException {
        return list(limit, null);
    }

    @Override
    public List<ChatSessionSummary> list(Path workingDirectory) throws IOException {
        return list(-1, workingDirectory == null
                ? null
                : workingDirectory.toAbsolutePath().normalize());
    }

    @Override
    public List<ChatSessionSummary> list(Path workingDirectory, int limit) throws IOException {
        return list(limit, workingDirectory == null
                ? null
                : workingDirectory.toAbsolutePath().normalize());
    }

    @Override
    public boolean isWorkingDirectoryScopeAuthoritative() {
        return true;
    }

    private List<ChatSessionSummary> list(int limit, Path workingDirectory) throws IOException {
        Path dir = rootDir();
        boolean hasCli = Files.isDirectory(dir);
        List<Path> desktopRoots = desktopSessionRoots();
        if (limit == 0 || (!hasCli && desktopRoots.isEmpty())) {
            return Collections.emptyList();
        }

        Map<String, ChatSessionSummary> unique = new LinkedHashMap<>();
        if (hasCli) {
            List<Path> projects = projectDirectories(dir, workingDirectory);
            Map<String, IndexedSession> index = readSessionIndexes(projects);
            HistoryIndex history = readHistoryIndex(workingDirectory);
            List<SessionFile> files = rootSessionFiles(projects);
            files.sort((a, b) -> Long.compare(b.modifiedMillis(), a.modifiedMillis()));

            for (SessionFile sessionFile : files) {
                Path path = sessionFile.path();
                String fallbackId = sessionIdFromPath(path);
                IndexedSession indexed = indexedSession(path, SessionMeta.EMPTY, index);
                if (indexed.sidechainKnown() && indexed.sidechain()) {
                    continue;
                }

                HistorySession historySession = history.find(indexed.sessionId(), fallbackId);

                // Claude's picker title metadata is appended throughout the transcript. Read a
                // bounded header and tail (cached by file mtime+size) so repeated project folder
                // scans do not reparse gigabytes of unchanged JSONL transcripts.
                SessionMeta meta = readSummaryMetaCached(path);
                if (indexed == IndexedSession.EMPTY) {
                    indexed = indexedSession(path, meta, index);
                }
                if (meta.sidechain() || indexed.sidechain()) {
                    continue;
                }

                if (history.available() && historySession == null) {
                    historySession = history.find(meta.sessionId(), indexed.sessionId(), fallbackId);
                    if (historySession == null && meta.queuedPrompt() && isUnattendedQueuedTask(meta)) {
                        continue;
                    }
                }

                String sessionDirectory = firstNonBlank(
                        historySession == null ? null : historySession.projectPath(),
                        indexed.projectPath(),
                        meta.workingDirectory());
                if (workingDirectory != null
                        && !workingDirectoryMatches(sessionDirectory, workingDirectory)) {
                    continue;
                }

                ChatSessionSummary summary = toSummary(
                        path, sessionFile.modifiedMillis(), meta, indexed, historySession);
                unique.putIfAbsent(summary.sessionId(), summary);
                if (limit >= 0 && unique.size() >= limit) {
                    break;
                }
            }
        }

        if (!desktopRoots.isEmpty()) {
            for (DesktopSession desktop : listDesktopSessions(workingDirectory)) {
                unique.putIfAbsent(desktop.summary().sessionId(), desktop.summary());
            }
        }

        List<ChatSessionSummary> out = new ArrayList<>(unique.values());
        out.sort(Comparator.comparingLong(ChatSessionSummary::lastModifiedMillis).reversed());
        if (limit >= 0 && out.size() > limit) {
            return new ArrayList<>(out.subList(0, limit));
        }
        return out;
    }

    @Override
    public List<ChatTurn> readTurns(String sessionId) throws IOException {
        Optional<Path> file = findSessionFile(sessionId);
        if (file.isPresent()) {
            return parseJsonl(file.get());
        }
        Optional<DesktopSession> desktop = findDesktopSession(sessionId);
        if (desktop.isPresent() && desktop.get().transcriptFile() != null
                && Files.isRegularFile(desktop.get().transcriptFile())) {
            return parseJsonl(desktop.get().transcriptFile());
        }
        return Collections.emptyList();
    }

    @Override
    public Optional<Path> resolveWorkingDirectory(String sessionId) throws IOException {
        Optional<Path> file = findSessionFile(sessionId);
        if (file.isPresent()) {
            SessionMeta meta = readMeta(file.get());
            IndexedSession indexed = indexedSession(file.get(), meta, readSessionIndex(rootDir()));
            String directory = firstNonBlank(indexed.projectPath(), meta.workingDirectory());
            if (!directory.isBlank()) {
                return Optional.of(Path.of(ChatAdapterSupport.stripWindowsExtendedPrefix(directory)));
            }
        }
        Optional<DesktopSession> desktop = findDesktopSession(sessionId);
        if (desktop.isPresent()) {
            String dir = desktop.get().summary().workingDirectory();
            if (dir != null && !dir.isBlank()) {
                return Optional.of(Path.of(ChatAdapterSupport.stripWindowsExtendedPrefix(dir)));
            }
        }
        return Optional.empty();
    }

    private record DesktopSession(ChatSessionSummary summary, Path transcriptFile, List<String> candidateDirectories) { }

    private Optional<DesktopSession> findDesktopSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        for (DesktopSession ds : listDesktopSessions(null)) {
            if (sessionId.equals(ds.summary().sessionId())) {
                return Optional.of(ds);
            }
        }
        return Optional.empty();
    }

    private static boolean isDesktopSessionDescriptorName(String name) {
        if (name == null || !name.endsWith(".json")) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if ("sessions-index.json".equals(lower) || "settings.json".equals(lower)
                || "config.json".equals(lower) || "manifest.json".equals(lower)) {
            return false;
        }
        if (lower.startsWith("local_") || lower.startsWith("session_")) {
            return true;
        }
        String stem = name.substring(0, name.length() - 5);
        return UUID_PATTERN.matcher(stem).matches();
    }

    private List<DesktopSession> listDesktopSessions(Path workingDirectory) {
        List<Path> roots = desktopSessionRoots();
        if (roots.isEmpty()) {
            return Collections.emptyList();
        }
        List<DesktopSession> out = new ArrayList<>();
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(root, 6)) {
                List<Path> descriptors = walk.filter(Files::isRegularFile)
                        .filter(p -> isDesktopSessionDescriptorName(p.getFileName().toString()))
                        .toList();
                for (Path file : descriptors) {
                    DesktopSession parsed = parseDesktopSessionDescriptor(file, workingDirectory);
                    if (parsed == null) {
                        continue;
                    }
                    if (workingDirectory != null
                            && !desktopSessionMatchesWorkingDirectory(parsed, workingDirectory)) {
                        continue;
                    }
                    out.add(parsed);
                }
            } catch (IOException ignored) {
                // Best-effort Desktop session scan.
            }
        }
        return out;
    }

    private static boolean desktopSessionMatchesWorkingDirectory(DesktopSession session, Path workingDirectory) {
        if (workingDirectory == null) {
            return true;
        }
        if (workingDirectoryMatches(session.summary().workingDirectory(), workingDirectory)) {
            return true;
        }
        for (String dir : session.candidateDirectories()) {
            if (workingDirectoryMatches(dir, workingDirectory)) {
                return true;
            }
        }
        return false;
    }

    private DesktopSession parseDesktopSessionDescriptor(Path file, Path requestedWorkingDirectory) {
        try {
            JsonNode node = ChatAdapterSupport.MAPPER.readTree(file.toFile());
            if (!node.isObject() || node.path("isArchived").asBoolean(false)) {
                return null;
            }
            String fileStem = file.getFileName().toString();
            if (fileStem.endsWith(".json")) {
                fileStem = fileStem.substring(0, fileStem.length() - 5);
            }
            String sessionId = firstNonBlank(
                    node.path("cliSessionId").asText(""),
                    node.path("sessionId").asText(""),
                    node.path("id").asText(""),
                    fileStem);
            if (sessionId.isBlank()) {
                return null;
            }
            List<String> candidateDirs = collectDesktopCandidateDirectories(node);
            Path transcript = findDesktopTranscriptFile(file, fileStem, sessionId, node);
            if (candidateDirs.isEmpty() && transcript != null && Files.isRegularFile(transcript)) {
                SessionMeta transcriptMeta = readSummaryMetaCached(transcript);
                if (transcriptMeta.workingDirectory() != null && !transcriptMeta.workingDirectory().isBlank()) {
                    candidateDirs.add(ChatAdapterSupport.stripWindowsExtendedPrefix(transcriptMeta.workingDirectory().trim()));
                }
            }
            String cleanedCwd = null;
            if (requestedWorkingDirectory != null) {
                for (String candidate : candidateDirs) {
                    if (workingDirectoryMatches(candidate, requestedWorkingDirectory)) {
                        cleanedCwd = candidate;
                        break;
                    }
                }
            }
            if (cleanedCwd == null && !candidateDirs.isEmpty()) {
                cleanedCwd = candidateDirs.get(0);
            }
            String title = firstNonBlank(
                    node.path("title").asText(""),
                    node.path("name").asText(""),
                    node.path("customTitle").asText(""),
                    node.path("initialMessage").asText(""),
                    node.path("firstUserMessage").asText(""),
                    "(untitled)");
            long modified = parseDesktopTimestamp(node, file);
            String model = firstNonBlank(node.path("model").asText(""), node.path("currentModel").asText(""));
            String thinkingLevel = firstNonBlank(node.path("thinkingLevel").asText(""), node.path("effort").asText(""));
            ChatSessionSummary summary = new ChatSessionSummary(
                    sessionId, id(), title.replaceAll("\\s+", " ").trim(), id(), -1, modified, cleanedCwd,
                    model.isBlank() ? null : model, defaultProviderId(),
                    thinkingLevel.isBlank() ? null : thinkingLevel);
            return new DesktopSession(summary, transcript, List.copyOf(candidateDirs));
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static List<String> collectDesktopCandidateDirectories(JsonNode node) {
        List<String> dirs = new ArrayList<>();
        for (String field : List.of(
                "originCwd", "cwd", "workingDirectory", "projectPath", "repoPath",
                "repositoryPath", "projectDir", "workspacePath", "folderPath",
                "directory", "gitRepoPath", "worktreePath")) {
            addDesktopDir(dirs, node.path(field).asText(""));
        }
        for (String arrayField : List.of("userSelectedFolders", "selectedFolders", "workspaceFolders", "folders")) {
            JsonNode arr = node.path(arrayField);
            if (arr.isArray()) {
                for (JsonNode item : arr) {
                    if (item.isTextual()) {
                        addDesktopDir(dirs, item.asText(""));
                    } else if (item.isObject()) {
                        addDesktopDir(dirs, firstNonBlank(
                                item.path("path").asText(""),
                                item.path("cwd").asText(""),
                                item.path("uri").asText("")));
                    }
                }
            }
        }
        return dirs;
    }

    private static void addDesktopDir(List<String> dirs, String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        String value = raw.trim();
        if (value.startsWith("file://")) {
            Path parsed = ChatAdapterSupport.fileUriToPath(value);
            if (parsed != null) {
                value = parsed.toString();
            }
        }
        String cleaned = ChatAdapterSupport.stripWindowsExtendedPrefix(value);
        if (cleaned != null && !cleaned.isBlank() && !dirs.contains(cleaned)) {
            dirs.add(cleaned);
        }
    }

    private static long parseDesktopTimestamp(JsonNode node, Path fallbackFile) {
        for (String field : List.of("lastActivityAt", "updatedAt", "createdAt")) {
            JsonNode v = node.path(field);
            if (v.isMissingNode() || v.isNull()) {
                continue;
            }
            if (v.canConvertToLong()) {
                long raw = v.asLong();
                if (raw > 0L) {
                    return raw < 100_000_000_000L ? raw * 1000L : raw;
                }
            } else if (v.isTextual()) {
                try {
                    return Instant.parse(v.asText().trim()).toEpochMilli();
                } catch (DateTimeParseException ignored) {
                    // Try next field.
                }
            }
        }
        return ChatAdapterSupport.lastModified(fallbackFile);
    }

    private static Path findDesktopTranscriptFile(Path descriptor, String fileStem, String sessionId, JsonNode node) {
        String explicit = node.path("transcriptPath").asText("");
        if (!explicit.isBlank()) {
            Path p = Path.of(ChatAdapterSupport.stripWindowsExtendedPrefix(explicit));
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        Path parent = descriptor.getParent();
        if (parent == null) {
            return null;
        }
        for (Path candidate : List.of(
                parent.resolve(fileStem).resolve("audit.jsonl"),
                parent.resolve(fileStem + ".jsonl"),
                parent.resolve(sessionId + ".jsonl"))) {
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        Path nestedProjects = parent.resolve(fileStem).resolve(".claude").resolve("projects");
        if (Files.isDirectory(nestedProjects)) {
            try (Stream<Path> walk = Files.walk(nestedProjects, 3)) {
                List<Path> jsonls = walk.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".jsonl"))
                        .filter(p -> !p.toString().replace('\\', '/').contains("/subagents/"))
                        .toList();
                for (Path candidate : jsonls) {
                    if ((sessionId + ".jsonl").equals(candidate.getFileName().toString())) {
                        return candidate;
                    }
                }
                if (!jsonls.isEmpty()) {
                    return jsonls.stream()
                            .max(Comparator.comparingLong(ChatAdapterSupport::lastModified))
                            .orElse(jsonls.get(0));
                }
            } catch (IOException ignored) {
                // Best effort nested sandbox transcript lookup.
            }
        }
        return null;
    }

    @Override
    public String resolveTitle(String sessionId) throws IOException {
        Optional<Path> file = findSessionFile(sessionId);
        if (file.isEmpty()) {
            Optional<DesktopSession> desktop = findDesktopSession(sessionId);
            if (desktop.isPresent()) {
                String title = desktop.get().summary().title();
                return title == null || title.isBlank() || "(untitled)".equals(title) ? sessionId : title;
            }
            return sessionId;
        }

        SessionMeta meta = readMeta(file.get());
        IndexedSession indexed = indexedSession(file.get(), meta, readSessionIndex(rootDir()));
        String title = preferredTitle(meta, indexed);
        return title.isBlank() || "(untitled)".equals(title) ? sessionId : title;
    }

    @Override
    public Optional<SessionFingerprint> sessionFingerprint(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        Optional<Path> file = nativeTranscriptFile(sessionId);
        if (file.isEmpty()) {
            file = findSessionFile(sessionId);
        }
        if (file.isPresent() && Files.isRegularFile(file.get())) {
            long mtime = Files.getLastModifiedTime(file.get()).toMillis();
            long size = Files.size(file.get());
            return Optional.of(new SessionFingerprint(mtime + ":" + size, mtime));
        }
        Optional<DesktopSession> desktop = findDesktopSession(sessionId);
        if (desktop.isPresent()) {
            Path transcript = desktop.get().transcriptFile();
            if (transcript != null && Files.isRegularFile(transcript)) {
                long mtime = Files.getLastModifiedTime(transcript).toMillis();
                long size = Files.size(transcript);
                return Optional.of(new SessionFingerprint("d:" + mtime + ":" + size, mtime));
            }
            long modified = desktop.get().summary().lastModifiedMillis();
            return Optional.of(new SessionFingerprint("ds:" + modified, modified));
        }
        return Optional.empty();
    }

    @Override
    public Optional<SessionLiveState> sessionLiveState(String sessionId) throws IOException {
        Optional<SessionFingerprint> fp = sessionFingerprint(sessionId);
        if (fp.isEmpty()) {
            return Optional.empty();
        }
        boolean livePid = hasLiveClaudeSessionPid(sessionId);
        long lastMod = fp.get().lastModifiedMillis();
        String reason = livePid ? "Claude session active" : null;
        return Optional.of(new SessionLiveState(fp.get().token(), lastMod, livePid, reason));
    }

    private boolean hasLiveClaudeSessionPid(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        Path parent = rootDir().getParent();
        if (parent == null) {
            return false;
        }
        Path sessionsDir = parent.resolve("sessions");
        if (!Files.isDirectory(sessionsDir)) {
            return false;
        }
        try (Stream<Path> files = Files.list(sessionsDir)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String name = file.getFileName().toString();
                if (!name.endsWith(".json")) {
                    continue;
                }
                try {
                    JsonNode node = ChatAdapterSupport.MAPPER.readTree(file.toFile());
                    if (!sessionId.equals(node.path("sessionId").asText(""))) {
                        continue;
                    }
                    long pid = node.path("pid").asLong(0L);
                    if (pid > 0L && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                        return true;
                    }
                } catch (Exception ignored) {
                    // Ignore unreadable or transient session PID files.
                }
            }
        } catch (IOException ignored) {
            // Best-effort probe.
        }
        return false;
    }

    @Override
    public Optional<SessionMetadata> readMetadata(String sessionId) throws IOException {
        Optional<Path> file = findSessionFile(sessionId);
        if (file.isEmpty()) {
            Optional<DesktopSession> desktop = findDesktopSession(sessionId);
            if (desktop.isPresent()) {
                if (desktop.get().transcriptFile() != null && Files.isRegularFile(desktop.get().transcriptFile())) {
                    file = Optional.of(desktop.get().transcriptFile());
                } else {
                    ChatSessionSummary s = desktop.get().summary();
                    SessionMetadata m = new SessionMetadata(s.model(), s.provider(), s.thinkingLevel(), null);
                    return m.isEmpty() ? Optional.empty() : Optional.of(m);
                }
            }
        }
        if (file.isEmpty()) {
            return Optional.empty();
        }
        SessionMeta meta = readMeta(file.get(), SUMMARY_SCAN_LINES);
        String model = meta.model() != null && !meta.model().isBlank() ? meta.model() : null;
        String effort = meta.thinkingLevel() != null && !meta.thinkingLevel().isBlank() ? meta.thinkingLevel() : null;
        String branch = meta.gitBranch() != null && !meta.gitBranch().isBlank() ? meta.gitBranch() : null;
        SessionMetadata result = new SessionMetadata(model, defaultProviderId(), effort, branch);
        return result.isEmpty() ? Optional.empty() : Optional.of(result);
    }

    protected String defaultProviderId() {
        return ID.equals(id()) ? "anthropic" : id();
    }

    @Override
    public List<RichTurn> readRichTurns(String sessionId) throws IOException {
        Optional<Path> file = findSessionFile(sessionId);
        if (file.isEmpty()) {
            Optional<DesktopSession> desktop = findDesktopSession(sessionId);
            if (desktop.isPresent() && desktop.get().transcriptFile() != null
                    && Files.isRegularFile(desktop.get().transcriptFile())) {
                file = Optional.of(desktop.get().transcriptFile());
            }
        }
        if (file.isEmpty()) {
            return Collections.emptyList();
        }
        boolean active = hasLiveClaudeSessionPid(sessionId);
        long mtime = ChatAdapterSupport.lastModified(file.get());
        boolean recent = mtime > 0L && (System.currentTimeMillis() - mtime) < 15_000L;
        return parseRichJsonl(file.get(), active || recent);
    }

    protected static List<RichTurn> parseRichJsonl(Path file, boolean activeHint) throws IOException {
        List<RichTurn> out = new ArrayList<>();
        StringBuilder assistantText = new StringBuilder();
        StringBuilder assistantThinking = new StringBuilder();
        Map<String, ToolCallView> assistantTools = new LinkedHashMap<>();
        Instant assistantTs = null;
        boolean hasAssistant = false;
        int anonSeq = 0;

        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode node;
                try {
                    node = ChatAdapterSupport.MAPPER.readTree(line);
                } catch (Exception ignored) {
                    continue;
                }
                String role = ChatAdapterSupport.extractRole(node);
                if (role == null) {
                    continue;
                }
                Instant ts = extractTimestamp(node);
                JsonNode message = node.path("message");
                JsonNode contentNode = message.isObject() ? message.path("content") : node.path("content");

                if ("assistant".equalsIgnoreCase(role)) {
                    boolean addedAnything = false;
                    boolean sawVisibleThinking = false;
                    boolean sawOmittedThinking = false;
                    boolean sawRedactedThinking = false;
                    long thinkingTokens = message.path("usage").path("output_tokens_details")
                            .path("thinking_tokens").asLong(0L);
                    if (contentNode.isArray()) {
                        for (JsonNode block : contentNode) {
                            String type = block.path("type").asText("");
                            if ("thinking".equals(type)) {
                                String t = block.path("thinking").asText(block.path("text").asText(""));
                                if (!t.isBlank()) {
                                    if (!assistantThinking.isEmpty()) assistantThinking.append("\n\n");
                                    assistantThinking.append(t.trim());
                                    sawVisibleThinking = true;
                                    addedAnything = true;
                                } else if (!block.path("signature").asText("").isBlank()) {
                                    sawOmittedThinking = true;
                                }
                            } else if ("redacted_thinking".equals(type)) {
                                sawRedactedThinking = true;
                            } else if ("text".equals(type)) {
                                String t = block.path("text").asText("");
                                if (!t.isBlank()) {
                                    if (!assistantText.isEmpty()) assistantText.append("\n\n");
                                    assistantText.append(t);
                                    addedAnything = true;
                                }
                            } else if ("tool_use".equals(type)) {
                                String callId = block.path("id").asText("");
                                String name = block.path("name").asText("tool");
                                String input = ChatSourceAdapter.formatToolPayload(block.path("input"), ChatSourceAdapter.MAX_RICH_TOOL_INPUT_CHARS);
                                String key = callId.isBlank() ? ("claude-tool-" + (++anonSeq)) : callId;
                                assistantTools.put(key, ToolCallView.started(key, name, input, assistantText.length()));
                                addedAnything = true;
                            }
                        }
                    } else {
                        String text = ChatAdapterSupport.extractContent(node);
                        if (text != null && !text.isBlank()) {
                            if (!assistantText.isEmpty()) assistantText.append("\n\n");
                            assistantText.append(text);
                            addedAnything = true;
                        }
                    }
                    if (!sawVisibleThinking && (sawOmittedThinking || sawRedactedThinking || thinkingTokens > 0L)) {
                        String note;
                        if (sawRedactedThinking) {
                            note = thinkingTokens > 0L
                                    ? "Redacted thinking (" + thinkingTokens + " tokens)"
                                    : "Redacted thinking";
                        } else if (thinkingTokens > 0L) {
                            note = "Extended thinking (" + thinkingTokens + " tokens — provider omitted raw trace)";
                        } else {
                            note = "Extended thinking (provider omitted raw trace)";
                        }
                        if (!assistantThinking.toString().contains(note)) {
                            if (!assistantThinking.isEmpty()) assistantThinking.append("\n\n");
                            assistantThinking.append(note);
                        }
                        addedAnything = true;
                    }
                    if (addedAnything) {
                        hasAssistant = true;
                        if (ts != null) assistantTs = ts;
                    }
                } else if ("user".equalsIgnoreCase(role)) {
                    boolean hadToolResult = false;
                    StringBuilder userText = new StringBuilder();
                    if (contentNode.isArray()) {
                        for (JsonNode block : contentNode) {
                            String type = block.path("type").asText("");
                            if ("tool_result".equals(type)) {
                                hadToolResult = true;
                                String callId = block.path("tool_use_id").asText("");
                                boolean isError = block.path("is_error").asBoolean(false);
                                String resultText = ChatSourceAdapter.formatToolPayload(block.path("content"), ChatSourceAdapter.MAX_RICH_TOOL_OUTPUT_CHARS);
                                ToolCallView existing = assistantTools.get(callId);
                                if (existing != null) {
                                    assistantTools.put(callId, ToolCallView.completed(
                                            existing.callId(),
                                            existing.tool(),
                                            existing.input(),
                                            !isError,
                                            existing.textOffset() == null ? 0 : existing.textOffset(),
                                            isError ? null : (resultText.isBlank() ? null : resultText),
                                            isError ? (resultText.isBlank() ? "Tool error" : resultText) : null));
                                }
                            } else if ("text".equals(type)) {
                                String t = block.path("text").asText("");
                                if (!t.isBlank()) {
                                    if (!userText.isEmpty()) userText.append('\n');
                                    userText.append(t);
                                }
                            }
                        }
                    } else {
                        String text = ChatAdapterSupport.extractContent(node);
                        if (text != null && !text.isBlank()) {
                            userText.append(text);
                        }
                    }
                    // Tool-result carrier user frames stay attached to the active assistant turn.
                    if (!userText.isEmpty() || !hadToolResult) {
                        if (hasAssistant) {
                            out.add(buildAssistantRichTurn(assistantText, assistantThinking, assistantTools, assistantTs, false));
                            assistantText.setLength(0);
                            assistantThinking.setLength(0);
                            assistantTools.clear();
                            assistantTs = null;
                            hasAssistant = false;
                        }
                        if (!userText.isEmpty()) {
                            out.add(new RichTurn("user", userText.toString(), null, List.of(), ts, false));
                        }
                    }
                }
            }
        }
        if (hasAssistant) {
            boolean hasOpenTool = assistantTools.values().stream().anyMatch(t -> "started".equals(t.status()));
            out.add(buildAssistantRichTurn(
                    assistantText, assistantThinking, assistantTools, assistantTs,
                    hasOpenTool || activeHint));
        }
        return out;
    }

    private static RichTurn buildAssistantRichTurn(
            StringBuilder text,
            StringBuilder thinking,
            Map<String, ToolCallView> tools,
            Instant timestamp,
            boolean streaming) {
        String think = thinking.toString().trim();
        return new RichTurn(
                "assistant",
                text.toString(),
                think.isEmpty() ? null : think,
                new ArrayList<>(tools.values()),
                timestamp,
                streaming);
    }

    private static String summarizeJsonNode(JsonNode node, int maxChars) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        String raw;
        if (node.isTextual()) {
            raw = node.asText("");
        } else if (node.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode item : node) {
                String t = item.isTextual() ? item.asText("") : item.path("text").asText("");
                if (!t.isBlank()) {
                    if (!sb.isEmpty()) sb.append(' ');
                    sb.append(t);
                }
            }
            raw = sb.isEmpty() ? node.toString() : sb.toString();
        } else {
            raw = node.toString();
        }
        String clean = raw.replaceAll("\\s+", " ").trim();
        return clean.length() <= maxChars ? clean : clean.substring(0, maxChars - 1).trim() + "…";
    }

    protected Optional<Path> findSessionFile(String sessionId) throws IOException {
        Path dir = rootDir();
        if (!Files.isDirectory(dir)) {
            return Optional.empty();
        }

        String needle = sessionId.endsWith(".jsonl")
                ? sessionId.substring(0, sessionId.length() - 6)
                : sessionId;

        // Native session IDs are transcript basenames. Resolve those first so resuming one UUID
        // never parses every transcript merely to discover that its filename already matched.
        for (Path path : directSessionFiles(dir, needle)) {
            SessionMeta meta = readMeta(path, SUMMARY_SCAN_LINES);
            IndexedSession indexed = indexedSession(
                    path, meta, readSessionIndexes(List.of(path.getParent())));
            if (!meta.sidechain() && !indexed.sidechain() && !hasTranscriptSidechainFlag(path)) {
                return Optional.of(path);
            }
        }

        // Aliases, slugs, and slug-named files are not encoded in filenames as UUIDs, so they
        // require metadata inspection. Check sessions-index.json first, then bounded cached headers
        // (never unbounded full-file parses).
        Map<String, IndexedSession> index = readSessionIndex(dir);
        IndexedSession indexedMatch = index.get(needle);
        if (indexedMatch != null && !indexedMatch.sidechain()
                && indexedMatch.fullPath() != null && !indexedMatch.fullPath().isBlank()) {
            Path candidate = Path.of(indexedMatch.fullPath());
            if (Files.isRegularFile(candidate)) {
                return Optional.of(candidate);
            }
        }
        for (Path path : listRootSessionFiles(dir)) {
            SessionMeta meta = readSummaryMetaCached(path);
            IndexedSession indexed = indexedSession(path, meta, index);
            if (meta.sidechain() || indexed.sidechain()) {
                continue;
            }
            if (needle.equals(meta.sessionId())
                    || needle.equals(preferredTitle(meta, indexed))
                    || needle.equals(meta.slug())) {
                return Optional.of(path);
            }
        }
        return Optional.empty();
    }

    private SessionMeta readSummaryMetaCached(Path path) {
        try {
            long mtime = ChatAdapterSupport.lastModified(path);
            long size = Files.size(path);
            CachedSummaryMeta cached = summaryMetaCache.get(path);
            if (cached != null && cached.mtimeMs() == mtime && cached.sizeBytes() == size) {
                return cached.meta();
            }
            SessionMeta meta = readMeta(path, SUMMARY_SCAN_LINES);
            if (summaryMetaCache.size() >= 8192) {
                summaryMetaCache.clear();
            }
            summaryMetaCache.put(path, new CachedSummaryMeta(mtime, size, meta));
            return meta;
        } catch (IOException e) {
            return readMeta(path, SUMMARY_SCAN_LINES);
        }
    }

    private static List<Path> directSessionFiles(Path root, String sessionId) {
        if (sessionId == null || sessionId.isBlank()
                || sessionId.contains("/") || sessionId.contains("\\")) {
            return Collections.emptyList();
        }
        try (Stream<Path> projects = Files.list(root)) {
            return projects.filter(Files::isDirectory)
                    .map(project -> project.resolve(sessionId + ".jsonl"))
                    .filter(Files::isRegularFile)
                    .sorted(Comparator.comparingLong(
                            ChatAdapterSupport::lastModified).reversed())
                    .toList();
        } catch (IOException ignore) {
            return Collections.emptyList();
        }
    }

    protected List<Path> listRootSessionFiles(Path root) throws IOException {
        try (Stream<Path> stream = Files.walk(root)) {
            return stream.filter(Files::isRegularFile)
                    .filter(path -> isRootSessionFile(root, path))
                    .toList();
        }
    }

    protected static List<ChatTurn> parseJsonl(Path file) throws IOException {
        List<ChatTurn> out = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    JsonNode node = ChatAdapterSupport.MAPPER.readTree(line);
                    String role = ChatAdapterSupport.extractRole(node);
                    String content = ChatAdapterSupport.extractContent(node);
                    if (role != null && content != null && !content.isBlank()) {
                        ArrayNode rawBlocks = extractRawContentBlocks(node);
                        out.add(new ChatTurn(role, content, extractTimestamp(node), rawBlocks));
                    }
                } catch (Exception ignore) {
                }
            }
        }
        return out;
    }

    private static ArrayNode extractRawContentBlocks(JsonNode node) {
        JsonNode message = node.path("message");
        JsonNode content = message.isObject() ? message.path("content") : node.path("content");
        if (content.isArray()) {
            for (JsonNode block : content) {
                String type = block.path("type").asText("");
                if ("tool_use".equals(type) || "tool_result".equals(type)) {
                    return (ArrayNode) content;
                }
            }
        }
        return null;
    }

    private static Instant extractTimestamp(JsonNode node) {
        JsonNode timestamp = node.path("timestamp");
        if (timestamp.isMissingNode() || timestamp.isNull()) {
            timestamp = node.path("message").path("timestamp");
        }
        if (timestamp.isNumber()) {
            long value = timestamp.asLong();
            return value < 100_000_000_000L
                    ? Instant.ofEpochSecond(value)
                    : Instant.ofEpochMilli(value);
        }
        if (timestamp.isTextual()) {
            String raw = timestamp.asText();
            try {
                return Instant.parse(raw);
            } catch (DateTimeParseException ignore) {
                try {
                    long value = Long.parseLong(raw);
                    return value < 100_000_000_000L
                            ? Instant.ofEpochSecond(value)
                            : Instant.ofEpochMilli(value);
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private ChatSessionSummary toSummary(
            Path path,
            long fileModifiedMillis,
            SessionMeta meta,
            IndexedSession indexed,
            HistorySession history) {
        String fallbackId = sessionIdFromPath(path);
        String sessionId = firstNonBlank(meta.sessionId(), indexed.sessionId(), fallbackId);
        long modified = Math.max(fileModifiedMillis, indexed.modifiedMillis());
        String workingDirectory = firstNonBlank(
                history == null ? null : history.projectPath(),
                indexed.projectPath(),
                meta.workingDirectory());
        return new ChatSessionSummary(
                sessionId,
                id(),
                preferredTitle(meta, indexed, history),
                id(),
                indexed.messageCount(),
                modified,
                workingDirectory.isBlank() ? null : workingDirectory,
                meta.model() != null && !meta.model().isBlank() ? meta.model() : null,
                defaultProviderId(),
                meta.thinkingLevel() != null && !meta.thinkingLevel().isBlank() ? meta.thinkingLevel() : null);
    }

    private SessionMeta readMeta(Path path) {
        return readMeta(path, -1);
    }

    private SessionMeta readMeta(Path path, int maxLines) {
        String sessionId = null;
        String customTitle = null;
        String aiTitle = null;
        String slug = null;
        String agentName = null;
        String firstUserText = null;
        String lastPrompt = null;
        String cwd = null;
        String model = null;
        String thinkingLevel = null;
        String gitBranch = null;
        String entrypoint = null;
        boolean queuedPrompt = false;
        boolean hasAssistantResponse = false;
        boolean sidechain = false;

        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String line;
            int linesRead = 0;
            while ((line = reader.readLine()) != null) {
                if (maxLines >= 0 && linesRead++ >= maxLines) {
                    break;
                }
                if (line.isBlank()) {
                    continue;
                }
                try {
                    JsonNode node = ChatAdapterSupport.MAPPER.readTree(line);
                    sidechain = sidechain || node.path("isSidechain").asBoolean(false);
                    if (sessionId == null) {
                        String candidate = node.path("sessionId").asText(null);
                        if (candidate != null && !candidate.isBlank()) {
                            sessionId = candidate;
                        }
                    }
                    if (cwd == null) {
                        String candidate = node.path("cwd").asText(null);
                        if (candidate != null && !candidate.isBlank()) {
                            cwd = candidate;
                        }
                    }
                    if (entrypoint == null) {
                        String candidate = node.path("entrypoint").asText(null);
                        if (candidate != null && !candidate.isBlank()) {
                            entrypoint = candidate.trim();
                        }
                    }
                    String candidateModel = extractNodeModel(node);
                    if (candidateModel != null) {
                        model = candidateModel;
                    }
                    String candidateThinking = extractNodeThinkingLevel(node);
                    if (candidateThinking != null) {
                        thinkingLevel = candidateThinking;
                    }
                    String candidateBranch = node.path("gitBranch").asText(null);
                    if (candidateBranch != null && !candidateBranch.isBlank()) {
                        gitBranch = candidateBranch.trim();
                    }

                    String type = node.path("type").asText("");
                    if ("assistant".equals(type)) {
                        hasAssistantResponse = true;
                    }
                    if ("queue-operation".equals(type)
                            && "enqueue".equals(node.path("operation").asText(""))) {
                        queuedPrompt = true;
                    }
                    if (firstUserText == null && "user".equals(type)) {
                        String candidate = ChatAdapterSupport.extractContent(node);
                        if (candidate != null && !candidate.isBlank()
                                && !candidate.startsWith("[tool-result]")) {
                            firstUserText = summarizeTitle(candidate);
                        }
                    }
                    if ("custom-title".equals(type)) {
                        String candidate = node.path("customTitle").asText(null);
                        if (candidate != null && !candidate.isBlank()) {
                            customTitle = candidate;
                        }
                    } else if ("ai-title".equals(type)) {
                        String candidate = node.path("aiTitle").asText(null);
                        if (candidate != null && !candidate.isBlank()) {
                            aiTitle = candidate;
                        }
                    } else if ("last-prompt".equals(type)) {
                        String candidate = node.path("lastPrompt").asText(null);
                        if (candidate != null && !candidate.isBlank()) {
                            lastPrompt = summarizeTitle(candidate);
                        }
                    } else if ("agent-name".equals(type)) {
                        String candidate = node.path("agentName").asText(null);
                        if (candidate != null && !candidate.isBlank()) {
                            agentName = candidate;
                        }
                    }
                    String candidateSlug = node.path("slug").asText(null);
                    if (candidateSlug != null && !candidateSlug.isBlank()) {
                        slug = candidateSlug;
                    }
                } catch (Exception ignore) {
                }
            }
        } catch (IOException ignore) {
        }

        SessionMeta header = new SessionMeta(
                sessionId,
                customTitle,
                aiTitle,
                slug,
                agentName,
                firstUserText,
                lastPrompt,
                cwd,
                queuedPrompt,
                hasAssistantResponse,
                sidechain,
                entrypoint,
                model,
                thinkingLevel,
                gitBranch);
        return maxLines < 0 ? header : mergeMeta(header, readTailMeta(path));
    }

    private SessionMeta readTailMeta(Path path) {
        String customTitle = null;
        String aiTitle = null;
        String slug = null;
        String agentName = null;
        String lastPrompt = null;
        String entrypoint = null;
        String model = null;
        String thinkingLevel = null;
        String gitBranch = null;
        boolean hasAssistantResponse = false;
        boolean sidechain = false;

        try (SeekableByteChannel channel = Files.newByteChannel(path, StandardOpenOption.READ)) {
            long size = channel.size();
            int length = (int) Math.min(size, SUMMARY_TAIL_BYTES);
            long start = size - length;
            channel.position(start);

            ByteBuffer buffer = ByteBuffer.allocate(length);
            while (buffer.hasRemaining()) {
                int bytesRead = channel.read(buffer);
                if (bytesRead <= 0) {
                    break;
                }
            }
            buffer.flip();
            String tail = StandardCharsets.UTF_8.decode(buffer).toString();
            if (start > 0) {
                int firstNewline = tail.indexOf('\n');
                if (firstNewline < 0) {
                    return SessionMeta.EMPTY;
                }
                tail = tail.substring(firstNewline + 1);
            }

            for (String line : tail.split("\\R")) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    JsonNode node = ChatAdapterSupport.MAPPER.readTree(line);
                    sidechain = sidechain || node.path("isSidechain").asBoolean(false);
                    if (entrypoint == null) {
                        String candidateEntrypoint = node.path("entrypoint").asText(null);
                        if (candidateEntrypoint != null && !candidateEntrypoint.isBlank()) {
                            entrypoint = candidateEntrypoint.trim();
                        }
                    }
                    String candidateModel = extractNodeModel(node);
                    if (candidateModel != null) {
                        model = candidateModel;
                    }
                    String candidateThinking = extractNodeThinkingLevel(node);
                    if (candidateThinking != null) {
                        thinkingLevel = candidateThinking;
                    }
                    String candidateBranch = node.path("gitBranch").asText(null);
                    if (candidateBranch != null && !candidateBranch.isBlank()) {
                        gitBranch = candidateBranch.trim();
                    }
                    String type = node.path("type").asText("");
                    if ("assistant".equals(type)) {
                        hasAssistantResponse = true;
                    }
                    if ("custom-title".equals(type)) {
                        String candidate = node.path("customTitle").asText(null);
                        if (candidate != null && !candidate.isBlank()) {
                            customTitle = candidate;
                        }
                    } else if ("ai-title".equals(type)) {
                        String candidate = node.path("aiTitle").asText(null);
                        if (candidate != null && !candidate.isBlank()) {
                            aiTitle = candidate;
                        }
                    } else if ("last-prompt".equals(type)) {
                        String candidate = node.path("lastPrompt").asText(null);
                        if (candidate != null && !candidate.isBlank()) {
                            lastPrompt = summarizeTitle(candidate);
                        }
                    } else if ("agent-name".equals(type)) {
                        String candidate = node.path("agentName").asText(null);
                        if (candidate != null && !candidate.isBlank()) {
                            agentName = candidate;
                        }
                    }
                    String candidateSlug = node.path("slug").asText(null);
                    if (candidateSlug != null && !candidateSlug.isBlank()) {
                        slug = candidateSlug;
                    }
                } catch (Exception ignore) {
                }
            }
        } catch (IOException ignore) {
        }

        return new SessionMeta(
                null,
                customTitle,
                aiTitle,
                slug,
                agentName,
                null,
                lastPrompt,
                null,
                false,
                hasAssistantResponse,
                sidechain,
                entrypoint,
                model,
                thinkingLevel,
                gitBranch);
    }

    private static boolean isUnattendedQueuedTask(SessionMeta meta) {
        // Modern Claude Code CLI, Kompile, and SDK sessions emit queue-operation: enqueue on every
        // prompt and do not write interactive ~/.claude/history.jsonl entries. Only treat a queued
        // transcript absent from history.jsonl as a print-mode task stub when it has neither an
        // assistant reply nor an interactive/managed entrypoint ("kompile", "cli", "sdk-cli").
        if (meta.hasAssistantResponse()) {
            return false;
        }
        String ep = meta.entrypoint();
        if (ep != null && ("kompile".equalsIgnoreCase(ep)
                || "cli".equalsIgnoreCase(ep)
                || "sdk-cli".equalsIgnoreCase(ep))) {
            return false;
        }
        return true;
    }

    private static String extractNodeModel(JsonNode node) {
        String candidate = firstNonBlank(
                node.path("message").path("model").asText(""),
                node.path("params").path("model").asText(""),
                node.path("model").asText(""));
        if (candidate.isBlank() || "<synthetic>".equalsIgnoreCase(candidate)) {
            return null;
        }
        return candidate.trim();
    }

    private static String extractNodeThinkingLevel(JsonNode node) {
        String effort = firstNonBlank(
                node.path("params").path("output_config").path("effort").asText(""),
                node.path("effort").asText(""),
                node.path("thinkingLevel").asText(""),
                node.path("params").path("thinking").path("type").asText(""));
        return effort.isBlank() ? null : effort.trim();
    }

    private static SessionMeta mergeMeta(SessionMeta header, SessionMeta tail) {
        return new SessionMeta(
                firstNonBlank(header.sessionId(), tail.sessionId()),
                firstNonBlank(tail.customTitle(), header.customTitle()),
                firstNonBlank(tail.aiTitle(), header.aiTitle()),
                firstNonBlank(tail.slug(), header.slug()),
                firstNonBlank(tail.agentName(), header.agentName()),
                firstNonBlank(header.firstUserText(), tail.firstUserText()),
                firstNonBlank(tail.lastPrompt(), header.lastPrompt()),
                firstNonBlank(header.workingDirectory(), tail.workingDirectory()),
                header.queuedPrompt(),
                header.hasAssistantResponse() || tail.hasAssistantResponse(),
                header.sidechain() || tail.sidechain(),
                firstNonBlank(header.entrypoint(), tail.entrypoint()),
                firstNonBlank(tail.model(), header.model()),
                firstNonBlank(tail.thinkingLevel(), header.thinkingLevel()),
                firstNonBlank(tail.gitBranch(), header.gitBranch()));
    }

    private static String preferredTitle(SessionMeta meta, IndexedSession indexed) {
        return preferredTitle(meta, indexed, null);
    }

    private static String preferredTitle(
            SessionMeta meta,
            IndexedSession indexed,
            HistorySession history) {
        String title = firstNonBlank(
                meta.customTitle(),
                meta.aiTitle(),
                indexed.nativeEntry() ? indexed.summary() : null,
                meta.lastPrompt(),
                history == null ? null : history.lastPrompt(),
                indexed.summary(),
                indexed.firstPrompt(),
                meta.slug(),
                meta.agentName(),
                meta.firstUserText());
        return title.isBlank() ? "(untitled)" : title.replaceAll("\\s+", " ").trim();
    }

    private static String summarizeTitle(String content) {
        return content.replaceAll("\\s+", " ").trim();
    }

    private static boolean hasTranscriptSidechainFlag(Path path) {
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String line;
            int linesRead = 0;
            while ((line = reader.readLine()) != null && linesRead++ < 50) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    JsonNode node = ChatAdapterSupport.MAPPER.readTree(line);
                    JsonNode flag = node.get("isSidechain");
                    if (flag != null && !flag.isNull()) {
                        return flag.asBoolean(false);
                    }
                } catch (Exception ignore) {
                }
            }
        } catch (IOException ignore) {
        }
        return false;
    }

    private static boolean isRootSessionFile(Path root, Path path) {
        if (!path.getFileName().toString().endsWith(".jsonl")) {
            return false;
        }
        Path relative;
        try {
            relative = root.toAbsolutePath().normalize()
                    .relativize(path.toAbsolutePath().normalize());
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (relative.getNameCount() != 2) {
            return false;
        }
        String fileName = path.getFileName().toString();
        return !fileName.startsWith("agent-")
                && !"subagents".equalsIgnoreCase(path.getParent().getFileName().toString());
    }

    private HistoryIndex readHistoryIndex(Path workingDirectory) {
        Path file = historyFile();
        if (!Files.isRegularFile(file)) {
            return HistoryIndex.UNAVAILABLE;
        }

        Map<String, HistorySession> sessions = new HashMap<>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    JsonNode node = ChatAdapterSupport.MAPPER.readTree(line);
                    String sessionId = node.path("sessionId").asText(null);
                    String projectPath = node.path("project").asText(null);
                    if (sessionId == null || sessionId.isBlank()
                            || (workingDirectory != null
                            && !workingDirectoryMatches(projectPath, workingDirectory))) {
                        continue;
                    }

                    HistorySession previous = sessions.get(sessionId);
                    sessions.put(sessionId, new HistorySession(
                            firstNonBlank(
                                    node.path("display").asText(null),
                                    previous == null ? null : previous.lastPrompt()),
                            firstNonBlank(
                                    projectPath,
                                    previous == null ? null : previous.projectPath())));
                } catch (Exception ignore) {
                }
            }
            return new HistoryIndex(true, sessions);
        } catch (IOException ignore) {
            return HistoryIndex.UNAVAILABLE;
        }
    }

    private static String sessionIdFromPath(Path path) {
        String fileName = path.getFileName().toString();
        return fileName.endsWith(".jsonl")
                ? fileName.substring(0, fileName.length() - 6)
                : fileName;
    }

    private Map<String, IndexedSession> readSessionIndex(Path root) {
        return readSessionIndexes(projectDirectories(root, null));
    }

    private Map<String, IndexedSession> readSessionIndexes(List<Path> projects) {
        Map<String, IndexedSession> sessions = new HashMap<>();
        for (Path project : projects) {
            Path indexFile = project.resolve(SESSION_INDEX);
            if (!Files.isRegularFile(indexFile)) {
                continue;
            }
            try {
                JsonNode document = ChatAdapterSupport.MAPPER.readTree(indexFile.toFile());
                JsonNode entries = document.path("entries");
                if (entries.isArray()) {
                    for (JsonNode entry : entries) {
                        addIndexedSession(sessions, parseIndexedSession(entry, true));
                    }
                }
                document.fields().forEachRemaining(field -> {
                    JsonNode value = field.getValue();
                    if (value.isObject() && (value.has("id") || value.has("sessionId"))) {
                        addIndexedSession(sessions, parseIndexedSession(value, false));
                    }
                });
            } catch (Exception ignore) {
            }
        }
        return sessions;
    }

    private static List<Path> projectDirectories(Path root, Path workingDirectory) {
        if (!Files.isDirectory(root)) {
            return Collections.emptyList();
        }
        try (Stream<Path> projects = Files.list(root)) {
            return projects.filter(Files::isDirectory)
                    .filter(project -> workingDirectory == null
                            || projectDirectoryMatches(project, workingDirectory))
                    .toList();
        } catch (IOException ignore) {
            return Collections.emptyList();
        }
    }

    private static boolean projectDirectoryMatches(Path project, Path workingDirectory) {
        String normalizedDir = ChatAdapterSupport.stripWindowsExtendedPrefix(
                workingDirectory.toAbsolutePath().normalize().toString());
        String encoded = encodeProjectDirectory(normalizedDir);
        String projectName = project.getFileName().toString();
        if (projectName.equals(encoded)) {
            return true;
        }
        if (ChatAdapterSupport.isWindows() || ChatAdapterSupport.isWindowsDrivePath(normalizedDir)) {
            if (projectName.equalsIgnoreCase(encoded)) {
                return true;
            }
            // Recent Claude Code versions also replace dots/underscores in project dir slugs.
            String dotNormalized = encoded.replace('.', '-');
            if (projectName.equalsIgnoreCase(dotNormalized)) {
                return true;
            }
        }
        return false;
    }

    static String encodeProjectDirectory(String directory) {
        return ChatAdapterSupport.stripWindowsExtendedPrefix(directory)
                .replace('\\', '/')
                .replace(':', '-')
                .replace('/', '-');
    }

    private static List<SessionFile> rootSessionFiles(List<Path> projects) {
        List<SessionFile> files = new ArrayList<>();
        for (Path project : projects) {
            try (Stream<Path> entries = Files.list(project)) {
                entries.filter(Files::isRegularFile)
                        .filter(path -> {
                            String name = path.getFileName().toString();
                            return name.endsWith(".jsonl") && !name.startsWith("agent-");
                        })
                        .forEach(path -> files.add(new SessionFile(
                                path, ChatAdapterSupport.lastModified(path))));
            } catch (IOException ignore) {
            }
        }
        return files;
    }

    private static boolean workingDirectoryMatches(String sessionDirectory, Path workingDirectory) {
        return ChatAdapterSupport.pathsEqual(sessionDirectory, workingDirectory);
    }

    private static void addIndexedSession(Map<String, IndexedSession> sessions, IndexedSession indexed) {
        if (indexed.sessionId() != null && !indexed.sessionId().isBlank()) {
            sessions.putIfAbsent(indexed.sessionId(), indexed);
        }
        if (indexed.fullPath() != null && !indexed.fullPath().isBlank()) {
            try {
                sessions.putIfAbsent(
                        Path.of(indexed.fullPath()).toAbsolutePath().normalize().toString(), indexed);
            } catch (Exception ignore) {
            }
        }
    }

    private static IndexedSession parseIndexedSession(JsonNode node, boolean nativeEntry) {
        String sessionId = firstNonBlank(
                node.path("sessionId").asText(null),
                node.path("id").asText(null));
        String firstPrompt = node.path("firstPrompt").asText(null);
        String summary = node.path("summary").asText(null);
        String fullPath = node.path("fullPath").asText(null);
        String projectPath = node.path("projectPath").asText(null);
        int messageCount = node.has("messageCount") ? node.path("messageCount").asInt(-1) : -1;
        long modified = parseIndexTimestamp(
                node.has("modified") ? node.get("modified") : node.get("updatedAt"));
        boolean sidechainKnown = node.has("isSidechain")
                && !node.path("isSidechain").isNull();
        boolean sidechain = node.path("isSidechain").asBoolean(false);
        return new IndexedSession(
                sessionId,
                firstPrompt,
                summary,
                fullPath,
                projectPath,
                messageCount,
                modified,
                sidechain,
                sidechainKnown,
                nativeEntry);
    }

    private static long parseIndexTimestamp(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return 0L;
        }
        if (value.isNumber()) {
            long timestamp = value.asLong();
            return timestamp < 100_000_000_000L ? timestamp * 1000L : timestamp;
        }
        if (value.isTextual()) {
            try {
                return Instant.parse(value.asText()).toEpochMilli();
            } catch (Exception ignore) {
                try {
                    long timestamp = Long.parseLong(value.asText());
                    return timestamp < 100_000_000_000L ? timestamp * 1000L : timestamp;
                } catch (NumberFormatException ignored) {
                    return 0L;
                }
            }
        }
        return 0L;
    }

    private static IndexedSession indexedSession(
            Path path,
            SessionMeta meta,
            Map<String, IndexedSession> index) {
        IndexedSession indexed = meta == null || meta.sessionId() == null
                ? null
                : index.get(meta.sessionId());
        if (indexed == null) {
            String fileName = path.getFileName().toString();
            String fallbackId = fileName.substring(0, fileName.length() - 6);
            indexed = index.get(fallbackId);
        }
        if (indexed == null) {
            indexed = index.get(path.toAbsolutePath().normalize().toString());
        }
        return indexed == null ? IndexedSession.EMPTY : indexed;
    }

    private int countSessions(Path dir) {
        try {
            return list().size();
        } catch (IOException ignore) {
            return 0;
        }
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private record SessionMeta(
            String sessionId,
            String customTitle,
            String aiTitle,
            String slug,
            String agentName,
            String firstUserText,
            String lastPrompt,
            String workingDirectory,
            boolean queuedPrompt,
            boolean hasAssistantResponse,
            boolean sidechain,
            String entrypoint,
            String model,
            String thinkingLevel,
            String gitBranch) {
        private static final SessionMeta EMPTY =
                new SessionMeta(
                        null, null, null, null, null, null, null, null, false, false, false, null, null, null, null);
    }

    private record IndexedSession(
            String sessionId,
            String firstPrompt,
            String summary,
            String fullPath,
            String projectPath,
            int messageCount,
            long modifiedMillis,
            boolean sidechain,
            boolean sidechainKnown,
            boolean nativeEntry) {
        private static final IndexedSession EMPTY =
                new IndexedSession(
                        null, null, null, null, null, -1, 0L, false, false, false);
    }

    private record HistorySession(String lastPrompt, String projectPath) {
    }

    private record HistoryIndex(boolean available, Map<String, HistorySession> sessions) {
        private static final HistoryIndex UNAVAILABLE =
                new HistoryIndex(false, Collections.emptyMap());

        private HistorySession find(String... sessionIds) {
            for (String sessionId : sessionIds) {
                if (sessionId != null && !sessionId.isBlank()) {
                    HistorySession session = sessions.get(sessionId);
                    if (session != null) {
                        return session;
                    }
                }
            }
            return null;
        }
    }

    private record SessionFile(Path path, long modifiedMillis) {
    }
}

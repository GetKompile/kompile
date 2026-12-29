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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class CodexAdapter implements ChatSourceAdapter {

    public static final String ID = "codex";

    private static final Pattern ROLLOUT_NAME = Pattern.compile(
            "^rollout-\\d{4}-\\d{2}-\\d{2}T\\d{2}(?:-\\d{2}){2}-(.+)\\.jsonl(?:\\.zst)?$");
    private static final Pattern STATE_DATABASE_NAME = Pattern.compile("^state_([0-9]+)\\.sqlite$");

    private record CachedRolloutHeader(long mtimeMs, long sizeBytes, String sessionId) {}
    private final Map<Path, CachedRolloutHeader> rolloutSessionIdCache = new ConcurrentHashMap<>();

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "Codex";
    }

    public static Path configuredCodexHome() {
        Optional<Path> override = ExternalVendorPathsStore.configuredDataDir(ID);
        if (override.isPresent()) {
            Path p = override.get();
            if (p.getFileName() != null && "sessions".equalsIgnoreCase(p.getFileName().toString())
                    && p.getParent() != null) {
                return p.getParent();
            }
            return p;
        }
        String configured = System.getProperty("kompile.codex.home");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("CODEX_HOME");
        }
        return configured == null || configured.isBlank()
                ? ChatAdapterSupport.userHome().resolve(".codex")
                : Path.of(configured).toAbsolutePath().normalize();
    }

    protected Path codexHome() {
        return configuredCodexHome();
    }

    protected Path sessionsDir() {
        return codexHome().resolve("sessions");
    }

    protected Path historyFile() {
        return codexHome().resolve("history.jsonl");
    }

    /**
     * All Codex state homes to fuse transparently (CLI {@code ~/.codex} plus any Desktop/MSIX
     * companion store that contains a state database or rollout sessions). Subclasses overriding
     * {@link #codexHome()} stay isolated to their overridden home.
     */
    protected List<Path> allCodexHomes() {
        Path primary = codexHome().toAbsolutePath().normalize();
        List<Path> homes = new ArrayList<>();
        homes.add(primary);
        Path defaultHome = ChatAdapterSupport.userHome().resolve(".codex").toAbsolutePath().normalize();
        if (!primary.equals(defaultHome)) {
            return homes;
        }
        // Check Desktop companion config dir (e.g. %APPDATA%/Codex, ~/Library/Application Support/Codex, ~/.config/Codex).
        addCodexHomeIfPresent(homes, ChatAdapterSupport.userConfigDir().resolve("Codex"));
        // Check Windows Store MSIX virtualized .codex stores (%LOCALAPPDATA%\Packages\OpenAI.Codex_*\LocalCache\...).
        if (ChatAdapterSupport.isWindows()) {
            Path packages = ChatAdapterSupport.windowsLocalAppData().resolve("Packages");
            if (Files.isDirectory(packages)) {
                try (Stream<Path> dirs = Files.list(packages)) {
                    for (Path pkg : dirs.filter(Files::isDirectory).toList()) {
                        String name = pkg.getFileName() == null ? "" : pkg.getFileName().toString().toLowerCase(Locale.ROOT);
                        if (name.startsWith("openai.codex")) {
                            addCodexHomeIfPresent(homes, pkg.resolve("LocalCache").resolve("Roaming").resolve(".codex"));
                            addCodexHomeIfPresent(homes, pkg.resolve("LocalCache").resolve("Local").resolve(".codex"));
                            addCodexHomeIfPresent(homes, pkg.resolve("LocalCache").resolve("Roaming").resolve("Codex"));
                        }
                    }
                } catch (IOException ignored) {
                    // Best-effort MSIX probe.
                }
            }
        }
        return homes;
    }

    private static void addCodexHomeIfPresent(List<Path> homes, Path candidate) {
        if (candidate == null || !Files.isDirectory(candidate)) {
            return;
        }
        Path normalized = candidate.toAbsolutePath().normalize();
        if (homes.contains(normalized)) {
            return;
        }
        if (findStateDatabase(normalized).isPresent()
                || Files.isDirectory(normalized.resolve("sessions"))
                || Files.isRegularFile(normalized.resolve("history.jsonl"))) {
            homes.add(normalized);
        }
    }

    protected List<Path> stateDatabases() {
        List<Path> dbs = new ArrayList<>();
        String configured = System.getenv("CODEX_SQLITE_HOME");
        if (configured != null && !configured.isBlank()) {
            findStateDatabase(Path.of(configured)).ifPresent(dbs::add);
        }
        for (Path home : allCodexHomes()) {
            findStateDatabase(home).ifPresent(db -> {
                Path norm = db.toAbsolutePath().normalize();
                if (!dbs.contains(norm)) {
                    dbs.add(norm);
                }
            });
        }
        return dbs;
    }

    protected Optional<Path> stateDatabase() {
        List<Path> dbs = stateDatabases();
        return dbs.isEmpty() ? Optional.empty() : Optional.of(dbs.get(0));
    }

    private static Optional<Path> findStateDatabase(Path root) {
        if (Files.isRegularFile(root)
                && STATE_DATABASE_NAME.matcher(root.getFileName().toString()).matches()) {
            return Optional.of(root);
        }
        if (!Files.isDirectory(root)) {
            return Optional.empty();
        }
        try (Stream<Path> files = Files.list(root)) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> STATE_DATABASE_NAME.matcher(path.getFileName().toString()).matches())
                    .max(Comparator.comparingInt(CodexAdapter::stateDatabaseVersion));
        } catch (IOException ignore) {
            return Optional.empty();
        }
    }

    private static int stateDatabaseVersion(Path path) {
        Matcher matcher = STATE_DATABASE_NAME.matcher(path.getFileName().toString());
        if (!matcher.matches()) {
            return -1;
        }
        try {
            return Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException ignore) {
            return -1;
        }
    }

    @Override
    public SourceInfo discover() {
        boolean hasSessions = Files.isDirectory(sessionsDir());
        boolean hasHistory = Files.isRegularFile(historyFile());
        Optional<Path> db = stateDatabase();
        if (!hasSessions && !hasHistory && db.isEmpty()) {
            return SourceInfo.unavailable(id(), displayName(), codexHome().toString(), "not found");
        }
        try {
            // Fast local-only discovery: prefer the indexed SQLite DB and NEVER spawn `codex app-server`.
            return SourceInfo.available(id(), displayName(), codexHome().toString(), listInternal(null, false).size());
        } catch (IOException e) {
            return SourceInfo.unavailable(
                    id(), displayName(), codexHome().toString(), "sessions unreadable: " + e.getMessage());
        }
    }

    @Override
    public boolean isWorkingDirectoryScopeAuthoritative() {
        return true;
    }

    @Override
    public List<ChatSessionSummary> list() throws IOException {
        return listInternal(null, true, -1);
    }

    @Override
    public List<ChatSessionSummary> list(int limit) throws IOException {
        return listInternal(null, true, limit);
    }

    @Override
    public List<ChatSessionSummary> list(Path workingDirectory) throws IOException {
        return listInternal(workingDirectory == null
                ? null
                : workingDirectory.toAbsolutePath().normalize(), true, -1);
    }

    @Override
    public List<ChatSessionSummary> list(Path workingDirectory, int limit) throws IOException {
        return listInternal(workingDirectory == null
                ? null
                : workingDirectory.toAbsolutePath().normalize(), true, limit);
    }

    private List<ChatSessionSummary> listInternal(Path workingDirectory, boolean allowAppServer) throws IOException {
        return listInternal(workingDirectory, allowAppServer, -1);
    }

    private List<ChatSessionSummary> listInternal(Path workingDirectory, boolean allowAppServer, int limit) throws IOException {
        if (limit == 0) {
            return Collections.emptyList();
        }
        // The indexed state DB is the same projection the app-server reads, and
        // real stores hold thousands of threads (this machine: 1.1 GB). Spawning
        // `codex app-server` cold for every resume listing costs seconds of
        // paginated subprocess round-trips, so read the indexed threads first
        // and keep the app-server spawn as the fallback for Codex installs
        // without (or with an unreadable) state DB.
        Optional<List<ChatSessionSummary>> indexed = listIndexedThreads(workingDirectory, limit);
        if (indexed.isPresent()) {
            return indexed.get();
        }

        if (allowAppServer) {
            Optional<List<ChatSessionSummary>> nativeThreads = listAppServerThreads(workingDirectory);
            if (nativeThreads.isPresent()) {
                List<ChatSessionSummary> threads = nativeThreads.get();
                return limit >= 0 && threads.size() > limit ? new ArrayList<>(threads.subList(0, limit)) : threads;
            }
        }

        // history.jsonl has no working-directory field. For project-scoped resume loading,
        // rollout metadata already contains the native picker title and cwd, so avoid parsing
        // the entire (often tens-of-megabytes) history file.
        Map<String, HistorySummary> history = workingDirectory == null
                && Files.isRegularFile(historyFile())
                ? readHistorySummaries(historyFile())
                : Collections.emptyMap();
        Map<String, ChatSessionSummary> summaries = new LinkedHashMap<>();
        Set<String> rolloutSessionIds = new HashSet<>();

        String targetOriginUrl = workingDirectory == null ? null : readGitOriginUrl(workingDirectory);
        for (Path path : rolloutFilesNewestFirst()) {
            RolloutMeta meta;
            try {
                meta = readRolloutMeta(path);
            } catch (IOException ignore) {
                continue;
            }
            String sessionId = meta.sessionId();
            if (sessionId == null || sessionId.isBlank()) {
                continue;
            }
            rolloutSessionIds.add(sessionId);
            if (!meta.interactive()
                    || (workingDirectory != null
                    && !matchesWorkingDirectoryOrWorktree(meta.workingDirectory(), null, workingDirectory, targetOriginUrl))) {
                continue;
            }
            HistorySummary historySummary = history.get(sessionId);
            String title = firstNonBlank(
                    historySummary == null ? null : historySummary.title(),
                    meta.title(),
                    "(untitled)");
            summaries.putIfAbsent(sessionId, new ChatSessionSummary(
                    sessionId,
                    id(),
                    title,
                    id(),
                    meta.turnCount(),
                    ChatAdapterSupport.lastModified(path),
                    cleanWorkingDirectory(meta.workingDirectory()),
                    meta.model(),
                    meta.provider(),
                    meta.thinkingLevel()));
        }

        // Older Codex installations may only have history.jsonl. Preserve those sessions for
        // global listings. They cannot be attributed safely to a project-scoped listing.
        if (workingDirectory == null && Files.isRegularFile(historyFile())) {
            long modified = ChatAdapterSupport.lastModified(historyFile());
            for (Map.Entry<String, HistorySummary> entry : history.entrySet()) {
                if (rolloutSessionIds.contains(entry.getKey())) {
                    continue;
                }
                String title = firstNonBlank(entry.getValue().title(), "(untitled)");
                summaries.putIfAbsent(entry.getKey(), new ChatSessionSummary(
                        entry.getKey(),
                        id(),
                        title,
                        id(),
                        entry.getValue().turnCount(),
                        modified));
            }
        }

        List<ChatSessionSummary> result = new ArrayList<>(summaries.values());
        result.sort(Comparator.comparingLong(ChatSessionSummary::lastModifiedMillis).reversed());
        if (limit >= 0 && result.size() > limit) {
            return new ArrayList<>(result.subList(0, limit));
        }
        return result;
    }

    private Optional<List<ChatSessionSummary>> listIndexedThreads(Path workingDirectory, int limit) {
        if (!ChatAdapterSupport.sqliteAvailable()) {
            return Optional.empty();
        }
        List<Path> databases = stateDatabases();
        if (databases.isEmpty()) {
            return Optional.empty();
        }

        String targetOriginUrl = workingDirectory == null ? null : readGitOriginUrl(workingDirectory);
        Map<String, ChatSessionSummary> merged = new LinkedHashMap<>();
        boolean anyReadable = false;

        for (Path database : databases) {
            try (Connection connection = openStateDatabase(database)) {
                Set<String> cols = readTableColumns(connection, "threads");
                if (!cols.contains("id")) {
                    continue;
                }
                String sql = "SELECT t.id, t.title, t.first_user_message, t.preview, t.cwd, "
                        + "t.source, "
                        + (cols.contains("thread_source") ? "t.thread_source" : "NULL AS thread_source") + ", "
                        + (cols.contains("originator") ? "t.originator" : "NULL AS originator") + ", "
                        + (cols.contains("name") ? "t.name" : "NULL AS name") + ", "
                        + (cols.contains("git_origin_url") ? "t.git_origin_url" : "NULL AS git_origin_url") + ", "
                        + (cols.contains("model") ? "t.model" : "NULL AS model") + ", "
                        + (cols.contains("model_provider") ? "t.model_provider" : "NULL AS model_provider") + ", "
                        + (cols.contains("reasoning_effort") ? "t.reasoning_effort" : "NULL AS reasoning_effort") + ", "
                        + "COALESCE(NULLIF(t.updated_at_ms, 0), t.updated_at * 1000, "
                        + "NULLIF(t.created_at_ms, 0), t.created_at * 1000, 0) AS modified "
                        + "FROM threads t "
                        + "WHERE COALESCE(t.archived, 0) = 0 "
                        + "ORDER BY modified DESC, t.id DESC";
                try (PreparedStatement statement = connection.prepareStatement(sql);
                     ResultSet rows = statement.executeQuery()) {
                    anyReadable = true;
                    int matchedInDb = 0;
                    while (rows.next()) {
                        if (!isInteractive(
                                rows.getString("source"),
                                rows.getString("originator"),
                                rows.getString("thread_source"))) {
                            continue;
                        }
                        String sessionId = rows.getString("id");
                        if (sessionId == null || sessionId.isBlank()) {
                            continue;
                        }
                        String rawCwd = rows.getString("cwd");
                        String gitOriginUrl = rows.getString("git_origin_url");
                        if (workingDirectory != null
                                && !matchesWorkingDirectoryOrWorktree(rawCwd, gitOriginUrl, workingDirectory, targetOriginUrl)) {
                            continue;
                        }
                        String cleanedCwd = cleanWorkingDirectory(rawCwd);
                        String title = nativePickerTitle(
                                firstNonBlank(rows.getString("name"), rows.getString("title")),
                                rows.getString("first_user_message"),
                                rows.getString("preview"));
                        long modified = rows.getLong("modified");
                        String model = trimmed(rows.getString("model"));
                        String provider = trimmed(rows.getString("model_provider"));
                        String effort = trimmed(rows.getString("reasoning_effort"));
                        ChatSessionSummary existing = merged.get(sessionId);
                        if (existing == null || modified > existing.lastModifiedMillis()) {
                            merged.put(sessionId, new ChatSessionSummary(
                                    sessionId,
                                    id(),
                                    title,
                                    id(),
                                    -1,
                                    modified,
                                    cleanedCwd,
                                    model.isEmpty() ? null : model,
                                    provider.isEmpty() ? "openai" : provider,
                                    effort.isEmpty() ? null : effort));
                        }
                        if (limit >= 0 && ++matchedInDb >= limit) {
                            break;
                        }
                    }
                }
            } catch (SQLException | RuntimeException ignore) {
                // Older Codex versions may not have the indexed thread schema. Fall back to rollouts.
            }
        }
        if (!anyReadable) {
            return Optional.empty();
        }
        List<ChatSessionSummary> out = new ArrayList<>(merged.values());
        out.sort(Comparator.comparingLong(ChatSessionSummary::lastModifiedMillis).reversed());
        if (limit >= 0 && out.size() > limit) {
            return Optional.of(new ArrayList<>(out.subList(0, limit)));
        }
        return Optional.of(out);
    }

    private static Set<String> readTableColumns(Connection connection, String table) throws SQLException {
        Set<String> cols = new HashSet<>();
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                String name = rs.getString("name");
                if (name != null) {
                    cols.add(name.toLowerCase(Locale.ROOT));
                }
            }
        }
        return cols;
    }

    private static String cleanWorkingDirectory(String rawCwd) {
        if (rawCwd == null || rawCwd.isBlank()) {
            return rawCwd;
        }
        String stripped = ChatAdapterSupport.stripWindowsExtendedPrefix(rawCwd.trim());
        Path mainRepo = resolveWorktreeMainRepo(stripped);
        return mainRepo != null ? mainRepo.toString() : stripped;
    }

    private static boolean matchesWorkingDirectoryOrWorktree(
            String rawCwd,
            String gitOriginUrl,
            Path workingDirectory,
            String targetOriginUrl) {
        if (workingDirectoryMatches(rawCwd, workingDirectory)) {
            return true;
        }
        if (rawCwd == null || rawCwd.isBlank()) {
            return false;
        }
        String stripped = ChatAdapterSupport.stripWindowsExtendedPrefix(rawCwd.trim());
        // Check symlink / canonical real-path match when both paths exist on disk.
        try {
            Path sessionPath = Path.of(stripped);
            if (Files.isDirectory(sessionPath) && Files.isDirectory(workingDirectory)) {
                if (sessionPath.toRealPath().equals(workingDirectory.toRealPath())) {
                    return true;
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Fall through to worktree matching.
        }
        // Codex Desktop creates local git worktrees under ~/.codex/worktrees/<hash>/<repo>.
        Path mainRepo = resolveWorktreeMainRepo(stripped);
        if (mainRepo != null && ChatAdapterSupport.pathsEqual(mainRepo.toString(), workingDirectory)) {
            return true;
        }
        // If a Codex Desktop worktree was already pruned on disk, fall back to git origin URL match.
        String normCwd = stripped.replace('\\', '/').toLowerCase(Locale.ROOT);
        if (normCwd.contains("/.codex/worktrees/") && targetOriginUrl != null && !targetOriginUrl.isBlank()) {
            String normalizedRowOrigin = normalizeGitUrl(gitOriginUrl);
            if (!normalizedRowOrigin.isEmpty() && normalizedRowOrigin.equals(targetOriginUrl)) {
                return true;
            }
        }
        return false;
    }

    /**
     * If {@code candidateDir} is a git worktree whose {@code .git} file points to
     * {@code <mainRepo>/.git/worktrees/<name>}, returns {@code <mainRepo>}; otherwise {@code null}.
     */
    static Path resolveWorktreeMainRepo(String candidateDir) {
        if (candidateDir == null || candidateDir.isBlank()) {
            return null;
        }
        String norm = candidateDir.replace('\\', '/').toLowerCase(Locale.ROOT);
        if (!norm.contains("/worktrees/")) {
            return null;
        }
        try {
            Path dotGit = Path.of(candidateDir).resolve(".git");
            if (!Files.isRegularFile(dotGit)) {
                return null;
            }
            String content = Files.readString(dotGit, StandardCharsets.UTF_8).trim();
            if (!content.toLowerCase(Locale.ROOT).startsWith("gitdir:")) {
                return null;
            }
            String gitDirRaw = content.substring("gitdir:".length()).trim();
            Path gitDir = Path.of(ChatAdapterSupport.stripWindowsExtendedPrefix(gitDirRaw));
            if (!gitDir.isAbsolute()) {
                gitDir = Path.of(candidateDir).resolve(gitDir).normalize();
            }
            // Expected layout: <mainRepo>/.git/worktrees/<worktreeName>
            Path worktreesDir = gitDir.getParent();
            if (worktreesDir != null && "worktrees".equalsIgnoreCase(
                    worktreesDir.getFileName() == null ? "" : worktreesDir.getFileName().toString())) {
                Path mainGitDir = worktreesDir.getParent();
                if (mainGitDir != null && ".git".equalsIgnoreCase(
                        mainGitDir.getFileName() == null ? "" : mainGitDir.getFileName().toString())) {
                    Path mainRepo = mainGitDir.getParent();
                    if (mainRepo != null) {
                        return mainRepo.toAbsolutePath().normalize();
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Not a readable worktree pointer.
        }
        return null;
    }

    private static String readGitOriginUrl(Path repoDir) {
        try {
            Path config = repoDir.resolve(".git").resolve("config");
            if (!Files.isRegularFile(config)) {
                return null;
            }
            boolean inOrigin = false;
            for (String line : Files.readAllLines(config, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.startsWith("[")) {
                    inOrigin = trimmed.equalsIgnoreCase("[remote \"origin\"]");
                } else if (inOrigin && trimmed.toLowerCase(Locale.ROOT).startsWith("url")) {
                    int eq = trimmed.indexOf('=');
                    if (eq > 0) {
                        String normalized = normalizeGitUrl(trimmed.substring(eq + 1));
                        return normalized.isEmpty() ? null : normalized;
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Optional origin matching.
        }
        return null;
    }

    static String normalizeGitUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.endsWith(".git")) {
            s = s.substring(0, s.length() - 4);
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        // Normalize git@github.com:org/repo -> github.com/org/repo and https://github.com/org/repo -> github.com/org/repo
        if (s.startsWith("https://")) {
            s = s.substring("https://".length());
        } else if (s.startsWith("http://")) {
            s = s.substring("http://".length());
        } else if (s.startsWith("ssh://git@")) {
            s = s.substring("ssh://git@".length());
        } else if (s.startsWith("git@")) {
            s = s.substring("git@".length()).replace(':', '/');
        }
        return s;
    }

    @Override
    public List<ChatTurn> readTurns(String sessionId) throws IOException {
        Optional<List<ChatTurn>> nativeTurns = readAppServerTurns(sessionId);
        if (nativeTurns.isPresent()) {
            return nativeTurns.get();
        }
        Optional<Path> rollout = findRollout(sessionId);
        if (rollout.isPresent()) {
            return parseRollout(rollout.get());
        }
        if (Files.isRegularFile(historyFile())) {
            return readHistoryGrouped(historyFile()).getOrDefault(sessionId, Collections.emptyList());
        }
        return Collections.emptyList();
    }

    @Override
    public Optional<Path> resolveWorkingDirectory(String sessionId) throws IOException {
        if (sessionId != null && !sessionId.isBlank() && ChatAdapterSupport.sqliteAvailable()) {
            for (Path database : stateDatabases()) {
                try (Connection connection = openStateDatabase(database);
                     PreparedStatement statement = connection.prepareStatement(
                             "SELECT cwd FROM threads WHERE id = ? LIMIT 1")) {
                    statement.setString(1, sessionId);
                    try (ResultSet rs = statement.executeQuery()) {
                        if (rs.next()) {
                            String cleaned = cleanWorkingDirectory(rs.getString(1));
                            if (cleaned != null && !cleaned.isBlank()) {
                                return Optional.of(Path.of(cleaned));
                            }
                        }
                    }
                } catch (SQLException | RuntimeException ignored) {
                    // Fall through to rollout scan.
                }
            }
        }
        Optional<Path> rollout = findRollout(sessionId);
        if (rollout.isEmpty()) {
            return Optional.empty();
        }
        String directory = cleanWorkingDirectory(readRolloutMeta(rollout.get()).workingDirectory());
        return directory == null || directory.isBlank()
                ? Optional.empty()
                : Optional.of(Path.of(directory));
    }

    @Override
    public String resolveTitle(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank()) {
            return sessionId;
        }
        if (ChatAdapterSupport.sqliteAvailable()) {
            for (Path database : stateDatabases()) {
                try (Connection connection = openStateDatabase(database);
                     PreparedStatement statement = connection.prepareStatement(
                             "SELECT title, first_user_message, preview FROM threads WHERE id = ? LIMIT 1")) {
                    statement.setString(1, sessionId);
                    try (ResultSet rs = statement.executeQuery()) {
                        if (rs.next()) {
                            String candidate = firstNonBlank(
                                    rs.getString(1),
                                    rs.getString(2),
                                    rs.getString(3));
                            if (candidate != null && !candidate.isBlank() && !"(untitled)".equals(candidate)) {
                                return candidate.trim();
                            }
                        }
                    }
                } catch (SQLException | RuntimeException ignored) {
                    // Fall through to rollout lookup.
                }
            }
        }
        Optional<Path> rollout = findRollout(sessionId);
        if (rollout.isPresent()) {
            String title = readRolloutMeta(rollout.get()).title();
            if (title != null && !title.isBlank() && !"(untitled)".equals(title)) {
                return title.trim();
            }
        }
        return sessionId;
    }

    @Override
    public Optional<SessionFingerprint> sessionFingerprint(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        long maxMtime = 0L;
        StringBuilder token = new StringBuilder();
        Optional<Path> rollout = findRollout(sessionId);
        if (rollout.isPresent() && Files.isRegularFile(rollout.get())) {
            long mtime = Files.getLastModifiedTime(rollout.get()).toMillis();
            long size = Files.size(rollout.get());
            maxMtime = Math.max(maxMtime, mtime);
            token.append("r:").append(mtime).append(':').append(size);
        }
        for (Path db : stateDatabases()) {
            if (Files.isRegularFile(db)) {
                long dbMtime = Files.getLastModifiedTime(db).toMillis();
                long dbSize = Files.size(db);
                token.append("|d:").append(dbMtime).append(':').append(dbSize);
                Path wal = db.resolveSibling(db.getFileName().toString() + "-wal");
                if (Files.isRegularFile(wal)) {
                    long walMtime = Files.getLastModifiedTime(wal).toMillis();
                    long walSize = Files.size(wal);
                    token.append("|w:").append(walMtime).append(':').append(walSize);
                    if (rollout.isEmpty()) {
                        maxMtime = Math.max(maxMtime, walMtime);
                    }
                }
            }
        }
        return token.length() == 0
                ? Optional.empty()
                : Optional.of(new SessionFingerprint(token.toString(), maxMtime));
    }

    @Override
    public Optional<SessionLiveState> sessionLiveState(String sessionId) throws IOException {
        Optional<SessionFingerprint> fp = sessionFingerprint(sessionId);
        if (fp.isEmpty()) {
            return Optional.empty();
        }
        boolean writerLock = hasActiveWriterLock(sessionId);
        Optional<Path> rollout = findRollout(sessionId);
        boolean openTask = rollout.isPresent() && isRolloutTaskInProgress(rollout.get());
        long lastMod = fp.get().lastModifiedMillis();
        boolean recent = lastMod > 0L && (System.currentTimeMillis() - lastMod) < 15_000L;
        boolean active = openTask || (writerLock && recent) || recent;
        String reason = openTask
                ? "Codex working"
                : (active ? "Updating in Codex" : null);
        return Optional.of(new SessionLiveState(fp.get().token(), lastMod, active, reason));
    }

    private boolean hasActiveWriterLock(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        for (Path home : allCodexHomes()) {
            Path locksDir = home.resolve("thread-writer-locks");
            if (!Files.isDirectory(locksDir)) {
                continue;
            }
            try (Stream<Path> files = Files.list(locksDir)) {
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    if (file.getFileName().toString().contains(sessionId)) {
                        return true;
                    }
                }
            } catch (IOException ignored) {
                // Best-effort check.
            }
        }
        return false;
    }

    private static boolean isRolloutTaskInProgress(Path rollout) {
        if (rollout == null || !Files.isRegularFile(rollout)
                || rollout.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zst")) {
            return false;
        }
        try {
            long size = Files.size(rollout);
            long start = Math.max(0L, size - 64 * 1024L);
            boolean taskOpen = false;
            try (InputStream in = Files.newInputStream(rollout)) {
                if (start > 0L) {
                    long skipped = in.skip(start);
                    if (skipped < start) {
                        return false;
                    }
                }
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    if (start > 0L) {
                        reader.readLine(); // discard partial first line
                    }
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (!line.contains("\"event_msg\"")) {
                            continue;
                        }
                        try {
                            JsonNode node = ChatAdapterSupport.MAPPER.readTree(line);
                            if (!"event_msg".equalsIgnoreCase(node.path("type").asText(""))) {
                                continue;
                            }
                            String evType = node.path("payload").path("type").asText("");
                            if ("task_started".equalsIgnoreCase(evType)) {
                                taskOpen = true;
                            } else if ("task_complete".equalsIgnoreCase(evType)
                                    || "turn_aborted".equalsIgnoreCase(evType)) {
                                taskOpen = false;
                            }
                        } catch (Exception ignored) {
                            // Ignore malformed line.
                        }
                    }
                }
            }
            return taskOpen;
        } catch (IOException ignored) {
            return false;
        }
    }

    @Override
    public Optional<SessionMetadata> readMetadata(String sessionId) throws IOException {
        Optional<Path> rollout = findRollout(sessionId);
        if (rollout.isEmpty()) {
            return Optional.empty();
        }
        String model = null;
        String provider = null;
        String thinkingLevel = null;
        String gitBranch = null;
        try (BufferedReader reader = rolloutReader(rollout.get())) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    JsonNode node = ChatAdapterSupport.MAPPER.readTree(line);
                    String type = node.path("type").asText("");
                    JsonNode payload = node.path("payload");
                    if ("session_meta".equalsIgnoreCase(type)) {
                        String p = trimmed(payload.path("model_provider").asText(""));
                        if (!p.isEmpty()) provider = p;
                        String m = trimmed(payload.path("model").asText(""));
                        if (!m.isEmpty()) model = m;
                        String b = trimmed(payload.path("git").path("branch").asText(""));
                        if (!b.isEmpty()) gitBranch = b;
                    } else if ("turn_context".equalsIgnoreCase(type)) {
                        String m = firstNonBlank(
                                payload.path("model").asText(""),
                                payload.path("collaboration_mode").path("settings").path("model").asText(""));
                        if (!m.isBlank()) model = m.trim();
                        String e = firstNonBlank(
                                payload.path("effort").asText(""),
                                payload.path("reasoning_effort").asText(""),
                                payload.path("collaboration_mode").path("settings").path("reasoning_effort").asText(""));
                        if (!e.isBlank()) thinkingLevel = e.trim();
                    } else if ("event_msg".equalsIgnoreCase(type)
                            && "thread_settings_applied".equalsIgnoreCase(payload.path("type").asText(""))) {
                        JsonNode settings = payload.path("thread_settings");
                        String m = firstNonBlank(
                                settings.path("model").asText(""),
                                settings.path("collaboration_mode").path("settings").path("model").asText(""));
                        if (!m.isBlank()) model = m.trim();
                        String p = trimmed(settings.path("model_provider_id").asText(""));
                        if (!p.isEmpty()) provider = p;
                        String e = firstNonBlank(
                                settings.path("reasoning_effort").asText(""),
                                settings.path("effort").asText(""),
                                settings.path("collaboration_mode").path("settings").path("reasoning_effort").asText(""));
                        if (!e.isBlank()) thinkingLevel = e.trim();
                    }
                } catch (Exception ignored) {
                }
            }
        }
        SessionMetadata result = new SessionMetadata(
                model,
                provider != null ? provider : "openai",
                thinkingLevel,
                gitBranch);
        return result.isEmpty() ? Optional.empty() : Optional.of(result);
    }

    @Override
    public List<RichTurn> readRichTurns(String sessionId) throws IOException {
        Optional<Path> rollout = findRollout(sessionId);
        if (rollout.isPresent()) {
            long mtime = ChatAdapterSupport.lastModified(rollout.get());
            boolean recent = mtime > 0L && (System.currentTimeMillis() - mtime) < 15_000L;
            return parseRichRollout(rollout.get(), recent || hasActiveWriterLock(sessionId));
        }
        if (Files.isRegularFile(historyFile())) {
            List<ChatTurn> hist = readHistoryGrouped(historyFile()).getOrDefault(sessionId, Collections.emptyList());
            if (!hist.isEmpty()) {
                List<RichTurn> rich = new ArrayList<>(hist.size());
                for (ChatTurn turn : hist) {
                    rich.add(RichTurn.fromChatTurn(turn));
                }
                return rich;
            }
        }
        return ChatSourceAdapter.super.readRichTurns(sessionId);
    }

    protected static List<RichTurn> parseRichRollout(Path file, boolean activeHint) throws IOException {
        List<RichTurn> out = new ArrayList<>();
        StringBuilder assistantText = new StringBuilder();
        StringBuilder assistantThinking = new StringBuilder();
        Map<String, ToolCallView> assistantTools = new LinkedHashMap<>();
        boolean hasAssistant = false;
        boolean taskOpen = false;
        int anonSeq = 0;

        try (BufferedReader reader = rolloutReader(file)) {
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
                String type = node.path("type").asText("");
                JsonNode payload = node.path("payload");
                if ("event_msg".equalsIgnoreCase(type)) {
                    String evType = payload.path("type").asText("");
                    if ("task_started".equalsIgnoreCase(evType)) {
                        taskOpen = true;
                    } else if ("task_complete".equalsIgnoreCase(evType)
                            || "turn_aborted".equalsIgnoreCase(evType)) {
                        taskOpen = false;
                    } else if ("agent_reasoning".equalsIgnoreCase(evType)
                            || "reasoning_summary_text".equalsIgnoreCase(evType)) {
                        String reason = firstNonBlank(
                                payload.path("text").asText(""),
                                payload.path("delta").asText(""),
                                payload.path("summary").asText(""));
                        if (!reason.isBlank()) {
                            if (!assistantThinking.isEmpty()) assistantThinking.append("\n\n");
                            assistantThinking.append(reason.trim());
                            hasAssistant = true;
                        }
                    } else if ("agent_reasoning_delta".equalsIgnoreCase(evType)
                            || "reasoning_summary_delta".equalsIgnoreCase(evType)) {
                        String delta = firstNonBlank(
                                payload.path("delta").asText(""),
                                payload.path("text").asText(""));
                        if (!delta.isEmpty()) {
                            assistantThinking.append(delta);
                            hasAssistant = true;
                        }
                    } else if ("item_started".equalsIgnoreCase(evType)
                            || "item_completed".equalsIgnoreCase(evType)) {
                        JsonNode item = payload.path("item");
                        if ("reasoning".equalsIgnoreCase(item.path("type").asText(""))) {
                            String summary = extractCodexReasoning(item);
                            if (!summary.isBlank() && !assistantThinking.toString().contains(summary)) {
                                if (!assistantThinking.isEmpty()) assistantThinking.append("\n\n");
                                assistantThinking.append(summary);
                                hasAssistant = true;
                            }
                        }
                    }
                    continue;
                }
                if (!"response_item".equalsIgnoreCase(type)) {
                    continue;
                }
                String payloadType = payload.path("type").asText("");
                if ("reasoning".equalsIgnoreCase(payloadType)) {
                    String summary = extractCodexReasoning(payload);
                    if (!summary.isBlank() && !assistantThinking.toString().contains(summary)) {
                        if (!assistantThinking.isEmpty()) assistantThinking.append("\n\n");
                        assistantThinking.append(summary);
                        hasAssistant = true;
                    }
                    continue;
                }
                if ("function_call".equalsIgnoreCase(payloadType)
                        || "custom_tool_call".equalsIgnoreCase(payloadType)) {
                    String callId = payload.path("call_id").asText(payload.path("id").asText(""));
                    String name = payload.path("name").asText("tool");
                    String rawArgs = payload.has("arguments")
                            ? payload.path("arguments").asText(payload.path("arguments").toString())
                            : payload.path("input").asText(payload.path("input").toString());
                    String key = callId.isBlank() ? ("codex-tool-" + (++anonSeq)) : callId;
                    assistantTools.put(key, ToolCallView.started(
                            key, name, summarizeCodexText(rawArgs, 220), assistantText.length()));
                    hasAssistant = true;
                    continue;
                }
                if ("function_call_output".equalsIgnoreCase(payloadType)
                        || "custom_tool_call_output".equalsIgnoreCase(payloadType)) {
                    String callId = payload.path("call_id").asText("");
                    String output = summarizeCodexText(
                            payload.path("output").asText(payload.path("output").toString()), 360);
                    ToolCallView prev = assistantTools.get(callId);
                    if (prev != null) {
                        boolean err = output.toLowerCase(Locale.ROOT).startsWith("error:");
                        assistantTools.put(callId, ToolCallView.completed(
                                prev.callId(),
                                prev.tool(),
                                prev.input(),
                                !err,
                                prev.textOffset() == null ? 0 : prev.textOffset(),
                                err ? null : output,
                                err ? output : null));
                    }
                    continue;
                }

                String role = ChatAdapterSupport.extractRole(payload);
                String content = ChatAdapterSupport.extractContent(payload);
                if ("user".equalsIgnoreCase(role) && content != null && !content.isBlank()) {
                    if (hasAssistant) {
                        out.add(buildCodexAssistantTurn(assistantText, assistantThinking, assistantTools, false));
                        assistantText.setLength(0);
                        assistantThinking.setLength(0);
                        assistantTools.clear();
                        hasAssistant = false;
                    }
                    out.add(new RichTurn("user", content, null, List.of(), null, false));
                } else if ("assistant".equalsIgnoreCase(role) && content != null && !content.isBlank()) {
                    if (!assistantText.isEmpty()) assistantText.append("\n\n");
                    assistantText.append(content);
                    hasAssistant = true;
                }
            }
        }
        if (hasAssistant) {
            boolean hasOpenTool = assistantTools.values().stream().anyMatch(t -> "started".equals(t.status()));
            out.add(buildCodexAssistantTurn(
                    assistantText, assistantThinking, assistantTools,
                    taskOpen || (hasOpenTool && activeHint)));
        }
        return out;
    }

    private static RichTurn buildCodexAssistantTurn(
            StringBuilder text, StringBuilder thinking, Map<String, ToolCallView> tools, boolean streaming) {
        String think = thinking.toString().trim();
        return new RichTurn(
                "assistant",
                text.toString(),
                think.isEmpty() ? null : think,
                new ArrayList<>(tools.values()),
                null,
                streaming);
    }

    private static String extractCodexReasoning(JsonNode payload) {
        StringBuilder sb = new StringBuilder();
        for (String arrayField : List.of("summary", "content")) {
            JsonNode arr = payload.path(arrayField);
            if (arr.isArray()) {
                for (JsonNode item : arr) {
                    String text = item.isTextual() ? item.asText("") : item.path("text").asText("");
                    if (!text.isBlank()) {
                        if (!sb.isEmpty()) sb.append("\n");
                        sb.append(text.trim());
                    }
                }
            }
        }
        if (sb.isEmpty()) {
            String direct = payload.path("text").asText("");
            if (!direct.isBlank()) {
                sb.append(direct.trim());
            }
        }
        if (sb.isEmpty() && !payload.path("encrypted_content").asText("").isBlank()) {
            return "Extended reasoning (encrypted by provider)";
        }
        return sb.toString();
    }

    private static String summarizeCodexText(String raw, int maxChars) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String clean = raw.replaceAll("\\s+", " ").trim();
        return clean.length() <= maxChars ? clean : clean.substring(0, maxChars - 1).trim() + "…";
    }

    protected Optional<Path> findRollout(String sessionId) throws IOException {
        Optional<Path> indexed = findIndexedRollout(sessionId);
        if (indexed.isPresent()) {
            return indexed;
        }

        Path sessions = sessionsDir();
        if (!Files.isDirectory(sessions)) {
            return Optional.empty();
        }

        List<Path> rollouts = rolloutFilesNewestFirst();
        // Fast pass: check filenames first (list is already newest-first) without opening any rollout file.
        for (Path path : rollouts) {
            String fileName = path.getFileName().toString();
            if (fileName.equals(sessionId)
                    || fileName.equals(sessionId + ".jsonl")
                    || fileName.equals(sessionId + ".jsonl.zst")
                    || sessionId.equals(extractIdFromRollout(fileName))) {
                return Optional.of(path);
            }
        }
        // Fallback pass: cached rollout header sessionId check so repeated misses never re-parse every file.
        for (Path path : rollouts) {
            String headerSessionId = cachedRolloutSessionId(path);
            if (sessionId.equals(headerSessionId)) {
                return Optional.of(path);
            }
        }
        return Optional.empty();
    }

    private String cachedRolloutSessionId(Path path) {
        try {
            long mtime = ChatAdapterSupport.lastModified(path);
            long size = Files.size(path);
            CachedRolloutHeader cached = rolloutSessionIdCache.get(path);
            if (cached != null && cached.mtimeMs() == mtime && cached.sizeBytes() == size) {
                return cached.sessionId();
            }
            String sid = readRolloutMeta(path).sessionId();
            rolloutSessionIdCache.put(path, new CachedRolloutHeader(mtime, size, sid));
            return sid;
        } catch (IOException ignore) {
            return null;
        }
    }

    private Optional<Path> findIndexedRollout(String sessionId) {
        if (sessionId == null || sessionId.isBlank() || !ChatAdapterSupport.sqliteAvailable()) {
            return Optional.empty();
        }
        Optional<Path> database = stateDatabase();
        if (database.isEmpty()) {
            return Optional.empty();
        }
        try (Connection connection = openStateDatabase(database.get());
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT rollout_path FROM threads WHERE id = ? LIMIT 1")) {
            statement.setString(1, sessionId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                String stored = rows.getString(1);
                if (stored == null || stored.isBlank()) {
                    return Optional.empty();
                }
                Path path = Path.of(stored);
                if (!path.isAbsolute()) {
                    path = codexHome().resolve(path).normalize();
                }
                return Files.isRegularFile(path) ? Optional.of(path) : Optional.empty();
            }
        } catch (SQLException | RuntimeException ignore) {
            return Optional.empty();
        }
    }

    protected static String extractIdFromRollout(String fileName) {
        Matcher matcher = ROLLOUT_NAME.matcher(fileName);
        return matcher.matches() ? matcher.group(1) : null;
    }

    protected static List<ChatTurn> parseRollout(Path file) throws IOException {
        List<ChatTurn> out = new ArrayList<>();
        try (BufferedReader reader = rolloutReader(file)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    JsonNode node = ChatAdapterSupport.MAPPER.readTree(line);
                    if (!"response_item".equalsIgnoreCase(node.path("type").asText(""))) {
                        continue;
                    }
                    JsonNode payload = node.path("payload");
                    String role = ChatAdapterSupport.extractRole(payload);
                    String content = ChatAdapterSupport.extractContent(payload);
                    if (("user".equalsIgnoreCase(role) || "assistant".equalsIgnoreCase(role))
                            && content != null && !content.isBlank()) {
                        out.add(new ChatTurn(role, content));
                    }
                } catch (Exception ignore) {
                }
            }
        }
        return out;
    }

    private List<Path> rolloutFilesNewestFirst() throws IOException {
        Path sessions = sessionsDir();
        if (!Files.isDirectory(sessions)) {
            return Collections.emptyList();
        }
        try (Stream<Path> stream = Files.walk(sessions)) {
            return stream.filter(Files::isRegularFile)
                    .filter(CodexAdapter::isRolloutFile)
                    .map(path -> new RolloutFile(
                            path, ChatAdapterSupport.lastModified(path)))
                    .sorted(Comparator.comparingLong(
                            RolloutFile::modifiedMillis).reversed())
                    .map(RolloutFile::path)
                    .toList();
        }
    }

    private static boolean isRolloutFile(Path path) {
        String name = path.getFileName().toString();
        return name.endsWith(".jsonl") || name.endsWith(".jsonl.zst");
    }

    private static RolloutMeta readRolloutMeta(Path file) throws IOException {
        String sessionId = extractIdFromRollout(file.getFileName().toString());
        String source = null;
        String originator = null;
        String threadSource = null;
        String workingDirectory = null;
        String title = null;
        String model = null;
        String provider = null;
        String thinkingLevel = null;
        int turnCount = -1;

        // The session_meta, initial turn_context, and initial prompt are at the beginning of Codex rollouts.
        try (BufferedReader reader = rolloutReader(file)) {
            String line;
            int linesRead = 0;
            while ((line = reader.readLine()) != null && linesRead++ < 200) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    JsonNode node = ChatAdapterSupport.MAPPER.readTree(line);
                    String type = node.path("type").asText("");
                    JsonNode payload = node.path("payload");
                    if ("session_meta".equalsIgnoreCase(type)) {
                        sessionId = firstNonBlank(
                                payload.path("id").asText(null),
                                payload.path("session_id").asText(null),
                                sessionId);
                        source = nodeFingerprint(payload.get("source"));
                        originator = nodeFingerprint(payload.get("originator"));
                        threadSource = nodeFingerprint(payload.get("thread_source"));
                        workingDirectory = payload.path("cwd").asText(null);
                        String p = trimmed(payload.path("model_provider").asText(""));
                        if (!p.isEmpty()) provider = p;
                        String m = trimmed(payload.path("model").asText(""));
                        if (!m.isEmpty()) model = m;
                        if (!isInteractive(source, originator, threadSource)) {
                            return new RolloutMeta(
                                    sessionId, null, workingDirectory, turnCount, false,
                                    model, provider, thinkingLevel);
                        }
                        continue;
                    }
                    if ("turn_context".equalsIgnoreCase(type)) {
                        String m = firstNonBlank(
                                payload.path("model").asText(""),
                                payload.path("collaboration_mode").path("settings").path("model").asText(""));
                        if (!m.isBlank()) model = m.trim();
                        String e = firstNonBlank(
                                payload.path("effort").asText(""),
                                payload.path("reasoning_effort").asText(""),
                                payload.path("collaboration_mode").path("settings").path("reasoning_effort").asText(""));
                        if (!e.isBlank()) thinkingLevel = e.trim();
                        continue;
                    }
                    if ("event_msg".equalsIgnoreCase(type)
                            && "thread_settings_applied".equalsIgnoreCase(payload.path("type").asText(""))) {
                        JsonNode settings = payload.path("thread_settings");
                        String m = trimmed(settings.path("model").asText(""));
                        if (!m.isEmpty()) model = m;
                        String p = trimmed(settings.path("model_provider_id").asText(""));
                        if (!p.isEmpty()) provider = p;
                        String e = trimmed(settings.path("reasoning_effort").asText(""));
                        if (!e.isEmpty()) thinkingLevel = e;
                        continue;
                    }
                    if (!"response_item".equalsIgnoreCase(type)) {
                        continue;
                    }

                    String role = ChatAdapterSupport.extractRole(payload);
                    String content = ChatAdapterSupport.extractContent(payload);
                    if (role == null || content == null || content.isBlank()) {
                        continue;
                    }
                    if (title == null && "user".equalsIgnoreCase(role)) {
                        title = meaningfulTitle(content);
                        if (title != null && sessionId != null && !sessionId.isBlank() && model != null) {
                            break;
                        }
                    }
                } catch (Exception ignore) {
                }
            }
        }

        return new RolloutMeta(
                sessionId,
                title,
                workingDirectory,
                turnCount,
                isInteractive(source, originator, threadSource),
                model,
                provider != null ? provider : "openai",
                thinkingLevel);
    }

    private static boolean isInteractive(
            String source,
            String originator,
            String threadSource) {
        String fingerprint = String.join(" ",
                firstNonBlank(source),
                firstNonBlank(originator),
                firstNonBlank(threadSource)).toLowerCase(Locale.ROOT);
        if (fingerprint.contains("sub_agent")
                || fingerprint.contains("subagent")
                || fingerprint.contains("sub-agent")) {
            return false;
        }

        String sourceKind = normalizeSourceKind(source);
        if (!sourceKind.isEmpty()) {
            if ("cli".equals(sourceKind)
                    || "vscode".equals(sourceKind)
                    || "vs_code".equals(sourceKind)
                    || "desktop".equals(sourceKind)
                    || "codex_desktop".equals(sourceKind)
                    || "codex-desktop".equals(sourceKind)
                    || "codex_app".equals(sourceKind)
                    || "codex-app".equals(sourceKind)
                    || "app".equals(sourceKind)
                    || "gui".equals(sourceKind)
                    || "electron".equals(sourceKind)
                    || "ide".equals(sourceKind)
                    || "web".equals(sourceKind)) {
                return true;
            }
            // Codex Desktop (Electron/macOS/Windows) communicates over codex app-server and
            // may stamp source=app_server while recording an interactive desktop/IDE originator.
            if (("app_server".equals(sourceKind) || "app-server".equals(sourceKind) || "appserver".equals(sourceKind))
                    && isInteractiveDesktopOriginator(originator)) {
                return true;
            }
            return false;
        }

        // Rollouts from older Codex releases may not record SessionSource. Keep those legacy
        // interactive sessions, but still reject known non-picker entry points.
        return !fingerprint.contains("codex_exec")
                && !fingerprint.matches(".*(?:^|[^a-z])exec(?:[^a-z]|$).*")
                && !fingerprint.contains("mcp")
                && (!fingerprint.contains("app_server")
                        && !fingerprint.contains("appserver")
                        && !fingerprint.contains("app-server")
                        || isInteractiveDesktopOriginator(originator));
    }

    private static boolean isInteractiveDesktopOriginator(String originator) {
        if (originator == null || originator.isBlank()) {
            return false;
        }
        String norm = originator.trim().toLowerCase(Locale.ROOT);
        if (norm.contains("exec") || norm.contains("mcp") || norm.contains("subagent") || norm.contains("sub_agent")) {
            return false;
        }
        return norm.contains("desktop")
                || norm.contains("vscode")
                || norm.contains("vs_code")
                || norm.contains("cursor")
                || norm.contains("windsurf")
                || norm.contains("electron")
                || norm.contains("codex_app")
                || norm.contains("codex-app")
                || norm.contains("gui")
                || norm.contains("ide");
    }

    private static String normalizeSourceKind(String source) {
        String value = source == null ? "" : source.trim().toLowerCase(Locale.ROOT);
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1).trim();
        }
        return value;
    }

    private static String nodeFingerprint(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        return node.isTextual() ? node.asText("") : node.toString();
    }

    private static String nativePickerTitle(
            String storedTitle,
            String firstUserMessage,
            String preview) {
        String title = trimmed(storedTitle);
        String firstUser = trimmed(firstUserMessage);
        String pickerPreview = trimmed(preview);
        if (pickerPreview.isEmpty()) {
            pickerPreview = firstUser;
        }

        // Codex exposes a thread name only when the stored title differs from both the first
        // user message and the preview. The picker otherwise displays the preview verbatim.
        if (!title.isEmpty()
                && !title.equals(firstUser)
                && !title.equals(pickerPreview)) {
            return compactPickerText(title);
        }
        return pickerPreview.isEmpty()
                ? "(no message yet)"
                : compactPickerText(pickerPreview);
    }

    private static String trimmed(String value) {
        return value == null ? "" : value.trim();
    }

    private static String compactPickerText(String value) {
        return value.replaceAll("\\s+", " ").trim();
    }

    private static String meaningfulTitle(String content) {
        String candidate = content == null ? "" : content.trim();
        candidate = stripLeadingBlock(candidate, "<environment_context>", "</environment_context>");
        candidate = stripLeadingBlock(candidate, "<permissions instructions>", "</permissions instructions>");
        if (candidate.isBlank()
                || candidate.startsWith("# AGENTS.md instructions")
                || candidate.startsWith("<INSTRUCTIONS>")
                || candidate.startsWith("<collaboration_mode>")) {
            return null;
        }

        return candidate.replaceAll("\\s+", " ").trim();
    }

    private static String stripLeadingBlock(String value, String opening, String closing) {
        String candidate = value;
        while (candidate.startsWith(opening)) {
            int end = candidate.indexOf(closing);
            if (end < 0) {
                return "";
            }
            candidate = candidate.substring(end + closing.length()).trim();
        }
        return candidate;
    }

    private static BufferedReader rolloutReader(Path file) throws IOException {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        InputStream input = Files.newInputStream(file);
        if (name.endsWith(".zst")) {
            input = openZstdStream(input);
        }
        return new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
    }

    private static Connection openStateDatabase(Path database) throws SQLException {
        Connection connection = DriverManager.getConnection(
                "jdbc:sqlite:file:" + database.toAbsolutePath() + "?mode=ro");
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout = 1000");
            statement.execute("PRAGMA query_only = ON");
        } catch (SQLException e) {
            connection.close();
            throw e;
        }
        return connection;
    }

    private static InputStream openZstdStream(InputStream raw) throws IOException {
        try {
            Class<?> type = Class.forName("com.github.luben.zstd.ZstdInputStream");
            return (InputStream) type.getConstructor(InputStream.class).newInstance(raw);
        } catch (Throwable t) {
            try {
                raw.close();
            } catch (IOException ignore) {
            }
            throw new IOException("zstd-jni unavailable; cannot read .zst rollout: " + t.getMessage(), t);
        }
    }

    private static Map<String, HistorySummary> readHistorySummaries(Path file) throws IOException {
        Map<String, HistorySummary> out = new LinkedHashMap<>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    JsonNode node = ChatAdapterSupport.MAPPER.readTree(line);
                    String sessionId = node.path("session_id").asText(null);
                    String text = node.path("text").asText(null);
                    if (sessionId == null || text == null) {
                        continue;
                    }
                    HistorySummary current = out.get(sessionId);
                    String title = current == null ? null : current.title();
                    if (title == null || title.isBlank()) {
                        title = meaningfulTitle(text);
                    }
                    out.put(sessionId, new HistorySummary(
                            title,
                            current == null ? 1 : current.turnCount() + 1));
                } catch (Exception ignore) {
                }
            }
        }
        return out;
    }

    private static Map<String, List<ChatTurn>> readHistoryGrouped(Path file) throws IOException {
        Map<String, List<ChatTurn>> out = new LinkedHashMap<>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    JsonNode node = ChatAdapterSupport.MAPPER.readTree(line);
                    String sessionId = node.path("session_id").asText(null);
                    String text = node.path("text").asText(null);
                    if (sessionId == null || text == null) {
                        continue;
                    }
                    out.computeIfAbsent(sessionId, ignored -> new ArrayList<>())
                            .add(new ChatTurn("user", text));
                } catch (Exception ignore) {
                }
            }
        }
        return out;
    }

    private static boolean workingDirectoryMatches(
            String sessionDirectory,
            Path workingDirectory) {
        return ChatAdapterSupport.pathsEqual(sessionDirectory, workingDirectory);
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    /**
     * Checks only Codex's authoritative native projections. Rollout/history fallback files
     * are intentionally not enough for a native resume because a corrupt state database can
     * leave those files readable while {@code codex resume <id>} still fails.
     */
    public boolean isNativeThreadPresent(String sessionId, Path workingDirectory) {
        // Native resume targets are global by UUID. Do not apply picker CWD filtering, and do
        // not let app-server repair stale rollouts into the state DB while probing presence.
        Optional<List<ChatSessionSummary>> appServer = listAuthoritativeAppServerThreads();
        if (appServer.isPresent()) {
            return appServer.get().stream()
                    .anyMatch(summary -> sessionId.equals(summary.sessionId()));
        }
        Optional<List<ChatSessionSummary>> indexed = listIndexedThreads(null, -1);
        if (indexed.isPresent()) {
            return indexed.get().stream()
                    .anyMatch(summary -> sessionId.equals(summary.sessionId()));
        }

        // Older Codex versions may have no SQLite projection at all. In that case a
        // rollout/history record is the only native identity available. If a state database
        // exists but neither authoritative projection can read it, treat the store as corrupt
        // instead of pretending a readable rollout is resumable.
        if (stateDatabase().isEmpty()) {
            try {
                if (findRollout(sessionId).isPresent()) {
                    return true;
                }
            } catch (IOException ignored) {
            }
            if (Files.isRegularFile(historyFile())) {
                try {
                    return readHistoryGrouped(historyFile()).containsKey(sessionId);
                } catch (IOException ignored) {
                }
            }
        }
        return false;
    }

    /**
     * Recreates a missing native Codex thread through the supported app-server lifecycle.
     * This intentionally avoids writing Codex's private SQLite schema directly. Codex assigns
     * the new native id; callers must persist that replacement id in their own metadata.
     */
    public Optional<String> recreateThread(List<ChatTurn> turns, Path workingDirectory) {
        if (turns == null || turns.isEmpty()) {
            return Optional.empty();
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (ChatTurn turn : turns) {
            if (turn == null || turn.content() == null || turn.content().isBlank()) {
                continue;
            }
            Map<String, Object> content = new LinkedHashMap<>();
            content.put("type", turn.isAssistant() ? "output_text" : "input_text");
            content.put("text", turn.content());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", "message");
            item.put("role", turn.isAssistant() ? "assistant" : "user");
            item.put("content", List.of(content));
            items.add(item);
        }
        if (items.isEmpty()) {
            return Optional.empty();
        }

        try (CodexAppServerSession session = CodexAppServerSession.open()) {
            Map<String, Object> startParams = new LinkedHashMap<>();
            if (workingDirectory != null) {
                startParams.put("cwd", workingDirectory.toAbsolutePath().normalize().toString());
            }
            JsonNode started = session.request("thread/start", startParams);
            String threadId = started.path("thread").path("id").asText(null);
            if (threadId == null || threadId.isBlank()) {
                threadId = started.path("id").asText(null);
            }
            if (!isUuid(threadId)) {
                return Optional.empty();
            }

            Map<String, Object> injectParams = new LinkedHashMap<>();
            injectParams.put("threadId", threadId);
            injectParams.put("items", items);
            session.request("thread/inject_items", injectParams);

            Map<String, Object> readParams = new LinkedHashMap<>();
            readParams.put("threadId", threadId);
            readParams.put("includeTurns", true);
            JsonNode verified = session.request("thread/read", readParams);
            String verifiedId = verified.path("thread").path("id").asText(null);
            return threadId.equals(verifiedId) ? Optional.of(threadId) : Optional.empty();
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    /**
     * Uses Codex's own app-server projection so UUIDs, titles, filtering, ordering, and rollout
     * repair are identical to the native resume picker. Direct SQLite/JSONL parsing remains a
     * compatibility fallback for Codex releases that do not expose app-server.
     */
    protected Optional<List<ChatSessionSummary>> listAppServerThreads(Path workingDirectory) {
        return listAppServerThreads(workingDirectory, false);
    }

    /** State-DB-only global listing for native resume verification; never repairs rollouts. */
    protected Optional<List<ChatSessionSummary>> listAuthoritativeAppServerThreads() {
        return listAppServerThreads(null, true);
    }

    private Optional<List<ChatSessionSummary>> listAppServerThreads(
            Path workingDirectory, boolean stateDbOnly) {
        try (CodexAppServerSession session = CodexAppServerSession.open()) {
            List<ChatSessionSummary> summaries = new ArrayList<>();
            String cursor = null;
            do {
                JsonNode result = session.request(
                        "thread/list", threadListParams(cursor, workingDirectory, stateDbOnly));
                for (JsonNode thread : result.path("data")) {
                    String id = thread.path("id").asText(null);
                    if (!isUuid(id)) {
                        continue;
                    }
                    String title = firstNonBlank(
                            thread.path("name").asText(null),
                            thread.path("preview").asText(null),
                            "(no message yet)");
                    long modified = thread.path("updatedAt").asLong(
                            thread.path("createdAt").asLong(0L)) * 1000L;
                    summaries.add(new ChatSessionSummary(
                            id, id(), compactPickerText(title), id(), -1, modified,
                            thread.path("cwd").asText(null)));
                }
                cursor = result.path("nextCursor").isTextual()
                        ? result.path("nextCursor").asText()
                        : null;
            } while (cursor != null && !cursor.isBlank());
            return Optional.of(summaries);
        } catch (Exception ignore) {
            return Optional.empty();
        }
    }

    protected Optional<List<ChatTurn>> readAppServerTurns(String sessionId) {
        if (!isUuid(sessionId)) {
            return Optional.empty();
        }
        try (CodexAppServerSession session = CodexAppServerSession.open()) {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("threadId", sessionId);
            params.put("includeTurns", true);
            return appServerTurns(session.request("thread/read", params).path("thread"));
        } catch (Exception ignore) {
            return Optional.empty();
        }
    }

    /**
     * The turns in a {@code thread/read} answer, or empty when it holds none: newer Codex pages history out of
     * that answer ({@code "historyMode":"paginated"}, {@code "turns":[]}), and the rollout still has it.
     */
    static Optional<List<ChatTurn>> appServerTurns(JsonNode thread) {
        List<ChatTurn> turns = new ArrayList<>();
        for (JsonNode turn : thread.path("turns")) {
            for (JsonNode item : turn.path("items")) {
                String type = item.path("type").asText("");
                if ("userMessage".equals(type)) {
                    StringBuilder text = new StringBuilder();
                    for (JsonNode input : item.path("content")) {
                        if ("text".equals(input.path("type").asText())
                                && !input.path("text").asText("").isBlank()) {
                            if (!text.isEmpty()) text.append(' ');
                            text.append(input.path("text").asText());
                        }
                    }
                    if (!text.isEmpty()) turns.add(new ChatTurn("user", text.toString()));
                } else if ("agentMessage".equals(type)) {
                    String text = item.path("text").asText("");
                    if (!text.isBlank()) turns.add(new ChatTurn("assistant", text));
                }
            }
        }
        return turns.isEmpty() ? Optional.empty() : Optional.of(turns);
    }

    static Map<String, Object> threadListParams(
            String cursor, Path workingDirectory, boolean stateDbOnly) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("cursor", cursor);
        params.put("limit", 100);
        params.put("sortKey", "updated_at");
        params.put("sourceKinds", List.of("cli", "vscode"));
        params.put("archived", false);
        params.put("useStateDbOnly", stateDbOnly);
        if (workingDirectory != null) {
            params.put("cwd", List.of(workingDirectory.toString()));
        }
        return params;
    }

    private static boolean isUuid(String value) {
        if (value == null || value.isBlank()) return false;
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException ignore) {
            return false;
        }
    }

    private static final class CodexAppServerSession implements AutoCloseable {
        private static final long REQUEST_TIMEOUT_MS = 4_000L;
        private static final long FAILURE_COOLDOWN_MS = 60_000L;
        private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "codex-app-server-watchdog");
            t.setDaemon(true);
            return t;
        });
        private static volatile long cooldownUntilMs = 0L;

        private final Process process;
        private final BufferedWriter writer;
        private final BufferedReader reader;
        private long requestId;

        private CodexAppServerSession(Process process) throws IOException {
            this.process = process;
            this.writer = new BufferedWriter(new OutputStreamWriter(
                    process.getOutputStream(), StandardCharsets.UTF_8));
            this.reader = new BufferedReader(new InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8));
        }

        static CodexAppServerSession open() throws IOException {
            if (System.currentTimeMillis() < cooldownUntilMs) {
                throw new IOException("Codex app-server temporarily backed off after recent timeout/failure");
            }
            String executable = System.getProperty("kompile.codex.executable");
            if (executable == null || executable.isBlank()) {
                executable = System.getenv("CODEX_EXECUTABLE");
            }
            if (executable == null || executable.isBlank()) executable = "codex";
            Process process = new ProcessBuilder(executable, "app-server", "--stdio")
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            CodexAppServerSession session = new CodexAppServerSession(process);
            try {
                Map<String, Object> clientInfo = Map.of(
                        "name", "kompile_cli",
                        "title", "Kompile CLI",
                        "version", "0.1.0");
                session.request("initialize", Map.of("clientInfo", clientInfo));
                session.notify("initialized", Map.of());
                return session;
            } catch (IOException | RuntimeException e) {
                session.close();
                throw e;
            }
        }

        JsonNode request(String method, Map<String, Object> params) throws IOException {
            long id = ++requestId;
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("method", method);
            message.put("id", id);
            message.put("params", params);
            AtomicBoolean timedOut = new AtomicBoolean(false);
            ScheduledFuture<?> killer = WATCHDOG.schedule(() -> {
                timedOut.set(true);
                cooldownUntilMs = System.currentTimeMillis() + FAILURE_COOLDOWN_MS;
                process.destroyForcibly();
            }, REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            try {
                send(message);
                String line;
                while ((line = reader.readLine()) != null) {
                    JsonNode response = ChatAdapterSupport.MAPPER.readTree(line);
                    if (!response.path("id").canConvertToLong()
                            || response.path("id").asLong() != id) {
                        continue;
                    }
                    if (response.hasNonNull("error")) {
                        throw new IOException("Codex app-server error: " + response.path("error"));
                    }
                    return response.path("result");
                }
                if (timedOut.get()) {
                    throw new IOException("Codex app-server timed out after " + REQUEST_TIMEOUT_MS + "ms on " + method);
                }
                throw new IOException("Codex app-server closed before responding to " + method);
            } catch (IOException e) {
                if (timedOut.get()) {
                    throw new IOException("Codex app-server timed out after " + REQUEST_TIMEOUT_MS + "ms on " + method, e);
                }
                throw e;
            } finally {
                killer.cancel(false);
            }
        }

        void notify(String method, Map<String, Object> params) throws IOException {
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("method", method);
            message.put("params", params);
            send(message);
        }

        private void send(Map<String, Object> message) throws IOException {
            writer.write(ChatAdapterSupport.MAPPER.writeValueAsString(message));
            writer.newLine();
            writer.flush();
        }

        @Override
        public void close() {
            try { writer.close(); } catch (IOException ignore) {}
            process.destroy();
            try {
                if (!process.waitFor(250, TimeUnit.MILLISECONDS)) process.destroyForcibly();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
        }
    }

    private record HistorySummary(String title, int turnCount) {
    }

    private record RolloutFile(Path path, long modifiedMillis) {
    }

    private record RolloutMeta(
            String sessionId,
            String title,
            String workingDirectory,
            int turnCount,
            boolean interactive,
            String model,
            String provider,
            String thinkingLevel) {
    }
}

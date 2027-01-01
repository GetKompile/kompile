/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.common.chat.sources.adapters;

import ai.kompile.cli.common.chat.sources.ChatAdapterSupport;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.ExternalVendorPathsStore;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import com.fasterxml.jackson.databind.JsonNode;
import org.sqlite.SQLiteConfig;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.ref.SoftReference;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Reads Antigravity CLI ({@code agy}) session state from
 * {@code ~/.gemini/antigravity-cli}.
 * <p>
 * Layout:
 * <ul>
 *   <li>{@code conversation_summaries.db}: live SQLite catalog with title, preview,
 *       step count, workspace URIs, timestamps, and parent/nesting metadata.</li>
 *   <li>{@code brain/<uuid>/.system_generated/logs/transcript.jsonl}: readable JSONL
 *       transcript with {@code USER_INPUT} and {@code PLANNER_RESPONSE} steps.</li>
 *   <li>{@code cache/conversation_metadata.json} &amp; {@code cache/last_conversations.json}:
 *       legacy/desktop metadata projection kept as a fallback for older sessions.</li>
 * </ul>
 */
public class AgyAdapter implements ChatSourceAdapter {

    public static final String ID = "agy";

    private static final String UNAVAILABLE_TURNS =
            "agy transcript.jsonl not found for this conversation; "
                    + "resume with `agy --conversation <id>`.";

    private static final String USER_REQUEST_OPEN = "<USER_REQUEST>";
    private static final String USER_REQUEST_CLOSE = "</USER_REQUEST>";
    private static final String DESKTOP_STATE_KEY = "jetskiStateSync.agentManagerInitState";
    private static final Pattern BRAIN_URI_UUID = Pattern.compile(
            "/brain/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})/");

    private static final long ACTIVE_TURN_MAX_AGE_MS = 10L * 60_000L;
    private static final int MAX_RICH_TURNS_CACHE_ENTRIES = 16;

    record DesktopCatalogEntry(String id, String title, int stepCount, long updatedAtMillis, String workspacePath) { }

    private record CachedDesktopCatalog(Path dbPath, long mtimeMs, long sizeBytes,
                                        Map<String, DesktopCatalogEntry> entries) { }
    private record CachedRichTurns(long mtimeMs, long sizeBytes, boolean active,
                                   SoftReference<List<RichTurn>> turnsRef) { }
    private volatile CachedDesktopCatalog desktopCatalogCache;
    private final Object richTurnsCacheLock = new Object();
    private final Map<Path, CachedRichTurns> richTurnsCache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Path, CachedRichTurns> eldest) {
            return size() > MAX_RICH_TURNS_CACHE_ENTRIES;
        }
    };

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "Antigravity";
    }

    /** Root of the primary Antigravity state: override, {@code AGY_HOME}, {@code ~/.gemini/antigravity-cli}, or Desktop {@code ~/.gemini/antigravity}. */
    protected Path rootDir() {
        Optional<Path> override = ExternalVendorPathsStore.configuredDataDir(ID);
        if (override.isPresent()) {
            return override.get();
        }
        String env = System.getenv("AGY_HOME");
        if (env == null || env.isBlank()) {
            env = System.getenv("ANTIGRAVITY_HOME");
        }
        if (env != null && !env.isBlank()) {
            return Path.of(env).toAbsolutePath().normalize();
        }
        Path primary = ChatAdapterSupport.userHome().resolve(".gemini").resolve("antigravity-cli");
        if (Files.isDirectory(primary)) {
            return primary;
        }
        Path desktop = ChatAdapterSupport.userHome().resolve(".gemini").resolve("antigravity");
        if (Files.isDirectory(desktop)) {
            return desktop;
        }
        return primary;
    }

    /**
     * All Antigravity state roots to merge (both CLI {@code ~/.gemini/antigravity-cli} and
     * Desktop {@code ~/.gemini/antigravity} when both exist, or both subdirs if the user
     * pointed a custom override at {@code ~/.gemini}). Subclasses overriding {@link #rootDir()}
     * stay isolated to their overridden root.
     */
    protected List<Path> allStateRoots() {
        Path primary = rootDir().toAbsolutePath().normalize();
        List<Path> roots = new ArrayList<>(2);
        // If user pointed at parent ~/.gemini, expand to antigravity-cli and/or antigravity subdirs.
        Path subCli = primary.resolve("antigravity-cli");
        Path subDesktop = primary.resolve("antigravity");
        if (Files.isDirectory(subCli) || Files.isDirectory(subDesktop)) {
            if (Files.isDirectory(subCli)) {
                roots.add(subCli);
            }
            if (Files.isDirectory(subDesktop)) {
                roots.add(subDesktop);
            }
            return roots;
        }
        roots.add(primary);
        // When running with either default root (~/.gemini/antigravity-cli or ~/.gemini/antigravity),
        // merge the sibling root transparently so CLI and Desktop conversations are both discovered.
        Path defaultCli = ChatAdapterSupport.userHome().resolve(".gemini").resolve("antigravity-cli")
                .toAbsolutePath().normalize();
        Path defaultDesktop = ChatAdapterSupport.userHome().resolve(".gemini").resolve("antigravity")
                .toAbsolutePath().normalize();
        if (ChatAdapterSupport.pathsEqual(primary.toString(), defaultCli)) {
            if (Files.isDirectory(defaultDesktop) && !roots.contains(defaultDesktop)) {
                roots.add(defaultDesktop);
            }
        } else if (ChatAdapterSupport.pathsEqual(primary.toString(), defaultDesktop)) {
            if (Files.isDirectory(defaultCli) && !roots.contains(defaultCli)) {
                roots.add(defaultCli);
            }
        }
        return roots;
    }

    /**
     * Resolve the relative {@code --app-data-dir} name (for example {@code antigravity} for
     * Antigravity Desktop or {@code antigravity-cli} for Antigravity CLI) that owns
     * {@code sessionId}. {@code agy acp} refuses {@code session/resume} when launched against a
     * different app data dir than the one that created the conversation.
     */
    public Optional<String> resolveAppDataDir(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        String id = sessionId.trim();
        for (Path root : allStateRoots()) {
            if (stateRootOwnsSession(root, id)) {
                Path name = root.getFileName();
                if (name != null) {
                    String rel = name.toString();
                    if (isSafeAppDataDirName(rel)) {
                        return Optional.of(rel);
                    }
                }
            }
        }
        // Desktop-only sessions recorded in state.vscdb belong to the Desktop "antigravity" app data dir.
        if (readDesktopStateVscdbSummaries().containsKey(id)) {
            return Optional.of("antigravity");
        }
        return Optional.empty();
    }

    private static boolean isSafeAppDataDirName(String name) {
        return name != null && !name.isBlank() && !name.equals(".") && !name.equals("..")
                && name.matches("[A-Za-z0-9._-]+");
    }

    private static boolean stateRootOwnsSession(Path root, String sessionId) {
        if (root == null || !Files.isDirectory(root)) {
            return false;
        }
        if (Files.isDirectory(root.resolve("brain").resolve(sessionId))) {
            return true;
        }
        if (Files.isRegularFile(root.resolve("conversations").resolve(sessionId + ".pb"))
                || Files.isRegularFile(root.resolve("conversations").resolve(sessionId + ".db"))) {
            return true;
        }
        Path db = root.resolve("conversation_summaries.db");
        if (Files.isRegularFile(db)) {
            try (Connection conn = openReadOnlySqlite(db);
                 PreparedStatement ps = conn.prepareStatement(
                         "SELECT 1 FROM conversation_summaries WHERE conversation_id = ? LIMIT 1")) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return true;
                    }
                }
            } catch (Exception ignored) {
                // Fall through to metadata cache checks.
            }
        }
        Path meta = root.resolve("cache").resolve("conversation_metadata.json");
        if (Files.isRegularFile(meta)) {
            try {
                JsonNode node = ChatAdapterSupport.MAPPER.readTree(meta.toFile());
                if (node != null && node.has(sessionId)) {
                    return true;
                }
            } catch (Exception ignored) {
                // Best effort.
            }
        }
        return false;
    }

    protected Path summariesDb() {
        return rootDir().resolve("conversation_summaries.db");
    }

    protected Path brainDir() {
        return rootDir().resolve("brain");
    }

    protected Path metadataCache() {
        return rootDir().resolve("cache").resolve("conversation_metadata.json");
    }

    protected Path lastConversations() {
        return rootDir().resolve("cache").resolve("last_conversations.json");
    }

    /**
     * Antigravity Desktop global VS Code state DB ({@code Antigravity/User/globalStorage/state.vscdb})
     * holding the {@code jetskiStateSync.agentManagerInitState} protobuf with conversation titles,
     * step counts, timestamps, and workspace URIs. Returns empty when {@link #rootDir()} is overridden
     * to a custom test directory unless a subclass explicitly overrides this method.
     */
    protected Optional<Path> desktopStateDb() {
        Path primary = rootDir().toAbsolutePath().normalize();
        Path defaultCli = ChatAdapterSupport.userHome().resolve(".gemini").resolve("antigravity-cli")
                .toAbsolutePath().normalize();
        Path defaultDesktop = ChatAdapterSupport.userHome().resolve(".gemini").resolve("antigravity")
                .toAbsolutePath().normalize();
        Path defaultGemini = ChatAdapterSupport.userHome().resolve(".gemini").toAbsolutePath().normalize();
        if (!ChatAdapterSupport.pathsEqual(primary.toString(), defaultCli)
                && !ChatAdapterSupport.pathsEqual(primary.toString(), defaultDesktop)
                && !ChatAdapterSupport.pathsEqual(primary.toString(), defaultGemini)) {
            return Optional.empty();
        }
        List<Path> candidates = new ArrayList<>(3);
        String explicitUserData = System.getenv("ANTIGRAVITY_USER_DATA_DIR");
        if (explicitUserData != null && !explicitUserData.isBlank()) {
            candidates.add(Path.of(explicitUserData).resolve("User").resolve("globalStorage").resolve("state.vscdb"));
        }
        Path configDir = ChatAdapterSupport.userConfigDir();
        candidates.add(configDir.resolve("Antigravity").resolve("User").resolve("globalStorage").resolve("state.vscdb"));
        candidates.add(configDir.resolve("Antigravity - Insiders").resolve("User").resolve("globalStorage").resolve("state.vscdb"));
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    @Override
    public SourceInfo discover() {
        boolean foundAny = false;
        for (Path root : allStateRoots()) {
            if (Files.isRegularFile(root.resolve("conversation_summaries.db"))
                    || Files.isDirectory(root.resolve("brain"))
                    || Files.isRegularFile(root.resolve("cache").resolve("conversation_metadata.json"))
                    || hasDesktopConversations(root)) {
                foundAny = true;
                break;
            }
        }
        if (!foundAny) {
            return SourceInfo.unavailable(id(), displayName(), rootDir().toString(),
                    "no conversation summaries, brain transcripts, or desktop conversations found (is Antigravity CLI or Desktop installed and used?)");
        }
        return SourceInfo.available(id(), displayName(), rootDir().toString(), fastCountSessions());
    }

    /** Fast session count across CLI + Desktop roots without opening/reading transcript JSONL bodies. */
    private int fastCountSessions() {
        Set<String> ids = new HashSet<>();
        for (Path root : allStateRoots()) {
            Path db = root.resolve("conversation_summaries.db");
            if (Files.isRegularFile(db)) {
                try (Connection conn = openReadOnlySqlite(db);
                     Statement stmt = conn.createStatement();
                     ResultSet rs = stmt.executeQuery(
                             "SELECT conversation_id FROM conversation_summaries "
                                     + "WHERE (parent_conversation_id IS NULL OR parent_conversation_id = '') "
                                     + "AND COALESCE(nesting_depth, 0) = 0")) {
                    while (rs.next()) {
                        String id = rs.getString(1);
                        if (id != null && !id.isBlank()) {
                            ids.add(id);
                        }
                    }
                } catch (Exception ignored) {
                    // Best-effort fast SQLite count.
                }
            }
            Path brain = root.resolve("brain");
            if (Files.isDirectory(brain)) {
                try (Stream<Path> dirs = Files.list(brain)) {
                    dirs.filter(Files::isDirectory).forEach(dir -> {
                        String id = dir.getFileName().toString();
                        if (!ids.contains(id) && Files.isRegularFile(transcriptFile(dir))) {
                            ids.add(id);
                        }
                    });
                } catch (IOException ignored) {
                    // Best effort
                }
            }
            Path convDir = root.resolve("conversations");
            if (Files.isDirectory(convDir)) {
                try (Stream<Path> files = Files.list(convDir)) {
                    files.filter(Files::isRegularFile).forEach(file -> {
                        String name = file.getFileName().toString();
                        String lower = name.toLowerCase(Locale.ROOT);
                        if ((lower.endsWith(".pb") || lower.endsWith(".db")) && name.length() > 3) {
                            ids.add(name.substring(0, name.length() - 3));
                        }
                    });
                } catch (IOException ignored) {
                    // Best effort
                }
            }
        }
        ids.addAll(readDesktopStateVscdbSummaries().keySet());
        return ids.size();
    }

    private static boolean hasDesktopConversations(Path root) {
        Path convDir = root.resolve("conversations");
        if (!Files.isDirectory(convDir)) {
            return false;
        }
        try (Stream<Path> files = Files.list(convDir)) {
            return files.anyMatch(p -> {
                if (!Files.isRegularFile(p)) {
                    return false;
                }
                String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return name.endsWith(".pb") || name.endsWith(".db");
            });
        } catch (IOException ignored) {
            return false;
        }
    }

    @Override
    public List<ChatSessionSummary> list() throws IOException {
        return listInternal(null, -1);
    }

    @Override
    public List<ChatSessionSummary> list(int limit) throws IOException {
        return listInternal(null, limit);
    }

    @Override
    public List<ChatSessionSummary> list(Path workingDirectory) throws IOException {
        return listInternal(workingDirectory == null ? null : workingDirectory.toAbsolutePath().normalize(), -1);
    }

    @Override
    public List<ChatSessionSummary> list(Path workingDirectory, int limit) throws IOException {
        return listInternal(workingDirectory == null ? null : workingDirectory.toAbsolutePath().normalize(), limit);
    }

    @Override
    public boolean isWorkingDirectoryScopeAuthoritative() {
        return true;
    }

    private List<ChatSessionSummary> listInternal(Path workingDirectory, int limit) throws IOException {
        if (limit == 0) {
            return Collections.emptyList();
        }
        Map<String, ChatSessionSummary> merged = new LinkedHashMap<>();
        Set<String> excludedIds = new HashSet<>();
        Map<String, DesktopCatalogEntry> desktopCatalog = readDesktopStateVscdbSummaries();

        for (Path root : allStateRoots()) {
            boolean isDesktopRoot = "antigravity".equalsIgnoreCase(
                    root.getFileName() == null ? "" : root.getFileName().toString());

            // 1. Live SQLite catalog (most complete & freshest metadata, including workspace URIs).
            for (ChatSessionSummary summary : readSummariesDb(root, desktopCatalog, workingDirectory, limit, excludedIds)) {
                merged.putIfAbsent(summary.sessionId(), summary);
            }

            // 2. Legacy metadata cache (fills in older sessions not present in SQLite).
            for (ChatSessionSummary summary : readLegacyMetadataSummaries(root)) {
                if (excludedIds.contains(summary.sessionId())
                        || isInternalKompileAgyWorkspace(summary.workingDirectory())) {
                    continue;
                }
                if (workingDirectory != null && !matchesWorkspace(summary.workingDirectory(), workingDirectory)) {
                    continue;
                }
                merged.putIfAbsent(summary.sessionId(), summary);
            }

            // 3. Brain transcript directories not yet indexed in either catalog.
            Map<String, String> lastBySession = invertLastConversations(root);
            Path brain = root.resolve("brain");
            if (Files.isDirectory(brain)) {
                try (Stream<Path> dirs = Files.list(brain)) {
                    for (Path dir : dirs.filter(Files::isDirectory).toList()) {
                        String id = dir.getFileName().toString();
                        if (merged.containsKey(id) || excludedIds.contains(id)) {
                            continue;
                        }
                        DesktopCatalogEntry desktop = desktopCatalog.get(id);
                        String workspace = firstNonBlankString(
                                desktop == null ? null : desktop.workspacePath(),
                                lastBySession.get(id));
                        if (isInternalKompileAgyWorkspace(workspace)) {
                            continue;
                        }
                        if (workingDirectory != null && !matchesWorkspace(workspace, workingDirectory)) {
                            continue;
                        }
                        Path transcript = transcriptFile(dir);
                        if (!Files.isRegularFile(transcript)) {
                            continue;
                        }
                        long updated = ChatAdapterSupport.lastModified(transcript);
                        if (desktop != null && desktop.updatedAtMillis() > updated) {
                            updated = desktop.updatedAtMillis();
                        }
                        String title = desktop != null ? cleanTitle(desktop.title()) : null;
                        if (title == null) {
                            title = extractTitleFromTranscript(transcript);
                        }
                        if (title == null) {
                            title = extractTitleFromBrainArtifacts(dir);
                        }
                        if (title == null || title.isBlank()) {
                            title = (isDesktopRoot ? "(antigravity desktop) " : "(agy) ") + id;
                        }
                        int steps = desktop != null && desktop.stepCount() > 0 ? desktop.stepCount() : -1;
                        merged.put(id, new ChatSessionSummary(id, id(), title, id(), steps, updated, workspace));
                    }
                } catch (IOException ignored) {
                    // Best-effort supplemental scan.
                }
            }

            // 4. Antigravity Desktop / CLI raw conversation files (conversations/<uuid>.pb|.db) not yet indexed.
            Path convDir = root.resolve("conversations");
            if (Files.isDirectory(convDir)) {
                try (Stream<Path> files = Files.list(convDir)) {
                    for (Path file : files.filter(Files::isRegularFile).toList()) {
                        String fileName = file.getFileName().toString();
                        String lower = fileName.toLowerCase(Locale.ROOT);
                        if (!lower.endsWith(".pb") && !lower.endsWith(".db")) {
                            continue;
                        }
                        String id = fileName.substring(0, fileName.length() - 3);
                        if (id.isBlank() || merged.containsKey(id) || excludedIds.contains(id)) {
                            continue;
                        }
                        DesktopCatalogEntry desktop = desktopCatalog.get(id);
                        String workspace = firstNonBlankString(
                                desktop == null ? null : desktop.workspacePath(),
                                lastBySession.get(id));
                        if (isInternalKompileAgyWorkspace(workspace)) {
                            continue;
                        }
                        if (workingDirectory != null && !matchesWorkspace(workspace, workingDirectory)) {
                            continue;
                        }
                        long updated = ChatAdapterSupport.lastModified(file);
                        if (desktop != null && desktop.updatedAtMillis() > updated) {
                            updated = desktop.updatedAtMillis();
                        }
                        String title = desktop != null ? cleanTitle(desktop.title()) : null;
                        Path brainSessionDir = root.resolve("brain").resolve(id);
                        if (title == null && Files.isDirectory(brainSessionDir)) {
                            Path transcript = transcriptFile(brainSessionDir);
                            if (Files.isRegularFile(transcript)) {
                                title = extractTitleFromTranscript(transcript);
                            }
                            if (title == null) {
                                title = extractTitleFromBrainArtifacts(brainSessionDir);
                            }
                        }
                        if (title == null) {
                            String shortId = id.length() > 8 ? id.substring(0, 8) : id;
                            title = (isDesktopRoot ? "(antigravity desktop) " : "(agy) ") + shortId;
                        }
                        int steps = desktop != null && desktop.stepCount() > 0 ? desktop.stepCount() : -1;
                        merged.put(id, new ChatSessionSummary(id, id(), title, id(), steps, updated, workspace));
                    }
                } catch (IOException ignored) {
                    // Best-effort supplemental scan.
                }
            }
        }

        // 5. Any Desktop trajectory present in Antigravity's state.vscdb catalog not already discovered above.
        for (DesktopCatalogEntry entry : desktopCatalog.values()) {
            if (merged.containsKey(entry.id()) || excludedIds.contains(entry.id())
                    || isInternalKompileAgyWorkspace(entry.workspacePath())) {
                continue;
            }
            if (workingDirectory != null && !matchesWorkspace(entry.workspacePath(), workingDirectory)) {
                continue;
            }
            String title = cleanTitle(entry.title());
            if (title == null && entry.workspacePath() == null) {
                continue;
            }
            if (title == null) {
                String shortId = entry.id().length() > 8 ? entry.id().substring(0, 8) : entry.id();
                title = "(antigravity desktop) " + shortId;
            }
            merged.put(entry.id(), new ChatSessionSummary(
                    entry.id(), id(), title, id(),
                    entry.stepCount() > 0 ? entry.stepCount() : -1,
                    entry.updatedAtMillis(),
                    entry.workspacePath()));
        }

        List<ChatSessionSummary> out = new ArrayList<>(merged.values());
        out.sort((a, b) -> Long.compare(b.lastModifiedMillis(), a.lastModifiedMillis()));
        if (limit >= 0 && out.size() > limit) {
            return new ArrayList<>(out.subList(0, limit));
        }
        return out;
    }

    private static boolean matchesWorkspace(String workspace, Path targetDirectory) {
        if (targetDirectory == null) {
            return true;
        }
        if (workspace == null || workspace.isBlank()) {
            return false;
        }
        if (ChatAdapterSupport.pathsEqual(workspace, targetDirectory)) {
            return true;
        }
        Path parsed = workspaceToPath(workspace);
        return parsed != null && ChatAdapterSupport.pathsEqual(parsed.toString(), targetDirectory);
    }

    @Override
    public List<ChatTurn> readTurns(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank()) {
            return Collections.emptyList();
        }
        Path transcript = findTranscriptFile(sessionId);
        if (transcript == null || !Files.isRegularFile(transcript)) {
            return Collections.emptyList();
        }
        List<ChatTurn> turns = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(transcript, StandardCharsets.UTF_8)) {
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
                String content = node.path("content").asText("");
                if (content.isBlank()) {
                    continue;
                }
                Instant timestamp = parseInstant(node.path("created_at").asText(""));
                if ("USER_INPUT".equals(type)) {
                    String cleaned = unwrapUserRequest(content);
                    if (!cleaned.isBlank()) {
                        turns.add(new ChatTurn("user", cleaned, timestamp));
                    }
                } else if ("PLANNER_RESPONSE".equals(type)) {
                    turns.add(new ChatTurn("assistant", content.trim(), timestamp));
                }
            }
        }
        return turns;
    }

    @Override
    public Optional<SessionMetadata> readMetadata(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        Path transcript = findTranscriptFile(sessionId);
        if (transcript == null || !Files.isRegularFile(transcript)) {
            return Optional.empty();
        }
        String model = null;
        String provider = null;
        String thinkingLevel = null;
        try (BufferedReader reader = Files.newBufferedReader(transcript, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    JsonNode node = ChatAdapterSupport.MAPPER.readTree(line);
                    String m = firstNonBlankText(
                            node.path("model").asText(""),
                            node.path("model_id").asText(""),
                            node.path("modelId").asText(""),
                            node.path("metadata").path("model").asText(""));
                    if (!m.isBlank()) model = m.trim();
                    String p = firstNonBlankText(
                            node.path("provider").asText(""),
                            node.path("metadata").path("provider").asText(""));
                    if (!p.isBlank()) provider = p.trim();
                    String t = firstNonBlankText(
                            node.path("thinking_level").asText(""),
                            node.path("thinkingLevel").asText(""),
                            node.path("effort").asText(""));
                    if (!t.isBlank()) thinkingLevel = t.trim();
                } catch (Exception ignored) {
                }
            }
        }
        SessionMetadata meta = new SessionMetadata(
                model,
                provider != null ? provider : "google",
                thinkingLevel,
                null);
        return meta.isEmpty() ? Optional.empty() : Optional.of(meta);
    }

    @Override
    public List<RichTurn> readRichTurns(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank()) {
            return Collections.emptyList();
        }
        Path transcript = findTranscriptFile(sessionId);
        if (transcript == null || !Files.isRegularFile(transcript)) {
            return Collections.emptyList();
        }
        boolean active = sessionLiveState(sessionId).map(SessionLiveState::active).orElse(false);
        BasicFileAttributes attrs = Files.readAttributes(transcript, BasicFileAttributes.class);
        long mtime = attrs.lastModifiedTime().toMillis();
        long size = attrs.size();
        synchronized (richTurnsCacheLock) {
            CachedRichTurns cached = richTurnsCache.get(transcript);
            if (cached != null && cached.mtimeMs() == mtime && cached.sizeBytes() == size
                    && cached.active() == active) {
                List<RichTurn> cachedTurns = cached.turnsRef().get();
                if (cachedTurns != null) {
                    return cachedTurns;
                }
            }
        }
        List<RichTurn> parsed = Collections.unmodifiableList(parseRichTranscript(transcript, active));
        synchronized (richTurnsCacheLock) {
            richTurnsCache.put(transcript, new CachedRichTurns(mtime, size, active, new SoftReference<>(parsed)));
        }
        return parsed;
    }

    private static List<RichTurn> parseRichTranscript(Path transcript, boolean sessionActive)
            throws IOException {
        List<RichTurn> turns = new ArrayList<>();
        StringBuilder assistantText = new StringBuilder();
        StringBuilder assistantThinking = new StringBuilder();
        List<ToolCallView> assistantTools = new ArrayList<>();
        Map<String, Integer> toolIndexByCallId = new LinkedHashMap<>();
        Instant assistantTimestamp = null;

        try (BufferedReader reader = Files.newBufferedReader(transcript, StandardCharsets.UTF_8)) {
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
                String type = node.path("type").asText("").trim().toUpperCase(Locale.ROOT);
                Instant timestamp = parseInstant(node.path("created_at").asText(""));
                if ("USER_INPUT".equals(type)) {
                    flushRichAssistant(turns, assistantText, assistantThinking, assistantTools,
                            toolIndexByCallId, assistantTimestamp, false);
                    assistantTimestamp = null;
                    String cleaned = unwrapUserRequest(node.path("content").asText(""));
                    if (!cleaned.isBlank()) {
                        turns.add(new RichTurn("user", cleaned, null, List.of(), timestamp, false));
                    }
                    continue;
                }

                if ("THINKING".equals(type) || "THOUGHT".equals(type) || "REASONING".equals(type)) {
                    String thought = firstNonBlankText(
                            node.path("thought").asText(""),
                            node.path("thinking").asText(""),
                            node.path("content").asText(""));
                    if (!thought.isBlank()) {
                        if (assistantThinking.length() > 0) {
                            assistantThinking.append("\n\n");
                        }
                        assistantThinking.append(thought.trim());
                        if (assistantTimestamp == null) {
                            assistantTimestamp = timestamp;
                        }
                    }
                    continue;
                }

                if ("TOOL_CALL".equals(type) || "TOOL_USE".equals(type) || "ACTION".equals(type)) {
                    String toolName = firstNonBlankText(
                            node.path("tool_name").asText(""),
                            node.path("tool").asText(""),
                            node.path("name").asText(""));
                    if (toolName.isBlank()) {
                        toolName = "tool";
                    }
                    String callId = firstNonBlankText(
                            node.path("call_id").asText(""),
                            node.path("tool_call_id").asText(""),
                            node.path("id").asText(""));
                    if (callId.isBlank()) {
                        callId = "agy-tool-" + assistantTools.size();
                    }
                    String input = stringifyInput(extractToolInputNode(node));
                    String inlineResult = firstNonBlankText(
                            stringifyOutput(node.path("result")),
                            stringifyOutput(node.path("output")),
                            stringifyOutput(node.path("content")));
                    String inlineError = stringifyOutput(node.path("error"));
                    boolean done = !inlineResult.isBlank() || !inlineError.isBlank()
                            || "completed".equalsIgnoreCase(node.path("status").asText(""));
                    Boolean ok = done ? inlineError.isBlank() : null;
                    ToolCallDetailView detail = new ToolCallDetailView(
                            ChatSourceAdapter.prettifyToolName(toolName),
                            inlineResult.isBlank() ? null : truncatePreview(inlineResult),
                            inlineError.isBlank() ? null : truncatePreview(inlineError));
                    ToolCallView call = new ToolCallView(
                            callId, toolName, toolName, input,
                            done ? "completed" : "started",
                            ok,
                            assistantText.length(),
                            detail);
                    toolIndexByCallId.put(callId, assistantTools.size());
                    assistantTools.add(call);
                    if (assistantTimestamp == null) {
                        assistantTimestamp = timestamp;
                    }
                    continue;
                }

                if ("TOOL_RESULT".equals(type) || "TOOL_OUTPUT".equals(type)) {
                    String callId = firstNonBlankText(
                            node.path("call_id").asText(""),
                            node.path("tool_call_id").asText(""),
                            node.path("id").asText(""));
                    Integer idx = !callId.isBlank() ? toolIndexByCallId.get(callId) : null;
                    if (idx == null) {
                        for (int i = assistantTools.size() - 1; i >= 0; i--) {
                            if ("started".equals(assistantTools.get(i).status())) {
                                idx = i;
                                break;
                            }
                        }
                    }
                    if (idx != null && idx >= 0 && idx < assistantTools.size()) {
                        ToolCallView existing = assistantTools.get(idx);
                        String output = firstNonBlankText(
                                stringifyOutput(node.path("output")),
                                stringifyOutput(node.path("result")),
                                stringifyOutput(node.path("content")));
                        String error = stringifyOutput(node.path("error"));
                        boolean isError = node.path("is_error").asBoolean(false) || !error.isBlank();
                        ToolCallDetailView detail = new ToolCallDetailView(
                                ChatSourceAdapter.prettifyToolName(existing.toolName()),
                                isError ? null : (output.isBlank() ? null : truncatePreview(output)),
                                isError ? truncatePreview(error.isBlank() ? output : error) : null);
                        assistantTools.set(idx, new ToolCallView(
                                existing.callId(), existing.tool(), existing.toolName(), existing.input(),
                                "completed", !isError, existing.textOffset(), detail));
                    }
                    continue;
                }

                if ("PLANNER_RESPONSE".equals(type)) {
                    String thought = firstNonBlankText(
                            node.path("thought").asText(""),
                            node.path("thinking").asText(""),
                            node.path("reasoning").asText(""),
                            node.path("thought_summary").asText(""),
                            node.path("thinking_summary").asText(""));
                    if (!thought.isBlank()) {
                        if (assistantThinking.length() > 0) {
                            assistantThinking.append("\n\n");
                        }
                        assistantThinking.append(thought.trim());
                    }
                    JsonNode parts = node.path("parts");
                    if (parts.isArray()) {
                        for (JsonNode part : parts) {
                            boolean isThought = part.path("thought").asBoolean(false)
                                    || "thinking".equalsIgnoreCase(part.path("type").asText(""))
                                    || "reasoning".equalsIgnoreCase(part.path("type").asText(""));
                            if (isThought) {
                                String pt = firstNonBlankText(
                                        part.path("text").asText(""),
                                        part.path("thinking").asText(""),
                                        part.path("content").asText(""));
                                if (!pt.isBlank()) {
                                    if (assistantThinking.length() > 0) {
                                        assistantThinking.append("\n\n");
                                    }
                                    assistantThinking.append(pt.trim());
                                }
                            }
                        }
                    }
                    JsonNode toolCalls = node.path("tool_calls");
                    if (toolCalls.isArray()) {
                        for (JsonNode tc : toolCalls) {
                            String toolName = firstNonBlankText(
                                    tc.path("name").asText(""),
                                    tc.path("tool").asText(""),
                                    tc.path("function").path("name").asText(""));
                            if (toolName.isBlank()) {
                                continue;
                            }
                            String callId = firstNonBlankText(
                                    tc.path("id").asText(""),
                                    tc.path("call_id").asText(""));
                            if (callId.isBlank()) {
                                callId = "agy-call-" + assistantTools.size();
                            }
                            String input = stringifyInput(extractToolInputNode(tc));
                            String inlineResult = firstNonBlankText(
                                    stringifyOutput(tc.path("result")),
                                    stringifyOutput(tc.path("output")),
                                    stringifyOutput(tc.path("content")));
                            String inlineError = stringifyOutput(tc.path("error"));
                            boolean done = !inlineResult.isBlank() || !inlineError.isBlank()
                                    || "completed".equalsIgnoreCase(tc.path("status").asText(""));
                            Boolean ok = done ? inlineError.isBlank() : null;
                            ToolCallView view = new ToolCallView(
                                    callId, toolName, toolName, input,
                                    done ? "completed" : "started",
                                    ok, assistantText.length(),
                                    new ToolCallDetailView(
                                            ChatSourceAdapter.prettifyToolName(toolName),
                                            inlineResult.isBlank() ? null : truncatePreview(inlineResult),
                                            inlineError.isBlank() ? null : truncatePreview(inlineError)));
                            toolIndexByCallId.put(callId, assistantTools.size());
                            assistantTools.add(view);
                        }
                    }
                    String content = node.path("content").asText("");
                    if (!content.isBlank()) {
                        if (assistantText.length() > 0) {
                            assistantText.append("\n\n");
                        }
                        assistantText.append(content.trim());
                    }
                    if (assistantTimestamp == null) {
                        assistantTimestamp = timestamp;
                    }
                }
            }
        }

        boolean hasOpenTool = false;
        for (ToolCallView tool : assistantTools) {
            if ("started".equals(tool.status())) {
                hasOpenTool = true;
                break;
            }
        }
        flushRichAssistant(turns, assistantText, assistantThinking, assistantTools,
                toolIndexByCallId, assistantTimestamp, sessionActive || hasOpenTool);
        return turns;
    }

    private static void flushRichAssistant(List<RichTurn> turns,
                                           StringBuilder text,
                                           StringBuilder thinking,
                                           List<ToolCallView> tools,
                                           Map<String, Integer> toolIndexByCallId,
                                           Instant timestamp,
                                           boolean streaming) {
        if (text.length() == 0 && thinking.length() == 0 && tools.isEmpty()) {
            return;
        }
        String contentStr = text.toString().trim();
        String thinkingStr = thinking.length() == 0 ? null : thinking.toString().trim();
        turns.add(new RichTurn(
                "assistant",
                contentStr,
                thinkingStr,
                List.copyOf(tools),
                timestamp,
                streaming));
        text.setLength(0);
        thinking.setLength(0);
        tools.clear();
        toolIndexByCallId.clear();
    }

    private static String firstNonBlankText(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return "";
    }

    private static JsonNode extractToolInputNode(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        for (String key : List.of("args", "arguments", "input", "parameters")) {
            JsonNode candidate = node.path(key);
            if (!candidate.isMissingNode() && !candidate.isNull()) {
                return candidate;
            }
        }
        JsonNode fn = node.path("function");
        if (fn.isObject()) {
            for (String key : List.of("arguments", "args", "parameters")) {
                JsonNode candidate = fn.path(key);
                if (!candidate.isMissingNode() && !candidate.isNull()) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private static String stringifyInput(JsonNode node) {
        return ChatSourceAdapter.formatToolPayload(node, ChatSourceAdapter.MAX_RICH_TOOL_INPUT_CHARS);
    }

    private static String stringifyOutput(JsonNode node) {
        return ChatSourceAdapter.formatToolPayload(node, ChatSourceAdapter.MAX_RICH_TOOL_OUTPUT_CHARS);
    }

    private static String truncatePreview(String text) {
        if (text == null) {
            return null;
        }
        String formatted = ChatSourceAdapter.truncateToolText(text, ChatSourceAdapter.MAX_RICH_TOOL_OUTPUT_CHARS);
        return formatted.isEmpty() ? null : formatted;
    }

    @Override
    public Optional<Path> resolveWorkingDirectory(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }

        for (Path root : allStateRoots()) {
            // 1. Live SQLite catalog.
            Optional<Path> fromDb = resolveWorkingDirectoryFromDb(root, sessionId);
            if (fromDb.isPresent()) {
                return fromDb;
            }

            // 2. Legacy metadata cache.
            Map<String, JsonNode> conversations = readConversationMetadata(root);
            JsonNode entry = conversations.get(sessionId);
            if (entry == null) {
                for (Map.Entry<String, JsonNode> candidate : conversations.entrySet()) {
                    if (candidate.getKey().startsWith(sessionId)
                            || sessionId.startsWith(candidate.getKey())) {
                        entry = candidate.getValue();
                        break;
                    }
                }
            }
            if (entry != null) {
                String workspace = entry.path("summary").path("WorkspaceUri").asText("");
                Path path = workspaceToPath(workspace);
                if (path != null) {
                    return Optional.of(path);
                }
            }

            // 3. Reverse lookup from last_conversations.json.
            String fallback = invertLastConversations(root).get(sessionId);
            if (fallback != null && !fallback.isBlank()) {
                Path path = workspaceToPath(fallback);
                if (path != null) {
                    return Optional.of(path);
                }
            }
        }
        // 4. Antigravity Desktop global state.vscdb catalog (jetskiStateSync.agentManagerInitState).
        Map<String, DesktopCatalogEntry> desktopCatalog = readDesktopStateVscdbSummaries();
        DesktopCatalogEntry exact = desktopCatalog.get(sessionId);
        if (exact == null) {
            for (DesktopCatalogEntry candidate : desktopCatalog.values()) {
                if (candidate.id().startsWith(sessionId) || sessionId.startsWith(candidate.id())) {
                    exact = candidate;
                    break;
                }
            }
        }
        if (exact != null && exact.workspacePath() != null && !exact.workspacePath().isBlank()) {
            Path path = workspaceToPath(exact.workspacePath());
            if (path != null) {
                return Optional.of(path);
            }
        }
        return Optional.empty();
    }

    @Override
    public Optional<SessionFingerprint> sessionFingerprint(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        long maxMtime = 0L;
        StringBuilder token = new StringBuilder();
        Path transcript = findTranscriptFile(sessionId);
        if (transcript != null && Files.isRegularFile(transcript)) {
            long mtime = Files.getLastModifiedTime(transcript).toMillis();
            long size = Files.size(transcript);
            maxMtime = Math.max(maxMtime, mtime);
            token.append("t:").append(mtime).append(':').append(size);
        }
        for (Path root : allStateRoots()) {
            Path pb = root.resolve("conversations").resolve(sessionId + ".pb");
            if (Files.isRegularFile(pb)) {
                long mtime = Files.getLastModifiedTime(pb).toMillis();
                long size = Files.size(pb);
                maxMtime = Math.max(maxMtime, mtime);
                token.append("|p:").append(mtime).append(':').append(size);
            }
        }
        return token.length() == 0
                ? Optional.empty()
                : Optional.of(new SessionFingerprint(token.toString(), maxMtime));
    }

    @Override
    public Optional<SessionLiveState> sessionLiveState(String sessionId) throws IOException {
        Optional<SessionFingerprint> fpOpt = sessionFingerprint(sessionId);
        if (fpOpt.isEmpty()) {
            return Optional.empty();
        }
        SessionFingerprint fp = fpOpt.get();
        long now = System.currentTimeMillis();
        boolean recentEnough = fp.lastModifiedMillis() > 0L
                && (now - fp.lastModifiedMillis()) < ACTIVE_TURN_MAX_AGE_MS;
        Path transcript = recentEnough ? findTranscriptFile(sessionId) : null;
        boolean turnOpen = transcript != null && isTranscriptTurnInProgress(transcript);
        return Optional.of(new SessionLiveState(
                fp.token(),
                fp.lastModifiedMillis(),
                turnOpen,
                turnOpen ? "Antigravity working" : null));
    }

    /**
     * Tail-scans the last 64 KB of an Antigravity JSONL transcript to detect an in-flight step
     * (status RUNNING/IN_PROGRESS/PENDING, or an unanswered tool call awaiting its result).
     */
    private static boolean isTranscriptTurnInProgress(Path transcript) {
        if (transcript == null || !Files.isRegularFile(transcript)) {
            return false;
        }
        try {
            long size = Files.size(transcript);
            if (size <= 0L) {
                return false;
            }
            long start = Math.max(0L, size - 64 * 1024L);
            boolean active = false;
            int openTools = 0;
            try (InputStream in = Files.newInputStream(transcript)) {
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
                        if (line.isBlank()) continue;
                        JsonNode node;
                        try {
                            node = ChatAdapterSupport.MAPPER.readTree(line);
                        } catch (Exception ignored) {
                            continue;
                        }
                        String type = node.path("type").asText("").trim().toUpperCase(Locale.ROOT);
                        String status = node.path("status").asText("").trim().toUpperCase(Locale.ROOT);
                        if ("USER_INPUT".equals(type)) {
                            openTools = 0;
                            active = true;
                        } else if ("TOOL_CALL".equals(type) || "TOOL_USE".equals(type) || "ACTION".equals(type)) {
                            boolean done = !node.path("result").asText("").isBlank()
                                    || !node.path("output").asText("").isBlank()
                                    || !node.path("error").asText("").isBlank()
                                    || "COMPLETED".equals(status) || "DONE".equals(status);
                            if (!done) {
                                openTools++;
                                active = true;
                            }
                        } else if ("TOOL_RESULT".equals(type) || "TOOL_OUTPUT".equals(type)) {
                            if (openTools > 0) openTools--;
                            active = true;
                        } else if ("THINKING".equals(type) || "THOUGHT".equals(type) || "REASONING".equals(type)) {
                            active = true;
                        } else if ("PLANNER_RESPONSE".equals(type)) {
                            JsonNode toolCalls = node.path("tool_calls");
                            int tcCount = toolCalls.isArray() ? toolCalls.size() : 0;
                            if (tcCount > 0) {
                                openTools += tcCount;
                                active = true;
                            } else if ("RUNNING".equals(status) || "IN_PROGRESS".equals(status) || "PENDING".equals(status)) {
                                active = true;
                            } else if (!node.path("content").asText("").isBlank()
                                    && (status.isEmpty() || "DONE".equals(status) || "COMPLETED".equals(status))) {
                                openTools = 0;
                                active = false;
                            }
                        } else if ("RUNNING".equals(status) || "IN_PROGRESS".equals(status) || "PENDING".equals(status)) {
                            active = true;
                        }
                    }
                }
            }
            return active || openTools > 0;
        } catch (IOException ignored) {
            return false;
        }
    }

    // ── SQLite catalog reader ────────────────────────────────────────────

    private List<ChatSessionSummary> readSummariesDb(
            Path root,
            Map<String, DesktopCatalogEntry> desktopCatalog,
            Path workingDirectory,
            int limit,
            Set<String> excludedIds) {
        Path db = root.resolve("conversation_summaries.db");
        if (!Files.isRegularFile(db)) {
            return Collections.emptyList();
        }
        List<ChatSessionSummary> out = new ArrayList<>();
        try (Connection conn = openReadOnlySqlite(db)) {
            boolean hasLastUserInputStepIndex = hasTableColumn(
                    conn, "conversation_summaries", "last_user_input_step_index");
            String sql = "SELECT conversation_id, title, preview, step_count, last_modified_time, "
                    + "workspace_uris, parent_conversation_id, nesting_depth"
                    + (hasLastUserInputStepIndex ? ", last_user_input_step_index" : "")
                    + " FROM conversation_summaries "
                    + "ORDER BY last_modified_time DESC";
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {
                while (rs.next()) {
                    String id = rs.getString("conversation_id");
                    if (id == null || id.isBlank()) {
                        continue;
                    }
                    String parentId = rs.getString("parent_conversation_id");
                    int nestingDepth = rs.getInt("nesting_depth");
                    if ((parentId != null && !parentId.isBlank()) || nestingDepth > 0) {
                        excludedIds.add(id);
                        continue;
                    }
                    int steps = rs.getInt("step_count");
                    boolean materializedOnDisk = hasMaterializedConversation(root, id);
                    if (steps <= 0 && !materializedOnDisk) {
                        excludedIds.add(id);
                        continue;
                    }
                    if (hasLastUserInputStepIndex) {
                        int lastUserInputStepIndex = rs.getInt("last_user_input_step_index");
                        if (!rs.wasNull() && lastUserInputStepIndex < 0 && steps <= 4 && !materializedOnDisk) {
                            excludedIds.add(id);
                            continue;
                        }
                    }
                    String rawTitle = rs.getString("title");
                    String rawPreview = rs.getString("preview");
                    if (isInternalKompileAgyPrompt(rawTitle, rawPreview)) {
                        excludedIds.add(id);
                        continue;
                    }
                    DesktopCatalogEntry desktop = desktopCatalog.get(id);
                    Path workspacePath = primaryWorkspaceFromJsonArray(rs.getString("workspace_uris"));
                    String workspaceText = workspacePath != null
                            ? workspacePath.toString()
                            : (desktop != null ? desktop.workspacePath() : null);
                    if (isInternalKompileAgyWorkspace(workspaceText)) {
                        excludedIds.add(id);
                        continue;
                    }
                    // Filter by workspace BEFORE touching brain/transcript files on disk.
                    if (workingDirectory != null && !matchesWorkspace(workspaceText, workingDirectory)) {
                        continue;
                    }
                    String title = cleanTitle(rawTitle);
                    if (title == null) {
                        title = cleanTitle(rawPreview);
                    }
                    if (title == null && desktop != null) {
                        title = cleanTitle(desktop.title());
                    }
                    if (title == null) {
                        Path brainDir = root.resolve("brain").resolve(id);
                        Path transcript = transcriptFile(brainDir);
                        if (Files.isRegularFile(transcript)) {
                            title = extractTitleFromTranscript(transcript);
                        }
                        if (title == null) {
                            title = extractTitleFromBrainArtifacts(brainDir);
                        }
                    }
                    if (title == null) {
                        title = "(agy) " + id;
                    }
                    long updated = parseTimestampMillis(rs.getString("last_modified_time"));
                    long diskUpdated = conversationModifiedFallback(root, id);
                    if (diskUpdated > updated) {
                        updated = diskUpdated;
                    }
                    out.add(new ChatSessionSummary(id, id(), title, id(), steps > 0 ? steps : -1, updated, workspaceText));
                    if (limit >= 0 && out.size() >= limit) {
                        break;
                    }
                }
            }
        } catch (Exception ignored) {
            return Collections.emptyList();
        }
        return out;
    }

    private static boolean hasTableColumn(Connection conn, String table, String column) {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    return true;
                }
            }
        } catch (Exception ignored) {
            return false;
        }
        return false;
    }

    private static boolean isInternalKompileAgyWorkspace(String workspaceText) {
        if (workspaceText == null || workspaceText.isBlank()) {
            return false;
        }
        String normalized = workspaceText.replace('\\', '/').toLowerCase(Locale.ROOT);
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized.endsWith("/.kompile/run/agy-probe")
                || normalized.endsWith("/.kompile/run/agy-utility");
    }

    private static boolean isInternalKompileAgyPrompt(String rawTitle, String rawPreview) {
        return startsWithInternalPromptMarker(rawTitle) || startsWithInternalPromptMarker(rawPreview);
    }

    private static boolean startsWithInternalPromptMarker(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String trimmed = raw.trim();
        return trimmed.startsWith("[ENFORCER RULES]")
                || trimmed.startsWith("[DEFAULT TASK BOOKKEEPING]");
    }

    @Override
    public String resolveTitle(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank()) {
            return sessionId;
        }
        String trimmed = sessionId.trim();
        for (Path root : allStateRoots()) {
            String fromDb = resolveTitleFromDb(root, trimmed);
            if (fromDb != null) {
                return fromDb;
            }
            Path brainDir = root.resolve("brain").resolve(trimmed);
            if (Files.isDirectory(brainDir)) {
                Path transcript = transcriptFile(brainDir);
                if (Files.isRegularFile(transcript)) {
                    String fromTranscript = extractTitleFromTranscript(transcript);
                    if (fromTranscript != null) {
                        return fromTranscript;
                    }
                }
                String fromArtifact = extractTitleFromBrainArtifacts(brainDir);
                if (fromArtifact != null) {
                    return fromArtifact;
                }
            }
        }
        DesktopCatalogEntry desktop = readDesktopStateVscdbSummaries().get(trimmed);
        if (desktop != null) {
            String fromDesktop = cleanTitle(desktop.title());
            if (fromDesktop != null) {
                return fromDesktop;
            }
        }
        return sessionId;
    }

    private static boolean hasMaterializedConversation(Path root, String id) {
        if (root == null || id == null || id.isBlank()) {
            return false;
        }
        Path convDir = root.resolve("conversations");
        for (String ext : List.of(".db", ".pb")) {
            Path conv = convDir.resolve(id + ext);
            try {
                if (Files.isRegularFile(conv) && Files.size(conv) > 0L) {
                    return true;
                }
            } catch (IOException ignored) {
                // Best effort.
            }
        }
        Path brainDir = root.resolve("brain").resolve(id);
        return Files.isRegularFile(transcriptFile(brainDir));
    }

    private String resolveTitleFromDb(Path root, String sessionId) {
        Path db = root.resolve("conversation_summaries.db");
        if (!Files.isRegularFile(db)) {
            return null;
        }
        try (Connection conn = openReadOnlySqlite(db);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT title, preview FROM conversation_summaries "
                             + "WHERE conversation_id = ? OR conversation_id LIKE ? "
                             + "ORDER BY CASE WHEN conversation_id = ? THEN 0 ELSE 1 END, last_modified_time DESC "
                             + "LIMIT 1")) {
            ps.setString(1, sessionId);
            ps.setString(2, sessionId + "%");
            ps.setString(3, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String title = cleanTitle(rs.getString("title"));
                    if (title != null) {
                        return title;
                    }
                    return cleanTitle(rs.getString("preview"));
                }
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    private Optional<Path> resolveWorkingDirectoryFromDb(Path root, String sessionId) {
        Path db = root.resolve("conversation_summaries.db");
        if (!Files.isRegularFile(db)) {
            return Optional.empty();
        }
        try (Connection conn = openReadOnlySqlite(db);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT workspace_uris FROM conversation_summaries "
                             + "WHERE conversation_id = ? OR conversation_id LIKE ? "
                             + "ORDER BY CASE WHEN conversation_id = ? THEN 0 ELSE 1 END, last_modified_time DESC "
                             + "LIMIT 1")) {
            ps.setString(1, sessionId);
            ps.setString(2, sessionId + "%");
            ps.setString(3, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    Path path = primaryWorkspaceFromJsonArray(rs.getString("workspace_uris"));
                    if (path != null) {
                        return Optional.of(path);
                    }
                }
            }
        } catch (Exception ignored) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    private static Connection openReadOnlySqlite(Path db) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        config.setBusyTimeout(2000);
        return DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath(), config.toProperties());
    }

    // ── Brain transcript helpers ─────────────────────────────────────────

    private static Path transcriptFile(Path brainSessionDir) {
        Path logsDir = brainSessionDir.resolve(".system_generated").resolve("logs");
        Path primary = logsDir.resolve("transcript.jsonl");
        Path full = logsDir.resolve("transcript_full.jsonl");
        boolean hasPrimary = Files.isRegularFile(primary);
        boolean hasFull = Files.isRegularFile(full);
        if (hasPrimary && hasFull) {
            try {
                long primaryMtime = Files.getLastModifiedTime(primary).toMillis();
                long fullMtime = Files.getLastModifiedTime(full).toMillis();
                if (fullMtime != primaryMtime) {
                    return fullMtime > primaryMtime ? full : primary;
                }
                return Files.size(full) >= Files.size(primary) ? full : primary;
            } catch (IOException ignored) {
                return full;
            }
        }
        if (hasFull) {
            return full;
        }
        return primary;
    }

    private Path findTranscriptFile(String sessionId) {
        for (Path root : allStateRoots()) {
            Path brain = root.resolve("brain");
            if (!Files.isDirectory(brain)) {
                continue;
            }
            Path exact = transcriptFile(brain.resolve(sessionId));
            if (Files.isRegularFile(exact)) {
                return exact;
            }
            try (Stream<Path> dirs = Files.list(brain)) {
                for (Path dir : dirs.filter(Files::isDirectory).toList()) {
                    String name = dir.getFileName().toString();
                    if (name.startsWith(sessionId) || sessionId.startsWith(name)) {
                        Path candidate = transcriptFile(dir);
                        if (Files.isRegularFile(candidate)) {
                            return candidate;
                        }
                    }
                }
            } catch (IOException ignored) {
                // Best effort across roots.
            }
        }
        return null;
    }

    private static String extractTitleFromTranscript(Path transcript) {
        try (BufferedReader reader = Files.newBufferedReader(transcript, StandardCharsets.UTF_8)) {
            String line;
            int scanned = 0;
            while ((line = reader.readLine()) != null && scanned++ < 25) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode node = ChatAdapterSupport.MAPPER.readTree(line);
                if ("USER_INPUT".equals(node.path("type").asText(""))) {
                    String cleaned = unwrapUserRequest(node.path("content").asText(""));
                    String title = cleanTitle(cleaned);
                    if (title != null) {
                        return title;
                    }
                }
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    static String unwrapUserRequest(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String text = raw.trim();
        int open = text.indexOf(USER_REQUEST_OPEN);
        int close = text.lastIndexOf(USER_REQUEST_CLOSE);
        if (open >= 0 && close > open) {
            text = text.substring(open + USER_REQUEST_OPEN.length(), close).trim();
        }
        text = stripXmlBlock(text, "<memory_context>", "</memory_context>");
        text = stripXmlBlock(text, "<kompile_reminders>", "</kompile_reminders>");
        return text.trim();
    }

    private static String stripXmlBlock(String text, String openTag, String closeTag) {
        String current = text;
        while (true) {
            int start = current.indexOf(openTag);
            if (start < 0) {
                return current;
            }
            int end = current.indexOf(closeTag, start + openTag.length());
            if (end < 0) {
                return current;
            }
            current = (current.substring(0, start) + "\n" + current.substring(end + closeTag.length())).trim();
        }
    }

    // ── Legacy cache readers ─────────────────────────────────────────────

    private List<ChatSessionSummary> readLegacyMetadataSummaries(Path root) {
        Map<String, JsonNode> conversations = readConversationMetadata(root);
        List<ChatSessionSummary> out = new ArrayList<>();
        for (Map.Entry<String, JsonNode> entry : conversations.entrySet()) {
            String id = entry.getKey();
            JsonNode summary = entry.getValue().path("summary");
            String workspace = summary.path("WorkspaceUri").asText("");
            Path workspacePath = workspaceToPath(workspace);
            String workspacePathText = workspacePath == null ? null : workspacePath.toString();
            String title = firstText(summary, "Title", "Preview");
            if (title == null || title.isBlank()) {
                title = "(agy) " + id;
            }
            int steps = entry.getValue().path("stepCount").asInt(
                    summary.path("StepCount").asInt(0));
            long updated = updatedAtMillis(entry.getValue(), summary);
            if (updated == 0L) {
                updated = conversationModifiedFallback(root, id);
            }
            out.add(new ChatSessionSummary(id, id(), title, id(), steps, updated, workspacePathText));
        }
        return out;
    }

    private Map<String, JsonNode> readConversationMetadata(Path root) {
        Path metadata = root.resolve("cache").resolve("conversation_metadata.json");
        if (!Files.isRegularFile(metadata)) {
            return Collections.emptyMap();
        }
        try {
            JsonNode rootNode = ChatAdapterSupport.MAPPER.readTree(metadata.toFile());
            JsonNode conversations = rootNode.path("conversations");
            if (!conversations.isObject()) {
                return Collections.emptyMap();
            }
            Map<String, JsonNode> out = new LinkedHashMap<>();
            conversations.fields().forEachRemaining(field -> out.put(field.getKey(), field.getValue()));
            return out;
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    private Map<String, String> readLastConversations(Path root) {
        Path last = root.resolve("cache").resolve("last_conversations.json");
        if (!Files.isRegularFile(last)) {
            return Collections.emptyMap();
        }
        try {
            JsonNode rootNode = ChatAdapterSupport.MAPPER.readTree(last.toFile());
            Map<String, String> out = new LinkedHashMap<>();
            rootNode.fields().forEachRemaining(field -> out.put(field.getKey(), field.getValue().asText()));
            return out;
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    private Map<String, String> invertLastConversations(Path root) {
        Map<String, String> inverted = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : readLastConversations(root).entrySet()) {
            if (entry.getValue() != null && !entry.getValue().isBlank()) {
                inverted.putIfAbsent(entry.getValue(), entry.getKey());
            }
        }
        return inverted;
    }

    // ── Parsing helpers ──────────────────────────────────────────────────

    static Path primaryWorkspaceFromJsonArray(String workspaceUrisJson) {
        if (workspaceUrisJson == null || workspaceUrisJson.isBlank()) {
            return null;
        }
        try {
            JsonNode node = ChatAdapterSupport.MAPPER.readTree(workspaceUrisJson);
            if (node.isArray()) {
                Path fallback = null;
                for (JsonNode item : node) {
                    Path candidate = workspaceToPath(item.asText(""));
                    if (candidate == null) {
                        continue;
                    }
                    if (fallback == null) {
                        fallback = candidate;
                    }
                    if (!isKompileGuardDir(candidate)) {
                        return candidate;
                    }
                }
                return fallback;
            }
        } catch (Exception ignored) {
            // Fall through to single-URI parsing.
        }
        return workspaceToPath(workspaceUrisJson);
    }

    private static boolean isKompileGuardDir(Path path) {
        String normalized = path.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        return normalized.contains("/.kompile/guards/") || normalized.endsWith("/guards/agy-native-tools");
    }

    /** {@code file:///home/user/project} → {@code /home/user/project}; null when not a file URI or path. */
    private static Path workspaceToPath(String workspaceUri) {
        return ChatAdapterSupport.fileUriToPath(workspaceUri);
    }

    private static String firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            String value = cleanTitle(node.path(field).asText(""));
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String cleanTitle(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        int newline = trimmed.indexOf('\n');
        if (newline >= 0) {
            trimmed = trimmed.substring(0, newline).trim();
        }
        if (trimmed.isEmpty()
                || trimmed.startsWith("<memory_context>")
                || trimmed.startsWith("<USER_REQUEST>")
                || trimmed.startsWith("<kompile_reminders>")
                || trimmed.startsWith("[DEFAULT TASK BOOKKEEPING]")
                || trimmed.startsWith("[ENFORCER RULES]")) {
            return null;
        }
        return trimmed;
    }

    private static String firstNonBlankString(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    /**
     * Best-effort fallback title for Antigravity Desktop conversations whose metadata is not in
     * SQLite: reads the first markdown heading from {@code task.md}, {@code implementation_plan.md},
     * or {@code walkthrough.md}.
     */
    private static String extractTitleFromBrainArtifacts(Path brainSessionDir) {
        if (brainSessionDir == null || !Files.isDirectory(brainSessionDir)) {
            return null;
        }
        for (String name : List.of("task.md", "implementation_plan.md", "walkthrough.md")) {
            Path doc = brainSessionDir.resolve(name);
            if (!Files.isRegularFile(doc)) {
                continue;
            }
            try (BufferedReader reader = Files.newBufferedReader(doc, StandardCharsets.UTF_8)) {
                String line;
                int lines = 0;
                while ((line = reader.readLine()) != null && lines++ < 6) {
                    String trimmed = line.trim();
                    if (trimmed.startsWith("#")) {
                        String heading = trimmed.replaceFirst("^#+\\s*", "").trim();
                        String cleaned = cleanTitle(heading);
                        if (cleaned != null) {
                            return cleaned;
                        }
                    }
                }
            } catch (IOException ignored) {
                // Best-effort heading scan.
            }
        }
        return null;
    }

    // ── Antigravity Desktop state.vscdb protobuf catalog reader ──────────

    private Map<String, DesktopCatalogEntry> readDesktopStateVscdbSummaries() {
        Optional<Path> dbOpt = desktopStateDb();
        if (dbOpt.isEmpty() || !ChatAdapterSupport.sqliteAvailable()) {
            return Collections.emptyMap();
        }
        Path db = dbOpt.get();
        long mtime = ChatAdapterSupport.lastModified(db);
        long size = -1L;
        try {
            size = Files.size(db);
        } catch (IOException ignored) {
        }
        CachedDesktopCatalog cached = desktopCatalogCache;
        if (cached != null && cached.dbPath().equals(db)
                && cached.mtimeMs() == mtime && cached.sizeBytes() == size) {
            return cached.entries();
        }
        try (Connection conn = openReadOnlySqlite(db);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT value FROM ItemTable WHERE key = ? LIMIT 1")) {
            ps.setString(1, DESKTOP_STATE_KEY);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    desktopCatalogCache = new CachedDesktopCatalog(db, mtime, size, Collections.emptyMap());
                    return Collections.emptyMap();
                }
                String encoded = rs.getString(1);
                if (encoded == null || encoded.isBlank()) {
                    desktopCatalogCache = new CachedDesktopCatalog(db, mtime, size, Collections.emptyMap());
                    return Collections.emptyMap();
                }
                byte[] decoded = Base64.getDecoder().decode(encoded.trim());
                Map<String, DesktopCatalogEntry> parsed = Collections.unmodifiableMap(parseAgentManagerInitState(decoded));
                desktopCatalogCache = new CachedDesktopCatalog(db, mtime, size, parsed);
                return parsed;
            }
        } catch (Exception ignored) {
            return Collections.emptyMap();
        }
    }

    /**
     * Zero-dependency protobuf wire decoder for Antigravity Desktop's
     * {@code jetskiStateSync.agentManagerInitState} blob. Extracts trajectory summaries from
     * field 1 (id, title, stepCount, updated timestamp, workspace URIs) and artifact summary
     * fallback titles from field 16 (brain artifact URI + summary sentence).
     */
    static Map<String, DesktopCatalogEntry> parseAgentManagerInitState(byte[] data) {
        if (data == null || data.length == 0) {
            return Collections.emptyMap();
        }
        Map<String, DesktopCatalogEntry> out = new LinkedHashMap<>();
        Map<String, String> artifactFallbackTitles = new LinkedHashMap<>();
        int pos = 0;
        while (pos < data.length) {
            long[] tag = readVarint(data, pos);
            if (tag == null) break;
            int field = (int) (tag[0] >>> 3);
            int wire = (int) (tag[0] & 0x7);
            pos = (int) tag[1];
            if (wire == 2) {
                long[] len = readVarint(data, pos);
                if (len == null) break;
                int start = (int) len[1];
                int end = start + (int) len[0];
                if (end < start || end > data.length) break;
                if (field == 1) {
                    parseTrajectoryContainer(data, start, end, out);
                } else if (field == 16) {
                    parseArtifactFallbackEntry(data, start, end, artifactFallbackTitles);
                }
                pos = end;
            } else {
                pos = skipWireField(data, pos, wire);
                if (pos < 0) break;
            }
        }
        for (Map.Entry<String, String> fallback : artifactFallbackTitles.entrySet()) {
            out.putIfAbsent(fallback.getKey(), new DesktopCatalogEntry(
                    fallback.getKey(), fallback.getValue(), -1, 0L, null));
        }
        return out;
    }

    private static void parseTrajectoryContainer(
            byte[] data, int start, int end, Map<String, DesktopCatalogEntry> out) {
        int pos = start;
        while (pos < end) {
            long[] tag = readVarint(data, pos);
            if (tag == null) break;
            int field = (int) (tag[0] >>> 3);
            int wire = (int) (tag[0] & 0x7);
            pos = (int) tag[1];
            if (wire == 2) {
                long[] len = readVarint(data, pos);
                if (len == null) break;
                int s = (int) len[1];
                int e = s + (int) len[0];
                if (e < s || e > end) break;
                if (field == 1) {
                    DesktopCatalogEntry entry = parseTrajectoryEntry(data, s, e);
                    if (entry != null && !entry.id().isBlank()) {
                        out.putIfAbsent(entry.id(), entry);
                    }
                }
                pos = e;
            } else {
                pos = skipWireField(data, pos, wire);
                if (pos < 0) break;
            }
        }
    }

    private static DesktopCatalogEntry parseTrajectoryEntry(byte[] data, int start, int end) {
        String id = null;
        String title = null;
        int steps = -1;
        long updatedMs = 0L;
        String workspacePath = null;
        int pos = start;
        while (pos < end) {
            long[] tag = readVarint(data, pos);
            if (tag == null) break;
            int field = (int) (tag[0] >>> 3);
            int wire = (int) (tag[0] & 0x7);
            pos = (int) tag[1];
            if (wire == 2) {
                long[] len = readVarint(data, pos);
                if (len == null) break;
                int s = (int) len[1];
                int e = s + (int) len[0];
                if (e < s || e > end) break;
                if (field == 1) {
                    id = new String(data, s, e - s, StandardCharsets.UTF_8).trim();
                } else if (field == 2) {
                    // Metadata submessage: 1=title, 2=stepCount, 3=updatedTs, 7=createdTs, 9=workspace
                    int mp = s;
                    while (mp < e) {
                        long[] mtag = readVarint(data, mp);
                        if (mtag == null) break;
                        int mfield = (int) (mtag[0] >>> 3);
                        int mwire = (int) (mtag[0] & 0x7);
                        mp = (int) mtag[1];
                        if (mwire == 0) {
                            long[] val = readVarint(data, mp);
                            if (val == null) break;
                            if (mfield == 2) {
                                steps = (int) val[0];
                            }
                            mp = (int) val[1];
                        } else if (mwire == 2) {
                            long[] mlen = readVarint(data, mp);
                            if (mlen == null) break;
                            int ms = (int) mlen[1];
                            int me = ms + (int) mlen[0];
                            if (me < ms || me > e) break;
                            if (mfield == 1 && title == null) {
                                title = cleanTitle(new String(data, ms, me - ms, StandardCharsets.UTF_8));
                            } else if ((mfield == 3 || mfield == 7) && updatedMs == 0L) {
                                long ts = parseProtobufTimestampMillis(data, ms, me);
                                if (ts > 0L) {
                                    updatedMs = ts;
                                }
                            } else if (mfield == 9) {
                                Path ws = parseProtobufWorkspace(data, ms, me);
                                if (ws != null && (workspacePath == null || !isKompileGuardDir(ws))) {
                                    workspacePath = ws.toString();
                                }
                            }
                            mp = me;
                        } else {
                            mp = skipWireField(data, mp, mwire);
                            if (mp < 0) break;
                        }
                    }
                }
                pos = e;
            } else {
                pos = skipWireField(data, pos, wire);
                if (pos < 0) break;
            }
        }
        return id == null || id.isBlank() ? null : new DesktopCatalogEntry(id, title, steps, updatedMs, workspacePath);
    }

    private static void parseArtifactFallbackEntry(
            byte[] data, int start, int end, Map<String, String> fallbackTitles) {
        String uri = null;
        String summary = null;
        int pos = start;
        while (pos < end) {
            long[] tag = readVarint(data, pos);
            if (tag == null) break;
            int field = (int) (tag[0] >>> 3);
            int wire = (int) (tag[0] & 0x7);
            pos = (int) tag[1];
            if (wire == 2) {
                long[] len = readVarint(data, pos);
                if (len == null) break;
                int s = (int) len[1];
                int e = s + (int) len[0];
                if (e < s || e > end) break;
                if (field == 1) {
                    uri = new String(data, s, e - s, StandardCharsets.UTF_8);
                } else if (field == 2) {
                    int sp = s;
                    while (sp < e) {
                        long[] stag = readVarint(data, sp);
                        if (stag == null) break;
                        int sfield = (int) (stag[0] >>> 3);
                        int swire = (int) (stag[0] & 0x7);
                        sp = (int) stag[1];
                        if (swire == 2) {
                            long[] slen = readVarint(data, sp);
                            if (slen == null) break;
                            int ss = (int) slen[1];
                            int se = ss + (int) slen[0];
                            if (se < ss || se > e) break;
                            if (sfield == 2) {
                                summary = new String(data, ss, se - ss, StandardCharsets.UTF_8);
                            }
                            sp = se;
                        } else {
                            sp = skipWireField(data, sp, swire);
                            if (sp < 0) break;
                        }
                    }
                }
                pos = e;
            } else {
                pos = skipWireField(data, pos, wire);
                if (pos < 0) break;
            }
        }
        if (uri != null && summary != null && !summary.isBlank()) {
            Matcher matcher = BRAIN_URI_UUID.matcher(uri);
            if (matcher.find()) {
                String uuid = matcher.group(1);
                String firstSentence = summary.trim();
                int dot = firstSentence.indexOf(". ");
                if (dot > 8 && dot < 100) {
                    firstSentence = firstSentence.substring(0, dot);
                } else if (firstSentence.length() > 96) {
                    firstSentence = firstSentence.substring(0, 96).trim() + "…";
                }
                String cleaned = cleanTitle(firstSentence);
                if (cleaned != null) {
                    fallbackTitles.putIfAbsent(uuid, cleaned);
                }
            }
        }
    }

    private static long parseProtobufTimestampMillis(byte[] data, int start, int end) {
        int pos = start;
        while (pos < end) {
            long[] tag = readVarint(data, pos);
            if (tag == null) break;
            int field = (int) (tag[0] >>> 3);
            int wire = (int) (tag[0] & 0x7);
            pos = (int) tag[1];
            if (wire == 0) {
                long[] val = readVarint(data, pos);
                if (val == null) break;
                if (field == 1 && val[0] > 0L) {
                    return val[0] < 100_000_000_000L ? val[0] * 1000L : val[0];
                }
                pos = (int) val[1];
            } else {
                pos = skipWireField(data, pos, wire);
                if (pos < 0) break;
            }
        }
        return 0L;
    }

    private static Path parseProtobufWorkspace(byte[] data, int start, int end) {
        int pos = start;
        Path fallback = null;
        while (pos < end) {
            long[] tag = readVarint(data, pos);
            if (tag == null) break;
            int field = (int) (tag[0] >>> 3);
            int wire = (int) (tag[0] & 0x7);
            pos = (int) tag[1];
            if (wire == 2) {
                long[] len = readVarint(data, pos);
                if (len == null) break;
                int s = (int) len[1];
                int e = s + (int) len[0];
                if (e < s || e > end) break;
                if (field == 1 || field == 2) {
                    Path candidate = workspaceToPath(new String(data, s, e - s, StandardCharsets.UTF_8));
                    if (candidate != null) {
                        if (!isKompileGuardDir(candidate)) {
                            return candidate;
                        }
                        if (fallback == null) {
                            fallback = candidate;
                        }
                    }
                }
                pos = e;
            } else {
                pos = skipWireField(data, pos, wire);
                if (pos < 0) break;
            }
        }
        return fallback;
    }

    private static long[] readVarint(byte[] data, int pos) {
        long result = 0L;
        int shift = 0;
        while (pos < data.length && shift < 64) {
            int b = data[pos++] & 0xFF;
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return new long[] { result, pos };
            }
            shift += 7;
        }
        return null;
    }

    private static int skipWireField(byte[] data, int pos, int wire) {
        return switch (wire) {
            case 0 -> {
                long[] v = readVarint(data, pos);
                yield v == null ? -1 : (int) v[1];
            }
            case 1 -> pos + 8 <= data.length ? pos + 8 : -1;
            case 2 -> {
                long[] len = readVarint(data, pos);
                if (len == null) yield -1;
                int next = (int) len[1] + (int) len[0];
                yield next >= len[1] && next <= data.length ? next : -1;
            }
            case 5 -> pos + 4 <= data.length ? pos + 4 : -1;
            default -> -1;
        };
    }

    private static long updatedAtMillis(JsonNode entry, JsonNode summary) {
        for (JsonNode holder : List.of(summary, entry)) {
            for (String field : List.of("UpdatedAt", "UpdatedAtMillis", "LastModified")) {
                JsonNode value = holder.path(field);
                if (value.isMissingNode()) {
                    continue;
                }
                if (value.canConvertToLong()) {
                    long raw = value.asLong();
                    // Heuristic: seconds vs millis — agy writes second-precision epochs
                    return raw < 100_000_000_000L ? raw * 1000L : raw;
                }
            }
        }
        return 0L;
    }

    static long parseTimestampMillis(String raw) {
        Instant parsed = parseInstant(raw);
        return parsed == null ? 0L : parsed.toEpochMilli();
    }

    private static Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            return Instant.parse(trimmed);
        } catch (DateTimeParseException ignored) {
            // Try SQLite / Go time format: "2026-12-01 08:39:28.989703592+00:00"
        }
        try {
            String iso = trimmed.contains(" ") ? trimmed.replace(' ', 'T') : trimmed;
            return OffsetDateTime.parse(iso, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant();
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private long conversationModifiedFallback(Path root, String sessionId) {
        Path transcript = transcriptFile(root.resolve("brain").resolve(sessionId));
        if (Files.isRegularFile(transcript)) {
            return ChatAdapterSupport.lastModified(transcript);
        }
        Path db = root.resolve("conversations").resolve(sessionId + ".db");
        if (Files.isRegularFile(db)) {
            return ChatAdapterSupport.lastModified(db);
        }
        Path pb = root.resolve("conversations").resolve(sessionId + ".pb");
        return Files.isRegularFile(pb) ? ChatAdapterSupport.lastModified(pb) : 0L;
    }

    /** Why live turns cannot be read when brain transcript.jsonl is absent. */
    public static String turnsUnavailableReason() {
        return UNAVAILABLE_TURNS;
    }

    @SuppressWarnings("unused")
    private static long lastModifiedOf(Path file) {
        try {
            return Files.readAttributes(file, BasicFileAttributes.class).lastModifiedTime().toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }
}

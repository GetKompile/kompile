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

package ai.kompile.app.services.diffindex;

import ai.kompile.app.services.diffpolicy.PathGlobMatcher;
import ai.kompile.cli.common.chat.sources.*;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.ToLongFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Indexes file diffs extracted from CLI chat conversations (Claude Code, Codex,
 * OpenCode, Qwen, Cline, Cursor, Continue, Aider, Gemini, Pi, Kompile).
 *
 * Scans tool calls from CLI transcripts to find Edit/Write operations, extracts
 * file path and diff content, and persists them as searchable entries at
 * {@code ~/.kompile/agent-state/diff-index/}.
 *
 * Entries are searchable by agent, project directory, file path, and content.
 */
public class DiffIndexService {

    private static final Logger log = LoggerFactory.getLogger(DiffIndexService.class);

    private static final int CONTENT_CACHE_MAX_ENTRIES = 512;
    private static final long CONTENT_CACHE_MAX_BYTES = 32L * 1024 * 1024;
    private static final int PARALLEL_HYDRATE_THRESHOLD = 8;
    private static final String CATALOG_FILE_NAME = "_catalog.jsonl";
    private static final String CATALOG_META_FILE_NAME = "_catalog.meta";
    private static final String CATALOG_SKIP_FILE_NAME = "_catalog.skip";
    private static final int CATALOG_VERSION = 1;
    private static final int PARALLEL_LOAD_THRESHOLD = 64;
    private static final int MAX_LOADER_THREADS = 8;
    private static final int TOP_K_SORT_THRESHOLD = 2_000;
    private static final int ASYNC_COLD_BOOTSTRAP_MIN_FILES = 256;
    private static final long RACY_MTIME_WINDOW_MS = 100L;
    private static final int RACY_SCAN_MAX_ENTRIES = 10_000;
    private static final int CATALOG_COMPACT_MIN_EXCESS = 1_000;

    private final Path indexDir;
    private final Path catalogFile;
    private final Path catalogMetaFile;
    private final Path catalogSkipFile;
    private final ObjectMapper mapper;
    private final ObjectMapper compactMapper;
    private final ObjectReader catalogEntryReader;
    /** Metadata-only index for disk-backed entries; full payloads are hydrated on demand. */
    protected final ConcurrentHashMap<String, DiffIndexEntry> entries = new ConcurrentHashMap<>();
    /** Filenames (stripped of .json) confirmed to be empty/id-less legacy files so delta scans never reopen them. */
    private final Set<String> skippedFileIds = ConcurrentHashMap.newKeySet();
    private final Object secondaryIndexLock = new Object();
    private final ConcurrentHashMap<String, Set<String>> idsBySessionFingerprint = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<String>> idsBySessionKey = new ConcurrentHashMap<>();
    private volatile int indexedEntryCount;
    private final Object contentCacheLock = new Object();
    private final LinkedHashMap<String, CachedContent> contentCache = new LinkedHashMap<>(64, 0.75f, true);
    private long contentCacheBytes;
    private final Object catalogLock = new Object();
    private volatile long catalogByteOffset;
    private volatile String lastSyncedDirMtime;
    private volatile boolean catalogBootstrapped;
    private volatile ConversationTitleResolver titleResolver = new ConversationTitleResolver();
    private volatile TranscriptContextService transcriptContextService;
    private static final int CONTENT_SCAN_BATCH_SIZE = 256;
    private static final ExecutorService CONTENT_SCAN_POOL = Executors.newFixedThreadPool(
            Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors())),
            r -> {
                Thread t = new Thread(r, "diff-index-content-scan");
                t.setDaemon(true);
                return t;
            });

    private final AtomicBoolean indexing = new AtomicBoolean(false);
    private final AtomicBoolean loading = new AtomicBoolean(false);
    private final AtomicLong entriesVersion = new AtomicLong(0L);
    private volatile VersionedValue<List<Map<String, Object>>> cachedProjects;
    private volatile VersionedValue<List<Map<String, Object>>> cachedAgents;
    private volatile VersionedValue<List<Map<String, Object>>> cachedModels;
    private volatile VersionedValue<List<Map<String, Object>>> cachedSessions;
    private volatile VersionedValue<List<Map<String, Object>>> cachedFiles;
    private volatile VersionedValue<Map<String, Object>> cachedStats;

    private record VersionedValue<T>(long version, T value) {}
    private record CatalogMeta(int version, String dirMtime, long catalogBytes) {}
    private record CatalogReadResult(boolean valid, long newOffset, int linesRead) {}
    private record ScanResult(List<DiffIndexEntry> added, List<String> skippedIds) {}

    private record CachedContent(String oldString, String newString, String unifiedDiff, long approxBytes) {
        static CachedContent of(DiffIndexEntry entry) {
            long bytes = approxBytes(entry.getOldString())
                    + approxBytes(entry.getNewString())
                    + approxBytes(entry.getUnifiedDiff());
            return new CachedContent(entry.getOldString(), entry.getNewString(), entry.getUnifiedDiff(), bytes);
        }

        private static long approxBytes(String s) {
            return s == null ? 0L : (long) s.length() * 2L;
        }
    }

    // Tool names that represent file edits across different CLIs
    private static final Set<String> EDIT_TOOL_NAMES = Set.of(
            "edit", "Edit", "write", "Write", "edit_file", "write_file",
            "write_to_file", "replace_in_file", "insert_code_block",
            "apply_diff", "create_file", "str_replace_editor",
            "file_editor", "patch", "Patch", "notebookedit", "apply_patch",
            "edit_batch", "edit_patch"
    );

    // Tool names for bash/shell that might contain file writes
    private static final Set<String> SHELL_TOOL_NAMES = Set.of(
            "bash", "Bash", "shell_command", "execute_command", "run_terminal_command"
    );

    public DiffIndexService() {
        this(Paths.get(System.getProperty("user.home"), ".kompile", "agent-state", "diff-index"));
    }

    /**
     * Create a diff index rooted at an explicit directory.
     *
     * <p>This constructor keeps the index usable outside a Spring application context, including
     * the stdio MCP server and focused tests. Call {@link #init()} before querying it.</p>
     */
    public DiffIndexService(Path indexDir) {
        this.indexDir = Objects.requireNonNull(indexDir, "indexDir").toAbsolutePath().normalize();
        this.catalogFile = this.indexDir.resolve(CATALOG_FILE_NAME);
        this.catalogMetaFile = this.indexDir.resolve(CATALOG_META_FILE_NAME);
        this.catalogSkipFile = this.indexDir.resolve(CATALOG_SKIP_FILE_NAME);
        this.mapper = JsonUtils.newStandardMapper()
                .enable(SerializationFeature.INDENT_OUTPUT)
                .setSerializationInclusion(JsonInclude.Include.NON_NULL);
        this.compactMapper = JsonUtils.newStandardMapper()
                .setSerializationInclusion(JsonInclude.Include.NON_NULL);
        this.catalogEntryReader = this.compactMapper.readerFor(DiffIndexEntry.class);
    }

    public void init() {
        try {
            Files.createDirectories(indexDir);
            loadExisting();
            log.info("DiffIndexService initialized with {} entries from {}", entries.size(), indexDir);
        } catch (IOException e) {
            log.error("Failed to initialize diff index at {}: {}", indexDir, e.getMessage(), e);
        }
    }

    /**
     * Spring-bean startup variant: warm-loads synchronously when a metadata catalog already exists
     * or the index directory is small, and runs the one-time cold bootstrap on a background daemon
     * thread when a large legacy directory has no catalog yet so server startup is never blocked.
     */
    protected void initNonBlockingIfCold() {
        try {
            Files.createDirectories(indexDir);
            if (hasCatalog() || isSmallDirectory(indexDir, ASYNC_COLD_BOOTSTRAP_MIN_FILES)) {
                loadExisting();
                titleResolver.warmAsync();
                log.info("DiffIndexService initialized with {} entries from {}", entries.size(), indexDir);
                return;
            }
            if (!loading.compareAndSet(false, true)) {
                return;
            }
            Thread bootstrap = new Thread(() -> {
                try {
                    loadExisting();
                    log.info("DiffIndexService background bootstrap loaded {} entries from {}",
                            entries.size(), indexDir);
                } finally {
                    loading.set(false);
                }
            }, "diff-index-bootstrap");
            bootstrap.setDaemon(true);
            bootstrap.start();
        } catch (IOException e) {
            log.error("Failed to initialize diff index at {}: {}", indexDir, e.getMessage(), e);
        }
    }

    /** Returns true when a compact metadata catalog snapshot is present on disk. */
    public boolean hasCatalog() {
        return Files.isRegularFile(catalogFile) && Files.isRegularFile(catalogMetaFile);
    }

    /** Shared conversation title resolver used across diff index, code reviews, drafts, and file context. */
    public ConversationTitleResolver titleResolver() {
        return titleResolver;
    }

    public void setTitleResolver(ConversationTitleResolver titleResolver) {
        this.titleResolver = Objects.requireNonNull(titleResolver, "titleResolver");
        this.transcriptContextService = null;
    }

    /** Shared windowed transcript-context resolver anchored to diff entries and sessions. */
    public TranscriptContextService transcriptContextService() {
        TranscriptContextService svc = this.transcriptContextService;
        if (svc == null) {
            svc = new TranscriptContextService(this, this.titleResolver);
            this.transcriptContextService = svc;
        }
        return svc;
    }

    public void setTranscriptContextService(TranscriptContextService transcriptContextService) {
        this.transcriptContextService = Objects.requireNonNull(transcriptContextService, "transcriptContextService");
    }

    // ── Indexing from CLI transcripts ────────────────────────────────────────

    /**
     * Reindex all available CLI transcript sources. Scans each source's sessions
     * for Edit/Write tool calls and indexes them.
     *
     * @return number of new entries indexed
     */
    public void reindexAll() {
        reindex(null);
    }

    /**
     * Reindex transcript edits for one directory-owned project.
     *
     * <p>This is the in-process MCP/local-mode entry point. Providers that can query their
     * native project index receive the directory directly; all other providers are guarded by
     * an additional path-containment filter before any transcript is read.</p>
     */
    public void reindexAll(Path workingDirectory) {
        Path projectDirectory = workingDirectory == null
                ? null : workingDirectory.toAbsolutePath().normalize();
        reindex(projectDirectory);
    }

    private void reindex(Path projectDirectory) {
        if (loading.get()) {
            log.info("Initial diff index bootstrap still in progress; skipping reindex");
            return;
        }
        if (!indexing.compareAndSet(false, true)) {
            log.info("Indexing already in progress");
            return;
        }

        try {
            // Entries written directly by another process (draft revisions, applies and reverts
            // recorded by the draft tool) exist only on disk until they are read here.
            loadNewFromDisk();
            int total = 0;
            ChatSourceRegistry registry = ChatSourceRegistry.getInstance();

            for (ChatSourceAdapter adapter : registry.all()) {
                try {
                    SourceInfo info = adapter.discover();
                    if (!info.available()) continue;
                    total += indexSource(adapter, projectDirectory);
                } catch (Exception e) {
                    log.warn("Failed to index source {}: {}", adapter.id(), e.getMessage());
                }
            }

            log.info("Reindex complete: {} new entries", total);
        } finally {
            indexing.set(false);
        }
    }

    /**
     * Add entries produced directly rather than mined from a transcript, such as draft
     * revisions, applies and reverts. Ids must be deterministic so a repeated call is an
     * idempotent upsert; each entry is persisted immediately so other processes sharing the
     * index directory pick it up on their next reindex.
     *
     * @return number of entries that were new or changed
     */
    public synchronized int upsertEntries(Collection<DiffIndexEntry> produced) {
        int changed = 0;
        List<DiffIndexEntry> persistedBatch = new ArrayList<>();
        for (DiffIndexEntry entry : produced) {
            if (entry == null || entry.getId() == null || entry.getId().isBlank()) {
                throw new IllegalArgumentException("diff index entry needs an id");
            }
            if (putIfChanged(entry, persistedBatch)) {
                changed++;
            }
        }
        appendBatchToCatalog(persistedBatch);
        return changed;
    }

    private boolean putIfChanged(DiffIndexEntry entry, List<DiffIndexEntry> persistedBatch) {
        DiffIndexEntry previous = entries.get(entry.getId());
        if (previous != null && metadataOnly(entry).equals(metadataOnly(previous))) {
            DiffIndexEntry previousFull = hydrate(previous, true);
            if (entry.equals(previousFull)) {
                return false;
            }
        }
        boolean persisted = persist(entry);
        if (persisted) {
            cacheContent(entry);
            DiffIndexEntry meta = metadataOnly(entry);
            registerEntry(meta);
            if (persistedBatch != null) {
                persistedBatch.add(meta);
            }
        } else {
            registerEntry(entry);
        }
        return true;
    }

    /**
     * Index a single CLI source.
     */
    public int indexSource(ChatSourceAdapter adapter) {
        return indexSource(adapter, null);
    }

    /** Index one source, optionally limited to a directory-owned project. */
    public int indexSource(ChatSourceAdapter adapter, Path projectDirectory) {
        int count = 0;
        String sourceId = adapter.id();

        try {
            List<ChatSessionSummary> sessions = projectDirectory == null
                    ? adapter.list() : adapter.list(projectDirectory);
            for (ChatSessionSummary session : sessions) {
                try {
                    if (projectDirectory != null
                            && !adapter.isWorkingDirectoryScopeAuthoritative()
                            && !belongsToProject(adapter, session, projectDirectory)) {
                        continue;
                    }
                    count += indexSession(sourceId, session,
                            projectDirectory == null ? null : projectDirectory.toString());
                } catch (Exception e) {
                    log.debug("Failed to index session {} from {}: {}",
                            session.sessionId(), sourceId, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("Failed to list sessions for {}: {}", sourceId, e.getMessage());
        }

        return count;
    }

    /**
     * Index a single session's tool calls for file diffs.
     */
    public int indexSession(String source, ChatSessionSummary session) throws IOException {
        return indexSession(source, session, null);
    }

    private int indexSession(String source, ChatSessionSummary session,
                             String projectDirectoryOverride) throws IOException {
        ToolCallExtractor.ExtractionResult extraction = extractToolCalls(source, session);
        return indexExtraction(source, session, projectDirectoryOverride, extraction);
    }

    synchronized int indexExtraction(String source, ChatSessionSummary session,
                                     String projectDirectoryOverride,
                                     ToolCallExtractor.ExtractionResult extraction) {
        String sessionId = session.sessionId();
        String fingerprint = source + ":" + sessionId;
        if (extraction == null || extraction.toolCalls().isEmpty()) {
            return 0;
        }

        int count = 0;
        String projectDir = projectDirectoryOverride;
        if (projectDir == null) {
            projectDir = extraction.projectDirectory();
            if (projectDir == null) {
                projectDir = session.workingDirectory();
            }
        }

        Map<String, Integer> occurrences = new HashMap<>();
        ensureSecondaryIndexesSynced();
        Map<String, DiffIndexEntry> indexedCalls = new HashMap<>();
        List<DiffIndexEntry> legacy = new ArrayList<>();
        Set<String> fpIds = idsBySessionFingerprint.get(fingerprint);
        if (fpIds != null) {
            for (String id : fpIds) {
                DiffIndexEntry existing = entries.get(id);
                if (existing == null || !fingerprint.equals(existing.getSessionFingerprint())) {
                    continue;
                }
                if (existing.getSourceCallId() != null) {
                    indexedCalls.putIfAbsent(existing.getSourceCallId(), existing);
                } else {
                    legacy.add(existing);
                }
            }
        }
        String sessionTitle = ConversationTitleResolver.isUsableTitle(session.title(), sessionId)
                ? session.title().trim() : null;
        if (sessionTitle != null) {
            titleResolver.rememberTitle(sessionId, sessionTitle);
        }
        List<DiffIndexEntry> persistedBatch = new ArrayList<>();
        for (ToolCallExtractor.ExtractedToolCall call : extraction.toolCalls()) {
            if (call.isError()) continue;

            String toolName = normalizeToolName(call.toolName());
            if (!isFileEditTool(toolName)) continue;

            String identity = call.callId();
            if (identity == null) {
                String contentKey = toolName + ":" + call.toolInput();
                identity = UUID.nameUUIDFromBytes(contentKey.getBytes(StandardCharsets.UTF_8))
                        + ":" + occurrences.merge(contentKey, 1, Integer::sum);
            }
            List<JsonNode> inputs = editInputs(toolName, call.toolInput());
            for (int part = 0; part < inputs.size(); part++) {
                String editTool = "edit_batch".equals(toolName) ? "edit"
                        : "edit_patch".equals(toolName) || "apply_patch".equals(toolName) ? "patch" : toolName;
                DiffIndexEntry entry = extractDiffEntry(call, inputs.get(part), editTool,
                        source, sessionId, projectDir, fingerprint);
                if (entry == null) continue;
                String callKey = identity + ":" + part;
                entry.setSourceCallId(callKey);
                entry.setTranscriptId(call.transcriptId());
                if (sessionTitle != null) {
                    entry.setConversationTitle(sessionTitle);
                }
                entry.setId(UUID.nameUUIDFromBytes((fingerprint + ":" + callKey)
                        .getBytes(StandardCharsets.UTF_8)).toString());
                entry.setTimestamp(call.timestamp() != null ? call.timestamp()
                        : session.lastModifiedMillis() > 0
                        ? Instant.ofEpochMilli(session.lastModifiedMillis()).toString() : null);
                // Upgrade legacy random-id entries in place, retaining IDs held by users.
                DiffIndexEntry old = legacy.stream().filter(e -> sameEdit(e, entry)).findFirst().orElse(null);
                if (old != null) {
                    entry.setId(old.getId());
                    legacy.remove(old);
                } else {
                    DiffIndexEntry indexed = indexedCalls.get(callKey);
                    if (indexed != null) entry.setId(indexed.getId());
                }
                boolean isNew = !entries.containsKey(entry.getId());
                putIfChanged(entry, persistedBatch);
                indexedCalls.put(callKey, entries.get(entry.getId()));
                if (isNew) count++;
            }
        }
        appendBatchToCatalog(persistedBatch);

        return count;
    }

    private static boolean belongsToProject(ChatSourceAdapter adapter,
                                            ChatSessionSummary session,
                                            Path projectDirectory) {
        String sessionDirectory = session.workingDirectory();
        if (sessionDirectory == null || sessionDirectory.isBlank()) {
            try {
                sessionDirectory = adapter.resolveWorkingDirectory(session.sessionId())
                        .map(Path::toString).orElse(null);
            } catch (IOException ignored) {
                return false;
            }
        }
        if (sessionDirectory == null || sessionDirectory.isBlank()) {
            return false;
        }
        try {
            Path sessionPath = Path.of(sessionDirectory);
            if (!sessionPath.isAbsolute()) {
                sessionPath = projectDirectory.resolve(sessionPath);
            }
            sessionPath = sessionPath.toAbsolutePath().normalize();
            return sessionPath.equals(projectDirectory) || sessionPath.startsWith(projectDirectory);
        } catch (Exception ignored) {
            return false;
        }
    }

    private ToolCallExtractor.ExtractionResult extractToolCalls(
            String source, ChatSessionSummary session) throws IOException {
        String sessionId = session.sessionId();
        ChatSourceAdapter adapter = ChatSourceRegistry.getInstance().find(source).orElse(null);

        return switch (source) {
            case "claude-code" -> {
                Optional<Path> file = adapter != null
                        ? ToolCallExtractor.findSessionFile(adapter, sessionId) : Optional.empty();
                yield file.isPresent() ? ToolCallExtractor.extractClaude(file.get(), sessionId) : null;
            }
            case "codex" -> {
                Optional<Path> file = adapter != null
                        ? ToolCallExtractor.findSessionFile(adapter, sessionId) : Optional.empty();
                yield file.isPresent() ? ToolCallExtractor.extractCodex(file.get(), sessionId) : null;
            }
            case "opencode" -> ToolCallExtractor.extractOpenCode(sessionId);
            case "qwen" -> {
                Optional<Path> file = adapter != null
                        ? ToolCallExtractor.findSessionFile(adapter, sessionId) : Optional.empty();
                yield file.isPresent() ? ToolCallExtractor.extractQwen(file.get(), sessionId) : null;
            }
            case "gemini" -> {
                Optional<Path> file = adapter != null
                        ? ToolCallExtractor.findSessionFile(adapter, sessionId) : Optional.empty();
                yield file.isPresent() ? ToolCallExtractor.extractGemini(file.get(), sessionId) : null;
            }
            case "cline" -> {
                Optional<Path> file = adapter != null
                        ? ToolCallExtractor.findSessionFile(adapter, sessionId) : Optional.empty();
                yield file.isPresent() ? ToolCallExtractor.extractCline(file.get(), sessionId) : null;
            }
            case "cursor" -> ToolCallExtractor.extractCursor(sessionId);
            case "continue" -> {
                Optional<Path> file = adapter != null
                        ? ToolCallExtractor.findSessionFile(adapter, sessionId) : Optional.empty();
                yield file.isPresent() ? ToolCallExtractor.extractContinue(file.get(), sessionId) : null;
            }
            case "aider" -> {
                Optional<Path> file = adapter != null
                        ? ToolCallExtractor.findSessionFile(adapter, sessionId) : Optional.empty();
                yield file.isPresent() ? ToolCallExtractor.extractAider(file.get(), sessionId) : null;
            }
            case "pi" -> {
                Optional<Path> file = adapter != null
                        ? ToolCallExtractor.findSessionFile(adapter, sessionId) : Optional.empty();
                yield file.isPresent() ? ToolCallExtractor.extractPi(file.get(), sessionId) : null;
            }
            case "kompile" -> {
                Optional<Path> file = adapter != null
                        ? ToolCallExtractor.findSessionFile(adapter, sessionId) : Optional.empty();
                yield file.isPresent() ? ToolCallExtractor.extractKompile(file.get(), sessionId) : null;
            }
            default -> null;
        };
    }

    /**
     * Extract a DiffIndexEntry from a tool call's input JSON.
     */
    private DiffIndexEntry extractDiffEntry(ToolCallExtractor.ExtractedToolCall call,
                                             JsonNode input, String toolName,
                                             String source, String sessionId,
                                             String projectDir, String fingerprint) {
        try {

            String filePath = extractFilePath(input);
            if (filePath == null || filePath.isBlank()) return null;

            String id = UUID.randomUUID().toString().substring(0, 12);
            DiffIndexEntry entry = new DiffIndexEntry();
            entry.setId(id);
            entry.setAgent(call.agentName() != null ? call.agentName() : source);
            entry.setSource(source);
            entry.setSessionId(sessionId);
            entry.setSessionFingerprint(fingerprint);
            entry.setProjectDirectory(projectDir);
            entry.setFilePath(filePath);
            entry.setToolName(call.toolName());
            // Extract diff content based on tool type
            switch (toolName) {
                case "edit", "edit_file", "str_replace_editor", "replace_in_file" -> {
                    entry.setOldString(textField(input, "old_string", "old_str", "search"));
                    entry.setNewString(textField(input, "new_string", "new_str", "replace"));
                    entry.setDiffType("edit");
                    if (entry.getOldString() != null && entry.getNewString() != null) {
                        entry.setUnifiedDiff(buildEditDiff(filePath, entry.getOldString(), entry.getNewString()));
                        entry.setLinesAdded(countDiffLines(entry.getUnifiedDiff(), "+"));
                        entry.setLinesRemoved(countDiffLines(entry.getUnifiedDiff(), "-"));
                    }
                }
                case "write", "write_file", "write_to_file", "create_file" -> {
                    entry.setNewString(textField(input, "content", "file_text", "new_content"));
                    entry.setDiffType("write");
                    if (entry.getNewString() != null) {
                        entry.setLinesAdded((int) entry.getNewString().lines().count());
                    }
                }
                case "apply_diff", "patch" -> {
                    entry.setUnifiedDiff(textField(input, "diff", "patch", "unified_diff"));
                    entry.setDiffType("patch");
                    if (entry.getUnifiedDiff() != null) {
                        entry.setLinesAdded(countDiffLines(entry.getUnifiedDiff(), "+"));
                        entry.setLinesRemoved(countDiffLines(entry.getUnifiedDiff(), "-"));
                    }
                }
                default -> {
                    entry.setDiffType("other");
                    entry.setNewString(textField(input, "content", "code", "text"));
                }
            }

            return entry;
        } catch (Exception e) {
            log.debug("Failed to parse tool input for {}: {}", call.toolName(), e.getMessage());
            return null;
        }
    }

    private boolean sameEdit(DiffIndexEntry a, DiffIndexEntry b) {
        if (!Objects.equals(a.getToolName(), b.getToolName())
                || !Objects.equals(a.getFilePath(), b.getFilePath())) {
            return false;
        }
        DiffIndexEntry fullA = hydrate(a, false);
        DiffIndexEntry fullB = hydrate(b, false);
        return Objects.equals(fullA.getOldString(), fullB.getOldString())
                && Objects.equals(fullA.getNewString(), fullB.getNewString())
                && Objects.equals(fullA.getUnifiedDiff(), fullB.getUnifiedDiff());
    }

    private List<JsonNode> editInputs(String tool, String json) {
        try {
            JsonNode input = mapper.readTree(json);
            List<JsonNode> result = new ArrayList<>();
            if ("edit_batch".equals(tool) || "edit_patch".equals(tool)) {
                input.path("edit_batch".equals(tool) ? "edits" : "patches").forEach(result::add);
            } else if (extractFilePath(input) != null) {
                result.add(input);
            } else {
                String patch = textField(input, "patch", "diff", "unified_diff");
                if (patch == null) return result;
                ObjectNode current = null;
                StringBuilder hunk = new StringBuilder();
                Pattern header = Pattern.compile("^\\*\\*\\* (?:Add|Update|Delete) File: (.+)$|^--- (.+)$");
                for (String line : patch.split("\\n", -1)) {
                    Matcher match = header.matcher(line);
                    if (match.matches()) {
                        if (current != null) {
                            current.put("patch", hunk.toString());
                            result.add(current);
                        }
                        current = mapper.createObjectNode();
                        current.put("file_path", patchPath(match.group(1) != null ? match.group(1) : match.group(2)));
                        hunk.setLength(0);
                    }
                    if (current != null) {
                        if (line.startsWith("+++ ") && "/dev/null".equals(current.path("file_path").asText())) {
                            current.put("file_path", patchPath(line.substring(4)));
                        }
                        hunk.append(line).append('\n');
                    }
                }
                if (current != null) {
                    current.put("patch", hunk.toString());
                    result.add(current);
                }
            }
            return result;
        } catch (Exception e) {
            log.debug("Cannot decode {} edit inputs: {}", tool, e.getMessage());
            return List.of();
        }
    }

    private static String patchPath(String path) {
        String clean = path.split("\\t", 2)[0].trim();
        return clean.startsWith("a/") || clean.startsWith("b/") ? clean.substring(2) : clean;
    }

    // ── Search ──────────────────────────────────────────────────────────────

    /**
     * Search diff entries with filters, preserving the historical newest-first default.
     */
    public List<DiffIndexEntry> search(String agent, String projectDirectory,
                                        String filePath, String contentQuery,
                                        String source, String since, String until,
                                        Integer limit) {
        return search(agent, projectDirectory, filePath, contentQuery, source,
                since, until, limit, null, null);
    }

    /**
     * Search diff entries with filters and configurable ordering.
     *
     * @param sortBy timestamp, file_path, project, agent, source, lines_added,
     *               lines_removed, or total_changes (default timestamp)
     * @param sortDir asc or desc (default desc)
     */
    public List<DiffIndexEntry> search(String agent, String projectDirectory,
                                        String filePath, String contentQuery,
                                        String source, String since, String until,
                                        Integer limit, String sortBy, String sortDir) {
        return search(agent, projectDirectory, filePath, contentQuery, source, since, until,
                limit, sortBy, sortDir, 0, null);
    }

    /** Stable offset paging, optionally restricted to a transcript session. */
    public List<DiffIndexEntry> search(String agent, String projectDirectory,
                                      String filePath, String contentQuery, String source,
                                      String since, String until, Integer limit,
                                      String sortBy, String sortDir, Integer offset, String sessionId) {
        return search(agent, projectDirectory, filePath, contentQuery, source, since, until,
                limit, sortBy, sortDir, offset, sessionId, null, null, null);
    }

    /** Full search with model, draftId, and diffType filters plus conversation/session sorting. */
    public List<DiffIndexEntry> search(String agent, String projectDirectory,
                                      String filePath, String contentQuery, String source,
                                      String since, String until, Integer limit,
                                      String sortBy, String sortDir, Integer offset, String sessionId,
                                      String model, String draftId, String diffType) {
        return search(agent, projectDirectory, filePath, contentQuery, source, since, until,
                limit, sortBy, sortDir, offset, sessionId, model, draftId, diffType, null);
    }

    /**
     * Full search including {@code conversationQuery} (matches conversation UUID substring/prefix
     * OR conversation title substring, case-insensitive). {@code sessionId} also supports exact
     * or case-insensitive UUID substring matching.
     */
    public List<DiffIndexEntry> search(String agent, String projectDirectory,
                                      String filePath, String contentQuery, String source,
                                      String since, String until, Integer limit,
                                      String sortBy, String sortDir, Integer offset, String sessionId,
                                      String model, String draftId, String diffType,
                                      String conversationQuery) {
        return search(agent, projectDirectory, filePath, contentQuery, source, since, until,
                limit, sortBy, sortDir, offset, sessionId, model, draftId, diffType,
                conversationQuery, true);
    }

    /**
     * Full search with optional metadata-only projection ({@code includeContent=false}) so list
     * UIs avoid hydrating and transferring megabytes of diff bodies for collapsed rows.
     */
    public List<DiffIndexEntry> search(String agent, String projectDirectory,
                                      String filePath, String contentQuery, String source,
                                      String since, String until, Integer limit,
                                      String sortBy, String sortDir, Integer offset, String sessionId,
                                      String model, String draftId, String diffType,
                                      String conversationQuery, boolean includeContent) {
        if (offset != null && offset < 0) throw new IllegalArgumentException("offset must be non-negative");
        int max = limit != null && limit > 0 ? limit : 50;
        Long sinceMs = toEpochMillis(since);
        Long untilMs = toEpochMillis(until);
        Comparator<DiffIndexEntry> ordering = sortComparator(sortBy, sortDir);

        int skipCount = offset == null ? 0 : offset;
        boolean hasAgent = agent != null && !agent.isBlank();
        boolean hasSource = source != null && !source.isBlank();
        String sessionNeedle = sessionId != null && !sessionId.isBlank()
                ? sessionId.trim().toLowerCase(Locale.ROOT) : null;
        boolean hasModel = model != null && !model.isBlank();
        boolean hasDraftId = draftId != null && !draftId.isBlank();
        boolean hasDiffType = diffType != null && !diffType.isBlank();
        boolean hasProject = projectDirectory != null && !projectDirectory.isBlank();
        boolean hasFilePath = filePath != null && !filePath.isBlank();
        boolean hasContentQuery = contentQuery != null && !contentQuery.isBlank();
        String convNeedle = conversationQuery != null && !conversationQuery.isBlank()
                ? conversationQuery.trim().toLowerCase(Locale.ROOT) : null;
        Set<String> titleMatchedSessions = convNeedle != null
                ? titleResolver.findSessionIdsMatching(convNeedle, true) : Set.of();

        boolean allowTitleAdapterLookup = sessionNeedle != null || convNeedle != null;
        if (!hasContentQuery) {
            long needLong = (long) skipCount + max;
            if (needLong <= TOP_K_SORT_THRESHOLD) {
                int need = (int) needLong;
                PriorityQueue<DiffIndexEntry> topK = new PriorityQueue<>(
                        Math.min(need + 1, 256), ordering.reversed());
                for (DiffIndexEntry e : entries.values()) {
                    if (!matchesMetadataFilters(e, hasAgent, agent, hasSource, source,
                            sessionNeedle, hasModel, model, hasDraftId, draftId,
                            hasDiffType, diffType, hasProject, projectDirectory,
                            hasFilePath, filePath, sinceMs, untilMs, convNeedle, titleMatchedSessions)) {
                        continue;
                    }
                    if (topK.size() < need) {
                        topK.offer(e);
                    } else if (ordering.compare(e, topK.peek()) < 0) {
                        topK.poll();
                        topK.offer(e);
                    }
                }
                if (topK.size() <= skipCount) {
                    return List.of();
                }
                List<DiffIndexEntry> ordered = new ArrayList<>(topK);
                ordered.sort(ordering);
                List<DiffIndexEntry> page = new ArrayList<>(ordered.size() - skipCount);
                for (int i = skipCount; i < ordered.size(); i++) {
                    DiffIndexEntry item = ordered.get(i);
                    page.add(includeContent ? hydrate(item, true) : metadataOnly(item));
                }
                return enrichTitles(page, allowTitleAdapterLookup);
            }
        }

        List<DiffIndexEntry> candidates = new ArrayList<>();
        for (DiffIndexEntry e : entries.values()) {
            if (matchesMetadataFilters(e, hasAgent, agent, hasSource, source,
                    sessionNeedle, hasModel, model, hasDraftId, draftId,
                    hasDiffType, diffType, hasProject, projectDirectory,
                    hasFilePath, filePath, sinceMs, untilMs, convNeedle, titleMatchedSessions)) {
                candidates.add(e);
            }
        }
        candidates.sort(ordering);

        if (!hasContentQuery) {
            if (skipCount >= candidates.size()) {
                return List.of();
            }
            int end = (int) Math.min(candidates.size(), (long) skipCount + max);
            List<DiffIndexEntry> page = new ArrayList<>(end - skipCount);
            for (int i = skipCount; i < end; i++) {
                DiffIndexEntry item = candidates.get(i);
                page.add(includeContent ? hydrate(item, true) : metadataOnly(item));
            }
            return enrichTitles(page, allowTitleAdapterLookup);
        }

        String lowerQuery = contentQuery.toLowerCase(Locale.ROOT);
        byte[] asciiNeedle = toFastAsciiLowerNeedle(contentQuery);
        List<DiffIndexEntry> matched = new ArrayList<>(Math.min(max, candidates.size()));
        int seen = 0;

        for (int batchStart = 0; batchStart < candidates.size() && matched.size() < max; batchStart += CONTENT_SCAN_BATCH_SIZE) {
            int batchEnd = Math.min(candidates.size(), batchStart + CONTENT_SCAN_BATCH_SIZE);
            int batchLen = batchEnd - batchStart;
            List<Future<DiffIndexEntry>> futures = new ArrayList<>(batchLen);
            for (int i = batchStart; i < batchEnd; i++) {
                final DiffIndexEntry candidate = candidates.get(i);
                futures.add(CONTENT_SCAN_POOL.submit(() -> matchCandidateContent(candidate, contentQuery, lowerQuery, asciiNeedle, includeContent)));
            }
            for (Future<DiffIndexEntry> f : futures) {
                DiffIndexEntry hit;
                try {
                    hit = f.get();
                } catch (Exception e) {
                    continue;
                }
                if (hit == null) {
                    continue;
                }
                if (seen++ < skipCount) {
                    continue;
                }
                matched.add(hit);
                if (matched.size() >= max) {
                    break;
                }
            }
        }
        return enrichTitles(matched, allowTitleAdapterLookup);
    }

    private DiffIndexEntry matchCandidateContent(DiffIndexEntry candidate,
                                                 String contentQuery,
                                                 String lowerQuery,
                                                 byte[] asciiNeedle,
                                                 boolean includeContent) {
        if (candidate.getFilePath() != null
                && candidate.getFilePath().toLowerCase(Locale.ROOT).contains(lowerQuery)) {
            return includeContent ? hydrate(candidate, true) : metadataOnly(candidate);
        }
        // Check already-cached content first without touching disk.
        DiffIndexEntry cachedEntry = tryFromContentCache(candidate);
        if (cachedEntry != null) {
            if (!matchesContent(cachedEntry, contentQuery)) {
                return null;
            }
            return includeContent ? cachedEntry : metadataOnly(candidate);
        }
        // Fast raw-byte pre-filter skips Jackson JSON parsing on 99.9% of non-matching files.
        if (asciiNeedle != null && candidate.getId() != null && !hasContent(candidate)) {
            Path file = indexDir.resolve(candidate.getId() + ".json");
            if (!Files.isRegularFile(file)) {
                return null;
            }
            try {
                byte[] raw = Files.readAllBytes(file);
                if (!containsAsciiIgnoreCase(raw, asciiNeedle)) {
                    return null;
                }
            } catch (IOException ignored) {
                return null;
            }
        }
        DiffIndexEntry resolved = hydrate(candidate, false);
        if (!matchesContent(resolved, contentQuery)) {
            return null;
        }
        return includeContent ? resolved : metadataOnly(candidate);
    }

    private DiffIndexEntry tryFromContentCache(DiffIndexEntry meta) {
        if (meta == null) return null;
        if (hasContent(meta)) return meta;
        if (meta.getId() == null) return null;
        synchronized (contentCacheLock) {
            CachedContent cached = contentCache.get(meta.getId());
            return cached != null ? withContent(meta, cached) : null;
        }
    }

    private static byte[] toFastAsciiLowerNeedle(String query) {
        if (query == null || query.isEmpty()) return null;
        byte[] needle = new byte[query.length()];
        for (int i = 0; i < query.length(); i++) {
            char c = query.charAt(i);
            // Exclude non-ASCII and JSON-escaped characters so raw-byte matching has zero false negatives.
            if (c < 0x20 || c > 0x7E || c == '"' || c == '\\') {
                return null;
            }
            if (c >= 'A' && c <= 'Z') {
                c = (char) (c + 32);
            }
            needle[i] = (byte) c;
        }
        return needle;
    }

    private static boolean containsAsciiIgnoreCase(byte[] haystack, byte[] lowerNeedle) {
        int nLen = lowerNeedle.length;
        int limit = haystack.length - nLen;
        if (limit < 0) return false;
        byte firstLower = lowerNeedle[0];
        byte firstUpper = (firstLower >= 'a' && firstLower <= 'z') ? (byte) (firstLower - 32) : firstLower;
        outer:
        for (int i = 0; i <= limit; i++) {
            byte b = haystack[i];
            if (b != firstLower && b != firstUpper) {
                continue;
            }
            for (int j = 1; j < nLen; j++) {
                byte hb = haystack[i + j];
                if (hb >= 'A' && hb <= 'Z') {
                    hb = (byte) (hb + 32);
                }
                if (hb != lowerNeedle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    private boolean matchesMetadataFilters(DiffIndexEntry e,
                                           boolean hasAgent, String agent,
                                           boolean hasSource, String source,
                                           String sessionNeedleLower,
                                           boolean hasModel, String model,
                                           boolean hasDraftId, String draftId,
                                           boolean hasDiffType, String diffType,
                                           boolean hasProject, String projectDirectory,
                                           boolean hasFilePath, String filePath,
                                           Long sinceMs, Long untilMs,
                                           String conversationNeedleLower,
                                           Set<String> titleMatchedSessions) {
        if (hasAgent && !agent.equals(e.getAgent())) return false;
        if (hasSource && !source.equals(e.getSource())) return false;
        if (sessionNeedleLower != null
                && !containsIgnoreCase(e.getSessionId(), sessionNeedleLower)
                && !containsIgnoreCase(e.getTranscriptId(), sessionNeedleLower)) {
            return false;
        }
        if (conversationNeedleLower != null && !matchesConversation(e, conversationNeedleLower, titleMatchedSessions)) {
            return false;
        }
        if (hasModel && (e.getModel() == null || !e.getModel().equalsIgnoreCase(model))) return false;
        if (hasDraftId && !draftId.equals(e.getDraftId())) return false;
        if (hasDiffType && !diffType.equalsIgnoreCase(e.getDiffType())) return false;
        if (hasProject && !matchesProject(e, projectDirectory)) return false;
        if (hasFilePath && !PathGlobMatcher.matches(e.getFilePath(), filePath)) return false;
        if (sinceMs != null && !afterOrEqual(e, sinceMs)) return false;
        if (untilMs != null && !beforeOrEqual(e, untilMs)) return false;
        return true;
    }

    private static boolean matchesConversation(DiffIndexEntry e, String needleLower, Set<String> titleMatchedSessions) {
        if (containsIgnoreCase(e.getSessionId(), needleLower)) return true;
        if (containsIgnoreCase(e.getTranscriptId(), needleLower)) return true;
        if (containsIgnoreCase(e.getConversationTitle(), needleLower)) return true;
        if (titleMatchedSessions != null && !titleMatchedSessions.isEmpty()) {
            if (e.getSessionId() != null && titleMatchedSessions.contains(e.getSessionId())) return true;
            if (e.getTranscriptId() != null && titleMatchedSessions.contains(e.getTranscriptId())) return true;
        }
        return false;
    }

    private static boolean containsIgnoreCase(String value, String needleLower) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(needleLower);
    }

    private static Comparator<DiffIndexEntry> sortComparator(String sortBy, String sortDir) {
        String field = normalizeSortField(sortBy);
        boolean ascending = "asc".equalsIgnoreCase(sortDir);

        Comparator<String> textValues = Comparator.nullsLast(ascending
                ? String.CASE_INSENSITIVE_ORDER
                : String.CASE_INSENSITIVE_ORDER.reversed());
        Comparator<Long> timestampValues = Comparator.nullsLast(ascending
                ? Comparator.<Long>naturalOrder()
                : Comparator.<Long>reverseOrder());

        Comparator<DiffIndexEntry> comparator = switch (field) {
            case "file_path" -> Comparator.comparing(DiffIndexEntry::getFilePath, textValues);
            case "project" -> Comparator.comparing(DiffIndexEntry::getProjectDirectory, textValues);
            case "agent" -> Comparator.comparing(DiffIndexEntry::getAgent, textValues);
            case "source" -> Comparator.comparing(DiffIndexEntry::getSource, textValues);
            case "session_id" -> Comparator.comparing(DiffIndexEntry::getSessionId, textValues)
                    .thenComparing(DiffIndexEntry::cachedEpochMillis, timestampValues);
            case "model" -> Comparator.comparing(DiffIndexEntry::getModel, textValues);
            case "draft_id" -> Comparator.comparing(DiffIndexEntry::getDraftId, textValues);
            case "diff_type" -> Comparator.comparing(DiffIndexEntry::getDiffType, textValues);
            case "lines_added" -> numericComparator(DiffIndexEntry::getLinesAdded, ascending);
            case "lines_removed" -> numericComparator(DiffIndexEntry::getLinesRemoved, ascending);
            case "total_changes" -> numericComparator(
                    e -> Long.sum(e.getLinesAdded(), e.getLinesRemoved()), ascending);
            default -> Comparator.comparing(DiffIndexEntry::cachedEpochMillis, timestampValues);
        };

        return comparator.thenComparing(
                DiffIndexEntry::getId, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER));
    }

    private static Comparator<DiffIndexEntry> numericComparator(
            ToLongFunction<DiffIndexEntry> value, boolean ascending) {
        Comparator<DiffIndexEntry> comparator = Comparator.comparingLong(value);
        return ascending ? comparator : comparator.reversed();
    }

    private static String normalizeSortField(String sortBy) {
        if (sortBy == null || sortBy.isBlank()) {
            return "timestamp";
        }
        return switch (sortBy.trim().toLowerCase(Locale.ROOT).replace('-', '_')) {
            case "time", "date" -> "timestamp";
            case "file", "path", "filepath", "file_path" -> "file_path";
            case "project_directory", "projectdirectory", "project" -> "project";
            case "linesadded", "lines_added" -> "lines_added";
            case "linesremoved", "lines_removed" -> "lines_removed";
            case "changes", "change_size", "totalchanges", "total_changes" -> "total_changes";
            case "session", "sessionid", "session_id", "conversation", "conversation_id" -> "session_id";
            case "model" -> "model";
            case "draft", "draftid", "draft_id" -> "draft_id";
            case "type", "difftype", "diff_type" -> "diff_type";
            case "agent" -> "agent";
            case "source" -> "source";
            default -> "timestamp";
        };
    }

    /** Keep entries whose (best-effort parsed) timestamp is >= the bound; unparseable timestamps pass. */
    private static boolean afterOrEqual(DiffIndexEntry entry, long boundMs) {
        Long t = entry.cachedEpochMillis();
        return t == null || t >= boundMs;
    }

    /** Keep entries whose (best-effort parsed) timestamp is <= the bound; unparseable timestamps pass. */
    private static boolean beforeOrEqual(DiffIndexEntry entry, long boundMs) {
        Long t = entry.cachedEpochMillis();
        return t == null || t <= boundMs;
    }

    /**
     * Tolerant timestamp -> epoch-millis parse. Handles ISO instants ({@code ...Z}),
     * offset date-times, local date-times (e.g. an HTML {@code datetime-local} value
     * like {@code 2026-06-20T13:14}), and bare dates. Returns null if blank/unparseable
     * so the caller can treat it as "no bound".
     */
    private static Long toEpochMillis(String ts) {
        return DiffIndexEntry.parseEpochMillis(ts);
    }

    // File-path matching (substring + glob) is shared with diff policy via PathGlobMatcher.

    /**
     * Get a single entry by ID.
     */
    public DiffIndexEntry get(String id) {
        return get(id, false);
    }

    /**
     * Get a single entry by ID; when {@code diffOnly} is true and a {@code unifiedDiff} is
     * present, omits redundant {@code oldString}/{@code newString} copies to cut wire size by
     * 50-67% for large file writes/edits.
     */
    public DiffIndexEntry get(String id, boolean diffOnly) {
        DiffIndexEntry hydrated = hydrate(entries.get(id), true);
        DiffIndexEntry enriched = enrichTitle(hydrated, false);
        return diffOnly ? stripRedundantRawStrings(enriched) : enriched;
    }

    /**
     * When a {@code unifiedDiff} is present, drops redundant {@code oldString}/{@code newString}
     * copies so large edits and writes don't transfer 2-3x redundant bytes over the wire.
     */
    public static DiffIndexEntry stripRedundantRawStrings(DiffIndexEntry entry) {
        if (entry == null
                || entry.getUnifiedDiff() == null || entry.getUnifiedDiff().isBlank()
                || (entry.getOldString() == null && entry.getNewString() == null)) {
            return entry;
        }
        return DiffIndexEntry.builder()
                .id(entry.getId())
                .agent(entry.getAgent())
                .source(entry.getSource())
                .sessionId(entry.getSessionId())
                .sessionFingerprint(entry.getSessionFingerprint())
                .sourceCallId(entry.getSourceCallId())
                .transcriptId(entry.getTranscriptId())
                .projectDirectory(entry.getProjectDirectory())
                .filePath(entry.getFilePath())
                .toolName(entry.getToolName())
                .diffType(entry.getDiffType())
                .unifiedDiff(entry.getUnifiedDiff())
                .timestamp(entry.getTimestamp())
                .linesAdded(entry.getLinesAdded())
                .linesRemoved(entry.getLinesRemoved())
                .model(entry.getModel())
                .draftId(entry.getDraftId())
                .commitId(entry.getCommitId())
                .conversationTitle(entry.getConversationTitle())
                .build();
    }

    /**
     * List distinct project directories in the index.
     */
    public List<Map<String, Object>> listProjects() {
        long ver = entriesVersion.get();
        VersionedValue<List<Map<String, Object>>> cached = cachedProjects;
        if (cached != null && cached.version() == ver) {
            return cached.value();
        }
        final class ProjectAcc {
            int entryCount;
            final Set<String> agents = new HashSet<>();
            final Set<String> sources = new HashSet<>();
            final Set<String> files = new HashSet<>();
            long totalAdded;
            long totalRemoved;
        }
        Map<String, ProjectAcc> byProject = new HashMap<>();
        for (DiffIndexEntry e : entries.values()) {
            String dir = e.getProjectDirectory();
            if (dir == null) continue;
            ProjectAcc acc = byProject.computeIfAbsent(dir, k -> new ProjectAcc());
            acc.entryCount++;
            if (e.getAgent() != null) acc.agents.add(e.getAgent());
            if (e.getSource() != null) acc.sources.add(e.getSource());
            acc.files.add(e.getFilePath());
            acc.totalAdded += e.getLinesAdded();
            acc.totalRemoved += e.getLinesRemoved();
        }

        List<Map<String, Object>> result = new ArrayList<>(byProject.size());
        for (Map.Entry<String, ProjectAcc> entry : byProject.entrySet()) {
            ProjectAcc acc = entry.getValue();
            Map<String, Object> project = new LinkedHashMap<>();
            project.put("projectDirectory", entry.getKey());
            project.put("entryCount", acc.entryCount);
            Path path = Paths.get(entry.getKey());
            Path fileName = path.getFileName();
            project.put("projectName", fileName != null ? fileName.toString() : entry.getKey());
            project.put("agents", acc.agents);
            project.put("sources", acc.sources);
            project.put("fileCount", (long) acc.files.size());
            project.put("totalLinesAdded", acc.totalAdded);
            project.put("totalLinesRemoved", acc.totalRemoved);
            result.add(project);
        }
        result.sort(Comparator.<Map<String, Object>, Integer>comparing(m -> (Integer) m.get("entryCount")).reversed());
        List<Map<String, Object>> immutable = List.copyOf(result);
        cachedProjects = new VersionedValue<>(ver, immutable);
        return immutable;
    }

    /**
     * List distinct agents in the index.
     */
    public List<Map<String, Object>> listAgents() {
        long ver = entriesVersion.get();
        VersionedValue<List<Map<String, Object>>> cached = cachedAgents;
        if (cached != null && cached.version() == ver) {
            return cached.value();
        }
        final class AgentAcc {
            int entryCount;
            final Set<String> files = new HashSet<>();
            final Set<String> projects = new HashSet<>();
            long totalAdded;
            long totalRemoved;
        }
        Map<String, AgentAcc> byAgent = new HashMap<>();
        for (DiffIndexEntry e : entries.values()) {
            String name = e.getAgent();
            if (name == null) continue;
            AgentAcc acc = byAgent.computeIfAbsent(name, k -> new AgentAcc());
            acc.entryCount++;
            acc.files.add(e.getFilePath());
            if (e.getProjectDirectory() != null) acc.projects.add(e.getProjectDirectory());
            acc.totalAdded += e.getLinesAdded();
            acc.totalRemoved += e.getLinesRemoved();
        }

        List<Map<String, Object>> result = new ArrayList<>(byAgent.size());
        for (Map.Entry<String, AgentAcc> entry : byAgent.entrySet()) {
            AgentAcc acc = entry.getValue();
            Map<String, Object> agent = new LinkedHashMap<>();
            agent.put("agent", entry.getKey());
            agent.put("entryCount", acc.entryCount);
            agent.put("fileCount", (long) acc.files.size());
            agent.put("projects", acc.projects);
            agent.put("projectCount", acc.projects.size());
            agent.put("totalLinesAdded", acc.totalAdded);
            agent.put("totalLinesRemoved", acc.totalRemoved);
            result.add(agent);
        }
        result.sort(Comparator.<Map<String, Object>, Integer>comparing(m -> (Integer) m.get("entryCount")).reversed());
        List<Map<String, Object>> immutable = List.copyOf(result);
        cachedAgents = new VersionedValue<>(ver, immutable);
        return immutable;
    }

    /**
     * List distinct transcript sessions with per-session aggregates, most recently
     * active first. Lets the UI browse the mined diffs grouped by session, across all
     * agents.
     */
    public List<Map<String, Object>> listSessions() {
        return listSessions(null);
    }

    /**
     * List distinct transcript sessions, optionally filtered by conversation UUID substring
     * or conversation title substring (case-insensitive).
     */
    public List<Map<String, Object>> listSessions(String query) {
        boolean unfiltered = (query == null || query.isBlank());
        long ver = entriesVersion.get();
        if (unfiltered) {
            VersionedValue<List<Map<String, Object>>> cached = cachedSessions;
            if (cached != null && cached.version() == ver) {
                return cached.value();
            }
        }
        final class SessionAcc {
            String sessionFingerprint;
            String conversationTitle;
            int entryCount;
            final Set<String> agents = new HashSet<>();
            final Set<String> sources = new HashSet<>();
            final Set<String> projects = new HashSet<>();
            final Set<String> models = new HashSet<>();
            final Set<String> draftIds = new HashSet<>();
            final Set<String> diffTypes = new HashSet<>();
            final Set<String> files = new HashSet<>();
            long totalAdded;
            long totalRemoved;
            String firstTimestamp;
            String lastTimestamp;
            boolean hasPrimary;
            String primaryTs = "";
            String primaryAgent;
        }
        String needle = query != null && !query.isBlank() ? query.trim().toLowerCase(Locale.ROOT) : null;
        if (needle != null) {
            titleResolver.summaries(true);
        }
        Map<String, SessionAcc> bySession = new HashMap<>();
        for (DiffIndexEntry e : entries.values()) {
            String sid = e.getSessionId();
            if (sid == null) continue;
            SessionAcc acc = bySession.computeIfAbsent(sid, k -> new SessionAcc());
            if (acc.sessionFingerprint == null && e.getSessionFingerprint() != null) {
                acc.sessionFingerprint = e.getSessionFingerprint();
            }
            if (acc.conversationTitle == null && ConversationTitleResolver.isUsableTitle(e.getConversationTitle(), sid)) {
                acc.conversationTitle = e.getConversationTitle().trim();
            }
            acc.entryCount++;
            if (e.getAgent() != null) acc.agents.add(e.getAgent());
            if (e.getSource() != null) acc.sources.add(e.getSource());
            if (e.getProjectDirectory() != null) acc.projects.add(e.getProjectDirectory());
            if (e.getModel() != null && !e.getModel().isBlank()) acc.models.add(e.getModel());
            if (e.getDraftId() != null && !e.getDraftId().isBlank()) acc.draftIds.add(e.getDraftId());
            if (e.getDiffType() != null && !e.getDiffType().isBlank()) acc.diffTypes.add(e.getDiffType());
            if (e.getFilePath() != null) acc.files.add(e.getFilePath());
            acc.totalAdded += e.getLinesAdded();
            acc.totalRemoved += e.getLinesRemoved();

            String ts = e.getTimestamp();
            if (ts != null) {
                if (acc.firstTimestamp == null || ts.compareTo(acc.firstTimestamp) < 0) {
                    acc.firstTimestamp = ts;
                }
                if (acc.lastTimestamp == null || ts.compareTo(acc.lastTimestamp) > 0) {
                    acc.lastTimestamp = ts;
                }
            }
            String cmpTs = ts == null ? "" : ts;
            if (!acc.hasPrimary || cmpTs.compareTo(acc.primaryTs) > 0) {
                acc.hasPrimary = true;
                acc.primaryTs = cmpTs;
                acc.primaryAgent = e.getAgent();
            }
        }

        List<Map<String, Object>> result = new ArrayList<>(bySession.size());
        for (Map.Entry<String, SessionAcc> entry : bySession.entrySet()) {
            String sid = entry.getKey();
            SessionAcc acc = entry.getValue();
            String resolvedTitle = acc.conversationTitle;
            if (resolvedTitle == null) {
                resolvedTitle = titleResolver.resolveTitleCachedOnly(sid);
            }
            if (needle != null) {
                boolean matches = containsIgnoreCase(sid, needle)
                        || containsIgnoreCase(resolvedTitle, needle);
                if (!matches) continue;
            }
            Map<String, Object> session = new LinkedHashMap<>();
            session.put("sessionId", sid);
            if (resolvedTitle != null) {
                session.put("conversationTitle", resolvedTitle);
                session.put("title", resolvedTitle);
            }
            if (acc.sessionFingerprint != null) {
                session.put("sessionFingerprint", acc.sessionFingerprint);
            }
            session.put("entryCount", acc.entryCount);
            session.put("agents", acc.agents);
            session.put("sources", acc.sources);
            session.put("projects", acc.projects);
            session.put("models", acc.models);
            session.put("draftIds", acc.draftIds);
            session.put("diffTypes", acc.diffTypes);
            session.put("fileCount", (long) acc.files.size());
            session.put("totalLinesAdded", acc.totalAdded);
            session.put("totalLinesRemoved", acc.totalRemoved);
            session.put("firstTimestamp", acc.firstTimestamp);
            session.put("lastTimestamp", acc.lastTimestamp);
            session.put("agent", acc.primaryAgent);
            result.add(session);
        }
        result.sort(Comparator.comparing((Map<String, Object> m) -> {
            Object ts = m.get("lastTimestamp");
            return ts == null ? "" : ts.toString();
        }).reversed());
        if (unfiltered) {
            List<Map<String, Object>> immutable = List.copyOf(result);
            cachedSessions = new VersionedValue<>(ver, immutable);
            return immutable;
        }
        return result;
    }

    /**
     * All diff entries belonging to a single transcript session, newest first.
     * Supports exact session ID as well as unique case-insensitive UUID prefix lookup.
     */
    public List<DiffIndexEntry> sessionEntries(String sessionId) {
        return sessionEntries(sessionId, true);
    }

    /**
     * All diff entries belonging to a single transcript session, newest first.
     * When {@code includeContent} is false, returns metadata-only rows straight from the
     * in-memory catalog without hydrating per-entry JSON files from disk.
     */
    public List<DiffIndexEntry> sessionEntries(String sessionId, boolean includeContent) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        String resolvedId = resolveUniqueSessionId(sessionId);
        if (resolvedId == null) {
            return List.of();
        }
        ensureSecondaryIndexesSynced();
        Set<String> ids = idsBySessionKey.get(resolvedId);
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<DiffIndexEntry> matches = new ArrayList<>(ids.size());
        for (String id : ids) {
            DiffIndexEntry e = entries.get(id);
            if (e != null && (resolvedId.equals(e.getSessionId()) || resolvedId.equals(e.getTranscriptId()))) {
                matches.add(e);
            }
        }
        matches.sort(Comparator.comparing((DiffIndexEntry e) -> e.getTimestamp() == null ? "" : e.getTimestamp()).reversed());
        List<DiffIndexEntry> projected = new ArrayList<>(matches.size());
        for (DiffIndexEntry e : matches) {
            projected.add(includeContent ? hydrate(e, true) : metadataOnly(e));
        }
        return enrichTitles(projected, false);
    }

    /**
     * Diff entries belonging to a single file within a session, ordered chronologically (oldest first).
     * Hydrates only the entries for {@code filePath} so large multi-thousand-diff sessions never
     * touch disk for unrelated files.
     */
    public List<DiffIndexEntry> sessionFileEntries(String sessionId, String filePath, boolean diffOnly) {
        if (sessionId == null || sessionId.isBlank() || filePath == null || filePath.isBlank()) {
            return List.of();
        }
        String resolvedId = resolveUniqueSessionId(sessionId);
        if (resolvedId == null) {
            return List.of();
        }
        ensureSecondaryIndexesSynced();
        Set<String> ids = idsBySessionKey.get(resolvedId);
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<DiffIndexEntry> matches = new ArrayList<>();
        for (String id : ids) {
            DiffIndexEntry e = entries.get(id);
            if (e == null) continue;
            if (!resolvedId.equals(e.getSessionId()) && !resolvedId.equals(e.getTranscriptId())) continue;
            String fp = e.getFilePath() != null && !e.getFilePath().isBlank() ? e.getFilePath() : "(unknown)";
            if (filePath.equals(fp)) {
                matches.add(e);
            }
        }
        matches.sort(Comparator.comparing(e -> e.getTimestamp() == null ? "" : e.getTimestamp()));
        List<DiffIndexEntry> hydrated = new ArrayList<>(matches.size());
        if (matches.size() >= PARALLEL_HYDRATE_THRESHOLD) {
            List<Future<DiffIndexEntry>> futures = new ArrayList<>(matches.size());
            for (DiffIndexEntry e : matches) {
                futures.add(CONTENT_SCAN_POOL.submit(() -> {
                    DiffIndexEntry full = hydrate(e, true);
                    return diffOnly ? stripRedundantRawStrings(full) : full;
                }));
            }
            for (int i = 0; i < futures.size(); i++) {
                try {
                    hydrated.add(futures.get(i).get());
                } catch (Exception ex) {
                    DiffIndexEntry fallback = hydrate(matches.get(i), true);
                    hydrated.add(diffOnly ? stripRedundantRawStrings(fallback) : fallback);
                }
            }
        } else {
            for (DiffIndexEntry e : matches) {
                DiffIndexEntry full = hydrate(e, true);
                hydrated.add(diffOnly ? stripRedundantRawStrings(full) : full);
            }
        }
        return enrichTitles(hydrated, false);
    }

    /** Monotonic catalog version incremented whenever diff index entries change. */
    public long getEntriesVersion() {
        return entriesVersion.get();
    }

    /**
     * Resolve an exact session/transcript ID, or a unique case-insensitive prefix (length &gt;= 6)
     * against known indexed sessions. Returns {@code null} when no session matches or prefix is ambiguous.
     */
    public String resolveUniqueSessionId(String sessionIdOrPrefix) {
        if (sessionIdOrPrefix == null || sessionIdOrPrefix.isBlank()) {
            return null;
        }
        String trimmed = sessionIdOrPrefix.trim();
        ensureSecondaryIndexesSynced();
        if (idsBySessionKey.containsKey(trimmed)) {
            return trimmed;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        for (String key : idsBySessionKey.keySet()) {
            if (key.equalsIgnoreCase(trimmed)) {
                return key;
            }
        }
        if (lower.length() < 6) {
            return null;
        }
        String unique = null;
        for (String key : idsBySessionKey.keySet()) {
            if (key.toLowerCase(Locale.ROOT).startsWith(lower)) {
                if (unique != null) {
                    return null; // ambiguous prefix
                }
                unique = key;
            }
        }
        return unique;
    }

    /**
     * List distinct models recorded on diff entries (e.g. from drafts or model-attributed edits).
     */
    public List<Map<String, Object>> listModels() {
        long ver = entriesVersion.get();
        VersionedValue<List<Map<String, Object>>> cached = cachedModels;
        if (cached != null && cached.version() == ver) {
            return cached.value();
        }
        final class ModelAcc {
            int entryCount;
            final Set<String> files = new HashSet<>();
            long totalAdded;
            long totalRemoved;
        }
        Map<String, ModelAcc> byModel = new HashMap<>();
        for (DiffIndexEntry e : entries.values()) {
            String model = e.getModel();
            if (model == null || model.isBlank()) continue;
            ModelAcc acc = byModel.computeIfAbsent(model, k -> new ModelAcc());
            acc.entryCount++;
            if (e.getFilePath() != null) acc.files.add(e.getFilePath());
            acc.totalAdded += e.getLinesAdded();
            acc.totalRemoved += e.getLinesRemoved();
        }

        List<Map<String, Object>> result = new ArrayList<>(byModel.size());
        for (Map.Entry<String, ModelAcc> entry : byModel.entrySet()) {
            ModelAcc acc = entry.getValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("model", entry.getKey());
            m.put("entryCount", acc.entryCount);
            m.put("fileCount", (long) acc.files.size());
            m.put("totalLinesAdded", acc.totalAdded);
            m.put("totalLinesRemoved", acc.totalRemoved);
            result.add(m);
        }
        result.sort(Comparator.comparingInt((Map<String, Object> m) -> (int) m.get("entryCount")).reversed());
        List<Map<String, Object>> immutable = List.copyOf(result);
        cachedModels = new VersionedValue<>(ver, immutable);
        return immutable;
    }

    /**
     * List distinct files touched in the index (optionally scoped to a project directory),
     * sorted by most recently edited first.
     */
    public List<Map<String, Object>> listFiles(String projectDirectory) {
        boolean hasProject = projectDirectory != null && !projectDirectory.isBlank();
        long ver = entriesVersion.get();
        if (!hasProject) {
            VersionedValue<List<Map<String, Object>>> cached = cachedFiles;
            if (cached != null && cached.version() == ver) {
                return cached.value();
            }
        }
        final class FileAcc {
            int entryCount;
            final Set<String> sessions = new HashSet<>();
            final Set<String> agents = new HashSet<>();
            long totalAdded;
            long totalRemoved;
            String lastTimestamp;
        }
        Map<String, FileAcc> byFile = new HashMap<>();
        for (DiffIndexEntry e : entries.values()) {
            String fp = e.getFilePath();
            if (fp == null || fp.isBlank()) continue;
            if (hasProject && !matchesProject(e, projectDirectory)) continue;
            FileAcc acc = byFile.computeIfAbsent(fp, k -> new FileAcc());
            acc.entryCount++;
            if (e.getSessionId() != null) acc.sessions.add(e.getSessionId());
            if (e.getAgent() != null) acc.agents.add(e.getAgent());
            acc.totalAdded += e.getLinesAdded();
            acc.totalRemoved += e.getLinesRemoved();
            String ts = e.getTimestamp();
            if (ts != null && (acc.lastTimestamp == null || ts.compareTo(acc.lastTimestamp) > 0)) {
                acc.lastTimestamp = ts;
            }
        }

        List<Map<String, Object>> result = new ArrayList<>(byFile.size());
        for (Map.Entry<String, FileAcc> entry : byFile.entrySet()) {
            FileAcc acc = entry.getValue();
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("filePath", entry.getKey());
            f.put("entryCount", acc.entryCount);
            f.put("sessionCount", (long) acc.sessions.size());
            f.put("agents", acc.agents);
            f.put("totalLinesAdded", acc.totalAdded);
            f.put("totalLinesRemoved", acc.totalRemoved);
            f.put("lastTimestamp", acc.lastTimestamp);
            result.add(f);
        }
        result.sort(Comparator.comparing((Map<String, Object> m) -> {
            Object ts = m.get("lastTimestamp");
            return ts == null ? "" : ts.toString();
        }).reversed());
        if (!hasProject) {
            List<Map<String, Object>> immutable = List.copyOf(result);
            cachedFiles = new VersionedValue<>(ver, immutable);
            return immutable;
        }
        return result;
    }

    /**
     * Get index statistics.
     */
    public Map<String, Object> getStats() {
        long ver = entriesVersion.get();
        VersionedValue<Map<String, Object>> cached = cachedStats;
        if (cached != null && cached.version() == ver) {
            Map<String, Object> copy = new LinkedHashMap<>(cached.value());
            copy.put("indexing", isIndexing());
            return copy;
        }
        long totalAdded = 0L;
        long totalRemoved = 0L;
        Set<String> uniqueFiles = new HashSet<>();
        Set<String> uniqueProjects = new HashSet<>();
        Map<String, Long> byAgent = new HashMap<>();
        Map<String, Long> bySource = new HashMap<>();
        Map<String, Long> byDiffType = new HashMap<>();
        Map<String, Long> byModel = new HashMap<>();
        int totalEntries = 0;

        for (DiffIndexEntry e : entries.values()) {
            totalEntries++;
            totalAdded += e.getLinesAdded();
            totalRemoved += e.getLinesRemoved();
            uniqueFiles.add(e.getFilePath());
            if (e.getProjectDirectory() != null) uniqueProjects.add(e.getProjectDirectory());
            if (e.getAgent() != null) byAgent.merge(e.getAgent(), 1L, Long::sum);
            if (e.getSource() != null) bySource.merge(e.getSource(), 1L, Long::sum);
            if (e.getDiffType() != null) byDiffType.merge(e.getDiffType(), 1L, Long::sum);
            if (e.getModel() != null) byModel.merge(e.getModel(), 1L, Long::sum);
        }

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("totalEntries", totalEntries);
        stats.put("indexing", isIndexing());
        stats.put("totalLinesAdded", totalAdded);
        stats.put("totalLinesRemoved", totalRemoved);
        stats.put("uniqueFiles", (long) uniqueFiles.size());
        stats.put("uniqueProjects", (long) uniqueProjects.size());
        stats.put("byAgent", byAgent);
        stats.put("bySource", bySource);
        stats.put("byDiffType", byDiffType);
        stats.put("byModel", byModel);
        cachedStats = new VersionedValue<>(ver, Collections.unmodifiableMap(new LinkedHashMap<>(stats)));
        return stats;
    }

    public boolean isIndexing() {
        return indexing.get() || loading.get();
    }

    // ── Persistence ─────────────────────────────────────────────────────────

    private boolean persist(DiffIndexEntry entry) {
        try {
            Files.createDirectories(indexDir);
            Path file = indexDir.resolve(entry.getId() + ".json");
            // Write-then-rename so a process rescanning the directory never parses a partial file.
            Path partial = indexDir.resolve(entry.getId() + ".json.partial");
            mapper.writeValue(partial.toFile(), entry);
            moveReplacing(partial, file);
            return true;
        } catch (IOException e) {
            log.error("Failed to persist diff index entry {}: {}", entry.getId(), e.getMessage());
            return false;
        }
    }

    private void loadExisting() {
        long startNs = System.nanoTime();
        synchronized (catalogLock) {
            CatalogMeta meta = readCatalogMeta();
            if (meta != null && meta.version() == CATALOG_VERSION && Files.isRegularFile(catalogFile)) {
                CatalogReadResult read = readCatalogFromOffset(0L, true, false);
                if (read.valid()) {
                    loadSkippedFileIdsLocked();
                    catalogByteOffset = read.newOffset();
                    catalogBootstrapped = true;
                    String currentDirMtime = readDirMtimeString();
                    lastSyncedDirMtime = currentDirMtime;
                    boolean dirUnchanged = currentDirMtime != null
                            && currentDirMtime.equals(meta.dirMtime())
                            && !isRacyDirMtime(currentDirMtime, entries.size() + skippedFileIds.size());
                    boolean catalogMatchesMeta = read.newOffset() == meta.catalogBytes();

                    ScanResult delta = new ScanResult(List.of(), List.of());
                    if (!dirUnchanged || !catalogMatchesMeta) {
                        delta = scanMissingJsonFiles();
                        if (!delta.added().isEmpty()) {
                            appendBatchToCatalogLocked(delta.added());
                        }
                        if (!delta.skippedIds().isEmpty()) {
                            appendSkippedFileIdsLocked(delta.skippedIds());
                        }
                    }

                    if (read.linesRead() > entries.size() + CATALOG_COMPACT_MIN_EXCESS
                            && read.linesRead() > (long) (entries.size() * 1.25)) {
                        rewriteCatalogSnapshotLocked();
                    } else if (!delta.added().isEmpty() || !delta.skippedIds().isEmpty()
                            || !dirUnchanged || !catalogMatchesMeta) {
                        writeCatalogMetaLocked();
                    }

                    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                    log.debug("DiffIndexService loaded {} entries from catalog ({} delta, {} skipped) in {} ms",
                            entries.size(), delta.added().size(), skippedFileIds.size(), elapsedMs);
                    return;
                }
                log.warn("Diff index catalog at {} was corrupt; rebuilding from JSON entry files", catalogFile);
                entries.clear();
                entriesVersion.incrementAndGet();
                skippedFileIds.clear();
                clearSecondaryIndexes();
                catalogByteOffset = 0L;
            }

            skippedFileIds.clear();
            ScanResult bootstrapped = scanMissingJsonFiles();
            catalogBootstrapped = true;
            rewriteCatalogSnapshotLocked();
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            log.info("DiffIndexService cold-bootstrapped {} entries ({} empty/skipped files) and wrote catalog in {} ms",
                    bootstrapped.added().size(), bootstrapped.skippedIds().size(), elapsedMs);
        }
    }

    /**
     * Load entries written by other processes since this instance last synced.
     *
     * <p>Fast path uses two {@code stat()} calls (catalog size + directory mtime) and seek-reads
     * only newly appended lines from {@code _catalog.jsonl}. Falls back to a missing-ID directory
     * scan only when external writers modified {@code indexDir} without updating the catalog.</p>
     */
    public void loadNewFromDisk() {
        if (loading.get() || !Files.isDirectory(indexDir)) return;
        synchronized (catalogLock) {
            if (!catalogBootstrapped) {
                scanMissingJsonFiles();
                return;
            }
            boolean catalogRead = false;
            long currentCatalogSize = -1L;
            try {
                if (Files.isRegularFile(catalogFile)) {
                    currentCatalogSize = Files.size(catalogFile);
                    if (currentCatalogSize > catalogByteOffset) {
                        CatalogReadResult tail = readCatalogFromOffset(catalogByteOffset, false, true);
                        if (tail.valid()) {
                            catalogByteOffset = tail.newOffset();
                            catalogRead = true;
                        } else {
                            CatalogReadResult full = readCatalogFromOffset(0L, false, true);
                            if (full.valid()) {
                                catalogByteOffset = full.newOffset();
                                catalogRead = true;
                            }
                        }
                    } else if (currentCatalogSize < catalogByteOffset) {
                        // Another process compacted or rewrote the catalog.
                        CatalogReadResult full = readCatalogFromOffset(0L, false, true);
                        if (full.valid()) {
                            catalogByteOffset = full.newOffset();
                            catalogRead = true;
                        }
                    }
                }
            } catch (IOException e) {
                log.debug("Failed reading diff catalog delta at {}: {}", catalogFile, e.getMessage());
            }

            int knownFileCount = entries.size() + skippedFileIds.size();
            String currentDirMtime = readDirMtimeString();
            if (!catalogRead
                    && currentCatalogSize == catalogByteOffset
                    && currentDirMtime != null
                    && currentDirMtime.equals(lastSyncedDirMtime)
                    && !isRacyDirMtime(currentDirMtime, knownFileCount)) {
                return;
            }

            CatalogMeta meta = readCatalogMeta();
            boolean accountedForByCatalog = meta != null
                    && meta.version() == CATALOG_VERSION
                    && currentDirMtime != null
                    && currentDirMtime.equals(meta.dirMtime())
                    && catalogByteOffset >= meta.catalogBytes()
                    && (catalogRead || !isRacyDirMtime(currentDirMtime, knownFileCount));
            if (accountedForByCatalog) {
                lastSyncedDirMtime = currentDirMtime;
                return;
            }

            ScanResult delta = scanMissingJsonFiles();
            if (!delta.added().isEmpty()) {
                appendBatchToCatalogLocked(delta.added());
            }
            if (!delta.skippedIds().isEmpty()) {
                appendSkippedFileIdsLocked(delta.skippedIds());
            }
            if (!delta.added().isEmpty() || !delta.skippedIds().isEmpty()
                    || (meta != null && currentDirMtime != null && !currentDirMtime.equals(meta.dirMtime()))) {
                writeCatalogMetaLocked();
            } else {
                lastSyncedDirMtime = currentDirMtime;
            }
        }
    }

    private ScanResult scanMissingJsonFiles() {
        if (!Files.isDirectory(indexDir)) {
            return new ScanResult(List.of(), List.of());
        }
        List<Path> missing = new ArrayList<>();
        try (Stream<Path> files = Files.list(indexDir)) {
            files.forEach(p -> {
                String name = p.getFileName().toString();
                if (name.endsWith(".json")) {
                    String id = stripJson(name);
                    if (!entries.containsKey(id) && !skippedFileIds.contains(id)) {
                        missing.add(p);
                    }
                }
            });
        } catch (IOException e) {
            log.warn("Could not scan diff index directory {}: {}", indexDir, e.getMessage());
            return new ScanResult(List.of(), List.of());
        }
        if (missing.isEmpty()) {
            return new ScanResult(List.of(), List.of());
        }

        List<DiffIndexEntry> parsed;
        List<String> newlySkipped;
        if (missing.size() < PARALLEL_LOAD_THRESHOLD) {
            parsed = new ArrayList<>(missing.size());
            newlySkipped = new ArrayList<>();
            for (Path p : missing) {
                DiffIndexEntry entry = readMetadataSafe(p);
                if (entry != null) {
                    parsed.add(entry);
                } else {
                    newlySkipped.add(stripJson(p.getFileName().toString()));
                }
            }
        } else {
            ScanResult parallel = parseMetadataInParallel(missing);
            parsed = parallel.added();
            newlySkipped = parallel.skippedIds();
        }

        List<DiffIndexEntry> added = new ArrayList<>(parsed.size());
        for (DiffIndexEntry entry : parsed) {
            if (entries.putIfAbsent(entry.getId(), entry) == null) {
                skippedFileIds.remove(entry.getId());
                indexEntrySecondary(entry);
                added.add(entry);
            }
        }
        if (!added.isEmpty()) {
            entriesVersion.incrementAndGet();
        }
        List<String> recordedSkipped = new ArrayList<>(newlySkipped.size());
        for (String skippedId : newlySkipped) {
            if (!entries.containsKey(skippedId) && skippedFileIds.add(skippedId)) {
                recordedSkipped.add(skippedId);
            }
        }
        return new ScanResult(added, recordedSkipped);
    }

    private ScanResult parseMetadataInParallel(List<Path> files) {
        int threads = Math.min(MAX_LOADER_THREADS, Math.max(2, Runtime.getRuntime().availableProcessors()));
        AtomicInteger threadId = new AtomicInteger(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "diff-index-loader-" + threadId.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        AtomicInteger cursor = new AtomicInteger(0);
        int total = files.size();
        try {
            List<Future<ScanResult>> futures = new ArrayList<>(threads);
            for (int w = 0; w < threads; w++) {
                futures.add(pool.submit(() -> {
                    List<DiffIndexEntry> localAdded = new ArrayList<>(Math.max(16, total / threads));
                    List<String> localSkipped = new ArrayList<>();
                    while (true) {
                        int idx = cursor.getAndIncrement();
                        if (idx >= total) {
                            break;
                        }
                        Path p = files.get(idx);
                        DiffIndexEntry entry = readMetadataSafe(p);
                        if (entry != null) {
                            localAdded.add(entry);
                        } else {
                            localSkipped.add(stripJson(p.getFileName().toString()));
                        }
                    }
                    return new ScanResult(localAdded, localSkipped);
                }));
            }
            List<DiffIndexEntry> mergedAdded = new ArrayList<>();
            List<String> mergedSkipped = new ArrayList<>();
            for (Future<ScanResult> f : futures) {
                ScanResult part = f.get();
                mergedAdded.addAll(part.added());
                mergedSkipped.addAll(part.skippedIds());
            }
            return new ScanResult(mergedAdded, mergedSkipped);
        } catch (Exception e) {
            log.warn("Parallel diff index load interrupted ({}); falling back to sequential scan", e.getMessage());
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            List<DiffIndexEntry> fallbackAdded = new ArrayList<>();
            List<String> fallbackSkipped = new ArrayList<>();
            for (Path p : files) {
                DiffIndexEntry entry = readMetadataSafe(p);
                if (entry != null) {
                    fallbackAdded.add(entry);
                } else {
                    fallbackSkipped.add(stripJson(p.getFileName().toString()));
                }
            }
            return new ScanResult(fallbackAdded, fallbackSkipped);
        } finally {
            pool.shutdownNow();
        }
    }

    private DiffIndexEntry readMetadataSafe(Path p) {
        try {
            DiffIndexEntry entry = readMetadataFromDisk(p);
            if (entry == null || entry.getId() == null || entry.getId().isBlank()) {
                log.debug("Skipping diff index entry without an id: {}", p);
                return null;
            }
            return entry;
        } catch (IOException e) {
            log.debug("Failed to load index entry from {}: {}", p, e.getMessage());
            return null;
        }
    }

    private CatalogReadResult readCatalogFromOffset(long startOffset, boolean strict, boolean evictCacheOnUpdate) {
        int linesRead = 0;
        long lineEndOffset = startOffset;
        try (FileChannel ch = FileChannel.open(catalogFile, StandardOpenOption.READ)) {
            long size = ch.size();
            if (startOffset > size) {
                return new CatalogReadResult(false, startOffset, 0);
            }
            if (startOffset == size) {
                return new CatalogReadResult(true, startOffset, 0);
            }
            ch.position(startOffset);
            byte[] buf = new byte[65536];
            ByteBuffer bb = ByteBuffer.wrap(buf);
            ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(512);
            long chunkFilePos = startOffset;
            int readBytes;
            while ((readBytes = ch.read(bb)) != -1) {
                if (readBytes == 0) {
                    continue;
                }
                int segStart = 0;
                for (int i = 0; i < readBytes; i++) {
                    if (buf[i] == '\n') {
                        String line;
                        if (lineBuf.size() == 0) {
                            int len = i - segStart;
                            if (len > 0 && buf[segStart + len - 1] == '\r') {
                                len--;
                            }
                            line = len == 0 ? "" : new String(buf, segStart, len, StandardCharsets.UTF_8);
                        } else {
                            lineBuf.write(buf, segStart, i - segStart);
                            byte[] raw = lineBuf.toByteArray();
                            lineBuf.reset();
                            int len = raw.length;
                            if (len > 0 && raw[len - 1] == '\r') {
                                len--;
                            }
                            line = len == 0 ? "" : new String(raw, 0, len, StandardCharsets.UTF_8);
                        }
                        lineEndOffset = chunkFilePos + i + 1;
                        segStart = i + 1;
                        if (!line.isBlank()) {
                            DiffIndexEntry entry = catalogEntryReader.readValue(line);
                            if (entry == null || entry.getId() == null || entry.getId().isBlank()) {
                                return new CatalogReadResult(false, startOffset, linesRead);
                            }
                            DiffIndexEntry meta = metadataOnly(entry);
                            boolean existed = entries.containsKey(meta.getId());
                            registerEntry(meta);
                            if (evictCacheOnUpdate && existed) {
                                evictContentCacheEntry(meta.getId());
                            }
                            linesRead++;
                        }
                    }
                }
                if (segStart < readBytes) {
                    lineBuf.write(buf, segStart, readBytes - segStart);
                }
                chunkFilePos += readBytes;
                bb.clear();
            }
            if (lineBuf.size() > 0) {
                String trailing = lineBuf.toString(StandardCharsets.UTF_8);
                if (!trailing.isBlank() && strict) {
                    return new CatalogReadResult(false, startOffset, linesRead);
                }
            }
            return new CatalogReadResult(true, lineEndOffset, linesRead);
        } catch (IOException e) {
            log.debug("Failed parsing diff catalog {} at offset {}: {}", catalogFile, startOffset, e.getMessage());
            return new CatalogReadResult(false, startOffset, linesRead);
        }
    }

    private void appendBatchToCatalog(List<DiffIndexEntry> batch) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        synchronized (catalogLock) {
            appendBatchToCatalogLocked(batch);
        }
    }

    private void appendBatchToCatalogLocked(List<DiffIndexEntry> batch) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        // Do not create a partial catalog if no complete catalog has been bootstrapped yet.
        if (!catalogBootstrapped && !Files.isRegularFile(catalogMetaFile)) {
            return;
        }
        try {
            Files.createDirectories(indexDir);
            StringBuilder sb = new StringBuilder(batch.size() * 256);
            for (DiffIndexEntry entry : batch) {
                sb.append(compactMapper.writeValueAsString(metadataOnly(entry))).append('\n');
            }
            byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
            long sizeBefore = Files.isRegularFile(catalogFile) ? Files.size(catalogFile) : 0L;
            try (FileChannel ch = FileChannel.open(catalogFile,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                ByteBuffer buf = ByteBuffer.wrap(bytes);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
            }
            if (catalogBootstrapped && sizeBefore == catalogByteOffset) {
                catalogByteOffset = sizeBefore + bytes.length;
            }
            writeCatalogMetaLocked();
        } catch (IOException e) {
            log.debug("Failed appending {} entries to diff catalog {}: {}", batch.size(), catalogFile, e.getMessage());
        }
    }

    private void rewriteCatalogSnapshotLocked() {
        Path tmp = indexDir.resolve(CATALOG_FILE_NAME + ".tmp");
        try {
            Files.createDirectories(indexDir);
            try (BufferedWriter writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                for (DiffIndexEntry entry : entries.values()) {
                    writer.write(compactMapper.writeValueAsString(metadataOnly(entry)));
                    writer.newLine();
                }
            }
            moveReplacing(tmp, catalogFile);
            rewriteSkippedFileIdsLocked();
            catalogByteOffset = Files.size(catalogFile);
            writeCatalogMetaLocked();
        } catch (IOException e) {
            log.debug("Failed writing diff catalog snapshot {}: {}", catalogFile, e.getMessage());
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // best effort cleanup
            }
        }
    }

    private void loadSkippedFileIdsLocked() {
        skippedFileIds.clear();
        if (!Files.isRegularFile(catalogSkipFile)) {
            return;
        }
        try (BufferedReader reader = Files.newBufferedReader(catalogSkipFile, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isEmpty()) {
                    skippedFileIds.add(line);
                }
            }
        } catch (IOException e) {
            log.debug("Failed reading skipped diff index ids {}: {}", catalogSkipFile, e.getMessage());
        }
    }

    private void appendSkippedFileIdsLocked(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        try {
            StringBuilder sb = new StringBuilder(ids.size() * 16);
            for (String id : ids) {
                sb.append(id).append('\n');
            }
            byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
            try (FileChannel ch = FileChannel.open(catalogSkipFile,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                ByteBuffer buf = ByteBuffer.wrap(bytes);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
            }
        } catch (IOException e) {
            log.debug("Failed appending {} skipped diff ids to {}: {}", ids.size(), catalogSkipFile, e.getMessage());
        }
    }

    private void rewriteSkippedFileIdsLocked() {
        if (skippedFileIds.isEmpty()) {
            try {
                Files.deleteIfExists(catalogSkipFile);
            } catch (IOException ignored) {
                // best effort
            }
            return;
        }
        Path tmp = indexDir.resolve(CATALOG_SKIP_FILE_NAME + ".tmp");
        try {
            try (BufferedWriter writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                for (String id : skippedFileIds) {
                    writer.write(id);
                    writer.newLine();
                }
            }
            moveReplacing(tmp, catalogSkipFile);
        } catch (IOException e) {
            log.debug("Failed writing skipped diff ids {}: {}", catalogSkipFile, e.getMessage());
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // best effort
            }
        }
    }

    private void writeCatalogMetaLocked() {
        try {
            // Create before reading indexDir mtime so the subsequent in-place overwrite
            // updates only _catalog.meta's inode mtime and leaves indexDir's mtime unchanged.
            if (!Files.exists(catalogMetaFile)) {
                Files.createFile(catalogMetaFile);
            }
            String dirMtime = readDirMtimeString();
            long catalogBytes = Files.isRegularFile(catalogFile) ? Files.size(catalogFile) : 0L;
            String content = "version=" + CATALOG_VERSION + "\n"
                    + "dirMtime=" + (dirMtime == null ? "" : dirMtime) + "\n"
                    + "catalogBytes=" + catalogBytes + "\n";
            Files.writeString(catalogMetaFile, content, StandardCharsets.UTF_8,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            lastSyncedDirMtime = dirMtime;
        } catch (IOException e) {
            log.debug("Failed writing diff catalog meta {}: {}", catalogMetaFile, e.getMessage());
        }
    }

    private CatalogMeta readCatalogMeta() {
        if (!Files.isRegularFile(catalogMetaFile)) {
            return null;
        }
        try {
            int version = -1;
            String dirMtime = null;
            long catalogBytes = -1L;
            for (String line : Files.readAllLines(catalogMetaFile, StandardCharsets.UTF_8)) {
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String key = line.substring(0, eq).trim();
                String val = line.substring(eq + 1).trim();
                switch (key) {
                    case "version" -> version = Integer.parseInt(val);
                    case "dirMtime" -> dirMtime = val;
                    case "catalogBytes" -> catalogBytes = Long.parseLong(val);
                    default -> { }
                }
            }
            if (version <= 0 || dirMtime == null || dirMtime.isEmpty() || catalogBytes < 0L) {
                return null;
            }
            return new CatalogMeta(version, dirMtime, catalogBytes);
        } catch (Exception e) {
            log.debug("Failed reading diff catalog meta {}: {}", catalogMetaFile, e.getMessage());
            return null;
        }
    }

    private String readDirMtimeString() {
        try {
            return Files.getLastModifiedTime(indexDir).toInstant().toString();
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean isRacyDirMtime(String dirMtimeIso, int entryCount) {
        if (entryCount >= RACY_SCAN_MAX_ENTRIES || dirMtimeIso == null || dirMtimeIso.isEmpty()) {
            return false;
        }
        try {
            long mtimeMs = Instant.parse(dirMtimeIso).toEpochMilli();
            return Math.abs(System.currentTimeMillis() - mtimeMs) < RACY_MTIME_WINDOW_MS;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isSmallDirectory(Path dir, int maxEntries) {
        int count = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path ignored : stream) {
                if (++count >= maxEntries) {
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            return true;
        }
    }

    private static void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void registerEntry(DiffIndexEntry entry) {
        if (entry == null || entry.getId() == null) {
            return;
        }
        entries.put(entry.getId(), entry);
        entriesVersion.incrementAndGet();
        skippedFileIds.remove(entry.getId());
        indexEntrySecondary(entry);
    }

    private void indexEntrySecondary(DiffIndexEntry entry) {
        String id = entry.getId();
        if (id == null) {
            return;
        }
        String fp = entry.getSessionFingerprint();
        if (fp != null && !fp.isBlank()) {
            idsBySessionFingerprint.computeIfAbsent(fp, k -> ConcurrentHashMap.newKeySet()).add(id);
        }
        String sid = entry.getSessionId();
        if (sid != null && !sid.isBlank()) {
            idsBySessionKey.computeIfAbsent(sid, k -> ConcurrentHashMap.newKeySet()).add(id);
        }
        String tid = entry.getTranscriptId();
        if (tid != null && !tid.isBlank() && !tid.equals(sid)) {
            idsBySessionKey.computeIfAbsent(tid, k -> ConcurrentHashMap.newKeySet()).add(id);
        }
        indexedEntryCount = entries.size();
    }

    private void clearSecondaryIndexes() {
        synchronized (secondaryIndexLock) {
            idsBySessionFingerprint.clear();
            idsBySessionKey.clear();
            indexedEntryCount = 0;
        }
    }

    private void ensureSecondaryIndexesSynced() {
        if (indexedEntryCount == entries.size()) {
            return;
        }
        synchronized (secondaryIndexLock) {
            if (indexedEntryCount == entries.size()) {
                return;
            }
            idsBySessionFingerprint.clear();
            idsBySessionKey.clear();
            for (DiffIndexEntry e : entries.values()) {
                String id = e.getId();
                if (id == null) continue;
                if (e.getSessionFingerprint() != null && !e.getSessionFingerprint().isBlank()) {
                    idsBySessionFingerprint.computeIfAbsent(e.getSessionFingerprint(),
                            k -> ConcurrentHashMap.newKeySet()).add(id);
                }
                if (e.getSessionId() != null && !e.getSessionId().isBlank()) {
                    idsBySessionKey.computeIfAbsent(e.getSessionId(),
                            k -> ConcurrentHashMap.newKeySet()).add(id);
                }
                if (e.getTranscriptId() != null && !e.getTranscriptId().isBlank()
                        && !e.getTranscriptId().equals(e.getSessionId())) {
                    idsBySessionKey.computeIfAbsent(e.getTranscriptId(),
                            k -> ConcurrentHashMap.newKeySet()).add(id);
                }
            }
            indexedEntryCount = entries.size();
        }
    }

    private void evictContentCacheEntry(String id) {
        if (id == null) {
            return;
        }
        synchronized (contentCacheLock) {
            CachedContent removed = contentCache.remove(id);
            if (removed != null) {
                contentCacheBytes = Math.max(0L, contentCacheBytes - removed.approxBytes());
            }
        }
    }

    /**
     * Stream-parse only metadata fields from an entry JSON file, skipping large diff payload strings
     * (oldString, newString, unifiedDiff) without materializing them on the Java heap.
     */
    private DiffIndexEntry readMetadataFromDisk(Path file) throws IOException {
        try (JsonParser parser = mapper.getFactory().createParser(file.toFile())) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return null;
            }
            DiffIndexEntry entry = new DiffIndexEntry();
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String field = parser.currentName();
                JsonToken value = parser.nextToken();
                if (field == null || value == JsonToken.VALUE_NULL) {
                    continue;
                }
                switch (field) {
                    case "id" -> entry.setId(parser.getValueAsString());
                    case "agent" -> entry.setAgent(parser.getValueAsString());
                    case "source" -> entry.setSource(parser.getValueAsString());
                    case "sessionId" -> entry.setSessionId(parser.getValueAsString());
                    case "sessionFingerprint" -> entry.setSessionFingerprint(parser.getValueAsString());
                    case "sourceCallId" -> entry.setSourceCallId(parser.getValueAsString());
                    case "transcriptId" -> entry.setTranscriptId(parser.getValueAsString());
                    case "projectDirectory" -> entry.setProjectDirectory(parser.getValueAsString());
                    case "filePath" -> entry.setFilePath(parser.getValueAsString());
                    case "toolName" -> entry.setToolName(parser.getValueAsString());
                    case "diffType" -> entry.setDiffType(parser.getValueAsString());
                    case "timestamp" -> entry.setTimestamp(parser.getValueAsString());
                    case "linesAdded" -> entry.setLinesAdded(parser.getValueAsLong());
                    case "linesRemoved" -> entry.setLinesRemoved(parser.getValueAsLong());
                    case "model" -> entry.setModel(parser.getValueAsString());
                    case "draftId" -> entry.setDraftId(parser.getValueAsString());
                    case "commitId" -> entry.setCommitId(parser.getValueAsString());
                    case "conversationTitle" -> entry.setConversationTitle(parser.getValueAsString());
                    // Skip large diff bodies without allocating Strings on startup/rescan.
                    case "oldString", "newString", "unifiedDiff" -> parser.skipChildren();
                    default -> parser.skipChildren();
                }
            }
            return entry;
        }
    }

    private static boolean hasContent(DiffIndexEntry entry) {
        return entry.getOldString() != null
                || entry.getNewString() != null
                || entry.getUnifiedDiff() != null;
    }

    private static DiffIndexEntry metadataOnly(DiffIndexEntry e) {
        if (e == null || !hasContent(e)) {
            return e;
        }
        return DiffIndexEntry.builder()
                .id(e.getId())
                .agent(e.getAgent())
                .source(e.getSource())
                .sessionId(e.getSessionId())
                .sessionFingerprint(e.getSessionFingerprint())
                .sourceCallId(e.getSourceCallId())
                .transcriptId(e.getTranscriptId())
                .projectDirectory(e.getProjectDirectory())
                .filePath(e.getFilePath())
                .toolName(e.getToolName())
                .diffType(e.getDiffType())
                .timestamp(e.getTimestamp())
                .linesAdded(e.getLinesAdded())
                .linesRemoved(e.getLinesRemoved())
                .model(e.getModel())
                .draftId(e.getDraftId())
                .commitId(e.getCommitId())
                .conversationTitle(e.getConversationTitle())
                .build();
    }

    private static DiffIndexEntry withContent(DiffIndexEntry meta, CachedContent content) {
        return DiffIndexEntry.builder()
                .id(meta.getId())
                .agent(meta.getAgent())
                .source(meta.getSource())
                .sessionId(meta.getSessionId())
                .sessionFingerprint(meta.getSessionFingerprint())
                .sourceCallId(meta.getSourceCallId())
                .transcriptId(meta.getTranscriptId())
                .projectDirectory(meta.getProjectDirectory())
                .filePath(meta.getFilePath())
                .toolName(meta.getToolName())
                .diffType(meta.getDiffType())
                .oldString(content.oldString())
                .newString(content.newString())
                .unifiedDiff(content.unifiedDiff())
                .timestamp(meta.getTimestamp())
                .linesAdded(meta.getLinesAdded())
                .linesRemoved(meta.getLinesRemoved())
                .model(meta.getModel())
                .draftId(meta.getDraftId())
                .commitId(meta.getCommitId())
                .conversationTitle(meta.getConversationTitle())
                .build();
    }

    private List<DiffIndexEntry> enrichTitles(List<DiffIndexEntry> list, boolean allowAdapterLookup) {
        if (list == null || list.isEmpty()) {
            return list;
        }
        Map<String, String> perSessionTitle = new HashMap<>();
        int adapterLookups = 0;
        List<DiffIndexEntry> out = new ArrayList<>(list.size());
        for (DiffIndexEntry e : list) {
            if (e == null || ConversationTitleResolver.isUsableTitle(e.getConversationTitle(), e.getSessionId())
                    || e.getSessionId() == null || e.getSessionId().isBlank()) {
                out.add(e);
                continue;
            }
            String sid = e.getSessionId();
            String resolved;
            if (perSessionTitle.containsKey(sid)) {
                resolved = perSessionTitle.get(sid);
            } else {
                boolean doLookup = allowAdapterLookup && adapterLookups < 10;
                if (doLookup) adapterLookups++;
                List<String> hints = e.getSource() != null ? List.of(e.getSource()) : List.of();
                resolved = titleResolver.resolveTitle(sid, hints, doLookup);
                perSessionTitle.put(sid, resolved);
            }
            out.add(withConversationTitle(e, resolved));
        }
        return out;
    }

    private DiffIndexEntry enrichTitle(DiffIndexEntry e, boolean allowAdapterLookup) {
        if (e == null || ConversationTitleResolver.isUsableTitle(e.getConversationTitle(), e.getSessionId())
                || e.getSessionId() == null || e.getSessionId().isBlank()) {
            return e;
        }
        List<String> hints = e.getSource() != null ? List.of(e.getSource()) : List.of();
        String resolved = titleResolver.resolveTitle(e.getSessionId(), hints, allowAdapterLookup);
        return withConversationTitle(e, resolved);
    }

    private DiffIndexEntry withConversationTitle(DiffIndexEntry e, String title) {
        if (e == null || title == null || title.isBlank()) {
            return e;
        }
        if (e.getId() != null && entries.get(e.getId()) == e) {
            return DiffIndexEntry.builder()
                    .id(e.getId())
                    .agent(e.getAgent())
                    .source(e.getSource())
                    .sessionId(e.getSessionId())
                    .sessionFingerprint(e.getSessionFingerprint())
                    .sourceCallId(e.getSourceCallId())
                    .transcriptId(e.getTranscriptId())
                    .projectDirectory(e.getProjectDirectory())
                    .filePath(e.getFilePath())
                    .toolName(e.getToolName())
                    .diffType(e.getDiffType())
                    .oldString(e.getOldString())
                    .newString(e.getNewString())
                    .unifiedDiff(e.getUnifiedDiff())
                    .timestamp(e.getTimestamp())
                    .linesAdded(e.getLinesAdded())
                    .linesRemoved(e.getLinesRemoved())
                    .model(e.getModel())
                    .draftId(e.getDraftId())
                    .commitId(e.getCommitId())
                    .conversationTitle(title)
                    .build();
        }
        e.setConversationTitle(title);
        return e;
    }

    private void cacheContent(DiffIndexEntry full) {
        if (full == null || full.getId() == null) return;
        CachedContent content = CachedContent.of(full);
        synchronized (contentCacheLock) {
            CachedContent prior = contentCache.remove(full.getId());
            if (prior != null) {
                contentCacheBytes = Math.max(0L, contentCacheBytes - prior.approxBytes());
            }
            if (content.approxBytes() > CONTENT_CACHE_MAX_BYTES / 2) {
                return;
            }
            contentCache.put(full.getId(), content);
            contentCacheBytes += content.approxBytes();
            evictContentCacheLocked();
        }
    }

    private void evictContentCacheLocked() {
        Iterator<Map.Entry<String, CachedContent>> it = contentCache.entrySet().iterator();
        while ((contentCache.size() > CONTENT_CACHE_MAX_ENTRIES || contentCacheBytes > CONTENT_CACHE_MAX_BYTES)
                && it.hasNext()) {
            CachedContent removed = it.next().getValue();
            it.remove();
            contentCacheBytes = Math.max(0L, contentCacheBytes - removed.approxBytes());
        }
    }

    private DiffIndexEntry hydrate(DiffIndexEntry meta, boolean cacheResult) {
        if (meta == null || hasContent(meta) || meta.getId() == null || meta.getId().isBlank()) {
            return meta;
        }
        synchronized (contentCacheLock) {
            CachedContent cached = contentCache.get(meta.getId());
            if (cached != null) {
                return withContent(meta, cached);
            }
        }
        Path file = indexDir.resolve(meta.getId() + ".json");
        if (!Files.isRegularFile(file)) {
            return meta;
        }
        try {
            DiffIndexEntry full = mapper.readValue(file.toFile(), DiffIndexEntry.class);
            if (full == null) {
                return meta;
            }
            if (cacheResult) {
                cacheContent(full);
            }
            return full;
        } catch (IOException e) {
            log.debug("Failed to hydrate diff index entry {}: {}", meta.getId(), e.getMessage());
            return meta;
        }
    }

    private static String stripJson(String fileName) {
        return fileName.substring(0, fileName.length() - ".json".length());
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private boolean isFileEditTool(String toolName) {
        return EDIT_TOOL_NAMES.contains(toolName);
    }

    private String normalizeToolName(String toolName) {
        if (toolName == null) return "";
        // Strip MCP prefixes like "mcp__kompile__edit"
        if (toolName.contains("__")) {
            String[] parts = toolName.split("__");
            return parts[parts.length - 1].toLowerCase();
        }
        int dot = toolName.lastIndexOf('.');
        return toolName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private String extractFilePath(JsonNode input) {
        for (String field : new String[]{"file_path", "filePath", "path", "file", "filename", "target_file"}) {
            JsonNode node = input.path(field);
            if (node.isTextual() && !node.asText().isBlank()) {
                return node.asText();
            }
        }
        return null;
    }

    private String textField(JsonNode input, String... candidates) {
        for (String field : candidates) {
            JsonNode node = input.path(field);
            if (node.isTextual()) return node.asText();
        }
        return null;
    }

    private boolean matchesProject(DiffIndexEntry entry, String projectDir) {
        if (entry.getProjectDirectory() == null) return false;
        // Match by exact path or by project directory name
        return entry.getProjectDirectory().equals(projectDir)
                || entry.getProjectDirectory().endsWith("/" + projectDir)
                || entry.getProjectDirectory().contains(projectDir);
    }

    private boolean matchesContent(DiffIndexEntry entry, String query) {
        String q = query.toLowerCase();
        if (entry.getFilePath() != null && entry.getFilePath().toLowerCase().contains(q)) return true;
        if (entry.getOldString() != null && entry.getOldString().toLowerCase().contains(q)) return true;
        if (entry.getNewString() != null && entry.getNewString().toLowerCase().contains(q)) return true;
        if (entry.getUnifiedDiff() != null && entry.getUnifiedDiff().toLowerCase().contains(q)) return true;
        return false;
    }

    private String buildEditDiff(String filePath, String oldStr, String newStr) {
        StringBuilder sb = new StringBuilder();
        sb.append("--- a/").append(filePath).append("\n");
        sb.append("+++ b/").append(filePath).append("\n");
        String[] oldLines = oldStr.split("\n", -1);
        String[] newLines = newStr.split("\n", -1);
        sb.append("@@ -1,").append(oldLines.length).append(" +1,").append(newLines.length).append(" @@\n");
        for (String line : oldLines) {
            sb.append("-").append(line).append("\n");
        }
        for (String line : newLines) {
            sb.append("+").append(line).append("\n");
        }
        return sb.toString();
    }

    private int countDiffLines(String diff, String prefix) {
        if (diff == null) return 0;
        return (int) diff.lines()
                .filter(line -> line.startsWith(prefix) && !line.startsWith(prefix + prefix))
                .count();
    }

}

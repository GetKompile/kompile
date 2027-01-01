package ai.kompile.app.web.controllers;

import ai.kompile.cli.common.ChatWorkspaceStore;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.WebChatContext;
import ai.kompile.cli.common.chat.SessionChannelInbox;
import ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention;
import ai.kompile.cli.common.chat.sources.ChatAdapterSupport;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.RichTurn;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.SessionLiveState;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.SessionMetadata;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.ToolCallDetailView;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.ToolCallView;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.CliLiveEventLog;
import ai.kompile.cli.common.chat.sources.ExternalVendorPathsStore;
import ai.kompile.cli.common.chat.sources.adapters.KompileAdapter;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** CLI project selection only. Never changes the Spring process's global project identity. */
@RestController
@RequestMapping("/api/agents/chat/workspace")
public class ChatWorkspaceController {
    private static final int MAX_DISCOVERED_PROJECTS = 200;
    private static final int MAX_BROWSE_ENTRIES = 250;
    private static final long REMOTE_TRANSCRIPT_TARGET_TTL_MS = 60_000L;
    private static final int DEFAULT_TRANSCRIPT_PAGE_LIMIT = 50;
    private static final int MAX_TRANSCRIPT_PAGE_LIMIT = 500;
    private static final int DEFAULT_NATIVE_FOLDER_LIMIT = 150;
    private static final int MAX_NATIVE_FOLDER_LIMIT = 500;
    private static final int MAX_NATIVE_TITLE_CHARS = 240;
    private static final long NATIVE_FOLDER_CACHE_TTL_MS = 60_000L;
    private static final long NATIVE_FOLDER_TIMEOUT_MS = 12_000L;
    private static final int MAX_NATIVE_FOLDER_CACHE_ENTRIES = 128;
    private static final int MAX_RICH_TRANSCRIPT_CACHE_ENTRIES = 32;
    /** Non-active recency window for showing a muted "Recently active" badge on idle chats. */
    private static final long RECENTLY_ACTIVE_WINDOW_MS = 5L * 60_000L;
    private static final long LIVE_POLL_INTERVAL_MS = 400L;
    private static final long LIVE_HEARTBEAT_INTERVAL_MS = 15_000L;
    private static final long LIVE_IDLE_COMPLETE_MS = 20_000L;
    private static final long LIVE_MAX_DURATION_MS = 10L * 60_000L;

    private final ExecutorService liveStreamExecutor = new ThreadPoolExecutor(
            0, 64, 30L, TimeUnit.SECONDS,
            new SynchronousQueue<>(),
            runnable -> {
                Thread t = new Thread(runnable, "chat-transcript-live");
                t.setDaemon(true);
                return t;
            });

    private final ExecutorService nativeFolderExecutor = new ThreadPoolExecutor(
            0, 16, 30L, TimeUnit.SECONDS,
            new SynchronousQueue<>(),
            runnable -> {
                Thread t = new Thread(runnable, "chat-native-folder");
                t.setDaemon(true);
                return t;
            });

    @PreDestroy
    void shutdownLiveStreamExecutor() {
        liveStreamExecutor.shutdownNow();
        nativeFolderExecutor.shutdownNow();
    }

    private record CachedNativeFolder(NativeFolder folder, long expiresAtMs) { }

    private record CachedRichTranscript(String sessionId, String fingerprint,
                                        java.lang.ref.SoftReference<List<RichTurn>> turnsRef,
                                        ChatMetadata metadata) { }

    private final ChatWorkspaceStore store;
    private final KompileAdapter transcripts;
    private final ChatSourceRegistry sources;
    private final Path kompileHome;
    private final Map<String, CachedNativeFolder> nativeFolderCache = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<NativeFolder>> nativeFolderInFlight = new ConcurrentHashMap<>();
    private final Object richTranscriptCacheLock = new Object();
    private final Map<String, CachedRichTranscript> richTranscriptCache = new LinkedHashMap<>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, CachedRichTranscript> eldest) {
            return size() > MAX_RICH_TRANSCRIPT_CACHE_ENTRIES;
        }
    };
    private final Object remoteTranscriptTargetLock = new Object();
    private volatile long remoteTranscriptTargetCheckedAtMs;
    private volatile long remoteTranscriptTargetFileMtime = Long.MIN_VALUE;
    private volatile String remoteTranscriptTarget = "";
    @Autowired private ai.kompile.app.services.agent.ChatHarnessClient harness;
    @Autowired(required = false) private ai.kompile.app.services.agent.ChatSessionLeaseRegistry leaseRegistry;
    @Autowired(required = false) private ai.kompile.app.services.agent.HarnessSourcesWebService sourcesWebService;
    public record SetupRequest(String name, com.fasterxml.jackson.databind.JsonNode selection, Boolean refresh) {
        public SetupRequest(String name, com.fasterxml.jackson.databind.JsonNode selection) {
            this(name, selection, null);
        }
    }
    private static final java.util.Map<String, String> NATIVE_FRAMEWORKS = ChatWorkspaceStore.NATIVE_FRAMEWORKS;
    public record NativeFolder(String source, String name, List<ChatSessionSummary> chats, String error,
                               String resolvedPath, String configuredPath,
                               Map<String, String> activeSessionReasons) {
        public NativeFolder(String source, String name, List<ChatSessionSummary> chats, String error) {
            this(source, name, chats, error, null, null, Map.of());
        }
        public NativeFolder(String source, String name, List<ChatSessionSummary> chats, String error,
                            String resolvedPath, String configuredPath) {
            this(source, name, chats, error, resolvedPath, configuredPath, Map.of());
        }
    }
    public record NativeRequest(String source, String sessionId, String workingDirectory, String projectId) {
        public NativeRequest(String source, String sessionId) {
            this(source, sessionId, null, null);
        }
    }
    public record NativeSelection(ChatWorkspaceStore.Project project, ChatWorkspaceStore.Chat chat) { }
    public record DiscoveredProject(String name, String workingDirectory, String source,
                                    boolean registered, long lastActivityMillis) { }
    public record BrowseEntry(String name, String path, boolean gitRepo) { }
    public record DirectoryBrowse(String path, String parent, List<BrowseEntry> directories,
                                  List<String> roots, String home) {
        public DirectoryBrowse(String path, String parent, List<BrowseEntry> directories) {
            this(path, parent, directories, List.of(), null);
        }
    }
    public record WorkspaceProject(String id, String name, String workingDirectory,
                                   List<ChatWorkspaceStore.Chat> chats, boolean available) {
        public static WorkspaceProject of(ChatWorkspaceStore.Project project, List<ChatWorkspaceStore.Chat> chats, boolean available) {
            return new WorkspaceProject(project.id(), project.name(), project.workingDirectory(), chats, available);
        }
    }
    public record View(boolean enabled, String workingDirectory, List<WorkspaceProject> projects,
                       List<DiscoveredProject> discoveredProjects, List<String> activeCliSessions,
                       Map<String, Integer> activeProcessSessions, Map<String, String> activeSessionReasons,
                       Map<String, Long> recentSessionMillis) {
        public View(boolean enabled, String workingDirectory, List<WorkspaceProject> projects) {
            this(enabled, workingDirectory, projects, List.of(), List.of(), Map.of(), Map.of(), Map.of());
        }
        public View(boolean enabled, String workingDirectory, List<WorkspaceProject> projects,
                    List<DiscoveredProject> discoveredProjects) {
            this(enabled, workingDirectory, projects, discoveredProjects, List.of(), Map.of(), Map.of(), Map.of());
        }
        public View(boolean enabled, String workingDirectory, List<WorkspaceProject> projects,
                    List<DiscoveredProject> discoveredProjects, List<String> activeCliSessions) {
            this(enabled, workingDirectory, projects, discoveredProjects, activeCliSessions, Map.of(), Map.of(), Map.of());
        }
        public View(boolean enabled, String workingDirectory, List<WorkspaceProject> projects,
                    List<DiscoveredProject> discoveredProjects, List<String> activeCliSessions,
                    Map<String, Integer> activeProcessSessions, Map<String, String> activeSessionReasons) {
            this(enabled, workingDirectory, projects, discoveredProjects, activeCliSessions,
                    activeProcessSessions, activeSessionReasons, Map.of());
        }
    }
    public record ProjectRequest(String workingDirectory) { }
    public record ChatRequest(String name, String framework, String model) {
        public ChatRequest(String name) { this(name, null, null); }
    }
    public record NewProjectRequest(String parentDirectory, String name) { }

    public record Transcript(String sessionId, List<ChatTurn> turns, int totalTurns, int startIndex, boolean hasMore) {
        public Transcript(String sessionId, List<ChatTurn> turns) {
            this(sessionId, turns, turns.size(), 0, false);
        }
    }

    public record ChatMetadata(String source, String sourceDisplayName, String framework,
                               String provider, String model, String thinkingLevel,
                               String route, String gitBranch) { }

    public record RichTranscript(String sessionId, List<RichTurn> turns, int totalTurns, int startIndex,
                                 boolean hasMore, boolean externallyActive, String activeReason,
                                 String fingerprint, ChatMetadata metadata,
                                 boolean liveCliAcceptingInput, List<String> liveQueuedMessages) {
        public RichTranscript(String sessionId, List<RichTurn> turns, int totalTurns, int startIndex,
                              boolean hasMore, boolean externallyActive, String activeReason, String fingerprint) {
            this(sessionId, turns, totalTurns, startIndex, hasMore, externallyActive, activeReason, fingerprint,
                    null, false, List.of());
        }
        public RichTranscript(String sessionId, List<RichTurn> turns, int totalTurns, int startIndex,
                              boolean hasMore, boolean externallyActive, String activeReason, String fingerprint,
                              ChatMetadata metadata) {
            this(sessionId, turns, totalTurns, startIndex, hasMore, externallyActive, activeReason, fingerprint,
                    metadata, false, List.of());
        }
    }

    public record TranscriptStatus(String sessionId, String source, String fingerprint,
                                   long lastModifiedMillis, boolean externallyActive, String activeReason,
                                   boolean liveCliAcceptingInput, List<String> liveQueuedMessages,
                                   ai.kompile.app.services.agent.ChatSessionLeaseRegistry.LeaseView lease) {
        public TranscriptStatus(String sessionId, String source, String fingerprint,
                                long lastModifiedMillis, boolean externallyActive, String activeReason) {
            this(sessionId, source, fingerprint, lastModifiedMillis, externallyActive, activeReason, false, List.of(), null);
        }
        public TranscriptStatus(String sessionId, String source, String fingerprint,
                                long lastModifiedMillis, boolean externallyActive, String activeReason,
                                boolean liveCliAcceptingInput, List<String> liveQueuedMessages) {
            this(sessionId, source, fingerprint, lastModifiedMillis, externallyActive, activeReason,
                    liveCliAcceptingInput, liveQueuedMessages, null);
        }
    }

    public record PeerSource(String name, String address, String hostname,
                             boolean inboundOnly, boolean reciprocal, boolean allowChats) { }

    public record PeerChatItem(String peer, String sessionId, String source, String sourceDisplayName,
                               String title, String agent, int messageCount, long lastModifiedMillis,
                               String workingDirectory, String projectName, String model,
                               String provider, String thinkingLevel, boolean liveActive, String activeReason) { }

    public record PeerFolder(String peer, boolean available, boolean inboundOnly,
                             List<PeerChatItem> chats, String error) { }

    public record PeerTranscript(String peer, String source, String sourceDisplayName, String title,
                                 String workingDirectory, String projectName, String sessionId,
                                 List<RichTurn> turns, int totalTurns, int startIndex,
                                 boolean hasMore, Integer nextBefore, boolean externallyActive,
                                 String activeReason, String fingerprint, ChatMetadata metadata) { }

    public record PeerResumeRequest(String peer, String sessionId, String source,
                                    String projectId, String workingDirectory,
                                    String remoteWorkingDirectory, Boolean forceNew) { }

    public record PeerResumeResponse(ChatWorkspaceStore.Project project, ChatWorkspaceStore.Chat chat,
                                     boolean reused, int turnsImported, String peer,
                                     String remoteSessionId, String source, String remoteWorkingDirectory) { }

    public record ResumableChat(String sessionId, String source, String sourceDisplayName,
                                String title, String agent, String model, String provider,
                                String workingDirectory, String projectId, String projectName,
                                int messageCount, long lastModifiedMillis,
                                boolean active, String activeReason) { }

    public record ResumableChatsResponse(List<ResumableChat> sessions, List<NativeSource> sources,
                                         List<String> warnings, int totalMatching) { }

    public record ResumeTarget(String source, String sessionId, String projectId, String workingDirectory) { }

    public record ResumeRequest(String source, String sessionId, String projectId, String workingDirectory,
                                List<ResumeTarget> sessions) {
        public ResumeRequest(String source, String sessionId, String projectId, String workingDirectory) {
            this(source, sessionId, projectId, workingDirectory, null);
        }
    }

    public record ResumedChat(WorkspaceProject project, ChatWorkspaceStore.Chat chat,
                              String source, String sessionId) { }

    public record ResumeError(String source, String sessionId, String error) { }

    public record ResumeResponse(List<ResumedChat> resumed, List<ResumeError> errors) { }

    public record OpenByIdRequest(String sessionId, String source, String workingDirectory, String projectId) { }

    public record CreateShareRequest(String sessionId, String workingDirectory, String peer, String source, String title) { }

    public record CreateShareResponse(String shareId, String sharePath, String directPath,
                                      String title, String createdAt, int turnCount) { }

    private static final int DEFAULT_RESUMABLE_LIMIT = 150;
    private static final int MAX_RESUMABLE_LIMIT = 300;
    private static final int MAX_BATCH_RESUME = 20;

    @Autowired public ChatWorkspaceController() { this(new ChatWorkspaceStore(), new KompileAdapter()); }
    ChatWorkspaceController(ChatWorkspaceStore store) { this(store, new KompileAdapter()); }
    ChatWorkspaceController(ChatWorkspaceStore store, KompileAdapter transcripts) {
        this(store, transcripts, ChatSourceRegistry.getInstance());
    }
    ChatWorkspaceController(ChatWorkspaceStore store, KompileAdapter transcripts, ChatSourceRegistry sources) {
        this(store, transcripts, sources, KompileHome.homeDirectory().toPath());
    }
    ChatWorkspaceController(ChatWorkspaceStore store, KompileAdapter transcripts, ChatSourceRegistry sources, Path kompileHome) {
        this.store = store;
        this.transcripts = transcripts;
        this.sources = sources;
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
    }

    public record NativeSource(String source, String name) { }

    /** Cheap catalog: show folders before any vendor transcript scan completes. */
    @GetMapping("/native-sources") public List<NativeSource> nativeSources() {
        requireWorkspace();
        var unique = new LinkedHashMap<String, NativeSource>();
        for (var adapter : sources.all()) {
            String id = adapter.id();
            if (id == null || id.equalsIgnoreCase("kompile") || !NATIVE_FRAMEWORKS.containsKey(id)) continue;
            unique.putIfAbsent(id.toLowerCase(java.util.Locale.ROOT), new NativeSource(id, adapter.displayName()));
        }
        return List.copyOf(unique.values());
    }

    /** Cheap catalog of paired TLS peers for the sidebar Peer Chats section (never blocks on remote I/O). */
    @GetMapping("/peer-sources")
    public List<PeerSource> peerSources() {
        requireWorkspace();
        if (sourcesWebService == null) {
            return List.of();
        }
        try {
            var listed = sourcesWebService.listPeers();
            JsonNode peersNode = listed == null ? null : listed.path("peers");
            if (peersNode == null || !peersNode.isArray()) {
                return List.of();
            }
            List<PeerSource> out = new ArrayList<>();
            for (JsonNode p : peersNode) {
                String name = p.path("name").asText("").trim();
                if (name.isEmpty()) continue;
                boolean inboundOnly = p.path("inboundOnly").asBoolean(false);
                String address = p.path("address").asText("").trim();
                boolean validTls = p.path("validSyncPeer").asBoolean(false) || address.startsWith("tls://");
                if (!validTls && !inboundOnly) continue;
                String hostname = p.path("remoteHostname").asText("").trim();
                boolean reciprocal = p.path("reciprocal").asBoolean(false);
                // Default true when older peer metadata hasn't advertised allowChats yet.
                boolean allowChats = !inboundOnly && (!p.has("remoteAllowChats") || p.path("remoteAllowChats").asBoolean(true));
                out.add(new PeerSource(name, address, hostname.isEmpty() ? null : hostname, inboundOnly, reciprocal, allowChats));
            }
            return List.copyOf(out);
        } catch (IOException | RuntimeException ignored) {
            return List.of();
        }
    }

    /** Lazily fetches chats hosted on a single paired peer; degrades gracefully if offline or transcripts disabled. */
    @GetMapping("/peer-folders/{peer}")
    public PeerFolder peerFolder(
            @PathVariable String peer,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh,
            @RequestParam(name = "source", required = false) String source,
            @RequestParam(name = "query", required = false) String query,
            @RequestParam(name = "includeNative", defaultValue = "true") boolean includeNative,
            @RequestParam(name = "limit", required = false) Integer limit) {
        requireWorkspace();
        if (sourcesWebService == null) {
            return new PeerFolder(peer, false, false, List.of(), "Peer service unavailable");
        }
        int effectiveLimit = limit == null || limit <= 0 ? 50 : Math.min(limit, 200);
        try {
            var resp = sourcesWebService.peerChats(peer, source, query, includeNative, effectiveLimit, refresh);
            boolean inboundOnly = resp.path("inboundOnly").asBoolean(false);
            boolean available = resp.path("available").asBoolean(!inboundOnly && resp.path("ok").asBoolean(false));
            String error = null;
            JsonNode errors = resp.path("peerErrors");
            if (errors.isArray() && !errors.isEmpty()) {
                error = errors.get(0).asText(null);
            } else if (!resp.path("ok").asBoolean(true)) {
                error = resp.path("error").asText("Unable to load peer chats");
            }
            List<PeerChatItem> items = new ArrayList<>();
            JsonNode chatsNode = resp.path("chats");
            if (chatsNode.isArray()) {
                for (JsonNode c : chatsNode) {
                    String sid = c.path("sessionId").asText("").trim();
                    if (sid.isEmpty()) continue;
                    String chatSource = c.path("source").asText("kompile");
                    String sourceDisplay = c.path("sourceDisplayName").asText("kompile".equals(chatSource) ? "Kompile" : chatSource);
                    items.add(new PeerChatItem(
                            c.path("peer").asText(peer),
                            sid,
                            chatSource,
                            sourceDisplay,
                            c.path("title").asText(sid),
                            blankToNull(c.path("agent").asText(null)),
                            c.path("messageCount").asInt(0),
                            c.path("lastModifiedMillis").asLong(0L),
                            blankToNull(c.path("workingDirectory").asText(null)),
                            blankToNull(c.path("projectName").asText(null)),
                            blankToNull(c.path("model").asText(null)),
                            blankToNull(c.path("provider").asText(null)),
                            blankToNull(c.path("thinkingLevel").asText(null)),
                            c.path("liveActive").asBoolean(false),
                            blankToNull(c.path("activeReason").asText(null))));
                }
            }
            return new PeerFolder(peer, available, inboundOnly, List.copyOf(items), error);
        } catch (IllegalArgumentException bad) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, bad.getMessage(), bad);
        } catch (IOException | RuntimeException unavailable) {
            String msg = unavailable.getMessage();
            return new PeerFolder(peer, false, false, List.of(),
                    (msg == null || msg.isBlank()) ? "Peer unreachable" : msg);
        }
    }

    /** Read-only rich transcript view of any chat hosted on a paired peer. */
    @GetMapping("/peer-transcript")
    public PeerTranscript peerTranscript(
            @RequestParam String peer,
            @RequestParam String sessionId,
            @RequestParam(name = "source", defaultValue = "kompile") String source,
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestParam(name = "before", required = false) Integer before) {
        requireWorkspace();
        if (sourcesWebService == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Peer service unavailable");
        }
        int effectiveLimit = limit == null || limit <= 0 ? 100 : Math.min(limit, 500);
        try {
            var resp = sourcesWebService.peerChatRead(peer, sessionId, source, effectiveLimit, before);
            if (!resp.path("ok").asBoolean(false)) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        resp.path("error").asText("Unable to read peer transcript"));
            }
            return toPeerTranscript(peer, sessionId, source, resp);
        } catch (IllegalArgumentException bad) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, bad.getMessage(), bad);
        } catch (IOException io) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    io.getMessage() == null ? "Failed to read peer transcript" : io.getMessage(), io);
        }
    }

    /**
     * Live SSE stream tailing a remote peer transcript using O(1) {@code sinceFingerprint} probes
     * (750 ms cadence while active, 2 s while idle) and pushing updated snapshots immediately.
     */
    @GetMapping(value = "/peer-transcript/live", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter livePeerTranscript(
            @RequestParam String peer,
            @RequestParam String sessionId,
            @RequestParam(name = "source", defaultValue = "kompile") String source,
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestParam(name = "sinceFingerprint", required = false) String sinceFingerprint) {
        requireWorkspace();
        if (sourcesWebService == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Peer service unavailable");
        }
        int effectiveLimit = limit == null || limit <= 0 ? 100 : Math.min(limit, 500);
        JsonNode initialResp;
        try {
            initialResp = sourcesWebService.peerChatRead(peer, sessionId, source, effectiveLimit, null, sinceFingerprint);
            if (!initialResp.path("ok").asBoolean(false)) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        initialResp.path("error").asText("Unable to read peer transcript"));
            }
        } catch (IllegalArgumentException bad) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, bad.getMessage(), bad);
        } catch (IOException io) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    io.getMessage() == null ? "Failed to read peer transcript" : io.getMessage(), io);
        }

        boolean initialUnchanged = initialResp.path("unchanged").asBoolean(false);
        PeerTranscript initialSnapshot = initialUnchanged ? null : toPeerTranscript(peer, sessionId, source, initialResp);
        String initialFp = blankToNull(initialResp.path("fingerprint").asText(null));
        boolean initialActive = initialResp.path("externallyActive").asBoolean(false)
                || (initialSnapshot != null && !initialSnapshot.turns().isEmpty()
                    && initialSnapshot.turns().get(initialSnapshot.turns().size() - 1).streaming());
        String initialReason = blankToNull(initialResp.path("activeReason").asText(null));

        SseEmitter emitter = new SseEmitter(0L);
        AtomicBoolean closed = new AtomicBoolean(false);
        emitter.onCompletion(() -> closed.set(true));
        emitter.onTimeout(() -> closed.set(true));
        emitter.onError(err -> closed.set(true));

        try {
            liveStreamExecutor.execute(() -> streamLivePeerTranscript(
                    emitter, closed, peer, sessionId, source, effectiveLimit,
                    initialSnapshot, initialFp, initialActive, initialReason));
        } catch (RejectedExecutionException saturated) {
            try {
                if (initialSnapshot != null) {
                    emitter.send(SseEmitter.event().name("snapshot").data(initialSnapshot));
                }
                emitter.complete();
            } catch (IOException ignored) {
                emitter.completeWithError(ignored);
            }
        }
        return emitter;
    }

    private void streamLivePeerTranscript(SseEmitter emitter,
                                          AtomicBoolean closed,
                                          String peer,
                                          String sessionId,
                                          String source,
                                          int limit,
                                          PeerTranscript initialSnapshot,
                                          String initialFingerprint,
                                          boolean initialActive,
                                          String initialReason) {
        try {
            if (initialSnapshot != null) {
                emitter.send(SseEmitter.event().name("snapshot").data(initialSnapshot));
            }
            String lastFingerprint = initialFingerprint;
            boolean lastActive = initialActive;
            String lastReason = initialReason;
            long startedAt = System.currentTimeMillis();
            long lastHeartbeatAt = startedAt;
            int consecutiveErrors = 0;

            while (!closed.get() && !Thread.currentThread().isInterrupted()) {
                long intervalMs = lastActive ? 750L : 2_000L;
                Thread.sleep(intervalMs);
                if (closed.get()) break;

                long now = System.currentTimeMillis();
                if (now - startedAt >= LIVE_MAX_DURATION_MS) {
                    emitter.send(SseEmitter.event().name("idle")
                            .data(Map.of("reason", "reconnect", "externallyActive", lastActive)));
                    break;
                }

                JsonNode resp;
                try {
                    resp = sourcesWebService.peerChatRead(peer, sessionId, source, limit, null, lastFingerprint);
                    if (resp == null || !resp.path("ok").asBoolean(false)) {
                        consecutiveErrors++;
                        if (consecutiveErrors >= 5) {
                            emitter.send(SseEmitter.event().name("idle")
                                    .data(Map.of("reason", "error", "externallyActive", lastActive)));
                            break;
                        }
                        continue;
                    }
                    consecutiveErrors = 0;
                } catch (IOException | RuntimeException transientErr) {
                    consecutiveErrors++;
                    if (consecutiveErrors >= 5) {
                        emitter.send(SseEmitter.event().name("idle")
                                .data(Map.of("reason", "error", "externallyActive", lastActive)));
                        break;
                    }
                    continue;
                }

                String nextFp = blankToNull(resp.path("fingerprint").asText(null));
                boolean unchanged = resp.path("unchanged").asBoolean(false);
                boolean nextActive = resp.path("externallyActive").asBoolean(false);
                String nextReason = blankToNull(resp.path("activeReason").asText(null));

                if (!unchanged) {
                    PeerTranscript next = toPeerTranscript(peer, sessionId, source, resp);
                    boolean tailStreaming = !next.turns().isEmpty()
                            && next.turns().get(next.turns().size() - 1).streaming();
                    boolean effectiveActive = next.externallyActive() || tailStreaming;
                    boolean changed = lastFingerprint == null
                            || !Objects.equals(nextFp, lastFingerprint)
                            || effectiveActive != lastActive
                            || !Objects.equals(nextReason, lastReason);
                    if (changed) {
                        emitter.send(SseEmitter.event().name("snapshot").data(next));
                        lastFingerprint = nextFp;
                        lastActive = effectiveActive;
                        lastReason = nextReason;
                        lastHeartbeatAt = now;
                    }
                } else if (nextActive != lastActive || !Objects.equals(nextReason, lastReason)) {
                    lastActive = nextActive;
                    lastReason = nextReason;
                    Map<String, Object> statusPayload = new LinkedHashMap<>();
                    statusPayload.put("externallyActive", nextActive);
                    if (nextReason != null) statusPayload.put("activeReason", nextReason);
                    if (nextFp != null) statusPayload.put("fingerprint", nextFp);
                    emitter.send(SseEmitter.event().name("status").data(statusPayload));
                    lastHeartbeatAt = now;
                }

                if (now - lastHeartbeatAt >= LIVE_HEARTBEAT_INTERVAL_MS) {
                    emitter.send(SseEmitter.event().name("heartbeat")
                            .data(Map.of("ts", now, "externallyActive", lastActive)));
                    lastHeartbeatAt = now;
                }
            }
            if (!closed.get()) {
                emitter.complete();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (!closed.get()) emitter.complete();
        } catch (IOException | IllegalStateException disconnected) {
            closed.set(true);
        } catch (RuntimeException unexpected) {
            if (!closed.get()) emitter.completeWithError(unexpected);
        }
    }

    private PeerTranscript toPeerTranscript(String peer, String sessionId, String source, JsonNode resp) {
        List<RichTurn> turns = parseRichTurns(resp.path("turns"));
        JsonNode metaNode = resp.path("metadata");
        String chatSource = resp.path("source").asText(source);
        String sourceDisplay = resp.path("sourceDisplayName").asText("kompile".equals(chatSource) ? "Kompile" : chatSource);
        ChatMetadata metadata = new ChatMetadata(
                metaNode.path("source").asText(chatSource),
                metaNode.path("sourceDisplayName").asText(sourceDisplay),
                null,
                blankToNull(metaNode.path("provider").asText(null)),
                blankToNull(metaNode.path("model").asText(null)),
                blankToNull(metaNode.path("thinkingLevel").asText(null)),
                blankToNull(metaNode.path("route").asText(null)),
                blankToNull(metaNode.path("gitBranch").asText(null)));
        Integer nextBefore = resp.has("nextBefore") && !resp.path("nextBefore").isNull()
                ? resp.path("nextBefore").asInt()
                : null;
        return new PeerTranscript(
                resp.path("peer").asText(peer),
                chatSource,
                sourceDisplay,
                resp.path("title").asText(sessionId),
                blankToNull(resp.path("workingDirectory").asText(null)),
                blankToNull(resp.path("projectName").asText(null)),
                resp.path("sessionId").asText(sessionId),
                turns,
                resp.path("totalTurns").asInt(turns.size()),
                resp.path("startIndex").asInt(0),
                resp.path("hasMore").asBoolean(false),
                nextBefore,
                resp.path("externallyActive").asBoolean(false),
                blankToNull(resp.path("activeReason").asText(null)),
                blankToNull(resp.path("fingerprint").asText(null)),
                metadata);
    }

    /** Pulls a peer chat over mTLS into a resumable local Kompile chat registered under a local workspace project. */
    @PostMapping("/peer/resume")
    public PeerResumeResponse resumePeerChat(@RequestBody PeerResumeRequest request) {
        requireWorkspace();
        if (sourcesWebService == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Peer service unavailable");
        }
        if (request == null || request.peer() == null || request.peer().isBlank()
                || request.sessionId() == null || request.sessionId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "peer and sessionId are required");
        }
        try {
            Path targetDir = resolvePeerResumeTargetDirectory(request);
            String source = (request.source() == null || request.source().isBlank()) ? "kompile" : request.source().trim();
            boolean forceNew = Boolean.TRUE.equals(request.forceNew());
            var resp = sourcesWebService.peerChatResume(
                    request.peer().trim(), request.sessionId().trim(), source, targetDir.toString(), forceNew);
            if (!resp.path("ok").asBoolean(false)) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        resp.path("error").asText("Unable to resume peer chat"));
            }
            JsonNode projNode = resp.path("project");
            JsonNode chatNode = resp.path("chat");
            String projId = projNode.path("id").asText("");
            String projDir = projNode.path("workingDirectory").asText(targetDir.toString());
            String projName = projNode.path("name").asText(targetDir.getFileName() != null ? targetDir.getFileName().toString() : projDir);
            String chatId = chatNode.path("id").asText("");
            String chatName = chatNode.path("name").asText(request.sessionId());
            String framework = blankToNull(chatNode.path("framework").asText(null));
            String model = blankToNull(chatNode.path("model").asText(null));
            String route = blankToNull(chatNode.path("route").asText(null));

            ChatWorkspaceStore.Project project = store.read().projects().stream()
                    .filter(p -> p.id().equals(projId) || p.workingDirectory().equals(projDir))
                    .findFirst()
                    .orElseGet(() -> new ChatWorkspaceStore.Project(projId, projName, projDir, List.of()));
            ChatWorkspaceStore.Chat chat = project.chats().stream()
                    .filter(c -> c.id().equals(chatId))
                    .findFirst()
                    .orElseGet(() -> new ChatWorkspaceStore.Chat(chatId, chatName, framework, model, null, null, route));

            return new PeerResumeResponse(
                    project,
                    chat,
                    resp.path("reused").asBoolean(false),
                    resp.path("turnsImported").asInt(0),
                    resp.path("peer").asText(request.peer().trim()),
                    resp.path("remoteSessionId").asText(request.sessionId().trim()),
                    resp.path("source").asText(source),
                    blankToNull(resp.path("remoteWorkingDirectory").asText(null)));
        } catch (IllegalArgumentException bad) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, bad.getMessage(), bad);
        } catch (IOException io) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    io.getMessage() == null ? "Failed to resume peer chat" : io.getMessage(), io);
        }
    }

    private Path resolvePeerResumeTargetDirectory(PeerResumeRequest request) throws IOException {
        List<ChatWorkspaceStore.Project> projects = store.read().projects();
        if (request.projectId() != null && !request.projectId().isBlank()) {
            ChatWorkspaceStore.Project selected = projects.stream()
                    .filter(p -> p.id().equals(request.projectId().trim()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Unknown workspace project: " + request.projectId()));
            return store.resolveRegisteredDirectory(selected.workingDirectory());
        }
        if (request.workingDirectory() != null && !request.workingDirectory().isBlank()) {
            return store.resolveRegisteredDirectory(request.workingDirectory().trim());
        }
        // Auto-match by folder basename against remoteWorkingDirectory when available.
        String remoteHint = request.remoteWorkingDirectory();
        if (remoteHint != null && !remoteHint.isBlank()) {
            String normalized = remoteHint.replace('\\', '/');
            while (normalized.endsWith("/") && normalized.length() > 1) {
                normalized = normalized.substring(0, normalized.length() - 1);
            }
            int slash = normalized.lastIndexOf('/');
            String remoteBasename = slash >= 0 ? normalized.substring(slash + 1) : normalized;
            if (!remoteBasename.isBlank()) {
                for (ChatWorkspaceStore.Project p : projects) {
                    if (remoteBasename.equalsIgnoreCase(p.name()) && Files.isDirectory(Path.of(p.workingDirectory()))) {
                        return Path.of(p.workingDirectory()).toRealPath();
                    }
                }
            }
        }
        for (ChatWorkspaceStore.Project p : projects) {
            Path candidate = Path.of(p.workingDirectory());
            if (Files.isDirectory(candidate)) {
                return candidate.toRealPath();
            }
        }
        throw new IllegalArgumentException("Open or add a local project folder first before resuming a peer chat.");
    }

    private static List<RichTurn> parseRichTurns(JsonNode turnsNode) {
        if (turnsNode == null || !turnsNode.isArray()) return List.of();
        List<RichTurn> turns = new ArrayList<>();
        for (JsonNode t : turnsNode) {
            String role = t.path("role").asText("assistant");
            String content = t.path("content").asText("");
            String thinking = blankToNull(t.path("thinking").asText(null));
            Instant ts = null;
            String tsStr = t.path("timestamp").asText(null);
            if (tsStr != null && !tsStr.isBlank()) {
                try { ts = Instant.parse(tsStr.trim()); } catch (RuntimeException ignored) { }
            }
            boolean streaming = t.path("streaming").asBoolean(false);
            List<ToolCallView> tools = new ArrayList<>();
            JsonNode toolsNode = t.path("toolUses");
            if (toolsNode.isArray()) {
                for (JsonNode tc : toolsNode) {
                    String rawTool = blankToNull(tc.path("tool").asText(null));
                    String rawToolName = blankToNull(tc.path("toolName").asText(null));
                    ToolCallDetailView detail = null;
                    JsonNode d = tc.path("detail");
                    if (d.isObject()) {
                        String rawDisplay = blankToNull(d.path("displayName").asText(null));
                        String displayName = rawDisplay != null
                                ? ChatSourceAdapter.prettifyToolName(rawDisplay)
                                : (rawToolName != null || rawTool != null
                                        ? ChatSourceAdapter.prettifyToolName(rawToolName != null ? rawToolName : rawTool)
                                        : null);
                        detail = new ToolCallDetailView(
                                displayName,
                                blankToNull(d.path("preview").asText(null)),
                                blankToNull(d.path("error").asText(null)));
                    }
                    Boolean ok = tc.has("ok") && !tc.path("ok").isNull() ? tc.path("ok").asBoolean() : null;
                    Integer textOffset = tc.has("textOffset") && !tc.path("textOffset").isNull()
                            ? tc.path("textOffset").asInt() : null;
                    tools.add(new ToolCallView(
                            blankToNull(tc.path("callId").asText(null)),
                            rawTool,
                            rawToolName,
                            tc.path("input").asText(""),
                            blankToNull(tc.path("status").asText(null)),
                            ok,
                            textOffset,
                            detail));
                }
            }
            turns.add(new RichTurn(role, content, thinking, List.copyOf(tools), ts, streaming));
        }
        return List.copyOf(turns);
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    /** Clear cached vendor folder scans (e.g., after custom vendor paths or credentials change). */
    public void invalidateNativeFolderCache() {
        nativeFolderCache.clear();
    }

    /** Each vendor is requested independently, so slow stores cannot block other folders. */
    @GetMapping("/projects/{projectId}/native-folders/{source}")
    public NativeFolder projectNativeFolder(
            @PathVariable String projectId,
            @PathVariable String source,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh,
            @RequestParam(name = "limit", required = false) Integer limit) {
        requireWorkspace();
        int effectiveLimit = normalizeNativeFolderLimit(limit);
        final ChatSourceAdapter adapter;
        final ChatWorkspaceStore.Project project;
        try {
            adapter = nativeAdapter(source);
            project = store.read().projects().stream().filter(p -> p.id().equals(projectId)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Unknown project"));
        } catch (IOException | IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        }
        final Path directory;
        try {
            directory = store.resolveRegisteredDirectory(project.workingDirectory());
        } catch (IOException | IllegalArgumentException unavailable) {
            return new NativeFolder(adapter.id(), adapter.displayName(), List.of(),
                    "Project folder is unavailable on disk");
        }
        String cacheKey = directory + "\0" + adapter.id() + "\0" + effectiveLimit;
        long now = System.currentTimeMillis();
        if (!refresh) {
            CachedNativeFolder cached = nativeFolderCache.get(cacheKey);
            if (cached != null && now < cached.expiresAtMs()) {
                return cached.folder();
            }
        } else {
            nativeFolderCache.remove(cacheKey);
        }
        CompletableFuture<NativeFolder> probe = new CompletableFuture<>();
        CompletableFuture<NativeFolder> existing = refresh ? null : nativeFolderInFlight.putIfAbsent(cacheKey, probe);
        if (existing != null) {
            try {
                return existing.get(NATIVE_FOLDER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                return new NativeFolder(adapter.id(), adapter.displayName(), List.of(),
                        "Timed out reading vendor chats");
            }
        }
        try {
            NativeFolder folder = computeProjectNativeFolderBounded(adapter, directory, effectiveLimit);
            if (folder.error() == null) {
                if (nativeFolderCache.size() >= MAX_NATIVE_FOLDER_CACHE_ENTRIES) {
                    nativeFolderCache.clear();
                }
                nativeFolderCache.put(cacheKey, new CachedNativeFolder(folder, System.currentTimeMillis() + NATIVE_FOLDER_CACHE_TTL_MS));
            }
            probe.complete(folder);
            return folder;
        } catch (RuntimeException failure) {
            probe.completeExceptionally(failure);
            throw failure;
        } finally {
            nativeFolderInFlight.remove(cacheKey, probe);
        }
    }

    /** Convenience overload for unit tests invoking the controller directly. */
    NativeFolder projectNativeFolder(String projectId, String source) {
        return projectNativeFolder(projectId, source, false, null);
    }

    /** Convenience overload for unit tests invoking the controller directly. */
    NativeFolder projectNativeFolder(String projectId, String source, boolean refresh) {
        return projectNativeFolder(projectId, source, refresh, null);
    }

    private static int normalizeNativeFolderLimit(Integer limit) {
        if (limit == null || limit <= 0) {
            return DEFAULT_NATIVE_FOLDER_LIMIT;
        }
        return Math.min(limit, MAX_NATIVE_FOLDER_LIMIT);
    }

    private NativeFolder computeProjectNativeFolderBounded(ChatSourceAdapter adapter, Path directory, int limit) {
        CompletableFuture<NativeFolder> future;
        try {
            future = CompletableFuture.supplyAsync(
                    () -> computeProjectNativeFolder(adapter, directory, limit),
                    nativeFolderExecutor);
        } catch (RejectedExecutionException saturated) {
            return computeProjectNativeFolder(adapter, directory, limit);
        }
        try {
            return future.get(NATIVE_FOLDER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (Exception timedOut) {
            future.cancel(true);
            String configuredPath = ExternalVendorPathsStore.configuredDataDir(adapter.id())
                    .map(Path::toString).orElse(null);
            return new NativeFolder(adapter.id(), adapter.displayName(), List.of(),
                    "Timed out reading vendor chats", configuredPath, configuredPath);
        }
    }

    private NativeFolder computeProjectNativeFolder(ChatSourceAdapter adapter, Path directory, int limit) {
        String configuredPath = ExternalVendorPathsStore.configuredDataDir(adapter.id())
                .map(Path::toString).orElse(null);
        String resolvedPath = configuredPath;
        try {
            boolean authoritative = adapter.isWorkingDirectoryScopeAuthoritative();
            var sessions = new ArrayList<>(adapter.list(directory, limit).stream()
                    .filter(s -> !s.sessionId().startsWith("subagent-"))
                    .filter(s -> authoritative || belongsToProject(adapter, s, directory))
                    .limit(limit)
                    .map(ChatWorkspaceController::truncateNativeSummaryTitle)
                    .toList());
            Set<String> liveCliIds = ChatTranscriptRetention.liveCliSessionIds(transcripts.conversationsDirectory());
            Set<String> activeWebIds = harness != null ? harness.activeSessionIds() : Set.of();
            Map<String, Integer> activeProcCounts = ChatTranscriptRetention.activeProcessSessionCounts(
                    kompileHome, List.of(directory));
            Map<String, String> activeReasons = new LinkedHashMap<>();
            long now = System.currentTimeMillis();
            int probed = 0;
            for (ChatSessionSummary summary : sessions) {
                String sid = summary.sessionId();
                boolean liveCli = liveCliIds.contains(sid);
                boolean cliResponding = liveCli && CliLiveEventLog.readSnapshot(
                                transcripts.conversationsDirectory(), sid, true)
                        .map(CliLiveEventLog.LiveTurnSnapshot::inProgress)
                        .orElse(false);
                boolean activeWeb = activeWebIds.contains(sid);
                int procCount = activeProcCounts.getOrDefault(sid, 0);
                boolean liveVendor = false;
                String vendorReason = null;
                boolean recentlyModified = summary.lastModifiedMillis() > 0L
                        && (now - summary.lastModifiedMillis()) < 10L * 60_000L;
                if (liveCli || activeWeb || procCount > 0 || recentlyModified || probed < 20) {
                    probed++;
                    try {
                        Optional<SessionLiveState> liveOpt = adapter.sessionLiveState(sid);
                        if (liveOpt.isPresent()) {
                            SessionLiveState live = liveOpt.get();
                            liveVendor = live.active();
                            if (liveVendor) {
                                vendorReason = (live.activeReason() != null && !live.activeReason().isBlank())
                                        ? live.activeReason()
                                        : ("Running in " + adapter.displayName());
                            }
                        }
                    } catch (IOException | RuntimeException ignored) {
                        // Best-effort live check.
                    }
                }
                if (liveVendor || cliResponding || activeWeb || procCount > 0) {
                    String baseReason = vendorReason != null ? vendorReason : (cliResponding ? "CLI responding" : null);
                    String reason = combineActiveReason(baseReason, activeWeb, procCount);
                    activeReasons.put(sid, reason != null ? reason : ("Running in " + adapter.displayName()));
                }
            }
            if (!activeReasons.isEmpty()) {
                Map<String, Integer> originalIndex = new HashMap<>();
                for (int i = 0; i < sessions.size(); i++) {
                    originalIndex.put(sessions.get(i).sessionId(), i);
                }
                sessions.sort((a, b) -> {
                    boolean aActive = activeReasons.containsKey(a.sessionId());
                    boolean bActive = activeReasons.containsKey(b.sessionId());
                    if (aActive != bActive) return aActive ? -1 : 1;
                    int tsCmp = Long.compare(b.lastModifiedMillis(), a.lastModifiedMillis());
                    if (tsCmp != 0) return tsCmp;
                    return Integer.compare(
                            originalIndex.getOrDefault(a.sessionId(), 0),
                            originalIndex.getOrDefault(b.sessionId(), 0));
                });
            }
            return new NativeFolder(adapter.id(), adapter.displayName(), List.copyOf(sessions), null,
                    resolvedPath, configuredPath, Map.copyOf(activeReasons));
        } catch (IOException | RuntimeException unavailable) {
            String message = unavailable.getMessage();
            return new NativeFolder(adapter.id(), adapter.displayName(), List.of(),
                    message == null || message.isBlank() ? "Cannot read vendor chats" : message,
                    resolvedPath, configuredPath, Map.of());
        }
    }

    private static ChatSessionSummary truncateNativeSummaryTitle(ChatSessionSummary summary) {
        if (summary == null || summary.title() == null || summary.title().length() <= MAX_NATIVE_TITLE_CHARS) {
            return summary;
        }
        String clipped = summary.title().substring(0, MAX_NATIVE_TITLE_CHARS - 1).trim() + "…";
        return new ChatSessionSummary(
                summary.sessionId(),
                summary.source(),
                clipped,
                summary.agent(),
                summary.messageCount(),
                summary.lastModifiedMillis(),
                summary.workingDirectory(),
                summary.model(),
                summary.provider(),
                summary.thinkingLevel());
    }

    private static boolean belongsToProject(ChatSourceAdapter adapter, ChatSessionSummary session, Path directory) {
        if (session.sessionId().startsWith("subagent-")) return false;
        try {
            String rawCwd = session.workingDirectory();
            Path cwd;
            if (rawCwd == null || rawCwd.isBlank()) {
                cwd = adapter.resolveWorkingDirectory(session.sessionId()).orElse(null);
            } else {
                String cleaned = ChatAdapterSupport.stripWindowsExtendedPrefix(rawCwd);
                if (ChatAdapterSupport.pathsEqual(cleaned, directory)) {
                    return true;
                }
                cwd = Path.of(cleaned);
            }
            if (cwd == null || !cwd.isAbsolute()) {
                return false;
            }
            if (ChatAdapterSupport.pathsEqual(cwd.toString(), directory)) {
                return true;
            }
            return cwd.toRealPath().equals(directory);
        } catch (IOException | IllegalArgumentException unavailable) {
            // Removed folders and malformed paths in one transcript must not hide the others.
            return false;
        }
    }

    /** Reuse resume's native readers in parallel; browsing never imports or rewrites a transcript. */
    @GetMapping("/native-folders") public List<NativeFolder> nativeFolders() {
        requireWorkspace();
        List<ChatSourceAdapter> nativeAdapters = sources.all().stream()
                .filter(a -> NATIVE_FRAMEWORKS.containsKey(a.id()))
                .toList();
        if (nativeAdapters.isEmpty()) {
            return List.of();
        }
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(nativeAdapters.size(), 6), r -> {
            Thread t = new Thread(r, "kompile-native-folders");
            t.setDaemon(true);
            return t;
        });
        try {
            List<CompletableFuture<NativeFolder>> futures = nativeAdapters.stream()
                    .map(adapter -> CompletableFuture.supplyAsync(() -> {
                        String configuredPath = ExternalVendorPathsStore.configuredDataDir(adapter.id())
                                .map(Path::toString).orElse(null);
                        try {
                            var sessions = adapter.list().stream()
                                    .filter(s -> !s.sessionId().startsWith("subagent-")).toList();
                            return new NativeFolder(adapter.id(), adapter.displayName(), sessions, null, null, configuredPath);
                        } catch (IOException | RuntimeException unavailable) {
                            return new NativeFolder(adapter.id(), adapter.displayName(), List.of(),
                                    unavailable.getMessage(), null, configuredPath);
                        }
                    }, pool))
                    .toList();
            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            List<NativeFolder> folders = new ArrayList<>(nativeAdapters.size());
            for (int i = 0; i < nativeAdapters.size(); i++) {
                ChatSourceAdapter adapter = nativeAdapters.get(i);
                long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
                try {
                    folders.add(futures.get(i).get(remainingMs, TimeUnit.MILLISECONDS));
                } catch (Exception timedOut) {
                    futures.get(i).cancel(true);
                    folders.add(new NativeFolder(adapter.id(), adapter.displayName(), List.of(),
                            "Timed out reading vendor chats"));
                }
            }
            return List.copyOf(folders);
        } finally {
            pool.shutdownNow();
        }
    }

    @PostMapping("/native/open") public NativeSelection openNative(@RequestBody NativeRequest request) {
        requireWorkspace();
        try {
            if (request == null || request.sessionId() == null || request.sessionId().isBlank())
                throw new IllegalArgumentException("Select a native chat session");
            var adapter = nativeAdapter(request.source());
            Path fallbackDir = resolveNativeFallbackDirectory(request);
            // Fast path: reuse an already-cached sidebar folder summary or direct O(1) session probe
            // so opening a fresh native chat does not re-scan the entire vendor directory/DB on disk.
            ChatSessionSummary session = findCachedNativeSession(adapter.id(), request.sessionId(), fallbackDir)
                    .or(() -> probeDirectNativeSession(adapter, request.sessionId(), fallbackDir))
                    .or(() -> {
                        if (fallbackDir == null) return Optional.empty();
                        try {
                            return adapter.list(fallbackDir).stream()
                                    .filter(s -> s.sessionId().equals(request.sessionId())
                                            && !s.sessionId().startsWith("subagent-"))
                                    .findFirst();
                        } catch (IOException ignored) {
                            return Optional.empty();
                        }
                    })
                    .or(() -> {
                        try {
                            return adapter.list().stream()
                                    .filter(s -> s.sessionId().equals(request.sessionId())
                                            && !s.sessionId().startsWith("subagent-"))
                                    .findFirst();
                        } catch (IOException ignored) {
                            return Optional.empty();
                        }
                    })
                    .orElseThrow(() -> new IllegalArgumentException("Unknown native chat session"));
            Path resolved = adapter.resolveWorkingDirectory(session.sessionId()).orElse(fallbackDir);
            if (resolved == null) {
                throw new IllegalArgumentException("Native session has no working directory");
            }
            Path directory = resolved.toRealPath();
            // Opens directly on the vendor's native framework so typing into a 3rd-party chat
            // resumes that vendor's session bilaterally; switching to another framework in the
            // model menu remains available at any time.
            String targetFramework = ChatWorkspaceStore.nativeFramework(adapter.id());
            var chat = inNativeFramework(directory, store.referenceNativeChat(directory, adapter.id(), session.sessionId(),
                    targetFramework != null ? targetFramework : "standard", session.title()));
            if (chat.route() == null || chat.route().isBlank()) {
                SessionMetadata vendorMeta = readSessionMetadataSafe(adapter, session.sessionId(), session);
                String vendorRoute = formatMetadataRoute(adapter.displayName(), vendorMeta);
                if (vendorRoute != null && store.recordRoute(directory, chat.id(), vendorRoute)) {
                    var refreshed = store.findChat(directory, chat.id());
                    if (refreshed != null) chat = refreshed;
                }
            }
            var project = store.read().projects().stream()
                    .filter(p -> p.workingDirectory().equals(directory.toString())).findFirst().orElseThrow();
            return new NativeSelection(project, chat);
        } catch (IOException | IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        }
    }

    private Optional<ChatSessionSummary> findCachedNativeSession(String source, String sessionId, Path fallbackDir) {
        if (sessionId == null || sessionId.isBlank() || sessionId.startsWith("subagent-")) {
            return Optional.empty();
        }
        String prefix = fallbackDir != null ? (fallbackDir + "\0" + source + "\0") : null;
        ChatSessionSummary fallbackMatch = null;
        for (Map.Entry<String, CachedNativeFolder> entry : nativeFolderCache.entrySet()) {
            NativeFolder folder = entry.getValue().folder();
            if (folder == null || !source.equals(folder.source()) || folder.chats() == null) continue;
            for (ChatSessionSummary summary : folder.chats()) {
                if (sessionId.equals(summary.sessionId())) {
                    if (prefix != null && entry.getKey().startsWith(prefix)) {
                        return Optional.of(summary);
                    }
                    if (fallbackMatch == null) fallbackMatch = summary;
                }
            }
        }
        return Optional.ofNullable(fallbackMatch);
    }

    private Optional<ChatSessionSummary> probeDirectNativeSession(ChatSourceAdapter adapter,
                                                                  String sessionId,
                                                                  Path fallbackDir) {
        if (sessionId == null || sessionId.isBlank() || sessionId.startsWith("subagent-")) {
            return Optional.empty();
        }
        try {
            Optional<ChatSourceAdapter.SessionFingerprint> fp = adapter.sessionFingerprint(sessionId);
            if (fp.isEmpty()) {
                return Optional.empty();
            }
            Path resolvedDir = adapter.resolveWorkingDirectory(sessionId).orElse(fallbackDir);
            if (resolvedDir == null) {
                return Optional.empty();
            }
            String title = adapter.resolveTitle(sessionId);
            if (title == null || title.isBlank()) title = sessionId;
            return Optional.of(new ChatSessionSummary(
                    sessionId, adapter.id(), title, adapter.id(), 0,
                    fp.get().lastModifiedMillis(), resolvedDir.toString()));
        } catch (IOException | RuntimeException ignored) {
            return Optional.empty();
        }
    }

    private Path resolveNativeFallbackDirectory(NativeRequest request) {
        if (request == null) return null;
        try {
            if (request.workingDirectory() != null && !request.workingDirectory().isBlank()) {
                return store.resolveRegisteredDirectory(request.workingDirectory());
            }
            if (request.projectId() != null && !request.projectId().isBlank()) {
                var match = store.read().projects().stream()
                        .filter(p -> p.id().equals(request.projectId()))
                        .findFirst();
                if (match.isPresent()) {
                    return store.resolveRegisteredDirectory(match.get().workingDirectory());
                }
            }
        } catch (IOException | IllegalArgumentException ignored) {
            // Fall through to adapter-resolved working directory.
        }
        return null;
    }

    /**
     * Upgrade an untouched 3rd-party vendor chat (previously defaulted to Kompile standard chat)
     * to its native vendor framework so typing into it resumes the vendor session bilaterally.
     */
    private ChatWorkspaceStore.Chat inNativeFramework(Path directory, ChatWorkspaceStore.Chat chat) throws IOException {
        if (chat.nativeSource() == null) return chat;
        String nativeFramework = ChatWorkspaceStore.nativeFramework(chat.nativeSource());
        if (nativeFramework == null
                || java.util.Objects.equals(chat.framework(), nativeFramework)
                || !transcripts.readTurns(chat.id()).isEmpty()
                || !store.useNativeFramework(directory, chat.id())) return chat;
        var updated = store.findChat(directory, chat.id());
        return updated == null ? chat : updated;
    }

    private ChatSourceAdapter nativeAdapter(String source) {
        if (source == null || !NATIVE_FRAMEWORKS.containsKey(source))
            throw new IllegalArgumentException("Unsupported native chat source");
        return sources.require(source);
    }

    @GetMapping public View workspace() throws IOException {
        Path directory = WebChatContext.workingDirectory();
        boolean enabled = WebChatContext.workspace() && directory != null;
        if (!enabled) return new View(false, directory == null ? null : directory.toString(), List.of());
        var sessions = transcripts.list();
        var storedProjects = store.read().projects();
        List<Path> projectDirs = new ArrayList<>();
        for (var project : storedProjects) {
            Path p = Path.of(project.workingDirectory());
            if (Files.isDirectory(p)) {
                try { projectDirs.add(p.toRealPath()); } catch (IOException ignored) { }
            }
        }
        Set<String> liveCliIds = ChatTranscriptRetention.liveCliSessionIds(transcripts.conversationsDirectory());
        Map<String, ChatTranscriptRetention.LiveRegistrySession> liveRegistry =
                ChatTranscriptRetention.liveRegistrySessions(transcripts.conversationsDirectory());
        Set<String> activeWebIds = harness != null ? harness.activeSessionIds() : Set.of();
        Map<String, Integer> activeProcCounts = ChatTranscriptRetention.activeProcessSessionCounts(
                kompileHome, projectDirs);

        Set<String> respondingCliIds = new java.util.LinkedHashSet<>();
        for (String id : liveCliIds) {
            boolean responding = CliLiveEventLog.readSnapshot(transcripts.conversationsDirectory(), id, true)
                    .map(CliLiveEventLog.LiveTurnSnapshot::inProgress).orElse(false);
            if (responding) {
                respondingCliIds.add(id);
            }
        }

        Set<String> allActiveIds = new java.util.LinkedHashSet<>();
        allActiveIds.addAll(respondingCliIds);
        allActiveIds.addAll(activeWebIds);
        allActiveIds.addAll(activeProcCounts.keySet());

        Map<String, String> activeReasons = new LinkedHashMap<>();
        for (String id : allActiveIds) {
            boolean isRespondingCli = respondingCliIds.contains(id);
            boolean isWeb = activeWebIds.contains(id);
            int procCount = activeProcCounts.getOrDefault(id, 0);
            String baseReason = isRespondingCli ? "CLI responding" : null;
            String combined = combineActiveReason(baseReason, isWeb, procCount);
            if (combined != null) {
                activeReasons.put(id, combined);
            }
        }

        long now = System.currentTimeMillis();
        Map<String, Long> sessionLastModified = new HashMap<>();
        Map<String, Long> recentSessionMillis = new LinkedHashMap<>();
        for (var session : sessions) {
            long lm = session.lastModifiedMillis();
            if (allActiveIds.contains(session.sessionId()) || liveCliIds.contains(session.sessionId())) {
                long liveMtime = CliLiveEventLog.fingerprint(transcripts.conversationsDirectory(), session.sessionId())
                        .map(ChatSourceAdapter.SessionFingerprint::lastModifiedMillis).orElse(0L);
                lm = Math.max(lm, liveMtime);
            }
            sessionLastModified.put(session.sessionId(), lm);
            if (!allActiveIds.contains(session.sessionId()) && lm > 0L
                    && (now - lm) >= 0L && (now - lm) < RECENTLY_ACTIVE_WINDOW_MS) {
                recentSessionMillis.put(session.sessionId(), lm);
            }
        }

        List<WorkspaceProject> projects = new ArrayList<>();
        for (var project : storedProjects) {
            Path root = Path.of(project.workingDirectory());
            // An offline/removed project must not hide every other project in the workspace.
            if (!Files.isDirectory(root)) {
                projects.add(WorkspaceProject.of(project, project.chats(), false));
                continue;
            }
            Path realRoot;
            try {
                realRoot = root.toRealPath();
            } catch (IOException unavailable) {
                projects.add(WorkspaceProject.of(project, project.chats(), false));
                continue;
            }
            if (!ChatAdapterSupport.pathsEqual(realRoot.toString(), root)) {
                projects.add(WorkspaceProject.of(project, project.chats(), false));
                continue;
            }
            root = realRoot;
            var chats = new LinkedHashMap<String, ChatWorkspaceStore.Chat>();
            for (var chat : project.chats()) {
                if (chat.nativeSource() != null) { chats.put(chat.id(), inNativeFramework(root, chat)); continue; }
                // Resolve old workspace aliases only when their original transcript exists.
                String id = transcripts.resolveSessionId(root, chat.id());
                String title = transcripts.readTitle(id);
                String resolvedName = (title == null || title.isBlank() || "(untitled)".equals(title))
                        ? chat.name()
                        : title;
                chats.put(id, new ChatWorkspaceStore.Chat(id, resolvedName,
                        chat.framework(), chat.model(), null, null, chat.route()));
            }
            for (var session : sessions) {
                if (session.sessionId().startsWith("subagent-") || session.workingDirectory() == null) continue;
                boolean isSessionActive = allActiveIds.contains(session.sessionId())
                        || liveCliIds.contains(session.sessionId());
                if (session.messageCount() == 0 && !isSessionActive) continue;
                try {
                    if (!Path.of(session.workingDirectory()).toRealPath().equals(root)) continue;
                } catch (IOException | IllegalArgumentException unavailable) {
                    // A removed folder or broken symlink in one transcript must not hide the others.
                    continue;
                }
                if (!"(untitled)".equals(session.title()) || !chats.containsKey(session.sessionId())) {
                    var existing = chats.get(session.sessionId());
                    if (existing != null && existing.nativeSource() != null) continue;
                    String resolvedTitle = (session.title() == null || session.title().isBlank() || "(untitled)".equals(session.title()))
                            ? (existing != null && existing.name() != null && !existing.name().isBlank() ? existing.name() : "(untitled)")
                            : session.title();
                    chats.put(session.sessionId(), new ChatWorkspaceStore.Chat(session.sessionId(), resolvedTitle,
                            existing == null ? null : existing.framework(), existing == null ? null : existing.model(),
                            null, null, existing == null ? null : existing.route()));
                }
            }
            // Surface live CLI sessions registered in sessions/registry.json for this project even
            // before their first turn flushes to a .txt transcript on disk.
            for (var reg : liveRegistry.values()) {
                if (reg.sessionId().startsWith("subagent-") || reg.projectDirectory().isBlank()
                        || chats.containsKey(reg.sessionId())) continue;
                try {
                    if (!Path.of(reg.projectDirectory()).toRealPath().equals(root)) continue;
                } catch (IOException | IllegalArgumentException unavailable) {
                    continue;
                }
                String title = transcripts.readTitle(reg.sessionId());
                if (title == null || title.isBlank() || "(untitled)".equals(title)) {
                    title = reg.title().isBlank() ? "Live CLI chat" : reg.title();
                }
                chats.put(reg.sessionId(), new ChatWorkspaceStore.Chat(reg.sessionId(), title,
                        null, null, null, null, null));
                long liveMtime = CliLiveEventLog.fingerprint(transcripts.conversationsDirectory(), reg.sessionId())
                        .map(ChatSourceAdapter.SessionFingerprint::lastModifiedMillis).orElse(System.currentTimeMillis());
                sessionLastModified.putIfAbsent(reg.sessionId(), liveMtime);
            }

            List<ChatWorkspaceStore.Chat> orderedChats = new ArrayList<>(chats.values());
            Map<String, Integer> insertionOrder = new HashMap<>();
            for (int i = 0; i < orderedChats.size(); i++) {
                insertionOrder.put(orderedChats.get(i).id(), i);
            }
            orderedChats.sort((a, b) -> {
                boolean aActive = isChatIdActive(a, allActiveIds);
                boolean bActive = isChatIdActive(b, allActiveIds);
                if (aActive != bActive) return aActive ? -1 : 1;
                // Keep inactive native-source reference rows in their stable store order;
                // sort Kompile chats (and active chats) by latest activity descending.
                if (aActive || (a.nativeSource() == null && b.nativeSource() == null)) {
                    long aMod = sessionLastModified.getOrDefault(a.id(), 0L);
                    long bMod = sessionLastModified.getOrDefault(b.id(), 0L);
                    if (aMod != bMod) return Long.compare(bMod, aMod);
                }
                return Integer.compare(
                        insertionOrder.getOrDefault(a.id(), 0),
                        insertionOrder.getOrDefault(b.id(), 0));
            });
            projects.add(WorkspaceProject.of(project, List.copyOf(orderedChats), true));
        }
        return new View(true, directory.toString(), List.copyOf(projects),
                discoverCodeFolders(projects, sessions), List.copyOf(allActiveIds),
                Map.copyOf(activeProcCounts), Map.copyOf(activeReasons), Map.copyOf(recentSessionMillis));
    }

    private static boolean isChatIdActive(ChatWorkspaceStore.Chat chat, Set<String> activeIds) {
        if (chat == null || activeIds.isEmpty()) return false;
        if (activeIds.contains(chat.id())) return true;
        return chat.nativeSessionId() != null && activeIds.contains(chat.nativeSessionId());
    }

    static String combineActiveReason(String baseReason, boolean activeWebRun, int runningProcesses) {
        String normalizedBase = (baseReason == null || baseReason.isBlank()) ? null : baseReason.trim();
        if (normalizedBase == null && activeWebRun) {
            normalizedBase = "Running";
        }
        if (runningProcesses <= 0) {
            return normalizedBase;
        }
        String procLabel = runningProcesses == 1 ? "1 process" : (runningProcesses + " processes");
        if (normalizedBase == null) {
            return runningProcesses == 1 ? "1 active process" : (runningProcesses + " active processes");
        }
        return normalizedBase + " · " + procLabel;
    }

    /**
     * Automatically discovers code folders known under the central {@code ~/.kompile} directory
     * (indexed codebases under {@code code-index/<project>/metadata.json}, CLI transcript working
     * directories under {@code conversations/}, and any folders under {@code projects/}).
     */
    @GetMapping("/discovered-projects")
    public List<DiscoveredProject> discoveredProjects() throws IOException {
        requireWorkspace();
        var workspaceProjects = store.read().projects().stream()
                .map(p -> WorkspaceProject.of(p, p.chats(), true)).toList();
        return discoverCodeFolders(workspaceProjects, transcripts.list());
    }

    private List<DiscoveredProject> discoverCodeFolders(List<WorkspaceProject> registeredProjects,
                                                        List<ChatSessionSummary> sessions) {
        Set<String> registered = new HashSet<>();
        for (var project : registeredProjects) {
            registered.add(project.workingDirectory());
        }
        var found = new LinkedHashMap<String, DiscoveredProject>();

        // 1. Indexed codebases under ~/.kompile/code-index/*/metadata.json
        Path codeIndexRoot = kompileHome.resolve("code-index");
        if (Files.isDirectory(codeIndexRoot)) {
            var mapper = ai.kompile.cli.common.util.JsonUtils.standardMapper();
            try (DirectoryStream<Path> dirs = Files.newDirectoryStream(codeIndexRoot)) {
                for (Path entry : dirs) {
                    if (!Files.isDirectory(entry)) continue;
                    Path metaFile = entry.resolve("metadata.json");
                    if (!Files.isRegularFile(metaFile)) continue;
                    try {
                        JsonNode meta = mapper.readTree(metaFile.toFile());
                        String rootPath = meta.path("rootPath").asText("");
                        if (rootPath.isBlank()) continue;
                        Path candidate = Path.of(rootPath);
                        if (!candidate.isAbsolute() || !Files.isDirectory(candidate)) continue;
                        Path real = candidate.toRealPath();
                        String key = real.toString();
                        String name = meta.path("projectId").asText("");
                        if (name.isBlank()) {
                            name = real.getFileName() == null ? key : real.getFileName().toString();
                        }
                        long ts = parseTimestampMillis(meta.path("indexedAt").asText(""), metaFile);
                        mergeDiscovered(found, new DiscoveredProject(name, key, "code-index", registered.contains(key), ts));
                    } catch (IOException | RuntimeException ignored) {
                        // A malformed or stale index metadata file must not hide other code folders.
                    }
                }
            } catch (IOException ignored) { }
        }

        // 2. Working directories recorded in ~/.kompile/conversations/*.txt
        if (sessions != null) {
            for (var session : sessions) {
                if (session.sessionId().startsWith("subagent-")) continue;
                String cwd = session.workingDirectory();
                if (cwd == null || cwd.isBlank()) continue;
                try {
                    Path candidate = Path.of(cwd);
                    if (!candidate.isAbsolute() || !Files.isDirectory(candidate)) continue;
                    Path real = candidate.toRealPath();
                    String key = real.toString();
                    String name = real.getFileName() == null ? key : real.getFileName().toString();
                    mergeDiscovered(found, new DiscoveredProject(
                            name, key, "conversations", registered.contains(key), session.lastModifiedMillis()));
                } catch (IOException | IllegalArgumentException ignored) { }
            }
        }

        // 3. Direct subdirectories under ~/.kompile/projects/ if present
        Path projectsDir = kompileHome.resolve("projects");
        if (Files.isDirectory(projectsDir)) {
            try (DirectoryStream<Path> dirs = Files.newDirectoryStream(projectsDir)) {
                for (Path entry : dirs) {
                    String fileName = entry.getFileName() == null ? "" : entry.getFileName().toString();
                    if (fileName.isBlank() || fileName.startsWith(".") || !Files.isDirectory(entry)) continue;
                    try {
                        Path real = entry.toRealPath();
                        String key = real.toString();
                        long ts = Files.getLastModifiedTime(real).toMillis();
                        mergeDiscovered(found, new DiscoveredProject(
                                fileName, key, "projects", registered.contains(key), ts));
                    } catch (IOException ignored) { }
                }
            } catch (IOException ignored) { }
        }

        return found.values().stream()
                .sorted(Comparator.comparingLong(DiscoveredProject::lastActivityMillis).reversed()
                        .thenComparing(p -> p.name().toLowerCase(Locale.ROOT)))
                .limit(MAX_DISCOVERED_PROJECTS)
                .toList();
    }

    private static void mergeDiscovered(LinkedHashMap<String, DiscoveredProject> map, DiscoveredProject incoming) {
        DiscoveredProject existing = map.get(incoming.workingDirectory());
        if (existing == null) {
            map.put(incoming.workingDirectory(), incoming);
            return;
        }
        String source = "code-index".equals(existing.source()) ? existing.source() : incoming.source();
        long latest = Math.max(existing.lastActivityMillis(), incoming.lastActivityMillis());
        map.put(incoming.workingDirectory(), new DiscoveredProject(
                existing.name(), existing.workingDirectory(), source, existing.registered() || incoming.registered(), latest));
    }

    private static long parseTimestampMillis(String iso, Path fallbackFile) {
        if (iso != null && !iso.isBlank()) {
            try { return Instant.parse(iso).toEpochMilli(); }
            catch (Exception ignored) { }
        }
        try { return Files.getLastModifiedTime(fallbackFile).toMillis(); }
        catch (IOException ignored) { return 0L; }
    }

    /** Browse directories on the host so the user can load any local project folder without typing paths. */
    public DirectoryBrowse browse(String path) {
        return browse(path, false);
    }

    @GetMapping("/browse")
    public DirectoryBrowse browse(
            @RequestParam(required = false) String path,
            @RequestParam(required = false, defaultValue = "false") boolean includeHidden) {
        requireWorkspace();
        return browseDirectory(path, includeHidden);
    }

    /**
     * Shared host directory browser used by workspace folder selection and 3rd-party harness path picking.
     * Returns host filesystem roots (e.g. Windows drive letters) and the user's home directory alongside
     * subdirectories so the UI can navigate freely across drives and optional hidden folders.
     */
    public static DirectoryBrowse browseDirectory(String path, boolean includeHidden) {
        try {
            Path homeDir = resolveUserHome();
            Path target;
            if (path == null || path.isBlank()) {
                Path handoff = null;
                try {
                    handoff = WebChatContext.workingDirectory();
                } catch (IOException ignored) {
                }
                target = handoff != null && Files.isDirectory(handoff) ? handoff : homeDir;
            } else {
                String trimmed = path.trim();
                if (trimmed.length() > 4096 || trimmed.chars().anyMatch(Character::isISOControl))
                    throw new IllegalArgumentException("Invalid directory path");
                // Accept bare Windows drive designators like "C:" by normalizing to "C:\".
                if (trimmed.length() == 2 && Character.isLetter(trimmed.charAt(0)) && trimmed.charAt(1) == ':') {
                    trimmed = trimmed + "\\";
                }
                target = Path.of(trimmed);
                if (!target.isAbsolute())
                    throw new IllegalArgumentException("Select an absolute directory on the host running Kompile");
            }
            if (!Files.isDirectory(target))
                throw new IllegalArgumentException("Directory does not exist: " + target);
            Path real = target.toRealPath();
            List<BrowseEntry> entries = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(real)) {
                for (Path child : stream) {
                    String name = child.getFileName() == null ? "" : child.getFileName().toString();
                    if (name.isBlank()) continue;
                    if (!includeHidden && name.startsWith(".")) continue;
                    if (!Files.isDirectory(child)) continue;
                    boolean gitRepo = Files.exists(child.resolve(".git"));
                    entries.add(new BrowseEntry(name, child.toString(), gitRepo));
                }
            }
            entries.sort(Comparator.comparing(e -> e.name().toLowerCase(Locale.ROOT)));
            if (entries.size() > MAX_BROWSE_ENTRIES) {
                entries = new ArrayList<>(entries.subList(0, MAX_BROWSE_ENTRIES));
            }
            Path parent = real.getParent();
            return new DirectoryBrowse(
                    real.toString(),
                    parent == null ? null : parent.toString(),
                    List.copyOf(entries),
                    listHostRoots(),
                    homeDir != null ? homeDir.toString() : null);
        } catch (IOException | IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        }
    }

    private static Path resolveUserHome() {
        Path raw = Path.of(System.getProperty("user.home", ".")).toAbsolutePath().normalize();
        try {
            return Files.isDirectory(raw) ? raw.toRealPath() : raw;
        } catch (IOException ignored) {
            return raw;
        }
    }

    private static List<String> listHostRoots() {
        File[] rawRoots = File.listRoots();
        if (rawRoots == null || rawRoots.length == 0) {
            return List.of();
        }
        List<String> roots = new ArrayList<>(rawRoots.length);
        for (File root : rawRoots) {
            if (root != null) {
                roots.add(root.getPath());
            }
        }
        roots.sort(String.CASE_INSENSITIVE_ORDER);
        return List.copyOf(roots);
    }

    @PostMapping("/projects") public WorkspaceProject addProject(@RequestBody ProjectRequest request) {
        requireWorkspace();
        try {
            String directory = request == null ? null : request.workingDirectory();
            if (directory == null || directory.isBlank() || directory.length() > 4096 || !Path.of(directory).isAbsolute())
                throw new IllegalArgumentException("Select an absolute directory on the host running Kompile");
            var project = store.register(Path.of(directory));
            return workspace().projects().stream().filter(p -> p.id().equals(project.id())).findFirst().orElseThrow();
        } catch (IOException | IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        }
    }

    @PostMapping("/projects/new")
    public WorkspaceProject newProject(@RequestBody NewProjectRequest request) {
        requireWorkspace();
        try {
            String parent = request == null ? null : request.parentDirectory();
            if (parent == null || parent.isBlank() || parent.length() > 4096)
                throw new IllegalArgumentException("Select an absolute parent directory on the host running Kompile");
            ChatWorkspaceStore.Project created = store.createProject(Path.of(parent), request.name());
            return WorkspaceProject.of(created, created.chats(), true);
        } catch (IOException | IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        }
    }

    @DeleteMapping("/projects/{projectId}")
    public void removeProject(@PathVariable String projectId) {
        requireWorkspace();
        try {
            if (!store.removeProject(projectId)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown project");
            }
        } catch (IOException | IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        }
    }

    @PostMapping("/projects/{projectId}/chats")
    public ChatWorkspaceStore.Chat createChat(@PathVariable String projectId, @RequestBody ChatRequest request) {
        requireWorkspace();
        try { return store.createChat(projectId, request == null ? null : request.name(),
                request == null ? null : request.framework(), request == null ? null : request.model()); }
        catch (IOException | IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        }
    }

    @PostMapping("/projects/{projectId}/chat-setup/options")
    public com.fasterxml.jackson.databind.JsonNode setupOptions(@PathVariable String projectId,
                                                               @RequestBody(required = false) SetupRequest request) {
        requireWorkspace();
        try {
            Path directory = setupDirectory(projectId);
            var payload = ai.kompile.cli.common.util.JsonUtils.standardMapper().createObjectNode().put("action", "catalog");
            if (request != null && request.selection() != null) payload.set("selection", request.selection());
            if (request != null && Boolean.TRUE.equals(request.refresh())) payload.put("refresh", true);
            return harness.setupChat(directory.toString(), payload);
        } catch (IOException | IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid chat setup project", invalid);
        }
    }

    @PostMapping("/projects/{projectId}/chat-setup/create")
    public ChatWorkspaceStore.Chat setupCreate(@PathVariable String projectId, @RequestBody SetupRequest request) {
        requireWorkspace();
        try {
            Path directory = setupDirectory(projectId);
            if (request == null || request.selection() == null || !request.selection().isObject())
                throw new IllegalArgumentException("Choose chat setup options");
            String title = request.name() == null || request.name().isBlank() ? "New Chat" : request.name().strip();
            if (title.length() > 256 || title.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("Invalid chat title");
            String id = java.util.UUID.randomUUID().toString();
            var payload = ai.kompile.cli.common.util.JsonUtils.standardMapper().createObjectNode()
                    .put("action", "create").put("sessionId", id);
            payload.set("selection", request.selection());
            var result = harness.setupChat(directory.toString(), payload);
            if (!result.path("ok").asBoolean(false))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        result.path("status").asText("Chat setup failed; no chat was created"));
            return store.createChat(projectId, title, result.path("framework").asText("standard"),
                    result.path("model").asText(null), id);
        } catch (IOException | IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot create configured chat", invalid);
        }
    }

    private Path setupDirectory(String projectId) throws IOException {
        var project = store.read().projects().stream().filter(p -> p.id().equals(projectId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown project"));
        return store.resolveRegisteredDirectory(project.workingDirectory());
    }

    /**
     * Lists resumable local conversations across Kompile and native third-party CLI harnesses
     * for the in-browser Resume / Resume All flow under New Chat.
     */
    @GetMapping("/resumable")
    public ResumableChatsResponse resumable(
            @RequestParam(required = false) String projectId,
            @RequestParam(defaultValue = "project") String scope,
            @RequestParam(defaultValue = "all") String source,
            @RequestParam(required = false) String query,
            @RequestParam(required = false) Integer activeWithinMinutes,
            @RequestParam(required = false) Integer limit,
            @RequestParam(defaultValue = "false") boolean refresh) {
        requireWorkspace();
        int effectiveLimit = normalizeResumableLimit(limit);
        boolean allProjects = "all".equalsIgnoreCase(scope) || projectId == null || projectId.isBlank();
        String sourceFilter = (source == null || source.isBlank() || "all".equalsIgnoreCase(source.trim()))
                ? "all" : source.trim().toLowerCase(Locale.ROOT);
        if (!"all".equals(sourceFilter) && !"kompile".equals(sourceFilter)
                && !NATIVE_FRAMEWORKS.containsKey(sourceFilter)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported chat source: " + source);
        }

        List<NativeSource> availableSources = new ArrayList<>();
        availableSources.add(new NativeSource("kompile", "Kompile"));
        availableSources.addAll(nativeSources());

        List<ChatWorkspaceStore.Project> storedProjects;
        try {
            storedProjects = store.read().projects();
        } catch (IOException io) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Unable to read workspace projects", io);
        }

        Map<String, ChatWorkspaceStore.Project> projectsByRealPath = new HashMap<>();
        List<Path> projectDirs = new ArrayList<>();
        for (ChatWorkspaceStore.Project project : storedProjects) {
            projectsByRealPath.put(project.workingDirectory(), project);
            Path p = Path.of(project.workingDirectory());
            if (Files.isDirectory(p)) {
                try {
                    Path real = p.toRealPath();
                    projectsByRealPath.put(real.toString(), project);
                    projectDirs.add(real);
                } catch (IOException ignored) { }
            }
        }

        ChatWorkspaceStore.Project scopedProject = null;
        Path scopedDir = null;
        if (!allProjects) {
            scopedProject = storedProjects.stream().filter(p -> p.id().equals(projectId)).findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown project"));
            try {
                scopedDir = store.resolveRegisteredDirectory(scopedProject.workingDirectory());
            } catch (IOException | IllegalArgumentException unavailable) {
                return new ResumableChatsResponse(List.of(), List.copyOf(availableSources),
                        List.of("Project folder is unavailable on disk"), 0);
            }
        }

        Set<String> liveCliIds = ChatTranscriptRetention.liveCliSessionIds(transcripts.conversationsDirectory());
        Map<String, ChatTranscriptRetention.LiveRegistrySession> liveRegistry =
                ChatTranscriptRetention.liveRegistrySessions(transcripts.conversationsDirectory());
        Set<String> activeWebIds = harness != null ? harness.activeSessionIds() : Set.of();
        Map<String, Integer> activeProcCounts = ChatTranscriptRetention.activeProcessSessionCounts(
                kompileHome, allProjects ? projectDirs : List.of(scopedDir));

        Set<String> respondingCliIds = new java.util.LinkedHashSet<>();
        for (String id : liveCliIds) {
            boolean responding = CliLiveEventLog.readSnapshot(transcripts.conversationsDirectory(), id, true)
                    .map(CliLiveEventLog.LiveTurnSnapshot::inProgress).orElse(false);
            if (responding) {
                respondingCliIds.add(id);
            }
        }
        Set<String> allActiveIds = new java.util.LinkedHashSet<>();
        allActiveIds.addAll(respondingCliIds);
        allActiveIds.addAll(activeWebIds);
        allActiveIds.addAll(activeProcCounts.keySet());

        List<ResumableChat> collected = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        if ("all".equals(sourceFilter) || "kompile".equals(sourceFilter)) {
            collectKompileResumable(collected, warnings, scopedDir, projectsByRealPath,
                    liveCliIds, liveRegistry, respondingCliIds, activeWebIds, activeProcCounts, allActiveIds);
        }

        List<ChatSourceAdapter> nativeAdapters = sources.all().stream()
                .filter(a -> NATIVE_FRAMEWORKS.containsKey(a.id()))
                .filter(a -> "all".equals(sourceFilter) || a.id().equalsIgnoreCase(sourceFilter))
                .toList();
        if (!nativeAdapters.isEmpty()) {
            collectNativeResumable(collected, warnings, nativeAdapters, allProjects ? null : projectId,
                    scopedProject, projectsByRealPath, effectiveLimit, refresh,
                    respondingCliIds, activeWebIds, activeProcCounts);
        }

        long now = System.currentTimeMillis();
        long cutoffMillis = (activeWithinMinutes != null && activeWithinMinutes > 0)
                ? now - (activeWithinMinutes.longValue() * 60_000L) : Long.MIN_VALUE;
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);

        List<ResumableChat> filtered = collected.stream()
                .filter(item -> cutoffMillis == Long.MIN_VALUE || item.active() || item.lastModifiedMillis() >= cutoffMillis)
                .filter(item -> needle.isEmpty() || matchesResumableQuery(item, needle))
                .sorted(Comparator
                        .comparing(ResumableChat::active).reversed()
                        .thenComparing(Comparator.comparingLong(ResumableChat::lastModifiedMillis).reversed())
                        .thenComparing(item -> item.title() == null ? "" : item.title(), String.CASE_INSENSITIVE_ORDER))
                .toList();

        int totalMatching = filtered.size();
        List<ResumableChat> bounded = totalMatching > effectiveLimit
                ? filtered.subList(0, effectiveLimit) : filtered;
        return new ResumableChatsResponse(List.copyOf(bounded), List.copyOf(availableSources),
                List.copyOf(warnings), totalMatching);
    }

    /**
     * Resumes one or more local conversations (Kompile or native vendor CLI) directly into the
     * web harness workspace, registering their project directory if not already connected.
     */
    @PostMapping("/resume")
    public ResumeResponse resume(@RequestBody ResumeRequest request) {
        requireWorkspace();
        List<ResumeTarget> targets = normalizeResumeTargets(request);
        if (targets.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Select at least one chat to resume");
        }
        if (targets.size() > MAX_BATCH_RESUME) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Cannot resume more than " + MAX_BATCH_RESUME + " chats at once");
        }

        List<ResumedChat> resumed = new ArrayList<>();
        List<ResumeError> errors = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        for (ResumeTarget target : targets) {
            String src = (target.source() == null || target.source().isBlank())
                    ? "kompile" : target.source().trim().toLowerCase(Locale.ROOT);
            String sid = target.sessionId() == null ? "" : target.sessionId().trim();
            if (sid.isEmpty()) {
                errors.add(new ResumeError(src, sid, "Select a chat session to resume"));
                continue;
            }
            if (!seen.add(src + "\0" + sid)) {
                continue;
            }
            try {
                if ("kompile".equals(src)) {
                    resumed.add(resumeKompileSession(target, sid));
                } else if (NATIVE_FRAMEWORKS.containsKey(src)) {
                    NativeSelection selected = openNative(new NativeRequest(
                            src, sid, target.projectId(), target.workingDirectory()));
                    WorkspaceProject wp = WorkspaceProject.of(selected.project(), selected.project().chats(), true);
                    resumed.add(new ResumedChat(wp, selected.chat(), src, sid));
                } else {
                    errors.add(new ResumeError(src, sid, "Unsupported chat source: " + src));
                }
            } catch (ResponseStatusException rse) {
                String msg = rse.getReason() != null ? rse.getReason() : "Unable to resume chat";
                errors.add(new ResumeError(src, sid, msg));
            } catch (IOException | IllegalArgumentException invalid) {
                String msg = invalid.getMessage() != null && !invalid.getMessage().isBlank()
                        ? invalid.getMessage() : "Unable to resume chat";
                errors.add(new ResumeError(src, sid, msg));
            }
        }

        if (resumed.isEmpty() && !errors.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, errors.get(0).error());
        }
        return new ResumeResponse(List.copyOf(resumed), List.copyOf(errors));
    }

    /**
     * Resolves and opens a chat by ID across already-registered workspace projects, local Kompile
     * transcripts, and local native vendor CLI stores (when {@code source} is omitted or explicit).
     * Enables direct bookmarkable / shareable {@code /#/chat/<chatId>} URLs without requiring a
     * {@code workingDirectory} or {@code source} query parameter.
     */
    @PostMapping("/open")
    public ResumedChat openById(@RequestBody OpenByIdRequest request) {
        requireWorkspace();
        String sid = request == null || request.sessionId() == null ? "" : request.sessionId().trim();
        if (sid.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Chat ID is required");
        }
        if (sid.startsWith("subagent-")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Select a top-level chat session");
        }
        String src = request.source() == null || request.source().isBlank()
                ? "" : request.source().trim().toLowerCase(Locale.ROOT);

        // 1. Fast path: already registered in one of the connected workspace projects.
        if (src.isEmpty() || "kompile".equals(src)) {
            try {
                for (var project : store.read().projects()) {
                    for (var chat : project.chats()) {
                        if (sid.equals(chat.id()) || (chat.nativeSessionId() != null && sid.equals(chat.nativeSessionId()))) {
                            WorkspaceProject wp = WorkspaceProject.of(project, project.chats(), true);
                            String resolvedSource = chat.nativeSource() != null && !chat.nativeSource().isBlank()
                                    ? chat.nativeSource() : "kompile";
                            return new ResumedChat(wp, chat, resolvedSource, sid);
                        }
                    }
                }
            } catch (IOException ignored) {
                // Fall through to transcript & native lookup.
            }
        }

        // 2. Explicit native vendor source.
        if (!src.isEmpty() && !"kompile".equals(src)) {
            if (!NATIVE_FRAMEWORKS.containsKey(src)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported chat source: " + src);
            }
            try {
                NativeSelection selected = openNative(new NativeRequest(
                        src, sid, request.workingDirectory(), request.projectId()));
                WorkspaceProject wp = WorkspaceProject.of(selected.project(), selected.project().chats(), true);
                return new ResumedChat(wp, selected.chat(), src, sid);
            } catch (ResponseStatusException rse) {
                throw rse;
            } catch (IllegalArgumentException invalid) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                        invalid.getMessage() != null ? invalid.getMessage() : "Chat session not found: " + sid);
            }
        }

        // 3. Local Kompile transcript (auto-resolves workingDirectory from transcript or live registry).
        try {
            return resumeKompileSession(
                    new ResumeTarget("kompile", sid, request.projectId(), request.workingDirectory()), sid);
        } catch (IOException | IllegalArgumentException kompileMiss) {
            if ("kompile".equals(src)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                        kompileMiss.getMessage() != null ? kompileMiss.getMessage() : "Chat session not found: " + sid);
            }
        }

        // 4. Auto-detect local native vendor CLI session when source was not specified in the URL.
        Path fallbackDir = resolveNativeFallbackDirectory(new NativeRequest(
                null, sid, request.workingDirectory(), request.projectId()));
        for (ChatSourceAdapter adapter : sources.all()) {
            if (!NATIVE_FRAMEWORKS.containsKey(adapter.id())) continue;
            boolean matched = findCachedNativeSession(adapter.id(), sid, fallbackDir).isPresent()
                    || probeDirectNativeSession(adapter, sid, fallbackDir).isPresent();
            if (!matched) {
                try {
                    matched = adapter.list().stream()
                            .anyMatch(s -> sid.equals(s.sessionId()) && !s.sessionId().startsWith("subagent-"));
                } catch (IOException ignored) {
                    matched = false;
                }
            }
            if (matched) {
                try {
                    NativeSelection selected = openNative(new NativeRequest(
                            adapter.id(), sid, request.workingDirectory(), request.projectId()));
                    WorkspaceProject wp = WorkspaceProject.of(selected.project(), selected.project().chats(), true);
                    return new ResumedChat(wp, selected.chat(), adapter.id(), sid);
                } catch (Exception ignored) {
                    // Continue scanning remaining adapters.
                }
            }
        }

        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Chat session not found: " + sid);
    }

    /**
     * Creates an explicit, frozen read-only public share snapshot for a local or peer chat.
     * The snapshot uses an unguessable {@code shr_...} token and omits host filesystem paths.
     */
    @PostMapping("/shares")
    public CreateShareResponse createShare(@RequestBody CreateShareRequest request) {
        requireWorkspace();
        String sid = request == null || request.sessionId() == null ? "" : request.sessionId().trim();
        if (sid.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Chat ID is required");
        }
        String peer = request.peer() == null ? "" : request.peer().trim();
        String requestedSource = request.source() == null ? "" : request.source().trim().toLowerCase(Locale.ROOT);
        String explicitTitle = request.title() == null ? "" : request.title().trim();

        String title;
        String source;
        String sourceDisplayName;
        String model = null;
        List<RichTurn> turns;

        if (!peer.isEmpty() && !"local".equalsIgnoreCase(peer)) {
            PeerTranscript pt = peerTranscript(peer, sid, requestedSource.isEmpty() ? "kompile" : requestedSource, 500, null);
            title = !explicitTitle.isEmpty() ? explicitTitle : pt.title();
            source = pt.source();
            sourceDisplayName = pt.sourceDisplayName();
            model = pt.metadata() != null ? pt.metadata().model() : null;
            turns = pt.turns();
        } else {
            ResumedChat opened = openById(new OpenByIdRequest(
                    sid,
                    requestedSource.isEmpty() ? null : requestedSource,
                    request.workingDirectory(),
                    null));
            RichTranscript rt = richTranscript(opened.project().workingDirectory(), opened.chat().id(), 500, null);
            title = !explicitTitle.isEmpty() ? explicitTitle
                    : (opened.chat().name() != null && !opened.chat().name().isBlank() ? opened.chat().name() : opened.chat().id());
            source = rt.metadata() != null && rt.metadata().source() != null ? rt.metadata().source() : opened.source();
            sourceDisplayName = rt.metadata() != null && rt.metadata().sourceDisplayName() != null
                    ? rt.metadata().sourceDisplayName()
                    : ("kompile".equalsIgnoreCase(source) ? "Kompile" : source);
            model = rt.metadata() != null && rt.metadata().model() != null
                    ? rt.metadata().model()
                    : opened.chat().model();
            turns = rt.turns();
        }

        try {
            SharedChatStore.SharedChatSnapshot snapshot = sharedChatStore().create(
                    title, source, sourceDisplayName, model, turns);
            return new CreateShareResponse(
                    snapshot.shareId(),
                    "/#/share/" + snapshot.shareId(),
                    "/share/" + snapshot.shareId(),
                    snapshot.title(),
                    snapshot.createdAt(),
                    snapshot.turnCount());
        } catch (IOException ioe) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Failed to save shared chat snapshot", ioe);
        }
    }

    /** Public read-only fetch of a shared chat snapshot by its share token. */
    @GetMapping("/shares/{shareId}")
    public SharedChatStore.SharedChatSnapshot getShare(@PathVariable String shareId) {
        try {
            return sharedChatStore().read(shareId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Shared chat not found"));
        } catch (IOException ioe) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Failed to read shared chat snapshot", ioe);
        }
    }

    /** Revokes (deletes) an existing public share snapshot. */
    @DeleteMapping("/shares/{shareId}")
    public Map<String, Object> deleteShare(@PathVariable String shareId) {
        requireWorkspace();
        try {
            boolean deleted = sharedChatStore().delete(shareId);
            if (!deleted) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Shared chat not found");
            }
            return Map.of("revoked", true, "shareId", shareId);
        } catch (IOException ioe) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Failed to revoke shared chat snapshot", ioe);
        }
    }

    private SharedChatStore sharedChatStore() {
        return new SharedChatStore(kompileHome.resolve("shared-chats"));
    }

    private static int normalizeResumableLimit(Integer limit) {
        if (limit == null || limit <= 0) return DEFAULT_RESUMABLE_LIMIT;
        return Math.min(limit, MAX_RESUMABLE_LIMIT);
    }

    private static List<ResumeTarget> normalizeResumeTargets(ResumeRequest request) {
        if (request == null) return List.of();
        if (request.sessions() != null && !request.sessions().isEmpty()) {
            return request.sessions().stream().filter(Objects::nonNull).toList();
        }
        if (request.sessionId() != null && !request.sessionId().isBlank()) {
            return List.of(new ResumeTarget(request.source(), request.sessionId(),
                    request.projectId(), request.workingDirectory()));
        }
        return List.of();
    }

    private void collectKompileResumable(
            List<ResumableChat> out,
            List<String> warnings,
            Path scopedDir,
            Map<String, ChatWorkspaceStore.Project> projectsByRealPath,
            Set<String> liveCliIds,
            Map<String, ChatTranscriptRetention.LiveRegistrySession> liveRegistry,
            Set<String> respondingCliIds,
            Set<String> activeWebIds,
            Map<String, Integer> activeProcCounts,
            Set<String> allActiveIds) {
        Map<String, ResumableChat> byId = new LinkedHashMap<>();
        try {
            List<ChatSessionSummary> sessions = transcripts.list();
            for (ChatSessionSummary session : sessions) {
                String sid = session.sessionId();
                if (sid == null || sid.isBlank() || sid.startsWith("subagent-")) continue;
                boolean isActive = allActiveIds.contains(sid);
                boolean isLiveCli = liveCliIds.contains(sid);
                if (session.messageCount() == 0 && !isActive && !isLiveCli) continue;

                Path resolvedDir = resolveNormalizedDirectorySafe(session.workingDirectory());
                if (scopedDir != null && (resolvedDir == null || !ChatAdapterSupport.pathsEqual(resolvedDir.toString(), scopedDir))) {
                    continue;
                }
                String dirStr = resolvedDir != null ? resolvedDir.toString() : session.workingDirectory();
                ChatWorkspaceStore.Project project = dirStr == null ? null : projectsByRealPath.get(dirStr);
                ChatWorkspaceStore.Chat storedChat = project == null ? null
                        : project.chats().stream().filter(c -> sid.equals(c.id())).findFirst().orElse(null);
                // Native references are listed under their own vendor source to avoid duplicate rows.
                if (storedChat != null && storedChat.nativeSource() != null) continue;

                long lm = session.lastModifiedMillis();
                if (isActive || isLiveCli) {
                    long liveMtime = CliLiveEventLog.fingerprint(transcripts.conversationsDirectory(), sid)
                            .map(ChatSourceAdapter.SessionFingerprint::lastModifiedMillis).orElse(0L);
                    lm = Math.max(lm, liveMtime);
                }
                String reason = combineActiveReason(
                        respondingCliIds.contains(sid) ? "CLI responding" : null,
                        activeWebIds.contains(sid),
                        activeProcCounts.getOrDefault(sid, 0));
                String title = resolveFriendlyTitle(session.title(),
                        storedChat != null ? storedChat.name() : null, sid);
                String projectName = project != null ? project.name() : folderBaseName(dirStr);
                String model = session.model() != null ? session.model()
                        : (storedChat != null ? storedChat.model() : null);

                byId.put(sid, new ResumableChat(
                        sid, "kompile", "Kompile", title, session.agent(), model, session.provider(),
                        dirStr, project == null ? null : project.id(), projectName,
                        session.messageCount(), lm, isActive, reason));
            }
        } catch (IOException | RuntimeException failure) {
            warnings.add("Kompile: " + (failure.getMessage() == null ? "Unable to list conversations" : failure.getMessage()));
        }

        // Also surface live CLI sessions registered before their first turn flushes to disk.
        for (ChatTranscriptRetention.LiveRegistrySession reg : liveRegistry.values()) {
            String sid = reg.sessionId();
            if (sid == null || sid.isBlank() || sid.startsWith("subagent-") || byId.containsKey(sid)) continue;
            Path resolvedDir = resolveNormalizedDirectorySafe(reg.projectDirectory());
            if (scopedDir != null && (resolvedDir == null || !ChatAdapterSupport.pathsEqual(resolvedDir.toString(), scopedDir))) {
                continue;
            }
            String dirStr = resolvedDir != null ? resolvedDir.toString() : reg.projectDirectory();
            ChatWorkspaceStore.Project project = dirStr == null ? null : projectsByRealPath.get(dirStr);
            String title = null;
            try { title = transcripts.readTitle(sid); } catch (IOException ignored) { }
            title = resolveFriendlyTitle(title, reg.title().isBlank() ? "Live CLI chat" : reg.title(), sid);
            long liveMtime = CliLiveEventLog.fingerprint(transcripts.conversationsDirectory(), sid)
                    .map(ChatSourceAdapter.SessionFingerprint::lastModifiedMillis)
                    .orElse(System.currentTimeMillis());
            boolean isActive = allActiveIds.contains(sid);
            String reason = combineActiveReason(
                    respondingCliIds.contains(sid) ? "CLI responding" : "Live CLI session",
                    activeWebIds.contains(sid),
                    activeProcCounts.getOrDefault(sid, 0));
            byId.put(sid, new ResumableChat(
                    sid, "kompile", "Kompile", title, null, null, null,
                    dirStr, project == null ? null : project.id(),
                    project != null ? project.name() : folderBaseName(dirStr),
                    0, liveMtime, isActive || liveCliIds.contains(sid), reason));
        }

        out.addAll(byId.values());
    }

    private void collectNativeResumable(
            List<ResumableChat> out,
            List<String> warnings,
            List<ChatSourceAdapter> nativeAdapters,
            String scopedProjectId,
            ChatWorkspaceStore.Project scopedProject,
            Map<String, ChatWorkspaceStore.Project> projectsByRealPath,
            int perSourceLimit,
            boolean refresh,
            Set<String> respondingCliIds,
            Set<String> activeWebIds,
            Map<String, Integer> activeProcCounts) {
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(nativeAdapters.size(), 6), r -> {
            Thread t = new Thread(r, "kompile-resumable-native");
            t.setDaemon(true);
            return t;
        });
        try {
            List<CompletableFuture<NativeFolder>> futures = nativeAdapters.stream()
                    .map(adapter -> CompletableFuture.supplyAsync(() -> {
                        if (scopedProjectId != null) {
                            return projectNativeFolder(scopedProjectId, adapter.id(), refresh, perSourceLimit);
                        }
                        return listAllNativeForResumable(adapter, perSourceLimit,
                                respondingCliIds, activeWebIds, activeProcCounts);
                    }, pool))
                    .toList();
            long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(NATIVE_FOLDER_TIMEOUT_MS);
            for (int i = 0; i < nativeAdapters.size(); i++) {
                ChatSourceAdapter adapter = nativeAdapters.get(i);
                long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
                try {
                    NativeFolder folder = futures.get(i).get(remainingMs, TimeUnit.MILLISECONDS);
                    if (folder.error() != null && !folder.error().isBlank()) {
                        warnings.add(adapter.displayName() + ": " + folder.error());
                    }
                    if (folder.chats() == null) continue;
                    Map<String, String> reasons = folder.activeSessionReasons() == null
                            ? Map.of() : folder.activeSessionReasons();
                    for (ChatSessionSummary s : folder.chats()) {
                        if (s.sessionId() == null || s.sessionId().isBlank() || s.sessionId().startsWith("subagent-")) {
                            continue;
                        }
                        Path resolvedDir = resolveNormalizedDirectorySafe(s.workingDirectory());
                        String dirStr = resolvedDir != null ? resolvedDir.toString()
                                : (s.workingDirectory() != null && !s.workingDirectory().isBlank()
                                ? s.workingDirectory()
                                : (scopedProject != null ? scopedProject.workingDirectory() : null));
                        ChatWorkspaceStore.Project project = dirStr == null ? scopedProject
                                : projectsByRealPath.getOrDefault(dirStr, scopedProject);
                        String activeReason = reasons.get(s.sessionId());
                        String title = resolveFriendlyTitle(s.title(), null, s.sessionId());
                        out.add(new ResumableChat(
                                s.sessionId(),
                                adapter.id(),
                                adapter.displayName(),
                                title,
                                s.agent(),
                                s.model(),
                                s.provider(),
                                dirStr,
                                project == null ? null : project.id(),
                                project != null ? project.name() : folderBaseName(dirStr),
                                s.messageCount(),
                                s.lastModifiedMillis(),
                                activeReason != null,
                                activeReason));
                    }
                } catch (Exception timedOut) {
                    futures.get(i).cancel(true);
                    warnings.add(adapter.displayName() + ": Timed out reading chats");
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private NativeFolder listAllNativeForResumable(
            ChatSourceAdapter adapter,
            int limit,
            Set<String> respondingCliIds,
            Set<String> activeWebIds,
            Map<String, Integer> activeProcCounts) {
        try {
            List<ChatSessionSummary> sessions = adapter.list(limit).stream()
                    .filter(s -> s.sessionId() != null && !s.sessionId().startsWith("subagent-"))
                    .map(ChatWorkspaceController::truncateNativeSummaryTitle)
                    .toList();
            Map<String, String> activeReasons = new LinkedHashMap<>();
            for (ChatSessionSummary s : sessions) {
                String sid = s.sessionId();
                String reason = combineActiveReason(
                        respondingCliIds.contains(sid) ? "CLI responding" : null,
                        activeWebIds.contains(sid),
                        activeProcCounts.getOrDefault(sid, 0));
                if (reason != null) {
                    activeReasons.put(sid, reason);
                }
            }
            return new NativeFolder(adapter.id(), adapter.displayName(), sessions, null,
                    null, null, Map.copyOf(activeReasons));
        } catch (IOException | RuntimeException unavailable) {
            return new NativeFolder(adapter.id(), adapter.displayName(), List.of(),
                    unavailable.getMessage() == null || unavailable.getMessage().isBlank()
                            ? "Cannot read vendor chats" : unavailable.getMessage());
        }
    }

    private ResumedChat resumeKompileSession(ResumeTarget target, String sessionId) throws IOException {
        if (sessionId.startsWith("subagent-")) {
            throw new IllegalArgumentException("Select a top-level chat session");
        }
        String safeId = ChatAdapterSupport.safeSessionId(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Invalid chat session id"));
        Map<String, ChatTranscriptRetention.LiveRegistrySession> liveRegistry =
                ChatTranscriptRetention.liveRegistrySessions(transcripts.conversationsDirectory());

        Path resolved = transcripts.resolveWorkingDirectory(safeId).orElse(null);
        if (resolved == null) {
            ChatTranscriptRetention.LiveRegistrySession live = liveRegistry.get(safeId);
            if (live != null && live.projectDirectory() != null && !live.projectDirectory().isBlank()) {
                resolved = Path.of(live.projectDirectory());
            }
        }
        if (resolved == null) {
            resolved = resolveNativeFallbackDirectory(new NativeRequest(
                    "kompile", safeId, target.projectId(), target.workingDirectory()));
        }
        if (resolved == null || !Files.isDirectory(resolved)) {
            throw new IllegalArgumentException("Conversation working directory is unavailable");
        }
        Path directory = resolved.toRealPath();
        String canonicalId = transcripts.resolveSessionId(directory, safeId);
        if (canonicalId.startsWith("subagent-")) {
            throw new IllegalArgumentException("Select a top-level chat session");
        }

        boolean transcriptExists = Files.isRegularFile(
                transcripts.conversationsDirectory().resolve(canonicalId + ".txt"));
        ChatTranscriptRetention.LiveRegistrySession live = liveRegistry.get(canonicalId);
        ChatWorkspaceStore.Project registered = store.register(directory);
        ChatWorkspaceStore.Chat existing = registered.chats().stream()
                .filter(c -> canonicalId.equals(c.id())).findFirst().orElse(null);
        if (!transcriptExists && live == null && existing == null) {
            throw new IllegalArgumentException("Unknown chat session");
        }

        String titleFromDisk = transcripts.readTitle(canonicalId);
        String fallbackTitle = existing != null ? existing.name()
                : (live != null && !live.title().isBlank() ? live.title() : null);
        String resolvedTitle = resolveFriendlyTitle(titleFromDisk, fallbackTitle, canonicalId);
        ChatWorkspaceStore.Chat chat = new ChatWorkspaceStore.Chat(
                canonicalId,
                resolvedTitle,
                existing == null ? null : existing.framework(),
                existing == null ? null : existing.model(),
                null,
                null,
                existing == null ? null : existing.route());

        List<ChatWorkspaceStore.Chat> mergedChats = new ArrayList<>();
        boolean replaced = false;
        for (ChatWorkspaceStore.Chat c : registered.chats()) {
            if (canonicalId.equals(c.id())) {
                mergedChats.add(chat);
                replaced = true;
            } else {
                mergedChats.add(c);
            }
        }
        if (!replaced) {
            mergedChats.add(chat);
        }
        WorkspaceProject workspaceProject = WorkspaceProject.of(registered, List.copyOf(mergedChats), true);
        return new ResumedChat(workspaceProject, chat, "kompile", canonicalId);
    }

    private static Path resolveNormalizedDirectorySafe(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) return null;
        try {
            String cleaned = ChatAdapterSupport.stripWindowsExtendedPrefix(rawPath.trim());
            Path path = Path.of(cleaned);
            if (Files.isDirectory(path)) {
                return path.toRealPath();
            }
            return path.toAbsolutePath().normalize();
        } catch (IOException | IllegalArgumentException ignored) {
            return null;
        }
    }

    private static String folderBaseName(String workingDirectory) {
        if (workingDirectory == null || workingDirectory.isBlank()) return null;
        try {
            Path p = Path.of(workingDirectory);
            Path name = p.getFileName();
            return name != null ? name.toString() : workingDirectory;
        } catch (IllegalArgumentException ignored) {
            return workingDirectory;
        }
    }

    private static String resolveFriendlyTitle(String primary, String secondary, String sessionId) {
        if (primary != null && !primary.isBlank() && !"(untitled)".equals(primary.trim())) {
            return primary.trim();
        }
        if (secondary != null && !secondary.isBlank() && !"(untitled)".equals(secondary.trim())) {
            return secondary.trim();
        }
        return sessionId;
    }

    private static boolean matchesResumableQuery(ResumableChat item, String needle) {
        return containsIgnoreCase(item.title(), needle)
                || containsIgnoreCase(item.sessionId(), needle)
                || containsIgnoreCase(item.workingDirectory(), needle)
                || containsIgnoreCase(item.projectName(), needle)
                || containsIgnoreCase(item.source(), needle)
                || containsIgnoreCase(item.sourceDisplayName(), needle)
                || containsIgnoreCase(item.agent(), needle)
                || containsIgnoreCase(item.model(), needle)
                || containsIgnoreCase(item.provider(), needle);
    }

    private static boolean containsIgnoreCase(String value, String needle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(needle);
    }

    @PutMapping("/projects/{projectId}/chats/{sessionId}/title")
    public ChatWorkspaceStore.Chat renameChat(@PathVariable String projectId, @PathVariable String sessionId,
                                             @RequestBody ChatRequest request) {
        requireWorkspace();
        try {
            var project = workspace().projects().stream().filter(p -> p.id().equals(projectId))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown project"));
            var chat = project.chats().stream().filter(c -> c.id().equals(sessionId))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown chat in this project"));
            if (chat.nativeSource() != null) throw new IllegalArgumentException("Native transcripts are kept as-is; rename in the vendor framework");
            String title = transcripts.rename(store.resolveRegisteredDirectory(project.workingDirectory()), chat.id(),
                    request == null ? null : request.name());
            return new ChatWorkspaceStore.Chat(chat.id(), title, chat.framework(), chat.model(), null, null, chat.route());
        } catch (IOException | IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        }
    }

    /** Convenience overload returning the full transcript (preserves direct Java caller compatibility). */
    public Transcript transcript(String workingDirectory, String sessionId) {
        return transcript(workingDirectory, sessionId, null, null);
    }

    /** The native CLI transcript, not an imported database copy or a browser history fork. */
    @GetMapping("/transcript")
    public Transcript transcript(
            @RequestParam String workingDirectory,
            @RequestParam String sessionId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer before) {
        requireWorkspace();
        try {
            Path directory = store.resolveRegisteredDirectory(workingDirectory);
            var reference = store.findChat(directory, sessionId);
            if (reference != null && reference.nativeSource() != null) {
                boolean carriedOver = transcripts.carriesOver(
                        reference.id(), reference.nativeSource(), reference.nativeSessionId());
                var adapter = nativeAdapter(reference.nativeSource());
                Optional<Path> nativeDirOpt = adapter.resolveWorkingDirectory(reference.nativeSessionId());
                if (nativeDirOpt.isPresent()) {
                    Path nativeDirectory = nativeDirOpt.get().toRealPath();
                    if (!nativeDirectory.equals(directory)) {
                        throw new IllegalArgumentException("Native session belongs to another folder");
                    }
                }
                List<ChatTurn> turns = adapter.readTurns(reference.nativeSessionId());
                if (turns.isEmpty() && carriedOver) {
                    return paginateTranscript(reference.id(), transcripts.readTurns(reference.id()), limit, before);
                }
                // Bilateral turns run directly against the vendor's native session, so the vendor's own
                // transcript already holds them (including any previously carried-over prefix). Only append
                // Kompile-only turns not reflected in the vendor transcript; never merge turns carried over
                // from a different vendor session.
                List<ChatTurn> own = (!carriedOver && transcripts.carriesOverAny(reference.id()))
                        ? List.of() : unmirroredOwnTurns(turns, transcripts.readTurns(reference.id()));
                if (own.isEmpty()) return paginateTranscript(reference.id(), turns, limit, before);
                List<ChatTurn> merged = new ArrayList<>(turns);
                if (!carriedOver) {
                    merged.add(new ChatTurn("system", "Turns taken in Kompile chat:"));
                }
                merged.addAll(own);
                return paginateTranscript(reference.id(), merged, limit, before);
            }
            String id = transcripts.resolveSessionId(directory, sessionId);
            if (id.startsWith("subagent-")) throw new IllegalArgumentException("Select a top-level chat session");
            return paginateTranscript(id, readTurnsWithRemoteFallback(id), limit, before);
        } catch (IOException | IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        }
    }

    /** Convenience overload returning the full rich transcript for direct Java callers. */
    public RichTranscript richTranscript(String workingDirectory, String sessionId) {
        return richTranscript(workingDirectory, sessionId, null, null);
    }

    /**
     * Rich transcript endpoint preserving vendor thinking/reasoning blocks, tool call cards,
     * and live streaming turn state (both for external vendor frameworks and active Kompile CLI sessions).
     */
    @GetMapping(value = "/transcript", params = "rich=true")
    public RichTranscript richTranscript(
            @RequestParam String workingDirectory,
            @RequestParam String sessionId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer before) {
        requireWorkspace();
        try {
            Path directory = store.resolveRegisteredDirectory(workingDirectory);
            TranscriptStatus status = transcriptStatus(workingDirectory, sessionId);
            String fingerprint = status != null ? status.fingerprint() : null;
            String cacheKey = directory + "\0" + sessionId;
            if (fingerprint != null && !fingerprint.isBlank()) {
                CachedRichTranscript cached;
                synchronized (richTranscriptCacheLock) {
                    cached = richTranscriptCache.get(cacheKey);
                }
                if (cached != null && fingerprint.equals(cached.fingerprint())) {
                    List<RichTurn> cachedTurns = cached.turnsRef().get();
                    if (cachedTurns != null) {
                        return paginateRichTranscript(cached.sessionId(), cachedTurns, limit, before, status, cached.metadata());
                    }
                }
            }
            var reference = store.findChat(directory, sessionId);
            if (reference != null && reference.nativeSource() != null) {
                boolean carriedOver = transcripts.carriesOver(
                        reference.id(), reference.nativeSource(), reference.nativeSessionId());
                var adapter = nativeAdapter(reference.nativeSource());
                ChatMetadata metadata = resolveChatMetadata(reference, adapter, reference.nativeSessionId(), reference.id());
                Optional<Path> nativeDirOpt = adapter.resolveWorkingDirectory(reference.nativeSessionId());
                if (nativeDirOpt.isPresent()) {
                    Path nativeDirectory = nativeDirOpt.get().toRealPath();
                    if (!nativeDirectory.equals(directory)) {
                        throw new IllegalArgumentException("Native session belongs to another folder");
                    }
                }
                List<RichTurn> turns = adapter.readRichTurns(reference.nativeSessionId());
                List<RichTurn> resolvedTurns;
                if (turns.isEmpty() && carriedOver) {
                    resolvedTurns = transcripts.readRichTurns(reference.id());
                } else {
                    List<RichTurn> own = (!carriedOver && transcripts.carriesOverAny(reference.id()))
                            ? List.of() : unmirroredOwnRichTurns(turns, transcripts.readRichTurns(reference.id()));
                    if (own.isEmpty()) {
                        resolvedTurns = turns;
                    } else {
                        List<RichTurn> merged = new ArrayList<>(turns);
                        if (!carriedOver) {
                            merged.add(RichTurn.fromChatTurn(new ChatTurn("system", "Turns taken in Kompile chat:")));
                        }
                        merged.addAll(own);
                        resolvedTurns = List.copyOf(merged);
                    }
                }
                cacheRichTranscript(cacheKey, reference.id(), fingerprint, resolvedTurns, metadata);
                return paginateRichTranscript(reference.id(), resolvedTurns, limit, before, status, metadata);
            }
            String id = transcripts.resolveSessionId(directory, sessionId);
            if (id.startsWith("subagent-")) {
                throw new IllegalArgumentException("Select a top-level chat session");
            }
            ChatMetadata metadata = resolveChatMetadata(reference, null, null, id);
            List<RichTurn> resolvedTurns = readRichTurnsWithRemoteFallback(id);
            cacheRichTranscript(cacheKey, id, fingerprint, resolvedTurns, metadata);
            return paginateRichTranscript(id, resolvedTurns, limit, before, status, metadata);
        } catch (IOException | IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        }
    }

    private void cacheRichTranscript(String cacheKey, String resolvedSessionId, String fingerprint,
                                     List<RichTurn> turns, ChatMetadata metadata) {
        if (fingerprint == null || fingerprint.isBlank() || turns == null) return;
        synchronized (richTranscriptCacheLock) {
            richTranscriptCache.put(cacheKey, new CachedRichTranscript(
                    resolvedSessionId, fingerprint, new java.lang.ref.SoftReference<>(turns), metadata));
        }
    }

    /**
     * Live SSE pairing endpoint for monitoring an active Kompile CLI or external vendor session.
     * Pushes rich transcript snapshots (including thinking blocks and live tool cards) whenever
     * the underlying session fingerprint advances, and completes cleanly after an idle window so
     * clients can drop back to low-frequency status polling.
     */
    @GetMapping(value = "/transcript/live", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter liveTranscript(
            @RequestParam String workingDirectory,
            @RequestParam String sessionId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String sinceFingerprint) {
        requireWorkspace();
        // Validate eagerly before opening the SSE stream so bad requests return HTTP 400.
        TranscriptStatus status = transcriptStatus(workingDirectory, sessionId);
        boolean skipInitialSnapshot = sinceFingerprint != null && !sinceFingerprint.isBlank()
                && Objects.equals(sinceFingerprint, status.fingerprint());
        RichTranscript initial = skipInitialSnapshot
                ? null
                : richTranscript(workingDirectory, sessionId, limit, null);
        SseEmitter emitter = new SseEmitter(0L);
        AtomicBoolean closed = new AtomicBoolean(false);
        emitter.onCompletion(() -> closed.set(true));
        emitter.onTimeout(() -> closed.set(true));
        emitter.onError(err -> closed.set(true));

        try {
            liveStreamExecutor.execute(() -> streamLiveTranscript(
                    emitter, closed, workingDirectory, sessionId, limit, initial, status));
        } catch (RejectedExecutionException saturated) {
            // Stream pool saturated: deliver the initial snapshot (if needed) and complete cleanly so
            // the client falls back to periodic polling without error noise.
            try {
                if (initial != null) {
                    emitter.send(SseEmitter.event().name("snapshot").data(initial));
                }
                emitter.complete();
            } catch (IOException ignored) {
                emitter.completeWithError(ignored);
            }
        }
        return emitter;
    }

    /** Backwards-compatible overload for direct Java callers and tests. */
    public SseEmitter liveTranscript(String workingDirectory, String sessionId, Integer limit) {
        return liveTranscript(workingDirectory, sessionId, limit, null);
    }

    private void streamLiveTranscript(SseEmitter emitter,
                                      AtomicBoolean closed,
                                      String workingDirectory,
                                      String sessionId,
                                      Integer limit,
                                      RichTranscript initial,
                                      TranscriptStatus initialStatus) {
        try {
            if (initial != null) {
                emitter.send(SseEmitter.event().name("snapshot").data(initial));
            }
            String lastFingerprint = initial != null && initial.fingerprint() != null
                    ? initial.fingerprint()
                    : (initialStatus != null ? initialStatus.fingerprint() : null);
            boolean lastActive = initial != null ? initial.externallyActive()
                    : (initialStatus != null && initialStatus.externallyActive());
            String lastReason = initial != null ? initial.activeReason()
                    : (initialStatus != null ? initialStatus.activeReason() : null);
            long lastLeaseEpoch = initialStatus != null && initialStatus.lease() != null
                    ? initialStatus.lease().epoch() : -1L;
            String lastLeaseOwner = initialStatus != null && initialStatus.lease() != null
                    ? initialStatus.lease().ownerClientId() : null;
            long startedAt = System.currentTimeMillis();
            long lastHeartbeatAt = startedAt;
            long idleSince = lastActive ? 0L : startedAt;

            while (!closed.get() && !Thread.currentThread().isInterrupted()) {
                Thread.sleep(LIVE_POLL_INTERVAL_MS);
                if (closed.get()) {
                    break;
                }
                long now = System.currentTimeMillis();
                if (now - startedAt >= LIVE_MAX_DURATION_MS) {
                    emitter.send(SseEmitter.event().name("idle")
                            .data(Map.of("reason", "reconnect", "externallyActive", lastActive)));
                    break;
                }
                TranscriptStatus status = transcriptStatus(workingDirectory, sessionId);
                if (status.lease() != null
                        && (status.lease().epoch() != lastLeaseEpoch
                            || !Objects.equals(status.lease().ownerClientId(), lastLeaseOwner))) {
                    lastLeaseEpoch = status.lease().epoch();
                    lastLeaseOwner = status.lease().ownerClientId();
                    emitter.send(SseEmitter.event().name("lease").data(status.lease().toEventPayload()));
                }
                boolean changed = !Objects.equals(status.fingerprint(), lastFingerprint)
                        || status.externallyActive() != lastActive
                        || !Objects.equals(status.activeReason(), lastReason);
                if (changed) {
                    RichTranscript next = richTranscript(workingDirectory, sessionId, limit, null);
                    emitter.send(SseEmitter.event().name("snapshot").data(next));
                    lastFingerprint = next.fingerprint() != null ? next.fingerprint() : status.fingerprint();
                    lastActive = next.externallyActive();
                    lastReason = next.activeReason();
                    lastHeartbeatAt = now;
                    idleSince = lastActive ? 0L : now;
                } else {
                    if (status.externallyActive()) {
                        idleSince = 0L;
                    } else if (idleSince == 0L) {
                        idleSince = now;
                    } else if (now - idleSince >= LIVE_IDLE_COMPLETE_MS) {
                        emitter.send(SseEmitter.event().name("idle")
                                .data(Map.of("reason", "inactive", "externallyActive", false)));
                        break;
                    }
                    if (now - lastHeartbeatAt >= LIVE_HEARTBEAT_INTERVAL_MS) {
                        emitter.send(SseEmitter.event().name("heartbeat")
                                .data(Map.of("ts", now, "externallyActive", status.externallyActive())));
                        lastHeartbeatAt = now;
                    }
                }
            }
            if (!closed.get()) {
                emitter.complete();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (!closed.get()) {
                emitter.complete();
            }
        } catch (IOException | IllegalStateException disconnected) {
            closed.set(true);
        } catch (RuntimeException unexpected) {
            if (!closed.get()) {
                emitter.completeWithError(unexpected);
            }
        }
    }

    /**
     * Lightweight O(1) polling probe for detecting live updates to either an external vendor chat
     * (Codex, Claude, Antigravity, OpenCode) or a Kompile CLI chat being monitored from the web UI.
     */
    @GetMapping("/transcript/status")
    public TranscriptStatus transcriptStatus(
            @RequestParam String workingDirectory,
            @RequestParam String sessionId) {
        requireWorkspace();
        try {
            Path directory = store.resolveRegisteredDirectory(workingDirectory);
            long now = System.currentTimeMillis();
            var reference = store.findChat(directory, sessionId);
            Set<String> activeWebIds = harness != null ? harness.activeSessionIds() : Set.of();
            if (reference != null && reference.nativeSource() != null) {
                var adapter = nativeAdapter(reference.nativeSource());
                Optional<Path> nativeDirOpt = adapter.resolveWorkingDirectory(reference.nativeSessionId());
                if (nativeDirOpt.isPresent()) {
                    Path nativeDirectory = nativeDirOpt.get().toRealPath();
                    if (!nativeDirectory.equals(directory)) {
                        throw new IllegalArgumentException("Native session belongs to another folder");
                    }
                }
                Optional<SessionLiveState> liveOpt = adapter.sessionLiveState(reference.nativeSessionId());
                String token;
                long lastMod;
                boolean active;
                String reason;
                if (liveOpt.isPresent()) {
                    SessionLiveState live = liveOpt.get();
                    token = live.token();
                    lastMod = live.lastModifiedMillis();
                    active = live.active();
                    reason = active ? live.activeReason() : null;
                    if (active && (reason == null || reason.isBlank())) {
                        reason = "Running in " + adapter.displayName();
                    }
                } else {
                    List<ChatTurn> turns = adapter.readTurns(reference.nativeSessionId());
                    int tailHash = turns.isEmpty() ? 0 : turns.get(turns.size() - 1).content().hashCode();
                    token = "t:" + turns.size() + ":" + tailHash;
                    lastMod = 0L;
                    active = false;
                    reason = null;
                }
                Optional<SessionLiveState> ownLive = transcripts.sessionLiveState(reference.id());
                if (ownLive.isPresent() && !"missing".equals(ownLive.get().token())) {
                    SessionLiveState own = ownLive.get();
                    token = token + "|k:" + own.token();
                    lastMod = Math.max(lastMod, own.lastModifiedMillis());
                    if (own.active()) {
                        if (!active || reason == null || reason.isBlank()) {
                            reason = own.activeReason() != null ? own.activeReason() : "CLI responding";
                        }
                        active = true;
                    }
                }
                boolean activeWeb = activeWebIds.contains(reference.id())
                        || activeWebIds.contains(sessionId)
                        || activeWebIds.contains(reference.nativeSessionId());
                int runningProcs = Math.max(
                        ChatTranscriptRetention.runningProcessCountForSession(kompileHome, directory, reference.id()),
                        ChatTranscriptRetention.runningProcessCountForSession(kompileHome, directory, reference.nativeSessionId()));
                boolean liveCliAccepting = SessionChannelInbox.isLiveListener(
                        transcripts.conversationsDirectory(), reference.id())
                        || SessionChannelInbox.isLiveListener(
                                transcripts.conversationsDirectory(), reference.nativeSessionId());
                String liveQueueId = SessionChannelInbox.isLiveListener(
                        transcripts.conversationsDirectory(), reference.id())
                        ? reference.id()
                        : reference.nativeSessionId();
                SessionChannelInbox.LiveQueueSnapshot queueSnap = SessionChannelInbox.readLiveQueueSnapshot(
                        kompileHome, transcripts.conversationsDirectory(), liveQueueId);
                if (liveCliAccepting) {
                    token = token + "|ci:1";
                }
                if (!queueSnap.fingerprint().isEmpty()) {
                    token = token + "|q:" + queueSnap.fingerprint();
                }
                if (activeWeb) {
                    active = true;
                    token = token + "|w:1";
                }
                if (runningProcs > 0) {
                    active = true;
                    token = token + "|p:" + runningProcs;
                }
                reason = combineActiveReason(reason, activeWeb, runningProcs);
                var lease = leaseRegistry != null ? leaseRegistry.inspect(directory.toString(), reference.id(), null) : null;
                return new TranscriptStatus(reference.id(), reference.nativeSource(), token, lastMod, active, reason,
                        liveCliAccepting, queueSnap.messages(), lease);
            }
            String id = reference != null ? reference.id() : transcripts.resolveSessionId(directory, sessionId);
            if (id.startsWith("subagent-")) {
                throw new IllegalArgumentException("Select a top-level chat session");
            }
            var lease = leaseRegistry != null ? leaseRegistry.inspect(directory.toString(), id, null) : null;
            boolean activeWeb = activeWebIds.contains(id) || activeWebIds.contains(sessionId);
            boolean liveCliAccepting = SessionChannelInbox.isLiveListener(transcripts.conversationsDirectory(), id);
            SessionChannelInbox.LiveQueueSnapshot queueSnap = SessionChannelInbox.readLiveQueueSnapshot(
                    kompileHome, transcripts.conversationsDirectory(), id);
            int runningProcs = ChatTranscriptRetention.runningProcessCountForSession(kompileHome, directory, id);
            Optional<SessionLiveState> liveOpt = transcripts.sessionLiveState(id);
            if (liveOpt.isPresent()) {
                SessionLiveState live = liveOpt.get();
                boolean active = live.active() || activeWeb || runningProcs > 0;
                String reason = live.active() ? live.activeReason() : null;
                reason = combineActiveReason(reason, activeWeb, runningProcs);
                String token = "k:" + live.token()
                        + (liveCliAccepting ? "|ci:1" : "")
                        + (!queueSnap.fingerprint().isEmpty() ? "|q:" + queueSnap.fingerprint() : "")
                        + (activeWeb ? "|w:1" : "")
                        + (runningProcs > 0 ? "|p:" + runningProcs : "");
                return new TranscriptStatus(id, "kompile", token,
                        live.lastModifiedMillis(), active, reason, liveCliAccepting, queueSnap.messages(), lease);
            }
            boolean liveOwner = liveCliAccepting
                    || ChatTranscriptRetention.isLiveCliSession(transcripts.conversationsDirectory(), id);
            boolean cliResponding = liveOwner && CliLiveEventLog.readSnapshot(transcripts.conversationsDirectory(), id, true)
                    .map(CliLiveEventLog.LiveTurnSnapshot::inProgress).orElse(false);
            boolean active = cliResponding || activeWeb || runningProcs > 0;
            String baseReason = cliResponding ? "CLI responding" : null;
            String reason = combineActiveReason(baseReason, activeWeb, runningProcs);
            String token = "k:missing"
                    + (liveCliAccepting ? "|ci:1" : "")
                    + (!queueSnap.fingerprint().isEmpty() ? "|q:" + queueSnap.fingerprint() : "")
                    + (activeWeb ? "|w:1" : "")
                    + (runningProcs > 0 ? "|p:" + runningProcs : "");
            return new TranscriptStatus(id, "kompile", token, 0L, active, reason,
                    liveCliAccepting, queueSnap.messages(), lease);
        } catch (IOException | IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        }
    }

    private ChatMetadata resolveChatMetadata(ChatWorkspaceStore.Chat reference,
                                             ChatSourceAdapter vendorAdapter,
                                             String nativeSessionId,
                                             String kompileSessionId) {
        SessionMetadata vendorMeta = vendorAdapter != null && nativeSessionId != null
                ? readSessionMetadataSafe(vendorAdapter, nativeSessionId, null) : SessionMetadata.EMPTY;
        SessionMetadata ownMeta = kompileSessionId != null
                ? readSessionMetadataSafe(transcripts, kompileSessionId, null) : SessionMetadata.EMPTY;

        String source = vendorAdapter != null ? vendorAdapter.id()
                : (reference != null && reference.nativeSource() != null ? reference.nativeSource() : "kompile");
        String sourceDisplayName = vendorAdapter != null ? vendorAdapter.displayName() : "Kompile";
        String framework = reference != null ? reference.framework() : null;
        String model = firstNonBlankText(
                ownMeta.model(),
                vendorMeta.model(),
                reference != null ? reference.model() : null);
        String provider = firstNonBlankText(
                ownMeta.provider(),
                vendorMeta.provider());
        String thinkingLevel = firstNonBlankText(
                ownMeta.thinkingLevel(),
                vendorMeta.thinkingLevel());
        String gitBranch = firstNonBlankText(
                ownMeta.gitBranch(),
                vendorMeta.gitBranch());
        String route = firstNonBlankText(
                reference != null ? reference.route() : null,
                formatMetadataRoute(sourceDisplayName, new SessionMetadata(model, provider, thinkingLevel, gitBranch)));
        return new ChatMetadata(source, sourceDisplayName, framework, provider, model, thinkingLevel, route, gitBranch);
    }

    private static SessionMetadata readSessionMetadataSafe(ChatSourceAdapter adapter,
                                                           String sessionId,
                                                           ChatSessionSummary fallbackSummary) {
        if (adapter != null && sessionId != null && !sessionId.isBlank()) {
            try {
                Optional<SessionMetadata> read = adapter.readMetadata(sessionId);
                if (read.isPresent() && !read.get().isEmpty()) {
                    return read.get();
                }
            } catch (IOException | RuntimeException ignored) {
                // Best-effort metadata read; never break transcript loading.
            }
        }
        if (fallbackSummary != null) {
            SessionMetadata fromSummary = new SessionMetadata(
                    fallbackSummary.model(), fallbackSummary.provider(), fallbackSummary.thinkingLevel(), null);
            if (!fromSummary.isEmpty()) {
                return fromSummary;
            }
        }
        return SessionMetadata.EMPTY;
    }

    private static String formatMetadataRoute(String sourceDisplayName, SessionMetadata meta) {
        if (meta == null || meta.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        String prefix = firstNonBlankText(sourceDisplayName, meta.provider());
        if (prefix != null) {
            sb.append(prefix);
        }
        if (meta.model() != null && !meta.model().isBlank()) {
            if (!sb.isEmpty()) sb.append(" · ");
            sb.append(meta.model().trim());
        }
        if (meta.thinkingLevel() != null && !meta.thinkingLevel().isBlank()) {
            if (!sb.isEmpty()) sb.append(" · ");
            sb.append(meta.thinkingLevel().trim());
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    private static String firstNonBlankText(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    /**
     * Filter out Kompile-logged turns that are already present in the vendor's native transcript
     * (because bilateral passthrough writes turns straight into the vendor session). Uses a
     * role+content multiset so genuine repeated messages are matched 1-for-1 rather than dropped.
     */
    private static List<ChatTurn> unmirroredOwnTurns(List<ChatTurn> vendorTurns, List<ChatTurn> ownTurns) {
        if (ownTurns == null || ownTurns.isEmpty()) return List.of();
        if (vendorTurns == null || vendorTurns.isEmpty()) return ownTurns;
        Map<String, Integer> vendorCounts = new HashMap<>();
        for (ChatTurn turn : vendorTurns) {
            String key = normalizedTurnKey(turn.role(), turn.content());
            if (key != null) vendorCounts.merge(key, 1, Integer::sum);
        }
        List<ChatTurn> remaining = new ArrayList<>();
        for (ChatTurn turn : ownTurns) {
            String key = normalizedTurnKey(turn.role(), turn.content());
            Integer count = key == null ? null : vendorCounts.get(key);
            if (count != null && count > 0) {
                vendorCounts.put(key, count - 1);
            } else {
                remaining.add(turn);
            }
        }
        return remaining;
    }

    private static List<RichTurn> unmirroredOwnRichTurns(List<RichTurn> vendorTurns, List<RichTurn> ownTurns) {
        if (ownTurns == null || ownTurns.isEmpty()) return List.of();
        if (vendorTurns == null || vendorTurns.isEmpty()) return ownTurns;
        Map<String, Integer> vendorCounts = new HashMap<>();
        for (RichTurn turn : vendorTurns) {
            String key = normalizedTurnKey(turn.role(), turn.content());
            if (key != null) vendorCounts.merge(key, 1, Integer::sum);
        }
        List<RichTurn> remaining = new ArrayList<>();
        for (RichTurn turn : ownTurns) {
            String key = normalizedTurnKey(turn.role(), turn.content());
            Integer count = key == null ? null : vendorCounts.get(key);
            if (count != null && count > 0) {
                vendorCounts.put(key, count - 1);
            } else {
                remaining.add(turn);
            }
        }
        return remaining;
    }

    private static String normalizedTurnKey(String role, String content) {
        if (content == null || content.isBlank()) return null;
        String r = role == null ? "" : role.trim().toLowerCase(java.util.Locale.ROOT);
        return r + "\0" + content.trim();
    }

    private static RichTranscript paginateRichTranscript(String sessionId, List<RichTurn> allTurns,
                                                         Integer limit, Integer before,
                                                         TranscriptStatus status,
                                                         ChatMetadata metadata) {
        int total = allTurns.size();
        boolean active = status != null && status.externallyActive();
        String reason = status != null ? status.activeReason() : null;
        String fingerprint = status != null ? status.fingerprint() : null;
        boolean liveCliAccepting = status != null && status.liveCliAcceptingInput();
        List<String> liveQueued = status != null && status.liveQueuedMessages() != null
                ? status.liveQueuedMessages() : List.of();
        if (limit == null && before == null) {
            return new RichTranscript(sessionId, allTurns, total, 0, false, active, reason, fingerprint, metadata,
                    liveCliAccepting, liveQueued);
        }
        if (limit != null && limit < 1) {
            throw new IllegalArgumentException("limit must be positive");
        }
        if (before != null && before < 0) {
            throw new IllegalArgumentException("before must be non-negative");
        }
        int end = before == null ? total : Math.min(before, total);
        int pageSize = limit == null ? DEFAULT_TRANSCRIPT_PAGE_LIMIT : Math.min(limit, MAX_TRANSCRIPT_PAGE_LIMIT);
        int start = Math.max(0, end - pageSize);
        List<RichTurn> page = start >= end ? List.of() : List.copyOf(allTurns.subList(start, end));
        return new RichTranscript(sessionId, page, total, start, start > 0, active, reason, fingerprint, metadata,
                liveCliAccepting, liveQueued);
    }

    private List<RichTurn> readRichTurnsWithRemoteFallback(String id) throws IOException {
        List<RichTurn> local = transcripts.readRichTurns(id);
        if (!local.isEmpty() || sourcesWebService == null) {
            return local;
        }
        try {
            String remoteSource = resolveRemoteTranscriptSource();
            if (remoteSource.isEmpty()) {
                return local;
            }
            var item = sourcesWebService.readItem(remoteSource, "transcripts", id + ".txt", 1, 20000);
            String content = item.path("content").asText("");
            if (content.isEmpty()) {
                return local;
            }
            Path tmp = java.nio.file.Files.createTempFile("kompile-remote-transcript-", ".txt");
            try {
                java.nio.file.Files.writeString(tmp, content);
                return ai.kompile.cli.common.chat.sources.KompileTranscriptFormat.readRichTurns(tmp);
            } finally {
                java.nio.file.Files.deleteIfExists(tmp);
            }
        } catch (Exception ignored) {
            return local;
        }
    }

    private static Transcript paginateTranscript(String sessionId, List<ChatTurn> allTurns,
                                                 Integer limit, Integer before) {
        int total = allTurns.size();
        if (limit == null && before == null) {
            return new Transcript(sessionId, allTurns, total, 0, false);
        }
        if (limit != null && limit < 1) {
            throw new IllegalArgumentException("limit must be positive");
        }
        if (before != null && before < 0) {
            throw new IllegalArgumentException("before must be non-negative");
        }
        int end = before == null ? total : Math.min(before, total);
        int pageSize = limit == null ? DEFAULT_TRANSCRIPT_PAGE_LIMIT : Math.min(limit, MAX_TRANSCRIPT_PAGE_LIMIT);
        int start = Math.max(0, end - pageSize);
        List<ChatTurn> page = start >= end ? List.of() : List.copyOf(allTurns.subList(start, end));
        return new Transcript(sessionId, page, total, start, start > 0);
    }

    private List<ChatTurn> readTurnsWithRemoteFallback(String id) throws IOException {
        List<ChatTurn> local = transcripts.readTurns(id);
        if (!local.isEmpty() || sourcesWebService == null) {
            return local;
        }
        try {
            String remoteSource = resolveRemoteTranscriptSource();
            if (remoteSource.isEmpty()) {
                return local;
            }
            var item = sourcesWebService.readItem(remoteSource, "transcripts", id + ".txt", 1, 20000);
            String content = item.path("content").asText("");
            if (content.isEmpty()) {
                return local;
            }
            Path tmp = java.nio.file.Files.createTempFile("kompile-remote-transcript-", ".txt");
            try {
                java.nio.file.Files.writeString(tmp, content);
                return ai.kompile.cli.common.chat.sources.KompileTranscriptFormat.readTurns(tmp);
            } finally {
                java.nio.file.Files.deleteIfExists(tmp);
            }
        } catch (Exception ignored) {
            return local;
        }
    }

    private String resolveRemoteTranscriptSource() {
        Path sourcesConfig = kompileHome.resolve("config").resolve("sources.json");
        if (!Files.isRegularFile(sourcesConfig)) {
            remoteTranscriptTarget = "";
            remoteTranscriptTargetFileMtime = -1L;
            remoteTranscriptTargetCheckedAtMs = System.currentTimeMillis();
            return "";
        }
        long fileMtime;
        try {
            fileMtime = Files.getLastModifiedTime(sourcesConfig).toMillis();
        } catch (IOException ignored) {
            fileMtime = -1L;
        }
        long now = System.currentTimeMillis();
        if (fileMtime == remoteTranscriptTargetFileMtime
                && now - remoteTranscriptTargetCheckedAtMs < REMOTE_TRANSCRIPT_TARGET_TTL_MS) {
            return remoteTranscriptTarget;
        }
        synchronized (remoteTranscriptTargetLock) {
            now = System.currentTimeMillis();
            if (fileMtime == remoteTranscriptTargetFileMtime
                    && now - remoteTranscriptTargetCheckedAtMs < REMOTE_TRANSCRIPT_TARGET_TTL_MS) {
                return remoteTranscriptTarget;
            }
            String resolved = "";
            try {
                JsonNode root = JsonUtils.standardMapper().readTree(sourcesConfig.toFile());
                JsonNode sourcesNode = root.path("sources");
                if (sourcesNode.isObject()) {
                    var fields = sourcesNode.fields();
                    while (fields.hasNext()) {
                        var entry = fields.next();
                        JsonNode src = entry.getValue();
                        if (!src.path("enabled").asBoolean(true)) {
                            continue;
                        }
                        JsonNode defaultWriteFor = src.path("defaultWriteFor");
                        if (defaultWriteFor.isArray()) {
                            for (JsonNode comp : defaultWriteFor) {
                                String c = comp.asText("").trim().toLowerCase(Locale.ROOT);
                                if ("transcripts".equals(c) || "all".equals(c) || "*".equals(c)) {
                                    resolved = entry.getKey();
                                    break;
                                }
                            }
                        }
                        if (!resolved.isEmpty()) {
                            break;
                        }
                    }
                }
            } catch (Exception ignored) {
                resolved = "";
            }
            remoteTranscriptTarget = resolved;
            remoteTranscriptTargetFileMtime = fileMtime;
            remoteTranscriptTargetCheckedAtMs = System.currentTimeMillis();
            return resolved;
        }
    }

    private static void requireWorkspace() {
        try {
            if (WebChatContext.workspace() && WebChatContext.workingDirectory() != null) return;
        } catch (IOException invalid) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, invalid.getMessage(), invalid);
        }
        throw new ResponseStatusException(HttpStatus.CONFLICT, "Launch with kompile chat --web to manage folder-based projects");
    }
}

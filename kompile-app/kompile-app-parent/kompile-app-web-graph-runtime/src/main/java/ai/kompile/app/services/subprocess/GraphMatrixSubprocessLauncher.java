/*
 * Copyright 2025 Kompile Inc.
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
package ai.kompile.app.services.subprocess;

import ai.kompile.app.subprocess.GraphMatrixSubprocessMain;
import ai.kompile.app.subprocess.ManagedSubprocessLauncher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Persistent managed subprocess that OWNS the matrix graph subsystem — the
 * {@code AdjacencyMatrixGraph}, {@code VectorStoreMatrixGraphStore}, the matrix graph services, and
 * startup rehydration. Its whole reason to exist: the 17k-node / 1.27M-edge in-heap matrix (nested
 * {@code HashMap} adjacency + per-edge description Strings, ~24 GB) OOM'd the MAIN JVM at
 * {@code -Xmx32g}. Moving it here keeps the main app light (24–32 g) and contains a graph OOM in a
 * killable, restartable child instead of taking down the orchestrator.
 *
 * <p>Built on {@link ManagedSubprocessLauncher}: the base owns the JVM command (heap + JavaCPP
 * native cap + uber-jar classpath), spawn, {@code SubprocessRegistry} registration, the
 * stdout/stderr reader threads, live-log streaming to the {@code SubprocessLogBus}, and
 * {@link #requestRestart}. Unlike the one-shot learning/KGE launchers, this is a <b>persistent
 * server</b>: started once at boot, it boots the matrix Spring context, rehydrates the graphs
 * <em>here</em>, and serves graph operations over HTTP ({@code GraphMatrixSubprocessMain}) for the
 * app's lifetime. The base's {@code @PreDestroy stopAll()} stops it on shutdown.</p>
 *
 * <p>The main-app client ({@code SubprocessMatrixGraphStore}) calls {@link #baseUrl()} and never
 * materializes the matrix — see {@code plans/graph-matrix-subprocess.md}.</p>
 *
 * <p><b>Enabled only when {@code kompile.graph.subprocess.enabled=true}.</b> Off ⇒ the in-process
 * {@code VectorStoreMatrixGraphStore} remains {@code @Primary} (current behaviour; dev/small graphs).</p>
 */
@Service
// Always starts the graph-matrix subprocess at boot — isolation is the default, not a Spring-gated opt-in.
// Enable/disable + heap are kompile JSON managed-config (SubprocessConfigService), never a Spring property.
public class GraphMatrixSubprocessLauncher extends ManagedSubprocessLauncher {

    private static final String SUBPROCESS_ID = "graph-matrix";
    private static final String MAIN_CLASS =
            "ai.kompile.app.subprocess.GraphMatrixSubprocessMain";

    /** Default heap for the matrix subsystem (32 g); overridden per-type via the SubprocessConfigService JSON. */
    private static final int DEFAULT_HEAP_MB = 32768;

    /** UI-controllable managed-config (subprocess-ingest-config.json → subprocessTypes.graph-matrix). */
    @Autowired(required = false)
    private SubprocessConfigService subprocessConfig;

    /**
     * Explicit loopback port override for the subprocess; {@code 0} (the default) means "derive it
     * from this process's own HTTP port" — see {@link #preferredPort()}.
     */
    @Value("${kompile.graph.subprocess.port:0}")
    private int configuredPort;

    /** This process's own HTTP port: 8080 admin console, 8081 chat, 8082 crawl manager. */
    @Value("${server.port:8080}")
    private int appServerPort;

    /**
     * Offset from the owning process's HTTP port to its matrix subprocess port, so the admin console
     * on 8080 keeps the historical 8094.
     */
    private static final int GRAPH_PORT_OFFSET = 14;

    /**
     * The port the running child actually bound, resolved in {@link #start()}. Zero until then.
     *
     * <p>Since the persona split there can be several kompile processes on one machine — the admin
     * console, kompile-app-chat and kompile-app-crawl-manager — and each launches its own matrix
     * subprocess. A single fixed port made that a guaranteed collision: the second child died on
     * {@code failed to bind HttpServer on port 8094: Address already in use}, leaving that process
     * with a {@code @Primary} store pointed at nothing. Probing the port for freedom first is not
     * enough either — the child binds several seconds after the parent probes, so two parents
     * starting together both see 8094 free and both hand it to their children. Deriving the port
     * from the owning process's own (already unique) HTTP port removes the race instead of narrowing
     * it.</p>
     */
    private volatile int activePort;

    /** Hard JavaCPP native cap override (MB); {@code 0} ⇒ base default (near-machine-total ceiling). */
    @Value("${kompile.graph.subprocess.max-physical-mb:0}")
    private int maxPhysicalMbConfig;

    /**
     * Main app's resolved data dir. run-cpu.sh passes it as a Spring arg ({@code --kompile.data.dir=…}),
     * NOT a {@code -D} system property, so the base's system-property propagation does not forward it —
     * we must pass it explicitly so the subprocess's vector store reads the SAME persisted graph index.
     */
    @Value("${kompile.data.dir:#{null}}")
    private String dataDir;

    /** Optional explicit anserini index path (forwarded when set). */
    @Value("${kompile.vectorstore.anserini.index-path:#{null}}")
    private String indexPath;

    /** Only the crawl-manager persona may own generation lifecycle/recovery mutation. */
    @Value("${kompile.graph.generations.authority:false}")
    private boolean generationAuthority;

    /**
     * Optional explicit URL of an already-running graph-matrix subprocess (e.g.
     * {@code http://127.0.0.1:8096}). When set, this process attaches to it directly instead of
     * spawning a second matrix JVM.
     */
    @Value("${kompile.graph.subprocess.url:#{null}}")
    private String configuredUrl;

    /**
     * When true (default) and this persona is NOT the generation authority (e.g. Contextual
     * Intelligence :8083), probe the local Crawl Manager's authoritative matrix subprocess
     * ({@code authorityPort}, default 8096) and attach to it if it serves the exact same
     * canonical {@code dataDir}. Prevents duplicate in-memory graph views and Anserini write-lock
     * contention when :8082 and :8083 run side by side.
     */
    @Value("${kompile.graph.subprocess.attach-authority:true}")
    private boolean attachAuthority = true;

    /** Default loopback port of Crawl Manager's authoritative graph-matrix subprocess (8082 + 14). */
    @Value("${kompile.graph.subprocess.authority-port:8096}")
    private int authorityPort = 8096;

    private static final int PROBE_CONNECT_TIMEOUT_MS = 200;
    private static final int PROBE_READ_TIMEOUT_MS = 300;
    private static final ObjectMapper CAPABILITY_MAPPER = new ObjectMapper();

    private final AtomicReference<ManagedRun> run = new AtomicReference<>();
    private final AtomicReference<String> attachedBaseUrl = new AtomicReference<>();
    final AtomicBoolean restarting = new AtomicBoolean(false);
    private volatile boolean ready = false;

    // ── ManagedSubprocessLauncher configuration ───────────────────────────────

    @Override
    public String getSubprocessId() {
        return SUBPROCESS_ID;
    }

    @Override
    protected String getTypeLabel() {
        return "graph-matrix";
    }

    @Override
    protected String getMainClass() {
        return MAIN_CLASS;
    }

    @Override
    protected int getHeapMb() {
        return subprocessConfig != null
                ? parseHeapMb(subprocessConfig.heapSizeForType("graph-matrix", "32g"), DEFAULT_HEAP_MB)
                : DEFAULT_HEAP_MB;
    }

    /** Parse a heap-size string ({@code "32g"}, {@code "4096m"}, {@code "2048"}) to MB. */
    private static int parseHeapMb(String heap, int defaultMb) {
        if (heap == null || heap.isBlank()) return defaultMb;
        String h = heap.trim().toLowerCase();
        try {
            if (h.endsWith("g")) return (int) (Double.parseDouble(h.substring(0, h.length() - 1)) * 1024);
            if (h.endsWith("m")) return (int) Double.parseDouble(h.substring(0, h.length() - 1));
            return Integer.parseInt(h);
        } catch (NumberFormatException e) {
            return defaultMb;
        }
    }

    @Override
    protected long getMaxPhysicalMb() {
        // The matrix is JVM-heap (nested maps), not native; the native cap only bounds the small
        // INDArray node-embeddings. 0 ⇒ base default (4×heap → resolved against the system ceiling).
        return maxPhysicalMbConfig > 0 ? maxPhysicalMbConfig : 0L;
    }

    /**
     * The matrix store does no GPU compute (sparse JVM-heap maps + trivial INDArray node embeddings);
     * it remains CPU-pinned through normal backend preference flags emitted by the base launcher.
     * Additional backend toggles are not hardcoded here; they are inherited from parent/runtime config.
     */
    @Override
    protected BackendPreference getBackendPreference() {
        return BackendPreference.CPU;
    }

    @Override
    protected List<String> getExtraJvmArgs() {
        List<String> args = new ArrayList<>();
        // Forward the data dir / index path so the subprocess reads the SAME persisted graph index as
        // the main app (the Spring --kompile.data.dir arg is not a -D, so it isn't auto-propagated).
        if (dataDir != null && !dataDir.isBlank()) {
            args.add("-Dkompile.data.dir=" + dataDir);
        }
        if (indexPath != null && !indexPath.isBlank()) {
            args.add("-Dkompile.vectorstore.anserini.index-path=" + indexPath);
        }
        args.add("-Dkompile.graph.generations.subprocess-authority=" + generationAuthority);
        args.add("-Dkompile.graph.generations.enabled=" + generationAuthority);
        // The RPC limits the app's client reads, so the child enforces the same ones. The base
        // launcher forwards only the ND4J/JavaCPP families, not these.
        for (String key : GraphMatrixSubprocessMain.RPC_LIMIT_PROPERTIES) {
            String value = System.getProperty(key);
            if (value != null && !value.isBlank()) {
                args.add("-D" + key + "=" + value.trim());
            }
        }
        return args;
    }

    // ── persistent lifecycle ──────────────────────────────────────────────────

    /** Base URL the main-app client uses to reach the matrix subprocess (attached authority or local child). */
    public String baseUrl() {
        String attached = attachedBaseUrl.get();
        if (attached != null && !attached.isBlank()) {
            return attached;
        }
        return "http://127.0.0.1:" + getPort();
    }

    /** True when attached to a shared external/authority graph-matrix subprocess rather than a local child. */
    public boolean isAttachedToExternal() {
        String attached = attachedBaseUrl.get();
        return attached != null && !attached.isBlank();
    }

    public int getPort() {
        int active = activePort;
        return active > 0 ? active : preferredPort();
    }

    /**
     * An explicit {@code kompile.graph.subprocess.port} if one is set, else this process's HTTP port
     * plus {@link #GRAPH_PORT_OFFSET} — 8080 → 8094 for the admin console, 8095 for chat on 8081,
     * 8096 for the crawl manager on 8082. Distinct server ports are what make the personas' matrix
     * subprocesses distinct.
     */
    private int preferredPort() {
        if (configuredPort > 0) {
            return configuredPort;
        }
        return appServerPort > 0 ? appServerPort + GRAPH_PORT_OFFSET : 0;
    }

    /**
     * The preferred port when it is free, otherwise an ephemeral one — the fallback covers a custom
     * port layout that happens to collide, or a leftover child from a previous run. Binding is the
     * only reliable free test, and the socket has to close before the child can take it, so a
     * foreign process could still slip in; the child then logs its bind failure exactly as it would
     * for any other spawn problem.
     */
    private int resolvePort() {
        int preferred = preferredPort();
        if (preferred > 0 && isPortFree(preferred)) {
            return preferred;
        }
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            int ephemeral = probe.getLocalPort();
            log.info("[graph-matrix] preferred port {} unavailable — using ephemeral port {}",
                    preferred, ephemeral);
            return ephemeral;
        } catch (IOException e) {
            log.warn("[graph-matrix] could not allocate an ephemeral port ({}) — falling back to {}",
                    e.getMessage(), preferred);
            return preferred;
        }
    }

    private static boolean isPortFree(int candidate) {
        try (ServerSocket probe = new ServerSocket(candidate, 1, InetAddress.getLoopbackAddress())) {
            return probe.getLocalPort() == candidate;
        } catch (IOException e) {
            return false;
        }
    }

    public boolean isRunning() {
        String attached = attachedBaseUrl.get();
        if (attached != null && !attached.isBlank()) {
            return probeHealth(attached);
        }
        ManagedRun r = run.get();
        return r != null && r.process().isAlive();
    }

    /** True once the graph-matrix HTTP server has answered 200 OK on {@code /health}. */
    public boolean isReady() {
        return ready;
    }

    /** Reset readiness after a transport failure so callers re-await {@code /health}. */
    public void markNotReady() {
        ready = false;
    }

    /** True while a watchdog/error respawn is in progress. */
    public boolean isRestarting() {
        return restarting.get();
    }

    /**
     * Block up to {@code timeout} until the graph-matrix subprocess HTTP server answers 200 OK on
     * {@code /health}. Returns immediately when already ready, or {@code false} if no local child
     * is running/restarting (e.g. disabled or mocked in unit tests).
     */
    public boolean awaitReady(Duration timeout) {
        if (ready) {
            return true;
        }
        String attached = attachedBaseUrl.get();
        if (attached != null && !attached.isBlank()) {
            if (probeHealthReady(attached)) {
                ready = true;
                return true;
            }
            return false;
        }
        if (run.get() == null && !restarting.get()) {
            return false;
        }
        long waitNanos = timeout != null && !timeout.isNegative() ? timeout.toNanos() : 0L;
        long deadline = System.nanoTime() + waitNanos;
        boolean loggedWait = false;
        while (!isShutdownStarted()) {
            if (!isRunning() && !restarting.get()) {
                return false;
            }
            String url = baseUrl();
            if (probeHealthReady(url)) {
                ready = true;
                if (loggedWait) {
                    log.info("[graph-matrix] subprocess ready at {}", url);
                }
                return true;
            }
            if (!loggedWait) {
                log.info("[graph-matrix] waiting for subprocess HTTP readiness at {} (up to {}s)...",
                        url, Math.max(1L, timeout != null ? timeout.toSeconds() : 0L));
                loggedWait = true;
            }
            if (System.nanoTime() >= deadline) {
                log.warn("[graph-matrix] timed out waiting for subprocess readiness at {}", url);
                return false;
            }
            try {
                Thread.sleep(150L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /**
     * Start the persistent matrix subprocess once at boot — or attach to an explicit/authoritative
     * matrix subprocess serving the same canonical {@code dataDir}. When attached to Crawl
     * Manager's authoritative subprocess (default :8096), crawl writes and Contextual Intelligence
     * mutations share one live graph instance with zero Lucene/Anserini lock contention.
     */
    @PostConstruct
    public void start() {
        if (isRunning()) return;
        String explicit = trimTrailingSlash(configuredUrl);
        if (explicit != null) {
            attachedBaseUrl.set(explicit);
            ready = probeHealthReady(explicit);
            log.info("[graph-matrix] attached to explicitly configured matrix subprocess at {} (no local child spawned)",
                    explicit);
            return;
        }
        if (!generationAuthority && attachAuthority && authorityPort > 0) {
            String candidate = "http://127.0.0.1:" + authorityPort;
            if (probeMatchingAuthority(candidate, effectiveLocalDataDir(), canonicalizeDir(indexPath))) {
                attachedBaseUrl.set(candidate);
                ready = true;
                log.info("[graph-matrix] attached to live Crawl Manager graph-matrix authority at {} "
                        + "(same dataDir={}) — sharing single live graph instance",
                        candidate, effectiveLocalDataDir());
                return;
            }
        }
        if (subprocessConfig != null && !subprocessConfig.isTypeEnabled("graph-matrix", true)) {
            log.info("[graph-matrix] disabled via subprocess-ingest-config.json (subprocessTypes.graph-matrix.enabled=false) — not spawning");
            return;
        }
        try {
            ready = false;
            int bindPort = resolvePort();
            activePort = bindPort;
            ManagedRun r = startProcess(SUBPROCESS_ID, null, List.of("--port=" + bindPort), payload -> { });
            run.set(r);
            log.info("[graph-matrix] persistent subprocess started on port {} (heap {} MB) — owns the in-heap matrix",
                    bindPort, getHeapMb());
        } catch (Exception e) {
            if (isShutdownStarted()) {
                log.info("[graph-matrix] not started — launcher shutdown has started");
            } else {
                log.error("[graph-matrix] failed to start persistent subprocess: {}", e.getMessage(), e);
            }
        }
    }

    String effectiveLocalDataDir() {
        String configured = canonicalizeDir(dataDir);
        if (configured != null) {
            return configured;
        }
        String sysProp = canonicalizeDir(System.getProperty("kompile.data.dir"));
        if (sysProp != null) {
            return sysProp;
        }
        return canonicalizeDir(Path.of(System.getProperty("user.home"), ".kompile", "data").toString());
    }

    static boolean probeMatchingAuthority(String baseUrl, String localDataDir, String localIndexPath) {
        HttpURLConnection conn = null;
        try {
            URI uri = URI.create(baseUrl + "/capabilities");
            conn = (HttpURLConnection) uri.toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(PROBE_CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(PROBE_READ_TIMEOUT_MS);
            if (conn.getResponseCode() != 200) {
                return false;
            }
            try (InputStream in = conn.getInputStream()) {
                JsonNode caps = CAPABILITY_MAPPER.readTree(in);
                return matchesAuthorityCapabilities(caps, localDataDir, localIndexPath);
            }
        } catch (Exception ignored) {
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    static boolean matchesAuthorityCapabilities(JsonNode caps, String localDataDir, String localIndexPath) {
        if (caps == null || !caps.path("generationAuthority").asBoolean(false)) {
            return false;
        }
        String remoteDataDir = canonicalizeDir(caps.path("dataDir").asText(null));
        String normLocalDataDir = canonicalizeDir(localDataDir);
        if (remoteDataDir == null || normLocalDataDir == null || !remoteDataDir.equals(normLocalDataDir)) {
            return false;
        }
        String remoteIndexPath = canonicalizeDir(caps.path("indexPath").asText(null));
        String normLocalIndexPath = canonicalizeDir(localIndexPath);
        return Objects.equals(remoteIndexPath, normLocalIndexPath);
    }

    private static boolean probeHealth(String baseUrl) {
        return probeHealthCode(baseUrl) == 200 || probeHealthCode(baseUrl) == 503;
    }

    private static boolean probeHealthReady(String baseUrl) {
        return probeHealthCode(baseUrl) == 200;
    }

    private static int probeHealthCode(String baseUrl) {
        HttpURLConnection conn = null;
        try {
            URI uri = URI.create(baseUrl + "/health");
            conn = (HttpURLConnection) uri.toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(PROBE_CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(PROBE_READ_TIMEOUT_MS);
            return conn.getResponseCode();
        } catch (Exception ignored) {
            return -1;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static String canonicalizeDir(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Path.of(raw.trim()).toAbsolutePath().normalize().toString();
        } catch (Exception ignored) {
            return raw.trim();
        }
    }

    private static String trimTrailingSlash(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim().replaceAll("/+$", "");
    }

    /** Its one run is the persistent child, so restarting the run respawns it. */
    @Override
    protected void restartRun(String runId, String reason) {
        requestRestart(reason);
    }

    @Override
    public void requestRestart(String reason) {
        if (isShutdownStarted()) {
            log.debug("[graph-matrix] restart suppressed — launcher shutdown has started");
            return;
        }
        if (!restarting.compareAndSet(false, true)) return;
        Thread thread = new Thread(() -> {
            try {
                log.warn("[graph-matrix] restart requested: {}", reason);
                ready = false;
                attachedBaseUrl.set(null);
                stopAll("restart: " + reason);
                run.set(null);
                for (int attempt = 1; attempt <= 3 && !isRunning() && !isShutdownStarted(); attempt++) {
                    try {
                        Thread.sleep(attempt * 500L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    start();
                }
                if (!isRunning()) {
                    if (isShutdownStarted()) {
                        log.info("[graph-matrix] restart abandoned — launcher shutdown has started");
                    } else {
                        log.error("[graph-matrix] restart failed after 3 attempts");
                    }
                }
            } finally {
                restarting.set(false);
            }
        }, "graph-matrix-respawn");
        thread.setDaemon(true);
        thread.start();
    }
}

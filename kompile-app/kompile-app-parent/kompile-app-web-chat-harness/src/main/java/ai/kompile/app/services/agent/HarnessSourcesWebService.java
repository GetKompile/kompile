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
import ai.kompile.cli.common.blob.BlobStoreConfig;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Slim web-harness bridge to Kompile CLI's unified sources, peers, blob-store, and explain
 * commands. Delegates through {@link KompileCliHarnessClient#resolveLauncher()} with direct
 * argv invocation (never shell interpolation) so both {@code kompile-app-chat-harness} and
 * {@code kompile-app-chat} expose identical source/peer browse, search, connect, and pull/push
 * capabilities without pulling ML/runtime dependencies onto the web classpath.
 */
@Service
public class HarnessSourcesWebService {

    public static final List<String> AVAILABLE_COMPONENTS = List.of(
            "memories", "transcripts", "skills", "roles", "prompts",
            "provider-skills", "agents", "config", "extensions");

    /** Portable, non-secret families a peer listener may expose from the Web UI (never credentials). */
    public static final List<String> AVAILABLE_LISTENER_COMPONENTS = List.of(
            "skills", "memories", "roles", "prompts", "provider-skills",
            "agents", "config", "extensions", "transcripts", "judge-records");

    public static final List<String> AVAILABLE_TYPES = List.of(
            "peer", "blob-store", "github-releases", "github-repo", "local-dir", "external-harness", "integration");

    /** Project directory of the current request; {@code sources} commands run with {@code --project <dir>}. */
    private static final ThreadLocal<String> REQUEST_PROJECT = new ThreadLocal<>();

    private static final Set<String> VALID_MODES = Set.of("read-write", "read-only", "write-only");
    private static final Set<String> VALID_CATALOG_KINDS = Set.of(
            "all", "local-runtime", "backend-libs", "extension", "distribution");
    private static final Set<String> VALID_ARTIFACT_FAMILIES = Set.of(
            "launcher", "cli", "cli-harness", "local-runtime", "native-runtime",
            "backend-libs", "backends", "native-libs", "plugins", "extensions",
            "agent-cli", "app-cli", "model-cli", "component-cli", "remote-cli",
            "chat", "chat-harness", "serving", "runtime", "harness", "cli-all", "all");
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;
    /** {@code <= 0} disables wall-clock killing for long-running model downloads, starts, and artifact transfers. */
    private static final int NO_TIMEOUT_SECONDS = 0;
    private static final long COMPLETED_DOWNLOAD_RETENTION_MS = 15 * 60_000L;
    private static final long READ_CACHE_TTL_MS = 8_000L;
    private static final int MAX_READ_CACHE_ENTRIES = 64;
    private static final Set<String> WORKER_ELIGIBLE_ROOTS = Set.of("sources", "explain", "peer");
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private record CachedNode(ObjectNode value, long expiresAtMs) { }

    @FunctionalInterface
    public interface CommandRunner {
        CommandOutcome run(List<String> cliArgs, int timeoutSeconds) throws IOException;
    }

    @FunctionalInterface
    public interface DetachedLauncher {
        Process start(List<String> cliArgs, Path logFile) throws IOException;
    }

    @FunctionalInterface
    public interface StreamingLauncher {
        Process start(List<String> cliArgs) throws IOException;
    }

    public record CommandOutcome(int exitCode, String stdout, String stderr) { }

    private final CommandRunner runner;
    private final DetachedLauncher detachedLauncher;
    private volatile StreamingLauncher streamingLauncher = HarnessSourcesWebService::launchStreamingViaResolvedLauncher;
    private final Path kompileHome;
    private final boolean enableReadCache;
    private final boolean useWarmWorker;
    private final Map<String, CachedNode> readCache = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<ObjectNode>> inFlightReads = new ConcurrentHashMap<>();
    private volatile long lastPeersDirSignature = Long.MIN_VALUE;
    private static final Logger log = LoggerFactory.getLogger(HarnessSourcesWebService.class);
    private static final String LISTENER_CONFIG_FILE = "listener-config.json";
    private final Map<String, LocalModelDownloadJob> downloadJobs = new ConcurrentHashMap<>();
    private final Map<String, LocalModelStartJob> startJobs = new ConcurrentHashMap<>();
    private final AtomicReference<Process> managedListenerProcess = new AtomicReference<>();
    private final AtomicReference<Thread> listenerShutdownHook = new AtomicReference<>();
    private final AtomicBoolean listenerRestartScheduled = new AtomicBoolean(false);
    private final AtomicInteger consecutiveListenerRestarts = new AtomicInteger(0);
    private final ScheduledExecutorService peerWatchdog = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "kompile-web-peer-watchdog");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean shuttingDown = false;
    private volatile boolean userStoppedListener = false;
    private volatile long listenerStartedAtMs = 0L;
    private volatile long watchdogInitialBackoffMs = 2_000L;
    @Value("${kompile.peer.auto-reconnect:true}")
    private volatile boolean autoReconnectOnReady = true;
    @Autowired(required = false) private HarnessAuthWebService authWorker;
    @Autowired(required = false) private KompileCliHarnessClient harnessClient;

    @Autowired
    public HarnessSourcesWebService() {
        this(HarnessSourcesWebService::runViaResolvedLauncher,
                HarnessSourcesWebService::launchDetachedViaResolvedLauncher, null, true, true);
    }

    public HarnessSourcesWebService(CommandRunner runner, Path kompileHome) {
        this(runner, HarnessSourcesWebService::launchDetachedViaResolvedLauncher, kompileHome, false, false);
    }

    public HarnessSourcesWebService(CommandRunner runner, DetachedLauncher detachedLauncher, Path kompileHome) {
        this(runner, detachedLauncher, kompileHome, false, false);
    }

    HarnessSourcesWebService(CommandRunner runner, DetachedLauncher detachedLauncher, Path kompileHome,
                             boolean enableReadCache, boolean useWarmWorker) {
        this.runner = runner;
        this.detachedLauncher = detachedLauncher;
        this.kompileHome = kompileHome;
        this.enableReadCache = enableReadCache;
        this.useWarmWorker = useWarmWorker;
    }

    void setAuthWorker(HarnessAuthWebService authWorker) {
        this.authWorker = authWorker;
    }

    public void setStreamingLauncher(StreamingLauncher streamingLauncher) {
        this.streamingLauncher = streamingLauncher != null
                ? streamingLauncher
                : HarnessSourcesWebService::launchStreamingViaResolvedLauncher;
    }

    @FunctionalInterface
    public interface IoCall<T> {
        T run() throws IOException;
    }

    /**
     * Runs {@code call} with every {@code kompile sources} command scoped to
     * {@code projectDirectory} ({@code --project <dir>}), so project-scoped sources such as
     * {@code github-repo} resolve from {@code <project>/.kompile}. A blank directory leaves the
     * call unscoped; a relative or missing one is rejected.
     */
    public <T> T withProject(String projectDirectory, IoCall<T> call) throws IOException {
        String project = normalizeProject(projectDirectory);
        String previous = REQUEST_PROJECT.get();
        if (project == null) REQUEST_PROJECT.remove();
        else REQUEST_PROJECT.set(project);
        try {
            return call.run();
        } finally {
            if (previous == null) REQUEST_PROJECT.remove();
            else REQUEST_PROJECT.set(previous);
        }
    }

    static String normalizeProject(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String clean = cleanValue(raw, "projectDirectory");
        Path path;
        try {
            path = Path.of(clean);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("projectDirectory is not a valid path: " + clean);
        }
        if (!path.isAbsolute()) {
            throw new IllegalArgumentException("projectDirectory must be an absolute path: " + clean);
        }
        Path normalized = path.normalize();
        if (!Files.isDirectory(normalized)) {
            throw new IllegalArgumentException("projectDirectory is not an existing directory: " + normalized);
        }
        return normalized.toString();
    }

    /** Inserts {@code --project <dir>} after {@code sources} when the current request names a project. */
    private static List<String> scoped(List<String> args) {
        String project = REQUEST_PROJECT.get();
        if (project == null || args == null || args.isEmpty() || !"sources".equals(args.get(0))) {
            return args;
        }
        List<String> out = new ArrayList<>(args.size() + 2);
        out.add(args.get(0));
        out.add("--project");
        out.add(project);
        out.addAll(args.subList(1, args.size()));
        return out;
    }

    public ObjectNode status() throws IOException {
        ObjectNode out = runCachedReadJson(List.of("sources", "status", "--json"));
        out.set("availableComponents", MAPPER.valueToTree(AVAILABLE_COMPONENTS));
        out.set("availableTypes", MAPPER.valueToTree(AVAILABLE_TYPES));
        return out;
    }

    public ObjectNode discover() throws IOException {
        return runCachedReadJson(List.of("sources", "discover", "--json"));
    }

    public ObjectNode explain(String section, boolean probePeers) throws IOException {
        List<String> args = new ArrayList<>();
        args.add("explain");
        if (section != null && !section.isBlank()) {
            args.add(validateToken(section, "section"));
        }
        args.add("--json");
        if (probePeers) {
            args.add("--probe-peers");
        }
        return runCachedReadJson(args);
    }

    public ObjectNode autoAttach(boolean apply) throws IOException {
        List<String> args = new ArrayList<>(List.of("sources", "auto-attach", "--json"));
        if (apply) {
            args.add("--yes");
        }
        return runJson(args);
    }

    public ObjectNode addSource(String name, String type, String ref, String mode,
                                List<String> components, Integer priority, String prefix,
                                Boolean autoIncludeInSearch, String description) throws IOException {
        return addSource(name, type, ref, mode, components, priority, prefix, autoIncludeInSearch, null, description);
    }

    public ObjectNode addSource(String name, String type, String ref, String mode,
                                List<String> components, Integer priority, String prefix,
                                Boolean autoIncludeInSearch, List<String> defaultWriteFor,
                                String description) throws IOException {
        return addSource(name, type, ref, mode, components, priority, prefix, autoIncludeInSearch,
                defaultWriteFor, description, null);
    }

    /** {@code credential} names a stored {@code github} credential for a {@code github-repo} source (never the token). */
    public ObjectNode addSource(String name, String type, String ref, String mode,
                                List<String> components, Integer priority, String prefix,
                                Boolean autoIncludeInSearch, List<String> defaultWriteFor,
                                String description, String credential) throws IOException {
        String validName = validateName(name, "name");
        String validType = validateToken(type, "type");
        if (ref == null || ref.isBlank()) {
            throw new IllegalArgumentException("ref is required");
        }
        List<String> args = new ArrayList<>(List.of(
                "sources", "add", validName,
                "type=" + validType,
                "ref=" + cleanValue(ref, "ref"),
                "--json"));
        if (mode != null && !mode.isBlank()) {
            String m = mode.trim();
            if (!VALID_MODES.contains(m)) {
                throw new IllegalArgumentException("mode must be read-write, read-only, or write-only");
            }
            args.add("mode=" + m);
        }
        if (components != null && !components.isEmpty()) {
            args.add("components=" + String.join(",", validateComponents(components)));
        }
        if (priority != null) {
            args.add("priority=" + priority);
        }
        if (prefix != null && !prefix.isBlank()) {
            args.add("prefix=" + cleanValue(prefix, "prefix"));
        }
        if (autoIncludeInSearch != null) {
            args.add("auto_search=" + autoIncludeInSearch);
        }
        if (defaultWriteFor != null && !defaultWriteFor.isEmpty()) {
            args.add("default_write_for=" + String.join(",", validateComponents(defaultWriteFor)));
        }
        if (description != null && !description.isBlank()) {
            args.add("description=" + cleanValue(description, "description"));
        }
        if (credential != null && !credential.isBlank()) {
            args.add("credential=" + validateName(credential.trim(), "credential"));
        }
        return runJson(args);
    }

    public ObjectNode configureSource(String name, Boolean enabled, String mode,
                                      List<String> components, Integer priority,
                                      String prefix, Boolean autoIncludeInSearch) throws IOException {
        return configureSource(name, enabled, mode, components, priority, prefix, autoIncludeInSearch, null);
    }

    public ObjectNode configureSource(String name, Boolean enabled, String mode,
                                      List<String> components, Integer priority,
                                      String prefix, Boolean autoIncludeInSearch,
                                      List<String> defaultWriteFor) throws IOException {
        List<String> args = new ArrayList<>(List.of("sources", "config", validateName(name, "name"), "--json"));
        if (enabled != null) args.add("enabled=" + enabled);
        if (mode != null && !mode.isBlank()) {
            String m = mode.trim();
            if (!VALID_MODES.contains(m)) {
                throw new IllegalArgumentException("mode must be read-write, read-only, or write-only");
            }
            args.add("mode=" + m);
        }
        if (components != null && !components.isEmpty()) {
            args.add("components=" + String.join(",", validateComponents(components)));
        }
        if (priority != null) args.add("priority=" + priority);
        if (prefix != null) args.add("prefix=" + cleanValue(prefix, "prefix"));
        if (autoIncludeInSearch != null) args.add("auto_search=" + autoIncludeInSearch);
        if (defaultWriteFor != null) {
            args.add("default_write_for=" + (defaultWriteFor.isEmpty()
                    ? "none"
                    : String.join(",", validateComponents(defaultWriteFor))));
        }
        return runJson(args);
    }

    public ObjectNode removeSource(String name) throws IOException {
        return runJson(List.of("sources", "remove", validateName(name, "name"), "--json"));
    }

    public ObjectNode testSources(String name) throws IOException {
        List<String> args = new ArrayList<>(List.of("sources", "test", "--json"));
        if (name != null && !name.isBlank() && !"all".equalsIgnoreCase(name.trim())) {
            args.add(validateName(name, "name"));
        }
        return runJson(args);
    }

    public ObjectNode search(String query, List<String> components, String source,
                             boolean includeLocal, int limit) throws IOException {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("query is required");
        }
        List<String> args = new ArrayList<>(List.of("sources", "search", cleanValue(query, "query"), "--json"));
        if (components != null && !components.isEmpty()) {
            args.add("--components");
            args.add(String.join(",", validateComponents(components)));
        }
        if (source != null && !source.isBlank() && !"all".equalsIgnoreCase(source.trim())) {
            args.add("--source");
            args.add(validateName(source, "source"));
        }
        if (!includeLocal) {
            args.add("--no-local");
        }
        if (limit > 0) {
            args.add("--limit");
            args.add(Integer.toString(Math.min(limit, 200)));
        }
        return runJson(args);
    }

    public ObjectNode listItems(String source, String component, String prefix) throws IOException {
        return listItems(source, component, prefix, null, 0, 100);
    }

    public ObjectNode listItems(String source, String component, String prefix,
                                String query, int offset, int limit) throws IOException {
        int safeOffset = Math.max(0, offset);
        int safeLimit = limit <= 0 ? 100 : Math.min(limit, 500);
        List<String> args = new ArrayList<>(List.of(
                "sources", "items",
                validateName(source, "source"),
                validateComponent(component),
                "--offset", Integer.toString(safeOffset),
                "--limit", Integer.toString(safeLimit),
                "--json"));
        if (prefix != null && !prefix.isBlank()) {
            args.add("--prefix");
            args.add(cleanValue(prefix, "prefix"));
        }
        if (query != null && !query.isBlank()) {
            args.add("--query");
            args.add(cleanValue(query, "query"));
        }
        return runJson(args);
    }

    public ObjectNode readItem(String source, String component, String path, int offset, int limit) throws IOException {
        List<String> args = new ArrayList<>(List.of(
                "sources", "read",
                validateName(source, "source"),
                validateComponent(component),
                cleanValue(path, "path"),
                "--offset", Integer.toString(Math.max(1, offset)),
                "--limit", Integer.toString(limit <= 0 ? 200 : Math.min(limit, 2000)),
                "--json"));
        return runJson(args);
    }

    public ObjectNode writeItem(String source, String component, String path, String content) throws IOException {
        Path tmp = Files.createTempFile("kompile-web-src-write-", ".txt");
        try {
            try {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) { }
            Files.writeString(tmp, content == null ? "" : content, StandardCharsets.UTF_8);
            return runJson(List.of(
                    "sources", "write",
                    validateName(source, "source"),
                    validateComponent(component),
                    cleanValue(path, "path"),
                    "--file", tmp.toAbsolutePath().toString(),
                    "--yes", "--json"));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public ObjectNode deleteItem(String source, String component, String path) throws IOException {
        return runJson(List.of(
                "sources", "delete",
                validateName(source, "source"),
                validateComponent(component),
                cleanValue(path, "path"),
                "--yes", "--json"));
    }

    public ObjectNode pull(String source, List<String> components, List<String> paths, boolean apply) throws IOException {
        return transfer("pull", source, components, paths, apply);
    }

    public ObjectNode push(String source, List<String> components, List<String> paths, boolean apply) throws IOException {
        return transfer("push", source, components, paths, apply);
    }

    public ObjectNode sourceCatalog(String source, String kind) throws IOException {
        List<String> args = new ArrayList<>(List.of(
                "sources", "catalog", validateName(source, "source")));
        if (kind != null && !kind.isBlank()) {
            String cleanKind = kind.trim().toLowerCase(Locale.ROOT);
            if (!VALID_CATALOG_KINDS.contains(cleanKind)) {
                throw new IllegalArgumentException("Unsupported artifact kind: " + kind);
            }
            args.add("--kind");
            args.add(cleanKind);
        }
        args.add("--json");
        return runJson(args);
    }

    public ObjectNode installFromSource(String source, String artifactId, String kind,
                                        String backend, boolean replace, boolean apply) throws IOException {
        List<String> args = new ArrayList<>(List.of(
                "sources", "install", validateName(source, "source")));
        if (artifactId != null && !artifactId.isBlank()) {
            args.add("--artifact");
            args.add(cleanValue(artifactId, "artifactId"));
        }
        if (kind != null && !kind.isBlank()) {
            String cleanKind = kind.trim().toLowerCase(Locale.ROOT);
            if (!VALID_CATALOG_KINDS.contains(cleanKind)) {
                throw new IllegalArgumentException("Unsupported artifact kind: " + kind);
            }
            args.add("--kind");
            args.add(cleanKind);
        }
        if (backend != null && !backend.isBlank() && !"auto".equalsIgnoreCase(backend.trim())) {
            String trimmedBackend = backend.trim();
            if (trimmedBackend.contains("..") || !trimmedBackend.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,40}")) {
                throw new IllegalArgumentException("Invalid backend: " + backend);
            }
            args.add("--backend");
            args.add(trimmedBackend);
        }
        if (replace) {
            args.add("--replace");
        }
        if (apply) {
            args.add("--yes");
        }
        args.add("--json");
        return runJson(args, apply ? NO_TIMEOUT_SECONDS : DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode listPeers() throws IOException {
        invalidateCacheIfPeersChanged();
        ObjectNode list = runCachedReadJson(List.of("peer", "list"));
        if (!list.has("localIdentityInitialized")) {
            Path home = effectiveHome();
            Path idDir = home.resolve("peer").resolve("identity");
            boolean hasIdentity = Files.isRegularFile(idDir.resolve("identity.p12"))
                    && Files.isRegularFile(idDir.resolve("password"));
            list.put("localIdentityInitialized", hasIdentity);
            if (hasIdentity && !list.has("localTokenFile")) {
                list.put("localTokenFile", idDir.resolve("token").toString());
            }
        }
        return list;
    }

    public ObjectNode initPeerIdentity() throws IOException {
        return runJson(List.of("peer", "init", "--yes"));
    }

    public ObjectNode discoverPeers(Integer timeoutMs) throws IOException {
        List<String> args = new ArrayList<>(List.of("peer", "discover"));
        if (timeoutMs != null && timeoutMs > 0) {
            args.add("--timeout-ms");
            args.add(Integer.toString(Math.min(timeoutMs, 10_000)));
        }
        return runJson(args);
    }

    public ObjectNode addPeer(String name, String address, String fingerprint, String tokenFile,
                              boolean autoAttachSource) throws IOException {
        String validName = validateName(name, "name");
        List<String> args = new ArrayList<>(List.of("peer", "add", validName));
        if (address != null && !address.isBlank()) {
            if (!address.trim().startsWith("tls://")) {
                throw new IllegalArgumentException("address must start with tls://");
            }
            args.add("--address");
            args.add(cleanValue(address, "address"));
        }
        if (fingerprint != null && !fingerprint.isBlank()) {
            args.add("--fingerprint");
            args.add(cleanValue(fingerprint, "fingerprint"));
        }
        if (tokenFile != null && !tokenFile.isBlank()) {
            args.add("--token-file");
            args.add(cleanValue(tokenFile, "tokenFile"));
        }
        args.add("--yes");
        ObjectNode added = runJson(args);
        if (autoAttachSource && added.path("ok").asBoolean(false)) {
            try {
                ObjectNode attached = addSource("peer-" + validName, "peer", validName,
                        "read-write", null, 100, "", true, "TLS peer " + validName);
                added.set("attachedSource", attached.path("source"));
            } catch (Exception ex) {
                added.put("attachWarning", ex.getMessage() != null ? ex.getMessage() : ex.toString());
            }
        }
        return added;
    }

    public ObjectNode peerStatus(String name) throws IOException {
        return runJson(List.of("peer", "status", validateName(name, "name")));
    }

    public ObjectNode reconnectPeers(String peerName) throws IOException {
        List<String> args = new ArrayList<>(List.of("peer", "reconnect"));
        if (peerName != null && !peerName.isBlank()) {
            args.add(validateName(peerName, "peer"));
        }
        ObjectNode out = runJson(args);
        readCache.clear();
        return out;
    }

    public ObjectNode peerArtifacts(String name) throws IOException {
        return runJson(List.of("peer", "artifacts", validateName(name, "name")));
    }

    public ObjectNode localModelsStatus() throws IOException {
        return runJson(List.of("local-models", "status", "--json"));
    }

    public ObjectNode localModelsList() throws IOException {
        return runJson(List.of("local-models", "list", "--json"));
    }

    public ObjectNode searchHuggingFaceModels(String query, boolean ggufOnly, Integer limit) throws IOException {
        List<String> args = new ArrayList<>(List.of("local-models", "search"));
        if (query != null && !query.isBlank()) {
            args.add(cleanValue(query, "query"));
        }
        if (!ggufOnly) {
            args.add("--no-gguf-only");
        }
        if (limit != null && limit > 0) {
            args.add("--limit");
            args.add(Integer.toString(Math.min(limit, 50)));
        }
        args.add("--json");
        return runJson(args);
    }

    public ObjectNode inspectHuggingFaceModel(String repository, String revision) throws IOException {
        String repo = cleanValue(repository, "repository");
        if (!repo.matches("[A-Za-z0-9._-]+/[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("repository must be a HuggingFace owner/model id");
        }
        List<String> args = new ArrayList<>(List.of("local-models", "inspect", repo));
        if (revision != null && !revision.isBlank()) {
            args.add("--revision");
            args.add(cleanValue(revision, "revision"));
        }
        args.add("--json");
        return runJson(args);
    }

    public ObjectNode downloadLocalModel(String repository, String revision) throws IOException {
        return downloadLocalModel(repository, revision, null);
    }

    public ObjectNode downloadLocalModel(String repository, String revision, String quant) throws IOException {
        String repo = cleanValue(repository, "repository");
        if (!repo.matches("[A-Za-z0-9._-]+/[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("repository must be a HuggingFace owner/model id");
        }
        List<String> args = new ArrayList<>(List.of("local-models", "download", repo));
        if (revision != null && !revision.isBlank()) {
            args.add("--revision");
            args.add(cleanValue(revision, "revision"));
        }
        if (quant != null && !quant.isBlank()) {
            args.add("--quant");
            args.add(cleanValue(quant, "quant"));
        }
        args.add("--json");
        return runJson(args, NO_TIMEOUT_SECONDS);
    }

    /**
     * Starts an asynchronous HuggingFace model download tracked with real-time byte-level progress.
     * If the same repository is already actively downloading, returns the existing active job snapshot.
     */
    public ObjectNode startLocalModelDownload(String repository, String revision) throws IOException {
        return startLocalModelDownload(repository, revision, null);
    }

    public ObjectNode startLocalModelDownload(String repository, String revision, String quant) throws IOException {
        String repo = cleanValue(repository, "repository");
        if (!repo.matches("[A-Za-z0-9._-]+/[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("repository must be a HuggingFace owner/model id");
        }
        String cleanRev = (revision != null && !revision.isBlank()) ? cleanValue(revision, "revision") : null;
        String cleanQuant = (quant != null && !quant.isBlank()) ? cleanValue(quant, "quant") : null;
        pruneExpiredDownloadJobs();

        for (LocalModelDownloadJob existing : downloadJobs.values()) {
            if (existing.isActive() && existing.repository.equalsIgnoreCase(repo)) {
                ObjectNode snap = existing.toSnapshot();
                snap.put("alreadyRunning", true);
                return snap;
            }
        }

        String jobId = "dl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        LocalModelDownloadJob job = new LocalModelDownloadJob(jobId, repo, cleanRev, cleanQuant);
        downloadJobs.put(jobId, job);

        List<String> args = new ArrayList<>(List.of("local-models", "download", repo));
        if (cleanRev != null) {
            args.add("--revision");
            args.add(cleanRev);
        }
        if (cleanQuant != null) {
            args.add("--quant");
            args.add(cleanQuant);
        }
        args.add("--progress-jsonl");
        args.add("--json");

        Thread worker = new Thread(() -> runStreamingDownloadJob(job, scoped(args)),
                "kompile-web-hf-download-" + jobId);
        worker.setDaemon(true);
        worker.start();
        return job.toSnapshot();
    }

    /** Lists active and recently completed/failed HuggingFace model download jobs (newest first, active first). */
    public ObjectNode listLocalModelDownloads() {
        pruneExpiredDownloadJobs();
        List<LocalModelDownloadJob> ordered = new ArrayList<>(downloadJobs.values());
        ordered.sort(Comparator
                .comparing((LocalModelDownloadJob j) -> !j.isActive())
                .thenComparing(Comparator.comparingLong((LocalModelDownloadJob j) -> j.startedAtMs).reversed()));
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("count", ordered.size());
        ArrayNode arr = out.putArray("downloads");
        for (LocalModelDownloadJob job : ordered) {
            arr.add(job.toSnapshot());
        }
        return out;
    }

    /** Returns the latest snapshot for a single download job, or null if not found. */
    public ObjectNode getLocalModelDownload(String jobId) {
        String cleanId = cleanValue(jobId, "jobId");
        LocalModelDownloadJob job = downloadJobs.get(cleanId);
        return job == null ? null : job.toSnapshot();
    }

    /** Attaches an SSE stream to a download job, immediately emitting the current state and subsequent updates. */
    public void streamLocalModelDownload(String jobId, SseEmitter emitter) {
        String cleanId = cleanValue(jobId, "jobId");
        LocalModelDownloadJob job = downloadJobs.get(cleanId);
        if (job == null) {
            try {
                ObjectNode err = MAPPER.createObjectNode()
                        .put("ok", false)
                        .put("jobId", cleanId)
                        .put("status", "not_found")
                        .put("error", "Download job not found: " + cleanId);
                emitter.send(SseEmitter.event().name("error").data(err));
            } catch (IOException ignored) {
                // Client disconnected.
            } finally {
                emitter.complete();
            }
            return;
        }
        emitter.onCompletion(() -> job.emitters.remove(emitter));
        emitter.onTimeout(() -> {
            job.emitters.remove(emitter);
            emitter.complete();
        });
        emitter.onError(ex -> job.emitters.remove(emitter));

        job.emitters.add(emitter);
        try {
            emitter.send(SseEmitter.event().name(job.sseEventName()).data(job.toSnapshot()));
            if (!job.isActive()) {
                job.emitters.remove(emitter);
                emitter.complete();
            }
        } catch (IOException ignored) {
            job.emitters.remove(emitter);
            emitter.complete();
        }
    }

    /** Cancels an active HuggingFace download job and terminates its CLI subprocess tree. */
    public ObjectNode cancelLocalModelDownload(String jobId) {
        String cleanId = cleanValue(jobId, "jobId");
        LocalModelDownloadJob job = downloadJobs.get(cleanId);
        if (job == null) {
            throw new IllegalArgumentException("Download job not found: " + cleanId);
        }
        if (job.isActive()) {
            job.markCancelled();
            Process proc = job.process.getAndSet(null);
            if (proc != null) {
                terminateProcessTree(proc);
            }
            job.broadcast();
        }
        return job.toSnapshot();
    }

    private void runStreamingDownloadJob(LocalModelDownloadJob job, List<String> cliArgs) {
        Process proc = null;
        StringBuilder stderrBuf = new StringBuilder();
        StringBuilder rawStdoutBuf = new StringBuilder();
        try {
            proc = streamingLauncher.start(cliArgs);
            job.process.set(proc);
            if ("cancelled".equals(job.status)) {
                terminateProcessTree(proc);
                return;
            }
            Thread tErr = readStream(proc.getErrorStream(), stderrBuf);
            boolean sawComplete = false;
            String errorText = null;
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (rawStdoutBuf.length() < 64 * 1024) {
                        if (!rawStdoutBuf.isEmpty()) rawStdoutBuf.append('\n');
                        rawStdoutBuf.append(line);
                    }
                    String trimmed = line.trim();
                    if (!trimmed.startsWith("{")) {
                        continue;
                    }
                    try {
                        JsonNode node = MAPPER.readTree(trimmed);
                        if (!(node instanceof ObjectNode obj)) {
                            continue;
                        }
                        String type = obj.path("type").asText("");
                        if ("progress".equals(type)) {
                            job.applyProgressEvent(obj);
                            job.broadcast();
                        } else if ("complete".equals(type)
                                || (type.isEmpty() && obj.path("ok").asBoolean(false) && obj.has("repository"))) {
                            sawComplete = true;
                            job.applyCompletionEvent(obj);
                        } else if ("error".equals(type)
                                || (type.isEmpty() && obj.has("ok") && !obj.path("ok").asBoolean(true))) {
                            String msg = obj.path("error").asText(obj.path("message").asText(""));
                            if (!msg.isBlank()) {
                                errorText = msg;
                            }
                        }
                    } catch (IOException ignored) {
                        // Ignore non-JSON log noise on stdout.
                    }
                }
            }
            proc.waitFor();
            tErr.join(2000);
            if ("cancelled".equals(job.status)) {
                return;
            }
            int exitCode = proc.exitValue();
            if (exitCode == 0 && (sawComplete || errorText == null)) {
                readCache.clear();
                job.markCompleted();
                job.broadcast();
            } else {
                String msg = (errorText != null && !errorText.isBlank())
                        ? errorText
                        : summarizeCliError(stderrBuf.toString(), rawStdoutBuf.toString(), exitCode);
                job.markFailed(msg);
                job.broadcast();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (proc != null) terminateProcessTree(proc);
            if (!"cancelled".equals(job.status)) {
                job.markFailed("Download interrupted");
                job.broadcast();
            }
        } catch (IOException | RuntimeException e) {
            if (proc != null) terminateProcessTree(proc);
            if (!"cancelled".equals(job.status)) {
                job.markFailed(e.getMessage() != null ? e.getMessage() : e.toString());
                job.broadcast();
            }
        } finally {
            job.process.set(null);
        }
    }

    private void pruneExpiredDownloadJobs() {
        long cutoff = System.currentTimeMillis() - COMPLETED_DOWNLOAD_RETENTION_MS;
        downloadJobs.entrySet().removeIf(entry -> {
            LocalModelDownloadJob j = entry.getValue();
            return !j.isActive() && j.completedAtMs > 0L && j.completedAtMs < cutoff;
        });
    }

    private static final class LocalModelDownloadJob {
        final String jobId;
        final String repository;
        final String revision;
        final String quantization;
        final long startedAtMs;
        volatile String status = "resolving";
        volatile String phase = "resolving";
        volatile String fileName;
        volatile long bytesDownloaded = 0L;
        volatile long totalBytes = -1L;
        volatile long fileBytesDownloaded = 0L;
        volatile long fileTotalBytes = -1L;
        volatile int fileIndex = 0;
        volatile int totalFiles = 0;
        volatile Double percent;
        volatile Long bytesPerSecond;
        volatile String message;
        volatile String error;
        volatile String directory;
        volatile long sizeBytes = 0L;
        volatile long updatedAtMs;
        volatile long completedAtMs = 0L;
        final AtomicReference<Process> process = new AtomicReference<>();
        final CopyOnWriteArrayList<SseEmitter> emitters = new CopyOnWriteArrayList<>();

        LocalModelDownloadJob(String jobId, String repository, String revision, String quantization) {
            this.jobId = jobId;
            this.repository = repository;
            this.revision = revision;
            this.quantization = quantization;
            this.startedAtMs = System.currentTimeMillis();
            this.updatedAtMs = this.startedAtMs;
            this.message = "Starting download for " + repository
                    + (quantization != null && !quantization.isBlank() ? " (" + quantization + ")" : "") + "…";
        }

        boolean isActive() {
            String s = status;
            return "queued".equals(s) || "resolving".equals(s) || "downloading".equals(s);
        }

        String sseEventName() {
            return switch (status) {
                case "completed" -> "complete";
                case "failed" -> "error";
                case "cancelled" -> "cancelled";
                default -> "progress";
            };
        }

        void applyProgressEvent(ObjectNode obj) {
            if (!isActive()) return;
            String p = obj.path("phase").asText("downloading");
            this.phase = p;
            this.status = "resolving".equals(p) ? "resolving" : "downloading";
            if (obj.hasNonNull("fileName")) {
                this.fileName = obj.path("fileName").asText("");
            }
            if (obj.hasNonNull("bytesDownloaded")) {
                this.bytesDownloaded = Math.max(0L, obj.path("bytesDownloaded").asLong(this.bytesDownloaded));
            }
            if (obj.hasNonNull("totalBytes") && obj.path("totalBytes").asLong(-1L) > 0L) {
                long incomingTotal = obj.path("totalBytes").asLong();
                this.totalBytes = incomingTotal >= this.bytesDownloaded ? incomingTotal : -1L;
            } else {
                // Never retain a stale totalBytes from an earlier probing/sidecar file (e.g. tokenizer.json).
                this.totalBytes = -1L;
            }
            if (obj.hasNonNull("fileBytesDownloaded")) {
                this.fileBytesDownloaded = Math.max(0L, obj.path("fileBytesDownloaded").asLong(this.fileBytesDownloaded));
            }
            if (obj.hasNonNull("fileTotalBytes") && obj.path("fileTotalBytes").asLong(-1L) > 0L) {
                this.fileTotalBytes = obj.path("fileTotalBytes").asLong();
            } else if (obj.has("fileName") && !obj.hasNonNull("fileTotalBytes")) {
                this.fileTotalBytes = -1L;
            }
            if (obj.hasNonNull("fileIndex") && obj.path("fileIndex").asInt(0) > 0) {
                this.fileIndex = obj.path("fileIndex").asInt();
            } else if ("resolving".equals(p)) {
                this.fileIndex = 0;
            }
            if (obj.hasNonNull("totalFiles") && obj.path("totalFiles").asInt(0) > 0) {
                this.totalFiles = obj.path("totalFiles").asInt();
            } else if ("resolving".equals(p)) {
                this.totalFiles = 0;
            }
            double maxActivePct = (this.totalFiles > 1 && this.fileIndex > 0 && this.fileIndex < this.totalFiles)
                    ? 99.9 : 100.0;
            if (obj.hasNonNull("percent") && obj.path("percent").isNumber()) {
                double pct = obj.path("percent").asDouble();
                this.percent = Math.min(maxActivePct, Math.max(0.0, Math.round(pct * 10.0) / 10.0));
            } else if (this.totalBytes > 0L && this.bytesDownloaded <= this.totalBytes) {
                double pct = (this.bytesDownloaded * 100.0) / this.totalBytes;
                this.percent = Math.min(maxActivePct, Math.max(0.0, Math.round(pct * 10.0) / 10.0));
            } else if (this.totalFiles > 1 && this.fileIndex > 0) {
                double shardFrac = (this.fileTotalBytes > 0L && this.fileBytesDownloaded >= 0L)
                        ? Math.min(1.0, Math.max(0.0, (double) this.fileBytesDownloaded / this.fileTotalBytes))
                        : 0.0;
                double pct = ((Math.max(0, this.fileIndex - 1) + shardFrac) * 100.0) / this.totalFiles;
                this.percent = Math.min(maxActivePct, Math.max(0.0, Math.round(pct * 10.0) / 10.0));
            } else if (this.fileTotalBytes > 0L && this.totalFiles <= 1
                    && this.fileBytesDownloaded >= 0L && this.fileBytesDownloaded <= this.fileTotalBytes) {
                double pct = (this.fileBytesDownloaded * 100.0) / this.fileTotalBytes;
                this.percent = Math.min(maxActivePct, Math.max(0.0, Math.round(pct * 10.0) / 10.0));
            } else {
                this.percent = null;
            }
            if (obj.hasNonNull("bytesPerSecond") && obj.path("bytesPerSecond").asLong(0L) > 0L) {
                this.bytesPerSecond = obj.path("bytesPerSecond").asLong();
            }
            if (obj.hasNonNull("message")) {
                this.message = obj.path("message").asText(this.message);
            }
            this.updatedAtMs = System.currentTimeMillis();
        }

        void applyCompletionEvent(ObjectNode obj) {
            if (obj.hasNonNull("directory")) {
                this.directory = obj.path("directory").asText("");
            }
            if (obj.hasNonNull("sizeBytes")) {
                this.sizeBytes = Math.max(0L, obj.path("sizeBytes").asLong(0L));
            }
            if (obj.hasNonNull("message")) {
                this.message = obj.path("message").asText(this.message);
            }
            this.updatedAtMs = System.currentTimeMillis();
        }

        void markCompleted() {
            this.status = "completed";
            this.phase = "completed";
            if (this.sizeBytes > 0L) {
                if (this.bytesDownloaded <= 0L) {
                    this.bytesDownloaded = this.sizeBytes;
                }
                if (this.totalBytes <= 0L) {
                    this.totalBytes = this.sizeBytes;
                }
            } else if (this.bytesDownloaded > 0L && this.totalBytes <= 0L) {
                this.totalBytes = this.bytesDownloaded;
            }
            this.percent = 100.0;
            if (this.message == null || this.message.isBlank()) {
                this.message = "Downloaded " + repository;
            }
            this.completedAtMs = System.currentTimeMillis();
            this.updatedAtMs = this.completedAtMs;
        }

        void markFailed(String errMsg) {
            this.status = "failed";
            this.phase = "failed";
            this.error = (errMsg != null && !errMsg.isBlank()) ? errMsg : "Download failed";
            this.message = this.error;
            this.completedAtMs = System.currentTimeMillis();
            this.updatedAtMs = this.completedAtMs;
        }

        void markCancelled() {
            this.status = "cancelled";
            this.phase = "cancelled";
            this.message = "Download cancelled";
            this.completedAtMs = System.currentTimeMillis();
            this.updatedAtMs = this.completedAtMs;
        }

        ObjectNode toSnapshot() {
            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", !"failed".equals(status));
            out.put("jobId", jobId);
            out.put("repository", repository);
            if (revision != null && !revision.isBlank()) {
                out.put("revision", revision);
            }
            if (quantization != null && !quantization.isBlank()) {
                out.put("quantization", quantization);
            }
            out.put("status", status);
            out.put("phase", phase);
            out.put("active", isActive());
            if (fileName != null && !fileName.isBlank()) {
                out.put("fileName", fileName);
            }
            out.put("bytesDownloaded", bytesDownloaded);
            if (totalBytes > 0L) {
                out.put("totalBytes", totalBytes);
            }
            out.put("fileBytesDownloaded", fileBytesDownloaded);
            if (fileTotalBytes > 0L) {
                out.put("fileTotalBytes", fileTotalBytes);
            }
            if (fileIndex > 0) {
                out.put("fileIndex", fileIndex);
            }
            if (totalFiles > 0) {
                out.put("totalFiles", totalFiles);
            }
            if (percent != null) {
                out.put("percent", percent);
            }
            if (bytesPerSecond != null && bytesPerSecond > 0L) {
                out.put("bytesPerSecond", bytesPerSecond);
            }
            if (message != null && !message.isBlank()) {
                out.put("message", message);
            }
            if (error != null && !error.isBlank()) {
                out.put("error", error);
            }
            if (directory != null && !directory.isBlank()) {
                out.put("directory", directory);
            }
            if (sizeBytes > 0L) {
                out.put("sizeBytes", sizeBytes);
            }
            out.put("startedAtMs", startedAtMs);
            out.put("updatedAtMs", updatedAtMs);
            if (completedAtMs > 0L) {
                out.put("completedAtMs", completedAtMs);
            }
            return out;
        }

        void broadcast() {
            if (emitters.isEmpty()) return;
            ObjectNode snap = toSnapshot();
            String eventName = sseEventName();
            boolean terminal = !isActive();
            for (SseEmitter emitter : emitters) {
                try {
                    emitter.send(SseEmitter.event().name(eventName).data(snap));
                    if (terminal) {
                        emitters.remove(emitter);
                        emitter.complete();
                    }
                } catch (IOException | IllegalStateException ignored) {
                    emitters.remove(emitter);
                }
            }
        }
    }

    public ObjectNode startLocalModel(String modelId, Integer port, boolean viaStaging) throws IOException {
        return startLocalModel(modelId, port, viaStaging, null, null, null);
    }

    public ObjectNode startLocalModel(
            String modelId,
            Integer port,
            boolean viaStaging,
            Integer maxPrefillLength,
            Integer maxKvCacheLength,
            Integer prefillChunkSize) throws IOException {
        String cleanModel = cleanValue(modelId, "modelId");
        List<String> args = new ArrayList<>(List.of("local-models", "start", cleanModel));
        if (port != null && port > 0) {
            if (port > 65535) throw new IllegalArgumentException("port must be between 1 and 65535");
            args.add("--port");
            args.add(Integer.toString(port));
        }
        if (viaStaging) {
            args.add("--via-staging");
        }
        if (maxPrefillLength != null) {
            if (maxPrefillLength < 0) throw new IllegalArgumentException("maxPrefillLength must be >= 0");
            args.add("--max-prefill");
            args.add(Integer.toString(maxPrefillLength));
        }
        if (maxKvCacheLength != null) {
            if (maxKvCacheLength < 0) throw new IllegalArgumentException("maxKvCacheLength must be >= 0");
            args.add("--max-kv-cache");
            args.add(Integer.toString(maxKvCacheLength));
        }
        if (prefillChunkSize != null) {
            if (prefillChunkSize < 0) throw new IllegalArgumentException("prefillChunkSize must be >= 0");
            args.add("--prefill-chunk");
            args.add(Integer.toString(prefillChunkSize));
        }
        args.add("--json");
        return runJson(args, NO_TIMEOUT_SECONDS);
    }

    /**
     * Launches an asynchronous local model start (or restart) job streaming structured startup phases
     * (resolving, downloading, converting to SDZ, starting server, loading weights, compiling DSP)
     * over SSE.
     */
    public ObjectNode startLocalModelAsync(
            String modelId,
            Integer port,
            boolean viaStaging,
            Integer maxPrefillLength,
            Integer maxKvCacheLength,
            Integer prefillChunkSize,
            boolean restart) throws IOException {
        String cleanModel = (modelId != null && !modelId.isBlank()) ? cleanValue(modelId, "modelId") : "";
        if (!restart && cleanModel.isEmpty()) {
            throw new IllegalArgumentException("modelId is required");
        }
        String effectiveId = cleanModel.isEmpty() ? "__all__" : cleanModel;
        pruneExpiredStartJobs();

        for (LocalModelStartJob existing : startJobs.values()) {
            if (existing.isActive() && localModelIdsMatch(existing.modelId, effectiveId)) {
                ObjectNode snap = existing.toSnapshot();
                snap.put("alreadyRunning", true);
                return snap;
            }
        }

        if (!restart && !cleanModel.isEmpty()) {
            // Check shared on-disk in-flight starts (e.g. inline ad-hoc chat or CLI start) so
            // clicking Start under Models joins the exact same load instead of duplicating it.
            for (ObjectNode sharedStart : readSharedActiveStarts()) {
                if (localModelIdsMatch(sharedStart.path("modelId").asText(""), cleanModel)) {
                    sharedStart.put("alreadyRunning", true);
                    return sharedStart;
                }
            }
            // When no explicit port/staging/sizing override was requested, immediately acknowledge
            // any live server already serving this model (whether started by chat or Models tab).
            boolean noCustomOverrides = port == null && !viaStaging
                    && maxPrefillLength == null && maxKvCacheLength == null && prefillChunkSize == null;
            if (noCustomOverrides) {
                ObjectNode existingServer = findLiveRunningServer(cleanModel);
                if (existingServer != null) {
                    return alreadyServingSnapshot(existingServer);
                }
            }
        }

        List<String> args = new ArrayList<>();
        if (restart) {
            args.add("local-models");
            args.add("restart");
            if (!cleanModel.isEmpty()) {
                args.add(cleanModel);
            }
        } else {
            args.add("local-models");
            args.add("start");
            args.add(cleanModel);
            if (port != null && port > 0) {
                if (port > 65535) throw new IllegalArgumentException("port must be between 1 and 65535");
                args.add("--port");
                args.add(Integer.toString(port));
            }
            if (viaStaging) {
                args.add("--via-staging");
            }
            if (maxPrefillLength != null) {
                if (maxPrefillLength < 0) throw new IllegalArgumentException("maxPrefillLength must be >= 0");
                args.add("--max-prefill");
                args.add(Integer.toString(maxPrefillLength));
            }
            if (maxKvCacheLength != null) {
                if (maxKvCacheLength < 0) throw new IllegalArgumentException("maxKvCacheLength must be >= 0");
                args.add("--max-kv-cache");
                args.add(Integer.toString(maxKvCacheLength));
            }
            if (prefillChunkSize != null) {
                if (prefillChunkSize < 0) throw new IllegalArgumentException("prefillChunkSize must be >= 0");
                args.add("--prefill-chunk");
                args.add(Integer.toString(prefillChunkSize));
            }
        }
        args.add("--progress-jsonl");
        args.add("--json");

        String jobId = "start-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        LocalModelStartJob job = new LocalModelStartJob(jobId, effectiveId, restart ? "restart" : "start", viaStaging);
        startJobs.put(jobId, job);

        Thread worker = new Thread(() -> runStreamingStartJob(job, scoped(args)),
                "kompile-web-model-start-" + jobId);
        worker.setDaemon(true);
        worker.start();
        return job.toSnapshot();
    }

    /** Lists active and recently completed/failed local model start jobs (active first, newest first). */
    public ObjectNode listLocalModelStarts() {
        pruneExpiredStartJobs();
        List<LocalModelStartJob> ordered = new ArrayList<>(startJobs.values());
        ordered.sort(Comparator
                .comparing((LocalModelStartJob j) -> !j.isActive())
                .thenComparing(Comparator.comparingLong((LocalModelStartJob j) -> j.startedAtMs).reversed()));
        List<ObjectNode> snapshots = new ArrayList<>();
        for (LocalModelStartJob job : ordered) {
            snapshots.add(job.toSnapshot());
        }
        // Merge shared in-flight starts written by LocalModelManagerService (e.g. ad-hoc chat inline
        // loading or CLI `kompile local-models start`) so every UI surface shares one source of truth.
        List<ObjectNode> liveServers = readLiveRunningServers();
        for (ObjectNode shared : readSharedActiveStarts()) {
            String sharedModel = shared.path("modelId").asText("");
            boolean coveredByInMemory = ordered.stream()
                    .anyMatch(j -> j.isActive() && localModelIdsMatch(j.modelId, sharedModel));
            boolean alreadyServing = liveServers.stream()
                    .anyMatch(s -> localModelIdsMatch(s.path("modelId").asText(""), sharedModel));
            if (!coveredByInMemory && !alreadyServing) {
                snapshots.add(0, shared);
            }
        }
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("count", snapshots.size());
        ArrayNode arr = out.putArray("starts");
        for (ObjectNode snap : snapshots) {
            arr.add(snap);
        }
        return out;
    }

    /** Returns the latest snapshot for a single local model start job, or null if not found. */
    public ObjectNode getLocalModelStart(String jobId) {
        String cleanId = cleanValue(jobId, "jobId");
        LocalModelStartJob job = startJobs.get(cleanId);
        if (job != null) {
            return job.toSnapshot();
        }
        if (cleanId.startsWith("shared-")) {
            for (ObjectNode shared : readSharedActiveStarts()) {
                if (cleanId.equals(shared.path("jobId").asText(""))) {
                    return shared;
                }
            }
        }
        return null;
    }

    /** Attaches an SSE stream to a local model start job, emitting current and subsequent phase updates. */
    public void streamLocalModelStart(String jobId, SseEmitter emitter) {
        String cleanId = cleanValue(jobId, "jobId");
        LocalModelStartJob job = startJobs.get(cleanId);
        if (job == null) {
            if (cleanId.startsWith("shared-")) {
                streamSharedLocalModelStart(cleanId, emitter);
                return;
            }
            try {
                ObjectNode err = MAPPER.createObjectNode()
                        .put("ok", false)
                        .put("jobId", cleanId)
                        .put("status", "not_found")
                        .put("error", "Model start job not found: " + cleanId);
                emitter.send(SseEmitter.event().name("error").data(err));
            } catch (IOException ignored) {
                // Client disconnected.
            } finally {
                emitter.complete();
            }
            return;
        }
        emitter.onCompletion(() -> job.emitters.remove(emitter));
        emitter.onTimeout(() -> {
            job.emitters.remove(emitter);
            emitter.complete();
        });
        emitter.onError(ex -> job.emitters.remove(emitter));

        job.emitters.add(emitter);
        try {
            emitter.send(SseEmitter.event().name(job.sseEventName()).data(job.toSnapshot()));
            if (!job.isActive()) {
                job.emitters.remove(emitter);
                emitter.complete();
            }
        } catch (IOException ignored) {
            job.emitters.remove(emitter);
            emitter.complete();
        }
    }

    /** Cancels an active local model start job and terminates its CLI subprocess tree. */
    public ObjectNode cancelLocalModelStart(String jobId) {
        String cleanId = cleanValue(jobId, "jobId");
        LocalModelStartJob job = startJobs.get(cleanId);
        if (job == null) {
            if (cleanId.startsWith("shared-")) {
                throw new IllegalArgumentException(
                        "This model load was initiated inline by another tab/chat turn; stop that turn to cancel it.");
            }
            throw new IllegalArgumentException("Model start job not found: " + cleanId);
        }
        if (job.isActive()) {
            job.markCancelled();
            Process proc = job.process.getAndSet(null);
            if (proc != null) {
                terminateProcessTree(proc);
            }
            job.broadcast();
        }
        return job.toSnapshot();
    }

    private void runStreamingStartJob(LocalModelStartJob job, List<String> cliArgs) {
        Process proc = null;
        StringBuilder stderrBuf = new StringBuilder();
        StringBuilder rawStdoutBuf = new StringBuilder();
        try {
            proc = streamingLauncher.start(cliArgs);
            job.process.set(proc);
            if ("cancelled".equals(job.status)) {
                terminateProcessTree(proc);
                return;
            }
            Thread tErr = readStream(proc.getErrorStream(), stderrBuf);
            boolean sawComplete = false;
            String errorText = null;
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (rawStdoutBuf.length() < 64 * 1024) {
                        if (!rawStdoutBuf.isEmpty()) rawStdoutBuf.append('\n');
                        rawStdoutBuf.append(line);
                    }
                    String trimmed = line.trim();
                    if (!trimmed.startsWith("{")) {
                        continue;
                    }
                    try {
                        JsonNode node = MAPPER.readTree(trimmed);
                        if (!(node instanceof ObjectNode obj)) {
                            continue;
                        }
                        String type = obj.path("type").asText("");
                        if ("progress".equals(type)) {
                            job.applyProgressEvent(obj);
                            job.broadcast();
                        } else if ("complete".equals(type)
                                || (type.isEmpty() && obj.path("ok").asBoolean(false)
                                        && (obj.has("server") || obj.has("restarted")))) {
                            sawComplete = true;
                            job.applyCompletionEvent(obj);
                        } else if ("error".equals(type)
                                || (type.isEmpty() && obj.has("ok") && !obj.path("ok").asBoolean(true))) {
                            String msg = obj.path("error").asText(obj.path("message").asText(""));
                            if (!msg.isBlank()) {
                                errorText = msg;
                            }
                        }
                    } catch (IOException ignored) {
                        // Ignore non-JSON log noise on stdout.
                    }
                }
            }
            proc.waitFor();
            tErr.join(2000);
            if ("cancelled".equals(job.status)) {
                return;
            }
            int exitCode = proc.exitValue();
            if (exitCode == 0 && (sawComplete || errorText == null)) {
                readCache.clear();
                job.markCompleted();
                job.broadcast();
            } else {
                String msg = (errorText != null && !errorText.isBlank())
                        ? errorText
                        : summarizeCliError(stderrBuf.toString(), rawStdoutBuf.toString(), exitCode);
                job.markFailed(msg);
                job.broadcast();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (proc != null) terminateProcessTree(proc);
            if (!"cancelled".equals(job.status)) {
                job.markFailed("Model start interrupted");
                job.broadcast();
            }
        } catch (IOException | RuntimeException e) {
            if (proc != null) terminateProcessTree(proc);
            if (!"cancelled".equals(job.status)) {
                job.markFailed(e.getMessage() != null ? e.getMessage() : e.toString());
                job.broadcast();
            }
        } finally {
            job.process.set(null);
        }
    }

    private void pruneExpiredStartJobs() {
        long cutoff = System.currentTimeMillis() - COMPLETED_DOWNLOAD_RETENTION_MS;
        startJobs.entrySet().removeIf(entry -> {
            LocalModelStartJob j = entry.getValue();
            return !j.isActive() && j.completedAtMs > 0L && j.completedAtMs < cutoff;
        });
    }

    private static final long SHARED_START_STALE_MS = 20 * 60_000L;

    private List<ObjectNode> readSharedActiveStarts() {
        Path file = effectiveHome().toAbsolutePath().normalize().resolve("local-models").resolve("starts.json");
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            JsonNode root = MAPPER.readTree(file.toFile());
            JsonNode arr = root.path("starts");
            if (!arr.isArray()) {
                return List.of();
            }
            long now = System.currentTimeMillis();
            List<ObjectNode> out = new ArrayList<>();
            for (JsonNode n : arr) {
                String startId = n.path("startId").asText("");
                String modelId = n.path("modelId").asText("");
                if (startId.isBlank() || modelId.isBlank()) {
                    continue;
                }
                long ownerPid = n.path("ownerPid").asLong(-1L);
                long startedAtMs = n.path("startedAtMs").asLong(now);
                long updatedAtMs = n.path("updatedAtMs").asLong(startedAtMs);
                boolean ownerAlive = ownerPid > 0
                        ? ProcessHandle.of(ownerPid).map(ProcessHandle::isAlive).orElse(false)
                        : (now - updatedAtMs) < SHARED_START_STALE_MS;
                if (!ownerAlive || (now - updatedAtMs) >= SHARED_START_STALE_MS) {
                    continue;
                }
                String phase = n.path("phase").asText("starting_server");
                String source = n.path("source").asText("chat");
                String message = n.path("message").asText("Starting " + modelId + "...");
                String detail = n.path("detail").asText("");
                ObjectNode snap = MAPPER.createObjectNode();
                snap.put("ok", true);
                snap.put("jobId", "shared-" + startId);
                snap.put("modelId", modelId);
                snap.put("action", "start");
                snap.put("source", source);
                snap.put("viaStaging", false);
                snap.put("status", phase);
                snap.put("phase", phase);
                snap.put("active", true);
                snap.put("message", message);
                if (!detail.isBlank()) {
                    snap.put("detail", detail);
                }
                snap.put("elapsedMs", Math.max(0L, now - startedAtMs));
                long phaseElapsed = n.path("elapsedMs").asLong(0L);
                if (phaseElapsed > 0L) {
                    snap.put("phaseElapsedMs", phaseElapsed);
                }
                long bytesProcessed = n.path("bytesProcessed").asLong(-1L);
                long totalBytes = n.path("totalBytes").asLong(-1L);
                if (bytesProcessed >= 0L) {
                    snap.put("bytesProcessed", bytesProcessed);
                }
                if (totalBytes > 0L) {
                    snap.put("totalBytes", totalBytes);
                    if (bytesProcessed >= 0L && bytesProcessed <= totalBytes) {
                        snap.put("percent", Math.round(((bytesProcessed * 100.0) / totalBytes) * 10.0) / 10.0);
                    }
                }
                int fileIndex = n.path("fileIndex").asInt(0);
                int totalFiles = n.path("totalFiles").asInt(0);
                if (fileIndex > 0) snap.put("fileIndex", fileIndex);
                if (totalFiles > 0) snap.put("totalFiles", totalFiles);
                ArrayNode stepsArr = snap.putArray("steps");
                ObjectNode stepNode = stepsArr.addObject();
                stepNode.put("phase", phase);
                stepNode.put("message", message);
                if (!detail.isBlank()) stepNode.put("detail", detail);
                stepNode.put("completed", false);
                stepNode.put("startedAtMs", startedAtMs);
                snap.put("startedAt", Instant.ofEpochMilli(startedAtMs).toString());
                snap.put("updatedAt", Instant.ofEpochMilli(updatedAtMs).toString());
                out.add(snap);
            }
            return out;
        } catch (IOException ignored) {
            return List.of();
        }
    }

    private List<ObjectNode> readLiveRunningServers() {
        Path file = effectiveHome().toAbsolutePath().normalize().resolve("local-models").resolve("servers.json");
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            JsonNode root = MAPPER.readTree(file.toFile());
            JsonNode arr = root.path("servers");
            if (!arr.isArray()) {
                return List.of();
            }
            List<ObjectNode> out = new ArrayList<>();
            for (JsonNode n : arr) {
                if (!(n instanceof ObjectNode obj)) {
                    continue;
                }
                String modelId = obj.path("modelId").asText("");
                String baseUrl = obj.path("baseUrl").asText("");
                if (modelId.isBlank() || baseUrl.isBlank()) {
                    continue;
                }
                long pid = obj.path("pid").asLong(-1L);
                boolean alive = pid > 0
                        ? ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)
                        : true;
                if (alive) {
                    out.add(obj.deepCopy());
                }
            }
            return out;
        } catch (IOException ignored) {
            return List.of();
        }
    }

    private ObjectNode findLiveRunningServer(String requestedModel) {
        if (requestedModel == null || requestedModel.isBlank()) {
            return null;
        }
        for (ObjectNode srv : readLiveRunningServers()) {
            if (localModelIdsMatch(srv.path("modelId").asText(""), requestedModel)) {
                return srv;
            }
        }
        return null;
    }

    private ObjectNode alreadyServingSnapshot(ObjectNode server) {
        String modelId = server.path("modelId").asText("");
        String baseUrl = server.path("baseUrl").asText("");
        String mode = server.path("mode").asText("local-serving");
        boolean fromChat = "local-serving-auto".equals(mode);
        String msg = "Model '" + modelId + "' is already serving at " + baseUrl
                + (fromChat ? " (loaded by chat)" : "");
        long now = System.currentTimeMillis();
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("jobId", "existing-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        out.put("modelId", modelId);
        out.put("action", "start");
        out.put("source", fromChat ? "chat" : "manual");
        out.put("viaStaging", "staging".equals(mode));
        out.put("status", "completed");
        out.put("phase", "ready");
        out.put("active", false);
        out.put("alreadyRunning", true);
        out.put("percent", 100.0);
        out.put("elapsedMs", 0L);
        out.put("message", msg);
        ArrayNode stepsArr = out.putArray("steps");
        ObjectNode step = stepsArr.addObject();
        step.put("phase", "ready");
        step.put("message", msg);
        step.put("completed", true);
        step.put("startedAtMs", now);
        out.set("server", server.deepCopy());
        String nowIso = Instant.ofEpochMilli(now).toString();
        out.put("startedAt", server.path("startedAt").asText(nowIso));
        out.put("updatedAt", nowIso);
        out.put("completedAt", nowIso);
        return out;
    }

    private static final long SHARED_START_POLL_INTERVAL_MS = 400L;
    private static final long SHARED_START_HEARTBEAT_INTERVAL_MS = 15_000L;
    private static final long SHARED_START_MAX_DURATION_MS = TimeUnit.MINUTES.toMillis(30);

    private void streamSharedLocalModelStart(String sharedJobId, SseEmitter emitter) {
        streamSharedLocalModelStart(sharedJobId, emitter,
                SHARED_START_POLL_INTERVAL_MS,
                SHARED_START_HEARTBEAT_INTERVAL_MS,
                SHARED_START_MAX_DURATION_MS);
    }

    void streamSharedLocalModelStart(String sharedJobId, SseEmitter emitter,
                                     long pollIntervalMs, long heartbeatIntervalMs, long maxDurationMs) {
        ObjectNode initial = getLocalModelStart(sharedJobId);
        if (initial == null) {
            try {
                ObjectNode err = MAPPER.createObjectNode()
                        .put("ok", false)
                        .put("jobId", sharedJobId)
                        .put("status", "not_found")
                        .put("error", "Model start job not found: " + sharedJobId);
                emitter.send(SseEmitter.event().name("error").data(err));
            } catch (IOException ignored) {
                // Client disconnected.
            } finally {
                emitter.complete();
            }
            return;
        }
        String modelId = initial.path("modelId").asText("");
        String source = initial.path("source").asText("chat");
        long effectivePollMs = Math.max(10L, pollIntervalMs);
        long effectiveHeartbeatMs = Math.max(effectivePollMs, heartbeatIntervalMs);
        long effectiveMaxDurationMs = Math.max(effectivePollMs, maxDurationMs);
        AtomicBoolean closed = new AtomicBoolean(false);

        Thread watcher = new Thread(() -> {
            long startedAtMs = System.currentTimeMillis();
            long lastEmitAtMs = startedAtMs;
            try {
                emitter.send(SseEmitter.event().name("progress").data(initial));
                String lastJson = initial.toString();
                while (!closed.get() && !Thread.currentThread().isInterrupted()) {
                    Thread.sleep(effectivePollMs);
                    if (closed.get() || Thread.currentThread().isInterrupted()) break;
                    long now = System.currentTimeMillis();
                    if (now - startedAtMs >= effectiveMaxDurationMs) {
                        return;
                    }
                    ObjectNode current = getLocalModelStart(sharedJobId);
                    if (current != null) {
                        String nextJson = current.toString();
                        if (!nextJson.equals(lastJson)) {
                            lastJson = nextJson;
                            emitter.send(SseEmitter.event().name("progress").data(current));
                            lastEmitAtMs = System.currentTimeMillis();
                        } else if (now - lastEmitAtMs >= effectiveHeartbeatMs) {
                            emitter.send(SseEmitter.event().name("heartbeat")
                                    .data(MAPPER.createObjectNode().put("jobId", sharedJobId)));
                            lastEmitAtMs = System.currentTimeMillis();
                        }
                        continue;
                    }
                    // Start finished — check whether the model is now live in servers.json.
                    ObjectNode live = findLiveRunningServer(modelId);
                    if (live != null) {
                        ObjectNode done = alreadyServingSnapshot(live);
                        done.put("jobId", sharedJobId);
                        done.put("source", source);
                        done.remove("alreadyRunning");
                        emitter.send(SseEmitter.event().name("complete").data(done));
                    } else {
                        ObjectNode failed = MAPPER.createObjectNode();
                        failed.put("ok", false);
                        failed.put("jobId", sharedJobId);
                        failed.put("modelId", modelId);
                        failed.put("source", source);
                        failed.put("status", "failed");
                        failed.put("phase", "failed");
                        failed.put("active", false);
                        failed.put("error", "Model load for '" + modelId + "' ended before the server became ready.");
                        failed.put("message", "Model load for '" + modelId + "' ended before the server became ready.");
                        emitter.send(SseEmitter.event().name("error").data(failed));
                    }
                    return;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (IOException | IllegalStateException ignored) {
                // Client disconnected.
            } finally {
                closed.set(true);
                try {
                    emitter.complete();
                } catch (RuntimeException ignored) {
                    // Already completed.
                }
            }
        }, "kompile-web-shared-start-" + sharedJobId);
        watcher.setDaemon(true);
        emitter.onCompletion(() -> {
            closed.set(true);
            watcher.interrupt();
        });
        emitter.onTimeout(() -> {
            closed.set(true);
            watcher.interrupt();
            emitter.complete();
        });
        emitter.onError(ex -> {
            closed.set(true);
            watcher.interrupt();
        });
        watcher.start();
    }

    private static boolean localModelIdsMatch(String a, String b) {
        if (a == null || b == null) return false;
        String ca = a.trim();
        String cb = b.trim();
        if (ca.isEmpty() || cb.isEmpty()) return false;
        if (ca.equalsIgnoreCase(cb)) return true;
        String na = normalizeModelKey(ca);
        String nb = normalizeModelKey(cb);
        return !na.isEmpty() && na.equals(nb);
    }

    private static String normalizeModelKey(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    private static final class LocalModelStartStep {
        final String phase;
        volatile String message;
        volatile String detail;
        volatile boolean completed;
        final long startedAtMs;

        LocalModelStartStep(String phase, String message, String detail, long startedAtMs) {
            this.phase = phase;
            this.message = message;
            this.detail = detail;
            this.startedAtMs = startedAtMs;
        }
    }

    private static final class LocalModelStartJob {
        final String jobId;
        final String modelId;
        final String action;
        final boolean viaStaging;
        final long startedAtMs;
        volatile String source = "manual";
        volatile boolean alreadyRunning = false;
        volatile long updatedAtMs;
        volatile long completedAtMs = 0L;
        volatile String status = "queued";
        volatile String phase = "resolving";
        volatile String message;
        volatile String detail = "";
        volatile long phaseElapsedMs = 0L;
        volatile long bytesProcessed = -1L;
        volatile long totalBytes = -1L;
        volatile double percent = -1.0;
        volatile int fileIndex = 0;
        volatile int totalFiles = 0;
        volatile ObjectNode server;
        volatile String error = "";
        final List<LocalModelStartStep> steps = new ArrayList<>();
        final AtomicReference<Process> process = new AtomicReference<>();
        final CopyOnWriteArrayList<SseEmitter> emitters = new CopyOnWriteArrayList<>();

        LocalModelStartJob(String jobId, String modelId, String action, boolean viaStaging) {
            this.jobId = jobId;
            this.modelId = modelId;
            this.action = action;
            this.viaStaging = viaStaging;
            this.startedAtMs = System.currentTimeMillis();
            this.updatedAtMs = this.startedAtMs;
            this.message = "restart".equals(action)
                    ? "Restarting " + ("__all__".equals(modelId) ? "local model server(s)" : modelId) + "..."
                    : "Starting " + modelId + "...";
        }

        boolean isActive() {
            String s = this.status;
            return !"completed".equals(s) && !"failed".equals(s) && !"cancelled".equals(s);
        }

        String sseEventName() {
            return switch (this.status) {
                case "completed" -> "complete";
                case "failed" -> "error";
                case "cancelled" -> "cancelled";
                default -> "progress";
            };
        }

        synchronized void applyProgressEvent(ObjectNode obj) {
            if (!isActive()) return;
            long now = System.currentTimeMillis();
            this.updatedAtMs = now;
            String incomingPhase = obj.path("phase").asText("").trim();
            if (!incomingPhase.isEmpty()) {
                this.phase = incomingPhase;
                if (!"ready".equalsIgnoreCase(incomingPhase)) {
                    this.status = incomingPhase;
                }
            }
            String incomingMessage = obj.path("message").asText("");
            if (!incomingMessage.isBlank()) {
                this.message = incomingMessage;
            }
            if (obj.has("detail")) {
                this.detail = obj.path("detail").asText("");
            }
            if (obj.hasNonNull("elapsedMs")) {
                this.phaseElapsedMs = Math.max(0L, obj.path("elapsedMs").asLong(this.phaseElapsedMs));
            }
            if (obj.hasNonNull("bytesProcessed") || obj.hasNonNull("bytesDownloaded")) {
                long bytes = obj.hasNonNull("bytesProcessed")
                        ? obj.path("bytesProcessed").asLong(-1L)
                        : obj.path("bytesDownloaded").asLong(-1L);
                this.bytesProcessed = bytes;
            } else {
                this.bytesProcessed = -1L;
            }
            if (obj.hasNonNull("totalBytes")) {
                this.totalBytes = obj.path("totalBytes").asLong(-1L);
            } else {
                this.totalBytes = -1L;
            }
            if (obj.hasNonNull("percent")) {
                double pct = obj.path("percent").asDouble(-1.0);
                this.percent = (pct >= 0.0 && pct <= 100.0) ? pct : -1.0;
            } else if (this.totalBytes > 0L && this.bytesProcessed >= 0L && this.bytesProcessed <= this.totalBytes) {
                this.percent = Math.round(((this.bytesProcessed * 100.0) / this.totalBytes) * 10.0) / 10.0;
            } else {
                this.percent = -1.0;
            }
            this.fileIndex = obj.path("fileIndex").asInt(0);
            this.totalFiles = obj.path("totalFiles").asInt(0);

            recordStep(this.phase, this.message, this.detail, now);
        }

        private void recordStep(String stepPhase, String stepMessage, String stepDetail, long now) {
            if (stepPhase == null || stepPhase.isBlank()) return;
            if (!steps.isEmpty()) {
                LocalModelStartStep last = steps.get(steps.size() - 1);
                if (last.phase.equalsIgnoreCase(stepPhase)) {
                    if (stepMessage != null && !stepMessage.isBlank()) last.message = stepMessage;
                    if (stepDetail != null) last.detail = stepDetail;
                    if ("ready".equalsIgnoreCase(stepPhase)) last.completed = true;
                    return;
                }
                last.completed = true;
            }
            LocalModelStartStep next = new LocalModelStartStep(stepPhase, stepMessage, stepDetail, now);
            if ("ready".equalsIgnoreCase(stepPhase)) {
                next.completed = true;
            }
            steps.add(next);
        }

        synchronized void applyCompletionEvent(ObjectNode obj) {
            this.updatedAtMs = System.currentTimeMillis();
            if (obj.has("server") && obj.get("server").isObject()) {
                this.server = (ObjectNode) obj.get("server").deepCopy();
            }
            if (obj.path("alreadyRunning").asBoolean(false)) {
                this.alreadyRunning = true;
            }
            String msg = obj.path("message").asText("");
            if (!msg.isBlank()) {
                this.message = msg;
            }
        }

        synchronized void markCompleted() {
            long now = System.currentTimeMillis();
            this.updatedAtMs = now;
            this.completedAtMs = now;
            this.status = "completed";
            this.phase = "ready";
            this.percent = 100.0;
            for (LocalModelStartStep s : steps) {
                s.completed = true;
            }
            if (this.message == null || this.message.isBlank()) {
                this.message = "Started local model " + modelId;
            }
        }

        synchronized void markFailed(String errMsg) {
            long now = System.currentTimeMillis();
            this.updatedAtMs = now;
            this.completedAtMs = now;
            this.status = "failed";
            this.error = (errMsg != null && !errMsg.isBlank()) ? errMsg : "Model start failed";
            this.message = this.error;
        }

        synchronized void markCancelled() {
            long now = System.currentTimeMillis();
            this.updatedAtMs = now;
            this.completedAtMs = now;
            this.status = "cancelled";
            this.message = "Model start cancelled";
        }

        synchronized ObjectNode toSnapshot() {
            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", !"failed".equals(status));
            out.put("jobId", jobId);
            out.put("modelId", modelId);
            out.put("action", action);
            out.put("source", source);
            out.put("viaStaging", viaStaging);
            out.put("status", status);
            out.put("phase", phase);
            out.put("active", isActive());
            if (alreadyRunning) {
                out.put("alreadyRunning", true);
            }
            out.put("message", message != null ? message : "");
            if (detail != null && !detail.isBlank()) {
                out.put("detail", detail);
            }
            long totalElapsed = isActive()
                    ? Math.max(0L, System.currentTimeMillis() - startedAtMs)
                    : Math.max(0L, (completedAtMs > 0L ? completedAtMs : updatedAtMs) - startedAtMs);
            out.put("elapsedMs", totalElapsed);
            if (phaseElapsedMs > 0L) {
                out.put("phaseElapsedMs", phaseElapsedMs);
            }
            if (bytesProcessed >= 0L) {
                out.put("bytesProcessed", bytesProcessed);
            }
            if (totalBytes > 0L) {
                out.put("totalBytes", totalBytes);
            }
            if (percent >= 0.0) {
                out.put("percent", percent);
            }
            if (fileIndex > 0) {
                out.put("fileIndex", fileIndex);
            }
            if (totalFiles > 0) {
                out.put("totalFiles", totalFiles);
            }
            ArrayNode stepsArr = out.putArray("steps");
            for (LocalModelStartStep s : steps) {
                ObjectNode sn = stepsArr.addObject();
                sn.put("phase", s.phase);
                sn.put("message", s.message != null ? s.message : "");
                if (s.detail != null && !s.detail.isBlank()) {
                    sn.put("detail", s.detail);
                }
                sn.put("completed", s.completed);
                sn.put("startedAtMs", s.startedAtMs);
            }
            if (server != null) {
                out.set("server", server.deepCopy());
            }
            if (error != null && !error.isBlank()) {
                out.put("error", error);
            }
            out.put("startedAt", Instant.ofEpochMilli(startedAtMs).toString());
            out.put("updatedAt", Instant.ofEpochMilli(updatedAtMs).toString());
            if (completedAtMs > 0L) {
                out.put("completedAt", Instant.ofEpochMilli(completedAtMs).toString());
            }
            return out;
        }

        void broadcast() {
            ObjectNode snap = toSnapshot();
            String eventName = sseEventName();
            boolean terminal = !isActive();
            for (SseEmitter emitter : emitters) {
                try {
                    emitter.send(SseEmitter.event().name(eventName).data(snap));
                    if (terminal) {
                        emitters.remove(emitter);
                        emitter.complete();
                    }
                } catch (IOException | IllegalStateException ignored) {
                    emitters.remove(emitter);
                    try {
                        emitter.complete();
                    } catch (RuntimeException ignore2) {
                        // Already completed.
                    }
                }
            }
        }
    }

    public ObjectNode getLocalModelRuntimeConfig(String modelId) throws IOException {
        List<String> args = new ArrayList<>(List.of("local-models", "config"));
        if (modelId != null && !modelId.isBlank()) {
            args.add(cleanValue(modelId, "modelId"));
        }
        args.add("--json");
        return runJson(args);
    }

    public ObjectNode updateLocalModelRuntimeConfig(
            String modelId,
            String maxPrefillLength,
            String maxKvCacheLength,
            String prefillChunkSize,
            boolean reset) throws IOException {
        return updateLocalModelRuntimeConfig(
                modelId, maxPrefillLength, maxKvCacheLength, prefillChunkSize, reset,
                null, null, null, null, null);
    }

    public ObjectNode updateLocalModelRuntimeConfig(
            String modelId,
            String maxPrefillLength,
            String maxKvCacheLength,
            String prefillChunkSize,
            boolean reset,
            String maxStreams,
            String pagedKvBlockSize,
            String failClosedMemoryAdmission,
            String decodePipelineDepth,
            String pagedKvAttention) throws IOException {
        return updateLocalModelRuntimeConfig(
                modelId, maxPrefillLength, maxKvCacheLength, prefillChunkSize, reset,
                maxStreams, pagedKvBlockSize, failClosedMemoryAdmission, decodePipelineDepth, pagedKvAttention,
                null, null, null, null, null);
    }

    public ObjectNode updateLocalModelRuntimeConfig(
            String modelId,
            String maxPrefillLength,
            String maxKvCacheLength,
            String prefillChunkSize,
            boolean reset,
            String maxStreams,
            String pagedKvBlockSize,
            String failClosedMemoryAdmission,
            String decodePipelineDepth,
            String pagedKvAttention,
            String maxQueueDepth,
            String enableNgramSpeculation,
            String enableKvPreemption,
            String enableKvHostSwap,
            String enablePersistentPrefixCache) throws IOException {
        return updateLocalModelRuntimeConfig(
                modelId, maxPrefillLength, maxKvCacheLength, prefillChunkSize, reset,
                maxStreams, pagedKvBlockSize, failClosedMemoryAdmission, decodePipelineDepth, pagedKvAttention,
                maxQueueDepth, enableNgramSpeculation, enableKvPreemption, enableKvHostSwap,
                enablePersistentPrefixCache, null, null, null, null);
    }

    public ObjectNode updateLocalModelRuntimeConfig(
            String modelId,
            String maxPrefillLength,
            String maxKvCacheLength,
            String prefillChunkSize,
            boolean reset,
            String maxStreams,
            String pagedKvBlockSize,
            String failClosedMemoryAdmission,
            String decodePipelineDepth,
            String pagedKvAttention,
            String maxQueueDepth,
            String enableNgramSpeculation,
            String enableKvPreemption,
            String enableKvHostSwap,
            String enablePersistentPrefixCache,
            String kvCacheQuantFormat,
            String activeKvQuantFormat,
            String enableAsyncDetokenization,
            String enableRuntimeLoraHooks) throws IOException {
        return updateLocalModelRuntimeConfig(
                modelId, maxPrefillLength, maxKvCacheLength, prefillChunkSize, reset,
                maxStreams, pagedKvBlockSize, failClosedMemoryAdmission, decodePipelineDepth,
                pagedKvAttention, maxQueueDepth, enableNgramSpeculation, enableKvPreemption,
                enableKvHostSwap, enablePersistentPrefixCache, kvCacheQuantFormat,
                activeKvQuantFormat, enableAsyncDetokenization, enableRuntimeLoraHooks,
                null, null);
    }

    public ObjectNode updateLocalModelRuntimeConfig(
            String modelId,
            String maxPrefillLength,
            String maxKvCacheLength,
            String prefillChunkSize,
            boolean reset,
            String maxStreams,
            String pagedKvBlockSize,
            String failClosedMemoryAdmission,
            String decodePipelineDepth,
            String pagedKvAttention,
            String maxQueueDepth,
            String enableNgramSpeculation,
            String enableKvPreemption,
            String enableKvHostSwap,
            String enablePersistentPrefixCache,
            String kvCacheQuantFormat,
            String activeKvQuantFormat,
            String enableAsyncDetokenization,
            String enableRuntimeLoraHooks,
            String idleUnloadMinutes,
            String maxResidentServers) throws IOException {
        return updateLocalModelRuntimeConfig(
                modelId, maxPrefillLength, maxKvCacheLength, prefillChunkSize, reset,
                maxStreams, pagedKvBlockSize, failClosedMemoryAdmission, decodePipelineDepth,
                pagedKvAttention, maxQueueDepth, enableNgramSpeculation, enableKvPreemption,
                enableKvHostSwap, enablePersistentPrefixCache, kvCacheQuantFormat,
                activeKvQuantFormat, enableAsyncDetokenization, enableRuntimeLoraHooks,
                idleUnloadMinutes, maxResidentServers, null);
    }

    public ObjectNode updateLocalModelRuntimeConfig(
            String modelId,
            String maxPrefillLength,
            String maxKvCacheLength,
            String prefillChunkSize,
            boolean reset,
            String maxStreams,
            String pagedKvBlockSize,
            String failClosedMemoryAdmission,
            String decodePipelineDepth,
            String pagedKvAttention,
            String maxQueueDepth,
            String enableNgramSpeculation,
            String enableKvPreemption,
            String enableKvHostSwap,
            String enablePersistentPrefixCache,
            String kvCacheQuantFormat,
            String activeKvQuantFormat,
            String enableAsyncDetokenization,
            String enableRuntimeLoraHooks,
            String idleUnloadMinutes,
            String maxResidentServers,
            String maxNewTokens) throws IOException {
        return updateLocalModelRuntimeConfig(
                modelId, maxPrefillLength, maxKvCacheLength, prefillChunkSize, reset,
                maxStreams, pagedKvBlockSize, failClosedMemoryAdmission, decodePipelineDepth,
                pagedKvAttention, maxQueueDepth, enableNgramSpeculation, enableKvPreemption,
                enableKvHostSwap, enablePersistentPrefixCache, kvCacheQuantFormat,
                activeKvQuantFormat, enableAsyncDetokenization, enableRuntimeLoraHooks,
                idleUnloadMinutes, maxResidentServers, maxNewTokens,
                null, null, null, null, null);
    }

    public ObjectNode updateLocalModelRuntimeConfig(
            String modelId,
            String maxPrefillLength,
            String maxKvCacheLength,
            String prefillChunkSize,
            boolean reset,
            String maxStreams,
            String pagedKvBlockSize,
            String failClosedMemoryAdmission,
            String decodePipelineDepth,
            String pagedKvAttention,
            String maxQueueDepth,
            String enableNgramSpeculation,
            String enableKvPreemption,
            String enableKvHostSwap,
            String enablePersistentPrefixCache,
            String kvCacheQuantFormat,
            String activeKvQuantFormat,
            String enableAsyncDetokenization,
            String enableRuntimeLoraHooks,
            String idleUnloadMinutes,
            String maxResidentServers,
            String maxNewTokens,
            String speculativeDrafter,
            String maxSpeculativeTokens,
            String draftModelPath,
            String decodeStrategy,
            String mtpHeadPath) throws IOException {
        List<String> args = new ArrayList<>(List.of("local-models", "config"));
        if (modelId != null && !modelId.isBlank()) {
            args.add(cleanValue(modelId, "modelId"));
        }
        if (reset) {
            args.add("--reset");
        } else {
            if (maxPrefillLength != null && !maxPrefillLength.isBlank()) {
                args.add("--max-prefill");
                args.add(cleanTokenLimit(maxPrefillLength, "maxPrefillLength"));
            }
            if (maxKvCacheLength != null && !maxKvCacheLength.isBlank()) {
                args.add("--max-kv-cache");
                args.add(cleanTokenLimit(maxKvCacheLength, "maxKvCacheLength"));
            }
            if (prefillChunkSize != null && !prefillChunkSize.isBlank()) {
                args.add("--prefill-chunk");
                args.add(cleanTokenLimit(prefillChunkSize, "prefillChunkSize"));
            }
            if (maxStreams != null && !maxStreams.isBlank()) {
                args.add("--max-streams");
                args.add(cleanPositiveOrAuto(maxStreams, "maxStreams"));
            }
            if (pagedKvBlockSize != null && !pagedKvBlockSize.isBlank()) {
                args.add("--paged-kv-block-size");
                args.add(cleanPositiveOrAuto(pagedKvBlockSize, "pagedKvBlockSize"));
            }
            if (failClosedMemoryAdmission != null && !failClosedMemoryAdmission.isBlank()) {
                args.add("--fail-closed-admission");
                args.add(cleanBooleanOrAuto(failClosedMemoryAdmission, "failClosedMemoryAdmission"));
            }
            if (decodePipelineDepth != null && !decodePipelineDepth.isBlank()) {
                args.add("--decode-pipeline-depth");
                args.add(cleanPositiveOrAuto(decodePipelineDepth, "decodePipelineDepth"));
            }
            if (pagedKvAttention != null && !pagedKvAttention.isBlank()) {
                args.add("--paged-kv-attention");
                args.add(cleanBooleanOrAuto(pagedKvAttention, "pagedKvAttention"));
            }
            if (maxQueueDepth != null && !maxQueueDepth.isBlank()) {
                args.add("--max-queue-depth");
                args.add(cleanTokenLimit(maxQueueDepth, "maxQueueDepth"));
            }
            if (enableNgramSpeculation != null && !enableNgramSpeculation.isBlank()) {
                args.add("--ngram-speculation");
                args.add(cleanBooleanOrAuto(enableNgramSpeculation, "enableNgramSpeculation"));
            }
            if (enableKvPreemption != null && !enableKvPreemption.isBlank()) {
                args.add("--kv-preemption");
                args.add(cleanBooleanOrAuto(enableKvPreemption, "enableKvPreemption"));
            }
            if (enableKvHostSwap != null && !enableKvHostSwap.isBlank()) {
                args.add("--kv-host-swap");
                args.add(cleanBooleanOrAuto(enableKvHostSwap, "enableKvHostSwap"));
            }
            if (enablePersistentPrefixCache != null && !enablePersistentPrefixCache.isBlank()) {
                args.add("--persistent-prefix-cache");
                args.add(cleanBooleanOrAuto(enablePersistentPrefixCache, "enablePersistentPrefixCache"));
            }
            if (kvCacheQuantFormat != null && !kvCacheQuantFormat.isBlank()) {
                args.add("--kv-cache-quant");
                args.add(cleanKvQuantFormatOrAuto(kvCacheQuantFormat, "kvCacheQuantFormat"));
            }
            if (activeKvQuantFormat != null && !activeKvQuantFormat.isBlank()) {
                args.add("--active-kv-quant");
                args.add(cleanKvQuantFormatOrAuto(activeKvQuantFormat, "activeKvQuantFormat"));
            }
            if (enableAsyncDetokenization != null && !enableAsyncDetokenization.isBlank()) {
                args.add("--async-detok");
                args.add(cleanBooleanOrAuto(enableAsyncDetokenization, "enableAsyncDetokenization"));
            }
            if (enableRuntimeLoraHooks != null && !enableRuntimeLoraHooks.isBlank()) {
                args.add("--runtime-lora-hooks");
                args.add(cleanBooleanOrAuto(enableRuntimeLoraHooks, "enableRuntimeLoraHooks"));
            }
            if (idleUnloadMinutes != null && !idleUnloadMinutes.isBlank()) {
                args.add("--idle-unload-minutes");
                args.add(cleanTokenLimit(idleUnloadMinutes, "idleUnloadMinutes"));
            }
            if (maxResidentServers != null && !maxResidentServers.isBlank()) {
                args.add("--max-resident-servers");
                args.add(cleanPositiveOrAuto(maxResidentServers, "maxResidentServers"));
            }
            if (maxNewTokens != null && !maxNewTokens.isBlank()) {
                args.add("--max-output-tokens");
                args.add(cleanTokenLimit(maxNewTokens, "maxNewTokens"));
            }
            if (speculativeDrafter != null && !speculativeDrafter.isBlank()) {
                args.add("--speculative-drafter");
                args.add(cleanSpeculativeDrafter(speculativeDrafter));
            }
            if (maxSpeculativeTokens != null && !maxSpeculativeTokens.isBlank()) {
                args.add("--max-speculative-tokens");
                args.add(cleanTokenLimit(maxSpeculativeTokens, "maxSpeculativeTokens"));
            }
            if (draftModelPath != null && !draftModelPath.isBlank()) {
                args.add("--draft-model");
                args.add(cleanValue(draftModelPath, "draftModelPath"));
            }
            if (mtpHeadPath != null && !mtpHeadPath.isBlank()) {
                args.add("--mtp-head");
                args.add(cleanValue(mtpHeadPath, "mtpHeadPath"));
            }
            if (decodeStrategy != null && !decodeStrategy.isBlank()) {
                args.add("--decode-strategy");
                args.add(cleanDecodeStrategy(decodeStrategy));
            }
        }
        args.add("--json");
        ObjectNode result = runJson(args);
        if (harnessClient != null) {
            harnessClient.invalidateAllCaches();
        }
        return result;
    }

    private static String cleanSpeculativeDrafter(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (!trimmed.matches("(?i)(default|auto|mtp_auto|mtp|ngram|draft|none|off|disabled)")) {
            throw new IllegalArgumentException(
                    "speculativeDrafter must be default, AUTO, MTP_AUTO, MTP, NGRAM, DRAFT, or NONE");
        }
        return trimmed;
    }

    private static String cleanDecodeStrategy(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (!trimmed.matches("(?i)(default|auto|greedy|sample|speculative)")) {
            throw new IllegalArgumentException(
                    "decodeStrategy must be default, AUTO, GREEDY, SAMPLE, or SPECULATIVE");
        }
        return trimmed;
    }

    private static String cleanKvQuantFormatOrAuto(String raw, String field) {
        String trimmed = raw == null ? "" : raw.trim();
        if (!trimmed.matches("(?i)(auto|default|none|off|fp16|bf16|fp32|int8|fp8|int4)")) {
            throw new IllegalArgumentException(field + " must be 'auto', 'off', INT8, FP8, or INT4");
        }
        return trimmed;
    }

    private static String cleanPositiveOrAuto(String raw, String field) {
        String trimmed = raw == null ? "" : raw.trim();
        if (!trimmed.matches("(?i)(auto|default|[1-9][0-9]{0,5})")) {
            throw new IllegalArgumentException(field + " must be 'auto' or a positive integer");
        }
        return trimmed;
    }

    private static String cleanBooleanOrAuto(String raw, String field) {
        String trimmed = raw == null ? "" : raw.trim();
        if (!trimmed.matches("(?i)(auto|default|true|false|on|off|yes|no|0|1)")) {
            throw new IllegalArgumentException(field + " must be 'auto', true/false, or on/off");
        }
        return trimmed;
    }

    private static String cleanTokenLimit(String raw, String field) {
        String trimmed = raw == null ? "" : raw.trim();
        if (!trimmed.matches("(?i)(auto|default|off|none|0|[0-9]{1,8}k?)")) {
            throw new IllegalArgumentException(field + " must be 'auto', 0, or a positive token count (e.g. 16384 or 16k)");
        }
        return trimmed;
    }

    public ObjectNode listLocalModelAdapters(String modelId) throws IOException {
        List<String> args = new ArrayList<>(List.of("local-models", "adapters"));
        if (modelId != null && !modelId.isBlank()) {
            args.add(cleanValue(modelId, "modelId"));
        }
        args.add("--json");
        return runJson(args);
    }

    public ObjectNode loadLocalModelAdapter(String modelId, String adapterId, String path) throws IOException {
        List<String> args = new ArrayList<>(List.of("local-models", "adapters"));
        if (modelId != null && !modelId.isBlank()) {
            args.add(cleanValue(modelId, "modelId"));
        }
        args.add("--adapter-id");
        args.add(cleanValue(adapterId, "adapterId"));
        args.add("--adapter-path");
        args.add(cleanValue(path, "path"));
        args.add("--json");
        return runJson(args);
    }

    public ObjectNode unloadLocalModelAdapter(String modelId, String adapterId) throws IOException {
        List<String> args = new ArrayList<>(List.of("local-models", "adapters"));
        if (modelId != null && !modelId.isBlank()) {
            args.add(cleanValue(modelId, "modelId"));
        }
        args.add("--unload-adapter");
        args.add(cleanValue(adapterId, "adapterId"));
        args.add("--json");
        return runJson(args);
    }

    public ObjectNode getLocalModelDiagnostics() throws IOException {
        return runJson(List.of("local-models", "diagnostics", "--json"));
    }

    public ObjectNode updateLocalModelDiagnostics(
            String dspDiagnostics,
            String dspDiagnosticsLevel,
            Boolean opTiming,
            Boolean tritonVerbose,
            Boolean debug,
            Boolean verbose,
            Boolean javacppLoggerDebug,
            boolean reset) throws IOException {
        return updateLocalModelDiagnostics(
                dspDiagnostics, dspDiagnosticsLevel, opTiming, tritonVerbose,
                debug, verbose, javacppLoggerDebug, null, reset);
    }

    public ObjectNode updateLocalModelDiagnostics(
            String dspDiagnostics,
            String dspDiagnosticsLevel,
            Boolean opTiming,
            Boolean tritonVerbose,
            Boolean debug,
            Boolean verbose,
            Boolean javacppLoggerDebug,
            String servingLogLevel,
            boolean reset) throws IOException {
        List<String> args = new ArrayList<>(List.of("local-models", "diagnostics"));
        if (reset) {
            args.add("--reset");
        } else {
            if (dspDiagnostics != null) {
                args.add("--dsp-diagnostics=" + cleanDspDiagnostics(dspDiagnostics));
            }
            if (dspDiagnosticsLevel != null && !dspDiagnosticsLevel.isBlank()) {
                args.add("--dsp-level=" + cleanDspLevel(dspDiagnosticsLevel));
            }
            if (opTiming != null) {
                args.add("--op-timing=" + opTiming);
            }
            if (tritonVerbose != null) {
                args.add("--triton-verbose=" + tritonVerbose);
            }
            if (debug != null) {
                args.add("--debug=" + debug);
            }
            if (verbose != null) {
                args.add("--verbose=" + verbose);
            }
            if (javacppLoggerDebug != null) {
                args.add("--javacpp-debug=" + javacppLoggerDebug);
            }
            if (servingLogLevel != null && !servingLogLevel.isBlank()) {
                args.add("--log-level=" + cleanServingLogLevel(servingLogLevel));
            }
        }
        args.add("--json");
        return runJson(args);
    }

    private static String cleanServingLogLevel(String raw) {
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("ERROR", "WARN", "INFO", "DEBUG").contains(upper)) {
            throw new IllegalArgumentException("servingLogLevel must be ERROR, WARN, INFO, or DEBUG");
        }
        return upper;
    }

    private static String cleanDspDiagnostics(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty() || "off".equalsIgnoreCase(trimmed) || "none".equalsIgnoreCase(trimmed)) {
            return "off";
        }
        if (!trimmed.matches("[A-Za-z0-9_, -]{1,200}")) {
            throw new IllegalArgumentException("Invalid dspDiagnostics categories: " + raw);
        }
        return trimmed;
    }

    private static String cleanDspLevel(String raw) {
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (!Set.of("summary", "detailed", "full").contains(lower)) {
            throw new IllegalArgumentException("dspDiagnosticsLevel must be summary, detailed, or full");
        }
        return lower;
    }

    public ObjectNode stopLocalModel(String modelId) throws IOException {
        String cleanModel = cleanValue(modelId, "modelId");
        return runJson(List.of("local-models", "stop", cleanModel, "--json"));
    }

    public ObjectNode stopAllLocalModels() throws IOException {
        return runJson(List.of("local-models", "stop", "--all", "--json"));
    }

    public ObjectNode restartLocalModels(String modelId) throws IOException {
        List<String> args = new ArrayList<>(List.of("local-models", "restart"));
        if (modelId != null && !modelId.isBlank()) {
            args.add(cleanValue(modelId, "modelId"));
        }
        args.add("--json");
        return runJson(args, NO_TIMEOUT_SECONDS);
    }

    public ObjectNode removeLocalModel(String modelId) throws IOException {
        String cleanModel = cleanValue(modelId, "modelId");
        return runJson(List.of("local-models", "remove", cleanModel, "--yes", "--json"));
    }

    public ObjectNode peerModels(String peerName) throws IOException {
        List<String> args = new ArrayList<>(List.of("local-models", "peers"));
        if (peerName != null && !peerName.isBlank()) {
            args.add(validateName(peerName, "peer"));
        }
        args.add("--json");
        return runJson(args);
    }

    public ObjectNode peerChats(String peerName, String source, String query,
                                boolean includeNative, Integer limit, boolean forceRefresh) throws IOException {
        invalidateCacheIfPeersChanged();
        List<String> args = new ArrayList<>(List.of("peer", "chats"));
        if (peerName != null && !peerName.isBlank()) {
            args.add(validateName(peerName, "peer"));
        }
        if (source != null && !source.isBlank()) {
            args.add("--source");
            args.add(cleanValue(source, "source"));
        }
        if (query != null && !query.isBlank()) {
            args.add("--query");
            args.add(cleanValue(query, "query"));
        }
        if (!includeNative) {
            args.add("--no-native");
        }
        if (limit != null && limit > 0) {
            args.add("--limit");
            args.add(Integer.toString(Math.min(limit, 200)));
        }
        return forceRefresh ? runReadJson(args) : runCachedReadJson(args);
    }

    public ObjectNode peerChatRead(String peerName, String sessionId, String source,
                                   Integer limit, Integer before) throws IOException {
        return peerChatRead(peerName, sessionId, source, limit, before, null);
    }

    public ObjectNode peerChatRead(String peerName, String sessionId, String source,
                                   Integer limit, Integer before, String sinceFingerprint) throws IOException {
        String validPeer = validateName(peerName, "peer");
        String cleanSession = cleanValue(sessionId, "sessionId");
        List<String> args = new ArrayList<>(List.of("peer", "chat-read", validPeer, cleanSession));
        if (source != null && !source.isBlank()) {
            args.add("--source");
            args.add(cleanValue(source, "source"));
        }
        if (limit != null && limit > 0) {
            args.add("--limit");
            args.add(Integer.toString(Math.min(limit, 500)));
        }
        if (before != null && before >= 0) {
            args.add("--before");
            args.add(Integer.toString(before));
        }
        if (sinceFingerprint != null && !sinceFingerprint.isBlank()) {
            args.add("--since-fingerprint");
            args.add(cleanValue(sinceFingerprint, "sinceFingerprint"));
        }
        return runReadJson(args);
    }

    public ObjectNode peerChatResume(String peerName, String sessionId, String source,
                                     String workingDirectory, boolean forceNew) throws IOException {
        String validPeer = validateName(peerName, "peer");
        String cleanSession = cleanValue(sessionId, "sessionId");
        String normalizedProject = normalizeProject(workingDirectory);
        if (normalizedProject == null) {
            throw new IllegalArgumentException("workingDirectory is required to resume a peer chat.");
        }
        List<String> args = new ArrayList<>(List.of("peer", "chat-resume", validPeer, cleanSession,
                "--project", normalizedProject));
        if (source != null && !source.isBlank()) {
            args.add("--source");
            args.add(cleanValue(source, "source"));
        }
        if (forceNew) {
            args.add("--force-new");
        }
        return runJson(args);
    }

    public ObjectNode transferPeerArtifacts(String name, String direction, List<String> artifacts,
                                            String backend, boolean apply) throws IOException {
        String validPeer = validateName(name, "name");
        String dir = direction == null ? "" : direction.trim().toLowerCase(Locale.ROOT);
        if (!"pull".equals(dir) && !"push".equals(dir)) {
            throw new IllegalArgumentException("direction must be 'pull' or 'push'");
        }
        if (artifacts == null || artifacts.isEmpty()) {
            throw new IllegalArgumentException("At least one artifact family is required (e.g. local-runtime, backend-libs, plugins, harness)");
        }
        List<String> cleanArtifacts = new ArrayList<>();
        for (String raw : artifacts) {
            if (raw == null || raw.isBlank()) continue;
            String token = raw.trim().toLowerCase(Locale.ROOT);
            if (!VALID_ARTIFACT_FAMILIES.contains(token)) {
                throw new IllegalArgumentException("Unsupported artifact family: " + raw);
            }
            if (!cleanArtifacts.contains(token)) {
                cleanArtifacts.add(token);
            }
        }
        if (cleanArtifacts.isEmpty()) {
            throw new IllegalArgumentException("At least one artifact family is required.");
        }
        List<String> args = new ArrayList<>(List.of(
                "peer", "sync", validPeer,
                "--artifacts", String.join(",", cleanArtifacts),
                "--artifacts-only",
                "--direction", dir));
        if (backend != null && !backend.isBlank() && !"auto".equalsIgnoreCase(backend.trim())) {
            String trimmedBackend = backend.trim();
            if (trimmedBackend.contains("..") || !trimmedBackend.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,40}")) {
                throw new IllegalArgumentException("Invalid backend: " + backend);
            }
            args.add("--backend");
            args.add(trimmedBackend);
        }
        if (apply) {
            args.add("--apply");
            args.add("--yes");
        }
        return runJson(args, apply ? NO_TIMEOUT_SECONDS : DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode removePeer(String name) throws IOException {
        return runJson(List.of("peer", "remove", validateName(name, "name"), "--yes"));
    }

    public ObjectNode peerListenerStatus() throws IOException {
        ObjectNode out = runCachedReadJson(List.of("peer", "local_status"));
        out.set("availableListenerComponents", MAPPER.valueToTree(AVAILABLE_LISTENER_COMPONENTS));
        String logPath = out.path("logFile").asText("");
        if (!logPath.isBlank()) {
            String tail = readManagedLogTail(Path.of(logPath), 80);
            if (!tail.isEmpty()) {
                out.put("logTail", tail);
            }
        }
        return out;
    }

    public ObjectNode startPeerListener(String bind, Integer port, List<String> components,
                                        List<String> searchComponents, boolean allowSearch,
                                        boolean allowArtifacts, boolean allowDelete,
                                        boolean allowJudge, boolean autoInit) throws IOException {
        return startPeerListener(bind, port, components, searchComponents, allowSearch,
                allowArtifacts, allowDelete, allowJudge, autoInit, true, false);
    }

    public ObjectNode startPeerListener(String bind, Integer port, List<String> components,
                                        List<String> searchComponents, boolean allowSearch,
                                        boolean allowArtifacts, boolean allowDelete,
                                        boolean allowJudge, boolean autoInit, boolean broadcast) throws IOException {
        return startPeerListener(bind, port, components, searchComponents, allowSearch,
                allowArtifacts, allowDelete, allowJudge, autoInit, broadcast, false);
    }

    public ObjectNode startPeerListener(String bind, Integer port, List<String> components,
                                        List<String> searchComponents, boolean allowSearch,
                                        boolean allowArtifacts, boolean allowDelete,
                                        boolean allowJudge, boolean autoInit, boolean broadcast,
                                        boolean allowModels) throws IOException {
        return startPeerListener(bind, port, components, searchComponents, allowSearch,
                allowArtifacts, allowDelete, allowJudge, autoInit, broadcast, allowModels, false, List.of());
    }

    public ObjectNode startPeerListener(String bind, Integer port, List<String> components,
                                        List<String> searchComponents, boolean allowSearch,
                                        boolean allowArtifacts, boolean allowDelete,
                                        boolean allowJudge, boolean autoInit, boolean broadcast,
                                        boolean allowModels, boolean allowProviders,
                                        List<String> exposedProviders) throws IOException {
        String validBind = validateBindHost(bind);
        int validPort = port == null ? 7337 : port;
        if (validPort < 1 || validPort > 65535) {
            throw new IllegalArgumentException("port must be between 1 and 65535");
        }
        List<String> validComponents = validateListenerComponents(components);
        if (validComponents.isEmpty()) {
            validComponents = List.of("skills", "memories", "roles");
        }
        List<String> validSearchOnly = searchComponents == null ? List.of() : validateListenerComponents(searchComponents);

        ObjectNode current = peerListenerStatus();
        if (current.path("listening").asBoolean(false)) {
            throw new IllegalArgumentException("Peer listener is already running on "
                    + current.path("bind").asText("127.0.0.1") + ":" + current.path("port").asInt()
                    + " (PID " + current.path("pid").asLong() + "). Stop it first.");
        }
        if (!current.path("localIdentityInitialized").asBoolean(false)) {
            if (!autoInit) {
                throw new IllegalArgumentException("Local TLS peer identity is not initialized yet.");
            }
            ObjectNode initRes = initPeerIdentity();
            if (!initRes.path("ok").asBoolean(false)) {
                throw new IOException("Failed to initialize local TLS peer identity: " + initRes.path("error").asText("unknown error"));
            }
        }

        List<String> cliArgs = new ArrayList<>(List.of(
                "peer", "listen",
                "--bind", validBind,
                "--port", Integer.toString(validPort),
                "--only", String.join(",", validComponents)));
        if (!validSearchOnly.isEmpty()) {
            cliArgs.add("--search-only");
            cliArgs.add(String.join(",", validSearchOnly));
        }
        if (!allowSearch) cliArgs.add("--no-search");
        if (!broadcast) cliArgs.add("--no-broadcast");
        if (allowArtifacts) cliArgs.add("--allow-artifacts");
        if (allowModels) cliArgs.add("--allow-models");
        if (allowProviders) cliArgs.add("--allow-providers");
        List<String> cleanExposedProviders = exposedProviders == null ? List.of() : exposedProviders.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .distinct()
                .toList();
        if (allowProviders && !cleanExposedProviders.isEmpty()) {
            cliArgs.add("--exposed-providers");
            cliArgs.add(String.join(",", cleanExposedProviders));
        }
        if (allowDelete) cliArgs.add("--allow-delete");
        if (allowJudge) cliArgs.add("--allow-judge");
        cliArgs.add("--yes");

        Path home = effectiveHome();
        Path logFile = home.resolve("logs").resolve("peer-listener.log");
        Path stateFile = home.resolve("peer").resolve("listener.json");
        Files.createDirectories(logFile.getParent());

        userStoppedListener = false;
        shuttingDown = false;
        saveManagedListenerConfig(home, buildManagedListenerConfig(
                validBind, validPort, validComponents, validSearchOnly,
                allowSearch, allowArtifacts, allowModels, allowProviders, cleanExposedProviders,
                allowDelete, allowJudge, broadcast, true));

        Process child = detachedLauncher.start(cliArgs, logFile);
        if (child != null) {
            managedListenerProcess.set(child);
            listenerStartedAtMs = System.currentTimeMillis();
            ensureListenerShutdownHook();
            child.onExit().thenRun(() -> onManagedListenerExited(child));
        }
        long deadline = System.currentTimeMillis() + 8_000L;
        while (System.currentTimeMillis() < deadline) {
            if (child != null && !child.isAlive()) {
                String tail = readManagedLogTail(logFile, 40);
                throw new IOException("Peer listener exited before becoming ready (exit "
                        + child.exitValue() + ")" + (tail.isEmpty() ? "" : ":\n" + tail));
            }
            if (Files.isRegularFile(stateFile)) {
                try {
                    JsonNode node = MAPPER.readTree(stateFile.toFile());
                    long pid = node.path("pid").asLong(-1L);
                    if (pid > 1 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                        break;
                    }
                } catch (IOException ignored) {
                    // File may still be flushing.
                }
            }
            try {
                Thread.sleep(150L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for peer listener startup", e);
            }
        }
        readCache.clear();
        ObjectNode after = peerListenerStatus();
        if (!after.path("listening").asBoolean(false)) {
            String tail = readManagedLogTail(logFile, 40);
            throw new IOException("Peer listener did not report ready within 8s"
                    + (tail.isEmpty() ? "." : ":\n" + tail));
        }
        return after;
    }

    public ObjectNode stopPeerListener() throws IOException {
        userStoppedListener = true;
        markManagedListenerConfigStopped(effectiveHome());
        Process tracked = managedListenerProcess.getAndSet(null);
        ObjectNode stopped = runJson(List.of("peer", "stop", "--yes"));
        if (tracked != null && tracked.isAlive()) {
            terminateProcessTree(tracked);
        }
        ObjectNode status = peerListenerStatus();
        status.put("stopped", stopped.path("stopped").asBoolean(false));
        if (stopped.has("note")) {
            status.put("note", stopped.path("note").asText());
        }
        return status;
    }

    /**
     * Automatically restores the managed peer listener (if it was active before the server shut
     * down) and triggers bilateral peer reconnection when the web server finishes starting.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReadyRestorePeers() {
        if (!autoReconnectOnReady || !enableReadCache || shuttingDown) {
            return;
        }
        try {
            peerWatchdog.execute(this::restoreAndReconnectPeersOnStartup);
        } catch (RuntimeException ignored) {
            // Watchdog already shut down.
        }
    }

    /** Package-private test hook to shorten watchdog backoff in unit tests. */
    void setWatchdogInitialBackoffMs(long backoffMs) {
        this.watchdogInitialBackoffMs = Math.max(25L, backoffMs);
    }

    private void restoreAndReconnectPeersOnStartup() {
        if (shuttingDown || userStoppedListener) return;
        try {
            restoreManagedListenerIfConfigured();
        } catch (Exception ex) {
            log.warn("Auto-restore of peer listener on startup failed (will retry): {}", ex.getMessage());
            scheduleListenerAutoRestart(0);
        }
        if (hasConfiguredPeers(effectiveHome())) {
            scheduleStartupPeerReconnect(0);
        }
    }

    /**
     * Restores the peer listener from {@code peer/listener-config.json} (or a stale crashed
     * {@code peer/listener.json}) if {@code autoStart=true} and no live listener is already running.
     *
     * @return {@code true} if a listener was started by this call.
     */
    boolean restoreManagedListenerIfConfigured() throws IOException {
        if (shuttingDown || userStoppedListener) return false;
        Path home = effectiveHome();
        Optional<ObjectNode> cfgOpt = readSavedListenerConfig(home);
        if (cfgOpt.isEmpty()) return false;
        ObjectNode cfg = cfgOpt.get();
        if (!cfg.path("autoStart").asBoolean(false)) {
            return false;
        }
        ObjectNode current = peerListenerStatus();
        if (current.path("listening").asBoolean(false)) {
            return false;
        }
        startPeerListenerFromConfig(cfg);
        return true;
    }

    private void startPeerListenerFromConfig(ObjectNode cfg) throws IOException {
        String bind = cfg.path("bind").asText("0.0.0.0");
        int port = cfg.path("port").asInt(7337);
        List<String> components = readStringArray(cfg.path("components")).stream()
                .filter(AVAILABLE_LISTENER_COMPONENTS::contains)
                .toList();
        List<String> searchComponents = readStringArray(cfg.path("searchableComponents")).stream()
                .filter(AVAILABLE_LISTENER_COMPONENTS::contains)
                .toList();
        boolean allowSearch = cfg.path("allowSearch").asBoolean(true);
        boolean allowArtifacts = cfg.path("allowArtifacts").asBoolean(false);
        boolean allowDelete = cfg.path("allowDelete").asBoolean(false);
        boolean allowJudge = cfg.path("allowJudge").asBoolean(false);
        boolean broadcast = cfg.path("broadcast").asBoolean(true);
        boolean allowModels = cfg.path("allowModels").asBoolean(false);
        boolean allowProviders = cfg.path("allowProviders").asBoolean(false);
        List<String> exposedProviders = readStringArray(cfg.path("exposedProviders"));
        startPeerListener(bind, port, components, searchComponents, allowSearch,
                allowArtifacts, allowDelete, allowJudge, true, broadcast, allowModels,
                allowProviders, exposedProviders);
    }

    private void onManagedListenerExited(Process exitedChild) {
        if (shuttingDown || userStoppedListener) {
            return;
        }
        if (!managedListenerProcess.compareAndSet(exitedChild, null)) {
            return;
        }
        long uptimeMs = System.currentTimeMillis() - listenerStartedAtMs;
        if (uptimeMs >= 60_000L) {
            consecutiveListenerRestarts.set(0);
        }
        int attempt = consecutiveListenerRestarts.getAndIncrement();
        log.warn("Managed peer listener exited unexpectedly (exit {}); scheduling auto-restart attempt {}",
                safeExitCode(exitedChild), attempt + 1);
        scheduleListenerAutoRestart(attempt);
    }

    private void scheduleListenerAutoRestart(int attempt) {
        if (shuttingDown || userStoppedListener) return;
        if (!listenerRestartScheduled.compareAndSet(false, true)) return;
        long delayMs = Math.min(watchdogInitialBackoffMs << Math.min(Math.max(0, attempt), 4), 30_000L);
        try {
            peerWatchdog.schedule(() -> {
                listenerRestartScheduled.set(false);
                if (shuttingDown || userStoppedListener) return;
                try {
                    if (restoreManagedListenerIfConfigured()) {
                        log.info("Auto-restarted managed peer listener successfully.");
                        if (hasConfiguredPeers(effectiveHome())) {
                            scheduleStartupPeerReconnect(0);
                        }
                    }
                } catch (Exception ex) {
                    log.warn("Managed peer listener auto-restart failed: {}", ex.getMessage());
                    if (!shuttingDown && !userStoppedListener && attempt < 5) {
                        scheduleListenerAutoRestart(attempt + 1);
                    }
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (RuntimeException ignored) {
            listenerRestartScheduled.set(false);
        }
    }

    private void scheduleStartupPeerReconnect(int attempt) {
        if (shuttingDown) return;
        long delayMs = attempt == 0 ? 500L : Math.min(5_000L * attempt, 30_000L);
        try {
            peerWatchdog.schedule(() -> {
                if (shuttingDown) return;
                try {
                    ObjectNode res = reconnectPeers(null);
                    int failed = res.path("failed").asInt(0);
                    if (failed > 0 && attempt < 3 && !shuttingDown) {
                        scheduleStartupPeerReconnect(attempt + 1);
                    }
                } catch (Exception ex) {
                    log.debug("Background peer reconnect attempt {} failed: {}", attempt + 1, ex.getMessage());
                    if (attempt < 3 && !shuttingDown) {
                        scheduleStartupPeerReconnect(attempt + 1);
                    }
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (RuntimeException ignored) {
            // Watchdog already shut down.
        }
    }

    private static boolean hasConfiguredPeers(Path home) {
        Path peersDir = home.resolve("sync").resolve("peers");
        if (!Files.isDirectory(peersDir)) return false;
        try (var stream = Files.list(peersDir)) {
            return stream.anyMatch(p -> p.getFileName().toString().endsWith(".json"));
        } catch (IOException ignored) {
            return false;
        }
    }

    private static Optional<ObjectNode> readSavedListenerConfig(Path home) {
        Path cfgFile = home.resolve("peer").resolve(LISTENER_CONFIG_FILE);
        if (Files.isRegularFile(cfgFile)) {
            try {
                JsonNode node = MAPPER.readTree(cfgFile.toFile());
                if (node instanceof ObjectNode obj) {
                    return Optional.of(obj);
                }
            } catch (IOException ignored) {
                // Fall through to stale listener.json check.
            }
        }
        Path stateFile = home.resolve("peer").resolve("listener.json");
        if (Files.isRegularFile(stateFile)) {
            try {
                JsonNode node = MAPPER.readTree(stateFile.toFile());
                if (node instanceof ObjectNode obj && obj.path("port").asInt(0) > 0) {
                    long pid = obj.path("pid").asLong(-1L);
                    boolean alive = pid > 1 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
                    if (!alive) {
                        ObjectNode migrated = obj.deepCopy();
                        migrated.put("autoStart", true);
                        migrated.put("updatedAt", Instant.now().toString());
                        saveManagedListenerConfig(home, migrated);
                        return Optional.of(migrated);
                    }
                }
            } catch (IOException ignored) {
                // Ignore malformed state file.
            }
        }
        return Optional.empty();
    }

    private static ObjectNode buildManagedListenerConfig(String bind, int port, List<String> components,
                                                         List<String> searchComponents, boolean allowSearch,
                                                         boolean allowArtifacts, boolean allowModels,
                                                         boolean allowProviders, List<String> exposedProviders,
                                                         boolean allowDelete, boolean allowJudge,
                                                         boolean broadcast, boolean autoStart) {
        ObjectNode cfg = MAPPER.createObjectNode();
        cfg.put("autoStart", autoStart);
        cfg.put("bind", bind);
        cfg.put("port", port);
        cfg.set("components", MAPPER.valueToTree(components));
        cfg.set("searchableComponents", MAPPER.valueToTree(searchComponents));
        cfg.put("allowSearch", allowSearch);
        cfg.put("allowArtifacts", allowArtifacts);
        cfg.put("allowModels", allowModels);
        cfg.put("allowProviders", allowProviders);
        if (exposedProviders != null && !exposedProviders.isEmpty()) {
            cfg.set("exposedProviders", MAPPER.valueToTree(exposedProviders));
        }
        cfg.put("allowDelete", allowDelete);
        cfg.put("allowJudge", allowJudge);
        cfg.put("broadcast", broadcast);
        cfg.put("updatedAt", Instant.now().toString());
        return cfg;
    }

    private static void saveManagedListenerConfig(Path home, ObjectNode cfg) {
        if (cfg == null) return;
        Path target = home.resolve("peer").resolve(LISTENER_CONFIG_FILE);
        try {
            Files.createDirectories(target.getParent());
            Path tmp = Files.createTempFile(target.getParent(), "listener-config-", ".tmp");
            try {
                MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), cfg);
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException ignored) {
            // Non-fatal.
        }
    }

    private static void markManagedListenerConfigStopped(Path home) {
        Path target = home.resolve("peer").resolve(LISTENER_CONFIG_FILE);
        if (!Files.isRegularFile(target)) return;
        try {
            JsonNode node = MAPPER.readTree(target.toFile());
            if (node instanceof ObjectNode obj) {
                obj.put("autoStart", false);
                obj.put("updatedAt", Instant.now().toString());
                saveManagedListenerConfig(home, obj);
            }
        } catch (IOException ignored) {
            // Best-effort.
        }
    }

    private static List<String> readStringArray(JsonNode node) {
        if (node == null || !node.isArray()) return List.of();
        List<String> out = new ArrayList<>();
        node.forEach(item -> {
            if (item != null && item.isTextual() && !item.asText().isBlank()) {
                out.add(item.asText().trim());
            }
        });
        return out;
    }

    private static String safeExitCode(Process process) {
        try {
            return Integer.toString(process.exitValue());
        } catch (IllegalThreadStateException e) {
            return "unknown";
        }
    }

    /**
     * Stops any peer listener subprocess spawned by this web harness when the web application
     * shuts down so port 7337/7338 are never left orphaned on restart. Preserves
     * {@code peer/listener-config.json} {@code autoStart=true} so the next server start
     * automatically restores the listener and reconnects to peers.
     */
    @PreDestroy
    public void shutdownManagedListener() {
        shuttingDown = true;
        peerWatchdog.shutdownNow();
        for (LocalModelDownloadJob job : downloadJobs.values()) {
            if (job.isActive()) {
                job.markCancelled();
                Process dlProc = job.process.getAndSet(null);
                if (dlProc != null) {
                    terminateProcessTree(dlProc);
                }
                job.broadcast();
            }
        }
        for (LocalModelStartJob job : startJobs.values()) {
            if (job.isActive()) {
                job.markCancelled();
                Process startProc = job.process.getAndSet(null);
                if (startProc != null) {
                    terminateProcessTree(startProc);
                }
                job.broadcast();
            }
        }
        Process tracked = managedListenerProcess.getAndSet(null);
        if (tracked != null) {
            terminateProcessTree(tracked);
        }
        // Also stop any listener whose recorded parentPid matches this JVM (e.g. if Process handle was lost).
        try {
            Path stateFile = effectiveHome().resolve("peer").resolve("listener.json");
            if (Files.isRegularFile(stateFile)) {
                JsonNode node = MAPPER.readTree(stateFile.toFile());
                long selfPid = ProcessHandle.current().pid();
                long pid = node.path("pid").asLong(-1L);
                long parentPid = node.path("parentPid").asLong(-1L);
                if (parentPid == selfPid && pid > 1 && pid != selfPid) {
                    ProcessHandle.of(pid).ifPresent(HarnessSourcesWebService::terminateHandleTree);
                    Files.deleteIfExists(stateFile);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Best-effort cleanup during shutdown.
        }
        Thread hook = listenerShutdownHook.getAndSet(null);
        if (hook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // Already shutting down.
            }
        }
    }

    private void ensureListenerShutdownHook() {
        if (listenerShutdownHook.get() != null) return;
        Thread hook = new Thread(this::shutdownManagedListener, "kompile-web-peer-listener-shutdown");
        if (listenerShutdownHook.compareAndSet(null, hook)) {
            try {
                Runtime.getRuntime().addShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                listenerShutdownHook.compareAndSet(hook, null);
            }
        }
    }

    private static void terminateProcessTree(Process proc) {
        if (proc == null) return;
        try {
            terminateHandleTree(proc.toHandle());
        } catch (UnsupportedOperationException ignored) {
            proc.destroy();
            try {
                if (!proc.waitFor(600, TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                proc.destroyForcibly();
            }
        }
    }

    private static void terminateHandleTree(ProcessHandle handle) {
        if (handle == null || !handle.isAlive()) return;
        for (ProcessHandle child : handle.descendants().toList()) {
            child.destroy();
        }
        handle.destroy();
        long deadline = System.currentTimeMillis() + 600L;
        while (handle.isAlive() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (handle.isAlive()) {
            for (ProcessHandle child : handle.descendants().toList()) {
                child.destroyForcibly();
            }
            handle.destroyForcibly();
        }
    }

    public ObjectNode listBlobStores() throws IOException {
        Path home = effectiveHome();
        BlobStoreConfig cfg = BlobStoreConfig.load(BlobStoreConfig.configFile(home));
        ObjectNode out = MAPPER.createObjectNode()
                .put("ok", true)
                .put("configFile", BlobStoreConfig.configFile(home).toString())
                .put("count", cfg.stores.size());
        ArrayNode arr = out.putArray("stores");
        cfg.stores.forEach((storeName, entry) -> {
            ObjectNode s = arr.addObject()
                    .put("name", storeName)
                    .put("enabled", entry.enabled)
                    .put("provider", entry.provider == null ? "" : entry.provider)
                    .put("readOnly", entry.readOnly);
            if (entry.endpoint != null && !entry.endpoint.isBlank()) s.put("endpoint", entry.endpoint);
            if (entry.bucket != null && !entry.bucket.isBlank()) s.put("bucket", entry.bucket);
            if (entry.localPath != null && !entry.localPath.isBlank()) s.put("localPath", entry.localPath);
            s.set("scopes", MAPPER.valueToTree(entry.scopes));
        });
        return out;
    }

    public ObjectNode addBlobStore(String name, String provider, String localPath, String endpoint,
                                   String bucket, String region, String prefix, String fingerprint,
                                   String secretFile, boolean useEnvCredentials, boolean readOnly,
                                   boolean autoAttachSource) throws IOException {
        String validName = validateName(name, "name");
        String validProvider = validateToken(provider, "provider");
        if (!Set.of("filesystem", "s3", "kompile-http").contains(validProvider)) {
            throw new IllegalArgumentException("provider must be filesystem, s3, or kompile-http");
        }
        List<String> args = new ArrayList<>(List.of("blob-store", "add", validName, "provider=" + validProvider));
        if ("filesystem".equals(validProvider)) {
            if (localPath == null || localPath.isBlank()) {
                throw new IllegalArgumentException("localPath is required for filesystem blob stores");
            }
            args.add("local_path=" + cleanValue(localPath, "localPath"));
        } else if ("s3".equals(validProvider)) {
            if (bucket == null || bucket.isBlank()) {
                throw new IllegalArgumentException("bucket is required for s3 blob stores");
            }
            args.add("bucket=" + cleanValue(bucket, "bucket"));
            if (endpoint != null && !endpoint.isBlank()) args.add("endpoint=" + cleanValue(endpoint, "endpoint"));
            if (region != null && !region.isBlank()) args.add("region=" + cleanValue(region, "region"));
            if (prefix != null && !prefix.isBlank()) args.add("prefix=" + cleanValue(prefix, "prefix"));
        } else {
            if (endpoint == null || endpoint.isBlank()) {
                throw new IllegalArgumentException("endpoint is required for kompile-http blob stores");
            }
            args.add("endpoint=" + cleanValue(endpoint, "endpoint"));
            if (fingerprint != null && !fingerprint.isBlank()) {
                args.add("fingerprint=" + cleanValue(fingerprint, "fingerprint"));
            }
        }
        if (secretFile != null && !secretFile.isBlank()) {
            args.add("secret_file=" + cleanValue(secretFile, "secretFile"));
        }
        if (useEnvCredentials) {
            args.add("--from-env");
        }
        if (readOnly) {
            args.add("--read-only");
        }
        ObjectNode added = runJson(args);
        if (autoAttachSource && added.path("ok").asBoolean(false)) {
            try {
                ObjectNode attached = addSource("blob-" + validName, "blob-store", validName,
                        readOnly ? "read-only" : "read-write", null, 100, "", true, "Blob store " + validName);
                added.set("attachedSource", attached.path("source"));
            } catch (Exception ex) {
                added.put("attachWarning", ex.getMessage() != null ? ex.getMessage() : ex.toString());
            }
        }
        return added;
    }

    public ObjectNode testBlobStore(String name) throws IOException {
        return runJson(List.of("blob-store", "test", validateName(name, "name")));
    }

    public ObjectNode removeBlobStore(String name) throws IOException {
        return runJson(List.of("blob-store", "remove", validateName(name, "name")));
    }

    private ObjectNode transfer(String dir, String source, List<String> components,
                                List<String> paths, boolean apply) throws IOException {
        List<String> args = new ArrayList<>(List.of("sources", dir, validateName(source, "source"), "--json"));
        if (components != null && !components.isEmpty()) {
            args.add("--components");
            args.add(String.join(",", validateComponents(components)));
        }
        if (paths != null && !paths.isEmpty()) {
            List<String> clean = new ArrayList<>();
            for (String p : paths) {
                if (p != null && !p.isBlank()) clean.add(cleanValue(p, "path"));
            }
            if (!clean.isEmpty()) {
                args.add("--paths");
                args.add(String.join(",", clean));
            }
        }
        if (apply) {
            args.add("--yes");
        }
        return runJson(args);
    }

    private void invalidateCacheIfPeersChanged() {
        if (!enableReadCache) return;
        Path peersDir = effectiveHome().resolve("sync").resolve("peers");
        long sig = 0L;
        if (Files.isDirectory(peersDir)) {
            try {
                sig = Files.getLastModifiedTime(peersDir).toMillis();
                try (var stream = Files.list(peersDir)) {
                    for (Path p : stream.toList()) {
                        sig = 31L * sig + Files.getLastModifiedTime(p).toMillis() + p.getFileName().toString().hashCode();
                    }
                }
            } catch (IOException ignored) {
                return;
            }
        }
        long prev = lastPeersDirSignature;
        if (prev != sig) {
            lastPeersDirSignature = sig;
            if (prev != Long.MIN_VALUE) {
                readCache.clear();
            }
        }
    }

    private ObjectNode runCachedReadJson(List<String> rawArgs) throws IOException {
        List<String> args = scoped(rawArgs);
        if (!enableReadCache) {
            return runJsonInternal(args, DEFAULT_TIMEOUT_SECONDS, true);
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
                // Fall through to execute directly.
            }
        }
        try {
            ObjectNode result = runJsonInternal(args, DEFAULT_TIMEOUT_SECONDS, true);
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

    private ObjectNode runReadJson(List<String> args) throws IOException {
        return runJsonInternal(scoped(args), DEFAULT_TIMEOUT_SECONDS, true);
    }

    private ObjectNode runJson(List<String> args) throws IOException {
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    private ObjectNode runJson(List<String> args, int timeoutSeconds) throws IOException {
        // Any direct non-cached call (add/remove/sync/pull/push/listener control) clears the read cache.
        boolean allowWorker = timeoutSeconds > 0 && timeoutSeconds <= DEFAULT_TIMEOUT_SECONDS;
        ObjectNode out = runJsonInternal(scoped(args), timeoutSeconds, allowWorker);
        readCache.clear();
        return out;
    }

    private ObjectNode runJsonInternal(List<String> args, int timeoutSeconds, boolean allowWorker) throws IOException {
        CommandOutcome outcome = null;
        if (allowWorker && useWarmWorker && authWorker != null
                && args != null && !args.isEmpty()
                && WORKER_ELIGIBLE_ROOTS.contains(args.get(0).trim().toLowerCase(Locale.ROOT))) {
            HarnessAuthWebService.CliWorkerResult warm = authWorker.runCliCommand(args, timeoutSeconds);
            if (warm != null) {
                outcome = new CommandOutcome(warm.exitCode(), warm.stdout(), warm.stderr());
            }
        }
        if (outcome == null) {
            outcome = runner.run(args, timeoutSeconds);
        }
        ObjectNode parsed = extractJsonObject(outcome.stdout());
        if (parsed != null) {
            if (!parsed.has("ok")) {
                parsed.put("ok", outcome.exitCode() == 0);
            }
            return parsed;
        }
        if (outcome.exitCode() != 0) {
            throw new IOException(summarizeCliError(outcome.stderr(), outcome.stdout(), outcome.exitCode()));
        }
        return MAPPER.createObjectNode().put("ok", true).put("output", outcome.stdout());
    }

    /**
     * Extracts the actionable error line from CLI stderr/stdout, stripping routine
     * startup warnings (such as NativeLibraryResolver) and Java stack-trace frames.
     */
    static String summarizeCliError(String stderr, String stdout, int exitCode) {
        String raw = (stderr != null && !stderr.isBlank()) ? stderr
                : (stdout != null && !stdout.isBlank() ? stdout : "");
        if (raw.isBlank()) {
            return "CLI exited with status " + exitCode;
        }
        String firstMeaningful = null;
        for (String line : raw.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (t.startsWith("at ") || t.startsWith("... ")) continue;
            if (t.contains("NativeLibraryResolver")) continue;
            if (t.startsWith("WARNING: KOMPILE_NATIVE_LIB_DIR=")) continue;
            if (t.startsWith("Caused by: ")) {
                int colon = t.indexOf(": ", "Caused by: ".length());
                return colon > 0 ? t.substring(colon + 2).trim() : t.substring("Caused by: ".length()).trim();
            }
            if (t.startsWith("java.io.IOException: ") || t.startsWith("java.lang.IllegalArgumentException: ")) {
                int colon = t.indexOf(": ");
                return t.substring(colon + 2).trim();
            }
            if (firstMeaningful == null) {
                firstMeaningful = t;
            }
        }
        return firstMeaningful != null ? firstMeaningful : raw.trim();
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
            if (timeoutSeconds > 0) {
                if (!proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                    throw new IOException("Kompile CLI timed out after " + timeoutSeconds + "s");
                }
            } else {
                proc.waitFor();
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
        }, "kompile-web-sources-io");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static Process launchStreamingViaResolvedLauncher(List<String> cliArgs) throws IOException {
        List<String> fullCmd = new ArrayList<>(KompileCliHarnessClient.resolveLauncher());
        fullCmd.addAll(cliArgs);
        ProcessBuilder pb = new ProcessBuilder(fullCmd);
        return pb.start();
    }

    private static Process launchDetachedViaResolvedLauncher(List<String> cliArgs, Path logFile) throws IOException {
        List<String> fullCmd = new ArrayList<>(KompileCliHarnessClient.resolveLauncher());
        fullCmd.addAll(cliArgs);
        ProcessBuilder pb = new ProcessBuilder(fullCmd);
        pb.environment().put("KOMPILE_PEER_LISTENER_LOG", logFile.toAbsolutePath().normalize().toString());
        pb.environment().put("KOMPILE_PEER_PARENT_PID", Long.toString(ProcessHandle.current().pid()));
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.to(logFile.toFile()));
        return pb.start();
    }

    private String readManagedLogTail(Path logFile, int maxLines) {
        if (logFile == null) return "";
        try {
            Path normalized = logFile.toAbsolutePath().normalize();
            Path allowedRoot = effectiveHome().resolve("logs").toAbsolutePath().normalize();
            if (!normalized.startsWith(allowedRoot) || !Files.isRegularFile(normalized)) return "";
            List<String> lines = Files.readAllLines(normalized, StandardCharsets.UTF_8);
            int from = Math.max(0, lines.size() - Math.max(1, maxLines));
            String joined = String.join("\n", lines.subList(from, lines.size()));
            return joined.length() > 32_768 ? joined.substring(joined.length() - 32_768) : joined;
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
    }

    private static String validateBindHost(String bind) {
        if (bind == null || bind.isBlank()) return "127.0.0.1";
        String trimmed = bind.trim();
        if (!trimmed.matches("[A-Za-z0-9.:_-]{1,64}")) {
            throw new IllegalArgumentException("Invalid bind host: " + bind);
        }
        return trimmed;
    }

    private static List<String> validateListenerComponents(List<String> components) {
        if (components == null) return List.of();
        List<String> out = new ArrayList<>();
        for (String c : components) {
            if (c == null || c.isBlank()) continue;
            String tok = validateToken(c, "component");
            if (!AVAILABLE_LISTENER_COMPONENTS.contains(tok)) {
                throw new IllegalArgumentException("Component not allowed for web peer listener: " + c);
            }
            if (!out.contains(tok)) out.add(tok);
        }
        return out;
    }

    private Path effectiveHome() {
        return kompileHome != null ? kompileHome : KompileHome.homeDirectory().toPath();
    }

    private static String validateName(String value, String field) {
        if (value == null || !value.trim().matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}")) {
            throw new IllegalArgumentException("Invalid " + field + ": " + value);
        }
        return value.trim();
    }

    private static String validateToken(String value, String field) {
        if (value == null || !value.trim().matches("[a-zA-Z0-9_-]{1,40}")) {
            throw new IllegalArgumentException("Invalid " + field + ": " + value);
        }
        return value.trim();
    }

    private static String validateComponent(String value) {
        String c = validateToken(value, "component");
        if (!AVAILABLE_COMPONENTS.contains(c)) {
            throw new IllegalArgumentException("Unknown component: " + value);
        }
        return c;
    }

    private static List<String> validateComponents(List<String> components) {
        List<String> out = new ArrayList<>();
        for (String c : components) {
            if (c != null && !c.isBlank()) {
                out.add(validateComponent(c));
            }
        }
        return out;
    }

    private static String cleanValue(String value, String field) {
        if (value == null) throw new IllegalArgumentException(field + " is required");
        String trimmed = value.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch < 0x20 || ch == 0x7f) {
                throw new IllegalArgumentException(field + " contains control characters");
            }
        }
        return trimmed;
    }
}

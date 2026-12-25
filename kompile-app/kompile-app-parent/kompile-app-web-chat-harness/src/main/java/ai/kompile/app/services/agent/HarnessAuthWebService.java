/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.app.services.agent;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Spring adapter connecting the web chat harness auth UI to the authoritative
 * {@code kompile auth --web-status|--web-action|--web-login} CLI bridge.
 *
 * <p>No credentials, tokens, or OAuth client logic live here: every read, API-key save,
 * credential switch, logout, and interactive sign-in flow executes in the local Kompile CLI.</p>
 */
@Service
public class HarnessAuthWebService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(HarnessAuthWebService.class);
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
    private static final int MAX_ACTIVE_FLOWS = 8;
    private static final long FLOW_TTL_MS = Duration.ofMinutes(10).toMillis();
    private static final long STATUS_FRESH_TTL_MS = Duration.ofSeconds(60).toMillis();
    private static final long STATUS_STALE_TTL_MS = Duration.ofMinutes(5).toMillis();
    private static final int WORKER_READY_TIMEOUT_SECONDS = 25;
    private static final int MAX_STDOUT_CHARS = 4 * 1024 * 1024;
    private static final int MAX_STDERR_CHARS = 16 * 1024;
    private static final Set<String> ALLOWED_GOOGLE_SCOPES = Set.of(
            "https://www.googleapis.com/auth/drive.readonly",
            "https://www.googleapis.com/auth/gmail.readonly",
            "https://www.googleapis.com/auth/documents.readonly",
            "https://www.googleapis.com/auth/calendar.readonly",
            "email",
            "profile",
            "openid");
    private static final Set<String> ALLOWED_TEST_SOURCES = Set.of(
            "gdrive", "gdocs", "gmail", "google_workspace",
            "notion", "reddit", "onedrive", "jira", "confluence",
            "obsidian", "slack", "slack_history", "discord", "discord_history",
            "email", "imap", "pop3",
            "sap_netweaver", "odata", "dynamics365", "netsuite", "odoo",
            "salesforce", "oracle_fusion", "oracle_ebs", "jd_edwards",
            "infor_mongoose", "acumatica");

    private record CachedStatus(ObjectNode payload, long fetchedAtMs) {
    }

    /**
     * Typed {@link IOException} thrown when auth status loading fails or times out, carrying
     * a structured diagnostic snapshot (current phase, OS, launcher command, subprocess PID/state,
     * and captured stderr/stdout tails) so the web harness UI and logs expose the exact cause.
     */
    public static final class StatusUnavailableException extends IOException {
        private final ObjectNode diagnostics;

        public StatusUnavailableException(String message, ObjectNode diagnostics) {
            super(message);
            this.diagnostics = diagnostics;
        }

        public StatusUnavailableException(String message, Throwable cause, ObjectNode diagnostics) {
            super(message, cause);
            this.diagnostics = diagnostics;
        }

        public ObjectNode diagnostics() {
            return diagnostics;
        }
    }

    @FunctionalInterface
    interface Launcher {
        List<String> resolve() throws IOException;
    }

    @FunctionalInterface
    interface Starter {
        Process start(List<String> command) throws IOException;
    }

    @FunctionalInterface
    interface EnvStarter {
        Process start(List<String> command, Map<String, String> extraEnv) throws IOException;
    }

    private final Launcher launcher;
    private final EnvStarter starter;
    private final boolean usePersistentWorker;
    private final boolean enableStatusCache;
    private final Map<String, LoginFlow> flows = new ConcurrentHashMap<>();
    private final Object statusCacheLock = new Object();
    private volatile CachedStatus cachedStatus;
    private volatile CompletableFuture<ObjectNode> inFlightStatus;
    private long statusInvalidatedAtMs;
    private long inFlightStartedAtMs;
    private final WorkerSlot authWorkerSlot = new WorkerSlot();
    private final WorkerSlot cliWorkerSlot = new WorkerSlot();
    private volatile StatusAttemptTrace lastStatusTrace;
    private volatile int statusWaitSeconds = 50;
    private volatile int workerStatusTimeoutSeconds = 30;
    private volatile int fallbackStatusTimeoutSeconds = 20;
    private volatile boolean workerUnsupported;
    private volatile boolean cliOpUnsupported;
    private volatile boolean closed;

    /** Result returned by the warm persistent CLI worker for an allowlisted subcommand. */
    public record CliWorkerResult(int exitCode, String stdout, String stderr) { }
    private final AtomicInteger workerSeq = new AtomicInteger();
    private final ExecutorService background = createStatusExecutor();
    private final ExecutorService workerReaderPool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "kompile-web-auth-worker-io");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService reaper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "kompile-web-auth-reaper");
        t.setDaemon(true);
        return t;
    });

    private static ExecutorService createStatusExecutor() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                2, 2, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "kompile-web-auth-warm");
            t.setDaemon(true);
            return t;
        });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    /** Package-private test seam for bounding status wait timeouts without multi-minute sleeps. */
    void setStatusTimeoutsForTest(int statusWaitSeconds, int workerStatusTimeoutSeconds, int fallbackStatusTimeoutSeconds) {
        this.statusWaitSeconds = Math.max(1, statusWaitSeconds);
        this.workerStatusTimeoutSeconds = Math.max(1, workerStatusTimeoutSeconds);
        this.fallbackStatusTimeoutSeconds = Math.max(1, fallbackStatusTimeoutSeconds);
    }

    @Autowired
    public HarnessAuthWebService() {
        this(KompileCliHarnessClient::resolveLauncher, (command, extraEnv) -> {
            ProcessBuilder pb = new ProcessBuilder(command);
            if (extraEnv != null && !extraEnv.isEmpty()) {
                pb.environment().putAll(extraEnv);
            }
            return pb.start();
        }, true, true);
    }

    HarnessAuthWebService(Launcher launcher, Starter starter) {
        this(launcher, (command, ignoredEnv) -> starter.start(command), false, false);
    }

    HarnessAuthWebService(Launcher launcher, Starter starter, boolean usePersistentWorker, boolean enableStatusCache) {
        this(launcher, (command, ignoredEnv) -> starter.start(command), usePersistentWorker, enableStatusCache);
    }

    HarnessAuthWebService(Launcher launcher, EnvStarter starter, boolean usePersistentWorker, boolean enableStatusCache) {
        this.launcher = launcher;
        this.starter = starter;
        this.usePersistentWorker = usePersistentWorker;
        this.enableStatusCache = enableStatusCache;
        reaper.scheduleWithFixedDelay(this::reapExpiredFlows, 1, 1, TimeUnit.MINUTES);
    }

    /**
     * Pre-warm the persistent auth CLI worker and populate the initial status cache on startup
     * so opening the Sign-In / Accounts modal is instant rather than paying a cold JVM boot.
     */
    @PostConstruct
    void prewarmOnStartup() {
        if (closed || (!usePersistentWorker && !enableStatusCache)) {
            return;
        }
        if ("false".equalsIgnoreCase(System.getProperty("kompile.web.auth.prewarm"))) {
            return;
        }
        if (enableStatusCache) {
            // Trigger the background refresh directly without calling status(true) inside `background`
            // (blocking on the same executor that runs the refresh deadlocks startup for 50s).
            triggerBackgroundStatusRefresh();
        } else {
            background.submit(() -> {
                if (closed) {
                    return;
                }
                try {
                    fetchStatusNow();
                } catch (Throwable ignored) {
                    // Best-effort warm-up; live requests will retry cleanly.
                }
            });
        }
    }

    public ObjectNode status() throws IOException {
        return status(false);
    }

    /**
     * Non-blocking snapshot of the current or most recent auth status probe (launcher command,
     * current phase, elapsed time, OS, worker/fallback PID/state, stderr/stdout tails, and timeline).
     * Never spawns subprocesses or acquires worker locks, so it answers immediately even while
     * {@link #status(boolean)} is hung or timing out.
     */
    public ObjectNode statusDiagnostics() {
        CompletableFuture<ObjectNode> inFlight = inFlightStatus;
        boolean running = inFlight != null && !inFlight.isDone();
        boolean hasCache = cachedStatus != null;
        boolean workerAlive = authWorkerSlot.isAliveSnapshot();
        StatusAttemptTrace trace = lastStatusTrace;
        if (trace == null) {
            ObjectNode idle = MAPPER.createObjectNode();
            idle.put("phase", hasCache ? "cached" : "idle");
            idle.put("elapsedMs", 0L);
            idle.put("phaseElapsedMs", 0L);
            idle.put("os", System.getProperty("os.name", "unknown"));
            idle.put("arch", System.getProperty("os.arch", "unknown"));
            idle.put("inFlight", running);
            idle.put("hasCachedStatus", hasCache);
            idle.put("workerAlive", workerAlive);
            idle.put("workerUnsupported", workerUnsupported);
            idle.putArray("events");
            return idle;
        }
        return trace.snapshot(running, hasCache, workerAlive, workerUnsupported);
    }

    public ObjectNode status(boolean forceRefresh) throws IOException {
        if (!enableStatusCache) {
            StatusAttemptTrace trace = new StatusAttemptTrace();
            lastStatusTrace = trace;
            try {
                ObjectNode res = fetchStatusNow(trace);
                trace.markDone();
                return res;
            } catch (IOException failure) {
                trace.markFailed(failure.getMessage());
                ObjectNode diag = trace.snapshot(false, false, authWorkerSlot.isAliveSnapshot(), workerUnsupported);
                log.warn("Auth status failed: {} | diagnostics={}", failure.getMessage(), diag);
                if (failure instanceof StatusUnavailableException existing) {
                    throw existing;
                }
                throw new StatusUnavailableException(failure.getMessage(), failure, diag);
            }
        }
        long now = System.currentTimeMillis();
        CachedStatus snap = cachedStatus;
        if (!forceRefresh && snap != null) {
            long age = now - snap.fetchedAtMs();
            if (age <= STATUS_FRESH_TTL_MS) {
                return snap.payload().deepCopy();
            }
            if (age <= STATUS_STALE_TTL_MS) {
                triggerBackgroundStatusRefresh();
                return snap.payload().deepCopy();
            }
        }
        CompletableFuture<ObjectNode> future = getOrStartStatusRefresh(forceRefresh);
        try {
            ObjectNode fresh = future.get(statusWaitSeconds, TimeUnit.SECONDS);
            return fresh.deepCopy();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            ObjectNode diag = statusDiagnostics();
            throw new StatusUnavailableException("Interrupted waiting for Kompile CLI auth status", interrupted, diag);
        } catch (TimeoutException timeout) {
            clearInFlightIfSame(future);
            StatusAttemptTrace trace = lastStatusTrace;
            ObjectNode diag = statusDiagnostics();
            String msg = trace != null
                    ? trace.summarizeTimeout(statusWaitSeconds)
                    : "Kompile CLI auth status timed out after " + statusWaitSeconds + "s";
            diag.put("error", msg);
            log.warn("Auth status timed out: {} | diagnostics={}", msg, diag);
            throw new StatusUnavailableException(msg, diag);
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof StatusUnavailableException unavailable) {
                throw unavailable;
            }
            if (cause instanceof IOException io) {
                ObjectNode diag = statusDiagnostics();
                diag.put("error", io.getMessage() != null ? io.getMessage() : "IOException");
                log.warn("Auth status failed: {} | diagnostics={}", io.getMessage(), diag);
                throw new StatusUnavailableException(io.getMessage(), io, diag);
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            String msg = "Kompile CLI auth status failed: " + (cause != null ? cause.getMessage() : failed.getMessage());
            ObjectNode diag = statusDiagnostics();
            diag.put("error", msg);
            log.warn("{} | diagnostics={}", msg, diag);
            throw new StatusUnavailableException(msg, cause, diag);
        }
    }

    private void clearInFlightIfSame(CompletableFuture<ObjectNode> future) {
        synchronized (statusCacheLock) {
            if (inFlightStatus == future) {
                inFlightStatus = null;
            }
        }
    }

    private void triggerBackgroundStatusRefresh() {
        if (closed || !enableStatusCache) {
            return;
        }
        getOrStartStatusRefresh(false);
    }

    private CompletableFuture<ObjectNode> getOrStartStatusRefresh(boolean forceRefresh) {
        synchronized (statusCacheLock) {
            // Coalesce onto an already in-flight refresh unless it predates a mutation invalidation.
            // Prevents the double full-probe storm when an action invalidates cache right before
            // the UI requests GET /status?refresh=true.
            if (inFlightStatus != null && !inFlightStatus.isDone()
                    && (!forceRefresh || inFlightStartedAtMs >= statusInvalidatedAtMs)) {
                return inFlightStatus;
            }
            CompletableFuture<ObjectNode> future = new CompletableFuture<>();
            StatusAttemptTrace trace = new StatusAttemptTrace();
            lastStatusTrace = trace;
            inFlightStatus = future;
            inFlightStartedAtMs = System.currentTimeMillis();
            background.submit(() -> {
                try {
                    ObjectNode result = fetchStatusNow(trace);
                    if (result != null && result.path("ok").asBoolean(false)) {
                        cachedStatus = new CachedStatus(result.deepCopy(), System.currentTimeMillis());
                        trace.markDone();
                    } else {
                        String err = result == null ? "null status payload" : result.path("error").asText("status returned ok=false");
                        trace.markFailed(err);
                    }
                    future.complete(result);
                } catch (Throwable failure) {
                    trace.markFailed(failure.getMessage() != null ? failure.getMessage() : failure.getClass().getSimpleName());
                    future.completeExceptionally(failure);
                } finally {
                    clearInFlightIfSame(future);
                }
            });
            return future;
        }
    }

    private void invalidateStatusCache(boolean warmAgain) {
        synchronized (statusCacheLock) {
            cachedStatus = null;
            inFlightStatus = null;
            statusInvalidatedAtMs = System.currentTimeMillis();
        }
        if (warmAgain && enableStatusCache && !closed) {
            triggerBackgroundStatusRefresh();
        }
    }

    private ObjectNode fetchStatusNow() throws IOException {
        return fetchStatusNow(null);
    }

    private ObjectNode fetchStatusNow(StatusAttemptTrace trace) throws IOException {
        if (usePersistentWorker && !workerUnsupported) {
            ObjectNode fromWorker = runViaWorker(authWorkerSlot, "status", null, workerStatusTimeoutSeconds, trace);
            if (fromWorker != null) {
                return fromWorker;
            }
        } else if (trace != null) {
            trace.event(usePersistentWorker
                    ? "skipping persistent worker (marked unsupported); using one-shot --web-status"
                    : "persistent worker disabled; using one-shot --web-status");
        }
        return runSingleJson(List.of("auth", "--web-status"), null, fallbackStatusTimeoutSeconds, trace);
    }

    /**
     * Execute an allowlisted CLI subcommand ({@code processes}, {@code sources}, {@code explain})
     * via a dedicated warm persistent CLI worker JVM (separate from the auth worker so background
     * workspace/source/process polling never blocks Provider Accounts & Sign-In). Returns {@code null}
     * when the worker is unavailable or an older CLI does not support the {@code cli} op, so callers
     * fall back cleanly to one-shot subprocess execution.
     */
    public CliWorkerResult runCliCommand(List<String> args, int timeoutSeconds) {
        if (args == null || args.isEmpty() || !usePersistentWorker || workerUnsupported || cliOpUnsupported || closed) {
            return null;
        }
        ObjectNode req = MAPPER.createObjectNode();
        ArrayNode arr = req.putArray("args");
        for (String arg : args) {
            arr.add(arg);
        }
        ObjectNode resp = runViaWorker(cliWorkerSlot, "cli", req, timeoutSeconds, null);
        if (resp == null) {
            return null;
        }
        String err = resp.path("error").asText("");
        if (!resp.has("exitCode") && (err.contains("Unsupported worker op") || err.contains("Unknown worker op"))) {
            cliOpUnsupported = true;
            return null;
        }
        if (!resp.has("exitCode")) {
            return null;
        }
        return new CliWorkerResult(
                resp.path("exitCode").asInt(1),
                resp.path("stdout").asText(""),
                resp.path("stderr").asText(""));
    }

    private ObjectNode runActionJson(ObjectNode req, int timeoutSeconds, boolean allowWorker) throws IOException {
        ObjectNode out = null;
        if (allowWorker && usePersistentWorker && !workerUnsupported) {
            out = runViaWorker(authWorkerSlot, "action", req, timeoutSeconds, null);
        }
        if (out == null) {
            out = runSingleJson(List.of("auth", "--web-action"), req, timeoutSeconds, null);
        }
        // Clear stale cache without eagerly starting a competing background probe that races
        // with the UI's immediate GET /status?refresh=true follow-up.
        invalidateStatusCache(false);
        return out;
    }

    public ObjectNode saveApiKey(String provider, String credentialName, String apiKey, boolean activate) throws IOException {
        validateProvider(provider);
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("API key is required");
        }
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "api-key");
        req.put("provider", provider.trim());
        if (credentialName != null && !credentialName.isBlank()) {
            validateToken(credentialName, "credentialName");
            req.put("credentialName", credentialName.trim());
        }
        req.put("apiKey", apiKey);
        req.put("activate", activate);
        return runActionJson(req, 20, true);
    }

    public ObjectNode switchCredential(String provider, String credentialName) throws IOException {
        validateProvider(provider);
        validateToken(credentialName, "credentialName");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "switch");
        req.put("provider", provider.trim());
        req.put("credentialName", credentialName.trim());
        return runActionJson(req, 20, true);
    }

    public ObjectNode logout(String provider, String credentialName) throws IOException {
        validateProvider(provider);
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "logout");
        req.put("provider", provider.trim());
        if (credentialName != null && !credentialName.isBlank()) {
            validateToken(credentialName, "credentialName");
            req.put("credentialName", credentialName.trim());
        }
        return runActionJson(req, 20, true);
    }

    public ObjectNode saveClientRegistration(
            String provider,
            String clientId,
            String clientSecret,
            String tenantId) throws IOException {
        validateProvider(provider);
        boolean hasId = clientId != null && !clientId.isBlank();
        boolean hasSecret = clientSecret != null && !clientSecret.isBlank();
        if (!hasId && !hasSecret) {
            throw new IllegalArgumentException("At least one of clientId or clientSecret is required");
        }
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "client-set");
        req.put("provider", provider.trim());
        if (hasId) req.put("clientId", clientId.trim());
        if (hasSecret) req.put("clientSecret", clientSecret.trim());
        if (tenantId != null && !tenantId.isBlank()) req.put("tenantId", tenantId.trim());
        return runActionJson(req, 20, true);
    }

    public ObjectNode removeClientRegistration(String provider) throws IOException {
        validateProvider(provider);
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "client-remove");
        req.put("provider", provider.trim());
        return runActionJson(req, 20, true);
    }

    public ObjectNode saveErpConnection(
            String sourceType,
            String name,
            String serviceRoot,
            String tenant,
            String username,
            String secret,
            Long expiresAt) throws IOException {
        validateToken(sourceType, "sourceType");
        validateToken(name, "name");
        if (serviceRoot == null || serviceRoot.isBlank()) {
            throw new IllegalArgumentException("ERP serviceRoot is required");
        }
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("ERP secret is required");
        }
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "erp-save");
        req.put("sourceType", sourceType.trim());
        req.put("name", name.trim());
        req.put("serviceRoot", serviceRoot.trim());
        if (tenant != null && !tenant.isBlank()) req.put("tenant", tenant.trim());
        if (username != null && !username.isBlank()) req.put("username", username.trim());
        req.put("secret", secret);
        if (expiresAt != null && expiresAt > 0) req.put("expiresAt", expiresAt);
        return runActionJson(req, 20, true);
    }

    public ObjectNode removeErpConnection(String sourceType, String name) throws IOException {
        validateToken(sourceType, "sourceType");
        validateToken(name, "name");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "erp-remove");
        req.put("sourceType", sourceType.trim());
        req.put("name", name.trim());
        return runActionJson(req, 20, true);
    }

    public ObjectNode saveObsidianVault(
            String name,
            String vaultPath,
            String restApiUrl,
            String restApiToken,
            Boolean enabled,
            Boolean autoWatch,
            Integer syncIntervalMinutes) throws IOException {
        validateToken(name, "name");
        boolean hasPath = vaultPath != null && !vaultPath.isBlank();
        boolean hasUrl = restApiUrl != null && !restApiUrl.isBlank();
        if (!hasPath && !hasUrl) {
            throw new IllegalArgumentException("Obsidian vault requires vaultPath or restApiUrl");
        }
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "obsidian-save");
        req.put("name", name.trim());
        if (hasPath) req.put("vaultPath", vaultPath.trim());
        if (hasUrl) req.put("restApiUrl", restApiUrl.trim());
        if (restApiToken != null && !restApiToken.isBlank()) req.put("restApiToken", restApiToken.trim());
        if (enabled != null) req.put("enabled", enabled);
        if (autoWatch != null) req.put("autoWatch", autoWatch);
        if (syncIntervalMinutes != null) req.put("syncIntervalMinutes", syncIntervalMinutes);
        return runActionJson(req, 20, true);
    }

    public ObjectNode removeObsidianVault(String name) throws IOException {
        validateToken(name, "name");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "obsidian-remove");
        req.put("name", name.trim());
        return runActionJson(req, 20, true);
    }

    public ObjectNode installHarness(String harness, boolean force) throws IOException {
        validateToken(harness, "harness");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "harness-install");
        req.put("harness", harness.trim());
        req.put("force", force);
        // Long-running vendor installers run out-of-band so they never block the warm auth worker.
        return runActionJson(req, 300, false);
    }

    public ObjectNode updateHarness(String harness) throws IOException {
        validateToken(harness, "harness");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "harness-update");
        req.put("harness", harness.trim());
        return runActionJson(req, 300, false);
    }

    public ObjectNode uninstallHarness(String harness) throws IOException {
        validateToken(harness, "harness");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "harness-uninstall");
        req.put("harness", harness.trim());
        return runActionJson(req, 30, true);
    }

    public ObjectNode saveVendorPaths(String vendor, String dataDir, String binaryPath, boolean reset) throws IOException {
        validateToken(vendor, "vendor");
        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "vendor-paths-save");
        req.put("vendor", vendor.trim());
        req.put("reset", reset);
        if (dataDir != null) {
            req.put("dataDir", dataDir);
        }
        if (binaryPath != null) {
            req.put("binaryPath", binaryPath);
        }
        return runActionJson(req, 20, true);
    }

    public ObjectNode startLogin(
            String provider,
            String method,
            String credentialName,
            Boolean manual,
            String enterpriseDomain,
            String gateway) throws IOException {
        return startLogin(provider, method, credentialName, manual, enterpriseDomain, gateway, null);
    }

    public ObjectNode startLogin(
            String provider,
            String method,
            String credentialName,
            Boolean manual,
            String enterpriseDomain,
            String gateway,
            String scopes) throws IOException {
        validateProvider(provider);
        reapExpiredFlows();
        long running = flows.values().stream().filter(f -> !f.isDone()).count();
        if (running >= MAX_ACTIVE_FLOWS) {
            throw new IllegalStateException("Too many active sign-in flows; cancel an existing flow first");
        }

        Map<String, String> extraEnv = Map.of();
        if ("google".equalsIgnoreCase(provider.trim()) && scopes != null && !scopes.isBlank()) {
            extraEnv = Map.of("KOMPILE_GOOGLE_SCOPES", sanitizeGoogleScopes(scopes));
        }

        ObjectNode startPayload = MAPPER.createObjectNode();
        startPayload.put("provider", provider.trim());
        if (method != null && !method.isBlank()) startPayload.put("method", method.trim());
        if (credentialName != null && !credentialName.isBlank()) {
            validateToken(credentialName, "credentialName");
            startPayload.put("credentialName", credentialName.trim());
        }
        startPayload.put("manual", manual == null || manual);
        if (enterpriseDomain != null && !enterpriseDomain.isBlank()) {
            startPayload.put("enterpriseDomain", enterpriseDomain.trim());
        }
        if (gateway != null && !gateway.isBlank()) {
            startPayload.put("gateway", gateway.trim());
        }

        List<String> cmd = new ArrayList<>(launcher.resolve());
        cmd.add("auth");
        cmd.add("--web-login");
        Process process = starter.start(List.copyOf(cmd), extraEnv);
        LoginFlow flow = new LoginFlow(UUID.randomUUID().toString(), provider.trim(), process);
        flows.put(flow.flowId, flow);
        flow.startReaders();
        flow.sendFrame(startPayload);
        flow.awaitActionable(4_000L);
        return flow.snapshot();
    }

    /**
     * Runs a bounded zero-persistence dry-run read against a read-only integration using the
     * locally stored credentials in {@code CredentialStore} so the user can verify connectivity
     * and preview items directly from the Integrations manager UI.
     */
    public ObjectNode testIntegration(String sourceType, String locator, Integer maxDocuments) throws IOException {
        if (sourceType == null || sourceType.isBlank()) {
            throw new IllegalArgumentException("sourceType is required");
        }
        String normalizedType = sourceType.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_TEST_SOURCES.contains(normalizedType)) {
            throw new IllegalArgumentException("Unsupported read-only sourceType: " + sourceType);
        }
        int cap = maxDocuments == null ? 3 : Math.max(1, Math.min(10, maxDocuments));
        String trimmedLocator = locator == null ? "" : locator.trim();
        if (trimmedLocator.length() > 2048 || trimmedLocator.indexOf('\n') >= 0 || trimmedLocator.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("Invalid locator");
        }

        List<String> cmd = new ArrayList<>(launcher.resolve());
        cmd.add("auth");
        cmd.add("source");
        cmd.add("ingest");
        cmd.add(normalizedType);
        cmd.add("--local");
        cmd.add("--dry-run");
        cmd.add("--max-documents");
        cmd.add(Integer.toString(cap));
        if (!trimmedLocator.isEmpty()) {
            cmd.add("--path");
            cmd.add(trimmedLocator);
        }
        if ("reddit".equals(normalizedType)) {
            cmd.add("--set");
            cmd.add("postLimit=" + cap);
            cmd.add("--set");
            cmd.add("commentLimit=2");
        } else if ("gdrive".equals(normalizedType)) {
            cmd.add("--set");
            cmd.add("maxFiles=" + cap);
        } else if ("notion".equals(normalizedType)) {
            cmd.add("--set");
            cmd.add("maxPages=" + cap);
        }

        Process process = starter.start(List.copyOf(cmd), Map.of());
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        Thread outThread = drain(process.getInputStream(), stdout, MAX_STDOUT_CHARS, "kompile-web-auth-test-out");
        Thread errThread = drain(process.getErrorStream(), stderr, MAX_STDERR_CHARS, "kompile-web-auth-test-err");
        try {
            try { process.getOutputStream().close(); } catch (IOException ignored) { }
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                terminate(process);
                ObjectNode timeout = MAPPER.createObjectNode();
                timeout.put("ok", false);
                timeout.put("sourceType", normalizedType);
                timeout.put("locator", trimmedLocator);
                timeout.put("exitCode", -1);
                timeout.put("error", "Test read timed out after 60s");
                return timeout;
            }
            outThread.join(2000L);
            errThread.join(2000L);
            int exitCode = process.exitValue();
            String outText = stdout.toString().trim();
            String errText = stderr.toString().trim();
            ObjectNode result = MAPPER.createObjectNode();
            result.put("ok", exitCode == 0);
            result.put("sourceType", normalizedType);
            result.put("locator", trimmedLocator);
            result.put("exitCode", exitCode);
            result.put("output", outText);
            if (!errText.isEmpty()) {
                result.put("stderr", errText);
            }
            if (exitCode == 0) {
                result.put("summary", firstNonBlankLine(outText, "Dry-run read succeeded for " + normalizedType));
            } else {
                result.put("error", firstNonBlankLine(errText,
                        firstNonBlankLine(outText, "Test read failed (exit " + exitCode + ")")));
            }
            return result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            terminate(process);
            throw new IOException("Interrupted waiting for integration test read", interrupted);
        }
    }

    private static String sanitizeGoogleScopes(String rawScopes) {
        Set<String> selected = new LinkedHashSet<>();
        for (String token : rawScopes.trim().split("\\s+")) {
            if (token.isBlank()) continue;
            if (!ALLOWED_GOOGLE_SCOPES.contains(token)) {
                throw new IllegalArgumentException("Unsupported Google OAuth scope: " + token);
            }
            selected.add(token);
        }
        if (selected.isEmpty()) {
            throw new IllegalArgumentException("At least one Google OAuth scope must be selected");
        }
        selected.add("email");
        selected.add("profile");
        return String.join(" ", selected);
    }

    private static String firstNonBlankLine(String text, String fallback) {
        if (text == null || text.isBlank()) return fallback;
        for (String line : text.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) return trimmed;
        }
        return fallback;
    }

    public ObjectNode pollLogin(String flowId) {
        ObjectNode snap = requireFlow(flowId).snapshot();
        if (snap.path("done").asBoolean(false) && snap.path("ok").asBoolean(false)) {
            invalidateStatusCache(false);
        }
        return snap;
    }

    public ObjectNode replyLogin(String flowId, String promptId, String value) throws IOException {
        LoginFlow flow = requireFlow(flowId);
        if (flow.isDone()) {
            return flow.snapshot();
        }
        ObjectNode reply = MAPPER.createObjectNode();
        reply.put("type", "reply");
        if (promptId != null && !promptId.isBlank()) reply.put("promptId", promptId.trim());
        reply.put("value", value == null ? "" : value);
        flow.clearPromptAndSend(reply);
        flow.awaitProgress(6_000L);
        ObjectNode snap = flow.snapshot();
        if (snap.path("done").asBoolean(false) && snap.path("ok").asBoolean(false)) {
            invalidateStatusCache(true);
        }
        return snap;
    }

    public ObjectNode cancelLogin(String flowId) {
        LoginFlow flow = requireFlow(flowId);
        flow.cancel();
        return flow.snapshot();
    }

    private LoginFlow requireFlow(String flowId) {
        LoginFlow flow = flowId == null ? null : flows.get(flowId);
        if (flow == null) {
            throw new NoSuchElementException("Unknown sign-in flow: " + flowId);
        }
        return flow;
    }

    private ObjectNode runSingleJson(
            List<String> args,
            ObjectNode stdinPayload,
            int timeoutSeconds,
            StatusAttemptTrace trace) throws IOException {
        if (trace != null) {
            trace.setPhase("oneshot-resolving-launcher");
        }
        List<String> baseCmd = launcher.resolve();
        List<String> cmd = new ArrayList<>(baseCmd);
        cmd.addAll(args);
        if (trace != null) {
            trace.setLauncher(baseCmd);
            trace.setPhase("oneshot-fallback-spawning");
        }
        Process process = starter.start(List.copyOf(cmd), Map.of());
        StringBuffer stdout = new StringBuffer();
        StringBuffer stderr = new StringBuffer();
        if (trace != null) {
            trace.attachFallback(process, stdout, stderr);
            trace.setPhase("oneshot-fallback-waiting");
        }
        Thread outThread = drain(process.getInputStream(), stdout, MAX_STDOUT_CHARS, "kompile-web-auth-out");
        Thread errThread = drain(process.getErrorStream(), stderr, MAX_STDERR_CHARS, "kompile-web-auth-err");
        try {
            if (stdinPayload != null) {
                try (OutputStream os = process.getOutputStream()) {
                    os.write(MAPPER.writeValueAsBytes(stdinPayload));
                    os.write('\n');
                    os.flush();
                }
            } else {
                try { process.getOutputStream().close(); } catch (IOException ignored) { }
            }
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                String errTail = tailText(stderr.toString(), 600);
                String outTail = tailText(stdout.toString(), 400);
                terminate(process);
                String detail = "Kompile CLI auth command timed out after " + timeoutSeconds + "s"
                        + " (os=" + System.getProperty("os.name", "unknown")
                        + ", cmd=" + String.join(" ", cmd)
                        + (!errTail.isEmpty() ? ", stderr=" + singleLinePreview(errTail, 240) : "")
                        + (errTail.isEmpty() && !outTail.isEmpty() ? ", stdout=" + singleLinePreview(outTail, 200) : "")
                        + ")";
                if (trace != null) {
                    trace.setFallbackNote("timed out after " + timeoutSeconds + "s");
                    trace.event("one-shot fallback timed out after " + timeoutSeconds + "s");
                }
                log.warn("{}", detail);
                throw new IOException(detail);
            }
            outThread.join(2000L);
            errThread.join(2000L);
            ObjectNode parsed = extractJsonObject(stdout.toString());
            if (parsed != null) {
                if (trace != null) {
                    trace.setFallbackNote("exit " + process.exitValue() + " (ok)");
                    trace.event("one-shot fallback succeeded (exit " + process.exitValue() + ")");
                }
                return parsed;
            }
            String errText = stderr.toString().trim();
            if (errText.isEmpty()) errText = stdout.toString().trim();
            int exit = process.exitValue();
            if (trace != null) {
                trace.setFallbackNote("invalid response (exit " + exit + ")");
                trace.event("one-shot fallback returned invalid response (exit " + exit + ")");
            }
            throw new IOException("Kompile CLI auth returned invalid response (exit " + exit
                    + ", cmd=" + String.join(" ", cmd) + ")"
                    + (errText.isEmpty() ? "" : ": " + singleLinePreview(errText, 400)));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            terminate(process);
            throw new IOException("Interrupted waiting for Kompile CLI auth", interrupted);
        }
    }

    private void reapExpiredFlows() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, LoginFlow> entry : flows.entrySet()) {
            LoginFlow flow = entry.getValue();
            if (now - flow.lastTouchedMs > FLOW_TTL_MS) {
                flows.remove(entry.getKey(), flow);
                flow.cancel();
            }
        }
    }

    private static final class WorkerTimeoutException extends IOException {
        WorkerTimeoutException(String message, Throwable cause) {
            super(message, cause);
        }

        WorkerTimeoutException(String message) {
            super(message);
        }
    }

    private final class WorkerSlot {
        private final Object lock = new Object();
        private volatile AuthWorker worker;

        boolean isAliveSnapshot() {
            AuthWorker current = worker;
            return current != null && current.isAlive();
        }

        AuthWorker ensureLocked(StatusAttemptTrace trace) {
            if (worker != null && worker.isAlive()) {
                if (trace != null) {
                    trace.attachWorker(worker);
                    trace.event("reusing live persistent worker (pid=" + safePid(worker.process) + ")");
                }
                return worker;
            }
            closeLocked();
            try {
                if (trace != null) {
                    trace.setPhase("resolving-launcher");
                }
                List<String> baseCmd = launcher.resolve();
                List<String> cmd = new ArrayList<>(baseCmd);
                cmd.add("auth");
                cmd.add("--web-worker");
                if (trace != null) {
                    trace.setLauncher(baseCmd);
                    trace.setPhase("worker-spawning");
                }
                Process proc = starter.start(List.copyOf(cmd), Map.of());
                AuthWorker candidate = new AuthWorker(proc);
                if (trace != null) {
                    trace.attachWorker(candidate);
                    trace.setPhase("worker-await-ready");
                }
                if (!candidate.awaitReady(WORKER_READY_TIMEOUT_SECONDS)) {
                    boolean alive = proc.isAlive();
                    Integer exitCode = alive ? null : safeExitCode(proc);
                    boolean unsupported = !alive && exitCode != null && exitCode != 0;
                    String errTail = candidate.stderrTail(600);
                    String preReadyOut = candidate.preReadyStdoutTail(300);
                    String reason = alive
                            ? "did not emit ready within " + WORKER_READY_TIMEOUT_SECONDS + "s (still alive)"
                            : "exited with code " + exitCode + " before ready";
                    if (trace != null) {
                        trace.setWorkerNote(reason
                                + (!preReadyOut.isEmpty() ? "; stdout=" + singleLinePreview(preReadyOut, 180) : ""));
                        trace.event("persistent worker " + reason
                                + (!errTail.isEmpty() ? " | stderr=" + singleLinePreview(errTail, 180) : ""));
                    }
                    log.warn("Kompile auth persistent worker failed ready check: {} (cmd={}, stderr={}, stdout={})",
                            reason, String.join(" ", cmd), singleLinePreview(errTail, 300), singleLinePreview(preReadyOut, 200));
                    candidate.close();
                    if (unsupported) {
                        workerUnsupported = true;
                    }
                    return null;
                }
                if (trace != null) {
                    trace.event("persistent worker ready (pid=" + safePid(proc) + ")");
                }
                worker = candidate;
                return worker;
            } catch (Exception failed) {
                String reason = failed.getClass().getSimpleName() + ": " + failed.getMessage();
                if (trace != null) {
                    trace.setWorkerNote("failed to start: " + reason);
                    trace.event("persistent worker start failed: " + reason);
                }
                log.warn("Kompile auth persistent worker start failed: {}", reason);
                return null;
            }
        }

        void closeLocked() {
            if (worker != null) {
                worker.close();
                worker = null;
            }
        }

        void close() {
            synchronized (lock) {
                closeLocked();
            }
        }
    }

    private ObjectNode runViaWorker(
            WorkerSlot slot,
            String op,
            ObjectNode actionRequest,
            int timeoutSeconds,
            StatusAttemptTrace trace) {
        synchronized (slot.lock) {
            if (closed || workerUnsupported) {
                return null;
            }
            for (int attempt = 0; attempt < 2; attempt++) {
                AuthWorker active = slot.ensureLocked(trace);
                if (active == null) {
                    return null;
                }
                try {
                    if (trace != null) {
                        trace.setPhase("worker-" + op + "-request");
                    }
                    String reqId = "req-" + workerSeq.incrementAndGet();
                    ObjectNode envelope = MAPPER.createObjectNode();
                    envelope.put("id", reqId);
                    envelope.put("op", op);
                    if (actionRequest != null) {
                        envelope.set("request", actionRequest);
                    }
                    ObjectNode response = active.sendAndReceive(envelope, reqId, timeoutSeconds);
                    if (response != null) {
                        if (trace != null) {
                            trace.event("persistent worker answered '" + op + "'");
                        }
                        return response;
                    }
                } catch (WorkerTimeoutException timedOut) {
                    String errTail = active.stderrTail(600);
                    if (trace != null) {
                        trace.setWorkerNote(timedOut.getMessage());
                        trace.event("persistent worker '" + op + "' timed out after " + timeoutSeconds + "s"
                                + (!errTail.isEmpty() ? " | stderr=" + singleLinePreview(errTail, 220) : ""));
                    }
                    log.warn("Kompile auth persistent worker '{}' timed out after {}s (pid={}, stderr={})",
                            op, timeoutSeconds, safePid(active.process), singleLinePreview(errTail, 300));
                    // Close the wedged worker immediately without burning a second full timeout cycle.
                    slot.closeLocked();
                    return null;
                } catch (Exception broken) {
                    String errTail = active.stderrTail(400);
                    if (trace != null) {
                        trace.setWorkerNote("attempt " + (attempt + 1) + " failed: " + broken.getMessage());
                        trace.event("persistent worker '" + op + "' error (attempt " + (attempt + 1) + "): "
                                + broken.getMessage()
                                + (!errTail.isEmpty() ? " | stderr=" + singleLinePreview(errTail, 180) : ""));
                    }
                    log.warn("Kompile auth persistent worker '{}' failed on attempt {}: {} (stderr={})",
                            op, attempt + 1, broken.getMessage(), singleLinePreview(errTail, 240));
                    slot.closeLocked();
                }
            }
            return null;
        }
    }

    private final class AuthWorker {
        private final Process process;
        private final BufferedWriter stdin;
        private final BufferedReader stdout;
        private final StringBuffer stderr = new StringBuffer();
        private final StringBuffer preReadyStdout = new StringBuffer();

        AuthWorker(Process process) {
            this.process = process;
            this.stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            this.stdout = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            drain(process.getErrorStream(), stderr, MAX_STDERR_CHARS, "kompile-web-auth-worker-err");
        }

        boolean isAlive() {
            return process.isAlive();
        }

        String stderrTail(int maxChars) {
            return tailText(stderr.toString(), maxChars);
        }

        String preReadyStdoutTail(int maxChars) {
            return tailText(preReadyStdout.toString(), maxChars);
        }

        boolean awaitReady(int timeoutSeconds) {
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
                while (System.nanoTime() < deadline) {
                    long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                    String line = readLineWithTimeout(remainingMs);
                    if (line == null) {
                        return false;
                    }
                    ObjectNode frame = extractJsonObject(line);
                    if (frame != null && "ready".equals(frame.path("type").asText(""))) {
                        return true;
                    }
                    if (!line.isBlank() && preReadyStdout.length() < 2048) {
                        if (!preReadyStdout.isEmpty()) preReadyStdout.append('\n');
                        preReadyStdout.append(line, 0, Math.min(line.length(), 2048 - preReadyStdout.length()));
                    }
                }
                return false;
            } catch (Exception e) {
                return false;
            }
        }

        ObjectNode sendAndReceive(ObjectNode envelope, String reqId, int timeoutSeconds) throws IOException {
            stdin.write(MAPPER.writeValueAsString(envelope));
            stdin.newLine();
            stdin.flush();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
            while (System.nanoTime() < deadline) {
                long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                String line;
                try {
                    line = readLineWithTimeout(remainingMs);
                } catch (TimeoutException timeout) {
                    throw new WorkerTimeoutException("Kompile auth worker timed out after " + timeoutSeconds + "s", timeout);
                } catch (Exception failed) {
                    throw new IOException("Kompile auth worker read failed: " + failed.getMessage(), failed);
                }
                if (line == null) {
                    throw new IOException("Kompile auth worker closed unexpectedly");
                }
                ObjectNode frame = extractJsonObject(line);
                if (frame == null) {
                    continue;
                }
                String frameId = frame.path("id").asText("");
                if (!reqId.equals(frameId)) {
                    continue;
                }
                JsonNode response = frame.get("response");
                if (response != null && response.isObject()) {
                    return (ObjectNode) response;
                }
                return frame;
            }
            throw new WorkerTimeoutException("Kompile auth worker timed out after " + timeoutSeconds + "s");
        }

        private String readLineWithTimeout(long timeoutMs) throws Exception {
            Future<String> read = workerReaderPool.submit(stdout::readLine);
            try {
                return read.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                read.cancel(true);
                throw timeout;
            }
        }

        void close() {
            try {
                if (process.isAlive()) {
                    stdin.write("{\"op\":\"shutdown\"}\n");
                    stdin.flush();
                    stdin.close();
                    process.waitFor(1, TimeUnit.SECONDS);
                }
            } catch (Exception ignored) {
                // Force-terminate below if graceful exit did not finish
            } finally {
                terminate(process);
            }
        }
    }

    private static final class StatusAttemptTrace {
        private final long startedAtMs = System.currentTimeMillis();
        private final String os = System.getProperty("os.name", "unknown");
        private final String arch = System.getProperty("os.arch", "unknown");
        private final List<String> events = new ArrayList<>();

        private String phase = "starting";
        private long phaseStartedAtMs = startedAtMs;
        private long finishedAtMs;
        private String launcher = "";
        private Process workerProcess;
        private StringBuffer workerStderr;
        private StringBuffer workerPreReadyStdout;
        private String workerNote = "";
        private Process fallbackProcess;
        private StringBuffer fallbackStdout;
        private StringBuffer fallbackStderr;
        private String fallbackNote = "";
        private String error = "";

        synchronized void setPhase(String nextPhase) {
            long now = System.currentTimeMillis();
            this.phase = nextPhase;
            this.phaseStartedAtMs = now;
            recordEventLocked(now, "phase -> " + nextPhase);
        }

        synchronized void setLauncher(List<String> cmd) {
            if (cmd == null || cmd.isEmpty()) return;
            String joined = String.join(" ", cmd);
            if (!joined.equals(this.launcher)) {
                this.launcher = joined;
                recordEventLocked(System.currentTimeMillis(), "launcher: " + joined);
            }
        }

        synchronized void attachWorker(AuthWorker worker) {
            if (worker == null) return;
            this.workerProcess = worker.process;
            this.workerStderr = worker.stderr;
            this.workerPreReadyStdout = worker.preReadyStdout;
        }

        synchronized void setWorkerNote(String note) {
            this.workerNote = note == null ? "" : note;
        }

        synchronized void attachFallback(Process process, StringBuffer stdout, StringBuffer stderr) {
            this.fallbackProcess = process;
            this.fallbackStdout = stdout;
            this.fallbackStderr = stderr;
            recordEventLocked(System.currentTimeMillis(), "spawned one-shot fallback (pid=" + safePid(process) + ")");
        }

        synchronized void setFallbackNote(String note) {
            this.fallbackNote = note == null ? "" : note;
        }

        synchronized void event(String msg) {
            if (msg == null || msg.isBlank()) return;
            recordEventLocked(System.currentTimeMillis(), msg);
        }

        synchronized void markDone() {
            long now = System.currentTimeMillis();
            this.phase = "completed";
            this.phaseStartedAtMs = now;
            this.finishedAtMs = now;
            recordEventLocked(now, "completed");
        }

        synchronized void markFailed(String err) {
            long now = System.currentTimeMillis();
            this.error = err == null ? "" : err;
            this.finishedAtMs = now;
            recordEventLocked(now, "failed: " + singleLinePreview(this.error, 200));
        }

        private void recordEventLocked(long nowMs, String text) {
            if (events.size() < 32) {
                events.add("+" + Math.max(0L, nowMs - startedAtMs) + "ms: " + text);
            }
        }

        synchronized String summarizeTimeout(int waitSeconds) {
            long now = System.currentTimeMillis();
            long phaseMs = Math.max(0L, now - phaseStartedAtMs);
            StringBuilder sb = new StringBuilder();
            sb.append("Kompile CLI auth status timed out after ").append(waitSeconds)
                    .append("s in phase '").append(phase).append("' (")
                    .append(phaseMs).append("ms in phase, os=").append(os);
            if (!launcher.isEmpty()) {
                sb.append(", launcher=").append(launcher);
            }
            if (!workerNote.isEmpty()) {
                sb.append(", worker=").append(workerNote);
            } else if (workerProcess != null) {
                sb.append(", workerPid=").append(safePid(workerProcess))
                        .append(", workerAlive=").append(workerProcess.isAlive());
            }
            if (!fallbackNote.isEmpty()) {
                sb.append(", fallback=").append(fallbackNote);
            } else if (fallbackProcess != null) {
                sb.append(", fallbackPid=").append(safePid(fallbackProcess))
                        .append(", fallbackAlive=").append(fallbackProcess.isAlive());
            }
            String errHint = lastStderrLineLocked();
            if (!errHint.isEmpty()) {
                sb.append(", lastStderr=").append(errHint);
            }
            sb.append(')');
            return sb.toString();
        }

        private String lastStderrLineLocked() {
            String raw = "";
            if (fallbackStderr != null && !fallbackStderr.isEmpty()) {
                raw = fallbackStderr.toString();
            } else if (workerStderr != null && !workerStderr.isEmpty()) {
                raw = workerStderr.toString();
            }
            if (raw.isBlank()) return "";
            String[] lines = raw.trim().split("\\R");
            for (int i = lines.length - 1; i >= 0; i--) {
                String line = lines[i].trim();
                if (!line.isEmpty()) {
                    return singleLinePreview(line, 180);
                }
            }
            return "";
        }

        synchronized ObjectNode snapshot(boolean inFlight, boolean hasCache, boolean workerAlive, boolean workerUnsupported) {
            long end = finishedAtMs > 0L ? finishedAtMs : System.currentTimeMillis();
            ObjectNode out = MAPPER.createObjectNode();
            out.put("phase", phase);
            out.put("elapsedMs", Math.max(0L, end - startedAtMs));
            out.put("phaseElapsedMs", Math.max(0L, end - phaseStartedAtMs));
            out.put("os", os);
            out.put("arch", arch);
            out.put("inFlight", inFlight);
            out.put("hasCachedStatus", hasCache);
            out.put("workerAlive", workerAlive);
            out.put("workerUnsupported", workerUnsupported);
            if (!launcher.isEmpty()) out.put("launcher", launcher);
            if (workerProcess != null) {
                long pid = safePid(workerProcess);
                if (pid > 0) out.put("workerPid", pid);
                boolean alive = workerProcess.isAlive();
                out.put("workerProcessAlive", alive);
                if (!alive) {
                    Integer code = safeExitCode(workerProcess);
                    if (code != null) out.put("workerExitCode", code);
                }
            }
            if (!workerNote.isEmpty()) out.put("workerNote", workerNote);
            String wErr = workerStderr != null ? tailText(workerStderr.toString(), 2000) : "";
            if (!wErr.isEmpty()) out.put("workerStderr", wErr);
            String wOut = workerPreReadyStdout != null ? tailText(workerPreReadyStdout.toString(), 600) : "";
            if (!wOut.isEmpty()) out.put("workerStdout", wOut);
            if (fallbackProcess != null) {
                long pid = safePid(fallbackProcess);
                if (pid > 0) out.put("fallbackPid", pid);
                boolean alive = fallbackProcess.isAlive();
                out.put("fallbackProcessAlive", alive);
                if (!alive) {
                    Integer code = safeExitCode(fallbackProcess);
                    if (code != null) out.put("fallbackExitCode", code);
                }
            }
            if (!fallbackNote.isEmpty()) out.put("fallbackNote", fallbackNote);
            String fErr = fallbackStderr != null ? tailText(fallbackStderr.toString(), 2000) : "";
            if (!fErr.isEmpty()) out.put("fallbackStderr", fErr);
            String fOut = fallbackStdout != null ? tailText(fallbackStdout.toString(), 600) : "";
            if (!fOut.isEmpty() && !fOut.trim().startsWith("{\"ok\":true")) {
                out.put("fallbackStdout", fOut);
            }
            if (!error.isEmpty()) out.put("error", error);
            ArrayNode evs = out.putArray("events");
            events.forEach(evs::add);
            return out;
        }
    }

    private static long safePid(Process process) {
        if (process == null) return -1L;
        try {
            return process.pid();
        } catch (RuntimeException ignored) {
            return -1L;
        }
    }

    private static Integer safeExitCode(Process process) {
        if (process == null || process.isAlive()) return null;
        try {
            return process.exitValue();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String tailText(String text, int maxChars) {
        if (text == null || text.isBlank()) return "";
        String trimmed = text.trim();
        if (trimmed.length() <= maxChars) return trimmed;
        return "…" + trimmed.substring(trimmed.length() - maxChars);
    }

    private static String singleLinePreview(String text, int maxChars) {
        if (text == null || text.isBlank()) return "";
        String oneLine = text.replace('\r', ' ').replace('\n', ' ').trim().replaceAll("\\s+", " ");
        if (oneLine.length() <= maxChars) return oneLine;
        return oneLine.substring(0, maxChars) + "…";
    }

    @Override
    @PreDestroy
    public void close() {
        closed = true;
        authWorkerSlot.close();
        cliWorkerSlot.close();
        background.shutdownNow();
        workerReaderPool.shutdownNow();
        reaper.shutdownNow();
        for (LoginFlow flow : List.copyOf(flows.values())) {
            flow.cancel();
        }
        flows.clear();
    }

    private static ObjectNode extractJsonObject(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        try {
            JsonNode direct = MAPPER.readTree(trimmed);
            if (direct instanceof ObjectNode obj) {
                return obj;
            }
        } catch (IOException ignored) {
            // Fall through to line-by-line extraction if incidental output preceded the JSON.
        }
        // Scan bottom-up for the final JSON object line emitted by WebAuthBridge so earlier
        // diagnostic lines containing braces cannot break parsing into a 503.
        String[] lines = trimmed.split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (!line.startsWith("{") || !line.endsWith("}")) {
                continue;
            }
            try {
                JsonNode parsed = MAPPER.readTree(line);
                if (parsed instanceof ObjectNode obj) {
                    return obj;
                }
            } catch (IOException ignored) {
                // Keep scanning earlier lines.
            }
        }
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        try {
            JsonNode node = MAPPER.readTree(trimmed.substring(start, end + 1));
            return node instanceof ObjectNode obj ? obj : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    private static Thread drain(InputStream stream, StringBuffer dest, int maxChars, String name) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (dest.length() < maxChars) {
                        if (!dest.isEmpty()) dest.append('\n');
                        int remaining = maxChars - dest.length();
                        dest.append(line, 0, Math.min(line.length(), remaining));
                    }
                }
            } catch (IOException ignored) {
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static Thread drain(InputStream stream, StringBuilder dest, int maxChars, String name) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (dest.length() < maxChars) {
                        if (!dest.isEmpty()) dest.append('\n');
                        int remaining = maxChars - dest.length();
                        dest.append(line, 0, Math.min(line.length(), remaining));
                    }
                }
            } catch (IOException ignored) {
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void terminate(Process process) {
        if (process == null || !process.isAlive()) return;
        try {
            process.descendants().forEach(ProcessHandle::destroy);
        } catch (RuntimeException ignored) {
        }
        process.destroy();
        try {
            if (!process.waitFor(1, TimeUnit.SECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        } catch (RuntimeException ignored) {
            process.destroyForcibly();
        }
    }

    private static void validateProvider(String provider) {
        validateToken(provider, "provider");
    }

    private static void validateToken(String value, String field) {
        if (value == null || !SAFE_ID.matcher(value.trim()).matches()) {
            throw new IllegalArgumentException("Invalid " + field);
        }
    }

    private static final class LoginFlow {
        final String flowId;
        final String provider;
        final Process process;
        final BufferedWriter stdin;
        final List<String> messages = new ArrayList<>();
        final StringBuilder stderr = new StringBuilder();
        volatile long lastTouchedMs = System.currentTimeMillis();

        String authorizationUrl;
        String instructions;
        ObjectNode deviceCode;
        ObjectNode pendingPrompt;
        boolean done;
        boolean ok;
        Integer exitCode;
        String account;
        String finalMessage;
        int eventSeq;

        LoginFlow(String flowId, String provider, Process process) {
            this.flowId = flowId;
            this.provider = provider;
            this.process = process;
            this.stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        }

        void startReaders() {
            drain(process.getErrorStream(), stderr, MAX_STDERR_CHARS, "kompile-web-auth-login-err-" + flowId);
            Thread reader = new Thread(this::readStdout, "kompile-web-auth-login-out-" + flowId);
            reader.setDaemon(true);
            reader.start();
        }

        private void readStdout() {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isBlank()) continue;
                    handleLine(line);
                }
            } catch (IOException ignored) {
            } finally {
                int rc = -1;
                try {
                    if (process.waitFor(2, TimeUnit.SECONDS)) {
                        rc = process.exitValue();
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (RuntimeException ignored) {
                }
                synchronized (this) {
                    if (!done) {
                        done = true;
                        ok = rc == 0;
                        exitCode = rc;
                        if (finalMessage == null || finalMessage.isBlank()) {
                            String errText = stderr.toString().trim();
                            finalMessage = ok ? "Sign-in finished."
                                    : (errText.isEmpty() ? "Sign-in process ended (exit " + rc + ")." : errText);
                        }
                        pendingPrompt = null;
                        eventSeq++;
                        notifyAll();
                    }
                }
            }
        }

        private synchronized void handleLine(String line) {
            lastTouchedMs = System.currentTimeMillis();
            JsonNode frame;
            try {
                frame = MAPPER.readTree(line);
            } catch (IOException nonJson) {
                if (messages.size() < 50) messages.add(line.strip());
                eventSeq++;
                notifyAll();
                return;
            }
            if (!frame.isObject()) return;
            String type = frame.path("type").asText("");
            switch (type) {
                case "info" -> {
                    String msg = frame.path("message").asText("");
                    if (!msg.isBlank() && messages.size() < 50) messages.add(msg);
                }
                case "url" -> {
                    authorizationUrl = frame.path("url").asText(null);
                    instructions = frame.path("instructions").asText(null);
                }
                case "device_code" -> {
                    ObjectNode dc = MAPPER.createObjectNode();
                    dc.put("userCode", frame.path("userCode").asText(""));
                    dc.put("verificationUri", frame.path("verificationUri").asText(""));
                    if (frame.has("intervalSeconds")) dc.put("intervalSeconds", frame.path("intervalSeconds").asInt());
                    if (frame.has("expiresInSeconds")) dc.put("expiresInSeconds", frame.path("expiresInSeconds").asInt());
                    deviceCode = dc;
                }
                case "prompt" -> {
                    ObjectNode p = MAPPER.createObjectNode();
                    p.put("promptId", frame.path("promptId").asText(""));
                    p.put("message", frame.path("message").asText(""));
                    p.put("secret", frame.path("secret").asBoolean(false));
                    pendingPrompt = p;
                }
                case "done" -> {
                    done = true;
                    ok = frame.path("ok").asBoolean(false);
                    exitCode = frame.has("exitCode") ? frame.path("exitCode").asInt() : (ok ? 0 : 1);
                    account = frame.path("account").asText(null);
                    finalMessage = frame.path("message").asText(null);
                    pendingPrompt = null;
                }
                default -> {
                    // Ignore unknown frame types cleanly.
                }
            }
            eventSeq++;
            notifyAll();
        }

        synchronized void sendFrame(ObjectNode frame) throws IOException {
            lastTouchedMs = System.currentTimeMillis();
            stdin.write(MAPPER.writeValueAsString(frame));
            stdin.newLine();
            stdin.flush();
        }

        synchronized void clearPromptAndSend(ObjectNode reply) throws IOException {
            pendingPrompt = null;
            sendFrame(reply);
        }

        synchronized void awaitActionable(long maxWaitMs) {
            long deadline = System.currentTimeMillis() + maxWaitMs;
            while (!done && authorizationUrl == null && deviceCode == null && pendingPrompt == null) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) break;
                try {
                    wait(remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            // Many CLI flows (including agy) emit `url` immediately followed by `prompt`;
            // wait briefly so the first response carries both together.
            if (!done && authorizationUrl != null && pendingPrompt == null && deviceCode == null) {
                long settleDeadline = Math.min(deadline, System.currentTimeMillis() + 250L);
                while (!done && pendingPrompt == null && deviceCode == null) {
                    long remaining = settleDeadline - System.currentTimeMillis();
                    if (remaining <= 0) break;
                    try {
                        wait(remaining);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }

        synchronized void awaitProgress(long maxWaitMs) {
            int baseline = eventSeq;
            long deadline = System.currentTimeMillis() + maxWaitMs;
            while (!done && eventSeq == baseline && pendingPrompt == null) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) break;
                try {
                    wait(remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        void cancel() {
            synchronized (this) {
                if (!done) {
                    try {
                        sendFrame(MAPPER.createObjectNode().put("type", "cancel"));
                    } catch (IOException ignored) {
                    }
                    done = true;
                    ok = false;
                    exitCode = 130;
                    finalMessage = "Sign-in cancelled.";
                    pendingPrompt = null;
                    eventSeq++;
                    notifyAll();
                }
            }
            terminate(process);
        }

        synchronized boolean isDone() {
            return done;
        }

        synchronized ObjectNode snapshot() {
            lastTouchedMs = System.currentTimeMillis();
            ObjectNode out = MAPPER.createObjectNode();
            out.put("flowId", flowId);
            out.put("provider", provider);
            out.put("done", done);
            out.put("ok", ok);
            if (exitCode != null) out.put("exitCode", exitCode);
            if (authorizationUrl != null && !authorizationUrl.isBlank()) out.put("authorizationUrl", authorizationUrl);
            if (instructions != null && !instructions.isBlank()) out.put("instructions", instructions);
            if (deviceCode != null) out.set("deviceCode", deviceCode.deepCopy());
            if (pendingPrompt != null) out.set("prompt", pendingPrompt.deepCopy());
            if (account != null && !account.isBlank()) out.put("account", account);
            if (finalMessage != null && !finalMessage.isBlank()) out.put("message", finalMessage);
            ArrayNode msgs = out.putArray("messages");
            messages.forEach(msgs::add);
            return out;
        }
    }
}

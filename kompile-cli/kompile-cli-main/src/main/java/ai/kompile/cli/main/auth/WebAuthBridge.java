/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.auth;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.ExternalVendorPathsStore;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import ai.kompile.cli.common.gc.GcReport;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.MainCommand;
import ai.kompile.cli.main.auth.oauth.OAuthClientSettings;
import ai.kompile.cli.main.auth.oauth.OAuthCredentialManager;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.auth.oauth.OAuthProviderRegistry;
import ai.kompile.cli.main.auth.source.ErpConnectionCredentials;
import ai.kompile.cli.main.auth.source.LocalChannelCredentialBridge;
import ai.kompile.cli.main.auth.source.ObsidianVaultRegistry;
import ai.kompile.cli.main.chat.agent.HarnessInstaller;
import ai.kompile.cli.main.chat.agent.SubprocessAgentRunner;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.ChatProvider;
import ai.kompile.cli.main.chat.config.ChatProviderRegistry;
import ai.kompile.cli.main.chat.config.LiveModelDiscovery;
import ai.kompile.core.agent.AgentProvider;
import ai.kompile.source.erp.ErpSourceConfiguration;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Structured JSON / NDJSON frontend bridge for {@code kompile auth}.
 *
 * <p>Keeps all authentication logic, credential persistence, native CLI sign-in, and OAuth
 * flows inside {@code kompile-cli-main} so the web harness stays a pure client with zero
 * duplicated auth implementation and never handles secret values in status responses.</p>
 */
public final class WebAuthBridge {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Set<String> INTEGRATION_OAUTH_PROVIDERS = Set.of(
            "google", "microsoft", "notion", "reddit", "atlassian", "slack");
    private static final Set<String> INTEGRATION_STATIC_TOKEN_PROVIDERS = Set.of(
            "notion", "atlassian", "slack");
    private static final List<String> INTEGRATION_TOKEN_ONLY_PROVIDERS = List.of(
            "discord", "email", GitHubCredentials.PROVIDER_ID);

    private WebAuthBridge() {
    }

    /** Probe interface for tests to avoid spawning real agy/claude binaries. */
    interface NativeProbes {
        NativeCliAuth.AgyAccountState agyState();
        AgyNativeLogin.Accounts agyAccounts();
        LiveModelDiscovery.ClaudeCodeLogin claudeLogin();
        AgyNativeLogin.Result loginAgy(OAuthProviderFlow.Interaction interaction);

        default List<HarnessInstaller.HarnessStatus> harnesses() {
            return List.of();
        }

        default List<SourceInfo> vendorChatSources() {
            return List.of();
        }

        static NativeProbes live() {
            return new NativeProbes() {
                @Override
                public NativeCliAuth.AgyAccountState agyState() {
                    return NativeCliAuth.agyState("agy");
                }

                @Override
                public AgyNativeLogin.Accounts agyAccounts() {
                    return NativeCliAuth.agyAccounts();
                }

                @Override
                public LiveModelDiscovery.ClaudeCodeLogin claudeLogin() {
                    return LiveModelDiscovery.claudeCodeLogin();
                }

                @Override
                public AgyNativeLogin.Result loginAgy(OAuthProviderFlow.Interaction interaction) {
                    return NativeCliAuth.loginAgyOwn("agy", interaction);
                }

                @Override
                public List<HarnessInstaller.HarnessStatus> harnesses() {
                    return HarnessInstaller.inspectAll(true);
                }

                @Override
                public List<SourceInfo> vendorChatSources() {
                    return discoverVendorChatSourcesParallel();
                }
            };
        }

        static NativeProbes embedded() {
            return new NativeProbes() {
                @Override
                public NativeCliAuth.AgyAccountState agyState() {
                    return new NativeCliAuth.AgyAccountState(false, null);
                }

                @Override
                public AgyNativeLogin.Accounts agyAccounts() {
                    return null;
                }

                @Override
                public LiveModelDiscovery.ClaudeCodeLogin claudeLogin() {
                    return new LiveModelDiscovery.ClaudeCodeLogin(false, null, null, false);
                }

                @Override
                public AgyNativeLogin.Result loginAgy(OAuthProviderFlow.Interaction interaction) {
                    return new AgyNativeLogin.Result(2, null,
                            "Antigravity native CLI login is not available in embedded mobile mode.");
                }
            };
        }
    }

    /** Embedded/mobile entrypoint for structured provider + credential status without host CLI probes. */
    public static ObjectNode buildEmbeddedStatus(
            CredentialStore store,
            OAuthProviderRegistry registry) throws IOException {
        return buildStatus(store, registry, NativeProbes.embedded());
    }

    /** Embedded/mobile entrypoint for structured auth mutations (api-key, switch, logout). */
    public static ObjectNode handleEmbeddedAction(
            JsonNode request,
            CredentialStore store,
            OAuthProviderRegistry registry) throws IOException {
        return handleAction(request, store, registry);
    }

    /** Embedded/mobile entrypoint for interactive OAuth flows driven by a host-supplied interaction callback. */
    public static ObjectNode runEmbeddedOAuthLogin(
            JsonNode request,
            CredentialStore store,
            OAuthProviderRegistry registry,
            OAuthProviderFlow.Interaction interaction) throws IOException, InterruptedException {
        String requested = normalize(text(request, "provider"));
        String method = text(request, "method");
        String credentialName = text(request, "credentialName");
        boolean manual = request.path("manual").asBoolean(false);
        String enterpriseDomain = text(request, "enterpriseDomain");
        String gateway = text(request, "gateway");
        if (requested.isEmpty()) {
            return errorNode("Provider is required.");
        }
        String oauthProvider = AuthCommand.LoginCommand.oauthCredentialProviderId(registry, requested);
        Optional<OAuthProviderFlow> flow = registry.find(oauthProvider);
        if (flow.isEmpty()) {
            return errorNode("Provider '" + requested + "' does not have a built-in OAuth flow.");
        }
        AuthCommand.LoginCommand.ensureClientRegistration(
                registry, oauthProvider, interaction, OAuthClientSettings.create());
        OAuthCredentialManager manager = new OAuthCredentialManager(store, registry);
        OAuthProviderFlow.LoginOptions options = new OAuthProviderFlow.LoginOptions(
                method, manual, enterpriseDomain, gateway);
        ManagedCredential credential = manager.login(oauthProvider, credentialName, true, options, interaction);
        String savedName = store.credentialName(oauthProvider, credential);
        store.switchCredential(oauthProvider, savedName, true);
        Map<String, String> meta = credential.getMetadata();
        String identity = meta.get("email");
        if (identity == null || identity.isBlank()) identity = meta.get("accountId");
        if (identity == null || identity.isBlank()) identity = savedName;
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("provider", oauthProvider);
        out.put("credentialName", savedName);
        if (identity != null && !identity.isBlank()) out.put("account", identity);
        out.put("message", "Signed in to " + oauthProvider + " as '" + savedName + "' (active).");
        return out;
    }

    /** CLI entry point for {@code kompile auth --web-status}. */
    static int runWebStatus() {
        PrintStream out = System.out;
        PrintStream err = System.err;
        // Probes and optional modules may print diagnostics; keep the JSON wire clean and catch
        // LinkageError/Throwable so a missing optional module never exits with empty stdout (503).
        try (PrintStream quiet = new PrintStream(OutputStream.nullOutputStream(), false, StandardCharsets.UTF_8)) {
            System.setOut(quiet);
            System.setErr(quiet);
            ObjectNode status = buildStatus(
                    CredentialStore.create(),
                    new OAuthProviderRegistry(),
                    OAuthClientSettings.create(),
                    ObsidianVaultRegistry.create(CredentialStore.create()),
                    NativeProbes.live(),
                    line -> emitDiag(err, line));
            out.println(MAPPER.writeValueAsString(status));
            return 0;
        } catch (Throwable t) {
            emitDiag(err, "runWebStatus failed: " + messageOf(t));
            out.println(errorJson("Failed to read authentication status: " + messageOf(t)));
            return 1;
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
    }

    /** CLI entry point for {@code kompile auth --web-action} (single JSON request on stdin). */
    static int runWebAction() {
        PrintStream out = System.out;
        PrintStream err = System.err;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
             PrintStream quiet = new PrintStream(OutputStream.nullOutputStream(), false, StandardCharsets.UTF_8)) {
            String line = reader.readLine();
            System.setOut(quiet);
            System.setErr(quiet);
            JsonNode request = line == null || line.isBlank() ? MAPPER.createObjectNode() : MAPPER.readTree(line);
            ObjectNode response = handleAction(request, CredentialStore.create(), new OAuthProviderRegistry());
            out.println(MAPPER.writeValueAsString(response));
            return response.path("ok").asBoolean(false) ? 0 : 1;
        } catch (Throwable t) {
            out.println(errorJson("Auth action failed: " + messageOf(t)));
            return 1;
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
    }

    /** CLI entry point for {@code kompile auth --web-login} (interactive NDJSON over stdio). */
    static int runWebLogin() {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        PrintWriter writer = new PrintWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8), true);
        return runInteractiveLogin(reader, writer, CredentialStore.create(), new OAuthProviderRegistry(), NativeProbes.live());
    }

    /**
     * CLI entry point for {@code kompile auth --web-worker}: a persistent pre-warmed NDJSON
     * session over stdio that serves repeated {@code status} and {@code action} requests
     * without paying JVM startup overhead on every web UI click.
     */
    static int runWebWorker() {
        PrintStream wireOut = System.out;
        PrintStream origErr = System.err;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
             PrintWriter writer = new PrintWriter(new OutputStreamWriter(wireOut, StandardCharsets.UTF_8), true);
             PrintStream quiet = new PrintStream(OutputStream.nullOutputStream(), false, StandardCharsets.UTF_8)) {
            System.setOut(quiet);
            System.setErr(quiet);
            emitDiag(origErr, "worker ready os=" + System.getProperty("os.name", "unknown"));
            return runWorkerLoop(
                    reader,
                    writer,
                    CredentialStore.create(),
                    new OAuthProviderRegistry(),
                    NativeProbes.live(),
                    line -> emitDiag(origErr, line));
        } catch (Throwable t) {
            emitDiag(origErr, "worker fatal: " + messageOf(t));
            wireOut.println(errorJson("Auth worker failed: " + messageOf(t)));
            return 1;
        } finally {
            System.setOut(wireOut);
            System.setErr(origErr);
        }
    }

    static int runWorkerLoop(
            BufferedReader reader,
            PrintWriter writer,
            CredentialStore store,
            OAuthProviderRegistry registry,
            NativeProbes probes) throws IOException {
        return runWorkerLoop(reader, writer, store, registry, probes, null);
    }

    static int runWorkerLoop(
            BufferedReader reader,
            PrintWriter writer,
            CredentialStore store,
            OAuthProviderRegistry registry,
            NativeProbes probes,
            java.util.function.Consumer<String> diagSink) throws IOException {
        ObjectNode ready = MAPPER.createObjectNode();
        ready.put("type", "ready");
        writer.println(MAPPER.writeValueAsString(ready));
        writer.flush();

        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isBlank()) {
                continue;
            }
            String reqId = "";
            try {
                JsonNode frame = MAPPER.readTree(line);
                reqId = frame.path("id").asText("");
                String op = frame.path("op").asText("").trim().toLowerCase(Locale.ROOT);
                if ("shutdown".equals(op) || "quit".equals(op)) {
                    ObjectNode bye = MAPPER.createObjectNode();
                    if (!reqId.isEmpty()) bye.put("id", reqId);
                    bye.put("ok", true);
                    bye.put("type", "bye");
                    writer.println(MAPPER.writeValueAsString(bye));
                    writer.flush();
                    return 0;
                }
                if ("ping".equals(op)) {
                    ObjectNode pong = MAPPER.createObjectNode();
                    if (!reqId.isEmpty()) pong.put("id", reqId);
                    pong.put("ok", true);
                    pong.put("type", "pong");
                    writer.println(MAPPER.writeValueAsString(pong));
                    writer.flush();
                    continue;
                }
                ObjectNode payload;
                if ("status".equals(op)) {
                    payload = buildStatus(
                            store,
                            registry,
                            OAuthClientSettings.create(),
                            ObsidianVaultRegistry.create(store),
                            probes,
                            diagSink);
                } else if ("action".equals(op)) {
                    payload = handleAction(frame.path("request"), store, registry);
                } else if ("cli".equals(op)) {
                    payload = runCliSubcommand(frame.path("request"));
                } else {
                    payload = errorNode("Unsupported worker op: " + op);
                }
                ObjectNode reply = MAPPER.createObjectNode();
                if (!reqId.isEmpty()) reply.put("id", reqId);
                reply.put("ok", payload.path("ok").asBoolean(false));
                reply.set("response", payload);
                writer.println(MAPPER.writeValueAsString(reply));
                writer.flush();
            } catch (Throwable failure) {
                ObjectNode reply = MAPPER.createObjectNode();
                if (!reqId.isEmpty()) reply.put("id", reqId);
                reply.put("ok", false);
                reply.set("response", errorNode("Auth worker request failed: " + messageOf(failure)));
                writer.println(MAPPER.writeValueAsString(reply));
                writer.flush();
            }
        }
        return 0;
    }

    private static final Set<String> WORKER_CLI_ROOTS = Set.of("processes", "sources", "explain", "peer");

    /**
     * Execute an allowlisted CLI subcommand ({@code processes}, {@code sources}, {@code explain})
     * inside the already-warm worker JVM, capturing stdout/stderr without cold JVM startup.
     */
    static ObjectNode runCliSubcommand(JsonNode request) {
        JsonNode argsNode = request == null ? null : request.path("args");
        if (argsNode == null || !argsNode.isArray() || argsNode.isEmpty()) {
            return errorNode("CLI worker request requires non-empty args array.");
        }
        List<String> args = new ArrayList<>(argsNode.size());
        for (JsonNode item : argsNode) {
            if (item == null || !item.isTextual()) {
                return errorNode("CLI worker args must be strings.");
            }
            args.add(item.asText());
        }
        String rootCmd = args.get(0).trim().toLowerCase(Locale.ROOT);
        if (!WORKER_CLI_ROOTS.contains(rootCmd)) {
            return errorNode("Subcommand '" + rootCmd + "' is not allowed on the persistent web worker.");
        }
        PrintStream prevOut = System.out;
        PrintStream prevErr = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream(4096);
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream(1024);
        int exitCode;
        try (PrintStream capOut = new PrintStream(outBuf, true, StandardCharsets.UTF_8);
             PrintStream capErr = new PrintStream(errBuf, true, StandardCharsets.UTF_8)) {
            System.setOut(capOut);
            System.setErr(capErr);
            CommandLine cmd = new CommandLine(new MainCommand());
            cmd.setOut(new PrintWriter(capOut, true));
            cmd.setErr(new PrintWriter(capErr, true));
            exitCode = cmd.execute(args.toArray(String[]::new));
            capOut.flush();
            capErr.flush();
        } catch (Throwable failure) {
            exitCode = 1;
            String msg = messageOf(failure);
            try {
                errBuf.write(msg.getBytes(StandardCharsets.UTF_8));
            } catch (IOException ignored) {
                // Best effort
            }
        } finally {
            System.setOut(prevOut);
            System.setErr(prevErr);
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", exitCode == 0);
        out.put("exitCode", exitCode);
        out.put("stdout", outBuf.toString(StandardCharsets.UTF_8));
        out.put("stderr", errBuf.toString(StandardCharsets.UTF_8));
        return out;
    }

    private static List<SourceInfo> discoverVendorChatSourcesParallel() {
        List<ChatSourceAdapter> adapters = ChatSourceRegistry.getInstance().all().stream()
                .filter(a -> a != null && !"kompile".equalsIgnoreCase(a.id()))
                .toList();
        if (adapters.isEmpty()) {
            return List.of();
        }
        int threads = Math.min(adapters.size(), 6);
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "kompile-vendor-chat-discover");
            t.setDaemon(true);
            return t;
        });
        try {
            List<CompletableFuture<SourceInfo>> futures = adapters.stream()
                    .map(adapter -> CompletableFuture.supplyAsync(() -> {
                        try {
                            return adapter.discover();
                        } catch (Throwable failure) {
                            return SourceInfo.unavailable(adapter.id(), adapter.displayName(), "", messageOf(failure));
                        }
                    }, pool))
                    .toList();
            // Shared wall-clock deadline so N slow adapters cannot stack sequentially into N * 5s.
            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            List<SourceInfo> out = new ArrayList<>(adapters.size());
            for (int i = 0; i < adapters.size(); i++) {
                ChatSourceAdapter adapter = adapters.get(i);
                long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
                try {
                    SourceInfo info = futures.get(i).get(remainingMs, TimeUnit.MILLISECONDS);
                    if (info != null) {
                        out.add(info);
                    }
                } catch (Exception timedOut) {
                    futures.get(i).cancel(true);
                    out.add(SourceInfo.unavailable(adapter.id(), adapter.displayName(), "", "discovery timed out"));
                }
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    static ObjectNode buildStatus(
            CredentialStore store,
            OAuthProviderRegistry registry,
            NativeProbes probes) throws IOException {
        return buildStatus(
                store,
                registry,
                OAuthClientSettings.create(),
                ObsidianVaultRegistry.create(store),
                probes);
    }

    private record ProbeResult<T>(T value, String error) {
    }

    private static void emitDiag(PrintStream err, String line) {
        if (err == null || line == null || line.isBlank()) {
            return;
        }
        try {
            err.println("[auth-probe] " + line);
            err.flush();
        } catch (Throwable ignored) {
        }
    }

    private static <T> CompletableFuture<T> timedProbe(
            String name,
            Supplier<T> probe,
            ExecutorService pool,
            long startedNanos,
            Map<String, Long> probeMillis,
            java.util.function.Consumer<String> diagSink) {
        return CompletableFuture.supplyAsync(() -> {
            long pStart = System.nanoTime();
            try {
                T result = probe.get();
                long durMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pStart);
                probeMillis.put(name, durMs);
                if (diagSink != null) {
                    diagSink.accept(name + "=" + durMs + "ms (+"
                            + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos) + "ms)");
                }
                return result;
            } catch (Throwable t) {
                long durMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pStart);
                probeMillis.put(name, durMs);
                if (diagSink != null) {
                    diagSink.accept(name + "=error:" + messageOf(t) + " (" + durMs + "ms)");
                }
                throw t;
            }
        }, pool);
    }

    static ObjectNode buildStatus(
            CredentialStore store,
            OAuthProviderRegistry registry,
            OAuthClientSettings clientSettings,
            ObsidianVaultRegistry obsidianVaults,
            NativeProbes probes) throws IOException {
        return buildStatus(store, registry, clientSettings, obsidianVaults, probes, null);
    }

    static ObjectNode buildStatus(
            CredentialStore store,
            OAuthProviderRegistry registry,
            OAuthClientSettings clientSettings,
            ObsidianVaultRegistry obsidianVaults,
            NativeProbes probes,
            java.util.function.Consumer<String> diagSink) throws IOException {
        long startedNanos = System.nanoTime();
        if (diagSink != null) {
            diagSink.accept("status start os=" + System.getProperty("os.name", "unknown"));
        }
        Map<String, Long> probeMillis = new java.util.concurrent.ConcurrentHashMap<>();
        ExecutorService probePool = Executors.newFixedThreadPool(5, runnable -> {
            Thread t = new Thread(runnable, "kompile-web-auth-probe");
            t.setDaemon(true);
            return t;
        });
        ProbeResult<NativeCliAuth.AgyAccountState> agyProbe;
        ProbeResult<AgyNativeLogin.Accounts> agyAccountsProbe;
        ProbeResult<LiveModelDiscovery.ClaudeCodeLogin> claudeProbe;
        ProbeResult<List<HarnessInstaller.HarnessStatus>> harnessesProbe;
        ProbeResult<List<SourceInfo>> vendorChatsProbe;
        try {
            CompletableFuture<NativeCliAuth.AgyAccountState> agyFuture =
                    timedProbe("agy", probes::agyState, probePool, startedNanos, probeMillis, diagSink);
            CompletableFuture<AgyNativeLogin.Accounts> agyAccountsFuture =
                    timedProbe("agyAccounts", probes::agyAccounts, probePool, startedNanos, probeMillis, diagSink);
            CompletableFuture<LiveModelDiscovery.ClaudeCodeLogin> claudeFuture =
                    timedProbe("claude", probes::claudeLogin, probePool, startedNanos, probeMillis, diagSink);
            CompletableFuture<List<HarnessInstaller.HarnessStatus>> harnessesFuture =
                    timedProbe("harnesses", probes::harnesses, probePool, startedNanos, probeMillis, diagSink);
            CompletableFuture<List<SourceInfo>> vendorChatsFuture =
                    timedProbe("vendorChats", probes::vendorChatSources, probePool, startedNanos, probeMillis, diagSink);

            // Shared wall-clock deadline (15s total) so stalled probes never stack into 61s.
            long overallDeadlineNanos = startedNanos + TimeUnit.SECONDS.toNanos(15);
            long fastDeadlineNanos = startedNanos + TimeUnit.SECONDS.toNanos(8);
            harnessesProbe = awaitProbeUntil(harnessesFuture, List.of(), fastDeadlineNanos, 8);
            vendorChatsProbe = awaitProbeUntil(vendorChatsFuture, List.of(), fastDeadlineNanos, 8);
            agyProbe = awaitProbeUntil(agyFuture, new NativeCliAuth.AgyAccountState(false, null), overallDeadlineNanos, 15);
            claudeProbe = awaitProbeUntil(claudeFuture,
                    new LiveModelDiscovery.ClaudeCodeLogin(false, null, null, false), overallDeadlineNanos, 15);
            agyAccountsProbe = awaitProbeUntil(agyAccountsFuture, null, overallDeadlineNanos, 15);
        } finally {
            probePool.shutdownNow();
        }
        long probesTotalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
        if (diagSink != null) {
            diagSink.accept("status probes done total=" + probesTotalMs + "ms"
                    + (harnessesProbe.error() != null ? " harnessesErr=" + harnessesProbe.error() : "")
                    + (vendorChatsProbe.error() != null ? " vendorChatsErr=" + vendorChatsProbe.error() : "")
                    + (agyProbe.error() != null ? " agyErr=" + agyProbe.error() : "")
                    + (claudeProbe.error() != null ? " claudeErr=" + claudeProbe.error() : "")
                    + (agyAccountsProbe.error() != null ? " agyAccountsErr=" + agyAccountsProbe.error() : ""));
        }

        NativeCliAuth.AgyAccountState agyState = agyProbe.value() != null
                ? agyProbe.value() : new NativeCliAuth.AgyAccountState(false, null);
        LiveModelDiscovery.ClaudeCodeLogin claudeLogin = claudeProbe.value() != null
                ? claudeProbe.value() : new LiveModelDiscovery.ClaudeCodeLogin(false, null, null, false);
        AgyNativeLogin.Accounts agyAccounts = agyAccountsProbe.value();
        List<HarnessInstaller.HarnessStatus> harnessStatuses = harnessesProbe.value() != null
                ? harnessesProbe.value() : List.of();
        List<SourceInfo> vendorChatSources = vendorChatsProbe.value() != null
                ? vendorChatsProbe.value() : List.of();
        Map<String, HarnessInstaller.HarnessStatus> harnessByCommand = new LinkedHashMap<>();
        for (HarnessInstaller.HarnessStatus hs : harnessStatuses) {
            if (hs != null && hs.command() != null) {
                harnessByCommand.put(hs.command().toLowerCase(Locale.ROOT), hs);
            }
        }

        Map<String, List<CredentialStore.CredentialInfo>> byProvider = new LinkedHashMap<>();
        String storeWarning = null;
        try {
            List<CredentialStore.CredentialInfo> allStored = store.list();
            for (CredentialStore.CredentialInfo info : allStored) {
                byProvider.computeIfAbsent(normalize(info.providerId()), ignored -> new ArrayList<>()).add(info);
            }
        } catch (Throwable unreadable) {
            storeWarning = "Could not read credential store: " + messageOf(unreadable);
        }

        ObjectNode root = MAPPER.createObjectNode();
        root.put("ok", true);
        if (storeWarning != null) {
            root.put("warning", storeWarning);
        }
        ArrayNode providers = root.putArray("providers");
        Set<String> emitted = new LinkedHashSet<>();

        // 1. Antigravity (Google Gemini native CLI + Desktop App login)
        try {
            ObjectNode agy = providers.addObject();
            agy.put("id", "agy");
            agy.put("label", "Antigravity (Google Gemini)");
            agy.put("vendor", "gemini");
            agy.put("category", "llm");
            agy.put("kind", "native");
            agy.put("connected", agyState.signedIn());
            String activeAgyAccount = (agyState.account() != null && !agyState.account().isBlank())
                    ? agyState.account()
                    : (agyAccounts != null && agyAccounts.active() != null && !agyAccounts.active().isBlank()
                            ? agyAccounts.active() : null);
            String detectedAgyAccount = activeAgyAccount != null
                    ? activeAgyAccount
                    : (agyAccounts != null && !agyAccounts.all().isEmpty() ? agyAccounts.all().get(0) : null);
            if (activeAgyAccount != null) {
                agy.put("activeAccount", activeAgyAccount);
            }
            ArrayNode known = agy.putArray("knownAccounts");
            if (agyAccounts != null) {
                agyAccounts.all().forEach(known::add);
            }
            if (agyProbe.error() != null) {
                agy.put("statusText", "Antigravity CLI (agy) probe unavailable: " + agyProbe.error());
                agy.put("probeError", agyProbe.error());
            } else {
                agy.put("statusText", agyState.signedIn()
                        ? "Signed in as " + (activeAgyAccount != null ? activeAgyAccount : agyState.summary())
                        : (detectedAgyAccount != null
                                ? "Antigravity Desktop account detected (" + detectedAgyAccount + "); sign in to agy CLI to run headless turns"
                                : "Not signed in to Antigravity CLI (agy)"));
            }
            agy.putArray("loginMethods").add("native");
            agy.put("supportsApiKey", false);
            agy.put("interactiveLogin", true);
            agy.put("harnessCommand", "agy");
            HarnessInstaller.HarnessStatus agyHarness = harnessByCommand.get("agy");
            if (agyHarness != null) {
                agy.put("harnessInstalled", agyHarness.installed());
                if (agyHarness.desktopInstalled()) {
                    agy.put("desktopInstalled", true);
                    agy.put("desktopAppPath", agyHarness.desktopAppPath());
                }
                if (!agyHarness.installed() && !agyState.signedIn() && agyProbe.error() == null) {
                    if (agyHarness.desktopInstalled() || detectedAgyAccount != null) {
                        agy.put("statusText", detectedAgyAccount != null
                                ? "Antigravity Desktop detected (" + detectedAgyAccount + "); install the agy CLI to run headless turns"
                                : "Antigravity Desktop detected; install the agy CLI to run headless turns");
                    } else {
                        agy.put("statusText", "Antigravity CLI (agy) is not installed");
                    }
                }
            }
            agy.putArray("credentials");
            emitted.add("agy");
        } catch (Throwable failure) {
            appendDegradedProvider(providers, emitted, "agy", "Antigravity (Google Gemini)", "gemini", "llm", "native", failure);
        }

        // 2. Claude Code (Anthropic native CLI + setup tokens)
        try {
            List<CredentialStore.CredentialInfo> claudeCreds = byProvider.getOrDefault("claude-code", List.of());
            String activeName = safeActiveCredentialName(store, "claude-code");
            boolean connected = claudeLogin.loggedIn() || !claudeCreds.isEmpty();
            ObjectNode claude = providers.addObject();
            claude.put("id", "claude-code");
            claude.put("label", "Claude Code (Anthropic Subscription)");
            claude.put("vendor", "anthropic");
            claude.put("category", "llm");
            claude.put("kind", "oauth");
            claude.put("connected", connected);
            if (activeName != null && !activeName.isBlank()) {
                claude.put("activeAccount", activeName);
            } else if (claudeLogin.loggedIn()) {
                String label = claudeLogin.subscriptionType() != null && !claudeLogin.subscriptionType().isBlank()
                        ? "Claude Code (" + claudeLogin.subscriptionType() + ")" : "Claude Code native login";
                claude.put("activeAccount", label);
            }
            if (claudeProbe.error() != null) {
                claude.put("statusText", claudeCreds.isEmpty()
                        ? "Claude Code probe unavailable: " + claudeProbe.error()
                        : claudeCreds.size() + " stored credential" + (claudeCreds.size() == 1 ? "" : "s")
                        + " (native CLI probe unavailable: " + claudeProbe.error() + ")");
                claude.put("probeError", claudeProbe.error());
            } else {
                claude.put("statusText", claudeLogin.describe());
            }
            ArrayNode methods = claude.putArray("loginMethods");
            registry.find("claude-code").ifPresent(flow ->
                    flow.loginMethods().forEach(m -> methods.add(m.id())));
            claude.put("supportsApiKey", false);
            claude.put("interactiveLogin", methods.size() > 0);
            claude.put("harnessCommand", "claude");
            HarnessInstaller.HarnessStatus claudeHarness = harnessByCommand.get("claude");
            if (claudeHarness != null) {
                claude.put("harnessInstalled", claudeHarness.installed());
            }
            appendCredentials(claude.putArray("credentials"), claudeCreds, activeName);
            emitted.add("claude-code");
        } catch (Throwable failure) {
            appendDegradedProvider(providers, emitted, "claude-code", "Claude Code (Anthropic Subscription)", "anthropic", "llm", "oauth", failure);
        }

        // 3. Direct chat providers + their linked OAuth flows (OpenAI / Codex, Anthropic, Gemini, Copilot, etc.)
        for (ChatProvider descriptor : ChatProviderRegistry.directProviders()) {
            String id = normalize(descriptor.id());
            if (id.isEmpty() || "kompile".equals(id) || "kompile-local".equals(id) || "custom".equals(id)) {
                continue;
            }
            if (!emitted.add(id)) {
                continue;
            }
            try {
                Optional<String> oauthIdOpt = registry.oauthProviderForVendor(id);
                String oauthId = oauthIdOpt.map(WebAuthBridge::normalize).orElse(null);
                // Anthropic OAuth is already surfaced under claude-code above.
                if ("claude-code".equals(oauthId)) {
                    oauthId = null;
                }
                OAuthProviderFlow oauthFlow = oauthId != null ? registry.find(oauthId).orElse(null) : null;

                List<CredentialStore.CredentialInfo> combinedCreds = new ArrayList<>();
                String activeDirect = safeActiveCredentialName(store, id);
                combinedCreds.addAll(byProvider.getOrDefault(id, List.of()));
                String activeOAuth = null;
                if (oauthId != null && !oauthId.equals(id)) {
                    activeOAuth = safeActiveCredentialName(store, oauthId);
                    combinedCreds.addAll(byProvider.getOrDefault(oauthId, List.of()));
                    emitted.add(oauthId);
                }

                boolean supportsApiKey = descriptor.supportsApiKey();
                boolean hasOAuth = oauthFlow != null;
                String kind = hasOAuth && supportsApiKey ? "oauth+api-key"
                        : hasOAuth ? "oauth" : "api-key";
                boolean connected = !combinedCreds.isEmpty();
                String activeAccount = activeOAuth != null ? activeOAuth
                        : activeDirect != null ? activeDirect
                        : combinedCreds.isEmpty() ? null : combinedCreds.get(0).credentialName();

                ObjectNode node = providers.addObject();
                node.put("id", id);
                node.put("label", descriptor.displayName());
                node.put("vendor", normalize(descriptor.vendorId()));
                node.put("category", "llm");
                node.put("kind", kind);
                if (oauthId != null) {
                    node.put("oauthProvider", oauthId);
                }
                node.put("connected", connected);
                if (activeAccount != null && !activeAccount.isBlank()) {
                    node.put("activeAccount", activeAccount);
                }
                node.put("statusText", connected
                        ? combinedCreds.size() + " stored credential" + (combinedCreds.size() == 1 ? "" : "s")
                        + (activeAccount != null ? " (active: " + activeAccount + ")" : "")
                        : "No stored credentials");
                ArrayNode methods = node.putArray("loginMethods");
                if (oauthFlow != null) {
                    oauthFlow.loginMethods().forEach(m -> methods.add(m.id()));
                }
                node.put("supportsApiKey", supportsApiKey);
                node.put("interactiveLogin", hasOAuth);
                if (oauthId != null) {
                    appendClientRegistration(node, oauthId, clientSettings);
                }
                ArrayNode credsArray = node.putArray("credentials");
                appendCredentials(credsArray, byProvider.getOrDefault(id, List.of()), activeDirect);
                if (oauthId != null && !oauthId.equals(id)) {
                    appendCredentials(credsArray, byProvider.getOrDefault(oauthId, List.of()), activeOAuth);
                }
            } catch (Throwable failure) {
                emitted.remove(id);
                appendDegradedProvider(providers, emitted, id, descriptor.displayName(),
                        normalize(descriptor.vendorId()), "llm", "api-key", failure);
            }
        }

        // 4. Remaining built-in OAuth flows (e.g. github-copilot for LLM; google/microsoft/notion/reddit/atlassian/slack for integrations)
        LocalChannelCredentialBridge localChannelBridge =
                LocalChannelCredentialBridge.forDataDir(store.getAuthPath().getParent());
        List<OAuthProviderFlow> remainingFlows = registry.flows().stream()
                .sorted(Comparator.comparing(OAuthProviderFlow::providerId))
                .toList();
        for (OAuthProviderFlow flow : remainingFlows) {
            String id = normalize(flow.providerId());
            if (!emitted.add(id)) {
                continue;
            }
            boolean isIntegration = INTEGRATION_OAUTH_PROVIDERS.contains(id);
            try {
                boolean supportsStaticToken = flow.supportsApiKey() || INTEGRATION_STATIC_TOKEN_PROVIDERS.contains(id);
                List<CredentialStore.CredentialInfo> creds = byProvider.getOrDefault(id, List.of());
                List<LocalChannelCredentialBridge.SharedChannelSummary> sharedChannels =
                        localChannelBridge.listMetadataForProvider(id);
                String active = safeActiveCredentialName(store, id);
                boolean connected = !creds.isEmpty() || !sharedChannels.isEmpty();
                String effectiveActive = active != null && !active.isBlank()
                        ? active
                        : (!sharedChannels.isEmpty() ? sharedChannels.get(0).credentialName() : null);
                ObjectNode node = providers.addObject();
                node.put("id", id);
                node.put("label", integrationLabel(id, ChatProviderRegistry.label(id)));
                node.put("vendor", normalize(flow.userFacingProviderId()));
                node.put("category", isIntegration ? "integration" : "llm");
                node.put("kind", supportsStaticToken ? "oauth+api-key" : "oauth");
                node.put("oauthProvider", id);
                node.put("connected", connected);
                if (effectiveActive != null && !effectiveActive.isBlank()) {
                    node.put("activeAccount", effectiveActive);
                }
                node.put("statusText", integrationStatusText(creds, active, sharedChannels, "Not signed in"));
                ArrayNode methods = node.putArray("loginMethods");
                flow.loginMethods().forEach(m -> methods.add(m.id()));
                node.put("supportsApiKey", supportsStaticToken);
                String tokenLabel = integrationTokenLabel(id);
                if (supportsStaticToken && tokenLabel != null) {
                    node.put("apiKeyLabel", tokenLabel);
                }
                node.put("interactiveLogin", true);
                appendClientRegistration(node, id, clientSettings);
                ArrayNode credsArray = node.putArray("credentials");
                appendCredentials(credsArray, creds, active);
                appendSharedChannelCredentials(credsArray, sharedChannels, creds.isEmpty());
            } catch (Throwable failure) {
                emitted.remove(id);
                appendDegradedProvider(providers, emitted, id, integrationLabel(id, id),
                        id, isIntegration ? "integration" : "llm", "oauth", failure);
            }
        }

        // 5. Local static-token external integrations (Discord bot token, Email IMAP app password)
        for (String id : INTEGRATION_TOKEN_ONLY_PROVIDERS) {
            if (!emitted.add(id)) {
                continue;
            }
            try {
                List<CredentialStore.CredentialInfo> creds = byProvider.getOrDefault(id, List.of());
                List<LocalChannelCredentialBridge.SharedChannelSummary> sharedChannels =
                        localChannelBridge.listMetadataForProvider(id);
                String active = safeActiveCredentialName(store, id);
                boolean connected = !creds.isEmpty() || !sharedChannels.isEmpty();
                String effectiveActive = active != null && !active.isBlank()
                        ? active
                        : (!sharedChannels.isEmpty() ? sharedChannels.get(0).credentialName() : null);
                ObjectNode node = providers.addObject();
                node.put("id", id);
                node.put("label", integrationLabel(id, id));
                node.put("vendor", id);
                node.put("category", "integration");
                node.put("kind", "api-key");
                node.put("connected", connected);
                if (effectiveActive != null && !effectiveActive.isBlank()) {
                    node.put("activeAccount", effectiveActive);
                }
                node.put("statusText", integrationStatusText(creds, active, sharedChannels, "No token configured"));
                node.putArray("loginMethods");
                node.put("supportsApiKey", true);
                String tokenLabel = integrationTokenLabel(id);
                if (tokenLabel != null) {
                    node.put("apiKeyLabel", tokenLabel);
                }
                node.put("interactiveLogin", false);
                ArrayNode credsArray = node.putArray("credentials");
                appendCredentials(credsArray, creds, active);
                appendSharedChannelCredentials(credsArray, sharedChannels, creds.isEmpty());
            } catch (Throwable failure) {
                emitted.remove(id);
                appendDegradedProvider(providers, emitted, id, integrationLabel(id, id),
                        id, "integration", "api-key", failure);
            }
        }

        // 6. Local named ERP connections (non-secret status only).
        // kompile-source-erp is an optional module absent from the slim CLI harness jar, so
        // LinkageError/NoClassDefFoundError must degrade gracefully rather than failing all providers.
        appendErpStatus(root, store);

        // 7. Local Obsidian vault profiles (non-secret config only)
        try {
            if (obsidianVaults != null) {
                root.set("obsidianVaults", obsidianVaults.toJsonArray());
            } else {
                root.putArray("obsidianVaults");
            }
        } catch (Throwable unavailable) {
            root.putArray("obsidianVaults");
            root.put("obsidianWarning", "Could not read Obsidian vaults: " + messageOf(unavailable));
        }

        // 8. Third-party CLI harnesses + external vendor chat data paths
        appendHarnessesStatus(root, harnessStatuses, vendorChatSources, harnessesProbe.error());

        return root;
    }

    private static void appendErpStatus(ObjectNode root, CredentialStore store) {
        ArrayNode erpTypes = root.putArray("erpSourceTypes");
        ArrayNode erpConnections = root.putArray("erpConnections");
        try {
            for (String type : ErpSourceConfiguration.TYPES.stream().sorted().toList()) {
                erpTypes.add(type);
                List<CredentialStore.CredentialInfo> infos;
                try {
                    infos = store.list(ErpConnectionCredentials.provider(type));
                } catch (Throwable unreadable) {
                    continue;
                }
                for (CredentialStore.CredentialInfo info : infos) {
                    ObjectNode entry = erpConnections.addObject();
                    entry.put("sourceType", type);
                    entry.put("name", info.credentialName());
                    try {
                        Map<String, Object> statusMap = ErpConnectionCredentials.status(store, type, info.credentialName());
                        entry.put("serviceRoot", String.valueOf(statusMap.getOrDefault("serviceRoot", "")));
                        entry.put("tenant", String.valueOf(statusMap.getOrDefault("tenant", "")));
                        entry.put("username", String.valueOf(statusMap.getOrDefault("username", "")));
                        entry.put("authMode", String.valueOf(statusMap.getOrDefault("authMode", "")));
                        Object exp = statusMap.get("expiresAt");
                        entry.put("expiresAt", exp instanceof Number n ? n.longValue() : 0L);
                        entry.put("expired", Boolean.TRUE.equals(statusMap.get("expired")));
                    } catch (Throwable unreadable) {
                        entry.put("error", messageOf(unreadable));
                    }
                }
            }
        } catch (LinkageError | RuntimeException unavailable) {
            // Optional ERP source module is absent (e.g. slim CLI harness) or failed to initialize;
            // return empty ERP arrays so all LLM and integration providers remain usable.
        }
    }

    private static void appendDegradedProvider(
            ArrayNode providers,
            Set<String> emitted,
            String id,
            String label,
            String vendor,
            String category,
            String kind,
            Throwable failure) {
        if (!emitted.add(id)) {
            return;
        }
        String reason = messageOf(failure);
        ObjectNode node = providers.addObject();
        node.put("id", id);
        node.put("label", label != null && !label.isBlank() ? label : id);
        node.put("vendor", vendor != null && !vendor.isBlank() ? vendor : id);
        node.put("category", category);
        node.put("kind", kind);
        node.put("connected", false);
        node.put("statusText", "Status unavailable: " + reason);
        node.put("probeError", reason);
        node.putArray("loginMethods");
        node.put("supportsApiKey", false);
        node.put("interactiveLogin", false);
        node.putArray("credentials");
    }

    private static String safeActiveCredentialName(CredentialStore store, String providerId) {
        try {
            return store.activeCredentialName(providerId);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static ObjectNode handleAction(
            JsonNode request,
            CredentialStore store,
            OAuthProviderRegistry registry) throws IOException {
        return handleAction(
                request,
                store,
                registry,
                OAuthClientSettings.create(),
                ObsidianVaultRegistry.create(store));
    }

    static ObjectNode handleAction(
            JsonNode request,
            CredentialStore store,
            OAuthProviderRegistry registry,
            OAuthClientSettings clientSettings,
            ObsidianVaultRegistry obsidianVaults) throws IOException {
        if (request == null || !request.isObject()) {
            return errorNode("Expected JSON object request.");
        }
        String action = text(request, "action");
        if (action == null) {
            return errorNode("Missing required field: action.");
        }
        return switch (action.toLowerCase(Locale.ROOT)) {
            case "api-key" -> saveApiKey(request, store);
            case "switch" -> switchCredential(request, store);
            case "logout" -> logoutCredential(request, store, registry);
            case "client-set" -> saveClientRegistration(request, clientSettings);
            case "client-remove" -> removeClientRegistration(request, clientSettings);
            case "erp-save" -> saveErpConnection(request, store);
            case "erp-remove" -> removeErpConnection(request, store);
            case "obsidian-save" -> saveObsidianVault(request, obsidianVaults);
            case "obsidian-remove" -> removeObsidianVault(request, obsidianVaults);
            case "harness-install" -> installHarness(request);
            case "harness-update" -> updateHarness(request);
            case "harness-uninstall" -> uninstallHarness(request);
            case "vendor-paths-save" -> saveVendorPaths(request);
            default -> errorNode("Unsupported auth action: " + action);
        };
    }

    private static ObjectNode saveApiKey(JsonNode request, CredentialStore store) throws IOException {
        String provider = normalize(text(request, "provider"));
        String apiKey = text(request, "apiKey");
        String credentialName = text(request, "credentialName");
        boolean activate = request.path("activate").asBoolean(true);
        if (provider.isEmpty()) {
            return errorNode("Provider is required.");
        }
        if (apiKey == null || apiKey.isBlank()) {
            return errorNode("API key must not be blank.");
        }
        if (credentialName == null || credentialName.isBlank()) {
            store.putApiKey(provider, apiKey);
        } else {
            store.putApiKey(provider, credentialName, apiKey, activate);
        }
        String savedName = credentialName == null || credentialName.isBlank()
                ? store.activeCredentialName(provider)
                : credentialName.trim().toLowerCase(Locale.ROOT);
        if (activate && savedName != null) {
            store.switchCredential(provider, savedName, true);
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("provider", provider);
        if (savedName != null) out.put("credentialName", savedName);
        out.put("message", "Saved API key for " + provider
                + (savedName != null ? " as '" + savedName + "'" : "") + ".");
        return out;
    }

    private static ObjectNode switchCredential(JsonNode request, CredentialStore store) throws IOException {
        String provider = normalize(text(request, "provider"));
        String credentialName = text(request, "credentialName");
        if (provider.isEmpty() || credentialName == null || credentialName.isBlank()) {
            return errorNode("Both provider and credentialName are required.");
        }
        String unusable = ChatConfig.unusableCredentialReason(provider, credentialName);
        if (unusable != null) {
            return errorNode(unusable);
        }
        if (!store.switchCredential(provider, credentialName, true)) {
            return errorNode("No credential named '" + credentialName + "' exists for " + provider + ".");
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("provider", provider);
        out.put("credentialName", credentialName);
        out.put("message", "Switched " + provider + " to '" + credentialName + "'.");
        return out;
    }

    private static ObjectNode logoutCredential(
            JsonNode request,
            CredentialStore store,
            OAuthProviderRegistry registry) throws IOException {
        String provider = normalize(text(request, "provider"));
        String credentialName = text(request, "credentialName");
        if (provider.isEmpty()) {
            return errorNode("Provider is required.");
        }
        if ("agy".equals(provider) || "antigravity".equals(provider)) {
            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", true);
            out.put("provider", "agy");
            out.put("message", "Antigravity signs out inside its CLI (`agy` -> /logout). "
                    + "To switch Google accounts, click Sign in instead.");
            return out;
        }
        if (credentialName != null && credentialName.trim().toLowerCase(Locale.ROOT).startsWith("channel:")) {
            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", true);
            out.put("provider", provider);
            out.put("removed", false);
            out.put("message", "Credential '" + credentialName.trim() + "' is shared from the Channels tab. "
                    + "Edit or disconnect it under Channels.");
            return out;
        }
        OAuthCredentialManager manager = new OAuthCredentialManager(store, registry);
        boolean removed = credentialName != null && !credentialName.isBlank()
                ? manager.logout(provider, credentialName)
                : manager.logout(provider);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("provider", provider);
        out.put("removed", removed);
        out.put("message", removed
                ? "Removed " + (credentialName != null ? "'" + credentialName + "' for " : "credentials for ") + provider + "."
                : "No stored credentials matched for " + provider + ".");
        return out;
    }

    private static ObjectNode saveClientRegistration(JsonNode request, OAuthClientSettings settings) throws IOException {
        String provider = normalize(text(request, "provider"));
        if (provider.isEmpty()) {
            return errorNode("Provider is required.");
        }
        String clientId = text(request, "clientId");
        String clientSecret = text(request, "clientSecret");
        String tenantId = text(request, "tenantId");
        OAuthClientSettings effective = settings != null ? settings : OAuthClientSettings.create();
        OAuthClientSettings.ClientCredentials existing = effective.read(provider);
        String finalId = (clientId != null && !clientId.isBlank())
                ? clientId.trim()
                : (existing != null ? existing.clientId() : null);
        String finalSecret = (clientSecret != null && !clientSecret.isBlank())
                ? clientSecret.trim()
                : (existing != null ? existing.clientSecret() : null);
        String finalTenant = (tenantId != null && !tenantId.isBlank())
                ? tenantId.trim()
                : (existing != null ? existing.tenantId() : null);
        if ((finalId == null || finalId.isBlank()) && (finalSecret == null || finalSecret.isBlank())) {
            return errorNode("At least one of clientId or clientSecret is required.");
        }
        effective.put(provider, new OAuthClientSettings.ClientCredentials(finalId, finalSecret, finalTenant));
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("provider", provider);
        out.put("message", "Saved OAuth application registration for " + provider + ".");
        return out;
    }

    private static ObjectNode removeClientRegistration(JsonNode request, OAuthClientSettings settings) throws IOException {
        String provider = normalize(text(request, "provider"));
        if (provider.isEmpty()) {
            return errorNode("Provider is required.");
        }
        OAuthClientSettings effective = settings != null ? settings : OAuthClientSettings.create();
        boolean removed = effective.remove(provider);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("provider", provider);
        out.put("removed", removed);
        out.put("message", removed
                ? "Removed OAuth application registration for " + provider + "."
                : "No OAuth application registration stored for " + provider + ".");
        return out;
    }

    private static ObjectNode saveErpConnection(JsonNode request, CredentialStore store) throws IOException {
        String sourceType = text(request, "sourceType");
        String name = text(request, "name");
        String serviceRoot = text(request, "serviceRoot");
        String tenant = text(request, "tenant");
        String username = text(request, "username");
        String secret = text(request, "secret");
        long expiresAt = request.path("expiresAt").asLong(0L);
        if (sourceType == null || sourceType.isBlank() || name == null || name.isBlank()
                || serviceRoot == null || serviceRoot.isBlank()) {
            return errorNode("ERP connection requires sourceType, name, and serviceRoot.");
        }
        try {
            ErpConnectionCredentials.save(
                    store,
                    sourceType.trim().toUpperCase(Locale.ROOT),
                    name.trim(),
                    serviceRoot.trim(),
                    tenant,
                    username,
                    secret,
                    expiresAt);
        } catch (IllegalArgumentException invalid) {
            return errorNode(invalid.getMessage());
        } catch (LinkageError unavailable) {
            return errorNode("ERP source support is not installed in this CLI build.");
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("sourceType", sourceType.trim().toUpperCase(Locale.ROOT));
        out.put("name", name.trim());
        out.put("message", "Saved ERP connection '" + name.trim() + "' (" + sourceType.trim().toUpperCase(Locale.ROOT) + ").");
        return out;
    }

    private static ObjectNode removeErpConnection(JsonNode request, CredentialStore store) throws IOException {
        String sourceType = text(request, "sourceType");
        String name = text(request, "name");
        if (sourceType == null || sourceType.isBlank() || name == null || name.isBlank()) {
            return errorNode("ERP removal requires sourceType and name.");
        }
        String normalizedType = sourceType.trim().toUpperCase(Locale.ROOT);
        boolean removed;
        try {
            removed = store.deleteCredential(ErpConnectionCredentials.provider(normalizedType), name.trim());
        } catch (IllegalArgumentException invalid) {
            return errorNode(invalid.getMessage());
        } catch (LinkageError unavailable) {
            return errorNode("ERP source support is not installed in this CLI build.");
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("sourceType", normalizedType);
        out.put("name", name.trim());
        out.put("removed", removed);
        out.put("message", removed
                ? "Removed ERP connection '" + name.trim() + "' (" + normalizedType + ")."
                : "No ERP connection named '" + name.trim() + "' for " + normalizedType + ".");
        return out;
    }

    private static ObjectNode saveObsidianVault(JsonNode request, ObsidianVaultRegistry vaults) throws IOException {
        ObsidianVaultRegistry effective = vaults != null ? vaults : ObsidianVaultRegistry.create(CredentialStore.create());
        String name = text(request, "name");
        String vaultPath = text(request, "vaultPath");
        String restApiUrl = text(request, "restApiUrl");
        String restApiToken = text(request, "restApiToken");
        Boolean enabled = request.has("enabled") && !request.get("enabled").isNull()
                ? request.get("enabled").asBoolean() : null;
        Boolean autoWatch = request.has("autoWatch") && !request.get("autoWatch").isNull()
                ? request.get("autoWatch").asBoolean() : null;
        Integer syncIntervalMinutes = request.has("syncIntervalMinutes") && !request.get("syncIntervalMinutes").isNull()
                ? request.get("syncIntervalMinutes").asInt() : null;
        ObsidianVaultRegistry.VaultProfile saved;
        try {
            saved = effective.save(name, vaultPath, restApiUrl, restApiToken, enabled, autoWatch, syncIntervalMinutes);
        } catch (IllegalArgumentException invalid) {
            return errorNode(invalid.getMessage());
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("name", saved.name());
        out.set("vault", ObsidianVaultRegistry.toJson(saved));
        out.put("message", "Saved Obsidian vault '" + saved.name() + "'.");
        return out;
    }

    private static ObjectNode removeObsidianVault(JsonNode request, ObsidianVaultRegistry vaults) throws IOException {
        ObsidianVaultRegistry effective = vaults != null ? vaults : ObsidianVaultRegistry.create(CredentialStore.create());
        String name = text(request, "name");
        boolean removed;
        try {
            removed = effective.remove(name);
        } catch (IllegalArgumentException invalid) {
            return errorNode(invalid.getMessage());
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("name", name == null ? "" : name.trim());
        out.put("removed", removed);
        out.put("message", removed
                ? "Removed Obsidian vault '" + name.trim() + "'."
                : "No Obsidian vault named '" + (name == null ? "" : name.trim()) + "'.");
        return out;
    }

    private static void appendHarnessesStatus(
            ObjectNode root,
            List<HarnessInstaller.HarnessStatus> statuses,
            List<SourceInfo> vendorChatSources,
            String probeError) {
        try {
            root.put("managedHarnessesRoot", HarnessInstaller.managedHarnessesRoot().toString());
            root.put("vendorPathsFile", ExternalVendorPathsStore.defaultFile().toString());
        } catch (Throwable ignored) {
            // Best effort
        }
        Map<String, ExternalVendorPathsStore.VendorPathConfig> configuredPaths = Map.of();
        try {
            configuredPaths = ExternalVendorPathsStore.defaultStore().loadAll();
        } catch (Throwable ignored) {
            // Best effort
        }
        Map<String, SourceInfo> chatByVendor = new LinkedHashMap<>();
        if (vendorChatSources != null) {
            for (SourceInfo info : vendorChatSources) {
                if (info != null && info.source() != null) {
                    chatByVendor.put(ExternalVendorPathsStore.canonicalVendorId(info.source()), info);
                }
            }
        }

        ArrayNode arr = root.putArray("harnesses");
        List<HarnessInstaller.HarnessStatus> effective = statuses;
        if ((effective == null || effective.isEmpty()) && probeError != null) {
            root.put("harnessesWarning", "Harness version probe timed out: " + probeError);
            try {
                effective = HarnessInstaller.inspectAll(false);
            } catch (Throwable fallbackFailure) {
                effective = List.of();
            }
        }
        if (effective != null) {
            for (HarnessInstaller.HarnessStatus hs : effective) {
                if (hs == null) {
                    continue;
                }
                String vendorId = ExternalVendorPathsStore.canonicalVendorId(hs.command());
                ExternalVendorPathsStore.VendorPathConfig pathCfg = configuredPaths.get(vendorId);
                SourceInfo chatInfo = chatByVendor.get(vendorId);

                ObjectNode item = arr.addObject();
                item.put("id", hs.id());
                item.put("vendorId", vendorId);
                item.put("name", hs.name());
                item.put("displayName", hs.displayName());
                item.put("command", hs.command());
                if (hs.description() != null && !hs.description().isBlank()) {
                    item.put("description", hs.description());
                }
                item.put("installed", hs.installed());
                item.put("managedByKompile", hs.managedByKompile());
                item.put("installLocation", hs.installLocation());
                if (hs.binaryPath() != null && !hs.binaryPath().isBlank()) {
                    item.put("binaryPath", hs.binaryPath());
                }
                if (hs.desktopAppPath() != null && !hs.desktopAppPath().isBlank()) {
                    item.put("desktopAppPath", hs.desktopAppPath());
                    item.put("desktopInstalled", true);
                }
                if (pathCfg != null && pathCfg.binaryPath() != null) {
                    item.put("configuredBinaryPath", pathCfg.binaryPath());
                }
                if (pathCfg != null && pathCfg.dataDir() != null) {
                    item.put("configuredDataDir", pathCfg.dataDir());
                }
                if (chatInfo != null) {
                    item.put("chatStoreAvailable", chatInfo.available());
                    item.put("chatSessionCount", chatInfo.sessionCount());
                    if (chatInfo.path() != null && !chatInfo.path().isBlank()) {
                        item.put("resolvedDataDir", chatInfo.path());
                    }
                    if (chatInfo.reason() != null && !chatInfo.reason().isBlank()) {
                        item.put("chatStoreReason", chatInfo.reason());
                    }
                }
                if (hs.managedDir() != null && !hs.managedDir().isBlank()) {
                    item.put("managedDir", hs.managedDir());
                }
                item.put("sizeBytes", hs.sizeBytes());
                item.put("sizeFormatted", GcReport.formatBytes(hs.sizeBytes()));
                if (hs.version() != null && !hs.version().isBlank()) {
                    item.put("version", hs.version());
                }
                if (hs.installCommand() != null && !hs.installCommand().isBlank()) {
                    item.put("installCommand", hs.installCommand());
                }
                if (hs.updateCommand() != null && !hs.updateCommand().isBlank()) {
                    item.put("updateCommand", hs.updateCommand());
                }
                if (hs.loginHint() != null && !hs.loginHint().isBlank()) {
                    item.put("loginHint", hs.loginHint());
                }
                item.put("canInstall", hs.canInstall());
                item.put("canUpdate", hs.canUpdate());
                item.put("canUninstall", hs.canUninstall());
            }
        }

        ArrayNode sourcesArr = root.putArray("vendorChatSources");
        for (Map.Entry<String, SourceInfo> entry : chatByVendor.entrySet()) {
            String vendorId = entry.getKey();
            SourceInfo info = entry.getValue();
            ExternalVendorPathsStore.VendorPathConfig pathCfg = configuredPaths.get(vendorId);
            ObjectNode node = sourcesArr.addObject();
            node.put("id", info.source());
            node.put("vendorId", vendorId);
            node.put("displayName", info.displayName());
            node.put("available", info.available());
            node.put("sessionCount", info.sessionCount());
            if (info.path() != null && !info.path().isBlank()) {
                node.put("resolvedDataDir", info.path());
            }
            if (info.reason() != null && !info.reason().isBlank()) {
                node.put("reason", info.reason());
            }
            if (pathCfg != null && pathCfg.dataDir() != null) {
                node.put("configuredDataDir", pathCfg.dataDir());
            }
            if (pathCfg != null && pathCfg.binaryPath() != null) {
                node.put("configuredBinaryPath", pathCfg.binaryPath());
            }
        }
    }

    private static ObjectNode saveVendorPaths(JsonNode request) throws IOException {
        String rawVendor = text(request, "vendor");
        if (rawVendor == null || rawVendor.isBlank()) {
            return errorNode("Vendor id is required.");
        }
        String vendorId = ExternalVendorPathsStore.canonicalVendorId(rawVendor);
        boolean reset = request.path("reset").asBoolean(false);
        ExternalVendorPathsStore store = ExternalVendorPathsStore.defaultStore();
        ExternalVendorPathsStore.VendorPathConfig saved;
        try {
            if (reset) {
                store.clear(vendorId);
                saved = new ExternalVendorPathsStore.VendorPathConfig(null, null);
            } else {
                String dataDir = request.has("dataDir")
                        ? (request.get("dataDir").isNull() ? "" : request.get("dataDir").asText(""))
                        : null;
                String binaryPath = request.has("binaryPath")
                        ? (request.get("binaryPath").isNull() ? "" : request.get("binaryPath").asText(""))
                        : null;
                saved = store.save(vendorId, dataDir, binaryPath);
            }
        } catch (IllegalArgumentException invalid) {
            return errorNode(invalid.getMessage());
        }
        SubprocessAgentRunner.invalidateAgentBinaryCache();

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("vendor", vendorId);
        out.put("reset", reset);
        if (saved.dataDir() != null) {
            out.put("dataDir", saved.dataDir());
        }
        if (saved.binaryPath() != null) {
            out.put("binaryPath", saved.binaryPath());
        }
        out.put("vendorPathsFile", store.file().toString());

        // Immediately probe the actual harness binary + vendor chat metadata so the UI gets
        // fresh install/version/session counts without waiting for a separate discovery cycle.
        List<String> probeSummary = new ArrayList<>();
        try {
            String harnessLookup = "claude-code".equals(vendorId) ? "claude" : vendorId;
            Optional<AgentProvider> agentOpt = HarnessInstaller.findCataloged(harnessLookup);
            if (agentOpt.isPresent()) {
                HarnessInstaller.HarnessStatus hs = HarnessInstaller.inspect(agentOpt.get(), true);
                out.put("installed", hs.installed());
                out.put("installLocation", hs.installLocation());
                if (hs.binaryPath() != null && !hs.binaryPath().isBlank()) {
                    out.put("resolvedBinaryPath", hs.binaryPath());
                    String ver = hs.version() != null && !hs.version().isBlank() ? " (" + hs.version() + ")" : "";
                    probeSummary.add("binary: " + hs.binaryPath() + ver);
                }
                if (hs.desktopAppPath() != null && !hs.desktopAppPath().isBlank()) {
                    out.put("desktopAppPath", hs.desktopAppPath());
                    out.put("desktopInstalled", true);
                    String ver = (hs.binaryPath() == null || hs.binaryPath().isBlank())
                            && hs.version() != null && !hs.version().isBlank() ? " (" + hs.version() + ")" : "";
                    probeSummary.add("desktop app: " + hs.desktopAppPath() + ver);
                }
                if ((hs.binaryPath() == null || hs.binaryPath().isBlank())
                        && (hs.desktopAppPath() == null || hs.desktopAppPath().isBlank())) {
                    probeSummary.add("no '" + agentOpt.get().getCommand() + "' executable detected yet");
                }
                if (hs.version() != null && !hs.version().isBlank()) {
                    out.put("version", hs.version());
                }
            }
        } catch (Throwable ignored) {
            // Best-effort probe
        }
        try {
            Optional<ChatSourceAdapter> adapterOpt = ChatSourceRegistry.getInstance().find(vendorId);
            if (adapterOpt.isPresent()) {
                SourceInfo info = adapterOpt.get().discover();
                if (info != null) {
                    out.put("chatStoreAvailable", info.available());
                    out.put("chatSessionCount", info.sessionCount());
                    if (info.path() != null && !info.path().isBlank()) {
                        out.put("resolvedDataDir", info.path());
                    }
                    if (info.available()) {
                        probeSummary.add(info.sessionCount() + " chat(s) in " + info.path());
                    } else if (info.path() != null && !info.path().isBlank()) {
                        probeSummary.add("no chats found at " + info.path());
                    }
                }
            }
        } catch (Throwable ignored) {
            // Best-effort probe
        }

        String baseMessage = reset
                ? "Reset custom install/chat paths for " + vendorId + " to auto-detect"
                : "Saved paths for " + vendorId;
        out.put("message", probeSummary.isEmpty()
                ? baseMessage + "."
                : baseMessage + " — probed " + String.join("; ", probeSummary) + ".");
        return out;
    }

    private static ObjectNode installHarness(JsonNode request) {
        String name = text(request, "harness");
        if (name == null || name.isBlank()) {
            return errorNode("Harness name is required.");
        }
        boolean force = request.path("force").asBoolean(false);
        Optional<AgentProvider> agent = HarnessInstaller.find(name);
        if (agent.isEmpty()) {
            return errorNode("Unknown or non-installable 3rd-party harness: " + name);
        }
        HarnessInstaller.OperationResult result = HarnessInstaller.installDetailed(agent.get(), force, null);
        return serializeHarnessResult(result);
    }

    private static ObjectNode updateHarness(JsonNode request) {
        String name = text(request, "harness");
        if (name == null || name.isBlank()) {
            return errorNode("Harness name is required.");
        }
        Optional<AgentProvider> agent = HarnessInstaller.find(name);
        if (agent.isEmpty()) {
            return errorNode("Unknown or non-updatable 3rd-party harness: " + name);
        }
        HarnessInstaller.OperationResult result = HarnessInstaller.updateDetailed(agent.get(), null);
        return serializeHarnessResult(result);
    }

    private static ObjectNode uninstallHarness(JsonNode request) {
        String name = text(request, "harness");
        if (name == null || name.isBlank()) {
            return errorNode("Harness name is required.");
        }
        Optional<AgentProvider> agent = HarnessInstaller.findCataloged(name);
        if (agent.isEmpty()) {
            return errorNode("Unknown 3rd-party harness: " + name);
        }
        HarnessInstaller.OperationResult result = HarnessInstaller.uninstallDetailed(agent.get());
        return serializeHarnessResult(result);
    }

    private static ObjectNode serializeHarnessResult(HarnessInstaller.OperationResult result) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", result.ok());
        out.put("action", result.action());
        out.put("harness", result.harness());
        out.put("displayName", result.displayName());
        out.put("installed", result.installed());
        out.put("alreadyInstalled", result.alreadyInstalled());
        out.put("updated", result.updated());
        out.put("managedByKompile", result.managedByKompile());
        if (result.binaryPath() != null && !result.binaryPath().isBlank()) {
            out.put("binaryPath", result.binaryPath());
        }
        if (result.managedDir() != null && !result.managedDir().isBlank()) {
            out.put("managedDir", result.managedDir());
        }
        if (result.previousVersion() != null && !result.previousVersion().isBlank()) {
            out.put("previousVersion", result.previousVersion());
        }
        if (result.version() != null && !result.version().isBlank()) {
            out.put("version", result.version());
        }
        out.put("sizeBytes", result.sizeBytes());
        out.put("sizeFormatted", GcReport.formatBytes(result.sizeBytes()));
        if (result.loginHint() != null && !result.loginHint().isBlank()) {
            out.put("loginHint", result.loginHint());
        }
        out.put("message", result.message() != null ? result.message() : "");
        if (!result.ok()) {
            out.put("error", result.message() != null ? result.message() : "Harness operation failed.");
        }
        ArrayNode outputArr = out.putArray("output");
        List<String> lines = result.output() != null ? result.output() : List.of();
        int start = Math.max(0, lines.size() - 200);
        for (int i = start; i < lines.size(); i++) {
            outputArr.add(lines.get(i));
        }
        return out;
    }

    static int runInteractiveLogin(
            BufferedReader reader,
            PrintWriter writer,
            CredentialStore store,
            OAuthProviderRegistry registry,
            NativeProbes probes) {
        return runInteractiveLogin(reader, writer, store, registry, OAuthClientSettings.create(), probes);
    }

    static int runInteractiveLogin(
            BufferedReader reader,
            PrintWriter writer,
            CredentialStore store,
            OAuthProviderRegistry registry,
            OAuthClientSettings clientSettings,
            NativeProbes probes) {
        WebJsonInteraction interaction = new WebJsonInteraction(reader, writer);
        try {
            String startLine = reader.readLine();
            if (startLine == null || startLine.isBlank()) {
                interaction.done(false, 2, null, "Missing login start payload.");
                return 2;
            }
            JsonNode start = MAPPER.readTree(startLine);
            String requested = normalize(text(start, "provider"));
            String method = text(start, "method");
            String credentialName = text(start, "credentialName");
            boolean manual = start.path("manual").asBoolean(true);
            String enterpriseDomain = text(start, "enterpriseDomain");
            String gateway = text(start, "gateway");

            if (requested.isEmpty()) {
                interaction.done(false, 2, null, "Provider is required.");
                return 2;
            }

            if ("agy".equals(requested) || "antigravity".equals(requested)) {
                AgyNativeLogin.Accounts accounts = probes.agyAccounts();
                if (accounts != null && !accounts.isEmpty()) {
                    interaction.info("Known agy accounts: " + String.join(", ", accounts.all())
                            + " (completing this sign-in switches the active Google account).");
                }
                AgyNativeLogin.Result result = probes.loginAgy(interaction);
                interaction.done(result.succeeded(), result.exitCode(), result.account(), result.message());
                return result.exitCode();
            }

            String oauthProvider = AuthCommand.LoginCommand.oauthCredentialProviderId(registry, requested);
            Optional<OAuthProviderFlow> flow = registry.find(oauthProvider);
            if (flow.isEmpty()) {
                interaction.done(false, 2, null,
                        "Provider '" + requested + "' does not have an interactive web sign-in flow. "
                                + "Use API key authentication or run `kompile auth login " + requested + "` in a terminal.");
                return 2;
            }

            AuthCommand.LoginCommand.ensureClientRegistration(
                    registry, oauthProvider, interaction, clientSettings);
            OAuthCredentialManager manager = new OAuthCredentialManager(store, registry);
            OAuthProviderFlow.LoginOptions options = new OAuthProviderFlow.LoginOptions(
                    method,
                    manual,
                    enterpriseDomain,
                    gateway);
            ManagedCredential credential = manager.login(
                    oauthProvider,
                    credentialName,
                    true,
                    options,
                    interaction);
            String savedName = store.credentialName(oauthProvider, credential);
            store.switchCredential(oauthProvider, savedName, true);
            Map<String, String> meta = credential.getMetadata();
            String identity = meta.get("email");
            if (identity == null || identity.isBlank()) identity = meta.get("accountId");
            if (identity == null || identity.isBlank()) identity = savedName;
            interaction.done(true, 0, identity,
                    "Signed in to " + oauthProvider + " as '" + savedName + "' (active).");
            return 0;
        } catch (CancelledException cancelled) {
            interaction.done(false, 130, null, "Sign-in cancelled.");
            return 130;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            interaction.done(false, 130, null, "Sign-in interrupted.");
            return 130;
        } catch (Exception e) {
            if (e.getCause() instanceof CancelledException) {
                interaction.done(false, 130, null, "Sign-in cancelled.");
                return 130;
            }
            interaction.done(false, 1, null, "Sign-in failed: " + messageOf(e));
            return 1;
        }
    }

    private static final class CancelledException extends IOException {
        CancelledException() {
            super("Cancelled by user");
        }
    }

    /** NDJSON implementation of {@link OAuthProviderFlow.Interaction} for web clients. */
    static final class WebJsonInteraction implements OAuthProviderFlow.Interaction {
        private final BufferedReader reader;
        private final PrintWriter writer;
        private final AtomicInteger nextPromptId = new AtomicInteger(1);

        WebJsonInteraction(BufferedReader reader, PrintWriter writer) {
            this.reader = reader;
            this.writer = writer;
        }

        private synchronized void emit(ObjectNode event) {
            try {
                writer.println(MAPPER.writeValueAsString(event));
                writer.flush();
            } catch (Exception ignored) {
            }
        }

        @Override
        public void info(String message) {
            if (message == null || message.isBlank()) return;
            ObjectNode event = MAPPER.createObjectNode();
            event.put("type", "info");
            event.put("message", message);
            emit(event);
        }

        @Override
        public void authorizationUrl(URI url, String instructions) {
            ObjectNode event = MAPPER.createObjectNode();
            event.put("type", "url");
            if (url != null) event.put("url", url.toString());
            if (instructions != null && !instructions.isBlank()) event.put("instructions", instructions);
            emit(event);
        }

        @Override
        public void deviceCode(String userCode, URI verificationUri, Integer intervalSeconds, Integer expiresInSeconds) {
            ObjectNode event = MAPPER.createObjectNode();
            event.put("type", "device_code");
            if (userCode != null) event.put("userCode", userCode);
            if (verificationUri != null) event.put("verificationUri", verificationUri.toString());
            if (intervalSeconds != null) event.put("intervalSeconds", intervalSeconds);
            if (expiresInSeconds != null) event.put("expiresInSeconds", expiresInSeconds);
            emit(event);
        }

        @Override
        public String prompt(String message) throws IOException {
            return readReply(message, false);
        }

        @Override
        public String secret(String message) throws IOException {
            return readReply(message, true);
        }

        private String readReply(String message, boolean secret) throws IOException {
            String promptId = Integer.toString(nextPromptId.getAndIncrement());
            ObjectNode event = MAPPER.createObjectNode();
            event.put("type", "prompt");
            event.put("promptId", promptId);
            event.put("message", message == null ? "" : message);
            event.put("secret", secret);
            emit(event);

            while (true) {
                String line = reader.readLine();
                if (line == null) {
                    throw new CancelledException();
                }
                if (line.isBlank()) {
                    continue;
                }
                JsonNode frame = MAPPER.readTree(line);
                String type = frame.path("type").asText("");
                if ("cancel".equalsIgnoreCase(type)) {
                    throw new CancelledException();
                }
                if ("reply".equalsIgnoreCase(type)) {
                    String replyId = frame.path("promptId").asText("");
                    if (replyId.isEmpty() || promptId.equals(replyId)) {
                        return frame.path("value").asText("");
                    }
                }
            }
        }

        void done(boolean ok, int exitCode, String account, String message) {
            ObjectNode event = MAPPER.createObjectNode();
            event.put("type", "done");
            event.put("ok", ok);
            event.put("exitCode", exitCode);
            if (account != null && !account.isBlank()) event.put("account", account);
            if (message != null && !message.isBlank()) event.put("message", message);
            emit(event);
        }
    }

    private static void appendClientRegistration(
            ObjectNode providerNode,
            String providerId,
            OAuthClientSettings settings) {
        AuthCommand.LoginCommand.ClientRequirement requirement =
                AuthCommand.LoginCommand.ClientRequirement.forProvider(providerId);
        if (requirement == AuthCommand.LoginCommand.ClientRequirement.NONE) {
            return;
        }
        OAuthClientSettings effective = settings != null ? settings : OAuthClientSettings.create();
        OAuthClientSettings.ClientCredentials stored = null;
        try {
            stored = effective.read(providerId);
        } catch (IOException ignored) {
            stored = null;
        }
        String source = requirement.source(providerId, effective);
        ObjectNode reg = providerNode.putObject("clientRegistration");
        reg.put("configured", !"none".equals(source));
        reg.put("source", source);
        reg.put("requiresClientId", requirement.clientId());
        reg.put("requiresClientSecret", requirement.clientSecret());
        reg.put("requiresTenantId", requirement.tenantId());
        reg.put("hasClientSecret", stored != null && stored.clientSecret() != null && !stored.clientSecret().isBlank());
        if (stored != null && stored.clientId() != null && !stored.clientId().isBlank()) {
            reg.put("clientIdPreview", maskClientId(stored.clientId()));
        }
        if (stored != null && stored.tenantId() != null && !stored.tenantId().isBlank()) {
            reg.put("tenantId", stored.tenantId());
        }
        String hint = requirement.setupHintFor(providerId);
        if (hint != null && !hint.isBlank()) {
            reg.put("setupHint", hint);
        }
        String redirectUri = AuthCommand.LoginCommand.ClientRequirement.redirectUriFor(providerId);
        if (redirectUri != null && !redirectUri.isBlank()) {
            reg.put("redirectUri", redirectUri);
        }
        String envVar = AuthCommand.LoginCommand.ClientRequirement.envVarForClientId(providerId);
        if (envVar != null && !envVar.isBlank()) {
            reg.put("envVar", envVar);
        }
    }

    private static String maskClientId(String clientId) {
        String trimmed = clientId.trim();
        if (trimmed.length() <= 8) {
            return trimmed.substring(0, Math.min(2, trimmed.length())) + "...";
        }
        return trimmed.substring(0, 4) + "..." + trimmed.substring(trimmed.length() - 4);
    }

    private static String integrationLabel(String providerId, String fallback) {
        return switch (providerId) {
            case "google" -> "Google (Gmail / Drive / Docs)";
            case "microsoft" -> "Microsoft (OneDrive / Outlook)";
            case "notion" -> "Notion";
            case "reddit" -> "Reddit";
            case "atlassian" -> "Atlassian (Jira / Confluence)";
            case "slack" -> "Slack";
            case "discord" -> "Discord (Bot Token)";
            case "email" -> "Email (IMAP / App Password)";
            case GitHubCredentials.PROVIDER_ID -> "GitHub (Personal Access Token)";
            default -> fallback;
        };
    }

    private static String integrationTokenLabel(String providerId) {
        return switch (providerId) {
            case "notion" -> "Internal Integration Token (ntn_... / secret_...)";
            case "atlassian" -> "Atlassian API Token";
            case "slack" -> "Slack Bot / User Token (xoxb-... / xoxp-...)";
            case "discord" -> "Discord Bot Token";
            case "email" -> "IMAP / Mail App Password";
            case GitHubCredentials.PROVIDER_ID -> "GitHub Personal Access Token (ghp_... / github_pat_...)";
            default -> null;
        };
    }

    private static String integrationStatusText(
            List<CredentialStore.CredentialInfo> creds,
            String active,
            List<LocalChannelCredentialBridge.SharedChannelSummary> sharedChannels,
            String disconnectedText) {
        if (creds.isEmpty() && sharedChannels.isEmpty()) {
            return disconnectedText;
        }
        if (creds.isEmpty()) {
            LocalChannelCredentialBridge.SharedChannelSummary first = sharedChannels.get(0);
            return "Shared from Channel '" + first.connectionName() + "'"
                    + (sharedChannels.size() > 1 ? " (+" + (sharedChannels.size() - 1) + " more)" : "");
        }
        String base = creds.size() + " stored credential" + (creds.size() == 1 ? "" : "s")
                + (active != null ? " (active: " + active + ")" : "");
        if (!sharedChannels.isEmpty()) {
            base += " · also shared with Channel '" + sharedChannels.get(0).connectionName() + "'";
        }
        return base;
    }

    private static void appendSharedChannelCredentials(
            ArrayNode target,
            List<LocalChannelCredentialBridge.SharedChannelSummary> sharedChannels,
            boolean markFirstActive) {
        for (int i = 0; i < sharedChannels.size(); i++) {
            LocalChannelCredentialBridge.SharedChannelSummary ch = sharedChannels.get(i);
            ObjectNode item = target.addObject();
            item.put("providerId", ch.providerId());
            item.put("name", ch.credentialName());
            item.put("type", "channel");
            item.put("identity", ch.identity());
            item.put("status", ch.enabled() ? "shared channel" : "shared channel (disabled)");
            item.put("active", markFirstActive && i == 0);
        }
    }

    private static void appendCredentials(
            ArrayNode target,
            List<CredentialStore.CredentialInfo> credentials,
            String activeName) {
        for (CredentialStore.CredentialInfo info : credentials) {
            ObjectNode item = target.addObject();
            item.put("providerId", info.providerId());
            item.put("name", info.credentialName());
            item.put("type", info.type());
            if (info.identity() != null && !info.identity().isBlank()) {
                item.put("identity", info.identity());
            }
            if (info.status() != null && !info.status().isBlank()) {
                item.put("status", info.status());
            }
            item.put("active", activeName != null && activeName.equalsIgnoreCase(info.credentialName()));
        }
    }

    private static <T> ProbeResult<T> awaitProbeUntil(
            CompletableFuture<T> future, T fallback, long deadlineNanos, long budgetSeconds) {
        long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
        try {
            return new ProbeResult<>(future.get(remainingMs, TimeUnit.MILLISECONDS), null);
        } catch (TimeoutException timedOut) {
            future.cancel(true);
            return new ProbeResult<>(fallback, "timed out after " + budgetSeconds + "s");
        } catch (Throwable failure) {
            future.cancel(true);
            Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
            return new ProbeResult<>(fallback, messageOf(cause));
        }
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) return null;
        String s = value.asText(null);
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static ObjectNode errorNode(String message) {
        return MAPPER.createObjectNode().put("ok", false).put("error", message);
    }

    private static String errorJson(String message) {
        try {
            return MAPPER.writeValueAsString(errorNode(message));
        } catch (Exception ignored) {
            return "{\"ok\":false,\"error\":\"Auth error\"}";
        }
    }

    private static String messageOf(Throwable t) {
        return t == null || t.getMessage() == null || t.getMessage().isBlank()
                ? (t == null ? "Unknown error" : t.getClass().getSimpleName())
                : t.getMessage();
    }
}

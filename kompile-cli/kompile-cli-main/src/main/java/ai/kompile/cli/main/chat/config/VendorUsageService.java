/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow.RequestAuth;
import ai.kompile.cli.main.chat.agent.SubprocessAgentRunner;
import ai.kompile.cli.main.usage.ClaudeTokenAccounts;
import ai.kompile.cli.main.usage.QuotaReading;
import ai.kompile.cli.main.usage.QuotaSampler;
import ai.kompile.cli.main.usage.UsageAccounts;
import ai.kompile.cli.main.usage.UsageBackoff;
import ai.kompile.utils.HashUtils;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Read-only account usage, not this conversation's token/cost estimates. Only
 * vendor-owned, fixed HTTPS endpoints are queried; proxy credentials are never
 * sent to a different host. No generation requests, retries or credential writes.
 * Native CLI credentials are read only for usage, never imported or refreshed.
 */
public final class VendorUsageService {
    public enum Status { AVAILABLE, UNAVAILABLE, ERROR }
    /**
     * {@code reading} is the structured form of the windows in {@code text}; null when none were reported.
     * {@code retryAt} is set when the vendor rate-limited the lookup: no process queries it again before then.
     */
    public record Report(Status status, String text, QuotaReading reading, Instant retryAt) {
        public Report(Status status, String text) { this(status, text, null, null); }
        public Report(Status status, String text, QuotaReading reading) { this(status, text, reading, null); }
    }
    /** {@code retryAfter} is the vendor's {@code Retry-After}, null when absent or unparseable. */
    record Response(int status, String body, Duration retryAfter) {
        Response(int status, String body) { this(status, body, null); }
    }
    @FunctionalInterface
    interface Transport {
        Response get(URI uri, Map<String, String> headers) throws IOException, InterruptedException;
    }
    @FunctionalInterface
    interface NativeAuth {
        RequestAuth read(String agent) throws IOException;
    }
    /**
     * agy's own answer to {@code agy -p /usage --output-format json}: read-only, it starts no
     * agent turn and spends no quota. {@code ownLogin} runs agy on its own sign-in, without an
     * inherited key or ADC switch, as the chat's agy route does. Null: agy is not installed.
     */
    @FunctionalInterface
    interface AgyUsage {
        AgyUsageResult read(boolean ownLogin) throws IOException, InterruptedException;
    }
    /** agy's exit code, standard output, and whether it stopped because interactive sign-in was required. */
    record AgyUsageResult(int exitCode, String stdout, boolean authRequired) {
        AgyUsageResult(int exitCode, String stdout) { this(exitCode, stdout, false); }
    }

    /** How long agy may take to report its quota; it is a status read, not a model turn. */
    static final long AGY_USAGE_TIMEOUT_SECONDS = 30;
    /** agy's exit code when it runs on a {@code GEMINI_API_KEY}, which has no account quota. */
    static final int AGY_NO_ACCOUNT_QUOTA_EXIT = 2;
    /** Shared backoff after an agy auth-required or timeout failure, so keyring blips are not hammered. */
    static final Duration AGY_AUTH_BACKOFF = Duration.ofMinutes(15);
    /**
     * GUI/browser env vars stripped from {@code agy -p /usage} so print mode never launches a browser
     * if silent keyring auth fails. {@code DBUS_SESSION_BUS_ADDRESS} and {@code XDG_RUNTIME_DIR} stay
     * intact so silent Linux Secret Service keyring lookup succeeds.
     */
    static final List<String> AGY_NON_INTERACTIVE_GUI_ENVIRONMENT = List.of("DISPLAY", "WAYLAND_DISPLAY", "BROWSER");
    private static final String AI_STUDIO_USAGE = "https://aistudio.google.com/usage";

    private static final int MAX_BYTES = 1024 * 1024;
    private static final Pattern UUID_SHAPE = Pattern.compile("[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}");
    private static final HttpClient HTTP =
            ai.kompile.cli.common.http.KompileHttpClient.sharedHttpClient(Duration.ofSeconds(5));
    private final Transport transport;
    private final NativeAuth nativeAuth;
    private final Clock clock;
    /** The Claude Code setup token a chat selected (its claude process runs on it); null on Claude Code's own login. */
    private final Function<ChatConfig, String> claudeRouteToken;
    /** The shared 429 backoff file ({@link UsageBackoff}); null: no backoff is shared. Resolved per lookup. */
    private final Supplier<Path> backoff;
    /** Claude account per OAuth token hash ("" = the profile is not readable with it), so the profile is read once per token. */
    private final Map<String, String> claudeAccounts;
    private final AgyUsage agyUsage;
    private static final Map<String, String> CLAUDE_ACCOUNTS = new ConcurrentHashMap<>();

    public VendorUsageService() {
        this(VendorUsageService::get, agent -> readNativeAuth(agent,
                Path.of(System.getProperty("user.home")), System::getenv), Clock.systemUTC(),
                ChatConfig::resolveClaudeCodeToken, UsageBackoff::defaultPath, CLAUDE_ACCOUNTS);
    }

    VendorUsageService(Transport transport, NativeAuth nativeAuth, Clock clock) {
        this(transport, nativeAuth, clock, config -> null);
    }

    VendorUsageService(Transport transport, NativeAuth nativeAuth, Clock clock,
                       Function<ChatConfig, String> claudeRouteToken) {
        this(transport, nativeAuth, clock, claudeRouteToken, () -> null, new ConcurrentHashMap<>());
    }

    VendorUsageService(Transport transport, NativeAuth nativeAuth, Clock clock,
                       Function<ChatConfig, String> claudeRouteToken, Supplier<Path> backoff,
                       Map<String, String> claudeAccounts) {
        this(transport, nativeAuth, clock, claudeRouteToken, backoff, claudeAccounts, VendorUsageService::runAgyUsage);
    }

    VendorUsageService(Transport transport, NativeAuth nativeAuth, Clock clock,
                       Function<ChatConfig, String> claudeRouteToken, Supplier<Path> backoff,
                       Map<String, String> claudeAccounts, AgyUsage agyUsage) {
        this.agyUsage = agyUsage;
        this.transport = transport;
        this.nativeAuth = nativeAuth;
        this.clock = clock;
        this.claudeRouteToken = claudeRouteToken;
        this.backoff = backoff;
        this.claudeAccounts = claudeAccounts;
    }

    /** {@code Vendor usage — <vendor>}, as {@link #fetch} heads its report. */
    public static String heading(ChatConfig config) {
        return "Vendor usage — " + vendorLabel(config) + "\n";
    }

    private static String vendorLabel(ChatConfig config) {
        String provider = config.getProvider() == null ? "" : config.getProvider().toLowerCase(Locale.ROOT);
        boolean passthrough = "passthrough".equals(config.getChatMode());
        String agent = passthrough ? config.getPassthroughAgent() : provider;
        agent = agent == null ? "" : agent.toLowerCase(Locale.ROOT);
        boolean claudeNative = passthrough ? "claude".equals(agent) : config.isClaudeCliNative() || "claude".equals(agent);
        if (agyRoute(config)) return "Antigravity (agy)";
        return claudeNative ? "Claude" : "codex".equals(agent) ? "OpenAI Codex" : ChatProviderRegistry.label(provider);
    }

    /** Whether {@code config}'s turns run on the agy CLI: the Gemini native/OAuth route, or agy passthrough. */
    public static boolean agyRoute(ChatConfig config) {
        if (config == null) return false;
        if ("passthrough".equals(config.getChatMode())) {
            String agent = config.getPassthroughAgent() == null ? "" : config.getPassthroughAgent().toLowerCase(Locale.ROOT);
            return "agy".equals(agent) || "antigravity".equals(agent);
        }
        return config.isAgyCliNative();
    }

    /**
     * A journaled reading as report lines: its plan, every window in {@link #fetch}'s format, and
     * when it was taken. Lines the live lookup shows beside the windows (credit balances) are not
     * journaled, so they are not shown.
     */
    public static String readingLines(QuotaReading reading) {
        List<String> lines = new ArrayList<>();
        if (reading.plan() != null && !reading.plan().isBlank()) lines.add("Subscription plan: " + reading.plan());
        for (QuotaReading.Window window : reading.windows()) {
            lines.add(window.id() + ": " + percent(window.usedPercent()) + "% used, "
                    + percent(100 - window.usedPercent()) + "% remaining"
                    + (window.resetsAt() == null ? " (reset not reported)" : "; resets " + window.resetsAt()));
        }
        lines.add("Fetched: " + reading.at() + " (vendor-reported, from Kompile's quota journal; not session token estimates)");
        return String.join("\n", lines);
    }

    public Report fetch(ChatConfig config) {
        return fetch(config, false);
    }

    /**
     * Explicit {@code /usage}: same as {@link #fetch(ChatConfig)}, except an earlier agy auth-failure
     * backoff may be retried once (e.g. right after {@code kompile auth login agy}), still strictly
     * non-interactively without ever launching a browser. HTTP 429 backoffs remain enforced.
     */
    public Report fetchExplicit(ChatConfig config) {
        return fetch(config, true);
    }

    private Report fetch(ChatConfig config, boolean explicit) {
        if (config == null) return unavailable("No chat provider is configured. Select a provider first.");
        String provider = config.getProvider() == null ? "" : config.getProvider().toLowerCase(Locale.ROOT);
        boolean passthrough = "passthrough".equals(config.getChatMode());
        String agent = passthrough ? config.getPassthroughAgent() : provider;
        if (agent == null) agent = "";
        agent = agent.toLowerCase(Locale.ROOT);
        boolean claudeNative = passthrough ? "claude".equals(agent)
                : config.isClaudeCliNative() || "claude".equals(agent);
        boolean codexNative = "codex".equals(agent);
        String heading = heading(config);
        try {
            // agy reads its own quota: it is the only holder of its sign-in.
            if (agyRoute(config)) return agy(config, heading, passthrough, explicit);
            // OpenCode's usage URL is fixed; its route's base URL is opencode serve's own, not the gateway.
            if (!passthrough && !"opencode".equals(provider) && !canonicalHost(config)) {
                return unavailable(heading + "Account usage is not queried for a custom/proxy endpoint. Check that endpoint's billing dashboard.");
            }
            if (claudeNative || codexNative) {
                // A chat on a selected setup token runs claude on that token: its quota is the
                // token's account, not Claude Code's own login on this machine.
                String setupToken = claudeNative && !passthrough ? claudeRouteToken.apply(config) : null;
                RequestAuth auth = setupToken != null && !setupToken.isBlank()
                        ? RequestAuth.oauth(setupToken, null, Map.of())
                        : nativeAuth.read(claudeNative ? "claude" : "codex");
                if (setupToken != null && !setupToken.isBlank()) heading = "Vendor usage — Claude (selected setup token)\n";
                if (auth == null) return unavailable(heading + "Native CLI usage credentials are unavailable here. Check "
                        + (claudeNative ? "/usage in Claude Code" : "/status in Codex") + "; OS-keychain-only logins are not read by Kompile.");
                return render(heading, claudeNative ? claude(auth) : codex(auth));
            }
            if (passthrough) return unavailable(heading + "This native agent does not expose an account-usage adapter. Check its vendor dashboard.");
            // Do not resolve (or refresh) credentials for providers without a usage endpoint.
            String guidance = switch (provider) {
                case "anthropic" -> "Anthropic does not expose remaining API credit through an inference API key. Check https://platform.claude.com/settings/billing . Subscription limits require the Claude Code login route.";
                case "gemini" -> "Gemini API quota/billing is managed in Google AI Studio or Cloud Console: https://aistudio.google.com/usage . It is not a Gemini subscription allowance.";
                case "groq" -> "Account usage is available at https://console.groq.com/settings/usage ; no balance endpoint is exposed through this chat adapter.";
                case "xai" -> "Account credits/usage are available at https://console.x.ai/ ; no balance endpoint is exposed through this chat adapter.";
                case "github-copilot" -> "Check https://github.com/settings/copilot for account quotas. The inference session token does not expose billing usage.";
                case "kompile", "kompile-local" -> "Local/Kompile serving has no remote vendor allowance. Use /stats for this session's token usage.";
                default -> null;
            };
            if (guidance != null) return unavailable(heading + guidance);
            if ("opencode".equals(provider)) {
                if (!openCodeKeyRoute(config)) {
                    return unavailable(heading + "OpenCode runs on its own login here, which Kompile does not read. "
                            + "Connect the key with /auth to show OpenCode Go usage, or check https://opencode.ai/console .");
                }
                RequestAuth auth = config.resolveRequestAuth();
                if (auth == null) return unavailable(heading + "No credential is selected for this provider. Use /auth.");
                return render(heading, openCodeGo(auth, config.getModel()));
            }
            if (!List.of("openai", "zai", "deepseek", "openrouter").contains(provider)) {
                return unavailable(heading + "This provider does not expose an account-usage adapter. Check its billing dashboard; /stats is session usage only.");
            }
            if ("zai".equals(provider) && config.getBaseUrl() != null
                    && config.getBaseUrl().replaceAll("/+$", "").equals(ZaiChatProvider.CREDITS_BASE_URL)) {
                return unavailable(heading + "Pay-as-you-go API credits: no supported balance endpoint. Check https://z.ai/manage-apikey/billing . Coding-plan quotas are separate from API credit.");
            }
            RequestAuth auth = config.resolveRequestAuth();
            if (auth == null) return unavailable(heading + "No credential is selected for this provider. Use /auth.");
            return switch (provider) {
                case "openai" -> auth.oauth() ? render(heading, codex(auth))
                        : unavailable(heading + "OpenAI does not expose remaining API credit through an inference API key. Check https://platform.openai.com/usage and https://platform.openai.com/settings/organization/billing/overview . ChatGPT/Codex 5-hour and weekly allowances require the OpenAI subscription login route.");
                case "zai" -> render(heading, zai(auth));
                case "deepseek" -> render(heading, deepseek(auth));
                case "openrouter" -> render(heading, openrouter(auth));
                default -> throw new IllegalStateException();
            };
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Report(Status.ERROR, heading + "Usage lookup cancelled.");
        } catch (RateLimited limited) {
            return new Report(Status.ERROR, heading + limited.getMessage(), null, limited.until);
        } catch (UsageFailure failure) {
            return new Report(Status.ERROR, heading + failure.getMessage());
        } catch (ChatConfig.AuthenticationException failure) {
            return new Report(Status.ERROR, heading + "Cannot resolve the selected account. Use /auth to sign in again; no other account was queried.");
        } catch (Exception failure) {
            // Neither HTTP bodies nor exception messages are safe to print: they can echo secrets.
            return new Report(Status.ERROR, heading + "Usage lookup failed (network, credentials, or invalid vendor response). No allowance was inferred; check the vendor dashboard.");
        }
    }

    private static boolean canonicalHost(ChatConfig config) {
        String base = config.getBaseUrl();
        if (base == null || base.isBlank()) return true;
        String expected = ChatProviderRegistry.defaultBaseUrl(config.routeProvider());
        if (expected == null) return false;
        URI uri = URI.create(base);
        return "https".equalsIgnoreCase(uri.getScheme()) && uri.getUserInfo() == null
                && (uri.getPort() == -1 || uri.getPort() == 443)
                && URI.create(expected).getHost().equalsIgnoreCase(uri.getHost());
    }

    private List<String> codex(RequestAuth auth) throws IOException, InterruptedException {
        Map<String, String> headers = bearer(auth);
        auth.headers().forEach((key, value) -> {
            if ("chatgpt-account-id".equalsIgnoreCase(key)) headers.put("ChatGPT-Account-Id", value);
        });
        JsonNode body = query("https://chatgpt.com/backend-api/wham/usage", headers);
        Sink lines = new Sink(UsageAccounts.OPENAI_CODEX,
                UsageAccounts.codexFromToken(auth.token(), headers.get("ChatGPT-Account-Id")));
        String plan = body.path("plan_type").asText("");
        if (plan.matches("[A-Za-z0-9_-]{1,40}")) lines.plan = plan;
        codexWindows(lines, body.path("rate_limit"), "");
        codexWindows(lines, body.path("code_review_rate_limit"), "Code review ");
        JsonNode credits = body.path("credits");
        if (credits.path("unlimited").asBoolean(false)) lines.add("Extra usage credits: unlimited");
        else addNumber(lines, "Extra usage credit balance", credits.get("balance"), " credits");
        if (!lines.isEmpty() && plan.matches("[A-Za-z0-9_-]{1,40}")) lines.add(0, "Subscription plan: " + plan);
        return lines;
    }

    /**
     * agy's quota groups and windows, from agy itself ({@link AgyUsage}). A chat that hands agy a
     * stored Gemini API key has no account quota, so agy is not asked. An auth-required or timeout
     * failure backs off background probes across every Kompile process via {@link UsageBackoff}, so
     * a temporary OS keyring timeout is never hammered; explicit {@code /usage} may retry once and
     * clears the backoff on success.
     */
    private Report agy(ChatConfig config, String heading, boolean passthrough, boolean explicit)
            throws IOException, InterruptedException {
        String key = passthrough ? null : config.effectiveCredentialName();
        if (key != null) {
            return unavailable(heading + "This chat hands agy the stored Gemini API key '" + key
                    + "', which has no account quota. Its usage is at " + AI_STUDIO_USAGE + " .");
        }
        String account = null;
        if (!passthrough) {
            try {
                account = QuotaSampler.agyAccount(config);
            } catch (IOException | RuntimeException unresolved) {
                // The reading stays unattributed rather than charged to a guessed account.
            }
        }
        Path backoffFile = backoff.get();
        String gate = backoffFile == null ? null
                : UsageBackoff.key("agy-usage", account != null ? account : (passthrough ? "passthrough" : "own"));
        Instant now = clock.instant();
        if (!explicit) {
            Instant blocked = UsageBackoff.blockedUntil(backoffFile, gate, now);
            if (blocked != null) {
                throw new RateLimited("agy quota lookup is paused after an authentication or timeout failure; "
                        + "Kompile will not probe agy again before " + blocked
                        + ". Run `kompile auth login agy` or `/usage` once signed in.", blocked);
            }
        }
        AgyUsageResult result;
        try {
            result = agyUsage.read(!passthrough);
        } catch (UsageFailure timeout) {
            Instant until = UsageBackoff.strike(backoffFile, gate, now, AGY_AUTH_BACKOFF);
            throw new RateLimited(timeout.getMessage() + " Kompile will not probe agy again in the background before "
                    + until + ".", until);
        }
        if (result == null) {
            return unavailable(heading + "The 'agy' CLI is not installed or not on PATH; install Antigravity and run `kompile auth login agy` once.");
        }
        if (result.authRequired()) {
            Instant until = UsageBackoff.strike(backoffFile, gate, now, AGY_AUTH_BACKOFF);
            throw new RateLimited("agy is not silently authenticated here (OS keyring unavailable or signed out); "
                    + "no browser was opened. Run `kompile auth login agy` (or `agy acp --login`) to sign in; "
                    + "Kompile will not probe agy again in the background before " + until + ".", until);
        }
        if (result.exitCode() == AGY_NO_ACCOUNT_QUOTA_EXIT) {
            UsageBackoff.clear(backoffFile, gate);
            return unavailable(heading + "agy runs on a GEMINI_API_KEY here, which has no account quota. Its usage is at "
                    + AI_STUDIO_USAGE + " .");
        }
        if (result.exitCode() != 0) {
            throw new UsageFailure("agy could not report its quota (exit " + result.exitCode()
                    + "). Run `agy -p /usage` to see why; no allowance was inferred.");
        }
        JsonNode body = result.stdout() == null || result.stdout().length() > MAX_BYTES ? null
                : JsonUtils.standardMapper().readTree(result.stdout());
        if (body == null || !"SUCCESS".equals(body.path("status").asText(""))) {
            throw new UsageFailure("agy did not report its quota. Run `agy -p /usage` to see why; no allowance was inferred.");
        }
        UsageBackoff.clear(backoffFile, gate);
        Sink lines = new Sink(UsageAccounts.GEMINI, account);
        for (JsonNode group : body.path("command").path("data").path("groups")) {
            String name = displayName(group.path("name").asText(""), "Models");
            for (JsonNode bucket : group.path("buckets")) {
                Double remaining = decimal(bucket.get("remaining_fraction"));
                if (remaining == null || remaining < 0 || remaining > 1) continue;
                String window = switch (bucket.path("window").asText("")) {
                    case "5h" -> "5-hour window";
                    case "weekly" -> "weekly window";
                    default -> displayName(bucket.path("name").asText(""), "window");
                };
                // agy reports a window nothing has drawn on yet with the epoch as its reset.
                Instant reset = iso(bucket.path("reset_time").asText(null));
                if (reset != null && reset.getEpochSecond() <= 0) reset = null;
                addWindow(lines, name + " " + window, (1 - remaining) * 100, reset);
            }
        }
        return render(heading, lines);
    }

    /** A vendor-supplied label as plain printable text, or {@code fallback}. */
    private static String displayName(String value, String fallback) {
        String clean = value == null ? "" : value.replaceAll("[^\\p{L}\\p{N} ()&.,+/-]", "").strip();
        if (clean.length() > 60) clean = clean.substring(0, 60).strip();
        return clean.isEmpty() ? fallback : clean;
    }

    /**
     * Applies the non-interactive environment for {@code agy -p /usage}: strips GUI browser-launch
     * variables and sets {@code CI=true} while preserving D-Bus/runtime variables needed for silent
     * OS keyring lookup.
     */
    static void applyNonInteractiveAgyEnvironment(Map<String, String> env, boolean ownLogin) {
        if (ownLogin) AgyCliClient.CREDENTIAL_ENVIRONMENT.forEach(env::remove);
        AGY_NON_INTERACTIVE_GUI_ENVIRONMENT.forEach(env::remove);
        env.put("CI", "true");
    }

    /** True when an agy stderr line indicates interactive OAuth sign-in is being requested. */
    static boolean isAgyAuthPromptLine(String line) {
        if (line == null || line.isBlank()) return false;
        String lower = line.toLowerCase(Locale.ROOT);
        return lower.contains("authentication required")
                || lower.contains("please visit the url to log in")
                || lower.contains("waiting for authentication")
                || lower.contains("paste the authorization code")
                || lower.contains("accounts.google.com/o/oauth2");
    }

    /**
     * {@code agy -p /usage --output-format json}, run strictly non-interactively in Kompile's
     * runtime directory. GUI browser-launcher env vars are stripped and stderr is watched so that if
     * silent keyring auth is unavailable and agy starts an OAuth prompt, the subprocess is terminated
     * immediately without opening a browser or waiting 60s. Stderr is never echoed to the user.
     */
    static AgyUsageResult runAgyUsage(boolean ownLogin) throws IOException, InterruptedException {
        String binary = SubprocessAgentRunner.resolveAgentBinary("agy");
        if (binary == null) return null;
        Path directory = KompileHome.runtimeDirectory().toPath().resolve("agy-usage");
        Files.createDirectories(directory);
        Path output = Files.createTempFile(directory, "usage-", ".json");
        try {
            ProcessBuilder builder = new ProcessBuilder(binary, "-p", "/usage", "--output-format", "json")
                    .directory(directory.toFile())
                    .redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")))
                    .redirectOutput(output.toFile());
            applyNonInteractiveAgyEnvironment(builder.environment(), ownLogin);
            Process process = builder.start();
            AtomicBoolean authRequired = new AtomicBoolean();
            Thread stderrWatcher = new Thread(() -> {
                try (BufferedReader err = new BufferedReader(
                        new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = err.readLine()) != null) {
                        if (isAgyAuthPromptLine(line) && authRequired.compareAndSet(false, true)) {
                            process.destroyForcibly();
                        }
                    }
                } catch (IOException ignored) {
                    // Process exited or was terminated.
                }
            }, "kompile-agy-usage-stderr");
            stderrWatcher.setDaemon(true);
            stderrWatcher.start();
            boolean finished = process.waitFor(AGY_USAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                stderrWatcher.join(1000);
                if (authRequired.get()) return new AgyUsageResult(1, "", true);
                throw new UsageFailure("agy did not report its quota within " + AGY_USAGE_TIMEOUT_SECONDS
                        + " s. Run `agy -p /usage` to see why; no allowance was inferred.");
            }
            stderrWatcher.join(1000);
            if (authRequired.get()) return new AgyUsageResult(1, "", true);
            if (Files.size(output) > MAX_BYTES) throw new IOException("Invalid usage response");
            return new AgyUsageResult(process.exitValue(), Files.readString(output));
        } finally {
            Files.deleteIfExists(output);
        }
    }

    private void codexWindows(List<String> lines, JsonNode limits, String prefix) {
        for (String field : List.of("primary_window", "secondary_window")) {
            JsonNode window = limits.path(field);
            Long seconds = integer(window.get("limit_window_seconds"));
            String label = seconds == null || seconds <= 0 ? field.replace('_', ' ')
                    : seconds % 86400 == 0 ? seconds / 86400 + "-day window"
                    : seconds % 3600 == 0 ? seconds / 3600 + "-hour window" : seconds + "-second window";
            Instant reset = epoch(window.get("reset_at"), false);
            Long after = integer(window.get("reset_after_seconds"));
            if (reset == null && after != null && after >= 0 && after <= 366L * 86400) reset = clock.instant().plusSeconds(after);
            addWindow(lines, prefix + label, window.get("used_percent"), reset);
        }
        if (limits.path("limit_reached").asBoolean(false)) lines.add(prefix + "Allowance exhausted.");
    }

    private List<String> claude(RequestAuth auth) throws IOException, InterruptedException {
        Map<String, String> headers = bearer(auth);
        headers.put("anthropic-beta", "oauth-2025-04-20");
        JsonNode body = query("https://api.anthropic.com/api/oauth/usage", headers);
        Sink lines = new Sink(UsageAccounts.CLAUDE, claudeAccount(headers, auth.token()));
        Map<String, String> windows = new LinkedHashMap<>();
        windows.put("five_hour", "5-hour window");
        windows.put("seven_day", "7-day window");
        windows.put("seven_day_opus", "7-day Opus window");
        windows.put("seven_day_sonnet", "7-day Sonnet window");
        windows.put("seven_day_oauth_apps", "7-day OAuth apps window");
        windows.forEach((field, label) -> {
            JsonNode window = body.path(field);
            addWindow(lines, label, window.get("utilization"), iso(window.path("resets_at").asText(null)));
        });
        JsonNode extra = body.path("extra_usage");
        if (extra.path("is_enabled").asBoolean(false)) {
            // These fields are vendor credits, not dollars; don't guess a currency conversion.
            addNumber(lines, "Extra usage spent", extra.get("used_credits"), " credits");
            addNumber(lines, "Extra usage monthly limit", extra.get("monthly_limit"), " credits");
            addWindow(lines, "Extra usage monthly", extra.get("utilization"), null);
        } else if (extra.path("is_enabled").isBoolean()) lines.add("Extra usage: disabled");
        return lines;
    }

    /**
     * The organization and account the OAuth token belongs to, from the profile Claude Code
     * itself reads with the same token ({@code {account:{uuid}, organization:{uuid}}}). Null when
     * the token may not read it (a setup token's scope) or the answer is not that shape: the
     * reading is still shown, only not attributed. A token belongs to one account for its whole
     * life, so the profile is read once per token: later readings reuse the answer, or the account
     * already recorded on a stored setup token ({@link ClaudeTokenAccounts}).
     */
    private String claudeAccount(Map<String, String> headers, String token) throws InterruptedException {
        String hash = HashUtils.sha256Hex(token);
        String known = claudeAccounts.get(hash);
        if (known != null) return known.isEmpty() ? null : known;
        String recorded = ClaudeTokenAccounts.of(token);
        if (recorded != null) {
            claudeAccounts.put(hash, recorded);
            return recorded;
        }
        try {
            JsonNode profile = query("https://api.anthropic.com/api/oauth/profile", headers);
            String organization = profile.path("organization").path("uuid").asText("");
            String account = profile.path("account").path("uuid").asText("");
            String answer = UUID_SHAPE.matcher(organization).matches() && UUID_SHAPE.matcher(account).matches()
                    ? UsageAccounts.claude(organization, account) : null;
            claudeAccounts.put(hash, answer == null ? "" : answer);
            return answer;
        } catch (RateLimited limited) {
            return null; // Not an answer: a later reading asks again.
        } catch (UsageFailure refused) {
            claudeAccounts.put(hash, ""); // The token may not read the profile (a setup token's scope).
            return null;
        } catch (IOException unreadable) {
            return null;
        }
    }

    private List<String> zai(RequestAuth auth) throws IOException, InterruptedException {
        JsonNode body = query("https://api.z.ai/api/monitor/usage/quota/limit", Map.of("Authorization", auth.token()));
        if (body.path("success").isBoolean() && !body.path("success").asBoolean()
                || body.has("code") && body.path("code").asInt() != 200) {
            throw new UsageFailure("Z.AI rejected the usage query. Check the selected key/plan and vendor dashboard.");
        }
        Sink lines = new Sink("zai", UsageAccounts.apiKey("zai", auth.token()));
        // The plan tier (lite/pro/max), per Z.AI's own harness (zai-org/ZCode docs/bigmodel-coding-plan-usage-quota.md).
        String level = body.path("data").path("level").asText("");
        if (level.matches("[A-Za-z0-9_-]{1,40}")) lines.plan = level;
        for (JsonNode limit : body.path("data").path("limits")) {
            String type = limit.path("type").asText();
            String label = switch (type) {
                case "TOKENS_LIMIT" -> "Coding plan token quota";
                case "CREDIT_LIMIT" -> "Coding plan credit quota";
                case "TIME_LIMIT" -> "MCP/search quota";
                default -> null;
            };
            if (label == null) continue;
            // Vendor units (Z.AI's own harness, zai-org/ZCode): 1=day, 3=hour, 5=month, 6=week.
            // TOKENS_LIMIT 3/5 is the 5-hour pool, TOKENS_LIMIT 6/1 the weekly, TIME_LIMIT 5/1 the monthly MCP pool.
            int unit = limit.path("unit").asInt(-1);
            Long count = integer(limit.get("number"));
            if (unit == 5 && Long.valueOf(1).equals(count) && "TIME_LIMIT".equals(type)) label += " (monthly)";
            else if (count != null && count > 0) {
                String period = switch (unit) {
                    case 1 -> "day";
                    case 3 -> "hour";
                    case 5 -> "month";
                    case 6 -> "week";
                    default -> null;
                };
                if (period != null) label += " (" + count + " " + period + (count == 1 ? "" : "s") + ")";
            }
            Double used = decimal(limit.get("currentValue"));
            Double total = decimal(limit.get("usage"));
            Double remaining = decimal(limit.get("remaining"));
            if (total != null && remaining != null && total >= 0 && remaining >= 0 && remaining <= total) {
                used = used == null ? total - remaining : Math.max(used, total - remaining);
            }
            Double percentage = decimal(limit.get("percentage"));
            if (used != null && total != null && used >= 0 && total >= 0) {
                lines.add(label + ": " + number(used) + " / " + number(total) + " used");
                if (total > 0) percentage = Math.min(100, 100 * used / total);
            }
            JsonNode percent = percentage == null ? null : JsonUtils.standardMapper().valueToTree(percentage);
            addWindow(lines, label, percent, epoch(limit.get("nextResetTime"), true));
        }
        addUnread(lines, "Z.AI", zaiUnreadFields(body));
        return lines;
    }

    /** Vendor tag of OpenCode Go readings and of the requests charged to its allowance. */
    public static final String OPENCODE_GO = "opencode-go";
    private static final String OPENCODE_GO_USAGE = "https://opencode.ai/inference/go/v1/usage";
    private static final List<String[]> OPENCODE_GO_METERS = List.of(
            new String[] {"rolling", "OpenCode Go 5-hour limit"},
            new String[] {"weekly", "OpenCode Go weekly limit"},
            new String[] {"monthly", "OpenCode Go monthly allowance"});

    /**
     * Whether this chat's OpenCode turns run on a Kompile-managed API key: the one
     * OpenCodeServeClient injects into opencode serve. On OpenCode's own login, the key
     * that is billed is OpenCode's, and Kompile does not read it.
     */
    public static boolean openCodeKeyRoute(ChatConfig config) {
        return config != null && "opencode".equalsIgnoreCase(config.getProvider())
                && "api-key".equalsIgnoreCase(config.getAuthenticationMethod());
    }

    /**
     * OpenCode Go's meters (https://opencode.ai/docs/go/#usage). {@code rolling} is the 5-hour
     * limit (20% of the monthly allowance), {@code weekly} is 50% of it and resets Monday
     * 00:00 UTC, and {@code monthly}. Each is {status ok|rate-limited, percent 0-100, resetsAt}.
     * They cover {@code opencode-go/} models only: {@code opencode/} models bill the Console
     * balance, which has no API.
     */
    private List<String> openCodeGo(RequestAuth auth, String model) throws IOException, InterruptedException {
        JsonNode body = query(OPENCODE_GO_USAGE, bearer(auth));
        // A key works in one workspace, and no documented response returns a workspace id.
        Sink lines = new Sink(OPENCODE_GO, UsageAccounts.apiKey(OPENCODE_GO, auth.token()));
        JsonNode usage = body.path("usage");
        for (String[] meter : OPENCODE_GO_METERS) {
            JsonNode node = usage.path(meter[0]);
            if (!node.isObject()) continue;
            addWindow(lines, meter[1], node.get("percent"), iso(node.path("resetsAt").asText(null)));
            if ("rate-limited".equals(node.path("status").asText())) {
                lines.add(meter[1] + ": limit reached. Requests wait for the reset unless Extra Usage is on.");
            }
        }
        if (!lines.isEmpty() && model != null && model.toLowerCase(Locale.ROOT).startsWith("opencode/")) {
            lines.add("The selected " + model + " bills the Console credit balance (no usage API), "
                    + "not this allowance; opencode-go/ models draw from it.");
        }
        addUnread(lines, "OpenCode", openCodeGoUnreadFields(body));
        return lines;
    }

    private static final Set<String> OPENCODE_GO_METER_FIELDS = Set.of("status", "percent", "resetsAt");

    /** OpenCode Go usage field names (never values) outside the documented shape. */
    static Set<String> openCodeGoUnreadFields(JsonNode body) {
        Set<String> unread = new TreeSet<>();
        collectUnread(body, "", Set.of("usage"), unread);
        JsonNode usage = body.path("usage");
        collectUnread(usage, "usage.", Set.of("rolling", "weekly", "monthly"), unread);
        for (String[] meter : OPENCODE_GO_METERS) {
            collectUnread(usage.path(meter[0]), "usage." + meter[0] + ".", OPENCODE_GO_METER_FIELDS, unread);
        }
        return unread;
    }

    /** Only beside real readings: a field list alone must not turn "no usage reported" into a report. */
    private static void addUnread(List<String> lines, String vendor, Set<String> unread) {
        if (!unread.isEmpty() && !lines.isEmpty()) {
            lines.add("Fields " + vendor + " returned that Kompile does not read yet: " + String.join(", ", unread));
        }
    }

    private static final Set<String> ZAI_ENVELOPE_FIELDS = Set.of("code", "msg", "success", "data");
    private static final Set<String> ZAI_DATA_FIELDS = Set.of("level", "limits");
    private static final Set<String> ZAI_LIMIT_FIELDS = Set.of("type", "unit", "number", "usage", "currentValue",
            "remaining", "percentage", "nextResetTime", "usageDetails");
    private static final Pattern FIELD_NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    /**
     * The quota response's field names (never values) outside the documented shape, as dotted paths.
     * Z.AI documents no account id for an API key; this shows whether the response carries one.
     */
    static Set<String> zaiUnreadFields(JsonNode body) {
        Set<String> unread = new TreeSet<>();
        collectUnread(body, "", ZAI_ENVELOPE_FIELDS, unread);
        JsonNode data = body.path("data");
        collectUnread(data, "data.", ZAI_DATA_FIELDS, unread);
        for (JsonNode limit : data.path("limits")) collectUnread(limit, "data.limits[].", ZAI_LIMIT_FIELDS, unread);
        return unread;
    }

    private static void collectUnread(JsonNode node, String prefix, Set<String> known, Set<String> out) {
        if (!node.isObject()) return;
        node.fieldNames().forEachRemaining(name -> {
            if (!known.contains(name)) out.add(prefix + (FIELD_NAME.matcher(name).matches() ? name : "<unprintable name>"));
        });
    }

    private List<String> deepseek(RequestAuth auth) throws IOException, InterruptedException {
        JsonNode body = query("https://api.deepseek.com/user/balance", bearer(auth));
        List<String> lines = new ArrayList<>();
        for (JsonNode balance : body.path("balance_infos")) {
            String currency = balance.path("currency").asText();
            if (!List.of("USD", "CNY").contains(currency)) continue;
            addNumber(lines, "Available balance", balance.get("total_balance"), " " + currency);
            addNumber(lines, "Granted balance", balance.get("granted_balance"), " " + currency);
            addNumber(lines, "Topped-up balance", balance.get("topped_up_balance"), " " + currency);
        }
        if (body.path("is_available").isBoolean()) lines.add("API balance sufficient: " + body.path("is_available").asBoolean());
        return lines;
    }

    private List<String> openrouter(RequestAuth auth) throws IOException, InterruptedException {
        JsonNode body = query("https://openrouter.ai/api/v1/key", bearer(auth)).path("data");
        // The budget is the key's own, so the key is what its quota belongs to.
        Sink lines = new Sink("openrouter", UsageAccounts.apiKey("openrouter", auth.token()));
        Double limit = decimal(body.get("limit"));
        Double remaining = decimal(body.get("limit_remaining"));
        if (limit != null && remaining != null && limit > 0 && remaining >= 0 && remaining <= limit) {
            lines.window("Key budget", 100 * (limit - remaining) / limit, null);
        }
        addNumber(lines, "This key: remaining budget (not account balance)", body.get("limit_remaining"), " USD");
        addNumber(lines, "This key: spend", body.get("usage"), " USD");
        addNumber(lines, "This key: daily spend", body.get("usage_daily"), " USD");
        addNumber(lines, "This key: weekly spend", body.get("usage_weekly"), " USD");
        addNumber(lines, "This key: monthly spend", body.get("usage_monthly"), " USD");
        if (body.has("limit") && body.path("limit").isNull()) lines.add("This key has no configured spending cap (not unlimited account credit).");
        if (!lines.isEmpty()) lines.add("Account credit balance requires a separate management key; see https://openrouter.ai/settings/credits .");
        return lines;
    }

    /**
     * One GET. A 429 backs this endpoint off for this credential in every Kompile process
     * ({@link UsageBackoff}); while it is backed off nothing is sent, so a rate limit is not
     * prolonged by the chats, workers and {@code /usage} commands sharing the login.
     */
    private JsonNode query(String url, Map<String, String> headers) throws IOException, InterruptedException {
        URI uri = URI.create(url);
        Path file = backoff.get();
        String gate = file == null ? null : UsageBackoff.key(uri.getHost(), headers.get("Authorization"));
        Instant now = clock.instant();
        Instant blocked = UsageBackoff.blockedUntil(file, gate, now);
        if (blocked != null) {
            throw new RateLimited("Vendor usage lookup is rate-limited (HTTP 429); Kompile is not querying it again before "
                    + blocked + ".", blocked);
        }
        Response response = transport.get(uri, headers);
        if (response.status() == 429) {
            Instant until = UsageBackoff.strike(file, gate, now, response.retryAfter());
            throw new RateLimited("Usage query failed (HTTP 429). Vendor usage lookup is rate-limited"
                    + (response.retryAfter() != null ? " (Retry-After " + response.retryAfter().toSeconds() + "s)" : "")
                    + "; Kompile will not query it again before " + until + ".", until);
        }
        if (response.status() >= 200 && response.status() < 300) UsageBackoff.clear(file, gate);
        if (response.status() < 200 || response.status() >= 300) {
            String note = switch (response.status()) {
                case 401 -> " Sign in again with this provider; the usage credential was rejected.";
                case 403 -> " This account/key lacks permission to read vendor usage.";
                case 429 -> " Vendor usage lookup is rate-limited; try again later.";
                default -> " Check the vendor dashboard; no allowance was inferred.";
            };
            throw new UsageFailure("Usage query failed (HTTP " + response.status() + ")." + note);
        }
        if (response.body() == null || response.body().length() > MAX_BYTES) throw new IOException("Invalid usage response");
        JsonNode body = JsonUtils.standardMapper().readTree(response.body());
        if (body == null || !body.isObject() || body.hasNonNull("error")) throw new IOException("Invalid usage response");
        return body;
    }

    private Report render(String heading, List<String> lines) {
        if (lines.isEmpty()) return unavailable(heading + "The vendor returned no recognized usage figures. Check its dashboard; missing values are not zero or unlimited.");
        Instant now = clock.instant();
        QuotaReading reading = lines instanceof Sink sink && !sink.windows.isEmpty()
                ? new QuotaReading(now, sink.vendor, null, sink.account, sink.plan, sink.windows) : null;
        return new Report(Status.AVAILABLE, heading + String.join("\n", lines) + "\nFetched: " + now
                + " (vendor-reported; not session token estimates)", reading);
    }

    /**
     * An adapter's text lines plus the same windows as numbers, the plan and the account the
     * reading belongs to ({@link UsageAccounts}); {@link #addWindow} fills the windows.
     */
    private static final class Sink extends ArrayList<String> {
        final String vendor;
        final String account;
        final List<QuotaReading.Window> windows = new ArrayList<>();
        String plan;

        Sink(String vendor, String account) {
            this.vendor = vendor;
            this.account = account;
        }

        void window(String id, double used, Instant reset) {
            if (Double.isFinite(used) && used >= 0 && used <= 100) windows.add(new QuotaReading.Window(id, used, reset));
        }
    }

    private static Report unavailable(String text) { return new Report(Status.UNAVAILABLE, text); }
    private static Map<String, String> bearer(RequestAuth auth) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + auth.token());
        return headers;
    }
    private static void addNumber(List<String> lines, String label, JsonNode node, String suffix) {
        Double value = decimal(node);
        if (value != null && value >= 0) lines.add(label + ": " + number(value) + suffix);
    }
    private static void addWindow(List<String> lines, String label, JsonNode node, Instant reset) {
        Double used = decimal(node);
        if (used != null) addWindow(lines, label, (double) used, reset);
    }
    private static void addWindow(List<String> lines, String label, double used, Instant reset) {
        if (!Double.isFinite(used) || used < 0 || used > 100) return;
        if (lines instanceof Sink sink) sink.window(label, used, reset);
        lines.add(label + ": " + percent(used) + "% used, " + percent(100 - used) + "% remaining"
                + (reset == null ? " (reset not reported)" : "; resets " + reset));
    }
    private static Double decimal(JsonNode node) {
        if (node == null || (!node.isNumber() && !node.isTextual())) return null;
        try {
            double value = Double.parseDouble(node.asText());
            return Double.isFinite(value) ? value : null;
        } catch (NumberFormatException invalid) { return null; }
    }
    private static Long integer(JsonNode node) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong()) return null;
        return node.longValue();
    }
    private static String number(double value) {
        return java.math.BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }
    private static String percent(double value) {
        return java.math.BigDecimal.valueOf(value).setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }
    private static Instant epoch(JsonNode node, boolean millis) {
        Long value = integer(node);
        if (value == null || value <= 0) return null;
        try { return millis ? Instant.ofEpochMilli(value) : Instant.ofEpochSecond(value); }
        catch (java.time.DateTimeException invalid) { return null; }
    }
    private static Instant iso(String value) {
        try { return value == null ? null : Instant.parse(value); }
        catch (java.time.DateTimeException invalid) { return null; }
    }

    static Response get(URI uri, Map<String, String> headers) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json").header("User-Agent", "kompile/usage").GET();
        headers.forEach(request::header);
        var pending = HTTP.sendAsync(request.build(), info -> new HttpResponse.BodySubscriber<byte[]>() {
            private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
            private java.util.concurrent.Flow.Subscription subscription;
            private long received;
            private boolean failed;
            public java.util.concurrent.CompletionStage<byte[]> getBody() { return delegate.getBody(); }
            public void onSubscribe(java.util.concurrent.Flow.Subscription value) {
                subscription = value;
                delegate.onSubscribe(value);
            }
            public void onNext(List<java.nio.ByteBuffer> buffers) {
                if (failed) return;
                for (var buffer : buffers) received += buffer.remaining();
                if (received > MAX_BYTES) {
                    failed = true;
                    subscription.cancel();
                    delegate.onError(new IOException("Usage response too large"));
                } else delegate.onNext(buffers);
            }
            public void onError(Throwable failure) { if (!failed) delegate.onError(failure); }
            public void onComplete() { if (!failed) delegate.onComplete(); }
        });
        try {
            // Bound the complete body, not only the connection/response headers.
            HttpResponse<byte[]> response = pending.get(10, java.util.concurrent.TimeUnit.SECONDS);
            return new Response(response.statusCode(), new String(response.body(), java.nio.charset.StandardCharsets.UTF_8),
                    retryAfter(response.headers().firstValue("Retry-After").orElse(null), Instant.now()));
        } catch (java.util.concurrent.TimeoutException timeout) {
            pending.cancel(true);
            throw new IOException("Usage lookup timed out");
        } catch (java.util.concurrent.ExecutionException failed) {
            throw new IOException("Usage lookup failed");
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            throw interrupted;
        }
    }

    /** Usage-only read of the native CLI's file store. Never changes login or imports secrets. */
    static RequestAuth readNativeAuth(String agent, Path home, Function<String, String> env) throws IOException {
        String root = env.apply("claude".equals(agent) ? "CLAUDE_CONFIG_DIR" : "CODEX_HOME");
        Path directory = root == null || root.isBlank() ? home.resolve("claude".equals(agent) ? ".claude" : ".codex") : Path.of(root);
        Path path = directory.resolve("claude".equals(agent) ? ".credentials.json" : "auth.json");
        if (!Files.isRegularFile(path)) return null;
        if (Files.size(path) > MAX_BYTES) throw new IOException("Invalid native usage credential");
        JsonNode body = JsonUtils.standardMapper().readTree(Files.readString(path));
        JsonNode credentials = body.path("claude".equals(agent) ? "claudeAiOauth" : "tokens");
        String token = credentials.path("claude".equals(agent) ? "accessToken" : "access_token").asText("");
        if (token.isBlank()) return null;
        Long expires = integer(credentials.get("expiresAt"));
        if (expires != null && expires <= System.currentTimeMillis()) throw new UsageFailure("Native usage credential expired. Open the vendor CLI to renew its login.");
        Map<String, String> headers = new LinkedHashMap<>();
        if ("codex".equals(agent)) {
            String account = credentials.path("account_id").asText("");
            if (account.isBlank()) {
                try {
                    String[] jwt = token.split("\\.");
                    account = JsonUtils.standardMapper().readTree(Base64.getUrlDecoder().decode(jwt[1]))
                            .path("https://api.openai.com/auth").path("chatgpt_account_id").asText("");
                } catch (Exception invalid) { throw new IOException("Invalid native usage credential"); }
            }
            if (account.isBlank()) throw new IOException("Missing native account identity");
            headers.put("ChatGPT-Account-Id", account);
        }
        return RequestAuth.oauth(token, null, headers);
    }

    /** RFC 9110 {@code Retry-After}: delay-seconds or an HTTP-date; null when absent, past or malformed. */
    static Duration retryAfter(String value, Instant now) {
        if (value == null || value.isBlank()) return null;
        String trimmed = value.trim();
        if (trimmed.matches("[0-9]{1,9}")) {
            long seconds = Long.parseLong(trimmed);
            return seconds > 0 ? Duration.ofSeconds(seconds) : null;
        }
        try {
            Instant at = java.time.ZonedDateTime.parse(trimmed, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return at.isAfter(now) ? Duration.between(now, at) : null;
        } catch (java.time.DateTimeException malformed) {
            return null;
        }
    }

    private static class UsageFailure extends IOException {
        UsageFailure(String message) { super(message); }
    }

    /** The vendor rate-limited usage lookups for this credential; none is sent before {@code until}. */
    private static final class RateLimited extends UsageFailure {
        final Instant until;
        RateLimited(String message, Instant until) {
            super(message);
            this.until = until;
        }
    }
}

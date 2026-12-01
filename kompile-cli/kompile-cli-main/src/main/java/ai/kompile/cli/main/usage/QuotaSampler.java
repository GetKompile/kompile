/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.NativeCliAuth;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow.RequestAuth;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.VendorUsageService;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Takes quota readings while chats run: the chat loop calls {@link #sample} at each user message
 * and model switch, workers when their route is known. The vendor lookup runs on one background
 * thread, never on the model call path, and a route is read at most once per {@link #spacing}
 * across every Kompile process (the readings file is the shared record); a Claude account at most
 * once per {@link #CLAUDE_SPACING} by any route, and an agy account at most once per
 * {@link #AGY_SPACING}. A vendor 429 or agy auth/timeout failure backs the lookup off in every
 * process ({@link UsageBackoff}, applied by {@link VendorUsageService}, which runs {@code agy -p /usage}
 * strictly non-interactively with GUI browser variables stripped and an immediate stderr kill-switch
 * if sign-in is requested).
 *
 * <p>The account a route's requests are charged to is reported to {@code accountSink} for routes
 * whose credential names it (ChatGPT/Codex claims, a Z.AI or OpenRouter key, the Google login an agy
 * route was signed in with, the key OpenCode's own login stored). A Claude Code route
 * reports none here: its requests are attributed from the session's own log
 * ({@link ClaudeSessionOwner}), which follows the credential the claude process really used.</p>
 */
public final class QuotaSampler {
    public static final Duration SPACING = Duration.ofSeconds(30);
    /**
     * Claude's usage endpoint rate-limits per login, and every claude process on the login polls it
     * too: its readings are spaced wider, per account (see {@link #spacing}).
     */
    static final Duration CLAUDE_SPACING = Duration.ofMinutes(3);
    /**
     * agy reports quota by launching a short-lived {@code agy -p /usage} subprocess (strictly
     * non-interactive, never opening a browser) and returns high-precision fractional percentages:
     * spacing it to 5 minutes per account avoids OS keyring contention while still feeding
     * {@link QuotaRates} accurate points.
     */
    static final Duration AGY_SPACING = Duration.ofMinutes(5);
    /** {@code /usage} shows a reading this fresh instead of querying the vendor again. */
    static final Duration USAGE_REUSE = Duration.ofSeconds(60);
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "kompile-quota-sampler");
        thread.setDaemon(true);
        return thread;
    });
    /** The shared sampler resolves the readings file per call (the Kompile home can be redirected). */
    private static final QuotaSampler SHARED = new QuotaSampler(new VendorUsageService(), null, Clock.systemUTC());

    private final Function<ChatConfig, VendorUsageService.Report> lookup;
    private final Function<ChatConfig, VendorUsageService.Report> explicitLookup;
    private final Path journal;
    private final Clock clock;
    /** Last attempt per route in this process, successful or not, so a failing lookup is not retried per message. */
    private final Map<String, Instant> attempted = new ConcurrentHashMap<>();
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    QuotaSampler(VendorUsageService service, Path journal, Clock clock) {
        this(config -> service.fetch(config), config -> service.fetchExplicit(config), journal, clock);
    }

    private QuotaSampler(Function<ChatConfig, VendorUsageService.Report> lookup,
                         Function<ChatConfig, VendorUsageService.Report> explicitLookup,
                         Path journal, Clock clock) {
        this.lookup = lookup;
        this.explicitLookup = explicitLookup;
        this.journal = journal;
        this.clock = clock;
    }

    /** A sampler whose vendor lookup is {@code lookup} (tests). */
    static QuotaSampler withLookup(Function<ChatConfig, VendorUsageService.Report> lookup, Path journal, Clock clock) {
        return new QuotaSampler(lookup, lookup, journal, clock);
    }

    /** How long readings of {@code vendor}'s quota are spaced per route and per account. */
    static Duration spacing(String vendor) {
        if (UsageAccounts.CLAUDE.equals(vendor)) return CLAUDE_SPACING;
        if (UsageAccounts.GEMINI.equals(vendor)) return AGY_SPACING;
        return SPACING;
    }

    /**
     * The {@code /usage} report for {@code config}'s route. A reading taken within
     * {@link #USAGE_REUSE} (by any process) is shown instead of querying the vendor; a live reading
     * is journaled like any other; and when the vendor rate-limits the lookup, the newest journaled
     * reading is shown with the time it was taken. Synchronous.
     */
    public static VendorUsageService.Report usageReport(ChatConfig config) {
        return SHARED.report(config);
    }

    VendorUsageService.Report report(ChatConfig config) {
        String vendor = config == null ? null : vendor(config);
        String route = vendor == null ? null : route(config, vendor);
        if (route == null) return explicitLookup.apply(config);
        Path journal = this.journal != null ? this.journal : QuotaReadingJournal.defaultPath();
        Instant now = clock.instant();
        String knownAccount = knownAccount(config, vendor);
        QuotaReading fresh = latestFor(journal, route, knownAccount);
        if (fresh != null && fresh.at().plus(USAGE_REUSE).isAfter(now)) {
            return new VendorUsageService.Report(VendorUsageService.Status.AVAILABLE,
                    VendorUsageService.heading(config) + VendorUsageService.readingLines(fresh)
                            + "\nReused: taken " + Duration.between(fresh.at(), now).toSeconds()
                            + "s ago; Kompile queries a vendor's usage at most once per " + USAGE_REUSE.toSeconds() + "s for /usage.",
                    fresh);
        }
        attempted.put(route, now);
        VendorUsageService.Report live = explicitLookup.apply(config);
        if (live == null) return null;
        if (live.reading() != null) {
            QuotaReading stamped = live.reading();
            try {
                stamped = journalReading(config, route, live.reading(), journal);
            } catch (IOException | RuntimeException unjournaled) {
                // The report is still shown; only the rate history misses it.
            }
            return new VendorUsageService.Report(live.status(), live.text(), stamped, live.retryAt());
        }
        QuotaReading last = live.retryAt() == null ? null : latestFor(journal, route, knownAccount);
        if (last == null) return live;
        return new VendorUsageService.Report(VendorUsageService.Status.AVAILABLE,
                live.text() + "\nNewest reading on this machine, taken " + last.at() + ":\n"
                        + VendorUsageService.readingLines(last), last, live.retryAt());
    }

    /**
     * The newest reading for {@code route}, or a newer one another route took of the same account:
     * routes sharing a login share its quota.
     */
    static QuotaReading latestFor(Path journal, String route) {
        return latestFor(journal, route, null);
    }

    static QuotaReading latestFor(Path journal, String route, String knownAccount) {
        QuotaReading own = QuotaReadingJournal.latest(journal, route);
        String account = knownAccount != null ? knownAccount : (own == null ? null : own.account());
        if (account == null) return own;
        Instant floor = own == null ? null : own.at();
        QuotaReading shared = QuotaReadingJournal.latestOfAccount(journal, account, floor);
        if (own == null) return shared;
        return shared != null && shared.at().isAfter(own.at()) ? shared : own;
    }

    /** Asynchronous; never throws. A null {@code accountSink} only records the reading. */
    public static void sample(ChatConfig config, Consumer<String> accountSink) {
        sample(config, accountSink, null);
    }

    /**
     * As {@link #sample(ChatConfig, Consumer)}, and hands {@code readingSink} the route's newest
     * reading — this lookup's, or the one another process took within {@link #SPACING} — so the
     * live chat can show the quota it is spending. For agy this only reuses journaled readings.
     */
    public static void sample(ChatConfig config, Consumer<String> accountSink, Consumer<QuotaReading> readingSink) {
        if (config == null) return;
        try {
            EXECUTOR.execute(() -> SHARED.sampleNow(config, accountSink, readingSink));
        } catch (RuntimeException rejected) {
            // Accounting must never disturb the chat.
        }
    }

    /** The vendor tag of a route with a quota adapter, or null. */
    static String vendor(ChatConfig config) {
        String provider = lower(config.getProvider());
        boolean passthrough = "passthrough".equals(config.getChatMode());
        String agent = passthrough ? lower(config.getPassthroughAgent()) : provider;
        if (passthrough ? "claude".equals(agent) : config.isClaudeCliNative() || "claude".equals(agent)) {
            return UsageAccounts.CLAUDE;
        }
        if ("codex".equals(agent)) return UsageAccounts.OPENAI_CODEX;
        // agy reports its own quota windows; its account is the Google login (UsageAccounts.agyLogin).
        if (VendorUsageService.agyRoute(config)) return UsageAccounts.GEMINI;
        if (passthrough) return null;
        return switch (provider) {
            case "openai" -> "oauth".equalsIgnoreCase(config.getAuthenticationMethod()) ? UsageAccounts.OPENAI_CODEX : null;
            case "zai", "openrouter" -> provider;
            // Only opencode-go/ models draw from the Go allowance; opencode/ models bill the Console balance.
            case "opencode" -> VendorUsageService.openCodeKeyRoute(config)
                    && lower(config.getModel()).startsWith(VendorUsageService.OPENCODE_GO + "/")
                    ? VendorUsageService.OPENCODE_GO : null;
            default -> null;
        };
    }

    /**
     * The account an agy turn bills. On {@code oauth} with a stored Gemini credential agy runs
     * on that credential ({@link ChatConfig#resolveAgyLogin()}): a Google login is its account,
     * an API key is keyed like any key route. On agy's own login it is the Google login
     * {@code kompile auth login agy} stored for the Gemini vendor, when that is the account agy
     * has active. Only stored identity metadata (or the key's hash) is used, never a token.
     */
    public static String agyAccount(ChatConfig config) throws IOException {
        CredentialStore store = CredentialStore.create();
        String provider = config.credentialProvider();
        if (provider == null) return null;
        String handed = config.effectiveCredentialName();
        if (handed != null) {
            ManagedCredential stored = store.read(provider, handed);
            if (stored == null) return null;
            return stored.isApiKey() ? UsageAccounts.apiKey(UsageAccounts.GEMINI, stored.getKey())
                    : UsageAccounts.agyLogin(stored, null);
        }
        ManagedCredential recorded = store.read(provider);
        return UsageAccounts.agyLogin(recorded, NativeCliAuth.agyActiveAccount());
    }

    /**
     * OpenCode on its own login: the API key {@code opencode auth login} stored for the model's
     * provider ({@code opencode-go/…} is {@code opencode-go}) is the account, keyed exactly as the
     * route that hands opencode a Kompile-stored key. Null for a non-key login (OAuth) or no entry.
     * The key is only hashed, never stored.
     */
    static String openCodeOwnKey(String model, Path authFile) {
        int slash = model == null ? -1 : model.indexOf('/');
        if (slash <= 0 || authFile == null || !Files.isRegularFile(authFile)) return null;
        try {
            JsonNode entry = JsonUtils.standardMapper().readTree(Files.readString(authFile))
                    .path(lower(model.substring(0, slash)));
            if (!"api".equals(entry.path("type").asText())) return null;
            return UsageAccounts.apiKey(lower(model.substring(0, slash)), entry.path("key").asText(null));
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    /** OpenCode's {@code auth.json}: its data directory as OpenCode resolves it, or null. */
    static Path openCodeAuthFile() {
        Path home = Path.of(System.getProperty("user.home"));
        List<Path> candidates = new ArrayList<>();
        String xdg = System.getenv("XDG_DATA_HOME");
        if (xdg != null && !xdg.isBlank()) candidates.add(Path.of(xdg, "opencode", "auth.json"));
        candidates.add(home.resolve(".local").resolve("share").resolve("opencode").resolve("auth.json"));
        candidates.add(home.resolve("Library").resolve("Application Support").resolve("opencode").resolve("auth.json"));
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) candidates.add(Path.of(localAppData, "opencode", "auth.json"));
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate)) return candidate;
        }
        return null;
    }

    /** Readings are spaced per route: provider, login method and selected credential (hashed, never stored raw). */
    static String route(ChatConfig config, String vendor) {
        String credential;
        try {
            credential = config.getCredentialName();
        } catch (RuntimeException unresolved) {
            credential = null;
        }
        return UsageAccounts.key("route", "", vendor, lower(config.getProvider()), lower(config.getChatMode()),
                lower(config.getPassthroughAgent()), lower(config.getAuthenticationMethod()),
                credential == null ? "" : credential, config.getBaseUrl() == null ? "" : config.getBaseUrl());
    }

    /**
     * Synchronously: a reading of {@code config}'s route taken now and journaled to {@code journal}
     * (null: the default file), or the newest one another process took within {@link #SPACING};
     * null when the vendor reported none. For a report that shows a plan key never read.
     * Like automatic sampling, this only reuses journaled readings for agy.
     */
    static QuotaReading readNow(ChatConfig config, Path journal) {
        QuotaReading[] latest = new QuotaReading[1];
        new QuotaSampler(new VendorUsageService(), journal, Clock.systemUTC())
                .sampleNow(config, null, reading -> latest[0] = reading);
        return latest[0];
    }

    void sampleNow(ChatConfig config, Consumer<String> accountSink) {
        sampleNow(config, accountSink, null);
    }

    /**
     * Asynchronous; never throws. Hands {@code sink} one transcript line naming the login
     * {@code config}'s requests run on from now and, when it is known without a request, its
     * account — so the transcript says when each login took effect.
     */
    public static void describeLogin(ChatConfig config, Consumer<String> sink) {
        if (config == null || sink == null) return;
        // Transcript system lines carry no time of their own.
        String from = "Login from " + Instant.now().truncatedTo(ChronoUnit.SECONDS) + ": " + config.getProvider() + " · ";
        try {
            EXECUTOR.execute(() -> {
                try {
                    String account = offlineAccount(config, vendor(config));
                    if (account == null && config.isClaudeCliNative()) {
                        account = ClaudeTokenAccounts.of(config.resolveClaudeCodeToken());
                    }
                    sink.accept(from + config.describeLogin() + " → "
                            + (account != null ? UsageAccounts.label(account)
                            : "account not known yet; its first request names it"));
                } catch (Exception | LinkageError unresolved) {
                    sink.accept(from + "login not resolvable: " + unresolved.getMessage());
                }
            });
        } catch (RuntimeException rejected) {
            // Accounting must never disturb the chat.
        }
    }

    /**
     * The account a route's requests are charged to, when its credential names it without a
     * request: these requests run on the credential Kompile resolves (its own client's, or the key
     * opencode serve is launched with), and any vendor's API key is its own account, so a vendor
     * without a quota reader still gets its requests attributed. Null for a Claude Code route,
     * whose account its session log names ({@link ClaudeSessionOwner}, {@link ClaudeTokenAccounts}).
     */
    static String offlineAccount(ChatConfig config, String vendor) throws IOException {
        boolean direct = !"passthrough".equals(config.getChatMode()) && !config.isClaudeCliNative()
                && !config.isAgyCliNative() && config.usesKompileCredential();
        if (direct) {
            RequestAuth auth = config.resolveRequestAuth();
            return UsageAccounts.offline(vendor != null ? vendor : lower(config.getProvider()), auth);
        }
        if (config.isAgyCliNative()) return agyAccount(config);
        if (config.isOpenCodeNative() && !"passthrough".equals(config.getChatMode())) {
            return openCodeOwnKey(config.getModel(), openCodeAuthFile());
        }
        return null;
    }

    private static String knownAccount(ChatConfig config, String vendor) {
        if (config == null) return null;
        try {
            String account = offlineAccount(config, vendor);
            if (account != null) return account;
            if (UsageAccounts.CLAUDE.equals(vendor) && config.isClaudeCliNative()) {
                return ClaudeTokenAccounts.of(config.resolveClaudeCodeToken());
            }
        } catch (Exception | LinkageError unresolved) {
            // Fall back to route-only lookup when credentials cannot be resolved.
        }
        return null;
    }

    void sampleNow(ChatConfig config, Consumer<String> accountSink, Consumer<QuotaReading> readingSink) {
        try {
            String vendor = vendor(config);
            String account = offlineAccount(config, vendor);
            if (accountSink != null && account != null) accountSink.accept(account);
            if (vendor == null) return;
            String route = route(config, vendor);
            if (route == null) return;
            String knownAccount = account != null ? account : knownAccount(config, vendor);
            Path journal = this.journal != null ? this.journal : QuotaReadingJournal.defaultPath();
            QuotaReading taken = take(config, vendor, route, knownAccount, journal);
            if (readingSink != null) {
                QuotaReading latest = taken != null ? taken : latestFor(journal, route, knownAccount);
                if (latest != null) readingSink.accept(latest);
            }
        } catch (Exception | LinkageError failed) {
            // A failed lookup is a missing reading, never a zero; the next message tries again after SPACING.
        }
    }

    /**
     * A new reading for {@code route}, journaled; null when one is not due or the lookup returned
     * none. Not due: this process or another read the route (or its account, by any route) within
     * its {@link #spacing}: routes sharing a login share its quota and rate limit.
     */
    private QuotaReading take(ChatConfig config, String vendor, String route, String knownAccount, Path journal) throws Exception {
        Instant now = clock.instant();
        Duration spacing = spacing(vendor);
        Instant last = attempted.get(route);
        if (last != null && last.plus(spacing).isAfter(now)) return null;
        QuotaReading previous = QuotaReadingJournal.latest(journal, route);
        if (previous != null && previous.at().plus(spacing).isAfter(now)) return null;
        String account = knownAccount != null ? knownAccount : (previous == null ? null : previous.account());
        if (account != null
                && QuotaReadingJournal.latestOfAccount(journal, account, now.minus(spacing)) != null) {
            return null;
        }
        if (!inFlight.add(route)) return null;
        try {
            attempted.put(route, now);
            VendorUsageService.Report report = lookup.apply(config);
            QuotaReading reading = report == null ? null : report.reading();
            return reading == null ? null : journalReading(config, route, reading, journal);
        } finally {
            inFlight.remove(route);
        }
    }

    /** Journals {@code reading} as {@code route}'s, at the model in use, and returns what was journaled. */
    private static QuotaReading journalReading(ChatConfig config, String route, QuotaReading reading, Path journal) throws IOException {
        // Stamp the model in use at this message, so a snapshot records "% quota now, for
        // this account, on this model" — the per-message series a span is differenced over.
        QuotaReading stamped = reading.withRoute(route).withModel(config.getModel());
        QuotaReadingJournal.append(journal, stamped);
        // The profile this reading looked up with the selected setup token names the token's
        // account for life: record it on the credential (Claude Code's own login has no token).
        if (UsageAccounts.CLAUDE.equals(stamped.vendor()) && stamped.account() != null && config.isClaudeCliNative()) {
            ClaudeTokenAccounts.learn(config.resolveClaudeCodeToken(), stamped.account());
        }
        return stamped;
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}

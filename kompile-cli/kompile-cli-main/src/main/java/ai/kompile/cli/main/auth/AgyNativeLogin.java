/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.auth;

import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.chat.agent.SubprocessAgentRunner;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import org.sqlite.SQLiteConfig;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Drives Antigravity's own Google sign-in from Kompile and surfaces the link.
 *
 * <p>agy has no {@code login} subcommand; its real login is {@code agy acp --login}
 * ("Log in with Google interactively, then exit" — the ACP terminal-auth entry point).
 * That command prints a Google authorization URL and then blocks reading the pasted
 * authorization code from stdin. This driver spawns it, hands the URL agy produced to the
 * caller's {@link OAuthProviderFlow.Interaction} (so a terminal or the chat wizard renders
 * it as a clickable, copyable link), reads the code back through the same interaction, and
 * reports the resulting active Google account.</p>
 *
 * <p>This is agy's own login — the account a personal Google AI subscription runs on — so
 * the credential and token stay inside agy ({@code ~/.gemini}); Kompile stores nothing and
 * only reads the account email agy records in its own login log, never token material. The
 * client id in agy's URL is agy's own and is never extracted or reused: the driver only
 * relays the URL agy emitted.</p>
 */
public final class AgyNativeLogin {

    /** The Google consent URL agy prints before it blocks for the code. */
    private static final Pattern GOOGLE_URL =
            Pattern.compile("https://accounts\\.google\\.com/\\S+");

    /**
     * The account agy records in its glog on a successful login
     * ({@code authenticated successfully as <email>} / {@code applyAuthResult: email=<email>}).
     * This is the only authoritative, readable record of agy's active Google account — the
     * token is in the OS keyring and no account JSON is written by {@code agy acp --login}.
     */
    private static final Pattern AUTH_EMAIL = Pattern.compile(
            "(?:authenticated successfully as|applyAuthResult: email=)\\s*([^\\s,]+@[^\\s,]+)");

    /** Output of {@code agy login --status}: {@code Signed in as <email> (Google OAuth).} */
    private static final Pattern SIGNED_IN_STATUS_EMAIL = Pattern.compile(
            "(?i)signed in as\\s+([^\\s,()]+@[^\\s,()]+)");

    /** Environment variables stripped when probing {@code agy login --status} non-interactively. */
    private static final List<String> STATUS_STRIPPED_ENV = List.of(
            "GEMINI_API_KEY", "GOOGLE_API_KEY", "AGY_ADC_AUTH",
            "DISPLAY", "WAYLAND_DISPLAY", "BROWSER");

    /** agy's app-data subdirectory under the Gemini dir (its {@code --app-data-dir} default). */
    private static final String APP_DATA_DIR = "antigravity-cli";

    /** Antigravity Desktop's app-data subdirectory under the Gemini dir. */
    private static final String DESKTOP_APP_DATA_DIR = "antigravity";

    /** System property override pointing at an Antigravity Desktop {@code state.vscdb} (tests/diagnostics). */
    static final String DESKTOP_STATE_DB_PROPERTY = "kompile.agy.desktopStateDb";

    /** VS Code / Antigravity Desktop {@code ItemTable} key holding signed-in account metadata. */
    private static final String DESKTOP_AUTH_STATUS_KEY = "antigravityAuthStatus";

    private static final ObjectMapper JSON = new ObjectMapper();

    /** How long to wait for agy to present the link, to finish after the code is sent, or to report status. */
    private static final Duration URL_WAIT = Duration.ofSeconds(60);
    private static final Duration FINISH_WAIT = Duration.ofSeconds(120);
    private static final Duration STATUS_WAIT = Duration.ofSeconds(3);

    /**
     * Monotonically bumped on every successful in-process {@link #login}, so any running
     * {@code agy acp} server restarts even when re-authenticating the same account or when
     * no login log changed.
     */
    private static final AtomicLong LOGIN_GENERATION = new AtomicLong();

    /** Last live {@code agy login --status} outcome observed for the host's default Gemini dir. */
    private static volatile LoginStatus observedStatus;

    enum LoginStatusState { SIGNED_IN, SIGNED_OUT, UNAVAILABLE }

    record LoginStatus(LoginStatusState state, String email) {
        static final LoginStatus SIGNED_OUT = new LoginStatus(LoginStatusState.SIGNED_OUT, null);
        static final LoginStatus UNAVAILABLE = new LoginStatus(LoginStatusState.UNAVAILABLE, null);

        static LoginStatus signedIn(String email) {
            return new LoginStatus(LoginStatusState.SIGNED_IN, email);
        }
    }

    private record LoginLogSnapshot(String email, String logKey) {
        static final LoginLogSnapshot EMPTY = new LoginLogSnapshot(null, "");
    }

    private AgyNativeLogin() {
    }

    /** agy's known Google accounts: the active one and the others it has seen. */
    public record Accounts(String active, List<String> others) {
        public Accounts {
            others = others == null ? List.of() : List.copyOf(others);
        }

        /** Every known account, active first, de-duplicated. */
        public List<String> all() {
            Set<String> ordered = new LinkedHashSet<>();
            if (active != null && !active.isBlank()) {
                ordered.add(active);
            }
            others.forEach(ordered::add);
            return List.copyOf(ordered);
        }

        public boolean isEmpty() {
            return all().isEmpty();
        }
    }

    /** The outcome of a sign-in attempt. {@code exitCode == 0} means agy stored the account. */
    public record Result(int exitCode, String account, String message) {
        public boolean succeeded() {
            return exitCode == 0;
        }
    }

    /**
     * agy's Google accounts: the active one (from agy's own login log, the authoritative
     * record) plus every other account it has seen (the stale {@code google_accounts.json}
     * is used only to enrich the "others" list and as an active fallback). Emails only; no
     * token material is read.
     */
    public static Accounts accounts() {
        Path geminiDir = geminiDir();
        Accounts stale = accounts(geminiDir.resolve("google_accounts.json"));
        String fromLog = activeAccount(geminiDir);
        String desktop = desktopAccount();
        String active = activeAccount();
        Set<String> known = new LinkedHashSet<>();
        if (active != null) {
            known.add(active);
        }
        if (fromLog != null) {
            known.add(fromLog);
        }
        if (desktop != null) {
            known.add(desktop);
        }
        if (stale.active() != null) {
            known.add(stale.active());
        }
        known.addAll(stale.others());
        List<String> others = known.stream()
                .filter(account -> active == null || !account.equalsIgnoreCase(active))
                .toList();
        return new Accounts(active, others);
    }

    /**
     * agy's active Google account: live {@code agy login --status} when using the host's default
     * Gemini dir (so external {@code agy login}/{@code agy logout} switches are seen immediately),
     * else agy's login log (CLI or Desktop), else the stale account file, else Antigravity Desktop's
     * {@code state.vscdb} account email (never token material), else null.
     */
    public static String activeAccount() {
        Path dir = geminiDir();
        if (isDefaultHostGeminiDir(dir)) {
            LoginStatus live = refreshLoginStatus(null);
            if (live.state() == LoginStatusState.SIGNED_IN && live.email() != null) {
                return live.email();
            }
            if (live.state() == LoginStatusState.SIGNED_OUT) {
                return null;
            }
        }
        String fromDir = activeAccount(dir);
        if (fromDir != null) {
            return fromDir;
        }
        return desktopAccount();
    }

    static String activeAccount(Path geminiDir) {
        String fromLog = accountFromLogs(logDir(geminiDir), null, 0L);
        if (fromLog != null) {
            return fromLog;
        }
        String fromDesktopLog = accountFromLogs(desktopLogDir(geminiDir), null, 0L);
        if (fromDesktopLog != null) {
            return fromDesktopLog;
        }
        return accounts(geminiDir.resolve("google_accounts.json")).active();
    }

    /**
     * Fast, zero-subprocess identity for agy's own sign-in (for ACP server reuse and model-discovery
     * cache keying). Changes whenever an in-process login succeeds, a newer {@code *login*.log} is
     * written, or a live {@code agy login --status} probe observes a different account or sign-out.
     */
    public static String ownLoginIdentity(Path geminiDir) {
        Path resolved = normalize(geminiDir == null ? geminiDir() : geminiDir);
        LoginLogSnapshot snapshot = latestLoginLog(resolved);
        String account = snapshot.email();
        String source = "";
        if (isDefaultHostGeminiDir(resolved)) {
            LoginStatus live = observedStatus;
            if (live != null) {
                if (live.state() == LoginStatusState.SIGNED_IN && live.email() != null) {
                    account = live.email();
                    source = "live";
                } else if (live.state() == LoginStatusState.SIGNED_OUT) {
                    account = "signed-out";
                    source = "live";
                }
            }
        }
        String normalizedAccount = account == null || account.isBlank()
                ? "" : account.strip().toLowerCase(Locale.ROOT);
        return "agy-own-login"
                + "|gen=" + LOGIN_GENERATION.get()
                + "|account=" + normalizedAccount
                + (source.isEmpty() ? "" : "|src=" + source)
                + (snapshot.logKey().isEmpty() ? "" : "|log=" + snapshot.logKey());
    }

    /**
     * Resolve agy's own-login identity before opening/reusing an {@code agy acp} server. When
     * {@code allowLiveStatusProbe} is true and the launch targets the host's default Gemini dir
     * with the real {@code agy} binary, refreshes {@code agy login --status} first so external
     * {@code agy login}/{@code agy logout} switches restart the running ACP server on the next turn.
     */
    public static String resolveOwnLoginIdentity(String binary, Path geminiDir, boolean allowLiveStatusProbe) {
        Path resolved = normalize(geminiDir == null ? geminiDir() : geminiDir);
        if (allowLiveStatusProbe && isDefaultHostGeminiDir(resolved) && isRealAgyBinary(binary)) {
            refreshLoginStatus(binary);
        }
        return ownLoginIdentity(resolved);
    }

    /**
     * Refresh the cached live {@code agy login --status} observation for the host's default Gemini
     * dir. Safe on older {@code agy} binaries without {@code login --status}: returns UNAVAILABLE
     * and leaves log-based detection in charge.
     */
    public static void refreshHostLoginStatus() {
        Path dir = geminiDir();
        if (isDefaultHostGeminiDir(dir)) {
            refreshLoginStatus(null);
        }
    }

    static boolean isRealAgyBinary(String binary) {
        if (binary == null || binary.isBlank()) {
            return false;
        }
        String trimmed = binary.strip();
        int slash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        String name = (slash >= 0 ? trimmed.substring(slash + 1) : trimmed).toLowerCase(Locale.ROOT);
        return "agy".equals(name) || "agy.exe".equals(name)
                || "agy.cmd".equals(name) || "agy.bat".equals(name);
    }

    static LoginStatus refreshLoginStatus(String binaryOverride) {
        String binary = binaryOverride != null && !binaryOverride.isBlank()
                ? binaryOverride : SubprocessAgentRunner.resolveAgentBinary("agy");
        if (!isRealAgyBinary(binary)) {
            return LoginStatus.UNAVAILABLE;
        }
        LoginStatus status = probeLoginStatus(List.of(binary, "login", "--status"));
        if (status.state() != LoginStatusState.UNAVAILABLE) {
            observedStatus = status;
        }
        return status;
    }

    /**
     * Runs {@code agy login --status} (or the supplied command in tests) non-interactively with
     * credential and GUI browser env vars stripped while preserving D-Bus/runtime vars for keyring
     * lookup. Never reads token material.
     */
    static LoginStatus probeLoginStatus(List<String> command) {
        if (command == null || command.isEmpty()) {
            return LoginStatus.UNAVAILABLE;
        }
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            Map<String, String> env = builder.environment();
            STATUS_STRIPPED_ENV.forEach(env::remove);
            env.put("CI", "true");
            process = builder.start();
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
                // Best-effort stdin close so the probe never blocks waiting for input.
            }
            StringBuilder output = new StringBuilder();
            Process started = process;
            Thread reader = new Thread(() -> {
                try (BufferedReader in = new BufferedReader(
                        new InputStreamReader(started.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        if (output.length() < 4096) {
                            output.append(line).append('\n');
                        }
                    }
                } catch (IOException ignored) {
                    // Process exited or was destroyed.
                }
            }, "agy-login-status-reader");
            reader.setDaemon(true);
            reader.start();
            if (!process.waitFor(STATUS_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return LoginStatus.UNAVAILABLE;
            }
            reader.join(500);
            return parseLoginStatus(process.exitValue(), output.toString());
        } catch (IOException unreadable) {
            return LoginStatus.UNAVAILABLE;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            return LoginStatus.UNAVAILABLE;
        }
    }

    static LoginStatus parseLoginStatus(int exitCode, String output) {
        String text = output == null ? "" : output;
        if (exitCode == 0) {
            Matcher match = SIGNED_IN_STATUS_EMAIL.matcher(text);
            if (match.find()) {
                return LoginStatus.signedIn(match.group(1));
            }
            String email = emailInText(text);
            return email != null ? LoginStatus.signedIn(email) : LoginStatus.UNAVAILABLE;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if ((lower.contains("not signed in") || lower.contains("not logged in")
                || lower.contains("not authenticated"))
                && !lower.contains("unknown command")
                && !lower.contains("usage:")
                && !lower.contains("flag provided but not defined")) {
            return LoginStatus.SIGNED_OUT;
        }
        return LoginStatus.UNAVAILABLE;
    }

    private static boolean hasExplicitGeminiDirOverride() {
        String property = System.getProperty("kompile.agy.geminiDir");
        if (property != null && !property.isBlank()) {
            return true;
        }
        String env = System.getenv("ANTIGRAVITY_GEMINI_DIR");
        return env != null && !env.isBlank();
    }

    private static boolean isDefaultHostGeminiDir(Path dir) {
        if (dir == null || hasExplicitGeminiDirOverride()) {
            return false;
        }
        Path defaultDir = normalize(Path.of(System.getProperty("user.home"), ".gemini"));
        return normalize(dir).equals(defaultDir);
    }

    private static Path normalize(Path path) {
        return path.toAbsolutePath().normalize();
    }

    private static LoginLogSnapshot latestLoginLog(Path geminiDir) {
        LoginLogSnapshot cli = latestLoginLogInDir(logDir(geminiDir));
        if (cli != null) {
            return cli;
        }
        LoginLogSnapshot desktop = latestLoginLogInDir(desktopLogDir(geminiDir));
        if (desktop != null) {
            return desktop;
        }
        String fallback = accounts(geminiDir.resolve("google_accounts.json")).active();
        return fallback == null ? LoginLogSnapshot.EMPTY : new LoginLogSnapshot(fallback, "");
    }

    private static LoginLogSnapshot latestLoginLogInDir(Path logsDir) {
        try {
            if (Files.isDirectory(logsDir)) {
                List<Path> logs;
                try (Stream<Path> stream = Files.list(logsDir)) {
                    logs = stream
                            .filter(path -> path.getFileName().toString().endsWith(".log"))
                            .filter(path -> path.getFileName().toString().contains("login"))
                            .sorted(Comparator.comparingLong(AgyNativeLogin::lastModified).reversed())
                            .toList();
                }
                for (Path log : logs) {
                    String email = emailIn(log);
                    if (email != null) {
                        String key = log.getFileName() + "@" + lastModified(log);
                        return new LoginLogSnapshot(email, key);
                    }
                }
            }
        } catch (IOException unreadable) {
            // Fall through to the next account source.
        }
        return null;
    }

    /** The Gemini home agy uses ({@code ~/.gemini}), overridable for tests and relocated homes. */
    static Path geminiDir() {
        String override = System.getProperty("kompile.agy.geminiDir");
        if (override != null && !override.isBlank()) {
            return Path.of(override);
        }
        String env = System.getenv("ANTIGRAVITY_GEMINI_DIR");
        if (env != null && !env.isBlank()) {
            return Path.of(env);
        }
        return Path.of(System.getProperty("user.home"), ".gemini");
    }

    static Path logDir(Path geminiDir) {
        return geminiDir.resolve(APP_DATA_DIR).resolve("log");
    }

    static Path desktopLogDir(Path geminiDir) {
        return geminiDir.resolve(DESKTOP_APP_DATA_DIR).resolve("log");
    }

    /**
     * Auto-discover the signed-in Google account email from Antigravity Desktop's
     * {@code User/globalStorage/state.vscdb} ({@code antigravityAuthStatus} entry).
     * Reads ONLY the non-secret {@code email} field — never reads, logs, or exposes tokens.
     * Gated to the host's default Gemini dir unless {@link #DESKTOP_STATE_DB_PROPERTY} is set,
     * so isolated per-account or test {@code GEMINI_HOME} profiles never inherit host state.
     */
    static String desktopAccount() {
        String override = System.getProperty(DESKTOP_STATE_DB_PROPERTY);
        if (override != null && !override.isBlank()) {
            return accountFromDesktopStateDb(Path.of(override.strip()));
        }
        if (!isDefaultHostGeminiDir(geminiDir())) {
            return null;
        }
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        boolean windows = osName.contains("win");
        boolean mac = osName.contains("mac");
        Path home = Path.of(System.getProperty("user.home", ""));
        for (Path candidate : desktopStateDbCandidates(System.getenv(), home, windows, mac)) {
            String email = accountFromDesktopStateDb(candidate);
            if (email != null) {
                return email;
            }
        }
        return null;
    }

    static List<Path> desktopStateDbCandidates(Map<String, String> env, Path home, boolean windows, boolean mac) {
        Set<Path> candidates = new LinkedHashSet<>();
        if (windows) {
            String appData = envIgnoreCase(env, "APPDATA");
            if (appData != null && !appData.isBlank()) {
                candidates.add(Path.of(appData.strip())
                        .resolve("Antigravity").resolve("User").resolve("globalStorage").resolve("state.vscdb"));
            }
            if (home != null) {
                candidates.add(home.resolve("AppData").resolve("Roaming")
                        .resolve("Antigravity").resolve("User").resolve("globalStorage").resolve("state.vscdb"));
            }
            String localAppData = envIgnoreCase(env, "LOCALAPPDATA");
            if (localAppData != null && !localAppData.isBlank()) {
                candidates.add(Path.of(localAppData.strip())
                        .resolve("Antigravity").resolve("User").resolve("globalStorage").resolve("state.vscdb"));
            }
            if (home != null) {
                candidates.add(home.resolve("AppData").resolve("Local")
                        .resolve("Antigravity").resolve("User").resolve("globalStorage").resolve("state.vscdb"));
            }
        } else if (mac) {
            if (home != null) {
                candidates.add(home.resolve("Library").resolve("Application Support")
                        .resolve("Antigravity").resolve("User").resolve("globalStorage").resolve("state.vscdb"));
            }
        } else {
            String xdgConfig = env == null ? null : env.get("XDG_CONFIG_HOME");
            if (xdgConfig != null && !xdgConfig.isBlank()) {
                candidates.add(Path.of(xdgConfig.strip())
                        .resolve("Antigravity").resolve("User").resolve("globalStorage").resolve("state.vscdb"));
            }
            if (home != null) {
                candidates.add(home.resolve(".config")
                        .resolve("Antigravity").resolve("User").resolve("globalStorage").resolve("state.vscdb"));
            }
        }
        return List.copyOf(candidates);
    }

    /**
     * Read ONLY the non-secret {@code email} field from Antigravity Desktop's {@code state.vscdb}
     * ({@code ItemTable.key = 'antigravityAuthStatus'}). Opens read-only and falls back to a
     * short-lived temp copy if Antigravity Desktop holds an open file lock (common on Windows).
     */
    static String accountFromDesktopStateDb(Path dbPath) {
        if (dbPath == null || !Files.isRegularFile(dbPath)) {
            return null;
        }
        try {
            return readEmailFromStateDb(dbPath);
        } catch (SQLException lockedOrBusy) {
            Path snapshot = null;
            try {
                snapshot = Files.createTempFile("kompile-agy-state-", ".vscdb");
                Files.copy(dbPath, snapshot, StandardCopyOption.REPLACE_EXISTING);
                return readEmailFromStateDb(snapshot);
            } catch (Exception unreadable) {
                return null;
            } finally {
                if (snapshot != null) {
                    try {
                        Files.deleteIfExists(snapshot);
                    } catch (IOException ignored) {
                        // Best effort cleanup
                    }
                }
            }
        } catch (Exception unreadable) {
            return null;
        }
    }

    private static String readEmailFromStateDb(Path dbPath) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        config.setBusyTimeout(1500);
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath(), config.toProperties());
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT value FROM ItemTable WHERE key = ? LIMIT 1")) {
            ps.setString(1, DESKTOP_AUTH_STATUS_KEY);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String raw = rs.getString(1);
                if (raw == null || raw.isBlank()) {
                    return null;
                }
                JsonNode root = JSON.readTree(raw);
                JsonNode emailNode = root.path("email");
                if (emailNode.isTextual()) {
                    String email = emailNode.asText().strip();
                    if (!email.isEmpty() && email.contains("@")) {
                        return email;
                    }
                }
                return null;
            }
        } catch (SQLException sqlEx) {
            throw sqlEx;
        } catch (Exception malformed) {
            return null;
        }
    }

    private static String envIgnoreCase(Map<String, String> env, String key) {
        if (env == null || key == null) {
            return null;
        }
        String direct = env.get(key);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, String> entry : env.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * The most recent Google account agy's own login logs say it authenticated as, or null.
     * Prefers the log of a specific login process (its PID is in the {@code acp-login-*} file
     * name) when one is given; otherwise the newest login log. Only {@code *login*.log} files
     * are read — small, auth-only records — and only the email is extracted.
     */
    static String accountFromLogs(Path logDir, Long pid, long modifiedAtLeast) {
        try {
            if (!Files.isDirectory(logDir)) {
                return null;
            }
            List<Path> logs;
            try (Stream<Path> stream = Files.list(logDir)) {
                logs = stream
                        .filter(path -> path.getFileName().toString().endsWith(".log"))
                        .filter(path -> path.getFileName().toString().contains("login"))
                        .sorted(Comparator.comparingLong(AgyNativeLogin::lastModified).reversed())
                        .toList();
            }
            if (pid != null) {
                for (Path log : logs) {
                    if (log.getFileName().toString().contains(String.valueOf(pid))
                            && lastModified(log) >= modifiedAtLeast) {
                        String email = emailIn(log);
                        if (email != null) {
                            return email;
                        }
                    }
                }
            }
            for (Path log : logs) {
                if (lastModified(log) >= modifiedAtLeast) {
                    String email = emailIn(log);
                    if (email != null) {
                        return email;
                    }
                }
            }
            return null;
        } catch (IOException unreadable) {
            return null;
        }
    }

    private static long lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException unreadable) {
            return 0L;
        }
    }

    /** The last authenticated email named in an agy login log, or null. */
    private static String emailIn(Path log) {
        try {
            return emailInText(Files.readString(log));
        } catch (IOException unreadable) {
            return null;
        }
    }

    /** The last authenticated email named in agy output text, or null. */
    private static String emailInText(CharSequence text) {
        Matcher matcher = AUTH_EMAIL.matcher(text);
        String found = null;
        while (matcher.find()) {
            found = matcher.group(1);
        }
        return found;
    }

    /** Parse the active/old emails from a {@code google_accounts.json}; emails only, no tokens. */
    static Accounts accounts(Path accountsFile) {
        try {
            if (accountsFile == null || !Files.isRegularFile(accountsFile)) {
                return new Accounts(null, List.of());
            }
            JsonNode root = new ObjectMapper().readTree(Files.readString(accountsFile));
            JsonNode active = root.path("active");
            List<String> others = new ArrayList<>();
            for (JsonNode account : root.path("old")) {
                if (account.isValueNode() && !account.asText().isBlank()) {
                    others.add(account.asText());
                }
            }
            return new Accounts(active.isValueNode() && !active.asText().isBlank()
                    ? active.asText() : null, others);
        } catch (Exception unreadable) {
            return new Accounts(null, List.of());
        }
    }

    /**
     * Runs {@code agy acp --login} (or the supplied command), relaying the Google link to the
     * interaction and the pasted code back to agy. The command's stdout and stderr are merged
     * so the link is seen regardless of which stream agy uses.
     */
    public static Result login(List<String> command, OAuthProviderFlow.Interaction interaction) {
        if (command == null || command.isEmpty()) {
            return new Result(2, null, "No agy command is configured for sign-in.");
        }
        long startMillis = System.currentTimeMillis();
        Process process;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
        } catch (IOException cannotStart) {
            return new Result(1, null, "Could not start `" + String.join(" ", command)
                    + "`. Install the 'agy' CLI, ensure it is on PATH, and retry. Details: "
                    + cannotStart.getMessage());
        }

        StringBuilder transcript = new StringBuilder();
        AtomicReference<URI> url = new AtomicReference<>();
        CountDownLatch linkReady = new CountDownLatch(1);
        Thread reader = new Thread(() -> readAgy(process, transcript, url, linkReady), "agy-login-reader");
        reader.setDaemon(true);
        reader.start();

        try {
            if (!linkReady.await(URL_WAIT.toMillis(), TimeUnit.MILLISECONDS) || url.get() == null) {
                process.destroyForcibly();
                return new Result(1, null, "agy did not present a Google sign-in link within "
                        + URL_WAIT.toSeconds() + "s. Output so far: " + tail(transcript));
            }
            interaction.authorizationUrl(url.get(),
                    "Complete the Google sign-in in your browser, then copy the authorization"
                            + " code (or the full URL of the page you land on).");
            String code = interaction.prompt(
                    "Paste the agy authorization code or landing URL (blank to cancel): ");
            if (code == null || code.isBlank()) {
                process.destroyForcibly();
                return new Result(130, null, "agy sign-in cancelled; no account was changed.");
            }
            try (OutputStream stdin = process.getOutputStream()) {
                stdin.write((code.strip() + System.lineSeparator()).getBytes(StandardCharsets.UTF_8));
                stdin.flush();
            }
            if (!process.waitFor(FINISH_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return new Result(1, null, "agy did not finish the sign-in within "
                        + FINISH_WAIT.toSeconds() + "s. Output: " + tail(transcript));
            }
            reader.join(2000);
            int exit = process.exitValue();
            if (exit == 0) {
                LOGIN_GENERATION.incrementAndGet();
                // The account agy authenticated as is in this login's own log (its PID names the
                // file); fall back to agy's current active account, then to the transcript.
                Path dir = geminiDir();
                String active = accountFromLogs(logDir(dir), process.pid(), startMillis);
                if (active == null) {
                    active = emailInText(transcript);
                }
                if (active == null) {
                    active = activeAccount();
                }
                if (active != null && isDefaultHostGeminiDir(dir)) {
                    observedStatus = LoginStatus.signedIn(active);
                }
                return new Result(0, active, active == null
                        ? "Signed in to agy." : "agy is now signed in as " + active + ".");
            }
            return new Result(exit, null, "agy sign-in failed (exit " + exit + "): " + tail(transcript));
        } catch (IOException writeFailure) {
            process.destroyForcibly();
            return new Result(1, null, "Could not hand the code to agy: " + writeFailure.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            return new Result(130, null, "agy sign-in was interrupted.");
        }
    }

    private static void readAgy(Process process, StringBuilder transcript,
            AtomicReference<URI> url, CountDownLatch linkReady) {
        try (BufferedReader out = new BufferedReader(new InputStreamReader(
                process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = out.readLine()) != null) {
                synchronized (transcript) {
                    transcript.append(line).append('\n');
                }
                if (url.get() == null) {
                    Matcher match = GOOGLE_URL.matcher(line);
                    if (match.find()) {
                        try {
                            url.set(URI.create(match.group()));
                        } catch (IllegalArgumentException malformed) {
                            continue;
                        }
                        linkReady.countDown();
                    }
                }
            }
        } catch (IOException streamClosed) {
            // The process ended or was killed; the waiter reports the outcome.
        } finally {
            linkReady.countDown();
        }
    }

    /** The tail of agy's output for a failure message, bounded so a flood cannot blow the line. */
    static String tail(CharSequence output) {
        String text;
        synchronized (output) {
            text = output.toString();
        }
        text = text.strip();
        if (text.isEmpty()) {
            return "(agy printed nothing)";
        }
        return text.length() > 400 ? "…" + text.substring(text.length() - 400) : text;
    }
}

/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.auth;

import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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

    /** agy's app-data subdirectory under the Gemini dir (its {@code --app-data-dir} default). */
    private static final String APP_DATA_DIR = "antigravity-cli";

    /** How long to wait for agy to present the link, and to finish after the code is sent. */
    private static final Duration URL_WAIT = Duration.ofSeconds(60);
    private static final Duration FINISH_WAIT = Duration.ofSeconds(120);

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
        String active = activeAccount(geminiDir);
        Set<String> known = new LinkedHashSet<>();
        if (active != null) {
            known.add(active);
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

    /** agy's active Google account, from its login log, else the stale account file, else null. */
    public static String activeAccount() {
        return activeAccount(geminiDir());
    }

    static String activeAccount(Path geminiDir) {
        String fromLog = accountFromLogs(logDir(geminiDir), null, 0L);
        if (fromLog != null) {
            return fromLog;
        }
        return accounts(geminiDir.resolve("google_accounts.json")).active();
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
                // The account agy authenticated as is in this login's own log (its PID names the
                // file); fall back to agy's current active account, then to the transcript.
                String active = accountFromLogs(logDir(geminiDir()), process.pid(), startMillis);
                if (active == null) {
                    active = emailInText(transcript);
                }
                if (active == null) {
                    active = activeAccount();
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

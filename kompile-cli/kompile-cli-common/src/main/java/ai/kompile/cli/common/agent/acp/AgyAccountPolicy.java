/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Which kind of Google account a Gemini process (Antigravity {@code agy}, or Gemini CLI) runs
 * on, and whether unattended Kompile work may use it: subagents, workers, crawl extraction,
 * model probes and orchestrated runs.
 *
 * <p>Google allows a personal ("consumer") Google sign-in only for a person prompting agy
 * directly. Delegated or automated use has to run on a Gemini API key, on Agent Platform
 * (application-default credentials with a Google Cloud project), or on a Gemini Enterprise
 * sign-in. agy records which kind it signed in with in every log it writes
 * ({@code applyAuthResult: email=…, authMethod=consumer, …}); that record is the only one read
 * here, and never any token.</p>
 */
public final class AgyAccountPolicy {

    /** How an agy launch is signed in. */
    public enum Login {
        /** {@code GEMINI_API_KEY} / {@code GOOGLE_API_KEY}. */
        API_KEY,
        /** {@code AGY_ADC_AUTH=true}: application-default credentials. */
        APPLICATION_DEFAULT,
        /** agy's own Google sign-in. */
        OWN_SIGN_IN
    }

    /** The kind of agy's own Google sign-in, from agy's logs. */
    public enum SignInKind { CONSUMER, BUSINESS, UNKNOWN }

    static final String AGY_ADC_AUTH = "AGY_ADC_AUTH";
    static final String GOOGLE_CLOUD_PROJECT = "GOOGLE_CLOUD_PROJECT";
    static final List<String> API_KEY_VARIABLES = List.of("GEMINI_API_KEY", "GOOGLE_API_KEY");

    /** agy's app-data directory under the Gemini dir (its {@code --app-data-dir} default). */
    private static final String APP_DATA_DIR = "antigravity-cli";
    /** How many of agy's newest logs are searched for its sign-in record. */
    private static final int LOGS_SEARCHED = 40;
    private static final Pattern AUTH_RESULT =
            Pattern.compile("applyAuthResult:\\s*email=([^,\\s]*),.*?authMethod=([A-Za-z0-9_-]+)");
    /** agy's {@code authMethod} for a personal Google sign-in ({@code oauth-personal}). */
    private static final String CONSUMER_METHOD = "consumer";
    /**
     * agy's {@code authMethod} spellings for a Gemini Enterprise sign-in ({@code oauth-business},
     * which agy runs as its {@code gcp} sign-in). Any other value (an API key, Agent Platform) is
     * not a Google sign-in and says nothing about the account.
     */
    private static final List<String> BUSINESS_METHODS = List.of("gcp", "business", "enterprise");
    /** Where agy's ACP server remembers the sign-in method a client last chose. */
    private static final String ACP_AUTH_STATE = "acp-auth-state.json";
    private static final Pattern METHOD_ID = Pattern.compile("\"methodId\"\\s*:\\s*\"([^\"]*)\"");

    private static final String ALLOWED_LOGINS = "Give it a Gemini API key (a stored Gemini API-key"
            + " credential, or GEMINI_API_KEY), Agent Platform (application-default credentials with"
            + " GOOGLE_CLOUD_PROJECT set), or a Gemini Enterprise sign-in.";

    private AgyAccountPolicy() {
    }

    /** The login an agy process started with {@code environment} uses. */
    public static Login launchLogin(Map<String, String> environment) {
        for (String name : API_KEY_VARIABLES) {
            if (present(environment.get(name))) return Login.API_KEY;
        }
        return "true".equalsIgnoreCase(trim(environment.get(AGY_ADC_AUTH)))
                ? Login.APPLICATION_DEFAULT : Login.OWN_SIGN_IN;
    }

    /**
     * Why {@code lane} may not run unattended on an agy launch whose environment is this
     * process's own overlaid with {@code overrides}; null when it may.
     */
    public static String automationRefusal(Map<String, String> overrides, String lane) {
        return refusalIn(effectiveEnvironment(overrides), lane);
    }

    /** {@link #automationRefusal(Map, String)} for an agy launch with exactly {@code environment}. */
    static String refusalIn(Map<String, String> environment, String lane) {
        return automationRefusal(launchLogin(environment), environment.get(GOOGLE_CLOUD_PROJECT),
                geminiDir(environment), lane);
    }

    /**
     * Why {@code lane} may not run unattended on agy signed in with {@code login}; null when it
     * may. An API key always may; application-default credentials only with a Google Cloud
     * project (Agent Platform); agy's own sign-in only when agy recorded a business sign-in.
     * A sign-in whose kind agy never recorded is refused: the kind cannot be shown to be allowed.
     */
    public static String automationRefusal(Login login, String googleCloudProject, Path geminiDir, String lane) {
        String who = present(lane) ? lane.strip() : "This Kompile lane";
        return switch (login) {
            case API_KEY -> null;
            case APPLICATION_DEFAULT -> present(googleCloudProject) ? null
                    : who + " cannot run agy on a Google login handed to it as application-default"
                            + " credentials without GOOGLE_CLOUD_PROJECT: that is a personal Google login,"
                            + " which Google allows only for a person prompting agy directly. " + ALLOWED_LOGINS;
            case OWN_SIGN_IN -> switch (ownSignInKind(geminiDir)) {
                case BUSINESS -> null;
                case CONSUMER -> who + " cannot run on agy's personal Google sign-in: Google allows a"
                        + " personal Antigravity login only for a person prompting agy directly, not for"
                        + " subagents or automated work. " + ALLOWED_LOGINS;
                case UNKNOWN -> who + " cannot run on agy's own sign-in: agy has recorded no sign-in under "
                        + logDir(geminiDir) + ", so Kompile cannot show it is a business account. "
                        + ALLOWED_LOGINS;
            };
        };
    }

    /**
     * Whether agy signed in with {@code login} is on a personal Google login, the one Google
     * allows only for a person prompting agy directly: everything {@link #automationRefusal}
     * refuses. On it a chat sends agy what the user typed, not a harness prompt.
     */
    public static boolean personalLogin(Login login, String googleCloudProject, Path geminiDir) {
        return automationRefusal(login, googleCloudProject, geminiDir, null) != null;
    }

    /**
     * Why {@code lane} may not run Gemini CLI unattended with this process's environment overlaid
     * with {@code overrides}; null when it may. Gemini CLI's own "Login with Google" is a personal
     * login, so only an API key or Vertex AI ({@code GOOGLE_GENAI_USE_VERTEXAI=true} with a
     * project) qualifies.
     */
    public static String geminiCliAutomationRefusal(Map<String, String> overrides, String lane) {
        return geminiCliRefusalIn(effectiveEnvironment(overrides), lane);
    }

    /** {@link #geminiCliAutomationRefusal(Map, String)} for a launch with exactly {@code environment}. */
    static String geminiCliRefusalIn(Map<String, String> environment, String lane) {
        for (String name : API_KEY_VARIABLES) {
            if (present(environment.get(name))) return null;
        }
        if ("true".equalsIgnoreCase(trim(environment.get("GOOGLE_GENAI_USE_VERTEXAI")))
                && present(environment.get(GOOGLE_CLOUD_PROJECT))) {
            return null;
        }
        String who = present(lane) ? lane.strip() : "This Kompile lane";
        return who + " cannot run Gemini CLI on its own Google login: that is a personal login, which"
                + " Google allows only for a person prompting it directly. Give it GEMINI_API_KEY, or"
                + " Vertex AI (GOOGLE_GENAI_USE_VERTEXAI=true with GOOGLE_CLOUD_PROJECT).";
    }

    /**
     * The kind of agy's current own sign-in: the newest Google sign-in record in agy's logs. A
     * record of an API-key or Agent Platform launch is not a sign-in and is passed over, so a key
     * run never makes a personal account look like an Enterprise one.
     */
    public static SignInKind ownSignInKind(Path geminiDir) {
        Path logs = logDir(geminiDir);
        if (!Files.isDirectory(logs)) return SignInKind.UNKNOWN;
        List<Path> newestFirst;
        try (Stream<Path> stream = Files.list(logs)) {
            newestFirst = stream
                    .filter(path -> path.getFileName().toString().endsWith(".log"))
                    .filter(Files::isRegularFile)
                    .sorted(Comparator.comparingLong(AgyAccountPolicy::lastModified).reversed())
                    .limit(LOGS_SEARCHED)
                    .toList();
        } catch (IOException unreadable) {
            return SignInKind.UNKNOWN;
        }
        for (Path log : newestFirst) {
            SignInKind kind = lastSignIn(log);
            if (kind != null) return kind;
        }
        return SignInKind.UNKNOWN;
    }

    /**
     * The sign-in method agy's ACP server remembers a client last chose (its
     * {@code cache/acp-auth-state.json}, which holds only a method id), or null when none is
     * recorded or it cannot be read.
     */
    public static String rememberedAcpMethod(Path geminiDir) {
        Path state = geminiDir.resolve(APP_DATA_DIR).resolve("cache").resolve(ACP_AUTH_STATE);
        try {
            if (!Files.isRegularFile(state) || Files.size(state) > 4096) return null;
            Matcher matcher = METHOD_ID.matcher(Files.readString(state, StandardCharsets.UTF_8));
            return matcher.find() && !matcher.group(1).isBlank() ? matcher.group(1) : null;
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    /**
     * The Gemini dir agy uses: {@code GEMINI_HOME} from its environment, else the
     * {@code kompile.agy.geminiDir} property, else {@code ANTIGRAVITY_GEMINI_DIR}, else
     * {@code ~/.gemini}.
     */
    public static Path geminiDir(Map<String, String> environment) {
        String home = environment == null ? null : trim(environment.get("GEMINI_HOME"));
        if (present(home)) return Path.of(home);
        String property = trim(System.getProperty("kompile.agy.geminiDir"));
        if (present(property)) return Path.of(property);
        String variable = trim(System.getenv("ANTIGRAVITY_GEMINI_DIR"));
        if (present(variable)) return Path.of(variable);
        return ai.kompile.cli.common.KompileHome.userHomeDirectory().resolve(".gemini");
    }

    static Path logDir(Path geminiDir) {
        return geminiDir.resolve(APP_DATA_DIR).resolve("log");
    }

    /** The kind of the last Google sign-in a log records, or null when it records none. */
    private static SignInKind lastSignIn(Path log) {
        SignInKind found = null;
        try (BufferedReader reader = Files.newBufferedReader(log, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.contains("applyAuthResult:")) continue;
                Matcher matcher = AUTH_RESULT.matcher(line);
                if (!matcher.find() || matcher.group(1).isBlank()) continue;
                String method = matcher.group(2).toLowerCase(Locale.ROOT);
                if (CONSUMER_METHOD.equals(method)) {
                    found = SignInKind.CONSUMER;
                } else if (BUSINESS_METHODS.contains(method)) {
                    found = SignInKind.BUSINESS;
                }
            }
        } catch (IOException | RuntimeException unreadable) {
            return found;
        }
        return found;
    }

    private static Map<String, String> effectiveEnvironment(Map<String, String> overrides) {
        Map<String, String> environment = new HashMap<>(System.getenv());
        if (overrides != null) environment.putAll(overrides);
        return environment;
    }

    private static long lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException unreadable) {
            return 0L;
        }
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    private static String trim(String value) {
        return value == null ? null : value.strip();
    }
}

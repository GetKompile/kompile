package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.config.SubagentConfig;
import ai.kompile.cli.main.chat.config.SubagentHarnessConfig;

import java.io.IOException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/**
 * One non-blocking admission counter for all chat runners in this JVM, not one per session.
 * Two layers: a process-wide total ({@code maxConcurrent}) and, when the dispatch carries a
 * session id, a per-session total ({@code maxConcurrentPerSession}) so one session's fan-out
 * cannot consume the whole process budget. A {@code null} session key opts that lane out of
 * per-session accounting (process cap still applies); legacy callers stay unaffected.
 */
public final class SubagentAdmission {
    private static int active;
    /** Live leases by session key; the sentinel key holds leases launched without a session id. */
    private static final Map<String, Integer> ACTIVE_BY_SESSION = new HashMap<>();
    private static final String NO_SESSION = "";
    private SubagentAdmission() { }

    public static Lease acquire(String provider, String model) throws IOException {
        return acquire(SubagentConfig.load(), SubagentHarnessConfig.load(), provider, model, null);
    }

    /** Same as {@link #acquire(String, String)} with a session key for per-session accounting. */
    public static Lease acquire(String provider, String model, String sessionId) throws IOException {
        return acquire(SubagentConfig.load(), SubagentHarnessConfig.load(), provider, model, sessionId);
    }

    static synchronized Lease acquire(SubagentConfig config, String provider, String model) {
        return acquire(config, null, provider, model, null);
    }

    static synchronized Lease acquire(SubagentConfig config, String provider, String model, String sessionId) {
        return acquire(config, null, provider, model, sessionId);
    }

    /**
     * Admission with the session total: a parent session whose subagents already spent the
     * harness {@code defaultSessionTokenBudget} launches nothing more (a {@code null} harness
     * skips the session total — test seam only).
     */
    static synchronized Lease acquire(SubagentConfig config, SubagentHarnessConfig harness,
                                      String provider, String model, String sessionId) {
        validateRoute(config, provider, model);
        String key = sessionKey(sessionId);
        SubagentSessionTally tally = harness == null ? null
                : SubagentSessionTally.forSession(key, harness.defaultSessionTokenBudget());
        if (tally != null && tally.exhausted()) {
            throw new IllegalStateException(String.format(Locale.ROOT,
                    "Session subagent budget reached (%,.0f of %,d billed-equivalent tokens for session %s). "
                            + "Raise it with /subagent-config session-budget <tokens|unlimited> or the web "
                            + "settings. No subagent was launched.",
                    tally.billed(), tally.limit(), key.isEmpty() ? "(unknown)" : key));
        }
        if (config.maxConcurrent() >= 0 && active >= config.maxConcurrent()) {
            throw new IllegalStateException("Subagent concurrency limit reached (" + active + "/" + config.maxConcurrent()
                    + "). Wait for a running child to finish or change /subagent-config max. No subagent was launched.");
        }
        if (config.maxConcurrentPerSession() >= 0) {
            int sessionActive = ACTIVE_BY_SESSION.getOrDefault(key, 0);
            if (sessionActive >= config.maxConcurrentPerSession()) {
                throw new IllegalStateException("Session subagent limit reached (" + sessionActive + "/"
                        + config.maxConcurrentPerSession() + " for session " + (key.isEmpty() ? "(unknown)" : key)
                        + "). Wait for a running child to finish or change /subagent-config per-session. No subagent was launched.");
            }
        }
        active++;
        ACTIVE_BY_SESSION.merge(key, 1, Integer::sum);
        return new Lease(key, tally);
    }

    /** A running child keeps its existing lease when switching route. */
    public static void validateRoute(String provider, String model) throws IOException {
        validateRoute(SubagentConfig.load(), provider, model);
    }

    static void validateRoute(SubagentConfig config, String provider, String model) {
        if (!config.bannedModels().isEmpty() && (model == null || model.isBlank())) {
            throw new IllegalStateException("Subagent model cannot be verified against model bans on this route; select an explicit model or use direct-model chat. No subagent was launched.");
        }
        String ban = config.matchingBan(provider, model);
        if (ban != null) throw new IllegalStateException("Subagent model '" + model + "' is banned by pattern '" + ban + "' (/subagent-config). No subagent was launched.");
    }

    public static synchronized int activeCount() { return active; }

    /** Live leases for one session key; the sentinel key counts launches without a session id. */
    public static synchronized int activeCountForSession(String sessionId) {
        return ACTIVE_BY_SESSION.getOrDefault(sessionKey(sessionId), 0);
    }

    /** Sessions with at least one live lease — surfaced by /subagent-config status. */
    public static synchronized Map<String, Integer> activeBySession() {
        Map<String, Integer> snapshot = new HashMap<>();
        for (Iterator<Map.Entry<String, Integer>> it = ACTIVE_BY_SESSION.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Integer> entry = it.next();
            if (entry.getValue() != null && entry.getValue() > 0) snapshot.put(entry.getKey(), entry.getValue());
        }
        return snapshot;
    }

    private static String sessionKey(String sessionId) {
        return sessionId == null || sessionId.isBlank() ? NO_SESSION : sessionId.strip();
    }

    /** Idempotent so failure cleanup and normal completion can safely share ownership. */
    public static final class Lease implements AutoCloseable {
        private boolean closed;
        private final String sessionKey;
        private final SubagentSessionTally sessionTally;
        private Lease(String sessionKey, SubagentSessionTally sessionTally) {
            this.sessionKey = sessionKey;
            this.sessionTally = sessionTally;
        }

        /** The parent session's shared total this run charges; null when disabled. */
        public SubagentSessionTally sessionTally() { return sessionTally; }
        @Override public void close() {
            synchronized (SubagentAdmission.class) {
                if (closed) return;
                closed = true;
                active--;
                int remaining = ACTIVE_BY_SESSION.merge(sessionKey, -1, Integer::sum);
                if (remaining <= 0) ACTIVE_BY_SESSION.remove(sessionKey);
            }
        }
    }
}

/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.config.ChatProviderRegistry;
import ai.kompile.cli.main.chat.enforcer.EnforcerDecision;
import ai.kompile.cli.main.chat.enforcer.JudgementRecord;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * {@code /policy-enforce}: a periodic policy-adherence audit for long chats, where repeated
 * compaction can make the agent drift from requirements the user set early on.
 *
 * <p>The user keeps a checklist of policy items (stored exactly like reminders, through
 * {@link ReminderManager}, in session and project scopes). Every {@code n} completed turns or
 * every interval (the {@code /loop} duration grammar), the chat launches the configured
 * {@code task} subagent with the checklist and the tail of the append-only session transcript,
 * which still holds what compaction removed from the live context. The auditor answers in the
 * {@link EnforcerDecision} verdict shape. A violation is reported to the user and handed to the
 * main agent as an interrupting message naming what to fix; a pass is one status line.</p>
 */
public final class PolicyEnforceManager implements AutoCloseable {

    static final String TAG = "kompile_policy_enforcement";
    static final String OPEN_TAG = "<" + TAG + ">";
    static final String CLOSE_TAG = "</" + TAG + ">";
    static final String DEFAULT_AUDITOR = "code-reviewer";
    /** An audit is a subagent run; firing more often than this only queues them up. */
    static final long MIN_INTERVAL_MS = 60_000;
    static final int MAX_TURNS = 10_000;
    static final int TRANSCRIPT_TAIL_CHARS = 60_000;
    static final String NOUN = "policy item";

    private static final String SESSION_ITEMS_SUFFIX = ".policies.json";
    private static final String SESSION_CONFIG_SUFFIX = ".policy-enforce.json";
    private static final String PROJECT_ITEMS_FILE = "chat-policies.json";
    private static final String PROJECT_CONFIG_FILE = "chat-policy-enforce.json";
    private static final int SCHEMA_VERSION = 1;

    /** Launches the auditor subagent (the chat's {@code task} tool) and returns its final text. */
    @FunctionalInterface
    public interface AuditRunner {
        String run(Auditor auditor, String prompt) throws Exception;
    }

    /** Hands enforcement to the main agent, interrupting a running turn; false when not delivered. */
    @FunctionalInterface
    public interface Enforcer {
        boolean deliver(String message);
    }

    /** The {@code task} auth routes an auditor may name. */
    public static final List<String> AUTHENTICATION_METHODS = List.of("oauth", "native", "api-key");

    /**
     * The {@code task} subagent that audits, carrying every {@code task} argument that picks the
     * child and its route: an agent type or a role, then model, thinking, provider,
     * authentication method and workflow purpose. Blank fields are null and inherit the chat's
     * own delegation defaults; with no role the agent type defaults to {@value #DEFAULT_AUDITOR}.
     */
    public record Auditor(String agentType, String role, String model, String thinking,
                          String provider, String authenticationMethod, String purpose) {
        public static final Auditor DEFAULT = new Auditor(null, null, null, null, null, null, null);

        public Auditor {
            role = blankToNull(role);
            agentType = role != null ? null : Objects.requireNonNullElse(blankToNull(agentType), DEFAULT_AUDITOR);
            model = blankToNull(model);
            thinking = blankToNull(thinking);
            provider = blankToNull(provider);
            authenticationMethod = blankToNull(authenticationMethod);
            purpose = blankToNull(purpose);
        }

        public String describe() {
            String who = role != null ? "role " + role : agentType;
            List<String> route = new ArrayList<>();
            String target = provider != null && model != null ? provider + "/" + model
                    : model != null ? model : provider != null ? "provider " + provider : null;
            if (target != null) route.add(target);
            if (authenticationMethod != null) route.add("auth " + authenticationMethod);
            if (thinking != null) route.add("thinking " + thinking);
            if (purpose != null) route.add("purpose " + purpose);
            return route.isEmpty() ? who : who + " (" + String.join(", ", route) + ")";
        }

        /** The {@code task} tool arguments that select this auditor, in schema names. */
        public Map<String, String> taskArguments() {
            Map<String, String> arguments = new LinkedHashMap<>();
            if (role != null) arguments.put("role", role);
            else arguments.put("agent_type", agentType);
            if (model != null) arguments.put("model", model);
            if (thinking != null) arguments.put("thinking", thinking);
            if (provider != null) arguments.put("provider", provider);
            if (authenticationMethod != null) arguments.put("authentication_method", authenticationMethod);
            if (purpose != null) arguments.put("purpose", purpose);
            return arguments;
        }

        /** What is wrong with this auditor, or null. Agent types and roles are checked when the task runs. */
        public String validate() {
            if (authenticationMethod != null && !AUTHENTICATION_METHODS.contains(authenticationMethod)) {
                return "authentication_method must be one of " + String.join(", ", AUTHENTICATION_METHODS)
                        + ", not '" + authenticationMethod + "'.";
            }
            if (provider != null && ChatProviderRegistry.find(provider) == null) {
                return "Unknown provider '" + provider + "'; resolve_model action=providers lists registered ids.";
            }
            for (String value : new String[] {agentType, role, model, thinking, provider}) {
                if (value != null && value.chars().anyMatch(Character::isWhitespace)) {
                    return "'" + value + "' cannot contain whitespace.";
                }
            }
            if (purpose != null && purpose.chars().anyMatch(Character::isISOControl)) {
                return "purpose must be a single line.";
            }
            return null;
        }
    }

    /** When audits fire: every {@code turns} completed turns, every {@code intervalMs}, or never. */
    record Trigger(int turns, long intervalMs) {
        static final Trigger OFF = new Trigger(0, 0);

        boolean isOff() {
            return turns == 0 && intervalMs == 0;
        }

        String describe() {
            if (turns > 0) return "every " + turns + " turn" + (turns == 1 ? "" : "s");
            if (intervalMs > 0) return "every " + BoundedLoopManager.formatDurationMs(intervalMs);
            return "off";
        }

        /** The persisted form: what the user typed, without a leading {@code every}. */
        static String normalize(String text) {
            String value = text == null ? "" : text.strip().toLowerCase(Locale.ROOT);
            return value.startsWith("every ") ? value.substring("every ".length()).strip() : value;
        }

        /** {@code 10}, {@code 10 turns}, {@code 30m}, {@code 2h30m}, {@code off}; null when invalid. */
        static Trigger parse(String text) {
            if (text == null) return null;
            String value = normalize(text);
            if (value.equals("off") || value.equals("never") || value.equals("0")) return OFF;
            String count = value.replaceFirst("\\s*turns?$", "");
            if (count.matches("[0-9]{1,5}")) {
                int turns = Integer.parseInt(count);
                return turns >= 1 && turns <= MAX_TURNS ? new Trigger(turns, 0) : null;
            }
            if (ScheduledLoopManager.isInterval(value)) {
                long ms = ScheduledLoopManager.parseIntervalMs(value);
                return ms >= MIN_INTERVAL_MS ? new Trigger(0, ms) : null;
            }
            return null;
        }
    }

    /**
     * One scope's persisted configuration: its items, its trigger as typed (without a leading
     * {@code every}), and its auditor. A null trigger or auditor falls back to the project scope
     * and then the defaults; the auditor applies as a unit.
     */
    public record ScopeConfig(List<String> items, String every, Auditor auditor) {
        public ScopeConfig {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    /** One scope's persisted trigger and auditor. */
    private record Settings(String every, Auditor auditor) {
        static final Settings EMPTY = new Settings(null, null);
    }

    private final ObjectMapper mapper;
    private final ReminderManager items;
    private final Path sessionConfig;
    private final Path projectConfig;
    private final String sessionId;
    private final AuditRunner runner;
    private final Enforcer enforcer;
    private final Consumer<String> notices;
    private final Supplier<Path> transcript;
    private final Consumer<JudgementRecord> judgements;
    private final Executor auditExecutor;
    private final TerminalRenderer renderer;

    private final AtomicInteger turnsSinceAudit = new AtomicInteger();
    private final AtomicBoolean auditing = new AtomicBoolean();
    private final AtomicInteger auditCount = new AtomicInteger();
    private volatile String lastResult;
    private volatile Instant lastAuditAt;
    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> timer;
    private long armedIntervalMs;
    private boolean closed;

    private PolicyEnforceManager(Builder builder) {
        this.mapper = Objects.requireNonNull(builder.mapper, "mapper");
        this.items = ReminderManager.forStorage(mapper, builder.sessionItems, builder.projectItems, NOUN);
        this.sessionConfig = builder.sessionConfig.toAbsolutePath().normalize();
        this.projectConfig = builder.projectConfig.toAbsolutePath().normalize();
        this.sessionId = builder.sessionId;
        this.runner = builder.runner;
        this.enforcer = builder.enforcer;
        this.notices = builder.notices != null ? builder.notices : ignored -> { };
        this.transcript = builder.transcript != null ? builder.transcript : () -> null;
        this.judgements = builder.judgements != null ? builder.judgements : ignored -> { };
        this.auditExecutor = builder.auditExecutor != null ? builder.auditExecutor : Runnable::run;
        this.renderer = builder.renderer;
    }

    /** Storage under the standard locations: {@code ~/.kompile/conversations} and {@code <project>/.kompile}. */
    public static Builder builder(ObjectMapper mapper, String sessionId, Path workingDirectory) {
        return new Builder(mapper, sessionId,
                ReminderManager.sessionStateFile(sessionId, SESSION_ITEMS_SUFFIX),
                ReminderManager.projectMetadataFile(workingDirectory, PROJECT_ITEMS_FILE),
                ReminderManager.sessionStateFile(sessionId, SESSION_CONFIG_SUFFIX),
                ReminderManager.projectMetadataFile(workingDirectory, PROJECT_CONFIG_FILE));
    }

    /** Explicit storage paths, for tests and embedded callers. */
    static Builder builder(ObjectMapper mapper, String sessionId, Path sessionItems, Path projectItems,
                           Path sessionConfig, Path projectConfig) {
        return new Builder(mapper, sessionId, sessionItems, projectItems, sessionConfig, projectConfig);
    }

    public static final class Builder {
        private final ObjectMapper mapper;
        private final String sessionId;
        private final Path sessionItems;
        private final Path projectItems;
        private final Path sessionConfig;
        private final Path projectConfig;
        private AuditRunner runner;
        private Enforcer enforcer;
        private Consumer<String> notices;
        private Supplier<Path> transcript;
        private Consumer<JudgementRecord> judgements;
        private Executor auditExecutor;
        private TerminalRenderer renderer;

        private Builder(ObjectMapper mapper, String sessionId, Path sessionItems, Path projectItems,
                        Path sessionConfig, Path projectConfig) {
            this.mapper = mapper;
            this.sessionId = sessionId;
            this.sessionItems = sessionItems;
            this.projectItems = projectItems;
            this.sessionConfig = sessionConfig;
            this.projectConfig = projectConfig;
        }

        /** Without a runner and enforcer the manager edits configuration only (web input). */
        public Builder runner(AuditRunner runner) { this.runner = runner; return this; }
        public Builder enforcer(Enforcer enforcer) { this.enforcer = enforcer; return this; }
        public Builder notices(Consumer<String> notices) { this.notices = notices; return this; }
        public Builder transcript(Supplier<Path> transcript) { this.transcript = transcript; return this; }
        public Builder judgements(Consumer<JudgementRecord> judgements) { this.judgements = judgements; return this; }
        /** Where audits run; the default runs them on the calling thread. */
        public Builder auditExecutor(Executor auditExecutor) { this.auditExecutor = auditExecutor; return this; }
        public Builder renderer(TerminalRenderer renderer) { this.renderer = renderer; return this; }
        public PolicyEnforceManager build() { return new PolicyEnforceManager(this); }
    }

    /** Live chats in this process by session id, so the {@code policy_enforce} tool can reach them. */
    private static final Map<String, PolicyEnforceManager> LIVE = new ConcurrentHashMap<>();

    /** The live chat manager for {@code sessionId} in this process, or null. */
    public static PolicyEnforceManager live(String sessionId) {
        return sessionId == null ? null : LIVE.get(sessionId);
    }

    /** Arms the interval timer from the persisted configuration; turn triggers need no arming. */
    public void start() {
        if (isLive() && sessionId != null) LIVE.put(sessionId, this);
        reschedule();
    }

    /** What is wrong with a trigger value ({@code 10}, {@code 30m}, {@code off}), or null. */
    public static String validateTrigger(String value) {
        return Trigger.parse(value) == null ? invalidTrigger(value) : null;
    }

    // ========================================================================
    // Slash command
    // ========================================================================

    /**
     * {@code /policy-enforce} (session scope) and {@code /policy-enforce-global} (project scope).
     * Bare shows status; arbitrary text adds an item, like {@code /reminder}.
     */
    public String handleCommand(ReminderManager.Scope scope, String arguments) {
        String input = arguments == null ? "" : arguments.strip();
        String[] parts = input.split("\\s+", 2);
        String operation = parts[0].toLowerCase(Locale.ROOT);
        String rest = parts.length > 1 ? parts[1].strip() : "";
        try {
            return switch (operation) {
                case "", "status" -> status();
                case "list" -> formatItems(scope);
                case "add" -> rest.isEmpty() ? usage(scope) : addItem(scope, rest);
                case "remove", "rm" -> removeItem(scope, rest);
                case "clear" -> clearItems(scope);
                case "every" -> setTrigger(scope, rest);
                case "off" -> setTrigger(scope, "off");
                case "reset" -> resetTrigger(scope);
                case "agent", "auditor" -> auditorCommand(scope, rest);
                case "run", "now" -> runNow();
                case "help", "--help", "-h" -> usage(scope);
                default -> addItem(scope, input);
            };
        } catch (IOException e) {
            return "Could not update " + scope.displayName() + " policy enforcement: " + e.getMessage();
        }
    }

    // ========================================================================
    // Configuration API (slash command, wizard, policy_enforce tool)
    // ========================================================================

    /** True when this manager can run audits (a live chat), not only edit configuration. */
    public boolean isLive() {
        return runner != null && enforcer != null;
    }

    public String addItem(ReminderManager.Scope scope, String text) throws IOException {
        return itemsChanged(items.add(scope, text).message());
    }

    /** Removes the item numbered {@code number} in {@code /policy-enforce list} for the scope. */
    public String removeItem(ReminderManager.Scope scope, String number) throws IOException {
        int index;
        try {
            index = Integer.parseInt(number.strip());
        } catch (NumberFormatException e) {
            return "Give the item number from " + commandFor(scope) + " list, e.g. " + commandFor(scope) + " remove 2.";
        }
        String removed = items.remove(scope, index);
        if (removed == null) {
            return "No " + scope.displayName() + " " + NOUN + " #" + index + "; " + commandFor(scope) + " list shows the numbers.";
        }
        return itemsChanged("Removed " + scope.displayName() + " " + NOUN + " #" + index + ": " + removed);
    }

    public String clearItems(ReminderManager.Scope scope) throws IOException {
        int cleared = items.clear(scope);
        return itemsChanged("Cleared " + cleared + " " + scope.displayName() + " " + NOUN + (cleared == 1 ? "." : "s."));
    }

    /** Adding the first item or clearing the last one arms or disarms the interval timer. */
    private String itemsChanged(String message) {
        reschedule();
        return message;
    }

    /** The scope's own persisted items, trigger and auditor, without fallbacks. */
    public ScopeConfig scopeConfig(ReminderManager.Scope scope) throws IOException {
        Settings settings = readSettings(scope);
        return new ScopeConfig(items.list(scope), settings.every(), settings.auditor());
    }

    /**
     * Replaces the scope's items, trigger and auditor in one step (the wizard's Save). Everything
     * is validated before anything is written; an invalid value throws and writes nothing.
     */
    public String saveScope(ReminderManager.Scope scope, ScopeConfig config) throws IOException {
        String every = config.every() == null ? null : Trigger.normalize(config.every());
        if (every != null && Trigger.parse(every) == null) throw new IllegalArgumentException(invalidTrigger(every));
        if (config.auditor() != null && config.auditor().validate() != null) {
            throw new IllegalArgumentException(config.auditor().validate());
        }
        List<String> rejected = new ArrayList<>();
        if (!config.items().equals(items.list(scope))) {
            items.clear(scope);
            for (String item : config.items()) {
                ReminderManager.AddResult added = items.add(scope, item);
                if (!added.added()) rejected.add(added.message());
            }
        }
        writeSettings(scope, new Settings(every, config.auditor()));
        turnsSinceAudit.set(0);
        reschedule();
        int count = items.list(scope).size();
        StringBuilder message = new StringBuilder("Saved " + scope.displayName() + " policy enforcement: ")
                .append(count).append(' ').append(NOUN).append(count == 1 ? "" : "s").append(", trigger ")
                .append(effectiveTrigger().describe()).append(", auditor ").append(effectiveAuditor().describe()).append('.');
        rejected.forEach(reason -> message.append("\n  Not added: ").append(reason));
        return message.toString();
    }

    static String usage(ReminderManager.Scope scope) {
        String command = scope == ReminderManager.Scope.SESSION ? "/policy-enforce" : "/policy-enforce-global";
        return "Usage: " + command + "          (opens the wizard in the terminal; status elsewhere)\n"
                + "       " + command + " status | <item> | add <item> | list | remove <n> | clear\n"
                + "       " + command + " every <n> | every <duration> | off | reset\n"
                + "       " + command + " agent [<agent-type>|role:<name>] [model <id>] [thinking <level>]\n"
                + "             [provider <id>] [auth oauth|native|api-key] [purpose <id>] | agent reset\n"
                + "       " + command + " run      (audit now)\n"
                + "  n = completed turns; duration uses the /loop grammar (30m, 1h, 2h30m; minimum "
                + BoundedLoopManager.formatDurationMs(MIN_INTERVAL_MS) + ").\n"
                + "  Items, trigger and auditor set here apply to "
                + (scope == ReminderManager.Scope.SESSION
                        ? "this session; trigger and auditor override /policy-enforce-global."
                        : "every session in this project.");
    }

    static String invalidTrigger(String value) {
        return "Invalid trigger: '" + value + "'. Use a turn count (every 10), a /loop duration "
                + "(every 30m; minimum " + BoundedLoopManager.formatDurationMs(MIN_INTERVAL_MS)
                + "), or off.";
    }

    /** {@code value}: {@code 10}, {@code 10 turns}, a {@code /loop} duration, or {@code off}. */
    public String setTrigger(ReminderManager.Scope scope, String value) throws IOException {
        Trigger trigger = Trigger.parse(value);
        if (trigger == null) return invalidTrigger(value);
        Settings current = readSettings(scope);
        writeSettings(scope, new Settings(Trigger.normalize(value), current.auditor()));
        turnsSinceAudit.set(0);
        reschedule();
        Trigger effective = effectiveTrigger();
        String message = "Policy audits " + (trigger.isOff() ? "turned off" : "set to " + trigger.describe())
                + " for " + scope.displayName() + " scope.";
        if (!effective.equals(trigger)) message += " Effective: " + effective.describe() + ".";
        if (!trigger.isOff() && numberedItems().isEmpty()) {
            message += " No policy items yet, so nothing is audited until you add one with "
                    + commandFor(scope) + " <item>.";
        }
        return message;
    }

    /** Removes the scope's own trigger so the next scope's (or off) applies. */
    public String resetTrigger(ReminderManager.Scope scope) throws IOException {
        Settings current = readSettings(scope);
        writeSettings(scope, new Settings(null, current.auditor()));
        reschedule();
        return "Removed the " + scope.displayName() + " trigger. Effective: " + effectiveTrigger().describe() + ".";
    }

    /** Replaces the scope's auditor as a unit; an invalid auditor is reported and nothing is written. */
    public String setAuditor(ReminderManager.Scope scope, Auditor auditor) throws IOException {
        String invalid = auditor.validate();
        if (invalid != null) return "Invalid auditor: " + invalid;
        writeSettings(scope, new Settings(readSettings(scope).every(), auditor));
        return "Policy auditor set to " + auditor.describe() + " for " + scope.displayName() + " scope.";
    }

    /** Removes the scope's own auditor so the project's (or the default) applies. */
    public String resetAuditor(ReminderManager.Scope scope) throws IOException {
        writeSettings(scope, new Settings(readSettings(scope).every(), null));
        return "Removed the " + scope.displayName() + " auditor. Effective: " + effectiveAuditor().describe() + ".";
    }

    private static final List<String> AUDITOR_KEYS = List.of("model", "thinking", "provider", "auth", "purpose");

    /** {@code agent [<type>|role:<name>] [model <id>] [thinking <level>] [provider <id>] [auth <m>] [purpose <id>]}. */
    private String auditorCommand(ReminderManager.Scope scope, String text) throws IOException {
        if (text.isEmpty()) {
            return "Auditor: " + effectiveAuditor().describe() + "\n" + usage(scope);
        }
        if (text.equalsIgnoreCase("reset")) return resetAuditor(scope);
        String[] tokens = text.split("\\s+");
        int start = 0;
        String agent = null;
        String role = null;
        if (!AUDITOR_KEYS.contains(tokens[0].toLowerCase(Locale.ROOT))) {
            start = 1;
            if (tokens[0].toLowerCase(Locale.ROOT).startsWith("role:")) {
                role = tokens[0].substring("role:".length());
                if (role.isBlank()) return "Role name cannot be blank.\n" + usage(scope);
            } else {
                agent = tokens[0];
            }
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (int i = start; i < tokens.length; i++) {
            String key = tokens[i].toLowerCase(Locale.ROOT);
            if (!AUDITOR_KEYS.contains(key) || i + 1 >= tokens.length) {
                return "Unexpected '" + tokens[i] + "'.\n" + usage(scope);
            }
            values.put(key, tokens[++i]);
        }
        return setAuditor(scope, new Auditor(agent, role, values.get("model"), values.get("thinking"),
                values.get("provider"), values.get("auth"), values.get("purpose")));
    }

    /** Starts an audit now; reports why when it cannot. */
    public String runNow() {
        return triggerAudit("manual", true);
    }

    public String status() {
        StringBuilder out = new StringBuilder("Policy enforcement\n");
        Trigger trigger = effectiveTrigger();
        out.append("  Trigger: ").append(trigger.describe());
        if (!trigger.isOff() && numberedItems().isEmpty()) {
            out.append(" (inactive: no policy items, so nothing is audited)");
        } else if (trigger.turns() > 0) {
            out.append(" (").append(Math.max(0, trigger.turns() - turnsSinceAudit.get())).append(" to go)");
        }
        long delay = nextTimerDelayMs();
        if (delay >= 0) out.append(" (next in ").append(BoundedLoopManager.formatDurationMs(delay)).append(')');
        out.append("\n  Auditor: task ").append(effectiveAuditor().describe()).append('\n');
        out.append("  Last audit: ").append(lastResult == null ? "none yet"
                : lastResult + " (" + BoundedLoopManager.formatDurationMs(
                        Duration.between(lastAuditAt, Instant.now()).toMillis()) + " ago)");
        if (auditing.get()) out.append(" · audit running");
        out.append('\n');
        List<String> numbered = numberedItems();
        if (numbered.isEmpty()) {
            out.append("  No policy items. Add one: /policy-enforce <item> or /policy-enforce-global <item>");
        } else {
            out.append("  Items (").append(numbered.size()).append("):");
            numbered.forEach(item -> out.append("\n    ").append(item));
        }
        if (runner == null) {
            out.append("\n  Audits fire inside a live chat process; this view edits configuration only.");
        }
        return out.toString();
    }

    private String formatItems(ReminderManager.Scope scope) throws IOException {
        List<String> list = items.list(scope);
        if (list.isEmpty()) return "No " + scope.displayName() + " policy items configured.";
        StringBuilder out = new StringBuilder(Character.toUpperCase(scope.displayName().charAt(0))
                + scope.displayName().substring(1) + " policy items (" + list.size() + "):");
        for (int i = 0; i < list.size(); i++) out.append("\n  ").append(i + 1).append(". ").append(list.get(i));
        return out.toString();
    }

    private static String commandFor(ReminderManager.Scope scope) {
        return scope == ReminderManager.Scope.SESSION ? "/policy-enforce" : "/policy-enforce-global";
    }

    // ========================================================================
    // Triggers
    // ========================================================================

    /**
     * Called once per completed chat turn. Turns completed while an audit runs, or while no
     * policy item exists, do not count: with nothing to check there is nothing to audit, and
     * adding the first item must not fire an audit for turns that passed before it existed.
     */
    public void onTurnCompleted() {
        if (runner == null) return;
        Trigger trigger = effectiveTrigger();
        boolean hasItems = !numberedItems().isEmpty();
        // Items and triggers can also change from another chat or web input; follow them here.
        syncTimer(trigger, hasItems);
        if (!hasItems) {
            turnsSinceAudit.set(0);
            return;
        }
        if (auditing.get() || trigger.turns() <= 0) return;
        if (turnsSinceAudit.incrementAndGet() >= trigger.turns()) {
            triggerAudit(trigger.describe(), false);
        }
    }

    void onTimer() {
        triggerAudit(effectiveTrigger().describe(), false);
    }

    /**
     * Starts an audit on the audit executor. A manual run reports why it cannot start; an
     * automatic one stays quiet when there is nothing to audit or an audit is already running.
     */
    String triggerAudit(String reason, boolean manual) {
        if (runner == null || enforcer == null) {
            return "Policy audits run inside a live chat process; nothing was started.";
        }
        List<String> numbered = numberedItems();
        if (numbered.isEmpty()) {
            return manual ? "No policy items configured; add one with /policy-enforce <item>." : null;
        }
        if (!auditing.compareAndSet(false, true)) {
            return manual ? "A policy audit is already running." : null;
        }
        turnsSinceAudit.set(0);
        int number = auditCount.incrementAndGet();
        Auditor auditor = effectiveAuditor();
        if (!manual) {
            notices.accept(paint(TerminalRenderer::dim, "  [policy] audit #" + number + " started ("
                    + reason + ") · " + auditor.describe()));
        }
        try {
            auditExecutor.execute(() -> {
                try {
                    runAudit(number, auditor, numbered, reason);
                } finally {
                    turnsSinceAudit.set(0);
                    auditing.set(false);
                }
            });
        } catch (RuntimeException rejected) {
            auditing.set(false);
            return "Could not start the policy audit: " + rejected.getMessage();
        }
        return "Policy audit #" + number + " started · " + auditor.describe()
                + " (" + numbered.size() + " item" + (numbered.size() == 1 ? "" : "s") + ")";
    }

    /** Re-arms the timer when its wanted state (armed, interval) no longer matches the configuration. */
    private synchronized void syncTimer(Trigger trigger, boolean hasItems) {
        long wanted = hasItems ? trigger.intervalMs() : 0;
        if (wanted != armedIntervalMs) reschedule();
    }

    /** The timer runs only for an interval trigger with at least one policy item. */
    private synchronized void reschedule() {
        if (timer != null) {
            timer.cancel(false);
            timer = null;
        }
        armedIntervalMs = 0;
        if (closed || runner == null) return;
        long interval = effectiveTrigger().intervalMs();
        if (interval <= 0 || numberedItems().isEmpty()) return;
        armedIntervalMs = interval;
        if (scheduler == null) {
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "policy-enforce-timer");
                thread.setDaemon(true);
                return thread;
            });
        }
        timer = scheduler.scheduleAtFixedRate(() -> {
            try {
                onTimer();
            } catch (RuntimeException e) {
                notices.accept(paint(TerminalRenderer::yellow, "  [policy] timer audit failed: " + e.getMessage()));
            }
        }, interval, interval, TimeUnit.MILLISECONDS);
    }

    private synchronized long nextTimerDelayMs() {
        return timer == null ? -1 : Math.max(0, timer.getDelay(TimeUnit.MILLISECONDS));
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (sessionId != null) LIVE.remove(sessionId, this);
        if (timer != null) timer.cancel(false);
        timer = null;
        armedIntervalMs = 0;
        if (scheduler != null) scheduler.shutdownNow();
        scheduler = null;
    }

    // ========================================================================
    // The audit
    // ========================================================================

    private void runAudit(int number, Auditor auditor, List<String> numbered, String reason) {
        long started = System.nanoTime();
        String raw;
        try {
            raw = runner.run(auditor, auditPrompt(numbered));
        } catch (Exception e) {
            String detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            finish(number, "failed", false, null, detail);
            notices.accept(paint(TerminalRenderer::yellow, "  ⚠ [policy] audit #" + number + " failed ("
                    + auditor.describe() + "): " + detail + " — nothing enforced"));
            return;
        }
        String elapsed = BoundedLoopManager.formatDurationMs(Duration.ofNanos(System.nanoTime() - started).toMillis());
        EnforcerDecision decision = EnforcerDecision.parse(mapper, raw);
        // EnforcerDecision fails open ("...; failing open") when the verdict is missing or not
        // actionable; for an audit that is no verdict at all, reported as such, never a silent pass.
        if (decision.isCompliant() && decision.getReasoning().contains("failing open")) {
            finish(number, "inconclusive", true, decision, raw);
            notices.accept(paint(TerminalRenderer::yellow, "  ⚠ [policy] audit #" + number + " inconclusive ("
                    + auditor.describe() + ", " + elapsed + "): " + decision.getReasoning()
                    + " — nothing enforced"));
            return;
        }
        if (decision.isCompliant()) {
            finish(number, numbered.size() + "/" + numbered.size() + " OK", true, decision, raw);
            notices.accept(paint(TerminalRenderer::green, "  ✓ [policy] audit #" + number + " · "
                    + numbered.size() + "/" + numbered.size() + " items OK")
                    + paint(TerminalRenderer::dim, " · " + auditor.describe() + " · " + elapsed
                    + (decision.getReasoning().isBlank() ? "" : " — " + decision.getReasoning())));
            return;
        }

        List<String> violations = decision.getViolations();
        finish(number, violations.size() + " violation" + (violations.size() == 1 ? "" : "s"), false, decision, raw);
        boolean delivered = enforcer.deliver(enforcementMessage(number, decision, numbered));
        notices.accept(report(number, auditor, elapsed, reason, decision, numbered.size(), delivered));
    }

    private void finish(int number, String result, boolean compliant, EnforcerDecision decision, String raw) {
        lastResult = "#" + number + " " + result;
        lastAuditAt = Instant.now();
        try {
            judgements.accept(JudgementRecord.builder()
                    .sessionId(sessionId)
                    .phase("POLICY_AUDIT")
                    .attempt(number)
                    .judgeMode("llm")
                    .backend("task")
                    .compliant(compliant)
                    .severity(decision == null ? "info" : decision.getSeverity())
                    .violations(decision == null ? List.of() : decision.getViolations())
                    .correctionPrompt(decision == null ? null : decision.getCorrectionPrompt())
                    .reasoning(decision == null ? result : decision.getReasoning())
                    .status(result)
                    .judgeRawResponse(raw == null ? null : truncate(raw, 8_000))
                    .build());
        } catch (RuntimeException ignored) {
            // The judgement log is bookkeeping; it never decides whether enforcement happens.
        }
    }

    private String report(int number, Auditor auditor, String elapsed, String reason,
                          EnforcerDecision decision, int itemCount, boolean delivered) {
        List<String> violations = decision.getViolations();
        StringBuilder out = new StringBuilder();
        out.append(paint(TerminalRenderer::red, "  ━━ Policy enforcement · audit #" + number + " · "
                + violations.size() + " violation" + (violations.size() == 1 ? "" : "s") + " ━━"))
                .append(paint(TerminalRenderer::dim, "  " + auditor.describe() + " · " + elapsed + " · " + reason));
        for (String violation : violations) {
            out.append('\n').append(paint(TerminalRenderer::red, "  ✗ ")).append(violation);
        }
        int ok = itemCount - violations.size();
        if (ok > 0) {
            out.append('\n').append(paint(TerminalRenderer::green, "  ✓ " + ok + " other item"
                    + (ok == 1 ? "" : "s") + " OK"));
        }
        out.append('\n').append(paint(TerminalRenderer::bold, "  Fix: ")).append(decision.getCorrectionPrompt());
        out.append('\n').append(delivered
                ? paint(TerminalRenderer::yellow, "  → Interrupting the agent with the required fixes")
                : paint(TerminalRenderer::yellow, "  → Could not deliver to the agent (the chat is not "
                        + "accepting input); send the fix yourself"));
        return out.toString();
    }

    static String enforcementMessage(int number, EnforcerDecision decision, List<String> numbered) {
        StringBuilder out = new StringBuilder(OPEN_TAG).append('\n');
        out.append("Policy audit #").append(number).append(" found that you are not following requirements "
                + "the user configured for this chat. Stop your current approach and fix these before "
                + "doing anything else.\n\nViolations:\n");
        List<String> violations = decision.getViolations();
        for (int i = 0; i < violations.size(); i++) {
            out.append(i + 1).append(". ").append(violations.get(i)).append('\n');
        }
        out.append("\nRequired fixes:\n").append(decision.getCorrectionPrompt()).append('\n');
        out.append("\nAll policy items (keep following every one of them):\n");
        numbered.forEach(item -> out.append(item).append('\n'));
        out.append("\nReply by acknowledging each violation and what you did to fix it, then continue "
                + "the user's task.\n").append(CLOSE_TAG);
        return out.toString();
    }

    String auditPrompt(List<String> numbered) {
        Path transcriptFile = transcript.get();
        String tail = transcriptTail(transcriptFile);
        StringBuilder out = new StringBuilder();
        out.append("You are a policy-adherence auditor for a long-running coding-agent chat. Long chats are "
                + "compacted repeatedly, and the agent can drift from or forget requirements the user set. "
                + "Audit the agent's recent behavior against EVERY policy item below.\n\nPolicy items:\n");
        numbered.forEach(item -> out.append(item).append('\n'));
        out.append("\nEvidence:\n");
        if (transcriptFile != null) {
            out.append("- Full session transcript (append-only, never compacted): ").append(transcriptFile).append('\n');
        }
        out.append("- The most recent part of that transcript is included below. Read more of it, or "
                + "inspect the working tree, only when you need more evidence.\n");
        out.append("\nRules:\n"
                + "- You are read-only: do not edit files, change git state, or start builds.\n"
                + "- Judge what the agent did and said, mainly in the most recent turns. Report a violation "
                + "only with concrete evidence (a quote, a tool call, a changed file). No evidence either way "
                + "means the item is followed.\n"
                + "- Report only policy items. Style or quality issues no item covers are not violations.\n"
                + "\nReply with ONLY this JSON object, no prose:\n"
                + "{\"compliant\": true|false, \"severity\": \"warning\"|\"error\", "
                + "\"violations\": [\"[#<item number>] <item> — <evidence>\"], "
                + "\"correction_prompt\": \"<exactly what the agent must do now to comply>\", "
                + "\"reasoning\": \"<one sentence on what you checked>\"}\n"
                + "When compliant is false, violations and correction_prompt are required.\n");
        out.append("\n<transcript_tail>\n").append(tail.isEmpty() ? "(transcript unavailable)" : tail)
                .append("\n</transcript_tail>\n");
        return out.toString();
    }

    /** The last {@link #TRANSCRIPT_TAIL_CHARS} bytes of the transcript, starting on a line boundary. */
    static String transcriptTail(Path file) {
        if (file == null || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return "";
        try (SeekableByteChannel channel = Files.newByteChannel(file, StandardOpenOption.READ)) {
            long size = channel.size();
            long start = Math.max(0, size - TRANSCRIPT_TAIL_CHARS);
            ByteBuffer buffer = ByteBuffer.allocate((int) (size - start));
            channel.position(start);
            while (buffer.hasRemaining() && channel.read(buffer) > 0) { }
            String text = new String(buffer.array(), 0, buffer.position(), StandardCharsets.UTF_8);
            if (start > 0) {
                int newline = text.indexOf('\n');
                if (newline >= 0) text = text.substring(newline + 1);
            }
            return text.strip();
        } catch (IOException e) {
            return "";
        }
    }

    // ========================================================================
    // Effective configuration
    // ========================================================================

    /** Project items first, then session items, numbered the way reminders are. */
    List<String> numberedItems() {
        List<String> numbered = new ArrayList<>();
        int number = 1;
        for (String item : listQuietly(ReminderManager.Scope.PROJECT)) numbered.add("#" + number++ + " [project] " + item);
        for (String item : listQuietly(ReminderManager.Scope.SESSION)) numbered.add("#" + number++ + " [session] " + item);
        return numbered;
    }

    Trigger effectiveTrigger() {
        String session = readSettingsQuietly(ReminderManager.Scope.SESSION).every();
        String every = session != null ? session : readSettingsQuietly(ReminderManager.Scope.PROJECT).every();
        Trigger trigger = Trigger.parse(every);
        return trigger == null ? Trigger.OFF : trigger;
    }

    /** The effective trigger, described ({@code every 10 turns}, {@code every 30m}, {@code off}). */
    public String describeTrigger() {
        return effectiveTrigger().describe();
    }

    /** The session auditor wins as a unit over the project's; the default is {@value #DEFAULT_AUDITOR}. */
    public Auditor effectiveAuditor() {
        for (ReminderManager.Scope scope : List.of(ReminderManager.Scope.SESSION, ReminderManager.Scope.PROJECT)) {
            Auditor auditor = readSettingsQuietly(scope).auditor();
            if (auditor != null) return auditor;
        }
        return Auditor.DEFAULT;
    }

    /** The last audit's outcome ({@code #3 7/7 OK}), or null before the first one. */
    public String lastResult() {
        return lastResult;
    }

    public boolean isAuditing() {
        return auditing.get();
    }

    private List<String> listQuietly(ReminderManager.Scope scope) {
        try {
            return items.list(scope);
        } catch (IOException e) {
            return List.of();
        }
    }

    private Settings readSettingsQuietly(ReminderManager.Scope scope) {
        try {
            return readSettings(scope);
        } catch (IOException e) {
            return Settings.EMPTY;
        }
    }

    private Settings readSettings(ReminderManager.Scope scope) throws IOException {
        Path path = configFor(scope);
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return Settings.EMPTY;
        JsonNode root = mapper.readTree(path.toFile());
        if (root == null || !root.isObject()) return Settings.EMPTY;
        List<String> fields = List.of("agent", "role", "model", "thinking", "provider", "authentication_method", "purpose");
        boolean hasAuditor = fields.stream().anyMatch(field -> text(root, field) != null);
        Auditor auditor = hasAuditor ? new Auditor(text(root, "agent"), text(root, "role"), text(root, "model"),
                text(root, "thinking"), text(root, "provider"), text(root, "authentication_method"),
                text(root, "purpose")) : null;
        return new Settings(text(root, "every"), auditor);
    }

    /** A non-blank text field, or null; schema-1 files wrote {@code "agent": ""} beside a role. */
    private static String text(JsonNode root, String field) {
        JsonNode node = root.get(field);
        return node == null || !node.isTextual() ? null : blankToNull(node.asText());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private synchronized void writeSettings(ReminderManager.Scope scope, Settings settings) throws IOException {
        Path path = configFor(scope);
        Path parent = path.getParent();
        Files.createDirectories(parent);
        ObjectNode root = mapper.createObjectNode();
        root.put("schemaVersion", SCHEMA_VERSION);
        if (settings.every() != null) root.put("every", settings.every());
        Auditor auditor = settings.auditor();
        if (auditor != null) {
            if (auditor.role() != null) root.put("role", auditor.role());
            else root.put("agent", auditor.agentType());
            putIfSet(root, "model", auditor.model());
            putIfSet(root, "thinking", auditor.thinking());
            putIfSet(root, "provider", auditor.provider());
            putIfSet(root, "authentication_method", auditor.authenticationMethod());
            putIfSet(root, "purpose", auditor.purpose());
        }
        Path temporary = Files.createTempFile(parent, "." + path.getFileName() + ".", ".tmp");
        try {
            mapper.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), root);
            try {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void putIfSet(ObjectNode root, String field, String value) {
        if (value != null) root.put(field, value);
    }

    private Path configFor(ReminderManager.Scope scope) {
        return scope == ReminderManager.Scope.SESSION ? sessionConfig : projectConfig;
    }

    private String paint(BiFunction<TerminalRenderer, String, String> style, String text) {
        return renderer == null ? text : style.apply(renderer, text);
    }

    private static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }
}

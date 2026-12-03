package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Limits for a chat's background commands, set with {@code /process-config}. The global file
 * ({@code ~/.kompile/process-limits.json}) applies to every session. A session's file, kept with
 * its process logs, overrides the global values for that session only. Test and exclusion
 * patterns from both files are combined. Every limit is off by default, so a command runs as
 * long as it needs to until someone sets one; {@code disable} switches them all off again
 * without forgetting them.
 */
public final class ProcessLimitsConfig {
    private ProcessLimitsConfig() { }

    static final String FILE_NAME = "process-limits.json";
    static final String ENABLED = "enabled";
    static final String MAX_RUNTIME = "maxRuntimeMinutes";
    static final String TEST_TIMEOUT = "testTimeoutMinutes";
    static final String IDLE_TIMEOUT = "idleTimeoutMinutes";
    static final String MAX_CONCURRENT = "maxConcurrent";
    static final String TEST_PATTERNS = "testPatterns";
    static final String EXCLUDE_PATTERNS = "excludePatterns";
    private static final List<String> FIELDS = List.of(ENABLED, MAX_RUNTIME, TEST_TIMEOUT, IDLE_TIMEOUT,
            MAX_CONCURRENT, TEST_PATTERNS, EXCLUDE_PATTERNS);
    /** Settings {@code set}/{@code unset} edit; the rest have their own subcommands. */
    private static final List<String> VALUE_FIELDS = List.of(MAX_RUNTIME, TEST_TIMEOUT, IDLE_TIMEOUT, MAX_CONCURRENT);
    /** One week, the same ceiling the watchdog's idle timeout uses. */
    static final long MAX_MINUTES = 10_080;
    private static final int CONCURRENT_CEILING = 1_000;
    private static final Pattern DURATION = Pattern.compile("([0-9]+)\\s*(m|min|mins|minutes?|h|hours?|d|days?)?");

    /**
     * The configured limits. {@code idleTimeoutMinutes} is null when unset; the watchdog then uses
     * its own {@code /resources monitor} value. Read them through {@link #exempts},
     * {@link #idleOverride} and {@link #concurrencyCap}, which honour {@code enabled}.
     */
    public record Limits(boolean enabled, long maxRuntimeMinutes, long testTimeoutMinutes, Long idleTimeoutMinutes,
                         int maxConcurrent, List<Pattern> testPatterns, List<Pattern> excludePatterns) {
        public static final Limits NONE = new Limits(true, 0, 0, null, 0, List.of(), List.of());

        public Limits {
            testPatterns = List.copyOf(testPatterns);
            excludePatterns = List.copyOf(excludePatterns);
        }

        boolean matchesTestPattern(String command) { return matchesAny(testPatterns, command); }

        boolean matchesExcludePattern(String command) { return matchesAny(excludePatterns, command); }

        /** Whether the runtime limits leave {@code command} alone: limits disabled, or an exclusion matches. */
        boolean exempts(String command) { return !enabled || matchesExcludePattern(command); }

        /** The idle timeout that replaces the watchdog's own, or null to keep the watchdog's. */
        Long idleOverride() { return enabled ? idleTimeoutMinutes : null; }

        /** How many running commands a session may have; 0 means no cap. */
        int concurrencyCap() { return enabled ? maxConcurrent : 0; }

        private static boolean matchesAny(List<Pattern> patterns, String command) {
            if (command == null) return false;
            for (Pattern pattern : patterns) if (pattern.matcher(command).find()) return true;
            return false;
        }
    }

    static Path globalFile() {
        return Path.of(System.getProperty("user.home"), ".kompile", FILE_NAME);
    }

    static Path sessionFile(Path sessionOutputDir) {
        return sessionOutputDir == null ? null : sessionOutputDir.resolve(FILE_NAME);
    }

    /** Effective limits: global, then the session's overrides; null files are skipped. */
    static Limits load(Path global, Path session) throws IOException {
        ObjectNode globalValues = read(global);
        ObjectNode sessionValues = read(session);
        ObjectNode effective = globalValues.deepCopy();
        effective.setAll(sessionValues);
        for (String list : List.of(TEST_PATTERNS, EXCLUDE_PATTERNS)) {
            effective.set(list, union(globalValues.get(list), sessionValues.get(list)));
        }
        return limits(effective);
    }

    static ObjectNode read(Path file) throws IOException {
        if (file == null || !Files.exists(file)) return JsonUtils.standardMapper().createObjectNode();
        JsonNode node = JsonUtils.standardMapper().readTree(file.toFile());
        if (node == null || node.isMissingNode() || node.isNull()) return JsonUtils.standardMapper().createObjectNode();
        if (!node.isObject()) throw new IllegalArgumentException(file + " must hold a JSON object");
        limits(node);
        return (ObjectNode) node;
    }

    static Limits limits(JsonNode node) {
        node.fieldNames().forEachRemaining(field -> {
            if (!FIELDS.contains(field)) throw new IllegalArgumentException("Unknown process setting: " + field
                    + " (known: " + String.join(", ", FIELDS) + ")");
        });
        JsonNode enabled = node.path(ENABLED);
        if (!enabled.isMissingNode() && !enabled.isNull() && !enabled.isBoolean())
            throw new IllegalArgumentException(ENABLED + " must be true or false");
        long maxRuntime = integer(node, MAX_RUNTIME, MAX_MINUTES);
        long testTimeout = integer(node, TEST_TIMEOUT, MAX_MINUTES);
        Long idle = node.has(IDLE_TIMEOUT) ? integer(node, IDLE_TIMEOUT, MAX_MINUTES) : null;
        int concurrent = (int) integer(node, MAX_CONCURRENT, CONCURRENT_CEILING);
        return new Limits(enabled.asBoolean(true), maxRuntime, testTimeout, idle, concurrent,
                patterns(node, TEST_PATTERNS), patterns(node, EXCLUDE_PATTERNS));
    }

    private static List<Pattern> patterns(JsonNode node, String field) {
        List<Pattern> patterns = new ArrayList<>();
        JsonNode list = node.path(field);
        if (list.isMissingNode() || list.isNull()) return patterns;
        if (!list.isArray()) throw new IllegalArgumentException(field + " must be an array of regexes");
        for (JsonNode item : list) patterns.add(compile(item.asText()));
        return patterns;
    }

    private static long integer(JsonNode node, String field, long max) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) return 0;
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() < 0 || value.asLong() > max)
            throw new IllegalArgumentException(field + " must be an integer in [0, " + max + "]");
        return value.asLong();
    }

    private static Pattern compile(String regex) {
        if (regex == null || regex.isBlank()) throw new IllegalArgumentException("A pattern cannot be blank");
        try {
            return Pattern.compile(regex);
        } catch (PatternSyntaxException invalid) {
            throw new IllegalArgumentException("Invalid pattern '" + regex + "': " + invalid.getDescription());
        }
    }

    private static ArrayNode union(JsonNode first, JsonNode second) {
        Set<String> values = new LinkedHashSet<>();
        for (JsonNode list : new JsonNode[]{first, second}) {
            if (list != null && list.isArray()) list.forEach(item -> values.add(item.asText()));
        }
        ArrayNode result = JsonUtils.standardMapper().createArrayNode();
        values.forEach(result::add);
        return result;
    }

    /** Minutes from {@code 45}, {@code 90m}, {@code 2h} or {@code 1d}; {@code off}, {@code none} and {@code 0} mean no limit. */
    static long parseMinutes(String text) {
        String value = text == null ? "" : text.strip().toLowerCase(Locale.ROOT);
        if (value.equals("off") || value.equals("none") || value.equals("unlimited")) return 0;
        Matcher matcher = DURATION.matcher(value);
        if (!matcher.matches()) throw new IllegalArgumentException("'" + text + "' is not a duration; use minutes (45), 90m, 2h, 1d or off");
        long amount = Long.parseLong(matcher.group(1));
        String unit = matcher.group(2) == null ? "m" : matcher.group(2);
        long minutes = unit.startsWith("h") ? amount * 60 : unit.startsWith("d") ? amount * 1_440 : amount;
        if (minutes > MAX_MINUTES) throw new IllegalArgumentException("A limit can be at most " + MAX_MINUTES + " minutes (one week)");
        return minutes;
    }

    static String formatMinutes(long minutes) {
        if (minutes <= 0) return "off";
        if (minutes % 1_440 == 0) return (minutes / 1_440) + "d";
        if (minutes % 60 == 0) return (minutes / 60) + "h";
        return minutes > 60 ? (minutes / 60) + "h" + (minutes % 60) + "m" : minutes + "m";
    }

    static final String USAGE = """
            Usage: /process-config [global] [show | enable | disable | set <setting> <value> | unset <setting>
                                            | reset | test-pattern add|remove <regex> | exclude add|remove <regex>]
              (no 'global')  this session only, overriding the global value
              global         every session (~/.kompile/process-limits.json)
              enable|disable switch every limit below on or off without forgetting it (unset returns to the
                             global switch); an agent's own timeout_minutes still applies when disabled
            Settings (durations accept 45, 90m, 2h, 1d; 0 or off disables):
              maxRuntimeMinutes   kill any background command that runs longer (keep_alive commands exempt)
              testTimeoutMinutes  kill a test run (mvn test/verify/install, gradle test, pytest, cargo test,
                                  go test, npm test, ctest, ...) that runs longer, keep_alive or not
              idleTimeoutMinutes  kill a command with no output and no CPU for this long
                                  (unset = the watchdog's /resources monitor idleTimeoutMinutes)
              maxConcurrent       refuse a launch while this many of the session's commands run (0 = no cap)
              testPatterns        extra regexes that mark a command as a test run (test-pattern add|remove)
              excludePatterns     regexes for commands that may run as long as they need: exempt from
                                  maxRuntimeMinutes and testTimeoutMinutes (exclude add|remove)
            An agent may pass timeout_minutes on process launch for a shorter limit, never a longer one.
            Running commands are checked against the limits once a minute.""";

    /** {@code /process-config} for the user's global file and the session's file (null when there is no session). */
    public static String command(String args, Path session) {
        return command(args, globalFile(), session);
    }

    /** Loads the global process limits for an explicit Kompile home directory. */
    public static Limits loadForHome(Path kompileHome) throws IOException {
        Path file = kompileHome == null ? globalFile() : kompileHome.toAbsolutePath().normalize().resolve(FILE_NAME);
        return load(file, null);
    }

    /** Applies a {@code /process-config} command against an explicit Kompile home directory. */
    public static String commandForHome(String args, Path kompileHome) {
        Path file = kompileHome == null ? globalFile() : kompileHome.toAbsolutePath().normalize().resolve(FILE_NAME);
        return command(args, file, null);
    }

    static String command(String args, Path global, Path session) {
        try {
            String input = args == null ? "" : args.strip();
            boolean isGlobal = input.equals("global") || input.startsWith("global ");
            if (isGlobal) input = input.substring("global".length()).strip();
            if (input.isEmpty() || input.equals("show")) return show(global, session);
            if (input.equals("help")) return USAGE;
            Path target = isGlobal ? global : session;
            String scope = isGlobal ? "every session" : "this session";
            if (target == null) {
                return "This chat has no Kompile-managed session for session limits; use /process-config global ... instead.";
            }
            String[] words = input.split("\\s+", 3);
            ObjectNode saved = read(target);
            String change;
            switch (words[0].toLowerCase(Locale.ROOT)) {
                case "enable", "disable" -> {
                    if (words.length != 1) return USAGE;
                    boolean on = words[0].equalsIgnoreCase("enable");
                    saved.put(ENABLED, on);
                    change = on ? "limits enabled" : "limits disabled (an agent's own timeout_minutes still applies)";
                }
                case "set" -> {
                    if (words.length != 3) return USAGE;
                    String field = valueField(words[1], isGlobal);
                    long value = field.equals(MAX_CONCURRENT) ? concurrency(words[2]) : parseMinutes(words[2]);
                    saved.put(field, value);
                    change = field + " = " + (field.equals(MAX_CONCURRENT) ? (value == 0 ? "off" : Long.toString(value)) : formatMinutes(value));
                }
                case "unset" -> {
                    if (words.length != 2) return USAGE;
                    String field = words[1].equalsIgnoreCase(ENABLED) ? ENABLED : valueField(words[1], isGlobal);
                    if (saved.remove(field) == null) return field + " is not set for " + scope + "; nothing changed.";
                    change = field + " unset (" + (isGlobal ? "back to the default" : "back to the global value") + ")";
                }
                case "reset" -> {
                    if (words.length != 1) return USAGE;
                    boolean existed = Files.deleteIfExists(target);
                    return existed ? "Cleared every process limit for " + scope + " (" + target + ")."
                            : "No process limits were set for " + scope + "; nothing changed.";
                }
                case "test-pattern" -> {
                    String result = editPatterns(saved, TEST_PATTERNS, "test-pattern", words, scope, isGlobal);
                    if (!result.startsWith("+")) return result;
                    change = "test pattern " + result.substring(1);
                }
                case "exclude" -> {
                    String result = editPatterns(saved, EXCLUDE_PATTERNS, "exclude", words, scope, isGlobal);
                    if (!result.startsWith("+")) return result;
                    change = "exclusion " + result.substring(1);
                }
                default -> {
                    return USAGE;
                }
            }
            limits(saved);
            write(target, saved);
            return "Saved for " + scope + ": " + change + " (" + target + ").\n"
                    + "Running commands are checked against it within a minute.";
        } catch (IllegalArgumentException | IOException failure) {
            return "Process config error: " + failure.getMessage() + "; nothing changed.";
        }
    }

    /**
     * {@code <subcommand> add|remove <regex>} on one pattern list of {@code saved}. Returns
     * {@code "+"} and a description when {@code saved} changed, else the reply for the user.
     */
    private static String editPatterns(ObjectNode saved, String field, String subcommand, String[] words,
                                       String scope, boolean isGlobal) {
        if (words.length != 3) return USAGE;
        String op = words[1].toLowerCase(Locale.ROOT);
        if (!op.equals("add") && !op.equals("remove")) return USAGE;
        String regex = words[2].strip();
        compile(regex);
        ArrayNode patterns = JsonUtils.standardMapper().createArrayNode();
        boolean present = false;
        for (JsonNode item : saved.path(field)) {
            if (item.asText().equals(regex)) present = true;
            else patterns.add(item.asText());
        }
        if (op.equals("add")) {
            if (present) return "Already set for " + scope + ": " + regex;
            patterns.add(regex);
        } else if (!present) {
            return "No such pattern for " + scope + ": " + regex
                    + (isGlobal ? "" : " (a global one is removed with /process-config global " + subcommand + " remove)");
        }
        if (patterns.isEmpty()) saved.remove(field);
        else saved.set(field, patterns);
        return "+" + (op.equals("add") ? "added: " : "removed: ") + regex;
    }

    private static String valueField(String name, boolean isGlobal) {
        for (String field : VALUE_FIELDS) if (field.equalsIgnoreCase(name)) return field;
        String prefix = "/process-config " + (isGlobal ? "global " : "");
        if (name.equalsIgnoreCase(TEST_PATTERNS)) throw new IllegalArgumentException("use " + prefix + "test-pattern add|remove <regex>");
        if (name.equalsIgnoreCase(EXCLUDE_PATTERNS)) throw new IllegalArgumentException("use " + prefix + "exclude add|remove <regex>");
        if (name.equalsIgnoreCase(ENABLED)) throw new IllegalArgumentException("use " + prefix + "enable or disable");
        throw new IllegalArgumentException("Unknown process setting: " + name + " (known: " + String.join(", ", VALUE_FIELDS) + ")");
    }

    private static long concurrency(String text) {
        String value = text.strip().toLowerCase(Locale.ROOT);
        if (value.equals("off") || value.equals("none") || value.equals("unlimited")) return 0;
        try {
            long parsed = Long.parseLong(value);
            if (parsed >= 0 && parsed <= CONCURRENT_CEILING) return parsed;
        } catch (NumberFormatException ignored) {
            // Reported below.
        }
        throw new IllegalArgumentException(MAX_CONCURRENT + " must be an integer in [0, " + CONCURRENT_CEILING + "] or off");
    }

    private static String show(Path global, Path session) throws IOException {
        ObjectNode globalValues = read(global);
        ObjectNode sessionValues = read(session);
        Limits effective = load(global, session);
        StringBuilder out = new StringBuilder("Background process limits (in effect for ")
                .append(session == null ? "every session" : "this session").append("):\n");
        row(out, ENABLED, effective.enabled() ? "yes" : "NO (nothing below is enforced)",
                source(ENABLED, globalValues, sessionValues));
        row(out, MAX_RUNTIME, formatMinutes(effective.maxRuntimeMinutes()), source(MAX_RUNTIME, globalValues, sessionValues));
        row(out, TEST_TIMEOUT, formatMinutes(effective.testTimeoutMinutes()), source(TEST_TIMEOUT, globalValues, sessionValues));
        row(out, IDLE_TIMEOUT, effective.idleTimeoutMinutes() == null ? "inherits /resources monitor"
                : formatMinutes(effective.idleTimeoutMinutes()), effective.idleTimeoutMinutes() == null ? ""
                : source(IDLE_TIMEOUT, globalValues, sessionValues));
        row(out, MAX_CONCURRENT, effective.maxConcurrent() == 0 ? "off" : Integer.toString(effective.maxConcurrent()),
                source(MAX_CONCURRENT, globalValues, sessionValues));
        row(out, TEST_PATTERNS, list(effective.testPatterns(), "(none; built-in test detection only)"), "");
        row(out, EXCLUDE_PATTERNS, list(effective.excludePatterns(), "(none)"), "");
        out.append("Global:  ").append(global).append('\n');
        if (session != null) out.append("Session: ").append(session).append('\n');
        out.append("/process-config help lists the settings.");
        return out.toString();
    }

    private static String list(List<Pattern> patterns, String empty) {
        return patterns.isEmpty() ? empty : String.join("  ", patterns.stream().map(Pattern::pattern).toList());
    }

    private static void row(StringBuilder out, String field, String value, String source) {
        out.append("  ").append(String.format("%-20s", field)).append(value);
        if (!source.isEmpty()) out.append("  (").append(source).append(')');
        out.append('\n');
    }

    private static String source(String field, ObjectNode global, ObjectNode session) {
        if (session.has(field)) return "session";
        if (global.has(field)) return "global";
        return "default";
    }

    private static void write(Path target, ObjectNode values) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.getParent(), "process-limits-", ".tmp");
        try {
            JsonUtils.standardMapper().writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), values);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Structured view of the global process limits file for CLI JSON and Web UI consumers. */
    public static ObjectNode readGlobalJson(Path kompileHome) throws IOException {
        Path home = kompileHome != null ? kompileHome : Path.of(System.getProperty("user.home"), ".kompile");
        Path file = home.resolve(FILE_NAME);
        ObjectNode raw = read(file);
        Limits effective = limits(raw);
        ObjectNode out = JsonUtils.standardMapper().createObjectNode();
        out.put("ok", true);
        out.put("path", file.toAbsolutePath().normalize().toString());
        out.put(ENABLED, effective.enabled());
        out.put(MAX_RUNTIME, effective.maxRuntimeMinutes());
        out.put(TEST_TIMEOUT, effective.testTimeoutMinutes());
        if (effective.idleTimeoutMinutes() == null) {
            out.putNull(IDLE_TIMEOUT);
        } else {
            out.put(IDLE_TIMEOUT, effective.idleTimeoutMinutes());
        }
        out.put(MAX_CONCURRENT, effective.maxConcurrent());
        ArrayNode testArr = out.putArray(TEST_PATTERNS);
        for (Pattern p : effective.testPatterns()) testArr.add(p.pattern());
        ArrayNode exclArr = out.putArray(EXCLUDE_PATTERNS);
        for (Pattern p : effective.excludePatterns()) exclArr.add(p.pattern());
        return out;
    }

    /** Validates and persists the global process limits file atomically using the same schema rules. */
    public static ObjectNode saveGlobalJson(Path kompileHome, JsonNode draft) throws IOException {
        if (draft == null || !draft.isObject()) {
            throw new IllegalArgumentException("Process limits payload must be a JSON object");
        }
        ObjectNode candidate = JsonUtils.standardMapper().createObjectNode();
        for (String field : FIELDS) {
            if (draft.has(field) && !draft.get(field).isNull()) {
                candidate.set(field, draft.get(field).deepCopy());
            }
        }
        // Reject unknown fields or invalid values before touching disk.
        limits(draft);
        Path home = kompileHome != null ? kompileHome : Path.of(System.getProperty("user.home"), ".kompile");
        Path file = home.resolve(FILE_NAME);
        write(file, candidate);
        return readGlobalJson(home);
    }
}

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.ProcessCoordEntry;
import ai.kompile.cli.main.coordination.ResourceBudget;
import ai.kompile.cli.main.coordination.ResourceWeights;
import ai.kompile.cli.main.project.LocalSubprocessWatchdog;
import ai.kompile.project.KompileProjectStore;
import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Project-local admission rules. No command substring matching or model-supplied cost labels. */
public final class ResourcePolicy {
    private ResourcePolicy() { }

    // The synchronous launch must publish the admission decision, even if config changes during a permission prompt.
    static final ThreadLocal<Decision> ACTIVE_LAUNCH = new ThreadLocal<>();

    // A lane string may reference argv tokens, e.g. "build:${argv[0]}".
    private static final Pattern ARGV_TOKEN = Pattern.compile("\\$\\{argv\\[(\\d+)\\]\\}");

    /**
     * Admission decision. {@code lanes}: low holds none; high without rule lanes holds the exclusive
     * {@code "*"}; weighted holds exactly the rule's lanes (possibly none). {@code weights} is the
     * rule's declared cost, budgeted only for weighted decisions.
     */
    public record Decision(String resourceClass, String reason, List<String> lanes, ResourceWeights weights) {
        public Decision(String resourceClass, String reason) {
            this(resourceClass, reason, "high".equals(resourceClass) ? List.of("*") : List.of());
        }

        public Decision(String resourceClass, String reason, List<String> lanes) {
            this(resourceClass, reason, lanes, ResourceWeights.NONE);
        }

        public Decision {
            lanes = lanes == null ? List.of() : List.copyOf(lanes);
            weights = weights == null ? ResourceWeights.NONE : weights;
        }

        public boolean high() { return "high".equals(resourceClass) || "weighted".equals(resourceClass); }

        /** Admission by lanes and declared weights against the host budget. */
        public boolean weighted() { return "weighted".equals(resourceClass); }
    }

    private static final long BUDGET_DEFAULTS_TTL_MILLIS = 60_000L;
    private static volatile ResourceBudget cachedHostDefaults;
    private static volatile long cachedHostDefaultsAt;

    private static Path file(Path root) {
        Path normalized = root.toAbsolutePath().normalize();
        Path project = new KompileProjectStore().findProjectRoot(normalized).orElse(normalized);
        return project.resolve(".kompile/resource-policy.json");
    }

    public static ObjectNode defaults() {
        ObjectNode config = JsonUtils.standardMapper().createObjectNode();
        // Admission is opt-in: nothing is serialized by default. Set defaultClass
        // (and optionally unknownShellClass) to "high", or add explicit rules, to
        // re-enable the exclusive lane and capacity checks for chosen commands.
        config.put("defaultClass", "low");
        config.put("unknownShellClass", "low");
        var rules = config.putArray("rules");
        // Editable defaults, not special cases in the evaluator.
        for (String tool : List.of("bash", "process")) {
            // `sleep` deliberately excluded: harness waiting must go through process monitors.
            for (String executable : List.of("git", "ps", "pwd", "cd", "true", "false",
                    "printf", "echo", "date", "uname", "hostname", "whoami", "id", "which",
                    "free", "df", "uptime", "nvidia-smi", "kill")) {
                ObjectNode rule = rules.addObject();
                rule.put("id", tool + "-" + executable).put("tool", tool).put("class", "low");
                rule.putArray("all").addObject().put("path", "/shell/executable")
                        .put("op", "eq").put("value", executable);
            }
        }
        return config;
    }

    private static Path userFile() {
        return Path.of(System.getProperty("user.home"), ".kompile", "resource-policy.json");
    }

    public static ObjectNode load(Path root) throws Exception {
        return loadSources(userFile(), file(root));
    }

    // Fields inherit independently. An explicit rules array replaces the inherited ordered list.
    // The budget describes the machine: a later (narrower) source may lower it, never raise it.
    static ObjectNode loadSources(Path... sources) throws Exception {
        ObjectNode config = defaults();
        for (Path source : sources) {
            ObjectNode overrides = readOverrides(source);
            JsonNode earlierBudget = config.get("budget");
            config.setAll(overrides);
            validate(config);
            if (earlierBudget != null && overrides.has("budget")) {
                config.set("budget", lowerBudget(earlierBudget, overrides.get("budget")));
            }
        }
        return config;
    }

    /** Per-dimension minimum of two validated budget objects; a dimension one side omits is the other's. */
    private static ObjectNode lowerBudget(JsonNode earlier, JsonNode later) {
        ObjectNode merged = JsonUtils.standardMapper().createObjectNode();
        for (String field : List.of("cores", "ramGb")) {
            if (earlier.has(field) && later.has(field)) {
                merged.put(field, Math.min(earlier.get(field).asDouble(), later.get(field).asDouble()));
            } else if (earlier.has(field)) {
                merged.set(field, earlier.get(field));
            } else if (later.has(field)) {
                merged.set(field, later.get(field));
            }
        }
        if (earlier.has("gpus")) {
            ArrayNode gpus = merged.putArray("gpus");
            for (JsonNode gpu : earlier.get("gpus")) {
                double memGb = gpu.path("memGb").asDouble();
                for (JsonNode narrower : later.path("gpus")) {
                    if (narrower.path("device").asText().equals(gpu.path("device").asText())) {
                        memGb = Math.min(memGb, narrower.path("memGb").asDouble());
                    }
                }
                gpus.addObject().put("device", gpu.path("device").asText()).put("memGb", memGb);
            }
        } else if (later.has("gpus")) {
            merged.set("gpus", later.get("gpus"));
        }
        return merged;
    }

    /**
     * The machine budget for weighted admission: the policy's explicit dimensions, with absent ones
     * defaulted from the host (cores = online CPUs - 4, RAM = 80% of MemTotal, each NVIDIA GPU at
     * 90% of its memory). Host defaults are sampled at most once a minute.
     */
    public static ResourceBudget budget(Path root) throws Exception {
        return resolveBudget(load(root).path("budget"), hostDefaults());
    }

    static ResourceBudget resolveBudget(JsonNode explicit, ResourceBudget defaults) {
        if (explicit == null || !explicit.isObject()) return defaults;
        double cores = explicit.has("cores") ? explicit.get("cores").asDouble() : defaults.cores();
        double ramGb = explicit.has("ramGb") ? explicit.get("ramGb").asDouble() : defaults.ramGb();
        List<ResourceBudget.Gpu> gpus = new ArrayList<>();
        if (explicit.has("gpus")) {
            for (JsonNode gpu : explicit.get("gpus")) {
                gpus.add(new ResourceBudget.Gpu(gpu.path("device").asText(), gpu.path("memGb").asDouble()));
            }
        } else {
            gpus.addAll(defaults.gpus());
        }
        return new ResourceBudget(cores, ramGb, gpus);
    }

    static ResourceBudget hostDefaults() {
        ResourceBudget cached = cachedHostDefaults;
        long now = System.currentTimeMillis();
        if (cached != null && now - cachedHostDefaultsAt < BUDGET_DEFAULTS_TTL_MILLIS) return cached;
        double cores = Math.max(1, Runtime.getRuntime().availableProcessors() - 4);
        long totalRamMb = LocalSubprocessWatchdog.hostTotalRamMb();
        double ramGb = totalRamMb > 0 ? totalRamMb * 0.8 / 1024.0 : 0;
        List<ResourceBudget.Gpu> gpus = new ArrayList<>();
        try {
            for (LocalSubprocessWatchdog.GpuCapacity gpu : LocalSubprocessWatchdog.hostSnapshot().gpus()) {
                gpus.add(new ResourceBudget.Gpu(Integer.toString(gpu.index()), gpu.totalMb() * 0.9 / 1024.0));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            // Not cached: the next admission samples the GPUs again.
            return new ResourceBudget(cores, ramGb, gpus);
        }
        ResourceBudget resolved = new ResourceBudget(cores, ramGb, gpus);
        cachedHostDefaults = resolved;
        cachedHostDefaultsAt = now;
        return resolved;
    }

    private static ObjectNode readOverrides(Path source) throws Exception {
        if (!Files.exists(source)) return JsonUtils.standardMapper().createObjectNode();
        JsonNode node = JsonUtils.standardMapper().readTree(source.toFile());
        if (node == null || !node.isObject()) throw new IllegalArgumentException(source + ": policy must be an object");
        validateFields(node, source.toString());
        return (ObjectNode) node;
    }

    private static void validateFields(JsonNode node, String source) {
        var fields = node.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!Set.of("defaultClass", "unknownShellClass", "rules", "budget").contains(field))
                throw new IllegalArgumentException(source + ": unknown field " + field);
        }
    }

    public static String processClass(Path root, ProcessCoordEntry process) {
        if (process.getResourceClass() != null) return "low".equals(process.getResourceClass()) ? "low" : "high";
        // Callers compare against "high": a weighted (laned) process is admission-controlled work too.
        return classify(root, "process", JsonUtils.standardMapper().createObjectNode()
                .put("action", "launch").put("command", process.getCommand())).high() ? "high" : "low";
    }

    public static Decision classify(Path root, String tool, JsonNode arguments) {
        try {
            return classify(load(root), tool, arguments);
        } catch (Exception failure) {
            return new Decision("high", "Invalid resource policy: " + failure.getMessage());
        }
    }

    public static Decision classify(JsonNode config, String tool, JsonNode arguments) {
        validate(config);
        tool = tool.replaceFirst("^mcp_+kompile_+", "").toLowerCase(Locale.ROOT);
        if (HighMemoryToolCallGuard.classify(tool, arguments) == null)
            return new Decision("low", "non-launch/read-only action: no resource admission required");
        ObjectNode input = JsonUtils.standardMapper().createObjectNode();
        input.set("arguments", arguments);
        if (tool.equals("bash") || tool.equals("build")
                || tool.equals("process") && arguments.path("action").asText().equals("launch")) {
            List<List<String>> commands = shell(arguments.path("command").asText());
            if (commands == null || commands.isEmpty()) {
                return new Decision(config.path("unknownShellClass").asText(), "unsupported or empty shell syntax");
            }
            List<String> reasons = new ArrayList<>();
            for (List<String> argv : commands) {
                ObjectNode parsed = shellInput(argv);
                input.set("shell", parsed);
                Decision decision = parsed == null
                        ? new Decision(config.path("unknownShellClass").asText(), "unsupported shell wrapper/control syntax")
                        : match(config, tool, input);
                if (decision.high()) return decision;
                reasons.add(decision.reason());
            }
            return new Decision("low", String.join("; ", reasons));
        }
        return match(config, tool, input);
    }

    private static Decision match(JsonNode config, String tool, JsonNode input) {
        for (JsonNode rule : config.path("rules")) {
            String ruleTool = rule.path("tool").asText();
            if (!ruleTool.equals(tool) && !"*".equals(ruleTool)) continue;
            boolean matches = true;
            for (JsonNode condition : rule.path("all")) {
                JsonNode actual = input.at(condition.path("path").asText());
                JsonNode expected = condition.get("value");
                boolean ok = switch (condition.path("op").asText()) {
                    case "eq" -> actual.equals(expected);
                    case "exists" -> !actual.isMissingNode() == expected.asBoolean();
                    case "contains" -> actual.isArray() && contains(actual, expected);
                    case "sequence" -> actual.isArray() && sequence(actual, expected);
                    case "prefix" -> actual.isArray() && actual.size() >= expected.size()
                            && sequencePrefix(actual, expected);
                    case "gte" -> actual.isNumber() && actual.decimalValue().compareTo(expected.decimalValue()) >= 0;
                    case "lte" -> actual.isNumber() && actual.decimalValue().compareTo(expected.decimalValue()) <= 0;
                    default -> false;
                };
                if (!ok) { matches = false; break; }
            }
            if (!matches) continue;
            String reason = "rule " + rule.path("id").asText();
            String resourceClass = rule.path("class").asText();
            if (!rule.has("lanes") && !rule.has("weights")) return new Decision(resourceClass, reason);
            List<String> lanes = rule.has("lanes")
                    ? interpolateLanes(rule.path("lanes"), input.at("/shell/argv"))
                    : "high".equals(resourceClass) ? List.of("*") : List.of();
            // A lane referencing a missing argv token means this rule does not apply.
            if (lanes != null) return new Decision(resourceClass, reason, lanes, weights(rule.path("weights")));
        }
        return new Decision(config.path("defaultClass").asText(), "unmatched tool/arguments: configured default");
    }

    /** A validated rule {@code weights} object; NONE when absent. A gpu without a device means any device. */
    static ResourceWeights weights(JsonNode node) {
        if (node == null || !node.isObject()) return ResourceWeights.NONE;
        JsonNode gpu = node.path("gpu");
        String device = gpu.isObject() ? gpu.path("device").asText(ResourceWeights.ANY_DEVICE) : null;
        return new ResourceWeights(node.path("cores").asDouble(0), node.path("ramGb").asDouble(0), device,
                gpu.path("memGb").asDouble(0), gpu.path("exclusive").asBoolean(false));
    }

    /** Replaces ${argv[N]} in each lane with argv token N; null when a referenced token is missing. */
    private static List<String> interpolateLanes(JsonNode lanes, JsonNode argv) {
        List<String> result = new ArrayList<>();
        for (JsonNode lane : lanes) {
            Matcher matcher = ARGV_TOKEN.matcher(lane.asText());
            StringBuilder out = new StringBuilder();
            while (matcher.find()) {
                String digits = matcher.group(1);
                if (!argv.isArray() || digits.length() > 9 || Integer.parseInt(digits) >= argv.size()) return null;
                matcher.appendReplacement(out, Matcher.quoteReplacement(argv.get(Integer.parseInt(digits)).asText()));
            }
            matcher.appendTail(out);
            result.add(out.toString());
        }
        return result;
    }

    private static boolean contains(JsonNode array, JsonNode value) {
        for (JsonNode item : array) if (item.equals(value)) return true;
        return false;
    }

    private static boolean sequencePrefix(JsonNode array, JsonNode values) {
        for (int i = 0; i < values.size(); i++) if (!array.get(i).equals(values.get(i))) return false;
        return true;
    }

    private static boolean sequence(JsonNode array, JsonNode values) {
        for (int i = 0; i + values.size() <= array.size(); i++) {
            boolean matches = true;
            for (int j = 0; j < values.size(); j++) {
                if (!array.get(i + j).equals(values.get(j))) { matches = false; break; }
            }
            if (matches) return true;
        }
        return false;
    }

    public static void validate(JsonNode config) {
        if (config == null || !config.isObject()) throw new IllegalArgumentException("policy must be an object");
        validateFields(config, "policy");
        checkFallbackClass(config.path("defaultClass").asText());
        checkFallbackClass(config.path("unknownShellClass").asText());
        if (config.has("budget")) validateBudget(config.get("budget"));
        if (!config.path("rules").isArray()) throw new IllegalArgumentException("rules must be an ordered array");
        Set<String> ids = new HashSet<>();
        for (JsonNode rule : config.path("rules")) {
            if (rule.path("id").asText().isBlank() || !ids.add(rule.path("id").asText()))
                throw new IllegalArgumentException("rule ids must be nonempty and unique");
            checkClass(rule.path("class").asText());
            if (rule.has("lanes")) {
                JsonNode lanes = rule.get("lanes");
                if (!lanes.isArray() || lanes.isEmpty()) throw new IllegalArgumentException("lanes must be a nonempty array");
                for (JsonNode lane : lanes)
                    if (!lane.isTextual() || lane.asText().isBlank()) throw new IllegalArgumentException("lanes must be nonblank strings");
                if (rule.path("class").asText().equals("low")) throw new IllegalArgumentException("lanes are only allowed on high or weighted rules");
            }
            if (rule.has("weights")) {
                if (rule.path("class").asText().equals("low"))
                    throw new IllegalArgumentException("weights are only allowed on high or weighted rules");
                validateWeights(rule.get("weights"));
            }
            if (rule.path("class").asText().equals("weighted") && !rule.has("lanes")
                    && weights(rule.get("weights")).isNone())
                throw new IllegalArgumentException("a weighted rule needs lanes or nonzero weights");
            if (rule.path("tool").asText().isBlank() || !rule.path("all").isArray())
                throw new IllegalArgumentException("each rule needs tool and all[]");
            for (JsonNode condition : rule.path("all")) {
                String path = condition.path("path").asText();
                if (!path.startsWith("/arguments/") && !path.startsWith("/shell/"))
                    throw new IllegalArgumentException("condition path must start /arguments/ or /shell/");
                JsonPointer.compile(path);
                String op = condition.path("op").asText();
                if (!Set.of("eq", "exists", "contains", "sequence", "prefix", "gte", "lte").contains(op) || !condition.has("value"))
                    throw new IllegalArgumentException("condition needs eq/exists/contains/sequence/gte/lte and value");
                if (Set.of("sequence", "prefix").contains(op) && (!condition.get("value").isArray() || condition.get("value").isEmpty()))
                    throw new IllegalArgumentException("sequence value must be a nonempty array");
                if (op.equals("exists") && !condition.get("value").isBoolean()
                        || Set.of("gte", "lte").contains(op) && !condition.get("value").isNumber())
                    throw new IllegalArgumentException("invalid condition value type for " + op);
            }
        }
    }

    private static void checkClass(String value) {
        if (!Set.of("low", "high", "weighted").contains(value)) throw new IllegalArgumentException("class must be low, high or weighted");
    }

    /** A weighted class needs a rule's lanes or weights; a fallback class has neither. */
    private static void checkFallbackClass(String value) {
        if (!Set.of("low", "high").contains(value))
            throw new IllegalArgumentException("defaultClass and unknownShellClass must be low or high");
    }

    private static void validateWeights(JsonNode weights) {
        if (!weights.isObject()) throw new IllegalArgumentException("weights must be an object");
        fieldsWithin(weights, Set.of("cores", "ramGb", "gpu"), "weights");
        nonNegative(weights, "cores", "weights");
        nonNegative(weights, "ramGb", "weights");
        if (weights.has("gpu")) {
            JsonNode gpu = weights.get("gpu");
            if (!gpu.isObject()) throw new IllegalArgumentException("weights.gpu must be an object");
            fieldsWithin(gpu, Set.of("device", "memGb", "exclusive"), "weights.gpu");
            if (gpu.has("device") && (!gpu.get("device").isTextual() || gpu.get("device").asText().isBlank()))
                throw new IllegalArgumentException("weights.gpu.device must be a nonblank string (index, uuid or any)");
            nonNegative(gpu, "memGb", "weights.gpu");
            if (gpu.has("exclusive") && !gpu.get("exclusive").isBoolean())
                throw new IllegalArgumentException("weights.gpu.exclusive must be a boolean");
            if (!gpu.path("exclusive").asBoolean(false) && !gpu.has("memGb"))
                throw new IllegalArgumentException("weights.gpu needs memGb or exclusive: true");
        }
    }

    private static void validateBudget(JsonNode budget) {
        if (!budget.isObject()) throw new IllegalArgumentException("budget must be an object");
        fieldsWithin(budget, Set.of("cores", "ramGb", "gpus"), "budget");
        nonNegative(budget, "cores", "budget");
        nonNegative(budget, "ramGb", "budget");
        if (budget.has("gpus")) {
            if (!budget.get("gpus").isArray()) throw new IllegalArgumentException("budget.gpus must be an array");
            Set<String> devices = new HashSet<>();
            for (JsonNode gpu : budget.get("gpus")) {
                if (!gpu.isObject()) throw new IllegalArgumentException("budget.gpus entries must be objects");
                fieldsWithin(gpu, Set.of("device", "memGb"), "budget.gpus[]");
                if (!gpu.path("device").isTextual() || gpu.path("device").asText().isBlank()
                        || !devices.add(gpu.path("device").asText()))
                    throw new IllegalArgumentException("budget.gpus[].device must be a unique nonblank string");
                if (!gpu.has("memGb")) throw new IllegalArgumentException("budget.gpus[] needs memGb");
                nonNegative(gpu, "memGb", "budget.gpus[]");
            }
        }
    }

    private static void fieldsWithin(JsonNode node, Set<String> allowed, String where) {
        var names = node.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            if (!allowed.contains(name)) throw new IllegalArgumentException(where + ": unknown field " + name);
        }
    }

    private static void nonNegative(JsonNode node, String field, String where) {
        if (node.has(field) && (!node.get(field).isNumber() || !(node.get(field).asDouble() >= 0)
                || Double.isInfinite(node.get(field).asDouble())))
            throw new IllegalArgumentException(where + "." + field + " must be a non-negative number");
    }

    /** Literal shell subset only. Expansions, redirection and control syntax use the explicit fallback. */
    static List<List<String>> shell(String command) {
        List<List<String>> commands = new ArrayList<>();
        List<String> argv = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        char quote = 0;
        boolean started = false;
        boolean needsCommand = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (quote != '\'') {
                if (c == '$' || c == '`') return null;
                if (c == '\\') {
                    if (++i >= command.length() || command.charAt(i) == '\n') return null;
                    if (quote == '"' && "\\\"\\\\$`".indexOf(command.charAt(i)) < 0) word.append('\\');
                    word.append(command.charAt(i)); started = true; continue;
                }
            }
            if (quote != 0) {
                if (c == quote) quote = 0; else word.append(c);
                continue;
            }
            if (c == '\'' || c == '"') { quote = c; started = true; continue; }
            if ("<>()[{}*?~#".indexOf(c) >= 0) return null;
            if (Character.isWhitespace(c) || c == '&' || c == '|' || c == ';') {
                if (started) { argv.add(word.toString()); word.setLength(0); started = false; }
                if (c == '&' || c == '|' || c == ';' || c == '\n') {
                    if (argv.isEmpty()) return null;
                    commands.add(List.copyOf(argv)); argv.clear();
                    boolean doubled = (c == '&' || c == '|') && i + 1 < command.length() && command.charAt(i + 1) == c;
                    needsCommand = c == '|' || doubled;
                    if (doubled) i++;
                }
            } else { word.append(c); started = true; }
        }
        if (quote != 0) return null;
        if (started) argv.add(word.toString());
        if (argv.isEmpty() && needsCommand) return null;
        if (!argv.isEmpty()) commands.add(List.copyOf(argv));
        return commands;
    }

    private static ObjectNode shellInput(List<String> words) {
        ObjectNode parsed = JsonUtils.standardMapper().createObjectNode();
        ObjectNode environment = parsed.putObject("environment");
        int start = 0;
        while (start < words.size() && assignment(words.get(start))) {
            String item = words.get(start++);
            environment.put(item.substring(0, item.indexOf('=')), item.substring(item.indexOf('=') + 1));
        }
        if (start < words.size() && basename(words.get(start)).equals("env")) {
            start++;
            if (start < words.size() && words.get(start).equals("--")) start++;
            while (start < words.size() && assignment(words.get(start))) {
                String item = words.get(start++);
                environment.put(item.substring(0, item.indexOf('=')), item.substring(item.indexOf('=') + 1));
            }
        }
        if (start == words.size()) return null;
        String executable = basename(words.get(start++));
        // `bash build.sh args` runs that script: classify it as the script, not as an opaque shell.
        if (Set.of("sh", "bash", "zsh").contains(executable)
                && start < words.size() && !words.get(start).startsWith("-")) {
            executable = basename(words.get(start++));
        }
        if (executable.isEmpty() || executable.startsWith("-") || Set.of("sh", "bash", "zsh", "eval", "source", ".", "env",
                "sudo", "time", "timeout", "nice", "nohup", "exec", "command", "if", "for", "while", "case", "!", "function").contains(executable)) return null;
        parsed.put("executable", executable);
        List<String> args = words.subList(start, words.size());
        parsed.set("argv", JsonUtils.standardMapper().valueToTree(args));
        ObjectNode options = parsed.putObject("options");
        for (String arg : args) {
            if (arg.equals("--")) break;
            int equals = arg.indexOf('=');
            if (arg.startsWith("-") && equals > 0) options.put(arg.substring(0, equals), arg.substring(equals + 1));
        }
        return parsed;
    }

    private static String basename(String value) { return value.substring(value.lastIndexOf('/') + 1); }

    private static boolean assignment(String word) {
        int equals = word.indexOf('=');
        if (equals < 1 || !(Character.isLetter(word.charAt(0)) || word.charAt(0) == '_')) return false;
        for (int i = 1; i < equals; i++) {
            if (!(Character.isLetterOrDigit(word.charAt(i)) || word.charAt(i) == '_')) return false;
        }
        return true;
    }

    private static String save(Path target, JsonNode config) throws Exception {
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), "resource-policy-", ".tmp");
        try {
            JsonUtils.standardMapper().writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), config);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
        return "Resource policy saved to " + target
                + ". New calls use it immediately; running processes retain their classification.";
    }

    private static String summary(Path root, Path target, Path user, ObjectNode config) throws Exception {
        StringBuilder result = new StringBuilder("Resource admission\nEditing: ").append(target)
                .append("\nSources (highest priority last):\n  built-in defaults\n  ")
                .append(user).append(Files.exists(user) ? " (present)" : " (not set)");
        boolean global = target.equals(user);
        if (!global) result.append("\n  ").append(file(root))
                .append(Files.exists(file(root)) ? " (present)" : " (not set)");
        for (String field : List.of("defaultClass", "unknownShellClass", "rules")) {
            String source = "built-in";
            if (readOverrides(user).has(field)) source = "user";
            if (!global && readOverrides(file(root)).has(field)) source = "project";
            result.append("\n").append(field).append(": ")
                    .append(field.equals("rules") ? config.path(field).size() + " ordered rules" : config.path(field).asText())
                    .append(" (from ").append(source).append(")");
        }
        result.append("\nResource admission is off until configured: unmatched and unparsed launches run low. ")
                .append("Opt in with /resources default high, /resources unknown-shell high, or explicit rules.");
        return result.append("low = no exclusive lane; high = exclusive lane + capacity check. Permissions still apply.\n")
                .append("RAM/GPU thresholds and child RSS limits are separate: subprocess_watchdog config_get.\n")
                .append("Use /resources rules to list rules, /resources help to edit, /resources json to export.").toString();
    }

    private static String rulesSummary(ObjectNode config) {
        StringBuilder result = new StringBuilder("Rules (first match wins):\n");
        for (JsonNode rule : config.path("rules")) {
            result.append("  ").append(rule.path("id").asText()).append(": ")
                    .append(rule.path("class").asText()).append(" — ").append(rule.path("tool").asText());
            for (JsonNode condition : rule.path("all")) result.append("; ")
                    .append(condition.path("path").asText()).append(' ')
                    .append(condition.path("op").asText()).append(' ').append(condition.path("value"));
            result.append('\n');
        }
        return result.toString();
    }

    public static String command(Path root, String args) {
        return command(root, args, userFile());
    }

    static String command(Path root, String args, Path user) {
        try {
            String input = args.strip();
            boolean global = input.equals("global") || input.startsWith("global ");
            if (global) input = input.substring("global".length()).strip();
            if (input.equals("monitor") || input.startsWith("monitor "))
                return SystemPressureConfig.command(root, (global ? "global " : "")
                        + input.substring("monitor".length()).strip(), user.resolveSibling("resource-monitor.json"));
            Path target = global ? user : file(root);
            String[] parts = input.split("\\s+", 2);
            String action = parts[0];
            // Help and full replacement must remain usable even when a saved policy is invalid.
            if (action.equals("set") && parts.length == 2) {
                JsonNode replacement = JsonUtils.standardMapper().readTree(parts[1]);
                validate(replacement);
                return save(target, replacement);
            }
            ObjectNode effective = Set.of("help", "inherit").contains(action) ? defaults()
                    : global ? loadSources(user) : loadSources(user, file(root));
            if (action.isBlank() || action.equals("show") || action.equals("sources"))
                return summary(root, target, user, effective);
            if (action.equals("json")) return effective.toPrettyString();
            if (action.equals("rules")) return rulesSummary(effective);
            if (action.equals("inherit")) {
                if (parts.length != 2 || !Set.of("default", "unknown-shell", "rules").contains(parts[1]))
                    throw new IllegalArgumentException("inherit needs default, unknown-shell or rules");
                ObjectNode overrides = readOverrides(target);
                overrides.remove(switch (parts[1]) {
                    case "default" -> "defaultClass";
                    case "unknown-shell" -> "unknownShellClass";
                    default -> "rules";
                });
                return save(target, overrides);
            }
            if (action.equals("check") && parts.length == 2)
                return classify(effective, "bash", JsonUtils.standardMapper().createObjectNode()
                        .put("command", parts[1])).toString();
            if (parts.length == 2 && (action.equals("rule") || action.equals("add") && !parts[1].startsWith("{"))) {
                List<List<String>> parsed = shell(parts[1]);
                if (parsed == null || parsed.size() != 1 || parsed.get(0).size() < 3)
                    throw new IllegalArgumentException("rule needs <id> low|high <executable> [argument prefix...]; omitted prefix matches all arguments");
                List<String> words = parsed.get(0);
                checkClass(words.get(1));
                if (words.get(0).isBlank() || basename(words.get(2)).isBlank())
                    throw new IllegalArgumentException("rule id and executable must not be empty");
                ObjectNode config = effective.deepCopy();
                var rules = (ArrayNode) config.path("rules");
                // Match every launch surface (build is the enforcer-mandated path for build tools).
                // Explicit prefixes avoid substring matches.
                for (String tool : List.of("process", "bash", "build")) {
                    ObjectNode rule = JsonUtils.standardMapper().createObjectNode();
                    rule.put("id", words.get(0) + "-" + tool).put("tool", tool).put("class", words.get(1));
                    var conditions = rule.putArray("all");
                    conditions.addObject().put("path", "/shell/executable").put("op", "eq")
                            .put("value", basename(words.get(2)));
                    if (words.size() > 3) conditions.addObject().put("path", "/shell/argv").put("op", "prefix")
                            .set("value", JsonUtils.standardMapper().valueToTree(words.subList(3, words.size())));
                    rules.insert(0, rule);
                }
                validate(config);
                ObjectNode overrides = readOverrides(target);
                overrides.set("rules", rules);
                return save(target, overrides);
            }
            if (Set.of("add", "remove", "default", "unknown-shell").contains(action) && parts.length == 2) {
                ObjectNode config = effective.deepCopy();
                if (action.equals("default") || action.equals("unknown-shell")) {
                    checkClass(parts[1]);
                    config.put(action.equals("default") ? "defaultClass" : "unknownShellClass", parts[1]);
                } else if (action.equals("add")) {
                    // New rules take priority over existing defaults. Duplicate ids are rejected.
                    ((ArrayNode) config.path("rules"))
                            .insert(0, JsonUtils.standardMapper().readTree(parts[1]));
                } else {
                    var rules = (ArrayNode) config.path("rules");
                    boolean removed = false;
                    for (int i = rules.size() - 1; i >= 0; i--) {
                        if (Set.of(parts[1], parts[1] + "-bash", parts[1] + "-process", parts[1] + "-build")
                                .contains(rules.get(i).path("id").asText())) { rules.remove(i); removed = true; }
                    }
                    if (!removed) throw new IllegalArgumentException("No rule named " + parts[1]);
                }
                validate(config);
                ObjectNode overrides = readOverrides(target);
                String field = action.equals("default") ? "defaultClass"
                        : action.equals("unknown-shell") ? "unknownShellClass" : "rules";
                overrides.set(field, config.get(field));
                return save(target, overrides);
            }
            if (action.equals("preview") && parts.length == 2) {
                String[] call = parts[1].split("\\s+", 2);
                if (call.length != 2) throw new IllegalArgumentException("preview needs tool and JSON arguments");
                JsonNode arguments = JsonUtils.standardMapper().readTree(call[1]);
                if (!arguments.isObject()) throw new IllegalArgumentException("arguments must be an object");
                return classify(effective, call[0], arguments).toString();
            }
            return "Resources (changes apply immediately; no JSON needed):\n"
                    + "  /resources                         Readable policy and source summary\n"
                    + "  /resources setup                   Interactive configuration wizard\n"
                    + "  /resources add                     Interactive add-rule wizard\n"
                    + "  /resources monitor help            Configure runtime system-pressure auto-kill and momentum\n"
                    + "  /resources rules                   List ordered rules\n"
                    + "  /resources check <shell command>   Preview only; never executes\n"
                    + "  /resources rule <id> low|high <executable> [argument prefix...]\n"
                    + "  /resources remove <id>             Remove a rule (both launch surfaces)\n"
                    + "  /resources default low|high        Unmatched launches (default: low — admission off)\n"
                    + "  /resources unknown-shell low|high  Unparsed shell syntax (default: low)\n"
                    + "  /resources inherit default|unknown-shell|rules   Clear that override\n"
                    + "  /resources global <command>        Edit user defaults instead of this project\n"
                    + "Example: /resources rule java-version low java -version\n"
                    + "Omitting the argument prefix matches ALL invocations of that executable.\n"
                    + "Admission is OFF by default: commands run without the lane or capacity checks.\n"
                    + "Opt in: /resources default high, /resources unknown-shell high,\n"
                    + "or /resources rule builds high mvn for specific commands (remote/SSH commands are\n"
                    + "never classified on this host — configure host-local rules where they run).\n"
                    + "Sources: built-in < ~/.kompile/resource-policy.json < project .kompile/resource-policy.json.\n"
                    + "Fields inherit independently; an explicit rules list replaces the inherited list.\n"
                    + "Advanced: json | add <rule JSON> | set <policy JSON> | preview <tool> <arguments JSON>\n"
                    + "Policy: defaultClass, unknownShellClass (low/high/weighted), ordered rules[]. First match wins per shell command; highest class wins across chains.\n"
                    + "Rule: {id, tool, class, all:[{path, op, value}]}. Paths: /arguments/<name>, /shell/executable (basename), /shell/argv (exact argument array), /shell/options/<flag> (flag=value), /shell/environment/<name> (literal assignments).\n"
                    + "Operators: eq (typed equality), contains (array member), sequence (consecutive tokens, e.g. [-pl, module]), prefix (initial tokens), exists (boolean), gte/lte (number).\n"
                    + "low: no exclusive resource lane or heavy-capacity check. high: existing exclusive lane and capacity checks. Other permissions and subprocess limits still apply.\n"
                    + "Example rule: {\"id\":\"scoped-test\",\"tool\":\"bash\",\"class\":\"low\",\"all\":[{\"path\":\"/shell/executable\",\"op\":\"eq\",\"value\":\"mvn\"},{\"path\":\"/shell/options/-Dtest\",\"op\":\"eq\",\"value\":\"MySmallTest\"}]}";
        } catch (Exception failure) { return "Resource policy error: " + failure.getMessage(); }
    }
}

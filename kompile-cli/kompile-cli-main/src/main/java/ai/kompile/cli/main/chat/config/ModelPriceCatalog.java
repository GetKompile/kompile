/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Per-model token prices, so every recorded request can carry what it cost. Prices are data,
 * never code: the shipped table ({@value #RESOURCE}) holds the vendor's published first-party
 * rates, and {@code ~/.kompile/config/model-prices.json} (same schema) adds or overrides rules —
 * its rules are tried first, then the shipped ones; first match wins. A route no rule matches
 * is unpriced ({@link Optional#empty()}), never $0.
 *
 * <p>Cache writes are priced by lifetime (a 1-hour write costs more than a 5-minute one). When
 * a provider reports a write without its lifetime, the table's {@code defaultCacheWriteTtl}
 * for the recording source decides, and the cost is marked {@link Cost#ttlAssumed()}.</p>
 */
public final class ModelPriceCatalog {

    static final String RESOURCE = "ai/kompile/cli/main/chat/model-prices.json";
    public static final String USER_FILE = "model-prices.json";
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final ModelPriceCatalog SHARED = new ModelPriceCatalog(null);

    /** Rates in USD per million tokens. */
    public record Rates(double input, double cacheWrite5m, double cacheWrite1h, double cacheRead, double output) { }

    record Rule(Pattern provider, Pattern model, String modelGlob, Rates rates, long longContextThreshold,
                Rates longContext) { }

    /**
     * What one request cost, split by what was paid for: uncached input, cache writes (new
     * context), cache reads (carried context re-read), and output.
     */
    public record Cost(double totalUsd, double inputUsd, double cacheWriteUsd, double cacheReadUsd,
                       double outputUsd, String rule, String priceVersion, boolean ttlAssumed,
                       boolean longContext) {
        /** The charge the provider itself reported, for a route no rule prices: a total, not split. */
        public static Cost reported(double usd) {
            return new Cost(usd, 0, 0, 0, 0, VENDOR_REPORTED, null, false, false);
        }

        /** Whether this is the provider's reported charge rather than a table price. */
        public boolean vendorReported() { return VENDOR_REPORTED.equals(rule); }
    }

    /** The {@link Cost#rule()} of a cost the provider reported. */
    public static final String VENDOR_REPORTED = "vendor-reported";

    /** One price rule as the table states it; {@code source} is {@code "user"} or {@code "shipped"}. */
    public record RuleView(String source, String provider, String model, Rates rates, long longContextThreshold,
                           Rates longContext) { }

    private record Table(String version, List<Rule> rules, Map<String, String> ttlDefaults) { }

    private final Path override;
    private volatile Table table;
    private volatile long overrideStamp = Long.MIN_VALUE;

    /** @param override the user's price file; null means {@code ~/.kompile/config/model-prices.json} */
    ModelPriceCatalog(Path override) {
        this.override = override;
    }

    public static ModelPriceCatalog shared() {
        return SHARED;
    }

    /** A catalog over an explicit user file (tests, or a deployment-specific table). */
    public static ModelPriceCatalog withOverride(Path override) {
        return new ModelPriceCatalog(override);
    }

    /** The active table's version: the user's file version when it has one, else the shipped one. */
    public String version() {
        return table().version();
    }

    /**
     * The active rules in match order, as {@code kompile usage prices} lists them: the user's rules
     * first, then the shipped ones. Read-only; it re-reads the user file and the shipped table.
     */
    public List<RuleView> rules() {
        Path file = override != null ? override : KompileHome.configDirectory().toPath().resolve(USER_FILE);
        List<RuleView> views = new ArrayList<>();
        JsonNode user = readUserFile(file);
        if (user != null) viewRules(views, "user", user.path("rules"));
        viewRules(views, "shipped", shipped().path("rules"));
        return List.copyOf(views);
    }

    private static JsonNode readUserFile(Path userFile) {
        try {
            if (userFile == null || !Files.isRegularFile(userFile)) return null;
            JsonNode parsed = MAPPER.readTree(Files.readString(userFile));
            return parsed != null && parsed.path("schemaVersion").asInt() == 1 ? parsed : null;
        } catch (Exception malformed) {
            return null;
        }
    }

    private static void viewRules(List<RuleView> views, String source, JsonNode array) {
        if (!array.isArray()) return;
        for (JsonNode node : array) {
            String modelGlob = node.path("model").asText("");
            Rates rates = rates(node);
            if (modelGlob.isBlank() || rates == null) continue;
            JsonNode lc = node.path("longContext");
            Rates longRates = lc.isObject() ? rates(lc) : null;
            views.add(new RuleView(source, node.path("provider").asText("*"), modelGlob, rates,
                    lc.path("thresholdTokens").asLong(0), longRates));
        }
    }

    /** The rates the first matching rule gives, or empty when the route is unpriced. */
    public Optional<Rates> rates(String provider, String model) {
        Rule rule = match(table(), provider, model);
        return rule == null ? Optional.empty() : Optional.of(rule.rates());
    }

    /**
     * Price one request. {@code cacheWrite5m}/{@code cacheWrite1h} are the writes whose lifetime
     * the provider reported; {@code cacheWriteUnsplit} is any write it reported without one,
     * priced at the {@code source}'s default lifetime. Token counts follow Anthropic's usage
     * block: {@code input} excludes cache reads and writes.
     */
    public Optional<Cost> price(String provider, String model, String source, long input, long output,
                                long cacheRead, long cacheWrite5m, long cacheWrite1h, long cacheWriteUnsplit) {
        Table t = table();
        Rule rule = match(t, provider, model);
        if (rule == null) return Optional.empty();
        long in = Math.max(0, input), out = Math.max(0, output), read = Math.max(0, cacheRead);
        long w5 = Math.max(0, cacheWrite5m), w1 = Math.max(0, cacheWrite1h), wu = Math.max(0, cacheWriteUnsplit);
        long prompt = in + read + w5 + w1 + wu;
        boolean longContext = rule.longContext() != null && rule.longContextThreshold() > 0
                && prompt > rule.longContextThreshold();
        Rates r = longContext ? rule.longContext() : rule.rates();
        boolean ttlAssumed = wu > 0;
        if (ttlAssumed) {
            if ("1h".equals(defaultTtl(t, source))) w1 += wu;
            else w5 += wu;
        }
        double inputUsd = in * r.input() / 1e6;
        double writeUsd = (w5 * r.cacheWrite5m() + w1 * r.cacheWrite1h()) / 1e6;
        double readUsd = read * r.cacheRead() / 1e6;
        double outputUsd = out * r.output() / 1e6;
        return Optional.of(new Cost(inputUsd + writeUsd + readUsd + outputUsd, inputUsd, writeUsd, readUsd,
                outputUsd, rule.modelGlob(), t.version(), ttlAssumed, longContext));
    }

    /** The cache-write lifetime assumed for {@code source} when the provider does not report it. */
    public String defaultCacheWriteTtl(String source) {
        return defaultTtl(table(), source);
    }

    private static String defaultTtl(Table t, String source) {
        String key = source == null ? "" : source.toLowerCase(Locale.ROOT);
        String ttl = t.ttlDefaults().get(key);
        if (ttl == null) ttl = t.ttlDefaults().get("*");
        return ttl == null ? "5m" : ttl;
    }

    private static Rule match(Table t, String provider, String model) {
        String p = provider == null ? "" : provider.strip().toLowerCase(Locale.ROOT);
        // Claude Code routes bill at Anthropic's rates, whatever name the route carries.
        if (p.equals("claude") || p.equals("claude-cli") || p.equals("claude-code")) p = "anthropic";
        String m = model == null ? "" : model.strip().toLowerCase(Locale.ROOT);
        if (m.isEmpty()) return null;
        for (Rule rule : t.rules()) {
            if (rule.provider().matcher(p).matches() && rule.model().matcher(m).matches()) return rule;
        }
        return null;
    }

    private Table table() {
        Path file = override != null ? override
                : KompileHome.configDirectory().toPath().resolve(USER_FILE);
        long stamp = stamp(file);
        Table current = table;
        if (current != null && stamp == overrideStamp) return current;
        synchronized (this) {
            if (table != null && stamp == overrideStamp) return table;
            table = load(file);
            overrideStamp = stamp;
            return table;
        }
    }

    private static long stamp(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.getLastModifiedTime(file).toMillis() : -1;
        } catch (Exception unreadable) {
            return -1;
        }
    }

    private static Table load(Path userFile) {
        JsonNode shipped = shipped();
        List<Rule> rules = new ArrayList<>();
        Map<String, String> ttl = new LinkedHashMap<>();
        String version = shipped.path("version").asText("unversioned");
        JsonNode user = null;
        try {
            if (userFile != null && Files.isRegularFile(userFile)) {
                JsonNode parsed = MAPPER.readTree(Files.readString(userFile));
                if (parsed != null && parsed.path("schemaVersion").asInt() == 1) user = parsed;
                else System.err.println("Warning: " + userFile + " ignored: it needs \"schemaVersion\": 1");
            }
        } catch (Exception malformed) {
            // A broken user file must not stop chatting; the shipped prices still apply.
            System.err.println("Warning: " + userFile + " ignored: " + malformed.getMessage());
        }
        if (user != null) {
            addRules(rules, user.path("rules"));
            putTtl(ttl, user.path("defaultCacheWriteTtl"));
            if (user.hasNonNull("version")) version = user.get("version").asText();
        }
        addRules(rules, shipped.path("rules"));
        putTtl(ttl, shipped.path("defaultCacheWriteTtl"));
        return new Table(version, List.copyOf(rules), Map.copyOf(ttl));
    }

    private static void putTtl(Map<String, String> ttl, JsonNode node) {
        if (!node.isObject()) return;
        node.fields().forEachRemaining(e -> {
            String v = e.getValue().asText("").strip().toLowerCase(Locale.ROOT);
            if (v.equals("1h") || v.equals("5m")) ttl.putIfAbsent(e.getKey().toLowerCase(Locale.ROOT), v);
        });
    }

    private static void addRules(List<Rule> rules, JsonNode array) {
        if (!array.isArray()) return;
        for (JsonNode node : array) {
            String modelGlob = node.path("model").asText("");
            Rates rates = rates(node);
            if (modelGlob.isBlank() || rates == null) continue;
            JsonNode lc = node.path("longContext");
            Rates longRates = lc.isObject() ? rates(lc) : null;
            rules.add(new Rule(glob(node.path("provider").asText("*")), glob(modelGlob), modelGlob, rates,
                    lc.path("thresholdTokens").asLong(0), longRates));
        }
    }

    private static Rates rates(JsonNode node) {
        if (!node.has("input") || !node.has("output")) return null;
        double input = node.path("input").asDouble();
        // A table that omits cache rates uses the vendor-standard multipliers of the input price.
        return new Rates(input,
                node.has("cacheWrite5m") ? node.path("cacheWrite5m").asDouble() : input * 1.25,
                node.has("cacheWrite1h") ? node.path("cacheWrite1h").asDouble() : input * 2,
                node.has("cacheRead") ? node.path("cacheRead").asDouble() : input * 0.1,
                node.path("output").asDouble());
    }

    private static Pattern glob(String glob) {
        StringBuilder regex = new StringBuilder();
        for (char c : glob.strip().toLowerCase(Locale.ROOT).toCharArray()) {
            if (c == '*') regex.append(".*");
            else if (c == '?') regex.append('.');
            else regex.append(Pattern.quote(String.valueOf(c)));
        }
        return Pattern.compile(regex.toString());
    }

    private static JsonNode shipped() {
        try (InputStream input = ModelPriceCatalog.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            JsonNode root = input == null ? null : MAPPER.readTree(input);
            if (root != null && root.path("schemaVersion").asInt() == 1) return root;
        } catch (Exception ignored) {
            // Fall through to an empty table: every route unpriced, never mispriced.
        }
        return MAPPER.createObjectNode();
    }
}

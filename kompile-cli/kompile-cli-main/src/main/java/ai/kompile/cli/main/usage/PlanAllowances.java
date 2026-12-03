/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * How a plan vendor counts a request against its allowance, from the vendor's published formula
 * ({@code plan-allowances.json}, shipped; {@code ~/.kompile/config/plan-allowances.json} overrides):
 * <ul>
 *   <li>Z.AI coding plans: credits = (input × input multiplier + cached input × cached multiplier +
 *       output × output multiplier) / 10,000, halved off-peak; a window holds the plan's credits;</li>
 *   <li>OpenCode Go: the request's dollars at Go token prices over the model's monthly limit on the
 *       plan is its share of the monthly allowance; the 5-hour and weekly windows hold 20% and 50% of
 *       it. Prices and limits come from Go's public model list, cached for a day.</li>
 * </ul>
 * The plan is the user file's {@code plans} entry for the account, else for the vendor, else the
 * one the vendor's quota reading names. An entry is a plan name, or a plan history (a change of
 * subscription): {@code [{"plan": "go"}, {"plan": "go-plus", "from": "2026-11-19T20:24:20Z"}]},
 * each request priced on the plan it ran on, and its windows started afresh at each change. A request the formula cannot price (an unknown model, plan or
 * window) is {@link Double#NaN}, never zero.
 */
public final class PlanAllowances {
    static final String RESOURCE = "ai/kompile/cli/main/usage/plan-allowances.json";
    public static final String USER_FILE = "plan-allowances.json";
    static final Duration CATALOG_TTL = Duration.ofDays(1);
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    /** Prices nothing: for reports that have no formula data. */
    public static final PlanAllowances NONE = new PlanAllowances(MAPPER.createObjectNode(), () -> null);

    private final JsonNode table;
    private final Supplier<JsonNode> openCodeCatalog;
    private JsonNode catalog;
    private boolean catalogLoaded;

    PlanAllowances(JsonNode table, Supplier<JsonNode> openCodeCatalog) {
        this.table = table;
        this.openCodeCatalog = openCodeCatalog;
    }

    /** The shipped table with the user's overrides, and Go's model list from its cache or the network. */
    public static PlanAllowances load() {
        Path config = KompileHome.configDirectory().toPath();
        Path cache = KompileHome.homeDirectory().toPath().resolve("cache").resolve("opencode-go-models.json");
        JsonNode table = merged(shipped(), read(config.resolve(USER_FILE)));
        String url = table.path("vendors").path("opencode-go").path("catalog").asText("");
        return new PlanAllowances(table, () -> cachedCatalog(cache, url));
    }

    /**
     * The percent of {@code window} that {@code entry} used on {@code account}'s plan; NaN when the
     * formula cannot price it. {@code readingPlan} is the plan the vendor's reading names, if any.
     */
    double percent(String account, String readingPlan, String windowId, Entry entry) {
        String vendor = UsageAccounts.vendor(account);
        if (vendor == null) return Double.NaN;
        JsonNode rules = table.path("vendors").path(vendor);
        String period = QuotaRates.period(windowId);
        if (rules.isMissingNode() || period == null) return Double.NaN;
        double charged = charged(rules, period, entry);
        if (!Double.isNaN(charged)) return charged;
        // The vendor named the plan that paid, even without the charge: price on that plan.
        String named = billingPlan(rules, entry);
        String plan = named != null ? named : plan(account, vendor, readingPlan, entry.at());
        if (plan == null) return Double.NaN;
        return switch (rules.path("unit").asText("")) {
            case "credits" -> credits(rules, plan, period, entry);
            case "usd" -> dollars(rules, plan, period, entry);
            default -> Double.NaN;
        };
    }

    /**
     * Whether {@code entry}'s share of {@code windowId} is the vendor's own charge (journaled with the
     * request), not the published formula's estimate.
     */
    boolean charged(String account, String windowId, Entry entry) {
        String vendor = UsageAccounts.vendor(account);
        String period = QuotaRates.period(windowId);
        if (vendor == null || period == null) return false;
        return !Double.isNaN(charged(table.path("vendors").path(vendor), period, entry));
    }

    /**
     * The percent of the window the vendor said {@code entry} counted (OpenCode Go's
     * {@code allowance}, in dollars of the plan's monthly limit), 0 when it said a non-plan payer
     * (balance, free, own key) paid; NaN when it said neither.
     */
    private double charged(JsonNode rules, String period, Entry entry) {
        TokenUsageJournal.PlanCharge charge = entry.detail() == null ? null : entry.detail().planCharge();
        if (charge == null || charge.billingSource() == null || !"usd".equals(rules.path("unit").asText(""))) {
            return Double.NaN;
        }
        JsonNode model = goModel(entry.model());
        double fraction = rules.path("windows").path(period).asDouble(0);
        if (model == null || fraction <= 0) return Double.NaN;
        JsonNode limits = model.path("go").path("monthly_usage");
        String source = charge.billingSource().toLowerCase(Locale.ROOT);
        if (!limits.has(source)) return 0.0;
        double monthly = limits.path(source).asDouble(0);
        if (charge.allowanceUsd() == null || monthly <= 0) return Double.NaN;
        return 100 * charge.allowanceUsd() / monthly / fraction;
    }

    /** The plan the vendor said paid for {@code entry} (a key of the model's limits), else null. */
    private String billingPlan(JsonNode rules, Entry entry) {
        TokenUsageJournal.PlanCharge charge = entry.detail() == null ? null : entry.detail().planCharge();
        if (charge == null || charge.billingSource() == null || !"usd".equals(rules.path("unit").asText(""))) return null;
        JsonNode model = goModel(entry.model());
        String source = charge.billingSource().toLowerCase(Locale.ROOT);
        return model != null && model.path("go").path("monthly_usage").has(source) ? source : null;
    }

    /** How a window runs. */
    enum Starts {
        /** From the reading's reset back, one length at a time (weekly, monthly). */
        FIXED,
        /** Opens at the first request while none is open and lasts its length (OpenCode Go's 5 hours). */
        FIRST_USE,
        /** The length before any moment: spending returns one length after it (Z.AI's 5 hours). */
        SLIDING
    }

    /** How {@code windowId} runs on {@code account}'s vendor: its table's {@code starts}, else fixed. */
    Starts starts(String account, String windowId) {
        String vendor = UsageAccounts.vendor(account);
        String period = QuotaRates.period(windowId);
        if (vendor == null || period == null) return Starts.FIXED;
        return switch (table.path("vendors").path(vendor).path("starts").path(period).asText("fixed")) {
            case "first-use" -> Starts.FIRST_USE;
            case "sliding" -> Starts.SLIDING;
            default -> Starts.FIXED;
        };
    }

    /** Whether the formula has rules for {@code account}'s vendor at all. */
    boolean covers(String account) {
        String vendor = UsageAccounts.vendor(account);
        return vendor != null && table.path("vendors").has(vendor);
    }

    /** The plan {@code account} was on at {@code at}; null when neither the user file nor the reading names one. */
    String planAt(String account, String readingPlan, Instant at) {
        String vendor = UsageAccounts.vendor(account);
        return vendor == null ? null : plan(account, vendor, readingPlan, at);
    }

    /** When {@code account} changed plans, oldest first: its plan history's {@code from}s. */
    List<Instant> changes(String account) {
        String vendor = UsageAccounts.vendor(account);
        if (vendor == null) return List.of();
        JsonNode history = named(account, vendor);
        if (!history.isArray()) return List.of();
        List<Instant> out = new ArrayList<>();
        for (JsonNode step : history) {
            Instant from = instant(step.path("from").asText(""));
            if (from != null) out.add(from);
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    private JsonNode named(String account, String vendor) {
        JsonNode plans = table.path("plans");
        JsonNode mine = plans.path(account);
        return mine.isMissingNode() || mine.isNull() ? plans.path(vendor) : mine;
    }

    private String plan(String account, String vendor, String readingPlan, Instant at) {
        JsonNode history = named(account, vendor);
        String named = "";
        if (history.isArray()) {
            // The latest step begun by then; a step with no {@code from} has always applied.
            Instant latest = null;
            for (JsonNode step : history) {
                Instant from = instant(step.path("from").asText(""));
                Instant begun = from == null ? Instant.MIN : from;
                if (at != null && begun.isAfter(at)) continue;
                if (latest == null || !begun.isBefore(latest)) {
                    latest = begun;
                    named = step.path("plan").asText("");
                }
            }
        } else {
            named = history.asText("");
        }
        if (!named.isBlank()) return named.toLowerCase(Locale.ROOT);
        return readingPlan == null || readingPlan.isBlank() ? null : readingPlan.toLowerCase(Locale.ROOT);
    }

    private static Instant instant(String text) {
        if (text == null || text.isBlank()) return null;
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException malformed) {
            return null;
        }
    }

    private static double credits(JsonNode rules, String plan, String period, Entry entry) {
        JsonNode model = rules.path("models").path(lower(entry.model()));
        double total = rules.path("windows").path(period).path(plan).asDouble(0);
        double divisor = rules.path("divisor").asDouble(0);
        if (model.isMissingNode() || total <= 0 || divisor <= 0) return Double.NaN;
        double units = (entry.input() + entry.cacheWrite()) * model.path("input").asDouble()
                + entry.cacheRead() * model.path("cacheRead").asDouble()
                + entry.output() * model.path("output").asDouble();
        double credits = units / divisor * (peak(rules.path("peak"), entry.at()) ? 1 : rules.path("offPeak").asDouble(1));
        return 100 * credits / total;
    }

    /** Whether {@code at} falls in the vendor's peak hours (full rate); true when it names none. */
    static boolean peak(JsonNode peak, Instant at) {
        if (peak.isMissingNode() || !peak.has("offset")) return true;
        OffsetDateTime local = at.atOffset(ZoneOffset.of(peak.path("offset").asText()));
        boolean day = false;
        for (JsonNode d : peak.path("days")) {
            if (DayOfWeek.of(d.asInt()) == local.getDayOfWeek()) day = true;
        }
        int hour = local.getHour();
        return day && hour >= peak.path("fromHour").asInt(0) && hour < peak.path("toHour").asInt(24);
    }

    private double dollars(JsonNode rules, String plan, String period, Entry entry) {
        double fraction = rules.path("windows").path(period).asDouble(0);
        JsonNode model = goModel(entry.model());
        if (fraction <= 0 || model == null) return Double.NaN;
        double monthly = model.path("go").path("monthly_usage").path(plan).asDouble(0);
        JsonNode text = model.path("cost").path("text");
        if (monthly <= 0 || text.isMissingNode()) return Double.NaN;
        double input = text.path("input").path("price").asDouble(0);
        JsonNode cache = text.path("input").path("cache");
        double read = cache.has("read") ? cache.path("read").asDouble() : input;
        JsonNode write = cache.path("write");
        double write5m = write.isNumber() ? write.asDouble() : write.has("5m") ? write.path("5m").asDouble() : input;
        double write1h = write.isNumber() ? write.asDouble() : write.has("1h") ? write.path("1h").asDouble() : write5m;
        long hour = entry.detail() == null ? 0 : entry.detail().cacheWrite1h();
        long fiveMinute = Math.max(0, entry.cacheWrite() - hour);
        double usd = (entry.input() * input + entry.output() * text.path("output").path("price").asDouble(0)
                + entry.cacheRead() * read + fiveMinute * write5m + hour * write1h) / 1_000_000;
        return 100 * usd / monthly / fraction;
    }

    /** Go's catalog entry for {@code model} ({@code opencode-go/<id>}); null when it is not a Go model. */
    private JsonNode goModel(String model) {
        if (model == null) return null;
        String id = model.startsWith("opencode-go/") ? model.substring("opencode-go/".length()) : model;
        if (!catalogLoaded) {
            catalogLoaded = true;
            catalog = openCodeCatalog.get();
        }
        if (catalog == null) return null;
        for (JsonNode entry : catalog.path("data")) {
            if (id.equals(entry.path("id").asText())) return entry;
        }
        return null;
    }

    /** Go's public model list: the cache while fresh, else the network (refreshing the cache), else a stale cache. */
    static JsonNode cachedCatalog(Path cache, String url) {
        JsonNode cached = read(cache);
        try {
            if (cached != null && Files.getLastModifiedTime(cache).toInstant().plus(CATALOG_TTL).isAfter(Instant.now())) {
                return cached;
            }
        } catch (IOException unreadable) {
            // fall through to the network
        }
        if (url == null || url.isBlank()) return cached;
        try {
            HttpClient client = ai.kompile.cli.common.http.KompileHttpClient.sharedHttpClient(Duration.ofSeconds(10));
            HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15))
                    .header("User-Agent", "kompile-cli").GET().build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) return cached;
            JsonNode fresh = MAPPER.readTree(response.body());
            if (!fresh.path("data").isArray()) return cached;
            Files.createDirectories(cache.getParent());
            Path temporary = Files.createTempFile(cache.getParent(), ".opencode-go-models-", ".tmp");
            Files.writeString(temporary, response.body());
            Files.move(temporary, cache, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return fresh;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return cached;
        } catch (IOException | RuntimeException unavailable) {
            return cached;
        }
    }

    static JsonNode shipped() {
        try (InputStream input = PlanAllowances.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            return input == null ? MAPPER.createObjectNode() : MAPPER.readTree(input);
        } catch (IOException unreadable) {
            return MAPPER.createObjectNode();
        }
    }

    private static JsonNode read(Path file) {
        if (file == null || !Files.isRegularFile(file)) return null;
        try {
            return MAPPER.readTree(file.toFile());
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    /** {@code base} with every key of {@code user} laid over it, objects merged key by key. */
    static JsonNode merged(JsonNode base, JsonNode user) {
        if (user == null || !user.isObject()) return base;
        if (base == null || !base.isObject()) return user;
        ObjectNode out = ((ObjectNode) base).deepCopy();
        for (Iterator<Map.Entry<String, JsonNode>> it = user.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> field = it.next();
            JsonNode mine = out.get(field.getKey());
            out.set(field.getKey(), mine != null && mine.isObject() && field.getValue().isObject()
                    ? merged(mine, field.getValue()) : field.getValue());
        }
        return out;
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}

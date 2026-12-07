/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How much of each quota window a unit of usage takes, fitted from the vendor's own readings,
 * per account and window. Between resets a window's used percentage is a running total: at every
 * reading, total = offset + Σ rate_feature × usage_feature-so-far + rate_unseen × hours-so-far,
 * fitted with every rate ≥ 0 (non-negative least squares, exact active-set). Fitting the running
 * total, not each interval's change, keeps what whole-percent readings carry:
 * <ul>
 *   <li><b>whole-percent readings</b> (every reading an integer): a reading is the total rounded to
 *       a step, so between readings the only exact fact is a step — the total crossed that level
 *       inside that interval. Each step is a row: the level it crossed, against the usage so far at
 *       the interval's midpoint; its error is where in the interval the crossing fell, so each row is
 *       weighted by how much usage the interval held (per-message readings pin a step to a few
 *       hundredths of a percent). The offset — where in its first percent a segment started — is
 *       fitted per segment, which also absorbs whether the vendor floors or rounds;</li>
 *   <li><b>exact readings</b>: every reading is a row.</li>
 * </ul>
 * How token types weigh against each other is the open question — vendors do not publish a plan's
 * weighting — so two fits are made:
 * <ul>
 *   <li><b>learned</b>: each model's input, output, cache-read and cache-write tokens are separate
 *       features (millions of tokens), so the readings themselves say what a cache read costs
 *       against an output token. Used only with {@value #MOVES_PER_RATE} steps per fitted rate, when
 *       every type's rate is measured (above zero by {@value #SIGNIFICANT} standard errors) and when it
 *       leaves measurably less of the readings unexplained than the other fit;</li>
 *   <li><b>API price ratios</b> (assumed): a priced model's usage is its API-priced dollars, i.e.
 *       the price table's input/output/cache ratios are taken as the plan's, so {@code 1% ≈ $x} and,
 *       from that model's own mix, {@code 1% ≈ N tokens}; an unpriced model counts raw tokens.</li>
 * </ul>
 * A priced model the readings cannot tell apart from zero — seen in fewer than {@value #MIN_MOVING}
 * steps, or fitted below two standard errors (a small model that only ever runs beside a big one) —
 * gets no rate of its own: it is charged at the best-evidenced priced model's $-rate, their API price
 * ratio, and says so ({@link Rate#sharedWith()}). A fitted zero is the fit's bound, not a measurement.
 * {@code unseen} is the per-hour growth no recorded request explains: the same quota used
 * elsewhere (the vendor's web app, another machine). It is never attributed to a request.
 * Readings come with requests, so nonstop use looks like steady hourly growth from inside the
 * readings alone. When the requests are known from a window's start (its reset less the length
 * in its label), each segment also gets an <b>anchor</b> row: the window stood at 0% then, so the
 * usage between the start and the segment's first reading, plus unseen hours, must reach that
 * reading. That pins the whole-window total, which the readings' own span cannot.
 * A window needs {@value #MIN_MOVING} steps before a rate is shown.
 */
public final class QuotaRates {
    static final int MIN_MOVING = 3;
    /** Steps needed per fitted rate (unseen included) before token types are fitted separately. */
    static final int MOVES_PER_RATE = 3;
    static final String[] TOKEN_TYPES = {"input", "output", "cache read", "cache write"};
    static final Duration RESET_TOLERANCE = Duration.ofMinutes(2);
    static final String UNSEEN = "unseen";
    /** A segment's starting offset column; one per run of readings between resets. */
    private static final String OFFSET = "\u0000offset ";
    private static final Pattern WINDOW_LENGTH = Pattern.compile("(\\d{1,4})[- ](hour|day|week|month)s?\\b", Pattern.CASE_INSENSITIVE);
    /** A label naming its length in a word: OpenCode Go's {@code weekly limit}, {@code monthly allowance}. */
    private static final Pattern WINDOW_WORD = Pattern.compile("\\b(hourly|daily|weekly|monthly)\\b", Pattern.CASE_INSENSITIVE);
    /** Error of a step's level that no interval narrows, in percent. */
    static final double STEP_FLOOR = 0.02;
    /** A rate below this many standard errors is not told apart from zero. */
    static final double SIGNIFICANT = 2.0;
    /** Share of the price-ratio fit's unexplained variance a per-token-type fit must remove to replace it. */
    static final double LEARNED_RESIDUAL_CUT = 0.1;

    private QuotaRates() { }

    /**
     * One model's rate: {@code percentPerUnit} of the window per dollar (priced) or per million tokens.
     * {@code movingIntervals} is how many steps it ran before; {@code sharedWith} names the model whose
     * $-rate it was charged at (not told apart from zero: their API price ratio), null when its own;
     * {@code stdError} is the rate's standard error, NaN when the readings cannot give one.
     * {@code measured} is false when the readings cannot tell the rate apart from zero (fewer than
     * {@value #MIN_MOVING} steps, or under {@value #SIGNIFICANT} standard errors) and it had no measured
     * model's rate to take: such a model is "not measured yet" and adds nothing to a share.
     */
    public record Rate(String model, boolean priced, double percentPerUnit, double units, long tokens, int movingIntervals,
                       String sharedWith, double stdError, boolean measured) {
        /** Dollars (priced) or millions of tokens that take 1% of the window; NaN when the rate is 0. */
        public double unitsPerPercent() {
            return percentPerUnit > 0 ? 1 / percentPerUnit : Double.NaN;
        }

        /** Tokens of this model's observed mix that take 1%; NaN when unknown. */
        public double tokensPerPercent() {
            if (percentPerUnit <= 0 || units <= 0) return Double.NaN;
            return tokens / units / percentPerUnit;
        }

        /** The standard error as a share of the rate; NaN when either is unknown or the rate is 0. */
        public double relativeError() {
            return percentPerUnit > 0 && Double.isFinite(stdError) ? stdError / percentPerUnit : Double.NaN;
        }
    }

    /**
     * One window's fit. {@code intervals} counts reading-to-reading intervals, {@code moving} the
     * steps (intervals the percentage grew in); {@code r2} is of the running total, null when nothing
     * moved; {@code unseenPerHour} is the percentage per hour no recorded request explains.
     */
    public record Fit(String account, String vendor, String plan, String window, int intervals, int moving,
                      Double r2, Map<String, Rate> rates, double unseenPerHour, Weighting weighting) {
        public boolean learned() {
            return weighting == Weighting.LEARNED;
        }

        public boolean enough() {
            return moving >= MIN_MOVING && rates.values().stream().anyMatch(r -> r.measured() && r.percentPerUnit() > 0);
        }

        /**
         * The share of this window {@code entry} took, in percent; 0 when it is another account's,
         * outside this window's model pool, unfitted, or its model's rate is not measured yet ({@link #unmeasured}).
         */
        public double percentOf(Entry entry) {
            if (!enough() || entry == null || !account.equals(QuotaRates.account(entry))
                    || !windowApplies(vendor, window, entry)) return 0;
            double share = 0;
            for (Feature feature : features(entry, learned())) {
                Rate rate = rates.get(feature.name());
                if (rate != null && rate.measured()) share += rate.percentPerUnit() * feature.units();
            }
            return share;
        }

        /** Whether {@code entry} belongs to this window's account and model pool, but a rate it needs is not measured yet. */
        public boolean unmeasured(Entry entry) {
            if (!enough() || entry == null || !account.equals(QuotaRates.account(entry))
                    || !windowApplies(vendor, window, entry)) return false;
            for (Feature feature : features(entry, learned())) {
                Rate rate = rates.get(feature.name());
                if (rate != null && !rate.measured()) return true;
            }
            return false;
        }
    }

    /** How a fit weighed token types against each other. */
    public enum Weighting {
        /** Per token type, from the readings: they carried it and it explained them better. */
        LEARNED,
        /** API price ratios: a per-token-type fit had the data but did not measure every type, or explained no more. */
        PRICE_RATIOS_TESTED,
        /** API price ratios, assumed: too few steps to fit token types separately. */
        PRICE_RATIOS_ASSUMED
    }

    /** One regression feature of a request: its name, its units and the tokens behind them. */
    record Feature(String name, double units, long tokens) { }

    /** When a window began: its reset less the length in its label ({@code 7-day window}); null when either is unknown. */
    static Instant began(String windowId, Instant resetsAt) {
        String period = period(windowId);
        if (resetsAt == null || period == null) return null;
        // A month is a calendar month back from the reset, not 30 days.
        if (period.endsWith("M")) {
            return resetsAt(resetsAt).atOffset(ZoneOffset.UTC)
                    .minusMonths(Long.parseLong(period.substring(1, period.length() - 1))).toInstant();
        }
        return resetsAt(resetsAt).minus(length(windowId));
    }

    /** A vendor's reset time to the nearest minute: it jitters by under a second (04:59:59.6 for 05:00). */
    static Instant resetsAt(Instant reported) {
        return reported == null ? null : reported.plusSeconds(30).truncatedTo(ChronoUnit.MINUTES);
    }

    /**
     * A window's length from its label ({@code 7-day window}, {@code 5-hour window}, {@code (1 week)},
     * {@code weekly limit}); a month counts 30 days. Null when the label names none.
     */
    static Duration length(String windowId) {
        String period = period(windowId);
        if (period == null) return null;
        long count = Long.parseLong(period.replaceAll("[^0-9]", ""));
        if (period.startsWith("PT")) return Duration.ofHours(count);
        return period.endsWith("M") ? Duration.ofDays(30 * count) : Duration.ofDays(count);
    }

    /**
     * A window's period as an ISO-8601 key from its label: {@code PT5H}, {@code P7D}, {@code P1M}
     * (weeks as days, so {@code 1 week} and {@code 7-day} agree); null when the label names none.
     */
    static String period(String windowId) {
        if (windowId == null) return null;
        long count;
        String unit;
        Matcher length = WINDOW_LENGTH.matcher(windowId);
        if (length.find()) {
            count = Long.parseLong(length.group(1));
            unit = length.group(2).toLowerCase(Locale.ROOT);
        } else {
            Matcher word = WINDOW_WORD.matcher(windowId);
            if (!word.find()) return null;
            count = 1;
            String named = word.group(1).toLowerCase(Locale.ROOT);
            unit = named.equals("daily") ? "day" : named.substring(0, named.length() - 2);
        }
        if (count <= 0) return null;
        return switch (unit) {
            case "hour" -> "PT" + count + "H";
            case "day" -> "P" + count + "D";
            case "week" -> "P" + (7 * count) + "D";
            default -> "P" + count + "M";
        };
    }

    /** Fits every (account, window) the readings cover, from the requests in {@code entries}; no anchors. */
    public static List<Fit> fit(List<QuotaReading> readings, List<Entry> entries) {
        return fit(readings, entries, null);
    }

    /**
     * Fits every (account, window) the readings cover, from the requests in {@code entries}, which are
     * complete from {@code entriesFrom} on: a window that began at or after it is anchored at 0%.
     */
    public static List<Fit> fit(List<QuotaReading> readings, List<Entry> entries, Instant entriesFrom) {
        Map<String, List<QuotaReading>> byAccount = new TreeMap<>();
        for (QuotaReading reading : readings) {
            if (reading.account() != null) byAccount.computeIfAbsent(reading.account(), a -> new ArrayList<>()).add(reading);
        }
        Map<String, List<Entry>> requests = new LinkedHashMap<>();
        for (Entry entry : entries) {
            String account = account(entry);
            if (account != null) requests.computeIfAbsent(account, a -> new ArrayList<>()).add(entry);
        }
        List<Fit> fits = new ArrayList<>();
        for (Map.Entry<String, List<QuotaReading>> group : byAccount.entrySet()) {
            List<QuotaReading> series = new ArrayList<>(group.getValue());
            series.sort(Comparator.comparing(QuotaReading::at));
            List<Entry> charged = new ArrayList<>(requests.getOrDefault(group.getKey(), List.of()));
            charged.sort(Comparator.comparing(Entry::at));
            QuotaReading last = series.get(series.size() - 1);
            Map<String, List<Point>> windows = new LinkedHashMap<>();
            for (QuotaReading reading : series) {
                for (QuotaReading.Window window : reading.windows()) {
                    windows.computeIfAbsent(window.id(), w -> new ArrayList<>())
                            .add(new Point(reading.at(), window.usedPercent(), window.resetsAt()));
                }
            }
            for (Map.Entry<String, List<Point>> window : windows.entrySet()) {
                String pool = windowPool(last.vendor(), window.getKey());
                if (pool == null) continue;
                List<Entry> eligible = pool.isEmpty() ? charged
                        : charged.stream().filter(e -> windowApplies(last.vendor(), window.getKey(), e)).toList();
                fits.add(fitWindow(group.getKey(), last.vendor(), last.plan(), window.getKey(), window.getValue(), eligible,
                        entriesFrom));
            }
        }
        return fits;
    }

    /** True for vendor windows that meter non-LLM-token resources (MCP/search calls, dedicated code review). */
    static boolean isNonTokenWindow(String vendor, String windowId) {
        if (windowId == null) return false;
        String lower = windowId.toLowerCase(Locale.ROOT);
        return lower.startsWith("mcp/search quota") || lower.startsWith("code review");
    }

    /**
     * Canonical pool key for {@code windowId} on {@code vendor}: {@code ""} for an account-wide pool,
     * a pool tag (e.g. {@code claude:opus}, {@code gemini:gemini}) for a model-scoped pool, or
     * {@code null} for a non-token window.
     */
    static String windowPool(String vendor, String windowId) {
        if (windowId == null) return "";
        if (isNonTokenWindow(vendor, windowId)) return null;
        String v = vendor == null ? "" : vendor.toLowerCase(Locale.ROOT);
        String w = windowId.toLowerCase(Locale.ROOT);
        if (UsageAccounts.CLAUDE.equals(v)) {
            if (w.contains("opus")) return "claude:opus";
            if (w.contains("sonnet")) return "claude:sonnet";
            return "";
        }
        if (UsageAccounts.GEMINI.equals(v)) {
            if (w.startsWith("gemini ")) return "gemini:gemini";
            if (w.startsWith("claude and gpt ") || (w.contains("claude") && w.contains("gpt"))) {
                return "gemini:claude-gpt";
            }
            return "";
        }
        return "";
    }

    /** Whether {@code entry}'s model draws from {@code windowId} on {@code vendor}. */
    static boolean windowApplies(String vendor, String windowId, Entry entry) {
        if (entry == null) return false;
        String pool = windowPool(vendor, windowId);
        if (pool == null) return false;
        if (pool.isEmpty()) return true;
        String model = entry.model() == null ? "" : entry.model().toLowerCase(Locale.ROOT);
        if (model.isBlank()) return false;
        return switch (pool) {
            case "claude:opus" -> model.contains("opus");
            case "claude:sonnet" -> model.contains("sonnet");
            case "gemini:gemini" -> model.contains("gemini");
            case "gemini:claude-gpt" -> model.contains("claude") || model.contains("gpt")
                    || model.contains("codex") || model.matches(".*\\bo[134]([-_].*|$)");
            default -> true;
        };
    }

    private record Point(Instant at, double used, Instant resetsAt) { }

    /**
     * The per-token-type fit when the readings can carry it (enough steps for its rates) and it leaves
     * measurably less unexplained; else the API-price-ratio fit, saying whether that was tested
     * against a learned weighting or only assumed.
     */
    private static Fit fitWindow(String account, String vendor, String plan, String window, List<Point> points,
                                 List<Entry> charged, Instant entriesFrom) {
        Fit byPrice = fitWindow(account, vendor, plan, window, points, charged, entriesFrom, false);
        Fit learned = fitWindow(account, vendor, plan, window, points, charged, entriesFrom, true);
        if (learned.moving() < MOVES_PER_RATE * (learned.rates().size() + 1) || learned.r2() == null
                || learned.rates().values().stream().anyMatch(r -> r.movingIntervals() < MIN_MOVING)) {
            return byPrice;
        }
        // A model's token types rise together, so a per-type fit can "explain" the readings by zeroing most
        // types and loading one: it replaces price ratios only when every type it fitted is measured.
        boolean everyTypeMeasured = learned.rates().values().stream().allMatch(QuotaRates::significant);
        if (byPrice.r2() == null && everyTypeMeasured) return learned;
        double priceLeft = byPrice.r2() == null ? 1 : 1 - byPrice.r2();
        double learnedLeft = 1 - learned.r2();
        if (everyTypeMeasured && learnedLeft < priceLeft * (1 - LEARNED_RESIDUAL_CUT) - 1e-9) return learned;
        return new Fit(byPrice.account(), byPrice.vendor(), byPrice.plan(), byPrice.window(), byPrice.intervals(),
                byPrice.moving(), byPrice.r2(), byPrice.rates(), byPrice.unseenPerHour(), Weighting.PRICE_RATIOS_TESTED);
    }

    /** The running-total rows of one window, with what each feature ran and where it ran. */
    private static final class Design {
        final List<Map<String, Double>> rows = new ArrayList<>();
        final List<Double> targets = new ArrayList<>();
        /** Per row, the usage inside its interval (whole-percent steps), for the row's weight; null otherwise. */
        final List<Map<String, Double>> spans = new ArrayList<>();
        final Map<String, double[]> totals = new TreeMap<>(); // feature -> {units, tokens}
        final Map<String, Boolean> priced = new LinkedHashMap<>();
        final Map<String, Integer> evidence = new LinkedHashMap<>(); // feature -> steps it ran before
        final List<String> offsets = new ArrayList<>();
        int intervals;
        int moving;
    }

    private static Fit fitWindow(String account, String vendor, String plan, String window, List<Point> points,
                                 List<Entry> charged, Instant entriesFrom, boolean learned) {
        boolean whole = points.stream().allMatch(p -> p.used() == Math.rint(p.used()));
        Design design = design(segments(points), charged, learned, whole, window, entriesFrom);

        Map<String, String> column = new LinkedHashMap<>();
        for (String feature : design.totals.keySet()) column.put(feature, feature);
        double[] weights = new double[design.rows.size()];
        Arrays.fill(weights, 1);
        Solution solution = solve(design, column, weights);
        if (whole) {
            // Weight each step by where in its interval the crossing could have fallen: the usage it held.
            for (int r = 0; r < weights.length; r++) {
                double within = 0;
                for (Map.Entry<String, Double> used : design.spans.get(r).entrySet()) {
                    within += solution.rate(UNSEEN.equals(used.getKey()) ? UNSEEN : column.get(used.getKey())) * used.getValue();
                }
                weights[r] = 1 / (STEP_FLOOR * STEP_FLOOR + within * within / 12);
            }
            solution = solve(design, column, weights);
        }
        // A priced model the readings cannot tell apart from zero is charged at the best-evidenced priced
        // model's $-rate, their API price ratio: a fitted zero is the bound, not a measurement.
        String host = null;
        if (!learned) {
            host = host(design, solution, true);
            // Collinear models inflate every error; the biggest one seen across enough steps still hosts.
            if (host == null) host = host(design, solution, false);
            if (host != null) {
                boolean borrowed = false;
                for (String feature : design.totals.keySet()) {
                    if (feature.equals(host) || !design.priced.getOrDefault(feature, false)
                            || measured(design, solution, feature)) continue;
                    column.put(feature, host);
                    borrowed = true;
                }
                if (borrowed) solution = solve(design, column, weights);
            }
        }
        Map<String, Rate> rates = new LinkedHashMap<>();
        for (String feature : design.totals.keySet()) {
            String own = column.get(feature);
            double[] total = design.totals.get(feature);
            // Its own rate counts once the readings tell it from zero; a borrowed one is the host's.
            boolean measured = !own.equals(feature) || own.equals(host) || measured(design, solution, feature);
            rates.put(feature, new Rate(feature, design.priced.getOrDefault(feature, false), solution.rate(own),
                    total[0], (long) total[1], design.evidence.getOrDefault(feature, 0),
                    own.equals(feature) ? null : own, solution.stdError(own), measured));
        }
        return new Fit(account, vendor, plan, window, design.intervals, design.moving, solution.r2(), rates,
                solution.rate(UNSEEN), learned ? Weighting.LEARNED : Weighting.PRICE_RATIOS_ASSUMED);
    }

    /**
     * The priced model with the most usage whose rate is {@code measured}; else, when collinear models
     * left none measured (the solver may hand a big model's share to a small one), the one with the most
     * usage across enough steps, whatever its own rate came out.
     */
    private static String host(Design design, Solution solution, boolean significant) {
        String host = null;
        for (String feature : design.totals.keySet()) {
            if (!design.priced.getOrDefault(feature, false)) continue;
            boolean candidate = significant ? measured(design, solution, feature)
                    : design.evidence.getOrDefault(feature, 0) >= MIN_MOVING;
            if (!candidate) continue;
            if (host == null || design.totals.get(feature)[0] > design.totals.get(host)[0]) host = feature;
        }
        return host;
    }

    /** A fitted rate above zero by at least {@value #SIGNIFICANT} standard errors (or with no error to judge by). */
    private static boolean significant(Rate rate) {
        return rate.percentPerUnit() > 0
                && (!Double.isFinite(rate.stdError()) || rate.percentPerUnit() >= SIGNIFICANT * rate.stdError());
    }

    /** Whether the readings tell {@code feature}'s rate apart from zero: enough steps and two standard errors. */
    private static boolean measured(Design design, Solution solution, String feature) {
        if (design.evidence.getOrDefault(feature, 0) < MIN_MOVING) return false;
        double rate = solution.rate(feature);
        if (rate <= 0) return false;
        double error = solution.stdError(feature);
        return !Double.isFinite(error) || rate >= SIGNIFICANT * error;
    }

    /**
     * Runs of readings with no reset between them; readings at the same instant as the one before are dropped.
     * Small downward ticks while {@code resetsAt} stays unchanged (e.g. fractional replenishment or estimation
     * jitter on Gemini's windows) stay in the same segment rather than fragmenting the window into dozens of
     * offset-heavy slices.
     */
    private static List<List<Point>> segments(List<Point> points) {
        List<List<Point>> segments = new ArrayList<>();
        List<Point> current = new ArrayList<>();
        for (Point point : points) {
            if (!current.isEmpty()) {
                Point last = current.get(current.size() - 1);
                if (!point.at().isAfter(last.at())) continue;
                boolean sameReset = last.resetsAt() != null && point.resetsAt() != null && !resetBetween(last, point);
                boolean dropped = point.used() < last.used()
                        && (!sameReset || (last.used() - point.used() >= 5.0 && point.used() <= last.used() * 0.5));
                if (dropped || resetBetween(last, point)) {
                    segments.add(current);
                    current = new ArrayList<>();
                }
            }
            current.add(point);
        }
        if (!current.isEmpty()) segments.add(current);
        return segments;
    }

    private static Design design(List<List<Point>> segments, List<Entry> charged, boolean learned, boolean whole,
                                 String window, Instant entriesFrom) {
        Design design = new Design();
        int cursor = 0;
        Set<Instant> anchoredWindows = new LinkedHashSet<>();
        for (List<Point> segment : segments) {
            Point first = segment.get(0);
            String offset = OFFSET + design.offsets.size();
            boolean used = false;
            // The window stood at 0% when it began: the usage from then to the first reading reaches it.
            // Only the first segment of a given reset period is anchored at 0% (never a mid-window split).
            Instant began = entriesFrom == null ? null : began(window, first.resetsAt());
            boolean anchored = began != null && !began.isBefore(entriesFrom) && began.isBefore(first.at())
                    && anchoredWindows.add(began);
            Map<String, Double> sinceStart = new LinkedHashMap<>();
            if (anchored) {
                for (Entry entry : charged) {
                    if (!entry.at().isAfter(began)) continue;
                    if (entry.at().isAfter(first.at())) break;
                    for (Feature feature : features(entry, learned)) {
                        sinceStart.merge(feature.name(), feature.units(), Double::sum);
                        double[] total = design.totals.computeIfAbsent(feature.name(), f -> new double[2]);
                        total[0] += feature.units();
                        total[1] += feature.tokens();
                        design.priced.putIfAbsent(feature.name(), !learned && entry.costUsd() != null);
                    }
                }
            }
            while (cursor < charged.size() && !charged.get(cursor).at().isAfter(first.at())) cursor++;
            Map<String, Double> running = new LinkedHashMap<>();
            Set<String> sinceStep = new LinkedHashSet<>();
            for (int i = 1; i < segment.size(); i++) {
                Point a = segment.get(i - 1), b = segment.get(i);
                Map<String, Double> before = new LinkedHashMap<>(running);
                Map<String, Double> within = new LinkedHashMap<>();
                while (cursor < charged.size() && !charged.get(cursor).at().isAfter(b.at())) {
                    Entry entry = charged.get(cursor++);
                    for (Feature feature : features(entry, learned)) {
                        running.merge(feature.name(), feature.units(), Double::sum);
                        within.merge(feature.name(), feature.units(), Double::sum);
                        double[] total = design.totals.computeIfAbsent(feature.name(), f -> new double[2]);
                        total[0] += feature.units();
                        total[1] += feature.tokens();
                        design.priced.putIfAbsent(feature.name(), !learned && entry.costUsd() != null);
                        sinceStep.add(feature.name());
                    }
                }
                design.intervals++;
                double hoursA = hours(first, a), hoursB = hours(first, b);
                boolean step = b.used() > a.used();
                if (step) {
                    design.moving++;
                    for (String feature : sinceStep) design.evidence.merge(feature, 1, Integer::sum);
                    sinceStep.clear();
                }
                Map<String, Double> row = new LinkedHashMap<>();
                if (whole) {
                    if (!step) continue;
                    // The total crossed the level(s) between a and b somewhere in the interval: at its midpoint.
                    for (Map.Entry<String, Double> sofar : running.entrySet()) {
                        row.put(sofar.getKey(), (before.getOrDefault(sofar.getKey(), 0.0) + sofar.getValue()) / 2);
                    }
                    row.put(UNSEEN, (hoursA + hoursB) / 2);
                    within.put(UNSEEN, hoursB - hoursA);
                    design.targets.add((a.used() + b.used() + 1) / 2 - first.used());
                    design.spans.add(within);
                } else {
                    row.putAll(running);
                    row.put(UNSEEN, hoursB);
                    design.targets.add(b.used() - first.used());
                    design.spans.add(null);
                }
                row.put(offset, 1.0);
                design.rows.add(row);
                used = true;
            }
            if (used && anchored) {
                // first.used = offset + usage(began → first) + unseen × hours(began → first), as a row:
                Map<String, Double> row = new LinkedHashMap<>();
                sinceStart.forEach((feature, units) -> row.put(feature, -units));
                row.put(UNSEEN, -Duration.between(began, first.at()).toMillis() / 3_600_000.0);
                row.put(offset, 1.0);
                design.rows.add(row);
                design.targets.add(-first.used());
                design.spans.add(whole ? new LinkedHashMap<>() : null);
            }
            if (used) design.offsets.add(offset);
        }
        return design;
    }

    private static double hours(Point first, Point at) {
        return Duration.between(first.at(), at.at()).toMillis() / 3_600_000.0;
    }

    /** One solve: the columns, their values, standard errors and the running total's R². */
    private record Solution(List<String> columns, double[] values, double[] stdErrors, Double r2) {
        double rate(String column) {
            int index = columns.indexOf(column);
            return index < 0 ? 0 : values[index];
        }

        double stdError(String column) {
            int index = columns.indexOf(column);
            return index < 0 ? Double.NaN : stdErrors[index];
        }
    }

    /** Weighted non-negative least squares over {@code design}, its features merged per {@code column}. */
    private static Solution solve(Design design, Map<String, String> column, double[] weights) {
        List<String> columns = new ArrayList<>(new LinkedHashSet<>(column.values()));
        columns.add(UNSEEN);
        columns.addAll(design.offsets);
        List<Map<String, Double>> merged = new ArrayList<>(design.rows.size());
        for (Map<String, Double> row : design.rows) {
            Map<String, Double> into = new LinkedHashMap<>();
            row.forEach((feature, units) -> into.merge(column.getOrDefault(feature, feature), units, Double::sum));
            merged.add(into);
        }
        List<Map<String, Double>> scaled = new ArrayList<>(merged.size());
        List<Double> targets = new ArrayList<>(merged.size());
        for (int r = 0; r < merged.size(); r++) {
            double root = Math.sqrt(weights[r]);
            Map<String, Double> row = new LinkedHashMap<>();
            merged.get(r).forEach((feature, value) -> row.put(feature, value * root));
            scaled.add(row);
            targets.add(design.targets.get(r) * root);
        }
        double[] values = nnls(scaled, targets, columns);
        return new Solution(columns, values, stdErrors(scaled, targets, columns, values),
                r2(merged, design.targets, columns, values));
    }

    /**
     * Each coefficient's standard error: s²·(XᵀX)⁻¹ over the weighted rows, s² from the residual.
     * NaN throughout when there are no more rows than columns.
     */
    private static double[] stdErrors(List<Map<String, Double>> rows, List<Double> b, List<String> features, double[] w) {
        int n = features.size();
        double[] out = new double[n];
        if (rows.size() <= n) {
            Arrays.fill(out, Double.NaN);
            return out;
        }
        double[][] g = gram(rows, features);
        double residual = 0;
        for (int r = 0; r < rows.size(); r++) {
            double predicted = 0;
            for (int f = 0; f < n; f++) predicted += w[f] * rows.get(r).getOrDefault(features.get(f), 0.0);
            residual += Math.pow(b.get(r) - predicted, 2);
        }
        double variance = residual / (rows.size() - n);
        double[][] inverse = invert(g);
        for (int i = 0; i < n; i++) out[i] = inverse == null ? Double.NaN : Math.sqrt(Math.max(0, variance * inverse[i][i]));
        return out;
    }

    private static double[][] gram(List<Map<String, Double>> rows, List<String> features) {
        int n = features.size();
        double[][] g = new double[n][n];
        double[] x = new double[n];
        for (Map<String, Double> row : rows) {
            for (int f = 0; f < n; f++) x[f] = row.getOrDefault(features.get(f), 0.0);
            for (int i = 0; i < n; i++) {
                if (x[i] == 0) continue;
                for (int j = 0; j < n; j++) g[i][j] += x[i] * x[j];
            }
        }
        return g;
    }

    /** Gauss-Jordan inverse with a vanishing ridge, so collinear columns read as unmeasurable, not as an error. */
    private static double[][] invert(double[][] matrix) {
        int n = matrix.length;
        double trace = 0;
        for (int i = 0; i < n; i++) trace += matrix[i][i];
        double ridge = Math.max(1e-300, 1e-12 * trace / Math.max(1, n));
        double[][] a = new double[n][2 * n];
        for (int i = 0; i < n; i++) {
            System.arraycopy(matrix[i], 0, a[i], 0, n);
            a[i][i] += ridge;
            a[i][n + i] = 1;
        }
        for (int c = 0; c < n; c++) {
            int pivot = c;
            for (int r = c + 1; r < n; r++) if (Math.abs(a[r][c]) > Math.abs(a[pivot][c])) pivot = r;
            if (Math.abs(a[pivot][c]) < 1e-300) return null;
            double[] swap = a[c]; a[c] = a[pivot]; a[pivot] = swap;
            double scale = a[c][c];
            for (int k = 0; k < 2 * n; k++) a[c][k] /= scale;
            for (int r = 0; r < n; r++) {
                if (r == c || a[r][c] == 0) continue;
                double factor = a[r][c];
                for (int k = 0; k < 2 * n; k++) a[r][k] -= factor * a[c][k];
            }
        }
        double[][] inverse = new double[n][n];
        for (int i = 0; i < n; i++) System.arraycopy(a[i], n, inverse[i], 0, n);
        return inverse;
    }

    /**
     * A window that rolled over between two readings: the first reading's reset time had passed
     * by the second, or the reset time moved on (beyond a recomputed-countdown jitter).
     */
    private static boolean resetBetween(Point a, Point b) {
        if (a.resetsAt() == null) return false;
        if (!a.resetsAt().isAfter(b.at())) return true;
        return b.resetsAt() != null
                && Duration.between(a.resetsAt(), b.resetsAt()).abs().compareTo(RESET_TOLERANCE) > 0;
    }

    /**
     * Non-negative least squares, Lawson–Hanson active set on the column-scaled normal equations:
     * exact, where coordinate descent crawls on the strongly correlated columns of a running total.
     */
    static double[] nnls(List<Map<String, Double>> rows, List<Double> b, List<String> features) {
        int n = features.size();
        double[][] g = gram(rows, features);
        double[] c = new double[n];
        for (int r = 0; r < rows.size(); r++) {
            Map<String, Double> row = rows.get(r);
            for (int f = 0; f < n; f++) c[f] += row.getOrDefault(features.get(f), 0.0) * b.get(r);
        }
        double[] scale = new double[n];
        for (int i = 0; i < n; i++) scale[i] = g[i][i] > 0 ? Math.sqrt(g[i][i]) : 0;
        for (int i = 0; i < n; i++) {
            c[i] = scale[i] > 0 ? c[i] / scale[i] : 0;
            for (int j = 0; j < n; j++) g[i][j] = scale[i] > 0 && scale[j] > 0 ? g[i][j] / (scale[i] * scale[j]) : 0;
        }
        double[] w = new double[n];
        boolean[] passive = new boolean[n];
        boolean[] blocked = new boolean[n]; // a column whose passive solve was singular is not tried again
        double tolerance = 1e-10 * (1 + Arrays.stream(c).map(Math::abs).max().orElse(0));
        for (int outer = 0; outer < 3 * n + 10; outer++) {
            int best = -1;
            double steepest = tolerance;
            for (int j = 0; j < n; j++) {
                if (passive[j] || blocked[j] || scale[j] == 0) continue;
                double gradient = c[j];
                for (int k = 0; k < n; k++) gradient -= g[j][k] * w[k];
                if (gradient > steepest) { steepest = gradient; best = j; }
            }
            if (best < 0) break;
            passive[best] = true;
            for (int inner = 0; inner < 3 * n + 10; inner++) {
                double[] z = solvePassive(g, c, passive);
                if (z == null) { passive[best] = false; blocked[best] = true; break; }
                boolean feasible = true;
                for (int j = 0; j < n; j++) if (passive[j] && z[j] <= 0) { feasible = false; break; }
                if (feasible) { w = z; break; }
                double alpha = Double.POSITIVE_INFINITY;
                for (int j = 0; j < n; j++) {
                    if (passive[j] && z[j] <= 0) alpha = Math.min(alpha, w[j] / (w[j] - z[j]));
                }
                for (int j = 0; j < n; j++) w[j] += alpha * (z[j] - w[j]);
                for (int j = 0; j < n; j++) {
                    if (passive[j] && w[j] <= 1e-15) { passive[j] = false; w[j] = 0; }
                }
            }
        }
        double[] out = new double[n];
        for (int i = 0; i < n; i++) out[i] = scale[i] > 0 ? Math.max(0, w[i]) / scale[i] : 0;
        return out;
    }

    /** The unconstrained least-squares solution on the passive columns, zero elsewhere; null when singular. */
    private static double[] solvePassive(double[][] g, double[] c, boolean[] passive) {
        int n = c.length;
        List<Integer> index = new ArrayList<>();
        for (int j = 0; j < n; j++) if (passive[j]) index.add(j);
        int m = index.size();
        double[][] a = new double[m][m + 1];
        for (int i = 0; i < m; i++) {
            for (int j = 0; j < m; j++) a[i][j] = g[index.get(i)][index.get(j)];
            a[i][i] += 1e-12;
            a[i][m] = c[index.get(i)];
        }
        for (int col = 0; col < m; col++) {
            int pivot = col;
            for (int r = col + 1; r < m; r++) if (Math.abs(a[r][col]) > Math.abs(a[pivot][col])) pivot = r;
            if (Math.abs(a[pivot][col]) < 1e-14) return null;
            double[] swap = a[col]; a[col] = a[pivot]; a[pivot] = swap;
            for (int r = col + 1; r < m; r++) {
                double factor = a[r][col] / a[col][col];
                if (factor == 0) continue;
                for (int k = col; k <= m; k++) a[r][k] -= factor * a[col][k];
            }
        }
        double[] solution = new double[m];
        for (int i = m - 1; i >= 0; i--) {
            double sum = a[i][m];
            for (int k = i + 1; k < m; k++) sum -= a[i][k] * solution[k];
            solution[i] = sum / a[i][i];
        }
        double[] z = new double[n];
        for (int i = 0; i < m; i++) z[index.get(i)] = solution[i];
        return z;
    }

    private static Double r2(List<Map<String, Double>> rows, List<Double> b, List<String> features, double[] w) {
        if (rows.isEmpty()) return null;
        double mean = b.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double total = 0, residual = 0;
        for (int r = 0; r < rows.size(); r++) {
            double predicted = 0;
            for (int f = 0; f < features.size(); f++) predicted += w[f] * rows.get(r).getOrDefault(features.get(f), 0.0);
            residual += Math.pow(b.get(r) - predicted, 2);
            total += Math.pow(b.get(r) - mean, 2);
        }
        return total <= 0 ? null : 1 - residual / total;
    }

    /**
     * A request's features: learned, one per token type it used (millions of tokens, named
     * {@code model · cache read}); otherwise one for its model, in API-priced dollars or, unpriced, tokens.
     */
    static List<Feature> features(Entry entry, boolean learned) {
        if (!learned) return List.of(new Feature(feature(entry), units(entry), entry.total()));
        String model = entry.model() == null || entry.model().isBlank() ? "unknown model" : entry.model();
        long[] tokens = {entry.input(), entry.output(), entry.cacheRead(), entry.cacheWrite()};
        List<Feature> out = new ArrayList<>(4);
        for (int t = 0; t < tokens.length; t++) {
            if (tokens[t] > 0) out.add(new Feature(model + " · " + TOKEN_TYPES[t], tokens[t] / 1_000_000.0, tokens[t]));
        }
        return out;
    }

    /** The model a request's usage is fitted under; an unpriced model counts tokens, a priced one dollars. */
    static String feature(Entry entry) {
        String model = entry.model() == null || entry.model().isBlank() ? "unknown model" : entry.model();
        return entry.costUsd() != null ? model : model + " (tokens)";
    }

    static double units(Entry entry) {
        Double cost = entry.costUsd();
        return cost != null ? cost : entry.total() / 1_000_000.0;
    }

    static String account(Entry entry) {
        return entry.detail() == null ? null : entry.detail().account();
    }
}

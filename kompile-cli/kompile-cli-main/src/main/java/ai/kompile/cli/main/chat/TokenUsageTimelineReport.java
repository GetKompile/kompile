package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.usage.UsageCostSummary;
import ai.kompile.utils.FormatUtils;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Renders a project's journaled token usage as a bucketed timeline plus a per-model breakdown. Model-free. */
final class TokenUsageTimelineReport {
    private static final int BAR_WIDTH = 24;
    private static final int MODEL_WIDTH = 40;
    private static final DateTimeFormatter HEADER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT);

    private TokenUsageTimelineReport() { }

    private enum Bucket {
        HOUR("hour", DateTimeFormatter.ofPattern("MM-dd HH:00", Locale.ROOT)),
        DAY("day", DateTimeFormatter.ofPattern("yyyy-MM-dd EEE", Locale.ROOT)),
        WEEK("week", DateTimeFormatter.ofPattern("'wk of' yyyy-MM-dd", Locale.ROOT)),
        MONTH("month", DateTimeFormatter.ofPattern("yyyy-MM", Locale.ROOT));

        final String label;
        final DateTimeFormatter format;
        Bucket(String label, DateTimeFormatter format) { this.label = label; this.format = format; }

        /** Coarsest-needed granularity that keeps the timeline at or under ~60 rows. */
        static Bucket forSpan(Duration span) {
            if (span.compareTo(Duration.ofDays(2)) <= 0) return HOUR;
            if (span.compareTo(Duration.ofDays(60)) <= 0) return DAY;
            if (span.compareTo(Duration.ofDays(420)) <= 0) return WEEK;
            return MONTH;
        }

        ZonedDateTime start(ZonedDateTime at) {
            return switch (this) {
                case HOUR -> at.truncatedTo(ChronoUnit.HOURS);
                case DAY -> at.truncatedTo(ChronoUnit.DAYS);
                case WEEK -> at.truncatedTo(ChronoUnit.DAYS).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                case MONTH -> at.truncatedTo(ChronoUnit.DAYS).withDayOfMonth(1);
            };
        }

        ZonedDateTime next(ZonedDateTime start) {
            return switch (this) {
                case HOUR -> start.plusHours(1);
                case DAY -> start.plusDays(1);
                case WEEK -> start.plusWeeks(1);
                case MONTH -> start.plusMonths(1);
            };
        }
    }

    private static final class Totals {
        long requests, input, output, cacheRead, cacheWrite;
        /** Requests the price table prices; the rest are unpriced and never counted as $0. */
        long priced;
        double usd;
        /** Top-level chats; a subagent's own session is counted as a run, not a chat. */
        final Set<String> sessions = new HashSet<>();
        final Set<String> subagentRuns = new HashSet<>();
        void add(TokenUsageJournal.Entry entry) {
            requests++;
            input += entry.input();
            output += entry.output();
            cacheRead += entry.cacheRead();
            cacheWrite += entry.cacheWrite();
            Double cost = entry.costUsd();
            if (cost != null) {
                priced++;
                usd += cost;
            }
            (entry.subagent() ? subagentRuns : sessions).add(entry.sessionId());
        }
        long total() { return input + output + cacheRead + cacheWrite; }
        long unpriced() { return requests - priced; }
        /** The dollars these requests cost, short enough for a table cell; a trailing * marks a partly unpriced total. */
        String costCell() {
            if (requests == 0) return "-";
            if (priced == 0) return "unpriced";
            return UsageCostSummary.usd(usd) + (unpriced() > 0 ? "*" : "");
        }
        String scope() {
            return sessions.size() + " chats" + (subagentRuns.isEmpty() ? "" : " and " + subagentRuns.size() + " subagent runs");
        }
    }

    /** One subagent run's journaled usage and runtime. */
    private static final class SubagentRun {
        final String sessionId;
        String agent, model, parent;
        long activeMs;
        Instant first, last;
        final Totals totals = new Totals();
        SubagentRun(String sessionId) { this.sessionId = sessionId; }
        void add(TokenUsageJournal.Entry entry) {
            totals.add(entry);
            activeMs += entry.activeMs();
            if (entry.agent() != null) agent = entry.agent();
            if (entry.model() != null && !entry.model().isBlank()) model = entry.model();
            parent = entry.parentSessionId();
            if (first == null || entry.at().isBefore(first)) first = entry.at();
            if (last == null || entry.at().isAfter(last)) last = entry.at();
        }
    }

    private static final int SUBAGENT_ROWS = 15;

    /**
     * Per-subagent tokens and runtime, largest first. MODEL TIME is time inside the run's model
     * turns (tool execution and waiting excluded); SPAN is first to last journaled request.
     */
    static void appendSubagents(StringBuilder text, List<TokenUsageJournal.Entry> entries, long grandTotal) {
        Map<String, SubagentRun> runs = new LinkedHashMap<>();
        for (TokenUsageJournal.Entry entry : entries) {
            if (entry.subagent()) runs.computeIfAbsent(entry.sessionId(), SubagentRun::new).add(entry);
        }
        if (runs.isEmpty()) return;
        List<SubagentRun> rows = new ArrayList<>(runs.values());
        rows.sort((a, b) -> Long.compare(b.totals.total(), a.totals.total()));
        long tokens = rows.stream().mapToLong(run -> run.totals.total()).sum();
        long modelTime = rows.stream().mapToLong(run -> run.activeMs).sum();
        text.append(String.format(Locale.ROOT, "\nSubagents · %d runs · %s tokens (%.1f%% of total) · model time %s\n",
                rows.size(), compact(tokens), 100.0 * tokens / Math.max(1, grandTotal), duration(modelTime)));
        String format = "  %-26s %-14s %-22s %5s %8s %8s %8s %8s %8s %10s %10s %9s  %s\n";
        text.append(String.format(Locale.ROOT, format, "RUN", "AGENT", "MODEL", "REQ", "INPUT", "OUTPUT",
                "CACHE R", "CACHE W", "TOTAL", "MODEL TIME", "SPAN", "COST", "PARENT"));
        for (SubagentRun run : rows.subList(0, Math.min(SUBAGENT_ROWS, rows.size()))) {
            Totals t = run.totals;
            text.append(String.format(Locale.ROOT, format, clip(run.sessionId, 26), clip(orDash(run.agent), 14),
                    clip(orDash(run.model), 22), t.requests, compact(t.input), compact(t.output), compact(t.cacheRead),
                    compact(t.cacheWrite), compact(t.total()), run.activeMs > 0 ? duration(run.activeMs) : "-",
                    duration(Duration.between(run.first, run.last).toMillis()), t.costCell(), clip(orDash(run.parent), 40)));
        }
        if (rows.size() > SUBAGENT_ROWS) {
            text.append("  +").append(rows.size() - SUBAGENT_ROWS).append(" smaller subagent runs not listed\n");
        }
    }

    private static String orDash(String value) { return value == null || value.isBlank() ? "-" : value; }

    private static String duration(long millis) { return FormatUtils.formatDuration(Math.max(0, millis)); }

    static String render(TokenUsageJournal.Scan scan, String projectDirectory, Instant from, Instant to, ZoneId zone) {
        Bucket bucket = Bucket.forSpan(Duration.between(from, to));
        Map<ZonedDateTime, Totals> timeline = new LinkedHashMap<>();
        for (ZonedDateTime at = bucket.start(from.atZone(zone)); at.toInstant().isBefore(to); at = bucket.next(at)) {
            timeline.put(at, new Totals());
        }
        Map<String, Totals> byModel = new LinkedHashMap<>();
        Map<String, String> providers = new LinkedHashMap<>();
        Totals all = new Totals();
        for (TokenUsageJournal.Entry entry : scan.entries()) {
            Totals slot = timeline.get(bucket.start(entry.at().atZone(zone)));
            if (slot != null) slot.add(entry);
            String model = modelLabel(entry);
            byModel.computeIfAbsent(model, ignored -> new Totals()).add(entry);
            if (entry.provider() != null) providers.putIfAbsent(model, entry.provider());
            all.add(entry);
        }

        StringBuilder text = new StringBuilder("Token usage · project ").append(projectDirectory)
                .append(" · ").append(HEADER.format(from.atZone(zone))).append(" → ").append(HEADER.format(to.atZone(zone)))
                .append(" (").append(zone.getId()).append(") · by ").append(bucket.label).append('\n');
        text.append("Coverage: ").append(all.requests).append(" requests across ").append(all.scope())
                .append(" (").append(scan.sessionFiles()).append(" session journals scanned). Provider-reported")
                .append(" usage journaled per request; chats from before journaling and judge/supervisor calls are not counted.\n");
        if (scan.unreadableFiles() > 0) text.append("! ").append(scan.unreadableFiles()).append(" session journals could not be read\n");
        if (scan.malformedLines() > 0) text.append("! ").append(scan.malformedLines()).append(" malformed journal lines skipped\n");
        if (all.requests == 0) {
            text.append("No token usage recorded for this project in this window.\n");
            return text.append(usage()).toString();
        }

        text.append(costLine(UsageCostSummary.of(scan.entries())));
        long peak = timeline.values().stream().mapToLong(Totals::total).max().orElse(0);
        text.append("\nTimeline (total = input + output + cache read + cache write)\n");
        for (Map.Entry<ZonedDateTime, Totals> row : timeline.entrySet()) {
            Totals totals = row.getValue();
            int width = peak == 0 || totals.total() == 0 ? 0
                    : (int) Math.max(1, Math.round((double) totals.total() * BAR_WIDTH / peak));
            text.append(String.format(Locale.ROOT, "  %-16s %-" + BAR_WIDTH + "s %8s",
                    bucket.format.format(row.getKey()), width == 0 ? "·" : "█".repeat(width), compact(totals.total())));
            if (totals.requests > 0) {
                text.append("  in ").append(compact(totals.input)).append(" · out ").append(compact(totals.output))
                        .append(" · cache ").append(compact(totals.cacheRead + totals.cacheWrite))
                        .append(" · ").append(totals.requests).append(" req · ").append(totals.costCell());
            }
            text.append('\n');
        }

        List<Map.Entry<String, Totals>> models = new ArrayList<>(byModel.entrySet());
        models.sort((a, b) -> Long.compare(b.getValue().total(), a.getValue().total()));
        int modelWidth = Math.min(MODEL_WIDTH, Math.max(5, models.stream().mapToInt(e -> e.getKey().length()).max().orElse(5)));
        String format = "  %-" + modelWidth + "s %-12s %6s %5s %9s %9s %9s %9s %9s %10s %6s\n";
        text.append("\nPer model (all chats in this project)\n");
        text.append(String.format(Locale.ROOT, format, "MODEL", "PROVIDER", "REQ", "CHATS",
                "INPUT", "OUTPUT", "CACHE R", "CACHE W", "TOTAL", "COST", "SHARE"));
        for (Map.Entry<String, Totals> row : models) {
            Totals totals = row.getValue();
            text.append(String.format(Locale.ROOT, format, clip(row.getKey(), modelWidth),
                    clip(providers.getOrDefault(row.getKey(), "-"), 12), totals.requests, totals.sessions.size(),
                    compact(totals.input), compact(totals.output), compact(totals.cacheRead), compact(totals.cacheWrite),
                    compact(totals.total()), totals.costCell(),
                    String.format(Locale.ROOT, "%.1f%%", 100.0 * totals.total() / Math.max(1, all.total()))));
        }
        text.append(String.format(Locale.ROOT, format, "TOTAL", "", all.requests, all.sessions.size(),
                compact(all.input), compact(all.output), compact(all.cacheRead), compact(all.cacheWrite),
                compact(all.total()), all.costCell(), "100%"));
        if (all.unpriced() > 0) {
            text.append("  * ").append(all.unpriced()).append(" unpriced request(s) excluded from $; * marks a partly unpriced row\n");
        }
        appendSubagents(text, scan.entries(), all.total());
        return text.append(usage()).toString();
    }

    /** A chat's own entries plus those of the subagents it launched; the whole scan when unfiltered. */
    static TokenUsageJournal.Scan forSession(TokenUsageJournal.Scan scan, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return scan;
        List<TokenUsageJournal.Entry> kept = scan.entries().stream()
                .filter(e -> sessionId.equals(e.sessionId()) || sessionId.equals(e.parentSessionId())).toList();
        return new TokenUsageJournal.Scan(kept, scan.sessionFiles(), scan.unreadableFiles(), scan.malformedLines());
    }

    /** The billed-equivalent total a chat's subagents charged against its session limit. */
    static String subagentSessionTotal(String sessionId, double billed, long limit) {
        String spent = compact(Math.round(billed));
        return "  Subagent session total (" + clip(sessionId, 60) + "): " + spent
                + (limit > 0
                ? String.format(Locale.ROOT, " of %s billed-equivalent tokens (%.1f%%)", compact(limit), 100.0 * billed / limit)
                : " billed-equivalent tokens (no session limit)") + "\n";
    }

    /** Project-wide grand total for a window, its split, and each model's share; heads /dashboard-tokens. */
    static String projectTotals(TokenUsageJournal.Scan scan, String projectDirectory, Instant from, Instant to, ZoneId zone) {
        return projectTotals(scan, projectDirectory, from, to, zone, null);
    }

    /** As above; with {@code sessionId}, only that chat and the subagents it launched. */
    static String projectTotals(TokenUsageJournal.Scan unfiltered, String projectDirectory, Instant from, Instant to,
                                ZoneId zone, String sessionId) {
        boolean scoped = sessionId != null && !sessionId.isBlank();
        TokenUsageJournal.Scan scan = forSession(unfiltered, sessionId);
        Totals all = new Totals();
        Map<String, Totals> byModel = new LinkedHashMap<>();
        for (TokenUsageJournal.Entry entry : scan.entries()) {
            all.add(entry);
            byModel.computeIfAbsent(modelLabel(entry), ignored -> new Totals()).add(entry);
        }
        StringBuilder text = new StringBuilder("Project token usage · ").append(clip(projectDirectory, 240))
                .append(" · ").append(HEADER.format(from.atZone(zone))).append(" → ").append(HEADER.format(to.atZone(zone)))
                .append(" (").append(zone.getId()).append(")")
                .append(scoped ? " · session " + clip(sessionId, 60) + " and its subagents" : "").append('\n');
        if (scan.unreadableFiles() > 0) text.append("  ! ").append(scan.unreadableFiles()).append(" session journals could not be read\n");
        if (scan.malformedLines() > 0) text.append("  ! ").append(scan.malformedLines()).append(" malformed journal lines skipped\n");
        if (all.requests == 0) {
            text.append(scoped ? "  No token usage recorded for this session in this window.\n"
                    : "  No token usage recorded for this project in this window.\n");
        } else {
            text.append(String.format(Locale.ROOT, "  Total %,d tokens (%s) · in %s · out %s · cache read %s · cache write %s",
                    all.total(), compact(all.total()), compact(all.input), compact(all.output),
                    compact(all.cacheRead), compact(all.cacheWrite)))
                    .append(" · ").append(all.requests).append(" requests across ").append(all.scope()).append('\n');
            text.append(costLine(UsageCostSummary.of(scan.entries())));
            List<Map.Entry<String, Totals>> models = new ArrayList<>(byModel.entrySet());
            models.sort((a, b) -> Long.compare(b.getValue().total(), a.getValue().total()));
            List<String> shares = new ArrayList<>();
            for (Map.Entry<String, Totals> row : models) {
                shares.add(clip(row.getKey(), MODEL_WIDTH) + " " + compact(row.getValue().total()) + " " + row.getValue().costCell()
                        + String.format(Locale.ROOT, " (%.1f%%)", 100.0 * row.getValue().total() / Math.max(1, all.total())));
            }
            text.append("  By model: ").append(String.join(" · ", shares)).append('\n');
            appendSubagents(text, scan.entries(), all.total());
        }
        return text.append(scoped
                ? "  This chat and the subagents it launched; whole project: /dashboard-tokens without session:\n"
                : "  All chats in this project; per-model table and timeline: /dashboard-timeline tokens\n").toString();
    }

    /** The window's dollars by component; unpriced requests are named as excluded, never counted as $0. */
    private static String costLine(UsageCostSummary costs) {
        if (costs.requests() == 0) return "";
        if (costs.priced() == 0) {
            return "  Cost unpriced: no request matched a price rule (" + costs.requests() + " excluded from $, never $0)\n";
        }
        return "  Cost " + UsageCostSummary.usd(costs.totalUsd()) + " · " + costs.componentsLine()
                + (costs.unpriced() > 0 ? " · " + costs.unpriced() + " unpriced, excluded" : "") + "\n";
    }

    static String usage() {
        return "Filters: /dashboard-timeline tokens [from:ISO to:ISO | last N hours|days|weeks] (default: last 7 days)";
    }

    private static String modelLabel(TokenUsageJournal.Entry entry) {
        if (entry.model() != null && !entry.model().isBlank()) return entry.model().strip();
        return entry.agent() != null && !entry.agent().isBlank()
                ? entry.agent().strip() + " (model not reported)" : "(model not reported)";
    }

    private static String compact(long value) { return FormatUtils.formatCompactNumber(value); }

    private static String clip(String value, int max) {
        String plain = value.replaceAll("[\\p{Cntrl}]", " ");
        return plain.length() <= max ? plain : plain.substring(0, Math.max(0, max - 1)) + "…";
    }
}

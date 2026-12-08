/*
 *   Copyright 2025 Kompile Inc.
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import ai.kompile.cli.main.chat.TokenUsageJournal.Scan;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import ai.kompile.utils.FormatUtils;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import picocli.CommandLine;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code kompile usage cost}: what the journaled model requests cost over a window, split by
 * component, with the startup overhead each session pays before its first answer. An unpriced
 * request is counted as unpriced, never as $0.
 */
@CommandLine.Command(
        name = "cost",
        description = "Token usage and dollar cost per request, by session, agent, model or day",
        mixinStandardHelpOptions = true
)
public class UsageCostCommand implements Callable<Integer> {

    /** How the rows are grouped. */
    public enum GroupBy { session, subagent, agent, model, day, turn, vendor, account, source, tool }

    private static final Pattern SINCE = Pattern.compile("([0-9]+)\\s*([mhdw])", Pattern.CASE_INSENSITIVE);
    /** A window longer than this is refused, matching the dashboards' 10-year limit. */
    private static final long MAX_WINDOW_DAYS = 3_660;
    private static final DateTimeFormatter HEADER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT);
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final String SUBAGENT_LABEL = "└ subagents";
    private static final String JUDGE_LABEL = "└ judge";
    static final String MAIN_CHAT_LABEL = "(main chat)";
    private static final Comparator<Row> BY_COST = Comparator
            .comparingDouble((Row row) -> -total(row).totalUsd())
            .thenComparingLong(row -> -total(row).totalTokens());

    @CommandLine.Option(names = "--since",
            description = "Window ending now: a count and m, h, d or w (e.g. 90m, 24h, 7d, 2w). Default 24h;"
                    + " with --session and no window, the whole session")
    private String since;

    static final String DEFAULT_SINCE = "24h";
    /** How far back a whole-session report looks for the session's first request. */
    static final Duration WHOLE_SESSION_LOOKBACK = Duration.ofDays(90);

    @CommandLine.Option(names = "--from",
            description = "Start of an exact range instead of --since: a date (2026-11-21), a local time"
                    + " (2026-11-21T14:00), an instant (…Z), today or yesterday")
    private String from;

    @CommandLine.Option(names = "--to",
            description = "End of the range (default: now). A bare date includes that whole day")
    private String to;

    @CommandLine.Option(names = "--project",
            description = "Project directory to report (default: the current directory)")
    private String project;

    @CommandLine.Option(names = "--all-projects", description = "Report every project")
    private boolean allProjects;

    @CommandLine.Option(names = "--session",
            description = "Only this chat session and the subagents it launched")
    private String sessionId;

    @CommandLine.Option(names = "--by", defaultValue = "session", split = ",",
            description = "Group rows by session, agent, model, day, turn (each user message), vendor (the provider route)"
                    + ", account (the vendor account or API key each request was charged to), source (what recorded"
                    + " it: Kompile's own chats, Claude Code telemetry, an import) or tool (preceding tool calls that"
                    + " fed each request). A second dimension after a comma splits each row: turn,tool is each"
                    + " message's usage per tool; the second may be agent, model, day, vendor, account, source or tool")
    private List<GroupBy> by;

    @CommandLine.Option(names = "--json", description = "Output as JSON")
    private boolean json;

    @CommandLine.Option(names = "--quota",
            description = "Quota windows instead of dollars: rates fitted from vendor readings, and each row's estimated share")
    private boolean quota;

    @CommandLine.Option(names = "--agent", split = ",",
            description = "Only requests from an agent whose name contains this (repeatable, case-insensitive)")
    private List<String> agent;

    @CommandLine.Option(names = "--model", split = ",",
            description = "Only requests whose model id contains this (repeatable, case-insensitive)")
    private List<String> model;

    @CommandLine.Option(names = "--vendor", split = ",",
            description = "Only requests on a provider route whose name contains this (repeatable, case-insensitive)")
    private List<String> vendor;

    @CommandLine.Option(names = "--account", split = ",",
            description = "Only requests charged to an account whose label contains this (repeatable, case-insensitive)")
    private List<String> account;

    @CommandLine.Option(names = "--subagents", description = "Only subagent requests (exclude the launching chats' own and judge)")
    private boolean subagentsOnly;

    @CommandLine.Option(names = "--main", description = "Only the launching chats' own requests (exclude subagents and judge)")
    private boolean mainOnly;

    @CommandLine.Option(names = "--judge", description = "Only judge/enforcer/direction requests (exclude main chat and subagents)")
    private boolean judgeOnly;

    /** The quota fit uses at least this much history, across every project (a quota is the account's). */
    static final Duration QUOTA_FIT_HISTORY = Duration.ofDays(14);

    /**
     * One report's selection: the window, the project (null = all), the session (null = all), the
     * grouping, the dimension each row is split by ({@code then}, null = none), and the value/role
     * filters that drill the rows down to a subset.
     */
    record Query(Instant from, Instant to, String project, String sessionId, GroupBy by, GroupBy then,
            Filters filters) {
        Query(Instant from, Instant to, String project, String sessionId, GroupBy by, GroupBy then) {
            this(from, to, project, sessionId, by, then, Filters.none());
        }

        Query(Instant from, Instant to, String project, String sessionId, GroupBy by) {
            this(from, to, project, sessionId, by, null, Filters.none());
        }

        /** The grouping as typed: {@code turn} or {@code turn,model}. */
        String grouping() {
            return then == null ? by.name() : by.name() + "," + then.name();
        }
    }

    /** A role within a chat: everything, only subagent requests, only judge requests, or only the launching chat's own. */
    enum Role { any, subagents, main, judge }

    /**
     * Value and role filters that drill a report down to a subset of requests. Each list is an OR of
     * case-insensitive substrings; different dimensions are ANDed. {@link #none()} selects everything.
     */
    record Filters(List<String> agents, List<String> models, List<String> vendors, List<String> accounts, Role role) {
        Filters {
            agents = agents == null ? List.of() : List.copyOf(agents);
            models = models == null ? List.of() : List.copyOf(models);
            vendors = vendors == null ? List.of() : List.copyOf(vendors);
            accounts = accounts == null ? List.of() : List.copyOf(accounts);
            role = role == null ? Role.any : role;
        }

        static Filters none() {
            return new Filters(List.of(), List.of(), List.of(), List.of(), Role.any);
        }

        boolean active() {
            return role != Role.any || !agents.isEmpty() || !models.isEmpty()
                    || !vendors.isEmpty() || !accounts.isEmpty();
        }

        List<Entry> apply(List<Entry> entries) {
            return active() ? entries.stream().filter(this::matches).toList() : entries;
        }

        boolean matches(Entry entry) {
            if (role == Role.subagents && !entry.subagent()) return false;
            if (role == Role.judge && !entry.judge()) return false;
            if (role == Role.main && (entry.subagent() || entry.judge())) return false;
            if (!match(agents, entry.agent())) return false;
            if (!match(models, entry.model())) return false;
            if (!match(vendors, entry.provider())) return false;
            if (!accounts.isEmpty()) {
                String label = entry.detail() == null || entry.detail().account() == null
                        ? null : UsageAccounts.label(entry.detail().account());
                return match(accounts, label);
            }
            return true;
        }

        private static boolean match(List<String> needles, String value) {
            if (needles.isEmpty()) return true;
            if (value == null) return false;
            String haystack = value.toLowerCase(Locale.ROOT);
            return needles.stream().anyMatch(needle -> haystack.contains(needle.toLowerCase(Locale.ROOT)));
        }

        /** A short human description of the active filters, for the report header. */
        String describe() {
            List<String> parts = new ArrayList<>();
            if (role != Role.any) {
                parts.add(switch (role) {
                    case subagents -> "subagents only";
                    case judge -> "judge only";
                    case main -> "main chat only";
                    default -> "";
                });
            }
            if (!agents.isEmpty()) parts.add("agent~" + String.join("|", agents));
            if (!models.isEmpty()) parts.add("model~" + String.join("|", models));
            if (!vendors.isEmpty()) parts.add("vendor~" + String.join("|", vendors));
            if (!accounts.isEmpty()) parts.add("account~" + String.join("|", accounts));
            return String.join(", ", parts);
        }
    }

    /**
     * One row. {@code direct} are the row's own requests; {@code subagents} and {@code judge} are the
     * child requests that roll up under it (session and turn groupings).
     */
    record Row(String label, String key, List<Entry> direct, List<Entry> subagents, List<Entry> judge) {
        Row(String label, String key, List<Entry> direct, List<Entry> subagents) {
            this(label, key, direct, subagents, List.of());
        }
    }

    static final String CHAT_USAGE = "Usage: /cost [24h|7d|today|yesterday] [session] [sessions] [subagent-runs] [turns] [models] [agents] [days] [vendors] [accounts] [sources] [tools]"
            + " [quota] [subagents|main|judge] [agent=<name>] [model=<id>] [vendor=<route>] [account=<label>]"
            + " [--from <date|time>] [--to <date|time>] [--by session|subagent|agent|model|day|turn|vendor|account|source|tool[,<second>]]"
            + " [--all-projects] [--project <dir>] [--json]";

    @Override
    public Integer call() {
        try {
            System.out.print(report(KompileHome.homeDirectory().toPath().resolve("conversations")));
            return 0;
        } catch (IllegalArgumentException invalid) {
            System.err.println("kompile usage cost: " + invalid.getMessage());
            return 2;
        }
    }

    /** The report for this command's options, read from {@code conversations}. */
    String report(Path conversations) {
        return report(conversations, QuotaReadingJournal.defaultPath());
    }

    String report(Path conversations, Path quotaReadings) {
        Instant now = Instant.now();
        ZoneId zone = ZoneId.systemDefault();
        // One session and no window asked for: the whole session, from its first request.
        boolean wholeSession = from == null && since == null && blankToNull(sessionId) != null;
        Instant start = from != null ? bound(from, zone, now, false)
                : now.minus(wholeSession ? WHOLE_SESSION_LOOKBACK : parseSince(since == null ? DEFAULT_SINCE : since));
        Instant end = to == null ? now.plusSeconds(1) : bound(to, zone, now, true);
        if (!start.isBefore(end)) {
            throw new IllegalArgumentException("the range is empty: " + start + " is not before " + end);
        }
        GroupBy first = by == null || by.isEmpty() ? GroupBy.session : by.get(0);
        int roleFlags = (subagentsOnly ? 1 : 0) + (mainOnly ? 1 : 0) + (judgeOnly ? 1 : 0);
        if (roleFlags > 1) {
            throw new IllegalArgumentException("--subagents, --main, and --judge cannot be combined");
        }
        Filters filters = new Filters(agent, model, vendor, account,
                subagentsOnly ? Role.subagents : judgeOnly ? Role.judge : mainOnly ? Role.main : Role.any);
        Query asked = new Query(start, end, allProjects ? null : projectDirectory(project), blankToNull(sessionId),
                first, secondDimension(by), filters);
        ClaudeAccountBackfill backfill = ClaudeAccountBackfill.defaults(conversations);
        Scan scan = attributed(journal(conversations, asked.project(), asked.from(), asked.to()), backfill);
        Instant firstRequest = wholeSession ? select(scan.entries(), asked).stream().map(Entry::at)
                .min(Comparator.naturalOrder()).orElse(null) : null;
        if (firstRequest != null) start = firstRequest.truncatedTo(ChronoUnit.MINUTES);
        Query query = firstRequest == null ? asked
                : new Query(start, end, asked.project(), asked.sessionId(), asked.by(), asked.then(), asked.filters());
        if (quota) {
            Instant fitFrom = start.isBefore(end.minus(QUOTA_FIT_HISTORY)) ? start : end.minus(QUOTA_FIT_HISTORY);
            List<QuotaReading> readings = readings(quotaReadings, fitFrom, end, to == null, select(scan.entries(), query), backfill);
            List<Entry> fitEntries = ClaudeAccountBackfill.apply(
                    journal(conversations, null, fitFrom, end).entries(), conversations);
            // One name per model in the fit and the rows alike: an alias takes the model that served it.
            ModelAliases aliases = ModelAliases.learn(ModelPriceCatalog.shared(), scan.entries(), fitEntries);
            scan = renamed(scan, aliases, backfill);
            fitEntries = aliases.apply(fitEntries);
            List<Entry> selected = select(scan.entries(), query);
            String rendered = UsageQuotaReport.render(query, fitFrom, readings, QuotaRates.fit(readings, fitEntries, fitFrom),
                    selected, backfill.tally(selected), zone, json, PlanAllowances.load());
            if (!json) {
                UsageRegressionDetector.Snapshot alarms = UsageRegressionDetector.analyze(
                        now, UsageRegressionDetector.DEFAULT_WINDOW, readings, fitEntries);
                if (to == null) {
                    try { UsageRegressionCache.write(UsageRegressionCache.defaultPath(), alarms); }
                    catch (IOException ignored) { }
                }
                if (alarms.hasAlarms()) {
                    StringBuilder withAlarms = new StringBuilder(rendered.stripTrailing()).append("\n\n");
                    for (UsageRegressionDetector.Alarm alarm : alarms.alarms()) {
                        withAlarms.append(UsageRegressionDetector.formatWarningLine(alarm)).append('\n');
                    }
                    return withAlarms.toString();
                }
            }
            return rendered;
        }
        // The conversation leads, grouped account → model: each model's real plan-quota share (subs)
        // and/or its per-token dollars (API keys), auto by what it was charged to, subagents included.
        // The by-session dollar table — API list-price estimates, not what a plan charges — falls below.
        // JSON keeps its single shape; ask `quota` for the quota JSON.
        // Dollars only for requests charged per token: an account the readings show a quota window
        // for is a plan, whose usage is its quota share, never an API list-price figure.
        Instant fitFrom = start.isBefore(end.minus(QUOTA_FIT_HISTORY)) ? start : end.minus(QUOTA_FIT_HISTORY);
        List<QuotaReading> readings = readings(quotaReadings, fitFrom, end, to == null, select(scan.entries(), query), backfill);
        if (json) {
            return render(query, ModelAliases.learn(ModelPriceCatalog.shared(), scan.entries()).apply(scan),
                    billing(readings), zone, true);
        }
        List<Entry> fitEntries = readings.isEmpty() ? List.of() : ClaudeAccountBackfill.apply(
                journal(conversations, null, fitFrom, end).entries(), conversations);
        ModelAliases aliases = ModelAliases.learn(ModelPriceCatalog.shared(), scan.entries(), fitEntries);
        scan = renamed(scan, aliases, backfill);
        fitEntries = aliases.apply(fitEntries);
        List<QuotaRates.Fit> fits = readings.isEmpty() ? List.of() : QuotaRates.fit(readings, fitEntries, fitFrom);
        PlanAllowances allowances = PlanAllowances.load();
        String base = render(query, scan, billing(readings), TableQuota.of(fits, readings, allowances), zone, false);
        List<Entry> selected = select(scan.entries(), query);
        // The same scope over the fit's history, for each window's share since it began.
        List<Entry> history = select(fitEntries.stream()
                .filter(entry -> TokenUsageJournal.inProject(entry, query.project())).toList(), query);
        String breakdown = UsageQuotaReport.conversationBreakdown(selected, readings, fits, zone,
                backfill.tally(selected), query.from(), query.to(), history, fitFrom, allowances);
        return breakdown.isEmpty() ? base : breakdown + "\n" + base;
    }

    /**
     * The scan with the Claude account of older entries recovered ({@link ClaudeAccountBackfill});
     * {@code backfill} then tallies, for any selection of the returned entries, why some still have
     * none and how many were inferred.
     */
    /**
     * The journal's entries in {@code [from, to)} for {@code project} (every project when null), with
     * OpenCode's own record laid over them ({@link OpenCodeSessionUsage}): the model OpenCode ran for a
     * request it matches, and its own sessions' requests.
     */
    static Scan journal(Path conversations, String project, Instant from, Instant to) {
        Scan scan = TokenUsageJournal.read(conversations, project, from, to);
        List<Entry> entries = OpenCodeSessionUsage.apply(scan.entries(), project, from, to);
        return entries == scan.entries() ? scan
                : new Scan(entries, scan.sessionFiles(), scan.unreadableFiles(), scan.malformedLines());
    }

    private static Scan attributed(Scan scan, ClaudeAccountBackfill backfill) {
        List<Entry> entries = backfill.attribute(scan.entries());
        return entries == scan.entries() ? scan
                : new Scan(entries, scan.sessionFiles(), scan.unreadableFiles(), scan.malformedLines());
    }

    /**
     * The quota readings in {@code [from, to)}, after one is taken of each plan key {@code shown}
     * that has none ({@link PlanKeyReadings}): a key used before readings began gets its window.
     * A range that ends now ({@code openEnded}) takes in a reading the lookup just returned, which
     * lands after the end the report fixed when it started.
     */
    private static List<QuotaReading> readings(Path file, Instant from, Instant to, boolean openEnded, List<Entry> shown,
                                               ClaudeAccountBackfill backfill) {
        return readings(file, from, to, openEnded, shown, backfill, config -> QuotaSampler.readNow(config, file));
    }

    static List<QuotaReading> readings(Path file, Instant from, Instant to, boolean openEnded, List<Entry> shown,
                                       ClaudeAccountBackfill backfill, Function<ChatConfig, QuotaReading> reader) {
        List<QuotaReading> readings = QuotaReadingJournal.read(file, from, to);
        int taken = PlanKeyReadings.readUnread(shown, readings, backfill.pins(), reader, Instant.now());
        if (taken == 0) return readings;
        Instant until = openEnded ? Instant.now().plusSeconds(1) : to;
        return QuotaReadingJournal.read(file, from, until.isAfter(to) ? until : to);
    }

    /** The scan with one name per model ({@link ModelAliases}); {@code backfill}'s tally follows the renamed entries. */
    private static Scan renamed(Scan scan, ModelAliases aliases, ClaudeAccountBackfill backfill) {
        Scan out = aliases.apply(scan);
        backfill.carry(scan.entries(), out.entries());
        return out;
    }

    /** The entries this query reports: scoped to its session, then narrowed by its filters. */
    static List<Entry> select(List<Entry> entries, Query query) {
        return query.filters().apply(scoped(entries, query.sessionId()));
    }

    /**
     * {@code /cost} in chat: the same report as {@code kompile usage cost}, for {@code workingDirectory}
     * unless {@code --project}/{@code --all-projects} says otherwise. Takes the command's flags, plus a
     * bare window ({@code 7d}) for {@code --since} and {@code session} for this chat and its subagents.
     */
    public static String chatReport(String arguments, Path workingDirectory, String currentSessionId) {
        return chatReport(arguments, workingDirectory, currentSessionId, defaultConversations());
    }

    /**
     * Concise current-window quota breakdown appended to {@code /usage} when the route reports a
     * quota reading: shows how much of each current window was spent by this session (main vs
     * subagents), this project, and its top models. Empty when there are no matching requests.
     */
    public static String usageQuotaBreakdown(QuotaReading reading, Path workingDirectory, String currentSessionId) {
        return usageQuotaBreakdown(reading, workingDirectory, currentSessionId,
                defaultConversations(), QuotaReadingJournal.defaultPath());
    }

    static String usageQuotaBreakdown(QuotaReading reading, Path workingDirectory, String currentSessionId,
                                      Path conversations, Path quotaReadings) {
        if (reading == null || reading.account() == null || reading.windows().isEmpty() || conversations == null) {
            return "";
        }
        String account = reading.account();
        Instant now = Instant.now();
        Instant fitFrom = now.minus(QUOTA_FIT_HISTORY);
        List<QuotaReading> readings = new ArrayList<>(QuotaReadingJournal.read(quotaReadings, fitFrom, now.plusSeconds(1)));
        if (readings.stream().noneMatch(r -> account.equals(r.account()) && r.at().equals(reading.at()))) {
            readings.add(reading);
            readings.sort(Comparator.comparing(QuotaReading::at));
        }
        List<Entry> fitEntries = ClaudeAccountBackfill.apply(
                journal(conversations, null, fitFrom, now.plusSeconds(1)).entries(), conversations);
        ModelAliases aliases = ModelAliases.learn(ModelPriceCatalog.shared(), fitEntries);
        fitEntries = aliases.apply(fitEntries);
        String project = workingDirectory == null ? null : projectDirectory(workingDirectory.toString());
        List<Entry> projectEntries = fitEntries.stream()
                .filter(e -> account.equals(QuotaRates.account(e))
                        && (project == null || TokenUsageJournal.inProject(e, project)))
                .toList();
        if (projectEntries.isEmpty()) return "";

        List<QuotaRates.Fit> fits = QuotaRates.fit(readings, fitEntries, fitFrom).stream()
                .filter(f -> account.equals(f.account()) && f.enough())
                .toList();
        PlanAllowances allowances = PlanAllowances.load();
        record WindowEvaluator(String label, java.util.function.Function<List<Entry>, Double> share,
                               java.util.function.Predicate<Entry> inWindow) { }
        List<WindowEvaluator> evaluators = new ArrayList<>();
        for (QuotaReading.Window w : reading.windows()) {
            if (QuotaRates.windowPool(reading.vendor(), w.id()) == null) continue;
            UsageQuotaReport.Split split = UsageQuotaReport.Split.of(w, projectEntries, reading.at());
            QuotaRates.Fit fit = fits.stream().filter(f -> f.window().equals(w.id())).findFirst().orElse(null);
            if (fit != null) {
                evaluators.add(new WindowEvaluator(UsageQuotaReport.columnWindow(w.id()),
                        list -> {
                            double sum = 0;
                            for (Entry e : list) if (split.current(e)) sum += fit.percentOf(e);
                            return sum;
                        }, split::current));
            } else if (allowances.covers(account)) {
                boolean anyPriced = projectEntries.stream().anyMatch(
                        e -> split.current(e) && !Double.isNaN(allowances.percent(account, reading.plan(), w.id(), e)));
                if (anyPriced) {
                    evaluators.add(new WindowEvaluator(UsageQuotaReport.columnWindow(w.id()) + "†",
                            list -> {
                                double sum = 0;
                                for (Entry e : list) {
                                    if (!split.current(e)) continue;
                                    double p = allowances.percent(account, reading.plan(), w.id(), e);
                                    if (!Double.isNaN(p)) sum += p;
                                }
                                return sum;
                            }, split::current));
                }
            }
        }
        StringBuilder out = new StringBuilder();
        out.append("Estimated current-window share (").append(UsageAccounts.label(account)).append("):\n");
        if (evaluators.isEmpty()) {
            out.append("  Not measured yet — run /cost quota for rate status.\n");
            return out.toString().stripTrailing();
        }
        List<Entry> sessionEntries = blankToNull(currentSessionId) == null ? List.of()
                : scoped(projectEntries, currentSessionId);
        java.util.function.Function<List<Entry>, String> formatScope = list -> {
            List<Entry> main = list.stream().filter(e -> !e.subagent()).toList();
            List<Entry> subs = list.stream().filter(Entry::subagent).toList();
            StringBuilder line = new StringBuilder();
            for (WindowEvaluator ev : evaluators) {
                double total = ev.share().apply(list);
                if (total <= 0) continue;
                if (line.length() > 0) line.append(" · ");
                line.append(ev.label()).append(' ').append(String.format(Locale.ROOT, "%.2f%%", total));
                double subShare = ev.share().apply(subs);
                if (subShare > 0) {
                    double mainShare = ev.share().apply(main);
                    long runs = subs.stream().filter(ev.inWindow()).map(Entry::sessionId).distinct().count();
                    String runLabel = runs + (runs == 1 ? " run" : " runs");
                    if (mainShare > 0) {
                        line.append(String.format(Locale.ROOT, " (main %.2f%% · subagents %.2f%%, %s)",
                                mainShare, subShare, runLabel));
                    } else {
                        line.append(" (subagents, ").append(runLabel).append(')');
                    }
                }
            }
            return line.toString();
        };
        if (!sessionEntries.isEmpty()) {
            String sLine = formatScope.apply(sessionEntries);
            if (!sLine.isEmpty()) out.append("  This session   ").append(sLine).append('\n');
        }
        String pLine = formatScope.apply(projectEntries);
        if (!pLine.isEmpty()) out.append("  This project   ").append(pLine).append('\n');

        Map<String, List<Entry>> byModel = new LinkedHashMap<>();
        for (Entry e : projectEntries) {
            byModel.computeIfAbsent(blankTo(e.model(), "(unknown model)"), k -> new ArrayList<>()).add(e);
        }
        List<String> modelLines = new ArrayList<>();
        byModel.entrySet().stream()
                .sorted(Comparator.comparingDouble((Map.Entry<String, List<Entry>> m) ->
                        evaluators.stream().mapToDouble(ev -> ev.share().apply(m.getValue())).sum()).reversed())
                .limit(4)
                .forEach(m -> {
                    String mShare = formatScope.apply(m.getValue());
                    if (!mShare.isEmpty()) modelLines.add(m.getKey() + ": " + mShare);
                });
        if (!modelLines.isEmpty()) {
            out.append("  By model       ").append(String.join(" | ", modelLines)).append('\n');
        }
        out.append("  Drill down: /cost session · /cost quota · /cost quota models · /cost quota --by subagent");
        UsageRegressionDetector.Snapshot alarms = UsageRegressionDetector.analyze(
                now, UsageRegressionDetector.DEFAULT_WINDOW, readings, fitEntries);
        String alarmLines = UsageAlarmsCommand.formatMatchingLines(alarms.alarms(), reading.vendor(), account);
        if (!alarmLines.isEmpty()) {
            out.append("\n\n").append(alarmLines);
        }
        return out.toString();
    }

    /**
     * Dedicated {@code /judge cost} entry point: scopes to judge/enforcer/direction requests only,
     * defaulting to the active chat session when no explicit window or {@code all} scope is passed.
     */
    public static String judgeChatReport(String arguments, Path workingDirectory, String currentSessionId) {
        return judgeChatReport(arguments, workingDirectory, currentSessionId, defaultConversations());
    }

    static String judgeChatReport(String arguments, Path workingDirectory, String currentSessionId, Path conversations) {
        String raw = arguments == null ? "" : arguments.strip();
        boolean hasExplicitScopeOrWindow = false;
        List<String> forwarded = new ArrayList<>();
        for (String tok : raw.isEmpty() ? new String[0] : raw.split("\\s+")) {
            if (tok.isEmpty()) continue;
            String w = tok.toLowerCase(Locale.ROOT);
            if ("all".equals(w)) {
                hasExplicitScopeOrWindow = true;
                continue;
            }
            if ("session".equals(w) || "today".equals(w) || "yesterday".equals(w)
                    || SINCE.matcher(tok).matches()
                    || "--since".equals(w) || "--from".equals(w) || "--to".equals(w)
                    || "--session".equals(w) || "--all-projects".equals(w)) {
                hasExplicitScopeOrWindow = true;
            }
            forwarded.add(tok);
        }
        StringBuilder cmd = new StringBuilder("judge");
        if (!hasExplicitScopeOrWindow && currentSessionId != null && !currentSessionId.isBlank()) {
            cmd.append(" session");
        }
        for (String tok : forwarded) {
            cmd.append(' ').append(tok);
        }
        return chatReport(cmd.toString(), workingDirectory, currentSessionId, conversations);
    }

    /** The default journal location ({@code ~/.kompile/conversations}). */
    public static Path defaultConversations() {
        return KompileHome.homeDirectory().toPath().resolve("conversations");
    }

    /**
     * Run pre-built picocli arguments against the journal at {@code conversations} and return the
     * report (text, or JSON when {@code --json} is among the args). This is the programmatic entry the
     * {@code cost} MCP tool uses: unlike {@link #chatReport} it takes the command's own flags directly
     * with no chat word grammar, so a caller passes each filter value as a discrete argument (an
     * account label may contain spaces). Invalid arguments come back as the usage message, never an
     * exception, so a tool call surfaces the mistake as output.
     */
    public static String reportFromArgs(List<String> args, Path workingDirectory, Path conversations) {
        UsageCostCommand command = new UsageCostCommand();
        CommandLine line = new CommandLine(command);
        try {
            line.parseArgs(args.toArray(String[]::new));
        } catch (CommandLine.ParameterException invalid) {
            return invalid.getMessage() + "\n" + CHAT_USAGE + "\n";
        }
        if (line.isUsageHelpRequested()) return CHAT_USAGE + "\n";
        if (command.project == null && workingDirectory != null) command.project = workingDirectory.toString();
        try {
            return command.report(conversations);
        } catch (IllegalArgumentException invalid) {
            return invalid.getMessage() + "\n" + CHAT_USAGE + "\n";
        }
    }

    /**
     * The dimension each row is split by, or null. Session and turn need every request of a chat to
     * place its subagents, so they only come first.
     */
    static GroupBy secondDimension(List<GroupBy> by) {
        if (by == null || by.size() < 2) return null;
        if (by.size() > 2) {
            throw new IllegalArgumentException("--by takes at most two dimensions, e.g. turn,model: " + by);
        }
        GroupBy then = by.get(1);
        if (then == GroupBy.session || then == GroupBy.turn) {
            throw new IllegalArgumentException("--by: " + then + " can only come first (turn,model), not second");
        }
        if (then == by.get(0)) throw new IllegalArgumentException("--by: the two dimensions must differ: " + by);
        return then;
    }

    static String chatReport(String arguments, Path workingDirectory, String currentSessionId, Path conversations) {
        String trimmed = arguments == null ? "" : arguments.strip();
        if (trimmed.equalsIgnoreCase("alarms") || trimmed.toLowerCase(Locale.ROOT).startsWith("alarms ")) {
            String rest = trimmed.length() <= "alarms".length() ? "" : trimmed.substring("alarms".length()).strip();
            return UsageAlarmsCommand.chatReport(rest, conversations, QuotaReadingJournal.defaultPath(),
                    UsageRegressionCache.defaultPath(), Instant.now(), ZoneId.systemDefault());
        }
        List<String> args = new ArrayList<>();
        List<String> dimensions = new ArrayList<>();
        boolean scopeToChat = false;
        for (String token : arguments == null ? new String[0] : arguments.strip().split("\\s+")) {
            if (token.isEmpty()) continue;
            String word = token.toLowerCase(Locale.ROOT);
            if (SINCE.matcher(token).matches()) {
                args.add("--since");
                args.add(token);
            } else if (word.equals("today")) {
                args.add("--from");
                args.add("today");
            } else if (word.equals("yesterday")) {
                // A day word as the end includes that whole day.
                args.addAll(List.of("--from", "yesterday", "--to", "yesterday"));
            } else if (word.equals("session")) {
                scopeToChat = true;
            } else if (word.equals("sessions")) {
                dimensions.add("session");
            } else if (word.equals("subagent-runs") || word.equals("runs")) {
                dimensions.add("subagent");
            } else if (word.equals("quota")) {
                args.add("--quota");
            } else if (word.equals("agents")) {
                dimensions.add("agent");
            } else if (word.equals("days")) {
                dimensions.add("day");
            } else if (word.equals("vendors")) {
                dimensions.add("vendor");
            } else if (word.equals("accounts")) {
                dimensions.add("account");
            } else if (word.equals("sources")) {
                dimensions.add("source");
            } else if (word.equals("tools") || word.equals("tool")) {
                dimensions.add("tool");
            } else if (word.equals("models")) {
                dimensions.add("model");
            } else if (word.equals("turns")) {
                // Each message of this chat: what "this message vs that one" asks. "turns models" splits each by model.
                dimensions.add(0, "turn");
                scopeToChat = true;
            } else if (word.equals("subagents")) {
                args.add("--subagents");
            } else if (word.equals("main")) {
                args.add("--main");
            } else if (word.equals("judge") || word.equals("judges")) {
                args.add("--judge");
            } else if (word.startsWith("agent=")) {
                args.addAll(List.of("--agent", token.substring("agent=".length())));
            } else if (word.startsWith("model=")) {
                args.addAll(List.of("--model", token.substring("model=".length())));
            } else if (word.startsWith("vendor=")) {
                args.addAll(List.of("--vendor", token.substring("vendor=".length())));
            } else if (word.startsWith("account=")) {
                args.addAll(List.of("--account", token.substring("account=".length())));
            } else {
                args.add(token);
            }
        }
        if (!dimensions.isEmpty()) args.addAll(List.of("--by", String.join(",", dimensions)));
        if (scopeToChat && !args.contains("--session")) {
            if (currentSessionId == null || currentSessionId.isBlank()) {
                return "/cost: this chat has no session id yet.\n" + CHAT_USAGE + "\n";
            }
            args.add("--session");
            args.add(currentSessionId);
        }
        return reportFromArgs(args, workingDirectory, conversations);
    }

    /** The report for one scan, every request taken as charged per token. Pure: tests drive it with a fixture scan. */
    static String render(Query query, Scan scan, ZoneId zone, boolean json) {
        return render(query, scan, UsageCostSummary.ALL_PER_TOKEN, zone, json);
    }

    /** The report for one scan; {@code billing} decides which requests have a dollar cost at all. */
    static String render(Query query, Scan scan, Function<Entry, UsageCostSummary.Billing> billing,
                         ZoneId zone, boolean json) {
        return render(query, scan, billing, null, zone, json);
    }

    /** As above; {@code quota} (null: none fitted) gives each plan row its share of the account's quota window. */
    static String render(Query query, Scan scan, Function<Entry, UsageCostSummary.Billing> billing,
                         TableQuota quota, ZoneId zone, boolean json) {
        List<Entry> entries = select(scan.entries(), query);
        return json ? toJson(query, scan, entries, billing, zone) : text(query, scan, entries, billing, quota, zone);
    }

    /**
     * A plan row's cost is quota, not dollars: its share of the account's longest fitted window
     * ({@code 7-day}), from the quota fit (or, for plan keys without a fit yet, the vendor's published
     * formula). Accounts with disjoint model pools (like Antigravity's Gemini vs Claude/GPT pools)
     * keep one longest window per pool. Shares of different windows in time add up as fractions of
     * one window's quota; the breakdown above the table splits them per window.
     */
    record TableQuota(Map<String, List<Pool>> byAccount) {
        record Pool(String account, String window, QuotaRates.Fit fit, PlanAllowances allowances, String plan) {
            double percentOf(Entry entry) {
                if (fit != null) return fit.percentOf(entry);
                if (allowances == null || !account.equals(QuotaRates.account(entry))) return 0;
                double p = allowances.percent(account, plan, window, entry);
                return Double.isNaN(p) ? 0 : p;
            }

            boolean unmeasured(Entry entry) {
                return fit != null && fit.unmeasured(entry);
            }
        }

        record PoolKey(String account, String window) { }

        static TableQuota of(List<QuotaRates.Fit> fits) {
            return of(fits, List.of(), PlanAllowances.NONE);
        }

        static TableQuota of(List<QuotaRates.Fit> fits, List<QuotaReading> readings, PlanAllowances allowances) {
            Map<String, Map<String, QuotaRates.Fit>> byAccountPool = new LinkedHashMap<>();
            for (QuotaRates.Fit fit : fits) {
                if (!fit.enough()) continue;
                String pool = QuotaRates.windowPool(fit.vendor(), fit.window());
                if (pool == null) continue;
                byAccountPool.computeIfAbsent(fit.account(), a -> new LinkedHashMap<>())
                        .merge(pool, fit, (kept, next) -> span(next).compareTo(span(kept)) > 0 ? next : kept);
            }
            Map<String, List<Pool>> out = new LinkedHashMap<>();
            byAccountPool.forEach((account, pools) -> {
                QuotaRates.Fit wide = pools.get("");
                if (wide != null) {
                    out.put(account, List.of(new Pool(account, wide.window(), wide, null, wide.plan())));
                } else {
                    List<Pool> list = new ArrayList<>();
                    pools.values().forEach(f -> list.add(new Pool(account, f.window(), f, null, f.plan())));
                    out.put(account, List.copyOf(list));
                }
            });
            if (allowances != null && readings != null && !readings.isEmpty()) {
                Map<String, QuotaReading> latest = new LinkedHashMap<>();
                for (QuotaReading reading : readings) {
                    if (reading.account() != null && !reading.windows().isEmpty()) latest.put(reading.account(), reading);
                }
                latest.forEach((account, reading) -> {
                    if (out.containsKey(account) || !allowances.covers(account)) return;
                    QuotaReading.Window longest = null;
                    for (QuotaReading.Window w : reading.windows()) {
                        if (QuotaRates.windowPool(reading.vendor(), w.id()) == null) continue;
                        if (longest == null || span(w.id()).compareTo(span(longest.id())) > 0) longest = w;
                    }
                    if (longest != null) {
                        out.put(account, List.of(new Pool(account, longest.id(), null, allowances, reading.plan())));
                    }
                });
            }
            return new TableQuota(out);
        }

        private static Duration span(QuotaRates.Fit fit) {
            return span(fit.window());
        }

        private static Duration span(String window) {
            Duration length = QuotaRates.length(window);
            return length == null ? Duration.ZERO : length;
        }

        /** Each (account, window) share taken by {@code entries}; pools with none left out. */
        Map<PoolKey, Double> shares(Collection<Entry> entries) {
            Map<PoolKey, Double> shares = new LinkedHashMap<>();
            for (Entry entry : entries) {
                List<Pool> pools = byAccount.get(QuotaRates.account(entry));
                if (pools == null) continue;
                for (Pool pool : pools) {
                    double share = pool.percentOf(entry);
                    if (share > 0) shares.merge(new PoolKey(pool.account(), pool.window()), share, Double::sum);
                }
            }
            return shares;
        }

        /** Tokens per model of the {@code entries} whose quota rate is not measured yet: their share is unknown. */
        Map<String, Long> unmeasured(Collection<Entry> entries) {
            Map<String, Long> models = new TreeMap<>();
            for (Entry entry : entries) {
                List<Pool> pools = byAccount.get(QuotaRates.account(entry));
                if (pools == null) continue;
                for (Pool pool : pools) {
                    if (pool.unmeasured(entry)) {
                        models.merge(entry.model() == null ? "(unknown model)" : entry.model(), entry.total(), Long::sum);
                        break;
                    }
                }
            }
            return models;
        }

        /**
         * {@code 17.13%} when one account/pool took share; when a row spans multiple pools, each share
         * carries a concise account or window tag so adjacent percentages stay distinguishable.
         */
        String cell(Collection<Entry> entries) {
            Map<PoolKey, Double> shares = shares(entries);
            if (shares.isEmpty()) return null;
            if (shares.size() == 1) {
                return String.format(Locale.ROOT, "%.2f%%", shares.values().iterator().next());
            }
            boolean sameAccount = shares.keySet().stream().map(PoolKey::account).distinct().count() == 1;
            StringBuilder cell = new StringBuilder();
            shares.forEach((key, share) -> {
                if (cell.length() > 0) cell.append(" + ");
                String tag = sameAccount ? UsageQuotaReport.columnWindow(key.window()) : shortAccountTag(key.account());
                cell.append(tag).append(' ').append(String.format(Locale.ROOT, "%.2f%%", share));
            });
            return cell.toString();
        }

        private static String shortAccountTag(String account) {
            String label = UsageAccounts.label(account);
            if (label == null || label.isBlank()) return "";
            String cleaned = label.replace(" key ", " ").strip();
            String[] parts = cleaned.split("\\s+");
            if (parts.length >= 2) {
                String tail = parts[parts.length - 1];
                String prefix = parts[0];
                return prefix + " " + (tail.length() > 4 ? tail.substring(0, 4) : tail);
            }
            return cleaned.length() > 12 ? cleaned.substring(0, 12) : cleaned;
        }

        /** {@code 35.41% of claude 67505738's 7-day window}, per account/pool; empty when none. */
        String describe(Collection<Entry> entries) {
            StringBuilder out = new StringBuilder();
            shares(entries).forEach((key, share) -> {
                if (out.length() > 0) out.append("; ");
                out.append(String.format(Locale.ROOT, "%.2f%% of %s's %s", share, UsageAccounts.label(key.account()),
                        key.window()));
            });
            return out.toString();
        }
    }

    /** Billing as the quota readings show it: an account with a vendor quota window is a plan. */
    static Function<Entry, UsageCostSummary.Billing> billing(List<QuotaReading> readings) {
        Set<String> plans = new HashSet<>();
        for (QuotaReading reading : readings) {
            if (reading.account() != null && !reading.windows().isEmpty()) plans.add(reading.account());
        }
        return entry -> UsageCostSummary.billing(entry, plans);
    }

    static Duration parseSince(String text) {
        Matcher matcher = SINCE.matcher(text == null ? "" : text.strip());
        if (!matcher.matches()) {
            throw new IllegalArgumentException("--since must be a count with m, h, d or w (e.g. 24h, 7d): " + text);
        }
        long count = Long.parseLong(matcher.group(1));
        if (count < 1) throw new IllegalArgumentException("--since must be positive: " + text);
        Duration window = switch (matcher.group(2).toLowerCase(Locale.ROOT)) {
            case "m" -> Duration.ofMinutes(count);
            case "h" -> Duration.ofHours(count);
            case "d" -> Duration.ofDays(count);
            default -> Duration.ofDays(7 * count);
        };
        if (window.compareTo(Duration.ofDays(MAX_WINDOW_DAYS)) > 0) {
            throw new IllegalArgumentException("--since is limited to 10 years: " + text);
        }
        return window;
    }

    /**
     * One end of an exact range, in {@code zone}: {@code today}, {@code yesterday}, {@code now}, a
     * date, a local date-time ({@code 2026-11-21T14:00}) or an instant ({@code …Z}). A bare date
     * (or day word) as the {@code end} means the end of that day, so {@code --to 2026-11-21}
     * includes the 21st.
     */
    static Instant bound(String text, ZoneId zone, Instant now, boolean end) {
        String value = text == null ? "" : text.strip();
        LocalDate today = now.atZone(zone).toLocalDate();
        LocalDate day = switch (value.toLowerCase(Locale.ROOT)) {
            case "today" -> today;
            case "yesterday" -> today.minusDays(1);
            default -> null;
        };
        if (value.equalsIgnoreCase("now")) return now;
        try {
            if (day == null && value.length() == 10) day = LocalDate.parse(value);
            if (day != null) return (end ? day.plusDays(1) : day).atStartOfDay(zone).toInstant();
            if (value.endsWith("Z") || value.matches(".*[+-][0-9]{2}:[0-9]{2}$")) {
                return OffsetDateTime.parse(value).toInstant();
            }
            return LocalDateTime.parse(value).atZone(zone).toInstant();
        } catch (DateTimeParseException invalid) {
            throw new IllegalArgumentException((end ? "--to" : "--from")
                    + " must be a date (2026-11-21), a local time (2026-11-21T14:00), an instant, today or"
                    + " yesterday: " + text);
        }
    }

    static String projectDirectory(String value) {
        Path path = value == null || value.isBlank() ? Path.of("") : Path.of(value.strip());
        return path.toAbsolutePath().normalize().toString();
    }

    /** The chat's own requests plus the subagent requests it launched; every request when unfiltered. */
    static List<Entry> scoped(List<Entry> entries, String sessionId) {
        if (sessionId == null) return entries;
        return entries.stream()
                .filter(e -> sessionId.equals(e.sessionId()) || sessionId.equals(e.parentSessionId()))
                .toList();
    }

    static List<Row> rows(List<Entry> entries, GroupBy by, ZoneId zone) {
        if (by == GroupBy.session) return sessionRows(entries);
        if (by == GroupBy.turn) return turnRows(entries, zone);
        Map<String, List<Entry>> groups = new LinkedHashMap<>();
        for (Entry entry : entries) {
            groups.computeIfAbsent(keyOf(entry, by, zone), key -> new ArrayList<>()).add(entry);
        }
        List<Row> rows = new ArrayList<>();
        groups.forEach((key, list) -> rows.add(new Row(key, key, list, List.of())));
        if (by == GroupBy.day) rows.sort(Comparator.comparing(Row::key));
        else rows.sort(BY_COST);
        return rows;
    }

    private static List<Row> sessionRows(List<Entry> entries) {
        Map<String, List<Entry>> chats = new LinkedHashMap<>();
        Map<String, List<Entry>> subagents = new LinkedHashMap<>();
        Map<String, List<Entry>> judges = new LinkedHashMap<>();
        for (Entry entry : entries) {
            if (entry.judge()) {
                String owner = entry.parentSessionId() != null && !entry.parentSessionId().isBlank()
                        ? entry.parentSessionId() : entry.sessionId();
                judges.computeIfAbsent(owner, key -> new ArrayList<>()).add(entry);
            } else if (entry.subagent()) {
                subagents.computeIfAbsent(entry.parentSessionId(), key -> new ArrayList<>()).add(entry);
            } else {
                chats.computeIfAbsent(entry.sessionId(), key -> new ArrayList<>()).add(entry);
            }
        }
        Set<String> keys = new LinkedHashSet<>(chats.keySet());
        keys.addAll(subagents.keySet());
        keys.addAll(judges.keySet());
        List<Row> rows = new ArrayList<>();
        for (String key : keys) {
            List<Entry> own = chats.getOrDefault(key, List.of());
            String label = own.isEmpty() ? key + " (chat outside window)" : key;
            rows.add(new Row(label, key, own,
                    subagents.getOrDefault(key, List.of()),
                    judges.getOrDefault(key, List.of())));
        }
        rows.sort(BY_COST);
        return rows;
    }

    /**
     * One row per user message, oldest first. A chat's request belongs to the message it was
     * journaled under; a subagent's request belongs to its chat's message that was current when
     * the request ran (so work still running after the next message counts toward that one).
     * Requests journaled before per-message tracking get one row per chat.
     */
    private static List<Row> turnRows(List<Entry> entries, ZoneId zone) {
        Map<String, List<Entry>> own = new LinkedHashMap<>();
        Map<String, Instant> startOf = new LinkedHashMap<>();
        Map<String, String> labelOf = new LinkedHashMap<>();
        Map<String, List<Instant>> turnsBySession = new LinkedHashMap<>();
        Map<String, List<Entry>> subagentsByParent = new LinkedHashMap<>();
        Map<String, List<Entry>> judgesByParent = new LinkedHashMap<>();
        Set<String> sessions = new LinkedHashSet<>();
        for (Entry entry : entries) {
            if (entry.judge()) {
                String owner = entry.parentSessionId() != null && !entry.parentSessionId().isBlank()
                        ? entry.parentSessionId() : entry.sessionId();
                judgesByParent.computeIfAbsent(owner, k -> new ArrayList<>()).add(entry);
                continue;
            }
            if (entry.subagent()) {
                subagentsByParent.computeIfAbsent(entry.parentSessionId(), k -> new ArrayList<>()).add(entry);
                continue;
            }
            sessions.add(entry.sessionId());
            Instant turnAt = entry.detail() == null ? null : entry.detail().turnAt();
            String key = turnKey(entry.sessionId(), turnAt);
            own.computeIfAbsent(key, k -> new ArrayList<>()).add(entry);
            if (turnAt != null && !startOf.containsKey(key)) {
                startOf.put(key, turnAt);
                turnsBySession.computeIfAbsent(entry.sessionId(), k -> new ArrayList<>()).add(turnAt);
                labelOf.put(key, entry.detail().prompt());
            } else if (turnAt == null) {
                startOf.merge(key, entry.at(), (a, b) -> a.isBefore(b) ? a : b);
            }
        }
        Map<String, List<Entry>> subagents = new LinkedHashMap<>();
        subagentsByParent.forEach((parent, list) -> {
            List<Instant> turns = new ArrayList<>(turnsBySession.getOrDefault(parent, List.of()));
            turns.sort(Comparator.naturalOrder());
            for (Entry entry : list) {
                Instant current = null;
                for (Instant turn : turns) {
                    if (turn.isAfter(entry.at())) break;
                    current = turn;
                }
                String key = turnKey(parent, current);
                subagents.computeIfAbsent(key, k -> new ArrayList<>()).add(entry);
                startOf.merge(key, current != null ? current : entry.at(), (a, b) -> a.isBefore(b) ? a : b);
                sessions.add(parent);
            }
        });
        Map<String, List<Entry>> judges = new LinkedHashMap<>();
        judgesByParent.forEach((parent, list) -> {
            List<Instant> turns = new ArrayList<>(turnsBySession.getOrDefault(parent, List.of()));
            turns.sort(Comparator.naturalOrder());
            for (Entry entry : list) {
                Instant stamped = entry.detail() == null ? null : entry.detail().turnAt();
                Instant current = stamped;
                if (current == null) {
                    for (Instant turn : turns) {
                        if (turn.isAfter(entry.at())) break;
                        current = turn;
                    }
                }
                String key = turnKey(parent, current);
                judges.computeIfAbsent(key, k -> new ArrayList<>()).add(entry);
                if (stamped != null && !labelOf.containsKey(key) && entry.detail().prompt() != null) {
                    labelOf.put(key, entry.detail().prompt());
                }
                startOf.merge(key, current != null ? current : entry.at(), (a, b) -> a.isBefore(b) ? a : b);
                sessions.add(parent);
            }
        });
        boolean manySessions = sessions.size() > 1;
        DateTimeFormatter clock = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT);
        Set<String> keys = new LinkedHashSet<>(own.keySet());
        keys.addAll(subagents.keySet());
        keys.addAll(judges.keySet());
        List<Row> rows = new ArrayList<>();
        for (String key : keys) {
            String session = key.substring(0, key.indexOf('|'));
            boolean tracked = !key.endsWith("|");
            String message = tracked ? blankTo(labelOf.get(key), "(message text not recorded)")
                    : "(before per-message tracking)";
            String when = clock.format(startOf.get(key).atZone(zone));
            String label = when + "  " + (manySessions ? session.substring(0, Math.min(8, session.length())) + " " : "")
                    + message;
            rows.add(new Row(label, key,
                    own.getOrDefault(key, List.of()),
                    subagents.getOrDefault(key, List.of()),
                    judges.getOrDefault(key, List.of())));
        }
        rows.sort(Comparator.comparing((Row row) -> startOf.get(row.key())));
        return rows;
    }

    private static String turnKey(String sessionId, Instant turnAt) {
        return sessionId + "|" + (turnAt == null ? "" : turnAt.toString());
    }

    /** {@code row} split by {@code then}: its own and its subagents' requests together; empty when unsplit. */
    static List<Row> parts(Row row, GroupBy then, ZoneId zone) {
        if (then == null) return List.of();
        List<Entry> all = new ArrayList<>(row.direct());
        all.addAll(row.subagents());
        all.addAll(row.judge());
        return rows(all, then, zone);
    }

    /** The label of one split line under its row. */
    static String partLabel(Row part) {
        return "    · " + part.label();
    }

    private static String keyOf(Entry entry, GroupBy by, ZoneId zone) {
        return switch (by) {
            case session, turn -> entry.sessionId();
            case subagent -> subagentGroupKey(entry);
            // Chats journaled before they recorded their agent: the chat's own requests are still the chat's.
            case agent -> blankTo(entry.agent(), entry.subagent() ? "(agent not reported)" : MAIN_CHAT_LABEL);
            case model -> blankTo(entry.model(), "(model not reported)");
            case day -> entry.at().atZone(zone).toLocalDate().toString();
            case vendor -> blankTo(entry.provider(), "(vendor not reported)");
            // An opaque key: the label shows the vendor and a short fingerprint, never an id or key.
            case account -> entry.detail() == null || entry.detail().account() == null
                    ? "(account not known)" : UsageAccounts.label(entry.detail().account());
            // Entries journaled before sources were recorded came from Kompile's own chats.
            case source -> entry.detail() == null || entry.detail().source() == null
                    ? TokenUsageJournal.Detail.SOURCE_KOMPILE : entry.detail().source();
            case tool -> toolGroupKey(entry);
        };
    }

    /** Per-subagent-run label ("agent · shortId"), keeping main chat and judge separated from subagent runs. */
    private static String subagentGroupKey(Entry entry) {
        if (entry.judge()) return "(judge)";
        if (!entry.subagent()) return MAIN_CHAT_LABEL;
        String sid = entry.sessionId() == null || entry.sessionId().isBlank() ? "(unknown)" : entry.sessionId();
        String shortId = sid.length() > 12 ? sid.substring(0, 12) : sid;
        String agent = blankTo(entry.agent(), "");
        return agent.isEmpty() ? shortId : agent + " · " + shortId;
    }

    /** Exact preceding-tool grouping: single tool name when one tool ran, sorted distinct join for batches. */
    private static String toolGroupKey(Entry entry) {
        List<String> tools = entry.detail() == null ? null : entry.detail().tools();
        if (tools == null || tools.isEmpty()) return "(no preceding tool)";
        List<String> distinct = tools.stream()
                .filter(t -> t != null && !t.isBlank())
                .map(String::strip)
                .distinct()
                .sorted()
                .toList();
        return distinct.isEmpty() ? "(no preceding tool)" : String.join(" + ", distinct);
    }

    private static UsageCostSummary total(Row row) {
        List<Entry> all = new ArrayList<>(row.direct());
        all.addAll(row.subagents());
        all.addAll(row.judge());
        return UsageCostSummary.of(all);
    }

    private static String text(Query query, Scan scan, List<Entry> entries,
                               Function<Entry, UsageCostSummary.Billing> billing, TableQuota quota, ZoneId zone) {
        UsageCostSummary all = UsageCostSummary.of(entries, billing);
        // Dollars only where something is charged per token (an API key); a plan's usage is quota.
        boolean dollars = all.priced() > 0 || all.unpriced() > 0;
        boolean plans = quota != null && !quota.shares(entries).isEmpty();
        StringBuilder text = new StringBuilder(dollars ? "Model usage and cost · " : "Model usage · ")
                .append(query.project() == null ? "all projects" : query.project());
        if (query.sessionId() != null) text.append(" · session ").append(query.sessionId()).append(" and its subagents");
        text.append(" · ").append(HEADER.format(query.from().atZone(zone)))
                .append(" → ").append(HEADER.format(query.to().atZone(zone)))
                .append(" (").append(zone.getId()).append(")\n");
        if (query.filters().active()) text.append("Filter: ").append(query.filters().describe()).append('\n');
        if (scan.unreadableFiles() > 0) text.append("! ").append(scan.unreadableFiles()).append(" session journals could not be read\n");
        if (scan.malformedLines() > 0) text.append("! ").append(scan.malformedLines()).append(" malformed journal lines skipped\n");
        if (entries.isEmpty()) {
            return text.append("No model requests journaled in this window.\n")
                    .append("Claude Code history from before journaling: kompile usage import claude-code\n").toString();
        }

        String notPerToken = notPerTokenParts(all);
        text.append(dollars
                ? String.format(Locale.ROOT, "Requests   %,d  (%,d priced · %,d unpriced%s)\n",
                        all.requests(), all.priced(), all.unpriced(), notPerToken)
                : String.format(Locale.ROOT, "Requests   %,d%s\n", all.requests(),
                        notPerToken.isEmpty() ? "" : "  (" + notPerToken.substring(" · ".length()) + ")"));
        text.append(String.format(Locale.ROOT, "Tokens     %s  (input %s · output %s · cache read %s · cache write %s)\n",
                FormatUtils.formatNumber(all.totalTokens()), compact(all.input()), compact(all.output()),
                compact(all.cacheRead()), compact(all.cacheWrite())));
        if (plans) text.append("Quota      ").append(quota.describe(entries)).append('\n');
        if (!dollars) {
            if (!plans && all.onPlan() > 0) {
                text.append(String.format(Locale.ROOT, "Quota      not measured yet: %,d plan request%s, no quota fit for the account\n",
                        all.onPlan(), all.onPlan() == 1 ? "" : "s"));
            }
        } else if (all.priced() == 0) {
            text.append("Cost       unpriced: no request matched a price rule\n");
        } else {
            text.append(String.format(Locale.ROOT, "Cost       %s  (mean %s per priced request%s%s)\n",
                    UsageCostSummary.usd(all.totalUsd()), UsageCostSummary.usd(all.meanUsdPerPricedRequest()),
                    all.unpriced() > 0 ? " · excludes " + all.unpriced() + " unpriced, never counted as $0" : "",
                    all.notPerToken() > 0 ? " · excludes " + notPerTokenReason(all) : ""));
            text.append("Cost by component (priced requests)\n");
            for (Map.Entry<String, Double> part : all.components().entrySet()) {
                text.append(String.format(Locale.ROOT, "  %-26s %12s %7s\n", part.getKey(),
                        UsageCostSummary.usd(part.getValue()), percent(part.getValue(), all.totalUsd())));
            }
        }
        String prices = String.join(", ", priceVersions(entries));
        if (dollars && !prices.isEmpty()) text.append("Prices     ").append(prices).append('\n');

        UsageCostSummary.Startup startup = UsageCostSummary.Startup.of(entries, billing);
        text.append("\nStartup overhead (each session's first request in the window: system prompt and tool schemas)\n");
        if (startup.priced() == 0 && startup.unpriced() == 0) {
            String share = quota == null ? null : quota.cell(UsageCostSummary.Startup.firstRequests(entries));
            text.append(String.format(Locale.ROOT, "  %,d sessions · %s tokens%s\n",
                    startup.sessions(), compact(startup.tokens()), share == null ? "" : " · " + share + " quota"));
        } else {
            text.append(String.format(Locale.ROOT, "  %,d sessions · %s tokens · %s total · mean %s per priced session%s%s\n",
                    startup.sessions(), compact(startup.tokens()),
                    startup.priced() == 0 ? "unpriced" : UsageCostSummary.usd(startup.totalUsd()),
                    startup.priced() == 0 ? "unpriced" : UsageCostSummary.usd(startup.meanUsd()),
                    startup.unpriced() > 0 ? " · " + startup.unpriced() + " unpriced, excluded" : "",
                    startup.notPerToken() > 0 ? " · " + startup.notPerToken() + " not charged per token" : ""));
        }

        List<Entry> subagentEntries = entries.stream().filter(Entry::subagent).toList();
        if (!subagentEntries.isEmpty()) {
            UsageCostSummary sub = UsageCostSummary.of(subagentEntries, billing);
            text.append(String.format(Locale.ROOT, "Subagent requests %,d · %s tokens · %s\n",
                    sub.requests(), compact(sub.totalTokens()), costCell(sub, subagentEntries, quota)));
        }
        List<Entry> judgeEntries = entries.stream().filter(Entry::judge).toList();
        if (!judgeEntries.isEmpty()) {
            UsageCostSummary j = UsageCostSummary.of(judgeEntries, billing);
            text.append(String.format(Locale.ROOT, "Judge requests    %,d · %s tokens · %s\n",
                    j.requests(), compact(j.totalTokens()), costCell(j, judgeEntries, quota)));
        }
        if (all.vendorCompared() > 0) {
            text.append(String.format(Locale.ROOT,
                    "Harness estimate vs Kompile price, %,d requests reporting both: harness %s · Kompile %s (%s)\n",
                    all.vendorCompared(), UsageCostSummary.usd(all.vendorUsd()),
                    UsageCostSummary.usd(all.kompileComparedUsd()),
                    signedPercent(all.kompileComparedUsd(), all.vendorUsd())));
        }

        List<Row> rows = rows(entries, query.by(), zone);
        int widest = query.by() == GroupBy.turn ? 64 : 40;
        int width = Math.min(widest, Math.max(24, rows.stream().mapToInt(row -> row.label().length()).max().orElse(24)));
        // No per-token request: no UNPRICED column, and the last column is the quota share.
        String format = "  %-" + width + "s %6s" + (dollars ? " %8s" : "%s") + " %9s %9s %9s %9s %10s %11s\n";
        text.append('\n').append(switch (query.by()) {
            case session -> "By session (subagents roll up under their chat)";
            case subagent -> "By subagent (each subagent run vs main chat)";
            case turn -> "By message, oldest first (subagent requests count toward the message current when they ran)";
            case tool -> "By preceding tool (each request attributed to the tool call(s) executed immediately before it)";
            default -> "By " + query.by();
        }).append(query.then() == null ? "" : "; each split by " + query.then() + " (subagents included)").append('\n');
        text.append(String.format(Locale.ROOT, format, query.grouping().toUpperCase(Locale.ROOT).replace(",", " · "),
                "REQ", dollars ? "UNPRICED" : "", "INPUT", "OUTPUT", "CACHE R", "CACHE W", "TOTAL",
                dollars && plans ? "$ / QUOTA" : dollars ? "COST" : "QUOTA"));
        for (Row row : rows) {
            UsageCostSummary own = UsageCostSummary.of(row.direct(), billing);
            text.append(String.format(Locale.ROOT, format, clip(row.label(), width), own.requests(),
                    unpricedCell(own, dollars), compact(own.input()), compact(own.output()), compact(own.cacheRead()),
                    compact(own.cacheWrite()), compact(own.totalTokens()),
                    own.requests() == 0 ? "-" : costCell(own, row.direct(), quota)));
            if (!row.subagents().isEmpty()) {
                UsageCostSummary sub = UsageCostSummary.of(row.subagents(), billing);
                long runs = row.subagents().stream().map(Entry::sessionId).distinct().count();
                text.append(String.format(Locale.ROOT, format,
                        clip("  " + SUBAGENT_LABEL + " (" + runs + (runs == 1 ? " run)" : " runs)"), width),
                        sub.requests(), unpricedCell(sub, dollars), compact(sub.input()), compact(sub.output()),
                        compact(sub.cacheRead()), compact(sub.cacheWrite()), compact(sub.totalTokens()),
                        costCell(sub, row.subagents(), quota)));
            } else if (query.by() == GroupBy.model) {
                List<Entry> modelSubs = row.direct().stream().filter(Entry::subagent).toList();
                if (!modelSubs.isEmpty()) {
                    UsageCostSummary sub = UsageCostSummary.of(modelSubs, billing);
                    long runs = modelSubs.stream().map(Entry::sessionId).distinct().count();
                    text.append(String.format(Locale.ROOT, format,
                            clip("  " + SUBAGENT_LABEL + " (" + runs + (runs == 1 ? " run)" : " runs)"), width),
                            sub.requests(), unpricedCell(sub, dollars), compact(sub.input()), compact(sub.output()),
                            compact(sub.cacheRead()), compact(sub.cacheWrite()), compact(sub.totalTokens()),
                            costCell(sub, modelSubs, quota)));
                }
            }
            if (!row.judge().isEmpty()) {
                UsageCostSummary j = UsageCostSummary.of(row.judge(), billing);
                text.append(String.format(Locale.ROOT, format,
                        clip("  " + JUDGE_LABEL + " (" + j.requests() + (j.requests() == 1 ? " call)" : " calls)"), width),
                        j.requests(), unpricedCell(j, dollars), compact(j.input()), compact(j.output()),
                        compact(j.cacheRead()), compact(j.cacheWrite()), compact(j.totalTokens()),
                        costCell(j, row.judge(), quota)));
            }
            for (Row part : parts(row, query.then(), zone)) {
                UsageCostSummary split = UsageCostSummary.of(part.direct(), billing);
                text.append(String.format(Locale.ROOT, format, clip(partLabel(part), width), split.requests(),
                        unpricedCell(split, dollars), compact(split.input()), compact(split.output()),
                        compact(split.cacheRead()), compact(split.cacheWrite()), compact(split.totalTokens()),
                        costCell(split, part.direct(), quota)));
            }
        }
        text.append(String.format(Locale.ROOT, format, "TOTAL", all.requests(), unpricedCell(all, dollars),
                compact(all.input()), compact(all.output()), compact(all.cacheRead()), compact(all.cacheWrite()),
                compact(all.totalTokens()), costCell(all, entries, quota)));
        if (dollars) {
            text.append("Dollars come from the price table in use; `kompile usage prices` lists the rules.")
                    .append(all.notPerToken() > 0 ? " Only requests charged per token (API keys) cost dollars.\n" : "\n");
        }
        if (plans) {
            text.append("Quota is each row's estimated share of its subscription's window, from the quota fit"
                    + " (`/cost quota` shows the rates); shares in different weeks add as fractions of one window.\n");
        }
        Map<String, Long> unmeasured = quota == null ? Map.of() : quota.unmeasured(entries);
        if (!unmeasured.isEmpty()) {
            StringBuilder models = new StringBuilder();
            unmeasured.forEach((model, tokens) -> models.append(models.length() > 0 ? ", " : "")
                    .append(model).append(" (").append(compact(tokens)).append(" tok)"));
            text.append("Not measured yet, so left out of the quota shares: ").append(models)
                    .append(". The readings can't tell their rate apart from zero yet (`/cost quota` says why).\n");
        }
        return text.toString();
    }

    private static String unpricedCell(UsageCostSummary s, boolean dollars) {
        return dollars ? String.valueOf(s.unpriced()) : "";
    }

    /** {@code  · 1,415 on a plan · 3 account unknown}, the parts present; empty when none. */
    private static String notPerTokenParts(UsageCostSummary s) {
        return (s.onPlan() > 0 ? String.format(Locale.ROOT, " · %,d on a plan", s.onPlan()) : "")
                + (s.accountUnknown() > 0 ? String.format(Locale.ROOT, " · %,d account unknown", s.accountUnknown()) : "");
    }

    /** Why some requests carry no dollars: plan requests spend quota; unknown accounts cannot be priced. */
    private static String notPerTokenReason(UsageCostSummary s) {
        String plan = s.onPlan() == 0 ? "" : String.format(Locale.ROOT,
                "%,d plan request%s, which spend quota, not dollars (`/cost quota` shows the share)",
                s.onPlan(), s.onPlan() == 1 ? "" : "s");
        String unknown = s.accountUnknown() == 0 ? "" : String.format(Locale.ROOT,
                "%,d request%s whose account is unknown, so not priced", s.accountUnknown(), s.accountUnknown() == 1 ? "" : "s");
        return plan.isEmpty() ? unknown : unknown.isEmpty() ? plan : plan + "; " + unknown;
    }

    private static String toJson(Query query, Scan scan, List<Entry> entries,
                                 Function<Entry, UsageCostSummary.Billing> billing, ZoneId zone) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", query.project());
        out.put("session", query.sessionId());
        out.put("from", query.from().toString());
        out.put("to", query.to().toString());
        out.put("by", query.by().name());
        if (query.then() != null) out.put("then", query.then().name());
        if (query.filters().active()) out.put("filter", query.filters().describe());
        out.put("unreadableJournals", scan.unreadableFiles());
        out.put("malformedLines", scan.malformedLines());
        UsageCostSummary all = UsageCostSummary.of(entries, billing);
        out.put("totals", summaryJson(all));
        List<Entry> judgeEntries = entries.stream().filter(Entry::judge).toList();
        if (!judgeEntries.isEmpty()) {
            out.put("judge", summaryJson(UsageCostSummary.of(judgeEntries, billing)));
        }
        out.put("prices", priceVersions(entries));
        UsageCostSummary.Startup startup = UsageCostSummary.Startup.of(entries, billing);
        Map<String, Object> startupJson = new LinkedHashMap<>();
        startupJson.put("sessions", startup.sessions());
        startupJson.put("pricedSessions", startup.priced());
        startupJson.put("unpricedSessions", startup.unpriced());
        startupJson.put("notPerTokenSessions", startup.notPerToken());
        startupJson.put("tokens", startup.tokens());
        startupJson.put("totalUsd", startup.priced() == 0 ? null : startup.totalUsd());
        startupJson.put("meanUsdPerPricedSession", startup.meanUsd());
        out.put("startup", startupJson);
        if (all.vendorCompared() > 0) {
            Map<String, Object> vendor = new LinkedHashMap<>();
            vendor.put("requests", all.vendorCompared());
            vendor.put("harnessUsd", all.vendorUsd());
            vendor.put("kompileUsd", all.kompileComparedUsd());
            out.put("vendorComparison", vendor);
        }
        List<Map<String, Object>> rowsJson = new ArrayList<>();
        for (Row row : rows(entries, query.by(), zone)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", row.key());
            item.put("totals", summaryJson(UsageCostSummary.of(row.direct(), billing)));
            if (!row.subagents().isEmpty()) {
                Map<String, Object> sub = new LinkedHashMap<>();
                sub.put("runs", row.subagents().stream().map(Entry::sessionId).distinct().count());
                sub.put("totals", summaryJson(UsageCostSummary.of(row.subagents(), billing)));
                item.put("subagents", sub);
            }
            if (!row.judge().isEmpty()) {
                Map<String, Object> j = new LinkedHashMap<>();
                j.put("calls", row.judge().size());
                j.put("totals", summaryJson(UsageCostSummary.of(row.judge(), billing)));
                item.put("judge", j);
            }
            if (query.then() != null) {
                List<Map<String, Object>> partsJson = new ArrayList<>();
                for (Row part : parts(row, query.then(), zone)) {
                    Map<String, Object> p = new LinkedHashMap<>();
                    p.put("key", part.key());
                    p.put("totals", summaryJson(UsageCostSummary.of(part.direct(), billing)));
                    partsJson.add(p);
                }
                item.put("parts", partsJson);
            }
            rowsJson.add(item);
        }
        out.put("rows", rowsJson);
        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(out) + "\n";
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize the usage report: " + e.getMessage(), e);
        }
    }

    private static Map<String, Object> summaryJson(UsageCostSummary s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requests", s.requests());
        m.put("priced", s.priced());
        m.put("unpriced", s.unpriced());
        m.put("onPlan", s.onPlan());
        m.put("accountUnknown", s.accountUnknown());
        m.put("input", s.input());
        m.put("output", s.output());
        m.put("cacheRead", s.cacheRead());
        m.put("cacheWrite", s.cacheWrite());
        m.put("totalTokens", s.totalTokens());
        m.put("costUsd", s.priced() == 0 ? null : s.totalUsd());
        m.put("meanUsdPerPricedRequest", s.meanUsdPerPricedRequest());
        Map<String, Object> components = new LinkedHashMap<>();
        components.put("uncachedInput", s.uncachedInputUsd());
        components.put("newContextWritten", s.newContextWrittenUsd());
        components.put("carriedContextReRead", s.carriedContextReReadUsd());
        components.put("output", s.outputUsd());
        m.put("componentsUsd", components);
        return m;
    }

    private static List<String> priceVersions(List<Entry> entries) {
        Set<String> versions = new LinkedHashSet<>();
        for (Entry entry : entries) {
            ModelPriceCatalog.Cost cost = entry.detail() == null ? null : entry.detail().cost();
            if (cost != null && cost.priceVersion() != null) versions.add(cost.priceVersion());
            else if (cost != null && cost.vendorReported()) versions.add(ModelPriceCatalog.VENDOR_REPORTED);
        }
        return List.copyOf(versions);
    }

    /**
     * A row's cost in what it was charged: dollars for per-token requests, the quota share for plan
     * requests, both when the row mixes them.
     */
    private static String costCell(UsageCostSummary s, Collection<Entry> entries, TableQuota quota) {
        String share = quota == null ? null : quota.cell(entries);
        String dollars = s.priced() > 0 ? UsageCostSummary.usd(s.totalUsd()) : s.unpriced() > 0 ? "unpriced" : null;
        if (dollars != null) return share == null ? dollars : dollars + " + " + share;
        if (share != null) return share;
        if (quota != null && !quota.unmeasured(entries).isEmpty()) return "not measured";
        return s.accountUnknown() == 0 ? "plan" : s.onPlan() == 0 ? "no account" : "not measured";
    }

    private static String percent(double part, double whole) {
        return whole <= 0 ? "0.0%" : String.format(Locale.ROOT, "%.1f%%", 100.0 * part / whole);
    }

    private static String signedPercent(double kompile, double harness) {
        if (harness <= 0) return "no harness estimate to compare against";
        return String.format(Locale.ROOT, "Kompile is %+.1f%% against the harness estimate", 100.0 * (kompile - harness) / harness);
    }

    private static String compact(long value) { return FormatUtils.formatCompactNumber(value); }

    private static String clip(String value, int max) {
        String plain = value.replaceAll("[\\p{Cntrl}]", " ");
        return plain.length() <= max ? plain : plain.substring(0, Math.max(0, max - 1)) + "…";
    }

    private static String blankTo(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}

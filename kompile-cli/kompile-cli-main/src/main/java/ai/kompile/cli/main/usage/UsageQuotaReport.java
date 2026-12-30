/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import ai.kompile.cli.main.usage.UsageCostCommand.Query;
import ai.kompile.cli.main.usage.UsageCostCommand.Row;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/**
 * {@code kompile usage cost --quota} / {@code /cost quota}: the fitted quota rates per account and
 * window ({@link QuotaRates}), then each row's estimated share of every window that has a fit.
 * Pure: the command reads the journals and passes them in.
 */
final class UsageQuotaReport {
    static final String NO_READINGS = "No quota readings yet. Kompile takes one per message while you chat on a route"
            + " with a quota: the Claude Code login, the ChatGPT/Codex login, a Z.AI coding-plan key, an OpenCode Go"
            + " key or an OpenRouter key budget.";

    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT);

    private UsageQuotaReport() { }

    /** {@code readings} must be oldest-first. */
    static String render(Query query, Instant fitFrom, List<QuotaReading> readings, List<QuotaRates.Fit> fits,
                         List<Entry> entries, ClaudeAccountBackfill.Tally why, ZoneId zone, boolean json) {
        return render(query, fitFrom, readings, fits, entries, why, zone, json, PlanAllowances.NONE);
    }

    /** As above; windows without an NNLS fit yet fall back to {@code allowances} when the vendor's formula covers them. */
    static String render(Query query, Instant fitFrom, List<QuotaReading> readings, List<QuotaRates.Fit> fits,
                         List<Entry> entries, ClaudeAccountBackfill.Tally why, ZoneId zone, boolean json,
                         PlanAllowances allowances) {
        PlanAllowances rules = allowances == null ? PlanAllowances.NONE : allowances;
        return json ? json(query, fitFrom, readings, fits, entries, why, zone, rules)
                : text(query, readings, fits, entries, why, zone, rules);
    }

    /** {@code why: 8,783 the Claude Code session log could not be read · …}; empty when none. */
    static String why(ClaudeAccountBackfill.Tally tally) {
        if (tally == null || tally.misses().isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        tally.misses().entrySet().stream()
                .sorted(Map.Entry.<ClaudeAccountBackfill.Miss, Integer>comparingByValue().reversed())
                .forEach(miss -> out.append(out.length() == 0 ? "" : " · ")
                        .append(String.format(Locale.ROOT, "%,d ", miss.getValue())).append(miss.getKey().label()));
        return "why: " + out;
    }

    /**
     * How many reported requests carry an inferred Claude account, and how many the credential their
     * chat pins (Kompile's own client, journaled before requests named their account); empty when none.
     */
    static String inferred(ClaudeAccountBackfill.Tally tally) {
        if (tally == null) return "";
        StringBuilder out = new StringBuilder();
        if (tally.inferred() > 0) {
            out.append(String.format(Locale.ROOT, "%,d Anthropic request%s inferred: their Claude Code log names no login,"
                    + " so they take the one Claude Code's own login history leaves possible at the time,"
                    + " or the account their own chat's other requests ran on.",
                    tally.inferred(), tally.inferred() == 1 ? "'s account was" : "s' accounts were"));
        }
        if (tally.pinned() > 0) {
            if (out.length() > 0) out.append('\n');
            out.append(String.format(Locale.ROOT, "%,d request%s from the credential their chat pins for that"
                    + " provider: they ran on Kompile's own client and were journaled before requests named"
                    + " their account (a chat changes a provider's pin only while on it, so it is the one its last"
                    + " request there ran on).",
                    tally.pinned(), tally.pinned() == 1 ? "'s account is" : "s' accounts are"));
        }
        return out.toString();
    }

    private static String text(Query query, List<QuotaReading> taken, List<QuotaRates.Fit> fits,
                               List<Entry> entries, ClaudeAccountBackfill.Tally why, ZoneId zone,
                               PlanAllowances allowances) {
        int readings = taken.size();
        StringBuilder out = new StringBuilder("Quota usage, ").append(query.from().atZone(zone).toLocalDateTime().withNano(0))
                .append(" to ").append(query.to().atZone(zone).toLocalDateTime().withNano(0))
                .append(query.project() == null ? " (all projects)" : " (" + query.project() + ")").append('\n');
        if (query.filters().active()) out.append("Filter: ").append(query.filters().describe()).append('\n');
        if (readings == 0 || fits.isEmpty()) return out.append(NO_READINGS).append('\n').toString();
        out.append("Rates fitted from ").append(readings).append(" vendor reading").append(readings == 1 ? "" : "s")
                .append(", ").append(taken.get(0).at().atZone(zone).toLocalDateTime().withNano(0))
                .append(" to ").append(taken.get(readings - 1).at().atZone(zone).toLocalDateTime().withNano(0))
                .append(".\n");
        Map<String, QuotaReading> latest = new LinkedHashMap<>();
        for (QuotaReading reading : taken) {
            if (reading.account() != null && !reading.windows().isEmpty()) latest.put(reading.account(), reading);
        }
        Map<String, List<QuotaRates.Fit>> byAccount = byAccount(fits);
        for (Map.Entry<String, List<QuotaRates.Fit>> account : byAccount.entrySet()) {
            QuotaRates.Fit first = account.getValue().get(0);
            QuotaReading latestReading = latest.get(account.getKey());
            out.append('\n').append(UsageAccounts.label(account.getKey()))
                    .append(first.plan() == null ? "" : " · plan " + first.plan()).append('\n');
            for (QuotaRates.Fit fit : account.getValue()) {
                QuotaReading.Window latestWindow = windowOf(latestReading, fit.window());
                String latestSuffix = latestWindow == null ? ""
                        : String.format(Locale.ROOT, " · latest %.0f%% used%s", latestWindow.usedPercent(),
                                latestWindow.resetsAt() == null ? ""
                                        : ", resets " + MINUTE.format(QuotaRates.resetsAt(latestWindow.resetsAt()).atZone(zone)));
                out.append("  ").append(fit.window()).append(": ");
                if (!fit.enough()) {
                    if (fit.moving() < QuotaRates.MIN_MOVING) {
                        out.append("not enough data yet (").append(fit.moving()).append(" of ").append(QuotaRates.MIN_MOVING)
                                .append(" steps of the percentage needed)").append(latestSuffix);
                    } else {
                        out.append("no model rate separated from zero yet (").append(fit.intervals())
                                .append(" intervals, ").append(fit.moving()).append(" steps)").append(latestSuffix);
                    }
                    if (latestReading != null && allowances.covers(account.getKey()) && latestWindow != null) {
                        out.append(" — using vendor formula for shares below");
                    }
                    out.append('\n');
                    continue;
                }
                out.append(fit.intervals()).append(" intervals (").append(fit.moving()).append(" steps)")
                        .append(fit.r2() == null ? "" : String.format(Locale.ROOT, ", R² %.2f", fit.r2()))
                        .append(" of the running total").append(latestSuffix).append('\n');
                out.append("    weights: ").append(switch (fit.weighting()) {
                    case LEARNED -> "learned from the readings, per token type";
                    case PRICE_RATIOS_TESTED -> "API price ratios (a per-token-type fit was tried: it did not measure every"
                            + " token type, or explained the readings no better)";
                    case PRICE_RATIOS_ASSUMED -> "API price ratios (assumed; learned per token type once the window has "
                            + QuotaRates.MOVES_PER_RATE + " steps per fitted rate)";
                }).append('\n');
                for (QuotaRates.Rate rate : fit.rates().values()) {
                    out.append(String.format(Locale.ROOT, "    %-32s ", clip(rate.model(), 32)));
                    if (!rate.measured()) {
                        // No number: a rate the readings cannot tell from zero is noise, and it counts in no share.
                        out.append("not measured yet: ").append(rate.movingIntervals() < QuotaRates.MIN_MOVING
                                ? "ran before " + rate.movingIntervals() + " step" + (rate.movingIntervals() == 1 ? "" : "s")
                                        + ", " + QuotaRates.MIN_MOVING + " needed"
                                : "too little use to tell its rate apart from zero")
                                .append(rate.priced() ? ", and no measured model's rate to scale by its API price"
                                        : ", and it has no API price to scale a measured model's rate by")
                                .append("; left out of the shares\n");
                        continue;
                    }
                    if (rate.percentPerUnit() <= 0) {
                        out.append("no measurable effect\n");
                        continue;
                    }
                    // Tokens of the model's own mix: a priced model's rate is fitted per API-priced dollar
                    // (the price ratios weigh its token types), but a plan spends quota, never dollars.
                    double tokens = rate.priced() ? rate.tokensPerPercent() : rate.unitsPerPercent() * 1_000_000;
                    out.append("1% ≈ ").append(Double.isFinite(tokens) ? compact(tokens) + " tokens" : "(no tokens recorded)");
                    if (rate.sharedWith() != null) {
                        out.append(" (").append(clip(rate.sharedWith(), 24)).append("'s rate scaled by their API price ratio: ran before ")
                                .append(rate.movingIntervals()).append(" step").append(rate.movingIntervals() == 1 ? "" : "s")
                                .append(rate.movingIntervals() < QuotaRates.MIN_MOVING
                                        ? ", " + QuotaRates.MIN_MOVING + " needed for its own)"
                                        : ", too small beside it to tell apart from zero)");
                    } else {
                        double error = rate.relativeError();
                        if (Double.isFinite(error) && error >= 0.001) {
                            out.append(String.format(Locale.ROOT, " (±%.0f%%)", 100 * error));
                        }
                    }
                    out.append('\n');
                }
                if (fit.unseenPerHour() > 0) {
                    out.append(String.format(Locale.ROOT, "    %-32s %.2f%%/hour, not from recorded requests%n",
                            "other use of this quota", fit.unseenPerHour()));
                }
            }
        }
        long unknown = entries.stream().filter(e -> QuotaRates.account(e) == null).count();
        for (Map.Entry<String, List<QuotaRates.Fit>> account : byAccount.entrySet()) {
            String accountKey = account.getKey();
            QuotaReading latestReading = latest.get(accountKey);
            Instant readAt = latestReading == null ? null : latestReading.at();
            List<QuotaRates.Fit> fitted = account.getValue().stream().filter(QuotaRates.Fit::enough).toList();
            // Only this account's requests decide whether it has an earlier column or formula columns.
            List<Entry> charged = entries.stream().filter(e -> accountKey.equals(QuotaRates.account(e))).toList();
            // Each window's current period, and the windows before it when the rows reach back that far.
            List<Column> columns = new ArrayList<>();
            boolean anyEarlier = false;
            boolean anyFormula = false;
            for (QuotaRates.Fit fit : fitted) {
                QuotaReading.Window latestWindow = windowOf(latestReading, fit.window());
                Split split = Split.of(latestWindow, charged, readAt);
                columns.add(Column.fitted(fit, latestWindow, split::current, columnWindow(fit.window()), false));
                if (split.hasEarlier()) {
                    columns.add(Column.fitted(fit, latestWindow, split::earlier, "earlier*", true));
                    anyEarlier = true;
                }
            }
            if (latestReading != null && allowances.covers(accountKey)) {
                for (QuotaReading.Window window : latestReading.windows()) {
                    if (QuotaRates.windowPool(latestReading.vendor(), window.id()) == null) continue;
                    if (fitted.stream().anyMatch(f -> f.window().equals(window.id()))) continue;
                    boolean anyPriced = charged.stream().anyMatch(
                            e -> !Double.isNaN(allowances.percent(accountKey, latestReading.plan(), window.id(), e)));
                    if (!anyPriced) continue;
                    Split split = Split.of(window, charged, readAt);
                    columns.add(Column.formula(allowances, accountKey, latestReading.plan(), window,
                            split::current, columnWindow(window.id()) + "†", false));
                    anyFormula = true;
                    if (split.hasEarlier()) {
                        columns.add(Column.formula(allowances, accountKey, latestReading.plan(), window,
                                split::earlier, "earlier*", true));
                        anyEarlier = true;
                    }
                }
            }
            if (columns.isEmpty()) continue;
            List<Row> rows = UsageCostCommand.rows(entries, query.by(), zone);
            out.append("\nEstimated share of ").append(UsageAccounts.label(accountKey)).append(" by ")
                    .append(query.grouping().replace(",", ", then ")).append(":\n");
            StringBuilder header = new StringBuilder(String.format(Locale.ROOT, "  %-48s", ""));
            for (Column column : columns) header.append(String.format(Locale.ROOT, " %12s", clip(column.label(), 12)));
            out.append(header).append('\n');
            boolean any = false;
            for (Row row : rows) {
                double[] own = shares(columns, row.direct());
                double[] sub = shares(columns, row.subagents());
                if (sum(own) + sum(sub) <= 0) continue;
                any = true;
                out.append(String.format(Locale.ROOT, "  %-48s", clip(row.label(), 48)));
                for (double share : own) out.append(String.format(Locale.ROOT, " %11.2f%%", share));
                out.append('\n');
                if (sum(sub) > 0) {
                    long runs = row.subagents().stream().map(Entry::sessionId).distinct().count();
                    out.append(String.format(Locale.ROOT, "  %-48s", "  + " + runs + " subagent run" + (runs == 1 ? "" : "s")));
                    for (double share : sub) out.append(String.format(Locale.ROOT, " %11.2f%%", share));
                    out.append('\n');
                } else if (row.subagents().isEmpty()
                        && query.by() != UsageCostCommand.GroupBy.agent
                        && query.by() != UsageCostCommand.GroupBy.subagent) {
                    // For model/day/vendor/account/source rows, split out main vs subagents when subagents contributed.
                    List<Entry> rowSubs = row.direct().stream().filter(Entry::subagent).toList();
                    if (!rowSubs.isEmpty()) {
                        double[] rowSubShares = shares(columns, rowSubs);
                        if (sum(rowSubShares) > 0) {
                            List<Entry> rowMain = row.direct().stream().filter(e -> !e.subagent()).toList();
                            double[] rowMainShares = shares(columns, rowMain);
                            long runs = rowSubs.stream().map(Entry::sessionId).distinct().count();
                            if (sum(rowMainShares) > 0) {
                                out.append(String.format(Locale.ROOT, "  %-48s", "  main chat"));
                                for (double share : rowMainShares) out.append(String.format(Locale.ROOT, " %11.2f%%", share));
                                out.append('\n');
                                out.append(String.format(Locale.ROOT, "  %-48s",
                                        "  + " + runs + " subagent run" + (runs == 1 ? "" : "s")));
                            } else {
                                out.append(String.format(Locale.ROOT, "  %-48s",
                                        "  + " + runs + " subagent run" + (runs == 1 ? "" : "s") + " (subagents only)"));
                            }
                            for (double share : rowSubShares) out.append(String.format(Locale.ROOT, " %11.2f%%", share));
                            out.append('\n');
                        }
                    }
                }
                for (Row part : UsageCostCommand.parts(row, query.then(), zone)) {
                    double[] split = shares(columns, part.direct());
                    if (sum(split) <= 0) continue;
                    out.append(String.format(Locale.ROOT, "  %-48s", clip(UsageCostCommand.partLabel(part), 48)));
                    for (double share : split) out.append(String.format(Locale.ROOT, " %11.2f%%", share));
                    out.append('\n');
                }
            }
            if (!any) {
                out.append(charged.isEmpty()
                        ? "  (no requests in this range were charged to this account)\n"
                        : "  (requests were charged to this account, but their model quota rate is not measured yet)\n");
            }
            if (any && anyEarlier) {
                out.append("  * before the window began: a share of the windows then, estimated at this window's rates"
                        + " (no readings then)\n");
            }
            if (any && anyFormula) {
                out.append("  † estimated from the vendor's published plan allowance formula / recorded plan charges\n");
            }
            if (any) {
                String totalSummary = accountTotalLine(accountKey, columns, charged);
                if (!totalSummary.isEmpty()) out.append('\n').append(totalSummary).append('\n');
            }
        }
        if (unknown > 0) {
            out.append('\n').append(unknown).append(" of ").append(entries.size())
                    .append(" requests have no known account and are not attributed.\n");
            String reasons = why(why);
            if (!reasons.isEmpty()) out.append("  ").append(reasons).append('\n');
        }
        if (!inferred(why).isEmpty()) out.append('\n').append(inferred(why)).append('\n');
        return out.toString();
    }

    /**
     * The conversation's usage grouped account → model, for the default {@code /cost} report. A chat
     * and its subagents mix accounts — plans and API keys, different models at different messages —
     * and every account a request in range was charged to gets a section: a subscription shows its
     * current window (the vendor's own %) and each model's estimated share of it; an API key shows
     * each model's dollar cost; tokens show for every model, the one thing measured directly. The
     * right metric per model is inferred from what it was charged to — both when a model spans both.
     * Empty only when there are no requests. {@code readings} must be oldest-first.
     */
    static String conversationBreakdown(List<Entry> entries, List<QuotaReading> readings,
                                        List<QuotaRates.Fit> fits, ZoneId zone) {
        return conversationBreakdown(entries, readings, fits, zone, ClaudeAccountBackfill.Tally.NONE);
    }

    static String conversationBreakdown(List<Entry> entries, List<QuotaReading> readings,
                                        List<QuotaRates.Fit> fits, ZoneId zone,
                                        ClaudeAccountBackfill.Tally why) {
        return conversationBreakdown(entries, readings, fits, zone, why, null, null, List.of(), null);
    }

    /**
     * As above, and under each fitted window a line that says what the model shares below cover: the
     * report's requests ({@code from} → {@code to}), and the same scope's requests since the window
     * began. A report shorter than the window (today vs a 7-day window) otherwise reads as the week.
     * {@code history} is the same scope (project, session, filters) from {@code historyFrom}; the
     * since-figure is left out when the window began before that or its length is not in its label.
     */
    static String conversationBreakdown(List<Entry> entries, List<QuotaReading> readings,
                                        List<QuotaRates.Fit> fits, ZoneId zone,
                                        ClaudeAccountBackfill.Tally why, Instant from, Instant to,
                                        List<Entry> history, Instant historyFrom) {
        return conversationBreakdown(entries, readings, fits, zone, why, from, to, history, historyFrom, PlanAllowances.NONE);
    }

    /**
     * As above; a plan key's window that no fit measures shows each model's share by the vendor's
     * published formula ({@link PlanAllowances}), marked {@code (formula)}.
     */
    static String conversationBreakdown(List<Entry> entries, List<QuotaReading> readings,
                                        List<QuotaRates.Fit> fits, ZoneId zone,
                                        ClaudeAccountBackfill.Tally why, Instant from, Instant to,
                                        List<Entry> history, Instant historyFrom, PlanAllowances allowances) {
        if (entries.isEmpty()) return "";
        Map<String, QuotaReading> latest = new LinkedHashMap<>();
        for (QuotaReading reading : readings) {
            if (reading.account() != null && !reading.windows().isEmpty()) latest.put(reading.account(), reading);
        }
        Map<String, List<QuotaRates.Fit>> fitsByAccount = byAccount(fits);
        Map<String, List<Entry>> byAccount = new LinkedHashMap<>();
        for (Entry entry : entries) {
            String account = QuotaRates.account(entry);
            byAccount.computeIfAbsent(account == null ? "" : account, a -> new ArrayList<>()).add(entry);
        }
        List<String> accounts = new ArrayList<>(byAccount.keySet());
        accounts.sort(Comparator.comparingLong((String a) -> tokensOf(byAccount.get(a))).reversed());
        StringBuilder out = new StringBuilder();
        for (String account : accounts) {
            List<Entry> accountEntries = byAccount.get(account);
            QuotaReading reading = latest.get(account);
            // A vendor quota window means a plan (a Z.AI coding-plan key included), and so does a key
            // on a vendor whose plans have windows before any reading of it; only another API key is
            // charged per token, so only its requests show dollars.
            boolean planKey = reading == null && UsageAccounts.isPlanKey(account);
            boolean perToken = reading == null && !account.isEmpty() && UsageAccounts.isKey(account) && !planKey;
            String type = reading != null ? "subscription"
                    : planKey ? "plan key · no quota reading of it yet, so its share of the allowance is not measured"
                    : perToken ? "API key · charged per token"
                    : account.isEmpty() ? "unattributed" : "no quota window read";
            if (out.length() > 0) out.append('\n');
            out.append(account.isEmpty() ? "Unattributed" : UsageAccounts.label(account));
            if (reading != null && reading.plan() != null) out.append(" · plan ").append(reading.plan());
            out.append("  (").append(type).append(")\n");
            if (account.isEmpty() && !why(why).isEmpty()) out.append("  ").append(why(why)).append('\n');
            List<QuotaRates.Fit> enough = fitsByAccount.getOrDefault(account, List.of())
                    .stream().filter(QuotaRates.Fit::enough).toList();
            // Each window no fit measures, by the vendor's own formula, window by window as the vendor runs it.
            Map<String, List<Usage>> byFormula = new LinkedHashMap<>();
            if (reading != null && allowances.covers(account)) {
                for (QuotaReading.Window window : reading.windows()) {
                    if (enough.stream().anyMatch(fit -> fit.window().equals(window.id()))) continue;
                    List<Usage> used = formulaWindows(allowances, account, reading.plan(), window, reading.at(), accountEntries);
                    if (!used.isEmpty()) byFormula.put(window.id(), used);
                }
            }
            if (reading != null) {
                for (QuotaReading.Window window : reading.windows()) {
                    out.append(String.format(Locale.ROOT, "  %-10s %3.0f%% used", shortWindow(window.id()), window.usedPercent()));
                    if (window.resetsAt() != null) {
                        out.append(" · resets ").append(MINUTE.format(QuotaRates.resetsAt(window.resetsAt()).atZone(zone)));
                    }
                    out.append('\n');
                    QuotaRates.Fit fit = enough.stream().filter(f -> f.window().equals(window.id())).findFirst().orElse(null);
                    if (fit != null && from != null && to != null) {
                        out.append(windowLines(fit, window, accountEntries, from, to, history, historyFrom, zone));
                    }
                    List<Usage> used = byFormula.get(window.id());
                    if (used != null) {
                        out.append(formulaWindowLines(used, allowances.starts(account, window.id()), zone));
                    }
                }
            }
            Map<String, List<Entry>> byModel = new LinkedHashMap<>();
            for (Entry entry : accountEntries) {
                byModel.computeIfAbsent(entry.model() == null ? "(unknown model)" : entry.model(),
                        m -> new ArrayList<>()).add(entry);
            }
            List<String> models = new ArrayList<>(byModel.keySet());
            models.sort(Comparator.comparingLong((String m) -> tokensOf(byModel.get(m))).reversed());
            for (String model : models) {
                List<Entry> modelEntries = byModel.get(model);
                long tokens = tokensOf(modelEntries);
                double usd = modelEntries.stream().filter(e -> e.costUsd() != null).mapToDouble(Entry::costUsd).sum();
                StringBuilder quota = new StringBuilder();
                for (QuotaRates.Fit fit : enough) {
                    // This window's period, then the windows before it: never one sum across windows.
                    Split split = Split.of(windowOf(reading, fit.window()), accountEntries, reading == null ? null : reading.at());
                    double current = share(fit, modelEntries, split::current);
                    double earlier = share(fit, modelEntries, split::earlier);
                    if (current > 0) {
                        if (quota.length() > 0) quota.append(" · ");
                        quota.append(String.format(Locale.ROOT, "%s %.2f%%", shortWindow(fit.window()), current));
                    }
                    if (earlier > 0) {
                        if (quota.length() > 0) quota.append(" · ");
                        quota.append(String.format(Locale.ROOT, "%s %s %.2f%% (est.)",
                                split.earlierWindows() == 1 ? "previous" : "earlier", shortWindow(fit.window()), earlier));
                    }
                }
                // A window no fit measures: the model's share of each window by the vendor's formula.
                boolean priced = false;
                for (Map.Entry<String, List<Usage>> formula : byFormula.entrySet()) {
                    // A share of only the requests the formula can price would understate the model's.
                    if (modelEntries.stream().anyMatch(e -> Double.isNaN(
                            allowances.percent(account, reading.plan(), formula.getKey(), e)))) continue;
                    String shares = formulaShares(formula.getValue(), model, formula.getKey(),
                            allowances.starts(account, formula.getKey()), zone);
                    if (shares.isEmpty()) continue;
                    priced = true;
                    if (quota.length() > 0) quota.append(" · ");
                    quota.append(shares);
                }
                // A model the fit has no measured rate for: its share is unknown, not zero.
                boolean unmeasured = !priced && enough.stream().anyMatch(fit -> modelEntries.stream().anyMatch(fit::unmeasured));
                if (unmeasured) {
                    if (quota.length() > 0) quota.append(" · ");
                    quota.append("quota not measured yet");
                } else if (!perToken && quota.length() > 0) {
                    String roleSplit = modelRoleSplit(modelEntries, reading, enough);
                    if (!roleSplit.isEmpty()) quota.append(" · ").append(roleSplit);
                }
                out.append(String.format(Locale.ROOT, "    %-34s %8s tok", clip(model, 34), compact(tokens)));
                if (quota.length() > 0) out.append("   ").append(quota);
                if (perToken && usd > 0) out.append(String.format(Locale.ROOT, "   $%.2f", usd));
                out.append('\n');
            }
        }
        if (!inferred(why).isEmpty()) out.append('\n').append(inferred(why)).append('\n');
        return out.toString();
    }

    /** Windows listed per account and window before the rest are summarized. */
    static final int WINDOWS_LISTED = 8;

    /**
     * One window the account's requests ran in, by the vendor's formula: when it ran, whether the
     * reading is in it, the account's percent of it and each model's. A sliding window is the one
     * ending at a moment: the {@code current} one ends at the reading, an earlier one is the busiest.
     */
    record Usage(Instant start, Instant end, boolean current, double percent, Map<String, Double> byModel, String plan,
                 int requests, int estimated) {
        Usage(Instant start, Instant end, boolean current, double percent, Map<String, Double> byModel) {
            this(start, end, current, percent, byModel, null, 0, 0);
        }

        boolean pastTheLimit() {
            return percent > 100;
        }

        /** This window cut to the stretch {@code [from, to)} that {@code plan} ran; only the last stretch's can be current. */
        Usage within(Instant from, Instant to, boolean last, String plan) {
            Instant begins = from != null && start.isBefore(from) ? from : start;
            Instant ends = to != null && end.isAfter(to) ? to : end;
            return new Usage(begins, ends, last && current, percent, byModel, plan, requests, estimated);
        }

        /** With how many of its requests there are, and how many of them the published formula priced. */
        Usage counted(int requests, int estimated) {
            return new Usage(start, end, current, percent, byModel, plan, requests, estimated);
        }

        /** What the percent rests on: the vendor's own charges, the published formula, or both. */
        String basis() {
            return estimated == 0 ? "charged" : estimated >= requests ? "formula" : "charged + formula";
        }
    }

    /**
     * The windows {@code window} ran in over {@code entries}, oldest first, as the vendor runs it
     * ({@link PlanAllowances#starts}): fixed windows step back (and forward) from the reading's reset
     * — an unknown reset is bounded by the reading, which a window cannot have begun more than one
     * length before; first-use windows open at the first request while none is open; for a sliding
     * window, the busiest one before the current, and the current one ending at the reading. A change
     * of plan ({@link PlanAllowances#changes}) starts every window afresh: each stretch between changes
     * runs its own windows, priced on its own plan. A request the vendor journaled its own charge for
     * counts that; the rest are the formula's estimate, and each window counts them. Requests neither
     * can price are left out. Empty when none can be priced.
     */
    static List<Usage> formulaWindows(PlanAllowances allowances, String account, String plan,
                                      QuotaReading.Window window, Instant readAt, List<Entry> entries) {
        Duration length = QuotaRates.length(window.id());
        if (length == null || length.isZero()) return List.of();
        List<Entry> priced = new ArrayList<>();
        List<Double> percents = new ArrayList<>();
        for (Entry entry : entries.stream().sorted(Comparator.comparing(Entry::at)).toList()) {
            double percent = allowances.percent(account, plan, window.id(), entry);
            if (Double.isNaN(percent)) continue;
            priced.add(entry);
            percents.add(percent);
        }
        if (priced.isEmpty()) return List.of();
        PlanAllowances.Starts starts = allowances.starts(account, window.id());
        List<Instant> changes = allowances.changes(account);
        List<Usage> out = new ArrayList<>();
        int from = 0;
        for (int stretch = 0; stretch <= changes.size(); stretch++) {
            Instant begins = stretch == 0 ? null : changes.get(stretch - 1);
            Instant ends = stretch == changes.size() ? null : changes.get(stretch);
            int to = from;
            while (to < priced.size() && (ends == null || priced.get(to).at().isBefore(ends))) to++;
            if (to == from) continue;
            boolean last = ends == null;
            List<Entry> runs = priced.subList(from, to);
            List<Double> shares = percents.subList(from, to);
            List<Usage> windows = switch (starts) {
                case FIRST_USE -> firstUse(runs, shares, length, last ? readAt : null);
                case SLIDING -> sliding(runs, shares, length, last ? readAt : null);
                case FIXED -> fixed(runs, shares, window, length, readAt);
            };
            String on = changes.isEmpty() ? null : allowances.planAt(account, plan, runs.get(0).at());
            for (Usage usage : windows) out.add(usage.within(begins, ends, last, on));
            from = to;
        }
        List<Usage> counted = new ArrayList<>(out.size());
        for (Usage usage : out) {
            int requests = 0, estimated = 0;
            for (Entry entry : priced) {
                Instant at = entry.at();
                boolean in = !at.isBefore(usage.start())
                        && (at.isBefore(usage.end()) || starts == PlanAllowances.Starts.SLIDING && at.equals(usage.end()));
                if (!in) continue;
                requests++;
                if (!allowances.charged(account, window.id(), entry)) estimated++;
            }
            counted.add(usage.counted(requests, estimated));
        }
        return counted;
    }

    private static String modelOf(Entry entry) {
        return entry.model() == null ? "(unknown model)" : entry.model();
    }

    private static List<Usage> firstUse(List<Entry> sorted, List<Double> percents, Duration length, Instant readAt) {
        List<Usage> out = new ArrayList<>();
        Instant start = null;
        Instant end = null;
        double sum = 0;
        Map<String, Double> models = new LinkedHashMap<>();
        for (int i = 0; i < sorted.size(); i++) {
            Instant at = sorted.get(i).at();
            if (end == null || !at.isBefore(end)) {
                if (start != null) out.add(usage(start, end, readAt, sum, models));
                start = at;
                end = at.plus(length);
                sum = 0;
                models = new LinkedHashMap<>();
            }
            sum += percents.get(i);
            models.merge(modelOf(sorted.get(i)), percents.get(i), Double::sum);
        }
        out.add(usage(start, end, readAt, sum, models));
        return out;
    }

    private static Usage usage(Instant start, Instant end, Instant readAt, double sum, Map<String, Double> models) {
        boolean current = readAt != null && !readAt.isBefore(start) && readAt.isBefore(end);
        return new Usage(start, end, current, sum, Map.copyOf(models));
    }

    private static List<Usage> sliding(List<Entry> sorted, List<Double> percents, Duration length, Instant readAt) {
        // The busiest window ending at a request entirely before the current one, by a running sum.
        Instant currentFrom = readAt == null ? null : readAt.minus(length);
        int bestEnd = -1;
        int bestStart = 0;
        double best = -1;
        double sum = 0;
        int first = 0;
        for (int i = 0; i < sorted.size(); i++) {
            Instant at = sorted.get(i).at();
            if (currentFrom != null && at.isAfter(currentFrom)) break;
            sum += percents.get(i);
            while (!sorted.get(first).at().isAfter(at.minus(length))) sum -= percents.get(first++);
            if (sum > best) {
                best = sum;
                bestEnd = i;
                bestStart = first;
            }
        }
        List<Usage> out = new ArrayList<>();
        if (bestEnd >= 0) out.add(window(sorted, percents, bestStart, bestEnd + 1,
                sorted.get(bestEnd).at().minus(length), sorted.get(bestEnd).at(), false));
        if (readAt != null) {
            int from = 0;
            while (from < sorted.size() && !sorted.get(from).at().isAfter(currentFrom)) from++;
            int to = from;
            while (to < sorted.size() && !sorted.get(to).at().isAfter(readAt)) to++;
            if (to > from) out.add(window(sorted, percents, from, to, currentFrom, readAt, true));
        }
        return out;
    }

    private static Usage window(List<Entry> sorted, List<Double> percents, int from, int to,
                                Instant start, Instant end, boolean current) {
        double sum = 0;
        Map<String, Double> models = new LinkedHashMap<>();
        for (int i = from; i < to; i++) {
            sum += percents.get(i);
            models.merge(modelOf(sorted.get(i)), percents.get(i), Double::sum);
        }
        return new Usage(start, end, current, sum, Map.copyOf(models));
    }

    private static List<Usage> fixed(List<Entry> sorted, List<Double> percents, QuotaReading.Window window,
                                     Duration length, Instant readAt) {
        Instant reset = began(window);
        Instant began = reset != null ? reset : readAt == null ? null : readAt.minus(length);
        if (began == null) return List.of();
        String period = QuotaRates.period(window.id());
        boolean months = period != null && period.endsWith("M");
        Map<Instant, Integer> index = new LinkedHashMap<>();
        List<Instant> starts = new ArrayList<>();
        List<Double> sums = new ArrayList<>();
        List<Map<String, Double>> models = new ArrayList<>();
        Instant start = began;
        for (int i = 0; i < sorted.size(); i++) {
            Instant at = sorted.get(i).at();
            while (at.isBefore(start)) start = step(start, length, months, -1);
            while (!at.isBefore(step(start, length, months, 1))) start = step(start, length, months, 1);
            Integer at_ = index.get(start);
            if (at_ == null) {
                at_ = starts.size();
                index.put(start, at_);
                starts.add(start);
                sums.add(0.0);
                models.add(new LinkedHashMap<>());
            }
            sums.set(at_, sums.get(at_) + percents.get(i));
            models.get(at_).merge(modelOf(sorted.get(i)), percents.get(i), Double::sum);
        }
        List<Usage> out = new ArrayList<>();
        for (int k = 0; k < starts.size(); k++) {
            Instant from = starts.get(k);
            out.add(new Usage(from, step(from, length, months, 1), from.equals(began), sums.get(k), Map.copyOf(models.get(k))));
        }
        return out;
    }

    private static Instant step(Instant start, Duration length, boolean months, int by) {
        return months ? start.atOffset(ZoneOffset.UTC).plusMonths(by).toInstant() : start.plus(length.multipliedBy(by));
    }

    /**
     * The account's windows under the vendor's window line: for a sliding window, the last stretch
     * and the busiest; else each window with use, newest last, the oldest summarized past
     * {@link #WINDOWS_LISTED}, each flagged when the formula puts it past the plan's limit (the plan
     * counts no more: the rest was refused, or paid apart as extra usage).
     */
    static String formulaWindowLines(List<Usage> used, PlanAllowances.Starts starts, ZoneId zone) {
        String indent = String.format(Locale.ROOT, "  %-10s ", "");
        StringBuilder out = new StringBuilder();
        int requests = used.stream().mapToInt(Usage::requests).sum();
        int estimated = used.stream().mapToInt(Usage::estimated).sum();
        String by = estimated == 0 ? "by charge" : estimated >= requests ? "by formula" : "by charge + formula";
        String note = estimated == 0 ? "" : String.format(Locale.ROOT,
                " · %,d request%s priced by the published formula: the vendor's own charge was not recorded",
                estimated, estimated == 1 ? "" : "s");
        if (starts == PlanAllowances.Starts.SLIDING) {
            out.append(indent).append(by).append(':');
            String sep = " ";
            for (Usage usage : used) {
                out.append(sep).append(String.format(Locale.ROOT, "%s %.2f%%%s (%s → %s)%s",
                        usage.current() ? "now" : "busiest", usage.percent(), usage.plan() == null ? "" : " of " + usage.plan(),
                        MINUTE.format(usage.start().atZone(zone)),
                        MINUTE.format(usage.end().atZone(zone)), usage.pastTheLimit() ? " past the limit" : ""));
                sep = " · ";
            }
            return out.append(note).append('\n').toString();
        }
        long over = used.stream().filter(Usage::pastTheLimit).count();
        out.append(indent).append(String.format(Locale.ROOT, "%s: %d window%s with use%s%s%n", by, used.size(),
                used.size() == 1 ? "" : "s", over == 0 ? "" : ", " + over + " past the limit", note));
        int skipped = Math.max(0, used.size() - WINDOWS_LISTED);
        if (skipped > 0) {
            Usage busiest = used.subList(0, skipped).stream().max(Comparator.comparingDouble(Usage::percent)).orElseThrow();
            out.append(indent).append(String.format(Locale.ROOT, "  … %d earlier, the busiest %.2f%% from %s%n", skipped,
                    busiest.percent(), MINUTE.format(busiest.start().atZone(zone))));
        }
        for (Usage usage : used.subList(skipped, used.size())) {
            out.append(indent).append(String.format(Locale.ROOT, "  %s → %s  %8.2f%%%s%s%s%n",
                    MINUTE.format(usage.start().atZone(zone)), MINUTE.format(usage.end().atZone(zone)), usage.percent(),
                    usage.plan() == null ? "" : " of " + usage.plan(),
                    usage.pastTheLimit() ? "  past the limit" : "", usage.current() ? "  (now)" : ""));
        }
        return out.toString();
    }

    /**
     * {@code model}'s share of the window it is in now and of its busiest earlier window (the
     * {@code previous} one when a fixed window has just one before), by the formula; each flagged
     * when that whole window went past the limit. Empty when the model has no priced use.
     */
    static String formulaShares(List<Usage> used, String model, String windowId, PlanAllowances.Starts starts, ZoneId zone) {
        String name = shortWindow(windowId);
        StringBuilder out = new StringBuilder();
        Usage now = used.stream().filter(Usage::current).findFirst().orElse(null);
        double current = now == null ? 0 : now.byModel().getOrDefault(model, 0.0);
        if (current > 0) {
            out.append(String.format(Locale.ROOT, "%s %.2f%% (%s%s)", name, current, now.basis(),
                    now.pastTheLimit() ? ", past the limit" : ""));
        }
        List<Usage> earlier = used.stream().filter(u -> !u.current() && u.byModel().getOrDefault(model, 0.0) > 0).toList();
        if (!earlier.isEmpty()) {
            Usage busiest = earlier.stream().max(Comparator.comparingDouble(u -> u.byModel().get(model))).orElseThrow();
            boolean previous = starts == PlanAllowances.Starts.FIXED && earlier.size() == 1
                    && (now == null || busiest.end().equals(now.start()));
            if (out.length() > 0) out.append(" · ");
            out.append(String.format(Locale.ROOT, "%s %s %.2f%% (%s%s%s)", previous ? "previous" : "busiest", name,
                    busiest.byModel().get(model), busiest.basis(),
                    previous ? "" : ", " + MINUTE.format(busiest.start().atZone(zone)),
                    busiest.pastTheLimit() ? ", past the limit" : ""));
        }
        return out.toString();
    }

    private static double share(QuotaRates.Fit fit, List<Entry> entries) {
        return share(fit, entries, entry -> true);
    }

    private static double share(QuotaRates.Fit fit, List<Entry> entries, Predicate<Entry> in) {
        double share = 0;
        for (Entry entry : entries) if (in.test(entry)) share += fit.percentOf(entry);
        return share;
    }

    /**
     * What a window's shares cover: this window so far (the same scope since it began), the part of it
     * in this report, and — when the report reaches back before the window began — the windows before,
     * estimated at this window's rates since no readings were taken then. A window whose start is not
     * in its label gets the report's share alone.
     */
    private static String windowLines(QuotaRates.Fit fit, QuotaReading.Window window, List<Entry> entries,
                                      Instant from, Instant to, List<Entry> history, Instant historyFrom, ZoneId zone) {
        String indent = String.format(Locale.ROOT, "  %-10s ", "");
        Instant began = began(window);
        if (began == null) {
            String role = windowRoleSuffix(fit, entries, e -> true);
            return String.format(Locale.ROOT, "%s%.2f%% this report (%s → %s)%s%n", indent, share(fit, entries),
                    MINUTE.format(from.atZone(zone)), MINUTE.format(to.atZone(zone)), role);
        }
        Split split = Split.of(window, entries);
        StringBuilder out = new StringBuilder(indent);
        boolean sinceKnown = historyFrom != null && !began.isBefore(historyFrom);
        if (sinceKnown) {
            List<Entry> since = history.stream().filter(e -> !e.at().isBefore(began) && e.at().isBefore(to)).toList();
            out.append(String.format(Locale.ROOT, "%.2f%% this window so far (since %s)", share(fit, since),
                    MINUTE.format(began.atZone(zone))));
        }
        if (from.isAfter(began) || !sinceKnown) {
            if (sinceKnown) out.append(" · ");
            Instant partFrom = from.isAfter(began) ? from : began;
            out.append(String.format(Locale.ROOT, "%.2f%% of it in this report (%s → %s)", share(fit, entries, split::current),
                    MINUTE.format(partFrom.atZone(zone)), MINUTE.format(to.atZone(zone))));
        }
        out.append(windowRoleSuffix(fit, entries, split::current));
        out.append('\n');
        if (split.hasEarlier()) {
            Instant earlierFrom = from.isAfter(split.earliest()) ? from : split.earliest();
            out.append(String.format(Locale.ROOT, "%s%.2f%% %s (%s → %s), estimated at this window's rates: no readings then%n",
                    indent, share(fit, entries, split::earlier),
                    split.earlierWindows() == 1 ? "of the previous window"
                            : "across the " + split.earlierWindows() + " windows before (summed)",
                    MINUTE.format(earlierFrom.atZone(zone)), MINUTE.format(began.atZone(zone))));
        }
        return out.toString();
    }

    private static String windowRoleSuffix(QuotaRates.Fit fit, List<Entry> entries, Predicate<Entry> in) {
        List<Entry> subs = entries.stream().filter(e -> e.subagent() && in.test(e)).toList();
        if (subs.isEmpty()) return "";
        double subShare = share(fit, subs);
        if (subShare <= 0) return "";
        double mainShare = share(fit, entries, e -> !e.subagent() && in.test(e));
        long runs = subs.stream().map(Entry::sessionId).distinct().count();
        String runLabel = runs + (runs == 1 ? " run" : " runs");
        if (mainShare <= 0) return String.format(Locale.ROOT, " (subagents %s)", runLabel);
        return String.format(Locale.ROOT, " (main %.2f%% · subagents %.2f%%, %s)", mainShare, subShare, runLabel);
    }

    /** Main vs subagent split suffix for a model line in {@link #conversationBreakdown}; empty when no subagents ran it. */
    private static String modelRoleSplit(List<Entry> modelEntries, QuotaReading reading, List<QuotaRates.Fit> enough) {
        List<Entry> subs = modelEntries.stream().filter(Entry::subagent).toList();
        if (subs.isEmpty()) return "";
        List<Entry> main = modelEntries.stream().filter(e -> !e.subagent()).toList();
        long runs = subs.stream().map(Entry::sessionId).distinct().count();
        String runLabel = runs + (runs == 1 ? " run" : " runs");
        if (main.isEmpty()) return "subagents (" + runLabel + ")";
        // Prefer the longest fitted window that measures this model; fall back to token split.
        QuotaRates.Fit primary = null;
        Duration longest = Duration.ZERO;
        for (QuotaRates.Fit fit : enough) {
            if (share(fit, modelEntries) <= 0) continue;
            Duration len = QuotaRates.length(fit.window());
            Duration span = len == null ? Duration.ZERO : len;
            if (primary == null || span.compareTo(longest) > 0) {
                primary = fit;
                longest = span;
            }
        }
        if (primary != null) {
            Split split = Split.of(windowOf(reading, primary.window()), modelEntries, reading == null ? null : reading.at());
            double mainCur = share(primary, main, split::current);
            double subCur = share(primary, subs, split::current);
            if (mainCur + subCur > 0) {
                return String.format(Locale.ROOT, "main %.2f%% · subagents %.2f%% (%s)", mainCur, subCur, runLabel);
            }
            double mainAll = share(primary, main);
            double subAll = share(primary, subs);
            if (mainAll + subAll > 0) {
                return String.format(Locale.ROOT, "main %.2f%% · subagents %.2f%% (%s)", mainAll, subAll, runLabel);
            }
        }
        return "main " + compact(tokensOf(main)) + " · subagents " + compact(tokensOf(subs)) + " (" + runLabel + ")";
    }

    /** {@code id}'s window in {@code reading}; null when the reading is missing or lacks it. */
    static QuotaReading.Window windowOf(QuotaReading reading, String id) {
        if (reading == null) return null;
        return reading.windows().stream().filter(w -> w.id().equals(id)).findFirst().orElse(null);
    }

    /**
     * How a window's shares split in time: its current period runs from {@code began}; entries before it
     * fall in the {@code earlierWindows} windows back to {@code earliest}, whose shares are estimates.
     * An unknown start (no window, or no length in its label) puts every entry in the current period.
     */
    record Split(Instant began, Instant earliest, int earlierWindows) {
        static Split of(QuotaReading.Window window, List<Entry> entries) {
            return of(window, entries, null);
        }

        /**
         * As above; a window that names its length but not its reset (Z.AI's rolling 5 hours) began no
         * earlier than one length before {@code readAt}, the reading it was seen in, so a request older
         * than that is in an earlier window, never this one.
         */
        static Split of(QuotaReading.Window window, List<Entry> entries, Instant readAt) {
            Instant reset = window == null ? null : UsageQuotaReport.began(window);
            Duration length = window == null ? null : QuotaRates.length(window.id());
            Instant began = reset == null && readAt != null && length != null && !length.isZero()
                    ? readAt.minus(length) : reset;
            if (began == null || length == null || length.isZero()) return new Split(null, null, 0);
            Instant earliest = entries.stream().map(Entry::at).filter(at -> at.isBefore(began))
                    .min(Comparator.naturalOrder()).orElse(null);
            if (earliest == null) return new Split(began, null, 0);
            Instant start = began;
            int windows = 0;
            while (earliest.isBefore(start)) {
                start = start.minus(length);
                windows++;
            }
            return new Split(began, start, windows);
        }

        boolean current(Entry entry) {
            return began == null || !entry.at().isBefore(began);
        }

        boolean earlier(Entry entry) {
            return began != null && entry.at().isBefore(began);
        }

        boolean hasEarlier() {
            return earlierWindows > 0;
        }
    }

    /** One share column of the per-row table: a fit or formula window, the entries it counts, its header. */
    private record Column(QuotaRates.Fit fit, PlanAllowances allowances, String account, String plan, String windowId,
                          QuotaReading.Window latestWindow, Predicate<Entry> in, String label, boolean earlier) {
        static Column fitted(QuotaRates.Fit fit, QuotaReading.Window latestWindow, Predicate<Entry> in,
                             String label, boolean earlier) {
            return new Column(fit, null, fit.account(), fit.plan(), fit.window(), latestWindow, in, label, earlier);
        }

        static Column formula(PlanAllowances allowances, String account, String plan, QuotaReading.Window latestWindow,
                              Predicate<Entry> in, String label, boolean earlier) {
            return new Column(null, allowances, account, plan, latestWindow.id(), latestWindow, in, label, earlier);
        }

        double share(List<Entry> entries) {
            if (fit != null) return UsageQuotaReport.share(fit, entries, in);
            double total = 0;
            for (Entry entry : entries) {
                if (!in.test(entry) || !account.equals(QuotaRates.account(entry))) continue;
                double p = allowances.percent(account, plan, windowId, entry);
                if (!Double.isNaN(p)) total += p;
            }
            return total;
        }
    }

    /**
     * One-line summary of the selected scope's total contribution to each current window of
     * {@code account}, split main vs subagents when subagents ran, beside the vendor's latest %.
     */
    private static String accountTotalLine(String account, List<Column> columns, List<Entry> charged) {
        List<Entry> main = charged.stream().filter(e -> !e.subagent()).toList();
        List<Entry> subs = charged.stream().filter(Entry::subagent).toList();
        StringBuilder parts = new StringBuilder();
        for (Column column : columns) {
            if (column.earlier()) continue;
            double total = column.share(charged);
            double mainShare = column.share(main);
            double subShare = column.share(subs);
            if (total <= 0 && column.latestWindow() == null) continue;
            if (parts.length() > 0) parts.append(" · ");
            parts.append(shortWindow(column.windowId())).append(' ')
                    .append(String.format(Locale.ROOT, "%.2f%%", total));
            List<String> details = new ArrayList<>();
            if (subShare > 0) {
                long runs = subs.stream().filter(column.in()).map(Entry::sessionId).distinct().count();
                String runLabel = runs + (runs == 1 ? " run" : " runs");
                if (mainShare > 0) {
                    details.add(String.format(Locale.ROOT, "main %.2f%%, subagents %.2f%% across %s",
                            mainShare, subShare, runLabel));
                } else {
                    details.add("subagents only across " + runLabel);
                }
            }
            if (column.latestWindow() != null) {
                details.add(String.format(Locale.ROOT, "vendor latest %.0f%% used", column.latestWindow().usedPercent()));
            }
            if (!details.isEmpty()) parts.append(" (").append(String.join("; ", details)).append(')');
        }
        return parts.isEmpty() ? "" : "Total for " + UsageAccounts.label(account) + ": " + parts;
    }

    /** When {@code window} began: its reset less its length ({@code 7-day window}); null when either is unknown. */
    static Instant began(QuotaReading.Window window) {
        return QuotaRates.began(window.id(), window.resetsAt());
    }

    private static long tokensOf(List<Entry> entries) {
        return UsageCostSummary.of(entries).totalTokens();
    }

    private static String json(Query query, Instant fitFrom, List<QuotaReading> readings, List<QuotaRates.Fit> fits,
                               List<Entry> entries, ClaudeAccountBackfill.Tally why, ZoneId zone,
                               PlanAllowances allowances) {
        ObjectNode root = JsonUtils.standardMapper().createObjectNode();
        root.put("from", query.from().toString());
        root.put("to", query.to().toString());
        root.put("fitFrom", fitFrom.toString());
        root.put("readings", readings.size());
        if (!readings.isEmpty()) {
            root.put("firstReading", readings.get(0).at().toString());
            root.put("lastReading", readings.get(readings.size() - 1).at().toString());
        }
        Map<String, QuotaReading> latest = new LinkedHashMap<>();
        for (QuotaReading reading : readings) {
            if (reading.account() != null && !reading.windows().isEmpty()) latest.put(reading.account(), reading);
        }
        List<Row> rowsByQuery = UsageCostCommand.rows(entries, query.by(), zone);
        ArrayNode windows = root.putArray("windows");
        for (QuotaRates.Fit fit : fits) {
            QuotaReading latestReading = latest.get(fit.account());
            QuotaReading.Window latestWindow = windowOf(latestReading, fit.window());
            Instant readAt = latestReading == null ? null : latestReading.at();
            List<Entry> charged = entries.stream().filter(e -> fit.account().equals(QuotaRates.account(e))).toList();
            Split split = Split.of(latestWindow, charged, readAt);
            boolean formulaFallback = !fit.enough() && latestReading != null && latestWindow != null
                    && allowances.covers(fit.account())
                    && charged.stream().anyMatch(e -> !Double.isNaN(
                            allowances.percent(fit.account(), latestReading.plan(), fit.window(), e)));
            ObjectNode w = windows.addObject();
            w.put("account", fit.account());
            w.put("vendor", fit.vendor());
            if (fit.plan() != null) w.put("plan", fit.plan());
            w.put("window", fit.window());
            w.put("intervals", fit.intervals());
            w.put("moving", fit.moving());
            w.put("enough", fit.enough());
            w.put("weighting", formulaFallback ? "formula" : fit.weighting().name().toLowerCase(Locale.ROOT).replace('_', '-'));
            if (fit.r2() != null) w.put("r2", fit.r2());
            w.put("unseenPercentPerHour", fit.unseenPerHour());
            if (latestWindow != null) {
                w.put("latestUsedPercent", latestWindow.usedPercent());
                if (latestWindow.resetsAt() != null) w.put("resetsAt", latestWindow.resetsAt().toString());
            }
            if (split.began() != null) w.put("currentWindowStart", split.began().toString());
            ArrayNode rates = w.putArray("rates");
            for (QuotaRates.Rate rate : fit.rates().values()) {
                ObjectNode r = rates.addObject();
                r.put("model", rate.model());
                r.put("unit", rate.priced() ? "usd" : "million-tokens");
                r.put("percentPerUnit", rate.percentPerUnit());
                if (rate.percentPerUnit() > 0) r.put("unitsPerPercent", rate.unitsPerPercent());
                if (Double.isFinite(rate.tokensPerPercent())) r.put("tokensPerPercent", rate.tokensPerPercent());
                r.put("movingIntervals", rate.movingIntervals());
                if (rate.sharedWith() != null) r.put("sharedWith", rate.sharedWith());
                if (Double.isFinite(rate.stdError())) r.put("stdError", rate.stdError());
                r.put("measured", rate.measured());
            }
            if (fit.enough() || formulaFallback) {
                Column allCol = fit.enough()
                        ? Column.fitted(fit, latestWindow, e -> true, fit.window(), false)
                        : Column.formula(allowances, fit.account(), latestReading.plan(), latestWindow, e -> true, fit.window(), false);
                Column curCol = fit.enough()
                        ? Column.fitted(fit, latestWindow, split::current, fit.window(), false)
                        : Column.formula(allowances, fit.account(), latestReading.plan(), latestWindow, split::current, fit.window(), false);
                Column earCol = fit.enough()
                        ? Column.fitted(fit, latestWindow, split::earlier, fit.window(), true)
                        : Column.formula(allowances, fit.account(), latestReading.plan(), latestWindow, split::earlier, fit.window(), true);
                List<Entry> mainEntries = charged.stream().filter(e -> !e.subagent()).toList();
                List<Entry> subEntries = charged.stream().filter(Entry::subagent).toList();
                w.put("totalPercent", curCol.share(charged));
                w.put("mainPercent", curCol.share(mainEntries));
                w.put("subagentsPercent", curCol.share(subEntries));
                w.put("subagentRuns", subEntries.stream().filter(split::current).map(Entry::sessionId).distinct().count());
                if (split.hasEarlier()) w.put("totalEarlierPercent", earCol.share(charged));
                ArrayNode rows = w.putArray("rows");
                for (Row row : rowsByQuery) {
                    double own = allCol.share(row.direct());
                    double sub = allCol.share(row.subagents());
                    if (own + sub <= 0) continue;
                    ObjectNode r = rows.addObject();
                    r.put("key", row.key());
                    r.put("label", row.label());
                    r.put("percent", own);
                    r.put("subagentPercent", sub);
                    r.put("currentPercent", curCol.share(row.direct()));
                    r.put("currentSubagentPercent", curCol.share(row.subagents()));
                    if (split.hasEarlier()) {
                        r.put("earlierPercent", earCol.share(row.direct()));
                        r.put("earlierSubagentPercent", earCol.share(row.subagents()));
                    }
                    if (row.subagents().isEmpty()) {
                        List<Entry> rowSubs = row.direct().stream().filter(Entry::subagent).toList();
                        if (!rowSubs.isEmpty()) {
                            List<Entry> rowMain = row.direct().stream().filter(e -> !e.subagent()).toList();
                            r.put("mainPercent", curCol.share(rowMain));
                            r.put("delegatedSubagentPercent", curCol.share(rowSubs));
                            r.put("subagentRuns", rowSubs.stream().filter(split::current).map(Entry::sessionId).distinct().count());
                        }
                    }
                    if (query.then() != null) {
                        ArrayNode parts = r.putArray("parts");
                        for (Row part : UsageCostCommand.parts(row, query.then(), zone)) {
                            double partShare = allCol.share(part.direct());
                            if (partShare <= 0) continue;
                            ObjectNode p = parts.addObject();
                            p.put("key", part.key());
                            p.put("percent", partShare);
                            p.put("currentPercent", curCol.share(part.direct()));
                            if (split.hasEarlier()) p.put("earlierPercent", earCol.share(part.direct()));
                        }
                    }
                }
            }
        }
        root.put("unattributedRequests", entries.stream().filter(e -> QuotaRates.account(e) == null).count());
        ObjectNode reasons = root.putObject("unattributedReasons");
        if (why != null) why.misses().forEach((miss, count) -> reasons.put(miss.name().toLowerCase(Locale.ROOT), count));
        root.put("inferredClaudeAccountRequests", why == null ? 0 : why.inferred());
        root.put("pinnedAccountRequests", why == null ? 0 : why.pinned());
        try {
            return JsonUtils.standardMapper().writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n";
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Map<String, List<QuotaRates.Fit>> byAccount(List<QuotaRates.Fit> fits) {
        Map<String, List<QuotaRates.Fit>> out = new LinkedHashMap<>();
        for (QuotaRates.Fit fit : fits) out.computeIfAbsent(fit.account(), a -> new ArrayList<>()).add(fit);
        return out;
    }

    private static double[] shares(List<Column> columns, List<Entry> entries) {
        double[] out = new double[columns.size()];
        for (int i = 0; i < columns.size(); i++) out[i] = columns.get(i).share(entries);
        return out;
    }

    private static double sum(double[] values) {
        double total = 0;
        for (double v : values) total += v;
        return total;
    }

    static String shortWindow(String window) {
        return window.replace(" window", "");
    }

    /**
     * Concise <=12-char column label for {@code window} in quota share tables, preserving both model
     * pool and period so adjacent columns (e.g. 5-hour vs 1-week) never clip to identical text.
     */
    static String columnWindow(String window) {
        if (window == null || window.isBlank()) return "";
        String stripped = shortWindow(window).strip();
        if (stripped.length() <= 12) return stripped;
        String lower = stripped.toLowerCase(Locale.ROOT);
        String period = compactPeriod(lower);
        String shortPeriod = shortCompactPeriod(lower);
        if (lower.startsWith("gemini ")) return shortPeriod.isEmpty() ? "Gemini" : "Gemini " + shortPeriod;
        if (lower.startsWith("claude and gpt ") || (lower.contains("claude") && lower.contains("gpt"))) {
            return shortPeriod.isEmpty() ? "Claude/GPT" : "C/G " + shortPeriod;
        }
        if (lower.contains("opus")) return shortPeriod.isEmpty() ? "Opus" : "Opus " + shortPeriod;
        if (lower.contains("sonnet")) return shortPeriod.isEmpty() ? "Sonnet" : "Sonnet " + shortPeriod;
        if (!period.isEmpty()) return period;
        return clip(stripped, 10);
    }

    private static String shortCompactPeriod(String lower) {
        String iso = QuotaRates.period(lower);
        if (iso == null) return "";
        if (iso.startsWith("PT") && iso.endsWith("H")) return iso.substring(2, iso.length() - 1) + "h";
        if (iso.startsWith("P") && iso.endsWith("D")) return iso.substring(1, iso.length() - 1) + "d";
        if (iso.startsWith("P") && iso.endsWith("M")) return iso.substring(1, iso.length() - 1) + "mo";
        return "";
    }

    private static String compactPeriod(String lower) {
        String iso = QuotaRates.period(lower);
        if (iso == null) return "";
        if (iso.equals("PT5H")) return "5-hour";
        if (iso.equals("P7D")) return lower.contains("1 week") ? "1-week" : lower.contains("weekly") ? "weekly" : "7-day";
        if (iso.equals("P1M")) return "monthly";
        if (iso.equals("P1D")) return "daily";
        if (iso.startsWith("PT") && iso.endsWith("H")) return iso.substring(2, iso.length() - 1) + "-hour";
        if (iso.startsWith("P") && iso.endsWith("D")) return iso.substring(1, iso.length() - 1) + "-day";
        if (iso.startsWith("P") && iso.endsWith("M")) return iso.substring(1, iso.length() - 1) + "-month";
        return "";
    }

    private static String compact(double value) {
        if (Math.abs(value) >= 1_000_000_000.0) return String.format(Locale.ROOT, "%.1fB", value / 1_000_000_000.0);
        if (Math.abs(value) >= 1_000_000.0) return String.format(Locale.ROOT, "%.1fM", value / 1_000_000.0);
        if (Math.abs(value) >= 1_000.0) return String.format(Locale.ROOT, "%.0fk", value / 1_000.0);
        return String.format(Locale.ROOT, "%.0f", value);
    }

    private static String clip(String value, int max) {
        String plain = value == null ? "" : value.replaceAll("[\\p{Cntrl}]", " ");
        return plain.length() <= max ? plain : plain.substring(0, Math.max(0, max - 1)) + "…";
    }
}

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

import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Token and dollar totals over journaled requests. Only a request charged per token has a dollar
 * cost: one on a plan spends quota (its share is in the quota report), and one whose account is
 * unknown cannot be said to cost anything — both are counted apart ({@link #onPlan},
 * {@link #accountUnknown}) and contribute nothing to dollars. A per-token request whose route no
 * price rule matches is <em>unpriced</em>: also counted apart, never $0. {@link #vendorCompared}
 * counts the requests that carry both a harness estimate and a Kompile price, so the two can be
 * compared on the same requests.
 */
public record UsageCostSummary(long requests, long priced, long input, long output, long cacheRead, long cacheWrite,
                               double totalUsd, double uncachedInputUsd, double newContextWrittenUsd,
                               double carriedContextReReadUsd, double outputUsd,
                               long vendorCompared, double vendorUsd, double kompileComparedUsd,
                               long onPlan, long accountUnknown) {

    /** How a request was billed, as far as the records say. */
    public enum Billing { PER_TOKEN, PLAN, UNKNOWN }

    /** Every request billed per token: the view of a report that does not know accounts. */
    public static final Function<TokenUsageJournal.Entry, Billing> ALL_PER_TOKEN = entry -> Billing.PER_TOKEN;

    /**
     * Per token only for an API key with no vendor quota window; a login (subscription), a key
     * with a quota window (a coding-plan key) or a key on a vendor whose plans have windows
     * ({@link UsageAccounts#isPlanKey}, read or not) is a plan; no recorded account is unknown.
     * {@code planAccounts} are the accounts quota readings show windows for.
     */
    public static Billing billing(TokenUsageJournal.Entry entry, Set<String> planAccounts) {
        String account = entry.detail() == null ? null : entry.detail().account();
        if (account == null) return Billing.UNKNOWN;
        return UsageAccounts.isKey(account) && !planAccounts.contains(account) && !UsageAccounts.isPlanKey(account)
                ? Billing.PER_TOKEN : Billing.PLAN;
    }

    /** Component labels, shared by every report so they read the same everywhere. */
    public static final String UNCACHED_INPUT = "uncached input";
    public static final String NEW_CONTEXT_WRITTEN = "new context written";
    public static final String CARRIED_CONTEXT_RE_READ = "carried context re-read";
    public static final String OUTPUT = "output";
    /** Charges the provider reported as one total (OpenRouter, OpenCode): not split by component. */
    public static final String VENDOR_REPORTED = "reported by vendor, not split";

    public static UsageCostSummary of(Collection<TokenUsageJournal.Entry> entries) {
        return of(entries, ALL_PER_TOKEN);
    }

    public static UsageCostSummary of(Collection<TokenUsageJournal.Entry> entries,
                                      Function<TokenUsageJournal.Entry, Billing> billing) {
        long requests = 0, priced = 0, in = 0, out = 0, read = 0, write = 0, vendorCompared = 0;
        long onPlan = 0, accountUnknown = 0;
        double total = 0, inUsd = 0, writeUsd = 0, readUsd = 0, outUsd = 0, vendorUsd = 0, kompileUsd = 0;
        for (TokenUsageJournal.Entry entry : entries) {
            requests++;
            in += entry.input();
            out += entry.output();
            read += entry.cacheRead();
            write += entry.cacheWrite();
            Billing billed = billing.apply(entry);
            if (billed == Billing.PLAN) {
                onPlan++;
                continue;
            }
            if (billed == Billing.UNKNOWN) {
                accountUnknown++;
                continue;
            }
            ModelPriceCatalog.Cost cost = entry.detail() == null ? null : entry.detail().cost();
            if (cost == null) continue;
            priced++;
            total += cost.totalUsd();
            inUsd += cost.inputUsd();
            writeUsd += cost.cacheWriteUsd();
            readUsd += cost.cacheReadUsd();
            outUsd += cost.outputUsd();
            Double vendor = entry.detail().vendorCostUsd();
            // A reported charge that is the cost compares with nothing.
            if (vendor != null && !cost.vendorReported()) {
                vendorCompared++;
                vendorUsd += vendor;
                kompileUsd += cost.totalUsd();
            }
        }
        return new UsageCostSummary(requests, priced, in, out, read, write, total, inUsd, writeUsd, readUsd,
                outUsd, vendorCompared, vendorUsd, kompileUsd, onPlan, accountUnknown);
    }

    /** Per-token requests no price rule matched. */
    public long unpriced() { return requests - priced - onPlan - accountUnknown; }

    /** Requests that carry no dollar cost because they are not known to be charged per token. */
    public long notPerToken() { return onPlan + accountUnknown; }

    public long totalTokens() { return input + output + cacheRead + cacheWrite; }

    /** Mean dollars per priced request; unpriced requests are not in the denominator. */
    public double meanUsdPerPricedRequest() { return priced == 0 ? 0 : totalUsd / priced; }

    /** The four cost components in report order, as {@code label -> USD}. */
    public Map<String, Double> components() {
        Map<String, Double> parts = new LinkedHashMap<>();
        parts.put(UNCACHED_INPUT, uncachedInputUsd);
        parts.put(NEW_CONTEXT_WRITTEN, newContextWrittenUsd);
        parts.put(CARRIED_CONTEXT_RE_READ, carriedContextReReadUsd);
        parts.put(OUTPUT, outputUsd);
        double unsplit = totalUsd - uncachedInputUsd - newContextWrittenUsd - carriedContextReReadUsd - outputUsd;
        if (unsplit > 1e-9) parts.put(VENDOR_REPORTED, unsplit);
        return parts;
    }

    /** One line naming the components, e.g. {@code uncached input $0.01 · output $0.40}. */
    public String componentsLine() {
        StringBuilder line = new StringBuilder();
        for (Map.Entry<String, Double> part : components().entrySet()) {
            if (line.length() > 0) line.append(" · ");
            line.append(part.getKey()).append(' ').append(usd(part.getValue()));
        }
        return line.toString();
    }

    /** A dollar figure: whole cents normally, four decimals below a cent so small requests stay visible. */
    public static String usd(double value) {
        return Math.abs(value) > 0 && Math.abs(value) < 0.01
                ? String.format(Locale.ROOT, "$%.4f", value)
                : String.format(Locale.ROOT, "$%,.2f", value);
    }

    /** Session-start overhead: each session's first journaled request (system prompt and tool schemas). */
    public record Startup(long sessions, long priced, long tokens, double totalUsd, long notPerToken) {

        /** The first request of every session in {@code entries}; the window's first request when it started mid-session. */
        public static Startup of(Collection<TokenUsageJournal.Entry> entries) {
            return of(entries, ALL_PER_TOKEN);
        }

        public static Startup of(Collection<TokenUsageJournal.Entry> entries,
                                 Function<TokenUsageJournal.Entry, Billing> billing) {
            long priced = 0, tokens = 0, notPerToken = 0;
            double usd = 0;
            List<TokenUsageJournal.Entry> first = firstRequests(entries);
            for (TokenUsageJournal.Entry entry : first) {
                tokens += entry.total();
                if (billing.apply(entry) != Billing.PER_TOKEN) {
                    notPerToken++;
                    continue;
                }
                Double cost = entry.costUsd();
                if (cost == null) continue;
                priced++;
                usd += cost;
            }
            return new Startup(first.size(), priced, tokens, usd, notPerToken);
        }

        /** Each session's first request in {@code entries}. */
        public static List<TokenUsageJournal.Entry> firstRequests(Collection<TokenUsageJournal.Entry> entries) {
            Map<String, TokenUsageJournal.Entry> first = new LinkedHashMap<>();
            for (TokenUsageJournal.Entry entry : entries) {
                first.merge(entry.sessionId(), entry, (kept, next) -> next.at().isBefore(kept.at()) ? next : kept);
            }
            return new ArrayList<>(first.values());
        }

        /** Per-token sessions whose first request no price rule matched. */
        public long unpriced() { return sessions - priced - notPerToken; }

        public double meanUsd() { return priced == 0 ? 0 : totalUsd / priced; }
    }
}

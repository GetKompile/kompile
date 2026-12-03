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

package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.config.SubagentHarnessConfig;

import java.util.Locale;
import java.util.Set;

/**
 * Per-subagent limits (E1) and the enforcement state machine every lane applies between
 * model turns. Four limits feed one machine:
 *
 * <ul>
 *   <li><b>token budget</b> — cumulative billed-equivalent usage;</li>
 *   <li><b>active runtime</b> — time spent inside model turns only (tool execution and
 *       idle waiting do not count), carried across resumes like the token total;</li>
 *   <li><b>session total</b> — the parent session's shared {@link SubagentSessionTally};</li>
 *   <li><b>context ceiling</b> — the last request's context size (compaction relaxes it);</li>
 *   <li><b>cost budget</b> — USD spent on priced requests ({@link #recordRequestCost}); an
 *       unpriced request never moves it.</li>
 * </ul>
 *
 * <ol>
 *   <li><b>NORMAL</b> — every limit below 90%.</li>
 *   <li><b>WARN</b> — any limit at 90%; the next outbound turn carries a reminder to
 *       finalize the report file.</li>
 *   <li><b>CHECKPOINT</b> — any limit at 100%, or a token budget the next request plus the
 *       report would cross (see {@link #recordRequestUsage}) (wind-down): the current turn finishes, all
 *       tool calls are denied except {@code write}, {@code edit}, and {@code progress}
 *       until the run posts its progress report, then it stops cleanly.</li>
 *   <li><b>HARD_STOP</b> — a token, runtime or session limit exceeded by more than the
 *       margin without a posted report; the run stops so the orchestrator knows salvage is
 *       needed.</li>
 * </ol>
 *
 * <p><b>BILLED_EQUIVALENT</b> (default) weighs cached reads at
 * {@link #DEFAULT_CACHE_READ_WEIGHT} to mirror Sonnet-class pricing:
 * {@code input + cache_write + output + 0.1 * cache_read}. <b>RAW</b> sums the raw
 * counters. The state is monotonic: a WARN never downgrades mid-run except through
 * {@link #relaxAfterContextReset()} for a ceiling-only checkpoint.</p>
 */
public final class SubagentBudget {

    public enum Components { BILLED_EQUIVALENT, RAW }

    public enum State { NORMAL, WARN, CHECKPOINT, HARD_STOP }

    /** The limit that moved the session into CHECKPOINT (the first one to cross 100%). */
    public enum Limit { TOKENS, ACTIVE_TIME, SESSION, CONTEXT, COST }

    /** Weights match Sonnet-class pricing; the table is a harness constant, not per-call config. */
    public static final double DEFAULT_CACHE_READ_WEIGHT = 0.1;

    public static final double WARN_FRACTION = 0.9;
    /** Persisted cost unit: the usage snapshot stores micro-dollars as a long. */
    public static final double MICRO_USD_PER_USD = 1_000_000.0;
    /** A misbehaving worker gets limit+15% before the harness stops it outright. */
    public static final double HARD_STOP_MARGIN = 1.15;

    /**
     * Requests the projected stop holds back for finishing: the report post, and the request
     * that answers its tool result.
     */
    public static final int FINALIZE_REQUESTS = 2;
    /** The least new content (tool results, output) a projected request is assumed to add. */
    public static final long MIN_NEW_CONTENT_TOKENS = 2_000;

    /** The only tools a checkpointed session may still call. */
    public static final Set<String> CHECKPOINT_TOOLS = Set.of("write", "edit", "progress");

    /** Clean termination marker: the orchestrator resumes from the posted report. */
    public static final String RESULT_BUDGET_EXHAUSTED = "BUDGET_EXHAUSTED";
    /** Hard-stop marker: nothing was posted; salvage from the transcript/log needed. */
    public static final String RESULT_BUDGET_EXCEEDED_NO_REPORT = "BUDGET_EXCEEDED_NO_REPORT";
    /** Active-runtime termination markers (same family, parsed by the orchestrator). */
    public static final String RESULT_TIME_LIMIT = "TIME_LIMIT";
    public static final String RESULT_TIME_LIMIT_NO_REPORT = "TIME_LIMIT_NO_REPORT";

    /** <= 0 means unlimited. */
    private final long tokenBudget;
    /** 0 until {@link #withModelContextWindow} sizes it when no ceiling was configured. */
    private long contextCeilingTok;
    private final Components components;
    private final double cacheReadWeight;
    /** Active-runtime limit in millis; <= 0 means unlimited. */
    private long activeTimeLimitMillis;
    /** The parent session's shared total; null when disabled or not attached. */
    private SubagentSessionTally sessionTally;
    /** Dollar limit on priced spend; <= 0 means unlimited. */
    private double costBudgetUsd;

    private long inputTokens;
    private long outputTokens;
    private long cacheReadTokens;
    private long cacheCreationTokens;
    private long activeMillis;
    /** Priced spend in USD; only requests the price catalog priced move it. */
    private double costUsd;
    /** Priced requests recorded so far (the first one is the startup request). */
    private long pricedRequests;
    /** Sum of priced requests' cost excluding the first priced request. */
    private double pricedAfterFirstUsd;
    /** Cost of the most recent priced request (the fallback projection). */
    private double lastPricedUsd;
    /** Last request's input size; -1 = unknown (fresh, or reset by compaction). */
    private long contextTokens = -1;
    private State state = State.NORMAL;
    private Limit tripped;

    // Per-request shape, fed only by recordRequestUsage (lanes that report each request). A
    // lane that reports aggregated turns leaves requests at 0, which keeps the projection off.
    private long requests;
    private long lastInput;
    private long lastCached;
    private long lastContext = -1;
    /** Context growth plus output of every request after the first (the first is startup). */
    private long newContentSum;
    /** Projected cost per request when a projection tripped the token budget; 0 otherwise. */
    private double perRequestAtTrip;
    /** Projected cost per request when a projection tripped the cost budget; 0 otherwise. */
    private double perRequestCostAtTrip;

    public SubagentBudget(long tokenBudget, long contextCeilingTok, Components components) {
        this(tokenBudget, contextCeilingTok, components, DEFAULT_CACHE_READ_WEIGHT);
    }

    public SubagentBudget(long tokenBudget, long contextCeilingTok, Components components,
                          double cacheReadWeight) {
        this.tokenBudget = Math.max(0, tokenBudget);
        this.contextCeilingTok = Math.max(0, contextCeilingTok);
        this.components = components == null ? Components.BILLED_EQUIVALENT : components;
        this.cacheReadWeight = cacheReadWeight < 0 ? DEFAULT_CACHE_READ_WEIGHT : cacheReadWeight;
    }

    /**
     * Size the context ceiling from the child model's own context window, once the runner
     * knows the model: with no ceiling configured (the default) the ceiling IS that window,
     * and a configured one never exceeds it. A window of 0 or less (unknown) changes nothing.
     */
    public synchronized SubagentBudget withModelContextWindow(long windowTokens) {
        if (windowTokens > 0) {
            contextCeilingTok = contextCeilingTok > 0 ? Math.min(contextCeilingTok, windowTokens) : windowTokens;
        }
        return this;
    }

    /**
     * Dispatch-field constructor. The harness config is the user's ceiling: a dispatch
     * may only LOWER it. Null, zero or negative dispatch values mean "use the harness
     * limit" — a dispatching model can never disable or raise a configured limit. Only
     * the user disables one, by setting the harness value to 0 ({@code /subagent-config}).
     * The active-runtime limit has no dispatch field: it is always the harness value.
     */
    public static SubagentBudget of(Long tokenBudget, Long contextCeilingTok, String components) {
        return of(tokenBudget, contextCeilingTok, components, SubagentHarnessConfig.load());
    }

    /** Same rule as the token overload: a dispatch cost can only LOWER the harness cost cap. */
    public static SubagentBudget of(Long tokenBudget, Long contextCeilingTok, String components,
                                    Double costBudgetUsd) {
        return of(tokenBudget, contextCeilingTok, components, costBudgetUsd, SubagentHarnessConfig.load());
    }

    static SubagentBudget of(Long tokenBudget, Long contextCeilingTok, String components,
                             SubagentHarnessConfig config) {
        return of(tokenBudget, contextCeilingTok, components, (Double) null, config);
    }

    static SubagentBudget of(Long tokenBudget, Long contextCeilingTok, String components,
                             Double costBudgetUsd, SubagentHarnessConfig config) {
        long budget = capped(tokenBudget, config.defaultTokenBudget());
        long ceiling = capped(contextCeilingTok, config.defaultContextCeilingTok());
        double cost = cappedUsd(costBudgetUsd, config.defaultCostBudgetUsd());
        return new SubagentBudget(budget, ceiling, parseComponents(components))
                .withActiveTimeLimitMinutes(config.defaultWallClockMinutes())
                .withCostBudgetUsd(cost);
    }

    /** The effective limit: the harness cap, lowered (never raised or disabled) by a dispatch value. */
    static long capped(Long requested, long harnessCap) {
        boolean requestedLimit = requested != null && requested > 0;
        if (harnessCap <= 0) return requestedLimit ? requested : 0;
        return requestedLimit ? Math.min(requested, harnessCap) : harnessCap;
    }

    /**
     * The dollar form of {@link #capped}: a finite positive dispatch value lowers the harness
     * cap; null, zero, negative or non-finite means "use the harness cap". 0 = unlimited.
     */
    static double cappedUsd(Double requested, double harnessCap) {
        boolean requestedLimit = requested != null && Double.isFinite(requested) && requested > 0;
        if (harnessCap <= 0) return requestedLimit ? requested.doubleValue() : 0;
        return requestedLimit ? Math.min(requested.doubleValue(), harnessCap) : harnessCap;
    }

    /**
     * Parses a dispatch {@code cost_budget_usd} (a number or a numeric string). Returns null
     * for absent, non-numeric, negative or non-finite values, which mean "use the harness cap".
     */
    public static Double parseCostBudgetUsd(Object value) {
        double usd;
        if (value instanceof Number number) {
            usd = number.doubleValue();
        } else if (value instanceof String text && !text.isBlank()) {
            try {
                usd = Double.parseDouble(text.trim());
            } catch (NumberFormatException notNumeric) {
                return null;
            }
        } else {
            return null;
        }
        return Double.isFinite(usd) && usd >= 0 ? usd : null;
    }

    public static Components parseComponents(String components) {
        if (components == null || components.isBlank()) return Components.BILLED_EQUIVALENT;
        try {
            return Components.valueOf(components.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("budget_components must be BILLED_EQUIVALENT or RAW, got: "
                    + components);
        }
    }

    /** Active-runtime limit in minutes of model-turn time; 0 or less disables it. */
    public synchronized SubagentBudget withActiveTimeLimitMinutes(long minutes) {
        this.activeTimeLimitMillis = minutes > 0 ? minutes * 60_000L : 0;
        return this;
    }

    /** Attach the parent session's shared total (null = no session total). */
    public synchronized SubagentBudget withSessionTally(SubagentSessionTally tally) {
        this.sessionTally = tally;
        reevaluate();
        return this;
    }

    /** Dollar limit on priced spend; a non-finite or non-positive value disables it. */
    public synchronized SubagentBudget withCostBudgetUsd(double usd) {
        this.costBudgetUsd = Double.isFinite(usd) && usd > 0 ? usd : 0;
        reevaluate();
        return this;
    }

    /**
     * One priced request's cost in USD (from the price catalog). Only priced requests move the
     * cost limit: an unpriced route never trips it. The first priced request is the startup
     * request and is left out of the per-request projection, as the token projection does.
     */
    public synchronized State recordRequestCost(double usd) {
        if (!Double.isFinite(usd) || usd < 0) return reevaluate();
        pricedRequests++;
        costUsd += usd;
        if (pricedRequests > 1) pricedAfterFirstUsd += usd;
        lastPricedUsd = usd;
        return reevaluate();
    }

    /**
     * Expected cost of one more request: the mean of the priced requests after the first, or
     * the last priced request's cost until a second one has been seen. 0 when nothing is priced.
     */
    public synchronized double perRequestCostUsd() {
        if (pricedRequests == 0) return 0;
        if (pricedRequests > 1) return pricedAfterFirstUsd / (pricedRequests - 1);
        return lastPricedUsd;
    }

    /** Priced spend plus the next request and the finalize reserve; 0 when nothing is priced. */
    public synchronized double projectedCostUsd() {
        if (pricedRequests == 0) return 0;
        return costUsd + (1 + FINALIZE_REQUESTS) * perRequestCostUsd();
    }

    /** A new turn's settled usage delta; also charged to the parent session's total. */
    public synchronized State recordUsage(long input, long output, long read, long creation) {
        double before = billedTokens();
        addCounters(input, output, read, creation);
        SubagentSessionTally tally = sessionTally;
        if (tally != null) tally.add(billedTokens() - before);
        return reevaluate();
    }

    /**
     * One request's usage, from a lane that reports every request (input and cache counts when
     * the request starts; output may follow in a later output-only report). Besides charging
     * it, this learns what the next request costs, so the token budget stops BEFORE a request
     * once {@code used + (1 + FINALIZE_REQUESTS) × next request} would cross it — the stop
     * leaves room for the report instead of overshooting by the report's cost.
     */
    public synchronized State recordRequestUsage(long input, long output, long read, long creation) {
        long in = Math.max(0, input);
        long cached = Math.max(0, read) + Math.max(0, creation);
        long context = in + cached;
        if (context > 0) {
            if (requests > 0 && lastContext >= 0) newContentSum += Math.max(0, context - lastContext);
            requests++;
            lastInput = in;
            lastCached = cached;
            lastContext = context;
        }
        if (requests >= 2) newContentSum += Math.max(0, output);
        return recordUsage(input, output, read, creation);
    }

    /**
     * What the next request is expected to bill: the last request's context re-read (cached
     * parts at the cache-read weight, uncached input in full) plus the run's mean new content
     * per request, at least {@link #MIN_NEW_CONTENT_TOKENS}. 0 when no request was observed.
     */
    public synchronized double projectedRequestTokens() {
        if (requests == 0) return 0;
        double meanNew = requests > 1 ? (double) newContentSum / (requests - 1) : 0;
        return billedFor(lastInput, 0, lastCached, 0) + Math.max(MIN_NEW_CONTENT_TOKENS, meanNew);
    }

    /** Used so far plus the next request and the finalize reserve. */
    public synchronized double projectedBilledTokens() {
        return billedTokens() + (1 + FINALIZE_REQUESTS) * projectedRequestTokens();
    }

    /** Time one model turn spent generating (request to settled response). */
    public synchronized State recordActiveTime(long millis) {
        if (millis > 0) activeMillis += millis;
        return reevaluate();
    }

    /** The last request's context size; a compaction resets it (call with -1 or the new value). */
    public synchronized State recordContext(long lastRequestInputTokens) {
        contextTokens = Math.max(-1, lastRequestInputTokens);
        return reevaluate();
    }

    private void addCounters(long input, long output, long read, long creation) {
        inputTokens += Math.max(0, input);
        outputTokens += Math.max(0, output);
        cacheReadTokens += Math.max(0, read);
        cacheCreationTokens += Math.max(0, creation);
    }

    private State reevaluate() {
        Limit over = null;
        boolean warn = false;
        boolean projectedOnly = false;
        if (tokenBudget > 0) {
            double billed = billedTokens();
            double projected = projectedBilledTokens();
            if (billed >= tokenBudget) over = Limit.TOKENS;
            else if (projected >= tokenBudget) { over = Limit.TOKENS; projectedOnly = true; }
            else if (projected >= tokenBudget * WARN_FRACTION) warn = true;
        }
        if (costBudgetUsd > 0) {
            if (costUsd >= costBudgetUsd) { if (over == null) over = Limit.COST; }
            else if (pricedRequests > 0) {
                double projected = projectedCostUsd();
                if (projected >= costBudgetUsd) { if (over == null) { over = Limit.COST; projectedOnly = true; } }
                else if (projected >= costBudgetUsd * WARN_FRACTION) warn = true;
            }
        }
        if (activeTimeLimitMillis > 0) {
            if (activeMillis >= activeTimeLimitMillis) { if (over == null) over = Limit.ACTIVE_TIME; }
            else if (activeMillis >= activeTimeLimitMillis * WARN_FRACTION) warn = true;
        }
        SubagentSessionTally tally = sessionTally;
        if (tally != null) {
            if (tally.exhausted()) { if (over == null) over = Limit.SESSION; }
            else if (tally.fraction() >= WARN_FRACTION) warn = true;
        }
        if (contextCeilingTok > 0) {
            if (contextTokens > contextCeilingTok) { if (over == null) over = Limit.CONTEXT; }
            else if (contextTokens >= contextCeilingTok * WARN_FRACTION) warn = true;
        }
        State next = over != null ? State.CHECKPOINT : warn ? State.WARN : State.NORMAL;
        // HARD_STOP is the runner's decision (it knows whether a report was posted);
        // accounting alone escalates at most to CHECKPOINT. Monotonic otherwise.
        if (next.ordinal() > state.ordinal()) {
            state = next;
            if (next == State.CHECKPOINT && tripped == null) {
                tripped = over;
                if (over == Limit.TOKENS && projectedOnly) perRequestAtTrip = projectedRequestTokens();
                if (over == Limit.COST && projectedOnly) perRequestCostAtTrip = perRequestCostUsd();
            }
        }
        return state;
    }

    /**
     * The runner calls this with the session's report-posted flag before each turn. The
     * session total moves with every sibling's usage, so it is re-read here too.
     */
    public synchronized State enforce(boolean reportPosted) {
        reevaluate();
        if (state == State.NORMAL || state == State.WARN) return state;
        // A posted report is never hard-stopped, even when the margin was crossed before it
        // was posted (one request can jump past it): the run ends cleanly at its checkpoint.
        if (reportPosted) return state == State.HARD_STOP ? State.CHECKPOINT : state;
        // E1.2 HARD STOP: a hard limit exceeded by more than the margin without a report.
        SubagentSessionTally tally = sessionTally;
        boolean pastMargin = (tokenBudget > 0 && billedTokens() >= tokenBudget * HARD_STOP_MARGIN)
                || (activeTimeLimitMillis > 0 && activeMillis >= activeTimeLimitMillis * HARD_STOP_MARGIN)
                || (costBudgetUsd > 0 && costUsd >= costBudgetUsd * HARD_STOP_MARGIN)
                || (tally != null && tally.limit() > 0 && tally.billed() >= tally.limit() * HARD_STOP_MARGIN);
        if (pastMargin) state = State.HARD_STOP;
        return state;
    }

    /**
     * Discard the running totals (tokens and active time) and the state. Granting a fresh
     * budget is a user decision ({@code /subagent-config refresh}); no dispatch can do it.
     */
    public synchronized SubagentBudget refresh() {
        inputTokens = 0;
        outputTokens = 0;
        cacheReadTokens = 0;
        cacheCreationTokens = 0;
        activeMillis = 0;
        contextTokens = -1;
        state = State.NORMAL;
        tripped = null;
        requests = 0;
        lastInput = 0;
        lastCached = 0;
        lastContext = -1;
        newContentSum = 0;
        perRequestAtTrip = 0;
        costUsd = 0;
        pricedRequests = 0;
        pricedAfterFirstUsd = 0;
        lastPricedUsd = 0;
        perRequestCostAtTrip = 0;
        return this;
    }

    /**
     * {input, output, cacheRead, cacheCreation, activeMillis, costMicroUsd} for persistence
     * across resumes. The cost is micro-dollars (rounded), so the element is a plain long.
     */
    public synchronized long[] usageSnapshot() {
        return new long[]{inputTokens, outputTokens, cacheReadTokens, cacheCreationTokens, activeMillis,
                Math.round(costUsd * MICRO_USD_PER_USD)};
    }

    /**
     * E1.3 carry-over: a resumed session starts from its persisted running total (tokens and
     * active time), so a resume never buys fresh budget or fresh time. Restored usage was
     * already charged to whichever session spent it, so it never re-enters the session total.
     */
    public synchronized State restoreUsage(long[] snapshot) {
        if (snapshot == null || snapshot.length < 4) return state;
        addCounters(snapshot[0], snapshot[1], snapshot[2], snapshot[3]);
        if (snapshot.length >= 5 && snapshot[4] > 0) activeMillis += snapshot[4];
        // Older 4- and 5-element snapshots predate the cost element and restore with no spend.
        if (snapshot.length >= 6 && snapshot[5] > 0) costUsd += snapshot[5] / MICRO_USD_PER_USD;
        return reevaluate();
    }

    /**
     * A compaction committed: the context ceiling no longer reflects real pressure, so a
     * CHECKPOINT caused only by the ceiling relaxes back while every other limit is below
     * its warning line. Token, runtime and session checkpoints never downgrade.
     */
    public synchronized void relaxAfterContextReset() {
        if (state != State.CHECKPOINT) return;
        SubagentSessionTally tally = sessionTally;
        boolean othersClear = (tokenBudget <= 0 || billedTokens() < tokenBudget * WARN_FRACTION)
                && (activeTimeLimitMillis <= 0 || activeMillis < activeTimeLimitMillis * WARN_FRACTION)
                && (costBudgetUsd <= 0 || costUsd < costBudgetUsd * WARN_FRACTION)
                && (tally == null || tally.fraction() < WARN_FRACTION);
        if (othersClear) {
            state = State.NORMAL;
            tripped = null;
            perRequestAtTrip = 0;
            perRequestCostAtTrip = 0;
        }
    }

    public synchronized State state() { return state; }
    public synchronized Limit tripped() { return tripped; }
    public synchronized long tokenBudget() { return tokenBudget; }
    public synchronized long contextCeilingTok() { return contextCeilingTok; }
    public synchronized long activeTimeLimitMillis() { return activeTimeLimitMillis; }
    public synchronized long activeMillis() { return activeMillis; }
    /** Dollar limit on priced spend; 0 means unlimited. */
    public synchronized double costBudgetUsd() { return costBudgetUsd; }
    /** Priced spend so far in USD (unpriced requests contribute nothing). */
    public synchronized double costUsd() { return costUsd; }
    public synchronized long pricedRequests() { return pricedRequests; }
    public synchronized SubagentSessionTally sessionTally() { return sessionTally; }
    public synchronized Components components() { return components; }

    public synchronized double billedTokens() {
        return billedFor(inputTokens, outputTokens, cacheReadTokens, cacheCreationTokens);
    }

    /** What this budget would charge for the given counters (same components and weights). */
    public double billedFor(long input, long output, long cacheRead, long cacheCreation) {
        if (components == Components.RAW) {
            return input + output + cacheRead + cacheCreation;
        }
        return input + output + cacheCreation + cacheReadWeight * cacheRead;
    }

    /** Percent of the most-consumed of the token, runtime and session limits; 0 when unlimited. */
    public synchronized int budgetPercent() {
        double fraction = 0;
        if (tokenBudget > 0) fraction = Math.max(fraction, billedTokens() / tokenBudget);
        if (activeTimeLimitMillis > 0) fraction = Math.max(fraction, (double) activeMillis / activeTimeLimitMillis);
        if (costBudgetUsd > 0) fraction = Math.max(fraction, costUsd / costBudgetUsd);
        SubagentSessionTally tally = sessionTally;
        if (tally != null) fraction = Math.max(fraction, tally.fraction());
        return (int) Math.min(999, Math.round(fraction * 100.0));
    }

    public synchronized long contextTokens() { return contextTokens; }

    public synchronized boolean hasLimits() {
        return tokenBudget > 0 || contextCeilingTok > 0 || activeTimeLimitMillis > 0 || costBudgetUsd > 0
                || sessionTally != null;
    }

    /** Checkpoint allowlist test — the only tools a checkpointed session may call. */
    public static boolean isCheckpointTool(String toolName) {
        return toolName != null && CHECKPOINT_TOOLS.contains(toolName.toLowerCase(Locale.ROOT));
    }

    public synchronized String warnNotice() {
        Limit limit = mostConsumed();
        return "BUDGET: " + budgetPercent() + "% of " + describe(limit) + " consumed. "
                + "Finalize your progress report now; "
                + (limit == Limit.TOKENS && requests > 0
                ? "the session stops early enough to leave budget for posting the report."
                : "the session will stop at 100%.");
    }

    public synchronized String checkpointNotice() {
        Limit limit = tripped == null ? mostConsumed() : tripped;
        String reached = limit == Limit.TOKENS && perRequestAtTrip > 0
                ? describe(limit) + " is nearly spent (" + kilo(billedTokens()) + " of " + kilo(tokenBudget)
                  + " used, about " + kilo(perRequestAtTrip) + " per request from here)"
                : describe(limit) + " reached";
        return "BUDGET: " + reached + ". "
                + "All tools except write/edit/progress are denied until you post your final "
                + "progress report; then the session stops.";
    }

    /**
     * The termination marker plus the stop's evidence: how much of the limit was used and the
     * last thing the run did before it ended (a tool result, a tool or skill load, a request),
     * so the user can see what pushed it over.
     */
    public synchronized String resultMarker(boolean reportPosted, String lastEvent) {
        String marker = resultMarker(reportPosted);
        String used = usedDescription(tripped == null ? mostConsumed() : tripped);
        StringBuilder out = new StringBuilder(marker);
        if (!used.isEmpty()) out.append("\nUsed: ").append(used);
        if (lastEvent != null && !lastEvent.isBlank()) {
            out.append("\nLast event before ending: ").append(lastEvent.strip());
        }
        return out.toString();
    }

    /** The consumed amount against the limit that ended the run; empty when nothing is measured. */
    private String usedDescription(Limit limit) {
        return switch (limit) {
            case TOKENS -> tokenBudget <= 0 ? ""
                    : kilo(billedTokens()) + " of " + kilo(tokenBudget) + " billed-equivalent tokens"
                    + (pricedRequests > 0 ? String.format(Locale.ROOT, " ($%.4f)", costUsd) : "")
                    + (perRequestAtTrip > 0 ? " (stopped early: at about " + kilo(perRequestAtTrip)
                    + " per request, the next request plus the report would have crossed the budget)" : "");
            case ACTIVE_TIME -> activeTimeLimitMillis > 0
                    ? String.format(java.util.Locale.ROOT, "%.1f of %d minutes of model time",
                            activeMillis / 60_000.0, Math.max(1, activeTimeLimitMillis / 60_000L)) : "";
            case SESSION -> sessionTally == null ? ""
                    : Math.round(sessionTally.fraction() * 100) + "% of the session's total subagent budget";
            case COST -> costBudgetUsd <= 0 ? ""
                    : String.format(Locale.ROOT, "$%.4f of $%s", costUsd, usd(costBudgetUsd));
            case CONTEXT -> "";
        };
    }

    private static String kilo(double tokens) {
        return tokens >= 1000 ? String.format(java.util.Locale.ROOT, "%.1fk", tokens / 1000.0)
                : Long.toString(Math.round(tokens));
    }

    /** A dollar amount: two decimals, or four when it is under a cent so it never reads as $0.00. */
    private static String usd(double dollars) {
        return String.format(Locale.ROOT, dollars > 0 && dollars < 0.01 ? "%.4f" : "%.2f", dollars);
    }

    /** The termination marker appended to the run's returned result. */
    public synchronized String resultMarker(boolean reportPosted) {
        String detail = reportPosted
                ? "progress report was posted; the orchestrator can continue from it"
                : "no progress report was posted; salvage from the transcript or output log";
        Limit cause = tripped == null ? mostConsumed() : tripped;
        if (cause == Limit.ACTIVE_TIME) {
            String marker = reportPosted ? RESULT_TIME_LIMIT : RESULT_TIME_LIMIT_NO_REPORT;
            return "[" + marker + ": session stopped at " + describe(cause) + " — " + detail
                    + "; a resume keeps the used time, so it can only finalize]";
        }
        String marker = reportPosted ? RESULT_BUDGET_EXHAUSTED : RESULT_BUDGET_EXCEEDED_NO_REPORT;
        String next = cause == Limit.SESSION
                ? "no further subagents run in this session until the user raises the total"
                : "a resume keeps the used budget, so it can only finalize";
        return "[" + marker + ": session stopped at " + describe(cause) + " — " + detail + "; " + next + "]";
    }

    private Limit mostConsumed() {
        Limit best = Limit.TOKENS;
        double fraction = tokenBudget > 0 ? billedTokens() / tokenBudget : -1;
        if (activeTimeLimitMillis > 0 && (double) activeMillis / activeTimeLimitMillis > fraction) {
            best = Limit.ACTIVE_TIME;
            fraction = (double) activeMillis / activeTimeLimitMillis;
        }
        if (costBudgetUsd > 0 && costUsd / costBudgetUsd > fraction) {
            best = Limit.COST;
            fraction = costUsd / costBudgetUsd;
        }
        SubagentSessionTally tally = sessionTally;
        if (tally != null && tally.fraction() > fraction) best = Limit.SESSION;
        return best;
    }

    private String describe(Limit limit) {
        return switch (limit) {
            case ACTIVE_TIME -> "its " + Math.max(1, activeTimeLimitMillis / 60_000L)
                    + "-minute active runtime limit";
            case SESSION -> "the parent session's total subagent budget";
            case CONTEXT -> "its context ceiling";
            case COST -> "its $" + usd(costBudgetUsd) + " cost budget";
            case TOKENS -> "its token budget";
        };
    }
}

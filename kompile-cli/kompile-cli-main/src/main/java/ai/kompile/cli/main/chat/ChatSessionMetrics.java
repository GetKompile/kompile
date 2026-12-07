/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import ai.kompile.cli.main.chat.harness.TaskOutcome;
import ai.kompile.cli.main.usage.QuotaReading;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Comprehensive session metrics tracking for chat sessions.
 * Tracks turns, tokens, timing, tool usage, queue activity, and more.
 * Inspired by metrics displayed by Claude Code, Codex CLI, and Aider.
 */
public class ChatSessionMetrics {

    private final String sessionId;
    private final Instant sessionStart;
    private String provider;
    private String model;
    /** The model the provider last said served a request (Claude Code's stream); null until it names one. */
    private volatile String servedModel;
    private String agentName;
    private boolean ragEnabled;
    
    // Role tracking
    private String activeRole;
    private final List<RoleChangeEvent> roleChanges = Collections.synchronizedList(new ArrayList<>());

    // Turn counts
    private final AtomicInteger userTurns = new AtomicInteger(0);
    private final AtomicInteger assistantTurns = new AtomicInteger(0);
    private final AtomicInteger systemEvents = new AtomicInteger(0);

    // Token tracking (actual from API when available)
    private final AtomicLong inputTokens = new AtomicLong(0);
    private final AtomicLong outputTokens = new AtomicLong(0);
    private final AtomicLong cacheReadTokens = new AtomicLong(0);
    private final AtomicLong cacheCreationTokens = new AtomicLong(0);

    // Last measured request input is NOT cumulative session usage. Unknown after
    // compaction/model changes until a new request reports its input (including cache).
    private record ContextUsage(String model, long input, int window, boolean provisionalWindow,
                                boolean compactionWindow) { }
    private volatile ContextUsage contextUsage = new ContextUsage(null, -1, 0, false, false);

    // Estimated tokens (chars/4 fallback)
    private final AtomicLong estimatedInputChars = new AtomicLong(0);
    private final AtomicLong estimatedOutputChars = new AtomicLong(0);

    // Timing
    private final AtomicLong totalApiLatencyMs = new AtomicLong(0);
    private final AtomicInteger apiCalls = new AtomicInteger(0);
    private final AtomicLong longestTurnMs = new AtomicLong(0);
    private final AtomicLong shortestTurnMs = new AtomicLong(Long.MAX_VALUE);

    // Tool tracking
    private final Map<String, AtomicInteger> toolCallCounts = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> toolErrorCounts = new ConcurrentHashMap<>();
    private final AtomicInteger totalToolCalls = new AtomicInteger(0);
    private final AtomicInteger totalToolErrors = new AtomicInteger(0);
    private final AtomicLong totalToolDurationMs = new AtomicLong(0);

    // Tool payload token summary (SEPARATE ledger from provider input/output tokens;
    // never mixed into recordTokenUsage totals — contract: payload counts are local
    // deterministic estimates of returned tool content, provider counts are API-reported).
    private final AtomicLong toolPayloadTokensMeasured = new AtomicLong(0);
    private final AtomicInteger toolPayloadUnmeasured = new AtomicInteger(0);

    // Agentic context tracking
    private final AtomicInteger compactionEvents = new AtomicInteger(0);
    private final AtomicLong totalTokensBeforeCompaction = new AtomicLong(0);
    private final AtomicLong totalTokensAfterCompaction = new AtomicLong(0);
    private volatile long lastCompactionBeforeTokens = 0;
    private volatile long lastCompactionAfterTokens = 0;

    // Judge session metrics (bound by the owning REPL; null when no judge runs)
    private volatile ChatSessionMetrics judgeMetrics;

    // Change listeners — cheap callbacks that queue UI redraws when metrics move.
    private final transient List<Runnable> changeListeners = new CopyOnWriteArrayList<>();

    // RAG tracking
    private final AtomicInteger ragQueries = new AtomicInteger(0);
    private final AtomicInteger documentsRetrieved = new AtomicInteger(0);

    // Queue tracking
    private final AtomicInteger messagesQueued = new AtomicInteger(0);
    private final AtomicInteger messagesAutoDequeued = new AtomicInteger(0);
    private final AtomicInteger tasksBackgrounded = new AtomicInteger(0);

    // Performance harness tracking
    private final AtomicInteger escapeCount = new AtomicInteger(0);
    private final Map<String, AtomicInteger> escapesByType = new ConcurrentHashMap<>();
    private final AtomicInteger judgeCallCount = new AtomicInteger(0);
    private final AtomicInteger modelSwapCount = new AtomicInteger(0);
    private final AtomicInteger subagentsSpawned = new AtomicInteger(0);
    private final AtomicLong thinkingTokens = new AtomicLong(0);
    private final Map<String, List<Double>> qualityScoresByModel = new ConcurrentHashMap<>();

    // Session outcome tracking
    private volatile TaskOutcome sessionOutcome;
    private volatile String outcomeReason;
    private volatile String taskPrompt;

    // Per-turn log for detailed analysis
    private final List<TurnMetric> turnLog = Collections.synchronizedList(new ArrayList<>());

    /** Snapshot of the active user turn for child/judge journal attribution. */
    public record UsageTurn(Instant at, String message) { }

    // Timestamped per-request usage for the project token timeline (null = not journaled)
    private volatile Path usageJournal;
    private volatile String usageProjectDirectory;
    private volatile String usageParentSessionId;
    private volatile String usageQuerySource;
    private volatile Supplier<UsageTurn> usageTurnSupplier;
    private volatile boolean usageJournalWarned;
    private final Object usageJournalLock = new Object();
    /** The user message the next journaled requests answer; guarded by {@link #usageJournalLock}. */
    private Instant usageTurnAt;
    private String usageTurnMessage;
    /** Tool calls executed since the previous journaled model request; guarded by {@link #usageJournalLock}. */
    private final List<String> pendingToolsForNextRequest = new ArrayList<>();
    // The route's journal source: claude-code for a Claude Code CLI chat, kompile otherwise.
    private volatile String usageSource = TokenUsageJournal.Detail.SOURCE_KOMPILE;
    // The vendor account the route's requests are charged to (UsageAccounts key); null = unknown.
    private volatile String usageAccount;
    // Cache-write lifetimes the provider reported for the next usage (see recordCacheWriteTtl).
    private final AtomicLong pendingCacheWrite5m = new AtomicLong(0);
    private final AtomicLong pendingCacheWrite1h = new AtomicLong(0);
    /** The cost the provider reported for the next {@link #recordTokenUsage} call; null when none. */
    private final AtomicReference<Double> pendingVendorCost = new AtomicReference<>();
    private final AtomicReference<TokenUsageJournal.PlanCharge> pendingPlanCharge = new AtomicReference<>();
    // What the priced requests cost. An unpriced request adds no dollars: it is counted, never shown as $0.
    private final Object costLock = new Object();
    private double costUsd;
    private int pricedRequests;
    private int unpricedRequests;
    // The priced USD per account charged ("" = not known), so a plan's list-price estimate stays out of the $ shown.
    private final Map<String, Double> costByAccount = new HashMap<>();
    // Accounts a vendor reported quota windows for: they are on a plan, not charged per token.
    private final Set<String> planAccounts = ConcurrentHashMap.newKeySet();
    // The newest quota reading for the active route; null before the first or after a route switch.
    private volatile QuotaReading quotaReading;
    private volatile Runnable usageRecordedListener;

    public ChatSessionMetrics(String sessionId) {
        this.sessionId = sessionId;
        this.sessionStart = Instant.now();
    }

    // ========================================================================
    // Configuration
    // ========================================================================

    public void setProvider(String provider) { this.provider = provider; }
    public String getProvider() { return provider; }
    public void setModel(String model) {
        // A model switch asks for another model: the one served before no longer answers for it.
        if (!Objects.equals(this.model, model)) this.servedModel = null;
        this.model = model;
    }

    /**
     * The model the provider says served the next usage, when it names one: a configured alias
     * ({@code opus}, {@code default}) is journaled as the model that ran, with the alias kept as
     * the requested name. Blank leaves it unchanged.
     */
    public void setServedModel(String served) {
        if (served != null && !served.isBlank()) this.servedModel = served.strip();
    }

    /** The model usage is journaled and priced under: the served one when reported, else the configured one. */
    private String usageModel() {
        String served = servedModel;
        return served != null ? served : model;
    }
    public String getModel() { return model; }
    public void setAgentName(String agentName) { this.agentName = agentName; }
    public void setRagEnabled(boolean ragEnabled) { this.ragEnabled = ragEnabled; }
    
    public void setActiveRole(String roleName) {
        String oldRole = this.activeRole;
        this.activeRole = roleName;
        if (roleName != null) {
            roleChanges.add(new RoleChangeEvent(roleName, oldRole, Instant.now()));
        }
    }
    public String getActiveRole() { return activeRole; }
    public List<RoleChangeEvent> getRoleChanges() { return Collections.unmodifiableList(roleChanges); }

    public void setSessionOutcome(TaskOutcome outcome, String reason) {
        this.sessionOutcome = outcome;
        this.outcomeReason = reason;
    }
    public TaskOutcome getSessionOutcome() { return sessionOutcome; }
    public String getOutcomeReason() { return outcomeReason; }

    public void setTaskPrompt(String taskPrompt) { this.taskPrompt = taskPrompt; }
    public String getTaskPrompt() { return taskPrompt; }

    // ========================================================================
    // Turn tracking
    // ========================================================================

    /**
     * Stamps every request journaled from now on with this user message (its arrival time and a
     * preview), so {@code /cost turns} can say what each message cost. Changes no counter: a route
     * that counts its turns elsewhere calls this alone.
     */
    public void beginUsageTurn(String message) {
        String preview = TokenUsageJournal.Detail.promptPreview(message);
        synchronized (usageJournalLock) {
            usageTurnAt = Instant.now();
            usageTurnMessage = preview;
        }
    }

    /** When the user message the current requests answer arrived; null before the first. */
    public Instant getUsageTurnAt() {
        synchronized (usageJournalLock) { return usageTurnAt; }
    }

    /**
     * The vendor account later requests are charged to, as the route reports it: Claude Code's
     * session log for its route, the credential's own ids for Kompile's client. Null clears it.
     */
    public void setUsageAccount(String account) {
        this.usageAccount = account == null || account.isBlank() ? null : account;
    }

    public String getUsageAccount() { return usageAccount; }

    /**
     * The active route's newest quota reading (the sampler's, taken at each user message); null
     * clears it. An account with quota windows is on a plan: its requests' list-price estimate
     * leaves {@link #costSummary()}, and the live summary shows the vendor's own % instead.
     */
    public void setQuotaReading(QuotaReading reading) {
        this.quotaReading = reading;
        if (reading != null && !reading.windows().isEmpty()) {
            String account = reading.account() != null ? reading.account() : usageAccount;
            if (account != null) planAccounts.add(account);
        }
        fireChange();
    }

    public QuotaReading getQuotaReading() { return quotaReading; }

    /**
     * The quota the chat is spending right now, e.g. {@code max 5-hour 12% · 7-day 48% · 7-day resets
     * Thu 14:00}; empty when the route has no quota reading or the reading is another account's.
     */
    public String quotaSummary() {
        QuotaReading reading = quotaReading;
        if (reading == null) return "";
        String account = usageAccount;
        if (reading.account() != null && account != null && !reading.account().equals(account)) return "";
        return reading.liveSummary(ZoneId.systemDefault(), Instant.now());
    }

    public void recordUserTurn(String message) {
        beginUsageTurn(message);
        userTurns.incrementAndGet();
        estimatedInputChars.addAndGet(message.length());
        fireChange();
    }

    public void recordAssistantTurn(String response, long durationMs) {
        assistantTurns.incrementAndGet();
        estimatedOutputChars.addAndGet(response.length());
        totalApiLatencyMs.addAndGet(durationMs);
        apiCalls.incrementAndGet();

        longestTurnMs.accumulateAndGet(durationMs, Math::max);
        if (durationMs > 0) {
            shortestTurnMs.accumulateAndGet(durationMs, Math::min);
        }

        turnLog.add(new TurnMetric(Instant.now(), "assistant", response.length(), durationMs));
        fireChange();
    }

    public void recordSystemEvent() {
        systemEvents.incrementAndGet();
    }

    // ========================================================================
    // Token tracking (actual from API)
    // ========================================================================

    public void recordTokenUsage(long input, long output, long cacheRead, long cacheCreation) {
        // A lifetime split the provider reported just before this usage belongs to it.
        recordTokenUsage(input, output, cacheRead, cacheCreation,
                pendingCacheWrite5m.getAndSet(0), pendingCacheWrite1h.getAndSet(0));
    }

    /**
     * Usage whose cache writes the provider split by lifetime: {@code cacheWrite5m} and
     * {@code cacheWrite1h} are the writes it reported with each lifetime (0 when it reported none).
     * The writes not split are priced at the route's default lifetime.
     */
    public void recordTokenUsage(long input, long output, long cacheRead, long cacheCreation,
                                 long cacheWrite5m, long cacheWrite1h) {
        if (input > 0) inputTokens.addAndGet(input);
        if (output > 0) outputTokens.addAndGet(output);
        if (cacheRead > 0) cacheReadTokens.addAndGet(cacheRead);
        if (cacheCreation > 0) cacheCreationTokens.addAndGet(cacheCreation);
        long write = Math.max(0, cacheCreation);
        long w5 = Math.min(write, Math.max(0, cacheWrite5m));
        long w1 = Math.min(write - w5, Math.max(0, cacheWrite1h));
        Double vendorCost = pendingVendorCost.getAndSet(null);
        TokenUsageJournal.PlanCharge planCharge = pendingPlanCharge.getAndSet(null);
        Double resolvedUsd = accountCost(Math.max(0, input), Math.max(0, output), Math.max(0, cacheRead),
                write, w5, w1, vendorCost);
        // Task 7: request-scoped attribution at the verified model-completion boundary.
        // With a ModelUsageScope open on this thread, this provider usage is ALSO
        // attributed to the active tool invocation (with resolved USD cost when priced).
        // Without a scope this is a no-op — the host conversation ledger stays the single source.
        ai.kompile.cli.common.metrics.ModelUsageScope.capture(
                provider, usageModel(), input, output, cacheRead, cacheCreation, resolvedUsd);
        journalTokenUsage(input, output, cacheRead, cacheCreation, w5, w1, vendorCost, planCharge);
        Runnable recorded = usageRecordedListener;
        if (recorded != null) {
            try {
                recorded.run();
            } catch (RuntimeException failed) {
                // Accounting must never disturb the model call path.
            }
        }
        fireChange();
    }

    /**
     * Called after each request's usage is recorded, on the thread that reported it (a provider's
     * reader thread for Claude Code): the chat refreshes its quota reading during long turns.
     */
    public void setUsageRecordedListener(Runnable listener) {
        this.usageRecordedListener = listener;
    }

    /**
     * The cache writes of the next {@link #recordTokenUsage} call, split by the lifetime the
     * provider reported. Called right before that usage; a usage without a split is priced at
     * the route's default lifetime.
     */
    public void recordCacheWriteTtl(long cacheWrite5m, long cacheWrite1h) {
        pendingCacheWrite5m.set(Math.max(0, cacheWrite5m));
        pendingCacheWrite1h.set(Math.max(0, cacheWrite1h));
    }

    /**
     * What the provider says the next {@link #recordTokenUsage} call cost, in USD. It is journaled
     * with that usage, and prices it when the price table has no rule for the route.
     */
    public void recordVendorCost(double usd) {
        if (Double.isFinite(usd) && usd >= 0) pendingVendorCost.set(usd);
    }

    /**
     * Who paid for the next {@link #recordTokenUsage} call and what it counted against a plan's
     * limits, as the provider reported it; journaled with that usage.
     */
    public void recordPlanCharge(String billingSource, Double allowanceUsd) {
        pendingPlanCharge.set(TokenUsageJournal.PlanCharge.of(billingSource, allowanceUsd));
    }

    /** Where this chat's usage comes from for journal and pricing: {@code claude-code} or {@code kompile}. */
    public void setUsageSource(String source) {
        this.usageSource = source == null || source.isBlank() ? TokenUsageJournal.Detail.SOURCE_KOMPILE : source;
    }

    public String getUsageSource() { return usageSource; }

    private Double accountCost(long input, long output, long cacheRead, long cacheWrite, long w5, long w1,
                               Double vendorCost) {
        if (input + output + cacheRead + cacheWrite == 0) return null;
        Optional<ModelPriceCatalog.Cost> cost = ModelPriceCatalog.shared().price(provider, usageModel(), usageSource,
                input, output, cacheRead, w5, w1, Math.max(0, cacheWrite - w5 - w1));
        Double usd = cost.isPresent() ? Double.valueOf(cost.get().totalUsd()) : vendorCost;
        String account = usageAccount == null ? "" : usageAccount;
        synchronized (costLock) {
            if (usd != null) {
                costUsd += usd;
                pricedRequests++;
                costByAccount.merge(account, usd, Double::sum);
            } else {
                unpricedRequests++;
            }
        }
        return usd;
    }

    /** USD the priced requests cost; unpriced requests add nothing (see {@link #getUnpricedRequestCount()}). */
    public double getCostUsd() {
        synchronized (costLock) { return costUsd; }
    }

    public int getPricedRequestCount() {
        synchronized (costLock) { return pricedRequests; }
    }

    /** Requests the price table has no rate for: their cost is unknown, never $0. */
    public int getUnpricedRequestCount() {
        synchronized (costLock) { return unpricedRequests; }
    }

    /**
     * {@code $x.xxxx} of the priced requests charged per token, with {@code (+N unpriced)} when some
     * had no price; empty when none priced. Requests on a plan account (one with quota windows) are
     * left out: a subscription is not billed per token, so its list-price estimate is not a cost.
     */
    public String costSummary() {
        double usd = 0;
        boolean perToken = false;
        int priced, unpriced;
        synchronized (costLock) {
            for (Map.Entry<String, Double> charged : costByAccount.entrySet()) {
                if (planAccounts.contains(charged.getKey())) continue;
                usd += charged.getValue();
                perToken = true;
            }
            priced = pricedRequests;
            unpriced = unpricedRequests;
        }
        if (priced == 0 || !perToken) return "";
        return String.format(Locale.ROOT, "$%.4f", usd) + (unpriced > 0 ? " (+" + unpriced + " unpriced)" : "");
    }

    /**
     * Journal every later {@link #recordTokenUsage} call, stamped with the active
     * provider/model and this project, for {@code /dashboard-timeline tokens}. A null
     * project means the process working directory, where every chat entry point runs.
     */
    public void enableUsageJournal(Path journal, Path projectDirectory) {
        Path project = projectDirectory != null ? projectDirectory : Path.of(System.getProperty("user.dir"));
        this.usageProjectDirectory = project.toAbsolutePath().normalize().toString();
        this.usageJournal = journal;
    }

    /**
     * Journal child/supervisory requests (such as judge lanes) under their owning session so
     * {@code /cost} and {@code /judge cost} roll them up separately from main chat and subagents.
     */
    public void enableChildUsageJournal(Path journal, Path projectDirectory, String parentSessionId,
                                        String querySource,
                                        Supplier<UsageTurn> turnSupplier) {
        this.usageParentSessionId = parentSessionId;
        this.usageQuerySource = querySource;
        this.usageTurnSupplier = turnSupplier;
        enableUsageJournal(journal, projectDirectory);
    }

    /** Current user turn snapshot (safe for judge lanes to attribute verdicts to the active turn). */
    public UsageTurn currentUsageTurn() {
        synchronized (usageJournalLock) {
            return usageTurnAt == null ? null : new UsageTurn(usageTurnAt, usageTurnMessage);
        }
    }

    private void journalTokenUsage(long input, long output, long cacheRead, long cacheCreation,
                                   long cacheWrite5m, long cacheWrite1h, Double vendorCost,
                                   TokenUsageJournal.PlanCharge planCharge) {
        Path journal = usageJournal;
        if (journal == null || Math.max(0, input) + Math.max(0, output)
                + Math.max(0, cacheRead) + Math.max(0, cacheCreation) == 0) return;
        String served = usageModel();
        // The name asked for is kept whenever the provider named what served it, the same model
        // included: that pair is the evidence a later request under the name reads (ModelAliases).
        String asked = servedModel != null ? model : null;
        try {
            synchronized (usageJournalLock) {
                Instant turnAt = usageTurnAt;
                String turnMessage = usageTurnMessage;
                if (turnAt == null && usageTurnSupplier != null) {
                    UsageTurn parentTurn = usageTurnSupplier.get();
                    if (parentTurn != null) {
                        turnAt = parentTurn.at();
                        turnMessage = parentTurn.message();
                    }
                }
                List<String> tools = pendingToolsForNextRequest.isEmpty()
                        ? null : List.copyOf(pendingToolsForNextRequest);
                pendingToolsForNextRequest.clear();
                TokenUsageJournal.append(journal, new TokenUsageJournal.Entry(Instant.now(), sessionId,
                        usageProjectDirectory, agentName, provider, served, Math.max(0, input), Math.max(0, output),
                        Math.max(0, cacheRead), Math.max(0, cacheCreation), usageParentSessionId, 0,
                        new TokenUsageJournal.Detail(cacheWrite5m, cacheWrite1h, usageSource, null, null,
                                usageQuerySource, null, vendorCost, null)
                                .withTurn(turnAt, turnMessage).withAccount(usageAccount)
                                .withRequestedModel(asked)
                                .withPlanCharge(planCharge)
                                .withTools(tools)));
            }
        } catch (IOException | RuntimeException e) {
            // Accounting must never disturb the model call path; say so once per session.
            if (!usageJournalWarned) {
                usageJournalWarned = true;
                System.err.println("Warning: Failed to journal token usage: " + e.getMessage());
            }
        }
    }

    /** Update the active model's window without carrying another model's measurement. */
    public void recordContextWindow(String model, int window) {
        recordContextWindow(model, window, false);
    }

    /** Native CLI settings can cap a catalog window; mark it provisional until reported. */
    public synchronized void recordContextWindow(String model, int window, boolean provisional) {
        recordContextWindow(model, window, provisional, false);
    }

    public synchronized void recordContextWindow(String model, int window, boolean provisional, boolean compactionWindow) {
        ContextUsage previous = contextUsage;
        ContextUsage next = new ContextUsage(model,
                Objects.equals(model, previous.model()) ? previous.input() : -1, Math.max(0, window), provisional,
                compactionWindow);
        if (!next.equals(previous)) {
            contextUsage = next;
            fireChange();
        }
    }

    /** Latest request input, including cached input; never added to session totals. */
    public synchronized void recordContextInputTokens(long input) {
        ContextUsage previous = contextUsage;
        ContextUsage next = new ContextUsage(previous.model(), input > 0 ? input : -1,
                previous.window(), previous.provisionalWindow(), previous.compactionWindow());
        if (!next.equals(previous)) {
            contextUsage = next;
            fireChange();
        }
    }

    /** This is last measured INPUT, not live occupancy or the next request's size. */
    public String contextTokenSummary() {
        ContextUsage context = contextUsage;
        if (context.window() <= 0) return "";
        String used = context.input() < 0 ? "?" : formatNumber(context.input());
        String percent = context.input() < 0 ? ""
                : String.format(Locale.ROOT, " %.0f%%", context.input() * 100.0 / context.window());
        return used + "/" + (context.provisionalWindow() ? "~" : "")
                + formatNumber(context.window()) + percent + " last input"
                + (context.compactionWindow() ? " · compact window" : "");
    }

    private void invalidateContextUsage() {
        ContextUsage previous = contextUsage;
        contextUsage = new ContextUsage(previous.model(), -1, previous.window(), previous.provisionalWindow(), previous.compactionWindow());
    }

    // ========================================================================
    // Change listeners (drive live UI surfaces)
    // ========================================================================

    /** Register a cheap listener fired whenever token/compaction/turn counters move. */
    public void addChangeListener(Runnable listener) {
        if (listener != null) changeListeners.add(listener);
    }

    /** Manually notify listeners (e.g. after binding judge metrics or outcome state). */
    public void fireChange() {
        for (Runnable listener : changeListeners) {
            try {
                listener.run();
            } catch (RuntimeException ignored) {
                // A UI redraw failure must never break metric recording.
            }
        }
    }

    // ========================================================================
    // Judge session metrics binding
    // ========================================================================

    /** Bind the judge session's metrics so aggregate surfaces (top bar, summary) can show it. */
    public void setJudgeMetrics(ChatSessionMetrics judge) { this.judgeMetrics = judge; }
    public ChatSessionMetrics getJudgeMetrics() { return judgeMetrics; }

    /** Sum of judge calls from this session and any bound judge session. */
    public int getTotalJudgeCallCount() {
        int total = judgeCallCount.get();
        ChatSessionMetrics judge = judgeMetrics;
        if (judge != null) {
            total += judge.getJudgeCallCount();
        }
        return total;
    }

    public boolean hasActualTokenCounts() {
        return inputTokens.get() > 0 || outputTokens.get() > 0
                || cacheReadTokens.get() > 0 || cacheCreationTokens.get() > 0;
    }

    // ========================================================================
    // Tool tracking
    // ========================================================================

    public void recordToolCall(String toolName, boolean isError, long durationMs) {
        totalToolCalls.incrementAndGet();
        toolCallCounts.computeIfAbsent(toolName, k -> new AtomicInteger(0)).incrementAndGet();
        if (isError) {
            totalToolErrors.incrementAndGet();
            toolErrorCounts.computeIfAbsent(toolName, k -> new AtomicInteger(0)).incrementAndGet();
        }
        totalToolDurationMs.addAndGet(durationMs);
        if (toolName != null && !toolName.isBlank()) {
            synchronized (usageJournalLock) {
                if (pendingToolsForNextRequest.size() < 32) {
                    pendingToolsForNextRequest.add(toolName.strip());
                }
            }
        }
    }

    /**
     * Dedicated tool-payload summary accessors (Task 5). Explicitly SEPARATE from
     * {@link #recordTokenUsage}: calling these never increments provider totals, and
     * recordTokenUsage never feeds these.
     */
    public void recordToolPayloadTokens(long measuredTokens, boolean measured) {
        if (measured && measuredTokens >= 0) {
            toolPayloadTokensMeasured.addAndGet(measuredTokens);
        } else {
            toolPayloadUnmeasured.incrementAndGet();
        }
        fireChange();
    }

    public long getToolPayloadTokensMeasured() {
        return toolPayloadTokensMeasured.get();
    }

    public int getToolPayloadUnmeasuredCount() {
        return toolPayloadUnmeasured.get();
    }

    // ========================================================================
    // Agentic context tracking
    // ========================================================================

    public synchronized void recordCompaction(long tokensBefore, long tokensAfter) {
        invalidateContextUsage();
        compactionEvents.incrementAndGet();
        totalTokensBeforeCompaction.addAndGet(Math.max(0, tokensBefore));
        totalTokensAfterCompaction.addAndGet(Math.max(0, tokensAfter));
        lastCompactionBeforeTokens = tokensBefore;
        lastCompactionAfterTokens = tokensAfter;
        fireChange();
    }

    /**
     * A compaction the provider ran on a session it owns. Only the event is
     * known, so the tokens-saved totals are left alone.
     */
    public synchronized void recordProviderCompaction() {
        invalidateContextUsage();
        compactionEvents.incrementAndGet();
        fireChange();
    }

    public long getLastCompactionBeforeTokens() { return lastCompactionBeforeTokens; }
    public long getLastCompactionAfterTokens() { return lastCompactionAfterTokens; }
    public long getTotalTokensBeforeCompaction() { return totalTokensBeforeCompaction.get(); }
    public long getTotalTokensSavedByCompaction() {
        return Math.max(0, totalTokensBeforeCompaction.get() - totalTokensAfterCompaction.get());
    }

    // ========================================================================
    // RAG tracking
    // ========================================================================

    public void recordRagQuery(int docsRetrieved) {
        ragQueries.incrementAndGet();
        documentsRetrieved.addAndGet(docsRetrieved);
    }

    // ========================================================================
    // Queue tracking
    // ========================================================================

    public void recordMessageQueued() { messagesQueued.incrementAndGet(); }
    public void recordMessageAutoDequeued() { messagesAutoDequeued.incrementAndGet(); }
    public void recordTaskBackgrounded() { tasksBackgrounded.incrementAndGet(); }

    // ========================================================================
    // Getters for display
    // ========================================================================

    public String getSessionId() { return sessionId; }
    public Instant getSessionStart() { return sessionStart; }
    public Duration getSessionDuration() { return Duration.between(sessionStart, Instant.now()); }
    public int getUserTurns() { return userTurns.get(); }
    public int getAssistantTurns() { return assistantTurns.get(); }
    public int getTotalTurns() { return userTurns.get() + assistantTurns.get(); }
    public long getInputTokens() { return inputTokens.get(); }
    public long getOutputTokens() { return outputTokens.get(); }
    public long getTotalInputTokens() {
        return inputTokens.get() + cacheReadTokens.get() + cacheCreationTokens.get();
    }
    public long getTotalTokens() { return getTotalInputTokens() + outputTokens.get(); }
    public long getCacheReadTokens() { return cacheReadTokens.get(); }
    public long getCacheCreationTokens() { return cacheCreationTokens.get(); }
    public long getEstimatedInputTokens() { return estimatedInputChars.get() / 4; }
    public long getEstimatedOutputTokens() { return estimatedOutputChars.get() / 4; }
    public long getTotalApiLatencyMs() { return totalApiLatencyMs.get(); }
    public int getApiCalls() { return apiCalls.get(); }
    public double getAvgResponseTimeMs() { return apiCalls.get() > 0 ? (double) totalApiLatencyMs.get() / apiCalls.get() : 0; }
    public int getTotalToolCalls() { return totalToolCalls.get(); }
    public int getTotalToolErrors() { return totalToolErrors.get(); }
    public long getTotalToolDurationMs() { return totalToolDurationMs.get(); }
    public int getCompactionEvents() { return compactionEvents.get(); }
    public int getRagQueries() { return ragQueries.get(); }
    public int getDocumentsRetrieved() { return documentsRetrieved.get(); }
    public int getMessagesQueued() { return messagesQueued.get(); }
    public int getMessagesAutoDequeued() { return messagesAutoDequeued.get(); }
    public int getTasksBackgrounded() { return tasksBackgrounded.get(); }
    public Map<String, AtomicInteger> getToolCallCounts() { return toolCallCounts; }

    /**
     * The session's tool counts so far. Take one when a turn starts and call
     * {@link ToolTally#since} when it ends to get that turn's calls, whether
     * Kompile or the provider ran them.
     */
    public ToolTally toolTally() {
        Map<String, Integer> byTool = new TreeMap<>();
        toolCallCounts.forEach((name, count) -> byTool.put(name, count.get()));
        return new ToolTally(totalToolCalls.get(), totalToolErrors.get(), byTool);
    }

    /** Tool calls, failed calls, and calls per tool name. */
    public record ToolTally(int calls, int errors, Map<String, Integer> byTool) {
        public ToolTally {
            byTool = byTool == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(byTool));
        }

        /** The calls recorded after {@code earlier} was taken. */
        public ToolTally since(ToolTally earlier) {
            if (earlier == null) return this;
            Map<String, Integer> added = new TreeMap<>();
            byTool.forEach((name, count) -> {
                int delta = count - earlier.byTool().getOrDefault(name, 0);
                if (delta > 0) added.put(name, delta);
            });
            return new ToolTally(Math.max(0, calls - earlier.calls()),
                    Math.max(0, errors - earlier.errors()), added);
        }
    }

    // ========================================================================
    // Performance harness tracking
    // ========================================================================

    /**
     * Record an escape event of the given type. Null or blank types are normalised to
     * {@code "unknown"} so callers can always retrieve counts via
     * {@link #getEscapesByType()}{@code .get("unknown")}.
     */
    public void recordEscape(String type) {
        escapeCount.incrementAndGet();
        String effective = (type != null && !type.isBlank()) ? type : "unknown";
        escapesByType.computeIfAbsent(effective, k -> new AtomicInteger(0)).incrementAndGet();
    }

    /** Increment the judge-call counter. */
    public void recordJudgeCall() {
        judgeCallCount.incrementAndGet();
    }

    /** Increment the model-swap counter. */
    public void recordModelSwap() {
        modelSwapCount.incrementAndGet();
    }

    /**
     * Record a quality score for the given model. Negative values are ignored.
     */
    public void recordQualityScore(String model, double score) {
        if (score < 0 || model == null) return;
        qualityScoresByModel.computeIfAbsent(model, k -> Collections.synchronizedList(new ArrayList<>()))
                .add(score);
    }

    /** Increment the subagents-spawned counter. */
    public void recordSubagentSpawned() {
        subagentsSpawned.incrementAndGet();
    }

    /**
     * Accumulate thinking tokens. Non-positive values are ignored.
     */
    public void recordThinkingTokens(long tokens) {
        if (tokens > 0) {
            thinkingTokens.addAndGet(tokens);
        }
    }

    public int getEscapeCount() { return escapeCount.get(); }

    /** Returns a live, unmodifiable view of escape counts keyed by type. */
    public Map<String, AtomicInteger> getEscapesByType() {
        return Collections.unmodifiableMap(escapesByType);
    }

    public int getJudgeCallCount() { return judgeCallCount.get(); }

    public int getModelSwapCount() { return modelSwapCount.get(); }

    public int getSubagentsSpawned() { return subagentsSpawned.get(); }

    public long getThinkingTokens() { return thinkingTokens.get(); }

    /**
     * Returns a snapshot map of all quality scores recorded per model.
     */
    public Map<String, List<Double>> getQualityScoresByModel() {
        Map<String, List<Double>> snapshot = new LinkedHashMap<>();
        qualityScoresByModel.forEach((model, scores) -> {
            synchronized (scores) {
                snapshot.put(model, new ArrayList<>(scores));
            }
        });
        return Collections.unmodifiableMap(snapshot);
    }

    /**
     * Returns the average quality score per model, computed from all recorded scores.
     * Models with no scores are excluded.
     */
    public Map<String, Double> getAvgScoreByModel() {
        Map<String, Double> result = new LinkedHashMap<>();
        qualityScoresByModel.forEach((model, scores) -> {
            synchronized (scores) {
                if (!scores.isEmpty()) {
                    double avg = scores.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
                    result.put(model, avg);
                }
            }
        });
        return Collections.unmodifiableMap(result);
    }

    /**
     * Compact, provider-neutral one-line token summary for live UI surfaces
     * (top bar, activity rows, session summary).
     * Format: {@code ↑in ↓out Σtotal [· N compact]} using actual API counts
     * when available, otherwise {@code ~N est.} character-based estimates.
     */
    public String compactTokenSummary() {
        StringBuilder sb = new StringBuilder();
        if (hasActualTokenCounts()) {
            // The input arrow includes cached input, just like the total. The
            // disjoint billing categories remain available through the getters/JSON.
            sb.append('\u2191').append(formatNumber(getTotalInputTokens()))
              .append(" \u2193").append(formatNumber(getOutputTokens()))
              .append(" \u03a3").append(formatNumber(getTotalTokens()));
        } else {
            long est = getEstimatedInputTokens() + getEstimatedOutputTokens();
            if (est > 0) {
                sb.append('~').append(formatNumber(est)).append(" est. tokens");
            }
        }
        // What the tokens are spending: the plan's own quota %, then dollars for per-token accounts.
        String quota = quotaSummary();
        if (!quota.isEmpty()) sb.append(sb.length() > 0 ? " · " : "").append(quota);
        String cost = hasActualTokenCounts() ? costSummary() : "";
        if (!cost.isEmpty()) sb.append(" · ").append(cost);
        int compactions = compactionEvents.get();
        if (compactions > 0) {
            if (sb.length() > 0) sb.append(" \u00b7 ");
            sb.append(compactions).append(" compact");
        }
        return sb.toString();
    }

    /**
     * Compact summary for the bound judge session, empty when no judge metrics
     * exist or the judge has not recorded any tokens or calls yet.
     */
    public String judgeTokenSummary() {
        ChatSessionMetrics judge = judgeMetrics;
        if (judge == null) return "";
        String tokens = judge.compactTokenSummary();
        int calls = judge.getJudgeCallCount();
        StringBuilder sb = new StringBuilder();
        if (calls > 0) sb.append(calls).append(calls == 1 ? " call" : " calls");
        if (!tokens.isEmpty()) {
            if (sb.length() > 0) sb.append(" \u00b7 ");
            sb.append(tokens);
        }
        return sb.toString();
    }

    // ========================================================================
    // Formatted output
    // ========================================================================

    public String formatDuration(Duration d) {
        long hours = d.toHours();
        long minutes = d.toMinutesPart();
        long seconds = d.toSecondsPart();
        if (hours > 0) return hours + "h " + minutes + "m " + seconds + "s";
        if (minutes > 0) return minutes + "m " + seconds + "s";
        return seconds + "s";
    }

    /**
     * Formats a number with comma separators.
     */
    private String formatNumber(long n) {
        if (n < 1000) return String.valueOf(n);
        return String.format("%,d", n);
    }

    /**
     * Returns the top N tools by call count.
     */
    public List<Map.Entry<String, Integer>> getTopTools(int n) {
        List<Map.Entry<String, Integer>> entries = new ArrayList<>();
        toolCallCounts.forEach((k, v) -> entries.add(Map.entry(k, v.get())));
        entries.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        return entries.subList(0, Math.min(n, entries.size()));
    }

    // ========================================================================
    // JSON serialization for metrics file
    // ========================================================================

    public ObjectNode toJson(ObjectMapper mapper) {
        ObjectNode root = mapper.createObjectNode();

        // Session info
        ObjectNode session = mapper.createObjectNode();
        session.put("sessionId", sessionId);
        session.put("started", sessionStart.toString());
        session.put("ended", Instant.now().toString());
        session.put("durationSeconds", getSessionDuration().getSeconds());
        if (provider != null) session.put("provider", provider);
        if (model != null) session.put("model", model);
        if (agentName != null) session.put("agent", agentName);
        session.put("ragEnabled", ragEnabled);
        root.set("session", session);

        // Turns
        ObjectNode turns = mapper.createObjectNode();
        turns.put("user", userTurns.get());
        turns.put("assistant", assistantTurns.get());
        turns.put("system", systemEvents.get());
        turns.put("total", getTotalTurns());
        root.set("turns", turns);

        // Tokens
        ObjectNode tokens = mapper.createObjectNode();
        if (hasActualTokenCounts()) {
            tokens.put("input", inputTokens.get());
            tokens.put("output", outputTokens.get());
            tokens.put("total", getTotalTokens());
            if (cacheReadTokens.get() > 0) tokens.put("cacheRead", cacheReadTokens.get());
            if (cacheCreationTokens.get() > 0) tokens.put("cacheCreation", cacheCreationTokens.get());
        }
        tokens.put("estimatedInput", getEstimatedInputTokens());
        tokens.put("estimatedOutput", getEstimatedOutputTokens());
        tokens.put("estimatedTotal", getEstimatedInputTokens() + getEstimatedOutputTokens());
        root.set("tokens", tokens);

        // Current context is a separate snapshot, never cumulative billed session tokens.
        ContextUsage measuredContext = contextUsage;
        ObjectNode context = root.putObject("context");
        context.put("model", measuredContext.model());
        context.put("window", measuredContext.window());
        context.put("provisionalWindow", measuredContext.provisionalWindow());
        if (measuredContext.input() >= 0) context.put("lastInputTokens", measuredContext.input());
        else context.putNull("lastInputTokens");

        // Timing
        ObjectNode timing = mapper.createObjectNode();
        timing.put("totalApiLatencyMs", totalApiLatencyMs.get());
        timing.put("apiCalls", apiCalls.get());
        timing.put("avgResponseTimeMs", Math.round(getAvgResponseTimeMs()));
        if (longestTurnMs.get() > 0) timing.put("longestTurnMs", longestTurnMs.get());
        if (shortestTurnMs.get() < Long.MAX_VALUE) timing.put("shortestTurnMs", shortestTurnMs.get());
        root.set("timing", timing);

        // Tools
        ObjectNode tools = mapper.createObjectNode();
        tools.put("totalCalls", totalToolCalls.get());
        tools.put("totalErrors", totalToolErrors.get());
        tools.put("totalDurationMs", totalToolDurationMs.get());
        if (toolPayloadTokensMeasured.get() > 0 || toolPayloadUnmeasured.get() > 0) {
            tools.put("payloadTokensMeasured", toolPayloadTokensMeasured.get());
            tools.put("payloadUnmeasured", toolPayloadUnmeasured.get());
        }
        ObjectNode toolBreakdown = mapper.createObjectNode();
        toolCallCounts.forEach((k, v) -> toolBreakdown.put(k, v.get()));
        tools.set("breakdown", toolBreakdown);
        root.set("tools", tools);

        // Agentic context
        ObjectNode agentic = mapper.createObjectNode();
        agentic.put("compactions", compactionEvents.get());
        if (totalTokensBeforeCompaction.get() > 0) {
            agentic.put("compactionTokensBefore", totalTokensBeforeCompaction.get());
            agentic.put("compactionTokensAfter", totalTokensAfterCompaction.get());
            agentic.put("tokensSavedByCompaction", getTotalTokensSavedByCompaction());
            if (lastCompactionBeforeTokens > 0) {
                agentic.put("lastCompactionBefore", lastCompactionBeforeTokens);
                agentic.put("lastCompactionAfter", lastCompactionAfterTokens);
            }
        }
        root.set("agentic", agentic);

        // RAG
        if (ragEnabled || ragQueries.get() > 0) {
            ObjectNode rag = mapper.createObjectNode();
            rag.put("queries", ragQueries.get());
            rag.put("documentsRetrieved", documentsRetrieved.get());
            root.set("rag", rag);
        }

        // Queue
        if (messagesQueued.get() > 0 || tasksBackgrounded.get() > 0) {
            ObjectNode queue = mapper.createObjectNode();
            queue.put("messagesQueued", messagesQueued.get());
            queue.put("messagesAutoDequeued", messagesAutoDequeued.get());
            queue.put("tasksBackgrounded", tasksBackgrounded.get());
            root.set("queue", queue);
        }

        // Outcome
        if (sessionOutcome != null) {
            ObjectNode outcome = mapper.createObjectNode();
            outcome.put("outcome", sessionOutcome.name());
            if (outcomeReason != null) outcome.put("reason", outcomeReason);
            if (taskPrompt != null) outcome.put("taskPrompt", taskPrompt);
            root.set("outcome", outcome);
        }

        // Escapes
        if (escapeCount.get() > 0) {
            ObjectNode escapes = mapper.createObjectNode();
            escapes.put("totalEscapes", escapeCount.get());
            ObjectNode byType = mapper.createObjectNode();
            escapesByType.forEach((k, v) -> byType.put(k, v.get()));
            escapes.set("byType", byType);
            root.set("escapes", escapes);
        }

        // Quality scores
        if (!qualityScoresByModel.isEmpty()) {
            ObjectNode scores = mapper.createObjectNode();
            getAvgScoreByModel().forEach(scores::put);
            root.set("qualityScores", scores);
        }

        // Judge session summary (tokens + calls aggregated from the bound judge)
        ChatSessionMetrics judge = judgeMetrics;
        if (judge != null) {
            ObjectNode judgeNode = mapper.createObjectNode();
            judgeNode.put("judgeCalls", judge.getJudgeCallCount());
            judgeNode.put("inputTokens", judge.getInputTokens());
            judgeNode.put("outputTokens", judge.getOutputTokens());
            judgeNode.put("totalTokens", judge.getTotalTokens());
            root.set("judge", judgeNode);
        }

        // Harness fields in agentic section
        ObjectNode agenticNode = (ObjectNode) root.get("agentic");
        if (judgeCallCount.get() > 0) agenticNode.put("judgeCalls", judgeCallCount.get());
        if (modelSwapCount.get() > 0) agenticNode.put("modelSwaps", modelSwapCount.get());
        if (thinkingTokens.get() > 0) agenticNode.put("thinkingTokens", thinkingTokens.get());
        if (subagentsSpawned.get() > 0) agenticNode.put("subagentsSpawned", subagentsSpawned.get());

        return root;
    }

    /**
     * Saves metrics to a JSON file alongside the transcript.
     */
    /** Publish completed usage/compaction events while the session is still running. */
    public void enableLivePersistence(Path metricsFile, ObjectMapper mapper) {
        if (metricsFile == null) return;
        addChangeListener(() -> saveToFile(metricsFile, mapper));
        saveToFile(metricsFile, mapper);
    }

    public synchronized void saveToFile(Path metricsFile, ObjectMapper mapper) {
        Path temporary = null;
        try {
            Path target = metricsFile.toAbsolutePath();
            Files.createDirectories(target.getParent());
            String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(toJson(mapper));
            temporary = Files.createTempFile(target.getParent(), ".metrics-", ".tmp");
            Files.writeString(temporary, json);
            try {
                Files.move(temporary, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("Warning: Failed to save session metrics: " + e.getMessage());
        } finally {
            if (temporary != null) try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
        }
    }

    // ========================================================================
    // Per-turn metric record
    // ========================================================================

    public static class TurnMetric {
        public final Instant timestamp;
        public final String role;
        public final int chars;
        public final long durationMs;

        public TurnMetric(Instant timestamp, String role, int chars, long durationMs) {
            this.timestamp = timestamp;
            this.role = role;
            this.chars = chars;
            this.durationMs = durationMs;
        }
    }

    /**
     * Record of a role change event during the session.
     */
    public static class RoleChangeEvent {
        public final String newRole;
        public final String oldRole;
        public final Instant timestamp;

        public RoleChangeEvent(String newRole, String oldRole, Instant timestamp) {
            this.newRole = newRole;
            this.oldRole = oldRole;
            this.timestamp = timestamp;
        }
    }
}

/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

/**
 * Progress observations streamed from a provider. Moved verbatim from
 * {@code ProviderActivityListener}; the nested interface keeps
 * its original call contract.
 */
public interface ProviderActivityListener {
    void onToolStart(String callId, String name, String input);
    default void onToolInput(String callId, String name, String input) { }
    default void onToolOutput(String callId, String name, String output) { }
    default void onToolProgress(String callId, String name, long elapsedMillis) { }
    /** Transient provider phase, not transcript text. */
    default void onActivity(String label) { }
    /**
     * A fragment of tool-call arguments as the model streams them. Their tokens
     * are output the request's usage reports when it ends.
     */
    default void onToolInputDelta(String delta) { }
    void onToolComplete(String callId, String name, String output,
                        int exitCode, boolean error);
    /** Settled usage deltas, never cumulative SSE snapshots; input/cache categories are disjoint. */
    default void onTokenUsage(long input, long output,
                              long cacheRead, long cacheCreation) { }
    /**
     * The cache writes of the usage that {@link #onTokenUsage} reports next, split by the
     * lifetime the provider reported ({@code cacheWrite5m} ephemeral 5-minute, {@code cacheWrite1h}
     * ephemeral 1-hour). Called right before that {@code onTokenUsage}, and only when the
     * provider reports a split; the writes it does not cover are priced at the source's default.
     */
    default void onCacheWriteTtl(long cacheWrite5m, long cacheWrite1h) { }
    /**
     * What the provider says the usage that {@link #onTokenUsage} reports next cost, in USD
     * (OpenRouter's {@code usage.cost}, OpenCode's message {@code cost}). Called right before that
     * {@code onTokenUsage}, and only when the provider reports one; 0 is a reported zero.
     */
    default void onVendorCost(double usd) { }
    /**
     * Who paid for the usage {@link #onTokenUsage} reports next and what it counted against a
     * plan's limits, when the provider says (OpenCode's {@code usage.opencode}): {@code billingSource}
     * names the payer ({@code go}, {@code go-plus}, ... for a plan; {@code balance}, {@code free},
     * {@code byok}); {@code planAllowanceUsd} is the request's charge in dollars of the plan's
     * monthly limit, null when not reported. Called right before that {@code onTokenUsage}.
     */
    default void onPlanCharge(String billingSource, Double planAllowanceUsd) { }
    /**
     * The opaque key of the vendor account the usage reported next is charged to, when the
     * provider says whose it is (Claude Code's session owner). Reported before that usage.
     */
    default void onUsageAccount(String account) { }
    /**
     * The model that served the usage {@link #onTokenUsage} reports next, when the provider names
     * it (Claude Code's stream): a requested alias such as {@code default} is not a model. Reported
     * before that usage; a route that names none never calls it.
     */
    default void onServedModel(String model) { }
    /** Latest main-thread request input, including cache; not a billing delta. */
    default void onContextUsage(long inputTokens) { }
    /** Limits the native provider actually enforces, when it reports them. */
    default void onModelLimits(int contextWindow, int maxOutputTokens) { }
    default void onNotice(String text) { }
    default void onCompactionStarted() { }
    /** A harmless abort/no-op, not a context-overflow failure. */
    default void onCompactionSkipped(String detail) { }
    /**
     * The provider compacted a session it owns. {@code trigger} is its reason
     * ({@code auto}, {@code manual}), empty when not reported;
     * {@code tokensBefore} is 0 when not reported.
     */
    default void onCompacted(String trigger, long tokensBefore) { }
    /** The provider failed to compact a session it owns; {@code detail} may be empty. */
    default void onCompactionFailed(String detail) { }
    /**
     * The provider made {@code steps} more model requests in the agent loop it runs
     * for the turn (Claude Code, OpenCode); calls add up. Routes whose tool loop
     * Kompile runs make one request per call and report none.
     */
    default void onSteps(int steps) { }
    /**
     * The provider's model finished a response without asking for a tool: it tried to end
     * the turn. The provider may still keep the turn going (a Claude Code {@code Stop} hook
     * that blocks), in which case more output follows before the call returns.
     */
    default void onModelEndedTurn() { }
}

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

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.TokenUsageJournal.Detail;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.function.LongSupplier;

/**
 * Journals one subagent's settled usage into its own session's token journal, stamped with
 * the parent chat and the model-turn time spent since the previous entry, so the project
 * token dashboards ({@code /dashboard-tokens}, {@code /dashboard-timeline tokens}) count
 * subagents and can show each one's tokens and runtime. Every subagent lane (native, vendor
 * CLI, server) writes through this one class; a top-level chat journals through
 * {@code ChatSessionMetrics} instead, so no usage is journaled twice.
 */
public final class SubagentUsageJournal {

    private final Path journal;
    private final String sessionId;
    private final String parentSessionId;
    private final String projectDirectory;
    private final String agent;
    private final LongSupplier activeMillis;
    private volatile String provider;
    private volatile String model;
    /** The model the run asked for, when the provider reports another one served it. */
    private volatile String requested;
    private volatile String account;
    private long journaledActiveMillis;
    private boolean warned;

    /**
     * @param activeMillis the run's cumulative model-turn time; each entry carries its growth
     * @param alreadyJournaledMillis the part of {@code activeMillis} earlier runs journaled
     *        (a resume restores it), so it is never counted twice
     */
    SubagentUsageJournal(Path conversationsDir, String sessionId, String parentSessionId, Path projectDirectory,
                         String agent, String provider, String model, LongSupplier activeMillis,
                         long alreadyJournaledMillis) {
        this.journaledActiveMillis = Math.max(0, alreadyJournaledMillis);
        this.journal = TokenUsageJournal.pathFor(conversationsDir, sessionId);
        this.sessionId = sessionId;
        // A child launched with no parent session still counts; it is attributed to itself.
        this.parentSessionId = parentSessionId == null || parentSessionId.isBlank() ? sessionId : parentSessionId;
        Path project = projectDirectory != null ? projectDirectory : Path.of(System.getProperty("user.dir"));
        this.projectDirectory = project.toAbsolutePath().normalize().toString();
        this.agent = agent;
        this.provider = provider;
        this.model = model;
        this.activeMillis = activeMillis;
    }

    /** A journal under {@code ~/.kompile/conversations} for one subagent run. */
    public static SubagentUsageJournal open(String sessionId, String parentSessionId, Path projectDirectory,
                                            String agent, String provider, String model, LongSupplier activeMillis,
                                            long alreadyJournaledMillis) {
        if (sessionId == null || sessionId.isBlank()) return null;
        return new SubagentUsageJournal(KompileHome.homeDirectory().toPath().resolve("conversations"),
                sessionId, parentSessionId, projectDirectory, agent, provider, model, activeMillis,
                alreadyJournaledMillis);
    }

    /** The route can change mid-run (failover); later entries carry the model that served them. */
    public void route(String provider, String model) {
        if (provider != null && !provider.isBlank()) this.provider = provider;
        if (model != null && !model.isBlank()) this.model = model;
    }

    /**
     * The name the run asked for ({@code opus}, {@code default}); entries whose served model differs
     * keep it, which is how reports learn what an alias meant. Blank leaves it unchanged.
     */
    public void requested(String next) {
        if (next != null && !next.isBlank()) this.requested = next;
    }

    /** The vendor account later entries are charged to (a {@code UsageAccounts} key); blank leaves it unchanged. */
    public void account(String next) {
        if (next != null && !next.isBlank()) this.account = next;
    }

    /** One settled request's usage with no lifetime split, on Kompile's own route. Never throws. */
    public void record(long input, long output, long cacheRead, long cacheCreation) {
        record(input, output, cacheRead, cacheCreation, 0, 0, Detail.SOURCE_KOMPILE);
    }

    /**
     * One settled request's usage. {@code cacheWrite5m} and {@code cacheWrite1h} are the cache
     * writes whose lifetime the provider reported (0 when it did not); {@code source} names the
     * route ({@code claude-code} for a Claude Code child, {@code kompile} otherwise) and selects
     * the default lifetime for the writes not split. Never throws: accounting must not disturb the run.
     */
    public void record(long input, long output, long cacheRead, long cacheCreation,
                       long cacheWrite5m, long cacheWrite1h, String source) {
        record(input, output, cacheRead, cacheCreation, cacheWrite5m, cacheWrite1h, source, null);
    }

    /** As above, with the cost the provider reported for the request (null when it reported none). */
    public void record(long input, long output, long cacheRead, long cacheCreation,
                       long cacheWrite5m, long cacheWrite1h, String source, Double vendorCostUsd) {
        record(input, output, cacheRead, cacheCreation, cacheWrite5m, cacheWrite1h, source, vendorCostUsd, null);
    }

    /** As above, with who the provider said paid and the request's plan charge (null when unsaid). */
    public synchronized void record(long input, long output, long cacheRead, long cacheCreation,
                                    long cacheWrite5m, long cacheWrite1h, String source, Double vendorCostUsd,
                                    TokenUsageJournal.PlanCharge planCharge) {
        long in = Math.max(0, input), out = Math.max(0, output);
        long read = Math.max(0, cacheRead), write = Math.max(0, cacheCreation);
        if (in + out + read + write == 0) return;
        long w5 = Math.min(write, Math.max(0, cacheWrite5m));
        long w1 = Math.min(write - w5, Math.max(0, cacheWrite1h));
        long active = activeMillis == null ? 0 : Math.max(0, activeMillis.getAsLong());
        long sinceLast = Math.max(0, active - journaledActiveMillis);
        journaledActiveMillis = Math.max(journaledActiveMillis, active);
        String served = model, asked = requested;
        try {
            TokenUsageJournal.append(journal, new TokenUsageJournal.Entry(Instant.now(), sessionId, projectDirectory,
                    agent, provider, served, in, out, read, write, parentSessionId, sinceLast,
                    new Detail(w5, w1, source == null || source.isBlank() ? Detail.SOURCE_KOMPILE : source,
                            null, null, null, null, vendorCostUsd, null)
                            .withAccount(account)
                            .withRequestedModel(asked != null && !asked.equals(served) ? asked : null)
                            .withPlanCharge(planCharge)));
        } catch (IOException | RuntimeException unwritable) {
            if (!warned) {
                warned = true;
                System.err.println("Warning: subagent token usage not journaled (" + sessionId + "): "
                        + unwritable.getMessage());
            }
        }
    }

    Path file() { return journal; }
}

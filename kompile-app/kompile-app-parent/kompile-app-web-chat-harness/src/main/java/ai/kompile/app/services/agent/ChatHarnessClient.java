/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.app.services.agent;

import ai.kompile.app.web.dto.AgentChatRequest;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;

/** Browser-facing transport adapter for the authoritative kompile-cli-main chat harness. */
public interface ChatHarnessClient {

    /** Terminal outcome of a server-initiated background persistent chat turn. */
    record BackgroundChatResult(String runId, String sessionId, boolean success, String output, String error) { }

    /** Canonical working directory + browser session identity associated with a live/replayable run. */
    record RunSessionTarget(String workingDirectory, String sessionId) { }

    /** Start one asynchronous harness turn and return its cancellable run id. */
    String executeChat(AgentChatRequest request, SseEmitter emitter);

    /** Start one asynchronous harness turn tagged with the originating client's subscriber id. */
    default String executeChat(AgentChatRequest request, SseEmitter emitter, String clientId) {
        return executeChat(request, emitter);
    }

    /**
     * Start one asynchronous persistent harness turn without an initial browser SSE subscriber.
     * The turn stays live, persistent, and reconnectable in the Web Harness UI via
     * {@link #activeRun} / {@link #reconnect}.
     */
    default String startBackgroundChat(
            AgentChatRequest request,
            java.util.function.Consumer<BackgroundChatResult> onComplete) {
        throw new UnsupportedOperationException("Background persistent chat turns unavailable");
    }

    /** Cancel an exact run owned by this client. */
    boolean cancel(String runId);

    /** Write a control to an exact active run; execution is acknowledged separately over SSE. */
    default Map<String, Object> control(String runId, JsonNode frame) {
        return Map.of("accepted", false, "message", "Live controls unavailable");
    }

    /** Attach to buffered/live events of an existing run; never starts model work. */
    default void reconnect(String runId, long after, SseEmitter emitter) {
        throw new IllegalStateException("Run replay unavailable");
    }

    /**
     * Attach to buffered/live events of an existing run as {@code clientId}. Distinct clients
     * receive concurrent read access without superseding one another.
     */
    default void reconnect(String runId, long after, SseEmitter emitter, String clientId) {
        reconnect(runId, after, emitter);
    }

    /** Look up the canonical (workingDirectory, sessionId) target of an active or replayable run. */
    default java.util.Optional<RunSessionTarget> resolveRunSession(String runId) {
        return java.util.Optional.empty();
    }

    /** Broadcast an out-of-band control lease update to all subscribers watching this chat's live run. */
    default void broadcastLeaseChange(String workingDirectory, String sessionId, Map<String, Object> leaseEvent) {
        // Optional live SSE fan-out.
    }

    /** Find server-owned work after a browser loses its run checkpoint; never starts a process. */
    default Map<String, Object> activeRun(String browserSessionId, String workingDirectory) {
        return Map.of();
    }

    /** Session IDs (browser and harness) currently executing an active server-owned web chat turn. */
    default java.util.Set<String> activeSessionIds() {
        return java.util.Set.of();
    }

    /** Non-secret harness/provider/persona capabilities for a project directory. */
    JsonNode capabilities(String workingDirectory, boolean refresh);

    default JsonNode capabilities(String workingDirectory, boolean refresh, String sessionId) {
        return capabilities(workingDirectory, refresh);
    }

    /**
     * Quiet session-configuration snapshot (model / role / fast / reminders /
     * loops / queue menus) resolved headlessly through the CLI. Sends no chat
     * messages and writes no transcript entries. {@code modelVendor} scopes
     * the model section to one vendor's models (quiet vendor browsing).
     */
    default JsonNode configSnapshot(String browserSessionId, String workingDirectory,
                                    String modelVendor) {
        throw new IllegalStateException("Session configuration snapshot unavailable");
    }

    /**
     * Approves a gate of the workflow team a browser session recorded, between runs, as
     * {@code /workflow approve} does in the terminal; an empty {@code gate} approves the one
     * that blocks next. Returns {@code ok} and a {@code message}, and on success the
     * {@code workflow}, the {@code gate} approved and every gate {@code approved} so far.
     */
    default Map<String, Object> approveWorkflowGate(String browserSessionId, String workingDirectory,
                                                    String gate) {
        throw new IllegalStateException("Workflow gate approval unavailable");
    }

    /**
     * The session's insights as the terminal's dashboard area shows them (judge flags, tool
     * counts and latency, the last test milestone, crawl progress), read headlessly through the
     * CLI. Starts no model work and writes no transcript entry. Returns the rows ({@code lines},
     * {@code live}, ...) or {@code available:false} with a {@code status}.
     */
    default JsonNode insightsSnapshot(String browserSessionId, String workingDirectory) {
        throw new IllegalStateException("Session insights unavailable");
    }

    /**
     * One topic's insights report over every session, as the CLI's {@code insights} tool answers it
     * ({@code headline}, {@code text}, optional {@code chart}), read headlessly through the CLI. For
     * the topics only the CLI reads, such as the project's crawls and graphs, and the overview.
     * Starts no model work and writes no transcript entry. Returns {@code available:false} with a
     * {@code status} when the CLI cannot answer.
     *
     * @throws IllegalArgumentException when the topic or question is invalid, or the CLI knows no
     *                                  such topic
     */
    default JsonNode insightsReport(String topic, String question, String workingDirectory) {
        throw new IllegalStateException("Insights reports unavailable");
    }

    /**
     * Runs an allowlisted read-only CLI report slash command ({@code /cost}, {@code /usage}, or
     * {@code /dashboard}) headlessly through {@code web-json} and returns
     * {@code {ok, command, status, text, data?}}.
     */
    default JsonNode readOnlyReportCommand(String rawCommand, String sessionId, String workingDirectory) {
        throw new IllegalStateException("Report command unavailable");
    }

    /**
     * Follows the session's activity journal, as {@code /timeline follow} does in the terminal: one
     * harness prints a page whenever the journal changes, and each is sent to {@code emitter} as a
     * {@code timeline} event, then a {@code timeline_end}. The harness stops when the emitter
     * completes, times out or fails. Read-only: no model work, no transcript entry.
     *
     * @throws IllegalArgumentException when the session or working directory is invalid
     * @throws IllegalStateException    when no follow can start now
     */
    default void followTimeline(String browserSessionId, String workingDirectory, SseEmitter emitter) {
        throw new IllegalStateException("Timeline follow unavailable");
    }

    default void followTimeline(String browserSessionId, String workingDirectory, SseEmitter emitter, String clientId) {
        followTimeline(browserSessionId, workingDirectory, emitter);
    }

    /** Quiet wizard operation; credentials are supplied on stdin, never process arguments. */
    default JsonNode setupChat(String workingDirectory, JsonNode payload) {
        throw new IllegalStateException("Chat setup unavailable");
    }

    /**
     * The CLI wizard for an existing chat: {@code catalog} lists its choices seeded from the
     * chat's current route, {@code update} rewrites that route. The browser session id is mapped
     * to the harness session id the chat's turns use.
     */
    default JsonNode setupSession(String browserSessionId, String workingDirectory, String action,
                                  JsonNode selection) {
        throw new IllegalStateException("Session setup unavailable");
    }

    /** Model context budget projected from {@link #capabilities}. */
    Map<String, Object> contextBudget(String agentName, String workingDirectory);

    /** Session-scoped model context budget so switched/local models show their real window. */
    default Map<String, Object> contextBudget(String agentName, String workingDirectory, String sessionId) {
        return contextBudget(agentName, workingDirectory, sessionId, false);
    }

    /** Session-scoped model context budget with optional cache bypass. */
    default Map<String, Object> contextBudget(String agentName, String workingDirectory,
                                              String sessionId, boolean refresh) {
        return contextBudget(agentName, workingDirectory);
    }

    /** Persist session-scoped context window / auto-compaction settings and return the refreshed budget. */
    default Map<String, Object> updateContextSettings(String browserSessionId, String workingDirectory,
                                                      JsonNode settings) {
        throw new IllegalStateException("Context settings update unavailable");
    }

    /** Manually compact a harness chat session's durable conversation ledger. */
    default Map<String, Object> compact(String browserSessionId, String workingDirectory, String focusInstruction) {
        return Map.of(
                "compacted", false,
                "managedBy", "kompile-cli-main",
                "reason", "Manual compaction is not supported by this harness client");
    }
}

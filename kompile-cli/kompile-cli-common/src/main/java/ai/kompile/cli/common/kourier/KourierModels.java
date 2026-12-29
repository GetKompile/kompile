/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.kourier;

import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.RichTurn;
import java.util.List;

/**
 * Shared JSON-serializable domain records for Kompile Kourier (multi-peer scheduling,
 * active conversation event indexing, and shared inboxes).
 */
public final class KourierModels {

    public static final String LOCAL_PEER = "local";

    private KourierModels() { }

    public enum AgentStatus {
        ACTIVE,
        BLOCKED,
        CONCLUDED
    }

    public enum BlockedKind {
        NONE,
        APPROVAL,
        QUESTION,
        STALLED,
        ERROR,
        COORDINATION_WAIT,
        INBOX_PENDING
    }

    public enum ScheduleKind {
        REMINDER,
        RECURRING_TASK
    }

    public enum ScheduleType {
        ONCE,
        INTERVAL,
        CRON
    }

    public enum ScheduleActionMode {
        NOTIFY_INBOX,
        RUN_PROMPT
    }

    public enum ScheduleStatus {
        ACTIVE,
        PAUSED,
        COMPLETED,
        FAILED
    }

    public enum InboxItemKind {
        BLOCKED_AGENT,
        CONCLUDED_AGENT,
        PEER_MESSAGE,
        CHANNEL_INBOX,
        REMINDER_FIRED,
        SCHEDULE_RUN
    }

    public enum Priority {
        URGENT,
        HIGH,
        NORMAL,
        LOW
    }

    public enum TriageState {
        UNREAD,
        READ,
        ACKED,
        SNOOZED,
        ARCHIVED
    }

    public enum CalendarEntryKind {
        REMINDER,
        RECURRING_TASK,
        AGENT_ACTIVE,
        AGENT_CONCLUDED,
        AGENT_BLOCKED,
        SCHEDULE_RUN
    }

    /**
     * Snapshot/event derived from active conversation tailing, progress logs, or coordination state.
     */
    public record AgentEvent(
            String eventId,
            String peer,
            String sessionId,
            String source,
            String sourceDisplayName,
            String workingDirectory,
            String projectName,
            String title,
            AgentStatus status,
            BlockedKind blockedKind,
            String blockedReason,
            String summary,
            int lastTurnIndex,
            long timestampMs,
            long blockedSinceMs,
            String model,
            String agent,
            String fingerprint,
            String activeReason,
            String activeTool,
            int runningProcesses
    ) {
        public AgentEvent(
                String eventId,
                String peer,
                String sessionId,
                String source,
                String sourceDisplayName,
                String workingDirectory,
                String projectName,
                String title,
                AgentStatus status,
                BlockedKind blockedKind,
                String blockedReason,
                String summary,
                int lastTurnIndex,
                long timestampMs,
                long blockedSinceMs,
                String model,
                String agent,
                String fingerprint) {
            this(eventId, peer, sessionId, source, sourceDisplayName, workingDirectory, projectName, title,
                    status, blockedKind, blockedReason, summary, lastTurnIndex, timestampMs, blockedSinceMs,
                    model, agent, fingerprint, null, null, 0);
        }
    }

    /**
     * Real-time live-tail transcript snapshot for a single local or remote peer session.
     */
    public record SessionTailSnapshot(
            String peer,
            String source,
            String sourceDisplayName,
            String sessionId,
            String title,
            String workingDirectory,
            boolean active,
            String activeReason,
            String fingerprint,
            long lastModifiedMs,
            int totalTurns,
            List<RichTurn> turns,
            String error
    ) { }

    /**
     * Calendar reminder or recurring task (unified with CLI {@code ScheduledLoopManager} files).
     */
    public record ScheduleItem(
            String id,
            String title,
            ScheduleKind kind,
            ScheduleType scheduleType,
            String dueAt,
            String schedule,
            String timezone,
            String targetPeer,
            String workingDirectory,
            String targetSessionId,
            String prompt,
            ScheduleActionMode actionMode,
            ScheduleStatus status,
            String createdAt,
            String updatedAt,
            String lastFiredAt,
            String nextFireAt,
            int fireCount,
            String lastResultSessionId,
            String lastOutcomeSummary,
            String sourceStore,
            String loopScope,
            String provider,
            String model,
            String agent,
            String thinking
    ) {
        public ScheduleItem(
                String id,
                String title,
                ScheduleKind kind,
                ScheduleType scheduleType,
                String dueAt,
                String schedule,
                String timezone,
                String targetPeer,
                String workingDirectory,
                String targetSessionId,
                String prompt,
                ScheduleActionMode actionMode,
                ScheduleStatus status,
                String createdAt,
                String updatedAt,
                String lastFiredAt,
                String nextFireAt,
                int fireCount,
                String lastResultSessionId,
                String lastOutcomeSummary,
                String sourceStore,
                String loopScope) {
            this(id, title, kind, scheduleType, dueAt, schedule, timezone, targetPeer,
                    workingDirectory, targetSessionId, prompt, actionMode, status,
                    createdAt, updatedAt, lastFiredAt, nextFireAt, fireCount,
                    lastResultSessionId, lastOutcomeSummary, sourceStore, loopScope,
                    null, null, null, null);
        }

        public ScheduleItem withTargetPeer(String newPeer) {
            return new ScheduleItem(
                    id, title, kind, scheduleType, dueAt, schedule, timezone, newPeer,
                    workingDirectory, targetSessionId, prompt, actionMode, status,
                    createdAt, updatedAt, lastFiredAt, nextFireAt, fireCount,
                    lastResultSessionId, lastOutcomeSummary, sourceStore, loopScope,
                    provider, model, agent, thinking);
        }
    }

    /**
     * Selectable model entry returned by Kourier's model discovery endpoint (local, cloud, or peer-hosted).
     */
    public record ModelOption(
            String id,
            String label,
            String provider,
            String peer,
            String source,
            boolean serving
    ) { }

    /**
     * Authoritative catalog of models, providers, and agents selectable for scheduled wake-ups.
     */
    public record ModelCatalogResponse(
            String defaultProvider,
            String defaultModel,
            String defaultAgent,
            List<ModelOption> models,
            List<String> providers,
            List<String> agents
    ) { }

    /**
     * Execution/firing record for a scheduled task or reminder.
     */
    public record ScheduleRunRecord(
            String runId,
            String scheduleId,
            String scheduleTitle,
            String peer,
            long firedAtMs,
            String status,
            String sessionId,
            String workingDirectory,
            String summary,
            String error
    ) { }

    /**
     * Local fired alert persisted when a reminder fires or a scheduled run finishes.
     */
    public record KourierAlert(
            String id,
            InboxItemKind kind,
            Priority priority,
            String peer,
            String title,
            String body,
            long timestampMs,
            String scheduleId,
            String sessionId,
            String source,
            String workingDirectory
    ) { }

    /**
     * Per-item inbox triage overlay stored locally.
     */
    public record TriageRecord(
            String itemId,
            TriageState state,
            long updatedAtMs,
            long snoozeUntilMs
    ) { }

    /**
     * Unified item displayed in the multi-peer Shared Inbox.
     */
    public record InboxItem(
            String id,
            String peer,
            InboxItemKind kind,
            Priority priority,
            String title,
            String body,
            long timestampMs,
            TriageState triageState,
            long snoozeUntilMs,
            String sessionId,
            String source,
            String workingDirectory,
            String projectName,
            String agent,
            BlockedKind blockedKind,
            String blockedReason,
            String messageId,
            String fromPeer,
            String fromAgent,
            String channelSource,
            String scheduleId,
            boolean requiresAck,
            boolean actionable
    ) { }

    /**
     * Calendar timeline item (past agent events/runs + projected future occurrences).
     */
    public record CalendarEntry(
            String entryId,
            CalendarEntryKind kind,
            String peer,
            String title,
            String summary,
            long startMs,
            boolean projected,
            String status,
            String scheduleId,
            String sessionId,
            String source,
            String workingDirectory,
            String projectName,
            BlockedKind blockedKind,
            String blockedReason
    ) { }

    /**
     * Per-peer availability and counts surfaced in the top peer bar.
     */
    public record PeerHealthSummary(
            String peer,
            boolean local,
            boolean reachable,
            boolean inboundOnly,
            String address,
            String hostname,
            long lastSyncMs,
            int activeCount,
            int blockedCount,
            int concludedCount,
            int unreadInboxCount,
            int scheduleCount,
            String error
    ) { }

    /**
     * Compact chat option surfaced by the Kourier chat picker (avoids manual UUID entry).
     */
    public record ChatPickerOption(
            String peer,
            String sessionId,
            String source,
            String sourceDisplayName,
            String title,
            String workingDirectory,
            String projectName,
            AgentStatus status,
            long timestampMs
    ) { }

    /**
     * Aggregated overview payload for Kourier dashboard / live snapshots.
     */
    public record OverviewSnapshot(
            long generatedAtMs,
            List<PeerHealthSummary> peers,
            List<AgentEvent> blockedAgents,
            List<AgentEvent> concludedAgents,
            List<AgentEvent> activeAgents,
            int unreadInboxCount,
            int activeScheduleCount
    ) { }
}

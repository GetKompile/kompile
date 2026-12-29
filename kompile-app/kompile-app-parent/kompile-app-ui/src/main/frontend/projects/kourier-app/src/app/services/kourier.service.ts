/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Injectable, NgZone, OnDestroy } from '@angular/core';
import { HttpClient, HttpParams } from '@angular/common/http';
import { MatSnackBar } from '@angular/material/snack-bar';
import { BehaviorSubject, Observable, Subject } from 'rxjs';
import { AppInteropService } from '@shared/services/app-interop.service';

export type AgentStatus = 'ACTIVE' | 'BLOCKED' | 'CONCLUDED';
export type BlockedKind = 'NONE' | 'APPROVAL' | 'QUESTION' | 'STALLED' | 'ERROR' | 'COORDINATION_WAIT' | 'INBOX_PENDING';
export type ScheduleKind = 'REMINDER' | 'RECURRING_TASK';
export type ScheduleType = 'ONCE' | 'INTERVAL' | 'CRON';
export type ScheduleActionMode = 'NOTIFY_INBOX' | 'RUN_PROMPT';
export type ScheduleStatus = 'ACTIVE' | 'PAUSED' | 'COMPLETED' | 'FAILED';
export type InboxItemKind = 'BLOCKED_AGENT' | 'CONCLUDED_AGENT' | 'PEER_MESSAGE' | 'CHANNEL_INBOX' | 'REMINDER_FIRED' | 'SCHEDULE_RUN';
export type TriageState = 'UNREAD' | 'READ' | 'ACKED' | 'SNOOZED' | 'ARCHIVED';
export type CalendarEntryKind = 'REMINDER' | 'RECURRING_TASK' | 'AGENT_ACTIVE' | 'AGENT_CONCLUDED' | 'AGENT_BLOCKED' | 'SCHEDULE_RUN';

export interface ChatPickerOption {
  peer: string;
  sessionId: string;
  source: string;
  sourceDisplayName: string;
  title: string;
  workingDirectory?: string | null;
  projectName?: string | null;
  status: AgentStatus;
  timestampMs: number;
}

export interface AgentEvent {
  eventId: string;
  peer: string;
  sessionId: string;
  source: string;
  sourceDisplayName: string;
  workingDirectory?: string | null;
  projectName?: string | null;
  title: string;
  status: AgentStatus;
  blockedKind: BlockedKind;
  blockedReason?: string | null;
  summary: string;
  lastTurnIndex: number;
  timestampMs: number;
  blockedSinceMs: number;
  model?: string | null;
  agent?: string | null;
  fingerprint?: string | null;
  activeReason?: string | null;
  activeTool?: string | null;
  runningProcesses?: number;
}

export interface TailToolCall {
  callId?: string | null;
  tool: string;
  input?: string | null;
  status?: string | null;
  ok?: boolean | null;
  preview?: string | null;
  error?: string | null;
}

export interface TailTurn {
  role: string;
  content?: string | null;
  thinking?: string | null;
  toolUses?: TailToolCall[] | null;
  timestamp?: string | null;
  streaming?: boolean;
  inProgress?: boolean;
}

export interface SessionTailSnapshot {
  peer: string;
  source: string;
  sourceDisplayName: string;
  sessionId: string;
  title: string;
  workingDirectory?: string | null;
  active: boolean;
  activeReason?: string | null;
  fingerprint?: string | null;
  lastModifiedMs: number;
  totalTurns: number;
  turns: TailTurn[];
  error?: string | null;
}

export interface ScheduleItem {
  id?: string | null;
  title: string;
  kind: ScheduleKind;
  scheduleType: ScheduleType;
  dueAt?: string | null;
  schedule?: string | null;
  timezone?: string | null;
  targetPeer: string;
  workingDirectory?: string | null;
  targetSessionId?: string | null;
  prompt?: string | null;
  actionMode: ScheduleActionMode;
  status?: ScheduleStatus;
  createdAt?: string | null;
  updatedAt?: string | null;
  lastFiredAt?: string | null;
  nextFireAt?: string | null;
  fireCount?: number;
  lastResultSessionId?: string | null;
  lastOutcomeSummary?: string | null;
  sourceStore?: string | null;
  loopScope?: string | null;
  provider?: string | null;
  model?: string | null;
  agent?: string | null;
  thinking?: string | null;
}

export interface ModelOption {
  id: string;
  label: string;
  provider?: string | null;
  peer?: string | null;
  source: string;
  serving: boolean;
}

export interface ModelCatalogResponse {
  defaultProvider?: string | null;
  defaultModel?: string | null;
  defaultAgent?: string | null;
  models: ModelOption[];
  providers: string[];
  agents: string[];
}

export interface ScheduleRunRecord {
  runId: string;
  scheduleId: string;
  scheduleTitle: string;
  peer: string;
  firedAtMs: number;
  status: string;
  sessionId?: string | null;
  workingDirectory?: string | null;
  summary?: string | null;
  error?: string | null;
}

export interface InboxItem {
  id: string;
  peer: string;
  kind: InboxItemKind;
  priority: 'URGENT' | 'HIGH' | 'NORMAL' | 'LOW';
  title: string;
  body: string;
  timestampMs: number;
  triageState: TriageState;
  snoozeUntilMs: number;
  sessionId?: string | null;
  source?: string | null;
  workingDirectory?: string | null;
  projectName?: string | null;
  agent?: string | null;
  blockedKind: BlockedKind;
  blockedReason?: string | null;
  messageId?: string | null;
  fromPeer?: string | null;
  fromAgent?: string | null;
  channelSource?: string | null;
  scheduleId?: string | null;
  requiresAck: boolean;
  actionable: boolean;
}

export interface CalendarEntry {
  entryId: string;
  kind: CalendarEntryKind;
  peer: string;
  title: string;
  summary: string;
  startMs: number;
  projected: boolean;
  status: string;
  scheduleId?: string | null;
  sessionId?: string | null;
  source?: string | null;
  workingDirectory?: string | null;
  projectName?: string | null;
  blockedKind: BlockedKind;
  blockedReason?: string | null;
}

export interface PeerHealthSummary {
  peer: string;
  local: boolean;
  reachable: boolean;
  inboundOnly: boolean;
  address: string;
  hostname: string;
  lastSyncMs: number;
  activeCount: number;
  blockedCount: number;
  concludedCount: number;
  unreadInboxCount: number;
  scheduleCount: number;
  error?: string | null;
}

export interface OverviewSnapshot {
  generatedAtMs: number;
  peers: PeerHealthSummary[];
  blockedAgents: AgentEvent[];
  concludedAgents: AgentEvent[];
  activeAgents: AgentEvent[];
  unreadInboxCount: number;
  activeScheduleCount: number;
}

export interface LiveKourierEvent {
  type: string;
  revision: number;
  blockedCount: number;
  concludedCount: number;
  activeCount: number;
  unreadInboxCount: number;
  activeScheduleCount: number;
  peerCount: number;
  timestamp: string;
}

export interface ChatConnectTarget {
  peer?: string | null;
  source?: string | null;
  sessionId?: string | null;
  workingDirectory?: string | null;
  title?: string | null;
}

@Injectable({ providedIn: 'root' })
export class KourierService implements OnDestroy {
  private readonly selectedPeersSubject = new BehaviorSubject<string[]>([]);
  readonly selectedPeers$ = this.selectedPeersSubject.asObservable();

  private readonly peersSubject = new BehaviorSubject<PeerHealthSummary[]>([]);
  readonly peers$ = this.peersSubject.asObservable();

  private readonly liveUpdatesSubject = new Subject<LiveKourierEvent>();
  readonly liveUpdates$ = this.liveUpdatesSubject.asObservable();

  private readonly liveConnectedSubject = new BehaviorSubject<boolean>(false);
  readonly liveConnected$ = this.liveConnectedSubject.asObservable();

  private eventSource: EventSource | null = null;
  private reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  private destroyed = false;

  constructor(
    private readonly http: HttpClient,
    private readonly interop: AppInteropService,
    private readonly snackBar: MatSnackBar,
    private readonly zone: NgZone
  ) {}

  get selectedPeers(): string[] {
    return this.selectedPeersSubject.getValue();
  }

  setSelectedPeers(peers: string[]): void {
    this.selectedPeersSubject.next([...peers]);
  }

  togglePeer(peer: string): void {
    const current = this.selectedPeers;
    if (peer === 'all') {
      this.selectedPeersSubject.next([]);
      return;
    }
    if (current.includes(peer)) {
      this.selectedPeersSubject.next(current.filter(p => p !== peer));
    } else {
      this.selectedPeersSubject.next([...current, peer]);
    }
  }

  updatePeers(peers: PeerHealthSummary[]): void {
    if (Array.isArray(peers)) {
      this.peersSubject.next(peers);
    }
  }

  getOverview(peers?: string[], refresh = false): Observable<OverviewSnapshot> {
    let params = new HttpParams();
    if (peers && peers.length > 0) params = params.set('peers', peers.join(','));
    if (refresh) params = params.set('refresh', 'true');
    return this.http.get<OverviewSnapshot>('/api/kourier/overview', { params });
  }

  getPeers(refresh = false): Observable<PeerHealthSummary[]> {
    const params = refresh ? new HttpParams().set('refresh', 'true') : undefined;
    return this.http.get<PeerHealthSummary[]>('/api/kourier/peers', { params });
  }

  getEvents(peers?: string[], status?: string, limit = 150): Observable<AgentEvent[]> {
    let params = new HttpParams().set('limit', String(limit));
    if (peers && peers.length > 0) params = params.set('peers', peers.join(','));
    if (status && status !== 'ALL') params = params.set('status', status);
    return this.http.get<AgentEvent[]>('/api/kourier/events', { params });
  }

  getChats(peers?: string[]): Observable<ChatPickerOption[]> {
    let params = new HttpParams();
    if (peers && peers.length > 0) params = params.set('peers', peers.join(','));
    return this.http.get<ChatPickerOption[]>('/api/kourier/chats', { params });
  }

  getSessionTail(peer: string, source: string, sessionId: string, limit = 20): Observable<SessionTailSnapshot> {
    const params = new HttpParams()
      .set('peer', peer || 'local')
      .set('source', source || 'kompile')
      .set('sessionId', sessionId)
      .set('limit', String(limit));
    return this.http.get<SessionTailSnapshot>('/api/kourier/sessions/tail', { params });
  }

  streamSessionTail(peer: string, source: string, sessionId: string, limit = 20): Observable<SessionTailSnapshot> {
    return new Observable<SessionTailSnapshot>(observer => {
      if (typeof EventSource === 'undefined') {
        const sub = this.getSessionTail(peer, source, sessionId, limit).subscribe(observer);
        return () => sub.unsubscribe();
      }
      const params = new URLSearchParams({
        peer: peer || 'local',
        source: source || 'kompile',
        sessionId,
        limit: String(limit)
      });
      let es: EventSource | null = null;
      let reconnectTimer: ReturnType<typeof setTimeout> | null = null;
      let closed = false;

      const connect = () => {
        if (closed) return;
        this.zone.runOutsideAngular(() => {
          es = new EventSource(`/api/kourier/sessions/tail/stream?${params.toString()}`);
          es.addEventListener('tail-snapshot', (ev: MessageEvent) => {
            this.zone.run(() => {
              try {
                observer.next(JSON.parse(ev.data) as SessionTailSnapshot);
              } catch {
                // ignore malformed frame
              }
            });
          });
          es.addEventListener('tail-reconnect', () => {
            es?.close();
            es = null;
            if (!closed) {
              reconnectTimer = setTimeout(connect, 500);
            }
          });
          es.onerror = () => {
            es?.close();
            es = null;
            if (!closed) {
              reconnectTimer = setTimeout(connect, 3000);
            }
          };
        });
      };

      connect();
      return () => {
        closed = true;
        if (reconnectTimer) clearTimeout(reconnectTimer);
        if (es) es.close();
      };
    });
  }

  getInbox(peers?: string[], kind?: string, includeArchived = false, query?: string): Observable<InboxItem[]> {
    let params = new HttpParams();
    if (peers && peers.length > 0) params = params.set('peers', peers.join(','));
    if (kind && kind !== 'ALL') params = params.set('kind', kind);
    if (includeArchived) params = params.set('includeArchived', 'true');
    if (query && query.trim()) params = params.set('q', query.trim());
    return this.http.get<InboxItem[]>('/api/kourier/inbox', { params });
  }

  triageInbox(
    itemId: string,
    peer: string,
    state: TriageState,
    messageId?: string | null,
    snoozeUntilMs = 0
  ): Observable<{ ok: boolean }> {
    return this.http.post<{ ok: boolean }>('/api/kourier/inbox/triage', {
      itemId,
      peer,
      messageId: messageId || null,
      state,
      snoozeUntilMs
    });
  }

  replyInbox(payload: {
    peer: string;
    sessionId?: string | null;
    targetSessionId?: string | null;
    replyToMessageId?: string | null;
    message: string;
  }): Observable<{ ok: boolean; transport?: string; error?: string }> {
    return this.http.post<{ ok: boolean; transport?: string; error?: string }>('/api/kourier/inbox/reply', payload);
  }

  getCalendar(fromMs: number, toMs: number, peers?: string[]): Observable<CalendarEntry[]> {
    let params = new HttpParams()
      .set('from', String(fromMs))
      .set('to', String(toMs));
    if (peers && peers.length > 0) params = params.set('peers', peers.join(','));
    return this.http.get<CalendarEntry[]>('/api/kourier/calendar', { params });
  }

  getModels(): Observable<ModelCatalogResponse> {
    return this.http.get<ModelCatalogResponse>('/api/kourier/models');
  }

  getSchedules(peers?: string[]): Observable<ScheduleItem[]> {
    let params = new HttpParams();
    if (peers && peers.length > 0) params = params.set('peers', peers.join(','));
    return this.http.get<ScheduleItem[]>('/api/kourier/schedules', { params });
  }

  upsertSchedule(item: ScheduleItem, previousPeer?: string | null): Observable<ScheduleItem> {
    let params = new HttpParams();
    if (previousPeer && previousPeer.trim()) {
      params = params.set('previousPeer', previousPeer.trim());
    }
    return this.http.post<ScheduleItem>('/api/kourier/schedules', item, { params });
  }

  scheduleAction(id: string, peer: string, action: 'pause' | 'resume' | 'complete' | 'delete' | 'run-now'): Observable<any> {
    return this.http.post(`/api/kourier/schedules/${encodeURIComponent(id)}/action`, { peer, action });
  }

  getRuns(peers?: string[], limit = 100): Observable<ScheduleRunRecord[]> {
    let params = new HttpParams().set('limit', String(limit));
    if (peers && peers.length > 0) params = params.set('peers', peers.join(','));
    return this.http.get<ScheduleRunRecord[]>('/api/kourier/schedules/runs', { params });
  }

  /**
   * Opens the Kompile Web Harness (:8081) and automatically connects to / loads the target chat
   * (local Kompile session, unloaded native vendor session, or remote peer session).
   */
  openInWebHarness(target: ChatConnectTarget): void {
    const queryParams: Record<string, string> = { autoConnect: '1' };
    if (target.peer) queryParams['peer'] = target.peer;
    if (target.source) queryParams['source'] = target.source;
    if (target.sessionId) queryParams['sessionId'] = target.sessionId;
    if (target.workingDirectory) queryParams['workingDirectory'] = target.workingDirectory;
    if (target.title) queryParams['title'] = target.title;

    this.interop.openApp('chat-harness', {
      deepLink: 'chat',
      queryParams,
      autoLaunch: true
    }).subscribe({
      next: res => {
        if (!res.ok) {
          this.snackBar.open(
            res.error || 'Could not launch Kompile Web Harness. Start it with: kompile chat --web',
            'Dismiss',
            { duration: 6000 }
          );
        } else if (res.started) {
          this.snackBar.open('Started Web Harness and connected to chat.', 'OK', { duration: 3000 });
        }
      },
      error: () => {
        this.snackBar.open('Failed to connect to Kompile Web Harness.', 'Dismiss', { duration: 4000 });
      }
    });
  }

  connectLiveStream(): void {
    if (this.eventSource || typeof EventSource === 'undefined') {
      return;
    }
    this.zone.runOutsideAngular(() => {
      try {
        const es = new EventSource('/api/kourier/events/stream');
        this.eventSource = es;

        const handle = (ev: MessageEvent) => {
          this.zone.run(() => {
            this.liveConnectedSubject.next(true);
            try {
              const parsed = JSON.parse(ev.data) as LiveKourierEvent;
              if (parsed.type === 'kourier-update' || parsed.type === 'snapshot') {
                this.liveUpdatesSubject.next(parsed);
              }
            } catch {
              // ignore malformed SSE frame
            }
          });
        };

        es.addEventListener('snapshot', handle);
        es.addEventListener('kourier-update', handle);
        es.addEventListener('heartbeat', () => {
          this.zone.run(() => this.liveConnectedSubject.next(true));
        });
        es.onerror = () => {
          this.zone.run(() => this.liveConnectedSubject.next(false));
          this.disconnectLiveStream();
          if (!this.destroyed) {
            this.reconnectTimer = setTimeout(() => this.connectLiveStream(), 5000);
          }
        };
      } catch {
        this.liveConnectedSubject.next(false);
      }
    });
  }

  disconnectLiveStream(): void {
    if (this.eventSource) {
      this.eventSource.close();
      this.eventSource = null;
    }
    if (this.reconnectTimer) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
  }

  ngOnDestroy(): void {
    this.destroyed = true;
    this.disconnectLiveStream();
  }
}

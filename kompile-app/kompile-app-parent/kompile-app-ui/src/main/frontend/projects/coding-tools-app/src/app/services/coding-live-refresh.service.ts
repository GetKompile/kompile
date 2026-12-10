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
import { HttpClient } from '@angular/common/http';
import { BehaviorSubject, Observable, Subject } from 'rxjs';
import { backendUrl } from '@shared/services/base.service';

export interface LiveDiffEvent {
  type: 'snapshot' | 'diff-update' | 'manual' | string;
  revision: number;
  totalEntries: number;
  totalSessions: number;
  deltaEntries: number;
  latestTimestamp?: string | null;
  changedSessionIds: string[];
  changedFiles: string[];
  indexing: boolean;
  serverTime: string;
}

const STORAGE_KEY_AUTO_REFRESH = 'kompile.codingTools.autoRefresh';

/**
 * Real-time SSE client for Kompile Coding Tools (:8084).
 * Subscribes to `/api/coding/conversations/events` and notifies all active views whenever
 * new diffs land in the Diff Index, with automatic reconnect, fallback polling, and an
 * auto-refresh pause/resume toggle persisted in localStorage.
 */
@Injectable({ providedIn: 'root' })
export class CodingLiveRefreshService implements OnDestroy {
  private readonly connectedSubject = new BehaviorSubject<boolean>(false);
  private readonly autoRefreshSubject = new BehaviorSubject<boolean>(this.readInitialAutoRefresh());
  private readonly snapshotSubject = new BehaviorSubject<LiveDiffEvent | null>(null);
  private readonly pendingDeltaSubject = new BehaviorSubject<number>(0);
  private readonly lastSyncedAtSubject = new BehaviorSubject<Date | null>(null);
  private readonly updatesSubject = new Subject<LiveDiffEvent>();
  private readonly manualRefreshSubject = new Subject<void>();

  readonly connected$: Observable<boolean> = this.connectedSubject.asObservable();
  readonly autoRefresh$: Observable<boolean> = this.autoRefreshSubject.asObservable();
  readonly snapshot$: Observable<LiveDiffEvent | null> = this.snapshotSubject.asObservable();
  readonly pendingDelta$: Observable<number> = this.pendingDeltaSubject.asObservable();
  readonly lastSyncedAt$: Observable<Date | null> = this.lastSyncedAtSubject.asObservable();
  readonly updates$: Observable<LiveDiffEvent> = this.updatesSubject.asObservable();
  readonly manualRefresh$: Observable<void> = this.manualRefreshSubject.asObservable();

  private eventSource: EventSource | null = null;
  private reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  private fallbackPollTimer: ReturnType<typeof setInterval> | null = null;
  private reconnectDelayMs = 1500;
  private lastKnownRevision = 0;
  private destroyed = false;

  private readonly onVisibilityChange = () => {
    if (typeof document !== 'undefined' && document.visibilityState === 'visible') {
      this.pollLiveStateOnce();
      if (!this.eventSource || this.eventSource.readyState === EventSource.CLOSED) {
        this.connect();
      }
    }
  };

  constructor(
    private readonly http: HttpClient,
    private readonly zone: NgZone
  ) {
    if (typeof window !== 'undefined') {
      this.connect();
      if (typeof document !== 'undefined') {
        document.addEventListener('visibilitychange', this.onVisibilityChange);
      }
    }
  }

  get autoRefresh(): boolean {
    return this.autoRefreshSubject.value;
  }

  get connected(): boolean {
    return this.connectedSubject.value;
  }

  setAutoRefresh(enabled: boolean): void {
    this.autoRefreshSubject.next(enabled);
    try {
      localStorage.setItem(STORAGE_KEY_AUTO_REFRESH, enabled ? 'true' : 'false');
    } catch {
      // Ignore storage errors in restricted environments
    }
    if (enabled && this.pendingDeltaSubject.value > 0) {
      this.triggerManualRefresh();
    }
  }

  toggleAutoRefresh(): void {
    this.setAutoRefresh(!this.autoRefresh);
  }

  clearPending(): void {
    this.pendingDeltaSubject.next(0);
  }

  triggerManualRefresh(): void {
    this.pendingDeltaSubject.next(0);
    this.lastSyncedAtSubject.next(new Date());
    this.manualRefreshSubject.next();
    this.pollLiveStateOnce();
  }

  ngOnDestroy(): void {
    this.destroyed = true;
    this.closeEventSource();
    if (this.reconnectTimer) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    this.stopFallbackPolling();
    if (typeof document !== 'undefined') {
      document.removeEventListener('visibilitychange', this.onVisibilityChange);
    }
  }

  private connect(): void {
    if (this.destroyed || typeof EventSource === 'undefined') {
      this.startFallbackPolling();
      return;
    }
    this.closeEventSource();
    if (this.reconnectTimer) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }

    const url = `${backendUrl}/coding/conversations/events`;
    try {
      const es = new EventSource(url);
      this.eventSource = es;

      es.onopen = () => {
        this.zone.run(() => {
          this.connectedSubject.next(true);
          this.reconnectDelayMs = 1500;
          this.stopFallbackPolling();
        });
      };

      es.addEventListener('snapshot', (ev: MessageEvent) => {
        this.zone.run(() => this.handleIncoming(ev.data, false));
      });

      es.addEventListener('diff-update', (ev: MessageEvent) => {
        this.zone.run(() => this.handleIncoming(ev.data, true));
      });

      es.addEventListener('heartbeat', () => {
        this.zone.run(() => {
          this.connectedSubject.next(true);
        });
      });

      es.onerror = () => {
        this.zone.run(() => {
          this.connectedSubject.next(false);
          this.closeEventSource();
          this.startFallbackPolling();
          this.scheduleReconnect();
        });
      };
    } catch {
      this.connectedSubject.next(false);
      this.startFallbackPolling();
      this.scheduleReconnect();
    }
  }

  private handleIncoming(raw: string, isUpdate: boolean): void {
    try {
      const parsed = JSON.parse(raw) as LiveDiffEvent;
      if (!parsed || typeof parsed.revision !== 'number') return;

      const prev = this.snapshotSubject.value;
      const hadPrior = prev !== null && this.lastKnownRevision > 0;
      const advanced = parsed.revision > this.lastKnownRevision
        || (hadPrior && parsed.totalEntries !== prev.totalEntries);

      this.lastKnownRevision = Math.max(this.lastKnownRevision, parsed.revision);
      this.snapshotSubject.next(parsed);

      if (isUpdate || (hadPrior && advanced)) {
        const delta = parsed.deltaEntries > 0
          ? parsed.deltaEntries
          : Math.max(1, prev ? Math.abs(parsed.totalEntries - prev.totalEntries) : 1);
        if (this.autoRefresh) {
          this.pendingDeltaSubject.next(0);
          this.lastSyncedAtSubject.next(new Date());
        } else {
          this.pendingDeltaSubject.next(this.pendingDeltaSubject.value + delta);
        }
        this.updatesSubject.next(parsed);
      } else if (!this.lastSyncedAtSubject.value) {
        this.lastSyncedAtSubject.next(new Date());
      }
    } catch {
      // Ignore malformed frames
    }
  }

  private pollLiveStateOnce(): void {
    this.http.get<LiveDiffEvent>(`${backendUrl}/coding/conversations/live-state?sync=true`).subscribe({
      next: state => {
        if (!state) return;
        const prev = this.snapshotSubject.value;
        const changed = prev !== null && (
          state.revision > this.lastKnownRevision
          || state.totalEntries !== prev.totalEntries
          || state.latestTimestamp !== prev.latestTimestamp
        );
        this.handleIncoming(JSON.stringify({
          ...state,
          type: changed ? 'diff-update' : 'snapshot',
          deltaEntries: changed && prev ? Math.max(1, state.totalEntries - prev.totalEntries) : 0
        }), changed);
      },
      error: () => {}
    });
  }

  private scheduleReconnect(): void {
    if (this.destroyed || this.reconnectTimer) return;
    const delay = this.reconnectDelayMs;
    this.reconnectDelayMs = Math.min(this.reconnectDelayMs * 2, 15000);
    this.reconnectTimer = setTimeout(() => {
      this.reconnectTimer = null;
      this.connect();
    }, delay);
  }

  private startFallbackPolling(): void {
    if (this.destroyed || this.fallbackPollTimer) return;
    this.fallbackPollTimer = setInterval(() => {
      if (typeof document === 'undefined' || document.visibilityState === 'visible') {
        this.pollLiveStateOnce();
      }
    }, 5000);
  }

  private stopFallbackPolling(): void {
    if (this.fallbackPollTimer) {
      clearInterval(this.fallbackPollTimer);
      this.fallbackPollTimer = null;
    }
  }

  private closeEventSource(): void {
    if (this.eventSource) {
      try {
        this.eventSource.close();
      } catch {
        // Ignore
      }
      this.eventSource = null;
    }
  }

  private readInitialAutoRefresh(): boolean {
    try {
      const saved = localStorage.getItem(STORAGE_KEY_AUTO_REFRESH);
      if (saved === 'false') return false;
      return true;
    } catch {
      return true;
    }
  }
}

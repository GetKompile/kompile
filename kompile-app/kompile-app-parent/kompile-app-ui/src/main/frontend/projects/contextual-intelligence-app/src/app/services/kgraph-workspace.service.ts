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
import { BehaviorSubject, Observable, Subject, of } from 'rxjs';
import { tap } from 'rxjs/operators';
import { backendUrl } from '@shared/services/base.service';

export interface KgraphArchiveSummary {
  path: string;
  name: string;
  parentFolder: string;
  sizeBytes: number;
  lastModified?: string | null;
  formatVersion: number;
  entityCount: number;
  linkCount: number;
  compactTopology: boolean;
  hasJournalMutations: boolean;
  error?: string | null;
}

export interface FuzzyMembershipView {
  type: string;
  degree: number;
  source: string;
  asserted: boolean;
}

export interface OpinionView {
  belief: number;
  disbelief: number;
  uncertainty: number;
  baseRate: number;
  expectation: number;
  conflicted: boolean;
  vacuous: boolean;
}

export interface KgraphEntityView {
  id: string;
  label: string;
  type: string;
  weight: number;
  confidence: number;
  tags: string[];
  crispTypes: string[];
  fuzzyTypes: FuzzyMembershipView[];
  opinion?: OpinionView | null;
  attributes: Record<string, any>;
}

export interface KgraphRelationView {
  id: string;
  sourceId: string;
  sourceLabel: string;
  targetId: string;
  targetLabel: string;
  type: string;
  weight: number;
  confidence: number;
  strength: number;
  directed: boolean;
  opinion?: OpinionView | null;
}

export interface FuzzyTypeSummary {
  type: string;
  entityCount: number;
  assertedCount: number;
  fuzzyCount: number;
  averageDegree: number;
}

export interface LogicSummary {
  entityOpinionCount: number;
  relationOpinionCount: number;
  conflictedOpinionCount: number;
  vacuousOpinionCount: number;
  averageBelief: number;
  averageUncertainty: number;
  multiTypeEntityCount: number;
}

export interface ArtifactSummary {
  name: string;
  bytes: number;
  contentType: string;
}

export interface ArtifactPreview {
  name: string;
  contentType: string;
  content: string;
  truncated: boolean;
  totalBytes: number;
}

export interface KgraphInspectResponse {
  summary: KgraphArchiveSummary;
  manifest: Record<string, any>;
  schemaIndex: Record<string, any>;
  metadata: Record<string, any>;
  entityTypeCounts: Record<string, number>;
  predicateCounts: Record<string, number>;
  fuzzyTypes: FuzzyTypeSummary[];
  logicSummary: LogicSummary;
  artifacts: ArtifactSummary[];
  entities: KgraphEntityView[];
  relations: KgraphRelationView[];
  truncated: boolean;
}

export interface LiveGraphEvent {
  type: 'snapshot' | 'graph-update' | string;
  revision: number;
  kgraphCount: number;
  factSheetCount: number;
  totalKgraphEntities: number;
  totalKgraphLinks: number;
  changedKgraphs: string[];
  changedFactSheetIds: number[];
  serverTime: string;
}

const STORAGE_KEY_AUTO_REFRESH = 'kompile.contextualIntelligence.autoRefresh';

@Injectable({ providedIn: 'root' })
export class KgraphWorkspaceService implements OnDestroy {
  private readonly connectedSubject = new BehaviorSubject<boolean>(false);
  private readonly autoRefreshSubject = new BehaviorSubject<boolean>(this.readInitialAutoRefresh());
  private readonly snapshotSubject = new BehaviorSubject<LiveGraphEvent | null>(null);
  private readonly pendingDeltaSubject = new BehaviorSubject<number>(0);
  private readonly updatesSubject = new Subject<LiveGraphEvent>();
  private readonly manualRefreshSubject = new Subject<void>();

  readonly connected$: Observable<boolean> = this.connectedSubject.asObservable();
  readonly autoRefresh$: Observable<boolean> = this.autoRefreshSubject.asObservable();
  readonly snapshot$: Observable<LiveGraphEvent | null> = this.snapshotSubject.asObservable();
  readonly pendingDelta$: Observable<number> = this.pendingDeltaSubject.asObservable();
  readonly updates$: Observable<LiveGraphEvent> = this.updatesSubject.asObservable();
  readonly manualRefresh$: Observable<void> = this.manualRefreshSubject.asObservable();

  private eventSource: EventSource | null = null;
  private reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  private fallbackPollTimer: ReturnType<typeof setInterval> | null = null;
  private reconnectDelayMs = 2000;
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

  setAutoRefresh(enabled: boolean): void {
    this.autoRefreshSubject.next(enabled);
    try {
      localStorage.setItem(STORAGE_KEY_AUTO_REFRESH, enabled ? 'true' : 'false');
    } catch {
      // Ignore
    }
    if (enabled && this.pendingDeltaSubject.value > 0) {
      this.triggerManualRefresh();
    }
  }

  toggleAutoRefresh(): void {
    this.setAutoRefresh(!this.autoRefresh);
  }

  private readonly inspectCache = new Map<string, KgraphInspectResponse>();
  private readonly MAX_INSPECT_CACHE = 8;
  lastSelectedPath = '';

  triggerManualRefresh(): void {
    this.inspectCache.clear();
    this.pendingDeltaSubject.next(0);
    this.manualRefreshSubject.next();
    this.pollLiveStateOnce();
  }

  invalidateInspectCache(path?: string): void {
    if (!path) {
      this.inspectCache.clear();
      return;
    }
    for (const key of Array.from(this.inspectCache.keys())) {
      if (key.startsWith(`${path}|`)) {
        this.inspectCache.delete(key);
      }
    }
  }

  listArchives(projectDirectory?: string): Observable<KgraphArchiveSummary[]> {
    let params = new HttpParams();
    if (projectDirectory) params = params.set('projectDirectory', projectDirectory);
    return this.http.get<KgraphArchiveSummary[]>(`${backendUrl}/graph-ontology/kgraph/archives`, { params });
  }

  inspectArchive(path: string, maxEntities = 250, maxRelations = 500, force = false): Observable<KgraphInspectResponse> {
    const cacheKey = `${path}|${maxEntities}|${maxRelations}`;
    if (!force) {
      const cached = this.inspectCache.get(cacheKey);
      if (cached) {
        return of(cached);
      }
    }
    const params = new HttpParams()
      .set('path', path)
      .set('maxEntities', String(maxEntities))
      .set('maxRelations', String(maxRelations));
    return this.http.get<KgraphInspectResponse>(`${backendUrl}/graph-ontology/kgraph/inspect`, { params }).pipe(
      tap(res => {
        if (this.inspectCache.size >= this.MAX_INSPECT_CACHE) {
          const oldest = this.inspectCache.keys().next().value;
          if (oldest !== undefined) this.inspectCache.delete(oldest);
        }
        this.inspectCache.set(cacheKey, res);
      })
    );
  }

  readArtifact(path: string, name: string): Observable<ArtifactPreview> {
    const params = new HttpParams().set('path', path).set('name', name);
    return this.http.get<ArtifactPreview>(`${backendUrl}/graph-ontology/kgraph/artifact`, { params });
  }

  ngOnDestroy(): void {
    this.destroyed = true;
    this.closeEventSource();
    if (this.reconnectTimer) clearTimeout(this.reconnectTimer);
    if (this.fallbackPollTimer) clearInterval(this.fallbackPollTimer);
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

    const url = `${backendUrl}/graph-ontology/kgraph/events`;
    try {
      const es = new EventSource(url);
      this.eventSource = es;

      es.onopen = () => {
        this.zone.run(() => {
          this.connectedSubject.next(true);
          this.reconnectDelayMs = 2000;
          this.stopFallbackPolling();
        });
      };

      es.addEventListener('snapshot', (ev: MessageEvent) => {
        this.zone.run(() => this.handleIncoming(ev.data, false));
      });

      es.addEventListener('graph-update', (ev: MessageEvent) => {
        this.zone.run(() => this.handleIncoming(ev.data, true));
      });

      es.addEventListener('heartbeat', () => {
        this.zone.run(() => this.connectedSubject.next(true));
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
      const parsed = JSON.parse(raw) as LiveGraphEvent;
      if (!parsed || typeof parsed.revision !== 'number') return;

      const prev = this.snapshotSubject.value;
      const hadPrior = prev !== null && this.lastKnownRevision > 0;
      const advanced = parsed.revision > this.lastKnownRevision
        || (hadPrior && (
          parsed.kgraphCount !== prev.kgraphCount
          || parsed.factSheetCount !== prev.factSheetCount
          || parsed.totalKgraphEntities !== prev.totalKgraphEntities
        ));

      this.lastKnownRevision = Math.max(this.lastKnownRevision, parsed.revision);
      this.snapshotSubject.next(parsed);

      if (isUpdate || (hadPrior && advanced)) {
        if (parsed.changedKgraphs?.length) {
          for (const changedPath of parsed.changedKgraphs) {
            this.invalidateInspectCache(changedPath);
          }
        } else {
          this.invalidateInspectCache();
        }
        const delta = Math.max(
          1,
          (parsed.changedKgraphs?.length || 0) + (parsed.changedFactSheetIds?.length || 0)
        );
        if (this.autoRefresh) {
          this.pendingDeltaSubject.next(0);
        } else {
          this.pendingDeltaSubject.next(this.pendingDeltaSubject.value + delta);
        }
        this.updatesSubject.next(parsed);
      }
    } catch {
      // Ignore malformed frames
    }
  }

  private pollLiveStateOnce(): void {
    this.http.get<LiveGraphEvent>(`${backendUrl}/graph-ontology/kgraph/live-state`).subscribe({
      next: state => {
        if (!state) return;
        const prev = this.snapshotSubject.value;
        const changed = prev !== null && (
          state.revision > this.lastKnownRevision
          || state.kgraphCount !== prev.kgraphCount
          || state.factSheetCount !== prev.factSheetCount
          || state.totalKgraphEntities !== prev.totalKgraphEntities
        );
        this.handleIncoming(JSON.stringify({
          ...state,
          type: changed ? 'graph-update' : 'snapshot'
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
    }, 6000);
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
      return saved !== 'false';
    } catch {
      return true;
    }
  }
}

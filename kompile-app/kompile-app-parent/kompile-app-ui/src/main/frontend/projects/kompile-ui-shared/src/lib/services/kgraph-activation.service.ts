/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Injectable, Optional } from '@angular/core';
import { HttpClient, HttpContext } from '@angular/common/http';
import { BehaviorSubject, Observable, of } from 'rxjs';
import { catchError, finalize, tap } from 'rxjs/operators';
import { backendUrl } from './base.service';
import { SKIP_ERROR_SNACKBAR } from './http-error.interceptor';
import { FactSheetService } from './fact-sheet.service';
import { GraphCatalogService } from './graph-catalog.service';
import { ServiceEndpointRouter } from './service-endpoint-routing';

export interface KgraphArchiveItem {
  path: string;
  name: string;
  parentFolder: string;
  sizeBytes: number;
  lastModified: string;
  entityCount: number;
  linkCount: number;
  error?: string | null;
}

export interface ActiveKgraphState {
  active: boolean;
  path?: string;
  name?: string;
  factSheetId?: number;
  factSheetName?: string;
  lastModified?: string;
}

export interface KgraphActivationResult {
  factSheetId: number;
  factSheetName: string;
  path: string;
  name: string;
  nodes: number;
  edges: number;
  embeddings: number;
  atoms: number;
  imported: boolean;
  lastModified: string;
}

/**
 * Shared service allowing any Contextual Intelligence page (Explore, Ask & QA, Build, Ontology,
 * Reasoning, Audit, or the .kgraph browser) to discover portable .kgraph archives and activate
 * any .kgraph instance as the live workspace graph across the entire app.
 */
@Injectable({ providedIn: 'root' })
export class KgraphActivationService {
  private readonly archivesSubject = new BehaviorSubject<KgraphArchiveItem[]>([]);
  private readonly activeSubject = new BehaviorSubject<ActiveKgraphState | null>(null);
  private readonly activatingSubject = new BehaviorSubject<boolean>(false);

  readonly archives$ = this.archivesSubject.asObservable();
  readonly activeKgraph$ = this.activeSubject.asObservable();
  readonly activating$ = this.activatingSubject.asObservable();

  private loadedOnce = false;

  constructor(
    private readonly http: HttpClient,
    @Optional() private readonly factSheetService?: FactSheetService,
    @Optional() private readonly graphCatalog?: GraphCatalogService,
    @Optional() private readonly serviceEndpointRouter?: ServiceEndpointRouter
  ) {}

  get archives(): KgraphArchiveItem[] {
    return this.archivesSubject.value;
  }

  get activeKgraph(): ActiveKgraphState | null {
    return this.activeSubject.value;
  }

  /** Load discovered .kgraph archives and currently active .kgraph state (idempotent unless force=true). */
  ensureLoaded(force = false): void {
    if (this.loadedOnce && !force) {
      return;
    }
    if (this.serviceEndpointRouter && !this.serviceEndpointRouter.isPathReachable('/api/graph-ontology/kgraph/archives')) {
      return;
    }
    this.loadedOnce = true;
    this.loadArchives();
    this.loadActive();
  }

  loadArchives(): void {
    if (this.serviceEndpointRouter && !this.serviceEndpointRouter.isPathReachable('/api/graph-ontology/kgraph/archives')) {
      this.archivesSubject.next([]);
      return;
    }
    const ctx = new HttpContext().set(SKIP_ERROR_SNACKBAR, true);
    this.http.get<KgraphArchiveItem[]>(`${backendUrl}/graph-ontology/kgraph/archives`, { context: ctx })
      .pipe(catchError(() => of([])))
      .subscribe(list => {
        this.archivesSubject.next((list || []).filter(a => !a.error));
      });
  }

  loadActive(): void {
    if (this.serviceEndpointRouter && !this.serviceEndpointRouter.isPathReachable('/api/graph-ontology/kgraph/active')) {
      this.activeSubject.next(null);
      return;
    }
    const ctx = new HttpContext().set(SKIP_ERROR_SNACKBAR, true);
    this.http.get<ActiveKgraphState>(`${backendUrl}/graph-ontology/kgraph/active`, { context: ctx })
      .pipe(catchError(() => of(null)))
      .subscribe(state => {
        this.activeSubject.next(state && state.active ? state : null);
      });
  }

  /**
   * Mount and activate a .kgraph archive across the entire workspace.
   * Refreshes FactSheetService (active sheet + sheet list) and GraphCatalogService so every page updates immediately.
   */
  activate(path: string, opts?: { factSheetId?: number; reload?: boolean }): Observable<KgraphActivationResult> {
    this.activatingSubject.next(true);
    const body: { path: string; factSheetId?: number; reload?: boolean } = { path: path.trim() };
    if (opts?.factSheetId != null) body.factSheetId = opts.factSheetId;
    if (opts?.reload) body.reload = true;

    return this.http.post<KgraphActivationResult>(`${backendUrl}/graph-ontology/kgraph/activate`, body).pipe(
      tap(res => {
        this.activeSubject.next({
          active: true,
          path: res.path,
          name: res.name,
          factSheetId: res.factSheetId,
          factSheetName: res.factSheetName,
          lastModified: res.lastModified
        });
        if (this.factSheetService) {
          this.factSheetService.loadSheets().subscribe({ error: () => {} });
          this.factSheetService.loadActiveSheet().subscribe({ error: () => {} });
        }
        if (this.graphCatalog && res.factSheetId != null) {
          this.graphCatalog.load(res.factSheetId, true);
        }
      }),
      finalize(() => this.activatingSubject.next(false))
    );
  }

  /** Sync active .kgraph badge when user switches directly to a regular Fact Sheet. */
  syncWithFactSheet(sheetId: number | null): void {
    const cur = this.activeSubject.value;
    if (cur && cur.factSheetId != null && sheetId != null && cur.factSheetId !== sheetId) {
      this.activeSubject.next(null);
    }
    this.loadActive();
  }
}

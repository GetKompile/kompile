/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Component, OnDestroy, OnInit } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, RouterModule } from '@angular/router';
import { MatIconModule } from '@angular/material/icon';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { Subscription } from 'rxjs';
import {
  CodingToolsService,
  RegisteredScriptView,
  ScriptRunDetailView,
  ScriptRunFacets,
  ScriptRunSummary,
  ScriptRunView
} from '../../services/coding-tools.service';
import { CodingLiveRefreshService } from '../../services/coding-live-refresh.service';
import { TranscriptContextPaneComponent } from '@shared/components/transcript-context-pane/transcript-context-pane.component';

export interface ScriptRunGroup {
  key: string;
  label: string;
  subLabel?: string;
  route?: string[];
  runs: ScriptRunView[];
  passedCount: number;
  cachedCount: number;
  failedCount: number;
  totalDurationMs: number;
}

@Component({
  standalone: true,
  selector: 'app-script-run-browser',
  imports: [
    CommonModule,
    FormsModule,
    RouterModule,
    MatIconModule,
    MatTooltipModule,
    MatProgressSpinnerModule,
    TranscriptContextPaneComponent
  ],
  templateUrl: './script-run-browser.component.html',
  styleUrls: ['./script-run-browser.component.css']
})
export class ScriptRunBrowserComponent implements OnInit, OnDestroy {
  activeMode: 'runs' | 'registry' = 'runs';

  runs: ScriptRunView[] = [];
  groups: ScriptRunGroup[] = [];
  totalMatching = 0;
  summary: ScriptRunSummary | null = null;
  facets: ScriptRunFacets = { projects: [], scripts: [], interpreters: [], statuses: [] };

  registeredScripts: RegisteredScriptView[] = [];
  registryLoading = false;
  registryQuery = '';
  expandedScripts: Record<string, boolean> = {};

  loading = false;
  error = '';
  private readonly subs = new Subscription();

  groupBy: 'conversation' | 'script' | 'project' | 'status' | 'none' = 'conversation';
  showTranscriptContext = true;

  // Filters & sorting
  query = '';
  sessionId = '';
  projectDirectory = '';
  scriptName = '';
  interpreter = '';
  status = '';
  sortBy = 'timestamp';
  sortDir: 'asc' | 'desc' = 'desc';
  limit = 200;

  expanded: Record<string, boolean> = {};
  detailsById: Record<string, ScriptRunDetailView> = {};
  loadingDetail: Record<string, boolean> = {};
  outputFilter: Record<string, string> = {};
  showSourceInRun: Record<string, boolean> = {};
  copiedId: string | null = null;

  readonly sortOptions = [
    { value: 'timestamp', label: 'Timestamp' },
    { value: 'conversation', label: 'Conversation / Session' },
    { value: 'script', label: 'Script Name' },
    { value: 'duration', label: 'Duration' },
    { value: 'status', label: 'Status' },
    { value: 'interpreter', label: 'Interpreter' }
  ];

  constructor(
    private readonly codingTools: CodingToolsService,
    private readonly liveRefresh: CodingLiveRefreshService,
    private readonly route: ActivatedRoute
  ) {}

  ngOnInit(): void {
    const qSession = this.route.snapshot.queryParamMap.get('sessionId');
    if (qSession) this.sessionId = qSession;
    const qScript = this.route.snapshot.queryParamMap.get('scriptName');
    if (qScript) this.scriptName = qScript;
    const qProject = this.route.snapshot.queryParamMap.get('projectDirectory');
    if (qProject) this.projectDirectory = qProject;
    const qTab = this.route.snapshot.queryParamMap.get('tab');
    if (qTab === 'registry') this.activeMode = 'registry';

    this.search();
    this.loadRegistry();

    this.subs.add(this.liveRefresh.updates$.subscribe(() => {
      if (this.liveRefresh.autoRefresh) {
        this.search(true);
      }
    }));
    this.subs.add(this.liveRefresh.manualRefresh$.subscribe(() => {
      this.search(true);
      this.loadRegistry(true);
    }));
  }

  ngOnDestroy(): void {
    this.subs.unsubscribe();
  }

  search(silent = false): void {
    if (!silent) {
      this.loading = true;
      this.error = '';
    }
    this.codingTools.listScriptRuns({
      projectDirectory: this.projectDirectory || undefined,
      sessionId: this.sessionId.trim() || undefined,
      scriptName: this.scriptName || undefined,
      interpreter: this.interpreter || undefined,
      status: this.status || undefined,
      query: this.query.trim() || undefined,
      sortBy: this.sortBy,
      sortDir: this.sortDir,
      limit: this.limit
    }).subscribe({
      next: res => {
        this.runs = res.runs || [];
        this.totalMatching = res.total ?? this.runs.length;
        this.summary = res.summary || null;
        if (res.facets) {
          this.facets = res.facets;
        }
        this.rebuildGroups();
        this.loading = false;
      },
      error: err => {
        this.loading = false;
        if (!silent) {
          this.error = err?.error?.error || err?.message || 'Failed to load script runs.';
        }
      }
    });
  }

  loadRegistry(silent = false): void {
    if (!silent) {
      this.registryLoading = true;
    }
    this.codingTools.listRegisteredScripts(this.projectDirectory || undefined).subscribe({
      next: list => {
        this.registeredScripts = list || [];
        this.registryLoading = false;
      },
      error: () => {
        this.registryLoading = false;
      }
    });
  }

  get filteredRegisteredScripts(): RegisteredScriptView[] {
    const q = this.registryQuery.trim().toLowerCase();
    if (!q) return this.registeredScripts;
    return this.registeredScripts.filter(s =>
      (s.name || '').toLowerCase().includes(q)
      || (s.description || '').toLowerCase().includes(q)
      || (s.interpreter || '').toLowerCase().includes(q)
      || (s.projectName || '').toLowerCase().includes(q)
    );
  }

  filterByScript(name: string): void {
    this.scriptName = name;
    this.activeMode = 'runs';
    this.search();
  }

  resetFilters(): void {
    this.query = '';
    this.sessionId = '';
    this.projectDirectory = '';
    this.scriptName = '';
    this.interpreter = '';
    this.status = '';
    this.sortBy = 'timestamp';
    this.sortDir = 'desc';
    this.search();
  }

  toggleSortDir(): void {
    this.sortDir = this.sortDir === 'desc' ? 'asc' : 'desc';
    this.search();
  }

  rebuildGroups(): void {
    if (this.groupBy === 'none') {
      this.groups = [{
        key: 'all',
        label: `All matching script runs (${this.runs.length})`,
        runs: this.runs,
        passedCount: this.runs.filter(r => this.isPass(r)).length,
        cachedCount: this.runs.filter(r => this.isCached(r)).length,
        failedCount: this.runs.filter(r => this.isFail(r)).length,
        totalDurationMs: this.runs.reduce((acc, r) => acc + (r.durationMs || 0), 0)
      }];
      return;
    }

    const map = new Map<string, ScriptRunGroup>();
    for (const r of this.runs) {
      let key: string;
      let label: string;
      let subLabel: string | undefined;
      let route: string[] | undefined;

      if (this.groupBy === 'conversation') {
        key = r.sessionId || '(no-session)';
        label = r.conversationTitle
          ? r.conversationTitle
          : (r.sessionId ? `Session ${this.shortSession(r.sessionId)}` : 'Verification ledger / unlinked runs');
        subLabel = r.sessionId ? `#${this.shortSession(r.sessionId)}` : undefined;
        route = r.sessionId ? ['/reviews', r.sessionId] : undefined;
      } else if (this.groupBy === 'script') {
        key = r.scriptName || '(unnamed-script)';
        label = r.scriptName || 'Unnamed script';
        subLabel = r.interpreter || undefined;
      } else if (this.groupBy === 'project') {
        key = r.projectDirectory || '(unknown-project)';
        label = r.projectName || r.projectDirectory || 'Unknown project';
        subLabel = r.projectDirectory || undefined;
      } else {
        key = r.status || 'unknown';
        label = this.statusLabel(r.status);
      }

      let group = map.get(key);
      if (!group) {
        group = {
          key,
          label,
          subLabel,
          route,
          runs: [],
          passedCount: 0,
          cachedCount: 0,
          failedCount: 0,
          totalDurationMs: 0
        };
        map.set(key, group);
      }
      group.runs.push(r);
      if (this.isCached(r)) group.cachedCount++;
      else if (this.isPass(r)) group.passedCount++;
      else group.failedCount++;
      group.totalDurationMs += r.durationMs || 0;
    }
    this.groups = Array.from(map.values());
  }

  toggleRun(r: ScriptRunView): void {
    const next = !this.expanded[r.id];
    this.expanded[r.id] = next;
    if (next && !this.detailsById[r.id] && !this.loadingDetail[r.id]) {
      this.loadingDetail[r.id] = true;
      this.codingTools.getScriptRunDetail(r.id, r.projectDirectory || undefined).subscribe({
        next: detail => {
          this.detailsById[r.id] = detail;
          this.loadingDetail[r.id] = false;
        },
        error: () => {
          this.loadingDetail[r.id] = false;
        }
      });
    }
  }

  filteredOutput(id: string): string {
    const raw = this.detailsById[id]?.output || '';
    const needle = (this.outputFilter[id] || '').trim().toLowerCase();
    if (!needle) return raw;
    return raw
      .split('\n')
      .filter(line => line.toLowerCase().includes(needle))
      .join('\n');
  }

  copyText(text: string | null | undefined, id: string, event?: Event): void {
    event?.stopPropagation();
    if (!text || typeof navigator === 'undefined' || !navigator.clipboard) return;
    navigator.clipboard.writeText(text).then(() => {
      this.copiedId = id;
      setTimeout(() => {
        if (this.copiedId === id) this.copiedId = null;
      }, 1500);
    }).catch(() => {});
  }

  scriptKey(s: RegisteredScriptView): string {
    return `${s.scope}:${s.projectDirectory || 'user'}:${s.name}`;
  }

  isCached(r: ScriptRunView): boolean {
    return r.cached || (r.status || '').toLowerCase() === 'cached';
  }

  isPass(r: ScriptRunView): boolean {
    return !this.isCached(r) && (r.status || '').toLowerCase() === 'success';
  }

  isFail(r: ScriptRunView): boolean {
    const s = (r.status || '').toLowerCase();
    return s !== 'success' && s !== 'cached';
  }

  statusClass(status?: string | null): string {
    const s = (status || '').toLowerCase();
    if (s === 'success') return 'st-success';
    if (s === 'cached') return 'st-cached';
    if (s === 'timed_out') return 'st-timeout';
    if (s === 'aborted') return 'st-aborted';
    return 'st-failed';
  }

  statusIcon(status?: string | null): string {
    const s = (status || '').toLowerCase();
    if (s === 'success') return 'check_circle';
    if (s === 'cached') return 'bolt';
    if (s === 'timed_out') return 'schedule';
    if (s === 'aborted') return 'cancel';
    return 'error';
  }

  statusLabel(status?: string | null): string {
    const s = (status || '').toLowerCase();
    if (s === 'success') return 'Success';
    if (s === 'cached') return 'Cached';
    if (s === 'timed_out') return 'Timed Out';
    if (s === 'aborted') return 'Aborted';
    if (s === 'failed') return 'Failed';
    return status || 'Unknown';
  }

  shortSession(sessionId?: string | null): string {
    if (!sessionId) return '';
    return sessionId.length > 10 ? sessionId.slice(0, 8) : sessionId;
  }

  formatDuration(ms?: number | null): string {
    if (!ms || ms <= 0) return '<1ms';
    if (ms < 1000) return `${ms}ms`;
    const secs = ms / 1000;
    if (secs < 60) return `${secs.toFixed(1)}s`;
    const mins = Math.floor(secs / 60);
    const rem = Math.round(secs % 60);
    return `${mins}m ${rem}s`;
  }

  formatTime(iso?: string | null): string {
    if (!iso) return '';
    const d = new Date(iso);
    return isNaN(d.getTime()) ? iso : d.toLocaleString();
  }
}

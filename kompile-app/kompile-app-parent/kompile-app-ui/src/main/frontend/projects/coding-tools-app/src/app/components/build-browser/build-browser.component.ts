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
  BuildDetailView,
  BuildFacets,
  BuildRecordView,
  BuildSummary,
  CodingToolsService
} from '../../services/coding-tools.service';
import { CodingLiveRefreshService } from '../../services/coding-live-refresh.service';
import { TranscriptContextPaneComponent } from '@shared/components/transcript-context-pane/transcript-context-pane.component';

export interface BuildEntryGroup {
  key: string;
  label: string;
  subLabel?: string;
  route?: string[];
  builds: BuildRecordView[];
  passedCount: number;
  failedCount: number;
  totalDurationMs: number;
}

@Component({
  standalone: true,
  selector: 'app-build-browser',
  imports: [
    CommonModule,
    FormsModule,
    RouterModule,
    MatIconModule,
    MatTooltipModule,
    MatProgressSpinnerModule,
    TranscriptContextPaneComponent
  ],
  templateUrl: './build-browser.component.html',
  styleUrls: ['./build-browser.component.css']
})
export class BuildBrowserComponent implements OnInit, OnDestroy {
  builds: BuildRecordView[] = [];
  groups: BuildEntryGroup[] = [];
  totalMatching = 0;
  summary: BuildSummary | null = null;
  facets: BuildFacets = { projects: [], buildTools: [], statuses: [], branches: [] };

  loading = false;
  error = '';
  private readonly subs = new Subscription();

  groupBy: 'conversation' | 'project' | 'tool' | 'status' | 'none' = 'conversation';
  showTranscriptContext = true;

  // Filters & sorting
  query = '';
  sessionId = '';
  projectDirectory = '';
  buildTool = '';
  status = '';
  branch = '';
  sortBy = 'timestamp';
  sortDir: 'asc' | 'desc' = 'desc';
  limit = 200;

  expanded: Record<string, boolean> = {};
  detailsById: Record<string, BuildDetailView> = {};
  loadingDetail: Record<string, boolean> = {};
  outputFilter: Record<string, string> = {};
  copiedId: string | null = null;

  readonly sortOptions = [
    { value: 'timestamp', label: 'Timestamp' },
    { value: 'conversation', label: 'Conversation / Session' },
    { value: 'duration', label: 'Duration' },
    { value: 'status', label: 'Status' },
    { value: 'build_tool', label: 'Build Tool' },
    { value: 'output_chars', label: 'Output Size' }
  ];

  constructor(
    private readonly codingTools: CodingToolsService,
    private readonly liveRefresh: CodingLiveRefreshService,
    private readonly route: ActivatedRoute
  ) {}

  ngOnInit(): void {
    const qSession = this.route.snapshot.queryParamMap.get('sessionId');
    if (qSession) {
      this.sessionId = qSession;
    }
    const qProject = this.route.snapshot.queryParamMap.get('projectDirectory');
    if (qProject) {
      this.projectDirectory = qProject;
    }
    this.search();

    this.subs.add(this.liveRefresh.updates$.subscribe(() => {
      if (this.liveRefresh.autoRefresh) {
        this.search(true);
      }
    }));
    this.subs.add(this.liveRefresh.manualRefresh$.subscribe(() => {
      this.search(true);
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
    this.codingTools.listBuilds({
      projectDirectory: this.projectDirectory || undefined,
      sessionId: this.sessionId.trim() || undefined,
      buildTool: this.buildTool || undefined,
      status: this.status || undefined,
      branch: this.branch || undefined,
      query: this.query.trim() || undefined,
      sortBy: this.sortBy,
      sortDir: this.sortDir,
      limit: this.limit
    }).subscribe({
      next: res => {
        this.builds = res.builds || [];
        this.totalMatching = res.total ?? this.builds.length;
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
          this.error = err?.error?.error || err?.message || 'Failed to load build provenance records.';
        }
      }
    });
  }

  resetFilters(): void {
    this.query = '';
    this.sessionId = '';
    this.projectDirectory = '';
    this.buildTool = '';
    this.status = '';
    this.branch = '';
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
        label: `All matching builds (${this.builds.length})`,
        builds: this.builds,
        passedCount: this.builds.filter(b => this.isPass(b.status)).length,
        failedCount: this.builds.filter(b => !this.isPass(b.status)).length,
        totalDurationMs: this.builds.reduce((acc, b) => acc + (b.durationMs || 0), 0)
      }];
      return;
    }

    const map = new Map<string, BuildEntryGroup>();
    for (const b of this.builds) {
      let key: string;
      let label: string;
      let subLabel: string | undefined;
      let route: string[] | undefined;

      if (this.groupBy === 'conversation') {
        key = b.sessionId || '(no-session)';
        label = b.conversationTitle
          ? b.conversationTitle
          : (b.sessionId ? `Session ${this.shortSession(b.sessionId)}` : 'Unlinked / manual builds');
        subLabel = b.sessionId ? `#${this.shortSession(b.sessionId)}` : undefined;
        route = b.sessionId ? ['/reviews', b.sessionId] : undefined;
      } else if (this.groupBy === 'project') {
        key = b.projectDirectory || '(unknown-project)';
        label = b.projectName || b.projectDirectory || 'Unknown project';
        subLabel = b.projectDirectory;
      } else if (this.groupBy === 'tool') {
        key = b.buildTool || '(unknown-tool)';
        label = b.buildTool ? `${b.buildTool} builds` : 'Unspecified build tool';
      } else {
        key = b.status || 'unknown';
        label = this.statusLabel(b.status);
      }

      let group = map.get(key);
      if (!group) {
        group = {
          key,
          label,
          subLabel,
          route,
          builds: [],
          passedCount: 0,
          failedCount: 0,
          totalDurationMs: 0
        };
        map.set(key, group);
      }
      group.builds.push(b);
      if (this.isPass(b.status)) group.passedCount++;
      else group.failedCount++;
      group.totalDurationMs += b.durationMs || 0;
    }
    this.groups = Array.from(map.values());
  }

  toggleBuild(b: BuildRecordView): void {
    const next = !this.expanded[b.id];
    this.expanded[b.id] = next;
    if (next && !this.detailsById[b.id] && !this.loadingDetail[b.id]) {
      this.loadingDetail[b.id] = true;
      this.codingTools.getBuildDetail(b.id, b.projectDirectory).subscribe({
        next: detail => {
          this.detailsById[b.id] = detail;
          this.loadingDetail[b.id] = false;
        },
        error: () => {
          this.loadingDetail[b.id] = false;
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

  isPass(status?: string | null): boolean {
    return (status || '').toLowerCase() === 'success';
  }

  statusClass(status?: string | null): string {
    const s = (status || '').toLowerCase();
    if (s === 'success') return 'st-success';
    if (s === 'timed_out') return 'st-timeout';
    if (s === 'aborted') return 'st-aborted';
    return 'st-failed';
  }

  statusIcon(status?: string | null): string {
    const s = (status || '').toLowerCase();
    if (s === 'success') return 'check_circle';
    if (s === 'timed_out') return 'schedule';
    if (s === 'aborted') return 'cancel';
    return 'error';
  }

  statusLabel(status?: string | null): string {
    const s = (status || '').toLowerCase();
    if (s === 'success') return 'Success';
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

  formatChars(chars?: number | null): string {
    if (!chars || chars <= 0) return '0 B';
    if (chars < 1024) return `${chars} chars`;
    if (chars < 1024 * 1024) return `${(chars / 1024).toFixed(1)} KB`;
    return `${(chars / (1024 * 1024)).toFixed(1)} MB`;
  }

  formatTime(iso?: string | null): string {
    if (!iso) return '';
    const d = new Date(iso);
    return isNaN(d.getTime()) ? iso : d.toLocaleString();
  }
}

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
  MilestoneFacets,
  MilestoneSummary,
  TestMilestoneDetailView,
  TestMilestoneView
} from '../../services/coding-tools.service';
import { CodingLiveRefreshService } from '../../services/coding-live-refresh.service';
import { TranscriptContextPaneComponent } from '@shared/components/transcript-context-pane/transcript-context-pane.component';

export interface MilestoneEntryGroup {
  key: string;
  label: string;
  subLabel?: string;
  route?: string[];
  milestones: TestMilestoneView[];
  passedCount: number;
  failedCount: number;
  inconclusiveCount: number;
  totalTests: number;
}

@Component({
  standalone: true,
  selector: 'app-milestone-browser',
  imports: [
    CommonModule,
    FormsModule,
    RouterModule,
    MatIconModule,
    MatTooltipModule,
    MatProgressSpinnerModule,
    TranscriptContextPaneComponent
  ],
  templateUrl: './milestone-browser.component.html',
  styleUrls: ['./milestone-browser.component.css']
})
export class MilestoneBrowserComponent implements OnInit, OnDestroy {
  milestones: TestMilestoneView[] = [];
  groups: MilestoneEntryGroup[] = [];
  totalMatching = 0;
  summary: MilestoneSummary | null = null;
  facets: MilestoneFacets = {
    projects: [],
    outcomes: [],
    modules: [],
    sources: [],
    frameworks: [],
    branches: [],
    kinds: []
  };

  loading = false;
  error = '';
  private readonly subs = new Subscription();

  groupBy: 'none' | 'conversation' | 'module' | 'project' | 'outcome' = 'none';
  showTranscriptContext = true;

  // Filters & sorting
  query = '';
  sessionId = '';
  projectDirectory = '';
  outcome = '';
  module = '';
  source = '';
  framework = '';
  branch = '';
  kind = '';
  tag = '';
  sortBy = 'timestamp';
  sortDir: 'asc' | 'desc' = 'desc';
  limit = 200;

  expanded: Record<string, boolean> = {};
  detailsById: Record<string, TestMilestoneDetailView> = {};
  loadingDetail: Record<string, boolean> = {};
  logFilter: Record<string, string> = {};
  showRawJson: Record<string, boolean> = {};
  copiedId: string | null = null;

  readonly sortOptions = [
    { value: 'timestamp', label: 'Timestamp' },
    { value: 'outcome', label: 'Outcome' },
    { value: 'total_tests', label: 'Total Tests' },
    { value: 'failed', label: 'Failed Count' },
    { value: 'duration', label: 'Duration' },
    { value: 'module', label: 'Module' },
    { value: 'conversation', label: 'Conversation / Session' }
  ];

  constructor(
    private readonly codingTools: CodingToolsService,
    private readonly liveRefresh: CodingLiveRefreshService,
    private readonly route: ActivatedRoute
  ) {}

  ngOnInit(): void {
    this.subs.add(
      this.route.queryParams.subscribe(qp => {
        if (qp['sessionId']) this.sessionId = qp['sessionId'];
        if (qp['projectDirectory']) this.projectDirectory = qp['projectDirectory'];
        if (qp['module']) this.module = qp['module'];
        if (qp['outcome']) this.outcome = qp['outcome'];
        if (qp['branch']) this.branch = qp['branch'];
        if (qp['tag']) this.tag = qp['tag'];
        if (qp['q']) this.query = qp['q'];
        this.search();
      })
    );

    this.subs.add(
      this.liveRefresh.updates$.subscribe(() => {
        if (this.liveRefresh.autoRefresh) {
          this.search(true);
        }
      })
    );
    this.subs.add(
      this.liveRefresh.manualRefresh$.subscribe(() => {
        this.search(true);
      })
    );
  }

  ngOnDestroy(): void {
    this.subs.unsubscribe();
  }

  search(silent = false): void {
    if (!silent) {
      this.loading = true;
      this.error = '';
    }
    this.codingTools.listMilestones({
      projectDirectory: this.projectDirectory || undefined,
      sessionId: this.sessionId.trim() || undefined,
      module: this.module || undefined,
      outcome: this.outcome || undefined,
      source: this.source || undefined,
      framework: this.framework || undefined,
      branch: this.branch || undefined,
      kind: this.kind || undefined,
      tag: this.tag.trim() || undefined,
      query: this.query.trim() || undefined,
      sortBy: this.sortBy,
      sortDir: this.sortDir,
      limit: this.limit
    }).subscribe({
      next: resp => {
        this.milestones = resp.milestones || [];
        this.totalMatching = resp.totalMatching || 0;
        this.summary = resp.summary || null;
        this.facets = resp.facets || {
          projects: [],
          outcomes: [],
          modules: [],
          sources: [],
          frameworks: [],
          branches: [],
          kinds: []
        };
        this.rebuildGroups();
        this.loading = false;
      },
      error: err => {
        this.error = err?.error?.message || err?.message || 'Failed to load test milestones';
        this.loading = false;
      }
    });
  }

  resetFilters(): void {
    this.query = '';
    this.sessionId = '';
    this.projectDirectory = '';
    this.outcome = '';
    this.module = '';
    this.source = '';
    this.framework = '';
    this.branch = '';
    this.kind = '';
    this.tag = '';
    this.sortBy = 'timestamp';
    this.sortDir = 'desc';
    this.search();
  }

  filterByTag(t: string, event?: Event): void {
    event?.stopPropagation();
    this.tag = this.tag === t ? '' : t;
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
        label: `Matching test milestones (${this.milestones.length}${this.totalMatching > this.milestones.length ? ' of ' + this.totalMatching : ''})`,
        milestones: this.milestones,
        passedCount: this.milestones.filter(m => m.outcome === 'passed').length,
        failedCount: this.milestones.filter(m => m.outcome === 'failed').length,
        inconclusiveCount: this.milestones.filter(m => !m.conclusive).length,
        totalTests: this.milestones.reduce((acc, m) => acc + (m.totalTests || 0), 0)
      }];
      return;
    }

    const map = new Map<string, MilestoneEntryGroup>();
    for (const m of this.milestones) {
      let key: string;
      let label: string;
      let subLabel: string | undefined;
      let route: string[] | undefined;

      if (this.groupBy === 'conversation') {
        key = m.sessionId || '(no-session)';
        label = m.conversationTitle
          ? m.conversationTitle
          : (m.sessionId ? `Session ${this.shortSession(m.sessionId)}` : 'Unlinked / manual milestones');
        subLabel = m.sessionId ? `#${this.shortSession(m.sessionId)}` : undefined;
        route = m.sessionId ? ['/reviews', m.sessionId] : undefined;
      } else if (this.groupBy === 'module') {
        key = m.module || '(unspecified-module)';
        label = m.module || 'Unspecified module';
      } else if (this.groupBy === 'project') {
        key = m.projectDirectory || '(unknown-project)';
        label = m.projectName || m.projectDirectory || 'Unknown project';
        subLabel = m.projectDirectory;
      } else {
        key = m.outcome || 'inconclusive';
        label = this.outcomeLabel(m.outcome);
      }

      let group = map.get(key);
      if (!group) {
        group = {
          key,
          label,
          subLabel,
          route,
          milestones: [],
          passedCount: 0,
          failedCount: 0,
          inconclusiveCount: 0,
          totalTests: 0
        };
        map.set(key, group);
      }
      group.milestones.push(m);
      if (m.outcome === 'passed') group.passedCount++;
      else if (m.outcome === 'failed') group.failedCount++;
      else group.inconclusiveCount++;
      group.totalTests += m.totalTests || 0;
    }
    this.groups = Array.from(map.values());
  }

  toggleMilestone(m: TestMilestoneView): void {
    const next = !this.expanded[m.id];
    this.expanded[m.id] = next;
    if (next && !this.detailsById[m.id] && !this.loadingDetail[m.id]) {
      this.loadingDetail[m.id] = true;
      this.codingTools.getMilestoneDetail(m.id, m.projectDirectory).subscribe({
        next: detail => {
          this.detailsById[m.id] = detail;
          this.loadingDetail[m.id] = false;
        },
        error: () => {
          this.loadingDetail[m.id] = false;
        }
      });
    }
  }

  filteredLog(id: string): string {
    const raw = this.detailsById[id]?.logPreview || '';
    const needle = (this.logFilter[id] || '').trim().toLowerCase();
    if (!needle) return raw;
    return raw
      .split('\n')
      .filter(line => line.toLowerCase().includes(needle))
      .join('\n');
  }

  rawJsonText(id: string): string {
    const raw = this.detailsById[id]?.rawFields;
    return raw ? JSON.stringify(raw, null, 2) : '';
  }

  copyText(text: string | null | undefined, id: string, event?: Event): void {
    event?.stopPropagation();
    if (!text || typeof navigator === 'undefined' || !navigator.clipboard) return;
    navigator.clipboard.writeText(text).then(() => {
      this.copiedId = id;
      setTimeout(() => {
        if (this.copiedId === id) this.copiedId = null;
      }, 1500);
    });
  }

  outcomeClass(outcome: string): string {
    switch ((outcome || '').toLowerCase()) {
      case 'passed': return 'st-success';
      case 'failed': return 'st-failed';
      case 'interrupted':
      case 'timeout':
      case 'aborted': return 'st-timeout';
      default: return 'st-aborted';
    }
  }

  outcomeIcon(outcome: string): string {
    switch ((outcome || '').toLowerCase()) {
      case 'passed': return 'check_circle';
      case 'failed': return 'cancel';
      case 'interrupted':
      case 'timeout': return 'timer_off';
      default: return 'help_outline';
    }
  }

  outcomeLabel(outcome: string): string {
    const s = (outcome || '').toLowerCase();
    switch (s) {
      case 'passed': return 'Passed';
      case 'failed': return 'Failed';
      case 'interrupted': return 'Interrupted';
      case 'timeout': return 'Timed out';
      case 'aborted': return 'Aborted';
      case 'no_tests': return 'No tests';
      case 'inconclusive': return 'Inconclusive';
      default: return outcome ? outcome.charAt(0).toUpperCase() + outcome.slice(1) : 'Unknown';
    }
  }

  passPct(m: TestMilestoneView): number {
    if (!m.totalTests || m.totalTests <= 0) return 0;
    return Math.min(100, Math.round((m.passed / m.totalTests) * 100));
  }

  failPct(m: TestMilestoneView): number {
    if (!m.totalTests || m.totalTests <= 0) return 0;
    return Math.min(100, Math.round(((m.failed + m.errors) / m.totalTests) * 100));
  }

  shortSession(id?: string | null): string {
    if (!id) return '';
    return id.length > 10 ? id.slice(0, 10) : id;
  }

  formatDuration(ms?: number | null): string {
    if (!ms || ms <= 0) return '—';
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

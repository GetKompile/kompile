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
import { RouterModule } from '@angular/router';
import { MatIconModule } from '@angular/material/icon';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { Subscription } from 'rxjs';
import { debounceTime } from 'rxjs/operators';
import {
  DiffAgent,
  DiffIndexEntry,
  DiffIndexService,
  DiffModelSummary,
  DiffProject
} from '@shared/services/diff-index.service';
import {
  CodingToolsService,
  CodeReview,
  ReviewComment
} from '../../services/coding-tools.service';
import { CodingLiveRefreshService } from '../../services/coding-live-refresh.service';
import {
  DiffViewMode,
  NewInlineCommentEvent,
  PrDiffViewerComponent,
  UpdateInlineCommentEvent
} from '../pr-diff-viewer/pr-diff-viewer.component';
import { TranscriptContextPaneComponent } from '@shared/components/transcript-context-pane/transcript-context-pane.component';

export interface DiffEntryGroup {
  key: string;
  label: string;
  subLabel?: string;
  route?: string[];
  entries: DiffIndexEntry[];
  linesAdded: number;
  linesRemoved: number;
}

@Component({
  standalone: true,
  selector: 'app-diff-index-explorer',
  imports: [
    CommonModule,
    FormsModule,
    RouterModule,
    MatIconModule,
    MatTooltipModule,
    MatProgressSpinnerModule,
    PrDiffViewerComponent,
    TranscriptContextPaneComponent
  ],
  templateUrl: './diff-index-explorer.component.html',
  styleUrls: ['./diff-index-explorer.component.css']
})
export class DiffIndexExplorerComponent implements OnInit, OnDestroy {
  entries: DiffIndexEntry[] = [];
  groups: DiffEntryGroup[] = [];
  projects: DiffProject[] = [];
  agents: DiffAgent[] = [];
  models: DiffModelSummary[] = [];

  loading = false;
  loadingMore = false;
  hasMore = false;
  error = '';
  private readonly liveSubs = new Subscription();
  private searchSub?: Subscription;
  viewMode: DiffViewMode = 'unified';
  showTranscriptContext = true;
  groupBy: 'none' | 'conversation' | 'file' | 'draft' = 'conversation';

  // Filters & sorting
  projectDirectory = '';
  agent = '';
  source = '';
  model = '';
  diffType = '';
  sessionId = '';
  filePath = '';
  contentQuery = '';
  sortBy = 'timestamp';
  sortDir: 'asc' | 'desc' = 'desc';
  limit = 50;

  expanded: Record<string, boolean> = {};
  hydratedEntries: Record<string, DiffIndexEntry> = {};
  loadingEntry: Record<string, boolean> = {};
  entryError: Record<string, string> = {};
  reviewsByEntry: Record<string, CodeReview> = {};
  private static readonly EMPTY_COMMENTS: ReviewComment[] = [];
  private readonly badgesCache = new Map<string, string[]>();
  private readonly formattedTimeCache = new Map<string, string>();

  readonly sortOptions = [
    { value: 'timestamp', label: 'Timestamp' },
    { value: 'conversation', label: 'Conversation / Session' },
    { value: 'total_changes', label: 'Total Lines Changed' },
    { value: 'lines_added', label: 'Lines Added' },
    { value: 'lines_removed', label: 'Lines Removed' },
    { value: 'file_path', label: 'File Path' },
    { value: 'agent', label: 'Agent' },
    { value: 'model', label: 'Model' },
    { value: 'diff_type', label: 'Diff Type' }
  ];

  constructor(
    private readonly diffIndex: DiffIndexService,
    private readonly codingTools: CodingToolsService,
    private readonly liveRefresh: CodingLiveRefreshService
  ) {}

  ngOnInit(): void {
    this.loadMetadata();
    this.search();

    this.liveSubs.add(this.liveRefresh.updates$.pipe(debounceTime(1500)).subscribe(() => {
      if (this.liveRefresh.autoRefresh) {
        this.search(true);
      }
    }));
    this.liveSubs.add(this.liveRefresh.manualRefresh$.subscribe(() => {
      this.loadMetadata();
      this.search(true);
    }));
  }

  ngOnDestroy(): void {
    this.searchSub?.unsubscribe();
    this.liveSubs.unsubscribe();
  }

  private loadMetadata(): void {
    this.diffIndex.listProjects().subscribe({ next: p => (this.projects = p || []), error: () => {} });
    this.diffIndex.listAgents().subscribe({ next: a => (this.agents = a || []), error: () => {} });
    this.diffIndex.listModels().subscribe({ next: m => (this.models = m || []), error: () => {} });
  }

  search(silent = false): void {
    this.searchSub?.unsubscribe();
    if (!silent) {
      this.loading = true;
      this.error = '';
    }
    const fetchLimit = silent && this.entries.length > this.limit ? this.entries.length : this.limit;
    this.searchSub = this.diffIndex.search({
      projectDirectory: this.projectDirectory || undefined,
      agent: this.agent || undefined,
      source: this.source || undefined,
      model: this.model || undefined,
      diffType: this.diffType || undefined,
      conversation: this.sessionId.trim() || undefined,
      filePath: this.filePath.trim() || undefined,
      contentQuery: this.contentQuery.trim() || undefined,
      sortBy: this.sortBy,
      sortDir: this.sortDir,
      offset: 0,
      limit: fetchLimit,
      includeContent: false
    }).subscribe({
      next: rows => {
        this.entries = rows || [];
        this.hasMore = this.entries.length >= fetchLimit;
        this.rebuildGroups();
        this.loading = false;
      },
      error: err => {
        if (!silent) {
          this.entries = [];
          this.groups = [];
          this.hasMore = false;
          this.error = err?.error?.message || err?.message || 'Failed to query Diff Index';
        }
        this.loading = false;
      }
    });
  }

  loadMore(): void {
    if (this.loading || this.loadingMore || !this.hasMore) {
      return;
    }
    this.loadingMore = true;
    const nextOffset = this.entries.length;
    this.diffIndex.search({
      projectDirectory: this.projectDirectory || undefined,
      agent: this.agent || undefined,
      source: this.source || undefined,
      model: this.model || undefined,
      diffType: this.diffType || undefined,
      conversation: this.sessionId.trim() || undefined,
      filePath: this.filePath.trim() || undefined,
      contentQuery: this.contentQuery.trim() || undefined,
      sortBy: this.sortBy,
      sortDir: this.sortDir,
      offset: nextOffset,
      limit: this.limit,
      includeContent: false
    }).subscribe({
      next: rows => {
        const added = rows || [];
        const existingIds = new Set(this.entries.map(e => e.id));
        const unique = added.filter(e => !existingIds.has(e.id));
        this.entries = [...this.entries, ...unique];
        this.hasMore = added.length >= this.limit;
        this.rebuildGroups();
        this.loadingMore = false;
      },
      error: () => {
        this.loadingMore = false;
      }
    });
  }

  rebuildGroups(): void {
    if (this.groupBy === 'none') {
      this.groups = [{
        key: 'all',
        label: `All Diff Entries (${this.entries.length})`,
        entries: this.entries,
        linesAdded: this.entries.reduce((s, e) => s + (e.linesAdded || 0), 0),
        linesRemoved: this.entries.reduce((s, e) => s + (e.linesRemoved || 0), 0)
      }];
      return;
    }

    const map = new Map<string, DiffEntryGroup>();
    for (const e of this.entries) {
      let key = '';
      let label = '';
      let subLabel: string | undefined;
      let route: string[] | undefined;

      if (this.groupBy === 'conversation') {
        key = e.sessionId || '(no conversation)';
        if (e.sessionId) {
          label = e.conversationTitle || `Conversation ${this.shortSession(e.sessionId)}`;
          subLabel = e.sessionId;
          route = ['/reviews', e.sessionId];
        } else {
          label = 'Unattributed edits';
        }
      } else if (this.groupBy === 'file') {
        key = e.filePath || '(unknown file)';
        label = key;
      } else {
        key = e.draftId || '(non-draft)';
        label = e.draftId ? `Draft ${e.draftId}` : 'Direct transcript edits';
        route = e.draftId ? ['/drafts', e.draftId] : undefined;
      }

      let g = map.get(key);
      if (!g) {
        g = { key, label, subLabel, route, entries: [], linesAdded: 0, linesRemoved: 0 };
        map.set(key, g);
      } else if (this.groupBy === 'conversation' && e.conversationTitle && g.label.startsWith('Conversation ')) {
        g.label = e.conversationTitle;
      }
      g.entries.push(e);
      g.linesAdded += e.linesAdded || 0;
      g.linesRemoved += e.linesRemoved || 0;
    }
    this.groups = Array.from(map.values());
  }

  shortSession(id?: string | null): string {
    if (!id) return '';
    return id.length > 12 ? id.slice(0, 12) + '…' : id;
  }

  toggleSortDir(): void {
    this.sortDir = this.sortDir === 'desc' ? 'asc' : 'desc';
    this.search();
  }

  toggleEntry(entry: DiffIndexEntry): void {
    const next = !this.expanded[entry.id];
    this.expanded[entry.id] = next;
    if (next) {
      this.ensureEntryHydrated(entry);
      // Reviews are stored in the entry's project (<project>/.kompile/code-reviews); an edit outside
      // any project has nowhere to keep comments.
      if (!this.reviewsByEntry[entry.id] && entry.projectDirectory) {
        this.codingTools.getReview('diff', entry.id, entry.projectDirectory).subscribe({
          next: rev => (this.reviewsByEntry[entry.id] = rev),
          error: () => {}
        });
      }
    }
  }

  ensureEntryHydrated(entry: DiffIndexEntry, force = false): void {
    if (!force && (this.hydratedEntries[entry.id] || this.hasInlineDiff(entry) || this.loadingEntry[entry.id])) {
      return;
    }
    this.loadingEntry[entry.id] = true;
    delete this.entryError[entry.id];
    this.diffIndex.getEntry(entry.id, { diffOnly: true }).subscribe({
      next: full => {
        this.hydratedEntries[entry.id] = full || entry;
        this.loadingEntry[entry.id] = false;
      },
      error: err => {
        this.entryError[entry.id] = err?.error?.message || err?.message || 'Failed to load diff content';
        this.loadingEntry[entry.id] = false;
      }
    });
  }

  entryForDiff(entry: DiffIndexEntry): DiffIndexEntry {
    return this.hydratedEntries[entry.id] || entry;
  }

  private hasInlineDiff(e: DiffIndexEntry): boolean {
    return !!(e.unifiedDiff || e.oldString || e.newString);
  }

  trackByGroup(_idx: number, g: DiffEntryGroup): string {
    return g.key;
  }

  trackByEntry(_idx: number, e: DiffIndexEntry): string {
    return e.id;
  }

  commentsForEntry(entryId: string): ReviewComment[] {
    return this.reviewsByEntry[entryId]?.comments || DiffIndexExplorerComponent.EMPTY_COMMENTS;
  }

  onAddInlineComment(entry: DiffIndexEntry, ev: NewInlineCommentEvent): void {
    const project = this.reviewsByEntry[entry.id]?.projectDirectory || entry.projectDirectory;
    if (!project) return;
    this.codingTools.addComment('diff', entry.id, {
      ...ev,
      entryId: entry.id,
      projectDirectory: project
    }).subscribe({
      next: updated => (this.reviewsByEntry[entry.id] = updated)
    });
  }

  onUpdateComment(entryId: string, ev: UpdateInlineCommentEvent): void {
    const project = this.reviewsByEntry[entryId]?.projectDirectory;
    if (!project) return;
    this.codingTools.updateComment('diff', entryId, ev.commentId, {
      resolved: ev.resolved,
      replyBody: ev.replyBody
    }, project).subscribe({
      next: updated => (this.reviewsByEntry[entryId] = updated)
    });
  }

  onDeleteComment(entryId: string, commentId: string): void {
    const project = this.reviewsByEntry[entryId]?.projectDirectory;
    if (!project) return;
    this.codingTools.deleteComment('diff', entryId, commentId, project).subscribe({
      next: updated => (this.reviewsByEntry[entryId] = updated)
    });
  }

  entryBadges(e: DiffIndexEntry): string[] {
    const key = `${e.id}:${e.agent || ''}:${e.source || ''}:${e.model || ''}:${e.diffType || ''}`;
    let cached = this.badgesCache.get(key);
    if (!cached) {
      cached = [];
      if (e.agent) cached.push(e.agent);
      if (e.source) cached.push(e.source);
      if (e.model) cached.push(e.model);
      if (e.diffType) cached.push(e.diffType);
      this.badgesCache.set(key, cached);
    }
    return cached;
  }

  resetFilters(): void {
    this.projectDirectory = '';
    this.agent = '';
    this.source = '';
    this.model = '';
    this.diffType = '';
    this.sessionId = '';
    this.filePath = '';
    this.contentQuery = '';
    this.sortBy = 'timestamp';
    this.sortDir = 'desc';
    this.search();
  }

  formatTime(ts?: string | null): string {
    if (!ts) return '';
    let cached = this.formattedTimeCache.get(ts);
    if (cached !== undefined) return cached;
    try {
      const d = new Date(ts);
      cached = isNaN(d.getTime()) ? ts : d.toLocaleString();
    } catch {
      cached = ts;
    }
    this.formattedTimeCache.set(ts, cached);
    return cached;
  }
}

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
import { MatButtonModule } from '@angular/material/button';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { Subscription } from 'rxjs';
import { debounceTime } from 'rxjs/operators';
import {
  CodingToolsService,
  ConversationReviewSummary,
  ReviewStatus
} from '../../services/coding-tools.service';
import { CodingLiveRefreshService } from '../../services/coding-live-refresh.service';
import {
  DiffAgent,
  DiffIndexService,
  DiffIndexStats,
  DiffModelSummary,
  DiffProject
} from '@shared/services/diff-index.service';

@Component({
  standalone: true,
  selector: 'app-pr-list',
  imports: [
    CommonModule,
    FormsModule,
    RouterModule,
    MatIconModule,
    MatButtonModule,
    MatTooltipModule,
    MatProgressSpinnerModule
  ],
  templateUrl: './pr-list.component.html',
  styleUrls: ['./pr-list.component.css']
})
export class PrListComponent implements OnInit, OnDestroy {
  conversations: ConversationReviewSummary[] = [];
  projects: DiffProject[] = [];
  agents: DiffAgent[] = [];
  models: DiffModelSummary[] = [];
  stats: DiffIndexStats | null = null;

  loading = false;
  reindexing = false;
  error = '';
  private readonly liveSubs = new Subscription();
  private convSub?: Subscription;
  private searchTimer?: ReturnType<typeof setTimeout>;

  // Filters & sorting
  query = '';
  selectedProject = '';
  selectedAgent = '';
  selectedSource = '';
  selectedModel = '';
  selectedStatus = '';
  onlyWithDrafts = false;
  sortBy = 'last_timestamp';
  sortDir: 'asc' | 'desc' = 'desc';

  readonly sortOptions = [
    { value: 'last_timestamp', label: 'Recently updated' },
    { value: 'first_timestamp', label: 'Created time' },
    { value: 'total_changes', label: 'Lines changed' },
    { value: 'file_count', label: 'Files changed' },
    { value: 'diff_count', label: 'Edit count' },
    { value: 'draft_count', label: 'Draft count' },
    { value: 'title', label: 'Conversation title' },
    { value: 'session_id', label: 'Session ID' },
    { value: 'review_status', label: 'Review status' }
  ];

  constructor(
    private readonly codingTools: CodingToolsService,
    private readonly diffIndex: DiffIndexService,
    private readonly liveRefresh: CodingLiveRefreshService
  ) {}

  ngOnInit(): void {
    this.loadMetadata();
    this.loadConversations();

    this.liveSubs.add(this.liveRefresh.updates$.pipe(debounceTime(1500)).subscribe(() => {
      if (this.liveRefresh.autoRefresh) {
        this.loadConversations(true);
      }
    }));
    this.liveSubs.add(this.liveRefresh.manualRefresh$.subscribe(() => {
      this.loadMetadata();
      this.loadConversations(true);
    }));
  }

  ngOnDestroy(): void {
    if (this.searchTimer) clearTimeout(this.searchTimer);
    this.convSub?.unsubscribe();
    this.liveSubs.unsubscribe();
  }

  onQueryChange(): void {
    if (this.searchTimer) clearTimeout(this.searchTimer);
    this.searchTimer = setTimeout(() => this.loadConversations(), 250);
  }

  copySessionId(event: Event, sessionId: string): void {
    event.preventDefault();
    event.stopPropagation();
    if (sessionId && navigator?.clipboard?.writeText) {
      navigator.clipboard.writeText(sessionId).catch(() => {});
    }
  }

  loadMetadata(): void {
    this.diffIndex.listProjects().subscribe({ next: p => (this.projects = p || []), error: () => {} });
    this.diffIndex.listAgents().subscribe({ next: a => (this.agents = a || []), error: () => {} });
    this.diffIndex.listModels().subscribe({ next: m => (this.models = m || []), error: () => {} });
    this.diffIndex.getStats().subscribe({ next: s => (this.stats = s), error: () => {} });
  }

  loadConversations(silent = false): void {
    this.convSub?.unsubscribe();
    if (!silent) {
      this.loading = true;
    }
    this.error = '';
    this.convSub = this.codingTools.listConversations({
      projectDirectory: this.selectedProject || undefined,
      agent: this.selectedAgent || undefined,
      source: this.selectedSource || undefined,
      model: this.selectedModel || undefined,
      reviewStatus: this.selectedStatus || undefined,
      hasDrafts: this.onlyWithDrafts || undefined,
      query: this.query.trim() || undefined,
      sortBy: this.sortBy,
      sortDir: this.sortDir,
      limit: 100
    }).subscribe({
      next: items => {
        this.conversations = items || [];
        this.loading = false;
      },
      error: err => {
        if (!silent) {
          this.error = err?.error?.error || err?.message || 'Failed to load conversation reviews.';
        }
        this.loading = false;
      }
    });
  }

  setStatusFilter(status: string): void {
    this.selectedStatus = status;
    this.loadConversations();
  }

  toggleSortDir(): void {
    this.sortDir = this.sortDir === 'desc' ? 'asc' : 'desc';
    this.loadConversations();
  }

  clearFilters(): void {
    this.query = '';
    this.selectedProject = '';
    this.selectedAgent = '';
    this.selectedSource = '';
    this.selectedModel = '';
    this.selectedStatus = '';
    this.onlyWithDrafts = false;
    this.sortBy = 'last_timestamp';
    this.sortDir = 'desc';
    this.loadConversations();
  }

  triggerReindex(): void {
    this.reindexing = true;
    this.diffIndex.reindex().subscribe({
      next: () => {
        setTimeout(() => {
          this.reindexing = false;
          this.loadMetadata();
          this.loadConversations();
        }, 1200);
      },
      error: () => {
        this.reindexing = false;
      }
    });
  }

  get availableSources(): string[] {
    const keys = this.stats?.bySource ? Object.keys(this.stats.bySource) : [];
    return keys.sort();
  }

  countByStatus(status: ReviewStatus): number {
    return this.conversations.filter(c => c.reviewStatus === status).length;
  }

  get totalDraftConversations(): number {
    return this.conversations.filter(c => c.draftCount > 0).length;
  }

  shortId(id: string): string {
    return id && id.length > 14 ? id.slice(0, 14) + '…' : id;
  }

  projectLabel(dir: string): string {
    if (!dir) return '';
    const parts = dir.replace(/\/+$/, '').split('/');
    return parts[parts.length - 1] || dir;
  }

  statusIcon(status: ReviewStatus): string {
    switch (status) {
      case 'APPROVED': return 'check_circle';
      case 'CHANGES_REQUESTED': return 'error_outline';
      case 'COMMENTED': return 'chat';
      default: return 'merge_type';
    }
  }

  statusLabel(status: ReviewStatus): string {
    switch (status) {
      case 'APPROVED': return 'Approved';
      case 'CHANGES_REQUESTED': return 'Changes requested';
      case 'COMMENTED': return 'Commented';
      default: return 'Open';
    }
  }

  relativeTime(ts?: string | null): string {
    if (!ts) return '';
    const ms = Date.parse(ts);
    if (isNaN(ms)) return ts;
    const diff = Date.now() - ms;
    const mins = Math.floor(diff / 60000);
    if (mins < 1) return 'just now';
    if (mins < 60) return `${mins}m ago`;
    const hrs = Math.floor(mins / 60);
    if (hrs < 24) return `${hrs}h ago`;
    const days = Math.floor(hrs / 24);
    if (days < 30) return `${days}d ago`;
    return new Date(ms).toLocaleDateString();
  }
}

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
import { ActivatedRoute, Router, RouterModule } from '@angular/router';
import { MatIconModule } from '@angular/material/icon';
import { MatButtonModule } from '@angular/material/button';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { Subscription } from 'rxjs';
import { debounceTime } from 'rxjs/operators';
import {
  CodingToolsService,
  DraftCard,
  DraftDetail,
  ReviewComment,
  ReviewStatus
} from '../../services/coding-tools.service';
import { CodingLiveRefreshService } from '../../services/coding-live-refresh.service';
import {
  DiffViewMode,
  NewInlineCommentEvent,
  PrDiffViewerComponent,
  UpdateInlineCommentEvent
} from '../pr-diff-viewer/pr-diff-viewer.component';
import { DiffIndexEntry } from '@shared/services/diff-index.service';
import { TranscriptContextPaneComponent } from '@shared/components/transcript-context-pane/transcript-context-pane.component';

@Component({
  standalone: true,
  selector: 'app-drafts-browser',
  imports: [
    CommonModule,
    FormsModule,
    RouterModule,
    MatIconModule,
    MatButtonModule,
    MatTooltipModule,
    MatProgressSpinnerModule,
    PrDiffViewerComponent,
    TranscriptContextPaneComponent
  ],
  templateUrl: './drafts-browser.component.html',
  styleUrls: ['./drafts-browser.component.css']
})
export class DraftsBrowserComponent implements OnInit, OnDestroy {
  drafts: DraftCard[] = [];
  selectedDraftId: string | null = null;
  selectedProjectForDetail: string | undefined;
  detail: DraftDetail | null = null;

  loadingList = false;
  loadingMore = false;
  hasMore = false;
  loadingDetail = false;
  actionBusy = false;
  actionNotice = '';
  actionError = '';
  private readonly liveSubs = new Subscription();
  private listSub?: Subscription;
  readonly pageSize = 100;

  // List filters
  statusFilter = '';
  sessionFilter = '';
  query = '';
  sortBy = 'updated';
  sortDir: 'asc' | 'desc' = 'desc';

  // Detail viewer state
  viewMode: DiffViewMode = 'unified';
  showTranscriptContext = true;
  selectedCommitId = '';
  selectedFilePath: string | null = null;
  reviewMenuOpen = false;
  reviewSummaryDraft = '';

  readonly sortOptions = [
    { value: 'updated', label: 'Last updated' },
    { value: 'conversation', label: 'Conversation / Session' },
    { value: 'total_changes', label: 'Lines changed' },
    { value: 'file_count', label: 'Files changed' },
    { value: 'revisions', label: 'Revision count' },
    { value: 'title', label: 'Title' },
    { value: 'status', label: 'Status' }
  ];

  constructor(
    private readonly route: ActivatedRoute,
    private readonly router: Router,
    private readonly codingTools: CodingToolsService,
    private readonly liveRefresh: CodingLiveRefreshService
  ) {}

  ngOnInit(): void {
    this.liveSubs.add(this.route.paramMap.subscribe(params => {
      const id = params.get('draftId');
      this.selectedDraftId = id;
      this.selectedProjectForDetail = this.route.snapshot.queryParamMap.get('projectDirectory') || undefined;
      if (id) {
        this.loadDetail(id);
      } else {
        this.detail = null;
        this.loadDrafts();
      }
    }));

    this.liveSubs.add(this.liveRefresh.updates$.pipe(debounceTime(1500)).subscribe(() => {
      if (!this.liveRefresh.autoRefresh) return;
      if (this.selectedDraftId) {
        this.loadDetail(this.selectedDraftId, this.selectedCommitId || undefined, true);
      } else {
        this.loadDrafts(true);
      }
    }));

    this.liveSubs.add(this.liveRefresh.manualRefresh$.subscribe(() => {
      if (this.selectedDraftId) {
        this.loadDetail(this.selectedDraftId, this.selectedCommitId || undefined, true);
      } else {
        this.loadDrafts(true);
      }
    }));
  }

  ngOnDestroy(): void {
    this.listSub?.unsubscribe();
    this.liveSubs.unsubscribe();
  }

  loadDrafts(silent = false): void {
    this.listSub?.unsubscribe();
    if (!silent) {
      this.loadingList = true;
    }
    const fetchLimit = silent && this.drafts.length > this.pageSize ? this.drafts.length : this.pageSize;
    this.listSub = this.codingTools.listDrafts({
      status: this.statusFilter || undefined,
      sessionId: this.sessionFilter.trim() || undefined,
      query: this.query.trim() || undefined,
      sortBy: this.sortBy,
      sortDir: this.sortDir,
      limit: fetchLimit,
      offset: 0
    }).subscribe({
      next: items => {
        this.drafts = items || [];
        this.hasMore = this.drafts.length >= fetchLimit;
        this.loadingList = false;
      },
      error: () => {
        if (!silent) {
          this.drafts = [];
          this.hasMore = false;
        }
        this.loadingList = false;
      }
    });
  }

  loadMoreDrafts(): void {
    if (this.loadingList || this.loadingMore || !this.hasMore) return;
    this.loadingMore = true;
    this.codingTools.listDrafts({
      status: this.statusFilter || undefined,
      sessionId: this.sessionFilter.trim() || undefined,
      query: this.query.trim() || undefined,
      sortBy: this.sortBy,
      sortDir: this.sortDir,
      limit: this.pageSize,
      offset: this.drafts.length
    }).subscribe({
      next: items => {
        const added = items || [];
        const existingIds = new Set(this.drafts.map(d => d.draftId));
        this.drafts = [...this.drafts, ...added.filter(d => !existingIds.has(d.draftId))];
        this.hasMore = added.length >= this.pageSize;
        this.loadingMore = false;
      },
      error: () => {
        this.loadingMore = false;
      }
    });
  }

  trackByDraft(_idx: number, d: DraftCard): string {
    return d.draftId;
  }

  trackByFilePath(_idx: number, f: { path: string }): string {
    return f.path;
  }

  loadDetail(draftId: string, commitId?: string, silent = false): void {
    if (!silent) {
      this.loadingDetail = true;
    }
    this.actionError = '';
    this.codingTools.getDraft(draftId, this.selectedProjectForDetail, commitId, { includeFullFiles: false }).subscribe({
      next: data => {
        this.detail = data;
        this.selectedCommitId = data.headCommit;
        if (!silent || !this.reviewSummaryDraft) {
          this.reviewSummaryDraft = data.review?.summary || '';
        }
        this.loadingDetail = false;
      },
      error: err => {
        if (!silent) {
          this.actionError = err?.error?.error || 'Could not load draft.';
        }
        this.loadingDetail = false;
      }
    });
  }

  openDraft(d: DraftCard): void {
    this.router.navigate(['/drafts', d.draftId], {
      queryParams: { projectDirectory: d.projectDirectory }
    });
  }

  selectRevision(commitId: string): void {
    if (!this.detail) return;
    this.selectedCommitId = commitId;
    this.loadDetail(this.detail.draftId, commitId);
  }

  toggleSortDir(): void {
    this.sortDir = this.sortDir === 'desc' ? 'asc' : 'desc';
    this.loadDrafts();
  }

  setStatusFilter(status: string): void {
    this.statusFilter = status;
    this.loadDrafts();
  }

  shortSession(id?: string | null): string {
    if (!id) return '';
    return id.length > 12 ? id.slice(0, 12) + '…' : id;
  }

  applyDraft(): void {
    if (!this.detail || this.actionBusy) return;
    this.actionBusy = true;
    this.actionNotice = '';
    this.actionError = '';
    this.codingTools.applyDraft(this.detail.draftId, this.detail.projectDirectory, this.selectedCommitId).subscribe({
      next: res => {
        this.actionBusy = false;
        this.actionNotice = `Applied revision r${res['revision']} (applyId: ${res['applyId']}).`;
        this.loadDetail(this.detail!.draftId);
      },
      error: err => {
        this.actionBusy = false;
        this.actionError = err?.error?.error || err?.message || 'Apply failed.';
      }
    });
  }

  rebaseDraft(): void {
    if (!this.detail || this.actionBusy) return;
    this.actionBusy = true;
    this.actionNotice = '';
    this.actionError = '';
    this.codingTools.rebaseDraft(this.detail.draftId, this.detail.projectDirectory, 'Rebased from Coding Tools UI').subscribe({
      next: res => {
        this.actionBusy = false;
        if (res['hasConflicts']) {
          const paths = Object.keys(res['conflicts'] || {}).join(', ');
          this.actionError = `Rebase conflicts in: ${paths}`;
        } else {
          this.actionNotice = `Rebased cleanly to r${res['revision']}.`;
        }
        this.loadDetail(this.detail!.draftId);
      },
      error: err => {
        this.actionBusy = false;
        this.actionError = err?.error?.error || err?.message || 'Rebase failed.';
      }
    });
  }

  revertApply(applyId: string): void {
    if (!this.detail || this.actionBusy) return;
    this.actionBusy = true;
    this.actionNotice = '';
    this.actionError = '';
    this.codingTools.revertDraftApply(this.detail.draftId, applyId, this.detail.projectDirectory, 'Reverted from Coding Tools UI').subscribe({
      next: () => {
        this.actionBusy = false;
        this.actionNotice = `Reverted apply ${applyId}.`;
        this.loadDetail(this.detail!.draftId);
      },
      error: err => {
        this.actionBusy = false;
        this.actionError = err?.error?.error || err?.message || 'Revert failed.';
      }
    });
  }

  discardDraft(): void {
    if (!this.detail || this.actionBusy) return;
    this.actionBusy = true;
    this.actionNotice = '';
    this.actionError = '';
    this.codingTools.discardDraft(this.detail.draftId, this.detail.projectDirectory, 'Discarded from Coding Tools UI').subscribe({
      next: () => {
        this.actionBusy = false;
        this.actionNotice = `Draft ${this.detail!.draftId} marked discarded.`;
        this.loadDetail(this.detail!.draftId);
      },
      error: err => {
        this.actionBusy = false;
        this.actionError = err?.error?.error || err?.message || 'Discard failed.';
      }
    });
  }

  isFileViewed(path: string): boolean {
    return !!this.detail?.review?.viewedFiles?.[path];
  }

  commentsForFile(path: string): ReviewComment[] {
    return (this.detail?.review?.comments || []).filter(c => c.filePath === path);
  }

  /** The draft's project: its review is stored in <project>/.kompile/code-reviews next to drafts.git. */
  private get reviewProject(): string | undefined {
    return this.detail?.review?.projectDirectory || this.detail?.projectDirectory || undefined;
  }

  onFileViewed(path: string, viewed: boolean): void {
    const project = this.reviewProject;
    if (!this.detail || !project) return;
    this.codingTools.setFileViewed('draft', this.detail.draftId, path, viewed, project).subscribe({
      next: updated => { if (this.detail) this.detail.review = updated; }
    });
  }

  onAddInlineComment(ev: NewInlineCommentEvent): void {
    const project = this.reviewProject;
    if (!this.detail || !project) return;
    this.codingTools.addComment('draft', this.detail.draftId, {
      ...ev,
      projectDirectory: project
    }).subscribe({
      next: updated => { if (this.detail) this.detail.review = updated; }
    });
  }

  onUpdateComment(ev: UpdateInlineCommentEvent): void {
    const project = this.reviewProject;
    if (!this.detail || !project) return;
    this.codingTools.updateComment('draft', this.detail.draftId, ev.commentId, {
      resolved: ev.resolved,
      replyBody: ev.replyBody
    }, project).subscribe({
      next: updated => { if (this.detail) this.detail.review = updated; }
    });
  }

  onDeleteComment(commentId: string): void {
    const project = this.reviewProject;
    if (!this.detail || !project) return;
    this.codingTools.deleteComment('draft', this.detail.draftId, commentId, project).subscribe({
      next: updated => { if (this.detail) this.detail.review = updated; }
    });
  }

  submitReview(status: ReviewStatus): void {
    const project = this.reviewProject;
    if (!this.detail || !project) return;
    this.codingTools.submitDecision('draft', this.detail.draftId, status, this.reviewSummaryDraft, project).subscribe({
      next: updated => {
        if (this.detail) this.detail.review = updated;
        this.reviewMenuOpen = false;
      }
    });
  }

  get visibleFiles() {
    if (!this.detail) return [];
    if (this.selectedFilePath) {
      return this.detail.files.filter(f => f.path === this.selectedFilePath);
    }
    return this.detail.files;
  }

  get activeDraftTranscriptEntry(): DiffIndexEntry | null {
    const entries = this.detail?.diffIndexEntries || [];
    if (!entries.length) return null;
    const targetPath = this.selectedFilePath?.replace(/\\/g, '/') || null;
    const matchesPath = (e: DiffIndexEntry) => {
      if (!targetPath) return true;
      const ep = (e.filePath || '').replace(/\\/g, '/');
      return ep === targetPath || ep.endsWith('/' + targetPath) || targetPath.endsWith('/' + ep);
    };
    const pathMatches = entries.filter(matchesPath);
    const pool = pathMatches.length ? pathMatches : entries;
    if (this.selectedCommitId) {
      const commitHit = pool.find(e => e.commitId === this.selectedCommitId);
      if (commitHit) return commitHit;
    }
    return pool[0] || null;
  }

  get activeDraftTranscriptFilePath(): string | null {
    return this.selectedFilePath || this.detail?.files?.[0]?.path || null;
  }

  onSelectFileFromTranscript(fp: string): void {
    if (!this.detail?.files?.length) return;
    const norm = fp.replace(/\\/g, '/');
    const hit = this.detail.files.find(f => {
      const rel = f.path.replace(/\\/g, '/');
      const abs = (f.absolutePath || '').replace(/\\/g, '/');
      return rel === norm || abs === norm || norm.endsWith('/' + rel) || rel.endsWith('/' + norm);
    });
    if (hit) {
      this.selectedFilePath = hit.path;
    }
  }

  formatTime(ts?: string | null): string {
    if (!ts) return '';
    try {
      const d = new Date(ts);
      return isNaN(d.getTime()) ? ts : d.toLocaleString();
    } catch {
      return ts;
    }
  }
}

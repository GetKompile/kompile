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
import {
  CodeReview,
  CodingToolsService,
  ConversationFileDiff,
  ConversationFileGroup,
  ConversationReviewDetail,
  ImpactReportResponse,
  ReviewComment,
  ReviewStatus,
  TranscriptTurnView
} from '../../services/coding-tools.service';
import { CodingLiveRefreshService } from '../../services/coding-live-refresh.service';
import {
  DiffViewMode,
  NewInlineCommentEvent,
  PrDiffViewerComponent,
  UpdateInlineCommentEvent
} from '../pr-diff-viewer/pr-diff-viewer.component';
import { FileContextPanelComponent } from '../file-context-panel/file-context-panel.component';
import { DiffIndexEntry, DiffIndexService } from '@shared/services/diff-index.service';
import { siblingUrlForBrowser } from '@shared/services/service-endpoint-routing';
import { TranscriptContextPaneComponent } from '@shared/components/transcript-context-pane/transcript-context-pane.component';

@Component({
  standalone: true,
  selector: 'app-pr-detail',
  imports: [
    CommonModule,
    FormsModule,
    RouterModule,
    MatIconModule,
    MatButtonModule,
    MatTooltipModule,
    MatProgressSpinnerModule,
    PrDiffViewerComponent,
    FileContextPanelComponent,
    TranscriptContextPaneComponent
  ],
  templateUrl: './pr-detail.component.html',
  styleUrls: ['./pr-detail.component.css']
})
export class PrDetailComponent implements OnInit, OnDestroy {
  sessionId = '';
  detail: ConversationReviewDetail | null = null;
  loading = true;
  error = '';
  /** Why the last review action failed or cannot run (no project to store the review in). */
  reviewError = '';
  hasPendingLiveUpdates = false;
  private readonly liveSubs = new Subscription();

  activeTab: 'juxtapose' | 'files' | 'conversation' | 'drafts' | 'checks' = 'juxtapose';
  juxtaposeRightTab: 'conversation' | 'context' = 'conversation';
  juxtaposeTurnScope: 'around' | 'related' | 'all' = 'around';
  viewMode: DiffViewMode = 'unified';
  fileFilter = '';
  selectedFilePath: string | null = null;
  contextDrawerFilePath: string | null = null;
  transcriptDrawerFilePath: string | null = null;

  // Per-file selected edit step (-1 = combined/all edits for that file)
  selectedStepIndex: Record<string, number> = {};

  // Lazy per-file diff hydration so multi-thousand-diff sessions open in milliseconds
  hydratedFileDiffs: Record<string, ConversationFileDiff> = {};
  loadingFileDiff: Record<string, boolean> = {};
  fileDiffError: Record<string, string> = {};
  // Lazy per-edit-step hydration when user inspects an individual edit chip
  hydratedEntryDiffs: Record<string, DiffIndexEntry> = {};
  loadingEntryDiff: Record<string, boolean> = {};
  // DOM windowing caps so multi-thousand-file/edit sessions stay instant in Chrome
  sidebarFileLimit = 100;
  diffStreamFileLimit = 25;
  timelineEntryLimit = 100;
  expandedStepChips: Record<string, boolean> = {};
  private static readonly MAX_AUTO_HYDRATE_ALL_FILES = 6;
  private static readonly MAX_INITIAL_STEP_CHIPS = 25;
  private static readonly EMPTY_COMMENTS: ReviewComment[] = [];
  private readonly fileBadgesCache = new Map<string, string[]>();
  private readonly formattedTimeCache = new Map<string, string>();
  private commentsByFileCache = new Map<string, ReviewComment[]>();
  private lastCommentsRef: ReviewComment[] | null = null;
  private allEntriesList: DiffIndexEntry[] = [];
  private entryById = new Map<string, DiffIndexEntry>();
  private cachedFilteredFiles: ConversationFileGroup[] = [];
  private lastFilterDetailRef: ConversationReviewDetail | null = null;
  private lastFilterQuery = '';

  // Review decision drawer
  reviewMenuOpen = false;
  reviewSummaryDraft = '';
  submittingReview = false;

  // General conversation comment
  generalCommentDraft = '';

  // Blast-radius impact drawer
  impactLoading = false;
  impactReport: ImpactReportResponse | null = null;

  constructor(
    private readonly route: ActivatedRoute,
    private readonly router: Router,
    private readonly codingTools: CodingToolsService,
    private readonly diffIndexService: DiffIndexService,
    private readonly liveRefresh: CodingLiveRefreshService
  ) {}

  ngOnInit(): void {
    this.liveSubs.add(this.route.paramMap.subscribe(params => {
      const id = params.get('sessionId') || '';
      if (id) {
        this.sessionId = id;
        this.selectedFilePath = null;
        this.hasPendingLiveUpdates = false;
        this.hydratedFileDiffs = {};
        this.loadingFileDiff = {};
        this.fileDiffError = {};
        this.hydratedEntryDiffs = {};
        this.loadingEntryDiff = {};
        this.expandedStepChips = {};
        this.sidebarFileLimit = 100;
        this.diffStreamFileLimit = 25;
        this.timelineEntryLimit = 100;
        this.fileBadgesCache.clear();
        this.loadDetail();
      }
    }));

    this.liveSubs.add(this.liveRefresh.updates$.subscribe(ev => {
      if (!this.sessionId) return;
      const affectsThis = !ev.changedSessionIds?.length || ev.changedSessionIds.includes(this.sessionId);
      if (!affectsThis) return;
      if (this.liveRefresh.autoRefresh) {
        this.loadDetail(true);
      } else {
        this.hasPendingLiveUpdates = true;
      }
    }));

    this.liveSubs.add(this.liveRefresh.manualRefresh$.subscribe(() => {
      if (this.sessionId) {
        this.loadDetail(true);
      }
    }));
  }

  ngOnDestroy(): void {
    this.liveSubs.unsubscribe();
  }

  loadDetail(silent = false): void {
    if (!silent) {
      this.loading = true;
    }
    this.error = '';
    this.codingTools.getConversation(this.sessionId, { includeContent: false, compact: true }).subscribe({
      next: data => {
        this.detail = data;
        this.rebuildEntryIndex(data);
        this.hasPendingLiveUpdates = false;
        this.rebuildCommentsByFileCache();
        if (!silent || !this.reviewSummaryDraft) {
          this.reviewSummaryDraft = data.review?.summary || '';
        }
        if (!this.selectedFilePath && data.files.length > 0) {
          this.selectedFilePath = data.files[0].filePath;
        }
        if (this.selectedFilePath) {
          this.ensureFileHydrated(this.selectedFilePath, silent);
        } else if (this.activeTab === 'files') {
          this.hydrateInitialVisibleFiles();
        }
        this.loading = false;
      },
      error: err => {
        if (!silent) {
          this.error = err?.error?.error || err?.message || 'Conversation not found.';
        }
        this.loading = false;
      }
    });
  }

  setActiveTab(tab: 'juxtapose' | 'files' | 'conversation' | 'drafts' | 'checks'): void {
    this.activeTab = tab;
    if (tab === 'juxtapose') {
      const f = this.activeJuxtaposeFile;
      if (f) this.ensureFileHydrated(f.filePath);
    } else if (tab === 'files') {
      if (this.selectedFilePath) {
        this.ensureFileHydrated(this.selectedFilePath);
      } else {
        this.hydrateInitialVisibleFiles();
      }
    }
  }

  showAllFiles(): void {
    this.selectedFilePath = null;
    this.hydrateInitialVisibleFiles();
  }

  private hydrateInitialVisibleFiles(): void {
    const files = this.visibleFiles;
    const cap = Math.min(files.length, PrDetailComponent.MAX_AUTO_HYDRATE_ALL_FILES);
    for (let i = 0; i < cap; i++) {
      this.ensureFileHydrated(files[i].filePath);
    }
  }

  isFileHydrated(file: ConversationFileGroup): boolean {
    if (this.hydratedFileDiffs[file.filePath]) return true;
    if (file.combinedUnifiedDiff && file.combinedUnifiedDiff.length > 0) return true;
    return !!(file.entries?.length && file.entries.some(e => e.unifiedDiff || e.oldString || e.newString));
  }

  ensureFileHydrated(filePath: string, force = false): void {
    if (!this.sessionId || !filePath) return;
    if (!force && (this.hydratedFileDiffs[filePath] || this.loadingFileDiff[filePath])) {
      return;
    }
    const group = this.detail?.files?.find(f => f.filePath === filePath);
    if (!force && group && this.isFileHydrated(group)) {
      return;
    }
    this.loadingFileDiff[filePath] = true;
    delete this.fileDiffError[filePath];
    const reqSession = this.sessionId;
    this.codingTools.getConversationFileDiff(reqSession, filePath, { includeEntryDiffs: false }).subscribe({
      next: diff => {
        if (this.sessionId !== reqSession) return;
        this.hydratedFileDiffs[filePath] = diff;
        this.loadingFileDiff[filePath] = false;
      },
      error: err => {
        if (this.sessionId !== reqSession) return;
        this.fileDiffError[filePath] = err?.error?.message || err?.message || 'Failed to load diff content';
        this.loadingFileDiff[filePath] = false;
      }
    });
  }

  private rebuildEntryIndex(data: ConversationReviewDetail): void {
    const byId = new Map<string, DiffIndexEntry>();
    let flat: DiffIndexEntry[];
    if (data.entries && data.entries.length > 0) {
      flat = data.entries;
    } else {
      flat = [];
      for (const fg of data.files || []) {
        for (const e of fg.entries || []) {
          const entry = e.filePath ? e : { ...e, filePath: fg.filePath };
          flat.push(entry);
        }
      }
      flat.sort((a, b) => (a.timestamp || '').localeCompare(b.timestamp || ''));
    }
    for (const e of flat) {
      if (e.id) byId.set(e.id, e);
    }
    this.allEntriesList = flat;
    this.entryById = byId;
  }

  get allEntries(): DiffIndexEntry[] {
    return this.allEntriesList;
  }

  get displayedTimelineEntries(): DiffIndexEntry[] {
    return this.allEntriesList.length > this.timelineEntryLimit
      ? this.allEntriesList.slice(0, this.timelineEntryLimit)
      : this.allEntriesList;
  }

  showMoreTimelineEntries(): void {
    this.timelineEntryLimit += 100;
  }

  trackByFilePath(_idx: number, f: ConversationFileGroup): string {
    return f.filePath;
  }

  trackByEntryId(idx: number, e: DiffIndexEntry): string {
    return e.id || String(idx);
  }

  get filteredFiles(): ConversationFileGroup[] {
    if (!this.detail) return [];
    const q = this.fileFilter.trim().toLowerCase();
    if (this.detail === this.lastFilterDetailRef && q === this.lastFilterQuery) {
      return this.cachedFilteredFiles;
    }
    this.lastFilterDetailRef = this.detail;
    this.lastFilterQuery = q;
    this.cachedFilteredFiles = !q
      ? this.detail.files
      : this.detail.files.filter(f =>
          f.displayPath.toLowerCase().includes(q) || f.filePath.toLowerCase().includes(q)
        );
    return this.cachedFilteredFiles;
  }

  get displayedSidebarFiles(): ConversationFileGroup[] {
    const list = this.filteredFiles;
    return list.length > this.sidebarFileLimit ? list.slice(0, this.sidebarFileLimit) : list;
  }

  showMoreSidebarFiles(): void {
    this.sidebarFileLimit += 150;
  }

  get visibleFiles(): ConversationFileGroup[] {
    const list = this.filteredFiles;
    if (this.selectedFilePath) {
      const hit = list.filter(f => f.filePath === this.selectedFilePath);
      if (hit.length) return hit;
    }
    return list;
  }

  get displayedVisibleFiles(): ConversationFileGroup[] {
    const list = this.visibleFiles;
    return list.length > this.diffStreamFileLimit ? list.slice(0, this.diffStreamFileLimit) : list;
  }

  showMoreVisibleFiles(): void {
    this.diffStreamFileLimit += 25;
  }

  visibleStepEntries(file: ConversationFileGroup): DiffIndexEntry[] {
    if (this.expandedStepChips[file.filePath] || file.entries.length <= PrDetailComponent.MAX_INITIAL_STEP_CHIPS) {
      return file.entries;
    }
    return file.entries.slice(0, PrDetailComponent.MAX_INITIAL_STEP_CHIPS);
  }

  expandStepChips(filePath: string): void {
    this.expandedStepChips[filePath] = true;
  }

  get activeJuxtaposeFile(): ConversationFileGroup | null {
    const list = this.filteredFiles;
    if (!list.length) return null;
    if (this.selectedFilePath) {
      const hit = list.find(f => f.filePath === this.selectedFilePath);
      if (hit) return hit;
    }
    return list[0];
  }

  get juxtaposedTurns(): TranscriptTurnView[] {
    if (!this.detail) return [];
    const all = this.detail.turns || [];
    if (this.juxtaposeTurnScope === 'all') {
      return all;
    }
    const file = this.activeJuxtaposeFile;
    if (!file) return all;
    const related = new Set(file.relatedTurnIndices || []);
    if (related.size === 0) {
      return all;
    }
    return all.filter(t => related.has(t.index));
  }

  relatedTurnCountFor(file: ConversationFileGroup): number {
    return file.relatedTurnIndices?.length || 0;
  }

  isTurnRelatedToActiveFile(turn: TranscriptTurnView): boolean {
    const file = this.activeJuxtaposeFile;
    if (!file) return false;
    return (file.relatedTurnIndices || []).includes(turn.index);
  }

  entriesForTurn(turn: TranscriptTurnView, filterFilePath?: string | null): DiffIndexEntry[] {
    if (!this.detail || !turn.relatedEntryIds?.length) return [];
    const out: DiffIndexEntry[] = [];
    for (const id of turn.relatedEntryIds) {
      const e = this.entryById.get(id);
      if (e && (!filterFilePath || e.filePath === filterFilePath)) {
        out.push(e);
      }
    }
    return out;
  }

  displayPathFor(filePath: string): string {
    const hit = this.detail?.files.find(f => f.filePath === filePath);
    if (hit) return hit.displayPath;
    const parts = filePath.replace(/\\/g, '/').split('/');
    return parts.length > 2 ? parts.slice(-2).join('/') : filePath;
  }

  selectJuxtaposeFile(filePath: string): void {
    this.selectedFilePath = filePath;
    this.activeTab = 'juxtapose';
    this.ensureFileHydrated(filePath);
  }

  openFileContextFor(filePath: string): void {
    if (this.activeTab === 'juxtapose') {
      this.selectedFilePath = filePath;
      this.juxtaposeRightTab = 'context';
    } else {
      this.contextDrawerFilePath = this.contextDrawerFilePath === filePath ? null : filePath;
    }
  }

  openFullFileContext(filePath: string): void {
    this.router.navigate(['/context'], {
      queryParams: {
        file: filePath,
        project: this.detail?.summary?.projects?.[0] || null
      }
    });
  }

  get generalComments(): ReviewComment[] {
    return (this.detail?.review?.comments || []).filter(c => !c.filePath);
  }

  get viewedCount(): number {
    if (!this.detail) return 0;
    return this.detail.files.filter(f => this.isFileViewed(f.filePath)).length;
  }

  isFileViewed(filePath: string): boolean {
    return !!this.detail?.review?.viewedFiles?.[filePath];
  }

  selectFile(filePath: string | null): void {
    this.selectedFilePath = this.selectedFilePath === filePath ? null : filePath;
    if (this.selectedFilePath) {
      this.ensureFileHydrated(this.selectedFilePath);
    } else {
      this.hydrateInitialVisibleFiles();
    }
  }

  stepIndexFor(filePath: string): number {
    return this.selectedStepIndex[filePath] ?? -1;
  }

  setStepIndex(filePath: string, idx: number): void {
    this.selectedStepIndex[filePath] = idx;
    this.ensureFileHydrated(filePath);
    if (idx >= 0) {
      const group = this.detail?.files?.find(f => f.filePath === filePath);
      const list = group ? this.effectiveEntriesFor(group) : [];
      const entry = idx < list.length ? list[idx] : null;
      if (entry?.id && !entry.unifiedDiff && !entry.oldString && !entry.newString
          && !this.hydratedEntryDiffs[entry.id] && !this.loadingEntryDiff[entry.id]) {
        const entryId = entry.id;
        const reqSession = this.sessionId;
        this.loadingEntryDiff[entryId] = true;
        this.diffIndexService.getEntry(entryId, { diffOnly: true }).subscribe({
          next: full => {
            if (this.sessionId !== reqSession) return;
            this.hydratedEntryDiffs[entryId] = full;
            this.loadingEntryDiff[entryId] = false;
          },
          error: () => {
            if (this.sessionId !== reqSession) return;
            this.loadingEntryDiff[entryId] = false;
          }
        });
      }
    }
  }

  private effectiveEntriesFor(file: ConversationFileGroup): DiffIndexEntry[] {
    return this.hydratedFileDiffs[file.filePath]?.entries || file.entries;
  }

  activeEntryFor(file: ConversationFileGroup): DiffIndexEntry | null {
    const idx = this.stepIndexFor(file.filePath);
    const list = this.effectiveEntriesFor(file);
    if (idx >= 0 && idx < list.length) {
      const entry = list[idx];
      return (entry.id && this.hydratedEntryDiffs[entry.id]) || entry;
    }
    return null;
  }

  isActiveStepLoading(file: ConversationFileGroup): boolean {
    const active = this.activeEntryFor(file);
    return !!(active?.id && this.loadingEntryDiff[active.id]);
  }

  /** Entry used to anchor the side-by-side surrounding transcript pane for a file or edit step. */
  anchorEntryFor(file: ConversationFileGroup | null): DiffIndexEntry | null {
    if (!file || !file.entries?.length) return null;
    return this.activeEntryFor(file) ?? file.entries[file.entries.length - 1];
  }

  toggleFileTranscriptDrawer(filePath: string): void {
    this.transcriptDrawerFilePath = this.transcriptDrawerFilePath === filePath ? null : filePath;
  }

  onSelectFileFromTranscript(fp: string): void {
    if (!this.detail?.files?.length) return;
    const norm = fp.replace(/\\/g, '/');
    const hit = this.detail.files.find(f => {
      const fNorm = f.filePath.replace(/\\/g, '/');
      return fNorm === norm || fNorm.endsWith('/' + norm) || norm.endsWith('/' + fNorm);
    });
    if (hit) {
      this.selectedFilePath = hit.filePath;
      this.ensureFileHydrated(hit.filePath);
    }
  }

  diffTextFor(file: ConversationFileGroup): string | null {
    const active = this.activeEntryFor(file);
    if (active) return active.unifiedDiff;
    const hydrated = this.hydratedFileDiffs[file.filePath];
    if (hydrated) {
      return hydrated.combinedUnifiedDiff || hydrated.entries[hydrated.entries.length - 1]?.unifiedDiff || null;
    }
    return file.combinedUnifiedDiff || file.entries[file.entries.length - 1]?.unifiedDiff || null;
  }

  oldStringFor(file: ConversationFileGroup): string | null {
    const active = this.activeEntryFor(file);
    const list = this.effectiveEntriesFor(file);
    return active ? active.oldString : (list.length === 1 ? list[0].oldString : null);
  }

  newStringFor(file: ConversationFileGroup): string | null {
    const active = this.activeEntryFor(file);
    const list = this.effectiveEntriesFor(file);
    return active ? active.newString : (list.length === 1 ? list[0].newString : null);
  }

  fileBadges(file: ConversationFileGroup): string[] {
    const key = `${file.filePath}:${file.editCount}:${file.models[0] || ''}:${file.draftIds[0] || ''}`;
    let cached = this.fileBadgesCache.get(key);
    if (!cached) {
      cached = [];
      if (file.editCount > 1) cached.push(`${file.editCount} edits`);
      for (const m of file.models.slice(0, 1)) cached.push(m);
      for (const d of file.draftIds.slice(0, 1)) cached.push(`draft:${d.slice(0, 8)}`);
      this.fileBadgesCache.set(key, cached);
    }
    return cached;
  }

  private rebuildCommentsByFileCache(): void {
    const comments = this.detail?.review?.comments || PrDetailComponent.EMPTY_COMMENTS;
    this.lastCommentsRef = comments;
    const map = new Map<string, ReviewComment[]>();
    for (const c of comments) {
      if (!c.filePath) continue;
      let list = map.get(c.filePath);
      if (!list) {
        list = [];
        map.set(c.filePath, list);
      }
      list.push(c);
    }
    this.commentsByFileCache = map;
  }

  commentsForFile(filePath: string): ReviewComment[] {
    const current = this.detail?.review?.comments || PrDetailComponent.EMPTY_COMMENTS;
    if (current !== this.lastCommentsRef) {
      this.rebuildCommentsByFileCache();
    }
    return this.commentsByFileCache.get(filePath) || PrDetailComponent.EMPTY_COMMENTS;
  }

  /**
   * The project this conversation's review is stored in (<project>/.kompile/code-reviews): the one
   * the server found it in, else the first project the conversation touched.
   */
  get reviewProject(): string | undefined {
    return this.detail?.review?.projectDirectory || this.detail?.summary?.projects?.[0] || undefined;
  }

  readonly noReviewProjectHint =
    'This conversation edited no project directory, so it has nowhere to keep a review (<project>/.kompile/code-reviews).';

  /** The review project, or undefined after showing why reviewing is unavailable. */
  private requireReviewProject(): string | undefined {
    const project = this.reviewProject;
    this.reviewError = project ? '' : this.noReviewProjectHint;
    return project;
  }

  private applyReview(updated: CodeReview): void {
    this.reviewError = '';
    if (this.detail) this.detail.review = updated;
  }

  private reviewFailed(err: any): void {
    this.reviewError = err?.error?.error || err?.message || 'The review could not be saved.';
  }

  onFileViewed(filePath: string, viewed: boolean): void {
    if (!this.detail) return;
    const projectDir = this.requireReviewProject();
    if (!projectDir) return;
    this.codingTools.setFileViewed('session', this.sessionId, filePath, viewed, projectDir).subscribe({
      next: updated => this.applyReview(updated),
      error: err => this.reviewFailed(err)
    });
  }

  onAddInlineComment(ev: NewInlineCommentEvent): void {
    if (!this.detail) return;
    const projectDir = this.requireReviewProject();
    if (!projectDir) return;
    this.codingTools.addComment('session', this.sessionId, {
      ...ev,
      projectDirectory: projectDir
    }).subscribe({
      next: updated => this.applyReview(updated),
      error: err => this.reviewFailed(err)
    });
  }

  formatDuration(ms?: number | null): string {
    if (!ms || ms <= 0) return '<1ms';
    if (ms < 1000) return `${ms}ms`;
    const secs = ms / 1000;
    if (secs < 60) return `${secs.toFixed(1)}s`;
    return `${Math.floor(secs / 60)}m ${Math.round(secs % 60)}s`;
  }

  get totalChecksCount(): number {
    return (this.detail?.summary?.buildCount ?? this.detail?.builds?.length ?? 0)
      + (this.detail?.summary?.milestoneCount ?? this.detail?.testMilestones?.length ?? 0)
      + (this.detail?.summary?.scriptRunCount ?? this.detail?.scriptRuns?.length ?? 0);
  }

  onAddGeneralComment(): void {
    const body = this.generalCommentDraft.trim();
    if (!body || !this.detail) return;
    const projectDir = this.requireReviewProject();
    if (!projectDir) return;
    this.codingTools.addComment('session', this.sessionId, {
      body,
      side: 'general',
      projectDirectory: projectDir
    }).subscribe({
      next: updated => {
        this.applyReview(updated);
        this.generalCommentDraft = '';
      },
      error: err => this.reviewFailed(err)
    });
  }

  onUpdateComment(ev: UpdateInlineCommentEvent): void {
    const projectDir = this.requireReviewProject();
    if (!projectDir) return;
    this.codingTools.updateComment('session', this.sessionId, ev.commentId, {
      resolved: ev.resolved,
      replyBody: ev.replyBody
    }, projectDir).subscribe({
      next: updated => this.applyReview(updated),
      error: err => this.reviewFailed(err)
    });
  }

  onDeleteComment(commentId: string): void {
    const projectDir = this.requireReviewProject();
    if (!projectDir) return;
    this.codingTools.deleteComment('session', this.sessionId, commentId, projectDir).subscribe({
      next: updated => this.applyReview(updated),
      error: err => this.reviewFailed(err)
    });
  }

  submitReview(status: ReviewStatus): void {
    if (!this.detail) return;
    const projectDir = this.requireReviewProject();
    if (!projectDir) return;
    this.submittingReview = true;
    this.codingTools.submitDecision('session', this.sessionId, status, this.reviewSummaryDraft, projectDir).subscribe({
      next: updated => {
        this.applyReview(updated);
        if (this.detail) {
          this.detail.summary = { ...this.detail.summary, reviewStatus: updated.status };
        }
        this.submittingReview = false;
        this.reviewMenuOpen = false;
      },
      error: err => {
        this.reviewFailed(err);
        this.submittingReview = false;
      }
    });
  }

  runImpact(paths?: string[]): void {
    if (!this.detail) return;
    const targetPaths = paths && paths.length ? paths : this.detail.files.map(f => f.filePath);
    if (!targetPaths.length) return;
    this.impactLoading = true;
    this.codingTools.getImpact(targetPaths, this.detail.summary.projects[0]).subscribe({
      next: report => {
        this.impactReport = report;
        this.impactLoading = false;
      },
      error: () => {
        this.impactLoading = false;
      }
    });
  }

  copySessionId(): void {
    if (navigator?.clipboard && this.sessionId) {
      navigator.clipboard.writeText(this.sessionId).catch(() => {});
    }
  }

  openInWebChat(): void {
    if (!this.detail?.webChatUrl) return;
    const base = siblingUrlForBrowser(this.detail.webChatUrl).replace(/\/+$/, '');
    window.open(`${base}/#/chat?session=${encodeURIComponent(this.sessionId)}`, '_blank', 'noopener');
  }

  statusLabel(status: ReviewStatus): string {
    switch (status) {
      case 'APPROVED': return 'Approved';
      case 'CHANGES_REQUESTED': return 'Changes requested';
      case 'COMMENTED': return 'Commented';
      default: return 'Open';
    }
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

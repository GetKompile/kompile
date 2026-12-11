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
import { ActivatedRoute, Router } from '@angular/router';
import { MatIconModule } from '@angular/material/icon';
import { MatButtonModule } from '@angular/material/button';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Observable, Subscription } from 'rxjs';
import {
  CodeReview,
  CodingToolsService,
  GitHubPullFile,
  GitHubPullResult,
  GitHubReviewEvent,
  ReviewComment,
  ReviewStatus
} from '../../services/coding-tools.service';
import {
  DiffViewMode,
  NewInlineCommentEvent,
  PrDiffViewerComponent,
  UpdateInlineCommentEvent
} from '../pr-diff-viewer/pr-diff-viewer.component';

const TARGET_TYPE = 'github-pr';
const PROJECT_KEY = 'kompile.codingTools.githubProject';

/**
 * GitHub pull requests in the code-review tool: import a PR into a project's reviews, review its
 * files with inline comments, decide, and publish the review back to GitHub.
 *
 * The server runs `kompile github pr ...`, which reads the named github credential from
 * ~/.kompile/auth.json; this page only ever handles the credential name. The project and the
 * selected PR live in the query string (?project=&pr=owner:repo:number).
 */
@Component({
  standalone: true,
  selector: 'app-github-pulls',
  imports: [CommonModule, FormsModule, MatIconModule, MatButtonModule, MatTooltipModule, PrDiffViewerComponent],
  templateUrl: './github-pulls.component.html',
  styleUrls: ['./github-pulls.component.css']
})
export class GitHubPullsComponent implements OnInit, OnDestroy {
  readonly loginHint = 'Store a token with `kompile auth login github --stdin` or in the web harness Integrations tab; '
    + 'public repositories also import without one.';
  readonly statuses: { value: ReviewStatus; label: string }[] = [
    { value: 'OPEN', label: 'Open' },
    { value: 'COMMENTED', label: 'Commented' },
    { value: 'APPROVED', label: 'Approved' },
    { value: 'CHANGES_REQUESTED', label: 'Changes requested' }
  ];
  readonly events: { value: GitHubReviewEvent; label: string }[] = [
    { value: 'COMMENT', label: 'Comment' },
    { value: 'APPROVE', label: 'Approve' },
    { value: 'REQUEST_CHANGES', label: 'Request changes' }
  ];

  projectInput = '';
  projectDirectory = '';
  ref = '';
  credential = '';

  reviews: CodeReview[] = [];
  selectedId: string | null = null;
  current: GitHubPullResult | null = null;

  /** Derived from the current review once per update, so bindings keep stable references. */
  commentsByFile: Record<string, ReviewComment[]> = {};
  readonly noComments: ReviewComment[] = [];
  generalComments: ReviewComment[] = [];
  pendingCount = 0;

  decision: ReviewStatus = 'OPEN';
  summary = '';
  publishEvent: GitHubReviewEvent | '' = '';
  publishBody = '';
  generalDraft = '';
  viewMode: DiffViewMode = 'unified';

  loadingList = false;
  loadingPull = false;
  importing = false;
  publishing = false;
  error: string | null = null;
  notice: string | null = null;

  private loadedProject: string | null = null;
  private readonly subs = new Subscription();

  constructor(
    private readonly route: ActivatedRoute,
    private readonly router: Router,
    private readonly codingTools: CodingToolsService
  ) {}

  ngOnInit(): void {
    this.subs.add(this.route.queryParamMap.subscribe(q => {
      const project = (q.get('project') || this.projectDirectory || this.storedProject()).trim();
      const projectChanged = project !== this.loadedProject;
      this.projectDirectory = project;
      this.projectInput = project;
      if (projectChanged) {
        this.loadedProject = project;
        this.storeProject(project);
        this.current = null;
        this.loadList();
      }
      this.selectedId = q.get('pr');
      if (!this.selectedId) {
        this.current = null;
      } else if (projectChanged || this.current?.targetId !== this.selectedId) {
        this.loadPull(this.selectedId);
      }
    }));
  }

  ngOnDestroy(): void {
    this.subs.unsubscribe();
  }

  // ── project & list ─────────────────────────────────────────────────────────

  applyProject(): void {
    this.navigate(this.projectInput.trim(), null);
  }

  loadList(): void {
    if (!this.projectDirectory) {
      this.reviews = [];
      return;
    }
    this.loadingList = true;
    this.codingTools.listGitHubPulls(this.projectDirectory).subscribe({
      next: r => { this.reviews = r.reviews || []; this.loadingList = false; },
      error: e => { this.reviews = []; this.loadingList = false; this.fail(e); }
    });
  }

  select(review: CodeReview): void {
    this.navigate(this.projectDirectory, review.targetId);
  }

  // ── import ─────────────────────────────────────────────────────────────────

  importPull(): void {
    const ref = this.ref.trim();
    if (!ref || !this.projectDirectory || this.importing) return;
    this.runImport(ref, this.credential.trim());
  }

  /** Re-fetches the selected PR (new commits, files and GitHub comments); local comments stay. */
  reimport(): void {
    const link = this.current?.review.github;
    if (!link || this.importing) return;
    this.runImport(`${link.repo}#${link.number}`, link.credential || '');
  }

  private runImport(ref: string, credential: string): void {
    this.importing = true;
    this.clearMessages();
    this.codingTools.importGitHubPull(this.projectDirectory, ref, credential || undefined).subscribe({
      next: result => {
        this.importing = false;
        this.ref = '';
        this.setCurrent(result);
        this.notice = `Imported ${this.label(result.review)} at ${this.shortSha(result.review.github?.headSha)}.`;
        this.loadList();
        this.navigate(this.projectDirectory, result.targetId);
      },
      error: e => { this.importing = false; this.fail(e); }
    });
  }

  private loadPull(targetId: string): void {
    this.loadingPull = true;
    this.codingTools.getGitHubPull(this.projectDirectory, targetId).subscribe({
      next: result => { this.loadingPull = false; this.setCurrent(result); },
      error: e => { this.loadingPull = false; this.current = null; this.fail(e); }
    });
  }

  // ── review actions (generic review endpoints, targetType github-pr) ─────────

  onAddComment(e: NewInlineCommentEvent): void {
    if (!this.current) return;
    this.mutate(this.codingTools.addComment(TARGET_TYPE, this.current.targetId, {
      filePath: e.filePath, side: e.side, lineNumber: e.lineNumber, hunkHeader: e.hunkHeader,
      body: e.body, projectDirectory: this.projectDirectory
    }));
  }

  onUpdateComment(e: UpdateInlineCommentEvent): void {
    if (!this.current) return;
    this.mutate(this.codingTools.updateComment(TARGET_TYPE, this.current.targetId, e.commentId,
      { resolved: e.resolved, replyBody: e.replyBody }, this.projectDirectory));
  }

  onDeleteComment(commentId: string): void {
    if (!this.current) return;
    this.mutate(this.codingTools.deleteComment(TARGET_TYPE, this.current.targetId, commentId, this.projectDirectory));
  }

  onViewed(file: GitHubPullFile, viewed: boolean): void {
    if (!this.current) return;
    this.mutate(this.codingTools.setFileViewed(TARGET_TYPE, this.current.targetId, file.path, viewed, this.projectDirectory));
  }

  addGeneralComment(): void {
    const body = this.generalDraft.trim();
    if (!this.current || !body) return;
    this.mutate(this.codingTools.addComment(TARGET_TYPE, this.current.targetId,
      { body, projectDirectory: this.projectDirectory }), () => this.generalDraft = '');
  }

  saveDecision(): void {
    if (!this.current) return;
    this.mutate(this.codingTools.submitDecision(TARGET_TYPE, this.current.targetId, this.decision,
      this.summary, this.projectDirectory), () => this.notice = 'Decision saved locally; publish to send it to GitHub.');
  }

  // ── publish ────────────────────────────────────────────────────────────────

  /** The GitHub event the local decision maps to when no event is chosen. */
  get autoEvent(): GitHubReviewEvent {
    const status = this.current?.review.status;
    if (status === 'APPROVED') return 'APPROVE';
    if (status === 'CHANGES_REQUESTED') return 'REQUEST_CHANGES';
    return 'COMMENT';
  }

  publish(): void {
    const current = this.current;
    if (!current?.review.github || this.publishing) return;
    const event = this.publishEvent || this.autoEvent;
    const what = `${this.label(current.review)} as "${this.eventLabel(event)}" with ${this.pendingCount} local comment(s)`;
    if (!window.confirm(`Publish this review to GitHub: ${what}?`)) return;
    this.publishing = true;
    this.clearMessages();
    this.codingTools.publishGitHubReview(this.projectDirectory, current.targetId, event, this.publishBody.trim() || null)
      .subscribe({
        next: result => {
          this.publishing = false;
          this.publishBody = '';
          this.publishEvent = '';
          this.setCurrent(result);
          this.notice = `Published to GitHub as "${this.eventLabel(result.published?.event || event)}".`;
          this.replaceInList(result.review);
        },
        error: e => { this.publishing = false; this.fail(e); }
      });
  }

  // ── view helpers ───────────────────────────────────────────────────────────

  label(review: CodeReview | null | undefined): string {
    const link = review?.github;
    return link ? `${link.repo}#${link.number}` : (review?.targetId || '');
  }

  statusLabel(status: string | null | undefined): string {
    return this.statuses.find(s => s.value === status)?.label || 'Open';
  }

  eventLabel(event: string | null | undefined): string {
    return this.events.find(e => e.value === event)?.label || event || '';
  }

  unresolved(review: CodeReview): number {
    return (review.comments || []).filter(c => !c.resolved).length;
  }

  shortSha(sha: string | null | undefined): string {
    return sha ? sha.substring(0, 7) : '';
  }

  isViewed(file: GitHubPullFile): boolean {
    return !!this.current?.review.viewedFiles?.[file.path];
  }

  changeType(file: GitHubPullFile): string {
    return (file.status || 'modified').toUpperCase();
  }

  trackByPath(_: number, file: GitHubPullFile): string {
    return file.path;
  }

  trackByTarget(_: number, review: CodeReview): string {
    return review.targetId;
  }

  // ── internals ──────────────────────────────────────────────────────────────

  private mutate(call: Observable<CodeReview>, after?: () => void): void {
    this.error = null;
    call.subscribe({
      next: review => {
        this.setReview(review);
        this.replaceInList(review);
        if (after) after();
      },
      error: e => this.fail(e)
    });
  }

  private setCurrent(result: GitHubPullResult): void {
    this.current = result;
    this.setReview(result.review);
  }

  private setReview(review: CodeReview): void {
    if (!this.current) return;
    this.current = { ...this.current, review };
    this.decision = review.status || 'OPEN';
    this.summary = review.summary || '';
    const byFile: Record<string, ReviewComment[]> = {};
    const general: ReviewComment[] = [];
    const published = new Set(review.github?.publishedCommentIds || []);
    let pending = 0;
    for (const c of review.comments || []) {
      if (c.filePath) {
        (byFile[c.filePath] = byFile[c.filePath] || []).push(c);
      } else {
        general.push(c);
      }
      if (c.origin !== 'github' && !c.resolved && !published.has(c.id) && (c.body || '').trim()) {
        pending++;
      }
    }
    this.commentsByFile = byFile;
    this.generalComments = general;
    this.pendingCount = pending;
  }

  private replaceInList(review: CodeReview): void {
    const i = this.reviews.findIndex(r => r.targetId === review.targetId);
    if (i >= 0) {
      this.reviews = [...this.reviews.slice(0, i), review, ...this.reviews.slice(i + 1)];
    }
  }

  private navigate(project: string, pr: string | null): void {
    this.router.navigate(['/github'], { queryParams: { project: project || null, pr } });
  }

  private clearMessages(): void {
    this.error = null;
    this.notice = null;
  }

  private fail(e: any): void {
    this.error = e?.error?.error || e?.message || 'Request failed';
  }

  private storedProject(): string {
    try {
      return localStorage.getItem(PROJECT_KEY) || '';
    } catch {
      return '';
    }
  }

  private storeProject(project: string): void {
    try {
      if (project) localStorage.setItem(PROJECT_KEY, project);
    } catch {
      // Storage unavailable (private window): the query string still carries the project.
    }
  }
}

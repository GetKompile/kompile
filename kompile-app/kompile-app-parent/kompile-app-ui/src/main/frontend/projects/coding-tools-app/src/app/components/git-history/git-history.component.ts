/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Component, OnInit } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { MatIconModule } from '@angular/material/icon';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { GitCommit, GitDiffService, GitFileDiff, GitStatus } from '@shared/services/git-diff.service';
import { DiffViewMode, PrDiffViewerComponent } from '../pr-diff-viewer/pr-diff-viewer.component';

@Component({
  standalone: true,
  selector: 'app-git-history',
  imports: [CommonModule, FormsModule, MatIconModule, MatProgressSpinnerModule, PrDiffViewerComponent],
  template: `
    <div class="git-page">
      <div class="page-header">
        <div>
          <h1>Git History</h1>
          <p class="subtitle" *ngIf="status">
            <ng-container *ngIf="status.repo">{{ status.root }} · branch <strong>{{ status.branch }}</strong></ng-container>
            <ng-container *ngIf="!status.repo">Current workspace is not a Git repository.</ng-container>
          </p>
        </div>
        <div class="segmented">
          <button type="button" [class.active]="viewMode === 'unified'" (click)="viewMode = 'unified'">Unified</button>
          <button type="button" [class.active]="viewMode === 'split'" (click)="viewMode = 'split'">Split</button>
        </div>
      </div>

      <div class="filter-row">
        <select [(ngModel)]="selectedBranch" (change)="loadCommits()">
          <option value="">Current branch</option>
          <option *ngFor="let b of branches" [value]="b">{{ b }}</option>
        </select>
        <input type="text" [(ngModel)]="query" (keyup.enter)="loadCommits()" placeholder="Filter commit message…" />
        <input type="text" [(ngModel)]="pathFilter" (keyup.enter)="loadCommits()" placeholder="Filter touched path…" />
        <button type="button" class="btn-primary" (click)="loadCommits()">Load</button>
      </div>

      <div class="git-layout">
        <aside class="commit-list">
          <div *ngIf="loadingCommits" class="state-box"><mat-spinner diameter="24"></mat-spinner></div>
          <div *ngIf="!loadingCommits && commits.length === 0" class="state-box">No commits found.</div>
          <button type="button"
                  class="commit-item"
                  *ngFor="let c of commits"
                  [class.selected]="selectedCommit?.hash === c.hash"
                  (click)="selectCommit(c)">
            <div class="ci-top">
              <span class="hash">{{ c.shortHash }}</span>
              <span class="diffstat"><span class="add">+{{ c.linesAdded }}</span> <span class="del">-{{ c.linesRemoved }}</span></span>
            </div>
            <div class="ci-subject">{{ c.subject }}</div>
            <div class="ci-meta">{{ c.author }} · {{ c.filesChanged }} files · {{ formatDate(c.dateIso) }}</div>
          </button>
        </aside>

        <section class="commit-diffs">
          <div *ngIf="!selectedCommit" class="state-box">Select a commit on the left to inspect its diffs.</div>
          <div *ngIf="selectedCommit && loadingDiff" class="state-box"><mat-spinner diameter="28"></mat-spinner></div>
          <ng-container *ngIf="selectedCommit && !loadingDiff">
            <div class="commit-banner">
              <h2>{{ selectedCommit.subject }}</h2>
              <div class="ci-meta">
                <span class="hash">{{ selectedCommit.hash }}</span> · {{ selectedCommit.author }} &lt;{{ selectedCommit.email }}&gt; · {{ formatDate(selectedCommit.dateIso) }}
              </div>
            </div>
            <app-pr-diff-viewer
              *ngFor="let f of commitDiffs; let idx = index"
              [filePath]="f.path"
              [displayPath]="f.path"
              [changeType]="f.changeType"
              [unifiedDiff]="f.unifiedDiff"
              [linesAdded]="f.linesAdded"
              [linesRemoved]="f.linesRemoved"
              [viewMode]="viewMode"
              [collapsed]="idx >= 6"
              [reviewEnabled]="false">
            </app-pr-diff-viewer>
          </ng-container>
        </section>
      </div>
    </div>
  `,
  styles: [`
    .git-page { max-width: 1460px; margin: 0 auto; padding: 20px 24px 48px; }
    .page-header { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; margin-bottom: 14px; }
    .page-header h1 { margin: 0; font-size: 22px; font-weight: 700; }
    .subtitle { margin: 4px 0 0; font-size: 13px; color: var(--text-secondary); }
    .segmented { display: inline-flex; border: 1px solid var(--border-color); border-radius: 6px; overflow: hidden; }
    .segmented button { padding: 5px 12px; border: none; background: var(--bg-surface); color: var(--text-secondary); font-size: 12px; font-weight: 600; cursor: pointer; }
    .segmented button.active { background: var(--color-primary); color: #fff; }
    .filter-row { display: flex; gap: 8px; flex-wrap: wrap; margin-bottom: 14px; }
    .filter-row input, .filter-row select { padding: 7px 10px; border: 1px solid var(--border-color); border-radius: 6px; background: var(--bg-surface); color: var(--text-primary); font-size: 12px; }
    .filter-row input { flex: 1 1 200px; }
    .btn-primary { padding: 7px 14px; border-radius: 6px; border: none; background: var(--color-primary); color: #fff; font-size: 12px; font-weight: 600; cursor: pointer; }
    .git-layout { display: grid; grid-template-columns: 360px minmax(0, 1fr); gap: 16px; align-items: start; }
    @media (max-width: 960px) { .git-layout { grid-template-columns: 1fr; } }
    .commit-list { border: 1px solid var(--border-color); border-radius: 8px; background: var(--bg-surface); max-height: calc(100vh - 200px); overflow-y: auto; }
    .commit-item { width: 100%; text-align: left; padding: 10px 12px; border: none; border-bottom: 1px solid var(--border-color); background: transparent; color: var(--text-primary); cursor: pointer; }
    .commit-item:hover { background: rgba(128, 128, 128, 0.06); }
    .commit-item.selected { background: rgba(9, 105, 218, 0.12); }
    .ci-top { display: flex; justify-content: space-between; font-size: 11px; margin-bottom: 3px; }
    .hash { font-family: var(--font-family-monospace); color: var(--color-primary); font-weight: 600; }
    .ci-subject { font-size: 13px; font-weight: 600; margin-bottom: 3px; }
    .ci-meta { font-size: 11.5px; color: var(--text-secondary); }
    .commit-banner { padding: 12px 14px; border: 1px solid var(--border-color); border-radius: 8px; background: var(--bg-surface); margin-bottom: 14px; }
    .commit-banner h2 { margin: 0 0 4px; font-size: 16px; }
    .diffstat { display: inline-flex; gap: 5px; font-family: var(--font-family-monospace); font-weight: 700; }
    .add { color: #1a7f37; }
    .del { color: #cf222e; }
    .state-box { display: flex; justify-content: center; padding: 36px; color: var(--text-secondary); }
  `]
})
export class GitHistoryComponent implements OnInit {
  status: GitStatus | null = null;
  branches: string[] = [];
  commits: GitCommit[] = [];
  selectedCommit: GitCommit | null = null;
  commitDiffs: GitFileDiff[] = [];

  selectedBranch = '';
  query = '';
  pathFilter = '';
  viewMode: DiffViewMode = 'unified';
  loadingCommits = false;
  loadingDiff = false;

  constructor(private readonly gitService: GitDiffService) {}

  ngOnInit(): void {
    this.gitService.status().subscribe({ next: s => (this.status = s), error: () => {} });
    this.gitService.branches().subscribe({ next: b => (this.branches = b || []), error: () => {} });
    this.loadCommits();
  }

  loadCommits(): void {
    this.loadingCommits = true;
    this.gitService.commits({
      branch: this.selectedBranch || undefined,
      query: this.query.trim() || undefined,
      path: this.pathFilter.trim() || undefined,
      limit: 60
    }).subscribe({
      next: list => {
        this.commits = list || [];
        this.loadingCommits = false;
        if (this.commits.length && !this.selectedCommit) {
          this.selectCommit(this.commits[0]);
        }
      },
      error: () => {
        this.commits = [];
        this.loadingCommits = false;
      }
    });
  }

  selectCommit(c: GitCommit): void {
    this.selectedCommit = c;
    this.loadingDiff = true;
    this.gitService.commitDiff(c.hash).subscribe({
      next: diffs => {
        this.commitDiffs = diffs || [];
        this.loadingDiff = false;
      },
      error: () => {
        this.commitDiffs = [];
        this.loadingDiff = false;
      }
    });
  }

  formatDate(iso?: string | null): string {
    if (!iso) return '';
    try {
      const d = new Date(iso);
      return isNaN(d.getTime()) ? iso : d.toLocaleString();
    } catch {
      return iso;
    }
  }
}

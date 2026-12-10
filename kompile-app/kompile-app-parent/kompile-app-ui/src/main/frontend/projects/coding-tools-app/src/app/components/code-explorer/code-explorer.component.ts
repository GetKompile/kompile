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
import {
  CodeIndexStatus,
  CodingToolsService,
  ImpactReportResponse
} from '../../services/coding-tools.service';

@Component({
  standalone: true,
  selector: 'app-code-explorer',
  imports: [CommonModule, FormsModule, MatIconModule, MatProgressSpinnerModule],
  template: `
    <div class="code-page">
      <div class="page-header">
        <div>
          <h1>Code Explorer &amp; Impact Analysis</h1>
          <p class="subtitle">
            Structural SQLite + FTS5 code index search, symbol outlines, and reverse-dependency blast radius.
          </p>
        </div>
        <select *ngIf="status?.availableProjects?.length" [(ngModel)]="selectedProjectId" (change)="loadStatus()">
          <option value="">Auto-detected project</option>
          <option *ngFor="let pid of status!.availableProjects" [value]="pid">{{ pid }}</option>
        </select>
      </div>

      <div class="status-card" *ngIf="status">
        <span class="dot" [class.ok]="status.indexed"></span>
        <strong>{{ status.projectId }}</strong>
        <span *ngIf="status.indexed">{{ status.fileCount }} files · {{ status.entityCount }} symbols</span>
        <span *ngIf="!status.indexed" class="muted">{{ status.message || 'Not indexed yet' }}</span>
      </div>

      <div class="search-bar">
        <input type="text" [(ngModel)]="query" (keyup.enter)="search()" placeholder="Search symbols, classes, methods, signatures…" />
        <select [(ngModel)]="entityType">
          <option value="">All kinds</option>
          <option value="class">class</option>
          <option value="interface">interface</option>
          <option value="method">method</option>
          <option value="function">function</option>
        </select>
        <button type="button" class="btn-primary" (click)="search()" [disabled]="searching">Search</button>
      </div>

      <div *ngIf="searching" class="state-box"><mat-spinner diameter="26"></mat-spinner></div>

      <div class="results-grid" *ngIf="results.length > 0">
        <div class="result-card" *ngFor="let r of results">
          <div class="rc-top">
            <span class="kind">{{ r['entity_type'] || r['type'] || 'symbol' }}</span>
            <strong class="sym-name">{{ r['name'] }}</strong>
            <span class="spacer"></span>
            <button *ngIf="r['file_path']" type="button" class="chip-btn" (click)="checkImpact(r['file_path'])">
              <mat-icon>radar</mat-icon> Impact
            </button>
          </div>
          <div class="fqn" *ngIf="r['fqn']">{{ r['fqn'] }}</div>
          <div class="sig" *ngIf="r['signature']">{{ r['signature'] }}</div>
          <div class="path" *ngIf="r['file_path']">
            {{ r['file_path'] }}<ng-container *ngIf="r['start_line']">:{{ r['start_line'] }}</ng-container>
          </div>
        </div>
      </div>

      <div *ngIf="impactReport" class="impact-card">
        <div class="rc-top">
          <strong><mat-icon>radar</mat-icon> Blast Radius: {{ impactTarget }}</strong>
          <span class="spacer"></span>
          <button type="button" class="chip-btn" (click)="impactReport = null">Close</button>
        </div>
        <div class="impact-summary">
          {{ impactReport.totalUniqueImpact }} impacted files ·
          {{ impactReport.allAffectedTests.length }} affected tests ·
          {{ impactReport.allAffectedRoutes.length }} affected routes
        </div>
        <div class="impact-chips" *ngIf="impactReport.allAffectedTests.length">
          <span class="label">Tests:</span>
          <span class="chip" *ngFor="let t of impactReport.allAffectedTests">{{ t }}</span>
        </div>
        <div class="impact-chips" *ngIf="impactReport.allImpacted.length">
          <span class="label">Dependents:</span>
          <span class="chip" *ngFor="let f of impactReport.allImpacted.slice(0, 30)">{{ f }}</span>
        </div>
      </div>
    </div>
  `,
  styles: [`
    .code-page { max-width: 1280px; margin: 0 auto; padding: 20px 24px 48px; }
    .page-header { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; margin-bottom: 14px; flex-wrap: wrap; }
    .page-header h1 { margin: 0; font-size: 22px; font-weight: 700; }
    .subtitle { margin: 4px 0 0; font-size: 13px; color: var(--text-secondary); }
    .page-header select, .search-bar select, .search-bar input { padding: 7px 10px; border: 1px solid var(--border-color); border-radius: 6px; background: var(--bg-surface); color: var(--text-primary); font-size: 13px; }
    .status-card { display: flex; align-items: center; gap: 10px; padding: 10px 14px; border: 1px solid var(--border-color); border-radius: 8px; background: var(--bg-surface); margin-bottom: 14px; font-size: 13px; }
    .dot { width: 10px; height: 10px; border-radius: 50%; background: #9a6700; }
    .dot.ok { background: #2da44e; }
    .muted { color: var(--text-secondary); }
    .search-bar { display: flex; gap: 8px; margin-bottom: 16px; }
    .search-bar input { flex: 1; }
    .btn-primary { padding: 7px 16px; border-radius: 6px; border: none; background: var(--color-primary); color: #fff; font-weight: 600; cursor: pointer; }
    .results-grid { display: flex; flex-direction: column; gap: 10px; }
    .result-card, .impact-card { padding: 12px 14px; border: 1px solid var(--border-color); border-radius: 8px; background: var(--bg-surface); }
    .impact-card { margin-top: 16px; border-color: var(--color-primary); }
    .rc-top { display: flex; align-items: center; gap: 8px; }
    .kind { font-size: 10px; text-transform: uppercase; font-weight: 700; padding: 2px 6px; border-radius: 4px; background: rgba(9, 105, 218, 0.14); color: #0969da; }
    .sym-name { font-family: var(--font-family-monospace); font-size: 14px; }
    .fqn, .sig, .path { font-family: var(--font-family-monospace); font-size: 11.5px; color: var(--text-secondary); margin-top: 3px; }
    .spacer { flex: 1; }
    .chip-btn { display: inline-flex; align-items: center; gap: 4px; padding: 3px 8px; border-radius: 6px; border: 1px solid var(--border-color); background: var(--bg-body); color: var(--text-primary); font-size: 11px; cursor: pointer; }
    .chip-btn mat-icon { font-size: 14px; width: 14px; height: 14px; }
    .impact-summary { margin: 8px 0; font-size: 13px; color: var(--text-primary); }
    .impact-chips { display: flex; gap: 6px; flex-wrap: wrap; align-items: center; margin-top: 6px; }
    .label { font-size: 12px; font-weight: 700; color: var(--text-secondary); }
    .chip { font-family: var(--font-family-monospace); font-size: 11px; padding: 2px 7px; border-radius: 999px; background: rgba(128, 128, 128, 0.14); }
    .state-box { display: flex; justify-content: center; padding: 32px; }
  `]
})
export class CodeExplorerComponent implements OnInit {
  status: CodeIndexStatus | null = null;
  selectedProjectId = '';
  query = '';
  entityType = '';
  searching = false;
  results: Record<string, any>[] = [];
  impactReport: ImpactReportResponse | null = null;
  impactTarget = '';

  constructor(private readonly codingTools: CodingToolsService) {}

  ngOnInit(): void {
    this.loadStatus();
  }

  loadStatus(): void {
    this.codingTools.getCodeIndexStatus(undefined, this.selectedProjectId || undefined).subscribe({
      next: s => (this.status = s),
      error: () => {}
    });
  }

  search(): void {
    if (!this.query.trim()) return;
    this.searching = true;
    this.codingTools.searchCodeIndex(
      this.query.trim(),
      this.entityType || undefined,
      undefined,
      this.selectedProjectId || undefined,
      60
    ).subscribe({
      next: res => {
        this.results = res?.results || [];
        this.searching = false;
      },
      error: () => {
        this.results = [];
        this.searching = false;
      }
    });
  }

  checkImpact(filePath: string): void {
    this.impactTarget = filePath;
    this.codingTools.getImpact([filePath], undefined, this.selectedProjectId || undefined).subscribe({
      next: report => (this.impactReport = report),
      error: () => {}
    });
  }
}

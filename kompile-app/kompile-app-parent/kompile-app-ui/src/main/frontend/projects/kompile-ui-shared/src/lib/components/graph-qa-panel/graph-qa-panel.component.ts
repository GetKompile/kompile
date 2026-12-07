/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { CommonModule } from '@angular/common';
import { Component, OnDestroy, OnInit } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Router } from '@angular/router';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatChipsModule } from '@angular/material/chips';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatSelectModule } from '@angular/material/select';
import { MatTabsModule } from '@angular/material/tabs';
import { Subject, takeUntil } from 'rxjs';
import {
  GraphRagEntity,
  GraphRagInfoResponse,
  GraphRagSearchResponse,
  GraphRagSearchType,
  GraphRagService
} from '../../services/graph-rag.service';
import {
  ExplainResponse,
  KbGroundingService,
  VerifyResponse,
  confidenceToStrengthBand
} from '../../services/kb-grounding.service';
import { FactSheetService } from '../../services/fact-sheet.service';
import { ReasoningTrailComponent } from '../reasoning-trail/reasoning-trail.component';
import { StrengthBadgeComponent } from '../strength-badge/strength-badge.component';

/**
 * Dedicated Question Answering & Logic Verification workspace for Contextual Intelligence (:8083).
 *
 * Combines:
 *  - Natural-language GraphRAG QA (Local, Hybrid PPR, Global, Causal, Probabilistic) via /api/graph-rag
 *  - Direct logical claim verification & derivation explanation via /api/kb-grounding
 */
@Component({
  selector: 'app-graph-qa-panel',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatButtonModule,
    MatCardModule,
    MatChipsModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatProgressSpinnerModule,
    MatSelectModule,
    MatTabsModule,
    ReasoningTrailComponent,
    StrengthBadgeComponent
  ],
  template: `
    <div class="graph-qa-panel">
      <div class="qa-header">
        <div class="qa-title-row">
          <mat-icon class="qa-icon">question_answer</mat-icon>
          <div>
            <h2>Ask &amp; Logic QA</h2>
            <p class="qa-subtitle">
              Answer questions grounded in the active knowledge graph, ontology, and logical/probabilistic reasoning.
            </p>
          </div>
        </div>
        <span class="service-pill" [class.available]="info?.available" [class.unavailable]="info && !info.available">
          <mat-icon>{{ info?.available ? 'check_circle' : 'info' }}</mat-icon>
          {{ info?.available ? ('GraphRAG: ' + info!.type) : 'GraphRAG standby' }}
        </span>
      </div>

      <mat-tab-group animationDuration="150ms">
        <!-- 1. Question Answering (GraphRAG + Causal / Probabilistic retrieval) -->
        <mat-tab label="Ask Question">
          <div class="tab-body">
            <mat-card class="query-card">
              <div class="query-controls">
                <mat-form-field appearance="outline" class="question-field">
                  <mat-label>Ask a question about the knowledge graph</mat-label>
                  <input matInput
                         [(ngModel)]="question"
                         placeholder="e.g., How do Alice and Project Orion connect, or what causes latency spikes?"
                         (keyup.enter)="askQuestion()" />
                </mat-form-field>

                <mat-form-field appearance="outline" class="strategy-field">
                  <mat-label>Reasoning / Search Strategy</mat-label>
                  <mat-select [(ngModel)]="searchType">
                    <mat-option value="HYBRID">Hybrid (Multi-hop PPR)</mat-option>
                    <mat-option value="LOCAL">Local (Entity + Neighbors)</mat-option>
                    <mat-option value="GLOBAL">Global (Communities)</mat-option>
                    <mat-option value="CAUSAL">Causal Chain Reasoning</mat-option>
                    <mat-option value="PROBABILISTIC">Probabilistic (MEBN / PSL)</mat-option>
                  </mat-select>
                </mat-form-field>

                <button mat-raised-button
                        color="primary"
                        class="ask-btn"
                        [disabled]="asking || !question.trim()"
                        (click)="askQuestion()">
                  <mat-icon>send</mat-icon>
                  Ask
                </button>
              </div>
            </mat-card>

            <div *ngIf="asking" class="loading-row">
              <mat-spinner diameter="24"></mat-spinner>
              <span>Running {{ searchType }} graph retrieval and synthesis…</span>
            </div>

            <div *ngIf="qaError" class="error-banner" role="alert">
              <mat-icon>error_outline</mat-icon>
              <span>{{ qaError }}</span>
            </div>

            <div *ngIf="qaResult && !asking" class="answer-section">
              <mat-card class="answer-card">
                <div class="answer-header">
                  <strong>Grounded Answer</strong>
                  <span class="meta-chip" *ngIf="qaResult.durationMs !== undefined">
                    {{ qaResult.durationMs }} ms
                  </span>
                </div>
                <div class="answer-body">{{ qaResult.answer || qaResult.context || 'No grounded answer returned.' }}</div>
              </mat-card>

              <mat-card class="evidence-card" *ngIf="qaResult.entities?.length">
                <h4>Matched Entities ({{ qaResult.entities!.length }})</h4>
                <div class="entity-chips">
                  <button mat-stroked-button
                          *ngFor="let ent of qaResult.entities"
                          class="entity-chip"
                          (click)="inspectEntity(ent)">
                    <mat-icon>hub</mat-icon>
                    <span>{{ ent.name || ent.label || ent.id }}</span>
                    <span class="entity-type" *ngIf="ent.type || ent.category">({{ ent.type || ent.category }})</span>
                  </button>
                </div>
              </mat-card>

              <mat-card class="evidence-card" *ngIf="qaResult.relationships?.length">
                <h4>Relationships ({{ qaResult.relationships!.length }})</h4>
                <ul class="rel-list">
                  <li *ngFor="let rel of qaResult.relationships">
                    <strong>{{ rel.source || rel.sourceId }}</strong>
                    <span class="rel-type">—[{{ rel.type || rel.relation || 'RELATED' }}]→</span>
                    <strong>{{ rel.target || rel.targetId }}</strong>
                    <span class="rel-desc" *ngIf="rel.description"> · {{ rel.description }}</span>
                  </li>
                </ul>
              </mat-card>

              <mat-card class="evidence-card" *ngIf="qaResult.sourceChunks?.length">
                <h4>Supporting Source Chunks ({{ qaResult.sourceChunks!.length }})</h4>
                <div class="chunk-item" *ngFor="let chunk of qaResult.sourceChunks">
                  {{ formatChunk(chunk) }}
                </div>
              </mat-card>
            </div>
          </div>
        </mat-tab>

        <!-- 2. Logical Claim Verification & Proof Explanation -->
        <mat-tab label="Verify & Explain Logic">
          <div class="tab-body">
            <mat-card class="query-card">
              <div class="query-controls">
                <mat-form-field appearance="outline" class="question-field">
                  <mat-label>Logical claim or FOL atom</mat-label>
                  <input matInput
                         [(ngModel)]="claimAtom"
                         placeholder="e.g., worksFor(Alice, Acme) or subClassOf(Manager, Employee)"
                         (keyup.enter)="verifyClaim()" />
                </mat-form-field>

                <button mat-raised-button
                        color="primary"
                        [disabled]="verifying || !claimAtom.trim()"
                        (click)="verifyClaim()">
                  <mat-icon>verified</mat-icon>
                  Verify
                </button>

                <button mat-stroked-button
                        [disabled]="verifying || !claimAtom.trim()"
                        (click)="explainClaim()">
                  <mat-icon>account_tree</mat-icon>
                  Explain
                </button>
              </div>
            </mat-card>

            <div *ngIf="verifying" class="loading-row">
              <mat-spinner diameter="24"></mat-spinner>
              <span>Evaluating logical claim against knowledge base…</span>
            </div>

            <div *ngIf="logicError" class="error-banner" role="alert">
              <mat-icon>error_outline</mat-icon>
              <span>{{ logicError }}</span>
            </div>

            <mat-card *ngIf="verifyResult && !verifying" class="answer-card">
              <div class="answer-header">
                <strong>Verdict: {{ verifyResult.verdict }}</strong>
                <app-strength-badge [band]="verifyResult.strengthBand || strengthBandFor(verifyResult.confidence)"></app-strength-badge>
              </div>
              <p class="answer-body">
                Confidence: {{ (verifyResult.calibratedConfidence ?? verifyResult.confidence) | number:'1.2-2' }}
                · Derivation depth: {{ verifyResult.derivationDepth }}
              </p>
              <div *ngIf="verifyResult.evidenceAtoms?.length" class="evidence-sub">
                <h4>Evidence Atoms ({{ verifyResult.evidenceAtoms.length }})</h4>
                <ul class="rel-list">
                  <li *ngFor="let ev of verifyResult.evidenceAtoms">{{ ev }}</li>
                </ul>
              </div>
              <div *ngIf="verifyResult.activatedRules?.length" class="evidence-sub">
                <h4>Activated Rules ({{ verifyResult.activatedRules.length }})</h4>
                <ul class="rel-list">
                  <li *ngFor="let rule of verifyResult.activatedRules">{{ rule }}</li>
                </ul>
              </div>
            </mat-card>

            <mat-card *ngIf="explainResult && !verifying" class="answer-card">
              <div class="answer-header">
                <strong>Derivation Explanation: {{ explainResult.atom }}</strong>
                <app-strength-badge *ngIf="explainResult.confidence !== undefined"
                                    [band]="strengthBandFor(explainResult.confidence)">
                </app-strength-badge>
              </div>
              <p class="answer-body">{{ explainResult.naturalLanguageSummary || explainResult.summary || explainResult.derivation }}</p>
              <app-reasoning-trail *ngIf="explainResult.trail"
                                   [trail]="explainResult.trail">
              </app-reasoning-trail>
            </mat-card>
          </div>
        </mat-tab>
      </mat-tab-group>
    </div>
  `,
  styles: [`
    .graph-qa-panel { padding: 16px 20px; max-width: 1120px; margin: 0 auto; }
    .qa-header { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; margin-bottom: 16px; flex-wrap: wrap; }
    .qa-title-row { display: flex; align-items: flex-start; gap: 12px; }
    .qa-icon { font-size: 28px; width: 28px; height: 28px; color: var(--mat-sys-primary, #1976d2); margin-top: 2px; }
    .qa-header h2 { margin: 0 0 4px; font-size: 20px; }
    .qa-subtitle { margin: 0; font-size: 13px; opacity: 0.78; }
    .service-pill { display: inline-flex; align-items: center; gap: 6px; padding: 4px 10px; border-radius: 999px; font-size: 12px; background: rgba(128,128,128,0.14); }
    .service-pill.available { background: rgba(46,125,50,0.16); color: #2e7d32; }
    .service-pill mat-icon { font-size: 16px; width: 16px; height: 16px; }
    .tab-body { padding-top: 16px; display: flex; flex-direction: column; gap: 14px; }
    .query-card { padding: 14px 16px; }
    .query-controls { display: flex; gap: 12px; align-items: center; flex-wrap: wrap; }
    .question-field { flex: 1 1 380px; }
    .strategy-field { flex: 0 1 230px; }
    .loading-row { display: flex; align-items: center; gap: 10px; padding: 8px 4px; font-size: 13px; }
    .error-banner { display: flex; align-items: center; gap: 8px; padding: 10px 14px; border-radius: 8px; background: rgba(211,47,47,0.12); color: #c62828; }
    .answer-section { display: flex; flex-direction: column; gap: 12px; }
    .answer-card, .evidence-card { padding: 14px 16px; }
    .answer-header { display: flex; justify-content: space-between; align-items: center; margin-bottom: 10px; gap: 12px; }
    .answer-body { white-space: pre-wrap; line-height: 1.55; margin: 0; }
    .meta-chip { font-size: 12px; opacity: 0.7; }
    .entity-chips { display: flex; flex-wrap: wrap; gap: 8px; }
    .entity-chip { display: inline-flex; align-items: center; gap: 6px; }
    .entity-type { font-size: 11px; opacity: 0.72; }
    .rel-list { margin: 0; padding-left: 18px; display: flex; flex-direction: column; gap: 6px; font-size: 13px; }
    .rel-type { font-family: monospace; margin: 0 6px; opacity: 0.8; }
    .rel-desc { opacity: 0.75; }
    .chunk-item { padding: 8px 10px; border-left: 3px solid rgba(25,118,210,0.45); background: rgba(128,128,128,0.06); border-radius: 4px; font-size: 13px; white-space: pre-wrap; margin-bottom: 8px; }
  `]
})
export class GraphQaPanelComponent implements OnInit, OnDestroy {
  info: GraphRagInfoResponse | null = null;
  activeFactSheetId: number | null = null;

  question = '';
  searchType: GraphRagSearchType = 'HYBRID';
  asking = false;
  qaError: string | null = null;
  qaResult: GraphRagSearchResponse | null = null;

  claimAtom = '';
  verifying = false;
  logicError: string | null = null;
  verifyResult: VerifyResponse | null = null;
  explainResult: ExplainResponse | null = null;

  private readonly destroy$ = new Subject<void>();

  constructor(
    private readonly graphRag: GraphRagService,
    private readonly kbGrounding: KbGroundingService,
    private readonly factSheets: FactSheetService,
    private readonly router: Router
  ) {}

  ngOnInit(): void {
    this.factSheets.activeSheet$
      .pipe(takeUntil(this.destroy$))
      .subscribe(fs => {
        this.activeFactSheetId = fs?.id ?? null;
      });

    this.graphRag.getInfo()
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: info => { this.info = info; },
        error: () => { this.info = { available: false, type: 'unavailable' }; }
      });
  }

  ngOnDestroy(): void {
    this.destroy$.next();
    this.destroy$.complete();
  }

  askQuestion(): void {
    const q = this.question.trim();
    if (!q || this.asking) return;
    this.asking = true;
    this.qaError = null;
    this.qaResult = null;

    this.graphRag.search({
      query: q,
      searchType: this.searchType,
      maxResults: 8,
      factSheetId: this.activeFactSheetId
    }).pipe(takeUntil(this.destroy$)).subscribe({
      next: res => {
        this.asking = false;
        if (res.error) {
          this.qaError = res.error;
        } else {
          this.qaResult = res;
        }
      },
      error: err => {
        this.asking = false;
        this.qaError = err?.error?.error || err?.message || 'Graph QA request failed.';
      }
    });
  }

  verifyClaim(): void {
    const atom = this.claimAtom.trim();
    if (!atom || this.verifying) return;
    this.verifying = true;
    this.logicError = null;
    this.verifyResult = null;
    this.explainResult = null;

    this.kbGrounding.verify({ atom, factSheetId: this.activeFactSheetId })
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: res => {
          this.verifying = false;
          this.verifyResult = res;
        },
        error: err => {
          this.verifying = false;
          this.logicError = err?.error?.message || err?.message || 'Claim verification failed.';
        }
      });
  }

  explainClaim(): void {
    const atom = this.claimAtom.trim();
    if (!atom || this.verifying) return;
    this.verifying = true;
    this.logicError = null;
    this.verifyResult = null;
    this.explainResult = null;

    this.kbGrounding.explain({ atom, factSheetId: this.activeFactSheetId })
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: res => {
          this.verifying = false;
          this.explainResult = res;
        },
        error: err => {
          this.verifying = false;
          this.logicError = err?.error?.message || err?.message || 'Claim explanation failed.';
        }
      });
  }

  inspectEntity(entity: GraphRagEntity): void {
    const focus = entity.id || entity.name || entity.label;
    if (!focus) return;
    this.router.navigate(['/explore'], { queryParams: { focusNode: focus } });
  }

  strengthBandFor(confidence?: number) {
    return confidenceToStrengthBand(confidence ?? 0.5);
  }

  formatChunk(chunk: string | Record<string, unknown>): string {
    if (typeof chunk === 'string') return chunk;
    const text = chunk['text'] ?? chunk['content'] ?? chunk['snippet'];
    return typeof text === 'string' ? text : JSON.stringify(chunk);
  }
}

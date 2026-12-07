/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Component, Input, OnChanges, OnInit, SimpleChanges } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { MatTabsModule } from '@angular/material/tabs';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { MatChipsModule } from '@angular/material/chips';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatExpansionModule } from '@angular/material/expansion';
import { MatTooltipModule } from '@angular/material/tooltip';
import { BayesianService, MTheoryStructure } from '../../services/bayesian.service';
import { PslInferenceResult, PslService } from '../../services/psl.service';
import { BayesianInferenceResult, MebnVariableMeta } from '../../models/attribution-models';
import { MfragDiagramComponent } from '../graph-visualizer/mfrag-diagram.component';

interface MebnPosteriorRow {
  variable: string;
  label: string;
  nodeId?: string;
  posterior: number;
  prior: number;
  delta: number;
  meta?: MebnVariableMeta;
}

interface PslTruthRow {
  atom: string;
  label: string;
  nodeId?: string;
  inferred: number;
  prior: number;
  delta: number;
  observed: boolean;
}

@Component({
  selector: 'app-probabilistic-reasoning-panel',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatTabsModule,
    MatButtonModule,
    MatIconModule,
    MatFormFieldModule,
    MatInputModule,
    MatChipsModule,
    MatProgressSpinnerModule,
    MatExpansionModule,
    MatTooltipModule,
    MfragDiagramComponent
  ],
  template: `
    <div class="prob-workbench">
      <div class="workbench-header">
        <div>
          <h3>Probabilistic &amp; Soft-Logic Reasoning (MEBN &amp; PSL)</h3>
          <p class="subtitle">
            Inspect Multi-Entity Bayesian Network (MEBN) fragments, query posteriors by entity type,
            and run Probabilistic Soft Logic (PSL / HL-MRF) soft-truth MAP inference with custom weighted rules.
          </p>
        </div>
      </div>

      <mat-tab-group animationDuration="150ms">
        <!-- ── MEBN TAB ───────────────────────────────────────────────────── -->
        <mat-tab label="MEBN Theory &amp; Type Query">
          <div class="tab-body">
            <div class="controls-row">
              <mat-form-field appearance="outline" class="field-grow">
                <mat-label>Seed Node IDs (optional, comma-separated)</mat-label>
                <input matInput [(ngModel)]="mebnSeedInput" placeholder="Leave blank for whole-graph MTheory or enter node IDs">
              </mat-form-field>
              <mat-form-field appearance="outline" class="field-medium">
                <mat-label>Entity Type Filter</mat-label>
                <input matInput [(ngModel)]="mebnEntityType" placeholder="e.g. Organization, Person, Process">
              </mat-form-field>
              <mat-form-field appearance="outline" class="field-small">
                <mat-label>Depth</mat-label>
                <input matInput type="number" min="1" max="5" [(ngModel)]="maxDepth">
              </mat-form-field>
              <mat-form-field appearance="outline" class="field-small">
                <mat-label>Max Nodes</mat-label>
                <input matInput type="number" min="10" max="500" [(ngModel)]="maxNodes">
              </mat-form-field>
            </div>

            <div class="action-bar">
              <button mat-raised-button color="primary" (click)="loadMebnTheory()" [disabled]="mebnLoading">
                <mat-icon>account_tree</mat-icon>
                Load MTheory Structure
              </button>
              <button mat-stroked-button color="primary" (click)="runMebnQuery()" [disabled]="mebnQueryLoading">
                <mat-icon>play_arrow</mat-icon>
                {{ mebnEntityType.trim() ? 'Query by Entity Type' : 'Run MEBN Inference' }}
              </button>
              <mat-spinner *ngIf="mebnLoading || mebnQueryLoading" diameter="20"></mat-spinner>
            </div>

            <div *ngIf="mebnError" class="error-banner" role="alert">
              <mat-icon>error_outline</mat-icon>
              <span>{{ mebnError }}</span>
            </div>

            <!-- MTheory Fragments -->
            <div *ngIf="mebnTheory" class="section-block">
              <div class="section-title">
                <span>MTheory: <strong>{{ mebnTheory.name || 'Graph MTheory' }}</strong></span>
                <span class="count-pill">{{ mebnTheory.fragments.length }} MFrags</span>
              </div>

              <div *ngIf="mebnTheory.fragments.length === 0" class="empty-hint">
                No MEBN fragments generated for this scope yet. Run a crawl or provide seed node IDs.
              </div>

              <div class="mfrag-grid" *ngIf="mebnTheory.fragments.length > 0">
                <mat-expansion-panel *ngFor="let frag of mebnTheory.fragments; let idx = index" [expanded]="idx < 2">
                  <mat-expansion-panel-header>
                    <mat-panel-title>
                      <mat-icon class="panel-icon">hub</mat-icon>
                      {{ frag.name }}
                    </mat-panel-title>
                    <mat-panel-description>
                      {{ frag.residentNodes.length }} resident · {{ frag.inputNodes.length }} input · {{ frag.edges.length }} edges
                    </mat-panel-description>
                  </mat-expansion-panel-header>

                  <app-mfrag-diagram [fragment]="frag"></app-mfrag-diagram>

                  <div class="frag-meta" *ngIf="frag.contexts.length > 0">
                    <span class="meta-label">Context constraints:</span>
                    <span class="ctx-chip" *ngFor="let ctx of frag.contexts">{{ ctx }}</span>
                  </div>
                </mat-expansion-panel>
              </div>
            </div>

            <!-- MEBN Inference Results -->
            <div *ngIf="mebnResult" class="section-block">
              <div class="section-title">
                <span>MEBN Posteriors</span>
                <span class="count-pill">{{ mebnRows.length }} variables · {{ mebnResult.computationTimeMs }} ms</span>
              </div>

              <table class="results-table" *ngIf="mebnRows.length > 0">
                <thead>
                  <tr>
                    <th>Variable / Entity</th>
                    <th>MFrag / Role</th>
                    <th>Entity Type</th>
                    <th class="num">Prior</th>
                    <th class="num">Posterior</th>
                    <th class="num">Delta</th>
                  </tr>
                </thead>
                <tbody>
                  <tr *ngFor="let row of mebnRows">
                    <td>
                      <div class="primary-cell">{{ row.label }}</div>
                      <div class="secondary-cell" *ngIf="row.label !== row.variable">{{ row.variable }}</div>
                    </td>
                    <td>
                      <span class="badge badge-mfrag" *ngIf="row.meta?.mfragName">{{ row.meta?.mfragName }}</span>
                      <span class="badge badge-role" *ngIf="row.meta?.nodeRole">{{ row.meta?.nodeRole }}</span>
                    </td>
                    <td>{{ row.meta?.entityType || '—' }}</td>
                    <td class="num">{{ (row.prior * 100) | number:'1.1-1' }}%</td>
                    <td class="num strong">{{ (row.posterior * 100) | number:'1.1-1' }}%</td>
                    <td class="num" [class.delta-pos]="row.delta > 0.005" [class.delta-neg]="row.delta < -0.005">
                      {{ row.delta >= 0 ? '+' : '' }}{{ (row.delta * 100) | number:'1.1-1' }}%
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </mat-tab>

        <!-- ── PSL TAB ────────────────────────────────────────────────────── -->
        <mat-tab label="PSL Soft-Logic Workbench">
          <div class="tab-body">
            <div class="legend-box">
              <mat-icon>menu_book</mat-icon>
              <div>
                <strong>PSL Predicate Legend:</strong>
                <code>State(X)</code> = continuous soft truth in [0, 1] for entity X ·
                <code>Link(X, Y)</code> = weighted graph edge support ·
                <code>Prior(X)</code> = structural/empirical base prior ·
                Rules use syntax <code>weight: Body1 &amp; Body2 -&gt; Head</code> (one per line).
              </div>
            </div>

            <div class="controls-row">
              <mat-form-field appearance="outline" class="field-grow">
                <mat-label>Seed Node IDs (optional, comma-separated)</mat-label>
                <input matInput [(ngModel)]="pslSeedInput" placeholder="Leave blank for default graph scope or enter node IDs">
              </mat-form-field>
              <mat-form-field appearance="outline" class="field-grow">
                <mat-label>Soft Evidence (optional, e.g. node_1=0.95, node_2=0.1)</mat-label>
                <input matInput [(ngModel)]="pslEvidenceInput" placeholder="atomOrNodeId=truthIn01, ...">
              </mat-form-field>
            </div>

            <mat-form-field appearance="outline" class="full-width">
              <mat-label>Custom PSL Rules (optional — leave blank to run default causal-propagation program)</mat-label>
              <textarea matInput rows="4" [(ngModel)]="pslRulesInput"
                        placeholder="1.0: State(X) &amp; Link(X, Y) -&gt; State(Y)&#10;0.5: Prior(X) -&gt; State(X)"></textarea>
            </mat-form-field>

            <div class="action-bar">
              <button mat-raised-button color="primary" (click)="runPslInference()" [disabled]="pslLoading">
                <mat-icon>functions</mat-icon>
                {{ hasCustomPslRules ? 'Run Custom PSL Rules' : 'Run Default PSL Inference' }}
              </button>
              <button mat-stroked-button (click)="loadPslStats()" [disabled]="pslLoading">
                <mat-icon>analytics</mat-icon>
                Program Stats
              </button>
              <mat-spinner *ngIf="pslLoading" diameter="20"></mat-spinner>
            </div>

            <div *ngIf="pslError" class="error-banner" role="alert">
              <mat-icon>error_outline</mat-icon>
              <span>{{ pslError }}</span>
            </div>

            <!-- PSL Program Stats -->
            <div *ngIf="pslStatsEntries.length > 0" class="stats-strip">
              <div class="stat-card" *ngFor="let stat of pslStatsEntries">
                <span class="stat-key">{{ stat.key }}</span>
                <span class="stat-val">{{ stat.value }}</span>
              </div>
            </div>

            <!-- PSL Results -->
            <div *ngIf="pslResult" class="section-block">
              <div class="section-title">
                <span>Inferred Soft-Truth Values</span>
                <span class="count-pill">{{ pslRows.length }} target atoms · {{ pslResult.computationTimeMs }} ms</span>
              </div>

              <table class="results-table" *ngIf="pslRows.length > 0">
                <thead>
                  <tr>
                    <th>Atom / Entity</th>
                    <th class="num">Prior</th>
                    <th class="num">Soft Truth</th>
                    <th class="num">Delta</th>
                    <th>Status</th>
                  </tr>
                </thead>
                <tbody>
                  <tr *ngFor="let row of pslRows">
                    <td>
                      <div class="primary-cell">{{ row.label }}</div>
                      <div class="secondary-cell" *ngIf="row.label !== row.atom">{{ row.atom }}</div>
                    </td>
                    <td class="num">{{ row.prior | number:'1.3-3' }}</td>
                    <td class="num strong">
                      <div class="truth-cell">
                        <span class="truth-bar"><span class="truth-fill" [style.width.%]="row.inferred * 100"></span></span>
                        <span>{{ row.inferred | number:'1.3-3' }}</span>
                      </div>
                    </td>
                    <td class="num" [class.delta-pos]="row.delta > 0.005" [class.delta-neg]="row.delta < -0.005">
                      {{ row.delta >= 0 ? '+' : '' }}{{ row.delta | number:'1.3-3' }}
                    </td>
                    <td>
                      <span class="badge" [class.badge-observed]="row.observed" [class.badge-inferred]="!row.observed">
                        {{ row.observed ? 'Observed' : 'Inferred' }}
                      </span>
                    </td>
                  </tr>
                </tbody>
              </table>

              <div *ngIf="pslResult.rules.length > 0" class="sub-block">
                <h4>Weighted PSL Rules ({{ pslResult.rules.length }})</h4>
                <pre class="code-list">{{ pslResult.rules.join('\n') }}</pre>
              </div>

              <div *ngIf="pslResult.topViolations.length > 0" class="sub-block">
                <h4>Top Ground-Rule Violations (Distance to Satisfaction)</h4>
                <ul class="violation-list">
                  <li *ngFor="let v of pslResult.topViolations">{{ v }}</li>
                </ul>
              </div>
            </div>
          </div>
        </mat-tab>
      </mat-tab-group>
    </div>
  `,
  styles: [`
    .prob-workbench { padding: 12px 4px; }
    .workbench-header h3 { margin: 0 0 4px; font-size: 16px; }
    .subtitle { margin: 0 0 12px; font-size: 12px; color: var(--text-secondary, #6b7280); }
    .tab-body { padding: 14px 4px; display: flex; flex-direction: column; gap: 12px; }
    .controls-row { display: flex; flex-wrap: wrap; gap: 10px; align-items: flex-start; }
    .field-grow { flex: 1 1 240px; }
    .field-medium { flex: 0 1 200px; }
    .field-small { flex: 0 0 100px; }
    .full-width { width: 100%; }
    .action-bar { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
    .legend-box {
      display: flex; gap: 10px; align-items: flex-start;
      padding: 10px 12px; border-radius: 6px;
      background: rgba(102, 126, 234, 0.08);
      border: 1px solid rgba(102, 126, 234, 0.2);
      font-size: 12px; line-height: 1.5;
    }
    .legend-box code { background: rgba(0,0,0,0.06); padding: 1px 4px; border-radius: 3px; font-size: 11px; }
    .error-banner {
      display: flex; align-items: center; gap: 8px;
      padding: 8px 12px; border-radius: 6px;
      background: rgba(239, 68, 68, 0.1); color: #b91c1c; font-size: 12px;
    }
    .section-block { display: flex; flex-direction: column; gap: 8px; margin-top: 4px; }
    .section-title { display: flex; align-items: center; justify-content: space-between; font-size: 13px; font-weight: 600; }
    .count-pill { font-size: 11px; font-weight: 500; padding: 2px 8px; border-radius: 12px; background: rgba(102,126,234,0.12); color: #4338ca; }
    .mfrag-grid { display: flex; flex-direction: column; gap: 8px; }
    .panel-icon { font-size: 16px; width: 16px; height: 16px; margin-right: 6px; }
    .frag-meta { display: flex; flex-wrap: wrap; gap: 6px; align-items: center; margin-top: 8px; font-size: 11px; }
    .meta-label { font-weight: 600; color: var(--text-secondary, #6b7280); }
    .ctx-chip { padding: 2px 6px; border-radius: 4px; background: rgba(16,185,129,0.12); color: #047857; font-family: monospace; }
    .stats-strip { display: flex; flex-wrap: wrap; gap: 8px; }
    .stat-card { padding: 6px 10px; border-radius: 6px; border: 1px solid var(--border-color, #e5e7eb); background: var(--bg-card, #f9fafb); display: flex; flex-direction: column; min-width: 110px; }
    .stat-key { font-size: 10px; text-transform: uppercase; color: var(--text-secondary, #6b7280); }
    .stat-val { font-size: 13px; font-weight: 600; }
    .results-table { width: 100%; border-collapse: collapse; font-size: 12px; }
    .results-table th, .results-table td { text-align: left; padding: 6px 8px; border-bottom: 1px solid var(--border-color, #e5e7eb); }
    .results-table th.num, .results-table td.num { text-align: right; }
    .primary-cell { font-weight: 500; }
    .secondary-cell { font-size: 11px; color: var(--text-secondary, #6b7280); font-family: monospace; }
    .strong { font-weight: 600; }
    .delta-pos { color: #059669; }
    .delta-neg { color: #dc2626; }
    .truth-cell { display: inline-flex; align-items: center; gap: 8px; }
    .truth-bar { width: 64px; height: 6px; border-radius: 3px; background: rgba(0,0,0,0.08); overflow: hidden; display: inline-block; }
    .truth-fill { display: block; height: 100%; background: #667eea; }
    .badge { display: inline-block; padding: 1px 6px; border-radius: 4px; font-size: 10px; font-weight: 600; margin-right: 4px; }
    .badge-mfrag { background: rgba(99,102,241,0.12); color: #4338ca; }
    .badge-role { background: rgba(16,185,129,0.12); color: #047857; }
    .badge-observed { background: rgba(245,158,11,0.15); color: #b45309; }
    .badge-inferred { background: rgba(59,130,246,0.12); color: #1d4ed8; }
    .sub-block h4 { margin: 10px 0 6px; font-size: 12px; text-transform: uppercase; letter-spacing: 0.4px; color: var(--text-secondary, #6b7280); }
    .code-list { margin: 0; padding: 8px 10px; border-radius: 6px; background: var(--bg-card, #f8f9fa); border: 1px solid var(--border-color, #e5e7eb); font-size: 11px; overflow-x: auto; }
    .violation-list { margin: 0; padding-left: 18px; font-size: 11px; font-family: monospace; }
    .empty-hint { font-size: 12px; color: var(--text-secondary, #6b7280); padding: 10px 0; }
  `]
})
export class ProbabilisticReasoningPanelComponent implements OnInit, OnChanges {
  @Input() factSheetId: number | null = null;
  @Input() seedNodeId: string | null = null;

  maxDepth = 3;
  maxNodes = 100;

  // MEBN state
  mebnSeedInput = '';
  mebnEntityType = '';
  mebnLoading = false;
  mebnQueryLoading = false;
  mebnError = '';
  mebnTheory: MTheoryStructure | null = null;
  mebnResult: BayesianInferenceResult | null = null;
  mebnRows: MebnPosteriorRow[] = [];

  // PSL state
  pslSeedInput = '';
  pslEvidenceInput = '';
  pslRulesInput = '';
  pslLoading = false;
  pslError = '';
  pslResult: PslInferenceResult | null = null;
  pslRows: PslTruthRow[] = [];
  pslStatsEntries: { key: string; value: string }[] = [];

  constructor(
    private readonly bayesianService: BayesianService,
    private readonly pslService: PslService
  ) {}

  ngOnInit(): void {
    if (this.seedNodeId) {
      this.mebnSeedInput = this.seedNodeId;
      this.pslSeedInput = this.seedNodeId;
    }
    this.loadMebnTheory();
  }

  ngOnChanges(changes: SimpleChanges): void {
    if (changes['seedNodeId'] && this.seedNodeId) {
      this.mebnSeedInput = this.seedNodeId;
      this.pslSeedInput = this.seedNodeId;
    }
    if (changes['factSheetId'] && !changes['factSheetId'].firstChange) {
      this.loadMebnTheory();
    }
  }

  get hasCustomPslRules(): boolean {
    return this.parseLines(this.pslRulesInput).length > 0;
  }

  loadMebnTheory(): void {
    this.mebnLoading = true;
    this.mebnError = '';
    const seeds = this.parseSeeds(this.mebnSeedInput);
    this.bayesianService.mebnTheory(seeds[0] ?? null, this.maxDepth, this.maxNodes).subscribe({
      next: theory => {
        this.mebnTheory = theory;
        this.mebnLoading = false;
      },
      error: err => {
        this.mebnError = err?.error?.error || err?.message || 'Failed to load MEBN theory structure.';
        this.mebnLoading = false;
      }
    });
  }

  runMebnQuery(): void {
    this.mebnQueryLoading = true;
    this.mebnError = '';
    const seeds = this.parseSeeds(this.mebnSeedInput);
    const entityType = this.mebnEntityType.trim();
    const obs$ = entityType
      ? this.bayesianService.queryMebnByType({
          seedNodeIds: seeds,
          entityType,
          maxDepth: this.maxDepth,
          maxNodes: this.maxNodes
        })
      : this.bayesianService.queryMebn({
          seedNodeIds: seeds,
          maxDepth: this.maxDepth,
          maxNodes: this.maxNodes
        });

    obs$.subscribe({
      next: res => {
        this.mebnResult = res;
        this.mebnRows = this.buildMebnRows(res);
        this.mebnQueryLoading = false;
      },
      error: err => {
        this.mebnError = err?.error?.error || err?.message || 'MEBN query failed.';
        this.mebnQueryLoading = false;
      }
    });
  }

  loadPslStats(): void {
    this.pslLoading = true;
    this.pslError = '';
    const seeds = this.parseSeeds(this.pslSeedInput);
    this.pslService.stats(seeds[0] ?? null, this.maxDepth, this.maxNodes).subscribe({
      next: stats => {
        this.pslStatsEntries = this.formatStats(stats);
        this.pslLoading = false;
      },
      error: err => {
        this.pslError = err?.error?.error || err?.message || 'Failed to load PSL program statistics.';
        this.pslLoading = false;
      }
    });
  }

  runPslInference(): void {
    this.pslLoading = true;
    this.pslError = '';
    const seeds = this.parseSeeds(this.pslSeedInput);
    const evidence = this.parseEvidence(this.pslEvidenceInput);
    const rules = this.parseLines(this.pslRulesInput);

    const obs$ = rules.length > 0
      ? this.pslService.inferWithRules({
          seedNodeIds: seeds,
          rules,
          evidence,
          maxDepth: this.maxDepth,
          maxNodes: this.maxNodes
        })
      : this.pslService.infer({
          seedNodeIds: seeds,
          evidence,
          maxDepth: this.maxDepth,
          maxNodes: this.maxNodes
        });

    obs$.subscribe({
      next: res => {
        this.pslResult = res;
        this.pslRows = this.buildPslRows(res);
        this.pslStatsEntries = this.formatStats(res.stats || {});
        this.pslLoading = false;
      },
      error: err => {
        this.pslError = err?.error?.error || err?.message || 'PSL inference failed.';
        this.pslLoading = false;
      }
    });
  }

  parseSeeds(raw: string): string[] {
    return (raw || '')
      .split(',')
      .map(s => s.trim())
      .filter(Boolean);
  }

  parseLines(raw: string): string[] {
    return (raw || '')
      .split(/\r?\n/)
      .map(s => s.trim())
      .filter(Boolean);
  }

  parseEvidence(raw: string): Record<string, number> {
    const out: Record<string, number> = {};
    for (const token of (raw || '').split(',')) {
      const idx = token.indexOf('=');
      if (idx <= 0) continue;
      const key = token.slice(0, idx).trim();
      const val = Number(token.slice(idx + 1).trim());
      if (key && Number.isFinite(val)) {
        out[key] = Math.max(0, Math.min(1, val));
      }
    }
    return out;
  }

  private buildMebnRows(res: BayesianInferenceResult): MebnPosteriorRow[] {
    const posteriors = res.posteriors || {};
    const priors = res.priors || {};
    const titles = res.variableToTitle || {};
    const nodeIds = res.variableToNodeId || {};
    const metas = res.variableToMebnMeta || {};
    return Object.entries(posteriors)
      .map(([variable, posterior]) => {
        const prior = priors[variable] ?? 0.5;
        return {
          variable,
          label: titles[variable] || variable,
          nodeId: nodeIds[variable],
          posterior,
          prior,
          delta: posterior - prior,
          meta: metas[variable]
        };
      })
      .sort((a, b) => b.posterior - a.posterior);
  }

  private buildPslRows(res: PslInferenceResult): PslTruthRow[] {
    const inferred = res.inferredTruth || {};
    const observed = res.observedTruth || {};
    const priors = res.priors || {};
    const titles = res.atomToTitle || {};
    const nodeIds = res.atomToNodeId || {};
    return Object.entries(inferred)
      .map(([atom, val]) => {
        const prior = priors[atom] ?? 0.5;
        return {
          atom,
          label: titles[atom] || atom,
          nodeId: nodeIds[atom],
          inferred: val,
          prior,
          delta: val - prior,
          observed: Object.prototype.hasOwnProperty.call(observed, atom)
        };
      })
      .sort((a, b) => b.inferred - a.inferred);
  }

  private formatStats(stats: Record<string, any>): { key: string; value: string }[] {
    return Object.entries(stats || {})
      .filter(([, value]) => value !== null && value !== undefined && typeof value !== 'object')
      .map(([key, value]) => ({ key, value: String(value) }));
  }
}

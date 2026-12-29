/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Component, Input, OnChanges, SimpleChanges, OnDestroy } from '@angular/core';
import { CommonModule } from '@angular/common';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { SourceCitationComponent } from '../source-citation/source-citation.component';
import { MatExpansionModule } from '@angular/material/expansion';
import { MatChipsModule } from '@angular/material/chips';
import { MatIconModule } from '@angular/material/icon';
import { MatTooltipModule } from '@angular/material/tooltip';
import {
  ReasoningTrailDto,
  DerivationTreeNodeDto,
  ConfidenceBreakdownDto,
  EntailmentRecordDto,
  StrengthBand,
  confidenceToStrengthBand
} from '../../services/kb-grounding.service';
import { getRuntimeContextualIntelligenceUrl } from '../../services/config.service';
import { siblingUrlForBrowser } from '../../services/service-endpoint-routing';
import { StrengthBadgeComponent } from '../strength-badge/strength-badge.component';

interface BreakdownSegment {
  label: string;
  value: number;
  pct: number;
  color: string;
}

@Component({
  selector: 'app-reasoning-trail',
  standalone: true,
  imports: [
    CommonModule,
    MatProgressSpinnerModule,
    MatExpansionModule,
    MatChipsModule,
    MatIconModule,
    MatTooltipModule,
    StrengthBadgeComponent,
    SourceCitationComponent
  ],
  template: `
    <div class="reasoning-trail" [class.compact]="effectiveMode === 'compact'" [class.full]="effectiveMode === 'full'">
      <!-- Loading state -->
      <div *ngIf="loading" class="trail-loading">
        <mat-spinner diameter="20"></mat-spinner>
        <span>Loading reasoning trail...</span>
      </div>

      <!-- Empty state -->
      <div *ngIf="!loading && !trail" class="trail-empty">
        <mat-icon>psychology</mat-icon>
        <span>No reasoning trail loaded. Click "Why?" to explain.</span>
      </div>

      <!-- Trail content -->
      <ng-container *ngIf="!loading && trail">
        <!-- Stale notice: shown when a mutation occurred after this trace was computed -->
        <div *ngIf="stale" class="stale-notice">
          <mat-chip class="stale-chip" disabled>
            <mat-icon>update</mat-icon>
            Trace may be stale — re-grounding pending
          </mat-chip>
        </div>

        <!-- How this conclusion was reached + expand toggle when in compact mode -->
        <div class="inference-mode-row" *ngIf="trail.inferenceMode || mode === 'compact' || contextualIntelligenceWorkspaceUrl">
          <span class="mode-badge" *ngIf="trail.inferenceMode"
                matTooltip="The reasoning method that produced this conclusion">
            <mat-icon style="font-size:15px;width:15px;height:15px;">psychology_alt</mat-icon>
            <strong>Method:</strong> {{ modeLabel(trail.inferenceMode) }}
          </span>
          <a *ngIf="contextualIntelligenceWorkspaceUrl"
             class="ci-workspace-link"
             [href]="contextualIntelligenceWorkspaceUrl"
             target="_blank"
             rel="noopener"
             matTooltip="Inspect graph, ontology, and entailments in Contextual Intelligence">
            Inspect in Contextual Intelligence ↗
          </a>
          <button *ngIf="mode === 'compact' && hasExpandableDetails"
                  type="button" class="expand-trace-btn"
                  (click)="expandedFull = !expandedFull">
            {{ expandedFull ? 'Less detail' : 'Full trace' }}
          </button>
        </div>

        <!-- Natural language summary -->
        <blockquote class="trail-summary" *ngIf="trail.naturalLanguageSummary">
          {{ trail.naturalLanguageSummary }}
        </blockquote>

        <!-- Confidence + band -->
        <div class="trail-confidence" *ngIf="trail.confidence !== undefined">
          <span class="conf-label">Confidence:</span>
          <span class="conf-value">{{ (trail.confidence * 100).toFixed(0) }}%</span>
          <app-strength-badge [band]="getBand(trail.confidence)"></app-strength-badge>
        </div>

        <!-- Confidence breakdown (precomputed in ngOnChanges, zero per-CD allocations) -->
        <div class="breakdown-block" *ngIf="effectiveMode === 'full' && computedBreakdownSegments.length">
          <span class="section-label" matTooltip="Each signal's share of the overall confidence">Signal breakdown</span>
          <div class="breakdown-bar">
            <div class="breakdown-segment" *ngFor="let seg of computedBreakdownSegments"
                 [style.width]="seg.pct + '%'"
                 [style.background]="seg.color"
                 [matTooltip]="seg.label + ': ' + (seg.value * 100).toFixed(0) + '%'">
            </div>
          </div>
          <div class="breakdown-legend">
            <span class="legend-item" *ngFor="let seg of computedBreakdownSegments">
              <span class="legend-swatch" [style.background]="seg.color"></span>
              {{ seg.label }} · {{ (seg.value * 100).toFixed(0) }}%
            </span>
          </div>
        </div>

        <!-- Derivation tree (collapsible, shows fired rule visibly on every step) -->
        <mat-expansion-panel class="derivation-panel" *ngIf="trail.derivationTree">
          <mat-expansion-panel-header>
            <mat-panel-title>
              <mat-icon class="panel-icon">account_tree</mat-icon>
              Derivation Tree
            </mat-panel-title>
          </mat-expansion-panel-header>
          <div class="derivation-tree">
            <ng-container *ngTemplateOutlet="treeNode; context: { node: trail.derivationTree, depth: 0 }"></ng-container>
          </div>
        </mat-expansion-panel>

        <!-- Entailment decisions (PSL / MEBN / FOL records with supporting findings, activated rules & near-miss rules) -->
        <mat-expansion-panel class="derivation-panel" *ngIf="trail.entailments?.length" [expanded]="effectiveMode === 'full'">
          <mat-expansion-panel-header>
            <mat-panel-title>
              <mat-icon class="panel-icon">rule</mat-icon>
              Entailment Decisions ({{ trail.entailments!.length }})
            </mat-panel-title>
          </mat-expansion-panel-header>
          <div class="entailment-record-list">
            <div class="entailment-record" *ngFor="let rec of trail.entailments">
              <div class="entailment-record-head">
                <span class="entailment-key">{{ entailmentConclusion(rec) }}</span>
                <span class="entailment-score" *ngIf="entailmentConfidence(rec) != null">
                  {{ (entailmentConfidence(rec)! * 100) | number:'1.0-0' }}%
                </span>
              </div>
              <div class="entailment-sub" *ngIf="entailmentRules(rec).length">
                <span class="entailment-sub-label">Fired:</span>
                <span class="entailment-rule-pill" *ngFor="let r of entailmentRules(rec)">{{ r }}</span>
              </div>
              <div class="entailment-sub" *ngIf="rec.supportingFindingKeys?.length">
                <span class="entailment-sub-label">Supported by:</span>
                <span class="entailment-finding-chip" *ngFor="let f of rec.supportingFindingKeys">{{ f }}</span>
              </div>
              <div class="entailment-sub near-miss" *ngIf="rec.nearMissRules?.length">
                <span class="entailment-sub-label">Almost fired:</span>
                <span class="entailment-nearmiss-pill" *ngFor="let nm of rec.nearMissRules">{{ nm }}</span>
              </div>
            </div>
          </div>
        </mat-expansion-panel>

        <!-- Evidence chips -->
        <div class="evidence-section" *ngIf="trail.evidence && trail.evidence.length > 0">
          <span class="section-label">Evidence:</span>
          <mat-chip-set>
            <mat-chip *ngFor="let e of evidenceSlice" class="evidence-chip" [matTooltip]="e">
              {{ e.length > 40 ? (e | slice:0:40) + '...' : e }}
            </mat-chip>
          </mat-chip-set>
        </div>

        <!-- Activated rules -->
        <div class="rules-section" *ngIf="effectiveMode === 'full' && trail.activatedRules && trail.activatedRules.length > 0">
          <span class="section-label">Activated Rules ({{ trail.activatedRules.length }}):</span>
          <pre class="rules-code">{{ trail.activatedRules.join('\n') }}</pre>
        </div>

        <!-- Open trace gaps (why confidence is not higher / what evidence is missing) -->
        <div class="trace-gaps-section" *ngIf="effectiveMode === 'full' && trail.traceGaps?.length">
          <span class="section-label">Open Questions / Trace Gaps:</span>
          <ul class="trace-gaps-list">
            <li *ngFor="let gap of trail.traceGaps">
              <strong>{{ gap.question || gap.reason }}</strong>
              <span *ngIf="gap.question && gap.reason"> — {{ gap.reason }}</span>
            </li>
          </ul>
        </div>
      </ng-container>

      <!-- Tree node template (recursive) -->
      <ng-template #treeNode let-node="node" let-depth="depth">
        <div class="tree-node" [style.padding-left]="(depth * 16) + 'px'">
          <span class="tree-atom" [matTooltip]="node.atom + (node.rule ? ' | ' + node.rule : '')">{{ node.title || node.atom }}</span>
          <span class="tree-conf">[{{ (node.confidence * 100).toFixed(0) }}%]</span>
          <span class="tree-rule-pill" *ngIf="node.rule" [matTooltip]="node.rule">{{ node.rule }}</span>
          <app-source-citation *ngIf="node.source"
            [citation]="{ sourceName: node.source }"
            [compact]="true">
          </app-source-citation>
        </div>
        <ng-container *ngIf="node.children">
          <ng-container *ngFor="let child of node.children">
            <ng-container *ngTemplateOutlet="treeNode; context: { node: child, depth: depth + 1 }"></ng-container>
          </ng-container>
        </ng-container>
      </ng-template>
    </div>
  `,
  styleUrls: ['./reasoning-trail.component.css']
})
export class ReasoningTrailComponent implements OnChanges, OnDestroy {
  @Input() trail: ReasoningTrailDto | null = null;
  @Input() loading = false;
  @Input() mode: 'compact' | 'full' = 'compact';
  /** When true, shows a notice that this trace was computed before a pending re-ground completes. */
  @Input() stale = false;
  /** Optional explicit Contextual Intelligence URL override; falls back to detected ConfigService URL. */
  @Input() contextualIntelligenceUrl?: string;

  /** Allows expanding compact trails inline to inspect signal breakdown, activated rules, and gaps. */
  expandedFull = false;
  /** Precomputed breakdown segments to avoid re-allocating arrays on every Angular CD tick. */
  computedBreakdownSegments: BreakdownSegment[] = [];

  get contextualIntelligenceWorkspaceUrl(): string | null {
    const raw = (this.contextualIntelligenceUrl ?? getRuntimeContextualIntelligenceUrl() ?? '').trim();
    if (!raw) {
      return null;
    }
    const base = siblingUrlForBrowser(raw).replace(/\/+$/, '');
    if (typeof window !== 'undefined' && window.location && window.location.origin === base) {
      return null;
    }
    return `${base}/#/graph`;
  }

  get effectiveMode(): 'compact' | 'full' {
    return this.expandedFull ? 'full' : this.mode;
  }

  get hasExpandableDetails(): boolean {
    if (!this.trail) return false;
    return this.computedBreakdownSegments.length > 0
      || (this.trail.activatedRules?.length ?? 0) > 0
      || (this.trail.traceGaps?.length ?? 0) > 0;
  }

  ngOnChanges(changes: SimpleChanges): void {
    if (changes['trail']) {
      this.expandedFull = false;
      this.computedBreakdownSegments = this.trail?.breakdown
        ? this.breakdownSegments(this.trail.breakdown)
        : [];
    }
  }

  ngOnDestroy(): void {}

  getBand(confidence: number): StrengthBand {
    return confidenceToStrengthBand(confidence);
  }

  /** Human-readable label for the reasoning method that produced this trail. */
  modeLabel(mode: string | undefined | null): string {
    switch ((mode || '').toUpperCase()) {
      case 'GROUNDING': return 'Rule-based grounding';
      case 'HYBRID': return 'Hybrid (structure + meaning)';
      case 'CAUSAL': return 'Causal attribution';
      case 'PSL': return 'PSL soft logic';
      case 'MEBN': return 'Bayesian network (MEBN)';
      case 'OWL': return 'OWL 2 RL ontology reasoning';
      case 'FUSED': return 'Multi-modal fused reasoning';
      default: return mode || '';
    }
  }

  entailmentConclusion(rec: EntailmentRecordDto): string {
    return rec.groundedRvOrAtomKey || rec.conclusion || '';
  }

  entailmentConfidence(rec: EntailmentRecordDto): number | null {
    if (typeof rec.posterior === 'number' && Number.isFinite(rec.posterior)) return rec.posterior;
    if (typeof rec.confidence === 'number' && Number.isFinite(rec.confidence)) return rec.confidence;
    return null;
  }

  entailmentRules(rec: EntailmentRecordDto): string[] {
    if (rec.activatedRules?.length) return rec.activatedRules;
    return rec.rule ? [rec.rule] : [];
  }

  get evidenceSlice(): string[] {
    if (!this.trail?.evidence) return [];
    return this.effectiveMode === 'compact' ? this.trail.evidence.slice(0, 5) : this.trail.evidence.slice(0, 20);
  }

  breakdownSegments(bd: ConfidenceBreakdownDto): BreakdownSegment[] {
    const entries = [
      { label: 'PSL', value: bd.pslScore ?? 0, color: '#3498db' },
      { label: 'MEBN', value: bd.mebnScore ?? 0, color: '#9b59b6' },
      { label: 'Embedding', value: bd.embeddingScore ?? 0, color: '#2ecc71' },
      { label: 'Grounding', value: bd.groundingScore ?? 0, color: '#f39c12' },
    ].filter(s => s.value > 0);
    const total = entries.reduce((s, e) => s + e.value, 0) || 1;
    return entries.map(e => ({ ...e, pct: (e.value / total) * 100 }));
  }
}

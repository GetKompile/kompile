/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Component, Input, OnChanges, OnDestroy, OnInit, Optional, SimpleChanges } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { Router } from '@angular/router';
import { Subject, Subscription, debounceTime, takeUntil } from 'rxjs';
import { MatTabsModule } from '@angular/material/tabs';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { MatSelectModule } from '@angular/material/select';
import { MatChipsModule } from '@angular/material/chips';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatExpansionModule } from '@angular/material/expansion';
import { MatTooltipModule } from '@angular/material/tooltip';
import { BayesianService, MebnFragment, MTheoryStructure } from '../../services/bayesian.service';
import { PslInferenceResult, PslService } from '../../services/psl.service';
import { GraphCatalogService, GraphCatalogSnapshot } from '../../services/graph-catalog.service';
import {
  GraphOntologyService,
  OwlReasoningStatus,
  TypedEntityMatch
} from '../../services/graph-ontology.service';
import { KgraphActivationService } from '../../services/kgraph-activation.service';
import {
  FusedExplainResponse,
  KbGroundingService,
  LearnedCausalEdgeWeight,
  ReasoningTrailDto,
  UnifiedExplainResponse
} from '../../services/kb-grounding.service';
import { GraphNode } from '../../models/graph-models';
import {
  BayesianInferenceResult,
  InferenceStep,
  MebnVariableMeta,
  MpeResult,
  SensitivityResult
} from '../../models/attribution-models';
import { MfragDiagramComponent } from '../graph-visualizer/mfrag-diagram.component';
import { ReasoningTrailComponent } from '../reasoning-trail/reasoning-trail.component';

interface PslRulePreset {
  name: string;
  description: string;
  rules: string;
}

const PSL_RULE_PRESETS: PslRulePreset[] = [
  {
    name: 'Causal Propagation',
    description: 'Propagates fuzzy truth smoothly along directed graph links blended with base priors.',
    rules: '1.0: State(X) & Link(X, Y) -> State(Y)\n0.5: Prior(X) -> State(X)'
  },
  {
    name: 'Fuzzy Type & Neighbor Blend',
    description: 'Combines uncertain entity priors with bidirectional neighbor agreement in [0, 1].',
    rules: '1.0: Prior(X) -> State(X)\n0.8: State(X) & Link(X, Y) -> State(Y)\n0.6: State(Y) & Link(X, Y) -> State(X)'
  },
  {
    name: 'Strong Evidence Anchor',
    description: 'Heavily weights pinned evidence & priors while allowing gentle 1-hop soft propagation.',
    rules: '1.5: Prior(X) -> State(X)\n0.7: State(X) & Link(X, Y) -> State(Y)'
  },
  {
    name: 'Transitive Support',
    description: 'Reinforces entities supported across 2-hop chains (X -> Y -> Z).',
    rules: '1.0: State(X) & Link(X, Y) -> State(Y)\n0.7: Link(X, Y) & Link(Y, Z) & State(X) -> State(Z)\n0.4: Prior(X) -> State(X)'
  }
];

interface EntityTypeCard {
  type: string;
  count: number;
  parentType?: string;
  fuzzyCount: number;
}

interface SelectedSeedChip {
  nodeId: string;
  label: string;
  type: string;
}

interface MebnEvidenceItem {
  key: string;
  label: string;
  value: 0 | 1;
}

interface PslEvidenceItem {
  nodeId: string;
  label: string;
  value: number;
}

interface MebnPosteriorRow {
  variable: string;
  label: string;
  nodeId?: string;
  posterior: number;
  prior: number;
  delta: number;
  observed: boolean;
  observedValue?: number;
  fuzzyTypeLabel?: string;
  fuzzyTypeDegree?: number;
  meta?: MebnVariableMeta;
}

interface ScenarioRow {
  nodeId: string;
  label: string;
  assignedTrue: boolean;
  posterior: number;
  prior: number;
}

interface SensitivityDriverRow {
  nodeId: string;
  label: string;
  impact: number;
  prior: number;
}

interface PslTruthRow {
  atom: string;
  label: string;
  nodeId?: string;
  inferred: number;
  prior: number;
  delta: number;
  observed: boolean;
  band: 'High' | 'Moderate' | 'Uncertain' | 'Low';
}

interface LearnedRuleWeightRow {
  rule: string;
  weight: number;
}

const STAT_LABELS: Record<string, string> = {
  nodes: 'Graph Entities',
  atoms: 'Total Atoms',
  targets: 'Target Variables',
  observed: 'Observed Evidence',
  rules: 'Active Rules',
  groundRules: 'Grounded Rules',
  converged: 'Converged',
  iterations: 'Solver Iterations',
  objective: 'Objective Loss'
};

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
    MatSelectModule,
    MatChipsModule,
    MatProgressSpinnerModule,
    MatExpansionModule,
    MatTooltipModule,
    MfragDiagramComponent,
    ReasoningTrailComponent
  ],
  template: `
    <div class="prob-workbench">
      <!-- ── Header & 3-Layer Graph Addon Status Strip ── -->
      <div class="workbench-header">
        <div>
          <h3>Typed Probabilistic Causal Inference &amp; Fuzzy Logic</h3>
          <p class="subtitle">
            Layered on top of your graph's entities, types, and relations — compute typed causal beliefs with first-order logic,
            propagate continuous 0–1 fuzzy rules, and inspect unified reasoning traces.
          </p>
        </div>
        <button mat-stroked-button type="button" (click)="showGuide = !showGuide">
          <mat-icon>help_outline</mat-icon>
          {{ showGuide ? 'Hide Guide' : 'How This Layers onto Your Graph' }}
        </button>
      </div>

      <!-- 3-Layer Graph Addon Inventory Strip -->
      <div class="inventory-strip">
        <span class="layer-tag">Base Graph</span>
        <div class="inv-pill" matTooltip="Indexed entities in the active graph">
          <mat-icon>hub</mat-icon>
          <span><strong>{{ catalog?.totalNodes || 0 | number }}</strong> entities</span>
        </div>
        <div class="inv-pill" matTooltip="Directed relationships connecting entities">
          <mat-icon>timeline</mat-icon>
          <span><strong>{{ catalog?.totalEdges || 0 | number }}</strong> links</span>
        </div>
        <div class="inv-pill" matTooltip="Entity types discovered from the graph and active ontology schema">
          <mat-icon>category</mat-icon>
          <span><strong>{{ entityTypeCards.length }}</strong> types</span>
        </div>
        <div class="inv-pill inv-fuzzy" *ngIf="fuzzyTypeCount > 0"
             matTooltip="Graded (partial-confidence, &lt; 100%) fuzzy type memberships inferred in this graph">
          <mat-icon>blur_on</mat-icon>
          <span><strong>{{ fuzzyTypeCount }}</strong> fuzzy type links</span>
        </div>

        <mat-icon class="layer-arrow">chevron_right</mat-icon>
        <span class="layer-tag addon">Reasoning Addon</span>
        <div class="inv-pill" matTooltip="Typed first-order causal templates built automatically from your graph">
          <mat-icon>account_tree</mat-icon>
          <span><strong>{{ mebnTheory?.fragments?.length || 0 }}</strong> causal templates</span>
        </div>
        <div class="inv-pill" matTooltip="Grounded continuous 0–1 fuzzy rule instances ready for inference">
          <mat-icon>functions</mat-icon>
          <span><strong>{{ pslGroundRuleCount }}</strong> fuzzy rule instances</span>
        </div>
        <div class="inv-pill" [class.inv-learned]="learnedCausalWeights.length > 0 || learnedRuleWeights.length > 0"
             matTooltip="Whether learned weights are persisted on top of base-graph priors">
          <mat-icon>{{ (learnedCausalWeights.length > 0 || learnedRuleWeights.length > 0) ? 'verified' : 'tune' }}</mat-icon>
          <span *ngIf="learnedCausalWeights.length > 0 || learnedRuleWeights.length > 0">
            <strong>{{ learnedCausalWeights.length }}</strong> causal · <strong>{{ learnedRuleWeights.length }}</strong> fuzzy learned weights
          </span>
          <span *ngIf="learnedCausalWeights.length === 0 && learnedRuleWeights.length === 0">
            Using base-graph priors
          </span>
        </div>

        <span class="auto-seed-badge" *ngIf="autoSeeded && parseSeeds(mebnSeedInput).length > 0"
              matTooltip="Automatically seeded from your most connected graph entities so results load right away">
          <mat-icon>auto_awesome</mat-icon> Auto-seeded ({{ parseSeeds(mebnSeedInput).length }})
        </span>
      </div>

      <!-- Empty Graph Notice -->
      <div class="empty-graph-banner" *ngIf="catalog && !catalog.loading && catalog.nodes.length === 0">
        <mat-icon>info_outline</mat-icon>
        <div>
          <strong>No entities in the active graph yet.</strong>
          Load a <code>.kgraph</code> archive from the <strong>Active Graph</strong> bar above, or run a demo in the
          <strong>Simulator</strong> tab, and the causal &amp; fuzzy reasoning layers will populate automatically from its types and links.
        </div>
      </div>

      <!-- Collapsible Plain-English Guide -->
      <div class="guide-grid" *ngIf="showGuide">
        <div class="guide-card">
          <div class="guide-title"><mat-icon>account_tree</mat-icon> 1. Typed Causal Inference (First-Order Logic)</div>
          <p>
            Adds a probabilistic causal layer onto your graph's <strong>Entity Types</strong> (including inherited and
            <strong>fuzzy / partial-confidence</strong> types) and links. Pin <strong>What-If</strong> observations,
            compute updated beliefs or the <strong>Most Likely Global Scenario</strong>, see <strong>What drives this?</strong>,
            and inspect the full <strong>Reasoning Trace</strong>.
          </p>
        </div>
        <div class="guide-card">
          <div class="guide-title"><mat-icon>blur_on</mat-icon> 2. Fuzzy Rule Propagation (Continuous 0–1 Logic)</div>
          <p>
            Adds smooth <strong>0.00–1.00 fuzzy truth</strong> propagation on top of graph links. Instead of binary True/False,
            pin partial confidence degrees on entities, apply weighted if-then rules, spot rule conflicts, and compare
            against all engines inside the <strong>Fused Reasoning Trace</strong>.
          </p>
        </div>
      </div>

      <mat-tab-group animationDuration="150ms">
        <!-- ══════════════════════════════════════════════════════════════════ -->
        <!-- TAB 1: TYPED CAUSAL INFERENCE (FIRST-ORDER LOGIC)                 -->
        <!-- ══════════════════════════════════════════════════════════════════ -->
        <mat-tab label="Typed Causal Inference (First-Order Logic)">
          <div class="tab-body">
            <!-- STEP 1: Entity Types, Fuzzy Membership & Focus Entities -->
            <div class="step-card">
              <div class="step-head">
                <span class="step-badge">Step 1</span>
                <div>
                  <h4>Explore Entity Types &amp; Fuzzy Membership</h4>
                  <p class="step-hint">Causal templates are grouped per Entity Type. Click any type to inspect its direct, inherited, and fuzzy (&lt;100%) members and run typed causal inference.</p>
                </div>
              </div>

              <div class="browser-row" *ngIf="entityTypeCards.length > 0">
                <div class="chip-wrap">
                  <button type="button"
                          class="var-chip"
                          [class.active]="!mebnEntityType.trim()"
                          (click)="selectMebnEntityType('')">
                    <span>All types</span>
                    <span class="chip-meta">{{ catalog?.totalNodes || 0 }}</span>
                  </button>
                  <button type="button"
                          class="var-chip"
                          *ngFor="let t of entityTypeCards.slice(0, 18)"
                          [class.active]="mebnEntityType.trim().toLowerCase() === t.type.toLowerCase()"
                          (click)="selectMebnEntityType(t.type)"
                          [matTooltip]="t.parentType ? (t.type + ' is a ' + t.parentType) : ('Run typed causal inference for ' + t.type)">
                    <span>{{ t.type }}</span>
                    <span class="chip-parent" *ngIf="t.parentType">is a {{ t.parentType }}</span>
                    <span class="chip-meta">{{ t.count }}</span>
                    <span class="chip-fuzzy" *ngIf="t.fuzzyCount > 0">{{ t.fuzzyCount }} fuzzy</span>
                  </button>
                </div>
              </div>

              <!-- Crisp + Fuzzy Members Preview for Selected Type -->
              <div class="type-members-box" *ngIf="mebnEntityType.trim() && (typeMembersLoading || selectedTypeMembers.length > 0)">
                <div class="type-members-head">
                  <span>
                    <strong>{{ mebnEntityType }}</strong> members (direct, inherited &amp; fuzzy membership degree):
                  </span>
                  <mat-spinner *ngIf="typeMembersLoading" diameter="14"></mat-spinner>
                </div>
                <div class="type-member-chips" *ngIf="selectedTypeMembers.length > 0">
                  <button type="button"
                          class="member-chip"
                          *ngFor="let m of selectedTypeMembers.slice(0, 16)"
                          [class.active]="isMebnSeedSelected(m.nodeId)"
                          [class.fuzzy-member]="m.confidence < 0.999"
                          (click)="toggleMebnSeedId(m.nodeId)"
                          [matTooltip]="'Click to toggle focus · Direct: ' + (m.directTypes.join(', ') || 'none') + (m.inheritedTypes.length ? ' · Inherited: ' + m.inheritedTypes.join(', ') : '')">
                    <span>{{ m.title || m.nodeId }}</span>
                    <span class="degree-pill" [class.fuzzy]="m.confidence < 0.999">
                      {{ (m.confidence * 100) | number:'1.0-0' }}%{{ m.confidence < 0.999 ? ' fuzzy' : '' }}
                    </span>
                  </button>
                </div>
              </div>

              <!-- Focus Entities + Instant What-If Pin -->
              <div class="browser-row" *ngIf="catalog && catalog.nodes.length > 0">
                <div class="browser-head">
                  <span class="browser-label">
                    Focus Entities ({{ filteredCatalogNodes.length }} of {{ catalog.nodes.length }})
                    <span class="active-filter-pill" *ngIf="mebnEntityType.trim()">
                      Type: {{ mebnEntityType }}
                      <button type="button" class="chip-x" (click)="selectMebnEntityType('')" aria-label="Clear entity type filter">×</button>
                    </span>
                    — click name to toggle scope or pin What-If True/False (updates automatically):
                  </span>
                  <input type="text"
                         class="var-search-input"
                         [(ngModel)]="varFilter"
                         (ngModelChange)="rebuildFilteredNodes()"
                         placeholder="Search entities by name or type…" />
                </div>
                <div class="psl-var-grid">
                  <div class="psl-var-pill" *ngFor="let n of filteredCatalogNodes.slice(0, 22)">
                    <button type="button"
                            class="psl-var-name"
                            [class.active]="isMebnSeedSelected(n.nodeId)"
                            (click)="toggleMebnSeed(n)"
                            [matTooltip]="'Toggle focus entity: ' + nodeLabel(n) + ' (' + nodeType(n) + ')'">
                      {{ nodeLabel(n) }}
                      <span class="chip-meta">{{ nodeType(n) }}</span>
                    </button>
                    <button type="button"
                            class="ev-btn ev-hi"
                            (click)="pinMebnEvidence(n.nodeId, nodeLabel(n), 1)"
                            matTooltip="Pin What-If observation: TRUE (100%) — auto-updates beliefs">
                      T
                    </button>
                    <button type="button"
                            class="ev-btn ev-lo"
                            (click)="pinMebnEvidence(n.nodeId, nodeLabel(n), 0)"
                            matTooltip="Pin What-If observation: FALSE (0%) — auto-updates beliefs">
                      F
                    </button>
                  </div>
                </div>
              </div>
            </div>

            <!-- STEP 2: What-If Observations & Run Controls -->
            <div class="step-card">
              <div class="step-head">
                <span class="step-badge">Step 2</span>
                <div>
                  <h4>What-If Observations &amp; Causal Inference</h4>
                  <p class="step-hint">Filters, focus entities, and What-If observations apply automatically. Solve for the single most likely global scenario or open Advanced to tune scope.</p>
                </div>
                <button mat-button type="button" class="adv-toggle" (click)="showMebnAdvanced = !showMebnAdvanced">
                  <mat-icon>{{ showMebnAdvanced ? 'expand_less' : 'tune' }}</mat-icon>
                  {{ showMebnAdvanced ? 'Hide Advanced' : 'Advanced' }}
                </button>
              </div>

              <!-- Pinned What-If Chips -->
              <div class="pinned-bar" *ngIf="mebnEvidenceItems.length > 0">
                <span class="browser-label">Pinned What-If Observations:</span>
                <span class="pinned-chip"
                      *ngFor="let ev of mebnEvidenceItems"
                      [class.ev-true]="ev.value === 1"
                      [class.ev-false]="ev.value === 0">
                  {{ ev.label }} = <strong>{{ ev.value === 1 ? 'TRUE' : 'FALSE' }}</strong>
                  <button type="button" class="chip-x" (click)="removeMebnEvidence(ev.key)" aria-label="Remove observation">×</button>
                </span>
                <button type="button" class="clear-link" (click)="clearMebnEvidence()">Clear all</button>
              </div>

              <!-- Collapsible Advanced Section (intuitive entity picker + automatic filters + MEBN engine reference) -->
              <div class="advanced-box" *ngIf="showMebnAdvanced">
                <div class="adv-header-bar">
                  <div class="engine-ref-note">
                    <mat-icon>code</mat-icon>
                    <span>
                      <strong>Underlying Engine:</strong> MEBN (Multi-Entity Bayesian Network — <em>MTheory</em> &amp; <em>MFrag</em> first-order causal templates, variable elimination, sensitivity, and MPE joint solver).
                    </span>
                  </div>
                  <div class="adv-header-toggles">
                    <button type="button"
                            class="mini-toggle-pill"
                            [class.active]="autoApplyFilters"
                            (click)="toggleAutoApply()"
                            matTooltip="Automatically re-run inference whenever filters, focus entities, or scope controls change">
                      <mat-icon>{{ autoApplyFilters ? 'bolt' : 'pause_circle_outline' }}</mat-icon>
                      Auto-apply: {{ autoApplyFilters ? 'ON' : 'OFF' }}
                    </button>
                    <button type="button"
                            class="mini-toggle-pill"
                            [class.active]="showRawIds"
                            (click)="showRawIds = !showRawIds"
                            matTooltip="Show underlying internal node IDs and raw variable keys for debugging">
                      <mat-icon>tag</mat-icon>
                      Raw IDs: {{ showRawIds ? 'ON' : 'OFF' }}
                    </button>
                  </div>
                </div>

                <!-- Human-Readable Focus Entity Picker (replaces raw comma-separated Node IDs) -->
                <div class="adv-picker-block">
                  <div class="adv-picker-head">
                    <span class="browser-label">
                      Active Focus Entities ({{ mebnSelectedSeedChips.length }})
                      <span class="chip-meta" *ngIf="autoSeeded">· auto-picked top connected hubs</span>
                    </span>
                    <div class="adv-picker-actions">
                      <button type="button" class="clear-link" *ngIf="catalog && catalog.nodes.length > 0"
                              (click)="autoSeedFromCatalog(true)">
                        Auto-pick top hubs
                      </button>
                      <button type="button" class="clear-link" *ngIf="mebnSelectedSeedChips.length > 0"
                              (click)="clearMebnSeeds()">
                        Clear focus
                      </button>
                    </div>
                  </div>
                  <div class="seed-chip-list" *ngIf="mebnSelectedSeedChips.length > 0">
                    <span class="seed-chip"
                          *ngFor="let chip of mebnSelectedSeedChips"
                          [matTooltip]="'Internal ID: ' + chip.nodeId">
                      <strong>{{ chip.label }}</strong>
                      <span class="chip-meta" *ngIf="chip.type">{{ chip.type }}</span>
                      <button type="button" class="chip-x" (click)="removeMebnSeed(chip.nodeId)" aria-label="Remove focus entity">×</button>
                    </span>
                  </div>
                  <div class="empty-hint" *ngIf="mebnSelectedSeedChips.length === 0">
                    No focus entities selected — inference uses the top connected entities automatically, or search below to focus on specific entities.
                  </div>
                  <div class="adv-search-row">
                    <input type="text"
                           class="var-search-input adv-search-grow"
                           [(ngModel)]="mebnAdvSeedSearch"
                           (ngModelChange)="rebuildAdvPickers()"
                           placeholder="Add focus entity by name or type…" />
                  </div>
                  <div class="adv-suggest-chips" *ngIf="mebnAdvSeedMatches.length > 0">
                    <button type="button"
                            class="var-chip"
                            *ngFor="let n of mebnAdvSeedMatches"
                            (click)="addMebnSeedFromPicker(n)"
                            [matTooltip]="'Add ' + nodeLabel(n) + ' to focus scope (ID: ' + n.nodeId + ')'">
                      <mat-icon class="add-chip-icon">add</mat-icon>
                      <span>{{ nodeLabel(n) }}</span>
                      <span class="chip-meta">{{ nodeType(n) }}</span>
                      <span class="chip-meta" *ngIf="n.edgeCount">· {{ n.edgeCount }} links</span>
                    </button>
                  </div>
                </div>

                <!-- Automatic Scope & Type Filter Controls -->
                <div class="controls-row">
                  <mat-form-field appearance="outline" class="field-medium">
                    <mat-label>Entity Type Filter (auto)</mat-label>
                    <mat-select [value]="mebnEntityType" (selectionChange)="selectMebnEntityType($event.value)">
                      <mat-option value="">All types ({{ catalog?.totalNodes || 0 }})</mat-option>
                      <mat-option *ngFor="let t of entityTypeCards" [value]="t.type">
                        {{ t.type }} ({{ t.count }}{{ t.fuzzyCount > 0 ? ', ' + t.fuzzyCount + ' fuzzy' : '' }})
                      </mat-option>
                    </mat-select>
                  </mat-form-field>
                  <mat-form-field appearance="outline" class="field-medium">
                    <mat-label>Neighborhood Depth (auto)</mat-label>
                    <mat-select [(ngModel)]="maxDepth" (selectionChange)="onScopeParamsChanged()">
                      <mat-option [value]="1">1 hop (direct links)</mat-option>
                      <mat-option [value]="2">2 hops (local cluster)</mat-option>
                      <mat-option [value]="3">3 hops (balanced)</mat-option>
                      <mat-option [value]="4">4 hops (broad context)</mat-option>
                      <mat-option [value]="5">5 hops (wide graph)</mat-option>
                    </mat-select>
                  </mat-form-field>
                  <mat-form-field appearance="outline" class="field-medium">
                    <mat-label>Max Subgraph Entities (auto)</mat-label>
                    <mat-select [(ngModel)]="maxNodes" (selectionChange)="onScopeParamsChanged()">
                      <mat-option [value]="25">25 entities (fast)</mat-option>
                      <mat-option [value]="50">50 entities</mat-option>
                      <mat-option [value]="100">100 entities (default)</mat-option>
                      <mat-option [value]="200">200 entities</mat-option>
                      <mat-option [value]="500">500 entities (full)</mat-option>
                    </mat-select>
                  </mat-form-field>
                </div>

                <!-- Developer-Only Raw ID Override (hidden unless Raw IDs is toggled ON) -->
                <div class="controls-row" *ngIf="showRawIds">
                  <mat-form-field appearance="outline" class="field-grow">
                    <mat-label>Raw Seed Node IDs (comma-separated)</mat-label>
                    <input matInput [(ngModel)]="mebnSeedInput" (ngModelChange)="onRawMebnSeedEdit()"
                           placeholder="Internal node IDs (comma-separated)">
                  </mat-form-field>
                </div>
              </div>

              <div class="action-bar">
                <button mat-raised-button color="primary" (click)="runMebnQuery()" [disabled]="mebnQueryLoading">
                  <mat-icon>play_arrow</mat-icon>
                  {{ mebnEntityType.trim() ? ('Run Causal Inference for ' + mebnEntityType) : 'Run Typed Causal Inference' }}
                </button>
                <button mat-stroked-button color="accent" (click)="runMostLikelyScenario()" [disabled]="scenarioLoading"
                        matTooltip="Compute the single most likely joint True/False assignment across all entities given your pinned observations">
                  <mat-icon>auto_fix_high</mat-icon>
                  {{ scenarioLoading ? 'Solving…' : 'Find Most Likely Scenario' }}
                </button>
                <button mat-stroked-button (click)="loadMebnTheory()" [disabled]="mebnLoading">
                  <mat-icon>account_tree</mat-icon>
                  Refresh Causal Templates
                </button>
                <button mat-button *ngIf="catalog && catalog.nodes.length > 0" (click)="autoSeedFromCatalog(true)">
                  <mat-icon>auto_awesome</mat-icon> Re-seed Top Entities
                </button>
                <mat-spinner *ngIf="mebnLoading || mebnQueryLoading || scenarioLoading" diameter="20"></mat-spinner>
              </div>

              <div *ngIf="mebnError" class="error-banner" role="alert">
                <mat-icon>error_outline</mat-icon>
                <span>{{ mebnError }}</span>
              </div>
            </div>

            <!-- STEP 3: Predicted Beliefs, Step-by-Step Calculation, Most Likely Scenario, Drivers & Reasoning Trace -->
            <div *ngIf="mebnResult" class="section-block step-card">
              <div class="section-title">
                <span><span class="step-badge">Step 3</span> Predicted Belief Scores</span>
                <span class="count-pill">{{ mebnRows.length }} entities · {{ mebnResult.computationTimeMs }} ms</span>
              </div>

              <div *ngIf="mebnRows.length === 0" class="empty-hint">
                No entities matched{{ mebnEntityType.trim() ? ' type "' + mebnEntityType + '"' : '' }} in the current focus scope. Try selecting "All types" or adding another focus entity above.
              </div>

              <table class="results-table" *ngIf="mebnRows.length > 0">
                <thead>
                  <tr>
                    <th>Entity / Variable</th>
                    <th>Entity Type &amp; Template</th>
                    <th class="num">Prior</th>
                    <th class="num">Updated Belief</th>
                    <th class="num">Shift</th>
                    <th class="num">Inspect &amp; What-If</th>
                  </tr>
                </thead>
                <tbody>
                  <tr *ngFor="let row of mebnRows">
                    <td>
                      <div class="primary-cell" [matTooltip]="row.label !== row.variable ? ('Variable ID: ' + row.variable) : ''">
                        {{ row.label }}
                        <span class="badge badge-observed" *ngIf="row.observed">
                          Pinned {{ row.observedValue === 1 ? 'T' : 'F' }}
                        </span>
                      </div>
                      <div class="secondary-cell" *ngIf="showRawIds && row.label !== row.variable">{{ row.variable }}</div>
                    </td>
                    <td>
                      <span class="badge badge-type" *ngIf="row.meta?.entityType">{{ row.meta?.entityType }}</span>
                      <span class="badge badge-fuzzy" *ngIf="row.fuzzyTypeDegree != null && row.fuzzyTypeDegree < 0.999"
                            matTooltip="Graded fuzzy type membership degree">
                        {{ row.fuzzyTypeLabel || row.meta?.entityType }} {{ (row.fuzzyTypeDegree * 100) | number:'1.0-0' }}% fuzzy
                      </span>
                      <span class="badge badge-mfrag" *ngIf="row.meta?.mfragName">{{ row.meta?.mfragName }}</span>
                      <span class="badge badge-role" *ngIf="showMebnAdvanced && row.meta?.nodeRole">{{ row.meta?.nodeRole }}</span>
                    </td>
                    <td class="num">{{ (row.prior * 100) | number:'1.1-1' }}%</td>
                    <td class="num strong">
                      <div class="truth-cell">
                        <span class="truth-bar"><span class="truth-fill" [style.width.%]="row.posterior * 100"></span></span>
                        <span>{{ (row.posterior * 100) | number:'1.1-1' }}%</span>
                      </div>
                    </td>
                    <td class="num" [class.delta-pos]="row.delta > 0.005" [class.delta-neg]="row.delta < -0.005">
                      {{ row.delta >= 0 ? '+' : '' }}{{ (row.delta * 100) | number:'1.1-1' }}%
                    </td>
                    <td class="num row-actions">
                      <button type="button" class="mini-pin-btn hi"
                              (click)="pinMebnEvidence(row.variable, row.label, 1, true)"
                              matTooltip="What-If: pin TRUE and re-run">T</button>
                      <button type="button" class="mini-pin-btn lo"
                              (click)="pinMebnEvidence(row.variable, row.label, 0, true)"
                              matTooltip="What-If: pin FALSE and re-run">F</button>
                      <button type="button" class="inline-ask-btn" *ngIf="row.nodeId"
                              (click)="inspectDrivers(row)"
                              matTooltip="Sensitivity: which linked entities most influence this belief?">
                        Drivers
                      </button>
                      <button type="button" class="inline-ask-btn trace-btn"
                              (click)="openTrace(row.nodeId || row.variable, row.label, 'MEBN')"
                              matTooltip="Open the integrated Reasoning Trace & Fused All-Engine explanation">
                        Trace
                      </button>
                      <button type="button" class="inline-ask-btn" (click)="askAboutVariable(row.label, row.posterior)"
                              matTooltip="Ask about this entity in Ask &amp; QA">
                        Ask
                      </button>
                    </td>
                  </tr>
                </tbody>
              </table>

              <!-- Inline Sensitivity / Causal Drivers Drawer -->
              <div class="drivers-drawer" *ngIf="sensitivityTargetLabel">
                <div class="drivers-head">
                  <strong>
                    <mat-icon>insights</mat-icon>
                    Top Causal Drivers for "{{ sensitivityTargetLabel }}"
                  </strong>
                  <mat-spinner *ngIf="sensitivityLoading" diameter="15"></mat-spinner>
                  <button type="button" class="chip-x" (click)="closeDrivers()" aria-label="Close drivers">×</button>
                </div>
                <div class="empty-hint" *ngIf="!sensitivityLoading && sensitivityDrivers.length === 0">
                  No strong influencing neighbors detected for this entity in the current subgraph.
                </div>
                <div class="drivers-list" *ngIf="sensitivityDrivers.length > 0">
                  <div class="driver-row" *ngFor="let d of sensitivityDrivers">
                    <span class="driver-name">{{ d.label }}</span>
                    <span class="truth-bar"><span class="truth-fill driver-fill" [style.width.%]="Math.min(100, Math.abs(d.impact) * 100)"></span></span>
                    <span class="driver-impact">{{ (d.impact * 100) | number:'1.1-1' }}% swing</span>
                  </div>
                </div>
              </div>

              <!-- Step-by-Step Belief Calculation Trace (already returned by backend!) -->
              <mat-expansion-panel *ngIf="mebnInferenceSteps.length > 0" class="sub-panel">
                <mat-expansion-panel-header>
                  <mat-panel-title>
                    <mat-icon class="panel-icon">format_list_numbered</mat-icon>
                    Step-by-Step Belief Calculation ({{ mebnInferenceSteps.length }} steps)
                  </mat-panel-title>
                  <mat-panel-description>How each connected variable contributed to the updated scores</mat-panel-description>
                </mat-expansion-panel-header>
                <table class="results-table">
                  <thead>
                    <tr>
                      <th>#</th>
                      <th>Variable Evaluated</th>
                      <th>Operation</th>
                      <th class="num">Prior</th>
                      <th class="num">Updated</th>
                      <th class="num">Weight</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr *ngFor="let step of mebnInferenceSteps; let si = index">
                      <td>{{ si + 1 }}</td>
                      <td>
                        <strong>{{ step.eliminatedTitle || step.eliminatedVariable }}</strong>
                        <span class="secondary-cell" *ngIf="step.factorVariables?.length">
                          ({{ step.factorVariables.length }} linked factors)
                        </span>
                      </td>
                      <td><span class="badge badge-mfrag">{{ step.operation }}</span></td>
                      <td class="num">{{ step.priorValue != null ? ((step.priorValue * 100) | number:'1.1-1') + '%' : '—' }}</td>
                      <td class="num strong">{{ step.posteriorValue != null ? ((step.posteriorValue * 100) | number:'1.1-1') + '%' : '—' }}</td>
                      <td class="num">{{ step.contributionWeight != null ? (step.contributionWeight | number:'1.2-2') : '—' }}</td>
                    </tr>
                  </tbody>
                </table>
              </mat-expansion-panel>
            </div>

            <!-- Most Likely Global Scenario (MPE) Panel -->
            <div *ngIf="scenarioResult" class="section-block step-card scenario-card">
              <div class="section-title">
                <span><mat-icon class="panel-icon">auto_fix_high</mat-icon> Most Likely Global Scenario</span>
                <div class="scenario-head-right">
                  <span class="count-pill">{{ scenarioRows.length }} entities · {{ scenarioResult.computationTimeMs }} ms</span>
                  <button type="button" class="chip-x" (click)="scenarioResult = null; scenarioRows = []" aria-label="Close scenario">×</button>
                </div>
              </div>
              <p class="step-hint">
                Single most probable joint True/False combination across all entities simultaneously given your current What-If observations.
              </p>
              <table class="results-table" *ngIf="scenarioRows.length > 0">
                <thead>
                  <tr>
                    <th>Entity</th>
                    <th>Most Likely State</th>
                    <th class="num">Prior</th>
                    <th class="num">Confidence</th>
                    <th class="num">Inspect</th>
                  </tr>
                </thead>
                <tbody>
                  <tr *ngFor="let row of scenarioRows">
                    <td class="primary-cell">{{ row.label }}</td>
                    <td>
                      <span class="band-chip" [class.band-high]="row.assignedTrue" [class.band-low]="!row.assignedTrue">
                        {{ row.assignedTrue ? 'Likely TRUE' : 'Likely FALSE' }}
                      </span>
                    </td>
                    <td class="num">{{ (row.prior * 100) | number:'1.1-1' }}%</td>
                    <td class="num strong">{{ (row.posterior * 100) | number:'1.1-1' }}%</td>
                    <td class="num">
                      <button type="button" class="inline-ask-btn trace-btn"
                              (click)="openTrace(row.nodeId, row.label, 'MEBN')">Trace</button>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>

            <!-- Learned Causal Edge Strengths (Addon Layer) -->
            <mat-expansion-panel *ngIf="learnedCausalWeights.length > 0" class="sub-panel">
              <mat-expansion-panel-header>
                <mat-panel-title>
                  <mat-icon class="panel-icon">verified</mat-icon>
                  Learned Causal Edge Strengths ({{ learnedCausalWeights.length }})
                </mat-panel-title>
                <mat-panel-description>Persisted noisy-OR link strengths layered onto your base graph</mat-panel-description>
              </mat-expansion-panel-header>
              <table class="results-table">
                <thead><tr><th>Causal Template</th><th>Parent → Child Link</th><th class="num">Learned Strength</th></tr></thead>
                <tbody>
                  <tr *ngFor="let w of learnedCausalWeights.slice(0, 30)">
                    <td><span class="badge badge-mfrag">{{ w.mFragName }}</span></td>
                    <td class="secondary-cell">{{ w.conditionDescription }}</td>
                    <td class="num strong">{{ (w.learnedStrength * 100) | number:'1.1-1' }}%</td>
                  </tr>
                </tbody>
              </table>
            </mat-expansion-panel>

            <!-- Typed Causal Template Diagrams -->
            <div *ngIf="mebnTheory" class="section-block step-card">
              <div class="section-title">
                <span>Typed Causal Templates — <strong>{{ mebnTheory.name || 'Active Graph' }}</strong></span>
                <span class="count-pill">{{ mebnTheory.fragments.length }} templates</span>
              </div>

              <div *ngIf="mebnTheory.fragments.length === 0" class="empty-hint">
                No causal templates generated yet. Select one or more focus entities above and click <strong>Refresh Causal Templates</strong>.
              </div>

              <div class="mfrag-grid" *ngIf="mebnTheory.fragments.length > 0">
                <mat-expansion-panel *ngFor="let frag of mebnTheory.fragments; let idx = index" [expanded]="idx < 2">
                  <mat-expansion-panel-header>
                    <mat-panel-title>
                      <mat-icon class="panel-icon">hub</mat-icon>
                      {{ frag.name }}
                    </mat-panel-title>
                    <mat-panel-description>
                      <span class="frag-types-inline" *ngIf="fragmentTypeSignatures(frag).length > 0">
                        Types: {{ fragmentTypeSignatures(frag).join(', ') }} ·
                      </span>
                      {{ frag.residentNodes.length }} target · {{ frag.inputNodes.length }} input · {{ frag.edges.length }} links
                    </mat-panel-description>
                  </mat-expansion-panel-header>

                  <app-mfrag-diagram [fragment]="frag"></app-mfrag-diagram>

                  <div class="frag-meta" *ngIf="frag.contexts.length > 0">
                    <span class="meta-label">Applies when:</span>
                    <span class="ctx-chip" *ngFor="let ctx of frag.contexts">{{ ctx }}</span>
                  </div>
                </mat-expansion-panel>
              </div>
            </div>
          </div>
        </mat-tab>

        <!-- ══════════════════════════════════════════════════════════════════ -->
        <!-- TAB 2: FUZZY RULE PROPAGATION (CONTINUOUS 0–1 LOGIC)              -->
        <!-- ══════════════════════════════════════════════════════════════════ -->
        <mat-tab label="Fuzzy Rule Propagation (0–1 Logic)">
          <div class="tab-body">
            <!-- Fuzzy Truth Scale Legend -->
            <div class="fuzzy-scale-bar">
              <span class="scale-title"><mat-icon>blur_on</mat-icon> Fuzzy Truth Scale:</span>
              <span class="band-chip band-low">0.00–0.30 Low / Unlikely</span>
              <span class="band-chip band-uncertain">0.30–0.60 Uncertain</span>
              <span class="band-chip band-moderate">0.60–0.80 Moderate</span>
              <span class="band-chip band-high">0.80–1.00 High / Supported</span>
            </div>

            <!-- STEP 1: Pick Entities & Pin Fuzzy Evidence -->
            <div class="step-card">
              <div class="step-head">
                <span class="step-badge">Step 1</span>
                <div>
                  <h4>Select Entities &amp; Pin Fuzzy Truth Evidence</h4>
                  <p class="step-hint">Click an entity to include it in scope, or pin a starting fuzzy truth value (High 0.95 / Mid 0.50 / Low 0.10) and fine-tune it with the slider.</p>
                </div>
                <button mat-button type="button" class="adv-toggle" (click)="showPslAdvanced = !showPslAdvanced">
                  <mat-icon>{{ showPslAdvanced ? 'expand_less' : 'tune' }}</mat-icon>
                  {{ showPslAdvanced ? 'Hide Advanced' : 'Advanced' }}
                </button>
              </div>

              <div class="browser-row" *ngIf="catalog && catalog.nodes.length > 0">
                <div class="browser-head">
                  <span class="browser-label">Graph Entities ({{ filteredPslNodes.length }} of {{ catalog.nodes.length }}) — click to focus or pin fuzzy truth (updates automatically):</span>
                  <input type="text"
                         class="var-search-input"
                         [(ngModel)]="pslVarFilter"
                         (ngModelChange)="rebuildFilteredNodes()"
                         placeholder="Search entities by name or type…" />
                </div>
                <div class="psl-var-grid">
                  <div class="psl-var-pill" *ngFor="let n of filteredPslNodes.slice(0, 20)">
                    <button type="button"
                            class="psl-var-name"
                            [class.active]="isPslSeedSelected(n.nodeId)"
                            (click)="togglePslSeed(n)"
                            [matTooltip]="'Toggle fuzzy-rule scope seed: ' + nodeLabel(n) + ' (' + nodeType(n) + ')'">
                      {{ nodeLabel(n) }}
                      <span class="chip-meta">{{ nodeType(n) }}</span>
                    </button>
                    <button type="button" class="ev-btn ev-hi" (click)="addPslEvidence(n, 0.95)" matTooltip="Pin High fuzzy truth (0.95) — auto-updates">0.95</button>
                    <button type="button" class="ev-btn ev-mid" (click)="addPslEvidence(n, 0.50)" matTooltip="Pin Uncertain fuzzy truth (0.50) — auto-updates">0.50</button>
                    <button type="button" class="ev-btn ev-lo" (click)="addPslEvidence(n, 0.10)" matTooltip="Pin Low fuzzy truth (0.10) — auto-updates">0.10</button>
                  </div>
                </div>
              </div>

              <!-- Interactive Pinned Fuzzy Evidence Sliders -->
              <div class="pinned-sliders" *ngIf="pslEvidenceItems.length > 0">
                <div class="pinned-sliders-head">
                  <span class="browser-label">Pinned Fuzzy Evidence (drag slider to test continuous soft truth — auto-recalculates):</span>
                  <button type="button" class="clear-link" (click)="clearPslEvidence()">Clear all</button>
                </div>
                <div class="slider-row" *ngFor="let item of pslEvidenceItems">
                  <span class="slider-name" [matTooltip]="'Internal ID: ' + item.nodeId">{{ item.label }}</span>
                  <input type="range" min="0" max="1" step="0.05"
                         [ngModel]="item.value"
                         (ngModelChange)="updatePslEvidenceValue(item.nodeId, $event)">
                  <span class="slider-val">{{ item.value | number:'1.2-2' }}</span>
                  <button type="button" class="chip-x" (click)="removePslEvidence(item.nodeId)" aria-label="Remove evidence">×</button>
                </div>
              </div>

              <!-- Collapsible Advanced Section (intuitive entity pickers + automatic scope + PSL engine reference) -->
              <div class="advanced-box" *ngIf="showPslAdvanced">
                <div class="adv-header-bar">
                  <div class="engine-ref-note">
                    <mat-icon>code</mat-icon>
                    <span>
                      <strong>Underlying Engine:</strong> PSL (Probabilistic Soft Logic / Hinge-Loss Markov Random Field — continuous Łukasiewicz soft-truth MAP solver).
                    </span>
                  </div>
                  <div class="adv-header-toggles">
                    <button type="button"
                            class="mini-toggle-pill"
                            [class.active]="autoApplyFilters"
                            (click)="toggleAutoApply()">
                      <mat-icon>{{ autoApplyFilters ? 'bolt' : 'pause_circle_outline' }}</mat-icon>
                      Auto-apply: {{ autoApplyFilters ? 'ON' : 'OFF' }}
                    </button>
                    <button type="button"
                            class="mini-toggle-pill"
                            [class.active]="showRawIds"
                            (click)="showRawIds = !showRawIds">
                      <mat-icon>tag</mat-icon>
                      Raw IDs: {{ showRawIds ? 'ON' : 'OFF' }}
                    </button>
                  </div>
                </div>

                <!-- Human-Readable PSL Focus Entity Picker -->
                <div class="adv-picker-block">
                  <div class="adv-picker-head">
                    <span class="browser-label">Active Fuzzy Scope Entities ({{ pslSelectedSeedChips.length }})</span>
                    <div class="adv-picker-actions">
                      <button type="button" class="clear-link" *ngIf="catalog && catalog.nodes.length > 0"
                              (click)="autoSeedFromCatalog(true)">
                        Auto-pick top hubs
                      </button>
                      <button type="button" class="clear-link" *ngIf="pslSelectedSeedChips.length > 0"
                              (click)="clearPslSeeds()">
                        Clear focus
                      </button>
                    </div>
                  </div>
                  <div class="seed-chip-list" *ngIf="pslSelectedSeedChips.length > 0">
                    <span class="seed-chip"
                          *ngFor="let chip of pslSelectedSeedChips"
                          [matTooltip]="'Internal ID: ' + chip.nodeId">
                      <strong>{{ chip.label }}</strong>
                      <span class="chip-meta" *ngIf="chip.type">{{ chip.type }}</span>
                      <button type="button" class="chip-x" (click)="removePslSeed(chip.nodeId)" aria-label="Remove scope entity">×</button>
                    </span>
                  </div>
                  <div class="adv-search-row">
                    <input type="text"
                           class="var-search-input adv-search-grow"
                           [(ngModel)]="pslAdvSeedSearch"
                           (ngModelChange)="rebuildAdvPickers()"
                           placeholder="Add scope entity by name or type…" />
                  </div>
                  <div class="adv-suggest-chips" *ngIf="pslAdvSeedMatches.length > 0">
                    <button type="button"
                            class="var-chip"
                            *ngFor="let n of pslAdvSeedMatches"
                            (click)="addPslSeedFromPicker(n)"
                            [matTooltip]="'Add ' + nodeLabel(n) + ' to fuzzy scope (ID: ' + n.nodeId + ')'">
                      <mat-icon class="add-chip-icon">add</mat-icon>
                      <span>{{ nodeLabel(n) }}</span>
                      <span class="chip-meta">{{ nodeType(n) }}</span>
                    </button>
                  </div>
                </div>

                <!-- Quick Soft Evidence Picker by Entity Name (replaces raw nodeId=0.95 typing) -->
                <div class="adv-picker-block">
                  <div class="adv-picker-head">
                    <span class="browser-label">Quick Pin Soft-Truth Evidence by Entity Name</span>
                    <div class="adv-ev-level">
                      <span class="chip-meta">Pin value:</span>
                      <button type="button" class="mini-pin-btn hi" [class.active]="pslAdvEvValue >= 0.85" (click)="pslAdvEvValue = 0.95">0.95</button>
                      <button type="button" class="mini-pin-btn" [class.active]="pslAdvEvValue >= 0.65 && pslAdvEvValue < 0.85" (click)="pslAdvEvValue = 0.75">0.75</button>
                      <button type="button" class="mini-pin-btn" [class.active]="pslAdvEvValue >= 0.40 && pslAdvEvValue < 0.65" (click)="pslAdvEvValue = 0.50">0.50</button>
                      <button type="button" class="mini-pin-btn lo" [class.active]="pslAdvEvValue < 0.40" (click)="pslAdvEvValue = 0.10">0.10</button>
                    </div>
                  </div>
                  <div class="adv-search-row">
                    <input type="text"
                           class="var-search-input adv-search-grow"
                           [(ngModel)]="pslAdvEvSearch"
                           (ngModelChange)="rebuildAdvPickers()"
                           placeholder="Search any entity to pin fuzzy truth {{ pslAdvEvValue | number:'1.2-2' }}…" />
                  </div>
                  <div class="adv-suggest-chips" *ngIf="pslAdvEvMatches.length > 0">
                    <button type="button"
                            class="var-chip"
                            *ngFor="let n of pslAdvEvMatches"
                            (click)="pinPslFromAdvPicker(n)">
                      <mat-icon class="add-chip-icon">push_pin</mat-icon>
                      <span>{{ nodeLabel(n) }}</span>
                      <span class="chip-meta">= {{ pslAdvEvValue | number:'1.2-2' }}</span>
                    </button>
                  </div>
                </div>

                <!-- Automatic Depth & Max Nodes Controls -->
                <div class="controls-row">
                  <mat-form-field appearance="outline" class="field-medium">
                    <mat-label>Neighborhood Depth (auto)</mat-label>
                    <mat-select [(ngModel)]="maxDepth" (selectionChange)="onScopeParamsChanged()">
                      <mat-option [value]="1">1 hop (direct links)</mat-option>
                      <mat-option [value]="2">2 hops (local cluster)</mat-option>
                      <mat-option [value]="3">3 hops (balanced)</mat-option>
                      <mat-option [value]="4">4 hops (broad context)</mat-option>
                      <mat-option [value]="5">5 hops (wide graph)</mat-option>
                    </mat-select>
                  </mat-form-field>
                  <mat-form-field appearance="outline" class="field-medium">
                    <mat-label>Max Subgraph Entities (auto)</mat-label>
                    <mat-select [(ngModel)]="maxNodes" (selectionChange)="onScopeParamsChanged()">
                      <mat-option [value]="25">25 entities (fast)</mat-option>
                      <mat-option [value]="50">50 entities</mat-option>
                      <mat-option [value]="100">100 entities (default)</mat-option>
                      <mat-option [value]="200">200 entities</mat-option>
                      <mat-option [value]="500">500 entities (full)</mat-option>
                    </mat-select>
                  </mat-form-field>
                </div>

                <!-- Developer-Only Raw IDs Override (hidden unless Raw IDs is toggled ON) -->
                <div class="controls-row" *ngIf="showRawIds">
                  <mat-form-field appearance="outline" class="field-grow">
                    <mat-label>Raw Seed Node IDs (comma-separated)</mat-label>
                    <input matInput [(ngModel)]="pslSeedInput" (ngModelChange)="onRawPslSeedEdit()"
                           placeholder="Internal node IDs (comma-separated)">
                  </mat-form-field>
                  <mat-form-field appearance="outline" class="field-grow">
                    <mat-label>Raw Soft Evidence (nodeId=truthIn01, ...)</mat-label>
                    <input matInput [(ngModel)]="pslEvidenceInput" (ngModelChange)="onRawPslEvidenceEdit()"
                           placeholder="node_1=0.95, node_2=0.10">
                  </mat-form-field>
                </div>
              </div>
            </div>

            <!-- STEP 2: Weighted Fuzzy Rules & Learned Weights -->
            <div class="step-card">
              <div class="step-head">
                <span class="step-badge">Step 2</span>
                <div>
                  <h4>Choose or Edit Weighted Fuzzy Logic Rules</h4>
                  <p class="step-hint">
                    Predicates: <code>State(X)</code> = fuzzy truth in [0,1] · <code>Link(X, Y)</code> = edge weight · <code>Prior(X)</code> = base prior.
                  </p>
                </div>
              </div>

              <div class="preset-cards">
                <button type="button"
                        class="preset-card"
                        *ngFor="let preset of pslRulePresets"
                        [class.active]="pslRulesInput.trim() === preset.rules.trim()"
                        (click)="applyPslPreset(preset)">
                  <div class="preset-name">{{ preset.name }}</div>
                  <div class="preset-desc">{{ preset.description }}</div>
                </button>
              </div>

              <mat-form-field appearance="outline" class="full-width">
                <mat-label>Weighted Fuzzy Logic Rules (leave blank for default causal propagation)</mat-label>
                <textarea matInput rows="3" [(ngModel)]="pslRulesInput"
                          placeholder="1.0: State(X) &amp; Link(X, Y) -&gt; State(Y)&#10;0.5: Prior(X) -&gt; State(X)"></textarea>
              </mat-form-field>

              <div class="action-bar">
                <button mat-raised-button color="primary" (click)="runPslInference()" [disabled]="pslLoading">
                  <mat-icon>functions</mat-icon>
                  {{ hasCustomPslRules ? 'Run Custom Fuzzy Rules' : 'Run Fuzzy Rule Inference' }}
                </button>
                <button mat-stroked-button (click)="loadPslStats()" [disabled]="pslLoading">
                  <mat-icon>analytics</mat-icon>
                  Refresh Rule Stats
                </button>
                <button mat-button *ngIf="pslRulesInput.trim()" (click)="pslRulesInput = ''">
                  Reset to Default Rules
                </button>
                <mat-spinner *ngIf="pslLoading" diameter="20"></mat-spinner>
              </div>

              <div *ngIf="pslError" class="error-banner" role="alert">
                <mat-icon>error_outline</mat-icon>
                <span>{{ pslError }}</span>
              </div>

              <!-- Human-Readable Rule Stats -->
              <div *ngIf="pslStatsEntries.length > 0" class="stats-strip">
                <div class="stat-card" *ngFor="let stat of pslStatsEntries">
                  <span class="stat-key">{{ stat.label }}</span>
                  <span class="stat-val">{{ stat.value }}</span>
                </div>
              </div>

              <!-- Learned Fuzzy Rule Weights (Addon Layer) -->
              <mat-expansion-panel *ngIf="learnedRuleWeights.length > 0" class="sub-panel">
                <mat-expansion-panel-header>
                  <mat-panel-title>
                    <mat-icon class="panel-icon">verified</mat-icon>
                    Learned Fuzzy Rule Weights (v{{ learnedRuleVersion }} · {{ learnedRuleWeights.length }} rules)
                  </mat-panel-title>
                  <mat-panel-description>Trained weights persisted on top of this graph</mat-panel-description>
                </mat-expansion-panel-header>
                <table class="results-table">
                  <thead><tr><th>Rule / Weight Key</th><th class="num">Learned Weight</th></tr></thead>
                  <tbody>
                    <tr *ngFor="let rw of learnedRuleWeights">
                      <td class="secondary-cell">{{ rw.rule }}</td>
                      <td class="num strong">{{ rw.weight | number:'1.3-3' }}</td>
                    </tr>
                  </tbody>
                </table>
              </mat-expansion-panel>
            </div>

            <!-- STEP 3: Fuzzy Soft-Truth Results & Violations -->
            <div *ngIf="pslResult" class="section-block step-card">
              <div class="section-title">
                <span><span class="step-badge">Step 3</span> Inferred Fuzzy Truth Scores</span>
                <span class="count-pill">{{ pslRows.length }} entities · {{ pslResult.computationTimeMs }} ms</span>
              </div>

              <div *ngIf="pslRows.length === 0" class="empty-hint">
                No target variables were grounded for the current seeds. Select an entity with graph links above and run again.
              </div>

              <table class="results-table" *ngIf="pslRows.length > 0">
                <thead>
                  <tr>
                    <th>Entity / Atom</th>
                    <th class="num">Prior</th>
                    <th class="num">Fuzzy Truth [0–1]</th>
                    <th class="num">Shift</th>
                    <th>Band &amp; Actions</th>
                  </tr>
                </thead>
                <tbody>
                  <tr *ngFor="let row of pslRows">
                    <td>
                      <div class="primary-cell" [matTooltip]="row.label !== row.atom ? ('Atom ID: ' + row.atom) : ''">
                        {{ row.label }}
                        <span class="badge" [class.badge-observed]="row.observed" [class.badge-inferred]="!row.observed">
                          {{ row.observed ? 'Pinned' : 'Inferred' }}
                        </span>
                      </div>
                      <div class="secondary-cell" *ngIf="showRawIds && row.label !== row.atom">{{ row.atom }}</div>
                    </td>
                    <td class="num">{{ row.prior | number:'1.2-2' }}</td>
                    <td class="num strong">
                      <div class="truth-cell">
                        <span class="truth-bar"><span class="truth-fill" [style.width.%]="row.inferred * 100"></span></span>
                        <span>{{ row.inferred | number:'1.2-2' }}</span>
                      </div>
                    </td>
                    <td class="num" [class.delta-pos]="row.delta > 0.005" [class.delta-neg]="row.delta < -0.005">
                      {{ row.delta >= 0 ? '+' : '' }}{{ row.delta | number:'1.2-2' }}
                    </td>
                    <td class="row-actions">
                      <span class="band-chip" [class]="'band-' + row.band.toLowerCase()">{{ row.band }}</span>
                      <button type="button" class="mini-pin-btn hi" *ngIf="row.nodeId"
                              (click)="pinPslRowAndRerun(row.nodeId, row.label, 0.95)"
                              matTooltip="Pin 0.95 and re-run">0.95</button>
                      <button type="button" class="mini-pin-btn lo" *ngIf="row.nodeId"
                              (click)="pinPslRowAndRerun(row.nodeId, row.label, 0.10)"
                              matTooltip="Pin 0.10 and re-run">0.10</button>
                      <button type="button" class="inline-ask-btn trace-btn"
                              (click)="openTrace(row.nodeId || row.atom, row.label, 'PSL')"
                              matTooltip="Open the integrated Reasoning Trace & Fused All-Engine explanation">
                        Trace
                      </button>
                      <button type="button" class="inline-ask-btn" (click)="askAboutVariable(row.label, row.inferred)"
                              matTooltip="Ask about this entity in Ask &amp; QA">
                        Ask
                      </button>
                    </td>
                  </tr>
                </tbody>
              </table>

              <div *ngIf="pslResult.rules.length > 0" class="sub-block">
                <h4>Active Weighted Rules ({{ pslResult.rules.length }})</h4>
                <pre class="code-list">{{ pslResult.rules.join('\n') }}</pre>
              </div>

              <div *ngIf="pslResult.topViolations.length > 0" class="sub-block">
                <h4>Top Rule Conflicts (Distance to Satisfaction)</h4>
                <ul class="violation-list">
                  <li *ngFor="let v of pslResult.topViolations">{{ v }}</li>
                </ul>
              </div>
            </div>
          </div>
        </mat-tab>
      </mat-tab-group>

      <!-- ══════════════════════════════════════════════════════════════════ -->
      <!-- SHARED INLINE INTEGRATED REASONING TRACE DRAWER (MEBN / PSL / FUSED) -->
      <!-- ══════════════════════════════════════════════════════════════════ -->
      <div class="trace-drawer step-card" *ngIf="traceTargetId">
        <div class="trace-drawer-head">
          <div class="trace-drawer-title">
            <mat-icon>psychology</mat-icon>
            <div>
              <h4>Integrated Reasoning Trace — {{ traceTargetLabel }}</h4>
              <p class="step-hint">Inspect how this conclusion connects to the base graph's evidence, causal paths, fuzzy rules, and other reasoning engines.</p>
            </div>
          </div>
          <div class="trace-drawer-controls">
            <button type="button" class="var-chip" [class.active]="traceView === 'single'" (click)="switchTraceView('single')">
              {{ traceMode === 'MEBN' ? 'Causal Trace' : 'Fuzzy Rule Trace' }}
            </button>
            <button type="button" class="var-chip" [class.active]="traceView === 'fused'" (click)="switchTraceView('fused')">
              Fused All-Engine View
            </button>
            <button mat-stroked-button type="button" class="prov-btn" (click)="downloadProv('prov-n')" [disabled]="traceLoading"
                    matTooltip="Export W3C PROV-N provenance trace">
              PROV-N
            </button>
            <button mat-stroked-button type="button" class="prov-btn" (click)="downloadProv('prov-json')" [disabled]="traceLoading"
                    matTooltip="Export W3C PROV-JSON provenance trace">
              PROV-JSON
            </button>
            <button type="button" class="chip-x" (click)="closeTrace()" aria-label="Close trace">×</button>
          </div>
        </div>

        <div *ngIf="traceError" class="error-banner" role="alert">
          <mat-icon>error_outline</mat-icon>
          <span>{{ traceError }}</span>
        </div>

        <!-- Single-engine trail via ReasoningTrailComponent -->
        <ng-container *ngIf="traceView === 'single'">
          <p class="trace-summary-line" *ngIf="singleTraceResponse?.naturalLanguageSummary">
            {{ singleTraceResponse!.naturalLanguageSummary }}
          </p>
          <app-reasoning-trail
            [trail]="singleTraceTrail"
            [loading]="traceLoading"
            mode="full">
          </app-reasoning-trail>
          <div class="trace-gaps-box" *ngIf="singleTraceResponse?.traceGaps?.length">
            <h5><mat-icon>help_center</mat-icon> Evidence Gaps &amp; Open Questions</h5>
            <ul>
              <li *ngFor="let g of singleTraceResponse!.traceGaps">
                <strong>{{ g.question }}</strong>
                <span class="secondary-cell" *ngIf="g.reason"> — {{ g.reason }}</span>
              </li>
            </ul>
          </div>
        </ng-container>

        <!-- Fused multi-engine breakdown -->
        <ng-container *ngIf="traceView === 'fused'">
          <div class="loading-inline" *ngIf="traceLoading">
            <mat-spinner diameter="18"></mat-spinner>
            <span>Running fused multi-engine reasoning trace (Causal, Fuzzy Rules, Logical Grounding, Hybrid)…</span>
          </div>
          <ng-container *ngIf="!traceLoading && fusedTraceResponse as fused">
            <div class="fused-summary-bar">
              <span class="fused-score-pill">
                Blended Confidence: <strong>{{ (fused.fusedConfidence * 100) | number:'1.1-1' }}%</strong>
              </span>
              <span class="count-pill">{{ fused.activeModalityCount }} of {{ fused.modalityCount }} engines contributed</span>
            </div>
            <p class="trace-summary-line" *ngIf="fused.naturalLanguageAnswer">{{ fused.naturalLanguageAnswer }}</p>

            <div class="modality-grid" *ngIf="fused.trail?.modalities?.length">
              <div class="modality-card" *ngFor="let mod of fused.trail!.modalities">
                <div class="modality-head">
                  <strong>{{ formatModalityName(mod.modality) }}</strong>
                  <span class="truth-cell">
                    <span class="truth-bar"><span class="truth-fill" [style.width.%]="mod.confidence * 100"></span></span>
                    <strong>{{ (mod.confidence * 100) | number:'1.0-0' }}%</strong>
                  </span>
                </div>
                <p class="modality-summary">{{ mod.summary }}</p>
              </div>
            </div>

            <div class="trace-gaps-box" *ngIf="fused.traceGaps?.length">
              <h5><mat-icon>help_center</mat-icon> Evidence Gaps &amp; Suggested Next Checks</h5>
              <ul>
                <li *ngFor="let g of fused.traceGaps">
                  <strong>{{ g.question }}</strong>
                  <span class="secondary-cell" *ngIf="g.reason"> — {{ g.reason }}</span>
                </li>
              </ul>
            </div>
          </ng-container>
        </ng-container>
      </div>
    </div>
  `,
  styles: [`
    .prob-workbench { padding: 12px 4px; display: flex; flex-direction: column; gap: 12px; }
    .workbench-header { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; flex-wrap: wrap; }
    .workbench-header h3 { margin: 0 0 4px; font-size: 16px; }
    .subtitle { margin: 0; font-size: 12px; color: var(--text-secondary, #6b7280); }
    .inventory-strip {
      display: flex; flex-wrap: wrap; align-items: center; gap: 6px;
      padding: 8px 12px; border-radius: 8px;
      background: var(--bg-card, #f8fafc); border: 1px solid var(--border-color, #e2e8f0);
    }
    .layer-tag {
      font-size: 10px; font-weight: 700; text-transform: uppercase; letter-spacing: 0.4px;
      padding: 2px 7px; border-radius: 6px; background: rgba(15,23,42,0.08); color: var(--text-secondary, #475569);
    }
    .layer-tag.addon { background: rgba(79,70,229,0.14); color: #3730a3; }
    .layer-arrow { font-size: 16px; width: 16px; height: 16px; color: var(--text-secondary, #94a3b8); }
    .inv-pill { display: inline-flex; align-items: center; gap: 5px; font-size: 12px; padding: 2px 8px; border-radius: 12px; background: rgba(99,102,241,0.08); }
    .inv-pill mat-icon { font-size: 15px; width: 15px; height: 15px; color: #4f46e5; }
    .inv-fuzzy { background: rgba(139,92,246,0.14); color: #6d28d9; }
    .inv-fuzzy mat-icon { color: #7c3aed; }
    .inv-learned { background: rgba(16,185,129,0.12); color: #047857; }
    .inv-learned mat-icon { color: #059669; }
    .auto-seed-badge { margin-left: auto; display: inline-flex; align-items: center; gap: 4px; font-size: 11px; font-weight: 600; color: #047857; background: rgba(16,185,129,0.12); padding: 2px 9px; border-radius: 12px; }
    .auto-seed-badge mat-icon { font-size: 14px; width: 14px; height: 14px; }
    .empty-graph-banner {
      display: flex; align-items: flex-start; gap: 10px; padding: 10px 14px; border-radius: 8px;
      background: rgba(59,130,246,0.08); border: 1px solid rgba(59,130,246,0.25); font-size: 12.5px;
    }
    .guide-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(280px, 1fr)); gap: 10px; }
    .guide-card {
      padding: 10px 12px; border-radius: 8px;
      background: rgba(102,126,234,0.06); border: 1px solid rgba(102,126,234,0.2);
      font-size: 12px; line-height: 1.5;
    }
    .guide-card p { margin: 4px 0 0; }
    .guide-title { display: flex; align-items: center; gap: 6px; font-weight: 600; font-size: 13px; color: #4338ca; }
    .guide-title mat-icon { font-size: 18px; width: 18px; height: 18px; }
    .tab-body { padding: 14px 2px; display: flex; flex-direction: column; gap: 12px; }
    .step-card {
      display: flex; flex-direction: column; gap: 10px; padding: 12px 14px; border-radius: 8px;
      border: 1px solid var(--border-color, #e2e8f0); background: var(--bg-card, #ffffff);
    }
    .step-head { display: flex; align-items: flex-start; gap: 10px; flex-wrap: wrap; }
    .step-head h4 { margin: 0; font-size: 14px; font-weight: 600; }
    .step-hint { margin: 2px 0 0; font-size: 12px; color: var(--text-secondary, #64748b); }
    .step-badge {
      display: inline-block; padding: 2px 8px; border-radius: 10px; font-size: 10.5px; font-weight: 700;
      text-transform: uppercase; letter-spacing: 0.4px;
      background: rgba(99,102,241,0.14); color: #4338ca; margin-right: 6px; flex-shrink: 0;
    }
    .adv-toggle { margin-left: auto; }
    .advanced-box { display: flex; flex-direction: column; gap: 10px; padding: 12px; border-radius: 8px; background: rgba(15,23,42,0.03); border: 1px dashed var(--border-color, #cbd5e1); }
    .adv-header-bar { display: flex; align-items: flex-start; justify-content: space-between; gap: 10px; flex-wrap: wrap; }
    .adv-header-toggles { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
    .mini-toggle-pill {
      display: inline-flex; align-items: center; gap: 4px; padding: 3px 9px; border-radius: 999px;
      border: 1px solid var(--border-color, #cbd5e1); background: var(--bg-card, #fff); color: var(--text-secondary, #475569);
      cursor: pointer; font: inherit; font-size: 11px; font-weight: 600;
    }
    .mini-toggle-pill mat-icon { font-size: 14px; width: 14px; height: 14px; }
    .mini-toggle-pill.active { background: rgba(16,185,129,0.14); border-color: rgba(16,185,129,0.5); color: #047857; }
    .adv-picker-block { display: flex; flex-direction: column; gap: 6px; padding: 8px 10px; border-radius: 6px; background: var(--bg-card, #fff); border: 1px solid var(--border-color, #e2e8f0); }
    .adv-picker-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
    .adv-picker-actions { display: flex; align-items: center; gap: 10px; }
    .seed-chip-list { display: flex; flex-wrap: wrap; gap: 6px; }
    .seed-chip {
      display: inline-flex; align-items: center; gap: 5px; padding: 3px 9px; border-radius: 999px;
      background: rgba(99,102,241,0.12); border: 1px solid rgba(99,102,241,0.35); color: inherit; font-size: 12px;
    }
    .adv-search-row { display: flex; align-items: center; gap: 8px; }
    .adv-search-grow { flex: 1 1 220px; }
    .adv-suggest-chips { display: flex; flex-wrap: wrap; gap: 5px; }
    .add-chip-icon { font-size: 14px; width: 14px; height: 14px; color: #4f46e5; }
    .adv-ev-level { display: inline-flex; align-items: center; gap: 4px; }
    .mini-pin-btn.active { background: rgba(99,102,241,0.18); border-color: #4f46e5; color: #3730a3; }
    .active-filter-pill {
      display: inline-flex; align-items: center; gap: 3px; margin: 0 4px; padding: 1px 7px; border-radius: 999px;
      background: rgba(99,102,241,0.16); color: #3730a3; font-size: 11px; font-weight: 600;
    }
    .engine-ref-note { display: flex; align-items: center; gap: 8px; font-size: 11.5px; color: var(--text-secondary, #475569); }
    .engine-ref-note mat-icon { font-size: 16px; width: 16px; height: 16px; color: #6366f1; }
    .controls-row { display: flex; flex-wrap: wrap; gap: 10px; align-items: flex-start; }
    .field-grow { flex: 1 1 240px; }
    .field-medium { flex: 0 1 200px; }
    .field-small { flex: 0 0 100px; }
    .full-width { width: 100%; }
    .action-bar { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
    .error-banner {
      display: flex; align-items: center; gap: 8px;
      padding: 8px 12px; border-radius: 6px;
      background: rgba(239, 68, 68, 0.1); color: #b91c1c; font-size: 12px;
    }
    .section-block { display: flex; flex-direction: column; gap: 8px; }
    .section-title { display: flex; align-items: center; justify-content: space-between; font-size: 13px; font-weight: 600; flex-wrap: wrap; gap: 8px; }
    .scenario-head-right { display: flex; align-items: center; gap: 8px; }
    .scenario-card { border-color: rgba(124,58,237,0.35); background: rgba(124,58,237,0.03); }
    .sub-panel { margin-top: 4px; }
    .count-pill { font-size: 11px; font-weight: 500; padding: 2px 8px; border-radius: 12px; background: rgba(102,126,234,0.12); color: #4338ca; }
    .mfrag-grid { display: flex; flex-direction: column; gap: 8px; }
    .panel-icon { font-size: 16px; width: 16px; height: 16px; margin-right: 6px; vertical-align: text-bottom; }
    .frag-types-inline { font-weight: 600; color: #4f46e5; margin-right: 4px; }
    .frag-meta { display: flex; flex-wrap: wrap; gap: 6px; align-items: center; margin-top: 8px; font-size: 11px; }
    .meta-label { font-weight: 600; color: var(--text-secondary, #6b7280); }
    .ctx-chip { padding: 2px 6px; border-radius: 4px; background: rgba(16,185,129,0.12); color: #047857; font-family: monospace; }
    .stats-strip { display: flex; flex-wrap: wrap; gap: 8px; }
    .stat-card { padding: 6px 10px; border-radius: 6px; border: 1px solid var(--border-color, #e5e7eb); background: var(--bg-body, #f9fafb); display: flex; flex-direction: column; min-width: 110px; }
    .stat-key { font-size: 10px; text-transform: uppercase; color: var(--text-secondary, #6b7280); }
    .stat-val { font-size: 13px; font-weight: 600; }
    .results-table { width: 100%; border-collapse: collapse; font-size: 12px; }
    .results-table th, .results-table td { text-align: left; padding: 7px 8px; border-bottom: 1px solid var(--border-color, #e5e7eb); }
    .results-table th.num, .results-table td.num { text-align: right; }
    .primary-cell { font-weight: 500; display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
    .secondary-cell { font-size: 11px; color: var(--text-secondary, #6b7280); font-family: monospace; }
    .strong { font-weight: 600; }
    .delta-pos { color: #059669; }
    .delta-neg { color: #dc2626; }
    .truth-cell { display: inline-flex; align-items: center; gap: 8px; }
    .truth-bar { width: 64px; height: 6px; border-radius: 3px; background: rgba(0,0,0,0.08); overflow: hidden; display: inline-block; }
    .truth-fill { display: block; height: 100%; background: #667eea; }
    .driver-fill { background: #10b981; }
    .badge { display: inline-block; padding: 1px 6px; border-radius: 4px; font-size: 10px; font-weight: 600; margin-right: 4px; }
    .badge-type { background: rgba(79,70,229,0.14); color: #3730a3; }
    .badge-fuzzy { background: rgba(139,92,246,0.16); color: #6d28d9; }
    .badge-mfrag { background: rgba(99,102,241,0.1); color: #4338ca; }
    .badge-role { background: rgba(16,185,129,0.12); color: #047857; }
    .badge-observed { background: rgba(245,158,11,0.16); color: #b45309; }
    .badge-inferred { background: rgba(59,130,246,0.12); color: #1d4ed8; }
    .sub-block h4 { margin: 10px 0 6px; font-size: 12px; text-transform: uppercase; letter-spacing: 0.4px; color: var(--text-secondary, #6b7280); }
    .code-list { margin: 0; padding: 8px 10px; border-radius: 6px; background: var(--bg-body, #f8f9fa); border: 1px solid var(--border-color, #e5e7eb); font-size: 11px; overflow-x: auto; }
    .violation-list { margin: 0; padding-left: 18px; font-size: 11px; font-family: monospace; }
    .empty-hint { font-size: 12px; color: var(--text-secondary, #6b7280); padding: 6px 0; }
    .browser-row { display: flex; flex-direction: column; gap: 6px; }
    .browser-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
    .browser-label { font-size: 11.5px; font-weight: 600; color: var(--text-secondary, #64748b); }
    .var-search-input { height: 28px; padding: 0 8px; border-radius: 6px; border: 1px solid var(--border-color, rgba(0,0,0,0.18)); background: transparent; color: inherit; font: inherit; font-size: 12px; min-width: 190px; }
    .chip-wrap { display: flex; flex-wrap: wrap; gap: 6px; }
    .var-chip { display: inline-flex; align-items: center; gap: 5px; padding: 4px 10px; border-radius: 999px; border: 1px solid var(--border-color, rgba(0,0,0,0.16)); background: transparent; color: inherit; cursor: pointer; font: inherit; font-size: 12px; }
    .var-chip:hover, .var-chip.active { background: rgba(99,102,241,0.14); border-color: rgba(99,102,241,0.55); font-weight: 600; }
    .chip-meta { font-size: 10.5px; opacity: 0.7; }
    .chip-parent { font-size: 10px; padding: 0 5px; border-radius: 8px; background: rgba(59,130,246,0.12); color: #1d4ed8; }
    .chip-fuzzy { font-size: 10px; padding: 0 5px; border-radius: 8px; background: rgba(139,92,246,0.16); color: #6d28d9; }
    .type-members-box { padding: 8px 10px; border-radius: 6px; background: rgba(139,92,246,0.06); border: 1px solid rgba(139,92,246,0.22); display: flex; flex-direction: column; gap: 6px; }
    .type-members-head { display: flex; align-items: center; gap: 8px; font-size: 12px; }
    .type-member-chips { display: flex; flex-wrap: wrap; gap: 6px; }
    .member-chip { display: inline-flex; align-items: center; gap: 6px; padding: 3px 9px; border-radius: 999px; border: 1px solid rgba(139,92,246,0.3); background: var(--bg-card, #fff); color: inherit; cursor: pointer; font-size: 11.5px; }
    .member-chip.active { background: rgba(99,102,241,0.18); border-color: #4f46e5; font-weight: 600; }
    .degree-pill { font-size: 10px; padding: 1px 5px; border-radius: 8px; background: rgba(16,185,129,0.14); color: #047857; font-family: monospace; }
    .degree-pill.fuzzy { background: rgba(139,92,246,0.16); color: #6d28d9; }
    .psl-var-grid { display: flex; flex-wrap: wrap; gap: 6px; }
    .psl-var-pill { display: inline-flex; align-items: center; border: 1px solid var(--border-color, rgba(0,0,0,0.16)); border-radius: 999px; overflow: hidden; font-size: 12px; }
    .psl-var-name { border: none; background: transparent; color: inherit; padding: 3px 8px; cursor: pointer; font: inherit; display: inline-flex; align-items: center; gap: 5px; }
    .psl-var-name:hover, .psl-var-name.active { background: rgba(99,102,241,0.14); font-weight: 600; }
    .ev-btn { border: none; border-left: 1px solid var(--border-color, rgba(0,0,0,0.12)); background: transparent; color: inherit; padding: 3px 7px; cursor: pointer; font-size: 10.5px; font-family: monospace; font-weight: 600; }
    .ev-hi:hover { background: rgba(16,185,129,0.22); color: #047857; }
    .ev-mid:hover { background: rgba(245,158,11,0.2); color: #b45309; }
    .ev-lo:hover { background: rgba(239,68,68,0.2); color: #b91c1c; }
    .pinned-bar { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; padding: 6px 8px; border-radius: 6px; background: rgba(245,158,11,0.08); }
    .pinned-chip { display: inline-flex; align-items: center; gap: 5px; padding: 2px 8px; border-radius: 12px; font-size: 11.5px; }
    .pinned-chip.ev-true { background: rgba(16,185,129,0.16); color: #047857; }
    .pinned-chip.ev-false { background: rgba(239,68,68,0.14); color: #b91c1c; }
    .chip-x { border: none; background: transparent; color: inherit; cursor: pointer; font-weight: 700; font-size: 15px; line-height: 1; padding: 0 4px; }
    .clear-link { border: none; background: transparent; color: #4f46e5; cursor: pointer; font-size: 11.5px; text-decoration: underline; }
    .pinned-sliders { display: flex; flex-direction: column; gap: 6px; padding: 8px 10px; border-radius: 6px; background: rgba(99,102,241,0.06); }
    .pinned-sliders-head { display: flex; justify-content: space-between; align-items: center; }
    .slider-row { display: flex; align-items: center; gap: 10px; font-size: 12px; }
    .slider-name { min-width: 140px; font-weight: 500; }
    .slider-row input[type="range"] { flex: 1; max-width: 240px; }
    .slider-val { width: 42px; text-align: right; font-family: monospace; font-weight: 600; }
    .preset-cards { display: grid; grid-template-columns: repeat(auto-fit, minmax(200px, 1fr)); gap: 8px; }
    .preset-card {
      text-align: left; padding: 8px 10px; border-radius: 8px; cursor: pointer;
      border: 1px solid var(--border-color, #e2e8f0); background: var(--bg-body, #f8fafc); color: inherit;
    }
    .preset-card:hover, .preset-card.active { border-color: #4f46e5; background: rgba(99,102,241,0.1); }
    .preset-name { font-size: 12.5px; font-weight: 600; margin-bottom: 2px; }
    .preset-desc { font-size: 11px; color: var(--text-secondary, #64748b); line-height: 1.35; }
    .fuzzy-scale-bar { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; padding: 8px 12px; border-radius: 8px; background: rgba(139,92,246,0.06); border: 1px solid rgba(139,92,246,0.18); font-size: 12px; }
    .scale-title { display: inline-flex; align-items: center; gap: 5px; font-weight: 600; color: #6d28d9; }
    .scale-title mat-icon { font-size: 16px; width: 16px; height: 16px; }
    .band-chip { display: inline-block; padding: 2px 7px; border-radius: 10px; font-size: 10.5px; font-weight: 600; }
    .band-low { background: rgba(239,68,68,0.14); color: #b91c1c; }
    .band-uncertain { background: rgba(245,158,11,0.16); color: #b45309; }
    .band-moderate { background: rgba(59,130,246,0.14); color: #1d4ed8; }
    .band-high { background: rgba(16,185,129,0.16); color: #047857; }
    .row-actions { white-space: nowrap; }
    .mini-pin-btn { margin-left: 4px; padding: 2px 6px; border-radius: 4px; border: 1px solid var(--border-color, #cbd5e1); background: transparent; color: inherit; cursor: pointer; font-size: 10.5px; font-family: monospace; font-weight: 600; }
    .mini-pin-btn.hi:hover { background: rgba(16,185,129,0.2); border-color: #10b981; }
    .mini-pin-btn.lo:hover { background: rgba(239,68,68,0.2); border-color: #ef4444; }
    .inline-ask-btn { margin-left: 5px; padding: 2px 8px; border-radius: 999px; border: 1px solid rgba(37,99,235,0.35); background: rgba(37,99,235,0.08); color: inherit; cursor: pointer; font-size: 11px; }
    .inline-ask-btn:hover { background: rgba(37,99,235,0.18); }
    .inline-ask-btn.trace-btn { border-color: rgba(124,58,237,0.4); background: rgba(124,58,237,0.1); }
    .inline-ask-btn.trace-btn:hover { background: rgba(124,58,237,0.2); }
    .drivers-drawer { margin-top: 8px; padding: 10px 12px; border-radius: 8px; border: 1px solid rgba(16,185,129,0.35); background: rgba(16,185,129,0.06); display: flex; flex-direction: column; gap: 6px; }
    .drivers-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; font-size: 12.5px; }
    .drivers-head strong { display: inline-flex; align-items: center; gap: 6px; }
    .drivers-list { display: flex; flex-direction: column; gap: 5px; }
    .driver-row { display: flex; align-items: center; gap: 10px; font-size: 12px; }
    .driver-name { min-width: 160px; font-weight: 500; }
    .driver-impact { font-family: monospace; font-size: 11.5px; color: #047857; font-weight: 600; }
    .trace-drawer { border-color: rgba(124,58,237,0.4); background: rgba(124,58,237,0.02); }
    .trace-drawer-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 10px; flex-wrap: wrap; }
    .trace-drawer-title { display: flex; align-items: flex-start; gap: 8px; }
    .trace-drawer-title mat-icon { color: #6d28d9; margin-top: 2px; }
    .trace-drawer-title h4 { margin: 0; font-size: 14px; font-weight: 600; }
    .trace-drawer-controls { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
    .prov-btn { height: 28px; line-height: 26px; font-size: 11px; padding: 0 8px; }
    .trace-summary-line { margin: 4px 0; font-size: 12.5px; line-height: 1.5; }
    .loading-inline { display: flex; align-items: center; gap: 8px; font-size: 12px; color: var(--text-secondary, #64748b); padding: 8px 0; }
    .fused-summary-bar { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
    .fused-score-pill { padding: 3px 10px; border-radius: 12px; background: rgba(16,185,129,0.14); color: #047857; font-size: 12px; }
    .modality-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(240px, 1fr)); gap: 8px; }
    .modality-card { padding: 8px 10px; border-radius: 8px; border: 1px solid var(--border-color, #e2e8f0); background: var(--bg-card, #fff); display: flex; flex-direction: column; gap: 4px; }
    .modality-head { display: flex; justify-content: space-between; align-items: center; gap: 8px; font-size: 12px; }
    .modality-summary { margin: 0; font-size: 11.5px; color: var(--text-secondary, #475569); line-height: 1.4; }
    .trace-gaps-box { padding: 8px 12px; border-radius: 6px; background: rgba(245,158,11,0.08); border: 1px solid rgba(245,158,11,0.25); font-size: 12px; }
    .trace-gaps-box h5 { margin: 0 0 6px; font-size: 12px; display: flex; align-items: center; gap: 6px; color: #b45309; }
    .trace-gaps-box h5 mat-icon { font-size: 16px; width: 16px; height: 16px; }
    .trace-gaps-box ul { margin: 0; padding-left: 18px; }
  `]
})
export class ProbabilisticReasoningPanelComponent implements OnInit, OnChanges, OnDestroy {
  @Input() factSheetId: number | null = null;
  @Input() seedNodeId: string | null = null;

  readonly Math = Math;
  maxDepth = 3;
  maxNodes = 100;

  showGuide = true;
  showMebnAdvanced = false;
  showPslAdvanced = false;
  autoApplyFilters = true;
  showRawIds = false;
  autoSeeded = false;

  catalog: GraphCatalogSnapshot | null = null;
  varFilter = '';
  pslVarFilter = '';
  filteredCatalogNodes: GraphNode[] = [];
  filteredPslNodes: GraphNode[] = [];
  mebnSelectedSeedChips: SelectedSeedChip[] = [];
  pslSelectedSeedChips: SelectedSeedChip[] = [];
  mebnAdvSeedSearch = '';
  mebnAdvSeedMatches: GraphNode[] = [];
  pslAdvSeedSearch = '';
  pslAdvSeedMatches: GraphNode[] = [];
  pslAdvEvSearch = '';
  pslAdvEvMatches: GraphNode[] = [];
  pslAdvEvValue = 0.95;
  readonly pslRulePresets = PSL_RULE_PRESETS;
  private readonly destroy$ = new Subject<void>();
  private readonly mebnAutoRun$ = new Subject<boolean>();
  private readonly pslAutoRun$ = new Subject<boolean>();
  private typeMembersSub?: Subscription;
  private sensitivitySub?: Subscription;
  private traceSub?: Subscription;
  private mebnTheorySub?: Subscription;
  private mebnQuerySub?: Subscription;
  private pslStatsSub?: Subscription;
  private pslInferSub?: Subscription;
  private lastKgraphSig: string | null = null;

  // Ontology, fuzzy type & learned weight metadata
  owlStatus: OwlReasoningStatus | null = null;
  entityTypeCards: EntityTypeCard[] = [];
  fuzzyTypeCount = 0;
  fuzzyByEntityId = new Map<string, { type: string; degree: number }>();
  selectedTypeMembers: TypedEntityMatch[] = [];
  typeMembersLoading = false;
  learnedCausalWeights: LearnedCausalEdgeWeight[] = [];
  learnedRuleWeights: LearnedRuleWeightRow[] = [];
  learnedRuleVersion = 0;

  // Typed Causal Inference (MEBN) state
  mebnSeedInput = '';
  mebnEntityType = '';
  mebnEvidenceMap: Record<string, 0 | 1> = {};
  mebnEvidenceItems: MebnEvidenceItem[] = [];
  mebnLoading = false;
  mebnQueryLoading = false;
  mebnError = '';
  mebnTheory: MTheoryStructure | null = null;
  mebnResult: BayesianInferenceResult | null = null;
  mebnRows: MebnPosteriorRow[] = [];
  mebnInferenceSteps: InferenceStep[] = [];

  // Most Likely Scenario (MPE) state
  scenarioLoading = false;
  scenarioResult: MpeResult | null = null;
  scenarioRows: ScenarioRow[] = [];

  // Sensitivity ("Drivers") state
  sensitivityTargetLabel: string | null = null;
  sensitivityLoading = false;
  sensitivityDrivers: SensitivityDriverRow[] = [];

  // Fuzzy Rule Propagation (PSL) state
  pslSeedInput = '';
  pslEvidenceInput = '';
  pslEvidenceItems: PslEvidenceItem[] = [];
  pslRulesInput = '';
  pslLoading = false;
  pslError = '';
  pslResult: PslInferenceResult | null = null;
  pslRows: PslTruthRow[] = [];
  pslStatsEntries: { key: string; label: string; value: string }[] = [];
  pslGroundRuleCount = 0;

  // Integrated Reasoning Trace drawer state
  traceTargetId: string | null = null;
  traceTargetLabel = '';
  traceMode: 'MEBN' | 'PSL' = 'MEBN';
  traceView: 'single' | 'fused' = 'single';
  traceLoading = false;
  traceError = '';
  singleTraceResponse: UnifiedExplainResponse | null = null;
  singleTraceTrail: ReasoningTrailDto | null = null;
  fusedTraceResponse: FusedExplainResponse | null = null;

  constructor(
    private readonly bayesianService: BayesianService,
    private readonly pslService: PslService,
    @Optional() private readonly graphCatalog?: GraphCatalogService,
    @Optional() private readonly router?: Router,
    @Optional() private readonly graphOntology?: GraphOntologyService,
    @Optional() private readonly kgraphActivation?: KgraphActivationService,
    @Optional() private readonly kbGrounding?: KbGroundingService
  ) {}

  ngOnInit(): void {
    this.mebnAutoRun$
      .pipe(debounceTime(250), takeUntil(this.destroy$))
      .subscribe(refreshTheory => {
        if (refreshTheory) this.loadMebnTheory();
        this.runMebnQuery();
      });
    this.pslAutoRun$
      .pipe(debounceTime(250), takeUntil(this.destroy$))
      .subscribe(refreshStats => {
        if (refreshStats) this.loadPslStats();
        this.runPslInference();
      });
    if (this.seedNodeId) {
      this.mebnSeedInput = this.seedNodeId;
      this.pslSeedInput = this.seedNodeId;
    }
    if (this.graphCatalog) {
      this.graphCatalog.snapshot$
        .pipe(takeUntil(this.destroy$))
        .subscribe(snap => {
          this.catalog = snap;
          this.rebuildFilteredNodes();
          this.rebuildEntityTypeCards();
          this.rebuildSeedChips();
          this.rebuildAdvPickers();
          if (snap && snap.nodes.length > 0 && !this.mebnSeedInput.trim() && !this.pslSeedInput.trim()) {
            this.autoSeedFromCatalog(false);
          }
        });
      this.graphCatalog.load(this.factSheetId);
    }
    if (this.kgraphActivation) {
      this.kgraphActivation.activeKgraph$
        .pipe(takeUntil(this.destroy$))
        .subscribe(active => {
          if (active?.active) {
            const sig = `${active.path}|${active.factSheetId ?? ''}|${active.lastModified ?? ''}`;
            if (sig !== this.lastKgraphSig) {
              this.lastKgraphSig = sig;
              this.mebnSeedInput = '';
              this.pslSeedInput = '';
              this.mebnEntityType = '';
              this.selectedTypeMembers = [];
              this.autoSeeded = false;
              this.scenarioResult = null;
              this.scenarioRows = [];
              this.closeTrace();
              this.rebuildSeedChips();
              this.rebuildAdvPickers();
              this.graphCatalog?.load(active.factSheetId ?? this.factSheetId, true);
              this.loadOwlContext();
              this.loadLearnedWeights();
            }
          }
        });
    }
    this.rebuildSeedChips();
    this.loadOwlContext();
    this.loadLearnedWeights();
    this.loadMebnTheory();
    this.loadPslStats();
  }

  ngOnChanges(changes: SimpleChanges): void {
    if (changes['seedNodeId'] && this.seedNodeId) {
      this.mebnSeedInput = this.seedNodeId;
      this.pslSeedInput = this.seedNodeId;
      this.autoSeeded = false;
      this.rebuildSeedChips();
      this.rebuildAdvPickers();
    }
    if (changes['factSheetId'] && !changes['factSheetId'].firstChange) {
      this.mebnSeedInput = this.seedNodeId || '';
      this.pslSeedInput = this.seedNodeId || '';
      this.mebnEntityType = '';
      this.autoSeeded = false;
      this.selectedTypeMembers = [];
      this.scenarioResult = null;
      this.scenarioRows = [];
      this.closeTrace();
      this.rebuildSeedChips();
      this.rebuildAdvPickers();
      this.graphCatalog?.load(this.factSheetId);
      this.loadOwlContext();
      this.loadLearnedWeights();
      this.loadMebnTheory();
      this.loadPslStats();
    }
  }

  ngOnDestroy(): void {
    this.typeMembersSub?.unsubscribe();
    this.sensitivitySub?.unsubscribe();
    this.traceSub?.unsubscribe();
    this.mebnTheorySub?.unsubscribe();
    this.mebnQuerySub?.unsubscribe();
    this.pslStatsSub?.unsubscribe();
    this.pslInferSub?.unsubscribe();
    this.destroy$.next();
    this.destroy$.complete();
  }

  /** Auto-pick top connected hub entities so causal & fuzzy layers populate immediately. */
  autoSeedFromCatalog(forceRunQuery = true): void {
    const nodes = this.catalog?.nodes || [];
    if (nodes.length === 0) return;
    const ranked = [...nodes]
      .sort((a, b) => (b.edgeCount || 0) - (a.edgeCount || 0))
      .slice(0, 3)
      .map(n => n.nodeId)
      .filter(Boolean);
    if (ranked.length === 0) return;
    const joined = ranked.join(', ');
    this.mebnSeedInput = joined;
    this.pslSeedInput = joined;
    this.autoSeeded = true;
    this.rebuildSeedChips();
    this.rebuildAdvPickers();
    this.loadMebnTheory();
    this.loadPslStats();
    if (forceRunQuery || !this.mebnResult) {
      this.runMebnQuery();
    }
    if (forceRunQuery || !this.pslResult) {
      this.runPslInference();
    }
  }

  private loadLearnedWeights(): void {
    if (!this.kbGrounding) return;
    if (typeof this.kbGrounding.getLearnedRuleWeights === 'function') {
      this.kbGrounding.getLearnedRuleWeights('default')
        .pipe(takeUntil(this.destroy$))
        .subscribe({
          next: res => {
            this.learnedRuleVersion = res?.version || 0;
            this.learnedRuleWeights = Object.entries(res?.weights || {})
              .map(([rule, weight]) => ({ rule, weight }))
              .sort((a, b) => b.weight - a.weight);
          },
          error: () => {
            this.learnedRuleWeights = [];
            this.learnedRuleVersion = 0;
          }
        });
    }
    if (this.factSheetId != null && typeof this.kbGrounding.getLearnedCausalWeights === 'function') {
      this.kbGrounding.getLearnedCausalWeights(this.factSheetId)
        .pipe(takeUntil(this.destroy$))
        .subscribe({
          next: rows => { this.learnedCausalWeights = rows || []; },
          error: () => { this.learnedCausalWeights = []; }
        });
    } else {
      this.learnedCausalWeights = [];
    }
  }

  private loadOwlContext(): void {
    if (this.factSheetId == null || !this.graphOntology || typeof this.graphOntology.owl !== 'function') {
      this.owlStatus = null;
      this.fuzzyTypeCount = 0;
      this.fuzzyByEntityId.clear();
      this.rebuildEntityTypeCards();
      return;
    }
    this.graphOntology.owl(this.factSheetId)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: status => {
          this.owlStatus = status;
          this.fuzzyByEntityId.clear();
          const traces = status?.entailmentTraces || [];
          let fuzzyCount = status?.inferredFuzzyTypeCount || 0;
          for (const t of traces) {
            if (t.kind === 'FUZZY_TYPE' && t.subjectId && t.objectLabel) {
              const existing = this.fuzzyByEntityId.get(t.subjectId);
              if (!existing || t.degree > existing.degree) {
                this.fuzzyByEntityId.set(t.subjectId, { type: t.objectLabel, degree: t.degree });
              }
            }
          }
          if (fuzzyCount === 0 && this.fuzzyByEntityId.size > 0) {
            fuzzyCount = this.fuzzyByEntityId.size;
          }
          this.fuzzyTypeCount = fuzzyCount;
          this.rebuildEntityTypeCards();
          if (this.mebnResult) {
            this.mebnRows = this.buildMebnRows(this.mebnResult);
          }
        },
        error: () => {
          this.owlStatus = null;
          this.rebuildEntityTypeCards();
        }
      });
  }

  private rebuildEntityTypeCards(): void {
    const byType = new Map<string, EntityTypeCard>();
    for (const ct of this.catalog?.entityTypes || []) {
      byType.set(ct.type.toLowerCase(), {
        type: ct.type,
        count: ct.count,
        fuzzyCount: 0
      });
    }
    for (const cls of this.owlStatus?.schema?.classes || []) {
      const key = cls.name.toLowerCase();
      const existing = byType.get(key);
      const parent = cls.superClasses?.[0];
      if (existing) {
        existing.parentType = parent;
        if (cls.entityCount != null && cls.entityCount > existing.count) {
          existing.count = cls.entityCount;
        }
      } else {
        byType.set(key, {
          type: cls.name,
          count: cls.entityCount || 0,
          parentType: parent,
          fuzzyCount: 0
        });
      }
    }
    for (const t of this.owlStatus?.entailmentTraces || []) {
      if (t.kind === 'FUZZY_TYPE' && t.objectLabel) {
        const card = byType.get(t.objectLabel.toLowerCase());
        if (card) card.fuzzyCount++;
      }
    }
    this.entityTypeCards = Array.from(byType.values()).sort((a, b) => b.count - a.count || a.type.localeCompare(b.type));
  }

  rebuildFilteredNodes(): void {
    const nodes = this.catalog?.nodes || [];
    const selectedType = this.mebnEntityType.trim().toLowerCase();
    const memberIds = selectedType
      ? new Set(this.selectedTypeMembers.map(m => m.nodeId).filter(Boolean))
      : null;

    // Tab 1 (Causal): automatically filter Focus Entities by selected Entity Type + search text
    const q = this.varFilter.trim().toLowerCase();
    this.filteredCatalogNodes = nodes.filter(n => {
      if (selectedType) {
        const directMatch = this.nodeType(n).toLowerCase() === selectedType;
        const memberMatch = memberIds ? memberIds.has(n.nodeId) : false;
        if (!directMatch && !memberMatch) return false;
      }
      if (!q) return true;
      return this.nodeLabel(n).toLowerCase().includes(q)
        || this.nodeType(n).toLowerCase().includes(q)
        || (n.nodeId || '').toLowerCase().includes(q);
    });

    // Tab 2 (Fuzzy PSL): independent search filter over all entities
    const pq = this.pslVarFilter.trim().toLowerCase();
    this.filteredPslNodes = !pq
      ? nodes
      : nodes.filter(n =>
          this.nodeLabel(n).toLowerCase().includes(pq)
          || this.nodeType(n).toLowerCase().includes(pq)
          || (n.nodeId || '').toLowerCase().includes(pq)
        );
  }

  rebuildSeedChips(): void {
    const nodeById = new Map<string, GraphNode>();
    for (const n of this.catalog?.nodes || []) {
      nodeById.set(n.nodeId, n);
    }
    this.mebnSelectedSeedChips = this.parseSeeds(this.mebnSeedInput).map(nodeId => {
      const node = nodeById.get(nodeId);
      return {
        nodeId,
        label: node ? this.nodeLabel(node) : nodeId,
        type: node ? this.nodeType(node) : ''
      };
    });
    this.pslSelectedSeedChips = this.parseSeeds(this.pslSeedInput).map(nodeId => {
      const node = nodeById.get(nodeId);
      return {
        nodeId,
        label: node ? this.nodeLabel(node) : nodeId,
        type: node ? this.nodeType(node) : ''
      };
    });
  }

  rebuildAdvPickers(): void {
    const nodes = this.catalog?.nodes || [];
    const mebnSelected = new Set(this.parseSeeds(this.mebnSeedInput));
    const pslSelected = new Set(this.parseSeeds(this.pslSeedInput));

    const mq = this.mebnAdvSeedSearch.trim().toLowerCase();
    this.mebnAdvSeedMatches = mq
      ? nodes.filter(n => !mebnSelected.has(n.nodeId) && this.matchesNodeQuery(n, mq)).slice(0, 10)
      : nodes.filter(n => !mebnSelected.has(n.nodeId)).slice(0, 6);

    const pq = this.pslAdvSeedSearch.trim().toLowerCase();
    this.pslAdvSeedMatches = pq
      ? nodes.filter(n => !pslSelected.has(n.nodeId) && this.matchesNodeQuery(n, pq)).slice(0, 10)
      : nodes.filter(n => !pslSelected.has(n.nodeId)).slice(0, 6);

    const eq = this.pslAdvEvSearch.trim().toLowerCase();
    this.pslAdvEvMatches = eq
      ? nodes.filter(n => this.matchesNodeQuery(n, eq)).slice(0, 10)
      : [];
  }

  private matchesNodeQuery(n: GraphNode, q: string): boolean {
    return this.nodeLabel(n).toLowerCase().includes(q)
      || this.nodeType(n).toLowerCase().includes(q)
      || (n.nodeId || '').toLowerCase().includes(q);
  }

  toggleAutoApply(): void {
    this.autoApplyFilters = !this.autoApplyFilters;
    if (this.autoApplyFilters) {
      this.triggerMebnAutoRun(true);
      this.triggerPslAutoRun(true);
    }
  }

  onScopeParamsChanged(): void {
    this.triggerMebnAutoRun(true);
    if (this.pslResult || this.showPslAdvanced) {
      this.triggerPslAutoRun(true);
    }
  }

  private triggerMebnAutoRun(refreshTheory = false): void {
    if (!this.autoApplyFilters) return;
    this.mebnAutoRun$.next(refreshTheory);
  }

  private triggerPslAutoRun(refreshStats = false): void {
    if (!this.autoApplyFilters) return;
    this.pslAutoRun$.next(refreshStats);
  }

  nodeLabel(n: GraphNode): string {
    return this.graphCatalog ? this.graphCatalog.nodeLabel(n) : (n.title || n.nodeId);
  }

  nodeType(n: GraphNode): string {
    return this.graphCatalog ? this.graphCatalog.nodeEntityType(n) : (n.nodeType || 'ENTITY');
  }

  private labelForNodeId(nodeId: string): string {
    const found = (this.catalog?.nodes || []).find(n => n.nodeId === nodeId);
    return found ? this.nodeLabel(found) : nodeId;
  }

  selectMebnEntityType(type: string): void {
    this.mebnEntityType = type || '';
    this.rebuildFilteredNodes();
    this.loadTypeMembers(this.mebnEntityType);
    if (this.autoApplyFilters) {
      this.runMebnQuery();
    }
  }

  private loadTypeMembers(type: string): void {
    this.typeMembersSub?.unsubscribe();
    this.selectedTypeMembers = [];
    if (!type.trim() || this.factSheetId == null || !this.graphOntology || typeof this.graphOntology.entitiesByType !== 'function') {
      this.typeMembersLoading = false;
      return;
    }
    this.typeMembersLoading = true;
    this.typeMembersSub = this.graphOntology.entitiesByType(this.factSheetId, type.trim(), true, 0)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: res => {
          this.selectedTypeMembers = res?.matches || [];
          this.typeMembersLoading = false;
          this.rebuildFilteredNodes();
        },
        error: () => {
          this.selectedTypeMembers = [];
          this.typeMembersLoading = false;
        }
      });
  }

  isMebnSeedSelected(nodeId: string): boolean {
    return this.parseSeeds(this.mebnSeedInput).includes(nodeId);
  }

  toggleMebnSeed(n: GraphNode): void {
    this.toggleMebnSeedId(n.nodeId);
  }

  toggleMebnSeedId(nodeId: string): void {
    this.autoSeeded = false;
    const seeds = this.parseSeeds(this.mebnSeedInput);
    const idx = seeds.indexOf(nodeId);
    if (idx >= 0) seeds.splice(idx, 1);
    else seeds.push(nodeId);
    this.mebnSeedInput = seeds.join(', ');
    this.rebuildSeedChips();
    this.rebuildAdvPickers();
    this.triggerMebnAutoRun(true);
  }

  addMebnSeedFromPicker(n: GraphNode): void {
    if (!this.isMebnSeedSelected(n.nodeId)) {
      this.toggleMebnSeedId(n.nodeId);
    }
    this.mebnAdvSeedSearch = '';
    this.rebuildAdvPickers();
  }

  removeMebnSeed(nodeId: string): void {
    this.autoSeeded = false;
    const seeds = this.parseSeeds(this.mebnSeedInput).filter(id => id !== nodeId);
    this.mebnSeedInput = seeds.join(', ');
    this.rebuildSeedChips();
    this.rebuildAdvPickers();
    this.triggerMebnAutoRun(true);
  }

  clearMebnSeeds(): void {
    this.autoSeeded = false;
    this.mebnSeedInput = '';
    this.rebuildSeedChips();
    this.rebuildAdvPickers();
    this.triggerMebnAutoRun(true);
  }

  onRawMebnSeedEdit(): void {
    this.autoSeeded = false;
    this.rebuildSeedChips();
    this.rebuildAdvPickers();
    this.triggerMebnAutoRun(true);
  }

  pinMebnEvidence(key: string, label: string, value: 0 | 1, runImmediately = true): void {
    this.mebnEvidenceMap = { ...this.mebnEvidenceMap, [key]: value };
    this.rebuildMebnEvidenceItems(key, label);
    if (!this.isMebnSeedSelected(key) && this.catalog?.nodes.some(n => n.nodeId === key)) {
      this.autoSeeded = false;
      const seeds = this.parseSeeds(this.mebnSeedInput);
      seeds.push(key);
      this.mebnSeedInput = seeds.join(', ');
      this.rebuildSeedChips();
      this.rebuildAdvPickers();
    }
    if (runImmediately && this.autoApplyFilters) {
      this.runMebnQuery();
    }
  }

  removeMebnEvidence(key: string): void {
    const next = { ...this.mebnEvidenceMap };
    delete next[key];
    this.mebnEvidenceMap = next;
    this.mebnEvidenceItems = this.mebnEvidenceItems.filter(i => i.key !== key);
    if (this.autoApplyFilters && this.mebnResult) {
      this.runMebnQuery();
    }
  }

  clearMebnEvidence(): void {
    this.mebnEvidenceMap = {};
    this.mebnEvidenceItems = [];
    if (this.autoApplyFilters && this.mebnResult) {
      this.runMebnQuery();
    }
  }

  private rebuildMebnEvidenceItems(latestKey?: string, latestLabel?: string): void {
    const labelByKey = new Map<string, string>();
    for (const item of this.mebnEvidenceItems) labelByKey.set(item.key, item.label);
    if (latestKey && latestLabel) labelByKey.set(latestKey, latestLabel);
    this.mebnEvidenceItems = Object.entries(this.mebnEvidenceMap).map(([key, value]) => ({
      key,
      label: labelByKey.get(key) || this.labelForNodeId(key),
      value
    }));
  }

  isPslSeedSelected(nodeId: string): boolean {
    return this.parseSeeds(this.pslSeedInput).includes(nodeId);
  }

  togglePslSeed(n: GraphNode): void {
    this.autoSeeded = false;
    const seeds = this.parseSeeds(this.pslSeedInput);
    const idx = seeds.indexOf(n.nodeId);
    if (idx >= 0) seeds.splice(idx, 1);
    else seeds.push(n.nodeId);
    this.pslSeedInput = seeds.join(', ');
    this.rebuildSeedChips();
    this.rebuildAdvPickers();
    this.triggerPslAutoRun(true);
  }

  addPslSeedFromPicker(n: GraphNode): void {
    if (!this.isPslSeedSelected(n.nodeId)) {
      this.togglePslSeed(n);
    }
    this.pslAdvSeedSearch = '';
    this.rebuildAdvPickers();
  }

  removePslSeed(nodeId: string): void {
    this.autoSeeded = false;
    const seeds = this.parseSeeds(this.pslSeedInput).filter(id => id !== nodeId);
    this.pslSeedInput = seeds.join(', ');
    this.rebuildSeedChips();
    this.rebuildAdvPickers();
    this.triggerPslAutoRun(true);
  }

  clearPslSeeds(): void {
    this.autoSeeded = false;
    this.pslSeedInput = '';
    this.rebuildSeedChips();
    this.rebuildAdvPickers();
    this.triggerPslAutoRun(true);
  }

  onRawPslSeedEdit(): void {
    this.autoSeeded = false;
    this.rebuildSeedChips();
    this.rebuildAdvPickers();
    this.triggerPslAutoRun(true);
  }

  onRawPslEvidenceEdit(): void {
    this.syncPslEvidenceItemsFromInput();
    this.triggerPslAutoRun(false);
  }

  pinPslFromAdvPicker(n: GraphNode): void {
    this.addPslEvidence(n, this.pslAdvEvValue);
    this.pslAdvEvSearch = '';
    this.rebuildAdvPickers();
  }

  addPslEvidence(n: GraphNode, value: number): void {
    this.setPslEvidenceEntry(n.nodeId, this.nodeLabel(n), value);
    if (!this.isPslSeedSelected(n.nodeId)) {
      this.autoSeeded = false;
      const seeds = this.parseSeeds(this.pslSeedInput);
      seeds.push(n.nodeId);
      this.pslSeedInput = seeds.join(', ');
      this.rebuildSeedChips();
      this.rebuildAdvPickers();
    }
    this.triggerPslAutoRun(false);
  }

  pinPslRowAndRerun(nodeId: string, label: string, value: number): void {
    this.setPslEvidenceEntry(nodeId, label, value);
    if (!this.isPslSeedSelected(nodeId)) {
      const seeds = this.parseSeeds(this.pslSeedInput);
      seeds.push(nodeId);
      this.pslSeedInput = seeds.join(', ');
      this.rebuildSeedChips();
      this.rebuildAdvPickers();
    }
    this.runPslInference();
  }

  private setPslEvidenceEntry(nodeId: string, label: string, value: number): void {
    const clamped = Math.max(0, Math.min(1, Number(value)));
    const map = this.parseEvidence(this.pslEvidenceInput);
    map[nodeId] = clamped;
    this.pslEvidenceInput = Object.entries(map)
      .map(([k, v]) => `${k}=${v.toFixed(2)}`)
      .join(', ');
    const others = this.pslEvidenceItems.filter(i => i.nodeId !== nodeId);
    this.pslEvidenceItems = [...others, { nodeId, label, value: clamped }];
  }

  updatePslEvidenceValue(nodeId: string, val: number): void {
    const existing = this.pslEvidenceItems.find(i => i.nodeId === nodeId);
    this.setPslEvidenceEntry(nodeId, existing?.label || this.labelForNodeId(nodeId), Number(val));
    this.triggerPslAutoRun(false);
  }

  removePslEvidence(nodeId: string): void {
    const map = this.parseEvidence(this.pslEvidenceInput);
    delete map[nodeId];
    this.pslEvidenceInput = Object.entries(map)
      .map(([k, v]) => `${k}=${v.toFixed(2)}`)
      .join(', ');
    this.pslEvidenceItems = this.pslEvidenceItems.filter(i => i.nodeId !== nodeId);
    this.triggerPslAutoRun(false);
  }

  clearPslEvidence(): void {
    this.pslEvidenceInput = '';
    this.pslEvidenceItems = [];
    this.triggerPslAutoRun(false);
  }

  syncPslEvidenceItemsFromInput(): void {
    const map = this.parseEvidence(this.pslEvidenceInput);
    this.pslEvidenceItems = Object.entries(map).map(([nodeId, value]) => ({
      nodeId,
      label: this.labelForNodeId(nodeId),
      value
    }));
  }

  applyPslPreset(preset: PslRulePreset): void {
    this.pslRulesInput = preset.rules;
    this.triggerPslAutoRun(false);
  }

  askAboutVariable(label: string, score: number): void {
    if (!this.router || !label) return;
    const pct = Math.round(score * 100);
    this.router.navigate(['/ask'], {
      queryParams: {
        q: `Why does ${label} have a probabilistic score of ${pct}%, and what evidence supports it?`,
        strategy: 'PROBABILISTIC'
      }
    });
  }

  // ── Most Likely Global Scenario (MPE) ────────────────────────────────────

  runMostLikelyScenario(): void {
    if (typeof this.bayesianService.mostProbableExplanation !== 'function') return;
    this.scenarioLoading = true;
    this.mebnError = '';
    const seeds = this.parseSeeds(this.mebnSeedInput);
    const evidence = Object.keys(this.mebnEvidenceMap).length > 0 ? this.mebnEvidenceMap : undefined;

    this.bayesianService.mostProbableExplanation({
      seedNodeIds: seeds,
      evidence,
      maxDepth: this.maxDepth,
      maxNodes: this.maxNodes
    }).pipe(takeUntil(this.destroy$)).subscribe({
      next: res => {
        this.scenarioResult = res;
        this.scenarioRows = this.buildScenarioRows(res);
        this.scenarioLoading = false;
      },
      error: err => {
        this.mebnError = err?.error?.error || err?.message || 'Most likely scenario solver failed.';
        this.scenarioLoading = false;
      }
    });
  }

  private buildScenarioRows(res: MpeResult): ScenarioRow[] {
    const assignments = res.assignments || {};
    const posteriors = res.posteriors || {};
    const priors = res.priors || {};
    const varToNode = res.variableToNodeId || {};
    const varToTitle = res.variableToTitle || {};
    const nodeToVar = new Map<string, string>();
    for (const [v, nid] of Object.entries(varToNode)) {
      if (nid) nodeToVar.set(nid, v);
    }
    return Object.entries(assignments)
      .map(([nodeId, state]) => {
        const varName = nodeToVar.get(nodeId) || nodeId;
        const posterior = posteriors[varName] ?? (state === 1 ? 0.8 : 0.2);
        const prior = priors[varName] ?? 0.5;
        return {
          nodeId,
          label: varToTitle[varName] || this.labelForNodeId(nodeId),
          assignedTrue: state === 1,
          posterior,
          prior
        };
      })
      .sort((a, b) => Number(b.assignedTrue) - Number(a.assignedTrue) || b.posterior - a.posterior);
  }

  // ── Integrated Reasoning Trace (Single-Engine & Fused Multi-Engine) ──────

  openTrace(targetId: string, label: string, mode: 'MEBN' | 'PSL'): void {
    if (!targetId || !this.kbGrounding) return;
    this.traceTargetId = targetId;
    this.traceTargetLabel = label || targetId;
    this.traceMode = mode;
    this.traceView = 'single';
    this.singleTraceResponse = null;
    this.singleTraceTrail = null;
    this.fusedTraceResponse = null;
    this.traceError = '';
    this.loadSingleTrace();
  }

  switchTraceView(view: 'single' | 'fused'): void {
    if (this.traceView === view) return;
    this.traceView = view;
    this.traceError = '';
    if (view === 'single' && !this.singleTraceResponse) {
      this.loadSingleTrace();
    } else if (view === 'fused' && !this.fusedTraceResponse) {
      this.loadFusedTrace();
    }
  }

  private loadSingleTrace(): void {
    if (!this.traceTargetId || !this.kbGrounding) return;
    this.traceSub?.unsubscribe();
    this.traceLoading = true;
    this.traceError = '';
    this.traceSub = this.kbGrounding.unifiedExplain({
      target: this.traceTargetId,
      factSheetId: this.factSheetId ?? 0,
      depth: this.maxDepth,
      mode: this.traceMode
    }).pipe(takeUntil(this.destroy$)).subscribe({
      next: res => {
        this.singleTraceResponse = res;
        this.singleTraceTrail = res?.trail || null;
        this.traceLoading = false;
      },
      error: err => {
        this.traceError = err?.error?.error || err?.error?.message || err?.message || 'Could not load reasoning trace.';
        this.traceLoading = false;
      }
    });
  }

  private loadFusedTrace(): void {
    if (!this.traceTargetId || !this.kbGrounding) return;
    this.traceSub?.unsubscribe();
    this.traceLoading = true;
    this.traceError = '';
    this.traceSub = this.kbGrounding.explainFused({
      target: this.traceTargetId,
      factSheetId: this.factSheetId ?? 0,
      depth: this.maxDepth
    }).pipe(takeUntil(this.destroy$)).subscribe({
      next: res => {
        this.fusedTraceResponse = res;
        this.traceLoading = false;
      },
      error: err => {
        this.traceError = err?.error?.error || err?.error?.message || err?.message || 'Fused multi-engine trace unavailable.';
        this.traceLoading = false;
      }
    });
  }

  downloadProv(format: 'prov-n' | 'prov-json'): void {
    if (!this.traceTargetId || !this.kbGrounding || typeof this.kbGrounding.exportExplainProv !== 'function') return;
    this.kbGrounding.exportExplainProv({
      target: this.traceTargetId,
      factSheetId: this.factSheetId ?? 0,
      depth: this.maxDepth,
      mode: this.traceMode,
      format
    }, this.traceView === 'fused').pipe(takeUntil(this.destroy$)).subscribe({
      next: text => {
        const mime = format === 'prov-json' ? 'application/json' : 'text/plain';
        const ext = format === 'prov-json' ? 'prov.json' : 'provn';
        const blob = new Blob([text], { type: mime });
        const url = URL.createObjectURL(blob);
        const a = document.createElement('a');
        a.href = url;
        a.download = `reasoning-trace-${this.traceTargetLabel.replace(/[^a-zA-Z0-9_-]/g, '_')}.${ext}`;
        a.click();
        URL.revokeObjectURL(url);
      },
      error: err => {
        this.traceError = err?.error?.message || err?.message || 'PROV export failed.';
      }
    });
  }

  formatModalityName(modality: string): string {
    switch ((modality || '').toUpperCase()) {
      case 'MEBN': return 'Typed Causal Inference (MEBN)';
      case 'PSL': return 'Fuzzy Rule Propagation (PSL)';
      case 'GROUNDING': return 'Logical Fact Grounding';
      case 'CAUSAL': return 'Causal Attribution Chains';
      case 'HYBRID': return 'Structural + Semantic Hybrid';
      default: return modality || 'Engine';
    }
  }

  closeTrace(): void {
    this.traceSub?.unsubscribe();
    this.traceTargetId = null;
    this.traceTargetLabel = '';
    this.singleTraceResponse = null;
    this.singleTraceTrail = null;
    this.fusedTraceResponse = null;
    this.traceError = '';
    this.traceLoading = false;
  }

  // ── Sensitivity / Causal Drivers ─────────────────────────────────────────

  inspectDrivers(row: MebnPosteriorRow): void {
    if (!row.nodeId || typeof this.bayesianService.quickSensitivity !== 'function') return;
    this.sensitivitySub?.unsubscribe();
    this.sensitivityTargetLabel = row.label;
    this.sensitivityLoading = true;
    this.sensitivityDrivers = [];
    this.sensitivitySub = this.bayesianService.quickSensitivity(row.nodeId, this.maxDepth, Math.min(this.maxNodes, 60))
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: (res: SensitivityResult) => {
          const sens = res?.sensitivities || {};
          const priors = res?.priors || {};
          this.sensitivityDrivers = Object.entries(sens)
            .map(([nodeId, impact]) => ({
              nodeId,
              label: this.labelForNodeId(nodeId),
              impact,
              prior: priors[nodeId] ?? 0.5
            }))
            .sort((a, b) => Math.abs(b.impact) - Math.abs(a.impact))
            .slice(0, 8);
          this.sensitivityLoading = false;
        },
        error: () => {
          this.sensitivityDrivers = [];
          this.sensitivityLoading = false;
        }
      });
  }

  closeDrivers(): void {
    this.sensitivitySub?.unsubscribe();
    this.sensitivityTargetLabel = null;
    this.sensitivityDrivers = [];
    this.sensitivityLoading = false;
  }

  fragmentTypeSignatures(frag: MebnFragment): string[] {
    const types = new Set<string>();
    for (const rv of [...(frag.residentNodes || []), ...(frag.inputNodes || [])]) {
      const cleaned = (rv.signature || '').replace(/[()]/g, '').trim();
      for (const part of cleaned.split(',')) {
        const t = part.trim();
        if (t) types.add(t);
      }
    }
    return Array.from(types);
  }

  get hasCustomPslRules(): boolean {
    return this.parseLines(this.pslRulesInput).length > 0;
  }

  loadMebnTheory(): void {
    this.mebnTheorySub?.unsubscribe();
    this.mebnLoading = true;
    this.mebnError = '';
    const seeds = this.parseSeeds(this.mebnSeedInput);
    this.mebnTheorySub = this.bayesianService.mebnTheory(seeds[0] ?? null, this.maxDepth, this.maxNodes)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: theory => {
          this.mebnTheory = theory;
          this.mebnLoading = false;
        },
        error: err => {
          this.mebnError = err?.error?.error || err?.message || 'Failed to load causal templates.';
          this.mebnLoading = false;
        }
      });
  }

  runMebnQuery(): void {
    this.mebnQuerySub?.unsubscribe();
    this.mebnQueryLoading = true;
    this.mebnError = '';
    const seeds = this.parseSeeds(this.mebnSeedInput);
    const entityType = this.mebnEntityType.trim();
    const evidence = Object.keys(this.mebnEvidenceMap).length > 0 ? this.mebnEvidenceMap : undefined;
    const factSheetId = this.factSheetId ?? undefined;

    const obs$ = entityType
      ? this.bayesianService.queryMebnByType({
          seedNodeIds: seeds,
          entityType,
          evidence,
          maxDepth: this.maxDepth,
          maxNodes: this.maxNodes,
          factSheetId
        })
      : this.bayesianService.queryMebn({
          seedNodeIds: seeds,
          evidence,
          maxDepth: this.maxDepth,
          maxNodes: this.maxNodes,
          factSheetId
        });

    this.mebnQuerySub = obs$.pipe(takeUntil(this.destroy$)).subscribe({
      next: res => {
        this.mebnResult = res;
        this.mebnRows = this.buildMebnRows(res);
        this.mebnInferenceSteps = res.inferenceTrace || [];
        this.mebnQueryLoading = false;
      },
      error: err => {
        this.mebnError = err?.error?.error || err?.message || 'Typed causal inference failed.';
        this.mebnQueryLoading = false;
      }
    });
  }

  loadPslStats(): void {
    this.pslStatsSub?.unsubscribe();
    this.pslLoading = true;
    this.pslError = '';
    const seeds = this.parseSeeds(this.pslSeedInput);
    this.pslStatsSub = this.pslService.stats(seeds[0] ?? null, this.maxDepth, this.maxNodes)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: stats => {
          this.pslStatsEntries = this.formatStats(stats);
          this.pslGroundRuleCount = Number(stats?.['groundRules'] ?? 0) || 0;
          this.pslLoading = false;
        },
        error: err => {
          this.pslError = err?.error?.error || err?.message || 'Failed to load fuzzy rule statistics.';
          this.pslLoading = false;
        }
      });
  }

  runPslInference(): void {
    this.pslInferSub?.unsubscribe();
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

    this.pslInferSub = obs$.pipe(takeUntil(this.destroy$)).subscribe({
      next: res => {
        this.pslResult = res;
        this.pslRows = this.buildPslRows(res);
        this.pslStatsEntries = this.formatStats(res.stats || {});
        if (res.stats?.['groundRules'] != null) {
          this.pslGroundRuleCount = Number(res.stats['groundRules']) || 0;
        }
        this.pslLoading = false;
      },
      error: err => {
        this.pslError = err?.error?.error || err?.message || 'Fuzzy rule inference failed.';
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
    const evidence = res.evidence || {};
    const titles = res.variableToTitle || {};
    const nodeIds = res.variableToNodeId || {};
    const metas = res.variableToMebnMeta || {};
    return Object.entries(posteriors)
      .map(([variable, posterior]) => {
        const prior = priors[variable] ?? 0.5;
        const nodeId = nodeIds[variable];
        const fuzzy = nodeId ? this.fuzzyByEntityId.get(nodeId) : undefined;
        const observed = Object.prototype.hasOwnProperty.call(evidence, variable)
          || Object.prototype.hasOwnProperty.call(this.mebnEvidenceMap, variable)
          || (!!nodeId && Object.prototype.hasOwnProperty.call(this.mebnEvidenceMap, nodeId));
        const observedValue = evidence[variable]
          ?? this.mebnEvidenceMap[variable]
          ?? (nodeId ? this.mebnEvidenceMap[nodeId] : undefined);
        return {
          variable,
          label: titles[variable] || variable,
          nodeId,
          posterior,
          prior,
          delta: posterior - prior,
          observed,
          observedValue,
          fuzzyTypeLabel: fuzzy?.type,
          fuzzyTypeDegree: fuzzy?.degree,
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
        const band: PslTruthRow['band'] = val >= 0.8 ? 'High' : val >= 0.6 ? 'Moderate' : val >= 0.3 ? 'Uncertain' : 'Low';
        return {
          atom,
          label: titles[atom] || atom,
          nodeId: nodeIds[atom],
          inferred: val,
          prior,
          delta: val - prior,
          observed: Object.prototype.hasOwnProperty.call(observed, atom),
          band
        };
      })
      .sort((a, b) => b.inferred - a.inferred);
  }

  private formatStats(stats: Record<string, any>): { key: string; label: string; value: string }[] {
    return Object.entries(stats || {})
      .filter(([, value]) => value !== null && value !== undefined && typeof value !== 'object')
      .map(([key, value]) => ({
        key,
        label: STAT_LABELS[key] || key,
        value: String(value)
      }));
  }
}

/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
import { Component, Input, OnChanges, OnDestroy, OnInit, Optional, SimpleChanges, ViewChild } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { Router } from '@angular/router';
import { Subscription } from 'rxjs';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatExpansionModule } from '@angular/material/expansion';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';
import { MatSelectModule } from '@angular/material/select';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatStepper, MatStepperModule } from '@angular/material/stepper';
import { BayesianPanelComponent } from '../../components/graph-visualizer/bayesian-panel.component';
import { MatAutocompleteModule } from '@angular/material/autocomplete';
import { GraphService } from '../../services/graph.service';
import { GraphNode } from '../../models/graph-models';
import { GraphCatalogService, GraphCatalogSnapshot } from '../../services/graph-catalog.service';
import { FactSheetService } from '../../services/fact-sheet.service';
import { KgraphActivationService } from '../../services/kgraph-activation.service';

/**
 * Causal Attribution panel (lives under Graphs → Causal Attribution). Gives the Bayesian / MEBN /
 * causal-attribution inference a first-class, self-explaining home: a "how it works" explainer, a
 * guided wizard that collects the target node + inference settings, and the {@link BayesianPanelComponent}
 * for the results. Priors are blended with empirical observed-event frequencies (see Event Observation).
 */
@Component({
  selector: 'app-causal-attribution-panel',
  standalone: true,
  imports: [
    CommonModule, FormsModule, MatCardModule, MatFormFieldModule, MatInputModule,
    MatButtonModule, MatIconModule, MatExpansionModule, MatSlideToggleModule, MatSelectModule,
    MatTooltipModule, MatStepperModule, MatAutocompleteModule, BayesianPanelComponent
  ],
  template: `
    <div class="ca-panel">
      <div class="ca-header">
        <mat-icon>account_tree</mat-icon>
        <div>
          <h2>Causal Analysis — Why Is This Likely?</h2>
          <p>Pick any entity or event in your graph to see what drives its likelihood, inspect updated beliefs vs. priors,
             find the single most likely scenario, and test What-If hypotheses.</p>
        </div>
      </div>

      <mat-expansion-panel class="how-it-works" [expanded]="false">
        <mat-expansion-panel-header>
          <mat-panel-title><mat-icon>school</mat-icon>&nbsp; How causal analysis works (Bayesian / MEBN)</mat-panel-title>
        </mat-expansion-panel-header>
        <div class="hiw-flow">
          <div class="hiw-step">
            <span class="n">1</span>
            <div><strong>Pick Target</strong><p>Select any entity or event by name or type — no internal node IDs needed.</p></div>
          </div>
          <mat-icon class="hiw-arrow">arrow_forward</mat-icon>
          <div class="hiw-step">
            <span class="n">2</span>
            <div><strong>Choose Scope</strong><p>Pick a scope preset (Focused, Balanced, Broad) and typed vs. direct network mode.</p></div>
          </div>
          <mat-icon class="hiw-arrow">arrow_forward</mat-icon>
          <div class="hiw-step">
            <span class="n">3</span>
            <div><strong>Compute Beliefs</strong><p>Prior frequencies are updated to posterior probabilities along connected causal links.</p></div>
          </div>
          <mat-icon class="hiw-arrow">arrow_forward</mat-icon>
          <div class="hiw-step">
            <span class="n">4</span>
            <div><strong>Explain &amp; What-If</strong><p>Inspect top drivers (sensitivity), most likely joint scenario, or pin What-If observations.</p></div>
          </div>
        </div>
        <p class="hiw-foot"><strong>Under the hood:</strong> Typed Causal Templates use MEBN (Multi-Entity Bayesian Networks / MFrags)
           for recurring entity-type patterns; Direct Neighborhood uses a flat Bayesian network around the target. Both use priors
           learned from Event Observation.</p>
      </mat-expansion-panel>

      <mat-stepper #wizard class="ca-wizard" [animationDuration]="'200ms'">

        <!-- Step 1: Target -->
        <mat-step [editable]="true">
          <ng-template matStepLabel>1. Pick Target Entity</ng-template>
          <div class="step-body">
            <div class="wizard-intro">
              <mat-icon>my_location</mat-icon>
              <div>
                <strong>Which entity or event do you want to explain?</strong>
                <p>Click any entity chip below (filtered automatically by type) or search by name — internal IDs are handled automatically.</p>
              </div>
            </div>

            <mat-form-field appearance="outline" class="node-field">
              <mat-label>Search entities or events by name…</mat-label>
              <input matInput
                     [(ngModel)]="nodeSel"
                     (ngModelChange)="onNodeSearch($event)"
                     [matAutocomplete]="nodeAuto"
                     placeholder="e.g. revenue miss, Acme Corp, an event name…">
              <mat-icon matSuffix>search</mat-icon>
              <mat-hint *ngIf="!selectedNode">Type at least 2 characters, or pick directly from the graph entities below.</mat-hint>
              <mat-hint *ngIf="selectedNode">Selected: {{ nodeLabel(selectedNode) }} ({{ nodeEntityType(selectedNode) }})</mat-hint>
            </mat-form-field>
            <mat-autocomplete #nodeAuto="matAutocomplete" [displayWith]="displayNode"
                              (optionSelected)="onNodeSelected($event.option.value)">
              <mat-option *ngFor="let n of nodeResults" [value]="n">
                <span class="opt-title">{{ n.title || n.nodeId }}</span>
                <span class="opt-meta">{{ n.nodeType }}<ng-container *ngIf="n.externalId"> · {{ n.externalId }}</ng-container></span>
              </mat-option>
              <mat-option *ngIf="searching" disabled>Searching…</mat-option>
              <mat-option *ngIf="!searching && searchLen >= 2 && nodeResults.length === 0" disabled>No matching entities</mat-option>
            </mat-autocomplete>

            <div class="selected-node" *ngIf="selectedNode" [matTooltip]="'Internal ID: ' + selectedNode.nodeId">
              <mat-icon>check_circle</mat-icon>
              <span><strong>{{ nodeLabel(selectedNode) }}</strong> — <span class="muted">{{ nodeEntityType(selectedNode) }}</span></span>
              <button mat-icon-button (click)="clearNode()" aria-label="Clear selected entity"><mat-icon>close</mat-icon></button>
            </div>

            <div class="catalog-picker" *ngIf="catalogNodes.length > 0">
              <div class="catalog-picker-head">
                <span class="catalog-picker-title"><mat-icon>hub</mat-icon> Graph Entities ({{ filteredCatalogNodes.length }} of {{ catalogNodes.length }})</span>
                <input type="text" class="catalog-filter" [(ngModel)]="catalogFilter" (ngModelChange)="rebuildFilteredCatalog()" placeholder="Filter entities…">
              </div>
              <!-- Automatic Entity-Type Filter Chips -->
              <div class="type-filter-chips" *ngIf="catalogEntityTypes.length > 0">
                <button type="button" class="type-chip" [class.active]="!selectedTypeFilter"
                        (click)="selectTypeFilter('')">All types</button>
                <button type="button" class="type-chip"
                        *ngFor="let t of catalogEntityTypes.slice(0, 12)"
                        [class.active]="selectedTypeFilter === t.type"
                        (click)="selectTypeFilter(t.type)">
                  {{ t.type }} ({{ t.count }})
                </button>
              </div>
              <div class="catalog-chips">
                <button type="button" class="catalog-chip" *ngFor="let n of filteredCatalogNodes.slice(0, 32)"
                        [class.selected]="selectedNode?.nodeId === n.nodeId"
                        (click)="pickCatalogNode(n)"
                        [matTooltip]="'Select ' + nodeLabel(n) + ' (' + nodeEntityType(n) + ')'">
                  <span>{{ nodeLabel(n) }}</span>
                  <span class="chip-meta">{{ nodeEntityType(n) }}</span>
                </button>
              </div>
            </div>

            <div class="step-actions">
              <button mat-stroked-button type="button" (click)="askAboutSelected()" [disabled]="!nodeIdInput.trim()">
                <mat-icon>question_answer</mat-icon> Ask about entity
              </button>
              <span class="spacer"></span>
              <button mat-stroked-button color="primary" matStepperNext [disabled]="!nodeIdInput.trim()">
                Tune Mode &amp; Scope <mat-icon>tune</mat-icon>
              </button>
              <button mat-raised-button color="primary" (click)="runDirectToResults()" [disabled]="!nodeIdInput.trim()">
                <mat-icon>play_arrow</mat-icon> Run Causal Analysis Now
              </button>
            </div>
          </div>
        </mat-step>

        <!-- Step 2: Mode & Scope (zero manual number typing) -->
        <mat-step [editable]="true">
          <ng-template matStepLabel>2. Mode &amp; Scope</ng-template>
          <div class="step-body">
            <div class="wizard-intro">
              <mat-icon>tune</mat-icon>
              <div>
                <strong>Choose analysis mode &amp; graph reach</strong>
                <p>Pick a preset below — no manual numbers required. Wider reach captures more context around the target entity.</p>
              </div>
            </div>

            <div class="ca-mode-cards">
              <button type="button" class="ca-choice-card" [class.selected]="useMebn" (click)="useMebn = true">
                <strong>Typed Causal Templates (Recommended)</strong>
                <span>Groups entities by type into reusable templates (MEBN) — ideal when relationships recur across entities.</span>
              </button>
              <button type="button" class="ca-choice-card" [class.selected]="!useMebn" (click)="useMebn = false">
                <strong>Direct Neighborhood Network</strong>
                <span>Builds one flat Bayesian network directly around the selected target entity.</span>
              </button>
            </div>

            <div class="scope-preset-row">
              <button type="button" class="scope-preset-btn" [class.active]="maxDepth === 2 && maxNodes === 40"
                      (click)="applyScopePreset(2, 40)">Focused (2 hops · ≤40 entities)</button>
              <button type="button" class="scope-preset-btn" [class.active]="maxDepth === 3 && maxNodes === 100"
                      (click)="applyScopePreset(3, 100)">Balanced (3 hops · ≤100 entities)</button>
              <button type="button" class="scope-preset-btn" [class.active]="maxDepth === 4 && maxNodes === 250"
                      (click)="applyScopePreset(4, 250)">Broad Context (4 hops · ≤250 entities)</button>
            </div>

            <div class="form-grid">
              <mat-form-field appearance="outline">
                <mat-label>Neighborhood Depth</mat-label>
                <mat-select [(ngModel)]="maxDepth">
                  <mat-option [value]="1">1 hop (direct links)</mat-option>
                  <mat-option [value]="2">2 hops (local cluster)</mat-option>
                  <mat-option [value]="3">3 hops (balanced)</mat-option>
                  <mat-option [value]="4">4 hops (broad context)</mat-option>
                  <mat-option [value]="5">5 hops (wide graph)</mat-option>
                  <mat-option [value]="6">6 hops (deep traversal)</mat-option>
                </mat-select>
              </mat-form-field>
              <mat-form-field appearance="outline">
                <mat-label>Max Entities in Network</mat-label>
                <mat-select [(ngModel)]="maxNodes">
                  <mat-option [value]="25">25 entities (fast)</mat-option>
                  <mat-option [value]="40">40 entities (focused)</mat-option>
                  <mat-option [value]="100">100 entities (balanced)</mat-option>
                  <mat-option [value]="250">250 entities (broad)</mat-option>
                  <mat-option [value]="500">500 entities (full cap)</mat-option>
                </mat-select>
              </mat-form-field>
            </div>

            <div class="step-actions">
              <button mat-stroked-button matStepperPrevious><mat-icon>arrow_back</mat-icon> Back</button>
              <span class="spacer"></span>
              <button mat-raised-button color="primary" (click)="runAndAdvance()" [disabled]="!nodeIdInput.trim()">
                <mat-icon>psychology</mat-icon> Run Causal Analysis
              </button>
            </div>
          </div>
        </mat-step>

        <!-- Step 3: Results & interpretation -->
        <mat-step [editable]="true">
          <ng-template matStepLabel>3. Causal Results</ng-template>
          <div class="step-body">
            <div class="run-bar">
              <div class="run-target" *ngIf="activeNodeId" [matTooltip]="'Internal ID: ' + activeNodeId">
                <span class="run-label">Target</span>
                <strong class="run-target-name">{{ activeNodeLabel }}</strong>
                <span class="run-method" *ngIf="activeNodeType">{{ activeNodeType }}</span>
                <span class="run-method">· {{ useMebn ? 'Typed Templates (MEBN)' : 'Direct Bayesian' }} · {{ maxDepth }} hops · ≤{{ maxNodes }} entities</span>
              </div>
              <span class="spacer"></span>
              <button mat-stroked-button type="button" (click)="askAboutSelected()" [disabled]="!nodeIdInput.trim()">
                <mat-icon>question_answer</mat-icon> Ask about entity
              </button>
              <button mat-stroked-button (click)="run()" [disabled]="!nodeIdInput.trim()">
                <mat-icon>refresh</mat-icon> Re-run
              </button>
            </div>

            <app-bayesian-panel
              [nodeId]="activeNodeId || null"
              [useMebn]="useMebn"
              [maxDepth]="maxDepth"
              [maxNodes]="maxNodes">
            </app-bayesian-panel>

            <mat-expansion-panel class="legend">
              <mat-expansion-panel-header>
                <mat-panel-title><mat-icon>menu_book</mat-icon>&nbsp; How to read these results</mat-panel-title>
              </mat-expansion-panel-header>
              <ul class="legend-list">
                <li><strong>Posterior</strong> — the probability after inference. The bar is the posterior; the tick mark is the <strong>prior</strong> (the empirical starting belief).</li>
                <li><strong>Prior → Posterior</strong> — a big shift means the network's evidence strongly moved the belief.</li>
                <li><strong>Sensitivity</strong> — how much that variable influences the seed's posterior; high sensitivity ⇒ a strong lever.</li>
                <li><strong>Most Probable Explanation</strong> — the single most-likely TRUE/FALSE assignment across all variables together.</li>
                <li><strong>What-If</strong> — pin variables TRUE/FALSE and re-infer to test a hypothesis.</li>
                <li><strong>MFrag / RESIDENT / INPUT</strong> (MEBN only) — which entity-type fragment a variable belongs to and its role in it.</li>
              </ul>
            </mat-expansion-panel>

            <div class="step-actions">
              <button mat-stroked-button matStepperPrevious><mat-icon>arrow_back</mat-icon> Back</button>
            </div>
          </div>
        </mat-step>
      </mat-stepper>
    </div>
  `,
  styles: [`
    .ca-panel { padding: 12px; }
    .ca-header { display: flex; gap: 14px; align-items: flex-start; margin-bottom: 8px; }
    .ca-header mat-icon { font-size: 30px; width: 30px; height: 30px; color: #3f51b5; }
    .ca-header h2 { margin: 0 0 4px; }
    .ca-header p { margin: 0; color: #888; font-size: 13px; max-width: 920px; line-height: 1.5; }

    .how-it-works { margin: 0 0 8px; box-shadow: none; border: 1px solid rgba(63,81,181,0.18); border-radius: 8px; }
    .how-it-works mat-panel-title { display: flex; align-items: center; font-size: 13px; font-weight: 600; color: #3f51b5; }
    .how-it-works mat-panel-title mat-icon { font-size: 18px; width: 18px; height: 18px; }
    .hiw-flow { display: flex; align-items: stretch; flex-wrap: wrap; gap: 6px; padding: 4px 0 10px; }
    .hiw-step { display: flex; gap: 8px; align-items: flex-start; flex: 1 1 180px; min-width: 180px;
      background: rgba(63,81,181,0.05); border: 1px solid rgba(63,81,181,0.12); border-radius: 8px; padding: 8px 10px; }
    .hiw-step .n { flex-shrink: 0; width: 20px; height: 20px; border-radius: 50%; background: #3f51b5; color: #fff;
      font-size: 12px; line-height: 20px; text-align: center; font-weight: 600; }
    .hiw-step strong { display: block; font-size: 12.5px; margin-bottom: 2px; }
    .hiw-step p { margin: 0; font-size: 12px; color: #777; line-height: 1.4; }
    .hiw-arrow { align-self: center; color: #bbb; }
    .hiw-foot { margin: 4px 0 0; font-size: 12px; color: #888; line-height: 1.5; }

    .ca-wizard { background: transparent; }
    .step-body { padding: 8px 4px 4px; max-width: 860px; }

    .wizard-intro {
      display: flex; gap: 12px; align-items: flex-start;
      background: rgba(63,81,181,0.06); border: 1px solid rgba(63,81,181,0.2);
      border-radius: 8px; padding: 12px 14px; margin-bottom: 16px;
    }
    .wizard-intro mat-icon { color: #3f51b5; flex-shrink: 0; }
    .wizard-intro strong { display: block; font-size: 13px; margin-bottom: 2px; }
    .wizard-intro p { margin: 0; font-size: 12.5px; color: #777; line-height: 1.5; }

    .setting { padding: 8px 0; }
    .setting-hint { margin: 4px 0 0; font-size: 12px; color: #999; line-height: 1.4; }
    .node-field { width: 460px; max-width: 100%; }
    .opt-title { font-weight: 500; margin-right: 8px; }
    .opt-meta { color: var(--text-secondary, #78808a); font-size: 12px; }
    .selected-node { display: flex; align-items: center; gap: 8px; margin: 4px 0 8px; font-size: 13px; }
    .selected-node mat-icon { color: #2e7d57; }
    .selected-node .muted { color: var(--text-secondary, #78808a); }
    .form-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(240px, 1fr)); gap: 10px 16px; padding: 8px 0; }

    .run-bar { display: flex; align-items: center; gap: 12px; margin-bottom: 10px; flex-wrap: wrap; }
    .run-target { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
    .run-label { font-size: 11px; text-transform: uppercase; letter-spacing: 0.5px; color: #999; }
    .run-target code { font-size: 12px; background: rgba(63,81,181,0.08); padding: 2px 8px; border-radius: 4px;
      max-width: 420px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
    .run-target-name { font-size: 13.5px; color: var(--text-primary, #1e293b); }
    .run-method { font-size: 11.5px; color: #64748b; }
    .type-filter-chips { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 8px; }
    .type-chip {
      padding: 3px 9px; border-radius: 999px; border: 1px solid var(--border-color, #cbd5e1);
      background: var(--bg-card, #fff); color: var(--text-secondary, #475569);
      cursor: pointer; font-size: 11.5px; font-weight: 600;
    }
    .type-chip.active { background: rgba(63,81,181,0.14); border-color: #3f51b5; color: #283593; }
    .ca-mode-cards { display: grid; grid-template-columns: repeat(auto-fit, minmax(230px, 1fr)); gap: 10px; margin-bottom: 12px; }
    .ca-choice-card {
      text-align: left; padding: 10px 12px; border-radius: 8px; cursor: pointer;
      border: 1.5px solid var(--border-color, #cbd5e1); background: var(--bg-body, #f8fafc);
      color: inherit; display: flex; flex-direction: column; gap: 4px; font-size: 12px;
    }
    .ca-choice-card.selected { border-color: #3f51b5; background: rgba(63,81,181,0.08); }
    .ca-choice-card span { color: var(--text-secondary, #64748b); line-height: 1.4; }
    .scope-preset-row { display: flex; flex-wrap: wrap; gap: 8px; margin-bottom: 12px; }
    .scope-preset-btn {
      padding: 5px 12px; border-radius: 999px; border: 1px solid var(--border-color, #cbd5e1);
      background: var(--bg-card, #fff); color: var(--text-secondary, #475569);
      cursor: pointer; font-size: 12px; font-weight: 600;
    }
    .scope-preset-btn.active { background: rgba(63,81,181,0.14); border-color: #3f51b5; color: #283593; }

    .legend { margin-top: 12px; box-shadow: none; border: 1px solid #e0e0e0; border-radius: 8px; }
    .legend mat-panel-title { display: flex; align-items: center; font-size: 13px; font-weight: 600; }
    .legend mat-panel-title mat-icon { font-size: 18px; width: 18px; height: 18px; }
    .legend-list { margin: 0; padding-left: 18px; }
    .legend-list li { font-size: 12.5px; color: #666; line-height: 1.6; }

    .step-actions { display: flex; align-items: center; gap: 8px; padding-top: 12px; flex-wrap: wrap; }
    .spacer { flex: 1; }

    .catalog-picker {
      margin: 8px 0 6px; padding: 10px 12px;
      border: 1px solid rgba(63,81,181,0.18); border-radius: 8px;
      background: rgba(63,81,181,0.03);
    }
    .catalog-picker-head {
      display: flex; align-items: center; justify-content: space-between;
      gap: 8px; flex-wrap: wrap; margin-bottom: 8px;
    }
    .catalog-picker-title {
      display: inline-flex; align-items: center; gap: 6px;
      font-size: 12px; font-weight: 600; color: var(--text-secondary, #667085);
    }
    .catalog-picker-title mat-icon { font-size: 16px; width: 16px; height: 16px; color: #3f51b5; }
    .catalog-filter {
      padding: 4px 8px; border-radius: 6px;
      border: 1px solid rgba(128,128,128,0.3);
      background: var(--bg-surface, #fff); color: inherit;
      font-size: 12px; min-width: 170px;
    }
    .catalog-chips {
      display: flex; flex-wrap: wrap; gap: 6px;
      max-height: 150px; overflow-y: auto;
    }
    .catalog-chip {
      display: inline-flex; align-items: center; gap: 6px;
      padding: 4px 10px; border-radius: 999px;
      border: 1px solid rgba(63,81,181,0.25);
      background: var(--bg-surface, #fff); color: inherit;
      font-size: 12px; cursor: pointer;
    }
    .catalog-chip:hover, .catalog-chip.selected {
      border-color: #3f51b5; background: rgba(63,81,181,0.12);
    }
    .chip-meta { font-size: 10.5px; opacity: 0.7; }
  `]
})
export class CausalAttributionPanelComponent implements OnInit, OnChanges, OnDestroy {

  /** When set by the host (e.g. Event Observation's "Use in Causal Attribution"), prefill + run. */
  @Input() seedNodeId: string | null = null;

  nodeIdInput = '';
  activeNodeId = '';
  useMebn = true;
  maxDepth = 3;
  maxNodes = 100;

  // Node search (replaces raw node-id entry): search the KG, pick a result, set nodeIdInput.
  nodeSel: GraphNode | string = '';
  nodeResults: GraphNode[] = [];
  selectedNode: GraphNode | null = null;
  searching = false;
  searchLen = 0;
  private searchTimer: any;

  // Auto-loaded browseable catalog nodes so users don't have to guess node names.
  catalogNodes: GraphNode[] = [];
  catalogEntityTypes: { type: string; count: number }[] = [];
  selectedTypeFilter = '';
  filteredCatalogNodes: GraphNode[] = [];
  catalogFilter = '';
  private catalogSub?: Subscription;
  private sheetSub?: Subscription;
  private kgraphSub?: Subscription;
  private lastKgraphSig: string | null = null;

  @ViewChild('wizard') wizard?: MatStepper;

  constructor(
    private graphService: GraphService,
    @Optional() private graphCatalog?: GraphCatalogService,
    @Optional() private router?: Router,
    @Optional() private factSheetService?: FactSheetService,
    @Optional() private kgraphActivation?: KgraphActivationService
  ) {}

  ngOnInit(): void {
    if (this.graphCatalog) {
      this.catalogSub = this.graphCatalog.snapshot$.subscribe((snap: GraphCatalogSnapshot) => {
        this.catalogNodes = snap.nodes || [];
        this.catalogEntityTypes = snap.entityTypes || [];
        this.rebuildFilteredCatalog();
      });
      if (this.factSheetService) {
        this.sheetSub = this.factSheetService.activeSheet$.subscribe(sheet => {
          this.graphCatalog?.load(sheet?.id ?? null);
        });
      } else {
        this.graphCatalog.load(this.graphCatalog.current.factSheetId);
      }
    }
    if (this.kgraphActivation) {
      this.kgraphSub = this.kgraphActivation.activeKgraph$.subscribe(active => {
        if (active?.active) {
          const sig = `${active.path}|${active.factSheetId ?? ''}|${active.lastModified ?? ''}`;
          if (sig !== this.lastKgraphSig) {
            this.lastKgraphSig = sig;
            this.selectedTypeFilter = '';
            this.graphCatalog?.load(active.factSheetId ?? null, true);
          }
        }
      });
    }
  }

  ngOnDestroy(): void {
    this.catalogSub?.unsubscribe();
    this.sheetSub?.unsubscribe();
    this.kgraphSub?.unsubscribe();
    clearTimeout(this.searchTimer);
  }

  selectTypeFilter(type: string): void {
    this.selectedTypeFilter = type || '';
    this.rebuildFilteredCatalog();
  }

  applyScopePreset(depth: number, nodes: number): void {
    this.maxDepth = depth;
    this.maxNodes = nodes;
  }

  get activeNodeLabel(): string {
    if (this.selectedNode && this.selectedNode.nodeId === this.activeNodeId) {
      return this.nodeLabel(this.selectedNode);
    }
    const found = this.catalogNodes.find(n => n.nodeId === this.activeNodeId);
    return found ? this.nodeLabel(found) : this.activeNodeId;
  }

  get activeNodeType(): string {
    if (this.selectedNode && this.selectedNode.nodeId === this.activeNodeId) {
      return this.nodeEntityType(this.selectedNode);
    }
    const found = this.catalogNodes.find(n => n.nodeId === this.activeNodeId);
    return found ? this.nodeEntityType(found) : '';
  }

  rebuildFilteredCatalog(): void {
    const q = this.catalogFilter.trim().toLowerCase();
    const typeLower = this.selectedTypeFilter.trim().toLowerCase();
    this.filteredCatalogNodes = this.catalogNodes.filter(n => {
      if (typeLower && this.nodeEntityType(n).toLowerCase() !== typeLower) {
        return false;
      }
      if (!q) return true;
      return this.nodeLabel(n).toLowerCase().includes(q)
        || this.nodeEntityType(n).toLowerCase().includes(q)
        || (n.nodeId || '').toLowerCase().includes(q);
    });
  }

  nodeLabel(n: GraphNode): string {
    return this.graphCatalog ? this.graphCatalog.nodeLabel(n) : (n.title || n.externalId || n.nodeId);
  }

  nodeEntityType(n: GraphNode): string {
    return this.graphCatalog ? this.graphCatalog.nodeEntityType(n) : (n.nodeType || 'NODE');
  }

  pickCatalogNode(n: GraphNode): void {
    this.selectedNode = n;
    this.nodeIdInput = n.nodeId;
    this.nodeSel = n;
  }

  runDirectToResults(): void {
    if (!this.nodeIdInput.trim()) return;
    this.run();
    setTimeout(() => { if (this.wizard) { this.wizard.selectedIndex = 2; } }, 0);
  }

  askAboutSelected(): void {
    if (!this.router) return;
    const label = this.selectedNode ? this.nodeLabel(this.selectedNode) : this.nodeIdInput.trim();
    if (!label) return;
    this.router.navigate(['/ask'], { queryParams: { q: `What are the main causes and effects connected to ${label}?` } });
  }

  ngOnChanges(changes: SimpleChanges): void {
    if (changes['seedNodeId'] && this.seedNodeId) {
      this.nodeIdInput = this.seedNodeId;
      this.nodeSel = this.seedNodeId;
      this.run();
      // Jump to the results step once the view (and the stepper) exist.
      setTimeout(() => { if (this.wizard) { this.wizard.selectedIndex = 2; } }, 0);
    }
  }

  /** Debounced KG search; ignores the object that ngModel emits on option selection. */
  onNodeSearch(val: GraphNode | string): void {
    if (val && typeof val === 'object') { return; }
    const q = (val || '').toString().trim();
    this.searchLen = q.length;
    this.selectedNode = null;
    this.nodeIdInput = '';
    clearTimeout(this.searchTimer);
    if (q.length < 2) { this.nodeResults = []; this.searching = false; return; }
    this.searching = true;
    this.searchTimer = setTimeout(() => {
      this.graphService.searchNodes(q).subscribe({
        next: (nodes) => { this.nodeResults = nodes; this.searching = false; },
        error: () => { this.nodeResults = []; this.searching = false; }
      });
    }, 300);
  }

  onNodeSelected(node: GraphNode): void {
    this.selectedNode = node;
    this.nodeIdInput = node.nodeId;
  }

  displayNode = (n: GraphNode | string): string =>
    (n && typeof n === 'object') ? (n.title || n.nodeId) : (n || '');

  clearNode(): void {
    this.selectedNode = null;
    this.nodeIdInput = '';
    this.nodeSel = '';
    this.nodeResults = [];
    this.searchLen = 0;
  }

  run(): void {
    this.activeNodeId = this.nodeIdInput.trim();
  }

  runAndAdvance(): void {
    if (!this.nodeIdInput.trim()) {
      return;
    }
    this.run();
    setTimeout(() => this.wizard?.next(), 0);
  }
}

/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Component, Input, OnDestroy, OnInit, Optional } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { Citation, FactSheet } from '../../models/api-models';
import { GraphNode } from '../../models/graph-models';
import { GraphCatalogService, GraphCatalogSnapshot } from '../../services/graph-catalog.service';
import {
  ActiveKgraphState,
  KgraphActivationService,
  KgraphArchiveItem
} from '../../services/kgraph-activation.service';
import { SourceCitationComponent } from '../source-citation/source-citation.component';
import { MatCardModule } from '@angular/material/card';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatExpansionModule } from '@angular/material/expansion';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatChipsModule } from '@angular/material/chips';
import { MatDividerModule } from '@angular/material/divider';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatSelectModule } from '@angular/material/select';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';
import { MatAutocompleteModule } from '@angular/material/autocomplete';
import { Subject } from 'rxjs';
import { debounceTime, distinctUntilChanged, switchMap, takeUntil } from 'rxjs/operators';
import {
  KbGroundingService,
  VerifyResponse,
  QueryResponse,
  AssertResponse,
  ExplainResponse,
  PredicateEntry,
  KbFactEntry,
  KbEntityEntry,
  DerivationTreeNodeDto,
  ReasoningTrailDto,
  StrengthBand,
  confidenceToStrengthBand
} from '../../services/kb-grounding.service';
import { FactSheetService } from '../../services/fact-sheet.service';
import { StrengthBadgeComponent } from '../strength-badge/strength-badge.component';
import { ReasoningTrailComponent } from '../reasoning-trail/reasoning-trail.component';
import { AtomComposerComponent } from '../atom-composer/atom-composer.component';

interface ConjunctRow { predicate: string; args: string; }

interface HistoryEntry {
  type: 'verify' | 'query' | 'assert' | 'explain';
  atom: string;
  summary: string;
  timestamp: Date;
}

export interface AtomSyntaxCheck {
  empty: boolean;
  valid: boolean;
  predicate?: string;
  args: string[];
  error?: string;
  warning?: string;
  suggestedPredicate?: string;
}

type ActivePanel = 'verify' | 'query' | 'explain' | 'assert';

@Component({
  selector: 'app-grounding-console-panel',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatCardModule,
    MatButtonModule,
    MatIconModule,
    MatInputModule,
    MatFormFieldModule,
    MatExpansionModule,
    MatProgressSpinnerModule,
    MatChipsModule,
    MatDividerModule,
    MatSnackBarModule,
    MatTableModule,
    MatTooltipModule,
    MatSelectModule,
    MatSlideToggleModule,
    MatAutocompleteModule,
    StrengthBadgeComponent,
    ReasoningTrailComponent,
    SourceCitationComponent,
    AtomComposerComponent
  ],
  template: `
    <div class="grounding-console">

      <!-- ── Header ── -->
      <div class="console-header">
        <div class="header-title-row">
          <mat-icon class="header-icon">hub</mat-icon>
          <h3>Grounding Console</h3>
          <span class="header-scope-pill">{{ selectedFactSheetLabel }}</span>
          <span class="header-stat-pill" *ngIf="!factsLoading">{{ factsTotal | number }} facts</span>
          <span class="header-stat-pill" *ngIf="!entitiesLoading">{{ entitiesTotal | number }} entities</span>
          <span class="header-stat-pill" *ngIf="!predicatesLoading">{{ predicates.length | number }} relations</span>
          <button mat-icon-button
                  type="button"
                  *ngIf="hideScopePicker"
                  (click)="refreshMetadata()"
                  [disabled]="sheetsLoading || predicatesLoading || entitiesLoading || factsLoading || activatingKgraph"
                  matTooltip="Refresh relations, entities, and facts">
            <mat-icon>refresh</mat-icon>
          </button>
          <button mat-stroked-button
                  type="button"
                  class="header-help-btn"
                  (click)="showExplainer = !showExplainer"
                  matTooltip="Toggle grounding overview">
            <mat-icon>help_outline</mat-icon>
            {{ showExplainer ? 'Hide help' : 'How it works' }}
          </button>
        </div>

        <!-- Collapsible What is grounding? explainer card -->
        <div class="explainer-card" *ngIf="showExplainer">
          <div class="explainer-title">
            <mat-icon class="explainer-icon">info_outline</mat-icon>
            What is grounding?
          </div>
          <p class="explainer-body">
            Grounding interrogates the <strong>live knowledge base (KB)</strong> — the graph of facts the
            system has crawled, extracted, and inferred. Browse facts, entities, and relations below, pick
            any combination in the <strong>Quick Validation Builder</strong> without typing, or run
            <strong>Verify</strong>, <strong>Query</strong>, <strong>Explain</strong>, and
            <strong>Assert / Retract</strong> directly.
          </p>
          <div class="op-badges">
            <span class="op-badge badge-verify" matTooltip="Check if a fact is SUPPORTED, REFUTED, or UNKNOWN">
              <mat-icon>verified</mat-icon> Verify
            </span>
            <span class="op-badge badge-query" matTooltip="Find variable bindings matching a predicate pattern">
              <mat-icon>search</mat-icon> Query
            </span>
            <span class="op-badge badge-explain" matTooltip="Show the derivation tree behind a belief">
              <mat-icon>psychology</mat-icon> Explain
            </span>
            <span class="op-badge badge-assert" matTooltip="Write (value=1) or retract (value=0) a fact">
              <mat-icon>edit_note</mat-icon> Assert / Retract
            </span>
          </div>
        </div>
      </div>

      <!-- ── Unified Source Picker (hidden when parent GraphsHub already displays the Active Graph bar) ── -->
      <div class="shared-controls">
        <div class="scope-row" *ngIf="!hideScopePicker">
          <mat-form-field appearance="outline" class="factsheet-field">
            <mat-label>Active Graph / Source</mat-label>
            <mat-select [ngModel]="selectedScopeKey"
                        (ngModelChange)="onScopeKeyChange($event)"
                        [disabled]="activatingKgraph">
              <mat-option value="global">
                <span class="fs-option">
                  <span class="fs-dot fs-dot-global"></span>
                  <span class="fs-opt-name">Global KB (all fact sheets)</span>
                </span>
              </mat-option>
              <mat-optgroup label="Fact Sheets" *ngIf="factSheets.length > 0">
                <mat-option *ngFor="let fs of factSheets" [value]="'sheet:' + fs.id">
                  <span class="fs-option">
                    <span class="fs-dot" [style.background]="fs.color || '#1976d2'"></span>
                    <span class="fs-opt-name">{{ fs.name }}</span>
                    <span class="fs-opt-meta">#{{ fs.id }} · {{ fs.factCount | number }} facts</span>
                    <span class="fs-active-pill" *ngIf="fs.isActive">active</span>
                  </span>
                </mat-option>
              </mat-optgroup>
              <mat-optgroup label="Portable .kgraph Archives" *ngIf="kgraphArchives.length > 0">
                <mat-option *ngFor="let kg of kgraphArchives" [value]="'kgraph:' + kg.path">
                  <span class="fs-option">
                    <span class="fs-dot" style="background: #7c4dff"></span>
                    <span class="fs-opt-name">.kgraph · {{ kg.name }}</span>
                    <span class="fs-opt-meta">{{ kg.entityCount | number }} nodes · {{ kg.linkCount | number }} edges</span>
                    <span class="fs-active-pill" *ngIf="activeKgraph?.path === kg.path">loaded</span>
                  </span>
                </mat-option>
              </mat-optgroup>
            </mat-select>
            <mat-hint>
              {{ activatingKgraph ? 'Loading .kgraph archive…' : 'Choose a fact sheet, load a .kgraph archive, or browse the Global KB.' }}
            </mat-hint>
          </mat-form-field>

          <div class="scope-actions">
            <button mat-stroked-button
                    type="button"
                    (click)="showSheetBrowser = !showSheetBrowser"
                    [class.mode-active]="showSheetBrowser"
                    matTooltip="Browse and filter available fact sheets and .kgraph archives">
              <mat-icon>{{ showSheetBrowser ? 'expand_less' : 'folder_open' }}</mat-icon>
              Browse sources ({{ factSheets.length + kgraphArchives.length }})
            </button>
            <button mat-icon-button
                    type="button"
                    (click)="refreshMetadata()"
                    [disabled]="sheetsLoading || predicatesLoading || entitiesLoading || factsLoading || activatingKgraph"
                    matTooltip="Refresh sources, relations, entities, and facts">
              <mat-icon>refresh</mat-icon>
            </button>
          </div>
        </div>

        <!-- Collapsible inline Source Browser (only when standalone picker is visible) -->
        <div class="sheet-browser-panel" *ngIf="!hideScopePicker && showSheetBrowser">
          <div class="sheet-browser-bar">
            <input type="text"
                   class="inline-search-input"
                   [(ngModel)]="sheetSearch"
                   placeholder="Filter fact sheets or .kgraph archives by name, description, or ID…">
            <span class="catalog-meta">{{ filteredFactSheets.length }} sheets · {{ filteredKgraphArchives.length }} .kgraph</span>
          </div>
          <div class="sheet-card-grid">
            <button type="button"
                    class="sheet-card"
                    [class.selected]="factSheetId === null"
                    (click)="selectFactSheet(null)">
              <div class="sheet-card-head">
                <span class="fs-dot fs-dot-global"></span>
                <strong>Global KB</strong>
                <span class="sheet-id-tag">all</span>
              </div>
              <div class="sheet-card-desc">Search across the global knowledge base.</div>
            </button>
            <button type="button"
                    class="sheet-card"
                    *ngFor="let kg of filteredKgraphArchives"
                    [class.selected]="activeKgraph?.path === kg.path"
                    [disabled]="activatingKgraph"
                    (click)="selectKgraphArchive(kg.path)">
              <div class="sheet-card-head">
                <span class="fs-dot" style="background: #7c4dff"></span>
                <strong>{{ kg.name }}</strong>
                <span class="sheet-id-tag">.kgraph</span>
                <span class="fs-active-pill" *ngIf="activeKgraph?.path === kg.path">active</span>
              </div>
              <div class="sheet-card-desc">{{ kg.path }}</div>
              <div class="sheet-card-stats">
                <span>{{ kg.entityCount | number }} nodes</span>
                <span>{{ kg.linkCount | number }} edges</span>
              </div>
            </button>
            <button type="button"
                    class="sheet-card"
                    *ngFor="let fs of filteredFactSheets"
                    [class.selected]="factSheetId === fs.id && !activeKgraph"
                    (click)="selectFactSheet(fs.id)">
              <div class="sheet-card-head">
                <span class="fs-dot" [style.background]="fs.color || '#1976d2'"></span>
                <strong>{{ fs.name }}</strong>
                <span class="sheet-id-tag">#{{ fs.id }}</span>
                <span class="fs-active-pill" *ngIf="fs.isActive">active</span>
              </div>
              <div class="sheet-card-desc">{{ fs.description || 'No description' }}</div>
              <div class="sheet-card-stats">
                <span>{{ fs.factCount | number }} facts</span>
                <span>{{ fs.indexedCount | number }} indexed</span>
              </div>
            </button>
          </div>
        </div>

        <!-- ── Interactive KB Explorer: Entities + Relations + Zero-Typing Builder ── -->
        <div class="kb-explorer-grid">
          <!-- Relations List -->
          <div class="kb-browser-card">
            <div class="catalog-head">
              <div class="catalog-title">
                <mat-icon class="tiny-icon">schema</mat-icon>
                <span>Relations</span>
                <span class="catalog-count" *ngIf="!predicatesLoading">({{ predicates.length }})</span>
                <mat-spinner diameter="14" *ngIf="predicatesLoading"></mat-spinner>
              </div>
              <button type="button"
                      class="clear-filter-link"
                      *ngIf="selectedRelationFilter || predicateFilter"
                      (click)="clearRelationFilter()">
                Clear
              </button>
            </div>
            <div class="browser-search-row">
              <mat-icon class="search-prefix-icon">search</mat-icon>
              <input type="text"
                     class="inline-search-input"
                     [(ngModel)]="predicateFilter"
                     (ngModelChange)="onRelationSearchChange($event)"
                     placeholder="Search relations…">
            </div>
            <div class="kb-scroll-list" *ngIf="!predicatesLoading && filteredPredicates.length > 0">
              <div class="kb-list-row"
                   *ngFor="let p of filteredPredicates; trackBy: trackByPredicate"
                   [class.selected]="selectedRelationFilter === p.name"
                   (click)="selectRelation(p)"
                   [matTooltip]="predicateTooltip(p)">
                <div class="kb-row-main">
                  <code class="pred-chip-name">{{ p.name }}</code>
                  <span class="pred-chip-arity" *ngIf="p.arity">/{{ p.arity }}</span>
                  <span class="pred-chip-inferred" *ngIf="p.inferred">inf</span>
                </div>
                <div class="kb-row-right">
                  <span class="pred-chip-count">{{ p.count }}</span>
                  <button type="button"
                          class="row-mini-btn"
                          (click)="$event.stopPropagation(); useRelationInBuilder(p)"
                          matTooltip="Load relation into validation builder">
                    <mat-icon>add_circle_outline</mat-icon>
                  </button>
                </div>
              </div>
            </div>
            <div class="catalog-empty" *ngIf="!predicatesLoading && filteredPredicates.length === 0">
              {{ predicateFilter ? 'No relations match "' + predicateFilter + '".' : 'No relations in ' + selectedFactSheetLabel + ' yet.' }}
            </div>
          </div>

          <!-- Entities List -->
          <div class="kb-browser-card">
            <div class="catalog-head">
              <div class="catalog-title">
                <mat-icon class="tiny-icon">category</mat-icon>
                <span>Entities</span>
                <span class="catalog-count" *ngIf="!entitiesLoading">
                  ({{ displayEntities.length }}<ng-container *ngIf="entitiesTotal > displayEntities.length"> of {{ entitiesTotal }}</ng-container>)
                </span>
                <mat-spinner diameter="14" *ngIf="entitiesLoading"></mat-spinner>
              </div>
              <button type="button"
                      class="clear-filter-link"
                      *ngIf="selectedEntityFilter || entityFilter"
                      (click)="clearEntityFilter()">
                Clear
              </button>
            </div>
            <div class="browser-search-row">
              <mat-icon class="search-prefix-icon">search</mat-icon>
              <input type="text"
                     class="inline-search-input"
                     [(ngModel)]="entityFilter"
                     (ngModelChange)="onEntitySearchChange($event)"
                     placeholder="Search entities…">
            </div>
            <div class="kb-scroll-list" *ngIf="!entitiesLoading && displayEntities.length > 0">
              <div class="kb-list-row"
                   *ngFor="let e of displayEntities; trackBy: trackByEntity"
                   [class.selected]="selectedEntityFilter === e.name"
                   (click)="selectEntity(e)"
                   [matTooltip]="e.predicates.length ? 'Relations: ' + e.predicates.join(', ') : e.name">
                <div class="kb-row-main entity-row-main">
                  <span class="entity-display-name">{{ e.displayName }}</span>
                  <span class="entity-raw-hint" *ngIf="e.displayName !== e.name">{{ e.name }}</span>
                </div>
                <div class="kb-row-right">
                  <span class="pred-chip-count" *ngIf="e.factCount > 0">{{ e.factCount }}</span>
                  <button type="button"
                          class="slot-mini-btn"
                          (click)="$event.stopPropagation(); setBuilderArg(0, e.name)"
                          matTooltip="Set as Subject (Arg 1) in builder">
                    S
                  </button>
                  <button type="button"
                          class="slot-mini-btn"
                          (click)="$event.stopPropagation(); setBuilderArg(1, e.name)"
                          matTooltip="Set as Object (Arg 2) in builder">
                    O
                  </button>
                </div>
              </div>
              <button type="button"
                      class="load-more-inline-btn"
                      *ngIf="entitiesHasMore && !entitiesLoading"
                      (click)="loadMoreEntities()">
                Load more entities ({{ entitiesTotal - kbEntities.length }} remaining)
              </button>
            </div>
            <div class="catalog-empty" *ngIf="!entitiesLoading && displayEntities.length === 0">
              {{ entityFilter ? 'No entities match "' + entityFilter + '".' : 'No entities discovered in ' + selectedFactSheetLabel + ' yet.' }}
            </div>
          </div>
        </div>

        <!-- ── Zero-Typing Validation Builder ── -->
        <div class="builder-card">
          <div class="catalog-head">
            <div class="catalog-title">
              <mat-icon class="tiny-icon">tune</mat-icon>
              <span>Validation Builder</span>
              <span class="catalog-meta">— pick a relation and entities (or click rows above) to validate without typing</span>
            </div>
            <button type="button" class="clear-filter-link" *ngIf="builderPredicate || builderArgs.some(hasNonEmpty)" (click)="resetBuilder()">
              Clear builder
            </button>
          </div>

          <div class="builder-fields">
            <div class="builder-field builder-rel-field">
              <label class="builder-label">Relation</label>
              <input type="text"
                     class="inline-search-input"
                     [(ngModel)]="builderPredicate"
                     (ngModelChange)="onBuilderPredicateInput($event)"
                     [matAutocomplete]="builderRelAuto"
                     placeholder="Pick or search relation…">
              <mat-autocomplete #builderRelAuto="matAutocomplete" (optionSelected)="onBuilderRelationPicked($event.option.value)">
                <mat-option *ngFor="let p of predicateSuggestions(builderPredicate)" [value]="p.name">
                  <span class="ac-option">
                    <code>{{ p.name }}<span *ngIf="p.arity">/{{ p.arity }}</span></code>
                    <span class="ac-meta">{{ p.count }} facts</span>
                  </span>
                </mat-option>
              </mat-autocomplete>
            </div>

            <div class="builder-field builder-arg-field" *ngFor="let arg of builderArgs; let idx = index; trackBy: trackByIndex">
              <label class="builder-label">
                {{ idx === 0 ? 'Subject (Arg 1)' : (idx === 1 ? 'Object (Arg 2)' : 'Arg ' + (idx + 1)) }}
                <button type="button"
                        class="wildcard-toggle-btn"
                        [class.active]="isWildcardArg(arg)"
                        (click)="toggleBuilderWildcard(idx)"
                        matTooltip="Toggle ?variable wildcard for Query">
                  {{ isWildcardArg(arg) ? arg : '?var' }}
                </button>
              </label>
              <input type="text"
                     class="inline-search-input"
                     [ngModel]="builderArgs[idx]"
                     (ngModelChange)="onBuilderArgChange(idx, $event)"
                     (focus)="activeBuilderSlot = idx"
                     [matAutocomplete]="builderEntityAuto"
                     [placeholder]="idx === 0 ? 'Pick entity or ?x…' : 'Pick entity or ?y…'">
              <mat-autocomplete #builderEntityAuto="matAutocomplete" (optionSelected)="setBuilderArg(idx, $event.option.value)">
                <mat-option *ngFor="let e of entitySuggestions(builderArgs[idx])" [value]="e.name">
                  <span class="ac-option">
                    <span>{{ e.displayName }}</span>
                    <span class="ac-meta">{{ e.factCount }} facts</span>
                  </span>
                </mat-option>
              </mat-autocomplete>
            </div>
          </div>

          <div class="builder-footer">
            <div class="builder-preview" *ngIf="builderAtomPreview; else builderHint">
              <span class="preview-tag">Atom</span>
              <code>{{ builderAtomPreview }}</code>
            </div>
            <ng-template #builderHint>
              <span class="catalog-meta">Click any relation &amp; entity above, or select from the dropdowns to build a claim.</span>
            </ng-template>
            <div class="builder-actions">
              <button mat-raised-button color="primary" type="button"
                      (click)="runBuilderVerify()"
                      [disabled]="!builderGroundValid || verifyLoading"
                      matTooltip="Verify this ground atom against the KB">
                <mat-icon>verified</mat-icon> Verify
              </button>
              <button mat-stroked-button type="button"
                      (click)="runBuilderExplain()"
                      [disabled]="!builderGroundValid || explainLoading"
                      matTooltip="Explain the derivation of this ground atom">
                <mat-icon>psychology</mat-icon> Explain
              </button>
              <button mat-stroked-button type="button"
                      (click)="runBuilderQuery()"
                      [disabled]="!builderPredicate.trim() || queryLoading"
                      matTooltip="Query matching bindings (empty args default to ?x, ?y)">
                <mat-icon>search</mat-icon> Query
              </button>
              <button mat-stroked-button type="button"
                      (click)="loadBuilderIntoAssert()"
                      [disabled]="!builderGroundValid"
                      matTooltip="Load into Assert / Retract panel">
                <mat-icon>edit_note</mat-icon> Assert
              </button>
            </div>
          </div>
        </div>

        <!-- ── Browseable Live Facts Browser ── -->
        <div class="facts-browser-card">
          <div class="catalog-head">
            <div class="catalog-title">
              <mat-icon class="tiny-icon">fact_check</mat-icon>
              <span>Browseable KB Facts</span>
              <span class="catalog-count" *ngIf="!factsLoading">
                ({{ kbFacts.length }} of {{ factsTotal | number }})
              </span>
              <span class="catalog-meta" *ngIf="!factsLoading && (factsObservedCount > 0 || factsInferredCount > 0)">
                · {{ factsObservedCount | number }} observed · {{ factsInferredCount | number }} inferred
              </span>
              <mat-spinner diameter="14" *ngIf="factsLoading"></mat-spinner>
            </div>
            <div class="facts-toolbar">
              <div class="browser-search-row facts-search-box">
                <mat-icon class="search-prefix-icon">search</mat-icon>
                <input type="text"
                       class="inline-search-input"
                       [(ngModel)]="factSearch"
                       (ngModelChange)="onFactSearchChange($event)"
                       placeholder="Search facts, entities, relations, source…">
              </div>
              <div class="insert-target-group" role="group" aria-label="Filter facts by source kind">
                <button type="button" class="target-pill" [class.active]="factKindFilter === 'all'" (click)="setFactKindFilter('all')">All</button>
                <button type="button" class="target-pill" [class.active]="factKindFilter === 'observed'" (click)="setFactKindFilter('observed')">Observed</button>
                <button type="button" class="target-pill" [class.active]="factKindFilter === 'inferred'" (click)="setFactKindFilter('inferred')">Inferred</button>
              </div>
            </div>
          </div>

          <div class="active-filter-chips" *ngIf="selectedRelationFilter || selectedEntityFilter || factSearch">
            <span class="active-filter-chip" *ngIf="selectedRelationFilter">
              Relation: <code>{{ selectedRelationFilter }}</code>
              <button type="button" class="chip-x" (click)="clearRelationFilter()" aria-label="Clear relation filter">×</button>
            </span>
            <span class="active-filter-chip" *ngIf="selectedEntityFilter">
              Entity: <strong>{{ selectedEntityFilter }}</strong>
              <button type="button" class="chip-x" (click)="clearEntityFilter()" aria-label="Clear entity filter">×</button>
            </span>
            <span class="active-filter-chip" *ngIf="factSearch">
              Search: "{{ factSearch }}"
              <button type="button" class="chip-x" (click)="factSearch = ''; onFactSearchChange('')" aria-label="Clear fact search">×</button>
            </span>
            <button type="button" class="clear-filter-link" (click)="clearAllBrowseFilters()">Clear all</button>
          </div>

          <div class="facts-list" *ngIf="!factsLoading && kbFacts.length > 0">
            <div class="fact-row" *ngFor="let f of kbFacts; trackBy: trackByFact">
              <div class="fact-row-atom" [matTooltip]="f.atom">
                <button type="button" class="fact-pred-link" (click)="filterByPredicateName(f.predicate)">{{ f.predicate }}</button><span class="tok-paren">(</span><ng-container *ngFor="let a of f.args; let idx = index; let last = last"><button type="button" class="fact-arg-link" (click)="filterByEntityName(a)">{{ (f.displayArgs && f.displayArgs[idx]) || a }}</button><span *ngIf="!last" class="tok-comma">, </span></ng-container><span class="tok-paren">)</span>
              </div>
              <div class="fact-row-meta">
                <span class="fact-kind-pill" [class.inferred]="f.inferred">{{ f.inferred ? 'inferred' : (f.hard ? 'hard' : 'observed') }}</span>
                <span class="fact-conf">{{ (f.confidence * 100).toFixed(0) }}%</span>
                <span class="fact-source" *ngIf="f.source" [matTooltip]="f.source">{{ f.source }}</span>
              </div>
              <div class="fact-row-actions">
                <button mat-button type="button" class="fact-action-btn" (click)="verifyFactEntry(f)" matTooltip="Verify this fact">
                  Verify
                </button>
                <button mat-button type="button" class="fact-action-btn" (click)="explainFactEntry(f)" matTooltip="Explain derivation">
                  Explain
                </button>
                <button mat-button type="button" class="fact-action-btn" (click)="loadFactIntoBuilder(f)" matTooltip="Load into validation builder">
                  Use
                </button>
                <button mat-button type="button" class="fact-action-btn fact-retract-btn"
                        *ngIf="!f.inferred"
                        (click)="retractFactEntry(f)"
                        matTooltip="Retract this observed fact from the KB">
                  Retract
                </button>
              </div>
            </div>
            <button type="button"
                    class="load-more-inline-btn"
                    *ngIf="factsHasMore"
                    [disabled]="factsLoadingMore"
                    (click)="loadMoreFacts()">
              {{ factsLoadingMore ? 'Loading more facts…' : 'Load more facts (' + (factsTotal - kbFacts.length) + ' remaining)' }}
            </button>
          </div>

          <div class="catalog-empty" *ngIf="!factsLoading && kbFacts.length === 0">
            <ng-container *ngIf="selectedRelationFilter || selectedEntityFilter || factSearch || factKindFilter !== 'all'; else emptyKbFacts">
              No facts match the current filters.
              <button type="button" class="clear-filter-link" (click)="clearAllBrowseFilters()">Reset filters</button>
            </ng-container>
            <ng-template #emptyKbFacts>
              No facts in {{ selectedFactSheetLabel }} yet — activate a <code>.kgraph</code> workspace, crawl a source, or assert a fact below.
            </ng-template>
          </div>
        </div>
      </div>

      <div class="console-layout">
        <div class="console-main">

          <!-- ────── VERIFY ────── -->
          <mat-expansion-panel [expanded]="activePanel === 'verify'" (opened)="activePanel = 'verify'" class="op-panel verify-panel">
            <mat-expansion-panel-header>
              <mat-panel-title class="panel-title-row">
                <mat-icon class="op-icon icon-verify">verified</mat-icon>
                <span class="op-name">Verify Atom</span>
              </mat-panel-title>
              <mat-panel-description class="panel-desc">
                Is this fact supported by the KB? Returns SUPPORTED / REFUTED / UNKNOWN + confidence.
              </mat-panel-description>
            </mat-expansion-panel-header>

            <div class="section-body">
              <app-atom-composer
                [(atom)]="verifyAtom"
                [predicates]="predicates"
                [entities]="displayEntities"
                [facts]="kbFacts"
                [factSheetId]="factSheetId"
                [allowVariables]="false"
                (submitAction)="doVerify()">
              </app-atom-composer>

              <div class="syntax-feedback" *ngIf="verifyCheck as chk" [hidden]="chk.empty">
                <div class="syntax-err" *ngIf="chk.error">
                  <mat-icon class="tiny-icon">error_outline</mat-icon>
                  <span>{{ chk.error }}</span>
                </div>
                <div class="syntax-ok" *ngIf="chk.valid">
                  <mat-icon class="tiny-icon">check_circle_outline</mat-icon>
                  <span class="tok-pred">{{ chk.predicate }}</span><span class="tok-paren">(</span><ng-container *ngFor="let a of chk.args; let last = last"><span class="tok-arg">{{ a }}</span><span *ngIf="!last" class="tok-comma">, </span></ng-container><span class="tok-paren">)</span>
                </div>
                <div class="syntax-warn" *ngIf="chk.warning">
                  <mat-icon class="tiny-icon">warning_amber</mat-icon>
                  <span>{{ chk.warning }}</span>
                  <button type="button" class="quick-fix-btn" *ngIf="chk.suggestedPredicate"
                          (click)="verifyAtom = replaceAtomPredicate(verifyAtom, chk.suggestedPredicate)">
                    Use {{ chk.suggestedPredicate }}
                  </button>
                </div>
              </div>

              <button mat-raised-button color="primary" (click)="doVerify()" [disabled]="verifyLoading || !verifyCheck.valid">
                <mat-spinner diameter="18" *ngIf="verifyLoading"></mat-spinner>
                <mat-icon *ngIf="!verifyLoading">search</mat-icon>
                Verify
              </button>

              <!-- Result -->
              <div class="verify-result result-block" *ngIf="verifyResult">
                <div class="result-label">Result</div>
                <div *ngIf="verifyResult.meta?.stale" class="stale-notice">
                  <mat-chip class="stale-chip" disabled>
                    <mat-icon>update</mat-icon>
                    Result may be stale — re-grounding pending
                  </mat-chip>
                </div>
                <div class="verdict-card" [class]="'verdict-' + verifyResult.verdict.toLowerCase()">
                  <span class="verdict-label">{{ verifyResult.verdict }}</span>
                  <app-strength-badge [band]="getBand(verifyResult.confidence)"></app-strength-badge>
                  <span class="conf" matTooltip="Raw confidence straight from the reasoning engine">{{ (verifyResult.confidence * 100).toFixed(0) }}% confidence</span>
                  <span class="conf calibrated" *ngIf="verifyResult.calibratedConfidence !== undefined"
                        matTooltip="Adjusted for how reliable similar predictions have proven to be (calibrated)">
                    · {{ (verifyResult.calibratedConfidence * 100).toFixed(0) }}% calibrated
                  </span>
                </div>
                <div class="evidence-list" *ngIf="verifyResult.evidenceAtoms?.length">
                  <strong>Supporting evidence:</strong>
                  <mat-chip-set>
                    <mat-chip *ngFor="let e of verifyResult.evidenceAtoms!.slice(0, 5)">{{ e }}</mat-chip>
                  </mat-chip-set>
                </div>
                <div class="provenance-note" *ngIf="verifyResult.sourceProvenance?.length">
                  <mat-icon class="tiny-icon">source</mat-icon>
                  Provenance: {{ verifyResult.sourceProvenance.join(', ') }}
                </div>
                <app-source-citation [citation]="verifyToCitation()" [compact]="true"></app-source-citation>
              </div>
            </div>
          </mat-expansion-panel>

          <!-- ────── QUERY ────── -->
          <mat-expansion-panel [expanded]="activePanel === 'query'" (opened)="activePanel = 'query'" class="op-panel query-panel">
            <mat-expansion-panel-header>
              <mat-panel-title class="panel-title-row">
                <mat-icon class="op-icon icon-query">search</mat-icon>
                <span class="op-name">Query</span>
              </mat-panel-title>
              <mat-panel-description class="panel-desc">
                Find all variable bindings satisfying one or more predicate patterns.
              </mat-panel-description>
            </mat-expansion-panel-header>

            <div class="section-body">
              <div class="syntax-hint">
                <mat-icon class="hint-icon">lightbulb_outline</mat-icon>
                <span>
                  Variables start with <code>?</code> — e.g. <code>isEmployedBy(?person, Acme)</code>
                  returns everyone employed by Acme.
                  Add conjuncts (rows below) to join across predicates:
                  e.g. <code>isEmployedBy(?p, Acme)</code> AND <code>livesIn(?p, Boston)</code>.
                </span>
              </div>

              <!-- Conjunct rows -->
              <div class="conjuncts-table" *ngFor="let c of conjuncts; let i = index; trackBy: trackByIndex">
                <div class="conjunct-row-header">
                  <span class="conjunct-label">{{ i === 0 ? 'Predicate pattern' : 'AND' }}</span>
                  <button mat-icon-button class="remove-conjunct-btn"
                          *ngIf="conjuncts.length > 1"
                          (click)="removeConjunct(i)"
                          matTooltip="Remove this conjunct">
                    <mat-icon>remove_circle_outline</mat-icon>
                  </button>
                </div>
                <app-atom-composer
                  [atom]="conjunctToAtom(c)"
                  (atomChange)="updateConjunctFromAtom(c, $event)"
                  [predicates]="predicates"
                  [entities]="displayEntities"
                  [facts]="kbFacts"
                  [factSheetId]="factSheetId"
                  [allowVariables]="true"
                  [showFactPicker]="i === 0"
                  [compact]="true"
                  rawPlaceholder="isEmployedBy(?person, Acme)"
                  (submitAction)="doQuery()">
                </app-atom-composer>
                <div class="syntax-feedback" *ngIf="queryConjunctCheck(c) as qchk" [hidden]="qchk.empty">
                  <div class="syntax-err" *ngIf="qchk.error">
                    <mat-icon class="tiny-icon">error_outline</mat-icon>
                    <span>{{ qchk.error }}</span>
                  </div>
                  <div class="syntax-ok" *ngIf="qchk.valid">
                    <mat-icon class="tiny-icon">check_circle_outline</mat-icon>
                    <span class="tok-pred">{{ qchk.predicate }}</span><span class="tok-paren">(</span><ng-container *ngFor="let a of qchk.args; let last = last"><span [class]="a.startsWith('?') ? 'tok-var' : 'tok-arg'">{{ a }}</span><span *ngIf="!last" class="tok-comma">, </span></ng-container><span class="tok-paren">)</span>
                  </div>
                  <div class="syntax-warn" *ngIf="qchk.warning">
                    <mat-icon class="tiny-icon">warning_amber</mat-icon>
                    <span>{{ qchk.warning }}</span>
                    <button type="button" class="quick-fix-btn" *ngIf="qchk.suggestedPredicate"
                            (click)="c.predicate = qchk.suggestedPredicate">
                      Use {{ qchk.suggestedPredicate }}
                    </button>
                  </div>
                </div>
              </div>

              <div class="conjunct-actions">
                <button mat-stroked-button (click)="addConjunct()">
                  <mat-icon>add</mat-icon> Add conjunct
                </button>
              </div>

              <button mat-raised-button color="primary" (click)="doQuery()" [disabled]="queryLoading || !queryConjunctCheck(conjuncts[0]).valid">
                <mat-spinner diameter="18" *ngIf="queryLoading"></mat-spinner>
                <mat-icon *ngIf="!queryLoading">play_arrow</mat-icon>
                Run Query
              </button>

              <!-- Result -->
              <div class="query-result result-block" *ngIf="queryResult">
                <div class="result-label">
                  {{ queryResult.totalBindings }} binding{{ queryResult.totalBindings !== 1 ? 's' : '' }} found
                </div>
                <div class="no-bindings-note" *ngIf="queryResult.totalBindings === 0">
                  No bindings matched. Try broader variable patterns or check the predicate name.
                </div>
                <table mat-table [dataSource]="queryResult.bindings" class="bindings-table" *ngIf="queryResult.totalBindings > 0">
                  <ng-container matColumnDef="binding">
                    <th mat-header-cell *matHeaderCellDef>Bindings</th>
                    <td mat-cell *matCellDef="let row">
                      <span class="binding-entry" *ngFor="let b of row">
                        <code>{{ b.variable }} = {{ b.displayValue || b.value }}</code>
                        <span class="binding-conf">({{ (b.confidence * 100).toFixed(0) }}%)</span>
                      </span>
                    </td>
                  </ng-container>
                  <ng-container matColumnDef="actions">
                    <th mat-header-cell *matHeaderCellDef>Actions</th>
                    <td mat-cell *matCellDef="let row">
                      <button mat-button type="button" (click)="verifyFromBindingRow(row)" matTooltip="Verify this grounded fact">
                        Verify
                      </button>
                      <button mat-button type="button" (click)="explainFromBindingRow(row)" matTooltip="Explain derivation of this fact">
                        Explain
                      </button>
                    </td>
                  </ng-container>
                  <tr mat-header-row *matHeaderRowDef="['binding', 'actions']"></tr>
                  <tr mat-row *matRowDef="let row; columns: ['binding', 'actions'];"></tr>
                </table>
              </div>
            </div>
          </mat-expansion-panel>

          <!-- ────── EXPLAIN ────── -->
          <mat-expansion-panel [expanded]="activePanel === 'explain'" (opened)="activePanel = 'explain'" class="op-panel explain-panel">
            <mat-expansion-panel-header>
              <mat-panel-title class="panel-title-row">
                <mat-icon class="op-icon icon-explain">psychology</mat-icon>
                <span class="op-name">Explain</span>
              </mat-panel-title>
              <mat-panel-description class="panel-desc">
                Show the derivation tree — why the KB believes (or disbelieves) this atom.
              </mat-panel-description>
            </mat-expansion-panel-header>

            <div class="section-body">
              <app-atom-composer
                [(atom)]="explainAtom"
                [predicates]="predicates"
                [entities]="displayEntities"
                [facts]="kbFacts"
                [factSheetId]="factSheetId"
                [allowVariables]="false"
                (submitAction)="doExplain()">
              </app-atom-composer>

              <div class="syntax-feedback" *ngIf="explainCheck as chk" [hidden]="chk.empty">
                <div class="syntax-err" *ngIf="chk.error">
                  <mat-icon class="tiny-icon">error_outline</mat-icon>
                  <span>{{ chk.error }}</span>
                </div>
                <div class="syntax-ok" *ngIf="chk.valid">
                  <mat-icon class="tiny-icon">check_circle_outline</mat-icon>
                  <span class="tok-pred">{{ chk.predicate }}</span><span class="tok-paren">(</span><ng-container *ngFor="let a of chk.args; let last = last"><span class="tok-arg">{{ a }}</span><span *ngIf="!last" class="tok-comma">, </span></ng-container><span class="tok-paren">)</span>
                </div>
                <div class="syntax-warn" *ngIf="chk.warning">
                  <mat-icon class="tiny-icon">warning_amber</mat-icon>
                  <span>{{ chk.warning }}</span>
                  <button type="button" class="quick-fix-btn" *ngIf="chk.suggestedPredicate"
                          (click)="explainAtom = replaceAtomPredicate(explainAtom, chk.suggestedPredicate)">
                    Use {{ chk.suggestedPredicate }}
                  </button>
                </div>
              </div>

              <div class="depth-row">
                <mat-form-field appearance="outline" class="depth-field">
                  <mat-label>Derivation depth</mat-label>
                  <mat-select [(ngModel)]="explainDepth">
                    <mat-option [value]="1">1 — top rule only</mat-option>
                    <mat-option [value]="2">2 — two levels</mat-option>
                    <mat-option [value]="3">3 — full (default)</mat-option>
                    <mat-option [value]="5">5 — deep</mat-option>
                  </mat-select>
                  <mat-hint>Deeper trees are richer but slower on large graphs.</mat-hint>
                </mat-form-field>
              </div>

              <button mat-raised-button color="primary" (click)="doExplain()" [disabled]="explainLoading || !explainCheck.valid">
                <mat-spinner diameter="18" *ngIf="explainLoading"></mat-spinner>
                <mat-icon *ngIf="!explainLoading">lightbulb</mat-icon>
                Explain
              </button>

              <app-reasoning-trail
                [trail]="explainTrail"
                [loading]="explainLoading"
                [stale]="explainStale"
                mode="full">
              </app-reasoning-trail>
            </div>
          </mat-expansion-panel>

          <!-- ────── ASSERT / RETRACT ────── -->
          <mat-expansion-panel [expanded]="activePanel === 'assert'" (opened)="activePanel = 'assert'" class="op-panel assert-panel">
            <mat-expansion-panel-header>
              <mat-panel-title class="panel-title-row">
                <mat-icon class="op-icon icon-assert">edit_note</mat-icon>
                <span class="op-name">Assert / Retract</span>
              </mat-panel-title>
              <mat-panel-description class="panel-desc">
                Write a fact (value = 1.0) or retract one (value = 0.0) directly into the KB.
              </mat-panel-description>
            </mat-expansion-panel-header>

            <div class="section-body">
              <div class="syntax-hint">
                <mat-icon class="hint-icon">lightbulb_outline</mat-icon>
                <span>
                  <strong>Assert</strong> a fact by setting value to <code>1.0</code>.
                  <strong>Retract</strong> it by setting value to <code>0.0</code>.
                  Intermediate values (e.g. <code>0.7</code>) express soft belief.
                  After any write the KB automatically re-runs PSL MAP inference to
                  propagate the change — no manual step needed.
                </span>
              </div>

              <!-- Quick mode selector -->
              <div class="quick-mode-row">
                <span class="quick-mode-label">Quick mode:</span>
                <button mat-stroked-button
                        [class.mode-active]="assertValue === 1.0"
                        (click)="assertValue = 1.0"
                        matTooltip="Set value to 1.0 (assert as true)">
                  <mat-icon>add_circle_outline</mat-icon> Assert (1.0)
                </button>
                <button mat-stroked-button
                        [class.mode-active]="assertValue === 0.0"
                        (click)="assertValue = 0.0"
                        matTooltip="Set value to 0.0 (retract / mark false)">
                  <mat-icon>remove_circle_outline</mat-icon> Retract (0.0)
                </button>
              </div>

              <app-atom-composer
                [(atom)]="assertAtom"
                [predicates]="predicates"
                [entities]="displayEntities"
                [facts]="kbFacts"
                [factSheetId]="factSheetId"
                [allowVariables]="false"
                (submitAction)="doAssert()">
              </app-atom-composer>

              <div class="syntax-feedback" *ngIf="assertCheck as chk" [hidden]="chk.empty">
                <div class="syntax-err" *ngIf="chk.error">
                  <mat-icon class="tiny-icon">error_outline</mat-icon>
                  <span>{{ chk.error }}</span>
                </div>
                <div class="syntax-ok" *ngIf="chk.valid">
                  <mat-icon class="tiny-icon">check_circle_outline</mat-icon>
                  <span class="tok-pred">{{ chk.predicate }}</span><span class="tok-paren">(</span><ng-container *ngFor="let a of chk.args; let last = last"><span class="tok-arg">{{ a }}</span><span *ngIf="!last" class="tok-comma">, </span></ng-container><span class="tok-paren">)</span>
                </div>
                <div class="syntax-warn" *ngIf="chk.warning">
                  <mat-icon class="tiny-icon">warning_amber</mat-icon>
                  <span>{{ chk.warning }}</span>
                  <button type="button" class="quick-fix-btn" *ngIf="chk.suggestedPredicate"
                          (click)="assertAtom = replaceAtomPredicate(assertAtom, chk.suggestedPredicate)">
                    Use {{ chk.suggestedPredicate }}
                  </button>
                </div>
              </div>

              <mat-form-field appearance="outline" class="full-width">
                <mat-label>Value (0.0 = retract, 1.0 = assert, or a soft belief 0..1)</mat-label>
                <input matInput type="number" min="0" max="1" step="0.01" [(ngModel)]="assertValue">
                <mat-hint>0 = retract / false &nbsp;|&nbsp; 1 = assert / true &nbsp;|&nbsp; 0.7 = soft belief</mat-hint>
              </mat-form-field>

              <mat-form-field appearance="outline" class="full-width">
                <mat-label>Source label (optional)</mat-label>
                <input matInput [(ngModel)]="assertSource" placeholder="USER_CORRECTION">
                <mat-hint>Tags the assertion for provenance tracking, e.g. USER_CORRECTION, MANUAL_REVIEW.</mat-hint>
              </mat-form-field>

              <button mat-raised-button color="primary"
                      (click)="doAssert()"
                      [disabled]="assertLoading || !assertCheck.valid">
                <mat-spinner diameter="18" *ngIf="assertLoading"></mat-spinner>
                <mat-icon *ngIf="!assertLoading">send</mat-icon>
                {{ assertValue === 0.0 ? 'Retract' : 'Assert' }}
              </button>

              <!-- Result -->
              <div class="assert-result result-block" *ngIf="assertResult">
                <div class="result-label">Result</div>
                <div [class]="isAssertAccepted(assertResult) ? 'assert-accepted' : 'assert-rejected'">
                  <mat-icon>{{ isAssertAccepted(assertResult) ? 'check_circle' : 'warning' }}</mat-icon>
                  {{ assertStatusLabel(assertResult) }}
                  <span class="assert-msg" *ngIf="assertResult.message">— {{ assertResult.message }}</span>
                </div>
                <div class="value-change" *ngIf="assertResult.contradictions?.length">
                  Contradictions: <code>{{ assertResult.contradictions!.join('; ') }}</code>
                </div>
                <div class="value-change" *ngIf="assertResult.cascadeTriggered">
                  PSL MAP inference cascade triggered (KB v{{ assertResult.version ?? assertResult.meta?.kbVersion }}).
                </div>
              </div>
            </div>
          </mat-expansion-panel>

        </div>

        <!-- ────── Session History Sidebar ────── -->
        <div class="history-sidebar">
          <h4>Session History</h4>
          <div class="history-empty" *ngIf="history.length === 0">No interactions yet.</div>
          <button type="button"
                  class="history-item history-btn"
                  *ngFor="let h of history"
                  (click)="loadFromHistory(h)"
                  matTooltip="Click to load back into editor">
            <div class="history-meta">
              <span class="history-type" [class]="'type-' + h.type">{{ h.type }}</span>
              <span class="history-time">{{ h.timestamp | date:'HH:mm:ss' }}</span>
            </div>
            <div class="history-atom">{{ h.atom }}</div>
            <div class="history-summary">{{ h.summary }}</div>
          </button>
        </div>
      </div>
    </div>
  `,
  styleUrls: ['./grounding-console-panel.component.css']
})
export class GroundingConsolePanelComponent implements OnInit, OnDestroy {
  /** When true (embedded inside GraphsHub with its Active Graph bar), hide the duplicate inner source picker. */
  @Input() hideScopePicker = false;

  // Active target panel for predicate catalog insertion
  activePanel: ActivePanel = 'verify';

  // Verify state
  verifyAtom = '';
  verifyLoading = false;
  verifyResult: VerifyResponse | null = null;

  // Query state — multi-conjunct
  conjuncts: ConjunctRow[] = [{ predicate: '', args: '' }];
  queryLoading = false;
  queryResult: QueryResponse | null = null;

  // Assert state
  assertAtom = '';
  assertValue = 1.0;
  assertSource = 'USER_CORRECTION';
  assertLoading = false;
  assertResult: AssertResponse | null = null;

  // Explain state
  explainAtom = '';
  explainDepth = 3;
  explainLoading = false;
  explainTrail: ReasoningTrailDto | null = null;
  explainStale = false;

  // Collapsible explainer
  showExplainer = false;

  // Fact Sheet & .kgraph source scope
  factSheetId: number | null = null;
  factSheets: FactSheet[] = [];
  kgraphArchives: KgraphArchiveItem[] = [];
  activeKgraph: ActiveKgraphState | null = null;
  activatingKgraph = false;
  selectedScopeKey = 'global';
  sheetsLoading = false;
  showSheetBrowser = false;
  sheetSearch = '';
  private lastKgraphReloadSig: string | null = null;

  // Searchable Relations (predicates) list
  predicates: PredicateEntry[] = [];
  predicatesLoading = false;
  predicateFilter = '';
  selectedRelationFilter: string | null = null;

  // Searchable KB Entities list (with fallback to GraphCatalogService nodes)
  kbEntities: KbEntityEntry[] = [];
  entitiesTotal = 0;
  entitiesHasMore = false;
  entitiesLoading = false;
  entityFilter = '';
  selectedEntityFilter: string | null = null;

  // Browseable KB Facts list
  kbFacts: KbFactEntry[] = [];
  factsTotal = 0;
  factsObservedCount = 0;
  factsInferredCount = 0;
  factsHasMore = false;
  factsLoading = false;
  factsLoadingMore = false;
  factSearch = '';
  factKindFilter: 'all' | 'observed' | 'inferred' = 'all';

  // Zero-typing Validation Builder
  builderPredicate = '';
  builderArgs: string[] = ['', ''];
  activeBuilderSlot = 0;

  // Browseable graph catalog fallback
  catalog: GraphCatalogSnapshot | null = null;
  filteredCatalogNodes: GraphNode[] = [];

  history: HistoryEntry[] = [];

  private destroy$ = new Subject<void>();
  private relationSearch$ = new Subject<string>();
  private entitySearch$ = new Subject<string>();
  private factSearch$ = new Subject<string>();

  constructor(
    private kbGrounding: KbGroundingService,
    private factSheetService: FactSheetService,
    private snackBar: MatSnackBar,
    @Optional() private graphCatalog?: GraphCatalogService,
    @Optional() private kgraphActivation?: KgraphActivationService
  ) {}

  ngOnInit(): void {
    this.factSheetService.sheets$
      .pipe(takeUntil(this.destroy$))
      .subscribe(sheets => {
        if (sheets?.length) {
          this.factSheets = sheets;
        }
      });
    this.factSheetService.activeSheet$
      .pipe(takeUntil(this.destroy$))
      .subscribe(sheet => {
        const nextId = sheet?.id ?? null;
        if (nextId !== this.factSheetId) {
          this.factSheetId = nextId;
          this.selectedRelationFilter = null;
          this.selectedEntityFilter = null;
          this.syncSelectedScopeKey();
          this.reloadKbBrowser();
          this.graphCatalog?.load(this.factSheetId);
        }
      });
    if (this.kgraphActivation) {
      this.kgraphActivation.archives$
        .pipe(takeUntil(this.destroy$))
        .subscribe(archives => {
          this.kgraphArchives = archives || [];
        });
      this.kgraphActivation.activating$
        .pipe(takeUntil(this.destroy$))
        .subscribe(busy => {
          this.activatingKgraph = !!busy;
        });
      this.kgraphActivation.activeKgraph$
        .pipe(takeUntil(this.destroy$))
        .subscribe(active => {
          this.activeKgraph = active && active.active ? active : null;
          if (this.activeKgraph) {
            const sig = `${this.activeKgraph.path}|${this.activeKgraph.factSheetId ?? ''}|${this.activeKgraph.lastModified ?? ''}`;
            const targetId = this.activeKgraph.factSheetId ?? this.factSheetId;
            const changed = targetId !== this.factSheetId || sig !== this.lastKgraphReloadSig;
            this.lastKgraphReloadSig = sig;
            if (targetId != null) {
              this.factSheetId = targetId;
            }
            this.syncSelectedScopeKey();
            if (changed) {
              this.selectedRelationFilter = null;
              this.selectedEntityFilter = null;
              this.reloadKbBrowser();
              this.graphCatalog?.load(this.factSheetId, true);
            }
          } else {
            this.lastKgraphReloadSig = null;
            this.syncSelectedScopeKey();
          }
        });
      this.kgraphActivation.ensureLoaded();
    }
    if (this.graphCatalog) {
      this.graphCatalog.snapshot$
        .pipe(takeUntil(this.destroy$))
        .subscribe(snap => {
          this.catalog = snap;
          this.rebuildFilteredEntities();
        });
      this.graphCatalog.load(this.factSheetId);
    }

    // Debounced server-side searches for relations, entities, and facts (cancels stale in-flight requests)
    this.relationSearch$
      .pipe(
        debounceTime(180),
        distinctUntilChanged(),
        switchMap(q => {
          this.predicatesLoading = true;
          return this.kbGrounding.listPredicates(this.factSheetId, q, this.selectedEntityFilter || undefined);
        }),
        takeUntil(this.destroy$)
      )
      .subscribe({
        next: resp => {
          this.predicates = resp?.predicates || [];
          this.predicatesLoading = false;
        },
        error: () => {
          this.predicatesLoading = false;
        }
      });

    this.entitySearch$
      .pipe(
        debounceTime(180),
        distinctUntilChanged(),
        switchMap(q => {
          this.entitiesLoading = true;
          return this.kbGrounding.listEntities({
            factSheetId: this.factSheetId,
            query: q,
            predicate: this.selectedRelationFilter || undefined,
            limit: 100,
            offset: 0
          });
        }),
        takeUntil(this.destroy$)
      )
      .subscribe({
        next: resp => {
          this.kbEntities = resp?.entities || [];
          this.entitiesTotal = resp?.total ?? this.kbEntities.length;
          this.entitiesHasMore = !!resp?.hasMore;
          this.entitiesLoading = false;
        },
        error: () => {
          this.entitiesLoading = false;
        }
      });

    this.factSearch$
      .pipe(
        debounceTime(200),
        distinctUntilChanged(),
        switchMap(q => {
          this.factsLoading = true;
          return this.kbGrounding.listFacts({
            factSheetId: this.factSheetId,
            query: q,
            predicate: this.selectedRelationFilter || undefined,
            entity: this.selectedEntityFilter || undefined,
            kind: this.factKindFilter,
            limit: 50,
            offset: 0
          });
        }),
        takeUntil(this.destroy$)
      )
      .subscribe({
        next: resp => {
          this.kbFacts = resp?.facts || [];
          this.factsTotal = resp?.total ?? this.kbFacts.length;
          this.factsObservedCount = resp?.observedCount ?? 0;
          this.factsInferredCount = resp?.inferredCount ?? 0;
          this.factsHasMore = !!resp?.hasMore;
          this.factsLoading = false;
        },
        error: () => {
          this.factsLoading = false;
        }
      });

    this.loadFactSheets();
    this.reloadKbBrowser();
  }

  ngOnDestroy(): void {
    this.destroy$.next();
    this.destroy$.complete();
  }

  // ── Fact Sheet & KB Browser Loading ──────────────────────────────────────

  refreshMetadata(): void {
    this.loadFactSheets();
    this.kgraphActivation?.ensureLoaded(true);
    this.reloadKbBrowser();
    this.graphCatalog?.load(this.factSheetId, true);
  }

  private reloadKbBrowser(): void {
    this.loadPredicates();
    this.loadEntities(true);
    this.loadFacts(true);
  }

  loadEntities(reset = true): void {
    const offset = reset ? 0 : this.kbEntities.length;
    if (reset) {
      this.entitiesLoading = true;
    }
    this.kbGrounding.listEntities({
      factSheetId: this.factSheetId,
      query: this.entityFilter,
      predicate: this.selectedRelationFilter || undefined,
      limit: 100,
      offset
    }).pipe(takeUntil(this.destroy$))
      .subscribe({
        next: resp => {
          const batch = resp?.entities || [];
          this.kbEntities = reset ? batch : [...this.kbEntities, ...batch];
          this.entitiesTotal = resp?.total ?? this.kbEntities.length;
          this.entitiesHasMore = !!resp?.hasMore;
          this.entitiesLoading = false;
        },
        error: () => {
          if (reset) {
            this.kbEntities = [];
            this.entitiesTotal = 0;
            this.entitiesHasMore = false;
          }
          this.entitiesLoading = false;
        }
      });
  }

  loadMoreEntities(): void {
    if (this.entitiesLoading || !this.entitiesHasMore) return;
    this.loadEntities(false);
  }

  loadFacts(reset = true): void {
    const offset = reset ? 0 : this.kbFacts.length;
    if (reset) {
      this.factsLoading = true;
    } else {
      this.factsLoadingMore = true;
    }
    this.kbGrounding.listFacts({
      factSheetId: this.factSheetId,
      query: this.factSearch,
      predicate: this.selectedRelationFilter || undefined,
      entity: this.selectedEntityFilter || undefined,
      kind: this.factKindFilter,
      limit: 50,
      offset
    }).pipe(takeUntil(this.destroy$))
      .subscribe({
        next: resp => {
          const batch = resp?.facts || [];
          this.kbFacts = reset ? batch : [...this.kbFacts, ...batch];
          this.factsTotal = resp?.total ?? this.kbFacts.length;
          this.factsObservedCount = resp?.observedCount ?? 0;
          this.factsInferredCount = resp?.inferredCount ?? 0;
          this.factsHasMore = !!resp?.hasMore;
          this.factsLoading = false;
          this.factsLoadingMore = false;
        },
        error: () => {
          if (reset) {
            this.kbFacts = [];
            this.factsTotal = 0;
            this.factsHasMore = false;
          }
          this.factsLoading = false;
          this.factsLoadingMore = false;
        }
      });
  }

  loadMoreFacts(): void {
    if (this.factsLoading || this.factsLoadingMore || !this.factsHasMore) return;
    this.loadFacts(false);
  }

  onRelationSearchChange(q: string): void {
    this.relationSearch$.next(q || '');
  }

  onEntitySearchChange(q: string): void {
    this.rebuildFilteredEntities();
    this.entitySearch$.next(q || '');
  }

  onFactSearchChange(q: string): void {
    this.factSearch$.next(q || '');
  }

  setFactKindFilter(kind: 'all' | 'observed' | 'inferred'): void {
    if (this.factKindFilter === kind) return;
    this.factKindFilter = kind;
    this.loadFacts(true);
  }

  selectRelation(p: PredicateEntry): void {
    if (this.selectedRelationFilter === p.name) {
      this.selectedRelationFilter = null;
    } else {
      this.selectedRelationFilter = p.name;
      this.useRelationInBuilder(p);
    }
    this.loadEntities(true);
    this.loadFacts(true);
  }

  filterByPredicateName(predicateName: string): void {
    this.selectedRelationFilter = predicateName;
    const match = this.predicates.find(p => p.name === predicateName);
    if (match) {
      this.useRelationInBuilder(match);
    } else {
      this.builderPredicate = predicateName;
    }
    this.loadEntities(true);
    this.loadFacts(true);
  }

  clearRelationFilter(): void {
    this.selectedRelationFilter = null;
    this.predicateFilter = '';
    this.loadPredicates();
    this.loadEntities(true);
    this.loadFacts(true);
  }

  selectEntity(e: KbEntityEntry): void {
    if (this.selectedEntityFilter === e.name) {
      this.selectedEntityFilter = null;
    } else {
      this.selectedEntityFilter = e.name;
      this.fillNextBuilderSlot(e.name);
    }
    this.loadPredicates();
    this.loadFacts(true);
  }

  filterByEntityName(entityName: string): void {
    this.selectedEntityFilter = entityName;
    this.fillNextBuilderSlot(entityName);
    this.loadPredicates();
    this.loadFacts(true);
  }

  clearEntityFilter(): void {
    this.selectedEntityFilter = null;
    this.entityFilter = '';
    this.loadPredicates();
    this.loadEntities(true);
    this.loadFacts(true);
  }

  clearAllBrowseFilters(): void {
    this.selectedRelationFilter = null;
    this.selectedEntityFilter = null;
    this.predicateFilter = '';
    this.entityFilter = '';
    this.factSearch = '';
    this.factKindFilter = 'all';
    this.reloadKbBrowser();
  }

  /** KB entities (preferred — exact atom tokens), falling back to GraphCatalogService nodes if KB has none yet. */
  get displayEntities(): KbEntityEntry[] {
    if (this.kbEntities.length > 0 || this.entityFilter.trim() || this.selectedRelationFilter) {
      return this.kbEntities;
    }
    return this.filteredCatalogNodes.map(n => {
      const label = this.entityLabel(n);
      return {
        name: label,
        displayName: label,
        factCount: 0,
        predicates: [this.entityType(n)]
      };
    });
  }

  entitySuggestions(raw: string): KbEntityEntry[] {
    const pool = this.displayEntities;
    const q = (raw || '').trim().toLowerCase();
    if (!q || q.startsWith('?')) return pool.slice(0, 15);
    return pool
      .filter(e => e.name.toLowerCase().includes(q) || e.displayName.toLowerCase().includes(q))
      .slice(0, 15);
  }

  // ── Zero-Typing Validation Builder ───────────────────────────────────────

  hasNonEmpty = (s: string): boolean => !!(s && s.trim());

  useRelationInBuilder(p: PredicateEntry): void {
    this.builderPredicate = p.name;
    const arity = p.arity && p.arity > 0 ? p.arity : 2;
    this.resizeBuilderArgs(arity);
  }

  onBuilderPredicateInput(val: string): void {
    this.builderPredicate = val;
    const exact = this.predicates.find(p => p.name === (val || '').trim());
    if (exact && exact.arity && exact.arity > 0) {
      this.resizeBuilderArgs(exact.arity);
    }
  }

  onBuilderRelationPicked(predicateName: string): void {
    this.builderPredicate = predicateName;
    const match = this.predicates.find(p => p.name === predicateName);
    if (match && match.arity && match.arity > 0) {
      this.resizeBuilderArgs(match.arity);
    }
  }

  private resizeBuilderArgs(arity: number): void {
    const target = Math.max(1, Math.min(arity, 5));
    const next = [...this.builderArgs];
    while (next.length < target) next.push('');
    if (next.length > target) next.length = target;
    this.builderArgs = next;
    if (this.activeBuilderSlot >= target) {
      this.activeBuilderSlot = 0;
    }
  }

  onBuilderArgChange(idx: number, value: string): void {
    this.builderArgs[idx] = value;
  }

  setBuilderArg(idx: number, value: string): void {
    if (idx >= this.builderArgs.length) {
      this.resizeBuilderArgs(idx + 1);
    }
    this.builderArgs[idx] = value;
    this.activeBuilderSlot = (idx + 1) % this.builderArgs.length;
  }

  private fillNextBuilderSlot(entityName: string): void {
    const emptyIdx = this.builderArgs.findIndex(a => !a.trim() || a.trim().startsWith('?'));
    const targetIdx = emptyIdx >= 0 ? emptyIdx : Math.min(this.activeBuilderSlot, this.builderArgs.length - 1);
    this.setBuilderArg(targetIdx, entityName);
  }

  isWildcardArg(arg: string): boolean {
    return (arg || '').trim().startsWith('?');
  }

  toggleBuilderWildcard(idx: number): void {
    const cur = (this.builderArgs[idx] || '').trim();
    if (cur.startsWith('?')) {
      this.builderArgs[idx] = '';
    } else {
      const defaults = ['?x', '?y', '?z', '?w', '?v'];
      this.builderArgs[idx] = defaults[idx] || `?arg${idx + 1}`;
    }
  }

  resetBuilder(): void {
    this.builderPredicate = '';
    this.builderArgs = ['', ''];
    this.activeBuilderSlot = 0;
  }

  private formatAtomToken(raw: string): string {
    const t = (raw || '').trim();
    if (!t) return '';
    if (t.startsWith('?') || (t.startsWith('"') && t.endsWith('"'))) return t;
    return /[\s,()]/.test(t) ? `"${t}"` : t;
  }

  get builderAtomPreview(): string {
    const pred = this.builderPredicate.trim();
    if (!pred) return '';
    const args = this.builderArgs
      .map(a => this.formatAtomToken(a))
      .filter(Boolean);
    if (!args.length) return `${pred}(…)`;
    return `${pred}(${args.join(', ')})`;
  }

  get builderGroundValid(): boolean {
    const pred = this.builderPredicate.trim();
    if (!pred) return false;
    const args = this.builderArgs.map(a => a.trim()).filter(Boolean);
    if (!args.length) return false;
    if (args.some(a => a.startsWith('?'))) return false;
    return this.validateGroundAtom(this.builderAtomPreview).valid;
  }

  runBuilderVerify(): void {
    if (!this.builderGroundValid) return;
    this.activePanel = 'verify';
    this.verifyAtom = this.builderAtomPreview;
    this.doVerify();
  }

  runBuilderExplain(): void {
    if (!this.builderGroundValid) return;
    this.activePanel = 'explain';
    this.explainAtom = this.builderAtomPreview;
    this.doExplain();
  }

  runBuilderQuery(): void {
    const pred = this.builderPredicate.trim();
    if (!pred) return;
    const defaults = ['?x', '?y', '?z', '?w', '?v'];
    const queryArgs = this.builderArgs.map((a, idx) => {
      const trimmed = (a || '').trim();
      return trimmed ? this.formatAtomToken(trimmed) : (defaults[idx] || `?arg${idx + 1}`);
    });
    this.activePanel = 'query';
    this.conjuncts = [{ predicate: pred, args: queryArgs.join(', ') }];
    this.doQuery();
  }

  loadBuilderIntoAssert(): void {
    if (!this.builderGroundValid) return;
    this.activePanel = 'assert';
    this.assertAtom = this.builderAtomPreview;
  }

  // ── Fact Browser Row Actions (zero typing) ───────────────────────────────

  verifyFactEntry(f: KbFactEntry): void {
    this.loadFactIntoBuilder(f);
    this.activePanel = 'verify';
    this.verifyAtom = f.atom;
    this.doVerify();
  }

  explainFactEntry(f: KbFactEntry): void {
    this.loadFactIntoBuilder(f);
    this.activePanel = 'explain';
    this.explainAtom = f.atom;
    this.doExplain();
  }

  loadFactIntoBuilder(f: KbFactEntry): void {
    this.builderPredicate = f.predicate;
    this.builderArgs = f.args?.length ? [...f.args] : [''];
    this.activeBuilderSlot = 0;
  }

  retractFactEntry(f: KbFactEntry): void {
    const fsId = this.factSheetId ?? 0;
    this.kbGrounding.retract({ factSheetId: fsId, atomKey: f.atom, mode: 'retract' })
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: resp => {
          this.addHistory('assert', f.atom, `Retracted (${resp.status})`);
          this.snackBar.open(`Retracted ${f.atom}`, 'Dismiss', { duration: 2500 });
          this.reloadKbBrowser();
        },
        error: err => {
          this.snackBar.open('Retract failed: ' + (err.error?.message || 'Unknown'), 'Dismiss', { duration: 3000 });
        }
      });
  }

  trackByPredicate = (_: number, p: PredicateEntry): string => p.name;
  trackByEntity = (_: number, e: KbEntityEntry): string => e.name;
  trackByFact = (_: number, f: KbFactEntry): string => `${f.inferred ? 'i' : 'o'}:${f.atom}`;
  trackByIndex = (idx: number): number => idx;

  rebuildFilteredEntities(): void {
    const nodes = this.catalog?.nodes || [];
    const q = this.entityFilter.trim().toLowerCase();
    if (!q) {
      this.filteredCatalogNodes = nodes;
      return;
    }
    this.filteredCatalogNodes = nodes.filter(n =>
      this.entityLabel(n).toLowerCase().includes(q)
      || this.entityType(n).toLowerCase().includes(q)
    );
  }

  entityLabel(n: GraphNode): string {
    return this.graphCatalog ? this.graphCatalog.nodeLabel(n) : (n.title || n.nodeId);
  }

  entityType(n: GraphNode): string {
    return this.graphCatalog ? this.graphCatalog.nodeEntityType(n) : (n.nodeType || 'ENTITY');
  }

  browsePredicateFacts(p: PredicateEntry): void {
    this.selectRelation(p);
  }

  insertEntityArgument(n: GraphNode): void {
    const raw = this.entityLabel(n);
    if (!raw) return;
    const token = /\s/.test(raw) ? `"${raw}"` : raw;
    if (this.activePanel === 'query') {
      const row = this.conjuncts[0];
      if (!row.args.trim()) {
        row.args = `${token}, ?y`;
      } else if (row.args.includes('?x')) {
        row.args = row.args.replace('?x', token);
      } else if (row.args.includes('?y')) {
        row.args = row.args.replace('?y', token);
      } else {
        row.args = `${row.args}, ${token}`;
      }
      return;
    }
    const replaceNextPlaceholder = (atom: string): string => {
      if (!atom.trim()) {
        const pred = this.predicates[0]?.name || 'relatedTo';
        return `${pred}(${token}, arg2)`;
      }
      if (/arg[0-9]+/.test(atom)) {
        return atom.replace(/arg[0-9]+/, token);
      }
      const rp = atom.lastIndexOf(')');
      if (rp > 0) {
        const inside = atom.slice(atom.indexOf('(') + 1, rp).trim();
        return inside ? `${atom.slice(0, rp)}, ${token})` : `${atom.slice(0, rp)}${token})`;
      }
      return `${atom}(${token})`;
    };
    if (this.activePanel === 'verify') {
      this.verifyAtom = replaceNextPlaceholder(this.verifyAtom);
    } else if (this.activePanel === 'explain') {
      this.explainAtom = replaceNextPlaceholder(this.explainAtom);
    } else if (this.activePanel === 'assert') {
      this.assertAtom = replaceNextPlaceholder(this.assertAtom);
    }
  }

  private buildGroundAtomFromBindingRow(row: { variable: string; value: string }[]): string | null {
    const pred = this.queryResult?.predicate || this.conjuncts[0]?.predicate?.trim();
    if (!pred || !row?.length) return null;
    const vals = row.map(b => /\s/.test(b.value) ? `"${b.value}"` : b.value);
    return `${pred}(${vals.join(', ')})`;
  }

  verifyFromBindingRow(row: { variable: string; value: string }[]): void {
    const atom = this.buildGroundAtomFromBindingRow(row);
    if (!atom) return;
    this.activePanel = 'verify';
    this.verifyAtom = atom;
    this.doVerify();
  }

  explainFromBindingRow(row: { variable: string; value: string }[]): void {
    const atom = this.buildGroundAtomFromBindingRow(row);
    if (!atom) return;
    this.activePanel = 'explain';
    this.explainAtom = atom;
    this.doExplain();
  }

  private loadFactSheets(): void {
    this.sheetsLoading = true;
    this.factSheetService.loadSheets()
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: sheets => {
          this.factSheets = sheets || [];
          this.sheetsLoading = false;
        },
        error: () => {
          this.sheetsLoading = false;
        }
      });
  }

  loadPredicates(): void {
    this.predicatesLoading = true;
    this.kbGrounding.listPredicates(
      this.factSheetId,
      this.predicateFilter || undefined,
      this.selectedEntityFilter || undefined
    ).pipe(takeUntil(this.destroy$))
      .subscribe({
        next: resp => {
          this.predicates = resp?.predicates || [];
          this.predicatesLoading = false;
        },
        error: () => {
          this.predicates = [];
          this.predicatesLoading = false;
        }
      });
  }

  private syncSelectedScopeKey(): void {
    if (this.activeKgraph?.active && this.activeKgraph.path
        && (this.factSheetId == null || this.activeKgraph.factSheetId === this.factSheetId)) {
      this.selectedScopeKey = `kgraph:${this.activeKgraph.path}`;
      return;
    }
    this.selectedScopeKey = this.factSheetId != null ? `sheet:${this.factSheetId}` : 'global';
  }

  onScopeKeyChange(scopeKey: string): void {
    if (!scopeKey || scopeKey === this.selectedScopeKey) return;
    if (scopeKey === 'global') {
      this.onFactSheetChange(null);
      return;
    }
    if (scopeKey.startsWith('kgraph:')) {
      this.selectKgraphArchive(scopeKey.slice('kgraph:'.length));
      return;
    }
    if (scopeKey.startsWith('sheet:')) {
      const id = Number(scopeKey.slice('sheet:'.length));
      if (!isNaN(id)) {
        this.onFactSheetChange(id);
      }
    }
  }

  selectKgraphArchive(path: string): void {
    if (!path || !this.kgraphActivation || this.activatingKgraph) return;
    this.showSheetBrowser = false;
    this.kgraphActivation.activate(path)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: res => {
          this.factSheetId = res.factSheetId ?? this.factSheetId;
          this.selectedRelationFilter = null;
          this.selectedEntityFilter = null;
          this.syncSelectedScopeKey();
          this.reloadKbBrowser();
          this.snackBar.open(`Loaded .kgraph "${res.name || path}"`, 'OK', { duration: 2500 });
        },
        error: err => {
          this.syncSelectedScopeKey();
          this.snackBar.open(
            'Failed to load .kgraph: ' + (err?.error?.error || err?.error?.message || err?.message || 'error'),
            'Dismiss',
            { duration: 4000 }
          );
        }
      });
  }

  onFactSheetChange(id: number | null): void {
    this.factSheetId = id;
    if (id != null) {
      this.kgraphActivation?.syncWithFactSheet(id);
      this.factSheetService.activateSheet(id).subscribe({ error: () => {} });
    }
    this.syncSelectedScopeKey();
    this.selectedRelationFilter = null;
    this.selectedEntityFilter = null;
    this.reloadKbBrowser();
    this.graphCatalog?.load(this.factSheetId);
  }

  selectFactSheet(id: number | null): void {
    this.showSheetBrowser = false;
    this.onFactSheetChange(id);
  }

  get selectedFactSheetLabel(): string {
    if (this.activeKgraph?.active && this.activeKgraph.name
        && (this.factSheetId == null || this.activeKgraph.factSheetId === this.factSheetId)) {
      return `.kgraph · ${this.activeKgraph.name}`;
    }
    if (this.factSheetId === null) return 'Global KB';
    const match = this.factSheets.find(fs => fs.id === this.factSheetId);
    return match ? `${match.name} (#${match.id})` : `Fact Sheet #${this.factSheetId}`;
  }

  get filteredFactSheets(): FactSheet[] {
    const q = this.sheetSearch.trim().toLowerCase();
    if (!q) return this.factSheets;
    return this.factSheets.filter(fs =>
      fs.name.toLowerCase().includes(q)
      || (fs.description || '').toLowerCase().includes(q)
      || String(fs.id).includes(q)
    );
  }

  get filteredKgraphArchives(): KgraphArchiveItem[] {
    const q = this.sheetSearch.trim().toLowerCase();
    if (!q) return this.kgraphArchives;
    return this.kgraphArchives.filter(kg =>
      (kg.name || '').toLowerCase().includes(q)
      || (kg.path || '').toLowerCase().includes(q)
    );
  }

  // ── Predicate Catalog & Autocomplete ─────────────────────────────────────

  get filteredPredicates(): PredicateEntry[] {
    const q = this.predicateFilter.trim().toLowerCase();
    if (!q) return this.predicates;
    return this.predicates.filter(p =>
      p.name.toLowerCase().includes(q)
      || (p.sampleAtom || '').toLowerCase().includes(q)
    );
  }

  predicateTooltip(p: PredicateEntry): string {
    const sig = p.arity ? `${p.name}/${p.arity}` : p.name;
    const sample = p.sampleAtom ? ` · e.g. ${p.sampleAtom}` : '';
    const kind = p.inferred ? ' (inferred)' : '';
    return `${sig}${kind} — ${p.count} fact${p.count === 1 ? '' : 's'}${sample}`;
  }

  atomTemplateFor(p: PredicateEntry): string {
    if (p.sampleAtom && p.sampleAtom.trim()) {
      return p.sampleAtom.trim();
    }
    const arity = p.arity && p.arity > 0 ? p.arity : 2;
    const placeholders = Array.from({ length: arity }, (_, i) => `arg${i + 1}`);
    return `${p.name}(${placeholders.join(', ')})`;
  }

  defaultQueryArgsFor(p: PredicateEntry): string {
    const arity = p.arity && p.arity > 0 ? p.arity : 2;
    if (arity === 1) return '?x';
    if (arity === 2) return '?x, ?y';
    return Array.from({ length: arity }, (_, i) => `?arg${i + 1}`).join(', ');
  }

  insertPredicate(p: PredicateEntry): void {
    if (this.activePanel === 'query') {
      const target = this.conjuncts.find(c => !c.predicate.trim()) || this.conjuncts[0];
      target.predicate = p.name;
      if (!target.args.trim()) {
        target.args = this.defaultQueryArgsFor(p);
      }
      return;
    }
    const tpl = this.atomTemplateFor(p);
    if (this.activePanel === 'verify') {
      this.verifyAtom = tpl;
    } else if (this.activePanel === 'explain') {
      this.explainAtom = tpl;
    } else if (this.activePanel === 'assert') {
      this.assertAtom = tpl;
    }
  }

  atomSuggestions(raw: string): PredicateEntry[] {
    if (!this.predicates.length) return [];
    const text = (raw || '').trim();
    // Stop suggesting predicate templates once the user is already typing inside (...)
    const lp = text.indexOf('(');
    const prefix = (lp >= 0 ? text.slice(0, lp) : text).toLowerCase();
    if (!prefix) return this.predicates.slice(0, 12);
    return this.predicates
      .filter(p => p.name.toLowerCase().includes(prefix))
      .slice(0, 12);
  }

  predicateSuggestions(raw: string): PredicateEntry[] {
    if (!this.predicates.length) return [];
    const q = (raw || '').trim().toLowerCase();
    if (!q) return this.predicates.slice(0, 15);
    return this.predicates
      .filter(p => p.name.toLowerCase().includes(q))
      .slice(0, 15);
  }

  onQueryPredicateSelected(row: ConjunctRow, predicateName: string): void {
    row.predicate = predicateName;
    if (!row.args.trim()) {
      const match = this.predicates.find(p => p.name === predicateName);
      if (match) {
        row.args = this.defaultQueryArgsFor(match);
      }
    }
  }

  replaceAtomPredicate(raw: string, newPredicate: string): string {
    const trimmed = (raw || '').trim();
    const lp = trimmed.indexOf('(');
    if (lp < 0) return `${newPredicate}()`;
    return `${newPredicate}${trimmed.slice(lp)}`;
  }

  // ── Live Syntax Validation ───────────────────────────────────────────────

  get verifyCheck(): AtomSyntaxCheck {
    return this.validateGroundAtom(this.verifyAtom);
  }

  get explainCheck(): AtomSyntaxCheck {
    return this.validateGroundAtom(this.explainAtom);
  }

  get assertCheck(): AtomSyntaxCheck {
    return this.validateGroundAtom(this.assertAtom);
  }

  validateGroundAtom(raw: string): AtomSyntaxCheck {
    const text = (raw || '').trim();
    if (!text) return { empty: true, valid: false, args: [] };

    const lp = text.indexOf('(');
    if (lp < 0) {
      return {
        empty: false,
        valid: false,
        args: [],
        error: 'Expected predicate(arg1, arg2) — missing opening parenthesis "(".'
      };
    }
    const pred = text.slice(0, lp).trim();
    if (!pred || !/^[A-Za-z_][A-Za-z0-9_.:-]*$/.test(pred)) {
      return {
        empty: false,
        valid: false,
        args: [],
        error: `Invalid predicate name "${pred || '(empty)'}" — must start with a letter or underscore.`
      };
    }
    if (!text.endsWith(')')) {
      return {
        empty: false,
        valid: false,
        args: [],
        error: 'Missing closing parenthesis ")" at the end of the atom.'
      };
    }

    const inner = text.slice(lp + 1, -1);
    const parsed = this.splitArguments(inner);
    if (parsed.error) {
      return { empty: false, valid: false, predicate: pred, args: [], error: parsed.error };
    }
    if (parsed.args.length === 0) {
      return {
        empty: false,
        valid: false,
        predicate: pred,
        args: [],
        error: `Predicate "${pred}" needs at least one argument inside (...).`
      };
    }
    const varArg = parsed.args.find(a => a.startsWith('?'));
    if (varArg) {
      return {
        empty: false,
        valid: false,
        predicate: pred,
        args: parsed.args,
        error: `Variable "${varArg}" is not allowed here — use the Query panel for ?variables.`
      };
    }

    const catalogCheck = this.checkPredicateAgainstCatalog(pred, parsed.args.length);
    return {
      empty: false,
      valid: true,
      predicate: pred,
      args: parsed.args,
      warning: catalogCheck.warning,
      suggestedPredicate: catalogCheck.suggestedPredicate
    };
  }

  queryConjunctCheck(row: ConjunctRow): AtomSyntaxCheck {
    const pred = (row.predicate || '').trim();
    const argsRaw = (row.args || '').trim();
    if (!pred && !argsRaw) return { empty: true, valid: false, args: [] };

    if (!pred) {
      return { empty: false, valid: false, args: [], error: 'Enter or select a predicate name.' };
    }
    if (!/^[A-Za-z_][A-Za-z0-9_.:-]*$/.test(pred)) {
      return {
        empty: false,
        valid: false,
        args: [],
        error: `Invalid predicate name "${pred}" — omit parentheses here (put arguments in Args).`
      };
    }

    const parsed = argsRaw ? this.splitArguments(argsRaw) : { args: [] as string[], error: undefined };
    if (parsed.error) {
      return { empty: false, valid: false, predicate: pred, args: [], error: parsed.error };
    }

    const catalogCheck = this.checkPredicateAgainstCatalog(pred, parsed.args.length);
    return {
      empty: false,
      valid: true,
      predicate: pred,
      args: parsed.args,
      warning: catalogCheck.warning,
      suggestedPredicate: catalogCheck.suggestedPredicate
    };
  }

  private splitArguments(inner: string): { args: string[]; error?: string } {
    const trimmed = inner.trim();
    if (!trimmed) return { args: [] };
    const args: string[] = [];
    let current = '';
    let inQuotes = false;
    let quoteChar = '';
    let parenDepth = 0;

    for (let i = 0; i < trimmed.length; i++) {
      const ch = trimmed[i];
      if (inQuotes) {
        current += ch;
        if (ch === '\\' && i + 1 < trimmed.length) {
          current += trimmed[++i];
        } else if (ch === quoteChar) {
          inQuotes = false;
        }
      } else if (ch === '"' || ch === "'") {
        inQuotes = true;
        quoteChar = ch;
        current += ch;
      } else if (ch === '(') {
        parenDepth++;
        current += ch;
      } else if (ch === ')') {
        if (parenDepth === 0) {
          return { args: [], error: 'Unexpected closing parenthesis ")" inside arguments.' };
        }
        parenDepth--;
        current += ch;
      } else if (ch === ',' && parenDepth === 0) {
        const arg = current.trim();
        if (!arg) {
          return { args: [], error: 'Empty argument between commas — check for a trailing or double comma.' };
        }
        args.push(arg);
        current = '';
      } else {
        current += ch;
      }
    }

    if (inQuotes) {
      return { args: [], error: `Unclosed string quote (${quoteChar}) in arguments.` };
    }
    if (parenDepth > 0) {
      return { args: [], error: 'Unclosed nested parenthesis "(" inside arguments.' };
    }
    const last = current.trim();
    if (!last) {
      return { args: [], error: 'Trailing comma — add the next argument or remove the trailing comma.' };
    }
    args.push(last);
    return { args };
  }

  private checkPredicateAgainstCatalog(
    pred: string,
    argCount: number
  ): { warning?: string; suggestedPredicate?: string } {
    if (!this.predicates.length) return {};
    const exact = this.predicates.find(p => p.name === pred);
    if (exact) {
      if (exact.arity && exact.arity > 0 && argCount > 0 && argCount !== exact.arity) {
        return {
          warning: `"${exact.name}" usually takes ${exact.arity} argument${exact.arity === 1 ? '' : 's'} (you entered ${argCount}).`
        };
      }
      return {};
    }
    const lower = pred.toLowerCase();
    const caseMatch = this.predicates.find(p => p.name.toLowerCase() === lower)
      || this.predicates.find(p => p.name.toLowerCase().includes(lower) || lower.includes(p.name.toLowerCase()));
    if (caseMatch) {
      return {
        warning: `Predicate "${pred}" was not found in ${this.selectedFactSheetLabel}. Did you mean "${caseMatch.name}"?`,
        suggestedPredicate: caseMatch.name
      };
    }
    return {
      warning: `Predicate "${pred}" is not currently in ${this.selectedFactSheetLabel} (fine for new assertions).`
    };
  }

  loadFromHistory(entry: HistoryEntry): void {
    this.activePanel = entry.type;
    if (entry.type === 'verify') {
      this.verifyAtom = entry.atom;
    } else if (entry.type === 'explain') {
      this.explainAtom = entry.atom;
    } else if (entry.type === 'assert') {
      this.assertAtom = entry.atom;
    } else if (entry.type === 'query') {
      const first = entry.atom.split('∧')[0].trim();
      const lp = first.indexOf('(');
      if (lp > 0 && first.endsWith(')')) {
        this.conjuncts = [{ predicate: first.slice(0, lp).trim(), args: first.slice(lp + 1, -1).trim() }];
      }
    }
  }

  getBand(confidence: number): StrengthBand {
    return confidenceToStrengthBand(confidence);
  }

  verifyToCitation(): Citation | null {
    if (!this.verifyResult) return null;
    const prov: Record<string, any> = {};
    if (this.verifyResult.sourceProvenance?.length) {
      this.verifyResult.sourceProvenance.forEach((p, i) => { prov[`source_${i}`] = p; });
    }
    return {
      confidence: this.verifyResult.calibratedConfidence,
      provenance: Object.keys(prov).length ? prov : undefined
    };
  }

  addConjunct(): void {
    this.conjuncts.push({ predicate: '', args: '' });
  }

  removeConjunct(i: number): void {
    this.conjuncts.splice(i, 1);
  }

  conjunctToAtom(c: ConjunctRow): string {
    const pred = (c.predicate || '').trim();
    const args = (c.args || '').trim();
    if (!pred && !args) return '';
    if (!pred) return '';
    return args ? `${pred}(${args})` : pred;
  }

  updateConjunctFromAtom(c: ConjunctRow, atom: string): void {
    const text = (atom || '').trim();
    if (!text) {
      c.predicate = '';
      c.args = '';
      return;
    }
    const lp = text.indexOf('(');
    if (lp <= 0) {
      c.predicate = text;
      return;
    }
    const rp = text.lastIndexOf(')');
    c.predicate = text.slice(0, lp).trim();
    c.args = (rp > lp ? text.slice(lp + 1, rp) : text.slice(lp + 1)).trim();
  }

  doVerify(): void {
    if (!this.verifyCheck.valid) return;
    this.verifyLoading = true;
    this.verifyResult = null;
    this.kbGrounding.verify({ atom: this.verifyAtom.trim(), factSheetId: this.factSheetId })
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: resp => {
          this.verifyLoading = false;
          this.verifyResult = resp;
          this.addHistory('verify', this.verifyAtom, `${resp.verdict} @ ${(resp.confidence * 100).toFixed(0)}%`);
        },
        error: err => {
          this.verifyLoading = false;
          this.snackBar.open('Verify failed: ' + (err.error?.message || 'Unknown'), 'Dismiss', { duration: 3000 });
        }
      });
  }

  doQuery(): void {
    if (!this.queryConjunctCheck(this.conjuncts[0]).valid) return;
    const filled = this.conjuncts.filter(c => c.predicate.trim());
    if (!filled.length) return;
    this.queryLoading = true;
    this.queryResult = null;

    const conjuncts = filled.map(c => ({
      predicate: c.predicate.trim(),
      args: this.splitArguments(c.args).args
    }));
    this.kbGrounding.query({ conjuncts, factSheetId: this.factSheetId })
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: resp => {
          this.queryLoading = false;
          this.queryResult = resp;
          const label = filled.map(c => `${c.predicate}(${c.args})`).join(' ∧ ');
          this.addHistory('query', label, `${resp.totalBindings} bindings`);
        },
        error: err => {
          this.queryLoading = false;
          this.snackBar.open('Query failed: ' + (err.error?.message || 'Unknown'), 'Dismiss', { duration: 3000 });
        }
      });
  }

  isAssertAccepted(resp: AssertResponse | null): boolean {
    if (!resp) return false;
    if (resp.status) {
      return resp.status === 'ASSERTED' || resp.status === 'RETRACTED';
    }
    return !!resp.accepted;
  }

  assertStatusLabel(resp: AssertResponse | null): string {
    if (!resp) return '';
    if (resp.status) {
      switch (resp.status) {
        case 'ASSERTED': return 'Asserted';
        case 'RETRACTED': return 'Retracted';
        case 'CONTRADICTION_DETECTED': return 'Contradiction detected';
        case 'CONFLICT_QUEUED': return 'Conflict queued';
        default: return resp.status;
      }
    }
    return resp.accepted ? 'Accepted' : 'Rejected';
  }

  doAssert(): void {
    if (!this.assertCheck.valid) return;
    this.assertLoading = true;
    this.assertResult = null;
    this.kbGrounding.assert({
      atom: this.assertAtom.trim(),
      value: this.assertValue,
      source: this.assertSource,
      factSheetId: this.factSheetId ?? 0
    }).pipe(takeUntil(this.destroy$))
      .subscribe({
        next: resp => {
          this.assertLoading = false;
          this.assertResult = resp;
          const label = this.assertStatusLabel(resp);
          this.addHistory('assert', this.assertAtom, `${label} @ ${this.assertValue}`);
          if (this.isAssertAccepted(resp)) {
            this.reloadKbBrowser();
          }
        },
        error: err => {
          this.assertLoading = false;
          this.snackBar.open('Assert failed: ' + (err.error?.message || 'Unknown'), 'Dismiss', { duration: 3000 });
        }
      });
  }

  doExplain(): void {
    if (!this.explainCheck.valid) return;
    this.explainLoading = true;
    this.explainTrail = null;
    this.explainStale = false;
    this.kbGrounding.explain({ atom: this.explainAtom.trim(), factSheetId: this.factSheetId, depth: this.explainDepth })
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: resp => {
          this.explainLoading = false;
          this.explainTrail = this.buildExplainTrail(resp);
          this.explainStale = resp.meta?.stale ?? false;
          this.addHistory('explain', this.explainAtom, resp.summary ?? resp.naturalLanguageSummary ?? resp.verdict ?? 'Explained');
        },
        error: err => {
          this.explainLoading = false;
          this.snackBar.open('Explain failed: ' + (err.error?.message || 'Unknown'), 'Dismiss', { duration: 3000 });
        }
      });
  }

  private buildExplainTrail(resp: ExplainResponse): ReasoningTrailDto | null {
    if (resp.trail) return resp.trail;
    let derivationTree: DerivationTreeNodeDto | undefined;
    if (resp.derivation) {
      try {
        const parsed = typeof resp.derivation === 'string'
          ? JSON.parse(resp.derivation)
          : resp.derivation;
        if (parsed && typeof parsed === 'object') {
          derivationTree = parsed as DerivationTreeNodeDto;
        }
      } catch {
        // Leave derivationTree undefined and still show summary + confidence.
      }
    }
    return {
      targetId: resp.atom || this.explainAtom.trim(),
      question: resp.atom || this.explainAtom.trim(),
      confidence: resp.confidence ?? 0,
      derivationTree,
      inferenceMode: 'GROUNDING',
      naturalLanguageSummary: resp.summary || resp.naturalLanguageSummary || `${resp.verdict || 'UNKNOWN'}`,
      computedAt: resp.meta?.asOf,
      stale: resp.meta?.stale
    };
  }

  private addHistory(type: HistoryEntry['type'], atom: string, summary: string): void {
    this.history.unshift({ type, atom, summary, timestamp: new Date() });
    if (this.history.length > 20) this.history.length = 20;
  }
}

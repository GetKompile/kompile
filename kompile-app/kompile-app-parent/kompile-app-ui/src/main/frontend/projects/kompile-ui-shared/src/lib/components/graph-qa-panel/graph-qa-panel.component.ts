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
import { Component, ElementRef, OnDestroy, OnInit, Optional, ViewChild } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, Router } from '@angular/router';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatChipsModule } from '@angular/material/chips';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatSelectModule } from '@angular/material/select';
import { MatTabsModule } from '@angular/material/tabs';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Subject, takeUntil } from 'rxjs';
import { FactSheet } from '../../models/api-models';
import { GraphNode } from '../../models/graph-models';
import {
  GraphCatalogService,
  GraphCatalogSnapshot,
  SuggestedClaim,
  SuggestedQuestion
} from '../../services/graph-catalog.service';
import {
  GraphRagEntity,
  GraphRagInfoResponse,
  GraphRagSearchResponse,
  GraphRagSearchType,
  GraphRagService
} from '../../services/graph-rag.service';
import {
  ExplainResponse,
  KbEntityEntry,
  KbFactEntry,
  KbGroundingService,
  PredicateEntry,
  QueryResponse,
  VerifyResponse,
  confidenceToStrengthBand
} from '../../services/kb-grounding.service';
import { FactSheetService } from '../../services/fact-sheet.service';
import {
  ActiveKgraphState,
  KgraphActivationService,
  KgraphArchiveItem
} from '../../services/kgraph-activation.service';
import { AtomComposerComponent } from '../atom-composer/atom-composer.component';
import {
  OneOffGraphContextItem,
  OneOffHarnessChatComponent
} from '../one-off-harness-chat/one-off-harness-chat.component';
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
    MatTooltipModule,
    AtomComposerComponent,
    OneOffHarnessChatComponent,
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
              Ask natural-language questions over MCP-built graphs or verify &amp; explain logical claims against the live KB.
            </p>
          </div>
        </div>
        <div class="qa-header-controls">
          <select class="qa-sheet-select"
                  *ngIf="factSheets.length > 0 || kgraphArchives.length > 0"
                  [ngModel]="selectedScopeKey"
                  (ngModelChange)="onScopeSelect($event)"
                  [disabled]="activatingKgraph"
                  aria-label="Active Fact Sheet or .kgraph Archive">
            <optgroup label="Fact Sheets" *ngIf="factSheets.length > 0">
              <option *ngFor="let fs of factSheets" [ngValue]="'sheet:' + fs.id">
                {{ fs.name }} (#{{ fs.id }} · {{ fs.factCount | number }} facts)
              </option>
            </optgroup>
            <optgroup label="Portable .kgraph Archives (load across all pages)" *ngIf="kgraphArchives.length > 0">
              <option *ngFor="let kg of kgraphArchives" [ngValue]="'kgraph:' + kg.path">
                .kgraph · {{ kg.name }} ({{ kg.entityCount | number }} nodes · {{ kg.linkCount | number }} edges)
              </option>
            </optgroup>
          </select>
          <button mat-icon-button
                  type="button"
                  *ngIf="activeKgraph"
                  (click)="reloadActiveKgraph()"
                  [disabled]="activatingKgraph"
                  [matTooltip]="'Reload active .kgraph (' + activeKgraph.name + ') from disk'">
            <mat-icon>sync</mat-icon>
          </button>
          <span class="inventory-pill" matTooltip="Live inventory in active scope">
            {{ activatingKgraph ? 'Loading .kgraph…' : ((catalog.totalNodes | number) + ' nodes · ' + catalog.predicates.length + ' predicates') }}
          </span>
          <button mat-icon-button type="button" (click)="refreshCatalog()" [disabled]="catalog.loading" matTooltip="Refresh entities & predicates">
            <mat-icon>refresh</mat-icon>
          </button>
          <span class="service-pill" [class.available]="info?.available" [class.unavailable]="info && !info.available">
            <mat-icon>{{ info?.available ? 'check_circle' : 'info' }}</mat-icon>
            {{ info?.available ? ('GraphRAG: ' + info!.type) : 'GraphRAG standby' }}
          </span>
        </div>
      </div>

      <!-- Actionable empty-graph notice -->
      <div *ngIf="catalog.loaded && catalog.totalNodes === 0 && catalog.predicates.length === 0" class="empty-graph-strip">
        <mat-icon>auto_awesome</mat-icon>
        <div class="empty-graph-text">
          <strong>No facts in this scope yet.</strong>
          Load a local <code>.kgraph</code> archive, try the live simulator, or populate via MCP tools:
        </div>
        <div class="empty-graph-actions">
          <button mat-raised-button color="primary" type="button"
                  *ngIf="kgraphArchives.length > 0"
                  [disabled]="activatingKgraph"
                  (click)="activateKgraphArchive(kgraphArchives[0].path)">
            <mat-icon>hub</mat-icon> Load {{ kgraphArchives[0].name }}
          </button>
          <button mat-stroked-button color="primary" type="button" (click)="openSimulator()">
            <mat-icon>science</mat-icon> Launch Simulator
          </button>
          <button mat-stroked-button type="button" (click)="openKgraph()">
            <mat-icon>scatter_plot</mat-icon> Browse .kgraph
          </button>
        </div>
      </div>

      <mat-tab-group animationDuration="150ms" [(selectedIndex)]="selectedTabIndex" (selectedIndexChange)="onTabChange($event)">
        <!-- 1. Question Answering (GraphRAG + Causal / Probabilistic retrieval) -->
        <mat-tab label="Ask Question">
          <div class="tab-body">
            <div class="guide-strip">
              <mat-icon>lightbulb_outline</mat-icon>
              <span>
                <strong>How to ask:</strong> Click any suggested question or graph entity below, or type your own.
                Use <strong>Hybrid</strong> for multi-hop connections, <strong>Local</strong> for one entity's neighborhood,
                <strong>Causal</strong> for cause/effect chains, and <strong>Probabilistic</strong> for confidence-weighted answers.
              </span>
            </div>

            <mat-card class="query-card">
              <div class="query-controls">
                <div class="question-input-wrap">
                  <mat-form-field appearance="outline" class="question-field">
                    <mat-label>Ask a question about the knowledge graph</mat-label>
                    <input #questionInput
                           matInput
                           [(ngModel)]="question"
                           (input)="onQuestionInput($event)"
                           (click)="onQuestionCursorChange($event)"
                           (keydown)="onQuestionKeydown($event)"
                           (blur)="closeQuestionAutocomplete()"
                           autocomplete="off"
                           placeholder="Type a question, or @ for entities and # for relations…" />
                  </mat-form-field>

                  <div *ngIf="questionAutocompleteOpen && questionSuggestions.length > 0"
                       class="qa-token-menu"
                       role="listbox"
                       aria-label="Entity and relation suggestions">
                    <div class="qa-token-menu-hint">
                      <span>Matching entities &amp; relations — Enter/Tab or click to insert &amp; pin context</span>
                    </div>
                    <button type="button"
                            role="option"
                            class="qa-token-option"
                            *ngFor="let item of questionSuggestions; let i = index"
                            [class.active]="i === questionSuggestionIndex"
                            [attr.aria-selected]="i === questionSuggestionIndex"
                            (mousedown)="$event.preventDefault()"
                            (click)="applyQuestionSuggestion(item)">
                      <span class="qa-token-badge" [class.entity]="item.kind === 'entity'" [class.relation]="item.kind === 'relation'">
                        {{ item.kind === 'entity' ? '@' : '#' }}
                      </span>
                      <span class="qa-token-name">{{ item.name }}</span>
                      <span class="qa-token-kind">{{ item.kind === 'entity' ? 'Entity' : 'Relation' }}</span>
                      <span class="qa-token-meta" *ngIf="item.detail || item.count">
                        {{ item.detail || '' }}<ng-container *ngIf="item.detail && item.count"> · </ng-container><ng-container *ngIf="item.count">{{ item.count }} facts</ng-container>
                      </span>
                    </button>
                  </div>
                </div>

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
                <button mat-stroked-button
                        type="button"
                        class="ask-btn"
                        (click)="openInHarnessChat(question)"
                        matTooltip="Start or continue a one-off tool-using harness chat scoped to this graph">
                  <mat-icon>chat</mat-icon>
                  Harness Chat
                </button>
              </div>

              <!-- Pinned resolved entities & relations (passed to both GraphRAG question & Harness Chat) -->
              <div class="resolved-context-strip" *ngIf="pinnedContextItems.length > 0">
                <span class="resolved-context-label">
                  <mat-icon>push_pin</mat-icon>
                  Resolved context:
                </span>
                <span class="resolved-chip"
                      *ngFor="let item of pinnedContextItems"
                      [class.entity]="item.kind === 'entity'"
                      [class.relation]="item.kind === 'relation'">
                  <span class="resolved-sigil">{{ item.kind === 'entity' ? '@' : '#' }}</span>{{ item.name }}
                  <span class="resolved-detail" *ngIf="item.detail">({{ item.detail }})</span>
                  <button type="button" class="resolved-remove" (click)="removePinnedContext(item)" aria-label="Remove context item">×</button>
                </span>
                <button type="button" class="resolved-clear-btn" (click)="clearPinnedContext()">Clear</button>
              </div>

              <!-- Auto-generated starter prompts grounded in this graph -->
              <div class="prompt-shelf" *ngIf="catalog.suggestedQuestions.length > 0">
                <div class="shelf-label">
                  <mat-icon>tips_and_updates</mat-icon>
                  <span>Suggested questions for this graph (click to ask):</span>
                </div>
                <div class="prompt-chips">
                  <button type="button"
                          class="prompt-chip"
                          *ngFor="let sq of catalog.suggestedQuestions"
                          (click)="runSuggestedQuestion(sq)">
                    <span class="prompt-chip-text">{{ sq.text }}</span>
                    <span class="prompt-chip-tag">{{ sq.hint }}</span>
                  </button>
                </div>
              </div>

              <!-- Browseable Graph Entities / Variables -->
              <div class="prompt-shelf" *ngIf="catalog.nodes.length > 0">
                <div class="shelf-head-row">
                  <div class="shelf-label">
                    <mat-icon>hub</mat-icon>
                    <span>Browse entities &amp; variables ({{ filteredCatalogNodes.length }} of {{ catalog.nodes.length }}) — click to ask:</span>
                  </div>
                  <input type="text"
                         class="mini-filter-input"
                         [(ngModel)]="entityFilter"
                         (ngModelChange)="rebuildFilteredCatalog()"
                         placeholder="Filter entities or types…" />
                </div>
                <div class="entity-browse-chips">
                  <button type="button"
                          class="browse-chip"
                          *ngFor="let n of filteredCatalogNodes.slice(0, 32)"
                          (click)="askAboutNode(n)"
                          [matTooltip]="'Ask about ' + nodeLabel(n) + ' (' + nodeType(n) + ')'">
                    <span class="browse-chip-name">{{ nodeLabel(n) }}</span>
                    <span class="browse-chip-type">{{ nodeType(n) }}</span>
                  </button>
                </div>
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
            <div class="guide-strip">
              <mat-icon>verified</mat-icon>
              <span>
                <strong>How logic checks work:</strong> Pick any predicate or claim below to check whether the KB
                <strong>SUPPORTS</strong> or <strong>REFUTES</strong> it (<strong>Verify</strong>) or inspect the full
                derivation tree (<strong>Explain</strong>). Click a predicate to browse real facts in the KB.
              </span>
            </div>

            <mat-card class="query-card">
              <div class="logic-composer-wrap">
                <app-atom-composer
                  [(atom)]="claimAtom"
                  [predicates]="catalog?.predicates || []"
                  [entities]="qaEntities"
                  [facts]="qaFacts"
                  [factSheetId]="activeFactSheetId"
                  [allowVariables]="false"
                  rawPlaceholder="e.g., worksFor(Alice, Acme) or subClassOf(Manager, Employee)"
                  (submitAction)="verifyClaim()">
                </app-atom-composer>
              </div>
              <div class="query-controls" style="margin-top: 8px;">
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

              <!-- Clickable verifiable sample claims -->
              <div class="prompt-shelf" *ngIf="catalog.suggestedClaims.length > 0">
                <div class="shelf-label">
                  <mat-icon>fact_check</mat-icon>
                  <span>Sample claims from this KB (click to verify):</span>
                </div>
                <div class="entity-browse-chips">
                  <button type="button"
                          class="browse-chip code-chip"
                          *ngFor="let sc of catalog.suggestedClaims"
                          (click)="runSuggestedClaim(sc)">
                    <code>{{ sc.atom }}</code>
                    <span class="browse-chip-type">{{ sc.label }}</span>
                  </button>
                </div>
              </div>

              <!-- Browseable Predicates — click to sample real grounded facts -->
              <div class="prompt-shelf" *ngIf="catalog.predicates.length > 0">
                <div class="shelf-label">
                  <mat-icon>list_alt</mat-icon>
                  <span>Discovered predicates ({{ catalog.predicates.length }}) — click to browse live facts:</span>
                </div>
                <div class="entity-browse-chips">
                  <button type="button"
                          class="browse-chip code-chip"
                          *ngFor="let p of catalog.predicates.slice(0, 32)"
                          [class.active]="browsedPredicate?.name === p.name"
                          (click)="browsePredicateFacts(p)">
                    <code>{{ p.name }}<span *ngIf="p.arity">/{{ p.arity }}</span></code>
                    <span class="browse-chip-type">{{ p.count }}</span>
                  </button>
                </div>

                <div *ngIf="browsingPredicate" class="loading-row">
                  <mat-spinner diameter="18"></mat-spinner>
                  <span>Sampling facts for <code>{{ browsedPredicate?.name }}</code>…</span>
                </div>

                <div *ngIf="!browsingPredicate && browsedFacts.length > 0" class="sampled-facts-box">
                  <div class="shelf-label">
                    <span>Grounded facts for <code>{{ browsedPredicate?.name }}</code> ({{ browsedFacts.length }}):</span>
                  </div>
                  <div class="sampled-fact-row" *ngFor="let f of browsedFacts.slice(0, 12)">
                    <code class="sampled-atom">{{ f.atom }}</code>
                    <span class="browse-chip-type">{{ (f.confidence * 100) | number:'1.0-0' }}%</span>
                    <button mat-stroked-button type="button" class="mini-act-btn" (click)="verifySampledAtom(f.atom)">Verify</button>
                    <button mat-stroked-button type="button" class="mini-act-btn" (click)="explainSampledAtom(f.atom)">Explain</button>
                  </div>
                </div>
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
                Confidence: {{ (verifyResult.calibratedConfidence || verifyResult.confidence) | number:'1.2-2' }}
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

        <!-- 3. One-Off Harness Chat (reuses UnifiedChatComponent via running chat harness) -->
        <mat-tab label="Harness Chat (One-Off)">
          <div class="tab-body">
            <app-one-off-harness-chat
              #oneOffChat
              *ngIf="harnessChatMounted"
              [title]="harnessChatTitle"
              [contextLabel]="harnessChatContextLabel"
              [factSheetId]="activeFactSheetId"
              [systemPrompt]="harnessChatSystemPrompt"
              [initialPrompt]="harnessChatInitialPrompt"
              [contextEntities]="graphContextEntities"
              [contextRelations]="graphContextRelations"
              [pinnedContext]="pinnedContextItems"
              (pinnedContextChange)="onPinnedContextChanged($event)">
            </app-one-off-harness-chat>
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
    .qa-header-controls { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
    .qa-sheet-select { height: 32px; padding: 0 10px; border-radius: 6px; border: 1px solid var(--border-color, rgba(0,0,0,0.18)); background: var(--bg-card, #fff); color: var(--text-primary, #1a1f36); font: inherit; font-size: 12.5px; max-width: 240px; }
    .inventory-pill { padding: 4px 10px; border-radius: 999px; font-size: 12px; background: rgba(37,99,235,0.09); color: var(--text-primary, #1e293b); }
    .empty-graph-strip { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; padding: 10px 14px; border-radius: 8px; background: rgba(25,118,210,0.08); border: 1px solid rgba(25,118,210,0.22); margin-bottom: 12px; font-size: 13px; }
    .empty-graph-text { flex: 1 1 280px; line-height: 1.45; }
    .empty-graph-text code { padding: 1px 5px; border-radius: 4px; background: rgba(0,0,0,0.07); font-size: 11.5px; }
    .empty-graph-actions { display: flex; gap: 8px; flex-wrap: wrap; }
    .guide-strip { display: flex; align-items: flex-start; gap: 8px; padding: 9px 12px; border-radius: 8px; background: rgba(99,102,241,0.07); border: 1px solid rgba(99,102,241,0.2); font-size: 12.5px; line-height: 1.5; }
    .guide-strip mat-icon { font-size: 18px; width: 18px; height: 18px; color: #4f46e5; flex-shrink: 0; margin-top: 1px; }
    .prompt-shelf { margin-top: 12px; padding-top: 10px; border-top: 1px solid var(--border-color, rgba(0,0,0,0.08)); display: flex; flex-direction: column; gap: 8px; }
    .shelf-head-row { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; }
    .shelf-label { display: inline-flex; align-items: center; gap: 6px; font-size: 12px; font-weight: 600; color: var(--text-secondary, #64748b); }
    .shelf-label mat-icon { font-size: 16px; width: 16px; height: 16px; }
    .mini-filter-input { height: 28px; padding: 0 10px; border-radius: 6px; border: 1px solid var(--border-color, rgba(0,0,0,0.18)); background: var(--bg-card, transparent); color: inherit; font: inherit; font-size: 12px; min-width: 190px; }
    .prompt-chips { display: flex; flex-wrap: wrap; gap: 8px; }
    .prompt-chip { display: inline-flex; align-items: center; gap: 8px; padding: 6px 11px; border-radius: 8px; border: 1px solid rgba(37,99,235,0.25); background: rgba(37,99,235,0.06); color: inherit; cursor: pointer; font: inherit; font-size: 12.5px; text-align: left; transition: background 0.15s, border-color 0.15s; }
    .prompt-chip:hover { background: rgba(37,99,235,0.14); border-color: rgba(37,99,235,0.5); }
    .prompt-chip-tag { font-size: 10.5px; padding: 2px 6px; border-radius: 999px; background: rgba(37,99,235,0.14); font-weight: 600; white-space: nowrap; }
    .entity-browse-chips { display: flex; flex-wrap: wrap; gap: 6px; }
    .browse-chip { display: inline-flex; align-items: center; gap: 6px; padding: 4px 9px; border-radius: 999px; border: 1px solid var(--border-color, rgba(0,0,0,0.16)); background: transparent; color: inherit; cursor: pointer; font: inherit; font-size: 12px; transition: background 0.12s, border-color 0.12s; }
    .browse-chip:hover, .browse-chip.active { background: rgba(37,99,235,0.12); border-color: rgba(37,99,235,0.45); }
    .browse-chip-type { font-size: 10.5px; opacity: 0.7; }
    .code-chip code { font-size: 11.5px; }
    .sampled-facts-box { display: flex; flex-direction: column; gap: 6px; padding: 8px 10px; border-radius: 8px; background: rgba(128,128,128,0.05); border: 1px solid var(--border-color, rgba(0,0,0,0.1)); }
    .sampled-fact-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 12px; }
    .sampled-atom { flex: 1 1 220px; font-size: 12px; }
    .mini-act-btn { line-height: 24px !important; min-height: 26px !important; padding: 0 10px !important; font-size: 11.5px !important; }
    .question-input-wrap { position: relative; flex: 1 1 360px; min-width: 240px; }
    .question-input-wrap .question-field { width: 100%; }
    .qa-token-menu { position: absolute; left: 0; right: 0; top: calc(100% - 14px); z-index: 40; max-height: 280px; overflow-y: auto; border-radius: 8px; border: 1px solid var(--border-color, rgba(0,0,0,0.18)); background: var(--bg-card, #ffffff); box-shadow: 0 10px 26px rgba(0,0,0,0.16); padding: 4px 0; }
    .qa-token-menu-hint { padding: 4px 10px 6px; font-size: 11px; opacity: 0.7; border-bottom: 1px solid var(--border-color, rgba(0,0,0,0.08)); }
    .qa-token-option { display: flex; align-items: center; gap: 8px; width: 100%; border: 0; background: transparent; color: inherit; padding: 7px 10px; text-align: left; cursor: pointer; font: inherit; font-size: 12.5px; }
    .qa-token-option:hover, .qa-token-option.active { background: rgba(37,99,235,0.12); }
    .qa-token-badge { display: inline-flex; align-items: center; justify-content: center; width: 18px; height: 18px; border-radius: 4px; font-size: 11px; font-weight: 700; font-family: monospace; flex-shrink: 0; }
    .qa-token-badge.entity { background: rgba(37,99,235,0.14); color: #1d4ed8; }
    .qa-token-badge.relation { background: rgba(124,58,237,0.14); color: #6d28d9; }
    .qa-token-name { font-weight: 600; }
    .qa-token-kind { font-size: 10.5px; padding: 1px 6px; border-radius: 999px; background: rgba(128,128,128,0.12); opacity: 0.85; }
    .qa-token-meta { margin-left: auto; font-size: 11px; opacity: 0.68; white-space: nowrap; }
    .resolved-context-strip { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin-top: 6px; padding: 6px 10px; border-radius: 8px; background: rgba(37,99,235,0.06); border: 1px solid rgba(37,99,235,0.16); font-size: 12px; }
    .resolved-context-label { display: inline-flex; align-items: center; gap: 4px; font-weight: 600; font-size: 11.5px; opacity: 0.78; }
    .resolved-context-label mat-icon { font-size: 15px; width: 15px; height: 15px; }
    .resolved-chip { display: inline-flex; align-items: center; gap: 3px; padding: 2px 8px; border-radius: 999px; background: rgba(37,99,235,0.12); border: 1px solid rgba(37,99,235,0.28); font-size: 11.5px; font-weight: 500; }
    .resolved-chip.relation { background: rgba(124,58,237,0.12); border-color: rgba(124,58,237,0.28); }
    .resolved-sigil { font-family: monospace; font-weight: 700; opacity: 0.75; }
    .resolved-detail { opacity: 0.7; font-size: 10.5px; }
    .resolved-remove { border: 0; background: transparent; color: inherit; cursor: pointer; font-size: 13px; line-height: 1; padding: 0 0 0 3px; opacity: 0.7; }
    .resolved-remove:hover { opacity: 1; }
    .resolved-clear-btn { border: 0; background: transparent; color: var(--mat-sys-primary, #1976d2); cursor: pointer; font: inherit; font-size: 11.5px; margin-left: auto; }
  `]
})
export class GraphQaPanelComponent implements OnInit, OnDestroy {
  info: GraphRagInfoResponse | null = null;
  activeFactSheetId: number | null = null;
  factSheets: FactSheet[] = [];
  kgraphArchives: KgraphArchiveItem[] = [];
  activeKgraph: ActiveKgraphState | null = null;
  activatingKgraph = false;
  selectedScopeKey = '';
  catalog: GraphCatalogSnapshot;
  selectedTabIndex = 0;

  entityFilter = '';
  filteredCatalogNodes: GraphNode[] = [];

  browsedPredicate: PredicateEntry | null = null;
  browsingPredicate = false;
  browsedFacts: { atom: string; confidence: number }[] = [];

  question = '';
  searchType: GraphRagSearchType = 'HYBRID';
  asking = false;
  qaError: string | null = null;
  qaResult: GraphRagSearchResponse | null = null;

  claimAtom = '';
  qaEntities: KbEntityEntry[] = [];
  qaFacts: KbFactEntry[] = [];
  verifying = false;
  logicError: string | null = null;
  verifyResult: VerifyResponse | null = null;
  explainResult: ExplainResponse | null = null;

  @ViewChild('oneOffChat') private oneOffChat?: OneOffHarnessChatComponent;
  @ViewChild('questionInput') private questionInput?: ElementRef<HTMLInputElement>;
  harnessChatMounted = false;
  harnessChatInitialPrompt = '';

  // Inline token autocomplete & resolved graph context
  questionAutocompleteOpen = false;
  questionSuggestions: OneOffGraphContextItem[] = [];
  questionSuggestionIndex = 0;
  private questionTokenRange: { start: number; end: number } | null = null;
  pinnedContextItems: OneOffGraphContextItem[] = [];
  graphContextEntities: OneOffGraphContextItem[] = [];
  graphContextRelations: OneOffGraphContextItem[] = [];

  private readonly destroy$ = new Subject<void>();

  constructor(
    private readonly graphRag: GraphRagService,
    private readonly kbGrounding: KbGroundingService,
    private readonly factSheetsSvc: FactSheetService,
    private readonly graphCatalog: GraphCatalogService,
    private readonly route: ActivatedRoute,
    private readonly router: Router,
    @Optional() private readonly kgraphActivation?: KgraphActivationService
  ) {
    this.catalog = this.graphCatalog.current;
  }

  ngOnInit(): void {
    this.factSheetsSvc.sheets$
      .pipe(takeUntil(this.destroy$))
      .subscribe(list => {
        this.factSheets = list || [];
      });
    this.factSheetsSvc.loadSheets().subscribe({ error: () => {} });

    if (this.kgraphActivation) {
      this.kgraphActivation.archives$
        .pipe(takeUntil(this.destroy$))
        .subscribe(list => {
          this.kgraphArchives = list || [];
        });
      this.kgraphActivation.activeKgraph$
        .pipe(takeUntil(this.destroy$))
        .subscribe(active => {
          this.activeKgraph = active;
          this.syncSelectedScopeKey();
        });
      this.kgraphActivation.activating$
        .pipe(takeUntil(this.destroy$))
        .subscribe(flag => {
          this.activatingKgraph = flag;
        });
      this.kgraphActivation.ensureLoaded();
    }

    this.graphCatalog.snapshot$
      .pipe(takeUntil(this.destroy$))
      .subscribe(snap => {
        this.catalog = snap;
        this.rebuildFilteredCatalog();
        this.rebuildGraphContextCatalog();
      });

    this.factSheetsSvc.activeSheet$
      .pipe(takeUntil(this.destroy$))
      .subscribe(fs => {
        const nextId = fs?.id ?? null;
        if (nextId !== this.activeFactSheetId) {
          this.pinnedContextItems = [];
        }
        this.activeFactSheetId = nextId;
        this.syncSelectedScopeKey();
        this.graphCatalog.load(this.activeFactSheetId);
        this.loadQaKbSuggestions();
      });

    this.graphRag.getInfo()
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: info => { this.info = info; },
        error: () => { this.info = { available: false, type: 'unavailable' }; }
      });

    this.route.queryParamMap
      .pipe(takeUntil(this.destroy$))
      .subscribe(params => {
        const q = params.get('q');
        const atom = params.get('atom');
        const tab = params.get('tab');
        const strategy = params.get('strategy') as GraphRagSearchType | null;
        const mode = params.get('mode');
        if (strategy && ['HYBRID', 'LOCAL', 'GLOBAL', 'CAUSAL', 'PROBABILISTIC'].includes(strategy)) {
          this.searchType = strategy;
        }
        if (atom) {
          this.selectedTabIndex = 1;
          this.claimAtom = atom;
          if (mode === 'explain') {
            this.explainClaim();
          } else {
            this.verifyClaim();
          }
        } else if (q) {
          this.selectedTabIndex = 0;
          this.question = q;
          this.askQuestion();
        } else if (tab === 'verify') {
          this.selectedTabIndex = 1;
        } else if (tab === 'chat') {
          this.selectedTabIndex = 2;
          this.harnessChatMounted = true;
        }
      });
  }

  ngOnDestroy(): void {
    this.destroy$.next();
    this.destroy$.complete();
  }

  private syncSelectedScopeKey(): void {
    if (this.activeKgraph?.active && this.activeKgraph.path
        && (this.activeFactSheetId == null || this.activeKgraph.factSheetId === this.activeFactSheetId)) {
      this.selectedScopeKey = `kgraph:${this.activeKgraph.path}`;
      return;
    }
    this.selectedScopeKey = this.activeFactSheetId != null ? `sheet:${this.activeFactSheetId}` : '';
  }

  onScopeSelect(scopeKey: string): void {
    if (!scopeKey || scopeKey === this.selectedScopeKey) return;
    if (scopeKey.startsWith('kgraph:')) {
      this.activateKgraphArchive(scopeKey.slice('kgraph:'.length), false);
      return;
    }
    if (scopeKey.startsWith('sheet:')) {
      const id = Number(scopeKey.slice('sheet:'.length));
      if (!isNaN(id)) {
        this.onFactSheetSelect(id);
      }
    }
  }

  activateKgraphArchive(path: string, reload = false): void {
    if (!this.kgraphActivation || !path) return;
    this.kgraphActivation.activate(path, { reload }).subscribe({
      next: res => {
        this.activeFactSheetId = res.factSheetId;
        this.browsedPredicate = null;
        this.browsedFacts = [];
      },
      error: () => {
        this.syncSelectedScopeKey();
      }
    });
  }

  reloadActiveKgraph(): void {
    if (this.activeKgraph?.path) {
      this.activateKgraphArchive(this.activeKgraph.path, true);
    }
  }

  onFactSheetSelect(id: number): void {
    if (id === this.activeFactSheetId) return;
    this.factSheetsSvc.activateSheet(id).subscribe({
      next: () => {
        this.activeFactSheetId = id;
        this.browsedPredicate = null;
        this.browsedFacts = [];
        this.kgraphActivation?.syncWithFactSheet(id);
        this.graphCatalog.load(id, true);
      },
      error: () => {
        this.syncSelectedScopeKey();
      }
    });
  }

  refreshCatalog(): void {
    this.graphCatalog.load(this.activeFactSheetId, true);
  }

  rebuildFilteredCatalog(): void {
    const q = this.entityFilter.trim().toLowerCase();
    if (!q) {
      this.filteredCatalogNodes = this.catalog.nodes;
      return;
    }
    this.filteredCatalogNodes = this.catalog.nodes.filter(n =>
      this.nodeLabel(n).toLowerCase().includes(q)
      || this.nodeType(n).toLowerCase().includes(q)
      || (n.nodeId || '').toLowerCase().includes(q)
    );
  }

  nodeLabel(n: GraphNode): string {
    return this.graphCatalog.nodeLabel(n);
  }

  nodeType(n: GraphNode): string {
    return this.graphCatalog.nodeEntityType(n);
  }

  runSuggestedQuestion(sq: SuggestedQuestion): void {
    this.question = sq.text;
    this.searchType = sq.strategy;
    this.askQuestion();
  }

  askAboutNode(n: GraphNode): void {
    const name = this.nodeLabel(n);
    if (!name) return;
    this.pinContextItem({ kind: 'entity', name, detail: this.nodeType(n) });
    this.question = `What is known about ${name} and how does it connect to other entities in this graph?`;
    this.searchType = 'HYBRID';
    this.askQuestion();
  }

  runSuggestedClaim(sc: SuggestedClaim): void {
    this.claimAtom = sc.atom;
    this.verifyClaim();
  }

  browsePredicateFacts(p: PredicateEntry): void {
    this.browsedPredicate = p;
    this.browsingPredicate = true;
    this.browsedFacts = [];
    const arity = p.arity && p.arity > 0 ? p.arity : 2;
    const args = arity === 1 ? ['?x'] : arity === 2 ? ['?x', '?y'] : Array.from({ length: arity }, (_, i) => `?a${i + 1}`);
    this.kbGrounding.query({ predicate: p.name, args, factSheetId: this.activeFactSheetId })
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: (res: QueryResponse) => {
          this.browsingPredicate = false;
          const rows = res?.bindings || [];
          this.browsedFacts = rows.map(row => {
            const vals = row.map(b => /\s/.test(b.value) ? `"${b.value}"` : b.value);
            const conf = row.reduce((min, b) => Math.min(min, b.confidence ?? 1), 1);
            return { atom: `${p.name}(${vals.join(', ')})`, confidence: conf };
          });
        },
        error: () => {
          this.browsingPredicate = false;
          this.browsedFacts = [];
        }
      });
  }

  verifySampledAtom(atom: string): void {
    this.claimAtom = atom;
    this.verifyClaim();
  }

  private loadQaKbSuggestions(): void {
    if (typeof this.kbGrounding.listEntities === 'function') {
      this.kbGrounding.listEntities({ factSheetId: this.activeFactSheetId, limit: 100, offset: 0 })
        .pipe(takeUntil(this.destroy$))
        .subscribe({
          next: resp => {
            if (resp?.entities?.length) {
              this.qaEntities = resp.entities;
            } else {
              this.syncQaEntitiesFromCatalog();
            }
            this.rebuildGraphContextCatalog();
          },
          error: () => {
            this.syncQaEntitiesFromCatalog();
            this.rebuildGraphContextCatalog();
          }
        });
    } else {
      this.syncQaEntitiesFromCatalog();
      this.rebuildGraphContextCatalog();
    }
    if (typeof this.kbGrounding.listFacts === 'function') {
      this.kbGrounding.listFacts({ factSheetId: this.activeFactSheetId, limit: 50, offset: 0 })
        .pipe(takeUntil(this.destroy$))
        .subscribe({
          next: resp => { this.qaFacts = resp?.facts || []; },
          error: () => { this.qaFacts = []; }
        });
    }
  }

  private syncQaEntitiesFromCatalog(): void {
    const nodes = this.catalog?.nodes || [];
    this.qaEntities = nodes.map(n => {
      const label = this.graphCatalog.nodeLabel(n);
      return { name: label, displayName: label, factCount: 0, predicates: [this.graphCatalog.nodeEntityType(n)] };
    });
  }

  explainSampledAtom(atom: string): void {
    this.claimAtom = atom;
    this.explainClaim();
  }

  openSimulator(): void {
    this.router.navigate(['/reasoning'], { queryParams: { tab: 'simulator' } });
  }

  openKgraph(): void {
    this.router.navigate(['/kgraph']);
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

  onTabChange(index: number): void {
    if (index === 2) {
      this.harnessChatMounted = true;
    }
  }

  openInHarnessChat(prompt?: string): void {
    const text = (prompt || '').trim();
    this.harnessChatMounted = true;
    this.selectedTabIndex = 2;
    if (text) {
      this.harnessChatInitialPrompt = text;
      setTimeout(() => this.oneOffChat?.prefillPrompt(text, false), 0);
    }
  }

  get harnessChatTitle(): string {
    if (this.activeKgraph?.active && this.activeKgraph.name) {
      return `Graph QA: ${this.activeKgraph.name}`;
    }
    const sheet = this.factSheets.find(s => s.id === this.activeFactSheetId);
    if (sheet) {
      return `Graph QA: ${sheet.name}`;
    }
    return 'Graph QA (One-Off Harness Chat)';
  }

  get harnessChatContextLabel(): string {
    const parts: string[] = [];
    if (this.activeKgraph?.active && this.activeKgraph.name) {
      parts.push(this.activeKgraph.name);
    }
    if (this.activeFactSheetId !== null && this.activeFactSheetId !== undefined) {
      const sheet = this.factSheets.find(s => s.id === this.activeFactSheetId);
      parts.push(sheet ? `${sheet.name} (#${sheet.id})` : `Fact Sheet #${this.activeFactSheetId}`);
    }
    if (this.catalog.totalNodes > 0 || this.catalog.predicates.length > 0) {
      parts.push(`${this.catalog.totalNodes} nodes · ${this.catalog.predicates.length} predicates`);
    }
    return parts.join(' · ') || 'Active Knowledge Graph';
  }

  get harnessChatSystemPrompt(): string {
    const lines: string[] = [
      'You are answering a one-off question launched from Kompile Contextual Intelligence (Ask & Logic QA).'
    ];
    if (this.activeFactSheetId !== null && this.activeFactSheetId !== undefined) {
      lines.push(`Active factSheetId: ${this.activeFactSheetId}. Pass factSheetId=${this.activeFactSheetId} when calling graph or KB grounding MCP tools.`);
    }
    if (this.activeKgraph?.active && this.activeKgraph.path) {
      lines.push(`Active .kgraph archive: ${this.activeKgraph.name} (${this.activeKgraph.path}).`);
    }
    const pinnedEntities = this.pinnedContextItems.filter(i => i.kind === 'entity');
    const pinnedRelations = this.pinnedContextItems.filter(i => i.kind === 'relation');
    if (pinnedEntities.length > 0) {
      const desc = pinnedEntities.map(e => e.detail ? `${e.name} (${e.detail})` : e.name).join(', ');
      lines.push(`Resolved focus entities: ${desc}.`);
    }
    if (pinnedRelations.length > 0) {
      const desc = pinnedRelations.map(r => r.detail ? `${r.name} (${r.detail})` : r.name).join(', ');
      lines.push(`Resolved focus relations: ${desc}.`);
    }
    if (this.pinnedContextItems.length > 0 && this.qaFacts.length > 0) {
      const needles = this.pinnedContextItems.map(i => i.name.toLowerCase());
      const matchingFacts = this.qaFacts
        .filter(f => {
          const atom = (f.atom || '').toLowerCase();
          return needles.some(n => atom.includes(n));
        })
        .slice(0, 10)
        .map(f => f.atom);
      if (matchingFacts.length > 0) {
        lines.push(`Matching grounded KB facts: ${matchingFacts.join('; ')}.`);
      }
    }
    if (this.catalog.predicates.length > 0) {
      const samplePreds = this.catalog.predicates.slice(0, 15).map(p => p.name).join(', ');
      lines.push(`Available KB predicates (${this.catalog.predicates.length} total): ${samplePreds}.`);
    }
    if (this.graphContextEntities.length > 0 && pinnedEntities.length === 0) {
      const sampleEnts = this.graphContextEntities.slice(0, 15).map(e => e.name).join(', ');
      lines.push(`Key entities in scope (${this.graphContextEntities.length} total): ${sampleEnts}.`);
    }
    lines.push('Prefer verifying claims and querying facts via the Kompile graph/KB tools (knowledge_graph, ask_graph_verify, ask_graph_query, ask_graph_explain, graph_reason) before answering.');
    return lines.join(' ');
  }

  onQuestionInput(event: Event): void {
    const input = event.target as HTMLInputElement | null;
    this.updateQuestionAutocomplete(input?.selectionStart ?? this.question.length);
  }

  onQuestionCursorChange(event: Event): void {
    const input = event.target as HTMLInputElement | null;
    this.updateQuestionAutocomplete(input?.selectionStart ?? this.question.length);
  }

  onQuestionKeydown(event: KeyboardEvent): void {
    if (this.questionAutocompleteOpen && this.questionSuggestions.length > 0) {
      if (event.key === 'ArrowDown') {
        event.preventDefault();
        this.questionSuggestionIndex = (this.questionSuggestionIndex + 1) % this.questionSuggestions.length;
        return;
      }
      if (event.key === 'ArrowUp') {
        event.preventDefault();
        this.questionSuggestionIndex = (this.questionSuggestionIndex - 1 + this.questionSuggestions.length) % this.questionSuggestions.length;
        return;
      }
      if (event.key === 'Tab' || event.key === 'Enter') {
        event.preventDefault();
        this.applyQuestionSuggestion(this.questionSuggestions[this.questionSuggestionIndex]);
        return;
      }
      if (event.key === 'Escape') {
        event.preventDefault();
        this.closeQuestionAutocomplete();
        return;
      }
    }
    if (event.key === 'Enter') {
      event.preventDefault();
      this.askQuestion();
    }
  }

  closeQuestionAutocomplete(): void {
    this.questionAutocompleteOpen = false;
  }

  applyQuestionSuggestion(item: OneOffGraphContextItem): void {
    if (!item?.name) return;
    const range = this.questionTokenRange;
    const text = this.question || '';
    if (range) {
      const before = text.slice(0, range.start);
      const after = text.slice(range.end);
      const spacer = after.startsWith(' ') ? '' : ' ';
      this.question = `${before}${item.name}${spacer}${after}`;
      const nextCursor = before.length + item.name.length + spacer.length;
      setTimeout(() => {
        const el = this.questionInput?.nativeElement;
        if (el) {
          el.focus();
          el.setSelectionRange(nextCursor, nextCursor);
        }
      }, 0);
    } else {
      this.question = `${text}${text && !text.endsWith(' ') ? ' ' : ''}${item.name} `;
    }
    this.pinContextItem(item);
    this.questionAutocompleteOpen = false;
    this.questionSuggestions = [];
    this.questionTokenRange = null;
  }

  onPinnedContextChanged(items: OneOffGraphContextItem[]): void {
    this.pinnedContextItems = items;
  }

  pinContextItem(item: OneOffGraphContextItem): void {
    if (!item?.name) return;
    const exists = this.pinnedContextItems.some(
      p => p.kind === item.kind && p.name.toLowerCase() === item.name.toLowerCase()
    );
    if (!exists) {
      this.pinnedContextItems = [...this.pinnedContextItems, item];
    }
  }

  removePinnedContext(item: OneOffGraphContextItem): void {
    this.pinnedContextItems = this.pinnedContextItems.filter(
      p => !(p.kind === item.kind && p.name.toLowerCase() === item.name.toLowerCase())
    );
  }

  clearPinnedContext(): void {
    this.pinnedContextItems = [];
  }

  private rebuildGraphContextCatalog(): void {
    const entMap = new Map<string, OneOffGraphContextItem>();
    for (const e of this.qaEntities || []) {
      const name = (e.displayName || e.name || '').trim();
      if (!name) continue;
      const key = name.toLowerCase();
      if (!entMap.has(key)) {
        entMap.set(key, {
          kind: 'entity',
          name,
          detail: e.predicates?.length ? e.predicates.slice(0, 2).join(', ') : undefined,
          count: e.factCount || undefined
        });
      }
    }
    for (const n of this.catalog?.nodes || []) {
      const name = this.nodeLabel(n).trim();
      if (!name) continue;
      const key = name.toLowerCase();
      const existing = entMap.get(key);
      const type = this.nodeType(n);
      if (!existing) {
        entMap.set(key, { kind: 'entity', name, detail: type || undefined });
      } else if (!existing.detail && type) {
        existing.detail = type;
      }
    }
    this.graphContextEntities = Array.from(entMap.values())
      .sort((a, b) => (b.count || 0) - (a.count || 0) || a.name.localeCompare(b.name));

    this.graphContextRelations = (this.catalog?.predicates || [])
      .filter(p => Boolean(p?.name?.trim()))
      .map(p => ({
        kind: 'relation' as const,
        name: p.name.trim(),
        detail: p.arity ? `arity ${p.arity}` : undefined,
        count: p.count || undefined
      }))
      .sort((a, b) => (b.count || 0) - (a.count || 0) || a.name.localeCompare(b.name));
  }

  private updateQuestionAutocomplete(cursorPos: number): void {
    const text = this.question || '';
    const beforeCursor = text.slice(0, cursorPos);
    const match = /(^|[\s,(])([@#]?)([A-Za-z0-9_.:-]*)$/.exec(beforeCursor);
    if (!match) {
      this.questionAutocompleteOpen = false;
      this.questionSuggestions = [];
      this.questionTokenRange = null;
      return;
    }
    const sigil = match[2];
    const query = match[3] || '';
    if (!sigil && query.length < 2) {
      this.questionAutocompleteOpen = false;
      this.questionSuggestions = [];
      this.questionTokenRange = null;
      return;
    }

    const tokenStart = beforeCursor.length - sigil.length - query.length;
    const qLower = query.toLowerCase();
    const matchPool = (pool: OneOffGraphContextItem[], limit: number) => {
      if (!qLower) return pool.slice(0, limit);
      const starts: OneOffGraphContextItem[] = [];
      const includes: OneOffGraphContextItem[] = [];
      for (const item of pool) {
        const lower = item.name.toLowerCase();
        if (lower.startsWith(qLower)) {
          starts.push(item);
        } else if (lower.includes(qLower)) {
          includes.push(item);
        }
        if (starts.length >= limit) break;
      }
      return [...starts, ...includes].slice(0, limit);
    };

    let suggestions: OneOffGraphContextItem[];
    if (sigil === '@') {
      suggestions = matchPool(this.graphContextEntities, 10);
    } else if (sigil === '#') {
      suggestions = matchPool(this.graphContextRelations, 10);
    } else {
      suggestions = [
        ...matchPool(this.graphContextEntities, 6),
        ...matchPool(this.graphContextRelations, 6)
      ];
    }

    this.questionTokenRange = { start: tokenStart, end: cursorPos };
    this.questionSuggestions = suggestions;
    this.questionSuggestionIndex = 0;
    this.questionAutocompleteOpen = suggestions.length > 0;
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

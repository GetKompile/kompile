/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import {
  Component,
  EventEmitter,
  Input,
  OnChanges,
  OnDestroy,
  Optional,
  Output,
  SimpleChanges
} from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { MatAutocompleteModule } from '@angular/material/autocomplete';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Subject, of } from 'rxjs';
import { catchError, debounceTime, distinctUntilChanged, switchMap, takeUntil } from 'rxjs/operators';
import {
  KbEntityEntry,
  KbFactEntry,
  KbGroundingService,
  PredicateEntry
} from '../../services/kb-grounding.service';

/**
 * Reusable zero-typing FOL / KB Atom Composer.
 *
 * Replaces raw `predicate(arg1, arg2)` text boxes with:
 *  - A searchable "Pick existing fact…" quick-select dropdown
 *  - Structured Relation + arity-matched Subject/Object Entity dropdowns (with optional ?var pills)
 *  - A one-click Swap button for binary relations and an opt-in Raw Syntax toggle for power users
 */
@Component({
  selector: 'app-atom-composer',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatAutocompleteModule,
    MatButtonModule,
    MatIconModule,
    MatTooltipModule
  ],
  template: `
    <div class="atom-composer" [class.compact]="compact">
      <!-- Top bar: quick-pick existing fact + Builder / Raw toggle -->
      <div class="composer-top">
        <div class="fact-pick-wrap" *ngIf="showFactPicker">
          <mat-icon class="prefix-icon">fact_check</mat-icon>
          <input type="text"
                 class="composer-input fact-pick-input"
                 [(ngModel)]="factQuery"
                 (ngModelChange)="onFactQueryChange($event)"
                 [matAutocomplete]="factPickAuto"
                 placeholder="Pick existing KB fact…">
          <mat-autocomplete #factPickAuto="matAutocomplete" (optionSelected)="onExistingFactPicked($event.option.value)">
            <mat-option *ngFor="let f of matchedFacts; trackBy: trackByFact" [value]="f.atom">
              <span class="ac-row">
                <code class="ac-atom">{{ formatFactDisplay(f) }}</code>
                <span class="ac-badge">{{ (f.confidence * 100).toFixed(0) }}%</span>
              </span>
            </mat-option>
            <mat-option *ngIf="matchedFacts.length === 0" disabled>
              <span class="ac-empty">No matching KB facts</span>
            </mat-option>
          </mat-autocomplete>
        </div>

        <div class="composer-mode-group" role="group" aria-label="Atom input mode">
          <button type="button"
                  class="mode-pill"
                  [class.active]="mode === 'builder'"
                  (click)="setMode('builder')">
            <mat-icon>tune</mat-icon>
            Builder
          </button>
          <button type="button"
                  class="mode-pill"
                  [class.active]="mode === 'raw'"
                  (click)="setMode('raw')">
            <mat-icon>code</mat-icon>
            Raw
          </button>
          <button type="button"
                  class="mode-icon-btn"
                  *ngIf="predicate || hasAnyArg()"
                  (click)="clearAll()"
                  matTooltip="Clear atom">
            <mat-icon>close</mat-icon>
          </button>
        </div>
      </div>

      <!-- Structured Builder Mode (default — zero syntax typing) -->
      <div class="composer-builder" *ngIf="mode === 'builder'">
        <div class="slot-field relation-slot">
          <label class="slot-label">Relation</label>
          <input type="text"
                 class="composer-input"
                 [(ngModel)]="predicate"
                 (ngModelChange)="onPredicateChange($event)"
                 (keydown.enter)="emitSubmit()"
                 [matAutocomplete]="relAuto"
                 placeholder="Pick or search relation…">
          <mat-autocomplete #relAuto="matAutocomplete" (optionSelected)="onRelationSelected($event.option.value)">
            <mat-option *ngFor="let p of filteredRelations(); trackBy: trackByPredicate" [value]="p.name">
              <span class="ac-row">
                <code>{{ p.name }}<span *ngIf="p.arity">/{{ p.arity }}</span></code>
                <span class="ac-badge">{{ p.count }} facts</span>
              </span>
            </mat-option>
            <mat-option *ngIf="filteredRelations().length === 0" disabled>
              <span class="ac-empty">No matching relations — type a custom name</span>
            </mat-option>
          </mat-autocomplete>
        </div>

        <ng-container *ngFor="let arg of args; let idx = index; trackBy: trackByIndex">
          <div class="slot-field arg-slot">
            <label class="slot-label">
              <span>{{ argLabel(idx) }}</span>
              <span class="slot-label-actions">
                <button type="button"
                        class="var-pill"
                        *ngIf="allowVariables"
                        [class.active]="isVariable(arg)"
                        (click)="toggleVariable(idx)"
                        matTooltip="Toggle ?variable wildcard">
                  {{ isVariable(arg) ? arg : '?var' }}
                </button>
                <button type="button"
                        class="remove-arg-btn"
                        *ngIf="args.length > 1 && idx >= 2"
                        (click)="removeArg(idx)"
                        matTooltip="Remove argument">
                  ×
                </button>
              </span>
            </label>
            <input type="text"
                   class="composer-input"
                   [ngModel]="args[idx]"
                   (ngModelChange)="onArgChange(idx, $event)"
                   (focus)="onArgFocus(idx)"
                   (keydown.enter)="emitSubmit()"
                   [matAutocomplete]="entAuto"
                   [placeholder]="argPlaceholder(idx)">
            <mat-autocomplete #entAuto="matAutocomplete" (optionSelected)="onEntitySelected(idx, $event.option.value)">
              <mat-option *ngFor="let e of filteredEntitiesFor(args[idx]); trackBy: trackByEntity" [value]="e.name">
                <span class="ac-row">
                  <span class="ac-ent-name">{{ e.displayName }}</span>
                  <span class="ac-badge" *ngIf="e.factCount > 0">{{ e.factCount }}</span>
                </span>
              </mat-option>
              <mat-option *ngIf="filteredEntitiesFor(args[idx]).length === 0" disabled>
                <span class="ac-empty">No matching entities — type any value</span>
              </mat-option>
            </mat-autocomplete>
          </div>

          <button type="button"
                  class="swap-btn"
                  *ngIf="idx === 0 && args.length === 2"
                  (click)="swapFirstTwoArgs()"
                  matTooltip="Swap Subject and Object">
            <mat-icon>swap_horiz</mat-icon>
          </button>
        </ng-container>

        <button type="button"
                class="add-arg-btn"
                *ngIf="args.length < 5"
                (click)="addArg()"
                matTooltip="Add another argument">
          <mat-icon>add</mat-icon>
        </button>
      </div>

      <!-- Raw Syntax Mode (power users) -->
      <div class="composer-raw" *ngIf="mode === 'raw'">
        <input type="text"
               class="composer-input raw-input"
               [(ngModel)]="rawText"
               (ngModelChange)="onRawChange($event)"
               (keydown.enter)="emitSubmit()"
               [matAutocomplete]="rawAuto"
               [placeholder]="rawPlaceholder">
        <mat-autocomplete #rawAuto="matAutocomplete" (optionSelected)="onRawOptionSelected($event.option.value)">
          <mat-option *ngFor="let opt of rawSuggestions()" [value]="opt.value">
            <span class="ac-row">
              <code>{{ opt.label }}</code>
              <span class="ac-badge">{{ opt.meta }}</span>
            </span>
          </mat-option>
        </mat-autocomplete>
      </div>

      <!-- Live formatted preview bar -->
      <div class="composer-preview" *ngIf="mode === 'builder' && formattedAtom">
        <span class="preview-chip">Atom</span>
        <code class="preview-code">{{ formattedAtom }}</code>
      </div>
    </div>
  `,
  styles: [`
    .atom-composer {
      display: flex;
      flex-direction: column;
      gap: 8px;
      padding: 10px;
      border-radius: 7px;
      border: 1px solid var(--border-color, #d0d7de);
      background: var(--surface-alt, #f8f9fa);
    }

    .atom-composer.compact {
      padding: 8px;
      gap: 6px;
    }

    .composer-top {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
    }

    .fact-pick-wrap {
      position: relative;
      display: flex;
      align-items: center;
      flex: 1 1 220px;
      min-width: 180px;
    }

    .prefix-icon {
      position: absolute;
      left: 7px;
      font-size: 15px;
      width: 15px;
      height: 15px;
      color: var(--text-secondary, #6b7280);
      pointer-events: none;
    }

    .composer-input {
      width: 100%;
      box-sizing: border-box;
      padding: 6px 9px;
      border-radius: 6px;
      border: 1px solid var(--border-color, #d0d7de);
      background: var(--bg-surface, #ffffff);
      color: var(--text-primary, #1a1f36);
      font-size: 12.5px;
      outline: none;
    }

    .composer-input:focus {
      border-color: var(--accent-color, #3f51b5);
      box-shadow: 0 0 0 2px rgba(63, 81, 181, 0.14);
    }

    .fact-pick-input {
      padding-left: 28px;
      font-size: 12px;
    }

    .raw-input {
      font-family: 'Fira Mono', 'Consolas', monospace;
    }

    .composer-mode-group {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      flex-shrink: 0;
    }

    .mode-pill {
      display: inline-flex;
      align-items: center;
      gap: 3px;
      padding: 3px 8px;
      border-radius: 999px;
      border: 1px solid var(--border-color, #d0d7de);
      background: transparent;
      color: var(--text-secondary, #6b7280);
      font-size: 11px;
      font-weight: 600;
      cursor: pointer;
    }

    .mode-pill mat-icon {
      font-size: 13px;
      width: 13px;
      height: 13px;
    }

    .mode-pill.active {
      border-color: var(--accent-color, #3f51b5);
      background: rgba(63, 81, 181, 0.14);
      color: var(--accent-color, #3f51b5);
    }

    .mode-icon-btn {
      display: inline-flex;
      align-items: center;
      justify-content: center;
      width: 24px;
      height: 24px;
      border-radius: 50%;
      border: none;
      background: transparent;
      color: var(--text-secondary, #6b7280);
      cursor: pointer;
    }

    .mode-icon-btn:hover {
      background: rgba(148, 163, 184, 0.2);
    }

    .mode-icon-btn mat-icon {
      font-size: 15px;
      width: 15px;
      height: 15px;
    }

    .composer-builder {
      display: flex;
      flex-wrap: wrap;
      align-items: flex-end;
      gap: 8px;
    }

    .slot-field {
      display: flex;
      flex-direction: column;
      gap: 3px;
      flex: 1 1 150px;
      min-width: 130px;
    }

    .relation-slot {
      flex: 1.1 1 170px;
    }

    .slot-label {
      display: flex;
      align-items: center;
      justify-content: space-between;
      font-size: 11px;
      font-weight: 600;
      color: var(--text-secondary, #4b5563);
    }

    .slot-label-actions {
      display: inline-flex;
      align-items: center;
      gap: 4px;
    }

    .var-pill {
      border: 1px solid var(--border-color, #d0d7de);
      background: transparent;
      color: var(--text-secondary, #6b7280);
      border-radius: 999px;
      font-family: 'Fira Mono', 'Consolas', monospace;
      font-size: 10px;
      font-weight: 600;
      padding: 0 6px;
      cursor: pointer;
    }

    .var-pill.active {
      border-color: #8e44ad;
      background: rgba(142, 68, 173, 0.14);
      color: #8e44ad;
    }

    .remove-arg-btn {
      border: none;
      background: transparent;
      color: var(--text-secondary, #6b7280);
      font-size: 13px;
      font-weight: 700;
      cursor: pointer;
      padding: 0 3px;
      line-height: 1;
    }

    .swap-btn,
    .add-arg-btn {
      display: inline-flex;
      align-items: center;
      justify-content: center;
      height: 30px;
      width: 30px;
      flex-shrink: 0;
      border-radius: 6px;
      border: 1px solid var(--border-color, #d0d7de);
      background: var(--bg-surface, #ffffff);
      color: var(--text-secondary, #4b5563);
      cursor: pointer;
    }

    .swap-btn:hover,
    .add-arg-btn:hover {
      border-color: var(--accent-color, #3f51b5);
      color: var(--accent-color, #3f51b5);
    }

    .swap-btn mat-icon,
    .add-arg-btn mat-icon {
      font-size: 16px;
      width: 16px;
      height: 16px;
    }

    .composer-preview {
      display: flex;
      align-items: center;
      gap: 6px;
      font-size: 12px;
      padding-top: 2px;
    }

    .preview-chip {
      font-size: 10px;
      font-weight: 700;
      text-transform: uppercase;
      padding: 1px 6px;
      border-radius: 4px;
      background: rgba(37, 99, 235, 0.12);
      color: #2563eb;
    }

    .preview-code {
      font-family: 'Fira Mono', 'Consolas', monospace;
      font-weight: 600;
      color: var(--text-primary, #1a1f36);
      word-break: break-all;
    }

    .ac-row {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 10px;
      width: 100%;
      font-size: 12px;
    }

    .ac-atom {
      font-family: 'Fira Mono', 'Consolas', monospace;
      overflow: hidden;
      text-overflow: ellipsis;
    }

    .ac-ent-name {
      overflow: hidden;
      text-overflow: ellipsis;
    }

    .ac-badge {
      font-size: 10.5px;
      color: var(--text-secondary, #6b7280);
      flex-shrink: 0;
    }

    .ac-empty {
      font-size: 11.5px;
      font-style: italic;
      color: var(--text-secondary, #6b7280);
    }

    :host-context(.dark-theme) .atom-composer {
      background: rgba(255, 255, 255, 0.03);
      border-color: rgba(255, 255, 255, 0.12);
    }

    :host-context(.dark-theme) .composer-input,
    :host-context(.dark-theme) .swap-btn,
    :host-context(.dark-theme) .add-arg-btn {
      background: rgba(255, 255, 255, 0.06);
      border-color: rgba(255, 255, 255, 0.14);
      color: var(--text-primary, #e6edf3);
    }

    :host-context(.dark-theme) .preview-chip {
      background: rgba(96, 165, 250, 0.18);
      color: #93c5fd;
    }
  `]
})
export class AtomComposerComponent implements OnChanges, OnDestroy {
  @Input() atom = '';
  @Output() atomChange = new EventEmitter<string>();
  @Output() submitAction = new EventEmitter<string>();

  @Input() predicates: PredicateEntry[] = [];
  @Input() entities: KbEntityEntry[] = [];
  @Input() facts: KbFactEntry[] = [];
  @Input() factSheetId: number | null | undefined = undefined;
  @Input() allowVariables = false;
  @Input() showFactPicker = true;
  @Input() compact = false;
  @Input() rawPlaceholder = 'isEmployedBy(Alice, Acme)';

  mode: 'builder' | 'raw' = 'builder';
  predicate = '';
  args: string[] = ['', ''];
  rawText = '';
  factQuery = '';

  private remoteFacts: KbFactEntry[] | null = null;
  private remoteEntities: KbEntityEntry[] | null = null;
  private lastEmittedAtom = '';
  private destroy$ = new Subject<void>();
  private factSearch$ = new Subject<string>();
  private entitySearch$ = new Subject<string>();

  constructor(@Optional() private kbGrounding?: KbGroundingService) {
    this.factSearch$
      .pipe(
        debounceTime(180),
        distinctUntilChanged(),
        switchMap(q => {
          if (!this.kbGrounding || typeof this.kbGrounding.listFacts !== 'function' || this.factSheetId === undefined) return of(null);
          return this.kbGrounding.listFacts({
            factSheetId: this.factSheetId,
            query: q,
            predicate: this.predicate.trim() || undefined,
            limit: 20,
            offset: 0
          }).pipe(catchError(() => of(null)));
        }),
        takeUntil(this.destroy$)
      )
      .subscribe(resp => {
        this.remoteFacts = resp ? (resp.facts || []) : null;
      });

    this.entitySearch$
      .pipe(
        debounceTime(180),
        distinctUntilChanged(),
        switchMap(q => {
          if (!this.kbGrounding || typeof this.kbGrounding.listEntities !== 'function' || this.factSheetId === undefined) return of(null);
          return this.kbGrounding.listEntities({
            factSheetId: this.factSheetId,
            query: q,
            predicate: this.predicate.trim() || undefined,
            limit: 40,
            offset: 0
          }).pipe(catchError(() => of(null)));
        }),
        takeUntil(this.destroy$)
      )
      .subscribe(resp => {
        this.remoteEntities = resp ? (resp.entities || []) : null;
      });
  }

  ngOnChanges(changes: SimpleChanges): void {
    if (changes['factSheetId']) {
      this.remoteFacts = null;
      this.remoteEntities = null;
    }
    if (changes['atom']) {
      const incoming = (this.atom || '').trim();
      if (incoming !== this.lastEmittedAtom) {
        this.syncFromAtom(incoming);
      }
    }
  }

  ngOnDestroy(): void {
    this.destroy$.next();
    this.destroy$.complete();
  }

  setMode(next: 'builder' | 'raw'): void {
    if (this.mode === next) return;
    if (next === 'raw') {
      this.rawText = this.formattedAtom || this.rawText;
    } else {
      this.syncFromAtom(this.rawText);
    }
    this.mode = next;
  }

  clearAll(): void {
    this.predicate = '';
    this.args = ['', ''];
    this.rawText = '';
    this.factQuery = '';
    this.emitAtom('');
  }

  hasAnyArg(): boolean {
    return this.args.some(a => !!(a && a.trim()));
  }

  get formattedAtom(): string {
    const pred = this.predicate.trim();
    if (!pred) return '';
    const formatted = this.args
      .map(a => this.formatToken(a))
      .filter(Boolean);
    if (!formatted.length) {
      return this.allowVariables ? `${pred}(?x, ?y)` : '';
    }
    return `${pred}(${formatted.join(', ')})`;
  }

  get matchedFacts(): KbFactEntry[] {
    const pool = this.remoteFacts ?? this.facts ?? [];
    const q = this.factQuery.trim().toLowerCase();
    const predFilter = this.predicate.trim().toLowerCase();
    let list = pool;
    if (q) {
      list = list.filter(f =>
        f.atom.toLowerCase().includes(q)
        || f.predicate.toLowerCase().includes(q)
        || (f.displayArgs || []).some(a => a.toLowerCase().includes(q))
      );
    } else if (predFilter && !this.remoteFacts) {
      const matchingPred = list.filter(f => f.predicate.toLowerCase() === predFilter);
      if (matchingPred.length > 0) {
        list = matchingPred;
      }
    }
    return list.slice(0, 20);
  }

  formatFactDisplay(f: KbFactEntry): string {
    const args = f.displayArgs && f.displayArgs.length === f.args.length ? f.displayArgs : f.args;
    return `${f.predicate}(${args.join(', ')})`;
  }

  onFactQueryChange(q: string): void {
    this.factSearch$.next(q || '');
  }

  onExistingFactPicked(atom: string): void {
    this.factQuery = '';
    this.syncFromAtom(atom);
    this.emitAtom(this.formattedAtom || atom);
  }

  onPredicateChange(val: string): void {
    this.predicate = val;
    this.remoteEntities = null;
    this.remoteFacts = null;
    const exact = this.predicates.find(p => p.name === (val || '').trim());
    if (exact && exact.arity && exact.arity > 0) {
      this.resizeArgs(exact.arity);
    }
    this.emitFromBuilder();
  }

  onRelationSelected(predicateName: string): void {
    this.predicate = predicateName;
    this.remoteEntities = null;
    this.remoteFacts = null;
    const match = this.predicates.find(p => p.name === predicateName);
    if (match && match.arity && match.arity > 0) {
      this.resizeArgs(match.arity);
    }
    if (this.allowVariables && !this.hasAnyArg()) {
      const vars = ['?x', '?y', '?z', '?w', '?v'];
      this.args = this.args.map((_, idx) => vars[idx] || `?arg${idx + 1}`);
    }
    this.emitFromBuilder();
  }

  onArgFocus(idx: number): void {
    this.entitySearch$.next(this.args[idx] || '');
  }

  onArgChange(idx: number, val: string): void {
    this.args[idx] = val;
    if (!(val || '').trim().startsWith('?')) {
      this.entitySearch$.next(val || '');
    }
    this.emitFromBuilder();
  }

  onEntitySelected(idx: number, entityName: string): void {
    this.args[idx] = entityName;
    this.emitFromBuilder();
  }

  isVariable(val: string): boolean {
    return (val || '').trim().startsWith('?');
  }

  toggleVariable(idx: number): void {
    const cur = (this.args[idx] || '').trim();
    if (cur.startsWith('?')) {
      this.args[idx] = '';
    } else {
      const vars = ['?x', '?y', '?z', '?w', '?v'];
      this.args[idx] = vars[idx] || `?arg${idx + 1}`;
    }
    this.emitFromBuilder();
  }

  swapFirstTwoArgs(): void {
    if (this.args.length < 2) return;
    const tmp = this.args[0];
    this.args[0] = this.args[1];
    this.args[1] = tmp;
    this.emitFromBuilder();
  }

  addArg(): void {
    if (this.args.length >= 5) return;
    this.args = [...this.args, this.allowVariables ? `?arg${this.args.length + 1}` : ''];
    this.emitFromBuilder();
  }

  removeArg(idx: number): void {
    if (this.args.length <= 1) return;
    this.args = this.args.filter((_, i) => i !== idx);
    this.emitFromBuilder();
  }

  onRawChange(val: string): void {
    this.rawText = val;
    this.emitAtom(val);
  }

  onRawOptionSelected(val: string): void {
    this.rawText = val;
    this.syncFromAtom(val);
    this.emitAtom(val);
  }

  emitSubmit(): void {
    const current = this.mode === 'raw' ? this.rawText.trim() : this.formattedAtom;
    if (current) {
      this.submitAction.emit(current);
    }
  }

  argLabel(idx: number): string {
    if (idx === 0) return 'Subject (Arg 1)';
    if (idx === 1) return 'Object (Arg 2)';
    return `Arg ${idx + 1}`;
  }

  argPlaceholder(idx: number): string {
    if (this.allowVariables) {
      return idx === 0 ? 'Pick entity or ?x…' : (idx === 1 ? 'Pick entity or ?y…' : `Pick entity or ?arg${idx + 1}…`);
    }
    return idx === 0 ? 'Pick subject entity…' : (idx === 1 ? 'Pick object entity…' : `Pick arg ${idx + 1}…`);
  }

  filteredRelations(): PredicateEntry[] {
    const q = this.predicate.trim().toLowerCase();
    if (!q) return this.predicates.slice(0, 20);
    return this.predicates
      .filter(p => p.name.toLowerCase().includes(q) || (p.sampleAtom || '').toLowerCase().includes(q))
      .slice(0, 20);
  }

  filteredEntitiesFor(raw: string): KbEntityEntry[] {
    // Prefer predicate-scoped / server-searched entities, merged with full loaded entity list.
    const primary = this.remoteEntities || [];
    const fallback = this.entities || [];
    const merged: KbEntityEntry[] = [];
    const seen = new Set<string>();
    for (const e of [...primary, ...fallback]) {
      if (!seen.has(e.name)) {
        seen.add(e.name);
        merged.push(e);
      }
    }
    const q = (raw || '').trim().toLowerCase();
    if (!q || q.startsWith('?')) return merged.slice(0, 20);
    return merged
      .filter(e => e.name.toLowerCase().includes(q) || e.displayName.toLowerCase().includes(q))
      .slice(0, 20);
  }

  rawSuggestions(): { label: string; value: string; meta: string }[] {
    const text = (this.rawText || '').trim();
    const lower = text.toLowerCase();
    const out: { label: string; value: string; meta: string }[] = [];
    const seen = new Set<string>();

    for (const f of this.facts || []) {
      if (!lower || f.atom.toLowerCase().includes(lower)) {
        if (!seen.has(f.atom)) {
          seen.add(f.atom);
          out.push({ label: f.atom, value: f.atom, meta: `${(f.confidence * 100).toFixed(0)}% fact` });
        }
      }
      if (out.length >= 8) break;
    }

    for (const p of this.predicates || []) {
      const tpl = p.sampleAtom?.trim()
        || `${p.name}(${Array.from({ length: Math.max(1, p.arity || 2) }, (_, i) => this.allowVariables ? (i === 0 ? '?x' : i === 1 ? '?y' : `?arg${i + 1}`) : `arg${i + 1}`).join(', ')})`;
      if (!lower || p.name.toLowerCase().includes(lower) || tpl.toLowerCase().includes(lower)) {
        if (!seen.has(tpl)) {
          seen.add(tpl);
          out.push({ label: tpl, value: tpl, meta: `${p.count} facts` });
        }
      }
      if (out.length >= 16) break;
    }
    return out;
  }

  trackByPredicate = (_: number, p: PredicateEntry): string => p.name;
  trackByEntity = (_: number, e: KbEntityEntry): string => e.name;
  trackByFact = (_: number, f: KbFactEntry): string => `${f.inferred ? 'i' : 'o'}:${f.atom}`;
  trackByIndex = (idx: number): number => idx;

  private emitFromBuilder(): void {
    const next = this.formattedAtom;
    this.rawText = next;
    this.emitAtom(next);
  }

  private emitAtom(val: string): void {
    this.lastEmittedAtom = val;
    this.atomChange.emit(val);
  }

  private resizeArgs(arity: number): void {
    const target = Math.max(1, Math.min(arity, 5));
    const next = [...this.args];
    while (next.length < target) next.push('');
    if (next.length > target) next.length = target;
    this.args = next;
  }

  private formatToken(raw: string): string {
    const t = (raw || '').trim();
    if (!t) return '';
    if (t.startsWith('?') || (t.startsWith('"') && t.endsWith('"'))) return t;
    return /[\s,()]/.test(t) ? `"${t}"` : t;
  }

  private syncFromAtom(raw: string): void {
    this.rawText = raw;
    if (!raw) {
      this.predicate = '';
      this.args = ['', ''];
      return;
    }
    const lp = raw.indexOf('(');
    const rp = raw.lastIndexOf(')');
    if (lp <= 0) {
      this.predicate = raw;
      return;
    }
    this.predicate = raw.slice(0, lp).trim();
    const inner = rp > lp ? raw.slice(lp + 1, rp).trim() : raw.slice(lp + 1).trim();
    const parsed = this.splitArgs(inner);
    this.args = parsed.length > 0 ? parsed : ['', ''];
  }

  private splitArgs(inner: string): string[] {
    if (!inner) return [];
    const args: string[] = [];
    let current = '';
    let inQuotes = false;
    let quoteChar = '';
    let parenDepth = 0;
    for (let i = 0; i < inner.length; i++) {
      const ch = inner[i];
      if (inQuotes) {
        current += ch;
        if (ch === '\\' && i + 1 < inner.length) {
          current += inner[++i];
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
      } else if (ch === ')' && parenDepth > 0) {
        parenDepth--;
        current += ch;
      } else if (ch === ',' && parenDepth === 0) {
        args.push(this.stripQuotes(current));
        current = '';
      } else {
        current += ch;
      }
    }
    const last = this.stripQuotes(current);
    if (last || args.length > 0) {
      args.push(last);
    }
    return args;
  }

  private stripQuotes(s: string): string {
    const t = s.trim();
    if (t.length >= 2 && ((t.startsWith('"') && t.endsWith('"'))
        || (t.startsWith("'") && t.endsWith("'")))) {
      return t.slice(1, -1);
    }
    return t;
  }
}

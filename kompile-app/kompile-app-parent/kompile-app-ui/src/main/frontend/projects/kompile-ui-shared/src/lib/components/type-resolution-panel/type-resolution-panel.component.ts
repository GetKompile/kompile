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
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { MatChipsModule } from '@angular/material/chips';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatDialog, MatDialogModule } from '@angular/material/dialog';
import { MatTooltipModule } from '@angular/material/tooltip';
import {
  CompactionResult,
  EntityResolutionService,
  IdentifierCollision,
  IdentifierMaterializeResult,
  TypeHierarchyInfo,
  TypeHierarchyPreview
} from '../../services/entity-resolution.service';
import { EntityResolutionDialogComponent } from '../entity-resolution-dialog/entity-resolution-dialog.component';

interface TypeMappingRow {
  childType: string;
  parentType: string;
}

@Component({
  selector: 'app-type-resolution-panel',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatButtonModule,
    MatIconModule,
    MatFormFieldModule,
    MatInputModule,
    MatChipsModule,
    MatProgressSpinnerModule,
    MatDialogModule,
    MatTooltipModule
  ],
  template: `
    <div class="type-resolution-panel">
      <div class="panel-header">
        <div>
          <h3>Type Rules &amp; Duplicate Cleanup</h3>
          <p class="subtitle">
            Tell the graph which specific types belong under broader types (e.g. Subsidiary → Organization),
            check shared IDs across entities, and merge duplicate entities cleanly.
          </p>
        </div>
        <div class="header-actions">
          <button mat-raised-button color="primary" (click)="openCompactionDialog()">
            <mat-icon>merge_type</mat-icon>
            Review &amp; Merge Duplicates
          </button>
          <button mat-stroked-button (click)="refreshAll()" [disabled]="loading">
            <mat-icon>refresh</mat-icon>
            Refresh
          </button>
        </div>
      </div>

      <div *ngIf="error" class="error-banner" role="alert">
        <mat-icon>error_outline</mat-icon>
        <span>{{ error }}</span>
      </div>

      <div *ngIf="loading" class="loading-row">
        <mat-spinner diameter="20"></mat-spinner>
        <span>Loading type hierarchy and identifier status...</span>
      </div>

      <!-- ── Built-in Type Mappings ───────────────────────────────────────── -->
      <div class="card-section" *ngIf="hierarchyInfo">
        <div class="section-header">
          <h4>Built-In Type Hierarchy ({{ hierarchyRows.length }} mappings)</h4>
          <span class="pill">{{ hierarchyInfo.effectiveEligibleTypes.length }} merge-eligible types</span>
        </div>

        <table class="mapping-table" *ngIf="hierarchyRows.length > 0">
          <thead>
            <tr>
              <th>Specific Type</th>
              <th></th>
              <th>Broader Type</th>
            </tr>
          </thead>
          <tbody>
            <tr *ngFor="let row of hierarchyRows">
              <td class="mono">{{ row.childType }}</td>
              <td class="arrow">→</td>
              <td class="mono strong">{{ row.parentType }}</td>
            </tr>
          </tbody>
        </table>

        <div class="chip-group" *ngIf="hierarchyInfo.effectiveCompatiblePairs.length > 0">
          <span class="group-label">Types allowed to merge across labels:</span>
          <span class="type-chip" *ngFor="let pair of hierarchyInfo.effectiveCompatiblePairs">{{ pair }}</span>
        </div>
      </div>

      <!-- ── Add Custom Subtype / Compatibility Rules ─────────────────────── -->
      <div class="card-section">
        <div class="section-header">
          <h4>Add Custom Type Matching Rules</h4>
          <span class="muted">Define extra subtype or equivalent-type rules, then preview or run duplicate cleanup with them.</span>
        </div>

        <!-- Structured Subtype Builder -->
        <div class="rule-builder-row">
          <mat-form-field appearance="outline" class="field-grow">
            <mat-label>Specific type</mat-label>
            <input matInput [(ngModel)]="newChildType" placeholder="e.g. Contractor" (keyup.enter)="addCustomMapping()">
          </mat-form-field>
          <span class="arrow-label">is a kind of</span>
          <mat-form-field appearance="outline" class="field-grow">
            <mat-label>Broader type</mat-label>
            <input matInput [(ngModel)]="newParentType" placeholder="e.g. Person" (keyup.enter)="addCustomMapping()">
          </mat-form-field>
          <button mat-stroked-button color="primary" type="button" (click)="addCustomMapping()"
                  [disabled]="!newChildType.trim() || !newParentType.trim()">
            <mat-icon>add</mat-icon> Add Rule
          </button>
        </div>

        <div class="chip-group" *ngIf="customMappings.length > 0">
          <span class="group-label">Your subtype rules:</span>
          <span class="type-chip removable-chip" *ngFor="let m of customMappings; let i = index">
            {{ m.childType }} → {{ m.parentType }}
            <button type="button" class="chip-remove" (click)="removeCustomMapping(i)" aria-label="Remove rule">×</button>
          </span>
        </div>

        <!-- Structured Compatible Pair Builder -->
        <div class="rule-builder-row">
          <mat-form-field appearance="outline" class="field-grow">
            <mat-label>Type A</mat-label>
            <input matInput [(ngModel)]="newPairA" placeholder="e.g. Vendor" (keyup.enter)="addCustomPair()">
          </mat-form-field>
          <span class="arrow-label">can merge with</span>
          <mat-form-field appearance="outline" class="field-grow">
            <mat-label>Type B</mat-label>
            <input matInput [(ngModel)]="newPairB" placeholder="e.g. Organization" (keyup.enter)="addCustomPair()">
          </mat-form-field>
          <button mat-stroked-button color="primary" type="button" (click)="addCustomPair()"
                  [disabled]="!newPairA.trim() || !newPairB.trim()">
            <mat-icon>add</mat-icon> Add Pair
          </button>
        </div>

        <div class="chip-group" *ngIf="customPairs.length > 0">
          <span class="group-label">Your compatible pairs:</span>
          <span class="type-chip removable-chip" *ngFor="let p of customPairs; let i = index">
            {{ p }}
            <button type="button" class="chip-remove" (click)="removeCustomPair(i)" aria-label="Remove pair">×</button>
          </span>
        </div>

        <div class="action-bar">
          <button mat-stroked-button color="primary" (click)="runHierarchyPreview()" [disabled]="previewLoading || compacting">
            <mat-icon>preview</mat-icon>
            Preview Effective Type Rules
          </button>
          <button mat-raised-button color="primary" (click)="applyRulesAndCompact()" [disabled]="compacting || previewLoading"
                  matTooltip="Find and merge duplicate entities using these type-matching rules">
            <mat-icon>auto_fix_high</mat-icon>
            {{ compacting ? 'Merging duplicates…' : 'Apply Rules & Merge Duplicates' }}
          </button>
          <mat-spinner *ngIf="previewLoading || compacting" diameter="18"></mat-spinner>
        </div>

        <div class="preview-result" *ngIf="hierarchyPreview">
          <div class="preview-summary">
            Effective subtype rules: <strong>{{ previewRows.length }}</strong> ·
            Compatible pairs: <strong>{{ hierarchyPreview.effectiveCompatiblePairs.length }}</strong> ·
            Eligible types: <strong>{{ hierarchyPreview.effectiveEligibleTypes.length }}</strong>
          </div>
          <div class="chip-group" *ngIf="hierarchyPreview.effectiveCompatiblePairs.length > 0">
            <span class="type-chip preview-chip" *ngFor="let pair of hierarchyPreview.effectiveCompatiblePairs">{{ pair }}</span>
          </div>
        </div>

        <div class="info-banner" *ngIf="compactResult">
          Duplicate cleanup finished: merged <strong>{{ compactResult.entitiesMerged }}</strong> entities
          ({{ compactResult.originalEntityCount }} → {{ compactResult.finalEntityCount }})
          and redirected <strong>{{ compactResult.edgesRedirected }}</strong> links.
        </div>
      </div>

      <!-- ── Shared Identifiers & Collisions ──────────────────────────────── -->
      <div class="card-section">
        <div class="section-header">
          <h4>Shared Identifiers &amp; Conflicts</h4>
          <button mat-stroked-button (click)="materializeIdentifiers()" [disabled]="materializing">
            <mat-icon>fingerprint</mat-icon>
            {{ materializing ? 'Scanning…' : 'Scan Shared Identifiers' }}
          </button>
        </div>

        <div *ngIf="materializeResult" class="info-banner">
          Indexed <strong>{{ materializeResult.identifierNodes }}</strong> unique identifiers and
          <strong>{{ materializeResult.resolveEdges }}</strong> identifier links
          ({{ materializeResult.collisions.length }} conflicts detected).
        </div>

        <div *ngIf="collisions.length === 0 && !loading" class="empty-hint">
          No shared-identifier conflicts detected in this graph.
        </div>

        <table class="mapping-table" *ngIf="collisions.length > 0">
          <thead>
            <tr>
              <th>Identifier Kind</th>
              <th>Value</th>
              <th>Entities Sharing This ID</th>
            </tr>
          </thead>
          <tbody>
            <tr *ngFor="let col of collisions">
              <td><span class="type-chip">{{ col.kind }}</span></td>
              <td class="mono strong">{{ col.value }}</td>
              <td>{{ (col.entityTitles && col.entityTitles.length ? col.entityTitles : col.entityNodeIds).join(', ') }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  `,
  styles: [`
    .type-resolution-panel { padding: 12px 4px; display: flex; flex-direction: column; gap: 14px; }
    .panel-header { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; flex-wrap: wrap; }
    .panel-header h3 { margin: 0 0 4px; font-size: 16px; }
    .subtitle { margin: 0; font-size: 12px; color: var(--text-secondary, #6b7280); max-width: 680px; }
    .muted { font-size: 12px; color: var(--text-secondary, #6b7280); }
    .header-actions { display: flex; gap: 8px; flex-wrap: wrap; }
    .card-section {
      border: 1px solid var(--border-color, #e5e7eb);
      border-radius: 8px;
      padding: 12px 14px;
      background: var(--bg-card, #ffffff);
      display: flex;
      flex-direction: column;
      gap: 10px;
    }
    .section-header { display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; }
    .section-header h4 { margin: 0; font-size: 13px; font-weight: 600; }
    .pill { font-size: 11px; padding: 2px 8px; border-radius: 12px; background: rgba(102,126,234,0.12); color: #4338ca; font-weight: 500; }
    .mapping-table { width: 100%; border-collapse: collapse; font-size: 12px; }
    .mapping-table th, .mapping-table td { text-align: left; padding: 6px 8px; border-bottom: 1px solid var(--border-color, #e5e7eb); }
    .arrow { width: 24px; color: var(--text-secondary, #6b7280); text-align: center; }
    .arrow-label { font-size: 12px; font-weight: 500; color: var(--text-secondary, #6b7280); white-space: nowrap; }
    .mono { font-family: monospace; }
    .strong { font-weight: 600; }
    .chip-group { display: flex; flex-wrap: wrap; gap: 6px; align-items: center; }
    .group-label { font-size: 11px; font-weight: 600; color: var(--text-secondary, #6b7280); }
    .type-chip { font-size: 11px; padding: 2px 8px; border-radius: 12px; background: rgba(99,102,241,0.1); color: #4338ca; font-family: monospace; display: inline-flex; align-items: center; gap: 4px; }
    .preview-chip { background: rgba(16,185,129,0.12); color: #047857; }
    .chip-remove { border: none; background: transparent; color: inherit; cursor: pointer; font-weight: 700; padding: 0 2px; line-height: 1; }
    .rule-builder-row { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
    .field-grow { flex: 1 1 200px; }
    .action-bar { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
    .preview-result { padding: 8px 10px; border-radius: 6px; background: rgba(16,185,129,0.06); display: flex; flex-direction: column; gap: 6px; font-size: 12px; }
    .info-banner { padding: 8px 10px; border-radius: 6px; background: rgba(59,130,246,0.08); color: #1e40af; font-size: 12px; }
    .error-banner { display: flex; align-items: center; gap: 8px; padding: 8px 12px; border-radius: 6px; background: rgba(239,68,68,0.1); color: #b91c1c; font-size: 12px; }
    .loading-row { display: flex; align-items: center; gap: 8px; font-size: 12px; color: var(--text-secondary, #6b7280); }
    .empty-hint { font-size: 12px; color: var(--text-secondary, #6b7280); }
  `]
})
export class TypeResolutionPanelComponent implements OnInit, OnChanges {
  @Input() factSheetId: number | null = null;

  loading = false;
  previewLoading = false;
  compacting = false;
  materializing = false;
  error = '';

  hierarchyInfo: TypeHierarchyInfo | null = null;
  hierarchyRows: TypeMappingRow[] = [];
  hierarchyPreview: TypeHierarchyPreview | null = null;
  previewRows: TypeMappingRow[] = [];
  compactResult: CompactionResult | null = null;

  // Structured visual rule builder state
  newChildType = '';
  newParentType = '';
  customMappings: TypeMappingRow[] = [];

  newPairA = '';
  newPairB = '';
  customPairs: string[] = [];

  // Retained for backward compatibility with programmatic callers / tests
  customHierarchyInput = '';
  customPairsInput = '';

  collisions: IdentifierCollision[] = [];
  materializeResult: IdentifierMaterializeResult | null = null;

  constructor(
    private readonly entityResolutionService: EntityResolutionService,
    private readonly dialog: MatDialog
  ) {}

  ngOnInit(): void {
    this.refreshAll();
  }

  ngOnChanges(changes: SimpleChanges): void {
    if (changes['factSheetId'] && !changes['factSheetId'].firstChange) {
      this.loadCollisions();
    }
  }

  refreshAll(): void {
    this.loading = true;
    this.error = '';
    this.entityResolutionService.getTypeHierarchy().subscribe({
      next: info => {
        this.hierarchyInfo = info;
        this.hierarchyRows = this.toRows(info.defaultHierarchy || {});
        this.loading = false;
      },
      error: err => {
        this.error = typeof err === 'string' ? err : (err?.message || 'Failed to load type hierarchy.');
        this.loading = false;
      }
    });
    this.loadCollisions();
  }

  loadCollisions(): void {
    this.entityResolutionService.getIdentifierCollisions(this.factSheetId ?? undefined).subscribe({
      next: report => {
        this.collisions = report?.collisions ?? [];
      },
      error: () => {
        this.collisions = [];
      }
    });
  }

  addCustomMapping(): void {
    const childType = this.newChildType.trim();
    const parentType = this.newParentType.trim();
    if (!childType || !parentType) return;
    this.customMappings = [
      ...this.customMappings.filter(m => m.childType.toLowerCase() !== childType.toLowerCase()),
      { childType, parentType }
    ];
    this.newChildType = '';
    this.newParentType = '';
  }

  removeCustomMapping(index: number): void {
    this.customMappings = this.customMappings.filter((_, i) => i !== index);
  }

  addCustomPair(): void {
    const a = this.newPairA.trim();
    const b = this.newPairB.trim();
    if (!a || !b) return;
    const pair = `${a}:${b}`;
    if (!this.customPairs.includes(pair)) {
      this.customPairs = [...this.customPairs, pair];
    }
    this.newPairA = '';
    this.newPairB = '';
  }

  removeCustomPair(index: number): void {
    this.customPairs = this.customPairs.filter((_, i) => i !== index);
  }

  private collectCustomRules(): { typeHierarchy: Record<string, string>; customCompatibleTypePairs: string[] } {
    const typeHierarchy: Record<string, string> = { ...this.parseMappings(this.customHierarchyInput) };
    for (const m of this.customMappings) {
      typeHierarchy[m.childType] = m.parentType;
    }
    const pairSet = new Set<string>(
      (this.customPairsInput || '')
        .split(',')
        .map(s => s.trim())
        .filter(Boolean)
    );
    for (const p of this.customPairs) {
      pairSet.add(p);
    }
    return {
      typeHierarchy,
      customCompatibleTypePairs: Array.from(pairSet)
    };
  }

  runHierarchyPreview(): void {
    this.previewLoading = true;
    this.error = '';
    const { typeHierarchy, customCompatibleTypePairs } = this.collectCustomRules();

    this.entityResolutionService.previewTypeHierarchy({
      factSheetId: this.factSheetId ?? undefined,
      crossTypeMerging: true,
      typeHierarchy,
      customCompatibleTypePairs
    }).subscribe({
      next: preview => {
        this.hierarchyPreview = preview;
        this.previewRows = this.toRows(preview.effectiveHierarchy || {});
        this.previewLoading = false;
      },
      error: err => {
        this.error = typeof err === 'string' ? err : (err?.message || 'Type hierarchy preview failed.');
        this.previewLoading = false;
      }
    });
  }

  applyRulesAndCompact(): void {
    if (this.compacting) return;
    this.compacting = true;
    this.error = '';
    this.compactResult = null;
    const { typeHierarchy, customCompatibleTypePairs } = this.collectCustomRules();

    this.entityResolutionService.compactAdvanced({
      factSheetId: this.factSheetId ?? undefined,
      crossTypeMerging: true,
      entityTypeCorrection: true,
      typeHierarchy,
      customCompatibleTypePairs
    }).subscribe({
      next: res => {
        this.compactResult = res;
        this.compacting = false;
        this.loadCollisions();
      },
      error: err => {
        this.error = typeof err === 'string' ? err : (err?.message || 'Duplicate cleanup failed.');
        this.compacting = false;
      }
    });
  }

  materializeIdentifiers(): void {
    this.materializing = true;
    this.error = '';
    this.entityResolutionService.materializeIdentifiers(this.factSheetId ?? undefined).subscribe({
      next: res => {
        this.materializeResult = res;
        this.collisions = res?.collisions ?? this.collisions;
        this.materializing = false;
      },
      error: err => {
        this.error = typeof err === 'string' ? err : (err?.message || 'Identifier scan failed.');
        this.materializing = false;
      }
    });
  }

  openCompactionDialog(): void {
    const ref = this.dialog.open(EntityResolutionDialogComponent, {
      width: '780px',
      maxWidth: '95vw',
      data: {
        searchQuery: '',
        factSheetId: this.factSheetId ?? undefined
      }
    });
    ref.afterClosed().subscribe(result => {
      if (result?.merged) {
        this.refreshAll();
      }
    });
  }

  parseMappings(raw: string): Record<string, string> {
    const out: Record<string, string> = {};
    for (const line of (raw || '').split(/\r?\n/)) {
      const idx = line.indexOf('=');
      if (idx <= 0) continue;
      const child = line.slice(0, idx).trim();
      const parent = line.slice(idx + 1).trim();
      if (child && parent) {
        out[child] = parent;
      }
    }
    return out;
  }

  private toRows(map: Record<string, string>): TypeMappingRow[] {
    return Object.entries(map)
      .map(([childType, parentType]) => ({ childType, parentType }))
      .sort((a, b) => a.childType.localeCompare(b.childType));
  }
}

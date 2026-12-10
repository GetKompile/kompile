/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { Component, Input, OnChanges, OnInit, SimpleChanges } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { HttpClient } from '@angular/common/http';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatCardModule } from '@angular/material/card';
import { MatChipsModule } from '@angular/material/chips';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatTableModule } from '@angular/material/table';

import { BaseService } from '../../services/base.service';
import { Citation } from '../../models/api-models';
import { SourceCitationComponent } from '../../components/source-citation/source-citation.component';

export interface FactTierRow {
  atomKey: string;
  confidence: number;
  band: string;
  promotionStatus: string;
  corroborationCount: number;
  /** Epoch millis when this fact became valid (sourced from inferredAt). Null = unknown. */
  validFrom: number | null;
  /** Epoch millis when this fact ceased to be valid. Null = still valid / unbounded. */
  validTo: number | null;
  /** Basis type from _basisType in provenanceJson; null when not recorded. */
  basisType?: string | null;
  /** Crawl run/job identifier from _crawlRunId in provenanceJson; null when not recorded. */
  crawlRunId?: string | null;
  /** Source document identifier from _sourceDocumentId in provenanceJson; null when not recorded. */
  sourceDocumentId?: string | null;
  /** Human-readable label for atomKey (entity titles); falls back to atomKey. */
  displayLabel?: string | null;
}

interface TierChip {
  label: string;
  value: string | null;
  color: string;
}

interface BandSegment {
  band: string;
  count: number;
  pct: number;
  color: string;
}

const TIER_CHIPS: TierChip[] = [
  { label: 'All',         value: null,          color: '#9E9E9E' },
  { label: 'Established', value: 'ESTABLISHED',  color: '#4CAF50' },
  { label: 'High',        value: 'HIGH',         color: '#8BC34A' },
  { label: 'Probable',    value: 'PROBABLE',     color: '#FFC107' },
  { label: 'Speculative', value: 'SPECULATIVE',  color: '#FF9800' },
  { label: 'Suppressed',  value: 'SUPPRESSED',   color: '#F44336' },
];

/** Canonical band order for stacked bar (highest confidence first). */
const BAND_ORDER = ['ESTABLISHED', 'HIGH', 'PROBABLE', 'SPECULATIVE', 'SUPPRESSED'];

/** D2: If this fraction or more of total counted facts are SPECULATIVE, show the cold-start banner. */
export const SPECULATIVE_SATURATION_THRESHOLD = 0.8;

@Component({
  selector: 'app-facts-by-tier-panel',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatButtonModule,
    MatIconModule,
    MatProgressSpinnerModule,
    MatCardModule,
    MatChipsModule,
    MatTooltipModule,
    MatTableModule,
    SourceCitationComponent,
  ],
  template: `
    <mat-card class="facts-tier-card">
      <mat-card-header>
        <mat-card-title>Confidence Tiers</mat-card-title>
        <mat-card-subtitle *ngIf="factSheetId != null">How corroborated facts climb from Speculative to Established (Fact Sheet {{ factSheetId }})</mat-card-subtitle>
      </mat-card-header>

      <mat-card-content>

        <!-- Panel intro -->
        <p class="tier-intro">
          Every fact lives in a confidence band — <strong style="color:#FF9800">Speculative</strong> → <strong style="color:#FFC107">Probable</strong>
          → <strong style="color:#8BC34A">High</strong> → <strong style="color:#4CAF50">Established</strong>.
          Facts climb tiers as additional crawls or sources independently corroborate them, and fall back (or are suppressed) when contradicted.
        </p>

        <!-- D2: SPECULATIVE-saturation cold-start banner -->
        <div *ngIf="!loading && isSpeculativeSaturated" class="cold-start-banner">
          <mat-icon class="cold-start-icon">info</mat-icon>
          <span>
            All facts are <strong>SPECULATIVE</strong> — expected after one crawl.
            Confidence climbs as additional crawls corroborate facts toward ESTABLISHED.
          </span>
        </div>

        <!-- D8: Clickable Band-count stacked bar -->
        <div class="band-bar-wrapper" *ngIf="bandSegments.length > 0" aria-label="Band count overview">
          <div class="band-bar-track">
            <div
              *ngFor="let seg of bandSegments"
              class="band-bar-segment clickable-segment"
              [style.width.%]="seg.pct"
              [style.background]="seg.color"
              (click)="selectTier(selectedTier === seg.band ? null : seg.band)"
              [matTooltip]="seg.band + ': ' + seg.count + ' (' + (seg.pct | number:'1.1-1') + '%) — click to filter'">
            </div>
          </div>
          <div class="band-bar-legend">
            <span *ngFor="let seg of bandSegments" class="band-legend-item clickable-segment"
                  (click)="selectTier(selectedTier === seg.band ? null : seg.band)">
              <span class="legend-dot" [style.background]="seg.color"></span>
              <span class="legend-label">{{ seg.band | titlecase }}</span>
              <span class="legend-count">{{ seg.count }}</span>
            </span>
          </div>
        </div>

        <!-- Tier filter chips + live search -->
        <div class="tier-search-bar">
          <div class="tier-chips">
            <button
              *ngFor="let chip of tierChips"
              class="tier-chip"
              [class.active]="selectedTier === chip.value"
              [style.--chip-color]="chip.color"
              (click)="selectTier(chip.value)"
              matTooltip="{{ chip.value ?? 'All confidence tiers' }}">
              <span class="chip-dot" [style.background]="chip.color"></span>
              {{ chip.label }}
            </button>
          </div>
          <input type="text"
                 class="tier-search-input"
                 [(ngModel)]="factSearchQuery"
                 (ngModelChange)="applyTierClientFilters()"
                 placeholder="Filter facts or relations…" />
        </div>

        <!-- Auto-discovered relation/predicate filter chips -->
        <div class="predicate-chips-row" *ngIf="discoveredPredicates.length > 0">
          <span class="temporal-label">Relation:</span>
          <button type="button" class="range-chip" [class.active]="!selectedPredicate"
                  (click)="selectPredicate(null)">All</button>
          <button type="button" class="range-chip"
                  *ngFor="let p of discoveredPredicates.slice(0, 14)"
                  [class.active]="selectedPredicate === p.name"
                  (click)="selectPredicate(p.name)">
            {{ p.name }} ({{ p.count }})
          </button>
        </div>

        <!-- D7: Quick Time-Range Presets (automatic, zero manual date typing by default) -->
        <div class="temporal-filter">
          <span class="temporal-label">
            <mat-icon class="temporal-icon">schedule</mat-icon>
            Time window:
          </span>
          <div class="range-chips">
            <button type="button" class="range-chip" [class.active]="timeRangePreset === 'ANY'"
                    (click)="selectTimeRangePreset('ANY')">Any time</button>
            <button type="button" class="range-chip" [class.active]="timeRangePreset === '24H'"
                    (click)="selectTimeRangePreset('24H')">Last 24h</button>
            <button type="button" class="range-chip" [class.active]="timeRangePreset === '7D'"
                    (click)="selectTimeRangePreset('7D')">Last 7 days</button>
            <button type="button" class="range-chip" [class.active]="timeRangePreset === '30D'"
                    (click)="selectTimeRangePreset('30D')">Last 30 days</button>
            <button type="button" class="range-chip" [class.active]="timeRangePreset === '90D'"
                    (click)="selectTimeRangePreset('90D')">Last 90 days</button>
            <button type="button" class="range-chip" [class.active]="timeRangePreset === 'CUSTOM'"
                    (click)="selectTimeRangePreset('CUSTOM')">Custom dates</button>
          </div>
          <div class="temporal-inputs" *ngIf="timeRangePreset === 'CUSTOM' || validFromDate || validToDate">
            <label class="date-label">From
              <input
                type="date"
                class="date-input"
                [(ngModel)]="validFromDate"
                (change)="timeRangePreset = 'CUSTOM'; onTemporalChange()"
                aria-label="Valid from date" />
            </label>
            <label class="date-label">To
              <input
                type="date"
                class="date-input"
                [(ngModel)]="validToDate"
                (change)="timeRangePreset = 'CUSTOM'; onTemporalChange()"
                aria-label="Valid to date" />
            </label>
            <label class="exclude-label">
              <input
                type="checkbox"
                [(ngModel)]="excludeUndated"
                (change)="onTemporalChange()" />
              Exclude undated
            </label>
            <button
              *ngIf="validFromDate || validToDate || excludeUndated"
              class="clear-dates-btn"
              (click)="clearTemporalFilter()"
              matTooltip="Reset to Any time">
              <mat-icon>clear</mat-icon>
            </button>
          </div>
        </div>

        <!-- Loading -->
        <div *ngIf="loading" class="spinner-row">
          <mat-spinner diameter="32"></mat-spinner>
        </div>

        <!-- Error -->
        <div *ngIf="!loading && error" class="error-msg">
          <mat-icon>error_outline</mat-icon>
          <span>{{ error }}</span>
        </div>

        <!-- Empty -->
        <div *ngIf="!loading && !error && filteredRows.length === 0 && factSheetId != null" class="empty-msg">
          <mat-icon>info_outline</mat-icon>
          <span>No facts match the current filter{{ selectedTier ? ' in tier ' + selectedTier : '' }}.</span>
        </div>

        <!-- No fact sheet selected -->
        <div *ngIf="!loading && !error && factSheetId == null" class="empty-msg">
          <mat-icon>info_outline</mat-icon>
          <span>Select a fact sheet to browse facts by confidence tier.</span>
        </div>

        <!-- Results table -->
        <table mat-table [dataSource]="filteredRows" *ngIf="!loading && !error && filteredRows.length > 0" class="facts-table">
          <ng-container matColumnDef="atomKey">
            <th mat-header-cell *matHeaderCellDef>Fact</th>
            <td mat-cell *matCellDef="let row" class="atom-key-cell" [matTooltip]="row.atomKey">{{ row.displayLabel || row.atomKey }}</td>
          </ng-container>

          <ng-container matColumnDef="band">
            <th mat-header-cell *matHeaderCellDef>Confidence Tier</th>
            <td mat-cell *matCellDef="let row">
              <span class="band-badge" [style.background]="bandColor(row.band)">{{ row.band | titlecase }}</span>
            </td>
          </ng-container>

          <ng-container matColumnDef="confidence">
            <th mat-header-cell *matHeaderCellDef>Confidence</th>
            <td mat-cell *matCellDef="let row">
              {{ (row.confidence * 100) | number:'1.0-0' }}%
              <app-source-citation [compact]="true"
                                   [citation]="toCitation(row)">
              </app-source-citation>
            </td>
          </ng-container>

          <ng-container matColumnDef="promotionStatus">
            <th mat-header-cell *matHeaderCellDef>Status</th>
            <td mat-cell *matCellDef="let row">{{ row.promotionStatus | titlecase }}</td>
          </ng-container>

          <ng-container matColumnDef="corroborationCount">
            <th mat-header-cell *matHeaderCellDef>Corroborations</th>
            <td mat-cell *matCellDef="let row">{{ row.corroborationCount }}</td>
          </ng-container>

          <ng-container matColumnDef="validFrom">
            <th mat-header-cell *matHeaderCellDef>Valid From</th>
            <td mat-cell *matCellDef="let row" class="date-cell">
              {{ row.validFrom != null ? (row.validFrom | date:'yyyy-MM-dd') : '—' }}
            </td>
          </ng-container>

          <ng-container matColumnDef="validTo">
            <th mat-header-cell *matHeaderCellDef>Valid To</th>
            <td mat-cell *matCellDef="let row" class="date-cell">
              {{ row.validTo != null ? (row.validTo | date:'yyyy-MM-dd') : '∞' }}
            </td>
          </ng-container>

          <tr mat-header-row *matHeaderRowDef="displayedColumns"></tr>
          <tr mat-row *matRowDef="let row; columns: displayedColumns;"></tr>
        </table>

        <div *ngIf="!loading && !error && rows.length >= 500" class="cap-notice">
          Results capped at 500. Refine by tier or date range to see more.
        </div>
      </mat-card-content>
    </mat-card>
  `,
  styleUrls: ['./facts-by-tier-panel.component.css'],
})
export class FactsByTierPanelComponent extends BaseService implements OnInit, OnChanges {
  @Input() factSheetId: number | null = null;

  tierChips: TierChip[] = TIER_CHIPS;
  selectedTier: string | null = null;
  rows: FactTierRow[] = [];
  filteredRows: FactTierRow[] = [];
  factSearchQuery = '';
  selectedPredicate: string | null = null;
  discoveredPredicates: { name: string; count: number }[] = [];
  timeRangePreset: 'ANY' | '24H' | '7D' | '30D' | '90D' | 'CUSTOM' = 'ANY';
  loading = false;
  error: string | null = null;

  /** D8: Stacked bar segments, derived from the band-summary response. */
  bandSegments: BandSegment[] = [];

  /** D2: Raw band → count map, kept alongside bandSegments to power the saturation check. */
  bandSummaryRaw: Record<string, number> = {};

  /** D7: Temporal filter state — ISO date strings (yyyy-MM-dd) for native date inputs. */
  validFromDate: string = '';
  validToDate: string = '';
  excludeUndated: boolean = false;

  displayedColumns = [
    'atomKey', 'band', 'confidence', 'promotionStatus', 'corroborationCount',
    'validFrom', 'validTo',
  ];

  private readonly BAND_COLORS: Record<string, string> = {
    ESTABLISHED: '#4CAF50',
    HIGH:        '#8BC34A',
    PROBABLE:    '#FFC107',
    SPECULATIVE: '#FF9800',
    SUPPRESSED:  '#F44336',
  };

  constructor(private http: HttpClient) {
    super();
  }

  ngOnInit(): void {
    if (this.factSheetId != null) {
      this.loadBandSummary();
      this.loadFacts();
    }
  }

  ngOnChanges(changes: SimpleChanges): void {
    if (changes['factSheetId'] && !changes['factSheetId'].firstChange) {
      this.rows = [];
      this.bandSegments = [];
      this.bandSummaryRaw = {};
      this.error = null;
      if (this.factSheetId != null) {
        this.loadBandSummary();
        this.loadFacts();
      }
    }
  }

  selectTier(tier: string | null): void {
    this.selectedTier = tier;
    if (this.factSheetId != null) {
      this.loadFacts();
    }
  }

  onTemporalChange(): void {
    if (this.factSheetId != null) {
      this.loadFacts();
    }
  }

  clearTemporalFilter(): void {
    this.timeRangePreset = 'ANY';
    this.validFromDate = '';
    this.validToDate = '';
    this.excludeUndated = false;
    if (this.factSheetId != null) {
      this.loadFacts();
    }
  }

  selectTimeRangePreset(preset: 'ANY' | '24H' | '7D' | '30D' | '90D' | 'CUSTOM'): void {
    this.timeRangePreset = preset;
    if (preset === 'CUSTOM') return;
    if (preset === 'ANY') {
      this.validFromDate = '';
      this.validToDate = '';
      this.excludeUndated = false;
    } else {
      const days = preset === '24H' ? 1 : preset === '7D' ? 7 : preset === '30D' ? 30 : 90;
      const now = new Date();
      const from = new Date(now.getTime() - days * 86_400_000);
      this.validFromDate = from.toISOString().slice(0, 10);
      this.validToDate = now.toISOString().slice(0, 10);
    }
    this.onTemporalChange();
  }

  selectPredicate(name: string | null): void {
    this.selectedPredicate = this.selectedPredicate === name ? null : name;
    this.applyTierClientFilters();
  }

  applyTierClientFilters(): void {
    const q = this.factSearchQuery.trim().toLowerCase();
    this.filteredRows = this.rows.filter(r => {
      if (this.selectedPredicate) {
        const key = (r.atomKey || '').replace(/^derived_/, '');
        if (!key.startsWith(this.selectedPredicate + '(')) return false;
      }
      if (q) {
        const hay = `${r.displayLabel || ''} ${r.atomKey || ''} ${r.promotionStatus || ''}`.toLowerCase();
        if (!hay.includes(q)) return false;
      }
      return true;
    });
  }

  private rebuildDiscoveredPredicates(): void {
    const counts = new Map<string, number>();
    for (const r of this.rows) {
      const idx = (r.atomKey || '').indexOf('(');
      const pred = idx > 0 ? r.atomKey.slice(0, idx).replace(/^derived_/, '').trim() : '';
      if (pred) counts.set(pred, (counts.get(pred) || 0) + 1);
    }
    this.discoveredPredicates = Array.from(counts.entries())
      .map(([name, count]) => ({ name, count }))
      .sort((a, b) => b.count - a.count || a.name.localeCompare(b.name));
  }

  // ── D8: Band-count stacked bar ──────────────────────────────────────────────

  /**
   * Load the band summary from the existing /band-summary endpoint
   * (GET /api/kb-grounding/{factSheetId}/band-summary → Map<String,Long>)
   * and build the stacked-bar segments.
   */
  loadBandSummary(): void {
    if (this.factSheetId == null) return;
    const url = `${this.backendUrl}/kb-grounding/${this.factSheetId}/band-summary`;
    this.http.get<Record<string, number>>(url).subscribe({
      next: (summary) => {
        this.bandSummaryRaw = summary || {};
        this.bandSegments = this.buildBandSegments(summary);
      },
      error: () => {
        // Non-fatal: stacked bar just stays hidden
        this.bandSummaryRaw = {};
        this.bandSegments = [];
      },
    });
  }

  /**
   * Build sorted, percentage-annotated segments from a band → count map.
   * Bands with 0 count are omitted. Order follows BAND_ORDER.
   */
  buildBandSegments(summary: Record<string, number>): BandSegment[] {
    const total = Object.values(summary).reduce((sum, n) => sum + (n || 0), 0);
    if (total === 0) return [];
    return BAND_ORDER
      .filter(band => (summary[band] ?? 0) > 0)
      .map(band => ({
        band,
        count: summary[band] ?? 0,
        pct: ((summary[band] ?? 0) / total) * 100,
        color: this.BAND_COLORS[band] ?? '#9E9E9E',
      }));
  }

  // ── D7: Temporal helpers ────────────────────────────────────────────────────

  /** Convert 'yyyy-MM-dd' string to epoch millis at midnight UTC, or null if empty. */
  private dateStringToEpoch(dateStr: string): number | null {
    if (!dateStr) return null;
    const d = new Date(dateStr + 'T00:00:00Z');
    return isNaN(d.getTime()) ? null : d.getTime();
  }

  // ── Data loading ────────────────────────────────────────────────────────────

  loadFacts(): void {
    if (this.factSheetId == null) {
      return;
    }
    this.loading = true;
    this.error = null;

    const params: string[] = [];
    if (this.selectedTier) {
      params.push(`tier=${encodeURIComponent(this.selectedTier)}`);
    }
    const fromMs = this.dateStringToEpoch(this.validFromDate);
    const toMs   = this.dateStringToEpoch(this.validToDate);
    if (fromMs != null) {
      params.push(`validFrom=${fromMs}`);
    }
    if (toMs != null) {
      // End-of-day: add 86399999ms so "To: 2025-01-01" includes the whole day
      params.push(`validTo=${toMs + 86399999}`);
    }
    if (this.excludeUndated) {
      params.push('excludeUndated=true');
    }

    const qs  = params.length > 0 ? '?' + params.join('&') : '';
    const url = `${this.backendUrl}/kb-grounding/${this.factSheetId}/facts${qs}`;

    this.http.get<FactTierRow[]>(url).subscribe({
      next: (data) => {
        this.rows = [...data].sort((a, b) => b.confidence - a.confidence);
        this.rebuildDiscoveredPredicates();
        this.applyTierClientFilters();
        this.loading = false;
      },
      error: (err) => {
        const msg = err?.error?.error || err?.message || 'Failed to load facts';
        this.error = msg;
        this.loading = false;
      },
    });
  }

  bandColor(band: string): string {
    return this.BAND_COLORS[band] ?? '#9E9E9E';
  }

  /** Map a FactTierRow to the Citation shape expected by <app-source-citation>. */
  toCitation(row: FactTierRow): Citation {
    return {
      sourceId:   row.sourceDocumentId ?? undefined,
      crawlRunId: row.crawlRunId ?? undefined,
      basisType:  row.basisType ?? undefined,
      confidence: row.confidence,
    };
  }

  /**
   * D2: True when ≥ SPECULATIVE_SATURATION_THRESHOLD of total facts are in the SPECULATIVE band.
   * Uses bandSummaryRaw (loaded independently) for accuracy; falls back to scanning rows.
   */
  get isSpeculativeSaturated(): boolean {
    const total = Object.values(this.bandSummaryRaw).reduce((s, n) => s + (n || 0), 0);
    if (total > 0) {
      const specCount = this.bandSummaryRaw['SPECULATIVE'] || 0;
      return specCount / total >= SPECULATIVE_SATURATION_THRESHOLD;
    }
    if (this.rows.length === 0) return false;
    const specRows = this.rows.filter(r => r.band === 'SPECULATIVE').length;
    return specRows / this.rows.length >= SPECULATIVE_SATURATION_THRESHOLD;
  }
}

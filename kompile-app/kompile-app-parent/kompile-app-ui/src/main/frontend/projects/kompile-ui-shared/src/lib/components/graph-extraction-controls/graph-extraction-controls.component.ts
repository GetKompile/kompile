/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Component, OnInit } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { MatSelectModule } from '@angular/material/select';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';
import { MatChipsModule } from '@angular/material/chips';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import {
  GraphExtractionConfig,
  GraphExtractionService,
  GraphExtractionStatus,
  ModelInfo,
  ModelProvider,
  SchemaMode
} from '../../services/graph-extraction.service';
import { ExtractionFallbackConfigComponent } from '../extraction-fallback-config/extraction-fallback-config.component';

@Component({
  selector: 'app-graph-extraction-controls',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatButtonModule,
    MatIconModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule,
    MatSlideToggleModule,
    MatChipsModule,
    MatProgressSpinnerModule,
    MatSnackBarModule,
    ExtractionFallbackConfigComponent
  ],
  template: `
    <div class="extraction-controls">
      <div class="panel-header">
        <div>
          <h3>Entity &amp; Graph Extraction Controls</h3>
          <p class="subtitle">
            Configure schema enforcement, domain schema presets, target entity/relationship types,
            extraction model settings, deduplication, and provider fallback directly from Contextual Intelligence.
          </p>
        </div>
        <div class="header-actions">
          <button mat-raised-button color="primary" (click)="saveConfig()" [disabled]="loading || saving">
            <mat-icon>save</mat-icon>
            Save Settings
          </button>
          <button mat-stroked-button (click)="resetDefaults()" [disabled]="loading || saving">
            <mat-icon>restart_alt</mat-icon>
            Reset Defaults
          </button>
        </div>
      </div>

      <div *ngIf="error" class="error-banner" role="alert">
        <mat-icon>error_outline</mat-icon>
        <span>{{ error }}</span>
      </div>

      <div *ngIf="loading" class="loading-row">
        <mat-spinner diameter="20"></mat-spinner>
        <span>Loading graph extraction configuration...</span>
      </div>

      <ng-container *ngIf="!loading">
        <!-- Status bar -->
        <div class="status-strip" *ngIf="status">
          <span class="status-pill ok">Extraction: {{ status.enabled ? 'Active' : 'Disabled' }}</span>
          <span class="status-pill">Schema Mode: {{ status.schemaEnforcement || config.schemaEnforcement || 'GUIDED' }}</span>
          <span class="status-pill">Batch Size: {{ status.batchSize || config.batchSize || 10 }}</span>
          <span class="status-pill" *ngIf="activePresetId">Preset: {{ activePresetId }}</span>
        </div>

        <!-- Schema Presets & Enforcement -->
        <div class="card-section">
          <h4>Schema Mode &amp; Domain Presets</h4>
          <div class="grid-row">
            <mat-form-field appearance="outline" class="field-med">
              <mat-label>Schema Enforcement Mode</mat-label>
              <mat-select [(ngModel)]="config.schemaEnforcement">
                <mat-option *ngFor="let m of schemaModes" [value]="m.value">
                  {{ m.label }} — {{ m.description }}
                </mat-option>
              </mat-select>
            </mat-form-field>

            <mat-form-field appearance="outline" class="field-med" *ngIf="schemaPresets.length > 0">
              <mat-label>Apply Schema Preset</mat-label>
              <mat-select [(ngModel)]="selectedPresetId">
                <mat-option *ngFor="let p of schemaPresets" [value]="p.id || p.presetId">
                  {{ p.name || p.id || p.presetId }}
                </mat-option>
              </mat-select>
            </mat-form-field>
            <button mat-stroked-button color="primary"
                    *ngIf="schemaPresets.length > 0"
                    [disabled]="!selectedPresetId || applyingPreset"
                    (click)="applySelectedPreset()">
              <mat-icon>auto_fix_high</mat-icon>
              Apply Preset
            </button>
          </div>

          <div class="grid-row">
            <mat-form-field appearance="outline" class="field-grow">
              <mat-label>Focus Entity Types (comma-separated)</mat-label>
              <input matInput [(ngModel)]="entityTypesText" placeholder="Person, Organization, Concept, Event">
            </mat-form-field>
            <mat-form-field appearance="outline" class="field-grow">
              <mat-label>Focus Relationship Types (comma-separated)</mat-label>
              <input matInput [(ngModel)]="relationshipTypesText" placeholder="WORKS_FOR, PART_OF, CAUSES">
            </mat-form-field>
          </div>

          <div class="suggestions" *ngIf="suggestedEntityTypes.length > 0">
            <span class="suggest-label">Suggested entity types:</span>
            <button type="button" class="suggest-chip"
                    *ngFor="let t of suggestedEntityTypes.slice(0, 12)"
                    (click)="addSuggestedEntityType(t)">+ {{ t }}</button>
          </div>
        </div>

        <!-- Model, Limits & Deduplication -->
        <div class="card-section">
          <h4>Extraction Model, Budget &amp; Deduplication</h4>
          <div class="grid-row">
            <mat-form-field appearance="outline" class="field-med">
              <mat-label>Model Provider</mat-label>
              <mat-select [(ngModel)]="config.extractionModelProvider" (selectionChange)="onProviderChanged()">
                <mat-option value="default">Default LLM</mat-option>
                <mat-option *ngFor="let p of modelProviders" [value]="p.id">
                  {{ p.name }} {{ p.available ? '' : '(unavailable)' }}
                </mat-option>
              </mat-select>
            </mat-form-field>

            <mat-form-field appearance="outline" class="field-med" *ngIf="availableModelsForProvider.length > 0">
              <mat-label>Extraction Model</mat-label>
              <mat-select [(ngModel)]="config.extractionModelName">
                <mat-option *ngFor="let m of availableModelsForProvider" [value]="m.id">{{ m.name || m.id }}</mat-option>
              </mat-select>
            </mat-form-field>

            <mat-form-field appearance="outline" class="field-med" *ngIf="availableModelsForProvider.length === 0">
              <mat-label>Extraction Model ID</mat-label>
              <input matInput [(ngModel)]="config.extractionModelName" placeholder="Leave blank for provider default">
            </mat-form-field>

            <mat-form-field appearance="outline" class="field-small">
              <mat-label>Batch Size</mat-label>
              <input matInput type="number" min="1" max="100" [(ngModel)]="config.batchSize">
            </mat-form-field>
            <mat-form-field appearance="outline" class="field-small">
              <mat-label>Temperature</mat-label>
              <input matInput type="number" min="0" max="2" step="0.05" [(ngModel)]="config.extractionTemperature">
            </mat-form-field>
            <mat-form-field appearance="outline" class="field-small">
              <mat-label>Max Entities</mat-label>
              <input matInput type="number" min="1" max="200" [(ngModel)]="config.maxEntitiesPerChunk">
            </mat-form-field>
            <mat-form-field appearance="outline" class="field-small">
              <mat-label>Max Relations</mat-label>
              <input matInput type="number" min="1" max="300" [(ngModel)]="config.maxRelationshipsPerChunk">
            </mat-form-field>
          </div>

          <div class="dedup-row">
            <mat-slide-toggle [(ngModel)]="config.deduplicationEnabled" color="primary">
              Enable entity deduplication during extraction
            </mat-slide-toggle>
            <mat-form-field appearance="outline" class="field-small" *ngIf="config.deduplicationEnabled">
              <mat-label>Similarity</mat-label>
              <input matInput type="number" min="0.5" max="1" step="0.01" [(ngModel)]="config.similarityThreshold">
            </mat-form-field>
          </div>
        </div>

        <!-- Provider Fallback Chain -->
        <app-extraction-fallback-config></app-extraction-fallback-config>
      </ng-container>
    </div>
  `,
  styles: [`
    .extraction-controls { padding: 12px 4px; display: flex; flex-direction: column; gap: 14px; }
    .panel-header { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; flex-wrap: wrap; }
    .panel-header h3 { margin: 0 0 4px; font-size: 16px; }
    .subtitle { margin: 0; font-size: 12px; color: var(--text-secondary, #6b7280); max-width: 720px; }
    .header-actions { display: flex; gap: 8px; flex-wrap: wrap; }
    .status-strip { display: flex; gap: 8px; flex-wrap: wrap; }
    .status-pill { font-size: 11px; padding: 3px 10px; border-radius: 12px; background: rgba(99,102,241,0.1); color: #4338ca; font-weight: 500; }
    .status-pill.ok { background: rgba(16,185,129,0.12); color: #047857; }
    .card-section {
      border: 1px solid var(--border-color, #e5e7eb);
      border-radius: 8px;
      padding: 12px 14px;
      background: var(--bg-card, #ffffff);
      display: flex;
      flex-direction: column;
      gap: 10px;
    }
    .card-section h4 { margin: 0; font-size: 13px; font-weight: 600; }
    .grid-row { display: flex; flex-wrap: wrap; gap: 10px; align-items: center; }
    .field-grow { flex: 1 1 280px; }
    .field-med { flex: 1 1 210px; }
    .field-small { flex: 0 0 115px; }
    .dedup-row { display: flex; align-items: center; gap: 16px; flex-wrap: wrap; }
    .suggestions { display: flex; flex-wrap: wrap; gap: 6px; align-items: center; }
    .suggest-label { font-size: 11px; color: var(--text-secondary, #6b7280); font-weight: 600; }
    .suggest-chip {
      border: 1px solid rgba(102,126,234,0.3);
      background: rgba(102,126,234,0.06);
      color: #4338ca;
      border-radius: 12px;
      padding: 2px 8px;
      font-size: 11px;
      cursor: pointer;
    }
    .suggest-chip:hover { background: rgba(102,126,234,0.15); }
    .error-banner { display: flex; align-items: center; gap: 8px; padding: 8px 12px; border-radius: 6px; background: rgba(239,68,68,0.1); color: #b91c1c; font-size: 12px; }
    .loading-row { display: flex; align-items: center; gap: 8px; font-size: 12px; color: var(--text-secondary, #6b7280); }
  `]
})
export class GraphExtractionControlsComponent implements OnInit {
  loading = false;
  saving = false;
  applyingPreset = false;
  error = '';

  config: GraphExtractionConfig = {};
  status: GraphExtractionStatus | null = null;
  schemaModes: SchemaMode[] = [];
  schemaPresets: any[] = [];
  suggestedEntityTypes: string[] = [];
  suggestedRelationshipTypes: string[] = [];
  modelProviders: ModelProvider[] = [];
  availableModelsForProvider: ModelInfo[] = [];

  selectedPresetId = '';
  activePresetId = '';
  entityTypesText = '';
  relationshipTypesText = '';

  constructor(
    private readonly extractionService: GraphExtractionService,
    private readonly snackBar: MatSnackBar
  ) {}

  ngOnInit(): void {
    this.loadAll();
  }

  loadAll(): void {
    this.loading = true;
    this.error = '';
    this.extractionService.getConfig().subscribe({
      next: cfg => {
        this.applyLoadedConfig(cfg || {});
        this.loading = false;
      },
      error: err => {
        this.error = err?.message || 'Failed to load graph extraction config.';
        this.loading = false;
      }
    });
    this.extractionService.getStatus().subscribe({ next: s => (this.status = s), error: () => {} });
    this.extractionService.getSchemaModes().subscribe({ next: modes => (this.schemaModes = modes || []), error: () => {} });
    this.extractionService.getSchemaPresets().subscribe({ next: presets => (this.schemaPresets = presets || []), error: () => {} });
    this.extractionService.getSuggestedEntityTypes().subscribe({ next: t => (this.suggestedEntityTypes = t || []), error: () => {} });
    this.extractionService.getSuggestedRelationshipTypes().subscribe({ next: t => (this.suggestedRelationshipTypes = t || []), error: () => {} });
    this.extractionService.getModelProviders().subscribe({
      next: providers => {
        this.modelProviders = providers || [];
        this.syncModelsForSelectedProvider();
      },
      error: () => {}
    });
  }

  onProviderChanged(): void {
    this.syncModelsForSelectedProvider();
  }

  addSuggestedEntityType(type: string): void {
    const current = this.parseCsv(this.entityTypesText);
    if (!current.includes(type)) {
      current.push(type);
      this.entityTypesText = current.join(', ');
    }
  }

  applySelectedPreset(): void {
    if (!this.selectedPresetId) return;
    this.applyingPreset = true;
    this.error = '';
    this.extractionService.applySchemaPreset(this.selectedPresetId).subscribe({
      next: res => {
        if (res?.config) {
          this.applyLoadedConfig(res.config);
        }
        this.activePresetId = res?.presetId || this.selectedPresetId;
        this.applyingPreset = false;
        this.snackBar.open(`Applied schema preset "${this.activePresetId}"`, 'OK', { duration: 2500 });
      },
      error: err => {
        this.error = err?.message || 'Failed to apply schema preset.';
        this.applyingPreset = false;
      }
    });
  }

  saveConfig(): void {
    this.saving = true;
    this.error = '';
    const payload: GraphExtractionConfig = {
      ...this.config,
      entityTypes: this.parseCsv(this.entityTypesText),
      relationshipTypes: this.parseCsv(this.relationshipTypesText)
    };
    this.extractionService.updateConfig(payload).subscribe({
      next: updated => {
        this.applyLoadedConfig(updated);
        this.saving = false;
        this.snackBar.open('Graph extraction settings saved', 'OK', { duration: 2000 });
      },
      error: err => {
        this.error = err?.message || 'Failed to save extraction settings.';
        this.saving = false;
      }
    });
  }

  resetDefaults(): void {
    this.saving = true;
    this.error = '';
    this.extractionService.resetConfig().subscribe({
      next: defaults => {
        this.applyLoadedConfig(defaults);
        this.saving = false;
        this.snackBar.open('Graph extraction settings reset to defaults', 'OK', { duration: 2000 });
      },
      error: err => {
        this.error = err?.message || 'Failed to reset extraction settings.';
        this.saving = false;
      }
    });
  }

  private applyLoadedConfig(cfg: GraphExtractionConfig): void {
    this.config = { ...cfg };
    this.entityTypesText = (cfg.entityTypes || []).join(', ');
    this.relationshipTypesText = (cfg.relationshipTypes || []).join(', ');
    this.activePresetId = (cfg as any).activeSchemaPresetId || '';
    this.syncModelsForSelectedProvider();
  }

  private syncModelsForSelectedProvider(): void {
    const provider = this.modelProviders.find(p => p.id === this.config.extractionModelProvider);
    this.availableModelsForProvider = provider?.models || [];
  }

  private parseCsv(raw: string): string[] {
    return (raw || '')
      .split(',')
      .map(s => s.trim())
      .filter(Boolean);
  }
}

/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
import { CommonModule } from '@angular/common';
import { Component, Inject, Optional } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MAT_DIALOG_DATA, MatDialogModule, MatDialogRef } from '@angular/material/dialog';
import { MatIconModule } from '@angular/material/icon';
import { LocalModelsPanelComponent } from '../local-models-panel/local-models-panel.component';

export interface ProductLocalModelsDialogData {
  productTitle?: string;
  activeLocalModel?: string | null;
  activeWebGpuModel?: string | null;
}

export interface ProductLocalModelsDialogResult {
  action: 'use-local' | 'use-webgpu' | 'use-cloud' | 'closed';
  modelId?: string;
}

/**
 * Hosts Kompile's mature standalone LocalModelsPanelComponent (HuggingFace GGUF search &
 * download, local serving start/stop, Browser WebGPU + WASM execution with OPFS weight
 * caching, KV cache & context tuning, LoRA adapters, GPU diagnostics, and peer models)
 * directly inside Product Chat (e.g. Elthoria web).
 */
@Component({
  selector: 'app-product-local-models-dialog',
  standalone: true,
  imports: [CommonModule, MatDialogModule, MatButtonModule, MatIconModule, LocalModelsPanelComponent],
  template: `
    <div class="local-models-dialog">
      <header class="dialog-header">
        <div class="dialog-title-group">
          <h2 mat-dialog-title>
            <mat-icon>memory</mat-icon>
            <span>Local &amp; Browser WebGPU Models</span>
          </h2>
          <p class="dialog-subtitle">
            Run offline GGUF / SameDiff models locally or directly in your browser via WebGPU + WASM for {{ productTitle }}.
            <span *ngIf="activeWebGpuModel" class="active-chip">WebGPU: {{ activeWebGpuModel }}</span>
            <span *ngIf="!activeWebGpuModel && activeLocalModel" class="active-chip">Active: {{ activeLocalModel }}</span>
          </p>
        </div>
        <button mat-icon-button type="button" (click)="close()" aria-label="Close Local Models">
          <mat-icon>close</mat-icon>
        </button>
      </header>

      <mat-dialog-content class="dialog-body">
        <app-local-models-panel
          (useInChat)="selectLocalModel($event)"
          (useInBrowserWebGpu)="selectBrowserWebGpuModel($event)">
        </app-local-models-panel>
      </mat-dialog-content>

      <mat-dialog-actions align="end" class="dialog-footer">
        <button *ngIf="activeLocalModel || activeWebGpuModel" mat-stroked-button type="button" (click)="switchToCloudProvider()">
          <mat-icon>cloud</mat-icon>
          <span>Use Active Cloud Provider</span>
        </button>
        <button mat-flat-button color="primary" type="button" (click)="close()">Done</button>
      </mat-dialog-actions>
    </div>
  `,
  styles: [`
    .local-models-dialog {
      display: flex;
      flex-direction: column;
      max-height: 86vh;
      color: var(--text-primary);
      background: var(--bg-surface);
    }

    .dialog-header {
      display: flex;
      align-items: flex-start;
      justify-content: space-between;
      gap: 12px;
      padding: 16px 20px 12px;
      border-bottom: 1px solid var(--border-color);
      background: var(--bg-header);
    }

    .dialog-title-group h2 {
      margin: 0;
      padding: 0;
      display: flex;
      align-items: center;
      gap: 8px;
      font-size: 1.15rem;
      font-weight: 600;
      color: var(--text-primary);
    }

    .dialog-subtitle {
      margin: 4px 0 0;
      font-size: 0.82rem;
      color: var(--text-secondary);
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px;
    }

    .active-chip {
      display: inline-flex;
      align-items: center;
      padding: 2px 8px;
      border-radius: var(--radius-full, 9999px);
      background: var(--status-success-bg);
      border: 1px solid var(--status-success-border);
      color: var(--status-success-text);
      font-family: var(--font-family-monospace, monospace);
      font-size: 0.74rem;
      font-weight: 600;
    }

    .dialog-body {
      padding: 16px 20px;
      overflow: auto;
      max-height: 68vh;
    }

    .dialog-footer {
      padding: 10px 20px;
      border-top: 1px solid var(--border-color);
      background: var(--bg-header);
      gap: 8px;
    }
  `]
})
export class ProductLocalModelsDialogComponent {
  readonly productTitle: string;
  readonly activeLocalModel: string | null;
  readonly activeWebGpuModel: string | null;

  constructor(
    private readonly dialogRef: MatDialogRef<ProductLocalModelsDialogComponent, ProductLocalModelsDialogResult>,
    @Optional() @Inject(MAT_DIALOG_DATA) data?: ProductLocalModelsDialogData
  ) {
    this.productTitle = data?.productTitle || 'Product Chat';
    this.activeLocalModel = data?.activeLocalModel ?? null;
    this.activeWebGpuModel = data?.activeWebGpuModel ?? null;
  }

  selectLocalModel(modelId: string): void {
    const trimmed = (modelId || '').trim();
    if (!trimmed) return;
    this.dialogRef.close({ action: 'use-local', modelId: trimmed });
  }

  selectBrowserWebGpuModel(modelId: string): void {
    const trimmed = (modelId || '').trim();
    if (!trimmed) return;
    this.dialogRef.close({ action: 'use-webgpu', modelId: trimmed });
  }

  switchToCloudProvider(): void {
    this.dialogRef.close({ action: 'use-cloud' });
  }

  close(): void {
    this.dialogRef.close({ action: 'closed' });
  }
}

/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Component, OnDestroy, OnInit, Optional } from '@angular/core';
import { CommonModule } from '@angular/common';
import { MatIconModule } from '@angular/material/icon';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Subscription } from 'rxjs';
import { KgraphWorkspaceService, LiveGraphEvent } from '../../services/kgraph-workspace.service';
import { ActiveKgraphState, KgraphActivationService } from '@shared/services/kgraph-activation.service';

@Component({
  standalone: true,
  selector: 'app-ci-live-refresh-bar',
  imports: [CommonModule, MatIconModule, MatTooltipModule],
  template: `
    <div class="live-dock" [class.paused]="!autoRefresh" [class.offline]="!connected" [class.flash]="flashActive">
      <span class="live-dot" [class.on]="connected && autoRefresh" [class.paused]="connected && !autoRefresh"></span>

      <span class="live-label">
        <ng-container *ngIf="connected && autoRefresh">Live</ng-container>
        <ng-container *ngIf="connected && !autoRefresh">Paused</ng-container>
        <ng-container *ngIf="!connected">Reconnecting…</ng-container>
      </span>

      <span class="live-kgraph-pill"
            *ngIf="activeKgraph?.active && activeKgraph?.name"
            [matTooltip]="'Active .kgraph across all pages: ' + activeKgraph!.path">
        <mat-icon>hub</mat-icon>
        {{ activeKgraph!.name }}
      </span>

      <span class="live-count" *ngIf="snapshot" matTooltip="Live fact sheets and portable .kgraph archives">
        {{ snapshot.factSheetCount }} sheets · {{ snapshot.kgraphCount }} .kgraph
      </span>

      <button *ngIf="pendingDelta > 0"
              type="button"
              class="live-pending-btn"
              (click)="refreshNow()"
              matTooltip="Click to load newly updated graphs">
        +{{ pendingDelta }} updated
      </button>

      <span *ngIf="recentToast && pendingDelta === 0" class="live-toast">
        {{ recentToast }}
      </span>

      <button type="button"
              class="live-btn"
              (click)="toggleAutoRefresh()"
              [matTooltip]="autoRefresh ? 'Pause real-time graph refresh' : 'Resume real-time graph refresh'">
        <mat-icon>{{ autoRefresh ? 'pause' : 'play_arrow' }}</mat-icon>
      </button>

      <button type="button"
              class="live-btn"
              (click)="refreshNow()"
              matTooltip="Refresh graphs now">
        <mat-icon>refresh</mat-icon>
      </button>
    </div>
  `,
  styles: [`
    .live-dock {
      position: fixed;
      right: 18px;
      bottom: 16px;
      z-index: 950;
      display: inline-flex;
      align-items: center;
      gap: 8px;
      padding: 6px 10px 6px 12px;
      border-radius: 999px;
      border: 1px solid var(--border-color, #30363d);
      background: var(--bg-surface, #161b22);
      color: var(--text-primary, #e6edf3);
      box-shadow: 0 6px 20px rgba(0, 0, 0, 0.28);
      font-size: 12px;
      transition: border-color 0.25s ease, box-shadow 0.25s ease;
    }
    .live-dock.flash {
      border-color: #2563eb;
      box-shadow: 0 0 0 2px rgba(37, 99, 235, 0.35), 0 6px 20px rgba(0, 0, 0, 0.28);
    }
    .live-dock.offline { border-color: rgba(210, 153, 34, 0.55); }
    .live-dot { width: 8px; height: 8px; border-radius: 50%; background: #d29922; flex-shrink: 0; }
    .live-dot.on {
      background: #3fb950;
      animation: ciLivePulse 2s infinite;
    }
    .live-dot.paused { background: #8b949e; }
    @keyframes ciLivePulse {
      0% { box-shadow: 0 0 0 0 rgba(63, 185, 80, 0.65); }
      70% { box-shadow: 0 0 0 6px rgba(63, 185, 80, 0); }
      100% { box-shadow: 0 0 0 0 rgba(63, 185, 80, 0); }
    }
    .live-label { font-weight: 700; }
    .live-kgraph-pill {
      display: inline-flex; align-items: center; gap: 4px;
      padding: 2px 8px; border-radius: 999px;
      background: rgba(37, 99, 235, 0.18); border: 1px solid rgba(59, 130, 246, 0.45);
      color: #93c5fd; font-size: 11px; font-weight: 600;
      max-width: 190px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
    }
    .live-kgraph-pill mat-icon { font-size: 13px; width: 13px; height: 13px; flex-shrink: 0; }
    .live-count {
      color: var(--text-secondary, #8b949e);
      font-family: var(--font-family-monospace, monospace);
      font-size: 11.5px;
    }
    .live-pending-btn {
      padding: 2px 8px; border-radius: 999px;
      border: 1px solid #2563eb; background: #1e3a8a; color: #fff;
      font-size: 11px; font-weight: 700; cursor: pointer;
    }
    .live-toast { color: #60a5fa; font-size: 11px; font-weight: 600; }
    .live-btn {
      display: inline-flex; align-items: center; justify-content: center;
      width: 24px; height: 24px; padding: 0; border-radius: 50%;
      border: 1px solid var(--border-color, #30363d); background: transparent;
      color: var(--text-primary, #e6edf3); cursor: pointer;
    }
    .live-btn:hover { background: rgba(177, 186, 196, 0.14); }
    .live-btn mat-icon { font-size: 15px; width: 15px; height: 15px; }
    @media (max-width: 1180px), (max-height: 640px) {
      .live-dock {
        bottom: calc(64px + env(safe-area-inset-bottom, 0px));
        right: 12px;
      }
    }
    @media (max-width: 768px) {
      .live-dock {
        padding: 4px 8px 4px 10px;
        gap: 6px;
        font-size: 11px;
      }
      .live-count {
        display: none;
      }
    }
  `]
})
export class CiLiveRefreshBarComponent implements OnInit, OnDestroy {
  connected = false;
  autoRefresh = true;
  snapshot: LiveGraphEvent | null = null;
  pendingDelta = 0;
  recentToast = '';
  flashActive = false;
  activeKgraph: ActiveKgraphState | null = null;

  private readonly subs = new Subscription();
  private flashTimer: ReturnType<typeof setTimeout> | null = null;

  constructor(
    private readonly kgraphService: KgraphWorkspaceService,
    @Optional() private readonly kgraphActivation?: KgraphActivationService
  ) {}

  ngOnInit(): void {
    this.subs.add(this.kgraphService.connected$.subscribe(v => (this.connected = v)));
    this.subs.add(this.kgraphService.autoRefresh$.subscribe(v => (this.autoRefresh = v)));
    this.subs.add(this.kgraphService.snapshot$.subscribe(s => (this.snapshot = s)));
    this.subs.add(this.kgraphService.pendingDelta$.subscribe(d => (this.pendingDelta = d)));
    if (this.kgraphActivation) {
      this.subs.add(this.kgraphActivation.activeKgraph$.subscribe(a => (this.activeKgraph = a)));
      this.kgraphActivation.ensureLoaded();
    }
    this.subs.add(this.kgraphService.updates$.subscribe(() => {
      if (this.autoRefresh) {
        this.recentToast = 'Synced';
        this.flashActive = true;
        if (this.flashTimer) clearTimeout(this.flashTimer);
        this.flashTimer = setTimeout(() => {
          this.flashActive = false;
          this.recentToast = '';
        }, 3200);
      }
    }));
  }

  ngOnDestroy(): void {
    this.subs.unsubscribe();
    if (this.flashTimer) clearTimeout(this.flashTimer);
  }

  toggleAutoRefresh(): void {
    this.kgraphService.toggleAutoRefresh();
  }

  refreshNow(): void {
    this.kgraphService.triggerManualRefresh();
  }
}

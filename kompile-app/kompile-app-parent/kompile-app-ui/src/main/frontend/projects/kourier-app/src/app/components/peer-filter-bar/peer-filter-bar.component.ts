/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Component, EventEmitter, Input, Output } from '@angular/core';
import { CommonModule } from '@angular/common';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatTooltipModule } from '@angular/material/tooltip';
import { KourierService, PeerHealthSummary } from '../../services/kourier.service';

@Component({
  selector: 'app-peer-filter-bar',
  standalone: true,
  imports: [CommonModule, MatButtonModule, MatIconModule, MatTooltipModule],
  template: `
    <div class="peer-bar" data-testid="kourier-peer-bar">
      <div class="peer-chips">
        <span class="bar-label">
          <mat-icon>devices</mat-icon>
          Peers
        </span>
        <button
          type="button"
          class="peer-chip"
          [class.selected]="selectedPeers.length === 0"
          (click)="selectAll()">
          All ({{ peers.length }})
        </button>
        <button
          *ngFor="let p of peers"
          type="button"
          class="peer-chip"
          [class.selected]="isSelected(p.peer)"
          [class.offline]="!p.reachable"
          [matTooltip]="peerTooltip(p)"
          (click)="toggle(p.peer)">
          <span class="status-dot"
                [class.online]="p.reachable && !p.error"
                [class.inbound]="p.inboundOnly || (p.reachable && !!p.error)"
                [class.down]="!p.reachable && !p.inboundOnly"></span>
          <span class="peer-name">{{ p.local ? 'Local' : p.peer }}</span>
          <span class="pill live" *ngIf="p.activeCount > 0">{{ p.activeCount }} live</span>
          <span class="pill blocked" *ngIf="p.blockedCount > 0">{{ p.blockedCount }} blocked</span>
          <span class="pill unread" *ngIf="p.unreadInboxCount > 0">{{ p.unreadInboxCount }}</span>
        </button>
      </div>
      <div class="bar-actions">
        <span class="live-pill" [class.connected]="liveConnected" [matTooltip]="liveConnected ? 'Live SSE tailing active' : 'Reconnecting live stream'">
          <span class="live-dot"></span>
          {{ liveConnected ? 'Live' : 'Syncing' }}
        </span>
        <button mat-stroked-button type="button" (click)="refreshClicked.emit()" [disabled]="loading">
          <mat-icon>refresh</mat-icon>
          Refresh Peers
        </button>
      </div>
    </div>
  `,
  styles: [`
    .peer-bar {
      display: flex;
      align-items: center;
      justify-content: space-between;
      flex-wrap: wrap;
      gap: 10px;
      padding: 10px 16px;
      background: var(--bg-surface, #ffffff);
      border-bottom: 1px solid var(--border-color, #e3e8ee);
    }
    .peer-chips {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 8px;
    }
    .bar-label {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      font-size: 12px;
      font-weight: 600;
      text-transform: uppercase;
      letter-spacing: 0.04em;
      color: var(--text-secondary, #697386);
      margin-right: 4px;
    }
    .bar-label mat-icon {
      font-size: 16px;
      width: 16px;
      height: 16px;
    }
    .peer-chip {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 5px 11px;
      border-radius: 999px;
      border: 1px solid var(--border-color, #e3e8ee);
      background: var(--bg-body, #f8f9fa);
      color: var(--text-primary, #1a1f36);
      font-size: 13px;
      font-weight: 500;
      cursor: pointer;
      transition: background 120ms ease, border-color 120ms ease;
    }
    .peer-chip:hover {
      border-color: var(--color-primary, #2563eb);
    }
    .peer-chip.selected {
      background: var(--color-primary-light, #e8f0fe);
      border-color: var(--color-primary, #2563eb);
      color: var(--color-primary-dark, #1e40af);
    }
    .peer-chip.offline {
      opacity: 0.72;
    }
    .status-dot {
      width: 8px;
      height: 8px;
      border-radius: 50%;
      background: #9ca3af;
    }
    .status-dot.online { background: #10b981; }
    .status-dot.inbound { background: #f59e0b; }
    .status-dot.down { background: #ef4444; }
    .pill {
      font-size: 11px;
      font-weight: 600;
      padding: 1px 6px;
      border-radius: 999px;
    }
    .pill.live {
      background: rgba(16, 185, 129, 0.16);
      color: #047857;
    }
    .pill.blocked {
      background: rgba(239, 68, 68, 0.14);
      color: #b91c1c;
    }
    .pill.unread {
      background: rgba(37, 99, 235, 0.14);
      color: #1d4ed8;
    }
    .bar-actions {
      display: flex;
      align-items: center;
      gap: 10px;
    }
    .live-pill {
      display: inline-flex;
      align-items: center;
      gap: 5px;
      font-size: 12px;
      color: var(--text-secondary, #697386);
      padding: 3px 9px;
      border-radius: 999px;
      border: 1px solid var(--border-color, #e3e8ee);
    }
    .live-dot {
      width: 7px;
      height: 7px;
      border-radius: 50%;
      background: #9ca3af;
    }
    .live-pill.connected .live-dot {
      background: #10b981;
    }
  `]
})
export class PeerFilterBarComponent {
  @Input() peers: PeerHealthSummary[] = [];
  @Input() selectedPeers: string[] = [];
  @Input() liveConnected = false;
  @Input() loading = false;
  @Output() refreshClicked = new EventEmitter<void>();

  constructor(private readonly kourier: KourierService) {}

  selectAll(): void {
    this.kourier.togglePeer('all');
  }

  toggle(peer: string): void {
    this.kourier.togglePeer(peer);
  }

  isSelected(peer: string): boolean {
    return this.selectedPeers.includes(peer);
  }

  peerTooltip(p: PeerHealthSummary): string {
    if (p.local) {
      return `Local host (${p.hostname}) — ${p.activeCount} active, ${p.blockedCount} blocked, ${p.concludedCount} concluded`;
    }
    if (!p.reachable) {
      return `${p.peer} (${p.address || 'offline'}): ${p.error || 'Unreachable'}`;
    }
    if (p.error) {
      return `${p.peer} (${p.hostname}) — ${p.error}`;
    }
    return `${p.peer} (${p.hostname}) — ${p.activeCount} active, ${p.blockedCount} blocked, ${p.concludedCount} concluded, ${p.scheduleCount} schedules`;
  }
}

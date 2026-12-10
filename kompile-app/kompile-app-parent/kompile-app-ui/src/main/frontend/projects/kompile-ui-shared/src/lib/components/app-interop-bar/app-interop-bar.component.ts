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
import { Component, OnDestroy, OnInit } from '@angular/core';
import { MatIconModule } from '@angular/material/icon';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Subscription } from 'rxjs';
import { AppInteropService, AppPeerStatus, KompileAppId } from '../../services/app-interop.service';

/**
 * Shared header interop bar rendered automatically inside {@link AppShellComponent}.
 *
 * - For sub-applications when the Web Harness is live, renders a compact **Harness**
 *   deep-link pill opening Web Harness Settings/Connections (`/#/settings`).
 * - For any peer application that is installed locally but not yet running, renders a
 *   1-click **Start &lt;ShortLabel&gt;** pill that launches it symmetrically via
 *   `POST /api/interop/apps/{appId}/launch` and opens it in a new tab.
 */
@Component({
  standalone: true,
  selector: 'app-interop-bar',
  imports: [CommonModule, MatIconModule, MatTooltipModule],
  template: `
    <div class="interop-bar" *ngIf="harnessSettingsUrl || launchablePeers.length > 0">
      <a *ngIf="harnessSettingsUrl"
         class="interop-pill interop-pill-link"
         [href]="harnessSettingsUrl"
         target="_blank"
         rel="noopener"
         matTooltip="Open Kompile Web Harness Settings &amp; Connectors">
        <mat-icon>tune</mat-icon>
        <span>Harness</span>
      </a>

      <button *ngFor="let peer of launchablePeers; trackBy: trackByPeer"
              type="button"
              class="interop-pill"
              [disabled]="isLaunching(peer.appId)"
              (click)="startPeer(peer)"
              [matTooltip]="'Start ' + peer.displayName + ' and open it in a new tab'">
        <mat-icon>{{ isLaunching(peer.appId) ? 'hourglass_top' : peer.icon }}</mat-icon>
        <span>{{ isLaunching(peer.appId) ? 'Starting ' + peer.shortLabel + '…' : 'Start ' + peer.shortLabel }}</span>
      </button>
    </div>
  `,
  styles: [`
    .interop-bar {
      display: inline-flex;
      align-items: center;
      gap: 6px;
    }
    .interop-pill {
      display: inline-flex;
      align-items: center;
      gap: 5px;
      height: 28px;
      padding: 0 10px;
      border-radius: 999px;
      border: 1px solid rgba(128, 128, 128, 0.35);
      background: transparent;
      color: inherit;
      font-size: 12px;
      font-weight: 500;
      text-decoration: none;
      cursor: pointer;
      white-space: nowrap;
      transition: background-color 140ms ease, border-color 140ms ease;
    }
    .interop-pill:hover:not(:disabled) {
      background: rgba(128, 128, 128, 0.14);
      border-color: rgba(128, 128, 128, 0.55);
    }
    .interop-pill:disabled {
      opacity: 0.65;
      cursor: progress;
    }
    .interop-pill mat-icon {
      font-size: 15px;
      width: 15px;
      height: 15px;
      line-height: 15px;
    }
  `]
})
export class AppInteropBarComponent implements OnInit, OnDestroy {
  harnessSettingsUrl: string | null = null;
  launchablePeers: AppPeerStatus[] = [];
  private launching: ReadonlySet<string> = new Set();
  private readonly subs: Subscription[] = [];

  constructor(private readonly interop: AppInteropService) {}

  ngOnInit(): void {
    this.subs.push(
      this.interop.topology$.subscribe(topo => {
        if (!topo) {
          this.harnessSettingsUrl = null;
          this.launchablePeers = [];
          return;
        }
        const chat = topo.peers.find(p => p.appId === 'chat-harness');
        this.harnessSettingsUrl =
          chat && !chat.self && chat.running && chat.url
            ? (chat.deepLinks?.['settings'] || `${chat.url}/#/settings`)
            : null;
        this.launchablePeers = topo.peers.filter(p => !p.self && p.launchable);
      })
    );
    this.subs.push(
      this.interop.launchingApps$.subscribe(set => {
        this.launching = set;
      })
    );
  }

  ngOnDestroy(): void {
    this.subs.forEach(s => s.unsubscribe());
  }

  trackByPeer(_index: number, peer: AppPeerStatus): string {
    return peer.appId;
  }

  isLaunching(appId: string): boolean {
    return this.launching.has(appId);
  }

  startPeer(peer: AppPeerStatus): void {
    if (this.isLaunching(peer.appId)) {
      return;
    }
    this.interop.openApp(peer.appId as KompileAppId, { autoLaunch: true }).subscribe();
  }
}

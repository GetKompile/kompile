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
 * Compact toolbar interop bar rendered inside Model Staging's top toolbar:
 * - Shows Chat & Harness quick-jump pills when the Web Harness is live.
 * - Shows 1-click Start pills for installed-but-stopped sibling apps (Chat, Graphs, Code, Crawl).
 */
@Component({
  standalone: true,
  selector: 'app-interop-bar',
  imports: [CommonModule, MatIconModule, MatTooltipModule],
  template: `
    <div class="staging-interop-bar" *ngIf="chatUrl || harnessSettingsUrl || launchablePeers.length > 0">
      <a *ngIf="chatUrl"
         class="staging-interop-pill"
         [href]="chatUrl"
         target="_blank"
         rel="noopener"
         matTooltip="Open Kompile Web Harness Chat">
        <mat-icon>chat_bubble_outline</mat-icon>
        <span>Chat</span>
      </a>
      <a *ngIf="harnessSettingsUrl"
         class="staging-interop-pill"
         [href]="harnessSettingsUrl"
         target="_blank"
         rel="noopener"
         matTooltip="Open Kompile Web Harness Settings &amp; Connectors">
        <mat-icon>tune</mat-icon>
        <span>Harness</span>
      </a>
      <button *ngFor="let peer of launchablePeers; trackBy: trackByPeer"
              type="button"
              class="staging-interop-pill"
              [disabled]="isLaunching(peer.appId)"
              (click)="startPeer(peer)"
              [matTooltip]="'Start ' + peer.displayName + ' and open it in a new tab'">
        <mat-icon>{{ isLaunching(peer.appId) ? 'hourglass_top' : peer.icon }}</mat-icon>
        <span>{{ isLaunching(peer.appId) ? 'Starting ' + peer.shortLabel + '…' : 'Start ' + peer.shortLabel }}</span>
      </button>
    </div>
  `,
  styles: [`
    .staging-interop-bar {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      margin-right: 10px;
    }
    .staging-interop-pill {
      display: inline-flex;
      align-items: center;
      gap: 5px;
      height: 30px;
      padding: 0 10px;
      border-radius: 999px;
      border: 1px solid rgba(255, 255, 255, 0.45);
      background: rgba(255, 255, 255, 0.08);
      color: inherit;
      font-size: 12px;
      font-weight: 500;
      text-decoration: none;
      cursor: pointer;
      white-space: nowrap;
      transition: background-color 140ms ease, border-color 140ms ease;
    }
    .staging-interop-pill:hover:not(:disabled) {
      background: rgba(255, 255, 255, 0.18);
      border-color: rgba(255, 255, 255, 0.75);
    }
    .staging-interop-pill:disabled {
      opacity: 0.65;
      cursor: progress;
    }
    .staging-interop-pill mat-icon {
      font-size: 15px;
      width: 15px;
      height: 15px;
      line-height: 15px;
    }
  `]
})
export class AppInteropBarComponent implements OnInit, OnDestroy {
  chatUrl: string | null = null;
  harnessSettingsUrl: string | null = null;
  launchablePeers: AppPeerStatus[] = [];
  private launching: ReadonlySet<string> = new Set();
  private readonly subs: Subscription[] = [];

  constructor(private readonly interop: AppInteropService) {}

  ngOnInit(): void {
    this.subs.push(
      this.interop.topology$.subscribe(topo => {
        if (!topo) {
          this.chatUrl = null;
          this.harnessSettingsUrl = null;
          this.launchablePeers = [];
          return;
        }
        const chat = topo.peers.find(p => p.appId === 'chat-harness');
        const chatLive = Boolean(chat && !chat.self && chat.running && chat.url);
        this.chatUrl = chatLive ? (chat!.deepLinks?.['chat'] || `${chat!.url}/#/chat`) : null;
        this.harnessSettingsUrl = chatLive ? (chat!.deepLinks?.['settings'] || `${chat!.url}/#/settings`) : null;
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

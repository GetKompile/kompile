/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Component, OnDestroy, OnInit } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { RouterModule } from '@angular/router';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Subscription } from 'rxjs';
import {
  AgentEvent,
  InboxItem,
  KourierService,
  OverviewSnapshot,
  PeerHealthSummary,
  TriageState
} from '../../services/kourier.service';
import { PeerFilterBarComponent } from '../peer-filter-bar/peer-filter-bar.component';

@Component({
  selector: 'app-kourier-inbox-page',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    RouterModule,
    MatButtonModule,
    MatCardModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatSlideToggleModule,
    MatSnackBarModule,
    MatTooltipModule,
    PeerFilterBarComponent
  ],
  template: `
    <app-peer-filter-bar
      [peers]="peers"
      [selectedPeers]="selectedPeers"
      [liveConnected]="liveConnected"
      [loading]="loading"
      (refreshClicked)="loadAll(true)">
    </app-peer-filter-bar>

    <div class="kourier-page">
      <!-- Highlighted Agent Status Cards -->
      <section class="status-deck" data-testid="agent-status-deck">
        <div class="deck-column">
          <div class="section-header">
            <div class="section-title blocked-title">
              <mat-icon>warning_amber</mat-icon>
              <h2>Blocked Agents</h2>
              <span class="count-badge blocked">{{ blockedAgents.length }}</span>
            </div>
            <span class="section-hint">Agents waiting on approval, input, peer ack, or stalled</span>
          </div>

          <div class="cards-grid" *ngIf="blockedAgents.length > 0; else noBlocked">
            <mat-card class="agent-card blocked-card" *ngFor="let ev of blockedAgents" data-testid="blocked-agent-card">
              <div class="card-top">
                <span class="badge peer">{{ ev.peer === 'local' ? 'Local' : ev.peer }}</span>
                <span class="badge source">{{ ev.sourceDisplayName || ev.source }}</span>
                <span class="badge kind-blocked">{{ formatBlockedKind(ev.blockedKind) }}</span>
                <span class="card-time">{{ formatRelative(ev.blockedSinceMs || ev.timestampMs) }}</span>
              </div>
              <div class="card-title">{{ ev.title }}</div>
              <div class="card-project" *ngIf="ev.projectName">{{ ev.projectName }}</div>
              <p class="card-summary">{{ ev.blockedReason || ev.summary }}</p>
              <div class="card-actions">
                <button mat-flat-button color="primary" type="button" (click)="openEventInChat(ev)" data-testid="unblock-in-chat-btn">
                  <mat-icon>chat</mat-icon>
                  Unblock in Chat
                </button>
                <button mat-stroked-button type="button" (click)="ackEvent(ev)">
                  <mat-icon>done</mat-icon>
                  Ack
                </button>
              </div>
            </mat-card>
          </div>
          <ng-template #noBlocked>
            <mat-card class="empty-card">
              <mat-icon>check_circle_outline</mat-icon>
              <span>No blocked agents across connected peers.</span>
            </mat-card>
          </ng-template>
        </div>

        <div class="deck-column">
          <div class="section-header">
            <div class="section-title concluded-title">
              <mat-icon>task_alt</mat-icon>
              <h2>Latest Concluded Results</h2>
              <span class="count-badge concluded">{{ concludedAgents.length }}</span>
            </div>
            <span class="section-hint">Recently finished agent turns &amp; progress reports</span>
          </div>

          <div class="cards-grid" *ngIf="concludedAgents.length > 0; else noConcluded">
            <mat-card class="agent-card concluded-card" *ngFor="let ev of concludedAgents.slice(0, 6)" data-testid="concluded-agent-card">
              <div class="card-top">
                <span class="badge peer">{{ ev.peer === 'local' ? 'Local' : ev.peer }}</span>
                <span class="badge source">{{ ev.sourceDisplayName || ev.source }}</span>
                <span class="card-time">{{ formatRelative(ev.timestampMs) }}</span>
              </div>
              <div class="card-title">{{ ev.title }}</div>
              <div class="card-project" *ngIf="ev.projectName">{{ ev.projectName }}</div>
              <p class="card-summary">{{ ev.summary }}</p>
              <div class="card-actions">
                <button mat-stroked-button color="primary" type="button" (click)="openEventInChat(ev)" data-testid="open-concluded-chat-btn">
                  <mat-icon>open_in_new</mat-icon>
                  Open in Chat
                </button>
              </div>
            </mat-card>
          </div>
          <ng-template #noConcluded>
            <mat-card class="empty-card">
              <mat-icon>history</mat-icon>
              <span>No concluded agent runs indexed yet.</span>
            </mat-card>
          </ng-template>
        </div>
      </section>

      <!-- Unified Multi-Peer Shared Inbox -->
      <section class="inbox-section" data-testid="shared-inbox-section">
        <div class="inbox-toolbar">
          <div class="section-title">
            <mat-icon>inbox</mat-icon>
            <h2>Shared Inbox</h2>
            <span class="count-badge">{{ inboxItems.length }}</span>
          </div>

          <div class="filter-chips">
            <button
              *ngFor="let f of kindFilters"
              type="button"
              class="filter-chip"
              [class.active]="activeKindFilter === f.value"
              (click)="selectKindFilter(f.value)">
              {{ f.label }}
            </button>
          </div>

          <div class="toolbar-right">
            <mat-form-field appearance="outline" subscriptSizing="dynamic" class="search-field">
              <mat-icon matPrefix>search</mat-icon>
              <input matInput placeholder="Search inbox..." [(ngModel)]="searchQuery" (ngModelChange)="loadInbox()" />
            </mat-form-field>
            <mat-slide-toggle [(ngModel)]="includeArchived" (change)="loadInbox()">
              Archived
            </mat-slide-toggle>
          </div>
        </div>

        <div class="inbox-split">
          <div class="inbox-list">
            <div *ngIf="inboxItems.length === 0" class="inbox-empty">
              <mat-icon>mark_email_read</mat-icon>
              <div>Inbox is clear for the selected peers and filters.</div>
            </div>

            <div
              *ngFor="let item of inboxItems"
              class="inbox-row"
              [class.unread]="item.triageState === 'UNREAD'"
              [class.selected]="selectedItem?.id === item.id"
              [class.blocked-row]="item.kind === 'BLOCKED_AGENT'"
              (click)="selectItem(item)"
              data-testid="inbox-item-row">
              <div class="row-head">
                <span class="kind-dot" [ngClass]="'kind-' + item.kind.toLowerCase()"></span>
                <span class="row-title">{{ item.title }}</span>
                <span class="row-time">{{ formatRelative(item.timestampMs) }}</span>
              </div>
              <div class="row-meta">
                <span class="badge peer">{{ item.peer === 'local' ? 'Local' : item.peer }}</span>
                <span class="badge kind">{{ formatKind(item.kind) }}</span>
                <span class="badge state" *ngIf="item.triageState !== 'UNREAD'">{{ item.triageState }}</span>
                <span class="row-project" *ngIf="item.projectName">{{ item.projectName }}</span>
              </div>
              <div class="row-preview">{{ item.body }}</div>
            </div>
          </div>

          <mat-card class="inbox-detail" *ngIf="selectedItem; else noSelection" data-testid="inbox-detail-panel">
            <div class="detail-header">
              <div>
                <div class="detail-badges">
                  <span class="badge peer">{{ selectedItem.peer === 'local' ? 'Local' : selectedItem.peer }}</span>
                  <span class="badge kind">{{ formatKind(selectedItem.kind) }}</span>
                  <span class="badge state">{{ selectedItem.triageState }}</span>
                  <span class="badge source" *ngIf="selectedItem.source">{{ selectedItem.source }}</span>
                </div>
                <h3>{{ selectedItem.title }}</h3>
                <div class="detail-sub">
                  <span>{{ formatAbsolute(selectedItem.timestampMs) }}</span>
                  <span *ngIf="selectedItem.workingDirectory"> · {{ selectedItem.workingDirectory }}</span>
                  <span *ngIf="selectedItem.sessionId"> · Session {{ selectedItem.sessionId }}</span>
                </div>
              </div>
            </div>

            <div class="detail-body">{{ selectedItem.body }}</div>

            <div class="detail-actions">
              <button
                *ngIf="selectedItem.sessionId"
                mat-flat-button
                color="primary"
                type="button"
                (click)="openInboxItemInChat(selectedItem)"
                data-testid="detail-open-in-chat-btn">
                <mat-icon>chat</mat-icon>
                Open in Web Harness
              </button>
              <button mat-stroked-button type="button" (click)="triage(selectedItem, 'ACKED')">
                <mat-icon>done</mat-icon>
                Acknowledge
              </button>
              <button mat-stroked-button type="button" (click)="snoozeOneHour(selectedItem)">
                <mat-icon>snooze</mat-icon>
                Snooze 1h
              </button>
              <button mat-stroked-button type="button" (click)="triage(selectedItem, 'ARCHIVED')">
                <mat-icon>archive</mat-icon>
                Archive
              </button>
            </div>

            <div class="reply-box" *ngIf="selectedItem.kind === 'PEER_MESSAGE' || selectedItem.kind === 'CHANNEL_INBOX' || selectedItem.sessionId">
              <mat-form-field appearance="outline" class="reply-field">
                <mat-label>Quick Reply (delivers via peer bus or live session inbox)</mat-label>
                <textarea matInput rows="2" [(ngModel)]="replyDraft" placeholder="Type a quick response or unblock instruction..."></textarea>
              </mat-form-field>
              <button mat-flat-button color="accent" type="button" [disabled]="!replyDraft.trim() || sendingReply" (click)="sendReply(selectedItem)">
                <mat-icon>send</mat-icon>
                {{ sendingReply ? 'Sending...' : 'Send Reply' }}
              </button>
            </div>
          </mat-card>
          <ng-template #noSelection>
            <mat-card class="inbox-detail empty-detail">
              <mat-icon>forum</mat-icon>
              <p>Select an inbox item to inspect details, reply, or connect directly in the Web Harness.</p>
            </mat-card>
          </ng-template>
        </div>
      </section>
    </div>
  `,
  styles: [`
    .kourier-page {
      padding: 16px;
      display: flex;
      flex-direction: column;
      gap: 20px;
      background: var(--bg-body, #f8f9fa);
      min-height: calc(100vh - 115px);
    }
    .status-deck {
      display: grid;
      grid-template-columns: repeat(auto-fit, minmax(380px, 1fr));
      gap: 16px;
    }
    .deck-column {
      display: flex;
      flex-direction: column;
      gap: 10px;
    }
    .section-header {
      display: flex;
      align-items: baseline;
      justify-content: space-between;
      flex-wrap: wrap;
      gap: 6px;
    }
    .section-title {
      display: inline-flex;
      align-items: center;
      gap: 8px;
    }
    .section-title h2 {
      margin: 0;
      font-size: 16px;
      font-weight: 600;
      color: var(--text-primary, #1a1f36);
    }
    .blocked-title mat-icon { color: #d97706; }
    .concluded-title mat-icon { color: #059669; }
    .section-hint {
      font-size: 12px;
      color: var(--text-secondary, #697386);
    }
    .count-badge {
      font-size: 12px;
      font-weight: 600;
      padding: 1px 8px;
      border-radius: 999px;
      background: var(--color-primary-light, #e8f0fe);
      color: var(--color-primary-dark, #1e40af);
    }
    .count-badge.blocked {
      background: rgba(239, 68, 68, 0.14);
      color: #b91c1c;
    }
    .count-badge.concluded {
      background: rgba(16, 185, 129, 0.14);
      color: #047857;
    }
    .cards-grid {
      display: grid;
      grid-template-columns: repeat(auto-fill, minmax(290px, 1fr));
      gap: 12px;
    }
    .agent-card {
      padding: 14px;
      display: flex;
      flex-direction: column;
      gap: 8px;
      border: 1px solid var(--border-color, #e3e8ee);
      background: var(--bg-surface, #ffffff);
      border-left: 4px solid var(--color-primary, #2563eb);
    }
    .blocked-card { border-left-color: #ef4444; }
    .concluded-card { border-left-color: #10b981; }
    .card-top {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 6px;
      font-size: 11px;
    }
    .card-time {
      margin-left: auto;
      color: var(--text-tertiary, #8792a2);
    }
    .card-title {
      font-weight: 600;
      font-size: 14px;
      color: var(--text-primary, #1a1f36);
    }
    .card-project {
      font-size: 12px;
      font-family: var(--font-family-monospace, monospace);
      color: var(--text-secondary, #697386);
    }
    .card-summary {
      margin: 0;
      font-size: 13px;
      line-height: 1.45;
      color: var(--text-secondary, #697386);
      display: -webkit-box;
      -webkit-line-clamp: 3;
      -webkit-box-orient: vertical;
      overflow: hidden;
    }
    .card-actions {
      display: flex;
      gap: 8px;
      margin-top: auto;
      padding-top: 6px;
    }
    .empty-card {
      padding: 18px;
      display: flex;
      align-items: center;
      gap: 10px;
      color: var(--text-secondary, #697386);
      border: 1px dashed var(--border-color, #e3e8ee);
      background: var(--bg-surface, #ffffff);
    }
    .badge {
      display: inline-flex;
      align-items: center;
      padding: 2px 7px;
      border-radius: 6px;
      font-size: 11px;
      font-weight: 600;
      background: var(--bg-body, #f1f5f9);
      color: var(--text-primary, #1a1f36);
    }
    .badge.peer {
      background: var(--color-primary-light, #e8f0fe);
      color: var(--color-primary-dark, #1e40af);
    }
    .badge.kind-blocked {
      background: rgba(239, 68, 68, 0.14);
      color: #b91c1c;
    }
    .inbox-section {
      display: flex;
      flex-direction: column;
      gap: 12px;
    }
    .inbox-toolbar {
      display: flex;
      align-items: center;
      justify-content: space-between;
      flex-wrap: wrap;
      gap: 12px;
    }
    .filter-chips {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
    }
    .filter-chip {
      padding: 4px 10px;
      border-radius: 999px;
      border: 1px solid var(--border-color, #e3e8ee);
      background: var(--bg-surface, #ffffff);
      color: var(--text-secondary, #697386);
      font-size: 12px;
      font-weight: 500;
      cursor: pointer;
    }
    .filter-chip.active {
      background: var(--color-primary, #2563eb);
      border-color: var(--color-primary, #2563eb);
      color: #ffffff;
    }
    .toolbar-right {
      display: flex;
      align-items: center;
      gap: 12px;
    }
    .search-field {
      width: 220px;
    }
    .inbox-split {
      display: grid;
      grid-template-columns: minmax(320px, 1.15fr) minmax(340px, 1fr);
      gap: 16px;
      align-items: start;
    }
    @media (max-width: 960px) {
      .inbox-split { grid-template-columns: 1fr; }
    }
    .inbox-list {
      background: var(--bg-surface, #ffffff);
      border: 1px solid var(--border-color, #e3e8ee);
      border-radius: 8px;
      overflow: hidden;
    }
    .inbox-empty {
      padding: 36px 20px;
      text-align: center;
      color: var(--text-secondary, #697386);
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 8px;
    }
    .inbox-row {
      padding: 12px 14px;
      border-bottom: 1px solid var(--border-color, #e3e8ee);
      cursor: pointer;
      display: flex;
      flex-direction: column;
      gap: 5px;
    }
    .inbox-row:last-child { border-bottom: none; }
    .inbox-row:hover { background: rgba(37, 99, 235, 0.04); }
    .inbox-row.selected { background: var(--color-primary-light, #e8f0fe); }
    .inbox-row.unread .row-title { font-weight: 700; }
    .inbox-row.blocked-row { border-left: 3px solid #ef4444; }
    .row-head {
      display: flex;
      align-items: center;
      gap: 8px;
    }
    .kind-dot {
      width: 8px;
      height: 8px;
      border-radius: 50%;
      flex-shrink: 0;
      background: #64748b;
    }
    .kind-dot.kind-blocked_agent { background: #ef4444; }
    .kind-dot.kind-concluded_agent { background: #10b981; }
    .kind-dot.kind-peer_message { background: #6366f1; }
    .kind-dot.kind-channel_inbox { background: #0ea5e9; }
    .kind-dot.kind-reminder_fired { background: #f59e0b; }
    .row-title {
      font-size: 13px;
      color: var(--text-primary, #1a1f36);
      flex: 1;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }
    .row-time {
      font-size: 11px;
      color: var(--text-tertiary, #8792a2);
    }
    .row-meta {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 6px;
    }
    .row-project {
      font-size: 11px;
      font-family: var(--font-family-monospace, monospace);
      color: var(--text-secondary, #697386);
    }
    .row-preview {
      font-size: 12px;
      color: var(--text-secondary, #697386);
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }
    .inbox-detail {
      padding: 18px;
      display: flex;
      flex-direction: column;
      gap: 14px;
      border: 1px solid var(--border-color, #e3e8ee);
      background: var(--bg-surface, #ffffff);
      position: sticky;
      top: 12px;
    }
    .empty-detail {
      align-items: center;
      text-align: center;
      padding: 40px 20px;
      color: var(--text-secondary, #697386);
    }
    .detail-badges {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
      margin-bottom: 6px;
    }
    .detail-header h3 {
      margin: 0 0 4px;
      font-size: 17px;
      color: var(--text-primary, #1a1f36);
    }
    .detail-sub {
      font-size: 12px;
      color: var(--text-secondary, #697386);
      word-break: break-all;
    }
    .detail-body {
      white-space: pre-wrap;
      line-height: 1.55;
      font-size: 14px;
      padding: 12px;
      border-radius: 6px;
      background: var(--bg-body, #f8f9fa);
      border: 1px solid var(--border-color, #e3e8ee);
      color: var(--text-primary, #1a1f36);
    }
    .detail-actions {
      display: flex;
      flex-wrap: wrap;
      gap: 8px;
    }
    .reply-box {
      display: flex;
      flex-direction: column;
      gap: 8px;
      padding-top: 8px;
      border-top: 1px solid var(--border-color, #e3e8ee);
    }
    .reply-field { width: 100%; }
  `]
})
export class InboxPageComponent implements OnInit, OnDestroy {
  peers: PeerHealthSummary[] = [];
  selectedPeers: string[] = [];
  blockedAgents: AgentEvent[] = [];
  concludedAgents: AgentEvent[] = [];
  inboxItems: InboxItem[] = [];
  selectedItem: InboxItem | null = null;

  activeKindFilter = 'ALL';
  searchQuery = '';
  includeArchived = false;
  replyDraft = '';
  sendingReply = false;
  loading = false;
  liveConnected = false;

  readonly kindFilters = [
    { label: 'All', value: 'ALL' },
    { label: 'Needs Attention', value: 'NEEDS_ATTENTION' },
    { label: 'Blocked', value: 'BLOCKED_AGENT' },
    { label: 'Concluded', value: 'CONCLUDED_AGENT' },
    { label: 'Peer Messages', value: 'PEER_MESSAGE' },
    { label: 'Channels', value: 'CHANNEL_INBOX' },
    { label: 'Reminders', value: 'REMINDER_FIRED' }
  ];

  private readonly subs: Subscription[] = [];

  constructor(
    private readonly kourier: KourierService,
    private readonly snackBar: MatSnackBar
  ) {}

  ngOnInit(): void {
    this.kourier.connectLiveStream();
    this.subs.push(
      this.kourier.selectedPeers$.subscribe(peers => {
        this.selectedPeers = peers;
        this.loadAll(false);
      }),
      this.kourier.liveConnected$.subscribe(ok => (this.liveConnected = ok)),
      this.kourier.liveUpdates$.subscribe(() => this.loadAll(false))
    );
  }

  ngOnDestroy(): void {
    this.subs.forEach(s => s.unsubscribe());
  }

  loadAll(forceRefresh: boolean): void {
    this.loading = true;
    this.kourier.getOverview(this.selectedPeers, forceRefresh).subscribe({
      next: (snap: OverviewSnapshot) => {
        this.peers = snap.peers || [];
        this.kourier.updatePeers(this.peers);
        this.blockedAgents = snap.blockedAgents || [];
        this.concludedAgents = snap.concludedAgents || [];
        this.loading = false;
      },
      error: () => {
        this.loading = false;
      }
    });
    this.loadInbox();
  }

  loadInbox(): void {
    this.kourier.getInbox(this.selectedPeers, this.activeKindFilter, this.includeArchived, this.searchQuery).subscribe({
      next: items => {
        this.inboxItems = items || [];
        if (this.selectedItem) {
          const match = this.inboxItems.find(i => i.id === this.selectedItem!.id);
          this.selectedItem = match || this.inboxItems[0] || null;
        } else if (this.inboxItems.length > 0) {
          this.selectedItem = this.inboxItems[0];
        }
      }
    });
  }

  selectKindFilter(kind: string): void {
    this.activeKindFilter = kind;
    this.loadInbox();
  }

  selectItem(item: InboxItem): void {
    this.selectedItem = item;
    if (item.triageState === 'UNREAD') {
      this.triage(item, 'READ');
    }
  }

  openEventInChat(ev: AgentEvent): void {
    this.kourier.openInWebHarness({
      peer: ev.peer,
      source: ev.source,
      sessionId: ev.sessionId,
      workingDirectory: ev.workingDirectory,
      title: ev.title
    });
  }

  openInboxItemInChat(item: InboxItem): void {
    this.kourier.openInWebHarness({
      peer: item.peer,
      source: item.source || 'kompile',
      sessionId: item.sessionId,
      workingDirectory: item.workingDirectory,
      title: item.title
    });
  }

  ackEvent(ev: AgentEvent): void {
    this.kourier.triageInbox(ev.eventId, ev.peer, 'ACKED').subscribe({
      next: () => {
        this.snackBar.open('Acknowledged agent alert.', 'OK', { duration: 2000 });
        this.loadInbox();
      }
    });
  }

  triage(item: InboxItem, state: TriageState): void {
    this.kourier.triageInbox(item.id, item.peer, state, item.messageId).subscribe({
      next: () => {
        item.triageState = state;
        if (state === 'ARCHIVED') {
          this.loadInbox();
        }
      }
    });
  }

  snoozeOneHour(item: InboxItem): void {
    const until = Date.now() + 3_600_000;
    this.kourier.triageInbox(item.id, item.peer, 'SNOOZED', item.messageId, until).subscribe({
      next: () => {
        this.snackBar.open('Snoozed for 1 hour.', 'OK', { duration: 2500 });
        this.loadInbox();
      }
    });
  }

  sendReply(item: InboxItem): void {
    const msg = this.replyDraft.trim();
    if (!msg) return;
    this.sendingReply = true;
    this.kourier.replyInbox({
      peer: item.peer,
      sessionId: item.sessionId,
      targetSessionId: item.sessionId,
      replyToMessageId: item.messageId,
      message: msg
    }).subscribe({
      next: res => {
        this.sendingReply = false;
        if (res.ok) {
          this.replyDraft = '';
          this.snackBar.open(`Reply sent (${res.transport || 'delivered'}).`, 'OK', { duration: 3000 });
        } else {
          this.snackBar.open(res.error || 'Could not deliver directly — use Open in Web Harness.', 'OK', { duration: 5000 });
        }
      },
      error: () => {
        this.sendingReply = false;
        this.snackBar.open('Failed to send reply.', 'Dismiss', { duration: 4000 });
      }
    });
  }

  formatBlockedKind(kind: string): string {
    return (kind || 'BLOCKED').replace(/_/g, ' ');
  }

  formatKind(kind: string): string {
    return (kind || '').replace(/_/g, ' ');
  }

  formatRelative(tsMs: number): string {
    if (!tsMs) return '';
    const diff = Math.max(0, Date.now() - tsMs);
    const mins = Math.floor(diff / 60_000);
    if (mins < 1) return 'just now';
    if (mins < 60) return `${mins}m ago`;
    const hrs = Math.floor(mins / 60);
    if (hrs < 24) return `${hrs}h ago`;
    return `${Math.floor(hrs / 24)}d ago`;
  }

  formatAbsolute(tsMs: number): string {
    return tsMs ? new Date(tsMs).toLocaleString() : '';
  }
}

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
  SessionTailSnapshot,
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
      (refreshClicked)="loadAll(true, false)">
    </app-peer-filter-bar>

    <div class="kourier-page">
      <!-- Real-Time Chronological Activity Feed (most recent on top) -->
      <section class="feed-section" data-testid="realtime-activity-feed">
        <div class="feed-toolbar">
          <div class="section-title">
            <span class="live-pulse-dot" [class.idle]="activeAgents.length === 0"></span>
            <h2>Real-Time Event Feed</h2>
            <span class="count-badge live" *ngIf="activeAgents.length > 0">{{ activeAgents.length }} live</span>
            <span class="count-badge blocked" *ngIf="blockedAgents.length > 0">{{ blockedAgents.length }} blocked</span>
          </div>

          <div class="filter-chips">
            <button
              type="button"
              class="filter-chip"
              [class.active]="feedFilter === 'ALL'"
              (click)="feedFilter = 'ALL'">
              All ({{ allFeedEvents.length }})
            </button>
            <button
              type="button"
              class="filter-chip"
              [class.active]="feedFilter === 'ACTIVE'"
              (click)="feedFilter = 'ACTIVE'">
              Live ({{ activeAgents.length }})
            </button>
            <button
              type="button"
              class="filter-chip"
              [class.active]="feedFilter === 'BLOCKED'"
              (click)="feedFilter = 'BLOCKED'">
              Blocked ({{ blockedAgents.length }})
            </button>
            <button
              type="button"
              class="filter-chip"
              [class.active]="feedFilter === 'CONCLUDED'"
              (click)="feedFilter = 'CONCLUDED'">
              Concluded ({{ concludedAgents.length }})
            </button>
          </div>

          <div class="toolbar-right">
            <mat-form-field appearance="outline" subscriptSizing="dynamic" class="search-field">
              <mat-icon matPrefix>search</mat-icon>
              <input matInput placeholder="Filter live feed..." [(ngModel)]="feedSearch" />
            </mat-form-field>
          </div>
        </div>

        <!-- Inline Real-Time Session Live Tail Drawer -->
        <mat-card class="live-tail-panel" *ngIf="tailedEvent" data-testid="session-live-tail-panel">
          <div class="tail-header">
            <div class="tail-header-left">
              <span class="tail-status-pill" [class.live]="tailSnapshot?.active">
                <span class="live-inline-dot" *ngIf="tailSnapshot?.active"></span>
                {{ tailSnapshot?.active ? 'LIVE TAIL' : 'SNAPSHOT' }}
              </span>
              <span class="badge peer">{{ tailedEvent.peer === 'local' ? 'Local' : tailedEvent.peer }}</span>
              <span class="badge source">{{ tailSnapshot?.sourceDisplayName || tailedEvent.sourceDisplayName || tailedEvent.source }}</span>
              <strong class="tail-title">{{ tailSnapshot?.title || tailedEvent.title }}</strong>
              <span class="tail-meta" *ngIf="tailSnapshot?.activeReason">{{ tailSnapshot?.activeReason }}</span>
              <span class="tail-meta" *ngIf="tailSnapshot">{{ tailSnapshot.totalTurns }} turns</span>
            </div>
            <div class="tail-header-actions">
              <button mat-stroked-button color="primary" type="button" (click)="openEventInChat(tailedEvent)">
                <mat-icon>open_in_new</mat-icon>
                Open in Web Harness
              </button>
              <button mat-icon-button type="button" (click)="closeLiveTail()" matTooltip="Close live tail">
                <mat-icon>close</mat-icon>
              </button>
            </div>
          </div>

          <div class="tail-error" *ngIf="tailSnapshot?.error">{{ tailSnapshot?.error }}</div>
          <div class="tail-loading" *ngIf="tailLoading && !tailSnapshot">Connecting to live session stream…</div>

          <div class="tail-turns" *ngIf="tailSnapshot && tailSnapshot.turns.length > 0">
            <div
              class="tail-turn"
              *ngFor="let turn of tailSnapshot.turns"
              [class.user-turn]="turn.role === 'user'"
              [class.in-progress-turn]="turn.streaming || turn.inProgress">
              <div class="tail-turn-head">
                <span class="turn-role">{{ turn.role === 'user' ? 'User' : 'Assistant' }}</span>
                <span class="turn-live-tag" *ngIf="turn.streaming || turn.inProgress">streaming…</span>
                <span class="turn-time" *ngIf="turn.timestamp">{{ formatIso(turn.timestamp) }}</span>
              </div>
              <div class="tail-thinking" *ngIf="turn.thinking">
                <mat-icon>psychology</mat-icon>
                <span>{{ trimSnippet(turn.thinking, 280) }}</span>
              </div>
              <div class="tail-tools" *ngIf="turn.toolUses && turn.toolUses.length > 0">
                <span
                  class="tool-chip"
                  *ngFor="let tu of turn.toolUses"
                  [class.running]="tu.status === 'started' || tu.status === 'running'"
                  [class.failed]="tu.ok === false"
                  [matTooltip]="tu.input || tu.preview || tu.error || tu.tool">
                  <mat-icon>{{ tu.ok === false ? 'error_outline' : (tu.status === 'started' || tu.status === 'running' ? 'sync' : 'build') }}</mat-icon>
                  {{ tu.tool }}
                </span>
              </div>
              <div class="tail-content" *ngIf="turn.content">{{ trimSnippet(turn.content, 1200) }}</div>
            </div>
          </div>
          <div class="tail-empty" *ngIf="tailSnapshot && tailSnapshot.turns.length === 0 && !tailSnapshot.error">
            Waiting for session output…
          </div>
        </mat-card>

        <div class="feed-list" *ngIf="visibleFeedEvents.length > 0; else emptyFeed">
          <div
            class="feed-row"
            *ngFor="let ev of visibleFeedEvents; trackBy: trackByEventId"
            [class.status-active]="ev.status === 'ACTIVE'"
            [class.status-blocked]="ev.status === 'BLOCKED'"
            [class.status-concluded]="ev.status === 'CONCLUDED'"
            [class.tailed-row]="isTailing(ev)"
            [attr.data-testid]="eventTestId(ev)">
            <div class="feed-indicator">
              <span class="live-inline-dot" *ngIf="ev.status === 'ACTIVE'"></span>
              <mat-icon class="ind-icon blocked" *ngIf="ev.status === 'BLOCKED'">warning_amber</mat-icon>
              <mat-icon class="ind-icon concluded" *ngIf="ev.status === 'CONCLUDED'">task_alt</mat-icon>
            </div>

            <div class="feed-main">
              <div class="feed-row-top">
                <span class="status-tag" [ngClass]="'st-' + ev.status.toLowerCase()">
                  {{ ev.status === 'ACTIVE' ? 'LIVE' : (ev.status === 'BLOCKED' ? formatBlockedKind(ev.blockedKind) : 'DONE') }}
                </span>
                <span class="feed-title">{{ ev.title }}</span>
                <span class="badge peer">{{ ev.peer === 'local' ? 'Local' : ev.peer }}</span>
                <span class="badge source">{{ ev.sourceDisplayName || ev.source }}</span>
                <span class="badge tool-badge" *ngIf="ev.activeTool">{{ ev.activeTool }}</span>
                <span class="badge proc-badge" *ngIf="ev.runningProcesses && ev.runningProcesses > 0">
                  {{ ev.runningProcesses }} proc{{ ev.runningProcesses === 1 ? '' : 's' }}
                </span>
                <span class="feed-project" *ngIf="ev.projectName">{{ ev.projectName }}</span>
                <span class="live-reason-pill" *ngIf="ev.activeReason">{{ ev.activeReason }}</span>
                <span class="feed-time" [matTooltip]="formatAbsolute(ev.timestampMs)">
                  {{ formatRelative(ev.status === 'BLOCKED' ? (ev.blockedSinceMs || ev.timestampMs) : ev.timestampMs) }}
                </span>
              </div>
              <div class="feed-summary">{{ ev.status === 'BLOCKED' ? (ev.blockedReason || ev.summary) : ev.summary }}</div>
            </div>

            <div class="feed-actions">
              <button
                *ngIf="ev.status === 'BLOCKED'"
                mat-flat-button
                color="primary"
                type="button"
                (click)="openEventInChat(ev)"
                data-testid="unblock-in-chat-btn">
                <mat-icon>chat</mat-icon>
                Unblock
              </button>
              <button
                [attr.data-testid]="ev.status === 'ACTIVE' ? 'live-tail-btn' : null"
                mat-stroked-button
                [color]="isTailing(ev) ? 'primary' : undefined"
                type="button"
                (click)="toggleLiveTail(ev)">
                <mat-icon>{{ isTailing(ev) ? 'visibility_off' : 'sensors' }}</mat-icon>
                {{ isTailing(ev) ? 'Stop' : 'Live Tail' }}
              </button>
              <button
                *ngIf="ev.status !== 'BLOCKED'"
                [attr.data-testid]="ev.status === 'CONCLUDED' ? 'open-concluded-chat-btn' : null"
                mat-stroked-button
                color="primary"
                type="button"
                (click)="openEventInChat(ev)">
                <mat-icon>open_in_new</mat-icon>
                Open
              </button>
              <button
                *ngIf="ev.status === 'BLOCKED'"
                mat-icon-button
                type="button"
                matTooltip="Acknowledge alert"
                (click)="ackEvent(ev)">
                <mat-icon>done</mat-icon>
              </button>
            </div>
          </div>

          <div class="feed-footer" *ngIf="filteredFeedCount > feedLimit">
            <button mat-stroked-button type="button" (click)="feedLimit = feedLimit + 25">
              Show more ({{ filteredFeedCount - feedLimit }} remaining)
            </button>
          </div>
        </div>
        <ng-template #emptyFeed>
          <mat-card class="empty-card">
            <mat-icon>sensors</mat-icon>
            <span>No real-time events match the selected peers and filter yet.</span>
          </mat-card>
        </ng-template>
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
              *ngFor="let item of inboxItems; trackBy: trackByInboxId"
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
                  <span>Peer: <strong>{{ selectedItem.peer === 'local' ? 'Local' : selectedItem.peer }}</strong></span>
                  <span *ngIf="selectedItem.sessionId"> · Chat: <code>{{ selectedItem.sessionId }}</code></span>
                  <span> · {{ formatAbsolute(selectedItem.timestampMs) }}</span>
                  <span *ngIf="selectedItem.workingDirectory"> · {{ selectedItem.workingDirectory }}</span>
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
                data-testid="open-inbox-chat-btn">
                <mat-icon>chat</mat-icon>
                Open &amp; Reply in Web Harness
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

            <div class="reply-box" *ngIf="selectedItem.actionable">
              <mat-form-field appearance="outline" class="reply-field">
                <mat-label>Reply directly to agent / peer</mat-label>
                <textarea
                  matInput
                  rows="2"
                  [(ngModel)]="replyDraft"
                  placeholder="Type a quick response or unblock instruction..."></textarea>
              </mat-form-field>
              <button
                mat-flat-button
                color="accent"
                type="button"
                [disabled]="!replyDraft.trim() || sendingReply"
                (click)="sendReply(selectedItem)">
                <mat-icon>send</mat-icon>
                {{ sendingReply ? 'Sending...' : 'Send Reply' }}
              </button>
            </div>
          </mat-card>

          <ng-template #noSelection>
            <mat-card class="inbox-detail empty-detail">
              <mat-icon>touch_app</mat-icon>
              <span>Select an inbox item to inspect, reply, or jump directly into its chat session.</span>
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
    .feed-section {
      display: flex;
      flex-direction: column;
      gap: 10px;
    }
    .feed-toolbar, .inbox-toolbar {
      display: flex;
      align-items: center;
      justify-content: space-between;
      flex-wrap: wrap;
      gap: 10px;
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
    .live-pulse-dot, .live-inline-dot {
      width: 9px;
      height: 9px;
      border-radius: 50%;
      background: #10b981;
      display: inline-block;
      box-shadow: 0 0 0 3px rgba(16, 185, 129, 0.24);
      flex-shrink: 0;
    }
    .live-pulse-dot.idle {
      background: #9ca3af;
      box-shadow: none;
    }
    .count-badge {
      font-size: 12px;
      font-weight: 600;
      padding: 1px 8px;
      border-radius: 999px;
      background: var(--color-primary-light, #e8f0fe);
      color: var(--color-primary-dark, #1e40af);
    }
    .count-badge.live {
      background: rgba(16, 185, 129, 0.16);
      color: #047857;
    }
    .count-badge.blocked {
      background: rgba(239, 68, 68, 0.14);
      color: #b91c1c;
    }
    .feed-list {
      display: flex;
      flex-direction: column;
      border: 1px solid var(--border-color, #e3e8ee);
      border-radius: 10px;
      background: var(--bg-surface, #ffffff);
      overflow: hidden;
    }
    .feed-row {
      display: flex;
      align-items: center;
      gap: 12px;
      padding: 11px 14px;
      border-bottom: 1px solid var(--border-color, #e3e8ee);
      border-left: 3px solid transparent;
      transition: background 120ms ease;
    }
    .feed-row:last-child { border-bottom: none; }
    .feed-row:hover { background: var(--bg-body, #f8f9fa); }
    .feed-row.status-active { border-left-color: #10b981; }
    .feed-row.status-blocked { border-left-color: #ef4444; background: rgba(239, 68, 68, 0.03); }
    .feed-row.status-concluded { border-left-color: #6366f1; }
    .feed-row.tailed-row {
      background: rgba(37, 99, 235, 0.07);
      border-left-color: var(--color-primary, #2563eb);
    }
    .feed-indicator {
      width: 22px;
      display: flex;
      align-items: center;
      justify-content: center;
      flex-shrink: 0;
    }
    .ind-icon { font-size: 18px; width: 18px; height: 18px; }
    .ind-icon.blocked { color: #ef4444; }
    .ind-icon.concluded { color: #10b981; }
    .feed-main {
      flex: 1;
      min-width: 0;
      display: flex;
      flex-direction: column;
      gap: 4px;
    }
    .feed-row-top {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 6px;
    }
    .status-tag {
      font-size: 10px;
      font-weight: 700;
      letter-spacing: 0.04em;
      padding: 1px 6px;
      border-radius: 4px;
      text-transform: uppercase;
    }
    .status-tag.st-active { background: rgba(16, 185, 129, 0.16); color: #047857; }
    .status-tag.st-blocked { background: rgba(239, 68, 68, 0.16); color: #b91c1c; }
    .status-tag.st-concluded { background: rgba(99, 102, 241, 0.14); color: #4338ca; }
    .feed-title {
      font-weight: 600;
      font-size: 14px;
      color: var(--text-primary, #1a1f36);
      max-width: 380px;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }
    .feed-project {
      font-size: 12px;
      color: var(--text-secondary, #697386);
    }
    .live-reason-pill {
      font-size: 11px;
      font-weight: 600;
      color: #059669;
    }
    .feed-time {
      margin-left: auto;
      font-size: 11px;
      color: var(--text-tertiary, #8792a2);
      white-space: nowrap;
    }
    .feed-summary {
      font-size: 12.5px;
      color: var(--text-secondary, #697386);
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }
    .feed-actions {
      display: flex;
      align-items: center;
      gap: 6px;
      flex-shrink: 0;
    }
    .feed-footer {
      padding: 10px;
      display: flex;
      justify-content: center;
      border-top: 1px solid var(--border-color, #e3e8ee);
    }
    .badge {
      padding: 2px 7px;
      border-radius: 6px;
      font-size: 11px;
      font-weight: 600;
      background: var(--bg-body, #f1f5f9);
      color: var(--text-secondary, #475569);
    }
    .badge.peer {
      background: var(--color-primary-light, #e8f0fe);
      color: var(--color-primary-dark, #1e40af);
    }
    .badge.tool-badge {
      background: rgba(124, 58, 237, 0.14);
      color: #6d28d9;
    }
    .badge.proc-badge {
      background: rgba(14, 165, 233, 0.16);
      color: #0369a1;
    }
    .live-tail-panel {
      padding: 14px 16px;
      border: 1px solid var(--color-primary, #2563eb);
      background: var(--bg-surface, #ffffff);
      display: flex;
      flex-direction: column;
      gap: 12px;
    }
    .tail-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      flex-wrap: wrap;
      gap: 10px;
      padding-bottom: 10px;
      border-bottom: 1px solid var(--border-color, #e3e8ee);
    }
    .tail-header-left {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 8px;
    }
    .tail-header-actions {
      display: flex;
      align-items: center;
      gap: 6px;
    }
    .tail-status-pill {
      display: inline-flex;
      align-items: center;
      gap: 5px;
      padding: 2px 8px;
      border-radius: 999px;
      font-size: 11px;
      font-weight: 700;
      background: rgba(156, 163, 175, 0.2);
      color: var(--text-secondary, #697386);
    }
    .tail-status-pill.live {
      background: rgba(16, 185, 129, 0.16);
      color: #047857;
    }
    .tail-title { font-size: 14px; color: var(--text-primary, #1a1f36); }
    .tail-meta { font-size: 12px; color: var(--text-secondary, #697386); }
    .tail-error {
      padding: 8px 10px;
      border-radius: 6px;
      background: rgba(239, 68, 68, 0.12);
      color: #b91c1c;
      font-size: 13px;
    }
    .tail-loading, .tail-empty { font-size: 13px; color: var(--text-secondary, #697386); padding: 8px 0; }
    .tail-turns {
      display: flex;
      flex-direction: column;
      gap: 10px;
      max-height: 360px;
      overflow-y: auto;
      padding-right: 4px;
    }
    .tail-turn {
      padding: 10px 12px;
      border-radius: 8px;
      border: 1px solid var(--border-color, #e3e8ee);
      background: var(--bg-body, #f8f9fa);
      display: flex;
      flex-direction: column;
      gap: 6px;
    }
    .tail-turn.user-turn { border-left: 3px solid var(--color-primary, #2563eb); }
    .tail-turn.in-progress-turn { border-left: 3px solid #10b981; }
    .tail-turn-head {
      display: flex;
      align-items: center;
      gap: 8px;
      font-size: 11px;
      font-weight: 600;
      color: var(--text-secondary, #697386);
    }
    .turn-role { text-transform: uppercase; letter-spacing: 0.04em; }
    .turn-live-tag { color: #059669; }
    .turn-time { margin-left: auto; font-weight: 400; }
    .tail-thinking {
      display: flex;
      align-items: flex-start;
      gap: 6px;
      font-size: 12px;
      font-style: italic;
      color: var(--text-secondary, #697386);
    }
    .tail-thinking mat-icon { font-size: 15px; width: 15px; height: 15px; flex-shrink: 0; }
    .tail-tools { display: flex; flex-wrap: wrap; gap: 6px; }
    .tool-chip {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      font-size: 11px;
      font-weight: 600;
      padding: 2px 8px;
      border-radius: 999px;
      background: rgba(37, 99, 235, 0.12);
      color: #1d4ed8;
    }
    .tool-chip mat-icon { font-size: 13px; width: 13px; height: 13px; }
    .tool-chip.running { background: rgba(16, 185, 129, 0.16); color: #047857; }
    .tool-chip.failed { background: rgba(239, 68, 68, 0.14); color: #b91c1c; }
    .tail-content {
      font-size: 13px;
      line-height: 1.45;
      color: var(--text-primary, #1a1f36);
      white-space: pre-wrap;
      word-break: break-word;
    }
    .empty-card {
      padding: 18px;
      display: flex;
      align-items: center;
      gap: 10px;
      color: var(--text-secondary, #697386);
      background: var(--bg-surface, #ffffff);
      border: 1px dashed var(--border-color, #d0d7de);
    }
    .inbox-section {
      display: flex;
      flex-direction: column;
      gap: 12px;
    }
    .filter-chips { display: flex; flex-wrap: wrap; gap: 6px; }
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
    .toolbar-right { display: flex; align-items: center; gap: 12px; }
    .search-field { width: 220px; }
    .inbox-split {
      display: grid;
      grid-template-columns: minmax(320px, 460px) 1fr;
      gap: 14px;
      align-items: start;
    }
    @media (max-width: 960px) {
      .inbox-split { grid-template-columns: 1fr; }
      .feed-row { flex-direction: column; align-items: flex-start; }
    }
    .inbox-list {
      display: flex;
      flex-direction: column;
      border: 1px solid var(--border-color, #e3e8ee);
      border-radius: 10px;
      background: var(--bg-surface, #ffffff);
      overflow: hidden;
      max-height: 600px;
      overflow-y: auto;
    }
    .inbox-empty {
      padding: 32px 16px;
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 8px;
      color: var(--text-secondary, #697386);
    }
    .inbox-row {
      padding: 12px 14px;
      border-bottom: 1px solid var(--border-color, #e3e8ee);
      cursor: pointer;
      display: flex;
      flex-direction: column;
      gap: 4px;
    }
    .inbox-row:hover { background: var(--bg-body, #f8f9fa); }
    .inbox-row.selected { background: var(--color-primary-light, #e8f0fe); }
    .inbox-row.unread .row-title { font-weight: 700; }
    .inbox-row.blocked-row { border-left: 3px solid #ef4444; }
    .row-head { display: flex; align-items: center; gap: 6px; }
    .kind-dot { width: 8px; height: 8px; border-radius: 50%; flex-shrink: 0; background: #2563eb; }
    .kind-dot.kind-blocked_agent { background: #ef4444; }
    .kind-dot.kind-concluded_agent { background: #10b981; }
    .kind-dot.kind-reminder_fired { background: #f59e0b; }
    .kind-dot.kind-channel_inbox { background: #8b5cf6; }
    .row-title {
      flex: 1;
      font-size: 13px;
      color: var(--text-primary, #1a1f36);
      white-space: nowrap;
      overflow: hidden;
      text-overflow: ellipsis;
    }
    .row-time { font-size: 11px; color: var(--text-tertiary, #8792a2); }
    .row-meta { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; }
    .row-project { font-size: 11px; color: var(--text-secondary, #697386); }
    .row-preview {
      font-size: 12px;
      color: var(--text-secondary, #697386);
      display: -webkit-box;
      -webkit-line-clamp: 2;
      -webkit-box-orient: vertical;
      overflow: hidden;
    }
    .inbox-detail {
      padding: 18px;
      border: 1px solid var(--border-color, #e3e8ee);
      background: var(--bg-surface, #ffffff);
      display: flex;
      flex-direction: column;
      gap: 14px;
    }
    .empty-detail {
      align-items: center;
      justify-content: center;
      min-height: 220px;
      color: var(--text-secondary, #697386);
    }
    .detail-badges { display: flex; gap: 6px; flex-wrap: wrap; margin-bottom: 6px; }
    .detail-header h3 { margin: 0 0 4px; font-size: 17px; font-weight: 600; }
    .detail-sub { font-size: 12px; color: var(--text-secondary, #697386); }
    .detail-body {
      font-size: 14px;
      line-height: 1.55;
      color: var(--text-primary, #1a1f36);
      white-space: pre-wrap;
      padding: 12px;
      border-radius: 8px;
      background: var(--bg-body, #f8f9fa);
    }
    .detail-actions { display: flex; flex-wrap: wrap; gap: 8px; }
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
  activeAgents: AgentEvent[] = [];
  blockedAgents: AgentEvent[] = [];
  concludedAgents: AgentEvent[] = [];
  inboxItems: InboxItem[] = [];
  selectedItem: InboxItem | null = null;
  tailedEvent: AgentEvent | null = null;
  tailSnapshot: SessionTailSnapshot | null = null;
  tailLoading = false;

  feedFilter: 'ALL' | 'ACTIVE' | 'BLOCKED' | 'CONCLUDED' = 'ALL';
  feedSearch = '';
  feedLimit = 20;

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
  private tailSub: Subscription | null = null;

  constructor(
    private readonly kourier: KourierService,
    private readonly snackBar: MatSnackBar
  ) {}

  get allFeedEvents(): AgentEvent[] {
    const merged = [...this.activeAgents, ...this.blockedAgents, ...this.concludedAgents];
    merged.sort((a, b) => (b.timestampMs || 0) - (a.timestampMs || 0));
    return merged;
  }

  get filteredFeedEvents(): AgentEvent[] {
    let list = this.allFeedEvents;
    if (this.feedFilter !== 'ALL') {
      list = list.filter(e => e.status === this.feedFilter);
    }
    const q = this.feedSearch.trim().toLowerCase();
    if (q) {
      list = list.filter(e =>
        (e.title || '').toLowerCase().includes(q)
        || (e.summary || '').toLowerCase().includes(q)
        || (e.projectName || '').toLowerCase().includes(q)
        || (e.peer || '').toLowerCase().includes(q)
        || (e.sourceDisplayName || e.source || '').toLowerCase().includes(q)
      );
    }
    return list;
  }

  get filteredFeedCount(): number {
    return this.filteredFeedEvents.length;
  }

  get visibleFeedEvents(): AgentEvent[] {
    return this.filteredFeedEvents.slice(0, this.feedLimit);
  }

  ngOnInit(): void {
    this.kourier.connectLiveStream();
    this.subs.push(
      this.kourier.selectedPeers$.subscribe(peers => {
        this.selectedPeers = peers;
        this.loadAll(false, false);
      }),
      this.kourier.liveConnected$.subscribe(ok => (this.liveConnected = ok)),
      this.kourier.liveUpdates$.subscribe(() => this.loadAll(false, true))
    );
  }

  ngOnDestroy(): void {
    this.closeLiveTail();
    this.subs.forEach(s => s.unsubscribe());
  }

  trackByEventId(_idx: number, ev: AgentEvent): string {
    return ev.eventId;
  }

  trackByInboxId(_idx: number, item: InboxItem): string {
    return item.id;
  }

  eventTestId(ev: AgentEvent): string {
    if (ev.status === 'ACTIVE') return 'active-agent-card';
    if (ev.status === 'BLOCKED') return 'blocked-agent-card';
    return 'concluded-agent-card';
  }

  loadAll(forceRefresh: boolean, silent = false): void {
    if (!silent) {
      this.loading = true;
    }
    this.kourier.getOverview(this.selectedPeers, forceRefresh).subscribe({
      next: (snap: OverviewSnapshot) => {
        this.peers = snap.peers || [];
        this.kourier.updatePeers(this.peers);
        this.activeAgents = snap.activeAgents || [];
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

  isTailing(ev: AgentEvent): boolean {
    return !!this.tailedEvent
      && this.tailedEvent.peer === ev.peer
      && this.tailedEvent.source === ev.source
      && this.tailedEvent.sessionId === ev.sessionId;
  }

  toggleLiveTail(ev: AgentEvent): void {
    if (this.isTailing(ev)) {
      this.closeLiveTail();
      return;
    }
    this.closeLiveTail();
    this.tailedEvent = ev;
    this.tailSnapshot = null;
    this.tailLoading = true;
    this.tailSub = this.kourier.streamSessionTail(ev.peer, ev.source, ev.sessionId, 20).subscribe({
      next: snap => {
        this.tailSnapshot = snap;
        this.tailLoading = false;
      },
      error: () => {
        this.tailLoading = false;
      }
    });
  }

  closeLiveTail(): void {
    if (this.tailSub) {
      this.tailSub.unsubscribe();
      this.tailSub = null;
    }
    this.tailedEvent = null;
    this.tailSnapshot = null;
    this.tailLoading = false;
  }

  trimSnippet(text: string | null | undefined, maxLen: number): string {
    if (!text) return '';
    const trimmed = text.trim();
    return trimmed.length > maxLen ? trimmed.slice(0, maxLen) + '…' : trimmed;
  }

  formatIso(iso: string | null | undefined): string {
    if (!iso) return '';
    const d = new Date(iso);
    return isNaN(d.getTime()) ? '' : d.toLocaleTimeString();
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

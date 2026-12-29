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
import { MatAutocompleteModule } from '@angular/material/autocomplete';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatSelectModule } from '@angular/material/select';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Subscription } from 'rxjs';
import {
  ChatPickerOption,
  KourierService,
  ModelCatalogResponse,
  ModelOption,
  PeerHealthSummary,
  ScheduleActionMode,
  ScheduleItem,
  ScheduleKind,
  ScheduleRunRecord,
  ScheduleType
} from '../../services/kourier.service';
import { PeerFilterBarComponent } from '../peer-filter-bar/peer-filter-bar.component';
import { ChatPickerSelection, ChatSessionPickerComponent } from '../chat-session-picker/chat-session-picker.component';

@Component({
  selector: 'app-kourier-schedules-page',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatAutocompleteModule,
    MatButtonModule,
    MatCardModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatSelectModule,
    MatSnackBarModule,
    MatTooltipModule,
    PeerFilterBarComponent,
    ChatSessionPickerComponent
  ],
  template: `
    <app-peer-filter-bar
      [peers]="peers"
      [selectedPeers]="selectedPeers"
      [liveConnected]="liveConnected"
      [loading]="loading"
      (refreshClicked)="loadAll(true)">
    </app-peer-filter-bar>

    <div class="schedules-page" data-testid="kourier-schedules-page">
      <div class="schedules-grid">
        <!-- Schedule & Reminder Editor -->
        <mat-card class="editor-card">
          <h3>{{ editingId ? 'Edit Schedule' : 'Create Reminder or Recurring Task' }}</h3>
          <mat-form-field appearance="outline" class="full-width">
            <mat-label>Title</mat-label>
            <input matInput [(ngModel)]="form.title" placeholder="e.g., Hourly CI health check" />
          </mat-form-field>

          <div class="two-col">
            <mat-form-field appearance="outline">
              <mat-label>Kind</mat-label>
              <mat-select [(ngModel)]="form.kind" (selectionChange)="onKindChanged()">
                <mat-option value="REMINDER">Reminder</mat-option>
                <mat-option value="RECURRING_TASK">Recurring Task</mat-option>
              </mat-select>
            </mat-form-field>
            <mat-form-field appearance="outline">
              <mat-label>Schedule Type</mat-label>
              <mat-select [(ngModel)]="form.scheduleType">
                <mat-option value="ONCE">One-time</mat-option>
                <mat-option value="INTERVAL">Interval (5m, 2h, 1d)</mat-option>
                <mat-option value="CRON">Cron (5-field)</mat-option>
              </mat-select>
            </mat-form-field>
          </div>

          <mat-form-field appearance="outline" class="full-width" *ngIf="form.scheduleType === 'ONCE'">
            <mat-label>Due Date &amp; Time</mat-label>
            <input matInput type="datetime-local" [(ngModel)]="dueLocal" />
          </mat-form-field>

          <mat-form-field appearance="outline" class="full-width" *ngIf="form.scheduleType !== 'ONCE'">
            <mat-label>{{ form.scheduleType === 'CRON' ? '5-Field Cron Expression' : 'Interval (e.g. 15m, 2h)' }}</mat-label>
            <input matInput [(ngModel)]="form.schedule" [placeholder]="form.scheduleType === 'CRON' ? '0 9 * * 1-5' : '15m'" />
          </mat-form-field>

          <div class="two-col">
            <mat-form-field appearance="outline">
              <mat-label>Run on Peer</mat-label>
              <mat-select [(ngModel)]="form.targetPeer">
                <mat-option value="local">Local (this host)</mat-option>
                <mat-option *ngFor="let p of remotePeers" [value]="p.peer">
                  {{ p.peer }} ({{ p.reachable ? 'online' : 'offline' }})
                </mat-option>
              </mat-select>
            </mat-form-field>
            <mat-form-field appearance="outline">
              <mat-label>Delivery Mode</mat-label>
              <mat-select [(ngModel)]="form.actionMode">
                <mat-option value="RUN_PROMPT">Wake Up &amp; Run Prompt in Chat</mat-option>
                <mat-option value="NOTIFY_INBOX">Notify Inbox + Log to Chat Only</mat-option>
              </mat-select>
            </mat-form-field>
          </div>

          <mat-form-field appearance="outline" class="full-width">
            <mat-label>Model (optional — blank uses host default)</mat-label>
            <input
              matInput
              [(ngModel)]="form.model"
              [matAutocomplete]="schedModelAuto"
              [placeholder]="modelPlaceholder" />
            <mat-autocomplete #schedModelAuto="matAutocomplete" (optionSelected)="onModelSelected($event.option.value)">
              <mat-option value="">Host default ({{ modelCatalog?.defaultModel || 'configured default' }})</mat-option>
              <mat-option *ngFor="let m of filteredModels(form.model || '')" [value]="m.id">
                {{ m.label }}
              </mat-option>
            </mat-autocomplete>
          </mat-form-field>

          <div class="two-col">
            <mat-form-field appearance="outline">
              <mat-label>Provider</mat-label>
              <mat-select [(ngModel)]="form.provider">
                <mat-option value="">Auto ({{ modelCatalog?.defaultProvider || 'host default' }})</mat-option>
                <mat-option *ngFor="let prov of availableProviders" [value]="prov">{{ prov }}</mat-option>
              </mat-select>
            </mat-form-field>
            <mat-form-field appearance="outline">
              <mat-label>Agent</mat-label>
              <mat-select [(ngModel)]="form.agent">
                <mat-option value="">Default ({{ modelCatalog?.defaultAgent || 'coder' }})</mat-option>
                <mat-option *ngFor="let ag of availableAgents" [value]="ag">{{ ag }}</mat-option>
              </mat-select>
            </mat-form-field>
          </div>

          <mat-form-field appearance="outline" class="full-width">
            <mat-label>Prompt / Reminder Body</mat-label>
            <textarea matInput rows="3" [(ngModel)]="form.prompt" placeholder="Message or slash command..."></textarea>
          </mat-form-field>

          <app-chat-session-picker
            [chats]="chats"
            [selectedSessionId]="form.targetSessionId"
            [targetPeer]="form.targetPeer"
            (selectionChange)="onChatPicked($event)">
          </app-chat-session-picker>

          <mat-form-field appearance="outline" class="full-width">
            <mat-label>Working Directory (auto-filled from chat, optional)</mat-label>
            <input matInput [(ngModel)]="form.workingDirectory" placeholder="/path/to/project" />
          </mat-form-field>

          <div class="form-actions">
            <button mat-flat-button color="primary" type="button" [disabled]="saving" (click)="save()">
              <mat-icon>save</mat-icon>
              {{ saving ? 'Saving...' : (editingId ? 'Update' : 'Create') }}
            </button>
            <button *ngIf="editingId" mat-stroked-button type="button" (click)="resetForm()">Cancel</button>
          </div>
        </mat-card>

        <!-- Active Schedules & Recent Runs -->
        <div class="list-column">
          <div class="section-title">
            <mat-icon>schedule</mat-icon>
            <h2>Scheduled Tasks &amp; Reminders ({{ schedules.length }})</h2>
          </div>

          <mat-card class="empty-card" *ngIf="schedules.length === 0">
            No reminders or recurring tasks configured yet.
          </mat-card>

          <mat-card class="schedule-card" *ngFor="let s of schedules" data-testid="schedule-item-card">
            <div class="sched-top">
              <span class="badge peer">{{ s.targetPeer === 'local' ? 'Local' : s.targetPeer }}</span>
              <span class="badge">{{ s.kind === 'REMINDER' ? 'Reminder' : 'Recurring' }}</span>
              <span class="badge status" [ngClass]="'st-' + (s.status || 'ACTIVE').toLowerCase()">{{ s.status || 'ACTIVE' }}</span>
              <span class="badge" *ngIf="s.sourceStore === 'scheduled-loop'">Project /loop</span>
              <span class="badge" *ngIf="s.sourceStore === 'session-loop'">Chat /loop</span>
              <span class="badge" *ngIf="s.sourceStore === 'broadcast-loop'">Broadcast /loop</span>
              <span class="badge" *ngIf="s.targetSessionId?.startsWith('kourier-')">Dedicated Chat</span>
              <span class="badge" *ngIf="s.model">{{ s.model }}</span>
              <span class="badge" *ngIf="!s.model && s.provider">{{ s.provider }}</span>
              <span class="sched-expr">{{ s.scheduleType === 'ONCE' ? formatTime(s.dueAt) : s.schedule }}</span>
            </div>
            <div class="sched-title">{{ s.title }}</div>
            <div class="sched-prompt" *ngIf="s.prompt">{{ s.prompt }}</div>
            <div class="sched-meta">
              <span *ngIf="chatLabelFor(s)">Chat: {{ chatLabelFor(s) }} · </span>
              <span *ngIf="s.nextFireAt">Next: {{ formatTime(s.nextFireAt) }}</span>
              <span *ngIf="s.lastFiredAt"> · Last: {{ formatTime(s.lastFiredAt) }} ({{ s.fireCount || 0 }} runs)</span>
            </div>
            <div class="sched-actions">
              <button mat-stroked-button type="button" (click)="runNow(s)">
                <mat-icon>play_arrow</mat-icon>
                Run Now
              </button>
              <button mat-stroked-button type="button" *ngIf="s.status === 'ACTIVE'" (click)="action(s, 'pause')">
                <mat-icon>pause</mat-icon>
                Pause
              </button>
              <button mat-stroked-button type="button" *ngIf="s.status === 'PAUSED'" (click)="action(s, 'resume')">
                <mat-icon>play_circle</mat-icon>
                Resume
              </button>
              <button mat-stroked-button type="button" (click)="edit(s)">
                <mat-icon>edit</mat-icon>
                Edit
              </button>
              <button mat-stroked-button color="primary" type="button" *ngIf="s.lastResultSessionId || s.targetSessionId" (click)="openScheduleChat(s)">
                <mat-icon>chat</mat-icon>
                Open Chat
              </button>
              <button mat-icon-button color="warn" type="button" matTooltip="Delete" (click)="action(s, 'delete')">
                <mat-icon>delete</mat-icon>
              </button>
            </div>
          </mat-card>

          <div class="section-title runs-heading" *ngIf="runs.length > 0">
            <mat-icon>history</mat-icon>
            <h2>Recent Executions</h2>
          </div>
          <mat-card class="run-card" *ngFor="let r of runs.slice(0, 10)">
            <div class="run-top">
              <strong>{{ r.scheduleTitle }}</strong>
              <span class="badge peer">{{ r.peer === 'local' ? 'Local' : r.peer }}</span>
              <span class="badge">{{ r.status }}</span>
              <span class="run-time">{{ formatMs(r.firedAtMs) }}</span>
            </div>
            <div class="run-summary">{{ r.error || r.summary }}</div>
            <button *ngIf="r.sessionId" mat-button color="primary" type="button" (click)="openRunChat(r)">
              <mat-icon>open_in_new</mat-icon>
              Open Session
            </button>
          </mat-card>
        </div>
      </div>
    </div>
  `,
  styles: [`
    .schedules-page {
      padding: 16px;
      background: var(--bg-body, #f8f9fa);
      min-height: calc(100vh - 115px);
    }
    .schedules-grid {
      display: grid;
      grid-template-columns: minmax(320px, 420px) 1fr;
      gap: 20px;
      align-items: start;
    }
    @media (max-width: 960px) {
      .schedules-grid { grid-template-columns: 1fr; }
    }
    .editor-card {
      padding: 18px;
      display: flex;
      flex-direction: column;
      gap: 10px;
      border: 1px solid var(--border-color, #e3e8ee);
      background: var(--bg-surface, #ffffff);
      position: sticky;
      top: 12px;
    }
    .editor-card h3 { margin: 0 0 4px; font-size: 16px; font-weight: 600; }
    .two-col { display: grid; grid-template-columns: 1fr 1fr; gap: 8px; }
    .full-width { width: 100%; }
    .form-actions { display: flex; gap: 8px; }
    .list-column { display: flex; flex-direction: column; gap: 12px; }
    .section-title {
      display: inline-flex;
      align-items: center;
      gap: 8px;
    }
    .section-title h2 { margin: 0; font-size: 16px; font-weight: 600; }
    .runs-heading { margin-top: 10px; }
    .schedule-card, .run-card, .empty-card {
      padding: 14px;
      border: 1px solid var(--border-color, #e3e8ee);
      background: var(--bg-surface, #ffffff);
      display: flex;
      flex-direction: column;
      gap: 6px;
    }
    .sched-top, .run-top { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; }
    .sched-expr, .run-time { margin-left: auto; font-size: 12px; font-family: var(--font-family-monospace, monospace); color: var(--text-secondary, #697386); }
    .sched-title { font-weight: 600; font-size: 15px; color: var(--text-primary, #1a1f36); }
    .sched-prompt, .run-summary { font-size: 13px; color: var(--text-secondary, #697386); }
    .sched-meta { font-size: 12px; color: var(--text-tertiary, #8792a2); }
    .sched-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; padding-top: 4px; }
    .badge { padding: 2px 7px; border-radius: 6px; font-size: 11px; font-weight: 600; background: var(--bg-body, #f1f5f9); }
    .badge.peer { background: var(--color-primary-light, #e8f0fe); color: var(--color-primary-dark, #1e40af); }
    .badge.st-active { background: rgba(16, 185, 129, 0.15); color: #047857; }
    .badge.st-paused { background: rgba(245, 158, 11, 0.16); color: #92400e; }
    .badge.st-completed { background: rgba(99, 102, 241, 0.14); color: #3730a3; }
    .badge.st-failed { background: rgba(239, 68, 68, 0.15); color: #b91c1c; }
  `]
})
export class SchedulesPageComponent implements OnInit, OnDestroy {
  peers: PeerHealthSummary[] = [];
  selectedPeers: string[] = [];
  liveConnected = false;
  loading = false;
  saving = false;

  schedules: ScheduleItem[] = [];
  runs: ScheduleRunRecord[] = [];
  chats: ChatPickerOption[] = [];
  modelCatalog: ModelCatalogResponse | null = null;
  editingId: string | null = null;
  editingOriginalPeer: string | null = null;
  dueLocal = '';

  form: ScheduleItem = this.blankForm();
  private readonly subs: Subscription[] = [];

  constructor(
    private readonly kourier: KourierService,
    private readonly snackBar: MatSnackBar
  ) {}

  get remotePeers(): PeerHealthSummary[] {
    return this.peers.filter(p => !p.local);
  }

  get availableProviders(): string[] {
    return this.modelCatalog?.providers || ['anthropic', 'openai', 'gemini', 'kompile-local', 'peer'];
  }

  get availableAgents(): string[] {
    return this.modelCatalog?.agents || ['coder', 'researcher', 'architect', 'reviewer'];
  }

  get modelPlaceholder(): string {
    return this.modelCatalog?.defaultModel
      ? `Host default: ${this.modelCatalog.defaultModel}`
      : 'e.g. claude-haiku-4-5, gemini-4-neon-high';
  }

  filteredModels(query: string): ModelOption[] {
    const all = this.modelCatalog?.models || [];
    const q = (query || '').trim().toLowerCase();
    if (!q) return all;
    return all.filter(m =>
      m.id.toLowerCase().includes(q)
      || m.label.toLowerCase().includes(q)
      || (m.provider || '').toLowerCase().includes(q)
      || (m.peer || '').toLowerCase().includes(q)
    );
  }

  onModelSelected(modelId: string): void {
    const match = (this.modelCatalog?.models || []).find(m => m.id === modelId);
    if (match?.provider) {
      this.form.provider = match.provider;
    } else if (!modelId) {
      this.form.provider = '';
    }
  }

  onChatPicked(sel: ChatPickerSelection): void {
    this.form.targetSessionId = sel.sessionId || '';
    if (sel.workingDirectory) {
      this.form.workingDirectory = sel.workingDirectory;
    }
    if (sel.peer) {
      this.form.targetPeer = sel.peer;
    }
  }

  chatLabelFor(s: ScheduleItem): string {
    const sid = s.targetSessionId || s.lastResultSessionId;
    if (!sid) return '';
    if (sid.startsWith('kourier-')) return `${s.title} (dedicated chat)`;
    const found = this.chats.find(c => c.sessionId === sid);
    if (found) return found.title;
    if (s.lastOutcomeSummary?.startsWith('Chat: ')) {
      return s.lastOutcomeSummary.slice(6);
    }
    return sid.slice(0, 8) + '…';
  }

  ngOnInit(): void {
    this.kourier.connectLiveStream();
    this.resetForm();
    this.subs.push(
      this.kourier.peers$.subscribe(p => (this.peers = p)),
      this.kourier.selectedPeers$.subscribe(p => {
        this.selectedPeers = p;
        this.loadAll(false);
      }),
      this.kourier.liveConnected$.subscribe(ok => (this.liveConnected = ok)),
      this.kourier.liveUpdates$.subscribe(() => this.loadAll(false))
    );
    this.kourier.getPeers(false).subscribe(p => this.kourier.updatePeers(p));
    this.kourier.getModels().subscribe({
      next: catalog => (this.modelCatalog = catalog),
      error: () => {}
    });
  }

  ngOnDestroy(): void {
    this.subs.forEach(s => s.unsubscribe());
  }

  loadAll(refreshPeers: boolean): void {
    this.loading = true;
    if (refreshPeers) {
      this.kourier.getPeers(true).subscribe(p => this.kourier.updatePeers(p));
    }
    this.kourier.getSchedules(this.selectedPeers).subscribe({
      next: list => {
        this.schedules = list || [];
        this.loading = false;
      },
      error: () => (this.loading = false)
    });
    this.kourier.getRuns(this.selectedPeers, 50).subscribe(r => (this.runs = r || []));
    this.kourier.getChats(this.selectedPeers).subscribe(c => (this.chats = c || []));
  }

  save(): void {
    if (!this.form.title.trim()) {
      this.snackBar.open('Title is required.', 'OK', { duration: 2500 });
      return;
    }
    this.saving = true;
    const nextPeer = this.form.targetPeer || 'local';
    const previousPeer = this.editingId && this.editingOriginalPeer && this.editingOriginalPeer !== nextPeer
      ? this.editingOriginalPeer
      : null;
    const payload: ScheduleItem = {
      ...this.form,
      id: this.editingId,
      targetPeer: nextPeer,
      dueAt: this.form.scheduleType === 'ONCE' && this.dueLocal ? new Date(this.dueLocal).toISOString() : null,
      schedule: this.form.scheduleType !== 'ONCE' ? (this.form.schedule || '').trim() : null,
      provider: (this.form.provider || '').trim() || null,
      model: (this.form.model || '').trim() || null,
      agent: (this.form.agent || '').trim() || null
    };
    this.kourier.upsertSchedule(payload, previousPeer).subscribe({
      next: () => {
        this.saving = false;
        this.snackBar.open('Schedule saved.', 'OK', { duration: 2500 });
        this.resetForm();
        this.loadAll(false);
      },
      error: err => {
        this.saving = false;
        this.snackBar.open(err?.error?.error || 'Failed to save schedule.', 'Dismiss', { duration: 4000 });
      }
    });
  }

  edit(s: ScheduleItem): void {
    this.editingId = s.id || null;
    this.editingOriginalPeer = s.targetPeer || 'local';
    this.form = {
      ...s,
      provider: s.provider || '',
      model: s.model || '',
      agent: s.agent || ''
    };
    this.dueLocal = s.dueAt ? this.toDatetimeLocal(new Date(s.dueAt)) : '';
  }

  action(s: ScheduleItem, act: 'pause' | 'resume' | 'delete'): void {
    if (!s.id) return;
    this.kourier.scheduleAction(s.id, s.targetPeer || 'local', act).subscribe({
      next: () => {
        this.snackBar.open(`Schedule ${act}d.`, 'OK', { duration: 2000 });
        this.loadAll(false);
      },
      error: () => this.snackBar.open(`Failed to ${act} schedule.`, 'Dismiss', { duration: 3500 })
    });
  }

  runNow(s: ScheduleItem): void {
    if (!s.id) return;
    this.kourier.scheduleAction(s.id, s.targetPeer || 'local', 'run-now').subscribe({
      next: () => {
        this.snackBar.open(`Triggered "${s.title}".`, 'OK', { duration: 2500 });
        this.loadAll(false);
      },
      error: () => this.snackBar.open('Failed to trigger schedule.', 'Dismiss', { duration: 3500 })
    });
  }

  openScheduleChat(s: ScheduleItem): void {
    this.kourier.openInWebHarness({
      peer: s.targetPeer || 'local',
      source: 'kompile',
      sessionId: s.lastResultSessionId || s.targetSessionId,
      workingDirectory: s.workingDirectory,
      title: s.title
    });
  }

  openRunChat(r: ScheduleRunRecord): void {
    this.kourier.openInWebHarness({
      peer: r.peer || 'local',
      source: 'kompile',
      sessionId: r.sessionId,
      workingDirectory: r.workingDirectory,
      title: r.scheduleTitle
    });
  }

  resetForm(): void {
    this.editingId = null;
    this.form = this.blankForm();
    this.dueLocal = this.toDatetimeLocal(new Date(Date.now() + 3_600_000));
  }

  formatTime(iso?: string | null): string {
    return iso ? new Date(iso).toLocaleString() : '';
  }

  formatMs(ms: number): string {
    return ms ? new Date(ms).toLocaleString() : '';
  }

  onKindChanged(): void {
    if (this.editingId) return;
    if (this.form.kind === 'RECURRING_TASK') {
      this.form.actionMode = 'RUN_PROMPT';
      if (this.form.scheduleType === 'ONCE') {
        this.form.scheduleType = 'CRON';
      }
    }
  }

  private blankForm(): ScheduleItem {
    return {
      title: '',
      kind: 'REMINDER' as ScheduleKind,
      scheduleType: 'ONCE' as ScheduleType,
      schedule: '0 9 * * *',
      targetPeer: 'local',
      actionMode: 'NOTIFY_INBOX' as ScheduleActionMode,
      prompt: '',
      workingDirectory: '',
      targetSessionId: '',
      provider: '',
      model: '',
      agent: ''
    };
  }

  private toDatetimeLocal(d: Date): string {
    const pad = (n: number) => String(n).padStart(2, '0');
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
  }
}

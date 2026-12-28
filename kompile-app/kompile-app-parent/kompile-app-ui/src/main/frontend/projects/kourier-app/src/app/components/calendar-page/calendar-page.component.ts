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
  CalendarEntry,
  KourierService,
  PeerHealthSummary,
  ScheduleActionMode,
  ScheduleKind,
  ScheduleType
} from '../../services/kourier.service';
import { PeerFilterBarComponent } from '../peer-filter-bar/peer-filter-bar.component';

interface CalendarDayCell {
  date: Date;
  inCurrentMonth: boolean;
  isToday: boolean;
  entries: CalendarEntry[];
}

@Component({
  selector: 'app-kourier-calendar-page',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatButtonModule,
    MatCardModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatSelectModule,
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
      (refreshClicked)="loadCalendar(true)">
    </app-peer-filter-bar>

    <div class="calendar-page" data-testid="kourier-calendar-page">
      <div class="calendar-header">
        <div class="month-nav">
          <button mat-icon-button type="button" (click)="shiftMonth(-1)" matTooltip="Previous month">
            <mat-icon>chevron_left</mat-icon>
          </button>
          <h2>{{ monthLabel }}</h2>
          <button mat-icon-button type="button" (click)="shiftMonth(1)" matTooltip="Next month">
            <mat-icon>chevron_right</mat-icon>
          </button>
          <button mat-stroked-button type="button" (click)="goToday()">Today</button>
        </div>

        <div class="header-actions">
          <div class="legend">
            <span class="leg"><i class="dot reminder"></i>Reminder</span>
            <span class="leg"><i class="dot recurring"></i>Recurring Task</span>
            <span class="leg"><i class="dot concluded"></i>Agent Concluded</span>
            <span class="leg"><i class="dot blocked"></i>Agent Blocked</span>
          </div>
          <button mat-stroked-button type="button" (click)="viewMode = viewMode === 'month' ? 'agenda' : 'month'">
            <mat-icon>{{ viewMode === 'month' ? 'view_agenda' : 'calendar_month' }}</mat-icon>
            {{ viewMode === 'month' ? 'Agenda View' : 'Month View' }}
          </button>
          <button mat-flat-button color="primary" type="button" (click)="openQuickCreate(null)">
            <mat-icon>add_alarm</mat-icon>
            Add Reminder / Task
          </button>
        </div>
      </div>

      <div class="calendar-layout">
        <!-- Month Grid -->
        <div class="month-grid-wrap" *ngIf="viewMode === 'month'">
          <div class="weekday-row">
            <div *ngFor="let d of weekdays" class="weekday">{{ d }}</div>
          </div>
          <div class="days-grid">
            <div
              *ngFor="let cell of dayCells"
              class="day-cell"
              [class.other-month]="!cell.inCurrentMonth"
              [class.today]="cell.isToday"
              (click)="openQuickCreate(cell.date)">
              <div class="day-number">{{ cell.date.getDate() }}</div>
              <div class="day-events">
                <button
                  *ngFor="let ev of cell.entries.slice(0, 4)"
                  type="button"
                  class="event-pill"
                  [ngClass]="pillClass(ev)"
                  [matTooltip]="ev.title + ' (' + ev.peer + ')'"
                  (click)="selectEntry(ev, $event)">
                  <span class="ev-time">{{ formatShortTime(ev.startMs) }}</span>
                  <span class="ev-title">{{ ev.title }}</span>
                </button>
                <div class="more-count" *ngIf="cell.entries.length > 4">
                  +{{ cell.entries.length - 4 }} more
                </div>
              </div>
            </div>
          </div>
        </div>

        <!-- Agenda List -->
        <div class="agenda-list" *ngIf="viewMode === 'agenda'">
          <mat-card class="agenda-empty" *ngIf="entries.length === 0">
            No scheduled reminders, recurring tasks, or agent events in this range.
          </mat-card>
          <mat-card
            *ngFor="let ev of entries"
            class="agenda-item"
            [ngClass]="pillClass(ev)"
            (click)="selectEntry(ev)">
            <div class="agenda-top">
              <strong>{{ ev.title }}</strong>
              <span class="badge peer">{{ ev.peer === 'local' ? 'Local' : ev.peer }}</span>
              <span class="badge">{{ ev.kind.replace('_', ' ') }}</span>
              <span class="agenda-time">{{ formatFullTime(ev.startMs) }}</span>
            </div>
            <div class="agenda-summary">{{ ev.summary }}</div>
          </mat-card>
        </div>

        <!-- Side Inspector / Quick Create -->
        <div class="side-panel">
          <mat-card *ngIf="selectedEntry" class="inspector-card" data-testid="calendar-event-inspector">
            <div class="panel-header">
              <h3>{{ selectedEntry.title }}</h3>
              <button mat-icon-button type="button" (click)="selectedEntry = null">
                <mat-icon>close</mat-icon>
              </button>
            </div>
            <div class="meta-row">
              <span class="badge peer">{{ selectedEntry.peer === 'local' ? 'Local' : selectedEntry.peer }}</span>
              <span class="badge">{{ selectedEntry.kind.replace('_', ' ') }}</span>
              <span class="badge" *ngIf="selectedEntry.projected">Scheduled</span>
            </div>
            <div class="time-line">{{ formatFullTime(selectedEntry.startMs) }}</div>
            <p class="summary-text">{{ selectedEntry.blockedReason || selectedEntry.summary }}</p>
            <div class="inspector-actions">
              <button
                *ngIf="selectedEntry.sessionId"
                mat-flat-button
                color="primary"
                type="button"
                (click)="openEntryInChat(selectedEntry)"
                data-testid="calendar-open-chat-btn">
                <mat-icon>chat</mat-icon>
                Open in Web Harness
              </button>
            </div>
          </mat-card>

          <mat-card *ngIf="showCreateForm" class="create-card" data-testid="calendar-create-form">
            <div class="panel-header">
              <h3>New Reminder / Recurring Task</h3>
              <button mat-icon-button type="button" (click)="showCreateForm = false">
                <mat-icon>close</mat-icon>
              </button>
            </div>
            <mat-form-field appearance="outline" class="full-width">
              <mat-label>Title</mat-label>
              <input matInput [(ngModel)]="draftTitle" placeholder="e.g., Check nightly benchmark results" />
            </mat-form-field>
            <div class="two-col">
              <mat-form-field appearance="outline">
                <mat-label>Kind</mat-label>
                <mat-select [(ngModel)]="draftKind">
                  <mat-option value="REMINDER">Reminder</mat-option>
                  <mat-option value="RECURRING_TASK">Recurring Task</mat-option>
                </mat-select>
              </mat-form-field>
              <mat-form-field appearance="outline">
                <mat-label>Schedule Type</mat-label>
                <mat-select [(ngModel)]="draftScheduleType">
                  <mat-option value="ONCE">One-time</mat-option>
                  <mat-option value="INTERVAL">Interval (e.g. 30m, 2h)</mat-option>
                  <mat-option value="CRON">Cron (5-field)</mat-option>
                </mat-select>
              </mat-form-field>
            </div>
            <mat-form-field appearance="outline" class="full-width" *ngIf="draftScheduleType === 'ONCE'">
              <mat-label>Date &amp; Time</mat-label>
              <input matInput type="datetime-local" [(ngModel)]="draftDueLocal" />
            </mat-form-field>
            <mat-form-field appearance="outline" class="full-width" *ngIf="draftScheduleType !== 'ONCE'">
              <mat-label>{{ draftScheduleType === 'CRON' ? 'Cron Expression' : 'Interval' }}</mat-label>
              <input matInput [(ngModel)]="draftScheduleExpr" [placeholder]="draftScheduleType === 'CRON' ? '0 9 * * 1-5' : '30m'" />
            </mat-form-field>
            <div class="two-col">
              <mat-form-field appearance="outline">
                <mat-label>Target Peer</mat-label>
                <mat-select [(ngModel)]="draftPeer">
                  <mat-option value="local">Local</mat-option>
                  <mat-option *ngFor="let p of remotePeers" [value]="p.peer">{{ p.peer }}</mat-option>
                </mat-select>
              </mat-form-field>
              <mat-form-field appearance="outline">
                <mat-label>Action</mat-label>
                <mat-select [(ngModel)]="draftActionMode">
                  <mat-option value="NOTIFY_INBOX">Inbox Notification</mat-option>
                  <mat-option value="RUN_PROMPT">Run Prompt</mat-option>
                </mat-select>
              </mat-form-field>
            </div>
            <mat-form-field appearance="outline" class="full-width">
              <mat-label>Note / Prompt</mat-label>
              <textarea matInput rows="2" [(ngModel)]="draftPrompt" placeholder="Optional details or agent prompt..."></textarea>
            </mat-form-field>
            <button mat-flat-button color="primary" type="button" [disabled]="saving" (click)="saveSchedule()">
              <mat-icon>save</mat-icon>
              {{ saving ? 'Saving...' : 'Save to Calendar' }}
            </button>
          </mat-card>
        </div>
      </div>
    </div>
  `,
  styles: [`
    .calendar-page {
      padding: 16px;
      display: flex;
      flex-direction: column;
      gap: 14px;
      background: var(--bg-body, #f8f9fa);
      min-height: calc(100vh - 115px);
    }
    .calendar-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      flex-wrap: wrap;
      gap: 12px;
    }
    .month-nav {
      display: flex;
      align-items: center;
      gap: 8px;
    }
    .month-nav h2 {
      margin: 0;
      min-width: 170px;
      font-size: 18px;
      font-weight: 600;
      color: var(--text-primary, #1a1f36);
    }
    .header-actions {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 10px;
    }
    .legend {
      display: flex;
      align-items: center;
      gap: 12px;
      font-size: 12px;
      color: var(--text-secondary, #697386);
    }
    .leg { display: inline-flex; align-items: center; gap: 5px; }
    .dot { width: 9px; height: 9px; border-radius: 50%; display: inline-block; }
    .dot.reminder { background: #f59e0b; }
    .dot.recurring { background: #2563eb; }
    .dot.concluded { background: #10b981; }
    .dot.blocked { background: #ef4444; }
    .calendar-layout {
      display: grid;
      grid-template-columns: 1fr 340px;
      gap: 16px;
      align-items: start;
    }
    @media (max-width: 1024px) {
      .calendar-layout { grid-template-columns: 1fr; }
    }
    .month-grid-wrap {
      background: var(--bg-surface, #ffffff);
      border: 1px solid var(--border-color, #e3e8ee);
      border-radius: 8px;
      overflow: hidden;
    }
    .weekday-row {
      display: grid;
      grid-template-columns: repeat(7, 1fr);
      border-bottom: 1px solid var(--border-color, #e3e8ee);
      background: var(--bg-body, #f8f9fa);
    }
    .weekday {
      padding: 8px;
      font-size: 12px;
      font-weight: 600;
      text-align: center;
      color: var(--text-secondary, #697386);
    }
    .days-grid {
      display: grid;
      grid-template-columns: repeat(7, 1fr);
    }
    .day-cell {
      min-height: 112px;
      padding: 6px;
      border-right: 1px solid var(--border-color, #e3e8ee);
      border-bottom: 1px solid var(--border-color, #e3e8ee);
      cursor: pointer;
      display: flex;
      flex-direction: column;
      gap: 4px;
    }
    .day-cell:nth-child(7n) { border-right: none; }
    .day-cell.other-month { opacity: 0.45; }
    .day-cell.today { background: rgba(37, 99, 235, 0.05); }
    .day-number {
      font-size: 12px;
      font-weight: 600;
      color: var(--text-primary, #1a1f36);
    }
    .day-events {
      display: flex;
      flex-direction: column;
      gap: 3px;
    }
    .event-pill {
      display: flex;
      align-items: center;
      gap: 4px;
      width: 100%;
      border: none;
      border-radius: 4px;
      padding: 2px 5px;
      font-size: 11px;
      text-align: left;
      cursor: pointer;
      overflow: hidden;
      white-space: nowrap;
      text-overflow: ellipsis;
    }
    .ev-time { opacity: 0.8; flex-shrink: 0; }
    .ev-title { overflow: hidden; text-overflow: ellipsis; }
    .pill-reminder { background: rgba(245, 158, 11, 0.16); color: #92400e; }
    .pill-recurring { background: rgba(37, 99, 235, 0.14); color: #1e40af; }
    .pill-concluded { background: rgba(16, 185, 129, 0.15); color: #065f46; }
    .pill-blocked { background: rgba(239, 68, 68, 0.16); color: #991b1b; }
    .pill-run { background: rgba(99, 102, 241, 0.14); color: #3730a3; }
    .more-count { font-size: 11px; color: var(--text-secondary, #697386); padding-left: 4px; }
    .agenda-list { display: flex; flex-direction: column; gap: 8px; }
    .agenda-item {
      padding: 12px 14px;
      cursor: pointer;
      border: 1px solid var(--border-color, #e3e8ee);
      border-left: 4px solid var(--color-primary, #2563eb);
    }
    .agenda-top { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
    .agenda-time { margin-left: auto; font-size: 12px; color: var(--text-secondary, #697386); }
    .agenda-summary { margin-top: 6px; font-size: 13px; color: var(--text-secondary, #697386); }
    .side-panel { display: flex; flex-direction: column; gap: 12px; }
    .inspector-card, .create-card {
      padding: 16px;
      display: flex;
      flex-direction: column;
      gap: 10px;
      border: 1px solid var(--border-color, #e3e8ee);
      background: var(--bg-surface, #ffffff);
    }
    .panel-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
    }
    .panel-header h3 { margin: 0; font-size: 15px; font-weight: 600; }
    .meta-row { display: flex; gap: 6px; flex-wrap: wrap; }
    .badge {
      padding: 2px 7px;
      border-radius: 6px;
      font-size: 11px;
      font-weight: 600;
      background: var(--bg-body, #f1f5f9);
    }
    .badge.peer {
      background: var(--color-primary-light, #e8f0fe);
      color: var(--color-primary-dark, #1e40af);
    }
    .time-line { font-size: 12px; color: var(--text-secondary, #697386); }
    .summary-text { margin: 0; font-size: 13px; line-height: 1.5; white-space: pre-wrap; }
    .two-col { display: grid; grid-template-columns: 1fr 1fr; gap: 8px; }
    .full-width { width: 100%; }
  `]
})
export class CalendarPageComponent implements OnInit, OnDestroy {
  readonly weekdays = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'];

  peers: PeerHealthSummary[] = [];
  selectedPeers: string[] = [];
  liveConnected = false;
  loading = false;
  viewMode: 'month' | 'agenda' = 'month';

  currentMonth = new Date(new Date().getFullYear(), new Date().getMonth(), 1);
  entries: CalendarEntry[] = [];
  dayCells: CalendarDayCell[] = [];
  selectedEntry: CalendarEntry | null = null;

  showCreateForm = false;
  saving = false;
  draftTitle = '';
  draftKind: ScheduleKind = 'REMINDER';
  draftScheduleType: ScheduleType = 'ONCE';
  draftDueLocal = '';
  draftScheduleExpr = '0 9 * * *';
  draftPeer = 'local';
  draftActionMode: ScheduleActionMode = 'NOTIFY_INBOX';
  draftPrompt = '';

  private readonly subs: Subscription[] = [];

  constructor(
    private readonly kourier: KourierService,
    private readonly snackBar: MatSnackBar
  ) {}

  get monthLabel(): string {
    return this.currentMonth.toLocaleString(undefined, { month: 'long', year: 'numeric' });
  }

  get remotePeers(): PeerHealthSummary[] {
    return this.peers.filter(p => !p.local);
  }

  ngOnInit(): void {
    this.kourier.connectLiveStream();
    this.subs.push(
      this.kourier.peers$.subscribe(p => (this.peers = p)),
      this.kourier.selectedPeers$.subscribe(p => {
        this.selectedPeers = p;
        this.loadCalendar(false);
      }),
      this.kourier.liveConnected$.subscribe(ok => (this.liveConnected = ok)),
      this.kourier.liveUpdates$.subscribe(() => this.loadCalendar(false))
    );
    this.kourier.getPeers(false).subscribe(p => this.kourier.updatePeers(p));
  }

  ngOnDestroy(): void {
    this.subs.forEach(s => s.unsubscribe());
  }

  shiftMonth(delta: number): void {
    this.currentMonth = new Date(this.currentMonth.getFullYear(), this.currentMonth.getMonth() + delta, 1);
    this.loadCalendar(false);
  }

  goToday(): void {
    const now = new Date();
    this.currentMonth = new Date(now.getFullYear(), now.getMonth(), 1);
    this.loadCalendar(false);
  }

  loadCalendar(refreshPeers: boolean): void {
    this.loading = true;
    if (refreshPeers) {
      this.kourier.getPeers(true).subscribe(p => this.kourier.updatePeers(p));
    }
    const { rangeStart, rangeEnd } = this.computeGridRange();
    this.kourier.getCalendar(rangeStart.getTime(), rangeEnd.getTime(), this.selectedPeers).subscribe({
      next: list => {
        this.entries = list || [];
        this.rebuildCells(rangeStart);
        this.loading = false;
      },
      error: () => {
        this.loading = false;
      }
    });
  }

  selectEntry(entry: CalendarEntry, event?: Event): void {
    event?.stopPropagation();
    this.selectedEntry = entry;
  }

  openEntryInChat(entry: CalendarEntry): void {
    this.kourier.openInWebHarness({
      peer: entry.peer,
      source: entry.source || 'kompile',
      sessionId: entry.sessionId,
      workingDirectory: entry.workingDirectory,
      title: entry.title
    });
  }

  openQuickCreate(date: Date | null): void {
    const target = date ? new Date(date.getFullYear(), date.getMonth(), date.getDate(), 9, 0) : new Date(Date.now() + 3_600_000);
    this.draftDueLocal = this.toDatetimeLocal(target);
    this.showCreateForm = true;
  }

  saveSchedule(): void {
    const title = this.draftTitle.trim();
    if (!title) {
      this.snackBar.open('Please enter a title.', 'OK', { duration: 2500 });
      return;
    }
    this.saving = true;
    const dueIso = this.draftScheduleType === 'ONCE' && this.draftDueLocal
      ? new Date(this.draftDueLocal).toISOString()
      : null;

    this.kourier.upsertSchedule({
      title,
      kind: this.draftKind,
      scheduleType: this.draftScheduleType,
      dueAt: dueIso,
      schedule: this.draftScheduleType !== 'ONCE' ? this.draftScheduleExpr.trim() : null,
      targetPeer: this.draftPeer || 'local',
      actionMode: this.draftActionMode,
      prompt: this.draftPrompt.trim() || null
    }).subscribe({
      next: () => {
        this.saving = false;
        this.draftTitle = '';
        this.draftPrompt = '';
        this.showCreateForm = false;
        this.snackBar.open('Saved to Kourier calendar.', 'OK', { duration: 2500 });
        this.loadCalendar(false);
      },
      error: err => {
        this.saving = false;
        this.snackBar.open(err?.error?.error || 'Failed to save schedule.', 'Dismiss', { duration: 4000 });
      }
    });
  }

  pillClass(ev: CalendarEntry): string {
    switch (ev.kind) {
      case 'REMINDER': return 'pill-reminder';
      case 'RECURRING_TASK': return 'pill-recurring';
      case 'AGENT_CONCLUDED': return 'pill-concluded';
      case 'AGENT_BLOCKED': return 'pill-blocked';
      default: return 'pill-run';
    }
  }

  formatShortTime(ms: number): string {
    return new Date(ms).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
  }

  formatFullTime(ms: number): string {
    return new Date(ms).toLocaleString();
  }

  private computeGridRange(): { rangeStart: Date; rangeEnd: Date } {
    const first = new Date(this.currentMonth.getFullYear(), this.currentMonth.getMonth(), 1);
    const startOffset = first.getDay();
    const rangeStart = new Date(first.getFullYear(), first.getMonth(), 1 - startOffset, 0, 0, 0, 0);
    const rangeEnd = new Date(rangeStart.getFullYear(), rangeStart.getMonth(), rangeStart.getDate() + 42, 0, 0, 0, -1);
    return { rangeStart, rangeEnd };
  }

  private rebuildCells(rangeStart: Date): void {
    const today = new Date();
    const cells: CalendarDayCell[] = [];
    for (let i = 0; i < 42; i++) {
      const d = new Date(rangeStart.getFullYear(), rangeStart.getMonth(), rangeStart.getDate() + i);
      const dayStart = d.getTime();
      const dayEnd = dayStart + 86_400_000 - 1;
      const dayEntries = this.entries.filter(e => e.startMs >= dayStart && e.startMs <= dayEnd);
      cells.push({
        date: d,
        inCurrentMonth: d.getMonth() === this.currentMonth.getMonth(),
        isToday: d.getFullYear() === today.getFullYear()
          && d.getMonth() === today.getMonth()
          && d.getDate() === today.getDate(),
        entries: dayEntries
      });
    }
    this.dayCells = cells;
  }

  private toDatetimeLocal(d: Date): string {
    const pad = (n: number) => String(n).padStart(2, '0');
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
  }
}

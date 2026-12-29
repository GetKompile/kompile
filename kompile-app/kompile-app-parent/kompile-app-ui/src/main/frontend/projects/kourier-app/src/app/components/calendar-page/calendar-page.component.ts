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
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatSelectModule } from '@angular/material/select';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Subscription } from 'rxjs';
import {
  CalendarEntry,
  ChatPickerOption,
  KourierService,
  ModelCatalogResponse,
  ModelOption,
  PeerHealthSummary,
  ScheduleActionMode,
  ScheduleItem,
  ScheduleKind,
  ScheduleType
} from '../../services/kourier.service';
import { PeerFilterBarComponent } from '../peer-filter-bar/peer-filter-bar.component';
import { ChatPickerSelection, ChatSessionPickerComponent } from '../chat-session-picker/chat-session-picker.component';

export type CalendarGranularity = 'day' | 'week' | 'month' | 'year' | 'agenda';

interface CalendarDayCell {
  date: Date;
  key: string;
  inCurrentMonth: boolean;
  isToday: boolean;
  isSelected: boolean;
  entries: CalendarEntry[];
}

interface YearMonthBlock {
  monthIndex: number;
  label: string;
  cells: CalendarDayCell[];
}

interface AgendaDayGroup {
  key: string;
  label: string;
  isToday: boolean;
  entries: CalendarEntry[];
}

@Component({
  selector: 'app-kourier-calendar-page',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatAutocompleteModule,
    MatButtonModule,
    MatCardModule,
    MatCheckboxModule,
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
      (refreshClicked)="loadCalendar(true)">
    </app-peer-filter-bar>

    <div class="gcal-shell" data-testid="kourier-calendar-page">
      <!-- Top Google-Calendar Style Toolbar -->
      <header class="gcal-toolbar">
        <div class="toolbar-left">
          <button mat-stroked-button type="button" (click)="goToday()" data-testid="cal-today-btn">Today</button>
          <div class="nav-arrows">
            <button mat-icon-button type="button" (click)="shiftPeriod(-1)" matTooltip="Previous">
              <mat-icon>chevron_left</mat-icon>
            </button>
            <button mat-icon-button type="button" (click)="shiftPeriod(1)" matTooltip="Next">
              <mat-icon>chevron_right</mat-icon>
            </button>
          </div>
          <h2 class="period-heading" data-testid="cal-period-heading">{{ periodLabel }}</h2>
        </div>

        <div class="toolbar-right">
          <div class="granularity-group" role="group" aria-label="Calendar granularity">
            <button
              *ngFor="let g of granularities"
              type="button"
              class="gran-btn"
              [class.active]="granularity === g.value"
              [attr.data-testid]="'cal-granularity-' + g.value"
              (click)="setGranularity(g.value)">
              {{ g.label }}
            </button>
          </div>
          <button mat-flat-button color="primary" type="button" (click)="openCreateModal(focusDate)" data-testid="cal-create-btn">
            <mat-icon>add</mat-icon>
            Create
          </button>
        </div>
      </header>

      <div class="gcal-body">
        <!-- Left Gmail/Google-Calendar Sidebar -->
        <aside class="gcal-sidebar">
          <button mat-flat-button color="primary" class="create-fab" type="button" (click)="openCreateModal(focusDate)">
            <mat-icon>add_alarm</mat-icon>
            New Reminder / Loop
          </button>

          <!-- Mini Month Navigator -->
          <div class="mini-cal">
            <div class="mini-cal-head">
              <span>{{ miniMonthLabel }}</span>
              <div>
                <button mat-icon-button type="button" (click)="shiftMiniMonth(-1)"><mat-icon>chevron_left</mat-icon></button>
                <button mat-icon-button type="button" (click)="shiftMiniMonth(1)"><mat-icon>chevron_right</mat-icon></button>
              </div>
            </div>
            <div class="mini-weekdays">
              <span *ngFor="let w of miniWeekdays">{{ w }}</span>
            </div>
            <div class="mini-days">
              <button
                *ngFor="let cell of miniMonthCells"
                type="button"
                class="mini-day"
                [class.other]="!cell.inCurrentMonth"
                [class.today]="cell.isToday"
                [class.selected]="cell.isSelected"
                [class.has-events]="cell.entries.length > 0"
                (click)="jumpToDate(cell.date)">
                {{ cell.date.getDate() }}
              </button>
            </div>
          </div>

          <!-- My Calendars / Layers -->
          <div class="sidebar-section">
            <div class="sidebar-title">My Calendars</div>
            <label class="layer-toggle">
              <mat-checkbox [(ngModel)]="layers.reminders" (change)="rebuildViews()"></mat-checkbox>
              <span class="layer-dot reminder"></span>
              <span>Reminders</span>
            </label>
            <label class="layer-toggle">
              <mat-checkbox [(ngModel)]="layers.recurring" (change)="rebuildViews()"></mat-checkbox>
              <span class="layer-dot recurring"></span>
              <span>Recurring Tasks &amp; Loops</span>
            </label>
            <label class="layer-toggle">
              <mat-checkbox [(ngModel)]="layers.agents" (change)="rebuildViews()"></mat-checkbox>
              <span class="layer-dot concluded"></span>
              <span>Chat Activity (Live &amp; Done)</span>
            </label>
            <label class="layer-toggle">
              <mat-checkbox [(ngModel)]="layers.blocked" (change)="rebuildViews()"></mat-checkbox>
              <span class="layer-dot blocked"></span>
              <span>Blocked Alerts</span>
            </label>
            <label class="layer-toggle">
              <mat-checkbox [(ngModel)]="layers.runs" (change)="rebuildViews()"></mat-checkbox>
              <span class="layer-dot run"></span>
              <span>Past Executions</span>
            </label>
          </div>

          <!-- Active Pre-existing Loops & Schedules across Chats -->
          <div class="sidebar-section">
            <div class="sidebar-title">
              Loops &amp; Schedules ({{ schedules.length }})
            </div>
            <div class="sidebar-empty" *ngIf="schedules.length === 0">
              No loops or reminders scheduled yet.
            </div>
            <div class="sidebar-sched-list">
              <button
                *ngFor="let s of schedules"
                type="button"
                class="sidebar-sched-item"
                [class.paused]="s.status === 'PAUSED'"
                [class.selected]="selectedSchedule?.id === s.id"
                (click)="inspectSchedule(s)"
                data-testid="sidebar-schedule-item">
                <span class="sched-dot" [class.reminder]="s.kind === 'REMINDER'" [class.paused]="s.status === 'PAUSED'"></span>
                <span class="sched-item-body">
                  <span class="sched-item-title">{{ s.title }}</span>
                  <span class="sched-item-meta">
                    {{ sourceBadge(s) }} · {{ s.scheduleType === 'ONCE' ? formatShortDate(s.dueAt) : s.schedule }}
                    <ng-container *ngIf="s.status === 'PAUSED'"> · PAUSED</ng-container>
                  </span>
                </span>
              </button>
            </div>
          </div>
        </aside>

        <!-- Main Calendar Canvas -->
        <main class="gcal-main">
          <!-- DAY VIEW (24-hour time grid) -->
          <div class="time-grid-wrap" *ngIf="granularity === 'day'" data-testid="cal-view-day">
            <div class="time-grid-header day-header">
              <div class="gutter-col"></div>
              <div class="day-col-head" [class.today]="isSameDay(focusDate, today)">
                <span class="col-dow">{{ weekdays[focusDate.getDay()] }}</span>
                <span class="col-num">{{ focusDate.getDate() }}</span>
              </div>
            </div>
            <div class="time-grid-scroll">
              <div class="hour-row day-row" *ngFor="let h of hours">
                <div class="hour-label">{{ formatHour(h) }}</div>
                <div class="hour-slot" (click)="openCreateModal(dateAtHour(focusDate, h))">
                  <div class="now-line" *ngIf="isSameDay(focusDate, today) && h === currentHour" [style.top.%]="currentMinutePct"></div>
                  <button
                    *ngFor="let ev of entriesAt(focusDate, h)"
                    type="button"
                    class="timed-event"
                    [ngClass]="pillClass(ev)"
                    (click)="selectEntry(ev, $event)">
                    <span class="te-time">{{ formatShortTime(ev.startMs) }}</span>
                    <span class="te-title">{{ ev.title }}</span>
                    <span class="te-meta">{{ ev.peer === 'local' ? '' : ev.peer }} {{ ev.projectName || '' }}</span>
                  </button>
                </div>
              </div>
            </div>
          </div>

          <!-- WEEK VIEW (7-column hourly time grid) -->
          <div class="time-grid-wrap" *ngIf="granularity === 'week'" data-testid="cal-view-week">
            <div class="time-grid-header week-header">
              <div class="gutter-col"></div>
              <div
                *ngFor="let d of weekDays"
                class="day-col-head"
                [class.today]="isSameDay(d, today)"
                (click)="openDayView(d)">
                <span class="col-dow">{{ weekdays[d.getDay()] }}</span>
                <span class="col-num">{{ d.getDate() }}</span>
              </div>
            </div>
            <div class="time-grid-scroll">
              <div class="hour-row week-row" *ngFor="let h of hours">
                <div class="hour-label">{{ formatHour(h) }}</div>
                <div
                  *ngFor="let d of weekDays"
                  class="hour-slot"
                  (click)="openCreateModal(dateAtHour(d, h))">
                  <div class="now-line" *ngIf="isSameDay(d, today) && h === currentHour" [style.top.%]="currentMinutePct"></div>
                  <button
                    *ngFor="let ev of entriesAt(d, h).slice(0, 3)"
                    type="button"
                    class="timed-event compact"
                    [ngClass]="pillClass(ev)"
                    [matTooltip]="ev.title + ' — ' + formatShortTime(ev.startMs)"
                    (click)="selectEntry(ev, $event)">
                    <span class="te-time">{{ formatShortTime(ev.startMs) }}</span>
                    <span class="te-title">{{ ev.title }}</span>
                  </button>
                  <div class="more-inline" *ngIf="entriesAt(d, h).length > 3" (click)="openDayView(d); $event.stopPropagation()">
                    +{{ entriesAt(d, h).length - 3 }} more
                  </div>
                </div>
              </div>
            </div>
          </div>

          <!-- MONTH VIEW (Google-Calendar 6-week grid) -->
          <div class="month-grid-wrap" *ngIf="granularity === 'month'" data-testid="cal-view-month">
            <div class="weekday-row">
              <div *ngFor="let d of weekdays" class="weekday">{{ d }}</div>
            </div>
            <div class="days-grid">
              <div
                *ngFor="let cell of monthCells"
                class="day-cell"
                [class.other-month]="!cell.inCurrentMonth"
                [class.today]="cell.isToday"
                [class.selected]="cell.isSelected"
                (click)="openCreateModal(cell.date)">
                <div class="day-cell-head">
                  <button type="button" class="day-num-btn" (click)="openDayView(cell.date); $event.stopPropagation()">
                    {{ cell.date.getDate() }}
                  </button>
                  <span class="day-badge" *ngIf="cell.entries.length > 0">{{ cell.entries.length }}</span>
                </div>
                <div class="day-events">
                  <button
                    *ngFor="let ev of cell.entries.slice(0, 4)"
                    type="button"
                    class="event-pill"
                    [ngClass]="pillClass(ev)"
                    [matTooltip]="ev.title + ' (' + (ev.peer === 'local' ? 'Local' : ev.peer) + ')'"
                    (click)="selectEntry(ev, $event)">
                    <span class="ev-time">{{ formatShortTime(ev.startMs) }}</span>
                    <span class="ev-title">{{ ev.title }}</span>
                  </button>
                  <button
                    *ngIf="cell.entries.length > 4"
                    type="button"
                    class="more-btn"
                    (click)="openDayView(cell.date); $event.stopPropagation()">
                    +{{ cell.entries.length - 4 }} more
                  </button>
                </div>
              </div>
            </div>
          </div>

          <!-- YEAR VIEW (12-month overview grid) -->
          <div class="year-grid" *ngIf="granularity === 'year'" data-testid="cal-view-year">
            <div class="year-month-card" *ngFor="let m of yearMonths">
              <button type="button" class="year-month-title" (click)="openMonthView(m.monthIndex)">
                {{ m.label }}
              </button>
              <div class="mini-weekdays">
                <span *ngFor="let w of miniWeekdays">{{ w }}</span>
              </div>
              <div class="mini-days">
                <button
                  *ngFor="let cell of m.cells"
                  type="button"
                  class="mini-day"
                  [class.other]="!cell.inCurrentMonth"
                  [class.today]="cell.isToday"
                  [class.has-events]="cell.entries.length > 0"
                  [class.busy]="cell.entries.length >= 4"
                  [matTooltip]="cell.entries.length > 0 ? (cell.entries.length + ' event(s) on ' + cell.date.toDateString()) : ''"
                  (click)="openDayView(cell.date)">
                  {{ cell.date.getDate() }}
                </button>
              </div>
            </div>
          </div>

          <!-- SCHEDULE / AGENDA VIEW -->
          <div class="agenda-list" *ngIf="granularity === 'agenda'" data-testid="cal-view-agenda">
            <mat-card class="agenda-empty" *ngIf="agendaGroups.length === 0">
              No scheduled reminders, loops, or chat events in this range.
            </mat-card>
            <div class="agenda-group" *ngFor="let grp of agendaGroups">
              <div class="agenda-day-label" [class.today]="grp.isToday">{{ grp.label }}</div>
              <div class="agenda-day-items">
                <div
                  *ngFor="let ev of grp.entries"
                  class="agenda-row"
                  [ngClass]="pillClass(ev)"
                  (click)="selectEntry(ev)">
                  <span class="agenda-time">{{ formatShortTime(ev.startMs) }}</span>
                  <span class="agenda-title">{{ ev.title }}</span>
                  <span class="badge peer">{{ ev.peer === 'local' ? 'Local' : ev.peer }}</span>
                  <span class="badge">{{ formatEntryKind(ev.kind) }}</span>
                  <span class="agenda-summary">{{ ev.summary }}</span>
                </div>
              </div>
            </div>
          </div>
        </main>

        <!-- Right Interactive Inspector / Create-Edit Drawer -->
        <aside class="gcal-drawer" *ngIf="selectedEntry || selectedSchedule || showCreateForm">
          <!-- Event / Schedule Inspector -->
          <mat-card *ngIf="(selectedEntry || selectedSchedule) && !showCreateForm" class="inspector-card" data-testid="calendar-event-inspector">
            <div class="panel-header">
              <h3>{{ selectedSchedule?.title || selectedEntry?.title }}</h3>
              <button mat-icon-button type="button" (click)="clearInspector()">
                <mat-icon>close</mat-icon>
              </button>
            </div>

            <div class="meta-row">
              <span class="badge peer">{{ inspectorPeer === 'local' ? 'Local' : inspectorPeer }}</span>
              <span class="badge" *ngIf="selectedEntry">{{ formatEntryKind(selectedEntry.kind) }}</span>
              <span class="badge" *ngIf="selectedSchedule">{{ sourceBadge(selectedSchedule) }}</span>
              <span class="badge status" *ngIf="selectedSchedule">{{ selectedSchedule.status }}</span>
            </div>

            <div class="time-line" *ngIf="selectedEntry">
              <mat-icon>schedule</mat-icon>
              <span>{{ formatFullTime(selectedEntry.startMs) }}</span>
            </div>
            <div class="time-line" *ngIf="selectedSchedule && selectedSchedule.scheduleType !== 'ONCE'">
              <mat-icon>repeat</mat-icon>
              <span>Cadence: {{ selectedSchedule.schedule }} ({{ selectedSchedule.fireCount || 0 }} runs)</span>
            </div>
            <div class="time-line" *ngIf="selectedSchedule && (selectedSchedule.model || selectedSchedule.provider || selectedSchedule.agent)">
              <mat-icon>smart_toy</mat-icon>
              <span>Model: {{ selectedSchedule.model || 'Host default' }}<ng-container *ngIf="selectedSchedule.provider"> ({{ selectedSchedule.provider }})</ng-container><ng-container *ngIf="selectedSchedule.agent"> · Agent: {{ selectedSchedule.agent }}</ng-container></span>
            </div>
            <div class="time-line" *ngIf="inspectorChatLabel">
              <mat-icon>forum</mat-icon>
              <span>Chat: {{ inspectorChatLabel }}</span>
            </div>
            <div class="time-line" *ngIf="inspectorWorkingDir">
              <mat-icon>folder</mat-icon>
              <span>{{ inspectorWorkingDir }}</span>
            </div>

            <p class="summary-text">{{ selectedSchedule?.prompt || selectedEntry?.blockedReason || selectedEntry?.summary }}</p>

            <div class="inspector-actions">
              <button
                *ngIf="inspectorSessionId"
                mat-flat-button
                color="primary"
                type="button"
                (click)="openInspectorChat()"
                data-testid="calendar-open-chat-btn">
                <mat-icon>chat</mat-icon>
                Open Chat in Web Harness
              </button>
              <button
                *ngIf="selectedSchedule"
                mat-stroked-button
                type="button"
                (click)="runScheduleNow(selectedSchedule)"
                data-testid="calendar-run-now-btn">
                <mat-icon>play_arrow</mat-icon>
                Run Now
              </button>
              <button
                *ngIf="selectedSchedule && selectedSchedule.status === 'ACTIVE'"
                mat-stroked-button
                type="button"
                (click)="scheduleAction(selectedSchedule, 'pause')"
                data-testid="calendar-pause-btn">
                <mat-icon>pause</mat-icon>
                Pause
              </button>
              <button
                *ngIf="selectedSchedule && selectedSchedule.status === 'PAUSED'"
                mat-stroked-button
                type="button"
                (click)="scheduleAction(selectedSchedule, 'resume')"
                data-testid="calendar-resume-btn">
                <mat-icon>play_circle</mat-icon>
                Resume
              </button>
              <button
                *ngIf="selectedSchedule"
                mat-stroked-button
                type="button"
                (click)="openEditSchedule(selectedSchedule)"
                data-testid="calendar-edit-btn">
                <mat-icon>edit</mat-icon>
                Edit
              </button>
              <button
                *ngIf="selectedSchedule"
                mat-stroked-button
                color="warn"
                type="button"
                (click)="scheduleAction(selectedSchedule, 'delete')"
                data-testid="calendar-delete-btn">
                <mat-icon>delete</mat-icon>
                Delete
              </button>
            </div>
          </mat-card>

          <!-- Create / Edit Reminder or Loop Form -->
          <mat-card *ngIf="showCreateForm" class="create-card" data-testid="calendar-create-form">
            <div class="panel-header">
              <h3>{{ editingScheduleId ? 'Edit Reminder / Loop' : 'New Reminder / Recurring Task' }}</h3>
              <button mat-icon-button type="button" (click)="showCreateForm = false; editingScheduleId = null">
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
                <mat-select [(ngModel)]="draftKind" (selectionChange)="onDraftKindChanged()">
                  <mat-option value="REMINDER">Reminder</mat-option>
                  <mat-option value="RECURRING_TASK">Recurring Task / Loop</mat-option>
                </mat-select>
              </mat-form-field>
              <mat-form-field appearance="outline">
                <mat-label>Schedule</mat-label>
                <mat-select [(ngModel)]="draftScheduleType">
                  <mat-option value="ONCE">One-time</mat-option>
                  <mat-option value="INTERVAL">Interval (30m, 2h, 1d)</mat-option>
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
                <mat-label>Run on Peer</mat-label>
                <mat-select [(ngModel)]="draftPeer" data-testid="calendar-peer-select">
                  <mat-option value="local">Local (this host)</mat-option>
                  <mat-option *ngFor="let p of remotePeers" [value]="p.peer">
                    {{ p.peer }} ({{ p.reachable ? 'online' : 'offline' }})
                  </mat-option>
                </mat-select>
              </mat-form-field>
              <mat-form-field appearance="outline">
                <mat-label>Action</mat-label>
                <mat-select [(ngModel)]="draftActionMode">
                  <mat-option value="RUN_PROMPT">Wake Up &amp; Run Prompt in Chat</mat-option>
                  <mat-option value="NOTIFY_INBOX">Notify Inbox + Log to Chat Only</mat-option>
                </mat-select>
              </mat-form-field>
            </div>

            <mat-form-field appearance="outline" class="full-width">
              <mat-label>Model (optional — blank uses host default)</mat-label>
              <input
                matInput
                [(ngModel)]="draftModel"
                [matAutocomplete]="calModelAuto"
                [placeholder]="modelPlaceholder"
                data-testid="calendar-model-input" />
              <mat-autocomplete #calModelAuto="matAutocomplete" (optionSelected)="onDraftModelSelected($event.option.value)">
                <mat-option value="">Host default ({{ modelCatalog?.defaultModel || 'configured default' }})</mat-option>
                <mat-option *ngFor="let m of filteredModels(draftModel)" [value]="m.id">
                  {{ m.label }}
                </mat-option>
              </mat-autocomplete>
            </mat-form-field>

            <div class="two-col">
              <mat-form-field appearance="outline">
                <mat-label>Provider</mat-label>
                <mat-select [(ngModel)]="draftProvider">
                  <mat-option value="">Auto ({{ modelCatalog?.defaultProvider || 'host default' }})</mat-option>
                  <mat-option *ngFor="let prov of availableProviders" [value]="prov">{{ prov }}</mat-option>
                </mat-select>
              </mat-form-field>
              <mat-form-field appearance="outline">
                <mat-label>Agent</mat-label>
                <mat-select [(ngModel)]="draftAgent">
                  <mat-option value="">Default ({{ modelCatalog?.defaultAgent || 'coder' }})</mat-option>
                  <mat-option *ngFor="let ag of availableAgents" [value]="ag">{{ ag }}</mat-option>
                </mat-select>
              </mat-form-field>
            </div>

            <app-chat-session-picker
              [chats]="chats"
              [selectedSessionId]="draftSessionId"
              [targetPeer]="draftPeer"
              (selectionChange)="onDraftChatPicked($event)">
            </app-chat-session-picker>

            <mat-form-field appearance="outline" class="full-width">
              <mat-label>Note / Prompt</mat-label>
              <textarea matInput rows="3" [(ngModel)]="draftPrompt" placeholder="Reminder details or agent prompt..."></textarea>
            </mat-form-field>
            <button mat-flat-button color="primary" type="button" [disabled]="saving" (click)="saveSchedule()" data-testid="calendar-save-btn">
              <mat-icon>save</mat-icon>
              {{ saving ? 'Saving...' : (editingScheduleId ? 'Save Changes' : 'Save to Calendar') }}
            </button>
          </mat-card>
        </aside>
      </div>
    </div>
  `,
  styles: [`
    .gcal-shell {
      display: flex;
      flex-direction: column;
      background: var(--bg-body, #f8f9fa);
      min-height: calc(100vh - 115px);
    }
    .gcal-toolbar {
      display: flex;
      align-items: center;
      justify-content: space-between;
      flex-wrap: wrap;
      gap: 10px;
      padding: 10px 16px;
      background: var(--bg-surface, #ffffff);
      border-bottom: 1px solid var(--border-color, #e3e8ee);
    }
    .toolbar-left, .toolbar-right {
      display: flex;
      align-items: center;
      gap: 10px;
      flex-wrap: wrap;
    }
    .nav-arrows { display: inline-flex; align-items: center; }
    .period-heading {
      margin: 0;
      font-size: 18px;
      font-weight: 600;
      color: var(--text-primary, #1a1f36);
      min-width: 190px;
    }
    .granularity-group {
      display: inline-flex;
      border: 1px solid var(--border-color, #e3e8ee);
      border-radius: 8px;
      overflow: hidden;
      background: var(--bg-body, #f8f9fa);
    }
    .gran-btn {
      border: none;
      background: transparent;
      color: var(--text-secondary, #697386);
      padding: 6px 12px;
      font-size: 12.5px;
      font-weight: 600;
      cursor: pointer;
      border-right: 1px solid var(--border-color, #e3e8ee);
    }
    .gran-btn:last-child { border-right: none; }
    .gran-btn.active {
      background: var(--color-primary, #2563eb);
      color: #ffffff;
    }
    .gcal-body {
      display: flex;
      flex: 1;
      min-height: 0;
    }
    .gcal-sidebar {
      width: 260px;
      flex-shrink: 0;
      padding: 14px 12px;
      background: var(--bg-surface, #ffffff);
      border-right: 1px solid var(--border-color, #e3e8ee);
      display: flex;
      flex-direction: column;
      gap: 16px;
      overflow-y: auto;
    }
    .create-fab { width: 100%; border-radius: 999px; }
    .mini-cal {
      display: flex;
      flex-direction: column;
      gap: 6px;
    }
    .mini-cal-head {
      display: flex;
      align-items: center;
      justify-content: space-between;
      font-size: 13px;
      font-weight: 600;
      color: var(--text-primary, #1a1f36);
      padding-left: 4px;
    }
    .mini-weekdays, .mini-days {
      display: grid;
      grid-template-columns: repeat(7, 1fr);
      gap: 2px;
      text-align: center;
    }
    .mini-weekdays span {
      font-size: 10px;
      font-weight: 600;
      color: var(--text-tertiary, #8792a2);
      padding: 2px 0;
    }
    .mini-day {
      border: none;
      background: transparent;
      color: var(--text-primary, #1a1f36);
      font-size: 11px;
      width: 28px;
      height: 28px;
      margin: 0 auto;
      border-radius: 50%;
      cursor: pointer;
      position: relative;
    }
    .mini-day:hover { background: var(--bg-body, #eef2f6); }
    .mini-day.other { opacity: 0.35; }
    .mini-day.today { background: var(--color-primary, #2563eb); color: #ffffff; font-weight: 700; }
    .mini-day.selected:not(.today) { background: rgba(37, 99, 235, 0.18); color: var(--color-primary, #2563eb); font-weight: 700; }
    .mini-day.has-events::after {
      content: '';
      position: absolute;
      bottom: 2px;
      left: 50%;
      transform: translateX(-50%);
      width: 4px;
      height: 4px;
      border-radius: 50%;
      background: #10b981;
    }
    .mini-day.busy::after { background: #f59e0b; width: 6px; }
    .mini-day.today.has-events::after { background: #ffffff; }
    .sidebar-section {
      display: flex;
      flex-direction: column;
      gap: 4px;
    }
    .sidebar-title {
      font-size: 11px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.05em;
      color: var(--text-secondary, #697386);
      margin-bottom: 4px;
    }
    .layer-toggle {
      display: flex;
      align-items: center;
      gap: 6px;
      font-size: 12.5px;
      color: var(--text-primary, #1a1f36);
      cursor: pointer;
    }
    .layer-dot {
      width: 9px;
      height: 9px;
      border-radius: 50%;
      display: inline-block;
      flex-shrink: 0;
    }
    .layer-dot.reminder { background: #f59e0b; }
    .layer-dot.recurring { background: #2563eb; }
    .layer-dot.concluded { background: #10b981; }
    .layer-dot.blocked { background: #ef4444; }
    .layer-dot.run { background: #6366f1; }
    .sidebar-empty { font-size: 12px; color: var(--text-secondary, #697386); }
    .sidebar-sched-list {
      display: flex;
      flex-direction: column;
      gap: 4px;
      max-height: 300px;
      overflow-y: auto;
    }
    .sidebar-sched-item {
      display: flex;
      align-items: flex-start;
      gap: 8px;
      width: 100%;
      text-align: left;
      padding: 6px 8px;
      border-radius: 6px;
      border: 1px solid transparent;
      background: transparent;
      cursor: pointer;
      color: var(--text-primary, #1a1f36);
    }
    .sidebar-sched-item:hover { background: var(--bg-body, #f1f5f9); }
    .sidebar-sched-item.selected {
      background: rgba(37, 99, 235, 0.12);
      border-color: var(--color-primary, #2563eb);
    }
    .sidebar-sched-item.paused { opacity: 0.65; }
    .sched-dot {
      width: 8px;
      height: 8px;
      border-radius: 50%;
      background: #2563eb;
      margin-top: 5px;
      flex-shrink: 0;
    }
    .sched-dot.reminder { background: #f59e0b; }
    .sched-dot.paused { background: #9ca3af; }
    .sched-item-body {
      display: flex;
      flex-direction: column;
      min-width: 0;
      flex: 1;
    }
    .sched-item-title {
      font-size: 12px;
      font-weight: 600;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }
    .sched-item-meta {
      font-size: 11px;
      color: var(--text-secondary, #697386);
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }
    .gcal-main {
      flex: 1;
      min-width: 0;
      padding: 12px;
      overflow: auto;
    }
    .gcal-drawer {
      width: 350px;
      flex-shrink: 0;
      padding: 12px 14px 12px 0;
    }
    @media (max-width: 1120px) {
      .gcal-body { flex-direction: column; }
      .gcal-sidebar, .gcal-drawer { width: 100%; padding: 12px; border-right: none; border-bottom: 1px solid var(--border-color, #e3e8ee); }
    }

    /* Day & Week Hourly Time Grid */
    .time-grid-wrap {
      border: 1px solid var(--border-color, #e3e8ee);
      border-radius: 10px;
      background: var(--bg-surface, #ffffff);
      overflow: hidden;
      display: flex;
      flex-direction: column;
    }
    .time-grid-header {
      display: grid;
      border-bottom: 1px solid var(--border-color, #e3e8ee);
      background: var(--bg-body, #f8f9fa);
    }
    .time-grid-header.day-header { grid-template-columns: 64px 1fr; }
    .time-grid-header.week-header { grid-template-columns: 64px repeat(7, 1fr); }
    .day-col-head {
      padding: 8px 6px;
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 2px;
      border-left: 1px solid var(--border-color, #e3e8ee);
      cursor: pointer;
    }
    .col-dow { font-size: 11px; font-weight: 600; text-transform: uppercase; color: var(--text-secondary, #697386); }
    .col-num {
      font-size: 18px;
      font-weight: 600;
      width: 32px;
      height: 32px;
      line-height: 32px;
      text-align: center;
      border-radius: 50%;
      color: var(--text-primary, #1a1f36);
    }
    .day-col-head.today .col-num { background: var(--color-primary, #2563eb); color: #ffffff; }
    .time-grid-scroll {
      max-height: calc(100vh - 255px);
      overflow-y: auto;
    }
    .hour-row {
      display: grid;
      min-height: 54px;
      border-bottom: 1px solid var(--border-color, #e3e8ee);
    }
    .hour-row.day-row { grid-template-columns: 64px 1fr; }
    .hour-row.week-row { grid-template-columns: 64px repeat(7, 1fr); }
    .hour-label {
      padding: 4px 8px;
      font-size: 11px;
      color: var(--text-tertiary, #8792a2);
      text-align: right;
    }
    .hour-slot {
      position: relative;
      border-left: 1px solid var(--border-color, #e3e8ee);
      padding: 3px 4px;
      display: flex;
      flex-direction: column;
      gap: 3px;
      cursor: pointer;
      min-width: 0;
    }
    .hour-slot:hover { background: rgba(37, 99, 235, 0.04); }
    .now-line {
      position: absolute;
      left: 0;
      right: 0;
      height: 2px;
      background: #ef4444;
      pointer-events: none;
      z-index: 2;
    }
    .timed-event {
      display: flex;
      align-items: center;
      gap: 6px;
      width: 100%;
      border: none;
      border-radius: 5px;
      padding: 4px 8px;
      font-size: 12px;
      text-align: left;
      cursor: pointer;
      overflow: hidden;
    }
    .timed-event.compact { padding: 2px 5px; font-size: 11px; }
    .te-time { font-weight: 600; flex-shrink: 0; opacity: 0.85; }
    .te-title { font-weight: 500; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
    .te-meta { margin-left: auto; font-size: 11px; opacity: 0.75; white-space: nowrap; }
    .more-inline { font-size: 10.5px; color: var(--color-primary, #2563eb); font-weight: 600; padding-left: 4px; }

    /* Month Grid */
    .month-grid-wrap {
      border: 1px solid var(--border-color, #e3e8ee);
      border-radius: 10px;
      background: var(--bg-surface, #ffffff);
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
      min-height: 114px;
      padding: 6px;
      border-right: 1px solid var(--border-color, #e3e8ee);
      border-bottom: 1px solid var(--border-color, #e3e8ee);
      cursor: pointer;
      display: flex;
      flex-direction: column;
      gap: 4px;
      min-width: 0;
    }
    .day-cell:nth-child(7n) { border-right: none; }
    .day-cell.other-month { opacity: 0.42; }
    .day-cell.today { background: rgba(37, 99, 235, 0.06); }
    .day-cell-head {
      display: flex;
      align-items: center;
      justify-content: space-between;
    }
    .day-num-btn {
      border: none;
      background: transparent;
      color: var(--text-primary, #1a1f36);
      font-size: 12px;
      font-weight: 600;
      width: 24px;
      height: 24px;
      border-radius: 50%;
      cursor: pointer;
    }
    .day-cell.today .day-num-btn { background: var(--color-primary, #2563eb); color: #ffffff; }
    .day-badge { font-size: 10px; color: var(--text-tertiary, #8792a2); }
    .day-events { display: flex; flex-direction: column; gap: 3px; }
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
    .more-btn {
      border: none;
      background: transparent;
      color: var(--color-primary, #2563eb);
      font-size: 11px;
      font-weight: 600;
      text-align: left;
      padding: 1px 4px;
      cursor: pointer;
    }

    /* Year Grid */
    .year-grid {
      display: grid;
      grid-template-columns: repeat(auto-fill, minmax(230px, 1fr));
      gap: 14px;
    }
    .year-month-card {
      padding: 12px;
      border-radius: 10px;
      border: 1px solid var(--border-color, #e3e8ee);
      background: var(--bg-surface, #ffffff);
      display: flex;
      flex-direction: column;
      gap: 6px;
    }
    .year-month-title {
      border: none;
      background: transparent;
      text-align: left;
      font-size: 14px;
      font-weight: 600;
      color: var(--text-primary, #1a1f36);
      cursor: pointer;
      padding: 2px 4px;
    }
    .year-month-title:hover { color: var(--color-primary, #2563eb); }

    /* Agenda View */
    .agenda-list { display: flex; flex-direction: column; gap: 14px; }
    .agenda-empty { padding: 24px; color: var(--text-secondary, #697386); background: var(--bg-surface, #ffffff); }
    .agenda-group {
      border: 1px solid var(--border-color, #e3e8ee);
      border-radius: 10px;
      background: var(--bg-surface, #ffffff);
      overflow: hidden;
    }
    .agenda-day-label {
      padding: 8px 14px;
      font-size: 12px;
      font-weight: 700;
      background: var(--bg-body, #f8f9fa);
      border-bottom: 1px solid var(--border-color, #e3e8ee);
      color: var(--text-secondary, #697386);
    }
    .agenda-day-label.today { color: var(--color-primary, #2563eb); }
    .agenda-row {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 8px;
      padding: 10px 14px;
      border-bottom: 1px solid var(--border-color, #e3e8ee);
      cursor: pointer;
    }
    .agenda-row:last-child { border-bottom: none; }
    .agenda-time { font-size: 12px; font-weight: 600; min-width: 68px; }
    .agenda-title { font-weight: 600; font-size: 13.5px; }
    .agenda-summary { font-size: 12px; opacity: 0.85; flex-basis: 100%; padding-left: 76px; }

    /* Event Pill Colors (high contrast in both light and dark themes) */
    .pill-reminder { background: #d97706; color: #ffffff; }
    .pill-recurring { background: #2563eb; color: #ffffff; }
    .pill-active { background: #059669; color: #ffffff; }
    .pill-concluded { background: #0f766e; color: #ffffff; }
    .pill-blocked { background: #dc2626; color: #ffffff; }
    .pill-run { background: #4f46e5; color: #ffffff; }

    /* Right Drawer */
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
      gap: 8px;
    }
    .panel-header h3 { margin: 0; font-size: 15px; font-weight: 600; }
    .meta-row { display: flex; gap: 6px; flex-wrap: wrap; }
    .badge {
      padding: 2px 7px;
      border-radius: 6px;
      font-size: 11px;
      font-weight: 600;
      background: var(--bg-body, #f1f5f9);
      color: var(--text-secondary, #475569);
    }
    .badge.peer { background: var(--color-primary-light, #e8f0fe); color: var(--color-primary-dark, #1e40af); }
    .time-line {
      display: flex;
      align-items: center;
      gap: 6px;
      font-size: 12px;
      color: var(--text-secondary, #697386);
    }
    .time-line mat-icon { font-size: 15px; width: 15px; height: 15px; }
    .summary-text {
      margin: 0;
      font-size: 13px;
      line-height: 1.5;
      white-space: pre-wrap;
      padding: 10px;
      border-radius: 6px;
      background: var(--bg-body, #f8f9fa);
    }
    .inspector-actions {
      display: flex;
      flex-wrap: wrap;
      gap: 8px;
    }
    .two-col { display: grid; grid-template-columns: 1fr 1fr; gap: 8px; }
    .full-width { width: 100%; }
  `]
})
export class CalendarPageComponent implements OnInit, OnDestroy {
  readonly weekdays = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'];
  readonly miniWeekdays = ['S', 'M', 'T', 'W', 'T', 'F', 'S'];
  readonly hours = Array.from({ length: 24 }, (_, i) => i);
  readonly granularities: { label: string; value: CalendarGranularity }[] = [
    { label: 'Day', value: 'day' },
    { label: 'Week', value: 'week' },
    { label: 'Month', value: 'month' },
    { label: 'Year', value: 'year' },
    { label: 'Schedule', value: 'agenda' }
  ];

  today = new Date();
  focusDate = new Date();
  miniMonth = new Date(new Date().getFullYear(), new Date().getMonth(), 1);
  granularity: CalendarGranularity = 'month';

  peers: PeerHealthSummary[] = [];
  selectedPeers: string[] = [];
  liveConnected = false;
  loading = false;

  entries: CalendarEntry[] = [];
  schedules: ScheduleItem[] = [];
  chats: ChatPickerOption[] = [];

  layers = {
    reminders: true,
    recurring: true,
    agents: true,
    blocked: true,
    runs: true
  };

  monthCells: CalendarDayCell[] = [];
  miniMonthCells: CalendarDayCell[] = [];
  weekDays: Date[] = [];
  yearMonths: YearMonthBlock[] = [];
  agendaGroups: AgendaDayGroup[] = [];
  private entriesByDay = new Map<string, CalendarEntry[]>();

  selectedEntry: CalendarEntry | null = null;
  selectedSchedule: ScheduleItem | null = null;
  showCreateForm = false;
  editingScheduleId: string | null = null;
  editingOriginalPeer: string | null = null;
  saving = false;
  modelCatalog: ModelCatalogResponse | null = null;

  draftTitle = '';
  draftKind: ScheduleKind = 'REMINDER';
  draftScheduleType: ScheduleType = 'ONCE';
  draftDueLocal = '';
  draftScheduleExpr = '30m';
  draftPeer = 'local';
  draftActionMode: ScheduleActionMode = 'NOTIFY_INBOX';
  draftPrompt = '';
  draftSessionId: string | null = null;
  draftWorkingDirectory: string | null = null;
  draftProvider = '';
  draftModel = '';
  draftAgent = '';

  private readonly subs: Subscription[] = [];

  constructor(
    private readonly kourier: KourierService,
    private readonly snackBar: MatSnackBar
  ) {}

  get currentHour(): number {
    return new Date().getHours();
  }

  get currentMinutePct(): number {
    return (new Date().getMinutes() / 60) * 100;
  }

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

  onDraftModelSelected(modelId: string): void {
    const match = (this.modelCatalog?.models || []).find(m => m.id === modelId);
    if (match?.provider) {
      this.draftProvider = match.provider;
    } else if (!modelId) {
      this.draftProvider = '';
    }
  }

  get miniMonthLabel(): string {
    return this.miniMonth.toLocaleString(undefined, { month: 'long', year: 'numeric' });
  }

  get periodLabel(): string {
    if (this.granularity === 'day') {
      return this.focusDate.toLocaleDateString(undefined, {
        weekday: 'long', month: 'long', day: 'numeric', year: 'numeric'
      });
    }
    if (this.granularity === 'week') {
      const start = this.startOfWeek(this.focusDate);
      const end = new Date(start);
      end.setDate(end.getDate() + 6);
      const sameMonth = start.getMonth() === end.getMonth();
      if (sameMonth) {
        return `${start.toLocaleString(undefined, { month: 'long' })} ${start.getDate()} – ${end.getDate()}, ${end.getFullYear()}`;
      }
      return `${start.toLocaleString(undefined, { month: 'short', day: 'numeric' })} – ${end.toLocaleString(undefined, { month: 'short', day: 'numeric', year: 'numeric' })}`;
    }
    if (this.granularity === 'year') {
      return String(this.focusDate.getFullYear());
    }
    return this.focusDate.toLocaleString(undefined, { month: 'long', year: 'numeric' });
  }

  get inspectorPeer(): string {
    return this.selectedSchedule?.targetPeer || this.selectedEntry?.peer || 'local';
  }

  get inspectorSessionId(): string | null {
    return this.selectedSchedule?.targetSessionId
      || this.selectedSchedule?.lastResultSessionId
      || this.selectedEntry?.sessionId
      || null;
  }

  get inspectorWorkingDir(): string | null {
    return this.selectedSchedule?.workingDirectory || this.selectedEntry?.workingDirectory || null;
  }

  get inspectorChatLabel(): string | null {
    const sid = this.inspectorSessionId;
    if (!sid) return null;
    if (sid.startsWith('kourier-')) {
      return `${this.selectedSchedule?.title || this.selectedEntry?.title || 'Reminder'} (dedicated chat)`;
    }
    const found = this.chats.find(c => c.sessionId === sid);
    if (found) return found.title;
    if (this.selectedSchedule?.lastOutcomeSummary?.startsWith('Chat: ')) {
      return this.selectedSchedule.lastOutcomeSummary.slice(6);
    }
    return sid.slice(0, 8) + '…';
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
      this.kourier.liveUpdates$.subscribe(() => this.loadCalendar(false, true))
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

  setGranularity(g: CalendarGranularity): void {
    this.granularity = g;
    this.loadCalendar(false);
  }

  shiftPeriod(delta: number): void {
    const next = new Date(this.focusDate);
    switch (this.granularity) {
      case 'day':
        next.setDate(next.getDate() + delta);
        break;
      case 'week':
        next.setDate(next.getDate() + delta * 7);
        break;
      case 'month':
      case 'agenda':
        next.setMonth(next.getMonth() + delta);
        break;
      case 'year':
        next.setFullYear(next.getFullYear() + delta);
        break;
    }
    this.focusDate = next;
    this.miniMonth = new Date(next.getFullYear(), next.getMonth(), 1);
    this.loadCalendar(false);
  }

  shiftMiniMonth(delta: number): void {
    this.miniMonth = new Date(this.miniMonth.getFullYear(), this.miniMonth.getMonth() + delta, 1);
    this.rebuildMiniMonth();
  }

  goToday(): void {
    this.today = new Date();
    this.focusDate = new Date();
    this.miniMonth = new Date(this.today.getFullYear(), this.today.getMonth(), 1);
    this.loadCalendar(false);
  }

  jumpToDate(d: Date): void {
    this.focusDate = new Date(d);
    this.miniMonth = new Date(d.getFullYear(), d.getMonth(), 1);
    this.loadCalendar(false);
  }

  openDayView(d: Date): void {
    this.focusDate = new Date(d);
    this.miniMonth = new Date(d.getFullYear(), d.getMonth(), 1);
    this.granularity = 'day';
    this.loadCalendar(false);
  }

  openMonthView(monthIndex: number): void {
    this.focusDate = new Date(this.focusDate.getFullYear(), monthIndex, 1);
    this.miniMonth = new Date(this.focusDate.getFullYear(), monthIndex, 1);
    this.granularity = 'month';
    this.loadCalendar(false);
  }

  loadCalendar(refreshPeers: boolean, silent = false): void {
    if (!silent) this.loading = true;
    if (refreshPeers) {
      this.kourier.getPeers(true).subscribe(p => this.kourier.updatePeers(p));
    }
    const { rangeStart, rangeEnd } = this.computeFetchRange();
    this.kourier.getCalendar(rangeStart.getTime(), rangeEnd.getTime(), this.selectedPeers).subscribe({
      next: list => {
        this.entries = list || [];
        this.rebuildViews();
        this.loading = false;
      },
      error: () => {
        this.loading = false;
      }
    });
    this.kourier.getSchedules(this.selectedPeers).subscribe(s => {
      this.schedules = s || [];
      if (this.selectedSchedule) {
        this.selectedSchedule = this.schedules.find(x => x.id === this.selectedSchedule!.id) || null;
      }
    });
    this.kourier.getChats(this.selectedPeers).subscribe(c => (this.chats = c || []));
  }

  rebuildViews(): void {
    const filtered = this.entries.filter(ev => this.isLayerEnabled(ev));
    this.entriesByDay = new Map<string, CalendarEntry[]>();
    for (const ev of filtered) {
      const k = this.dayKey(new Date(ev.startMs));
      const arr = this.entriesByDay.get(k);
      if (arr) arr.push(ev);
      else this.entriesByDay.set(k, [ev]);
    }
    this.rebuildMonthCells();
    this.rebuildMiniMonth();
    this.rebuildWeekDays();
    this.rebuildYearMonths();
    this.rebuildAgenda(filtered);
  }

  entriesAt(day: Date, hour: number): CalendarEntry[] {
    const dayList = this.entriesByDay.get(this.dayKey(day)) || [];
    return dayList.filter(e => new Date(e.startMs).getHours() === hour);
  }

  selectEntry(entry: CalendarEntry, event?: Event): void {
    event?.stopPropagation();
    this.showCreateForm = false;
    this.editingScheduleId = null;
    this.selectedEntry = entry;
    this.selectedSchedule = entry.scheduleId
      ? (this.schedules.find(s => s.id === entry.scheduleId) || null)
      : null;
  }

  inspectSchedule(s: ScheduleItem): void {
    this.showCreateForm = false;
    this.editingScheduleId = null;
    this.selectedSchedule = s;
    this.selectedEntry = null;
  }

  clearInspector(): void {
    this.selectedEntry = null;
    this.selectedSchedule = null;
  }

  openCreateModal(date: Date | null): void {
    this.selectedEntry = null;
    this.selectedSchedule = null;
    this.editingScheduleId = null;
    this.editingOriginalPeer = null;
    const target = date ? new Date(date) : new Date(Date.now() + 3_600_000);
    if (date && target.getHours() === 0 && target.getMinutes() === 0) {
      target.setHours(9, 0, 0, 0);
    }
    this.draftTitle = '';
    this.draftKind = 'REMINDER';
    this.draftScheduleType = 'ONCE';
    this.draftDueLocal = this.toDatetimeLocal(target);
    this.draftScheduleExpr = '30m';
    this.draftPeer = 'local';
    this.draftActionMode = 'NOTIFY_INBOX';
    this.draftPrompt = '';
    this.draftSessionId = null;
    this.draftWorkingDirectory = null;
    this.draftProvider = '';
    this.draftModel = '';
    this.draftAgent = '';
    this.showCreateForm = true;
  }

  openEditSchedule(s: ScheduleItem): void {
    this.editingScheduleId = s.id || null;
    this.editingOriginalPeer = s.targetPeer || 'local';
    this.draftTitle = s.title || '';
    this.draftKind = s.kind || 'RECURRING_TASK';
    this.draftScheduleType = s.scheduleType || 'INTERVAL';
    this.draftDueLocal = s.dueAt ? this.toDatetimeLocal(new Date(s.dueAt)) : this.toDatetimeLocal(new Date(Date.now() + 3_600_000));
    this.draftScheduleExpr = s.schedule || '30m';
    this.draftPeer = s.targetPeer || 'local';
    this.draftActionMode = s.actionMode || 'RUN_PROMPT';
    this.draftPrompt = s.prompt || '';
    this.draftSessionId = s.targetSessionId || null;
    this.draftWorkingDirectory = s.workingDirectory || null;
    this.draftProvider = s.provider || '';
    this.draftModel = s.model || '';
    this.draftAgent = s.agent || '';
    this.showCreateForm = true;
  }

  onDraftKindChanged(): void {
    if (this.editingScheduleId) return;
    if (this.draftKind === 'RECURRING_TASK') {
      this.draftActionMode = 'RUN_PROMPT';
      if (this.draftScheduleType === 'ONCE') {
        this.draftScheduleType = 'CRON';
        if (!this.draftScheduleExpr || this.draftScheduleExpr === '30m') {
          this.draftScheduleExpr = '0 9 * * *';
        }
      }
    }
  }

  onDraftChatPicked(sel: ChatPickerSelection): void {
    this.draftSessionId = sel.sessionId;
    this.draftWorkingDirectory = sel.workingDirectory;
    if (sel.peer) {
      this.draftPeer = sel.peer;
    }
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

    const nextPeer = this.draftPeer || 'local';
    const previousPeer = this.editingScheduleId && this.editingOriginalPeer && this.editingOriginalPeer !== nextPeer
      ? this.editingOriginalPeer
      : null;

    this.kourier.upsertSchedule({
      id: this.editingScheduleId,
      title,
      kind: this.draftKind,
      scheduleType: this.draftScheduleType,
      dueAt: dueIso,
      schedule: this.draftScheduleType !== 'ONCE' ? this.draftScheduleExpr.trim() : null,
      targetPeer: nextPeer,
      workingDirectory: this.draftWorkingDirectory,
      targetSessionId: this.draftSessionId,
      actionMode: this.draftActionMode,
      prompt: this.draftPrompt.trim() || null,
      provider: this.draftProvider.trim() || null,
      model: this.draftModel.trim() || null,
      agent: this.draftAgent.trim() || null
    }, previousPeer).subscribe({
      next: saved => {
        this.saving = false;
        this.showCreateForm = false;
        this.editingScheduleId = null;
        this.editingOriginalPeer = null;
        this.selectedSchedule = saved;
        const chatMsg = saved.targetSessionId?.startsWith('kourier-')
          ? 'Dedicated reminder chat created.'
          : 'Saved to Kourier calendar.';
        this.snackBar.open(chatMsg, 'OK', { duration: 3000 });
        this.loadCalendar(false);
      },
      error: err => {
        this.saving = false;
        this.snackBar.open(err?.error?.error || 'Failed to save schedule.', 'Dismiss', { duration: 4000 });
      }
    });
  }

  runScheduleNow(s: ScheduleItem): void {
    if (!s.id) return;
    this.kourier.scheduleAction(s.id, s.targetPeer || 'local', 'run-now').subscribe({
      next: () => {
        this.snackBar.open(`Triggered "${s.title}".`, 'OK', { duration: 2500 });
        this.loadCalendar(false);
      },
      error: () => this.snackBar.open('Failed to trigger schedule.', 'Dismiss', { duration: 3500 })
    });
  }

  scheduleAction(s: ScheduleItem, act: 'pause' | 'resume' | 'delete'): void {
    if (!s.id) return;
    this.kourier.scheduleAction(s.id, s.targetPeer || 'local', act).subscribe({
      next: () => {
        this.snackBar.open(`Schedule ${act}d.`, 'OK', { duration: 2000 });
        if (act === 'delete') {
          this.clearInspector();
        }
        this.loadCalendar(false);
      },
      error: () => this.snackBar.open(`Failed to ${act} schedule.`, 'Dismiss', { duration: 3500 })
    });
  }

  openInspectorChat(): void {
    const sid = this.inspectorSessionId;
    if (!sid) return;
    this.kourier.openInWebHarness({
      peer: this.inspectorPeer,
      source: this.selectedEntry?.source || 'kompile',
      sessionId: sid,
      workingDirectory: this.inspectorWorkingDir,
      title: this.selectedSchedule?.title || this.selectedEntry?.title || 'Chat'
    });
  }

  sourceBadge(s: ScheduleItem): string {
    switch (s.sourceStore) {
      case 'session-loop': return 'Chat /loop';
      case 'broadcast-loop': return 'Broadcast';
      case 'scheduled-loop': return 'Project /loop';
      default: return s.kind === 'REMINDER' ? 'Reminder' : 'Recurring';
    }
  }

  formatEntryKind(kind: string): string {
    switch (kind) {
      case 'REMINDER': return 'Reminder';
      case 'RECURRING_TASK': return 'Loop / Task';
      case 'AGENT_ACTIVE': return 'Live Chat';
      case 'AGENT_CONCLUDED': return 'Concluded';
      case 'AGENT_BLOCKED': return 'Blocked';
      case 'SCHEDULE_RUN': return 'Run';
      default: return kind;
    }
  }

  pillClass(ev: CalendarEntry): string {
    switch (ev.kind) {
      case 'REMINDER': return 'pill-reminder';
      case 'RECURRING_TASK': return 'pill-recurring';
      case 'AGENT_ACTIVE': return 'pill-active';
      case 'AGENT_CONCLUDED': return 'pill-concluded';
      case 'AGENT_BLOCKED': return 'pill-blocked';
      default: return 'pill-run';
    }
  }

  dateAtHour(day: Date, hour: number): Date {
    return new Date(day.getFullYear(), day.getMonth(), day.getDate(), hour, 0, 0, 0);
  }

  formatHour(h: number): string {
    if (h === 0) return '12 AM';
    if (h < 12) return `${h} AM`;
    if (h === 12) return '12 PM';
    return `${h - 12} PM`;
  }

  formatShortTime(ms: number): string {
    return new Date(ms).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
  }

  formatShortDate(iso?: string | null): string {
    return iso ? new Date(iso).toLocaleDateString([], { month: 'short', day: 'numeric' }) : '';
  }

  formatFullTime(ms: number): string {
    return new Date(ms).toLocaleString();
  }

  isSameDay(a: Date, b: Date): boolean {
    return a.getFullYear() === b.getFullYear()
      && a.getMonth() === b.getMonth()
      && a.getDate() === b.getDate();
  }

  private isLayerEnabled(ev: CalendarEntry): boolean {
    switch (ev.kind) {
      case 'REMINDER': return this.layers.reminders;
      case 'RECURRING_TASK': return this.layers.recurring;
      case 'AGENT_ACTIVE':
      case 'AGENT_CONCLUDED': return this.layers.agents;
      case 'AGENT_BLOCKED': return this.layers.blocked;
      case 'SCHEDULE_RUN': return this.layers.runs;
      default: return true;
    }
  }

  private computeFetchRange(): { rangeStart: Date; rangeEnd: Date } {
    if (this.granularity === 'day') {
      const start = new Date(this.focusDate.getFullYear(), this.focusDate.getMonth(), this.focusDate.getDate(), 0, 0, 0, 0);
      const end = new Date(start);
      end.setHours(23, 59, 59, 999);
      return { rangeStart: start, rangeEnd: end };
    }
    if (this.granularity === 'week') {
      const start = this.startOfWeek(this.focusDate);
      const end = new Date(start);
      end.setDate(end.getDate() + 6);
      end.setHours(23, 59, 59, 999);
      return { rangeStart: start, rangeEnd: end };
    }
    if (this.granularity === 'year') {
      const y = this.focusDate.getFullYear();
      return {
        rangeStart: new Date(y, 0, 1, 0, 0, 0, 0),
        rangeEnd: new Date(y, 11, 31, 23, 59, 59, 999)
      };
    }
    const first = new Date(this.focusDate.getFullYear(), this.focusDate.getMonth(), 1);
    const start = new Date(first);
    start.setDate(first.getDate() - first.getDay());
    start.setHours(0, 0, 0, 0);
    const end = new Date(start);
    end.setDate(start.getDate() + 41);
    end.setHours(23, 59, 59, 999);
    return { rangeStart: start, rangeEnd: end };
  }

  private rebuildMonthCells(): void {
    const year = this.focusDate.getFullYear();
    const month = this.focusDate.getMonth();
    this.monthCells = this.buildMonthMatrix(year, month);
  }

  private rebuildMiniMonth(): void {
    this.miniMonthCells = this.buildMonthMatrix(this.miniMonth.getFullYear(), this.miniMonth.getMonth());
  }

  private rebuildWeekDays(): void {
    const start = this.startOfWeek(this.focusDate);
    this.weekDays = Array.from({ length: 7 }, (_, i) => {
      const d = new Date(start);
      d.setDate(start.getDate() + i);
      return d;
    });
  }

  private rebuildYearMonths(): void {
    if (this.granularity !== 'year') {
      this.yearMonths = [];
      return;
    }
    const y = this.focusDate.getFullYear();
    this.yearMonths = Array.from({ length: 12 }, (_, m) => ({
      monthIndex: m,
      label: new Date(y, m, 1).toLocaleString(undefined, { month: 'long' }),
      cells: this.buildMonthMatrix(y, m)
    }));
  }

  private rebuildAgenda(filtered: CalendarEntry[]): void {
    const map = new Map<string, AgendaDayGroup>();
    const todayKey = this.dayKey(this.today);
    for (const ev of filtered) {
      const d = new Date(ev.startMs);
      const k = this.dayKey(d);
      let grp = map.get(k);
      if (!grp) {
        grp = {
          key: k,
          label: d.toLocaleDateString(undefined, { weekday: 'long', month: 'long', day: 'numeric', year: 'numeric' }),
          isToday: k === todayKey,
          entries: []
        };
        map.set(k, grp);
      }
      grp.entries.push(ev);
    }
    this.agendaGroups = Array.from(map.values());
  }

  private buildMonthMatrix(year: number, month: number): CalendarDayCell[] {
    const first = new Date(year, month, 1);
    const start = new Date(first);
    start.setDate(first.getDate() - first.getDay());
    const todayKey = this.dayKey(this.today);
    const focusKey = this.dayKey(this.focusDate);
    const cells: CalendarDayCell[] = [];
    for (let i = 0; i < 42; i++) {
      const d = new Date(start);
      d.setDate(start.getDate() + i);
      const key = this.dayKey(d);
      cells.push({
        date: d,
        key,
        inCurrentMonth: d.getMonth() === month,
        isToday: key === todayKey,
        isSelected: key === focusKey,
        entries: this.entriesByDay.get(key) || []
      });
    }
    return cells;
  }

  private startOfWeek(d: Date): Date {
    const start = new Date(d.getFullYear(), d.getMonth(), d.getDate());
    start.setDate(start.getDate() - start.getDay());
    start.setHours(0, 0, 0, 0);
    return start;
  }

  private dayKey(d: Date): string {
    return `${d.getFullYear()}-${d.getMonth() + 1}-${d.getDate()}`;
  }

  private toDatetimeLocal(d: Date): string {
    const pad = (n: number) => String(n).padStart(2, '0');
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
  }
}

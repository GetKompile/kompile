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
import { FormsModule } from '@angular/forms';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatSelectModule } from '@angular/material/select';
import { ChatPickerOption } from '../../services/kourier.service';

export interface ChatPickerSelection {
  sessionId: string | null;
  workingDirectory: string | null;
  peer: string;
}

/**
 * Searchable chat selector so users pick a relevant chat by human-readable title/project
 * (or opt into a dedicated persistent reminder chat) instead of typing raw session UUIDs.
 */
@Component({
  selector: 'app-chat-session-picker',
  standalone: true,
  imports: [CommonModule, FormsModule, MatFormFieldModule, MatIconModule, MatInputModule, MatSelectModule],
  template: `
    <div class="chat-picker" data-testid="chat-session-picker">
      <mat-form-field appearance="outline" class="full-width">
        <mat-label>Relevant Chat</mat-label>
        <mat-select
          [value]="selectedSessionId || DEDICATED_SENTINEL"
          (selectionChange)="onSelect($event.value)"
          data-testid="chat-picker-select">
          <mat-select-trigger>
            {{ selectedSessionId ? (selectedChat?.title || 'Linked chat') : 'Dedicated chat (auto-reused on repeat)' }}
          </mat-select-trigger>
          <div class="picker-search-wrap" (click)="$event.stopPropagation()">
            <mat-icon>search</mat-icon>
            <input
              type="text"
              class="picker-search-input"
              placeholder="Search chats by title, project, or peer..."
              [(ngModel)]="filterText"
              (keydown)="$event.stopPropagation()" />
          </div>
          <mat-option [value]="DEDICATED_SENTINEL">
            <span class="opt-line">
              <mat-icon class="opt-icon dedicated">auto_awesome</mat-icon>
              <span class="opt-title">Dedicated chat for this reminder/task (auto-reused on repeat)</span>
            </span>
          </mat-option>
          <mat-option *ngFor="let chat of filteredChats" [value]="chat.sessionId">
            <span class="opt-line">
              <span class="opt-dot" [class.live]="chat.status === 'ACTIVE'"></span>
              <span class="opt-title">{{ chat.title || chat.sessionId }}</span>
              <span class="opt-meta">
                {{ chat.peer === 'local' ? 'Local' : chat.peer }}
                · {{ chat.sourceDisplayName || chat.source }}
                <ng-container *ngIf="chat.projectName"> · {{ chat.projectName }}</ng-container>
              </span>
            </span>
          </mat-option>
        </mat-select>
        <mat-hint *ngIf="!selectedSessionId">
          Starts &amp; maintains a dedicated chat for this reminder; recurring triggers stay in the same chat.
        </mat-hint>
        <mat-hint *ngIf="selectedSessionId && selectedChat">
          Linked to {{ selectedChat.title }} ({{ selectedChat.projectName || selectedChat.sourceDisplayName }})
        </mat-hint>
      </mat-form-field>
    </div>
  `,
  styles: [`
    .chat-picker { width: 100%; }
    .full-width { width: 100%; }
    .picker-search-wrap {
      display: flex;
      align-items: center;
      gap: 6px;
      padding: 8px 12px;
      border-bottom: 1px solid var(--border-color, #e3e8ee);
      position: sticky;
      top: 0;
      z-index: 2;
      background: var(--bg-surface, #ffffff);
    }
    .picker-search-wrap mat-icon {
      font-size: 16px;
      width: 16px;
      height: 16px;
      color: var(--text-secondary, #697386);
    }
    .picker-search-input {
      border: none;
      outline: none;
      background: transparent;
      color: var(--text-primary, #1a1f36);
      font-size: 13px;
      width: 100%;
    }
    .opt-line {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      max-width: 100%;
    }
    .opt-icon.dedicated {
      font-size: 15px;
      width: 15px;
      height: 15px;
      color: #f59e0b;
    }
    .opt-dot {
      width: 7px;
      height: 7px;
      border-radius: 50%;
      background: #9ca3af;
      flex-shrink: 0;
    }
    .opt-dot.live { background: #10b981; }
    .opt-title {
      font-weight: 500;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
      max-width: 240px;
    }
    .opt-meta {
      font-size: 11px;
      color: var(--text-secondary, #697386);
      white-space: nowrap;
    }
  `]
})
export class ChatSessionPickerComponent {
  readonly DEDICATED_SENTINEL = '__DEDICATED__';

  @Input() chats: ChatPickerOption[] = [];
  @Input() selectedSessionId: string | null | undefined = null;
  @Input() targetPeer = 'local';
  @Output() selectionChange = new EventEmitter<ChatPickerSelection>();

  filterText = '';

  get filteredChats(): ChatPickerOption[] {
    const q = this.filterText.trim().toLowerCase();
    let list = this.chats || [];
    if (this.targetPeer && this.targetPeer !== 'all') {
      const samePeer = list.filter(c => c.peer === this.targetPeer);
      if (samePeer.length > 0) {
        list = samePeer;
      }
    }
    if (!q) return list.slice(0, 60);
    return list.filter(c =>
      (c.title || '').toLowerCase().includes(q)
      || (c.projectName || '').toLowerCase().includes(q)
      || (c.sourceDisplayName || c.source || '').toLowerCase().includes(q)
      || (c.peer || '').toLowerCase().includes(q)
    ).slice(0, 60);
  }

  get selectedChat(): ChatPickerOption | undefined {
    if (!this.selectedSessionId) return undefined;
    return (this.chats || []).find(c => c.sessionId === this.selectedSessionId);
  }

  onSelect(value: string): void {
    if (!value || value === this.DEDICATED_SENTINEL) {
      this.selectionChange.emit({
        sessionId: null,
        workingDirectory: null,
        peer: this.targetPeer || 'local'
      });
      return;
    }
    const found = (this.chats || []).find(c => c.sessionId === value);
    this.selectionChange.emit({
      sessionId: value,
      workingDirectory: found?.workingDirectory || null,
      peer: found?.peer || this.targetPeer || 'local'
    });
  }
}

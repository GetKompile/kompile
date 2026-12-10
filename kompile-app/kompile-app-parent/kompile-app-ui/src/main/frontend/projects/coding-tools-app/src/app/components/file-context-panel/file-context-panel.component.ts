/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Component, EventEmitter, Input, OnChanges, OnDestroy, OnInit, Output, SimpleChanges } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { RouterModule } from '@angular/router';
import { MatIconModule } from '@angular/material/icon';
import { MatButtonModule } from '@angular/material/button';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { Subscription } from 'rxjs';
import {
  CodingToolsService,
  FileContextResponse
} from '../../services/coding-tools.service';
import { CodingLiveRefreshService } from '../../services/coding-live-refresh.service';

@Component({
  standalone: true,
  selector: 'app-file-context-panel',
  imports: [
    CommonModule,
    FormsModule,
    RouterModule,
    MatIconModule,
    MatButtonModule,
    MatTooltipModule,
    MatProgressSpinnerModule
  ],
  templateUrl: './file-context-panel.component.html',
  styleUrls: ['./file-context-panel.component.css']
})
export class FileContextPanelComponent implements OnInit, OnChanges, OnDestroy {
  @Input() filePath: string | null = null;
  @Input() projectDirectory?: string | null;
  @Input() projectId?: string | null;
  @Input() sessionId?: string | null;
  @Input() compact = false;

  @Output() selectFile = new EventEmitter<string>();

  context: FileContextResponse | null = null;
  loading = false;
  error = '';

  showRawMcp = false;
  noteDraft = '';
  noteAuthor = 'reviewer';
  savingNote = false;
  noteError = '';
  private readonly liveSubs = new Subscription();

  constructor(
    private readonly codingTools: CodingToolsService,
    private readonly liveRefresh: CodingLiveRefreshService
  ) {}

  ngOnInit(): void {
    this.liveSubs.add(this.liveRefresh.updates$.subscribe(ev => {
      if (!this.liveRefresh.autoRefresh || !this.filePath) return;
      const cur = this.filePath.replace(/\\/g, '/');
      const hit = !ev.changedFiles?.length
        || ev.changedFiles.some(f => {
          const norm = f.replace(/\\/g, '/');
          return norm === cur || norm.endsWith('/' + cur) || cur.endsWith('/' + norm);
        });
      if (hit) {
        this.load(true);
      }
    }));
    this.liveSubs.add(this.liveRefresh.manualRefresh$.subscribe(() => {
      if (this.filePath) {
        this.load(true);
      }
    }));
  }

  ngOnDestroy(): void {
    this.liveSubs.unsubscribe();
  }

  ngOnChanges(changes: SimpleChanges): void {
    if (changes['filePath'] || changes['projectDirectory'] || changes['projectId']) {
      if (this.filePath && this.filePath.trim()) {
        this.load();
      } else {
        this.context = null;
        this.error = '';
      }
    }
  }

  load(silent = false): void {
    const fp = (this.filePath || '').trim();
    if (!fp) return;
    if (!silent) {
      this.loading = true;
    }
    this.error = '';
    this.codingTools.getFileContext(
      fp,
      this.projectDirectory || undefined,
      this.projectId || undefined
    ).subscribe({
      next: res => {
        this.context = res;
        this.loading = false;
      },
      error: err => {
        this.error = err?.error?.error || err?.message || 'Failed to load file context.';
        this.loading = false;
      }
    });
  }

  addNote(): void {
    const body = this.noteDraft.trim();
    if (!body || !this.filePath) return;
    this.savingNote = true;
    this.noteError = '';
    this.codingTools.addFileNote({
      filePath: this.filePath,
      content: body,
      author: this.noteAuthor.trim() || 'reviewer',
      sessionId: this.sessionId || undefined,
      projectDirectory: this.projectDirectory || undefined,
      projectId: this.projectId || undefined
    }).subscribe({
      next: res => {
        this.context = res.context;
        this.noteDraft = '';
        this.savingNote = false;
      },
      error: err => {
        this.noteError = err?.error?.error || err?.message || 'Failed to save note.';
        this.savingNote = false;
      }
    });
  }

  deleteNote(noteId: string): void {
    if (!this.filePath || !noteId) return;
    this.noteError = '';
    this.codingTools.deleteFileNote(
      noteId,
      this.filePath,
      this.projectDirectory || undefined,
      this.projectId || undefined
    ).subscribe({
      next: res => {
        this.context = res.context;
      },
      error: err => {
        this.noteError = err?.error?.error || err?.message || 'Failed to delete note.';
      }
    });
  }

  copyRendered(): void {
    if (navigator?.clipboard && this.context?.rendered) {
      navigator.clipboard.writeText(this.context.rendered).catch(() => {});
    }
  }

  formatBytes(bytes: number): string {
    if (!bytes || bytes <= 0) return '0 B';
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  }

  formatTime(ts?: string | null): string {
    if (!ts) return '';
    try {
      const d = new Date(ts);
      return isNaN(d.getTime()) ? ts : d.toLocaleString();
    } catch {
      return ts;
    }
  }
}

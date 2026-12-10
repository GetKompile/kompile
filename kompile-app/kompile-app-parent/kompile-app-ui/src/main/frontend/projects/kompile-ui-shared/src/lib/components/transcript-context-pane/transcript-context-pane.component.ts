/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import {
  Component,
  ElementRef,
  EventEmitter,
  Input,
  OnChanges,
  OnDestroy,
  Output,
  SimpleChanges,
  ViewChild
} from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { RouterModule } from '@angular/router';
import { MatIconModule } from '@angular/material/icon';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { Subscription } from 'rxjs';
import {
  DiffIndexService,
  TranscriptContextResponse,
  TranscriptContextTurn
} from '../../services/diff-index.service';

/**
 * Reusable side-by-side conversation transcript context viewer anchored to where a
 * diff/change occurred, allowing users to browse earlier and later surrounding turns
 * without leaving the diff view.
 */
@Component({
  standalone: true,
  selector: 'app-transcript-context-pane',
  imports: [
    CommonModule,
    FormsModule,
    RouterModule,
    MatIconModule,
    MatTooltipModule,
    MatProgressSpinnerModule
  ],
  templateUrl: './transcript-context-pane.component.html',
  styleUrls: ['./transcript-context-pane.component.css']
})
export class TranscriptContextPaneComponent implements OnChanges, OnDestroy {
  @Input() entryId?: string | null;
  @Input() sessionId?: string | null;
  @Input() timestamp?: string | null;
  @Input() filePath?: string | null;
  @Input() source?: string | null;
  @Input() conversationTitle?: string | null;
  @Input() highlightFilePath?: string | null;
  @Input() openReviewRoute?: string[] | null;
  @Input() compact = false;
  @Input() initialBefore = 4;
  @Input() initialAfter = 4;
  @Input() pageStep = 8;

  @Output() selectFile = new EventEmitter<string>();

  @ViewChild('scrollContainer') scrollContainer?: ElementRef<HTMLDivElement>;

  context: TranscriptContextResponse | null = null;
  turns: TranscriptContextTurn[] = [];
  windowStart = 0;
  windowEnd = -1;
  hasEarlier = false;
  hasLater = false;

  loading = false;
  loadingEarlier = false;
  loadingLater = false;
  error = '';
  filterText = '';
  pulseAnchor = false;
  expandedTurns: Record<number, boolean> = {};

  private lastRequestKey = '';
  private activeSub?: Subscription;
  private pageSub?: Subscription;
  private pulseTimer?: ReturnType<typeof setTimeout>;

  readonly collapseThreshold = 900;

  constructor(private readonly diffIndex: DiffIndexService) {}

  ngOnChanges(changes: SimpleChanges): void {
    const relevant =
      changes['entryId'] ||
      changes['sessionId'] ||
      changes['timestamp'] ||
      changes['filePath'] ||
      changes['source'];
    if (!relevant) {
      return;
    }
    const key = [
      this.entryId || '',
      this.sessionId || '',
      this.timestamp || '',
      this.filePath || '',
      this.source || ''
    ].join('|');
    if (key === this.lastRequestKey) {
      return;
    }
    this.lastRequestKey = key;
    this.loadCenteredWindow();
  }

  ngOnDestroy(): void {
    this.activeSub?.unsubscribe();
    this.pageSub?.unsubscribe();
    if (this.pulseTimer) {
      clearTimeout(this.pulseTimer);
    }
  }

  loadCenteredWindow(): void {
    this.activeSub?.unsubscribe();
    this.pageSub?.unsubscribe();
    this.error = '';
    this.filterText = '';
    this.expandedTurns = {};

    const entryId = this.entryId?.trim() || '';
    const sessionId = this.sessionId?.trim() || '';
    if (!entryId && !sessionId) {
      this.context = null;
      this.turns = [];
      this.loading = false;
      return;
    }

    this.loading = true;
    const obs = entryId
      ? this.diffIndex.getEntryTranscriptContext(entryId, {
          before: this.initialBefore,
          after: this.initialAfter
        })
      : this.diffIndex.getSessionTranscriptContext(sessionId, {
          timestamp: this.timestamp,
          filePath: this.filePath,
          source: this.source,
          before: this.initialBefore,
          after: this.initialAfter
        });

    this.activeSub = obs.subscribe({
      next: res => {
        this.context = res;
        this.turns = res.turns || [];
        this.windowStart = res.windowStart;
        this.windowEnd = res.windowEnd;
        this.hasEarlier = res.hasEarlier;
        this.hasLater = res.hasLater;
        this.loading = false;
        this.scheduleScrollToAnchor(false);
      },
      error: err => {
        this.error = err?.error?.error || err?.message || 'Failed to load conversation transcript context.';
        this.context = null;
        this.turns = [];
        this.loading = false;
      }
    });
  }

  loadEarlier(): void {
    if (this.loadingEarlier || !this.hasEarlier || !this.context?.available) {
      return;
    }
    const fetchStart = Math.max(0, this.windowStart - this.pageStep);
    const fetchCount = this.windowStart - fetchStart;
    if (fetchCount <= 0) {
      this.hasEarlier = false;
      return;
    }

    const scroller = this.scrollContainer?.nativeElement;
    const prevScrollHeight = scroller ? scroller.scrollHeight : 0;
    const prevScrollTop = scroller ? scroller.scrollTop : 0;

    this.loadingEarlier = true;
    this.pageSub?.unsubscribe();
    this.pageSub = this.fetchSlice(fetchStart, fetchCount).subscribe({
      next: res => {
        const incoming = (res.turns || []).filter(t => t.index < this.windowStart);
        if (incoming.length > 0) {
          this.turns = [...incoming, ...this.turns];
          this.windowStart = incoming[0].index;
          this.hasEarlier = this.windowStart > 0;
        } else {
          this.hasEarlier = false;
        }
        this.loadingEarlier = false;
        if (scroller) {
          requestAnimationFrame(() => {
            const delta = scroller.scrollHeight - prevScrollHeight;
            scroller.scrollTop = prevScrollTop + delta;
          });
        }
      },
      error: () => {
        this.loadingEarlier = false;
      }
    });
  }

  loadLater(): void {
    if (this.loadingLater || !this.hasLater || !this.context?.available) {
      return;
    }
    const fetchStart = this.windowEnd + 1;
    const remaining = this.context.totalTurns - fetchStart;
    if (remaining <= 0) {
      this.hasLater = false;
      return;
    }
    const fetchCount = Math.min(this.pageStep, remaining);

    this.loadingLater = true;
    this.pageSub?.unsubscribe();
    this.pageSub = this.fetchSlice(fetchStart, fetchCount).subscribe({
      next: res => {
        const incoming = (res.turns || []).filter(t => t.index > this.windowEnd);
        if (incoming.length > 0) {
          this.turns = [...this.turns, ...incoming];
          this.windowEnd = incoming[incoming.length - 1].index;
          this.hasLater = this.windowEnd < (this.context?.totalTurns ?? 0) - 1;
        } else {
          this.hasLater = false;
        }
        this.loadingLater = false;
      },
      error: () => {
        this.loadingLater = false;
      }
    });
  }

  jumpToAnchor(): void {
    if (!this.context?.available || this.context.anchorTurnIndex < 0) {
      return;
    }
    const idx = this.context.anchorTurnIndex;
    if (idx < this.windowStart || idx > this.windowEnd) {
      this.loadCenteredWindow();
      return;
    }
    this.filterText = '';
    this.scheduleScrollToAnchor(true);
  }

  get filteredTurns(): TranscriptContextTurn[] {
    const q = this.filterText.trim().toLowerCase();
    if (!q) {
      return this.turns;
    }
    return this.turns.filter(t =>
      t.content.toLowerCase().includes(q) ||
      t.role.toLowerCase().includes(q) ||
      t.touchedFiles.some(f => f.toLowerCase().includes(q))
    );
  }

  get displayTitle(): string {
    return (
      this.context?.conversationTitle ||
      this.conversationTitle ||
      this.shortId(this.effectiveSessionId) ||
      'Conversation Transcript'
    );
  }

  get effectiveSessionId(): string | null {
    return this.context?.sessionId || this.sessionId || null;
  }

  get earlierCount(): number {
    return Math.max(0, this.windowStart);
  }

  get laterCount(): number {
    if (!this.context) return 0;
    return Math.max(0, this.context.totalTurns - 1 - this.windowEnd);
  }

  isLongTurn(turn: TranscriptContextTurn): boolean {
    return !turn.anchor && turn.content.length > this.collapseThreshold;
  }

  isExpanded(turn: TranscriptContextTurn): boolean {
    return turn.anchor || !!this.expandedTurns[turn.index];
  }

  toggleExpand(turn: TranscriptContextTurn): void {
    this.expandedTurns[turn.index] = !this.expandedTurns[turn.index];
  }

  displayContent(turn: TranscriptContextTurn): string {
    if (!this.isLongTurn(turn) || this.isExpanded(turn)) {
      return turn.content;
    }
    return turn.content.slice(0, this.collapseThreshold).trimEnd() + '\n…';
  }

  displayPath(fp: string): string {
    const parts = fp.replace(/\\/g, '/').split('/');
    return parts.length > 2 ? parts.slice(-2).join('/') : fp;
  }

  onClickTouchedFile(fp: string): void {
    if (this.selectFile.observed) {
      this.selectFile.emit(fp);
    }
  }

  shortId(id?: string | null): string {
    if (!id) return '';
    return id.length > 10 ? id.slice(0, 8) : id;
  }

  anchorReasonLabel(reason?: string | null): string {
    switch (reason) {
      case 'timestamp_file': return 'Matched by timestamp + file';
      case 'timestamp': return 'Matched by timestamp';
      case 'file_mention': return 'Matched by filename mention';
      case 'snippet': return 'Matched by code snippet';
      case 'latest': return 'Latest turn in transcript';
      default: return 'Anchored to change';
    }
  }

  formatTime(iso?: string | null): string {
    if (!iso) return '';
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return iso;
    return d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', second: '2-digit' });
  }

  trackByIndex(_i: number, turn: TranscriptContextTurn): number {
    return turn.index;
  }

  private fetchSlice(startIndex: number, count: number) {
    const entryId = this.entryId?.trim() || '';
    const sessionId = this.effectiveSessionId?.trim() || '';
    if (entryId) {
      return this.diffIndex.getEntryTranscriptContext(entryId, { startIndex, count });
    }
    return this.diffIndex.getSessionTranscriptContext(sessionId, {
      timestamp: this.timestamp,
      filePath: this.filePath,
      source: this.source,
      startIndex,
      count
    });
  }

  private scheduleScrollToAnchor(pulse: boolean): void {
    setTimeout(() => {
      const container = this.scrollContainer?.nativeElement;
      if (!container) return;
      const anchorEl = container.querySelector('[data-anchor-turn="true"]') as HTMLElement | null;
      if (anchorEl) {
        anchorEl.scrollIntoView({ behavior: pulse ? 'smooth' : 'auto', block: 'center' });
        if (pulse) {
          this.pulseAnchor = true;
          if (this.pulseTimer) clearTimeout(this.pulseTimer);
          this.pulseTimer = setTimeout(() => {
            this.pulseAnchor = false;
          }, 900);
        }
      }
    }, 30);
  }
}

/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { ChangeDetectionStrategy, Component, EventEmitter, Input, OnChanges, Output, SimpleChanges } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { MatIconModule } from '@angular/material/icon';
import { MatButtonModule } from '@angular/material/button';
import { MatTooltipModule } from '@angular/material/tooltip';
import { ReviewComment } from '../../services/coding-tools.service';

export type DiffViewMode = 'unified' | 'split';

export interface ParsedDiffLine {
  type: 'hunk' | 'add' | 'remove' | 'context';
  oldLine: number | null;
  newLine: number | null;
  text: string;
  hunkHeader?: string;
}

export interface SplitDiffRow {
  isHunk: boolean;
  hunkText?: string;
  left: ParsedDiffLine | null;
  right: ParsedDiffLine | null;
}

export interface NewInlineCommentEvent {
  filePath: string;
  side: string;
  lineNumber: number;
  hunkHeader?: string;
  body: string;
}

export interface UpdateInlineCommentEvent {
  commentId: string;
  resolved?: boolean;
  replyBody?: string;
}

@Component({
  standalone: true,
  selector: 'app-pr-diff-viewer',
  imports: [CommonModule, FormsModule, MatIconModule, MatButtonModule, MatTooltipModule],
  templateUrl: './pr-diff-viewer.component.html',
  styleUrls: ['./pr-diff-viewer.component.css'],
  changeDetection: ChangeDetectionStrategy.OnPush
})
export class PrDiffViewerComponent implements OnChanges {
  @Input() filePath = '';
  @Input() displayPath = '';
  @Input() changeType = 'MODIFIED';
  @Input() unifiedDiff: string | null = null;
  @Input() oldString: string | null = null;
  @Input() newString: string | null = null;
  @Input() linesAdded = 0;
  @Input() linesRemoved = 0;
  @Input() viewMode: DiffViewMode = 'unified';
  @Input() viewed = false;
  @Input() reviewEnabled = true;
  @Input() showImpactButton = false;
  @Input() showContextButton = false;
  @Input() collapsed = false;
  @Input() comments: ReviewComment[] = [];
  @Input() badges: string[] = [];

  @Output() viewedChange = new EventEmitter<boolean>();
  @Output() addComment = new EventEmitter<NewInlineCommentEvent>();
  @Output() updateComment = new EventEmitter<UpdateInlineCommentEvent>();
  @Output() deleteComment = new EventEmitter<string>();
  @Output() inspectImpact = new EventEmitter<string>();
  @Output() inspectContext = new EventEmitter<string>();

  private static readonly MAX_AUTO_PARSE_CHARS = 500_000;
  private static readonly INITIAL_VISIBLE_LINES = 250;
  private static readonly SHOW_MORE_STEP = 500;

  lines: ParsedDiffLine[] = [];
  visibleLines: ParsedDiffLine[] = [];
  splitRows: SplitDiffRow[] = [];
  visibleSplitRows: SplitDiffRow[] = [];
  statBlocks: ('add' | 'remove' | 'neutral')[] = [];

  deferredLargeDiff = false;
  rawDiffBytes = 0;
  forceFullParse = false;
  visibleLineLimit = PrDiffViewerComponent.INITIAL_VISIBLE_LINES;
  private commentsBySideLine = new Map<string, ReviewComment[]>();
  private parsedContentSignature = '';

  // Inline comment composer state
  composerKey: string | null = null;
  composerSide: string = 'new';
  composerLine = 0;
  composerHunk = '';
  composerText = '';

  // Reply inputs keyed by comment id
  replyOpen: Record<string, boolean> = {};
  replyDraft: Record<string, string> = {};
  expandedResolved: Record<string, boolean> = {};

  ngOnChanges(changes: SimpleChanges): void {
    const contentChanged = !!(changes['unifiedDiff'] || changes['oldString'] || changes['newString']);
    if (contentChanged) {
      this.forceFullParse = false;
      this.visibleLineLimit = PrDiffViewerComponent.INITIAL_VISIBLE_LINES;
      this.recomputeDiffLines();
    } else if (changes['viewMode'] || changes['collapsed']) {
      this.rebuildVisibleWindow();
    }
    if (changes['comments'] || changes['filePath'] || changes['displayPath']) {
      this.rebuildCommentIndex();
    }
    if (changes['linesAdded'] || changes['linesRemoved'] || !this.statBlocks.length) {
      this.statBlocks = buildStatBlocks(this.linesAdded, this.linesRemoved);
    }
  }

  private recomputeDiffLines(): void {
    const uLen = this.unifiedDiff?.length || 0;
    const rawLen = uLen > 0 ? uLen : ((this.oldString?.length || 0) + (this.newString?.length || 0));
    this.rawDiffBytes = rawLen;

    if (!this.forceFullParse && rawLen > PrDiffViewerComponent.MAX_AUTO_PARSE_CHARS) {
      this.deferredLargeDiff = true;
      this.lines = [];
      this.visibleLines = [];
      this.splitRows = [];
      this.visibleSplitRows = [];
      return;
    }

    this.deferredLargeDiff = false;
    const sig = `${uLen}:${this.oldString?.length || 0}:${this.newString?.length || 0}:${this.filePath}`;
    if (sig !== this.parsedContentSignature || this.lines.length === 0) {
      this.lines = parseDiffToLines(this.unifiedDiff, this.oldString, this.newString);
      this.splitRows = [];
      this.parsedContentSignature = sig;
    }
    this.rebuildVisibleWindow();
  }

  private rebuildVisibleWindow(): void {
    if (this.collapsed || this.deferredLargeDiff) {
      this.visibleLines = [];
      this.visibleSplitRows = [];
      return;
    }
    this.visibleLines = this.lines.length > this.visibleLineLimit
      ? this.lines.slice(0, this.visibleLineLimit)
      : this.lines;

    if (this.viewMode === 'split') {
      if (this.splitRows.length === 0 && this.lines.length > 0) {
        this.splitRows = buildSplitRows(this.lines);
      }
      this.visibleSplitRows = this.splitRows.length > this.visibleLineLimit
        ? this.splitRows.slice(0, this.visibleLineLimit)
        : this.splitRows;
    } else {
      this.visibleSplitRows = [];
    }
  }

  renderLargeDiffNow(): void {
    this.forceFullParse = true;
    this.recomputeDiffLines();
  }

  showMoreLines(): void {
    this.visibleLineLimit += PrDiffViewerComponent.SHOW_MORE_STEP;
    this.rebuildVisibleWindow();
  }

  showAllLines(): void {
    this.visibleLineLimit = Math.max(this.lines.length, this.splitRows.length, this.visibleLineLimit);
    this.rebuildVisibleWindow();
  }

  get hiddenLineCount(): number {
    const total = this.viewMode === 'split' ? this.splitRows.length : this.lines.length;
    const shown = this.viewMode === 'split' ? this.visibleSplitRows.length : this.visibleLines.length;
    return Math.max(0, total - shown);
  }

  get totalRowCount(): number {
    return this.viewMode === 'split' ? this.splitRows.length : this.lines.length;
  }

  formatSizeMB(chars: number): string {
    return (chars / (1024 * 1024)).toFixed(1) + ' MB';
  }

  trackByIndex(idx: number): number {
    return idx;
  }

  private rebuildCommentIndex(): void {
    const map = new Map<string, ReviewComment[]>();
    for (const c of this.fileComments) {
      if (c.lineNumber == null) continue;
      const side = !c.side || c.side === 'unified' ? 'any' : c.side;
      const key = `${side}:${c.lineNumber}`;
      const list = map.get(key);
      if (list) list.push(c);
      else map.set(key, [c]);
    }
    this.commentsBySideLine = map;
  }

  get titlePath(): string {
    return this.displayPath || this.filePath || '(unknown file)';
  }

  get fileComments(): ReviewComment[] {
    return (this.comments || []).filter(c => !c.filePath || c.filePath === this.filePath || c.filePath === this.displayPath);
  }

  get unresolvedCount(): number {
    return this.fileComments.filter(c => !c.resolved).length;
  }

  toggleCollapse(): void {
    this.collapsed = !this.collapsed;
    this.rebuildVisibleWindow();
  }

  onViewedToggle(checked: boolean): void {
    this.viewed = checked;
    if (checked) {
      this.collapsed = true;
    }
    this.viewedChange.emit(checked);
  }

  openComposer(side: string, lineNumber: number | null, hunkHeader?: string): void {
    if (!this.reviewEnabled || lineNumber == null) return;
    const key = `${side}:${lineNumber}`;
    if (this.composerKey === key) {
      this.cancelComposer();
      return;
    }
    this.composerKey = key;
    this.composerSide = side;
    this.composerLine = lineNumber;
    this.composerHunk = hunkHeader || '';
    this.composerText = '';
  }

  cancelComposer(): void {
    this.composerKey = null;
    this.composerText = '';
  }

  submitComposer(): void {
    const body = this.composerText.trim();
    if (!body) return;
    this.addComment.emit({
      filePath: this.filePath || this.displayPath,
      side: this.composerSide,
      lineNumber: this.composerLine,
      hunkHeader: this.composerHunk || undefined,
      body
    });
    this.cancelComposer();
  }

  commentsForLine(line: ParsedDiffLine): ReviewComment[] {
    if (this.commentsBySideLine.size === 0) return [];
    const lineNum = line.type === 'remove' ? line.oldLine : (line.newLine ?? line.oldLine);
    if (lineNum == null) return [];
    const expectedSide = line.type === 'remove' ? 'old' : 'new';
    const exact = this.commentsBySideLine.get(`${expectedSide}:${lineNum}`);
    const anySide = this.commentsBySideLine.get(`any:${lineNum}`);
    if (!exact && !anySide) return [];
    if (exact && !anySide) return exact;
    if (!exact && anySide) return anySide;
    return [...exact!, ...anySide!];
  }

  commentsForSplitRow(row: SplitDiffRow): ReviewComment[] {
    const out: ReviewComment[] = [];
    const seen = new Set<string>();
    for (const sideLine of [row.left, row.right]) {
      if (!sideLine) continue;
      for (const c of this.commentsForLine(sideLine)) {
        if (!seen.has(c.id)) {
          seen.add(c.id);
          out.push(c);
        }
      }
    }
    return out;
  }

  isComposerOpenFor(line: ParsedDiffLine): boolean {
    const side = line.type === 'remove' ? 'old' : 'new';
    const num = line.type === 'remove' ? line.oldLine : (line.newLine ?? line.oldLine);
    return this.composerKey === `${side}:${num}`;
  }

  isComposerOpenForSplitRow(row: SplitDiffRow): boolean {
    return (row.left != null && this.isComposerOpenFor(row.left))
      || (row.right != null && this.isComposerOpenFor(row.right));
  }

  toggleReply(commentId: string): void {
    this.replyOpen[commentId] = !this.replyOpen[commentId];
  }

  submitReply(commentId: string): void {
    const body = (this.replyDraft[commentId] || '').trim();
    if (!body) return;
    this.updateComment.emit({ commentId, replyBody: body });
    this.replyDraft[commentId] = '';
    this.replyOpen[commentId] = false;
  }

  toggleResolve(comment: ReviewComment): void {
    this.updateComment.emit({ commentId: comment.id, resolved: !comment.resolved });
  }

  onDeleteComment(commentId: string): void {
    this.deleteComment.emit(commentId);
  }

  copyPath(): void {
    if (navigator?.clipboard && this.titlePath) {
      navigator.clipboard.writeText(this.titlePath).catch(() => {});
    }
  }

  formatTime(ts?: string | null): string {
    if (!ts) return '';
    try {
      const d = new Date(ts);
      if (isNaN(d.getTime())) return ts;
      return d.toLocaleString();
    } catch {
      return ts;
    }
  }
}

export function parseDiffToLines(
  unifiedDiff: string | null | undefined,
  oldString?: string | null,
  newString?: string | null
): ParsedDiffLine[] {
  if (unifiedDiff && unifiedDiff.trim().length > 0) {
    const raw = unifiedDiff.split('\n');
    const out: ParsedDiffLine[] = [];
    let oldLine = 1;
    let newLine = 1;
    let currentHunk = '';

    for (const line of raw) {
      if (line.startsWith('diff --git ') || line.startsWith('index ')
          || line.startsWith('--- ') || line.startsWith('+++ ')
          || line.startsWith('\\ No newline')) {
        continue;
      }
      if (line.startsWith('@@')) {
        const m = line.match(/@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@/);
        if (m) {
          oldLine = parseInt(m[1], 10);
          newLine = parseInt(m[2], 10);
        }
        currentHunk = line;
        out.push({ type: 'hunk', oldLine: null, newLine: null, text: line, hunkHeader: line });
      } else if (line.startsWith('+')) {
        out.push({ type: 'add', oldLine: null, newLine: newLine++, text: line.slice(1), hunkHeader: currentHunk });
      } else if (line.startsWith('-')) {
        out.push({ type: 'remove', oldLine: oldLine++, newLine: null, text: line.slice(1), hunkHeader: currentHunk });
      } else if (line.startsWith(' ')) {
        out.push({ type: 'context', oldLine: oldLine++, newLine: newLine++, text: line.slice(1), hunkHeader: currentHunk });
      } else if (out.length > 0) {
        out.push({ type: 'context', oldLine: oldLine++, newLine: newLine++, text: line, hunkHeader: currentHunk });
      }
    }
    if (out.length > 0) {
      return out;
    }
  }

  // Fallback: synthesize lines from oldString / newString
  const out: ParsedDiffLine[] = [];
  if (oldString || newString) {
    out.push({ type: 'hunk', oldLine: null, newLine: null, text: '@@ edit @@', hunkHeader: '@@ edit @@' });
    let oldN = 1;
    let newN = 1;
    if (oldString) {
      for (const l of oldString.split('\n')) {
        out.push({ type: 'remove', oldLine: oldN++, newLine: null, text: l, hunkHeader: '@@ edit @@' });
      }
    }
    if (newString) {
      for (const l of newString.split('\n')) {
        out.push({ type: 'add', oldLine: null, newLine: newN++, text: l, hunkHeader: '@@ edit @@' });
      }
    }
  }
  return out;
}

export function buildSplitRows(lines: ParsedDiffLine[]): SplitDiffRow[] {
  const rows: SplitDiffRow[] = [];
  let i = 0;
  while (i < lines.length) {
    const line = lines[i];
    if (line.type === 'hunk') {
      rows.push({ isHunk: true, hunkText: line.text, left: null, right: null });
      i++;
    } else if (line.type === 'context') {
      rows.push({ isHunk: false, left: line, right: line });
      i++;
    } else {
      const removed: ParsedDiffLine[] = [];
      const added: ParsedDiffLine[] = [];
      while (i < lines.length && (lines[i].type === 'remove' || lines[i].type === 'add')) {
        if (lines[i].type === 'remove') removed.push(lines[i]);
        else added.push(lines[i]);
        i++;
      }
      const max = Math.max(removed.length, added.length);
      for (let k = 0; k < max; k++) {
        rows.push({
          isHunk: false,
          left: k < removed.length ? removed[k] : null,
          right: k < added.length ? added[k] : null
        });
      }
    }
  }
  return rows;
}

function buildStatBlocks(added: number, removed: number): ('add' | 'remove' | 'neutral')[] {
  const total = added + removed;
  if (total === 0) return ['neutral', 'neutral', 'neutral', 'neutral', 'neutral'];
  const greenCount = Math.min(5, Math.round((added / total) * 5));
  const redCount = Math.min(5 - greenCount, removed > 0 ? Math.max(1, Math.round((removed / total) * 5)) : 0);
  const blocks: ('add' | 'remove' | 'neutral')[] = [];
  for (let i = 0; i < greenCount; i++) blocks.push('add');
  for (let i = 0; i < redCount && blocks.length < 5; i++) blocks.push('remove');
  while (blocks.length < 5) blocks.push('neutral');
  return blocks;
}

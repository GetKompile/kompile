/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

import { CommonModule } from '@angular/common';
import { HttpClient, HttpContext } from '@angular/common/http';
import { ChangeDetectorRef, Component, OnDestroy, OnInit } from '@angular/core';
import { SafeHtml } from '@angular/platform-browser';
import { ActivatedRoute } from '@angular/router';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { Subscription } from 'rxjs';
import { BaseService } from '@shared/services/base.service';
import { SKIP_ERROR_SNACKBAR } from '@shared/services/http-error.interceptor';
import { MarkdownRendererService } from '@shared/services/markdown-renderer.service';

export interface SharedToolUse {
  name: string;
  status?: string | null;
  ok?: boolean | null;
}

export interface SharedTurn {
  role: string;
  content: string;
  thinking?: string | null;
  timestamp?: string | null;
  toolUses?: SharedToolUse[];
}

export interface SharedChatSnapshot {
  shareId: string;
  title: string;
  source?: string | null;
  sourceDisplayName?: string | null;
  model?: string | null;
  createdAt?: string | null;
  turnCount: number;
  turns: SharedTurn[];
}

/**
 * Chrome-free, strictly read-only public viewer for a shared chat snapshot (`/share/:shareId`).
 * Displays formatted turns, optional collapsed thinking/tool summaries, and copy-link action —
 * with zero composer, terminal, or workspace controls.
 */
@Component({
  standalone: true,
  selector: 'app-shared-chat-view',
  imports: [CommonModule, MatButtonModule, MatIconModule, MatProgressSpinnerModule],
  template: `
    <div class="shared-chat-page">
      <header class="shared-header">
        <div class="shared-header-main">
          <div class="shared-badges">
            <span class="badge readonly-badge" data-testid="shared-readonly-badge">
              <mat-icon class="badge-icon">public</mat-icon> Read-only shared chat
            </span>
            <span class="badge meta-badge" *ngIf="snapshot?.sourceDisplayName">
              {{ snapshot?.sourceDisplayName }}
            </span>
            <span class="badge meta-badge" *ngIf="snapshot?.model">
              {{ snapshot?.model }}
            </span>
          </div>
          <h1 class="shared-title" data-testid="shared-chat-title">
            {{ snapshot?.title || (loading ? 'Loading shared chat…' : 'Shared Chat') }}
          </h1>
          <div class="shared-subtitle" *ngIf="snapshot">
            <span>{{ snapshot.turnCount }} {{ snapshot.turnCount === 1 ? 'message' : 'messages' }}</span>
            <span *ngIf="snapshot.createdAt"> · Shared {{ formatDate(snapshot.createdAt) }}</span>
          </div>
        </div>
        <div class="shared-header-actions" *ngIf="snapshot">
          <button mat-stroked-button type="button" (click)="copyShareUrl()" data-testid="shared-copy-link-btn">
            <mat-icon>{{ copied ? 'check' : 'link' }}</mat-icon>
            {{ copied ? 'Copied link' : 'Copy link' }}
          </button>
        </div>
      </header>

      <main class="shared-body">
        <div class="shared-state" *ngIf="loading" role="status" data-testid="shared-loading">
          <mat-spinner diameter="32"></mat-spinner>
          <p>Loading shared conversation…</p>
        </div>

        <div class="shared-state shared-error" *ngIf="!loading && error" role="alert" data-testid="shared-error">
          <mat-icon class="error-icon">link_off</mat-icon>
          <h2>Shared chat unavailable</h2>
          <p>{{ error }}</p>
        </div>

        <div class="shared-turns" *ngIf="!loading && !error && snapshot" data-testid="shared-turns">
          <p class="shared-empty" *ngIf="!snapshot.turns.length">This shared conversation has no messages.</p>

          <article *ngFor="let turn of snapshot.turns; let i = index"
            class="shared-turn"
            [class.turn-user]="isUser(turn)"
            [class.turn-system]="isSystem(turn)"
            [attr.data-testid]="'shared-turn-' + i">
            <div class="turn-header">
              <span class="turn-role">{{ roleLabel(turn) }}</span>
              <time class="turn-time" *ngIf="turn.timestamp">{{ turn.timestamp }}</time>
            </div>

            <details class="turn-thinking" *ngIf="turn.thinking">
              <summary>Thinking</summary>
              <pre>{{ turn.thinking }}</pre>
            </details>

            <div class="turn-tools" *ngIf="turn.toolUses?.length">
              <span class="tool-chip" *ngFor="let tool of turn.toolUses" [class.tool-err]="tool.ok === false">
                <mat-icon class="tool-icon">{{ tool.ok === false ? 'error_outline' : 'build' }}</mat-icon>
                <span>{{ tool.name }}</span>
              </span>
            </div>

            <div class="turn-content markdown-body" [innerHTML]="renderMarkdown(turn.content)"></div>
          </article>
        </div>
      </main>

      <footer class="shared-footer" *ngIf="!loading && !error && snapshot">
        <span>Shared via Kompile · Read-only snapshot</span>
      </footer>
    </div>
  `,
  styles: [`
    :host {
      display: block;
      height: 100%;
      min-height: 100vh;
      overflow-y: auto;
      background: var(--bg-body, #f7f8fa);
      color: var(--text-primary, #1f2328);
    }
    .shared-chat-page {
      max-width: 860px;
      margin: 0 auto;
      padding: 24px 20px 48px;
      display: flex;
      flex-direction: column;
      gap: 20px;
    }
    .shared-header {
      display: flex;
      align-items: flex-start;
      justify-content: space-between;
      gap: 16px;
      flex-wrap: wrap;
      padding-bottom: 16px;
      border-bottom: 1px solid var(--border-color, #dde1e7);
    }
    .shared-header-main { min-width: 0; flex: 1; }
    .shared-badges {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 6px;
      margin-bottom: 8px;
    }
    .badge {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      padding: 2px 8px;
      border-radius: 999px;
      font-size: 0.75rem;
      font-weight: 500;
    }
    .readonly-badge {
      background: var(--color-primary-light, rgba(25, 118, 210, 0.12));
      color: var(--color-primary, #1976d2);
    }
    .meta-badge {
      background: var(--bg-surface, rgba(0, 0, 0, 0.06));
      color: var(--text-secondary, #57606a);
    }
    .badge-icon { font-size: 14px; width: 14px; height: 14px; line-height: 14px; }
    .shared-title {
      margin: 0;
      font-size: 1.45rem;
      font-weight: 600;
      line-height: 1.3;
      overflow-wrap: anywhere;
    }
    .shared-subtitle {
      margin-top: 6px;
      font-size: 0.85rem;
      color: var(--text-secondary, #57606a);
    }
    .shared-state {
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      text-align: center;
      padding: 56px 16px;
      gap: 10px;
      color: var(--text-secondary, #57606a);
    }
    .shared-error h2 { margin: 0; font-size: 1.15rem; color: var(--text-primary, #1f2328); }
    .error-icon { font-size: 40px; width: 40px; height: 40px; opacity: 0.65; }
    .shared-turns {
      display: flex;
      flex-direction: column;
      gap: 14px;
    }
    .shared-turn {
      background: var(--bg-card, #ffffff);
      border: 1px solid var(--border-color, #dde1e7);
      border-radius: 12px;
      padding: 14px 18px;
    }
    .shared-turn.turn-user {
      background: var(--color-primary-light, rgba(25, 118, 210, 0.07));
      border-color: rgba(25, 118, 210, 0.22);
    }
    .shared-turn.turn-system {
      background: var(--bg-surface, rgba(0, 0, 0, 0.03));
      font-size: 0.9rem;
    }
    .turn-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
      margin-bottom: 8px;
    }
    .turn-role {
      font-size: 0.78rem;
      font-weight: 600;
      text-transform: uppercase;
      letter-spacing: 0.04em;
      color: var(--text-secondary, #57606a);
    }
    .turn-user .turn-role { color: var(--color-primary, #1976d2); }
    .turn-time { font-size: 0.75rem; color: var(--text-secondary, #6e7781); }
    .turn-thinking {
      margin-bottom: 10px;
      padding: 8px 10px;
      border-radius: 8px;
      background: var(--bg-surface, rgba(0, 0, 0, 0.035));
      font-size: 0.84rem;
    }
    .turn-thinking summary { cursor: pointer; font-weight: 500; color: var(--text-secondary, #57606a); }
    .turn-thinking pre {
      margin: 8px 0 0;
      white-space: pre-wrap;
      overflow-wrap: anywhere;
      font-family: inherit;
      font-size: 0.84rem;
    }
    .turn-tools {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
      margin-bottom: 10px;
    }
    .tool-chip {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      padding: 2px 8px;
      border-radius: 6px;
      font-size: 0.75rem;
      background: var(--bg-surface, rgba(0, 0, 0, 0.05));
      color: var(--text-secondary, #57606a);
    }
    .tool-chip.tool-err { color: var(--status-error-text, #c62828); }
    .tool-icon { font-size: 13px; width: 13px; height: 13px; line-height: 13px; }
    .turn-content {
      font-size: 0.96rem;
      line-height: 1.6;
      overflow-wrap: anywhere;
    }
    .turn-content :first-child { margin-top: 0; }
    .turn-content :last-child { margin-bottom: 0; }
    .shared-empty { text-align: center; color: var(--text-secondary, #57606a); padding: 32px 0; }
    .shared-footer {
      text-align: center;
      font-size: 0.8rem;
      color: var(--text-secondary, #6e7781);
      padding-top: 12px;
      border-top: 1px solid var(--border-color, #dde1e7);
    }
  `]
})
export class SharedChatViewComponent extends BaseService implements OnInit, OnDestroy {
  snapshot: SharedChatSnapshot | null = null;
  loading = true;
  error = '';
  copied = false;
  private copiedTimer?: ReturnType<typeof setTimeout>;
  private readonly sub = new Subscription();

  constructor(
    private readonly route: ActivatedRoute,
    private readonly http: HttpClient,
    private readonly markdown: MarkdownRendererService,
    private readonly cdr: ChangeDetectorRef
  ) {
    super();
  }

  ngOnInit(): void {
    this.sub.add(
      this.route.paramMap.subscribe(pm => {
        const shareId = (pm.get('shareId') || '').trim();
        if (!shareId) {
          this.loading = false;
          this.snapshot = null;
          this.error = 'Missing shared chat ID.';
          this.cdr.markForCheck();
          return;
        }
        this.loadShare(shareId);
      })
    );
  }

  ngOnDestroy(): void {
    this.sub.unsubscribe();
    if (this.copiedTimer) clearTimeout(this.copiedTimer);
  }

  private loadShare(shareId: string): void {
    this.loading = true;
    this.error = '';
    this.snapshot = null;
    this.cdr.markForCheck();

    const url = `${this.backendUrl}/agents/chat/workspace/shares/${encodeURIComponent(shareId)}`;
    this.sub.add(
      this.http.get<SharedChatSnapshot>(url, {
        context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true)
      }).subscribe({
        next: snap => {
          this.snapshot = snap;
          this.loading = false;
          this.error = '';
          this.cdr.markForCheck();
        },
        error: err => {
          this.loading = false;
          this.snapshot = null;
          this.error = err?.status === 404
            ? 'This shared chat link does not exist or has been revoked.'
            : (err?.error?.message || err?.message || 'Unable to load shared chat.');
          this.cdr.markForCheck();
        }
      })
    );
  }

  isUser(turn: SharedTurn): boolean {
    return (turn.role || '').toLowerCase() === 'user';
  }

  isSystem(turn: SharedTurn): boolean {
    return (turn.role || '').toLowerCase() === 'system';
  }

  roleLabel(turn: SharedTurn): string {
    const r = (turn.role || '').toLowerCase();
    if (r === 'user') return 'User';
    if (r === 'system') return 'System';
    return 'Assistant';
  }

  renderMarkdown(content: string | null | undefined): SafeHtml {
    return this.markdown.renderMarkdownSafe(content || '');
  }

  formatDate(iso: string): string {
    try {
      const d = new Date(iso);
      return Number.isNaN(d.getTime()) ? iso : d.toLocaleString();
    } catch {
      return iso;
    }
  }

  copyShareUrl(): void {
    if (!this.snapshot || typeof window === 'undefined' || !window.location) return;
    const shareUrl = `${window.location.origin}/share/${encodeURIComponent(this.snapshot.shareId)}`;
    if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
      void navigator.clipboard.writeText(shareUrl).then(() => {
        this.copied = true;
        if (this.copiedTimer) clearTimeout(this.copiedTimer);
        this.copiedTimer = setTimeout(() => {
          this.copied = false;
          this.cdr.markForCheck();
        }, 2400);
        this.cdr.markForCheck();
      });
    }
  }
}

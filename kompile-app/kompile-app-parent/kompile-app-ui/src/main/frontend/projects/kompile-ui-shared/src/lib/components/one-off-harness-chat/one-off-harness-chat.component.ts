/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { CommonModule } from '@angular/common';
import {
  Component,
  ElementRef,
  EventEmitter,
  Input,
  OnChanges,
  OnInit,
  Optional,
  Output,
  SimpleChanges,
  ViewChild
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import { DomSanitizer, SafeResourceUrl } from '@angular/platform-browser';
import { MatAutocompleteModule } from '@angular/material/autocomplete';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatTooltipModule } from '@angular/material/tooltip';
import {
  ManagedDependencyStatus,
  ServiceEndpointRouter,
  reachableFromBrowser
} from '../../services/service-endpoint-routing';

export interface OneOffGraphContextItem {
  kind: 'entity' | 'relation';
  name: string;
  detail?: string;
  count?: number;
}

/**
 * Reusable embedded one-off Kompile chat harness launcher.
 *
 * Reuses the real UnifiedChatComponent served by the running chat harness
 * (`/#/single-chat?embed=1&oneOff=1&...`) instead of duplicating chat UI or
 * pulling chat-app's bundle into sibling personas (:8083, :8084, :8082).
 */
@Component({
  selector: 'app-one-off-harness-chat',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatAutocompleteModule,
    MatButtonModule,
    MatIconModule,
    MatProgressSpinnerModule,
    MatTooltipModule
  ],
  template: `
    <div class="one-off-chat-shell">
      <div class="one-off-toolbar">
        <div class="toolbar-left">
          <span class="status-pill" [class.online]="chatReachable" [class.offline]="!chatReachable">
            <mat-icon>{{ chatReachable ? 'bolt' : 'cloud_off' }}</mat-icon>
            {{ chatReachable ? ('Harness: ' + chatHostLabel) : 'Chat harness offline' }}
          </span>
          <span class="scope-pill" *ngIf="contextLabel" [matTooltip]="contextLabel">
            <mat-icon>hub</mat-icon>
            <span class="scope-pill-text">{{ contextLabel }}</span>
          </span>
          <span class="session-pill" *ngIf="chatReachable" [matTooltip]="'Ephemeral one-off session ID: ' + sessionId">
            <code>{{ shortSessionId }}</code>
          </span>
        </div>

        <div class="toolbar-actions">
          <button mat-stroked-button type="button"
                  *ngIf="chatReachable"
                  (click)="startNewSession()"
                  matTooltip="Start a fresh ephemeral one-off chat session">
            <mat-icon>add_comment</mat-icon>
            New One-Off Chat
          </button>
          <a mat-stroked-button
             *ngIf="chatReachable && popoutUrl"
             [href]="popoutUrl"
             target="_blank"
             rel="noopener noreferrer"
             matTooltip="Open this one-off chat in a dedicated browser tab">
            <mat-icon>open_in_new</mat-icon>
            Pop Out
          </a>
          <button mat-icon-button type="button"
                  (click)="retryConnection()"
                  [disabled]="probing"
                  matTooltip="Re-check running Kompile chat harness">
            <mat-icon [class.spinning]="probing">refresh</mat-icon>
          </button>
        </div>
      </div>

      <div *ngIf="probing && !safeIframeUrl" class="standby-card">
        <mat-spinner diameter="24"></mat-spinner>
        <span>Checking for a running Kompile chat harness…</span>
      </div>

      <div *ngIf="!probing && !chatReachable" class="standby-card offline-card" role="status">
        <mat-icon class="offline-icon">chat_bubble_outline</mat-icon>
        <div class="offline-copy">
          <strong>No running Kompile chat harness detected.</strong>
          <p>
            Deterministic GraphRAG retrieval and symbolic Verify / Explain remain available on the other tabs.
            To launch a full tool-using one-off agent chat here, start the chat harness:
          </p>
          <code class="cmd-chip">kompile chat --web</code>
          <p class="probe-detail" *ngIf="dependencyStatus?.endpointUrl">
            Last probed: <code>{{ dependencyStatus!.endpointUrl }}</code>
            <span *ngIf="dependencyStatus?.error"> ({{ dependencyStatus!.error }})</span>
          </p>
        </div>
        <button mat-raised-button color="primary" type="button" (click)="retryConnection()" [disabled]="probing">
          <mat-icon>refresh</mat-icon>
          Retry Connection
        </button>
      </div>

      <div *ngIf="chatReachable && (contextEntities.length > 0 || contextRelations.length > 0 || pinnedContext.length > 0)"
           class="context-resolver-bar">
        <div class="context-picker-wrap">
          <mat-icon class="context-picker-icon">auto_fix_high</mat-icon>
          <input type="text"
                 class="context-picker-input"
                 [(ngModel)]="contextPickerQuery"
                 [matAutocomplete]="ctxPickAuto"
                 placeholder="Pin & insert @entity or #relation into chat context…"
                 aria-label="Pin and insert graph entity or relation into chat" />
          <mat-autocomplete #ctxPickAuto="matAutocomplete" (optionSelected)="onContextPickerSelected($event.option.value)">
            <mat-optgroup *ngIf="filteredPickerEntities.length > 0" label="Entities">
              <mat-option *ngFor="let item of filteredPickerEntities" [value]="item">
                <span class="ctx-opt-row">
                  <span class="ctx-opt-badge entity">&#64;</span>
                  <span class="ctx-opt-name">{{ item.name }}</span>
                  <span class="ctx-opt-meta" *ngIf="item.detail || item.count">
                    {{ item.detail || '' }}<ng-container *ngIf="item.detail && item.count"> · </ng-container><ng-container *ngIf="item.count">{{ item.count }} facts</ng-container>
                  </span>
                </span>
              </mat-option>
            </mat-optgroup>
            <mat-optgroup *ngIf="filteredPickerRelations.length > 0" label="Relations">
              <mat-option *ngFor="let item of filteredPickerRelations" [value]="item">
                <span class="ctx-opt-row">
                  <span class="ctx-opt-badge relation">#</span>
                  <span class="ctx-opt-name">{{ item.name }}</span>
                  <span class="ctx-opt-meta" *ngIf="item.detail || item.count">
                    {{ item.detail || '' }}<ng-container *ngIf="item.detail && item.count"> · </ng-container><ng-container *ngIf="item.count">{{ item.count }} facts</ng-container>
                  </span>
                </span>
              </mat-option>
            </mat-optgroup>
          </mat-autocomplete>
        </div>

        <div class="pinned-context-chips" *ngIf="pinnedContext.length > 0">
          <span class="pinned-label">Pinned context:</span>
          <span class="pinned-chip"
                *ngFor="let item of pinnedContext"
                [class.entity]="item.kind === 'entity'"
                [class.relation]="item.kind === 'relation'">
            <button type="button"
                    class="pinned-chip-insert"
                    (click)="insertContextItemIntoChat(item)"
                    [matTooltip]="'Insert ' + item.name + ' into chat composer'">
              <span class="pinned-sigil">{{ item.kind === 'entity' ? '@' : '#' }}</span>{{ item.name }}
            </button>
            <button type="button"
                    class="pinned-chip-remove"
                    (click)="removePinnedItem(item)"
                    aria-label="Remove pinned context">×</button>
          </span>
          <button type="button" class="clear-pinned-btn" (click)="clearPinnedContext()">Clear</button>
        </div>
        <span class="context-tip" *ngIf="pinnedContext.length === 0">
          Tip: type <code>&#64;</code> for entities or <code>#</code> for relations inside the chat composer
        </span>
      </div>

      <div *ngIf="chatReachable && safeIframeUrl" class="frame-host" [style.minHeight]="minHeight">
        <iframe #chatFrame
                class="harness-chat-frame"
                [src]="safeIframeUrl"
                [title]="title"
                (load)="onFrameLoaded()"
                allow="clipboard-read; clipboard-write">
        </iframe>
      </div>
    </div>
  `,
  styles: [`
    .one-off-chat-shell {
      display: flex;
      flex-direction: column;
      gap: 10px;
      width: 100%;
    }
    .one-off-toolbar {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 10px;
      flex-wrap: wrap;
      padding: 8px 12px;
      border-radius: 10px;
      border: 1px solid var(--border-color, rgba(0, 0, 0, 0.12));
      background: var(--bg-card, rgba(128, 128, 128, 0.05));
    }
    .toolbar-left {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
      min-width: 0;
    }
    .toolbar-actions {
      display: flex;
      align-items: center;
      gap: 6px;
      flex-wrap: wrap;
    }
    .status-pill {
      display: inline-flex;
      align-items: center;
      gap: 5px;
      padding: 3px 10px;
      border-radius: 999px;
      font-size: 12px;
      font-weight: 600;
    }
    .status-pill mat-icon {
      font-size: 15px;
      width: 15px;
      height: 15px;
    }
    .status-pill.online {
      background: rgba(46, 125, 50, 0.14);
      color: #2e7d32;
    }
    .status-pill.offline {
      background: rgba(217, 119, 6, 0.14);
      color: #b45309;
    }
    .scope-pill {
      display: inline-flex;
      align-items: center;
      gap: 5px;
      padding: 3px 10px;
      border-radius: 999px;
      font-size: 12px;
      background: rgba(37, 99, 235, 0.1);
      max-width: 340px;
    }
    .scope-pill mat-icon {
      font-size: 15px;
      width: 15px;
      height: 15px;
      flex-shrink: 0;
    }
    .scope-pill-text {
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }
    .session-pill code {
      font-size: 11px;
      padding: 2px 6px;
      border-radius: 4px;
      background: rgba(128, 128, 128, 0.12);
    }
    .standby-card {
      display: flex;
      align-items: center;
      gap: 14px;
      flex-wrap: wrap;
      padding: 20px;
      border-radius: 10px;
      border: 1px dashed var(--border-color, rgba(0, 0, 0, 0.2));
      background: var(--bg-card, rgba(128, 128, 128, 0.04));
    }
    .offline-icon {
      font-size: 32px;
      width: 32px;
      height: 32px;
      opacity: 0.65;
    }
    .offline-copy {
      flex: 1 1 320px;
      font-size: 13px;
      line-height: 1.5;
    }
    .offline-copy p {
      margin: 4px 0 8px;
      opacity: 0.85;
    }
    .cmd-chip {
      display: inline-block;
      padding: 4px 10px;
      border-radius: 6px;
      background: rgba(0, 0, 0, 0.08);
      font-size: 12.5px;
      font-weight: 600;
    }
    .probe-detail {
      font-size: 11.5px;
      opacity: 0.7;
      margin-top: 8px !important;
    }
    .frame-host {
      position: relative;
      width: 100%;
      height: calc(100vh - 290px);
      min-height: 540px;
      border-radius: 10px;
      overflow: hidden;
      border: 1px solid var(--border-color, rgba(0, 0, 0, 0.14));
      background: var(--bg-card, #ffffff);
    }
    .harness-chat-frame {
      width: 100%;
      height: 100%;
      border: 0;
      display: block;
    }
    .spinning {
      animation: oneoff-spin 0.9s linear infinite;
    }
    @keyframes oneoff-spin {
      from { transform: rotate(0deg); }
      to { transform: rotate(360deg); }
    }
    .context-resolver-bar {
      display: flex;
      align-items: center;
      gap: 10px;
      flex-wrap: wrap;
      padding: 6px 10px;
      border-radius: 8px;
      border: 1px solid var(--border-color, rgba(0, 0, 0, 0.1));
      background: rgba(99, 102, 241, 0.05);
      font-size: 12px;
    }
    .context-picker-wrap {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      flex: 0 1 290px;
      min-width: 210px;
      padding: 3px 8px;
      border-radius: 6px;
      border: 1px solid var(--border-color, rgba(0, 0, 0, 0.16));
      background: var(--bg-card, #ffffff);
    }
    .context-picker-icon {
      font-size: 16px;
      width: 16px;
      height: 16px;
      color: #4f46e5;
      flex-shrink: 0;
    }
    .context-picker-input {
      border: 0;
      outline: none;
      background: transparent;
      color: inherit;
      font: inherit;
      font-size: 12px;
      width: 100%;
    }
    .ctx-opt-row {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      font-size: 12.5px;
    }
    .ctx-opt-badge {
      display: inline-flex;
      align-items: center;
      justify-content: center;
      width: 18px;
      height: 18px;
      border-radius: 4px;
      font-size: 11px;
      font-weight: 700;
      font-family: monospace;
    }
    .ctx-opt-badge.entity { background: rgba(37, 99, 235, 0.14); color: #1d4ed8; }
    .ctx-opt-badge.relation { background: rgba(124, 58, 237, 0.14); color: #6d28d9; }
    .ctx-opt-name { font-weight: 600; }
    .ctx-opt-meta { font-size: 11px; opacity: 0.68; }
    .pinned-context-chips {
      display: flex;
      align-items: center;
      gap: 6px;
      flex-wrap: wrap;
      flex: 1 1 220px;
    }
    .pinned-label {
      font-size: 11.5px;
      font-weight: 600;
      opacity: 0.72;
    }
    .pinned-chip {
      display: inline-flex;
      align-items: center;
      border-radius: 999px;
      overflow: hidden;
      border: 1px solid rgba(37, 99, 235, 0.3);
      background: rgba(37, 99, 235, 0.1);
      font-size: 11.5px;
    }
    .pinned-chip.relation {
      border-color: rgba(124, 58, 237, 0.32);
      background: rgba(124, 58, 237, 0.1);
    }
    .pinned-chip-insert {
      border: 0;
      background: transparent;
      color: inherit;
      cursor: pointer;
      padding: 2px 6px 2px 8px;
      font: inherit;
      font-weight: 500;
    }
    .pinned-sigil { font-family: monospace; font-weight: 700; margin-right: 2px; opacity: 0.75; }
    .pinned-chip-remove {
      border: 0;
      background: transparent;
      color: inherit;
      cursor: pointer;
      padding: 2px 7px 2px 3px;
      font-size: 13px;
      line-height: 1;
      opacity: 0.7;
    }
    .pinned-chip-remove:hover { opacity: 1; }
    .clear-pinned-btn {
      border: 0;
      background: transparent;
      color: var(--mat-sys-primary, #1976d2);
      cursor: pointer;
      font: inherit;
      font-size: 11.5px;
      padding: 2px 4px;
    }
    .context-tip {
      font-size: 11.5px;
      opacity: 0.74;
    }
    .context-tip code {
      padding: 1px 4px;
      border-radius: 3px;
      background: rgba(0, 0, 0, 0.08);
      font-size: 11px;
    }
  `]
})
export class OneOffHarnessChatComponent implements OnInit, OnChanges {
  @Input() title = 'One-Off Harness Chat';
  @Input() contextLabel?: string;
  @Input() factSheetId: number | null = null;
  @Input() systemPrompt = '';
  @Input() initialPrompt = '';
  @Input() minHeight = '540px';
  @Input() contextEntities: OneOffGraphContextItem[] = [];
  @Input() contextRelations: OneOffGraphContextItem[] = [];
  @Input() pinnedContext: OneOffGraphContextItem[] = [];
  @Output() pinnedContextChange = new EventEmitter<OneOffGraphContextItem[]>();

  @ViewChild('chatFrame') private chatFrame?: ElementRef<HTMLIFrameElement>;

  contextPickerQuery = '';

  sessionId = OneOffHarnessChatComponent.createSessionId();
  probing = false;
  chatReachable = false;
  chatBaseUrl = '';
  chatOrigin = '';
  chatHostLabel = '';
  dependencyStatus: ManagedDependencyStatus | null = null;
  safeIframeUrl: SafeResourceUrl | null = null;
  popoutUrl = '';

  private frameLoaded = false;
  private pendingPrefill: { prompt: string; autoSend: boolean } | null = null;

  constructor(
    private readonly sanitizer: DomSanitizer,
    @Optional() private readonly endpointRouter?: ServiceEndpointRouter
  ) {}

  get shortSessionId(): string {
    return this.sessionId.length > 18 ? this.sessionId.slice(0, 18) : this.sessionId;
  }

  ngOnInit(): void {
    this.syncEndpointState();
  }

  ngOnChanges(changes: SimpleChanges): void {
    if (changes['initialPrompt'] && this.initialPrompt.trim()) {
      this.prefillPrompt(this.initialPrompt.trim(), false);
    }
    if ((changes['factSheetId'] || changes['systemPrompt'] || changes['title']
        || changes['contextEntities'] || changes['contextRelations'] || changes['pinnedContext'])
        && this.chatReachable) {
      if (this.frameLoaded) {
        this.postContextPayload();
      }
      this.updatePopoutUrl();
    }
  }

  get filteredPickerEntities(): OneOffGraphContextItem[] {
    const raw = (this.contextPickerQuery || '').trim();
    if (raw.startsWith('#')) return [];
    const q = (raw.startsWith('@') ? raw.slice(1) : raw).toLowerCase();
    return this.filterItems(this.contextEntities, q, 8);
  }

  get filteredPickerRelations(): OneOffGraphContextItem[] {
    const raw = (this.contextPickerQuery || '').trim();
    if (raw.startsWith('@')) return [];
    const q = (raw.startsWith('#') ? raw.slice(1) : raw).toLowerCase();
    return this.filterItems(this.contextRelations, q, 8);
  }

  onContextPickerSelected(item: OneOffGraphContextItem): void {
    this.contextPickerQuery = '';
    if (!item?.name) return;
    const exists = this.pinnedContext.some(
      p => p.kind === item.kind && p.name.toLowerCase() === item.name.toLowerCase()
    );
    if (!exists) {
      const next = [...this.pinnedContext, item];
      this.pinnedContext = next;
      this.pinnedContextChange.emit(next);
    }
    this.insertContextItemIntoChat(item);
  }

  insertContextItemIntoChat(item: OneOffGraphContextItem): void {
    if (!item?.name) return;
    if (this.frameLoaded && this.chatReachable) {
      this.postToFrame({
        type: 'kompile-one-off-chat:insert',
        text: item.name
      });
    } else {
      this.prefillPrompt(item.name, false);
    }
  }

  removePinnedItem(item: OneOffGraphContextItem): void {
    const next = this.pinnedContext.filter(
      p => !(p.kind === item.kind && p.name.toLowerCase() === item.name.toLowerCase())
    );
    this.pinnedContext = next;
    this.pinnedContextChange.emit(next);
  }

  clearPinnedContext(): void {
    this.pinnedContext = [];
    this.pinnedContextChange.emit([]);
  }

  private filterItems(items: OneOffGraphContextItem[], query: string, limit: number): OneOffGraphContextItem[] {
    if (!items.length) return [];
    if (!query) return items.slice(0, limit);
    const prefix: OneOffGraphContextItem[] = [];
    const contains: OneOffGraphContextItem[] = [];
    for (const item of items) {
      const name = item.name.toLowerCase();
      const detail = (item.detail || '').toLowerCase();
      if (name.startsWith(query)) {
        prefix.push(item);
      } else if (name.includes(query) || detail.includes(query)) {
        contains.push(item);
      }
      if (prefix.length >= limit) break;
    }
    return [...prefix, ...contains].slice(0, limit);
  }

  private postContextPayload(): void {
    this.postToFrame({
      type: 'kompile-one-off-chat:context',
      title: this.title,
      factSheetId: this.factSheetId,
      systemPrompt: this.systemPrompt,
      theme: this.currentTheme(),
      entities: this.contextEntities.slice(0, 200),
      relations: this.contextRelations.slice(0, 150)
    });
  }

  /** Prefill (and optionally send) a prompt in the embedded UnifiedChatComponent. */
  prefillPrompt(prompt: string, autoSend = false): void {
    const text = (prompt || '').trim();
    if (!text) return;
    this.initialPrompt = text;
    if (this.frameLoaded && this.chatReachable) {
      this.postToFrame({
        type: 'kompile-one-off-chat:prefill',
        prompt: text,
        autoSend
      });
    } else {
      this.pendingPrefill = { prompt: text, autoSend };
      if (this.chatReachable) {
        this.rebuildIframeUrl(text);
      }
    }
  }

  startNewSession(): void {
    this.sessionId = OneOffHarnessChatComponent.createSessionId();
    this.pendingPrefill = null;
    if (this.frameLoaded && this.chatReachable) {
      this.postToFrame({
        type: 'kompile-one-off-chat:reset',
        sessionId: this.sessionId,
        title: this.title,
        factSheetId: this.factSheetId,
        systemPrompt: this.systemPrompt,
        theme: this.currentTheme()
      });
      this.updatePopoutUrl();
    } else {
      this.rebuildIframeUrl();
    }
  }

  async retryConnection(): Promise<void> {
    if (!this.endpointRouter || this.probing) return;
    this.probing = true;
    try {
      await this.endpointRouter.load();
    } finally {
      this.probing = false;
      this.syncEndpointState();
    }
  }

  onFrameLoaded(): void {
    this.frameLoaded = true;
    this.postContextPayload();
    if (this.pendingPrefill) {
      const next = this.pendingPrefill;
      this.pendingPrefill = null;
      this.postToFrame({
        type: 'kompile-one-off-chat:prefill',
        prompt: next.prompt,
        autoSend: next.autoSend
      });
    }
  }

  private syncEndpointState(): void {
    const dep = this.endpointRouter?.dependencyStatus('chat') ?? null;
    this.dependencyStatus = dep;
    const reachable = this.endpointRouter ? this.endpointRouter.isReachable('chat') : false;
    const rawUrl = dep?.endpointUrl || '';
    const resolved = rawUrl && typeof window !== 'undefined' && window.location
      ? reachableFromBrowser(rawUrl, window.location).replace(/\/+$/, '')
      : rawUrl.replace(/\/+$/, '');

    this.chatReachable = Boolean(reachable && resolved);
    if (!this.chatReachable) {
      this.chatBaseUrl = '';
      this.chatOrigin = '';
      this.chatHostLabel = '';
      this.safeIframeUrl = null;
      this.popoutUrl = '';
      this.frameLoaded = false;
      return;
    }

    const baseChanged = resolved !== this.chatBaseUrl;
    this.chatBaseUrl = resolved;
    try {
      const parsed = new URL(resolved);
      this.chatOrigin = parsed.origin;
      this.chatHostLabel = parsed.host;
    } catch {
      this.chatOrigin = '*';
      this.chatHostLabel = resolved;
    }

    if (baseChanged || !this.safeIframeUrl) {
      this.rebuildIframeUrl(this.pendingPrefill?.prompt || this.initialPrompt);
    } else {
      this.updatePopoutUrl();
    }
  }

  private rebuildIframeUrl(prompt?: string): void {
    if (!this.chatBaseUrl) return;
    this.frameLoaded = false;
    const url = this.buildTargetUrl(true, prompt);
    this.safeIframeUrl = this.sanitizer.bypassSecurityTrustResourceUrl(url);
    this.updatePopoutUrl(prompt);
  }

  private updatePopoutUrl(prompt?: string): void {
    this.popoutUrl = this.chatBaseUrl ? this.buildTargetUrl(false, prompt) : '';
  }

  private buildTargetUrl(embed: boolean, prompt?: string): string {
    const params = new URLSearchParams();
    if (embed) params.set('embed', '1');
    params.set('oneOff', '1');
    params.set('sessionId', this.sessionId);
    if (this.title) params.set('title', this.title);
    if (this.factSheetId !== null && this.factSheetId !== undefined) {
      params.set('factSheetId', String(this.factSheetId));
    }
    const theme = this.currentTheme();
    if (theme) params.set('theme', theme);
    if (this.systemPrompt && this.systemPrompt.length <= 1500) {
      params.set('systemPrompt', this.systemPrompt);
    }
    const trimmedPrompt = (prompt || '').trim();
    if (trimmedPrompt && trimmedPrompt.length <= 1000) {
      params.set('prompt', trimmedPrompt);
    }
    return `${this.chatBaseUrl}/#/single-chat?${params.toString()}`;
  }

  private postToFrame(payload: Record<string, unknown>): void {
    const targetWindow = this.chatFrame?.nativeElement?.contentWindow;
    if (!targetWindow) return;
    try {
      targetWindow.postMessage(payload, this.chatOrigin || '*');
    } catch {
      // Cross-origin frame not ready yet; query params carry initial state.
    }
  }

  private currentTheme(): 'dark' | 'light' {
    if (typeof document !== 'undefined' && document.body?.classList?.contains('dark-theme')) {
      return 'dark';
    }
    return 'light';
  }

  private static createSessionId(): string {
    const suffix = typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
      ? crypto.randomUUID().slice(0, 12)
      : Math.random().toString(36).slice(2, 14);
    return `ci-qa-${suffix}`;
  }
}

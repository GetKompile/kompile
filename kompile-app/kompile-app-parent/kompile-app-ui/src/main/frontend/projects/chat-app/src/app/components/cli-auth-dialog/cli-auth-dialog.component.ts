/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
import { CommonModule } from '@angular/common';
import { Component, Inject, OnDestroy, OnInit, Optional } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MAT_DIALOG_DATA, MatDialogModule, MatDialogRef } from '@angular/material/dialog';
import { MatIconModule } from '@angular/material/icon';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { Subscription } from 'rxjs';
import {
  AuthCredentialInfo,
  AuthLoginFlowSnapshot,
  AuthProviderStatus,
  HarnessAuthService
} from './harness-auth.service';

export interface CliAuthDialogData {
  provider?: string;
}

export interface CliAuthDialogResult {
  changed: boolean;
}

/**
 * Structured provider authentication UI backed 100% by `kompile auth`.
 * Supports native CLI sign-ins (Antigravity `agy`, Claude Code), OAuth flows
 * (link + code paste, device code), API keys, credential switching, and removal
 * without duplicating any credential or OAuth logic in the browser.
 */
@Component({
  selector: 'app-cli-auth-dialog',
  standalone: true,
  imports: [CommonModule, FormsModule, MatDialogModule, MatButtonModule, MatIconModule, MatProgressBarModule],
  template: `
    <div class="auth-dialog">
      <header class="auth-header">
        <div>
          <h2 mat-dialog-title>Provider Accounts &amp; Sign-In</h2>
          <p class="auth-subtitle">Backed directly by the local Kompile CLI credential store and native CLI logins.</p>
        </div>
        <button mat-icon-button type="button" (click)="loadStatus()" [disabled]="loadingStatus"
          title="Refresh provider login status" aria-label="Refresh provider login status">
          <mat-icon>refresh</mat-icon>
        </button>
      </header>

      <mat-progress-bar *ngIf="loadingStatus || busy || (flow && !flow.done)" mode="indeterminate"></mat-progress-bar>

      <mat-dialog-content class="auth-body">
        <p *ngIf="error" class="auth-alert" role="alert">{{ error }}</p>
        <p *ngIf="notice" class="auth-notice" role="status">{{ notice }}</p>

        <div class="auth-layout" *ngIf="providers.length">
          <aside class="provider-list" aria-label="Providers">
            <button type="button" *ngFor="let p of providers; trackBy: trackProvider"
              class="provider-item" [class.selected]="selected?.id === p.id"
              (click)="selectProvider(p)">
              <div class="provider-item-top">
                <span class="provider-name">{{ p.label }}</span>
                <span class="status-dot" [class.connected]="p.connected"
                  [title]="p.connected ? 'Connected' : 'Not signed in'"></span>
              </div>
              <small class="provider-meta">{{ p.activeAccount || (p.connected ? 'Connected' : 'Not signed in') }}</small>
            </button>
          </aside>

          <section class="provider-detail" *ngIf="selected as provider">
            <div class="detail-header">
              <div>
                <h3>{{ provider.label }}</h3>
                <p class="detail-status" [class.connected]="provider.connected">
                  {{ provider.statusText }}
                </p>
              </div>
              <span class="status-pill" [class.connected]="provider.connected">
                {{ provider.connected ? 'Connected' : 'Disconnected' }}
              </span>
            </div>

            <p *ngIf="provider.knownAccounts?.length" class="known-accounts">
              Known accounts: {{ provider.knownAccounts!.join(', ') }}
            </p>

            <!-- Interactive CLI Sign-In (OAuth / Native CLI) -->
            <div class="auth-card" *ngIf="provider.interactiveLogin" data-testid="interactive-signin-card">
              <h4>{{ provider.kind === 'native' ? 'CLI Sign-In' : 'OAuth Sign-In' }}</h4>

              <div class="signin-controls" *ngIf="!flow || flow.done">
                <label *ngIf="provider.loginMethods.length > 1">
                  Method
                  <select [(ngModel)]="selectedMethod" [disabled]="busy">
                    <option *ngFor="let m of provider.loginMethods" [value]="m">{{ m }}</option>
                  </select>
                </label>
                <label *ngIf="provider.kind !== 'native'">
                  Credential label (optional)
                  <input type="text" [(ngModel)]="oauthCredentialName" placeholder="e.g. personal or work" [disabled]="busy">
                </label>
                <button mat-flat-button color="primary" type="button" data-testid="auth-start-login-btn"
                  (click)="startSignIn()" [disabled]="busy">
                  <mat-icon>login</mat-icon>
                  {{ provider.connected ? 'Sign in / switch account' : 'Sign in' }}
                </button>
              </div>

              <!-- Active / completed interactive flow -->
              <div class="flow-panel" *ngIf="flow as activeFlow" data-testid="auth-flow-panel">
                <ul class="flow-messages" *ngIf="activeFlow.messages?.length">
                  <li *ngFor="let msg of activeFlow.messages">{{ msg }}</li>
                </ul>

                <div class="flow-step" *ngIf="activeFlow.authorizationUrl" data-testid="auth-url-box">
                  <p *ngIf="activeFlow.instructions">{{ activeFlow.instructions }}</p>
                  <div class="step-actions">
                    <a mat-flat-button color="primary" [href]="activeFlow.authorizationUrl"
                      target="_blank" rel="noopener noreferrer">
                      <mat-icon>open_in_new</mat-icon> Open Sign-In Page
                    </a>
                    <button mat-stroked-button type="button" (click)="copyText(activeFlow.authorizationUrl!, 'Sign-in URL copied')">
                      <mat-icon>content_copy</mat-icon> Copy Link
                    </button>
                  </div>
                  <code class="url-preview">{{ activeFlow.authorizationUrl }}</code>
                </div>

                <div class="flow-step" *ngIf="activeFlow.deviceCode as dc" data-testid="auth-device-code-box">
                  <p>Open the verification page and enter this code:</p>
                  <div class="device-code-row">
                    <code class="device-code">{{ dc.userCode }}</code>
                    <button mat-stroked-button type="button" (click)="copyText(dc.userCode, 'Device code copied')">
                      <mat-icon>content_copy</mat-icon> Copy Code
                    </button>
                    <a mat-flat-button color="primary" [href]="dc.verificationUri" target="_blank" rel="noopener noreferrer">
                      <mat-icon>open_in_new</mat-icon> Open Verification Page
                    </a>
                  </div>
                </div>

                <form class="flow-step prompt-form" *ngIf="activeFlow.prompt as p" (ngSubmit)="submitPrompt()" data-testid="auth-prompt-form">
                  <label>
                    {{ p.message || 'Enter response' }}
                    <input [type]="p.secret ? 'password' : 'text'" name="promptReply"
                      [(ngModel)]="promptReply" [disabled]="busy"
                      placeholder="Paste authorization code or landing URL" autocomplete="off">
                  </label>
                  <div class="step-actions">
                    <button mat-flat-button color="primary" type="submit" [disabled]="busy || !promptReply.trim()">
                      Submit
                    </button>
                    <button mat-stroked-button type="button" (click)="cancelSignIn()" [disabled]="busy">
                      Cancel
                    </button>
                  </div>
                </form>

                <div class="step-actions" *ngIf="!activeFlow.done && !activeFlow.prompt">
                  <span class="waiting-label">Waiting for sign-in to complete…</span>
                  <button mat-stroked-button type="button" (click)="cancelSignIn()" [disabled]="busy">Cancel</button>
                </div>

                <p *ngIf="activeFlow.done" class="flow-result" [class.ok]="activeFlow.ok" [class.failed]="!activeFlow.ok" role="status">
                  {{ activeFlow.message || (activeFlow.ok ? 'Sign-in completed.' : 'Sign-in did not complete.') }}
                </p>
              </div>
            </div>

            <!-- API Key Card -->
            <form class="auth-card" *ngIf="provider.supportsApiKey" (ngSubmit)="saveApiKey()" data-testid="api-key-card">
              <h4>API Key</h4>
              <div class="key-fields">
                <label>
                  Credential label (optional)
                  <input type="text" name="apiKeyName" [(ngModel)]="apiKeyName" placeholder="default" [disabled]="busy">
                </label>
                <label>
                  API key
                  <input type="password" name="apiKeyValue" [(ngModel)]="apiKeyValue"
                    placeholder="Paste provider API key" autocomplete="new-password" [disabled]="busy">
                </label>
              </div>
              <button mat-stroked-button color="primary" type="submit" [disabled]="busy || !apiKeyValue.trim()">
                <mat-icon>key</mat-icon> Save API key
              </button>
            </form>

            <!-- Stored Credentials -->
            <div class="auth-card" *ngIf="provider.credentials.length" data-testid="stored-credentials-card">
              <h4>Stored Credentials</h4>
              <div class="cred-row" *ngFor="let c of provider.credentials; trackBy: trackCred">
                <div class="cred-info">
                  <strong>{{ c.name }}</strong>
                  <span class="cred-badge">{{ c.type }}</span>
                  <span *ngIf="c.active" class="cred-badge active">Active</span>
                  <small *ngIf="c.identity || c.status">{{ c.identity }} {{ c.status ? '· ' + c.status : '' }}</small>
                </div>
                <div class="cred-actions">
                  <button mat-button type="button" *ngIf="!c.active" (click)="useCredential(c)" [disabled]="busy">Use</button>
                  <button mat-button color="warn" type="button" (click)="removeCredential(c)" [disabled]="busy">Remove</button>
                </div>
              </div>
            </div>
          </section>
        </div>

        <p *ngIf="!loadingStatus && !providers.length && !error" role="status">No providers reported by Kompile CLI.</p>
      </mat-dialog-content>

      <mat-dialog-actions align="end">
        <button mat-flat-button color="primary" type="button" (click)="close()">Done</button>
      </mat-dialog-actions>
    </div>
  `,
  styles: [`
    .auth-dialog { display: flex; flex-direction: column; min-width: min(680px, 88vw); }
    .auth-header { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; padding: 16px 24px 8px; }
    .auth-header h2 { margin: 0; padding: 0; }
    .auth-subtitle { margin: 4px 0 0; font-size: 0.85rem; color: var(--text-secondary, #6c757d); }
    .auth-body { padding-top: 12px; max-height: 70vh; }
    .auth-alert { color: var(--status-error-text, #c62828); margin: 0 0 12px; }
    .auth-notice { color: var(--color-primary, #1976d2); margin: 0 0 12px; }
    .auth-layout { display: grid; grid-template-columns: 220px 1fr; gap: 16px; min-height: 320px; }
    .provider-list { display: flex; flex-direction: column; gap: 6px; border-right: 1px solid var(--border-color, #dee2e6); padding-right: 12px; max-height: 58vh; overflow: auto; }
    .provider-item { text-align: left; padding: 8px 10px; border: 1px solid transparent; border-radius: 6px; background: transparent; color: var(--text-primary, inherit); cursor: pointer; font: inherit; }
    .provider-item:hover { background: var(--bg-hover, rgba(127, 127, 127, 0.08)); }
    .provider-item.selected { border-color: var(--color-primary, #1976d2); background: var(--color-primary-light, rgba(25, 118, 210, 0.1)); }
    .provider-item-top { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
    .provider-name { font-weight: 600; font-size: 0.9rem; }
    .provider-meta { display: block; font-size: 0.78rem; color: var(--text-secondary, #6c757d); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
    .status-dot { width: 8px; height: 8px; border-radius: 50%; background: #9e9e9e; flex-shrink: 0; }
    .status-dot.connected { background: #2e7d32; }
    .provider-detail { display: flex; flex-direction: column; gap: 12px; min-width: 0; }
    .detail-header { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; }
    .detail-header h3 { margin: 0; font-size: 1.05rem; }
    .detail-status { margin: 4px 0 0; font-size: 0.85rem; color: var(--text-secondary, #6c757d); }
    .detail-status.connected { color: #2e7d32; }
    .status-pill { font-size: 0.75rem; font-weight: 600; padding: 2px 8px; border-radius: 999px; background: rgba(158, 158, 158, 0.18); white-space: nowrap; }
    .status-pill.connected { background: rgba(46, 125, 50, 0.15); color: #2e7d32; }
    .known-accounts { margin: 0; font-size: 0.82rem; color: var(--text-secondary, #6c757d); }
    .auth-card { border: 1px solid var(--border-color, #dee2e6); border-radius: 8px; padding: 12px 14px; display: flex; flex-direction: column; gap: 10px; }
    .auth-card h4 { margin: 0; font-size: 0.92rem; }
    label { display: flex; flex-direction: column; gap: 4px; font-size: 0.85rem; font-weight: 500; }
    input, select { padding: 8px 10px; border: 1px solid var(--border-color, #ccc); border-radius: 6px; background: var(--bg-body, #fff); color: var(--text-primary, inherit); font: inherit; }
    .signin-controls, .key-fields { display: flex; flex-direction: column; gap: 10px; }
    .flow-panel { display: flex; flex-direction: column; gap: 10px; }
    .flow-messages { margin: 0; padding-left: 18px; font-size: 0.83rem; color: var(--text-secondary, #6c757d); }
    .flow-step { display: flex; flex-direction: column; gap: 8px; padding: 10px; border-radius: 6px; background: var(--bg-surface, rgba(127, 127, 127, 0.06)); }
    .flow-step p { margin: 0; font-size: 0.85rem; }
    .step-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
    .url-preview { font-size: 0.75rem; word-break: break-all; opacity: 0.8; }
    .device-code-row { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
    .device-code { font-size: 1.25rem; font-weight: 700; letter-spacing: 0.12em; padding: 4px 10px; border-radius: 6px; border: 1px dashed var(--border-color, #999); }
    .waiting-label { font-size: 0.85rem; color: var(--text-secondary, #6c757d); }
    .flow-result { margin: 0; font-size: 0.88rem; font-weight: 500; }
    .flow-result.ok { color: #2e7d32; }
    .flow-result.failed { color: var(--status-error-text, #c62828); }
    .cred-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 6px 0; border-top: 1px solid var(--border-color, #eee); }
    .cred-row:first-of-type { border-top: none; }
    .cred-info { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; min-width: 0; }
    .cred-info small { width: 100%; color: var(--text-secondary, #6c757d); font-size: 0.78rem; }
    .cred-badge { font-size: 0.72rem; padding: 1px 6px; border-radius: 4px; background: rgba(127, 127, 127, 0.15); }
    .cred-badge.active { background: rgba(46, 125, 50, 0.15); color: #2e7d32; }
    .cred-actions { display: flex; gap: 4px; flex-shrink: 0; }
    :host-context(body.dark-theme) { color-scheme: dark; }
    @media (max-width: 680px) {
      .auth-dialog { min-width: 0; }
      .auth-layout { grid-template-columns: 1fr; }
      .provider-list { border-right: none; border-bottom: 1px solid var(--border-color, #dee2e6); padding-right: 0; padding-bottom: 10px; max-height: 180px; }
    }
  `]
})
export class CliAuthDialogComponent implements OnInit, OnDestroy {
  providers: AuthProviderStatus[] = [];
  selected: AuthProviderStatus | null = null;
  loadingStatus = false;
  busy = false;
  error = '';
  notice = '';
  changed = false;

  selectedMethod = '';
  oauthCredentialName = '';
  apiKeyName = '';
  apiKeyValue = '';
  promptReply = '';
  flow: AuthLoginFlowSnapshot | null = null;

  private pollTimer?: ReturnType<typeof setInterval>;
  private readonly subs = new Subscription();

  constructor(
    private readonly auth: HarnessAuthService,
    private readonly dialogRef: MatDialogRef<CliAuthDialogComponent, CliAuthDialogResult>,
    @Optional() @Inject(MAT_DIALOG_DATA) private readonly data?: CliAuthDialogData
  ) {}

  ngOnInit(): void {
    this.loadStatus(this.data?.provider);
  }

  ngOnDestroy(): void {
    this.stopPolling();
    if (this.flow && !this.flow.done) {
      this.auth.cancelLogin(this.flow.flowId).subscribe({ error: () => undefined });
    }
    this.subs.unsubscribe();
  }

  trackProvider(_: number, item: AuthProviderStatus): string { return item.id; }
  trackCred(_: number, item: AuthCredentialInfo): string { return `${item.providerId}:${item.name}`; }

  loadStatus(preferredProvider?: string): void {
    this.loadingStatus = true;
    this.error = '';
    this.subs.add(this.auth.getStatus().subscribe({
      next: res => {
        this.loadingStatus = false;
        if (!res.ok) {
          this.error = res.error || 'Could not load authentication status.';
          return;
        }
        this.providers = res.providers || [];
        const target = preferredProvider || this.selected?.id;
        const match = this.findMatchingProvider(target) || this.providers[0] || null;
        if (match) {
          this.applySelection(match, false);
        }
      },
      error: err => {
        this.loadingStatus = false;
        this.error = this.errorMessage(err, 'Could not load authentication status from Kompile CLI.');
      }
    }));
  }

  selectProvider(provider: AuthProviderStatus): void {
    if (this.selected?.id === provider.id) return;
    if (this.flow && !this.flow.done) {
      this.cancelSignIn();
    }
    this.applySelection(provider, true);
  }

  startSignIn(): void {
    if (!this.selected || this.busy) return;
    this.stopPolling();
    this.busy = true;
    this.error = '';
    this.notice = '';
    this.promptReply = '';
    this.flow = null;
    const providerId = this.selected.oauthProvider || this.selected.id;
    this.subs.add(this.auth.startLogin({
      provider: providerId,
      method: this.selectedMethod || undefined,
      credentialName: this.selected.kind !== 'native' ? this.oauthCredentialName.trim() || undefined : undefined,
      manual: true
    }).subscribe({
      next: snapshot => {
        this.busy = false;
        this.applyFlowSnapshot(snapshot);
      },
      error: err => {
        this.busy = false;
        this.error = this.errorMessage(err, 'Could not start CLI sign-in.');
      }
    }));
  }

  submitPrompt(): void {
    if (!this.flow || !this.flow.prompt || this.busy || !this.promptReply.trim()) return;
    const replyValue = this.promptReply.trim();
    this.busy = true;
    this.error = '';
    this.subs.add(this.auth.replyLogin(this.flow.flowId, this.flow.prompt.promptId, replyValue).subscribe({
      next: snapshot => {
        this.busy = false;
        this.promptReply = '';
        this.applyFlowSnapshot(snapshot);
      },
      error: err => {
        this.busy = false;
        this.error = this.errorMessage(err, 'Could not submit sign-in code.');
      }
    }));
  }

  cancelSignIn(): void {
    if (!this.flow || this.flow.done) return;
    this.stopPolling();
    const id = this.flow.flowId;
    this.subs.add(this.auth.cancelLogin(id).subscribe({
      next: snapshot => { this.flow = snapshot; },
      error: () => { if (this.flow) this.flow = { ...this.flow, done: true, ok: false, message: 'Sign-in cancelled.' }; }
    }));
  }

  saveApiKey(): void {
    if (!this.selected || this.busy || !this.apiKeyValue.trim()) return;
    const provider = this.selected.id;
    const key = this.apiKeyValue.trim();
    const name = this.apiKeyName.trim() || undefined;
    this.busy = true;
    this.error = '';
    this.notice = '';
    this.subs.add(this.auth.saveApiKey(provider, key, name, true).subscribe({
      next: res => {
        this.busy = false;
        this.apiKeyValue = '';
        if (!res.ok) {
          this.error = res.error || 'Could not save API key.';
          return;
        }
        this.changed = true;
        this.notice = res.message || 'API key saved.';
        this.loadStatus(provider);
      },
      error: err => {
        this.busy = false;
        this.error = this.errorMessage(err, 'Could not save API key.');
      }
    }));
  }

  useCredential(cred: AuthCredentialInfo): void {
    if (this.busy) return;
    this.busy = true;
    this.error = '';
    this.notice = '';
    this.subs.add(this.auth.switchCredential(cred.providerId, cred.name).subscribe({
      next: res => {
        this.busy = false;
        if (!res.ok) {
          this.error = res.error || 'Could not switch credential.';
          return;
        }
        this.changed = true;
        this.notice = res.message || `Switched to ${cred.name}.`;
        this.loadStatus(this.selected?.id);
      },
      error: err => {
        this.busy = false;
        this.error = this.errorMessage(err, 'Could not switch credential.');
      }
    }));
  }

  removeCredential(cred: AuthCredentialInfo): void {
    if (this.busy) return;
    this.busy = true;
    this.error = '';
    this.notice = '';
    this.subs.add(this.auth.logout(cred.providerId, cred.name).subscribe({
      next: res => {
        this.busy = false;
        if (!res.ok) {
          this.error = res.error || 'Could not remove credential.';
          return;
        }
        this.changed = true;
        this.notice = res.message || `Removed ${cred.name}.`;
        this.loadStatus(this.selected?.id);
      },
      error: err => {
        this.busy = false;
        this.error = this.errorMessage(err, 'Could not remove credential.');
      }
    }));
  }

  copyText(text: string, message: string): void {
    if (navigator?.clipboard?.writeText) {
      navigator.clipboard.writeText(text).then(() => { this.notice = message; }).catch(() => undefined);
    }
  }

  close(): void {
    this.dialogRef.close({ changed: this.changed });
  }

  private applySelection(provider: AuthProviderStatus, resetFlow: boolean): void {
    this.selected = provider;
    this.selectedMethod = provider.loginMethods?.[0] || '';
    if (resetFlow) {
      this.flow = null;
      this.promptReply = '';
      this.apiKeyValue = '';
      this.apiKeyName = '';
      this.error = '';
      this.notice = '';
    }
  }

  private applyFlowSnapshot(snapshot: AuthLoginFlowSnapshot): void {
    this.flow = snapshot;
    if (snapshot.done) {
      this.stopPolling();
      if (snapshot.ok) {
        this.changed = true;
        this.notice = snapshot.message || 'Sign-in succeeded.';
        this.loadStatus(this.selected?.id);
      }
    } else if (!snapshot.prompt) {
      this.startPolling(snapshot.flowId);
    } else {
      this.stopPolling();
    }
  }

  private startPolling(flowId: string): void {
    this.stopPolling();
    this.pollTimer = setInterval(() => {
      if (!this.flow || this.flow.flowId !== flowId || this.flow.done) {
        this.stopPolling();
        return;
      }
      this.subs.add(this.auth.pollLogin(flowId).subscribe({
        next: snapshot => this.applyFlowSnapshot(snapshot),
        error: () => this.stopPolling()
      }));
    }, 1500);
  }

  private stopPolling(): void {
    if (this.pollTimer) {
      clearInterval(this.pollTimer);
      this.pollTimer = undefined;
    }
  }

  private findMatchingProvider(requested?: string): AuthProviderStatus | undefined {
    const target = (requested || '').trim().toLowerCase();
    if (!target) return undefined;
    if (target === 'agy' || target === 'antigravity') {
      return this.providers.find(p => p.id === 'agy');
    }
    if (target === 'claude' || target === 'claude-code') {
      return this.providers.find(p => p.id === 'claude-code');
    }
    if (target === 'codex' || target === 'openai-codex') {
      return this.providers.find(p => p.oauthProvider === 'openai-codex' || p.id === 'openai');
    }
    return this.providers.find(p => p.id === target || p.oauthProvider === target || p.vendor === target);
  }

  private errorMessage(err: any, fallback: string): string {
    return err?.error?.message || err?.error?.error || err?.message || fallback;
  }
}

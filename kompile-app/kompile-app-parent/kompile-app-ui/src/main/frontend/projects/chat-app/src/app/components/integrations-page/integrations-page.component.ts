/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
import { CommonModule } from '@angular/common';
import { Component, OnDestroy, OnInit } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterModule } from '@angular/router';
import { MatButtonModule } from '@angular/material/button';
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatIconModule } from '@angular/material/icon';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { Subscription } from 'rxjs';
import {
  AuthLoginFlowSnapshot,
  AuthProviderStatus,
  ErpConnectionStatus,
  HarnessAuthService,
  IntegrationTestResponse,
  ObsidianVaultStatus
} from '../cli-auth-dialog/harness-auth.service';

interface SourceTestOption {
  sourceType: string;
  label: string;
  placeholder: string;
  defaultLocator: string;
}

interface GoogleScopeOption {
  scope: string;
  label: string;
  checked: boolean;
}

type ManagerSection = 'cloud' | 'obsidian' | 'erp';

@Component({
  selector: 'app-integrations-page',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    RouterModule,
    MatButtonModule,
    MatCheckboxModule,
    MatIconModule,
    MatProgressBarModule,
    MatSnackBarModule
  ],
  template: `
    <div class="integrations-page">
      <header class="page-header">
        <div>
          <h1>Read-Only Integrations</h1>
          <p class="subtitle">
            Authenticate Google Drive, Gmail, Notion, Reddit, OneDrive, Jira, Confluence, Obsidian, and ERP directly into your local Kompile CredentialStore — zero environment variables required.
          </p>
        </div>
        <div class="header-actions">
          <a mat-stroked-button routerLink="/sources">
            <mat-icon>devices</mat-icon> Sources
          </a>
          <a mat-stroked-button routerLink="/channels">
            <mat-icon>forum</mat-icon> Channels
          </a>
          <button mat-stroked-button type="button" (click)="loadStatus(undefined, true)" [disabled]="loading">
            <mat-icon>refresh</mat-icon> Refresh
          </button>
        </div>
      </header>

      <mat-progress-bar *ngIf="loading || busy || testing || (flow && !flow.done)" mode="indeterminate"></mat-progress-bar>

      <div class="alert error" *ngIf="error" role="alert">
        <span>{{ error }}</span>
        <button mat-icon-button type="button" (click)="error = ''"><mat-icon>close</mat-icon></button>
      </div>
      <div class="alert notice" *ngIf="notice" role="status">
        <span>{{ notice }}</span>
        <button mat-icon-button type="button" (click)="notice = ''"><mat-icon>close</mat-icon></button>
      </div>

      <nav class="section-tabs" role="tablist">
        <button type="button" role="tab" [class.active]="section === 'cloud'" (click)="section = 'cloud'">
          <mat-icon>cloud</mat-icon> Cloud &amp; SaaS ({{ integrationProviders.length }})
        </button>
        <button type="button" role="tab" [class.active]="section === 'obsidian'" (click)="section = 'obsidian'">
          <mat-icon>book</mat-icon> Obsidian Vaults ({{ obsidianVaults.length }})
        </button>
        <button type="button" role="tab" [class.active]="section === 'erp'" (click)="section = 'erp'">
          <mat-icon>business</mat-icon> ERP Connectors ({{ erpConnections.length }})
        </button>
      </nav>

      <!-- Cloud & SaaS Read-Only Integrations -->
      <div class="grid" *ngIf="section === 'cloud'">
        <aside class="provider-list">
          <button
            type="button"
            class="provider-item"
            *ngFor="let p of integrationProviders; trackBy: trackProvider"
            [class.selected]="selected?.id === p.id"
            (click)="selectProvider(p)">
            <div class="provider-item-top">
              <span class="provider-name">{{ p.label }}</span>
              <span class="status-dot" [class.connected]="p.connected"
                    [title]="p.connected ? 'Connected' : 'Disconnected'"></span>
            </div>
            <small class="provider-meta">{{ p.activeAccount || (p.connected ? 'Connected' : 'Not connected') }}</small>
          </button>
          <p class="empty-hint" *ngIf="!loading && integrationProviders.length === 0">
            No read-only integration providers reported by Kompile CLI.
          </p>
        </aside>

        <section class="detail-pane" *ngIf="selected as provider">
          <div class="detail-header card">
            <div>
              <h2>{{ provider.label }}</h2>
              <p class="status-text" [class.connected]="provider.connected">{{ provider.statusText }}</p>
            </div>
            <span class="status-pill" [class.connected]="provider.connected">
              {{ provider.connected ? 'Connected' : 'Not Connected' }}
            </span>
          </div>

          <!-- 1. OAuth App Registration -->
          <form class="card" *ngIf="provider.clientRegistration as reg" (ngSubmit)="saveClientRegistration()">
            <div class="card-header">
              <h3>OAuth App Registration</h3>
              <span class="status-pill" [class.connected]="reg.configured">
                {{ reg.configured ? ('Configured (' + reg.source + ')') : 'Setup Required' }}
              </span>
            </div>
            <p class="hint" *ngIf="reg.setupHint">{{ reg.setupHint }}</p>
            <div class="redirect-row" *ngIf="reg.redirectUri">
              <small>Redirect URI: <code>{{ reg.redirectUri }}</code></small>
              <button mat-button type="button" (click)="copyText(reg.redirectUri!, 'Redirect URI copied')">Copy</button>
            </div>
            <div class="fields-grid">
              <label *ngIf="reg.requiresClientId">
                <span>Client ID {{ reg.clientIdPreview ? '(saved: ' + reg.clientIdPreview + ')' : '' }}</span>
                <input type="text" name="clientId" [(ngModel)]="clientIdInput"
                       placeholder="Paste OAuth application Client ID" autocomplete="off" [disabled]="busy">
              </label>
              <label *ngIf="reg.requiresClientSecret">
                <span>Client Secret {{ reg.hasClientSecret ? '(saved — leave blank to keep)' : '' }}</span>
                <input type="password" name="clientSecret" [(ngModel)]="clientSecretInput"
                       placeholder="Paste OAuth application Client Secret" autocomplete="new-password" [disabled]="busy">
              </label>
              <label *ngIf="reg.requiresTenantId">
                <span>Tenant ID (optional, default: common)</span>
                <input type="text" name="tenantId" [(ngModel)]="tenantIdInput"
                       [placeholder]="reg.tenantId || 'common'" autocomplete="off" [disabled]="busy">
              </label>
            </div>
            <div class="actions">
              <button mat-stroked-button color="primary" type="submit"
                      [disabled]="busy || (!clientIdInput.trim() && !clientSecretInput.trim() && !tenantIdInput.trim())">
                <mat-icon>save</mat-icon> Save App Registration
              </button>
              <button mat-button color="warn" type="button" *ngIf="reg.source === 'store'"
                      (click)="removeClientRegistration()" [disabled]="busy">
                Clear Saved App
              </button>
            </div>
          </form>

          <!-- 2. OAuth Browser Sign-In -->
          <div class="card" *ngIf="provider.interactiveLogin">
            <div class="card-header">
              <h3>OAuth Sign-In</h3>
            </div>

            <!-- Google read-only scope checkboxes -->
            <div class="scope-box" *ngIf="provider.id === 'google'">
              <div class="scope-title">Google Read-Only Scopes</div>
              <p class="hint">
                Pick only the scopes enabled on your Google Cloud OAuth consent screen. Drive + Gmail are checked by default; enable Docs or Calendar if configured in GCP.
              </p>
              <div class="scope-checks">
                <mat-checkbox *ngFor="let s of googleScopes" [(ngModel)]="s.checked" [disabled]="busy">
                  {{ s.label }}
                </mat-checkbox>
              </div>
            </div>

            <div class="signin-controls" *ngIf="!flow || flow.done">
              <label>
                <span>Account Label (optional)</span>
                <input type="text" [(ngModel)]="oauthCredentialName" placeholder="e.g. personal or work" [disabled]="busy">
              </label>
              <mat-checkbox [(ngModel)]="manualOAuth" [disabled]="busy">
                Manual code / redirect URL paste
              </mat-checkbox>
              <div class="actions">
                <button mat-flat-button color="primary" type="button" (click)="startSignIn()" [disabled]="busy">
                  <mat-icon>login</mat-icon>
                  {{ provider.connected ? 'Sign in / Switch Account' : 'Sign in with Browser' }}
                </button>
              </div>
            </div>

            <div class="flow-panel" *ngIf="flow as activeFlow">
              <ul class="flow-messages" *ngIf="activeFlow.messages?.length">
                <li *ngFor="let msg of activeFlow.messages">{{ msg }}</li>
              </ul>
              <div *ngIf="activeFlow.authorizationUrl" class="auth-url-box">
                <p *ngIf="activeFlow.instructions">{{ activeFlow.instructions }}</p>
                <div class="actions">
                  <a mat-flat-button color="primary" [href]="activeFlow.authorizationUrl"
                     target="_blank" rel="noopener noreferrer">
                    <mat-icon>open_in_new</mat-icon> Open Sign-In Page
                  </a>
                  <button mat-stroked-button type="button"
                          (click)="copyText(activeFlow.authorizationUrl!, 'Authorization URL copied')">
                    Copy URL
                  </button>
                </div>
              </div>
              <form *ngIf="activeFlow.prompt as prompt" (ngSubmit)="submitFlowReply()" class="reply-form">
                <label>
                  <span>{{ prompt.message }}</span>
                  <input [type]="prompt.secret ? 'password' : 'text'" name="flowReply"
                         [(ngModel)]="flowReplyInput" autocomplete="off" [disabled]="busy">
                </label>
                <button mat-flat-button color="primary" type="submit" [disabled]="busy || !flowReplyInput.trim()">
                  Submit
                </button>
              </form>
              <div class="actions" *ngIf="!activeFlow.done">
                <button mat-button color="warn" type="button" (click)="cancelFlow()">Cancel Sign-In</button>
              </div>
            </div>
          </div>

          <!-- 3. Static Integration Secret / Token -->
          <form class="card" *ngIf="provider.supportsApiKey" (ngSubmit)="saveApiKey()">
            <div class="card-header">
              <h3>Static Token / Integration Secret</h3>
            </div>
            <p class="hint" *ngIf="provider.id === 'notion'">
              Fastest option for Notion: create an Internal Integration at <code>notion.so/profile/integrations</code>, share pages/databases with it, and paste the <code>ntn_...</code> secret below.
            </p>
            <div class="fields-grid">
              <label>
                <span>Token / Secret</span>
                <input type="password" name="apiKey" [(ngModel)]="apiKeyInput"
                       placeholder="Paste integration token or API secret" autocomplete="new-password" [disabled]="busy">
              </label>
              <label>
                <span>Label (optional)</span>
                <input type="text" name="apiKeyLabel" [(ngModel)]="apiKeyLabel"
                       placeholder="default" autocomplete="off" [disabled]="busy">
              </label>
            </div>
            <div class="actions">
              <button mat-flat-button color="primary" type="submit" [disabled]="busy || !apiKeyInput.trim()">
                <mat-icon>vpn_key</mat-icon> Save Token
              </button>
            </div>
          </form>

          <!-- 4. Saved Accounts -->
          <div class="card" *ngIf="provider.credentials?.length">
            <div class="card-header">
              <h3>Saved Credentials</h3>
            </div>
            <div class="cred-row" *ngFor="let c of provider.credentials">
              <div>
                <strong>{{ c.name }}</strong>
                <span class="badge active" *ngIf="c.active">Active</span>
                <span class="badge">{{ c.type }}</span>
                <small class="meta" *ngIf="c.identity"> · {{ c.identity }}</small>
              </div>
              <div class="actions" *ngIf="c.type !== 'channel'">
                <button mat-stroked-button type="button" *ngIf="!c.active"
                        (click)="switchCredential(c.name)" [disabled]="busy">Use</button>
                <button mat-button color="warn" type="button"
                        (click)="logout(c.name)" [disabled]="busy">Disconnect</button>
              </div>
              <div class="actions" *ngIf="c.type === 'channel'">
                <a mat-stroked-button routerLink="/channels">Manage in Channels</a>
              </div>
            </div>
          </div>

          <!-- 5. 1-Click Test Read (Dry-Run Preview) -->
          <form class="card test-card" *ngIf="testOptionsFor(provider.id).length > 0" (ngSubmit)="runTestRead()">
            <div class="card-header">
              <h3>Test Read (Dry-Run Preview)</h3>
              <span class="hint-inline">Zero persistence · up to 3 items</span>
            </div>
            <div class="fields-grid">
              <label *ngIf="testOptionsFor(provider.id).length > 1">
                <span>Service</span>
                <select name="testSourceType" [(ngModel)]="selectedTestSource" (ngModelChange)="onTestSourceChange($event)">
                  <option *ngFor="let opt of testOptionsFor(provider.id)" [value]="opt.sourceType">{{ opt.label }}</option>
                </select>
              </label>
              <label>
                <span>Locator (optional)</span>
                <input type="text" name="testLocator" [(ngModel)]="testLocator"
                       [placeholder]="activeTestOption(provider.id)?.placeholder || 'Optional path, URL, or ID'"
                       [disabled]="testing">
              </label>
            </div>
            <div class="actions">
              <button mat-flat-button color="primary" type="submit" [disabled]="testing">
                <mat-icon>play_arrow</mat-icon>
                {{ testing ? 'Testing Read…' : 'Test Read (3 items)' }}
              </button>
            </div>
            <div class="test-result" *ngIf="testResult as res" [class.ok]="res.ok" [class.fail]="!res.ok">
              <div class="test-result-head">
                <mat-icon>{{ res.ok ? 'check_circle' : 'error' }}</mat-icon>
                <strong>{{ res.ok ? (res.summary || 'Dry-run read succeeded') : (res.error || 'Dry-run read failed') }}</strong>
              </div>
              <pre *ngIf="res.output">{{ res.output }}</pre>
              <pre *ngIf="!res.output && res.stderr">{{ res.stderr }}</pre>
            </div>
          </form>
        </section>
      </div>

      <!-- Obsidian Vaults -->
      <div class="single-grid" *ngIf="section === 'obsidian'">
        <div class="card">
          <h3>Configured Obsidian Vaults</h3>
          <p class="empty-hint" *ngIf="obsidianVaults.length === 0">No Obsidian vaults configured yet.</p>
          <div class="cred-row" *ngFor="let v of obsidianVaults">
            <div>
              <strong>{{ v.name }}</strong>
              <span class="badge active" *ngIf="v.enabled">Enabled</span>
              <div class="meta">{{ v.vaultPath || v.restApiUrl }}</div>
            </div>
            <div class="actions">
              <button mat-stroked-button type="button" (click)="runDirectTest('obsidian', v.vaultPath || '')" [disabled]="testing">
                Test Read
              </button>
              <button mat-button color="warn" type="button" (click)="removeObsidian(v.name)" [disabled]="busy">
                Remove
              </button>
            </div>
          </div>
        </div>
        <form class="card" (ngSubmit)="saveObsidian()">
          <h3>Add / Update Obsidian Vault</h3>
          <div class="fields-grid">
            <label>
              <span>Name</span>
              <input type="text" name="obsName" [(ngModel)]="obsName" placeholder="default" required>
            </label>
            <label>
              <span>Local Vault Directory</span>
              <input type="text" name="obsPath" [(ngModel)]="obsPath" placeholder="/home/user/Obsidian/Notes">
            </label>
            <label>
              <span>Local REST API URL (optional)</span>
              <input type="text" name="obsUrl" [(ngModel)]="obsUrl" placeholder="http://127.0.0.1:27123">
            </label>
            <label>
              <span>Local REST API Token (optional)</span>
              <input type="password" name="obsToken" [(ngModel)]="obsToken" autocomplete="new-password">
            </label>
          </div>
          <div class="actions">
            <button mat-flat-button color="primary" type="submit" [disabled]="busy || (!obsPath.trim() && !obsUrl.trim())">
              Save Vault
            </button>
          </div>
        </form>
        <div class="card test-result" *ngIf="testResult as res" [class.ok]="res.ok" [class.fail]="!res.ok">
          <div class="test-result-head">
            <mat-icon>{{ res.ok ? 'check_circle' : 'error' }}</mat-icon>
            <strong>{{ res.ok ? (res.summary || 'Dry-run read succeeded') : (res.error || 'Dry-run read failed') }}</strong>
          </div>
          <pre *ngIf="res.output">{{ res.output }}</pre>
        </div>
      </div>

      <!-- ERP Connections -->
      <div class="single-grid" *ngIf="section === 'erp'">
        <div class="card">
          <h3>Configured ERP Connections</h3>
          <p class="empty-hint" *ngIf="erpConnections.length === 0">No ERP connections configured yet.</p>
          <div class="cred-row" *ngFor="let e of erpConnections">
            <div>
              <strong>{{ e.sourceType }}:{{ e.name }}</strong>
              <div class="meta">{{ e.serviceRoot }} <span *ngIf="e.username">· {{ e.username }}</span></div>
            </div>
            <div class="actions">
              <button mat-button color="warn" type="button" (click)="removeErp(e.sourceType, e.name)" [disabled]="busy">
                Remove
              </button>
            </div>
          </div>
        </div>
        <form class="card" (ngSubmit)="saveErp()">
          <h3>Add / Update ERP Connection</h3>
          <div class="fields-grid">
            <label>
              <span>ERP Type</span>
              <select name="erpType" [(ngModel)]="erpType">
                <option *ngFor="let t of erpTypes" [value]="t">{{ t }}</option>
              </select>
            </label>
            <label>
              <span>Connection Name</span>
              <input type="text" name="erpName" [(ngModel)]="erpName" placeholder="prod" required>
            </label>
            <label>
              <span>Service Root URL</span>
              <input type="text" name="erpRoot" [(ngModel)]="erpRoot" placeholder="https://erp.example.com/api" required>
            </label>
            <label>
              <span>Username / Client (optional)</span>
              <input type="text" name="erpUser" [(ngModel)]="erpUser" autocomplete="off">
            </label>
            <label>
              <span>Password / API Token</span>
              <input type="password" name="erpSecret" [(ngModel)]="erpSecret" autocomplete="new-password" required>
            </label>
          </div>
          <div class="actions">
            <button mat-flat-button color="primary" type="submit" [disabled]="busy || !erpRoot.trim() || !erpSecret.trim()">
              Save ERP Connection
            </button>
          </div>
        </form>
      </div>
    </div>
  `,
  styles: [`
    .integrations-page { padding: 20px 24px; max-width: 1280px; margin: 0 auto; }
    .page-header { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; margin-bottom: 16px; flex-wrap: wrap; }
    .page-header h1 { margin: 0 0 4px; font-size: 24px; }
    .subtitle { margin: 0; color: var(--text-secondary, #6b7280); font-size: 13px; max-width: 720px; }
    .header-actions { display: flex; gap: 8px; flex-wrap: wrap; }
    .alert { display: flex; justify-content: space-between; align-items: center; padding: 10px 14px; border-radius: 8px; margin: 12px 0; font-size: 13px; }
    .alert.error { background: rgba(220, 38, 38, 0.12); color: #dc2626; }
    .alert.notice { background: rgba(22, 163, 74, 0.12); color: #15803d; }
    .section-tabs { display: flex; gap: 8px; margin: 14px 0 18px; border-bottom: 1px solid var(--border-color, #e5e7eb); padding-bottom: 8px; flex-wrap: wrap; }
    .section-tabs button { display: inline-flex; align-items: center; gap: 6px; padding: 8px 14px; border-radius: 8px; border: 1px solid transparent; background: transparent; color: inherit; cursor: pointer; font-weight: 500; }
    .section-tabs button.active { background: rgba(25, 118, 210, 0.12); border-color: rgba(25, 118, 210, 0.35); color: #1976d2; }
    .grid { display: grid; grid-template-columns: 270px 1fr; gap: 20px; align-items: start; }
    .single-grid { display: flex; flex-direction: column; gap: 16px; max-width: 880px; }
    @media (max-width: 860px) { .grid { grid-template-columns: 1fr; } }
    .provider-list { display: flex; flex-direction: column; gap: 6px; }
    .provider-item { text-align: left; padding: 12px 14px; border-radius: 10px; border: 1px solid var(--border-color, #e5e7eb); background: var(--surface-card, transparent); color: inherit; cursor: pointer; }
    .provider-item.selected { border-color: #1976d2; background: rgba(25, 118, 210, 0.08); }
    .provider-item-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
    .provider-name { font-weight: 600; font-size: 14px; }
    .provider-meta { display: block; margin-top: 2px; font-size: 12px; color: var(--text-secondary, #6b7280); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
    .status-dot { width: 9px; height: 9px; border-radius: 50%; background: #9ca3af; flex-shrink: 0; }
    .status-dot.connected { background: #16a34a; }
    .detail-pane { display: flex; flex-direction: column; gap: 16px; }
    .card { border: 1px solid var(--border-color, #e5e7eb); border-radius: 10px; padding: 16px; background: var(--surface-card, transparent); }
    .detail-header { display: flex; justify-content: space-between; align-items: center; gap: 12px; }
    .detail-header h2 { margin: 0; font-size: 20px; }
    .status-text { margin: 4px 0 0; font-size: 13px; color: var(--text-secondary, #6b7280); }
    .status-text.connected { color: #16a34a; }
    .card-header { display: flex; justify-content: space-between; align-items: center; gap: 12px; margin-bottom: 10px; }
    .card-header h3 { margin: 0; font-size: 15px; }
    .status-pill { font-size: 12px; font-weight: 600; padding: 3px 10px; border-radius: 999px; background: rgba(156, 163, 175, 0.2); }
    .status-pill.connected { background: rgba(22, 163, 74, 0.18); color: #16a34a; }
    .hint { font-size: 12px; color: var(--text-secondary, #6b7280); margin: 0 0 10px; }
    .hint-inline { font-size: 12px; color: var(--text-secondary, #6b7280); }
    .redirect-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 6px 10px; border-radius: 6px; background: rgba(128, 128, 128, 0.08); margin-bottom: 10px; }
    .fields-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(240px, 1fr)); gap: 10px; margin-bottom: 12px; }
    label { display: flex; flex-direction: column; gap: 4px; font-size: 12px; font-weight: 500; }
    input, select { padding: 8px 10px; border-radius: 6px; border: 1px solid var(--border-color, #d1d5db); background: inherit; color: inherit; font-size: 13px; }
    .scope-box { padding: 10px 12px; border-radius: 8px; background: rgba(25, 118, 210, 0.06); margin-bottom: 12px; }
    .scope-title { font-weight: 600; font-size: 13px; margin-bottom: 4px; }
    .scope-checks { display: flex; flex-wrap: wrap; gap: 8px 18px; }
    .signin-controls { display: flex; flex-direction: column; gap: 10px; }
    .actions { display: flex; gap: 8px; flex-wrap: wrap; align-items: center; }
    .flow-panel { margin-top: 10px; padding: 12px; border-radius: 8px; background: rgba(128, 128, 128, 0.08); display: flex; flex-direction: column; gap: 10px; }
    .flow-messages { margin: 0; padding-left: 18px; font-size: 12px; }
    .auth-url-box p { margin: 0 0 8px; font-size: 13px; }
    .reply-form { display: flex; gap: 8px; align-items: flex-end; flex-wrap: wrap; }
    .reply-form label { flex: 1; min-width: 220px; }
    .cred-row { display: flex; justify-content: space-between; align-items: center; gap: 12px; padding: 8px 0; border-top: 1px solid var(--border-color, #e5e7eb); flex-wrap: wrap; }
    .cred-row:first-of-type { border-top: none; }
    .badge { display: inline-block; font-size: 11px; padding: 1px 7px; border-radius: 999px; margin-left: 6px; background: rgba(128, 128, 128, 0.16); }
    .badge.active { background: rgba(22, 163, 74, 0.18); color: #16a34a; }
    .meta { font-size: 12px; color: var(--text-secondary, #6b7280); }
    .test-result { margin-top: 12px; padding: 12px; border-radius: 8px; border: 1px solid var(--border-color, #e5e7eb); }
    .test-result.ok { border-color: rgba(22, 163, 74, 0.45); background: rgba(22, 163, 74, 0.08); }
    .test-result.fail { border-color: rgba(220, 38, 38, 0.45); background: rgba(220, 38, 38, 0.08); }
    .test-result-head { display: flex; align-items: center; gap: 8px; font-size: 13px; }
    .test-result pre { margin: 8px 0 0; padding: 10px; border-radius: 6px; background: rgba(0, 0, 0, 0.25); font-size: 12px; white-space: pre-wrap; max-height: 280px; overflow: auto; }
    .empty-hint { font-size: 13px; color: var(--text-secondary, #6b7280); margin: 6px 0; }
    @media (max-width: 768px) {
      .integrations-page { padding: 12px 10px; }
      .fields-grid { grid-template-columns: 1fr; }
      .reply-form { flex-direction: column; align-items: stretch; }
      .reply-form label { min-width: 0; width: 100%; }
      .integrations-page input, .integrations-page select, .integrations-page textarea {
        width: 100%; min-width: 0; box-sizing: border-box; min-height: 40px; font-size: 16px;
      }
    }
  `]
})
export class IntegrationsPageComponent implements OnInit, OnDestroy {
  section: ManagerSection = 'cloud';
  loading = false;
  busy = false;
  testing = false;
  error = '';
  notice = '';

  integrationProviders: AuthProviderStatus[] = [];
  obsidianVaults: ObsidianVaultStatus[] = [];
  erpConnections: ErpConnectionStatus[] = [];
  selected: AuthProviderStatus | null = null;

  clientIdInput = '';
  clientSecretInput = '';
  tenantIdInput = '';

  oauthCredentialName = '';
  manualOAuth = false;
  flow: AuthLoginFlowSnapshot | null = null;
  flowReplyInput = '';
  private pollTimer: ReturnType<typeof setTimeout> | null = null;

  apiKeyInput = '';
  apiKeyLabel = '';

  selectedTestSource = '';
  testLocator = '';
  testResult: IntegrationTestResponse | null = null;

  googleScopes: GoogleScopeOption[] = [
    { scope: 'https://www.googleapis.com/auth/drive.readonly', label: 'Google Drive (read-only)', checked: true },
    { scope: 'https://www.googleapis.com/auth/gmail.readonly', label: 'Gmail (read-only)', checked: true },
    { scope: 'https://www.googleapis.com/auth/documents.readonly', label: 'Google Docs (read-only)', checked: false },
    { scope: 'https://www.googleapis.com/auth/calendar.readonly', label: 'Google Calendar (read-only)', checked: false }
  ];

  obsName = 'default';
  obsPath = '';
  obsUrl = '';
  obsToken = '';

  readonly erpTypes = [
    'odoo', 'salesforce', 'sap_netweaver', 'odata', 'dynamics365',
    'netsuite', 'oracle_fusion', 'oracle_ebs', 'jd_edwards', 'infor_mongoose', 'acumatica'
  ];
  erpType = 'odoo';
  erpName = 'default';
  erpRoot = '';
  erpUser = '';
  erpSecret = '';

  private readonly subs = new Subscription();

  private readonly sourceOptionsByProvider: Record<string, SourceTestOption[]> = {
    google: [
      { sourceType: 'gdrive', label: 'Google Drive (gdrive)', placeholder: 'root, My Drive folder URL, or file URL', defaultLocator: 'root' },
      { sourceType: 'gmail', label: 'Gmail (gmail)', placeholder: 'Optional query (e.g. label:inbox)', defaultLocator: '' },
      { sourceType: 'gdocs', label: 'Google Docs (gdocs)', placeholder: 'Google Doc URL or document ID', defaultLocator: '' },
      { sourceType: 'google_workspace', label: 'Google Workspace (all)', placeholder: 'Optional query', defaultLocator: '' }
    ],
    notion: [
      { sourceType: 'notion', label: 'Notion (notion)', placeholder: 'workspace, page URL, or database URL', defaultLocator: 'workspace' }
    ],
    reddit: [
      { sourceType: 'reddit', label: 'Reddit (reddit)', placeholder: 'r/LocalLLaMA, r/java, post URL, or home', defaultLocator: 'r/LocalLLaMA' }
    ],
    microsoft: [
      { sourceType: 'onedrive', label: 'OneDrive (onedrive)', placeholder: 'Folder path or item ID', defaultLocator: '' }
    ],
    atlassian: [
      { sourceType: 'jira', label: 'Jira (jira)', placeholder: 'Site URL or project key', defaultLocator: '' },
      { sourceType: 'confluence', label: 'Confluence (confluence)', placeholder: 'Space key or page URL', defaultLocator: '' }
    ],
    slack: [
      { sourceType: 'slack', label: 'Slack (slack)', placeholder: 'Channel ID (e.g. C01234567)', defaultLocator: '' }
    ],
    discord: [
      { sourceType: 'discord', label: 'Discord (discord)', placeholder: 'Channel ID or Guild ID', defaultLocator: '' }
    ],
    email: [
      { sourceType: 'email', label: 'Email IMAP (email)', placeholder: 'INBOX', defaultLocator: 'INBOX' }
    ]
  };

  constructor(
    private readonly auth: HarnessAuthService,
    private readonly snackBar: MatSnackBar
  ) {}

  ngOnInit(): void {
    this.loadStatus();
  }

  ngOnDestroy(): void {
    this.clearPoll();
    this.subs.unsubscribe();
  }

  trackProvider(_index: number, item: AuthProviderStatus): string {
    return item.id;
  }

  testOptionsFor(providerId: string): SourceTestOption[] {
    return this.sourceOptionsByProvider[providerId.toLowerCase()] || [];
  }

  activeTestOption(providerId: string): SourceTestOption | undefined {
    const opts = this.testOptionsFor(providerId);
    return opts.find(o => o.sourceType === this.selectedTestSource) || opts[0];
  }

  onTestSourceChange(sourceType: string): void {
    const opt = this.selected ? this.testOptionsFor(this.selected.id).find(o => o.sourceType === sourceType) : undefined;
    this.testLocator = opt?.defaultLocator || '';
    this.testResult = null;
  }

  loadStatus(selectId?: string, refresh = false): void {
    this.loading = true;
    this.error = '';
    this.subs.add(
      this.auth.getStatus(refresh).subscribe({
        next: res => {
          this.loading = false;
          if (!res?.ok) {
            this.error = res?.error || 'Could not load integration auth status.';
            return;
          }
          const all = res.providers || [];
          this.integrationProviders = all.filter(p => p.category === 'integration');
          this.obsidianVaults = res.obsidianVaults || [];
          this.erpConnections = res.erpConnections || [];
          const wanted = selectId || this.selected?.id;
          const next = (wanted ? this.integrationProviders.find(p => p.id === wanted) : null)
            || this.integrationProviders[0]
            || null;
          if (next) {
            this.selectProvider(next, true);
          } else {
            this.selected = null;
          }
        },
        error: err => {
          this.loading = false;
          this.error = err?.error?.message || err?.message || 'Failed to load integration auth status.';
        }
      })
    );
  }

  selectProvider(provider: AuthProviderStatus, preserveTest = false): void {
    const switched = this.selected?.id !== provider.id;
    this.selected = provider;
    if (switched) {
      this.clearPoll();
      this.flow = null;
      this.flowReplyInput = '';
      this.clientIdInput = '';
      this.clientSecretInput = '';
      this.tenantIdInput = provider.clientRegistration?.tenantId || '';
      this.apiKeyInput = '';
      this.apiKeyLabel = '';
      this.error = '';
      this.notice = '';
      const opts = this.testOptionsFor(provider.id);
      this.selectedTestSource = opts[0]?.sourceType || '';
      this.testLocator = opts[0]?.defaultLocator || '';
      if (!preserveTest) {
        this.testResult = null;
      }
    }
  }

  saveClientRegistration(): void {
    if (!this.selected) return;
    this.busy = true;
    this.error = '';
    this.notice = '';
    const id = this.selected.id;
    this.subs.add(
      this.auth.saveClientRegistration({
        provider: id,
        clientId: this.clientIdInput.trim() || undefined,
        clientSecret: this.clientSecretInput.trim() || undefined,
        tenantId: this.tenantIdInput.trim() || undefined
      }).subscribe({
        next: res => {
          this.busy = false;
          if (!res?.ok) {
            this.error = res?.error || 'Failed to save OAuth app registration.';
            return;
          }
          this.clientIdInput = '';
          this.clientSecretInput = '';
          this.notice = res.message || `Saved OAuth app registration for ${id}.`;
          this.loadStatus(id, true);
        },
        error: err => {
          this.busy = false;
          this.error = err?.error?.message || err?.message || 'Failed to save OAuth app registration.';
        }
      })
    );
  }

  removeClientRegistration(): void {
    if (!this.selected) return;
    this.busy = true;
    this.error = '';
    const id = this.selected.id;
    this.subs.add(
      this.auth.removeClientRegistration(id).subscribe({
        next: res => {
          this.busy = false;
          if (!res?.ok) {
            this.error = res?.error || 'Failed to clear saved OAuth app registration.';
            return;
          }
          this.notice = res.message || `Removed OAuth app registration for ${id}.`;
          this.loadStatus(id, true);
        },
        error: err => {
          this.busy = false;
          this.error = err?.error?.message || err?.message || 'Failed to clear saved OAuth app registration.';
        }
      })
    );
  }

  startSignIn(): void {
    if (!this.selected) return;
    const providerId = this.selected.id;
    let scopes: string | undefined;
    if (providerId === 'google') {
      const picked = this.googleScopes.filter(s => s.checked).map(s => s.scope);
      if (picked.length === 0) {
        this.error = 'Select at least one Google read-only scope.';
        return;
      }
      scopes = picked.join(' ');
    }
    this.busy = true;
    this.error = '';
    this.notice = '';
    this.clearPoll();
    this.subs.add(
      this.auth.startLogin({
        provider: providerId,
        method: this.selected.loginMethods?.[0] || 'browser',
        credentialName: this.oauthCredentialName.trim() || undefined,
        manual: this.manualOAuth,
        scopes
      }).subscribe({
        next: snap => {
          this.busy = false;
          this.flow = snap;
          if (snap.done) {
            this.handleFlowCompleted(snap, providerId);
          } else {
            this.schedulePoll(snap.flowId, providerId);
          }
        },
        error: err => {
          this.busy = false;
          this.error = err?.error?.message || err?.message || `Failed to start sign-in for ${providerId}.`;
        }
      })
    );
  }

  submitFlowReply(): void {
    if (!this.flow || !this.flowReplyInput.trim()) return;
    const flowId = this.flow.flowId;
    const promptId = this.flow.prompt?.promptId || '';
    const value = this.flowReplyInput.trim();
    const providerId = this.selected?.id;
    this.busy = true;
    this.flowReplyInput = '';
    this.subs.add(
      this.auth.replyLogin(flowId, promptId, value).subscribe({
        next: snap => {
          this.busy = false;
          this.flow = snap;
          if (snap.done) {
            this.handleFlowCompleted(snap, providerId);
          } else {
            this.schedulePoll(flowId, providerId);
          }
        },
        error: err => {
          this.busy = false;
          this.error = err?.error?.message || err?.message || 'Failed to submit sign-in reply.';
        }
      })
    );
  }

  cancelFlow(): void {
    if (!this.flow) return;
    const flowId = this.flow.flowId;
    this.clearPoll();
    this.subs.add(
      this.auth.cancelLogin(flowId).subscribe({
        next: snap => { this.flow = snap; },
        error: () => { this.flow = null; }
      })
    );
  }

  saveApiKey(): void {
    if (!this.selected || !this.apiKeyInput.trim()) return;
    const id = this.selected.id;
    this.busy = true;
    this.error = '';
    this.notice = '';
    this.subs.add(
      this.auth.saveApiKey(id, this.apiKeyInput.trim(), this.apiKeyLabel.trim() || undefined, true).subscribe({
        next: res => {
          this.busy = false;
          if (!res?.ok) {
            this.error = res?.error || 'Failed to save token.';
            return;
          }
          this.apiKeyInput = '';
          this.apiKeyLabel = '';
          this.notice = res.message || `Saved token for ${id}.`;
          this.loadStatus(id, true);
        },
        error: err => {
          this.busy = false;
          this.error = err?.error?.message || err?.message || 'Failed to save token.';
        }
      })
    );
  }

  switchCredential(credentialName: string): void {
    if (!this.selected) return;
    const id = this.selected.id;
    this.busy = true;
    this.subs.add(
      this.auth.switchCredential(id, credentialName).subscribe({
        next: res => {
          this.busy = false;
          if (!res?.ok) this.error = res?.error || 'Failed to switch credential.';
          else this.notice = res.message || `Switched active ${id} credential to '${credentialName}'.`;
          this.loadStatus(id, true);
        },
        error: err => {
          this.busy = false;
          this.error = err?.error?.message || err?.message || 'Failed to switch credential.';
        }
      })
    );
  }

  logout(credentialName: string): void {
    if (!this.selected) return;
    const id = this.selected.id;
    this.busy = true;
    this.subs.add(
      this.auth.logout(id, credentialName).subscribe({
        next: res => {
          this.busy = false;
          if (!res?.ok) this.error = res?.error || 'Failed to disconnect credential.';
          else this.notice = res.message || `Disconnected ${id} (${credentialName}).`;
          this.loadStatus(id, true);
        },
        error: err => {
          this.busy = false;
          this.error = err?.error?.message || err?.message || 'Failed to disconnect credential.';
        }
      })
    );
  }

  runTestRead(): void {
    if (!this.selected) return;
    const sourceType = this.selectedTestSource || this.testOptionsFor(this.selected.id)[0]?.sourceType;
    if (!sourceType) return;
    this.runDirectTest(sourceType, this.testLocator);
  }

  runDirectTest(sourceType: string, locator: string): void {
    this.testing = true;
    this.testResult = null;
    this.error = '';
    this.subs.add(
      this.auth.testIntegration({
        sourceType,
        locator: locator?.trim() || undefined,
        maxDocuments: 3
      }).subscribe({
        next: res => {
          this.testing = false;
          this.testResult = res;
        },
        error: err => {
          this.testing = false;
          this.testResult = {
            ok: false,
            sourceType,
            locator,
            exitCode: -1,
            error: err?.error?.message || err?.message || 'Test read request failed.'
          };
        }
      })
    );
  }

  saveObsidian(): void {
    this.busy = true;
    this.error = '';
    this.subs.add(
      this.auth.saveObsidianVault({
        name: this.obsName.trim() || 'default',
        vaultPath: this.obsPath.trim() || undefined,
        restApiUrl: this.obsUrl.trim() || undefined,
        restApiToken: this.obsToken.trim() || undefined,
        enabled: true
      }).subscribe({
        next: res => {
          this.busy = false;
          if (!res?.ok) this.error = res?.error || 'Failed to save Obsidian vault.';
          else {
            this.notice = res.message || 'Saved Obsidian vault.';
            this.obsToken = '';
            this.loadStatus(undefined, true);
          }
        },
        error: err => {
          this.busy = false;
          this.error = err?.error?.message || err?.message || 'Failed to save Obsidian vault.';
        }
      })
    );
  }

  removeObsidian(name: string): void {
    this.busy = true;
    this.subs.add(
      this.auth.removeObsidianVault(name).subscribe({
        next: () => {
          this.busy = false;
          this.notice = `Removed Obsidian vault '${name}'.`;
          this.loadStatus(undefined, true);
        },
        error: err => {
          this.busy = false;
          this.error = err?.error?.message || err?.message || 'Failed to remove Obsidian vault.';
        }
      })
    );
  }

  saveErp(): void {
    this.busy = true;
    this.error = '';
    this.subs.add(
      this.auth.saveErpConnection({
        sourceType: this.erpType,
        name: this.erpName.trim() || 'default',
        serviceRoot: this.erpRoot.trim(),
        username: this.erpUser.trim() || undefined,
        secret: this.erpSecret.trim()
      }).subscribe({
        next: res => {
          this.busy = false;
          if (!res?.ok) this.error = res?.error || 'Failed to save ERP connection.';
          else {
            this.notice = res.message || 'Saved ERP connection.';
            this.erpSecret = '';
            this.loadStatus(undefined, true);
          }
        },
        error: err => {
          this.busy = false;
          this.error = err?.error?.message || err?.message || 'Failed to save ERP connection.';
        }
      })
    );
  }

  removeErp(sourceType: string, name: string): void {
    this.busy = true;
    this.subs.add(
      this.auth.removeErpConnection(sourceType, name).subscribe({
        next: () => {
          this.busy = false;
          this.notice = `Removed ERP connection '${sourceType}:${name}'.`;
          this.loadStatus(undefined, true);
        },
        error: err => {
          this.busy = false;
          this.error = err?.error?.message || err?.message || 'Failed to remove ERP connection.';
        }
      })
    );
  }

  copyText(text: string, label: string): void {
    if (navigator?.clipboard?.writeText) {
      navigator.clipboard.writeText(text).then(
        () => this.snackBar.open(label, 'OK', { duration: 2000 }),
        () => this.snackBar.open('Could not copy to clipboard', 'OK', { duration: 2500 })
      );
    }
  }

  private schedulePoll(flowId: string, providerId?: string): void {
    this.clearPoll();
    this.pollTimer = setTimeout(() => {
      this.subs.add(
        this.auth.pollLogin(flowId).subscribe({
          next: snap => {
            this.flow = snap;
            if (snap.done) {
              this.handleFlowCompleted(snap, providerId);
            } else {
              this.schedulePoll(flowId, providerId);
            }
          },
          error: () => this.clearPoll()
        })
      );
    }, 1500);
  }

  private handleFlowCompleted(snap: AuthLoginFlowSnapshot, providerId?: string): void {
    this.clearPoll();
    if (snap.ok) {
      this.notice = snap.message || 'Sign-in completed.';
      this.loadStatus(providerId, true);
    } else {
      this.error = snap.message || 'Sign-in did not complete.';
    }
  }

  private clearPoll(): void {
    if (this.pollTimer) {
      clearTimeout(this.pollTimer);
      this.pollTimer = null;
    }
  }
}

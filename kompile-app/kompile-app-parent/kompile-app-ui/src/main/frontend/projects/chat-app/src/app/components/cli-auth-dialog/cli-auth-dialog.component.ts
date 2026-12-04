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
  ErpConnectionStatus,
  HarnessAuthService,
  NoteSyncConnectionSummary,
  ObsidianVaultStatus
} from './harness-auth.service';

export type CliAuthDialogTab = 'llm' | 'integration' | 'obsidian' | 'erp';

export interface CliAuthDialogData {
  provider?: string;
  tab?: CliAuthDialogTab;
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

        <nav class="auth-tabs" role="tablist" aria-label="Account categories">
          <button type="button" role="tab" data-testid="auth-tab-llm"
            [class.active]="activeTab === 'llm'" (click)="setTab('llm')">
            LLM Providers ({{ llmProviders.length }})
          </button>
          <button type="button" role="tab" data-testid="auth-tab-integration"
            [class.active]="activeTab === 'integration'" (click)="setTab('integration')">
            Integrations ({{ integrationProviders.length }})
          </button>
          <button type="button" role="tab" data-testid="auth-tab-obsidian"
            [class.active]="activeTab === 'obsidian'" (click)="setTab('obsidian')">
            Obsidian ({{ obsidianVaults.length }})
          </button>
          <button type="button" role="tab" data-testid="auth-tab-erp"
            [class.active]="activeTab === 'erp'" (click)="setTab('erp')">
            ERP ({{ erpConnections.length }})
          </button>
        </nav>

        <div class="auth-layout" *ngIf="(activeTab === 'llm' || activeTab === 'integration') && visibleProviders.length">
          <aside class="provider-list" aria-label="Providers">
            <button type="button" *ngFor="let p of visibleProviders; trackBy: trackProvider"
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

            <!-- OAuth Application Registration (client id / secret / tenant) -->
            <form class="auth-card" *ngIf="provider.clientRegistration as reg" (ngSubmit)="saveClientRegistration()"
              data-testid="oauth-client-card">
              <div class="detail-header">
                <h4>OAuth App Registration</h4>
                <span class="status-pill" [class.connected]="reg.configured">
                  {{ reg.configured ? ('Configured (' + reg.source + ')') : 'Setup Required' }}
                </span>
              </div>
              <p *ngIf="reg.setupHint" class="known-accounts">{{ reg.setupHint }}</p>
              <div *ngIf="reg.redirectUri" class="redirect-row">
                <small>Redirect URI: <code>{{ reg.redirectUri }}</code></small>
                <button mat-button type="button" (click)="copyText(reg.redirectUri!, 'Redirect URI copied')">
                  Copy
                </button>
              </div>
              <div class="key-fields">
                <label *ngIf="reg.requiresClientId">
                  Client ID {{ reg.clientIdPreview ? '(saved: ' + reg.clientIdPreview + ')' : '' }}
                  <input type="text" name="oauthClientId" [(ngModel)]="clientIdInput"
                    placeholder="Paste OAuth application Client ID" autocomplete="off" [disabled]="busy">
                </label>
                <label *ngIf="reg.requiresClientSecret">
                  Client Secret {{ reg.hasClientSecret ? '(saved — leave blank to keep)' : '' }}
                  <input type="password" name="oauthClientSecret" [(ngModel)]="clientSecretInput"
                    placeholder="Paste OAuth application Client Secret" autocomplete="new-password" [disabled]="busy">
                </label>
                <label *ngIf="reg.requiresTenantId">
                  Tenant ID (optional, default: common)
                  <input type="text" name="oauthTenantId" [(ngModel)]="tenantIdInput"
                    [placeholder]="reg.tenantId || 'common'" autocomplete="off" [disabled]="busy">
                </label>
              </div>
              <div class="step-actions">
                <button mat-stroked-button color="primary" type="submit" data-testid="save-oauth-client-btn"
                  [disabled]="busy || (!clientIdInput.trim() && !clientSecretInput.trim() && !tenantIdInput.trim())">
                  <mat-icon>settings</mat-icon> Save App Registration
                </button>
                <button mat-button color="warn" type="button" *ngIf="reg.source === 'store'"
                  (click)="removeClientRegistration()" [disabled]="busy">
                  Clear Saved App
                </button>
              </div>
            </form>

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

            <!-- API Key / Static Token Card -->
            <form class="auth-card" *ngIf="provider.supportsApiKey" (ngSubmit)="saveApiKey()" data-testid="api-key-card">
              <h4>{{ provider.apiKeyLabel || 'API Key' }}</h4>
              <div class="key-fields">
                <label>
                  Credential label (optional)
                  <input type="text" name="apiKeyName" [(ngModel)]="apiKeyName" placeholder="default" [disabled]="busy">
                </label>
                <label>
                  {{ provider.apiKeyLabel || 'API key' }}
                  <input type="password" name="apiKeyValue" [(ngModel)]="apiKeyValue"
                    [placeholder]="'Paste ' + (provider.apiKeyLabel || 'provider API key')" autocomplete="new-password" [disabled]="busy">
                </label>
              </div>
              <button mat-stroked-button color="primary" type="submit" [disabled]="busy || !apiKeyValue.trim()">
                <mat-icon>key</mat-icon> Save {{ provider.apiKeyLabel ? 'Token' : 'API key' }}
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

        <!-- Obsidian Vault Profiles Tab -->
        <section class="standalone-section" *ngIf="activeTab === 'obsidian'" data-testid="obsidian-vault-card">
          <div class="auth-card" *ngIf="obsidianVaults.length">
            <h4>Configured Obsidian Vaults</h4>
            <div class="cred-row" *ngFor="let v of obsidianVaults; trackBy: trackObsidian">
              <div class="cred-info">
                <strong>{{ v.name }}</strong>
                <span class="cred-badge" [class.active]="v.enabled">{{ v.enabled ? 'Enabled' : 'Disabled' }}</span>
                <span class="cred-badge" *ngIf="v.autoWatch">Auto-watch</span>
                <span class="cred-badge" *ngIf="v.hasRestApiToken">REST Token</span>
                <span class="cred-badge" *ngIf="v.vaultPath && v.vaultPathExists === false">Path Missing</span>
                <small>{{ v.vaultPath || v.restApiUrl }} · sync {{ v.syncIntervalMinutes }}m</small>
              </div>
              <div class="cred-actions">
                <button mat-button type="button" (click)="editObsidianVault(v)" [disabled]="busy">Edit</button>
                <button mat-button color="warn" type="button" (click)="removeObsidianVault(v)" [disabled]="busy">Remove</button>
              </div>
            </div>
          </div>

          <form class="auth-card" (ngSubmit)="saveObsidianVault()">
            <h4>Add / Update Obsidian Vault</h4>
            <p class="known-accounts">
              Configure a local vault directory (for direct crawling and NoteSync file watching) and/or an Obsidian Local REST API endpoint.
            </p>
            <div class="key-fields">
              <label>
                Profile name
                <input type="text" name="obsName" [(ngModel)]="obsName" placeholder="default" [disabled]="busy">
              </label>
              <label>
                Local vault directory path
                <input type="text" name="obsVaultPath" [(ngModel)]="obsVaultPath" placeholder="/path/to/MyVault" [disabled]="busy">
              </label>
              <label>
                Local REST API URL (optional)
                <input type="text" name="obsRestApiUrl" [(ngModel)]="obsRestApiUrl" placeholder="https://127.0.0.1:27124" [disabled]="busy">
              </label>
              <label>
                Local REST API Token (optional — stored encrypted in CredentialStore)
                <input type="password" name="obsRestApiToken" [(ngModel)]="obsRestApiToken"
                  placeholder="Paste Obsidian Local REST API key" autocomplete="new-password" [disabled]="busy">
              </label>
              <div class="inline-row">
                <label class="checkbox-label">
                  <input type="checkbox" name="obsEnabled" [(ngModel)]="obsEnabled" [disabled]="busy"> Enabled
                </label>
                <label class="checkbox-label">
                  <input type="checkbox" name="obsAutoWatch" [(ngModel)]="obsAutoWatch" [disabled]="busy"> Auto-watch vault
                </label>
                <label>
                  Sync interval (min)
                  <input type="number" name="obsInterval" [(ngModel)]="obsSyncIntervalMinutes" min="1" max="1440" [disabled]="busy">
                </label>
              </div>
            </div>
            <button mat-flat-button color="primary" type="submit" data-testid="save-obsidian-btn"
              [disabled]="busy || !obsName.trim() || (!obsVaultPath.trim() && !obsRestApiUrl.trim())">
              <mat-icon>save</mat-icon> Save Obsidian Vault
            </button>
          </form>

          <!-- Crawl Manager NoteSync Server Controls -->
          <div class="auth-card" data-testid="notesync-server-card">
            <div class="detail-header">
              <h4>Crawl Manager NoteSync Server</h4>
              <span class="status-pill" [class.connected]="noteSyncReachable">
                {{ noteSyncLoading ? 'Checking…' : (noteSyncReachable ? 'Connected' : 'Offline') }}
              </span>
            </div>
            <p *ngIf="!noteSyncReachable && !noteSyncLoading" class="known-accounts">
              Crawl Manager NoteSync API is not running or not configured. Local Obsidian vault profiles above still work for direct crawls.
            </p>

            <form *ngIf="noteSyncReachable" (ngSubmit)="saveNoteSyncConfig()" class="key-fields">
              <div class="inline-row">
                <label class="checkbox-label">
                  <input type="checkbox" name="nsObsidianEnabled" [(ngModel)]="noteSyncObsidianEnabled" [disabled]="busy"> Obsidian Sync
                </label>
                <label class="checkbox-label">
                  <input type="checkbox" name="nsObsidianWatch" [(ngModel)]="noteSyncObsidianWatch" [disabled]="busy"> Vault File Watcher
                </label>
                <label class="checkbox-label">
                  <input type="checkbox" name="nsNotionEnabled" [(ngModel)]="noteSyncNotionEnabled" [disabled]="busy"> Notion Sync
                </label>
                <label class="checkbox-label">
                  <input type="checkbox" name="nsSchedulerEnabled" [(ngModel)]="noteSyncSchedulerEnabled" [disabled]="busy"> Scheduler
                </label>
              </div>
              <label>
                Scheduler check interval (ms)
                <input type="number" name="nsIntervalMs" [(ngModel)]="noteSyncIntervalMs" min="1000" [disabled]="busy">
              </label>
              <div class="step-actions">
                <button mat-stroked-button color="primary" type="submit" data-testid="save-notesync-config-btn" [disabled]="busy">
                  <mat-icon>sync</mat-icon> Save NoteSync Settings
                </button>
                <button mat-button type="button" (click)="loadNoteSyncConfig()" [disabled]="busy || noteSyncLoading">
                  Refresh
                </button>
              </div>
            </form>

            <div *ngIf="noteSyncReachable" class="key-fields">
              <div class="inline-row">
                <label>
                  Fact Sheet ID
                  <input type="number" name="nsFactSheetId" [(ngModel)]="noteSyncFactSheetId" min="1" [disabled]="busy">
                </label>
                <button mat-stroked-button type="button" data-testid="load-notesync-connections-btn"
                  (click)="loadNoteSyncConnections()" [disabled]="busy || !noteSyncFactSheetId || noteSyncFactSheetId < 1">
                  Load Connections
                </button>
              </div>
              <div class="cred-row" *ngFor="let conn of noteSyncConnections; trackBy: trackNoteSyncConnection">
                <div class="cred-info">
                  <strong>#{{ conn.id }} {{ conn.provider || 'SYNC' }}</strong>
                  <span class="cred-badge" *ngIf="conn.direction">{{ conn.direction }}</span>
                  <span class="cred-badge" [class.active]="conn.enabled">{{ conn.enabled ? 'Enabled' : 'Disabled' }}</span>
                  <small *ngIf="conn.externalScope || conn.status">{{ conn.externalScope }} {{ conn.status ? '· ' + conn.status : '' }}</small>
                </div>
                <div class="cred-actions">
                  <button mat-button type="button" (click)="runNoteSyncAction(conn, 'test')" [disabled]="busy">Test</button>
                  <button mat-button type="button" (click)="runNoteSyncAction(conn, 'pull')" [disabled]="busy">Pull</button>
                  <button mat-button color="primary" type="button" (click)="runNoteSyncAction(conn, 'sync')" [disabled]="busy">Sync</button>
                </div>
              </div>
            </div>
          </div>
        </section>

        <!-- ERP Connections Tab -->
        <section class="standalone-section" *ngIf="activeTab === 'erp'" data-testid="erp-connection-card">
          <div class="auth-card" *ngIf="erpConnections.length">
            <h4>Configured ERP Connections</h4>
            <div class="cred-row" *ngFor="let e of erpConnections; trackBy: trackErp">
              <div class="cred-info">
                <strong>{{ e.name }}</strong>
                <span class="cred-badge">{{ e.sourceType }}</span>
                <span class="cred-badge" *ngIf="e.authMode">{{ e.authMode }}</span>
                <span class="cred-badge" *ngIf="e.expired">Expired</span>
                <small>{{ e.serviceRoot }}{{ e.tenant ? ' · tenant ' + e.tenant : '' }}{{ e.username ? ' · user ' + e.username : '' }}</small>
              </div>
              <div class="cred-actions">
                <button mat-button color="warn" type="button" (click)="removeErpConnection(e)" [disabled]="busy">Remove</button>
              </div>
            </div>
          </div>

          <form class="auth-card" (ngSubmit)="saveErpConnection()">
            <h4>Add / Update Named ERP Connection</h4>
            <p class="known-accounts">
              Stored locally in CredentialStore and referenced by <code>properties.connectionName</code> in crawls.
            </p>
            <div class="key-fields">
              <label>
                ERP source type
                <select name="erpSourceType" [(ngModel)]="erpSourceType" [disabled]="busy">
                  <option *ngFor="let t of erpSourceTypes" [value]="t">{{ t }}</option>
                </select>
              </label>
              <label>
                Connection name
                <input type="text" name="erpName" [(ngModel)]="erpName" placeholder="prod-sap" [disabled]="busy">
              </label>
              <label>
                HTTPS Service Root URL
                <input type="text" name="erpServiceRoot" [(ngModel)]="erpServiceRoot" placeholder="https://erp.example.com/odata/v4" [disabled]="busy">
              </label>
              <label>
                Tenant / Database / Mongoose Config (optional; required for INFOR_MONGOOSE)
                <input type="text" name="erpTenant" [(ngModel)]="erpTenant" placeholder="" [disabled]="busy">
              </label>
              <label>
                Basic Username (leave blank for Bearer token auth)
                <input type="text" name="erpUsername" [(ngModel)]="erpUsername" placeholder="" autocomplete="off" [disabled]="busy">
              </label>
              <label>
                Password or Bearer Token
                <input type="password" name="erpSecret" [(ngModel)]="erpSecret" placeholder="Paste password or bearer token"
                  autocomplete="new-password" [disabled]="busy">
              </label>
            </div>
            <button mat-flat-button color="primary" type="submit" data-testid="save-erp-btn"
              [disabled]="busy || !erpSourceType || !erpName.trim() || !erpServiceRoot.trim() || !erpSecret.trim()">
              <mat-icon>save</mat-icon> Save ERP Connection
            </button>
          </form>
        </section>

        <p *ngIf="!loadingStatus && !providers.length && !error && (activeTab === 'llm' || activeTab === 'integration')" role="status">
          No providers reported by Kompile CLI.
        </p>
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
    .auth-tabs { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 14px; border-bottom: 1px solid var(--border-color, #dee2e6); padding-bottom: 8px; }
    .auth-tabs button { border: 1px solid transparent; border-radius: 6px; background: transparent; color: inherit; padding: 6px 12px; font: inherit; font-size: 0.86rem; font-weight: 500; cursor: pointer; }
    .auth-tabs button:hover { background: var(--bg-hover, rgba(127, 127, 127, 0.1)); }
    .auth-tabs button.active { border-color: var(--color-primary, #1976d2); background: rgba(25, 118, 210, 0.12); color: var(--color-primary, #1976d2); }
    .standalone-section { display: flex; flex-direction: column; gap: 12px; }
    .redirect-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 6px 8px; border-radius: 6px; background: var(--bg-surface, rgba(127, 127, 127, 0.06)); }
    .redirect-row code { font-size: 0.78rem; word-break: break-all; }
    .inline-row { display: flex; flex-wrap: wrap; align-items: center; gap: 14px; }
    .checkbox-label { flex-direction: row; align-items: center; gap: 6px; }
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
  activeTab: CliAuthDialogTab = 'llm';
  providers: AuthProviderStatus[] = [];
  erpSourceTypes: string[] = [];
  erpConnections: ErpConnectionStatus[] = [];
  obsidianVaults: ObsidianVaultStatus[] = [];
  selected: AuthProviderStatus | null = null;
  loadingStatus = false;
  busy = false;
  error = '';
  notice = '';
  changed = false;

  selectedMethod = '';
  oauthCredentialName = '';
  clientIdInput = '';
  clientSecretInput = '';
  tenantIdInput = '';
  apiKeyName = '';
  apiKeyValue = '';
  promptReply = '';
  flow: AuthLoginFlowSnapshot | null = null;

  obsName = 'default';
  obsVaultPath = '';
  obsRestApiUrl = '';
  obsRestApiToken = '';
  obsEnabled = true;
  obsAutoWatch = true;
  obsSyncIntervalMinutes = 15;

  noteSyncLoading = false;
  noteSyncReachable = false;
  noteSyncObsidianEnabled = false;
  noteSyncObsidianWatch = false;
  noteSyncNotionEnabled = false;
  noteSyncSchedulerEnabled = false;
  noteSyncIntervalMs = 300000;
  noteSyncFactSheetId = 1;
  noteSyncConnections: NoteSyncConnectionSummary[] = [];

  erpSourceType = '';
  erpName = '';
  erpServiceRoot = '';
  erpTenant = '';
  erpUsername = '';
  erpSecret = '';

  private pollTimer?: ReturnType<typeof setInterval>;
  private readonly subs = new Subscription();

  constructor(
    private readonly auth: HarnessAuthService,
    private readonly dialogRef: MatDialogRef<CliAuthDialogComponent, CliAuthDialogResult>,
    @Optional() @Inject(MAT_DIALOG_DATA) private readonly data?: CliAuthDialogData
  ) {}

  get llmProviders(): AuthProviderStatus[] {
    return this.providers.filter(p => p.category !== 'integration');
  }

  get integrationProviders(): AuthProviderStatus[] {
    return this.providers.filter(p => p.category === 'integration');
  }

  get visibleProviders(): AuthProviderStatus[] {
    return this.activeTab === 'integration' ? this.integrationProviders : this.llmProviders;
  }

  ngOnInit(): void {
    if (this.data?.tab) {
      this.activeTab = this.data.tab;
    }
    this.loadStatus(this.data?.provider);
    if (this.activeTab === 'obsidian') {
      this.loadNoteSyncConfig();
    }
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
  trackObsidian(_: number, item: ObsidianVaultStatus): string { return item.name; }
  trackErp(_: number, item: ErpConnectionStatus): string { return `${item.sourceType}:${item.name}`; }
  trackNoteSyncConnection(_: number, item: NoteSyncConnectionSummary): number { return item.id; }

  setTab(tab: CliAuthDialogTab): void {
    if (this.activeTab === tab) return;
    if (this.flow && !this.flow.done) {
      this.cancelSignIn();
    }
    this.activeTab = tab;
    this.error = '';
    this.notice = '';
    if (tab === 'obsidian') {
      this.loadNoteSyncConfig();
    }
    if (tab === 'llm' || tab === 'integration') {
      const list = this.visibleProviders;
      const keep = this.selected && list.some(p => p.id === this.selected!.id) ? this.selected : list[0] || null;
      if (keep) {
        this.applySelection(keep, true);
      } else {
        this.selected = null;
      }
    }
  }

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
        this.erpSourceTypes = res.erpSourceTypes || [];
        this.erpConnections = res.erpConnections || [];
        this.obsidianVaults = res.obsidianVaults || [];
        if (!this.erpSourceType && this.erpSourceTypes.length) {
          this.erpSourceType = this.erpSourceTypes[0];
        }
        const target = preferredProvider || this.selected?.id;
        const matched = this.findMatchingProvider(target);
        if (preferredProvider && matched && !this.data?.tab) {
          this.activeTab = matched.category === 'integration' ? 'integration' : 'llm';
        }
        const list = this.visibleProviders;
        const match = (matched && list.some(p => p.id === matched.id) ? matched : list[0]) || null;
        if (match) {
          this.applySelection(match, false);
        } else {
          this.selected = null;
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

  saveClientRegistration(): void {
    if (!this.selected || this.busy) return;
    const providerId = this.selected.oauthProvider || this.selected.id;
    this.busy = true;
    this.error = '';
    this.notice = '';
    this.subs.add(this.auth.saveClientRegistration({
      provider: providerId,
      clientId: this.clientIdInput,
      clientSecret: this.clientSecretInput,
      tenantId: this.tenantIdInput
    }).subscribe({
      next: res => {
        this.busy = false;
        if (!res.ok) {
          this.error = res.error || 'Could not save OAuth app registration.';
          return;
        }
        this.clientIdInput = '';
        this.clientSecretInput = '';
        this.tenantIdInput = '';
        this.changed = true;
        this.notice = res.message || 'OAuth application registration saved.';
        this.loadStatus(this.selected?.id);
      },
      error: err => {
        this.busy = false;
        this.error = this.errorMessage(err, 'Could not save OAuth app registration.');
      }
    }));
  }

  removeClientRegistration(): void {
    if (!this.selected || this.busy) return;
    const providerId = this.selected.oauthProvider || this.selected.id;
    this.busy = true;
    this.error = '';
    this.notice = '';
    this.subs.add(this.auth.removeClientRegistration(providerId).subscribe({
      next: res => {
        this.busy = false;
        if (!res.ok) {
          this.error = res.error || 'Could not remove OAuth app registration.';
          return;
        }
        this.changed = true;
        this.notice = res.message || 'OAuth application registration cleared.';
        this.loadStatus(this.selected?.id);
      },
      error: err => {
        this.busy = false;
        this.error = this.errorMessage(err, 'Could not remove OAuth app registration.');
      }
    }));
  }

  editObsidianVault(vault: ObsidianVaultStatus): void {
    this.obsName = vault.name;
    this.obsVaultPath = vault.vaultPath || '';
    this.obsRestApiUrl = vault.restApiUrl || '';
    this.obsRestApiToken = '';
    this.obsEnabled = vault.enabled;
    this.obsAutoWatch = vault.autoWatch;
    this.obsSyncIntervalMinutes = vault.syncIntervalMinutes || 15;
  }

  saveObsidianVault(): void {
    if (this.busy || !this.obsName.trim()) return;
    this.busy = true;
    this.error = '';
    this.notice = '';
    this.subs.add(this.auth.saveObsidianVault({
      name: this.obsName,
      vaultPath: this.obsVaultPath,
      restApiUrl: this.obsRestApiUrl,
      restApiToken: this.obsRestApiToken,
      enabled: this.obsEnabled,
      autoWatch: this.obsAutoWatch,
      syncIntervalMinutes: Number(this.obsSyncIntervalMinutes) || 15
    }).subscribe({
      next: res => {
        this.busy = false;
        if (!res.ok) {
          this.error = res.error || 'Could not save Obsidian vault.';
          return;
        }
        this.obsRestApiToken = '';
        this.changed = true;
        this.notice = res.message || 'Obsidian vault saved.';
        this.loadStatus();
      },
      error: err => {
        this.busy = false;
        this.error = this.errorMessage(err, 'Could not save Obsidian vault.');
      }
    }));
  }

  removeObsidianVault(vault: ObsidianVaultStatus): void {
    if (this.busy) return;
    this.busy = true;
    this.error = '';
    this.notice = '';
    this.subs.add(this.auth.removeObsidianVault(vault.name).subscribe({
      next: res => {
        this.busy = false;
        if (!res.ok) {
          this.error = res.error || 'Could not remove Obsidian vault.';
          return;
        }
        this.changed = true;
        this.notice = res.message || `Removed Obsidian vault '${vault.name}'.`;
        this.loadStatus();
      },
      error: err => {
        this.busy = false;
        this.error = this.errorMessage(err, 'Could not remove Obsidian vault.');
      }
    }));
  }

  loadNoteSyncConfig(): void {
    this.noteSyncLoading = true;
    this.subs.add(this.auth.getNoteSyncConfig().subscribe({
      next: cfg => {
        this.noteSyncLoading = false;
        this.noteSyncReachable = true;
        this.noteSyncObsidianEnabled = Boolean(cfg.obsidianEnabled);
        this.noteSyncObsidianWatch = Boolean(cfg.obsidianFileWatchEnabled);
        this.noteSyncNotionEnabled = Boolean(cfg.notionEnabled);
        this.noteSyncSchedulerEnabled = Boolean(cfg.schedulerEnabled);
        if (typeof cfg.schedulerCheckIntervalMs === 'number' && cfg.schedulerCheckIntervalMs > 0) {
          this.noteSyncIntervalMs = cfg.schedulerCheckIntervalMs;
        }
      },
      error: () => {
        this.noteSyncLoading = false;
        this.noteSyncReachable = false;
        this.noteSyncConnections = [];
      }
    }));
  }

  saveNoteSyncConfig(): void {
    if (this.busy || !this.noteSyncReachable) return;
    this.busy = true;
    this.error = '';
    this.notice = '';
    this.subs.add(this.auth.updateNoteSyncConfig({
      obsidianEnabled: this.noteSyncObsidianEnabled,
      obsidianFileWatchEnabled: this.noteSyncObsidianWatch,
      notionEnabled: this.noteSyncNotionEnabled,
      schedulerEnabled: this.noteSyncSchedulerEnabled,
      schedulerCheckIntervalMs: Number(this.noteSyncIntervalMs) || 300000
    }).subscribe({
      next: cfg => {
        this.busy = false;
        this.changed = true;
        this.noteSyncObsidianEnabled = Boolean(cfg.obsidianEnabled);
        this.noteSyncObsidianWatch = Boolean(cfg.obsidianFileWatchEnabled);
        this.noteSyncNotionEnabled = Boolean(cfg.notionEnabled);
        this.noteSyncSchedulerEnabled = Boolean(cfg.schedulerEnabled);
        if (typeof cfg.schedulerCheckIntervalMs === 'number' && cfg.schedulerCheckIntervalMs > 0) {
          this.noteSyncIntervalMs = cfg.schedulerCheckIntervalMs;
        }
        this.notice = 'Crawl Manager NoteSync settings updated.';
      },
      error: err => {
        this.busy = false;
        this.error = this.errorMessage(err, 'Could not update NoteSync settings.');
      }
    }));
  }

  loadNoteSyncConnections(): void {
    if (this.busy || !this.noteSyncFactSheetId || this.noteSyncFactSheetId < 1) return;
    this.busy = true;
    this.error = '';
    this.notice = '';
    this.subs.add(this.auth.listNoteSyncConnections(Number(this.noteSyncFactSheetId)).subscribe({
      next: res => {
        this.busy = false;
        this.noteSyncConnections = res.items || [];
        this.notice = `Loaded ${this.noteSyncConnections.length} NoteSync connection(s).`;
      },
      error: err => {
        this.busy = false;
        this.error = this.errorMessage(err, 'Could not list NoteSync connections.');
      }
    }));
  }

  runNoteSyncAction(conn: NoteSyncConnectionSummary, op: 'test' | 'pull' | 'sync'): void {
    if (this.busy) return;
    this.busy = true;
    this.error = '';
    this.notice = '';
    const call = op === 'test'
      ? this.auth.testNoteSyncConnection(conn.id)
      : op === 'pull'
        ? this.auth.pullNoteSyncConnection(conn.id)
        : this.auth.triggerNoteSyncConnection(conn.id);
    this.subs.add(call.subscribe({
      next: () => {
        this.busy = false;
        this.notice = `NoteSync ${op} succeeded for connection #${conn.id}.`;
      },
      error: err => {
        this.busy = false;
        this.error = this.errorMessage(err, `NoteSync ${op} failed for connection #${conn.id}.`);
      }
    }));
  }

  saveErpConnection(): void {
    if (this.busy || !this.erpSourceType || !this.erpName.trim() || !this.erpServiceRoot.trim() || !this.erpSecret.trim()) {
      return;
    }
    this.busy = true;
    this.error = '';
    this.notice = '';
    this.subs.add(this.auth.saveErpConnection({
      sourceType: this.erpSourceType,
      name: this.erpName,
      serviceRoot: this.erpServiceRoot,
      tenant: this.erpTenant,
      username: this.erpUsername,
      secret: this.erpSecret
    }).subscribe({
      next: res => {
        this.busy = false;
        if (!res.ok) {
          this.error = res.error || 'Could not save ERP connection.';
          return;
        }
        this.erpSecret = '';
        this.changed = true;
        this.notice = res.message || 'ERP connection saved.';
        this.loadStatus();
      },
      error: err => {
        this.busy = false;
        this.error = this.errorMessage(err, 'Could not save ERP connection.');
      }
    }));
  }

  removeErpConnection(conn: ErpConnectionStatus): void {
    if (this.busy) return;
    this.busy = true;
    this.error = '';
    this.notice = '';
    this.subs.add(this.auth.removeErpConnection(conn.sourceType, conn.name).subscribe({
      next: res => {
        this.busy = false;
        if (!res.ok) {
          this.error = res.error || 'Could not remove ERP connection.';
          return;
        }
        this.changed = true;
        this.notice = res.message || `Removed ERP connection '${conn.name}'.`;
        this.loadStatus();
      },
      error: err => {
        this.busy = false;
        this.error = this.errorMessage(err, 'Could not remove ERP connection.');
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
      this.clientIdInput = '';
      this.clientSecretInput = '';
      this.tenantIdInput = '';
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

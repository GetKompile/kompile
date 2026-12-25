/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
import { CommonModule } from '@angular/common';
import { HttpClient, HttpHeaders } from '@angular/common/http';
import { Component, OnDestroy, OnInit, Optional } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatChipsModule } from '@angular/material/chips';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatSelectModule } from '@angular/material/select';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { firstValueFrom } from 'rxjs';
import { ProductChatContextService } from '../product-chat/product-chat-context.service';

interface ChannelField {
  name: string;
  label: string;
  type: 'STRING' | 'INTEGER' | 'BOOLEAN' | 'STRING_LIST' | 'LONG_LIST';
  required: boolean;
  defaultValue: unknown;
  description: string;
  environmentHint?: string;
}

interface ChannelProvider {
  id: string;
  displayName: string;
  description: string;
  capabilities: string[];
  settings: ChannelField[];
  secrets: ChannelField[];
}

interface ChannelEngine {
  engine: string;
  displayName: string;
  description: string;
  available: boolean;
  status: string;
}

type ChannelType = 'RESPOND' | 'USER_SESSIONS';

interface ChannelConnection {
  id: string;
  name: string;
  providerId: string;
  engine: string;
  channelType?: ChannelType;
  agentId: string;
  model?: string | null;
  enabled: boolean;
  runtimeState: 'RUNNING' | 'STARTING' | 'ERROR' | 'DISABLED';
  settings: Record<string, unknown>;
  configuredSecrets: string[];
  lastError?: string | null;
}

interface ChatSessionOption {
  sessionId: string;
  live: boolean;
  title?: string | null;
  workingDirectory?: string | null;
  lastModifiedMillis: number;
}

@Component({
  selector: 'app-channels-page',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatButtonModule,
    MatCardModule,
    MatCheckboxModule,
    MatChipsModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatProgressSpinnerModule,
    MatSelectModule,
    MatSnackBarModule,
  ],
  template: `
    <div class="channels-page">
      <div class="channels-header">
        <div>
          <h2>Chat Channels</h2>
          <p class="subtitle" *ngIf="!productTitle">
            Connect Discord, WhatsApp, Slack, Telegram, or Email directly to your Kompile CLI Harness agent.
          </p>
          <p class="subtitle" *ngIf="productTitle">
            Let players reach {{ productTitle }} from Discord, WhatsApp, Slack, Telegram, or Email.
            Channels are served by this running host; new connections use the
            <code>{{ defaultAgentId }}</code> agent.
          </p>
        </div>
        <button mat-stroked-button (click)="refresh()" [disabled]="loading">
          <mat-icon>refresh</mat-icon> Refresh
        </button>
      </div>

      <mat-card class="engine-card" *ngIf="engines.length">
        <div class="engine-row" *ngFor="let eng of engines">
          <mat-icon [class.ready]="eng.available" [class.warn]="!eng.available">
            {{ eng.available ? 'check_circle' : 'error_outline' }}
          </mat-icon>
          <div class="engine-info">
            <strong>{{ eng.displayName }}</strong> ({{ eng.engine }}) —
            <span [class.ready]="eng.available" [class.warn]="!eng.available">{{ eng.status }}</span>
            <div class="hint">{{ eng.description }}</div>
          </div>
          <code class="cli-hint">kompile auth channel serve</code>
        </div>
      </mat-card>

      <div class="error-banner" *ngIf="errorMessage">{{ errorMessage }}</div>

      <div class="channels-grid">
        <mat-card class="connections-card">
          <h3>Configured Connections ({{ connections.length }})</h3>
          <div *ngIf="loading" class="spinner-wrap"><mat-spinner diameter="28"></mat-spinner></div>
          <p class="empty" *ngIf="!loading && !connections.length">
            No channels connected yet. Use the form on the right to add Discord, WhatsApp, Slack, Telegram, or Email.
          </p>

          <div class="conn-item" *ngFor="let conn of connections">
            <div class="conn-top">
              <div>
                <strong>{{ conn.name }}</strong>
                <span class="badge provider">{{ conn.providerId }}</span>
                <span class="badge type" *ngIf="conn.channelType === 'USER_SESSIONS'">User Sessions</span>
                <span class="badge" [ngClass]="'state-' + conn.runtimeState.toLowerCase()">
                  {{ conn.runtimeState }}
                </span>
              </div>
              <div class="conn-actions">
                <button mat-stroked-button (click)="startEdit(conn)" [disabled]="busyName === conn.name">Edit</button>
                <button mat-stroked-button *ngIf="conn.providerId === 'telegram'"
                        (click)="clearTelegramWebhook(conn)" [disabled]="busyName === conn.name">Clear Webhook</button>
                <button mat-stroked-button color="primary" *ngIf="!conn.enabled"
                        (click)="toggle(conn, true)" [disabled]="busyName === conn.name">Enable</button>
                <button mat-stroked-button *ngIf="conn.enabled"
                        (click)="toggle(conn, false)" [disabled]="busyName === conn.name">Disable</button>
                <button mat-stroked-button color="warn"
                        (click)="disconnect(conn)" [disabled]="busyName === conn.name">Remove</button>
              </div>
            </div>
            <div class="conn-meta">
              Type: <code>{{ conn.channelType || 'RESPOND' }}</code> · Engine: <code>{{ conn.engine }}</code> · Agent: <code>{{ conn.agentId }}</code>
              <span *ngIf="conn.model"> · Model: <code>{{ conn.model }}</code></span>
              <span *ngIf="conn.settings?.['imapFolder']"> · Folder: <code>{{ conn.settings['imapFolder'] }}</code></span>
              <span *ngIf="conn.settings?.['sessionId']"> · Chat: <code>{{ conn.settings['sessionId'] }}</code></span>
              <span *ngIf="conn.channelType === 'USER_SESSIONS' && asStringList(conn.settings['sessionUserNames']).length">
                · Users: <code>{{ asStringList(conn.settings['sessionUserNames']).join(', ') }}</code>
              </span>
              <span *ngIf="conn.settings?.['workingDirectory']"> · Workspace: <code>{{ conn.settings['workingDirectory'] }}</code></span>
            </div>
            <div class="conn-error" *ngIf="conn.lastError">{{ conn.lastError }}</div>

            <div class="test-row" *ngIf="conn.enabled && conn.runtimeState === 'RUNNING'">
              <input class="test-input" [(ngModel)]="testTargets[conn.name]"
                     placeholder="Target channel/chat/phone/email" />
              <input class="test-input" [(ngModel)]="testMessages[conn.name]"
                     placeholder="Test message" />
              <button mat-flat-button color="primary" (click)="sendTest(conn)"
                      [disabled]="busyName === conn.name">Send Test</button>
            </div>
          </div>
        </mat-card>

        <mat-card class="form-card">
          <div class="form-header">
            <h3>{{ editingName ? 'Edit Channel: ' + editingName : 'Connect a Channel' }}</h3>
            <button mat-stroked-button *ngIf="editingName" (click)="cancelEdit()">New Connection</button>
          </div>
          <p class="multi-hint" *ngIf="!editingName">
            You can add multiple named connections per provider (for example <code>email-work</code>,
            <code>email-ops</code>, <code>slack-eng</code>, <code>slack-alerts</code>).
          </p>
          <div class="form-row">
            <mat-form-field appearance="outline" class="full">
              <mat-label>Provider</mat-label>
              <mat-select [(ngModel)]="selectedProviderId" [disabled]="!!editingName" (selectionChange)="onProviderChange()">
                <mat-option *ngFor="let p of providers" [value]="p.id">
                  {{ p.displayName }}{{ providerCount(p.id) ? ' (' + providerCount(p.id) + ' configured)' : '' }} — {{ p.description }}
                </mat-option>
              </mat-select>
            </mat-form-field>
          </div>

          <ng-container *ngIf="selectedProvider as provider">
            <div class="setup-tip">{{ providerSetupHint(provider.id) }}</div>
            <div class="webhook-hint" *ngIf="provider.id === 'whatsapp'">
              Meta Webhook URL: <code>{{ whatsappWebhookUrl }}</code>
            </div>

            <div class="two-col">
              <mat-form-field appearance="outline">
                <mat-label>Connection Name</mat-label>
                <input matInput [(ngModel)]="formName" [disabled]="!!editingName" [placeholder]="suggestUniqueName(provider.id)" />
              </mat-form-field>
              <mat-form-field appearance="outline">
                <mat-label>Harness Agent</mat-label>
                <input matInput [(ngModel)]="formAgentId" [placeholder]="defaultAgentId" />
              </mat-form-field>
            </div>

            <div class="conflict-tip" *ngIf="!editingName && conflictingConnection as existing">
              <span>Connection <code>{{ existing.name }}</code> already exists.</span>
              <button mat-stroked-button color="primary" (click)="startEdit(existing)">
                Edit '{{ existing.name }}' instead
              </button>
            </div>

            <mat-form-field appearance="outline" class="full">
              <mat-label>Channel Type</mat-label>
              <mat-select [(ngModel)]="formChannelType">
                <mat-option value="RESPOND">Default — Respond directly in channel conversations</mat-option>
                <mat-option value="USER_SESSIONS">User Sessions — Auto-create/reuse a separate harness session per named user</mat-option>
              </mat-select>
              <mat-hint>
                {{ formChannelType === 'USER_SESSIONS'
                  ? 'Each named sender ("from") gets their own Kompile harness session created or reused automatically.'
                  : 'Messages respond directly in the channel or into an optional attached chat session.' }}
              </mat-hint>
            </mat-form-field>

            <mat-form-field appearance="outline" class="full">
              <mat-label>Model Override (optional)</mat-label>
              <input matInput [(ngModel)]="formModel" placeholder="Leave empty for harness default model" />
            </mat-form-field>

            <h4>Credentials {{ editingName ? '(leave blank to keep existing)' : '(encrypted locally — shared automatically with Integrations)' }}</h4>
            <div *ngFor="let secret of provider.secrets">
              <mat-form-field appearance="outline" class="full">
                <mat-label>{{ secret.label }}{{ !editingName && secret.required && !sharedSecretSource(secret.name) ? ' *' : '' }}</mat-label>
                <input matInput type="password" [(ngModel)]="formSecrets[secret.name]"
                       [placeholder]="editingName ? 'Unchanged (enter new value to rotate)' : (sharedSecretSource(secret.name) ? 'Leave blank to reuse credential from Kompile Integrations' : 'Paste ' + secret.label.toLowerCase())" />
                <mat-hint *ngIf="sharedSecretSource(secret.name) as src">
                  Reusing credential from Kompile Integrations ({{ src }}). Leave blank to share it, or paste a token to override.
                </mat-hint>
                <mat-hint *ngIf="!sharedSecretSource(secret.name)">Stored encrypted on disk (AES-256-GCM). No environment variables needed.</mat-hint>
              </mat-form-field>
            </div>

            <h4>Settings</h4>
            <div *ngFor="let field of visibleSettings(provider)" class="setting-field">
              <ng-container *ngIf="field.type === 'BOOLEAN'; else nonBoolSetting">
                <mat-checkbox [(ngModel)]="formSettings[field.name]">
                  {{ field.label }}
                  <span class="field-desc">— {{ field.description }}</span>
                </mat-checkbox>
              </ng-container>
              <ng-template #nonBoolSetting>
                <ng-container *ngIf="field.name === 'sessionId'; else textSetting">
                  <mat-form-field appearance="outline" class="full">
                    <mat-label>{{ field.label }}</mat-label>
                    <mat-select [(ngModel)]="formSettings[field.name]">
                      <mat-option value="">Dedicated channel session (auto)</mat-option>
                      <mat-option *ngFor="let sess of chatSessions" [value]="sess.sessionId">
                        {{ sess.live ? '[LIVE] ' : '[Saved] ' }}{{ sess.title || sess.sessionId }} ({{ sess.sessionId.slice(0, 8) }})
                      </mat-option>
                    </mat-select>
                    <mat-hint>Pick an open live terminal chat or saved web chat, or leave on auto. You can also switch anytime via !sessions / !attach.</mat-hint>
                  </mat-form-field>
                </ng-container>
              </ng-template>
              <ng-template #textSetting>
                <mat-form-field appearance="outline" class="full">
                  <mat-label>{{ field.label }}{{ field.required ? ' *' : '' }}</mat-label>
                  <input matInput [(ngModel)]="formSettings[field.name]"
                         [placeholder]="field.type.endsWith('_LIST') ? 'Comma-separated values' : ''" />
                  <mat-hint>{{ field.description }}</mat-hint>
                </mat-form-field>
              </ng-template>
            </div>

            <div class="form-footer">
              <mat-checkbox [(ngModel)]="formEnable">Enable and connect immediately</mat-checkbox>
              <button mat-flat-button color="primary" (click)="saveConnection()" [disabled]="saving || (!editingName && !!conflictingConnection)">
                {{ saving ? 'Saving…' : (editingName ? 'Update Connection' : 'Save & Connect') }}
              </button>
            </div>
          </ng-container>
        </mat-card>
      </div>
    </div>
  `,
  styles: [`
    .channels-page { padding: 20px 24px; max-width: 1280px; margin: 0 auto; }
    .channels-header { display: flex; justify-content: space-between; align-items: flex-start; margin-bottom: 16px; }
    .channels-header h2 { margin: 0 0 4px; }
    .subtitle { margin: 0; opacity: 0.75; }
    .engine-card { padding: 12px 16px; margin-bottom: 16px; }
    .engine-row { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
    .engine-info { flex: 1; }
    .hint { font-size: 12px; opacity: 0.7; }
    .form-header { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
    .form-header h3 { margin: 0; }
    .multi-hint { font-size: 12px; opacity: 0.75; margin: 6px 0 12px; }
    .setup-tip { font-size: 12px; padding: 8px 10px; border-radius: 6px; background: rgba(63,81,181,0.08); margin-bottom: 10px; }
    .conflict-tip { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 8px 10px; border-radius: 6px; background: rgba(255,152,0,0.14); margin-bottom: 12px; font-size: 12px; }
    .cli-hint { font-size: 12px; padding: 4px 8px; border-radius: 4px; background: rgba(128,128,128,0.14); }
    .ready { color: #2e7d32; }
    .warn { color: #c62828; }
    .error-banner { padding: 10px 14px; border-radius: 6px; background: rgba(198,40,40,0.12); color: #c62828; margin-bottom: 16px; }
    .channels-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 16px; align-items: start; }
    @media (max-width: 960px) { .channels-grid { grid-template-columns: 1fr; } }
    .connections-card, .form-card { padding: 16px; }
    .conn-item { border: 1px solid rgba(128,128,128,0.22); border-radius: 8px; padding: 12px; margin-bottom: 10px; }
    .conn-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; }
    .conn-actions { display: flex; gap: 6px; }
    .conn-meta { font-size: 12px; opacity: 0.8; margin-top: 6px; }
    .conn-error { font-size: 12px; color: #c62828; margin-top: 6px; word-break: break-word; }
    .badge { font-size: 11px; padding: 2px 7px; border-radius: 10px; margin-left: 6px; text-transform: uppercase; font-weight: 600; }
    .badge.provider { background: rgba(128,128,128,0.18); }
    .state-running { background: rgba(46,125,50,0.18); color: #2e7d32; }
    .state-starting { background: rgba(237,108,2,0.18); color: #e65100; }
    .state-error { background: rgba(198,40,40,0.18); color: #c62828; }
    .state-disabled { background: rgba(128,128,128,0.18); opacity: 0.7; }
    .test-row { display: flex; gap: 6px; margin-top: 10px; flex-wrap: wrap; }
    .test-input { flex: 1; min-width: 140px; padding: 6px 8px; border-radius: 4px; border: 1px solid rgba(128,128,128,0.35); background: transparent; color: inherit; }
    .full { width: 100%; }
    .two-col { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; }
    .setting-field { margin-bottom: 8px; }
    .field-desc { font-size: 12px; opacity: 0.7; }
    .webhook-hint { font-size: 12px; padding: 8px 10px; border-radius: 6px; background: rgba(25,118,210,0.1); margin-bottom: 12px; }
    .form-footer { display: flex; justify-content: space-between; align-items: center; margin-top: 12px; gap: 8px; flex-wrap: wrap; }
    .spinner-wrap { display: flex; justify-content: center; padding: 24px; }
    .empty { opacity: 0.7; }
    @media (max-width: 768px) {
      .channels-page { padding: 12px 10px; }
      .channels-header { flex-direction: column; align-items: stretch; gap: 10px; }
      .two-col { grid-template-columns: 1fr; }
      .form-card mat-form-field { width: 100%; min-width: 0; }
      .test-row { flex-direction: column; align-items: stretch; }
      .test-input { width: 100%; min-width: 0; box-sizing: border-box; min-height: 40px; font-size: 16px; }
      .channels-page input, .channels-page select, .channels-page textarea { font-size: 16px; }
    }
  `]
})
export class ChannelsPageComponent implements OnInit, OnDestroy {
  private readonly headers = new HttpHeaders({ 'X-Kompile-Channel-Request': '1' });
  private startingPollTimer: ReturnType<typeof setTimeout> | null = null;
  private destroyed = false;

  providers: ChannelProvider[] = [];
  engines: ChannelEngine[] = [];
  connections: ChannelConnection[] = [];
  chatSessions: ChatSessionOption[] = [];
  loading = false;
  saving = false;
  busyName: string | null = null;
  errorMessage = '';

  selectedProviderId = 'discord';
  editingName: string | null = null;
  formName = 'discord';
  /** Harness default, or the installed product policy's channel agent in product mode. */
  defaultAgentId = 'coder';
  formAgentId = 'coder';
  formChannelType: ChannelType = 'RESPOND';
  formModel = '';
  productTitle: string | null = null;
  formEnable = true;
  formSettings: Record<string, any> = {};
  formSecrets: Record<string, string> = {};
  providerAuthSources: Record<string, string> = {};
  testTargets: Record<string, string> = {};
  testMessages: Record<string, string> = {};

  constructor(private readonly http: HttpClient, private readonly snackBar: MatSnackBar,
              @Optional() private readonly product?: ProductChatContextService) {}

  get selectedProvider(): ChannelProvider | undefined {
    return this.providers.find(p => p.id === this.selectedProviderId);
  }

  get whatsappWebhookUrl(): string {
    return `${window.location.origin}/api/kclaw/channels/webhook/whatsapp`;
  }

  providerCount(providerId: string): number {
    return this.connections.filter(c => c.providerId === providerId).length;
  }

  suggestUniqueName(providerId: string): string {
    const existing = new Set(this.connections.map(c => c.name.toLowerCase()));
    if (!existing.has(providerId.toLowerCase())) {
      return providerId;
    }
    let idx = 2;
    while (existing.has(`${providerId}-${idx}`.toLowerCase())) {
      idx++;
    }
    return `${providerId}-${idx}`;
  }

  async ngOnInit(): Promise<void> {
    try {
      const descriptor = await this.product?.load();
      if (descriptor?.channels) {
        this.productTitle = descriptor.title;
        if (descriptor.channels.defaultAgent) {
          this.defaultAgentId = descriptor.channels.defaultAgent;
          this.formAgentId = this.defaultAgentId;
        }
      }
    } catch {
      // Not a product host (or descriptor unavailable): keep the harness defaults.
    }
    await this.refresh();
  }

  ngOnDestroy(): void {
    this.destroyed = true;
    this.clearStartingPoll();
  }

  private clearStartingPoll(): void {
    if (this.startingPollTimer !== null) {
      clearTimeout(this.startingPollTimer);
      this.startingPollTimer = null;
    }
  }

  private scheduleStartingPollIfNeeded(): void {
    if (this.destroyed) {
      return;
    }
    const hasStarting = this.connections.some(c => c.runtimeState === 'STARTING');
    if (!hasStarting) {
      this.clearStartingPoll();
      return;
    }
    if (this.startingPollTimer !== null) {
      return;
    }
    this.startingPollTimer = setTimeout(() => {
      this.startingPollTimer = null;
      void this.pollConnectionStates();
    }, 1500);
  }

  private async pollConnectionStates(): Promise<void> {
    if (this.destroyed) {
      return;
    }
    try {
      const connections = await firstValueFrom(
        this.http.get<ChannelConnection[]>('/api/channel-integrations/connections', { headers: this.headers })
      );
      if (this.destroyed) {
        return;
      }
      this.connections = connections || [];
    } catch {
      // Best-effort background status poll; keep current state and retry if still starting.
    } finally {
      this.scheduleStartingPollIfNeeded();
    }
  }

  get conflictingConnection(): ChannelConnection | undefined {
    const candidate = (this.formName || '').trim().toLowerCase();
    if (!candidate) return undefined;
    return this.connections.find(c => c.name.toLowerCase() === candidate);
  }

  providerSetupHint(providerId: string): string {
    switch (providerId) {
      case 'discord':
        return 'Discord Developer Portal: enable "Message Content Intent" under Bot, paste Bot Token below, and invite the bot to your server (no public URL needed).';
      case 'slack':
        return 'Slack App settings: enable Socket Mode (create an xapp- App Token with connections:write) + Bot Token (xoxb-) with chat:write, im:history, app_mentions:read (no public URL needed).';
      case 'telegram':
        return 'Create a bot via @BotFather, paste the Bot Token below, and set Allowed Chat IDs or enable Allow All Inbound (no public URL needed).';
      case 'whatsapp':
        return 'Meta Business App: paste a permanent System User Access Token, Phone Number ID, App Secret, and Verify Token, then point your public HTTPS webhook to the URL below.';
      case 'email':
        return 'Gmail / Workspace: use a 16-char App Password, full email address for Username & From address, and Trusted Authentication-Results server = mx.google.com.';
      default:
        return '';
    }
  }

  async refresh(): Promise<void> {
    this.loading = true;
    this.errorMessage = '';
    try {
      const [providers, engines, connections, sessions] = await Promise.all([
        firstValueFrom(this.http.get<ChannelProvider[]>('/api/channel-integrations/providers', { headers: this.headers })),
        firstValueFrom(this.http.get<ChannelEngine[]>('/api/channel-integrations/engines', { headers: this.headers })),
        firstValueFrom(this.http.get<ChannelConnection[]>('/api/channel-integrations/connections', { headers: this.headers })),
        firstValueFrom(this.http.get<ChatSessionOption[]>('/api/channel-integrations/sessions', { headers: this.headers })).catch(() => []),
      ]);
      this.providers = providers || [];
      this.engines = engines || [];
      this.connections = connections || [];
      this.chatSessions = sessions || [];
      if (this.providers.length && !this.selectedProvider) {
        this.selectedProviderId = this.providers[0].id;
      }
      if (!this.editingName && this.selectedProvider) {
        if (!Object.keys(this.formSettings).length) {
          this.onProviderChange();
        } else if (this.conflictingConnection) {
          this.formName = this.suggestUniqueName(this.selectedProvider.id);
        }
      }
    } catch (err: any) {
      this.errorMessage = err?.error?.message || err?.message || 'Could not load channel integrations.';
    } finally {
      this.loading = false;
      this.scheduleStartingPollIfNeeded();
    }
  }

  sharedSecretSource(secretName: string): string | null {
    const src = this.providerAuthSources[secretName];
    if (src && src.startsWith('integration:')) {
      return src.slice('integration:'.length);
    }
    return null;
  }

  private async loadProviderAuth(providerId: string): Promise<void> {
    try {
      const view = await firstValueFrom(
        this.http.get<{ credentialSources?: Record<string, string> }>(
          `/api/channel-integrations/providers/${encodeURIComponent(providerId)}/auth`,
          { headers: this.headers }
        )
      );
      if (this.selectedProviderId === providerId) {
        this.providerAuthSources = view?.credentialSources || {};
      }
    } catch {
      if (this.selectedProviderId === providerId) {
        this.providerAuthSources = {};
      }
    }
  }

  visibleSettings(provider: ChannelProvider): ChannelField[] {
    return provider.settings.filter(field => {
      if (field.name === 'sessionUserNames') {
        return this.formChannelType === 'USER_SESSIONS';
      }
      if (field.name === 'sessionId') {
        return this.formChannelType !== 'USER_SESSIONS';
      }
      return true;
    });
  }

  asStringList(value: unknown): string[] {
    return Array.isArray(value) ? value.map(v => String(v)).filter(Boolean) : [];
  }

  onProviderChange(): void {
    const provider = this.selectedProvider;
    if (!provider) return;
    this.editingName = null;
    this.providerAuthSources = {};
    void this.loadProviderAuth(provider.id);
    this.formName = this.suggestUniqueName(provider.id);
    this.formAgentId = this.defaultAgentId;
    this.formChannelType = 'RESPOND';
    this.formModel = '';
    this.formEnable = true;
    this.formSettings = {};
    this.formSecrets = {};
    for (const field of provider.settings) {
      if (field.type === 'BOOLEAN') {
        this.formSettings[field.name] = Boolean(field.defaultValue);
      } else if (field.type === 'STRING_LIST' || field.type === 'LONG_LIST') {
        this.formSettings[field.name] = '';
      } else {
        this.formSettings[field.name] = field.defaultValue != null ? String(field.defaultValue) : '';
      }
    }
  }

  startEdit(conn: ChannelConnection): void {
    this.editingName = conn.name;
    this.selectedProviderId = conn.providerId;
    this.providerAuthSources = {};
    void this.loadProviderAuth(conn.providerId);
    this.formName = conn.name;
    this.formAgentId = conn.agentId || this.defaultAgentId;
    this.formChannelType = conn.channelType || 'RESPOND';
    this.formModel = conn.model || '';
    this.formEnable = conn.enabled;
    this.formSecrets = {};
    this.formSettings = {};
    const provider = this.selectedProvider;
    if (provider) {
      for (const field of provider.settings) {
        const val = conn.settings?.[field.name];
        if (field.type === 'BOOLEAN') {
          this.formSettings[field.name] = val != null ? Boolean(val) : Boolean(field.defaultValue);
        } else if (field.type === 'STRING_LIST' || field.type === 'LONG_LIST') {
          this.formSettings[field.name] = Array.isArray(val) ? val.join(', ') : '';
        } else {
          this.formSettings[field.name] = val != null ? String(val) : (field.defaultValue != null ? String(field.defaultValue) : '');
        }
      }
    }
  }

  cancelEdit(): void {
    this.editingName = null;
    this.onProviderChange();
  }

  async saveConnection(): Promise<void> {
    const provider = this.selectedProvider;
    if (!provider) return;
    this.saving = true;
    this.errorMessage = '';
    try {
      const settings: Record<string, unknown> = {};
      for (const field of provider.settings) {
        const raw = this.formSettings[field.name];
        if (field.type === 'BOOLEAN') {
          settings[field.name] = Boolean(raw);
        } else if (field.type === 'STRING_LIST' || field.type === 'LONG_LIST') {
          const items = String(raw || '').split(',').map(s => s.trim()).filter(Boolean);
          settings[field.name] = field.type === 'LONG_LIST' ? items.map(Number) : items;
        } else if (field.type === 'INTEGER') {
          if (raw !== '' && raw != null) settings[field.name] = Number(raw);
        } else if (raw != null && String(raw).trim() !== '') {
          settings[field.name] = String(raw).trim();
        }
      }
      const secrets: Record<string, string> = {};
      for (const secret of provider.secrets) {
        const val = (this.formSecrets[secret.name] || '').trim();
        if (val) secrets[secret.name] = val;
      }
      if (this.editingName) {
        const targetName = this.editingName;
        const updatePayload = {
          engine: 'KOMPILE_CLI',
          channelType: this.formChannelType,
          agentId: (this.formAgentId || this.defaultAgentId).trim(),
          model: this.formModel.trim() || null,
          settings,
          secrets: Object.keys(secrets).length ? secrets : null,
          enabled: this.formEnable,
        };
        await firstValueFrom(this.http.put(
          `/api/channel-integrations/connections/${encodeURIComponent(targetName)}`,
          updatePayload,
          { headers: this.headers }
        ));
        this.snackBar.open(`Updated channel '${targetName}'`, 'OK', { duration: 3000 });
        this.editingName = null;
      } else {
        const payload = {
          name: (this.formName || this.suggestUniqueName(provider.id)).trim(),
          providerId: provider.id,
          engine: 'KOMPILE_CLI',
          channelType: this.formChannelType,
          agentId: (this.formAgentId || this.defaultAgentId).trim(),
          model: this.formModel.trim() || null,
          settings,
          secrets,
          enabled: this.formEnable,
        };
        await firstValueFrom(this.http.post('/api/channel-integrations/connections', payload, { headers: this.headers }));
        this.snackBar.open(`Saved channel '${payload.name}'`, 'OK', { duration: 3000 });
      }
      this.formSecrets = {};
      await this.refresh();
      this.onProviderChange();
    } catch (err: any) {
      this.errorMessage = err?.error?.message || err?.message || 'Failed to save channel connection.';
    } finally {
      this.saving = false;
    }
  }

  async toggle(conn: ChannelConnection, enable: boolean): Promise<void> {
    this.busyName = conn.name;
    try {
      await firstValueFrom(this.http.post(
        `/api/channel-integrations/connections/${encodeURIComponent(conn.name)}/${enable ? 'enable' : 'disable'}`,
        {},
        { headers: this.headers }
      ));
      await this.refresh();
    } catch (err: any) {
      this.errorMessage = err?.error?.message || err?.message || 'Failed to update channel state.';
    } finally {
      this.busyName = null;
    }
  }

  async disconnect(conn: ChannelConnection): Promise<void> {
    this.busyName = conn.name;
    try {
      await firstValueFrom(this.http.delete(
        `/api/channel-integrations/connections/${encodeURIComponent(conn.name)}`,
        { headers: this.headers }
      ));
      this.snackBar.open(`Removed '${conn.name}'`, 'OK', { duration: 3000 });
      await this.refresh();
    } catch (err: any) {
      this.errorMessage = err?.error?.message || err?.message || 'Failed to remove channel.';
    } finally {
      this.busyName = null;
    }
  }

  async clearTelegramWebhook(conn: ChannelConnection): Promise<void> {
    this.busyName = conn.name;
    try {
      await firstValueFrom(this.http.delete(
        `/api/channel-integrations/connections/${encodeURIComponent(conn.name)}/telegram/webhook?dropPendingUpdates=false`,
        { headers: this.headers }
      ));
      this.snackBar.open(`Cleared Telegram webhook for '${conn.name}'`, 'OK', { duration: 3000 });
      await this.refresh();
    } catch (err: any) {
      this.errorMessage = err?.error?.message || err?.message || 'Failed to clear Telegram webhook.';
    } finally {
      this.busyName = null;
    }
  }

  async sendTest(conn: ChannelConnection): Promise<void> {
    const target = (this.testTargets[conn.name] || '').trim();
    if (!target) {
      this.snackBar.open('Enter a target channel/chat/phone/email first.', 'OK', { duration: 3000 });
      return;
    }
    this.busyName = conn.name;
    try {
      const res = await firstValueFrom(this.http.post<{ accepted: boolean; message: string }>(
        `/api/channel-integrations/connections/${encodeURIComponent(conn.name)}/test`,
        { target, message: (this.testMessages[conn.name] || '').trim() || 'Hello from Kompile Harness!' },
        { headers: this.headers }
      ));
      this.snackBar.open(res?.message || 'Test message sent', 'OK', { duration: 3500 });
    } catch (err: any) {
      this.errorMessage = err?.error?.message || err?.message || 'Test delivery failed.';
    } finally {
      this.busyName = null;
    }
  }
}

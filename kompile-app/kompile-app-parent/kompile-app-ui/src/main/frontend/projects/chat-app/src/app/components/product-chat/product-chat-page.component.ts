import { Component, ElementRef, OnDestroy, OnInit, Optional, ViewChild } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { MatDialog } from '@angular/material/dialog';
import { DomSanitizer, SafeResourceUrl } from '@angular/platform-browser';
import { firstValueFrom } from 'rxjs';
import { backendUrl } from '@shared/services/base.service';
import { LocalAgentChatService } from '@shared/services/local-agent-chat.service';
import { AgentService } from '@shared/services/agent.service';
import { FolderService } from '@shared/services/folder.service';
import { ConversationalRagService } from '@shared/services/conversational-rag.service';
import { ThemeService } from '@shared/services/theme.service';
import { ChatHostEvent } from '../unified-chat/chat-host-context';
import { CliAuthDialogComponent, CliAuthDialogResult } from '../cli-auth-dialog/cli-auth-dialog.component';
import { ProductChatContextService, ProductChatDescriptor } from './product-chat-context.service';
import { PRODUCT_INLINE_BOARD_REGISTRATIONS } from './product-inline-board-card.component';
import { PRODUCT_INLINE_INITIATIVE_REGISTRATIONS } from './product-inline-initiative-card.component';

interface PlayScope { [key: string]: string | number | undefined; }
interface ContentApproval { approvalId: string; summary: string; }
const ELTHORIA_PROTOCOL = 'elthoria.play-panels.v1';
const DEFAULT_PROTOCOL = 'kompile.product-panels.v1';
const ENDPOINT = `${backendUrl}/agents/chat/product`;

/** Composition only: no independent agent loop or domain-state authority. */
@Component({
  selector: 'app-product-chat-page', standalone: false,
  providers: [LocalAgentChatService, AgentService, FolderService, ConversationalRagService],
  template: `
    <main class="play-shell" *ngIf="profile as product">
      <header class="play-header">
        <div class="header-row">
          <div class="brand-group">
            <span class="brand-mark" aria-hidden="true">
              <mat-icon>auto_awesome</mat-icon>
            </span>
            <div class="brand-titles">
              <h1>
                {{ product.title }}
                <small class="subtitle-pill">{{ subtitle }}</small>
              </h1>
            </div>
            <span class="session-pill" [class.active]="sessionOpen">
              <span class="status-dot"></span>
              {{ sessionOpen ? 'Session attached' : 'Detached' }}
            </span>
          </div>

          <div class="header-actions">
            <button mat-stroked-button type="button" (click)="openProviderAuth()" [disabled]="busy">
              <mat-icon>vpn_key</mat-icon>
              <span>AI Providers &amp; Sign-In</span>
            </button>
            <button mat-flat-button color="primary" type="button" (click)="openSession()" [disabled]="busy || sessionOpen">
              <mat-icon>play_arrow</mat-icon>
              <span>Open / reattach {{ sessionLabel }}</span>
            </button>
            <button mat-stroked-button type="button" (click)="closeSession()" [disabled]="busy || !sessionOpen">
              <mat-icon>stop_circle</mat-icon>
              <span>Close {{ sessionLabel }}</span>
            </button>
            <button mat-stroked-button type="button" (click)="refreshPanels()" [disabled]="busy || !sessionOpen">
              <mat-icon>refresh</mat-icon>
              <span>Refresh confirmed state</span>
            </button>
            <a *ngIf="product.channels" mat-stroked-button class="channels-link" href="#/channels" target="_blank" rel="noopener"
              title="Connect Discord, Slack, Telegram, WhatsApp or Email through the harness channels">
              <mat-icon>forum</mat-icon>
              <span>Chat Channels</span>
            </a>
            <button mat-icon-button type="button" class="theme-toggle-btn" (click)="toggleTheme()"
              [attr.aria-label]="isDarkTheme ? 'Switch to light theme' : 'Switch to dark theme'"
              [title]="isDarkTheme ? 'Switch to light theme' : 'Switch to dark theme'">
              <mat-icon>{{ isDarkTheme ? 'light_mode' : 'dark_mode' }}</mat-icon>
            </button>
          </div>
        </div>

        <div class="status-strip" *ngIf="status || error">
          <p class="status-line" role="status" *ngIf="status">{{ status }}</p>
          <p class="error-banner" role="alert" *ngIf="error">{{ error }}</p>
        </div>
      </header>

      <section class="play-layout">
        <section class="chat-pane">
          <section *ngIf="sessionOpen" class="approvals-card" [class.has-pending]="approvals.length > 0"
            [attr.aria-label]="approvalsLabel">
            <div class="approvals-header">
              <h2>
                <mat-icon class="inline-icon">verified_user</mat-icon>
                <span>{{ approvalsLabel }}</span>
                <span class="count-badge" *ngIf="approvals.length">{{ approvals.length }}</span>
              </h2>
              <button mat-stroked-button type="button" class="compact-btn" (click)="refreshApprovals()" [disabled]="busy || approvalBusy">
                <mat-icon>sync</mat-icon>
                <span>Refresh pending approvals</span>
              </button>
            </div>
            <p class="approval-status" role="status" *ngIf="approvalStatus">{{ approvalStatus }}</p>
            <p class="muted-hint" *ngIf="!approvals.length">No pending content approvals shown.</p>
            <div class="approval-item" *ngFor="let approval of approvals">
              <p class="approval-summary">{{ approval.summary }}</p>
              <div class="approval-actions">
                <button mat-flat-button color="primary" type="button" class="compact-btn" (click)="resolveApproval(approval.approvalId, true)" [disabled]="busy || approvalBusy">Approve</button>
                <button mat-stroked-button color="warn" type="button" class="compact-btn" (click)="resolveApproval(approval.approvalId, false)" [disabled]="busy || approvalBusy">Deny</button>
              </div>
            </div>
          </section>

          <ng-template #inlineToolCard let-presentation>
            <app-product-inline-board-card *ngIf="presentation.kind === 'elthoria.tactical-board'"
              [presentation]="presentation" [sessionId]="product.chat.id"
              [runIdle]="inlineRunIdle" [refreshEpoch]="inlineRefreshEpoch"></app-product-inline-board-card>
            <app-product-inline-initiative-card *ngIf="presentation.kind === 'elthoria.initiative-tracker'"
              [presentation]="presentation" [sessionId]="product.chat.id"
              [runIdle]="inlineRunIdle"></app-product-inline-initiative-card>
          </ng-template>

          <div class="chat-host-wrap" *ngIf="sessionOpen">
            <app-unified-chat [hostContext]="product" (hostEvent)="observeChat($event)"
              [toolPresentationTemplate]="inlineToolCard" [toolPresentationRegistrations]="inlineBoardRegistrations"></app-unified-chat>
          </div>

          <div *ngIf="!sessionOpen" class="signin-stage">
            <div class="signin-prompt">
              <div class="signin-icon">
                <mat-icon>auto_awesome</mat-icon>
              </div>
              <h2>Ready to enter {{ product.title }}</h2>
              <p>Sign in with a subscription (ChatGPT, Claude, Gemini, GitHub Copilot) or an API key (OpenRouter, Anthropic, OpenAI, Gemini, etc.) before opening your {{ sessionLabel }}. Opening a session does not request a model response.</p>
              <div class="signin-actions">
                <button mat-flat-button color="primary" type="button" (click)="openSession()" [disabled]="busy">
                  <mat-icon>play_arrow</mat-icon>
                  <span>Open / reattach {{ sessionLabel }}</span>
                </button>
                <button mat-stroked-button type="button" (click)="openProviderAuth()" [disabled]="busy">
                  <mat-icon>vpn_key</mat-icon>
                  <span>Sign in to an AI Provider</span>
                </button>
              </div>
            </div>
          </div>
        </section>

        <section class="world-pane">
          <fieldset *ngIf="customScopeFields.length" class="scope-card" [disabled]="!sessionOpen || busy">
            <legend>{{ product.title }} scope</legend>
            <div class="scope-row">
              <label class="scope-field" *ngFor="let field of customScopeFields">
                <span>{{ field.label }}</span>
                <input [type]="field.type" [(ngModel)]="customScope[field.key]">
              </label>
              <button mat-flat-button color="primary" type="button" class="scope-submit" (click)="attachPanels()" [disabled]="!sessionOpen || busy">
                <mat-icon>link</mat-icon>
                <span>Attach panels</span>
              </button>
            </div>
          </fieldset>

          <fieldset *ngIf="!customScopeFields.length && isElthoria" class="scope-card" [disabled]="!sessionOpen || busy">
            <legend>Explicit game selection — GM information, not player-safe</legend>
            <div class="scope-row">
              <label class="scope-field"><span>Campaign ID</span><input type="number" min="1" [(ngModel)]="campaignId"></label>
              <label class="scope-field"><span>Simulation ID</span><input type="number" min="1" [(ngModel)]="simulationId"></label>
              <label class="scope-field"><span>Saved grid ID</span><input type="number" min="1" [(ngModel)]="savedGridId"></label>
              <button mat-flat-button color="primary" type="button" class="scope-submit" (click)="attachPanels()" [disabled]="!sessionOpen || busy">
                <mat-icon>visibility</mat-icon>
                <span>Inspect selected play</span>
              </button>
            </div>
          </fieldset>

          <p class="world-notice" *ngIf="isElthoria">Confirmed state only. Board movement requires separate GM approval and is not rules-validated movement.</p>

          @if (panelsUrl) {
            <iframe #panels [src]="panelsUrl" [title]="panelTitle"
              sandbox="allow-scripts allow-same-origin" referrerpolicy="no-referrer"></iframe>
          }
          <p class="panel-status" role="status" *ngIf="panelStatus">{{ panelStatus }}</p>
        </section>
      </section>
    </main>
    <p class="fatal-error" role="alert" *ngIf="!profile && error">{{ error }}</p>
  `,
  styles: [`
    :host {
      display: block;
      height: 100vh;
      color: var(--text-primary);
      background-color: var(--bg-body);
      font-family: var(--font-family-base, 'Inter', 'Roboto', system-ui, sans-serif);
    }

    .play-shell {
      height: 100%;
      display: flex;
      flex-direction: column;
      min-height: 0;
    }

    /* Kompile AppShell-aligned sticky header */
    .play-header {
      background-color: var(--bg-header);
      border-bottom: 1px solid var(--border-color);
      box-shadow: var(--shadow-sm);
      padding: 10px 16px;
      display: flex;
      flex-direction: column;
      gap: 8px;
      z-index: 10;
    }

    .header-row {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 12px;
    }

    .brand-group {
      display: flex;
      align-items: center;
      gap: 10px;
      min-width: 0;
    }

    .brand-mark {
      display: inline-flex;
      align-items: center;
      justify-content: center;
      width: 34px;
      height: 34px;
      border-radius: var(--radius-md, 8px);
      background: linear-gradient(135deg, var(--color-primary), var(--color-secondary));
      color: var(--text-inverse, #fff);
      box-shadow: var(--shadow-sm);
      flex-shrink: 0;
    }

    .brand-mark mat-icon {
      font-size: 20px;
      width: 20px;
      height: 20px;
    }

    h1 {
      margin: 0;
      font-size: 1.1rem;
      font-weight: 600;
      color: var(--text-primary);
      display: flex;
      align-items: center;
      gap: 8px;
      letter-spacing: -0.01em;
    }

    .subtitle-pill {
      font-size: 0.72rem;
      font-weight: 500;
      padding: 2px 8px;
      border-radius: var(--radius-full, 9999px);
      background: var(--status-neutral-bg);
      border: 1px solid var(--border-color);
      color: var(--text-secondary);
    }

    .session-pill {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      font-size: 0.74rem;
      font-weight: 500;
      padding: 3px 10px;
      border-radius: var(--radius-full, 9999px);
      background: var(--status-neutral-bg);
      border: 1px solid var(--status-neutral-border);
      color: var(--status-neutral-text);
    }

    .session-pill .status-dot {
      width: 7px;
      height: 7px;
      border-radius: 50%;
      background: var(--status-neutral-icon);
    }

    .session-pill.active {
      background: var(--status-success-bg);
      border-color: var(--status-success-border);
      color: var(--status-success-text);
    }

    .session-pill.active .status-dot {
      background: var(--status-success-icon);
    }

    .header-actions {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px;
    }

    .header-actions button[mat-stroked-button],
    .header-actions button[mat-flat-button],
    .header-actions a[mat-stroked-button] {
      height: 36px;
      line-height: 36px;
      font-size: 0.82rem;
      border-radius: var(--radius-md, 8px);
    }

    .header-actions mat-icon {
      font-size: 18px;
      width: 18px;
      height: 18px;
    }

    .channels-link {
      text-decoration: none;
    }

    .status-strip {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 10px;
    }

    .status-line {
      margin: 0;
      font-size: 0.78rem;
      color: var(--text-secondary);
    }

    .error-banner,
    .fatal-error {
      margin: 0;
      padding: 6px 10px;
      border-radius: var(--radius-md, 8px);
      background: var(--status-error-bg);
      border: 1px solid var(--status-error-border);
      color: var(--status-error-text);
      font-size: 0.8rem;
      font-weight: 500;
    }

    /* Two-pane workspace */
    .play-layout {
      display: grid;
      grid-template-columns: minmax(360px, 1.08fr) minmax(380px, 0.92fr);
      flex: 1;
      min-height: 0;
      overflow: hidden;
    }

    .chat-pane {
      display: flex;
      flex-direction: column;
      min-height: 0;
      min-width: 0;
      background-color: var(--bg-body);
      overflow: hidden;
    }

    .chat-host-wrap {
      flex: 1;
      min-height: 0;
      display: flex;
      flex-direction: column;
      overflow: hidden;
    }

    .chat-host-wrap app-unified-chat {
      flex: 1;
      min-height: 0;
      display: block;
    }

    /* Approvals Bar */
    .approvals-card {
      margin: 10px 12px 0;
      padding: 10px 12px;
      border-radius: var(--radius-lg, 12px);
      background: var(--bg-surface);
      border: 1px solid var(--border-color);
      box-shadow: var(--shadow-sm);
      display: flex;
      flex-direction: column;
      gap: 6px;
      flex-shrink: 0;
    }

    .approvals-card.has-pending {
      background: var(--status-warning-bg);
      border-color: var(--status-warning-border);
    }

    .approvals-header {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
    }

    .approvals-header h2 {
      margin: 0;
      font-size: 0.84rem;
      font-weight: 600;
      color: var(--text-primary);
      display: inline-flex;
      align-items: center;
      gap: 6px;
    }

    .inline-icon {
      font-size: 16px;
      width: 16px;
      height: 16px;
      color: var(--color-primary);
    }

    .count-badge {
      padding: 1px 7px;
      border-radius: var(--radius-full, 9999px);
      background: var(--status-warning-accent);
      color: #fff;
      font-size: 0.72rem;
      font-weight: 600;
    }

    .compact-btn {
      height: 30px;
      line-height: 30px;
      font-size: 0.78rem;
    }

    .approval-status,
    .muted-hint {
      margin: 0;
      font-size: 0.78rem;
      color: var(--text-secondary);
    }

    .approval-item {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
      padding: 8px 10px;
      border-radius: var(--radius-md, 8px);
      background: var(--bg-surface);
      border: 1px solid var(--border-color);
    }

    .approval-summary {
      margin: 0;
      font-size: 0.8rem;
      font-family: var(--font-family-monospace, monospace);
      color: var(--text-primary);
      flex: 1 1 220px;
      overflow-wrap: anywhere;
    }

    .approval-actions {
      display: flex;
      gap: 6px;
    }

    /* Onboarding Sign-In Card */
    .signin-stage {
      flex: 1;
      display: flex;
      align-items: center;
      justify-content: center;
      padding: 24px;
      overflow: auto;
    }

    .signin-prompt {
      max-width: 480px;
      width: 100%;
      padding: 28px 24px;
      border-radius: var(--radius-xl, 16px);
      background: var(--bg-surface);
      border: 1px solid var(--border-color);
      box-shadow: var(--shadow-md);
      text-align: center;
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 12px;
    }

    .signin-icon {
      width: 48px;
      height: 48px;
      border-radius: var(--radius-lg, 12px);
      background: var(--status-info-bg);
      border: 1px solid var(--status-info-border);
      color: var(--color-primary);
      display: flex;
      align-items: center;
      justify-content: center;
    }

    .signin-prompt h2 {
      margin: 0;
      font-size: 1.15rem;
      font-weight: 600;
      color: var(--text-primary);
    }

    .signin-prompt p {
      margin: 0;
      font-size: 0.88rem;
      line-height: 1.55;
      color: var(--text-secondary);
    }

    .signin-actions {
      display: flex;
      flex-wrap: wrap;
      justify-content: center;
      gap: 10px;
      margin-top: 6px;
    }

    /* Right-hand World & Boards Pane */
    .world-pane {
      display: flex;
      flex-direction: column;
      gap: 10px;
      padding: 12px;
      min-height: 0;
      min-width: 0;
      background-color: var(--bg-body);
      border-left: 1px solid var(--border-color);
    }

    .scope-card {
      margin: 0;
      padding: 10px 12px;
      border: 1px solid var(--border-color);
      border-radius: var(--radius-lg, 12px);
      background: var(--bg-surface);
      box-shadow: var(--shadow-sm);
    }

    .scope-card legend {
      padding: 0 6px;
      font-size: 0.74rem;
      font-weight: 600;
      text-transform: uppercase;
      letter-spacing: 0.04em;
      color: var(--text-secondary);
    }

    .scope-row {
      display: flex;
      flex-wrap: wrap;
      align-items: flex-end;
      gap: 10px;
    }

    .scope-field {
      display: flex;
      flex-direction: column;
      gap: 4px;
      font-size: 0.75rem;
      font-weight: 500;
      color: var(--text-secondary);
    }

    .scope-field input {
      width: 7.5rem;
      height: 34px;
      padding: 0 10px;
      border-radius: var(--radius-md, 8px);
      border: 1px solid var(--border-color);
      background: var(--bg-surface-elevated);
      color: var(--text-primary);
      font-family: var(--font-family-monospace, monospace);
      font-size: 0.82rem;
      outline: none;
      transition: border-color var(--transition-fast);
    }

    .scope-field input:focus {
      border-color: var(--color-primary);
    }

    .scope-submit {
      height: 34px;
      line-height: 34px;
      font-size: 0.82rem;
      border-radius: var(--radius-md, 8px);
    }

    .world-notice {
      margin: 0;
      font-size: 0.76rem;
      color: var(--text-tertiary);
    }

    iframe {
      width: 100%;
      flex: 1;
      min-height: 340px;
      border: 1px solid var(--border-color);
      border-radius: var(--radius-lg, 12px);
      background-color: var(--bg-body);
      box-shadow: var(--shadow-sm);
    }

    .panel-status {
      margin: 0;
      font-size: 0.76rem;
      color: var(--text-secondary);
      font-family: var(--font-family-monospace, monospace);
    }

    @media (max-width: 960px) {
      :host {
        height: auto;
        min-height: 100vh;
      }

      .play-layout {
        display: flex;
        flex-direction: column;
        overflow: visible;
      }

      .chat-pane {
        min-height: 520px;
      }

      .world-pane {
        border-left: none;
        border-top: 1px solid var(--border-color);
      }
    }
  `]
})
export class ProductChatPageComponent implements OnInit, OnDestroy {
  @ViewChild('panels') panels?: ElementRef<HTMLIFrameElement>;
  profile: ProductChatDescriptor | null = null;
  panelsUrl: SafeResourceUrl | null = null;
  busy = false;
  inlineRunIdle = false;
  inlineRefreshEpoch = 0;
  readonly inlineBoardRegistrations = [
    ...PRODUCT_INLINE_BOARD_REGISTRATIONS, ...PRODUCT_INLINE_INITIATIVE_REGISTRATIONS];
  sessionOpen = false;
  panelLoaded = false;
  status = 'No play session attached.';
  panelStatus = '';
  error = '';
  approvals: ContentApproval[] = [];
  approvalStatus = '';
  approvalBusy = false;
  private approvalEpoch = 0;
  private approvalRead = 0;
  private approvalGeneration: string | null = null;
  campaignId: number | null = null;
  simulationId: number | null = null;
  savedGridId: number | null = null;
  customScope: Record<string, string | number | null> = {};
  private runtimeId: string | null = null;

  get isElthoria(): boolean { return this.profile?.productId === 'elthoria-play'; }
  get subtitle(): string { return this.profile?.ui?.subtitle ?? (this.isElthoria ? 'trusted-local GM play' : 'trusted-local workspace'); }
  get sessionLabel(): string { return this.profile?.ui?.sessionLabel ?? (this.isElthoria ? 'play session' : 'session'); }
  get approvalsLabel(): string { return this.profile?.ui?.approvalsLabel ?? (this.isElthoria ? 'GM content approvals' : 'Content approvals'); }
  get panelProtocol(): string { return this.profile?.ui?.panelProtocol ?? (this.isElthoria ? ELTHORIA_PROTOCOL : DEFAULT_PROTOCOL); }
  get panelTitle(): string { return this.profile?.ui?.panelTitle ?? (this.isElthoria ? 'Elthoria board and reasoning' : `${this.profile?.title ?? 'Product'} panels`); }
  get customScopeFields() { return this.profile?.ui?.scopeFields ?? []; }
  get isDarkTheme(): boolean { return this.theme?.isDark ?? true; }
  toggleTheme(): void { this.theme?.toggle(); }

  private generation = 0;
  private operation = 0;
  private destroyed = false;
  private selectedScope: PlayScope | null = null;
  private refreshPending = false;
  private readonly receive = (event: MessageEvent) => this.receivePanel(event);
  constructor(private readonly context: ProductChatContextService, private readonly http: HttpClient,
    private readonly sanitizer: DomSanitizer, @Optional() private readonly dialog?: MatDialog,
    @Optional() private readonly theme?: ThemeService) {}

  openProviderAuth(): void {
    if (this.destroyed || this.busy || !this.dialog) return;
    const ref = this.dialog.open<CliAuthDialogComponent, unknown, CliAuthDialogResult>(
      CliAuthDialogComponent,
      { width: '760px', maxWidth: '95vw' }
    );
    ref.afterClosed().subscribe(result => {
      if (!this.destroyed && result?.changed) {
        this.error = '';
        this.status = this.sessionOpen
          ? 'Provider accounts updated. Reopen your session if you switched to a different provider.'
          : 'Provider sign-in saved. Click Open / reattach ' + this.sessionLabel + ' to start.';
      }
    });
  }

  async ngOnInit(): Promise<void> {
    window.addEventListener('message', this.receive);
    try {
      const profile = await this.context.load();
      if (this.destroyed) return;
      if (!profile) throw new Error('No managed play profile');
      // The managed product descriptor (installed policy) owns the user-facing
      // product name; the shell fallback title is replaced as soon as it loads.
      document.title = profile.title;
      this.profile = profile;
      // Descriptor validation accepts only the fixed same-origin installed asset route.
      this.panelsUrl = this.sanitizer.bypassSecurityTrustResourceUrl(profile.panelsUrl);
      if (['READY', 'IDLE', 'BUSY', 'SETTLING'].includes(profile.status.toUpperCase())) await this.openSession();
      else if (['QUARANTINED', 'FAILED', 'CLOSING'].includes(profile.status.toUpperCase()))
        this.status = 'This runtime needs explicit closure before further play. Its outcome is not confirmed.';
    } catch { if (!this.destroyed) this.error = 'The managed play profile could not be loaded.'; }
  }
  async openSession(): Promise<void> {
    if (this.destroyed || this.busy || !this.profile) return;
    const operation = ++this.operation;
    this.busy = true; this.error = '';
    try {
      const opened = await firstValueFrom(this.http.post<Record<string, unknown>>(`${ENDPOINT}/session`, null));
      if (!this.current(operation)) return;
      ++this.approvalEpoch; this.approvals = []; this.approvalBusy = false;
      this.approvalGeneration = typeof opened?.['generation'] === 'string' ? opened['generation'] : null;
      // Mount reconnect/Stop controls even when a resumed turn temporarily blocks metadata reads.
      this.sessionOpen = true;
      this.status = 'Play session attached. Detaching this view does not close the game server.';
      try {
        const connection = await firstValueFrom(this.http.get<unknown>(`${ENDPOINT}/connection`));
        if (this.current(operation)) this.runtimeId = this.connectionId(connection);
      } catch {
        if (this.current(operation)) this.status = 'Chat attached; refresh confirmed board metadata after the active turn.';
      }
      if (this.current(operation)) await this.refreshApprovals();
    } catch { if (this.current(operation)) this.error = 'Unable to open the runtime. Check provider setup and harness permissions.'; }
    finally { if (this.current(operation)) this.busy = false; }
  }
  async closeSession(): Promise<void> {
    if (this.destroyed || this.busy || !this.profile) return;
    const operation = ++this.operation;
    this.busy = true; this.error = '';
    this.post('disconnect');
    this.sessionOpen = false; this.inlineRunIdle = false; this.runtimeId = null; this.selectedScope = null;
    ++this.approvalEpoch; this.approvals = []; this.approvalBusy = false; this.approvalStatus = ''; this.approvalGeneration = null;
    this.status = 'Closing play; resource exit has not been confirmed yet.';
    try {
      const response = await firstValueFrom(this.http.delete<unknown>(`${ENDPOINT}/session`));
      if (!this.current(operation)) return;
      if (!response || typeof response !== 'object'
        || (response as Record<string, unknown>)['status'] !== 'closed') throw new Error('Closure not confirmed');
      this.status = 'Play session closed. Confirmed game changes remain saved.';
    } catch { if (this.current(operation)) this.error = 'Closure was not confirmed; do not start another database owner.'; }
    finally { if (this.current(operation)) this.busy = false; }
  }
  attachPanels(): void {
    if (!this.sessionOpen || !this.runtimeId) return;
    if (this.customScopeFields.length) {
      const scope: Record<string, string | number> = {};
      for (const field of this.customScopeFields) {
        const val = this.customScope[field.key];
        if (val !== null && val !== undefined && String(val).trim() !== '') {
          scope[field.key] = field.type === 'number' ? Number(val) : String(val).trim();
        }
      }
      this.selectedScope = Object.freeze(scope);
      this.error = ''; this.post('attach');
      return;
    }
    if (!this.isElthoria) {
      this.selectedScope = Object.freeze({});
      this.error = ''; this.post('attach');
      return;
    }
    try {
      const positive = (value: number | null) => {
        if (value === null || !Number.isSafeInteger(value) || value < 1) throw new Error('Invalid selection');
        return value;
      };
      this.selectedScope = Object.freeze({ campaignId: positive(this.campaignId),
        ...(this.simulationId === null ? {} : { simulationId: positive(this.simulationId) }),
        ...(this.savedGridId === null ? {} : { savedGridId: positive(this.savedGridId) }) });
      this.error = ''; this.post('attach');
    } catch { this.error = 'Select positive safe-integer campaign, simulation and grid IDs.'; }
  }
  async refreshPanels(): Promise<void> {
    if (!this.sessionOpen || this.busy) return;
    const operation = ++this.operation;
    this.busy = true; this.error = '';
    try {
      const connection = await firstValueFrom(this.http.get<unknown>(`${ENDPOINT}/connection`));
      if (!this.current(operation)) return;
      const runtime = this.connectionId(connection);
      if (this.runtimeId !== null && runtime !== this.runtimeId) {
        this.post('disconnect'); this.selectedScope = null; this.runtimeId = runtime;
        ++this.approvalEpoch; this.approvals = []; this.approvalBusy = false;
        this.error = 'The runtime changed. Re-select play; no command was retried.';
        return;
      }
      const firstConnection = this.runtimeId === null;
      this.runtimeId = runtime;
      this.post(firstConnection ? 'attach' : 'refresh'); this.refreshPending = false;
    } catch { if (this.current(operation)) this.error = 'Refresh is unavailable or busy. Confirmed state was not replaced.'; }
    finally { if (this.current(operation)) this.busy = false; }
  }
  observeChat(event: ChatHostEvent): void {
    if (this.destroyed || !this.sessionOpen || !this.profile || event.productId !== this.profile.productId
      || event.sessionId !== this.profile.chat.id || event.agentName !== this.profile.agentName) return;
    if (event.type === 'readiness') {
      this.inlineRunIdle = event.status === 'idle';
      if (this.inlineRunIdle) ++this.inlineRefreshEpoch;
    }
    if (event.type === 'run') {
      this.inlineRunIdle = event.status === 'completed' || event.status === 'cancelled';
      if (this.inlineRunIdle) ++this.inlineRefreshEpoch;
    }
    // Transport loss does not prove that the model worker released domain reads.
    if (event.type === 'stream') this.inlineRunIdle = false;
    if (event.type === 'run' && ['completed', 'cancelled', 'failed'].includes(event.status)) void this.refreshApprovals();
    if (event.type === 'tool' && event.ok) this.refreshPending = true;
    if (event.type === 'run' && ['completed', 'cancelled'].includes(event.status)
      && (this.refreshPending || this.runtimeId === null)) void this.refreshPanels();
  }
  async refreshApprovals(): Promise<void> {
    if (this.destroyed || !this.sessionOpen || !this.profile || this.approvalBusy) return;
    const source = this.profile, epoch = this.approvalEpoch, generation = this.approvalGeneration;
    const read = ++this.approvalRead;
    try {
      const pending = await firstValueFrom(this.http.get<unknown>(`${ENDPOINT}/content-approvals`));
      if (!this.approvalCurrent(source, epoch, generation) || read !== this.approvalRead) return;
      if (!Array.isArray(pending) || pending.length > 128) throw new Error('Invalid approval metadata');
      const ids = new Set<string>();
      this.approvals = pending.map(value => {
        if (!value || typeof value !== 'object' || typeof value.approvalId !== 'string'
          || !/^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/.test(value.approvalId) || ids.has(value.approvalId)) throw new Error('Invalid approval id');
        ids.add(value.approvalId);
        // Only the manager's bounded summary fields are rendered. Never raw prompts/arguments or HTML.
        const display = value.display && typeof value.display === 'object' && !Array.isArray(value.display) ? value.display : value;
        const fields = ['tool', 'action', 'kind', 'provider', 'model', 'operation', 'source', 'pages', 'budget',
          'maxPages', 'maxResponseChars', 'timeoutMinutes', 'digest', 'requestDigest'];
        const summary = fields.flatMap(field => {
          const item: unknown = display[field];
          return (typeof item === 'string' && item.length <= 512) || (typeof item === 'number' && Number.isFinite(item))
            ? [`${field}: ${item}`] : [];
        }).join(' · ');
        return { approvalId: value.approvalId, summary: summary || 'Content operation awaiting GM approval' };
      });
      if (this.approvalStatus.startsWith('Pending approvals unavailable')) this.approvalStatus = '';
    } catch {
      if (this.approvalCurrent(source, epoch, generation) && read === this.approvalRead) {
        this.approvals = []; this.approvalStatus = 'Pending approvals unavailable. Refresh after the turn; nothing was approved.';
      }
    }
  }
  async resolveApproval(approvalId: string, allow: boolean): Promise<void> {
    if (this.destroyed || !this.sessionOpen || !this.profile || this.approvalBusy || this.busy
      || typeof allow !== 'boolean' || !this.approvals.some(value => value.approvalId === approvalId)) return;
    const source = this.profile, epoch = this.approvalEpoch, generation = this.approvalGeneration;
    ++this.approvalRead; this.approvalBusy = true;
    try {
      const result = await firstValueFrom(this.http.post<Record<string, unknown>>(
        `${ENDPOINT}/content-approvals/${encodeURIComponent(approvalId)}`, { allow }));
      if (!this.approvalCurrent(source, epoch, generation)) return;
      if (result?.['ok'] !== true || result['approvalId'] !== approvalId) throw new Error('Approval not confirmed');
      this.approvals = this.approvals.filter(value => value.approvalId !== approvalId);
      this.approvalStatus = allow ? `Approved; ask ${this.profile.title} to continue` : 'Denied; no content operation was started.';
    } catch {
      if (this.approvalCurrent(source, epoch, generation)) {
        this.approvals = []; this.approvalStatus = 'Approval was not confirmed. Refresh pending approvals; no operation was started here.';
      }
    } finally { if (this.approvalCurrent(source, epoch, generation)) this.approvalBusy = false; }
  }
  private approvalCurrent(source: ProductChatDescriptor, epoch: number, generation: string | null): boolean {
    return !this.destroyed && this.sessionOpen && this.profile === source && epoch === this.approvalEpoch
      && generation === this.approvalGeneration;
  }
  private current(operation: number): boolean { return !this.destroyed && operation === this.operation; }
  private connectionId(value: unknown): string {
    const connection = value as Record<string, unknown> | null;
    if (!connection || connection['status'] !== 'READY' || typeof connection['runtimeId'] !== 'string'
      || !/^[A-Za-z0-9][A-Za-z0-9_-]{0,95}$/.test(connection['runtimeId'])) throw new Error('Runtime not ready');
    return connection['runtimeId'];
  }
  private post(type: 'attach' | 'refresh' | 'disconnect'): void {
    if (!this.panelLoaded || !this.profile || !this.runtimeId || !this.selectedScope) return;
    ++this.generation;
    this.panels?.nativeElement.contentWindow?.postMessage({ protocol: this.panelProtocol, type,
      requestId: `panels-${this.generation}`, generation: this.generation,
      scope: this.selectedScope, runtimeId: this.runtimeId,
      ...(type === 'attach' ? { apiBaseUrl: this.profile.domainBaseUrl + '/' + this.runtimeId } : {}) }, window.location.origin);
  }
  private receivePanel(event: MessageEvent): void {
    if (this.destroyed || event.origin !== window.location.origin || event.source !== this.panels?.nativeElement.contentWindow) return;
    const message = event.data;
    if (!message || typeof message !== 'object' || message.protocol !== this.panelProtocol) return;
    if (message.type === 'ready' && Object.keys(message).length === 2) {
      this.panelLoaded = true; this.post('attach'); return;
    }
    if (!this.selectedScope || message.generation !== this.generation || message.runtimeId !== this.runtimeId
      || message.requestId !== `panels-${this.generation}` || JSON.stringify(message.scope) !== JSON.stringify(this.selectedScope)) return;
    if (['status', 'error'].includes(message.type) && typeof message.message === 'string' && message.message.length <= 2048) this.panelStatus = message.message;
  }
  ngOnDestroy(): void {
    this.destroyed = true; ++this.operation; ++this.approvalEpoch; ++this.approvalRead; this.approvals = [];
    window.removeEventListener('message', this.receive);
    // Detaching a view is deliberately not a session-close operation.
  }
}

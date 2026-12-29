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
import { ProductLocalModelsDialogComponent, ProductLocalModelsDialogResult } from './product-local-models-dialog.component';
import { ProductActiveRoute, ProductChatContextService, ProductChatDescriptor } from './product-chat-context.service';
import { PRODUCT_INLINE_BOARD_REGISTRATIONS } from './product-inline-board-card.component';
import { PRODUCT_INLINE_INITIATIVE_REGISTRATIONS } from './product-inline-initiative-card.component';
import { ElthoriaRuntimeApiService } from './elthoria-runtime-api.service';
import { ElthoriaDashboardSnapshot } from './elthoria-vtt-hud.component';
import { BrowserWebGpuState } from '../../services/browser-webgpu-chat.service';

interface PlayScope { [key: string]: string | number | undefined; }
interface ContentApproval { approvalId: string; summary: string; }
interface WebGpuModelEntry { id: string; hasWebPlan: boolean; spirvShaderCount?: number; archiveBytes?: number; }
const ELTHORIA_PROTOCOL = 'elthoria.play-panels.v1';
const DEFAULT_PROTOCOL = 'kompile.product-panels.v1';
const ENDPOINT = `${backendUrl}/agents/chat/product`;
const WEB_RUNNER_STATUS_ENDPOINT = `${backendUrl}/agents/chat/sources/local-models/web-runner/status`;

/** Composition only: no independent agent loop or domain-state authority. */
@Component({
  selector: 'app-product-chat-page', standalone: false,
  providers: [LocalAgentChatService, AgentService, FolderService, ConversationalRagService],
  template: `
    <main class="play-shell" [class.elthoria-vtt]="isElthoria" [class.vtt-dark]="isDarkTheme" [class.vtt-light]="!isDarkTheme" *ngIf="profile as product">
      <header class="play-header">
        <div class="header-row">
          <div class="brand-group">
            <span class="brand-mark" aria-hidden="true">
              <mat-icon>{{ isElthoria ? 'auto_stories' : 'auto_awesome' }}</mat-icon>
            </span>
            <div class="brand-titles">
              <h1>
                <span class="brand-title-text">{{ product.title }}</span>
                <small class="subtitle-pill">{{ subtitle }}</small>
              </h1>
            </div>
            <span class="session-pill" [class.active]="sessionOpen">
              <span class="status-dot"></span>
              {{ sessionOpen ? 'Session attached' : 'Detached' }}
            </span>
            <span class="model-pill webgpu-pill" *ngIf="browserWebGpuModelId"
                  [title]="'Browser WebGPU active: ' + browserWebGpuModelId"
                  data-testid="product-webgpu-pill">
              <mat-icon>memory</mat-icon>
              <span>WebGPU · {{ browserWebGpuModelId }}</span>
            </span>
            <span class="model-pill" *ngIf="!browserWebGpuModelId && activeLocalModel" [title]="'Local model active: ' + activeLocalModel">
              <mat-icon>memory</mat-icon>
              <span>{{ activeLocalModel }}</span>
            </span>
          </div>

          <div class="header-actions">
            <label *ngIf="webGpuBundledWasm && webGpuModels.length > 0" class="webgpu-inline-picker"
                   title="Pick a local .sdz model to auto-prepare and run directly in Browser WebGPU + WASM (OPFS cached)">
              <mat-icon>bolt</mat-icon>
              <select aria-label="Browser WebGPU model"
                      data-testid="product-webgpu-model-select"
                      [ngModel]="browserWebGpuModelId || ''"
                      (ngModelChange)="onInlineWebGpuModelSelect($event)"
                      [disabled]="busy">
                <option value="">Browser WebGPU: Off</option>
                <option *ngFor="let wm of webGpuModels" [value]="wm.id">
                  {{ wm.hasWebPlan ? 'Ready · ' : 'Auto-prep · ' }}{{ wm.id }}
                </option>
              </select>
            </label>
            <button mat-stroked-button type="button" (click)="openLocalModels()" [disabled]="busy"
                    title="Manage local GGUF / SDZ models and Browser WebGPU (WASM) execution">
              <mat-icon>memory</mat-icon>
              <span>Local &amp; WebGPU Models</span>
            </button>
            <button mat-stroked-button type="button" (click)="openProviderAuth()" [disabled]="busy">
              <mat-icon>vpn_key</mat-icon>
              <span>AI Providers &amp; Sign-In</span>
            </button>
            <button mat-flat-button color="primary" type="button" class="vtt-primary-btn" (click)="openSession()" [disabled]="busy || sessionOpen">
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

        <div class="status-strip" *ngIf="error || (!sessionOpen && status)">
          <p class="status-line" role="status" *ngIf="!sessionOpen && status">{{ status }}</p>
          <p class="error-banner" role="alert" *ngIf="error">{{ error }}</p>
        </div>
      </header>

      <app-elthoria-vtt-hud *ngIf="isElthoria && sessionOpen"
        [dashboard]="dashboard"
        [darkTheme]="isDarkTheme">
      </app-elthoria-vtt-hud>

      <section class="play-layout" #playLayoutEl [class.table-expanded]="tableExpanded"
               [style.grid-template-columns]="layoutGridColumns">
        <section class="chat-pane" *ngIf="!tableExpanded">
          <div class="chronicle-header" *ngIf="isElthoria">
            <span class="chronicle-title">
              <mat-icon>menu_book</mat-icon>
              <span>GM Chronicle</span>
            </span>
            <span class="chronicle-status" *ngIf="sessionOpen && status">{{ status }}</span>
          </div>

          <section *ngIf="sessionOpen" class="approvals-card" [class.has-pending]="approvals.length > 0"
            [class.approvals-compact]="approvals.length === 0 && !approvalStatus"
            [attr.aria-label]="approvalsLabel">
            <div class="approvals-header">
              <h2>
                <mat-icon class="inline-icon">verified_user</mat-icon>
                <span>{{ approvalsLabel }}</span>
                <span class="count-badge" *ngIf="approvals.length">{{ approvals.length }}</span>
                <span class="muted-inline" *ngIf="!approvals.length && !approvalStatus">· None pending</span>
              </h2>
              <button mat-stroked-button type="button" class="compact-btn" (click)="refreshApprovals()" [disabled]="busy || approvalBusy">
                <mat-icon>sync</mat-icon>
                <span>Refresh pending approvals</span>
              </button>
            </div>
            <p class="approval-status" role="status" *ngIf="approvalStatus">{{ approvalStatus }}</p>
            <p class="muted-hint" *ngIf="!approvals.length && approvalStatus">No pending content approvals shown.</p>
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

          <div class="chat-host-wrap" *ngIf="sessionOpen || browserWebGpuModelId">
            <app-unified-chat [hostContext]="product" (hostEvent)="observeChat($event)"
              [browserWebGpuModel]="browserWebGpuModelId"
              (browserWebGpuStateChange)="onBrowserWebGpuStateChange($event)"
              (browserWebGpuExited)="onBrowserWebGpuExited()"
              [toolPresentationTemplate]="inlineToolCard" [toolPresentationRegistrations]="inlineBoardRegistrations"></app-unified-chat>
          </div>

          <div *ngIf="!sessionOpen && !browserWebGpuModelId" class="signin-stage">
            <div class="signin-prompt">
              <div class="signin-icon">
                <mat-icon>{{ isElthoria ? 'auto_stories' : 'auto_awesome' }}</mat-icon>
              </div>
              <span class="signin-kicker" *ngIf="isElthoria">Pathfinder 1e Tabletop Engine</span>
              <h2>Ready to enter {{ product.title }}</h2>
              <p>Run an offline local GGUF / SameDiff model via Kompile local-runtime or directly in your browser with WebGPU + WASM (zero LLM server required), or sign in with a subscription (ChatGPT, Claude, Gemini, GitHub Copilot) or an API key before opening your {{ sessionLabel }}.</p>
              <div class="signin-actions">
                <button mat-flat-button color="primary" type="button" class="vtt-primary-btn" (click)="openSession()" [disabled]="busy">
                  <mat-icon>play_arrow</mat-icon>
                  <span>Open / reattach {{ sessionLabel }}</span>
                </button>
                <button mat-stroked-button type="button" (click)="openLocalModels()" [disabled]="busy">
                  <mat-icon>memory</mat-icon>
                  <span>Local &amp; WebGPU Models</span>
                </button>
                <button mat-stroked-button type="button" (click)="openProviderAuth()" [disabled]="busy">
                  <mat-icon>vpn_key</mat-icon>
                  <span>Sign in to an AI Provider</span>
                </button>
              </div>
            </div>
          </div>
        </section>

        <div class="pane-splitter" *ngIf="!tableExpanded"
             role="separator" aria-orientation="vertical" aria-label="Resize GM Chronicle and War Table"
             title="Drag to resize GM Chronicle and Map Table (double-click to reset)"
             (mousedown)="onSplitterMouseDown($event)"
             (dblclick)="resetSplit()">
          <span class="splitter-grip"></span>
        </div>

        <section class="world-pane">
          <!-- Elthoria: native Angular visual maps imported directly from @elthoria/map-ui (no iframes) -->
          <app-elthoria-play-surface *ngIf="isElthoria"
            [sessionOpen]="sessionOpen"
            [runtimeId]="runtimeId"
            [domainBaseUrl]="product.domainBaseUrl"
            [refreshEpoch]="surfaceRefreshEpoch"
            [expanded]="tableExpanded"
            [darkTheme]="isDarkTheme"
            (toggleExpand)="toggleTableExpanded()">
          </app-elthoria-play-surface>

          <!-- Generic non-Elthoria product hosts -->
          <ng-container *ngIf="!isElthoria">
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

            @if (panelsUrl) {
              <div class="panel-frame-card">
                <iframe #panels class="panel-frame" [title]="panelTitle" [src]="panelsUrl"
                  sandbox="allow-scripts allow-same-origin" (load)="panelLoaded = true"></iframe>
              </div>
            }
            <p class="panel-status" *ngIf="panelStatus">{{ panelStatus }}</p>
          </ng-container>
        </section>
      </section>
    </main>

    <div class="loading-shell" *ngIf="!profile">
      <div class="loading-card">
        <mat-icon class="loading-icon">auto_awesome</mat-icon>
        <p>{{ error || 'Loading managed play…' }}</p>
      </div>
    </div>
  `,
  styles: [`
    :host {
      display: block;
      height: 100vh;
      width: 100%;
      background: var(--bg-body);
      color: var(--text-primary);
      font-family: var(--font-family-sans, -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif);
    }

    .play-shell {
      height: 100%;
      display: flex;
      flex-direction: column;
      background: var(--bg-body);
      color: var(--text-primary);
    }

    /* Elthoria VTT Tabletop Atmosphere (Obsidian & Gold dark / Vellum & Bronze light) */
    .play-shell.elthoria-vtt.vtt-dark {
      --vtt-bg: #0b0e15;
      --vtt-header: linear-gradient(180deg, #171c29 0%, #111622 100%);
      --vtt-pane: #121723;
      --vtt-pane-elevated: #171d2c;
      --vtt-border: rgba(201, 162, 75, 0.28);
      --vtt-border-soft: rgba(201, 162, 75, 0.16);
      --vtt-gold: #e0b861;
      --vtt-gold-soft: rgba(224, 184, 97, 0.14);
      --vtt-text: #eef0f6;
      --vtt-muted: #98a2b8;
      background: radial-gradient(circle at 75% 15%, rgba(201, 162, 75, 0.06), transparent 55%), var(--vtt-bg);
    }

    .play-shell.elthoria-vtt.vtt-light {
      --vtt-bg: #ebe3d3;
      --vtt-header: linear-gradient(180deg, #faf5ea 0%, #f1e8d6 100%);
      --vtt-pane: #faf6ee;
      --vtt-pane-elevated: #f3ecde;
      --vtt-border: rgba(140, 98, 24, 0.34);
      --vtt-border-soft: rgba(140, 98, 24, 0.2);
      --vtt-gold: #8c6218;
      --vtt-gold-soft: rgba(140, 98, 24, 0.12);
      --vtt-text: #221c14;
      --vtt-muted: #6c6050;
      background: var(--vtt-bg);
    }

    .play-header {
      flex: 0 0 auto;
      display: flex;
      flex-direction: column;
      gap: 6px;
      padding: 8px 14px;
      background: var(--bg-surface);
      border-bottom: 1px solid var(--border-color);
      box-shadow: var(--shadow-sm);
      z-index: 5;
    }

    .elthoria-vtt .play-header {
      background: var(--vtt-header);
      border-bottom: 1px solid var(--vtt-border);
      box-shadow: 0 2px 14px rgba(0, 0, 0, 0.28);
    }

    .header-row {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 12px;
      flex-wrap: wrap;
    }

    .brand-group {
      display: flex;
      align-items: center;
      gap: 10px;
      flex-wrap: wrap;
    }

    .brand-mark {
      width: 34px;
      height: 34px;
      border-radius: var(--radius-md, 8px);
      background: var(--color-primary-subtle, rgba(79, 70, 229, 0.12));
      color: var(--color-primary);
      display: inline-flex;
      align-items: center;
      justify-content: center;
      border: 1px solid var(--status-info-border, rgba(79, 70, 229, 0.28));
    }

    .elthoria-vtt .brand-mark {
      background: var(--vtt-gold-soft);
      color: var(--vtt-gold);
      border-color: var(--vtt-border);
      box-shadow: 0 0 14px rgba(224, 184, 97, 0.16);
    }

    .brand-mark mat-icon {
      font-size: 20px;
      width: 20px;
      height: 20px;
    }

    .brand-titles h1 {
      margin: 0;
      font-size: 1.05rem;
      font-weight: 700;
      letter-spacing: -0.01em;
      display: flex;
      align-items: center;
      gap: 8px;
      color: var(--text-primary);
    }

    .elthoria-vtt .brand-title-text {
      font-family: 'Cinzel', 'Palatino Linotype', 'Book Antiqua', Georgia, serif;
      font-size: 1.18rem;
      letter-spacing: 0.06em;
      text-transform: uppercase;
      color: var(--vtt-gold);
    }

    .subtitle-pill {
      font-size: 0.7rem;
      font-weight: 600;
      padding: 2px 8px;
      border-radius: var(--radius-full, 9999px);
      background: var(--bg-surface-elevated);
      color: var(--text-secondary);
      border: 1px solid var(--border-color);
    }

    .elthoria-vtt .subtitle-pill {
      background: var(--vtt-gold-soft);
      color: var(--vtt-gold);
      border-color: var(--vtt-border-soft);
    }

    .elthoria-vtt .vtt-primary-btn {
      background: linear-gradient(135deg, #c99a3e 0%, #a57722 100%) !important;
      color: #140f04 !important;
      font-weight: 700 !important;
      border: 1px solid rgba(255, 226, 158, 0.45) !important;
    }

    .elthoria-vtt .vtt-primary-btn[disabled] {
      opacity: 0.45;
    }

    .session-pill {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 3px 10px;
      border-radius: var(--radius-full, 9999px);
      font-size: 0.75rem;
      font-weight: 600;
      background: var(--bg-surface-elevated);
      color: var(--text-secondary);
      border: 1px solid var(--border-color);
    }

    .session-pill .status-dot {
      width: 7px;
      height: 7px;
      border-radius: 50%;
      background: var(--text-tertiary);
    }

    .session-pill.active {
      background: var(--status-success-bg);
      color: var(--status-success-text);
      border-color: var(--status-success-border);
    }

    .session-pill.active .status-dot {
      background: var(--color-success);
    }

    .model-pill {
      display: inline-flex;
      align-items: center;
      gap: 5px;
      padding: 3px 10px;
      border-radius: var(--radius-full, 9999px);
      font-size: 0.74rem;
      font-weight: 600;
      background: var(--status-info-bg);
      color: var(--status-info-text);
      border: 1px solid var(--status-info-border);
      max-width: 240px;
    }

    .model-pill mat-icon {
      font-size: 15px;
      width: 15px;
      height: 15px;
      flex-shrink: 0;
    }

    .model-pill span {
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .header-actions {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
    }

    .header-actions button[mat-flat-button],
    .header-actions button[mat-stroked-button],
    .header-actions a[mat-stroked-button] {
      height: 34px;
      line-height: 34px;
      font-size: 0.81rem;
      font-weight: 500;
      border-radius: var(--radius-md, 8px);
      padding: 0 12px;
      display: inline-flex;
      align-items: center;
      gap: 6px;
    }

    .header-actions mat-icon {
      font-size: 17px;
      width: 17px;
      height: 17px;
      margin: 0;
    }

    .webgpu-inline-picker {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      height: 34px;
      padding: 0 8px;
      border-radius: var(--radius-md, 8px);
      border: 1px solid var(--border-color);
      background: var(--bg-surface-elevated);
      color: var(--text-primary);
      font-size: 0.78rem;
    }

    .elthoria-vtt .webgpu-inline-picker {
      background: var(--vtt-pane-elevated);
      border-color: var(--vtt-border);
      color: var(--vtt-gold);
    }

    .webgpu-inline-picker select {
      border: 0;
      background: transparent;
      color: var(--text-primary);
      font: inherit;
      font-weight: 600;
      max-width: 220px;
      outline: none;
      cursor: pointer;
    }

    .elthoria-vtt .webgpu-inline-picker select {
      color: var(--vtt-text);
    }

    .elthoria-vtt .webgpu-inline-picker select option {
      background: var(--vtt-pane);
      color: var(--vtt-text);
    }

    .channels-link {
      text-decoration: none;
    }

    .theme-toggle-btn {
      color: var(--text-secondary);
    }

    .status-strip {
      display: flex;
      flex-direction: column;
      gap: 4px;
    }

    .status-line {
      margin: 0;
      font-size: 0.8rem;
      color: var(--text-secondary);
    }

    .error-banner {
      margin: 0;
      padding: 6px 10px;
      border-radius: var(--radius-md, 8px);
      background: var(--status-error-bg);
      color: var(--status-error-text);
      border: 1px solid var(--status-error-border);
      font-size: 0.82rem;
      font-weight: 500;
    }

    .play-layout {
      flex: 1 1 auto;
      min-height: 0;
      display: grid;
      grid-template-columns: minmax(340px, 38%) 10px minmax(480px, 1fr);
      gap: 0;
      padding: 10px 12px;
      background: var(--bg-body);
    }

    .elthoria-vtt .play-layout {
      background: transparent;
    }

    .play-layout.table-expanded {
      grid-template-columns: 1fr !important;
    }

    .pane-splitter {
      display: flex;
      align-items: center;
      justify-content: center;
      cursor: col-resize;
      user-select: none;
      padding: 0 2px;
    }

    .splitter-grip {
      width: 4px;
      height: 54px;
      border-radius: 999px;
      background: var(--border-color);
      transition: background 140ms ease, height 140ms ease;
    }

    .elthoria-vtt .splitter-grip {
      background: var(--vtt-border);
    }

    .pane-splitter:hover .splitter-grip {
      height: 84px;
      background: var(--vtt-gold, var(--color-primary));
    }

    @media (max-width: 1080px) {
      .play-layout {
        grid-template-columns: 1fr !important;
        grid-template-rows: minmax(340px, 1fr) minmax(420px, 1fr);
        gap: 10px;
      }

      .pane-splitter {
        display: none;
      }
    }

    .chat-pane,
    .world-pane {
      min-width: 0;
      min-height: 0;
      display: flex;
      flex-direction: column;
      gap: 10px;
    }

    .chat-pane {
      background: var(--bg-surface);
      border: 1px solid var(--border-color);
      border-radius: var(--radius-lg, 12px);
      box-shadow: var(--shadow-sm);
      overflow: hidden;
      gap: 0;
    }

    .elthoria-vtt .chat-pane {
      background: var(--vtt-pane);
      border: 1px solid var(--vtt-border);
      box-shadow: 0 8px 28px rgba(0, 0, 0, 0.3), inset 0 1px 0 rgba(255, 232, 178, 0.06);
    }

    .chronicle-header {
      flex: 0 0 auto;
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 10px;
      padding: 7px 12px;
      background: var(--vtt-pane-elevated, var(--bg-surface-elevated));
      border-bottom: 1px solid var(--vtt-border-soft, var(--border-color));
    }

    .chronicle-title {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      font-family: 'Cinzel', 'Palatino Linotype', 'Book Antiqua', Georgia, serif;
      font-size: 0.84rem;
      font-weight: 700;
      letter-spacing: 0.06em;
      text-transform: uppercase;
      color: var(--vtt-gold, var(--text-primary));
      flex-shrink: 0;
    }

    .chronicle-title mat-icon {
      font-size: 16px;
      width: 16px;
      height: 16px;
    }

    .chronicle-status {
      font-size: 0.72rem;
      color: var(--vtt-muted, var(--text-secondary));
      white-space: nowrap;
      overflow: hidden;
      text-overflow: ellipsis;
    }

    .chat-host-wrap {
      flex: 1 1 auto;
      min-height: 0;
      display: flex;
      flex-direction: column;
    }

    .chat-host-wrap app-unified-chat {
      flex: 1 1 auto;
      min-height: 0;
    }

    .approvals-card {
      flex: 0 0 auto;
      padding: 8px 12px;
      background: var(--bg-surface-elevated);
      border-bottom: 1px solid var(--border-color);
      display: flex;
      flex-direction: column;
      gap: 6px;
    }

    .elthoria-vtt .approvals-card {
      background: var(--vtt-pane-elevated);
      border-bottom-color: var(--vtt-border-soft);
    }

    .approvals-card.approvals-compact {
      padding: 5px 12px;
      gap: 0;
    }

    .muted-inline {
      font-size: 0.75rem;
      font-weight: 500;
      color: var(--vtt-muted, var(--text-secondary));
    }

    .signin-kicker {
      font-size: 0.68rem;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.14em;
      color: var(--vtt-gold, var(--color-primary));
    }

    .elthoria-vtt .signin-stage {
      background:
        radial-gradient(circle at 50% 35%, var(--vtt-gold-soft), transparent 65%),
        var(--vtt-pane);
    }

    .elthoria-vtt .signin-prompt {
      background: var(--vtt-pane-elevated);
      border-color: var(--vtt-border);
    }

    .elthoria-vtt .signin-prompt h2 {
      font-family: 'Cinzel', 'Palatino Linotype', 'Book Antiqua', Georgia, serif;
      letter-spacing: 0.03em;
    }

    .elthoria-vtt .signin-icon {
      background: var(--vtt-gold-soft);
      color: var(--vtt-gold);
      border: 1px solid var(--vtt-border);
    }

    .approvals-card.has-pending {
      background: var(--status-warning-bg);
      border-bottom-color: var(--status-warning-border);
    }

    .approvals-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
      flex-wrap: wrap;
    }

    .approvals-header h2 {
      margin: 0;
      font-size: 0.85rem;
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
      display: inline-flex;
      align-items: center;
      justify-content: center;
      min-width: 20px;
      height: 20px;
      padding: 0 6px;
      border-radius: var(--radius-full, 9999px);
      background: var(--color-warning);
      color: #fff;
      font-size: 0.72rem;
      font-weight: 700;
    }

    .compact-btn {
      height: 30px !important;
      line-height: 30px !important;
      font-size: 0.78rem !important;
      padding: 0 10px !important;
    }

    .approval-status,
    .muted-hint {
      margin: 0;
      font-size: 0.8rem;
      color: var(--text-secondary);
    }

    .approval-item {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 10px;
      flex-wrap: wrap;
      padding: 8px 10px;
      border-radius: var(--radius-md, 8px);
      background: var(--bg-surface);
      border: 1px solid var(--border-color);
    }

    .approval-summary {
      margin: 0;
      font-size: 0.82rem;
      color: var(--text-primary);
      word-break: break-word;
      flex: 1 1 220px;
    }

    .approval-actions {
      display: flex;
      gap: 6px;
    }

    .signin-stage {
      flex: 1 1 auto;
      display: flex;
      align-items: center;
      justify-content: center;
      padding: 24px;
      background: var(--bg-surface);
    }

    .signin-prompt {
      max-width: 480px;
      width: 100%;
      padding: 28px;
      border-radius: var(--radius-xl, 16px);
      background: var(--bg-surface-elevated);
      border: 1px solid var(--border-color);
      box-shadow: var(--shadow-md);
      text-align: center;
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 12px;
    }

    .signin-icon {
      width: 52px;
      height: 52px;
      border-radius: 14px;
      background: var(--color-primary-subtle, rgba(79, 70, 229, 0.14));
      color: var(--color-primary);
      display: inline-flex;
      align-items: center;
      justify-content: center;
    }

    .signin-icon mat-icon {
      font-size: 28px;
      width: 28px;
      height: 28px;
    }

    .signin-prompt h2 {
      margin: 0;
      font-size: 1.2rem;
      font-weight: 700;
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

    .scope-card {
      margin: 0;
      padding: 10px 14px 12px;
      border: 1px solid var(--border-color);
      border-radius: var(--radius-lg, 12px);
      background: var(--bg-surface);
      box-shadow: var(--shadow-sm);
    }

    .scope-card legend {
      padding: 0 6px;
      font-size: 0.78rem;
      font-weight: 600;
      color: var(--text-secondary);
      letter-spacing: 0.02em;
      text-transform: uppercase;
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
      flex: 1 1 110px;
      min-width: 96px;
    }

    .scope-field span {
      font-size: 0.74rem;
      font-weight: 600;
      color: var(--text-secondary);
    }

    .scope-field input {
      width: 100%;
      box-sizing: border-box;
      padding: 6px 8px;
      border-radius: var(--radius-md, 8px);
      border: 1px solid var(--border-color);
      background: var(--bg-body);
      color: var(--text-primary);
      font-family: inherit;
      font-size: 0.84rem;
    }

    .panel-frame-card {
      flex: 1 1 auto;
      min-height: 0;
      display: flex;
      flex-direction: column;
      border-radius: var(--radius-lg, 12px);
      border: 1px solid var(--border-color);
      background: var(--bg-surface);
      box-shadow: var(--shadow-sm);
      overflow: hidden;
    }

    .panel-frame {
      flex: 1 1 auto;
      width: 100%;
      min-height: 320px;
      border: 0;
      background: var(--bg-body);
    }

    .panel-status {
      margin: 0;
      padding: 0 4px;
      font-size: 0.78rem;
      color: var(--text-secondary);
    }

    .loading-shell {
      height: 100vh;
      display: flex;
      align-items: center;
      justify-content: center;
      background: var(--bg-body);
    }

    .loading-card {
      padding: 24px 32px;
      border-radius: var(--radius-xl, 16px);
      background: var(--bg-surface);
      border: 1px solid var(--border-color);
      box-shadow: var(--shadow-md);
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 10px;
      color: var(--text-secondary);
    }

    .loading-icon {
      font-size: 32px;
      width: 32px;
      height: 32px;
      color: var(--color-primary);
    }
  `]
})
export class ProductChatPageComponent implements OnInit, OnDestroy {
  @ViewChild('panels') panels?: ElementRef<HTMLIFrameElement>;
  @ViewChild('playLayoutEl') playLayoutEl?: ElementRef<HTMLElement>;
  profile: ProductChatDescriptor | null = null;
  panelsUrl: SafeResourceUrl | null = null;
  busy = false;
  inlineRunIdle = false;
  inlineRefreshEpoch = 0;
  surfaceRefreshEpoch = 0;
  dashboard: ElthoriaDashboardSnapshot | null = null;
  tableExpanded = false;
  chatWidthPercent = 38;
  readonly inlineBoardRegistrations = [
    ...PRODUCT_INLINE_BOARD_REGISTRATIONS, ...PRODUCT_INLINE_INITIATIVE_REGISTRATIONS];
  sessionOpen = false;
  panelLoaded = false;
  status = 'Session detached. Open play to attach chat and maps.';
  error = '';
  panelStatus = '';
  campaignId: number | null = null;
  simulationId: number | null = null;
  savedGridId: number | null = null;
  customScope: Record<string, string> = {};
  approvals: ContentApproval[] = [];
  approvalBusy = false;
  approvalStatus = '';
  activeRoute: ProductActiveRoute | null = null;
  runtimeId: string | null = null;
  browserWebGpuModelId: string | null = null;
  browserWebGpuState: BrowserWebGpuState | null = null;
  webGpuBundledWasm = false;
  webGpuModels: WebGpuModelEntry[] = [];

  private selectedScope: PlayScope | null = null;
  private generation = 0;
  private operation = 0;
  private approvalEpoch = 0;
  private approvalRead = 0;
  private approvalGeneration: string | null = null;
  private refreshPending = false;
  private destroyed = false;
  private draggingSplit = false;
  private readonly receive = (event: MessageEvent) => this.receivePanel(event);
  private readonly onDragMove = (event: MouseEvent) => this.handleSplitterMove(event);
  private readonly onDragEnd = () => this.stopSplitterDrag();

  get layoutGridColumns(): string | null {
    if (this.tableExpanded) return null;
    return `minmax(320px, ${this.chatWidthPercent}%) 10px minmax(460px, 1fr)`;
  }

  toggleTableExpanded(): void {
    this.tableExpanded = !this.tableExpanded;
  }

  resetSplit(): void {
    this.chatWidthPercent = 38;
  }

  onSplitterMouseDown(event: MouseEvent): void {
    event.preventDefault();
    this.draggingSplit = true;
    window.addEventListener('mousemove', this.onDragMove);
    window.addEventListener('mouseup', this.onDragEnd);
  }

  private handleSplitterMove(event: MouseEvent): void {
    if (!this.draggingSplit) return;
    const rect = this.playLayoutEl?.nativeElement.getBoundingClientRect();
    if (!rect || rect.width <= 0) return;
    const pct = ((event.clientX - rect.left) / rect.width) * 100;
    this.chatWidthPercent = Math.round(Math.max(24, Math.min(62, pct)));
  }

  private stopSplitterDrag(): void {
    if (!this.draggingSplit) return;
    this.draggingSplit = false;
    window.removeEventListener('mousemove', this.onDragMove);
    window.removeEventListener('mouseup', this.onDragEnd);
  }

  get isElthoria(): boolean { return this.profile?.productId === 'elthoria-play'; }
  get subtitle(): string { return this.profile?.ui?.subtitle || (this.isElthoria ? 'trusted-local GM play' : 'managed product chat'); }
  get sessionLabel(): string { return this.profile?.ui?.sessionLabel || 'play session'; }
  get approvalsLabel(): string { return this.profile?.ui?.approvalsLabel || (this.isElthoria ? 'GM content approvals' : 'Content approvals'); }
  get panelTitle(): string { return this.profile?.ui?.panelTitle || `${this.profile?.title || 'Product'} panels`; }
  get panelProtocol(): string { return this.profile?.ui?.panelProtocol || (this.isElthoria ? ELTHORIA_PROTOCOL : DEFAULT_PROTOCOL); }
  get customScopeFields() { return this.profile?.ui?.scopeFields || []; }
  get activeLocalModel(): string | null {
    if (!this.activeRoute) return null;
    if (this.activeRoute.local || this.activeRoute.provider === 'kompile-local') {
      return this.activeRoute.model || 'local-model';
    }
    return null;
  }
  get isDarkTheme(): boolean {
    return this.theme?.isDark === true;
  }
  toggleTheme(): void {
    this.theme?.toggle();
  }

  constructor(
    private readonly context: ProductChatContextService,
    private readonly http: HttpClient,
    private readonly sanitizer: DomSanitizer,
    @Optional() private readonly dialog?: MatDialog,
    @Optional() private readonly theme?: ThemeService,
    @Optional() private readonly runtimeApi?: ElthoriaRuntimeApiService
  ) {}

  openLocalModels(): void {
    if (this.destroyed || this.busy || !this.dialog) return;
    const ref = this.dialog.open<ProductLocalModelsDialogComponent, unknown, ProductLocalModelsDialogResult>(
      ProductLocalModelsDialogComponent,
      {
        width: '960px',
        maxWidth: '96vw',
        panelClass: 'kompile-local-models-dialog-panel',
        data: {
          productTitle: this.profile?.title ?? 'Elthoria',
          activeLocalModel: this.activeLocalModel,
          activeWebGpuModel: this.browserWebGpuModelId
        }
      }
    );
    ref.afterClosed().subscribe(result => {
      if (this.destroyed) return;
      void this.refreshWebGpuModels();
      if (!result) return;
      if (result.action === 'use-webgpu' && result.modelId) {
        void this.activateBrowserWebGpu(result.modelId, true);
      } else if (result.action === 'use-local' && result.modelId) {
        this.browserWebGpuModelId = null;
        void this.applyLocalModelSelection(result.modelId);
      } else if (result.action === 'use-cloud') {
        this.browserWebGpuModelId = null;
        void this.applyLocalModelSelection('');
      }
    });
  }

  onInlineWebGpuModelSelect(modelId: string): void {
    const trimmed = (modelId || '').trim();
    if (!trimmed) {
      this.onBrowserWebGpuExited();
      return;
    }
    void this.activateBrowserWebGpu(trimmed, true);
  }

  async activateBrowserWebGpu(modelId: string, persist = true): Promise<void> {
    const trimmed = (modelId || '').trim();
    if (!trimmed || this.destroyed) return;
    this.error = '';
    this.browserWebGpuModelId = trimmed;
    this.status = `Browser WebGPU active: ${trimmed} (auto-preparing / loading in-browser WASM + WebGPU)`;
    if (persist) {
      try {
        const updated = await firstValueFrom(
          this.http.post<Record<string, unknown>>(`${ENDPOINT}/local-model`, {
            modelId: trimmed,
            provider: 'browser-webgpu'
          })
        );
        if (!this.destroyed) {
          const route = updated?.['activeRoute'] as Record<string, unknown> | undefined;
          if (route && typeof route === 'object') {
            this.activeRoute = {
              provider: typeof route['provider'] === 'string' ? route['provider'] : 'browser-webgpu',
              model: typeof route['model'] === 'string' ? route['model'] : trimmed,
              local: false,
              browserWebGpu: true
            };
          }
        }
      } catch {
        // Persistence is best-effort; in-browser WebGPU still executes locally.
      }
    }
  }

  onBrowserWebGpuStateChange(state: BrowserWebGpuState): void {
    this.browserWebGpuState = state;
    if (state.modelId && !this.browserWebGpuModelId) {
      this.browserWebGpuModelId = state.modelId;
    }
  }

  onBrowserWebGpuExited(): void {
    const wasPersistedWebGpu = this.activeRoute?.browserWebGpu === true || this.activeRoute?.provider === 'browser-webgpu';
    this.browserWebGpuModelId = null;
    if (wasPersistedWebGpu) {
      this.activeRoute = null;
      void firstValueFrom(this.http.post<Record<string, unknown>>(`${ENDPOINT}/local-model`, { modelId: '' })).catch(() => undefined);
    }
    if (!this.sessionOpen) {
      this.status = 'Browser WebGPU unloaded. Open play or choose another model to continue.';
    }
  }

  private async refreshWebGpuModels(): Promise<void> {
    try {
      const resp = await firstValueFrom(this.http.get<Record<string, unknown>>(WEB_RUNNER_STATUS_ENDPOINT));
      if (this.destroyed || !resp || typeof resp !== 'object') return;
      this.webGpuBundledWasm = resp['bundledWasmAvailable'] === true;
      const rawModels = Array.isArray(resp['models']) ? resp['models'] : [];
      const parsed: WebGpuModelEntry[] = [];
      for (const item of rawModels) {
        if (!item || typeof item !== 'object') continue;
        const obj = item as Record<string, unknown>;
        const id = typeof obj['id'] === 'string' ? obj['id'].trim() : '';
        if (!id) continue;
        parsed.push({
          id,
          hasWebPlan: obj['hasWebPlan'] === true,
          spirvShaderCount: typeof obj['spirvShaderCount'] === 'number' ? obj['spirvShaderCount'] : undefined,
          archiveBytes: typeof obj['archiveBytes'] === 'number' ? obj['archiveBytes'] : undefined
        });
      }
      parsed.sort((a, b) => Number(b.hasWebPlan) - Number(a.hasWebPlan) || a.id.localeCompare(b.id));
      this.webGpuModels = parsed;
    } catch {
      // Older harness backends without /web-runner/status gracefully omit the inline picker.
    }
  }

  async applyLocalModelSelection(modelId: string): Promise<void> {
    if (this.destroyed || this.busy) return;
    const operation = ++this.operation;
    this.busy = true;
    this.error = '';
    try {
      const updated = await firstValueFrom(this.http.post<Record<string, unknown>>(`${ENDPOINT}/local-model`, { modelId }));
      if (!this.current(operation)) return;
      const route = updated?.['activeRoute'] as Record<string, unknown> | undefined;
      this.activeRoute = route && typeof route === 'object'
        ? {
            provider: typeof route['provider'] === 'string' ? route['provider'] : undefined,
            model: typeof route['model'] === 'string' ? route['model'] : undefined,
            local: route['local'] === true || route['provider'] === 'kompile-local'
          }
        : null;
      const wasOpen = this.sessionOpen;
      this.busy = false;
      if (wasOpen) {
        await this.closeSession();
        if (!this.destroyed) await this.openSession();
      } else if (modelId.trim()) {
        await this.openSession();
      }
      if (!this.destroyed) {
        this.status = modelId.trim()
          ? `Local model active: ${modelId.trim()} (kompile-local)`
          : 'Cleared local model pin; using active cloud/CLI provider.';
      }
    } catch {
      if (this.current(operation)) {
        this.error = modelId.trim()
          ? `Could not switch to local model ${modelId.trim()}.`
          : 'Could not switch back to the active cloud provider.';
      }
    } finally {
      if (this.current(operation)) this.busy = false;
    }
  }

  openProviderAuth(): void {
    if (this.destroyed || this.busy || !this.dialog) return;
    const ref = this.dialog.open<CliAuthDialogComponent, unknown, CliAuthDialogResult>(
      CliAuthDialogComponent,
      { width: '760px', maxWidth: '95vw' }
    );
    ref.afterClosed().subscribe(result => {
      if (!this.destroyed && result?.changed) {
        this.error = '';
        if (this.activeLocalModel) {
          void this.applyLocalModelSelection('');
        } else {
          this.status = this.sessionOpen
            ? 'Provider accounts updated. Reopen your session if you switched to a different provider.'
            : 'Provider sign-in saved. Click Open / reattach ' + this.sessionLabel + ' to start.';
        }
      }
    });
  }

  async ngOnInit(): Promise<void> {
    window.addEventListener('message', this.receive);
    try {
      const profile = await this.context.load();
      if (this.destroyed) return;
      if (!profile) throw new Error('No managed play profile');
      document.title = profile.title;
      this.profile = profile;
      this.activeRoute = profile.activeRoute ?? null;
      this.panelsUrl = this.sanitizer.bypassSecurityTrustResourceUrl(profile.panelsUrl);
      void this.refreshWebGpuModels();
      if ((profile.activeRoute?.browserWebGpu || profile.activeRoute?.provider === 'browser-webgpu') && profile.activeRoute?.model) {
        void this.activateBrowserWebGpu(profile.activeRoute.model, false);
      }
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
      this.sessionOpen = true;
      this.status = 'Play session attached. Detaching this view does not close the game server.';
      try {
        const connection = await firstValueFrom(this.http.get<unknown>(`${ENDPOINT}/connection`));
        if (this.current(operation)) {
          this.runtimeId = this.connectionId(connection);
          this.runtimeApi?.configure(this.profile.domainBaseUrl, this.runtimeId);
        }
      } catch {
        if (this.current(operation)) this.status = 'Chat attached; refresh confirmed board metadata after the active turn.';
      }
      if (this.current(operation)) {
        await this.refreshApprovals();
        if (this.isElthoria) void this.refreshDashboard(operation);
      }
    } catch { if (this.current(operation)) this.error = 'Unable to open the runtime. Check provider setup and harness permissions.'; }
    finally { if (this.current(operation)) this.busy = false; }
  }

  async closeSession(): Promise<void> {
    if (this.destroyed || this.busy || !this.profile) return;
    const operation = ++this.operation;
    this.busy = true; this.error = '';
    this.post('disconnect');
    this.sessionOpen = false; this.inlineRunIdle = false; this.runtimeId = null; this.selectedScope = null;
    this.dashboard = null; this.tableExpanded = false;
    this.runtimeApi?.configure(this.profile.domainBaseUrl, null);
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
      const scope: PlayScope = {};
      for (const field of this.customScopeFields) {
        const raw = (this.customScope[field.key] || '').trim();
        if (!raw) continue;
        if (field.type === 'number') {
          const n = Number(raw);
          if (!Number.isSafeInteger(n) || n < 1) { this.error = `Enter a valid ${field.label}.`; return; }
          scope[field.key] = n;
        } else {
          scope[field.key] = raw;
        }
      }
      this.error = '';
      this.selectedScope = scope;
      this.post('attach');
      return;
    }
    const valid = (v: number | null): v is number => v !== null && Number.isSafeInteger(v) && v > 0;
    if (!valid(this.campaignId)) { this.error = 'Enter a valid campaign ID.'; return; }
    if (this.simulationId !== null && !valid(this.simulationId)) { this.error = 'Enter a valid simulation ID.'; return; }
    if (this.savedGridId !== null && !valid(this.savedGridId)) { this.error = 'Enter a valid saved grid ID.'; return; }
    this.error = '';
    this.selectedScope = {
      campaignId: this.campaignId,
      ...(this.simulationId !== null ? { simulationId: this.simulationId } : {}),
      ...(this.savedGridId !== null ? { savedGridId: this.savedGridId } : {})
    };
    this.post('attach');
  }

  async refreshPanels(): Promise<void> {
    if (this.destroyed || !this.sessionOpen || !this.profile) return;
    const operation = ++this.operation;
    this.refreshPending = false;
    try {
      const connection = await firstValueFrom(this.http.get<unknown>(`${ENDPOINT}/connection`));
      if (!this.current(operation)) return;
      const previous = this.runtimeId;
      const nextRuntime = this.connectionId(connection);
      if (previous && previous !== nextRuntime) {
        this.post('disconnect');
        this.selectedScope = null;
        this.runtimeId = nextRuntime;
        this.runtimeApi?.configure(this.profile.domainBaseUrl, this.runtimeId);
        this.error = 'The attached runtime changed; re-verify board state before sending commands.';
        ++this.surfaceRefreshEpoch;
        await this.refreshApprovals();
        return;
      }
      this.runtimeId = nextRuntime;
      this.runtimeApi?.configure(this.profile.domainBaseUrl, this.runtimeId);
      ++this.surfaceRefreshEpoch;
      if (this.selectedScope) {
        this.post('refresh');
      }
      await this.refreshApprovals();
      if (this.isElthoria) void this.refreshDashboard(operation);
    } catch {
      if (this.current(operation)) this.panelStatus = 'Confirmed state unavailable while a turn is active.';
    }
  }

  private async refreshDashboard(operation: number): Promise<void> {
    if (this.destroyed || !this.sessionOpen || !this.isElthoria) return;
    try {
      const payload = await firstValueFrom(this.http.get<unknown>(`${ENDPOINT}/dashboard`));
      if (!this.current(operation) || !this.sessionOpen) return;
      if (payload && typeof payload === 'object' && !Array.isArray(payload)
        && typeof (payload as Record<string, unknown>)['schemaVersion'] === 'string') {
        this.dashboard = payload as ElthoriaDashboardSnapshot;
      }
    } catch {
      // Non-fatal: dashboard reads may be unavailable during an active turn
    }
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
    this.stopSplitterDrag();
    window.removeEventListener('message', this.receive);
  }
}

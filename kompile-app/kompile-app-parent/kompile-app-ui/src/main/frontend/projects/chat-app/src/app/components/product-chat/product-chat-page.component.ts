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

interface PlayScope { [key: string]: string | number | undefined; }
interface ContentApproval { approvalId: string; summary: string; }
interface WorkspaceCampaignItem {
  id: number;
  name: string;
  gameSystem: string;
  description: string;
  characterCount?: number;
  actCount?: number;
}
interface WorkspaceSimulationMetrics {
  activeAgents: number;
  activeRumors: number;
  activeSecrets: number;
  activeSituations: number;
  activeIncidents: number;
}
interface WorkspaceSimulationItem {
  id: number;
  name: string;
  currentWeek: number;
  season: string;
  status: string;
  primary?: boolean;
  mapEntityId?: number;
  metrics?: WorkspaceSimulationMetrics;
}
interface WorkspaceBoardItem {
  id: number;
  name: string;
  width: number;
  height: number;
  gridType: string;
  description: string;
  preset?: string;
  entityCount?: number;
  entityNames?: string[];
}
interface WorkspaceHexTerrainCount { terrain: string; count: number; }
interface WorkspaceHexMapItem {
  id: number;
  title: string;
  width: number;
  height: number;
  hexCount?: number;
  terrainBreakdown?: WorkspaceHexTerrainCount[];
  locationNames?: string[];
}
interface WorkspaceCatalog {
  selectedCampaignId: number | null;
  campaigns: WorkspaceCampaignItem[];
  simulations: WorkspaceSimulationItem[];
  tacticalBoards: WorkspaceBoardItem[];
  hexMaps: WorkspaceHexMapItem[];
}
type CreateFormKind = 'campaign' | 'simulation' | 'tactical' | 'hex' | null;
type WizardStep = 1 | 2 | 3 | 4;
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
            <span class="model-pill" *ngIf="activeLocalModel" [title]="'Local model active: ' + activeLocalModel">
              <mat-icon>memory</mat-icon>
              <span>{{ activeLocalModel }}</span>
            </span>
          </div>

          <div class="header-actions">
            <button *ngIf="isElthoria" mat-stroked-button color="primary" type="button"
                    (click)="openWizardStep(recommendedWizardStep)"
                    [disabled]="busy || workspaceBusy">
              <mat-icon>auto_fix_high</mat-icon>
              <span>Setup Wizard</span>
            </button>
            <button mat-stroked-button type="button" (click)="openLocalModels()" [disabled]="busy">
              <mat-icon>memory</mat-icon>
              <span>Local Models</span>
            </button>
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
              <p>Run an offline local GGUF / SameDiff model via Kompile local-runtime, or sign in with a subscription (ChatGPT, Claude, Gemini, GitHub Copilot) or an API key (OpenRouter, Anthropic, OpenAI, Gemini, etc.) before opening your {{ sessionLabel }}. Opening a session does not request a model response.</p>
              <div class="signin-actions">
                <button mat-flat-button color="primary" type="button" (click)="openSession()" [disabled]="busy">
                  <mat-icon>play_arrow</mat-icon>
                  <span>Open / reattach {{ sessionLabel }}</span>
                </button>
                <button *ngIf="isElthoria" mat-stroked-button color="primary" type="button" (click)="openWizardStep(2)" [disabled]="busy || workspaceBusy">
                  <mat-icon>auto_fix_high</mat-icon>
                  <span>Start Setup Wizard</span>
                </button>
                <button mat-stroked-button type="button" (click)="openLocalModels()" [disabled]="busy">
                  <mat-icon>memory</mat-icon>
                  <span>Local Models</span>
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
          <div *ngIf="isElthoria" #workspaceCard class="workspace-card">
            <div class="workspace-header">
              <div class="workspace-title">
                <mat-icon class="inline-icon">auto_fix_high</mat-icon>
                <span>{{ wizardExpanded ? 'Tabletop Setup Wizard' : 'Active Tabletop' }}</span>
                <span class="workspace-pill" *ngIf="workspaceLoading">Loading…</span>
                <span class="workspace-pill" *ngIf="!workspaceLoading && selectedCampaign">
                  {{ selectedCampaign.name }}
                </span>
              </div>
              <div class="workspace-header-actions">
                <button mat-stroked-button type="button" class="compact-btn"
                        (click)="toggleWizard()"
                        [disabled]="busy || workspaceBusy">
                  <mat-icon>{{ wizardExpanded ? 'unfold_less' : 'auto_fix_high' }}</mat-icon>
                  <span>{{ wizardExpanded ? 'Minimize Wizard' : 'Setup Wizard' }}</span>
                </button>
                <button mat-icon-button type="button" class="tiny-icon-btn"
                        (click)="sessionOpen ? loadWorkspaceCatalog(workspaceSelectedCampaignId, false) : openSession()"
                        [disabled]="busy || workspaceLoading"
                        [title]="sessionOpen ? 'Refresh campaigns, boards, maps & simulations' : 'Open play session & load existing workspace'">
                  <mat-icon>refresh</mat-icon>
                </button>
              </div>
            </div>

            <div class="workspace-error" role="alert" *ngIf="workspaceError">
              <span>{{ workspaceError }}</span>
              <span class="workspace-error-actions" *ngIf="!sessionOpen">
                <button type="button" class="inline-create-link" (click)="openLocalModels()">Local Models</button>
                <button type="button" class="inline-create-link" (click)="openProviderAuth()">AI Providers &amp; Sign-In</button>
              </span>
            </div>

            <!-- Compact Active Play Bar (when wizard is minimized) -->
            <div class="play-summary-bar" *ngIf="!wizardExpanded">
              <button type="button" class="summary-chip" [class.filled]="!!selectedCampaign" (click)="openWizardStep(2)">
                <mat-icon>menu_book</mat-icon>
                <span>{{ selectedCampaign ? selectedCampaign.name + ' (' + selectedCampaign.gameSystem + ')' : '1. Pick or create Campaign' }}</span>
              </button>
              <button type="button" class="summary-chip" [class.filled]="!!selectedSimulation" (click)="openWizardStep(3)">
                <mat-icon>public</mat-icon>
                <span>{{ selectedSimulation ? selectedSimulation.name + ' · Wk ' + selectedSimulation.currentWeek : 'World Sim: None' }}</span>
              </button>
              <button type="button" class="summary-chip" [class.filled]="!!selectedHexMap" (click)="openWizardStep(3)">
                <mat-icon>hexagon</mat-icon>
                <span>{{ selectedHexMap ? selectedHexMap.title + ' (' + selectedHexMap.width + '×' + selectedHexMap.height + ')' : 'Hex Map: None' }}</span>
              </button>
              <button type="button" class="summary-chip" [class.filled]="!!selectedTacticalBoard" (click)="openWizardStep(4)">
                <mat-icon>grid_on</mat-icon>
                <span>{{ selectedTacticalBoard ? selectedTacticalBoard.name + ' (' + selectedTacticalBoard.width + '×' + selectedTacticalBoard.height + ')' : 'Tactical Board: None' }}</span>
              </button>
            </div>

            <!-- 4-Step Guided Setup & Play Wizard -->
            <div class="wizard-shell" *ngIf="wizardExpanded">
              <ol class="wizard-stepper" role="tablist" aria-label="Elthoria tabletop setup steps">
                <li class="stepper-item">
                  <button type="button" role="tab" class="stepper-btn"
                          [class.active]="wizardStep === 1" [class.done]="sessionOpen"
                          (click)="openWizardStep(1)">
                    <span class="step-num">{{ sessionOpen ? '✓' : '1' }}</span>
                    <span class="step-label">Connect</span>
                  </button>
                </li>
                <li class="stepper-item">
                  <button type="button" role="tab" class="stepper-btn"
                          [class.active]="wizardStep === 2" [class.done]="!!selectedCampaign"
                          (click)="openWizardStep(2)">
                    <span class="step-num">{{ selectedCampaign ? '✓' : '2' }}</span>
                    <span class="step-label">Campaign</span>
                  </button>
                </li>
                <li class="stepper-item">
                  <button type="button" role="tab" class="stepper-btn"
                          [class.active]="wizardStep === 3" [class.done]="!!selectedHexMap || !!selectedSimulation"
                          (click)="openWizardStep(3)">
                    <span class="step-num">{{ (selectedHexMap || selectedSimulation) ? '✓' : '3' }}</span>
                    <span class="step-label">World &amp; Hex</span>
                  </button>
                </li>
                <li class="stepper-item">
                  <button type="button" role="tab" class="stepper-btn"
                          [class.active]="wizardStep === 4" [class.done]="!!selectedTacticalBoard"
                          (click)="openWizardStep(4)">
                    <span class="step-num">{{ selectedTacticalBoard ? '✓' : '4' }}</span>
                    <span class="step-label">Battlemap</span>
                  </button>
                </li>
              </ol>

              <!-- STEP 1: Connect AI Model & Play Session -->
              <div class="wizard-body" *ngIf="wizardStep === 1">
                <div class="step-intro">
                  <h3>Step 1 · Choose AI Model &amp; Connect Session</h3>
                  <p>Pick an offline Local Model or sign in to a cloud AI provider, then open your trusted-local Elthoria GM runtime. Once connected, your campaigns, Hex Maps, and Tactical Battlemaps load live below.</p>
                </div>
                <div class="inside-box">
                  <div class="inside-row">
                    <span class="inside-label">Play session</span>
                    <span class="inside-value" [class.ok]="sessionOpen">{{ sessionOpen ? 'Connected & Ready' : 'Not connected yet' }}</span>
                  </div>
                  <div class="inside-row">
                    <span class="inside-label">Active model</span>
                    <span class="inside-value">{{ activeLocalModel ? 'Local: ' + activeLocalModel : 'Configured AI Provider' }}</span>
                  </div>
                </div>
                <div class="wizard-actions">
                  <button mat-flat-button color="primary" type="button" class="compact-btn" (click)="connectAndAdvance()" [disabled]="busy">
                    <mat-icon>{{ sessionOpen ? 'arrow_forward' : 'play_arrow' }}</mat-icon>
                    <span>{{ sessionOpen ? 'Continue to Step 2: Campaign' : 'Connect & Continue' }}</span>
                  </button>
                  <button mat-stroked-button type="button" class="compact-btn" (click)="openLocalModels()" [disabled]="busy">
                    <mat-icon>memory</mat-icon>
                    <span>Local Models</span>
                  </button>
                  <button mat-stroked-button type="button" class="compact-btn" (click)="openProviderAuth()" [disabled]="busy">
                    <mat-icon>vpn_key</mat-icon>
                    <span>AI Providers</span>
                  </button>
                  <button mat-stroked-button type="button" class="compact-btn" (click)="openWizardStep(2)">
                    <span>Skip to Campaign Form →</span>
                  </button>
                </div>
              </div>

              <!-- STEP 2: Campaign -->
              <div class="wizard-body" *ngIf="wizardStep === 2">
                <div class="step-intro">
                  <h3>Step 2 · Pick or Create Your Campaign</h3>
                  <p>A <strong>Campaign</strong> is your tabletop folder — it holds your party characters, story acts, living world simulations, overland hex maps, and tactical combat grids.</p>
                </div>

                <div class="selector-block" *ngIf="sessionOpen && workspaceCatalog && workspaceCatalog.campaigns.length">
                  <label class="field-label-row" for="ws-campaign">
                    <span>Existing Campaigns ({{ workspaceCatalog.campaigns.length }})</span>
                    <button type="button" class="inline-create-link" (click)="showCampaignCreateForm = !showCampaignCreateForm">
                      {{ showCampaignCreateForm ? 'Hide new form' : '+ Create another' }}
                    </button>
                  </label>
                  <select id="ws-campaign" class="workspace-select"
                          [ngModel]="workspaceSelectedCampaignId"
                          (ngModelChange)="onCampaignSelected($event)"
                          [disabled]="busy || workspaceBusy">
                    <option *ngFor="let c of workspaceCatalog.campaigns" [ngValue]="c.id">
                      {{ c.name }} ({{ c.gameSystem }})
                    </option>
                  </select>
                  <div class="inside-box" *ngIf="selectedCampaign as camp">
                    <div class="inside-title">What's inside "{{ camp.name }}"</div>
                    <div class="inside-badges">
                      <span class="meta-badge">{{ camp.gameSystem }}</span>
                      <span class="meta-badge">{{ camp.characterCount ?? 0 }} characters</span>
                      <span class="meta-badge">{{ camp.actCount ?? 0 }} story acts</span>
                      <span class="meta-badge">{{ workspaceCatalog.simulations.length }} world sims</span>
                      <span class="meta-badge">{{ workspaceCatalog.hexMaps.length }} hex maps</span>
                      <span class="meta-badge">{{ workspaceCatalog.tacticalBoards.length }} battlemaps</span>
                    </div>
                    <p class="inside-desc" *ngIf="camp.description">{{ camp.description }}</p>
                  </div>
                </div>

                <form *ngIf="showCampaignCreateForm || !workspaceCatalog?.campaigns?.length" class="create-form" (ngSubmit)="submitCreateCampaign()">
                  <div class="form-title">Create New Campaign</div>
                  <p class="form-session-note" *ngIf="!sessionOpen">Submitting will automatically connect your play session and create this campaign.</p>
                  <div class="form-grid">
                    <label class="form-field">
                      <span>Campaign Name *</span>
                      <input type="text" name="campaignName" [(ngModel)]="newCampaignName"
                             placeholder="e.g. Chronicles of Eldermere" maxlength="160" required>
                    </label>
                    <label class="form-field">
                      <span>Game System</span>
                      <select name="campaignSystem" [(ngModel)]="newCampaignSystem">
                        <option value="Pathfinder 1e">Pathfinder 1e</option>
                        <option value="D&D 5e">D&amp;D 5e</option>
                        <option value="Pathfinder 2e">Pathfinder 2e</option>
                        <option value="OSR / B/X">OSR / B/X</option>
                        <option value="Custom">Custom</option>
                      </select>
                    </label>
                    <label class="form-field form-field-full">
                      <span>Premise / Setting</span>
                      <input type="text" name="campaignDesc" [(ngModel)]="newCampaignDescription"
                             placeholder="Short premise, starting region, or tone (optional)" maxlength="400">
                    </label>
                  </div>
                  <div class="form-actions">
                    <button mat-flat-button color="primary" type="submit" class="compact-btn"
                            [disabled]="workspaceBusy || busy || !newCampaignName.trim()">
                      <mat-icon>add_circle_outline</mat-icon>
                      <span>{{ workspaceBusy ? 'Creating…' : 'Create Campaign & Next →' }}</span>
                    </button>
                  </div>
                </form>

                <div class="wizard-nav">
                  <button mat-stroked-button type="button" class="compact-btn" (click)="openWizardStep(1)">← Back</button>
                  <button mat-flat-button color="primary" type="button" class="compact-btn" (click)="openWizardStep(3)" [disabled]="!selectedCampaign && sessionOpen">
                    <span>Next: World &amp; Hex Map →</span>
                  </button>
                </div>
              </div>

              <!-- STEP 3: World Simulation & Hex Region Map -->
              <div class="wizard-body" *ngIf="wizardStep === 3">
                <div class="step-intro">
                  <h3>Step 3 · World Simulation &amp; Hex Region Map</h3>
                  <p>A <strong>World Simulation</strong> drives factions, NPCs, rumors, and weekly story hooks. A <strong>Hex Map</strong> renders your overland region interactively below (biomes, rivers, roads, and settlements).</p>
                </div>

                <div class="workspace-grid" *ngIf="sessionOpen && workspaceCatalog && (workspaceCatalog.simulations.length || workspaceCatalog.hexMaps.length)">
                  <div class="workspace-select-group">
                    <div class="field-label-row">
                      <label for="ws-simulation">World Simulation</label>
                      <button type="button" class="inline-create-link" (click)="step3CreateMode = step3CreateMode === 'simulation' ? null : 'simulation'">+ New Sim</button>
                    </div>
                    <select id="ws-simulation" class="workspace-select"
                            [ngModel]="workspaceSelectedSimulationId"
                            (ngModelChange)="onResourceSelected('simulation', $event)"
                            [disabled]="busy || workspaceBusy">
                      <option [ngValue]="null">None selected</option>
                      <option *ngFor="let s of workspaceCatalog.simulations" [ngValue]="s.id">
                        {{ s.name }} · Wk {{ s.currentWeek }} ({{ s.season }})
                      </option>
                    </select>
                  </div>

                  <div class="workspace-select-group">
                    <div class="field-label-row">
                      <label for="ws-hex-map">Hex Region Map</label>
                      <button type="button" class="inline-create-link" (click)="step3CreateMode = step3CreateMode === 'hex' ? null : 'hex'">+ New Map</button>
                    </div>
                    <select id="ws-hex-map" class="workspace-select"
                            [ngModel]="workspaceSelectedMapId"
                            (ngModelChange)="onResourceSelected('hex', $event)"
                            [disabled]="busy || workspaceBusy">
                      <option [ngValue]="null">None selected</option>
                      <option *ngFor="let m of workspaceCatalog.hexMaps" [ngValue]="m.id">
                        {{ m.title }} ({{ m.width }}×{{ m.height }})
                      </option>
                    </select>
                  </div>
                </div>

                <!-- What's inside selected World Sim & Hex Map -->
                <div class="inside-box" *ngIf="selectedSimulation || selectedHexMap">
                  <div *ngIf="selectedSimulation as sim" class="inside-section">
                    <div class="inside-title">World Simulation: {{ sim.name }}</div>
                    <div class="inside-badges">
                      <span class="meta-badge">Week {{ sim.currentWeek }} · {{ sim.season }}</span>
                      <span class="meta-badge" *ngIf="sim.metrics">{{ sim.metrics.activeAgents }} NPCs/agents</span>
                      <span class="meta-badge" *ngIf="sim.metrics">{{ sim.metrics.activeRumors }} rumors</span>
                      <span class="meta-badge" *ngIf="sim.metrics">{{ sim.metrics.activeSituations }} situations</span>
                      <span class="meta-badge" *ngIf="sim.metrics">{{ sim.metrics.activeSecrets }} secrets</span>
                    </div>
                  </div>
                  <div *ngIf="selectedHexMap as hmap" class="inside-section">
                    <div class="inside-title">Hex Map: {{ hmap.title }} ({{ hmap.width }}×{{ hmap.height }} · {{ hmap.hexCount ?? (hmap.width * hmap.height) }} hexes)</div>
                    <div class="inside-badges">
                      <span class="meta-badge" *ngFor="let t of hmap.terrainBreakdown">
                        <span class="mini-swatch" [style.backgroundColor]="terrainColor(t.terrain)"></span>
                        {{ t.terrain }} ({{ t.count }})
                      </span>
                      <span class="meta-badge meta-badge-accent" *ngFor="let loc of hmap.locationNames">★ {{ loc }}</span>
                    </div>
                  </div>
                </div>

                <div class="submode-bar">
                  <button type="button" class="create-tab" [class.active]="step3CreateMode === 'hex'" (click)="step3CreateMode = step3CreateMode === 'hex' ? null : 'hex'">
                    + Create Hex Map
                  </button>
                  <button type="button" class="create-tab" [class.active]="step3CreateMode === 'simulation'" (click)="step3CreateMode = step3CreateMode === 'simulation' ? null : 'simulation'">
                    + Generate World Simulation
                  </button>
                </div>

                <form *ngIf="step3CreateMode === 'hex'" class="create-form" (ngSubmit)="submitCreateHexMap()">
                  <div class="form-title">Create Interactive Hex Region Map</div>
                  <p class="form-session-note" *ngIf="!sessionOpen">Submitting connects your session, creates a campaign if needed, and renders the hex map live below.</p>
                  <div class="form-grid">
                    <label class="form-field form-field-full" *ngIf="!workspaceSelectedCampaignId">
                      <span>Campaign Name (auto-created if none exists)</span>
                      <input type="text" name="hexFallbackCampaign" [(ngModel)]="fallbackCampaignName"
                             placeholder="Uses your latest campaign, or creates 'My Campaign'" maxlength="160">
                    </label>
                    <label class="form-field">
                      <span>Hex Map Title *</span>
                      <input type="text" name="hexTitle" [(ngModel)]="newHexTitle"
                             placeholder="e.g. Westmarch Frontier" maxlength="160" required>
                    </label>
                    <label class="form-field">
                      <span>Region Biomes</span>
                      <select name="hexStyle" [(ngModel)]="newHexStyle">
                        <option value="frontier">Frontier Region (Plains, Forest, River, Mountains &amp; Haven)</option>
                        <option value="plains">Uniform Plains</option>
                        <option value="forest">Dense Forest</option>
                        <option value="hills">Rolling Hills</option>
                        <option value="mountain">Mountain Range</option>
                        <option value="desert">Desert Wastes</option>
                        <option value="swamp">Swamp &amp; Marsh</option>
                        <option value="water">Coastal / Open Sea</option>
                        <option value="tundra">Frozen Tundra</option>
                      </select>
                    </label>
                    <label class="form-field">
                      <span>Width (hexes)</span>
                      <input type="number" name="hexWidth" min="3" max="40" [(ngModel)]="newHexWidth">
                    </label>
                    <label class="form-field">
                      <span>Height (hexes)</span>
                      <input type="number" name="hexHeight" min="3" max="40" [(ngModel)]="newHexHeight">
                    </label>
                  </div>
                  <div class="form-actions">
                    <button mat-flat-button color="primary" type="submit" class="compact-btn"
                            [disabled]="workspaceBusy || busy || !newHexTitle.trim()">
                      <mat-icon>hexagon</mat-icon>
                      <span>{{ workspaceBusy ? 'Generating…' : 'Create & Render Hex Map' }}</span>
                    </button>
                  </div>
                </form>

                <form *ngIf="step3CreateMode === 'simulation'" class="create-form" (ngSubmit)="submitCreateSimulation()">
                  <div class="form-title">Generate Living World Simulation</div>
                  <p class="form-session-note" *ngIf="!sessionOpen">Submitting connects your session, creates a campaign if needed, and boots your living world simulation.</p>
                  <div class="form-grid">
                    <label class="form-field form-field-full" *ngIf="!workspaceSelectedCampaignId">
                      <span>Campaign Name (auto-created if none exists)</span>
                      <input type="text" name="simFallbackCampaign" [(ngModel)]="fallbackCampaignName"
                             placeholder="Uses your latest campaign, or creates 'My Campaign'" maxlength="160">
                    </label>
                    <label class="form-field">
                      <span>World Simulation Name *</span>
                      <input type="text" name="simName" [(ngModel)]="newSimName"
                             placeholder="e.g. Northern Marches" maxlength="160" required>
                    </label>
                    <label class="form-field">
                      <span>Difficulty</span>
                      <select name="simDifficulty" [(ngModel)]="newSimDifficulty">
                        <option value="Balanced">Balanced</option>
                        <option value="Forgiving">Forgiving</option>
                        <option value="Gritty">Gritty</option>
                        <option value="Brutal">Brutal</option>
                      </select>
                    </label>
                    <label class="form-field form-field-full">
                      <span>World Theme</span>
                      <input type="text" name="simTheme" [(ngModel)]="newSimTheme"
                             placeholder="e.g. Low-magic frontier kingdoms (optional)" maxlength="120">
                    </label>
                    <label class="form-checkbox form-field-full">
                      <input type="checkbox" name="simGenMap" [(ngModel)]="newSimGenerateMap">
                      <span>Also generate a starter Hex Region Map for this world</span>
                    </label>
                  </div>
                  <div class="form-actions">
                    <button mat-flat-button color="primary" type="submit" class="compact-btn"
                            [disabled]="workspaceBusy || busy || !newSimName.trim()">
                      <mat-icon>public</mat-icon>
                      <span>{{ workspaceBusy ? 'Generating…' : 'Create World Simulation' }}</span>
                    </button>
                  </div>
                </form>

                <div class="wizard-nav">
                  <button mat-stroked-button type="button" class="compact-btn" (click)="openWizardStep(2)">← Back</button>
                  <button mat-flat-button color="primary" type="button" class="compact-btn" (click)="openWizardStep(4)">
                    <span>Next: Tactical Battlemap →</span>
                  </button>
                </div>
              </div>

              <!-- STEP 4: Tactical Battlemap -->
              <div class="wizard-body" *ngIf="wizardStep === 4">
                <div class="step-intro">
                  <h3>Step 4 · Tactical Battlemap</h3>
                  <p>A <strong>Tactical Board</strong> is your 5-ft square encounter grid rendered live below — walls, doors, terrain tiles, coordinates, and movable party/enemy tokens with GM move approval.</p>
                </div>

                <div class="selector-block" *ngIf="sessionOpen && workspaceCatalog && workspaceCatalog.tacticalBoards.length">
                  <div class="field-label-row">
                    <label for="ws-board">Existing Tactical Boards ({{ workspaceCatalog.tacticalBoards.length }})</label>
                    <button type="button" class="inline-create-link" (click)="showBoardCreateForm = !showBoardCreateForm">
                      {{ showBoardCreateForm ? 'Hide new form' : '+ Create another' }}
                    </button>
                  </div>
                  <select id="ws-board" class="workspace-select"
                          [ngModel]="workspaceSelectedGridId"
                          (ngModelChange)="onResourceSelected('tactical', $event)"
                          [disabled]="busy || workspaceBusy">
                    <option [ngValue]="null">None selected</option>
                    <option *ngFor="let b of workspaceCatalog.tacticalBoards" [ngValue]="b.id">
                      {{ b.name }} ({{ b.width }}×{{ b.height }})
                    </option>
                  </select>
                  <div class="inside-box" *ngIf="selectedTacticalBoard as board">
                    <div class="inside-title">What's inside "{{ board.name }}"</div>
                    <div class="inside-badges">
                      <span class="meta-badge">{{ board.width }}×{{ board.height }} · 5-ft {{ board.gridType }} grid</span>
                      <span class="meta-badge" *ngIf="board.preset">Layout: {{ board.preset }}</span>
                      <span class="meta-badge">{{ board.entityCount ?? 0 }} tokens</span>
                      <span class="meta-badge meta-badge-accent" *ngFor="let tok of board.entityNames">{{ tok }}</span>
                    </div>
                  </div>
                </div>

                <form *ngIf="showBoardCreateForm || !workspaceCatalog?.tacticalBoards?.length" class="create-form" (ngSubmit)="submitCreateTacticalBoard()">
                  <div class="form-title">Create Tactical Battlemap</div>
                  <p class="form-session-note" *ngIf="!sessionOpen">Submitting connects your session, creates a campaign if needed, and renders your tactical grid live below.</p>
                  <div class="form-grid">
                    <label class="form-field form-field-full" *ngIf="!workspaceSelectedCampaignId">
                      <span>Campaign Name (auto-created if none exists)</span>
                      <input type="text" name="boardFallbackCampaign" [(ngModel)]="fallbackCampaignName"
                             placeholder="Uses your latest campaign, or creates 'My Campaign'" maxlength="160">
                    </label>
                    <label class="form-field">
                      <span>Battlemap Name *</span>
                      <input type="text" name="boardName" [(ngModel)]="newBoardName"
                             placeholder="e.g. Sunken Crypt Entrance" maxlength="160" required>
                    </label>
                    <label class="form-field">
                      <span>Layout Preset</span>
                      <select name="boardPreset" [(ngModel)]="newBoardPreset">
                        <option value="dungeon_chamber">Dungeon Chamber (walled + north/south doors)</option>
                        <option value="pillared_hall">Pillared Hall (stone columns + cover)</option>
                        <option value="tavern">Tavern Room (common room + bar counter)</option>
                        <option value="open_field">Open Field (clear encounter clearing)</option>
                      </select>
                    </label>
                    <label class="form-field">
                      <span>Width (5-ft squares)</span>
                      <input type="number" name="boardWidth" min="4" max="40" [(ngModel)]="newBoardWidth">
                    </label>
                    <label class="form-field">
                      <span>Height (5-ft squares)</span>
                      <input type="number" name="boardHeight" min="4" max="40" [(ngModel)]="newBoardHeight">
                    </label>
                  </div>
                  <div class="preset-schematic" aria-hidden="true">
                    <span class="schematic-label">Layout blueprint:</span>
                    <pre class="schematic-grid">{{ boardPresetSchematic }}</pre>
                  </div>
                  <div class="form-actions">
                    <button mat-flat-button color="primary" type="submit" class="compact-btn"
                            [disabled]="workspaceBusy || busy || !newBoardName.trim()">
                      <mat-icon>grid_on</mat-icon>
                      <span>{{ workspaceBusy ? 'Creating…' : 'Create & Render Tactical Board' }}</span>
                    </button>
                  </div>
                </form>

                <div class="wizard-nav">
                  <button mat-stroked-button type="button" class="compact-btn" (click)="openWizardStep(3)">← Back</button>
                  <button mat-flat-button color="primary" type="button" class="compact-btn" (click)="finishWizard()">
                    <mat-icon>check_circle</mat-icon>
                    <span>Done · Focus on Play Panels</span>
                  </button>
                </div>
              </div>
            </div>
          </div>

          <fieldset *ngIf="customScopeFields.length && !isElthoria" class="scope-card" [disabled]="!sessionOpen || busy">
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

    .model-pill {
      display: inline-flex;
      align-items: center;
      gap: 5px;
      max-width: 240px;
      padding: 3px 10px;
      border-radius: var(--radius-full, 9999px);
      background: var(--status-info-bg);
      border: 1px solid var(--status-info-border);
      color: var(--status-info-text);
      font-family: var(--font-family-monospace, monospace);
      font-size: 0.74rem;
      font-weight: 500;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .model-pill mat-icon {
      font-size: 14px;
      width: 14px;
      height: 14px;
      flex-shrink: 0;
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

    /* Play Workspace Selector & Creation Forms */
    .workspace-card {
      padding: 12px 14px;
      border: 1px solid var(--border-color);
      border-radius: var(--radius-lg, 12px);
      background: var(--bg-surface);
      box-shadow: var(--shadow-sm);
      display: flex;
      flex-direction: column;
      gap: 10px;
    }

    .workspace-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
      flex-wrap: wrap;
    }

    .workspace-title {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      font-size: 0.88rem;
      font-weight: 600;
      color: var(--text-primary);
    }

    .workspace-pill {
      font-size: 0.72rem;
      font-weight: 500;
      padding: 2px 8px;
      border-radius: var(--radius-full, 9999px);
      background: var(--status-neutral-bg);
      border: 1px solid var(--border-color);
      color: var(--text-secondary);
    }

    .workspace-header-actions {
      display: inline-flex;
      align-items: center;
      gap: 4px;
    }

    .tiny-icon-btn {
      width: 30px !important;
      height: 30px !important;
      padding: 3px !important;
      line-height: 24px !important;
      color: var(--text-secondary);
    }

    .workspace-hint {
      margin: 0;
      font-size: 0.8rem;
      color: var(--text-secondary);
    }

    .workspace-quick-links {
      display: flex;
      flex-direction: column;
      gap: 8px;
    }

    .quick-link-row {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
    }

    .form-session-note {
      margin: 0;
      font-size: 0.76rem;
      color: var(--text-secondary);
    }

    .workspace-error {
      margin: 0;
      padding: 6px 10px;
      border-radius: var(--radius-md, 8px);
      background: var(--status-error-bg);
      border: 1px solid var(--status-error-border);
      color: var(--status-error-text);
      font-size: 0.8rem;
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
    }

    .workspace-error-actions {
      display: inline-flex;
      align-items: center;
      gap: 8px;
    }

    .workspace-empty {
      padding: 10px 12px;
      border-radius: var(--radius-md, 8px);
      background: var(--status-info-bg);
      border: 1px solid var(--status-info-border);
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 10px;
    }

    .workspace-empty p {
      margin: 0;
      font-size: 0.82rem;
      color: var(--text-primary);
      flex: 1 1 220px;
    }

    .workspace-grid {
      display: grid;
      grid-template-columns: repeat(2, minmax(0, 1fr));
      gap: 8px 10px;
    }

    @media (max-width: 640px) {
      .workspace-grid {
        grid-template-columns: minmax(0, 1fr);
      }
    }

    .workspace-select-group {
      display: flex;
      flex-direction: column;
      gap: 4px;
      min-width: 0;
    }

    .field-label-row {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 6px;
      font-size: 0.74rem;
      font-weight: 600;
      color: var(--text-secondary);
    }

    .inline-create-link {
      border: none;
      background: transparent;
      padding: 0 4px;
      color: var(--color-primary);
      font-size: 0.73rem;
      font-weight: 600;
      cursor: pointer;
      border-radius: 4px;
    }

    .inline-create-link:hover:not(:disabled) {
      background: var(--bg-surface-hover);
      text-decoration: underline;
    }

    .inline-create-link:disabled {
      opacity: 0.45;
      cursor: not-allowed;
    }

    .workspace-select {
      width: 100%;
      height: 34px;
      padding: 0 8px;
      border-radius: var(--radius-md, 8px);
      border: 1px solid var(--border-color);
      background: var(--bg-surface-elevated);
      color: var(--text-primary);
      font-size: 0.82rem;
      font-family: inherit;
      outline: none;
      transition: border-color var(--transition-fast);
    }

    .workspace-select:focus {
      border-color: var(--color-primary);
    }

    .create-drawer {
      border-top: 1px solid var(--border-color);
      padding-top: 10px;
      display: flex;
      flex-direction: column;
      gap: 10px;
    }

    .create-tabs {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
    }

    .create-tab {
      border: 1px solid var(--border-color);
      border-radius: var(--radius-full, 9999px);
      background: var(--bg-surface-elevated);
      color: var(--text-secondary);
      padding: 4px 11px;
      font-size: 0.76rem;
      font-weight: 600;
      font-family: inherit;
      cursor: pointer;
      transition: background-color var(--transition-fast), border-color var(--transition-fast), color var(--transition-fast);
    }

    .create-tab.active {
      background: var(--color-primary);
      border-color: var(--color-primary);
      color: var(--text-inverse, #fff);
    }

    .create-tab:disabled {
      opacity: 0.45;
      cursor: not-allowed;
    }

    .create-form {
      display: flex;
      flex-direction: column;
      gap: 10px;
      padding: 10px 12px;
      border-radius: var(--radius-md, 8px);
      background: var(--bg-body);
      border: 1px solid var(--border-color);
    }

    .form-grid {
      display: grid;
      grid-template-columns: repeat(2, minmax(0, 1fr));
      gap: 8px 10px;
    }

    .form-field {
      display: flex;
      flex-direction: column;
      gap: 4px;
      font-size: 0.74rem;
      font-weight: 600;
      color: var(--text-secondary);
      min-width: 0;
    }

    .form-field-wide {
      grid-column: span 1;
    }

    .form-field-full {
      grid-column: 1 / -1;
    }

    .form-field input,
    .form-field select {
      width: 100%;
      box-sizing: border-box;
      height: 32px;
      padding: 0 9px;
      border-radius: var(--radius-md, 8px);
      border: 1px solid var(--border-color);
      background: var(--bg-surface);
      color: var(--text-primary);
      font-size: 0.82rem;
      font-family: inherit;
      outline: none;
    }

    .form-field input:focus,
    .form-field select:focus {
      border-color: var(--color-primary);
    }

    .form-checkbox {
      display: inline-flex;
      align-items: center;
      gap: 8px;
      font-size: 0.8rem;
      font-weight: 500;
      color: var(--text-primary);
      cursor: pointer;
    }

    .form-checkbox input {
      accent-color: var(--color-primary);
      width: 15px;
      height: 15px;
    }

    .form-actions {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px;
    }

    /* Setup & Play Wizard */
    .play-summary-bar {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
    }

    .summary-chip {
      display: inline-flex;
      align-items: center;
      gap: 5px;
      padding: 4px 10px;
      border-radius: var(--radius-full, 9999px);
      border: 1px solid var(--border-color);
      background: var(--bg-surface-elevated);
      color: var(--text-secondary);
      font-size: 0.76rem;
      font-weight: 500;
      font-family: inherit;
      cursor: pointer;
      transition: border-color var(--transition-fast), color var(--transition-fast);
    }

    .summary-chip mat-icon {
      font-size: 15px;
      width: 15px;
      height: 15px;
    }

    .summary-chip.filled {
      border-color: var(--status-info-border);
      background: var(--status-info-bg);
      color: var(--text-primary);
      font-weight: 600;
    }

    .summary-chip:hover {
      border-color: var(--color-primary);
      color: var(--color-primary);
    }

    .wizard-shell {
      display: flex;
      flex-direction: column;
      gap: 10px;
      border-top: 1px solid var(--border-color);
      padding-top: 10px;
    }

    .wizard-stepper {
      list-style: none;
      margin: 0;
      padding: 0;
      display: grid;
      grid-template-columns: repeat(4, minmax(0, 1fr));
      gap: 6px;
    }

    @media (max-width: 640px) {
      .wizard-stepper {
        grid-template-columns: repeat(2, minmax(0, 1fr));
      }
    }

    .stepper-item {
      margin: 0;
    }

    .stepper-btn {
      width: 100%;
      display: flex;
      align-items: center;
      gap: 6px;
      padding: 6px 8px;
      border-radius: var(--radius-md, 8px);
      border: 1px solid var(--border-color);
      background: var(--bg-surface-elevated);
      color: var(--text-secondary);
      font-family: inherit;
      font-size: 0.76rem;
      font-weight: 600;
      cursor: pointer;
      transition: all var(--transition-fast);
    }

    .stepper-btn:hover {
      border-color: var(--color-primary);
      color: var(--text-primary);
    }

    .stepper-btn.active {
      border-color: var(--color-primary);
      background: var(--color-primary);
      color: var(--text-inverse, #fff);
    }

    .stepper-btn.done:not(.active) {
      border-color: var(--status-success-border, rgba(34, 197, 94, 0.35));
      background: var(--status-success-bg, rgba(34, 197, 94, 0.1));
      color: var(--text-primary);
    }

    .step-num {
      display: inline-flex;
      align-items: center;
      justify-content: center;
      width: 18px;
      height: 18px;
      border-radius: 50%;
      font-size: 0.7rem;
      font-weight: 700;
      background: rgba(128, 128, 128, 0.2);
      flex-shrink: 0;
    }

    .stepper-btn.active .step-num {
      background: rgba(255, 255, 255, 0.25);
    }

    .step-label {
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .wizard-body {
      display: flex;
      flex-direction: column;
      gap: 10px;
    }

    .step-intro h3 {
      margin: 0 0 3px;
      font-size: 0.9rem;
      font-weight: 600;
      color: var(--text-primary);
    }

    .step-intro p {
      margin: 0;
      font-size: 0.79rem;
      line-height: 1.45;
      color: var(--text-secondary);
    }

    .selector-block {
      display: flex;
      flex-direction: column;
      gap: 6px;
    }

    .inside-box {
      padding: 8px 10px;
      border-radius: var(--radius-md, 8px);
      background: var(--bg-body);
      border: 1px solid var(--border-color);
      display: flex;
      flex-direction: column;
      gap: 6px;
    }

    .inside-section {
      display: flex;
      flex-direction: column;
      gap: 4px;
    }

    .inside-title {
      font-size: 0.74rem;
      font-weight: 700;
      color: var(--text-secondary);
      text-transform: uppercase;
      letter-spacing: 0.03em;
    }

    .inside-row {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
      font-size: 0.8rem;
    }

    .inside-label {
      color: var(--text-secondary);
    }

    .inside-value {
      font-weight: 600;
      color: var(--text-primary);
    }

    .inside-value.ok {
      color: var(--status-success-text, #16a34a);
    }

    .inside-badges {
      display: flex;
      flex-wrap: wrap;
      gap: 5px;
    }

    .meta-badge {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      padding: 2px 7px;
      border-radius: var(--radius-full, 9999px);
      background: var(--bg-surface);
      border: 1px solid var(--border-color);
      font-size: 0.73rem;
      color: var(--text-primary);
    }

    .meta-badge-accent {
      border-color: var(--status-info-border);
      background: var(--status-info-bg);
      color: var(--color-primary);
      font-weight: 600;
    }

    .mini-swatch {
      width: 9px;
      height: 9px;
      border-radius: 2px;
      border: 1px solid rgba(0, 0, 0, 0.25);
    }

    .inside-desc {
      margin: 0;
      font-size: 0.78rem;
      color: var(--text-secondary);
    }

    .form-title {
      font-size: 0.8rem;
      font-weight: 700;
      color: var(--text-primary);
    }

    .submode-bar {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
    }

    .wizard-actions,
    .wizard-nav {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
    }

    .wizard-actions {
      justify-content: flex-start;
    }

    .preset-schematic {
      display: flex;
      align-items: flex-start;
      gap: 10px;
      padding: 6px 8px;
      border-radius: var(--radius-sm, 6px);
      background: var(--bg-surface);
      border: 1px dashed var(--border-color);
    }

    .schematic-label {
      font-size: 0.72rem;
      font-weight: 600;
      color: var(--text-secondary);
      white-space: nowrap;
    }

    .schematic-grid {
      margin: 0;
      font-family: var(--font-family-monospace, monospace);
      font-size: 0.7rem;
      line-height: 1.1;
      color: var(--text-primary);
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
  @ViewChild('workspaceCard') workspaceCard?: ElementRef<HTMLElement>;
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

  // Elthoria Play Workspace discovery & creation forms
  workspaceCatalog: WorkspaceCatalog | null = null;
  workspaceLoading = false;
  workspaceBusy = false;
  workspaceError = '';
  workspaceSelectedCampaignId: number | null = null;
  workspaceSelectedSimulationId: number | null = null;
  workspaceSelectedGridId: number | null = null;
  workspaceSelectedMapId: number | null = null;
  activeCreateForm: CreateFormKind = null;
  wizardExpanded = true;
  wizardStep: WizardStep = 1;
  showCampaignCreateForm = false;
  step3CreateMode: 'hex' | 'simulation' | null = 'hex';
  showBoardCreateForm = false;

  newCampaignName = '';
  newCampaignSystem = 'Pathfinder 1e';
  newCampaignDescription = '';
  fallbackCampaignName = '';
  newSimName = '';
  newSimDifficulty = 'Balanced';
  newSimTheme = '';
  newSimGenerateMap = true;
  newBoardName = '';
  newBoardPreset = 'dungeon_chamber';
  newBoardWidth = 12;
  newBoardHeight = 10;
  newHexTitle = '';
  newHexStyle = 'frontier';
  newHexWidth = 10;
  newHexHeight = 8;
  private workspaceRead = 0;

  get isElthoria(): boolean { return this.profile?.productId === 'elthoria-play'; }
  get subtitle(): string { return this.profile?.ui?.subtitle ?? (this.isElthoria ? 'trusted-local GM play' : 'trusted-local workspace'); }
  get sessionLabel(): string { return this.profile?.ui?.sessionLabel ?? (this.isElthoria ? 'play session' : 'session'); }
  get approvalsLabel(): string { return this.profile?.ui?.approvalsLabel ?? (this.isElthoria ? 'GM content approvals' : 'Content approvals'); }
  get panelProtocol(): string { return this.profile?.ui?.panelProtocol ?? (this.isElthoria ? ELTHORIA_PROTOCOL : DEFAULT_PROTOCOL); }
  get panelTitle(): string { return this.profile?.ui?.panelTitle ?? (this.isElthoria ? 'Elthoria board and reasoning' : `${this.profile?.title ?? 'Product'} panels`); }
  get customScopeFields() { return this.profile?.ui?.scopeFields ?? []; }
  get isDarkTheme(): boolean { return this.theme?.isDark ?? true; }
  toggleTheme(): void { this.theme?.toggle(); }
  activeRoute: ProductActiveRoute | null = null;
  get activeLocalModel(): string | null {
    return this.activeRoute?.local && this.activeRoute.model ? this.activeRoute.model : null;
  }

  private generation = 0;
  private operation = 0;
  private destroyed = false;
  private selectedScope: PlayScope | null = null;
  private refreshPending = false;
  private readonly receive = (event: MessageEvent) => this.receivePanel(event);
  constructor(private readonly context: ProductChatContextService, private readonly http: HttpClient,
    private readonly sanitizer: DomSanitizer, @Optional() private readonly dialog?: MatDialog,
    @Optional() private readonly theme?: ThemeService) {}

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
          activeLocalModel: this.activeLocalModel
        }
      }
    );
    ref.afterClosed().subscribe(result => {
      if (this.destroyed || !result) return;
      if (result.action === 'use-local' && result.modelId) {
        void this.applyLocalModelSelection(result.modelId);
      } else if (result.action === 'use-cloud') {
        void this.applyLocalModelSelection('');
      }
    });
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
      // The managed product descriptor (installed policy) owns the user-facing
      // product name; the shell fallback title is replaced as soon as it loads.
      document.title = profile.title;
      this.profile = profile;
      this.activeRoute = profile.activeRoute ?? null;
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
      if (this.current(operation) && this.isElthoria && this.runtimeId) {
        await this.loadWorkspaceCatalog(this.workspaceSelectedCampaignId, true);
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
    this.workspaceCatalog = null; this.workspaceError = ''; this.activeCreateForm = null; ++this.workspaceRead;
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
      if (this.isElthoria) {
        await this.loadWorkspaceCatalog(this.workspaceSelectedCampaignId, firstConnection);
      }
      this.post(firstConnection ? 'attach' : 'refresh'); this.refreshPending = false;
    } catch { if (this.current(operation)) this.error = 'Refresh is unavailable or busy. Confirmed state was not replaced.'; }
    finally { if (this.current(operation)) this.busy = false; }
  }

  private workspaceDomainUrl(path: string): string {
    return `${this.profile!.domainBaseUrl}/${this.runtimeId}${path}`;
  }

  get selectedCampaign(): WorkspaceCampaignItem | null {
    return this.workspaceCatalog?.campaigns.find(c => c.id === this.workspaceSelectedCampaignId) ?? null;
  }
  get selectedSimulation(): WorkspaceSimulationItem | null {
    return this.workspaceCatalog?.simulations.find(s => s.id === this.workspaceSelectedSimulationId) ?? null;
  }
  get selectedTacticalBoard(): WorkspaceBoardItem | null {
    return this.workspaceCatalog?.tacticalBoards.find(b => b.id === this.workspaceSelectedGridId) ?? null;
  }
  get selectedHexMap(): WorkspaceHexMapItem | null {
    return this.workspaceCatalog?.hexMaps.find(m => m.id === this.workspaceSelectedMapId) ?? null;
  }
  get recommendedWizardStep(): WizardStep {
    if (!this.sessionOpen) return 1;
    if (!this.selectedCampaign) return 2;
    if (!this.selectedHexMap && !this.selectedSimulation) return 3;
    return 4;
  }
  get boardPresetSchematic(): string {
    switch (this.newBoardPreset) {
      case 'pillared_hall':
        return '###+###\n#.P...#\n#.#.#.#\n#.....#\n###+###';
      case 'tavern':
        return '#######\n#.P...#\n#.###.#\n#.....#\n###+###';
      case 'open_field':
        return '.......\n..P....\n.......\n.......';
      default:
        return '###+###\n#.P...#\n#.....#\n#.....#\n###+###';
    }
  }
  terrainColor(terrain: string): string {
    const palette: Record<string, string> = {
      plains: '#90ee90', forest: '#228b22', mountain: '#696969', hills: '#8b7355',
      desert: '#f4a460', swamp: '#556b2f', water: '#4682b4', river: '#87ceeb',
      tundra: '#e0ffff', jungle: '#006400', city: '#808080', village: '#d2b48c',
      ruins: '#696969', dungeon: '#2f4f4f', special: '#ff69b4', road: '#a9a9a9'
    };
    return palette[terrain?.toLowerCase()] ?? '#94a3b8';
  }
  toggleWizard(): void {
    this.wizardExpanded = !this.wizardExpanded;
    if (this.wizardExpanded) {
      this.wizardStep = this.recommendedWizardStep;
    }
  }
  openWizardStep(step: WizardStep): void {
    this.workspaceError = '';
    this.wizardExpanded = true;
    this.wizardStep = step;
    if (this.workspaceCard?.nativeElement) {
      this.workspaceCard.nativeElement.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
    }
  }
  async connectAndAdvance(): Promise<void> {
    if (!this.sessionOpen) {
      await this.openSession();
    }
    if (this.sessionOpen) {
      this.openWizardStep(2);
    }
  }
  finishWizard(): void {
    this.wizardExpanded = false;
    this.showCampaignCreateForm = false;
    this.step3CreateMode = null;
    this.showBoardCreateForm = false;
    if (this.workspaceSelectedCampaignId) {
      this.attachPanels();
    }
  }

  toggleCreateDrawer(kind: CreateFormKind): void {
    this.workspaceError = '';
    this.activeCreateForm = kind;
    if (kind) this.openCreateForm(kind);
  }

  openCreateForm(kind: CreateFormKind): void {
    this.workspaceError = '';
    this.activeCreateForm = kind;
    if (kind === 'campaign') {
      this.showCampaignCreateForm = true;
      this.openWizardStep(2);
    } else if (kind === 'simulation') {
      this.step3CreateMode = 'simulation';
      this.openWizardStep(3);
    } else if (kind === 'hex') {
      this.step3CreateMode = 'hex';
      this.openWizardStep(3);
    } else if (kind === 'tactical') {
      this.showBoardCreateForm = true;
      this.openWizardStep(4);
    }
  }

  async loadWorkspaceCatalog(requestedCampaignId: number | null, autoAttach: boolean): Promise<void> {
    if (this.destroyed || !this.sessionOpen || !this.profile || !this.runtimeId || !this.isElthoria) return;
    const read = ++this.workspaceRead;
    this.workspaceLoading = true;
    this.workspaceError = '';
    try {
      const qs = requestedCampaignId && requestedCampaignId > 0 ? `?campaignId=${encodeURIComponent(String(requestedCampaignId))}` : '';
      const raw = await firstValueFrom(this.http.get<Record<string, unknown>>(this.workspaceDomainUrl(`/api/play-workspace/catalog${qs}`)));
      if (this.destroyed || !this.sessionOpen || read !== this.workspaceRead) return;
      if (!raw || !Array.isArray(raw['campaigns'])) return;

      const catalog: WorkspaceCatalog = {
        selectedCampaignId: typeof raw['selectedCampaignId'] === 'number' ? raw['selectedCampaignId'] : null,
        campaigns: raw['campaigns'] as WorkspaceCampaignItem[],
        simulations: Array.isArray(raw['simulations']) ? raw['simulations'] as WorkspaceSimulationItem[] : [],
        tacticalBoards: Array.isArray(raw['tacticalBoards']) ? raw['tacticalBoards'] as WorkspaceBoardItem[] : [],
        hexMaps: Array.isArray(raw['hexMaps']) ? raw['hexMaps'] as WorkspaceHexMapItem[] : []
      };
      this.workspaceCatalog = catalog;

      const prevCampaign = this.workspaceSelectedCampaignId;
      const nextCampaign = catalog.selectedCampaignId;
      const campaignChanged = prevCampaign !== nextCampaign;
      this.workspaceSelectedCampaignId = nextCampaign;

      const simIds = new Set(catalog.simulations.map(s => s.id));
      const boardIds = new Set(catalog.tacticalBoards.map(b => b.id));
      const mapIds = new Set(catalog.hexMaps.map(m => m.id));

      if (campaignChanged || !this.workspaceSelectedSimulationId || !simIds.has(this.workspaceSelectedSimulationId)) {
        const primary = catalog.simulations.find(s => s.primary) ?? catalog.simulations[0];
        this.workspaceSelectedSimulationId = primary ? primary.id : null;
      }
      if (campaignChanged || !this.workspaceSelectedGridId || !boardIds.has(this.workspaceSelectedGridId)) {
        this.workspaceSelectedGridId = catalog.tacticalBoards[0]?.id ?? null;
      }
      if (campaignChanged || !this.workspaceSelectedMapId || !mapIds.has(this.workspaceSelectedMapId)) {
        const simLinkedMap = catalog.simulations.find(s => s.id === this.workspaceSelectedSimulationId)?.mapEntityId;
        this.workspaceSelectedMapId = (simLinkedMap && mapIds.has(simLinkedMap))
          ? simLinkedMap
          : (catalog.hexMaps[0]?.id ?? null);
      }

      if (!catalog.campaigns.length) {
        this.wizardExpanded = true;
        this.wizardStep = 2;
        this.showCampaignCreateForm = true;
      } else if (this.wizardStep === 1) {
        if (this.workspaceSelectedMapId || this.workspaceSelectedGridId) {
          this.wizardExpanded = false;
        } else {
          this.wizardStep = 3;
        }
      }

      this.syncScopeFromWorkspace(autoAttach || campaignChanged);
    } catch {
      if (!this.destroyed && read === this.workspaceRead) {
        this.workspaceError = 'Could not load workspace catalog. Click refresh after the runtime finishes starting.';
      }
    } finally {
      if (!this.destroyed && read === this.workspaceRead) {
        this.workspaceLoading = false;
      }
    }
  }

  onCampaignSelected(campaignId: number | null): void {
    this.workspaceSelectedCampaignId = campaignId;
    this.workspaceSelectedSimulationId = null;
    this.workspaceSelectedGridId = null;
    this.workspaceSelectedMapId = null;
    void this.loadWorkspaceCatalog(campaignId, true);
  }

  onResourceSelected(kind: 'simulation' | 'tactical' | 'hex', value: number | null): void {
    if (kind === 'simulation') this.workspaceSelectedSimulationId = value;
    else if (kind === 'tactical') this.workspaceSelectedGridId = value;
    else if (kind === 'hex') this.workspaceSelectedMapId = value;
    this.syncScopeFromWorkspace(true);
  }

  private syncScopeFromWorkspace(attach: boolean): void {
    this.campaignId = this.workspaceSelectedCampaignId;
    this.simulationId = this.workspaceSelectedSimulationId;
    this.savedGridId = this.workspaceSelectedGridId;
    this.customScope = {
      campaignId: this.workspaceSelectedCampaignId,
      simulationId: this.workspaceSelectedSimulationId,
      savedGridId: this.workspaceSelectedGridId,
      mapId: this.workspaceSelectedMapId
    };
    if (attach && this.workspaceSelectedCampaignId) {
      this.attachPanels();
    }
  }

  private async ensureWorkspaceReady(needCampaign: boolean): Promise<number | null> {
    if (!this.sessionOpen || !this.runtimeId) {
      await this.openSession();
      if (!this.sessionOpen || !this.runtimeId) {
        this.workspaceError = 'Connect a Local Model or sign in to an AI Provider first so your Elthoria play session can start.';
        return null;
      }
    }
    if (!needCampaign) return this.workspaceSelectedCampaignId ?? 0;
    if (!this.workspaceSelectedCampaignId && !this.workspaceCatalog) {
      await this.loadWorkspaceCatalog(null, false);
    }
    if (this.workspaceSelectedCampaignId) return this.workspaceSelectedCampaignId;

    const autoName = this.fallbackCampaignName.trim() || this.newCampaignName.trim() || 'My Campaign';
    const created = await firstValueFrom(this.http.post<Record<string, unknown>>(
      this.workspaceDomainUrl('/api/play-workspace/campaigns'),
      { name: autoName, gameSystem: this.newCampaignSystem || 'Pathfinder 1e', description: '' }
    ));
    const id = typeof created?.['id'] === 'number' ? created['id'] : null;
    if (!id) {
      this.workspaceError = 'Could not create a campaign for this workspace.';
      return null;
    }
    this.fallbackCampaignName = '';
    this.workspaceSelectedCampaignId = id;
    return id;
  }

  async submitCreateCampaign(): Promise<void> {
    const name = this.newCampaignName.trim();
    if (!name || this.workspaceBusy) return;
    this.workspaceBusy = true;
    this.workspaceError = '';
    try {
      const ready = await this.ensureWorkspaceReady(false);
      if (ready === null) return;
      const created = await firstValueFrom(this.http.post<Record<string, unknown>>(
        this.workspaceDomainUrl('/api/play-workspace/campaigns'),
        { name, gameSystem: this.newCampaignSystem, description: this.newCampaignDescription.trim() }
      ));
      const id = typeof created?.['id'] === 'number' ? created['id'] : null;
      this.newCampaignName = '';
      this.newCampaignDescription = '';
      this.activeCreateForm = null;
      this.showCampaignCreateForm = false;
      this.workspaceSelectedCampaignId = id;
      this.workspaceSelectedSimulationId = null;
      this.workspaceSelectedGridId = null;
      this.workspaceSelectedMapId = null;
      await this.loadWorkspaceCatalog(id, true);
      this.wizardExpanded = true;
      this.wizardStep = 3;
      this.step3CreateMode = 'hex';
    } catch (err: any) {
      this.workspaceError = err?.error?.message || 'Failed to create campaign.';
    } finally {
      this.workspaceBusy = false;
    }
  }

  async submitCreateSimulation(): Promise<void> {
    const name = this.newSimName.trim();
    if (!name || this.workspaceBusy) return;
    this.workspaceBusy = true;
    this.workspaceError = '';
    try {
      const campaignId = await this.ensureWorkspaceReady(true);
      if (!campaignId) return;
      const created = await firstValueFrom(this.http.post<Record<string, unknown>>(
        this.workspaceDomainUrl('/api/play-workspace/simulations'),
        {
          campaignId,
          name,
          difficultyPreset: this.newSimDifficulty,
          worldTheme: this.newSimTheme.trim(),
          generateWorldMap: this.newSimGenerateMap
        }
      ));
      const simId = typeof created?.['id'] === 'number' ? created['id'] : null;
      const mapId = typeof created?.['mapEntityId'] === 'number' ? created['mapEntityId'] : null;
      this.newSimName = '';
      this.newSimTheme = '';
      this.activeCreateForm = null;
      this.step3CreateMode = null;
      if (simId) this.workspaceSelectedSimulationId = simId;
      if (mapId) this.workspaceSelectedMapId = mapId;
      await this.loadWorkspaceCatalog(campaignId, true);
    } catch (err: any) {
      this.workspaceError = err?.error?.message || 'Failed to create world simulation.';
    } finally {
      this.workspaceBusy = false;
    }
  }

  async submitCreateTacticalBoard(): Promise<void> {
    const name = this.newBoardName.trim();
    if (!name || this.workspaceBusy) return;
    this.workspaceBusy = true;
    this.workspaceError = '';
    try {
      const campaignId = await this.ensureWorkspaceReady(true);
      if (!campaignId) return;
      const created = await firstValueFrom(this.http.post<Record<string, unknown>>(
        this.workspaceDomainUrl('/api/play-workspace/tactical-boards'),
        {
          campaignId,
          name,
          preset: this.newBoardPreset,
          width: Number(this.newBoardWidth) || 12,
          height: Number(this.newBoardHeight) || 10
        }
      ));
      const boardId = typeof created?.['id'] === 'number' ? created['id'] : null;
      this.newBoardName = '';
      this.activeCreateForm = null;
      this.showBoardCreateForm = false;
      if (boardId) this.workspaceSelectedGridId = boardId;
      await this.loadWorkspaceCatalog(campaignId, true);
      this.wizardExpanded = false;
    } catch (err: any) {
      this.workspaceError = err?.error?.message || 'Failed to create tactical board.';
    } finally {
      this.workspaceBusy = false;
    }
  }

  async submitCreateHexMap(): Promise<void> {
    const title = this.newHexTitle.trim();
    if (!title || this.workspaceBusy) return;
    this.workspaceBusy = true;
    this.workspaceError = '';
    try {
      const campaignId = await this.ensureWorkspaceReady(true);
      if (!campaignId) return;
      const isFrontier = this.newHexStyle === 'frontier';
      const created = await firstValueFrom(this.http.post<Record<string, unknown>>(
        this.workspaceDomainUrl('/api/play-workspace/hex-maps'),
        {
          campaignId,
          title,
          preset: isFrontier ? 'frontier' : 'uniform',
          defaultTerrain: isFrontier ? 'plains' : this.newHexStyle,
          width: Number(this.newHexWidth) || 10,
          height: Number(this.newHexHeight) || 8
        }
      ));
      const mapId = typeof created?.['id'] === 'number' ? created['id'] : null;
      this.newHexTitle = '';
      this.activeCreateForm = null;
      this.step3CreateMode = null;
      if (mapId) this.workspaceSelectedMapId = mapId;
      await this.loadWorkspaceCatalog(campaignId, true);
    } catch (err: any) {
      this.workspaceError = err?.error?.message || 'Failed to create hex map.';
    } finally {
      this.workspaceBusy = false;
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
    if (message.type === 'open-create' && Object.keys(message).length === 3
      && ['campaign', 'simulation', 'tactical', 'hex'].includes(message.kind)) {
      this.openCreateForm(message.kind as CreateFormKind); return;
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

import { Component, EventEmitter, Input, OnChanges, Output, SimpleChanges, ViewChild } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { firstValueFrom } from 'rxjs';
import {
  Grid,
  GridDisplayComponent,
  GridService,
  HexCampaignMap,
  HexClickEvent,
  HexGridComponent,
  HexGridService
} from '@elthoria/map-ui';
import { ElthoriaRuntimeApiService } from './elthoria-runtime-api.service';

interface GameSummary {
  id: number;
  name: string;
  description?: string;
}

interface SavedGridSummary {
  id: number;
  name: string;
  description?: string;
  width?: number;
  height?: number;
  gridType?: string;
  campaign?: string;
  boardRevision?: string;
}

/**
 * Native Angular host for the real Elthoria visual map & tactical play surface
 * components imported directly from @elthoria/map-ui (elthoria-harness).
 * Zero iframes, zero cross-origin, zero plain-text substitutes.
 */
@Component({
  selector: 'app-elthoria-play-surface',
  standalone: false,
  template: `
    <div class="elthoria-play-surface" [class.vtt-light]="!darkTheme">
      <div class="surface-detached" *ngIf="!sessionOpen || !runtimeId">
        <div class="detached-card">
          <div class="detached-emblem" aria-hidden="true">
            <mat-icon class="detached-icon">explore</mat-icon>
          </div>
          <span class="detached-kicker">Pathfinder 1e Virtual Tabletop</span>
          <h3>Cartographer's War Table</h3>
          <p>
            Open your play session to unfurl the living Elthoria Hex World Atlas
            (procedural realms, hex editor, factions, POIs) and the Tactical Battlemap
            (square &amp; hex grids, draggable tokens, fog shroud, lighting &amp; room tooltips).
          </p>
          <div class="detached-feature-pills">
            <span><mat-icon>hexagon</mat-icon> Hex World Atlas</span>
            <span><mat-icon>grid_on</mat-icon> 5-ft Tactical Grid</span>
            <span><mat-icon>visibility_off</mat-icon> Fog of War</span>
          </div>
        </div>
      </div>

      <ng-container *ngIf="sessionOpen && runtimeId">
        <div class="surface-context-bar">
          <div class="context-left">
            <span class="table-crest" aria-hidden="true">
              <mat-icon class="context-icon">explore</mat-icon>
            </span>
            <label class="campaign-select-wrap">
              <span>Campaign</span>
              <select [(ngModel)]="selectedGameId" (ngModelChange)="onCampaignSelected($event)">
                <option [ngValue]="null">All campaigns</option>
                <option *ngFor="let game of games" [ngValue]="game.id">{{ game.name }}</option>
              </select>
            </label>
            <button mat-stroked-button type="button" class="compact-btn vtt-action-btn" (click)="toggleCreateCampaign()" [disabled]="busy">
              <mat-icon>add</mat-icon>
              <span>New Campaign</span>
            </button>
          </div>
          <div class="context-right">
            <span class="surface-status" *ngIf="surfaceStatus">{{ surfaceStatus }}</span>
            <button mat-stroked-button type="button" class="compact-btn vtt-action-btn"
                    (click)="toggleExpand.emit()"
                    [title]="expanded ? 'Restore split Chronicle + Map view' : 'Expand map table to full width'">
              <mat-icon>{{ expanded ? 'close_fullscreen' : 'open_in_full' }}</mat-icon>
              <span>{{ expanded ? 'Split View' : 'Focus Table' }}</span>
            </button>
            <button mat-icon-button type="button" class="vtt-icon-btn" (click)="syncFromServer()" [disabled]="busy"
                    matTooltip="Reload campaigns, hex maps, and tactical grids from live server">
              <mat-icon>refresh</mat-icon>
            </button>
          </div>
        </div>

        <form class="quick-campaign-form" *ngIf="showCreateCampaign" (ngSubmit)="createCampaign()">
          <input type="text" name="newCampaignName" [(ngModel)]="newCampaignName"
                 placeholder="Campaign title (Pathfinder 1e)" maxlength="160" required>
          <input type="text" name="newCampaignDescription" [(ngModel)]="newCampaignDescription"
                 placeholder="Brief premise (optional)" maxlength="400">
          <button mat-flat-button color="primary" type="submit" class="compact-btn"
                  [disabled]="busy || !newCampaignName.trim()">Create</button>
          <button mat-stroked-button type="button" class="compact-btn" (click)="showCreateCampaign = false">Cancel</button>
        </form>

        <p class="surface-error" role="alert" *ngIf="surfaceError">{{ surfaceError }}</p>

        <mat-tab-group class="map-tabs" [(selectedIndex)]="activeTabIndex" (selectedIndexChange)="onTabChanged($event)"
                       animationDuration="0ms">
          <!-- TAB 1: REAL ELTHORIA HEX WORLD MAP -->
          <mat-tab>
            <ng-template mat-tab-label>
              <mat-icon class="tab-icon">hexagon</mat-icon>
              <span>Hex World Map</span>
            </ng-template>
            <div class="tab-body hex-tab-body">
              <app-hex-grid
                #hexGridComp
                [gameId]="selectedGameId"
                [campaignMap]="activeHexMap"
                (campaignMapChanged)="onHexMapChanged($event)"
                (loadLocation)="onHexLoadLocation($event)">
              </app-hex-grid>
            </div>
          </mat-tab>

          <!-- TAB 2: REAL ELTHORIA TACTICAL GRID PLAY SURFACE -->
          <mat-tab>
            <ng-template mat-tab-label>
              <mat-icon class="tab-icon">grid_on</mat-icon>
              <span>Tactical Grid</span>
            </ng-template>
            <div class="tab-body tactical-tab-body">
              <div class="tactical-toolbar">
                <div class="tactical-controls-group">
                  <label class="inline-select">
                    <span>Saved Grid</span>
                    <select [(ngModel)]="selectedSavedGridId" (ngModelChange)="loadSavedGridById($event)">
                      <option [ngValue]="null">Select a saved grid…</option>
                      <option *ngFor="let g of savedGrids" [ngValue]="g.id">
                        {{ g.name }} ({{ g.width || '?' }}×{{ g.height || '?' }})
                      </option>
                    </select>
                  </label>

                  <label class="inline-select">
                    <span>Map Type</span>
                    <select [(ngModel)]="randomGridType">
                      <option value="dungeon">Dungeon</option>
                      <option value="cave">Cave</option>
                      <option value="wilderness">Wilderness</option>
                      <option value="tavern">Tavern</option>
                      <option value="town">Town</option>
                      <option value="ruins">Ruins</option>
                    </select>
                  </label>

                  <button mat-flat-button color="primary" type="button" class="compact-btn"
                          (click)="generateRandomTacticalGrid()" [disabled]="gridBusy">
                    <mat-icon>auto_awesome</mat-icon>
                    <span>Generate Map</span>
                  </button>

                  <button mat-stroked-button type="button" class="compact-btn"
                          (click)="saveCurrentGrid()" [disabled]="gridBusy || !activeGrid">
                    <mat-icon>save</mat-icon>
                    <span>Save Grid</span>
                  </button>
                </div>

                <div class="tactical-controls-group">
                  <mat-slide-toggle [(ngModel)]="fogOfWarEnabled">Fog of War</mat-slide-toggle>
                  <mat-slide-toggle [(ngModel)]="showCoordinates">Coords</mat-slide-toggle>
                </div>
              </div>

              <div class="tactical-empty" *ngIf="!activeGrid && !gridBusy">
                <mat-icon>grid_4x4</mat-icon>
                <p>No tactical battlemap loaded yet. Select a saved grid or click <strong>Generate Map</strong> to open the interactive tactical play surface.</p>
              </div>

              <div class="tactical-loading" *ngIf="gridBusy">
                <mat-spinner diameter="32"></mat-spinner>
                <span>Loading tactical battlemap…</span>
              </div>

              <div class="tactical-canvas-wrap" *ngIf="activeGrid">
                <app-grid-display
                  #gridDisplayComp
                  [grid]="activeGrid"
                  [gridCells]="activeGridCells"
                  [fogOfWarEnabled]="fogOfWarEnabled"
                  [showCoordinates]="showCoordinates"
                  [selectedPosition]="selectedCellPosition"
                  (cellClicked)="selectedCellPosition = $event.position">
                </app-grid-display>
              </div>
            </div>
          </mat-tab>
        </mat-tab-group>

        <footer class="table-telemetry-bar">
          <div class="telemetry-left">
            <span class="telemetry-badge">
              <mat-icon>{{ activeTabIndex === 0 ? 'hexagon' : 'straighten' }}</mat-icon>
              <span>{{ activeTabIndex === 0 ? 'Regional Hex Atlas' : 'Scale: 5 ft / square' }}</span>
            </span>
            <span class="telemetry-item" *ngIf="activeTabIndex === 1 && activeGrid">
              Grid: {{ activeGrid.width }}×{{ activeGrid.height }}
            </span>
            <span class="telemetry-item coord-pill" *ngIf="activeTabIndex === 1 && selectedCellPosition">
              Selected: ({{ selectedCellPosition.x }}, {{ selectedCellPosition.y }})
            </span>
            <span class="telemetry-item" *ngIf="activeTabIndex === 0 && activeHexMapTitle">
              Map: {{ activeHexMapTitle }}
            </span>
          </div>
          <div class="telemetry-right">
            <span class="telemetry-pill" [class.pill-on]="fogOfWarEnabled" *ngIf="activeTabIndex === 1">
              <mat-icon>{{ fogOfWarEnabled ? 'visibility_off' : 'visibility' }}</mat-icon>
              <span>Fog {{ fogOfWarEnabled ? 'Shroud On' : 'Revealed' }}</span>
            </span>
            <span class="telemetry-item ruleset-tag">Pathfinder 1e</span>
          </div>
        </footer>
      </ng-container>
    </div>
  `,
  styles: [`
    :host {
      display: flex;
      flex-direction: column;
      flex: 1 1 auto;
      min-height: 0;
      min-width: 0;
    }

    .elthoria-play-surface {
      --vtt-surface: #121621;
      --vtt-surface-elevated: #171c2a;
      --vtt-mat: #0c1018;
      --vtt-mat-dot: rgba(201, 162, 75, 0.12);
      --vtt-border: rgba(201, 162, 75, 0.28);
      --vtt-border-soft: rgba(201, 162, 75, 0.16);
      --vtt-gold: #e0b861;
      --vtt-gold-soft: rgba(224, 184, 97, 0.14);
      --vtt-text: #eef0f6;
      --vtt-muted: #98a2b8;
      display: flex;
      flex-direction: column;
      flex: 1 1 auto;
      min-height: 0;
      background: var(--vtt-surface);
      border: 1px solid var(--vtt-border);
      border-radius: 12px;
      box-shadow: 0 8px 28px rgba(0, 0, 0, 0.35), inset 0 1px 0 rgba(255, 232, 178, 0.08);
      overflow: hidden;
      color: var(--vtt-text);
    }

    .elthoria-play-surface.vtt-light {
      --vtt-surface: #faf6ee;
      --vtt-surface-elevated: #f2eadb;
      --vtt-mat: #efe6d5;
      --vtt-mat-dot: rgba(140, 98, 24, 0.16);
      --vtt-border: rgba(140, 98, 24, 0.34);
      --vtt-border-soft: rgba(140, 98, 24, 0.2);
      --vtt-gold: #8c6218;
      --vtt-gold-soft: rgba(140, 98, 24, 0.12);
      --vtt-text: #221c14;
      --vtt-muted: #6c6050;
      box-shadow: 0 6px 20px rgba(74, 52, 18, 0.1), inset 0 1px 0 rgba(255, 255, 255, 0.8);
    }

    .surface-detached {
      flex: 1 1 auto;
      display: flex;
      align-items: center;
      justify-content: center;
      padding: 28px;
      background:
        radial-gradient(circle at 50% 40%, var(--vtt-gold-soft), transparent 62%),
        radial-gradient(var(--vtt-mat-dot) 1px, transparent 1px),
        var(--vtt-mat);
      background-size: 100% 100%, 24px 24px, 100% 100%;
    }

    .detached-card {
      max-width: 480px;
      text-align: center;
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 10px;
      padding: 28px 26px;
      border-radius: 14px;
      background: var(--vtt-surface-elevated);
      border: 1px solid var(--vtt-border);
      box-shadow: 0 14px 36px rgba(0, 0, 0, 0.28);
      color: var(--vtt-muted);
    }

    .detached-emblem {
      width: 58px;
      height: 58px;
      border-radius: 14px;
      display: inline-flex;
      align-items: center;
      justify-content: center;
      background: var(--vtt-gold-soft);
      border: 1px solid var(--vtt-border);
      box-shadow: 0 0 20px rgba(224, 184, 97, 0.18);
    }

    .detached-icon {
      font-size: 32px;
      width: 32px;
      height: 32px;
      color: var(--vtt-gold);
    }

    .detached-kicker {
      font-size: 0.68rem;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.14em;
      color: var(--vtt-gold);
    }

    .detached-card h3 {
      margin: 0;
      font-family: 'Cinzel', 'Palatino Linotype', 'Book Antiqua', Georgia, serif;
      font-size: 1.25rem;
      letter-spacing: 0.03em;
      color: var(--vtt-text);
    }

    .detached-card p {
      margin: 0;
      font-size: 0.85rem;
      line-height: 1.55;
    }

    .detached-feature-pills {
      display: flex;
      flex-wrap: wrap;
      justify-content: center;
      gap: 8px;
      margin-top: 6px;
    }

    .detached-feature-pills span {
      display: inline-flex;
      align-items: center;
      gap: 5px;
      padding: 4px 10px;
      border-radius: 999px;
      font-size: 0.72rem;
      font-weight: 600;
      background: var(--vtt-gold-soft);
      color: var(--vtt-gold);
      border: 1px solid var(--vtt-border-soft);
    }

    .detached-feature-pills mat-icon {
      font-size: 14px;
      width: 14px;
      height: 14px;
    }

    .surface-context-bar {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 10px;
      flex-wrap: wrap;
      padding: 7px 12px;
      border-bottom: 1px solid var(--vtt-border-soft);
      background: var(--vtt-surface-elevated);
    }

    .table-crest {
      width: 28px;
      height: 28px;
      border-radius: 7px;
      display: inline-flex;
      align-items: center;
      justify-content: center;
      background: var(--vtt-gold-soft);
      border: 1px solid var(--vtt-border-soft);
    }

    .context-left,
    .context-right {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
    }

    .context-icon {
      color: var(--vtt-gold);
      font-size: 17px;
      width: 17px;
      height: 17px;
    }

    .vtt-action-btn {
      border-color: var(--vtt-border) !important;
      color: var(--vtt-text) !important;
    }

    .vtt-icon-btn {
      color: var(--vtt-muted) !important;
    }

    .campaign-select-wrap,
    .inline-select {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      font-size: 0.74rem;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.05em;
      color: var(--vtt-muted);
    }

    .campaign-select-wrap select,
    .inline-select select {
      min-width: 145px;
      max-width: 240px;
      padding: 5px 8px;
      border-radius: 6px;
      border: 1px solid var(--vtt-border-soft);
      background: var(--vtt-mat);
      color: var(--vtt-text);
      font-family: inherit;
      font-size: 0.8rem;
      font-weight: 500;
      text-transform: none;
      letter-spacing: 0;
    }

    .quick-campaign-form {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px;
      padding: 8px 12px;
      border-bottom: 1px solid var(--vtt-border-soft);
      background: var(--vtt-mat);
    }

    .quick-campaign-form input {
      flex: 1 1 160px;
      padding: 6px 8px;
      border-radius: 6px;
      border: 1px solid var(--vtt-border-soft);
      background: var(--vtt-surface);
      color: var(--vtt-text);
      font-size: 0.82rem;
    }

    .surface-status {
      font-size: 0.74rem;
      font-weight: 600;
      color: var(--vtt-muted);
      padding: 2px 8px;
      border-radius: 999px;
      background: var(--vtt-gold-soft);
      color: var(--vtt-gold);
    }

    .surface-error {
      margin: 0;
      padding: 6px 12px;
      font-size: 0.8rem;
      background: var(--status-error-bg, rgba(239, 68, 68, 0.12));
      color: var(--status-error-text, #ef4444);
      border-bottom: 1px solid var(--status-error-border, rgba(239, 68, 68, 0.3));
    }

    .compact-btn {
      height: 30px !important;
      line-height: 28px !important;
      font-size: 0.78rem !important;
      padding: 0 10px !important;
    }

    .map-tabs {
      flex: 1 1 auto;
      min-height: 0;
      display: flex;
      flex-direction: column;
    }

    :host ::ng-deep .map-tabs .mat-mdc-tab-header {
      background: var(--vtt-surface-elevated);
      border-bottom: 1px solid var(--vtt-border-soft);
    }

    :host ::ng-deep .map-tabs .mdc-tab-indicator__content--underline {
      border-color: var(--vtt-gold) !important;
    }

    :host ::ng-deep .map-tabs .mat-mdc-tab-body-wrapper {
      flex: 1 1 auto;
      min-height: 0;
    }

    :host ::ng-deep .map-tabs .mat-mdc-tab-body-content {
      display: flex;
      flex-direction: column;
      height: 100%;
      overflow: auto;
    }

    .tab-icon {
      margin-right: 6px;
      font-size: 18px;
      width: 18px;
      height: 18px;
      color: var(--vtt-gold);
    }

    .tab-body {
      flex: 1 1 auto;
      min-height: 0;
      display: flex;
      flex-direction: column;
    }

    .hex-tab-body {
      padding: 10px;
      background:
        radial-gradient(ellipse at center, transparent 58%, rgba(0, 0, 0, 0.28) 100%),
        radial-gradient(var(--vtt-mat-dot) 1px, transparent 1px),
        var(--vtt-mat);
      background-size: 100% 100%, 24px 24px, 100% 100%;
    }

    .elthoria-play-surface.vtt-light .hex-tab-body,
    .elthoria-play-surface.vtt-light .tactical-canvas-wrap {
      background:
        radial-gradient(ellipse at center, transparent 62%, rgba(120, 88, 36, 0.08) 100%),
        radial-gradient(var(--vtt-mat-dot) 1px, transparent 1px),
        var(--vtt-mat);
      background-size: 100% 100%, 24px 24px, 100% 100%;
    }

    .tactical-tab-body {
      display: flex;
      flex-direction: column;
      min-height: 0;
    }

    .tactical-toolbar {
      display: flex;
      align-items: center;
      justify-content: space-between;
      flex-wrap: wrap;
      gap: 10px;
      padding: 8px 12px;
      border-bottom: 1px solid var(--vtt-border-soft);
      background: var(--vtt-surface-elevated);
    }

    .tactical-controls-group {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 10px;
    }

    .tactical-empty,
    .tactical-loading {
      flex: 1 1 auto;
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      gap: 10px;
      padding: 32px;
      color: var(--vtt-muted);
      text-align: center;
      background:
        radial-gradient(var(--vtt-mat-dot) 1px, transparent 1px),
        var(--vtt-mat);
      background-size: 24px 24px, 100% 100%;
    }

    .tactical-empty mat-icon {
      font-size: 38px;
      width: 38px;
      height: 38px;
      color: var(--vtt-gold);
    }

    .tactical-canvas-wrap {
      flex: 1 1 auto;
      min-height: 460px;
      position: relative;
      overflow: auto;
      padding: 10px;
      background:
        radial-gradient(ellipse at center, transparent 58%, rgba(0, 0, 0, 0.3) 100%),
        radial-gradient(var(--vtt-mat-dot) 1px, transparent 1px),
        var(--vtt-mat);
      background-size: 100% 100%, 24px 24px, 100% 100%;
    }

    .table-telemetry-bar {
      flex: 0 0 auto;
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 10px;
      flex-wrap: wrap;
      padding: 5px 12px;
      border-top: 1px solid var(--vtt-border-soft);
      background: var(--vtt-surface-elevated);
      font-size: 0.72rem;
      color: var(--vtt-muted);
    }

    .telemetry-left,
    .telemetry-right {
      display: flex;
      align-items: center;
      gap: 10px;
      flex-wrap: wrap;
    }

    .telemetry-badge,
    .telemetry-pill {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      font-weight: 600;
      color: var(--vtt-gold);
    }

    .telemetry-badge mat-icon,
    .telemetry-pill mat-icon {
      font-size: 14px;
      width: 14px;
      height: 14px;
    }

    .telemetry-pill {
      padding: 1px 7px;
      border-radius: 999px;
      background: rgba(255, 255, 255, 0.04);
      border: 1px solid var(--vtt-border-soft);
      color: var(--vtt-muted);
    }

    .telemetry-pill.pill-on {
      background: var(--vtt-gold-soft);
      color: var(--vtt-gold);
      border-color: var(--vtt-border);
    }

    .coord-pill {
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
      color: var(--vtt-text);
      font-weight: 600;
    }

    .ruleset-tag {
      font-family: 'Cinzel', 'Palatino Linotype', Georgia, serif;
      font-weight: 700;
      letter-spacing: 0.04em;
      color: var(--vtt-gold);
    }
  `]
})
export class ElthoriaPlaySurfaceComponent implements OnChanges {
  @ViewChild('hexGridComp') hexGridComp?: HexGridComponent;
  @ViewChild('gridDisplayComp') gridDisplayComp?: GridDisplayComponent;

  @Input() sessionOpen = false;
  @Input() runtimeId: string | null = null;
  @Input() domainBaseUrl: string | null = null;
  @Input() refreshEpoch = 0;
  @Input() expanded = false;
  @Input() darkTheme = true;
  @Output() toggleExpand = new EventEmitter<void>();

  activeTabIndex = 0;
  busy = false;
  gridBusy = false;
  surfaceStatus = '';
  surfaceError = '';

  games: GameSummary[] = [];
  selectedGameId: number | null = null;
  showCreateCampaign = false;
  newCampaignName = '';
  newCampaignDescription = '';

  activeHexMap?: HexCampaignMap;

  get activeHexMapTitle(): string {
    const m = this.activeHexMap as any;
    return m?.metadata?.title || m?.title || m?.name || '';
  }

  savedGrids: SavedGridSummary[] = [];
  selectedSavedGridId: number | null = null;
  activeGrid: Grid | null = null;
  activeGridCells: string[][] = [];
  selectedCellPosition: { x: number; y: number } | null = null;
  randomGridType = 'dungeon';
  fogOfWarEnabled = false;
  showCoordinates = false;

  private lastSyncedRuntime: string | null = null;
  private activeSavedGridRevision?: string;

  constructor(
    private readonly http: HttpClient,
    private readonly runtimeApi: ElthoriaRuntimeApiService,
    private readonly hexGridService: HexGridService,
    private readonly gridService: GridService
  ) {}

  ngOnChanges(changes: SimpleChanges): void {
    this.runtimeApi.configure(this.domainBaseUrl, this.sessionOpen ? this.runtimeId : null);
    if (!this.sessionOpen || !this.runtimeId) {
      this.lastSyncedRuntime = null;
      this.games = [];
      this.savedGrids = [];
      this.activeHexMap = undefined;
      this.activeGrid = null;
      this.activeGridCells = [];
      this.selectedSavedGridId = null;
      this.surfaceError = '';
      this.surfaceStatus = '';
      return;
    }
    const runtimeChanged = this.runtimeId !== this.lastSyncedRuntime;
    const epochChanged = !!changes['refreshEpoch'] && !changes['refreshEpoch'].firstChange;
    if (runtimeChanged || epochChanged) {
      this.lastSyncedRuntime = this.runtimeId;
      void this.syncFromServer();
    }
  }

  onTabChanged(index: number): void {
    this.activeTabIndex = index;
    if (index === 1 && this.savedGrids.length === 0 && this.sessionOpen && this.runtimeId) {
      void this.loadSavedGridsList();
    }
  }

  async syncFromServer(): Promise<void> {
    if (!this.sessionOpen || !this.runtimeId) return;
    this.busy = true;
    this.surfaceError = '';
    try {
      await this.loadGames();
      await Promise.all([
        this.loadInitialHexMap(),
        this.loadSavedGridsList()
      ]);
      this.surfaceStatus = `${this.games.length} campaign(s) · ${this.savedGrids.length} tactical grid(s)`;
    } catch (err: any) {
      this.surfaceError = err?.error?.message || 'Unable to sync maps from Elthoria runtime.';
    } finally {
      this.busy = false;
    }
  }

  private async loadGames(): Promise<void> {
    try {
      const result = await firstValueFrom(this.http.get<any>(`${this.runtimeApi.resolveApiBaseUrl()}/games`));
      const list = Array.isArray(result) ? result : Array.isArray(result?.content) ? result.content : [];
      this.games = list
        .filter((g: any) => g && typeof g.id === 'number')
        .map((g: any) => ({ id: g.id, name: g.name || `Campaign #${g.id}`, description: g.description }));
      if (this.selectedGameId === null && this.games.length > 0) {
        this.selectedGameId = this.games[0].id;
      }
    } catch {
      this.games = [];
    }
  }

  toggleCreateCampaign(): void {
    this.showCreateCampaign = !this.showCreateCampaign;
    this.surfaceError = '';
  }

  async createCampaign(): Promise<void> {
    const name = this.newCampaignName.trim();
    if (!name || this.busy) return;
    this.busy = true;
    this.surfaceError = '';
    try {
      const created = await firstValueFrom(this.http.post<any>(`${this.runtimeApi.resolveApiBaseUrl()}/games`, {
        name,
        description: this.newCampaignDescription.trim() || 'Pathfinder 1e campaign'
      }));
      this.newCampaignName = '';
      this.newCampaignDescription = '';
      this.showCreateCampaign = false;
      await this.loadGames();
      if (typeof created?.id === 'number') {
        this.selectedGameId = created.id;
      }
      this.surfaceStatus = `Created campaign "${name}"`;
    } catch (err: any) {
      this.surfaceError = err?.error?.message || 'Failed to create campaign.';
    } finally {
      this.busy = false;
    }
  }

  onCampaignSelected(gameId: number | null): void {
    this.selectedGameId = gameId;
    void this.loadInitialHexMap(true);
  }

  private async loadInitialHexMap(forceReload = false): Promise<void> {
    try {
      const listResp = await firstValueFrom(this.hexGridService.listCampaignMaps(this.selectedGameId ?? undefined));
      const maps = listResp?.maps || [];
      if (maps.length > 0 && (forceReload || !this.activeHexMap?.id)) {
        const latest = maps[0];
        const loaded = await firstValueFrom(this.hexGridService.loadCampaignMap(latest.id));
        if (loaded?.success && loaded.data) {
          this.activeHexMap = loaded.data;
        }
      }
    } catch {
      // No saved hex maps yet — user can click New Map or Generate World directly on HexGridComponent.
    }
  }

  onHexMapChanged(map: HexCampaignMap): void {
    this.activeHexMap = map;
  }

  onHexLoadLocation(event: HexClickEvent): void {
    if (event.linkedGridId) {
      this.activeTabIndex = 1;
      void this.loadSavedGridById(event.linkedGridId);
    }
  }

  private async loadSavedGridsList(): Promise<void> {
    try {
      const resp = await firstValueFrom(this.gridService.getDatabaseGrids(0, 50, 'updatedAt,desc'));
      const content = Array.isArray(resp?.content) ? resp.content : Array.isArray(resp) ? resp : [];
      this.savedGrids = content.filter((g: any) => g && typeof g.id === 'number');
      if (!this.activeGrid && this.savedGrids.length > 0) {
        await this.loadSavedGridById(this.savedGrids[0].id);
      }
    } catch {
      this.savedGrids = [];
    }
  }

  async loadSavedGridById(id: number | null): Promise<void> {
    if (!id) return;
    this.selectedSavedGridId = id;
    this.gridBusy = true;
    this.surfaceError = '';
    try {
      const loaded = await firstValueFrom(this.gridService.loadGridFromDatabase(id));
      const memoryGridId = loaded?.gridId;
      this.activeSavedGridRevision = loaded?.boardRevision;
      if (!memoryGridId) {
        throw new Error('Saved grid did not return a runtime gridId');
      }
      const gridResp = await firstValueFrom(this.gridService.getGrid(memoryGridId));
      this.applyGridResponse(gridResp, loaded?.name);
    } catch (err: any) {
      this.surfaceError = err?.error?.error || err?.message || `Failed to load saved grid #${id}.`;
    } finally {
      this.gridBusy = false;
    }
  }

  async generateRandomTacticalGrid(): Promise<void> {
    if (this.gridBusy) return;
    this.gridBusy = true;
    this.surfaceError = '';
    try {
      const resp = await firstValueFrom(
        this.gridService.generateRandomGrid(20, 15, this.randomGridType, undefined, undefined, false, false)
      );
      this.selectedSavedGridId = null;
      this.activeSavedGridRevision = undefined;
      this.applyGridResponse(resp, `Generated ${this.randomGridType}`);
    } catch (err: any) {
      this.surfaceError = err?.error?.error || err?.message || 'Failed to generate tactical grid.';
    } finally {
      this.gridBusy = false;
    }
  }

  async saveCurrentGrid(): Promise<void> {
    if (!this.activeGrid?.id || this.gridBusy) return;
    this.gridBusy = true;
    this.surfaceError = '';
    try {
      const campaignName = this.games.find(g => g.id === this.selectedGameId)?.name || 'Elthoria';
      const defaultName = this.savedGrids.find(g => g.id === this.selectedSavedGridId)?.name
        || `${this.randomGridType.charAt(0).toUpperCase() + this.randomGridType.slice(1)} Battlemap`;
      const discoveryState = {
        gridType: this.activeGrid.gridType || 'square',
        fogOfWarEnabled: this.fogOfWarEnabled
      };
      if (this.selectedSavedGridId) {
        const updated = await firstValueFrom(this.gridService.updateGridInDatabase(
          this.selectedSavedGridId,
          defaultName,
          '',
          campaignName,
          this.randomGridType,
          discoveryState,
          this.activeSavedGridRevision
        ));
        this.activeSavedGridRevision = updated?.boardRevision ?? this.activeSavedGridRevision;
        this.surfaceStatus = `Saved tactical grid "${defaultName}"`;
      } else {
        const saved = await firstValueFrom(this.gridService.saveGridToDatabase(
          this.activeGrid.id,
          defaultName,
          '',
          campaignName,
          this.randomGridType,
          discoveryState
        ));
        if (saved?.savedGrid?.id) {
          this.selectedSavedGridId = saved.savedGrid.id;
          this.activeSavedGridRevision = saved.savedGrid.boardRevision;
        }
        this.surfaceStatus = `Saved new tactical grid "${defaultName}"`;
      }
      await this.loadSavedGridsList();
    } catch (err: any) {
      this.surfaceError = err?.error?.error || err?.message || 'Failed to save tactical grid.';
    } finally {
      this.gridBusy = false;
    }
  }

  private applyGridResponse(resp: any, label?: string): void {
    const rawGrid: Grid | null = resp?.grid ?? (resp?.width && resp?.height ? resp : null);
    if (!rawGrid) {
      this.surfaceError = 'Server returned an empty tactical grid payload.';
      return;
    }
    const grid: Grid = !rawGrid.id && resp?.gridId ? { ...rawGrid, id: resp.gridId } : rawGrid;
    this.activeGrid = grid;
    this.activeGridCells = Array.isArray(resp?.gridCells)
      ? resp.gridCells
      : Array.isArray((grid as any).cells)
        ? (grid as any).cells
        : [];
    this.selectedCellPosition = null;
    this.surfaceStatus = label ? `Loaded tactical grid: ${label}` : `Loaded tactical grid (${grid.width}×${grid.height})`;
  }
}

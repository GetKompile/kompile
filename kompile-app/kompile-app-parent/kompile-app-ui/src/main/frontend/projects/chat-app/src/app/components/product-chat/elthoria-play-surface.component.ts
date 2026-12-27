import { Component, Input, OnChanges, SimpleChanges, ViewChild } from '@angular/core';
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
    <div class="elthoria-play-surface">
      <div class="surface-detached" *ngIf="!sessionOpen || !runtimeId">
        <div class="detached-card">
          <mat-icon class="detached-icon">map</mat-icon>
          <h3>Elthoria Visual Map &amp; Tactical Play Surface</h3>
          <p>
            Open your play session to interact directly with the full Elthoria Hex Campaign Map
            (world generator, visual hex editor, locations, POIs, saved maps) and the full
            Tactical Grid play surface (square &amp; hex grids, draggable tokens, fog of war,
            background images, room/entity tooltips).
          </p>
        </div>
      </div>

      <ng-container *ngIf="sessionOpen && runtimeId">
        <div class="surface-context-bar">
          <div class="context-left">
            <mat-icon class="context-icon">public</mat-icon>
            <label class="campaign-select-wrap">
              <span>Campaign</span>
              <select [(ngModel)]="selectedGameId" (ngModelChange)="onCampaignSelected($event)">
                <option [ngValue]="null">All campaigns</option>
                <option *ngFor="let game of games" [ngValue]="game.id">{{ game.name }}</option>
              </select>
            </label>
            <button mat-stroked-button type="button" class="compact-btn" (click)="toggleCreateCampaign()" [disabled]="busy">
              <mat-icon>add</mat-icon>
              <span>New Campaign</span>
            </button>
          </div>
          <div class="context-right">
            <span class="surface-status" *ngIf="surfaceStatus">{{ surfaceStatus }}</span>
            <button mat-icon-button type="button" (click)="syncFromServer()" [disabled]="busy"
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
      display: flex;
      flex-direction: column;
      flex: 1 1 auto;
      min-height: 0;
      background: var(--bg-surface);
      border: 1px solid var(--border-color);
      border-radius: var(--radius-lg, 12px);
      overflow: hidden;
    }

    .surface-detached {
      flex: 1 1 auto;
      display: flex;
      align-items: center;
      justify-content: center;
      padding: 28px;
    }

    .detached-card {
      max-width: 460px;
      text-align: center;
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 10px;
      color: var(--text-secondary);
    }

    .detached-icon {
      font-size: 40px;
      width: 40px;
      height: 40px;
      color: var(--color-primary);
    }

    .detached-card h3 {
      margin: 0;
      font-size: 1.05rem;
      color: var(--text-primary);
    }

    .detached-card p {
      margin: 0;
      font-size: 0.85rem;
      line-height: 1.5;
    }

    .surface-context-bar {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 10px;
      flex-wrap: wrap;
      padding: 8px 12px;
      border-bottom: 1px solid var(--border-color);
      background: var(--bg-surface-elevated);
    }

    .context-left,
    .context-right {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
    }

    .context-icon {
      color: var(--color-primary);
      font-size: 18px;
      width: 18px;
      height: 18px;
    }

    .campaign-select-wrap,
    .inline-select {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      font-size: 0.78rem;
      font-weight: 600;
      color: var(--text-secondary);
    }

    .campaign-select-wrap select,
    .inline-select select {
      min-width: 150px;
      max-width: 240px;
      padding: 5px 8px;
      border-radius: var(--radius-sm, 6px);
      border: 1px solid var(--border-color);
      background: var(--bg-body);
      color: var(--text-primary);
      font-family: inherit;
      font-size: 0.8rem;
    }

    .quick-campaign-form {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px;
      padding: 8px 12px;
      border-bottom: 1px solid var(--border-color);
      background: var(--bg-body);
    }

    .quick-campaign-form input {
      flex: 1 1 160px;
      padding: 6px 8px;
      border-radius: var(--radius-sm, 6px);
      border: 1px solid var(--border-color);
      background: var(--bg-surface);
      color: var(--text-primary);
      font-size: 0.82rem;
    }

    .surface-status {
      font-size: 0.76rem;
      color: var(--text-secondary);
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
    }

    .tab-body {
      flex: 1 1 auto;
      min-height: 0;
      display: flex;
      flex-direction: column;
    }

    .hex-tab-body {
      padding: 8px;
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
      border-bottom: 1px solid var(--border-color);
      background: var(--bg-surface-elevated);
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
      color: var(--text-secondary);
      text-align: center;
    }

    .tactical-empty mat-icon {
      font-size: 36px;
      width: 36px;
      height: 36px;
      color: var(--color-primary);
    }

    .tactical-canvas-wrap {
      flex: 1 1 auto;
      min-height: 520px;
      position: relative;
      overflow: auto;
      padding: 8px;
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

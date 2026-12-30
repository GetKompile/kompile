/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { Component, Input, OnInit, OnDestroy, Inject, Optional } from '@angular/core';
import { CommonModule, DOCUMENT } from '@angular/common';
import { IsActiveMatchOptions, Router, RouterModule } from '@angular/router';
import { Subscription } from 'rxjs';
import { filter } from 'rxjs/operators';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatMenuModule } from '@angular/material/menu';
import { MatDividerModule } from '@angular/material/divider';
import { MatTabsModule } from '@angular/material/tabs';
import { MatDialog } from '@angular/material/dialog';

import { AppInteropService } from '../../services/app-interop.service';
import { ConfigService } from '../../services/config.service';
import { DesktopBridgeService } from '../../services/desktop-bridge.service';
import { siblingUrlForBrowser } from '../../services/service-endpoint-routing';
import { FactSheetService } from '../../services/fact-sheet.service';
import { DocumentService } from '../../services/document.service';
import { WebSocketService } from '../../services/websocket.service';
import { MainPanelNavigationService } from '../../services/main-panel-navigation.service';
import { ThemeService } from '../../services/theme.service';
import { FactSheet, CreateFactSheetRequest, IngestProgressUpdate, IngestStatus } from '../../models/api-models';
import { AppInteropBarComponent } from '../app-interop-bar/app-interop-bar.component';
import { BrandingComponent } from '../branding/branding.component';
import { ModelStatusIndicatorComponent } from '../model-status-indicator/model-status-indicator.component';
import { ProjectExplorerComponent } from '../project-explorer/project-explorer.component';
import {
  CreateFactSheetDialogComponent,
  CreateFactSheetDialogResult
} from '../create-fact-sheet-dialog/create-fact-sheet-dialog.component';

/** One entry in the shell's top-level tab bar. */
export type ShellPersona = 'admin' | 'chat' | 'crawl' | 'contextual-intelligence' | 'coding-tools' | 'kourier';

export interface ShellNavItem {
  /** Visible tab text. */
  label: string;
  /** Optional concise label for the mobile bottom navigation bar. */
  shortLabel?: string;
  /** Optional Material icon name for the mobile bottom navigation bar. */
  icon?: string;
  /** Router path, e.g. '/chat'. Ignored when externalUrl is set. */
  route: string;
  /** Optional default query parameters when navigating to this tab. */
  queryParams?: Record<string, string>;
  /** External companion URL (e.g. 'http://localhost:8083') opened in a new tab instead of router navigation. */
  externalUrl?: string;
  /** Match the route exactly rather than by prefix (used for '/chat' so it does not stay lit). */
  exact?: boolean;
  /** Show the running-ingest-jobs badge on this tab. Set it on whichever tab owns ingestion. */
  activeJobsBadge?: boolean;
}

/**
 * The application chrome shared by every persona app: branding, model status, the fact-sheet
 * selector, the theme toggle, the tab bar, the project explorer and the router outlet.
 *
 * Everything here is persona-neutral except the tab bar and the two chrome buttons that jump to
 * admin surfaces, so those are inputs. Each app's AppComponent supplies its own `navItems` and
 * leaves `settingsRoute` / `stagingRoute` unset when it does not host those routes — a button
 * pointing at a route the app never declared would silently navigate nowhere.
 *
 * `legacyKeyMap` translates the tab-key strings still emitted by IndexStatusBannerComponent and
 * ProjectExplorerComponent ('sources', 'project', 'archiveAssembly', …) into this app's router
 * paths. Keys absent from an app's map are warned about rather than dropped, which is how a
 * persona that genuinely cannot service a key stays visible instead of failing silently.
 */
@Component({
  standalone: true,
  selector: 'app-shell',
  imports: [
    CommonModule,
    RouterModule,
    MatButtonModule,
    MatIconModule,
    MatMenuModule,
    MatDividerModule,
    MatTabsModule,
    AppInteropBarComponent,
    BrandingComponent,
    ModelStatusIndicatorComponent,
    ProjectExplorerComponent
  ],
  templateUrl: './app-shell.component.html',
  styleUrls: ['./app-shell.component.css'],
  host: {
    '[class.chat-shell]': "persona === 'chat'",
    '[class.ci-shell]': "persona === 'contextual-intelligence'"
  }
})
export class AppShellComponent implements OnInit, OnDestroy {
  /** The persona owning this shell; shared chrome uses it to avoid probing unrelated services. */
  @Input() persona: ShellPersona = 'admin';

  /** Enable unified cross-app interop peer tabs & header launch pills (on by default). */
  @Input() enableInterop = true;

  /** Tab bar contents, in display order. */
  private _baseNavItems: ShellNavItem[] = [];
  private _peerNavItems: ShellNavItem[] = [];
  private _navItems: ShellNavItem[] = [];
  hasMobileBottomNav = false;
  primaryChatNavItem: ShellNavItem | undefined;
  secondaryNavItems: ShellNavItem[] = [];
  mobilePrimaryNavItems: ShellNavItem[] = [];
  mobileOverflowNavItems: ShellNavItem[] = [];

  @Input({ required: true })
  get navItems(): ShellNavItem[] {
    return this._navItems;
  }
  set navItems(items: ShellNavItem[]) {
    this._baseNavItems = items || [];
    this.recomputeNavItems();
  }

  private static normalizeNavLabel(label?: string): string {
    return (label || '').trim().toLowerCase();
  }

  private static normalizeExternalOrigin(url?: string): string {
    const raw = (url || '').trim();
    if (!raw) {
      return '';
    }
    try {
      const parsed = new URL(raw);
      return `${parsed.protocol}//${parsed.host}`.toLowerCase();
    } catch {
      return raw.split('#')[0].split('?')[0].replace(/\/+$/, '').toLowerCase();
    }
  }

  private isSelfPeerAppId(appId?: string): boolean {
    if (!appId) {
      return false;
    }
    switch (this.persona) {
      case 'chat':
        return appId === 'chat-harness';
      case 'contextual-intelligence':
        return appId === 'contextual-intelligence';
      case 'coding-tools':
        return appId === 'coding-tools';
      case 'kourier':
        return appId === 'kourier';
      case 'crawl':
        return appId === 'crawl-manager';
      default:
        return false;
    }
  }

  private recomputeNavItems(): void {
    const base = this._baseNavItems;
    const peers = this.enableInterop ? this._peerNavItems : [];
    const consumedPeers = new Set<number>();
    const seenLabels = new Set<string>();
    const seenExternalOrigins = new Set<string>();
    const merged: ShellNavItem[] = [];

    const recordAndPush = (item: ShellNavItem): void => {
      const normalizedItem = item.externalUrl
        ? { ...item, externalUrl: siblingUrlForBrowser(item.externalUrl) }
        : item;
      const labelKey = AppShellComponent.normalizeNavLabel(normalizedItem.label);
      const originKey = normalizedItem.externalUrl
        ? AppShellComponent.normalizeExternalOrigin(normalizedItem.externalUrl)
        : '';
      if (labelKey && seenLabels.has(labelKey)) {
        return;
      }
      if (originKey && seenExternalOrigins.has(originKey)) {
        return;
      }
      if (labelKey) {
        seenLabels.add(labelKey);
      }
      if (originKey) {
        seenExternalOrigins.add(originKey);
      }
      merged.push(normalizedItem);
    };

    for (const item of base) {
      if (item.externalUrl && peers.length > 0) {
        const labelKey = AppShellComponent.normalizeNavLabel(item.label);
        const originKey = AppShellComponent.normalizeExternalOrigin(item.externalUrl);
        const matchingPeerIndex = peers.findIndex((peer, idx) => {
          if (consumedPeers.has(idx)) {
            return false;
          }
          const peerLabelKey = AppShellComponent.normalizeNavLabel(peer.label);
          const peerOriginKey = AppShellComponent.normalizeExternalOrigin(peer.externalUrl);
          return (Boolean(labelKey) && labelKey === peerLabelKey)
            || (Boolean(originKey) && originKey === peerOriginKey);
        });
        if (matchingPeerIndex >= 0) {
          consumedPeers.add(matchingPeerIndex);
          // Prefer the live interop peer entry, which carries deepLinks['home']
          // (e.g. '/#/kgraph') and browser-host rewriting via siblingUrlForBrowser.
          recordAndPush(peers[matchingPeerIndex]);
          continue;
        }
      }
      recordAndPush(item);
    }

    for (let i = 0; i < peers.length; i++) {
      if (consumedPeers.has(i)) {
        continue;
      }
      recordAndPush(peers[i]);
    }

    this.applyMergedNavItems(merged);
  }

  private applyMergedNavItems(next: ShellNavItem[]): void {
    this._navItems = next;
    this.hasMobileBottomNav = next.some(item => !!item.icon);
    this.primaryChatNavItem = next.find(item => item.route === '/chat');
    this.secondaryNavItems = next.filter(item => item.route !== '/chat');
    this.mobilePrimaryNavItems = next.filter(item => !item.externalUrl).slice(0, 3);
    const primary = new Set(this.mobilePrimaryNavItems);
    this.mobileOverflowNavItems = next.filter(item => !primary.has(item));
  }

  mobileChatsOpen = false;

  trackByNavItem(_index: number, item: ShellNavItem): string {
    return `${item.route}|${item.externalUrl || ''}|${item.label}`;
  }

  get isOverflowRouteActive(): boolean {
    const url = (this.router.url || '').split('?')[0].split('#')[0];
    return this.mobileOverflowNavItems.some(item =>
      item.route && (url === item.route || url.startsWith(item.route + '/'))
    );
  }

  get isOnChatRoute(): boolean {
    const url = this.router.url || '';
    return url === '/' || url === '/chat' || url.startsWith('/chat?') || url.startsWith('/chat#');
  }

  openMobileChat(): void {
    this.mainPanelNavigationService.setMobileChatsOpen?.(false);
    if (!this.isOnChatRoute) {
      this.router.navigate(['/chat']);
    }
  }

  toggleMobileChats(): void {
    if (this.isOnChatRoute) {
      this.mainPanelNavigationService.toggleMobileChats?.();
    } else {
      this.mainPanelNavigationService.setMobileChatsOpen?.(true);
      this.router.navigate(['/chat']);
    }
  }

  onExternalNavClick(event: MouseEvent, item: ShellNavItem): void {
    if (!item.externalUrl || !this.desktopBridge?.isDesktop) {
      return;
    }
    event.preventDefault();
    void this.desktopBridge.openCompanionWindow(item.externalUrl, item.label);
  }

  navigateFromMobileMore(route: string, externalUrl?: string, queryParams?: Record<string, string>): void {
    this.mainPanelNavigationService.setMobileChatsOpen?.(false);
    if (externalUrl) {
      if (this.desktopBridge?.isDesktop) {
        void this.desktopBridge.openCompanionWindow(externalUrl);
        return;
      }
      window.open(externalUrl, '_blank', 'noopener');
      return;
    }
    this.router.navigate([route], queryParams ? { queryParams } : undefined);
  }

  /** Route behind the header gear icon, or null when this app hosts no settings surface. */
  @Input() settingsRoute: string | null = null;

  /** Host-provided in-place settings handler. Bound = handled here, no navigation. */
  @Input() settingsClick: (() => void) | null = null;

  /** Where ModelStatusIndicator's "open staging" action goes, or null to make it inert. */
  @Input() stagingRoute: string | null = null;

  /** Legacy tab-key -> router path for this app. */
  @Input() legacyKeyMap: Record<string, string> = {};

  /** The project explorer sidebar is end-user navigation; admin surfaces can switch it off. */
  @Input() showProjectExplorer = true;

  /** True when the backend serves the slim CLI chat harness (no local RAG/graph/ingest endpoints). */
  harnessMode = false;
  private fullBackendInitialized = false;

  // Fact sheet state
  factSheets: FactSheet[] = [];
  activeFactSheet: FactSheet | null = null;

  // Active jobs tracking for notification indicator
  activeJobsCount = 0;
  activeJobs: Map<string, IngestProgressUpdate> = new Map();

  /**
   * routerLinkActiveOptions bindings. Held as stable instances rather than object literals in the
   * template so change detection does not hand RouterLinkActive a fresh object every cycle.
   */
  readonly exactMatch = { exact: true };
  readonly prefixMatch: IsActiveMatchOptions = {
    paths: 'subset',
    queryParams: 'ignored',
    fragment: 'ignored',
    matrixParams: 'ignored'
  };

  private subscriptions: Subscription[] = [];

  constructor(
    private router: Router,
    private configService: ConfigService,
    private factSheetService: FactSheetService,
    private documentService: DocumentService,
    private webSocketService: WebSocketService,
    private mainPanelNavigationService: MainPanelNavigationService,
    private themeService: ThemeService,
    private dialog: MatDialog,
    @Inject(DOCUMENT) private document: Document,
    @Optional() private appInterop?: AppInteropService,
    @Optional() private desktopBridge?: DesktopBridgeService
  ) { }

  /** Narrowed window handle for tab hand-off. */
  get window(): Window { return this.document.defaultView!; }

  ngOnInit(): void {
    if (this.appInterop && this.enableInterop) {
      this.subscriptions.push(
        this.appInterop.topology$.subscribe(topo => {
          if (!topo) {
            this._peerNavItems = [];
          } else {
            this._peerNavItems = topo.peers
              .filter(p => !p.self && !this.isSelfPeerAppId(p.appId) && p.running && p.url)
              .map(p => ({
                label: p.displayName,
                shortLabel: p.shortLabel,
                icon: p.icon,
                route: '',
                externalUrl: p.appId === 'chat-harness'
                  ? (p.deepLinks?.['chat'] || `${p.url}/#/chat`)
                  : (p.deepLinks?.['home'] || p.url)
              }));
          }
          this.recomputeNavItems();
        })
      );
    }

    // Subscribe to config updates from the backend
    const configSub = this.configService.config$.subscribe(config => {
      this.updateFavicon(config.faviconUrl);
      this.harnessMode = config.mode === 'harness' || config.mode === 'coding-tools' || config.mode === 'kourier'
        || this.persona === 'coding-tools' || this.persona === 'kourier';
    });
    this.subscriptions.push(configSub);

    // Subscribe to fact sheets
    const sheetsSub = this.factSheetService.sheets$.subscribe(sheets => {
      this.factSheets = sheets;
    });
    this.subscriptions.push(sheetsSub);

    // Subscribe to active fact sheet
    const activeSub = this.factSheetService.activeSheet$.subscribe(sheet => {
      this.activeFactSheet = sheet;
    });
    this.subscriptions.push(activeSub);

    // MainPanelNavigationService: focus whichever route this app treats as its main panel.
    const focusSub = this.mainPanelNavigationService.focusMainPanel$.subscribe(() => {
      const target = this.legacyKeyMap['sources'];
      if (target) {
        this.router.navigate([target]);
      }
    });
    this.subscriptions.push(focusSub);

    if (this.mainPanelNavigationService.mobileChatsOpen$) {
      this.subscriptions.push(
        this.mainPanelNavigationService.mobileChatsOpen$.subscribe(open => {
          this.mobileChatsOpen = open;
        })
      );
    }

    // Gate full-server probes (fact sheets, ingest jobs, WS) on backend mode so slim CLI
    // harness and standalone personas never fire requests to unmounted RAG/ingest endpoints.
    const initFullBackend = (cfg?: { mode?: string; ingestAvailable?: boolean }) => {
      const mode = cfg?.mode;
      this.harnessMode = mode === 'harness' || mode === 'coding-tools' || mode === 'kourier'
        || this.persona === 'coding-tools' || this.persona === 'kourier';
      if (this.harnessMode || this.fullBackendInitialized) return;
      this.fullBackendInitialized = true;
      this.loadFactSheets();
      const ingestSupported = this.persona !== 'contextual-intelligence'
        && mode !== 'contextual-intelligence'
        && cfg?.ingestAvailable !== false;
      if (ingestSupported) {
        this.loadActiveJobs();
        this.subscribeToJobUpdates();
      }
    };
    if (this.configService.configLoaded$) {
      this.subscriptions.push(this.configService.configLoaded$.subscribe(cfg => initFullBackend(cfg)));
    } else {
      initFullBackend(undefined);
    }
  }

  /**
   * Apply the (white-labelable) branding favicon at runtime.
   */
  private updateFavicon(url?: string): void {
    if (!url) { return; }
    const head = this.document.head;
    let link = head.querySelector<HTMLLinkElement>("link[rel='icon'][type='image/svg+xml']");
    if (!link) {
      link = this.document.createElement('link');
      link.setAttribute('rel', 'icon');
      link.setAttribute('type', 'image/svg+xml');
      head.appendChild(link);
    }
    if (link.getAttribute('href') !== url) {
      link.setAttribute('href', url);
    }
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // ACTIVE JOBS TRACKING
  // ═══════════════════════════════════════════════════════════════════════════════

  private loadActiveJobs(): void {
    this.documentService.getAllIngestTasks().subscribe({
      next: (tasks) => {
        this.activeJobs.clear();
        tasks.forEach(task => {
          if (this.isActiveJob(task)) {
            this.activeJobs.set(task.taskId, task);
          }
        });
        this.activeJobsCount = this.activeJobs.size;
      },
      error: (err) => console.error('Failed to load active jobs:', err)
    });
  }

  private subscribeToJobUpdates(): void {
    this.webSocketService.connect();

    const progressSub = this.webSocketService.subscribeToAllTasks().subscribe({
      next: (update) => {
        if (this.isActiveJob(update)) {
          this.activeJobs.set(update.taskId, update);
        } else {
          this.activeJobs.delete(update.taskId);
        }
        this.activeJobsCount = this.activeJobs.size;
      },
      error: (err) => console.error('WebSocket error:', err)
    });
    this.subscriptions.push(progressSub);
  }

  private isActiveJob(update: IngestProgressUpdate): boolean {
    return update.status === IngestStatus.IN_PROGRESS ||
           update.status === IngestStatus.PENDING;
  }

  /** Get a summary of active jobs for tooltip */
  getActiveJobsSummary(): string {
    if (this.activeJobsCount === 0) {
      return 'No active jobs';
    }
    const jobs = Array.from(this.activeJobs.values());
    const summary = jobs.slice(0, 3).map(j => j.fileName).join(', ');
    if (jobs.length > 3) {
      return `${summary} +${jobs.length - 3} more`;
    }
    return summary;
  }

  ngOnDestroy(): void {
    this.subscriptions.forEach(sub => sub.unsubscribe());
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // FACT SHEET OPERATIONS
  // ═══════════════════════════════════════════════════════════════════════════════

  loadFactSheets(): void {
    this.factSheetService.loadSheets().subscribe({
      next: () => {
        this.factSheetService.loadActiveSheet().subscribe();
      },
      error: (err) => console.error('Failed to load fact sheets:', err)
    });
  }

  selectFactSheet(sheet: FactSheet): void {
    if (sheet.id === this.activeFactSheet?.id) return;

    this.factSheetService.activateSheet(sheet.id).subscribe({
      error: (err) => console.error('Failed to activate fact sheet:', err)
    });
  }

  openCreateFactSheetDialog(): void {
    const dialogRef = this.dialog.open(CreateFactSheetDialogComponent, {
      width: '460px'
    });
    dialogRef.afterClosed().pipe(filter(Boolean)).subscribe((result: CreateFactSheetDialogResult) => {
      const request: CreateFactSheetRequest = {
        name: result.name.trim(),
        description: result.description.trim() || undefined,
        color: '#1976d2',
        icon: 'folder'
      };
      this.factSheetService.createSheet(request).subscribe({
        next: (sheet) => {
          this.factSheetService.activateSheet(sheet.id).subscribe();
        },
        error: (err) => console.error('Failed to create fact sheet:', err)
      });
    });
  }

  /**
   * Handle navigation from the index-status-banner and project-explorer.
   * Maps legacy tab keys to this app's router paths via `legacyKeyMap`.
   * Unknown keys are console.warned but never silently dropped.
   */
  handleBannerNavigation(tabName: string): void {
    const path = this.legacyKeyMap[tabName];
    if (path) {
      this.router.navigate([path]);
    } else {
      console.warn(`handleBannerNavigation: unknown key "${tabName}" — no route mapped in this app`);
    }
  }

  /**
   * Header gear: a host-bound settingsClick runs in place (no navigation, so
   * in-flight work such as a chat stream is never torn down). Without one the
   * settings route opens in a new tab, which keeps this tab's stream running.
   */
  handleSettingsClick(): void {
    if (this.settingsClick) {
      this.settingsClick();
      return;
    }
    if (this.settingsRoute) {
      this.openSettingsInNewTab();
    }
  }

  /**
   * Settings opens in a new browser tab. Navigating in-place would tear down the
   * router outlet and destroy any in-flight chat stream; the hash router makes a
   * same-origin deep link safe to hand to a second tab, and each tab gets its own
   * `sessionStorage`-scoped chat session state.
   */
  openSettingsInNewTab(): void {
    if (!this.settingsRoute) return;
    const url = `${this.document.baseURI}#${this.settingsRoute}`;
    this.window.open(url, '_blank', 'noopener');
  }

  /**
   * Model-status-indicator's "open staging" action. Model staging is an admin surface, so an
   * app that does not host it leaves `stagingRoute` null and the action is a no-op.
   */
  openModelStaging(): void {
    if (this.stagingRoute) {
      this.router.navigate([this.stagingRoute]);
    }
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // THEME
  // ═══════════════════════════════════════════════════════════════════════════════

  get isDark(): boolean {
    return this.themeService.isDark;
  }

  toggleTheme(): void {
    this.themeService.toggle();
  }
}

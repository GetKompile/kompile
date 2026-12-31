/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
import { CommonModule } from '@angular/common';
import { Component, ElementRef, NgZone, OnDestroy, OnInit, Optional, ViewChild } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, ParamMap, Router } from '@angular/router';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatChipsModule } from '@angular/material/chips';
import { MatDialog, MatDialogModule } from '@angular/material/dialog';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatSelectModule } from '@angular/material/select';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { MatTabsModule } from '@angular/material/tabs';
import { Subscription } from 'rxjs';
import { finalize } from 'rxjs/operators';
import {
  WorkspaceFolderDialogComponent,
  WorkspaceFolderDialogData,
  WorkspaceFolderDialogResult
} from '../workspace-folder-dialog/workspace-folder-dialog.component';
import {
  BlobStoresResponse,
  DiscoveredBackend,
  DiscoveredPeerEntry,
  HarnessSourceEntry,
  HarnessSourcesService,
  HuggingFaceModelCandidate,
  HuggingFaceModelEntry,
  HuggingFaceRepoInspectResponse,
  LocalModelAdapterDescriptor,
  LocalModelDiagnosticsLogRef,
  LocalModelDiagnosticsResponse,
  LocalModelDownloadJob,
  LocalModelStartJob,
  LocalModelStartStep,
  LocalModelEntry,
  LocalModelsStatusResponse,
  PeerArtifactsResponse,
  PeerArtifactTransferResult,
  PeerListEntry,
  PeerListenerStatus,
  PeerListResponse,
  PeerModelEntry,
  PeerModelsResponse,
  SourceCatalogItem,
  SourceCatalogResponse,
  SourceInstallResponse,
  SourceItemEntry,
  SourceReadResponse,
  SourceSearchHit,
  SourceSearchResponse,
  TransferResponse
} from './sources-page.service';

@Component({
  selector: 'app-sources-page',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatButtonModule,
    MatCardModule,
    MatCheckboxModule,
    MatChipsModule,
    MatDialogModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatProgressBarModule,
    MatProgressSpinnerModule,
    MatSelectModule,
    MatSlideToggleModule,
    MatSnackBarModule,
    MatTabsModule
  ],
  templateUrl: './sources-page.component.html',
  styleUrls: ['./sources-page.component.css']
})
export class SourcesPageComponent implements OnInit, OnDestroy {
  readonly allComponents = [
    'memories', 'transcripts', 'skills', 'roles',
    'prompts', 'provider-skills', 'agents', 'config', 'extensions'
  ];
  readonly sourceTypes = ['peer', 'blob-store', 'github-releases', 'github-repo', 'local-dir', 'external-harness', 'integration'];
  /** Read-only source types: their mode is fixed and they never take write overrides. */
  private readonly readOnlyTypes = new Set(['external-harness', 'github-releases', 'github-repo', 'integration']);
  private readonly githubRepoDefaultComponents = ['memories', 'skills', 'roles', 'prompts', 'agents', 'config'];
  readonly catalogKindOptions = ['all', 'local-runtime', 'backend-libs', 'extension', 'distribution'];

  // Source-backed runtimes & extensions catalog panel
  selectedCatalogSource = '';
  catalogKindFilter = 'all';
  catalogCompatibleOnly = false;
  catalogLoading = false;
  catalogBusyId = '';
  sourceCatalog: SourceCatalogResponse | null = null;
  lastSourceInstall: SourceInstallResponse | null = null;

  activeTab = 0;
  loading = false;
  autoRefresh = true;
  private pollHandle: ReturnType<typeof setInterval> | null = null;
  private silentRefreshInFlight = false;
  private destroyed = false;
  private readonly peerProbing = new Set<string>();
  busy = false;
  error = '';

  sources: HarnessSourceEntry[] = [];
  discovered: DiscoveredBackend[] = [];
  peers: PeerListResponse['peers'] = [];
  localHomeId = '';
  localKompileHome = '';
  localPlatform = '';
  localBackendProfile = '';
  localInstalledVariant = '';
  localInstalledArtifacts: string[] = [];
  localInstalledPlugins: string[] = [];
  localIdentityInitialized = false;
  localFingerprint = '';
  localTokenFile = '';
  peerStatusMap: Record<string, any> = {};

  // Backend, native runtime & plugins distribution panel
  readonly artifactFamilyOptions: Array<{ id: string; label: string; hint: string }> = [
    { id: 'local-runtime', label: 'Native Runtime', hint: 'lib/kompile-local-runtime.jar (ND4J / graph / embeddings)' },
    { id: 'backend-libs', label: 'Backend Libs', hint: 'lib/backends/* native accelerator libraries' },
    { id: 'plugins', label: 'CLI Plugins', hint: 'extensions/* installed CLI plugins' },
    { id: 'harness', label: 'Slim Harness', hint: 'launcher + cli-harness + chat-harness' },
    { id: 'cli', label: 'Full CLI', hint: 'lib/kompile-cli.jar' },
    { id: 'chat', label: 'Full Chat', hint: 'lib/kompile-chat.jar' },
    { id: 'serving', label: 'Serving', hint: 'model-serving + pipeline-serving jars' }
  ];
  readonly backendOverrideOptions = ['auto', 'cpu', 'cuda-12.6', 'cuda-12.9', 'cuda-13.1', 'vulkan', 'zluda'];
  selectedDistributionPeer = '';
  peerArtifactsLoading = false;
  peerArtifactsBusy = false;
  peerArtifactsInfo: PeerArtifactsResponse | null = null;
  selectedArtifactFamilies: Record<string, boolean> = {
    'local-runtime': true,
    'backend-libs': false,
    'plugins': true,
    'harness': false,
    'cli': false,
    'chat': false,
    'serving': false
  };
  artifactBackendOverride = 'auto';
  lastArtifactTransfer: PeerArtifactTransferResult | null = null;
  sourceHealthMap: Record<string, any> = {};
  defaultWriteTargets: Record<string, string> = {};
  offlineStorageNotice = '';
  projectConfigFile = '';
  projectNotice = '';
  readonly writableOverrideComponents = ['memories', 'transcripts', 'skills', 'roles', 'prompts', 'agents', 'config', 'extensions'];
  blobStores: BlobStoresResponse['stores'] = [];
  blobStoreHealthMap: Record<string, any> = {};

  // Add Source form
  newName = '';
  newType = 'blob-store';
  newRef = '';
  newMode = 'read-write';
  newPriority = 100;
  newPrefix = '';
  newCredential = '';
  newComponents: Record<string, boolean> = {
    memories: true, transcripts: true, skills: true, roles: true,
    prompts: true, 'provider-skills': false, agents: true, config: true, extensions: false
  };
  newDefaultWriteFor: Record<string, boolean> = {
    memories: false, transcripts: false, skills: false, roles: false,
    prompts: false, agents: false, config: false, extensions: false
  };

  // Browse & Pull/Push tab
  browseSource = 'local';
  browseComponent = 'memories';
  browsePrefix = '';
  browseQuery = '';
  browseOffset = 0;
  readonly browsePageSize = 100;
  browseTotalCount = 0;
  browseHasMore = false;
  browseItems: SourceItemEntry[] = [];
  browseLoading = false;
  selectedItem: SourceReadResponse | null = null;
  lastTransfer: TransferResponse | null = null;
  writePath = '';
  writeContent = '';
  showWritePanel = false;

  // Federated Search tab
  searchQuery = '';
  searchSource = 'all';
  searchIncludeLocal = true;
  searchComponents: Record<string, boolean> = {
    memories: true, transcripts: true, skills: true, roles: false,
    prompts: false, 'provider-skills': false, agents: false, config: false, extensions: false
  };
  searchLoading = false;
  searchResult: SourceSearchResponse | null = null;

  // Local Peer Listener state & form
  readonly listenerComponentOptions = [
    'skills', 'memories', 'roles', 'prompts', 'provider-skills',
    'agents', 'config', 'extensions', 'transcripts', 'judge-records'
  ];
  peerListener: PeerListenerStatus | null = null;
  listenerBusy = false;
  showListenerLog = false;
  listenerBind = '0.0.0.0';
  listenerPort = 7337;
  listenerComponents: Record<string, boolean> = {
    skills: true, memories: true, roles: true, prompts: false, 'provider-skills': false,
    agents: false, config: false, extensions: false, transcripts: true, 'judge-records': false
  };
  listenerAllowSearch = true;
  listenerAllowArtifacts = false;
  listenerAllowModels = false;
  listenerAllowProviders = false;
  listenerExposedProviders = '';
  listenerAllowDelete = false;
  listenerAllowJudge = false;
  listenerBroadcast = true;

  // Local & Peer Models tab state
  localModelsStatus: LocalModelsStatusResponse | null = null;
  localModels: LocalModelEntry[] = [];
  localModelsLoading = false;
  localModelBusyId = '';
  localRuntimeConfigModel = '';
  localRuntimePrefillInput = 'auto';
  localRuntimeKvInput = 'auto';
  localRuntimeChunkInput = 'auto';
  localRuntimeStreamsInput = 'auto';
  localRuntimePagedBlockInput = 'auto';
  localRuntimeDecodeDepthInput = 'auto';
  localRuntimeFailClosedInput = 'auto';
  localRuntimePagedKvInput = 'auto';
  localRuntimeMaxQueueInput = 'auto';
  localRuntimeNgramSpecInput = 'auto';
  localRuntimeKvPreemptInput = 'auto';
  localRuntimeKvHostSwapInput = 'auto';
  localRuntimePersistPrefixInput = 'auto';
  localRuntimeColdKvQuantInput = 'auto';
  localRuntimeActiveKvQuantInput = 'auto';
  localRuntimeAsyncDetokInput = 'auto';
  localRuntimeLoraHooksInput = 'auto';
  localRuntimeSaving = false;
  localAdapters: LocalModelAdapterDescriptor[] = [];
  localAdaptersModelId = '';
  localAdaptersRunning = false;
  localAdaptersMessage = '';
  localAdaptersBusy = false;
  localAdapterIdInput = '';
  localAdapterPathInput = '';
  localDiagDspInput = '';
  localDiagDspLevel = 'full';
  localDiagServingLogLevel = 'WARN';
  localDiagOpTiming = false;
  localDiagTritonVerbose = false;
  localDiagDebug = false;
  localDiagVerbose = false;
  localDiagJavacppDebug = false;
  localDiagConfigFile = '';
  localDiagRecentLogs: LocalModelDiagnosticsLogRef[] = [];
  localDiagSaving = false;
  localDiagDetailsOpen = false;
  @ViewChild('localDiagDetails') localDiagDetailsRef?: ElementRef<HTMLDetailsElement>;
  private routeSub: Subscription | null = null;
  readonly dspDiagnosticPresets: Array<{ label: string; value: string }> = [
    { label: 'Off', value: '' },
    { label: 'ALL', value: 'ALL' },
    { label: 'COMPILE,TIMING,PHASE', value: 'COMPILE,TIMING,PHASE' },
    { label: 'GRAPH_REPLAY,SEGMENT', value: 'GRAPH_REPLAY,SEGMENT' },
    { label: 'EXECUTE,TIMING', value: 'EXECUTE,TIMING' },
    { label: 'MEMORY,BACKEND', value: 'MEMORY,BACKEND' },
    { label: 'COMPILE,JIT', value: 'COMPILE,JIT' }
  ];
  hfQuery = 'Qwen2.5';
  hfGgufOnly = true;
  hfSearchLoading = false;
  hfResults: HuggingFaceModelEntry[] = [];
  hfSearched = false;
  hfCustomRepo = '';
  hfInspectLoading = false;
  hfInspectTarget = '';
  hfInspectedRepo: HuggingFaceRepoInspectResponse | null = null;
  hfDownloads: LocalModelDownloadJob[] = [];
  private readonly downloadEventSources = new Map<string, EventSource>();
  private readonly dismissedDownloadIds = new Set<string>();
  private readonly notifiedDownloadIds = new Set<string>();
  private downloadPollHandle: ReturnType<typeof setInterval> | null = null;
  localModelStarts: LocalModelStartJob[] = [];
  private readonly startEventSources = new Map<string, EventSource>();
  private readonly dismissedStartIds = new Set<string>();
  private readonly notifiedStartIds = new Set<string>();
  private readonly startJobAnchorMs = new Map<string, number>();
  private startPollHandle: ReturnType<typeof setInterval> | null = null;
  private startElapsedTickHandle: ReturnType<typeof setInterval> | null = null;
  startElapsedNowMs = Date.now();
  peerModelsResponse: PeerModelsResponse | null = null;
  peerModelsLoading = false;

  // LAN peer auto-discovery
  discoveredPeers: DiscoveredPeerEntry[] = [];
  peerDiscoverLoading = false;
  peerDiscoverScanned = false;

  // Connect Peer form
  peerName = '';
  peerAddress = '';
  peerFingerprint = '';
  peerTokenFile = '';
  peerAutoAttach = true;

  // Add Blob Store form
  blobName = '';
  blobProvider = 'filesystem';
  blobLocalPath = '';
  blobEndpoint = '';
  blobBucket = '';
  blobRegion = 'auto';
  blobPrefix = '';
  blobFingerprint = '';
  blobSecretFile = '';
  blobUseEnvCredentials = false;
  blobReadOnly = false;
  blobAutoAttach = true;

  constructor(
    private readonly api: HarnessSourcesService,
    private readonly snackBar: MatSnackBar,
    @Optional() private readonly dialog?: MatDialog,
    @Optional() private readonly route?: ActivatedRoute,
    @Optional() private readonly ngZone?: NgZone,
    @Optional() private readonly router?: Router
  ) {}

  browseDirectoryFor(target: 'sourceRef' | 'blobLocalPath'): void {
    if (!this.dialog || this.busy) return;
    const current = target === 'sourceRef' ? this.newRef : this.blobLocalPath;
    const ref = this.dialog.open<WorkspaceFolderDialogComponent, WorkspaceFolderDialogData, WorkspaceFolderDialogResult>(
      WorkspaceFolderDialogComponent,
      {
        width: '640px',
        maxWidth: '94vw',
        data: {
          mode: 'pick-path',
          includeHidden: true,
          initialPath: current.trim() || undefined,
          title: target === 'sourceRef' ? 'Select Source Directory' : 'Select Blob Store Directory',
          subtitle: 'Choose a local or mounted directory on this host.',
          confirmLabel: 'Select Directory'
        }
      }
    );
    ref.afterClosed().subscribe(result => {
      if (!result?.path) return;
      if (target === 'sourceRef') this.newRef = result.path;
      else this.blobLocalPath = result.path;
    });
  }

  /** Project directory sources are scoped to (github-repo sources live in <project>/.kompile). */
  get projectDirectory(): string {
    return this.api.projectDirectory;
  }

  pickProject(): void {
    if (!this.dialog || this.busy) return;
    const ref = this.dialog.open<WorkspaceFolderDialogComponent, WorkspaceFolderDialogData, WorkspaceFolderDialogResult>(
      WorkspaceFolderDialogComponent,
      {
        width: '640px',
        maxWidth: '94vw',
        data: {
          mode: 'pick-path',
          includeHidden: false,
          initialPath: this.projectDirectory || undefined,
          title: 'Select Project Directory',
          subtitle: 'Project-scoped sources (GitHub repositories) are stored in and pulled into <project>/.kompile.',
          confirmLabel: 'Use Project'
        }
      }
    );
    ref.afterClosed().subscribe(result => {
      if (result?.path) this.setProject(result.path);
    });
  }

  clearProject(): void {
    this.setProject('');
  }

  private setProject(path: string): void {
    this.api.projectDirectory = path;
    this.browseSource = 'local';
    this.browseItems = [];
    this.selectedItem = null;
    this.sourceHealthMap = {};
    this.refreshAll();
  }

  isReadOnlyType(type: string): boolean {
    return this.readOnlyTypes.has(type);
  }

  ngOnInit(): void {
    this.refreshAll(false);
    if (this.route?.queryParamMap) {
      this.routeSub = this.route.queryParamMap.subscribe(params => {
        this.applyRouteQueryParams(params);
      });
    } else {
      this.applyHashQueryParams();
    }
    this.configurePolling();
  }

  ngOnDestroy(): void {
    this.destroyed = true;
    this.stopPolling();
    this.closeAllDownloadStreams();
    this.closeAllStartStreams();
    if (this.routeSub) {
      this.routeSub.unsubscribe();
      this.routeSub = null;
    }
  }

  onLocalDiagDetailsToggle(event: Event): void {
    const target = event.target as HTMLDetailsElement | null;
    if (target) {
      this.localDiagDetailsOpen = target.open;
    }
  }

  private applyRouteQueryParams(params: ParamMap): void {
    const tab = (params.get('tab') || '').trim().toLowerCase();
    const section = (params.get('section') || '').trim().toLowerCase();
    const kind = (params.get('kind') || '').trim().toLowerCase();
    this.applyDeepLink(tab, section, kind);
  }

  private applyHashQueryParams(): void {
    const hash = typeof window !== 'undefined' ? (window.location?.hash || '') : '';
    const qIdx = hash.indexOf('?');
    if (qIdx < 0) return;
    const sp = new URLSearchParams(hash.slice(qIdx + 1));
    this.applyDeepLink(
      (sp.get('tab') || '').trim().toLowerCase(),
      (sp.get('section') || '').trim().toLowerCase(),
      (sp.get('kind') || '').trim().toLowerCase(),
    );
  }

  private applyDeepLink(tab: string, section: string, kind = ''): void {
    const openDiagnostics = section === 'diagnostics' || section === 'log-level' || section === 'logging';
    if (kind && this.catalogKindOptions.includes(kind) && this.catalogKindFilter !== kind) {
      this.catalogKindFilter = kind;
      if (this.selectedCatalogSource) {
        this.refreshSourceCatalog();
      }
    }
    if ((tab === 'local-models' || tab === 'models' || openDiagnostics) && this.router) {
      void this.router.navigate(['/models'], {
        queryParams: openDiagnostics ? { section: 'diagnostics' } : undefined,
        replaceUrl: true
      });
      return;
    }

    let targetTab: number | null = null;
    if (tab === 'sources' || tab === '0') targetTab = 0;
    else if (tab === 'browse' || tab === '1') targetTab = 1;
    else if (tab === 'search' || tab === '2') targetTab = 2;
    else if (tab === 'peers' || tab === '3') targetTab = 3;
    else if (tab === 'peer-models' || tab === 'local-models' || tab === 'models' || tab === '4' || openDiagnostics) targetTab = 4;

    if (targetTab !== null && targetTab !== this.activeTab) {
      this.onTabChange(targetTab);
    }
  }

  toggleAutoRefresh(): void {
    this.configurePolling();
  }

  onTabChange(index: number): void {
    this.activeTab = index;
    if (index === 1 && this.browseItems.length === 0) {
      this.loadBrowseItems();
    } else if (index === 3) {
      this.probeAllPeers(true);
    } else if (index === 4) {
      this.refreshPeerModels(true);
    }
  }

  private configurePolling(): void {
    this.stopPolling();
    if (this.autoRefresh) {
      const startInterval = () => {
        this.pollHandle = setInterval(() => {
          if (this.destroyed || document.visibilityState === 'hidden' || this.loading || this.busy
              || this.listenerBusy || this.silentRefreshInFlight) return;
          this.runInZone(() => this.refreshAll(true));
        }, 10_000);
      };
      if (this.ngZone) {
        this.ngZone.runOutsideAngular(startInterval);
      } else {
        startInterval();
      }
    }
  }

  private stopPolling(): void {
    if (this.pollHandle !== null) {
      clearInterval(this.pollHandle);
      this.pollHandle = null;
    }
  }

  refreshAll(silent = false): void {
    if (this.destroyed) return;
    if (silent) {
      if (this.silentRefreshInFlight) return;
      this.silentRefreshInFlight = true;
    } else {
      this.loading = true;
      this.error = '';
    }
    let pendingSilent = silent ? 4 : 0;
    const markSilentDone = () => {
      if (!silent) return;
      pendingSilent = Math.max(0, pendingSilent - 1);
      if (pendingSilent === 0) {
        this.silentRefreshInFlight = false;
      }
    };
    this.api.status(silent).pipe(finalize(() => {
      if (!silent) this.loading = false;
      markSilentDone();
    })).subscribe({
      next: res => {
        if (this.destroyed) return;
        this.sources = res.sources || [];
        this.discovered = (res.discovered || []).filter(d => !d.alreadyAttached && !d.autoDetected);
        this.defaultWriteTargets = res.defaultWriteTargets || {};
        this.offlineStorageNotice = res.offlineStorageNotice || '';
        this.projectConfigFile = res.projectConfigFile || '';
        this.projectNotice = res.projectConfigError || res.projectIgnoredNotice || '';
        if (this.browseSource === 'local' && this.sources.length > 0) {
          this.browseSource = this.sources[0].name;
          if (this.sources[0].components?.length > 0 && !this.sources[0].components.includes(this.browseComponent)) {
            this.browseComponent = this.sources[0].components[0];
          }
        }
      },
      error: err => { if (!silent && !this.destroyed) this.error = this.errMsg(err, 'Could not load harness sources.'); }
    });
    this.api.listPeers(silent).pipe(finalize(markSilentDone)).subscribe({
      next: res => {
        if (this.destroyed) return;
        if (res.localHomeId) this.localHomeId = res.localHomeId;
        if (res.localKompileHome) this.localKompileHome = res.localKompileHome;
        if (res.localPlatform) this.localPlatform = res.localPlatform;
        if (res.localBackendProfile) this.localBackendProfile = res.localBackendProfile;
        if (res.localInstalledVariant !== undefined) this.localInstalledVariant = res.localInstalledVariant || '';
        if (Array.isArray(res.localInstalledArtifacts)) this.localInstalledArtifacts = res.localInstalledArtifacts;
        if (Array.isArray(res.localInstalledPlugins)) this.localInstalledPlugins = res.localInstalledPlugins;
        this.localIdentityInitialized = !!res.localIdentityInitialized;
        this.localFingerprint = res.localFingerprint || '';
        this.localTokenFile = res.localTokenFile || '';
        this.peers = res.peers || [];
        if (this.activeTab === 3 && this.peers.length > 0) {
          this.probeAllPeers(true);
        }
      },
      error: () => { /* Peer store optional */ }
    });
    this.api.getPeerListenerStatus(silent).pipe(finalize(markSilentDone)).subscribe({
      next: res => { if (!this.destroyed) this.applyListenerStatus(res); },
      error: () => { /* Listener status optional */ }
    });
    this.api.listBlobStores(silent).pipe(finalize(markSilentDone)).subscribe({
      next: res => { if (!this.destroyed) this.blobStores = res.stores || []; },
      error: () => { /* Blob store optional */ }
    });
  }

  probeAllPeers(silent = false): void {
    for (const p of this.peers || []) {
      const name = this.peerKey(p);
      if (!name || this.peerProbing.has(name)) continue;
      this.peerProbing.add(name);
      this.api.peerStatus(name, true)
        .pipe(finalize(() => this.peerProbing.delete(name)))
        .subscribe({
          next: res => { this.peerStatusMap[name] = res; },
          error: err => { this.peerStatusMap[name] = { ok: false, error: this.errMsg(err, 'Unreachable') }; }
        });
    }
    if (!silent && this.peers && this.peers.length > 0) {
      this.notify(`Checking reachability of ${this.peers.length} peer(s)…`);
    }
  }

  isProbingPeer(name: string): boolean {
    return this.peerProbing.has(name);
  }

  get browseSourceOptions(): string[] {
    return ['local', ...this.sources.map(s => s.name)];
  }

  get selectedBrowseEntry(): HarnessSourceEntry | undefined {
    return this.sources.find(s => s.name === this.browseSource);
  }

  get canWriteSelectedSource(): boolean {
    if (this.browseSource === 'local') return true;
    const entry = this.selectedBrowseEntry;
    return !!entry && entry.enabled && entry.mode !== 'read-only';
  }

  autoAttachAll(): void {
    this.busy = true;
    this.api.autoAttach(true).pipe(finalize(() => this.busy = false)).subscribe({
      next: res => {
        this.notify(`Attached ${res.attachedCount ?? 0} source(s)`);
        this.refreshAll();
      },
      error: err => this.error = this.errMsg(err, 'Auto-attach failed.')
    });
  }

  attachDiscovered(item: DiscoveredBackend): void {
    this.busy = true;
    this.api.addSource({
      name: item.suggestedName,
      type: item.type,
      ref: item.ref,
      mode: item.mode,
      components: item.components,
      description: item.detail
    }).pipe(finalize(() => this.busy = false)).subscribe({
      next: () => {
        this.notify(`Attached source '${item.suggestedName}'`);
        this.refreshAll();
      },
      error: err => this.error = this.errMsg(err, 'Could not attach source.')
    });
  }

  addSource(): void {
    const picked = this.allComponents.filter(c => this.newComponents[c]);
    if (!this.newName.trim() || !this.newRef.trim()) {
      this.error = 'Name and target ref are required.';
      return;
    }
    this.busy = true;
    this.error = '';
    const isGitHub = this.newType === 'github-releases';
    const isGitHubRepo = this.newType === 'github-repo';
    const isIntegration = this.newType === 'integration';
    if (isGitHubRepo && !this.projectDirectory) {
      this.busy = false;
      this.error = 'GitHub repository sources belong to a project: select a project directory first.';
      return;
    }
    const isReadOnly = this.isReadOnlyType(this.newType) || this.newMode === 'read-only';
    const defaultWrites = isReadOnly
      ? []
      : this.writableOverrideComponents.filter(c => this.newDefaultWriteFor[c]);
    const components = isGitHub ? ['extensions']
      : isIntegration ? ['memories']
      : isGitHubRepo ? (picked.length > 0 ? picked.filter(c => c !== 'transcripts') : this.githubRepoDefaultComponents)
      : (picked.length > 0 ? picked : ['memories', 'transcripts']);
    const credential = isGitHubRepo ? this.newCredential.trim() : '';
    this.api.addSource({
      name: this.newName.trim(),
      type: this.newType,
      ref: this.newRef.trim(),
      mode: isGitHub || isGitHubRepo || isIntegration ? 'read-only' : this.newMode,
      components: components.length > 0 ? components : this.githubRepoDefaultComponents,
      priority: this.newPriority,
      prefix: this.newPrefix.trim() || undefined,
      ...(credential ? { credential } : {}),
      ...(defaultWrites.length > 0 ? { defaultWriteFor: defaultWrites } : {})
    }).pipe(finalize(() => this.busy = false)).subscribe({
      next: res => {
        this.notify(res?.offlineStorageNotice || `Added source '${this.newName.trim()}'`);
        this.newName = '';
        this.newRef = '';
        this.newPrefix = '';
        this.newCredential = '';
        for (const c of this.writableOverrideComponents) this.newDefaultWriteFor[c] = false;
        this.refreshAll();
      },
      error: err => this.error = this.errMsg(err, 'Failed to add source.')
    });
  }

  canOverrideWrites(src: HarnessSourceEntry): boolean {
    return src.enabled && src.mode !== 'read-only' && !this.isReadOnlyType(src.type);
  }

  isDefaultWriteTarget(src: HarnessSourceEntry, component: string): boolean {
    return (src.defaultWriteFor || []).some(c => c.toLowerCase() === component.toLowerCase());
  }

  toggleDefaultWrite(src: HarnessSourceEntry, component: string): void {
    if (!this.canOverrideWrites(src) || this.busy) return;
    const current = new Set((src.defaultWriteFor || []).map(c => c.toLowerCase()));
    const key = component.toLowerCase();
    if (current.has(key)) current.delete(key);
    else current.add(key);
    const next = Array.from(current);
    this.busy = true;
    this.error = '';
    this.api.configureSource(src.name, { defaultWriteFor: next })
      .pipe(finalize(() => this.busy = false))
      .subscribe({
        next: res => {
          if (next.length > 0 && res?.offlineStorageNotice) {
            this.notify(res.offlineStorageNotice);
          } else {
            this.notify(next.length > 0
              ? `${src.name} now handles default writes for: ${next.join(', ')}`
              : `${src.name} reset to local-disk writes by default`);
          }
          this.refreshAll();
        },
        error: err => this.error = this.errMsg(err, 'Failed to update remote write overrides.')
      });
  }

  resetDefaultWrites(src: HarnessSourceEntry): void {
    if (this.busy) return;
    this.busy = true;
    this.error = '';
    this.api.configureSource(src.name, { defaultWriteFor: [] })
      .pipe(finalize(() => this.busy = false))
      .subscribe({
        next: () => {
          this.notify(`Reset '${src.name}' — components now write to local disk by default.`);
          this.refreshAll();
        },
        error: err => this.error = this.errMsg(err, 'Failed to reset storage override.')
      });
  }

  toggleSourceEnabled(src: HarnessSourceEntry): void {
    this.busy = true;
    this.api.configureSource(src.name, { enabled: !src.enabled })
      .pipe(finalize(() => this.busy = false))
      .subscribe({
        next: () => {
          this.notify(`${src.name} ${!src.enabled ? 'enabled' : 'disabled'}`);
          this.refreshAll();
        },
        error: err => this.error = this.errMsg(err, 'Update failed.')
      });
  }

  removeSource(name: string): void {
    this.busy = true;
    this.api.removeSource(name).pipe(finalize(() => this.busy = false)).subscribe({
      next: () => {
        this.notify(`Removed source '${name}'`);
        this.refreshAll();
      },
      error: err => this.error = this.errMsg(err, 'Remove failed.')
    });
  }

  testSource(name?: string): void {
    this.busy = true;
    this.api.testSources(name).pipe(finalize(() => this.busy = false)).subscribe({
      next: res => {
        for (const r of (res.results || [])) {
          if (r.id) this.sourceHealthMap[r.id] = r;
        }
        this.notify(res.ok ? 'Source check passed' : 'One or more sources reported errors');
      },
      error: err => this.error = this.errMsg(err, 'Connectivity check failed.')
    });
  }

  pinAutoDetected(src: HarnessSourceEntry): void {
    this.busy = true;
    this.api.addSource({
      name: src.name,
      type: src.type,
      ref: src.ref,
      mode: src.mode || 'read-only',
      components: src.components,
      priority: src.priority,
      description: src.description
    }).pipe(finalize(() => this.busy = false)).subscribe({
      next: () => {
        this.notify(`Pinned '${src.name}' to sources.json`);
        this.refreshAll();
      },
      error: err => this.error = this.errMsg(err, 'Could not pin source.')
    });
  }

  openInBrowser(sourceName: string, component?: string): void {
    this.browseSource = sourceName;
    if (component) {
      this.browseComponent = component;
    } else {
      const target = this.sources.find(s => s.name === sourceName);
      if (target && target.components?.length > 0 && !target.components.includes(this.browseComponent)) {
        this.browseComponent = target.components[0];
      }
    }
    this.browseOffset = 0;
    this.activeTab = 1;
    this.loadBrowseItems(true);
  }

  loadBrowseItems(resetPage = true): void {
    if (resetPage) {
      this.browseOffset = 0;
    }
    this.browseLoading = true;
    this.error = '';
    this.selectedItem = null;
    this.lastTransfer = null;
    this.api.listItems(
      this.browseSource,
      this.browseComponent,
      this.browsePrefix,
      this.browseQuery,
      this.browseOffset,
      this.browsePageSize
    )
      .pipe(finalize(() => this.browseLoading = false))
      .subscribe({
        next: res => {
          this.browseItems = res.items || [];
          this.browseTotalCount = res.totalCount ?? this.browseItems.length;
          this.browseOffset = res.offset ?? this.browseOffset;
          this.browseHasMore = !!res.hasMore;
        },
        error: err => {
          this.browseItems = [];
          this.browseTotalCount = 0;
          this.browseHasMore = false;
          this.error = this.errMsg(err, 'Could not list component items.');
        }
      });
  }

  prevBrowsePage(): void {
    if (this.browseOffset <= 0 || this.browseLoading) return;
    this.browseOffset = Math.max(0, this.browseOffset - this.browsePageSize);
    this.loadBrowseItems(false);
  }

  nextBrowsePage(): void {
    if (!this.browseHasMore || this.browseLoading) return;
    this.browseOffset += this.browsePageSize;
    this.loadBrowseItems(false);
  }

  get browseRangeLabel(): string {
    if (this.browseTotalCount <= 0 || this.browseItems.length === 0) return '0 items';
    const start = this.browseOffset + 1;
    const end = this.browseOffset + this.browseItems.length;
    return `${start}–${end} of ${this.browseTotalCount}`;
  }

  readItem(path: string, offset = 1): void {
    this.readFromSource(this.browseSource, this.browseComponent, path, offset);
  }

  readFromSource(source: string, component: string, path: string, offset = 1): void {
    this.busy = true;
    this.error = '';
    this.api.readItem(source, component, path, offset, 200)
      .pipe(finalize(() => this.busy = false))
      .subscribe({
        next: res => {
          if (offset > 1 && this.selectedItem && this.selectedItem.path === path && this.selectedItem.source === source) {
            this.selectedItem = {
              ...res,
              content: this.selectedItem.content + '\n' + res.content,
              offset: this.selectedItem.offset,
              returnedLines: this.selectedItem.returnedLines + res.returnedLines
            };
          } else {
            this.selectedItem = res;
          }
        },
        error: err => this.error = this.errMsg(err, 'Could not read item.')
      });
  }

  loadMoreSelected(): void {
    if (!this.selectedItem || !this.selectedItem.truncated) return;
    const nextOffset = this.selectedItem.offset + this.selectedItem.returnedLines;
    this.readFromSource(this.selectedItem.source, this.selectedItem.component, this.selectedItem.path, nextOffset);
  }

  pullItems(source: string, components: string[], paths: string[], apply: boolean): void {
    this.busy = true;
    this.error = '';
    this.api.pull(source, components, paths, apply)
      .pipe(finalize(() => this.busy = false))
      .subscribe({
        next: res => {
          this.lastTransfer = res;
          this.notify(apply
            ? `Pulled ${res.itemCount} item(s) from '${source}' into local Kompile home`
            : `Preview: ${res.itemCount} item(s) would be pulled from '${source}'`);
        },
        error: err => this.error = this.errMsg(err, 'Pull failed.')
      });
  }

  pushItems(source: string, components: string[], paths: string[], apply: boolean): void {
    this.busy = true;
    this.error = '';
    this.api.push(source, components, paths, apply)
      .pipe(finalize(() => this.busy = false))
      .subscribe({
        next: res => {
          this.lastTransfer = res;
          this.notify(apply
            ? `Pushed ${res.itemCount} local item(s) to '${source}'`
            : `Preview: ${res.itemCount} local item(s) would be pushed to '${source}'`);
          if (apply && this.browseSource === source) {
            this.loadBrowseItems();
          }
        },
        error: err => this.error = this.errMsg(err, 'Push failed.')
      });
  }

  writeComponentItem(): void {
    if (!this.writePath.trim()) {
      this.error = 'Relative item path is required (e.g. feedback_note.md or my-skill/SKILL.md).';
      return;
    }
    this.busy = true;
    this.error = '';
    this.api.writeItem(this.browseSource, this.browseComponent, this.writePath.trim(), this.writeContent)
      .pipe(finalize(() => this.busy = false))
      .subscribe({
        next: () => {
          this.notify(`Wrote ${this.browseComponent}/${this.writePath.trim()} to '${this.browseSource}'`);
          this.showWritePanel = false;
          this.writePath = '';
          this.writeContent = '';
          this.loadBrowseItems();
        },
        error: err => this.error = this.errMsg(err, 'Write failed.')
      });
  }

  runSearch(): void {
    if (!this.searchQuery.trim()) return;
    const comps = this.allComponents.filter(c => this.searchComponents[c]);
    this.searchLoading = true;
    this.error = '';
    this.api.search(this.searchQuery.trim(), comps, this.searchSource, this.searchIncludeLocal, 40)
      .pipe(finalize(() => this.searchLoading = false))
      .subscribe({
        next: res => this.searchResult = res,
        error: err => this.error = this.errMsg(err, 'Search failed.')
      });
  }

  openSearchHit(hit: SourceSearchHit): void {
    this.readFromSource(hit.source, hit.component, hit.path, Math.max(1, hit.line - 10));
  }

  initLocalPeerIdentity(): void {
    this.busy = true;
    this.api.initPeerIdentity().pipe(finalize(() => this.busy = false)).subscribe({
      next: () => {
        this.notify('Initialized local TLS peer identity');
        this.refreshAll();
      },
      error: err => this.error = this.errMsg(err, 'Failed to initialize peer identity.')
    });
  }

  scanLanPeers(silent = false): void {
    this.peerDiscoverLoading = true;
    if (!silent) this.error = '';
    this.api.discoverPeers(1200, silent)
      .pipe(finalize(() => {
        this.peerDiscoverLoading = false;
        this.peerDiscoverScanned = true;
      }))
      .subscribe({
        next: res => {
          this.discoveredPeers = res.discovered || [];
          if (!silent) {
            this.notify(this.discoveredPeers.length > 0
              ? `Found ${this.discoveredPeers.length} broadcasting peer(s) on the network`
              : 'No broadcasting peers found on the LAN');
          }
        },
        error: err => {
          if (!silent) this.error = this.errMsg(err, 'LAN peer scan failed.');
        }
      });
  }

  connectDiscoveredPeer(d: DiscoveredPeerEntry): void {
    const name = d.suggestedName || d.hostname || 'peer';
    this.busy = true;
    this.error = '';
    this.api.addPeer({
      name,
      address: d.address,
      autoAttachSource: this.peerAutoAttach
    }).pipe(finalize(() => this.busy = false)).subscribe({
      next: res => {
        const rec = res?.reciprocal;
        if (rec?.registered && rec?.mode === 'bilateral') {
          this.notify(`Connected bilaterally with peer '${name}' (${d.address})`);
        } else {
          this.notify(`Connected to discovered peer '${name}' (${d.address})`);
        }
        this.refreshAll();
        this.scanLanPeers(true);
      },
      error: err => this.error = this.errMsg(err, `Could not connect to peer '${name}'.`)
    });
  }

  connectPeer(): void {
    if (!this.peerName.trim() || !this.peerAddress.trim()) {
      this.error = 'Peer name and tls:// address are required (fingerprint and token file are optional — auto-pulled if left blank).';
      return;
    }
    this.busy = true;
    this.error = '';
    const body: { name: string; address: string; fingerprint?: string; tokenFile?: string; autoAttachSource: boolean } = {
      name: this.peerName.trim(),
      address: this.peerAddress.trim(),
      autoAttachSource: this.peerAutoAttach
    };
    if (this.peerFingerprint.trim()) body.fingerprint = this.peerFingerprint.trim();
    if (this.peerTokenFile.trim()) body.tokenFile = this.peerTokenFile.trim();
    this.api.addPeer(body).pipe(finalize(() => this.busy = false)).subscribe({
      next: res => {
        const rec = res?.reciprocal;
        if (rec?.registered && rec?.mode === 'bilateral') {
          this.notify(`Connected bilaterally with peer '${this.peerName.trim()}'`);
        } else {
          this.notify(`Connected to peer '${this.peerName.trim()}'`);
        }
        this.peerName = '';
        this.peerAddress = '';
        this.peerFingerprint = '';
        this.peerTokenFile = '';
        this.refreshAll();
      },
      error: err => this.error = this.errMsg(err, 'Could not connect to peer.')
    });
  }

  checkPeer(name: string): void {
    this.busy = true;
    this.api.peerStatus(name).pipe(finalize(() => this.busy = false)).subscribe({
      next: res => {
        this.peerStatusMap[name] = res;
        this.notify(res.ok ? `Peer '${name}' is reachable` : `Peer '${name}' reported an error`);
      },
      error: err => {
        this.peerStatusMap[name] = { ok: false, error: this.errMsg(err, 'Unreachable') };
      }
    });
  }

  removePeer(name: string): void {
    this.busy = true;
    this.api.removePeer(name).pipe(finalize(() => this.busy = false)).subscribe({
      next: () => {
        this.notify(`Removed peer '${name}'`);
        this.refreshAll();
      },
      error: err => this.error = this.errMsg(err, 'Could not remove peer.')
    });
  }

  peerKey(p: { name?: string; peer?: string }): string {
    return p.name || p.peer || '';
  }

  peerBackendLabel(p: PeerListEntry): string {
    const st = this.peerStatusMap[this.peerKey(p)];
    const platform = st?.platform || p.remotePlatform || '';
    const backend = st?.backendProfile || p.remoteBackendProfile || '';
    if (platform && backend) return `${platform} · ${backend}`;
    return backend || platform || '';
  }

  peerPluginsList(p: PeerListEntry): string[] {
    const st = this.peerStatusMap[this.peerKey(p)];
    if (Array.isArray(st?.installedPlugins)) return st.installedPlugins;
    return Array.isArray(p.remoteInstalledPlugins) ? p.remoteInstalledPlugins : [];
  }

  peerArtifactsList(p: PeerListEntry): string[] {
    const st = this.peerStatusMap[this.peerKey(p)];
    if (Array.isArray(st?.installedArtifacts)) return st.installedArtifacts;
    return Array.isArray(p.remoteInstalledArtifacts) ? p.remoteInstalledArtifacts : [];
  }

  peerAllowsArtifactPush(p: PeerListEntry): boolean | undefined {
    const st = this.peerStatusMap[this.peerKey(p)];
    if (st && typeof st.allowArtifacts === 'boolean') return st.allowArtifacts;
    return p.remoteAllowArtifacts;
  }

  openPeerDistribution(name: string): void {
    if (this.selectedDistributionPeer === name && this.peerArtifactsInfo) {
      this.selectedDistributionPeer = '';
      this.peerArtifactsInfo = null;
      this.lastArtifactTransfer = null;
      return;
    }
    this.selectedDistributionPeer = name;
    this.lastArtifactTransfer = null;
    this.refreshPeerArtifacts(name);
  }

  refreshPeerArtifacts(name = this.selectedDistributionPeer): void {
    if (!name) return;
    this.peerArtifactsLoading = true;
    this.error = '';
    this.api.peerArtifacts(name)
      .pipe(finalize(() => this.peerArtifactsLoading = false))
      .subscribe({
        next: res => {
          this.peerArtifactsInfo = res;
          if (res.local) {
            this.localPlatform = res.local.platform || this.localPlatform;
            this.localBackendProfile = res.local.backendProfile || this.localBackendProfile;
            this.localInstalledArtifacts = res.local.installedFamilies || this.localInstalledArtifacts;
            this.localInstalledPlugins = res.local.installedPlugins || this.localInstalledPlugins;
          }
          if (res.remote) {
            this.peerStatusMap[name] = {
              ...(this.peerStatusMap[name] || {}),
              ok: true,
              platform: res.remote.platform,
              backendProfile: res.remote.backendProfile,
              allowArtifacts: res.remote.allowArtifacts,
              installedArtifacts: res.remote.installedFamilies,
              installedPlugins: res.remote.installedPlugins
            };
          }
        },
        error: err => {
          this.peerArtifactsInfo = null;
          this.error = this.errMsg(err, `Could not inspect artifacts on peer '${name}'.`);
        }
      });
  }

  transferPeerArtifacts(direction: 'pull' | 'push', apply: boolean): void {
    if (!this.selectedDistributionPeer) return;
    const picked = this.artifactFamilyOptions
      .map(o => o.id)
      .filter(id => this.selectedArtifactFamilies[id]);
    if (picked.length === 0) {
      this.error = 'Select at least one runtime, library, or plugin family to transfer.';
      return;
    }
    this.peerArtifactsBusy = true;
    this.error = '';
    this.api.transferPeerArtifacts(this.selectedDistributionPeer, {
      direction,
      artifacts: picked,
      backend: this.artifactBackendOverride || 'auto',
      apply
    }).pipe(finalize(() => this.peerArtifactsBusy = false)).subscribe({
      next: res => {
        this.lastArtifactTransfer = res;
        const count = res.artifacts?.items?.length || 0;
        const verb = direction === 'pull' ? (apply ? 'Pulled' : 'Preview pull:') : (apply ? 'Pushed' : 'Preview push:');
        this.notify(`${verb} ${count} artifact file(s) (${picked.join(', ')})`);
        if (apply) {
          this.refreshPeerArtifacts(this.selectedDistributionPeer);
          this.refreshAll(true);
        }
      },
      error: err => this.error = this.errMsg(err, `Artifact ${direction} failed.`)
    });
  }

  formatBytes(bytes: number): string {
    if (!Number.isFinite(bytes) || bytes < 0) return '0 B';
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
    if (bytes < 1024 * 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
    return `${(bytes / (1024 * 1024 * 1024 * 1024)).toFixed(2)} TB`;
  }

  supportsArtifactCatalog(s: HarnessSourceEntry): boolean {
    return s.type === 'blob-store' || s.type === 'github-releases' || s.type === 'local-dir';
  }

  openSourceCatalog(name: string): void {
    if (this.selectedCatalogSource === name && this.sourceCatalog) {
      this.closeSourceCatalog();
      return;
    }
    this.selectedCatalogSource = name;
    this.lastSourceInstall = null;
    this.refreshSourceCatalog(name);
  }

  closeSourceCatalog(): void {
    this.selectedCatalogSource = '';
    this.sourceCatalog = null;
    this.lastSourceInstall = null;
  }

  refreshSourceCatalog(name = this.selectedCatalogSource): void {
    if (!name) return;
    this.catalogLoading = true;
    this.error = '';
    this.api.getSourceCatalog(name, this.catalogKindFilter)
      .pipe(finalize(() => this.catalogLoading = false))
      .subscribe({
        next: res => {
          this.sourceCatalog = res;
        },
        error: err => {
          this.sourceCatalog = null;
          this.error = this.errMsg(err, `Could not load installable catalog from '${name}'.`);
        }
      });
  }

  get filteredCatalogItems(): SourceCatalogItem[] {
    const items = this.sourceCatalog?.items || [];
    if (!this.catalogCompatibleOnly) return items;
    return items.filter(item => item.compatible);
  }

  installCatalogItem(item: SourceCatalogItem, apply: boolean): void {
    if (!this.selectedCatalogSource) return;
    if (apply && !item.compatible) {
      this.error = `Cannot install '${item.id}' on this host (${item.platform} / ${item.backend} is incompatible with ${this.sourceCatalog?.localPlatform || 'this platform'}).`;
      return;
    }
    this.catalogBusyId = item.id;
    this.error = '';
    this.api.installFromSource(this.selectedCatalogSource, {
      artifactId: item.id,
      kind: item.kind,
      backend: item.backend && item.backend !== 'any' ? item.backend : 'auto',
      replace: true,
      apply
    }).pipe(finalize(() => this.catalogBusyId = '')).subscribe({
      next: res => {
        this.lastSourceInstall = res;
        if (res.ok === false) {
          this.error = res.message || `Artifact '${item.id}' is not compatible with this host.`;
          return;
        }
        this.notify(res.message || (apply ? `Installed ${item.id}` : `Preview ready for ${item.id}`));
        if (apply) {
          this.refreshAll(true);
        }
      },
      error: err => this.error = this.errMsg(err, `Could not ${apply ? 'install' : 'preview'} '${item.id}'.`)
    });
  }

  isInvalidPeer(p: { name?: string; peer?: string; selfPeer?: boolean; validSyncPeer?: boolean }): boolean {
    if (p.selfPeer || p.validSyncPeer === false) return true;
    const st = this.peerStatusMap[this.peerKey(p)];
    return !!(st && (st.selfPeer || st.validSyncPeer === false));
  }

  peerInvalidReason(p: { name?: string; peer?: string; invalidReason?: string; duplicateOf?: string }): string {
    const st = this.peerStatusMap[this.peerKey(p)];
    if (st?.invalidReason) return st.invalidReason;
    if (p.invalidReason) return p.invalidReason;
    if (p.duplicateOf) return `Duplicate of '${p.duplicateOf}'`;
    return 'Points to this same Kompile home (not a valid sync peer)';
  }

  refreshPeerListener(): void {
    this.listenerBusy = true;
    this.api.getPeerListenerStatus().pipe(finalize(() => this.listenerBusy = false)).subscribe({
      next: res => this.applyListenerStatus(res),
      error: err => this.error = this.errMsg(err, 'Could not read peer listener status.')
    });
  }

  startPeerListener(): void {
    const selected = this.listenerComponentOptions.filter(c => this.listenerComponents[c]);
    if (selected.length === 0) {
      this.error = 'Select at least one component family for the peer listener.';
      return;
    }
    const port = Math.floor(Number(this.listenerPort) || 7337);
    if (port < 1 || port > 65535) {
      this.error = 'Listener port must be between 1 and 65535.';
      return;
    }
    this.listenerBusy = true;
    this.error = '';
    const exposedProviders = this.listenerAllowProviders
      ? this.listenerExposedProviders.split(',').map(s => s.trim()).filter(Boolean)
      : [];
    this.api.startPeerListener({
      bind: this.listenerBind.trim() || '0.0.0.0',
      port,
      components: selected,
      allowSearch: this.listenerAllowSearch,
      allowArtifacts: this.listenerAllowArtifacts,
      allowModels: this.listenerAllowModels,
      allowProviders: this.listenerAllowProviders,
      exposedProviders,
      allowDelete: this.listenerAllowDelete,
      allowJudge: this.listenerAllowJudge,
      autoInit: true,
      broadcast: this.listenerBroadcast
    }).pipe(finalize(() => this.listenerBusy = false)).subscribe({
      next: res => {
        this.applyListenerStatus(res);
        this.notify(`Peer listener started on ${res.bind || this.listenerBind}:${res.port || port}`);
      },
      error: err => this.error = this.errMsg(err, 'Failed to start peer listener.')
    });
  }

  stopPeerListener(): void {
    this.listenerBusy = true;
    this.error = '';
    this.api.stopPeerListener().pipe(finalize(() => this.listenerBusy = false)).subscribe({
      next: res => {
        this.applyListenerStatus(res);
        this.notify(res.note || (res.stopped ? 'Peer listener stopped.' : 'No active peer listener was running.'));
      },
      error: err => this.error = this.errMsg(err, 'Failed to stop peer listener.')
    });
  }

  refreshLocalModels(silent = false): void {
    if (!silent) this.localModelsLoading = true;
    this.api.getLocalModelsStatus(silent).subscribe({
      next: res => {
        this.localModelsStatus = res;
        this.syncLocalRuntimeInputs();
      },
      error: err => {
        if (!silent) this.error = this.errMsg(err, 'Could not load local model runtime status.');
      }
    });
    this.api.getLocalModelsList(silent)
      .pipe(finalize(() => this.localModelsLoading = false))
      .subscribe({
        next: res => {
          this.localModels = res.models || [];
        },
        error: err => {
          if (!silent) this.error = this.errMsg(err, 'Could not list local models.');
        }
      });
    this.refreshLocalDiagnostics(true);
    this.refreshLocalModelDownloads(true);
    this.refreshLocalModelStarts(true);
  }

  refreshLocalModelStarts(silent = true): void {
    if (typeof this.api.listLocalModelStarts !== 'function') return;
    this.api.listLocalModelStarts(silent).subscribe({
      next: res => {
        const incoming = Array.isArray(res?.starts) ? res.starts : [];
        for (const job of incoming) {
          this.applyStartEvent(job, true);
          if (job.active) {
            this.attachStartStream(job.jobId);
          }
        }
        if (!this.localModelStarts.some(j => j.active)) {
          this.stopStartFallbackPolling();
          this.stopStartElapsedTicker();
        }
      },
      error: () => { /* Async start-status endpoint optional on older servers */ }
    });
  }

  refreshLocalModelDownloads(silent = true): void {
    if (typeof this.api.listLocalModelDownloads !== 'function') return;
    this.api.listLocalModelDownloads(silent).subscribe({
      next: res => {
        const incoming = Array.isArray(res?.downloads) ? res.downloads : [];
        for (const job of incoming) {
          this.applyDownloadEvent(job, true);
          if (job.active) {
            this.attachDownloadStream(job.jobId);
          }
        }
        if (!this.hfDownloads.some(d => d.active)) {
          this.stopDownloadFallbackPolling();
        }
      },
      error: () => { /* Downloads endpoint optional on older servers */ }
    });
  }

  refreshLocalDiagnostics(silent = false): void {
    if (typeof this.api.getLocalModelsDiagnostics !== 'function') return;
    this.api.getLocalModelsDiagnostics(silent).subscribe({
      next: res => this.applyLocalDiagnosticsResponse(res),
      error: err => {
        if (!silent) this.error = this.errMsg(err, 'Could not load ND4J/DSP diagnostics config.');
      }
    });
  }

  private applyLocalDiagnosticsResponse(res: LocalModelDiagnosticsResponse): void {
    const diag = res?.diagnostics;
    if (diag) {
      this.localDiagDspInput = diag.dspDiagnostics || '';
      this.localDiagDspLevel = diag.dspDiagnosticsLevel || 'full';
      this.localDiagServingLogLevel = (diag.servingLogLevel || 'WARN').toUpperCase();
      this.localDiagOpTiming = Boolean(diag.opTiming);
      this.localDiagTritonVerbose = Boolean(diag.tritonVerbose);
      this.localDiagDebug = Boolean(diag.debug);
      this.localDiagVerbose = Boolean(diag.verbose);
      this.localDiagJavacppDebug = Boolean(diag.javacppLoggerDebug);
    }
    this.localDiagConfigFile = res?.configFile || this.localDiagConfigFile;
    this.localDiagRecentLogs = Array.isArray(res?.recentLogs) ? res.recentLogs : [];
  }

  get localDiagnosticsSummary(): string {
    const parts: string[] = [];
    if (this.localDiagDspInput.trim()) {
      parts.push(`DSP=${this.localDiagDspInput.trim()} (${this.localDiagDspLevel || 'full'})`);
    }
    if (this.localDiagServingLogLevel && this.localDiagServingLogLevel !== 'WARN') {
      parts.push(`Serving=${this.localDiagServingLogLevel}`);
    }
    if (this.localDiagTritonVerbose) parts.push('Triton verbose');
    if (this.localDiagOpTiming) parts.push('Op timing');
    if (this.localDiagVerbose) parts.push('ND4J verbose');
    if (this.localDiagDebug) parts.push('ND4J debug');
    if (this.localDiagJavacppDebug) parts.push('JavaCPP debug');
    return parts.length > 0 ? parts.join(' · ') : 'Off (default)';
  }

  applyDspDiagnosticPreset(value: string): void {
    this.localDiagDspInput = value;
    if (value && !this.localDiagDspLevel) {
      this.localDiagDspLevel = 'full';
    }
  }

  saveLocalDiagnostics(reset = false): void {
    this.localDiagSaving = true;
    this.error = '';
    const payload = reset
      ? { reset: true }
      : {
          dspDiagnostics: this.localDiagDspInput.trim(),
          dspDiagnosticsLevel: this.localDiagDspLevel || 'full',
          opTiming: this.localDiagOpTiming,
          tritonVerbose: this.localDiagTritonVerbose,
          debug: this.localDiagDebug,
          verbose: this.localDiagVerbose,
          javacppLoggerDebug: this.localDiagJavacppDebug,
          servingLogLevel: this.localDiagServingLogLevel || 'WARN',
          reset: false
        };
    this.api.updateLocalModelsDiagnostics(payload)
      .pipe(finalize(() => this.localDiagSaving = false))
      .subscribe({
        next: res => {
          if (this.failIfNotOk(res, 'Could not update ND4J/DSP diagnostics.')) {
            this.refreshLocalModels(true);
            return;
          }
          this.applyLocalDiagnosticsResponse(res);
          this.notify(res.message || (reset ? 'Reset ND4J/DSP diagnostics to Off' : 'Saved ND4J/DSP diagnostics'));
          this.refreshLocalModels(true);
        },
        error: err => this.error = this.errMsg(err, 'Could not update ND4J/DSP diagnostics.')
      });
  }

  modelStudioUrl(modelId: string, workflow = 'finetune'): string {
    return `#/models?baseModel=${encodeURIComponent(modelId)}&workflow=${encodeURIComponent(workflow)}`;
  }

  rawLogUrl(logId: string, download = false): string {
    if (typeof this.api.buildRawLogUrl === 'function') {
      return this.api.buildRawLogUrl(logId, download, download ? undefined : 2000);
    }
    const params = new URLSearchParams({ logId });
    if (download) {
      params.set('download', 'true');
    } else {
      params.set('tail', '2000');
    }
    return `/api/agents/chat/processes/logs/raw?${params.toString()}`;
  }

  localModelLogId(model: LocalModelEntry): string | null {
    if (model?.logId && model.logId.trim()) {
      return model.logId.trim();
    }
    if (model?.serving) {
      const servingRef = this.localDiagRecentLogs.find(ref =>
        ref.logId?.startsWith('subprocess:model-serving')
      ) || this.localDiagRecentLogs.find(ref => ref.logId?.startsWith('subprocess:'));
      if (servingRef?.logId) {
        return servingRef.logId;
      }
    }
    return null;
  }

  peerLogsUrl(peerName?: string | null): string {
    const clean = (peerName || '').trim();
    return clean ? `#/logs?peer=${encodeURIComponent(clean)}` : '#/logs';
  }

  searchHuggingFace(): void {
    this.hfSearchLoading = true;
    this.error = '';
    this.api.searchHuggingFaceModels(this.hfQuery, this.hfGgufOnly, 20)
      .pipe(finalize(() => this.hfSearchLoading = false))
      .subscribe({
        next: res => {
          this.hfResults = res.models || [];
          this.hfSearched = true;
        },
        error: err => this.error = this.errMsg(err, 'HuggingFace model search failed.')
      });
  }

  inspectHuggingFaceRepo(repoId: string): void {
    const clean = (repoId || '').trim();
    if (!clean) return;
    this.hfInspectLoading = true;
    this.hfInspectTarget = clean;
    this.error = '';
    this.api.inspectHuggingFaceRepo(clean)
      .pipe(finalize(() => this.hfInspectLoading = false))
      .subscribe({
        next: res => {
          this.hfInspectedRepo = res;
        },
        error: err => {
          this.hfInspectedRepo = null;
          this.error = this.errMsg(err, `Failed to inspect quantizations for '${clean}'.`);
        }
      });
  }

  closeInspectPanel(): void {
    this.hfInspectedRepo = null;
    this.hfInspectTarget = '';
  }

  inspectCompanionGgufRepo(repoId: string): void {
    const clean = (repoId || '').trim();
    if (!clean) return;
    this.hfCustomRepo = clean;
    this.inspectHuggingFaceRepo(clean);
  }

  candidateTitle(c: HuggingFaceModelCandidate): string {
    const q = (c.quantization || '').trim();
    if (q && q.toLowerCase() !== 'unknown' && q.toLowerCase() !== 'unquantized') {
      return q;
    }
    if ((c.format || '').toLowerCase() === 'safetensors') {
      return 'Full weights (SafeTensors)';
    }
    return c.format ? c.format.toUpperCase() : 'Weights';
  }

  quantSelectorForCandidate(c: HuggingFaceModelCandidate): string | undefined {
    const fmt = (c.format || '').trim().toLowerCase();
    const q = (c.quantization || '').trim();
    if (q && q.toLowerCase() !== 'unknown' && q.toLowerCase() !== 'unquantized') {
      return fmt === 'gguf' ? q : undefined;
    }
    return fmt === 'gguf' ? (c.path?.trim() || undefined) : undefined;
  }

  downloadHuggingFaceModel(repoId: string, quant?: string): void {
    const clean = (repoId || '').trim();
    if (!clean) return;
    const cleanQuant = (quant || '').trim() || undefined;
    this.localModelBusyId = clean;
    this.error = '';
    this.api.startLocalModelDownload(clean, undefined, cleanQuant)
      .pipe(finalize(() => {
        if (this.localModelBusyId === clean) {
          this.localModelBusyId = '';
        }
      }))
      .subscribe({
        next: job => {
          if (job?.jobId) {
            this.dismissedDownloadIds.delete(job.jobId);
          }
          if (!cleanQuant && this.hfCustomRepo.trim() === clean) {
            this.hfCustomRepo = '';
          }
          this.applyDownloadEvent(job, false);
          if (job?.active && job?.jobId) {
            this.attachDownloadStream(job.jobId);
          }
        },
        error: err => this.error = this.errMsg(err, `Failed to start download for '${clean}'.`)
      });
  }

  cancelHuggingFaceDownload(jobId: string): void {
    const clean = (jobId || '').trim();
    if (!clean) return;
    this.api.cancelLocalModelDownload(clean).subscribe({
      next: job => {
        this.closeDownloadStream(clean);
        this.applyDownloadEvent(job, false);
        this.notify(`Cancelled download for ${job.repository}`);
      },
      error: err => this.error = this.errMsg(err, 'Failed to cancel download.')
    });
  }

  dismissHuggingFaceDownload(jobId: string): void {
    if (!jobId) return;
    this.dismissedDownloadIds.add(jobId);
    this.closeDownloadStream(jobId);
    this.hfDownloads = this.hfDownloads.filter(d => d.jobId !== jobId);
  }

  get visibleHfDownloads(): LocalModelDownloadJob[] {
    return this.hfDownloads.filter(d => !this.dismissedDownloadIds.has(d.jobId));
  }

  activeDownloadFor(repoId: string): LocalModelDownloadJob | undefined {
    const clean = (repoId || '').trim().toLowerCase();
    if (!clean) return undefined;
    return this.hfDownloads.find(d => d.active && (d.repository || '').trim().toLowerCase() === clean);
  }

  isRepoDownloading(repoId: string): boolean {
    return !!this.activeDownloadFor(repoId);
  }

  hasValidTotalBytes(dl: LocalModelDownloadJob): boolean {
    return typeof dl.totalBytes === 'number'
      && Number.isFinite(dl.totalBytes)
      && dl.totalBytes > 0
      && (dl.bytesDownloaded || 0) <= dl.totalBytes;
  }

  hasValidFileTotalBytes(dl: LocalModelDownloadJob): boolean {
    return typeof dl.fileTotalBytes === 'number'
      && Number.isFinite(dl.fileTotalBytes)
      && dl.fileTotalBytes > 0
      && (dl.fileBytesDownloaded || 0) <= dl.fileTotalBytes;
  }

  fileProgressValue(dl: LocalModelDownloadJob): number {
    if (!this.hasValidFileTotalBytes(dl)) return 0;
    return Math.max(0, Math.min(100, ((dl.fileBytesDownloaded || 0) * 100) / (dl.fileTotalBytes as number)));
  }

  downloadProgressMode(dl: LocalModelDownloadJob): 'determinate' | 'indeterminate' {
    if (dl.status === 'completed') return 'determinate';
    if (this.downloadProgressValueOrNull(dl) !== null) return 'determinate';
    return 'indeterminate';
  }

  downloadProgressValue(dl: LocalModelDownloadJob): number {
    if (dl.status === 'completed') return 100;
    return this.downloadProgressValueOrNull(dl) ?? 0;
  }

  downloadProgressValueOrNull(dl: LocalModelDownloadJob): number | null {
    if (dl.status === 'completed') return 100;
    const isMultiShardMidway = !!dl.active && !!dl.totalFiles && dl.totalFiles > 1
      && !!dl.fileIndex && dl.fileIndex < dl.totalFiles;
    const maxPct = isMultiShardMidway ? 99.9 : 100;
    if (this.hasValidTotalBytes(dl)) {
      const pct = ((dl.bytesDownloaded || 0) * 100) / (dl.totalBytes as number);
      return Math.max(0, Math.min(maxPct, Math.round(pct * 10) / 10));
    }
    if (dl.totalFiles && dl.totalFiles > 1 && dl.fileIndex && dl.fileIndex > 0) {
      const shardFrac = this.hasValidFileTotalBytes(dl)
        ? Math.max(0, Math.min(1, (dl.fileBytesDownloaded || 0) / (dl.fileTotalBytes as number)))
        : 0;
      const pct = ((Math.max(0, dl.fileIndex - 1) + shardFrac) * 100) / dl.totalFiles;
      return Math.max(0, Math.min(maxPct, Math.round(pct * 10) / 10));
    }
    if ((!dl.totalFiles || dl.totalFiles <= 1) && this.hasValidFileTotalBytes(dl)) {
      const pct = ((dl.fileBytesDownloaded || 0) * 100) / (dl.fileTotalBytes as number);
      return Math.max(0, Math.min(maxPct, Math.round(pct * 10) / 10));
    }
    if (typeof dl.percent === 'number' && Number.isFinite(dl.percent)) {
      if (isMultiShardMidway && dl.percent >= 100) {
        return null;
      }
      return Math.max(0, Math.min(maxPct, dl.percent));
    }
    return null;
  }

  downloadStatusLabel(dl: LocalModelDownloadJob): string {
    switch (dl.status) {
      case 'resolving': return 'Resolving…';
      case 'downloading': return 'Downloading';
      case 'completed': return 'Completed';
      case 'failed': return 'Failed';
      case 'cancelled': return 'Cancelled';
      default: return dl.status || 'Queued';
    }
  }

  formatDownloadRate(bps?: number): string {
    if (typeof bps !== 'number' || !Number.isFinite(bps) || bps <= 0) return '';
    return `${this.formatBytes(bps)}/s`;
  }

  formatDownloadEta(dl: LocalModelDownloadJob): string {
    if (!dl.active) return '';
    if (typeof dl.bytesPerSecond !== 'number' || dl.bytesPerSecond <= 0) return '';
    let remaining = 0;
    if (this.hasValidTotalBytes(dl)) {
      remaining = (dl.totalBytes as number) - (dl.bytesDownloaded || 0);
    } else if ((!dl.totalFiles || dl.totalFiles <= 1) && this.hasValidFileTotalBytes(dl)) {
      remaining = (dl.fileTotalBytes as number) - (dl.fileBytesDownloaded || 0);
    } else {
      return '';
    }
    if (remaining <= 0) return '';
    const secs = Math.ceil(remaining / dl.bytesPerSecond);
    if (secs < 60) return `~${secs}s left`;
    const mins = Math.floor(secs / 60);
    const remSecs = secs % 60;
    if (mins < 60) return remSecs > 0 ? `~${mins}m ${remSecs}s left` : `~${mins}m left`;
    const hrs = Math.floor(mins / 60);
    const remMins = mins % 60;
    return remMins > 0 ? `~${hrs}h ${remMins}m left` : `~${hrs}h left`;
  }

  applyDownloadEvent(job: LocalModelDownloadJob, fromListRefresh = false): void {
    if (!job || !job.jobId) return;
    const prev = this.hfDownloads.find(d => d.jobId === job.jobId);
    const wasActive = prev ? prev.active : !fromListRefresh;
    this.upsertDownloadJob(job);

    if (!job.active) {
      this.closeDownloadStream(job.jobId);
      if (!this.hfDownloads.some(d => d.active)) {
        this.stopDownloadFallbackPolling();
      }
      if (job.status === 'completed' && !this.notifiedDownloadIds.has(job.jobId)) {
        this.notifiedDownloadIds.add(job.jobId);
        this.hfResults = this.hfResults.map(m =>
          m.id.toLowerCase() === (job.repository || '').toLowerCase()
            ? { ...m, cachedLocally: true }
            : m
        );
        if (wasActive) {
          this.notify(job.message || `Downloaded ${job.repository}`);
          this.refreshLocalModels(true);
        }
      } else if (job.status === 'failed' && !this.notifiedDownloadIds.has(job.jobId)) {
        this.notifiedDownloadIds.add(job.jobId);
        if (wasActive) {
          this.error = job.error || job.message || `Failed to download '${job.repository}'.`;
        }
      }
    }
  }

  private upsertDownloadJob(job: LocalModelDownloadJob): void {
    const idx = this.hfDownloads.findIndex(d => d.jobId === job.jobId);
    if (idx >= 0) {
      this.hfDownloads = [
        ...this.hfDownloads.slice(0, idx),
        job,
        ...this.hfDownloads.slice(idx + 1)
      ];
    } else {
      this.hfDownloads = [job, ...this.hfDownloads];
    }
  }

  private attachDownloadStream(jobId: string): void {
    if (!jobId || this.downloadEventSources.has(jobId)) return;
    if (typeof EventSource === 'undefined') {
      this.ensureDownloadFallbackPolling();
      return;
    }
    try {
      const url = this.api.localModelDownloadStreamUrl(jobId);
      const es = this.createEventSource(url);
      this.downloadEventSources.set(jobId, es);
      const handleEvent = (raw: Event) => {
        const msg = raw as MessageEvent;
        if (!msg?.data) return;
        try {
          const parsed = JSON.parse(msg.data) as LocalModelDownloadJob;
          this.runInZone(() => this.applyDownloadEvent(parsed, false));
        } catch {
          // Ignore malformed SSE payload
        }
      };
      es.addEventListener('progress', handleEvent);
      es.addEventListener('complete', handleEvent);
      es.addEventListener('error', (evt: Event) => {
        const msg = evt as MessageEvent;
        if (msg?.data) {
          handleEvent(evt);
        } else {
          this.runInZone(() => {
            this.closeDownloadStream(jobId);
            if (this.hfDownloads.some(d => d.active)) {
              this.ensureDownloadFallbackPolling();
            }
          });
        }
      });
      es.addEventListener('cancelled', handleEvent);
    } catch {
      this.ensureDownloadFallbackPolling();
    }
  }

  private closeDownloadStream(jobId: string): void {
    const es = this.downloadEventSources.get(jobId);
    if (es) {
      try { es.close(); } catch { /* ignore */ }
      this.downloadEventSources.delete(jobId);
    }
  }

  private closeAllDownloadStreams(): void {
    for (const es of this.downloadEventSources.values()) {
      try { es.close(); } catch { /* ignore */ }
    }
    this.downloadEventSources.clear();
    this.stopDownloadFallbackPolling();
  }

  private ensureDownloadFallbackPolling(): void {
    if (this.downloadPollHandle !== null) return;
    this.downloadPollHandle = setInterval(() => {
      if (!this.hfDownloads.some(d => d.active)) {
        this.stopDownloadFallbackPolling();
        return;
      }
      this.refreshLocalModelDownloads(true);
    }, 1500);
  }

  private stopDownloadFallbackPolling(): void {
    if (this.downloadPollHandle !== null) {
      clearInterval(this.downloadPollHandle);
      this.downloadPollHandle = null;
    }
  }

  protected createEventSource(url: string): EventSource {
    return new EventSource(url);
  }

  private runInZone(fn: () => void): void {
    if (this.ngZone) {
      this.ngZone.run(fn);
    } else {
      fn();
    }
  }

  startLocalModel(modelId: string, viaStaging = false): void {
    const clean = (modelId || '').trim();
    if (!clean) return;
    this.localModelBusyId = clean;
    this.error = '';
    this.api.startLocalModelAsync(clean, undefined, viaStaging, false)
      .pipe(finalize(() => {
        if (this.localModelBusyId === clean) {
          this.localModelBusyId = '';
        }
      }))
      .subscribe({
        next: job => {
          if (!job || job.ok === false) {
            this.error = job?.error || job?.message || `Could not start model '${clean}'.`;
            this.refreshLocalModels(true);
            return;
          }
          this.dismissedStartIds.delete(job.jobId);
          this.applyStartEvent(job, false);
          if (job.active) {
            this.attachStartStream(job.jobId);
            this.ensureStartElapsedTicker();
          }
        },
        error: err => {
          this.error = this.errMsg(err, `Could not start model '${clean}'.`);
          this.refreshLocalModels(true);
        }
      });
  }

  cancelLocalModelStart(jobId: string): void {
    if (!jobId) return;
    this.api.cancelLocalModelStart(jobId).subscribe({
      next: job => {
        this.applyStartEvent(job, false);
        this.notify(`Cancelled starting ${job.modelId}`);
      },
      error: err => this.error = this.errMsg(err, 'Failed to cancel model start.')
    });
  }

  dismissLocalModelStart(jobId: string): void {
    if (!jobId) return;
    this.dismissedStartIds.add(jobId);
    this.closeStartStream(jobId);
    this.localModelStarts = this.localModelStarts.filter(j => j.jobId !== jobId);
  }

  startJobForModel(modelId: string): LocalModelStartJob | undefined {
    const clean = (modelId || '').trim().toLowerCase();
    if (!clean) return undefined;
    return this.localModelStarts.find(
      j => !this.dismissedStartIds.has(j.jobId)
        && (j.modelId || '').trim().toLowerCase() === clean
        && (j.active || j.status === 'failed' || j.status === 'cancelled')
    );
  }

  activeStartForModel(modelId: string): LocalModelStartJob | undefined {
    const clean = (modelId || '').trim().toLowerCase();
    if (!clean) return undefined;
    return this.localModelStarts.find(
      j => j.active && (j.modelId || '').trim().toLowerCase() === clean
    );
  }

  isModelStarting(modelId: string): boolean {
    return !!this.activeStartForModel(modelId) || this.localModelBusyId === modelId;
  }

  get orphanLocalModelStarts(): LocalModelStartJob[] {
    const known = new Set((this.localModels || []).map(m => (m.id || '').trim().toLowerCase()));
    return this.localModelStarts.filter(j => {
      if (this.dismissedStartIds.has(j.jobId)) return false;
      if (!j.active && j.status !== 'failed' && j.status !== 'cancelled') return false;
      const key = (j.modelId || '').trim().toLowerCase();
      return !key || !known.has(key);
    });
  }

  startPhaseLabel(phase?: string, status?: string): string {
    const st = (status || '').toLowerCase();
    if (st === 'completed') return 'Ready';
    if (st === 'failed') return 'Failed';
    if (st === 'cancelled') return 'Cancelled';
    switch ((phase || st).toLowerCase()) {
      case 'queued': return 'Queued';
      case 'resolving': return 'Resolving';
      case 'downloading': return 'Downloading';
      case 'converting': return 'Converting to SDZ';
      case 'evicting': return 'Stopping previous';
      case 'starting_server': return 'Starting server';
      case 'loading_model': return 'Loading from disk';
      case 'compiling': return 'Compiling DSP';
      case 'ready': return 'Ready';
      default: return 'Starting';
    }
  }

  startProgressMode(job: LocalModelStartJob): 'determinate' | 'indeterminate' {
    if (job.status === 'completed') return 'determinate';
    if (typeof job.percent === 'number' && Number.isFinite(job.percent) && job.percent >= 0) {
      return 'determinate';
    }
    if (typeof job.bytesProcessed === 'number' && typeof job.totalBytes === 'number'
      && job.totalBytes > 0 && job.bytesProcessed >= 0 && job.bytesProcessed <= job.totalBytes) {
      return 'determinate';
    }
    return 'indeterminate';
  }

  startProgressValue(job: LocalModelStartJob): number {
    if (job.status === 'completed') return 100;
    if (typeof job.percent === 'number' && Number.isFinite(job.percent) && job.percent >= 0) {
      return Math.min(100, Math.max(0, job.percent));
    }
    if (typeof job.bytesProcessed === 'number' && typeof job.totalBytes === 'number'
      && job.totalBytes > 0 && job.bytesProcessed >= 0 && job.bytesProcessed <= job.totalBytes) {
      return Math.min(100, Math.max(0, (job.bytesProcessed * 100) / job.totalBytes));
    }
    return 0;
  }

  startPipelineSteps(
    job: LocalModelStartJob,
    stagedModel?: boolean
  ): Array<{ key: string; label: string; state: 'done' | 'active' | 'error' | 'pending' }> {
    const seenPhases = new Set<string>(
      (job.steps || []).map(s => (s.phase || '').toLowerCase()).filter(Boolean)
    );
    const currentPhase = (job.phase || job.status || 'resolving').toLowerCase();
    seenPhases.add(currentPhase);

    const ordered: Array<{ key: string; label: string }> = [
      { key: 'resolving', label: 'Resolve' }
    ];
    if (seenPhases.has('downloading')) {
      ordered.push({ key: 'downloading', label: 'Download' });
    }
    if (seenPhases.has('converting') || stagedModel === false) {
      ordered.push({ key: 'converting', label: 'Convert SDZ' });
    }
    if (seenPhases.has('evicting') || job.action === 'restart') {
      ordered.push({ key: 'evicting', label: 'Stop old' });
    }
    ordered.push({ key: 'starting_server', label: 'Start server' });
    ordered.push({ key: 'loading_model', label: 'Load weights' });
    if (seenPhases.has('compiling')) {
      ordered.push({ key: 'compiling', label: 'Compile DSP' });
    }
    ordered.push({ key: 'ready', label: 'Ready' });

    const donePhases = new Set<string>(
      (job.steps || []).filter(s => s.completed).map(s => (s.phase || '').toLowerCase())
    );
    const currentIdx = ordered.findIndex(item => item.key === currentPhase);

    return ordered.map((item, idx) => {
      if (job.status === 'completed') {
        return { ...item, state: 'done' as const };
      }
      if (job.status === 'failed' || job.status === 'cancelled') {
        if (idx === currentIdx) return { ...item, state: 'error' as const };
        if (donePhases.has(item.key) || (currentIdx >= 0 && idx < currentIdx)) {
          return { ...item, state: 'done' as const };
        }
        return { ...item, state: 'pending' as const };
      }
      if (idx === currentIdx) return { ...item, state: 'active' as const };
      if (donePhases.has(item.key) || (currentIdx >= 0 && idx < currentIdx)) {
        return { ...item, state: 'done' as const };
      }
      return { ...item, state: 'pending' as const };
    });
  }

  formatStartElapsed(job: LocalModelStartJob): string {
    let elapsedMs = typeof job.elapsedMs === 'number' && Number.isFinite(job.elapsedMs) ? job.elapsedMs : 0;
    if (job.active) {
      const anchor = this.startJobAnchorMs.get(job.jobId);
      if (anchor !== undefined) {
        elapsedMs = Math.max(elapsedMs, this.startElapsedNowMs - anchor);
      }
    }
    const secs = Math.floor(Math.max(0, elapsedMs) / 1000);
    if (secs < 1) return '';
    if (secs < 60) return `${secs}s`;
    const mins = Math.floor(secs / 60);
    const remSecs = secs % 60;
    return `${mins}m ${remSecs}s`;
  }

  applyStartEvent(job: LocalModelStartJob, fromListRefresh = false): void {
    if (!job || !job.jobId) return;
    const prev = this.localModelStarts.find(j => j.jobId === job.jobId);
    const wasActive = prev ? prev.active : !fromListRefresh;
    if (job.active) {
      const now = Date.now();
      const elapsed = typeof job.elapsedMs === 'number' && Number.isFinite(job.elapsedMs) ? job.elapsedMs : 0;
      const computedAnchor = now - Math.max(0, elapsed);
      const existingAnchor = this.startJobAnchorMs.get(job.jobId);
      if (existingAnchor === undefined || Math.abs(existingAnchor - computedAnchor) > 2500) {
        this.startJobAnchorMs.set(job.jobId, computedAnchor);
      }
      this.ensureStartElapsedTicker();
    } else {
      this.startJobAnchorMs.delete(job.jobId);
    }

    this.upsertStartJob(job);

    if (!job.active) {
      this.closeStartStream(job.jobId);
      if (!this.localModelStarts.some(j => j.active)) {
        this.stopStartFallbackPolling();
        this.stopStartElapsedTicker();
      }
      if (job.status === 'completed' && !this.notifiedStartIds.has(job.jobId)) {
        this.notifiedStartIds.add(job.jobId);
        if (wasActive) {
          this.notify(job.message || `Started local model ${job.modelId}`);
          this.refreshLocalModels(true);
        }
      } else if (job.status === 'failed' && !this.notifiedStartIds.has(job.jobId)) {
        this.notifiedStartIds.add(job.jobId);
        if (wasActive) {
          this.error = job.error || job.message || `Could not start model '${job.modelId}'.`;
          this.refreshLocalModels(true);
        }
      }
    }
  }

  private upsertStartJob(job: LocalModelStartJob): void {
    const idx = this.localModelStarts.findIndex(j => j.jobId === job.jobId);
    if (idx >= 0) {
      this.localModelStarts = [
        ...this.localModelStarts.slice(0, idx),
        job,
        ...this.localModelStarts.slice(idx + 1)
      ];
    } else {
      this.localModelStarts = [job, ...this.localModelStarts];
    }
  }

  private attachStartStream(jobId: string): void {
    if (!jobId || this.startEventSources.has(jobId)) return;
    if (typeof EventSource === 'undefined') {
      this.ensureStartFallbackPolling();
      return;
    }
    try {
      const url = this.api.localModelStartStreamUrl(jobId);
      const es = this.createEventSource(url);
      this.startEventSources.set(jobId, es);
      const handleEvent = (raw: Event) => {
        const msg = raw as MessageEvent;
        if (!msg?.data) return;
        try {
          const parsed = JSON.parse(msg.data) as LocalModelStartJob;
          this.runInZone(() => this.applyStartEvent(parsed, false));
        } catch {
          // Ignore malformed SSE payload.
        }
      };
      es.addEventListener('progress', handleEvent);
      es.addEventListener('complete', handleEvent);
      es.addEventListener('cancelled', handleEvent);
      es.addEventListener('error', (evt: Event) => {
        const msg = evt as MessageEvent;
        if (msg?.data) {
          handleEvent(evt);
        } else {
          this.runInZone(() => {
            this.closeStartStream(jobId);
            if (this.localModelStarts.some(j => j.active)) {
              this.ensureStartFallbackPolling();
            }
          });
        }
      });
    } catch {
      this.ensureStartFallbackPolling();
    }
  }

  private closeStartStream(jobId: string): void {
    const es = this.startEventSources.get(jobId);
    if (es) {
      try { es.close(); } catch { /* ignore */ }
      this.startEventSources.delete(jobId);
    }
  }

  private closeAllStartStreams(): void {
    for (const es of this.startEventSources.values()) {
      try { es.close(); } catch { /* ignore */ }
    }
    this.startEventSources.clear();
    this.stopStartFallbackPolling();
    this.stopStartElapsedTicker();
  }

  private ensureStartFallbackPolling(): void {
    if (this.startPollHandle !== null) return;
    this.startPollHandle = setInterval(() => {
      if (!this.localModelStarts.some(j => j.active)) {
        this.stopStartFallbackPolling();
        return;
      }
      this.refreshLocalModelStarts(true);
    }, 1500);
  }

  private stopStartFallbackPolling(): void {
    if (this.startPollHandle !== null) {
      clearInterval(this.startPollHandle);
      this.startPollHandle = null;
    }
  }

  private ensureStartElapsedTicker(): void {
    if (this.startElapsedTickHandle !== null) return;
    this.startElapsedNowMs = Date.now();
    this.startElapsedTickHandle = setInterval(() => {
      if (!this.localModelStarts.some(j => j.active)) {
        this.stopStartElapsedTicker();
        return;
      }
      this.runInZone(() => {
        this.startElapsedNowMs = Date.now();
      });
    }, 1000);
  }

  private stopStartElapsedTicker(): void {
    if (this.startElapsedTickHandle !== null) {
      clearInterval(this.startElapsedTickHandle);
      this.startElapsedTickHandle = null;
    }
  }

  syncLocalRuntimeInputs(): void {
    const cfg = this.localModelsStatus?.runtimeConfig;
    const key = this.localRuntimeConfigModel.trim().toLowerCase();
    const overrides = (key && cfg?.models?.[key]) ? cfg.models[key] : cfg?.defaults;
    this.localRuntimePrefillInput = overrides?.maxPrefillLength == null ? 'auto' : String(overrides.maxPrefillLength);
    this.localRuntimeKvInput = overrides?.maxKvCacheLength == null ? 'auto' : String(overrides.maxKvCacheLength);
    this.localRuntimeChunkInput = overrides?.prefillChunkSize == null ? 'auto' : String(overrides.prefillChunkSize);
    this.localRuntimeStreamsInput = overrides?.maxStreams == null ? 'auto' : String(overrides.maxStreams);
    this.localRuntimePagedBlockInput = overrides?.pagedKvBlockSize == null ? 'auto' : String(overrides.pagedKvBlockSize);
    this.localRuntimeDecodeDepthInput = overrides?.decodePipelineDepth == null ? 'auto' : String(overrides.decodePipelineDepth);
    this.localRuntimeFailClosedInput = overrides?.failClosedMemoryAdmission == null
      ? 'auto' : (overrides.failClosedMemoryAdmission ? 'on' : 'off');
    this.localRuntimePagedKvInput = overrides?.pagedKvAttention == null
      ? 'auto' : (overrides.pagedKvAttention ? 'on' : 'off');
    this.localRuntimeMaxQueueInput = overrides?.maxQueueDepth == null ? 'auto' : String(overrides.maxQueueDepth);
    this.localRuntimeNgramSpecInput = overrides?.enableNgramSpeculation == null
      ? 'auto' : (overrides.enableNgramSpeculation ? 'on' : 'off');
    this.localRuntimeKvPreemptInput = overrides?.enableKvPreemption == null
      ? 'auto' : (overrides.enableKvPreemption ? 'on' : 'off');
    this.localRuntimeKvHostSwapInput = overrides?.enableKvHostSwap == null
      ? 'auto' : (overrides.enableKvHostSwap ? 'on' : 'off');
    this.localRuntimePersistPrefixInput = overrides?.enablePersistentPrefixCache == null
      ? 'auto' : (overrides.enablePersistentPrefixCache ? 'on' : 'off');
    this.localRuntimeColdKvQuantInput = overrides?.kvCacheQuantFormat || 'auto';
    this.localRuntimeActiveKvQuantInput = overrides?.activeKvQuantFormat || 'auto';
    this.localRuntimeAsyncDetokInput = overrides?.enableAsyncDetokenization == null
      ? 'auto' : (overrides.enableAsyncDetokenization ? 'on' : 'off');
    this.localRuntimeLoraHooksInput = overrides?.enableRuntimeLoraHooks == null
      ? 'auto' : (overrides.enableRuntimeLoraHooks ? 'on' : 'off');
  }

  saveLocalRuntimeConfig(reset = false): void {
    this.localRuntimeSaving = true;
    this.error = '';
    const modelId = this.localRuntimeConfigModel.trim() || undefined;
    this.api.updateLocalModelsConfig(reset
      ? { modelId, reset: true }
      : {
          modelId,
          maxPrefillLength: this.localRuntimePrefillInput.trim() || 'auto',
          maxKvCacheLength: this.localRuntimeKvInput.trim() || 'auto',
          prefillChunkSize: this.localRuntimeChunkInput.trim() || 'auto',
          maxStreams: this.localRuntimeStreamsInput.trim() || 'auto',
          pagedKvBlockSize: this.localRuntimePagedBlockInput.trim() || 'auto',
          decodePipelineDepth: this.localRuntimeDecodeDepthInput.trim() || 'auto',
          failClosedMemoryAdmission: this.localRuntimeFailClosedInput || 'auto',
          pagedKvAttention: this.localRuntimePagedKvInput || 'auto',
          maxQueueDepth: this.localRuntimeMaxQueueInput.trim() || 'auto',
          enableNgramSpeculation: this.localRuntimeNgramSpecInput || 'auto',
          enableKvPreemption: this.localRuntimeKvPreemptInput || 'auto',
          enableKvHostSwap: this.localRuntimeKvHostSwapInput || 'auto',
          enablePersistentPrefixCache: this.localRuntimePersistPrefixInput || 'auto',
          kvCacheQuantFormat: this.localRuntimeColdKvQuantInput || 'auto',
          activeKvQuantFormat: this.localRuntimeActiveKvQuantInput || 'auto',
          enableAsyncDetokenization: this.localRuntimeAsyncDetokInput || 'auto',
          enableRuntimeLoraHooks: this.localRuntimeLoraHooksInput || 'auto',
          reset: false
        })
      .pipe(finalize(() => this.localRuntimeSaving = false))
      .subscribe({
        next: res => {
          if (this.failIfNotOk(res, 'Could not update local runtime sizing.')) {
            this.refreshLocalModels(true);
            return;
          }
          this.notify(res.message || 'Updated local runtime sizing');
          this.refreshLocalModels(true);
        },
        error: err => this.error = this.errMsg(err, 'Could not update local runtime sizing.')
      });
  }

  refreshLocalAdapters(silent = false): void {
    const modelId = this.localRuntimeConfigModel.trim() || undefined;
    this.api.getLocalModelAdapters(modelId, silent).subscribe({
      next: res => {
        this.localAdapters = res.adapters || [];
        this.localAdaptersRunning = !!res.running;
        this.localAdaptersModelId = res.modelId || '';
        this.localAdaptersMessage = res.message || res.error || '';
      },
      error: err => {
        if (!silent) {
          this.error = this.errMsg(err, 'Could not query runtime LoRA adapters.');
        }
      }
    });
  }

  loadLocalAdapter(): void {
    const adapterId = this.localAdapterIdInput.trim();
    const path = this.localAdapterPathInput.trim();
    if (!adapterId || !path) {
      return;
    }
    this.localAdaptersBusy = true;
    this.error = '';
    const modelId = this.localRuntimeConfigModel.trim() || undefined;
    this.api.loadLocalModelAdapter({ modelId, adapterId, path })
      .pipe(finalize(() => this.localAdaptersBusy = false))
      .subscribe({
        next: res => {
          if (this.failIfNotOk(res, `Could not load LoRA adapter '${adapterId}'.`)) {
            this.refreshLocalAdapters(true);
            return;
          }
          this.notify(res.message || `Loaded LoRA adapter '${adapterId}'`);
          this.localAdapterIdInput = '';
          this.localAdapterPathInput = '';
          this.refreshLocalAdapters(true);
        },
        error: err => this.error = this.errMsg(err, `Could not load LoRA adapter '${adapterId}'.`)
      });
  }

  unloadLocalAdapter(adapterId: string): void {
    if (!adapterId) {
      return;
    }
    this.localAdaptersBusy = true;
    this.error = '';
    const modelId = this.localRuntimeConfigModel.trim() || undefined;
    this.api.unloadLocalModelAdapter(adapterId, modelId)
      .pipe(finalize(() => this.localAdaptersBusy = false))
      .subscribe({
        next: res => {
          if (this.failIfNotOk(res, `Could not unload LoRA adapter '${adapterId}'.`)) {
            this.refreshLocalAdapters(true);
            return;
          }
          this.notify(res.message || `Unloaded LoRA adapter '${adapterId}'`);
          this.refreshLocalAdapters(true);
        },
        error: err => this.error = this.errMsg(err, `Could not unload LoRA adapter '${adapterId}'.`)
      });
  }

  formatTokenCount(tokens?: number | null): string {
    if (!tokens || tokens <= 0) return 'auto';
    if (tokens >= 1024 && tokens % 1024 === 0) return `${tokens / 1024}k`;
    return tokens.toLocaleString();
  }

  stopLocalModel(modelId: string): void {
    this.localModelBusyId = modelId;
    this.error = '';
    this.api.stopLocalModel(modelId)
      .pipe(finalize(() => this.localModelBusyId = ''))
      .subscribe({
        next: res => {
          if (this.failIfNotOk(res, `Could not stop model '${modelId}'.`)) {
            this.refreshLocalModels(true);
            return;
          }
          this.notify(res.message || `Stopped local model ${modelId}`);
          this.refreshLocalModels(true);
        },
        error: err => this.error = this.errMsg(err, `Could not stop model '${modelId}'.`)
      });
  }

  get staleLoggingServers(): Array<{ modelId: string; activeDiagnosticsSignature?: string }> {
    const running = this.localModelsStatus?.runningServers || [];
    const fromStatus = running.filter(s => Boolean(s.diagnosticsDrift));
    if (fromStatus.length > 0) {
      return fromStatus.map(s => ({
        modelId: s.modelId,
        activeDiagnosticsSignature: s.activeDiagnosticsSignature
      }));
    }
    return (this.localModels || [])
      .filter(m => m.serving && Boolean(m.diagnosticsDrift))
      .map(m => ({
        modelId: m.id,
        activeDiagnosticsSignature: m.activeDiagnosticsSignature
      }));
  }

  restartLocalModels(modelId?: string): void {
    const busyKey = modelId?.trim() || '__all__';
    this.localModelBusyId = busyKey;
    this.error = '';
    this.api.startLocalModelAsync(modelId, undefined, false, true)
      .pipe(finalize(() => {
        if (this.localModelBusyId === busyKey) {
          this.localModelBusyId = '';
        }
      }))
      .subscribe({
        next: job => {
          if (!job || job.ok === false) {
            this.error = job?.error || job?.message || (modelId
              ? `Could not restart model '${modelId}'.`
              : 'Could not restart running local model server(s).');
            this.refreshLocalModels(true);
            return;
          }
          this.dismissedStartIds.delete(job.jobId);
          this.applyStartEvent(job, false);
          if (job.active) {
            this.attachStartStream(job.jobId);
            this.ensureStartElapsedTicker();
          }
        },
        error: err => {
          this.error = this.errMsg(err, modelId
            ? `Could not restart model '${modelId}'.`
            : 'Could not restart running local model server(s).');
          this.refreshLocalModels(true);
        }
      });
  }

  removeLocalModel(modelId: string): void {
    this.localModelBusyId = modelId;
    this.error = '';
    this.api.removeLocalModel(modelId)
      .pipe(finalize(() => this.localModelBusyId = ''))
      .subscribe({
        next: res => {
          if (this.failIfNotOk(res, `Could not remove model '${modelId}'.`)) {
            this.refreshLocalModels(true);
            return;
          }
          this.notify(res.message || `Removed cached model ${modelId}`);
          this.refreshLocalModels(true);
        },
        error: err => this.error = this.errMsg(err, `Could not remove model '${modelId}'.`)
      });
  }

  refreshPeerModels(silent = false): void {
    this.peerModelsLoading = true;
    this.api.getPeerModels(undefined, silent)
      .pipe(finalize(() => this.peerModelsLoading = false))
      .subscribe({
        next: res => {
          this.peerModelsResponse = res;
        },
        error: err => {
          if (!silent) this.error = this.errMsg(err, 'Could not discover peer-hosted models.');
        }
      });
  }

  get peerModels(): PeerModelEntry[] {
    return this.peerModelsResponse?.models || [];
  }

  get peerModelErrors(): Array<{ peer: string; error: string }> {
    return (this.peerModelsResponse?.peers || [])
      .filter(p => !p.ok && !!p.error)
      .map(p => ({ peer: p.peer, error: p.error || '' }));
  }

  private applyListenerStatus(res: PeerListenerStatus): void {
    this.peerListener = res;
    if (res.localHomeId) this.localHomeId = res.localHomeId;
    if (res.localKompileHome) this.localKompileHome = res.localKompileHome;
    if (res.localIdentityInitialized != null) {
      this.localIdentityInitialized = !!res.localIdentityInitialized;
    }
    if (res.localFingerprint) this.localFingerprint = res.localFingerprint;
    if (res.localTokenFile) this.localTokenFile = res.localTokenFile;
    if (res.listening) {
      if (res.bind) this.listenerBind = res.bind;
      if (res.port) this.listenerPort = res.port;
      if (res.allowSearch != null) this.listenerAllowSearch = !!res.allowSearch;
      if (res.allowArtifacts != null) this.listenerAllowArtifacts = !!res.allowArtifacts;
      if (res.allowModels != null) this.listenerAllowModels = !!res.allowModels;
      if (res.allowProviders != null) this.listenerAllowProviders = !!res.allowProviders;
      if (Array.isArray(res.exposedProviders)) this.listenerExposedProviders = res.exposedProviders.join(', ');
      if (res.allowDelete != null) this.listenerAllowDelete = !!res.allowDelete;
      if (res.allowJudge != null) this.listenerAllowJudge = !!res.allowJudge;
      if (res.broadcast != null) this.listenerBroadcast = !!res.broadcast;
    }
  }

  get localPeerPairingCommand(): string {
    if (!this.localFingerprint) return '';
    const port = this.peerListener?.listening && this.peerListener.port
      ? this.peerListener.port
      : (this.listenerPort || 7337);
    if (this.peerListener?.listening && this.peerListener.broadcast === false) {
      return `kompile peer add <name> --address tls://<this-host>:${port} --fingerprint ${this.localFingerprint} --token-file <local-copy-of-token> --yes`;
    }
    return `kompile peer add <name> --address tls://<this-host>:${port} --yes`;
  }

  copyText(text: string, label: string): void {
    if (!text) return;
    if (navigator?.clipboard?.writeText) {
      navigator.clipboard.writeText(text)
        .then(() => this.notify(`Copied ${label}`))
        .catch(() => this.notify(`Copy failed — select and copy ${label} manually`));
    } else {
      this.notify(`Select and copy ${label}`);
    }
  }

  addBlobStore(): void {
    if (!this.blobName.trim()) {
      this.error = 'Blob store name is required.';
      return;
    }
    this.busy = true;
    this.error = '';
    this.api.addBlobStore({
      name: this.blobName.trim(),
      provider: this.blobProvider,
      localPath: this.blobProvider === 'filesystem' ? this.blobLocalPath.trim() : undefined,
      endpoint: this.blobProvider !== 'filesystem' ? (this.blobEndpoint.trim() || undefined) : undefined,
      bucket: this.blobProvider === 's3' ? this.blobBucket.trim() : undefined,
      region: this.blobProvider === 's3' ? (this.blobRegion.trim() || undefined) : undefined,
      prefix: this.blobProvider === 's3' ? (this.blobPrefix.trim() || undefined) : undefined,
      fingerprint: this.blobProvider === 'kompile-http' ? (this.blobFingerprint.trim() || undefined) : undefined,
      secretFile: this.blobSecretFile.trim() || undefined,
      useEnvCredentials: this.blobUseEnvCredentials,
      readOnly: this.blobReadOnly,
      autoAttachSource: this.blobAutoAttach
    }).pipe(finalize(() => this.busy = false)).subscribe({
      next: res => {
        if (this.failIfNotOk(res, 'Failed to add blob store.')) {
          return;
        }
        this.notify(`Added blob store '${this.blobName.trim()}'`);
        this.blobName = '';
        this.blobLocalPath = '';
        this.blobEndpoint = '';
        this.blobBucket = '';
        this.blobPrefix = '';
        this.blobFingerprint = '';
        this.blobSecretFile = '';
        this.refreshAll();
      },
      error: err => this.error = this.errMsg(err, 'Failed to add blob store.')
    });
  }

  testBlobStore(name: string): void {
    this.busy = true;
    this.api.testBlobStore(name).pipe(finalize(() => this.busy = false)).subscribe({
      next: res => {
        this.blobStoreHealthMap[name] = res;
        this.notify(res.ok ? `Blob store '${name}' check passed` : `Blob store '${name}' reported an error`);
      },
      error: err => {
        this.blobStoreHealthMap[name] = { ok: false, error: this.errMsg(err, 'Check failed') };
      }
    });
  }

  removeBlobStore(name: string): void {
    this.busy = true;
    this.api.removeBlobStore(name).pipe(finalize(() => this.busy = false)).subscribe({
      next: res => {
        if (this.failIfNotOk(res, 'Could not remove blob store.')) {
          return;
        }
        this.notify(`Removed blob store '${name}'`);
        this.refreshAll();
      },
      error: err => this.error = this.errMsg(err, 'Could not remove blob store.')
    });
  }

  private failIfNotOk(
    res: { ok?: boolean; error?: string; message?: string } | null | undefined,
    fallback: string
  ): boolean {
    if (res && res.ok === false) {
      this.error = res.error || res.message || fallback;
      return true;
    }
    return false;
  }

  private notify(message: string): void {
    this.snackBar.open(message, 'Close', { duration: 3500 });
  }

  private errMsg(err: any, fallback: string): string {
    return err?.error?.message || err?.error?.error || err?.message || fallback;
  }
}

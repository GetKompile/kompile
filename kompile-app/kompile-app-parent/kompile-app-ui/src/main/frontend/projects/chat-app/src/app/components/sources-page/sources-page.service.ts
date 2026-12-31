/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
import { HttpClient, HttpContext, HttpParams } from '@angular/common/http';
import { Injectable } from '@angular/core';
import { Observable, Subject } from 'rxjs';
import { SKIP_ERROR_SNACKBAR } from '@shared/services/http-error.interceptor';

export interface HarnessSourceEntry {
  name: string;
  enabled: boolean;
  type: 'peer' | 'blob-store' | 'github-releases' | 'github-repo' | 'local-dir' | 'external-harness' | 'integration' | string;
  ref: string;
  mode: 'read-write' | 'read-only' | 'write-only' | string;
  priority: number;
  autoIncludeInSearch: boolean;
  autoDetected?: boolean;
  prefix?: string;
  description?: string;
  components: string[];
  defaultWriteFor?: string[];
  /** 'project' for entries in <project>/.kompile/config/sources.json, else 'global'. */
  scope?: 'project' | 'global' | string;
  /** Name of the stored github credential a github-repo source uses (never the token). */
  credential?: string;
}

export interface SourceCatalogItem {
  id: string;
  kind: 'local-runtime' | 'backend-libs' | 'extension' | 'distribution' | string;
  name: string;
  version: string;
  platform: string;
  backend: string;
  sizeBytes: number;
  hasSha256?: boolean;
  sha256?: string;
  sha256Ref?: string;
  downloadRef?: string;
  transport?: string;
  description?: string;
  compatible: boolean;
}

export interface SourceCatalogResponse {
  ok: boolean;
  source: string;
  sourceType: string;
  sourceRef: string;
  writable: boolean;
  kind: string;
  localPlatform: string;
  localBackendProfile: string;
  localInstalledBackend?: string;
  count: number;
  availableKinds: string[];
  items: SourceCatalogItem[];
}

export interface SourceInstallResponse {
  ok: boolean;
  source: string;
  sourceType: string;
  dryRun: boolean;
  targetInstallRoot?: string;
  item?: SourceCatalogItem;
  sha256?: string;
  sha256Verified?: boolean;
  binaryVerified?: boolean;
  compatible?: boolean;
  installedJars?: number;
  installedFiles?: number;
  extensionId?: string;
  extensionVersion?: string;
  message?: string;
}

export interface DiscoveredBackend {
  suggestedName: string;
  type: string;
  ref: string;
  mode: string;
  detail: string;
  alreadyAttached: boolean;
  autoDetected?: boolean;
  components: string[];
}

export interface SourcesStatusResponse {
  ok: boolean;
  configFile?: string;
  projectConfigFile?: string;
  projectConfigError?: string;
  projectIgnoredSources?: string[];
  projectIgnoredNotice?: string;
  configuredCount: number;
  autoDetectedCount?: number;
  discoveredUnattachedCount: number;
  sources: HarnessSourceEntry[];
  discovered: DiscoveredBackend[];
  defaultWriteTargets?: Record<string, string>;
  offlineStorageNotice?: string;
  availableComponents?: string[];
  availableTypes?: string[];
}

export interface SourceItemEntry {
  path: string;
  size: number;
  modifiedAt?: string;
  sha256?: string;
  scope?: string;
}

export interface SourceItemsResponse {
  ok: boolean;
  source: string;
  sourceType: string;
  component: string;
  count: number;
  totalCount?: number;
  offset?: number;
  limit?: number;
  hasMore?: boolean;
  items: SourceItemEntry[];
}

export interface SourceReadResponse {
  ok: boolean;
  source: string;
  sourceType: string;
  component: string;
  path: string;
  offset: number;
  returnedLines: number;
  totalLines: number;
  truncated: boolean;
  content: string;
}

export interface SourceSearchHit {
  source: string;
  sourceType: string;
  component: string;
  path: string;
  title: string;
  snippet: string;
  line: number;
  score: number;
  scope?: string;
}

export interface SourceSearchResponse {
  ok: boolean;
  query: string;
  hitCount: number;
  sourcesQueried: string[];
  sourceErrors?: Record<string, string>;
  hits: SourceSearchHit[];
}

export interface TransferResponse {
  ok: boolean;
  direction: 'pull' | 'push' | string;
  source: string;
  dryRun: boolean;
  itemCount: number;
  items: Array<{ component: string; sourcePath?: string; localPath?: string; path?: string; action: string }>;
}

export interface PeerListEntry {
  name?: string;
  peer?: string;
  address?: string;
  fingerprint?: string;
  transport?: string;
  remoteHomeId?: string;
  remoteHostname?: string;
  remotePlatform?: string;
  remoteBackendProfile?: string;
  remoteInstalledBackend?: string;
  remoteDetectedBackend?: string;
  remoteInstalledVariant?: string;
  remoteAllowArtifacts?: boolean;
  remoteAllowModels?: boolean;
  remoteAllowProviders?: boolean;
  remoteInstalledArtifacts?: string[];
  remoteInstalledBackends?: string[];
  remoteInstalledPlugins?: string[];
  selfPeer?: boolean;
  validSyncPeer?: boolean;
  duplicateOf?: string;
  invalidReason?: string;
  reciprocal?: boolean;
  inboundOnly?: boolean;
  remoteAddress?: string;
  lastSeenAt?: string;
  reciprocalNote?: string;
}

export interface PeerListResponse {
  ok: boolean;
  localHomeId?: string;
  localKompileHome?: string;
  localHostname?: string;
  localPlatform?: string;
  localBackendProfile?: string;
  localInstalledBackend?: string;
  localDetectedBackend?: string;
  localInstalledVariant?: string;
  localInstalledArtifacts?: string[];
  localInstalledBackends?: string[];
  localInstalledPlugins?: string[];
  localIdentityInitialized?: boolean;
  localFingerprint?: string;
  localTokenFile?: string;
  peers?: PeerListEntry[];
}

export interface PeerArtifactFileEntry {
  family: string;
  relativeDest: string;
  size: number;
  executable: boolean;
  backendCoupled: boolean;
}

export interface PeerArtifactSideInfo {
  platform: string;
  backendProfile: string;
  installedBackend?: string;
  detectedBackend?: string;
  installedVariant?: string;
  installedVersion?: string;
  allowArtifacts?: boolean;
  installedFamilies: string[];
  installedBackends: string[];
  installedPlugins: string[];
  files: PeerArtifactFileEntry[];
}

export interface PeerArtifactsResponse {
  ok: boolean;
  peer: string;
  local: PeerArtifactSideInfo;
  remote: PeerArtifactSideInfo;
  availableFamilies: string[];
}

export interface PeerArtifactTransferResult {
  ok: boolean;
  dryRun: boolean;
  artifacts?: {
    direction: 'pull' | 'push' | string;
    strategy: string;
    localPlatform?: string;
    localBackend?: string;
    remotePlatform?: string;
    remoteBackend?: string;
    targetPlatform?: string;
    targetBackend?: string;
    remoteAllowArtifacts?: boolean;
    reason?: string;
    items?: Array<{ family: string; dest: string; source: string }>;
    pulled?: string[];
    deployed?: string[];
  };
}

export interface LocalInstanceEntry {
  name: string;
  type: string;
  port: number;
  pid: number;
  startedAt?: string;
  kompileHome?: string;
  homeId?: string;
}

export interface BlobStoresResponse {
  ok: boolean;
  count: number;
  stores: Array<{ name: string; enabled: boolean; provider: string; readOnly: boolean; endpoint?: string; bucket?: string; localPath?: string; scopes?: string[] }>;
}

export interface DiscoveredPeerEntry {
  suggestedName: string;
  hostname?: string;
  host: string;
  port: number;
  address: string;
  fingerprint?: string;
  homeId?: string;
  platform?: string;
  backendProfile?: string;
  installedBackend?: string;
  detectedBackend?: string;
  installedVariant?: string;
  installedArtifacts?: string[];
  installedBackends?: string[];
  installedPlugins?: string[];
  allowAutoPair?: boolean;
  allowSearch?: boolean;
  allowArtifacts?: boolean;
  alreadyPaired?: boolean;
  pairedName?: string;
  components?: string[];
}

export interface PeerDiscoverResponse {
  ok: boolean;
  localHomeId?: string;
  localHostname?: string;
  discoveryPort?: number;
  count: number;
  discovered: DiscoveredPeerEntry[];
}

export interface PeerListenerStatus {
  ok: boolean;
  listening: boolean;
  external?: boolean;
  pid?: number;
  bind?: string;
  port?: number;
  fingerprint?: string;
  project?: string;
  components?: string[];
  searchableComponents?: string[];
  allowSearch?: boolean;
  allowArtifacts?: boolean;
  allowModels?: boolean;
  allowProviders?: boolean;
  exposedProviders?: string[];
  allowDelete?: boolean;
  allowJudge?: boolean;
  broadcast?: boolean;
  discoveryPort?: number;
  startedAt?: string;
  logFile?: string;
  logTail?: string;
  stopped?: boolean;
  note?: string;
  localHomeId?: string;
  localKompileHome?: string;
  localHostname?: string;
  localIdentityInitialized?: boolean;
  localFingerprint?: string;
  localTokenFile?: string;
  activeInstances?: LocalInstanceEntry[];
  activeWebInstanceCount?: number;
  duplicateInstancesDetected?: boolean;
  duplicateInstanceWarning?: string;
  availableListenerComponents?: string[];
}

export interface StartPeerListenerRequest {
  bind?: string;
  port?: number;
  components?: string[];
  searchComponents?: string[];
  allowSearch?: boolean;
  allowArtifacts?: boolean;
  allowModels?: boolean;
  allowProviders?: boolean;
  exposedProviders?: string[];
  allowDelete?: boolean;
  allowJudge?: boolean;
  autoInit?: boolean;
  broadcast?: boolean;
}

export interface LocalModelRuntimeOverrides {
  maxPrefillLength?: number | null;
  maxKvCacheLength?: number | null;
  prefillChunkSize?: number | null;
  maxStreams?: number | null;
  pagedKvBlockSize?: number | null;
  failClosedMemoryAdmission?: boolean | null;
  decodePipelineDepth?: number | null;
  pagedKvAttention?: boolean | null;
  maxQueueDepth?: number | null;
  enableNgramSpeculation?: boolean | null;
  enableKvPreemption?: boolean | null;
  enableKvHostSwap?: boolean | null;
  enablePersistentPrefixCache?: boolean | null;
  kvCacheQuantFormat?: string | null;
  activeKvQuantFormat?: string | null;
  enableAsyncDetokenization?: boolean | null;
  enableRuntimeLoraHooks?: boolean | null;
  idleUnloadMinutes?: number | null;
  maxResidentServers?: number | null;
  maxNewTokens?: number | null;
  speculativeDrafter?: string | null;
  maxSpeculativeTokens?: number | null;
  draftModelPath?: string | null;
  mtpHeadPath?: string | null;
  decodeStrategy?: string | null;
}

export interface LocalModelRuntimeConfigPayload {
  defaults?: LocalModelRuntimeOverrides;
  models?: Record<string, LocalModelRuntimeOverrides>;
}

export interface LocalModelServerInfo {
  modelId: string;
  pid: number;
  host: string;
  port: number;
  baseUrl: string;
  mode: string;
  startedAt?: string;
  logFile?: string;
  declaredContextLength?: number;
  maxContextLength?: number;
  maxPrefillLength?: number;
  maxKvCacheLength?: number;
  prefillChunkSize?: number;
  sizingMode?: string;
  runtimeSizingSummary?: string;
  estimatedMemoryBytes?: number;
  availableMemoryBytes?: number;
  continuousBatching?: boolean;
  maxStreams?: number;
  activeStreams?: number;
  queuedStreams?: number;
  inFlightRequests?: number;
  idleShutdownMs?: number;
  idleRemainingMs?: number;
  sdzCached?: boolean;
  sdzFile?: string;
  sdzBytes?: number;
  activeDiagnosticsSignature?: string;
  diagnosticsDrift?: boolean;
  activeDecodeMode?: string;
  activeSpeculativeDrafter?: string;
  configuredSpeculativeDrafter?: string;
  configuredDecodeStrategy?: string;
  maxSpeculativeTokens?: number;
  bundledMtpDetected?: boolean;
  bundledMtpActive?: boolean;
  bundledMtpDisabledReason?: string;
  speculativeSupported?: boolean;
  speculativeDisabledReason?: string;
  draftModelLoaded?: boolean;
  draftModelPath?: string;
  mtpHeadSource?: string;
  mtpHeadFormat?: string;
  mtpHeadPath?: string;
  speculativeProposedTokens?: number;
  speculativeAcceptedTokens?: number;
  speculativeSteps?: number;
  speculativeAcceptanceRate?: number;
  meanTokensPerStep?: number;
}

export interface LocalModelsStatusResponse {
  ok: boolean;
  hostPlatform: string;
  detectedBackend: string;
  effectiveBackend: string;
  localRuntimeInstalled: boolean;
  localRuntimeLoaded?: boolean;
  modelServingInstalled: boolean;
  servingLauncherPath?: string;
  stagingUrl: string;
  stagingHealthy: boolean;
  installedCount: number;
  pipelinesCacheDir?: string;
  runtimeConfig?: LocalModelRuntimeConfigPayload;
  configuredDiagnosticsSignature?: string;
  hasDiagnosticsDrift?: boolean;
  runningServers: LocalModelServerInfo[];
  activeStarts?: LocalModelStartJob[];
}

export interface LocalModelEntry {
  id: string;
  source: string;
  path?: string;
  sizeBytes: number;
  removable?: boolean;
  staged?: boolean;
  sdzCached?: boolean;
  sdzStale?: boolean;
  sdzFile?: string;
  sdzBytes?: number;
  stagingUrl?: string;
  serving: boolean;
  servingUrl?: string;
  servingPid?: number;
  servingMode?: string;
  starting?: boolean;
  startingPhase?: string;
  startingMessage?: string;
  startingSource?: string;
  startingJobId?: string;
  logFile?: string;
  logId?: string;
  contextWindow?: number;
  bundledMtpDetected?: boolean;
  mtpPredictorLayers?: number;
  declaredContextLength?: number;
  maxPrefillLength?: number;
  maxKvCacheLength?: number;
  prefillChunkSize?: number;
  sizingMode?: string;
  runtimeSizingSummary?: string;
  estimatedMemoryBytes?: number;
  availableMemoryBytes?: number;
  continuousBatching?: boolean;
  maxStreams?: number;
  activeStreams?: number;
  queuedStreams?: number;
  inFlightRequests?: number;
  idleShutdownMs?: number;
  idleRemainingMs?: number;
  runtimeOverrides?: LocalModelRuntimeOverrides;
  activeDiagnosticsSignature?: string;
  diagnosticsDrift?: boolean;
  artifactKind?: string;
  workflowType?: string;
  baseModelId?: string;
  deployable?: boolean;
  createdAt?: string;
  metrics?: Record<string, any>;
}

export interface LocalModelsListResponse {
  ok: boolean;
  count: number;
  runtimeConfig?: LocalModelRuntimeConfigPayload;
  models: LocalModelEntry[];
}

export interface HuggingFaceModelEntry {
  id: string;
  downloads: number;
  likes: number;
  pipelineTag?: string;
  gated?: boolean;
  privateRepo?: boolean;
  ggufReady?: boolean;
  lastModified?: string;
  cachedLocally?: boolean;
  tags?: string[];
}

export interface HuggingFaceSearchResponse {
  ok: boolean;
  query: string;
  ggufOnly: boolean;
  count: number;
  models: HuggingFaceModelEntry[];
}

export interface HuggingFaceModelShard {
  index: number;
  total: number;
  path: string;
  size: number;
}

export interface HuggingFaceModelCandidate {
  candidateId: string;
  path: string;
  displayPath?: string;
  size: number;
  weightsSize?: number;
  format: string;
  quantization: string;
  shardCount?: number;
  declaredShardTotal?: number;
  recommended?: boolean;
  shards?: HuggingFaceModelShard[];
  assets?: string[];
}

export interface HuggingFaceRepoInspectResponse {
  ok: boolean;
  reference?: string;
  repository: string;
  revision: string;
  downloads?: number;
  likes?: number;
  pipelineTag?: string;
  gated?: boolean;
  private?: boolean;
  cachedLocally?: boolean;
  companionGgufRepo?: string;
  candidateCount?: number;
  candidates: HuggingFaceModelCandidate[];
}

export interface LocalModelDownloadJob {
  ok: boolean;
  jobId: string;
  repository: string;
  revision?: string;
  quantization?: string;
  status: 'queued' | 'resolving' | 'downloading' | 'completed' | 'failed' | 'cancelled' | string;
  phase?: string;
  active: boolean;
  alreadyRunning?: boolean;
  fileName?: string;
  bytesDownloaded?: number;
  totalBytes?: number;
  fileBytesDownloaded?: number;
  fileTotalBytes?: number;
  fileIndex?: number;
  totalFiles?: number;
  percent?: number;
  bytesPerSecond?: number;
  message?: string;
  error?: string;
  directory?: string;
  sizeBytes?: number;
  startedAtMs?: number;
  updatedAtMs?: number;
  completedAtMs?: number;
}

export interface LocalModelDownloadsResponse {
  ok: boolean;
  count: number;
  downloads: LocalModelDownloadJob[];
}

export interface LocalModelStartStep {
  phase: string;
  message: string;
  detail?: string;
  completed: boolean;
  startedAtMs?: number;
}

export interface LocalModelStartJob {
  ok: boolean;
  jobId: string;
  modelId: string;
  action?: 'start' | 'restart' | string;
  source?: 'chat' | 'manual' | string;
  viaStaging?: boolean;
  status: 'queued' | 'resolving' | 'downloading' | 'converting' | 'evicting'
    | 'starting_server' | 'loading_model' | 'compiling' | 'completed' | 'failed' | 'cancelled' | string;
  phase?: string;
  active: boolean;
  alreadyRunning?: boolean;
  message?: string;
  detail?: string;
  elapsedMs?: number;
  phaseElapsedMs?: number;
  bytesProcessed?: number;
  totalBytes?: number;
  percent?: number;
  fileIndex?: number;
  totalFiles?: number;
  steps?: LocalModelStartStep[];
  server?: LocalModelServerInfo;
  error?: string;
  startedAt?: string;
  updatedAt?: string;
  completedAt?: string;
}

export interface LocalModelStartsResponse {
  ok: boolean;
  count: number;
  starts: LocalModelStartJob[];
}

export interface PeerModelEntry {
  id: string;
  peer: string;
  remoteModelId: string;
  qualifiedId: string;
  kind?: 'local' | 'provider' | 'subagent' | string;
  remoteProvider?: string;
  vendor?: string;
  authMethod?: string;
  agent?: string;
  source?: string;
  serving?: boolean;
  sizeBytes?: number;
}

export interface PeerModelsResponse {
  ok: boolean;
  count: number;
  peers?: Array<{ ok: boolean; peer: string; address?: string; platform?: string; backendProfile?: string; count: number; error?: string }>;
  models: PeerModelEntry[];
}

export interface LocalModelDiagnosticsState {
  dspDiagnostics: string;
  dspDiagnosticsLevel: 'summary' | 'detailed' | 'full' | string;
  opTiming: boolean;
  tritonVerbose: boolean;
  debug: boolean;
  verbose: boolean;
  javacppLoggerDebug: boolean;
  servingLogLevel?: 'ERROR' | 'WARN' | 'INFO' | 'DEBUG' | string;
  anyEnabled?: boolean;
}

export interface LocalModelAdapterDescriptor {
  adapterId: string;
  rank: number;
  alpha: number;
  hasLmHead?: boolean;
  hasLogits?: boolean;
  projectionTargets?: string[];
}

export interface LocalModelAdaptersResponse {
  ok: boolean;
  running: boolean;
  modelId?: string;
  baseUrl?: string;
  count: number;
  adapters: LocalModelAdapterDescriptor[];
  message?: string;
  error?: string;
}

export interface LocalModelDiagnosticsLogRef {
  label: string;
  logId: string;
  path: string;
  sizeBytes?: number;
  modifiedAt?: string;
}

export interface LocalModelDiagnosticsResponse {
  ok: boolean;
  changed?: boolean;
  recycledServers?: number;
  configFile?: string;
  message?: string;
  diagnostics: LocalModelDiagnosticsState;
  recentLogs?: LocalModelDiagnosticsLogRef[];
}

@Injectable({ providedIn: 'root' })
export class HarnessSourcesService {
  private readonly base = '/api/agents/chat/sources';
  private static readonly PROJECT_KEY = 'kompile.sources.projectDirectory';
  private static readonly LOCAL_MODELS_CHANNEL = 'kompile-local-models';
  private static readonly LOCAL_MODELS_STORAGE_KEY = 'kompile.localModels.updatedAt';
  private project = '';
  private readonly localModelsChangedSubject = new Subject<string>();
  readonly localModelsChanged$: Observable<string> = this.localModelsChangedSubject.asObservable();
  private localModelsBroadcastChannel: BroadcastChannel | null = null;

  constructor(private readonly http: HttpClient) {
    try {
      this.project = localStorage.getItem(HarnessSourcesService.PROJECT_KEY) ?? '';
    } catch {
      this.project = '';
    }
    if (typeof window !== 'undefined') {
      try {
        if (typeof BroadcastChannel !== 'undefined') {
          this.localModelsBroadcastChannel = new BroadcastChannel(HarnessSourcesService.LOCAL_MODELS_CHANNEL);
          this.localModelsBroadcastChannel.onmessage = () => this.localModelsChangedSubject.next('broadcast');
        }
      } catch {
        this.localModelsBroadcastChannel = null;
      }
      window.addEventListener('storage', (evt: StorageEvent) => {
        if (evt.key === HarnessSourcesService.LOCAL_MODELS_STORAGE_KEY) {
          this.localModelsChangedSubject.next('storage');
        }
      });
    }
  }

  /** Broadcasts a local-model lifecycle change to all open views and browser tabs. */
  notifyLocalModelsChanged(origin = 'external'): void {
    this.localModelsChangedSubject.next(origin);
    if (typeof window === 'undefined') return;
    try {
      this.localModelsBroadcastChannel?.postMessage({ at: Date.now() });
    } catch {
      // BroadcastChannel unavailable or closed.
    }
    try {
      localStorage.setItem(HarnessSourcesService.LOCAL_MODELS_STORAGE_KEY, String(Date.now()));
    } catch {
      // Storage unavailable (private window).
    }
  }

  /**
   * Absolute project directory every sources call is scoped to; project-scoped sources such as
   * github-repo live in <project>/.kompile. Empty = the server's working directory.
   */
  get projectDirectory(): string {
    return this.project;
  }

  set projectDirectory(value: string) {
    this.project = (value ?? '').trim();
    try {
      if (this.project) localStorage.setItem(HarnessSourcesService.PROJECT_KEY, this.project);
      else localStorage.removeItem(HarnessSourcesService.PROJECT_KEY);
    } catch {
      // Storage unavailable (private window): the selection lasts for this page only.
    }
  }

  private scoped(params: HttpParams = new HttpParams()): HttpParams {
    return this.project ? params.set('projectDirectory', this.project) : params;
  }

  private opts(silent: boolean): { context?: HttpContext } {
    return silent ? { context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true) } : {};
  }

  status(silent = false): Observable<SourcesStatusResponse> {
    return this.http.get<SourcesStatusResponse>(this.base, { ...this.opts(silent), params: this.scoped() });
  }

  autoAttach(apply: boolean): Observable<any> {
    return this.http.post(`${this.base}/auto-attach`, { apply }, { params: this.scoped() });
  }

  addSource(body: {
    name: string;
    type: string;
    ref: string;
    mode: string;
    components: string[];
    priority?: number;
    prefix?: string;
    autoIncludeInSearch?: boolean;
    defaultWriteFor?: string[];
    description?: string;
    credential?: string;
  }): Observable<any> {
    return this.http.post(this.base, body, { params: this.scoped() });
  }

  configureSource(name: string, body: {
    enabled?: boolean;
    mode?: string;
    components?: string[];
    priority?: number;
    prefix?: string;
    autoIncludeInSearch?: boolean;
    defaultWriteFor?: string[];
  }): Observable<any> {
    return this.http.put(`${this.base}/${encodeURIComponent(name)}`, body, { params: this.scoped() });
  }

  removeSource(name: string): Observable<any> {
    return this.http.delete(`${this.base}/${encodeURIComponent(name)}`, { params: this.scoped() });
  }

  testSources(name?: string): Observable<any> {
    return this.http.post(`${this.base}/test`, name ? { name } : {}, { params: this.scoped() });
  }

  search(query: string, components: string[], source: string, includeLocal: boolean, limit = 30): Observable<SourceSearchResponse> {
    let params = new HttpParams()
      .set('query', query)
      .set('includeLocal', String(includeLocal))
      .set('limit', String(limit));
    if (components.length > 0) params = params.set('components', components.join(','));
    if (source && source !== 'all') params = params.set('source', source);
    return this.http.get<SourceSearchResponse>(`${this.base}/search`, { params: this.scoped(params) });
  }

  listItems(source: string, component: string, prefix = '', query = '', offset = 0, limit = 100): Observable<SourceItemsResponse> {
    let params = new HttpParams()
      .set('component', component)
      .set('offset', String(Math.max(0, offset)))
      .set('limit', String(limit > 0 ? limit : 100));
    if (prefix.trim()) params = params.set('prefix', prefix.trim());
    if (query.trim()) params = params.set('query', query.trim());
    return this.http.get<SourceItemsResponse>(`${this.base}/${encodeURIComponent(source)}/items`, { params: this.scoped(params) });
  }

  readItem(source: string, component: string, path: string, offset = 1, limit = 200): Observable<SourceReadResponse> {
    const params = new HttpParams()
      .set('component', component)
      .set('path', path)
      .set('offset', String(offset))
      .set('limit', String(limit));
    return this.http.get<SourceReadResponse>(`${this.base}/${encodeURIComponent(source)}/read`, { params: this.scoped(params) });
  }

  writeItem(source: string, component: string, path: string, content: string): Observable<any> {
    return this.http.post(`${this.base}/${encodeURIComponent(source)}/write`, { component, path, content }, { params: this.scoped() });
  }

  deleteItem(source: string, component: string, path: string): Observable<any> {
    return this.http.post(`${this.base}/${encodeURIComponent(source)}/delete`, { component, path }, { params: this.scoped() });
  }

  pull(source: string, components: string[], paths: string[], apply: boolean): Observable<TransferResponse> {
    return this.http.post<TransferResponse>(`${this.base}/${encodeURIComponent(source)}/pull`,
      { components, paths, apply }, { params: this.scoped() });
  }

  push(source: string, components: string[], paths: string[], apply: boolean): Observable<TransferResponse> {
    return this.http.post<TransferResponse>(`${this.base}/${encodeURIComponent(source)}/push`,
      { components, paths, apply }, { params: this.scoped() });
  }

  getSourceCatalog(source: string, kind = 'all', silent = false): Observable<SourceCatalogResponse> {
    let params = new HttpParams();
    if (kind && kind !== 'all') {
      params = params.set('kind', kind);
    }
    return this.http.get<SourceCatalogResponse>(`${this.base}/${encodeURIComponent(source)}/catalog`,
      { ...this.opts(silent), params: this.scoped(params) });
  }

  installFromSource(
    source: string,
    body: { artifactId?: string; kind?: string; backend?: string; replace?: boolean; apply: boolean }
  ): Observable<SourceInstallResponse> {
    return this.http.post<SourceInstallResponse>(`${this.base}/${encodeURIComponent(source)}/install`, body,
      { params: this.scoped() });
  }

  listPeers(silent = false): Observable<PeerListResponse> {
    return this.http.get<PeerListResponse>(`${this.base}/peers`, this.opts(silent));
  }

  discoverPeers(timeoutMs = 1200, silent = false): Observable<PeerDiscoverResponse> {
    const params = new HttpParams().set('timeoutMs', String(timeoutMs));
    return this.http.get<PeerDiscoverResponse>(`${this.base}/peers/discover`, { ...this.opts(silent), params });
  }

  initPeerIdentity(): Observable<any> {
    return this.http.post(`${this.base}/peers/init`, {});
  }

  addPeer(body: { name: string; address?: string; fingerprint?: string; tokenFile?: string; autoAttachSource: boolean }): Observable<any> {
    return this.http.post(`${this.base}/peers`, body);
  }

  peerStatus(name: string, silent = false): Observable<any> {
    return this.http.get(`${this.base}/peers/${encodeURIComponent(name)}/status`, this.opts(silent));
  }

  peerArtifacts(name: string, silent = false): Observable<PeerArtifactsResponse> {
    return this.http.get<PeerArtifactsResponse>(`${this.base}/peers/${encodeURIComponent(name)}/artifacts`, this.opts(silent));
  }

  transferPeerArtifacts(
    name: string,
    body: { direction: 'pull' | 'push'; artifacts: string[]; backend?: string; apply: boolean }
  ): Observable<PeerArtifactTransferResult> {
    return this.http.post<PeerArtifactTransferResult>(`${this.base}/peers/${encodeURIComponent(name)}/artifacts/transfer`, body);
  }

  removePeer(name: string): Observable<any> {
    return this.http.delete(`${this.base}/peers/${encodeURIComponent(name)}`);
  }

  getPeerListenerStatus(silent = false): Observable<PeerListenerStatus> {
    return this.http.get<PeerListenerStatus>(`${this.base}/peers/listener`, this.opts(silent));
  }

  startPeerListener(body: StartPeerListenerRequest): Observable<PeerListenerStatus> {
    return this.http.post<PeerListenerStatus>(`${this.base}/peers/listener/start`, body);
  }

  stopPeerListener(): Observable<PeerListenerStatus> {
    return this.http.post<PeerListenerStatus>(`${this.base}/peers/listener/stop`, {});
  }

  getLocalModelsStatus(silent = false): Observable<LocalModelsStatusResponse> {
    return this.http.get<LocalModelsStatusResponse>(`${this.base}/local-models/status`, this.opts(silent));
  }

  getLocalModelsList(silent = false): Observable<LocalModelsListResponse> {
    return this.http.get<LocalModelsListResponse>(`${this.base}/local-models/list`, this.opts(silent));
  }

  searchHuggingFaceModels(query: string, ggufOnly = true, limit = 20): Observable<HuggingFaceSearchResponse> {
    let params = new HttpParams()
      .set('ggufOnly', String(ggufOnly))
      .set('limit', String(limit));
    if (query.trim()) params = params.set('q', query.trim());
    return this.http.get<HuggingFaceSearchResponse>(`${this.base}/local-models/search`, { params });
  }

  inspectHuggingFaceRepo(repository: string, revision?: string): Observable<HuggingFaceRepoInspectResponse> {
    let params = new HttpParams().set('repository', repository.trim());
    if (revision?.trim()) params = params.set('revision', revision.trim());
    return this.http.get<HuggingFaceRepoInspectResponse>(`${this.base}/local-models/inspect`, { params });
  }

  downloadLocalModel(repository: string, revision?: string, quant?: string): Observable<any> {
    return this.http.post(`${this.base}/local-models/download`, {
      repository,
      revision: revision?.trim() || undefined,
      ...(quant?.trim() ? { quant: quant.trim() } : {})
    });
  }

  startLocalModelDownload(repository: string, revision?: string, quant?: string): Observable<LocalModelDownloadJob> {
    return this.http.post<LocalModelDownloadJob>(`${this.base}/local-models/downloads`, {
      repository,
      revision: revision?.trim() || undefined,
      ...(quant?.trim() ? { quant: quant.trim() } : {})
    });
  }

  listLocalModelDownloads(silent = false): Observable<LocalModelDownloadsResponse> {
    return this.http.get<LocalModelDownloadsResponse>(
      `${this.base}/local-models/downloads`,
      this.opts(silent)
    );
  }

  cancelLocalModelDownload(jobId: string): Observable<LocalModelDownloadJob> {
    return this.http.post<LocalModelDownloadJob>(
      `${this.base}/local-models/downloads/${encodeURIComponent(jobId)}/cancel`,
      {}
    );
  }

  localModelDownloadStreamUrl(jobId: string): string {
    return `${this.base}/local-models/downloads/${encodeURIComponent(jobId)}/stream`;
  }

  startLocalModel(modelId: string, port?: number, viaStaging = false): Observable<any> {
    return this.http.post(`${this.base}/local-models/start`, {
      modelId,
      port: port || undefined,
      viaStaging
    });
  }

  startLocalModelAsync(
    modelId?: string,
    port?: number,
    viaStaging = false,
    restart = false
  ): Observable<LocalModelStartJob> {
    return this.http.post<LocalModelStartJob>(`${this.base}/local-models/starts`, {
      modelId: modelId?.trim() || undefined,
      port: port || undefined,
      viaStaging,
      restart
    });
  }

  listLocalModelStarts(silent = false): Observable<LocalModelStartsResponse> {
    return this.http.get<LocalModelStartsResponse>(
      `${this.base}/local-models/starts`,
      this.opts(silent)
    );
  }

  cancelLocalModelStart(jobId: string): Observable<LocalModelStartJob> {
    return this.http.post<LocalModelStartJob>(
      `${this.base}/local-models/starts/${encodeURIComponent(jobId)}/cancel`,
      {}
    );
  }

  localModelStartStreamUrl(jobId: string): string {
    return `${this.base}/local-models/starts/${encodeURIComponent(jobId)}/stream`;
  }

  getLocalModelsConfig(modelId?: string, silent = false): Observable<any> {
    let params = new HttpParams();
    if (modelId?.trim()) params = params.set('modelId', modelId.trim());
    return this.http.get(`${this.base}/local-models/config`, { ...this.opts(silent), params });
  }

  updateLocalModelsConfig(body: {
    modelId?: string;
    maxPrefillLength?: string;
    maxKvCacheLength?: string;
    prefillChunkSize?: string;
    maxStreams?: string;
    pagedKvBlockSize?: string;
    failClosedMemoryAdmission?: string;
    decodePipelineDepth?: string;
    pagedKvAttention?: string;
    maxQueueDepth?: string;
    enableNgramSpeculation?: string;
    enableKvPreemption?: string;
    enableKvHostSwap?: string;
    enablePersistentPrefixCache?: string;
    kvCacheQuantFormat?: string;
    activeKvQuantFormat?: string;
    enableAsyncDetokenization?: string;
    enableRuntimeLoraHooks?: string;
    idleUnloadMinutes?: string;
    maxResidentServers?: string;
    maxNewTokens?: string;
    speculativeDrafter?: string;
    maxSpeculativeTokens?: string;
    draftModelPath?: string;
    mtpHeadPath?: string;
    decodeStrategy?: string;
    reset?: boolean;
  }): Observable<any> {
    return this.http.post(`${this.base}/local-models/config`, body);
  }

  getLocalModelAdapters(modelId?: string, silent = false): Observable<LocalModelAdaptersResponse> {
    const q = modelId ? `?modelId=${encodeURIComponent(modelId)}` : '';
    return this.http.get<LocalModelAdaptersResponse>(
      `${this.base}/local-models/adapters${q}`,
      this.opts(silent)
    );
  }

  loadLocalModelAdapter(body: { modelId?: string; adapterId: string; path: string }): Observable<any> {
    return this.http.post(`${this.base}/local-models/adapters`, body);
  }

  unloadLocalModelAdapter(adapterId: string, modelId?: string): Observable<any> {
    const q = modelId ? `?modelId=${encodeURIComponent(modelId)}` : '';
    return this.http.delete(`${this.base}/local-models/adapters/${encodeURIComponent(adapterId)}${q}`);
  }

  getLocalModelsDiagnostics(silent = false): Observable<LocalModelDiagnosticsResponse> {
    return this.http.get<LocalModelDiagnosticsResponse>(
      `${this.base}/local-models/diagnostics`,
      this.opts(silent)
    );
  }

  updateLocalModelsDiagnostics(body: {
    dspDiagnostics?: string;
    dspDiagnosticsLevel?: string;
    opTiming?: boolean;
    tritonVerbose?: boolean;
    debug?: boolean;
    verbose?: boolean;
    javacppLoggerDebug?: boolean;
    servingLogLevel?: string;
    reset?: boolean;
  }): Observable<LocalModelDiagnosticsResponse> {
    return this.http.post<LocalModelDiagnosticsResponse>(`${this.base}/local-models/diagnostics`, body);
  }

  buildRawLogUrl(logId: string, download = false, tail?: number): string {
    const params = new URLSearchParams({ logId });
    if (download) {
      params.set('download', 'true');
      if (tail && tail > 0) {
        params.set('tail', String(tail));
      }
    } else {
      params.set('tail', String(tail && tail > 0 ? tail : 2000));
    }
    return `/api/agents/chat/processes/logs/raw?${params.toString()}`;
  }

  stopLocalModel(modelId: string): Observable<any> {
    return this.http.post(`${this.base}/local-models/stop`, { modelId });
  }

  stopAllLocalModels(): Observable<any> {
    return this.http.post(`${this.base}/local-models/stop-all`, {});
  }

  restartLocalModels(modelId?: string): Observable<any> {
    return this.http.post(`${this.base}/local-models/restart`, modelId?.trim() ? { modelId: modelId.trim() } : {});
  }

  removeLocalModel(modelId: string): Observable<any> {
    return this.http.post(`${this.base}/local-models/remove`, { modelId });
  }

  getPeerModels(peer?: string, silent = false): Observable<PeerModelsResponse> {
    let params = new HttpParams();
    if (peer?.trim()) params = params.set('peer', peer.trim());
    return this.http.get<PeerModelsResponse>(`${this.base}/peers/models`, { ...this.opts(silent), params });
  }

  listBlobStores(silent = false): Observable<BlobStoresResponse> {
    return this.http.get<BlobStoresResponse>(`${this.base}/blob-stores`, this.opts(silent));
  }

  addBlobStore(body: {
    name: string;
    provider: string;
    localPath?: string;
    endpoint?: string;
    bucket?: string;
    region?: string;
    prefix?: string;
    fingerprint?: string;
    secretFile?: string;
    useEnvCredentials?: boolean;
    readOnly?: boolean;
    autoAttachSource?: boolean;
  }): Observable<any> {
    return this.http.post(`${this.base}/blob-stores`, body);
  }

  testBlobStore(name: string): Observable<any> {
    return this.http.post(`${this.base}/blob-stores/${encodeURIComponent(name)}/test`, {});
  }

  removeBlobStore(name: string): Observable<any> {
    return this.http.delete(`${this.base}/blob-stores/${encodeURIComponent(name)}`);
  }
}

/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
import { CommonModule } from '@angular/common';
import {
  Component,
  ElementRef,
  EventEmitter,
  Input,
  NgZone,
  OnChanges,
  OnDestroy,
  OnInit,
  Optional,
  Output,
  SimpleChanges,
  ViewChild
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatSelectModule } from '@angular/material/select';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { Subscription } from 'rxjs';
import { finalize } from 'rxjs/operators';
import {
  HarnessSourcesService,
  HuggingFaceModelCandidate,
  HuggingFaceModelEntry,
  HuggingFaceRepoInspectResponse,
  LocalModelAdapterDescriptor,
  LocalModelDiagnosticsResponse,
  LocalModelDownloadJob,
  LocalModelEntry,
  LocalModelRuntimeOverrides,
  LocalModelServerInfo,
  LocalModelStartJob,
  LocalModelsStatusResponse
} from '../sources-page/sources-page.service';

import { WebGpuSetupGuideComponent } from '../webgpu-setup-guide/webgpu-setup-guide.component';

@Component({
  selector: 'app-local-models-panel',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatButtonModule,
    MatCardModule,
    MatCheckboxModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatProgressBarModule,
    MatProgressSpinnerModule,
    MatSelectModule,
    MatSnackBarModule,
    WebGpuSetupGuideComponent
  ],
  templateUrl: './local-models-panel.component.html',
  styleUrls: ['./local-models-panel.component.css']
})
export class LocalModelsPanelComponent implements OnInit, OnChanges, OnDestroy {
  @Input() openDiagnostics = false;
  @Output() useInChat = new EventEmitter<string>();
  @Output() useInBrowserWebGpu = new EventEmitter<string>();
  @Output() adaptModel = new EventEmitter<{ modelId: string; workflow: string }>();
  @Output() modelsChanged = new EventEmitter<void>();

  @ViewChild('localDiagDetails') localDiagDetailsRef?: ElementRef<HTMLDetailsElement>;
  @ViewChild('speculativeDetails') speculativeDetailsRef?: ElementRef<HTMLDetailsElement>;

  error = '';
  localModelsStatus: LocalModelsStatusResponse | null = null;
  localModels: LocalModelEntry[] = [];
  localModelsLoading = false;
  localModelBusyId = '';
  unloadingAll = false;

  // HuggingFace search & downloads
  hfQuery = '';
  hfGgufOnly = true;
  hfSearchLoading = false;
  hfSearched = false;
  hfResults: HuggingFaceModelEntry[] = [];
  hfCustomRepo = '';
  hfInspectLoading = false;
  hfInspectTarget = '';
  hfInspectedRepo: HuggingFaceRepoInspectResponse | null = null;
  hfDownloads: LocalModelDownloadJob[] = [];
  localModelStarts: LocalModelStartJob[] = [];

  // Runtime sizing, concurrency & unloading controls
  localRuntimeConfigModel = '';
  localRuntimePrefillInput = 'auto';
  localRuntimeKvInput = 'auto';
  localRuntimeChunkInput = 'auto';
  localRuntimeStreamsInput = 'auto';
  localRuntimeIdleUnloadInput = 'auto';
  localRuntimeMaxResidentInput = 'auto';
  localRuntimeMaxNewTokensInput = 'auto';
  localRuntimePagedBlockInput = 'auto';
  localRuntimeDecodeDepthInput = 'auto';
  localRuntimeFailClosedInput = 'auto';
  localRuntimePagedKvInput = 'auto';
  localRuntimeMaxQueueInput = 'auto';
  localRuntimeNgramSpecInput = 'auto';
  localRuntimeSpecDrafterInput = 'default';
  localRuntimeSpecTokensInput = 'auto';
  localRuntimeDraftModelInput = '';
  localRuntimeMtpHeadInput = '';
  localRuntimeDecodeStrategyInput = 'default';
  speculativeDetailsOpen = false;
  readonly specTokenPresets = [
    { label: 'Auto', value: 'auto' },
    { label: '2', value: '2' },
    { label: '3', value: '3' },
    { label: '4', value: '4' },
    { label: '6', value: '6' }
  ];
  localRuntimeKvPreemptInput = 'auto';
  localRuntimeKvHostSwapInput = 'auto';
  localRuntimePersistPrefixInput = 'auto';
  localRuntimeColdKvQuantInput = 'auto';
  localRuntimeActiveKvQuantInput = 'auto';
  localRuntimeAsyncDetokInput = 'auto';
  localRuntimeLoraHooksInput = 'auto';
  localRuntimeSaving = false;

  // Multi-LoRA adapters
  localAdapters: LocalModelAdapterDescriptor[] = [];
  localAdaptersRunning = false;
  localAdaptersModelId = '';
  localAdaptersMessage = '';
  localAdapterIdInput = '';
  localAdapterPathInput = '';
  localAdaptersBusy = false;

  // Diagnostics
  localDiagDetailsOpen = false;
  localDiagDspInput = '';
  localDiagDspLevel = 'full';
  localDiagServingLogLevel = 'WARN';
  localDiagOpTiming = false;
  localDiagTritonVerbose = false;
  localDiagDebug = false;
  localDiagVerbose = false;
  localDiagJavacppDebug = false;
  localDiagSaving = false;
  localDiagRecentLogs: Array<{ label?: string; logId?: string; path?: string }> = [];

  readonly dspDiagnosticPresets = [
    { label: 'Off', value: '' },
    { label: 'ALL', value: 'ALL' },
    { label: 'GRAPH_REPLAY,SEGMENT', value: 'GRAPH_REPLAY,SEGMENT' },
    { label: 'EXECUTE,TIMING', value: 'EXECUTE,TIMING' }
  ];

  private readonly downloadEventSources = new Map<string, EventSource>();
  private readonly startEventSources = new Map<string, EventSource>();
  private readonly dismissedDownloadIds = new Set<string>();
  private readonly notifiedDownloadIds = new Set<string>();
  private readonly dismissedStartIds = new Set<string>();
  private readonly notifiedStartIds = new Set<string>();
  private readonly startJobAnchorMs = new Map<string, number>();
  private downloadPollHandle: ReturnType<typeof setInterval> | null = null;
  private startPollHandle: ReturnType<typeof setInterval> | null = null;
  private startElapsedTickHandle: ReturnType<typeof setInterval> | null = null;
  private liveSyncHandle: ReturnType<typeof setInterval> | null = null;
  private liveSyncInFlight = false;
  private destroyed = false;
  private localModelsChangedSub: Subscription | null = null;
  private readonly localModelsEventOrigin = `local-models-panel-${Math.random().toString(36).slice(2, 8)}`;
  private lastLiveStateSignature = '';
  private readonly onWindowFocus = () => this.runInZone(() => this.refreshLocalModels(true));
  private readonly onVisibilityChange = () => {
    if (typeof document !== 'undefined' && !document.hidden) {
      this.runInZone(() => this.refreshLocalModels(true));
    }
  };
  private startElapsedNowMs = Date.now();

  constructor(
    private readonly api: HarnessSourcesService,
    @Optional() private readonly snackBar?: MatSnackBar,
    @Optional() private readonly ngZone?: NgZone
  ) {}

  ngOnInit(): void {
    if (this.openDiagnostics) {
      this.localDiagDetailsOpen = true;
    }
    this.refreshLocalModels(false);
    this.loadWebRunnerTlsStatus();
    if (this.api.localModelsChanged$) {
      this.localModelsChangedSub = this.api.localModelsChanged$.subscribe((origin: string) => {
        if (origin === this.localModelsEventOrigin) return;
        this.runInZone(() => this.refreshLocalModels(true));
      });
    }
    if (typeof window !== 'undefined') {
      window.addEventListener('focus', this.onWindowFocus);
    }
    if (typeof document !== 'undefined') {
      document.addEventListener('visibilitychange', this.onVisibilityChange);
    }
    const startLiveSync = () => {
      this.liveSyncHandle = setInterval(() => {
        if (this.destroyed || this.liveSyncInFlight || (typeof document !== 'undefined' && document.hidden)) return;
        this.runInZone(() => this.refreshLiveLocalModelState());
      }, 5000);
    };
    if (this.ngZone) {
      this.ngZone.runOutsideAngular(startLiveSync);
    } else {
      startLiveSync();
    }
  }

  ngOnChanges(changes: SimpleChanges): void {
    if (changes['openDiagnostics']?.currentValue) {
      this.localDiagDetailsOpen = true;
      setTimeout(() => {
        const el = this.localDiagDetailsRef?.nativeElement;
        if (el) {
          el.open = true;
          if (typeof el.scrollIntoView === 'function') {
            el.scrollIntoView({ behavior: 'smooth', block: 'center' });
          }
        }
      }, 0);
    }
  }

  ngOnDestroy(): void {
    this.destroyed = true;
    this.closeAllDownloadStreams();
    this.closeAllStartStreams();
    this.localModelsChangedSub?.unsubscribe();
    this.localModelsChangedSub = null;
    if (this.liveSyncHandle !== null) {
      clearInterval(this.liveSyncHandle);
      this.liveSyncHandle = null;
    }
    if (typeof window !== 'undefined') {
      window.removeEventListener('focus', this.onWindowFocus);
    }
    if (typeof document !== 'undefined') {
      document.removeEventListener('visibilitychange', this.onVisibilityChange);
    }
  }

  get runningServers(): LocalModelServerInfo[] {
    return this.localModelsStatus?.runningServers || [];
  }

  get activeLocalModelStarts(): LocalModelStartJob[] {
    return this.localModelStarts.filter(j => j.active && !this.dismissedStartIds.has(j.jobId));
  }

  get staleLoggingServers(): Array<{ modelId: string; activeDiagnosticsSignature?: string }> {
    const fromStatus = this.runningServers.filter(s => Boolean(s.diagnosticsDrift));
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

  refreshLocalModels(silent = false): void {
    if (!silent) {
      this.localModelsLoading = true;
    }
    this.api.getLocalModelsStatus(silent).subscribe({
      next: res => {
        this.localModelsStatus = res;
        this.syncLocalRuntimeInputs();
        this.syncStartsFromStatus(res);
        this.lastLiveStateSignature = this.computeLiveStateSignature(res?.runningServers, this.activeLocalModelStarts);
      },
      error: err => {
        if (!silent) this.error = this.errMsg(err, 'Could not load local model runtime status.');
      }
    });
    this.api.getLocalModelsList(silent)
      .pipe(finalize(() => { this.localModelsLoading = false; }))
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

  onUseInChat(modelId: string): void {
    this.useInChat.emit(modelId);
  }

  onUseInBrowserWebGpu(modelId: string): void {
    this.useInBrowserWebGpu.emit(modelId);
  }

  onAdaptModel(modelId: string, workflow: string): void {
    this.adaptModel.emit({ modelId, workflow });
  }

  servingModeLabel(mode?: string): string {
    if (!mode) return 'Manual';
    if (mode === 'local-serving-auto') return 'Auto (chat)';
    if (mode === 'staging') return 'Staging';
    return 'Manual';
  }

  streamSummaryLabel(item: {
    continuousBatching?: boolean;
    maxStreams?: number;
    activeStreams?: number;
    queuedStreams?: number;
    inFlightRequests?: number;
  }): string {
    const maxS = Math.max(1, item.maxStreams || 1);
    const active = Math.max(0, item.activeStreams ?? item.inFlightRequests ?? 0);
    const queued = Math.max(0, item.queuedStreams || 0);
    const base = item.continuousBatching || maxS > 1
      ? `Multi-stream ${active}/${maxS}`
      : (active > 0 ? 'Busy (1/1)' : 'Idle (1 stream)');
    return queued > 0 ? `${base} · +${queued} queued` : base;
  }

  isSpeculativeActive(srv: LocalModelServerInfo): boolean {
    const mode = (srv.activeDecodeMode || '').toUpperCase();
    return mode.startsWith('SPECULATIVE_')
      || (!!srv.activeSpeculativeDrafter && srv.activeSpeculativeDrafter.toUpperCase() !== 'NONE');
  }

  decodingBadgeLabel(srv: LocalModelServerInfo): string {
    const mode = (srv.activeDecodeMode || '').toUpperCase();
    const drafter = (srv.activeSpeculativeDrafter || '').toUpperCase();
    if (!mode && !drafter) return '';
    let label = 'Scalar';
    if (mode === 'SPECULATIVE_MTP' || drafter === 'MTP') {
      if ((srv.mtpHeadSource || '').toUpperCase() === 'EXTERNAL') {
        const fmt = (srv.mtpHeadFormat || '').trim();
        label = fmt ? `MTP (${fmt})` : 'MTP (External)';
      } else {
        label = 'MTP';
      }
    } else if (mode === 'SPECULATIVE_DRAFT' || drafter === 'DRAFT') label = 'DRAFT';
    else if (mode === 'SPECULATIVE_NGRAM' || drafter === 'NGRAM') label = 'N-gram';
    else if (mode === 'SCALAR_GREEDY') label = 'Scalar greedy';
    else if (mode === 'SCALAR_SAMPLE') label = 'Scalar sample';
    else if (mode) label = mode.toLowerCase().replace(/_/g, ' ');

    const isSpec = label.startsWith('MTP') || label === 'DRAFT' || label === 'N-gram';
    if (isSpec) {
      const parts = [label];
      if (srv.maxSpeculativeTokens && srv.maxSpeculativeTokens > 0) {
        parts.push(`K=${srv.maxSpeculativeTokens}`);
      }
      if (srv.speculativeProposedTokens && srv.speculativeProposedTokens > 0
        && typeof srv.speculativeAcceptanceRate === 'number') {
        parts.push(`${Math.round(srv.speculativeAcceptanceRate * 100)}% acc`);
      }
      return parts.join(' · ');
    }
    return label;
  }

  shortArtifactLabel(raw?: string | null): string {
    const trimmed = (raw || '').trim().replace(/[\\/]+$/, '');
    if (!trimmed || trimmed.toLowerCase() === 'none') return '';
    // Preserve HuggingFace owner/repo identifiers verbatim
    if (/^[A-Za-z0-9._-]+\/[A-Za-z0-9._-]+$/.test(trimmed)) {
      return trimmed;
    }
    const parts = trimmed.split(/[\\/]/).filter(Boolean);
    return parts.length > 0 ? parts[parts.length - 1] : trimmed;
  }

  externalMtpHeadBadge(srv: LocalModelServerInfo): string {
    if ((srv.mtpHeadSource || '').toUpperCase() !== 'EXTERNAL') return '';
    const shortName = this.shortArtifactLabel(srv.mtpHeadPath);
    const fmt = (srv.mtpHeadFormat || '').trim();
    if (shortName) return `Sidecar: ${shortName}`;
    return fmt ? `External ${fmt}` : 'External MTP';
  }

  modelOverridesFor(modelId?: string | null): LocalModelRuntimeOverrides | null {
    const key = (modelId || '').trim().toLowerCase();
    if (!key) return null;
    return this.localModelsStatus?.runtimeConfig?.models?.[key] || null;
  }

  get candidateSidecarModels(): LocalModelEntry[] {
    const scoped = this.localRuntimeConfigModel.trim().toLowerCase();
    return this.localModels.filter(m =>
      m.artifactKind !== 'PEFT_ADAPTER'
      && (!scoped || m.id.toLowerCase() !== scoped)
    );
  }

  get selectedMtpHeadModelId(): string {
    const cur = this.localRuntimeMtpHeadInput.trim().toLowerCase();
    if (!cur || cur === 'none') return '';
    const match = this.candidateSidecarModels.find(m => m.id.toLowerCase() === cur);
    return match ? match.id : '';
  }

  onSelectMtpHeadModel(modelId: string): void {
    this.localRuntimeMtpHeadInput = (modelId || '').trim();
  }

  clearMtpHeadInput(): void {
    this.localRuntimeMtpHeadInput = '';
  }

  get selectedDraftModelId(): string {
    const cur = this.localRuntimeDraftModelInput.trim().toLowerCase();
    if (!cur || cur === 'none') return '';
    const match = this.candidateSidecarModels.find(m => m.id.toLowerCase() === cur);
    return match ? match.id : '';
  }

  onSelectDraftModel(modelId: string): void {
    this.localRuntimeDraftModelInput = (modelId || '').trim();
  }

  clearDraftModelInput(): void {
    this.localRuntimeDraftModelInput = '';
  }

  applySpecTokenPreset(value: string): void {
    this.localRuntimeSpecTokensInput = value;
  }

  get scopedRunningServer(): LocalModelServerInfo | null {
    const key = this.localRuntimeConfigModel.trim().toLowerCase();
    if (!key) return null;
    const servers = this.localModelsStatus?.runningServers || [];
    return servers.find(s => (s.modelId || '').trim().toLowerCase() === key) || null;
  }

  get inheritedSpeculativeSummary(): string {
    const key = this.localRuntimeConfigModel.trim().toLowerCase();
    if (!key) return '';
    const cfg = this.localModelsStatus?.runtimeConfig;
    const modelOv = cfg?.models?.[key];
    const defaults = cfg?.defaults;
    if (!defaults) return '';
    const inherited: string[] = [];
    if (!modelOv?.speculativeDrafter && defaults.speculativeDrafter) {
      inherited.push(`drafter=${defaults.speculativeDrafter}`);
    }
    if (modelOv?.maxSpeculativeTokens == null && defaults.maxSpeculativeTokens != null) {
      inherited.push(`K=${defaults.maxSpeculativeTokens}`);
    }
    if (!modelOv?.mtpHeadPath && defaults.mtpHeadPath) {
      inherited.push(`MTP head=${this.shortArtifactLabel(defaults.mtpHeadPath)}`);
    }
    if (!modelOv?.draftModelPath && defaults.draftModelPath) {
      inherited.push(`draft=${this.shortArtifactLabel(defaults.draftModelPath)}`);
    }
    return inherited.join(' · ');
  }

  get speculativeConfigSummary(): string {
    const parts: string[] = [];
    if (this.localRuntimeConfigModel.trim()) {
      parts.push(this.localRuntimeConfigModel.trim());
    } else {
      parts.push('Global');
    }
    const drafter = this.localRuntimeSpecDrafterInput && this.localRuntimeSpecDrafterInput !== 'default'
      ? this.localRuntimeSpecDrafterInput : 'MTP auto';
    parts.push(drafter);
    const k = this.localRuntimeSpecTokensInput.trim();
    if (k && k.toLowerCase() !== 'auto') {
      parts.push(`K=${k}`);
    }
    const mtp = this.localRuntimeMtpHeadInput.trim();
    if (mtp && mtp.toLowerCase() !== 'none') {
      parts.push(`Sidecar: ${this.shortArtifactLabel(mtp)}`);
    }
    const draft = this.localRuntimeDraftModelInput.trim();
    if (draft && draft.toLowerCase() !== 'none') {
      parts.push(`Draft: ${this.shortArtifactLabel(draft)}`);
    }
    return parts.join(' · ');
  }

  onSpeculativeDetailsToggle(event: Event): void {
    this.speculativeDetailsOpen = Boolean((event.target as HTMLDetailsElement | null)?.open);
  }

  focusSpeculativeConfig(modelId: string): void {
    const clean = (modelId || '').trim();
    this.localRuntimeConfigModel = clean;
    this.syncLocalRuntimeInputs();
    this.speculativeDetailsOpen = true;
    setTimeout(() => {
      const el = this.speculativeDetailsRef?.nativeElement;
      if (el) {
        el.open = true;
        el.scrollIntoView({ behavior: 'smooth', block: 'center' });
      }
    }, 0);
  }

  clearAndSaveMtpHead(): void {
    this.localRuntimeMtpHeadInput = '';
    this.saveLocalRuntimeConfig(false, 'save');
  }

  decodingBadgeTooltip(srv: LocalModelServerInfo): string {
    const parts: string[] = [];
    if (srv.activeDecodeMode) parts.push(`Mode: ${srv.activeDecodeMode}`);
    if (srv.configuredSpeculativeDrafter) parts.push(`Configured drafter: ${srv.configuredSpeculativeDrafter}`);
    if (srv.configuredDecodeStrategy) parts.push(`Decode strategy: ${srv.configuredDecodeStrategy}`);
    if (srv.draftModelPath) parts.push(`Draft model: ${srv.draftModelPath}`);
    if (srv.mtpHeadSource === 'EXTERNAL') {
      const fmt = srv.mtpHeadFormat ? ` (${srv.mtpHeadFormat})` : '';
      parts.push(`External MTP head${fmt}: ${srv.mtpHeadPath || 'attached'}`);
    }
    if (srv.speculativeProposedTokens && srv.speculativeProposedTokens > 0) {
      const pct = Math.round((srv.speculativeAcceptanceRate || 0) * 100);
      const mean = (srv.meanTokensPerStep || 1).toFixed(2);
      parts.push(`Speculative: ${srv.speculativeAcceptedTokens || 0}/${srv.speculativeProposedTokens} (${pct}% acc, ${mean} tok/step)`);
    }
    if (srv.bundledMtpDetected && !srv.bundledMtpActive && srv.bundledMtpDisabledReason) {
      parts.push(`Bundled MTP disabled: ${srv.bundledMtpDisabledReason}`);
    }
    if (srv.speculativeSupported === false && srv.speculativeDisabledReason) {
      parts.push(`Speculation unsupported: ${srv.speculativeDisabledReason}`);
    }
    return parts.join(' · ');
  }

  idleUnloadLabel(srv: LocalModelServerInfo): string {
    if (srv.idleShutdownMs && srv.idleShutdownMs > 0) {
      const remainingMs = srv.idleRemainingMs != null ? srv.idleRemainingMs : srv.idleShutdownMs;
      const mins = Math.max(1, Math.ceil(remainingMs / 60_000));
      return `Auto-unload in ~${mins}m`;
    }
    return srv.mode === 'local-serving-auto' ? 'Auto-unload enabled' : 'Stays loaded until unloaded';
  }

  serverLogId(srv: LocalModelServerInfo): string | null {
    const match = this.localModels.find(m =>
      m.serving && m.id.toLowerCase() === (srv.modelId || '').toLowerCase()
    );
    if (match) {
      return this.localModelLogId(match);
    }
    const servingRef = this.localDiagRecentLogs.find(ref =>
      ref.logId?.startsWith('subprocess:model-serving')
    );
    return servingRef?.logId || null;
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

  rawLogUrl(logId: string, download = false): string {
    if (typeof this.api.buildRawLogUrl === 'function') {
      return this.api.buildRawLogUrl(logId, download, download ? undefined : 2000);
    }
    const params = new URLSearchParams({ logId });
    if (download) params.set('download', 'true');
    else params.set('tail', '2000');
    return `/api/agents/chat/processes/logs/raw?${params.toString()}`;
  }

  startLocalModel(modelId: string, viaStaging = false): void {
    const clean = (modelId || '').trim();
    if (!clean) return;
    this.localModelBusyId = clean;
    this.error = '';
    this.api.startLocalModelAsync(clean, undefined, viaStaging, false)
      .pipe(finalize(() => {
        if (this.localModelBusyId === clean) this.localModelBusyId = '';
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
            if (job.alreadyRunning) {
              this.notify(
                job.source === 'chat'
                  ? `Model ${job.modelId || clean} is already loading in chat — following live progress.`
                  : `Model ${job.modelId || clean} is already starting — following live progress.`
              );
            }
          }
        },
        error: err => {
          this.error = this.errMsg(err, `Could not start model '${clean}'.`);
          this.refreshLocalModels(true);
        }
      });
  }

  stopLocalModel(modelId: string): void {
    this.localModelBusyId = modelId;
    this.error = '';
    this.api.stopLocalModel(modelId)
      .pipe(finalize(() => { this.localModelBusyId = ''; }))
      .subscribe({
        next: res => {
          if (this.failIfNotOk(res, `Could not unload model '${modelId}'.`)) {
            this.refreshLocalModels(true);
            return;
          }
          this.notify(res.message || `Unloaded local model ${modelId}`);
          this.refreshLocalModels(true);
          this.modelsChanged.emit();
          this.api.notifyLocalModelsChanged?.(this.localModelsEventOrigin);
        },
        error: err => { this.error = this.errMsg(err, `Could not unload model '${modelId}'.`); }
      });
  }

  unloadAllModels(): void {
    this.unloadingAll = true;
    this.error = '';
    this.api.stopAllLocalModels()
      .pipe(finalize(() => { this.unloadingAll = false; }))
      .subscribe({
        next: res => {
          if (this.failIfNotOk(res, 'Could not unload running local models.')) {
            this.refreshLocalModels(true);
            return;
          }
          this.notify(res.message || 'Unloaded all running local models');
          this.refreshLocalModels(true);
          this.modelsChanged.emit();
          this.api.notifyLocalModelsChanged?.(this.localModelsEventOrigin);
        },
        error: err => { this.error = this.errMsg(err, 'Could not unload running local models.'); }
      });
  }

  restartLocalModels(modelId?: string): void {
    const busyKey = modelId?.trim() || '__all__';
    this.localModelBusyId = busyKey;
    this.error = '';
    this.api.startLocalModelAsync(modelId, undefined, false, true)
      .pipe(finalize(() => {
        if (this.localModelBusyId === busyKey) this.localModelBusyId = '';
      }))
      .subscribe({
        next: job => {
          if (!job || job.ok === false) {
            this.error = job?.error || job?.message || 'Could not restart local model server(s).';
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
          this.error = this.errMsg(err, 'Could not restart local model server(s).');
          this.refreshLocalModels(true);
        }
      });
  }

  removeLocalModel(modelId: string): void {
    this.localModelBusyId = modelId;
    this.error = '';
    this.api.removeLocalModel(modelId)
      .pipe(finalize(() => { this.localModelBusyId = ''; }))
      .subscribe({
        next: res => {
          if (this.failIfNotOk(res, `Could not remove model '${modelId}'.`)) {
            this.refreshLocalModels(true);
            return;
          }
          this.notify(res.message || `Removed cached model ${modelId}`);
          this.refreshLocalModels(true);
          this.modelsChanged.emit();
          this.api.notifyLocalModelsChanged?.(this.localModelsEventOrigin);
        },
        error: err => { this.error = this.errMsg(err, `Could not remove model '${modelId}'.`); }
      });
  }

  cancelLocalModelStart(jobId: string): void {
    if (!jobId) return;
    this.api.cancelLocalModelStart(jobId).subscribe({
      next: job => {
        this.applyStartEvent(job, false);
        this.notify(`Cancelled starting ${job.modelId}`);
      },
      error: err => { this.error = this.errMsg(err, 'Failed to cancel model start.'); }
    });
  }

  dismissLocalModelStart(jobId: string): void {
    if (!jobId) return;
    this.dismissedStartIds.add(jobId);
    this.closeStartStream(jobId);
    this.localModelStarts = this.localModelStarts.filter(j => j.jobId !== jobId);
  }

  startJobForModel(modelId: string): LocalModelStartJob | undefined {
    const clean = this.normalizeModelKey(modelId);
    if (!clean) return undefined;
    return this.localModelStarts.find(
      j => !this.dismissedStartIds.has(j.jobId)
        && this.normalizeModelKey(j.modelId) === clean
        && (j.active || j.status === 'failed' || j.status === 'cancelled')
    );
  }

  activeStartForModel(modelId: string): LocalModelStartJob | undefined {
    const clean = this.normalizeModelKey(modelId);
    if (!clean) return undefined;
    return this.localModelStarts.find(j => j.active && this.normalizeModelKey(j.modelId) === clean);
  }

  isModelStarting(modelId: string): boolean {
    return !!this.activeStartForModel(modelId) || this.localModelBusyId === modelId;
  }

  get orphanLocalModelStarts(): LocalModelStartJob[] {
    const known = new Set((this.localModels || []).map(m => this.normalizeModelKey(m.id)));
    return this.localModelStarts.filter(j => {
      if (this.dismissedStartIds.has(j.jobId)) return false;
      if (!j.active && j.status !== 'failed' && j.status !== 'cancelled') return false;
      const key = this.normalizeModelKey(j.modelId);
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
      case 'evicting': return 'Unloading previous';
      case 'starting_server': return 'Starting server';
      case 'loading_model': return 'Loading weights';
      case 'compiling': return 'Compiling DSP';
      case 'ready': return 'Ready';
      default: return 'Starting';
    }
  }

  startProgressMode(job: LocalModelStartJob): 'determinate' | 'indeterminate' {
    if (job.status === 'completed') return 'determinate';
    if (typeof job.percent === 'number' && Number.isFinite(job.percent) && job.percent >= 0) return 'determinate';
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
    const seenPhases = new Set<string>((job.steps || []).map(s => (s.phase || '').toLowerCase()).filter(Boolean));
    const currentPhase = (job.phase || job.status || 'resolving').toLowerCase();
    seenPhases.add(currentPhase);
    const ordered: Array<{ key: string; label: string }> = [{ key: 'resolving', label: 'Resolve' }];
    if (seenPhases.has('downloading')) ordered.push({ key: 'downloading', label: 'Download' });
    if (seenPhases.has('converting') || stagedModel === false) ordered.push({ key: 'converting', label: 'Convert SDZ' });
    if (seenPhases.has('evicting') || job.action === 'restart') ordered.push({ key: 'evicting', label: 'Unload old' });
    ordered.push({ key: 'starting_server', label: 'Start server' });
    ordered.push({ key: 'loading_model', label: 'Load weights' });
    if (seenPhases.has('compiling')) ordered.push({ key: 'compiling', label: 'Compile DSP' });
    ordered.push({ key: 'ready', label: 'Ready' });
    const donePhases = new Set<string>((job.steps || []).filter(s => s.completed).map(s => (s.phase || '').toLowerCase()));
    const currentIdx = ordered.findIndex(item => item.key === currentPhase);
    return ordered.map((item, idx) => {
      if (job.status === 'completed') return { ...item, state: 'done' as const };
      if (job.status === 'failed' || job.status === 'cancelled') {
        if (idx === currentIdx) return { ...item, state: 'error' as const };
        if (donePhases.has(item.key) || (currentIdx >= 0 && idx < currentIdx)) return { ...item, state: 'done' as const };
        return { ...item, state: 'pending' as const };
      }
      if (idx === currentIdx) return { ...item, state: 'active' as const };
      if (donePhases.has(item.key) || (currentIdx >= 0 && idx < currentIdx)) return { ...item, state: 'done' as const };
      return { ...item, state: 'pending' as const };
    });
  }

  formatStartElapsed(job: LocalModelStartJob): string {
    let elapsedMs = typeof job.elapsedMs === 'number' && Number.isFinite(job.elapsedMs) ? job.elapsedMs : 0;
    if (job.active) {
      const anchor = this.startJobAnchorMs.get(job.jobId);
      if (anchor !== undefined) elapsedMs = Math.max(elapsedMs, this.startElapsedNowMs - anchor);
    }
    const secs = Math.floor(Math.max(0, elapsedMs) / 1000);
    if (secs < 1) return '';
    if (secs < 60) return `${secs}s`;
    return `${Math.floor(secs / 60)}m ${secs % 60}s`;
  }

  searchHuggingFace(): void {
    this.hfSearchLoading = true;
    this.error = '';
    this.api.searchHuggingFaceModels(this.hfQuery, this.hfGgufOnly, 20)
      .pipe(finalize(() => { this.hfSearchLoading = false; }))
      .subscribe({
        next: res => {
          this.hfResults = res.models || [];
          this.hfSearched = true;
        },
        error: err => { this.error = this.errMsg(err, 'HuggingFace model search failed.'); }
      });
  }

  inspectHuggingFaceRepo(repoId: string): void {
    const clean = (repoId || '').trim();
    if (!clean) return;
    this.hfInspectLoading = true;
    this.hfInspectTarget = clean;
    this.error = '';
    this.api.inspectHuggingFaceRepo(clean)
      .pipe(finalize(() => { this.hfInspectLoading = false; }))
      .subscribe({
        next: res => { this.hfInspectedRepo = res; },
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
    if (q && q.toLowerCase() !== 'unknown' && q.toLowerCase() !== 'unquantized') return q;
    if ((c.format || '').toLowerCase() === 'safetensors') return 'Full weights (SafeTensors)';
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
      .pipe(finalize(() => { if (this.localModelBusyId === clean) this.localModelBusyId = ''; }))
      .subscribe({
        next: job => {
          if (job?.jobId) this.dismissedDownloadIds.delete(job.jobId);
          if (!cleanQuant && this.hfCustomRepo.trim() === clean) this.hfCustomRepo = '';
          this.applyDownloadEvent(job, false);
          if (job?.active && job?.jobId) this.attachDownloadStream(job.jobId);
        },
        error: err => { this.error = this.errMsg(err, `Failed to start download for '${clean}'.`); }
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
      error: err => { this.error = this.errMsg(err, 'Failed to cancel download.'); }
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
    return typeof dl.totalBytes === 'number' && Number.isFinite(dl.totalBytes) && dl.totalBytes > 0
      && (dl.bytesDownloaded || 0) <= dl.totalBytes;
  }

  hasValidFileTotalBytes(dl: LocalModelDownloadJob): boolean {
    return typeof dl.fileTotalBytes === 'number' && Number.isFinite(dl.fileTotalBytes) && dl.fileTotalBytes > 0
      && (dl.fileBytesDownloaded || 0) <= dl.fileTotalBytes;
  }

  fileProgressValue(dl: LocalModelDownloadJob): number {
    if (!this.hasValidFileTotalBytes(dl)) return 0;
    return Math.max(0, Math.min(100, ((dl.fileBytesDownloaded || 0) * 100) / (dl.fileTotalBytes as number)));
  }

  downloadProgressMode(dl: LocalModelDownloadJob): 'determinate' | 'indeterminate' {
    if (dl.status === 'completed') return 'determinate';
    return this.downloadProgressValueOrNull(dl) !== null ? 'determinate' : 'indeterminate';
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
      return Math.max(0, Math.min(maxPct, Math.round((((dl.bytesDownloaded || 0) * 100) / (dl.totalBytes as number)) * 10) / 10));
    }
    if (dl.totalFiles && dl.totalFiles > 1 && dl.fileIndex && dl.fileIndex > 0) {
      const shardFrac = this.hasValidFileTotalBytes(dl)
        ? Math.max(0, Math.min(1, (dl.fileBytesDownloaded || 0) / (dl.fileTotalBytes as number)))
        : 0;
      return Math.max(0, Math.min(maxPct, Math.round((((Math.max(0, dl.fileIndex - 1) + shardFrac) * 100) / dl.totalFiles) * 10) / 10));
    }
    if ((!dl.totalFiles || dl.totalFiles <= 1) && this.hasValidFileTotalBytes(dl)) {
      return Math.max(0, Math.min(maxPct, Math.round((((dl.fileBytesDownloaded || 0) * 100) / (dl.fileTotalBytes as number)) * 10) / 10));
    }
    if (typeof dl.percent === 'number' && Number.isFinite(dl.percent)) {
      if (isMultiShardMidway && dl.percent >= 100) return null;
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
    if (!dl.active || typeof dl.bytesPerSecond !== 'number' || dl.bytesPerSecond <= 0) return '';
    let remaining = 0;
    if (this.hasValidTotalBytes(dl)) remaining = (dl.totalBytes as number) - (dl.bytesDownloaded || 0);
    else if ((!dl.totalFiles || dl.totalFiles <= 1) && this.hasValidFileTotalBytes(dl)) {
      remaining = (dl.fileTotalBytes as number) - (dl.fileBytesDownloaded || 0);
    } else return '';
    if (remaining <= 0) return '';
    const secs = Math.ceil(remaining / dl.bytesPerSecond);
    if (secs < 60) return `~${secs}s left`;
    const mins = Math.floor(secs / 60);
    if (mins < 60) return `~${mins}m ${secs % 60}s left`;
    return `~${Math.floor(mins / 60)}h ${mins % 60}m left`;
  }

  syncLocalRuntimeInputs(): void {
    const cfg = this.localModelsStatus?.runtimeConfig;
    const key = this.localRuntimeConfigModel.trim().toLowerCase();
    const overrides = (key && cfg?.models?.[key]) ? cfg.models[key] : cfg?.defaults;
    this.localRuntimePrefillInput = overrides?.maxPrefillLength == null ? 'auto' : String(overrides.maxPrefillLength);
    this.localRuntimeKvInput = overrides?.maxKvCacheLength == null ? 'auto' : String(overrides.maxKvCacheLength);
    this.localRuntimeChunkInput = overrides?.prefillChunkSize == null ? 'auto' : String(overrides.prefillChunkSize);
    this.localRuntimeStreamsInput = overrides?.maxStreams == null ? 'auto' : String(overrides.maxStreams);
    this.localRuntimeIdleUnloadInput = overrides?.idleUnloadMinutes == null ? 'auto' : String(overrides.idleUnloadMinutes);
    this.localRuntimeMaxResidentInput = overrides?.maxResidentServers == null ? 'auto' : String(overrides.maxResidentServers);
    this.localRuntimeMaxNewTokensInput = overrides?.maxNewTokens == null ? 'auto' : String(overrides.maxNewTokens);
    this.localRuntimePagedBlockInput = overrides?.pagedKvBlockSize == null ? 'auto' : String(overrides.pagedKvBlockSize);
    this.localRuntimeDecodeDepthInput = overrides?.decodePipelineDepth == null ? 'auto' : String(overrides.decodePipelineDepth);
    this.localRuntimeFailClosedInput = overrides?.failClosedMemoryAdmission == null ? 'auto' : (overrides.failClosedMemoryAdmission ? 'on' : 'off');
    this.localRuntimePagedKvInput = overrides?.pagedKvAttention == null ? 'auto' : (overrides.pagedKvAttention ? 'on' : 'off');
    this.localRuntimeMaxQueueInput = overrides?.maxQueueDepth == null ? 'auto' : String(overrides.maxQueueDepth);
    this.localRuntimeNgramSpecInput = overrides?.enableNgramSpeculation == null ? 'auto' : (overrides.enableNgramSpeculation ? 'on' : 'off');
    this.localRuntimeSpecDrafterInput = overrides?.speculativeDrafter || 'default';
    this.localRuntimeSpecTokensInput = overrides?.maxSpeculativeTokens == null ? 'auto' : String(overrides.maxSpeculativeTokens);
    this.localRuntimeDraftModelInput = overrides?.draftModelPath || '';
    this.localRuntimeMtpHeadInput = overrides?.mtpHeadPath || '';
    this.localRuntimeDecodeStrategyInput = overrides?.decodeStrategy || 'default';
    if (overrides?.mtpHeadPath || overrides?.draftModelPath || overrides?.speculativeDrafter) {
      this.speculativeDetailsOpen = true;
    }
    this.localRuntimeKvPreemptInput = overrides?.enableKvPreemption == null ? 'auto' : (overrides.enableKvPreemption ? 'on' : 'off');
    this.localRuntimeKvHostSwapInput = overrides?.enableKvHostSwap == null ? 'auto' : (overrides.enableKvHostSwap ? 'on' : 'off');
    this.localRuntimePersistPrefixInput = overrides?.enablePersistentPrefixCache == null ? 'auto' : (overrides.enablePersistentPrefixCache ? 'on' : 'off');
    this.localRuntimeColdKvQuantInput = overrides?.kvCacheQuantFormat || 'auto';
    this.localRuntimeActiveKvQuantInput = overrides?.activeKvQuantFormat || 'auto';
    this.localRuntimeAsyncDetokInput = overrides?.enableAsyncDetokenization == null ? 'auto' : (overrides.enableAsyncDetokenization ? 'on' : 'off');
    this.localRuntimeLoraHooksInput = overrides?.enableRuntimeLoraHooks == null ? 'auto' : (overrides.enableRuntimeLoraHooks ? 'on' : 'off');
  }

  saveLocalRuntimeConfig(reset = false, applyAction: 'save' | 'restart' | 'start' = 'save'): void {
    this.localRuntimeSaving = true;
    this.error = '';
    const modelId = this.localRuntimeConfigModel.trim() || undefined;
    const rawDraft = this.localRuntimeDraftModelInput.trim();
    const rawMtpHead = this.localRuntimeMtpHeadInput.trim();
    this.api.updateLocalModelsConfig(reset
      ? { modelId, reset: true }
      : {
          modelId,
          maxPrefillLength: this.localRuntimePrefillInput.trim() || 'auto',
          maxKvCacheLength: this.localRuntimeKvInput.trim() || 'auto',
          prefillChunkSize: this.localRuntimeChunkInput.trim() || 'auto',
          maxStreams: this.localRuntimeStreamsInput.trim() || 'auto',
          idleUnloadMinutes: this.localRuntimeIdleUnloadInput.trim() || 'auto',
          maxResidentServers: !modelId ? (this.localRuntimeMaxResidentInput.trim() || 'auto') : undefined,
          maxNewTokens: this.localRuntimeMaxNewTokensInput.trim() || 'auto',
          pagedKvBlockSize: this.localRuntimePagedBlockInput.trim() || 'auto',
          decodePipelineDepth: this.localRuntimeDecodeDepthInput.trim() || 'auto',
          failClosedMemoryAdmission: this.localRuntimeFailClosedInput || 'auto',
          pagedKvAttention: this.localRuntimePagedKvInput || 'auto',
          maxQueueDepth: this.localRuntimeMaxQueueInput.trim() || 'auto',
          enableNgramSpeculation: this.localRuntimeNgramSpecInput || 'auto',
          speculativeDrafter: this.localRuntimeSpecDrafterInput || 'default',
          maxSpeculativeTokens: this.localRuntimeSpecTokensInput.trim() || 'auto',
          draftModelPath: rawDraft || 'none',
          mtpHeadPath: rawMtpHead || 'none',
          decodeStrategy: this.localRuntimeDecodeStrategyInput || 'default',
          enableKvPreemption: this.localRuntimeKvPreemptInput || 'auto',
          enableKvHostSwap: this.localRuntimeKvHostSwapInput || 'auto',
          enablePersistentPrefixCache: this.localRuntimePersistPrefixInput || 'auto',
          kvCacheQuantFormat: this.localRuntimeColdKvQuantInput || 'auto',
          activeKvQuantFormat: this.localRuntimeActiveKvQuantInput || 'auto',
          enableAsyncDetokenization: this.localRuntimeAsyncDetokInput || 'auto',
          enableRuntimeLoraHooks: this.localRuntimeLoraHooksInput || 'auto',
          reset: false
        })
      .pipe(finalize(() => { this.localRuntimeSaving = false; }))
      .subscribe({
        next: res => {
          if (this.failIfNotOk(res, 'Could not update local runtime settings.')) {
            this.refreshLocalModels(true);
            return;
          }
          this.notify(res.message || 'Updated local runtime settings');
          this.refreshLocalModels(true);
          if (!reset && modelId && (applyAction === 'restart' || applyAction === 'start')) {
            this.startLocalModel(modelId, false);
          }
        },
        error: err => { this.error = this.errMsg(err, 'Could not update local runtime settings.'); }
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
        if (!silent) this.error = this.errMsg(err, 'Could not query runtime LoRA adapters.');
      }
    });
  }

  loadLocalAdapter(): void {
    const adapterId = this.localAdapterIdInput.trim();
    const path = this.localAdapterPathInput.trim();
    if (!adapterId || !path) return;
    this.localAdaptersBusy = true;
    this.error = '';
    const modelId = this.localRuntimeConfigModel.trim() || undefined;
    this.api.loadLocalModelAdapter({ modelId, adapterId, path })
      .pipe(finalize(() => { this.localAdaptersBusy = false; }))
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
        error: err => { this.error = this.errMsg(err, `Could not load LoRA adapter '${adapterId}'.`); }
      });
  }

  unloadLocalAdapter(adapterId: string): void {
    if (!adapterId) return;
    this.localAdaptersBusy = true;
    this.error = '';
    const modelId = this.localRuntimeConfigModel.trim() || undefined;
    this.api.unloadLocalModelAdapter(adapterId, modelId)
      .pipe(finalize(() => { this.localAdaptersBusy = false; }))
      .subscribe({
        next: res => {
          if (this.failIfNotOk(res, `Could not unload LoRA adapter '${adapterId}'.`)) {
            this.refreshLocalAdapters(true);
            return;
          }
          this.notify(res.message || `Unloaded LoRA adapter '${adapterId}'`);
          this.refreshLocalAdapters(true);
        },
        error: err => { this.error = this.errMsg(err, `Could not unload LoRA adapter '${adapterId}'.`); }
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

  onLocalDiagDetailsToggle(event: Event): void {
    this.localDiagDetailsOpen = Boolean((event.target as HTMLDetailsElement | null)?.open);
  }

  get localDiagnosticsSummary(): string {
    const parts: string[] = [];
    if (this.localDiagDspInput.trim()) parts.push(`DSP=${this.localDiagDspInput.trim()} (${this.localDiagDspLevel || 'full'})`);
    if (this.localDiagServingLogLevel && this.localDiagServingLogLevel !== 'WARN') parts.push(`Serving=${this.localDiagServingLogLevel}`);
    if (this.localDiagTritonVerbose) parts.push('Triton verbose');
    if (this.localDiagOpTiming) parts.push('Op timing');
    if (this.localDiagVerbose) parts.push('ND4J verbose');
    if (this.localDiagDebug) parts.push('ND4J debug');
    if (this.localDiagJavacppDebug) parts.push('JavaCPP debug');
    return parts.length > 0 ? parts.join(' · ') : 'Off (default)';
  }

  applyDspDiagnosticPreset(value: string): void {
    this.localDiagDspInput = value;
    if (value && !this.localDiagDspLevel) this.localDiagDspLevel = 'full';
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
      .pipe(finalize(() => { this.localDiagSaving = false; }))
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
        error: err => { this.error = this.errMsg(err, 'Could not update ND4J/DSP diagnostics.'); }
      });
  }

  formatTokenCount(tokens?: number | null): string {
    if (!tokens || tokens <= 0) return 'auto';
    if (tokens >= 1024 && tokens % 1024 === 0) return `${tokens / 1024}k`;
    return tokens.toLocaleString();
  }

  formatBytes(bytes?: number): string {
    if (!bytes || bytes <= 0) return '—';
    const units = ['B', 'KB', 'MB', 'GB', 'TB'];
    let v = bytes;
    let u = 0;
    while (v >= 1024 && u < units.length - 1) {
      v /= 1024;
      u++;
    }
    return `${v.toFixed(v >= 10 ? 0 : 1)} ${units[u]}`;
  }

  protected createEventSource(url: string): EventSource {
    return new EventSource(url);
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
    this.localDiagRecentLogs = Array.isArray(res?.recentLogs) ? res.recentLogs : [];
  }

  private refreshLocalModelStarts(silent = true): void {
    if (typeof this.api.listLocalModelStarts !== 'function') return;
    this.api.listLocalModelStarts(silent).subscribe({
      next: res => {
        const incoming = Array.isArray(res?.starts) ? res.starts : [];
        const incomingIds = new Set(incoming.map(j => j.jobId));
        for (const job of incoming) {
          this.applyStartEvent(job, true);
          if (job.active) this.attachStartStream(job.jobId);
        }
        // Drop shared starts that finished on the backend since the last poll and refresh serving list.
        let sharedEnded = false;
        this.localModelStarts = this.localModelStarts.filter(existing => {
          if (existing.active && existing.jobId.startsWith('shared-') && !incomingIds.has(existing.jobId)) {
            this.closeStartStream(existing.jobId);
            this.startJobAnchorMs.delete(existing.jobId);
            sharedEnded = true;
            return false;
          }
          return true;
        });
        if (sharedEnded) {
          this.refreshLocalModels(true);
        }
        if (!this.localModelStarts.some(j => j.active)) {
          this.stopStartFallbackPolling();
          this.stopStartElapsedTicker();
        }
      },
      error: () => { /* optional */ }
    });
  }

  private refreshLiveLocalModelState(): void {
    if (this.destroyed || this.liveSyncInFlight) return;
    this.liveSyncInFlight = true;
    this.api.getLocalModelsStatus(true).pipe(finalize(() => {
      this.liveSyncInFlight = false;
    })).subscribe({
      next: res => {
        if (this.destroyed) return;
        this.localModelsStatus = res;
        this.syncStartsFromStatus(res);
        const nextSig = this.computeLiveStateSignature(res?.runningServers, this.activeLocalModelStarts);
        if (nextSig !== this.lastLiveStateSignature) {
          this.lastLiveStateSignature = nextSig;
          this.api.getLocalModelsList(true).subscribe({
            next: listRes => { if (!this.destroyed) this.localModels = listRes.models || []; },
            error: () => { /* best effort */ }
          });
        }
      },
      error: () => { /* best effort */ }
    });
    this.refreshLocalModelStarts(true);
  }

  private syncStartsFromStatus(res: LocalModelsStatusResponse | null | undefined): void {
    const statusStarts = Array.isArray(res?.activeStarts) ? res.activeStarts : [];
    for (const job of statusStarts) {
      this.applyStartEvent(job, true);
      if (job.active) this.attachStartStream(job.jobId);
    }
  }

  private computeLiveStateSignature(
    servers: LocalModelServerInfo[] | undefined,
    starts: LocalModelStartJob[] | undefined
  ): string {
    const sPart = (servers || []).map(s => `${s.modelId}@${s.pid}:${s.port}:${s.mode}`).sort().join('|');
    const aPart = (starts || []).map(j => `${j.jobId}:${j.modelId}:${j.phase}:${j.active}`).sort().join('|');
    return `${sPart}##${aPart}`;
  }

  private normalizeModelKey(value?: string | null): string {
    return (value || '').trim().toLowerCase().replace(/[^a-z0-9]/g, '');
  }

  private refreshLocalModelDownloads(silent = true): void {
    if (typeof this.api.listLocalModelDownloads !== 'function') return;
    this.api.listLocalModelDownloads(silent).subscribe({
      next: res => {
        const incoming = Array.isArray(res?.downloads) ? res.downloads : [];
        for (const job of incoming) {
          this.applyDownloadEvent(job, true);
          if (job.active) this.attachDownloadStream(job.jobId);
        }
        if (!this.hfDownloads.some(d => d.active)) {
          this.stopDownloadFallbackPolling();
        }
      },
      error: () => { /* optional */ }
    });
  }

  private applyDownloadEvent(job: LocalModelDownloadJob, fromListRefresh = false): void {
    if (!job || !job.jobId) return;
    const prev = this.hfDownloads.find(d => d.jobId === job.jobId);
    const wasActive = prev ? prev.active : !fromListRefresh;
    const idx = this.hfDownloads.findIndex(d => d.jobId === job.jobId);
    this.hfDownloads = idx >= 0
      ? [...this.hfDownloads.slice(0, idx), job, ...this.hfDownloads.slice(idx + 1)]
      : [job, ...this.hfDownloads];
    if (!job.active) {
      this.closeDownloadStream(job.jobId);
      if (!this.hfDownloads.some(d => d.active)) this.stopDownloadFallbackPolling();
      if (job.status === 'completed' && !this.notifiedDownloadIds.has(job.jobId)) {
        this.notifiedDownloadIds.add(job.jobId);
        this.hfResults = this.hfResults.map(m =>
          m.id.toLowerCase() === (job.repository || '').toLowerCase() ? { ...m, cachedLocally: true } : m
        );
        if (wasActive) {
          this.notify(job.message || `Downloaded ${job.repository}`);
          this.refreshLocalModels(true);
          this.modelsChanged.emit();
        }
      } else if (job.status === 'failed' && !this.notifiedDownloadIds.has(job.jobId)) {
        this.notifiedDownloadIds.add(job.jobId);
        if (wasActive) this.error = job.error || job.message || `Failed to download '${job.repository}'.`;
      }
    }
  }

  private applyStartEvent(job: LocalModelStartJob, fromListRefresh = false): void {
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
    const idx = this.localModelStarts.findIndex(j => j.jobId === job.jobId);
    this.localModelStarts = idx >= 0
      ? [...this.localModelStarts.slice(0, idx), job, ...this.localModelStarts.slice(idx + 1)]
      : [job, ...this.localModelStarts];
    if (!job.active) {
      this.closeStartStream(job.jobId);
      const completedModelKey = this.normalizeModelKey(job.modelId);
      if (completedModelKey && job.status === 'completed') {
        this.localModelStarts = this.localModelStarts.filter(existing => {
          if (existing.jobId !== job.jobId && existing.active && existing.jobId.startsWith('shared-')
              && this.normalizeModelKey(existing.modelId) === completedModelKey) {
            this.closeStartStream(existing.jobId);
            this.startJobAnchorMs.delete(existing.jobId);
            return false;
          }
          return true;
        });
      }
      if (!this.localModelStarts.some(j => j.active)) {
        this.stopStartFallbackPolling();
        this.stopStartElapsedTicker();
      }
      if (job.status === 'completed' && !this.notifiedStartIds.has(job.jobId)) {
        this.notifiedStartIds.add(job.jobId);
        if (wasActive) {
          this.notify(job.message || `Started ${job.modelId}`);
          this.refreshLocalModels(true);
          this.modelsChanged.emit();
          this.api.notifyLocalModelsChanged?.(this.localModelsEventOrigin);
        }
      } else if (job.status === 'failed' && !this.notifiedStartIds.has(job.jobId)) {
        this.notifiedStartIds.add(job.jobId);
        if (wasActive) this.error = job.error || job.message || `Failed to start '${job.modelId}'.`;
      }
    }
  }

  private attachDownloadStream(jobId: string): void {
    if (!jobId || this.downloadEventSources.has(jobId)) return;
    if (typeof EventSource === 'undefined') {
      this.ensureDownloadFallbackPolling();
      return;
    }
    try {
      const es = this.createEventSource(this.api.localModelDownloadStreamUrl(jobId));
      this.downloadEventSources.set(jobId, es);
      const onEvt = (raw: Event) => {
        const msg = raw as MessageEvent;
        if (!msg?.data) return;
        try {
          const parsed = JSON.parse(msg.data) as LocalModelDownloadJob;
          this.runInZone(() => this.applyDownloadEvent(parsed, false));
        } catch { /* ignore */ }
      };
      es.addEventListener('progress', onEvt);
      es.addEventListener('complete', onEvt);
      es.addEventListener('cancelled', onEvt);
      es.addEventListener('error', (evt: Event) => {
        const msg = evt as MessageEvent;
        if (msg?.data) onEvt(evt);
        else this.runInZone(() => {
          this.closeDownloadStream(jobId);
          if (this.hfDownloads.some(d => d.active)) this.ensureDownloadFallbackPolling();
        });
      });
    } catch {
      this.ensureDownloadFallbackPolling();
    }
  }

  private attachStartStream(jobId: string): void {
    if (!jobId || this.startEventSources.has(jobId)) return;
    if (typeof EventSource === 'undefined') {
      this.ensureStartFallbackPolling();
      return;
    }
    try {
      const es = this.createEventSource(this.api.localModelStartStreamUrl(jobId));
      this.startEventSources.set(jobId, es);
      const onEvt = (raw: Event) => {
        const msg = raw as MessageEvent;
        if (!msg?.data) return;
        try {
          const parsed = JSON.parse(msg.data) as LocalModelStartJob;
          this.runInZone(() => this.applyStartEvent(parsed, false));
        } catch { /* ignore */ }
      };
      es.addEventListener('progress', onEvt);
      es.addEventListener('complete', onEvt);
      es.addEventListener('cancelled', onEvt);
      es.addEventListener('error', (evt: Event) => {
        const msg = evt as MessageEvent;
        if (msg?.data) onEvt(evt);
        else this.runInZone(() => {
          this.closeStartStream(jobId);
          if (this.localModelStarts.some(j => j.active)) this.ensureStartFallbackPolling();
        });
      });
    } catch {
      this.ensureStartFallbackPolling();
    }
  }

  private closeDownloadStream(jobId: string): void {
    const es = this.downloadEventSources.get(jobId);
    if (es) { try { es.close(); } catch { /* ignore */ } this.downloadEventSources.delete(jobId); }
  }

  private closeAllDownloadStreams(): void {
    for (const es of this.downloadEventSources.values()) { try { es.close(); } catch { /* ignore */ } }
    this.downloadEventSources.clear();
    this.stopDownloadFallbackPolling();
  }

  private closeStartStream(jobId: string): void {
    const es = this.startEventSources.get(jobId);
    if (es) { try { es.close(); } catch { /* ignore */ } this.startEventSources.delete(jobId); }
  }

  private closeAllStartStreams(): void {
    for (const es of this.startEventSources.values()) { try { es.close(); } catch { /* ignore */ } }
    this.startEventSources.clear();
    this.stopStartFallbackPolling();
    this.stopStartElapsedTicker();
  }

  private ensureDownloadFallbackPolling(): void {
    if (this.downloadPollHandle !== null) return;
    this.downloadPollHandle = setInterval(() => {
      if (!this.hfDownloads.some(d => d.active)) { this.stopDownloadFallbackPolling(); return; }
      this.refreshLocalModelDownloads(true);
    }, 1500);
  }

  private stopDownloadFallbackPolling(): void {
    if (this.downloadPollHandle !== null) { clearInterval(this.downloadPollHandle); this.downloadPollHandle = null; }
  }

  private ensureStartFallbackPolling(): void {
    if (this.startPollHandle !== null) return;
    this.startPollHandle = setInterval(() => {
      if (!this.localModelStarts.some(j => j.active)) { this.stopStartFallbackPolling(); return; }
      this.refreshLocalModelStarts(true);
    }, 1500);
  }

  private stopStartFallbackPolling(): void {
    if (this.startPollHandle !== null) { clearInterval(this.startPollHandle); this.startPollHandle = null; }
  }

  private ensureStartElapsedTicker(): void {
    if (this.startElapsedTickHandle !== null) return;
    this.startElapsedNowMs = Date.now();
    this.startElapsedTickHandle = setInterval(() => {
      if (!this.localModelStarts.some(j => j.active)) { this.stopStartElapsedTicker(); return; }
      this.runInZone(() => { this.startElapsedNowMs = Date.now(); });
    }, 1000);
  }

  private stopStartElapsedTicker(): void {
    if (this.startElapsedTickHandle !== null) { clearInterval(this.startElapsedTickHandle); this.startElapsedTickHandle = null; }
  }

  private runInZone(fn: () => void): void {
    if (this.ngZone) this.ngZone.run(fn);
    else fn();
  }

  private failIfNotOk(res: any, fallback: string): boolean {
    if (res && res.ok === false) {
      this.error = res.error || res.message || fallback;
      return true;
    }
    return false;
  }

  private errMsg(err: any, fallback: string): string {
    return err?.error?.error || err?.error?.message || err?.message || fallback;
  }

  webRunnerAppUrl(): string {
    return '/api/agents/chat/sources/local-models/web-runner/app/';
  }

  webRunnerTlsStatus: {
    tlsConfigured?: boolean;
    mode?: string;
    browserTrustedByDefault?: boolean;
    caCertAvailable?: boolean;
    caTrustedOnHost?: boolean;
    caDownloadUrl?: string;
    caFingerprintSha256?: string;
    leafValidityDays?: number;
    tailscaleHint?: string;
    installers?: {
      pemUrl?: string;
      windowsAndroidCerUrl?: string;
      appleMobileConfigUrl?: string;
      linuxScriptUrl?: string;
    };
  } | null = null;
  tlsTrustPanelOpen = false;

  detectedClientPlatform(): 'ios' | 'macos' | 'windows' | 'android' | 'linux' {
    const ua = typeof navigator !== 'undefined' ? (navigator.userAgent || '').toLowerCase() : '';
    if (ua.includes('iphone') || ua.includes('ipad') || ua.includes('ipod')) return 'ios';
    if (ua.includes('android')) return 'android';
    if (ua.includes('mac os') || ua.includes('macintosh')) return 'macos';
    if (ua.includes('windows')) return 'windows';
    return 'linux';
  }

  clientPlatformLabel(): string {
    switch (this.detectedClientPlatform()) {
      case 'ios': return 'iPhone / iPad';
      case 'macos': return 'macOS';
      case 'windows': return 'Windows';
      case 'android': return 'Android';
      default: return 'Linux';
    }
  }

  primaryTrustDownloadUrl(): string {
    const base = '/api/agents/chat/sources/local-models/web-runner/tls';
    const inst = this.webRunnerTlsStatus?.installers;
    switch (this.detectedClientPlatform()) {
      case 'ios':
      case 'macos':
        return inst?.appleMobileConfigUrl || `${base}/kompile-ca.mobileconfig`;
      case 'windows':
      case 'android':
        return inst?.windowsAndroidCerUrl || `${base}/kompile-root-ca.cer`;
      default:
        return inst?.linuxScriptUrl || `${base}/install-ca.sh`;
    }
  }

  primaryTrustDownloadFilename(): string {
    switch (this.detectedClientPlatform()) {
      case 'ios':
      case 'macos': return 'kompile-ca.mobileconfig';
      case 'windows':
      case 'android': return 'kompile-root-ca.cer';
      default: return 'install-kompile-ca.sh';
    }
  }

  primaryTrustButtonLabel(): string {
    switch (this.detectedClientPlatform()) {
      case 'ios':
      case 'macos': return 'Install Apple Trust Profile';
      case 'windows': return 'Download Windows Certificate';
      case 'android': return 'Download Android Certificate';
      default: return 'Download 1-Click Linux Installer';
    }
  }

  clientTrustInstruction(): string {
    switch (this.detectedClientPlatform()) {
      case 'ios':
        return 'Tap Install Apple Trust Profile, then Settings -> Profile Downloaded -> Install, and enable full trust under Settings -> General -> About -> Certificate Trust Settings.';
      case 'macos':
        return 'Download and double-click the Apple Trust Profile to install in System Settings -> Profiles (or run kompile web trust-ca on macOS).';
      case 'windows':
        return 'Download and double-click kompile-root-ca.cer -> Install Certificate -> Current User -> Trusted Root Certification Authorities.';
      case 'android':
        return 'Download kompile-root-ca.cer and tap to install as a CA certificate (or Settings -> Security -> Encryption & credentials -> Install a certificate -> CA certificate).';
      default:
        return 'Download and run install-kompile-ca.sh (or copy the 1-line command) — it pops up your desktop password dialog and installs trust for Chrome & Firefox automatically.';
    }
  }

  copyLinuxOneLineInstaller(): void {
    const origin = typeof window !== 'undefined' && window.location ? window.location.origin : '';
    const scriptUrl = origin + (this.webRunnerTlsStatus?.installers?.linuxScriptUrl
      || '/api/agents/chat/sources/local-models/web-runner/tls/install-ca.sh');
    const cmd = `curl -fsSk "${scriptUrl}" | sh`;
    if (typeof navigator !== 'undefined' && navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
      navigator.clipboard.writeText(cmd).then(
        () => this.notify('Copied 1-line Linux CA installer command to clipboard.'),
        () => this.notify(`Run: ${cmd}`)
      );
    } else {
      this.notify(`Run: ${cmd}`);
    }
  }

  loadWebRunnerTlsStatus(): void {
    if (typeof fetch !== 'function') {
      return;
    }
    fetch('/api/agents/chat/sources/local-models/web-runner/tls/status')
      .then((res) => (res.ok ? res.json() : null))
      .then((data) => {
        if (data && data.ok) {
          this.runInZone(() => {
            this.webRunnerTlsStatus = data;
          });
        }
      })
      .catch(() => {
        // Non-fatal: older harness servers may not expose /tls/status.
      });
  }

  showLanWebGpuHelper(): boolean {
    return typeof window !== 'undefined' && window.isSecureContext === false;
  }

  currentOrigin(): string {
    return typeof window !== 'undefined' && window.location ? window.location.origin : '';
  }

  connectCommand(): string {
    const host = typeof window !== 'undefined' && window.location ? window.location.host : '';
    return host ? `kompile web connect ${host}` : 'kompile web connect <host:port>';
  }

  trustBrowserCommand(): string {
    const origin = this.currentOrigin();
    return origin ? `kompile web trust-browser ${origin}` : 'kompile web trust-browser <origin>';
  }

  showLocalCaTrustHelper(): boolean {
    return this.showLanWebGpuHelper();
  }

  toggleTlsTrustPanel(): void {
    this.tlsTrustPanelOpen = !this.tlsTrustPanelOpen;
  }

  webRunnerLaunchUrl(modelId: string): string {
    const modelUrl = `/api/agents/chat/sources/local-models/web-runner/model?modelId=${encodeURIComponent(modelId)}`;
    return `${this.webRunnerAppUrl()}?model=${encodeURIComponent(modelUrl)}`;
  }

  isSdzModel(model: { id?: string; path?: string; format?: string } | null | undefined): boolean {
    if (!model) return false;
    const p = (model.path || '').toLowerCase();
    const fmt = (model.format || '').toLowerCase();
    const id = (model.id || '').toLowerCase();
    return p.endsWith('.sdz') || fmt.includes('sdz') || fmt.includes('webgpu') || id.startsWith('web/');
  }

  private notify(msg: string): void {
    this.snackBar?.open(msg, 'Dismiss', { duration: 4000 });
  }
}

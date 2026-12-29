/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
import { Injectable } from '@angular/core';
import { BehaviorSubject, Observable } from 'rxjs';
import { detectBrowserProfile } from '../components/webgpu-setup-guide/webgpu-setup-guide.component';

export interface BrowserWebGpuBufferDesc {
  id: number;
  name: string;
  dtype: string;
  byteSize: number;
  shape: number[];
}

export interface BrowserWebGpuPlanSummary {
  version: number;
  flags: number;
  numBuffers: number;
  numWeights: number;
  numShaders: number;
  numSteps: number;
  allocatedGpuBytes?: number;
  adapterDiag?: string;
  fusedF16GemvSteps?: number;
  eliminatedCastSteps?: number;
  eliminatedArenaBytes?: number;
  eliminatedTrafficBytes?: number;
  hoistedInitSteps?: number;
  hoistedPersistentBytes?: number;
  inputs: BrowserWebGpuBufferDesc[];
  outputs: BrowserWebGpuBufferDesc[];
}

export interface BrowserWebGpuAdapterProfile {
  isFallbackAdapter: boolean;
  info: Record<string, unknown>;
  features: string[];
  limits: Record<string, number>;
  browser: {
    os: string;
    summary: string;
    hardwareConcurrency: number | null;
    deviceMemoryGb: number | null;
    origin: string;
    isSecureContext: boolean | null;
  };
}

export interface BrowserWebGpuChatMessage {
  role: 'system' | 'user' | 'assistant';
  content: string;
}

export interface BrowserWebGpuGenerateOptions {
  maxTokens?: number;
  temperature?: number;
  topK?: number;
  topP?: number;
  seed?: number;
}

export interface BrowserWebGpuGenerateStats {
  promptTokens: number;
  completionTokens: number;
  elapsedMs: number;
  tokensPerSec: number;
  stoppedReason: 'eos' | 'max_tokens' | 'aborted' | 'plan_run';
}

export interface BrowserWebGpuState {
  supported: boolean;
  status: 'idle' | 'compiling' | 'loading' | 'ready' | 'generating' | 'error';
  modelId: string | null;
  resolvedModelId?: string | null;
  compileStage?: string | null;
  compileJobId?: string | null;
  progress: number;
  detail: string;
  hasTokenizer: boolean;
  cachedLocally?: boolean;
  tokensPerSec: number;
  summary: BrowserWebGpuPlanSummary | null;
  error: string | null;
}

interface OpfsCacheMeta {
  modelId: string;
  totalLen: number;
  etag: string | null;
  lastModified: string | null;
  complete: boolean;
  cachedAt: number;
}

interface OpfsWritable {
  write(data: Uint8Array | string): Promise<void>;
  close(): Promise<void>;
  abort?(): Promise<void>;
}

interface OpfsFileHandle {
  getFile(): Promise<File>;
  createWritable(): Promise<OpfsWritable>;
}

interface OpfsDirectoryHandle {
  getDirectoryHandle(name: string, options?: { create?: boolean }): Promise<OpfsDirectoryHandle>;
  getFileHandle(name: string, options?: { create?: boolean }): Promise<OpfsFileHandle>;
  removeEntry(name: string, options?: { recursive?: boolean }): Promise<void>;
}

export interface BrowserWebGpuPrepareSnapshot {
  ok?: boolean;
  jobId?: string;
  modelId?: string;
  readyModelId?: string;
  status?: string;
  alreadyReady?: boolean;
  stage?: string;
  progress?: number;
  message?: string;
  error?: string;
}

export interface SdxWasmRunnerHandle {
  plan_summary_json(): string;
  list_entries_json(): string;
  read_entry_text(entryName: string): string;
  write_input_bytes(name: string, data: Uint8Array): void;
  write_input_f32(name: string, data: Float32Array): void;
  write_input_i32(name: string, data: Int32Array): void;
  write_input_i64_from_i32(name: string, data: Int32Array): void;
  write_input_by_index_bytes(index: number, data: Uint8Array): void;
  write_input_by_index_f32(index: number, data: Float32Array): void;
  write_input_by_index_i32(index: number, data: Int32Array): void;
  write_input_by_index_i64_from_i32(index: number, data: Int32Array): void;
  set_state_loopbacks?(outputIndices: Uint32Array, inputIndices: Uint32Array): void;
  run(): Promise<string>;
  sync_gpu?(): Promise<void>;
  read_output_bytes(name: string): Promise<Uint8Array>;
  read_output_f32(name: string): Promise<Float32Array>;
  read_output_by_index_bytes(index: number): Promise<Uint8Array>;
  read_output_by_index_f32(index: number): Promise<Float32Array>;
  sample_logits_by_index_f32(
    index: number,
    vocabSize: number,
    temperature: number,
    topK: number,
    topP: number,
    seed: number
  ): Promise<number>;
  free?: () => void;
}

export interface SdxWasmTokenizerHandle {
  vocab_size(): number;
  eos_ids(): Int32Array;
  format_chat(messagesJson: string): string;
  encode(text: string, addSpecialTokens: boolean): Int32Array;
  decode(ids: Int32Array, skipSpecialTokens: boolean): string;
  free?: () => void;
}

export interface SdxWasmModule {
  default: (moduleOrPath?: string | URL | Response | BufferSource | WebAssembly.Module) => Promise<unknown>;
  SdxWebRunner: {
    from_sdz_bytes(bytes: Uint8Array, planEntry: string): Promise<SdxWasmRunnerHandle>;
    from_sdz_range_reader?: (
      totalLen: number,
      readRange: (offset: number, length: number) => Promise<Uint8Array>,
      planEntry: string,
      progressCb?: ((pct: number, detail: string) => void) | null
    ) => Promise<SdxWasmRunnerHandle>;
  };
  SdxWebTokenizer?: new (
    tokenizerJson: string,
    tokenizerConfigJson?: string | null,
    generationConfigJson?: string | null
  ) => SdxWasmTokenizerHandle;
}

const WEB_RUNNER_BASE = '/api/agents/chat/sources/local-models/web-runner';

/**
 * In-browser WebGPU + WebAssembly LLM execution engine for the Kompile Web Harness.
 *
 * Loads the harness-served `sdx_web_runtime_bg.wasm` (with in-browser Naga SPIR-V -> WGSL
 * compiler + pure-Rust HuggingFace tokenizer + logits sampler), streams a local `.sdz` model
 * directly into the browser's `navigator.gpu` WebGPU device, and runs an autoregressive
 * token-streaming chat loop with zero backend LLM server required.
 */
@Injectable({ providedIn: 'root' })
export class BrowserWebGpuChatService {
  private wasmModulePromise: Promise<SdxWasmModule> | null = null;
  private runner: SdxWasmRunnerHandle | null = null;
  private tokenizer: SdxWasmTokenizerHandle | null = null;
  private cachedRunnerRef: SdxWasmRunnerHandle | null = null;
  private cachedProcessedIds: number[] = [];
  private usingFallbackAdapter = false;
  private loadedFromOpfsCache = false;
  private lastAdapterProfile: BrowserWebGpuAdapterProfile | null = null;
  private lastDiagnosticsSnapshot: Record<string, unknown> | null = null;
  private activeLoadModelId: string | null = null;
  private activeLoadPromise: Promise<BrowserWebGpuPlanSummary> | null = null;
  private activeAbortController: AbortController | null = null;
  private activePrepareSource: EventSource | null = null;
  private activePrepareJobId: string | null = null;
  private activePrepareReject: ((err: Error) => void) | null = null;

  /** Injectable loader hook for unit testing without hitting real WASM/WebGPU. */
  wasmModuleLoader?: () => Promise<SdxWasmModule>;
  /** Injectable fetch hook for unit testing. */
  fetchImpl: typeof fetch = (input, init) => fetch(input, init);
  /** Injectable EventSource factory for unit testing SSE compile progress. */
  eventSourceFactory: (url: string) => EventSource = url => new EventSource(url);

  private readonly stateSubject = new BehaviorSubject<BrowserWebGpuState>({
    supported: this.detectWebGpuSupport(),
    status: 'idle',
    modelId: null,
    resolvedModelId: null,
    compileStage: null,
    compileJobId: null,
    progress: 0,
    detail: '',
    hasTokenizer: false,
    cachedLocally: false,
    tokensPerSec: 0,
    summary: null,
    error: null
  });

  readonly state$: Observable<BrowserWebGpuState> = this.stateSubject.asObservable();

  get snapshot(): BrowserWebGpuState {
    return this.stateSubject.value;
  }

  get isWebGpuSupported(): boolean {
    return this.detectWebGpuSupport();
  }

  /** Latest diagnostic snapshot (adapter info/features/limits, plan fusion stats, timing breakdown). */
  getLastDiagnosticsSnapshot(): Record<string, unknown> | null {
    return this.lastDiagnosticsSnapshot ? { ...this.lastDiagnosticsSnapshot } : null;
  }

  private captureAdapterProfile(adapter: unknown, isFallback: boolean): BrowserWebGpuAdapterProfile {
    const raw = (adapter || {}) as {
      info?: Record<string, unknown>;
      isFallbackAdapter?: boolean;
      features?: Iterable<string>;
      limits?: Record<string, unknown>;
    };
    const info: Record<string, unknown> = {};
    if (raw.info && typeof raw.info === 'object') {
      for (const key of ['vendor', 'architecture', 'device', 'description', 'subgroupMinSize', 'subgroupMaxSize']) {
        const val = raw.info[key];
        if (val !== undefined && val !== null && val !== '') {
          info[key] = val;
        }
      }
    }
    const features: string[] = [];
    try {
      if (raw.features && typeof raw.features[Symbol.iterator] === 'function') {
        for (const f of raw.features) {
          features.push(String(f));
        }
        features.sort();
      }
    } catch {
      // Ignore feature enumeration errors.
    }
    const limits: Record<string, number> = {};
    if (raw.limits && typeof raw.limits === 'object') {
      for (const key of [
        'maxBufferSize',
        'maxStorageBufferBindingSize',
        'maxComputeWorkgroupsPerDimension',
        'maxComputeWorkgroupStorageSize',
        'maxComputeInvocationsPerWorkgroup',
        'maxComputeWorkgroupSizeX',
        'maxStorageBuffersPerShaderStage',
        'minStorageBufferOffsetAlignment'
      ]) {
        const val = raw.limits[key];
        if (typeof val === 'number' && Number.isFinite(val)) {
          limits[key] = val;
        }
      }
    }
    const gpuInfo = this.detectBrowserGpuInfo();
    const nav = typeof navigator !== 'undefined'
      ? (navigator as Navigator & { deviceMemory?: number })
      : undefined;
    const profile: BrowserWebGpuAdapterProfile = {
      isFallbackAdapter: Boolean(isFallback || raw.isFallbackAdapter),
      info,
      features,
      limits,
      browser: {
        os: gpuInfo.os,
        summary: gpuInfo.summary,
        hardwareConcurrency: typeof nav?.hardwareConcurrency === 'number' ? nav.hardwareConcurrency : null,
        deviceMemoryGb: typeof nav?.deviceMemory === 'number' ? nav.deviceMemory : null,
        origin: typeof window !== 'undefined' && window.location ? window.location.origin : '',
        isSecureContext: typeof window !== 'undefined' && typeof window.isSecureContext === 'boolean'
          ? window.isSecureContext
          : null
      }
    };
    this.lastAdapterProfile = profile;
    return profile;
  }

  private reportDiagnostics(event: string, extra: Record<string, unknown>): void {
    const snap: Record<string, unknown> = {
      event,
      clientTime: new Date().toISOString(),
      modelId: this.snapshot.modelId,
      resolvedModelId: this.snapshot.resolvedModelId,
      cachedLocally: this.loadedFromOpfsCache,
      adapter: this.lastAdapterProfile,
      ...extra
    };
    this.lastDiagnosticsSnapshot = snap;
    if (typeof window !== 'undefined') {
      (window as unknown as Record<string, unknown>)['__kompileWebGpuDiagnostics'] = snap;
    }
    if (this.wasmModuleLoader) {
      // Skip live telemetry POST during unit tests using mock WASM loaders.
      return;
    }
    try {
      void Promise.resolve(
        this.fetchImpl(`${WEB_RUNNER_BASE}/diagnostics`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(snap),
          keepalive: true
        })
      ).catch(() => undefined);
    } catch {
      // Best-effort diagnostics beacon; never disrupt inference.
    }
  }

  private detectWebGpuSupport(): boolean {
    return typeof navigator !== 'undefined' && typeof (navigator as Navigator & { gpu?: unknown }).gpu !== 'undefined';
  }

  /**
   * Diagnose the exact reason WebGPU cannot initialize (insecure HTTP origin / cross-origin iframe /
   * disabled Chrome Linux Vulkan flag / null GPU adapter) without ever emitting a generic
   * "unsupported browser" error.
   */
  private async diagnoseWebGpuUnavailable(): Promise<string> {
    const origin = typeof window !== 'undefined' && window.location ? window.location.origin : 'this origin';
    const ua = typeof navigator !== 'undefined' && navigator.userAgent ? navigator.userAgent : '';
    const isBrave = typeof navigator !== 'undefined' && typeof (navigator as Navigator & { brave?: unknown }).brave !== 'undefined';
    const browser = detectBrowserProfile(ua, { isBrave });
    if (typeof window !== 'undefined' && window.isSecureContext === false) {
      return `WebGPU is blocked on plain HTTP (${origin}) in ${browser.displayName}. ${browser.summary}`;
    }
    const gpu = typeof navigator !== 'undefined'
      ? (navigator as Navigator & { gpu?: { requestAdapter?: (opts?: unknown) => Promise<unknown> } }).gpu
      : undefined;
    if (!gpu) {
      let inIframe = false;
      try {
        inIframe = typeof window !== 'undefined' && window.self !== window.top;
      } catch {
        inIframe = true;
      }
      if (inIframe) {
        return `WebGPU blocked inside cross-origin iframe (${origin}): open the Web Harness directly in a top-level tab.`;
      }
      if (browser.family === 'firefox') {
        return `Secure context OK (${origin}), but Firefox has WebGPU disabled. Open about:config, set dom.webgpu.enabled = true, and restart Firefox.`;
      }
      if (browser.family === 'safari') {
        return `Secure context OK (${origin}), but Safari has WebGPU disabled. Enable WebGPU in Safari Settings -> Feature Flags (Safari 18+) and reload.`;
      }
      const scheme = browser.flagsUrl ? browser.flagsUrl.split('://')[0] : 'chrome';
      return `Secure context OK (${origin}), but ${browser.displayName} has navigator.gpu disabled on this OS/GPU. `
        + `Check ${scheme}://gpu and enable ${scheme}://flags/#enable-unsafe-webgpu`
        + (browser.os === 'linux' ? ` + ${scheme}://flags/#enable-vulkan (required on Linux)` : '')
        + `, then relaunch ${browser.displayName}.`;
    }
    this.usingFallbackAdapter = false;
    if (typeof gpu.requestAdapter === 'function') {
      try {
        const hwAdapter =
          (await gpu.requestAdapter({ powerPreference: 'high-performance' }))
          || (await gpu.requestAdapter({ powerPreference: 'low-power' }))
          || (await gpu.requestAdapter());
        if (hwAdapter) {
          this.captureAdapterProfile(hwAdapter, false);
          return '';
        }
        const fallbackAdapter = await gpu.requestAdapter({ forceFallbackAdapter: true });
        if (fallbackAdapter) {
          this.usingFallbackAdapter = true;
          this.captureAdapterProfile(fallbackAdapter, true);
          return '';
        }
        const gpuInfo = this.detectBrowserGpuInfo();
        const isLinux = gpuInfo.os === 'Linux';
        const scheme = browser.flagsUrl ? browser.flagsUrl.split('://')[0] : 'chrome';
        let fixHint: string;
        if (browser.family === 'firefox') {
          fixHint = `In Firefox, verify hardware acceleration is enabled in Settings -> Performance and check about:support (WebGPU / Graphics).`;
        } else if (browser.family === 'safari') {
          fixHint = `In Safari, update to Safari 18+ and confirm WebGPU is enabled under Feature Flags.`;
        } else if (isLinux) {
          fixHint = `On Linux ${browser.displayName}, verify Vulkan drivers are installed (vulkaninfo --summary) and enable `
            + `${scheme}://flags/#enable-vulkan + #enable-unsafe-webgpu + #ignore-gpu-blocklist, then fully quit and relaunch ${browser.displayName}.`;
        } else {
          fixHint = `Check ${scheme}://gpu, verify hardware acceleration is enabled in ${scheme}://settings/system, and enable `
            + `${scheme}://flags/#ignore-gpu-blocklist (or update GPU drivers), then fully relaunch ${browser.displayName}.`;
        }
        return `Secure context OK (${origin}) and navigator.gpu is exposed, but ${browser.displayName} returned no WebGPU adapter `
          + `(hardware high-performance, low-power, default, and fallback all returned null; detected ${gpuInfo.summary}). ${fixHint}`;
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        return `WebGPU adapter request failed on ${origin}: ${msg}`;
      }
    }
    return '';
  }

  private detectBrowserGpuInfo(): { os: string; summary: string } {
    const ua = typeof navigator !== 'undefined' && navigator.userAgent ? navigator.userAgent : '';
    const os = /Windows/i.test(ua)
      ? 'Windows'
      : /Mac OS X|Macintosh/i.test(ua)
        ? 'macOS'
        : /CrOS/i.test(ua)
          ? 'ChromeOS'
          : /Android/i.test(ua)
            ? 'Android'
            : /Linux/i.test(ua)
              ? 'Linux'
              : 'unknown OS';
    const chromeMatch = ua.match(/Chrome\/([0-9.]+)/);
    const browser = chromeMatch ? `Chrome ${chromeMatch[1]}` : 'browser';
    let renderer = '';
    try {
      if (typeof document !== 'undefined') {
        const canvas = document.createElement('canvas');
        const gl = (canvas.getContext('webgl2') || canvas.getContext('webgl')) as WebGLRenderingContext | null;
        if (gl) {
          const dbg = gl.getExtension('WEBGL_debug_renderer_info');
          if (dbg) {
            renderer = String(gl.getParameter(dbg.UNMASKED_RENDERER_WEBGL) || '').trim();
          }
          if (!renderer) {
            renderer = String(gl.getParameter(gl.RENDERER) || '').trim();
          }
        }
      }
    } catch {
      // Ignore WebGL probe failures.
    }
    const summary = renderer ? `${browser} on ${os}, WebGL renderer: ${renderer}` : `${browser} on ${os}`;
    return { os, summary };
  }

  private patchState(patch: Partial<BrowserWebGpuState>): void {
    this.stateSubject.next({ ...this.stateSubject.value, ...patch });
  }

  private async ensureWasmModule(): Promise<SdxWasmModule> {
    if (!this.wasmModulePromise) {
      this.wasmModulePromise = (async () => {
        if (this.wasmModuleLoader) {
          return this.wasmModuleLoader();
        }
        const bust = Date.now();
        const jsUrl = `${WEB_RUNNER_BASE}/app/pkg/sdx_web_runtime.js?v=${bust}`;
        const wasmUrl = `${WEB_RUNNER_BASE}/app/pkg/sdx_web_runtime_bg.wasm?v=${bust}`;
        // Runtime ESM import from the harness server; CSP-safe (no eval / new Function).
        const mod = (await import(/* @vite-ignore */ /* webpackIgnore: true */ jsUrl)) as SdxWasmModule;
        await mod.default({ module_or_path: wasmUrl } as unknown as string);
        return mod;
      })().catch(err => {
        this.wasmModulePromise = null;
        throw err;
      });
    }
    return this.wasmModulePromise;
  }

  /** Load a locally cached/cataloged `.sdz` model from the Web Harness into WebGPU. */
  async loadModel(modelId: string, planEntry = 'plan.bin'): Promise<BrowserWebGpuPlanSummary> {
    const cleanId = (modelId || '').trim();
    if (!cleanId) {
      throw new Error('Model ID is required');
    }
    if (this.snapshot.status === 'ready' && this.snapshot.modelId === cleanId && this.runner && this.snapshot.summary) {
      return this.snapshot.summary;
    }
    if (this.activeLoadPromise && this.activeLoadModelId === cleanId) {
      return this.activeLoadPromise;
    }

    this.unloadModel();
    this.patchState({
      status: 'loading',
      modelId: cleanId,
      resolvedModelId: null,
      compileStage: null,
      compileJobId: null,
      progress: 2,
      detail: 'Checking WebGPU availability…',
      error: null
    });

    let loadTask: Promise<BrowserWebGpuPlanSummary> | null = null;
    loadTask = (async (): Promise<BrowserWebGpuPlanSummary> => {
      const loadStartMs = performance.now();
      try {
        if (!this.wasmModuleLoader) {
          const diag = await this.diagnoseWebGpuUnavailable();
          if (diag) {
            this.patchState({ status: 'error', modelId: cleanId, error: diag, detail: diag });
            this.reportDiagnostics('webgpu_unavailable', { modelId: cleanId, error: diag });
            throw new Error(diag);
          }
        }

        this.patchState({
          status: 'loading',
          modelId: cleanId,
          resolvedModelId: null,
          compileStage: null,
          compileJobId: null,
          progress: 5,
          detail: 'Checking WebGPU/WASM plan readiness…',
          error: null
        });

        const readyModelId = await this.ensureModelPrepared(cleanId);
        this.patchState({
          status: 'loading',
          modelId: cleanId,
          resolvedModelId: readyModelId,
          compileStage: null,
          compileJobId: null,
          progress: 10,
          detail: 'Initializing WebGPU + WASM runtime…',
          error: null
        });

        const mod = await this.ensureWasmModule();
        const modelUrl = `${WEB_RUNNER_BASE}/model?modelId=${encodeURIComponent(readyModelId)}`;
        const runner = await this.openRunnerFromUrl(mod, modelUrl, readyModelId, planEntry);
        const summary = JSON.parse(runner.plan_summary_json()) as BrowserWebGpuPlanSummary;
        this.runner = runner;

        this.patchState({ progress: 94, detail: 'Loading tokenizer & chat template…' });
        this.tokenizer = await this.loadTokenizerForModel(mod, runner, readyModelId, cleanId);

        const adapterTag = this.usingFallbackAdapter ? 'WebGPU fallback' : 'WebGPU';
        const cacheTag = this.loadedFromOpfsCache ? ' · cached locally' : '';
        this.patchState({
          status: 'ready',
          modelId: cleanId,
          resolvedModelId: readyModelId,
          compileStage: null,
          compileJobId: null,
          progress: 100,
          detail: this.tokenizer
            ? `Ready on ${adapterTag} (${summary.numShaders} shaders, vocab ${this.tokenizer.vocab_size().toLocaleString()}${cacheTag})`
            : `Ready on ${adapterTag} (${summary.numShaders} shaders, ${summary.numSteps} steps — graph plan mode${cacheTag})`,
          hasTokenizer: !!this.tokenizer,
          cachedLocally: this.loadedFromOpfsCache,
          summary,
          error: null
        });
        this.reportDiagnostics('load_ready', {
          modelId: cleanId,
          resolvedModelId: readyModelId,
          loadMs: Math.round(performance.now() - loadStartMs),
          hasTokenizer: !!this.tokenizer,
          vocabSize: this.tokenizer ? this.tokenizer.vocab_size() : 0,
          planSummary: {
            numBuffers: summary.numBuffers,
            numWeights: summary.numWeights,
            numShaders: summary.numShaders,
            numSteps: summary.numSteps,
            flags: summary.flags,
            allocatedGpuBytes: summary.allocatedGpuBytes ?? null,
            adapterDiag: summary.adapterDiag ?? null,
            fusedF16GemvSteps: summary.fusedF16GemvSteps ?? 0,
            eliminatedCastSteps: summary.eliminatedCastSteps ?? 0,
            eliminatedArenaBytes: summary.eliminatedArenaBytes ?? 0,
            eliminatedTrafficBytes: summary.eliminatedTrafficBytes ?? 0,
            hoistedInitSteps: summary.hoistedInitSteps ?? 0,
            hoistedPersistentBytes: summary.hoistedPersistentBytes ?? 0
          }
        });
        return summary;
      } catch (err) {
        const message = err instanceof Error ? err.message : String(err);
        if (this.snapshot.status !== 'idle') {
          this.patchState({
            status: 'error',
            modelId: cleanId,
            compileStage: null,
            compileJobId: null,
            error: message,
            detail: message
          });
        }
        this.reportDiagnostics('load_error', {
          modelId: cleanId,
          loadMs: Math.round(performance.now() - loadStartMs),
          error: message
        });
        throw err;
      } finally {
        if (this.activeLoadPromise === loadTask) {
          this.activeLoadPromise = null;
          this.activeLoadModelId = null;
        }
      }
    })();

    this.activeLoadModelId = cleanId;
    this.activeLoadPromise = loadTask;
    return loadTask;
  }

  /** Load a `.sdz` directly from a user-selected browser File. */
  async loadFromFile(file: File, planEntry = 'plan.bin'): Promise<BrowserWebGpuPlanSummary> {
    this.unloadModel();
    const label = file.name || 'local-file.sdz';
    if (!this.wasmModuleLoader) {
      const diag = await this.diagnoseWebGpuUnavailable();
      if (diag) {
        this.patchState({ status: 'error', modelId: label, error: diag, detail: diag });
        throw new Error(diag);
      }
    }
    this.patchState({
      status: 'loading',
      modelId: label,
      progress: 10,
      detail: `Reading ${label}…`,
      error: null
    });
    try {
      const mod = await this.ensureWasmModule();
      let runner: SdxWasmRunnerHandle;
      if (typeof mod.SdxWebRunner.from_sdz_range_reader === 'function' && file.size > 0) {
        this.patchState({ progress: 15, detail: `Streaming ${label} into WebGPU…` });
        const readRange = async (offset: number, length: number): Promise<Uint8Array> => {
          const buf = await file.slice(offset, offset + length).arrayBuffer();
          return new Uint8Array(buf);
        };
        runner = await mod.SdxWebRunner.from_sdz_range_reader(
          file.size,
          readRange,
          planEntry,
          (pct: number, detail: string) => {
            const mapped = 15 + Math.round(Math.max(0, Math.min(100, pct)) * 0.78);
            this.patchState({ progress: mapped, detail: detail || `Streaming ${label} (${pct}%)…` });
          }
        );
      } else {
        const bytes = new Uint8Array(await file.arrayBuffer());
        this.patchState({ progress: 70, detail: 'Compiling WebGPU shaders & uploading weights…' });
        runner = await mod.SdxWebRunner.from_sdz_bytes(bytes, planEntry);
      }
      const summary = JSON.parse(runner.plan_summary_json()) as BrowserWebGpuPlanSummary;
      this.runner = runner;
      this.tokenizer = await this.loadTokenizerForModel(mod, runner, null);
      this.patchState({
        status: 'ready',
        modelId: label,
        progress: 100,
        detail: this.tokenizer
          ? `Ready on WebGPU (${summary.numShaders} shaders, vocab ${this.tokenizer.vocab_size().toLocaleString()})`
          : `Ready on WebGPU (${summary.numShaders} shaders, ${summary.numSteps} steps)`,
        hasTokenizer: !!this.tokenizer,
        summary,
        error: null
      });
      return summary;
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      this.patchState({ status: 'error', modelId: label, error: message, detail: message });
      throw err;
    }
  }

  cancelGeneration(): void {
    if (this.activeAbortController) {
      this.activeAbortController.abort();
      this.activeAbortController = null;
    }
  }

  cancelCompilation(): void {
    const jobId = this.activePrepareJobId;
    this.activePrepareJobId = null;
    if (this.activePrepareSource) {
      try {
        this.activePrepareSource.close();
      } catch {
        // Ignore close error
      }
      this.activePrepareSource = null;
    }
    if (this.activePrepareReject) {
      const reject = this.activePrepareReject;
      this.activePrepareReject = null;
      reject(new Error('WebGPU/WASM compilation cancelled'));
    }
    if (jobId) {
      const cancelUrl = `${WEB_RUNNER_BASE}/prepare/${encodeURIComponent(jobId)}/cancel`;
      void Promise.resolve(this.fetchImpl(cancelUrl, { method: 'POST' })).catch(() => undefined);
    }
  }

  unloadModel(): void {
    this.cancelGeneration();
    this.cancelCompilation();
    try {
      this.tokenizer?.free?.();
    } catch {
      // Ignore double-free on shutdown
    }
    try {
      this.runner?.free?.();
    } catch {
      // Ignore double-free on shutdown
    }
    this.tokenizer = null;
    this.runner = null;
    this.cachedRunnerRef = null;
    this.cachedProcessedIds = [];
    this.loadedFromOpfsCache = false;
    this.activeLoadModelId = null;
    this.activeLoadPromise = null;
    this.patchState({
      status: 'idle',
      modelId: null,
      resolvedModelId: null,
      compileStage: null,
      compileJobId: null,
      progress: 0,
      detail: '',
      hasTokenizer: false,
      cachedLocally: false,
      tokensPerSec: 0,
      summary: null,
      error: null
    });
  }

  /**
   * Stream a chat completion directly on the browser's WebGPU device.
   *
   * Automatically handles:
   * - Chat template formatting & BPE/Unigram/WordPiece encoding inside WASM
   * - I64 and I32 token/position/attention-mask bindings
   * - KV-cache loopback (`present_*` -> `past_*`) when exposed by the exported SDWP plan
   * - Non-LLM raw `web_plan.sdwp` models (runs the plan and formats output tensors + metrics)
   */
  async generateStream(
    modelId: string,
    messages: BrowserWebGpuChatMessage[],
    onDelta: (delta: string, stats: BrowserWebGpuGenerateStats) => void,
    options: BrowserWebGpuGenerateOptions = {}
  ): Promise<BrowserWebGpuGenerateStats> {
    if (!this.runner || this.snapshot.modelId !== modelId) {
      await this.loadModel(modelId);
    }
    const runner = this.runner!;
    const summary = this.snapshot.summary!;
    const tokenizer = this.tokenizer;

    this.cancelGeneration();
    const controller = new AbortController();
    this.activeAbortController = controller;
    const signal = controller.signal;

    const baseReadyDetail = (this.snapshot.detail || 'Ready on WebGPU').replace(/\s*·\s*[0-9.]+\s*tok\/s$/, '');
    this.patchState({ status: 'generating', error: null });
    const startMs = performance.now();
    let diagPromptTokens = 0;
    let diagPrefillSteps = 0;
    let diagReusedPrefixTokens = 0;
    let diagDecodeSteps = 0;

    try {
      if (!tokenizer) {
        // Non-LLM / raw tensor SDWP plan: execute directly on WebGPU and report outputs.
        this.fillSampleInputs(runner, summary);
        const repJson = await runner.run();
        const rep = JSON.parse(repJson) as Record<string, unknown>;
        const outPreview: string[] = [];
        for (let i = 0; i < summary.outputs.length; i++) {
          const outDesc = summary.outputs[i];
          if (outDesc.dtype.toUpperCase().includes('F32') || outDesc.dtype.toUpperCase().includes('FLOAT')) {
            const vals = Array.from(await runner.read_output_by_index_f32(i));
            const head = vals.slice(0, 8).map(v => Number(v).toFixed(4)).join(', ');
            outPreview.push(`- **${outDesc.name || `output[${i}]`}** \`[${outDesc.shape.join('x')}]\` (${outDesc.dtype}): \`[${head}${vals.length > 8 ? ', …' : ''}]\``);
          } else {
            const raw = await runner.read_output_by_index_bytes(i);
            outPreview.push(`- **${outDesc.name || `output[${i}]`}** \`[${outDesc.shape.join('x')}]\` (${outDesc.dtype}): ${raw.byteLength} bytes`);
          }
        }
        const elapsedMs = Math.max(0.1, performance.now() - startMs);
        const text =
          `Executed WebGPU plan **${modelId}** directly in browser (${elapsedMs.toFixed(1)} ms, ` +
          `${rep['numGpuDispatches'] ?? summary.numSteps} GPU dispatches, ${rep['numComputePasses'] ?? 1} compute passes).\n\n` +
          `No \`tokenizer.json\` was found inside or beside this \`.sdz\`, so outputs are shown directly:\n` +
          outPreview.join('\n');
        const stats: BrowserWebGpuGenerateStats = {
          promptTokens: 0,
          completionTokens: 1,
          elapsedMs,
          tokensPerSec: 1000 / elapsedMs,
          stoppedReason: 'plan_run'
        };
        onDelta(text, stats);
        return stats;
      }

      const maxTokens = Math.max(1, Math.min(options.maxTokens ?? 256, 2048));
      const temperature = options.temperature ?? 0.0;
      const topK = options.topK ?? 40;
      const topP = options.topP ?? 0.95;
      let seed = (options.seed ?? (Date.now() & 0x7fffffff)) >>> 0;

      const formatted = tokenizer.format_chat(JSON.stringify(messages));
      const promptIds = Array.from(tokenizer.encode(formatted, true));
      diagPromptTokens = promptIds.length;
      const eosSet = new Set<number>(Array.from(tokenizer.eos_ids()));
      const vocabSize = tokenizer.vocab_size();

      const binding = this.analyzeLlmPlan(summary);
      if (binding.tokenInputIdx < 0 || binding.logitsOutputIdx < 0) {
        throw new Error(
          `Model '${modelId}' does not expose recognizable token input / logits output buffers for autoregressive chat.`
        );
      }

      const singleTokenStep = binding.fixedSeqLen === 1;
      const effectivePromptIds =
        singleTokenStep && binding.maxKvLen > 0 && promptIds.length >= binding.maxKvLen
          ? promptIds.slice(promptIds.length - Math.max(1, binding.maxKvLen - 1))
          : promptIds;
      const effectiveMaxTokens =
        singleTokenStep && binding.maxKvLen > 0
          ? Math.max(1, Math.min(maxTokens, binding.maxKvLen - effectivePromptIds.length))
          : maxTokens;

      const generatedIds: number[] = [];
      let allIds = [...effectivePromptIds];
      let emittedText = '';
      let stoppedReason: BrowserWebGpuGenerateStats['stoppedReason'] = 'max_tokens';

      // Register recurrent/conv/KV state loopbacks directly on-GPU when supported by the WASM
      // runtime so run() copies output->input via GPU copyBufferToBuffer with zero map_async stalls.
      const onGpuLoopback =
        typeof runner.set_state_loopbacks === 'function' && binding.kvPairs.length > 0;
      if (onGpuLoopback) {
        const outIds = new Uint32Array(binding.kvPairs.map(p => p.outIdx));
        const inIds = new Uint32Array(binding.kvPairs.map(p => p.inIdx));
        runner.set_state_loopbacks!(outIds, inIds);
      }

      // Reuse resident GPU KV/recurrent state across multi-turn chat whenever the new prompt
      // strictly extends the exact token sequence already processed by this runner instance.
      // Recurrent conv/GDN states cannot be rolled back, so partial prefixes trigger a full reset.
      const canReusePrefix =
        singleTokenStep &&
        this.cachedRunnerRef === runner &&
        this.cachedProcessedIds.length > 0 &&
        effectivePromptIds.length > this.cachedProcessedIds.length &&
        this.cachedProcessedIds.every((tok, idx) => effectivePromptIds[idx] === tok);
      const reusedPrefixTokens = canReusePrefix ? this.cachedProcessedIds.length : 0;
      diagReusedPrefixTokens = reusedPrefixTokens;

      // Clear cached state until this turn commits cleanly (guards against abort/error corruption).
      const processedIds: number[] = canReusePrefix ? [...this.cachedProcessedIds] : [];
      this.cachedProcessedIds = [];
      this.cachedRunnerRef = null;

      if (!canReusePrefix) {
        // Reset persistent KV cache and recurrent conv/GDN state buffers before starting from pos 0.
        for (const st of binding.resettableStateInputs) {
          if (st.byteSize > 0) {
            runner.write_input_by_index_bytes(st.idx, new Uint8Array(st.byteSize));
          }
        }
      }

      // If the plan uses a 1-token KV-cache step (seqLen === 1) with multiple prompt tokens,
      // step through the uncached prompt prefix first before sampling new tokens.
      // Periodically drain the WebGPU queue via sync_gpu() with adaptive TDR pacing so long
      // prompts never flood D3D12/Vulkan/wgpu-core queues past the Windows 2s TDR timeout.
      const prefillStartMs = performance.now();
      let prefillSteps = 0;
      if (singleTokenStep && effectivePromptIds.length > 1) {
        const prefillEnd = effectivePromptIds.length - 1;
        let prefillSyncStride = 8;
        let stepsSinceSync = 0;
        let chunkStartMs = performance.now();
        for (let p = reusedPrefixTokens; p < prefillEnd; p++) {
          if (signal.aborted) {
            stoppedReason = 'aborted';
            break;
          }
          this.writeStepInputs(runner, binding, [effectivePromptIds[p]], p);
          await runner.run();
          if (!onGpuLoopback) {
            await this.loopbackKvCache(runner, binding);
          }
          processedIds.push(effectivePromptIds[p]);
          prefillSteps++;
          diagPrefillSteps = prefillSteps;
          stepsSinceSync++;

          const isLastPrefill = p + 1 === prefillEnd;
          if (stepsSinceSync >= prefillSyncStride || (isLastPrefill && stepsSinceSync >= 2)) {
            if (typeof runner.sync_gpu === 'function') {
              await runner.sync_gpu();
              const chunkMs = performance.now() - chunkStartMs;
              if (chunkMs > 350 && prefillSyncStride > 1) {
                prefillSyncStride = Math.max(1, Math.floor(prefillSyncStride / 2));
              } else if (chunkMs < 120 && prefillSyncStride < 8) {
                prefillSyncStride = Math.min(8, prefillSyncStride * 2);
              }
            }
            stepsSinceSync = 0;
            chunkStartMs = performance.now();
            this.patchState({
              detail: `Prefilling prompt (${p + 1}/${effectivePromptIds.length} tokens)…`
            });
            await new Promise<void>(resolve => setTimeout(resolve, 0));
          } else if (p === reusedPrefixTokens) {
            this.patchState({
              detail: `Prefilling prompt (${p + 1}/${effectivePromptIds.length} tokens)…`
            });
            await new Promise<void>(resolve => setTimeout(resolve, 0));
          }
        }
      }
      const prefillMs = Math.max(0, performance.now() - prefillStartMs);

      const decodeStartMs = performance.now();
      let steadyDecodeStartMs = 0;
      let totalWriteMs = 0;
      let totalRunMs = 0;
      let totalSampleMs = 0;
      let steadyWriteMs = 0;
      let steadyRunMs = 0;
      let steadySampleMs = 0;
      let decodeSteps = 0;
      let firstDecodeStepMs = 0;
      let ttftMs = 0;

      for (let step = 0; step < effectiveMaxTokens; step++) {
        if (signal.aborted) {
          stoppedReason = 'aborted';
          break;
        }
        const seqPos = singleTokenStep ? (effectivePromptIds.length - 1 + step) : 0;
        const stepTokens = singleTokenStep
          ? [allIds[allIds.length - 1]]
          : this.windowTokens(allIds, binding.fixedSeqLen);

        const t0 = performance.now();
        this.writeStepInputs(runner, binding, stepTokens, seqPos);
        const t1 = performance.now();
        await runner.run();
        if (!onGpuLoopback) {
          await this.loopbackKvCache(runner, binding);
        }
        if (singleTokenStep) {
          processedIds.push(stepTokens[0]);
        }
        const t2 = performance.now();

        seed = (seed + 0x9e3779b9) >>> 0;
        const nextId = await runner.sample_logits_by_index_f32(
          binding.logitsOutputIdx,
          vocabSize,
          temperature,
          topK,
          topP,
          seed
        );
        const t3 = performance.now();
        totalWriteMs += t1 - t0;
        totalRunMs += t2 - t1;
        totalSampleMs += t3 - t2;
        if (decodeSteps === 0) {
          firstDecodeStepMs = t3 - t0;
          ttftMs = t3 - prefillStartMs;
          steadyDecodeStartMs = t3;
        } else {
          steadyWriteMs += t1 - t0;
          steadyRunMs += t2 - t1;
          steadySampleMs += t3 - t2;
        }
        decodeSteps++;
        diagDecodeSteps = decodeSteps;
        if (eosSet.has(nextId)) {
          stoppedReason = 'eos';
          break;
        }

        generatedIds.push(nextId);
        allIds.push(nextId);

        const decodedSoFar = tokenizer.decode(new Int32Array(generatedIds), true);
        const delta = decodedSoFar.startsWith(emittedText)
          ? decodedSoFar.slice(emittedText.length)
          : decodedSoFar;
        emittedText = decodedSoFar;

        const nowMs = performance.now();
        const elapsedMs = Math.max(0.1, nowMs - decodeStartMs);
        const steadyElapsedMs = steadyDecodeStartMs > 0 ? Math.max(0.1, nowMs - steadyDecodeStartMs) : elapsedMs;
        // Measure steady-state decode tok/s after token 0 so async prefill GPU queue drain
        // does not distort the displayed decode speed.
        const tokensPerSec = generatedIds.length > 1 && steadyDecodeStartMs > 0
          ? ((generatedIds.length - 1) * 1000) / steadyElapsedMs
          : (generatedIds.length * 1000) / elapsedMs;
        const stats: BrowserWebGpuGenerateStats = {
          promptTokens: promptIds.length,
          completionTokens: generatedIds.length,
          elapsedMs,
          tokensPerSec,
          stoppedReason: 'max_tokens'
        };
        this.patchState({ tokensPerSec });
        if (delta) {
          onDelta(delta, stats);
        }
      }

      if (singleTokenStep && stoppedReason !== 'aborted' && processedIds.length > 0) {
        this.cachedRunnerRef = runner;
        this.cachedProcessedIds = processedIds;
      }

      const endMs = performance.now();
      const elapsedMs = Math.max(0.1, endMs - decodeStartMs);
      const steadySteps = Math.max(0, decodeSteps - 1);
      const steadyElapsedMs = steadyDecodeStartMs > 0 ? Math.max(0.1, endMs - steadyDecodeStartMs) : elapsedMs;
      const steadyTokPerSec = steadySteps > 0
        ? (steadySteps * 1000) / steadyElapsedMs
        : (generatedIds.length > 0 ? (generatedIds.length * 1000) / elapsedMs : 0);
      const finalStats: BrowserWebGpuGenerateStats = {
        promptTokens: promptIds.length,
        completionTokens: generatedIds.length,
        elapsedMs,
        tokensPerSec: steadyTokPerSec,
        stoppedReason
      };
      const doneDetail = finalStats.tokensPerSec > 0
        ? `${baseReadyDetail} · ${finalStats.tokensPerSec.toFixed(1)} tok/s`
        : baseReadyDetail;
      this.patchState({ status: 'ready', detail: doneDetail, tokensPerSec: finalStats.tokensPerSec });
      const denom = Math.max(1, decodeSteps);
      const steadyDenom = Math.max(1, steadySteps);
      this.reportDiagnostics('generation_complete', {
        promptTokens: promptIds.length,
        prefillSteps,
        reusedPrefixTokens,
        prefillMs: Number(prefillMs.toFixed(2)),
        ttftMs: Number(ttftMs.toFixed(2)),
        completionTokens: generatedIds.length,
        decodeSteps,
        decodeMs: Number(elapsedMs.toFixed(2)),
        steadyDecodeMs: Number(steadyElapsedMs.toFixed(2)),
        decodeTokPerSec: Number(steadyTokPerSec.toFixed(2)),
        firstDecodeStepMs: Number(firstDecodeStepMs.toFixed(2)),
        avgWriteMs: Number((totalWriteMs / denom).toFixed(3)),
        avgRunMs: Number((totalRunMs / denom).toFixed(3)),
        avgSampleMs: Number((totalSampleMs / denom).toFixed(3)),
        steadyAvgWriteMs: steadySteps > 0 ? Number((steadyWriteMs / steadyDenom).toFixed(3)) : null,
        steadyAvgRunMs: steadySteps > 0 ? Number((steadyRunMs / steadyDenom).toFixed(3)) : null,
        steadyAvgSampleMs: steadySteps > 0 ? Number((steadySampleMs / steadyDenom).toFixed(3)) : null,
        onGpuLoopback,
        stoppedReason,
        planSummary: {
          numShaders: summary.numShaders,
          numSteps: summary.numSteps,
          allocatedGpuBytes: summary.allocatedGpuBytes ?? null,
          adapterDiag: summary.adapterDiag ?? null,
          fusedF16GemvSteps: summary.fusedF16GemvSteps ?? 0,
          hoistedInitSteps: summary.hoistedInitSteps ?? 0,
          hoistedPersistentBytes: summary.hoistedPersistentBytes ?? 0,
          eliminatedTrafficBytes: summary.eliminatedTrafficBytes ?? 0
        }
      });
      return finalStats;
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      this.cachedProcessedIds = [];
      this.cachedRunnerRef = null;
      const isDeviceLoss = /BufferAsyncError|map_async failed|device.*lost|OutOfMemory/i.test(message);
      if (isDeviceLoss) {
        try {
          this.runner?.free?.();
        } catch {
          // Ignore double-free on lost device cleanup
        }
        this.runner = null;
        this.patchState({
          status: 'error',
          detail: 'WebGPU device lost — send again to reload automatically from cache',
          error: message
        });
      } else {
        this.patchState({ status: 'ready', detail: baseReadyDetail, error: message });
      }
      this.reportDiagnostics('generation_error', {
        modelId,
        elapsedMs: Math.round(performance.now() - startMs),
        promptTokens: diagPromptTokens,
        prefillSteps: diagPrefillSteps,
        reusedPrefixTokens: diagReusedPrefixTokens,
        decodeSteps: diagDecodeSteps,
        deviceLostInvalidated: isDeviceLoss,
        error: message
      });
      throw err;
    } finally {
      if (this.activeAbortController === controller) {
        this.activeAbortController = null;
      }
      if (this.snapshot.status === 'generating') {
        this.patchState({ status: 'ready', detail: baseReadyDetail });
      }
    }
  }

  /** Delete a locally cached OPFS `.sdz` model from browser storage. */
  async clearCachedModel(modelId?: string): Promise<boolean> {
    const target = (modelId || this.snapshot.resolvedModelId || this.snapshot.modelId || '').trim();
    if (!target) {
      return false;
    }
    const dir = await this.getOpfsCacheDir(false);
    if (!dir) {
      return false;
    }
    const key = this.sanitizeOpfsKey(target);
    let removed = false;
    for (const suffix of ['.sdz', '.meta.json']) {
      try {
        await dir.removeEntry(`${key}${suffix}`);
        removed = true;
      } catch {
        // Ignore missing entries.
      }
    }
    if (this.snapshot.resolvedModelId === target || this.snapshot.modelId === target) {
      this.loadedFromOpfsCache = false;
      this.patchState({ cachedLocally: false });
    }
    return removed;
  }

  private sanitizeOpfsKey(modelId: string): string {
    return modelId.replace(/[^a-zA-Z0-9._-]+/g, '_').replace(/^_+|_+$/g, '').slice(0, 120) || 'model';
  }

  private async getOpfsCacheDir(create: boolean): Promise<OpfsDirectoryHandle | null> {
    try {
      if (this.wasmModuleLoader || typeof navigator === 'undefined') {
        return null;
      }
      const storage = (navigator as Navigator & {
        storage?: { getDirectory?: () => Promise<OpfsDirectoryHandle> };
      }).storage;
      if (!storage || typeof storage.getDirectory !== 'function') {
        return null;
      }
      const root = await storage.getDirectory();
      return await root.getDirectoryHandle('kompile-webgpu-models', { create });
    } catch {
      return null;
    }
  }

  private async tryOpenCachedOpfsFile(
    readyModelId: string,
    expectedLen: number,
    expectedEtag: string | null,
    expectedLastModified: string | null
  ): Promise<File | null> {
    const dir = await this.getOpfsCacheDir(false);
    if (!dir) {
      return null;
    }
    const key = this.sanitizeOpfsKey(readyModelId);
    try {
      const metaHandle = await dir.getFileHandle(`${key}.meta.json`, { create: false });
      const metaFile = await metaHandle.getFile();
      const meta = JSON.parse(await metaFile.text()) as OpfsCacheMeta;
      if (!meta || !meta.complete || meta.totalLen <= 0) {
        return null;
      }
      if (expectedLen > 0 && meta.totalLen !== expectedLen) {
        return null;
      }
      if (expectedEtag && meta.etag && meta.etag !== expectedEtag) {
        return null;
      }
      if (!expectedEtag && expectedLastModified && meta.lastModified && meta.lastModified !== expectedLastModified) {
        return null;
      }
      const dataHandle = await dir.getFileHandle(`${key}.sdz`, { create: false });
      const file = await dataHandle.getFile();
      if (file.size !== meta.totalLen) {
        return null;
      }
      return file;
    } catch {
      return null;
    }
  }

  private async fetchRangeWithRetry(
    modelUrl: string,
    readyModelId: string,
    offset: number,
    length: number,
    totalLen: number
  ): Promise<Uint8Array> {
    const end = offset + length - 1;
    let lastErr: unknown = null;
    for (let attempt = 0; attempt < 3; attempt++) {
      try {
        const resp = await this.fetchImpl(modelUrl, {
          headers: { Range: `bytes=${offset}-${end}` },
          cache: 'no-store'
        });
        if (resp.status !== 206 && !(resp.status === 200 && offset === 0 && length === totalLen)) {
          throw new Error(`HTTP ${resp.status} reading byte range ${offset}-${end} from ${readyModelId}`);
        }
        return new Uint8Array(await resp.arrayBuffer());
      } catch (err) {
        lastErr = err;
        if (attempt < 2) {
          await new Promise<void>(resolve => setTimeout(resolve, 150 * (attempt + 1)));
        }
      }
    }
    throw lastErr instanceof Error ? lastErr : new Error(String(lastErr));
  }

  private async downloadAndCacheToOpfs(
    modelUrl: string,
    readyModelId: string,
    totalLen: number,
    etag: string | null,
    lastModified: string | null
  ): Promise<File | null> {
    const dir = await this.getOpfsCacheDir(true);
    if (!dir) {
      return null;
    }
    try {
      const storage = (navigator as Navigator & {
        storage?: {
          estimate?: () => Promise<{ quota?: number; usage?: number }>;
          persist?: () => Promise<boolean>;
        };
      }).storage;
      if (storage?.estimate) {
        const est = await storage.estimate();
        const free = (est.quota ?? 0) - (est.usage ?? 0);
        if (est.quota && free < totalLen + 64 * 1024 * 1024) {
          return null;
        }
      }
      if (storage?.persist) {
        void storage.persist().catch(() => false);
      }
    } catch {
      // Best-effort quota check; createWritable() below enforces actual browser quota.
    }

    const key = this.sanitizeOpfsKey(readyModelId);
    const dataName = `${key}.sdz`;
    const metaName = `${key}.meta.json`;
    const totalMb = (totalLen / (1024 * 1024)).toFixed(0);
    const CHUNK_BYTES = 16 * 1024 * 1024;

    try {
      // Invalidate any stale metadata first so an interrupted download can never look complete.
      try {
        await dir.removeEntry(metaName);
      } catch {
        // Ignore if absent.
      }
      const dataHandle = await dir.getFileHandle(dataName, { create: true });
      const writable = await dataHandle.createWritable();
      try {
        let written = 0;
        let lastPct = -1;
        while (written < totalLen) {
          const chunkLen = Math.min(CHUNK_BYTES, totalLen - written);
          const chunk = await this.fetchRangeWithRetry(modelUrl, readyModelId, written, chunkLen, totalLen);
          await writable.write(chunk);
          written += chunk.byteLength;
          const pct = Math.floor((written * 100) / totalLen);
          if (pct !== lastPct) {
            lastPct = pct;
            const curMb = (written / (1024 * 1024)).toFixed(0);
            this.patchState({
              progress: 15 + Math.round(pct * 0.52),
              detail: `Downloading & caching ${readyModelId} to browser storage (${curMb} / ${totalMb} MB)…`
            });
          }
        }
        await writable.close();
      } catch (err) {
        try {
          await writable.abort?.();
        } catch {
          // Ignore abort errors.
        }
        try {
          await dir.removeEntry(dataName);
        } catch {
          // Ignore cleanup errors.
        }
        throw err;
      }

      const file = await dataHandle.getFile();
      if (file.size !== totalLen) {
        try {
          await dir.removeEntry(dataName);
        } catch {
          // Ignore cleanup errors.
        }
        return null;
      }

      const metaHandle = await dir.getFileHandle(metaName, { create: true });
      const metaWritable = await metaHandle.createWritable();
      const meta: OpfsCacheMeta = {
        modelId: readyModelId,
        totalLen,
        etag,
        lastModified,
        complete: true,
        cachedAt: Date.now()
      };
      await metaWritable.write(JSON.stringify(meta));
      await metaWritable.close();
      return file;
    } catch {
      // Fall back transparently to direct HTTP Range streaming if OPFS write/quota fails.
      return null;
    }
  }

  private async openRunnerFromUrl(
    mod: SdxWasmModule,
    modelUrl: string,
    readyModelId: string,
    planEntry: string
  ): Promise<SdxWasmRunnerHandle> {
    this.loadedFromOpfsCache = false;
    // Prefer bounded OPFS local SSD cache + Range streaming (<= 16 MiB peak RAM) so multi-GB .sdz
    // models download once and reload in ~2-3s from local browser storage with 0 network traffic.
    if (typeof mod.SdxWebRunner.from_sdz_range_reader === 'function') {
      let totalLen = 0;
      let supportsRanges = false;
      let etag: string | null = null;
      let lastModified: string | null = null;
      try {
        const head = await this.fetchImpl(modelUrl, { method: 'HEAD', cache: 'no-store' });
        if (head.ok) {
          totalLen = Number(head.headers.get('content-length') || '0');
          etag = head.headers.get('etag');
          lastModified = head.headers.get('last-modified');
          const acceptRanges = (head.headers.get('accept-ranges') || '').toLowerCase();
          supportsRanges = totalLen > 0 && (!acceptRanges || acceptRanges.includes('bytes'));
        }
      } catch {
        supportsRanges = false;
      }

      // 1. Check local OPFS browser cache (also supports offline reload when HEAD fails).
      let cachedFile = await this.tryOpenCachedOpfsFile(readyModelId, totalLen, etag, lastModified);
      let progressBase = 15;
      let progressSpan = 78;

      // 2. On cache miss, download once sequentially into OPFS so future reloads are instant.
      if (!cachedFile && supportsRanges && totalLen > 0) {
        cachedFile = await this.downloadAndCacheToOpfs(modelUrl, readyModelId, totalLen, etag, lastModified);
        if (cachedFile) {
          progressBase = 68;
          progressSpan = 25;
        }
      }

      if (cachedFile && cachedFile.size > 0) {
        this.loadedFromOpfsCache = true;
        const mb = (cachedFile.size / (1024 * 1024)).toFixed(0);
        this.patchState({
          progress: progressBase,
          detail: `Loading cached ${readyModelId} (${mb} MB) from browser storage…`
        });
        const localFile = cachedFile;
        const readLocalSlice = async (offset: number, length: number): Promise<Uint8Array> => {
          const buf = await localFile.slice(offset, offset + length).arrayBuffer();
          return new Uint8Array(buf);
        };
        return mod.SdxWebRunner.from_sdz_range_reader(
          localFile.size,
          readLocalSlice,
          planEntry,
          (pct: number, detail: string) => {
            const mapped = progressBase + Math.round(Math.max(0, Math.min(100, pct)) * (progressSpan / 100));
            this.patchState({
              progress: mapped,
              detail: detail || `Loading cached ${readyModelId} (${pct}%)…`
            });
          }
        );
      }

      if (supportsRanges && totalLen > 0) {
        const mb = (totalLen / (1024 * 1024)).toFixed(0);
        this.patchState({ progress: 15, detail: `Streaming ${readyModelId} (${mb} MB) into WebGPU…` });
        const readRange = (offset: number, length: number): Promise<Uint8Array> =>
          this.fetchRangeWithRetry(modelUrl, readyModelId, offset, length, totalLen);
        return mod.SdxWebRunner.from_sdz_range_reader(
          totalLen,
          readRange,
          planEntry,
          (pct: number, detail: string) => {
            const mapped = 15 + Math.round(Math.max(0, Math.min(100, pct)) * 0.78);
            this.patchState({ progress: mapped, detail: detail || `Streaming ${readyModelId} (${pct}%)…` });
          }
        );
      }
    }

    this.patchState({ progress: 15, detail: `Fetching ${readyModelId} (.sdz)…` });
    const sdzBytes = await this.fetchBytesWithProgress(modelUrl, pct => {
      const mapped = 15 + Math.round(pct * 0.65);
      this.patchState({ progress: mapped, detail: `Downloading ${readyModelId} (${pct}%)…` });
    });
    this.patchState({ progress: 85, detail: 'Compiling WebGPU shaders & uploading weights…' });
    return mod.SdxWebRunner.from_sdz_bytes(sdzBytes, planEntry);
  }

  private async ensureModelPrepared(modelId: string): Promise<string> {
    const prepareUrl = `${WEB_RUNNER_BASE}/prepare`;
    let res: Response;
    try {
      res = await this.fetchImpl(prepareUrl, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ modelId })
      });
    } catch {
      return modelId;
    }

    const rawText = await res.text();
    let payload: BrowserWebGpuPrepareSnapshot | null = null;
    if (rawText && rawText.trim().startsWith('{')) {
      try {
        payload = JSON.parse(rawText) as BrowserWebGpuPrepareSnapshot;
      } catch {
        payload = null;
      }
    }

    if (!res.ok) {
      if (payload?.error || payload?.message) {
        throw new Error(payload.error || payload.message || `HTTP ${res.status} preparing ${modelId}`);
      }
      if (res.status === 404 || res.status === 405) {
        return modelId;
      }
      throw new Error(`HTTP ${res.status} preparing ${modelId}`);
    }

    if (!payload) {
      return modelId;
    }
    const status = (payload.status || '').toLowerCase();
    if (status === 'ready' || payload.alreadyReady) {
      return (payload.readyModelId || modelId).trim();
    }
    if (status === 'error') {
      throw new Error(payload.error || payload.message || `Failed to compile ${modelId} to WebGPU/WASM`);
    }
    if (!payload.jobId) {
      return (payload.readyModelId || modelId).trim();
    }

    return this.awaitPrepareStream(modelId, payload);
  }

  private awaitPrepareStream(modelId: string, initial: BrowserWebGpuPrepareSnapshot): Promise<string> {
    const jobId = initial.jobId || '';
    const defaultReadyId = (initial.readyModelId || modelId).trim();
    this.activePrepareJobId = jobId;
    this.patchState({
      status: 'compiling',
      modelId,
      resolvedModelId: defaultReadyId,
      compileJobId: jobId,
      compileStage: initial.stage || 'queued',
      progress: initial.progress ?? 4,
      detail: this.formatCompileDetail(initial),
      error: null
    });

    const streamUrl = `${WEB_RUNNER_BASE}/prepare/${encodeURIComponent(jobId)}/stream`;
    return new Promise<string>((resolve, reject) => {
      let settled = false;
      const cleanup = () => {
        if (this.activePrepareSource) {
          try {
            this.activePrepareSource.close();
          } catch {
            // Ignore close error
          }
          this.activePrepareSource = null;
        }
        this.activePrepareJobId = null;
        this.activePrepareReject = null;
      };
      const finishResolve = (readyId: string) => {
        if (settled) return;
        settled = true;
        cleanup();
        resolve(readyId);
      };
      const finishReject = (err: Error) => {
        if (settled) return;
        settled = true;
        cleanup();
        reject(err);
      };

      this.activePrepareReject = finishReject;

      let source: EventSource;
      try {
        source = this.eventSourceFactory(streamUrl);
      } catch (err) {
        finishReject(err instanceof Error ? err : new Error(String(err)));
        return;
      }
      this.activePrepareSource = source;

      const parseEvent = (ev: Event): BrowserWebGpuPrepareSnapshot | null => {
        const msgEvent = ev as MessageEvent;
        if (!msgEvent || typeof msgEvent.data !== 'string') {
          return null;
        }
        try {
          return JSON.parse(msgEvent.data) as BrowserWebGpuPrepareSnapshot;
        } catch {
          return null;
        }
      };

      source.addEventListener('progress', (ev: Event) => {
        const snap = parseEvent(ev);
        if (!snap || settled) return;
        this.patchState({
          status: 'compiling',
          modelId,
          resolvedModelId: (snap.readyModelId || defaultReadyId).trim(),
          compileJobId: jobId,
          compileStage: snap.stage || this.snapshot.compileStage || 'compiling',
          progress: snap.progress ?? this.snapshot.progress,
          detail: this.formatCompileDetail(snap),
          error: null
        });
      });

      source.addEventListener('done', (ev: Event) => {
        const snap = parseEvent(ev);
        const readyId = (snap?.readyModelId || defaultReadyId).trim();
        this.patchState({
          status: 'compiling',
          modelId,
          resolvedModelId: readyId,
          compileStage: 'ready',
          progress: 100,
          detail: snap?.message || 'WebGPU/WASM compilation complete — loading into browser…',
          error: null
        });
        finishResolve(readyId);
      });

      source.addEventListener('cancelled', () => {
        finishReject(new Error('WebGPU/WASM compilation cancelled'));
      });

      source.addEventListener('error', (ev: Event) => {
        const snap = parseEvent(ev);
        if (snap && (snap.error || snap.message)) {
          finishReject(new Error(snap.error || snap.message || 'WebGPU/WASM compilation failed'));
          return;
        }
        // Transport-level EventSource error: poll job snapshot once to distinguish real failure from transient close.
        if (settled) return;
        const pollUrl = `${WEB_RUNNER_BASE}/prepare/${encodeURIComponent(jobId)}`;
        void Promise.resolve(this.fetchImpl(pollUrl))
          .then(async r => (r.ok ? ((await r.json()) as BrowserWebGpuPrepareSnapshot) : null))
          .then(snap2 => {
            if (settled) return;
            const st = (snap2?.status || '').toLowerCase();
            if (st === 'ready') {
              finishResolve((snap2?.readyModelId || defaultReadyId).trim());
            } else if (st === 'cancelled') {
              finishReject(new Error('WebGPU/WASM compilation cancelled'));
            } else if (st === 'error') {
              finishReject(new Error(snap2?.error || snap2?.message || 'WebGPU/WASM compilation failed'));
            } else {
              finishReject(new Error('Lost connection to WebGPU/WASM compiler stream'));
            }
          })
          .catch(() => {
            finishReject(new Error('Lost connection to WebGPU/WASM compiler stream'));
          });
      });
    });
  }

  private formatCompileDetail(snap: BrowserWebGpuPrepareSnapshot): string {
    const pct = typeof snap.progress === 'number' ? Math.max(0, Math.min(100, Math.round(snap.progress))) : 0;
    const msg = (snap.message || '').trim();
    if (msg) {
      return `Compiling to WebGPU/WASM (${pct}%) · ${msg}`;
    }
    const stage = (snap.stage || 'compiling').replace(/_/g, ' ');
    return `Compiling to WebGPU/WASM (${pct}%) · ${stage}…`;
  }

  private async loadTokenizerForModel(
    mod: SdxWasmModule,
    runner: SdxWasmRunnerHandle,
    modelId: string | null,
    fallbackModelId: string | null = null
  ): Promise<SdxWasmTokenizerHandle | null> {
    if (!mod.SdxWebTokenizer) {
      return null;
    }
    let entries: string[] = [];
    try {
      entries = JSON.parse(runner.list_entries_json()) as string[];
    } catch {
      entries = [];
    }

    const candidateModelIds: string[] = [];
    if (modelId) candidateModelIds.push(modelId);
    if (fallbackModelId && fallbackModelId !== modelId) candidateModelIds.push(fallbackModelId);

    const readText = async (fileName: string): Promise<string | null> => {
      const exact = entries.find(e => e === fileName || e.endsWith(`/${fileName}`));
      if (exact) {
        try {
          return runner.read_entry_text(exact);
        } catch {
          // Fall through to companion HTTP fetch
        }
      }
      for (const cid of candidateModelIds) {
        try {
          const url = `${WEB_RUNNER_BASE}/companion?modelId=${encodeURIComponent(cid)}&file=${encodeURIComponent(fileName)}`;
          const res = await this.fetchImpl(url);
          if (res.ok) {
            return await res.text();
          }
        } catch {
          // Try next candidate
        }
      }
      return null;
    };

    const tokenizerJson = await readText('tokenizer.json');
    if (!tokenizerJson) {
      return null;
    }
    const tokenizerConfigJson = await readText('tokenizer_config.json');
    const generationConfigJson = await readText('generation_config.json');
    return new mod.SdxWebTokenizer(tokenizerJson, tokenizerConfigJson, generationConfigJson);
  }

  private async fetchBytesWithProgress(url: string, onPct: (pct: number) => void): Promise<Uint8Array> {
    const res = await this.fetchImpl(url);
    if (!res.ok) {
      throw new Error(`HTTP ${res.status} fetching model ${url}`);
    }
    const total = Number(res.headers.get('content-length') || 0);
    if (!res.body || !total) {
      const buf = new Uint8Array(await res.arrayBuffer());
      onPct(100);
      return buf;
    }
    const reader = res.body.getReader();
    const out = new Uint8Array(total);
    let offset = 0;
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (value) {
        const end = Math.min(offset + value.byteLength, total);
        out.set(value.subarray(0, end - offset), offset);
        offset = end;
        onPct(Math.min(100, Math.round((offset / total) * 100)));
      }
    }
    return offset === total ? out : out.subarray(0, offset);
  }

  private analyzeLlmPlan(summary: BrowserWebGpuPlanSummary): {
    tokenInputIdx: number;
    tokenInputIsI64: boolean;
    fixedSeqLen: number;
    maxKvLen: number;
    posInputs: Array<{ idx: number; isI64: boolean; elemCount: number }>;
    seqLenInputs: Array<{ idx: number; isI64: boolean }>;
    maskInputIdx: number;
    maskInputIsI64: boolean;
    causalMaskInput: { idx: number; totalLen: number } | null;
    resettableStateInputs: Array<{ idx: number; byteSize: number }>;
    logitsOutputIdx: number;
    kvPairs: Array<{ inIdx: number; outIdx: number }>;
  } {
    let tokenInputIdx = -1;
    let maskInputIdx = -1;
    let causalMaskInput: { idx: number; totalLen: number } | null = null;
    const posInputIndices: number[] = [];
    const seqLenInputIndices: number[] = [];
    const resettableStateInputs: Array<{ idx: number; byteSize: number }> = [];

    summary.inputs.forEach((inp, idx) => {
      const n = (inp.name || '').toLowerCase();
      const dt = (inp.dtype || '').toUpperCase();
      if (n.includes('input_ids') || n.includes('token_ids') || n === 'tokens' || n === 'ids') {
        tokenInputIdx = idx;
      } else if (
        n.includes('actual_sequence_length') ||
        n.includes('actual_seq_len') ||
        n === 'seq_len' ||
        n === 'sequence_length'
      ) {
        seqLenInputIndices.push(idx);
      } else if (n.includes('position') || n === 'pos' || n === 'step') {
        posInputIndices.push(idx);
      } else if (n.includes('causal_mask') && (dt.includes('FLOAT') || dt.includes('F32'))) {
        const totalLen = Math.max(1, Math.floor(inp.byteSize / 4));
        causalMaskInput = { idx, totalLen };
      } else if (n.includes('attention_mask') || n === 'mask') {
        maskInputIdx = idx;
      } else if (
        n.includes('past_key_values') ||
        n.includes('past_conv_state') ||
        n.includes('past_gdn_state') ||
        n.includes('recurrent_state')
      ) {
        resettableStateInputs.push({ idx, byteSize: inp.byteSize });
      }
    });

    if (tokenInputIdx < 0) {
      tokenInputIdx = summary.inputs.findIndex(inp => {
        const dt = (inp.dtype || '').toUpperCase();
        return dt.includes('INT64') || dt.includes('I64') || dt.includes('INT32') || dt.includes('I32');
      });
    }
    if (tokenInputIdx < 0 && summary.inputs.length > 0) {
      tokenInputIdx = 0;
    }

    let logitsOutputIdx = summary.outputs.findIndex(out =>
      (out.name || '').toLowerCase().includes('logits_last')
    );
    if (logitsOutputIdx < 0) {
      logitsOutputIdx = summary.outputs.findIndex(out => (out.name || '').toLowerCase().includes('logit'));
    }
    if (logitsOutputIdx < 0 && summary.outputs.length > 0) {
      logitsOutputIdx = 0;
    }

    const kvPairs: Array<{ inIdx: number; outIdx: number }> = [];
    summary.inputs.forEach((inp, inIdx) => {
      const n = (inp.name || '').toLowerCase();
      if (!n.includes('past') && !n.includes('kv_in') && !n.includes('cache_in')) {
        return;
      }
      const candidates: string[] = [
        n
          .replace('past_key_values', 'present')
          .replace('past', 'present')
          .replace('kv_in', 'kv_out')
          .replace('cache_in', 'cache_out')
      ];
      // LFM2 / hybrid recurrent conv & GDN state conventions:
      //   past_conv_state.<N> -> conv_state_out_<N>
      //   past_gdn_state.<N>  -> gdn_state_out_<N>
      const convMatch = n.match(/^past_conv_state[._](\d+)$/);
      if (convMatch) {
        candidates.push(`conv_state_out_${convMatch[1]}`, `conv_state_out.${convMatch[1]}`);
      }
      const gdnMatch = n.match(/^past_gdn_state[._](\d+)$/);
      if (gdnMatch) {
        candidates.push(`gdn_state_out_${gdnMatch[1]}`, `gdn_state_out.${gdnMatch[1]}`);
      }
      const outIdx = summary.outputs.findIndex(o => {
        const on = (o.name || '').toLowerCase();
        return candidates.includes(on) && o.byteSize === inp.byteSize && o.byteSize > 0;
      });
      if (outIdx >= 0) {
        kvPairs.push({ inIdx, outIdx });
      }
    });

    const isI64 = (idx: number): boolean => {
      if (idx < 0) return false;
      const dt = (summary.inputs[idx]?.dtype || '').toUpperCase();
      return dt.includes('INT64') || dt.includes('I64') || dt.includes('LONG');
    };

    const elemCountOf = (idx: number): number => {
      const inp = summary.inputs[idx];
      if (!inp) return 1;
      const elemBytes = isI64(idx) ? 8 : 4;
      if (inp.shape && inp.shape.length > 0) {
        return Math.max(1, inp.shape.reduce((a, b) => a * Math.max(1, b), 1));
      }
      return Math.max(1, Math.floor(inp.byteSize / elemBytes));
    };

    const fixedSeqLen = tokenInputIdx >= 0 ? elemCountOf(tokenInputIdx) : 1;
    let maxKvLen = 0;
    if (causalMaskInput && (causalMaskInput as { idx: number; totalLen: number }).totalLen > fixedSeqLen) {
      maxKvLen = (causalMaskInput as { idx: number; totalLen: number }).totalLen - fixedSeqLen;
    }

    return {
      tokenInputIdx,
      tokenInputIsI64: isI64(tokenInputIdx),
      fixedSeqLen,
      maxKvLen,
      posInputs: posInputIndices.map(idx => ({
        idx,
        isI64: isI64(idx),
        elemCount: elemCountOf(idx)
      })),
      seqLenInputs: seqLenInputIndices.map(idx => ({
        idx,
        isI64: isI64(idx)
      })),
      maskInputIdx,
      maskInputIsI64: isI64(maskInputIdx),
      causalMaskInput,
      resettableStateInputs,
      logitsOutputIdx,
      kvPairs
    };
  }

  private windowTokens(tokens: number[], fixedLen: number): number[] {
    if (tokens.length >= fixedLen) {
      return tokens.slice(tokens.length - fixedLen);
    }
    const padded = new Array<number>(fixedLen).fill(0);
    for (let i = 0; i < tokens.length; i++) {
      padded[i] = tokens[i];
    }
    return padded;
  }

  private writeStepInputs(
    runner: SdxWasmRunnerHandle,
    binding: ReturnType<BrowserWebGpuChatService['analyzeLlmPlan']>,
    tokens: number[],
    basePos: number
  ): void {
    const tokenArr = new Int32Array(tokens);
    if (binding.tokenInputIsI64) {
      runner.write_input_by_index_i64_from_i32(binding.tokenInputIdx, tokenArr);
    } else {
      runner.write_input_by_index_i32(binding.tokenInputIdx, tokenArr);
    }
    for (const seqLen of binding.seqLenInputs) {
      const seqArr = new Int32Array([tokens.length]);
      if (seqLen.isI64) {
        runner.write_input_by_index_i64_from_i32(seqLen.idx, seqArr);
      } else {
        runner.write_input_by_index_i32(seqLen.idx, seqArr);
      }
    }
    for (const pos of binding.posInputs) {
      const count = Math.min(tokens.length, pos.elemCount);
      const posArr = new Int32Array(count);
      for (let i = 0; i < count; i++) {
        posArr[i] = basePos + i;
      }
      if (pos.isI64) {
        runner.write_input_by_index_i64_from_i32(pos.idx, posArr);
      } else {
        runner.write_input_by_index_i32(pos.idx, posArr);
      }
    }
    if (binding.causalMaskInput) {
      // Static KV causal mask [1, 1, 1, maxKvLen + 1]:
      // 0.0 for valid cached positions [0..basePos], -65504.0 (ModelIOConfig.MASK_FILL) for unused slots.
      const totalLen = binding.causalMaskInput.totalLen;
      const maskF32 = new Float32Array(totalLen);
      maskF32.fill(-65504.0);
      const visibleEnd = Math.min(totalLen - 1, Math.max(0, basePos));
      for (let i = 0; i <= visibleEnd; i++) {
        maskF32[i] = 0.0;
      }
      runner.write_input_by_index_f32(binding.causalMaskInput.idx, maskF32);
    }
    if (binding.maskInputIdx >= 0) {
      const maskArr = new Int32Array(tokens.length).fill(1);
      if (binding.maskInputIsI64) {
        runner.write_input_by_index_i64_from_i32(binding.maskInputIdx, maskArr);
      } else {
        runner.write_input_by_index_i32(binding.maskInputIdx, maskArr);
      }
    }
  }

  private async loopbackKvCache(
    runner: SdxWasmRunnerHandle,
    binding: ReturnType<BrowserWebGpuChatService['analyzeLlmPlan']>
  ): Promise<void> {
    for (const pair of binding.kvPairs) {
      const bytes = await runner.read_output_by_index_bytes(pair.outIdx);
      runner.write_input_by_index_bytes(pair.inIdx, bytes);
    }
  }

  private fillSampleInputs(runner: SdxWasmRunnerHandle, summary: BrowserWebGpuPlanSummary): void {
    summary.inputs.forEach((inp, idx) => {
      const dt = (inp.dtype || '').toUpperCase();
      if (dt.includes('F32') || dt.includes('FLOAT')) {
        const count = Math.max(1, Math.floor(inp.byteSize / 4));
        const vals = new Float32Array(count);
        for (let i = 0; i < count; i++) {
          vals[i] = ((i % 7) - 3) * 0.25;
        }
        runner.write_input_by_index_f32(idx, vals);
      } else {
        runner.write_input_by_index_bytes(idx, new Uint8Array(Math.max(4, inp.byteSize)));
      }
    });
  }
}

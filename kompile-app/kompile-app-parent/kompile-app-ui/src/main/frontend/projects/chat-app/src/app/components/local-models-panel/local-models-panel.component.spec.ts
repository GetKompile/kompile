/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { HttpClientTestingModule, HttpTestingController } from '@angular/common/http/testing';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { LocalModelsPanelComponent } from './local-models-panel.component';

describe('LocalModelsPanelComponent', () => {
  let fixture: ComponentFixture<LocalModelsPanelComponent>;
  let component: LocalModelsPanelComponent;
  let http: HttpTestingController;

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [LocalModelsPanelComponent, HttpClientTestingModule, NoopAnimationsModule]
    }).compileComponents();

    fixture = TestBed.createComponent(LocalModelsPanelComponent);
    component = fixture.componentInstance;
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => {
    http.verify();
  });

  function flushInitial(overrides?: {
    runningServers?: any[];
    models?: any[];
    runtimeConfig?: any;
    diagnostics?: any;
    starts?: any[];
  }): void {
    fixture.detectChanges();
    http.expectOne('/api/agents/chat/sources/local-models/status').flush({
      ok: true,
      hostPlatform: 'linux-x86_64',
      detectedBackend: 'cuda-12.9',
      effectiveBackend: 'cuda-12.9',
      localRuntimeInstalled: true,
      modelServingInstalled: true,
      stagingHealthy: false,
      runningServers: overrides?.runningServers ?? [],
      runtimeConfig: overrides?.runtimeConfig ?? {
        defaults: {
          maxStreams: 4,
          idleUnloadMinutes: 30,
          maxResidentServers: 1
        }
      }
    });
    http.expectOne('/api/agents/chat/sources/local-models/list').flush({
      ok: true,
      count: (overrides?.models ?? []).length,
      models: overrides?.models ?? []
    });
    http.expectOne('/api/agents/chat/sources/local-models/diagnostics').flush({
      ok: true,
      diagnostics: overrides?.diagnostics ?? {
        dspDiagnostics: '',
        dspDiagnosticsLevel: 'full',
        servingLogLevel: 'WARN',
        opTiming: false,
        tritonVerbose: false,
        debug: false,
        verbose: false,
        javacppLoggerDebug: false
      },
      recentLogs: []
    });
    http.expectOne('/api/agents/chat/sources/local-models/downloads').flush({ ok: true, count: 0, downloads: [] });
    const initialStarts = overrides?.starts ?? [];
    http.expectOne('/api/agents/chat/sources/local-models/starts').flush({ ok: true, count: initialStarts.length, starts: initialStarts });
    fixture.detectChanges();
  }

  it('displays Currently Serving card with multi-stream load, idle countdown, Unload, and Unload All', () => {
    flushInitial({
      runningServers: [
        {
          modelId: 'Qwen/Qwen2.5-7B-Instruct',
          mode: 'local-serving',
          baseUrl: 'http://127.0.0.1:8095',
          pid: 4242,
          continuousBatching: true,
          maxStreams: 4,
          activeStreams: 2,
          queuedStreams: 1,
          idleShutdownMs: 1_800_000,
          idleRemainingMs: 900_000,
          logFile: '/tmp/model-serving-8095.log'
        },
        {
          modelId: 'meta/Llama-3.2-3B',
          mode: 'local-serving-auto',
          baseUrl: 'http://127.0.0.1:8096',
          pid: 4243,
          maxStreams: 1,
          activeStreams: 0,
          idleShutdownMs: 0
        }
      ],
      models: [
        {
          id: 'Qwen/Qwen2.5-7B-Instruct',
          source: 'huggingface-cache',
          sizeBytes: 4_000_000_000,
          serving: true,
          removable: true
        }
      ]
    });

    const card: HTMLElement | null = fixture.nativeElement.querySelector('[data-testid="currently-serving-card"]');
    expect(card).toBeTruthy();
    expect(card?.textContent).toContain('Qwen/Qwen2.5-7B-Instruct');
    expect(card?.textContent).toContain('Multi-stream 2/4 · +1 queued');
    expect(card?.textContent).toContain('Auto-unload in ~15m');
    expect(card?.textContent).toContain('Manual');
    expect(card?.textContent).toContain('Auto (chat)');

    const unloadAllBtn: HTMLButtonElement | null = fixture.nativeElement.querySelector('[data-testid="unload-all-local-models-btn"]');
    expect(unloadAllBtn).toBeTruthy();
    unloadAllBtn!.click();

    const stopAllReq = http.expectOne('/api/agents/chat/sources/local-models/stop-all');
    expect(stopAllReq.request.method).toBe('POST');
    stopAllReq.flush({ ok: true, stoppedCount: 2, message: 'Unloaded 2 local model servers.' });

    // Refreshes status/list/diagnostics/downloads/starts after stop-all
    http.expectOne('/api/agents/chat/sources/local-models/status').flush({ ok: true, runningServers: [] });
    http.expectOne('/api/agents/chat/sources/local-models/list').flush({ ok: true, count: 0, models: [] });
    http.expectOne('/api/agents/chat/sources/local-models/diagnostics').flush({ ok: true, diagnostics: {}, recentLogs: [] });
    http.expectOne('/api/agents/chat/sources/local-models/downloads').flush({ ok: true, count: 0, downloads: [] });
    http.expectOne('/api/agents/chat/sources/local-models/starts').flush({ ok: true, count: 0, starts: [] });
  });

  it('saves concurrency, idle auto-unload, context length, max output tokens, and max resident server policies', () => {
    flushInitial();

    component.localRuntimeKvInput = '32k';
    component.localRuntimeMaxNewTokensInput = '8192';
    component.localRuntimeStreamsInput = '6';
    component.localRuntimeIdleUnloadInput = '15';
    component.localRuntimeMaxResidentInput = '1';
    component.saveLocalRuntimeConfig();

    const cfgReq = http.expectOne('/api/agents/chat/sources/local-models/config');
    expect(cfgReq.request.method).toBe('POST');
    expect(cfgReq.request.body.maxKvCacheLength).toBe('32k');
    expect(cfgReq.request.body.maxNewTokens).toBe('8192');
    expect(cfgReq.request.body.maxStreams).toBe('6');
    expect(cfgReq.request.body.idleUnloadMinutes).toBe('15');
    expect(cfgReq.request.body.maxResidentServers).toBe('1');
    cfgReq.flush({ ok: true, runtimeConfig: { defaults: { maxKvCacheLength: 32768, maxNewTokens: 8192, maxStreams: 6, idleUnloadMinutes: 15, maxResidentServers: 1 } } });

    http.expectOne('/api/agents/chat/sources/local-models/status').flush({ ok: true, runningServers: [] });
    http.expectOne('/api/agents/chat/sources/local-models/list').flush({ ok: true, count: 0, models: [] });
    http.expectOne('/api/agents/chat/sources/local-models/diagnostics').flush({ ok: true, diagnostics: {}, recentLogs: [] });
    http.expectOne('/api/agents/chat/sources/local-models/downloads').flush({ ok: true, count: 0, downloads: [] });
    http.expectOne('/api/agents/chat/sources/local-models/starts').flush({ ok: true, count: 0, starts: [] });
  });

  it('searches HuggingFace, inspects quantizations, and downloads selected quant', () => {
    flushInitial();

    component.hfQuery = 'Qwen3';
    component.searchHuggingFace();
    const searchReq = http.expectOne('/api/agents/chat/sources/local-models/search?ggufOnly=true&limit=20&q=Qwen3');
    searchReq.flush({
      ok: true,
      query: 'Qwen3',
      ggufOnly: true,
      count: 1,
      models: [{ id: 'unsloth/Qwen3-4B-GGUF', downloads: 50000, likes: 120, ggufReady: true, cachedLocally: false }]
    });
    expect(component.hfResults.length).toBe(1);

    component.inspectHuggingFaceRepo('unsloth/Qwen3-4B-GGUF');
    const inspectReq = http.expectOne('/api/agents/chat/sources/local-models/inspect?repository=unsloth/Qwen3-4B-GGUF');
    inspectReq.flush({
      ok: true,
      repository: 'unsloth/Qwen3-4B-GGUF',
      revision: 'main',
      candidates: [
        { path: 'Qwen3-4B-Q4_K_M.gguf', quantization: 'Q4_K_M', format: 'gguf', size: 2_500_000_000, recommended: true }
      ]
    });
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('[data-testid="hf-inspect-panel"]')).toBeTruthy();

    spyOn<any>(component, 'createEventSource').and.returnValue({
      addEventListener: jasmine.createSpy('addEventListener'),
      close: jasmine.createSpy('close')
    });
    component.downloadHuggingFaceModel('unsloth/Qwen3-4B-GGUF', 'Q4_K_M');
    const dlReq = http.expectOne('/api/agents/chat/sources/local-models/downloads');
    expect(dlReq.request.method).toBe('POST');
    expect(dlReq.request.body.quant).toBe('Q4_K_M');
    dlReq.flush({
      ok: true,
      jobId: 'dl-qwen3',
      repository: 'unsloth/Qwen3-4B-GGUF',
      quantization: 'Q4_K_M',
      status: 'downloading',
      active: true,
      bytesDownloaded: 500_000_000,
      totalBytes: 2_500_000_000
    });
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('[data-testid="hf-downloads-panel"]')).toBeTruthy();
  });

  it('opens diagnostics details when openDiagnostics input is true and emits useInChat', () => {
    component.openDiagnostics = true;
    const emitted: string[] = [];
    component.useInChat.subscribe(id => emitted.push(id));

    flushInitial();

    expect(component.localDiagDetailsOpen).toBeTrue();
    const details: HTMLDetailsElement | null = fixture.nativeElement.querySelector('[data-testid="local-diagnostics-details"]');
    expect(details).toBeTruthy();
    expect(details?.open).toBeTrue();

    component.onUseInChat('Qwen/Qwen2.5-7B-Instruct');
    expect(emitted).toEqual(['Qwen/Qwen2.5-7B-Instruct']);
  });

  it('shows logging drift banner and triggers restart for stale running local servers', () => {
    flushInitial({
      runningServers: [{
        modelId: 'LiquidAI/LFM2.5-1.2B-Instruct-GGUF',
        pid: 4242,
        host: '127.0.0.1',
        port: 8095,
        baseUrl: 'http://127.0.0.1:8095',
        mode: 'local-serving',
        activeDiagnosticsSignature: 'diag=off',
        diagnosticsDrift: true
      }]
    });
    if (component.localModelsStatus) {
      component.localModelsStatus.hasDiagnosticsDrift = true;
    }
    fixture.detectChanges();

    const banner = fixture.nativeElement.querySelector('[data-testid="local-diagnostics-drift-banner"]');
    expect(banner).toBeTruthy();
    expect(banner.textContent).toContain('Restart required');
    expect(banner.textContent).toContain('LiquidAI/LFM2.5-1.2B-Instruct-GGUF');

    component.restartLocalModels();
    const restartReq = http.expectOne('/api/agents/chat/sources/local-models/starts');
    expect(restartReq.request.method).toBe('POST');
    expect(restartReq.request.body).toEqual({
      modelId: undefined,
      port: undefined,
      viaStaging: false,
      restart: true
    });
    restartReq.flush({
      ok: true,
      jobId: 'start-restart-1',
      modelId: '__all__',
      action: 'restart',
      status: 'completed',
      phase: 'ready',
      active: false,
      message: 'Restarted 1 server.'
    });

    http.expectOne('/api/agents/chat/sources/local-models/status').flush({
      ok: true,
      hasDiagnosticsDrift: false,
      runningServers: []
    });
    http.expectOne('/api/agents/chat/sources/local-models/list').flush({ ok: true, count: 0, models: [] });
    http.expectOne('/api/agents/chat/sources/local-models/diagnostics').flush({ ok: true, diagnostics: {}, recentLogs: [] });
    http.expectOne('/api/agents/chat/sources/local-models/downloads').flush({ ok: true, count: 0, downloads: [] });
    http.expectOne('/api/agents/chat/sources/local-models/starts').flush({ ok: true, count: 0, starts: [] });
    expect(component.staleLoggingServers.length).toBe(0);
  });

  it('displays live HuggingFace download progress via SSE, guards stale shard totals, and supports cancel', () => {
    flushInitial();
    component.hfResults = [{
      id: 'Qwen/Qwen2.5-1.5B-Instruct-GGUF',
      downloads: 90000,
      likes: 300,
      ggufReady: true,
      cachedLocally: false
    }];

    const listeners: Record<string, Array<(evt: any) => void>> = {};
    const fakeEs = {
      addEventListener: jasmine.createSpy('addEventListener').and.callFake((name: string, cb: (evt: any) => void) => {
        (listeners[name] = listeners[name] || []).push(cb);
      }),
      close: jasmine.createSpy('close')
    } as unknown as EventSource;
    spyOn<any>(component, 'createEventSource').and.returnValue(fakeEs);

    component.downloadHuggingFaceModel('Qwen/Qwen2.5-1.5B-Instruct-GGUF');
    const startReq = http.expectOne('/api/agents/chat/sources/local-models/downloads');
    startReq.flush({
      ok: true,
      jobId: 'dl-abc123456789',
      repository: 'Qwen/Qwen2.5-1.5B-Instruct-GGUF',
      status: 'resolving',
      phase: 'resolving',
      active: true,
      bytesDownloaded: 0,
      message: 'Resolving repository files…'
    });
    fixture.detectChanges();

    const panel = fixture.nativeElement.querySelector('[data-testid="hf-downloads-panel"]');
    expect(panel).toBeTruthy();
    expect(fixture.nativeElement.querySelector('[data-testid="hf-row-progress"]')).toBeTruthy();

    listeners['progress'].forEach(cb => cb({
      data: JSON.stringify({
        ok: true,
        jobId: 'dl-abc123456789',
        repository: 'Qwen/Qwen2.5-1.5B-Instruct-GGUF',
        status: 'downloading',
        phase: 'downloading',
        active: true,
        fileName: 'qwen2.5-1.5b-instruct-q4_k_m.gguf',
        bytesDownloaded: 250 * 1024 * 1024,
        totalBytes: 500 * 1024 * 1024,
        fileIndex: 1,
        totalFiles: 2,
        percent: 50.0,
        bytesPerSecond: 25 * 1024 * 1024,
        message: 'Downloading qwen2.5-1.5b-instruct-q4_k_m.gguf'
      })
    }));
    fixture.detectChanges();

    expect(fixture.nativeElement.querySelector('[data-testid="hf-download-percent"]')?.textContent).toContain('50%');
    const metaEl = fixture.nativeElement.querySelector('[data-testid="hf-download-meta"]');
    expect(metaEl?.textContent).toContain('250 MB / 500 MB');
    expect(metaEl?.textContent).toContain('25 MB/s');

    component.cancelHuggingFaceDownload('dl-abc123456789');
    const cancelReq = http.expectOne('/api/agents/chat/sources/local-models/downloads/dl-abc123456789/cancel');
    cancelReq.flush({
      ok: true,
      jobId: 'dl-abc123456789',
      repository: 'Qwen/Qwen2.5-1.5B-Instruct-GGUF',
      status: 'cancelled',
      active: false,
      message: 'Download cancelled'
    });
    fixture.detectChanges();
    expect(component.isRepoDownloading('Qwen/Qwen2.5-1.5B-Instruct-GGUF')).toBeFalse();

    // Guard stale totalBytes < bytesDownloaded on sharded download
    component.hfDownloads = [{
      ok: true,
      jobId: 'dl-sharded-1',
      repository: 'unsloth/Qwen4-35B-A3B-MLX-4bit',
      status: 'downloading',
      phase: 'downloading',
      active: true,
      fileName: 'model-00001-of-00007.safetensors',
      fileBytesDownloaded: 500 * 1024 * 1024,
      fileTotalBytes: 2000 * 1024 * 1024,
      bytesDownloaded: 500 * 1024 * 1024,
      totalBytes: 19.6 * 1024 * 1024,
      fileIndex: 1,
      totalFiles: 7,
      percent: 100
    }];
    fixture.detectChanges();
    expect(component.hasValidTotalBytes(component.visibleHfDownloads[0])).toBeFalse();
    expect(fixture.nativeElement.querySelector('[data-testid="hf-download-shard-bar"]')).toBeTruthy();
  });

  it('presents sharded safetensors with shard details and companion GGUF repo link', () => {
    flushInitial();
    component.inspectHuggingFaceRepo('unsloth/Qwen3.8-Flash-Next');
    const inspectReq = http.expectOne(
      '/api/agents/chat/sources/local-models/inspect?repository=unsloth/Qwen3.8-Flash-Next'
    );
    inspectReq.flush({
      ok: true,
      repository: 'unsloth/Qwen3.8-Flash-Next',
      revision: '85e350e2',
      companionGgufRepo: 'unsloth/Qwen3.8-Flash-Next-GGUF',
      candidateCount: 1,
      candidates: [
        {
          candidateId: 'unsloth/Qwen3.8-Flash-Next@85e350e2::model-00001-of-00003.safetensors',
          path: 'model-00001-of-00003.safetensors',
          displayPath: 'model-00001-of-00003.safetensors … model-00003-of-00003.safetensors',
          size: 360 * 1024 * 1024 * 1024,
          weightsSize: 360 * 1024 * 1024 * 1024,
          format: 'safetensors',
          quantization: 'unquantized',
          shardCount: 3,
          declaredShardTotal: 3,
          recommended: true,
          shards: [
            { index: 1, total: 3, path: 'model-00001-of-00003.safetensors', size: 120 * 1024 * 1024 * 1024 },
            { index: 2, total: 3, path: 'model-00002-of-00003.safetensors', size: 120 * 1024 * 1024 * 1024 },
            { index: 3, total: 3, path: 'model-00003-of-00003.safetensors', size: 120 * 1024 * 1024 * 1024 }
          ]
        }
      ]
    });
    fixture.detectChanges();

    const panel = fixture.nativeElement.querySelector('[data-testid="hf-inspect-panel"]');
    expect(panel.textContent).toContain('3 shards');
    expect(panel.textContent).toContain('360 GB total');
    expect(panel.textContent).toContain('unsloth/Qwen3.8-Flash-Next-GGUF');
  });

  it('displays live SDZ conversion and disk load steps on Installed Local Models via SSE and supports cancel', () => {
    flushInitial({
      models: [{
        id: 'unsloth/Qwen3-35B-GGUF',
        source: 'huggingface-cache',
        path: '/home/test/.kompile/models/pipelines/unsloth_Qwen3-35B-GGUF',
        sizeBytes: 33 * 1024 * 1024 * 1024,
        serving: false,
        staged: false,
        removable: true
      }]
    });

    const listeners: Record<string, Array<(evt: any) => void>> = {};
    const fakeEs = {
      addEventListener: jasmine.createSpy('addEventListener').and.callFake((type: string, cb: (evt: any) => void) => {
        (listeners[type] = listeners[type] || []).push(cb);
      }),
      close: jasmine.createSpy('close')
    };
    spyOn<any>(component, 'createEventSource').and.returnValue(fakeEs);

    component.startLocalModel('unsloth/Qwen3-35B-GGUF', false);
    const startReq = http.expectOne('/api/agents/chat/sources/local-models/starts');
    startReq.flush({
      ok: true,
      jobId: 'start-qwen35b',
      modelId: 'unsloth/Qwen3-35B-GGUF',
      action: 'start',
      status: 'resolving',
      phase: 'resolving',
      active: true,
      message: 'Preparing to start unsloth/Qwen3-35B-GGUF...',
      elapsedMs: 1000,
      steps: [{ phase: 'resolving', message: 'Preparing...', completed: false }]
    });
    fixture.detectChanges();

    listeners['progress'].forEach(cb => cb({
      data: JSON.stringify({
        ok: true,
        jobId: 'start-qwen35b',
        modelId: 'unsloth/Qwen3-35B-GGUF',
        action: 'start',
        status: 'converting',
        phase: 'converting',
        active: true,
        message: 'Converting unsloth/Qwen3-35B-GGUF to SameDiff (.sdz)...',
        detail: 'Writing staged SameDiff (.sdz) archive',
        elapsedMs: 65000,
        bytesProcessed: 14 * 1024 * 1024 * 1024,
        steps: [
          { phase: 'resolving', message: 'Resolved cached GGUF', completed: true },
          { phase: 'converting', message: 'Converting to SDZ', completed: false }
        ]
      })
    }));
    fixture.detectChanges();

    const progressEl = fixture.nativeElement.querySelector('[data-testid="local-model-start-progress"]');
    expect(progressEl).toBeTruthy();
    expect(progressEl.textContent).toContain('Converting to SDZ');
    expect(progressEl.textContent).toContain('14 GB written');

    component.cancelLocalModelStart('start-qwen35b');
    const cancelReq = http.expectOne('/api/agents/chat/sources/local-models/starts/start-qwen35b/cancel');
    cancelReq.flush({
      ok: true,
      jobId: 'start-qwen35b',
      modelId: 'unsloth/Qwen3-35B-GGUF',
      status: 'cancelled',
      phase: 'converting',
      active: false,
      message: 'Model start cancelled'
    });
    fixture.detectChanges();
    expect(fakeEs.close).toHaveBeenCalled();
    expect(component.isModelStarting('unsloth/Qwen3-35B-GGUF')).toBeFalse();
  });

  it('displays SDZ cached badge on serving and installed models and SDZ stale badge on outdated caches', () => {
    flushInitial({
      runningServers: [{
        modelId: 'unsloth/Qwen3.8-27B-NVFP4',
        mode: 'local-serving',
        baseUrl: 'http://127.0.0.1:8095',
        pid: 4242,
        sdzCached: true,
        sdzFile: 'model-auto-1797574814662.sdz',
        sdzBytes: 21_892_011_692
      }],
      models: [
        {
          id: 'unsloth/Qwen3.8-27B-NVFP4',
          source: 'huggingface-cache',
          sizeBytes: 45_000_000_000,
          serving: true,
          staged: true,
          sdzCached: true,
          sdzFile: 'model-auto-1797574814662.sdz',
          sdzBytes: 21_892_011_692,
          removable: true
        },
        {
          id: 'org/Old-Model',
          source: 'huggingface-cache',
          sizeBytes: 10_000_000_000,
          serving: false,
          staged: false,
          sdzCached: false,
          sdzStale: true,
          sdzFile: 'model-auto-old.sdz',
          removable: true
        }
      ]
    });

    const servingBadge = fixture.nativeElement.querySelector('[data-testid="serving-sdz-cached-badge"]');
    expect(servingBadge?.textContent).toContain('SDZ cached');
    const cachedBadge = fixture.nativeElement.querySelector('[data-testid="local-model-sdz-cached-badge"]');
    expect(cachedBadge?.textContent).toContain('SDZ cached');
    const staleBadge = fixture.nativeElement.querySelector('[data-testid="local-model-sdz-stale-badge"]');
    expect(staleBadge?.textContent).toContain('SDZ stale');
    const stepsForCached = component.startPipelineSteps({ ok: true, jobId: 'j1', modelId: 'unsloth/Qwen3.8-27B-NVFP4', status: 'loading_model', phase: 'loading_model', active: true }, true);
    expect(stepsForCached.some(s => s.key === 'converting')).toBeFalse();
  });

  it('surfaces inline chat model loads in Currently Serving and acknowledges already-serving models on Start', () => {
    const fakeEs = {
      addEventListener: jasmine.createSpy('addEventListener'),
      close: jasmine.createSpy('close')
    };
    spyOn<any>(component, 'createEventSource').and.returnValue(fakeEs);

    flushInitial({
      models: [{
        id: 'ego-ai/Gemma-4-31B-Persona-Voice-GGUF',
        source: 'huggingface-cache',
        sizeBytes: 24 * 1024 * 1024 * 1024,
        serving: false,
        removable: true
      }],
      starts: [{
        ok: true,
        jobId: 'shared-chatload1234',
        modelId: 'ego-ai/Gemma-4-31B-Persona-Voice-GGUF',
        action: 'start',
        source: 'chat',
        status: 'loading_model',
        phase: 'loading_model',
        active: true,
        message: 'Loading Gemma-4 weights...',
        elapsedMs: 4000
      }]
    });

    const chatSourceBadge = fixture.nativeElement.querySelector('[data-testid="currently-starting-source-chat"]');
    expect(chatSourceBadge?.textContent).toContain('loading via chat');
    expect(fixture.nativeElement.querySelector('[data-testid="no-serving-models-msg"]')).toBeNull();
    expect(component.isModelStarting('ego-ai/Gemma-4-31B-Persona-Voice-GGUF')).toBeTrue();

    // Clicking Start when the model is already serving in another tab acknowledges it immediately.
    component.startLocalModel('ego-ai/Gemma-4-31B-Persona-Voice-GGUF', false);
    const startReq = http.expectOne('/api/agents/chat/sources/local-models/starts');
    startReq.flush({
      ok: true,
      jobId: 'existing-123456',
      modelId: 'ego-ai/Gemma-4-31B-Persona-Voice-GGUF',
      action: 'start',
      source: 'chat',
      status: 'completed',
      phase: 'ready',
      active: false,
      alreadyRunning: true,
      message: "Model 'ego-ai/Gemma-4-31B-Persona-Voice-GGUF' is already serving at http://127.0.0.1:41009 (loaded by chat)",
      server: { modelId: 'ego-ai/Gemma-4-31B-Persona-Voice-GGUF', pid: 42, host: '127.0.0.1', port: 41009, baseUrl: 'http://127.0.0.1:41009', mode: 'local-serving-auto' }
    });
    // applyStartEvent triggers refreshLocalModels(true) when completed
    flushInitial({
      runningServers: [{
        modelId: 'ego-ai/Gemma-4-31B-Persona-Voice-GGUF',
        pid: 42,
        host: '127.0.0.1',
        port: 41009,
        baseUrl: 'http://127.0.0.1:41009',
        mode: 'local-serving-auto'
      }]
    });
    const viaChatBadge = fixture.nativeElement.querySelector('[data-testid="serving-loaded-by-chat-badge"]');
    expect(viaChatBadge?.textContent).toContain('via chat');
  });

  it('displays external MTP / EAGLE-3 sidecar badges, allows picking/customizing/detaching MTP head, and Save & Restart', () => {
    const fakeEs = {
      addEventListener: jasmine.createSpy('addEventListener'),
      close: jasmine.createSpy('close')
    };
    spyOn<any>(component, 'createEventSource').and.returnValue(fakeEs);

    flushInitial({
      runningServers: [
        {
          modelId: 'unsloth/Qwen4-35B-A3B-GGUF',
          mode: 'local-serving',
          baseUrl: 'http://127.0.0.1:8095',
          pid: 9001,
          activeDecodeMode: 'SPECULATIVE_MTP',
          activeSpeculativeDrafter: 'MTP',
          maxSpeculativeTokens: 4,
          mtpHeadSource: 'EXTERNAL',
          mtpHeadFormat: 'EAGLE3',
          mtpHeadPath: '/models/yuhuili/EAGLE3-Qwen4',
          speculativeProposedTokens: 100,
          speculativeAcceptedTokens: 76,
          speculativeAcceptanceRate: 0.76,
          meanTokensPerStep: 4.04
        }
      ],
      models: [
        {
          id: 'unsloth/Qwen4-35B-A3B-GGUF',
          source: 'huggingface-cache',
          sizeBytes: 22_000_000_000,
          serving: true,
          removable: true
        },
        {
          id: 'yuhuili/EAGLE3-Qwen4',
          source: 'huggingface-cache',
          sizeBytes: 600_000_000,
          serving: false,
          removable: true
        }
      ],
      runtimeConfig: {
        defaults: { maxStreams: 4 },
        models: {
          'unsloth/qwen4-35b-a3b-gguf': {
            speculativeDrafter: 'MTP',
            maxSpeculativeTokens: 4,
            mtpHeadPath: 'yuhuili/EAGLE3-Qwen4'
          }
        }
      }
    });

    // Serving row shows format-qualified MTP badge + visible external sidecar badge + tok/step
    const decBadge: HTMLElement | null = fixture.nativeElement.querySelector('[data-testid="serving-decoder-badge"]');
    expect(decBadge?.textContent).toContain('MTP (EAGLE3) · K=4 · 76% acc');
    const extBadge: HTMLElement | null = fixture.nativeElement.querySelector('[data-testid="serving-external-mtp-badge"]');
    expect(extBadge?.textContent).toContain('Sidecar: EAGLE3-Qwen4');

    // Installed row shows configured per-model MTP sidecar badge
    const instMtpBadge: HTMLElement | null = fixture.nativeElement.querySelector('[data-testid="installed-model-mtp-head-badge"]');
    expect(instMtpBadge?.textContent).toContain('MTP sidecar: yuhuili/EAGLE3-Qwen4');

    // Clicking Spec / MTP scopes the runtime panel to the model and opens the section
    component.focusSpeculativeConfig('unsloth/Qwen4-35B-A3B-GGUF');
    fixture.detectChanges();
    expect(component.localRuntimeConfigModel).toBe('unsloth/Qwen4-35B-A3B-GGUF');
    expect(component.speculativeDetailsOpen).toBeTrue();
    expect(component.localRuntimeMtpHeadInput).toBe('yuhuili/EAGLE3-Qwen4');
    expect(component.selectedMtpHeadModelId).toBe('yuhuili/EAGLE3-Qwen4');
    expect(component.candidateSidecarModels.map(m => m.id)).toEqual(['yuhuili/EAGLE3-Qwen4']);

    // Custom filesystem path + K preset + Save & Restart posts config and immediately starts the model
    component.applySpecTokenPreset('3');
    component.localRuntimeMtpHeadInput = '~/heads/custom-eagle3.gguf';
    component.saveLocalRuntimeConfig(false, 'restart');

    const saveReq = http.expectOne('/api/agents/chat/sources/local-models/config');
    expect(saveReq.request.method).toBe('POST');
    expect(saveReq.request.body.modelId).toBe('unsloth/Qwen4-35B-A3B-GGUF');
    expect(saveReq.request.body.speculativeDrafter).toBe('MTP');
    expect(saveReq.request.body.maxSpeculativeTokens).toBe('3');
    expect(saveReq.request.body.mtpHeadPath).toBe('~/heads/custom-eagle3.gguf');
    saveReq.flush({ ok: true, message: 'Updated local runtime settings' });

    // refreshLocalModels(true) + startLocalModelAsync triggered by Save & Restart
    http.expectOne('/api/agents/chat/sources/local-models/status').flush({ ok: true, runningServers: [] });
    http.expectOne('/api/agents/chat/sources/local-models/list').flush({ ok: true, count: 0, models: [] });
    http.expectOne('/api/agents/chat/sources/local-models/diagnostics').flush({ ok: true, diagnostics: {}, recentLogs: [] });
    http.expectOne('/api/agents/chat/sources/local-models/downloads').flush({ ok: true, count: 0, downloads: [] });
    http.expectOne({ method: 'GET', url: '/api/agents/chat/sources/local-models/starts' }).flush({ ok: true, count: 0, starts: [] });

    const startReq = http.expectOne({ method: 'POST', url: '/api/agents/chat/sources/local-models/starts' });
    expect(startReq.request.body.modelId).toBe('unsloth/Qwen4-35B-A3B-GGUF');
    startReq.flush({
      ok: true,
      jobId: 'restart-mtp-1',
      modelId: 'unsloth/Qwen4-35B-A3B-GGUF',
      action: 'start',
      status: 'starting',
      phase: 'loading_model',
      active: true
    });

    // Detach MTP Head clears mtpHeadPath to 'none'
    component.clearAndSaveMtpHead();
    const detachReq = http.expectOne('/api/agents/chat/sources/local-models/config');
    expect(detachReq.request.body.mtpHeadPath).toBe('none');
    detachReq.flush({ ok: true, message: 'Detached MTP head' });
    http.expectOne('/api/agents/chat/sources/local-models/status').flush({ ok: true, runningServers: [] });
    http.expectOne('/api/agents/chat/sources/local-models/list').flush({ ok: true, count: 0, models: [] });
    http.expectOne('/api/agents/chat/sources/local-models/diagnostics').flush({ ok: true, diagnostics: {}, recentLogs: [] });
    http.expectOne('/api/agents/chat/sources/local-models/downloads').flush({ ok: true, count: 0, downloads: [] });
    http.expectOne('/api/agents/chat/sources/local-models/starts').flush({ ok: true, count: 0, starts: [] });
  });
});
